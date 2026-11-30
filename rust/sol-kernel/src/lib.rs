// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! Sol-Next v9.3.0 Rust 2024 Extreme Compute Kernel v6.00 (`libsol_kernel.so`).
//! Combines hand-written ARM64 NEON/DotProd/I8MM/SVE2 inline assembly, embedded Vulkan 1.1
//! SPIR-V Compute Shaders (`dlopen("libvulkan.so")`), Android NNAPI Hardware NPU execution
//! (`-lneuralnetworks`), Qualcomm QNN/OpenCL probing, 64-bit Hi-Res Audio DSP, and zero-copy
//! `-ljnigraphics` Bitmaps with 16KB Android 16 page alignment.

pub mod cognition_kernel;
pub mod fsd_neural_planner;
pub mod hardware_frame;
pub mod hires_audio_dsp;
pub mod kalman;
pub mod key_vault;
pub mod npu_accel;
pub mod one_euro;
pub mod rtc;
pub mod semantic_router;
pub mod sensevoice_frontend;
pub mod sim_world;
pub mod simd_arm64;
pub mod snn_brain;
pub mod stream_parser;
pub mod ui_pruner;
pub mod unified_nerve;
pub mod visual_servo;
pub mod vulkan_compute;

pub use sensevoice_frontend::vad_handles;

/// Thread-safe generational handle registry for [`unified_nerve::UnifiedNerve`] instances.
///
/// Replaces raw `Box::into_raw`/`Box::from_raw` pointers across JNI so stale handles,
/// double-destroys, and concurrent step/update calls can NEVER cause UAF or UB.
pub mod nerve_handles {
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Mutex, OnceLock};

    use crate::unified_nerve::{NerveConfig, UnifiedNerve};

    const MAX_LIVE_HANDLES: usize = 32;
    static TABLE: OnceLock<Mutex<HashMap<u64, UnifiedNerve>>> = OnceLock::new();
    static NEXT_GEN_ID: AtomicU64 = AtomicU64::new(1);

    fn table() -> &'static Mutex<HashMap<u64, UnifiedNerve>> {
        TABLE.get_or_init(|| Mutex::new(HashMap::new()))
    }

    /// Creates a new [`UnifiedNerve`] and returns a unique non-zero generational handle (`i64 > 0`).
    pub fn create(cfg: NerveConfig) -> i64 {
        let mut guard = match table().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if guard.len() >= MAX_LIVE_HANDLES {
            // Evict oldest generational handle defensively if a caller leaked handles.
            if let Some(&oldest) = guard.keys().min() {
                guard.remove(&oldest);
            }
        }
        let id = NEXT_GEN_ID.fetch_add(1, Ordering::Relaxed);
        if id == 0 || id > i64::MAX as u64 {
            return 0;
        }
        guard.insert(id, UnifiedNerve::new(cfg));
        id as i64
    }

    /// Runs `f` with exclusive mutable access to the live instance for `handle`, or returns `None` if invalid/destroyed.
    pub fn with_mut<R, F: FnOnce(&mut UnifiedNerve) -> R>(handle: i64, f: F) -> Option<R> {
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

    /// Removes and drops the instance for `handle`. Idempotent: double-free or invalid handle is a safe no-op.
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

    #[cfg(test)]
    mod tests {
        use super::*;

        fn sample_cfg() -> NerveConfig {
            NerveConfig {
                vp_l: 0.0,
                vp_t: 0.0,
                vp_r: 999.0,
                vp_b: 999.0,
                joy_x: 140.0,
                joy_y: 740.0,
                joy_rx: 70.0,
                joy_ry: 140.0,
                aim_min_x: 340.0,
                aim_max_x: 760.0,
                aim_min_y: 440.0,
                aim_max_y: 840.0,
                jump_x: 920.0,
                jump_y: 880.0,
                fire_btn_x: -1.0,
                fire_btn_y: -1.0,
                cue_mode: 0,
                init_yaw_sign: -1.0,
                init_sens: 0.44,
                init_pitch_sign: 1.0,
            }
        }

        #[test]
        fn generational_handles_prevent_uaf_and_double_free() {
            let h1 = create(sample_cfg());
            let h2 = create(sample_cfg());
            assert!(h1 > 0 && h2 > h1);
            assert!(with_mut(h1, |n| n.update_buttons(910.0, 870.0)).is_some());
            assert!(destroy(h1));
            // Double destroy is a safe no-op
            assert!(!destroy(h1));
            // Stale handle lookup returns None (zero UAF)
            assert!(with_mut(h1, |n| n.update_buttons(900.0, 860.0)).is_none());
            // Negative / zero handles safely ignored
            assert!(!destroy(0));
            assert!(!destroy(-42));
            assert!(with_mut(0, |_| ()).is_none());
            // Sibling handle remains live
            assert!(with_mut(h2, |n| n.update_buttons(915.0, 865.0)).is_some());
            assert!(destroy(h2));
        }
    }
}

/// Thread-safe generational handle registry for [`hires_audio_dsp::HiResDspPipeline`] instances.
///
/// Mirrors [`nerve_handles`] so stale handles, double-destroys, and concurrent configure/process
/// calls across audio & UI threads can NEVER cause UAF or UB.
pub mod audio_dsp_handles {
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Mutex, OnceLock};

    use crate::hires_audio_dsp::HiResDspPipeline;

    const MAX_LIVE_HANDLES: usize = 32;
    static TABLE: OnceLock<Mutex<HashMap<u64, HiResDspPipeline>>> = OnceLock::new();
    static NEXT_GEN_ID: AtomicU64 = AtomicU64::new(1);

    fn table() -> &'static Mutex<HashMap<u64, HiResDspPipeline>> {
        TABLE.get_or_init(|| Mutex::new(HashMap::new()))
    }

    /// Creates a new [`HiResDspPipeline`] at `sample_rate` Hz and returns a unique handle (`i64 > 0`).
    pub fn create(sample_rate: u32) -> i64 {
        let mut guard = match table().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if guard.len() >= MAX_LIVE_HANDLES {
            if let Some(&oldest) = guard.keys().min() {
                guard.remove(&oldest);
            }
        }
        let id = NEXT_GEN_ID.fetch_add(1, Ordering::Relaxed);
        if id == 0 || id > i64::MAX as u64 {
            return 0;
        }
        guard.insert(id, HiResDspPipeline::new(sample_rate));
        id as i64
    }

    /// Runs `f` with exclusive mutable access to the live DSP pipeline for `handle`.
    pub fn with_mut<R, F: FnOnce(&mut HiResDspPipeline) -> R>(handle: i64, f: F) -> Option<R> {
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

    /// Removes and drops the DSP pipeline for `handle`. Idempotent on stale/zero/negative handles.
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

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn audio_dsp_generational_handles_prevent_uaf_and_double_free() {
            let h1 = create(48_000);
            let h2 = create(192_000);
            assert!(h1 > 0 && h2 > h1);
            assert_eq!(with_mut(h1, |d| d.sample_rate()), Some(48_000));
            assert_eq!(with_mut(h2, |d| d.sample_rate()), Some(192_000));
            assert!(destroy(h1));
            assert!(!destroy(h1));
            assert!(with_mut(h1, |d| d.sample_rate()).is_none());
            assert!(!destroy(0));
            assert!(!destroy(-99));
            assert!(with_mut(h2, |d| d.sample_rate()).is_some());
            assert!(destroy(h2));
        }
    }
}

#[cfg(target_os = "android")]
mod jni_android {
    use core::ffi::{CStr, c_char, c_void};
    use core::ptr;

    // Exact NDK 29 jni.h JNINativeInterface vtable indices (verified against jni.h):
    //   17  = ExceptionClear
    //   171 = GetArrayLength
    //   176 = NewByteArray
    //   181 = NewFloatArray
    //   200 = GetByteArrayRegion
    //   205 = GetFloatArrayRegion
    //   208 = SetByteArrayRegion
    //   213 = SetFloatArrayRegion
    //   228 = ExceptionCheck
    pub type JNIEnv = *const *const *const c_void;
    pub type JObject = *mut c_void;
    pub type JFloatArray = *mut c_void;
    pub type JByteArray = *mut c_void;

    #[inline]
    fn guard_ffi<T, F: FnOnce() -> T>(fallback: T, f: F) -> T {
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(fallback)
    }

    #[repr(C)]
    struct AndroidBitmapInfo {
        width: u32,
        height: u32,
        stride: u32,
        format: i32, // ANDROID_BITMAP_FORMAT_RGBA_8888 = 1
        flags: u32,
    }

    #[link(name = "jnigraphics")]
    unsafe extern "C" {
        fn AndroidBitmap_getInfo(env: JNIEnv, bitmap: JObject, info: *mut AndroidBitmapInfo) -> i32;
        fn AndroidBitmap_lockPixels(env: JNIEnv, bitmap: JObject, addr: *mut *mut c_void) -> i32;
        fn AndroidBitmap_unlockPixels(env: JNIEnv, bitmap: JObject) -> i32;
    }

