// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (Apache-2.0)

//! Sol-Next Zero-Dependency 64-bit (`f64`) Hi-Res Audio DSP Kernel (`hires_audio_dsp`).
//!
//! Pure Rust `std` implementation engineered for Android `AudioTrack(ENCODING_PCM_FLOAT)`
//! at 44.1 / 48 / 96 / 192 kHz (and up to 384 kHz):
//!  1. 10-Band 64-bit Parametric Equalizer (RBJ Audio EQ Cookbook Biquad IIR, Direct Form II Transposed)
//!     with Nyquist stability guard (`fc < 0.48 * fs`) and 6 audiophile presets
//!  2. BS2B / Bauer Stereophonic-to-Binaural Natural Headphone Crossfeed (`f64` 1st-order IIR, flat mono sum)
//!  3. Stereo Balance + Mid-Side (`M/S`) Stereo Width Matrix + Lossless Preamp Gain
//!  4. ITU-R BS.1770-4 K-Weighted 400ms Momentary LUFS Meter + Smooth Automatic Loudness Normalization
//!  5. 4x Oversampled Cubic Hermite True-Peak Soft-Knee Look-Ahead Brickwall Limiter (`-0.3 dBFS` ceiling)
//!     + `xorshift64*` TPDF Triangular Dither (`24-bit` `-144 dBFS` floor or `16-bit`)
//!  6. 1024-Point Hann-Windowed Radix-2 Cooley-Tukey FFT -> 32 Log-Spaced Spectrum Bins (`20 Hz..20 kHz`)
//!  7. WSOLA Pitch-Preserving Time-Stretch (`0.5x..2.5x`) with Cross-Correlation Overlap-Add

use std::f64::consts::{PI, SQRT_2};
use std::sync::OnceLock;

/// Standard 10-band audiophile ISO center frequencies (Hz).
pub const EQ_BAND_FREQS: [f64; 10] = [
    31.25, 62.5, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

/// Default Q factor (`sqrt(2) ≈ 1.414`) for octave-spaced parametric bands.
pub const DEFAULT_EQ_Q: f64 = SQRT_2;

/// Number of FFT samples for real-time spectrum analysis.
pub const FFT_SIZE: usize = 1024;

/// Number of logarithmically spaced spectrum bins (`20 Hz..20 kHz`).
pub const SPECTRUM_BINS: usize = 32;

/// Number of floats packed in [`AudioTelemetry::to_array37`].
pub const TELEMETRY_FLOATS: usize = 5 + SPECTRUM_BINS;

/// Brickwall true-peak limiter ceiling (`-0.3 dBFS`).
pub const LIMITER_CEILING_DB: f64 = -0.3;

/// Number of 10 ms sub-blocks forming the 400 ms ITU-R BS.1770-4 momentary loudness window.
const LUFS_SUBBLOCKS: usize = 40;

/// Built-in audiophile 10-band equalizer presets (gains in dB across [`EQ_BAND_FREQS`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EqPreset {
    Flat,
    HiResReference,
    VocalStudio,
    BassDeep,
    AcousticLive,
    NightLate,
}

impl EqPreset {
    /// Gain curve in dB (`[-12.0, +12.0]`) for the 10 ISO bands.
    pub const fn gains_db(self) -> [f32; 10] {
        match self {
            Self::Flat => [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            // Harman-inspired audiophile reference curve: subtle sub-bass authority + transparent air
            Self::HiResReference => [2.5, 2.0, 0.8, 0.0, -0.3, 0.0, 1.2, 2.0, 1.0, 0.5],
            Self::VocalStudio => [-1.5, -1.0, -0.5, 0.5, 1.5, 2.8, 3.2, 2.0, 0.8, 0.2],
            Self::BassDeep => [5.5, 4.5, 3.0, 1.0, -0.5, -0.5, 0.0, 0.8, 1.2, 1.0],
            Self::AcousticLive => [1.0, 1.5, 1.2, 0.5, 0.0, 0.8, 1.8, 2.5, 2.2, 1.5],
            // Fletcher-Munson equal-loudness contour compensation for quiet night listening
            Self::NightLate => [4.0, 3.2, 1.5, 0.0, -1.0, -0.8, 0.5, 1.5, 2.5, 3.0],
        }
    }

    pub const fn from_index(idx: i32) -> Self {
        match idx {
            1 => Self::HiResReference,
            2 => Self::VocalStudio,
            3 => Self::BassDeep,
            4 => Self::AcousticLive,
            5 => Self::NightLate,
            _ => Self::Flat,
        }
    }
}

/// Complete configuration for [`HiResDspPipeline`].
#[derive(Debug, Clone)]
pub struct AudioDspConfig {
    pub eq_gains_db: [f32; 10],
    pub eq_q: f32,
    pub preamp_db: f32,
    /// BS2B headphone crossfeed strength (`0.0..=1.0`, `0.0` = bypass).
    pub crossfeed: f32,
    /// Mid-Side stereo width (`0.5..=1.5` typical, clamped `0.0..=2.0`, `1.0` = neutral).
    pub stereo_width: f32,
    /// Stereo balance (`-1.0` = full Left, `0.0` = center, `+1.0` = full Right).
    pub balance: f32,
    /// Enable ITU-R BS.1770-4 smooth loudness normalization.
    pub lufs_norm_enabled: bool,
    /// Target loudness in LUFS (streaming/audiophile reference `-14.0`).
    pub target_lufs: f32,
    /// Enable 4x oversampled cubic Hermite true-peak brickwall limiter (`-0.3 dBFS`).
    pub limiter_enabled: bool,
    /// TPDF triangular dither bit depth (`0` = off, `16` = 16-bit, `24` = 24-bit `-144 dBFS` floor).
    pub dither_bits: u8,
}

impl Default for AudioDspConfig {
    fn default() -> Self {
        Self {
            eq_gains_db: [0.0; 10],
            eq_q: DEFAULT_EQ_Q as f32,
            preamp_db: 0.0,
            crossfeed: 0.0,
            stereo_width: 1.0,
            balance: 0.0,
            lufs_norm_enabled: false,
            target_lufs: -14.0,
            limiter_enabled: true,
            dither_bits: 24,
        }
    }
}

/// Real-time audio metering and 32-band spectrum telemetry returned per processed block.
#[derive(Debug, Clone)]
pub struct AudioTelemetry {
    /// Linear peak amplitude on Left channel (`>= 0.0`).
    pub peak_l: f32,
    /// Linear peak amplitude on Right channel (`>= 0.0`).
    pub peak_r: f32,
    /// ITU-R BS.1770-4 K-weighted momentary loudness in LUFS (`-70.0..=+6.0`).
    pub lufs_momentary: f32,
    /// Peak limiter gain reduction in dB (`<= 0.0`, `0.0` when idle).
    pub limiter_gr_db: f32,
    /// Crest factor / short-term dynamic range in dB (`0.0..=48.0`).
    pub dynamic_range_db: f32,
    /// 32 logarithmically spaced spectrum bins (`20 Hz..20 kHz`), dB-normalized to `0.0..=1.0`.
    pub spectrum_bins: [f32; SPECTRUM_BINS],
}

impl AudioTelemetry {
    /// Packs into the exact 37-float JNI wire format:
    /// `[peakL, peakR, lufsMomentary, limiterGrDb, dynamicRangeDb, ...32 spectrum bins]`.
    pub fn to_array37(&self) -> [f32; TELEMETRY_FLOATS] {
        let mut out = [0.0f32; TELEMETRY_FLOATS];
        out[0] = self.peak_l;
        out[1] = self.peak_r;
        out[2] = self.lufs_momentary;
        out[3] = self.limiter_gr_db;
        out[4] = self.dynamic_range_db;
        out[5..TELEMETRY_FLOATS].copy_from_slice(&self.spectrum_bins);
        out
    }
}

// ============================================================================
// 1. 64-bit Double Biquad IIR (Direct Form II Transposed — RBJ EQ Cookbook)
// ============================================================================

#[derive(Debug, Clone, Copy)]
struct Biquad64 {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    z1: f64,
    z2: f64,
    bypass: bool,
}

impl Biquad64 {
    const fn identity() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1: 0.0,
            z2: 0.0,
            bypass: true,
        }
    }

    fn set_raw(&mut self, b0: f64, b1: f64, b2: f64, a0: f64, a1: f64, a2: f64) {
        if !a0.is_finite() || a0.abs() < 1e-12 {
            self.set_identity_keep_state();
            return;
        }
        let inv = 1.0 / a0;
        let nb0 = b0 * inv;
        let nb1 = b1 * inv;
        let nb2 = b2 * inv;
        let na1 = a1 * inv;
        let na2 = a2 * inv;
        if !(nb0.is_finite() && nb1.is_finite() && nb2.is_finite() && na1.is_finite() && na2.is_finite()) {
            self.set_identity_keep_state();
            return;
        }
        self.b0 = nb0;
        self.b1 = nb1;
        self.b2 = nb2;
        self.a1 = na1;
        self.a2 = na2;
        self.bypass = false;
    }

    fn set_identity_keep_state(&mut self) {
        self.b0 = 1.0;
        self.b1 = 0.0;
        self.b2 = 0.0;
        self.a1 = 0.0;
        self.a2 = 0.0;
        self.z1 = 0.0;
        self.z2 = 0.0;
        self.bypass = true;
    }

    fn reset_state(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    /// Automatic Nyquist guard (`fc < 0.48 * sample_rate`) for unconditional stability at 44.1..384 kHz.
    #[inline]
    fn guard_freq(fc: f64, sample_rate: f64) -> Option<f64> {
        if !fc.is_finite() || !sample_rate.is_finite() || sample_rate < 4000.0 {
            return None;
        }
        let max_fc = 0.48 * sample_rate;
        if max_fc <= 20.0 {
            return None;
        }
        Some(fc.clamp(10.0, max_fc))
    }

    /// RBJ Peaking EQ biquad (`bands 1..=8`).
    fn set_peaking(&mut self, sample_rate: f64, fc: f64, q: f64, gain_db: f64) {
        if !gain_db.is_finite() || gain_db.abs() < 1e-6 {
            self.set_identity_keep_state();
            return;
        }
        let Some(fc) = Self::guard_freq(fc, sample_rate) else {
            self.set_identity_keep_state();
            return;
        };
        let q = q.clamp(0.25, 16.0);
        let a = 10.0_f64.powf(gain_db.clamp(-12.0, 12.0) / 40.0);
        let w0 = 2.0 * PI * fc / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q);

        let b0 = 1.0 + alpha * a;
        let b1 = -2.0 * cos_w0;
        let b2 = 1.0 - alpha * a;
        let a0 = 1.0 + alpha / a;
        let a1 = -2.0 * cos_w0;
        let a2 = 1.0 - alpha / a;
        self.set_raw(b0, b1, b2, a0, a1, a2);
    }

    /// RBJ Low-Shelf biquad (`band 0`, 31.25 Hz).
    fn set_low_shelf(&mut self, sample_rate: f64, fc: f64, q: f64, gain_db: f64) {
        if !gain_db.is_finite() || gain_db.abs() < 1e-6 {
            self.set_identity_keep_state();
            return;
        }
        let Some(fc) = Self::guard_freq(fc, sample_rate) else {
            self.set_identity_keep_state();
            return;
        };
        // Map default peaking Q=1.414 -> Butterworth shelf Q=0.7071
        let q_shelf = (q * 0.5).clamp(0.35, 4.0);
        let a = 10.0_f64.powf(gain_db.clamp(-12.0, 12.0) / 40.0);
        let w0 = 2.0 * PI * fc / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q_shelf);
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;

        let b0 = a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha);
        let b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha);
        let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        let a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha;
        self.set_raw(b0, b1, b2, a0, a1, a2);
    }

    /// RBJ High-Shelf biquad (`band 9`, 16000 Hz).
    fn set_high_shelf(&mut self, sample_rate: f64, fc: f64, q: f64, gain_db: f64) {
        if !gain_db.is_finite() || gain_db.abs() < 1e-6 {
            self.set_identity_keep_state();
            return;
        }
        let Some(fc) = Self::guard_freq(fc, sample_rate) else {
            self.set_identity_keep_state();
            return;
        };
        let q_shelf = (q * 0.5).clamp(0.35, 4.0);
        let a = 10.0_f64.powf(gain_db.clamp(-12.0, 12.0) / 40.0);
        let w0 = 2.0 * PI * fc / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q_shelf);
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;

        let b0 = a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha);
        let b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha);
        let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        let a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha;
        self.set_raw(b0, b1, b2, a0, a1, a2);
    }

    #[inline(always)]
    fn process(&mut self, x: f64) -> f64 {
        if self.bypass {
            return x;
        }
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }

    #[inline]
    fn flush_denormals(&mut self) {
        if self.z1.abs() < 1e-30 {
            self.z1 = 0.0;
        }
        if self.z2.abs() < 1e-30 {
            self.z2 = 0.0;
        }
    }
}

