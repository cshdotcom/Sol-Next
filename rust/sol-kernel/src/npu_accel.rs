// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol-Next v9.3.0 Hardware NPU & OpenCL / Qualcomm QNN Hexagon HTP Accelerator Engine.
//!
//! 1. **Android NNAPI Hardware NPU Real Graph Execution** (`-lneuralnetworks`):
//!    - Discovers all `ANEURALNETWORKS_DEVICE_ACCELERATOR` (NPU / Hexagon HTP / APU / DSP) devices.
//!    - Compiles real `ANEURALNETWORKS_FULLY_CONNECTED` neural network layers explicitly pinned to
//!      hardware accelerator devices (`ANeuralNetworksCompilation_createForDevices` +
//!      `ANEURALNETWORKS_PREFER_SUSTAINED_SPEED` + FP16 relaxation), caches compiled graphs so
//!      repeated executions incur zero recompilation, and runs `ANeuralNetworksExecution_compute`.
//!    - Falls back seamlessly to Tier 1 ARM64 DotProd/NEON ASM when no hardware NPU is present.
//! 2. **Qualcomm QNN / Hexagon HVX (`libQnnHtp.so` / `libQnnSystem.so` / `libcdsprpc.so`) + OpenCL (`libOpenCL.so`)**:
//!    - Safely probes vendor libraries via `dlopen(..., RTLD_LAZY | RTLD_LOCAL)`, verifies QNN HTP
//!      `QnnInterface_getProviders` symbol availability, and queries live OpenCL platform/GPU device
//!      name, vendor, compute unit count, and driver version via `clGetPlatformIDs`/`clGetDeviceInfo`.
//! 3. **Unified `HardwareComputeProfile`** with zero-dependency JSON serialization for JNI telemetry.

use std::sync::OnceLock;

use crate::simd_arm64::{Arm64IsaCaps, detect_isa_caps};
use crate::vulkan_compute::{VulkanComputeInfo, probe_vulkan_info};

#[derive(Debug, Clone, Default)]
pub struct OpenClProbeInfo {
    pub available: bool,
    pub library_path: String,
    pub platform_name: String,
    pub device_name: String,
    pub vendor: String,
    pub compute_units: u32,
    pub version: String,
}

#[derive(Debug, Clone, Default)]
pub struct QualcommQnnProbeInfo {
    pub qnn_htp_available: bool,
    pub qnn_htp_path: String,
    pub qnn_htp_provider_symbol: bool,
    pub qnn_system_available: bool,
    pub qnn_system_path: String,
    pub hexagon_cdsprpc_available: bool,
    pub hexagon_cdsprpc_path: String,
}

#[derive(Debug, Clone, Default)]
pub struct NnapiProbeInfo {
    pub accelerator_devices: Vec<String>,
    pub gpu_devices: Vec<String>,
    pub cpu_devices: Vec<String>,
    pub npu_ready: bool,
    pub npu_execution_verified: bool,
    pub npu_self_test_us: u64,
}

#[derive(Debug, Clone)]
pub struct HardwareComputeProfile {
    pub kernel_version: u32,
    pub isa: Arm64IsaCaps,
    pub vulkan: VulkanComputeInfo,
    pub opencl: OpenClProbeInfo,
    pub nnapi: NnapiProbeInfo,
    pub qnn: QualcommQnnProbeInfo,
    pub active_tier_frame: &'static str,
    pub active_tier_matmul: &'static str,
    pub active_tier_neural: &'static str,
}

#[cfg(target_os = "android")]
mod android_npu {
    use super::*;
    use core::ffi::{CStr, c_char, c_int, c_void};
    use core::ptr;
    use std::collections::HashMap;
    use std::sync::Mutex;
    use std::time::Instant;

    const RTLD_LAZY: c_int = 0x00001;
    const RTLD_LOCAL: c_int = 0x00000;

