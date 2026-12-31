// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { currentDesktop, desktopForPackage } from "../desktop-builds.mjs";
import { patchDirectDrawerMenus, patchDrawerTouchMenus } from "../renderer-patches.mjs";

const mobile = readFileSync(new URL("../android/mobile.js", import.meta.url), "utf8");
const mobileCss = readFileSync(new URL("../android/mobile.css", import.meta.url), "utf8");

// Exercise the injected script and its real pointer listeners. Deliberately
// leave the native pane mounted after a toggle to simulate a slow renderer.
function sheet(right = false) {
  let now = 0, id = 0, reads = 0, toggles = 0, overlay = false, captured = 0;
  const frames = new Map<number, Function>();
  const timers = new Map<number, Function>();
  function flush(queue = frames) {
    const pending = [...queue.values()];
    queue.clear();
    for (const callback of pending) callback();
  }
  function element() {
    const attrs = new Map<string, string>();
    const listeners = new Map<string, { fn: Function; capture: boolean; passive: boolean }>();
    const style: any = {
      setProperty(k: string, v: string) { this[k] = v; },
      removeProperty(k: string) { delete this[k]; },
    };
    return {
      children: [] as any[], style, dataset: {}, isConnected: true,
      append(...children: any[]) { this.children.push(...children); },
      remove() { this.isConnected = false; },
      addEventListener: (key: string, fn: Function, options: any = {}) =>
        listeners.set(key, { fn, capture: options === true || !!options.capture, passive: !!options.passive }),
      removeEventListener(key: string, fn: Function, options: any = {}) {
        const entry = listeners.get(key);
        if (entry?.fn === fn && entry.capture === (options === true || !!options.capture)) listeners.delete(key);
      },
      emit(type: string, properties: { stoppedInRow?: boolean } & Record<string, unknown> = {}) {
        const entry = listeners.get(type);
        if (!entry || (properties.stoppedInRow && !entry.capture)) return;
        if (properties.stoppedInRow) expect(entry.passive).toBe(true);
        entry.fn({ target: this, type, ...properties });
      },
      setAttribute: (k: string, v: string) => attrs.set(k, v),
      getAttribute: (k: string) => attrs.get(k),
      hasAttribute: (k: string) => attrs.has(k),
      removeAttribute: (k: string) => attrs.delete(k),
      toggleAttribute() {}, closest: () => null,
      setPointerCapture() { captured++; },
      getClientRects: () => [{}],
    };
  }
  const host = element();
  const panel = {
    ...element(), parentElement: host,
    getBoundingClientRect() { reads++; return { width: 320 }; },
    querySelector: (s: string) => right && s === "[data-app-shell-tabs]" ? {} : null,
    querySelectorAll: () => [],
  };
  const button = { ...element(), click: () => toggles++ };
  button.setAttribute("aria-label", right ? "Close panel" : "Hide sidebar");
  const window: any = element();
  runInNewContext(mobile, {
    window, innerWidth: 390, innerHeight: 844,
    document: {
      documentElement: element(), addEventListener() {},
      createElement: element, createElementNS: element, createTextNode: (data: string) => ({ data }),
      getElementById: (name: string) => !right && name === "app-shell-sidebar" ? { closest: () => panel } : null,
      querySelector: () => null,
      querySelectorAll(s: string) {
        if (overlay && s.includes("dialog[open]")) return [element()];
        if (right && s.startsWith("aside[")) return [panel];
        if (s === "button[aria-label]" || (!right && s.includes("aria-expanded"))) return [button];
        return [];
      },
    },
    matchMedia: () => ({ matches: true, addEventListener() {} }),
    getComputedStyle: () => ({ visibility: "visible" }),
    MutationObserver: class { observe() {} },
    performance: { now: () => now },
    requestAnimationFrame: (fn: Function) => { frames.set(++id, fn); return id; },
    cancelAnimationFrame: (token: number) => frames.delete(token),
    setTimeout: (fn: Function) => { timers.set(++id, fn); return id; },
    clearTimeout: (token: number) => timers.delete(token),
  });
  flush();
  const handle = right ? panel.children.at(-1) : panel;
  const shade = host.children[0];
  function pointer(type: string, dx: number, dy: number, time: number, extra = {}) {
    now = time;
    handle.emit("pointer" + type, {
      clientX: 150 + (right ? dx : -dx), clientY: 80 + dy, timeStamp: time,
      isPrimary: true, button: 0, pointerId: 7, pointerType: "touch",
      preventDefault() { throw new Error("must leave scrolling to the browser"); },
      ...extra,
    });
  }
  function click() {
    let blocked = false;
    handle.emit("click", { isTrusted: true, detail: 1, preventDefault() { blocked = true; }, stopImmediatePropagation() {} });
    return blocked;
  }
  return {
    handle, panel, shade, window, click, pointer, frames, timers, flush,
    block: () => { overlay = true; },
    stats: () => ({ reads, toggles, captured }),
    offset: () => panel.style[right ? "--codex-right-drag" : "--codex-drag-x"],
  };
}

