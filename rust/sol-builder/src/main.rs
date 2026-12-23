// Copyright (c) 2026 codex go — Sol Next Project (Apache-2.0)

//! Sol Next v9.3.0 — Pure Rust 2024 Zero-Dependency Native Kernel Builder & Sealed Vault Sealer.
//!
//! Replaces legacy Python `build_rust_kernel.py`:
//!   1. Parses build-time credentials (`--vault-file` Java `.properties` + `SOL_PUBLIC_DEEPSEEK_KEY`).
//!   2. Encrypts credentials into out-of-tree `vault_blob.rs` (`0o600` permissions) using
//!      RFC 8439 ChaCha20 + Encrypt-then-MAC HMAC-SHA256 + RFC 5869 HKDF-SHA256 + 4-share
//!      affine-permuted white-box pepper, byte-for-byte identical to `rust/sol-kernel/src/key_vault.rs`.
//!   3. Cross-compiles `rust/sol-kernel` for `arm64-v8a` (`+neon`, 16KB Android 15/16 page aligned)
//!      and `x86_64` (16KB page aligned) and copies `libsol_kernel.so` into `--output/{abi}/`.

use core::ptr::write_volatile;
use core::sync::atomic::{Ordering, compiler_fence};
use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

#[cfg(unix)]
use std::fs::{File, OpenOptions};
#[cfg(unix)]
use std::io::{Read, Write};
#[cfg(unix)]
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};

const TARGETS: &[(&str, &str, &str)] = &[
    ("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android"),
    ("x86_64", "x86_64-linux-android", "x86_64-linux-android"),
];

const SLOT_MAP: &[(&str, u8)] = &[
    ("main", 0),
    ("router", 1),
    ("voiceAppId", 2),
    ("voiceAccessKey", 3),
    ("decision", 4),
    ("companionBaseUrl", 5),
    ("companionModel", 6),
    ("companionApiKey", 7),
    ("braveApiKey", 8),
    ("multimodalAuxBaseUrl", 9),
    ("multimodalAuxModel", 10),
    ("multimodalAuxApiKey", 11),
];

// ============================================================================
// Secure Zeroization
// ============================================================================

#[inline(never)]
fn zeroize(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        unsafe {
            write_volatile(b as *mut u8, 0);
        }
    }
    compiler_fence(Ordering::SeqCst);
}

// ============================================================================
// Pure Rust FIPS 180-4 SHA-256, HMAC-SHA256, HKDF-SHA256 (RFC 5869)
// ============================================================================

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

struct Sha256 {
    state: [u32; 8],
    buf: [u8; 64],
    buf_len: usize,
    total_len: u64,
}

impl Sha256 {
    fn new() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
            ],
            buf: [0u8; 64],
            buf_len: 0,
            total_len: 0,
        }
    }

    fn compress(state: &mut [u32; 8], block: &[u8; 64]) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                block[i * 4],
                block[i * 4 + 1],
                block[i * 4 + 2],
                block[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(SHA256_K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);

            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        state[0] = state[0].wrapping_add(a);
        state[1] = state[1].wrapping_add(b);
        state[2] = state[2].wrapping_add(c);
        state[3] = state[3].wrapping_add(d);
        state[4] = state[4].wrapping_add(e);
        state[5] = state[5].wrapping_add(f);
        state[6] = state[6].wrapping_add(g);
        state[7] = state[7].wrapping_add(h);
    }

    fn update(&mut self, data: &[u8]) {
        self.total_len = self.total_len.wrapping_add(data.len() as u64);
        let mut off = 0usize;
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            off += take;
            if self.buf_len == 64 {
                let blk = self.buf;
                Self::compress(&mut self.state, &blk);
                self.buf_len = 0;
            }
        }
        while off + 64 <= data.len() {
            let mut blk = [0u8; 64];
            blk.copy_from_slice(&data[off..off + 64]);
            Self::compress(&mut self.state, &blk);
            off += 64;
        }
        if off < data.len() {
            let rem = data.len() - off;
            self.buf[..rem].copy_from_slice(&data[off..]);
            self.buf_len = rem;
        }
    }

    fn finalize(mut self) -> [u8; 32] {
        let bit_len = self.total_len.wrapping_mul(8);
        self.buf[self.buf_len] = 0x80;
        self.buf_len += 1;
        if self.buf_len > 56 {
            for b in &mut self.buf[self.buf_len..64] {
                *b = 0;
            }
            let blk = self.buf;
            Self::compress(&mut self.state, &blk);
            self.buf = [0u8; 64];
            self.buf_len = 0;
        } else {
            for b in &mut self.buf[self.buf_len..56] {
                *b = 0;
            }
        }
        self.buf[56..64].copy_from_slice(&bit_len.to_be_bytes());
        let blk = self.buf;
        Self::compress(&mut self.state, &blk);
        let mut out = [0u8; 32];
        for (i, w) in self.state.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&w.to_be_bytes());
        }
        zeroize(&mut self.buf);
        out
    }

    fn digest(data: &[u8]) -> [u8; 32] {
        let mut h = Self::new();
        h.update(data);
        h.finalize()
    }
}

fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut k_block = [0u8; 64];
    if key.len() > 64 {
        let kh = Sha256::digest(key);
        k_block[..32].copy_from_slice(&kh);
    } else {
        k_block[..key.len()].copy_from_slice(key);
    }
    let mut ipad = [0x36u8; 64];
    let mut opad = [0x5cu8; 64];
    for i in 0..64 {
        ipad[i] ^= k_block[i];
        opad[i] ^= k_block[i];
    }
    let mut inner = Sha256::new();
    inner.update(&ipad);
    inner.update(data);
    let mut inner_hash = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(&opad);
    outer.update(&inner_hash);
    let out = outer.finalize();

    zeroize(&mut k_block);
    zeroize(&mut ipad);
    zeroize(&mut opad);
    zeroize(&mut inner_hash);
    out
}

