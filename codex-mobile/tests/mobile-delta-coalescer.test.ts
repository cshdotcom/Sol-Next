// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { createServer } from "node:net";
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { gzipSync } from "node:zlib";
import { MobileDeltaCoalescer } from "../codex-web/src/server/mobile-delta-coalescer";

function deltaEvent(
  method: string,
  delta: string,
  extra: Record<string, unknown> = {},
) {
  return {
    type: "ipc-main-event" as const,
    channel: "codex_desktop:message-for-view",
    args: [
      {
        type: "mcp-notification",
        hostId: "local",
        method,
        params: {
          threadId: "t1",
          turnId: "u1",
          itemId: "i1",
          delta,
          ...extra,
        },
      },
    ],
  };
}

test("coalescer delivers first token immediately, merges burst deltas, and flushes in FIFO order", async () => {
  let clock = 1000;
  const sent: Array<{ id: number; msg: any }> = [];
  const coalescer = new MobileDeltaCoalescer<any>(
    (id, msg) => sent.push({ id, msg }),
    30,
    1024,
    () => clock,
  );

  // First token: 0ms TTFT
  coalescer.send(1, deltaEvent("item/agentMessage/delta", "你"));
  expect(sent).toHaveLength(1);
  expect(sent[0].msg.args[0].params.delta).toBe("你");

  // Burst inside 30ms window: coalesced
  clock += 5;
  coalescer.send(1, deltaEvent("item/agentMessage/delta", "好"));
  clock += 5;
  coalescer.send(1, deltaEvent("item/agentMessage/delta", "，世界"));
  expect(sent).toHaveLength(1);

  // Non-delta completion flushes buffered delta synchronously first!
  const completed = {
    type: "ipc-main-event",
    channel: "codex_desktop:message-for-view",
    args: [{ type: "mcp-notification", hostId: "local", method: "turn/completed", params: { threadId: "t1", turnId: "u1" } }],
  };
  coalescer.send(1, completed);
  expect(sent).toHaveLength(3);
  expect(sent[1].msg.args[0].params.delta).toBe("好，世界");
  expect(sent[2].msg.args[0].method).toBe("turn/completed");

  // Reasoning + command output deltas coalesce independently by method/index
  clock += 40;
  coalescer.send(1, deltaEvent("item/reasoning/summaryTextDelta", "step1", { summaryIndex: 0 }));
  clock += 2;
  coalescer.send(1, deltaEvent("item/reasoning/summaryTextDelta", "+a", { summaryIndex: 0 }));
  clock += 2;
  coalescer.send(1, deltaEvent("item/reasoning/summaryTextDelta", "+b", { summaryIndex: 0 }));
  // Different summaryIndex flushes previous immediately
  coalescer.send(1, deltaEvent("item/reasoning/summaryTextDelta", "step2", { summaryIndex: 1 }));
  expect(sent.slice(3).map((x) => x.msg.args[0].params.delta)).toEqual(["step1", "+a+b", "step2"]);

  // Timer flush works automatically when idle
  clock += 2;
  coalescer.send(1, deltaEvent("item/commandExecution/outputDelta", "line1\n"));
  clock += 2;
  coalescer.send(1, deltaEvent("item/commandExecution/outputDelta", "line2\n"));
  await new Promise((r) => setTimeout(r, 50));
  expect(sent.at(-1)?.msg.args[0].params.delta).toBe("line2\n");
  coalescer.dispose(1);
});

test("coalescer flushes when maxChars cap is exceeded and drops timers on dispose", () => {
  let clock = 1000;
  const sent: any[] = [];
  const coalescer = new MobileDeltaCoalescer<any>((_, msg) => sent.push(msg), 50, 10, () => clock);

  coalescer.send(7, deltaEvent("item/agentMessage/delta", "a"));
  clock += 2;
  coalescer.send(7, deltaEvent("item/agentMessage/delta", "12345"));
  clock += 2;
  coalescer.send(7, deltaEvent("item/agentMessage/delta", "67890"));
  expect(sent).toHaveLength(2);
  expect(sent[1].args[0].params.delta).toBe("1234567890");

  clock += 2;
  coalescer.send(7, deltaEvent("item/agentMessage/delta", "x"));
  coalescer.dispose(7);
  coalescer.flush(7);
  expect(sent).toHaveLength(2);
});

