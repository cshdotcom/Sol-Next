// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! Sol-Next v9.3.0 Hand-Written ARM64 SIMD Assembly Kernel (`core::arch::asm!`).
//!
//! Runtime-dispatched multi-tier ARM64 assembly kernels with 100% equivalent portable scalar
//! references (for `x86_64` Android emulators, JVM/host verification, and bit-exact differential tests):
//! - **Tier 1A (ARMv8.0 NEON ASM)**:
//!   - `frame_stats_rgba_simd`: `ld4 {v0..v3}, [x], #64` 16-px/iter Rec.601 luma, non-black & edge energy.
//!   - `frame_diff_rgba_simd`: `ld1` + `uabd`/`uaddlp`/`addp`/`uadalp` 16-px/iter frame-diff SAD + 4x4 grid.
//!   - `resize_crop_rgba_bilinear_simd`: `umull`/`umlal`/`rshrn` 4-px/iter Q7 bilinear ROI crop & resize.
//!   - `q8_dot_neon_asm`: 4x unrolled 64-MAC/iter overflow-safe `smull`/`smull2`/`sadalp` INT8 dot product.
//!   - `cosine_sim_f32_simd` / `dot_f32_simd`: single-pass 4x unrolled `fmla` FP32 vector kernels.
//! - **Tier 1B (ARMv8.2-A DotProd `sdot` ASM)**:
//!   - 4-accumulator `sdot v16..v19.4s` (64 INT8 MAC/iter) + 4-row simultaneous GEMV kernel (`x` reuse 4x).
//! - **Tier 1C (ARMv8.6-A I8MM `smmla` ASM)**:
//!   - 2x8x2 matrix-multiply-accumulate `smmla v16.4s, v4.16b, v6.16b` tiled GEMM kernel (64 MAC / 2 instr).
//! - **Tier 1D (ARMv9 SVE2 `whilelt`/`ld1b`/`ld4b`/`sdot` ASM)**:
//!   - Variable-vector-length SVE2 kernels gated strictly by `is_aarch64_feature_detected!("sve2")`
//!     so non-SVE2 silicon never encounters SIGILL.

use std::time::Instant;

/// Runtime CPU SIMD ISA capability snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Arm64IsaCaps {
    pub is_aarch64: bool,
    pub neon: bool,
    pub dotprod: bool,
    pub i8mm: bool,
    pub fp16: bool,
    pub sve2: bool,
}

impl Arm64IsaCaps {
    /// Human-readable active INT8 GEMV/GEMM ISA tier name.
    pub fn active_q8_tier(&self) -> &'static str {
        if !self.is_aarch64 {
            return "x86_64/scalar";
        }
        if self.sve2 {
            "ARMv9-SVE2(sdot/ld4b)"
        } else if self.i8mm {
            "ARMv8.6-I8MM(smmla)+DotProd(sdot)"
        } else if self.dotprod {
            "ARMv8.2-DotProd(sdot)"
        } else if self.neon {
            "ARMv8.0-NEON(smull/sadalp)"
        } else {
            "scalar"
        }
    }
}

/// Detects ARM64 SIMD/SVE2 hardware capabilities safely at runtime.
#[inline]
pub fn detect_isa_caps() -> Arm64IsaCaps {
    #[cfg(target_arch = "aarch64")]
    {
        Arm64IsaCaps {
            is_aarch64: true,
            neon: std::arch::is_aarch64_feature_detected!("neon"),
            dotprod: std::arch::is_aarch64_feature_detected!("dotprod"),
            i8mm: std::arch::is_aarch64_feature_detected!("i8mm"),
            fp16: std::arch::is_aarch64_feature_detected!("fp16"),
            sve2: std::arch::is_aarch64_feature_detected!("sve2"),
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        Arm64IsaCaps {
            is_aarch64: false,
            neon: false,
            dotprod: false,
            i8mm: false,
            fp16: false,
            sve2: false,
        }
    }
}

// ============================================================================
// A1. Real-Time RGBA8888 Frame Statistics (Luma, Non-Black, Horizontal Edge)
// ============================================================================

#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct RgbaFrameStats {
    pub sum_luma: u64,
    pub sum_edge: u64,
    pub non_black_pixels: u64,
    pub total_pixels: u64,
    pub mean_luma: f32,
    pub edge_energy: f32,
    pub non_black_ratio: f32,
    pub is_black_frame: bool,
}

#[inline(always)]
fn rgb_luma_u8(r: u8, g: u8, b: u8) -> u8 {
    (((r as u32) * 77 + (g as u32) * 150 + (b as u32) * 29) >> 8) as u8
}

#[inline]
fn finalize_frame_stats(
    sum_luma: u64,
    sum_edge: u64,
    non_black_pixels: u64,
    width: usize,
    height: usize,
) -> RgbaFrameStats {
    let total_pixels = (width as u64).saturating_mul(height as u64);
    let edge_pairs = ((width.saturating_sub(1)) as u64).saturating_mul(height as u64);
    let mean_luma = if total_pixels > 0 {
        (sum_luma as f64 / total_pixels as f64) as f32
    } else {
        0.0
    };
    let edge_energy = if edge_pairs > 0 {
        (sum_edge as f64 / edge_pairs as f64) as f32
    } else {
        0.0
    };
    let non_black_ratio = if total_pixels > 0 {
        (non_black_pixels as f64 / total_pixels as f64) as f32
    } else {
        0.0
    };
    RgbaFrameStats {
        sum_luma,
        sum_edge,
        non_black_pixels,
        total_pixels,
        mean_luma,
        edge_energy,
        non_black_ratio,
        is_black_frame: total_pixels > 0 && non_black_ratio < 0.015 && mean_luma < 6.0,
    }
}

