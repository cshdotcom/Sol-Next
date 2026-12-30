// The desktop Git worker uses @parcel/watcher.subscribe on Linux. The Android
// runtime has Bun's fs.watch (inotify), but no native Parcel addon.
import { watch, type FSWatcher } from "node:fs";
import { lstat, readdir, stat } from "node:fs/promises";
import { basename, dirname, isAbsolute, resolve } from "node:path";

type Change = { path: string; type: "create" | "update" | "delete" };
type Directory = { handle: FSWatcher; names: Set<string>; ino: number };
type Options = { backend?: string; ignore?: string[] };

function missing(error: unknown) {
  return ["ENOENT", "ENOTDIR"].includes((error as NodeJS.ErrnoException)?.code ?? "");
}

// Android can stat a Git config file under its own UID without being allowed
// to open an inotify watch on every parent, e.g. /data/user. These are exact
// filenames from Git's config discovery, never a recursive directory scan.
const MAX_CONFIG_FILES = 256;
let activeConfigFiles = 0;

export function gitConfigTargets(paths: string[]) {
  const targets = new Map<string, Set<string>>();
  for (const path of paths) {
    if (!isAbsolute(path) || path.includes("\0")) throw Error("Invalid Git config path");
    // Preserve '..' through symlinks, as Git and stat resolve them on the device.
    targets.set(path, new Set([path]));
    if (targets.size > MAX_CONFIG_FILES) throw Error("Too many Git config paths");
  }
  return targets;
}

async function configStamp(path: string) {
  try {
    // Follow the entire path each time. Atomic swaps of a parent or a symlink
    // and edits of a linked file must all invalidate Git's ignore policy.
    const s = await stat(path, { bigint: true });
    return [s.dev, s.ino, s.mode, s.size, s.mtimeNs, s.ctimeNs].join(":");
  } catch (error) {
    if (missing(error)) return "missing";
    // A system-wide optional config may be inaccessible to the Android UID.
    // Detect changes to access as well as file creation/deletion. Other I/O
    // errors are actual watch failures and must reach the desktop retry path.
    const code = (error as NodeJS.ErrnoException).code;
    if (code === "EACCES" || code === "EPERM") return "inaccessible";
    throw error;
  }
}

type ConfigWatch = {
  path: string;
  recursive: boolean;
  onChange: (event: { changedPaths: string[] }) => void;
};
type ConfigClosed = { reason: "disposed" } | { reason: "watch-error"; error: unknown };

// The desktop already shares its metadata watch per host/path across all
// subscribers. One pending stat per distinct config file, no queued polls.
export async function watchGitConfig({ path, recursive, onChange }: ConfigWatch) {
  if (recursive || !isAbsolute(path)) throw Error("Expected an absolute Git config file");
  if (activeConfigFiles >= MAX_CONFIG_FILES) throw Error("Git config watch limit reached");
  activeConfigFiles++;
  let stamp: string;
  try {
    stamp = await configStamp(path);
  } catch (error) {
    activeConfigFiles--;
    throw error;
  }
  let stopped = false;
  let timer: ReturnType<typeof setTimeout>;
  let finish!: (reason: ConfigClosed) => void;
  const closed = new Promise<ConfigClosed>((resolve) => { finish = resolve });
  function stop(reason: ConfigClosed) {
    if (stopped) return;
    stopped = true;
    clearTimeout(timer);
    activeConfigFiles--;
    finish(reason);
  }
  function schedule() {
    if (stopped) return;
    timer = setTimeout(async () => {
      try {
        const next = await configStamp(path);
        if (!stopped && next !== stamp) {
          stamp = next;
          onChange({ changedPaths: [path] });
        }
        schedule();
      } catch (error) {
        stop({ reason: "watch-error", error });
      }
    }, 750);
    timer.unref?.();
  }
  schedule();
  return {
    path, coverage: { recursive: false, typedPathChanges: false }, closed,
    dispose: async () => stop({ reason: "disposed" }),
  };
}