// ============================================================================
// 2. BS2B / Bauer Stereophonic-to-Binaural Headphone Crossfeed (f64 IIR)
// ============================================================================

/// Bauer/BS2B 1st-order IIR headphone crossfeed (`fc = 700 Hz`, `-4.5 dB` crossfeed ratio).
///
/// Uses the complementary high-shelf + low-pass identity:
///   `L_out = L - g * LP(L) + g * LP(R)`
///   `R_out = R - g * LP(R) + g * LP(L)`
/// which preserves an exact 0 dB flat frequency/phase sum on mono content while
/// bleeding controlled `-4.5 dB` low-frequency energy into the contralateral ear.
#[derive(Debug, Clone, Copy)]
struct Bs2bCrossfeed64 {
    pole: f64,
    one_minus_pole: f64,
    cross_gain: f64,
    lp_l: f64,
    lp_r: f64,
}

impl Bs2bCrossfeed64 {
    fn new(sample_rate: f64) -> Self {
        let fc = 700.0_f64.min(0.42 * sample_rate);
        let pole = (-2.0 * PI * fc / sample_rate).exp();
        Self {
            pole,
            one_minus_pole: 1.0 - pole,
            cross_gain: 0.0,
            lp_l: 0.0,
            lp_r: 0.0,
        }
    }

    fn set_strength(&mut self, strength: f64) {
        let s = if strength.is_finite() {
            strength.clamp(0.0, 1.0)
        } else {
            0.0
        };
        if s <= 1e-6 {
            self.cross_gain = 0.0;
            return;
        }
        // Classic BS2B -4.5 dB crossfeed-to-direct ratio at DC: ratio = 10^(-4.5 / 20) ≈ 0.59566
        let ratio = s * 10.0_f64.powf(-4.5 / 20.0);
        // Normalize so direct + cross == 1.0 at DC: cross_gain = ratio / (1 + ratio)
        self.cross_gain = ratio / (1.0 + ratio);
    }

    #[inline(always)]
    fn process(&mut self, l: f64, r: f64) -> (f64, f64) {
        if self.cross_gain <= 0.0 {
            return (l, r);
        }
        self.lp_l = self.one_minus_pole * l + self.pole * self.lp_l;
        self.lp_r = self.one_minus_pole * r + self.pole * self.lp_r;
        let g = self.cross_gain;
        let out_l = l - g * self.lp_l + g * self.lp_r;
        let out_r = r - g * self.lp_r + g * self.lp_l;
        (out_l, out_r)
    }

    fn flush_denormals(&mut self) {
        if self.lp_l.abs() < 1e-30 {
            self.lp_l = 0.0;
        }
        if self.lp_r.abs() < 1e-30 {
            self.lp_r = 0.0;
        }
    }
}

// ============================================================================
// 3. ITU-R BS.1770-4 K-Weighted Momentary LUFS Meter + Smooth Normalizer
// ============================================================================

/// 2-stage K-weighted ITU-R BS.1770-4 momentary loudness meter (400 ms sliding window)
/// with smooth attack/release target-LUFS normalizer.
struct KWeightedLufsMeter64 {
    pre_l: Biquad64,
    pre_r: Biquad64,
    rlb_l: Biquad64,
    rlb_r: Biquad64,
    subblock_frames: usize,
    ring_energy: [f64; LUFS_SUBBLOCKS],
    ring_count: [usize; LUFS_SUBBLOCKS],
    ring_idx: usize,
    cur_energy: f64,
    cur_count: usize,
    momentary_in_lufs: f64,
    norm_gain_linear: f64,
    attack_coeff: f64,
    release_coeff: f64,
}

impl KWeightedLufsMeter64 {
    fn new(sample_rate: f64) -> Self {
        let pre = Self::design_pre_filter(sample_rate);
        let rlb = Self::design_rlb_filter(sample_rate);
        // 10 ms sub-blocks * 40 = exact 400 ms BS.1770-4 momentary loudness window
        let subblock_frames = ((sample_rate * 0.010).round() as usize).max(32);
        // Smooth AGC attack (~250 ms) & release (~800 ms) per sample
        let attack_coeff = (-1.0 / (sample_rate * 0.25)).exp();
        let release_coeff = (-1.0 / (sample_rate * 0.80)).exp();
        Self {
            pre_l: pre,
            pre_r: pre,
            rlb_l: rlb,
            rlb_r: rlb,
            subblock_frames,
            ring_energy: [0.0; LUFS_SUBBLOCKS],
            ring_count: [0; LUFS_SUBBLOCKS],
            ring_idx: 0,
            cur_energy: 0.0,
            cur_count: 0,
            momentary_in_lufs: -70.0,
            norm_gain_linear: 1.0,
            attack_coeff,
            release_coeff,
        }
    }

    /// Stage 1: ITU-R BS.1770-4 pre-filter high shelf (exact bilinear formula matching Table 1 at 48 kHz
    /// and generalized accurately to 44.1 / 96 / 192 kHz).
    fn design_pre_filter(fs: f64) -> Biquad64 {
        let mut bq = Biquad64::identity();
        let db = 3.999843853973347_f64;
        let f0 = 1681.974450955533_f64.min(0.45 * fs);
        let q = 0.7071752369554196_f64;
        let k = (PI * f0 / fs).tan();
        let vh = 10.0_f64.powf(db / 20.0);
        let vb = vh.powf(0.4996667741545416);
        let a0 = 1.0 + k / q + k * k;
        let b0 = vh + vb * k / q + k * k;
        let b1 = 2.0 * (k * k - vh);
        let b2 = vh - vb * k / q + k * k;
        let a1 = 2.0 * (k * k - 1.0);
        let a2 = 1.0 - k / q + k * k;
        bq.set_raw(b0, b1, b2, a0, a1, a2);
        bq
    }

    /// Stage 2: ITU-R BS.1770-4 RLB (Revised Low-frequency B-weighting) 2nd-order high-pass filter.
    fn design_rlb_filter(fs: f64) -> Biquad64 {
        let mut bq = Biquad64::identity();
        let f0 = 38.13547087602444_f64.min(0.45 * fs);
        let q = 0.5003270373238773_f64;
        let k = (PI * f0 / fs).tan();
        let a0 = 1.0 + k / q + k * k;
        let a1 = 2.0 * (k * k - 1.0);
        let a2 = 1.0 - k / q + k * k;
        // Exact BS.1770-4 Table 2 numerator scaling (unit passband gain)
        bq.set_raw(1.0, -2.0, 1.0, a0, a1, a2);
        bq
    }

    #[inline(always)]
    fn push_sample(&mut self, l: f64, r: f64) {
        let kl = self.rlb_l.process(self.pre_l.process(l));
        let kr = self.rlb_r.process(self.pre_r.process(r));
        // ITU-R BS.1770-5 stereo loudness: sum K-weighted channel energies with unit weights
        // (g_L = g_R = 1.0, NO 0.5 halving: 0 dBFS 1 kHz stereo sine -> ~0.0 LUFS;
        // -14 dBFS stereo -> -14.0 LUFS; -23 dBFS stereo -> -23.0 LUFS; single-channel 0 dBFS -> -3.01 LUFS).
        self.cur_energy += kl * kl + kr * kr;
        self.cur_count += 1;
        if self.cur_count >= self.subblock_frames {
            self.ring_energy[self.ring_idx] = self.cur_energy;
            self.ring_count[self.ring_idx] = self.cur_count;
            self.ring_idx = (self.ring_idx + 1) % LUFS_SUBBLOCKS;
            self.cur_energy = 0.0;
            self.cur_count = 0;
            self.recompute_lufs();
        }
    }