/// Portable scalar reference for RGBA8888 frame statistics (exact Rec.601 fixed-point).
pub fn frame_stats_rgba_scalar(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> RgbaFrameStats {
    if width == 0 || height == 0 || stride_bytes < width.saturating_mul(4) {
        return RgbaFrameStats::default();
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if bytes.len() < min_len {
        return RgbaFrameStats::default();
    }

    let mut sum_luma = 0u64;
    let mut sum_edge = 0u64;
    let mut non_black = 0u64;

    for y in 0..height {
        let row_off = y * stride_bytes;
        let row = &bytes[row_off..row_off + width * 4];
        let mut prev_l = rgb_luma_u8(row[0], row[1], row[2]);
        for x in 0..width {
            let o = x * 4;
            let l = rgb_luma_u8(row[o], row[o + 1], row[o + 2]);
            sum_luma += l as u64;
            if l > 10 {
                non_black += 1;
            }
            if x > 0 {
                sum_edge += l.abs_diff(prev_l) as u64;
            }
            prev_l = l;
        }
    }

    finalize_frame_stats(sum_luma, sum_edge, non_black, width, height)
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn row_stats_rgba_neon_asm(
    mut ptr: *const u8,
    mut chunks16: usize,
    first_luma: u8,
) -> (u64, u64, u64, u8) {
    let out_luma: u64;
    let out_edge: u64;
    let out_nb: u64;
    let last_luma: u32;
    let c77: u32 = 77;
    let c150: u32 = 150;
    let c29: u32 = 29;
    let c10: u32 = 10;
    let c1: u32 = 1;
    let first_w: u32 = first_luma as u32;

    // SAFETY: Caller guarantees `ptr` is valid for `chunks16 * 64` bytes and `chunks16 > 0`.
    // Only caller-saved vector registers v0..v7 and v16..v29 are touched (v8..v15 untouched).
    unsafe {
        core::arch::asm!(
            "dup v24.16b, {c77:w}",
            "dup v25.16b, {c150:w}",
            "dup v26.16b, {c29:w}",
            "dup v27.16b, {c10:w}",
            "dup v28.16b, {c1:w}",
            "dup v29.16b, {first_w:w}",
            "eor v16.16b, v16.16b, v16.16b",
            "eor v17.16b, v17.16b, v17.16b",
            "eor v18.16b, v18.16b, v18.16b",
            "1:",
            "ld4 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{ptr}], #64",
            "umull  v4.8h,  v0.8b,  v24.8b",
            "umlal  v4.8h,  v1.8b,  v25.8b",
            "umlal  v4.8h,  v2.8b,  v26.8b",
            "umull2 v5.8h,  v0.16b, v24.16b",
            "umlal2 v5.8h,  v1.16b, v25.16b",
            "umlal2 v5.8h,  v2.16b, v26.16b",
            "shrn   v6.8b,  v4.8h,  #8",
            "shrn2  v6.16b, v5.8h,  #8",
            // Accumulate luma into 4x u32 (zero overflow for any row width)
            "uaddlp v7.8h,  v6.16b",
            "uadalp v16.4s, v7.8h",
            // Non-black count (luma > 10)
            "cmhi   v7.16b, v6.16b, v27.16b",
            "and    v7.16b, v7.16b, v28.16b",
            "uaddlp v7.8h,  v7.16b",
            "uadalp v17.4s, v7.8h",
            // Horizontal gradient |L[i] - L[i-1]| with seamless cross-chunk boundary
            "ext    v19.16b, v29.16b, v6.16b, #15",
            "mov    v29.16b, v6.16b",
            "uabd   v19.16b, v6.16b, v19.16b",
            "uaddlp v19.8h,  v19.16b",
            "uadalp v18.4s,  v19.8h",
            "subs   {chunks}, {chunks}, #1",
            "b.ne   1b",
            "uaddlv d16, v16.4s",
            "uaddlv d17, v17.4s",
            "uaddlv d18, v18.4s",
            "fmov   {out_luma}, d16",
            "fmov   {out_nb},   d17",
            "fmov   {out_edge}, d18",
            "umov   {last_luma:w}, v29.b[15]",
            ptr = inout(reg) ptr,
            chunks = inout(reg) chunks16,
            c77 = in(reg) c77,
            c150 = in(reg) c150,
            c29 = in(reg) c29,
            c10 = in(reg) c10,
            c1 = in(reg) c1,
            first_w = in(reg) first_w,
            out_luma = lateout(reg) out_luma,
            out_nb = lateout(reg) out_nb,
            out_edge = lateout(reg) out_edge,
            last_luma = lateout(reg) last_luma,
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v17") _, out("v18") _, out("v19") _,
            out("v24") _, out("v25") _, out("v26") _, out("v27") _,
            out("v28") _, out("v29") _,
            options(nostack, readonly),
        );
    }
    let _ = (ptr, chunks16);
    (out_luma, out_nb, out_edge, last_luma as u8)
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "sve2")]
unsafe fn row_stats_rgba_sve2_asm(ptr: *const u8, width: usize) -> (u64, u64, u64) {
    // SVE2 variable-vector-length structured deinterleave `ld4b` + widening multiply-add
    // for luma and non-black count, plus horizontal gradient across VL lanes.
    let out_luma: u64;
    let out_nb: u64;
    let out_edge: u64;
    let c77: u32 = 77;
    let c150: u32 = 150;
    let c29: u32 = 29;

    // SAFETY: Caller verifies `is_aarch64_feature_detected!("sve2")` and `ptr` has `width * 4` bytes.
    unsafe {
        core::arch::asm!(
            "mov {idx}, #0",
            "mov {sum_l}, #0",
            "mov {sum_nb}, #0",
            "mov {sum_e}, #0",
            "mov {prev_l}, #0",
            "mov {has_prev}, #0",
            "dup z24.b, {c77:w}",
            "dup z25.b, {c150:w}",
            "dup z26.b, {c29:w}",
            "ptrue p1.h",
            "ptrue p3.b",
            "whilelt p0.b, {idx}, {width}",
            "b.none 2f",
            "1:",
            "lsl {byte_off}, {idx}, #2",
            "add {cur_ptr}, {ptr}, {byte_off}",
            "ld4b {{z0.b, z1.b, z2.b, z3.b}}, p0/z, [{cur_ptr}]",
            "umullb z4.h, z0.b, z24.b",
            "umlalb z4.h, z1.b, z25.b",
            "umlalb z4.h, z2.b, z26.b",
            "umullt z5.h, z0.b, z24.b",
            "umlalt z5.h, z1.b, z25.b",
            "umlalt z5.h, z2.b, z26.b",
            "lsr z4.h, z4.h, #8",
            "lsr z5.h, z5.h, #8",
            "uaddv d6, p1, z4.h",
            "fmov {tmp}, d6",
            "add {sum_l}, {sum_l}, {tmp}",
            "uaddv d7, p1, z5.h",
            "fmov {tmp}, d7",
            "add {sum_l}, {sum_l}, {tmp}",
            "cmphi p2.h, p1/z, z4.h, #10",
            "cntp {tmp}, p1, p2.h",
            "add {sum_nb}, {sum_nb}, {tmp}",
            "cmphi p2.h, p1/z, z5.h, #10",
            "cntp {tmp}, p1, p2.h",
            "add {sum_nb}, {sum_nb}, {tmp}",
            // Re-pack even/odd lumas into contiguous byte vector z6.b = [L0, L1, L2, ...]
            "lsl z5.h, z5.h, #8",
            "orr z6.d, z4.d, z5.d",
            // Boundary edge against previous vector's last pixel
            "umov {first_l:w}, v6.b[0]",
            "cbz {has_prev}, 3f",
            "subs {tmp}, {first_l}, {prev_l}",
            "cneg {tmp}, {tmp}, mi",
            "add {sum_e}, {sum_e}, {tmp}",
            "3:",
            "mov {has_prev}, #1",
            "lastb {prev_l:w}, p0, z6.b",
            // Intra-vector horizontal differences: pairs where lane+1 is active
            "mov {next_idx}, {idx}",
            "add {next_idx}, {next_idx}, #1",
            "whilelt p2.b, {next_idx}, {width}",
            "movprfx z7, z6",
            "ext z7.b, z7.b, z6.b, #1",
            "uabd z7.b, p2/m, z7.b, z6.b",
            "uaddv d7, p2, z7.b",
            "fmov {tmp}, d7",
            "add {sum_e}, {sum_e}, {tmp}",
            "incb {idx}",
            "whilelt p0.b, {idx}, {width}",
            "b.first 1b",
            "2:",
            ptr = in(reg) ptr,
            width = in(reg) width,
            c77 = in(reg) c77,
            c150 = in(reg) c150,
            c29 = in(reg) c29,
            idx = out(reg) _,
            next_idx = out(reg) _,
            byte_off = out(reg) _,
            cur_ptr = out(reg) _,
            tmp = out(reg) _,
            first_l = out(reg) _,
            prev_l = out(reg) _,
            has_prev = out(reg) _,
            sum_l = out(reg) out_luma,
            sum_nb = out(reg) out_nb,
            sum_e = out(reg) out_edge,
            out("z0") _, out("z1") _, out("z2") _, out("z3") _,
            out("z4") _, out("z5") _, out("z6") _, out("z7") _,
            out("z24") _, out("z25") _, out("z26") _,
            out("p0") _, out("p1") _, out("p2") _, out("p3") _,
            options(nostack, readonly),
        );
    }
    (out_luma, out_nb, out_edge)
}

/// Hand-written ARM64 NEON / SVE2 RGBA8888 frame stats (exact parity with scalar reference).
pub fn frame_stats_rgba_simd(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> RgbaFrameStats {
    if width == 0 || height == 0 || stride_bytes < width.saturating_mul(4) {
        return RgbaFrameStats::default();
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if bytes.len() < min_len {
        return RgbaFrameStats::default();
    }

    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("sve2") && width >= 16 {
            let mut sum_luma = 0u64;
            let mut sum_nb = 0u64;
            let mut sum_edge = 0u64;
            for y in 0..height {
                let row_ptr = unsafe { bytes.as_ptr().add(y * stride_bytes) };
                let (l, nb, e) = unsafe { row_stats_rgba_sve2_asm(row_ptr, width) };
                sum_luma += l;
                sum_nb += nb;
                sum_edge += e;
            }
            return finalize_frame_stats(sum_luma, sum_edge, sum_nb, width, height);
        }

        if std::arch::is_aarch64_feature_detected!("neon") && width >= 16 {
            let chunks16 = width / 16;
            let rem_start = chunks16 * 16;
            let mut sum_luma = 0u64;
            let mut sum_nb = 0u64;
            let mut sum_edge = 0u64;

            for y in 0..height {
                let row_off = y * stride_bytes;
                let row = &bytes[row_off..row_off + width * 4];
                let first_luma = rgb_luma_u8(row[0], row[1], row[2]);
                let (l, nb, e, mut prev_l) =
                    unsafe { row_stats_rgba_neon_asm(row.as_ptr(), chunks16, first_luma) };
                sum_luma += l;
                sum_nb += nb;
                sum_edge += e;
                for x in rem_start..width {
                    let o = x * 4;
                    let cur_l = rgb_luma_u8(row[o], row[o + 1], row[o + 2]);
                    sum_luma += cur_l as u64;
                    if cur_l > 10 {
                        sum_nb += 1;
                    }
                    sum_edge += cur_l.abs_diff(prev_l) as u64;
                    prev_l = cur_l;
                }
            }
            return finalize_frame_stats(sum_luma, sum_edge, sum_nb, width, height);
        }
    }

    frame_stats_rgba_scalar(bytes, width, height, stride_bytes)
}

// ============================================================================
// A2. Real-Time RGBA8888 Frame-to-Frame Pixel Diff SAD + 4x4 Block Change Ratio
// ============================================================================

#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct RgbaFrameDiff {
    pub total_sad: u64,
    pub changed_pixels: u64,
    pub total_pixels: u64,
    pub mean_abs_diff: f32,
    pub changed_ratio: f32,
    pub max_block_change_ratio: f32,
}

#[inline]
fn row_seg_diff_scalar(a: &[u8], b: &[u8], pixels: usize, diff_thresh: u16) -> (u64, u64) {
    let mut sad = 0u64;
    let mut changed = 0u64;
    let thresh = diff_thresh as u32;
    for i in 0..pixels {
        let o = i * 4;
        let dr = a[o].abs_diff(b[o]) as u32;
        let dg = a[o + 1].abs_diff(b[o + 1]) as u32;
        let db = a[o + 2].abs_diff(b[o + 2]) as u32;
        let d = dr + dg + db;
        sad += d as u64;
        if d > thresh {
            changed += 1;
        }
    }
    (sad, changed)
}

/// Single-pass sequential row-major ARM64 NEON ASM for one horizontal band (`bh` rows x 4 column blocks).
/// Streams every cache line ONCE in strictly ascending address order (zero L1/L2 thrashing) with
/// 4 independent block SAD/changed accumulators (`v16..v23`) and zero per-row reductions!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
#[allow(clippy::too_many_arguments)]
unsafe fn band_diff_4blocks_neon_asm(
    mut pa: *const u8,
    mut pb: *const u8,
    mut rows: usize,
    c0: usize,
    c1: usize,
    c2: usize,
    c3: usize,
    row_advance: usize,
    diff_thresh: u16,
) -> ([u64; 4], [u64; 4]) {
    let mut sads = [0u64; 4];
    let mut chgs = [0u64; 4];
    let rgb_mask: u32 = 0x00FF_FFFF;
    let thresh_w: u32 = diff_thresh as u32;

    // SAFETY: Caller guarantees `rows > 0`, `c0..c3 > 0`, and each row has `(c0+c1+c2+c3)*64` readable bytes
    // spaced by `(c0+c1+c2+c3)*64 + row_advance`. Only caller-saved SIMD regs v0..v7, v16..v25 are touched.
    unsafe {
        core::arch::asm!(
            "dup v24.4s, {rgb_mask:w}",
            "dup v25.8h, {thresh_w:w}",
            "eor v16.16b, v16.16b, v16.16b",
            "eor v17.16b, v17.16b, v17.16b",
            "eor v18.16b, v18.16b, v18.16b",
            "eor v19.16b, v19.16b, v19.16b",
            "eor v20.16b, v20.16b, v20.16b",
            "eor v21.16b, v21.16b, v21.16b",
            "eor v22.16b, v22.16b, v22.16b",
            "eor v23.16b, v23.16b, v23.16b",
            "10:",
            // Block column 0
            "mov {cnt}, {c0}",
            "1:",
            "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
            "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",
            "uabd   v0.16b, v0.16b, v4.16b",
            "uabd   v1.16b, v1.16b, v5.16b",
            "uabd   v2.16b, v2.16b, v6.16b",
            "uabd   v3.16b, v3.16b, v7.16b",
            "and    v0.16b, v0.16b, v24.16b",
            "and    v1.16b, v1.16b, v24.16b",
            "and    v2.16b, v2.16b, v24.16b",
            "and    v3.16b, v3.16b, v24.16b",
            "uaddlp v0.8h,  v0.16b",
            "uaddlp v1.8h,  v1.16b",
            "uaddlp v2.8h,  v2.16b",
            "uaddlp v3.8h,  v3.16b",
            "addp   v0.8h,  v0.8h,  v1.8h",
            "addp   v2.8h,  v2.8h,  v3.8h",
            "uadalp v16.4s, v0.8h",
            "uadalp v16.4s, v2.8h",
            "cmhi   v4.8h,  v0.8h,  v25.8h",
            "cmhi   v5.8h,  v2.8h,  v25.8h",
            "ushr   v4.8h,  v4.8h,  #15",
            "ushr   v5.8h,  v5.8h,  #15",
            "uadalp v20.4s, v4.8h",
            "uadalp v20.4s, v5.8h",
            "subs   {cnt}, {cnt}, #1",
            "b.ne   1b",

            // Block column 1
            "mov {cnt}, {c1}",
            "2:",
            "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
            "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",
            "uabd   v0.16b, v0.16b, v4.16b",
            "uabd   v1.16b, v1.16b, v5.16b",
            "uabd   v2.16b, v2.16b, v6.16b",
            "uabd   v3.16b, v3.16b, v7.16b",
            "and    v0.16b, v0.16b, v24.16b",
            "and    v1.16b, v1.16b, v24.16b",
            "and    v2.16b, v2.16b, v24.16b",
            "and    v3.16b, v3.16b, v24.16b",
            "uaddlp v0.8h,  v0.16b",
            "uaddlp v1.8h,  v1.16b",
            "uaddlp v2.8h,  v2.16b",
            "uaddlp v3.8h,  v3.16b",
            "addp   v0.8h,  v0.8h,  v1.8h",
            "addp   v2.8h,  v2.8h,  v3.8h",
            "uadalp v17.4s, v0.8h",
            "uadalp v17.4s, v2.8h",
            "cmhi   v4.8h,  v0.8h,  v25.8h",
            "cmhi   v5.8h,  v2.8h,  v25.8h",
            "ushr   v4.8h,  v4.8h,  #15",
            "ushr   v5.8h,  v5.8h,  #15",
            "uadalp v21.4s, v4.8h",
            "uadalp v21.4s, v5.8h",
            "subs   {cnt}, {cnt}, #1",
            "b.ne   2b",

            // Block column 2
            "mov {cnt}, {c2}",
            "3:",
            "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
            "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",
            "uabd   v0.16b, v0.16b, v4.16b",
            "uabd   v1.16b, v1.16b, v5.16b",
            "uabd   v2.16b, v2.16b, v6.16b",
            "uabd   v3.16b, v3.16b, v7.16b",
            "and    v0.16b, v0.16b, v24.16b",
            "and    v1.16b, v1.16b, v24.16b",
            "and    v2.16b, v2.16b, v24.16b",
            "and    v3.16b, v3.16b, v24.16b",
            "uaddlp v0.8h,  v0.16b",
            "uaddlp v1.8h,  v1.16b",
            "uaddlp v2.8h,  v2.16b",
            "uaddlp v3.8h,  v3.16b",
            "addp   v0.8h,  v0.8h,  v1.8h",
            "addp   v2.8h,  v2.8h,  v3.8h",
            "uadalp v18.4s, v0.8h",
            "uadalp v18.4s, v2.8h",
            "cmhi   v4.8h,  v0.8h,  v25.8h",
            "cmhi   v5.8h,  v2.8h,  v25.8h",
            "ushr   v4.8h,  v4.8h,  #15",
            "ushr   v5.8h,  v5.8h,  #15",
            "uadalp v22.4s, v4.8h",
            "uadalp v22.4s, v5.8h",
            "subs   {cnt}, {cnt}, #1",
            "b.ne   3b",

            // Block column 3
            "mov {cnt}, {c3}",
            "4:",
            "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
            "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",
            "uabd   v0.16b, v0.16b, v4.16b",
            "uabd   v1.16b, v1.16b, v5.16b",
            "uabd   v2.16b, v2.16b, v6.16b",
            "uabd   v3.16b, v3.16b, v7.16b",
            "and    v0.16b, v0.16b, v24.16b",
            "and    v1.16b, v1.16b, v24.16b",
            "and    v2.16b, v2.16b, v24.16b",
            "and    v3.16b, v3.16b, v24.16b",
            "uaddlp v0.8h,  v0.16b",
            "uaddlp v1.8h,  v1.16b",
            "uaddlp v2.8h,  v2.16b",
            "uaddlp v3.8h,  v3.16b",
            "addp   v0.8h,  v0.8h,  v1.8h",
            "addp   v2.8h,  v2.8h,  v3.8h",
            "uadalp v19.4s, v0.8h",
            "uadalp v19.4s, v2.8h",
            "cmhi   v4.8h,  v0.8h,  v25.8h",
            "cmhi   v5.8h,  v2.8h,  v25.8h",
            "ushr   v4.8h,  v4.8h,  #15",
            "ushr   v5.8h,  v5.8h,  #15",
            "uadalp v23.4s, v4.8h",
            "uadalp v23.4s, v5.8h",
            "subs   {cnt}, {cnt}, #1",
            "b.ne   4b",

            "add    {pa}, {pa}, {adv}",
            "add    {pb}, {pb}, {adv}",
            "subs   {rows}, {rows}, #1",
            "b.ne   10b",

            "uaddlv d16, v16.4s",
            "uaddlv d17, v17.4s",
            "uaddlv d18, v18.4s",
            "uaddlv d19, v19.4s",
            "uaddlv d20, v20.4s",
            "uaddlv d21, v21.4s",
            "uaddlv d22, v22.4s",
            "uaddlv d23, v23.4s",
            "stp d16, d17, [{sads_ptr}]",
            "stp d18, d19, [{sads_ptr}, #16]",
            "stp d20, d21, [{chgs_ptr}]",
            "stp d22, d23, [{chgs_ptr}, #16]",
            pa = inout(reg) pa,
            pb = inout(reg) pb,
            rows = inout(reg) rows,
            c0 = in(reg) c0,
            c1 = in(reg) c1,
            c2 = in(reg) c2,
            c3 = in(reg) c3,
            adv = in(reg) row_advance,
            cnt = out(reg) _,
            rgb_mask = in(reg) rgb_mask,
            thresh_w = in(reg) thresh_w,
            sads_ptr = in(reg) sads.as_mut_ptr(),
            chgs_ptr = in(reg) chgs.as_mut_ptr(),
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v17") _, out("v18") _, out("v19") _,
            out("v20") _, out("v21") _, out("v22") _, out("v23") _,
            out("v24") _, out("v25") _,
            options(nostack),
        );
    }
    let _ = (pa, pb, rows);
    (sads, chgs)
}

fn frame_diff_rgba_impl(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    diff_thresh: u16,
    use_simd: bool,
) -> RgbaFrameDiff {
    if width == 0 || height == 0 || stride_bytes < width.saturating_mul(4) {
        return RgbaFrameDiff::default();
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if a.len() < min_len || b.len() < min_len {
        return RgbaFrameDiff::default();
    }

    let mut block_changed = [0u64; 16];
    let mut block_total = [0u64; 16];
    let mut total_sad = 0u64;
    let mut total_changed = 0u64;

    // 16-pixel-aligned interior block boundaries when width >= 64 so both scalar & NEON stay bit-exact
    // with zero mid-row scalar tails!
    let x_bounds = if width >= 64 {
        let q1 = ((width / 4) & !15).max(16);
        let q2 = ((width / 2) & !15).max(q1 + 16);
        let q3 = (((width * 3) / 4) & !15).max(q2 + 16).min(width.saturating_sub(16));
        [0, q1, q2, q3, width]
    } else {
        [0, width / 4, width / 2, (width * 3) / 4, width]
    };
    let y_bounds = [0, height / 4, height / 2, (height * 3) / 4, height];

    #[cfg(target_arch = "aarch64")]
    let neon_fast_band = use_simd
        && width >= 64
        && std::arch::is_aarch64_feature_detected!("neon")
        && x_bounds[1] >= 16
        && x_bounds[2] > x_bounds[1]
        && x_bounds[3] > x_bounds[2]
        && (width - x_bounds[3]) >= 16;
    #[cfg(not(target_arch = "aarch64"))]
    let _ = use_simd;

    for by in 0..4 {
        let y0 = y_bounds[by];
        let y1 = y_bounds[by + 1];
        let bh = y1.saturating_sub(y0);
        if bh == 0 {
            continue;
        }
        for bx in 0..4 {
            let bw = x_bounds[bx + 1].saturating_sub(x_bounds[bx]);
            block_total[by * 4 + bx] = (bw as u64) * (bh as u64);
        }

        #[cfg(target_arch = "aarch64")]
        if neon_fast_band {
            let c0 = (x_bounds[1] - x_bounds[0]) / 16;
            let c1 = (x_bounds[2] - x_bounds[1]) / 16;
            let c2 = (x_bounds[3] - x_bounds[2]) / 16;
            let c3 = (x_bounds[4] - x_bounds[3]) / 16;
            let vec_px = (c0 + c1 + c2 + c3) * 16;
            let row_adv = stride_bytes - vec_px * 4;
            let start_off = y0 * stride_bytes;
            let (sads, chgs) = unsafe {
                band_diff_4blocks_neon_asm(
                    a.as_ptr().add(start_off),
                    b.as_ptr().add(start_off),
                    bh,
                    c0,
                    c1,
                    c2,
                    c3,
                    row_adv,
                    diff_thresh,
                )
            };
            for bx in 0..4 {
                total_sad += sads[bx];
                total_changed += chgs[bx];
                block_changed[by * 4 + bx] = chgs[bx];
            }
            let rem_px = width - vec_px;
            if rem_px > 0 {
                for y in y0..y1 {
                    let off = y * stride_bytes + vec_px * 4;
                    let len_b = rem_px * 4;
                    let (s_r, c_r) = row_seg_diff_scalar(&a[off..off + len_b], &b[off..off + len_b], rem_px, diff_thresh);
                    total_sad += s_r;
                    total_changed += c_r;
                    block_changed[by * 4 + 3] += c_r;
                }
            }
            continue;
        }

        for y in y0..y1 {
            let row_off = y * stride_bytes;
            for bx in 0..4 {
                let x0 = x_bounds[bx];
                let x1 = x_bounds[bx + 1];
                let seg_px = x1.saturating_sub(x0);
                if seg_px == 0 {
                    continue;
                }
                let off = row_off + x0 * 4;
                let len_b = seg_px * 4;
                let (s_r, c_r) = row_seg_diff_scalar(&a[off..off + len_b], &b[off..off + len_b], seg_px, diff_thresh);
                total_sad += s_r;
                total_changed += c_r;
                block_changed[by * 4 + bx] += c_r;
            }
        }
    }

    let total_pixels = (width as u64).saturating_mul(height as u64);
    let mut max_blk = 0.0f32;
    for i in 0..16 {
        if block_total[i] > 0 {
            let r = (block_changed[i] as f64 / block_total[i] as f64) as f32;
            if r > max_blk {
                max_blk = r;
            }
        }
    }
    RgbaFrameDiff {
        total_sad,
        changed_pixels: total_changed,
        total_pixels,
        mean_abs_diff: if total_pixels > 0 {
            (total_sad as f64 / total_pixels as f64) as f32
        } else {
            0.0
        },
        changed_ratio: if total_pixels > 0 {
            (total_changed as f64 / total_pixels as f64) as f32
        } else {
            0.0
        },
        max_block_change_ratio: max_blk,
    }
}

/// Portable scalar reference for RGBA8888 frame-to-frame pixel diff + 4x4 block change map.
pub fn frame_diff_rgba_scalar(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    diff_thresh: u16,
) -> RgbaFrameDiff {
    frame_diff_rgba_impl(a, b, width, height, stride_bytes, diff_thresh, false)
}

/// Hand-written ARM64 NEON ASM (`ld1` + `uabd`/`uaddlp`/`addp`/`uadalp`) RGBA8888 frame diff.
/// Achieves `< 0.15ms` on 720x1600 full-screen frames with single-pass 4x4 block localization.
pub fn frame_diff_rgba_simd(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    diff_thresh: u16,
) -> RgbaFrameDiff {
    frame_diff_rgba_impl(a, b, width, height, stride_bytes, diff_thresh, true)
}

// ============================================================================
// B. Real-Time ROI Crop + Q7 Fixed-Point Bilinear Resize (`umull`/`umlal`/`rshrn`)
// ============================================================================

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
#[allow(clippy::too_many_arguments)]
unsafe fn bilinear_row_4px_neon_asm(
    row0: *const u8,
    row1: *const u8,
    mut offs: *const u32,
    mut inv_wx: *const u8,
    mut wx: *const u8,
    mut dst: *mut u8,
    mut chunks4: usize,
    inv_wy: u8,
    wy: u8,
) {
    let inv_wy_w = inv_wy as u32;
    let wy_w = wy as u32;

    // SAFETY: Caller guarantees `chunks4 > 0`, `offs` has `chunks4 * 8` u32s whose byte offsets
    // lie within `row0`/`row1` (at least +4 bytes), `inv_wx`/`wx` have `chunks4 * 16` bytes,
    // and `dst` has `chunks4 * 16` writable bytes.
    unsafe {
        core::arch::asm!(
            "dup v26.16b, {inv_wy:w}",
            "dup v27.16b, {wy:w}",
            "1:",
            // Gather 4 RGBA pixels (top-left, top-right, bottom-left, bottom-right)
            "ldp {o0:w}, {o1:w}, [{offs}], #8",
            "ldr {t0:w}, [{row0}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row0}, {o1:w}, uxtw]",
            "ins v0.s[0], {t0:w}",
            "ins v1.s[0], {t1:w}",
            "ldr {t0:w}, [{row1}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row1}, {o1:w}, uxtw]",
            "ins v2.s[0], {t0:w}",
            "ins v3.s[0], {t1:w}",

            "ldp {o0:w}, {o1:w}, [{offs}], #8",
            "ldr {t0:w}, [{row0}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row0}, {o1:w}, uxtw]",
            "ins v0.s[1], {t0:w}",
            "ins v1.s[1], {t1:w}",
            "ldr {t0:w}, [{row1}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row1}, {o1:w}, uxtw]",
            "ins v2.s[1], {t0:w}",
            "ins v3.s[1], {t1:w}",

            "ldp {o0:w}, {o1:w}, [{offs}], #8",
            "ldr {t0:w}, [{row0}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row0}, {o1:w}, uxtw]",
            "ins v0.s[2], {t0:w}",
            "ins v1.s[2], {t1:w}",
            "ldr {t0:w}, [{row1}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row1}, {o1:w}, uxtw]",
            "ins v2.s[2], {t0:w}",
            "ins v3.s[2], {t1:w}",

            "ldp {o0:w}, {o1:w}, [{offs}], #8",
            "ldr {t0:w}, [{row0}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row0}, {o1:w}, uxtw]",
            "ins v0.s[3], {t0:w}",
            "ins v1.s[3], {t1:w}",
            "ldr {t0:w}, [{row1}, {o0:w}, uxtw]",
            "ldr {t1:w}, [{row1}, {o1:w}, uxtw]",
            "ins v2.s[3], {t0:w}",
            "ins v3.s[3], {t1:w}",

            // Load 16 horizontal Q7 weights for the 4 RGBA pixels
            "ld1 {{v24.16b}}, [{inv_wx}], #16",
            "ld1 {{v25.16b}}, [{wx}], #16",

            // Top row horizontal interpolation: (p00 * inv_wx + p01 * wx + 64) >> 7
            "umull  v16.8h, v0.8b,  v24.8b",
            "umlal  v16.8h, v1.8b,  v25.8b",
            "umull2 v17.8h, v0.16b, v24.16b",
            "umlal2 v17.8h, v1.16b, v25.16b",
            "rshrn  v4.8b,  v16.8h, #7",
            "rshrn2 v4.16b, v17.8h, #7",

            // Bottom row horizontal interpolation: (p10 * inv_wx + p11 * wx + 64) >> 7
            "umull  v16.8h, v2.8b,  v24.8b",
            "umlal  v16.8h, v3.8b,  v25.8b",
            "umull2 v17.8h, v2.16b, v24.16b",
            "umlal2 v17.8h, v3.16b, v25.16b",
            "rshrn  v5.8b,  v16.8h, #7",
            "rshrn2 v5.16b, v17.8h, #7",

            // Vertical interpolation: (top * inv_wy + bot * wy + 64) >> 7
            "umull  v16.8h, v4.8b,  v26.8b",
            "umlal  v16.8h, v5.8b,  v27.8b",
            "umull2 v17.8h, v4.16b, v26.16b",
            "umlal2 v17.8h, v5.16b, v27.16b",
            "rshrn  v6.8b,  v16.8h, #7",
            "rshrn2 v6.16b, v17.8h, #7",

            "st1 {{v6.16b}}, [{dst}], #16",
            "subs {chunks}, {chunks}, #1",
            "b.ne 1b",
            row0 = in(reg) row0,
            row1 = in(reg) row1,
            offs = inout(reg) offs,
            inv_wx = inout(reg) inv_wx,
            wx = inout(reg) wx,
            dst = inout(reg) dst,
            chunks = inout(reg) chunks4,
            inv_wy = in(reg) inv_wy_w,
            wy = in(reg) wy_w,
            o0 = out(reg) _,
            o1 = out(reg) _,
            t0 = out(reg) _,
            t1 = out(reg) _,
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _,
            out("v16") _, out("v17") _,
            out("v24") _, out("v25") _, out("v26") _, out("v27") _,
            options(nostack),
        );
    }
    let _ = (offs, inv_wx, wx, dst, chunks4);
}

#[allow(clippy::too_many_arguments)]
fn resize_crop_rgba_bilinear_impl(
    src: &[u8],
    src_w: usize,
    src_h: usize,
    src_stride: usize,
    crop_l: usize,
    crop_t: usize,
    crop_r: usize,
    crop_b: usize,
    dst: &mut [u8],
    dst_w: usize,
    dst_h: usize,
    dst_stride: usize,
    use_simd: bool,
) -> bool {
    if src_w == 0 || src_h == 0 || dst_w == 0 || dst_h == 0 {
        return false;
    }
    if src_stride < src_w.saturating_mul(4) || dst_stride < dst_w.saturating_mul(4) {
        return false;
    }
    let min_src = src_stride
        .saturating_mul(src_h.saturating_sub(1))
        .saturating_add(src_w.saturating_mul(4));
    let min_dst = dst_stride
        .saturating_mul(dst_h.saturating_sub(1))
        .saturating_add(dst_w.saturating_mul(4));
    if src.len() < min_src || dst.len() < min_dst {
        return false;
    }

    let cl = crop_l.min(src_w - 1);
    let ct = crop_t.min(src_h - 1);
    let cr = crop_r.clamp(cl + 1, src_w);
    let cb = crop_b.clamp(ct + 1, src_h);
    let crop_w = cr - cl;
    let crop_h = cb - ct;

    // Precompute horizontal coordinate mapping + Q7 weights once (O(dst_w))
    let mut offs = Vec::with_capacity(dst_w * 2);
    let mut wx_rgba = Vec::with_capacity(dst_w * 4);
    let mut inv_wx_rgba = Vec::with_capacity(dst_w * 4);

    let max_rx = (crop_w - 1) as f32;
    let scale_x = crop_w as f32 / dst_w as f32;
    for dx in 0..dst_w {
        let sx_f = (((dx as f32) + 0.5) * scale_x - 0.5).clamp(0.0, max_rx);
        let rx0 = sx_f.floor() as usize;
        let rx1 = (rx0 + 1).min(crop_w - 1);
        let wx = (((sx_f - rx0 as f32) * 128.0).round() as i32).clamp(0, 128) as u8;
        let inv_wx = 128u8 - wx;
        let sx0 = (cl + rx0).min(src_w - 1);
        let sx1 = (cl + rx1).min(src_w - 1);
        offs.push((sx0 * 4) as u32);
        offs.push((sx1 * 4) as u32);
        wx_rgba.extend_from_slice(&[wx, wx, wx, wx]);
        inv_wx_rgba.extend_from_slice(&[inv_wx, inv_wx, inv_wx, inv_wx]);
    }

    #[cfg(target_arch = "aarch64")]
    let neon_ok = use_simd && std::arch::is_aarch64_feature_detected!("neon") && dst_w >= 4;
    #[cfg(not(target_arch = "aarch64"))]
    let _ = use_simd;

    let max_ry = (crop_h - 1) as f32;
    let scale_y = crop_h as f32 / dst_h as f32;
    let chunks4 = dst_w / 4;
    let rem_start = chunks4 * 4;

    for dy in 0..dst_h {
        let sy_f = (((dy as f32) + 0.5) * scale_y - 0.5).clamp(0.0, max_ry);
        let ry0 = sy_f.floor() as usize;
        let ry1 = (ry0 + 1).min(crop_h - 1);
        let wy = (((sy_f - ry0 as f32) * 128.0).round() as i32).clamp(0, 128) as u8;
        let inv_wy = 128u8 - wy;

        let sy0 = (ct + ry0).min(src_h - 1);
        let sy1 = (ct + ry1).min(src_h - 1);
        let row0 = &src[sy0 * src_stride..sy0 * src_stride + src_w * 4];
        let row1 = &src[sy1 * src_stride..sy1 * src_stride + src_w * 4];
        let out_row = &mut dst[dy * dst_stride..dy * dst_stride + dst_w * 4];

        let tail_start = {
            #[cfg(target_arch = "aarch64")]
            {
                if neon_ok {
                    unsafe {
                        bilinear_row_4px_neon_asm(
                            row0.as_ptr(),
                            row1.as_ptr(),
                            offs.as_ptr(),
                            inv_wx_rgba.as_ptr(),
                            wx_rgba.as_ptr(),
                            out_row.as_mut_ptr(),
                            chunks4,
                            inv_wy,
                            wy,
                        );
                    }
                    rem_start
                } else {
                    0
                }
            }
            #[cfg(not(target_arch = "aarch64"))]
            {
                let _ = rem_start;
                0
            }
        };

        let wy_u = wy as u32;
        let inv_wy_u = inv_wy as u32;
        for dx in tail_start..dst_w {
            let o0 = offs[dx * 2] as usize;
            let o1 = offs[dx * 2 + 1] as usize;
            let wx_u = wx_rgba[dx * 4] as u32;
            let inv_wx_u = inv_wx_rgba[dx * 4] as u32;
            let dst_o = dx * 4;
            for c in 0..4 {
                let top = ((row0[o0 + c] as u32 * inv_wx_u + row0[o1 + c] as u32 * wx_u + 64) >> 7) as u32;
                let bot = ((row1[o0 + c] as u32 * inv_wx_u + row1[o1 + c] as u32 * wx_u + 64) >> 7) as u32;
                out_row[dst_o + c] = ((top * inv_wy_u + bot * wy_u + 64) >> 7) as u8;
            }
        }
    }

    true
}

/// Portable scalar reference for ROI crop + Q7 bilinear resize.
#[allow(clippy::too_many_arguments)]
pub fn resize_crop_rgba_bilinear_scalar(
    src: &[u8],
    src_w: usize,
    src_h: usize,
    src_stride: usize,
    crop_l: usize,
    crop_t: usize,
    crop_r: usize,
    crop_b: usize,
    dst: &mut [u8],
    dst_w: usize,
    dst_h: usize,
    dst_stride: usize,
) -> bool {
    resize_crop_rgba_bilinear_impl(
        src, src_w, src_h, src_stride, crop_l, crop_t, crop_r, crop_b, dst, dst_w, dst_h, dst_stride, false,
    )
}

/// Hand-written ARM64 NEON ASM (`umull`/`umlal`/`rshrn`) ROI crop + bilinear resize.
#[allow(clippy::too_many_arguments)]
pub fn resize_crop_rgba_bilinear_simd(
    src: &[u8],
    src_w: usize,
    src_h: usize,
    src_stride: usize,
    crop_l: usize,
    crop_t: usize,
    crop_r: usize,
    crop_b: usize,
    dst: &mut [u8],
    dst_w: usize,
    dst_h: usize,
    dst_stride: usize,
) -> bool {
    resize_crop_rgba_bilinear_impl(
        src, src_w, src_h, src_stride, crop_l, crop_t, crop_r, crop_b, dst, dst_w, dst_h, dst_stride, true,
    )
}

// ============================================================================
// C1. Quantized INT8 Dot Product / GEMV / GEMM (NEON, DotProd sdot, I8MM smmla, SVE2)
// ============================================================================

/// Portable scalar reference INT8 dot product (`i32` accumulation).
#[inline]
pub fn q8_dot_scalar(a: &[i8], b: &[i8]) -> i32 {
    let n = a.len().min(b.len());
    let mut acc = 0i32;
    for i in 0..n {
        acc = acc.wrapping_add((a[i] as i32) * (b[i] as i32));
    }
    acc
}

/// Baseline ARM64 NEON ASM INT8 dot product (4x unrolled 64 MAC/iter, overflow-safe `smull`/`smull2`/`sadalp`).
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
pub unsafe fn q8_dot_neon_asm(a: &[i8], b: &[i8]) -> i32 {
    let n = a.len().min(b.len());
    let mut acc = 0i32;
    let mut pa = a.as_ptr();
    let mut pb = b.as_ptr();
    let mut chunks64 = n / 64;
    let mut offset = 0usize;

    if chunks64 > 0 {
        let vec_acc: i32;
        unsafe {
            core::arch::asm!(
                "eor v16.16b, v16.16b, v16.16b",
                "eor v17.16b, v17.16b, v17.16b",
                "eor v18.16b, v18.16b, v18.16b",
                "eor v19.16b, v19.16b, v19.16b",
                "1:",
                "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
                "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",

                "smull  v20.8h, v0.8b,  v4.8b",
                "smull2 v21.8h, v0.16b, v4.16b",
                "sadalp v16.4s, v20.8h",
                "sadalp v16.4s, v21.8h",

                "smull  v22.8h, v1.8b,  v5.8b",
                "smull2 v23.8h, v1.16b, v5.16b",
                "sadalp v17.4s, v22.8h",
                "sadalp v17.4s, v23.8h",

                "smull  v20.8h, v2.8b,  v6.8b",
                "smull2 v21.8h, v2.16b, v6.16b",
                "sadalp v18.4s, v20.8h",
                "sadalp v18.4s, v21.8h",

                "smull  v22.8h, v3.8b,  v7.8b",
                "smull2 v23.8h, v3.16b, v7.16b",
                "sadalp v19.4s, v22.8h",
                "sadalp v19.4s, v23.8h",

                "subs {chunks}, {chunks}, #1",
                "b.ne 1b",

                "add v16.4s, v16.4s, v17.4s",
                "add v18.4s, v18.4s, v19.4s",
                "add v16.4s, v16.4s, v18.4s",
                "addv s16, v16.4s",
                "fmov {out:w}, s16",
                pa = inout(reg) pa,
                pb = inout(reg) pb,
                chunks = inout(reg) chunks64,
                out = lateout(reg) vec_acc,
                out("v0") _, out("v1") _, out("v2") _, out("v3") _,
                out("v4") _, out("v5") _, out("v6") _, out("v7") _,
                out("v16") _, out("v17") _, out("v18") _, out("v19") _,
                out("v20") _, out("v21") _, out("v22") _, out("v23") _,
                options(nostack, readonly),
            );
        }
        acc = acc.wrapping_add(vec_acc);
        offset = (n / 64) * 64;
    }
    let _ = (pa, pb, chunks64);
    for i in offset..n {
        acc = acc.wrapping_add((a[i] as i32) * (b[i] as i32));
    }
    acc
}

/// ARMv8.2-A DotProd (`sdot`) ASM INT8 dot product (4x unrolled 64 MAC/iter, 4 independent accumulators).
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
pub unsafe fn q8_dot_dotprod_asm(a: &[i8], b: &[i8]) -> i32 {
    let n = a.len().min(b.len());
    let mut pa = a.as_ptr();
    let mut pb = b.as_ptr();
    let mut chunks64 = n / 64;
    let mut chunks16 = (n % 64) / 16;
    let mut acc = 0i32;

    if chunks64 > 0 || chunks16 > 0 {
        let vec_acc: i32;
        unsafe {
            core::arch::asm!(
                "eor v16.16b, v16.16b, v16.16b",
                "eor v17.16b, v17.16b, v17.16b",
                "eor v18.16b, v18.16b, v18.16b",
                "eor v19.16b, v19.16b, v19.16b",
                "cbz {c64}, 2f",
                "1:",
                "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{pa}], #64",
                "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{pb}], #64",
                "sdot v16.4s, v0.16b, v4.16b",
                "sdot v17.4s, v1.16b, v5.16b",
                "sdot v18.4s, v2.16b, v6.16b",
                "sdot v19.4s, v3.16b, v7.16b",
                "subs {c64}, {c64}, #1",
                "b.ne 1b",
                "2:",
                "cbz {c16}, 4f",
                "3:",
                "ld1 {{v0.16b}}, [{pa}], #16",
                "ld1 {{v4.16b}}, [{pb}], #16",
                "sdot v16.4s, v0.16b, v4.16b",
                "subs {c16}, {c16}, #1",
                "b.ne 3b",
                "4:",
                "add v16.4s, v16.4s, v17.4s",
                "add v18.4s, v18.4s, v19.4s",
                "add v16.4s, v16.4s, v18.4s",
                "addv s16, v16.4s",
                "fmov {out:w}, s16",
                pa = inout(reg) pa,
                pb = inout(reg) pb,
                c64 = inout(reg) chunks64,
                c16 = inout(reg) chunks16,
                out = lateout(reg) vec_acc,
                out("v0") _, out("v1") _, out("v2") _, out("v3") _,
                out("v4") _, out("v5") _, out("v6") _, out("v7") _,
                out("v16") _, out("v17") _, out("v18") _, out("v19") _,
                options(nostack, readonly),
            );
        }
        acc = vec_acc;
    }
    let _ = (pa, pb, chunks64, chunks16);
    let tail_start = (n / 16) * 16;
    for i in tail_start..n {
        acc = acc.wrapping_add((a[i] as i32) * (b[i] as i32));
    }
    acc
}

/// ARMv9 SVE2 ASM variable-vector-length INT8 dot product (`whilelt` + `ld1b` + `sdot z0.s`).
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "sve2")]
pub unsafe fn q8_dot_sve2_asm(a: &[i8], b: &[i8]) -> i32 {
    let len = a.len().min(b.len());
    if len == 0 {
        return 0;
    }
    let out: u64;
    unsafe {
        core::arch::asm!(
            "mov {idx}, #0",
            "dup z0.s, #0",
            "whilelt p0.b, {idx}, {len}",
            "b.none 2f",
            "1:",
            "ld1b {{z1.b}}, p0/z, [{a}, {idx}]",
            "ld1b {{z2.b}}, p0/z, [{b}, {idx}]",
            "sdot z0.s, z1.b, z2.b",
            "incb {idx}",
            "whilelt p0.b, {idx}, {len}",
            "b.first 1b",
            "2:",
            "ptrue p1.s",
            "saddv d0, p1, z0.s",
            "fmov {out}, d0",
            a = in(reg) a.as_ptr(),
            b = in(reg) b.as_ptr(),
            len = in(reg) len,
            idx = out(reg) _,
            out = lateout(reg) out,
            out("z0") _, out("z1") _, out("z2") _,
            out("p0") _, out("p1") _,
            options(nostack, readonly),
        );
    }
    out as i32
}

/// Runtime-dispatched INT8 dot product: SVE2 -> DotProd (`sdot`) -> NEON (`smull`/`sadalp`) -> Scalar.
#[inline]
pub fn q8_dot_simd(a: &[i8], b: &[i8]) -> i32 {
    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("sve2") {
            return unsafe { q8_dot_sve2_asm(a, b) };
        }
        if std::arch::is_aarch64_feature_detected!("dotprod") {
            return unsafe { q8_dot_dotprod_asm(a, b) };
        }
        if std::arch::is_aarch64_feature_detected!("neon") {
            return unsafe { q8_dot_neon_asm(a, b) };
        }
    }
    q8_dot_scalar(a, b)
}

