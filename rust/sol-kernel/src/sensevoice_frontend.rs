// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! Zero-dependency Rust 2024 SenseVoice-Small On-Device ASR Acoustic Frontend +
//! Real-Time Adaptive Acoustic VAD / Spectral-Subtraction Noise Gate / Barge-In Kernel.
//!
//! Powers Alibaba FunAudioLLM **SenseVoice-Small INT8** directly through standard ONNX Runtime
//! (`[1, T_lfr, 560]` FP32 features) with **ZERO third-party Rust crates** and **100% self-developed DSP**:
//!
//! 1. **Exact Kaldi / FunASR 80-Bin Log-Mel Filterbank** (`compute_fbank_80`):
//!    - 16 kHz mono PCM `f32` (`[-1.0, 1.0]`, scaled by `32768.0` internally)
//!    - 400-sample (`25 ms`) frames, 160-sample (`10 ms`) shift, `snip_edges = true`
//!    - Per-frame DC offset removal, pre-emphasis `0.97`, Hamming window (`0.54 - 0.46 cos(...)`)
//!    - 512-point zero-padded real-to-complex Radix-4 FFT -> 257-bin power spectrum (`re^2 + im^2`)
//!    - 80 sparse triangular Mel filters (`20 Hz..8000 Hz`, `1127 * ln(1 + f / 700)`), `ln(max(E, 1.1920929e-7))`
//! 2. **Exact SenseVoice-Small LFR (`m=7, n=6`) Stacking + Optional CMVN** (`extract_sensevoice_lfr_560`):
//!    - Left-pads 3 copies of frame 0, stride 6, clamps right edge to last frame -> `ceil(T / 6) * 560`
//!    - Vectorized in-place `(x + neg_mean[j]) * inv_std[j]` when ONNX CMVN stats are provided
//! 3. **Real-Time Adaptive Acoustic VAD + Spectral-Subtraction Noise Gate + Barge-In** (`SolRustVadState`):
//!    - `< 0.05 ms` per 20 ms frame with zero per-frame heap allocations
//!    - Adaptive EWMA background noise floor & per-bin PSD tracker (locks during speech)
//!    - 256-pt real FFT speech-band (`300..3400 Hz`) ratio, Boll spectral subtraction,
//!      Wiener spectral flatness, and zero-crossing rate (ZCR)
//! 4. **Fast CTC Greedy Blank-Collapse Helpers** (`ctc_greedy_collapse`, `ctc_greedy_decode_logits`).

use core::f64::consts::PI;
use std::sync::OnceLock;

/// Expected input sample rate for SenseVoice-Small (16 kHz).
pub const SAMPLE_RATE: usize = 16_000;
/// Analysis frame length in samples (`25 ms` @ 16 kHz).
pub const FRAME_LENGTH: usize = 400;
/// Frame shift / hop in samples (`10 ms` @ 16 kHz).
pub const FRAME_SHIFT: usize = 160;
/// Zero-padded FFT size (`512` >= `400`).
pub const FFT_SIZE: usize = 512;
/// Number of non-redundant real-FFT bins (`FFT_SIZE / 2 + 1 = 257`).
pub const NUM_FFT_BINS: usize = FFT_SIZE / 2 + 1;
/// Number of Kaldi / FunASR Mel filterbank bins.
pub const NUM_MEL_BINS: usize = 80;
/// SenseVoice-Small LFR stacking window (`m = 7` frames).
pub const LFR_M: usize = 7;
/// SenseVoice-Small LFR frame stride (`n = 6` frames).
pub const LFR_N: usize = 6;
/// Left padding frames `(LFR_M - 1) / 2 = 3`.
pub const LFR_LEFT_PAD: usize = (LFR_M - 1) / 2;
/// Stacked LFR feature dimension (`80 * 7 = 560`).
pub const LFR_DIM: usize = NUM_MEL_BINS * LFR_M;
/// Kaldi / FunASR pre-emphasis coefficient.
pub const PREEMPH_COEFF: f32 = 0.97;
/// Kaldi PCM16 amplitude scale applied to `[-1.0, 1.0]` normalized audio.
pub const KALDI_PCM_SCALE: f32 = 32768.0;
/// Mel filterbank lower cutoff frequency (Hz).
pub const LOW_FREQ_HZ: f64 = 20.0;
/// Mel filterbank upper cutoff frequency (Hz, Nyquist @ 16 kHz).
pub const HIGH_FREQ_HZ: f64 = 8000.0;
/// Kaldi `FLT_EPSILON` log-energy floor.
pub const LOG_ENERGY_FLOOR: f32 = 1.1920929e-7;

/// VAD FFT length (256-point real FFT via 128-point complex Radix-2 FFT).
pub const VAD_FFT_SIZE: usize = 256;
/// Number of VAD power spectrum bins (`256 / 2 + 1 = 129`).
pub const VAD_PSD_BINS: usize = VAD_FFT_SIZE / 2 + 1;

// ============================================================================
// Precomputed Tables for 512-pt Real-FFT & 80-Bin Kaldi Mel Filterbank
// ============================================================================

struct MelFilter {
    start_bin: usize,
    weights: Vec<f32>,
}

struct FbankTables {
    hamming: [f32; FRAME_LENGTH],
    r4_digit_rev: [usize; 256],
    tw256_re: [f32; 256],
    tw256_im: [f32; 256],
    unpack_cos: [f32; 129],
    unpack_sin: [f32; 129],
    mel_filters: Vec<MelFilter>,
}

static FBANK_TABLES: OnceLock<FbankTables> = OnceLock::new();

#[inline]
pub fn hz_to_mel(freq_hz: f64) -> f64 {
    1127.0 * (1.0 + freq_hz / 700.0).ln()
}

#[inline]
pub fn mel_to_hz(mel: f64) -> f64 {
    700.0 * ((mel / 1127.0).exp() - 1.0)
}

fn fbank_tables() -> &'static FbankTables {
    FBANK_TABLES.get_or_init(|| {
        // 1. Exact Kaldi / FunASR Hamming window: 0.54 - 0.46 * cos(2 * pi * n / (N - 1))
        let mut hamming = [0.0f32; FRAME_LENGTH];
        let denom = (FRAME_LENGTH - 1) as f64;
        for (n, dst) in hamming.iter_mut().enumerate() {
            let w = 0.54 - 0.46 * (2.0 * PI * (n as f64) / denom).cos();
            *dst = w as f32;
        }

        // 2. Base-4 digit reversal for 256-pt (4^4) Radix-4 complex FFT
        let mut r4_digit_rev = [0usize; 256];
        for (i, dst) in r4_digit_rev.iter_mut().enumerate() {
            let mut v = i;
            let mut r = 0usize;
            for _ in 0..4 {
                r = (r << 2) | (v & 3);
                v >>= 2;
            }
            *dst = r;
        }

        // 3. Twiddle table W_256^k = exp(-i * 2*pi * k / 256)
        let mut tw256_re = [0.0f32; 256];
        let mut tw256_im = [0.0f32; 256];
        for k in 0..256 {
            let angle = -2.0 * PI * (k as f64) / 256.0;
            tw256_re[k] = angle.cos() as f32;
            tw256_im[k] = angle.sin() as f32;
        }

        // 4. Real-to-complex unpack twiddles W_512^k = exp(-i * 2*pi * k / 512), k = 0..=128
        let mut unpack_cos = [0.0f32; 129];
        let mut unpack_sin = [0.0f32; 129];
        for k in 0..=128 {
            let angle = -2.0 * PI * (k as f64) / (FFT_SIZE as f64);
            unpack_cos[k] = angle.cos() as f32;
            unpack_sin[k] = angle.sin() as f32;
        }

        // 5. Exact Kaldi / FunASR 80 sparse triangular Mel filters (20..8000 Hz)
        let mel_low = hz_to_mel(LOW_FREQ_HZ);
        let mel_high = hz_to_mel(HIGH_FREQ_HZ);
        let mel_delta = (mel_high - mel_low) / ((NUM_MEL_BINS + 1) as f64);
        let fft_bin_width = (SAMPLE_RATE as f64) / (FFT_SIZE as f64); // 31.25 Hz

        let mut mel_filters = Vec::with_capacity(NUM_MEL_BINS);
        for bin in 0..NUM_MEL_BINS {
            let left_mel = mel_low + (bin as f64) * mel_delta;
            let center_mel = mel_low + ((bin + 1) as f64) * mel_delta;
            let right_mel = mel_low + ((bin + 2) as f64) * mel_delta;

            let mut start_bin = NUM_FFT_BINS;
            let mut weights = Vec::new();
            for k in 0..NUM_FFT_BINS {
                let freq = (k as f64) * fft_bin_width;
                let mel = hz_to_mel(freq);
                let up_slope = (mel - left_mel) / (center_mel - left_mel);
                let down_slope = (right_mel - mel) / (right_mel - center_mel);
                let w = up_slope.min(down_slope);
                if w > 0.0 {
                    if start_bin == NUM_FFT_BINS {
                        start_bin = k;
                    }
                    weights.push(w as f32);
                } else if start_bin != NUM_FFT_BINS {
                    break;
                }
            }
            if start_bin == NUM_FFT_BINS {
                start_bin = 0;
            }
            mel_filters.push(MelFilter { start_bin, weights });
        }

        FbankTables {
            hamming,
            r4_digit_rev,
            tw256_re,
            tw256_im,
            unpack_cos,
            unpack_sin,
            mel_filters,
        }
    })
}

