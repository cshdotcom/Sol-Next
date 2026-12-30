import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { Script } from "node:vm";
import { patchGitWatch } from "../git-watch-patches.mjs";

test("Git watch patch only accepts pinned worker builds", () => {
  expect(patchGitWatch("app.js", "other")).toBe("other");
  expect(() => patchGitWatch("worker.js", "unknown")).toThrow();
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned Git worker dispatches only local config files to the adapter", () => {
  const file = ".vite/build/worker.js";
  const input = readFileSync(join(runtime!, "scratch/asar", file), "utf8");
  const output = patchGitWatch(file, input);
  new Script(output);
  expect(patchGitWatch(file, output)).toBe(output);
  expect(() => patchGitWatch(file, output + " ")).toThrow();
  expect(() => patchGitWatch(file, output.replace("&&t.mobileGitConfig", ""))).toThrow();
  const dispatch = output.match(/startMetadataWatch:(\(e,t\)=>.+?),startWorkingTreeWatch:/)![1];
  const marker = output.match(/path:e.watchPath,recursive:e.recursive,(\.\.\..+?),renameEventHandling:/)![1];
  const context = {
    process: { platform: "linux" },
    require: (name: string) => {
      expect(name).toBe("@parcel/watcher");
      return { watchGitConfig: () => "config" };
    },
    ww: () => "recursive",
    i: { startFileWatch: () => "local" },
  };
  const start = new Script("(" + dispatch + ")").runInNewContext(context);
  const mark = new Script("(function(e){return {recursive:e.recursive," + marker + "}})").runInNewContext(context);
  const local = { isLocal: true };
  const remote = { isLocal: false, startFileWatch: () => "remote" };
  const instance = { options: { host: local }, ignoreSourceWatches: new Map([["config", {}]]) };
  const opts = (watchPath: string, recursive: boolean, handlers = [{}]) =>
    mark.call(instance, { watchPath, recursive, handlers });
  expect(start(local, opts("config", false))).toBe("config");
  expect(start(local, opts("config", false, [{}, {}]))).toBe("local");
  expect(start(local, opts("config", true))).toBe("recursive");
  expect(start(local, opts("refs", false))).toBe("local");
  expect(start(remote, opts("config", false))).toBe("remote");
  context.process.platform = "darwin";
  expect(start(local, opts("config", false))).toBe("local");
});
