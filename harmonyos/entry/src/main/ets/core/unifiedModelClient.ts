// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

import {
  ChatMessage,
  ProviderProfile,
  ToolCallRecord,
  ToolDefinition,
  WireProtocol,
  anthropicLegacyMaxTokensCap,
  inferNativeFallback,
  isDeepSeekTarget,
  normalizeBareModelId,
  normalizeBaseUrl,
  resolveWireProtocol,
  sanitizeGeminiSchema,
  supportsAnthropicExtendedThinking,
  supportsChatReasoningEffort,
} from './protocolGateway';

export interface UsageStats {
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
}

export interface StreamTurnResult {
  text: string;
  reasoning: string;
  toolCalls: ToolCallRecord[];
  usage: UsageStats;
  resolvedProtocol: WireProtocol;
  ttftMs: number;
  totalMs: number;
}

export interface RouteCapabilityEntry {
  fallbackWire?: WireProtocol;
  supportsResponses: boolean;
  supportsStreamUsage: boolean;
  supportsReasoningEffort: boolean;
  supportsPromptCacheKey: boolean;
  supportsMaxTokens: boolean;
  supportsAnthropicCacheControl: boolean;
  supportsAnthropicThinking: boolean;
  anthropicMaxTokensCap?: number;
  supportsGeminiThinkingConfig: boolean;
  updatedAt: number;
}

export class ToolReasoningStore {
  private chatReasoning = new Map<string, string>();
  private anthropicThinking = new Map<string, Array<Record<string, unknown>>>();
  private geminiSignatures = new Map<string, string>();

  private key(endpoint: string, model: string, id: string): string {
    return `${endpoint.toLowerCase()}|${model.toLowerCase()}|${id}`;
  }

  rememberChatReasoning(endpoint: string, model: string, ids: string[], reasoning: string): void {
    if (!reasoning) return;
    for (const id of ids) {
      if (id) this.chatReasoning.set(this.key(endpoint, model, id), reasoning);
    }
  }

  getChatReasoning(endpoint: string, model: string, ids: string[]): string | undefined {
    for (const id of ids) {
      const hit = this.chatReasoning.get(this.key(endpoint, model, id));
      if (hit !== undefined) return hit;
    }
    return undefined;
  }

  rememberAnthropicThinking(
    endpoint: string,
    model: string,
    ids: string[],
    blocks: Array<Record<string, unknown>>,
  ): void {
    if (blocks.length === 0) return;
    for (const id of ids) {
      if (id) this.anthropicThinking.set(this.key(endpoint, model, id), blocks);
    }
  }

  getAnthropicThinking(endpoint: string, model: string, ids: string[]): Array<Record<string, unknown>> | undefined {
    for (const id of ids) {
      const hit = this.anthropicThinking.get(this.key(endpoint, model, id));
      if (hit) return hit;
    }
    return undefined;
  }

  rememberGeminiSignature(endpoint: string, model: string, id: string, sig: string): void {
    if (id && sig) this.geminiSignatures.set(this.key(endpoint, model, id), sig);
  }

  getGeminiSignature(endpoint: string, model: string, id: string): string | undefined {
    return id ? this.geminiSignatures.get(this.key(endpoint, model, id)) : undefined;
  }

  clear(): void {
    this.chatReasoning.clear();
    this.anthropicThinking.clear();
    this.geminiSignatures.clear();
  }
}

export class RouteCapabilityCache {
  private map = new Map<string, RouteCapabilityEntry>();
  private readonly ttlMs: number;
  private readonly now: () => number;

  constructor(ttlMs = 300_000, now: () => number = () => Date.now()) {
    this.ttlMs = ttlMs;
    this.now = now;
  }

  private key(profile: ProviderProfile): string {
    return `${profile.baseUrl.toLowerCase()}|${profile.model.toLowerCase()}|${profile.protocol}|${profile.apiKey.length}`;
  }

