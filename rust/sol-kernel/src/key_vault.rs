// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol Next v9.0.3 — Native Rust Encrypted Credential Vault (`libsol_kernel.so`).
//!
//! Security architecture (zero plaintext keys in Git, DEX, resources, assets, or `.rodata`):
//!  1. Build-time sealing (`rust/sol-builder`) encrypts credentials into an out-of-tree
//!     gitignored `vault_blob.rs` using ChaCha20 (RFC 8439) + Encrypt-then-MAC HMAC-SHA256 (256-bit
//!     authentication tag) with HKDF-SHA256 (RFC 5869) key derivation.
//!  2. White-box sharded pepper: the 256-bit build pepper is split across 4 non-contiguous masked
//!     byte shares + affine byte permutation reconstructed only via `black_box` / volatile ops.
//!  3. Cryptographic APK identity binding (no `if (sig == expected)` branch to NOP out!):
//!     the runtime process package name (read directly from Linux `/proc/self/cmdline`) AND the
//!     APK's X.509 signing certificate SHA-256 (parsed directly from `base.apk`'s APK Signature
//!     Scheme v2/v3 block mapped in `/proc/self/maps`) are fed directly as cryptographic salt/info
//!     into HKDF-SHA256. Any repackaging, re-signing, or package rename causes MAC failure.
//!  4. Runtime anti-tamper / anti-debug / anti-instrumentation guards:
//!     - Rejects active ptrace debuggers (`/proc/self/status` `TracerPid != 0`)
//!     - Rejects debuggable release builds (`FLAG_DEBUGGABLE`)
//!     - Scans `/proc/self/maps` and `/proc/self/task/*/comm` for Frida/Xposed/LSPosed/Substrate
//!  5. Volatile memory zeroization (`write_volatile` + `SeqCst` fence) on all key & plaintext buffers.

use core::hint::black_box;
use core::ptr::write_volatile;
use core::sync::atomic::{Ordering, compiler_fence};

pub const SLOT_DEEPSEEK_MAIN: u8 = 0;
pub const SLOT_ROUTER_TOKEN: u8 = 1;
pub const SLOT_VOICE_APP_ID: u8 = 2;
pub const SLOT_VOICE_ACCESS_KEY: u8 = 3;
pub const SLOT_DECISION_KEY: u8 = 4;
pub const SLOT_COMPANION_BASE_URL: u8 = 5;
pub const SLOT_COMPANION_MODEL: u8 = 6;
pub const SLOT_COMPANION_API_KEY: u8 = 7;
pub const SLOT_BRAVE_API_KEY: u8 = 8;
pub const SLOT_MULTIMODAL_BASE_URL: u8 = 9;
pub const SLOT_MULTIMODAL_MODEL: u8 = 10;
pub const SLOT_MULTIMODAL_API_KEY: u8 = 11;

#[allow(dead_code)]
mod blob {
    include!(concat!(env!("OUT_DIR"), "/vault_blob.rs"));
}

/// Secure volatile zeroization immune to dead-store elimination.
#[inline(never)]
pub fn zeroize(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        unsafe {
            write_volatile(b as *mut u8, 0);
        }
    }
    compiler_fence(Ordering::SeqCst);
}

#[inline(never)]
fn ct_eq_32(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff: u8 = 0;
    for i in 0..32 {
        diff |= black_box(a[i]) ^ black_box(b[i]);
    }
    black_box(diff) == 0
}

// ============================================================================
// Pure Rust FIPS 180-4 SHA-256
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

pub struct Sha256 {
    state: [u32; 8],
    buf: [u8; 64],
    buf_len: usize,
    total_len: u64,
}

