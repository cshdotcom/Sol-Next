// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

export type WireProtocol =
  | 'auto'
  | 'openai_responses'
  | 'openai'
  | 'anthropic'
  | 'gemini'
  | 'newapi'
  | 'sub2api';

export type ReasoningEffort = 'none' | 'low' | 'medium' | 'high' | 'max';

export interface ProviderProfile {
  id: string;
  name: string;
  baseUrl: string;
  apiKey: string;
  model: string;
  protocol: WireProtocol;
  effort: ReasoningEffort;
}

export interface ProviderPreset {
  id: string;
  name: string;
  badge: string;
  defaultBaseUrl: string;
  defaultModel: string;
  quickModels: string[];
  hint: string;
}

export interface ToolCallRecord {
  id: string;
  name: string;
  argumentsJson: string;
}

export interface ImageAttachment {
  mimeType: string;
  base64Data: string;
}

export interface ChatMessage {
  id: string;
  role: 'system' | 'user' | 'assistant' | 'tool';
  content: string;
  reasoning?: string;
  toolCalls?: ToolCallRecord[];
  toolCallId?: string;
  toolName?: string;
  images?: ImageAttachment[];
  timestamp: number;
}

export interface ToolDefinition {
  name: string;
  description: string;
  parameters: Record<string, unknown>;
}

export const DEEPSEEK_FLASH_MODEL = 'deepseek-flash';

const CHAT_ONLY_HOSTS = new Set<string>([
  'api.deepseek.com',
  'api.siliconflow.cn',
  'api.moonshot.cn',
  'api.moonshot.ai',
  'open.bigmodel.cn',
  'api.together.xyz',
  'api.perplexity.ai',
  'api.mistral.ai',
  'api.fireworks.ai',
  'api.cerebras.ai',
  'dashscope.aliyuncs.com',
  'dashscope-intl.aliyuncs.com',
]);

export const PROVIDER_PRESETS: ProviderPreset[] = [
  {
    id: 'deepseek',
    name: 'DeepSeek 官方直连',
    badge: '极速直连',
    defaultBaseUrl: 'https://api.deepseek.com/v1',
    defaultModel: DEEPSEEK_FLASH_MODEL,
    quickModels: [DEEPSEEK_FLASH_MODEL],
    hint: 'DeepSeek 官方直连（自动直连 Chat 协议，满血 64K 输出与深度推理）',
  },
  {
    id: 'openai',
    name: 'OpenAI',
    badge: 'Responses',
    defaultBaseUrl: 'https://api.openai.com/v1',
    defaultModel: 'gpt-5.4',
    quickModels: ['gpt-5.4', 'gpt-5.3-codex', 'o4-mini', 'gpt-4o'],
    hint: '原生 OpenAI Responses API 与 Chat Completions 双协议',
  },
  {
    id: 'anthropic',
    name: 'Anthropic Claude',
    badge: 'Prompt Cache',
    defaultBaseUrl: 'https://api.anthropic.com/v1',
    defaultModel: 'claude-sonnet-4-6',
    quickModels: ['claude-sonnet-4-6', 'claude-opus-4-6', 'claude-haiku-4-5'],
    hint: '原生 Claude /v1/messages（3 断点 Prompt Caching + 扩展思考 + 64K 输出）',
  },
  {
    id: 'gemini',
    name: 'Google Gemini',
    badge: '1M 上下文',
    defaultBaseUrl: 'https://generativelanguage.googleapis.com/v1beta',
    defaultModel: 'gemini-2.5-pro',
    quickModels: ['gemini-2.5-pro', 'gemini-2.5-flash', 'gemini-3-pro-preview'],
    hint: '原生 Gemini SSE（thinkingConfig + thoughtSignature 完整续传）',
  },
  {
    id: 'sub2api',
    name: 'Sub2API',
    badge: '聚合网关',
    defaultBaseUrl: 'https://your-sub2api.example.com/v1',
    defaultModel: 'claude-sonnet-4-6',
    quickModels: ['claude-sonnet-4-6', 'gpt-5.4', 'gemini-2.5-pro', DEEPSEEK_FLASH_MODEL],
    hint: '自动识别 Responses / Chat / Claude / Gemini 协议',
  },
  {
    id: 'newapi',
    name: 'New API',
    badge: '聚合中转',
    defaultBaseUrl: 'https://your-newapi.example.com/v1',
    defaultModel: DEEPSEEK_FLASH_MODEL,
    quickModels: [DEEPSEEK_FLASH_MODEL, 'claude-sonnet-4-6', 'gpt-5.4', 'gemini-2.5-flash'],
    hint: '一键兼容 New API / One API',
  },
  {
    id: 'openrouter',
    name: 'OpenRouter',
    badge: '全球聚合',
    defaultBaseUrl: 'https://openrouter.ai/api/v1',
    defaultModel: 'anthropic/claude-sonnet-4',
    quickModels: ['anthropic/claude-sonnet-4', 'openai/gpt-5.4', 'google/gemini-2.5-pro', DEEPSEEK_FLASH_MODEL],
    hint: '全球旗舰模型统一入口',
  },
  {
    id: 'siliconflow',
    name: '硅基流动',
    badge: '国内高速',
    defaultBaseUrl: 'https://api.siliconflow.cn/v1',
    defaultModel: 'Qwen/Qwen3-235B-A22B',
    quickModels: ['Qwen/Qwen3-235B-A22B', DEEPSEEK_FLASH_MODEL],
    hint: '国内低延迟高速直连节点',
  },
];