    #[link(name = "neuralnetworks")]
    unsafe extern "C" {
        fn ANeuralNetworks_getDeviceCount(num_devices: *mut u32) -> i32;
        fn ANeuralNetworks_getDevice(dev_index: u32, device: *mut *const c_void) -> i32;
        fn ANeuralNetworksDevice_getName(device: *const c_void, name: *mut *const c_char) -> i32;
        fn ANeuralNetworksDevice_getType(device: *const c_void, kind: *mut i32) -> i32;
    }

    unsafe fn fn_at(env: JNIEnv, idx: usize) -> *const c_void {
        unsafe { *(*env).add(idx) }
    }

    unsafe fn exception_check(env: JNIEnv) -> bool {
        if env.is_null() {
            return true;
        }
        type F = unsafe extern "system" fn(JNIEnv) -> u8;
        let f: F = unsafe { core::mem::transmute(fn_at(env, 228)) };
        unsafe { f(env) != 0 }
    }

    unsafe fn exception_clear(env: JNIEnv) {
        if env.is_null() {
            return;
        }
        type F = unsafe extern "system" fn(JNIEnv);
        let f: F = unsafe { core::mem::transmute(fn_at(env, 17)) };
        unsafe { f(env) }
    }

    unsafe fn clear_if_exception(env: JNIEnv) -> bool {
        if unsafe { exception_check(env) } {
            unsafe { exception_clear(env) };
            true
        } else {
            false
        }
    }

    unsafe fn get_array_length(env: JNIEnv, arr: *mut c_void) -> i32 {
        if env.is_null() || arr.is_null() {
            return 0;
        }
        type F = unsafe extern "system" fn(JNIEnv, *mut c_void) -> i32;
        let f: F = unsafe { core::mem::transmute(fn_at(env, 171)) };
        let len = unsafe { f(env, arr) };
        if unsafe { clear_if_exception(env) } { 0 } else { len }
    }

    unsafe fn new_byte_array(env: JNIEnv, len: i32) -> JByteArray {
        if env.is_null() || len < 0 {
            return ptr::null_mut();
        }
        type F = unsafe extern "system" fn(JNIEnv, i32) -> JByteArray;
        let f: F = unsafe { core::mem::transmute(fn_at(env, 176)) };
        let out = unsafe { f(env, len) };
        if unsafe { clear_if_exception(env) } { ptr::null_mut() } else { out }
    }

    unsafe fn new_float_array(env: JNIEnv, len: i32) -> JFloatArray {
        if env.is_null() || len < 0 {
            return ptr::null_mut();
        }
        type F = unsafe extern "system" fn(JNIEnv, i32) -> JFloatArray;
        let f: F = unsafe { core::mem::transmute(fn_at(env, 181)) };
        let out = unsafe { f(env, len) };
        if unsafe { clear_if_exception(env) } { ptr::null_mut() } else { out }
    }

    unsafe fn get_byte_region(env: JNIEnv, arr: JByteArray, start: i32, len: i32, buf: *mut u8) -> bool {
        if env.is_null() || arr.is_null() || buf.is_null() || len < 0 {
            return false;
        }
        type F = unsafe extern "system" fn(JNIEnv, JByteArray, i32, i32, *mut u8);
        let f: F = unsafe { core::mem::transmute(fn_at(env, 200)) };
        unsafe { f(env, arr, start, len, buf) };
        !unsafe { clear_if_exception(env) }
    }

    unsafe fn get_float_region(env: JNIEnv, arr: JFloatArray, start: i32, len: i32, buf: *mut f32) -> bool {
        if env.is_null() || arr.is_null() || buf.is_null() || len < 0 {
            return false;
        }
        type F = unsafe extern "system" fn(JNIEnv, JFloatArray, i32, i32, *mut f32);
        let f: F = unsafe { core::mem::transmute(fn_at(env, 205)) };
        unsafe { f(env, arr, start, len, buf) };
        !unsafe { clear_if_exception(env) }
    }

    unsafe fn set_byte_region(env: JNIEnv, arr: JByteArray, start: i32, len: i32, buf: *const u8) -> bool {
        if env.is_null() || arr.is_null() || buf.is_null() || len < 0 {
            return false;
        }
        type F = unsafe extern "system" fn(JNIEnv, JByteArray, i32, i32, *const u8);
        let f: F = unsafe { core::mem::transmute(fn_at(env, 208)) };
        unsafe { f(env, arr, start, len, buf) };
        !unsafe { clear_if_exception(env) }
    }

    unsafe fn set_float_region(env: JNIEnv, arr: JFloatArray, start: i32, len: i32, buf: *const f32) -> bool {
        if env.is_null() || arr.is_null() || buf.is_null() || len < 0 {
            return false;
        }
        type F = unsafe extern "system" fn(JNIEnv, JFloatArray, i32, i32, *const f32);
        let f: F = unsafe { core::mem::transmute(fn_at(env, 213)) };
        unsafe { f(env, arr, start, len, buf) };
        !unsafe { clear_if_exception(env) }
    }

    unsafe fn make_float_array(env: JNIEnv, data: &[f32]) -> JFloatArray {
        let out = unsafe { new_float_array(env, data.len() as i32) };
        if out.is_null() {
            return ptr::null_mut();
        }
        if !data.is_empty() && !unsafe { set_float_region(env, out, 0, data.len() as i32, data.as_ptr()) } {
            return ptr::null_mut();
        }
        out
    }

    unsafe fn make_byte_array(env: JNIEnv, data: &[u8]) -> JByteArray {
        let out = unsafe { new_byte_array(env, data.len() as i32) };
        if out.is_null() {
            return ptr::null_mut();
        }
        if !data.is_empty() && !unsafe { set_byte_region(env, out, 0, data.len() as i32, data.as_ptr()) } {
            return ptr::null_mut();
        }
        out
    }

    unsafe fn read_raw_bytes(env: JNIEnv, arr: JByteArray, max_len: usize) -> Option<Vec<u8>> {
        if env.is_null() || arr.is_null() {
            return None;
        }
        let len = unsafe { get_array_length(env, arr) };
        if len <= 0 || (len as usize) > max_len {
            return None;
        }
        let mut buf = vec![0u8; len as usize];
        if !unsafe { get_byte_region(env, arr, 0, len, buf.as_mut_ptr()) } {
            return None;
        }
        Some(buf)
    }