impl Sha256 {
    pub fn new() -> Self {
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
            let t1 = h.wrapping_add(s1).wrapping_add(ch).wrapping_add(SHA256_K[i]).wrapping_add(w[i]);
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

    pub fn update(&mut self, data: &[u8]) {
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

    pub fn finalize(mut self) -> [u8; 32] {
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

    pub fn digest(data: &[u8]) -> [u8; 32] {
        let mut h = Self::new();
        h.update(data);
        h.finalize()
    }
}

pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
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
    let inner_hash = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(&opad);
    outer.update(&inner_hash);
    let out = outer.finalize();
    zeroize(&mut k_block);
    zeroize(&mut ipad);
    zeroize(&mut opad);
    out
}

pub fn hkdf_sha256_32(salt: &[u8], ikm: &[u8], info: &[u8]) -> [u8; 32] {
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

pub fn chacha20_xor(key: &[u8; 32], nonce: &[u8; 12], counter: u32, input: &[u8]) -> Vec<u8> {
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

pub fn aead_compute_tag(
    mac_key: &[u8; 32],
    nonce: &[u8; 12],
    aad: &[u8],
    ciphertext: &[u8],
) -> [u8; 32] {
    let mut mac_input = Vec::with_capacity(12 + aad.len() + ciphertext.len() + 16);
    mac_input.extend_from_slice(nonce);
    mac_input.extend_from_slice(aad);
    mac_input.extend_from_slice(ciphertext);
    mac_input.extend_from_slice(&(aad.len() as u64).to_le_bytes());
    mac_input.extend_from_slice(&(ciphertext.len() as u64).to_le_bytes());
    let tag = hmac_sha256(mac_key, &mac_input);
    zeroize(&mut mac_input);
    tag
}

pub fn aead_open(
    master_key: &[u8; 32],
    nonce_base: &[u8; 12],
    slot_id: u8,
    pkg_name: &[u8],
    ciphertext: &[u8],
    expected_tag: &[u8; 32],
) -> Option<Vec<u8>> {
    let mut nonce = *nonce_base;
    nonce[0] ^= slot_id;
    nonce[11] ^= slot_id.wrapping_mul(0x5d);

    let mut enc_info = Vec::with_capacity(5 + pkg_name.len());
    enc_info.extend_from_slice(b"enc|");
    enc_info.push(slot_id);
    enc_info.extend_from_slice(pkg_name);
    let mut enc_key = hkdf_sha256_32(b"sol-slot-enc-v1", master_key, &enc_info);

    let mut mac_info = Vec::with_capacity(5 + pkg_name.len());
    mac_info.extend_from_slice(b"mac|");
    mac_info.push(slot_id);
    mac_info.extend_from_slice(pkg_name);
    let mut mac_key = hkdf_sha256_32(b"sol-slot-mac-v1", master_key, &mac_info);

    let mut aad = Vec::with_capacity(1 + pkg_name.len());
    aad.push(slot_id);
    aad.extend_from_slice(pkg_name);

    let actual_tag = aead_compute_tag(&mac_key, &nonce, &aad, ciphertext);
    let ok = ct_eq_32(&actual_tag, expected_tag);
    let plain = if ok {
        Some(chacha20_xor(&enc_key, &nonce, 1, ciphertext))
    } else {
        None
    };

    zeroize(&mut enc_key);
    zeroize(&mut mac_key);
    zeroize(&mut enc_info);
    zeroize(&mut mac_info);
    zeroize(&mut aad);
    plain
}

// ============================================================================
// Direct APK Signature Scheme v2 / v3 Certificate SHA-256 Extractor (No Java!)
// ============================================================================

/// Extracts the primary signing certificate's SHA-256 digest directly from an APK file's
/// APK Signature Scheme v2 (`0x7109871a`) or v3 (`0xf05368c0`) signing block.
pub fn extract_apk_signing_cert_sha256(apk_path: &str) -> Option<[u8; 32]> {
    use std::fs::File;
    use std::io::{Read, Seek, SeekFrom};

    let mut f = File::open(apk_path).ok()?;
    let file_len = f.metadata().ok()?.len();
    if file_len < 64 {
        return None;
    }

    // 1. Locate ZIP End of Central Directory (EOCD) magic 0x06054b50 in last 66 KiB.
    let tail_len = file_len.min(65536 + 22) as usize;
    f.seek(SeekFrom::Start(file_len - tail_len as u64)).ok()?;
    let mut tail = vec![0u8; tail_len];
    f.read_exact(&mut tail).ok()?;

    let mut eocd_pos: Option<usize> = None;
    if tail_len >= 22 {
        for i in (0..=tail_len - 22).rev() {
            if tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06
            {
                let comment_len = u16::from_le_bytes([tail[i + 20], tail[i + 21]]) as usize;
                if i + 22 + comment_len == tail_len {
                    eocd_pos = Some(i);
                    break;
                }
            }
        }
    }
    let eocd = eocd_pos?;
    let cd_offset = u32::from_le_bytes([
        tail[eocd + 16],
        tail[eocd + 17],
        tail[eocd + 18],
        tail[eocd + 19],
    ]) as u64;
    if cd_offset < 32 || cd_offset > file_len {
        return None;
    }

    // 2. Verify "APK Sig Block 42" footer immediately preceding Central Directory.
    f.seek(SeekFrom::Start(cd_offset - 24)).ok()?;
    let mut footer = [0u8; 24];
    f.read_exact(&mut footer).ok()?;
    if &footer[8..24] != b"APK Sig Block 42" {
        return None;
    }
    let block_size_of_block = u64::from_le_bytes(footer[0..8].try_into().ok()?);
    if block_size_of_block < 24 || block_size_of_block > 16 * 1024 * 1024 {
        return None;
    }
    let total_block_size = block_size_of_block.checked_add(8)?;
    if total_block_size > cd_offset {
        return None;
    }
    let block_start = cd_offset - total_block_size;

    let total_block_usize = usize::try_from(total_block_size).ok()?;
    f.seek(SeekFrom::Start(block_start)).ok()?;
    let mut block = vec![0u8; total_block_usize];
    f.read_exact(&mut block).ok()?;
    let leading_size = u64::from_le_bytes(block[0..8].try_into().ok()?);
    if leading_size != block_size_of_block {
        return None;
    }

    // 3. Scan ID-value pairs for v2 (0x7109871a) or v3 (0xf05368c0).
    let pairs_end = block.len().checked_sub(24)?;
    let mut pos = 8usize;
    let mut v2_cert: Option<[u8; 32]> = None;
    let mut v3_cert: Option<[u8; 32]> = None;

    while pairs_end.saturating_sub(pos) >= 12 {
        let pair_len_u64 = u64::from_le_bytes(block[pos..pos + 8].try_into().ok()?);
        let Ok(pair_len) = usize::try_from(pair_len_u64) else {
            break;
        };
        let Some(val_start) = pos.checked_add(8) else {
            break;
        };
        let Some(pair_end) = val_start.checked_add(pair_len) else {
            break;
        };
        if pair_len < 4 || pair_end > pairs_end {
            break;
        }
        let id = u32::from_le_bytes(block[val_start..val_start + 4].try_into().ok()?);
        let value = &block[val_start + 4..pair_end];
        pos = pair_end;

        if id == 0x7109871a && v2_cert.is_none() {
            v2_cert = parse_first_signer_cert_sha256(value);
        } else if id == 0xf05368c0 && v3_cert.is_none() {
            v3_cert = parse_first_signer_cert_sha256(value);
        }
    }
    v3_cert.or(v2_cert)
}

fn read_u32_slice<'a>(buf: &'a [u8], pos: &mut usize) -> Option<&'a [u8]> {
    let header_end = (*pos).checked_add(4)?;
    if header_end > buf.len() {
        return None;
    }
    let len_u32 = u32::from_le_bytes([buf[*pos], buf[*pos + 1], buf[*pos + 2], buf[*pos + 3]]);
    let len = usize::try_from(len_u32).ok()?;
    let data_end = header_end.checked_add(len)?;
    if data_end > buf.len() {
        return None;
    }
    let slice = &buf[header_end..data_end];
    *pos = data_end;
    Some(slice)
}

fn parse_first_signer_cert_sha256(scheme_value: &[u8]) -> Option<[u8; 32]> {
    // Scheme block layout (identical prefix for v2 & v3):
    //   uint32-prefixed signers -> signer[0]:
    //     uint32-prefixed signed_data:
    //       uint32-prefixed digests (skip)
    //       uint32-prefixed certificates -> cert[0]:
    //         uint32-prefixed X.509 DER bytes
    let mut p0 = 0usize;
    let signers = read_u32_slice(scheme_value, &mut p0)?;
    let mut p1 = 0usize;
    let first_signer = read_u32_slice(signers, &mut p1)?;
    let mut p2 = 0usize;
    let signed_data = read_u32_slice(first_signer, &mut p2)?;
    let mut p3 = 0usize;
    let _digests = read_u32_slice(signed_data, &mut p3)?;
    let certs = read_u32_slice(signed_data, &mut p3)?;
    let mut p4 = 0usize;
    let first_cert_der = read_u32_slice(certs, &mut p4)?;
    if first_cert_der.is_empty() {
        return None;
    }
    Some(Sha256::digest(first_cert_der))
}

// ============================================================================
// Runtime Anti-Debug / Anti-Frida / Anti-Xposed Integrity Guards (Android)
// ============================================================================

#[cfg(target_os = "android")]
fn read_proc_package_name() -> Option<String> {
    let raw = std::fs::read("/proc/self/cmdline").ok()?;
    let end = raw.iter().position(|&b| b == 0).unwrap_or(raw.len());
    let full = core::str::from_utf8(&raw[..end]).ok()?.trim();
    if full.is_empty() {
        return None;
    }
    let pkg = full.split(':').next().unwrap_or(full).trim();
    if pkg.is_empty() { None } else { Some(pkg.to_string()) }
}

#[cfg(target_os = "android")]
fn is_tracer_attached() -> bool {
    // Fail-closed: if procfs status cannot be read or TracerPid is missing/unparseable,
    // treat process as traced/tampered.
    let Ok(status) = std::fs::read_to_string("/proc/self/status") else {
        return true;
    };
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("TracerPid:") {
            return match rest.trim().parse::<i32>() {
                Ok(pid) => pid != 0,
                Err(_) => true,
            };
        }
    }
    true
}

#[cfg(any(target_os = "android", test))]
fn is_suspicious_thread_comm(comm: &str) -> bool {
    let c = comm.trim().to_ascii_lowercase();
    c == "gum-js-loop"
        || c == "linjector"
        || c == "pool-frida"
        || c.starts_with("frida")
        || c.contains("frida-")
}

#[cfg(any(target_os = "android", test))]
fn select_mapped_apk_from_maps(maps: &str, pkg: &str) -> (bool, Option<String>) {
    let mut tampered = false;
    let mut base_apk: Option<String> = None;
    let mut split_apk: Option<String> = None;

    let pkg_dash = format!("/{pkg}-");
    let pkg_slash = format!("/{pkg}/");

    for line in maps.lines() {
        let lower = line.to_ascii_lowercase();
        if lower.contains("frida-agent")
            || lower.contains("frida-gadget")
            || lower.contains("libfrida")
            || lower.contains("gum-js-loop")
            || lower.contains("liblsposed")
            || lower.contains("libxposed")
            || lower.contains("edxposed")
            || lower.contains("libsubstrate")
            || lower.contains("libdobby")
        {
            tampered = true;
        }
        if base_apk.is_none()
            && !pkg.is_empty()
            && let Some(path_idx) = line.find('/')
        {
            let p = line[path_idx..].trim();
            if p.ends_with(".apk")
                && (p.starts_with("/data/app/") || p.starts_with("/mnt/asec/"))
                && (p.contains(&pkg_dash) || p.contains(&pkg_slash))
            {
                if p.ends_with("/base.apk") {
                    base_apk = Some(p.to_string());
                } else if split_apk.is_none() {
                    split_apk = Some(p.to_string());
                }
            }
        }
    }

    (tampered, base_apk.or(split_apk))
}

#[cfg(target_os = "android")]
fn detect_runtime_instrumentation(pkg: &str) -> (bool, Option<String>) {
    // Fail-closed: if /proc/self/maps cannot be read, treat as tampered.
    let Ok(maps) = std::fs::read_to_string("/proc/self/maps") else {
        return (true, None);
    };
    let (mut tampered, apk_path) = select_mapped_apk_from_maps(&maps, pkg);

    if !tampered {
        match std::fs::read_dir("/proc/self/task") {
            Ok(entries) => {
                for ent in entries.flatten() {
                    let comm_path = ent.path().join("comm");
                    if let Ok(comm) = std::fs::read_to_string(comm_path)
                        && is_suspicious_thread_comm(&comm)
                    {
                        tampered = true;
                        break;
                    }
                }
            }
            Err(_) => {
                // Fail-closed if /proc/self/task cannot be enumerated.
                tampered = true;
            }
        }
    }

    (tampered, apk_path)
}

#[inline(never)]
fn reconstruct_pepper() -> [u8; 32] {
    let mut out = [0u8; 32];
    let seed = black_box(blob::ROT_SEED);
    for i in 0..32 {
        let idx = black_box(blob::PERM[i]) as usize & 31;
        let a = black_box(blob::SHARE_A[idx]);
        let b = black_box(blob::SHARE_B[i]);
        let c = black_box(blob::SHARE_C[31 - idx]);
        let d = black_box(blob::SHARE_D[i]);
        let mask = seed.wrapping_mul((i as u8).wrapping_add(17)).rotate_left((i as u32) & 7);
        out[idx] = a ^ b ^ c ^ d ^ mask;
    }
    out
}

pub fn has_sealed_vault() -> bool {
    blob::HAS_VAULT && !blob::SLOTS.is_empty()
}

/// Core unsealing routine (pure + deterministic given runtime identity).
pub fn unseal_with_identity(
    pkg_name: &[u8],
    cert_sha256: &[u8; 32],
    slot_id: u8,
) -> Option<Vec<u8>> {
    if !blob::HAS_VAULT {
        return None;
    }
    let (_, ct, tag) = blob::SLOTS.iter().find(|(id, _, _)| *id == slot_id)?;
    let mut pepper = reconstruct_pepper();

    let mut salt_in = Vec::with_capacity(16 + pkg_name.len());
    salt_in.extend_from_slice(b"sol-next-vault-v903|");
    salt_in.extend_from_slice(pkg_name);
    let mut salt = Sha256::digest(&salt_in);
    let mut master_key = hkdf_sha256_32(&salt, &pepper, cert_sha256);

    let plain = aead_open(&master_key, &blob::NONCE_BASE, slot_id, pkg_name, ct, tag);

    zeroize(&mut pepper);
    zeroize(&mut salt_in);
    zeroize(&mut salt);
    zeroize(&mut master_key);
    plain
}

/// Fail-closed APK certificate verification helper:
/// requires BOTH a mapped APK path from procfs AND a valid APK Signature Scheme v2/v3
/// certificate extracted directly from disk matching `jni_cert` in constant time.
/// NEVER falls back to trusting the caller-supplied Java `jni_cert`!
#[cfg(any(target_os = "android", test))]
fn verify_apk_disk_cert_fail_closed<F>(
    mapped_apk: Option<&str>,
    jni_cert: &[u8; 32],
    extract_fn: F,
) -> Option<[u8; 32]>
where
    F: FnOnce(&str) -> Option<[u8; 32]>,
{
    let apk_path = mapped_apk?;
    let mut disk_cert = extract_fn(apk_path)?;
    if !ct_eq_32(&disk_cert, jni_cert) {
        zeroize(&mut disk_cert);
        return None;
    }
    Some(disk_cert)
}

/// Android runtime entry point: performs independent procfs + APK Sig Block v2/v3 verification,
/// anti-debugger & anti-Frida checks, then unseals the requested slot (strictly FAIL-CLOSED).
#[cfg(target_os = "android")]
pub fn unseal_android_slot(
    jni_pkg: &[u8],
    jni_cert_sha256: &[u8],
    is_debuggable: bool,
    slot_id: u8,
) -> Option<Vec<u8>> {
    if !blob::HAS_VAULT || jni_cert_sha256.len() != 32 {
        return None;
    }
    if is_debuggable || is_tracer_attached() {
        return None;
    }

    // Independently obtain real running package name from kernel procfs.
    let proc_pkg = read_proc_package_name()?;
    if proc_pkg.as_bytes() != jni_pkg {
        return None;
    }

    // Check for Frida/Xposed/LSPosed instrumentation and locate live mapped base.apk.
    let (tampered, mapped_apk) = detect_runtime_instrumentation(&proc_pkg);
    if tampered {
        return None;
    }

    let mut jni_cert = [0u8; 32];
    jni_cert.copy_from_slice(jni_cert_sha256);

    // Fail-closed: MUST locate live mapped APK and extract its v2/v3 signing cert directly
    // from disk, matching `jni_cert` in constant time. NEVER fall back to trusting `jni_cert`!
    let Some(mut effective_cert) = verify_apk_disk_cert_fail_closed(
        mapped_apk.as_deref(),
        &jni_cert,
        extract_apk_signing_cert_sha256,
    ) else {
        zeroize(&mut jni_cert);
        return None;
    };

    let out = unseal_with_identity(proc_pkg.as_bytes(), &effective_cert, slot_id);
    zeroize(&mut effective_cert);
    zeroize(&mut jni_cert);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{:02x}", b)).collect()
    }

