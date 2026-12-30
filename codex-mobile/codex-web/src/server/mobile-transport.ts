import fs from "node:fs";
import path from "node:path";
import { createHash, randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { brotliDecompress, gunzip } from "node:zlib";
import { promisify } from "node:util";
import type { WebSocketServer } from "ws";

const decompressBr = promisify(brotliDecompress);
const decompressGzip = promisify(gunzip);

export async function safeWorkspacePath(name:string) {
  const root = await fs.promises.realpath(process.env.CODEX_WEB_WORKSPACE!);
  const actual = await fs.promises.realpath(path.resolve(name));
  if (actual !== root && !actual.startsWith(root + path.sep)) throw Error("Outside workspace");
  return actual;
}

/** Resolves any readable file on the phone for authenticated local downloads / previews. */
async function deviceFile(name:string) {
  if (!name || name.includes("\0") || !path.isAbsolute(name)) throw Error("Invalid path");
  const actual = await fs.promises.realpath(path.resolve(name));
  const stat = await fs.promises.stat(actual, {bigint: true});
  if (!stat.isFile()) throw Error("Not a file");
  await fs.promises.access(actual, fs.constants.R_OK);
  return {actual, stat};
}
export async function safeDeviceFilePath(name:string) {
  return (await deviceFile(name)).actual;
}
const error = (status=404)=>new Response(null,{status});
const contentTypes: Record<string,string> = {
  js:"text/javascript",mjs:"text/javascript",wasm:"application/wasm",json:"application/json",
  svg:"image/svg+xml",css:"text/css",html:"text/html",woff2:"font/woff2",ttf:"font/ttf",
  webp:"image/webp",png:"image/png",jpg:"image/jpeg",jpeg:"image/jpeg",mp4:"video/mp4",
  webm:"video/webm",gif:"image/gif",avif:"image/avif",mp3:"audio/mpeg",wav:"audio/wav"
};
const mime = (name:string)=>contentTypes[path.extname(name).slice(1).toLowerCase()] ?? "application/octet-stream";

// Never infer Brotli support from a wildcard or a substring such as "x-br".
function accepts(header:string|null, coding:string):boolean {
  return !!header?.split(",").some(item=>{
    const [token,...parameters]=item.trim().toLowerCase().split(/\s*;\s*/);
    if(token!==coding)return false;
    return parameters.every(p=>/^q\s*=\s*(?:1(?:\.0{0,3})?|0(?:\.\d{0,3})?)$/.test(p)&&Number(p.split("=")[1])>0);
  });
}

// Android limits a path component by UTF-8 bytes, including our UUID.
// Keep the original label in the response, and the extension on disk.
function uploadName(label: string): string {
  const prefix = randomUUID() + "-";
  const chars = Array.from(label.replace(/[^\p{L}\p{N}._-]/gu,"_")).slice(-100);
  let bytes = Buffer.byteLength(prefix);
  let start = chars.length;
  while (start > 0) {
    bytes += Buffer.byteLength(chars[start-1]!);
    if (bytes > 255) break;
    start--;
  }
  return prefix + (chars.slice(start).join("") || "upload");
}

const chunkLimit = 2 * 1024 * 1024;
const batchLimit = 2 * 1024 * 1024 * 1024;
const uploadLifetime = 15 * 60 * 1000;

type UploadPart = {
  label: string;
  name: string;
  size: number;
  offset: number;
  writing: boolean;
  identity?: { dev: bigint; ino: bigint };
};
type UploadBatch = {
  stage: string;
  dest: string;
  parts: UploadPart[];
  updated: number;
  finishing: boolean;
  committed: boolean;
  cancelled: boolean;
};

function uploadFailure(cause: unknown) {
  const code = (cause as NodeJS.ErrnoException)?.code;
  return error(code === "ENOSPC" || code === "EDQUOT" ? 507 : 500);
}

// A desktop file chooser reserves a single batch ID. An IPC reply may
// acknowledge that batch, but can never supply a path or reuse an old upload.
const pickerUploads = new Map<string, UploadBatch | null>();
export function reservePickerUpload() {
  const id = randomUUID();
  pickerUploads.set(id, null);
  return {
    id,
    cancel() { pickerUploads.delete(id); },
    async take(multiple: boolean, extensions: string[]): Promise<string[]> {
      const batch = pickerUploads.get(id);
      pickerUploads.delete(id);
      if (!batch?.committed || batch.cancelled || (!multiple && batch.parts.length !== 1)) return [];
      const workspace = await fs.promises.realpath(process.env.CODEX_WEB_WORKSPACE!);
      if (path.dirname(batch.dest) !== path.join(workspace, ".uploads")) return [];
      const paths: string[] = [];
      for (const part of batch.parts) {
        const file = path.join(batch.dest, part.name);
        if (extensions.length && !extensions.some(ext => part.name.toLowerCase().endsWith("." + ext))) return [];
        if (await safeWorkspacePath(file) !== file) return [];
        const stat = await fs.promises.lstat(file, { bigint: true });
        if (!stat.isFile() || stat.nlink !== 1n || stat.size !== BigInt(part.size) ||
            stat.dev !== part.identity?.dev || stat.ino !== part.identity?.ino) return [];
        await fs.promises.access(file, fs.constants.R_OK);
        paths.push(file);
      }
      return paths;
    },
  };
}

// One batch is published by a single directory rename. A lost reply can be
// recovered by asking for the same ID, even after publication.
export function mobileUploads(directory: string) {
  const batches = new Map<string, UploadBatch>();
  const opening = new Set<string>();
  let writers = 0;
  const busy = () => new Response(null, { status: 429, headers: { "Retry-After": "1" } });
  const active = (batch: UploadBatch) => batch.finishing || batch.parts.some(part => part.writing);
  const describe = (batch: UploadBatch) => Response.json({
    offsets: batch.parts.map(part => part.offset),
    files: batch.committed ? batch.parts.map(part => {
      const dest = path.join(batch.dest, part.name);
      return {label: part.label, path: dest, fsPath: dest};
    }) : undefined,
  }, { headers: { "Cache-Control": "no-store" } });
  async function discard(id: string, batch: UploadBatch) {
    if (active(batch) || batches.get(id) !== batch) return;
    if (!batch.committed) {
      try { await fs.promises.rm(batch.stage, {recursive: true, force: true}); }
      catch { return; } // reattempt cleanup during the next sweep
    }
    if (batches.get(id) === batch) batches.delete(id);
  }

  async function sweep(stopping = false) {
    const cutoff = Date.now() - uploadLifetime;
    for (const [id, batch] of batches) {
      if (stopping || batch.cancelled || (batch.updated < cutoff && !active(batch))) {
        batch.cancelled = true;
        await discard(id, batch);
      }
    }
  }
  // A killed process cannot run its shutdown handler. Reap only our stale
  // staging directories, never a published batch or another live transfer.
  async function reap() {
    const root = await safeWorkspacePath(directory);
    const entries = await fs.promises.readdir(root, {withFileTypes: true});
    for (const entry of entries) {
      if (!entry.isDirectory() || !/^\.incoming-[0-9a-f-]{36}$/.test(entry.name)) continue;
      const stage = path.join(root, entry.name);
      const stat = await fs.promises.lstat(stage);
      if (stat.mtimeMs < Date.now() - 24 * 60 * 60 * 1000) {
        await fs.promises.rm(stage, {recursive: true, force: true});
      }
    }
  }

  async function start(id: string, req: Request) {
    const length = Number(req.headers.get("content-length") || 0);
    if (!Number.isSafeInteger(length) || length < 1 || length > 65536) return error(413);
    const manifest = await req.json().catch(() => null);
    if (!Array.isArray(manifest) || manifest.length < 1 || manifest.length > 20) return error(400);
    let total = 0;
    for (const entry of manifest) {
      if (!entry || typeof entry.label !== "string" || entry.label.length > 4096 ||
          !Number.isSafeInteger(entry.size) || entry.size < 0) return error(400);
      total += entry.size;
      if (total > batchLimit) return error(413);
    }
    const existing = batches.get(id);
    if (existing) {
      if (existing.cancelled || existing.parts.length !== manifest.length ||
          existing.parts.some((part, i) => manifest[i].size !== part.size ||
            path.basename(manifest[i].label || "upload") !== part.label)) return error(409);
      existing.updated = Date.now();
      return describe(existing);
    }
    // Keep recent commit receipts for lost acknowledgements, but never let a
    // stream of tiny files retain unbounded metadata on a phone.
    if (batches.size >= 256) {
      for (const [key, batch] of batches) {
        if (batch.committed) { batches.delete(key); break; }
      }
    }
    if (opening.has(id) || opening.size + [...batches.values()].filter(b => !b.committed).length >= 16) return busy();
    opening.add(id);
    try {
      const root = await safeWorkspacePath(directory);
      const stage = path.join(root, ".incoming-" + randomUUID());
      const dest = path.join(root, randomUUID());
      const parts = manifest.map(entry => {
        const label = path.basename(entry.label || "upload");
        return {label, name: uploadName(label), size: entry.size, offset: 0, writing: false};
      });
      await fs.promises.mkdir(stage, {mode: 0o700});
      const batch = {stage, dest, parts, updated: Date.now(), finishing: false, committed: false, cancelled: false};
      batches.set(id, batch);
      return describe(batch);
    } finally {
      opening.delete(id);
    }
  }

  async function handle(req: Request, url: URL, id: string) {
    if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(id)) return error(400);
    const finish = url.searchParams.get("finish") === "1";
    if (req.method === "POST" && !finish) return start(id, req);
    const batch = batches.get(id);
    if (!batch || batch.cancelled) return error(404);
    batch.updated = Date.now();
    if (req.method === "GET") return describe(batch);
    if (req.method === "DELETE") {
      if (batch.finishing || batch.committed) return error(409);
      batch.cancelled = true;
      await discard(id, batch);
      return new Response(null, {status: 204});
    }
    if (req.method === "POST" && finish) {
      if (batch.committed) return describe(batch);
      if (active(batch)) return busy();
      if (batch.parts.some(part => part.offset !== part.size)) return error(409);
      batch.finishing = true;
      try {
        for (const part of batch.parts) {
          const file = path.join(batch.stage, part.name);
          if (!part.size) await fs.promises.writeFile(file, "", {flag: "a", mode: 0o600});
          const stat = await fs.promises.lstat(file, {bigint: true});
          if (!stat.isFile() || stat.size !== BigInt(part.size)) return error(409);
          if (pickerUploads.has(id)) part.identity = { dev: stat.dev, ino: stat.ino };
        }
        await fs.promises.rename(batch.stage, batch.dest);
        batch.committed = true;
        if (pickerUploads.get(id) === null) pickerUploads.set(id, batch);
        return describe(batch);
      } finally {
        batch.finishing = false;
      }
    }
    if (req.method !== "PUT") return error(405);
    const index = url.searchParams.get("file");
    const offset = url.searchParams.get("offset");
    if (!index || !/^\d+$/.test(index) || !offset || !/^\d+$/.test(offset)) return error(400);
    const part = batch.parts[Number(index)];
    if (!part) return error(400);
    const length = Number(req.headers.get("content-length") || 0);
    if (!Number.isSafeInteger(length) || length < 1 || length > chunkLimit) return error(413);
    if (part.writing || batch.finishing || writers >= 4) return busy();
    // Never append a retransmitted chunk twice, including late completions
    // from a connection that timed out on the client.
    if (batch.committed || Number(offset) !== part.offset || length > part.size - part.offset)
      return Response.json({offset: part.offset}, {status: 409});
    writers++;
    part.writing = true;
    try {
      const data = new Uint8Array(await req.arrayBuffer());
      if (data.length !== length || batch.cancelled) return error(400);
      const target = path.join(batch.stage, part.name);
      const output = await fs.promises.open(target,
        fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_NOFOLLOW, 0o600);
      try {
        let cursor = 0;
        while (cursor < length) {
          const { bytesWritten } = await output.write(data, cursor, length - cursor, part.offset + cursor);
          if (!bytesWritten) throw Error("Short upload write");
          cursor += bytesWritten;
        }
      } finally {
        await output.close();
      }
      part.offset += length;
      batch.updated = Date.now();
      return Response.json({offset: part.offset});
    } finally {
      writers--;
      part.writing = false;
      if (batch.cancelled) await discard(id, batch);
    }
  }

  return {handle, sweep, reap};
}

