// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// 26.1103's local terminal adapter calls node-pty.spawn. Bun provides a real
// pseudoterminal on both the ARM64 phone and the macOS development host.
"use strict";
const { constants } = require("node:os");
const { existsSync } = require("node:fs");
const sessions = new Set();
process.once("exit", () => {
  for (const session of sessions) session.kill();
});

function size(value, fallback) {
  return Number.isInteger(value) && value > 0 && value < 65536 ? value : fallback;
}

function spawn(file, args = [], options = {}) {
  const env = { ...(options.env || process.env) };
  for (const key of ["SOL_RT_PROXY_TOKEN", "SOL_WEB_SESSION", "SOL_WEB_ARGS", "SOL_WEB_PARENT", "SOL_WEB_IPC_DIR"])
    delete env[key];
  env.TERM ||= options.name || "xterm-256color";
  // Android has no /bin/bash or /bin/sh. The app resolves its bundled shell
  // at startup. Preserve explicit remote commands and user-selected programs.
  if (process.env.SOL_WEB_PARENT && /^\/(?:usr\/)?bin\/(?:ba|z)?sh$/.test(file) && !existsSync(file))
    file = process.env.SHELL || "/system/bin/sh";
  if (!file || file === "unknown") {
    const shell = process.env.SHELL;
    file = shell && shell.startsWith("/") && existsSync(shell) ? shell :
      (process.env.SOL_WEB_PARENT ? "/system/bin/sh" : "/bin/sh");
  }
  const decoder = new TextDecoder();
  const readers = new Set();
  const exits = new Set();
  const subscribe = (listeners, fn) => {
    listeners.add(fn);
    return { dispose: () => listeners.delete(fn) };
  };
  let finished = false;
  let columns = size(options.cols, 80);
  let rows = size(options.rows, 24);
  let drain;
  const drained = new Promise((done) => { drain = done; });
  function writeData(text) {
    if (text && !finished) for (const fn of readers) fn(text);
  }
  const child = Bun.spawn([file, ...args], {
    cwd: options.cwd,
    env,
    terminal: {
      name: env.TERM,
      cols: columns,
      rows,
      data(_tty, chunk) { writeData(decoder.decode(chunk, { stream: true })); },
      exit() { drain(); },
    },
  });
  const tty = child.terminal;
  const session = {
    pid: child.pid,
    onData: (fn) => subscribe(readers, fn),
    onExit: (fn) => subscribe(exits, fn),
    write(data) {
      if (!finished && !tty.closed) tty.write(data);
    },
    resize(cols, lines) {
      if (finished || tty.closed) return;
      const x = size(cols, columns), y = size(lines, rows);
      if (x === columns && y === rows) return;
      tty.resize(x, y);
      columns = x;
      rows = y;
    },
    kill(signal = "SIGHUP") {
      if (finished || child.exitCode != null || child.signalCode) return;
      try { child.kill(signal); } catch {}
      if (signal !== "SIGKILL") {
        setTimeout(() => {
          if (!finished && child.exitCode == null && !child.signalCode) {
            try { child.kill("SIGKILL"); } catch {}
          }
        }, 800).unref();
      }
    },
  };
  sessions.add(session);
  // Bun.Terminal.exit reports PTY teardown, not the shell's actual exit status.
  // Drain output before emitting the process result. Descendants may retain
  // their descriptors even after the interactive shell has already exited.
  child.exited.then(async (exitCode) => {
    let timer;
    await Promise.race([drained, new Promise((done) => { timer = setTimeout(done, 150); })]);
    clearTimeout(timer);
    writeData(decoder.decode());
    finished = true;
    sessions.delete(session);
    if (!tty.closed) tty.close();
    const signal = constants.signals[child.signalCode];
    for (const fn of exits) fn({ exitCode, signal });
    readers.clear();
    exits.clear();
  });
  return session;
}

module.exports = { spawn };
