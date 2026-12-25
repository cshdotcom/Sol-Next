// Copyright (c) 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { ChatMessage, ProviderProfile, ToolCallRecord, WireProtocol } from './protocolGateway';
import { StreamTransport, UnifiedModelClient } from './unifiedModelClient';
import { HARMONY_WORKSPACE_TOOLS, WorkspaceFsAdapter, executeWorkspaceTool } from './workspaceTools';

type Frame = Record<string, unknown>;
function frame(value: unknown): Frame {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Frame : {};
}
function value(raw: unknown): string { return typeof raw === 'string' ? raw : ''; }
function frames(raw: unknown): Frame[] { return Array.isArray(raw) ? raw.map(frame) : []; }

export interface AgentResult {
  messages: ChatMessage[];
  wire: WireProtocol;
  firstTokenMs: number;
  totalMs: number;
}

// Collect deltas until the protocol confirms completion. No tool may run from
// a partial frame, a failed request, or an attempt that will be retried.
class Turn {
  text = '';
  reasoning = '';
  private done = false;
  private failure = '';
  private calls = new Map<string, ToolCallRecord>();
  private pending = new Set<string>();
  private signatures = new Map<string, string>();
  private thinking: Frame[] = [];
  private thought = '';
  private signature = '';

  constructor(private readonly wire: WireProtocol) {}

  line(line: string): void {
    if (!line.startsWith('data:') || this.failure) return;
    const raw = line.slice(5).trim();
    if (!raw) return;
    if (raw === '[DONE]') {
      if (this.wire === 'openai') this.done = true;
      return;
    }
    try {
      const obj = frame(JSON.parse(raw));
      const type = value(obj.type);
      if (obj.error || ['error', 'response.failed', 'response.cancelled', 'response.incomplete'].includes(type)) {
        this.failure = '模型服务未能完成回复，请重试。';
        return;
      }
      if (this.done) return;
      switch (this.wire) {
        case 'gemini': this.gemini(obj); break;
        case 'anthropic': this.anthropic(obj, type); break;
        case 'openai_responses': this.responses(obj, type); break;
        default: this.chat(obj);
      }
    } catch {
      this.failure = '无法解析完整的模型回复。';
    }
  }

  private chat(obj: Frame): void {
    const choice = frames(obj.choices)[0];
    if (!choice) return;
    const delta = frame(choice.delta);
    this.text += value(delta.content);
    this.reasoning += value(delta.reasoning_content) || value(delta.reasoning);
    for (const item of frames(delta.tool_calls)) {
      const key = String(item.index ?? 0);
      const fn = frame(item.function);
      const call = this.calls.get(key) ?? { id: '', name: '', argumentsJson: '' };
      call.id = value(item.id) || call.id;
      call.name += value(fn.name);
      call.argumentsJson += value(fn.arguments);
      this.calls.set(key, call);
    }
    const reason = value(choice.finish_reason);
    if (reason) {
      if (!['stop', 'tool_calls'].includes(reason)) this.failure = '回复提前结束。';
      this.done = true;
    }
  }

  private responses(obj: Frame, type: string): void {
    if (type === 'response.output_text.delta' || type === 'response.refusal.delta') this.text += value(obj.delta);
    if (type === 'response.reasoning_summary_text.delta' || type === 'response.reasoning_text.delta') {
      this.reasoning += value(obj.delta);
    }
    if (type === 'response.output_item.added' || type === 'response.output_item.done') {
      const item = frame(obj.item);
      if (item.type !== 'function_call') return;
      const key = value(item.id) || value(item.call_id);
      const prev = this.calls.get(key);
      this.calls.set(key, {
        id: value(item.call_id) || prev?.id || key,
        name: value(item.name) || prev?.name || '',
        argumentsJson: value(item.arguments) || prev?.argumentsJson || '',
      });
      if (type === 'response.output_item.added') this.pending.add(key);
      else {
        this.pending.delete(key);
        if (item.status && item.status !== 'completed') this.failure = '工具调用未完成。';
      }
    }
    if (type === 'response.function_call_arguments.delta') {
      const call = this.calls.get(value(obj.item_id));
      if (call) call.argumentsJson += value(obj.delta);
      else this.failure = '缺少工具调用的起始信息。';
    }
    if (type === 'response.completed') {
      const status = value(frame(obj.response).status);
      this.done = !status || status === 'completed';
    }
  }