    fn recompute_lufs(&mut self) {
        let mut total_e = self.cur_energy;
        let mut total_n = self.cur_count;
        for i in 0..LUFS_SUBBLOCKS {
            total_e += self.ring_energy[i];
            total_n += self.ring_count[i];
        }
        if total_n == 0 {
            self.momentary_in_lufs = -70.0;
            return;
        }
        let mean_sq = total_e / (total_n as f64);
        if mean_sq <= 1e-12 || !mean_sq.is_finite() {
            self.momentary_in_lufs = -70.0;
        } else {
            self.momentary_in_lufs = (-0.691 + 10.0 * mean_sq.log10()).clamp(-70.0, 6.0);
        }
    }

    #[inline(always)]
    fn step_gain(&mut self, enabled: bool, target_lufs: f64) -> f64 {
        let target_gain = if !enabled {
            1.0
        } else if self.momentary_in_lufs <= -55.0 {
            // Gate near-silence so background noise isn't pumped
            self.norm_gain_linear
        } else {
            let delta_db = (target_lufs - self.momentary_in_lufs).clamp(-30.0, 12.0);
            10.0_f64.powf(delta_db / 20.0)
        };
        let coeff = if target_gain < self.norm_gain_linear {
            self.attack_coeff
        } else {
            self.release_coeff
        };
        self.norm_gain_linear = coeff * self.norm_gain_linear + (1.0 - coeff) * target_gain;
        self.norm_gain_linear
    }

    fn output_lufs(&mut self, norm_enabled: bool) -> f64 {
        self.recompute_lufs();
        if !norm_enabled || self.momentary_in_lufs <= -69.5 {
            self.momentary_in_lufs
        } else {
            let g_db = 20.0 * self.norm_gain_linear.max(1e-6).log10();
            (self.momentary_in_lufs + g_db).clamp(-70.0, 6.0)
        }
    }

    fn flush_denormals(&mut self) {
        self.pre_l.flush_denormals();
        self.pre_r.flush_denormals();
        self.rlb_l.flush_denormals();
        self.rlb_r.flush_denormals();
    }
}

// ============================================================================
// 4. 4x Oversampled Cubic Hermite True-Peak Look-Ahead Brickwall Limiter
// ============================================================================

/// 4-tap Catmull-Rom cubic Hermite interpolation at `t in [0, 1]` between `y1` and `y2`.
#[inline(always)]
fn cubic_hermite(y0: f64, y1: f64, y2: f64, y3: f64, t: f64) -> f64 {
    let c0 = y1;
    let c1 = 0.5 * (y2 - y0);
    let c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
    let c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
    ((c3 * t + c2) * t + c1) * t + c0
}

/// 4x oversampled true-peak detector + look-ahead soft-knee brickwall limiter (`-0.3 dBFS`).
struct TruePeakLimiter64 {
    ceiling_lin: f64,
    ceiling_db: f64,
    knee_width_db: f64,
    attack_coeff: f64,
    release_coeff: f64,
    // 4-tap history per channel for cubic Hermite inter-sample peak estimation
    hist_l: [f64; 4],
    hist_r: [f64; 4],
    // Look-ahead delay ring buffer (~1.0 ms)
    delay_l: Vec<f64>,
    delay_r: Vec<f64>,
    delay_tp: Vec<f64>,
    write_idx: usize,
    // Monotonic decreasing deque storing (sample_seq, true_peak) for O(1) sliding window max
    deque_seq: Vec<u64>,
    deque_val: Vec<f64>,
    deque_head: usize,
    deque_len: usize,
    seq: u64,
    env_gain: f64,
}

impl TruePeakLimiter64 {
    fn new(sample_rate: f64) -> Self {
        let ceiling_db = LIMITER_CEILING_DB;
        let ceiling_lin = 10.0_f64.powf(ceiling_db / 20.0);
        // ~1.0 ms look-ahead: 48 samples @ 48 kHz, 192 samples @ 192 kHz
        let lookahead = ((sample_rate * 0.001).round() as usize).clamp(16, 256);
        let deque_cap = (lookahead + 4).next_power_of_two();
        // Fast attack (~0.2 ms) converges cleanly within 1.0 ms look-ahead; musical 60 ms release
        let attack_coeff = (-1.0 / (sample_rate * 0.0002)).exp();
        let release_coeff = (-1.0 / (sample_rate * 0.060)).exp();
        Self {
            ceiling_lin,
            ceiling_db,
            knee_width_db: 3.0,
            attack_coeff,
            release_coeff,
            hist_l: [0.0; 4],
            hist_r: [0.0; 4],
            delay_l: vec![0.0; lookahead],
            delay_r: vec![0.0; lookahead],
            delay_tp: vec![0.0; lookahead],
            write_idx: 0,
            deque_seq: vec![0; deque_cap],
            deque_val: vec![0.0; deque_cap],
            deque_head: 0,
            deque_len: 0,
            seq: 0,
            env_gain: 1.0,
        }
    }

    #[inline(always)]
    fn soft_knee_gain(&self, peak: f64) -> f64 {
        if peak <= 1e-12 || !peak.is_finite() {
            return 1.0;
        }
        let peak_db = 20.0 * peak.log10();
        let half_knee = 0.5 * self.knee_width_db;
        let knee_start = self.ceiling_db - half_knee;
        let knee_end = self.ceiling_db + half_knee;
        if peak_db <= knee_start {
            1.0
        } else if peak_db < knee_end {
            let over = peak_db - knee_start;
            let gr_db = -(over * over) / (2.0 * self.knee_width_db);
            10.0_f64.powf(gr_db / 20.0)
        } else {
            self.ceiling_lin / peak
        }
    }

    #[inline(always)]
    fn push_deque_max(&mut self, seq: u64, val: f64, window: u64) -> f64 {
        let cap = self.deque_seq.len();
        let mask = cap - 1;
        // Evict entries older than `window`
        while self.deque_len > 0 && seq.saturating_sub(self.deque_seq[self.deque_head]) >= window {
            self.deque_head = (self.deque_head + 1) & mask;
            self.deque_len -= 1;
        }
        // Maintain monotonically non-increasing values
        while self.deque_len > 0 {
            let tail = (self.deque_head + self.deque_len - 1) & mask;
            if self.deque_val[tail] <= val {
                self.deque_len -= 1;
            } else {
                break;
            }
        }
        let insert_at = (self.deque_head + self.deque_len) & mask;
        self.deque_seq[insert_at] = seq;
        self.deque_val[insert_at] = val;
        self.deque_len += 1;
        self.deque_val[self.deque_head]
    }

    /// Processes one stereo frame through 4x Hermite true-peak detection and look-ahead limiting.
    /// Returns `(out_l, out_r, applied_gain_linear)`.
    #[inline(always)]
    fn process(&mut self, in_l: f64, in_r: f64) -> (f64, f64, f64) {
        let l = if in_l.is_finite() { in_l } else { 0.0 };
        let r = if in_r.is_finite() { in_r } else { 0.0 };

        // Shift 4-tap Hermite history; center sample is hist[1]
        self.hist_l[0] = self.hist_l[1];
        self.hist_l[1] = self.hist_l[2];
        self.hist_l[2] = self.hist_l[3];
        self.hist_l[3] = l;

        self.hist_r[0] = self.hist_r[1];
        self.hist_r[1] = self.hist_r[2];
        self.hist_r[2] = self.hist_r[3];
        self.hist_r[3] = r;

        // 4x oversampled cubic Hermite inter-sample peak over [hist[1], hist[2]]
        let [l0, l1, l2, l3] = self.hist_l;
        let [r0, r1, r2, r3] = self.hist_r;

        let tp_l = l1
            .abs()
            .max(l2.abs())
            .max(cubic_hermite(l0, l1, l2, l3, 0.25).abs())
            .max(cubic_hermite(l0, l1, l2, l3, 0.50).abs())
            .max(cubic_hermite(l0, l1, l2, l3, 0.75).abs());
        let tp_r = r1
            .abs()
            .max(r2.abs())
            .max(cubic_hermite(r0, r1, r2, r3, 0.25).abs())
            .max(cubic_hermite(r0, r1, r2, r3, 0.50).abs())
            .max(cubic_hermite(r0, r1, r2, r3, 0.75).abs());
        let tp = tp_l.max(tp_r);

        // Read oldest delayed sample and write current center sample (l1, r1) + true peak
        let idx = self.write_idx;
        let delayed_l = self.delay_l[idx];
        let delayed_r = self.delay_r[idx];
        let delayed_tp = self.delay_tp[idx];

        self.delay_l[idx] = l1;
        self.delay_r[idx] = r1;
        self.delay_tp[idx] = tp;

        let lookahead = self.delay_l.len();
        self.write_idx = if idx + 1 >= lookahead { 0 } else { idx + 1 };

        self.seq = self.seq.wrapping_add(1);
        let win_max_tp = self.push_deque_max(self.seq, tp, lookahead as u64);

        let desired_gain = self.soft_knee_gain(win_max_tp);
        let coeff = if desired_gain < self.env_gain {
            self.attack_coeff
        } else {
            self.release_coeff
        };
        self.env_gain = coeff * self.env_gain + (1.0 - coeff) * desired_gain;

        // Instantaneous brickwall safeguard on the exiting sample's true-peak & raw magnitude
        let exit_peak = delayed_tp.max(delayed_l.abs()).max(delayed_r.abs());
        if exit_peak * self.env_gain > self.ceiling_lin && exit_peak > 1e-12 {
            self.env_gain = self.ceiling_lin / exit_peak;
        }

        let g = self.env_gain.clamp(0.0, 1.0);
        let out_l = (delayed_l * g).clamp(-self.ceiling_lin, self.ceiling_lin);
        let out_r = (delayed_r * g).clamp(-self.ceiling_lin, self.ceiling_lin);
        (out_l, out_r, g)
    }
}

