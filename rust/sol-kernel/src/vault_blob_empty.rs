// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

// Default empty vault stub used when building without sealed build-time credentials
// (e.g. open-source contributors compiling from GitHub without private vault inputs).
pub const HAS_VAULT: bool = false;
pub const SEAL_FLAGS: u32 = 0;
pub const ROT_SEED: u8 = 0;
pub const NONCE_BASE: [u8; 12] = [0u8; 12];
pub const PERM: [u8; 32] = [
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
    16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
];
pub const SHARE_A: [u8; 32] = [0u8; 32];
pub const SHARE_B: [u8; 32] = [0u8; 32];
pub const SHARE_C: [u8; 32] = [0u8; 32];
pub const SHARE_D: [u8; 32] = [0u8; 32];
pub const SLOTS: &[(u8, &[u8], [u8; 32])] = &[];