  get(profile: ProviderProfile): RouteCapabilityEntry {
    const existing = this.map.get(this.key(profile));
    const ts = this.now();
    if (existing && ts - existing.updatedAt < this.ttlMs) return existing;
    return {
      supportsResponses: true,
      supportsStreamUsage: true,
      supportsReasoningEffort: true,
      supportsPromptCacheKey: true,
      supportsMaxTokens: true,
      supportsAnthropicCacheControl: true,
      supportsAnthropicThinking: true,
      supportsGeminiThinkingConfig: true,
      updatedAt: ts,
    };
  }

  update(profile: ProviderProfile, mutator: (entry: RouteCapabilityEntry) => void): void {
    const cur = { ...this.get(profile) };
    mutator(cur);
    cur.updatedAt = this.now();
    this.map.set(this.key(profile), cur);
  }

  clear(): void {
    this.map.clear();
  }
}

export type StreamTransport = (
  url: string,
  headers: Record<string, string>,
  body: string,
  onLine: (line: string) => void,
) => Promise<{ status: number; bodyText?: string }>;

/**
 * Ultra-low-latency full-strength 4-protocol streaming model client for HarmonyOS NEXT:
 * OpenAI Responses, OpenAI Chat Completions, Anthropic Messages (Extended Thinking + 3-breakpoint
 * Prompt Caching + signed thinking replay), Google Gemini Native (`thinkingConfig` + `thoughtSignature`),
 * and zero-wasted-RTT Auto-Detect.
 */
export class UnifiedModelClient {
  readonly capabilities: RouteCapabilityCache;
  readonly reasoningStore: ToolReasoningStore;

  constructor(
    capabilities = new RouteCapabilityCache(),
    reasoningStore = new ToolReasoningStore(),
  ) {
    this.capabilities = capabilities;
    this.reasoningStore = reasoningStore;
  }

  buildOpenAIResponsesPayload(
    profile: ProviderProfile,
    messages: ChatMessage[],
    tools: ToolDefinition[],
    promptCacheKey?: string,
  ): Record<string, unknown> {
    const instructions = messages
      .filter((m) => m.role === 'system')
      .map((m) => m.content.trim())
      .filter(Boolean)
      .join('\n\n');

    const input: Array<Record<string, unknown>> = [];
    for (const m of messages) {
      if (m.role === 'system') continue;
      if (m.role === 'tool') {
        input.push({
          type: 'function_call_output',
          call_id: m.toolCallId ?? 'call_0',
          output: m.content,
        });
      } else if (m.role === 'assistant') {
        if (m.content) input.push({ role: 'assistant', content: m.content });
        for (const tc of m.toolCalls ?? []) {
          input.push({
            type: 'function_call',
            call_id: tc.id,
            name: tc.name,
            arguments: tc.argumentsJson || '{}',
          });
        }
      } else if (m.images && m.images.length > 0) {
        const parts: Array<Record<string, unknown>> = [];
        if (m.content) parts.push({ type: 'input_text', text: m.content });
        for (const img of m.images) {
          parts.push({ type: 'input_image', image_url: `data:${img.mimeType};base64,${img.base64Data}` });
        }
        input.push({ role: 'user', content: parts });
      } else {
        input.push({ role: 'user', content: m.content });
      }
    }

    const body: Record<string, unknown> = {
      model: profile.model,
      stream: true,
      input,
    };
    if (instructions) body.instructions = instructions;
    if (promptCacheKey) body.prompt_cache_key = promptCacheKey;
    if (profile.effort !== 'none' && supportsChatReasoningEffort(profile.model)) {
      body.reasoning = { effort: profile.effort === 'max' ? 'xhigh' : profile.effort };
    }
    if (tools.length > 0) {
      body.tools = tools.map((t) => ({
        type: 'function',
        name: t.name,
        description: t.description,
        parameters: t.parameters,
      }));
      body.parallel_tool_calls = true;
    }
    return body;
  }