// ============================================================================
// 5. xorshift64* TPDF Triangular Dither Generator
// ============================================================================

#[derive(Debug, Clone, Copy)]
struct TpdfDither {
    state: u64,
    lsb: f64,
}

impl TpdfDither {
    fn new(seed: u64, bits: u8) -> Self {
        let mut d = Self {
            state: if seed == 0 {
                0x9E37_79B9_7F4A_7C15
            } else {
                seed
            },
            lsb: 0.0,
        };
        d.set_bits(bits);
        d
    }

    fn set_bits(&mut self, bits: u8) {
        if bits == 0 {
            self.lsb = 0.0;
        } else {
            let b = bits.clamp(8, 24) as i32;
            // Signed PCM 1 LSB = 2^-(bits - 1): 24-bit => 2^-23 (-144 dBFS noise floor)
            self.lsb = 2.0_f64.powi(-(b - 1));
        }
    }

    #[inline(always)]
    fn next_u64(&mut self) -> u64 {
        let mut x = self.state;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.state = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    #[inline(always)]
    fn next_uniform_centered(&mut self) -> f64 {
        const SCALE: f64 = 1.0 / ((1u64 << 53) as f64);
        ((self.next_u64() >> 11) as f64) * SCALE - 0.5
    }

    #[inline(always)]
    fn apply(&mut self, sample: f64) -> f64 {
        if self.lsb <= 0.0 {
            return sample;
        }
        let tri = self.next_uniform_centered() + self.next_uniform_centered();
        sample + tri * self.lsb
    }
}

// ============================================================================
// 6. 1024-Point Hann-Windowed Radix-2 Cooley-Tukey FFT -> 32 Log Spectrum Bins
// ============================================================================

struct FftTables1024 {
    hann: [f64; FFT_SIZE],
    bit_rev: [u16; FFT_SIZE],
    twiddle_cos: [f64; FFT_SIZE / 2],
    twiddle_sin: [f64; FFT_SIZE / 2],
}

fn fft_tables() -> &'static FftTables1024 {
    static TABLES: OnceLock<FftTables1024> = OnceLock::new();
    TABLES.get_or_init(|| {
        let mut hann = [0.0f64; FFT_SIZE];
        let denom = (FFT_SIZE - 1) as f64;
        for (n, w) in hann.iter_mut().enumerate() {
            *w = 0.5 * (1.0 - (2.0 * PI * (n as f64) / denom).cos());
        }

        let mut bit_rev = [0u16; FFT_SIZE];
        let bits = FFT_SIZE.trailing_zeros();
        for (i, dst) in bit_rev.iter_mut().enumerate() {
            *dst = ((i as u32).reverse_bits() >> (32 - bits)) as u16;
        }

        let mut twiddle_cos = [0.0f64; FFT_SIZE / 2];
        let mut twiddle_sin = [0.0f64; FFT_SIZE / 2];
        for k in 0..(FFT_SIZE / 2) {
            let angle = -2.0 * PI * (k as f64) / (FFT_SIZE as f64);
            twiddle_cos[k] = angle.cos();
            twiddle_sin[k] = angle.sin();
        }

        FftTables1024 {
            hann,
            bit_rev,
            twiddle_cos,
            twiddle_sin,
        }
    })
}

/// Computes 32 logarithmically spaced spectrum bins (`20 Hz..20 kHz`, normalized `0.0..=1.0`)
/// from a 1024-sample Hann-windowed Radix-2 Cooley-Tukey FFT using caller-supplied scratch arrays.
fn compute_spectrum_32_from_ring(
    ring: &[f64; FFT_SIZE],
    ring_head: usize,
    sample_rate: f64,
    re: &mut [f64; FFT_SIZE],
    im: &mut [f64; FFT_SIZE],
) -> [f32; SPECTRUM_BINS] {
    let tbl = fft_tables();

    // Copy ring chronologically into bit-reversed positions with Hann windowing
    for n in 0..FFT_SIZE {
        let src_idx = (ring_head + n) & (FFT_SIZE - 1);
        let dst = tbl.bit_rev[n] as usize;
        let x = ring[src_idx];
        re[dst] = if x.is_finite() { x * tbl.hann[n] } else { 0.0 };
        im[dst] = 0.0;
    }

    // Iterative Radix-2 Cooley-Tukey decimation-in-time FFT
    let mut len = 2usize;
    while len <= FFT_SIZE {
        let half = len >> 1;
        let step = FFT_SIZE / len;
        let mut base = 0usize;
        while base < FFT_SIZE {
            for j in 0..half {
                let tw = j * step;
                let wr = tbl.twiddle_cos[tw];
                let wi = tbl.twiddle_sin[tw];
                let u_idx = base + j;
                let v_idx = u_idx + half;
                let tr = wr * re[v_idx] - wi * im[v_idx];
                let ti = wr * im[v_idx] + wi * re[v_idx];
                let ur = re[u_idx];
                let ui = im[u_idx];
                re[u_idx] = ur + tr;
                im[u_idx] = ui + ti;
                re[v_idx] = ur - tr;
                im[v_idx] = ui - ti;
            }
            base += len;
        }
        len <<= 1;
    }

    // Magnitude spectrum normalized for Hann window coherent gain (N / 4 => 0 dBFS sine == 1.0)
    let norm = 4.0 / (FFT_SIZE as f64);
    let nyquist_bin = FFT_SIZE / 2;
    let mut mags = [0.0f64; FFT_SIZE / 2 + 1];
    for k in 0..=nyquist_bin {
        mags[k] = (re[k] * re[k] + im[k] * im[k]).sqrt() * norm;
    }

    let sr = sample_rate.max(8_000.0);
    let df = sr / (FFT_SIZE as f64);
    let f_min = 20.0_f64;
    let f_max = 20_000.0_f64.min(0.5 * sr);
    let ratio = (f_max / f_min).max(1.01);

    let mut bins = [0.0f32; SPECTRUM_BINS];
    for (b, out_bin) in bins.iter_mut().enumerate() {
        let f_lo = f_min * ratio.powf((b as f64) / (SPECTRUM_BINS as f64));
        let f_hi = f_min * ratio.powf(((b + 1) as f64) / (SPECTRUM_BINS as f64));
        let k_start = (f_lo / df).ceil().max(1.0) as usize;
        let k_end_excl = (f_hi / df).ceil().min((nyquist_bin + 1) as f64) as usize;

        let mag = if k_start < k_end_excl && k_start <= nyquist_bin {
            let mut peak = 0.0_f64;
            let hi = k_end_excl.min(nyquist_bin + 1);
            for &m in &mags[k_start..hi] {
                if m > peak {
                    peak = m;
                }
            }
            peak
        } else {
            // Sub-bin interpolation for ultra-low frequency bands narrower than df
            let f_center = (f_lo * f_hi).sqrt();
            let kf = (f_center / df).clamp(1.0, (nyquist_bin - 1) as f64);
            let k0 = kf.floor() as usize;
            let frac = kf - (k0 as f64);
            mags[k0] * (1.0 - frac) + mags[k0 + 1] * frac
        };

        // Map [-72 dBFS, 0 dBFS] linearly to [0.0, 1.0]
        let db = 20.0 * mag.max(1e-9).log10();
        *out_bin = ((db + 72.0) / 72.0).clamp(0.0, 1.0) as f32;
    }
    bins
}

/// Standalone 1024-point Hann-windowed Radix-2 FFT computing 32 log-spaced spectrum bins (`0.0..=1.0`).
pub fn compute_spectrum_32(pcm_mono: &[f32], sample_rate: u32) -> [f32; SPECTRUM_BINS] {
    let mut ring = [0.0f64; FFT_SIZE];
    if !pcm_mono.is_empty() {
        let take = pcm_mono.len().min(FFT_SIZE);
        let src_start = pcm_mono.len() - take;
        let dst_start = FFT_SIZE - take;
        for i in 0..take {
            let s = pcm_mono[src_start + i] as f64;
            ring[dst_start + i] = if s.is_finite() { s } else { 0.0 };
        }
    }
    let mut re = [0.0f64; FFT_SIZE];
    let mut im = [0.0f64; FFT_SIZE];
    compute_spectrum_32_from_ring(&ring, 0, sample_rate.clamp(8_000, 384_000) as f64, &mut re, &mut im)
}

// ============================================================================
// 7. Main 64-bit Hi-Res Audio DSP Pipeline
// ============================================================================

/// Complete stateful 64-bit (`f64`) audiophile stereo DSP pipeline.
pub struct HiResDspPipeline {
    sample_rate: u32,
    config: AudioDspConfig,
    preamp_lin: f64,
    eq_l: [Biquad64; 10],
    eq_r: [Biquad64; 10],
    bs2b: Bs2bCrossfeed64,
    lufs: KWeightedLufsMeter64,
    limiter: TruePeakLimiter64,
    dither_l: TpdfDither,
    dither_r: TpdfDither,
    fft_ring: [f64; FFT_SIZE],
    fft_head: usize,
    fft_re: [f64; FFT_SIZE],
    fft_im: [f64; FFT_SIZE],
    /// Reusable JNI I/O scratch buffer to avoid steady-state heap allocations across JNI calls.
    #[allow(dead_code)]
    pub(crate) io_scratch: Vec<f32>,
}

