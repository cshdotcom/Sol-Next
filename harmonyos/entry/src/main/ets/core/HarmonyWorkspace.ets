// Copyright (c) 2026 codex go. SPDX-License-Identifier: Apache-2.0
import fs from '@ohos.file.fs';
import util from '@ohos.util';
import { WorkspaceFsAdapter, sanitizeWorkspaceRelativePath } from './workspaceTools';

export class HarmonyWorkspace implements WorkspaceFsAdapter {
  private readonly root: string;

  constructor(filesDir: string) {
    this.root = filesDir + '/CodexGoWorkspace';
  }

  private path(relative: string): string {
    const safe = sanitizeWorkspaceRelativePath(relative);
    if (!safe) throw new Error('文件路径无效。');
    return this.root + '/' + safe;
  }

  async list(relative: string): Promise<string[]> {
    if (!await fs.access(this.root)) await fs.mkdir(this.root, true);
    return fs.listFile(relative ? this.path(relative) : this.root);
  }

  async read(relative: string): Promise<string> {
    const path = this.path(relative);
    const stat = await fs.stat(path);
    if (stat.size > 1024 * 1024) throw new Error('文件过大。');
    return fs.readText(path);
  }

  async write(relative: string, content: string): Promise<number> {
    const path = this.path(relative);
    const parent = path.slice(0, path.lastIndexOf('/'));
    if (!await fs.access(parent)) await fs.mkdir(parent, true);
    const bytes = new util.TextEncoder().encodeInto(content);
    if (bytes.length > 1024 * 1024) throw new Error('文件过大。');
    const temp = this.root + '/.writing-' + Date.now().toString();
    try {
      const file = await fs.open(temp, fs.OpenMode.WRITE_ONLY | fs.OpenMode.CREATE | fs.OpenMode.TRUNC);
      try {
        if (bytes.length && await fs.write(file.fd, content) !== bytes.length) throw new Error('写入不完整。');
      } finally {
        await fs.close(file);
      }
      await fs.rename(temp, path);
      return bytes.length;
    } catch (error) {
      try { await fs.unlink(temp); } catch { /* Nothing was created. */ }
      throw error;
    }
  }
}
