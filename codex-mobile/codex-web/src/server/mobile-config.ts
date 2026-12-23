import { createHash, randomUUID } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { isDeepStrictEqual } from "node:util";

const limit = 512 * 1024;
type Snapshot = { text: string; revision: string };
type Result = { ok: true; snapshot: Snapshot } |
  { ok: false; reason: "invalid" | "conflict" | "size" | "unavailable" };

function readConfig(file: string): Snapshot {
  let text = "";
  let exists = false;
  try {
    const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    try {
      const stat = fs.fstatSync(fd);
      if (!stat.isFile() || stat.nlink !== 1 || stat.size > limit) throw Error();
      const bytes = fs.readFileSync(fd);
      if (bytes.length > limit) throw Error();
      text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes);
      exists = true;
    } finally { fs.closeSync(fd); }
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
  }
  const revision = createHash("sha256").update(file).update(exists ? "\x01" : "\x00")
    .update(text).digest("hex");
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
    const { text } = readConfig(path.join(home, "config.toml"));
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
  let temp: string | undefined;
  try {
    if (!fs.lstatSync(home).isDirectory()) return false;
    const before = readConfig(file);
    const next = withBrowserDefault(before.text);
    if (!next) return false;
    const name = path.join(home, ".browser-" + randomUUID() + ".tmp");
    const fd = fs.openSync(name, "wx", 0o600);
    temp = name;
    try {
      fs.writeFileSync(fd, next);
      fs.fsyncSync(fd);
    } finally { fs.closeSync(fd); }
    if (readConfig(file).revision !== before.revision) return false;
    fs.renameSync(name, file);
    temp = undefined;
    return true;
  } catch { return false; }
  finally { if (temp) try { fs.unlinkSync(temp); } catch {} }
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
      return { ok: true, snapshot: readConfig(file) };
    }
    const { text, revision } = request;
    if (request.action !== "write" || Object.keys(request).length !== 3 ||
        typeof text !== "string" || typeof revision !== "string") return unavailable;
    if (Buffer.byteLength(text) > limit) return { ok: false, reason: "size" };
    const parser = (globalThis as any).Bun?.TOML;
    if (typeof parser?.parse !== "function") return unavailable;
    try { parser.parse(text); }
    catch { return { ok: false, reason: "invalid" }; }

    const temp = path.join(home, ".config-" + randomUUID() + ".tmp");
    const output = await fs.promises.open(temp, "wx", 0o600);
    try {
      try {
        await output.writeFile(text, "utf8");
        await output.sync();
      } finally { await output.close(); }
      // No await between the final revision check and atomic replacement.
      if (process.env.CODEX_HOME !== home || !fs.lstatSync(home).isDirectory()) return unavailable;
      if (readConfig(file).revision !== revision) return { ok: false, reason: "conflict" };
      fs.renameSync(temp, file);
      const snapshot = readConfig(file);
      if (snapshot.text !== text) return { ok: false, reason: "conflict" };
      return { ok: true, snapshot };
    } finally {
      await fs.promises.unlink(temp).catch(() => {});
    }
  } catch { return unavailable; }
}