impl HiResDspPipeline {
    /// Creates a new 64-bit Hi-Res DSP pipeline initialized at `sample_rate` Hz (`8_000..=384_000`).
    pub fn new(sample_rate: u32) -> Self {
        let sr = sample_rate.clamp(8_000, 384_000);
        let sr_f = sr as f64;
        // Prime shared FFT tables on creation rather than first audio callback
        let _ = fft_tables();
        Self {
            sample_rate: sr,
            config: AudioDspConfig::default(),
            preamp_lin: 1.0,
            eq_l: [Biquad64::identity(); 10],
            eq_r: [Biquad64::identity(); 10],
            bs2b: Bs2bCrossfeed64::new(sr_f),
            lufs: KWeightedLufsMeter64::new(sr_f),
            limiter: TruePeakLimiter64::new(sr_f),
            dither_l: TpdfDither::new(0xA076_1D64_78BD_642F, 24),
            dither_r: TpdfDither::new(0xE703_7ED1_A0B4_28DB, 24),
            fft_ring: [0.0; FFT_SIZE],
            fft_head: 0,
            fft_re: [0.0; FFT_SIZE],
            fft_im: [0.0; FFT_SIZE],
            io_scratch: Vec::new(),
        }
    }

    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    pub fn config(&self) -> &AudioDspConfig {
        &self.config
    }

    /// Applies one of the built-in audiophile 10-band EQ presets.
    pub fn apply_preset(&mut self, preset: EqPreset) {
        let mut cfg = self.config.clone();
        cfg.eq_gains_db = preset.gains_db();
        self.apply_config(cfg);
    }

    /// Updates lossless headroom preamp gain in dB (`[-12.0, +12.0]`).
    pub fn set_preamp_db(&mut self, preamp_db: f32) {
        let db = if preamp_db.is_finite() {
            preamp_db.clamp(-12.0, 12.0)
        } else {
            0.0
        };
        self.config.preamp_db = db;
        self.preamp_lin = if db.abs() < 1e-6 {
            1.0
        } else {
            10.0_f64.powf((db as f64) / 20.0)
        };
    }

    /// Updates all DSP parameters cleanly without resetting audio filter continuity.
    #[allow(clippy::too_many_arguments)]
    pub fn configure(
        &mut self,
        eq_gains_db: &[f32],
        crossfeed: f32,
        stereo_width: f32,
        balance: f32,
        lufs_norm_enabled: bool,
        target_lufs: f32,
        limiter_enabled: bool,
        dither_bits: u8,
    ) {
        let mut cfg = self.config.clone();
        for i in 0..10 {
            let g = eq_gains_db.get(i).copied().unwrap_or(0.0);
            cfg.eq_gains_db[i] = if g.is_finite() {
                g.clamp(-12.0, 12.0)
            } else {
                0.0
            };
        }
        cfg.crossfeed = if crossfeed.is_finite() {
            crossfeed.clamp(0.0, 1.0)
        } else {
            0.0
        };
        cfg.stereo_width = if stereo_width.is_finite() {
            stereo_width.clamp(0.0, 2.0)
        } else {
            1.0
        };
        cfg.balance = if balance.is_finite() {
            balance.clamp(-1.0, 1.0)
        } else {
            0.0
        };
        cfg.lufs_norm_enabled = lufs_norm_enabled;
        cfg.target_lufs = if target_lufs.is_finite() {
            target_lufs.clamp(-30.0, -5.0)
        } else {
            -14.0
        };
        cfg.limiter_enabled = limiter_enabled;
        cfg.dither_bits = if dither_bits == 0 {
            0
        } else {
            dither_bits.clamp(8, 24)
        };
        self.apply_config(cfg);
    }

    /// Applies a full [`AudioDspConfig`] (including custom Q and preamp).
    pub fn apply_config(&mut self, mut cfg: AudioDspConfig) {
        let sr = self.sample_rate as f64;
        cfg.eq_q = if cfg.eq_q.is_finite() {
            cfg.eq_q.clamp(0.25, 16.0)
        } else {
            DEFAULT_EQ_Q as f32
        };
        cfg.preamp_db = if cfg.preamp_db.is_finite() {
            cfg.preamp_db.clamp(-12.0, 12.0)
        } else {
            0.0
        };
        cfg.crossfeed = if cfg.crossfeed.is_finite() {
            cfg.crossfeed.clamp(0.0, 1.0)
        } else {
            0.0
        };
        cfg.stereo_width = if cfg.stereo_width.is_finite() {
            cfg.stereo_width.clamp(0.0, 2.0)
        } else {
            1.0
        };
        cfg.balance = if cfg.balance.is_finite() {
            cfg.balance.clamp(-1.0, 1.0)
        } else {
            0.0
        };
        cfg.target_lufs = if cfg.target_lufs.is_finite() {
            cfg.target_lufs.clamp(-30.0, -5.0)
        } else {
            -14.0
        };
        for g in &mut cfg.eq_gains_db {
            *g = if g.is_finite() {
                g.clamp(-12.0, 12.0)
            } else {
                0.0
            };
        }

        let q = cfg.eq_q as f64;
        for (i, &fc) in EQ_BAND_FREQS.iter().enumerate() {
            let g = cfg.eq_gains_db[i] as f64;
            match i {
                0 => {
                    self.eq_l[i].set_low_shelf(sr, fc, q, g);
                    self.eq_r[i].set_low_shelf(sr, fc, q, g);
                }
                9 => {
                    self.eq_l[i].set_high_shelf(sr, fc, q, g);
                    self.eq_r[i].set_high_shelf(sr, fc, q, g);
                }
                _ => {
                    self.eq_l[i].set_peaking(sr, fc, q, g);
                    self.eq_r[i].set_peaking(sr, fc, q, g);
                }
            }
        }

        self.preamp_lin = if cfg.preamp_db.abs() < 1e-6 {
            1.0
        } else {
            10.0_f64.powf((cfg.preamp_db as f64) / 20.0)
        };
        self.bs2b.set_strength(cfg.crossfeed as f64);
        self.dither_l.set_bits(cfg.dither_bits);
        self.dither_r.set_bits(cfg.dither_bits);
        self.config = cfg;
    }

    /// Resets all filter delay lines, LUFS history, and FFT ring buffer to silence.
    pub fn reset_state(&mut self) {
        for b in &mut self.eq_l {
            b.reset_state();
        }
        for b in &mut self.eq_r {
            b.reset_state();
        }
        let sr_f = self.sample_rate as f64;
        self.bs2b = Bs2bCrossfeed64::new(sr_f);
        self.bs2b.set_strength(self.config.crossfeed as f64);
        self.lufs = KWeightedLufsMeter64::new(sr_f);
        self.limiter = TruePeakLimiter64::new(sr_f);
        self.fft_ring.fill(0.0);
        self.fft_head = 0;
    }

    /// Processes an interleaved stereo `f32` PCM buffer (`[L0, R0, L1, R1, ...]`) in-place
    /// in full 64-bit `f64` internal precision and returns real-time metering + 32-band FFT spectrum.
    pub fn process_interleaved_stereo_in_place(&mut self, pcm_interleaved: &mut [f32]) -> AudioTelemetry {
        let frames = pcm_interleaved.len() / 2;
        if frames == 0 {
            return AudioTelemetry {
                peak_l: 0.0,
                peak_r: 0.0,
                lufs_momentary: -70.0,
                limiter_gr_db: 0.0,
                dynamic_range_db: 0.0,
                spectrum_bins: [0.0; SPECTRUM_BINS],
            };
        }

        let preamp = self.preamp_lin;
        let width = self.config.stereo_width as f64;
        let width_active = (width - 1.0).abs() > 1e-6;
        let bal = self.config.balance as f64;
        let bal_l = if bal > 0.0 { (1.0 - bal).clamp(0.0, 1.0) } else { 1.0 };
        let bal_r = if bal < 0.0 { (1.0 + bal).clamp(0.0, 1.0) } else { 1.0 };
        let bal_active = bal.abs() > 1e-6;
        let lufs_norm = self.config.lufs_norm_enabled;
        let target_lufs = self.config.target_lufs as f64;
        let limiter_on = self.config.limiter_enabled;
        let dither_on = self.config.dither_bits > 0;
        let ceiling_lin = self.limiter.ceiling_lin;

        let mut peak_l = 0.0_f64;
        let mut peak_r = 0.0_f64;
        let mut sum_sq = 0.0_f64;
        let mut min_lim_gain = 1.0_f64;

        for f in 0..frames {
            let idx = f * 2;
            let raw_l = pcm_interleaved[idx] as f64;
            let raw_r = pcm_interleaved[idx + 1] as f64;
            let mut l = if raw_l.is_finite() { raw_l * preamp } else { 0.0 };
            let mut r = if raw_r.is_finite() { raw_r * preamp } else { 0.0 };

            // Stage 1: 10-Band 64-bit Parametric Equalizer
            for band in 0..10 {
                l = self.eq_l[band].process(l);
                r = self.eq_r[band].process(r);
            }

            // Stage 2: BS2B Natural Headphone Crossfeed
            let (cl, cr) = self.bs2b.process(l, r);
            l = cl;
            r = cr;

            // Stage 3: Mid-Side Stereo Width
            if width_active {
                let mid = 0.5 * (l + r);
                let side = 0.5 * (l - r) * width;
                l = mid + side;
                r = mid - side;
            }

            // Stage 4: Stereo Balance
            if bal_active {
                l *= bal_l;
                r *= bal_r;
            }

            // Stage 5: ITU-R BS.1770-4 K-Weighted Loudness Meter + Optional Normalization
            self.lufs.push_sample(l, r);
            if lufs_norm || (self.lufs.norm_gain_linear - 1.0).abs() > 1e-6 {
                let ng = self.lufs.step_gain(lufs_norm, target_lufs);
                l *= ng;
                r *= ng;
            }

            // Stage 6: 4x Oversampled Cubic Hermite True-Peak Look-Ahead Brickwall Limiter
            if limiter_on {
                let (ll, lr, g) = self.limiter.process(l, r);
                l = ll;
                r = lr;
                if g < min_lim_gain {
                    min_lim_gain = g;
                }
            }

            // Stage 7: TPDF Triangular Dither + Sanitized f32 Output
            if dither_on {
                l = self.dither_l.apply(l);
                r = self.dither_r.apply(r);
                if limiter_on {
                    l = l.clamp(-ceiling_lin, ceiling_lin);
                    r = r.clamp(-ceiling_lin, ceiling_lin);
                }
            }

            let out_l = if l.is_finite() { l as f32 } else { 0.0 };
            let out_r = if r.is_finite() { r as f32 } else { 0.0 };
            pcm_interleaved[idx] = out_l;
            pcm_interleaved[idx + 1] = out_r;

            let ol = out_l as f64;
            let or_ = out_r as f64;
            peak_l = peak_l.max(ol.abs());
            peak_r = peak_r.max(or_.abs());
            sum_sq += 0.5 * (ol * ol + or_ * or_);

            // Push post-processed mono sum into 1024-pt FFT ring buffer
            self.fft_ring[self.fft_head] = 0.5 * (ol + or_);
            self.fft_head = (self.fft_head + 1) & (FFT_SIZE - 1);
        }

        // Flush tiny denormal filter states once per block
        for b in &mut self.eq_l {
            b.flush_denormals();
        }
        for b in &mut self.eq_r {
            b.flush_denormals();
        }
        self.bs2b.flush_denormals();
        self.lufs.flush_denormals();

        let lufs_momentary = self.lufs.output_lufs(lufs_norm) as f32;
        let limiter_gr_db = if min_lim_gain >= 0.999999 {
            0.0
        } else {
            (20.0 * min_lim_gain.max(1e-6).log10()) as f32
        };

        let rms = (sum_sq / (frames as f64)).sqrt();
        let max_peak = peak_l.max(peak_r);
        let dynamic_range_db = if rms > 1e-9 && max_peak > 1e-9 {
            (20.0 * (max_peak / rms).log10()).clamp(0.0, 48.0) as f32
        } else {
            0.0
        };

        let spectrum_bins = compute_spectrum_32_from_ring(
            &self.fft_ring,
            self.fft_head,
            self.sample_rate as f64,
            &mut self.fft_re,
            &mut self.fft_im,
        );

        AudioTelemetry {
            peak_l: peak_l as f32,
            peak_r: peak_r as f32,
            lufs_momentary,
            limiter_gr_db,
            dynamic_range_db,
            spectrum_bins,
        }
    }
}