function downloadFile(req: Request, target: string, file: Blob, stat: fs.BigIntStats) {
  const size = Number(stat.size);
  const etag = '"' + [stat.dev, stat.ino, stat.size, stat.mtimeNs, stat.ctimeNs].join("-") + '"';
  const headers = new Headers({
    "Content-Type": mime(target), "Content-Disposition": "attachment", "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff", "Accept-Ranges": "bytes", ETag: etag, "Content-Length": String(size),
  });
  if (req.method === "HEAD") return new Response(null, {headers});
  const range = req.headers.get("range");
  const validator = req.headers.get("if-range");
  if (!range) return new Response(file, {headers});
  // Bun auto-applies Range to a returned file even when If-Range did not
  // match. Use a bounded pass-through to avoid its file/sendfile path here.
  if (validator && validator !== etag) {
    const stream = file.stream().pipeThrough(new TransformStream());
    return new Response(stream, {status: 200, headers});
  }
  const match = /^bytes=(\d*)-(\d*)$/i.exec(range.trim());
  const start = match?.[1] ? Number(match[1]) : Math.max(0, size - Number(match?.[2]));
  const end = match?.[1] && match[2] ? Math.min(size - 1, Number(match[2])) : size - 1;
  if (!match || !Number.isSafeInteger(start) || start > end || start >= size) {
    headers.set("Content-Range", "bytes */" + size);
    headers.set("Content-Length", "0");
    return new Response(null, {status: 416, headers});
  }
  headers.set("Content-Range", "bytes " + start + "-" + end + "/" + size);
  headers.set("Content-Length", String(end - start + 1));
  return new Response(file.slice(start, end + 1), {status: 206, headers});
}