/// Computes the 257-bin power spectrum (`re^2 + im^2`) of a 400-sample real frame
/// zero-padded to 512 points via a packed 256-point Radix-4 complex FFT.
#[inline]
fn rfft_512_power_spectrum(
    frame400: &[f32; FRAME_LENGTH],
    tables: &FbankTables,
    re: &mut [f32; 256],
    im: &mut [f32; 256],
    power: &mut [f32; NUM_FFT_BINS],
) {
    let rev = &tables.r4_digit_rev;

    // Pack 400 real samples (plus 112 trailing zeros) into 256 complex samples
    // z[n] = x[2n] + i * x[2n+1] in base-4 digit-reversed order.
    for n in 0..200 {
        let dst = rev[n];
        re[dst] = frame400[n * 2];
        im[dst] = frame400[n * 2 + 1];
    }
    for n in 200..256 {
        let dst = rev[n];
        re[dst] = 0.0;
        im[dst] = 0.0;
    }

    // Stage 0 (q = 1, stride = 4): all twiddles are 1.0 + 0i (zero complex muls!)
    let mut base = 0usize;
    while base < 256 {
        let a0r = re[base];
        let a0i = im[base];
        let a1r = re[base + 1];
        let a1i = im[base + 1];
        let a2r = re[base + 2];
        let a2i = im[base + 2];
        let a3r = re[base + 3];
        let a3i = im[base + 3];

        let t0r = a0r + a2r;
        let t0i = a0i + a2i;
        let t1r = a0r - a2r;
        let t1i = a0i - a2i;
        let t2r = a1r + a3r;
        let t2i = a1i + a3i;
        let t3r = a1r - a3r;
        let t3i = a1i - a3i;

        re[base] = t0r + t2r;
        im[base] = t0i + t2i;
        re[base + 1] = t1r + t3i;
        im[base + 1] = t1i - t3r;
        re[base + 2] = t0r - t2r;
        im[base + 2] = t0i - t2i;
        re[base + 3] = t1r - t3i;
        im[base + 3] = t1i + t3r;

        base += 4;
    }

    // Stages 1, 2, 3 (q = 4, 16, 64)
    let tw_re = &tables.tw256_re;
    let tw_im = &tables.tw256_im;
    let mut q = 4usize;
    let mut tw_step = 16usize; // 256 / (4 * q)
    while q < 256 {
        let len = q << 2;
        let mut blk = 0usize;
        while blk < 256 {
            // j = 0: twiddles are 1.0
            {
                let i0 = blk;
                let i1 = i0 + q;
                let i2 = i1 + q;
                let i3 = i2 + q;

                let a0r = re[i0];
                let a0i = im[i0];
                let a1r = re[i1];
                let a1i = im[i1];
                let a2r = re[i2];
                let a2i = im[i2];
                let a3r = re[i3];
                let a3i = im[i3];

                let t0r = a0r + a2r;
                let t0i = a0i + a2i;
                let t1r = a0r - a2r;
                let t1i = a0i - a2i;
                let t2r = a1r + a3r;
                let t2i = a1i + a3i;
                let t3r = a1r - a3r;
                let t3i = a1i - a3i;

                re[i0] = t0r + t2r;
                im[i0] = t0i + t2i;
                re[i1] = t1r + t3i;
                im[i1] = t1i - t3r;
                re[i2] = t0r - t2r;
                im[i2] = t0i - t2i;
                re[i3] = t1r - t3i;
                im[i3] = t1i + t3r;
            }

            let mut tw1_idx = tw_step;
            for j in 1..q {
                let tw2_idx = (tw1_idx << 1) & 255;
                let tw3_idx = (tw1_idx + tw2_idx) & 255;

                let w1r = tw_re[tw1_idx];
                let w1i = tw_im[tw1_idx];
                let w2r = tw_re[tw2_idx];
                let w2i = tw_im[tw2_idx];
                let w3r = tw_re[tw3_idx];
                let w3i = tw_im[tw3_idx];

                let i0 = blk + j;
                let i1 = i0 + q;
                let i2 = i1 + q;
                let i3 = i2 + q;

                let a0r = re[i0];
                let a0i = im[i0];

                let x1r = re[i1];
                let x1i = im[i1];
                let a1r = w1r * x1r - w1i * x1i;
                let a1i = w1r * x1i + w1i * x1r;

                let x2r = re[i2];
                let x2i = im[i2];
                let a2r = w2r * x2r - w2i * x2i;
                let a2i = w2r * x2i + w2i * x2r;

                let x3r = re[i3];
                let x3i = im[i3];
                let a3r = w3r * x3r - w3i * x3i;
                let a3i = w3r * x3i + w3i * x3r;

                let t0r = a0r + a2r;
                let t0i = a0i + a2i;
                let t1r = a0r - a2r;
                let t1i = a0i - a2i;
                let t2r = a1r + a3r;
                let t2i = a1i + a3i;
                let t3r = a1r - a3r;
                let t3i = a1i - a3i;

                re[i0] = t0r + t2r;
                im[i0] = t0i + t2i;
                re[i1] = t1r + t3i;
                im[i1] = t1i - t3r;
                re[i2] = t0r - t2r;
                im[i2] = t0i - t2i;
                re[i3] = t1r - t3i;
                im[i3] = t1i + t3r;

                tw1_idx += tw_step;
            }
            blk += len;
        }
        q <<= 2;
        tw_step >>= 2;
    }

    // Unpack 256-pt complex DFT Z[0..256] into 257 real-DFT power spectrum bins |X[0..=256]|^2
    let dc = re[0] + im[0];
    let nyq = re[0] - im[0];
    power[0] = dc * dc;
    power[256] = nyq * nyq;

    let ucos = &tables.unpack_cos;
    let usin = &tables.unpack_sin;
    for k in 1..128 {
        let kp = 256 - k;
        let zkr = re[k];
        let zki = im[k];
        let zkpr = re[kp];
        let zkpi = im[kp];

        let er = 0.5 * (zkr + zkpr);
        let ei = 0.5 * (zki - zkpi);
        let or = 0.5 * (zki + zkpi);
        let oi = 0.5 * (zkpr - zkr);

        let ck = ucos[k];
        let sk = usin[k];
        let tr = ck * or - sk * oi;
        let ti = ck * oi + sk * or;

        let xr_lo = er + tr;
        let xi_lo = ei + ti;
        power[k] = xr_lo * xr_lo + xi_lo * xi_lo;

        let xr_hi = er - tr;
        let xi_hi = ei - ti;
        power[kp] = xr_hi * xr_hi + xi_hi * xi_hi;
    }

    // Center bin k = 128 (N/4)
    let c_r = re[128];
    let c_i = im[128];
    power[128] = c_r * c_r + c_i * c_i;
}

