// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync } from "node:fs";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { desktopForPackage } from "../desktop-builds.mjs";
import { compactTextSource, patchReplyAnimation } from "../renderer-patches.mjs";
const compactSettledText = Function("return (" + compactTextSource + ")")();

const stock = "p=t.isStreaming&&(t.animate??!0)&&!d,h=null==n";
test("an unrelated renderer with a similar or ambiguous adaptive queue fails closed", () => {
  for (const input of ["", stock, stock + stock, stock.replace("!d", "!r"), "async " + stock]) {
    expect(() => patchReplyAnimation(input)).toThrow("Unexpected chat renderer");
  }
});

// The private renderer must never be committed as a text fixture.
const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned chat applies both streaming stages, migrates the old patch and supports repacks", () => {
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(runtime!, "scratch/asar/package.json"), "utf8")));
  const patch = (source: string) => patchReplyAnimation(source, desktop);
  const index = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const [start, size, codec] = index["/assets/async/" + desktop.chat];
  const fd = openSync(join(runtime!, "web.pack"), "r");
  const bytes = Buffer.alloc(size);
  try { expect(readSync(fd, bytes, 0, size, start)).toBe(size) } finally { closeSync(fd) }
  const original = (codec === 2 ? brotliDecompressSync(bytes) : codec === 1 ? gunzipSync(bytes) : bytes).toString();
  const patched = patch(original);
  expect(patch(patched)).toBe(patched);
  expect(() => patch(patched + " ")).toThrow();
  expect(() => patch(original + stock)).toThrow();
  const expression = patched.match(/p=(t\.isStreaming[^,]+),h=null==n/)![1];
  const queue = Function("t", "d", "globalThis", "return " + expression);
  const fade = patched.match(/receivedCodeCloser:"`"===t\.children\[e\.length\]&&\/\[ \\t\\r\\n\]\/\.test\(t\.children\.charAt\(e\.length\+1\)\),animate:([^,]+),fadeSegmentDelayMs/)![1];
  const animateText = Function("t", "d", "p", "return " + fade);
  const queueOnly = patched.replace(",animate:" + fade + ",fadeSegmentDelayMs", ",animate:!d&&t.animate,fadeSegmentDelayMs");
  expect(queueOnly).not.toBe(patched);
  const unmodified = queueOnly.replace("p=" + expression + ",h=null==n", stock);
  expect(unmodified).not.toBe(queueOnly);
  expect(patch(unmodified)).toBe(patched);
  expect(patch(queueOnly)).toBe(patched);
  expect(() => patch(unmodified.replace(",animate:!d&&t.animate,fadeSegmentDelayMs",
    ",animate:" + fade + ",fadeSegmentDelayMs"))).toThrow();
  for (const kind of [undefined, "assistant-message", "user-message", "other"]) {
    for (const isStreaming of [false, true]) for (const animate of [undefined, false, true]) {
      for (const reduce of [false, true]) for (const pref of [false, true, undefined, "true"]) {
        const active = isStreaming && animate !== false && !reduce;
        const props = { isStreaming, animate, textStyle: kind ? {kind} : undefined };
        const queued = queue(props, reduce, {__mobileReplyAnimation:pref});
        expect(queued).toBe(active && (kind !== "assistant-message" || pref === true));
        const original = !reduce && animate;
        const value = animateText(props, reduce, queued);
        const assistantStream = kind === "assistant-message" && isStreaming;
        expect(value).toBe(assistantStream && !queued ? false : original);
        // The renderer interprets an absent animate prop as isStreaming.
        if (assistantStream) expect(value ?? isStreaming).toBe(queued);
      }
    }
  }
});

function textToken() {
  return {
    segmentKeys: [1,2,3,4,5,6],
    parts: [{kind: "text", segments: ["👩🏽‍💻","中"," A","\n","é","！"]}],
    startIndex: 35,
  };
}

test("only already animated plain text is joined, without changing the pending tail or its keys", () => {
  const token = textToken();
  const timeline = {settledKeys: new Set([1,2,3,4,6])};
  const joined = compactSettledText(token, timeline);
  expect(joined.segmentKeys).toEqual([1,5,6]);
  expect(joined.parts[0].segments).toEqual(["👩🏽‍💻中 A\n","é","！"]);
  expect(joined.startIndex).toBe(35);
  expect(token).toEqual(textToken());
  timeline.settledKeys.add(5);
  const done = compactSettledText(token, timeline);
  expect(done.parts[0].segments).toEqual([token.parts[0].segments.join("")]);
  expect(done.segmentKeys).toEqual([1]);
});

test("a selection freezes the existing fade boundary until released", () => {
  const before = Object.getOwnPropertyDescriptor(globalThis, "getSelection");
  let selecting = true;
  Object.defineProperty(globalThis, "getSelection", {configurable:true, value:() => ({isCollapsed:!selecting})});
  try {
    const token = textToken(), timeline = {settledKeys: new Set([1,2,3,4])};
    expect(compactSettledText(token,timeline)).toBe(token);
    selecting = false;
    const first = compactSettledText(token,timeline);
    expect(first.segmentKeys).toEqual([1,5,6]);
    selecting = true;
    timeline.settledKeys.add(5).add(6);
    expect(compactSettledText(token,timeline)).toEqual(first);
    selecting = false;
    expect(compactSettledText(token,timeline).segmentKeys).toEqual([1]);
  } finally {
    if (before) Object.defineProperty(globalThis, "getSelection", before);
    else Reflect.deleteProperty(globalThis, "getSelection");
  }
});

test("non-text decoration, gaps, unrelated timelines and short tokens cannot be folded", () => {
  const done = {settledKeys: new Set([1,2,3,4,5,6])};
  const token = textToken();
  for (const unchanged of [
    {...token,parts:[...token.parts,{kind:"link"}]},
    {...token,parts:[{...token.parts[0],kind:"code"}]},
    {...token,segmentKeys:[1,2,3]},
    {...token,segmentKeys:[1,2,3,7,5,6]},
    {...token,parts:[]},
  ]) expect(compactSettledText(unchanged,done)).toBe(unchanged);
  expect(compactSettledText(token,{})).toBe(token);
  expect(compactSettledText(undefined,done)).toBeUndefined();
});