  buildOpenAIChatPayload(
    profile: ProviderProfile,
    base: string,
    messages: ChatMessage[],
    tools: ToolDefinition[],
    opts: {
      promptCacheKey?: string;
      includeEffort?: boolean;
      includeStreamUsage?: boolean;
      includePromptCacheKey?: boolean;
      includeMaxTokens?: boolean;
    } = {},
  ): Record<string, unknown> {
    const isDeepSeek = isDeepSeekTarget(profile.model, base);
    let lastUserIdx = -1;
    for (let i = messages.length - 1; i >= 0; i--) {
      if (messages[i].role === 'user') {
        lastUserIdx = i;
        break;
      }
    }

    const wireMessages = messages.map((m, idx) => {
      if (m.role === 'tool') {
        const obj: Record<string, unknown> = {
          role: 'tool',
          tool_call_id: m.toolCallId ?? 'call_0',
          content: m.content,
        };
        if (m.toolName) obj.name = m.toolName;
        return obj;
      }
      if (m.role === 'assistant') {
        const obj: Record<string, unknown> = { role: 'assistant', content: m.content };
        if (m.toolCalls && m.toolCalls.length > 0) {
          obj.tool_calls = m.toolCalls.map((tc) => ({
            id: tc.id,
            type: 'function',
            function: { name: tc.name, arguments: tc.argumentsJson || '{}' },
          }));
          if (idx > lastUserIdx) {
            const cached = this.reasoningStore.getChatReasoning(base, profile.model, m.toolCalls.map((t) => t.id));
            if (cached !== undefined) obj.reasoning_content = cached;
            else if (m.reasoning && isDeepSeek) obj.reasoning_content = m.reasoning;
            else if (isDeepSeek) obj.reasoning_content = '';
          }
        }
        return obj;
      }
      if (m.role === 'user' && m.images && m.images.length > 0) {
        const parts: Array<Record<string, unknown>> = [];
        if (m.content) parts.push({ type: 'text', text: m.content });
        for (const img of m.images) {
          parts.push({ type: 'image_url', image_url: { url: `data:${img.mimeType};base64,${img.base64Data}` } });
        }
        return { role: 'user', content: parts };
      }
      return { role: m.role, content: m.content };
    });

    const body: Record<string, unknown> = {
      model: profile.model,
      stream: true,
      messages: wireMessages,
    };
    if (opts.includeStreamUsage !== false) {
      body.stream_options = { include_usage: true };
    }
    if (opts.includePromptCacheKey !== false && opts.promptCacheKey) {
      body.prompt_cache_key = opts.promptCacheKey;
    }
    if (opts.includeEffort !== false && profile.effort !== 'none' && supportsChatReasoningEffort(profile.model)) {
      body.reasoning_effort = profile.effort === 'max' ? 'high' : profile.effort;
    }
    if (opts.includeMaxTokens !== false && isDeepSeek) {
      body.max_tokens = 65536;
    }
    if (tools.length > 0) {
      body.tools = tools.map((t) => ({
        type: 'function',
        function: { name: t.name, description: t.description, parameters: t.parameters },
      }));
      body.tool_choice = 'auto';
      body.parallel_tool_calls = true;
    }
    return body;
  }