const localeConfigLimit = 512 * 1024;
const TRANSPORT_LOCK_TIMEOUT_MS = 5_000;
const TRANSPORT_LOCK_BACKOFF_INITIAL_MS = 15;
const TRANSPORT_LOCK_BACKOFF_MAX_MS = 80;
const TRANSPORT_STALE_LOCK_MS = 15_000;
const TRANSPORT_DEAD_PID_GRACE_MS = 250;
const TRANSPORT_MAX_LOCK_PREFIX_BYTES = 4_096;
const TRANSPORT_LEGACY_LOCK_LINE_RE = /^(\d+):(\d+):([^\r\n]+)$/;

type TransportLockHandle = { lockPath: string; ino: number; token: string };

function transportTomlLockPath(file: string): string {
  const dir = path.dirname(file);
  let canonicalDir = dir;
  try { canonicalDir = fs.realpathSync(dir); } catch {}
  return path.join(canonicalDir, "." + path.basename(file) + ".sollock");
}

export function parseTransportLockMeta(raw: string): { pid: number; ts: number; token: string } {
  const lines = raw.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
  if (lines.length > 0) {
    const legacy = TRANSPORT_LEGACY_LOCK_LINE_RE.exec(lines[0]!);
    if (legacy) {
      const p = Number(legacy[1]);
      if (Number.isSafeInteger(p) && p > 0) {
        const t = Number(legacy[2]);
        const ts = Number.isSafeInteger(t) && t > 0 ? t : 0;
        const token = legacy[3]!.trim();
        return { pid: p, ts, token };
      }
    }
  }
  let pid = 0;
  let ts = 0;
  let token = "";
  for (const line of lines) {
    if (line.startsWith("pid=")) {
      if (pid === 0) {
        const n = Number(line.slice(4).trim());
        pid = Number.isSafeInteger(n) && n > 0 ? n : 0;
      }
    } else if (line.startsWith("ts=")) {
      if (ts === 0) {
        const n = Number(line.slice(3).trim());
        ts = Number.isSafeInteger(n) && n > 0 ? n : 0;
      }
    } else if (line.startsWith("token=")) {
      if (!token) {
        token = line.slice(6).trim();
      }
    }
  }
  return { pid, ts, token };
}

