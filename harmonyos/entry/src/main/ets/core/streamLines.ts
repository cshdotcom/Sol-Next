// Copyright (c) 2026 codex go. SPDX-License-Identifier: Apache-2.0
export interface StreamDecoder {
  decodeToString(input: Uint8Array, options: { stream: boolean }): string;
}

export class StreamLines {
  private pending = '';
  bodyText = '';

  constructor(private readonly decoder: StreamDecoder, private readonly emit: (line: string) => void) {}

  push(bytes: Uint8Array, final = false): void {
    const text = this.decoder.decodeToString(bytes, { stream: !final });
    if (this.bodyText.length < 16384) this.bodyText += text.slice(0, 16384 - this.bodyText.length);
    this.pending += text;
    let end = this.pending.indexOf('\n');
    while (end >= 0) {
      this.emit(this.pending.slice(0, end).replace(/\r$/, ''));
      this.pending = this.pending.slice(end + 1);
      end = this.pending.indexOf('\n');
    }
    if (final && this.pending) {
      this.emit(this.pending.replace(/\r$/, ''));
      this.pending = '';
    }
  }
}