  buildAnthropicPayload(
    profile: ProviderProfile,
    base: string,
    messages: ChatMessage[],
    tools: ToolDefinition[],
    opts: { usePromptCache?: boolean; allowThinking?: boolean; maxTokensCapOverride?: number; stream?: boolean } = {},
  ): Record<string, unknown> {
    const usePromptCache = opts.usePromptCache !== false;
    const allowThinking = opts.allowThinking !== false;
    const stream = opts.stream !== false;
    const systemParts: string[] = [];
    const turns: Array<{ role: 'user' | 'assistant'; blocks: Array<Record<string, unknown>> }> = [];
    let allPriorToolTurnsSigned = true;

    const appendBlock = (role: 'user' | 'assistant', block: Record<string, unknown>) => {
      const last = turns[turns.length - 1];
      if (last && last.role === role) last.blocks.push(block);
      else turns.push({ role, blocks: [block] });
    };

    for (const m of messages) {
      if (m.role === 'system') {
        if (m.content.trim()) systemParts.push(m.content.trim());
      } else if (m.role === 'tool') {
        const resultBlock: Record<string, unknown> = {
          type: 'tool_result',
          tool_use_id: m.toolCallId ?? 'tool_0',
          content: m.content,
        };
        if (m.images && m.images.length > 0) {
          const contentBlocks: Array<Record<string, unknown>> = [];
          if (m.content) contentBlocks.push({ type: 'text', text: m.content });
          for (const img of m.images) {
            contentBlocks.push({
              type: 'image',
              source: { type: 'base64', media_type: img.mimeType, data: img.base64Data },
            });
          }
          resultBlock.content = contentBlocks;
        }
        appendBlock('user', resultBlock);
      } else if (m.role === 'assistant') {
        const tcs = m.toolCalls ?? [];
        if (tcs.length > 0) {
          const signed = this.reasoningStore.getAnthropicThinking(base, profile.model, tcs.map((t) => t.id));
          if (signed) signed.forEach((b) => appendBlock('assistant', b));
          else allPriorToolTurnsSigned = false;
        }
        if (m.content) appendBlock('assistant', { type: 'text', text: m.content });
        for (const tc of tcs) {
          let inputObj: Record<string, unknown> = {};
          try {
            inputObj = JSON.parse(tc.argumentsJson || '{}') as Record<string, unknown>;
          } catch {
            inputObj = {};
          }
          appendBlock('assistant', { type: 'tool_use', id: tc.id, name: tc.name, input: inputObj });
        }
      } else {
        for (const img of m.images ?? []) {
          appendBlock('user', {
            type: 'image',
            source: { type: 'base64', media_type: img.mimeType, data: img.base64Data },
          });
        }
        if (m.content || !(m.images && m.images.length > 0)) {
          appendBlock('user', { type: 'text', text: m.content || '继续' });
        }
      }
    }

    for (const t of turns) {
      if (t.role === 'user' && t.blocks.length > 1) {
        const results = t.blocks.filter((b) => b.type === 'tool_result');
        if (results.length > 0 && results.length < t.blocks.length) {
          t.blocks = [...results, ...t.blocks.filter((b) => b.type !== 'tool_result')];
        }
      }
    }
    if (turns.length === 0 || turns[0].role !== 'user') {
      turns.unshift({ role: 'user', blocks: [{ type: 'text', text: '继续' }] });
    }

    const legacyCap = anthropicLegacyMaxTokensCap(profile.model);
    const modelSupportsThinking = supportsAnthropicExtendedThinking(profile.model);
    let budget: number | null = null;
    if (allowThinking && modelSupportsThinking && allPriorToolTurnsSigned && profile.effort !== 'none') {
      budget =
        profile.effort === 'low' ? 2048 :
        profile.effort === 'medium' ? 8192 :
        profile.effort === 'high' ? 16384 :
        32768;
    }
    let maxTokens = legacyCap ?? (modelSupportsThinking ? (stream ? 64000 : 16384) : 16384);
    if (budget !== null) maxTokens = Math.max(maxTokens, budget + 4096);
    const caps = [legacyCap, opts.maxTokensCapOverride].filter((n): n is number => typeof n === 'number' && n > 0);
    if (caps.length > 0) {
      const cap = Math.min(...caps);
      if (maxTokens > cap) {
        maxTokens = cap;
        if (budget !== null) {
          const maxB = cap - 1024;
          budget = maxB >= 1024 ? Math.min(budget, maxB) : null;
        }
      }
    }

    const ephemeral = { type: 'ephemeral' };
    let lastUserIdx = -1;
    if (usePromptCache && turns.length >= 3) {
      for (let i = turns.length - 1; i >= 0; i--) {
        if (turns[i].role === 'user') {
          lastUserIdx = i;
          break;
        }
      }
    }

    const wireMessages = turns.map((turn, idx) => {
      const blocks = turn.blocks.map((b, bIdx) =>
        idx === lastUserIdx && bIdx === turn.blocks.length - 1 ? { ...b, cache_control: ephemeral } : b,
      );
      return { role: turn.role, content: blocks };
    });

    const body: Record<string, unknown> = {
      model: profile.model,
      max_tokens: maxTokens,
      stream,
      messages: wireMessages,
    };
    if (budget !== null && budget >= 1024) {
      body.thinking = { type: 'enabled', budget_tokens: budget };
    }
    const joinedSystem = systemParts.join('\n\n');
    if (joinedSystem) {
      body.system = usePromptCache
        ? [{ type: 'text', text: joinedSystem, cache_control: ephemeral }]
        : joinedSystem;
    }
    if (tools.length > 0) {
      body.tools = tools.map((t, idx) => {
        const entry: Record<string, unknown> = {
          name: t.name,
          description: t.description,
          input_schema: t.parameters,
        };
        if (usePromptCache && idx === tools.length - 1) entry.cache_control = ephemeral;
        return entry;
      });
    }
    return body;
  }

