import { expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, renameSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { gitConfigTargets, subscribe, watchGitConfig } from "../codex-web/src/server/electron/parcel-watcher";

async function fixture(run: (root: string) => Promise<void>) {
  const dir = mkdtempSync(join(tmpdir(), "solnext-watch-"));
  try {
    mkdirSync(join(dir, "repo"));
    await run(join(dir, "repo"));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

async function observe(root: string, ignore: string[] = []) {
  const events: string[] = [];
  let failure: Error | null = null;
  const sub = await subscribe(root, (error, batch) => {
    if (error) failure = error;
    events.push(...batch.map(({ type, path }) => type + " " + path));
  }, { backend: "inotify", ignore });
  return {
    events, ...sub,
    async wait(type: string, path: string) {
      const target = type + " " + path;
      const until = Date.now() + 1500;
      while (!failure && !events.includes(target) && Date.now() < until) await Bun.sleep(15);
      if (failure) throw failure;
      expect(events).toContain(target);
    },
  };
}

test("Git worktree reports file edits and moves, including a new nested directory", () =>
  fixture(async (root) => {
    const git = (...args: string[]) => {
      const result = Bun.spawnSync(["git", "-C", root, ...args]);
      expect(result.exitCode).toBe(0);
      return result.stdout.toString();
    };
    git("init", "-q");
    const file = join(root, "src", "a.ts");
    mkdirSync(join(root, "src"));
    writeFileSync(file, "a");
    git("add", "src/a.ts");
    const sub = await observe(root, [join(root, ".git")]);
    try {
      writeFileSync(file, "b");
      await sub.wait("update", file);
      expect(git("status", "--porcelain")).toContain("AM src/a.ts");
      const dir = join(root, "new");
      mkdirSync(join(dir, "deep"), { recursive: true });
      await sub.wait("create", dir);
      const dest = join(dir, "deep", "b.ts");
      renameSync(file, dest);
      await sub.wait("delete", file);
      await sub.wait("create", dest);
      expect(git("status", "--porcelain", "-uall")).toContain("?? new/deep/b.ts");
      renameSync(dir, join(root, "moved"));
      await sub.wait("delete", dir);
      await sub.wait("create", join(root, "moved"));
      const moved = join(root, "moved", "deep", "b.ts");
      writeFileSync(moved, "c");
      await sub.wait("update", moved);
      rmSync(moved);
      await sub.wait("delete", moved);
      expect(sub.events.some((event) => event.includes("/.git/"))).toBe(false);
    } finally {
      await sub.unsubscribe();
    }
  }));

test("ignores pruned, escaped and linked directories, reports root removal, releases watches", () =>
  fixture(async (root) => {
    const outside = resolve(root, "../outside");
    mkdirSync(outside);
    symlinkSync(outside, join(root, "link"));
    for (const dir of [".git", "node_modules", "out", "file[1]", "file[2]"]) mkdirSync(join(root, dir));
    const sub = await observe(root, [join(root, "out"), "file\\[1\\]{,/**}", "@(file\\[2\\])/**"]);
    try {
      for (const dir of [".git", "node_modules", "out", "file[1]", "file[2]", "link"])
        writeFileSync(join(root, dir, "ignore"), "ignore");
      const visible = join(root, "visible");
      writeFileSync(visible, "created");
      await sub.wait("create", visible);
      expect(sub.events.filter((event) => event.includes("ignore"))).toEqual([]);
      rmSync(root, { recursive: true });
      await sub.wait("delete", root);
    } finally {
      await sub.unsubscribe();
      await sub.unsubscribe();
    }
    const count = sub.events.length;
    mkdirSync(root);
    writeFileSync(join(root, "late"), "late");
    await Bun.sleep(100);
    expect(sub.events).toHaveLength(count);
  }));

test("metadata watch on .git itself is active", () =>
  fixture(async (root) => {
    const metadata = join(root, ".git");
    mkdirSync(join(metadata, "refs", "heads"), { recursive: true });
    const sub = await observe(metadata);
    try {
      const branch = join(metadata, "refs", "heads", "demo");
      writeFileSync(branch, "ref");
      await sub.wait("create", branch);
    } finally {
      await sub.unsubscribe();
    }
  }));

test("replacing a watched subtree in one batch reattaches to the new directory inode", () =>
  fixture(async (root) => {
    const dir = join(root, "src");
    mkdirSync(dir);
    const sub = await observe(root);
    try {
      renameSync(dir, resolve(root, "../old-src"));
      mkdirSync(dir);
      await sub.wait("update", dir);
      const child = join(dir, "after");
      writeFileSync(child, "after");
      await sub.wait("create", child);
    } finally {
      await sub.unsubscribe();
    }
  }));

test("Git config watches exact files, not inaccessible ancestors, and bounds the path set", () => {
  const path = "/data/user/0/app/home/.gitconfig";
  expect([...gitConfigTargets([path, path])]).toEqual([[path, new Set([path])]]);
  expect(() => gitConfigTargets(["relative"])).toThrow();
  expect(() => gitConfigTargets(Array.from({ length: 257 }, (_, i) => "/config" + i))).toThrow();
});

test("a missing Git exclude file can appear, be replaced and disappear without leaks", () =>
  fixture(async (root) => {
    const git = (...args: string[]) => Bun.spawnSync(["git", "-C", root, ...args]);
    expect(git("init", "-q").exitCode).toBe(0);
    const info = join(root, ".git", "info");
    const path = join(info, "exclude");
    rmSync(info, { recursive: true, force: true });
    const events: string[][] = [];
    const sub = await watchGitConfig({ path, recursive: false,
      onChange: ({ changedPaths }) => events.push(changedPaths) });
    async function wait(count: number) {
      const until = Date.now() + 2500;
      while (events.length < count && Date.now() < until) await Bun.sleep(25);
      expect(events).toHaveLength(count);
      expect(events[count - 1]).toEqual([path]);
    }
    try {
      mkdirSync(info);
      writeFileSync(path, "temp-a\n");
      await wait(1);
      expect(git("check-ignore", "-q", "temp-a").exitCode).toBe(0);
      writeFileSync(path + ".lock", "temp-b\n");
      renameSync(path + ".lock", path);
      await wait(2);
      expect(git("check-ignore", "-q", "temp-a").exitCode).toBe(1);
      expect(git("check-ignore", "-q", "temp-b").exitCode).toBe(0);
      rmSync(path);
      await wait(3);
    } finally {
      await sub.dispose();
      await sub.dispose();
    }
    expect(await sub.closed).toEqual({ reason: "disposed" });
    writeFileSync(path, "temp-c\n");
    await Bun.sleep(850);
    expect(events).toHaveLength(3);
  }), 10000);

test("Git config watcher propagates real I/O errors at startup and during recovery", () =>
  fixture(async (root) => {
    const path = join(root, "loop");
    const options = { path, recursive: false, onChange: () => {} };
    const sub = await watchGitConfig(options);
    try {
      symlinkSync(path, path);
      await expect(watchGitConfig(options)).rejects.toMatchObject({ code: "ELOOP" });
      const result = await Promise.race([sub.closed, Bun.sleep(2500)]);
      expect(result).toMatchObject({ reason: "watch-error", error: { code: "ELOOP" } });
    } finally {
      await sub.dispose();
    }
  }));