  private anthropic(obj: Frame, type: string): void {
    const key = String(obj.index ?? 0);
    const delta = frame(obj.delta);
    if (type === 'content_block_start') {
      const block = frame(obj.content_block);
      if (block.type === 'tool_use') {
        const args = frame(block.input);
        this.calls.set(key, { id: value(block.id), name: value(block.name),
          argumentsJson: Object.keys(args).length ? JSON.stringify(args) : '' });
        this.pending.add(key);
      } else if (block.type === 'thinking') {
        this.thought = value(block.thinking);
        this.reasoning += this.thought;
        this.signature = value(block.signature);
      } else if (block.type === 'text') this.text += value(block.text);
    } else if (type === 'content_block_delta') {
      switch (delta.type) {
        case 'text_delta': this.text += value(delta.text); break;
        case 'thinking_delta':
          this.thought += value(delta.thinking);
          this.reasoning += value(delta.thinking);
          break;
        case 'signature_delta': this.signature += value(delta.signature); break;
        case 'input_json_delta': {
          const call = this.calls.get(key);
          if (call) call.argumentsJson += value(delta.partial_json);
          else this.failure = '缺少工具调用的起始信息。';
          break;
        }
      }
    } else if (type === 'content_block_stop') {
      this.pending.delete(key);
      if (this.signature) this.thinking.push({ type: 'thinking', thinking: this.thought, signature: this.signature });
      this.thought = '';
      this.signature = '';
    } else if (type === 'message_delta' && ['max_tokens', 'context_window_exceeded'].includes(value(delta.stop_reason))) {
      this.failure = '回复提前结束。';
    } else if (type === 'message_stop') this.done = true;
  }

  private gemini(obj: Frame): void {
    const first = frames(obj.candidates)[0];
    if (!first) return;
    for (const part of frames(frame(first.content).parts)) {
      const signature = value(part.thoughtSignature) || value(part.thought_signature);
      if (signature) this.signature = signature;
      if (part.thought === true) {
        this.reasoning += value(part.text);
        continue;
      }
      this.text += value(part.text);
      if (part.functionCall) {
        const fn = frame(part.functionCall);
        const key = String(this.calls.size);
        const id = value(fn.id) || 'gemini-' + Date.now() + '-' + key;
        this.calls.set(key, { id, name: value(fn.name), argumentsJson: JSON.stringify(fn.args ?? {}) });
        if (this.signature) this.signatures.set(id, this.signature);
        this.signature = '';
      }
    }
    if (first.finishReason) {
      if (first.finishReason !== 'STOP') this.failure = '回复提前结束。';
      this.done = true;
    }
  }

  finish(profile: ProviderProfile, client: UnifiedModelClient): ToolCallRecord[] {
    if (this.failure) throw new Error(this.failure);
    if (!this.done || this.pending.size) throw new Error('连接提前结束，未执行本轮工具。');
    const calls = Array.from(this.calls.values());
    const ids = calls.map((c) => c.id);
    if (!calls.length && !this.text.trim()) throw new Error('模型返回空响应。');
    if (calls.length > 16 || new Set(ids).size !== ids.length) throw new Error('工具调用数量或标识异常。');
    for (const call of calls) {
      if (!call.name || !call.id) throw new Error('工具调用信息不完整。');
      const args = JSON.parse(call.argumentsJson || '{}');
      if (!args || typeof args !== 'object' || Array.isArray(args)) throw new Error('工具参数格式无效。');
      if (call.name === 'write_file' && (typeof args.content !== 'string' || typeof args.path !== 'string')) {
        throw new Error('写入文件需要路径和完整内容。');
      }
    }
    const store = client.reasoningStore;
    if (this.wire === 'openai') store.rememberChatReasoning(profile.baseUrl, profile.model, ids, this.reasoning);
    if (this.thinking.length) store.rememberAnthropicThinking(profile.baseUrl, profile.model, ids, this.thinking);
    this.signatures.forEach((sig, id) => store.rememberGeminiSignature(profile.baseUrl, profile.model, id, sig));
    return calls;
  }
}