export function readTransportLockBytes(lockPath: string, expectedIno?: number): Buffer | null {
  let fd: number | undefined;
  try {
    fd = fs.openSync(lockPath, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) return null;
    if (expectedIno !== undefined && stat.ino !== expectedIno) return null;
    const toRead = stat.size > 0 ? Math.min(stat.size, TRANSPORT_MAX_LOCK_PREFIX_BYTES) : TRANSPORT_MAX_LOCK_PREFIX_BYTES;
    const buf = Buffer.allocUnsafe(toRead);
    let offset = 0;
    while (offset < toRead) {
      const bytesRead = fs.readSync(fd, buf, offset, toRead - offset, offset);
      if (bytesRead <= 0) break;
      offset += bytesRead;
    }
    return buf.subarray(0, offset);
  } catch {
    return null;
  } finally {
    if (fd !== undefined) {
      try { fs.closeSync(fd); } catch {}
    }
  }
}

function isTransportProcessAlive(pid: number): boolean {
  if (!Number.isSafeInteger(pid) || pid <= 0) return false;
  if (pid === process.pid) return true;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    // ESRCH confirms the process is dead; EPERM (or any other error) means it exists or cannot be proven dead.
    return (err as NodeJS.ErrnoException)?.code !== "ESRCH";
  }
}

function tryCleanupTransportStaleLock(lockPath: string): boolean {
  try {
    const stat = fs.lstatSync(lockPath);
    if (!stat.isFile()) throw Error("Invalid lock file");
    const ageMs = Date.now() - stat.mtimeMs;
    if (ageMs < TRANSPORT_DEAD_PID_GRACE_MS) {
      return false;
    }
    // Always read and parse a bounded raw-byte prefix of the lockfile payload BEFORE deciding whether to reap,
    // even for oversized lockfiles (> 512 bytes).
    const initialBytes = readTransportLockBytes(lockPath, stat.ino);
    if (initialBytes === null) return false;
    const meta = parseTransportLockMeta(initialBytes.toString("utf8"));
    const shouldReap = meta.pid > 0
      // Never reap a lock owned by a live PID (including EPERM), regardless of age or file size.
      ? !isTransportProcessAlive(meta.pid)
      // Empty, corrupt, or unparseable payload (no valid PID): reap only once aged >= TRANSPORT_STALE_LOCK_MS.
      : ageMs >= TRANSPORT_STALE_LOCK_MS;
    if (!shouldReap) return false;

    // Re-verify inode, mtime, size, and bounded raw byte prefix/metadata immediately before unlinking.
    const after = fs.lstatSync(lockPath);
    if (!after.isFile()) throw Error("Invalid lock file");
    if (after.ino !== stat.ino || after.mtimeMs !== stat.mtimeMs || after.size !== stat.size) {
      return false;
    }
    const recheckBytes = readTransportLockBytes(lockPath, stat.ino);
    if (recheckBytes === null || !recheckBytes.equals(initialBytes)) return false;
    const recheckMeta = parseTransportLockMeta(recheckBytes.toString("utf8"));
    if (recheckMeta.pid !== meta.pid || recheckMeta.ts !== meta.ts || recheckMeta.token !== meta.token) {
      return false;
    }
    const finalStat = fs.lstatSync(lockPath);
    if (!finalStat.isFile() || finalStat.ino !== stat.ino || finalStat.mtimeMs !== stat.mtimeMs || finalStat.size !== stat.size) {
      return false;
    }
    fs.unlinkSync(lockPath);
    return true;
  } catch (err) {
    if ((err as NodeJS.ErrnoException)?.code === "ENOENT") return true;
    throw err;
  }
}

function tryAcquireTransportLockOnce(lockPath: string): TransportLockHandle | null {
  try {
    const fd = fs.openSync(
      lockPath,
      fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY | fs.constants.O_NOFOLLOW,
      0o600,
    );
    const token = randomUUID();
    try {
      const stat = fs.fstatSync(fd);
      fs.writeFileSync(fd, `pid=${process.pid}\nts=${Date.now()}\ntoken=${token}\n`, "utf8");
      return { lockPath, ino: stat.ino, token };
    } catch (writeErr) {
      try { fs.unlinkSync(lockPath); } catch {}
      throw writeErr;
    } finally {
      fs.closeSync(fd);
    }
  } catch (err) {
    if ((err as NodeJS.ErrnoException)?.code === "EEXIST") return null;
    throw err;
  }
}