fn hkdf_sha256_32(salt: &[u8], ikm: &[u8], info: &[u8]) -> [u8; 32] {
    let mut prk = hmac_sha256(salt, ikm);
    let mut expand_in = Vec::with_capacity(info.len() + 1);
    expand_in.extend_from_slice(info);
    expand_in.push(0x01);
    let out = hmac_sha256(&prk, &expand_in);
    zeroize(&mut prk);
    zeroize(&mut expand_in);
    out
}

// ============================================================================
// Pure Rust RFC 8439 ChaCha20 Stream Cipher
// ============================================================================

#[inline]
fn quarter_round(s: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
    s[a] = s[a].wrapping_add(s[b]);
    s[d] = (s[d] ^ s[a]).rotate_left(16);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] = (s[b] ^ s[c]).rotate_left(12);
    s[a] = s[a].wrapping_add(s[b]);
    s[d] = (s[d] ^ s[a]).rotate_left(8);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] = (s[b] ^ s[c]).rotate_left(7);
}

fn chacha20_block(key: &[u8; 32], counter: u32, nonce: &[u8; 12]) -> [u8; 64] {
    let mut state = [0u32; 16];
    state[0] = 0x61707865;
    state[1] = 0x3320646e;
    state[2] = 0x79622d32;
    state[3] = 0x6b206574;
    for i in 0..8 {
        state[4 + i] = u32::from_le_bytes([
            key[i * 4],
            key[i * 4 + 1],
            key[i * 4 + 2],
            key[i * 4 + 3],
        ]);
    }
    state[12] = counter;
    state[13] = u32::from_le_bytes([nonce[0], nonce[1], nonce[2], nonce[3]]);
    state[14] = u32::from_le_bytes([nonce[4], nonce[5], nonce[6], nonce[7]]);
    state[15] = u32::from_le_bytes([nonce[8], nonce[9], nonce[10], nonce[11]]);

    let mut working = state;
    for _ in 0..10 {
        quarter_round(&mut working, 0, 4, 8, 12);
        quarter_round(&mut working, 1, 5, 9, 13);
        quarter_round(&mut working, 2, 6, 10, 14);
        quarter_round(&mut working, 3, 7, 11, 15);
        quarter_round(&mut working, 0, 5, 10, 15);
        quarter_round(&mut working, 1, 6, 11, 12);
        quarter_round(&mut working, 2, 7, 8, 13);
        quarter_round(&mut working, 3, 4, 9, 14);
    }

    let mut out = [0u8; 64];
    for i in 0..16 {
        let w = working[i].wrapping_add(state[i]).to_le_bytes();
        out[i * 4..i * 4 + 4].copy_from_slice(&w);
    }
    out
}

fn chacha20_xor(key: &[u8; 32], nonce: &[u8; 12], counter: u32, input: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(input.len());
    let mut blk_counter = counter;
    let mut off = 0usize;
    while off < input.len() {
        let mut ks = chacha20_block(key, blk_counter, nonce);
        blk_counter = blk_counter.wrapping_add(1);
        let n = (input.len() - off).min(64);
        for i in 0..n {
            out.push(input[off + i] ^ ks[i]);
        }
        zeroize(&mut ks);
        off += n;
    }
    out
}

// ============================================================================
// OS CSPRNG (/dev/urandom on Unix, BCryptGenRandom on Windows)
// ============================================================================

#[cfg(unix)]
fn os_random_bytes(buf: &mut [u8]) -> Result<(), String> {
    let mut f = File::open("/dev/urandom")
        .map_err(|e| format!("failed to open /dev/urandom for CSPRNG: {e}"))?;
    f.read_exact(buf)
        .map_err(|e| format!("failed to read /dev/urandom: {e}"))
}

#[cfg(windows)]
fn os_random_bytes(buf: &mut [u8]) -> Result<(), String> {
    const BCRYPT_USE_SYSTEM_PREFERRED_RNG: u32 = 0x0000_0002;
    #[link(name = "bcrypt")]
    unsafe extern "system" {
        fn BCryptGenRandom(
            h_algorithm: *mut core::ffi::c_void,
            pb_buffer: *mut u8,
            cb_buffer: u32,
            dw_flags: u32,
        ) -> i32;
    }
    let len = u32::try_from(buf.len()).map_err(|_| "random buffer too large".to_string())?;
    let status = unsafe {
        BCryptGenRandom(
            core::ptr::null_mut(),
            buf.as_mut_ptr(),
            len,
            BCRYPT_USE_SYSTEM_PREFERRED_RNG,
        )
    };
    if status == 0 {
        Ok(())
    } else {
        Err(format!("BCryptGenRandom failed with NTSTATUS 0x{:08x}", status as u32))
    }
}

#[cfg(not(any(unix, windows)))]
compile_error!("sol-builder requires a Unix or Windows host OS for platform CSPRNG");

fn os_random_u8_below(upper: u8) -> Result<u8, String> {
    debug_assert!(upper > 0);
    let limit = (256u16 / upper as u16) * (upper as u16);
    let mut b = [0u8; 1];
    loop {
        os_random_bytes(&mut b)?;
        if (b[0] as u16) < limit {
            return Ok(b[0] % upper);
        }
    }
}

// ============================================================================
// Properties Parsing & Vault Blob Sealing
// ============================================================================

fn parse_properties(path: &Path) -> Result<BTreeMap<String, String>, String> {
    let text = fs::read_to_string(path)
        .map_err(|e| format!("failed to read vault properties {}: {e}", path.display()))?;
    Ok(parse_properties_str(&text))
}