    unsafe extern "C" {
        fn dlopen(filename: *const c_char, flag: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
        fn dlclose(handle: *mut c_void) -> c_int;
    }

    // Exact NDK 29 NeuralNetworksTypes.h constants
    const ANEURALNETWORKS_NO_ERROR: i32 = 0;
    const ANEURALNETWORKS_INT32: i32 = 1;
    const ANEURALNETWORKS_TENSOR_FLOAT32: i32 = 3;
    const ANEURALNETWORKS_FULLY_CONNECTED: i32 = 9;
    const ANEURALNETWORKS_FUSED_NONE: i32 = 0;
    const ANEURALNETWORKS_PREFER_SUSTAINED_SPEED: i32 = 2;
    const ANEURALNETWORKS_DEVICE_CPU: i32 = 2;
    const ANEURALNETWORKS_DEVICE_GPU: i32 = 3;
    const ANEURALNETWORKS_DEVICE_ACCELERATOR: i32 = 4;

    #[repr(C)]
    struct ANeuralNetworksOperandType {
        kind: i32,
        dimension_count: u32,
        dimensions: *const u32,
        scale: f32,
        zero_point: i32,
    }

    #[link(name = "neuralnetworks")]
    unsafe extern "C" {
        fn ANeuralNetworks_getDeviceCount(num_devices: *mut u32) -> i32;
        fn ANeuralNetworks_getDevice(dev_index: u32, device: *mut *const c_void) -> i32;
        fn ANeuralNetworksDevice_getName(device: *const c_void, name: *mut *const c_char) -> i32;
        fn ANeuralNetworksDevice_getType(device: *const c_void, kind: *mut i32) -> i32;

        fn ANeuralNetworksModel_create(model: *mut *mut c_void) -> i32;
        fn ANeuralNetworksModel_free(model: *mut c_void);
        fn ANeuralNetworksModel_finish(model: *mut c_void) -> i32;
        fn ANeuralNetworksModel_addOperand(model: *mut c_void, op_type: *const ANeuralNetworksOperandType) -> i32;
        fn ANeuralNetworksModel_setOperandValue(
            model: *mut c_void,
            index: i32,
            buffer: *const c_void,
            length: usize,
        ) -> i32;
        fn ANeuralNetworksModel_addOperation(
            model: *mut c_void,
            op_type: i32,
            input_count: u32,
            inputs: *const u32,
            output_count: u32,
            outputs: *const u32,
        ) -> i32;
        fn ANeuralNetworksModel_identifyInputsAndOutputs(
            model: *mut c_void,
            input_count: u32,
            inputs: *const u32,
            output_count: u32,
            outputs: *const u32,
        ) -> i32;
        fn ANeuralNetworksModel_relaxComputationFloat32toFloat16(model: *mut c_void, allow: bool) -> i32;
        fn ANeuralNetworksModel_getSupportedOperationsForDevices(
            model: *const c_void,
            devices: *const *const c_void,
            num_devices: u32,
            supported_ops: *mut bool,
        ) -> i32;

        fn ANeuralNetworksCompilation_createForDevices(
            model: *mut c_void,
            devices: *const *const c_void,
            num_devices: u32,
            compilation: *mut *mut c_void,
        ) -> i32;
        fn ANeuralNetworksCompilation_setPreference(compilation: *mut c_void, preference: i32) -> i32;
        fn ANeuralNetworksCompilation_finish(compilation: *mut c_void) -> i32;
        fn ANeuralNetworksCompilation_free(compilation: *mut c_void);

        fn ANeuralNetworksExecution_create(compilation: *mut c_void, execution: *mut *mut c_void) -> i32;
        fn ANeuralNetworksExecution_setInput(
            execution: *mut c_void,
            index: i32,
            op_type: *const ANeuralNetworksOperandType,
            buffer: *const c_void,
            length: usize,
        ) -> i32;
        fn ANeuralNetworksExecution_setOutput(
            execution: *mut c_void,
            index: i32,
            op_type: *const ANeuralNetworksOperandType,
            buffer: *mut c_void,
            length: usize,
        ) -> i32;
        fn ANeuralNetworksExecution_compute(execution: *mut c_void) -> i32;
        fn ANeuralNetworksExecution_free(execution: *mut c_void);
    }

    struct CompiledFcLayer {
        model: *mut c_void,
        compilation: *mut c_void,
        rows: usize,
        cols: usize,
        // Owned heap buffers passed to `ANeuralNetworksModel_setOperandValue`.
        // NNAPI does NOT copy operand buffers >128 bytes, so these must outlive
        // `compilation` and `model` (Rust runs `Drop::drop` before dropping fields).
        weights: Box<[f32]>,
        bias: Box<[f32]>,
    }

    // SAFETY: Accessed exclusively while holding `FC_CACHE` mutex.
    unsafe impl Send for CompiledFcLayer {}

    impl Drop for CompiledFcLayer {
        fn drop(&mut self) {
            unsafe {
                if !self.compilation.is_null() {
                    ANeuralNetworksCompilation_free(self.compilation);
                }
                if !self.model.is_null() {
                    ANeuralNetworksModel_free(self.model);
                }
            }
        }
    }

    const MAX_CACHED_LAYERS: usize = 16;
    static FC_CACHE: OnceLock<Mutex<HashMap<u64, CompiledFcLayer>>> = OnceLock::new();

    fn hash_fc_spec(weights: &[f32], bias: &[f32], rows: usize, cols: usize) -> u64 {
        let mut h = 0xcbf2_9ce4_8422_2325u64;
        let mix = |acc: &mut u64, v: u64| {
            *acc ^= v;
            *acc = acc.wrapping_mul(0x0000_0100_0000_01b3);
        };
        mix(&mut h, rows as u64);
        mix(&mut h, cols as u64);
        for &w in weights {
            mix(&mut h, w.to_bits() as u64);
        }
        for &b in bias {
            mix(&mut h, b.to_bits() as u64);
        }
        h
    }

    fn collect_accelerator_ptrs() -> Vec<*const c_void> {
        let mut out = Vec::new();
        unsafe {
            let mut count = 0u32;
            if ANeuralNetworks_getDeviceCount(&mut count) == ANEURALNETWORKS_NO_ERROR {
                for i in 0..count {
                    let mut dev = ptr::null();
                    let mut kind = 0i32;
                    if ANeuralNetworks_getDevice(i, &mut dev) == ANEURALNETWORKS_NO_ERROR
                        && !dev.is_null()
                        && ANeuralNetworksDevice_getType(dev, &mut kind) == ANEURALNETWORKS_NO_ERROR
                        && kind == ANEURALNETWORKS_DEVICE_ACCELERATOR
                    {
                        out.push(dev);
                    }
                }
            }
        }
        out
    }

    fn compile_fc_on_npu(weights: &[f32], bias: &[f32], rows: usize, cols: usize) -> Option<CompiledFcLayer> {
        let accels = collect_accelerator_ptrs();
        if accels.is_empty() || rows == 0 || cols == 0 {
            return None;
        }
        if weights.len() != rows * cols || bias.len() != rows {
            return None;
        }

        let mut model: *mut c_void = ptr::null_mut();
        if unsafe { ANeuralNetworksModel_create(&mut model) } != ANEURALNETWORKS_NO_ERROR || model.is_null() {
            return None;
        }

        let dims_in = [1u32, cols as u32];
        let dims_w = [rows as u32, cols as u32];
        let dims_b = [rows as u32];
        let dims_out = [1u32, rows as u32];

        let op_in = ANeuralNetworksOperandType {
            kind: ANEURALNETWORKS_TENSOR_FLOAT32,
            dimension_count: 2,
            dimensions: dims_in.as_ptr(),
            scale: 0.0,
            zero_point: 0,
        };
        let op_w = ANeuralNetworksOperandType {
            kind: ANEURALNETWORKS_TENSOR_FLOAT32,
            dimension_count: 2,
            dimensions: dims_w.as_ptr(),
            scale: 0.0,
            zero_point: 0,
        };
        let op_b = ANeuralNetworksOperandType {
            kind: ANEURALNETWORKS_TENSOR_FLOAT32,
            dimension_count: 1,
            dimensions: dims_b.as_ptr(),
            scale: 0.0,
            zero_point: 0,
        };
        let op_act = ANeuralNetworksOperandType {
            kind: ANEURALNETWORKS_INT32,
            dimension_count: 0,
            dimensions: ptr::null(),
            scale: 0.0,
            zero_point: 0,
        };
        let op_out = ANeuralNetworksOperandType {
            kind: ANEURALNETWORKS_TENSOR_FLOAT32,
            dimension_count: 2,
            dimensions: dims_out.as_ptr(),
            scale: 0.0,
            zero_point: 0,
        };

        let fused_none = ANEURALNETWORKS_FUSED_NONE;
        let op_inputs = [0u32, 1u32, 2u32, 3u32];
        let op_outputs = [4u32];
        let model_inputs = [0u32];
        let model_outputs = [4u32];

        // Box weights and bias BEFORE `ANeuralNetworksModel_setOperandValue` so NNAPI holds
        // pointers to stable heap allocations that remain valid for the entire lifetime of
        // `model` and `compilation` (NNAPI does not copy buffers > 128 bytes).
        let weights_box: Box<[f32]> = weights.to_vec().into_boxed_slice();
        let bias_box: Box<[f32]> = bias.to_vec().into_boxed_slice();

        let ok = unsafe {
            ANeuralNetworksModel_addOperand(model, &op_in) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_addOperand(model, &op_w) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_addOperand(model, &op_b) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_addOperand(model, &op_act) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_addOperand(model, &op_out) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_setOperandValue(
                    model,
                    1,
                    weights_box.as_ptr() as *const c_void,
                    weights_box.len() * core::mem::size_of::<f32>(),
                ) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_setOperandValue(
                    model,
                    2,
                    bias_box.as_ptr() as *const c_void,
                    bias_box.len() * core::mem::size_of::<f32>(),
                ) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_setOperandValue(
                    model,
                    3,
                    (&fused_none as *const i32) as *const c_void,
                    4,
                ) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_addOperation(
                    model,
                    ANEURALNETWORKS_FULLY_CONNECTED,
                    op_inputs.len() as u32,
                    op_inputs.as_ptr(),
                    op_outputs.len() as u32,
                    op_outputs.as_ptr(),
                ) == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksModel_identifyInputsAndOutputs(
                    model,
                    1,
                    model_inputs.as_ptr(),
                    1,
                    model_outputs.as_ptr(),
                ) == ANEURALNETWORKS_NO_ERROR
                && {
                    let _ = ANeuralNetworksModel_relaxComputationFloat32toFloat16(model, true);
                    ANeuralNetworksModel_finish(model) == ANEURALNETWORKS_NO_ERROR
                }
        };
        if !ok {
            unsafe { ANeuralNetworksModel_free(model) };
            return None;
        }

        let mut supported = [false; 1];
        if unsafe {
            ANeuralNetworksModel_getSupportedOperationsForDevices(
                model as *const c_void,
                accels.as_ptr(),
                accels.len() as u32,
                supported.as_mut_ptr(),
            )
        } != ANEURALNETWORKS_NO_ERROR
            || !supported[0]
        {
            unsafe { ANeuralNetworksModel_free(model) };
            return None;
        }

        let mut compilation: *mut c_void = ptr::null_mut();
        if unsafe {
            ANeuralNetworksCompilation_createForDevices(
                model,
                accels.as_ptr(),
                accels.len() as u32,
                &mut compilation,
            )
        } != ANEURALNETWORKS_NO_ERROR
            || compilation.is_null()
        {
            unsafe { ANeuralNetworksModel_free(model) };
            return None;
        }

        let _ = unsafe { ANeuralNetworksCompilation_setPreference(compilation, ANEURALNETWORKS_PREFER_SUSTAINED_SPEED) };
        if unsafe { ANeuralNetworksCompilation_finish(compilation) } != ANEURALNETWORKS_NO_ERROR {
            unsafe {
                ANeuralNetworksCompilation_free(compilation);
                ANeuralNetworksModel_free(model);
            }
            return None;
        }

        Some(CompiledFcLayer {
            model,
            compilation,
            rows,
            cols,
            weights: weights_box,
            bias: bias_box,
        })
    }

    pub fn execute_fc_npu(weights: &[f32], bias: &[f32], input: &[f32], rows: usize, cols: usize, out: &mut [f32]) -> bool {
        if rows == 0 || cols == 0 || weights.len() < rows * cols || bias.len() < rows || input.len() < cols || out.len() < rows {
            return false;
        }
        let w_slice = &weights[..rows * cols];
        let b_slice = &bias[..rows];
        let key = hash_fc_spec(w_slice, b_slice, rows, cols);
        let cache = FC_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
        let Ok(mut guard) = cache.lock() else {
            return false;
        };

        let cache_hit = guard.get(&key).is_some_and(|layer| {
            layer.rows == rows
                && layer.cols == cols
                && layer.weights.as_ref() == w_slice
                && layer.bias.as_ref() == b_slice
        });
        if !cache_hit {
            let Some(compiled) = compile_fc_on_npu(w_slice, b_slice, rows, cols) else {
                return false;
            };
            if guard.len() >= MAX_CACHED_LAYERS
                && !guard.contains_key(&key)
                && let Some(&evict_k) = guard.keys().next()
            {
                guard.remove(&evict_k);
            }
            guard.insert(key, compiled);
        }

        let Some(layer) = guard.get(&key) else {
            return false;
        };
        if layer.rows != rows || layer.cols != cols {
            return false;
        }

        let mut exec: *mut c_void = ptr::null_mut();
        if unsafe { ANeuralNetworksExecution_create(layer.compilation, &mut exec) } != ANEURALNETWORKS_NO_ERROR
            || exec.is_null()
        {
            return false;
        }

        let ok = unsafe {
            ANeuralNetworksExecution_setInput(exec, 0, ptr::null(), input.as_ptr() as *const c_void, cols * 4)
                == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksExecution_setOutput(exec, 0, ptr::null(), out.as_mut_ptr() as *mut c_void, rows * 4)
                    == ANEURALNETWORKS_NO_ERROR
                && ANeuralNetworksExecution_compute(exec) == ANEURALNETWORKS_NO_ERROR
        };
        unsafe { ANeuralNetworksExecution_free(exec) };
        ok
    }

    pub fn probe_nnapi() -> NnapiProbeInfo {
        let mut info = NnapiProbeInfo::default();
        unsafe {
            let mut count = 0u32;
            if ANeuralNetworks_getDeviceCount(&mut count) == ANEURALNETWORKS_NO_ERROR {
                for i in 0..count {
                    let mut device = ptr::null();
                    let mut kind = 0i32;
                    let mut name = ptr::null();
                    if ANeuralNetworks_getDevice(i, &mut device) == ANEURALNETWORKS_NO_ERROR
                        && !device.is_null()
                        && ANeuralNetworksDevice_getType(device, &mut kind) == ANEURALNETWORKS_NO_ERROR
                        && ANeuralNetworksDevice_getName(device, &mut name) == ANEURALNETWORKS_NO_ERROR
                        && !name.is_null()
                        && let Ok(s) = CStr::from_ptr(name).to_str()
                    {
                        match kind {
                            ANEURALNETWORKS_DEVICE_ACCELERATOR => info.accelerator_devices.push(s.to_owned()),
                            ANEURALNETWORKS_DEVICE_GPU => info.gpu_devices.push(s.to_owned()),
                            ANEURALNETWORKS_DEVICE_CPU => info.cpu_devices.push(s.to_owned()),
                            _ => {}
                        }
                    }
                }
            }
        }
        info.npu_ready = !info.accelerator_devices.is_empty();

        // Run a lightweight 16x16 FullyConnected NPU verification graph when a hardware accelerator exists
        if info.npu_ready {
            let (rows, cols) = (16usize, 16usize);
            let mut w = vec![0.0f32; rows * cols];
            for r in 0..rows {
                w[r * cols + r] = 2.0; // diagonal scale-by-2 check
            }
            let b = vec![0.5f32; rows];
            let x: Vec<f32> = (0..cols).map(|i| (i as f32) * 0.25).collect();
            let mut y = vec![0.0f32; rows];
            let t0 = Instant::now();
            if execute_fc_npu(&w, &b, &x, rows, cols, &mut y) {
                let elapsed = t0.elapsed().as_micros() as u64;
                if crate::npu_accel::verify_nnapi_self_test_output(&x, &y) {
                    info.npu_execution_verified = true;
                    info.npu_self_test_us = elapsed.max(1);
                }
            }
        }
        info
    }

    fn try_dlopen_any(paths: &[&[u8]]) -> Option<(*mut c_void, String)> {
        for &p in paths {
            let h = unsafe { dlopen(p.as_ptr() as *const c_char, RTLD_LAZY | RTLD_LOCAL) };
            if !h.is_null() {
                let s = CStr::from_bytes_with_nul(p)
                    .ok()
                    .and_then(|c| c.to_str().ok())
                    .unwrap_or("")
                    .to_owned();
                return Some((h, s));
            }
        }
        None
    }

    pub fn probe_qnn() -> QualcommQnnProbeInfo {
        let mut info = QualcommQnnProbeInfo::default();

        if let Some((h, path)) = try_dlopen_any(&[
            b"/vendor/lib64/libQnnHtp.so\0",
            b"/odm/lib64/libQnnHtp.so\0",
            b"libQnnHtp.so\0",
        ]) {
            info.qnn_htp_available = true;
            info.qnn_htp_path = path;
            let sym = unsafe { dlsym(h, b"QnnInterface_getProviders\0".as_ptr() as *const c_char) };
            info.qnn_htp_provider_symbol = !sym.is_null();
            unsafe { dlclose(h) };
        }

        if let Some((h, path)) = try_dlopen_any(&[
            b"/vendor/lib64/libQnnSystem.so\0",
            b"/odm/lib64/libQnnSystem.so\0",
            b"libQnnSystem.so\0",
        ]) {
            info.qnn_system_available = true;
            info.qnn_system_path = path;
            unsafe { dlclose(h) };
        }

        if let Some((h, path)) = try_dlopen_any(&[
            b"/vendor/lib64/libcdsprpc.so\0",
            b"/system/vendor/lib64/libcdsprpc.so\0",
            b"libcdsprpc.so\0",
        ]) {
            info.hexagon_cdsprpc_available = true;
            info.hexagon_cdsprpc_path = path;
            unsafe { dlclose(h) };
        }

        info
    }

    pub fn probe_opencl() -> OpenClProbeInfo {
        let mut info = OpenClProbeInfo::default();
        let Some((h, path)) = try_dlopen_any(&[
            b"/vendor/lib64/libOpenCL.so\0",
            b"/system/vendor/lib64/libOpenCL.so\0",
            b"/vendor/lib64/egl/libGLES_mali.so\0",
            b"libOpenCL.so\0",
        ]) else {
            return info;
        };
        info.available = true;
        info.library_path = path;

        type ClGetPlatformIDs = unsafe extern "C" fn(u32, *mut *mut c_void, *mut u32) -> i32;
        type ClGetPlatformInfo = unsafe extern "C" fn(*mut c_void, u32, usize, *mut c_void, *mut usize) -> i32;
        type ClGetDeviceIDs = unsafe extern "C" fn(*mut c_void, u64, u32, *mut *mut c_void, *mut u32) -> i32;
        type ClGetDeviceInfo = unsafe extern "C" fn(*mut c_void, u32, usize, *mut c_void, *mut usize) -> i32;

        const CL_PLATFORM_NAME: u32 = 0x0902;
        const CL_DEVICE_TYPE_GPU: u64 = 1 << 2;
        const CL_DEVICE_TYPE_ALL: u64 = 0xFFFF_FFFF;
        const CL_DEVICE_MAX_COMPUTE_UNITS: u32 = 0x1002;
        const CL_DEVICE_NAME: u32 = 0x102B;
        const CL_DEVICE_VENDOR: u32 = 0x102C;
        const CL_DEVICE_VERSION: u32 = 0x102F;

        let p_gpid = unsafe { dlsym(h, b"clGetPlatformIDs\0".as_ptr() as *const c_char) };
        let p_gpi = unsafe { dlsym(h, b"clGetPlatformInfo\0".as_ptr() as *const c_char) };
        let p_gdid = unsafe { dlsym(h, b"clGetDeviceIDs\0".as_ptr() as *const c_char) };
        let p_gdi = unsafe { dlsym(h, b"clGetDeviceInfo\0".as_ptr() as *const c_char) };

        if !p_gpid.is_null() && !p_gdid.is_null() && !p_gdi.is_null() {
            let cl_get_platforms: ClGetPlatformIDs = unsafe { core::mem::transmute(p_gpid) };
            let cl_get_devices: ClGetDeviceIDs = unsafe { core::mem::transmute(p_gdid) };
            let cl_get_dev_info: ClGetDeviceInfo = unsafe { core::mem::transmute(p_gdi) };

            let mut platform: *mut c_void = ptr::null_mut();
            let mut num_p = 0u32;
            if unsafe { cl_get_platforms(1, &mut platform, &mut num_p) } == 0 && num_p > 0 && !platform.is_null() {
                if !p_gpi.is_null() {
                    let cl_get_plat_info: ClGetPlatformInfo = unsafe { core::mem::transmute(p_gpi) };
                    let mut buf = [0u8; 256];
                    let mut sz = 0usize;
                    if unsafe { cl_get_plat_info(platform, CL_PLATFORM_NAME, buf.len(), buf.as_mut_ptr() as *mut c_void, &mut sz) } == 0 {
                        let end = buf.iter().position(|&b| b == 0).unwrap_or(sz.min(buf.len()));
                        info.platform_name = String::from_utf8_lossy(&buf[..end]).trim().to_owned();
                    }
                }

                let mut dev: *mut c_void = ptr::null_mut();
                let mut num_d = 0u32;
                let got_gpu = unsafe { cl_get_devices(platform, CL_DEVICE_TYPE_GPU, 1, &mut dev, &mut num_d) } == 0
                    && num_d > 0
                    && !dev.is_null();
                let got_any = got_gpu
                    || (unsafe { cl_get_devices(platform, CL_DEVICE_TYPE_ALL, 1, &mut dev, &mut num_d) } == 0
                        && num_d > 0
                        && !dev.is_null());

                if got_any {
                    let read_str = |param: u32| -> String {
                        let mut buf = [0u8; 256];
                        let mut sz = 0usize;
                        if unsafe { cl_get_dev_info(dev, param, buf.len(), buf.as_mut_ptr() as *mut c_void, &mut sz) } == 0 {
                            let end = buf.iter().position(|&b| b == 0).unwrap_or(sz.min(buf.len()));
                            String::from_utf8_lossy(&buf[..end]).trim().to_owned()
                        } else {
                            String::new()
                        }
                    };
                    info.device_name = read_str(CL_DEVICE_NAME);
                    info.vendor = read_str(CL_DEVICE_VENDOR);
                    info.version = read_str(CL_DEVICE_VERSION);
                    let mut cu = 0u32;
                    let mut sz = 0usize;
                    if unsafe { cl_get_dev_info(dev, CL_DEVICE_MAX_COMPUTE_UNITS, 4, (&mut cu as *mut u32) as *mut c_void, &mut sz) } == 0 {
                        info.compute_units = cu;
                    }
                }
            }
        }

        unsafe { dlclose(h) };
        info
    }
}

/// Verifies the diagonal 2*x + 0.5 NNAPI NPU self-test output, rejecting NaN/Inf outputs
/// (in IEEE 754 `f32::max(0.0, NaN) == 0.0`, so finiteness MUST be checked explicitly!).
pub fn verify_nnapi_self_test_output(x: &[f32], y: &[f32]) -> bool {
    if x.is_empty() || x.len() != y.len() {
        return false;
    }
    if !y.iter().all(|v| v.is_finite()) {
        return false;
    }
    let max_err = x
        .iter()
        .zip(y.iter())
        .map(|(&xi, &yi)| (yi - (2.0 * xi + 0.5)).abs())
        .fold(0.0f32, f32::max);
    max_err.is_finite() && max_err < 0.05
}

/// Runs a dense float32 neural layer (`out = W * x + bias`) on Android NNAPI Hardware NPU
/// when an accelerator device is available and the layer is large enough to benefit (`rows * cols >= 2048`),
/// otherwise executes immediately via hand-written ARM64 NEON `fmla` assembly (zero submit latency).
pub fn neural_linear_f32_accel(
    weights: &[f32],
    bias: &[f32],
    input: &[f32],
    rows: usize,
    cols: usize,
    out: &mut [f32],
) -> &'static str {
    let Some(w_need) = rows.checked_mul(cols) else {
        return "invalid";
    };
    if rows == 0 || cols == 0 || weights.len() < w_need || bias.len() < rows || input.len() < cols || out.len() < rows {
        return "invalid";
    }
    #[cfg(target_os = "android")]
    if w_need >= 2048
        && android_npu::execute_fc_npu(weights, bias, input, rows, cols, out)
    {
        return "nnapi_npu";
    }