    unsafe fn read_utf8_bytes(env: JNIEnv, arr: JByteArray, max_len: usize) -> Option<String> {
        if env.is_null() || arr.is_null() {
            return None;
        }
        let len = unsafe { get_array_length(env, arr) };
        if len <= 0 || (len as usize) > max_len {
            return Some(String::new());
        }
        let mut buf = vec![0u8; len as usize];
        if !unsafe { get_byte_region(env, arr, 0, len, buf.as_mut_ptr()) } {
            return None;
        }
        Some(String::from_utf8_lossy(&buf).into_owned())
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeVersion(
        _env: JNIEnv,
        _cls: JObject,
    ) -> i32 {
        600 // Sol-Next v9.3.0 Extreme Hardware Compute Kernel v6.00 (ARM64 NEON/DotProd/I8MM/SVE2 ASM + Vulkan 1.1 Compute + NNAPI/QNN NPU)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeFilterOneEuro(
        env: JNIEnv,
        _cls: JObject,
        points: JFloatArray,
        dt: f32,
        min_cutoff: f32,
        beta: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || points.is_null() {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, points) };
            if len < 2 || len % 2 != 0 || len > 4096 {
                return ptr::null_mut();
            }
            let mut buf = vec![0f32; len as usize];
            if !unsafe { get_float_region(env, points, 0, len, buf.as_mut_ptr()) } {
                return ptr::null_mut();
            }
            crate::one_euro::filter_trajectory_2d(&mut buf, dt, min_cutoff, beta);
            unsafe { make_float_array(env, &buf) }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativePredictLead(
        env: JNIEnv,
        _cls: JObject,
        samples: JFloatArray,
        lead_ms: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || samples.is_null() {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, samples) };
            if len < 3 || len % 3 != 0 || len > 3000 {
                return ptr::null_mut();
            }
            let mut buf = vec![0f32; len as usize];
            if !unsafe { get_float_region(env, samples, 0, len, buf.as_mut_ptr()) } {
                return ptr::null_mut();
            }
            let r = crate::kalman::predict_lead_2nd_order(&buf, lead_ms);
            unsafe { make_float_array(env, &[r.lead_x, r.lead_y, r.vx, r.vy, r.ax, r.ay]) }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeSimulateHex(
        env: JNIEnv,
        _cls: JObject,
        carry_role: i32,
        enemy_type: i32,
        item_flags: i32,
        sims: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let out = crate::sim_world::simulate_hex_positioning(
                carry_role.max(0) as u32,
                enemy_type.max(0) as u32,
                item_flags.max(0) as u32,
                sims.clamp(8, 60) as u32,
            );
            unsafe { make_float_array(env, &out) }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeHumanSwipe(
        env: JNIEnv,
        _cls: JObject,
        x1: f32,
        y1: f32,
        x2: f32,
        y2: f32,
        steps: i32,
        arc_ratio: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let pts = crate::rtc::generate_human_swipe(x1, y1, x2, y2, steps.clamp(4, 48) as usize, arc_ratio);
            unsafe { make_float_array(env, &pts) }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeHumanSwipeBounded(
        env: JNIEnv,
        _cls: JObject,
        x1: f32,
        y1: f32,
        x2: f32,
        y2: f32,
        max_x: f32,
        max_y: f32,
        steps: i32,
        arc_ratio: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let pts = crate::rtc::generate_human_swipe_bounded(
                x1,
                y1,
                x2,
                y2,
                max_x,
                max_y,
                steps.clamp(4, 48) as usize,
                arc_ratio,
            );
            unsafe { make_float_array(env, &pts) }
        })
    }

    /// 4-phase precision drag trajectory (`[x, y, time_ms, ...]`): hold -> breakaway -> minimum-jerk -> zero-velocity settle.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativePrecisionDrag(
        env: JNIEnv,
        _cls: JObject,
        x1: f32,
        y1: f32,
        x2: f32,
        y2: f32,
        max_x: f32,
        max_y: f32,
        hold_ms: i32,
        move_ms: i32,
        settle_ms: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let pts = crate::rtc::generate_precision_drag(
                x1,
                y1,
                x2,
                y2,
                max_x,
                max_y,
                hold_ms.max(0) as u32,
                move_ms.max(120) as u32,
                settle_ms.max(50) as u32,
            );
            unsafe { make_float_array(env, &pts) }
        })
    }

    /// Stationary keepalive long-press trajectory (`[x, y, time_ms, ...]`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativePrecisionLongPress(
        env: JNIEnv,
        _cls: JObject,
        x: f32,
        y: f32,
        max_x: f32,
        max_y: f32,
        duration_ms: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let pts = crate::rtc::generate_precision_long_press(
                x,
                y,
                max_x,
                max_y,
                duration_ms.clamp(300, 5_000) as u32,
            );
            unsafe { make_float_array(env, &pts) }
        })
    }

    /// True Zero-Copy 1ms Set-of-Mark Coordinate Grid Overlay directly onto an RGBA8888 AndroidBitmap.
    /// Returns 1 on success, 0 on failure.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeOverlayCoordGrid(
        env: JNIEnv,
        _cls: JObject,
        bitmap: JObject,
    ) -> i32 {
        guard_ffi(0, || {
            if env.is_null() || bitmap.is_null() {
                return 0;
            }
            let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } != 0 || info.format != 1 {
                return 0;
            }
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } != 0 || pixels_ptr.is_null() {
                return 0;
            }
            let total = (info.stride as usize).saturating_mul(info.height as usize);
            let bytes = unsafe { core::slice::from_raw_parts_mut(pixels_ptr as *mut u8, total) };
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::hardware_frame::overlay_coord_grid_rgba(
                    bytes,
                    info.width as usize,
                    info.height as usize,
                    info.stride as usize,
                );
            }));
            unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            1
        })
    }

    /// True Zero-Copy `<1ms` Set-of-Mark Auto-Numbered Bounding Boxes (`[1]..[N]`) on RGBA8888 AndroidBitmap.
    /// `packed_boxes` contains 5 floats per box: `[id, leftNorm, topNorm, rightNorm, bottomNorm]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeOverlaySomBoxes(
        env: JNIEnv,
        _cls: JObject,
        bitmap: JObject,
        packed_boxes: JFloatArray,
    ) -> i32 {
        guard_ffi(0, || {
            if env.is_null() || bitmap.is_null() || packed_boxes.is_null() {
                return 0;
            }
            let len = unsafe { get_array_length(env, packed_boxes) };
            if len < 5 {
                return 0;
            }
            let clamped_len = (len as usize).min(48 * 5);
            let mut boxes = vec![0.0f32; clamped_len];
            if !unsafe { get_float_region(env, packed_boxes, 0, clamped_len as i32, boxes.as_mut_ptr()) } {
                return 0;
            }

            let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } != 0 || info.format != 1 {
                return 0;
            }
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } != 0 || pixels_ptr.is_null() {
                return 0;
            }
            let total = (info.stride as usize).saturating_mul(info.height as usize);
            let bytes = unsafe { core::slice::from_raw_parts_mut(pixels_ptr as *mut u8, total) };
            let drawn = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::hardware_frame::overlay_som_boxes_rgba(
                    bytes,
                    info.width as usize,
                    info.height as usize,
                    info.stride as usize,
                    &boxes,
                )
            }))
            .unwrap_or(0);
            unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            drawn as i32
        })
    }

    /// True Zero-Copy AndroidBitmap pixel lock directly in Rust (0 ByteArray copies, 0 GC!).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeBitmap(
        env: JNIEnv,
        _cls: JObject,
        bitmap: JObject,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || bitmap.is_null() {
                return ptr::null_mut();
            }
            let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } != 0 || info.format != 1 {
                return ptr::null_mut();
            }
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } != 0 || pixels_ptr.is_null() {
                return ptr::null_mut();
            }
            let total = (info.stride as usize).saturating_mul(info.height as usize);
            let bytes = unsafe { core::slice::from_raw_parts(pixels_ptr as *const u8, total) };
            let m = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::hardware_frame::analyze_rgba_stride(
                    bytes,
                    info.width as usize,
                    info.height as usize,
                    info.stride as usize,
                )
            }))
            .ok();
            unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            let Some(m) = m else {
                return ptr::null_mut();
            };
            unsafe {
                make_float_array(
                    env,
                    &[
                        m.mean_luma,
                        m.edge_energy,
                        (m.signature & 0xFFFF_FFFF) as f32,
                        ((m.signature >> 32) & 0xFFFF_FFFF) as f32,
                        info.width as f32,
                        info.height as f32,
                    ],
                )
            }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeRgba(
        env: JNIEnv,
        _cls: JObject,
        rgba: JByteArray,
        width: i32,
        height: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || rgba.is_null() || width <= 0 || height <= 0 {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, rgba) };
            let need = (width as usize).saturating_mul(height as usize).saturating_mul(4);
            if len <= 0 || (len as usize) < need || need > 16 * 1024 * 1024 {
                return ptr::null_mut();
            }
            let mut buf = vec![0u8; need];
            if !unsafe { get_byte_region(env, rgba, 0, need as i32, buf.as_mut_ptr()) } {
                return ptr::null_mut();
            }
            let m = crate::hardware_frame::analyze_rgba_stride(&buf, width as usize, height as usize, width as usize * 4);
            unsafe {
                make_float_array(
                    env,
                    &[m.mean_luma, m.edge_energy, (m.signature & 0xFFFF_FFFF) as f32, ((m.signature >> 32) & 0xFFFF_FFFF) as f32],
                )
            }
        })
    }

    /// Steps the 7-lobe 112-neuron biological Izhikevich SNN connectome (`spiking_neural_networks 0.24.0`).
    /// Returns 16 floats: [0..6]=7 lobe rates, [7]=spikes, [8]=GABA veto, [9]=BG Go/NoGo,
    /// [10]=dopamine, [11]=mean plastic weight, [12]=LTP, [13]=LTD, [14]=vitality, [15]=coherence.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeSnnStep(
        env: JNIEnv,
        _cls: JObject,
        sensory6: JFloatArray,
        steps: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let mut buf = [0.0f32; 8];
            let mut count = 0usize;
            if !env.is_null() && !sensory6.is_null() {
                let len = unsafe { get_array_length(env, sensory6) };
                if len > 0 {
                    let take_n = (len as usize).min(buf.len());
                    if unsafe { get_float_region(env, sensory6, 0, take_n as i32, buf.as_mut_ptr()) } {
                        count = take_n;
                    }
                }
            }
            let out = crate::snn_brain::step_global(&buf[..count], steps.clamp(4, 64) as usize);
            unsafe { make_float_array(env, &out) }
        })
    }

    /// Delivers biological Dopamine R-STDP reward (`-1..+1`) to plastic connectome synapses.
    /// Returns 4 floats: [dopamine, meanPlasticWeight, ltpCount, ltdCount].
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeSnnReward(
        env: JNIEnv,
        _cls: JObject,
        reward: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let out = crate::snn_brain::reward_global(reward);
            unsafe { make_float_array(env, &out) }
        })
    }

    /// Resets the global 112-neuron biological SNN connectome back to resting state.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeSnnReset(
        _env: JNIEnv,
        _cls: JObject,
    ) {
        guard_ffi((), || crate::snn_brain::reset_global());
    }

    /// UTF-8 fuzzy selector drift similarity (`0.0..=1.0`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeFuzzyScore(
        env: JNIEnv,
        _cls: JObject,
        a: JByteArray,
        b: JByteArray,
    ) -> f32 {
        guard_ffi(0.0, || {
            let sa = unsafe { read_utf8_bytes(env, a, 16 * 1024) }.unwrap_or_default();
            let sb = unsafe { read_utf8_bytes(env, b, 16 * 1024) }.unwrap_or_default();
            crate::cognition_kernel::fuzzy_selector_similarity(&sa, &sb)
        })
    }

    /// Causal risk classifier on UTF-8 text: `0=SAFE, 1=CAUTION, 2=HIGH_RISK, 3=DISMISS`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeClassifyRisk(
        env: JNIEnv,
        _cls: JObject,
        text_utf8: JByteArray,
    ) -> i32 {
        guard_ffi(0, || {
            let text = unsafe { read_utf8_bytes(env, text_utf8, 32 * 1024) }.unwrap_or_default();
            crate::cognition_kernel::classify_risk_text(&text)
        })
    }

    /// Enumerates Android NNAPI hardware accelerator device names (UTF-8 `\n`-delimited bytes).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeNnapiDevices(
        env: JNIEnv,
        _cls: JObject,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            let mut names = Vec::new();
            unsafe {
                let mut count = 0u32;
                if ANeuralNetworks_getDeviceCount(&mut count) == 0 {
                    for i in 0..count {
                        let mut device = ptr::null();
                        let mut kind = 0i32;
                        let mut name = ptr::null();
                        if ANeuralNetworks_getDevice(i, &mut device) == 0
                            && !device.is_null()
                            && ANeuralNetworksDevice_getType(device, &mut kind) == 0
                            && kind == 4 // ANEURALNETWORKS_DEVICE_ACCELERATOR
                            && ANeuralNetworksDevice_getName(device, &mut name) == 0
                            && !name.is_null()
                            && let Ok(s) = CStr::from_ptr(name).to_str()
                        {
                            names.push(s);
                        }
                    }
                }
            }
            let joined = names.join("\n");
            unsafe { make_byte_array(env, joined.as_bytes()) }
        })
    }

    /// Ultra-compact Rust UI tree pruner: strips layout containers/invisible/passwords & assigns `[1], [2]` indices.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativePruneUiTree(
        env: JNIEnv,
        _cls: JObject,
        raw_tsv_utf8: JByteArray,
        max_nodes: i32,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            let raw = unsafe { read_utf8_bytes(env, raw_tsv_utf8, 256 * 1024) }.unwrap_or_default();
            let out = crate::ui_pruner::prune_ui_nodes_tsv(&raw, max_nodes.clamp(8, 80) as usize);
            unsafe { make_byte_array(env, out.as_bytes()) }
        })
    }

    /// Streaming SSE incremental JSON batch-step extractor (returns completed step objects separated by `\n`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeExtractStreamSteps(
        env: JNIEnv,
        _cls: JObject,
        partial_json_utf8: JByteArray,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            let partial = unsafe { read_utf8_bytes(env, partial_json_utf8, 128 * 1024) }.unwrap_or_default();
            let out = crate::stream_parser::extract_completed_steps_newline(&partial);
            unsafe { make_byte_array(env, out.as_bytes()) }
        })
    }

    /// Sub-millisecond on-device BM25 + Bigram + Synonym System-0 semantic router.
    /// Returns 3 floats: `[best_index (or -1), confidence (0..1), elapsed_us]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeRouteSystem0(
        env: JNIEnv,
        _cls: JObject,
        query_utf8: JByteArray,
        candidates_utf8: JByteArray,
        min_score: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let query = unsafe { read_utf8_bytes(env, query_utf8, 8 * 1024) }.unwrap_or_default();
            let candidates = unsafe { read_utf8_bytes(env, candidates_utf8, 128 * 1024) }.unwrap_or_default();
            let decision = crate::semantic_router::route_system0_intent(&query, &candidates, min_score.clamp(0.1, 0.99));
            unsafe {
                make_float_array(
                    env,
                    &[decision.best_index as f32, decision.confidence, decision.elapsed_us as f32],
                )
            }
        })
    }

    /// Zero-copy `<0.3ms` active non-black viewport detector (`[vpL, vpT, vpR, vpB]` in `0..999`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeDetectActiveViewport(
        env: JNIEnv,
        _cls: JObject,
        bitmap: JObject,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || bitmap.is_null() {
                return ptr::null_mut();
            }
            let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } != 0 || info.format != 1 {
                return ptr::null_mut();
            }
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } != 0 || pixels_ptr.is_null() {
                return ptr::null_mut();
            }
            let total = (info.stride as usize).saturating_mul(info.height as usize);
            let bytes = unsafe { core::slice::from_raw_parts(pixels_ptr as *const u8, total) };
            let vp = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::visual_servo::detect_active_viewport_rgba(
                    bytes,
                    info.width as usize,
                    info.height as usize,
                    info.stride as usize,
                )
            }))
            .ok();
            unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            let Some(vp) = vp else {
                return ptr::null_mut();
            };
            unsafe { make_float_array(env, &vp) }
        })
    }

    /// Zero-copy `<1.5ms` real-time visual-motor servo frame analyzer (2-frame temporal motion +
    /// non-tree foreground entity saliency + red damage flash + horizon pitch stabilizer).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeServoFrame(
        env: JNIEnv,
        _cls: JObject,
        cur_bitmap: JObject,
        prev_bitmap: JObject,
        vp_l: f32,
        vp_t: f32,
        vp_r: f32,
        vp_b: f32,
        cue_mode: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || cur_bitmap.is_null() {
                return ptr::null_mut();
            }
            let mut cur_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, cur_bitmap, &mut cur_info) } != 0 || cur_info.format != 1 {
                return ptr::null_mut();
            }
            let mut cur_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, cur_bitmap, &mut cur_ptr) } != 0 || cur_ptr.is_null() {
                return ptr::null_mut();
            }
            let cur_total = (cur_info.stride as usize).saturating_mul(cur_info.height as usize);
            let cur_bytes = unsafe { core::slice::from_raw_parts(cur_ptr as *const u8, cur_total) };

            let mut prev_locked = false;
            let mut prev_ptr: *mut c_void = ptr::null_mut();
            let mut prev_slice: Option<&[u8]> = None;
            if !prev_bitmap.is_null() {
                let mut prev_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
                if unsafe { AndroidBitmap_getInfo(env, prev_bitmap, &mut prev_info) } == 0
                    && prev_info.format == 1
                    && prev_info.width == cur_info.width
                    && prev_info.height == cur_info.height
                    && prev_info.stride == cur_info.stride
                    && unsafe { AndroidBitmap_lockPixels(env, prev_bitmap, &mut prev_ptr) } == 0
                    && !prev_ptr.is_null()
                {
                    prev_locked = true;
                    let prev_total = (prev_info.stride as usize).saturating_mul(prev_info.height as usize);
                    prev_slice = Some(unsafe { core::slice::from_raw_parts(prev_ptr as *const u8, prev_total) });
                }
            }

            let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::visual_servo::analyze_servo_frame_rgba(
                    cur_bytes,
                    prev_slice,
                    cur_info.width as usize,
                    cur_info.height as usize,
                    cur_info.stride as usize,
                    vp_l,
                    vp_t,
                    vp_r,
                    vp_b,
                    cue_mode,
                )
            }))
            .ok();

            if prev_locked {
                unsafe { AndroidBitmap_unlockPixels(env, prev_bitmap) };
            }
            unsafe { AndroidBitmap_unlockPixels(env, cur_bitmap) };
            let Some(res) = res else {
                return ptr::null_mut();
            };
            unsafe { make_float_array(env, &res.to_array()) }
        })
    }

    /// Zero-copy `<0.3ms` 1D horizontal horizon-profile cross-correlation for self-calibrating
    /// 3D camera yaw drag sign & sensitivity across any FPS/3D game.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeMeasureHorizontalShift(
        env: JNIEnv,
        _cls: JObject,
        before_bitmap: JObject,
        after_bitmap: JObject,
        vp_l: f32,
        vp_t: f32,
        vp_r: f32,
        vp_b: f32,
    ) -> f32 {
        guard_ffi(0.0, || {
            if env.is_null() || before_bitmap.is_null() || after_bitmap.is_null() {
                return 0.0;
            }
            let mut info_a = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            let mut info_b = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, before_bitmap, &mut info_a) } != 0
                || unsafe { AndroidBitmap_getInfo(env, after_bitmap, &mut info_b) } != 0
                || info_a.format != 1
                || info_b.format != 1
                || info_a.width != info_b.width
                || info_a.height != info_b.height
                || info_a.stride != info_b.stride
            {
                return 0.0;
            }
            let mut ptr_a: *mut c_void = ptr::null_mut();
            let mut ptr_b: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, before_bitmap, &mut ptr_a) } != 0 || ptr_a.is_null() {
                return 0.0;
            }
            if unsafe { AndroidBitmap_lockPixels(env, after_bitmap, &mut ptr_b) } != 0 || ptr_b.is_null() {
                unsafe { AndroidBitmap_unlockPixels(env, before_bitmap) };
                return 0.0;
            }
            let total = (info_a.stride as usize).saturating_mul(info_a.height as usize);
            let bytes_a = unsafe { core::slice::from_raw_parts(ptr_a as *const u8, total) };
            let bytes_b = unsafe { core::slice::from_raw_parts(ptr_b as *const u8, total) };
            let shift = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::visual_servo::measure_horizontal_shift_rgba(
                    bytes_a,
                    bytes_b,
                    info_a.width as usize,
                    info_a.height as usize,
                    info_a.stride as usize,
                    vp_l,
                    vp_t,
                    vp_r,
                    vp_b,
                )
            }))
            .unwrap_or(0.0);
            unsafe { AndroidBitmap_unlockPixels(env, after_bitmap) };
            unsafe { AndroidBitmap_unlockPixels(env, before_bitmap) };
            shift
        })
    }

    /// True 30–60Hz synchronous "see-while-acting" ego-motion-compensated visual servo analyzer (`<1.3ms`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeSyncServoFrame(
        env: JNIEnv,
        _cls: JObject,
        cur_bitmap: JObject,
        prev_bitmap: JObject,
        vp_l: f32,
        vp_t: f32,
        vp_r: f32,
        vp_b: f32,
        cue_mode: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || cur_bitmap.is_null() {
                return ptr::null_mut();
            }
            let mut cur_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, cur_bitmap, &mut cur_info) } != 0 || cur_info.format != 1 {
                return ptr::null_mut();
            }
            let mut cur_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, cur_bitmap, &mut cur_ptr) } != 0 || cur_ptr.is_null() {
                return ptr::null_mut();
            }
            let cur_total = (cur_info.stride as usize).saturating_mul(cur_info.height as usize);
            let cur_bytes = unsafe { core::slice::from_raw_parts(cur_ptr as *const u8, cur_total) };

            let mut prev_locked = false;
            let mut prev_ptr: *mut c_void = ptr::null_mut();
            let mut prev_slice: Option<&[u8]> = None;
            if !prev_bitmap.is_null() {
                let mut prev_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
                if unsafe { AndroidBitmap_getInfo(env, prev_bitmap, &mut prev_info) } == 0
                    && prev_info.format == 1
                    && prev_info.width == cur_info.width
                    && prev_info.height == cur_info.height
                    && prev_info.stride == cur_info.stride
                    && unsafe { AndroidBitmap_lockPixels(env, prev_bitmap, &mut prev_ptr) } == 0
                    && !prev_ptr.is_null()
                {
                    prev_locked = true;
                    let prev_total = (prev_info.stride as usize).saturating_mul(prev_info.height as usize);
                    prev_slice = Some(unsafe { core::slice::from_raw_parts(prev_ptr as *const u8, prev_total) });
                }
            }

            let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::visual_servo::analyze_sync_frame_rgba(
                    cur_bytes,
                    prev_slice,
                    cur_info.width as usize,
                    cur_info.height as usize,
                    cur_info.stride as usize,
                    vp_l,
                    vp_t,
                    vp_r,
                    vp_b,
                    cue_mode,
                )
            }))
            .ok();

            if prev_locked {
                unsafe { AndroidBitmap_unlockPixels(env, prev_bitmap) };
            }
            unsafe { AndroidBitmap_unlockPixels(env, cur_bitmap) };
            let Some(res) = res else {
                return ptr::null_mut();
            };
            unsafe { make_float_array(env, &res.to_array()) }
        })
    }

    /// Creates a stateful FSD End-to-End Unified Single-Nerve (`Photons-In -> Controls-Out`) instance.
    /// `cfg` packs 19–20 floats: `[vpL, vpT, vpR, vpB, joyX, joyY, joyRx, joyRy, aimMinX, aimMaxX, aimMinY, aimMaxY, jumpX, jumpY, fireBtnX, fireBtnY, cueMode, initYawSign, initSens, initPitchSign]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeCreateUnifiedNerve(
        env: JNIEnv,
        _cls: JObject,
        cfg_arr: JFloatArray,
    ) -> i64 {
        guard_ffi(0, || {
            if env.is_null() || cfg_arr.is_null() {
                return 0;
            }
            let len = unsafe { get_array_length(env, cfg_arr) };
            if len < 19 {
                return 0;
            }
            let mut c = [0f32; 20];
            let copy_n = len.min(20);
            if !unsafe { get_float_region(env, cfg_arr, 0, copy_n, c.as_mut_ptr()) } {
                return 0;
            }
            let cfg = crate::unified_nerve::NerveConfig {
                vp_l: c[0],
                vp_t: c[1],
                vp_r: c[2],
                vp_b: c[3],
                joy_x: c[4],
                joy_y: c[5],
                joy_rx: c[6],
                joy_ry: c[7],
                aim_min_x: c[8],
                aim_max_x: c[9],
                aim_min_y: c[10],
                aim_max_y: c[11],
                jump_x: c[12],
                jump_y: c[13],
                fire_btn_x: c[14],
                fire_btn_y: c[15],
                cue_mode: c[16] as i32,
                init_yaw_sign: c[17],
                init_sens: c[18],
                init_pitch_sign: if copy_n >= 20 { c[19] } else { 0.0 },
            };
            crate::nerve_handles::create(cfg)
        })
    }

    /// Zero-GC, zero-copy `< 1.2ms` atomic See + Think + Act step for Frame N!
    /// Writes 16–17 control/telemetry floats into caller-reused `out16` (`return 1` on success).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeStepUnifiedNerve(
        env: JNIEnv,
        _cls: JObject,
        handle: i64,
        bitmap: JObject,
        same_frame: i32,
        dt_ms: f32,
        hud_flags: i32,
        ext_pulse_x: f32,
        ext_pulse_y: f32,
        out16: JFloatArray,
    ) -> i32 {
        guard_ffi(0, || {
            if env.is_null() || handle <= 0 || out16.is_null() {
                return 0;
            }
            let out_cap = unsafe { get_array_length(env, out16) };
            if out_cap < 16 {
                return 0;
            }

            let mut locked = false;
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            let mut width = 0usize;
            let mut height = 0usize;
            let mut stride = 0usize;
            let mut slice_opt: Option<&[u8]> = None;

            if same_frame == 0 && !bitmap.is_null() {
                let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
                if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } == 0
                    && info.format == 1
                    && unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } == 0
                    && !pixels_ptr.is_null()
                {
                    locked = true;
                    width = info.width as usize;
                    height = info.height as usize;
                    stride = info.stride as usize;
                    let total = stride.saturating_mul(height);
                    slice_opt = Some(unsafe { core::slice::from_raw_parts(pixels_ptr as *const u8, total) });
                }
            }

            let step_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::nerve_handles::with_mut(handle, |nerve| {
                    nerve.step_frame_rgba(
                        slice_opt,
                        width,
                        height,
                        stride,
                        same_frame != 0,
                        dt_ms,
                        hud_flags,
                        ext_pulse_x,
                        ext_pulse_y,
                    )
                })
            }))
            .ok()
            .flatten();

            if locked {
                unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            }
            let Some(res) = step_res else {
                return 0;
            };
            let arr = res.to_array();
            let out_len = out_cap.min(arr.len() as i32);
            if unsafe { set_float_region(env, out16, 0, out_len, arr.as_ptr()) } {
                1
            } else {
                0
            }
        })
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeUpdateUnifiedNerveButtons(
        _env: JNIEnv,
        _cls: JObject,
        handle: i64,
        jump_x: f32,
        jump_y: f32,
    ) {
        guard_ffi((), || {
            let _ = crate::nerve_handles::with_mut(handle, |nerve| {
                nerve.update_buttons(jump_x, jump_y);
            });
        });
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeDestroyUnifiedNerve(
        _env: JNIEnv,
        _cls: JObject,
        handle: i64,
    ) {
        guard_ffi((), || {
            let _ = crate::nerve_handles::destroy(handle);
        });
    }

    /// Sol-Next 7.0 Rust v5.00: `< 25 µs` FSD Action-Chunk Prefire Gate.
    /// Returns `[allow_prefire (0/1), confidence (0..1), recommended_settle_ms]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeEvalFsdActionChunk(
        env: JNIEnv,
        _cls: JObject,
        kind: i32,
        prior_verified: i32,
        drift_streak: i32,
        frame_entropy: f32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let dec = crate::fsd_neural_planner::evaluate_action_chunk(
                kind,
                prior_verified != 0,
                drift_streak,
                frame_entropy,
            );
            unsafe {
                make_float_array(
                    env,
                    &[
                        if dec.allow_prefire { 1.0 } else { 0.0 },
                        dec.confidence,
                        dec.recommended_settle_ms as f32,
                    ],
                )
            }
        })
    }

    /// Sol-Next 7.0 Rust v5.00: `< 1 µs` aspect-adaptive game HUD/4×7 hex coordinate projector.
    /// Returns `[x_norm, y_norm]` in `0..999`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeProjectGameCoord(
        env: JNIEnv,
        _cls: JObject,
        vp_l: f32,
        vp_t: f32,
        vp_r: f32,
        vp_b: f32,
        aspect_ratio: f32,
        zone: i32,
        index_a: i32,
        index_b: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let (nx, ny) = crate::fsd_neural_planner::project_game_coord(
                vp_l,
                vp_t,
                vp_r,
                vp_b,
                aspect_ratio,
                zone,
                index_a,
                index_b,
            );
            unsafe { make_float_array(env, &[nx as f32, ny as f32]) }
        })
    }

    /// Sol-Next 7.0 Rust v5.00: Online Test-Time Adaptation (TTA) feedback for SwiGLU Action-Chunk Policy.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeFeedbackFsdActionChunk(
        _env: JNIEnv,
        _cls: JObject,
        verified: i32,
        latency_ms: f32,
    ) {
        guard_ffi((), || {
            crate::fsd_neural_planner::feedback_action_chunk(verified != 0, latency_ms);
        });
    }

    /// Sol-Next 7.0 Rust v5.00: Zero-Copy `< 0.25 ms` Tesla FSD 16×9 BEV Spatial-Temporal Occupancy Grid.
    /// Returns `[motion_flux, modal_emergence, occupancy_ratio, settled (0/1), recommended_wait_ms]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeBevOccupancy(
        env: JNIEnv,
        _cls: JObject,
        bitmap: JObject,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || bitmap.is_null() {
                return ptr::null_mut();
            }
            let mut info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bitmap, &mut info) } != 0 || info.format != 1 {
                return ptr::null_mut();
            }
            let mut pixels_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bitmap, &mut pixels_ptr) } != 0 || pixels_ptr.is_null() {
                return ptr::null_mut();
            }
            let total = (info.stride as usize).saturating_mul(info.height as usize);
            let bytes = unsafe { core::slice::from_raw_parts(pixels_ptr as *const u8, total) };
            let rep = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::fsd_neural_planner::analyze_bev_occupancy_rgba(
                    bytes,
                    info.width as usize,
                    info.height as usize,
                    info.stride as usize,
                )
            }))
            .ok();
            unsafe { AndroidBitmap_unlockPixels(env, bitmap) };
            let Some(rep) = rep else {
                return ptr::null_mut();
            };
            unsafe {
                make_float_array(
                    env,
                    &[
                        rep.motion_flux,
                        rep.modal_emergence,
                        rep.occupancy_ratio,
                        if rep.settled { 1.0 } else { 0.0 },
                        rep.recommended_wait_ms as f32,
                    ],
                )
            }
        })
    }

    /// Sol-Next 7.0 Rust v5.00: `< 15 µs` Tesla FSD SwiGLU Value Network for 金铲铲之战 (`JccSkillPack`).
    /// Returns `[best_action, confidence, recommended_rolls, recommended_level_clicks, all_in_urgency, econ_score]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeEvalJccFsdPolicy(
        env: JNIEnv,
        _cls: JObject,
        stage_major: i32,
        stage_minor: i32,
        level: i32,
        gold: i32,
        hp: i32,
        win_streak: i32,
        loss_streak: i32,
        pairs_count: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            let dec = crate::fsd_neural_planner::evaluate_jcc_fsd_policy(
                stage_major,
                stage_minor,
                level,
                gold,
                hp,
                win_streak,
                loss_streak,
                pairs_count,
            );
            unsafe {
                make_float_array(
                    env,
                    &[
                        dec.best_action as f32,
                        dec.confidence,
                        dec.recommended_rolls as f32,
                        dec.recommended_level_clicks as f32,
                        dec.all_in_urgency,
                        dec.econ_score,
                    ],
                )
            }
        })
    }

    /// Sol-Next v9.0.3: Returns 1 if this `libsol_kernel.so` was compiled with a sealed native vault.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeHasVault(
        _env: JNIEnv,
        _cls: JObject,
    ) -> i32 {
        guard_ffi(0, || if crate::key_vault::has_sealed_vault() { 1 } else { 0 })
    }

    /// Sol-Next v9.0.3: Unseals an encrypted credential slot from the native Rust vault after verifying
    /// procfs package identity, APK Sig Block v2/v3 signing certificate SHA-256, and anti-tamper guards.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeUnsealVaultSlot(
        env: JNIEnv,
        _cls: JObject,
        pkg_bytes: JByteArray,
        cert_sha256: JByteArray,
        is_debuggable: i32,
        slot_id: i32,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            if slot_id < 0 || slot_id > 255 {
                return ptr::null_mut();
            }
            let Some(pkg) = (unsafe { read_raw_bytes(env, pkg_bytes, 256) }) else {
                return ptr::null_mut();
            };
            let Some(mut cert) = (unsafe { read_raw_bytes(env, cert_sha256, 64) }) else {
                return ptr::null_mut();
            };
            let res = crate::key_vault::unseal_android_slot(
                &pkg,
                &cert,
                is_debuggable != 0,
                slot_id as u8,
            );
            crate::key_vault::zeroize(&mut cert);
            let Some(mut plain) = res else {
                return ptr::null_mut();
            };
            let out = unsafe { make_byte_array(env, &plain) };
            crate::key_vault::zeroize(&mut plain);
            out
        })
    }

    // ========================================================================
    // Sol-Next v9.3.0 Extreme Hardware Compute JNI Bridge (v6.00)
    // ========================================================================

    /// Probes full hardware compute capabilities (CPU ISA, Vulkan 1.1 GPU, OpenCL, NNAPI NPU, QNN HTP)
    /// and returns UTF-8 JSON bytes.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeProbeHardwareCompute(
        env: JNIEnv,
        _cls: JObject,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() {
                return ptr::null_mut();
            }
            let profile = crate::npu_accel::probe_hardware_profile();
            let json = crate::npu_accel::hardware_profile_to_json(profile);
            unsafe { make_byte_array(env, json.as_bytes()) }
        })
    }

    /// Zero-copy ROI crop + bilinear resize directly between two locked RGBA8888 AndroidBitmaps.
    /// Automatically routes to Vulkan 1.1 Compute Shader (>= 720p hardware GPU) or ARM64 NEON ASM.
    /// Returns 1 on success, 0 on failure.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeResizeCropBitmap(
        env: JNIEnv,
        _cls: JObject,
        src_bitmap: JObject,
        dst_bitmap: JObject,
        crop_l: i32,
        crop_t: i32,
        crop_r: i32,
        crop_b: i32,
    ) -> i32 {
        guard_ffi(0, || {
            if env.is_null() || src_bitmap.is_null() || dst_bitmap.is_null() {
                return 0;
            }
            let mut src_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            let mut dst_info = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, src_bitmap, &mut src_info) } != 0
                || unsafe { AndroidBitmap_getInfo(env, dst_bitmap, &mut dst_info) } != 0
                || src_info.format != 1
                || dst_info.format != 1
                || src_info.width == 0
                || src_info.height == 0
                || dst_info.width == 0
                || dst_info.height == 0
            {
                return 0;
            }

            let mut src_ptr: *mut c_void = ptr::null_mut();
            let mut dst_ptr: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, src_bitmap, &mut src_ptr) } != 0 || src_ptr.is_null() {
                return 0;
            }
            if unsafe { AndroidBitmap_lockPixels(env, dst_bitmap, &mut dst_ptr) } != 0 || dst_ptr.is_null() {
                unsafe { AndroidBitmap_unlockPixels(env, src_bitmap) };
                return 0;
            }
            if src_ptr == dst_ptr {
                unsafe {
                    AndroidBitmap_unlockPixels(env, dst_bitmap);
                    AndroidBitmap_unlockPixels(env, src_bitmap);
                }
                return 0;
            }

            let src_total = (src_info.stride as usize).saturating_mul(src_info.height as usize);
            let dst_total = (dst_info.stride as usize).saturating_mul(dst_info.height as usize);
            let src_bytes = unsafe { core::slice::from_raw_parts(src_ptr as *const u8, src_total) };
            let dst_bytes = unsafe { core::slice::from_raw_parts_mut(dst_ptr as *mut u8, dst_total) };

            let cl = crop_l.max(0) as usize;
            let ct = crop_t.max(0) as usize;
            let cr = if crop_r <= 0 { src_info.width as usize } else { crop_r as usize };
            let cb = if crop_b <= 0 { src_info.height as usize } else { crop_b as usize };

            let ok = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::hardware_frame::resize_crop_rgba_zero_copy(
                    src_bytes,
                    src_info.width as usize,
                    src_info.height as usize,
                    src_info.stride as usize,
                    cl,
                    ct,
                    cr,
                    cb,
                    dst_bytes,
                    dst_info.width as usize,
                    dst_info.height as usize,
                    dst_info.stride as usize,
                )
            }))
            .unwrap_or(false);

            unsafe {
                AndroidBitmap_unlockPixels(env, dst_bitmap);
                AndroidBitmap_unlockPixels(env, src_bitmap);
            }
            if ok { 1 } else { 0 }
        })
    }

    /// Zero-copy `< 0.15ms` full-frame RGBA8888 bitmap difference via ARM64 NEON ASM / Vulkan Compute.
    /// Returns 4 floats: `[changed_ratio (0..1), max_block_change_ratio (0..1), mean_abs_diff (0..765), changed_pixels]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeDiffBitmaps(
        env: JNIEnv,
        _cls: JObject,
        bmp_a: JObject,
        bmp_b: JObject,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || bmp_a.is_null() || bmp_b.is_null() {
                return ptr::null_mut();
            }
            let mut info_a = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            let mut info_b = AndroidBitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
            if unsafe { AndroidBitmap_getInfo(env, bmp_a, &mut info_a) } != 0
                || unsafe { AndroidBitmap_getInfo(env, bmp_b, &mut info_b) } != 0
                || info_a.format != 1
                || info_b.format != 1
                || info_a.width != info_b.width
                || info_a.height != info_b.height
                || info_a.stride != info_b.stride
                || info_a.width == 0
                || info_a.height == 0
            {
                return ptr::null_mut();
            }

            let mut ptr_a: *mut c_void = ptr::null_mut();
            let mut ptr_b: *mut c_void = ptr::null_mut();
            if unsafe { AndroidBitmap_lockPixels(env, bmp_a, &mut ptr_a) } != 0 || ptr_a.is_null() {
                return ptr::null_mut();
            }
            if unsafe { AndroidBitmap_lockPixels(env, bmp_b, &mut ptr_b) } != 0 || ptr_b.is_null() {
                unsafe { AndroidBitmap_unlockPixels(env, bmp_a) };
                return ptr::null_mut();
            }

            let total = (info_a.stride as usize).saturating_mul(info_a.height as usize);
            let bytes_a = unsafe { core::slice::from_raw_parts(ptr_a as *const u8, total) };
            let bytes_b = unsafe { core::slice::from_raw_parts(ptr_b as *const u8, total) };

            let diff = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                crate::hardware_frame::frame_diff_rgba_zero_copy(
                    bytes_a,
                    bytes_b,
                    info_a.width as usize,
                    info_a.height as usize,
                    info_a.stride as usize,
                    24,
                )
            }))
            .ok();

            unsafe {
                AndroidBitmap_unlockPixels(env, bmp_b);
                AndroidBitmap_unlockPixels(env, bmp_a);
            }
            let Some(d) = diff else {
                return ptr::null_mut();
            };
            unsafe {
                make_float_array(
                    env,
                    &[
                        d.changed_ratio,
                        d.max_block_change_ratio,
                        d.mean_abs_diff,
                        d.changed_pixels as f32,
                    ],
                )
            }
        })
    }

    /// Quantized INT8 matrix-vector multiply (`out[r] = dot(W[r], x) * scales[r]`).
    /// Automatically dispatches across SVE2 -> I8MM -> DotProd (`sdot`) -> NEON ASM -> Vulkan GPU.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeQ8Gemv(
        env: JNIEnv,
        _cls: JObject,
        weights_i8: JByteArray,
        input_i8: JByteArray,
        scales: JFloatArray,
        rows: i32,
        cols: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || weights_i8.is_null() || input_i8.is_null() || scales.is_null() {
                return ptr::null_mut();
            }
            if rows <= 0 || cols <= 0 {
                return ptr::null_mut();
            }
            let r = rows as usize;
            let c = cols as usize;
            let Some(w_need) = r.checked_mul(c) else {
                return ptr::null_mut();
            };
            if w_need > 16 * 1024 * 1024 || r > 65_536 || c > 65_536 {
                return ptr::null_mut();
            }
            let w_len = unsafe { get_array_length(env, weights_i8) };
            let x_len = unsafe { get_array_length(env, input_i8) };
            let s_len = unsafe { get_array_length(env, scales) };
            if w_len < (w_need as i32) || x_len < (c as i32) || s_len < (r as i32) {
                return ptr::null_mut();
            }

            let mut w_u8 = vec![0u8; w_need];
            let mut x_u8 = vec![0u8; c];
            let mut s_buf = vec![0.0f32; r];
            if !unsafe { get_byte_region(env, weights_i8, 0, w_need as i32, w_u8.as_mut_ptr()) }
                || !unsafe { get_byte_region(env, input_i8, 0, c as i32, x_u8.as_mut_ptr()) }
                || !unsafe { get_float_region(env, scales, 0, r as i32, s_buf.as_mut_ptr()) }
            {
                return ptr::null_mut();
            }

            let w_i8: &[i8] = unsafe { core::slice::from_raw_parts(w_u8.as_ptr() as *const i8, w_need) };
            let x_i8: &[i8] = unsafe { core::slice::from_raw_parts(x_u8.as_ptr() as *const i8, c) };
            let mut out = vec![0.0f32; r];
            crate::vulkan_compute::q8_matmul_smart(w_i8, x_i8, &s_buf, r, 1, c, &mut out);
            unsafe { make_float_array(env, &out) }
        })
    }

    /// Hand-written single-pass ARM64 NEON `fmla` FP32 cosine similarity (`[-1.0, 1.0]`).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeCosineSimF32(
        env: JNIEnv,
        _cls: JObject,
        a: JFloatArray,
        b: JFloatArray,
    ) -> f32 {
        guard_ffi(0.0, || {
            if env.is_null() || a.is_null() || b.is_null() {
                return 0.0;
            }
            let la = unsafe { get_array_length(env, a) };
            let lb = unsafe { get_array_length(env, b) };
            let n = la.min(lb);
            if n <= 0 || n > 65_536 {
                return 0.0;
            }
            let mut va = vec![0.0f32; n as usize];
            let mut vb = vec![0.0f32; n as usize];
            if !unsafe { get_float_region(env, a, 0, n, va.as_mut_ptr()) }
                || !unsafe { get_float_region(env, b, 0, n, vb.as_mut_ptr()) }
            {
                return 0.0;
            }
            crate::simd_arm64::cosine_sim_f32_simd(&va, &vb)
        })
    }

    /// Runs live on-device micro-benchmarks (Scalar vs ARM64 NEON/DotProd/I8MM ASM + Vulkan/NNAPI/QNN probe)
    /// and returns UTF-8 JSON for QA verification & telemetry.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeRunComputeBenchmark(
        env: JNIEnv,
        _cls: JObject,
    ) -> JByteArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() {
                return ptr::null_mut();
            }
            let json = crate::npu_accel::run_compute_benchmark_json();
            unsafe { make_byte_array(env, json.as_bytes()) }
        })
    }

    // ========================================================================
    // Zero-Dependency 64-bit Hi-Res Audio DSP JNI Bridge
    // ========================================================================

    /// Creates a stateful 64-bit Hi-Res Audio DSP pipeline at `sample_rate` Hz (44.1..384 kHz).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeCreateAudioDsp(
        _env: JNIEnv,
        _cls: JObject,
        sample_rate: i32,
    ) -> i64 {
        guard_ffi(0, || {
            let sr = if sample_rate <= 0 {
                48_000u32
            } else {
                (sample_rate as u32).clamp(8_000, 384_000)
            };
            crate::audio_dsp_handles::create(sr)
        })
    }

    /// Destroys a 64-bit Hi-Res Audio DSP pipeline handle safely (idempotent).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeDestroyAudioDsp(
        _env: JNIEnv,
        _cls: JObject,
        handle: i64,
    ) {
        guard_ffi((), || {
            let _ = crate::audio_dsp_handles::destroy(handle);
        });
    }

    /// Configures 10-band EQ gains, BS2B crossfeed, M/S width, balance, LUFS norm, limiter, and TPDF dither.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeConfigureAudioDsp(
        env: JNIEnv,
        _cls: JObject,
        handle: i64,
        eq_gains_db: JFloatArray,
        crossfeed: f32,
        stereo_width: f32,
        balance: f32,
        lufs_norm_enabled: i32,
        target_lufs: f32,
        limiter_enabled: i32,
        dither_bits: i32,
    ) {
        guard_ffi((), || {
            if handle <= 0 {
                return;
            }
            let mut gains = [0.0f32; 10];
            if !env.is_null() && !eq_gains_db.is_null() {
                let len = unsafe { get_array_length(env, eq_gains_db) };
                if len > 0 {
                    let take = (len as usize).min(10);
                    let _ = unsafe { get_float_region(env, eq_gains_db, 0, take as i32, gains.as_mut_ptr()) };
                }
            }
            let bits = if dither_bits <= 0 {
                0u8
            } else {
                (dither_bits.min(24)) as u8
            };
            let _ = crate::audio_dsp_handles::with_mut(handle, |dsp| {
                dsp.configure(
                    &gains,
                    crossfeed,
                    stereo_width,
                    balance,
                    lufs_norm_enabled != 0,
                    target_lufs,
                    limiter_enabled != 0,
                    bits,
                );
            });
        });
    }

    /// Processes an interleaved stereo `f32` PCM buffer in-place (`SetFloatArrayRegion` write-back,
    /// zero extra JVM PCM allocation) and returns 37 floats telemetry:
    /// `[peakL, peakR, lufsMomentary, limiterGrDb, dynamicRangeDb, ...32 spectrum bins]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeProcessAudioBlock(
        env: JNIEnv,
        _cls: JObject,
        handle: i64,
        pcm_interleaved: JFloatArray,
        frames: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || handle <= 0 || pcm_interleaved.is_null() || frames <= 0 {
                return ptr::null_mut();
            }
            let arr_len = unsafe { get_array_length(env, pcm_interleaved) };
            let Some(sample_count) = (frames as usize).checked_mul(2) else {
                return ptr::null_mut();
            };
            if sample_count == 0 || sample_count > 262_144 || arr_len < (sample_count as i32) {
                return ptr::null_mut();
            }

            let telemetry_opt = crate::audio_dsp_handles::with_mut(handle, |dsp| {
                dsp.io_scratch.resize(sample_count, 0.0);
                if !unsafe {
                    get_float_region(
                        env,
                        pcm_interleaved,
                        0,
                        sample_count as i32,
                        dsp.io_scratch.as_mut_ptr(),
                    )
                } {
                    return None;
                }
                let mut scratch = core::mem::take(&mut dsp.io_scratch);
                let tel = dsp.process_interleaved_stereo_in_place(&mut scratch[..sample_count]);
                let ok = unsafe {
                    set_float_region(
                        env,
                        pcm_interleaved,
                        0,
                        sample_count as i32,
                        scratch.as_ptr(),
                    )
                };
                dsp.io_scratch = scratch;
                if ok { Some(tel) } else { None }
            })
            .flatten();

            let Some(tel) = telemetry_opt else {
                return ptr::null_mut();
            };
            let packed = tel.to_array37();
            unsafe { make_float_array(env, &packed) }
        })
    }

    /// Computes 32 log-spaced spectrum bins (`20 Hz..20 kHz`, `0..1`) via 1024-pt Hann Radix-2 FFT.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeComputeAudioFft(
        env: JNIEnv,
        _cls: JObject,
        pcm_mono: JFloatArray,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || pcm_mono.is_null() {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, pcm_mono) };
            if len <= 0 {
                let zeros = [0.0f32; crate::hires_audio_dsp::SPECTRUM_BINS];
                return unsafe { make_float_array(env, &zeros) };
            }
            let take = (len as usize).min(crate::hires_audio_dsp::FFT_SIZE);
            let start = (len as usize) - take;
            let mut buf = vec![0.0f32; take];
            if !unsafe { get_float_region(env, pcm_mono, start as i32, take as i32, buf.as_mut_ptr()) } {
                return ptr::null_mut();
            }
            let bins = crate::hires_audio_dsp::compute_spectrum_32(&buf, 48_000);
            unsafe { make_float_array(env, &bins) }
        })
    }

    // ========================================================================
    // Zero-Dependency SenseVoice-Small ASR Acoustic Frontend + Real-Time VAD JNI
    // ========================================================================

    /// Extracts SenseVoice-Small 80-bin Kaldi Log-Mel + LFR(m=7, n=6) + optional CMVN features
    /// as a flat `[T_lfr * 560]` FP32 array ready for ONNX Runtime `[1, T_lfr, 560]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeExtractSenseVoiceLfr(
        env: JNIEnv,
        _cls: JObject,
        pcm_f32: JFloatArray,
        neg_mean_560: JFloatArray,
        inv_std_560: JFloatArray,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || pcm_f32.is_null() {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, pcm_f32) };
            if len < (crate::sensevoice_frontend::FRAME_LENGTH as i32) {
                return unsafe { make_float_array(env, &[]) };
            }
            // Cap at 5 minutes @ 16 kHz (4,800,000 samples) defensively
            let sample_count = (len as usize).min(16_000 * 300);
            let mut pcm = vec![0.0f32; sample_count];
            if !unsafe { get_float_region(env, pcm_f32, 0, sample_count as i32, pcm.as_mut_ptr()) } {
                return ptr::null_mut();
            }

            let mut nm_buf = [0.0f32; crate::sensevoice_frontend::LFR_DIM];
            let mut is_buf = [0.0f32; crate::sensevoice_frontend::LFR_DIM];
            let use_cmvn = if !neg_mean_560.is_null() && !inv_std_560.is_null() {
                let l_nm = unsafe { get_array_length(env, neg_mean_560) };
                let l_is = unsafe { get_array_length(env, inv_std_560) };
                let dim = crate::sensevoice_frontend::LFR_DIM as i32;
                l_nm == dim
                    && l_is == dim
                    && unsafe { get_float_region(env, neg_mean_560, 0, dim, nm_buf.as_mut_ptr()) }
                    && unsafe { get_float_region(env, inv_std_560, 0, dim, is_buf.as_mut_ptr()) }
            } else {
                false
            };

            let lfr = if use_cmvn {
                crate::sensevoice_frontend::extract_sensevoice_lfr_560(&pcm, Some(&nm_buf), Some(&is_buf))
            } else {
                crate::sensevoice_frontend::extract_sensevoice_lfr_560(&pcm, None, None)
            };
            unsafe { make_float_array(env, &lfr) }
        })
    }

    /// Creates a real-time adaptive Rust Acoustic VAD + Spectral-Subtraction + Barge-In instance.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeCreateAcousticVad(
        _env: JNIEnv,
        _cls: JObject,
        sample_rate: i32,
    ) -> i64 {
        guard_ffi(0, || {
            let sr = if sample_rate <= 0 {
                16_000u32
            } else {
                (sample_rate as u32).clamp(8_000, 48_000)
            };
            crate::vad_handles::create(sr)
        })
    }

    /// Destroys an Acoustic VAD handle safely (idempotent on stale/zero/negative handles).
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeDestroyAcousticVad(
        _env: JNIEnv,
        _cls: JObject,
        handle: i64,
    ) {
        guard_ffi((), || {
            let _ = crate::vad_handles::destroy(handle);
        });
    }

    /// Analyzes a mono `f32` audio frame (typically 20 ms) and returns 5 floats:
    /// `[isSpeech (0/1), rmsNorm (0..1), speechProb (0..1), bargeInTrigger (0/1), snrDb]`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_sol_next_kernel_SolNativeKernel_nativeAnalyzeVadFrame(
        env: JNIEnv,
        _cls: JObject,
        handle: i64,
        pcm_f32: JFloatArray,
        is_playback_active: i32,
    ) -> JFloatArray {
        guard_ffi(ptr::null_mut(), || {
            if env.is_null() || handle <= 0 || pcm_f32.is_null() {
                return ptr::null_mut();
            }
            let len = unsafe { get_array_length(env, pcm_f32) };
            if len <= 0 || len > 16_384 {
                return ptr::null_mut();
            }
            let sample_count = len as usize;
            let res_opt = crate::vad_handles::with_mut(handle, |vad| {
                let mut scratch = core::mem::take(&mut vad.io_scratch);
                scratch.resize(sample_count, 0.0);
                let ok = unsafe {
                    get_float_region(env, pcm_f32, 0, sample_count as i32, scratch.as_mut_ptr())
                };
                let res = if ok {
                    Some(vad.analyze_frame_f32(&scratch[..sample_count], is_playback_active != 0))
                } else {
                    None
                };
                vad.io_scratch = scratch;
                res
            })
            .flatten();

            let Some(res) = res_opt else {
                return ptr::null_mut();
            };
            let packed = res.to_array5();
            unsafe { make_float_array(env, &packed) }
        })
    }
}
