// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { afterEach, expect, test } from "bun:test";
import { copyFileSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { adaptMobileSettings } from "../codex-web/src/browser/mobile-desktop";

const cleanup: Array<() => void> = [];
function replaceGlobal(name: string, value: unknown) {
  const before = Object.getOwnPropertyDescriptor(globalThis, name);
  Object.defineProperty(globalThis, name, { configurable: true, value });
  cleanup.push(() => {
    if (before) Object.defineProperty(globalThis, name, before);
    else Reflect.deleteProperty(globalThis, name);
  });
}
afterEach(() => { while (cleanup.length) cleanup.pop()!(); });

test("callable desktop settings write once and sync Android language only on success", async () => {
  let mobile = true, pulls = 0, releases = 0;
  const notifications: string[] = [], calls: unknown[][] = [];
  replaceGlobal("sessionStorage", { getItem: () => mobile ? "1" : null });
  replaceGlobal("window", { dispatchEvent: (event: Event) => notifications.push(event.type) });
  const rpc = new Proxy(() => {}, { get(_, method) {
    return new Proxy(() => {}, {
      get(_target, name) { throw Error("Unexpected RPC path " + String(method) + "." + String(name)); },
      apply(_target, _receiver, args) {
        calls.push([method, ...args]);
        if (method === "subscribe") {
          args[1]({effective: "ja-JP"});
          return "subscription";
        }
        return {
          then(resolve: Function, reject: Function) {
            pulls++;
            if (args[1] === "denied") reject(Error("denied"));
            else resolve(method === "readAll" ? { values: { localeOverride: null } } : true);
          },
          [Symbol.dispose]() { releases++; },
        };
      },
    });
  }});
  const service = { settings: rpc };
  const settings: any = adaptMobileSettings(service).settings;
  async function receive(handle: any) {
    try { return await handle; }
    finally { handle[Symbol.dispose](); }
  }
  expect(settings.write).toBe(settings.write);
  expect(await receive(settings.readAll())).toEqual({ values: { localeOverride: null } });
  expect(await receive(settings.write("localeOverride", "ja-JP"))).toBe(true);
  expect(await receive(settings.write("localeOverride", null))).toBe(true);
  await expect(receive(settings.write("localeOverride", "denied"))).rejects.toThrow("denied");
  expect(await receive(settings.write("theme", "dark"))).toBe(true);
  expect(calls).toEqual([["readAll"], ["write", "localeOverride", "ja-JP"],
    ["write", "localeOverride", null], ["write", "localeOverride", "denied"], ["write", "theme", "dark"]]);
  expect(pulls).toBe(5);
  expect(releases).toBe(5);
  let locale = "";
  expect(settings.subscribe("localeOverride", (value: {effective: string}) => {
    locale = value.effective;
  })).toBe("subscription");
  expect(locale).toBe("ja-JP");
  expect(notifications).toEqual(Array(4).fill("solnext-language-preference-changed"));
  mobile = false;
  expect(adaptMobileSettings(service)).toBe(service);
});

test("desktop export accepts both using bindings, preserves slices and refuses interrupted bytes", async () => {
  const dir = mkdtempSync(join(tmpdir(), "settings-export-"));
  cleanup.push(() => rmSync(dir, {recursive: true, force: true}));
  const script = join(dir, "files.ts");
  copyFileSync(join(import.meta.dir, "../codex-web/src/browser/files.ts"), script);
  writeFileSync(join(dir, "shim.ts"), "export function emitRendererEvent(){} export function isRecord(){}");
  const { adaptNativeFileServices } = await import(pathToFileURL(script).href);
  const location = { href: "http://127.0.0.1/" };
  replaceGlobal("window", {location, dispatchEvent(){}});
  replaceGlobal("sessionStorage", {getItem: () => "mobile"});
  replaceGlobal("document", {documentElement: {lang: "en"}});
  const writes: number[][] = [];
  replaceGlobal("fetch", async (url: URL, init: RequestInit) => {
    if (init.method === "PUT") {
      const bytes = Array.from(new Uint8Array(await (init.body as Blob).arrayBuffer()));
      writes.push(bytes);
      return Response.json({offset: bytes.length});
    }
    return Response.json(url.searchParams.has("finish") ? {files:[{path:"/exports/report.txt"}]} : {offsets:[0]});
  });
  const { workspaceFiles } = adaptNativeFileServices({workspaceFiles:{}});
  const save = await Promise.resolve(workspaceFiles.saveStream);
  expect(save).toBe(workspaceFiles.saveStream);
  expect(typeof save[Symbol.dispose]).toBe("function");
  const buffer = new Uint8Array([9, 1, 2, 9]);
  let reads = 0, releases = 0;
  const result = await save({fileName:"report.txt", source:{readChunk() {
    reads++;
    if (reads === 2) buffer.set([3,4],1);
    return Object.assign(Promise.resolve(reads === 3 ? null : buffer.subarray(1,3)),
      {[Symbol.dispose]() { releases++; }});
  }}});
  expect(result.path).toBe("report.txt");
  expect(writes).toEqual([[1,2,3,4]]);
  expect(releases).toBe(3);
  expect(location.href).toContain("/__backend/download?path=%2Fexports%2Freport.txt&name=report.txt");
  result[Symbol.dispose]();
  save[Symbol.dispose]();
  const chunks = [buffer, undefined];
  await expect(save({fileName:"broken", source:{async readChunk() { return chunks.shift(); }}})).rejects.toThrow("Invalid export chunk");
  expect(writes).toHaveLength(1);
});