test("the inner sidebar scrollport reserves horizontal gestures without losing vertical pan or zoom", () => {
  // Chromium only intersects touch-action up to the nearest scrolling ancestor.
  // A pan-y rule on the outer aside by itself still produces pointercancel.
  const rule = mobileCss.match(/\[data-codex-mobile-drawer\][^{}]*\[data-app-action-sidebar-scroll\][^{}]*\{([^{}]*)\}/)?.[1];
  expect(rule).toContain("touch-action: pan-y pinch-zoom;");
  expect(rule).toContain("overscroll-behavior-y: contain;");
});

test("the companion cannot intercept drawer gestures and retains its layout", () => {
  const rule = mobileCss.match(/html\[data-codex-drawer-open\] body > #solnext-avatar-overlay-frame\s*\{([^{}]*)\}/)?.[1];
  expect(rule).toContain("visibility: hidden !important");
  expect(rule).toContain("pointer-events: none !important");
  expect(rule).not.toContain("display:");
});

test("a sidebar row stopping propagation cannot strand a horizontal swipe or its cancellation", () => {
  const row = { target: { closest: () => null }, stoppedInRow: true };
  const s = sheet();
  s.pointer("down", 0, 0, 0, row);
  s.pointer("move", 120, 4, 90, row);
  expect(s.frames.size).toBe(1);
  s.pointer("cancel", 120, 4, 95, row);
  expect(s.frames.size).toBe(0);
  expect(s.stats().toggles).toBe(0);
  s.pointer("down", 0, 0, 200, row);
  s.pointer("move", 110, 3, 700, row);
  s.pointer("up", 112, 5, 800, row);
  expect(s.stats().toggles).toBe(1);
  expect(s.click()).toBe(true);
});

test("taps, vertical pans, diagonal starts and reverse swipes never measure or dismiss", () => {
  const s = sheet();
  for (const [dx, dy] of [[1, 1], [4, 30], [13, 12], [-16, 0]]) {
    s.pointer("down", 0, 0, 0);
    s.pointer("move", dx, dy, 10);
    s.pointer("up", dx === 1 ? dx : 110, 1, 60);
    expect(s.click()).toBe(false);
  }
  expect(s.stats()).toEqual({ reads: 0, toggles: 0, captured: 0 });
  expect(s.frames.size).toBe(0);
});

for (const right of [false, true]) {
  const side = right ? "preview" : "drawer";
  test(side + " coalesces moves, ignores child capture loss and uses the final release position", () => {
    const s = sheet(right);
    s.pointer("down", 0, 0, 0);
    s.pointer("move", 16, 2, 70);
    s.handle.emit("lostpointercapture", { target: {}, pointerId: 7 });
    s.pointer("move", 32, 4, 160);
    expect(s.frames.size).toBe(1);
    s.flush();
    expect(s.offset()).toBe(right ? "32px" : "-32px");
    expect(s.shade.style.opacity).toBe("0.9");
    expect(s.shade.hasAttribute("data-codex-shade-dragging")).toBe(true);
    s.pointer("move", 35, 6, 180);
    s.pointer("up", 105, 8, 340);
    s.flush();
    expect(s.offset()).toBe(right ? "100%" : "-100%");
    expect(s.shade.style.opacity).toBe("0");
    expect(s.shade.hasAttribute("data-codex-shade-dragging")).toBe(false);
    expect(s.window.__codexMobile.closeIfOpen()).toBe(true);
    expect(s.stats()).toEqual({ reads: 1, toggles: 1, captured: 1 });
    expect(s.click()).toBe(true);
    s.flush(s.timers);
    expect(s.offset()).toBeUndefined();
    expect(s.stats().toggles).toBe(1);
  });

  test(side + " accepts a quick fling even when no move was delivered", () => {
    const s = sheet(right);
    s.pointer("down", 0, 0, 0);
    s.pointer("up", 44, 4, 52);
    expect(s.stats()).toEqual({ reads: 1, toggles: 1, captured: 0 });
  });
}

test("system cancellation, lost capture, second finger and blur discard pending paint", () => {
  for (const reason of ["pointercancel", "lostpointercapture", "multitouch", "blur"]) {
    const s = sheet();
    s.pointer("down", 0, 0, 0);
    s.pointer("move", 106, 0, 110);
    s.handle.emit("pointercancel", { pointerId: 8 });
    expect(s.frames.size).toBe(1);
    if (reason === "multitouch") s.pointer("down", 70, 0, 120, { pointerId: 8, isPrimary: false });
    else if (reason === "blur") s.window.emit("blur");
    else s.handle.emit(reason, { pointerId: 7 });
    s.pointer("up", 115, 0, 140);
    expect(s.frames.size).toBe(0);
    expect(s.stats().toggles).toBe(0);
    expect(s.offset()).toBeUndefined();
  }
});

test("a pause, reversal, vertical finish or overlay prevents dismissal and the next tap works", () => {
  for (const [x, y, t, overlay] of [[44, 0, 260, 0], [20, 0, 60, 0], [110, 165, 120, 0], [112, 3, 90, 1]]) {
    const s = sheet();
    s.pointer("down", 0, 0, 0);
    s.pointer("move", 44, 0, 50);
    s.flush();
    if (overlay) s.block();
    s.pointer("up", x, y, t);
    expect(s.stats().toggles).toBe(0);
    expect(s.offset()).toBeUndefined();
    s.pointer("down", 0, 0, t + 10);
    s.pointer("up", 0, 0, t + 20);
    expect(s.click()).toBe(false);
  }
});

const menuDown = 'B=e=>{!eW||e.defaultPrevented||0!==e.button||e.ctrlKey||(tr(),e.preventDefault())}';
const menuClick = 'V=e=>{if(eW&&!J&&!e.defaultPrevented&&0===e.button&&!e.ctrlKey&&0!==e.detail){let e=!tn||e5.current;ta(e),e&&e1.current?.focus({preventScroll:!0})}}';
const trigger = menuDown + ";" + menuClick;

function drawerMenu(code: string, inside = true, hover = false, disabled = false) {
  const s = sheet();
  let opens = 0;
  const open = () => { opens++; s.block(); };
  const handlers = Function("ta", "J", "eW",
    "let B,V,tn=false,e5={current:false},e1={},tr=()=>{};" + code + ";return {B,V}")(open, disabled, hover);
  const currentTarget = { closest: (selector: string) => inside && selector === "[data-codex-mobile-drawer]" ? s.panel : null };
  const event = (extra = {}) => ({
    button: 0, ctrlKey: false, currentTarget, defaultPrevented: false,
    preventDefault() { this.defaultPrevented = true; }, ...extra,
  });
  return {
    s, opens: () => opens,
    down(type = "touch") {
      s.pointer("down", 0, 0, 0, {pointerType:type});
      const e = event({pointerType:type});
      handlers.B(e);
      // Radix composes the button handler before its own default action.
      if (!e.defaultPrevented && !disabled) open();
    },
    click(extra = {}) {
      if (!s.click()) handlers.V(event({detail:1,nativeEvent:{pointerType:"touch"},...extra}));
    },
  };
}

test("swipe from a drawer menu closes the drawer without opening a submenu", () => {
  const patched = patchDrawerTouchMenus(trigger);
  for (const code of [trigger, patched]) {
    const menu = drawerMenu(code);
    menu.down();
    menu.s.pointer("move", 48, 1, 46);
    menu.s.pointer("up", 204, 6, 180);
    menu.click();
    expect(menu.opens()).toBe(code === trigger ? 1 : 0);
    expect(menu.s.stats().toggles).toBe(code === trigger ? 0 : 1);
  }
});

test("drawer touch opens once on tap, never from a scroll, keyboard click or cancellation", () => {
  const code = patchDrawerTouchMenus(trigger);
  for (const nativeEvent of [{pointerType:"touch"}, {sourceCapabilities:{firesTouchEvents:true}}]) {
    const menu = drawerMenu(code);
    menu.down();
    expect(menu.opens()).toBe(0);
    menu.s.pointer("up", 1, 1, 80);
    menu.click({nativeEvent});
    expect(menu.opens()).toBe(1);
    expect(menu.s.stats().toggles).toBe(0);
  }
  const vertical = drawerMenu(code);
  vertical.down();
  vertical.s.pointer("move", 2, 45, 30);
  vertical.s.pointer("cancel", 2, 68, 50);
  expect(vertical.opens()).toBe(0);
  expect(vertical.s.stats().toggles).toBe(0);
  for (const extra of [{detail:0}, {ctrlKey:true}, {defaultPrevented:true}]) {
    const menu = drawerMenu(code);
    menu.down();
    menu.click(extra);
    expect(menu.opens()).toBe(0);
  }
  const disabled = drawerMenu(code, true, false, true);
  disabled.down();
  disabled.click();
  expect(disabled.opens()).toBe(0);
});

test("mouse, hover and dropdowns outside the drawer keep their original timing", () => {
  const code = patchDrawerTouchMenus(trigger);
  for (const type of ["pen", "mouse", "touch"]) {
    const menu = drawerMenu(code, type !== "touch");
    menu.down(type);
    expect(menu.opens()).toBe(1);
    menu.click({nativeEvent:{pointerType:type}});
    expect(menu.opens()).toBe(1);
  }
  const hover = drawerMenu(code, false, true);
  hover.down("mouse");
  expect(hover.opens()).toBe(0);
  hover.click({nativeEvent:{pointerType:"mouse"}});
  expect(hover.opens()).toBe(1);
  expect(patchDrawerTouchMenus(code)).toBe(code);
  for (const bad of [menuDown, menuClick, trigger+menuDown, trigger+code]) {
    expect(() => patchDrawerTouchMenus(bad)).toThrow();
  }
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("the pinned mobile renderer contains precisely the matched drawer triggers", () => {
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(runtime!, "scratch/asar/package.json"), "utf8")));
  if (desktop !== currentDesktop) return;
  const ix = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const [start, size, codec] = ix["/assets/async/" + desktop.events];
  const bytes = readFileSync(join(runtime!, "web.pack")).subarray(start, start+size);
  const source = (codec === 2 ? brotliDecompressSync(bytes) : codec === 1 ? gunzipSync(bytes) : bytes).toString();
  expect(source.includes("onPointerDown:B,onClick:V,onKeyDown:H")).toBe(true);
  const direct = patchDirectDrawerMenus(source);
  expect(patchDirectDrawerMenus(direct) === direct).toBe(true);
  expect(direct.includes(patchDirectDrawerMenus(directTrigger))).toBe(true);
  const patched = patchDrawerTouchMenus(source);
  expect(patchDrawerTouchMenus(patched) === patched).toBe(true);
  for (const handler of patchDrawerTouchMenus(trigger).split(";V=")) expect(patched.includes(handler)).toBe(true);
});

