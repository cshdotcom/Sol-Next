// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const source = readFileSync(new URL("../android/native-browser.js", import.meta.url), "utf8");

function fixture(extra: Record<string, unknown> = {}) {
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
    setTimeout, clearTimeout, location: {pathname: '/chat'}, performance, ...extra,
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
    browser, frames, messages, rect, document, window, queries: () => queries, observed: () => observed,
    flush() { for (const frame of frames.splice(0)) frame() },
    pan(offsetLeft: number, offsetTop: number, width: number, height: number) {
      Object.assign(window.visualViewport, { offsetLeft, offsetTop, width, height });
      window.visualViewport.emit("scroll");
    },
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

test("zoom and pan keep the page in the visible browser viewport and hide it off screen", () => {
  const f = fixture();
  f.sync("a", true);
  const id = f.navigate("a");
  f.flush();
  f.pan(20, 40, 200, 400);
  f.flush();
  expect(f.messages.at(-1)).toMatchObject({id, action:"layout", visible:true, x:0.1, y:0.1, right:1, bottom:1});
  f.pan(370, 40, 30, 400);
  f.flush();
  expect(f.messages.at(-1)).toMatchObject({id, action:"layout", visible:false});
});

test("service-based navigation sends the real title and back state even without a desktop snapshot", () => {
  const f = fixture();
  const events: any[] = [];
  const update = (value: any) => events.push(value);
  const identity = {browserTabId:"a", conversationId:"chat"};
  f.browser.handle({type:"browser-sidebar-sync",payload:{...identity, visible:true}},update);
  f.browser.handle({...identity, command:{type:"navigate",url:"https://example.org/"}},update);
  const id = f.messages.at(-1).id;
  expect(events.at(-1).snapshot).toMatchObject({isLoading:true,canGoBack:false});
  f.browser.receive({type:"browser-state", id, title:"Page",url:"https://example.org/next",back:true,committed:true});
  expect(events.at(-1)).toMatchObject({...identity, snapshot:{title:"Page",url:"https://example.org/next",canGoBack:true,isLoading:false}});
  f.close("a");
  const n = events.length;
  f.browser.receive({type:"browser-state",id, title:"late"});
  expect(events.length).toBe(n);
});

function captureFixture() {
  const elements: any[] = [];
  const pastes: any[] = [];
  const drawn: any[] = [];
  const editor = {
    textContent: "old draft", childNodes: [{}], focus() {},
    getClientRects: () => [{}], closest: () => null,
    dispatchEvent(ev: any) { pastes.push(ev); },
  };
  function element(tag: string) {
    const node: any = {
      tag, style: {}, append() {}, setAttribute() {}, setPointerCapture() {},
      showModal() { node.visible = true; }, close() { node.visible = false; },
      remove() { node.visible = false; },
      getBoundingClientRect: () => ({ left: 0, top: 0, width: 400, height: 800 }),
      getContext: () => ({
        drawImage(...args: unknown[]) { drawn.push(args); }, beginPath() {}, stroke() {},
        arc() { drawn.push("point"); }, rect() { drawn.push("region"); }, fillRect() {},
      }),
      toBlob(callback: Function) { callback(new Blob(["image"])); },
    };
    elements.push(node);
    return node;
  }
  const f = fixture({
    File, Image: class {
      width = 400; height = 800; onload!: Function;
      set src(value: string) { expect(value).toStartWith("data:image/jpeg;base64,"); this.onload(); }
    },
    DataTransfer: class {
      data = ""; file?: File;
      items = { add: (file: File) => { this.file = file; } };
      setData(_: string, data: string) { this.data = data; }
    },
    ClipboardEvent: class {
      constructor(public type: string, options: object) { Object.assign(this, options); }
    },
  });
  const queries = f.document.querySelectorAll.bind(f.document);
  Object.assign(f.document, {
    createElement: element, body: {append() {}}, getElementById: () => null,
    querySelectorAll: (s: string) => s.includes("data-codex-composer") ? [editor] : queries(s),
    querySelector: () => null,
  });
  const activation = { isActive: true };
  f.window.navigator = { userActivation: activation };
  f.window.getSelection = () => ({ collapse: (target: unknown, n: number) => {
    expect(target).toBe(editor); expect(n).toBe(1);
  } });
  f.sync("a", true);
  const id = f.navigate("a");
  f.flush();
  f.browser.receive({ type: "browser-state", id, title: "Page", committed: true, url: "https://example.org/" });
  return {
    ...f, activation, elements, pastes, drawn, id,
    capture(comment = false) {
      const command = comment ? {type: "set-interaction-mode", interactionMode: "comment"}
                              : {type: "capture-screenshot"};
      expect(f.browser.handle({type: "browser-sidebar-command", browserTabId: "a", command})).toBe(true);
      f.flush();
      return f.messages.at(-1).requestId;
    },
    reply(request: string) {
      f.browser.receive({ type: "browser-state", id, captureRequestId: request, captureJpeg: "/9j/AA==" });
    },
    node(tag: string) { return elements.find(el => el.tag === tag); },
    button(text: string) { return elements.find(el => el.tag === "button" && el.textContent === text); },
  };
}

test("page capture needs activation and rejects stale responses and hidden or switched tabs", () => {
  const f = captureFixture();
  f.activation.isActive = false;
  expect(f.capture()).toBeUndefined();
  f.activation.isActive = true;
  const request = f.capture();
  expect(f.messages.at(-1)).toMatchObject({ action: "capture", id: f.id });
  expect(request).toBeString();
  f.reply("unrelated");
  expect(f.elements).toHaveLength(0);
  f.sync("a", false);
  f.reply(request);
  expect(f.elements).toHaveLength(0);
  f.sync("a", true);
  const fresh = f.capture();
  f.navigate("a");
  f.reply(fresh);
  expect(f.elements).toHaveLength(0);
  expect(f.pastes).toHaveLength(0);
});

test("cancelled screenshots never leave the local preview or replace the chat draft", () => {
  const f = captureFixture();
  f.reply(f.capture());
  expect(f.node("dialog").visible).toBe(true);
  expect(f.node("strong").autofocus).toBe(true);
  expect(f.node("strong").tabIndex).toBe(-1);
  f.button("取消").onclick();
  f.flush();
  expect(f.node("dialog").visible).toBe(false);
  expect(f.pastes).toHaveLength(0);
  expect(JSON.stringify(f.messages)).not.toContain("/9j/");
});

test("desktop annotation command supports a point, a region, cropped images and explicit draft insertion", () => {
  const f = captureFixture();
  const request = f.capture(true);
  f.reply(request);
  f.reply(request);
  expect(f.elements.filter(el => el.tag === "dialog")).toHaveLength(1);
  f.flush();
  expect(f.messages.at(-1)).toMatchObject({action: "layout", visible: false});
  const canvas = f.node("canvas");
  const tap = { pointerId: 1, isPrimary: true, clientX: 100, clientY: 130 };
  canvas.onpointerdown(tap);
  canvas.onpointerup({...tap, type: "pointerup"});
  expect(f.drawn).toContain("point");
  canvas.onpointerdown(tap);
  canvas.onpointerup({...tap, type: "pointerup", clientX: 300, clientY: 330});
  expect(f.drawn).toContain("region");
  const crop = f.node("input");
  expect(crop.disabled).toBe(false);
  crop.checked = true;
  crop.onchange();
  f.node("textarea").value = "review this";
  expect(f.pastes).toHaveLength(0);
  f.button("添加至草稿").onclick();
  f.flush();
  expect(f.pastes).toHaveLength(2);
  expect(f.pastes[0].clipboardData.data).toBe("\nreview this");
  expect(f.pastes[1].clipboardData.file.type).toBe("image/jpeg");
  expect(f.drawn.at(-1).slice(1)).toEqual([100,130,200,200,0,0,200,200]);
  expect(f.pastes.every(event => event.type === "paste")).toBe(true);
});
