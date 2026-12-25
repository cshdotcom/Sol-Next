// Copyright (c) 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from 'bun:test';
import { runHarmonyAgent } from '../entry/src/main/ets/core/agentLoop';
import { StreamLines } from '../entry/src/main/ets/core/streamLines';
import { UnifiedModelClient } from '../entry/src/main/ets/core/unifiedModelClient';
import { ChatMessage, ProviderProfile, WireProtocol } from '../entry/src/main/ets/core/protocolGateway';

const user: ChatMessage = { id: '1', role: 'user', content: 'Write and read a note.', timestamp: 1 };
function profile(protocol: WireProtocol): ProviderProfile {
  return { id: 'local', name: 'test', model: 'test', protocol, baseUrl: 'https://offline.invalid/v1', apiKey: '', effort: 'low' };
}
function workspace() {
  const files = new Map<string, string>();
  return {
    files,
    list: async () => [...files.keys()],
    read: async (name: string) => files.get(name) || '',
    write: async (name: string, text: string) => {
      files.set(name, text);
      return new TextEncoder().encode(text).length;
    },
  };
}
const data = (obj: unknown) => 'data: ' + JSON.stringify(obj);
const delta = (item: unknown) => data({ choices: [{ delta: { tool_calls: [item] } }] });

test('the chat path gives the model only installed tools and returns ordered write and read results', async () => {
  const fs = workspace();
  let turns = 0;
  const result = await runHarmonyAgent(new UnifiedModelClient(), profile('openai'), [user], fs,
    async (_url, _headers, body, emit) => {
      turns++;
      const req = JSON.parse(body);
      expect(req.tools.map((t: any) => t.function.name)).toEqual(['list_files', 'read_file', 'write_file']);
      if (turns === 1) {
        emit(delta({ index: 0, id: 'w', function: { name: 'write_file', arguments: '{"path":"a.txt",' } }));
        emit(delta({ index: 0, function: { arguments: '"content":"你好"}' } }));
        emit(delta({ index: 1, id: 'r', function: { name: 'read_file', arguments: '{"path":"a.txt"}' } }));
        emit(data({ choices: [{ delta: {}, finish_reason: 'tool_calls' }] }));
      } else {
        const output = req.messages.filter((item: ChatMessage) => item.role === 'tool');
        expect(output.map((item: any) => item.tool_call_id)).toEqual(['w', 'r']);
        expect(output[1].content).toBe('你好');
        emit(data({ choices: [{ delta: { content: '完成' }, finish_reason: 'stop' }] }));
      }
      emit('data: [DONE]');
      return { status: 200 };
    }, () => {});
  expect(turns).toBe(2);
  expect(fs.files.get('a.txt')).toBe('你好');
  expect(result.messages.at(-1)?.content).toBe('完成');
});

test('Gemini returns every text part in order and keeps thought text separate', async () => {
  const result = await runHarmonyAgent(new UnifiedModelClient(), profile('gemini'), [user], workspace(),
    async (_url, _headers, _body, emit) => {
      emit(data({ candidates: [{ content: { parts: [{ thought: true, text: 'plan' }, { text: 'a' }, { text: 'b' }] } }] }));
      emit(data({ candidates: [{ content: { parts: [{ text: 'c' }] }, finishReason: 'STOP' }] }));
      return { status: 200 };
    }, () => {});
  expect(result.messages.at(-1)?.content).toBe('abc');
  expect(result.messages.at(-1)?.reasoning).toBe('plan');
});

test('failed, incomplete and malformed streams never execute pending writes', async () => {
  const call = { type: 'function_call', id: 'x', call_id: 'w', name: 'write_file', arguments: '{"path":"a","content":"x"}' };
  const start = data({ type: 'response.output_item.added', item: call });
  const end = data({ type: 'response.output_item.done', item: call });
  const done = data({ type: 'response.completed' });
  for (const lines of [[start, end], [start, done], [start, end, data({ type: 'response.failed' })],
    [start, end, data({ type: 'response.incomplete' })], [start, end, 'data: {', done]]) {
    const fs = workspace();
    await expect(runHarmonyAgent(new UnifiedModelClient(), profile('openai_responses'), [user], fs,
      async (_url, _headers, _body, emit) => {
        lines.forEach(emit);
        return { status: 200 };
      }, () => {})).rejects.toThrow();
    expect(fs.files.size).toBe(0);
  }
});

test('Anthropic assembles input_json_delta and returns the tool result', async () => {
  let count = 0;
  await runHarmonyAgent(new UnifiedModelClient(), profile('anthropic'), [user], workspace(),
    async (_url, _headers, body, emit) => {
      if (!count++) {
        emit(data({ type: 'content_block_start', index: 2, content_block: { type: 'tool_use', id: 't', name: 'list_files', input: {} } }));
        emit(data({ type: 'content_block_delta', index: 2, delta: { type: 'input_json_delta', partial_json: '{"path":' } }));
        emit(data({ type: 'content_block_delta', index: 2, delta: { type: 'input_json_delta', partial_json: '"."}' } }));
        emit(data({ type: 'content_block_stop', index: 2 }));
      } else {
        expect(JSON.parse(body).messages.at(-1).content[0].tool_use_id).toBe('t');
        emit(data({ type: 'content_block_delta', delta: { type: 'text_delta', text: 'ok' } }));
      }
      emit(data({ type: 'message_stop' }));
      return { status: 200 };
    }, () => {});
  expect(count).toBe(2);
});

test('UTF-8 characters split into single-byte packets and a final unterminated line survive decoding', () => {
  const input = 'data: 文件内容\r\n\r\ndata: 结束';
  const decoder = new TextDecoder('utf-8');
  const messages: string[] = [];
  const lines = new StreamLines({ decodeToString: (bytes, options) => decoder.decode(bytes, options) }, line => messages.push(line));
  for (const byte of new TextEncoder().encode(input)) lines.push(new Uint8Array([byte]));
  lines.push(new Uint8Array(0), true);
  expect(lines.bodyText).toBe(input);
  expect(messages).toEqual(['data: 文件内容', '', 'data: 结束']);
});
