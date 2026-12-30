// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {expect, test} from "bun:test";
import {copyFileSync, existsSync, mkdtempSync, rmSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {pathToFileURL} from "node:url";

const source = join(import.meta.dir, "../codex-web/src/browser/files.ts");
test.skipIf(!existsSync(source))("paste and drop receipt is scoped to the same draft and complete upload", async () => {
  const dir = mkdtempSync(join(tmpdir(), "codex-transfer-"));
  const original = Object.getOwnPropertyDescriptors(globalThis);
  const hooks = new Map<string, Function>();
  const errors: string[] = [];
  const uploaded: string[][] = [];
  const delivered: string[][] = [];
  const location = {href: "http://localhost/thread/a"};
  let fail = false, handled = true, uploading = false;
  class Transfer {
    files: File[] = [];
    items = {add: (file: File) => this.files.push(new File([file], file.name))};
    types = ["Files", "text/plain"];
    caption = "note";
    getData() { return this.caption; }
    setData(_type: string, value: string) { this.caption = value; }
  }
  class Paste {
    constructor(public type: string, init: any) { Object.assign(this, init); }
    preventDefault() {}
    stopImmediatePropagation() {}
  }
  class Drop extends Paste {}
  class Target { isConnected = true; }
  const browser = {
    DataTransfer: Transfer, ClipboardEvent: Paste, DragEvent: Drop, Node: Target,
    window: {location, dispatchEvent: (e: CustomEvent) => errors.push(e.detail)},
    document: {documentElement: {lang: "en", setAttribute() { uploading = true; }, removeAttribute() { uploading = false; }},
      addEventListener(type: string, handle: Function) { expect(hooks.has(type)).toBe(false); hooks.set(type, handle); }},
    sessionStorage: {getItem: () => null},
    requestAnimationFrame: (fn: Function) => fn(),
    fetch: async (_url: URL, init: {body: FormData}) => {
      const names = init.body.getAll("files").map(file => (file as File).name);
      uploaded.push(names);
      if (fail) return new Response(null, {status:507});
      return Response.json({files: names.map((label, i) => ({label, path: "/upload-" + i}))});
    },
  };
  try {
    Object.assign(globalThis, browser);
    const script = join(dir, "files.ts");
    copyFileSync(source, script);
    writeFileSync(join(dir, "shim.ts"), "export function emitRendererEvent(){} export function isRecord(){}");
    const service = await import(pathToFileURL(script).href);
    service.installNativeFileTransfer();
    service.installNativeFileTransfer();
    const target = Object.assign(new Target(), {dispatchEvent(event: any) {
      hooks.get(event.type)!(event);
      const data = event.clipboardData ?? event.dataTransfer;
      delivered.push([data.caption, ...data.files.map(service.getUploadedFilePath)]);
      return !handled;
    }});
    const gesture = (files: File[], type = "paste") => {
      const data = new Transfer();
      data.files = files;
      const event = type === "paste" ? new Paste(type, {clipboardData: data, target}) :
        new Drop(type, {dataTransfer: data, target});
      hooks.get(type)!(event);
      data.caption = ""; // OS clipboard expires when the original dispatch returns.
      return Reflect.get(event, Symbol.for("codex.mobile.file-transfer")) as Promise<boolean>;
    };
    const a = new File(["1"], "same.txt"), b = new File(["2"], "same.txt");
    const receipt = gesture([a, a, b]);
    expect(receipt).toBeInstanceOf(Promise);
    expect(delivered).toHaveLength(0);
    expect(await receipt).toBe(true);
    expect(uploaded).toEqual([["same.txt", "same.txt"]]);
    expect(delivered).toEqual([["note", "/upload-0", "/upload-1"]]);
    const pending = gesture([a]);
    location.href = "http://localhost/thread/b";
    expect(await pending).toBe(false);
    expect(delivered).toHaveLength(1);
    expect(await gesture([a], "drop")).toBe(true);
    expect(uploaded).toHaveLength(3);
    expect(await gesture(Array(21).fill(a))).toBe(false);
    expect(uploaded).toHaveLength(3);
    fail = true;
    expect(await gesture([b])).toBe(false);
    fail = false;
    target.isConnected = false;
    expect(await gesture([b])).toBe(false);
    expect(delivered).toHaveLength(2);
    target.isConnected = true;
    handled = false;
    expect(await gesture([b])).toBe(false);
    expect(uploading).toBe(false);
    expect(errors.length).toBeGreaterThanOrEqual(4);
  } finally {
    for (const key of Object.keys(browser)) {
      if (original[key]) Object.defineProperty(globalThis, key, original[key]!);
      else Reflect.deleteProperty(globalThis, key);
    }
    rmSync(dir, {recursive: true, force: true});
  }
});
