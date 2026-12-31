// SPDX-License-Identifier: Apache-2.0
import {test} from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import {execFileSync, spawnSync} from "node:child_process";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {fileURLToPath} from "node:url";
import {packageStdlib, prepareTermux, sources, verifyStdlib} from "./fetch-android-termux.mjs";

function scratch(t) {
  const path = fs.mkdtempSync(join(tmpdir(), "terminal assets "));
  t.after(() => fs.rmSync(path, {recursive: true, force: true}));
  return path;
}

test("pinned archives cover all and only Build 1122 ARM64 terminal libraries", () => {
  const {runtime} = JSON.parse(fs.readFileSync(new URL("android-1122-inputs.json", import.meta.url)));
  const names = Object.keys(runtime).filter(k => k.startsWith("lib/arm64-v8a/libsol_t_"));
  const members = [];
  for (const [url, digest, files] of sources) {
    const parsed = new URL(url);
    assert.equal(parsed.protocol, "https:");
    if (parsed.pathname.endsWith(".apk")) assert.equal(parsed.hostname, "dl-cdn.alpinelinux.org");
    assert.match(digest, /^[a-f0-9]{64}$/);
    for (const [key, path] of Object.entries(files)) {
      assert.doesNotMatch(path, /(^\/|\.\.|[\\*?])/);
      members.push("lib/arm64-v8a/libsol_t_" + key + ".so");
    }
  }
  assert.deepEqual(members.sort(), names.sort());
  assert.equal(names.length + Object.keys(runtime).filter(k => k.includes("/libsol_py_")).length, 95);
  assert.equal(new Set(sources.map(([,digest]) => digest)).size, sources.length);
});

test("stdlib USTAR is portable, deterministic and retains executable files", t => {
  const dir = scratch(t);
  const module = join(dir, "a.py");
  fs.mkdirSync(join(dir, "tests"));
  fs.writeFileSync(join(dir, "tests", "unused.py"), "ignored");
  fs.writeFileSync(join(dir, "b.py"), "second");
  fs.writeFileSync(module, "first");
  fs.chmodSync(module, 0o755);
  const input = packageStdlib(dir);
  fs.utimesSync(module, 1, 1);
  fs.chmodSync(module, 0o700);
  assert.deepEqual(input, packageStdlib(dir));
  assert.equal(execFileSync("bsdtar", ["-tf", "-"], {input, encoding: "utf8"}), "./\n./a.py\n./b.py\n");
  assert.equal(execFileSync("bsdtar", ["-xOf", "-", "./a.py"], {input, encoding: "utf8"}), "first");
  assert.equal(parseInt(input.toString("ascii", 512 + 100, 512 + 107), 8), 0o755);
  fs.chmodSync(module, 0o600);
  assert.notDeepEqual(input, packageStdlib(dir));
});

test("stdlib packaging rejects links, unsafe names, and unverified tar data", t => {
  const dir = scratch(t);
  const file = join(dir, "f");
  fs.writeFileSync(file, "bad");
  assert.throws(() => verifyStdlib(file), /SHA-256 mismatch/);
  fs.symlinkSync(file, join(dir, "x"));
  assert.throws(() => packageStdlib(dir), /Invalid Python/);
  assert.throws(() => verifyStdlib(join(dir, "x")), /regular file/);
  fs.unlinkSync(join(dir, "x"));
  fs.writeFileSync(join(dir, "long".repeat(30)), "too long");
  assert.throws(() => packageStdlib(dir), /Invalid Python tar path/);
});

test("empty offline and partial caches fail without overwriting local files", async t => {
  const dir = scratch(t);
  await assert.rejects(prepareTermux(dir, true), /Run once online/);
  fs.writeFileSync(join(dir, "existing"), "preserved");
  await assert.rejects(prepareTermux(dir), /empty output directory/);
  assert.equal(fs.readFileSync(join(dir, "existing"), "utf8"), "preserved");
  assert.deepEqual(fs.readdirSync(dir), ["existing"]);
});

test("tampered downloads fail before extraction and leave no cache", t => {
  const dir = scratch(t);
  fs.writeFileSync(join(dir, "curl"), '#!/bin/sh\nuntil [ "$1" = "-o" ]; do shift; done\nprintf corrupt > "$2"\n', {mode: 0o700});
  const result = spawnSync(process.execPath, [
    fileURLToPath(new URL("fetch-android-termux.mjs", import.meta.url)), join(dir, "output"),
  ], {env: {PATH: dir}, encoding: "utf8", timeout: 15000});
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Package SHA-256 mismatch/);
  assert.deepEqual(fs.readdirSync(dir), ["curl"]);
});