export async function runHarmonyAgent(
  client: UnifiedModelClient, settings: ProviderProfile, messages: ChatMessage[], fs: WorkspaceFsAdapter,
  transport: StreamTransport, update: (text: string, thought: string) => void,
  current: () => boolean = () => true,
): Promise<AgentResult> {
  const profile = { ...settings };
  const start = Date.now();
  let firstTokenMs = 0;
  let wire = client.resolveEffectiveWire(profile);
  const history: ChatMessage[] = [];
  const tools = HARMONY_WORKSPACE_TOOLS.filter((tool) => tool.name !== 'web_fetch' || fs.fetchHttps !== undefined);
  const ids = new Set<string>();
  const cacheKey = 'hm-' + profile.id;
  for (let step = 0; step < 8; step++) {
    const input = [...messages, ...history];
    let turn: Turn;
    let attempts = 0;
    while (true) {
      if (!current()) throw new Error('会话已结束。');
      turn = new Turn(wire);
      update('', '');
      const endpoint = client.buildEndpointAndHeaders(profile, wire);
      let payload: Frame;
      switch (wire) {
        case 'anthropic': payload = client.buildAnthropicPayload(profile, profile.baseUrl, input, tools); break;
        case 'gemini': payload = client.buildGeminiPayload(profile, profile.baseUrl, input, tools); break;
        case 'openai_responses': payload = client.buildOpenAIResponsesPayload(profile, input, tools, cacheKey); break;
        default: payload = client.buildOpenAIChatPayload(profile, profile.baseUrl, input, tools, { promptCacheKey: cacheKey });
      }
      const active = turn;
      const result = await transport(endpoint.url, endpoint.headers, JSON.stringify(payload), (line) => {
        if (!current() || active !== turn) return;
        active.line(line);
        if (!firstTokenMs && (active.text || active.reasoning)) firstTokenMs = Math.max(1, Date.now() - start);
        update(active.text, active.reasoning);
      });
      if (!current()) throw new Error('会话已结束。');
      const fallback = client.handleAutoStatusFallback(profile, wire, result.status);
      if (fallback && ++attempts < 3) { wire = fallback; continue; }
      if (result.status < 200 || result.status >= 300) throw new Error('模型服务返回 HTTP ' + result.status);
      break;
    }
    const calls = turn.finish(profile, client);
    const prefix = String(start) + '-' + step + '-';
    history.push({ id: prefix + 'a', role: 'assistant', content: turn.text, reasoning: turn.reasoning || undefined,
      toolCalls: calls, timestamp: Date.now() });
    if (!calls.length) {
      const totalMs = Math.max(1, Date.now() - start);
      return { messages: history, wire, firstTokenMs: firstTokenMs || totalMs, totalMs };
    }
    if (step === 7) throw new Error('已达到工具调用上限，请检查工作区后继续。');
    // Preserve order when a read depends on a write in the same response.
    for (const call of calls) {
      if (!current()) throw new Error('会话已结束。');
      if (ids.has(call.id)) throw new Error('工具调用已执行，请确认工作区状态。');
      ids.add(call.id);
      let content: string;
      try {
        content = await executeWorkspaceTool(call.name, call.argumentsJson, fs);
      } catch {
        content = '文件操作失败，请检查工作区路径和文件大小。';
      }
      history.push({ id: prefix + call.id, role: 'tool', toolCallId: call.id, toolName: call.name,
        content, timestamp: Date.now() });
    }
  }
  throw new Error('未收到最终回复。');
}