export function normalizeProtocol(raw?: string): WireProtocol {
  const clean = (raw ?? '').trim().toLowerCase().replace(/-/g, '_');
  switch (clean) {
    case 'openai':
    case 'openai_chat':
    case 'openai_chat_completions':
    case 'chat':
    case 'chat_completions':
      return 'openai';
    case 'openai_responses':
    case 'responses':
    case 'codex':
      return 'openai_responses';
    case 'anthropic':
    case 'claude':
    case 'messages':
      return 'anthropic';
    case 'gemini':
    case 'google':
    case 'google_gemini':
    case 'gemini_native':
      return 'gemini';
    case 'newapi':
    case 'new_api':
    case 'oneapi':
    case 'one_api':
      return 'newapi';
    case 'sub2api':
    case 'sub2_api':
    case 'sub2':
      return 'sub2api';
    default:
      return 'auto';
  }
}

export function normalizeBareModelId(model: string): string {
  const lower = model.trim().toLowerCase();
  const afterSlash = lower.includes('/') ? lower.slice(lower.lastIndexOf('/') + 1) : lower;
  return afterSlash.includes(':') ? afterSlash.slice(0, afterSlash.indexOf(':')) : afterSlash;
}

export function normalizeBaseUrl(rawUrl: string): string {
  let u = rawUrl.trim().replace(/\/+$/, '');
  if (!u) return '';
  if (!/^https?:\/\//i.test(u)) u = `https://${u}`;
  const qIdx = u.indexOf('?');
  if (qIdx > 0) u = u.slice(0, qIdx).replace(/\/+$/, '');
  u = u.replace(/\/models\/[^/]+:(?:streamGenerateContent|generateContent)$/i, '').replace(/\/+$/, '');

  const suffixes = [
    '/v1/chat/completions', '/chat/completions',
    '/v1/responses', '/responses',
    '/v1/messages', '/messages',
    '/v1/models', '/models',
  ];
  for (const s of suffixes) {
    if (u.toLowerCase().endsWith(s)) {
      const keepV1 = s.startsWith('/v1/');
      u = u.slice(0, u.length - s.length).replace(/\/+$/, '');
      if (keepV1 && !u.toLowerCase().endsWith('/v1')) u += '/v1';
      break;
    }
  }
  try {
    const parsed = new URL(u);
    const host = parsed.hostname.toLowerCase();
    const path = parsed.pathname.replace(/\/+$/, '');
    if (!path) {
      if (host === 'api.perplexity.ai') return u;
      if (host === 'open.bigmodel.cn' || host.endsWith('.bigmodel.cn')) return `${u}/api/paas/v4`;
      if (host === 'dashscope.aliyuncs.com' || host === 'dashscope-intl.aliyuncs.com') return `${u}/compatible-mode/v1`;
      if (host === 'openrouter.ai' || host.endsWith('.openrouter.ai')) return `${u}/api/v1`;
      if (host === 'ark.cn-beijing.volces.com' || (host.startsWith('ark.') && host.endsWith('.volces.com'))) return `${u}/api/v3`;
      if (host === 'generativelanguage.googleapis.com') return `${u}/v1beta`;
      if (host === 'api.groq.com') return `${u}/openai/v1`;
      return `${u}/v1`;
    }
  } catch {
    // Keep sanitized string if custom placeholder URL
  }
  return u;
}

export function resolveWireProtocol(
  baseUrl: string,
  explicit: WireProtocol = 'auto',
  modelId: string = '',
): WireProtocol {
  if (explicit === 'anthropic' || explicit === 'gemini' || explicit === 'openai' || explicit === 'openai_responses') {
    return explicit;
  }
  const clean = normalizeBaseUrl(baseUrl);
  let host = '';
  let path = '';
  try {
    const parsed = new URL(clean);
    host = parsed.hostname.toLowerCase();
    path = parsed.pathname.replace(/\/+$/, '').toLowerCase();
  } catch {
    return 'openai';
  }
  const lowerModel = modelId.trim().toLowerCase();

  if (
    host === 'api.anthropic.com' ||
    host.endsWith('.anthropic.com') ||
    path === '/anthropic' ||
    path.startsWith('/anthropic/') ||
    path.includes('/antigravity/') ||
    ((host === 'ark.cn-beijing.volces.com' || (host.startsWith('ark.') && host.endsWith('.volces.com'))) &&
      (path === '/api/coding' || path === '/api/coding/v1'))
  ) {
    return 'anthropic';
  }
  if (
    (host === 'generativelanguage.googleapis.com' ||
      ((path === '/v1beta' || path.endsWith('/v1beta')) && lowerModel.includes('gemini'))) &&
    !path.endsWith('/openai') &&
    !path.includes('/openai/')
  ) {
    return 'gemini';
  }
  if (CHAT_ONLY_HOSTS.has(host)) return 'openai';
  if (host === 'generativelanguage.googleapis.com' && path.includes('/openai')) return 'openai';
  return 'openai_responses';
}

export function inferNativeFallback(model: string): WireProtocol | null {
  const lower = model.trim().toLowerCase();
  if (lower.includes('claude')) return 'anthropic';
  if (lower.includes('gemini')) return 'gemini';
  return null;
}

export function isDeepSeekTarget(model: string, baseUrl = ''): boolean {
  const low = model.trim().toLowerCase();
  try {
    if (baseUrl && new URL(normalizeBaseUrl(baseUrl)).hostname.toLowerCase() === 'api.deepseek.com') {
      return true;
    }
  } catch {
    // ignore
  }
  return low.includes('deepseek');
}

export function supportsAnthropicExtendedThinking(model: string): boolean {
  const bare = normalizeBareModelId(model);
  return (
    bare.startsWith('claude-3-7') ||
    bare.startsWith('claude-3.7') ||
    bare.startsWith('claude-sonnet-4') ||
    bare.startsWith('claude-opus-4') ||
    bare.startsWith('claude-haiku-4-5') ||
    bare.startsWith('claude-haiku-4.5') ||
    bare.startsWith('claude-4')
  );
}

export function anthropicLegacyMaxTokensCap(model: string): number | null {
  const bare = normalizeBareModelId(model);
  if (!bare.startsWith('claude-')) return null;
  if (bare.startsWith('claude-3-5') || bare.startsWith('claude-3.5')) return 8192;
  if (bare.startsWith('claude-3-') && !bare.startsWith('claude-3-7')) return 4096;
  if (bare.startsWith('claude-3.0') || bare.startsWith('claude-2')) return 4096;
  return null;
}

export function isGeminiThinkingModel(model: string): boolean {
  const bare = normalizeBareModelId(model);
  return bare.startsWith('gemini-2.5') || bare.startsWith('gemini-3') || bare.startsWith('gemini-2.0-flash-thinking');
}

export function supportsChatReasoningEffort(model: string): boolean {
  if (isDeepSeekTarget(model)) return true;
  const bare = normalizeBareModelId(model);
  return (
    bare === 'o1' || bare.startsWith('o1-') ||
    bare === 'o3' || bare.startsWith('o3-') ||
    bare === 'o4' || bare.startsWith('o4-') ||
    bare.startsWith('gpt-5') || bare.startsWith('gpt-6') ||
    supportsAnthropicExtendedThinking(model) ||
    isGeminiThinkingModel(model) ||
    bare.startsWith('grok-3-mini') || bare.startsWith('grok-4') ||
    bare.startsWith('qwen3') || bare.startsWith('qwq') ||
    bare.startsWith('kimi-k2') ||
    bare.startsWith('glm-4.5') || bare.startsWith('glm-4.6') ||
    bare.startsWith('glm-4.7') || bare.startsWith('glm-5') || bare.startsWith('glm-z1')
  );
}

const GEMINI_STRIPPED_KEYS = new Set([
  'additionalProperties', '$schema', '$id', '$defs',
  'strict', 'default', 'title', 'examples',
  'exclusiveMinimum', 'exclusiveMaximum',
]);

export function sanitizeGeminiSchema(val: unknown): unknown {
  if (Array.isArray(val)) return val.map(sanitizeGeminiSchema);
  if (val && typeof val === 'object') {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
      if (GEMINI_STRIPPED_KEYS.has(k)) continue;
      out[k] = sanitizeGeminiSchema(v);
    }
    return out;
  }
  return val;
}
