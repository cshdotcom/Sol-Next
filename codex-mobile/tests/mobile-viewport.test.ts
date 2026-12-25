// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const source = readFileSync(new URL("../android/mobile.js", import.meta.url), "utf8");

function viewport(probeHeight = 800, phone = true) {
  const listeners = new Map<string, Function>();
  const frames: Function[] = [];
  const heights: string[] = [];
  const attributes = new Set<string>();
  let reads = 0;
  let offset = "";
  const view = {
    height: 800, width: 400, offsetTop: 0, scale: 1,
    addEventListener: (event: string, fn: Function) => listeners.set(event, fn),
  };
  const scroller = {
    clientHeight: 800, scrollHeight: 800, scrollTop: 0,
    getBoundingClientRect: () => ({ bottom: scroller.clientHeight }),
  };
  const editor = {
    isConnected: true, getBoundingClientRect: () => ({ bottom: 600 }),
    closest: (selector: string) => selector.includes("home-composer-layout") ? { parentElement: scroller } : null,
  };
  const document = {
    readyState: "complete",
    documentElement: {
      toggleAttribute: (key: string, on: boolean) => on ? attributes.add(key) : attributes.delete(key),
      style: { setProperty(key: string, value: string) {
        if (key === "--codex-visible-height") heights.push(value);
        if (key === "--codex-visible-top") offset = value;
      } },
    },
    body: { append() {} },
    createElement: () => ({
      style: { cssText: "" }, remove() {},
      get offsetHeight() { reads++; return probeHeight },
    }),
    addEventListener() {}, getElementById: () => null,
    querySelector: (s: string) => s.includes("home-feed-composer") ? editor : null,
    querySelectorAll: () => [],
  };
  const context = {
    document, window: { visualViewport: view, addEventListener() {} },
    innerHeight: 800, innerWidth: 400,
    matchMedia: () => ({ matches: phone, addEventListener() {} }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class { observe() {} },
  };
  const flush = () => { for (const frame of frames.splice(0)) frame() };
  runInNewContext(source, context);
  flush();
  return {
    heights, attributes, scroller, flush, offset: () => offset, reads: () => reads,
    resize(layout: number, visible = layout, top = 0, scale = 1) {
      context.innerHeight = layout;
      scroller.clientHeight = view.height = visible;
      view.offsetTop = top;
      view.scale = scale;
      listeners.get("resize")!();
      listeners.get("scroll")!();
      flush();
    },
  };
}

test("a resizing WebView keeps one height declaration and still reveals the home editor", () => {
  const f = viewport();
  for (let frame = 1; frame <= 45; frame++) f.resize(800 - frame * 8);
  f.flush();
  expect(f.heights).toEqual(["100vh"]);
  expect(f.reads()).toBe(1);
  expect(f.scroller.scrollTop).toBe(172);
  expect(f.attributes.has("data-codex-ime")).toBe(false);
});

test("visual-only IME changes and pan use pixels, then resume vh even at the same height", () => {
  const f = viewport();
  f.resize(800, 420, 18);
  expect(f.attributes.has("data-codex-ime")).toBe(true);
  expect(f.offset()).toBe("18px");
  f.resize(800, 420, 25);
  expect(f.offset()).toBe("25px");
  f.resize(420, 420);
  expect(f.attributes.has("data-codex-ime")).toBe(false);
  expect(f.offset()).toBe("0px");
  f.resize(800, 420);
  f.resize(800, 250, 92, 2);
  expect(f.offset()).toBe("0px");
  f.resize(800);
  expect(f.heights).toEqual(["100vh", "420px", "100vh", "420px", "100vh"]);
  expect(f.reads()).toBe(1);
});

test("zero or mismatched vh retains pixel sizing and the zero-vh menu fallback", () => {
  for (const height of [0, 650]) {
    const f = viewport(height);
    f.resize(600);
    f.resize(0);
    f.resize(600);
    f.resize(800, 480);
    expect(f.heights).toEqual(["800px", "600px", "480px"]);
    expect(f.attributes.has("data-codex-zero-vh")).toBe(height === 0);
    expect(f.reads()).toBe(1);
  }
});

test("a wide desktop viewport initializes without a mobile drawer", () => {
  expect(() => viewport(800, false)).not.toThrow();
});
