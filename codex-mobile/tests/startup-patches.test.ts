// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {expect, test} from "bun:test";
import {join} from "node:path";
import {readFileSync} from "node:fs";
import {Script} from "node:vm";
import {burstProcessorSource, mobileBootstraps, patchMobileBootstrap} from "../startup-patches.mjs";

const processor = Function("return (" + burstProcessorSource + ")")();
const delta = (delta: string, extra = {}) => ({
  method: "item/agentMessage/delta",
  params: {threadId: "t", turnId: "u", itemId: "m", delta, ...extra},
});
function harness(kind = "stdio") {
  const owner = {connection: {}, initialized: true, options: {transport: {kind}}};
  const delivered: any[] = [];
  class Lines {
    constructor(readonly options: any) {}
    drainLineQueue(rows: any[]) {
      for (const row of rows) {
        if (typeof row === "function") { row(); continue; }
        const result = this.options.onMessage(row, Buffer.byteLength(JSON.stringify(row)), {});
        expect(result.method).toBe(row.method);
      }
    }
    reset() {}
    setPaused(_: boolean) {}
  }
  const lines = processor(Lines, owner, {onMessage: (message: any) => {
    delivered.push(message);
    return {method: message.method, routeKind: "notification"};
  }});
  return {owner, lines, delivered};
}

test("first text delivered immediately, other deltas coalesced only within one drain", () => {
  const {lines, delivered} = harness();
  const chunks = Array.from({length: 80}, (_, i) => delta("段" + i));
  const text = chunks.map(c => c.params.delta).join("");
  lines.drainLineQueue([delta("首"), () => expect(delivered).toEqual([delta("首")]), ...chunks]);
  expect(delivered).toEqual([delta("首"), delta(text)]);
  expect(chunks[0]).toEqual(delta("段0"));
  lines.drainLineQueue([delta("下")]);
  expect(delivered[2]).toEqual(delta("下"));
});

test("requests, control, approval, command and lifecycle messages keep their order", () => {
  const {lines, delivered} = harness();
  for (const boundary of [
    {method: "turn/completed", params: {status:"interrupted"}},
    {method: "item/commandExecution/requestApproval", id: 5},
    {method: "item/commandExecution/outputDelta"},
    {method: "item/tool/call", id: 9}, {id: 21, result: {}},
    {method: "item/completed"}, {method: "error"},
    {...delta("special"), id: 0}, delta("metadata", {extra: true}),
    delta(""), delta("missing", {itemId: undefined}),
    delta("else", {threadId: "other"}), delta("else", {turnId: "other"}), delta("else", {itemId: "other"}),
  ]) {
    lines.drainLineQueue([delta("a"), delta("b"), delta("c"), boundary, delta("d"), delta("e"), delta("f")]);
    expect(delivered.splice(0)).toEqual([delta("a"), delta("bc"), boundary, delta("d"), delta("ef")]);
  }
});

test("discard unsent stale text on reset and reconnection, drain before pause", () => {
  const {owner, lines, delivered} = harness();
  lines.drainLineQueue([delta("1"), delta("2"), () => lines.reset(), delta("3"), delta("4"),
    () => {owner.connection = {};}, delta("5"), delta("6"), () => lines.setPaused(true)]);
  expect(delivered).toEqual([delta("1"), delta("3"), delta("5"), delta("6")]);
  lines.drainLineQueue([]);
  expect(delivered).toHaveLength(4);
});

test("oversized and non-stdio or pre-initialization traffic retains original messages", () => {
  const normal = [delta("a"), delta("b"), delta("c")];
  const large = [delta("a"), delta("b".repeat(9000)), delta("c".repeat(9000)), delta("d".repeat(20000))];
  for (const [kind, ready, list] of [["ws", true, normal], ["stdio", false, normal], ["stdio", true, large]] as const) {
    const {owner, lines, delivered} = harness(kind);
    owner.initialized = ready;
    lines.drainLineQueue(list);
    expect(delivered).toEqual(list);
  }
});

test("unexpected bootstrap names and partial input fail closed", () => {
  for (const name of [...mobileBootstraps, "unrelated.js"])
    expect(() => patchMobileBootstrap(name, "i=S??g;try{let f=w.flatMap")).toThrow();
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned mobile bootstraps parse, repack identically and reject source drift", () => {
  for (const name of mobileBootstraps) {
    const input = readFileSync(join(runtime!, "scratch/asar/.vite/build", name), "utf8");
    const patched = patchMobileBootstrap(name, input);
    new Script(patched);
    expect(patchMobileBootstrap(name, patched)).toBe(patched);
    expect(() => patchMobileBootstrap(name, patched + " ")).toThrow();
    expect(() => patchMobileBootstrap(name, input + " ")).toThrow();
    if (name.includes("816")) {
      expect(patched).toContain('turnId:I.turn.id}}finally{Promise.resolve()');
      expect(() => patchMobileBootstrap(name, patched.replace("i=S??g;try{let f=w.flatMap", ""))).toThrow();
    } else expect(patched).toContain(burstProcessorSource);
  }
});