function releaseTransportLockHandle(handle: TransportLockHandle): void {
  try {
    const rawBytes = readTransportLockBytes(handle.lockPath, handle.ino);
    if (rawBytes === null || parseTransportLockMeta(rawBytes.toString("utf8")).token !== handle.token) return;
    const stat = fs.lstatSync(handle.lockPath);
    if (stat.isFile() && stat.ino === handle.ino) {
      fs.unlinkSync(handle.lockPath);
    }
  } catch {}
}

async function withTransportTomlLockAsync<T>(file: string, fn: () => T): Promise<T> {
  const lockPath = transportTomlLockPath(file);
  const deadline = Date.now() + TRANSPORT_LOCK_TIMEOUT_MS;
  let backoff = TRANSPORT_LOCK_BACKOFF_INITIAL_MS;
  let handle: TransportLockHandle | null = null;
  while (!handle) {
    handle = tryAcquireTransportLockOnce(lockPath);
    if (handle) break;
    if (tryCleanupTransportStaleLock(lockPath)) continue;
    const remaining = deadline - Date.now();
    if (remaining <= 0) throw Error("TOML lock timeout");
    await new Promise(resolve => setTimeout(resolve, Math.min(backoff, remaining)));
    backoff = Math.min(backoff * 2, TRANSPORT_LOCK_BACKOFF_MAX_MS);
  }
  try {
    return fn();
  } finally {
    releaseTransportLockHandle(handle);
  }
}

type LocaleOverrideReadResult =
  | { ok: true; status: "auto"; override: null; locale: null; configRevision: string }
  | { ok: true; status: "explicit"; override: string; locale: string; configRevision: string }
  | { ok: false; status: "unavailable"; override: null; locale: null; configRevision: ""; error: string };

async function readLocaleOverrideFromHome(): Promise<LocaleOverrideReadResult> {
  const home = process.env.CODEX_HOME;
  if (!home || !path.isAbsolute(home)) {
    return { ok: false, status: "unavailable", override: null, locale: null, configRevision: "", error: "missing_codex_home" };
  }
  const file = path.join(home, "config.toml");
  let text = "";
  let exists = false;
  try {
    if (!fs.lstatSync(home).isDirectory()) {
      return { ok: false, status: "unavailable", override: null, locale: null, configRevision: "", error: "invalid_codex_home" };
    }
    const readOutcome = await withTransportTomlLockAsync(file, (): { ok: true; text: string; exists: boolean } | { ok: false; error: string } => {
      try {
        const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
        try {
          const stat = fs.fstatSync(fd);
          if (!stat.isFile() || stat.nlink !== 1 || stat.size > localeConfigLimit) {
            return { ok: false, error: "invalid_config_file" };
          }
          const bytes = fs.readFileSync(fd);
          if (bytes.length > localeConfigLimit) {
            return { ok: false, error: "config_too_large" };
          }
          return {
            ok: true,
            text: new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes),
            exists: true,
          };
        } finally { fs.closeSync(fd); }
      } catch (err) {
        const code = (err as NodeJS.ErrnoException)?.code;
        if (code !== "ENOENT") {
          return { ok: false, error: code || "read_error" };
        }
        return { ok: true, text: "", exists: false };
      }
    });
    if (!readOutcome.ok) {
      return { ok: false, status: "unavailable", override: null, locale: null, configRevision: "", error: readOutcome.error };
    }
    text = readOutcome.text;
    exists = readOutcome.exists;
    const configRevision = createHash("sha256").update(file).update(exists ? "\x01" : "\x00").update(text).digest("hex");
    let override: string | null = null;
    if (text.trim()) {
      const parser = (globalThis as any).Bun?.TOML;
      if (typeof parser?.parse !== "function") {
        return { ok: false, status: "unavailable", override: null, locale: null, configRevision: "", error: "toml_parser_unavailable" };
      }
      const parsed = parser.parse(text);
      const desktop = parsed?.desktop;
      if (desktop !== undefined) {
        if (!desktop || typeof desktop !== "object" || Array.isArray(desktop)) {
          return {
            ok: false,
            status: "unavailable",
            override: null,
            locale: null,
            configRevision: "",
            error: "Invalid localeOverride type",
          };
        }
        if (Object.prototype.hasOwnProperty.call(desktop, "localeOverride")) {
          const raw = desktop.localeOverride;
          const trimmed = typeof raw === "string" ? raw.trim() : "";
          if (typeof raw !== "string" || !trimmed || !/^[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{2,8}){0,3}$/.test(trimmed)) {
            return {
              ok: false,
              status: "unavailable",
              override: null,
              locale: null,
              configRevision: "",
              error: "Invalid localeOverride type",
            };
          }
          override = trimmed;
        }
      }
    }
    if (override) {
      return { ok: true, status: "explicit", override, locale: override, configRevision };
    }
    return { ok: true, status: "auto", override: null, locale: null, configRevision };
  } catch (err) {
    const code = (err as NodeJS.ErrnoException)?.code;
    const message = err instanceof Error ? err.message : "parse_error";
    return {
      ok: false,
      status: "unavailable",
      override: null,
      locale: null,
      configRevision: "",
      error: code || message || "unavailable",
    };
  }
}

