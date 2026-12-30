// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { test, expect } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const session = readFileSync(new URL("../android/session.js", import.meta.url), "utf8");
test("desktop browser availability is not a regional diagnosis or an authorization override", () => {
  const root={lang:"zh-CN"};
  const label=runInNewContext(session+"\n;globalThis.__mobileLabel",{
    window:{fetch(){}},location:{hash:""},URL,URLSearchParams,document:{documentElement:root}
  });
  const id="settings.browserPlugin.restrictedAvailabilityDescription";
  const original="已被你的组织停用，或在你所在地区不可用";
  const template=Object.freeze([Object.freeze({type:0,value:original})]);
  expect(label(original,id)).toContain("内置浏览器");
  expect(label(template,id)[0].value).not.toContain("地区");
  expect(label(template,"browser.auth.error.unsupportedRegion")).toBe(template);
  expect(label(undefined,id)).toBeUndefined();
  root.lang="en-US";
  expect(label(template,id)[0].value).toContain("Desktop browser automation");
  expect(label(original,"orbit.eligibility.regionTitle")).toBe(original);
});
function boot(native?: unknown, dispose?: symbol) {
  // Exercise both missing APIs even on a test runtime with native support.
  return runInNewContext(session + "\n;[globalThis.DisposableStack, Symbol.dispose]", {
    window: {fetch() {}}, location: {hash: ""}, URL, URLSearchParams,
    DisposableStack: native, Symbol: {for: Symbol.for, ...(dispose ? {dispose} : {})},
    SuppressedError: undefined,
  });
}

test("WebView 124 transfers turn subscriptions and cleans up exactly once in reverse order", () => {
  const [Stack, key] = boot();
  expect(typeof key).toBe("symbol");
  const calls: string[] = [];
  const stack = new Stack();
  const resource = {name: "stream", [key]() { calls.push(this.name); }};
  expect(stack.use(resource)).toBe(resource);
  expect(stack.use(null)).toBeNull();
  expect(stack.use(undefined)).toBeUndefined();
  expect(stack.adopt("turn", (id: string) => calls.push(id))).toBe("turn");
  stack.defer(() => calls.push("unsubscribe"));
  const moved = stack.move();
  expect(stack.disposed).toBe(true);
  expect(moved.disposed).toBe(false);
  stack[key]();
  expect(calls).toEqual([]);
  expect(moved[key]).toBe(moved.dispose);
  moved.defer(() => moved.dispose());
  moved[key]();
  moved.dispose();
  expect(moved.disposed).toBe(true);
  expect(calls).toEqual(["unsubscribe", "turn", "stream"]);
  for (const run of [() => stack.move(), () => stack.use(null),
    () => stack.defer(() => {}), () => stack.adopt(1, () => {})]) {
    expect(run).toThrow(/already disposed/);
  }
});

test("cleanup validates callbacks and preserves earlier failures while releasing remaining resources", () => {
  const [Stack] = boot();
  const stack = new Stack();
  expect(() => stack.use({})).toThrow();
  expect(() => stack.adopt(1, null)).toThrow();
  expect(() => stack.defer(42)).toThrow();
  let cleaned = false;
  stack.defer(() => { cleaned = true; });
  stack.defer(() => { throw "second"; });
  stack.defer(() => { throw "first"; });
  let failure;
  try { stack.dispose(); } catch (e) { failure = e; }
  expect(failure).toMatchObject({name: "SuppressedError", error: "second", suppressed: "first"});
  expect(cleaned).toBe(true);
  expect(stack.disposed).toBe(true);
});

test("existing disposal symbols and native stack constructors are preserved", () => {
  const key = Symbol("existing");
  const [Stack, existing] = boot(undefined, key);
  expect(existing).toBe(key);
  expect(Stack.prototype[key]).toBe(Stack.prototype.dispose);
  class NativeStack {}
  const [native, unchanged] = boot(NativeStack, key);
  expect(native).toBe(NativeStack);
  expect(unchanged).toBe(key);
});
