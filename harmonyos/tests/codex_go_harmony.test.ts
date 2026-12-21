import { describe, expect, test } from 'bun:test';
import {
  VIRTUAL_SCREEN_SHORT_NOTICE,
  VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE,
  isBlockedVirtualScreenTool,
  isVirtualScreenTaskRequest,
} from '../entry/src/main/ets/core/virtualScreenGuard';
import {
  ProviderProfile,
  resolveWireProtocol,
} from '../entry/src/main/ets/core/protocolGateway';
import {
  ToolReasoningStore,
  UnifiedModelClient,
} from '../entry/src/main/ets/core/unifiedModelClient';
import {
  HARMONY_WORKSPACE_TOOLS,
  executeWorkspaceTool,
} from '../entry/src/main/ets/core/workspaceTools';
import { inspectPackageBytes } from '../entry/src/main/ets/core/apkInstaller';

describe('CodexGo HarmonyOS Core', () => {
  test('virtual-screen guard blocks virtual-screen tasks with exact Chinese message', () => {
    for (const prompt of [
      '帮我打开淘宝搜索耳机',
      '用虚拟屏后台刷抖音',
      'skydive 打开微信发消息',
      '帮我完成今天的 QQ 等级任务',
      '请帮我后台操控手机打开美团',
    ]) {
      expect(isVirtualScreenTaskRequest(prompt)).toBe(true);
    }

    for (const safe of [
      '帮我写一个 ArkTS 瀑布流组件',
      '如何实现微信登录的 OAuth 后端代码？',
      '分析这段 TypeScript 的内存泄漏原因',
    ]) {
      expect(isVirtualScreenTaskRequest(safe)).toBe(false);
    }

    expect(isBlockedVirtualScreenTool('sol_vscreen_exec')).toBe(true);
    expect(isBlockedVirtualScreenTool('sol_vscreen_skydive')).toBe(true);
    expect(isBlockedVirtualScreenTool('sol_task_bridge')).toBe(true);
    expect(isBlockedVirtualScreenTool('read_file')).toBe(false);
    expect(VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE).toContain(VIRTUAL_SCREEN_SHORT_NOTICE);
    expect(VIRTUAL_SCREEN_SHORT_NOTICE).toBe('iOS 和鸿蒙版本暂不支持虚拟屏任务');
  });

  test('auto-detect routes Chat-only official hosts directly with zero wasted RTT', () => {
    expect(resolveWireProtocol('https://api.deepseek.com/v1', 'auto', 'deepseek-flash')).toBe('openai');
    expect(resolveWireProtocol('https://api.siliconflow.cn/v1', 'auto', 'Qwen/Qwen3-235B')).toBe('openai');
    expect(resolveWireProtocol('https://api.moonshot.cn/v1', 'auto', 'kimi-k2')).toBe('openai');
    expect(resolveWireProtocol('https://open.bigmodel.cn/api/paas/v4', 'auto', 'glm-4.7')).toBe('openai');
    expect(resolveWireProtocol('https://dashscope.aliyuncs.com/compatible-mode/v1', 'auto', 'qwen-plus')).toBe('openai');
    expect(resolveWireProtocol('https://api.anthropic.com/v1', 'auto', 'claude-sonnet-4-6')).toBe('anthropic');
    expect(resolveWireProtocol('https://generativelanguage.googleapis.com/v1beta', 'auto', 'gemini-2.5-pro')).toBe('gemini');
    expect(resolveWireProtocol('https://api.openai.com/v1', 'auto', 'gpt-5.4')).toBe('openai_responses');
  });

  test('Anthropic full-strength payload has Extended Thinking, 3-breakpoint prompt cache, and merged tool turns', () => {
    const store = new ToolReasoningStore();
    const base = 'https://api.anthropic.com/v1';
    const profile: ProviderProfile = {
      id: 'p1',
      name: 'Claude',
      baseUrl: base,
      apiKey: 'sk-ant-api03-test',
      model: 'claude-sonnet-4-6',
      protocol: 'anthropic',
      effort: 'high',
    };
    store.rememberAnthropicThinking(base, profile.model, ['t1', 't2'], [
      { type: 'thinking', thinking: 'plan', signature: 'sig_999' },
    ]);
    const client = new UnifiedModelClient(undefined, store);
    const payload = client.buildAnthropicPayload(
      profile,
      base,
      [
        { id: '0', role: 'system', content: 'You are Codex Go.', timestamp: 0 },
        { id: '1', role: 'user', content: 'Inspect files', timestamp: 1 },
        {
          id: '2',
          role: 'assistant',
          content: 'Reading',
          toolCalls: [
            { id: 't1', name: 'read_file', argumentsJson: '{"path":"a.ets"}' },
            { id: 't2', name: 'read_file', argumentsJson: '{"path":"b.ets"}' },
          ],
          timestamp: 2,
        },
        { id: '3', role: 'tool', content: 'A', toolCallId: 't1', toolName: 'read_file', timestamp: 3 },
        { id: '4', role: 'tool', content: 'B', toolCallId: 't2', toolName: 'read_file', timestamp: 4 },
      ],
      HARMONY_WORKSPACE_TOOLS,
    );

    expect(payload.max_tokens).toBe(64000);
    expect(payload.thinking).toEqual({ type: 'enabled', budget_tokens: 16384 });
    const sys = payload.system as Array<Record<string, unknown>>;
    expect(sys[0].cache_control).toEqual({ type: 'ephemeral' });
    const tools = payload.tools as Array<Record<string, unknown>>;
    expect(tools[tools.length - 1].cache_control).toEqual({ type: 'ephemeral' });
    const msgs = payload.messages as Array<{ role: string; content: Array<Record<string, unknown>> }>;
    expect(msgs.length).toBe(3);
    expect(msgs[1].content[0].type).toBe('thinking');
    expect(msgs[1].content[0].signature).toBe('sig_999');
    expect(msgs[2].content.length).toBe(2);
    expect(msgs[2].content[1].cache_control).toEqual({ type: 'ephemeral' });
  });

  test('Gemini full-strength payload has thinkingConfig, thoughtSignature replay, and merged functionResponses', () => {
    const store = new ToolReasoningStore();
    const base = 'https://generativelanguage.googleapis.com/v1beta';
    const profile: ProviderProfile = {
      id: 'g1',
      name: 'Gemini',
      baseUrl: base,
      apiKey: 'AIza-test',
      model: 'gemini-2.5-pro',
      protocol: 'gemini',
      effort: 'max',
    };
    store.rememberGeminiSignature(base, profile.model, 'c1', 'gem_sig_1');
    const client = new UnifiedModelClient(undefined, store);
    const payload = client.buildGeminiPayload(
      profile,
      base,
      [
        { id: '1', role: 'user', content: 'Check workspace', timestamp: 1 },
        {
          id: '2',
          role: 'assistant',
          content: '',
          toolCalls: [
            { id: 'c1', name: 'list_files', argumentsJson: '{}' },
            { id: 'c2', name: 'read_file', argumentsJson: '{"path":"a.ets"}' },
          ],
          timestamp: 2,
        },
        { id: '3', role: 'tool', content: 'a.ets', toolCallId: 'c1', toolName: 'list_files', timestamp: 3 },
        { id: '4', role: 'tool', content: 'code', toolCallId: 'c2', toolName: 'read_file', timestamp: 4 },
      ],
      HARMONY_WORKSPACE_TOOLS,
    );

    const gen = payload.generationConfig as Record<string, unknown>;
    expect(gen.maxOutputTokens).toBe(65536);
    expect(gen.thinkingConfig).toEqual({ thinkingBudget: 24576, includeThoughts: true });
    const contents = payload.contents as Array<{ role: string; parts: Array<Record<string, unknown>> }>;
    expect(contents.length).toBe(3);
    expect(contents[1].parts[0].thoughtSignature).toBe('gem_sig_1');
    expect(contents[2].parts.length).toBe(2);
  });

  test('Workspace tool guard blocks virtual-screen tools and APK inspector validates APK/HAP archives', async () => {
    const mem = new Map<string, string>();
    const fsAdapter = {
      list: async () => [...mem.keys()],
      read: async (p: string) => mem.get(p) ?? '',
      write: async (p: string, c: string) => { mem.set(p, c); return c.length; },
      fetchHttps: async () => 'ok',
    };

    const blocked = await executeWorkspaceTool('sol_vscreen_skydive', '{}', fsAdapter);
    expect(blocked).toContain('iOS 和鸿蒙版本暂不支持虚拟屏任务');

    const wrote = await executeWorkspaceTool('write_file', '{"path":"app.ets","content":"export const x = 1;"}', fsAdapter);
    expect(wrote).toContain('已写入');
    expect(await executeWorkspaceTool('read_file', '{"path":"app.ets"}', fsAdapter)).toBe('export const x = 1;');

    const apk = inspectPackageBytes('Codex-Go.apk', new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00]));
    expect(apk.kind).toBe('apk');
    expect(apk.isValidZipArchive).toBe(true);
    expect(apk.wantMimeType).toBe('application/vnd.android.package-archive');

    const hap = inspectPackageBytes('CodexGo.hap', new Uint8Array([0x50, 0x4b, 0x03, 0x04]));
    expect(hap.kind).toBe('hap');
    expect(hap.isValidZipArchive).toBe(true);
  });
});