export async function subscribe(
  path: string,
  callback: (error: Error | null, events: Change[]) => void,
  options: Options = {},
) {
  const root = resolve(path);
  // Both desktop spellings encode a single literal directory, not a glob
  // that should be expanded by the Android worker.
  const ignored = new Set((options.ignore ?? []).map((name) => {
    if (name.startsWith("@(") && name.endsWith(")/**"))
      return resolve(root, name.slice(2, -4).replace(/\\x5c|\\(.)/g, (_, c) => c ?? "\\"));
    return resolve(root, name.endsWith("{,/**}") ? name.slice(0, -6).replace(/\\(.)/g, "$1") : name);
  }));
  const skip = (dir: string, name: string) =>
    name === ".git" || name === "node_modules" || ignored.has(resolve(dir, name));
  const dirs = new Map<string, Directory>();
  const dirty = new Set<string>();
  let timer: ReturnType<typeof setTimeout> | undefined;
  let closed = false;
  let busy = true;
  let parent: FSWatcher | undefined;

  async function unsubscribe() {
    closed = true;
    clearTimeout(timer);
    parent?.close();
    for (const { handle } of dirs.values()) handle.close();
    dirs.clear();
    dirty.clear();
  }

  function fail(error: Error) {
    if (closed) return;
    void unsubscribe();
    callback(error, []);
  }

  function schedule() {
    if (dirty.size && !busy && !timer) timer = setTimeout(() => flush().catch(fail), 28);
  }

  function queue(file: string) {
    if (closed) return;
    dirty.add(file);
    schedule();
  }

  // A moved directory retains its old inotify descriptor. Drop the subtree
  // before attaching watches at its destination.
  function drop(dir: string) {
    const state = dirs.get(dir);
    if (!state) return;
    dirs.delete(dir);
    state.handle.close();
    for (const name of state.names) drop(resolve(dir, name));
  }

  async function attach(start: string) {
    const pending = [start];
    // Bound concurrent directory reads and yield to the worker between batches.
    while (pending.length && !closed) {
      await Promise.all(pending.splice(-12).map(async (dir) => {
        if (dirs.has(dir)) return;
        try {
          const info = await lstat(dir);
          if (closed || !info.isDirectory()) return;
          const names = new Set<string>();
          const handle = watch(dir, { persistent: false }, (_, name) => {
            if (dirs.get(dir)?.handle !== handle) return;
            if (!name) return queue(dir);
            if (!name.includes("/") && !skip(dir, name)) queue(resolve(dir, name));
          });
          handle.on("error", fail);
          dirs.set(dir, { handle, names, ino: info.ino });
          const entries = await readdir(dir, { withFileTypes: true });
          if (closed) return;
          for (const entry of entries) {
            if (skip(dir, entry.name)) continue;
            names.add(entry.name);
            if (entry.isDirectory()) pending.push(resolve(dir, entry.name));
          }
        } catch (error) {
          drop(dir);
          if (dir === root || !missing(error)) throw error;
        }
      }));
    }
  }

  async function flush() {
    busy = true;
    timer = undefined;
    const paths = [...dirty];
    dirty.clear();
    const changes: Change[] = [];
    for (const file of paths) {
      if (closed) return;
      const names = dirs.get(dirname(file))?.names;
      const name = basename(file);
      if (!names && file !== root) continue;
      const known = file === root || names?.has(name);
      const stat = await lstat(file).catch((error) => {
        if (!missing(error)) throw error;
        return null;
      });
      if (!stat && !known) continue;
      // An atomic replacement may still exist under the original path, but
      // Linux keeps watching the old inode unless the handle is refreshed.
      if (stat?.isDirectory() && dirs.get(file)?.ino === stat.ino) continue;
      drop(file);
      if (stat) names?.add(name);
      else names?.delete(name);
      if (stat?.isDirectory() && !dirs.has(file)) await attach(file);
      changes.push({ path: file, type: !stat ? "delete" : known ? "update" : "create" });
    }
    if (changes.length && !closed) callback(null, changes);
    busy = false;
    schedule();
  }

  try {
    if (!(await lstat(root)).isDirectory()) throw new Error("Watch target must be a directory");
    parent = watch(dirname(root), { persistent: false }, (_, name) => {
      if (name === basename(root)) queue(root);
    });
    parent.on("error", fail);
    await attach(root);
    busy = false;
    schedule();
    return { unsubscribe };
  } catch (error) {
    await unsubscribe();
    throw error;
  }
}
