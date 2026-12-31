// SPDX-License-Identifier: Apache-2.0
import {test} from "node:test";
import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {spawnSync} from "node:child_process";
import {mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {fileURLToPath} from "node:url";
import {gzipSync} from "node:zlib";
import {inventory, matchesInput, stageFile, target} from "./android-inputs.mjs";
import {canonicalStdlibSha256} from "./fetch-android-termux.mjs";
import {cachedInput, checkRange} from "./fetch-android-desktop.mjs";

function scratch(t) {
  const root = mkdtempSync(join(tmpdir(),"android input "));
  t.after(() => rmSync(root,{recursive:true,force:true}));
  return root;
}

test("1122 inventory separates compiled outputs from pinned native inputs", () => {
  const entries = Object.keys(inventory.runtime);
  assert.equal(entries.length,100);
  assert.equal(new Set(entries.map(target)).size,100);
  assert.equal(new Set([...entries,...inventory.builtAndBundled]).size,226);
  for (const digest of Object.values(inventory.runtime)) assert.match(digest,/^[a-f0-9]{64}$/);
  for (const leaf of ["libsol_kernel.so","libsol_t_exec.so","libsol_board_uci.so"]) {
    const name = "lib/arm64-v8a/" + leaf;
    assert(inventory.builtAndBundled.includes(name));
    assert.throws(() => target(name));
  }
  for (const name of ["lib/arm64-v8a/libsol_t_../../key.so","classes.dex","../file"]) assert.throws(() => target(name));
});

test("regular and gzip copies verify unpacked bytes, reject links, collisions and changes", async t => {
  const dir = scratch(t);
  const data = Buffer.from("python fixture");
  const expected = createHash("sha256").update(data).digest("hex");
  const out = join(dir,"out","library.tar");
  const plain = join(dir,"library.tar");
  writeFileSync(plain,data);
  writeFileSync(plain+".gz",gzipSync(data));
  await stageFile(plain+".gz",out,expected);
  assert.deepEqual(readFileSync(out),data);
  await assert.rejects(stageFile(plain,out,expected),/EEXIST/);
  symlinkSync(plain,plain+".link");
  await assert.rejects(stageFile(plain+".link",out+"1",expected),/regular file/);
  writeFileSync(plain,"corrupt");
  await assert.rejects(stageFile(plain,out+"2",expected),/SHA-256 mismatch/);
});

test("the public builder rejects the former APK override before doing any work", t => {
  const script = fileURLToPath(new URL("build-public-android.sh",import.meta.url));
  const result = spawnSync("bash",[script,"--offline","--prepare-only"], {
    env:{PATH:process.env.PATH,CODEX_GO_INPUT_APK:join(scratch(t),"unused.apk")},encoding:"utf8",timeout:5000,
  });
  assert.equal(result.status,1);
  assert.match(result.stderr,/Unset CODEX_GO_INPUT_APK/);
  assert.equal(result.stdout,"");
});

test("canonical stdlib digest is allowed for that entry alone", () => {
  const name = "assets/termux/python312_stdlib.tar";
  assert(matchesInput(name,inventory.runtime[name]));
  assert(matchesInput(name,canonicalStdlibSha256));
  assert(!matchesInput(name,"f".repeat(64)));
  for (const path of Object.keys(inventory.runtime).filter(p=>p!==name)) {
    assert(!matchesInput(path,canonicalStdlibSha256));
  }
  assert(!matchesInput("unknown",undefined));
});

test("desktop byte ranges must match the final response including total length", () => {
  const final="HTTP/2 206\r\nContent-Range: bytes 15-24/40\r\n";
  checkRange("HTTP/1.1 200 Connection established\r\n\r\n"+final,15,24,40);
  for (const value of [final+"\r\nHTTP/2 200",final.replace("206","200"),
      final.replace("/40","/41"),final.replace("15-","14-"),final.replace("-24","-25"),
      final+"Content-Range: bytes 15-24/40\r\n",""]) {
    assert.throws(()=>checkRange(value,15,24,40),/ZIP member/);
  }
});

test("desktop cache validates both hits and downloads, and never publishes partial files", async t => {
  const dir=scratch(t);
  const wanted=Buffer.from("desktop");
  const pin={name:"fixture",size:wanted.length,sha:createHash("sha256").update(wanted).digest("hex")};
  const saved=join(dir,pin.sha);
  const load=fetch=>cachedInput(dir,mkdtempSync(join(dir,"temp-")),pin,fetch);
  await assert.rejects(load(null),/Offline input missing/);
  await assert.rejects(load((_,file)=>writeFileSync(file,"broken!")),/SHA-256 mismatch/);
  assert.throws(()=>readFileSync(saved),/ENOENT/);
  const fetch=(_,file)=>writeFileSync(file,wanted);
  await Promise.all([load(fetch),load(fetch)]);
  const copy=await load(null);
  assert.deepEqual(readFileSync(copy),wanted);
  writeFileSync(saved,"altered");
  await assert.rejects(load(null),/SHA-256 mismatch/);
  assert.deepEqual(readFileSync(copy),wanted);
  await assert.rejects(load((_,file)=>writeFileSync(file,"part")),/length/);
  await load(fetch);
  assert.deepEqual(readFileSync(saved),wanted);
  rmSync(saved);
  symlinkSync(copy,saved);
  await assert.rejects(load(null),/regular file/);
});

test("empty offline desktop staging has no networking fallback", async t => {
  const dir=scratch(t);
  const script=fileURLToPath(new URL("fetch-android-desktop.mjs",import.meta.url));
  const result=spawnSync(process.execPath,[script,join(dir,"cache"),join(dir,"stage"),"--offline"], {
    env:{PATH:dir},encoding:"utf8",timeout:5000,
  });
  assert.equal(result.status,1);
  assert.match(result.stderr,/Offline input missing/);
  assert.doesNotMatch(result.stderr,/spawnSync curl/);
  mkdirSync(join(dir,"stage")); // the same destination can be retried after failure
});
