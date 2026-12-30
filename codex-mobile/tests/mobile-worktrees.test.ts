// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { beforeEach, afterEach, expect, test } from "bun:test";
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { BrowserWindow } from "../codex-web/src/server/electron";
import { createMobileProject, type ProjectCreation } from "../codex-web/src/server/mobile-worktrees";

const bridge = (globalThis as any).__codexElectronIpcBridge;
const keys = ["SOL_MOBILE", "CODEX_WEB_WORKSPACE", "SOL_TERMUX_PREFIX"];
let original: Record<string, string | undefined>;
let send: unknown;
let folder: string, workspace: string, project: string;
let window: BrowserWindow;

beforeEach(() => {
  original = Object.fromEntries(keys.map(k => [k, process.env[k]]));
  folder = realpathSync(mkdtempSync(join(tmpdir(), "mobile-project-")));
  workspace = join(folder, "workspace");
  project = join(workspace, "阅读 log");
  mkdirSync(workspace);
  process.env.CODEX_WEB_WORKSPACE = workspace;
  process.env.SOL_MOBILE = "1";
  // Use the host Git executable when running outside Android.
  if (!process.env.ANDROID_ROOT) delete process.env.SOL_TERMUX_PREFIX;
  window = new BrowserWindow({show: false});
  window.focus();
  send = bridge.sendToRenderer;
  bridge.sendToRenderer = () => {};
});

afterEach(() => {
  window.destroy();
  bridge.sendToRenderer = send;
  for (const key of keys) {
    if (original[key] === undefined) delete process.env[key];
    else process.env[key] = original[key];
  }
  rmSync(folder, {recursive:true, force:true});
});

const create = (kind: ProjectCreation["kind"], name: string, directory = workspace) =>
  bridge.handleRendererInvoke("solnext:create-project", [{kind, name, directory}], window.id);

function git(cwd: string, ...args: string[]) {
  return execFileSync("git", ["-c", "user.email=local@example.invalid", "-c", "user.name=QA",
    "-c", "commit.gpgSign=false", ...args], {cwd, encoding:"utf8", env:{
      ...process.env, GIT_CONFIG_NOSYSTEM:"1", GIT_CONFIG_GLOBAL:"/dev/null", GIT_ALLOW_PROTOCOL:"",
    }}).trim();
}

test("mobile picker creates an empty folder or a private Git project on main, without committing", async () => {
  expect(await create("folder", "日记")).toEqual({path: join(workspace, "日记")});
  expect(readdirSync(join(workspace, "日记"))).toEqual([]);
  expect(await create("git", "阅读 log")).toEqual({path: project});
  expect(git(project, "symbolic-ref", "--short", "HEAD")).toBe("main");
  expect(await create("worktree", "独立", project)).toEqual({error:"repository"});
  expect(existsSync(join(workspace, "独立"))).toBeFalse();
});

test("worktree checks out only the committed revision, leaves dirty main untouched and skips checkout hooks", async () => {
  expect(await create("git", "阅读 log")).toEqual({path:project});
  const main = join(project, "README.md");
  writeFileSync(main, "week 42");
  git(project, "add", "README.md");
  git(project, "commit", "--quiet", "-m", "init");
  writeFileSync(main, "uncommitted");
  const marker = join(folder, "must-not-run");
  const hooks = join(project, ".git", "hooks");
  mkdirSync(hooks, {recursive:true});
  writeFileSync(join(hooks, "post-checkout"), '#!/bin/sh\n: > "' + marker + '"\n', {mode:0o700});
  const next = join(workspace, "第二 周");
  expect(await create("worktree", "第二 周", project)).toEqual({path:next});
  expect(readFileSync(join(next, "README.md"), "utf8")).toBe("week 42");
  expect(readFileSync(main, "utf8")).toBe("uncommitted");
  expect(git(next, "rev-parse", "HEAD")).toBe(git(project, "rev-parse", "HEAD"));
  expect(git(next, "rev-parse", "--abbrev-ref", "HEAD")).toBe("HEAD");
  expect(git(project, "worktree", "list", "--porcelain")).toContain("worktree " + next);
  expect(existsSync(marker)).toBeFalse();
  expect(await create("worktree", "other", next)).toEqual({error:"repository"});
  expect(await create("worktree", "第二 周", project)).toEqual({error:"exists"});
  expect(git(project, "worktree", "list", "--porcelain").match(/^worktree /gm)?.length).toBe(2);
});

test("only fresh single names are accepted even if the destination exists and is empty", async () => {
  for (const name of ["", " ", "..", ".", ".git", ".config", "/tmp", "q/b", "q\\b", "a\0x", "a\nb", "字".repeat(64)]) {
    expect(await create("folder", name)).toEqual({error:"name"});
  }
  const all = await Promise.all([create("folder","new"), create("folder","new")]);
  expect(all).toContainEqual({path:join(workspace,"new")});
  expect(all).toContainEqual({error:"exists"});
  expect(await create("git","new")).toEqual({error:"exists"});
  expect(readdirSync(join(workspace,"new"))).toEqual([]);
});

test("reject parent traversal, symlink redirects, linked and external git metadata", async () => {
  const outside = join(folder, "workspace-copy");
  mkdirSync(outside);
  const link = join(workspace, "link");
  symlinkSync(outside, link);
  const hidden = join(workspace, ".internal");
  mkdirSync(hidden);
  for (const dir of [link, outside, folder, hidden, workspace + "/../workspace"]) {
    expect(await create("folder","blocked",dir)).toEqual({error:"workspace"});
  }
  expect(await create("worktree","external",workspace)).toEqual({error:"workspace"});
  expect(await create("folder","阅读 log")).toEqual({path:project});
  symlinkSync(outside,join(project,".git"));
  expect(await create("worktree","external",project)).toEqual({error:"repository"});
  expect(readdirSync(outside)).toEqual([]);
});

test("background, disconnected, wrong session and non-mobile requests cannot create projects", async () => {
  const other = new BrowserWindow();
  try {
    other.focus();
    expect(await create("git","no")).toEqual({error:"connection"});
  } finally { other.destroy(); }
  window.focus();
  let active = true;
  expect(await createMobileProject({kind:"folder", directory:workspace, name:"no"}, () => {
    const result = active;
    active = false;
    return result;
  })).toEqual({error:"connection"});
  bridge.sendToRenderer = undefined;
  expect(await create("folder","none")).toEqual({error:"connection"});
  bridge.sendToRenderer = () => {};
  process.env.SOL_MOBILE = "0";
  expect(await create("folder","none")).toEqual({error:"connection"});
  expect(readdirSync(workspace)).toEqual([]);
});

test("custom checkout filters and redirected metadata are rejected before reserving the sibling folder", async () => {
  expect(await create("git", "阅读 log")).toEqual({path: project});
  git(project, "commit", "--allow-empty", "--quiet", "-m", "initial");
  git(project, "config", "filter.example.smudge", "cat");
  expect(await create("worktree", "next", project)).toEqual({ error: "filters" });
  git(project, "config", "--unset", "filter.example.smudge");
  const other = join(folder, "other");
  mkdirSync(other);
  symlinkSync(other, join(project, ".git", "worktrees"));
  expect(await create("worktree", "next", project)).toEqual({ error: "repository" });
  expect(existsSync(join(workspace, "next"))).toBeFalse();
  expect(readdirSync(other)).toEqual([]);
});