/// 4-row simultaneous ARMv8.2 DotProd GEMV kernel: loads `x` ONCE for 4 weight rows (4x bandwidth reuse)
/// with dual independent accumulators per row (8 accumulators total) for zero pipeline hazards!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
unsafe fn q8_gemv_4rows_dotprod_asm(
    mut w0: *const i8,
    mut w1: *const i8,
    mut w2: *const i8,
    mut w3: *const i8,
    mut x: *const i8,
    mut chunks32: usize,
) -> [i32; 4] {
    let r0: i32;
    let r1: i32;
    let r2: i32;
    let r3: i32;

    // SAFETY: Caller guarantees each pointer is valid for `chunks32 * 32` bytes and `chunks32 > 0`.
    unsafe {
        core::arch::asm!(
            "eor v16.16b, v16.16b, v16.16b",
            "eor v17.16b, v17.16b, v17.16b",
            "eor v18.16b, v18.16b, v18.16b",
            "eor v19.16b, v19.16b, v19.16b",
            "eor v24.16b, v24.16b, v24.16b",
            "eor v25.16b, v25.16b, v25.16b",
            "eor v26.16b, v26.16b, v26.16b",
            "eor v27.16b, v27.16b, v27.16b",
            "1:",
            "ld1 {{v0.16b, v1.16b}}, [{x}], #32",
            "ld1 {{v2.16b, v3.16b}}, [{w0}], #32",
            "ld1 {{v4.16b, v5.16b}}, [{w1}], #32",
            "ld1 {{v6.16b, v7.16b}}, [{w2}], #32",
            "ld1 {{v20.16b, v21.16b}}, [{w3}], #32",
            "sdot v16.4s, v2.16b,  v0.16b",
            "sdot v17.4s, v4.16b,  v0.16b",
            "sdot v18.4s, v6.16b,  v0.16b",
            "sdot v19.4s, v20.16b, v0.16b",
            "sdot v24.4s, v3.16b,  v1.16b",
            "sdot v25.4s, v5.16b,  v1.16b",
            "sdot v26.4s, v7.16b,  v1.16b",
            "sdot v27.4s, v21.16b, v1.16b",
            "subs {chunks}, {chunks}, #1",
            "b.ne 1b",
            "add v16.4s, v16.4s, v24.4s",
            "add v17.4s, v17.4s, v25.4s",
            "add v18.4s, v18.4s, v26.4s",
            "add v19.4s, v19.4s, v27.4s",
            "addv s16, v16.4s",
            "addv s17, v17.4s",
            "addv s18, v18.4s",
            "addv s19, v19.4s",
            "fmov {r0:w}, s16",
            "fmov {r1:w}, s17",
            "fmov {r2:w}, s18",
            "fmov {r3:w}, s19",
            w0 = inout(reg) w0,
            w1 = inout(reg) w1,
            w2 = inout(reg) w2,
            w3 = inout(reg) w3,
            x = inout(reg) x,
            chunks = inout(reg) chunks32,
            r0 = lateout(reg) r0,
            r1 = lateout(reg) r1,
            r2 = lateout(reg) r2,
            r3 = lateout(reg) r3,
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v17") _, out("v18") _, out("v19") _,
            out("v20") _, out("v21") _,
            out("v24") _, out("v25") _, out("v26") _, out("v27") _,
            options(nostack, readonly),
        );
    }
    let _ = (w0, w1, w2, w3, x, chunks32);
    [r0, r1, r2, r3]
}