// ============================================================================
// Public SenseVoice-Small Fbank + LFR(7,6) + CMVN API
// ============================================================================

/// Returns the exact Kaldi `snip_edges = true` fbank frame count for `num_samples` at 16 kHz.
#[inline]
pub fn fbank_num_frames(num_samples: usize) -> usize {
    if num_samples < FRAME_LENGTH {
        0
    } else {
        1 + (num_samples - FRAME_LENGTH) / FRAME_SHIFT
    }
}

/// Returns the exact FunASR LFR (`m = 7, n = 6`) output frame count `ceil(T / 6)`.
#[inline]
pub fn lfr_num_frames(num_fbank_frames: usize) -> usize {
    if num_fbank_frames == 0 {
        0
    } else {
        num_fbank_frames.div_ceil(LFR_N)
    }
}

/// Computes exact Kaldi / FunASR 80-bin Log-Mel Filterbank features (`[T_fbank * 80]`) into `out`.
/// Returns `T_fbank`.
pub fn compute_fbank_80_into(pcm_f32: &[f32], out: &mut Vec<f32>) -> usize {
    let t_fbank = fbank_num_frames(pcm_f32.len());
    out.clear();
    if t_fbank == 0 {
        return 0;
    }

    let tables = fbank_tables();
    let hamming = &tables.hamming;
    let filters = &tables.mel_filters;

    out.resize(t_fbank * NUM_MEL_BINS, 0.0);

    let mut frame = [0.0f32; FRAME_LENGTH];
    let mut fft_re = [0.0f32; 256];
    let mut fft_im = [0.0f32; 256];
    let mut power = [0.0f32; NUM_FFT_BINS];

    for t in 0..t_fbank {
        let start = t * FRAME_SHIFT;
        let src = &pcm_f32[start..start + FRAME_LENGTH];

        // 1. Scale by 32768.0 (Kaldi PCM16 scale) and accumulate DC offset
        let mut sum = 0.0f32;
        for (dst, &s) in frame.iter_mut().zip(src.iter()) {
            let v = if s.is_finite() { s * KALDI_PCM_SCALE } else { 0.0 };
            *dst = v;
            sum += v;
        }
        let mean = sum * (1.0 / FRAME_LENGTH as f32);

        // 2. Remove DC offset
        for v in frame.iter_mut() {
            *v -= mean;
        }

        // 3. Pre-emphasis (0.97) in reverse in-place, then apply Hamming window
        for i in (1..FRAME_LENGTH).rev() {
            frame[i] = (frame[i] - PREEMPH_COEFF * frame[i - 1]) * hamming[i];
        }
        frame[0] = (frame[0] * (1.0 - PREEMPH_COEFF)) * hamming[0];

        // 4. 512-pt zero-padded Real-FFT -> 257 power spectrum bins
        rfft_512_power_spectrum(&frame, tables, &mut fft_re, &mut fft_im, &mut power);

        // 5. 80 sparse triangular Mel filters -> ln(max(energy, 1.1920929e-7))
        let out_row = &mut out[t * NUM_MEL_BINS..(t + 1) * NUM_MEL_BINS];
        for (m, filt) in filters.iter().enumerate() {
            let p_slice = &power[filt.start_bin..filt.start_bin + filt.weights.len()];
            let mut energy = 0.0f32;
            for (&p, &w) in p_slice.iter().zip(filt.weights.iter()) {
                energy += p * w;
            }
            out_row[m] = energy.max(LOG_ENERGY_FLOOR).ln();
        }
    }

    t_fbank
}

/// Computes exact Kaldi / FunASR 80-bin Log-Mel Filterbank features for 16 kHz mono PCM `f32`.
///
/// Output layout is flat row-major `[T_fbank * 80]`, where `T_fbank = fbank_num_frames(pcm_f32.len())`.
pub fn compute_fbank_80(pcm_f32: &[f32]) -> Vec<f32> {
    let mut out = Vec::new();
    let _ = compute_fbank_80_into(pcm_f32, &mut out);
    out
}

/// Applies SenseVoice-Small LFR (`m = 7, n = 6`) stacking and optional CMVN normalization
/// to an existing `[num_frames * 80]` fbank feature buffer.
pub fn apply_lfr_560(
    fbank_80: &[f32],
    num_frames: usize,
    cmvn_neg_mean: Option<&[f32]>,
    cmvn_inv_std: Option<&[f32]>,
) -> Vec<f32> {
    if num_frames == 0 || fbank_80.len() < num_frames * NUM_MEL_BINS {
        return Vec::new();
    }

    let t_lfr = lfr_num_frames(num_frames);
    let mut out = vec![0.0f32; t_lfr * LFR_DIM];
    let last_frame = num_frames - 1;

    for i in 0..t_lfr {
        let base_pos = i * LFR_N;
        let dst_lfr = &mut out[i * LFR_DIM..(i + 1) * LFR_DIM];
        for k in 0..LFR_M {
            let pos = base_pos + k;
            let src_idx = if pos < LFR_LEFT_PAD {
                0
            } else {
                (pos - LFR_LEFT_PAD).min(last_frame)
            };
            let src_row = &fbank_80[src_idx * NUM_MEL_BINS..(src_idx + 1) * NUM_MEL_BINS];
            let dst_slot = &mut dst_lfr[k * NUM_MEL_BINS..(k + 1) * NUM_MEL_BINS];
            dst_slot.copy_from_slice(src_row);
        }
    }

    if let (Some(nm), Some(is)) = (cmvn_neg_mean, cmvn_inv_std)
        && nm.len() == LFR_DIM
        && is.len() == LFR_DIM
    {
        let nm560: &[f32; LFR_DIM] = nm.try_into().unwrap();
        let is560: &[f32; LFR_DIM] = is.try_into().unwrap();
        for frame in out.chunks_exact_mut(LFR_DIM) {
            for j in 0..LFR_DIM {
                frame[j] = (frame[j] + nm560[j]) * is560[j];
            }
        }
    }

    out
}

/// End-to-end SenseVoice-Small acoustic frontend:
/// `16 kHz mono PCM f32` -> `80-bin Kaldi Log-Mel` -> `LFR(m=7, n=6)` -> optional `CMVN`
/// -> flat `Vec<f32>` of shape `[T_lfr * 560]` ready for ONNX Runtime `[1, T_lfr, 560]`.
pub fn extract_sensevoice_lfr_560(
    pcm_f32: &[f32],
    cmvn_neg_mean: Option<&[f32]>,
    cmvn_inv_std: Option<&[f32]>,
) -> Vec<f32> {
    let mut fbank = Vec::new();
    let t_fbank = compute_fbank_80_into(pcm_f32, &mut fbank);
    if t_fbank == 0 {
        return Vec::new();
    }
    apply_lfr_560(&fbank, t_fbank, cmvn_neg_mean, cmvn_inv_std)
}

