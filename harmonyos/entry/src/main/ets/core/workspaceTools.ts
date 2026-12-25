// Copyright (c) 2026 codex go — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

import { ToolDefinition } from './protocolGateway';
import {
  VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE,
  isBlockedVirtualScreenTool,
} from './virtualScreenGuard';

export const HARMONY_WORKSPACE_TOOLS: ToolDefinition[] = [
  {
    name: 'list_files',
    description: 'List files inside the HarmonyOS Codex Go local workspace.',
    parameters: {
      type: 'object',
      properties: {
        path: { type: 'string', description: 'Optional relative directory path' },
      },
    },
  },
  {
    name: 'read_file',
    description: 'Read a UTF-8 file inside the local HarmonyOS workspace.',
    parameters: {
      type: 'object',
      properties: {
        path: { type: 'string', description: 'Relative file path' },
      },
      required: ['path'],
    },
  },
  {
    name: 'write_file',
    description: 'Create or overwrite a UTF-8 file inside the local HarmonyOS workspace.',
    parameters: {
      type: 'object',
      properties: {
        path: { type: 'string', description: 'Relative file path' },
        content: { type: 'string', description: 'UTF-8 content' },
      },
      required: ['path', 'content'],
    },
  },
  {
    name: 'web_fetch',
    description: 'Fetch readable text from a public HTTPS URL using HTTPS.',
    parameters: {
      type: 'object',
      properties: {
        url: { type: 'string', description: 'Public https:// URL' },
      },
      required: ['url'],
    },
  },
];

export interface WorkspaceFsAdapter {
  list(relPath: string): Promise<string[]>;
  read(relPath: string): Promise<string>;
  write(relPath: string, content: string): Promise<number>;
  fetchHttps?(url: string): Promise<string>;
}

export function sanitizeWorkspaceRelativePath(raw: string): string | null {
  const clean = raw.trim().replace(/\\/g, '/');
  if (!clean || clean.includes('\0') || clean.startsWith('/')) return null;
  const parts = clean.split('/').filter((p) => p && p !== '.');
  if (parts.some((p) => p === '..')) return null;
  return parts.join('/');
}

export async function executeWorkspaceTool(
  toolName: string,
  argumentsJson: string,
  fs: WorkspaceFsAdapter,
): Promise<string> {
  if (isBlockedVirtualScreenTool(toolName)) {
    return VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE;
  }
  let args: Record<string, unknown> = {};
  try {
    args = JSON.parse(argumentsJson || '{}') as Record<string, unknown>;
  } catch {
    args = {};
  }

  switch (toolName) {
    case 'list_files': {
      const rel = String(args.path ?? '.');
      const safe = rel === '.' ? '' : sanitizeWorkspaceRelativePath(rel);
      if (safe === null) return '错误：路径超出工作区范围。';
      const items = await fs.list(safe);
      return items.length > 0 ? items.sort().join('\n') : '(空目录)';
    }
    case 'read_file': {
      const safe = sanitizeWorkspaceRelativePath(String(args.path ?? ''));
      if (!safe) return '错误：路径无效或超出工作区范围。';
      const text = await fs.read(safe);
      return text.slice(0, 48000);
    }
    case 'write_file': {
      const safe = sanitizeWorkspaceRelativePath(String(args.path ?? ''));
      if (!safe) return '错误：路径无效或超出工作区范围。';
      const content = String(args.content ?? '');
      const bytes = await fs.write(safe, content);
      return `已写入 ${safe}（${bytes} 字节）`;
    }
    case 'web_fetch': {
      if (!fs.fetchHttps) return "当前设备未启用网页读取工具。";
      const rawUrl = String(args.url ?? '').trim();
      try {
        const u = new URL(rawUrl);
        if (u.protocol !== 'https:' || u.hostname === 'localhost' || u.hostname === '127.0.0.1' || u.hostname.startsWith('169.254.')) {
          return '错误：仅支持公开 HTTPS URL。';
        }
      } catch {
        return '错误：URL 格式无效。';
      }
      return (await fs.fetchHttps(rawUrl)).slice(0, 16000);
    }
    default:
      return `未知工具：${toolName}`;
  }
}