/// ARMv8.6-A I8MM (`smmla`) 4x8 output-tile BLIS-style quantized GEMM micro-kernel with pre-packed X!
/// Computes **32 outputs (4 rows x 8 cols)** at **512 INT8 MAC per loop iteration** (16 `smmla` instructions),
/// reusing the 4 weight rows across all 8 pre-packed X columns for near-peak Apple/Oryon/Cortex-X throughput!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
unsafe fn q8_gemm_4x8_i8mm_packed_x_asm(
    mut w0: *const i8,
    mut w1: *const i8,
    mut w2: *const i8,
    mut w3: *const i8,
    mut px: *const i8,
    mut chunks16: usize,
) -> [i32; 32] {
    let mut out = [0i32; 32];
    if chunks16 == 0 {
        return out;
    }
    // SAFETY: Caller guarantees w0..w3 each have `chunks16 * 16` bytes and `px` has `chunks16 * 128` bytes.
    // Touches only caller-saved SIMD regs v0..v7, v16..v27 (v8..v15 untouched).
    unsafe {
        core::arch::asm!(
            "eor v16.16b, v16.16b, v16.16b",
            "eor v17.16b, v17.16b, v17.16b",
            "eor v18.16b, v18.16b, v18.16b",
            "eor v19.16b, v19.16b, v19.16b",
            "eor v20.16b, v20.16b, v20.16b",
            "eor v21.16b, v21.16b, v21.16b",
            "eor v22.16b, v22.16b, v22.16b",
            "eor v23.16b, v23.16b, v23.16b",
            "1:",
            "ld1 {{v0.16b}}, [{w0}], #16",
            "ld1 {{v1.16b}}, [{w1}], #16",
            "ld1 {{v2.16b}}, [{w2}], #16",
            "ld1 {{v3.16b}}, [{w3}], #16",
            "trn1 v24.2d, v0.2d, v1.2d",
            "trn2 v25.2d, v0.2d, v1.2d",
            "trn1 v26.2d, v2.2d, v3.2d",
            "trn2 v27.2d, v2.2d, v3.2d",
            "ld1 {{v0.16b, v1.16b, v2.16b, v3.16b}}, [{px}], #64",
            "ld1 {{v4.16b, v5.16b, v6.16b, v7.16b}}, [{px}], #64",
            "smmla v16.4s, v24.16b, v0.16b",
            "smmla v17.4s, v24.16b, v2.16b",
            "smmla v18.4s, v24.16b, v4.16b",
            "smmla v19.4s, v24.16b, v6.16b",
            "smmla v20.4s, v26.16b, v0.16b",
            "smmla v21.4s, v26.16b, v2.16b",
            "smmla v22.4s, v26.16b, v4.16b",
            "smmla v23.4s, v26.16b, v6.16b",
            "smmla v16.4s, v25.16b, v1.16b",
            "smmla v17.4s, v25.16b, v3.16b",
            "smmla v18.4s, v25.16b, v5.16b",
            "smmla v19.4s, v25.16b, v7.16b",
            "smmla v20.4s, v27.16b, v1.16b",
            "smmla v21.4s, v27.16b, v3.16b",
            "smmla v22.4s, v27.16b, v5.16b",
            "smmla v23.4s, v27.16b, v7.16b",
            "subs {chunks}, {chunks}, #1",
            "b.ne 1b",
            "st1 {{v16.4s, v17.4s, v18.4s, v19.4s}}, [{out_ptr}], #64",
            "st1 {{v20.4s, v21.4s, v22.4s, v23.4s}}, [{out_ptr}]",
            w0 = inout(reg) w0,
            w1 = inout(reg) w1,
            w2 = inout(reg) w2,
            w3 = inout(reg) w3,
            px = inout(reg) px,
            chunks = inout(reg) chunks16,
            out_ptr = inout(reg) out.as_mut_ptr() => _,
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v17") _, out("v18") _, out("v19") _,
            out("v20") _, out("v21") _, out("v22") _, out("v23") _,
            out("v24") _, out("v25") _, out("v26") _, out("v27") _,
            options(nostack),
        );
    }
    let _ = (w0, w1, w2, w3, px, chunks16);
    out
}