fn unescape_java_properties(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(ch) = chars.next() {
        if ch != '\\' {
            out.push(ch);
            continue;
        }
        let Some(esc) = chars.next() else {
            break;
        };
        match esc {
            'n' => out.push('\n'),
            'r' => out.push('\r'),
            't' => out.push('\t'),
            'f' => out.push('\u{000C}'),
            '\\' => out.push('\\'),
            ':' => out.push(':'),
            '=' => out.push('='),
            ' ' => out.push(' '),
            'u' => {
                let mut hex = String::with_capacity(4);
                let mut ok = true;
                for _ in 0..4 {
                    if let Some(h) = chars.next() {
                        hex.push(h);
                        if !h.is_ascii_hexdigit() {
                            ok = false;
                        }
                    } else {
                        ok = false;
                        break;
                    }
                }
                if ok
                    && hex.len() == 4
                    && let Ok(code) = u32::from_str_radix(&hex, 16)
                    && let Some(decoded) = char::from_u32(code)
                {
                    out.push(decoded);
                    continue;
                }
                out.push('\\');
                out.push('u');
                out.push_str(&hex);
            }
            other => out.push(other),
        }
    }
    out
}

fn find_unescaped_prop_sep(line: &str) -> Option<usize> {
    let mut escaped = false;
    for (idx, ch) in line.char_indices() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if (ch == '=' || ch == ':') && idx > 0 {
            return Some(idx);
        }
    }
    None
}

fn parse_properties_str(text: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with('!') {
            continue;
        }
        if let Some(s) = find_unescaped_prop_sep(line) {
            let k = unescape_java_properties(line[..s].trim());
            let v = unescape_java_properties(line[s + 1..].trim());
            if !k.is_empty() && !v.is_empty() {
                out.insert(k, v);
            }
        }
    }
    out
}