export function openMobileTransport() {
  const bun = (globalThis as any).Bun;
  const secret = process.env.SOL_WEB_SESSION;
  delete process.env.SOL_WEB_SESSION;
  if (!secret || !/^[a-f0-9]{64}$/.test(secret)) throw Error("Missing local session");
  const rawPreferredPort = process.env.SOL_WEB_PORT;
  delete process.env.SOL_WEB_PORT;
  const preferredPort =
    rawPreferredPort && /^\d{4,5}$/.test(rawPreferredPort)
      ? (() => {
          const n = Number(rawPreferredPort);
          return n >= 1024 && n <= 65535 ? n : 0;
        })()
      : 0;
  const base=path.resolve(__dirname,"../..");
  const web=path.join(base,"scratch/asar/webview");
  const indexRaw = fs.readFileSync(path.join(base, "web.index.json"), "utf8");
  const packTag = createHash("sha256").update(indexRaw).digest("hex").slice(0, 16);
  const index = JSON.parse(indexRaw);
  const events=new EventEmitter();
  const websocketServer = events as unknown as WebSocketServer;
  const uploadDir=path.join(process.env.CODEX_WEB_WORKSPACE!,".uploads");
  fs.mkdirSync(uploadDir,{recursive:true,mode:0o700});
  // Preload small overlay documents/scripts from webview root once to avoid repeated stat/open syscalls.
  // Keep web.pack uncached in Bun RAM so JSC stays lean and GC-free while Chromium's HTTP disk cache
  // (on deterministic SOL_WEB_PORT) caches immutable compressed chunks natively.
  const localCache = new Map<string, { bytes: Buffer<ArrayBuffer>; type: string; noStore: boolean }>();
  const preloadLocal = (rel: string, noStore: boolean) => {
    const file = path.resolve(web, "." + rel);
    if (!file.startsWith(web + path.sep)) return;
    try {
      const stat = fs.statSync(file);
      if (stat.isFile() && stat.size > 0 && stat.size <= 2 * 1024 * 1024) {
        const raw = fs.readFileSync(file);
        const copy = Buffer.allocUnsafe(raw.length);
        raw.copy(copy);
        localCache.set(rel, { bytes: copy, type: mime(rel), noStore });
      }
    } catch {}
  };
  preloadLocal("/index.html", true);
  for (const rel of [
    "/session.js", "/i18n.js", "/boot-connection.js", "/mobile.css", "/mobile.js",
    "/personal.js", "/native-browser.js", "/identity.js", "/identity.css",
    "/phone.js", "/phone.css", "/assets/preload.js", "/manifest.json",
  ]) preloadLocal(rel, false);
  // The loopback origin survives in-place upgrades. An unversioned URL can
  // otherwise reuse an earlier APK's JS for five minutes on a fresh launch.
  const shell = localCache.get("/index.html");
  let overlayShellBytes: Buffer | null = null;
  if (shell) {
    const html = shell.bytes.toString("utf8").replace(/(src|href)="(\/[^"?#]+\.(?:js|css))"/g,
      (tag, attr, name) => {
        const asset = localCache.get(name);
        if (!asset) return tag;
        const version = createHash("sha256").update(asset.bytes).digest("hex").slice(0, 20);
        return attr+'="'+name+'?v='+version+'"';
      });
    shell.bytes = Buffer.from(html, "utf8");
    // Official /avatar-overlay companion frame: omit phone-chat chrome overlays and keep transparent canvas.
    const overlayHtml = html
      .replace(/<link[^>]+href="\/(?:mobile|phone)\.css(?:\?[^"]*)?"[^>]*>/g, "")
      .replace(/<script[^>]+src="\/(?:mobile|phone|native-browser)\.js(?:\?[^"]*)?"[^>]*><\/script>/g, "")
      .replace("</head>", "<style>html,body,#root{background:transparent!important;overflow:hidden!important;margin:0;width:100%;height:100%;color-scheme:normal;}</style></head>");
    overlayShellBytes = Buffer.from(overlayHtml, "utf8");
  }
  const shellHeaders={
    "Content-Type":"text/html; charset=utf-8",
    "Content-Security-Policy":"default-src 'self' data: blob:; script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; style-src 'self' 'unsafe-inline'; connect-src 'self' ws://127.0.0.1:* blob: data:; frame-src 'self' blob: data:; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'none'",
    "Referrer-Policy":"no-referrer", "Cache-Control":"no-store",
    "X-Content-Type-Options":"nosniff"
  };
  const overlayShellHeaders={
    ...shellHeaders,
    "Content-Security-Policy":"default-src 'self' data: blob:; script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; style-src 'self' 'unsafe-inline'; connect-src 'self' ws://127.0.0.1:* blob: data:; frame-src 'self' blob: data:; frame-ancestors 'self'; object-src 'none'; base-uri 'self'; form-action 'none'",
  };
  const listen = async () => {
    const uploads = mobileUploads(uploadDir);
    let legacyUploads = 0;
    const langPrefState = { key: "", revision: 0 };
    const readLanguagePreference = async () => {
      const read = await readLocaleOverrideFromHome();
      const getter = (globalThis as Record<string, unknown>).__codexMobileGetSystemLocale;
      const sys = typeof getter === "function"
        ? (getter() as { effective?: string; revision?: number })
        : { effective: (process.env.CODEX_WEB_LOCALE || "en-US").trim() || "en-US", revision: 0 };
      const sysEffective = typeof sys?.effective === "string" && sys.effective.trim() ? sys.effective.trim() : "en-US";
      if (!read.ok) {
        return {
          httpStatus: 503,
          body: {
            ok: false,
            status: "unavailable" as const,
            locale: null,
            override: null,
            effective: sysEffective,
            revision: langPrefState.revision,
            error: read.error,
          },
        };
      }
      const effective = read.override ?? sysEffective;
      const key = JSON.stringify([read.override, effective, read.configRevision, sys?.revision ?? 0]);
      if (key !== langPrefState.key) {
        langPrefState.key = key;
        langPrefState.revision += 1;
      }
      return {
        httpStatus: 200,
        body: {
          ok: true,
          status: read.status,
          locale: read.locale,
          override: read.override,
          effective,
          revision: langPrefState.revision,
        },
      };
    };
    const pack = await fs.promises.open(path.join(base,"web.pack"),"r");
    let server;
    try {
      const packSize = (await pack.stat()).size;
      const serveOptions = {
      hostname:"127.0.0.1",development:false,maxRequestBodySize:100*1024*1024,
      async fetch(req:Request,server:any) {
        try {
          const url=new URL(req.url);
          const hostname="127.0.0.1:"+server.port;
          if(req.headers.get("host")!==hostname) return error(403);
          const origin=req.headers.get("origin");
          if(origin && origin!=="http://"+hostname) return error(403);
          const name=decodeURIComponent(url.pathname);
          if(name==="/__backend/ipc") {
            if(!origin || req.headers.get("sec-websocket-protocol")?.replaceAll(" ","")!=="sol-ipc,"+secret) return error(403);
            const role = url.searchParams.get("role") === "avatar-overlay" ? "avatar-overlay" : "primary";
            if(server.upgrade(req,{data:{role},headers:{"sec-websocket-protocol":"sol-ipc"}}))return;
            return error(400);
          }
          if(name.startsWith("/__backend/") || name.startsWith("/@fs/")){
            if(req.headers.get("x-sol-session")!==secret)return error(403);
            if(name==="/__backend/language-preference" && req.method==="GET"){
              const pref = await readLanguagePreference();
              return Response.json(pref.body, { status: pref.httpStatus, headers: { "Cache-Control": "no-store" } });
            }
            if(name==="/__backend/system-locale" && req.method==="POST"){
              const len = Number(req.headers.get("content-length") || 0);
              if (!Number.isSafeInteger(len) || len < 2 || len > 4096) return error(413);
              const payload = await req.json().catch(() => null);
              const setter = (globalThis as Record<string, unknown>).__codexMobileSetSystemLocale;
              const preferredList = payload && typeof payload === "object"
                ? ((payload as Record<string, unknown>).preferredLanguages ?? (payload as Record<string, unknown>).preferred)
                : undefined;
              const ok = typeof setter === "function" && payload && typeof payload === "object"
                ? Boolean(setter((payload as Record<string, unknown>).locale, preferredList))
                : false;
              if (!ok) return error(400);
              const pref = await readLanguagePreference();
              return Response.json(pref.body, { status: 200, headers: { "Cache-Control": "no-store" } });
            }
            if (name.startsWith("/__backend/uploads/"))
              return uploads.handle(req, url, name.slice("/__backend/uploads/".length)).catch(uploadFailure);
            if(name==="/__backend/upload" && req.method==="POST"){
              // Legacy clients send a single, potentially 100 MiB multipart
              // body. Keep these off the parallel chunk path.
              if (legacyUploads) return error(429);
              legacyUploads++;
              try {
                const data=await req.formData();
                const selected=data.getAll("files");
                if(selected.length>20||selected.length<1)return error(400);
                if (selected.some(part=>typeof part==="string")) return error(400);
                const root=await safeWorkspacePath(uploadDir);
                const files=[];
                const created:string[]=[];
                try {
                  for(const part of selected as File[]) {
                    const label=path.basename(part.name||"upload");
                    const dest=path.join(root,uploadName(label));
                    const output=await fs.promises.open(dest,"wx",0o600);
                    created.push(dest);
                    try { await output.writeFile(new Uint8Array(await part.arrayBuffer())); }
                    finally { await output.close(); }
                    files.push({label,path:dest,fsPath:dest});
                  }
                  return Response.json({files});
                } catch (e) {
                  await Promise.allSettled(created.map(file=>fs.promises.unlink(file)));
                  return uploadFailure(e);
                }
              } finally { legacyUploads--; }
            }
            if(req.method!=="GET" && req.method!=="HEAD")return error(405);
            if(name==="/__backend/download"||name.startsWith("/@fs/")){
              const requested = name.startsWith("/@fs/") ? name.slice(4) : url.searchParams.get("path") || "";
              const {actual, stat} = await deviceFile(requested);
              return downloadFile(req, actual, bun.file(actual), stat);
            }
            return error();
          }
          if(req.method!=="GET"&&req.method!=="HEAD") return error(405);
          if(name==="/avatar-overlay"){
            return new Response(overlayShellBytes ?? localCache.get("/index.html")?.bytes ?? bun.file(path.join(web,"index.html")),{headers:overlayShellHeaders});
          }
          if(name==="/"||name==="/index.html"||name.startsWith("/thread/")||name==="/share/receive"){
            const cachedIndex = localCache.get("/index.html");
            return new Response(cachedIndex ? cachedIndex.bytes : bun.file(path.join(web,"index.html")),{headers:shellHeaders});
          }
          if(name.includes("..")||name.includes("\\")||name.includes("\0"))return error();
          const headers:Record<string,string>={"Content-Type":mime(name),"Cache-Control":"private, max-age=31536000, immutable","X-Content-Type-Options":"nosniff"};
          if(Object.hasOwn(index,name)) {
            const [offset,size,compressed]=index[name];
            if(!Number.isSafeInteger(offset) || !Number.isSafeInteger(size) || offset<0 ||
              size<=0 || size>packSize-offset || ![0,1,2].includes(compressed))return error(500);
            // Patched renderer chunks share upstream URLs across app upgrades on the fixed
            // loopback origin; use ETag revalidation (~0.2ms on 127.0.0.1) so upgrades never
            // serve stale cached Build 1099 JS.
            const etag = `"${packTag}-${offset}-${size}"`;
            headers["Cache-Control"] = "private, no-cache";
            headers["ETag"] = etag;
            if (req.headers.get("if-none-match") === etag) {
              return new Response(null, { status: 304, headers });
            }
            // Never share an implicit file cursor across concurrent chunk requests.
            // Serve only fully read ranges; a Bun file slice can emit partial content.
            const bytes=Buffer.allocUnsafe(size);
            let cursor=0;
            while(cursor<size) {
              const {bytesRead}=await pack.read(bytes,cursor,size-cursor,offset+cursor);
              if(!bytesRead)return error(500);
              cursor+=bytesRead;
            }
            if(name.startsWith("/assets/learning-block/") && name.endsWith(".json.codex-gzip")) {
              headers["Content-Type"]="application/json";
              headers["Vary"]="Accept-Encoding";
              const gz=compressed===2?await decompressBr(bytes):bytes;
              if(accepts(req.headers.get("accept-encoding"),"gzip")){
                headers["Content-Encoding"]="gzip";
                return new Response(gz,{headers});
              }
              return new Response(await decompressGzip(gz),{headers});
            }
            if(compressed) {
              const coding=compressed===2?"br":"gzip";
              headers["Vary"]="Accept-Encoding";
              if(accepts(req.headers.get("accept-encoding"),coding))headers["Content-Encoding"]=coding;
              else return new Response(await (compressed===2?decompressBr:decompressGzip)(bytes),{headers});
            }
            return new Response(bytes,{headers});
          }
          const cachedLocal = localCache.get(name);
          if (cachedLocal) {
            return new Response(cachedLocal.bytes, {
              headers: {
                "Content-Type": cachedLocal.type,
                "Cache-Control": cachedLocal.noStore ? "no-store" : "private, max-age=300",
                "X-Content-Type-Options": "nosniff",
              },
            });
          }
          const local=path.resolve(web,"."+name);
          if(local.startsWith(web+path.sep)&&fs.existsSync(local)&&fs.statSync(local).isFile())
            return new Response(bun.file(local),{headers:{...headers,"Cache-Control":"no-store"}});
          return error();
        }catch{ return error(404); }
      },
      websocket:{
        idleTimeout:0, maxPayloadLength:100*1024*1024, backpressureLimit:32*1024*1024,
        open(ws:any) {
          const role = ws.data?.role === "avatar-overlay" ? "avatar-overlay" : "primary";
          const client = new EventEmitter();
          Object.defineProperty(client,"readyState",{get:()=>ws.readyState});
          Object.assign(client,{role,send:(s:string)=>ws.send(s),close:(code:number,message:string)=>ws.close(code,message)});
          ws.data=client;
          events.emit("connection",client);
        },
        message(ws:any, data:any){ws.data.emit("message",data)},
        close(ws:any){ws.data?.emit("close")}
      }
      };
      if (preferredPort > 0) {
        try {
          server = bun.serve({ ...serveOptions, port: preferredPort });
        } catch {
          server = bun.serve({ ...serveOptions, port: 0 });
        }
      } else {
        server = bun.serve({ ...serveOptions, port: 0 });
      }
    } catch (cause) {
      await pack.close();
      throw cause;
    }
    void uploads.reap().catch(() => {});
    const cleanup = setInterval(() => { void uploads.sweep(); }, 60_000);
    cleanup.unref();
    console.log("SOL_LISTEN "+server.port);
    return {
      port: server.port,
      async stop(force?: boolean) {
        localCache.clear();
        clearInterval(cleanup);
        try { await server.stop(force); } finally { await uploads.sweep(true); await pack.close(); }
      },
    };
  };
  return { websocketServer, listen };
}
