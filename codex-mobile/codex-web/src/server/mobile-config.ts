import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { isDeepStrictEqual } from "node:util";

const limit = 512 * 1024;
const LOCK_TIMEOUT_MS = 5_000;
const LOCK_BACKOFF_INITIAL_MS = 15;
const LOCK_BACKOFF_MAX_MS = 80;
const STALE_LOCK_MS = 15_000;
const DEAD_PID_GRACE_MS = 250;
const LOCK_HEARTBEAT_MS = 5_000;
const MAX_LOCK_PREFIX_BYTES = 4_096;
const LEGACY_LOCK_LINE_RE = /^(\d+):(\d+):([^\r\n]+)$/;
type Snapshot = { text: string; revision: string };
type ConfigState = Snapshot & { exists: boolean; mtimeMs: number; size: number };
type LockHandle = { lockPath: string; ino: number; token: string };
export type LockMetadata = { pid: number; ts: number; token: string };
type Result = { ok: true; snapshot: Snapshot } |
  { ok: false; reason: "invalid" | "conflict" | "size" | "unavailable" };

const asyncLockQueues = new Map<string, Promise<void>>();
const syncSleepArray = typeof SharedArrayBuffer === "function"
  ? new Int32Array(new SharedArrayBuffer(4))
  : null;

function sleepSync(ms: number): void {
  if (ms <= 0) return;
  if (syncSleepArray) {
    try {
      Atomics.wait(syncSleepArray, 0, 0, ms);
      return;
    } catch {}
  }
  const until = Date.now() + ms;
  while (Date.now() < until) { /* bounded fallback */ }
}

function tomlLockPath(file: string): string {
  const dir = path.dirname(file);
  let canonicalDir = dir;
  try {
    canonicalDir = fs.realpathSync(dir);
  } catch {}
  return path.join(canonicalDir, "." + path.basename(file) + ".sollock");
}

export function parseLockMetadata(raw: string): LockMetadata {
  const lines = raw.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
  if (lines.length > 0) {
    const legacy = LEGACY_LOCK_LINE_RE.exec(lines[0]!);
    if (legacy) {
      const parsedPid = Number(legacy[1]);
      if (Number.isSafeInteger(parsedPid) && parsedPid > 0) {
        const parsedTs = Number(legacy[2]);
        const ts = Number.isSafeInteger(parsedTs) && parsedTs > 0 ? parsedTs : 0;
        const token = legacy[3]!.trim();
        return { pid: parsedPid, ts, token };
      }
    }
  }
  let pid = 0;
  let ts = 0;
  let token = "";
  for (const line of lines) {
    if (line.startsWith("pid=")) {
      if (pid === 0) {
        const parsed = Number(line.slice(4).trim());
        pid = Number.isSafeInteger(parsed) && parsed > 0 ? parsed : 0;
      }
    } else if (line.startsWith("ts=")) {
      if (ts === 0) {
        const parsed = Number(line.slice(3).trim());
        ts = Number.isSafeInteger(parsed) && parsed > 0 ? parsed : 0;
      }
    } else if (line.startsWith("token=")) {
      if (!token) {
        token = line.slice(6).trim();
      }
    }
  }
  return { pid, ts, token };
}