// ============================================================================
// 8. WSOLA Pitch-Preserving Time-Stretch (0.5x..2.5x)
// ============================================================================

/// Pitch-preserving stereo/multi-channel WSOLA (Waveform Similarity Overlap-Add) time-stretch.
///
/// - `speed = 1.5` produces ~`0.67x` length output (50% faster playback, pitch preserved).
/// - `speed = 0.5` produces ~`2.00x` length output (half speed, pitch preserved).
/// - Uses Hann-windowed 50% COLA overlap-add with cross-correlation grain phase alignment.
pub fn time_stretch_wsola(
    input_interleaved: &[f32],
    channels: usize,
    sample_rate: u32,
    speed: f32,
) -> Vec<f32> {
    if channels == 0 || input_interleaved.len() < channels {
        return Vec::new();
    }
    let in_frames = input_interleaved.len() / channels;
    let speed_f = if speed.is_finite() {
        (speed as f64).clamp(0.5, 2.5)
    } else {
        1.0
    };
    if (speed_f - 1.0).abs() < 1e-4 || in_frames < 32 {
        return input_interleaved[..in_frames * channels].to_vec();
    }

    let sr = sample_rate.clamp(8_000, 384_000) as f64;
    // ~25 ms Hann analysis/synthesis grain (even frame count for exact 50% COLA)
    let mut win_len = (((sr * 0.025).round() as usize).clamp(128, 4096)) & !1;
    if win_len > in_frames {
        win_len = (in_frames & !1).max(16);
    }
    let hs = (win_len / 2).max(8);
    let delta_max = (hs / 2).clamp(16, 512);

    // Precompute mono energy/correlation mix in f64 for phase-locked stereo alignment
    let inv_ch = 1.0 / (channels as f64);
    let mut mono = vec![0.0_f64; in_frames];
    for f in 0..in_frames {
        let base = f * channels;
        let mut acc = 0.0_f64;
        for c in 0..channels {
            let s = input_interleaved[base + c] as f64;
            if s.is_finite() {
                acc += s;
            }
        }
        mono[f] = acc * inv_ch;
    }

    // Periodic Hann window (w[n] + w[n + hs] == 1.0 identically)
    let mut hann = vec![0.0_f64; win_len];
    for (n, w) in hann.iter_mut().enumerate() {
        *w = 0.5 * (1.0 - (2.0 * PI * (n as f64) / (win_len as f64)).cos());
    }

    let expected_out_frames = ((in_frames as f64) / speed_f).round().max(1.0) as usize;
    let buf_frames = expected_out_frames + win_len + hs;
    let mut out_acc = vec![0.0_f64; buf_frames * channels];
    let mut out_w = vec![0.0_f64; buf_frames];

    // Seed first grain at frame 0
    for n in 0..win_len.min(in_frames) {
        let w = hann[n];
        out_w[n] += w;
        let base_in = n * channels;
        let base_out = n * channels;
        for c in 0..channels {
            let s = input_interleaved[base_in + c] as f64;
            out_acc[base_out + c] += if s.is_finite() { s * w } else { 0.0 };
        }
    }

    let mut prev_in_pos: usize = 0;
    let mut out_pos: usize = hs;
    let mut in_pos_f: f64 = (hs as f64) * speed_f;

    while out_pos < expected_out_frames {
        let nom_pos = in_pos_f.round() as usize;
        if nom_pos >= in_frames {
            break;
        }

        let natural_ref = (prev_in_pos + hs).min(in_frames.saturating_sub(hs));
        let search_lo = nom_pos.saturating_sub(delta_max);
        let search_hi = (nom_pos + delta_max).min(in_frames.saturating_sub(win_len));

        let best_pos = if search_lo < search_hi && natural_ref + hs <= in_frames {
            let corr_len = hs.min(in_frames - natural_ref);
            // Coarse stride-2 search followed by stride-1 refinement around best candidate
            let stride = if search_hi - search_lo > 64 { 2 } else { 1 };
            let mut best_idx = nom_pos.clamp(search_lo, search_hi);
            let mut best_score = f64::NEG_INFINITY;

            let score_at = |cand: usize| -> f64 {
                let mut dot = 0.0_f64;
                let mut e_cand = 0.0_f64;
                // Subsample inner dot product slightly for ultra-high sample rates (> 96 kHz)
                let inner_step = if corr_len > 600 { 2 } else { 1 };
                let mut k = 0usize;
                while k < corr_len {
                    let r = mono[natural_ref + k];
                    let x = mono[cand + k];
                    dot += r * x;
                    e_cand += x * x;
                    k += inner_step;
                }
                dot / (e_cand.sqrt() + 1e-9)
            };

            let mut c = search_lo;
            while c <= search_hi {
                let s = score_at(c);
                if s > best_score {
                    best_score = s;
                    best_idx = c;
                }
                c += stride;
            }
            if stride > 1 {
                let refine_lo = best_idx.saturating_sub(stride).max(search_lo);
                let refine_hi = (best_idx + stride).min(search_hi);
                for cand in refine_lo..=refine_hi {
                    let s = score_at(cand);
                    if s > best_score {
                        best_score = s;
                        best_idx = cand;
                    }
                }
            }
            best_idx
        } else {
            nom_pos.min(in_frames.saturating_sub(win_len))
        };

        let copy_len = win_len.min(in_frames.saturating_sub(best_pos));
        for n in 0..copy_len {
            let w = hann[n];
            let of = out_pos + n;
            if of >= buf_frames {
                break;
            }
            out_w[of] += w;
            let base_in = (best_pos + n) * channels;
            let base_out = of * channels;
            for c in 0..channels {
                let s = input_interleaved[base_in + c] as f64;
                out_acc[base_out + c] += if s.is_finite() { s * w } else { 0.0 };
            }
        }

        prev_in_pos = best_pos;
        out_pos += hs;
        in_pos_f += (hs as f64) * speed_f;
    }

    let mut out = vec![0.0_f32; expected_out_frames * channels];
    for f in 0..expected_out_frames {
        let w = out_w[f];
        let inv_w = if w > 1e-6 { 1.0 / w } else { 0.0 };
        let base = f * channels;
        for c in 0..channels {
            let v = out_acc[base + c] * inv_w;
            out[base + c] = if v.is_finite() { v as f32 } else { 0.0 };
        }
    }
    out
}

