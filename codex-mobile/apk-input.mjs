// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Called after solnext-verify-apk.mjs. Import only into a new, private staging directory.
import fs from "node:fs";
import path from "node:path";

import {entries, extract, unpackDesktop} from "./desktop-input.mjs";
const [apk, bundle, mode] = process.argv.slice(2);
if (!["import", "rebuild", "web-only"].includes(mode) || !fs.lstatSync(bundle).isDirectory() ||
    fs.readdirSync(bundle).length) throw Error("Expected a new staging directory");
const desktop = "assets/codex-mobile/desktop.zip";
const hash = "assets/codex-mobile/desktop.sha256";
const cli = "lib/arm64-v8a/libsol_agent_rt.so";
const input = new Map([[desktop, desktop], [hash, hash]]);
const outer = entries(apk);
if (mode !== "web-only") {
  input.set(cli, "rt/arm64-v8a/libsol_agent_rt.so");
  for (const model of ["det", "rec"]) input.set("assets/ppocr6/"+model+".onnx", "ocr/"+model+".onnx");
  input.set("assets/ppocr6/ppocr_keys_v1.txt", "ocr/ppocr_keys_v1.txt");
  const stdlib = "assets/termux/python312_stdlib.tar";
  input.set(stdlib, "termux/"+stdlib);
  for (const name of outer) {
    if (/^lib\/arm64-v8a\/libsol_(?:t|py)_[a-zA-Z0-9._+-]+\.so$/.test(name))
      input.set(name, "termux/jni/"+name.slice(4));
  }
  for (const tool of ["bash", "bun", "python3", "git"]) {
    if (!input.has("lib/arm64-v8a/libsol_t_"+tool+".so")) throw Error("Missing ARM64 tool " + tool);
  }
}
for (const name of input.keys()) if (!outer.has(name)) throw Error("Missing APK entry " + name);
const temp = path.join(bundle, ".incoming");
extract(apk, temp, [...input.keys()]);
for (const [name, relative] of input) {
  const target = path.join(bundle, relative);
  fs.mkdirSync(path.dirname(target), {recursive:true});
  fs.renameSync(path.join(temp, name), target);
}
fs.rmSync(temp, {recursive:true});
console.log("Imported APK components", input.size);

if (mode !== "import") {
  const archive = path.join(bundle, desktop);
  const runtime = path.join(bundle, "runtime");
  unpackDesktop(archive, runtime);
  fs.unlinkSync(archive);
  fs.unlinkSync(path.join(bundle, hash));
}