    for r in 0..rows {
        let w_row = &weights[r * cols..(r + 1) * cols];
        out[r] = crate::simd_arm64::dot_f32_simd(w_row, &input[..cols]) + bias[r];
    }
    if detect_isa_caps().neon {
        "arm64_neon_asm"
    } else {
        "scalar"
    }
}

/// Returns the cached full hardware compute capability profile (CPU ISA + Vulkan + NNAPI NPU, plus probe-only OpenCL/QNN metadata).
pub fn probe_hardware_profile() -> &'static HardwareComputeProfile {
    static PROFILE: OnceLock<HardwareComputeProfile> = OnceLock::new();
    PROFILE.get_or_init(|| {
        let isa = detect_isa_caps();
        let vulkan = probe_vulkan_info();
        #[cfg(target_os = "android")]
        let (nnapi, qnn, opencl) = (
            android_npu::probe_nnapi(),
            android_npu::probe_qnn(),
            android_npu::probe_opencl(),
        );
        #[cfg(not(target_os = "android"))]
        let (nnapi, qnn, opencl) = (
            NnapiProbeInfo::default(),
            QualcommQnnProbeInfo::default(),
            OpenClProbeInfo::default(),
        );

        let active_tier_frame = if vulkan.available && vulkan.is_hardware_gpu && vulkan.pipelines_ready {
            "Vulkan1.1-Compute(>=720p)+ARM64-NEON-ASM(<720p)"
        } else if isa.sve2 {
            "ARMv9-SVE2-ASM(ld4b)"
        } else if isa.neon {
            "ARM64-NEON-ASM(ld4/uabd)"
        } else {
            "scalar"
        };

        let active_tier_matmul = if vulkan.available && vulkan.is_hardware_gpu && vulkan.pipelines_ready {
            "Vulkan1.1-Tiled-Q8(large)+ARM64-SIMD-ASM(small)"
        } else {
            isa.active_q8_tier()
        };

        // Report ONLY verified active execution backends (QNN/OpenCL are probe-only metadata).
        let active_tier_neural = if nnapi.npu_execution_verified {
            "NNAPI-Hardware-NPU(FP16)+ARM64-NEON-ASM"
        } else if isa.neon {
            "ARM64-NEON-ASM(fmla/sdot)"
        } else {
            "scalar"
        };

        HardwareComputeProfile {
            kernel_version: 600,
            isa,
            vulkan,
            opencl,
            nnapi,
            qnn,
            active_tier_frame,
            active_tier_matmul,
            active_tier_neural,
        }
    })
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {}
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn json_str_array(items: &[String]) -> String {
    let mut out = String::from("[");
    for (i, s) in items.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&json_escape(s));
    }
    out.push(']');
    out
}