// ============================================================================
// Comprehensive Audiophile DSP Unit Tests & 192 kHz Performance Benchmark
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn gen_stereo_sine(sample_rate: u32, freq_hz: f64, frames: usize, amp_l: f64, amp_r: f64) -> Vec<f32> {
        let mut out = vec![0.0f32; frames * 2];
        let sr = sample_rate as f64;
        for n in 0..frames {
            let s = (2.0 * PI * freq_hz * (n as f64) / sr).sin();
            out[n * 2] = (amp_l * s) as f32;
            out[n * 2 + 1] = (amp_r * s) as f32;
        }
        out
    }

    /// Computes exact THD+N in dB over an integer number of sine cycles (phase-invariant projection).
    fn measure_thd_n_db(samples_ch: &[f32], sample_rate: u32, freq_hz: f64) -> f64 {
        let n = samples_ch.len();
        let sr = sample_rate as f64;
        let mut sum_cos = 0.0_f64;
        let mut sum_sin = 0.0_f64;
        for (i, &x) in samples_ch.iter().enumerate() {
            let ph = 2.0 * PI * freq_hz * (i as f64) / sr;
            sum_cos += (x as f64) * ph.cos();
            sum_sin += (x as f64) * ph.sin();
        }
        let a_cos = 2.0 * sum_cos / (n as f64);
        let a_sin = 2.0 * sum_sin / (n as f64);

        let mut sig_pow = 0.0_f64;
        let mut err_pow = 0.0_f64;
        for (i, &x) in samples_ch.iter().enumerate() {
            let ph = 2.0 * PI * freq_hz * (i as f64) / sr;
            let fund = a_cos * ph.cos() + a_sin * ph.sin();
            let err = (x as f64) - fund;
            sig_pow += fund * fund;
            err_pow += err * err;
        }
        10.0 * (err_pow.max(1e-30) / sig_pow.max(1e-30)).log10()
    }

    fn rms_channel(interleaved: &[f32], ch: usize, skip_frames: usize) -> f64 {
        let frames = interleaved.len() / 2;
        let mut acc = 0.0_f64;
        let mut count = 0usize;
        for f in skip_frames..frames {
            let s = interleaved[f * 2 + ch] as f64;
            acc += s * s;
            count += 1;
        }
        (acc / (count.max(1) as f64)).sqrt()
    }

    #[test]
    fn test_1_flat_eq_1khz_sine_48k_and_192k_thdn_below_minus_100db() {
        for &(sr, measure_frames) in &[(48_000u32, 4_800usize), (192_000u32, 9_600usize)] {
            let mut dsp = HiResDspPipeline::new(sr);
            dsp.configure(&[0.0; 10], 0.0, 1.0, 0.0, false, -14.0, true, 24);

            let total_frames = measure_frames + 2048;
            let mut pcm = gen_stereo_sine(sr, 1000.0, total_frames, 0.5, 0.5);
            for chunk in pcm.chunks_mut(1024 * 2) {
                dsp.process_interleaved_stereo_in_place(chunk);
            }

            // Skip past look-ahead startup latency and extract exact integer-cycle window
            let start = 1024;
            let left: Vec<f32> = (start..start + measure_frames).map(|f| pcm[f * 2]).collect();
            let right: Vec<f32> = (start..start + measure_frames).map(|f| pcm[f * 2 + 1]).collect();

            let thdn_l = measure_thd_n_db(&left, sr, 1000.0);
            let thdn_r = measure_thd_n_db(&right, sr, 1000.0);
            assert!(
                thdn_l < -100.0 && thdn_r < -100.0,
                "Expected THD+N < -100 dB at {sr} Hz, got L={thdn_l:.2} dB R={thdn_r:.2} dB"
            );
        }
    }

    #[test]
    fn test_2_eq_plus_12db_at_62_5hz_selective_boost() {
        let sr = 48_000u32;
        let frames = 48_000usize; // 1 second so low-freq biquad settles completely
        let skip = 24_000usize;

        let mut flat = HiResDspPipeline::new(sr);
        flat.configure(&[0.0; 10], 0.0, 1.0, 0.0, false, -14.0, true, 24);

        let mut boosted = HiResDspPipeline::new(sr);
        let mut gains = [0.0f32; 10];
        gains[1] = 12.0; // Band 1 = 62.5 Hz
        boosted.configure(&gains, 0.0, 1.0, 0.0, false, -14.0, true, 24);

        // Measure 62.5 Hz response (low level -24 dBFS so +12 dB stays well below limiter)
        let mut low_flat = gen_stereo_sine(sr, 62.5, frames, 0.0625, 0.0625);
        let mut low_boost = low_flat.clone();
        for c in low_flat.chunks_mut(1024 * 2) {
            flat.process_interleaved_stereo_in_place(c);
        }
        for c in low_boost.chunks_mut(1024 * 2) {
            boosted.process_interleaved_stereo_in_place(c);
        }
        let delta_62_5_db = 20.0 * (rms_channel(&low_boost, 0, skip) / rms_channel(&low_flat, 0, skip)).log10();

        // Measure 4 kHz isolation
        flat.reset_state();
        boosted.reset_state();
        let mut hi_flat = gen_stereo_sine(sr, 4000.0, frames, 0.0625, 0.0625);
        let mut hi_boost = hi_flat.clone();
        for c in hi_flat.chunks_mut(1024 * 2) {
            flat.process_interleaved_stereo_in_place(c);
        }
        for c in hi_boost.chunks_mut(1024 * 2) {
            boosted.process_interleaved_stereo_in_place(c);
        }
        let delta_4k_db = 20.0 * (rms_channel(&hi_boost, 0, skip) / rms_channel(&hi_flat, 0, skip)).log10();

        assert!(
            (delta_62_5_db - 12.0).abs() <= 0.5,
            "Expected ~+12.0 dB (±0.5 dB) at 62.5 Hz, got {delta_62_5_db:.3} dB"
        );
        assert!(
            delta_4k_db.abs() <= 0.5,
            "Expected ~0.0 dB (±0.5 dB) at 4 kHz, got {delta_4k_db:.3} dB"
        );
    }

    #[test]
    fn test_3_extreme_plus_18db_overdrive_brickwall_limited() {
        let sr = 48_000u32;
        let mut dsp = HiResDspPipeline::new(sr);
        dsp.configure(&EqPreset::BassDeep.gains_db(), 0.0, 1.0, 0.0, false, -14.0, true, 24);

        // +18 dBFS overdrive (amplitude ≈ 7.943) mixed with inter-sample peak transient
        let overdrive_amp = 10.0_f64.powf(18.0 / 20.0);
        let mut pcm = gen_stereo_sine(sr, 1000.0, 8192, overdrive_amp, overdrive_amp);
        // Inject worst-case 45-deg Fs/4 inter-sample peak burst
        for f in 2048..2560 {
            let v = if (f % 4) < 2 { overdrive_amp as f32 } else { -(overdrive_amp as f32) };
            pcm[f * 2] = v;
            pcm[f * 2 + 1] = v;
        }

        let max_allowed = 10.0_f32.powf(-0.25 / 20.0); // -0.25 dBFS ≈ 0.9716
        let mut observed_peak = 0.0_f32;
        let mut min_gr_db = 0.0_f32;

        for chunk in pcm.chunks_mut(1024 * 2) {
            let tel = dsp.process_interleaved_stereo_in_place(chunk);
            assert!(tel.peak_l.is_finite() && tel.peak_r.is_finite());
            assert!(tel.limiter_gr_db.is_finite());
            min_gr_db = min_gr_db.min(tel.limiter_gr_db);
        }

        for &s in &pcm {
            assert!(s.is_finite(), "Non-finite sample emitted under +18 dB overdrive");
            let a = s.abs();
            observed_peak = observed_peak.max(a);
            assert!(
                a <= max_allowed && a <= 1.0,
                "Sample {s} exceeded -0.25 dBFS brickwall limit ({max_allowed})"
            );
        }
        assert!(
            min_gr_db < -14.0,
            "Expected substantial limiter gain reduction (< -14 dB), got {min_gr_db:.2} dB (peak={observed_peak:.4})"
        );
    }

    #[test]
    fn test_4_bs2b_crossfeed_low_freq_bleed_and_high_freq_separation() {
        let sr = 48_000u32;
        let frames = 16_384usize;
        let skip = 4096usize;

        let mut dsp = HiResDspPipeline::new(sr);
        dsp.configure(&[0.0; 10], 1.0, 1.0, 0.0, false, -14.0, false, 0);

        // Hard-panned Left 200 Hz (below 700 Hz BS2B cutoff)
        let mut low_l_only = gen_stereo_sine(sr, 200.0, frames, 0.5, 0.0);
        for c in low_l_only.chunks_mut(1024 * 2) {
            dsp.process_interleaved_stereo_in_place(c);
        }
        let low_l_rms = rms_channel(&low_l_only, 0, skip);
        let low_r_rms = rms_channel(&low_l_only, 1, skip);
        let low_ratio = low_r_rms / low_l_rms;
        assert!(
            low_ratio > 0.35 && low_ratio < 0.75,
            "Expected controlled BS2B low-freq crossfeed bleed (0.35..0.75), got {low_ratio:.3}"
        );
        assert!(
            low_l_rms > low_r_rms * 1.35,
            "Expected stereo separation preserved at 200 Hz: L={low_l_rms:.4}, R={low_r_rms:.4}"
        );

        // Hard-panned Left 6000 Hz (well above 700 Hz BS2B cutoff)
        dsp.reset_state();
        let mut hi_l_only = gen_stereo_sine(sr, 6000.0, frames, 0.5, 0.0);
        for c in hi_l_only.chunks_mut(1024 * 2) {
            dsp.process_interleaved_stereo_in_place(c);
        }
        let hi_l_rms = rms_channel(&hi_l_only, 0, skip);
        let hi_r_rms = rms_channel(&hi_l_only, 1, skip);
        let hi_ratio = hi_r_rms / hi_l_rms;
        assert!(
            hi_ratio < 0.12,
            "Expected high-freq stereo separation (< 0.12 bleed at 6 kHz), got {hi_ratio:.4}"
        );
    }

    #[test]
    fn test_5_itu_r_bs1770_lufs_meter_0dbfs_1khz_stereo_sine() {
        let sr = 48_000u32;
        let mut dsp = HiResDspPipeline::new(sr);
        // Limiter disabled so 0 dBFS sine isn't attenuated by -0.3 dBFS ceiling
        dsp.configure(&[0.0; 10], 0.0, 1.0, 0.0, false, -14.0, false, 0);

        // ITU-R BS.1770-5 stereo (g_L = g_R = 1.0): 0 dBFS 1 kHz stereo sine -> ~0.0 LUFS
        let mut pcm = gen_stereo_sine(sr, 1000.0, 48_000, 1.0, 1.0);
        let mut last_lufs = -70.0_f32;
        for c in pcm.chunks_mut(1024 * 2) {
            let tel = dsp.process_interleaved_stereo_in_place(c);
            last_lufs = tel.lufs_momentary;
        }
        assert!(
            last_lufs.abs() <= 0.35,
            "Expected ~0.0 LUFS (±0.35 LU) for 0 dBFS 1 kHz stereo sine per ITU-R BS.1770-5, got {last_lufs:.3} LUFS"
        );

        // Single-channel (mono-in-stereo) 0 dBFS 1 kHz sine -> ~-3.01 LUFS
        dsp.reset_state();
        let mut mono_l = gen_stereo_sine(sr, 1000.0, 48_000, 1.0, 0.0);
        let mut mono_lufs = -70.0_f32;
        for c in mono_l.chunks_mut(1024 * 2) {
            mono_lufs = dsp.process_interleaved_stereo_in_place(c).lufs_momentary;
        }
        assert!(
            (mono_lufs - (-3.01)).abs() <= 0.35,
            "Expected ~-3.01 LUFS (±0.35 LU) for single-channel 0 dBFS 1 kHz sine, got {mono_lufs:.3} LUFS"
        );

        // Reference -14 dBFS stereo 1 kHz sine -> -14.0 LUFS (±0.25 LU)
        dsp.reset_state();
        let amp_m14 = 10.0_f64.powf(-14.0 / 20.0);
        let mut pcm_m14 = gen_stereo_sine(sr, 1000.0, 48_000, amp_m14, amp_m14);
        let mut lufs_m14 = -70.0_f32;
        for c in pcm_m14.chunks_mut(1024 * 2) {
            lufs_m14 = dsp.process_interleaved_stereo_in_place(c).lufs_momentary;
        }
        assert!(
            (lufs_m14 - (-14.0)).abs() <= 0.25,
            "Expected -14.0 LUFS (±0.25 LU) for -14 dBFS stereo 1 kHz reference sine, got {lufs_m14:.3} LUFS"
        );

        // EBU R128 / ITU-R BS.1770-5 reference -23 dBFS stereo 1 kHz sine -> -23.0 LUFS (±0.25 LU)
        dsp.reset_state();
        let amp_m23 = 10.0_f64.powf(-23.0 / 20.0);
        let mut pcm_m23 = gen_stereo_sine(sr, 1000.0, 48_000, amp_m23, amp_m23);
        let mut lufs_m23 = -70.0_f32;
        for c in pcm_m23.chunks_mut(1024 * 2) {
            lufs_m23 = dsp.process_interleaved_stereo_in_place(c).lufs_momentary;
        }
        assert!(
            (lufs_m23 - (-23.0)).abs() <= 0.25,
            "Expected -23.0 LUFS (±0.25 LU) for -23 dBFS stereo 1 kHz reference sine, got {lufs_m23:.3} LUFS"
        );

        // Verify smooth automatic loudness normalization toward -14.0 LUFS (quiet input)
        let mut norm_dsp = HiResDspPipeline::new(sr);
        norm_dsp.configure(&[0.0; 10], 0.0, 1.0, 0.0, true, -14.0, true, 24);
        let mut quiet = gen_stereo_sine(sr, 1000.0, 48_000 * 3, 0.08, 0.08);
        let mut norm_lufs = -70.0_f32;
        for c in quiet.chunks_mut(1024 * 2) {
            norm_lufs = norm_dsp.process_interleaved_stereo_in_place(c).lufs_momentary;
        }
        assert!(
            (norm_lufs - (-14.0)).abs() <= 1.5,
            "Expected LUFS normalizer to pull quiet tone near -14 LUFS, got {norm_lufs:.2} LUFS"
        );

        // Verify smooth automatic loudness attenuation toward -23.0 LUFS (0 dBFS stereo input)
        let mut norm_m23 = HiResDspPipeline::new(sr);
        norm_m23.configure(&[0.0; 10], 0.0, 1.0, 0.0, true, -23.0, false, 0);
        let mut loud = gen_stereo_sine(sr, 1000.0, 48_000 * 3, 1.0, 1.0);
        let mut atten_lufs = -70.0_f32;
        for c in loud.chunks_mut(1024 * 2) {
            atten_lufs = norm_m23.process_interleaved_stereo_in_place(c).lufs_momentary;
        }
        assert!(
            (atten_lufs - (-23.0)).abs() <= 1.5,
            "Expected LUFS normalizer to attenuate 0 dBFS stereo tone near -23 LUFS, got {atten_lufs:.2} LUFS"
        );
    }

    #[test]
    fn test_6_radix2_fft_detects_1khz_and_8khz_tones() {
        let sr = 48_000u32;
        let make_mono = |freq: f64| -> Vec<f32> {
            (0..FFT_SIZE)
                .map(|n| (2.0 * PI * freq * (n as f64) / (sr as f64)).sin() as f32)
                .collect()
        };

        let bins_1k = compute_spectrum_32(&make_mono(1000.0), sr);
        let peak_1k = bins_1k
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .unwrap();
        // 20 Hz..20 kHz log scale -> 1 kHz is at bin 18 (974..1209 Hz)
        assert!(
            (peak_1k.0 as isize - 18).abs() <= 1 && *peak_1k.1 > 0.85,
            "Expected 1 kHz peak around bin 18 with mag > 0.85, got bin {} ({:.3})",
            peak_1k.0,
            peak_1k.1
        );

        let bins_8k = compute_spectrum_32(&make_mono(8000.0), sr);
        let peak_8k = bins_8k
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.total_cmp(b.1))
            .unwrap();
        // 20 Hz..20 kHz log scale -> 8 kHz is at bin 27 (6781..8414 Hz)
        assert!(
            (peak_8k.0 as isize - 27).abs() <= 1 && *peak_8k.1 > 0.85,
            "Expected 8 kHz peak around bin 27 with mag > 0.85, got bin {} ({:.3})",
            peak_8k.0,
            peak_8k.1
        );
        assert!(
            bins_8k[18] < 0.25 && bins_1k[27] < 0.25,
            "Expected clean spectral separation between 1 kHz and 8 kHz bins"
        );
    }

    #[test]
    fn test_7_wsola_time_stretch_1_5x_preserves_pitch_and_length() {
        let sr = 48_000u32;
        let in_frames = 48_000usize;
        let input = gen_stereo_sine(sr, 440.0, in_frames, 0.7, 0.7);
        let stretched = time_stretch_wsola(&input, 2, sr, 1.5);

        let out_frames = stretched.len() / 2;
        let ratio = (out_frames as f64) / (in_frames as f64);
        assert!(
            (ratio - (1.0 / 1.5)).abs() < 0.02,
            "Expected ~0.667x length at 1.5x speed, got {ratio:.4} ({out_frames} frames)"
        );
        for &s in &stretched {
            assert!(s.is_finite() && s.abs() <= 1.05, "Invalid WSOLA sample: {s}");
        }

        // Verify pitch preservation: DFT magnitude at 440 Hz must strongly dominate 660 Hz (1.5x pitch)
        let eval_tone = |freq: f64| -> f64 {
            let start = 2048;
            let len = (out_frames - 4096).min(16_384);
            let mut re = 0.0_f64;
            let mut im = 0.0_f64;
            for i in 0..len {
                let x = stretched[(start + i) * 2] as f64;
                let ph = 2.0 * PI * freq * (i as f64) / (sr as f64);
                re += x * ph.cos();
                im -= x * ph.sin();
            }
            (re * re + im * im).sqrt() / (len as f64)
        };
        let mag_440 = eval_tone(440.0);
        let mag_660 = eval_tone(660.0);
        assert!(
            mag_440 > 0.20 && mag_440 > mag_660 * 10.0,
            "WSOLA failed to preserve 440 Hz periodicity: mag_440={mag_440:.4}, mag_660={mag_660:.4}"
        );
    }

    #[test]
    fn test_8_benchmark_1024_frame_block_at_192khz_under_2ms() {
        let sr = 192_000u32;
        let mut dsp = HiResDspPipeline::new(sr);
        dsp.configure(
            &EqPreset::HiResReference.gains_db(),
            0.7,
            1.2,
            -0.1,
            true,
            -14.0,
            true,
            24,
        );

        let template = gen_stereo_sine(sr, 1000.0, 1024, 0.75, 0.65);
        let mut buf = template.clone();

        // Warm up caches & FFT tables
        for _ in 0..4 {
            buf.copy_from_slice(&template);
            dsp.process_interleaved_stereo_in_place(&mut buf);
        }

        let iters = 50usize;
        let t0 = Instant::now();
        for _ in 0..iters {
            buf.copy_from_slice(&template);
            let tel = dsp.process_interleaved_stereo_in_place(&mut buf);
            assert!(tel.peak_l.is_finite());
        }
        let elapsed_ms = t0.elapsed().as_secs_f64() * 1000.0;
        let avg_ms = elapsed_ms / (iters as f64);
        println!(
            "Hi-Res 64-bit Audio DSP 1024-frame stereo @ 192 kHz (10-band EQ + BS2B + M/S + LUFS + 4x True-Peak Limiter + 24-bit TPDF + 1024-pt FFT): {avg_ms:.3} ms/block"
        );
        assert!(
            avg_ms < 2.0,
            "Expected 1024-frame 192 kHz full DSP block < 2.0 ms, got {avg_ms:.3} ms"
        );
    }

    #[test]
    fn test_presets_width_balance_and_nyquist_guard_stability() {
        for &sr in &[44_100u32, 48_000, 96_000, 192_000] {
            let mut dsp = HiResDspPipeline::new(sr);
            for idx in 0..=5 {
                dsp.apply_preset(EqPreset::from_index(idx));
                let mut pcm = gen_stereo_sine(sr, 12_000.0, 1024, 0.6, 0.6);
                let tel = dsp.process_interleaved_stereo_in_place(&mut pcm);
                assert!(tel.peak_l.is_finite() && tel.peak_r.is_finite());
                assert!(pcm.iter().all(|s| s.is_finite()));
            }
        }

        // Balance full Left (-1.0) mutes Right channel
        let mut dsp = HiResDspPipeline::new(48_000);
        dsp.configure(&[0.0; 10], 0.0, 1.0, -1.0, false, -14.0, false, 0);
        let mut pcm = gen_stereo_sine(48_000, 1000.0, 1024, 0.5, 0.5);
        let tel = dsp.process_interleaved_stereo_in_place(&mut pcm);
        assert!(tel.peak_l > 0.45 && tel.peak_r < 1e-6);

        // Stereo width 0.0 collapses stereo to exact mono
        dsp.configure(&[0.0; 10], 0.0, 0.0, 0.0, false, -14.0, false, 0);
        let mut pcm_ms = gen_stereo_sine(48_000, 1000.0, 1024, 0.8, 0.2);
        dsp.process_interleaved_stereo_in_place(&mut pcm_ms);
        for f in 0..1024 {
            assert!((pcm_ms[f * 2] - pcm_ms[f * 2 + 1]).abs() < 1e-6);
        }
    }
}