fn decode_hex_32(hex: &str) -> Option<[u8; 32]> {
    if hex.len() != 64 {
        return None;
    }
    let bytes = hex.as_bytes();
    let mut out = [0u8; 32];
    for i in 0..32 {
        let hi = hex_nibble(bytes[i * 2])?;
        let lo = hex_nibble(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn fmt_bytes(data: &[u8]) -> String {
    let mut s = String::with_capacity(data.len().saturating_mul(6));
    for (i, b) in data.iter().enumerate() {
        if i > 0 {
            s.push_str(", ");
        }
        use std::fmt::Write;
        let _ = write!(&mut s, "0x{b:02x}");
    }
    s
}

struct SealedVault {
    rot_seed: u8,
    nonce_base: [u8; 12],
    perm: [u8; 32],
    share_a: [u8; 32],
    share_b: [u8; 32],
    share_c: [u8; 32],
    share_d: [u8; 32],
    slots: Vec<(u8, Vec<u8>, [u8; 32])>,
}

fn seal_vault_entries(
    secrets_map: &BTreeMap<String, String>,
    package_name: &str,
    cert_bytes: &[u8; 32],
) -> Result<SealedVault, String> {
    let pkg_bytes = package_name.as_bytes();

    // Fresh per-build 256-bit pepper, 96-bit base nonce, random permutation, and 4 white-box shares
    let mut pepper = [0u8; 32];
    os_random_bytes(&mut pepper)?;
    let mut nonce_base = [0u8; 12];
    os_random_bytes(&mut nonce_base)?;
    let rot_seed = os_random_u8_below(255)?.wrapping_add(1);

    let mut perm: [u8; 32] = core::array::from_fn(|i| i as u8);
    for i in (1..32).rev() {
        let j = os_random_u8_below((i + 1) as u8)? as usize;
        perm.swap(i, j);
    }

    let mut share_a = [0u8; 32];
    let mut share_b = [0u8; 32];
    let mut share_c = [0u8; 32];
    os_random_bytes(&mut share_a)?;
    os_random_bytes(&mut share_b)?;
    os_random_bytes(&mut share_c)?;

    let mut share_d = [0u8; 32];
    for i in 0..32 {
        let idx = perm[i] as usize;
        let mask = rot_seed
            .wrapping_mul((i as u8).wrapping_add(17))
            .rotate_left((i as u32) & 7);
        share_d[i] = pepper[idx] ^ share_a[idx] ^ share_b[i] ^ share_c[31 - idx] ^ mask;
    }

    // Derive master key cryptographically bound to package_name + APK signing cert SHA-256
    let mut salt_in = Vec::with_capacity(20 + pkg_bytes.len());
    salt_in.extend_from_slice(b"sol-next-vault-v903|");
    salt_in.extend_from_slice(pkg_bytes);
    let mut salt = Sha256::digest(&salt_in);
    let mut master_key = hkdf_sha256_32(&salt, &pepper, cert_bytes);

    let mut slots = Vec::new();
    for &(prop_key, slot_id) in SLOT_MAP {
        let Some(raw_val) = secrets_map.get(prop_key) else {
            continue;
        };
        let val = raw_val.trim();
        if val.is_empty() {
            continue;
        }
        let pt = val.as_bytes();
        let mut nonce = nonce_base;
        nonce[0] ^= slot_id;
        nonce[11] ^= slot_id.wrapping_mul(0x5d);

        let mut enc_info = Vec::with_capacity(5 + pkg_bytes.len());
        enc_info.extend_from_slice(b"enc|");
        enc_info.push(slot_id);
        enc_info.extend_from_slice(pkg_bytes);
        let mut enc_key = hkdf_sha256_32(b"sol-slot-enc-v1", &master_key, &enc_info);

        let mut mac_info = Vec::with_capacity(5 + pkg_bytes.len());
        mac_info.extend_from_slice(b"mac|");
        mac_info.push(slot_id);
        mac_info.extend_from_slice(pkg_bytes);
        let mut mac_key = hkdf_sha256_32(b"sol-slot-mac-v1", &master_key, &mac_info);

        let mut aad = Vec::with_capacity(1 + pkg_bytes.len());
        aad.push(slot_id);
        aad.extend_from_slice(pkg_bytes);

        let ct = chacha20_xor(&enc_key, &nonce, 1, pt);

        let mut mac_in = Vec::with_capacity(12 + aad.len() + ct.len() + 16);
        mac_in.extend_from_slice(&nonce);
        mac_in.extend_from_slice(&aad);
        mac_in.extend_from_slice(&ct);
        mac_in.extend_from_slice(&(aad.len() as u64).to_le_bytes());
        mac_in.extend_from_slice(&(ct.len() as u64).to_le_bytes());
        let tag = hmac_sha256(&mac_key, &mac_in);

        zeroize(&mut enc_info);
        zeroize(&mut enc_key);
        zeroize(&mut mac_info);
        zeroize(&mut mac_key);
        zeroize(&mut aad);
        zeroize(&mut mac_in);

        slots.push((slot_id, ct, tag));
    }

    zeroize(&mut pepper);
    zeroize(&mut salt_in);
    zeroize(&mut salt);
    zeroize(&mut master_key);

    Ok(SealedVault {
        rot_seed,
        nonce_base,
        perm,
        share_a,
        share_b,
        share_c,
        share_d,
        slots,
    })
}

fn render_vault_blob_rs(v: &SealedVault) -> String {
    let mut lines = Vec::with_capacity(16 + v.slots.len());
    lines.push("// AUTO-GENERATED OUT-OF-TREE SEALED VAULT — NEVER COMMIT TO GIT".to_string());
    lines.push("pub const HAS_VAULT: bool = true;".to_string());
    lines.push("pub const SEAL_FLAGS: u32 = 1;".to_string());
    lines.push(format!("pub const ROT_SEED: u8 = 0x{:02x};", v.rot_seed));
    lines.push(format!(
        "pub const NONCE_BASE: [u8; 12] = [{}];",
        fmt_bytes(&v.nonce_base)
    ));
    let perm_str = v
        .perm
        .iter()
        .map(|x| x.to_string())
        .collect::<Vec<_>>()
        .join(", ");
    lines.push(format!("pub const PERM: [u8; 32] = [{perm_str}];"));
    lines.push(format!(
        "pub const SHARE_A: [u8; 32] = [{}];",
        fmt_bytes(&v.share_a)
    ));
    lines.push(format!(
        "pub const SHARE_B: [u8; 32] = [{}];",
        fmt_bytes(&v.share_b)
    ));
    lines.push(format!(
        "pub const SHARE_C: [u8; 32] = [{}];",
        fmt_bytes(&v.share_c)
    ));
    lines.push(format!(
        "pub const SHARE_D: [u8; 32] = [{}];",
        fmt_bytes(&v.share_d)
    ));
    lines.push("pub const SLOTS: &[(u8, &[u8], [u8; 32])] = &[".to_string());
    for (slot_id, ct, tag) in &v.slots {
        lines.push(format!(
            "    ({slot_id}u8, &[{}], [{}]),",
            fmt_bytes(ct),
            fmt_bytes(tag)
        ));
    }
    lines.push("];".to_string());
    lines.push(String::new());
    lines.join("\n")
}

fn generate_vault_blob_rs(
    root: &Path,
    dst: &Path,
    secrets_map: &BTreeMap<String, String>,
    package_name: &str,
    cert_sha256_hex: &str,
) -> Result<(), String> {
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("failed to create vault dir {}: {e}", parent.display()))?;
    }
    let clean_hex: String = cert_sha256_hex
        .chars()
        .filter(|&c| c != ':')
        .collect::<String>()
        .trim()
        .to_ascii_lowercase();

    if secrets_map.is_empty() {
        let empty_src = root.join("rust/sol-kernel/src/vault_blob_empty.rs");
        fs::copy(&empty_src, dst).map_err(|e| {
            format!(
                "failed to copy empty vault stub {} -> {}: {e}",
                empty_src.display(),
                dst.display()
            )
        })?;
        println!("[sol-kernel] Vault: empty stub (no sealed build-time secrets)");
        return Ok(());
    }

    if package_name.trim().is_empty() {
        return Err(
            "secrets were provided, but --package-name is empty; refusing to ship empty vault stub"
                .to_string(),
        );
    }
    let cert = decode_hex_32(&clean_hex).ok_or_else(|| {
        format!(
            "secrets were provided, but --cert-sha256 is missing or malformed (expected 64 hex chars, got {} chars); refusing to ship empty vault stub",
            clean_hex.len()
        )
    })?;
    let sealed = seal_vault_entries(secrets_map, package_name, &cert)?;
    let src = render_vault_blob_rs(&sealed);

    // Write securely with 0o600 permissions atomically at creation time
    #[cfg(unix)]
    {
        let mut f = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(dst)
            .map_err(|e| format!("failed to open {} for write: {e}", dst.display()))?;
        f.write_all(src.as_bytes())
            .map_err(|e| format!("failed to write {}: {e}", dst.display()))?;
        fs::set_permissions(dst, fs::Permissions::from_mode(0o600))
            .map_err(|e| format!("failed to chmod 0o600 on {}: {e}", dst.display()))?;
    }
    #[cfg(not(unix))]
    {
        fs::write(dst, src.as_bytes())
            .map_err(|e| format!("failed to write {}: {e}", dst.display()))?;
    }

    println!(
        "[sol-kernel] Vault sealed {} slot(s) for {} (cert={}...)",
        sealed.slots.len(),
        package_name,
        &clean_hex[..12]
    );
    Ok(())
}

// ============================================================================
// CLI Argument Parsing & NDK Cross-Compilation
// ============================================================================

struct CliArgs {
    ndk: PathBuf,
    output: PathBuf,
    vault_file: Option<PathBuf>,
    package_name: String,
    cert_sha256: String,
    edition_tag: String,
}

fn parse_cli(raw_args: &[String]) -> Result<CliArgs, String> {
    let mut ndk: Option<PathBuf> = None;
    let mut output: Option<PathBuf> = None;
    let mut vault_file: Option<PathBuf> = None;
    let mut package_name = String::new();
    let mut cert_sha256 = String::new();
    let mut edition_tag = "default".to_string();

    let mut i = 0usize;
    while i < raw_args.len() {
        let arg = &raw_args[i];
        let (flag, inline_val) = match arg.split_once('=') {
            Some((k, v)) => (k, Some(v)),
            None => (arg.as_str(), None),
        };
        let next_val = |idx: &mut usize| -> Result<String, String> {
            if let Some(v) = inline_val {
                return Ok(v.to_string());
            }
            *idx += 1;
            raw_args
                .get(*idx)
                .cloned()
                .ok_or_else(|| format!("missing value for argument {flag}"))
        };

        match flag {
            "--ndk" => ndk = Some(PathBuf::from(next_val(&mut i)?)),
            "--output" => output = Some(PathBuf::from(next_val(&mut i)?)),
            "--vault-file" => {
                let v = next_val(&mut i)?;
                if !v.trim().is_empty() {
                    vault_file = Some(PathBuf::from(v));
                }
            }
            "--package-name" => package_name = next_val(&mut i)?,
            "--cert-sha256" => cert_sha256 = next_val(&mut i)?,
            "--edition-tag" => edition_tag = next_val(&mut i)?,
            "-h" | "--help" => {
                return Err(
                    "Usage: sol-builder --ndk <DIR> --output <DIR> [--vault-file <FILE>] \
                     [--package-name <PKG>] [--cert-sha256 <HEX>] [--edition-tag <TAG>]"
                        .to_string(),
                );
            }
            other => return Err(format!("unknown argument: {other}")),
        }
        i += 1;
    }

    let ndk = ndk.ok_or_else(|| "missing required argument --ndk".to_string())?;
    let output = output.ok_or_else(|| "missing required argument --output".to_string())?;
    Ok(CliArgs {
        ndk,
        output,
        vault_file,
        package_name,
        cert_sha256,
        edition_tag,
    })
}

fn find_repo_root() -> Result<PathBuf, String> {
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    if let Some(root) = manifest_dir.parent().and_then(Path::parent)
        && root.join("rust/sol-kernel/Cargo.toml").is_file()
    {
        return Ok(root.to_path_buf());
    }
    let cwd = env::current_dir().map_err(|e| format!("failed to read cwd: {e}"))?;
    if cwd.join("rust/sol-kernel/Cargo.toml").is_file() {
        return Ok(cwd);
    }
    Err("could not locate Sol-Next repository root containing rust/sol-kernel/Cargo.toml".into())
}

fn find_cargo_bin() -> PathBuf {
    let bin_name = if cfg!(target_os = "windows") { "cargo.exe" } else { "cargo" };
    if let Ok(c) = env::var("CARGO") {
        let p = PathBuf::from(c.trim());
        if p.is_file() {
            return p;
        }
    }
    if let Ok(path_var) = env::var("PATH") {
        for dir in env::split_paths(&path_var) {
            let cand = dir.join(bin_name);
            if cand.is_file() {
                return cand;
            }
        }
    }
    if let Ok(home) = env::var("HOME") {
        let cand = PathBuf::from(home).join(".cargo/bin").join(bin_name);
        if cand.is_file() {
            return cand;
        }
    }
    PathBuf::from(bin_name)
}

fn ndk_host_tag() -> &'static str {
    if cfg!(target_os = "macos") {
        "darwin-x86_64"
    } else if cfg!(target_os = "linux") {
        "linux-x86_64"
    } else if cfg!(target_os = "windows") {
        "windows-x86_64"
    } else {
        "darwin-x86_64"
    }
}

