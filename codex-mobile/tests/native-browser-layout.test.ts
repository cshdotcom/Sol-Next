// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const source = readFileSync(new URL("../android/native-browser.js", import.meta.url), "utf8");

function fixture() {
  const frames: Function[] = [];
  const messages: any[] = [];
  const events = () => {
    const listeners = new Map<string, Function>();
    return {
      addEventListener: (name: string, fn: Function) => listeners.set(name, fn),
      emit: (name: string) => listeners.get(name)!(),
    };
  };
  let queries = 0;
  let observed: string | null = null;
  let notify!: Function;
  const rect = { left: 40, top: 80, right: 360, bottom: 720, width: 320, height: 640 };
  const panels = ["a", "b"].map(tabId => {
    const node = { tabId, getBoundingClientRect: () => rect };
    return { dataset: { tabId }, closest: () => null, querySelector: () => node };
  });
  const window: any = { ...events(), visualViewport: events() };
  const document = {
    ...events(), hidden: false, documentElement: { hasAttribute: () => false },
    querySelectorAll(selector: string) {
      queries++;
      return selector.includes("data-app-shell-tab-panel-controller") ? panels : [];
    },
  };
  runInNewContext(source, {
    window, document, URL, crypto, innerWidth: 400, innerHeight: 800,
    getComputedStyle: () => ({ visibility: "visible" }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class {
      constructor(fn: Function) { notify = fn }
      observe() {}
    },
    ResizeObserver: class {
      observe(node: { tabId: string }) { observed = node.tabId }
      disconnect() { observed = null }
    },
  });
  const browser = window.solnextBrowser;
  browser.connect((msg: object) => messages.push(msg));
  return {
    frames, messages, rect, document, queries: () => queries, observed: () => observed,
    flush() { for (const frame of frames.splice(0)) frame() },
    resize() { window.emit("resize"); window.visualViewport.emit("resize") },
    mutate() { notify([{ type: "attributes", target: document.documentElement }]) },
    sync(browserTabId: string, visible: boolean) {
      browser.handle({ type: "browser-sidebar-sync", payload: { browserTabId, visible } });
    },
    navigate(browserTabId: string) {
      browser.handle({ browserTabId, command: { type: "navigate", url: "https://example.org/" } });
      return messages.at(-1).id;
    },
    close(browserTabId: string) { browser.handle({ browserTabId, command: { type: "close-tab" } }) },
  };
}

test("chat and blank tabs avoid document scans during keyboard animation", () => {
  const f = fixture();
  for (let i = 0; i < 60; i++) {
    if (i === 30) f.sync("a", true);
    f.resize();
    f.mutate();
    f.document.emit("visibilitychange");
    f.flush();
  }
  expect(f.queries()).toBe(0);
  expect(f.messages).toHaveLength(0);
});

test("visible pages resize, switch, hide and return without stale surfaces", () => {
  const f = fixture();
  f.sync("a", true);
  const a = f.navigate("a");
  f.resize();
  expect(f.frames).toHaveLength(1);
  f.flush();
  expect(f.observed()).toBe("a");
  expect(f.messages.at(-1)).toMatchObject({
    id: a, action: "layout", visible: true, x: 0.1, y: 0.1, right: 0.9, bottom: 0.9,
  });
  f.rect.bottom = 640;
  f.resize();
  f.flush();
  expect(f.messages.at(-1)).toMatchObject({ id: a, visible: true, bottom: 0.8 });
  f.sync("a", false);
  const b = f.navigate("b");
  f.sync("b", true);
  f.flush();
  expect(f.observed()).toBe("b");
  expect(f.messages.at(-2)).toMatchObject({ id: a, action: "layout", visible: false });
  expect(f.messages.at(-1)).toMatchObject({ id: b, action: "layout", visible: true });
  const scans = f.queries();
  f.sync("b", false);
  f.flush();
  expect(f.observed()).toBeNull();
  expect(f.messages.at(-1)).toMatchObject({ id: b, action: "layout", visible: false });
  f.resize();
  f.mutate();
  f.flush();
  expect(f.queries()).toBe(scans);
  f.sync("a", true);
  f.flush();
  expect(f.observed()).toBe("a");
  expect(f.messages.at(-1)).toMatchObject({ id: a, action: "layout", visible: true });
});

test("closing the last tab while a resize is queued cancels scanning and detaches its observer", () => {
  const f = fixture();
  f.sync("a", true);
  const a = f.navigate("a");
  f.flush();
  const scans = f.queries();
  f.resize();
  f.close("a");
  f.flush();
  expect(f.observed()).toBeNull();
  expect(f.messages.at(-1)).toMatchObject({ id: a, action: "close" });
  f.resize();
  expect(f.frames).toHaveLength(0);
  expect(f.queries()).toBe(scans);
});

test("opening the sidebar built-in browser dispatches native toggle-browser-panel with matching origin and source", () => {
  const dispatched: any[] = [];
  const win: any = {
    addEventListener() {},
    visualViewport: { addEventListener() {} },
    dispatchEvent(evt: any) { dispatched.push(evt); return true; },
  };
  const doc = {
    addEventListener() {},
    hidden: false,
    documentElement: { hasAttribute: () => false },
    querySelector: () => null,
    querySelectorAll: () => [],
  };
  class FakeMessageEvent {
    type: string;
    data: any;
    origin: string;
    source: any;
    constructor(type: string, init: any) {
      this.type = type;
      this.data = init?.data;
      this.origin = init?.origin ?? "";
      this.source = init?.source ?? null;
    }
  }
  runInNewContext(source, {
    window: win, document: doc, URL, crypto,
    location: { origin: "http://127.0.0.1:8214" },
    MessageEvent: FakeMessageEvent,
    innerWidth: 400, innerHeight: 800,
    getComputedStyle: () => ({ visibility: "visible" }),
    requestAnimationFrame: () => {},
    MutationObserver: class { observe() {} },
    ResizeObserver: class { observe() {} disconnect() {} },
  });
  win.solnextBrowser.connect(() => {});
  expect(win.solnextBrowser.open()).toBe(true);
  expect(dispatched).toHaveLength(1);
  expect(dispatched[0].origin).toBe("http://127.0.0.1:8214");
  expect(dispatched[0].source).toBe(win);
  expect(dispatched[0].data).toEqual({
    type: "toggle-browser-panel",
    open: true,
    initiator: "side_panel_menu",
    source: "manual",
  });
  expect(win.solnextBrowser.open("https://example.org/")).toBe(true);
  expect(dispatched).toHaveLength(2);
  expect(dispatched[1].origin).toBe("http://127.0.0.1:8214");
  expect(dispatched[1].source).toBe(win);
  expect(dispatched[1].data).toMatchObject({
    type: "open-browser-tab",
    initialUrl: "https://example.org/",
    initiator: "side_panel_menu",
    source: "manual",
  });
});
