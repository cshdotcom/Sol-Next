// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Frame-aligned delta coalescer for mobile WebView IPC.
// Delivers the first delta immediately (0ms TTFT), merges burst text/reasoning/output
// deltas within a 33ms window (up to 16 KB), and synchronously flushes before any
// non-matching or lifecycle message so FIFO ordering and completion latency stay exact.

export const COALESCED_DELTA_METHODS = new Set([
  "item/agentMessage/delta",
  "item/plan/delta",
  "item/reasoning/summaryTextDelta",
  "item/reasoning/textDelta",
  "item/commandExecution/outputDelta",
  "item/fileChange/outputDelta",
]);

type CoalesceablePayload = {
  type: "mcp-notification";
  hostId?: unknown;
  method: string;
  params: Record<string, unknown> & {
    delta: string;
    threadId?: unknown;
    turnId?: unknown;
    itemId?: unknown;
    summaryIndex?: unknown;
    contentIndex?: unknown;
  };
};

type IpcMainEventMessage = {
  type: "ipc-main-event";
  channel: string;
  args: unknown[];
};

type BufferedEntry = {
  payload: CoalesceablePayload;
  chars: number;
  timer: ReturnType<typeof setTimeout> | null;
};

type Stream = {
  hostId: unknown;
  method: string;
  threadId: unknown;
  turnId: unknown;
  itemId: unknown;
  summaryIndex: unknown;
  contentIndex: unknown;
};

type WindowState = {
  stream: Stream | null;
  lastSentAt: number;
  buffered: BufferedEntry | null;
};

const channel = "codex_desktop:message-for-view";

function extractDelta(message: unknown): CoalesceablePayload | null {
  if (!message || typeof message !== "object") return null;
  const msg = message as Partial<IpcMainEventMessage>;
  if (
    msg.type !== "ipc-main-event" ||
    msg.channel !== channel ||
    !Array.isArray(msg.args) ||
    msg.args.length !== 1
  ) {
    return null;
  }
  const payload = msg.args[0] as Partial<CoalesceablePayload> | null | undefined;
  if (
    !payload ||
    typeof payload !== "object" ||
    payload.type !== "mcp-notification" ||
    typeof payload.method !== "string" ||
    !COALESCED_DELTA_METHODS.has(payload.method)
  ) {
    return null;
  }
  const params = payload.params;
  if (
    !params ||
    typeof params !== "object" ||
    typeof params.delta !== "string" ||
    params.delta.length === 0 ||
    typeof params.threadId !== "string" ||
    typeof params.turnId !== "string" ||
    typeof params.itemId !== "string"
  ) {
    return null;
  }
  // Frames carrying per-message metadata must retain it and their boundaries.
  if (Object.keys(payload).length !== (Object.hasOwn(payload, "hostId") ? 4 : 3) ||
      Object.keys(params).length !== 4 + Number(Object.hasOwn(params, "summaryIndex")) +
        Number(Object.hasOwn(params, "contentIndex"))) return null;
  return payload as CoalesceablePayload;
}

export class MobileDeltaCoalescer<TMessage> {
  private readonly states = new Map<number, WindowState>();

  constructor(
    private readonly emit: (webContentsId: number, message: TMessage) => void,
    private readonly windowMs = 33,
    private readonly maxChars = 16_384,
    private readonly now: () => number = () => Date.now(),
  ) {}

  send(webContentsId: number, message: TMessage): void {
    const delta = extractDelta(message);
    let state = this.states.get(webContentsId);

    if (!delta) {
      if (state?.buffered) this.flush(webContentsId);
      if (state) state.stream = null;
      this.emit(webContentsId, message);
      return;
    }

    if (!state) {
      state = { stream: null, lastSentAt: 0, buffered: null };
      this.states.set(webContentsId, state);
    }

    const currentTime = this.now();
    const buffered = state.buffered;
    // Compare fields directly. Avoid allocating and flattening a concatenated
    // key per token, and keep IDs containing delimiters unambiguous.
    const { hostId, method, params } = delta;
    const { threadId, turnId, itemId, contentIndex, summaryIndex } = params;
    const stream = state.stream;
    const same = stream && stream.method === method && stream.hostId === hostId &&
      stream.threadId === threadId && stream.turnId === turnId && stream.itemId === itemId &&
      stream.contentIndex === contentIndex && stream.summaryIndex === summaryIndex;

    if (buffered) {
      if (same) {
        buffered.payload.params.delta += params.delta;
        buffered.chars += params.delta.length;
        // A busy stdio drain can temporarily starve timers.
        if (buffered.chars >= this.maxChars || currentTime - state.lastSentAt >= this.windowMs) {
          this.flush(webContentsId);
        }
        return;
      }
      this.flush(webContentsId);
    }

    // Deliver the first delta (or after an idle gap >= windowMs) immediately for 0ms TTFT.
    if (
      !same ||
      currentTime - state.lastSentAt >= this.windowMs ||
      params.delta.length >= this.maxChars
    ) {
      if (!same) state.stream = { hostId, method, threadId, turnId, itemId, summaryIndex, contentIndex };
      state.lastSentAt = currentTime;
      this.emit(webContentsId, message);
      return;
    }

    const delay = Math.max(1, this.windowMs - (currentTime - state.lastSentAt));
    const clonedPayload: CoalesceablePayload = {
      ...delta,
      params: { ...params },
    };
    const entry: BufferedEntry = {
      payload: clonedPayload,
      chars: clonedPayload.params.delta.length,
      timer: setTimeout(() => this.flush(webContentsId), delay),
    };
    entry.timer?.unref?.();
    state.buffered = entry;
  }

  flush(webContentsId: number): void {
    const state = this.states.get(webContentsId);
    const entry = state?.buffered;
    if (!state || !entry) return;
    if (entry.timer) clearTimeout(entry.timer);
    state.buffered = null;
    state.lastSentAt = this.now();
    this.emit(webContentsId, {
      type: "ipc-main-event",
      channel,
      args: [entry.payload],
    } as unknown as TMessage);
  }

  dispose(webContentsId: number): void {
    const state = this.states.get(webContentsId);
    if (!state) return;
    if (state.buffered?.timer) clearTimeout(state.buffered.timer);
    state.buffered = null;
    this.states.delete(webContentsId);
  }
}