// ============================================================================
// Fast CTC Greedy Blank-Collapse Helpers
// ============================================================================

/// Collapses consecutive duplicate token IDs and strips `blank_id` (typically `0`)
/// according to exact CTC decoding rules (`[5, 5, 0, 5, 7, 7]` -> `[5, 5, 7]`).
pub fn ctc_greedy_collapse(token_ids: &[i32], blank_id: i32) -> Vec<i32> {
    let mut out = Vec::with_capacity(token_ids.len() / 2);
    let mut prev: Option<i32> = None;
    for &id in token_ids {
        if prev != Some(id) {
            if id != blank_id {
                out.push(id);
            }
            prev = Some(id);
        }
    }
    out
}

/// Streaming argmax + CTC blank-collapse directly over flat `[num_frames * vocab_size]` logits.
pub fn ctc_greedy_decode_logits(
    logits: &[f32],
    num_frames: usize,
    vocab_size: usize,
    blank_id: i32,
) -> Vec<i32> {
    if num_frames == 0 || vocab_size == 0 {
        return Vec::new();
    }
    let Some(needed) = num_frames.checked_mul(vocab_size) else {
        return Vec::new();
    };
    if logits.len() < needed {
        return Vec::new();
    }

    let mut out = Vec::with_capacity(num_frames / 2);
    let mut prev: Option<i32> = None;
    for t in 0..num_frames {
        let row = &logits[t * vocab_size..(t + 1) * vocab_size];
        let mut best_id = 0usize;
        let mut best_val = f32::NEG_INFINITY;
        for (v_idx, &val) in row.iter().enumerate() {
            if val.is_finite() && val > best_val {
                best_val = val;
                best_id = v_idx;
            }
        }
        let id = best_id as i32;
        if prev != Some(id) {
            if id != blank_id {
                out.push(id);
            }
            prev = Some(id);
        }
    }
    out
}

// ============================================================================
// Real-Time Adaptive Acoustic VAD + Spectral-Subtraction Noise Gate + Barge-In
// ============================================================================

struct VadFftTables {
    hann: [f32; VAD_FFT_SIZE],
    bit_rev_128: [usize; 128],
    tw128_re: [f32; 64],
    tw128_im: [f32; 64],
    unpack_cos: [f32; 65],
    unpack_sin: [f32; 65],
}

static VAD_FFT_TABLES: OnceLock<VadFftTables> = OnceLock::new();

fn vad_fft_tables() -> &'static VadFftTables {
    VAD_FFT_TABLES.get_or_init(|| {
        let mut hann = [0.0f32; VAD_FFT_SIZE];
        let denom = (VAD_FFT_SIZE - 1) as f64;
        for (n, dst) in hann.iter_mut().enumerate() {
            *dst = (0.5 * (1.0 - (2.0 * PI * (n as f64) / denom).cos())) as f32;
        }

        let mut bit_rev_128 = [0usize; 128];
        for (i, dst) in bit_rev_128.iter_mut().enumerate() {
            let mut v = i;
            let mut r = 0usize;
            for _ in 0..7 {
                r = (r << 1) | (v & 1);
                v >>= 1;
            }
            *dst = r;
        }

        let mut tw128_re = [0.0f32; 64];
        let mut tw128_im = [0.0f32; 64];
        for k in 0..64 {
            let angle = -2.0 * PI * (k as f64) / 128.0;
            tw128_re[k] = angle.cos() as f32;
            tw128_im[k] = angle.sin() as f32;
        }

        let mut unpack_cos = [0.0f32; 65];
        let mut unpack_sin = [0.0f32; 65];
        for k in 0..=64 {
            let angle = -2.0 * PI * (k as f64) / (VAD_FFT_SIZE as f64);
            unpack_cos[k] = angle.cos() as f32;
            unpack_sin[k] = angle.sin() as f32;
        }

        VadFftTables {
            hann,
            bit_rev_128,
            tw128_re,
            tw128_im,
            unpack_cos,
            unpack_sin,
        }
    })
}

/// Fast 256-point real-to-complex FFT power spectrum (129 bins) via 128-point complex Radix-2 FFT.
#[inline]
fn rfft_256_power_spectrum(
    windowed256: &[f32; VAD_FFT_SIZE],
    tables: &VadFftTables,
    re: &mut [f32; 128],
    im: &mut [f32; 128],
    psd: &mut [f32; VAD_PSD_BINS],
) {
    let rev = &tables.bit_rev_128;
    for n in 0..128 {
        let dst = rev[n];
        re[dst] = windowed256[n * 2];
        im[dst] = windowed256[n * 2 + 1];
    }

    let tw_re = &tables.tw128_re;
    let tw_im = &tables.tw128_im;
    let mut len = 2usize;
    while len <= 128 {
        let half = len >> 1;
        let step = 128 / len;
        let mut base = 0usize;
        while base < 128 {
            for j in 0..half {
                let tw = j * step;
                let wr = tw_re[tw];
                let wi = tw_im[tw];
                let u = base + j;
                let v = u + half;
                let vr = re[v];
                let vi = im[v];
                let tr = wr * vr - wi * vi;
                let ti = wr * vi + wi * vr;
                let ur = re[u];
                let ui = im[u];
                re[u] = ur + tr;
                im[u] = ui + ti;
                re[v] = ur - tr;
                im[v] = ui - ti;
            }
            base += len;
        }
        len <<= 1;
    }

    let dc = re[0] + im[0];
    let nyq = re[0] - im[0];
    psd[0] = dc * dc;
    psd[128] = nyq * nyq;

    let ucos = &tables.unpack_cos;
    let usin = &tables.unpack_sin;
    for k in 1..64 {
        let kp = 128 - k;
        let zkr = re[k];
        let zki = im[k];
        let zkpr = re[kp];
        let zkpi = im[kp];

        let er = 0.5 * (zkr + zkpr);
        let ei = 0.5 * (zki - zkpi);
        let or = 0.5 * (zki + zkpi);
        let oi = 0.5 * (zkpr - zkr);

        let ck = ucos[k];
        let sk = usin[k];
        let tr = ck * or - sk * oi;
        let ti = ck * oi + sk * or;

        let x_lo_r = er + tr;
        let x_lo_i = ei + ti;
        psd[k] = x_lo_r * x_lo_r + x_lo_i * x_lo_i;

        let x_hi_r = er - tr;
        let x_hi_i = ei - ti;
        psd[kp] = x_hi_r * x_hi_r + x_hi_i * x_hi_i;
    }
    let cr = re[64];
    let ci = im[64];
    psd[64] = cr * cr + ci * ci;
}

/// Output metrics of a single real-time VAD frame analysis.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct VadFrameResult {
    pub is_speech: bool,
    pub rms_norm: f32,
    pub speech_prob: f32,
    pub barge_in: bool,
    pub snr_db: f32,
}

impl VadFrameResult {
    #[inline]
    pub fn to_array5(&self) -> [f32; 5] {
        [
            if self.is_speech { 1.0 } else { 0.0 },
            self.rms_norm,
            self.speech_prob,
            if self.barge_in { 1.0 } else { 0.0 },
            self.snr_db,
        ]
    }
}

/// Real-Time Adaptive Rust Acoustic VAD + Spectral-Subtraction Noise Gate + Barge-In State.
pub struct SolRustVadState {
    sample_rate: u32,
    speech_bin_lo: usize,
    speech_bin_hi: usize,
    noise_rms: f32,
    noise_psd: [f32; VAD_PSD_BINS],
    noise_psd_seeded: bool,
    frame_count: u64,
    smooth_speech_prob: f32,
    last_snr_db: f32,
    is_speech: bool,
    speech_streak: u32,
    hangover_remaining: u32,
    barge_in_streak: u32,
    /// Reusable JNI input scratch buffer to guarantee zero per-frame allocations.
    pub(crate) io_scratch: Vec<f32>,
    fft_windowed: [f32; VAD_FFT_SIZE],
    fft_re: [f32; 128],
    fft_im: [f32; 128],
    psd_scratch: [f32; VAD_PSD_BINS],
}