/// Serializes the full `HardwareComputeProfile` into compact valid UTF-8 JSON (zero external crate).
pub fn hardware_profile_to_json(p: &HardwareComputeProfile) -> String {
    format!(
        concat!(
            "{{",
            "\"kernelVersion\":{},",
            "\"cpuIsa\":{{",
            "\"aarch64\":{},\"neon\":{},\"dotprod\":{},\"i8mm\":{},\"fp16\":{},\"sve2\":{},\"activeQ8Tier\":{}",
            "}},",
            "\"vulkan\":{{",
            "\"available\":{},\"isHardwareGpu\":{},\"pipelinesReady\":{},\"deviceName\":{},\"deviceType\":{},",
            "\"apiVersion\":{},\"maxWorkgroupInvocations\":{},\"maxWorkgroupSize\":[{},{},{}],",
            "\"subgroupSize\":{},\"subgroupCompute\":{},\"spirvBytes\":[{},{},{}]",
            "}},",
            "\"opencl\":{{",
            "\"probeOnly\":true,\"available\":{},\"libraryPath\":{},\"platformName\":{},\"deviceName\":{},\"vendor\":{},",
            "\"computeUnits\":{},\"version\":{}",
            "}},",
            "\"nnapi\":{{",
            "\"npuReady\":{},\"npuExecutionVerified\":{},\"npuSelfTestUs\":{},",
            "\"accelerators\":{},\"gpus\":{},\"cpus\":{}",
            "}},",
            "\"qnn\":{{",
            "\"probeOnly\":true,\"htpAvailable\":{},\"htpPath\":{},\"htpProviderSymbol\":{},",
            "\"systemAvailable\":{},\"systemPath\":{},\"cdsprpcAvailable\":{},\"cdsprpcPath\":{}",
            "}},",
            "\"routing\":{{",
            "\"frame\":{},\"matmul\":{},\"neural\":{}",
            "}}",
            "}}"
        ),
        p.kernel_version,
        p.isa.is_aarch64,
        p.isa.neon,
        p.isa.dotprod,
        p.isa.i8mm,
        p.isa.fp16,
        p.isa.sve2,
        json_escape(p.isa.active_q8_tier()),
        p.vulkan.available,
        p.vulkan.is_hardware_gpu,
        p.vulkan.pipelines_ready,
        json_escape(&p.vulkan.device_name),
        json_escape(p.vulkan.device_type),
        json_escape(&p.vulkan.api_version),
        p.vulkan.max_workgroup_invocations,
        p.vulkan.max_workgroup_size[0],
        p.vulkan.max_workgroup_size[1],
        p.vulkan.max_workgroup_size[2],
        p.vulkan.subgroup_size,
        p.vulkan.subgroup_compute_supported,
        p.vulkan.spirv_frame_stats_bytes,
        p.vulkan.spirv_resize_crop_bytes,
        p.vulkan.spirv_q8_matmul_bytes,
        p.opencl.available,
        json_escape(&p.opencl.library_path),
        json_escape(&p.opencl.platform_name),
        json_escape(&p.opencl.device_name),
        json_escape(&p.opencl.vendor),
        p.opencl.compute_units,
        json_escape(&p.opencl.version),
        p.nnapi.npu_ready,
        p.nnapi.npu_execution_verified,
        p.nnapi.npu_self_test_us,
        json_str_array(&p.nnapi.accelerator_devices),
        json_str_array(&p.nnapi.gpu_devices),
        json_str_array(&p.nnapi.cpu_devices),
        p.qnn.qnn_htp_available,
        json_escape(&p.qnn.qnn_htp_path),
        p.qnn.qnn_htp_provider_symbol,
        p.qnn.qnn_system_available,
        json_escape(&p.qnn.qnn_system_path),
        p.qnn.hexagon_cdsprpc_available,
        json_escape(&p.qnn.hexagon_cdsprpc_path),
        json_escape(p.active_tier_frame),
        json_escape(p.active_tier_matmul),
        json_escape(p.active_tier_neural),
    )
}

