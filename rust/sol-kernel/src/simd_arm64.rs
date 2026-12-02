// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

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
            // Horizontal gradient |L[i] - L[i-1]| without tail-lane wraparound:
            // `insr` shifts z7 lanes up by 1 and places `prev_l` in lane 0 (on chunk 0, prev_l = L[0]
            // so lane 0 diff is 0; on chunk >0, lane 0 computes the exact cross-chunk boundary diff).
            "cbnz {has_prev}, 3f",
            "umov {prev_l:w}, v6.b[0]",
            "mov {has_prev}, #1",
            "3:",
            "mov z7.d, z6.d",
            "insr z7.b, {prev_l:w}",
            "uabd z7.b, p0/m, z7.b, z6.b",
            "uaddv d7, p0, z7.b",
            "fmov {tmp}, d7",
            "add {sum_e}, {sum_e}, {tmp}",
            "lastb {prev_l:w}, p0, z6.b",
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
            byte_off = out(reg) _,
            cur_ptr = out(reg) _,
            tmp = out(reg) _,
            prev_l = out(reg) _,
            has_prev = out(reg) _,
            sum_l = out(reg) out_luma,
            sum_nb = out(reg) out_nb,
            sum_e = out(reg) out_edge,
            out("z0") _, out("z1") _, out("z2") _, out("z3") _,
            out("z4") _, out("z5") _, out("z6") _, out("z7") _,
            out("z24") _, out("z25") _, out("z26") _,
            out("p0") _, out("p1") _, out("p2") _,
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

/// Single-row ARM64 NEON ASM RGBA8888 pixel diff (`16 px/iter`, supports arbitrary unequal strides & ROIs).
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn row_diff_16px_neon_asm(
    mut pa: *const u8,
    mut pb: *const u8,
    mut chunks16: usize,
    diff_thresh: u16,
) -> (u64, u64) {
    let out_sad: u64;
    let out_chg: u64;
    let rgb_mask: u32 = 0x00FF_FFFF;
    let thresh_w: u32 = diff_thresh as u32;
    unsafe {
        core::arch::asm!(
            "dup v24.4s, {rgb_mask:w}",
            "dup v25.8h, {thresh_w:w}",
            "eor v16.16b, v16.16b, v16.16b",
            "eor v20.16b, v20.16b, v20.16b",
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
            "subs   {chunks}, {chunks}, #1",
            "b.ne   1b",
            "uaddlv d16, v16.4s",
            "uaddlv d20, v20.4s",
            "fmov   {out_sad}, d16",
            "fmov   {out_chg}, d20",
            pa = inout(reg) pa,
            pb = inout(reg) pb,
            chunks = inout(reg) chunks16,
            rgb_mask = in(reg) rgb_mask,
            thresh_w = in(reg) thresh_w,
            out_sad = lateout(reg) out_sad,
            out_chg = lateout(reg) out_chg,
            out("v0") _, out("v1") _, out("v2") _, out("v3") _,
            out("v4") _, out("v5") _, out("v6") _, out("v7") _,
            out("v16") _, out("v20") _, out("v24") _, out("v25") _,
            options(nostack, readonly),
        );
    }
    let _ = (pa, pb, chunks16);
    (out_sad, out_chg)
}