const directTrigger = 'onPointerDown:r.m(e.onPointerDown,e=>{!i&&0===e.button&&!1===e.ctrlKey&&(s.onOpenToggle(),s.open||e.preventDefault())}),onKeyDown:r.m(e.onKeyDown,';
test("custom sidebar dropdown bypassing hover wrapper opens on tap and never on swipe", () => {
  const code = patchDirectDrawerMenus(directTrigger);
  for (const kind of ["swipe","tap","mouse","desktop","wrapped"]) {
    const s = sheet();
    let opens = 0;
    const open = () => { opens++; s.block(); };
    const e = kind === "wrapped" ? {onPointerDown:open} : {onPointerDownCapture:()=>{}};
    const menu = Function("e","s","let i=false,r={m:(fn,action)=>ev=>{fn?.(ev);if(!ev.defaultPrevented)action(ev)}};return ({"+code+"()=>{})})")(e,{onOpenToggle:open});
    const currentTarget = {closest:()=>kind==="desktop"?null:s.panel};
    const ev = {currentTarget,pointerType:kind==="mouse"?"mouse":"touch",button:0,ctrlKey:false,preventDefault(){}};
    if(kind==="wrapped") {expect(menu.onClick).toBeUndefined();continue;}
    s.pointer("down",0,0,0);
    menu.onPointerDown(ev);
    expect(opens).toBe(kind==="desktop"||kind==="mouse"?1:0);
    if(kind==="swipe")s.pointer("move",157,5,98);
    const dx=kind==="swipe"?204:0;
    s.pointer("up",dx,6,180);
    if(!s.click())menu.onClick({currentTarget,nativeEvent:{pointerType:ev.pointerType},button:0,detail:1});
    expect(opens).toBe(kind==="swipe"?0:1);
    expect(s.stats().toggles).toBe(kind==="swipe"?1:0);
  }
  for(const bad of ["",directTrigger+code,code+code])expect(()=>patchDirectDrawerMenus(bad)).toThrow();
});