  buildGeminiPayload(
    profile: ProviderProfile,
    base: string,
    messages: ChatMessage[],
    tools: ToolDefinition[],
    includeThinkingConfig = true,
  ): Record<string, unknown> {
    const systemParts: string[] = [];
    const turns: Array<{ role: 'user' | 'model'; parts: Array<Record<string, unknown>> }> = [];
    const callNames = new Map<string, string>();

    const appendPart = (role: 'user' | 'model', part: Record<string, unknown>) => {
      const last = turns[turns.length - 1];
      if (last && last.role === role) last.parts.push(part);
      else turns.push({ role, parts: [part] });
    };

    for (const m of messages) {
      if (m.role === 'system') {
        if (m.content.trim()) systemParts.push(m.content.trim());
      } else if (m.role === 'assistant') {
        if (m.content) appendPart('model', { text: m.content });
        for (const tc of m.toolCalls ?? []) {
          callNames.set(tc.id, tc.name);
          let argsObj: Record<string, unknown> = {};
          try {
            argsObj = JSON.parse(tc.argumentsJson || '{}') as Record<string, unknown>;
          } catch {
            argsObj = {};
          }
          const fc: Record<string, unknown> = { name: tc.name, args: argsObj };
          if (tc.id) fc.id = tc.id;
          const part: Record<string, unknown> = { functionCall: fc };
          const sig = this.reasoningStore.getGeminiSignature(base, profile.model, tc.id);
          if (sig) part.thoughtSignature = sig;
          appendPart('model', part);
        }
      } else if (m.role === 'tool') {
        const callId = m.toolCallId ?? '';
        const fnName = m.toolName ?? callNames.get(callId) ?? 'tool';
        let respObj: Record<string, unknown>;
        try {
          const parsed = JSON.parse(m.content);
          respObj = parsed && typeof parsed === 'object' && !Array.isArray(parsed)
            ? (parsed as Record<string, unknown>)
            : { result: m.content || 'ok' };
        } catch {
          respObj = { result: m.content || 'ok' };
        }
        const fr: Record<string, unknown> = { name: fnName, response: respObj };
        if (callId) fr.id = callId;
        appendPart('user', { functionResponse: fr });
        for (const img of m.images ?? []) {
          appendPart('user', { inlineData: { mimeType: img.mimeType, data: img.base64Data } });
        }
      } else {
        if (m.content) appendPart('user', { text: m.content });
        for (const img of m.images ?? []) {
          appendPart('user', { inlineData: { mimeType: img.mimeType, data: img.base64Data } });
        }
      }
    }

    if (turns.length === 0 || turns[0].role !== 'user') {
      turns.unshift({ role: 'user', parts: [{ text: '继续' }] });
    }

    const bare = normalizeBareModelId(profile.model);
    const isGemini25 = bare.startsWith('gemini-2.5');
    const isGemini25Pro = bare.startsWith('gemini-2.5-pro');
    const isGemini3 = bare.startsWith('gemini-3');
    const isGemini3Pro = isGemini3 && bare.includes('pro');

    const generationConfig: Record<string, unknown> = {
      maxOutputTokens: isGemini25 || isGemini3 ? 65536 : 8192,
    };
    if (includeThinkingConfig && isGemini25) {
      const budget =
        profile.effort === 'none' ? (isGemini25Pro ? 1024 : 0) :
        profile.effort === 'low' ? 2048 :
        profile.effort === 'medium' ? 8192 :
        profile.effort === 'high' ? 16384 :
        24576;
      generationConfig.thinkingConfig = budget > 0
        ? { thinkingBudget: budget, includeThoughts: true }
        : { thinkingBudget: 0 };
    } else if (includeThinkingConfig && isGemini3) {
      const level =
        profile.effort === 'none' ? (isGemini3Pro ? 'low' : 'minimal') :
        profile.effort === 'low' ? 'low' :
        profile.effort === 'medium' ? 'medium' :
        'high';
      generationConfig.thinkingConfig = level !== 'minimal'
        ? { thinkingLevel: level, includeThoughts: true }
        : { thinkingLevel: 'minimal' };
    }

    const body: Record<string, unknown> = {
      contents: turns,
      generationConfig,
    };
    const joinedSystem = systemParts.join('\n\n');
    if (joinedSystem) {
      body.systemInstruction = { parts: [{ text: joinedSystem }] };
    }
    if (tools.length > 0) {
      body.tools = [{
        functionDeclarations: tools.map((t) => ({
          name: t.name,
          description: t.description,
          parameters: sanitizeGeminiSchema(t.parameters),
        })),
      }];
    }
    return body;
  }