impl SolRustVadState {
    const INITIAL_NOISE_RMS: f32 = 0.003;
    const MIN_NOISE_RMS: f32 = 1.0e-4;
    const HANGOVER_FRAMES: u32 = 6; // ~120 ms @ 20 ms/frame
    const SPECTRAL_SUB_ALPHA: f32 = 1.5;
    const SPECTRAL_SUB_BETA: f32 = 0.05;

    pub fn new(sample_rate: u32) -> Self {
        let sr = sample_rate.clamp(8_000, 48_000);
        let df = (sr as f32) / (VAD_FFT_SIZE as f32);
        let speech_bin_lo = ((300.0 / df).floor() as usize).clamp(1, VAD_PSD_BINS - 2);
        let speech_bin_hi = ((3400.0 / df).ceil() as usize).clamp(speech_bin_lo + 1, VAD_PSD_BINS - 1);

        Self {
            sample_rate: sr,
            speech_bin_lo,
            speech_bin_hi,
            noise_rms: Self::INITIAL_NOISE_RMS,
            noise_psd: [1.0e-6; VAD_PSD_BINS],
            noise_psd_seeded: false,
            frame_count: 0,
            smooth_speech_prob: 0.0,
            last_snr_db: -20.0,
            is_speech: false,
            speech_streak: 0,
            hangover_remaining: 0,
            barge_in_streak: 0,
            io_scratch: Vec::with_capacity(640),
            fft_windowed: [0.0; VAD_FFT_SIZE],
            fft_re: [0.0; 128],
            fft_im: [0.0; 128],
            psd_scratch: [0.0; VAD_PSD_BINS],
        }
    }

    #[inline]
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    pub fn reset(&mut self) {
        self.noise_rms = Self::INITIAL_NOISE_RMS;
        self.noise_psd.fill(1.0e-6);
        self.noise_psd_seeded = false;
        self.frame_count = 0;
        self.smooth_speech_prob = 0.0;
        self.last_snr_db = -20.0;
        self.is_speech = false;
        self.speech_streak = 0;
        self.hangover_remaining = 0;
        self.barge_in_streak = 0;
    }

    /// Analyzes a mono `i16` PCM frame (typically 20 ms = 320 samples @ 16 kHz).
    pub fn analyze_frame_i16(&mut self, pcm_i16: &[i16], is_playback_active: bool) -> VadFrameResult {
        let mut buf = core::mem::take(&mut self.io_scratch);
        buf.clear();
        buf.reserve(pcm_i16.len());
        const INV_I16: f32 = 1.0 / 32768.0;
        for &s in pcm_i16 {
            buf.push((s as f32) * INV_I16);
        }
        let res = self.analyze_frame_f32(&buf, is_playback_active);
        self.io_scratch = buf;
        res
    }