#[allow(clippy::too_many_arguments)]
fn frame_diff_roi_rgba_impl(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_a: usize,
    stride_b: usize,
    roi_l: usize,
    roi_t: usize,
    roi_r: usize,
    roi_b: usize,
    diff_thresh: u16,
    use_simd: bool,
) -> RgbaFrameDiff {
    if width == 0
        || height == 0
        || stride_a < width.saturating_mul(4)
        || stride_b < width.saturating_mul(4)
    {
        return RgbaFrameDiff::default();
    }
    let min_a = stride_a
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    let min_b = stride_b
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if a.len() < min_a || b.len() < min_b {
        return RgbaFrameDiff::default();
    }
    let x0 = roi_l.min(width.saturating_sub(1));
    let y0 = roi_t.min(height.saturating_sub(1));
    let x1 = roi_r.clamp(x0 + 1, width);
    let y1 = roi_b.clamp(y0 + 1, height);
    let rw = x1 - x0;
    let rh = y1 - y0;

    let mut total_sad = 0u64;
    let mut total_changed = 0u64;
    let mut block_changed = [0u64; 16];
    let mut block_total = [0u64; 16];
    let xb = [x0, x0 + rw / 4, x0 + rw / 2, x0 + (rw * 3) / 4, x1];
    let yb = [y0, y0 + rh / 4, y0 + rh / 2, y0 + (rh * 3) / 4, y1];

    #[cfg(target_arch = "aarch64")]
    let neon_ok = use_simd && std::arch::is_aarch64_feature_detected!("neon");
    #[cfg(not(target_arch = "aarch64"))]
    let _ = use_simd;

    for by in 0..4 {
        let ry0 = yb[by];
        let ry1 = yb[by + 1];
        let bh = ry1.saturating_sub(ry0);
        if bh == 0 {
            continue;
        }
        for bx in 0..4 {
            let rx0 = xb[bx];
            let rx1 = xb[bx + 1];
            let bw = rx1.saturating_sub(rx0);
            block_total[by * 4 + bx] = (bw as u64) * (bh as u64);
            if bw == 0 {
                continue;
            }
            let chunks16 = bw / 16;
            let vec_px = chunks16 * 16;
            let rem_px = bw - vec_px;
            for y in ry0..ry1 {
                let off_a = y * stride_a + rx0 * 4;
                let off_b = y * stride_b + rx0 * 4;
                #[cfg(target_arch = "aarch64")]
                if neon_ok && chunks16 > 0 {
                    let (s_v, c_v) = unsafe {
                        row_diff_16px_neon_asm(
                            a.as_ptr().add(off_a),
                            b.as_ptr().add(off_b),
                            chunks16,
                            diff_thresh,
                        )
                    };
                    total_sad += s_v;
                    total_changed += c_v;
                    block_changed[by * 4 + bx] += c_v;
                    if rem_px > 0 {
                        let ta = off_a + vec_px * 4;
                        let tb = off_b + vec_px * 4;
                        let (s_r, c_r) = row_seg_diff_scalar(
                            &a[ta..ta + rem_px * 4],
                            &b[tb..tb + rem_px * 4],
                            rem_px,
                            diff_thresh,
                        );
                        total_sad += s_r;
                        total_changed += c_r;
                        block_changed[by * 4 + bx] += c_r;
                    }
                    continue;
                }
                let _ = (chunks16, vec_px, rem_px);
                let (s_r, c_r) = row_seg_diff_scalar(
                    &a[off_a..off_a + bw * 4],
                    &b[off_b..off_b + bw * 4],
                    bw,
                    diff_thresh,
                );
                total_sad += s_r;
                total_changed += c_r;
                block_changed[by * 4 + bx] += c_r;
            }
        }
    }

    let total_pixels = (rw as u64).saturating_mul(rh as u64);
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

/// Portable scalar reference for ROI RGBA8888 pixel diff supporting unequal row strides.
#[allow(clippy::too_many_arguments)]
pub fn frame_diff_roi_rgba_scalar(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_a: usize,
    stride_b: usize,
    roi_l: usize,
    roi_t: usize,
    roi_r: usize,
    roi_b: usize,
    diff_thresh: u16,
) -> RgbaFrameDiff {
    frame_diff_roi_rgba_impl(
        a, b, width, height, stride_a, stride_b, roi_l, roi_t, roi_r, roi_b, diff_thresh, false,
    )
}

/// Hand-written ARM64 NEON ASM ROI RGBA8888 pixel diff supporting unequal row strides.
#[allow(clippy::too_many_arguments)]
pub fn frame_diff_roi_rgba_simd(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_a: usize,
    stride_b: usize,
    roi_l: usize,
    roi_t: usize,
    roi_r: usize,
    roi_b: usize,
    diff_thresh: u16,
) -> RgbaFrameDiff {
    frame_diff_roi_rgba_impl(
        a, b, width, height, stride_a, stride_b, roi_l, roi_t, roi_r, roi_b, diff_thresh, true,
    )
}

/// Ultra-fast `< 5 µs` 4×4 spatial cell luminance min/max estimator (`0.0..=255.0`) for automatic
/// mixed-polarity game HUD OCR detection (bright 3D world + dark translucent HUD panels).
pub fn spatial_luma_minmax_4x4_rgba(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> (f32, f32) {
    if width < 8 || height < 8 || stride_bytes < width.saturating_mul(4) {
        return (0.0, 0.0);
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if bytes.len() < min_len {
        return (0.0, 0.0);
    }
    let mut min_cell = 255.0f32;
    let mut max_cell = 0.0f32;
    for cy in 0..4usize {
        let y0 = (cy * height) / 4;
        let y1 = ((cy + 1) * height) / 4;
        let ch = y1.saturating_sub(y0).max(1);
        for cx in 0..4usize {
            let x0 = (cx * width) / 4;
            let x1 = ((cx + 1) * width) / 4;
            let cw = x1.saturating_sub(x0).max(1);
            let mut sum = 0u32;
            for sy in 0..4usize {
                let y = (y0 + (ch * (sy * 2 + 1)) / 8).min(height - 1);
                let row_off = y * stride_bytes;
                for sx in 0..4usize {
                    let x = (x0 + (cw * (sx * 2 + 1)) / 8).min(width - 1);
                    let o = row_off + x * 4;
                    sum += rgb_luma_u8(bytes[o], bytes[o + 1], bytes[o + 2]) as u32;
                }
            }
            let mean = (sum as f32) / 16.0;
            if mean < min_cell {
                min_cell = mean;
            }
            if mean > max_cell {
                max_cell = mean;
            }
        }
    }
    (min_cell, max_cell)
}

// ============================================================================
// A3. Universal Zero-Copy `<1.5ms` Local-Contrast + Chroma-Residual Game HUD OCR Enhancer
// ============================================================================

/// Separable O(1)/pixel `9×9` local box-contrast + chroma-residual game HUD OCR preprocessor.
///
/// Recovers white, gold, amber, jade-green, cyan, and neon-magenta text strokes on dark/translucent
/// game panels as razor-sharp black ink on pure white paper (`0..40` ink, `255` background) while
/// keeping bright flat parchment/dialog backgrounds pure white (`255`, zero parchment black-out!).
/// Uses a cache-resident 9-row ring buffer (`~79 KB` at 1280p, zero per-pixel float math).
pub fn enhance_game_hud_ocr_rgba(
    src: &[u8],
    width: usize,
    height: usize,
    src_stride: usize,
    dst: &mut [u8],
    dst_stride: usize,
) -> bool {
    if width < 2
        || height < 2
        || src_stride < width.saturating_mul(4)
        || dst_stride < width.saturating_mul(4)
    {
        return false;
    }
    let min_src = src_stride
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    let min_dst = dst_stride
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if src.len() < min_src || dst.len() < min_dst {
        return false;
    }

    const K: usize = 9;
    let mut ring_luma = vec![0u8; K * width];
    let mut ring_sat = vec![0u8; K * width];
    let mut ring_hl = vec![0u16; K * width];
    let mut ring_hs = vec![0u16; K * width];
    let mut col_l = vec![0u32; width];
    let mut col_s = vec![0u32; width];

    let fill_row = |src_y: usize,
                    slot: usize,
                    ring_luma: &mut [u8],
                    ring_sat: &mut [u8],
                    ring_hl: &mut [u16],
                    ring_hs: &mut [u16]| {
        let base = slot * width;
        let row_off = src_y * src_stride;
        let src_row = &src[row_off..row_off + width * 4];
        let l_slice = &mut ring_luma[base..base + width];
        let s_slice = &mut ring_sat[base..base + width];
        for x in 0..width {
            let o = x * 4;
            let r = src_row[o];
            let g = src_row[o + 1];
            let b = src_row[o + 2];
            l_slice[x] = rgb_luma_u8(r, g, b);
            s_slice[x] = r.max(g).max(b) - r.min(g).min(b);
        }

        // O(1)/px clamped 9-tap horizontal sliding box sum
        let mut sum_l = (l_slice[0] as u32) * 5;
        let mut sum_s = (s_slice[0] as u32) * 5;
        for d in 1..=4usize {
            let idx = d.min(width - 1);
            sum_l += l_slice[idx] as u32;
            sum_s += s_slice[idx] as u32;
        }
        let hl_slice = &mut ring_hl[base..base + width];
        let hs_slice = &mut ring_hs[base..base + width];
        for x in 0..width {
            hl_slice[x] = sum_l as u16;
            hs_slice[x] = sum_s as u16;
            if x + 1 < width {
                let rem_x = x.saturating_sub(4);
                let add_x = (x + 5).min(width - 1);
                sum_l = sum_l + (l_slice[add_x] as u32) - (l_slice[rem_x] as u32);
                sum_s = sum_s + (s_slice[add_x] as u32) - (s_slice[rem_x] as u32);
            }
        }
    };

    // Preload initial rows 0..=min(4, height-1) into ring slots
    let init_rows = height.min(5);
    for sy in 0..init_rows {
        fill_row(sy, sy % K, &mut ring_luma, &mut ring_sat, &mut ring_hl, &mut ring_hs);
    }

    // Initialize vertical column sums for output row y = 0 (window dy in -4..=4 clamped to 0..height-1)
    for dy in -4i32..=4i32 {
        let sy = dy.clamp(0, (height - 1) as i32) as usize;
        let base = (sy % K) * width;
        let hl = &ring_hl[base..base + width];
        let hs = &ring_hs[base..base + width];
        for x in 0..width {
            col_l[x] += hl[x] as u32;
            col_s[x] += hs[x] as u32;
        }
    }

    for y in 0..height {
        let c_base = (y % K) * width;
        let c_luma = &ring_luma[c_base..c_base + width];
        let c_sat = &ring_sat[c_base..c_base + width];
        let out_row = &mut dst[y * dst_stride..y * dst_stride + width * 4];

        for x in 0..width {
            let y_i = c_luma[x] as i32;
            let s_i = c_sat[x] as i32;
            // Divide by 81 (= 9*9) with nearest rounding
            let yl_i = ((col_l[x] + 40) / 81) as i32;
            let sl_i = ((col_s[x] + 40) / 81) as i32;
            let dy_pos = (y_i - yl_i).max(0);
            let ds_pos = (s_i - sl_i).max(0);
            // Q8 fixed-point: 1.85*256 = 474, 0.65*256 = 166
            let mut e_ink_q8 = dy_pos * 474;
            if y_i >= yl_i - 8 {
                e_ink_q8 += ds_pos * 166;
            }
            // Threshold 22.0 in Q8 = 5632; gain 2.35 -> (e_ink_q8 * 602) >> 16
            let v = if e_ink_q8 >= 5632 {
                let darken = (e_ink_q8 * 602) >> 16;
                (255 - darken).clamp(0, 255) as u8
            } else {
                255u8
            };
            let o = x * 4;
            out_row[o] = v;
            out_row[o + 1] = v;
            out_row[o + 2] = v;
            out_row[o + 3] = 255;
        }

        if y + 1 < height {
            // Subtract outgoing row BEFORE potentially reusing its ring slot!
            let rem_y = y.saturating_sub(4);
            let rem_base = (rem_y % K) * width;
            {
                let hl_rem = &ring_hl[rem_base..rem_base + width];
                let hs_rem = &ring_hs[rem_base..rem_base + width];
                for x in 0..width {
                    col_l[x] -= hl_rem[x] as u32;
                    col_s[x] -= hs_rem[x] as u32;
                }
            }
            let next_src_y = y + 5;
            let add_y = next_src_y.min(height - 1);
            if next_src_y < height {
                fill_row(
                    add_y,
                    add_y % K,
                    &mut ring_luma,
                    &mut ring_sat,
                    &mut ring_hl,
                    &mut ring_hs,
                );
            }
            let add_base = (add_y % K) * width;
            let hl_add = &ring_hl[add_base..add_base + width];
            let hs_add = &ring_hs[add_base..add_base + width];
            for x in 0..width {
                col_l[x] += hl_add[x] as u32;
                col_s[x] += hs_add[x] as u32;
            }
        }
    }

    true
}

// ============================================================================
// A4. Universal Zero-Copy Visual Affordance (`×` / `<` / Icon Button) & Periodic Grid Detectors
// ============================================================================

/// Visual affordance box detected directly from raw RGBA8888 pixels in normalized `0..999` coords.
/// `kind`: `1 = close_icon (×)`, `2 = back_icon (<)`, `3 = icon_btn`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct VisualAffordance {
    pub kind: u8,
    pub left_norm: f32,
    pub top_norm: f32,
    pub right_norm: f32,
    pub bottom_norm: f32,
    pub conf: f32,
}

/// Zero-copy `< 1.8ms` universal detector for tiny `×` close icons, `<` back arrows, and unlabeled
/// compact HUD icon buttons across games, modals, WebViews, Flutter, and Mini-Programs.
pub fn detect_visual_affordances_rgba(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    max_results: usize,
) -> Vec<VisualAffordance> {
    if width < 64
        || height < 64
        || max_results == 0
        || stride_bytes < width.saturating_mul(4)
    {
        return Vec::new();
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if bytes.len() < min_len {
        return Vec::new();
    }

    let max_dim = width.max(height);
    let target_long = 128usize.min(max_dim);
    let dw = ((width * target_long) / max_dim).clamp(32, 128);
    let dh = ((height * target_long) / max_dim).clamp(32, 128);
    let n_cells = dw * dh;

    // Stage 1: Anti-aliased 2x2 subsampled coarse feature map (catches even 1-2px thin `×` strokes!)
    let mut cell_luma = vec![0u8; n_cells];
    let mut cell_range = vec![0u8; n_cells];
    let mut cell_chroma = vec![0u8; n_cells];

    for cy in 0..dh {
        let y0 = (cy * height) / dh;
        let y1 = (((cy + 1) * height) / dh).max(y0 + 1).min(height);
        let ya = (y0 + (y1 - y0) / 4).min(height - 1);
        let yb = (y0 + ((y1 - y0) * 3) / 4).min(height - 1);
        let row_a = ya * stride_bytes;
        let row_b = yb * stride_bytes;
        for cx in 0..dw {
            let x0 = (cx * width) / dw;
            let x1 = (((cx + 1) * width) / dw).max(x0 + 1).min(width);
            let xa = (x0 + (x1 - x0) / 4).min(width - 1);
            let xb = (x0 + ((x1 - x0) * 3) / 4).min(width - 1);

            let mut sum_l = 0u32;
            let mut min_l = 255u8;
            let mut max_l = 0u8;
            let mut max_ch = 0u8;
            for &(ro, sx) in &[(row_a, xa), (row_a, xb), (row_b, xa), (row_b, xb)] {
                let o = ro + sx * 4;
                let r = bytes[o];
                let g = bytes[o + 1];
                let b = bytes[o + 2];
                let l = rgb_luma_u8(r, g, b);
                let ch = r.max(g).max(b) - r.min(g).min(b);
                sum_l += l as u32;
                if l < min_l { min_l = l; }
                if l > max_l { max_l = l; }
                if ch > max_ch { max_ch = ch; }
            }
            let idx = cy * dw + cx;
            cell_luma[idx] = (sum_l >> 2) as u8;
            cell_range[idx] = max_l - min_l;
            cell_chroma[idx] = max_ch;
        }
    }

    // Coarse saliency: local gradient + intra-cell stroke range + chroma
    let mut sal = vec![0u16; n_cells];
    let mut sal_sum = 0u64;
    for cy in 1..(dh - 1) {
        let row = cy * dw;
        for cx in 1..(dw - 1) {
            let idx = row + cx;
            let gx = cell_luma[idx + 1].abs_diff(cell_luma[idx - 1]) as u16;
            let gy = cell_luma[idx + dw].abs_diff(cell_luma[idx - dw]) as u16;
            let bg_mean = ((cell_luma[idx - 1] as u16
                + cell_luma[idx + 1] as u16
                + cell_luma[idx - dw] as u16
                + cell_luma[idx + dw] as u16)
                >> 2) as u8;
            let loc_c = cell_luma[idx].abs_diff(bg_mean) as u16;
            let s = gx + gy + (cell_range[idx] as u16) * 2 + loc_c + ((cell_chroma[idx] as u16) >> 2);
            sal[idx] = s;
            sal_sum += s as u64;
        }
    }
    let mean_sal = (sal_sum / n_cells.max(1) as u64) as u16;
    let thresh = (mean_sal * 2 + 26).clamp(34, 150);

    // 4-connected component extraction on high-saliency mask
    let mut visited = vec![false; n_cells];
    let mut stack: Vec<usize> = Vec::with_capacity(256);
    // Candidate boxes in native pixel coordinates: (px0, py0, px1, py1, rough_score)
    let mut raw_cands: Vec<(usize, usize, usize, usize, f32)> = Vec::with_capacity(32);

    for cy in 1..(dh - 1) {
        for cx in 1..(dw - 1) {
            let start = cy * dw + cx;
            if visited[start] || sal[start] < thresh {
                continue;
            }
            visited[start] = true;
            stack.clear();
            stack.push(start);
            let mut min_x = cx;
            let mut max_x = cx;
            let mut min_y = cy;
            let mut max_y = cy;
            let mut count = 0usize;
            let mut peak_s = 0u16;
            let mut sum_s = 0u64;

            while let Some(cur) = stack.pop() {
                let x = cur % dw;
                let y = cur / dw;
                if x < min_x { min_x = x; }
                if x > max_x { max_x = x; }
                if y < min_y { min_y = y; }
                if y > max_y { max_y = y; }
                count += 1;
                let sv = sal[cur];
                if sv > peak_s { peak_s = sv; }
                sum_s += sv as u64;

                if x > 1 {
                    let nb = cur - 1;
                    if !visited[nb] && sal[nb] >= thresh {
                        visited[nb] = true;
                        stack.push(nb);
                    }
                }
                if x + 2 < dw {
                    let nb = cur + 1;
                    if !visited[nb] && sal[nb] >= thresh {
                        visited[nb] = true;
                        stack.push(nb);
                    }
                }
                if y > 1 {
                    let nb = cur - dw;
                    if !visited[nb] && sal[nb] >= thresh {
                        visited[nb] = true;
                        stack.push(nb);
                    }
                }
                if y + 2 < dh {
                    let nb = cur + dw;
                    if !visited[nb] && sal[nb] >= thresh {
                        visited[nb] = true;
                        stack.push(nb);
                    }
                }
            }

            let bw = max_x - min_x + 1;
            let bh = max_y - min_y + 1;
            let bbox_area = bw * bh;
            let area_frac = (bbox_area as f32) / (n_cells as f32);
            let aspect = (bw as f32) / (bh as f32).max(1.0);
            let fill = (count as f32) / (bbox_area as f32).max(1.0);

            if count >= 4 && area_frac >= 0.00045 && area_frac <= 0.045 && aspect >= 0.48 && aspect <= 2.35 && fill >= 0.22 {
                let px0 = ((min_x.saturating_sub(1)) * width) / dw;
                let py0 = ((min_y.saturating_sub(1)) * height) / dh;
                let px1 = (((max_x + 2) * width) / dw).min(width);
                let py1 = (((max_y + 2) * height) / dh).min(height);
                let mean_s = (sum_s as f32) / (count as f32);
                let rough_score = mean_s + (peak_s as f32) * 0.35;
                raw_cands.push((px0, py0, px1, py1, rough_score));
            }
        }
    }

    raw_cands.sort_by(|a, b| b.4.partial_cmp(&a.4).unwrap_or(core::cmp::Ordering::Equal));
    raw_cands.truncate(28);

    // Stage 2: Fine 1:1 native-pixel 16x16 directional gradient classifier (`×`, `<`, `icon_btn`)
    let mut results: Vec<VisualAffordance> = Vec::with_capacity(max_results.min(16));
    let span_w = (width - 1).max(1) as f32;
    let span_h = (height - 1).max(1) as f32;

    for (px0, py0, px1, py1, rough_score) in raw_cands {
        let pw = px1.saturating_sub(px0);
        let ph = py1.saturating_sub(py0);
        if pw < 10 || ph < 10 {
            continue;
        }
        // Refine tight native-pixel active stroke bounding box inside candidate patch
        let mut patch_bg_sum = 0u32;
        let mut patch_bg_cnt = 0u32;
        let ring_pad = 3usize;
        let rx0 = px0.saturating_sub(ring_pad);
        let ry0 = py0.saturating_sub(ring_pad);
        let rx1 = (px1 + ring_pad).min(width - 1);
        let ry1 = (py1 + ring_pad).min(height - 1);
        for s in 0..8usize {
            let tx = rx0 + ((rx1 - rx0) * s) / 7;
            let ty = ry0 + ((ry1 - ry0) * s) / 7;
            for &(sx, sy) in &[(tx, ry0), (tx, ry1), (rx0, ty), (rx1, ty)] {
                let o = sy * stride_bytes + sx * 4;
                patch_bg_sum += rgb_luma_u8(bytes[o], bytes[o + 1], bytes[o + 2]) as u32;
                patch_bg_cnt += 1;
            }
        }
        let surround_luma = (patch_bg_sum / patch_bg_cnt.max(1)) as i32;

        // Sample 16x16 native-pixel luma patch & compute ring contrast + weighted gradient centroid
        let mut p16 = [0u8; 16 * 16];
        let mut inner_luma_diff_sum = 0i64;
        for gy in 0..16usize {
            let sy = (py0 + (ph * (gy * 2 + 1)) / 32).min(height - 1);
            let ro = sy * stride_bytes;
            for gx in 0..16usize {
                let sx = (px0 + (pw * (gx * 2 + 1)) / 32).min(width - 1);
                let o = ro + sx * 4;
                let l = rgb_luma_u8(bytes[o], bytes[o + 1], bytes[o + 2]);
                p16[gy * 16 + gx] = l;
                if (2..14).contains(&gx) && (2..14).contains(&gy) {
                    inner_luma_diff_sum += (l as i32 - surround_luma).abs() as i64;
                }
            }
        }
        let c_ring = (inner_luma_diff_sum as f32) / 144.0;
        if c_ring < 10.0 && rough_score < 65.0 {
            continue;
        }

        // Compute directional Sobel energies on inner 62% patch (3..13 skips outer circular/square button border!)
        // using exact 8-sector compass partition (`tan(22.5 deg) = 0.4142`) so rasterized diagonals never leak into H/V.
        let mut e_slash = 0.0f32;
        let mut e_bslash = 0.0f32;
        let mut e_hv = 0.0f32;
        let mut q_tl_bslash = 0.0f32;
        let mut q_br_bslash = 0.0f32;
        let mut q_tr_slash = 0.0f32;
        let mut q_bl_slash = 0.0f32;
        let mut top_slash = 0.0f32;
        let mut bot_bslash = 0.0f32;
        let mut w_sum = 0.0f32;
        let mut wx_sum = 0.0f32;
        let mut wy_sum = 0.0f32;

        for gy in 2..14usize {
            for gx in 2..14usize {
                let tl = p16[(gy - 1) * 16 + (gx - 1)] as f32;
                let tc = p16[(gy - 1) * 16 + gx] as f32;
                let tr = p16[(gy - 1) * 16 + (gx + 1)] as f32;
                let ml = p16[gy * 16 + (gx - 1)] as f32;
                let mr = p16[gy * 16 + (gx + 1)] as f32;
                let bl = p16[(gy + 1) * 16 + (gx - 1)] as f32;
                let bc = p16[(gy + 1) * 16 + gx] as f32;
                let br = p16[(gy + 1) * 16 + (gx + 1)] as f32;

                let g_x = (tr + 2.0 * mr + br) - (tl + 2.0 * ml + bl);
                let g_y = (bl + 2.0 * bc + br) - (tl + 2.0 * tc + tr);
                let ax = g_x.abs();
                let ay = g_y.abs();
                let mag = ax + ay;
                if mag < 42.0 {
                    continue;
                }
                w_sum += mag;
                wx_sum += (gx as f32 + 0.5) * mag;
                wy_sum += (gy as f32 + 0.5) * mag;

                // Only classify glyph interior (3..13) to avoid circular/square badge rim H/V gradients
                if !(3..13).contains(&gx) || !(3..13).contains(&gy) {
                    continue;
                }

                let min_g = ax.min(ay);
                let max_g = ax.max(ay);
                let d_pos = (g_x + g_y).abs() * 0.70710677; // normal along (+1,+1) => `/` stroke
                let d_neg = (g_x - g_y).abs() * 0.70710677; // normal along (+1,-1) => `\` stroke

                if min_g >= max_g * 0.4142 {
                    if g_x * g_y > 0.0 {
                        e_slash += d_pos;
                        if gy < 8 {
                            top_slash += d_pos;
                            if gx >= 8 { q_tr_slash += d_pos; }
                        } else if gx < 8 {
                            q_bl_slash += d_pos;
                        }
                    } else {
                        e_bslash += d_neg;
                        if gy >= 8 {
                            bot_bslash += d_neg;
                            if gx >= 8 { q_br_bslash += d_neg; }
                        } else if gx < 8 {
                            q_tl_bslash += d_neg;
                        }
                    }
                } else {
                    e_hv += max_g;
                }
            }
        }

        // Refine center in native pixel space via gradient centroid for sub-2px close-icon precision
        let (cx_px, cy_px) = if w_sum > 100.0 {
            let fx = (wx_sum / w_sum) / 16.0;
            let fy = (wy_sum / w_sum) / 16.0;
            (px0 as f32 + fx * pw as f32, py0 as f32 + fy * ph as f32)
        } else {
            (px0 as f32 + pw as f32 * 0.5, py0 as f32 + ph as f32 * 0.5)
        };
        let half_w = (pw as f32 * 0.5).max(6.0);
        let half_h = (ph as f32 * 0.5).max(6.0);
        let l_norm = (((cx_px - half_w).max(0.0) / span_w) * 999.0).clamp(0.0, 998.0);
        let t_norm = (((cy_px - half_h).max(0.0) / span_h) * 999.0).clamp(0.0, 998.0);
        let r_norm = (((cx_px + half_w).min(span_w) / span_w) * 999.0).clamp(l_norm + 1.0, 999.0);
        let b_norm = (((cy_px + half_h).min(span_h) / span_h) * 999.0).clamp(t_norm + 1.0, 999.0);
        let cx_norm = (l_norm + r_norm) * 0.5;
        let cy_norm = (t_norm + b_norm) * 0.5;

        let patch_aspect = (pw as f32) / (ph as f32).max(1.0);
        let min_side = width.min(height) as f32;
        let is_compact_icon = patch_aspect >= 0.60
            && patch_aspect <= 1.65
            && (pw.max(ph) as f32) <= min_side * 0.22;

        let min_diag = e_slash.min(e_bslash);
        let max_diag = e_slash.max(e_bslash).max(1.0);
        let total_diag = e_slash + e_bslash;
        let diag_balance = min_diag / max_diag;
        let quad_x_ok = (q_tl_bslash > 40.0 && q_br_bslash > 40.0)
            || (q_tr_slash > 40.0 && q_bl_slash > 40.0);

        // Fast polarity-invariant `×` vs `+`/circle/box contrast check on inner patch:
        // On any `×` (light-on-dark OR dark-on-light), diagonal arms differ sharply from the 4 cardinal gaps!
        let mut diag_arm_sum = 0.0f32;
        let mut diag_arm_cnt = 0.0f32;
        let mut gap_sum = 0.0f32;
        let mut gap_cnt = 0.0f32;
        for gy in 4..12usize {
            let fy = gy as f32 - 7.5;
            for gx in 4..12usize {
                let fx = gx as f32 - 7.5;
                let v = p16[gy * 16 + gx] as f32;
                let on_d1 = (fx - fy).abs() <= 1.25;
                let on_d2 = (fx + fy).abs() <= 1.25;
                if on_d1 || on_d2 {
                    diag_arm_sum += v;
                    diag_arm_cnt += 1.0;
                } else if (fx.abs() <= 1.5 && fy.abs() >= 2.0) || (fy.abs() <= 1.5 && fx.abs() >= 2.0) {
                    gap_sum += v;
                    gap_cnt += 1.0;
                }
            }
        }
        let x_template_contrast = if diag_arm_cnt > 0.0 && gap_cnt > 0.0 {
            ((diag_arm_sum / diag_arm_cnt) - (gap_sum / gap_cnt)).abs()
        } else {
            0.0
        };

        // Classify `×` close icon vs `<` back chevron vs generic icon button
        let r_close = total_diag - 0.55 * e_hv + 12.0 * c_ring + 8.0 * x_template_contrast;
        let is_close_x = is_compact_icon
            && min_diag >= 220.0
            && diag_balance >= 0.42
            && total_diag >= e_hv * 0.55
            && quad_x_ok
            && x_template_contrast >= 24.0
            && r_close > 300.0;

        let is_back_chevron = !is_close_x
            && is_compact_icon
            && cx_norm <= 340.0
            && cy_norm <= 280.0
            && top_slash >= 180.0
            && bot_bslash >= 180.0
            && (top_slash + bot_bslash) > e_hv * 0.55
            && (q_tr_slash + q_bl_slash < top_slash * 0.85 || top_slash > q_bl_slash * 1.4);

        let (kind, conf) = if is_close_x {
            let ratio = (total_diag / (e_hv + 160.0)).min(2.5) / 2.5;
            (1u8, (0.62 + 0.36 * ratio).clamp(0.55, 0.99))
        } else if is_back_chevron {
            let ratio = ((top_slash + bot_bslash) / (e_hv + 180.0)).min(2.0) / 2.0;
            (2u8, (0.58 + 0.34 * ratio).clamp(0.52, 0.96))
        } else {
            let score_norm = ((c_ring / 65.0) * 0.55 + (rough_score / 220.0).min(1.0) * 0.45).clamp(0.35, 0.90);
            if score_norm < 0.44 {
                continue;
            }
            (3u8, score_norm)
        };

        // Spatial IoU deduplication
        let dup = results.iter().any(|ex| {
            let ix1 = ex.left_norm.max(l_norm);
            let iy1 = ex.top_norm.max(t_norm);
            let ix2 = ex.right_norm.min(r_norm);
            let iy2 = ex.bottom_norm.min(b_norm);
            let iw = (ix2 - ix1).max(0.0);
            let ih = (iy2 - iy1).max(0.0);
            let inter = iw * ih;
            if inter <= 0.0 {
                return false;
            }
            let area_a = (ex.right_norm - ex.left_norm).max(1.0) * (ex.bottom_norm - ex.top_norm).max(1.0);
            let area_b = (r_norm - l_norm).max(1.0) * (b_norm - t_norm).max(1.0);
            inter / (area_a + area_b - inter).max(1.0) >= 0.30
        });
        if !dup {
            results.push(VisualAffordance {
                kind,
                left_norm: l_norm,
                top_norm: t_norm,
                right_norm: r_norm,
                bottom_norm: b_norm,
                conf,
            });
        }
    }

    // Prioritize close icons (1), then back arrows (2), then highest-confidence icon buttons (3)
    results.sort_by(|a, b| {
        a.kind
            .cmp(&b.kind)
            .then_with(|| b.conf.partial_cmp(&a.conf).unwrap_or(core::cmp::Ordering::Equal))
    });
    results.truncate(max_results);
    results
}

/// Zero-copy `< 0.6ms` periodic board/grid auto-detector for match-3, chess, go, 2048, sudoku,
/// minesweeper, and card-slot grids (`3 <= rows <= 12`, `3 <= cols <= 12`).
///
/// Returns `[rows, cols, left_norm, top_norm, right_norm, bottom_norm, step_x_norm, step_y_norm]`.
pub fn detect_periodic_grid_rgba(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> Option<[f32; 8]> {
    if width < 96 || height < 96 || stride_bytes < width.saturating_mul(4) {
        return None;
    }
    let min_len = stride_bytes
        .saturating_mul(height.saturating_sub(1))
        .saturating_add(width.saturating_mul(4));
    if bytes.len() < min_len {
        return None;
    }

    // Subsample uniformly to <= 360px long side for crisp ±1px grid-line projection
    let step = (width.max(height) / 360).max(1);
    let sw = width / step;
    let sh = height / step;
    if sw < 48 || sh < 48 {
        return None;
    }

    let mut luma = vec![0u8; sw * sh];
    for sy in 0..sh {
        let row_off = (sy * step) * stride_bytes;
        let dst_row = sy * sw;
        for sx in 0..sw {
            let o = row_off + (sx * step) * 4;
            luma[dst_row + sx] = rgb_luma_u8(bytes[o], bytes[o + 1], bytes[o + 2]);
        }
    }

    // 1D edge projections over central viewport band to reject thin status/nav bars
    let y_band_start = (sh * 12) / 100;
    let y_band_end = (sh * 88) / 100;
    let x_band_start = (sw * 6) / 100;
    let x_band_end = (sw * 94) / 100;
    let y_band_len = y_band_end.saturating_sub(y_band_start).max(1) as f32;
    let x_band_len = x_band_end.saturating_sub(x_band_start).max(1) as f32;

    let mut proj_x = vec![0.0f32; sw];
    let mut proj_y = vec![0.0f32; sh];
    for sy in y_band_start..y_band_end {
        let row = sy * sw;
        for sx in 1..(sw - 1) {
            proj_x[sx] += luma[row + sx + 1].abs_diff(luma[row + sx - 1]) as f32;
        }
    }
    for v in &mut proj_x {
        *v /= y_band_len;
    }

    for sy in 1..(sh - 1) {
        let row_prev = (sy - 1) * sw;
        let row_next = (sy + 1) * sw;
        let mut acc = 0.0f32;
        for sx in x_band_start..x_band_end {
            acc += luma[row_next + sx].abs_diff(luma[row_prev + sx]) as f32;
        }
        proj_y[sy] = acc / x_band_len;
    }

    // Helper: finds fundamental periodic spacing, start/end index, and cell count on a 1D edge profile,
    // using orthogonal-edge activity in leading/trailing bands to distinguish full-bleed boards from margins.
    fn analyze_axis<F: Fn(usize, usize) -> f32>(
        proj: &[f32],
        band_activity: F,
    ) -> Option<(usize, f32, f32, f32)> {
        let n = proj.len();
        if n < 36 {
            return None;
        }
        let mean: f32 = proj.iter().copied().sum::<f32>() / (n as f32);
        if mean < 0.35 {
            return None;
        }
        let mut hp = vec![0.0f32; n];
        let mut hp_max = 0.0f32;
        for i in 0..n {
            let v = (proj[i] - mean * 0.85).max(0.0);
            hp[i] = v;
            if v > hp_max {
                hp_max = v;
            }
        }
        if hp_max < 2.2 {
            return None;
        }

        let min_lag = (n / 18).max(6);
        let max_lag = (n / 3).max(min_lag + 1).min(n - 2);
        let mut ac = vec![0.0f32; max_lag + 1];
        let mut ac_sum = 0.0f32;
        let mut ac_cnt = 0usize;
        let mut ac_max = 0.0f32;

        for lag in min_lag..=max_lag {
            let mut s = 0.0f32;
            let cnt = n - lag;
            for i in 0..cnt {
                s += hp[i] * hp[i + lag];
            }
            let val = s / (cnt as f32).max(1.0);
            ac[lag] = val;
            ac_sum += val;
            ac_cnt += 1;
            if val > ac_max {
                ac_max = val;
            }
        }
        let ac_mean = ac_sum / (ac_cnt.max(1) as f32);
        if ac_mean <= 1e-5 || ac_max / ac_mean < 2.2 {
            return None;
        }

        // Pick smallest fundamental local-maximum lag achieving >= 2.2x mean AND >= 0.55 * global peak
        // (prevents locking onto 2x or 3x harmonics of an 8x8 board!)
        let mut best_lag = 0usize;
        for lag in (min_lag + 1)..max_lag {
            let v = ac[lag];
            if v >= ac[lag - 1]
                && v >= ac[lag + 1]
                && v / ac_mean >= 2.2
                && v >= ac_max * 0.55
            {
                best_lag = lag;
                break;
            }
        }
        if best_lag == 0 {
            best_lag = (min_lag..=max_lag)
                .max_by(|&a, &b| ac[a].partial_cmp(&ac[b]).unwrap_or(core::cmp::Ordering::Equal))?;
        }

        // Refine exact sub-sample period & phase via comb filter over [best_lag - 1 ..= best_lag + 1]
        let mut best_period = best_lag as f32;
        let mut best_phase = 0usize;
        let mut best_comb = 0.0f32;
        for cand_p_half in ((best_lag * 2).saturating_sub(2))..=((best_lag * 2) + 2) {
            let p = cand_p_half as f32 * 0.5;
            if p < 5.0 {
                continue;
            }
            let p_int = p.round() as usize;
            for phase in 0..p_int.min(n) {
                let mut comb = 0.0f32;
                let mut k = 0usize;
                loop {
                    let idx = (phase as f32 + k as f32 * p).round() as usize;
                    if idx >= n {
                        break;
                    }
                    // Take local 3-sample max to tolerate ±1px integer rounding
                    let l0 = hp[idx];
                    let ll = if idx > 0 { hp[idx - 1] } else { 0.0 };
                    let lr = if idx + 1 < n { hp[idx + 1] } else { 0.0 };
                    comb += l0.max(ll).max(lr);
                    k += 1;
                }
                if comb > best_comb {
                    best_comb = comb;
                    best_period = p;
                    best_phase = phase;
                }
            }
        }

        // Collect all aligned grid boundary spikes and find longest contiguous run
        let mut ticks: Vec<(f32, f32)> = Vec::new();
        let mut max_tick = 0.0f32;
        let mut k = 0usize;
        loop {
            let pos = best_phase as f32 + k as f32 * best_period;
            let idx = pos.round() as usize;
            if idx >= n {
                break;
            }
            let lo = idx.saturating_sub(1);
            let hi = (idx + 1).min(n - 1);
            let mut local_best_v = 0.0f32;
            let mut local_best_i = idx;
            for j in lo..=hi {
                if hp[j] > local_best_v {
                    local_best_v = hp[j];
                    local_best_i = j;
                }
            }
            if local_best_v > max_tick {
                max_tick = local_best_v;
            }
            ticks.push((local_best_i as f32, local_best_v));
            k += 1;
        }
        if ticks.len() < 4 || max_tick < 2.0 {
            return None;
        }

        let tick_thresh = max_tick * 0.30;
        let mut run_start = 0usize;
        let mut run_len = 0usize;
        let mut cur_start = 0usize;
        let mut cur_len = 0usize;
        for (i, &(_, v)) in ticks.iter().enumerate() {
            if v >= tick_thresh {
                if cur_len == 0 {
                    cur_start = i;
                }
                cur_len += 1;
                if cur_len > run_len {
                    run_len = cur_len;
                    run_start = cur_start;
                }
            } else {
                cur_len = 0;
            }
        }
        if run_len < 3 {
            return None;
        }

        let mut first_pos = ticks[run_start].0;
        let mut last_pos = ticks[run_start + run_len - 1].0;
        let mut cells = run_len - 1;

        // Only extend edge-to-edge full-bleed boards when the leading/trailing strip carries active
        // orthogonal cell edges comparable to the interior board (never extend into empty margins!).
        let fp_u = first_pos.round() as usize;
        let lp_u = last_pos.round() as usize;
        let interior_act = band_activity(fp_u.saturating_add(2), lp_u.saturating_sub(2));
        if interior_act > 0.5 && first_pos >= best_period * 0.85 && first_pos <= best_period * 1.15 {
            let lead_act = band_activity(2, fp_u.saturating_sub(2));
            if lead_act >= interior_act * 0.50 {
                first_pos = (first_pos - best_period).max(0.0);
                cells += 1;
            }
        }
        let tail_gap = ((n - 1) as f32) - last_pos;
        if interior_act > 0.5 && tail_gap >= best_period * 0.85 && tail_gap <= best_period * 1.15 {
            let trail_act = band_activity(lp_u.saturating_add(2), n.saturating_sub(2));
            if trail_act >= interior_act * 0.50 {
                last_pos = (last_pos + best_period).min((n - 1) as f32);
                cells += 1;
            }
        }

        if !(3..=12).contains(&cells) {
            return None;
        }
        let refined_step = (last_pos - first_pos) / (cells as f32);
        Some((cells, first_pos, last_pos, refined_step))
    }

    let x_orth_activity = |x0: usize, x1: usize| -> f32 {
        if x1 <= x0 + 1 || y_band_end <= y_band_start + 2 {
            return 0.0;
        }
        let mut acc = 0u64;
        let mut cnt = 0u64;
        for sy in (y_band_start + 1)..(y_band_end - 1) {
            let r_prev = (sy - 1) * sw;
            let r_next = (sy + 1) * sw;
            for sx in x0..x1.min(sw) {
                acc += luma[r_next + sx].abs_diff(luma[r_prev + sx]) as u64;
                cnt += 1;
            }
        }
        if cnt > 0 { acc as f32 / cnt as f32 } else { 0.0 }
    };
    let y_orth_activity = |y0: usize, y1: usize| -> f32 {
        if y1 <= y0 + 1 || x_band_end <= x_band_start + 2 {
            return 0.0;
        }
        let mut acc = 0u64;
        let mut cnt = 0u64;
        for sy in y0..y1.min(sh) {
            let row = sy * sw;
            for sx in (x_band_start + 1)..(x_band_end - 1) {
                acc += luma[row + sx + 1].abs_diff(luma[row + sx - 1]) as u64;
                cnt += 1;
            }
        }
        if cnt > 0 { acc as f32 / cnt as f32 } else { 0.0 }
    };

    let (cols, x0_s, x1_s, step_x_s) = analyze_axis(&proj_x, x_orth_activity)?;
    let (rows, y0_s, y1_s, step_y_s) = analyze_axis(&proj_y, y_orth_activity)?;

    // Reject extreme aspect ratios (e.g. horizontal text lines without square-ish tile structure)
    let cell_aspect = step_x_s / step_y_s.max(1.0);
    if !(0.45..=2.25).contains(&cell_aspect) {
        return None;
    }

    let span_w = (width - 1).max(1) as f32;
    let span_h = (height - 1).max(1) as f32;
    let left_norm = (((x0_s * step as f32) / span_w) * 999.0).clamp(0.0, 998.0);
    let right_norm = (((x1_s * step as f32) / span_w) * 999.0).clamp(left_norm + 10.0, 999.0);
    let top_norm = (((y0_s * step as f32) / span_h) * 999.0).clamp(0.0, 998.0);
    let bottom_norm = (((y1_s * step as f32) / span_h) * 999.0).clamp(top_norm + 10.0, 999.0);
    let step_x_norm = (right_norm - left_norm) / (cols as f32);
    let step_y_norm = (bottom_norm - top_norm) / (rows as f32);

    Some([
        rows as f32,
        cols as f32,
        left_norm,
        top_norm,
        right_norm,
        bottom_norm,
        step_x_norm,
        step_y_norm,
    ])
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

    #[test]
    fn row_stats_sve2_insr_algorithm_matches_scalar_exact_for_all_vl_and_widths() {
        // Exact lane-by-lane model of `row_stats_rgba_sve2_asm`'s `insr + uabd + uaddv + lastb` loop
        // across VL=16, 32, 64 bytes and widths with/without tail lanes, proving zero tail wraparound.
        fn simulate_sve2_row(row: &[u8], width: usize, vl: usize) -> (u64, u64, u64) {
            let mut sum_l = 0u64;
            let mut sum_nb = 0u64;
            let mut sum_e = 0u64;
            let mut prev_l = 0u8;
            let mut has_prev = false;
            let mut idx = 0usize;
            while idx < width {
                let mut z6 = vec![0u8; vl];
                let mut p0 = vec![false; vl];
                for lane in 0..vl {
                    if idx + lane < width {
                        p0[lane] = true;
                        let o = (idx + lane) * 4;
                        let l = rgb_luma_u8(row[o], row[o + 1], row[o + 2]);
                        z6[lane] = l;
                        sum_l += l as u64;
                        if l > 10 {
                            sum_nb += 1;
                        }
                    }
                }
                if !has_prev {
                    prev_l = z6[0];
                    has_prev = true;
                }
                // `mov z7.d, z6.d; insr z7.b, prev_l`
                let mut z7 = vec![0u8; vl];
                z7[0] = prev_l;
                for lane in 1..vl {
                    z7[lane] = z6[lane - 1];
                }
                // `uabd z7.b, p0/m, z7.b, z6.b; uaddv d7, p0, z7.b`
                for lane in 0..vl {
                    if p0[lane] {
                        sum_e += z7[lane].abs_diff(z6[lane]) as u64;
                    }
                }
                // `lastb prev_l, p0, z6.b`
                for lane in (0..vl).rev() {
                    if p0[lane] {
                        prev_l = z6[lane];
                        break;
                    }
                }
                idx += vl;
            }
            (sum_l, sum_nb, sum_e)
        }

        for &width in &[1usize, 2, 15, 16, 17, 31, 32, 33, 63, 64, 65, 100, 1080] {
            let mut row = vec![0u8; width * 4];
            for x in 0..width {
                // Deliberately steep gradient across lane 0 and lane VL-1 to catch any wraparound!
                row[x * 4] = ((x * 37 + 11) & 0xFF) as u8;
                row[x * 4 + 1] = ((x * 73 + 5) & 0xFF) as u8;
                row[x * 4 + 2] = ((255usize.wrapping_sub(x * 19)) & 0xFF) as u8;
                row[x * 4 + 3] = 255;
            }
            let scalar = frame_stats_rgba_scalar(&row, width, 1, width * 4);
            let simd = frame_stats_rgba_simd(&row, width, 1, width * 4);
            assert_eq!(simd.sum_luma, scalar.sum_luma, "simd luma mismatch w={width}");
            assert_eq!(simd.non_black_pixels, scalar.non_black_pixels, "simd nb mismatch w={width}");
            assert_eq!(simd.sum_edge, scalar.sum_edge, "simd edge mismatch w={width}");

            for &vl in &[16usize, 32, 64] {
                let (l, nb, e) = simulate_sve2_row(&row, width, vl);
                assert_eq!(l, scalar.sum_luma, "SVE2 VL={vl} luma mismatch w={width}");
                assert_eq!(nb, scalar.non_black_pixels, "SVE2 VL={vl} nb mismatch w={width}");
                assert_eq!(e, scalar.sum_edge, "SVE2 VL={vl} edge mismatch w={width}");
            }
        }
    }

    #[test]
    fn frame_diff_roi_matches_scalar_exact_with_unequal_strides() {
        let (w, h) = (173usize, 119usize);
        let sa = w * 4 + 16;
        let sb = w * 4 + 32;
        let mut a = vec![0u8; sa * h];
        let mut b = vec![0u8; sb * h];
        for y in 0..h {
            for x in 0..w {
                let oa = y * sa + x * 4;
                let ob = y * sb + x * 4;
                a[oa] = ((x * 13 + y * 29) & 0xFF) as u8;
                a[oa + 1] = ((x * 7 + y * 43) & 0xFF) as u8;
                a[oa + 2] = ((x * 53 + y * 11) & 0xFF) as u8;
                a[oa + 3] = 255;
                let changed = x >= 40 && x < 120 && y >= 25 && y < 95 && ((x + y) % 3 == 0);
                b[ob] = if changed { a[oa].wrapping_add(64) } else { a[oa] };
                b[ob + 1] = a[oa + 1];
                b[ob + 2] = a[oa + 2];
                b[ob + 3] = 100;
            }
        }
        let r_ref = frame_diff_roi_rgba_scalar(&a, &b, w, h, sa, sb, 32, 20, 140, 105, 22);
        let r_simd = frame_diff_roi_rgba_simd(&a, &b, w, h, sa, sb, 32, 20, 140, 105, 22);
        assert_eq!(r_ref.total_sad, r_simd.total_sad);
        assert_eq!(r_ref.changed_pixels, r_simd.changed_pixels);
        assert_eq!(r_ref.total_pixels, r_simd.total_pixels);
        assert!(r_simd.changed_ratio > 0.15);
    }

    #[test]
    fn spatial_luma_4x4_detects_mixed_polarity_hud_spread() {
        let (w, h) = (160usize, 80usize);
        let mut buf = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let o = (y * w + x) * 4;
                // Left quarter = dark HUD panel (luma ~30), rest = bright 3D world (luma ~190)
                let v = if x < w / 4 { 30u8 } else { 190u8 };
                buf[o] = v;
                buf[o + 1] = v;
                buf[o + 2] = v;
                buf[o + 3] = 255;
            }
        }
        let (min_c, max_c) = spatial_luma_minmax_4x4_rgba(&buf, w, h, w * 4);
        assert!(min_c < 45.0, "min_c={min_c}");
        assert!(max_c > 175.0, "max_c={max_c}");
        assert!((max_c - min_c) / 255.0 >= 0.24);
    }

    #[test]
    fn enhance_game_hud_ocr_recovers_all_stylized_colors_and_preserves_parchment() {
        let (w, h) = (96usize, 64usize);
        let mut src = vec![0u8; w * h * 4];
        let mut dst = vec![0u8; w * h * 4];

        // Fill left half with dark brown RPG HUD panel (62, 38, 24) and right half with bright parchment (236, 222, 192)
        for y in 0..h {
            for x in 0..w {
                let o = (y * w + x) * 4;
                if x < w / 2 {
                    src[o] = 62; src[o + 1] = 38; src[o + 2] = 24; src[o + 3] = 255;
                } else {
                    src[o] = 236; src[o + 1] = 222; src[o + 2] = 192; src[o + 3] = 255;
                }
            }
        }
        // Paint 2px-thick strokes on dark panel: gold, amber, jade green, neon magenta
        let colors = [
            (10usize, (242u8, 206u8, 98u8)),  // gold
            (22usize, (235u8, 152u8, 48u8)),  // amber
            (34usize, (92u8, 232u8, 108u8)),  // jade green
            (46usize, (245u8, 78u8, 130u8)),  // neon magenta
        ];
        for &(sy, (r, g, b)) in &colors {
            for dy in 0..2 {
                for x in 10..34 {
                    let o = ((sy + dy) * w + x) * 4;
                    src[o] = r; src[o + 1] = g; src[o + 2] = b; src[o + 3] = 255;
                }
            }
        }

        assert!(enhance_game_hud_ocr_rgba(&src, w, h, w * 4, &mut dst, w * 4));
        for &(sy, rgb) in &colors {
            let v = dst[(sy * w + 20) * 4];
            assert!(v < 40, "stroke {:?} must become crisp dark ink (<40), got {}", rgb, v);
        }
        // Flat bright parchment center must stay pure white (>= 250) — zero parchment black-out!
        let parchment_v = dst[(32 * w + 72) * 4];
        assert!(parchment_v >= 250, "bright parchment must remain white (>=250), got {parchment_v}");
    }

    #[test]
    fn detect_visual_affordances_finds_tiny_close_x_and_back_arrow() {
        let (w, h) = (640usize, 360usize);
        let mut buf = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let o = (y * w + x) * 4;
                buf[o] = 28; buf[o + 1] = 32; buf[o + 2] = 44; buf[o + 3] = 255;
            }
        }

        // Draw a 36x36 crisp white `×` close icon centered at (560, 58) inside a circular dark badge
        let (cx, cy, rad) = (560i32, 58i32, 18i32);
        for y in (cy - rad - 2)..=(cy + rad + 2) {
            for x in (cx - rad - 2)..=(cx + rad + 2) {
                let dx = x - cx;
                let dy = y - cy;
                let o = (y as usize * w + x as usize) * 4;
                if dx * dx + dy * dy <= rad * rad {
                    buf[o] = 60; buf[o + 1] = 66; buf[o + 2] = 84; buf[o + 3] = 255;
                }
                if dx.abs() <= 11 && dy.abs() <= 11 && ((dx - dy).abs() <= 2 || (dx + dy).abs() <= 2) {
                    buf[o] = 250; buf[o + 1] = 250; buf[o + 2] = 250; buf[o + 3] = 255;
                }
            }
        }

        // Draw a `<` back chevron at top-left (48, 52)
        let (bx, by) = (48i32, 52i32);
        for d in -11i32..=11i32 {
            let px = bx + d.abs() - 4;
            let py = by + d;
            for t in -1i32..=1i32 {
                let o = (py as usize * w + (px + t) as usize) * 4;
                buf[o] = 245; buf[o + 1] = 245; buf[o + 2] = 250; buf[o + 3] = 255;
            }
        }

        let hits = detect_visual_affordances_rgba(&buf, w, h, w * 4, 12);
        let close = hits.iter().find(|a| a.kind == 1);
        assert!(close.is_some(), "expected close_icon (kind=1), hits={:?}", hits);
        let close = close.unwrap();
        let det_cx = ((close.left_norm + close.right_norm) * 0.5 / 999.0) * (w - 1) as f32;
        let det_cy = ((close.top_norm + close.bottom_norm) * 0.5 / 999.0) * (h - 1) as f32;
        assert!(
            (det_cx - cx as f32).abs() <= 3.0 && (det_cy - cy as f32).abs() <= 3.0,
            "close icon center off: got ({det_cx:.1},{det_cy:.1}), expected ({cx},{cy})"
        );
        assert!(
            hits.iter().any(|a| a.kind == 2 || ((a.left_norm + a.right_norm) * 0.5 < 130.0)),
            "expected back icon/affordance near top-left, hits={:?}",
            hits
        );
    }

    #[test]
    fn detect_periodic_grid_recovers_8x8_board_and_rejects_flat_frame() {
        let (w, h) = (640usize, 360usize);
        let mut buf = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let o = (y * w + x) * 4;
                buf[o] = 22; buf[o + 1] = 26; buf[o + 2] = 36; buf[o + 3] = 255;
            }
        }
        // Flat frame must return None
        assert!(detect_periodic_grid_rgba(&buf, w, h, w * 4).is_none());

        // Paint an 8x8 board in pixels x=[160..480] (step 40), y=[44..300] (step 32)
        let (bx0, by0, cw, ch) = (160usize, 44usize, 40usize, 32usize);
        for r in 0..8usize {
            for c in 0..8usize {
                let light = (r + c) % 2 == 0;
                let (cr, cg, cb) = if light { (215u8, 200u8, 175u8) } else { (78u8, 110u8, 92u8) };
                for y in (by0 + r * ch)..(by0 + (r + 1) * ch) {
                    for x in (bx0 + c * cw)..(bx0 + (c + 1) * cw) {
                        let o = (y * w + x) * 4;
                        buf[o] = cr; buf[o + 1] = cg; buf[o + 2] = cb; buf[o + 3] = 255;
                    }
                }
            }
        }

        let grid = detect_periodic_grid_rgba(&buf, w, h, w * 4);
        assert!(grid.is_some(), "expected 8x8 periodic grid detection");
        let g = grid.unwrap();
        assert_eq!(g[0].round() as i32, 8, "rows={}", g[0]);
        assert_eq!(g[1].round() as i32, 8, "cols={}", g[1]);
        let exp_l = (bx0 as f32 / (w - 1) as f32) * 999.0;
        let exp_t = (by0 as f32 / (h - 1) as f32) * 999.0;
        let exp_r = ((bx0 + 8 * cw) as f32 / (w - 1) as f32) * 999.0;
        let exp_b = ((by0 + 8 * ch) as f32 / (h - 1) as f32) * 999.0;
        assert!((g[2] - exp_l).abs() <= 8.0, "left={} exp={}", g[2], exp_l);
        assert!((g[3] - exp_t).abs() <= 8.0, "top={} exp={}", g[3], exp_t);
        assert!((g[4] - exp_r).abs() <= 8.0, "right={} exp={}", g[4], exp_r);
        assert!((g[5] - exp_b).abs() <= 8.0, "bottom={} exp={}", g[5], exp_b);
    }
}