  /** Resolves effective wire protocol including cached auto-fallback state. */
  resolveEffectiveWire(profile: ProviderProfile): WireProtocol {
    const cap = this.capabilities.get(profile);
    if (cap.fallbackWire) return cap.fallbackWire;
    const initial = resolveWireProtocol(profile.baseUrl, profile.protocol, profile.model);
    if (initial === 'openai_responses' && !cap.supportsResponses) return 'openai';
    return initial;
  }

  /** Auto-probing fallback decision on HTTP 404/405/501 in auto/sub2api/newapi mode. */
  handleAutoStatusFallback(profile: ProviderProfile, currentWire: WireProtocol, statusCode: number): WireProtocol | null {
    const isAuto = profile.protocol === 'auto' || profile.protocol === 'newapi' || profile.protocol === 'sub2api';
    if (!isAuto || ![404, 405, 501].includes(statusCode)) return null;
    if (currentWire === 'openai_responses') {
      this.capabilities.update(profile, (e) => { e.supportsResponses = false; });
      return 'openai';
    }
    if (currentWire === 'openai') {
      const native = inferNativeFallback(profile.model);
      if (native) {
        this.capabilities.update(profile, (e) => {
          e.supportsResponses = false;
          e.fallbackWire = native;
        });
        return native;
      }
    }
    return null;
  }

  buildEndpointAndHeaders(
    profile: ProviderProfile,
    wire: WireProtocol,
  ): { url: string; headers: Record<string, string> } {
    const base = normalizeBaseUrl(profile.baseUrl);
    const key = profile.apiKey.trim();
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream, application/json',
    };
    if (wire === 'anthropic') {
      const url = base.endsWith('/v1') ? `${base}/messages` : `${base}/v1/messages`;
      headers['anthropic-version'] = '2023-06-01';
      if (key) {
        headers['x-api-key'] = key;
        const isOfficial = base.toLowerCase().includes('api.anthropic.com') || key.toLowerCase().startsWith('sk-ant-api');
        if (!isOfficial) headers.Authorization = `Bearer ${key}`;
      }
      return { url, headers };
    }
    if (wire === 'gemini') {
      const cleanModel = profile.model.replace(/^models\//, '');
      const url = `${base}/models/${cleanModel}:streamGenerateContent?alt=sse`;
      if (key) headers['x-goog-api-key'] = key;
      return { url, headers };
    }
    const suffix = wire === 'openai_responses' ? '/responses' : '/chat/completions';
    if (key) headers.Authorization = `Bearer ${key}`;
    return { url: `${base}${suffix}`, headers };
  }
}