    /// Analyzes a mono `f32` (`[-1.0, 1.0]`) PCM frame (typically 20 ms = 320 samples @ 16 kHz)
    /// in `< 0.05 ms` with zero heap allocations.
    pub fn analyze_frame_f32(&mut self, pcm_f32: &[f32], is_playback_active: bool) -> VadFrameResult {
        if pcm_f32.is_empty() {
            return VadFrameResult {
                is_speech: false,
                rms_norm: 0.0,
                speech_prob: 0.0,
                barge_in: false,
                snr_db: -20.0,
            };
        }

        let n = pcm_f32.len();

        // 1. Frame mean (DC removal), RMS energy, and Zero-Crossing Rate (ZCR)
        let mut sum = 0.0f32;
        for &raw in pcm_f32 {
            if raw.is_finite() {
                sum += raw;
            }
        }
        let dc = sum / (n as f32);

        let mut sum_sq = 0.0f32;
        let mut zc_count = 0u32;
        let mut prev_pos = false;
        for (idx, &raw) in pcm_f32.iter().enumerate() {
            let x = if raw.is_finite() { raw - dc } else { 0.0 };
            sum_sq += x * x;
            let pos = x >= 0.0;
            if idx > 0 && pos != prev_pos {
                zc_count += 1;
            }
            prev_pos = pos;
        }
        let rms = (sum_sq / (n as f32)).sqrt();
        let rms_norm = rms.clamp(0.0, 1.0);
        let zcr = if n > 1 {
            (zc_count as f32) / ((n - 1) as f32)
        } else {
            0.0
        };
        let zcr_hz = zcr * (self.sample_rate as f32) * 0.5;

        // 2. Prepare 256-sample Hann-windowed centered slice (or zero-padded if n < 256)
        let tables = vad_fft_tables();
        let hann = &tables.hann;
        if n >= VAD_FFT_SIZE {
            let offset = (n - VAD_FFT_SIZE) / 2;
            let slice = &pcm_f32[offset..offset + VAD_FFT_SIZE];
            for i in 0..VAD_FFT_SIZE {
                let raw = slice[i];
                let x = if raw.is_finite() { raw - dc } else { 0.0 };
                self.fft_windowed[i] = x * hann[i];
            }
        } else {
            for i in 0..n {
                let raw = pcm_f32[i];
                let x = if raw.is_finite() { raw - dc } else { 0.0 };
                self.fft_windowed[i] = x * hann[i];
            }
            for i in n..VAD_FFT_SIZE {
                self.fft_windowed[i] = 0.0;
            }
        }

        // 3. 256-pt Real-FFT power spectrum (bins 0..=128)
        rfft_256_power_spectrum(
            &self.fft_windowed,
            tables,
            &mut self.fft_re,
            &mut self.fft_im,
            &mut self.psd_scratch,
        );

        // 4. Band-limited speech energy (300..3400 Hz), Boll spectral subtraction, & Wiener entropy (SFM)
        let mut total_psd = 0.0f32;
        let mut speech_psd = 0.0f32;
        let mut clean_speech_psd = 0.0f32;
        let mut noise_speech_psd = 0.0f32;
        let mut log_psd_sum = 0.0f32;
        let psd_bins_count = (VAD_PSD_BINS - 1) as f32; // bins 1..=128 (128 bins)

        for k in 1..VAD_PSD_BINS {
            let p = self.psd_scratch[k].max(0.0);
            total_psd += p;
            log_psd_sum += (p + 1.0e-12).ln();
            if k >= self.speech_bin_lo && k <= self.speech_bin_hi {
                speech_psd += p;
                let np = self.noise_psd[k];
                noise_speech_psd += np;
                let clean_p = (p - Self::SPECTRAL_SUB_ALPHA * np).max(Self::SPECTRAL_SUB_BETA * p);
                clean_speech_psd += clean_p;
            }
        }

        let speech_band_ratio = speech_psd / (total_psd + 1.0e-12);
        let arith_mean = total_psd / psd_bins_count;
        let geom_mean = (log_psd_sum / psd_bins_count).exp();
        let spectral_flatness = if arith_mean > 1.0e-12 {
            (geom_mean / arith_mean).clamp(0.0, 1.0)
        } else {
            1.0
        };
        let clean_ratio = (clean_speech_psd / (speech_psd + 1.0e-12)).clamp(0.0, 1.0);

        // 5. SNR estimation (broadband + spectral-subtracted speech band)
        let rms_snr_db = 20.0 * ((rms + 1.0e-7) / (self.noise_rms + 1.0e-7)).log10();
        let snr_db = if self.noise_psd_seeded {
            let band_snr_db =
                10.0 * ((clean_speech_psd + 1.0e-12) / (noise_speech_psd + 1.0e-12)).log10();
            (0.55 * rms_snr_db + 0.45 * band_snr_db).clamp(-20.0, 60.0)
        } else {
            rms_snr_db.clamp(-20.0, 60.0)
        };
        self.last_snr_db = snr_db;

        // 6. Voice-feature probability score separating human speech from white/fan/AC/hum noise
        let abs_level_score = ((rms - 0.0015) / 0.0085).clamp(0.0, 1.0);
        let snr_score = 1.0 / (1.0 + (-((snr_db - 6.0) * 0.35)).exp());
        let band_score = ((speech_band_ratio - 0.44) / 0.36).clamp(0.0, 1.0);
        let tonality_score = ((1.0 - spectral_flatness - 0.44) / 0.40).clamp(0.0, 1.0);
        let zcr_score = if zcr_hz < 100.0 {
            (zcr_hz / 100.0).clamp(0.0, 1.0)
        } else if zcr_hz <= 3000.0 {
            1.0
        } else {
            (1.0 - (zcr_hz - 3000.0) / 1400.0).clamp(0.0, 1.0)
        };

        // Gate tonality/ZCR by presence of speech-band energy so out-of-band hum/whistles never trigger
        let band_gate = 0.25 + 0.75 * band_score;
        let spectral_voice = (0.42 * band_score + 0.38 * tonality_score + 0.20 * zcr_score) * band_gate;
        let energy_voice = abs_level_score
            * if self.noise_psd_seeded {
                0.65 * snr_score + 0.35 * clean_ratio
            } else {
                snr_score
            };
        let raw_prob = (spectral_voice * energy_voice).clamp(0.0, 1.0);

        // Smooth speech probability (fast attack, controlled decay)
        self.smooth_speech_prob = if raw_prob > self.smooth_speech_prob {
            0.30 * self.smooth_speech_prob + 0.70 * raw_prob
        } else {
            0.65 * self.smooth_speech_prob + 0.35 * raw_prob
        };

        // 7. Adaptive EWMA noise floor & PSD update (locks during speech!)
        let is_likely_noise = !self.is_speech && raw_prob < 0.38;
        if is_likely_noise {
            let alpha = if self.frame_count < 10 {
                0.28f32
            } else if rms < self.noise_rms {
                0.18f32
            } else {
                0.06f32
            };
            self.noise_rms = ((1.0 - alpha) * self.noise_rms + alpha * rms).max(Self::MIN_NOISE_RMS);
            if !self.noise_psd_seeded {
                for k in 0..VAD_PSD_BINS {
                    self.noise_psd[k] = self.psd_scratch[k].max(1.0e-10);
                }
                self.noise_psd_seeded = true;
            } else {
                for k in 0..VAD_PSD_BINS {
                    let p = self.psd_scratch[k].max(1.0e-10);
                    self.noise_psd[k] = (1.0 - alpha) * self.noise_psd[k] + alpha * p;
                }
            }
        } else if rms < self.noise_rms {
            // Allow noise floor to gently track downward even if speech just ended
            self.noise_rms = (0.95 * self.noise_rms + 0.05 * rms).max(Self::MIN_NOISE_RMS);
        }

        // 8. Speech + Hangover + Barge-In State Machine
        let strong_onset = raw_prob >= 0.58 && snr_db >= 6.0;
        let moderate_voice = self.smooth_speech_prob >= 0.48 && raw_prob >= 0.42;
        if strong_onset || moderate_voice {
            self.speech_streak = self.speech_streak.saturating_add(1);
        } else {
            self.speech_streak = 0;
        }

        if strong_onset || self.speech_streak >= 2 {
            self.is_speech = true;
            self.hangover_remaining = Self::HANGOVER_FRAMES;
        } else if self.is_speech {
            if self.smooth_speech_prob >= 0.36 {
                self.hangover_remaining = self.hangover_remaining.max(2);
            } else if self.hangover_remaining > 0 {
                self.hangover_remaining -= 1;
            } else {
                self.is_speech = false;
            }
        }

        let barge_in = if is_playback_active {
            let strong_interrupt = self.is_speech
                && self.smooth_speech_prob >= 0.62
                && snr_db >= 8.0
                && rms >= 0.015;
            if strong_interrupt {
                self.barge_in_streak = self.barge_in_streak.saturating_add(1);
            } else {
                self.barge_in_streak = 0;
            }
            strong_interrupt
                && (self.barge_in_streak >= 2
                    || (self.smooth_speech_prob >= 0.72 && snr_db >= 11.0 && rms >= 0.025))
        } else {
            self.barge_in_streak = 0;
            false
        };

        self.frame_count = self.frame_count.saturating_add(1);

        VadFrameResult {
            is_speech: self.is_speech,
            rms_norm,
            speech_prob: self.smooth_speech_prob.clamp(0.0, 1.0),
            barge_in,
            snr_db,
        }
    }

    /// Applies a smooth SNR-adaptive noise gate in-place using the current VAD state.
    /// Attenuates background pauses by up to `-24 dB` while passing active speech at unity gain.
    pub fn apply_spectral_noise_gate_in_place(&self, pcm_f32: &mut [f32]) {
        let gain = if self.is_speech {
            1.0f32
        } else {
            // Smooth Wiener-style attenuation floor (~0.06 = -24 dB)
            (0.06 + 0.94 * self.smooth_speech_prob * self.smooth_speech_prob).clamp(0.06, 1.0)
        };
        if (gain - 1.0).abs() < 1.0e-4 {
            return;
        }
        for s in pcm_f32.iter_mut() {
            *s = if s.is_finite() { *s * gain } else { 0.0 };
        }
    }
}

/// Thread-safe generational handle registry for [`SolRustVadState`] instances.
///
/// Mirrors [`crate::nerve_handles`] and [`crate::audio_dsp_handles`] so stale handles,
/// double-destroys, and concurrent audio/UI accesses can NEVER cause UAF or UB.
pub mod vad_handles {
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Mutex, OnceLock};

    use super::SolRustVadState;

    const MAX_LIVE_HANDLES: usize = 32;
    static TABLE: OnceLock<Mutex<HashMap<u64, SolRustVadState>>> = OnceLock::new();
    static NEXT_GEN_ID: AtomicU64 = AtomicU64::new(1);

    fn table() -> &'static Mutex<HashMap<u64, SolRustVadState>> {
        TABLE.get_or_init(|| Mutex::new(HashMap::new()))
    }

    /// Creates a new [`SolRustVadState`] at `sample_rate` Hz and returns a non-zero handle (`i64 > 0`).
    pub fn create(sample_rate: u32) -> i64 {
        let mut guard = match table().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if guard.len() >= MAX_LIVE_HANDLES
            && let Some(&oldest) = guard.keys().min()
        {
            guard.remove(&oldest);
        }
        let id = NEXT_GEN_ID.fetch_add(1, Ordering::Relaxed);
        if id == 0 || id > i64::MAX as u64 {
            return 0;
        }
        guard.insert(id, SolRustVadState::new(sample_rate));
        id as i64
    }

    /// Runs `f` with exclusive mutable access to the live VAD instance for `handle`.
    pub fn with_mut<R, F: FnOnce(&mut SolRustVadState) -> R>(handle: i64, f: F) -> Option<R> {
        if handle <= 0 {
            return None;
        }
        let key = handle as u64;
        let mut guard = match table().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        guard.get_mut(&key).map(f)
    }

    /// Removes and drops the VAD instance for `handle`. Idempotent on stale/zero/negative handles.
    pub fn destroy(handle: i64) -> bool {
        if handle <= 0 {
            return false;
        }
        let key = handle as u64;
        let mut guard = match table().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        guard.remove(&key).is_some()
    }
}