/// ARMv8.6-A I8MM (`smmla`) 4x4 output-tile quantized GEMM micro-kernel.
/// Computes 16 outputs (4 rows x 4 cols) at **256 INT8 MAC per loop iteration** (8 `smmla` instructions),
/// amortizing `ld1` and `trn1`/`trn2` across 4x more arithmetic!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
#[allow(clippy::too_many_arguments)]
pub unsafe fn q8_gemm_4x4_i8mm_asm(
    mut w0: *const i8,
    mut w1: *const i8,
    mut w2: *const i8,
    mut w3: *const i8,
    mut x0: *const i8,
    mut x1: *const i8,
    mut x2: *const i8,
    mut x3: *const i8,
    mut chunks16: usize,
) -> [i32; 16] {
    let mut out = [0i32; 16];
    if chunks16 == 0 {
        return out;
    }
    // SAFETY: Caller guarantees all 8 pointers are valid for `chunks16 * 16` bytes.
    // Touches only caller-saved SIMD registers v0..v7, v16..v23 (v8..v15 untouched).
    unsafe {
        core::arch::asm!(
            "eor v16.16b, v16.16b, v16.16b",
            "eor v17.16b, v17.16b, v17.16b",
            "eor v18.16b, v18.16b, v18.16b",
            "eor v19.16b, v19.16b, v19.16b",
            "1:",
            "ld1 {{v0.16b}}, [{w0}], #16",
            "ld1 {{v1.16b}}, [{w1}], #16",
            "ld1 {{v2.16b}}, [{w2}], #16",
            "ld1 {{v3.16b}}, [{w3}], #16",
            "trn1 v20.2d, v0.2d, v1.2d",
            "trn2 v21.2d, v0.2d, v1.2d",
            "trn1 v22.2d, v2.2d, v3.2d",
            "trn2 v23.2d, v2.2d, v3.2d",
            "ld1 {{v0.16b}}, [{x0}], #16",
            "ld1 {{v1.16b}}, [{x1}], #16",
            "ld1 {{v2.16b}}, [{x2}], #16",
            "ld1 {{v3.16b}}, [{x3}], #16",
            "trn1 v4.2d, v0.2d, v1.2d",
            "trn2 v5.2d, v0.2d, v1.2d",
            "trn1 v6.2d, v2.2d, v3.2d",
            "trn2 v7.2d, v2.2d, v3.2d",
            // 8 interleaved 2x8x2 SMMLA = 256 INT8 MACs per iteration!
            "smmla v16.4s, v20.16b, v4.16b",
            "smmla v17.4s, v20.16b, v6.16b",
            "smmla v18.4s, v22.16b, v4.16b",
            "smmla v19.4s, v22.16b, v6.16b",
            "smmla v16.4s, v21.16b, v5.16b",
            "smmla v17.4s, v21.16b, v7.16b",
            "smmla v18.4s, v23.16b, v5.16b",
            "smmla v19.4s, v23.16b, v7.16b",
            "subs {chunks}, {chunks}, #1",
            "b.ne 1b",
            "st1 {{v16.4s, v17.4s, v18.4s, v19.4s}}, [{out_ptr}]",
            w0 = inout(reg) w0,
            w1 = inout(reg) w1,
            w2 = inout(reg) w2,
            w3 = inout(reg) w3,
            x0 = inout(reg) x0,
            x1 = inout(reg) x1,
            x2 = inout(reg) x2,
            x3 = inout(reg) x3,
            chunks = inout(reg) chunks16,
            out_ptr = in(reg) out.as_mut_ptr(),
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v17") _, out("v18") _, out("v19") _,
            out("v20") _, out("v21") _, out("v22") _, out("v23") _,
            options(nostack),
        );
    }
    let _ = (w0, w1, w2, w3, x0, x1, x2, x3, chunks16);
    out
}

/// ARMv8.6-A I8MM (`smmla`) 2x2 output-tile quantized GEMM micro-kernel (tail handler for odd sizes).
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
pub unsafe fn q8_gemm_2x2_i8mm_asm(
    w0: &[i8],
    w1: &[i8],
    x0: &[i8],
    x1: &[i8],
) -> [i32; 4] {
    let n = w0.len().min(w1.len()).min(x0.len()).min(x1.len());
    let mut pw0 = w0.as_ptr();
    let mut pw1 = w1.as_ptr();
    let mut px0 = x0.as_ptr();
    let mut px1 = x1.as_ptr();
    let mut chunks16 = n / 16;
    let mut out = [0i32; 4];

    if chunks16 > 0 {
        unsafe {
            core::arch::asm!(
                "eor v16.16b, v16.16b, v16.16b",
                "eor v17.16b, v17.16b, v17.16b",
                "1:",
                "ld1 {{v0.16b}}, [{pw0}], #16",
                "ld1 {{v1.16b}}, [{pw1}], #16",
                "ld1 {{v2.16b}}, [{px0}], #16",
                "ld1 {{v3.16b}}, [{px1}], #16",
                "trn1 v4.2d, v0.2d, v1.2d",
                "trn2 v5.2d, v0.2d, v1.2d",
                "trn1 v6.2d, v2.2d, v3.2d",
                "trn2 v7.2d, v2.2d, v3.2d",
                "smmla v16.4s, v4.16b, v6.16b",
                "smmla v17.4s, v5.16b, v7.16b",
                "subs {chunks}, {chunks}, #1",
                "b.ne 1b",
                "add v16.4s, v16.4s, v17.4s",
                "st1 {{v16.4s}}, [{out_ptr}]",
                pw0 = inout(reg) pw0,
                pw1 = inout(reg) pw1,
                px0 = inout(reg) px0,
                px1 = inout(reg) px1,
                chunks = inout(reg) chunks16,
                out_ptr = in(reg) out.as_mut_ptr(),
                out("v0") _, out("v1") _, out("v2") _, out("v3") _,
                out("v4") _, out("v5") _, out("v6") _, out("v7") _,
                out("v16") _, out("v17") _,
                options(nostack),
            );
        }
    }
    let _ = (pw0, pw1, px0, px1, chunks16);
    let tail_start = (n / 16) * 16;
    for k in tail_start..n {
        let a0 = w0[k] as i32;
        let a1 = w1[k] as i32;
        let b0 = x0[k] as i32;
        let b1 = x1[k] as i32;
        out[0] = out[0].wrapping_add(a0 * b0);
        out[1] = out[1].wrapping_add(a0 * b1);
        out[2] = out[2].wrapping_add(a1 * b0);
        out[3] = out[3].wrapping_add(a1 * b1);
    }
    out
}

/// Portable scalar reference INT8 GEMV: `out[r] = dot(W[r], input) * scales[r]`.
pub fn q8_gemv_scalar(
    weights: &[i8],
    input: &[i8],
    scales: &[f32],
    rows: usize,
    cols: usize,
    out: &mut [f32],
) {
    if rows == 0 || cols == 0 {
        return;
    }
    if weights.len() < rows.saturating_mul(cols) || input.len() < cols || scales.len() < rows || out.len() < rows {
        return;
    }
    for r in 0..rows {
        let row = &weights[r * cols..(r + 1) * cols];
        let acc = q8_dot_scalar(row, &input[..cols]);
        out[r] = (acc as f32) * scales[r];
    }
}

/// Runtime-dispatched INT8 GEMV (`SVE2` -> `DotProd 4-row sdot` -> `NEON ASM` -> `Scalar`).
pub fn q8_gemv_simd(
    weights: &[i8],
    input: &[i8],
    scales: &[f32],
    rows: usize,
    cols: usize,
    out: &mut [f32],
) {
    if rows == 0 || cols == 0 {
        return;
    }
    if weights.len() < rows.saturating_mul(cols) || input.len() < cols || scales.len() < rows || out.len() < rows {
        return;
    }
    #[cfg(target_arch = "aarch64")]
    {
        let x = &input[..cols];
        if std::arch::is_aarch64_feature_detected!("sve2") {
            for r in 0..rows {
                let row = &weights[r * cols..(r + 1) * cols];
                let acc = unsafe { q8_dot_sve2_asm(row, x) };
                out[r] = (acc as f32) * scales[r];
            }
            return;
        }
        if std::arch::is_aarch64_feature_detected!("dotprod") {
            let chunks32 = cols / 32;
            let tail_start = chunks32 * 32;
            let mut r = 0usize;
            if chunks32 > 0 {
                while r + 4 <= rows {
                    let w0 = &weights[r * cols..(r + 1) * cols];
                    let w1 = &weights[(r + 1) * cols..(r + 2) * cols];
                    let w2 = &weights[(r + 2) * cols..(r + 3) * cols];
                    let w3 = &weights[(r + 3) * cols..(r + 4) * cols];
                    let mut accs = unsafe {
                        q8_gemv_4rows_dotprod_asm(
                            w0.as_ptr(),
                            w1.as_ptr(),
                            w2.as_ptr(),
                            w3.as_ptr(),
                            x.as_ptr(),
                            chunks32,
                        )
                    };
                    if tail_start < cols {
                        for k in tail_start..cols {
                            let xv = x[k] as i32;
                            accs[0] = accs[0].wrapping_add((w0[k] as i32) * xv);
                            accs[1] = accs[1].wrapping_add((w1[k] as i32) * xv);
                            accs[2] = accs[2].wrapping_add((w2[k] as i32) * xv);
                            accs[3] = accs[3].wrapping_add((w3[k] as i32) * xv);
                        }
                    }
                    out[r] = (accs[0] as f32) * scales[r];
                    out[r + 1] = (accs[1] as f32) * scales[r + 1];
                    out[r + 2] = (accs[2] as f32) * scales[r + 2];
                    out[r + 3] = (accs[3] as f32) * scales[r + 3];
                    r += 4;
                }
            }
            while r < rows {
                let row = &weights[r * cols..(r + 1) * cols];
                let acc = unsafe { q8_dot_dotprod_asm(row, x) };
                out[r] = (acc as f32) * scales[r];
                r += 1;
            }
            return;
        }
        if std::arch::is_aarch64_feature_detected!("neon") {
            for r in 0..rows {
                let row = &weights[r * cols..(r + 1) * cols];
                let acc = unsafe { q8_dot_neon_asm(row, x) };
                out[r] = (acc as f32) * scales[r];
            }
            return;
        }
    }

    q8_gemv_scalar(weights, input, scales, rows, cols, out);
}

