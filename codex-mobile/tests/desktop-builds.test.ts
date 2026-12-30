// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {expect, test} from "bun:test";
import {readFileSync} from "node:fs";
import {join} from "node:path";
import {brotliDecompressSync, gunzipSync} from "node:zlib";
import {currentDesktop, desktopForArchives, desktopForPackage} from "../desktop-builds.mjs";
import {patchOnDemand, patchMentionStyles} from "../renderer-patches.mjs";

const pkg = {name:"openai-codex-electron", codexBuildFlavor:"prod", version:"26.1218.102019", codexBuildNumber:"49173"};
const original = desktopForPackage({...pkg, version:"26.1218.42203", codexBuildNumber:"47485"});

test("the current desktop and the 1114 rebuild each require a matched archive pair", () => {
  expect(desktopForPackage(pkg)).toBe(currentDesktop);
  for (const build of [currentDesktop, original]) {
    expect(desktopForArchives(build.appSha256, build.webSha256)).toBe(build);
    expect(() => desktopForArchives(build.appSha256, "0".repeat(64))).toThrow();
  }
  expect(() => desktopForArchives(currentDesktop.appSha256, original.webSha256)).toThrow();
  expect(() => desktopForArchives(original.appSha256, currentDesktop.webSha256)).toThrow();
});

test("wrong channel, package, build or version cannot select a desktop", () => {
  for (const diff of [{codexBuildNumber:"47485"}, {version:"26.1218.42203"}, {codexBuildFlavor:"dev"}, {name:"other"}])
    expect(() => desktopForPackage({...pkg, ...diff})).toThrow();
  expect(() => desktopForPackage(null)).toThrow();
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("the host, renderer, preload and mobile hooks come from one release", () => {
  const app = join(runtime!, "scratch/asar");
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(app,"package.json"), "utf8")));
  const other = desktop === currentDesktop ? original : currentDesktop;
  const preload = readFileSync(join(app,"webview/assets/preload.js"), "utf8");
  expect(preload).toContain(desktop.version);
  expect(preload).not.toContain(other.version);
  const host = readFileSync(join(app,".vite/build",desktop.bootstrap), "utf8");
  expect(host).toContain("__codexElectronIpcBridge?.setRendererWindowFactory");
  const index = JSON.parse(readFileSync(join(runtime!,"web.index.json"),"utf8"));
  const bytes = readFileSync(join(runtime!,"web.pack"));
  const read = (name: string) => {
    const [start,len,codec] = index["/assets/async/" + name];
    const b = bytes.subarray(start,start+len);
    return (codec === 2 ? brotliDecompressSync(b) : codec === 1 ? gunzipSync(b) : b).toString();
  };
  for (const file of [other.prefetch, other.chat, other.events, other.home, other.sidebar])
    expect(index["/assets/async/" + file]).toBeUndefined();
  expect(read(desktop.chat)).toContain("__mobileOpenConfig");
  expect(read(desktop.events)).toContain('"disabled"===this._loggingEnabled');
  expect(read(desktop.home)).toContain("data-solnext-home-guide");
  const mentions = read("900f986371e1.css");
  expect(patchMentionStyles(mentions)).toBe(mentions);
  expect(() => patchMentionStyles(mentions + " ")).toThrow();
  expect(mentions).not.toContain("--brightened-ink");
  expect(mentions).toContain("color:var(--inline-mention-color)");
  expect(mentions).toContain("[data-tone=composer-reference]){color:var(--color-text-user-message)}");
  expect(mentions).toContain("@container style(--user-message-background-luminance:0)");
  const sidebar = read(desktop.sidebar);
  if (desktop === currentDesktop) {
    expect(sidebar).toContain('disabled:!0,mode:"codex",showWorkBranding:');
    expect(sidebar).not.toContain('disabled:R,mode:A,showWorkBranding:');
    const composer = read("277344.a671c31f00.js");
    expect(composer.split("(tt,{composerController:t,canSwitchMode:!1,showPendingModeToggle:!1")).toHaveLength(2);
    expect(composer).not.toContain("(tt,{composerController:t,canSwitchMode:e2");
    expect(composer).not.toContain("td=eZ.r()===eZ.O||");
    expect(composer).toContain("preservePendingInput");
    const chat = read(desktop.chat);
    expect(chat).toContain('/*mobile-codex-only*/"coding":"everyday"');
    expect(chat).toContain("/*mobile-no-sidebar-mode*/null");
    expect(chat).toContain("switchToMode1:!1,switchToMode2:!1,switchToChatGpt:!1,switchToMode3:!1");
    for (const file of [desktop.events, "270627.66703f211d.js"]) {
      const registry = read(file);
      for (const id of ["switchToMode1", "switchToMode2", "switchToMode3", "switchToChatGpt"]) {
        const start = registry.search(new RegExp("[\\x22\\x60]" + id + "[\\x22\\x60]"));
        expect(start).toBeGreaterThan(0);
        expect(registry.slice(start, start + 220)).toContain("availableIn:[],shortcutConfigurable:!1");
      }
      expect(registry).toContain("toggleTerminal");
    }
    expect(sidebar).not.toContain("data-solnext-title");
    expect(sidebar).toContain('R="chatgpt"===t,k=');
    expect(sidebar).toContain('L="codex"===t,M=');
  } else expect(sidebar).toContain("data-solnext-title");
  expect(read("953835.37b8cf3858.js")).toContain("__OPENBLUE_NATIVE_COMPAT__");
  const prefetch = read(desktop.prefetch);
  expect(patchOnDemand(desktop.prefetch, prefetch, desktop)).toBe(prefetch);
  expect(() => patchOnDemand(desktop.prefetch, prefetch+" ", desktop)).toThrow();
  expect(() => patchOnDemand(other.prefetch, prefetch, desktop)).toThrow();
});