// ============================================================================
// Comprehensive Unit Tests & Performance Benchmarks
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn gen_sine_16k(freq_hz: f64, samples: usize, amp: f32) -> Vec<f32> {
        (0..samples)
            .map(|n| amp * ((2.0 * PI * freq_hz * (n as f64) / (SAMPLE_RATE as f64)).sin() as f32))
            .collect()
    }

    fn gen_speech_like_burst(samples: usize, amp: f32) -> Vec<f32> {
        // Rich harmonic voice formant burst (350 Hz + 700 Hz + 1050 Hz + 1750 Hz + 2450 Hz)
        let freqs = [350.0, 700.0, 1050.0, 1750.0, 2450.0];
        let amps = [0.40f64, 0.30, 0.16, 0.09, 0.05];
        (0..samples)
            .map(|n| {
                let t = (n as f64) / (SAMPLE_RATE as f64);
                let mut v = 0.0f64;
                for (&f, &a) in freqs.iter().zip(amps.iter()) {
                    v += a * (2.0 * PI * f * t).sin();
                }
                (v as f32) * amp
            })
            .collect()
    }

    fn gen_white_noise(samples: usize, amp: f32, seed: u64) -> Vec<f32> {
        let mut x = seed;
        let mut out = Vec::with_capacity(samples);
        for _ in 0..samples {
            x ^= x >> 12;
            x ^= x << 25;
            x ^= x >> 27;
            let u = ((x.wrapping_mul(0x2545_F491_4F6C_DD1D)) >> 40) as f32 / ((1u32 << 24) as f32);
            out.push((u * 2.0 - 1.0) * amp);
        }
        out
    }

    #[test]
    fn rfft_512_matches_exact_naive_dft() {
        let tables = fbank_tables();
        let mut frame = [0.0f32; FRAME_LENGTH];
        let noise = gen_white_noise(FRAME_LENGTH, 100.0, 0xCAFE_BABE_1234_5678);
        frame.copy_from_slice(&noise);

        let mut re = [0.0f32; 256];
        let mut im = [0.0f32; 256];
        let mut fast_power = [0.0f32; NUM_FFT_BINS];
        rfft_512_power_spectrum(&frame, tables, &mut re, &mut im, &mut fast_power);

        for k in 0..NUM_FFT_BINS {
            let mut sum_r = 0.0f64;
            let mut sum_i = 0.0f64;
            for (n, &x) in frame.iter().enumerate() {
                let ang = -2.0 * PI * (k as f64) * (n as f64) / (FFT_SIZE as f64);
                sum_r += (x as f64) * ang.cos();
                sum_i += (x as f64) * ang.sin();
            }
            let exact_p = (sum_r * sum_r + sum_i * sum_i) as f32;
            let denom = exact_p.abs().max(1.0);
            let rel_err = (fast_power[k] - exact_p).abs() / denom;
            assert!(
                rel_err < 1.0e-4,
                "FFT bin {k} mismatch: fast={} exact={} rel_err={}",
                fast_power[k],
                exact_p,
                rel_err
            );
        }
    }

    #[test]
    fn one_second_audio_yields_exact_fbank_98_and_lfr_17x560() {
        let pcm = gen_sine_16k(1000.0, SAMPLE_RATE, 0.25);
        assert_eq!(fbank_num_frames(pcm.len()), 98);
        assert_eq!(lfr_num_frames(98), 17);

        let fbank = compute_fbank_80(&pcm);
        assert_eq!(fbank.len(), 98 * 80);
        assert!(fbank.iter().all(|v| v.is_finite()));

        let lfr = extract_sensevoice_lfr_560(&pcm, None, None);
        assert_eq!(lfr.len(), 17 * 560);
        assert_eq!(lfr.len(), 9520);
        assert!(lfr.iter().all(|v| v.is_finite()));

        // Verify left-padding of 3 copies of frame 0 in LFR frame 0: slots 0, 1, 2, 3 == fbank[0]
        for slot in 0..4 {
            assert_eq!(
                &lfr[slot * 80..(slot + 1) * 80],
                &fbank[0..80],
                "LFR frame 0 slot {slot} should match fbank frame 0"
            );
        }
        assert_eq!(&lfr[4 * 80..5 * 80], &fbank[80..160]);
        assert_eq!(&lfr[5 * 80..6 * 80], &fbank[160..240]);
        assert_eq!(&lfr[6 * 80..7 * 80], &fbank[240..320]);

        // Verify right-edge clamping on last LFR frame (i = 16 -> base_pos = 96 -> slots 4,5,6 == frame 97)
        let last_lfr = &lfr[16 * 560..17 * 560];
        let last_fb = &fbank[97 * 80..98 * 80];
        assert_eq!(&last_lfr[4 * 80..5 * 80], last_fb);
        assert_eq!(&last_lfr[5 * 80..6 * 80], last_fb);
        assert_eq!(&last_lfr[6 * 80..7 * 80], last_fb);
    }

    #[test]
    fn mel_filterbank_tracks_1khz_and_4khz_sine_peaks_accurately() {
        let mel_low = hz_to_mel(LOW_FREQ_HZ);
        let mel_high = hz_to_mel(HIGH_FREQ_HZ);
        let mel_delta = (mel_high - mel_low) / ((NUM_MEL_BINS + 1) as f64);

        let expected_bin = |freq_hz: f64| -> usize {
            ((hz_to_mel(freq_hz) - mel_low) / mel_delta - 1.0).round() as usize
        };
        let exp_1k = expected_bin(1000.0); // exact bin 27 on 20..8000 Hz Kaldi Mel scale
        let exp_4k = expected_bin(4000.0); // exact bin 60 on 20..8000 Hz Kaldi Mel scale

        let pcm_1k = gen_sine_16k(1000.0, 4000, 0.4);
        let fb_1k = compute_fbank_80(&pcm_1k);
        let mid_frame_1k = &fb_1k[10 * 80..11 * 80];
        let peak_1k = mid_frame_1k
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(i, _)| i)
            .unwrap();

        let pcm_4k = gen_sine_16k(4000.0, 4000, 0.4);
        let fb_4k = compute_fbank_80(&pcm_4k);
        let mid_frame_4k = &fb_4k[10 * 80..11 * 80];
        let peak_4k = mid_frame_4k
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .map(|(i, _)| i)
            .unwrap();

        assert!(
            peak_1k.abs_diff(exp_1k) <= 1,
            "1 kHz peak Mel bin expected ~{exp_1k}, got {peak_1k}"
        );
        assert!(
            peak_4k.abs_diff(exp_4k) <= 1,
            "4 kHz peak Mel bin expected ~{exp_4k}, got {peak_4k}"
        );
        assert!(
            peak_4k > peak_1k + 25,
            "4 kHz peak ({peak_4k}) must sit far above 1 kHz peak ({peak_1k})"
        );
        // Peak energy should clearly dominate distant Mel bins (> 10 log-units above distant bins)
        assert!(mid_frame_1k[peak_1k] > mid_frame_1k[70] + 10.0);
        assert!(mid_frame_4k[peak_4k] > mid_frame_4k[10] + 10.0);
    }

    #[test]
    fn cmvn_transforms_lfr_features_within_1e_5() {
        let pcm = gen_speech_like_burst(SAMPLE_RATE, 0.2);
        let raw = extract_sensevoice_lfr_560(&pcm, None, None);

        let neg_mean: Vec<f32> = (0..LFR_DIM).map(|j| -8.0 + (j as f32) * 0.015).collect();
        let inv_std: Vec<f32> = (0..LFR_DIM).map(|j| 0.12 + ((j % 17) as f32) * 0.01).collect();

        let norm = extract_sensevoice_lfr_560(&pcm, Some(&neg_mean), Some(&inv_std));
        assert_eq!(raw.len(), norm.len());

        for (idx, (&r, &n)) in raw.iter().zip(norm.iter()).enumerate() {
            let j = idx % LFR_DIM;
            let expected = (r + neg_mean[j]) * inv_std[j];
            assert!(
                (n - expected).abs() < 1.0e-5,
                "CMVN mismatch at {idx}: got {n}, expected {expected}"
            );
        }
    }

    #[test]
    fn vad_rejects_white_noise_detects_speech_and_triggers_barge_in() {
        let mut vad = SolRustVadState::new(16_000);
        let frame_len = 320; // 20 ms @ 16 kHz

        // 1. Feed 25 frames (500 ms) of low-level white noise -> must stay is_speech = false
        let noise = gen_white_noise(frame_len * 25, 0.012, 0x1234_5678_9ABC_DEF0);
        for f in 0..25 {
            let res = vad.analyze_frame_f32(&noise[f * frame_len..(f + 1) * frame_len], false);
            assert!(
                !res.is_speech && !res.barge_in,
                "White noise frame {f} falsely triggered VAD: {res:?}"
            );
            assert!(res.speech_prob < 0.35, "White noise speech_prob too high: {res:?}");
        }

        // Also reject white noise while playback is active
        let res_noise_pb = vad.analyze_frame_f32(&noise[0..frame_len], true);
        assert!(!res_noise_pb.is_speech && !res_noise_pb.barge_in);

        // 2. Feed 300..2500 Hz harmonic speech burst with playback inactive -> is_speech = true, barge_in = false
        let speech = gen_speech_like_burst(frame_len * 10, 0.20);
        let mut last_speech = VadFrameResult {
            is_speech: false,
            rms_norm: 0.0,
            speech_prob: 0.0,
            barge_in: false,
            snr_db: 0.0,
        };
        for f in 0..5 {
            last_speech = vad.analyze_frame_f32(&speech[f * frame_len..(f + 1) * frame_len], false);
        }
        assert!(last_speech.is_speech, "Speech burst not detected: {last_speech:?}");
        assert!(
            last_speech.speech_prob > 0.75,
            "Expected high speechProb (>0.75), got {last_speech:?}"
        );
        assert!(
            !last_speech.barge_in,
            "bargeIn must stay false when playback is inactive: {last_speech:?}"
        );
        assert!(last_speech.snr_db > 10.0, "Expected SNR > 10 dB: {last_speech:?}");

        // 3. Continue speech burst while TTS playback is active -> triggers barge_in = true
        let mut barge_triggered = false;
        for f in 5..10 {
            let r = vad.analyze_frame_f32(&speech[f * frame_len..(f + 1) * frame_len], true);
            if r.barge_in {
                barge_triggered = true;
            }
        }
        assert!(barge_triggered, "Expected bargeIn = true during playback interruption");

        // 4. Verify PCM16 entry point & generational handles
        let h = vad_handles::create(16_000);
        assert!(h > 0);
        let speech_i16: Vec<i16> = speech[0..frame_len]
            .iter()
            .map(|&s| (s * 32767.0).clamp(-32768.0, 32767.0) as i16)
            .collect();
        let r_i16 = vad_handles::with_mut(h, |v| v.analyze_frame_i16(&speech_i16, false)).unwrap();
        assert!(r_i16.is_speech && r_i16.speech_prob > 0.65);
        assert!(vad_handles::destroy(h));
        assert!(!vad_handles::destroy(h));
        assert!(vad_handles::with_mut(h, |v| v.sample_rate()).is_none());
    }

    #[test]
    fn ctc_greedy_collapse_handles_blanks_and_repeated_tokens() {
        let ids = [0, 5, 5, 0, 5, 0, 0, 12, 12, 12, 7, 0, 7, 0];
        assert_eq!(ctc_greedy_collapse(&ids, 0), vec![5, 5, 12, 7, 7]);
        assert_eq!(ctc_greedy_collapse(&[0, 0, 0], 0), Vec::<i32>::new());

        // 4 frames, vocab 5 -> argmax sequence [2, 2, 0, 2] -> collapsed [2, 2]
        let logits = [
            0.1, 0.2, 9.0, 0.0, -1.0, // argmax 2
            0.0, 0.1, 8.5, 0.2, 0.0,  // argmax 2 (dup)
            5.0, 0.1, 0.2, 0.0, 0.0,  // argmax 0 (blank)
            0.1, 0.0, 7.2, 0.5, 0.1,  // argmax 2 (new after blank)
        ];
        assert_eq!(ctc_greedy_decode_logits(&logits, 4, 5, 0), vec![2, 2]);
    }

    #[test]
    fn benchmark_ten_seconds_sensevoice_lfr_under_10ms() {
        // Warm up OnceLock precomputed tables before timing
        let warmup = gen_sine_16k(1000.0, FRAME_LENGTH, 0.1);
        let _ = extract_sensevoice_lfr_560(&warmup, None, None);

        let pcm_10s = gen_speech_like_burst(SAMPLE_RATE * 10, 0.25);
        let neg_mean = vec![-10.0f32; LFR_DIM];
        let inv_std = vec![0.18f32; LFR_DIM];

        let t0 = Instant::now();
        let lfr = extract_sensevoice_lfr_560(&pcm_10s, Some(&neg_mean), Some(&inv_std));
        let elapsed_ms = t0.elapsed().as_secs_f64() * 1000.0;

        let expected_fbank = fbank_num_frames(pcm_10s.len()); // 998
        let expected_lfr = lfr_num_frames(expected_fbank); // 167
        assert_eq!(expected_fbank, 998);
        assert_eq!(expected_lfr, 167);
        assert_eq!(lfr.len(), expected_lfr * LFR_DIM);
        assert!(lfr.iter().all(|v| v.is_finite()));

        eprintln!(
            "[SenseVoice-Frontend Benchmark] 10.0s (160,000 samples -> {} fbank -> {}x560 LFR) = {:.3} ms",
            expected_fbank, expected_lfr, elapsed_ms
        );
        // Debug builds have opt-level=0 (~20x slower than release); enforce <10ms in release and <150ms in debug.
        #[cfg(not(debug_assertions))]
        assert!(
            elapsed_ms < 10.0,
            "10s SenseVoice LFR extraction took {elapsed_ms:.3} ms (budget < 10.0 ms)"
        );
        #[cfg(debug_assertions)]
        assert!(
            elapsed_ms < 150.0,
            "10s SenseVoice LFR debug extraction took {elapsed_ms:.3} ms"
        );
    }

    #[test]
    fn benchmark_vad_20ms_frame_latency() {
        let mut vad = SolRustVadState::new(16_000);
        let frame = gen_speech_like_burst(320, 0.18);
        let _ = vad.analyze_frame_f32(&frame, false);

        let iters = 1000;
        let t0 = Instant::now();
        for _ in 0..iters {
            let _ = vad.analyze_frame_f32(&frame, true);
        }
        let per_frame_ms = (t0.elapsed().as_secs_f64() * 1000.0) / (iters as f64);
        eprintln!(
            "[SenseVoice-VAD Benchmark] 20ms frame avg latency ({iters} iters) = {:.5} ms",
            per_frame_ms
        );
        #[cfg(not(debug_assertions))]
        assert!(
            per_frame_ms < 0.05,
            "VAD 20ms frame took {per_frame_ms:.5} ms (budget < 0.05 ms)"
        );
    }
}
