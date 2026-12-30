// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync } from "node:fs";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { desktopForPackage } from "../desktop-builds.mjs";

// Test both supported versions with their own packed resources. No desktop
// bundle or command implementation should be copied into this repository.
const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("mobile destinations resolve in the shipped desktop command and host-message registries", () => {
  const phone = readFileSync(new URL("../android/phone.js",import.meta.url), "utf8");
  const menu = phone.slice(phone.indexOf("const desktopCommands="),phone.indexOf("const desktopLayoutKey="));
  const items = [...menu.matchAll(/\["(\w+)",\{type:"([\w-]+)"(?:,id:"([\w.]+)")?/g)];
  expect(items.length).toBeGreaterThan(30);
  expect(new Set(items.map(m=>m[1])).size).toBe(items.length);
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(runtime!, "scratch/asar/package.json"), "utf8")));
  const index = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const fd = openSync(join(runtime!, "web.pack"), "r");
  function read(name: string) {
    const [start,size,codec] = index["/assets/async/"+name];
    const bytes = Buffer.alloc(size);
    expect(readSync(fd, bytes, 0, size, start)).toBe(size);
    return (codec===2 ? brotliDecompressSync(bytes) : codec===1 ? gunzipSync(bytes) : bytes).toString();
  }
  try {
    const manifest = read(desktop.events);
    const renderer = read(desktop.chat);
    for (const [,key,type,id] of items) {
      if (type==="run-command") {
        expect(manifest.includes('id:"'+id+'"') || manifest.includes('.G("'+id+'")'),key).toBe(true);
      } else {
        expect(renderer.includes('"'+type+'"'),key).toBe(true);
      }
    }
  } finally { closeSync(fd) }
});
