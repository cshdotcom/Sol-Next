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
  key: string;
  channel: string;
  payload: CoalesceablePayload;
  chars: number;
  timer: ReturnType<typeof setTimeout> | null;
};

type WindowState = {
  lastSentKey: string | null;
  lastSentAt: number;
  buffered: BufferedEntry | null;
};

function extractDelta(message: unknown): {
  channel: string;
  key: string;
  payload: CoalesceablePayload;
} | null {
  if (!message || typeof message !== "object") return null;
  const msg = message as Partial<IpcMainEventMessage>;
  if (
    msg.type !== "ipc-main-event" ||
    msg.channel !== "codex_desktop:message-for-view" ||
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
  const host = typeof payload.hostId === "string" ? payload.hostId : "";
  const extra =
    params.summaryIndex !== undefined
      ? `|s:${String(params.summaryIndex)}`
      : params.contentIndex !== undefined
        ? `|c:${String(params.contentIndex)}`
        : "";
  const key = `${host}|${payload.method}|${params.threadId}|${params.turnId}|${params.itemId}${extra}`;
  return {
    channel: msg.channel,
    key,
    payload: payload as CoalesceablePayload,
  };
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
      if (state) state.lastSentKey = null;
      this.emit(webContentsId, message);
      return;
    }

    if (!state) {
      state = { lastSentKey: null, lastSentAt: 0, buffered: null };
      this.states.set(webContentsId, state);
    }

    const currentTime = this.now();
    const buffered = state.buffered;

    if (buffered) {
      if (buffered.key === delta.key) {
        buffered.payload.params.delta += delta.payload.params.delta;
        buffered.chars += delta.payload.params.delta.length;
        if (buffered.chars >= this.maxChars) {
          this.flush(webContentsId);
        }
        return;
      }
      this.flush(webContentsId);
    }

    // Deliver the first delta (or after an idle gap >= windowMs) immediately for 0ms TTFT.
    if (
      state.lastSentKey !== delta.key ||
      currentTime - state.lastSentAt >= this.windowMs ||
      delta.payload.params.delta.length >= this.maxChars
    ) {
      state.lastSentKey = delta.key;
      state.lastSentAt = currentTime;
      this.emit(webContentsId, message);
      return;
    }

    const delay = Math.max(1, this.windowMs - (currentTime - state.lastSentAt));
    const clonedPayload: CoalesceablePayload = {
      ...delta.payload,
      params: { ...delta.payload.params },
    };
    const entry: BufferedEntry = {
      key: delta.key,
      channel: delta.channel,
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
    state.lastSentKey = entry.key;
    state.lastSentAt = this.now();
    this.emit(webContentsId, {
      type: "ipc-main-event",
      channel: entry.channel,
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