    #[test]
    fn sha256_matches_nist_vectors() {
        assert_eq!(
            hex(&Sha256::digest(b"")),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            hex(&Sha256::digest(b"abc")),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            hex(&Sha256::digest(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn hkdf_matches_rfc5869_case1() {
        let ikm = [0x0bu8; 22];
        let salt = [0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c];
        let info = [0xf0, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9];
        let okm = hkdf_sha256_32(&salt, &ikm, &info);
        assert_eq!(
            hex(&okm),
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
        );
    }

    #[test]
    fn chacha20_matches_rfc8439_section_2_4_2() {
        let key: [u8; 32] = core::array::from_fn(|i| i as u8);
        let nonce: [u8; 12] = [0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x4a, 0x00, 0x00, 0x00, 0x00];
        let pt = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
        let ct = chacha20_xor(&key, &nonce, 1, pt);
        assert_eq!(
            hex(&ct[..16]),
            "6e2e359a2568f98041ba0728dd0d6981"
        );
        let back = chacha20_xor(&key, &nonce, 1, &ct);
        assert_eq!(back, pt);
    }

    #[test]
    fn aead_roundtrip_and_tamper_rejection() {
        let master = Sha256::digest(b"test-master-key");
        let nonce_base = [1u8, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];
        let pkg = b"ai.sol.next";
        let slot = 0u8;
        let secret = b"sk-unit-test-secret-0123456789abcdef";

        let mut nonce = nonce_base;
        nonce[0] ^= slot;
        nonce[11] ^= slot.wrapping_mul(0x5d);

        let mut enc_info = Vec::new();
        enc_info.extend_from_slice(b"enc|");
        enc_info.push(slot);
        enc_info.extend_from_slice(pkg);
        let enc_key = hkdf_sha256_32(b"sol-slot-enc-v1", &master, &enc_info);

        let mut mac_info = Vec::new();
        mac_info.extend_from_slice(b"mac|");
        mac_info.push(slot);
        mac_info.extend_from_slice(pkg);
        let mac_key = hkdf_sha256_32(b"sol-slot-mac-v1", &master, &mac_info);

        let mut aad = vec![slot];
        aad.extend_from_slice(pkg);

        let ct = chacha20_xor(&enc_key, &nonce, 1, secret);
        let tag = aead_compute_tag(&mac_key, &nonce, &aad, &ct);

        // Valid open succeeds
        let opened = aead_open(&master, &nonce_base, slot, pkg, &ct, &tag).expect("open ok");
        assert_eq!(opened, secret);

        // Wrong package name fails MAC
        assert!(aead_open(&master, &nonce_base, slot, b"com.evil.clone", &ct, &tag).is_none());

        // Wrong cert/master key fails MAC
        let wrong_master = Sha256::digest(b"attacker-resigned-cert");
        assert!(aead_open(&wrong_master, &nonce_base, slot, pkg, &ct, &tag).is_none());

        // Flipped ciphertext bit fails MAC
        let mut tampered_ct = ct.clone();
        tampered_ct[0] ^= 0x01;
        assert!(aead_open(&master, &nonce_base, slot, pkg, &tampered_ct, &tag).is_none());
    }

    #[test]
    fn sealed_blob_and_real_apk_v2v3_cert_extraction_work_when_present() {
        // 1. If compiled with SOL_VAULT_BLOB_RS test fixture, verify exact Python -> Rust unseal!
        if std::env::var("SOL_TEST_EXPECT_CROSS_SEAL").ok().as_deref() == Some("1") {
            assert!(has_sealed_vault());
            let mut cert = [0u8; 32];
            let hex_cert = "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478";
            for i in 0..32 {
                cert[i] = u8::from_str_radix(&hex_cert[i * 2..i * 2 + 2], 16).unwrap();
            }
            let main_key = unseal_with_identity(b"ai.sol.next", &cert, SLOT_DEEPSEEK_MAIN)
                .expect("Python->Rust SLOT_DEEPSEEK_MAIN unseal must succeed");
            assert_eq!(main_key, b"sk-cross-check-synthetic-99887766");
            let router_key = unseal_with_identity(b"ai.sol.next", &cert, SLOT_ROUTER_TOKEN)
                .expect("Python->Rust SLOT_ROUTER_TOKEN unseal must succeed");
            assert_eq!(router_key, b"rt-cross-check-112233");

            // Wrong package name MUST fail
            assert!(unseal_with_identity(b"com.repackaged.app", &cert, SLOT_DEEPSEEK_MAIN).is_none());

            // 1-bit flipped signing cert MUST fail
            let mut bad_cert = cert;
            bad_cert[0] ^= 0x01;
            assert!(unseal_with_identity(b"ai.sol.next", &bad_cert, SLOT_DEEPSEEK_MAIN).is_none());
        }

        // 2. If a real signed APK path is supplied via env, verify APK Sig Block v2/v3 parser!
        if let Ok(apk_path) = std::env::var("SOL_TEST_REAL_APK") {
            let extracted = extract_apk_signing_cert_sha256(&apk_path)
                .expect("APK Sig Block v2/v3 extraction must succeed on real signed release APK");
            assert_eq!(
                hex(&extracted),
                "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478"
            );
        }
    }

    #[test]
    fn apk_cert_verification_fails_closed_when_apk_missing_or_unextractable() {
        let jni_cert = Sha256::digest(b"legit-cert");
        // Missing mapped APK path MUST fail closed (never fall back to jni_cert)
        assert!(verify_apk_disk_cert_fail_closed(None, &jni_cert, |_| Some(jni_cert)).is_none());
        // Failed v2/v3 extraction (e.g. v1-only / stripped sig block) MUST fail closed
        assert!(
            verify_apk_disk_cert_fail_closed(Some("/data/app/base.apk"), &jni_cert, |_| None)
                .is_none()
        );
        // Mismatched disk cert vs Java jni_cert MUST fail closed
        let mut forged = jni_cert;
        forged[31] ^= 0x01;
        assert!(
            verify_apk_disk_cert_fail_closed(Some("/data/app/base.apk"), &jni_cert, |_| Some(forged))
                .is_none()
        );
        // Matching disk cert succeeds
        assert_eq!(
            verify_apk_disk_cert_fail_closed(Some("/data/app/base.apk"), &jni_cert, |_| {
                Some(jni_cert)
            }),
            Some(jni_cert)
        );
    }

    #[test]
    fn read_u32_slice_handles_overflow_lengths_without_panicking() {
        let malicious = [0xFFu8, 0xFF, 0xFF, 0xFF, 0x01, 0x02, 0x03, 0x04];
        let mut pos = 0usize;
        assert!(read_u32_slice(&malicious, &mut pos).is_none());
        let mut high_pos = usize::MAX - 2;
        assert!(read_u32_slice(&malicious, &mut high_pos).is_none());
    }

    #[test]
    fn maps_apk_selection_requires_delimiter_prefers_base_apk_and_ignores_gmain() {
        // P1-23: Lookalike package `ai.sol.next.evil` must NOT match `ai.sol.next`,
        // and `/base.apk` must win over earlier split APKs!
        let maps = "\
70000000-70010000 r--p 00000000 fd:00 101 /data/app/~~aaa==/ai.sol.next.evil-xyz==/base.apk\n\
70020000-70030000 r--p 00000000 fd:00 102 /data/app/~~bbb==/ai.sol.next-abc==/split_config.arm64_v8a.apk\n\
70040000-70050000 r--p 00000000 fd:00 103 /data/app/~~bbb==/ai.sol.next-abc==/base.apk\n";
        let (tampered, apk) = select_mapped_apk_from_maps(maps, "ai.sol.next");
        assert!(!tampered);
        assert_eq!(
            apk.as_deref(),
            Some("/data/app/~~bbb==/ai.sol.next-abc==/base.apk")
        );

        // Only lookalike package present -> must return None!
        let maps_spoof = "70000000-70010000 r--p 00000000 fd:00 101 /data/app/~~aaa==/ai.sol.next.evil-xyz==/base.apk\n";
        let (_, apk_spoof) = select_mapped_apk_from_maps(maps_spoof, "ai.sol.next");
        assert!(apk_spoof.is_none());

        // P1-23: Benign GLib/WebView `gmain` thread MUST NOT trigger false tamper; Frida threads DO!
        assert!(!is_suspicious_thread_comm("gmain"));
        assert!(!is_suspicious_thread_comm("RenderThread"));
        assert!(is_suspicious_thread_comm("gum-js-loop"));
        assert!(is_suspicious_thread_comm("frida"));
        assert!(is_suspicious_thread_comm("frida-agent"));
        assert!(is_suspicious_thread_comm("linjector"));
        assert!(is_suspicious_thread_comm("pool-frida"));
    }
}