function isProcessAlive(pid: number): boolean {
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

export function readLockFileBytes(lockPath: string, expectedIno?: number): Buffer | null {
  let fd: number | undefined;
  try {
    fd = fs.openSync(lockPath, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) return null;
    if (expectedIno !== undefined && stat.ino !== expectedIno) return null;
    const toRead = stat.size > 0 ? Math.min(stat.size, MAX_LOCK_PREFIX_BYTES) : MAX_LOCK_PREFIX_BYTES;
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

function tryCleanupStaleLock(lockPath: string): boolean {
  try {
    const stat = fs.lstatSync(lockPath);
    if (!stat.isFile()) {
      // Refuse symlinks or special files in place of the sibling lock.
      throw Error("Invalid lock file");
    }
    const ageMs = Date.now() - stat.mtimeMs;
    if (ageMs < DEAD_PID_GRACE_MS) {
      return false;
    }
    // Always read and parse a bounded raw-byte prefix of the lockfile payload BEFORE deciding whether to reap,
    // even for oversized lockfiles (> 512 bytes).
    const initialBytes = readLockFileBytes(lockPath, stat.ino);
    if (initialBytes === null) return false;
    const meta = parseLockMetadata(initialBytes.toString("utf8"));
    const shouldReap = meta.pid > 0
      // Never reap a lock owned by a live PID (including EPERM), regardless of age or file size.
      ? !isProcessAlive(meta.pid)
      // Empty, corrupt, or unparseable payload (no valid PID): reap only once aged >= STALE_LOCK_MS.
      : ageMs >= STALE_LOCK_MS;
    if (!shouldReap) return false;

    // Re-verify inode, mtime, size, and bounded raw byte prefix/metadata immediately before unlinking.
    const after = fs.lstatSync(lockPath);
    if (!after.isFile()) throw Error("Invalid lock file");
    if (after.ino !== stat.ino || after.mtimeMs !== stat.mtimeMs || after.size !== stat.size) {
      return false;
    }
    const recheckBytes = readLockFileBytes(lockPath, stat.ino);
    if (recheckBytes === null || !recheckBytes.equals(initialBytes)) return false;
    const recheckMeta = parseLockMetadata(recheckBytes.toString("utf8"));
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
    const code = (err as NodeJS.ErrnoException)?.code;
    if (code === "ENOENT") return true;
    throw err;
  }
}

function tryAcquireLockOnce(lockPath: string): LockHandle | null {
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
    const code = (err as NodeJS.ErrnoException)?.code;
    if (code === "EEXIST") return null;
    throw err;
  }
}

function verifyLockOwnership(handle: LockHandle): boolean {
  const rawBytes = readLockFileBytes(handle.lockPath, handle.ino);
  if (rawBytes === null) return false;
  return parseLockMetadata(rawBytes.toString("utf8")).token === handle.token;
}

function refreshLockHeartbeat(handle: LockHandle): void {
  try {
    if (verifyLockOwnership(handle)) {
      const now = new Date();
      fs.utimesSync(handle.lockPath, now, now);
    }
  } catch {}
}

function releaseLockHandle(handle: LockHandle): void {
  try {
    if (!verifyLockOwnership(handle)) return;
    const stat = fs.lstatSync(handle.lockPath);
    if (stat.isFile() && stat.ino === handle.ino) {
      fs.unlinkSync(handle.lockPath);
    }
  } catch {}
}

function withTomlFileLockSync<T>(file: string, fn: () => T): T {
  const lockPath = tomlLockPath(file);
  const deadline = Date.now() + LOCK_TIMEOUT_MS;
  let backoff = LOCK_BACKOFF_INITIAL_MS;
  let handle: LockHandle | null = null;
  while (!handle) {
    handle = tryAcquireLockOnce(lockPath);
    if (handle) break;
    if (tryCleanupStaleLock(lockPath)) continue;
    const remaining = deadline - Date.now();
    if (remaining <= 0) throw Error("TOML lock timeout");
    sleepSync(Math.min(backoff, remaining));
    backoff = Math.min(backoff * 2, LOCK_BACKOFF_MAX_MS);
  }
  try {
    return fn();
  } finally {
    releaseLockHandle(handle);
  }
}

async function withTomlFileLockAsync<T>(file: string, fn: () => Promise<T>): Promise<T> {
  const lockPath = tomlLockPath(file);
  const prev = asyncLockQueues.get(lockPath) ?? Promise.resolve();
  let releaseQueue!: () => void;
  const current = new Promise<void>(resolve => { releaseQueue = resolve; });
  const tail = prev.then(() => current, () => current);
  asyncLockQueues.set(lockPath, tail);
  await prev;
  try {
    const deadline = Date.now() + LOCK_TIMEOUT_MS;
    let backoff = LOCK_BACKOFF_INITIAL_MS;
    let handle: LockHandle | null = null;
    while (!handle) {
      handle = tryAcquireLockOnce(lockPath);
      if (handle) break;
      if (tryCleanupStaleLock(lockPath)) continue;
      const remaining = deadline - Date.now();
      if (remaining <= 0) throw Error("TOML lock timeout");
      await new Promise(resolve => setTimeout(resolve, Math.min(backoff, remaining)));
      backoff = Math.min(backoff * 2, LOCK_BACKOFF_MAX_MS);
    }
    const heartbeat = setInterval(() => {
      if (handle) refreshLockHeartbeat(handle);
    }, LOCK_HEARTBEAT_MS);
    heartbeat.unref?.();
    try {
      return await fn();
    } finally {
      clearInterval(heartbeat);
      releaseLockHandle(handle);
    }
  } finally {
    releaseQueue();
    if (asyncLockQueues.get(lockPath) === tail) {
      asyncLockQueues.delete(lockPath);
    }
  }
}

function readConfigState(file: string): ConfigState {
  let text = "";
  let exists = false;
  let mtimeMs = 0;
  let size = 0;
  try {
    const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    try {
      const stat = fs.fstatSync(fd);
      if (!stat.isFile() || stat.nlink !== 1 || stat.size > limit) throw Error();
      const bytes = fs.readFileSync(fd);
      if (bytes.length > limit) throw Error();
      text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes);
      exists = true;
      mtimeMs = stat.mtimeMs;
      size = stat.size;
    } finally { fs.closeSync(fd); }
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
  }
  const revision = createHash("sha256").update(file).update(exists ? "\x01" : "\x00")
    .update(text).digest("hex");
  return { text, revision, exists, mtimeMs, size };
}

function sameConfigState(a: ConfigState, b: ConfigState): boolean {
  return a.revision === b.revision && a.exists === b.exists && a.size === b.size && a.mtimeMs === b.mtimeMs;
}

function readConfig(file: string): Snapshot {
  const { text, revision } = readConfigState(file);
  return { text, revision };
}

// The renderer saves a model and effort together. Respect the saved effort on
// restart only if the current phone route still advertises it. Never revive an
// old provider or load a catalog path from user-controlled TOML.
function acceptsSavedEffort(home: string, args: string[], model: unknown, effort: unknown) {
  if (typeof effort !== "string") return false;
  const cli = (key:string) => {
    const pair = args.find((value,i)=>args[i-1]==="-c" && value.startsWith(key+"="));
    return pair ? JSON.parse(pair.slice(key.length+1)) : undefined;
  };
  try {
    const active = cli("model");
    const catalog = path.join(home, "solnext-models.json");
    if (typeof active !== "string" || (model !== undefined && active !== model) ||
        cli("model_catalog_json") !== catalog) return false;
    const data = JSON.parse(readConfig(catalog).text);
    return data.models.some((item: any) => item.slug === active &&
      item.supported_reasoning_levels?.some((level: any) => level.effort === effort));
  } catch { return false; }
}

// Android supplies initial CLI defaults as -c pairs. CLI values outrank the
// user's config.toml, even after a successful settings write. Let app-server
// read user choices itself, without putting any user data in process arguments.
export function mobileAppServerArgs(args: string[]): string[] {
  const home = process.env.CODEX_HOME;
  if (process.env.SOL_MOBILE !== "1" || !home || !path.isAbsolute(home)) return args;
  const skip = new Set<string>();
  try {
    if (!fs.lstatSync(home).isDirectory()) throw Error();
    const configPath = path.join(home, "config.toml");
    const { text } = withTomlFileLockSync(configPath, () => readConfig(configPath));
    const config = (globalThis as any).Bun.TOML.parse(text);
    const profile = typeof config.profile === "string" ? config.profiles?.[config.profile] : null;
    if (acceptsSavedEffort(home, args, profile?.model ?? config.model,
        profile?.model_reasoning_effort ?? config.model_reasoning_effort)) {
      skip.add("model_reasoning_effort");
    }
    for (const layer of [config, profile]) {
      if (!layer || typeof layer !== "object") continue;
      if (["sandbox_mode", "approval_policy", "permissions", "default_permissions"]
        .some(key => Object.hasOwn(layer, key))) {
        skip.add("sandbox_mode");
        skip.add("approval_policy");
      }
      for (const key of ["shell_tool", "unified_exec"]) {
        if (layer.features && Object.hasOwn(layer.features, key)) skip.add("features." + key);
      }
      if (layer.projects && Object.keys(layer.projects).length) skip.add("projects");
    }
  } catch {
    // A newer CLI may understand a TOML feature the host cannot parse. Never
    // apply a more permissive sandbox or trust override on a failed read.
    skip.add("sandbox_mode");
    skip.add("approval_policy");
    skip.add("projects");
  }
  const result: string[] = [];
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "-c" && i + 1 < args.length) {
      const assignment = args[++i]!;
      const key = assignment.split("=", 1)[0]!.trim();
      const isDefault = key === "model_reasoning_effort" || assignment === 'sandbox_mode="danger-full-access"' ||
        assignment === 'approval_policy="never"' || assignment === "features.shell_tool=true" ||
        assignment === "features.unified_exec=true" ||
        (key === "projects" && assignment.includes('trust_level = "trusted"'));
      if (!isDefault || !skip.has(key)) result.push("-c", assignment);
    } else result.push(args[i]!);
  }
  return result;
}

