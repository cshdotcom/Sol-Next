// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

function fixture(name: "identity" | "mobile") {
  const frames: Function[] = [];
  const watches = new Map<any, { options: any, notify: Function }>();
  const viewportEvents = new Map<string, Function>();
  const styles = new Map<string, string>();
  const attributes = new Set<string>();
  let scans = 0;
  const node = (marker: string) => ({
    nodeType: 1, isConnected: true, childElementCount: 3,
    matches: (s: string) => s.split(",").includes(marker),
    closest(s: string) { return this.matches(s) ? this : null },
    hasAttribute: () => false,
    querySelector() { scans++; return null },
    querySelectorAll() { scans++; return [] },
  });
  const root = {
    ...node("html"), childElementCount: 0,
    style: { setProperty: (k: string, value: string) => styles.set(k, value) },
    setAttribute: (k: string) => attributes.add(k),
    toggleAttribute: (k: string, on: boolean) => on ? attributes.add(k) : attributes.delete(k),
  };
  const visualViewport = {
    width: 400, height: 800,
    addEventListener: (k: string, fn: Function) => viewportEvents.set(k, fn),
  };
  runInNewContext(readFileSync(new URL("../android/" + name + ".js", import.meta.url), "utf8"), {
    document: { documentElement: root, readyState: "loading", addEventListener() {}, querySelector() { return null } },
    window: { visualViewport, addEventListener() {} }, innerHeight: 800, innerWidth: 400,
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    matchMedia: () => ({ matches: true, addEventListener() {} }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class {
      constructor(private notify: Function) {}
      observe(el: any, options: any) {
        if (options.childList || options.characterData) watches.set(el, { options, notify: this.notify });
      }
    },
  });
  const main = watches.get(root)!;
  return {
    node, root, main, watches, frames, visualViewport, viewportEvents, styles, attributes,
    scans: () => scans,
    flush() { for (const frame of frames.splice(0)) frame() },
    change(target: object, ...addedNodes: object[]) {
      main.notify([{ type: "childList", target, addedNodes, removedNodes: [] }]);
    },
  };
}

for (const script of ["mobile", "identity"] as const) {
  test(script + " ignores non-animated Markdown and entire transcript insertions", () => {
    const f = fixture(script);
    expect(f.main.options.characterData).toBeFalsy();
    const row = f.node("div");
    for (const marker of ["[data-thread-user-message-navigation-content]", '[data-markdown-text-style="assistant-message"]']) {
      const transcript = f.node(marker);
      f.change(f.root, transcript);
      for (let i = 0; i < 500; i++) f.change(transcript, row);
    }
    expect(f.scans()).toBe(0);
    expect(f.frames).toHaveLength(0);
  });
}

test("identity still observes in-place text updates on the application title", () => {
  const f = fixture("identity");
  const text = { nodeType: 3, data: "ChatGPT" };
  const title = { ...f.node("head title"), childElementCount: 0, childNodes: [text] };
  f.change(f.root, title);
  f.flush();
  expect(text.data).toBe("Codex");
  const watch = f.watches.get(title)!;
  expect(watch.options.characterData).toBe(true);
  text.data = "Settings | ChatGPT";
  watch.notify([{ type: "characterData", target: { ...text, parentElement: title } }]);
  f.flush();
  expect(text.data).toBe("Settings | Codex");
});

test("mobile retains keyboard resizing and schedules shell changes", () => {
  const f = fixture("mobile");
  f.visualViewport.height = 420;
  f.viewportEvents.get("resize")!();
  f.viewportEvents.get("scroll")!();
  expect(f.frames).toHaveLength(1);
  f.flush();
  expect(f.styles.get("--codex-visible-height")).toBe("420px");
  expect(f.attributes.has("data-codex-ime")).toBe(true);
  f.change(f.root, f.node("[data-app-shell-tabs]"));
  expect(f.frames).toHaveLength(1);
});

test("mobile does not attach drawer overlay to Settings rail and closes sidebar on exit", () => {
  const frames: Function[] = [];
  const watches = new Map<any, Function>();
  const rootAttrs = new Set<string>();
  const asideAttrs = new Set<string>();
  let settingsMounted = true;
  let sidebarExpanded = true;
  let toggleClicks = 0;

  const toggleBtn = {
    disabled: false,
    closest: () => null,
    click() {
      toggleClicks++;
      sidebarExpanded = false;
    },
  };
  const host = {
    append() {},
    removeAttribute() {},
  };
  const aside: any = {
    nodeType: 1,
    isConnected: true,
    parentElement: host,
    closest: (s: string) => (s.includes("aside.app-shell-left-panel") ? aside : null),
    querySelector: (s: string) => (s === "#settings-search" && settingsMounted ? { id: "settings-search" } : null),
    setAttribute: (k: string) => asideAttrs.add(k),
    removeAttribute: (k: string) => asideAttrs.delete(k),
    append() {},
    addEventListener() {},
    removeEventListener() {},
  };
  const sidebar = {
    closest: (s: string) => (s.includes("aside.app-shell-left-panel") ? aside : null),
  };
  const root: any = {
    nodeType: 1,
    isConnected: true,
    style: { setProperty() {} },
    setAttribute: (k: string) => rootAttrs.add(k),
    removeAttribute: (k: string) => rootAttrs.delete(k),
    toggleAttribute: (k: string, on: boolean) => (on ? rootAttrs.add(k) : rootAttrs.delete(k)),
  };
  runInNewContext(readFileSync(new URL("../android/mobile.js", import.meta.url), "utf8"), {
    document: {
      documentElement: root,
      readyState: "complete",
      hidden: false,
      addEventListener() {},
      getElementById: (id: string) => (id === "app-shell-sidebar" ? sidebar : id === "settings-search" && settingsMounted ? { id } : null),
      querySelector: () => null,
      querySelectorAll: (s: string) => (sidebarExpanded && s.includes("aria-expanded") ? [toggleBtn] : []),
      createElement: () => ({ setAttribute() {}, addEventListener() {}, append() {}, remove() {}, style: { removeProperty() {} } }),
      createElementNS: () => ({ setAttribute() {}, append() {} }),
    },
    window: { addEventListener() {}, visualViewport: { width: 390, height: 844, scale: 1, offsetTop: 0, addEventListener() {} } },
    innerHeight: 844,
    innerWidth: 390,
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    matchMedia: () => ({ matches: true, addEventListener() {} }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class {
      constructor(private notify: Function) {}
      observe(el: any) { watches.set(el, this.notify); }
    },
  });
  const flush = () => { for (const fn of frames.splice(0)) fn(); };
  flush();
  expect(asideAttrs.has("data-codex-mobile-drawer")).toBe(false);
  expect(rootAttrs.has("data-codex-drawer-open")).toBe(false);

  // Leave Settings -> leftover expanded sidebar must be collapsed rather than opening a drawer
  settingsMounted = false;
  watches.get(root)!([{
    type: "childList",
    target: root,
    addedNodes: [],
    removedNodes: [{ nodeType: 1, childElementCount: 0, matches: (s: string) => s.includes("#settings-search") }],
  }]);
  flush();
  expect(toggleClicks).toBe(1);
  expect(asideAttrs.has("data-codex-mobile-drawer")).toBe(false);
  expect(rootAttrs.has("data-codex-drawer-open")).toBe(false);
});
