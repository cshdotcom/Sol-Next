// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Called after solnext-verify-apk.mjs. Import only into a new, private staging directory.
import {execFileSync} from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const list = (file, flag) => execFileSync("unzip", [flag, file], {encoding:"utf8", maxBuffer:16*1024*1024});
export function entries(file) {
  const names = list(file, "-Z1").trimEnd().split(/\r?\n/);
  if (new Set(names).size !== names.length || /^l.{9}\s/m.test(list(file, "-Zl"))) {
    throw Error("Duplicate paths or symbolic links in archive");
  }
  return new Set(names);
}
export function extract(file, dest, names) {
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
// Read only the renderer inputs. The caller supplies a verified archive.
export function unpackDesktop(archive, runtime) {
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
  console.log("Imported desktop inputs", selected.length, "components from", components ? "source delivery" : "APK");
}