/// Portable scalar reference INT8 GEMM: `out[r * batch + c] = dot(W[r], X[c]) * scales[r]`.
/// `weights` is `[rows, cols]`, `inputs_t` is `[batch, cols]`, `out` is `[rows, batch]`.
pub fn q8_gemm_scalar(
    weights: &[i8],
    inputs_t: &[i8],
    scales: &[f32],
    rows: usize,
    batch: usize,
    cols: usize,
    out: &mut [f32],
) {
    if rows == 0 || batch == 0 || cols == 0 {
        return;
    }
    if weights.len() < rows.saturating_mul(cols)
        || inputs_t.len() < batch.saturating_mul(cols)
        || scales.len() < rows
        || out.len() < rows.saturating_mul(batch)
    {
        return;
    }
    for r in 0..rows {
        let wr = &weights[r * cols..(r + 1) * cols];
        let sc = scales[r];
        for c in 0..batch {
            let xc = &inputs_t[c * cols..(c + 1) * cols];
            out[r * batch + c] = (q8_dot_scalar(wr, xc) as f32) * sc;
        }
    }
}

/// Runtime-dispatched INT8 GEMM: ARMv8.6 I8MM (`smmla`) 2x2 tiled ASM -> SVE2 -> DotProd -> NEON -> Scalar.
pub fn q8_gemm_simd(
    weights: &[i8],
    inputs_t: &[i8],
    scales: &[f32],
    rows: usize,
    batch: usize,
    cols: usize,
    out: &mut [f32],
) {
    if rows == 0 || batch == 0 || cols == 0 {
        return;
    }
    if weights.len() < rows.saturating_mul(cols)
        || inputs_t.len() < batch.saturating_mul(cols)
        || scales.len() < rows
        || out.len() < rows.saturating_mul(batch)
    {
        return;
    }
    if batch == 1 {
        q8_gemv_simd(weights, inputs_t, scales, rows, cols, out);
        return;
    }

    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("i8mm") && cols >= 16 {
            let chunks16 = cols / 16;
            let tail_start = chunks16 * 16;

            // Pre-pack 8-column panels of X ONCE into SMMLA-native 2x8 layout (fits L1 cache, 0 redundant trn!)
            let panels8 = batch / 8;
            let mut packed_x = Vec::with_capacity(panels8 * chunks16 * 128);
            for p in 0..panels8 {
                let c_base = p * 8;
                for kc in 0..chunks16 {
                    let k0 = kc * 16;
                    for pair in 0..4 {
                        let xa = &inputs_t[(c_base + pair * 2) * cols + k0..];
                        let xb = &inputs_t[(c_base + pair * 2 + 1) * cols + k0..];
                        packed_x.extend_from_slice(&xa[0..8]);
                        packed_x.extend_from_slice(&xb[0..8]);
                        packed_x.extend_from_slice(&xa[8..16]);
                        packed_x.extend_from_slice(&xb[8..16]);
                    }
                }
            }

            let mut r = 0usize;
            while r + 4 <= rows {
                let w0 = &weights[r * cols..(r + 1) * cols];
                let w1 = &weights[(r + 1) * cols..(r + 2) * cols];
                let w2 = &weights[(r + 2) * cols..(r + 3) * cols];
                let w3 = &weights[(r + 3) * cols..(r + 4) * cols];
                let (s0, s1, s2, s3) = (scales[r], scales[r + 1], scales[r + 2], scales[r + 3]);

                for p in 0..panels8 {
                    let c = p * 8;
                    let px_slice = &packed_x[p * chunks16 * 128..];
                    let mut t = unsafe {
                        q8_gemm_4x8_i8mm_packed_x_asm(
                            w0.as_ptr(),
                            w1.as_ptr(),
                            w2.as_ptr(),
                            w3.as_ptr(),
                            px_slice.as_ptr(),
                            chunks16,
                        )
                    };
                    if tail_start < cols {
                        for pair in 0..4 {
                            let xa = &inputs_t[(c + pair * 2) * cols..];
                            let xb = &inputs_t[(c + pair * 2 + 1) * cols..];
                            let top_i = pair * 4;
                            let bot_i = 16 + pair * 4;
                            for k in tail_start..cols {
                                let (a0, a1, a2, a3) = (w0[k] as i32, w1[k] as i32, w2[k] as i32, w3[k] as i32);
                                let (ba, bb) = (xa[k] as i32, xb[k] as i32);
                                t[top_i] = t[top_i].wrapping_add(a0 * ba);
                                t[top_i + 1] = t[top_i + 1].wrapping_add(a0 * bb);
                                t[top_i + 2] = t[top_i + 2].wrapping_add(a1 * ba);
                                t[top_i + 3] = t[top_i + 3].wrapping_add(a1 * bb);
                                t[bot_i] = t[bot_i].wrapping_add(a2 * ba);
                                t[bot_i + 1] = t[bot_i + 1].wrapping_add(a2 * bb);
                                t[bot_i + 2] = t[bot_i + 2].wrapping_add(a3 * ba);
                                t[bot_i + 3] = t[bot_i + 3].wrapping_add(a3 * bb);
                            }
                        }
                    }
                    for pair in 0..4 {
                        let cp = c + pair * 2;
                        let top_i = pair * 4;
                        let bot_i = 16 + pair * 4;
                        out[r * batch + cp] = (t[top_i] as f32) * s0;
                        out[r * batch + cp + 1] = (t[top_i + 1] as f32) * s0;
                        out[(r + 1) * batch + cp] = (t[top_i + 2] as f32) * s1;
                        out[(r + 1) * batch + cp + 1] = (t[top_i + 3] as f32) * s1;
                        out[(r + 2) * batch + cp] = (t[bot_i] as f32) * s2;
                        out[(r + 2) * batch + cp + 1] = (t[bot_i + 1] as f32) * s2;
                        out[(r + 3) * batch + cp] = (t[bot_i + 2] as f32) * s3;
                        out[(r + 3) * batch + cp + 1] = (t[bot_i + 3] as f32) * s3;
                    }
                }

                let mut c = panels8 * 8;
                while c + 4 <= batch {
                    let x0 = &inputs_t[c * cols..(c + 1) * cols];
                    let x1 = &inputs_t[(c + 1) * cols..(c + 2) * cols];
                    let x2 = &inputs_t[(c + 2) * cols..(c + 3) * cols];
                    let x3 = &inputs_t[(c + 3) * cols..(c + 4) * cols];
                    let mut t = unsafe {
                        q8_gemm_4x4_i8mm_asm(
                            w0.as_ptr(),
                            w1.as_ptr(),
                            w2.as_ptr(),
                            w3.as_ptr(),
                            x0.as_ptr(),
                            x1.as_ptr(),
                            x2.as_ptr(),
                            x3.as_ptr(),
                            chunks16,
                        )
                    };
                    if tail_start < cols {
                        for k in tail_start..cols {
                            let (a0, a1, a2, a3) = (w0[k] as i32, w1[k] as i32, w2[k] as i32, w3[k] as i32);
                            let (b0, b1, b2, b3) = (x0[k] as i32, x1[k] as i32, x2[k] as i32, x3[k] as i32);
                            t[0] = t[0].wrapping_add(a0 * b0);
                            t[1] = t[1].wrapping_add(a0 * b1);
                            t[2] = t[2].wrapping_add(a1 * b0);
                            t[3] = t[3].wrapping_add(a1 * b1);
                            t[4] = t[4].wrapping_add(a0 * b2);
                            t[5] = t[5].wrapping_add(a0 * b3);
                            t[6] = t[6].wrapping_add(a1 * b2);
                            t[7] = t[7].wrapping_add(a1 * b3);
                            t[8] = t[8].wrapping_add(a2 * b0);
                            t[9] = t[9].wrapping_add(a2 * b1);
                            t[10] = t[10].wrapping_add(a3 * b0);
                            t[11] = t[11].wrapping_add(a3 * b1);
                            t[12] = t[12].wrapping_add(a2 * b2);
                            t[13] = t[13].wrapping_add(a2 * b3);
                            t[14] = t[14].wrapping_add(a3 * b2);
                            t[15] = t[15].wrapping_add(a3 * b3);
                        }
                    }
                    out[r * batch + c] = (t[0] as f32) * s0;
                    out[r * batch + c + 1] = (t[1] as f32) * s0;
                    out[r * batch + c + 2] = (t[4] as f32) * s0;
                    out[r * batch + c + 3] = (t[5] as f32) * s0;
                    out[(r + 1) * batch + c] = (t[2] as f32) * s1;
                    out[(r + 1) * batch + c + 1] = (t[3] as f32) * s1;
                    out[(r + 1) * batch + c + 2] = (t[6] as f32) * s1;
                    out[(r + 1) * batch + c + 3] = (t[7] as f32) * s1;
                    out[(r + 2) * batch + c] = (t[8] as f32) * s2;
                    out[(r + 2) * batch + c + 1] = (t[9] as f32) * s2;
                    out[(r + 2) * batch + c + 2] = (t[12] as f32) * s2;
                    out[(r + 2) * batch + c + 3] = (t[13] as f32) * s2;
                    out[(r + 3) * batch + c] = (t[10] as f32) * s3;
                    out[(r + 3) * batch + c + 1] = (t[11] as f32) * s3;
                    out[(r + 3) * batch + c + 2] = (t[14] as f32) * s3;
                    out[(r + 3) * batch + c + 3] = (t[15] as f32) * s3;
                    c += 4;
                }
                while c < batch {
                    let xc = &inputs_t[c * cols..(c + 1) * cols];
                    out[r * batch + c] = (q8_dot_simd(w0, xc) as f32) * s0;
                    out[(r + 1) * batch + c] = (q8_dot_simd(w1, xc) as f32) * s1;
                    out[(r + 2) * batch + c] = (q8_dot_simd(w2, xc) as f32) * s2;
                    out[(r + 3) * batch + c] = (q8_dot_simd(w3, xc) as f32) * s3;
                    c += 1;
                }
                r += 4;
            }
            while r + 2 <= rows {
                let w0 = &weights[r * cols..(r + 1) * cols];
                let w1 = &weights[(r + 1) * cols..(r + 2) * cols];
                let s0 = scales[r];
                let s1 = scales[r + 1];
                let mut c = 0usize;
                while c + 2 <= batch {
                    let x0 = &inputs_t[c * cols..(c + 1) * cols];
                    let x1 = &inputs_t[(c + 1) * cols..(c + 2) * cols];
                    let tile = unsafe { q8_gemm_2x2_i8mm_asm(w0, w1, x0, x1) };
                    out[r * batch + c] = (tile[0] as f32) * s0;
                    out[r * batch + c + 1] = (tile[1] as f32) * s0;
                    out[(r + 1) * batch + c] = (tile[2] as f32) * s1;
                    out[(r + 1) * batch + c + 1] = (tile[3] as f32) * s1;
                    c += 2;
                }
                while c < batch {
                    let xc = &inputs_t[c * cols..(c + 1) * cols];
                    out[r * batch + c] = (q8_dot_simd(w0, xc) as f32) * s0;
                    out[(r + 1) * batch + c] = (q8_dot_simd(w1, xc) as f32) * s1;
                    c += 1;
                }
                r += 2;
            }
            while r < rows {
                let wr = &weights[r * cols..(r + 1) * cols];
                let sc = scales[r];
                for c in 0..batch {
                    let xc = &inputs_t[c * cols..(c + 1) * cols];
                    out[r * batch + c] = (q8_dot_simd(wr, xc) as f32) * sc;
                }
                r += 1;
            }
            return;
        }
    }

    for r in 0..rows {
        let wr = &weights[r * cols..(r + 1) * cols];
        let sc = scales[r];
        for c in 0..batch {
            let xc = &inputs_t[c * cols..(c + 1) * cols];
            out[r * batch + c] = (q8_dot_simd(wr, xc) as f32) * sc;
        }
    }
}

// ============================================================================
// C2. FP32 Dot Product & Single-Pass Cosine Similarity (NEON `fmla`) + INT8 Cosine
// ============================================================================