fn sanitize_edition_tag(tag: &str) -> String {
    let clean: String = tag
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect();
    if clean.is_empty() {
        "default".to_string()
    } else {
        clean
    }
}

fn collect_secrets(
    vault_file: Option<&Path>,
    env_public_deepseek_key: Option<&str>,
) -> Result<BTreeMap<String, String>, String> {
    let mut secrets_map = BTreeMap::new();
    if let Some(vf) = vault_file {
        if !vf.is_file() {
            return Err(format!(
                "explicitly supplied --vault-file does not exist: {}",
                vf.display()
            ));
        }
        secrets_map.extend(parse_properties(vf)?);
    }
    if let Some(ds_key) = env_public_deepseek_key {
        let trimmed = ds_key.trim();
        if !trimmed.is_empty() && !secrets_map.contains_key("main") {
            secrets_map.insert("main".to_string(), trimmed.to_string());
        }
    }
    Ok(secrets_map)
}

fn run() -> Result<(), String> {
    let raw_args: Vec<String> = env::args().skip(1).collect();
    let args = parse_cli(&raw_args)?;

    let root = find_repo_root()?;
    let cargo = find_cargo_bin();
    let tools = args
        .ndk
        .join("toolchains/llvm/prebuilt")
        .join(ndk_host_tag())
        .join("bin");

    let safe_tag = sanitize_edition_tag(&args.edition_tag);
    let target_dir = root.join(format!("build/rust-cargo-{safe_tag}"));
    let vault_blob_path = root.join(format!("build/generated/solVault-{safe_tag}/vault_blob.rs"));

    let env_public_ds = env::var("SOL_PUBLIC_DEEPSEEK_KEY").ok();
    let mut secrets_map = collect_secrets(args.vault_file.as_deref(), env_public_ds.as_deref())?;

    generate_vault_blob_rs(
        &root,
        &vault_blob_path,
        &secrets_map,
        args.package_name.trim(),
        args.cert_sha256.trim(),
    )?;

    // Zeroize in-memory secret copies promptly before invoking subprocesses
    for v in secrets_map.values_mut() {
        let mut bytes = std::mem::take(v).into_bytes();
        zeroize(&mut bytes);
    }
    secrets_map.clear();

    let kernel_manifest = root.join("rust/sol-kernel/Cargo.toml");
    let base_rustflags = env::var("RUSTFLAGS").unwrap_or_default();

    for &(abi, target, linker_prefix) in TARGETS {
        let linker_name = if cfg!(target_os = "windows") {
            format!("{linker_prefix}29-clang.cmd")
        } else {
            format!("{linker_prefix}29-clang")
        };
        let linker = tools.join(linker_name);
        if !linker.is_file() {
            return Err(format!("NDK linker missing: {}", linker.display()));
        }

        let linker_env_key = format!(
            "CARGO_TARGET_{}_LINKER",
            target.to_ascii_uppercase().replace('-', "_")
        );
        let mut rustflags = format!(
            "{base_rustflags} -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
        );
        if abi == "arm64-v8a" {
            // Explicitly enable ARMv8-A 128-bit NEON SIMD vector hardware for zero-copy RGBA frame & grid loops
            rustflags.push_str(" -C target-feature=+neon");
        }

        let status = Command::new(&cargo)
            .args([
                "build",
                "--release",
                "--lib",
                "--target",
                target,
                "--manifest-path",
            ])
            .arg(&kernel_manifest)
            .current_dir(&root)
            .env("CARGO_TARGET_DIR", &target_dir)
            .env("SOL_VAULT_BLOB_RS", &vault_blob_path)
            .env(&linker_env_key, &linker)
            .env("RUSTFLAGS", &rustflags)
            .status()
            .map_err(|e| format!("failed to launch cargo ({}): {e}", cargo.display()))?;

        if !status.success() {
            return Err(format!(
                "cargo build failed for target {target} (exit code {:?})",
                status.code()
            ));
        }

        let src_so = target_dir.join(target).join("release/libsol_kernel.so");
        let dst_so = args.output.join(abi).join("libsol_kernel.so");
        if let Some(parent) = dst_so.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("failed to create output dir {}: {e}", parent.display()))?;
        }
        fs::copy(&src_so, &dst_so).map_err(|e| {
            format!(
                "failed to copy {} -> {}: {e}",
                src_so.display(),
                dst_so.display()
            )
        })?;
        let size = fs::metadata(&dst_so)
            .map(|m| m.len())
            .unwrap_or(0);
        println!("[sol-kernel] Built {abi}: {size} bytes");

        // Also build the 16KB-aligned W^X embedded Termux symlink exec dispatcher (`libsol_t_exec.so`).
        let exec_status = Command::new(&cargo)
            .args([
                "build",
                "--release",
                "--bin",
                "sol_t_exec",
                "--target",
                target,
                "--manifest-path",
            ])
            .arg(&kernel_manifest)
            .current_dir(&root)
            .env("CARGO_TARGET_DIR", &target_dir)
            .env("SOL_VAULT_BLOB_RS", &vault_blob_path)
            .env(&linker_env_key, &linker)
            .env("RUSTFLAGS", &rustflags)
            .status()
            .map_err(|e| format!("failed to launch cargo for sol_t_exec ({}): {e}", cargo.display()))?;
        if !exec_status.success() {
            return Err(format!(
                "cargo build sol_t_exec failed for target {target} (exit code {:?})",
                exec_status.code()
            ));
        }
        let src_exec = target_dir.join(target).join("release/sol_t_exec");
        let dst_exec = args.output.join(abi).join("libsol_t_exec.so");
        fs::copy(&src_exec, &dst_exec).map_err(|e| {
            format!(
                "failed to copy {} -> {}: {e}",
                src_exec.display(),
                dst_exec.display()
            )
        })?;
        let exec_size = fs::metadata(&dst_exec).map(|m| m.len()).unwrap_or(0);
        println!("[sol-termux-exec] Built {abi}: {exec_size} bytes");
    }

    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(msg) => {
            eprintln!("[sol-builder] ERROR: {msg}");
            ExitCode::FAILURE
        }
    }
}

