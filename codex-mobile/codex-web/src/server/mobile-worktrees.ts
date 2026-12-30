// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { execFile } from "node:child_process";
import fs from "node:fs/promises";
import path from "node:path";
import { promisify } from "node:util";

export type ProjectCreation = {
  kind: "folder" | "git" | "worktree";
  directory: string;
  name: string;
};

export type ProjectResult =
  | { path: string }
  | { error: "name" | "workspace" | "exists" | "repository" | "filters" | "storage" | "git" | "connection" };

// Unlike the read-only device browser, this endpoint only creates direct children
// of real, visible folders under this account's workspace. Never accept a Git
// command, environment variable, revision or absolute destination from the page.
function inWorkspace(root: string, directory: string): boolean {
  return directory === root || (directory.startsWith(root + path.sep) &&
    path.relative(root, directory).split(path.sep).every(part => !part.startsWith(".")));
}

const run = promisify(execFile);
async function git(cwd: string, args: string[]): Promise<string> {
  const env: NodeJS.ProcessEnv = {
    GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null",
    GIT_TERMINAL_PROMPT: "0", GIT_NO_LAZY_FETCH: "1", GIT_ALLOW_PROTOCOL: "",
    LC_ALL: "C.UTF-8",
  };
  // Keep the Android executable dispatcher working without exposing model
  // credentials, session tokens, proxy configuration or the desktop IPC.
  for (const key of ["PATH", "PREFIX", "TMPDIR", "HOME", "ANDROID_ROOT", "ANDROID_DATA",
    "SOL_TERMUX_PREFIX", "SOL_NATIVE_LIB_DIR", "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR"]) {
    if (process.env[key]) env[key] = process.env[key];
  }
  const binary = env.SOL_TERMUX_PREFIX ? path.join(env.SOL_TERMUX_PREFIX, "bin", "git") : "git";
  const result = await run(binary, [
    "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false",
    "-c", "submodule.recurse=false", "-c", "gc.auto=0", ...args,
  ], { cwd, env, timeout: 60_000, maxBuffer: 64 * 1024, encoding: "utf8" });
  return result.stdout.trimEnd();
}

export async function createMobileProject(
  request: unknown,
  connected: () => boolean,
): Promise<ProjectResult> {
  if (process.env.SOL_MOBILE !== "1" || !connected()) return { error: "connection" };
  const { directory, kind, name } = (request ?? {}) as Partial<ProjectCreation>;
  if (typeof directory !== "string" || !path.isAbsolute(directory) ||
      (kind !== "folder" && kind !== "git" && kind !== "worktree")) return { error: "workspace" };
  if (typeof name !== "string" || !name || name !== name.trim() || name.startsWith(".") ||
      /[\/\\\x00-\x1f\x7f]/.test(name) || Buffer.byteLength(name) > 180) return { error: "name" };

  const root = process.env.CODEX_WEB_WORKSPACE;
  if (!root || !path.isAbsolute(root)) return { error: "workspace" };
  const workspace = await fs.realpath(root).catch(() => null);
  const source = await fs.realpath(directory).catch(() => null);
  if (!workspace || workspace === "/" || !source || directory !== source ||
      !inWorkspace(workspace, source)) return { error: "workspace" };

  const worktree = kind === "worktree";
  const parent = worktree ? path.dirname(source) : source;
  if (!inWorkspace(workspace, parent)) return { error: "workspace" };
  const target = path.join(parent, name);
  let commit: string | undefined;
  if (worktree) {
    // A linked .git file can redirect writes to a different account. Only
    // allow a primary, non-bare checkout with its own Git metadata and HEAD.
    const metadata = path.join(source, ".git");
    if (!(await fs.lstat(metadata).catch(() => null))?.isDirectory()) return { error: "repository" };
    const metadataSafe = await fs.lstat(path.join(metadata, "worktrees")).then(
      info => info.isDirectory(),
      (err: NodeJS.ErrnoException) => err.code === "ENOENT",
    );
    if (!metadataSafe) return { error: "repository" };
    const state = await git(source, ["rev-parse", "--show-toplevel", "--absolute-git-dir",
      "--path-format=absolute", "--git-common-dir", "--verify", "HEAD^{commit}"]).catch(() => "");
    const [top, gitDir, common, head] = state.split("\n");
    if (top !== source || gitDir !== metadata || common !== metadata ||
        !head || !/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(head)) return { error: "repository" };
    // Custom filters can invoke a local program during checkout. Leave those
    // repositories to the project's explicit, user-controlled terminal flow.
    const keys = await git(source, ["config", "-z", "--name-only", "--list"]).catch(() => null);
    if (keys === null) return { error: "git" };
    if (keys.split("\0").some(key => /^filter\..+\.(?:smudge|clean|process)$/i.test(key)))
      return { error: "filters" };
    commit = head;
  }

  // Reserve the exact destination first. Git accepts an existing empty folder
  // by default, which must never silently claim one owned by the user.
  if (await fs.realpath(parent).catch(() => null) !== parent) return { error: "workspace" };
  if (!connected()) return { error: "connection" };
  try {
    await fs.mkdir(target, { mode: 0o700 });
  } catch (err) {
    return { error: (err as NodeJS.ErrnoException).code === "EEXIST" ? "exists" : "storage" };
  }
  if (kind === "folder") return { path: target };

  const created = await fs.lstat(target).catch(() => null);
  if (!created?.isDirectory() || await fs.realpath(target).catch(() => null) !== target)
    return { error: "workspace" };
  try {
    if (!connected()) throw Error("Disconnected");
    if (commit) await git(source, ["worktree", "add", "--quiet", "--detach", "--", target, commit]);
    else await git(target, ["init", "--quiet", "--initial-branch=main"]);
    return { path: target };
  } catch {
    // Clean up only our still-empty reservation. Never erase partial Git data,
    // retry a failed operation or remove a folder replaced by another process.
    const current = await fs.lstat(target).catch(() => null);
    if (current?.dev === created.dev && current.ino === created.ino)
      await fs.rmdir(target).catch(() => {});
    return { error: connected() ? "git" : "connection" };
  }
}