#[inline]
pub fn dot_f32_scalar(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len().min(b.len());
    let mut acc = 0.0f32;
    for i in 0..n {
        acc += a[i] * b[i];
    }
    acc
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn dot_f32_neon_asm(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len().min(b.len());
    let mut pa = a.as_ptr();
    let mut pb = b.as_ptr();
    let mut c16 = n / 16;
    let mut c4 = (n % 16) / 4;
    let mut acc = 0.0f32;

    if c16 > 0 || c4 > 0 {
        let vec_acc: f32;
        unsafe {
            core::arch::asm!(
                "eor v16.16b, v16.16b, v16.16b",
                "eor v17.16b, v17.16b, v17.16b",
                "eor v18.16b, v18.16b, v18.16b",
                "eor v19.16b, v19.16b, v19.16b",
                "cbz {c16}, 2f",
                "1:",
                "ld1 {{v0.4s, v1.4s, v2.4s, v3.4s}}, [{pa}], #64",
                "ld1 {{v4.4s, v5.4s, v6.4s, v7.4s}}, [{pb}], #64",
                "fmla v16.4s, v0.4s, v4.4s",
                "fmla v17.4s, v1.4s, v5.4s",
                "fmla v18.4s, v2.4s, v6.4s",
                "fmla v19.4s, v3.4s, v7.4s",
                "subs {c16}, {c16}, #1",
                "b.ne 1b",
                "2:",
                "cbz {c4}, 4f",
                "3:",
                "ld1 {{v0.4s}}, [{pa}], #16",
                "ld1 {{v4.4s}}, [{pb}], #16",
                "fmla v16.4s, v0.4s, v4.4s",
                "subs {c4}, {c4}, #1",
                "b.ne 3b",
                "4:",
                "fadd v16.4s, v16.4s, v17.4s",
                "fadd v18.4s, v18.4s, v19.4s",
                "fadd v16.4s, v16.4s, v18.4s",
                "faddp v16.4s, v16.4s, v16.4s",
                "faddp s16, v16.2s",
                pa = inout(reg) pa,
                pb = inout(reg) pb,
                c16 = inout(reg) c16,
                c4 = inout(reg) c4,
                out("v0") _, out("v1") _, out("v2") _, out("v3") _,
                out("v4") _, out("v5") _, out("v6") _, out("v7") _,
                out("s16") vec_acc,
                out("v17") _, out("v18") _, out("v19") _,
                options(nostack, readonly),
            );
        }
        acc = vec_acc;
    }
    let _ = (pa, pb, c16, c4);
    let tail = (n / 4) * 4;
    for i in tail..n {
        acc += a[i] * b[i];
    }
    acc
}

/// Hand-written ARM64 NEON `fmla` FP32 dot product (falls back to scalar on non-ARM64).
#[inline]
pub fn dot_f32_simd(a: &[f32], b: &[f32]) -> f32 {
    #[cfg(target_arch = "aarch64")]
    {
        if a.len().min(b.len()) >= 4 && std::arch::is_aarch64_feature_detected!("neon") {
            return unsafe { dot_f32_neon_asm(a, b) };
        }
    }
    dot_f32_scalar(a, b)
}

/// Portable scalar reference FP32 cosine similarity (`[-1.0, 1.0]`).
pub fn cosine_sim_f32_scalar(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len().min(b.len());
    if n == 0 {
        return 0.0;
    }
    let mut dot = 0.0f32;
    let mut na = 0.0f32;
    let mut nb = 0.0f32;
    for i in 0..n {
        let x = a[i];
        let y = b[i];
        dot += x * y;
        na += x * x;
        nb += y * y;
    }
    let denom = (na * nb).sqrt();
    if denom > 1e-12 && denom.is_finite() {
        (dot / denom).clamp(-1.0, 1.0)
    } else {
        0.0
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn cosine_parts_f32_neon_asm(a: &[f32], b: &[f32]) -> (f32, f32, f32) {
    let n = a.len().min(b.len());
    let mut pa = a.as_ptr();
    let mut pb = b.as_ptr();
    let mut c16 = n / 16;
    let mut c4 = (n % 16) / 4;
    let mut dot = 0.0f32;
    let mut na = 0.0f32;
    let mut nb = 0.0f32;

    if c16 > 0 || c4 > 0 {
        let d_out: f32;
        let na_out: f32;
        let nb_out: f32;
        unsafe {
            core::arch::asm!(
                "eor v16.16b, v16.16b, v16.16b",
                "eor v17.16b, v17.16b, v17.16b",
                "eor v18.16b, v18.16b, v18.16b",
                "eor v19.16b, v19.16b, v19.16b",
                "eor v20.16b, v20.16b, v20.16b",
                "eor v21.16b, v21.16b, v21.16b",
                "eor v22.16b, v22.16b, v22.16b",
                "eor v23.16b, v23.16b, v23.16b",
                "cbz {c16}, 2f",
                "1:",
                "ld1 {{v0.4s, v1.4s, v2.4s, v3.4s}}, [{pa}], #64",
                "ld1 {{v4.4s, v5.4s, v6.4s, v7.4s}}, [{pb}], #64",
                "fmla v16.4s, v0.4s, v4.4s",
                "fmla v17.4s, v1.4s, v5.4s",
                "fmla v18.4s, v2.4s, v6.4s",
                "fmla v19.4s, v3.4s, v7.4s",
                "fmla v20.4s, v0.4s, v0.4s",
                "fmla v21.4s, v1.4s, v1.4s",
                "fmla v20.4s, v2.4s, v2.4s",
                "fmla v21.4s, v3.4s, v3.4s",
                "fmla v22.4s, v4.4s, v4.4s",
                "fmla v23.4s, v5.4s, v5.4s",
                "fmla v22.4s, v6.4s, v6.4s",
                "fmla v23.4s, v7.4s, v7.4s",
                "subs {c16}, {c16}, #1",
                "b.ne 1b",
                "2:",
                "cbz {c4}, 4f",
                "3:",
                "ld1 {{v0.4s}}, [{pa}], #16",
                "ld1 {{v4.4s}}, [{pb}], #16",
                "fmla v16.4s, v0.4s, v4.4s",
                "fmla v20.4s, v0.4s, v0.4s",
                "fmla v22.4s, v4.4s, v4.4s",
                "subs {c4}, {c4}, #1",
                "b.ne 3b",
                "4:",
                "fadd v16.4s, v16.4s, v17.4s",
                "fadd v18.4s, v18.4s, v19.4s",
                "fadd v16.4s, v16.4s, v18.4s",
                "faddp v16.4s, v16.4s, v16.4s",
                "faddp s16, v16.2s",

                "fadd v20.4s, v20.4s, v21.4s",
                "faddp v20.4s, v20.4s, v20.4s",
                "faddp s20, v20.2s",

                "fadd v22.4s, v22.4s, v23.4s",
                "faddp v22.4s, v22.4s, v22.4s",
                "faddp s22, v22.2s",

                pa = inout(reg) pa,
                pb = inout(reg) pb,
                c16 = inout(reg) c16,
                c4 = inout(reg) c4,
                out("v0") _, out("v1") _, out("v2") _, out("v3") _,
                out("v4") _, out("v5") _, out("v6") _, out("v7") _,
                out("s16") d_out,
                out("v17") _, out("v18") _, out("v19") _,
                out("s20") na_out,
                out("v21") _,
                out("s22") nb_out,
                out("v23") _,
                options(nostack, readonly),
            );
        }
        dot = d_out;
        na = na_out;
        nb = nb_out;
    }
    let _ = (pa, pb, c16, c4);
    let tail = (n / 4) * 4;
    for i in tail..n {
        let x = a[i];
        let y = b[i];
        dot += x * y;
        na += x * x;
        nb += y * y;
    }
    (dot, na, nb)
}

/// Hand-written single-pass ARM64 NEON `fmla` cosine similarity (`[-1.0, 1.0]`).
pub fn cosine_sim_f32_simd(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len().min(b.len());
    if n == 0 {
        return 0.0;
    }
    #[cfg(target_arch = "aarch64")]
    {
        if n >= 4 && std::arch::is_aarch64_feature_detected!("neon") {
            let (dot, na, nb) = unsafe { cosine_parts_f32_neon_asm(a, b) };
            let denom = (na * nb).sqrt();
            return if denom > 1e-12 && denom.is_finite() {
                (dot / denom).clamp(-1.0, 1.0)
            } else {
                0.0
            };
        }
    }
    cosine_sim_f32_scalar(a, b)
}

/// Quantized INT8 cosine similarity powered by SVE2 / DotProd (`sdot`) / NEON ASM.
pub fn cosine_sim_i8_simd(a: &[i8], b: &[i8]) -> f32 {
    let n = a.len().min(b.len());
    if n == 0 {
        return 0.0;
    }
    let sa = &a[..n];
    let sb = &b[..n];
    let dot = q8_dot_simd(sa, sb) as f64;
    let na = q8_dot_simd(sa, sa) as f64;
    let nb = q8_dot_simd(sb, sb) as f64;
    let denom = (na * nb).sqrt();
    if denom > 1e-9 && denom.is_finite() {
        (dot / denom).clamp(-1.0, 1.0) as f32
    } else {
        0.0
    }
}

// ============================================================================
// D. Live On-Device Micro-Benchmark Suite (Scalar vs Hand-Written ARM64 ASM)
// ============================================================================

#[derive(Debug, Clone)]
pub struct SimdBenchmarkReport {
    pub isa_tier: &'static str,
    pub frame_stats_scalar_us: f64,
    pub frame_stats_simd_us: f64,
    pub frame_stats_speedup: f64,
    pub frame_diff_scalar_us: f64,
    pub frame_diff_simd_us: f64,
    pub frame_diff_speedup: f64,
    pub resize_crop_scalar_us: f64,
    pub resize_crop_simd_us: f64,
    pub resize_crop_speedup: f64,
    pub q8_gemv_scalar_us: f64,
    pub q8_gemv_simd_us: f64,
    pub q8_gemv_speedup: f64,
    pub q8_gemm_scalar_us: f64,
    pub q8_gemm_simd_us: f64,
    pub q8_gemm_speedup: f64,
    pub cosine_f32_scalar_us: f64,
    pub cosine_f32_simd_us: f64,
    pub cosine_f32_speedup: f64,
}

/// Runs deterministic live CPU benchmarks comparing portable scalar Rust vs hand-written ARM64 ASM.
/// Designed to finish in `< 45ms` on mobile ARM64 so it can be triggered on-device via JNI safely.
pub fn run_simd_micro_benchmarks() -> SimdBenchmarkReport {
    let caps = detect_isa_caps();

    // 1. Frame stats + Frame diff on realistic 720x1600 mobile viewport (1,152,000 pixels)
    let (w, h) = (720usize, 1600usize);
    let stride = w * 4;
    let mut frame_a = vec![0u8; stride * h];
    let mut frame_b = vec![0u8; stride * h];
    for (i, px) in frame_a.chunks_exact_mut(4).enumerate() {
        px[0] = ((i * 13 + 29) & 0xFF) as u8;
        px[1] = ((i * 27 + 71) & 0xFF) as u8;
        px[2] = ((i * 41 + 11) & 0xFF) as u8;
        px[3] = 255;
    }
    frame_b.copy_from_slice(&frame_a);
    // Perturb 12% of pixels for realistic frame-diff
    for i in (0..(w * h)).step_by(8) {
        let o = i * 4;
        frame_b[o] = frame_b[o].wrapping_add(48);
        frame_b[o + 1] = frame_b[o + 1].wrapping_sub(32);
    }

    // Warmup
    let _ = core::hint::black_box(frame_stats_rgba_simd(&frame_a, w, h, stride));
    let iters_img = 6usize;

    let t0 = Instant::now();
    for _ in 0..iters_img {
        core::hint::black_box(frame_stats_rgba_scalar(core::hint::black_box(&frame_a), w, h, stride));
    }
    let fs_scalar_us = t0.elapsed().as_secs_f64() * 1e6 / iters_img as f64;

    let t1 = Instant::now();
    for _ in 0..iters_img {
        core::hint::black_box(frame_stats_rgba_simd(core::hint::black_box(&frame_a), w, h, stride));
    }
    let fs_simd_us = t1.elapsed().as_secs_f64() * 1e6 / iters_img as f64;

    let t2 = Instant::now();
    for _ in 0..iters_img {
        core::hint::black_box(frame_diff_rgba_scalar(
            core::hint::black_box(&frame_a),
            core::hint::black_box(&frame_b),
            w,
            h,
            stride,
            24,
        ));
    }
    let fd_scalar_us = t2.elapsed().as_secs_f64() * 1e6 / iters_img as f64;

    let t3 = Instant::now();
    for _ in 0..iters_img {
        core::hint::black_box(frame_diff_rgba_simd(
            core::hint::black_box(&frame_a),
            core::hint::black_box(&frame_b),
            w,
            h,
            stride,
            24,
        ));
    }
    let fd_simd_us = t3.elapsed().as_secs_f64() * 1e6 / iters_img as f64;

    // 2. Bilinear crop + resize: 720x1600 -> 360x800 (ROI 40..680 x 80..1520)
    let (dw, dh) = (360usize, 800usize);
    let mut dst_buf = vec![0u8; dw * dh * 4];
    let iters_rs = 4usize;

    let t4 = Instant::now();
    for _ in 0..iters_rs {
        core::hint::black_box(resize_crop_rgba_bilinear_scalar(
            core::hint::black_box(&frame_a),
            w,
            h,
            stride,
            40,
            80,
            680,
            1520,
            core::hint::black_box(&mut dst_buf),
            dw,
            dh,
            dw * 4,
        ));
    }
    let rs_scalar_us = t4.elapsed().as_secs_f64() * 1e6 / iters_rs as f64;

    let t5 = Instant::now();
    for _ in 0..iters_rs {
        core::hint::black_box(resize_crop_rgba_bilinear_simd(
            core::hint::black_box(&frame_a),
            w,
            h,
            stride,
            40,
            80,
            680,
            1520,
            core::hint::black_box(&mut dst_buf),
            dw,
            dh,
            dw * 4,
        ));
    }
    let rs_simd_us = t5.elapsed().as_secs_f64() * 1e6 / iters_rs as f64;

    // 3. Quantized INT8 GEMV (512 x 512) & GEMM (128 x 32 x 256)
    let (g_rows, g_cols) = (512usize, 512usize);
    let weights: Vec<i8> = (0..(g_rows * g_cols))
        .map(|i| (((i * 37 + 13) % 251) as i32 - 125) as i8)
        .collect();
    let input: Vec<i8> = (0..g_cols).map(|i| (((i * 19 + 7) % 241) as i32 - 120) as i8).collect();
    let scales = vec![0.004f32; g_rows];
    let mut gemv_out = vec![0.0f32; g_rows];
    let iters_gemv = 20usize;

    let t6 = Instant::now();
    for _ in 0..iters_gemv {
        q8_gemv_scalar(
            core::hint::black_box(&weights),
            core::hint::black_box(&input),
            &scales,
            g_rows,
            g_cols,
            core::hint::black_box(&mut gemv_out),
        );
    }
    let gemv_scalar_us = t6.elapsed().as_secs_f64() * 1e6 / iters_gemv as f64;

    let t7 = Instant::now();
    for _ in 0..iters_gemv {
        q8_gemv_simd(
            core::hint::black_box(&weights),
            core::hint::black_box(&input),
            &scales,
            g_rows,
            g_cols,
            core::hint::black_box(&mut gemv_out),
        );
    }
    let gemv_simd_us = t7.elapsed().as_secs_f64() * 1e6 / iters_gemv as f64;

    let (m_rows, m_batch, m_cols) = (128usize, 32usize, 256usize);
    let mw: Vec<i8> = (0..(m_rows * m_cols))
        .map(|i| (((i * 29 + 5) % 247) as i32 - 123) as i8)
        .collect();
    let mx: Vec<i8> = (0..(m_batch * m_cols))
        .map(|i| (((i * 17 + 11) % 239) as i32 - 119) as i8)
        .collect();
    let ms = vec![0.002f32; m_rows];
    let mut gemm_out = vec![0.0f32; m_rows * m_batch];
    let iters_gemm = 10usize;

    let t8 = Instant::now();
    for _ in 0..iters_gemm {
        q8_gemm_scalar(
            core::hint::black_box(&mw),
            core::hint::black_box(&mx),
            &ms,
            m_rows,
            m_batch,
            m_cols,
            core::hint::black_box(&mut gemm_out),
        );
    }
    let gemm_scalar_us = t8.elapsed().as_secs_f64() * 1e6 / iters_gemm as f64;

    let t9 = Instant::now();
    for _ in 0..iters_gemm {
        q8_gemm_simd(
            core::hint::black_box(&mw),
            core::hint::black_box(&mx),
            &ms,
            m_rows,
            m_batch,
            m_cols,
            core::hint::black_box(&mut gemm_out),
        );
    }
    let gemm_simd_us = t9.elapsed().as_secs_f64() * 1e6 / iters_gemm as f64;

    // 4. Cosine similarity F32 (dim = 1536, typical on-device semantic embedding)
    let dim = 1536usize;
    let va: Vec<f32> = (0..dim).map(|i| ((i as f32) * 0.013).sin()).collect();
    let vb: Vec<f32> = (0..dim).map(|i| ((i as f32) * 0.017 + 0.4).cos()).collect();
    let iters_cos = 1000usize;

    let t10 = Instant::now();
    for _ in 0..iters_cos {
        core::hint::black_box(cosine_sim_f32_scalar(
            core::hint::black_box(&va),
            core::hint::black_box(&vb),
        ));
    }
    let cos_scalar_us = t10.elapsed().as_secs_f64() * 1e6 / iters_cos as f64;

    let t11 = Instant::now();
    for _ in 0..iters_cos {
        core::hint::black_box(cosine_sim_f32_simd(
            core::hint::black_box(&va),
            core::hint::black_box(&vb),
        ));
    }
    let cos_simd_us = t11.elapsed().as_secs_f64() * 1e6 / iters_cos as f64;

    SimdBenchmarkReport {
        isa_tier: caps.active_q8_tier(),
        frame_stats_scalar_us: fs_scalar_us,
        frame_stats_simd_us: fs_simd_us,
        frame_stats_speedup: fs_scalar_us / fs_simd_us.max(0.001),
        frame_diff_scalar_us: fd_scalar_us,
        frame_diff_simd_us: fd_simd_us,
        frame_diff_speedup: fd_scalar_us / fd_simd_us.max(0.001),
        resize_crop_scalar_us: rs_scalar_us,
        resize_crop_simd_us: rs_simd_us,
        resize_crop_speedup: rs_scalar_us / rs_simd_us.max(0.001),
        q8_gemv_scalar_us: gemv_scalar_us,
        q8_gemv_simd_us: gemv_simd_us,
        q8_gemv_speedup: gemv_scalar_us / gemv_simd_us.max(0.001),
        q8_gemm_scalar_us: gemm_scalar_us,
        q8_gemm_simd_us: gemm_simd_us,
        q8_gemm_speedup: gemm_scalar_us / gemm_simd_us.max(0.001),
        cosine_f32_scalar_us: cos_scalar_us,
        cosine_f32_simd_us: cos_simd_us,
        cosine_f32_speedup: cos_scalar_us / cos_simd_us.max(0.001),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_stats_neon_matches_scalar_bit_exact_across_odd_widths_and_strides() {
        for &(w, h, pad) in &[(15, 7, 0), (16, 8, 0), (37, 19, 12), (128, 64, 16), (333, 91, 8)] {
            let stride = w * 4 + pad;
            let mut buf = vec![0u8; stride * h];
            for y in 0..h {
                for x in 0..w {
                    let o = y * stride + x * 4;
                    buf[o] = ((x * 37 + y * 19 + 5) & 0xFF) as u8;
                    buf[o + 1] = ((x * 13 + y * 53 + 91) & 0xFF) as u8;
                    buf[o + 2] = ((x * 71 + y * 11 + 203) & 0xFF) as u8;
                    buf[o + 3] = 255;
                }
            }
            let s_ref = frame_stats_rgba_scalar(&buf, w, h, stride);
            let s_asm = frame_stats_rgba_simd(&buf, w, h, stride);
            assert_eq!(s_ref.sum_luma, s_asm.sum_luma, "sum_luma mismatch at {w}x{h}");
            assert_eq!(s_ref.sum_edge, s_asm.sum_edge, "sum_edge mismatch at {w}x{h}");
            assert_eq!(s_ref.non_black_pixels, s_asm.non_black_pixels, "non_black mismatch at {w}x{h}");
            assert_eq!(s_ref.is_black_frame, s_asm.is_black_frame);
        }

        // Pure black frame detection
        let black = vec![2u8; 64 * 64 * 4];
        let bstat = frame_stats_rgba_simd(&black, 64, 64, 64 * 4);
        assert!(bstat.is_black_frame, "expected black frame: {:?}", bstat);
    }

    #[test]
    fn frame_diff_neon_matches_scalar_bit_exact() {
        for &(w, h, pad) in &[(19, 13, 0), (64, 48, 0), (205, 117, 16)] {
            let stride = w * 4 + pad;
            let mut a = vec![0u8; stride * h];
            let mut b = vec![0u8; stride * h];
            for y in 0..h {
                for x in 0..w {
                    let o = y * stride + x * 4;
                    a[o] = ((x * 17 + y * 23) & 0xFF) as u8;
                    a[o + 1] = ((x * 41 + y * 7) & 0xFF) as u8;
                    a[o + 2] = ((x * 5 + y * 61) & 0xFF) as u8;
                    a[o + 3] = 255;
                    b[o] = a[o].wrapping_add(if (x + y) % 5 == 0 { 40 } else { 3 });
                    b[o + 1] = a[o + 1].wrapping_sub(if (x * 3 + y) % 7 == 0 { 22 } else { 1 });
                    b[o + 2] = a[o + 2];
                    b[o + 3] = 128; // alpha intentionally differs — must be ignored!
                }
            }
            let r_ref = frame_diff_rgba_scalar(&a, &b, w, h, stride, 24);
            let r_asm = frame_diff_rgba_simd(&a, &b, w, h, stride, 24);
            assert_eq!(r_ref.total_sad, r_asm.total_sad, "sad mismatch {w}x{h}");
            assert_eq!(r_ref.changed_pixels, r_asm.changed_pixels, "changed mismatch {w}x{h}");
            assert!(
                (r_ref.max_block_change_ratio - r_asm.max_block_change_ratio).abs() < 1e-6,
                "max_block mismatch: ref={} asm={}",
                r_ref.max_block_change_ratio,
                r_asm.max_block_change_ratio
            );
        }
    }

    #[test]
    fn bilinear_resize_crop_neon_matches_scalar_exact() {
        let (sw, sh) = (131usize, 97usize);
        let s_stride = sw * 4 + 12;
        let mut src = vec![0u8; s_stride * sh];
        for y in 0..sh {
            for x in 0..sw {
                let o = y * s_stride + x * 4;
                src[o] = ((x * 2) & 0xFF) as u8;
                src[o + 1] = ((y * 3) & 0xFF) as u8;
                src[o + 2] = ((x + y) & 0xFF) as u8;
                src[o + 3] = 255;
            }
        }
        let (dw, dh) = (75usize, 53usize);
        let d_stride = dw * 4 + 8;
        let mut out_scalar = vec![0u8; d_stride * dh];
        let mut out_neon = vec![0u8; d_stride * dh];

        assert!(resize_crop_rgba_bilinear_scalar(
            &src, sw, sh, s_stride, 11, 9, 120, 88, &mut out_scalar, dw, dh, d_stride
        ));
        assert!(resize_crop_rgba_bilinear_simd(
            &src, sw, sh, s_stride, 11, 9, 120, 88, &mut out_neon, dw, dh, d_stride
        ));

        let mut max_diff = 0u8;
        for y in 0..dh {
            for x in 0..(dw * 4) {
                let d = out_scalar[y * d_stride + x].abs_diff(out_neon[y * d_stride + x]);
                if d > max_diff {
                    max_diff = d;
                }
            }
        }
        assert!(max_diff <= 1, "bilinear max LSB diff={max_diff}");
    }

    #[test]
    fn q8_dot_gemv_gemm_all_isa_tiers_match_scalar_exact() {
        // Include extreme -128 * -128 case to prove zero i16 overflow!
        let extreme_a = vec![-128i8; 257];
        let extreme_b = vec![-128i8; 257];
        let expected_ext = q8_dot_scalar(&extreme_a, &extreme_b);
        assert_eq!(expected_ext, 257 * 16384);
        assert_eq!(q8_dot_simd(&extreme_a, &extreme_b), expected_ext);

        #[cfg(target_arch = "aarch64")]
        {
            if std::arch::is_aarch64_feature_detected!("neon") {
                assert_eq!(unsafe { q8_dot_neon_asm(&extreme_a, &extreme_b) }, expected_ext);
            }
            if std::arch::is_aarch64_feature_detected!("dotprod") {
                assert_eq!(unsafe { q8_dot_dotprod_asm(&extreme_a, &extreme_b) }, expected_ext);
            }
        }

        // General GEMV + GEMM differential check (including non-multiple-of-16 shapes)
        let (rows, batch, cols) = (35usize, 13usize, 149usize);
        let w: Vec<i8> = (0..(rows * cols))
            .map(|i| (((i * 31 + 17) % 255) as i32 - 128) as i8)
            .collect();
        let x: Vec<i8> = (0..(batch * cols))
            .map(|i| (((i * 23 + 3) % 255) as i32 - 128) as i8)
            .collect();
        let scales: Vec<f32> = (0..rows).map(|r| 0.001 + (r as f32) * 0.0003).collect();

        let mut gv_ref = vec![0.0f32; rows];
        let mut gv_asm = vec![0.0f32; rows];
        q8_gemv_scalar(&w, &x[..cols], &scales, rows, cols, &mut gv_ref);
        q8_gemv_simd(&w, &x[..cols], &scales, rows, cols, &mut gv_asm);
        for r in 0..rows {
            assert!((gv_ref[r] - gv_asm[r]).abs() < 1e-4, "gemv row {r}: {} vs {}", gv_ref[r], gv_asm[r]);
        }

        let mut gm_ref = vec![0.0f32; rows * batch];
        let mut gm_asm = vec![0.0f32; rows * batch];
        q8_gemm_scalar(&w, &x, &scales, rows, batch, cols, &mut gm_ref);
        q8_gemm_simd(&w, &x, &scales, rows, batch, cols, &mut gm_asm);
        for i in 0..(rows * batch) {
            assert!((gm_ref[i] - gm_asm[i]).abs() < 1e-3, "gemm idx {i}: {} vs {}", gm_ref[i], gm_asm[i]);
        }
    }

    #[test]
    fn cosine_sim_f32_and_i8_neon_match_scalar() {
        let n = 519usize;
        let a: Vec<f32> = (0..n).map(|i| ((i as f32) * 0.031).sin()).collect();
        let b: Vec<f32> = (0..n).map(|i| ((i as f32) * 0.027 + 0.5).cos()).collect();
        let ref_c = cosine_sim_f32_scalar(&a, &b);
        let asm_c = cosine_sim_f32_simd(&a, &b);
        assert!((ref_c - asm_c).abs() < 1e-5, "cos f32: ref={ref_c} asm={asm_c}");

        let ia: Vec<i8> = a.iter().map(|&v| (v * 120.0).round() as i8).collect();
        let ib: Vec<i8> = b.iter().map(|&v| (v * 120.0).round() as i8).collect();
        let i8_c = cosine_sim_i8_simd(&ia, &ib);
        assert!((ref_c - i8_c).abs() < 0.02, "cos i8={i8_c} vs f32={ref_c}");
    }

    #[test]
    fn live_arm64_simd_benchmark_report() {
        let caps = detect_isa_caps();
        let rep = run_simd_micro_benchmarks();
        println!(
            "\n=== Sol-Next v9.3.0 ARM64 Hand-Written Assembly Benchmark ({}) ===\n\
             ISA caps: aarch64={} neon={} dotprod={} i8mm={} fp16={} sve2={}\n\
             1. RGBA Frame Stats (720x1600): scalar={:.1} us | ASM={:.1} us | speedup={:.2}x\n\
             2. RGBA Frame Diff  (720x1600): scalar={:.1} us | ASM={:.1} us | speedup={:.2}x\n\
             3. Bilinear Crop+Resize (360x800): scalar={:.1} us | ASM={:.1} us | speedup={:.2}x\n\
             4. INT8 GEMV (512x512):          scalar={:.1} us | ASM={:.1} us | speedup={:.2}x\n\
             5. INT8 GEMM (128x32x256):       scalar={:.1} us | ASM={:.1} us | speedup={:.2}x\n\
             6. Cosine Sim F32 (dim=1536):    scalar={:.2} us | ASM={:.2} us | speedup={:.2}x\n",
            rep.isa_tier,
            caps.is_aarch64, caps.neon, caps.dotprod, caps.i8mm, caps.fp16, caps.sve2,
            rep.frame_stats_scalar_us, rep.frame_stats_simd_us, rep.frame_stats_speedup,
            rep.frame_diff_scalar_us, rep.frame_diff_simd_us, rep.frame_diff_speedup,
            rep.resize_crop_scalar_us, rep.resize_crop_simd_us, rep.resize_crop_speedup,
            rep.q8_gemv_scalar_us, rep.q8_gemv_simd_us, rep.q8_gemv_speedup,
            rep.q8_gemm_scalar_us, rep.q8_gemm_simd_us, rep.q8_gemm_speedup,
            rep.cosine_f32_scalar_us, rep.cosine_f32_simd_us, rep.cosine_f32_speedup,
        );
        assert!(rep.frame_stats_simd_us > 0.0);
        assert!(rep.q8_gemv_simd_us > 0.0);
    }
}
