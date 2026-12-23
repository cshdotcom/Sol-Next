// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Incremental SHA-256 (FIPS 180-4). One block and one message schedule per file.
const K = new Uint32Array([
  0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
  0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
  0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
  0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
  0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
  0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
  0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
  0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2,
]);
const r = (x, n) => (x >>> n) | (x << (32 - n));

export class SHA256 {
  constructor() {
    this.h = new Uint32Array([0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,
      0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19]);
    this.w = new Uint32Array(64);
    this.tail = new Uint8Array(64);
    this.bytes = 0;
  }

  block(data, offset) {
    const w = this.w, state = this.h;
    for (let i = 0; i < 16; i++, offset += 4) {
      w[i] = data[offset] << 24 | data[offset+1] << 16 | data[offset+2] << 8 | data[offset+3];
    }
    for (let i = 16; i < 64; i++) {
      const x = w[i-15], y = w[i-2];
      w[i] = w[i-16] + (r(x,7) ^ r(x,18) ^ x >>> 3) + w[i-7] + (r(y,17) ^ r(y,19) ^ y >>> 10);
    }
    let a=state[0], b=state[1], c=state[2], d=state[3], e=state[4], f=state[5], g=state[6], h=state[7];
    for (let i = 0; i < 64; i++) {
      const t = (h + (r(e,6) ^ r(e,11) ^ r(e,25)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) | 0;
      const u = ((r(a,2) ^ r(a,13) ^ r(a,22)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      h=g; g=f; f=e; e=(d+t)|0; d=c; c=b; b=a; a=(t+u)|0;
    }
    state[0]+=a; state[1]+=b; state[2]+=c; state[3]+=d;
    state[4]+=e; state[5]+=f; state[6]+=g; state[7]+=h;
  }

  update(data) {
    if (this.result) throw Error("Digest already finalized");
    const count = this.bytes % 64;
    this.bytes += data.length;
    let offset = 0;
    if (count) {
      offset = Math.min(64 - count, data.length);
      this.tail.set(data.subarray(0, offset), count);
      if (count + offset < 64) return this;
      this.block(this.tail, 0);
    }
    for (; offset + 64 <= data.length; offset += 64) this.block(data, offset);
    if (offset < data.length) this.tail.set(data.subarray(offset));
    return this;
  }

  hex() {
    if (!this.result) {
      const pad = new Uint8Array(64 - this.bytes % 64 + (this.bytes % 64 >= 56 ? 64 : 0));
      pad[0] = 0x80;
      const bits = new DataView(pad.buffer);
      // APKs over 512 MiB use both halves of the 64-bit bit count.
      bits.setUint32(pad.length - 8, Math.floor(this.bytes / 0x20000000));
      bits.setUint32(pad.length - 4, this.bytes * 8);
      this.update(pad);
      this.result = Array.from(this.h, n => n.toString(16).padStart(8, "0")).join("");
    }
    return this.result;
  }
}
