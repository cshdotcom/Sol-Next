import { expect, test } from "bun:test";
import { EventEmitter } from "node:events";
import { readFileSync } from "node:fs";
import path from "node:path";
import { runInNewContext } from "node:vm";

const source = readFileSync(new URL("../android/boot.cjs", import.meta.url), "utf8");
const exclude = 'shell_environment_policy.exclude=["SOL_RT_PROXY_TOKEN", "SOL_WEB_*", "CODEX_WEB_*"]';

function boot(cores: number, workers?: string) {
  const env = {
    HOME: "/home", CODEX_HOME: "/home/.codex", CODEX_WEB_WORKSPACE: "/work",
    CODEX_WEB_USER_DATA: "/data", CODEX_CLI_PATH: "/bin/codex",
    SOL_WEB_ARGS: JSON.stringify(["-c", exclude]), TOKIO_WORKER_THREADS: workers,
  };
  const process = Object.assign(new EventEmitter(), { env, exit() {} });
  const cp = {
    spawn(file: string, argv: string[], opts: { env: Record<string,string> } = { env: {} }) {
      return Object.assign(new EventEmitter(), {
        file, argv, opts, killed: false, kill() { this.killed = true; },
      });
    },
  };
  const modules: Record<string,unknown> = {
    "node:child_process": cp, "node:path": path, "node:os": { availableParallelism: () => cores },
    "node:fs": { existsSync: () => true, mkdirSync() {} }, "./access.cjs": { seedAccess() {} },
    "./src/server/mobile-config.ts": { mobileAppServerArgs: (a: string[]) => a, seedMobileBrowserPreference() {} },
  };
  runInNewContext(source, { process, require: (id: string) => modules[id], console: { log() {} } });
  return { env, process, spawn: cp.spawn };
}

test("only app-server gets a CPU budget, including single-core and large phones", () => {
  for (const [cores, count] of [[1,1], [4,2], [8,4], [16,4]]) {
    const { env, spawn } = boot(cores);
    const opts = { env: { LANG: "C" } };
    const server = spawn("codex", ["app-server"], opts);
    expect(server.opts.env.TOKIO_WORKER_THREADS).toBe(String(count));
    expect(Bun.TOML.parse(server.argv[1]!).shell_environment_policy.exclude)
      .toEqual(["TOKIO_WORKER_THREADS", "SOL_RT_PROXY_TOKEN", "SOL_WEB_*", "CODEX_WEB_*"]);
    expect(env.TOKIO_WORKER_THREADS).toBeUndefined();
    expect(spawn("bash", ["-l"], opts).opts).toBe(opts);
    expect(spawn("codex", ["exec"], opts).opts).toBe(opts);
    expect(opts.env).toEqual({ LANG: "C" });
  }
});

test("explicit settings win and invalid settings fall back to the phone budget", () => {
  const { spawn } = boot(8, "6");
  const server = spawn("/bin/codex", ["app-server"]);
  expect(server.opts.env.TOKIO_WORKER_THREADS).toBe("6");
  expect(server.argv[1]).toBe(exclude);
  expect(spawn("codex", ["app-server"], { env: { TOKIO_WORKER_THREADS: "3" } })
    .opts.env.TOKIO_WORKER_THREADS).toBe("3");
  expect(boot(8, "0").spawn("codex", ["app-server"]).opts.env.TOKIO_WORKER_THREADS).toBe("4");
});

test("shutdown skips failed spawns and exited children, and stops live children", () => {
  const { spawn, process } = boot(8);
  const failed = spawn("missing", []), exited = spawn("git", []), live = spawn("codex", ["app-server"]);
  failed.emit("close", -1);
  exited.emit("exit", 0);
  process.emit("SIGTERM");
  expect([failed.killed, exited.killed, live.killed]).toEqual([false, false, true]);
});
