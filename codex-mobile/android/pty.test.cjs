// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Run with "bun codex-mobile/android/pty.test.cjs" in a disposable test directory.
"use strict";
const assert = require("node:assert/strict");
const pty = require("./pty.cjs");

async function test() {
  const shell = pty.spawn("unknown", [], {
    cols: 60, rows: 24, cwd: process.cwd(),
    env: { ...process.env, SOL_WEB_SESSION: "test-only", SOL_RT_PROXY_TOKEN: "test-only" },
  });
  let output = "";
  const result = new Promise((resolve, reject) => {
    const timer = setTimeout(() => { shell.kill(); reject(new Error("Terminal timed out")); }, 8000);
    shell.onData((data) => { output += data; });
    shell.onExit((event) => { clearTimeout(timer); resolve(event); });
  });
  shell.resize(96, 26);
  shell.write("printf 'solnext-%s\\n' '终端'\r");
  shell.write("test -z \"$SOL_WEB_SESSION$SOL_RT_PROXY_TOKEN\" && exit 7 || exit 2\r");
  const exit = await result;
  assert.equal(exit.exitCode, 7);
  assert.ok(output.includes("solnext-终端"));
  console.log("PASS: shell fallback, resize, input, Unicode, token isolation and exit");
}
test().catch((error) => { console.error(error); process.exitCode = 1; });