test("a synchronous stream cannot starve the frame deadline or overtake a tool boundary", () => {
  let time = 0;
  const sent: any[] = [];
  const coalescer = new MobileDeltaCoalescer<any>((_, msg) => sent.push(msg), 33, 16384, () => time);
  const send = (text: string) => coalescer.send(1,deltaEvent("item/agentMessage/delta",text));
  send("一");
  expect(sent).toHaveLength(1);
  time = 1;
  send("二");
  time = 33;
  send("三");
  expect(sent.map(m => m.args[0].params.delta)).toEqual(["一","二三"]);
  send("四");
  const tool = {type:"message-port-message",portId:"tool",data:{id:1,method:"item/tool/call"}};
  coalescer.send(1,tool);
  expect(sent[2].args[0].params.delta).toBe("四");
  expect(sent[3]).toBe(tool);
  send("五");
  expect(sent).toHaveLength(5);
  coalescer.dispose(1);
});

test("independent IDs, both reasoning indices and metadata-bearing frames stay distinct", () => {
  const sent: any[] = [];
  const c = new MobileDeltaCoalescer<any>((_, m) => sent.push(m), 33, 16384, () => 0);
  const send = (text: string, fields: Record<string,unknown>) =>
    c.send(1,deltaEvent("item/reasoning/textDelta",text,fields));
  send("a",{threadId:"A|B",turnId:"C"});
  send("b",{threadId:"A|B",turnId:"C"});
  send("c",{threadId:"A",turnId:"B|C"});
  send("d",{summaryIndex:0, contentIndex:1});
  send("e",{summaryIndex:0, contentIndex:1});
  send("f",{summaryIndex:0, contentIndex:2});
  send("g",{summaryIndex:0, contentIndex:2, extra:true});
  const completed = {type:"ipc-main-event",channel:"other",args:[{method:"turn/completed"}]};
  c.send(1,completed);
  expect(sent.pop()).toBe(completed);
  expect(sent.map(m => m.args[0].params.delta)).toEqual(["a","b","c","d","e","f","g"]);
  expect(sent.at(-1).args[0].params.extra).toBe(true);
  c.dispose(1);
});

test("mobile-transport honors preferred SOL_WEB_PORT and falls back cleanly on EADDRINUSE", async () => {
  const dir = mkdtempSync(join(tmpdir(), "sol-pref-port-"));
  const saved = {
    workspace: process.env.CODEX_WEB_WORKSPACE,
    session: process.env.SOL_WEB_SESSION,
    port: process.env.SOL_WEB_PORT,
  };
  let server1: any = null;
  let server2: any = null;
  const blocker = createServer();
  try {
    const js = gzipSync(Buffer.from("console.log('hi');".repeat(80)));
    writeFileSync(join(dir, "web.pack"), js);
    writeFileSync(join(dir, "web.index.json"), JSON.stringify({ "/app.js": [0, js.length, 1] }));
    mkdirSync(join(dir, "scratch/asar/webview"), { recursive: true });
    writeFileSync(join(dir, "scratch/asar/webview/index.html"), "<!doctype html><div id=root></div>");
    const script = join(dir, "src/server/mobile-transport.ts");
    mkdirSync(join(dir, "src/server"), { recursive: true });
    copyFileSync(join(import.meta.dir, "../codex-web/src/server/mobile-transport.ts"), script);
    const mod = await import(pathToFileURL(script).href);

    // Reserve a free port, release it, then bind mobile-transport to it.
    await new Promise<void>((resolve) => blocker.listen(0, "127.0.0.1", () => resolve()));
    const busyPort = (blocker.address() as any).port;

    process.env.CODEX_WEB_WORKSPACE = join(dir, "workspace");
    process.env.SOL_WEB_SESSION = "b".repeat(64);
    process.env.SOL_WEB_PORT = String(busyPort);
    // Busy port must fall back to an ephemeral port without failing!
    server1 = await mod.openMobileTransport().listen();
    expect(server1.port).toBeGreaterThan(0);
    expect(server1.port).not.toBe(busyPort);

    // Close blocker and verify preferred port binds deterministically!
    await new Promise<void>((resolve) => blocker.close(() => resolve()));
    process.env.SOL_WEB_SESSION = "c".repeat(64);
    process.env.SOL_WEB_PORT = String(busyPort);
    server2 = await mod.openMobileTransport().listen();
    expect(server2.port).toBe(busyPort);
  } finally {
    await server1?.stop(true);
    await server2?.stop(true);
    try { blocker.close(); } catch {}
    if (saved.workspace === undefined) delete process.env.CODEX_WEB_WORKSPACE; else process.env.CODEX_WEB_WORKSPACE = saved.workspace;
    if (saved.session === undefined) delete process.env.SOL_WEB_SESSION; else process.env.SOL_WEB_SESSION = saved.session;
    if (saved.port === undefined) delete process.env.SOL_WEB_PORT; else process.env.SOL_WEB_PORT = saved.port;
    rmSync(dir, { recursive: true, force: true });
  }
});
