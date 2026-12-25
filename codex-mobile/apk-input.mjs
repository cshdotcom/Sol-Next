// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Called after solnext-verify-apk.mjs. Import only into a new, private staging directory.
import {execFileSync} from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const [apk, bundle, mode] = process.argv.slice(2);
if (!["import", "rebuild", "web-only"].includes(mode) || !fs.lstatSync(bundle).isDirectory() ||
    fs.readdirSync(bundle).length) throw Error("Expected a new staging directory");
const desktop = "assets/codex-mobile/desktop.zip";
const hash = "assets/codex-mobile/desktop.sha256";
const cli = "lib/arm64-v8a/libsol_agent_rt.so";
const input = new Map([[desktop, desktop], [hash, hash]]);
const list = (file, flag) => execFileSync("unzip", [flag, file], {encoding:"utf8", maxBuffer:16*1024*1024});
function entries(file) {
  const names = list(file, "-Z1").trimEnd().split(/\r?\n/);
  if (new Set(names).size !== names.length || /^l.{9}\s/m.test(list(file, "-Zl"))) {
    throw Error("Duplicate paths or symbolic links in archive");
  }
  return new Set(names);
}
function extract(file, dest, names) {
  // Exact filenames only. Avoid glob expansion, path traversal, and large command lines.
  for (const name of names) {
    if (name.startsWith("-") || name.split("/").some(part =>
      part === "." || part === ".." || !/^[A-Za-z0-9._+@-]+$/.test(part))) {
      throw Error("Unexpected archive path " + name);
    }
  }
  for (let i=0; i<names.length; i+=500) {
    execFileSync("unzip", ["-nqq", file, ...names.slice(i, i+500), "-d", dest], {stdio:"inherit"});
  }
  for (const name of names) {
    if (!fs.lstatSync(path.join(dest, name)).isFile()) throw Error("Unexpected archive entry " + name);
  }
}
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
  const inner = entries(archive);
  const required = ["web.pack", "web.index.json", "scratch/asar/package.json",
    "scratch/asar/.vite/build/preload.js", "scratch/asar/.vite/build/early-bootstrap.js",
    "scratch/asar/webview/index.html", "scratch/asar/node_modules/tslib/package.json"];
  const components = fs.existsSync(new URL("./components/skills/", import.meta.url)) &&
    fs.existsSync(new URL("./components/openai-plugins/", import.meta.url));
  if (!components) required.push("skills.sha256", "marketplace/.agents/plugins/marketplace.json");
  for (const name of required) if (!inner.has(name)) throw Error("Missing desktop entry " + name);
  // No previous src/, runtime shims, Web preload output, Android JS or CSS.
  const selected = [...inner].filter(name => !name.endsWith("/") && (required.includes(name) ||
    /^scratch\/asar\/(?:\.vite\/build|native-menu-locales|node_modules\/tslib)\//.test(name) ||
    (!components && /^(?:skills|marketplace)\//.test(name))));
  extract(archive, runtime, selected);
  fs.unlinkSync(archive);
  fs.unlinkSync(path.join(bundle, hash));
  console.log("Imported desktop inputs", selected.length, "components from", components ? "source delivery" : "APK");
}