/// Runs the on-device SIMD + hardware probe benchmark and formats a clean UTF-8 JSON report.
pub fn run_compute_benchmark_json() -> String {
    let profile = probe_hardware_profile();
    let bench = crate::simd_arm64::run_simd_micro_benchmarks();
    format!(
        concat!(
            "{{",
            "\"kernelVersion\":600,",
            "\"isaTier\":{},",
            "\"benchmarks\":{{",
            "\"frameStats720p\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}},",
            "\"frameDiff720p\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}},",
            "\"resizeCropBilinear\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}},",
            "\"q8Gemv512\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}},",
            "\"q8Gemm128x32x256\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}},",
            "\"cosineF32Dim1536\":{{\"scalarUs\":{:.2},\"simdUs\":{:.2},\"speedup\":{:.2}}}",
            "}},",
            "\"hardware\":{}",
            "}}"
        ),
        json_escape(bench.isa_tier),
        bench.frame_stats_scalar_us,
        bench.frame_stats_simd_us,
        bench.frame_stats_speedup,
        bench.frame_diff_scalar_us,
        bench.frame_diff_simd_us,
        bench.frame_diff_speedup,
        bench.resize_crop_scalar_us,
        bench.resize_crop_simd_us,
        bench.resize_crop_speedup,
        bench.q8_gemv_scalar_us,
        bench.q8_gemv_simd_us,
        bench.q8_gemv_speedup,
        bench.q8_gemm_scalar_us,
        bench.q8_gemm_simd_us,
        bench.q8_gemm_speedup,
        bench.cosine_f32_scalar_us,
        bench.cosine_f32_simd_us,
        bench.cosine_f32_speedup,
        hardware_profile_to_json(profile),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hardware_profile_json_is_well_formed_and_contains_all_sections() {
        let profile = probe_hardware_profile();
        let json = hardware_profile_to_json(profile);
        assert!(json.starts_with('{') && json.ends_with('}'));
        assert!(json.contains("\"kernelVersion\":600"));
        assert!(json.contains("\"cpuIsa\":{"));
        assert!(json.contains("\"vulkan\":{"));
        assert!(json.contains("\"opencl\":{"));
        assert!(json.contains("\"nnapi\":{"));
        assert!(json.contains("\"qnn\":{"));
        assert!(json.contains("\"routing\":{"));
    }

    #[test]
    fn neural_linear_f32_accel_matches_exact_dot_plus_bias() {
        let (rows, cols) = (8usize, 16usize);
        let weights: Vec<f32> = (0..(rows * cols)).map(|i| ((i % 11) as f32 - 5.0) * 0.25).collect();
        let bias: Vec<f32> = (0..rows).map(|r| (r as f32) * 0.1).collect();
        let input: Vec<f32> = (0..cols).map(|c| (c as f32) * 0.5 - 3.0).collect();
        let mut out = vec![0.0f32; rows];
        let tier = neural_linear_f32_accel(&weights, &bias, &input, rows, cols, &mut out);
        assert_ne!(tier, "invalid");
        for r in 0..rows {
            let mut expected = bias[r];
            for c in 0..cols {
                expected += weights[r * cols + c] * input[c];
            }
            assert!((out[r] - expected).abs() < 1e-4, "row {r}: {} vs {}", out[r], expected);
        }
    }

    #[test]
    fn nnapi_self_test_rejects_nan_and_inf_and_profile_marks_probe_only() {
        let x: Vec<f32> = (0..16).map(|i| (i as f32) * 0.25).collect();
        let good: Vec<f32> = x.iter().map(|&v| 2.0 * v + 0.5).collect();
        assert!(verify_nnapi_self_test_output(&x, &good));

        // NaN output must NEVER pass verification despite f32::max(0.0, NaN) == 0.0
        let mut nan_out = good.clone();
        nan_out[3] = f32::NAN;
        assert!(!verify_nnapi_self_test_output(&x, &nan_out));

        let mut inf_out = good.clone();
        inf_out[0] = f32::INFINITY;
        assert!(!verify_nnapi_self_test_output(&x, &inf_out));

        let json = hardware_profile_to_json(probe_hardware_profile());
        assert!(!json.contains("QNN-Hexagon-HTP-Ready"));
        assert!(json.contains("\"opencl\":{\"probeOnly\":true"));
        assert!(json.contains("\"qnn\":{\"probeOnly\":true"));
    }
}