// ============================================================================
// Unit Tests & Cross-Validation Against `rust/sol-kernel/src/key_vault.rs`
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use core::hint::black_box;

    fn to_hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    /// Exact mirror of `rust/sol-kernel/src/key_vault.rs::reconstruct_pepper`
    /// and `unseal_with_identity` to guarantee 100% bit-exact interoperability.
    fn kernel_reconstruct_pepper(v: &SealedVault) -> [u8; 32] {
        let mut out = [0u8; 32];
        let seed = black_box(v.rot_seed);
        for i in 0..32 {
            let idx = black_box(v.perm[i]) as usize & 31;
            let a = black_box(v.share_a[idx]);
            let b = black_box(v.share_b[i]);
            let c = black_box(v.share_c[31 - idx]);
            let d = black_box(v.share_d[i]);
            let mask = seed
                .wrapping_mul((i as u8).wrapping_add(17))
                .rotate_left((i as u32) & 7);
            out[idx] = a ^ b ^ c ^ d ^ mask;
        }
        out
    }

    fn kernel_unseal_with_identity(
        v: &SealedVault,
        pkg_name: &[u8],
        cert_sha256: &[u8; 32],
        slot_id: u8,
    ) -> Option<Vec<u8>> {
        let (_, ct, expected_tag) = v.slots.iter().find(|(id, _, _)| *id == slot_id)?;
        let pepper = kernel_reconstruct_pepper(v);

        let mut salt_in = Vec::with_capacity(20 + pkg_name.len());
        salt_in.extend_from_slice(b"sol-next-vault-v903|");
        salt_in.extend_from_slice(pkg_name);
        let salt = Sha256::digest(&salt_in);
        let master_key = hkdf_sha256_32(&salt, &pepper, cert_sha256);

        let mut nonce = v.nonce_base;
        nonce[0] ^= slot_id;
        nonce[11] ^= slot_id.wrapping_mul(0x5d);

        let mut enc_info = Vec::with_capacity(5 + pkg_name.len());
        enc_info.extend_from_slice(b"enc|");
        enc_info.push(slot_id);
        enc_info.extend_from_slice(pkg_name);
        let enc_key = hkdf_sha256_32(b"sol-slot-enc-v1", &master_key, &enc_info);

        let mut mac_info = Vec::with_capacity(5 + pkg_name.len());
        mac_info.extend_from_slice(b"mac|");
        mac_info.push(slot_id);
        mac_info.extend_from_slice(pkg_name);
        let mac_key = hkdf_sha256_32(b"sol-slot-mac-v1", &master_key, &mac_info);

        let mut aad = Vec::with_capacity(1 + pkg_name.len());
        aad.push(slot_id);
        aad.extend_from_slice(pkg_name);

        let mut mac_input = Vec::with_capacity(12 + aad.len() + ct.len() + 16);
        mac_input.extend_from_slice(&nonce);
        mac_input.extend_from_slice(&aad);
        mac_input.extend_from_slice(ct);
        mac_input.extend_from_slice(&(aad.len() as u64).to_le_bytes());
        mac_input.extend_from_slice(&(ct.len() as u64).to_le_bytes());
        let actual_tag = hmac_sha256(&mac_key, &mac_input);

        let mut diff = 0u8;
        for i in 0..32 {
            diff |= actual_tag[i] ^ expected_tag[i];
        }
        if diff == 0 {
            Some(chacha20_xor(&enc_key, &nonce, 1, ct))
        } else {
            None
        }
    }

    #[test]
    fn crypto_primitives_match_standard_vectors() {
        assert_eq!(
            to_hex(&Sha256::digest(b"abc")),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        let ikm = [0x0bu8; 22];
        let salt = [0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c];
        let info = [0xf0, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9];
        assert_eq!(
            to_hex(&hkdf_sha256_32(&salt, &ikm, &info)),
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
        );
        let key: [u8; 32] = core::array::from_fn(|i| i as u8);
        let nonce: [u8; 12] = [0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x4a, 0x00, 0x00, 0x00, 0x00];
        let pt = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
        let ct = chacha20_xor(&key, &nonce, 1, pt);
        assert_eq!(to_hex(&ct[..16]), "6e2e359a2568f98041ba0728dd0d6981");
        assert_eq!(chacha20_xor(&key, &nonce, 1, &ct), pt);
    }

    #[test]
    fn seal_and_kernel_unseal_all_12_slots_bit_exact() {
        let cert_hex = "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478";
        let cert = decode_hex_32(cert_hex).unwrap();
        let pkg = "ai.sol.next";

        let mut map = BTreeMap::new();
        for &(k, id) in SLOT_MAP {
            map.insert(k.to_string(), format!("synthetic-slot-{id:02}-val-utf8-测试"));
        }

        let sealed = seal_vault_entries(&map, pkg, &cert).expect("seal succeeds");
        assert_eq!(sealed.slots.len(), SLOT_MAP.len());
        assert!(sealed.rot_seed >= 1);

        // Verify perm is a valid bijection of 0..32
        let mut seen = [false; 32];
        for &p in &sealed.perm {
            assert!((p as usize) < 32);
            seen[p as usize] = true;
        }
        assert!(seen.iter().all(|&x| x));

        // Verify every slot unseals bit-exact with real identity
        for &(_, id) in SLOT_MAP {
            let pt = kernel_unseal_with_identity(&sealed, pkg.as_bytes(), &cert, id)
                .expect("unseal must succeed");
            assert_eq!(
                String::from_utf8(pt).unwrap(),
                format!("synthetic-slot-{id:02}-val-utf8-测试")
            );
        }

        // Wrong package name MUST fail MAC
        assert!(kernel_unseal_with_identity(&sealed, b"com.evil.clone", &cert, 0).is_none());

        // 1-bit flipped cert MUST fail MAC
        let mut bad_cert = cert;
        bad_cert[0] ^= 0x01;
        assert!(kernel_unseal_with_identity(&sealed, pkg.as_bytes(), &bad_cert, 0).is_none());

        // 1-bit flipped ciphertext MUST fail MAC
        let mut tampered = sealed;
        tampered.slots[0].1[0] ^= 0x01;
        assert!(kernel_unseal_with_identity(&tampered, pkg.as_bytes(), &cert, 0).is_none());
    }

    #[test]
    fn properties_and_env_fallback_behavior() {
        let props = parse_properties_str(
            "# comment\n! bang\n  main = sk-test-main \nrouter: rt-test-1\nempty=\ncompanionBaseUrl=https://api.example.com/v1\n",
        );
        assert_eq!(props.get("main").map(String::as_str), Some("sk-test-main"));
        assert_eq!(props.get("router").map(String::as_str), Some("rt-test-1"));
        assert_eq!(
            props.get("companionBaseUrl").map(String::as_str),
            Some("https://api.example.com/v1")
        );
        assert!(!props.contains_key("empty"));

        // SOL_PUBLIC_DEEPSEEK_KEY supplies `main` only when not already present
        let fallback = collect_secrets(None, Some("  sk-env-public-test  ")).unwrap();
        assert_eq!(fallback.get("main").map(String::as_str), Some("sk-env-public-test"));

        // Java .properties backslash unescaping (written by java.util.Properties.store())
        let escaped = parse_properties_str(
            "companionBaseUrl=https\\://api.example.com\\:8443/v1\nbackslash=a\\\\b\\=c\nunicode=\\u4e2d\\u6587\n",
        );
        assert_eq!(
            escaped.get("companionBaseUrl").map(String::as_str),
            Some("https://api.example.com:8443/v1")
        );
        assert_eq!(escaped.get("backslash").map(String::as_str), Some("a\\b=c"));
        assert_eq!(escaped.get("unicode").map(String::as_str), Some("中文"));

        // Explicitly supplied missing --vault-file MUST fail closed with Err
        let missing = PathBuf::from("/nonexistent/sol-vault-does-not-exist.properties");
        assert!(collect_secrets(Some(&missing), None).is_err());
    }

    #[test]
    fn fail_closed_when_secrets_present_but_pkg_or_cert_invalid() {
        let root = find_repo_root().unwrap();
        let tmp_dir = env::temp_dir().join(format!("sol-builder-failclosed-{}", std::process::id()));
        let dst = tmp_dir.join("vault_blob.rs");
        let mut map = BTreeMap::new();
        map.insert("main".to_string(), "sk-live-secret".to_string());

        // Blank package name with non-empty secrets MUST fail
        assert!(
            generate_vault_blob_rs(
                &root,
                &dst,
                &map,
                "",
                "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478",
            )
            .is_err()
        );
        // Malformed cert SHA-256 with non-empty secrets MUST fail
        assert!(generate_vault_blob_rs(&root, &dst, &map, "ai.sol.next", "not-a-sha256").is_err());
        let _ = fs::remove_dir_all(&tmp_dir);
    }

    #[test]
    fn generated_vault_blob_file_has_0600_mode_and_valid_rust_syntax() {
        let root = find_repo_root().unwrap();
        let tmp_dir = env::temp_dir().join(format!("sol-builder-test-{}", std::process::id()));
        let dst = tmp_dir.join("vault_blob.rs");
        let mut map = BTreeMap::new();
        map.insert("main".to_string(), "sk-cross-check-synthetic-99887766".to_string());
        map.insert("router".to_string(), "rt-cross-check-112233".to_string());

        generate_vault_blob_rs(
            &root,
            &dst,
            &map,
            "ai.sol.next",
            "D7:A6:FE:D0:FF:42:84:3A:20:32:99:44:F2:B1:74:10:60:04:86:10:54:6D:F6:CF:2A:D8:17:9C:FE:33:54:78",
        )
        .expect("generate vault blob");

        let content = fs::read_to_string(&dst).unwrap();
        assert!(content.contains("pub const HAS_VAULT: bool = true;"));
        assert!(content.contains("(0u8, &["));
        assert!(content.contains("(1u8, &["));
        // Verify no plaintext secret ever leaks into vault_blob.rs
        assert!(!content.contains("sk-cross-check-synthetic-99887766"));
        assert!(!content.contains("rt-cross-check-112233"));

        #[cfg(unix)]
        {
            let mode = fs::metadata(&dst).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600, "vault_blob.rs must be chmod 0o600");
        }

        // Test empty fallback
        let empty_dst = tmp_dir.join("vault_empty.rs");
        generate_vault_blob_rs(&root, &empty_dst, &BTreeMap::new(), "ai.sol.next", "")
            .expect("empty vault");
        let empty_content = fs::read_to_string(&empty_dst).unwrap();
        assert!(empty_content.contains("pub const HAS_VAULT: bool = false;"));

        let _ = fs::remove_dir_all(&tmp_dir);
    }

    #[test]
    fn cli_parser_handles_all_flags() {
        let args: Vec<String> = [
            "--ndk", "/opt/ndk",
            "--output=/tmp/out",
            "--vault-file", "/tmp/vault.props",
            "--package-name", "ai.sol.next",
            "--cert-sha256", "abcd",
            "--edition-tag", "public",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        let parsed = parse_cli(&args).unwrap();
        assert_eq!(parsed.ndk, PathBuf::from("/opt/ndk"));
        assert_eq!(parsed.output, PathBuf::from("/tmp/out"));
        assert_eq!(parsed.vault_file, Some(PathBuf::from("/tmp/vault.props")));
        assert_eq!(parsed.package_name, "ai.sol.next");
        assert_eq!(parsed.cert_sha256, "abcd");
        assert_eq!(parsed.edition_tag, "public");
    }

    #[test]
    fn cross_seal_unseals_with_real_sol_kernel_key_vault() {
        let root = find_repo_root().unwrap();
        let tmp_dir = env::temp_dir().join(format!(
            "sol-builder-cross-seal-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&tmp_dir);
        fs::create_dir_all(&tmp_dir).unwrap();

        let blob_path = tmp_dir.join("vault_blob.rs");
        let target_dir = tmp_dir.join("target");
        let mut map = BTreeMap::new();
        map.insert("main".to_string(), "sk-cross-check-synthetic-99887766".to_string());
        map.insert("router".to_string(), "rt-cross-check-112233".to_string());

        generate_vault_blob_rs(
            &root,
            &blob_path,
            &map,
            "ai.sol.next",
            "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478",
        )
        .expect("seal blob for sol-kernel cross-check");

        let cargo = find_cargo_bin();
        let output = Command::new(&cargo)
            .args([
                "test",
                "--release",
                "--manifest-path",
            ])
            .arg(root.join("rust/sol-kernel/Cargo.toml"))
            .args([
                "key_vault::tests::sealed_blob_and_real_apk_v2v3_cert_extraction_work_when_present",
                "--",
                "--nocapture",
            ])
            .current_dir(&root)
            .env("CARGO_TARGET_DIR", &target_dir)
            .env("SOL_VAULT_BLOB_RS", &blob_path)
            .env("SOL_TEST_EXPECT_CROSS_SEAL", "1")
            .output()
            .expect("invoke cargo test on sol-kernel");

        let _ = fs::remove_dir_all(&tmp_dir);
        assert!(
            output.status.success(),
            "real sol-kernel key_vault.rs cross-unseal failed:\nstdout:\n{}\nstderr:\n{}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }
}