// Keep comments, quoted keys and other settings byte-for-byte. Parse the
// candidate again: a header-looking line inside a multiline string is data.
function withBrowserDefault(text: string): string | null {
  const parse = (source: string) => (globalThis as any).Bun.TOML.parse(source);
  const key = "open-link-in-target-preference";
  const line = key + ' = "in-app-browser"';
  const original = parse(text);
  const desktop = original.desktop;
  if (desktop !== undefined && (!desktop || typeof desktop !== "object" ||
      Array.isArray(desktop) || Object.hasOwn(desktop, key))) return null;
  const target = { ...original, desktop: { ...desktop, [key]: "in-app-browser" } };
  const eol = text.includes("\r\n") ? "\r\n" : "\n";
  const candidates: string[] = [];
  if (desktop === undefined) {
    candidates.push(text + (text && !text.endsWith("\n") ? eol : "") + "[desktop]" + eol + line + eol);
  } else {
    const header = /^[ \t]*\[[ \t]*(?:desktop|"desktop"|'desktop')[ \t]*\][ \t]*(?:#[^\r\n]*)?(?=\r?$)/m;
    const inline = /^[ \t]*(?:desktop|"desktop"|'desktop')[ \t]*=[ \t]*\{/m;
    candidates.push(text.replace(header, match => match + eol + line));
    candidates.push(text.replace(inline, match => match + line + (Object.keys(desktop).length ? ", " : "")));
    candidates.push("desktop." + line + eol + text);
  }
  for (const candidate of candidates) {
    if (candidate === text || Buffer.byteLength(candidate) > limit) continue;
    try { if (isDeepStrictEqual(parse(candidate), target)) return candidate; }
    catch { /* Try another valid TOML table style. */ }
  }
  return null;
}

export function seedMobileBrowserPreference(): boolean {
  const home = process.env.CODEX_HOME;
  if (process.env.SOL_MOBILE !== "1" || !home || !path.isAbsolute(home)) return false;
  const file = path.join(home, "config.toml");
  try {
    if (!fs.lstatSync(home).isDirectory()) return false;
    return withTomlFileLockSync(file, () => {
      for (let attempt = 0; attempt < 3; attempt++) {
        let temp: string | undefined;
        try {
          const before = readConfigState(file);
          const next = withBrowserDefault(before.text);
          if (!next) return false;
          const name = path.join(home, ".browser-" + randomUUID() + ".tmp");
          const fd = fs.openSync(name, "wx", 0o600);
          temp = name;
          try {
            fs.writeFileSync(fd, next);
            fs.fsyncSync(fd);
          } finally { fs.closeSync(fd); }
          const current = readConfigState(file);
          if (!sameConfigState(before, current)) {
            // Re-read and merge if another process (e.g. Kotlin) updated config.toml concurrently.
            continue;
          }
          fs.renameSync(name, file);
          temp = undefined;
          return true;
        } finally {
          if (temp) try { fs.unlinkSync(temp); } catch {}
        }
      }
      return false;
    });
  } catch { return false; }
}

export function readMobileLocalePreference(): { override: string | null; revision: string } {
  const home = process.env.CODEX_HOME;
  if (!home || !path.isAbsolute(home)) return { override: null, revision: "" };
  try {
    if (!fs.lstatSync(home).isDirectory()) return { override: null, revision: "" };
    const configPath = path.join(home, "config.toml");
    const snapshot = withTomlFileLockSync(configPath, () => readConfig(configPath));
    let override: string | null = null;
    if (snapshot.text.trim()) {
      const parser = (globalThis as any).Bun?.TOML;
      if (typeof parser?.parse === "function") {
        const parsed = parser.parse(snapshot.text);
        const raw = parsed?.desktop?.localeOverride;
        if (typeof raw === "string" && raw.trim()) {
          override = raw.trim();
        }
      }
    }
    return { override, revision: snapshot.revision };
  } catch {
    return { override: null, revision: "" };
  }
}

// This IPC accepts no pathname. The authenticated mobile runtime owns one
// CODEX_HOME for its full lifetime. Never log parser errors or file contents.
export async function mobileConfig(command: unknown): Promise<Result> {
  const unavailable = { ok: false, reason: "unavailable" } as const;
  const home = process.env.CODEX_HOME;
  if (process.env.SOL_MOBILE !== "1" || !home || !path.isAbsolute(home) ||
      !command || typeof command !== "object") return unavailable;
  const request = command as Record<string, unknown>;
  const file = path.join(home, "config.toml");
  try {
    if (!fs.lstatSync(home).isDirectory()) return unavailable;
    if (request.action === "read" && Object.keys(request).length === 1) {
      return await withTomlFileLockAsync(file, async () => {
        if (process.env.CODEX_HOME !== home || !fs.lstatSync(home).isDirectory()) return unavailable;
        return { ok: true, snapshot: readConfig(file) };
      });
    }
    const { text, revision } = request;
    if (request.action !== "write" || Object.keys(request).length !== 3 ||
        typeof text !== "string" || typeof revision !== "string") return unavailable;
    if (Buffer.byteLength(text) > limit) return { ok: false, reason: "size" };
    const parser = (globalThis as any).Bun?.TOML;
    if (typeof parser?.parse !== "function") return unavailable;
    try { parser.parse(text); }
    catch { return { ok: false, reason: "invalid" }; }

    return await withTomlFileLockAsync(file, async () => {
      if (process.env.CODEX_HOME !== home || !fs.lstatSync(home).isDirectory()) return unavailable;
      const before = readConfigState(file);
      if (before.revision !== revision) return { ok: false, reason: "conflict" };

      const temp = path.join(home, ".config-" + randomUUID() + ".tmp");
      const output = await fs.promises.open(temp, "wx", 0o600);
      try {
        try {
          await output.writeFile(text, "utf8");
          await output.sync();
        } finally { await output.close(); }
        // No await between the final revision/stat verification and atomic replacement.
        if (process.env.CODEX_HOME !== home || !fs.lstatSync(home).isDirectory()) return unavailable;
        const current = readConfigState(file);
        if (!sameConfigState(before, current)) return { ok: false, reason: "conflict" };
        fs.renameSync(temp, file);
        const snapshot = readConfig(file);
        if (snapshot.text !== text) return { ok: false, reason: "conflict" };
        return { ok: true, snapshot };
      } finally {
        await fs.promises.unlink(temp).catch(() => {});
      }
    });
  } catch { return unavailable; }
}
