// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol-Next v9.3.0 Zero-Dependency Vulkan 1.1 Headless Compute Runtime.
//!
//! Dynamically loads `libvulkan.so` via `dlopen` + `vkGetInstanceProcAddr` (zero external crates,
//! zero link-time dependency so older/headless environments never fail `System.loadLibrary`).
//! Embeds three `spirv-val`-verified Vulkan 1.1 compute shaders via `include_bytes!`:
//!   1. `rgba_frame_stats.spv` — parallel RGBA8888 luma, non-black, horizontal gradient & frame-diff SAD
//!   2. `rgba_resize_crop.spv` — parallel ROI crop + bilinear resize
//!   3. `q8_matmul.spv`        — shared-memory tiled INT8 quantized GEMM/GEMV (`bitfieldExtract`)
//!
//! All Vulkan handles are wrapped in RAII `Drop` guards. Any runtime failure cleanly returns
//! `None`/`false` so callers transparently fall back to Tier 1 ARM64 NEON/DotProd/I8MM/SVE2 ASM.

#[cfg(target_os = "android")]
use std::sync::{
    Mutex, OnceLock,
    atomic::{AtomicBool, Ordering},
};

use crate::simd_arm64::{RgbaFrameDiff, RgbaFrameStats};

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
const VK_SUCCESS_CODE: i32 = 0;

/// Post-submit synchronization & resource-reclamation outcome for Vulkan compute dispatches.
/// Guarantees descriptor sets and DMA-mapped `HostBuffer`s are NEVER freed while the GPU
/// may still be executing the submitted command buffer (e.g. after `VK_TIMEOUT`).
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct DispatchCompletion {
    pub succeeded: bool,
    pub safe_to_free_resources: bool,
    pub poison_engine: bool,
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn complete_submitted_dispatch<FWait, FQueueIdle, FDevIdle>(
    submit_res: i32,
    mut wait_for_fence: FWait,
    mut queue_wait_idle: FQueueIdle,
    mut device_wait_idle: FDevIdle,
) -> DispatchCompletion
where
    FWait: FnMut() -> i32,
    FQueueIdle: FnMut() -> i32,
    FDevIdle: FnMut() -> i32,
{
    if submit_res == VK_SUCCESS_CODE {
        let wait_res = wait_for_fence();
        if wait_res == VK_SUCCESS_CODE {
            return DispatchCompletion {
                succeeded: true,
                safe_to_free_resources: true,
                poison_engine: false,
            };
        }
    }
    // `vkWaitForFences` returned `VK_TIMEOUT` / error (or `vkQueueSubmit` failed):
    // drain the compute queue (falling back to full device idle) BEFORE freeing
    // descriptor sets or dropping GPU-mapped buffers.
    let idle_ok = queue_wait_idle() == VK_SUCCESS_CODE || device_wait_idle() == VK_SUCCESS_CODE;
    DispatchCompletion {
        succeeded: false,
        safe_to_free_resources: idle_ok,
        poison_engine: !idle_ok,
    }
}

/// Embedded `spirv-val`-verified SPIR-V compute shaders compiled with NDK 29 `glslc --target-env=vulkan1.1 -O`.
pub const SHADER_RGBA_FRAME_STATS_SPV: &[u8] = include_bytes!("../shaders/rgba_frame_stats.spv");
pub const SHADER_RGBA_RESIZE_CROP_SPV: &[u8] = include_bytes!("../shaders/rgba_resize_crop.spv");
pub const SHADER_Q8_MATMUL_SPV: &[u8] = include_bytes!("../shaders/q8_matmul.spv");

/// SPIR-V binary magic number (`0x07230203`).
pub const SPIRV_MAGIC: u32 = 0x0723_0203;

/// Smart GPU offload thresholds:
/// - Frames below 720p (e.g. `< 256x256` crops or tiny thumbnails) stay on Tier 1 ARM64 NEON ASM
///   to avoid Vulkan command buffer submit overhead.
/// - Frames >= 720p (`>= 921,600` pixels) or quantized matmuls with `M*N*K >= 65,536` offload to GPU.
pub const GPU_FRAME_MIN_PIXELS: usize = 720 * 1280;
pub const GPU_MATMUL_MIN_OPS: usize = 65_536;

/// Validates that an embedded SPIR-V byte slice has 4-byte alignment length and valid magic word.
pub fn validate_embedded_spirv(bytes: &[u8]) -> bool {
    if bytes.len() < 20 || bytes.len() % 4 != 0 {
        return false;
    }
    let magic = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
    magic == SPIRV_MAGIC
}

/// Returns the byte sizes of `(rgba_frame_stats.spv, rgba_resize_crop.spv, q8_matmul.spv)`.
pub fn embedded_spirv_sizes() -> (usize, usize, usize) {
    (
        SHADER_RGBA_FRAME_STATS_SPV.len(),
        SHADER_RGBA_RESIZE_CROP_SPV.len(),
        SHADER_Q8_MATMUL_SPV.len(),
    )
}

/// Runtime Vulkan device and compute pipeline capability summary.
#[derive(Debug, Clone)]
pub struct VulkanComputeInfo {
    pub available: bool,
    pub is_hardware_gpu: bool,
    pub pipelines_ready: bool,
    pub device_name: String,
    pub device_type: &'static str,
    pub api_version: String,
    pub max_workgroup_invocations: u32,
    pub max_workgroup_size: [u32; 3],
    pub subgroup_size: u32,
    pub subgroup_compute_supported: bool,
    pub spirv_frame_stats_bytes: usize,
    pub spirv_resize_crop_bytes: usize,
    pub spirv_q8_matmul_bytes: usize,
}

impl Default for VulkanComputeInfo {
    fn default() -> Self {
        let (s0, s1, s2) = embedded_spirv_sizes();
        Self {
            available: false,
            is_hardware_gpu: false,
            pipelines_ready: false,
            device_name: String::new(),
            device_type: "none",
            api_version: String::new(),
            max_workgroup_invocations: 0,
            max_workgroup_size: [0, 0, 0],
            subgroup_size: 0,
            subgroup_compute_supported: false,
            spirv_frame_stats_bytes: s0,
            spirv_resize_crop_bytes: s1,
            spirv_q8_matmul_bytes: s2,
        }
    }
}

#[cfg(target_os = "android")]
mod vk_runtime {
    use super::*;
    use core::ffi::{c_char, c_int, c_void};
    use core::ptr;

    const RTLD_LAZY: c_int = 0x00001;
    const RTLD_LOCAL: c_int = 0x00000;

    unsafe extern "C" {
        fn dlopen(filename: *const c_char, flag: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
        fn dlclose(handle: *mut c_void) -> c_int;
    }

    type VkResult = i32;
    type VkFlags = u32;
    type VkBool32 = u32;
    type VkDeviceSize = u64;
    type VkStructureType = u32;

    type VkInstance = *mut c_void;
    type VkPhysicalDevice = *mut c_void;
    type VkDevice = *mut c_void;
    type VkQueue = *mut c_void;
    type VkCommandBuffer = *mut c_void;

    type VkBuffer = u64;
    type VkDeviceMemory = u64;
    type VkShaderModule = u64;
    type VkDescriptorSetLayout = u64;
    type VkPipelineLayout = u64;
    type VkPipeline = u64;
    type VkDescriptorPool = u64;
    type VkDescriptorSet = u64;
    type VkCommandPool = u64;
    type VkFence = u64;

    const VK_SUCCESS: VkResult = 0;
    const VK_API_VERSION_1_1: u32 = (1 << 22) | (1 << 12);

    const VK_STRUCTURE_TYPE_APPLICATION_INFO: VkStructureType = 0;
    const VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO: VkStructureType = 1;
    const VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO: VkStructureType = 2;
    const VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO: VkStructureType = 3;
    const VK_STRUCTURE_TYPE_SUBMIT_INFO: VkStructureType = 4;
    const VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO: VkStructureType = 5;
    const VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE: VkStructureType = 6;
    const VK_STRUCTURE_TYPE_FENCE_CREATE_INFO: VkStructureType = 8;
    const VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO: VkStructureType = 12;
    const VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO: VkStructureType = 16;
    const VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO: VkStructureType = 18;
    const VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO: VkStructureType = 29;
    const VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO: VkStructureType = 30;
    const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO: VkStructureType = 32;
    const VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO: VkStructureType = 33;
    const VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO: VkStructureType = 34;
    const VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET: VkStructureType = 35;
    const VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO: VkStructureType = 39;
    const VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO: VkStructureType = 40;
    const VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO: VkStructureType = 42;
    const VK_STRUCTURE_TYPE_MEMORY_BARRIER: VkStructureType = 46;
    const VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2: VkStructureType = 1000059001;
    const VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES: VkStructureType = 1000094000;

    const VK_QUEUE_COMPUTE_BIT: VkFlags = 0x0000_0002;
    const VK_BUFFER_USAGE_STORAGE_BUFFER_BIT: VkFlags = 0x0000_0020;
    const VK_SHARING_MODE_EXCLUSIVE: u32 = 0;
    const VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT: VkFlags = 0x0000_0002;
    const VK_MEMORY_PROPERTY_HOST_COHERENT_BIT: VkFlags = 0x0000_0004;
    const VK_DESCRIPTOR_TYPE_STORAGE_BUFFER: u32 = 7;
    const VK_SHADER_STAGE_COMPUTE_BIT: VkFlags = 0x0000_0020;
    const VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT: VkFlags = 0x0000_0800;
    const VK_PIPELINE_STAGE_HOST_BIT: VkFlags = 0x0000_4000;
    const VK_ACCESS_SHADER_WRITE_BIT: VkFlags = 0x0000_0040;
    const VK_ACCESS_HOST_READ_BIT: VkFlags = 0x0000_2000;
    const VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT: VkFlags = 0x0000_0001;
    const VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT: VkFlags = 0x0000_0002;
    const VK_COMMAND_BUFFER_LEVEL_PRIMARY: u32 = 0;
    const VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT: VkFlags = 0x0000_0001;
    const VK_PIPELINE_BIND_POINT_COMPUTE: u32 = 1;
    const VK_WHOLE_SIZE: VkDeviceSize = u64::MAX;

    #[repr(C)]
    struct VkApplicationInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        p_application_name: *const c_char,
        application_version: u32,
        p_engine_name: *const c_char,
        engine_version: u32,
        api_version: u32,
    }

    #[repr(C)]
    struct VkInstanceCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        p_application_info: *const VkApplicationInfo,
        enabled_layer_count: u32,
        pp_enabled_layer_names: *const *const c_char,
        enabled_extension_count: u32,
        pp_enabled_extension_names: *const *const c_char,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkExtent3D {
        width: u32,
        height: u32,
        depth: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkQueueFamilyProperties {
        queue_flags: VkFlags,
        queue_count: u32,
        timestamp_valid_bits: u32,
        min_image_transfer_granularity: VkExtent3D,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkPhysicalDeviceLimits {
        max_image_dimension_1d: u32,
        max_image_dimension_2d: u32,
        max_image_dimension_3d: u32,
        max_image_dimension_cube: u32,
        max_image_array_layers: u32,
        max_texel_buffer_elements: u32,
        max_uniform_buffer_range: u32,
        max_storage_buffer_range: u32,
        max_push_constants_size: u32,
        max_memory_allocation_count: u32,
        max_sampler_allocation_count: u32,
        buffer_image_granularity: VkDeviceSize,
        sparse_address_space_size: VkDeviceSize,
        max_bound_descriptor_sets: u32,
        max_per_stage_descriptor_samplers: u32,
        max_per_stage_descriptor_uniform_buffers: u32,
        max_per_stage_descriptor_storage_buffers: u32,
        max_per_stage_descriptor_sampled_images: u32,
        max_per_stage_descriptor_storage_images: u32,
        max_per_stage_descriptor_input_attachments: u32,
        max_per_stage_resources: u32,
        max_descriptor_set_samplers: u32,
        max_descriptor_set_uniform_buffers: u32,
        max_descriptor_set_uniform_buffers_dynamic: u32,
        max_descriptor_set_storage_buffers: u32,
        max_descriptor_set_storage_buffers_dynamic: u32,
        max_descriptor_set_sampled_images: u32,
        max_descriptor_set_storage_images: u32,
        max_descriptor_set_input_attachments: u32,
        max_vertex_input_attributes: u32,
        max_vertex_input_bindings: u32,
        max_vertex_input_attribute_offset: u32,
        max_vertex_input_binding_stride: u32,
        max_vertex_output_components: u32,
        max_tessellation_generation_level: u32,
        max_tessellation_patch_size: u32,
        max_tessellation_control_per_vertex_input_components: u32,
        max_tessellation_control_per_vertex_output_components: u32,
        max_tessellation_control_per_patch_output_components: u32,
        max_tessellation_control_total_output_components: u32,
        max_tessellation_evaluation_input_components: u32,
        max_tessellation_evaluation_output_components: u32,
        max_geometry_shader_invocations: u32,
        max_geometry_input_components: u32,
        max_geometry_output_components: u32,
        max_geometry_output_vertices: u32,
        max_geometry_total_output_components: u32,
        max_fragment_input_components: u32,
        max_fragment_output_attachments: u32,
        max_fragment_dual_src_attachments: u32,
        max_fragment_combined_output_resources: u32,
        max_compute_shared_memory_size: u32,
        max_compute_work_group_count: [u32; 3],
        max_compute_work_group_invocations: u32,
        max_compute_work_group_size: [u32; 3],
        sub_pixel_precision_bits: u32,
        sub_texel_precision_bits: u32,
        mipmap_precision_bits: u32,
        max_draw_indexed_index_value: u32,
        max_draw_indirect_count: u32,
        max_sampler_lod_bias: f32,
        max_sampler_anisotropy: f32,
        max_viewports: u32,
        max_viewport_dimensions: [u32; 2],
        viewport_bounds_range: [f32; 2],
        viewport_sub_pixel_bits: u32,
        min_memory_map_alignment: usize,
        min_texel_buffer_offset_alignment: VkDeviceSize,
        min_uniform_buffer_offset_alignment: VkDeviceSize,
        min_storage_buffer_offset_alignment: VkDeviceSize,
        min_texel_offset: i32,
        max_texel_offset: u32,
        min_texel_gather_offset: i32,
        max_texel_gather_offset: u32,
        min_interpolation_offset: f32,
        max_interpolation_offset: f32,
        sub_pixel_interpolation_offset_bits: u32,
        max_framebuffer_width: u32,
        max_framebuffer_height: u32,
        max_framebuffer_layers: u32,
        framebuffer_color_sample_counts: VkFlags,
        framebuffer_depth_sample_counts: VkFlags,
        framebuffer_stencil_sample_counts: VkFlags,
        framebuffer_no_attachments_sample_counts: VkFlags,
        max_color_attachments: u32,
        sampled_image_color_sample_counts: VkFlags,
        sampled_image_integer_sample_counts: VkFlags,
        sampled_image_depth_sample_counts: VkFlags,
        sampled_image_stencil_sample_counts: VkFlags,
        storage_image_sample_counts: VkFlags,
        max_sample_mask_words: u32,
        timestamp_compute_and_graphics: VkBool32,
        timestamp_period: f32,
        max_clip_distances: u32,
        max_cull_distances: u32,
        max_combined_clip_and_cull_distances: u32,
        discrete_queue_priorities: u32,
        point_size_range: [f32; 2],
        line_width_range: [f32; 2],
        point_size_granularity: f32,
        line_width_granularity: f32,
        strict_lines: VkBool32,
        standard_sample_locations: VkBool32,
        optimal_buffer_copy_offset_alignment: VkDeviceSize,
        optimal_buffer_copy_row_pitch_alignment: VkDeviceSize,
        non_coherent_atom_size: VkDeviceSize,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkPhysicalDeviceSparseProperties {
        residency_standard_2d_block_shape: VkBool32,
        residency_standard_2d_multisample_block_shape: VkBool32,
        residency_standard_3d_block_shape: VkBool32,
        residency_aligned_mip_size: VkBool32,
        residency_non_resident_strict: VkBool32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkPhysicalDeviceProperties {
        api_version: u32,
        driver_version: u32,
        vendor_id: u32,
        device_id: u32,
        device_type: u32,
        device_name: [u8; 256],
        pipeline_cache_uuid: [u8; 16],
        limits: VkPhysicalDeviceLimits,
        sparse_properties: VkPhysicalDeviceSparseProperties,
    }

    #[repr(C)]
    struct VkPhysicalDeviceSubgroupProperties {
        s_type: VkStructureType,
        p_next: *mut c_void,
        subgroup_size: u32,
        supported_stages: VkFlags,
        supported_operations: VkFlags,
        quad_operations_in_all_stages: VkBool32,
    }

    #[repr(C)]
    struct VkPhysicalDeviceProperties2 {
        s_type: VkStructureType,
        p_next: *mut c_void,
        properties: VkPhysicalDeviceProperties,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkMemoryType {
        property_flags: VkFlags,
        heap_index: u32,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkMemoryHeap {
        size: VkDeviceSize,
        flags: VkFlags,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct VkPhysicalDeviceMemoryProperties {
        memory_type_count: u32,
        memory_types: [VkMemoryType; 32],
        memory_heap_count: u32,
        memory_heaps: [VkMemoryHeap; 16],
    }

    #[repr(C)]
    struct VkDeviceQueueCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        queue_family_index: u32,
        queue_count: u32,
        p_queue_priorities: *const f32,
    }

    #[repr(C)]
    struct VkDeviceCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        queue_create_info_count: u32,
        p_queue_create_infos: *const VkDeviceQueueCreateInfo,
        enabled_layer_count: u32,
        pp_enabled_layer_names: *const *const c_char,
        enabled_extension_count: u32,
        pp_enabled_extension_names: *const *const c_char,
        p_enabled_features: *const c_void,
    }

    #[repr(C)]
    struct VkBufferCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        size: VkDeviceSize,
        usage: VkFlags,
        sharing_mode: u32,
        queue_family_index_count: u32,
        p_queue_family_indices: *const u32,
    }

    #[repr(C)]
    struct VkMemoryRequirements {
        size: VkDeviceSize,
        alignment: VkDeviceSize,
        memory_type_bits: u32,
    }

    #[repr(C)]
    struct VkMemoryAllocateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        allocation_size: VkDeviceSize,
        memory_type_index: u32,
    }

    #[repr(C)]
    struct VkMappedMemoryRange {
        s_type: VkStructureType,
        p_next: *const c_void,
        memory: VkDeviceMemory,
        offset: VkDeviceSize,
        size: VkDeviceSize,
    }

    #[repr(C)]
    struct VkShaderModuleCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        code_size: usize,
        p_code: *const u32,
    }

    #[repr(C)]
    struct VkDescriptorSetLayoutBinding {
        binding: u32,
        descriptor_type: u32,
        descriptor_count: u32,
        stage_flags: VkFlags,
        p_immutable_samplers: *const u64,
    }

    #[repr(C)]
    struct VkDescriptorSetLayoutCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        binding_count: u32,
        p_bindings: *const VkDescriptorSetLayoutBinding,
    }

    #[repr(C)]
    struct VkPushConstantRange {
        stage_flags: VkFlags,
        offset: u32,
        size: u32,
    }

    #[repr(C)]
    struct VkPipelineLayoutCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        set_layout_count: u32,
        p_set_layouts: *const VkDescriptorSetLayout,
        push_constant_range_count: u32,
        p_push_constant_ranges: *const VkPushConstantRange,
    }

    #[repr(C)]
    struct VkPipelineShaderStageCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        stage: VkFlags,
        module: VkShaderModule,
        p_name: *const c_char,
        p_specialization_info: *const c_void,
    }

    #[repr(C)]
    struct VkComputePipelineCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        stage: VkPipelineShaderStageCreateInfo,
        layout: VkPipelineLayout,
        base_pipeline_handle: VkPipeline,
        base_pipeline_index: i32,
    }

    #[repr(C)]
    struct VkDescriptorPoolSize {
        descriptor_type: u32,
        descriptor_count: u32,
    }

    #[repr(C)]
    struct VkDescriptorPoolCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        max_sets: u32,
        pool_size_count: u32,
        p_pool_sizes: *const VkDescriptorPoolSize,
    }

    #[repr(C)]
    struct VkDescriptorSetAllocateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        descriptor_pool: VkDescriptorPool,
        descriptor_set_count: u32,
        p_set_layouts: *const VkDescriptorSetLayout,
    }

    #[repr(C)]
    struct VkDescriptorBufferInfo {
        buffer: VkBuffer,
        offset: VkDeviceSize,
        range: VkDeviceSize,
    }

    #[repr(C)]
    struct VkWriteDescriptorSet {
        s_type: VkStructureType,
        p_next: *const c_void,
        dst_set: VkDescriptorSet,
        dst_binding: u32,
        dst_array_element: u32,
        descriptor_count: u32,
        descriptor_type: u32,
        p_image_info: *const c_void,
        p_buffer_info: *const VkDescriptorBufferInfo,
        p_texel_buffer_view: *const u64,
    }

    #[repr(C)]
    struct VkCommandPoolCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        queue_family_index: u32,
    }

    #[repr(C)]
    struct VkCommandBufferAllocateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        command_pool: VkCommandPool,
        level: u32,
        command_buffer_count: u32,
    }

    #[repr(C)]
    struct VkCommandBufferBeginInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
        p_inheritance_info: *const c_void,
    }

    #[repr(C)]
    struct VkSubmitInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        wait_semaphore_count: u32,
        p_wait_semaphores: *const u64,
        p_wait_dst_stage_mask: *const VkFlags,
        command_buffer_count: u32,
        p_command_buffers: *const VkCommandBuffer,
        signal_semaphore_count: u32,
        p_signal_semaphores: *const u64,
    }

    #[repr(C)]
    struct VkFenceCreateInfo {
        s_type: VkStructureType,
        p_next: *const c_void,
        flags: VkFlags,
    }

    #[repr(C)]
    struct VkMemoryBarrier {
        s_type: VkStructureType,
        p_next: *const c_void,
        src_access_mask: VkFlags,
        dst_access_mask: VkFlags,
    }

    // Function pointer types
    type PfnGetInstanceProcAddr = unsafe extern "system" fn(VkInstance, *const c_char) -> *const c_void;
    type PfnCreateInstance = unsafe extern "system" fn(*const VkInstanceCreateInfo, *const c_void, *mut VkInstance) -> VkResult;
    type PfnDestroyInstance = unsafe extern "system" fn(VkInstance, *const c_void);
    type PfnEnumeratePhysicalDevices = unsafe extern "system" fn(VkInstance, *mut u32, *mut VkPhysicalDevice) -> VkResult;
    type PfnGetPhysicalDeviceProperties = unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceProperties);
    type PfnGetPhysicalDeviceProperties2 = unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceProperties2);
    type PfnGetPhysicalDeviceMemoryProperties = unsafe extern "system" fn(VkPhysicalDevice, *mut VkPhysicalDeviceMemoryProperties);
    type PfnGetPhysicalDeviceQueueFamilyProperties = unsafe extern "system" fn(VkPhysicalDevice, *mut u32, *mut VkQueueFamilyProperties);
    type PfnCreateDevice = unsafe extern "system" fn(VkPhysicalDevice, *const VkDeviceCreateInfo, *const c_void, *mut VkDevice) -> VkResult;
    type PfnGetDeviceProcAddr = unsafe extern "system" fn(VkDevice, *const c_char) -> *const c_void;

    type PfnDestroyDevice = unsafe extern "system" fn(VkDevice, *const c_void);
    type PfnDeviceWaitIdle = unsafe extern "system" fn(VkDevice) -> VkResult;
    type PfnQueueWaitIdle = unsafe extern "system" fn(VkQueue) -> VkResult;
    type PfnGetDeviceQueue = unsafe extern "system" fn(VkDevice, u32, u32, *mut VkQueue);
    type PfnCreateBuffer = unsafe extern "system" fn(VkDevice, *const VkBufferCreateInfo, *const c_void, *mut VkBuffer) -> VkResult;
    type PfnDestroyBuffer = unsafe extern "system" fn(VkDevice, VkBuffer, *const c_void);
    type PfnGetBufferMemoryRequirements = unsafe extern "system" fn(VkDevice, VkBuffer, *mut VkMemoryRequirements);
    type PfnAllocateMemory = unsafe extern "system" fn(VkDevice, *const VkMemoryAllocateInfo, *const c_void, *mut VkDeviceMemory) -> VkResult;
    type PfnFreeMemory = unsafe extern "system" fn(VkDevice, VkDeviceMemory, *const c_void);
    type PfnBindBufferMemory = unsafe extern "system" fn(VkDevice, VkBuffer, VkDeviceMemory, VkDeviceSize) -> VkResult;
    type PfnMapMemory = unsafe extern "system" fn(VkDevice, VkDeviceMemory, VkDeviceSize, VkDeviceSize, VkFlags, *mut *mut c_void) -> VkResult;
    type PfnUnmapMemory = unsafe extern "system" fn(VkDevice, VkDeviceMemory);
    type PfnFlushMappedMemoryRanges = unsafe extern "system" fn(VkDevice, u32, *const VkMappedMemoryRange) -> VkResult;
    type PfnInvalidateMappedMemoryRanges = unsafe extern "system" fn(VkDevice, u32, *const VkMappedMemoryRange) -> VkResult;
    type PfnCreateShaderModule = unsafe extern "system" fn(VkDevice, *const VkShaderModuleCreateInfo, *const c_void, *mut VkShaderModule) -> VkResult;
    type PfnDestroyShaderModule = unsafe extern "system" fn(VkDevice, VkShaderModule, *const c_void);
    type PfnCreateDescriptorSetLayout = unsafe extern "system" fn(VkDevice, *const VkDescriptorSetLayoutCreateInfo, *const c_void, *mut VkDescriptorSetLayout) -> VkResult;
    type PfnDestroyDescriptorSetLayout = unsafe extern "system" fn(VkDevice, VkDescriptorSetLayout, *const c_void);
    type PfnCreatePipelineLayout = unsafe extern "system" fn(VkDevice, *const VkPipelineLayoutCreateInfo, *const c_void, *mut VkPipelineLayout) -> VkResult;
    type PfnDestroyPipelineLayout = unsafe extern "system" fn(VkDevice, VkPipelineLayout, *const c_void);
    type PfnCreateComputePipelines = unsafe extern "system" fn(VkDevice, u64, u32, *const VkComputePipelineCreateInfo, *const c_void, *mut VkPipeline) -> VkResult;
    type PfnDestroyPipeline = unsafe extern "system" fn(VkDevice, VkPipeline, *const c_void);
    type PfnCreateDescriptorPool = unsafe extern "system" fn(VkDevice, *const VkDescriptorPoolCreateInfo, *const c_void, *mut VkDescriptorPool) -> VkResult;
    type PfnDestroyDescriptorPool = unsafe extern "system" fn(VkDevice, VkDescriptorPool, *const c_void);
    type PfnAllocateDescriptorSets = unsafe extern "system" fn(VkDevice, *const VkDescriptorSetAllocateInfo, *mut VkDescriptorSet) -> VkResult;
    type PfnFreeDescriptorSets = unsafe extern "system" fn(VkDevice, VkDescriptorPool, u32, *const VkDescriptorSet) -> VkResult;
    type PfnUpdateDescriptorSets = unsafe extern "system" fn(VkDevice, u32, *const VkWriteDescriptorSet, u32, *const c_void);
    type PfnCreateCommandPool = unsafe extern "system" fn(VkDevice, *const VkCommandPoolCreateInfo, *const c_void, *mut VkCommandPool) -> VkResult;
    type PfnDestroyCommandPool = unsafe extern "system" fn(VkDevice, VkCommandPool, *const c_void);
    type PfnAllocateCommandBuffers = unsafe extern "system" fn(VkDevice, *const VkCommandBufferAllocateInfo, *mut VkCommandBuffer) -> VkResult;
    type PfnResetCommandBuffer = unsafe extern "system" fn(VkCommandBuffer, VkFlags) -> VkResult;
    type PfnBeginCommandBuffer = unsafe extern "system" fn(VkCommandBuffer, *const VkCommandBufferBeginInfo) -> VkResult;
    type PfnEndCommandBuffer = unsafe extern "system" fn(VkCommandBuffer) -> VkResult;
    type PfnCmdBindPipeline = unsafe extern "system" fn(VkCommandBuffer, u32, VkPipeline);
    type PfnCmdBindDescriptorSets = unsafe extern "system" fn(VkCommandBuffer, u32, VkPipelineLayout, u32, u32, *const VkDescriptorSet, u32, *const u32);
    type PfnCmdPushConstants = unsafe extern "system" fn(VkCommandBuffer, VkPipelineLayout, VkFlags, u32, u32, *const c_void);
    type PfnCmdDispatch = unsafe extern "system" fn(VkCommandBuffer, u32, u32, u32);
    type PfnCmdPipelineBarrier = unsafe extern "system" fn(
        VkCommandBuffer,
        VkFlags,
        VkFlags,
        VkFlags,
        u32,
        *const VkMemoryBarrier,
        u32,
        *const c_void,
        u32,
        *const c_void,
    );
    type PfnCreateFence = unsafe extern "system" fn(VkDevice, *const VkFenceCreateInfo, *const c_void, *mut VkFence) -> VkResult;
    type PfnDestroyFence = unsafe extern "system" fn(VkDevice, VkFence, *const c_void);
    type PfnWaitForFences = unsafe extern "system" fn(VkDevice, u32, *const VkFence, VkBool32, u64) -> VkResult;
    type PfnResetFences = unsafe extern "system" fn(VkDevice, u32, *const VkFence) -> VkResult;
    type PfnQueueSubmit = unsafe extern "system" fn(VkQueue, u32, *const VkSubmitInfo, VkFence) -> VkResult;

    struct DeviceFns {
        destroy_device: PfnDestroyDevice,
        device_wait_idle: PfnDeviceWaitIdle,
        queue_wait_idle: PfnQueueWaitIdle,
        get_device_queue: PfnGetDeviceQueue,
        create_buffer: PfnCreateBuffer,
        destroy_buffer: PfnDestroyBuffer,
        get_buffer_mem_reqs: PfnGetBufferMemoryRequirements,
        allocate_memory: PfnAllocateMemory,
        free_memory: PfnFreeMemory,
        bind_buffer_memory: PfnBindBufferMemory,
        map_memory: PfnMapMemory,
        unmap_memory: PfnUnmapMemory,
        flush_mapped_ranges: PfnFlushMappedMemoryRanges,
        invalidate_mapped_ranges: PfnInvalidateMappedMemoryRanges,
        create_shader_module: PfnCreateShaderModule,
        destroy_shader_module: PfnDestroyShaderModule,
        create_desc_set_layout: PfnCreateDescriptorSetLayout,
        destroy_desc_set_layout: PfnDestroyDescriptorSetLayout,
        create_pipeline_layout: PfnCreatePipelineLayout,
        destroy_pipeline_layout: PfnDestroyPipelineLayout,
        create_compute_pipelines: PfnCreateComputePipelines,
        destroy_pipeline: PfnDestroyPipeline,
        create_desc_pool: PfnCreateDescriptorPool,
        destroy_desc_pool: PfnDestroyDescriptorPool,
        alloc_desc_sets: PfnAllocateDescriptorSets,
        free_desc_sets: PfnFreeDescriptorSets,
        update_desc_sets: PfnUpdateDescriptorSets,
        create_cmd_pool: PfnCreateCommandPool,
        destroy_cmd_pool: PfnDestroyCommandPool,
        alloc_cmd_buffers: PfnAllocateCommandBuffers,
        reset_cmd_buffer: PfnResetCommandBuffer,
        begin_cmd_buffer: PfnBeginCommandBuffer,
        end_cmd_buffer: PfnEndCommandBuffer,
        cmd_bind_pipeline: PfnCmdBindPipeline,
        cmd_bind_desc_sets: PfnCmdBindDescriptorSets,
        cmd_push_constants: PfnCmdPushConstants,
        cmd_dispatch: PfnCmdDispatch,
        cmd_pipeline_barrier: PfnCmdPipelineBarrier,
        create_fence: PfnCreateFence,
        destroy_fence: PfnDestroyFence,
        wait_for_fences: PfnWaitForFences,
        reset_fences: PfnResetFences,
        queue_submit: PfnQueueSubmit,
    }

    struct ComputePipelineBundle {
        shader: VkShaderModule,
        set_layout: VkDescriptorSetLayout,
        pipeline_layout: VkPipelineLayout,
        pipeline: VkPipeline,
        binding_count: u32,
        push_bytes: u32,
    }

    struct HostBuffer {
        device: VkDevice,
        destroy_buffer: PfnDestroyBuffer,
        free_memory: PfnFreeMemory,
        buffer: VkBuffer,
        memory: VkDeviceMemory,
        size: VkDeviceSize,
        coherent: bool,
        leaked: AtomicBool,
    }

    impl HostBuffer {
        #[inline]
        fn leak(&self) {
            self.leaked.store(true, Ordering::Release);
        }
    }

    impl Drop for HostBuffer {
        fn drop(&mut self) {
            if self.leaked.load(Ordering::Acquire) {
                return;
            }
            unsafe {
                if self.buffer != 0 {
                    (self.destroy_buffer)(self.device, self.buffer, ptr::null());
                }
                if self.memory != 0 {
                    (self.free_memory)(self.device, self.memory, ptr::null());
                }
            }
        }
    }

    pub struct VulkanEngine {
        lib_handle: *mut c_void,
        destroy_instance: PfnDestroyInstance,
        instance: VkInstance,
        device: VkDevice,
        queue: VkQueue,
        mem_props: VkPhysicalDeviceMemoryProperties,
        fns: DeviceFns,
        cmd_pool: VkCommandPool,
        cmd_buf: VkCommandBuffer,
        desc_pool: VkDescriptorPool,
        fence: VkFence,
        pipe_stats: ComputePipelineBundle,
        pipe_resize: ComputePipelineBundle,
        pipe_q8: ComputePipelineBundle,
        poisoned: AtomicBool,
    }

    // SAFETY: Protected behind a global `Mutex` inside `OnceLock`.
    unsafe impl Send for VulkanEngine {}

    impl Drop for VulkanEngine {
        fn drop(&mut self) {
            unsafe {
                let idle_res = (self.fns.device_wait_idle)(self.device);
                if self.poisoned.load(Ordering::Acquire) && idle_res != VK_SUCCESS {
                    // Device never went idle after a hung dispatch; avoid UAF during teardown.
                    return;
                }
                for p in [&self.pipe_stats, &self.pipe_resize, &self.pipe_q8] {
                    if p.pipeline != 0 {
                        (self.fns.destroy_pipeline)(self.device, p.pipeline, ptr::null());
                    }
                    if p.pipeline_layout != 0 {
                        (self.fns.destroy_pipeline_layout)(self.device, p.pipeline_layout, ptr::null());
                    }
                    if p.set_layout != 0 {
                        (self.fns.destroy_desc_set_layout)(self.device, p.set_layout, ptr::null());
                    }
                    if p.shader != 0 {
                        (self.fns.destroy_shader_module)(self.device, p.shader, ptr::null());
                    }
                }
                if self.fence != 0 {
                    (self.fns.destroy_fence)(self.device, self.fence, ptr::null());
                }
                if self.desc_pool != 0 {
                    (self.fns.destroy_desc_pool)(self.device, self.desc_pool, ptr::null());
                }
                if self.cmd_pool != 0 {
                    (self.fns.destroy_cmd_pool)(self.device, self.cmd_pool, ptr::null());
                }
                if !self.device.is_null() {
                    (self.fns.destroy_device)(self.device, ptr::null());
                }
                if !self.instance.is_null() {
                    (self.destroy_instance)(self.instance, ptr::null());
                }
                if !self.lib_handle.is_null() {
                    dlclose(self.lib_handle);
                }
            }
        }
    }

    unsafe fn load_inst_fn<T>(gipa: PfnGetInstanceProcAddr, inst: VkInstance, name: &[u8]) -> Option<T> {
        let p = unsafe { gipa(inst, name.as_ptr() as *const c_char) };
        if p.is_null() { None } else { Some(unsafe { core::mem::transmute_copy(&p) }) }
    }

    unsafe fn load_dev_fn<T>(gdpa: PfnGetDeviceProcAddr, dev: VkDevice, name: &[u8]) -> Option<T> {
        let p = unsafe { gdpa(dev, name.as_ptr() as *const c_char) };
        if p.is_null() { None } else { Some(unsafe { core::mem::transmute_copy(&p) }) }
    }

    fn device_type_label(dt: u32) -> &'static str {
        match dt {
            1 => "integrated_gpu",
            2 => "discrete_gpu",
            3 => "virtual_gpu",
            4 => "cpu_software",
            _ => "other",
        }
    }

    fn device_type_rank(dt: u32) -> u32 {
        match dt {
            2 => 4, // Discrete GPU
            1 => 3, // Integrated GPU (Adreno / Mali / Immortalis)
            3 => 2, // Virtual GPU
            4 => 1, // CPU (SwiftShader)
            _ => 0,
        }
    }

    fn build_pipeline(
        device: VkDevice,
        fns: &DeviceFns,
        spv_bytes: &[u8],
        binding_count: u32,
        push_bytes: u32,
    ) -> Option<ComputePipelineBundle> {
        if !validate_embedded_spirv(spv_bytes) {
            return None;
        }
        let mut words = Vec::with_capacity(spv_bytes.len() / 4);
        for chunk in spv_bytes.chunks_exact(4) {
            words.push(u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
        }

        let mut shader: VkShaderModule = 0;
        let sm_ci = VkShaderModuleCreateInfo {
            s_type: VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            p_next: ptr::null(),
            flags: 0,
            code_size: words.len() * 4,
            p_code: words.as_ptr(),
        };
        if unsafe { (fns.create_shader_module)(device, &sm_ci, ptr::null(), &mut shader) } != VK_SUCCESS {
            return None;
        }

        let mut bindings = Vec::with_capacity(binding_count as usize);
        for b in 0..binding_count {
            bindings.push(VkDescriptorSetLayoutBinding {
                binding: b,
                descriptor_type: VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                descriptor_count: 1,
                stage_flags: VK_SHADER_STAGE_COMPUTE_BIT,
                p_immutable_samplers: ptr::null(),
            });
        }
        let mut set_layout: VkDescriptorSetLayout = 0;
        let dsl_ci = VkDescriptorSetLayoutCreateInfo {
            s_type: VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            p_next: ptr::null(),
            flags: 0,
            binding_count,
            p_bindings: bindings.as_ptr(),
        };
        if unsafe { (fns.create_desc_set_layout)(device, &dsl_ci, ptr::null(), &mut set_layout) } != VK_SUCCESS {
            unsafe { (fns.destroy_shader_module)(device, shader, ptr::null()) };
            return None;
        }

        let pc_range = VkPushConstantRange {
            stage_flags: VK_SHADER_STAGE_COMPUTE_BIT,
            offset: 0,
            size: push_bytes,
        };
        let mut pipeline_layout: VkPipelineLayout = 0;
        let pl_ci = VkPipelineLayoutCreateInfo {
            s_type: VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
            p_next: ptr::null(),
            flags: 0,
            set_layout_count: 1,
            p_set_layouts: &set_layout,
            push_constant_range_count: if push_bytes > 0 { 1 } else { 0 },
            p_push_constant_ranges: if push_bytes > 0 { &pc_range } else { ptr::null() },
        };
        if unsafe { (fns.create_pipeline_layout)(device, &pl_ci, ptr::null(), &mut pipeline_layout) } != VK_SUCCESS {
            unsafe {
                (fns.destroy_desc_set_layout)(device, set_layout, ptr::null());
                (fns.destroy_shader_module)(device, shader, ptr::null());
            }
            return None;
        }

        let entry = b"main\0";
        let cp_ci = VkComputePipelineCreateInfo {
            s_type: VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
            p_next: ptr::null(),
            flags: 0,
            stage: VkPipelineShaderStageCreateInfo {
                s_type: VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
                stage: VK_SHADER_STAGE_COMPUTE_BIT,
                module: shader,
                p_name: entry.as_ptr() as *const c_char,
                p_specialization_info: ptr::null(),
            },
            layout: pipeline_layout,
            base_pipeline_handle: 0,
            base_pipeline_index: -1,
        };
        let mut pipeline: VkPipeline = 0;
        if unsafe { (fns.create_compute_pipelines)(device, 0, 1, &cp_ci, ptr::null(), &mut pipeline) } != VK_SUCCESS {
            unsafe {
                (fns.destroy_pipeline_layout)(device, pipeline_layout, ptr::null());
                (fns.destroy_desc_set_layout)(device, set_layout, ptr::null());
                (fns.destroy_shader_module)(device, shader, ptr::null());
            }
            return None;
        }

        Some(ComputePipelineBundle {
            shader,
            set_layout,
            pipeline_layout,
            pipeline,
            binding_count,
            push_bytes,
        })
    }

    impl VulkanEngine {
        pub fn try_init() -> (Option<Self>, VulkanComputeInfo) {
            let mut info = VulkanComputeInfo::default();
            let lib = unsafe { dlopen(b"libvulkan.so\0".as_ptr() as *const c_char, RTLD_LAZY | RTLD_LOCAL) };
            if lib.is_null() {
                return (None, info);
            }
            let gipa_ptr = unsafe { dlsym(lib, b"vkGetInstanceProcAddr\0".as_ptr() as *const c_char) };
            if gipa_ptr.is_null() {
                unsafe { dlclose(lib) };
                return (None, info);
            }
            let gipa: PfnGetInstanceProcAddr = unsafe { core::mem::transmute(gipa_ptr) };

            let Some(create_instance) = (unsafe { load_inst_fn::<PfnCreateInstance>(gipa, ptr::null_mut(), b"vkCreateInstance\0") }) else {
                unsafe { dlclose(lib) };
                return (None, info);
            };

            let app_name = b"SolNextKernel\0";
            let engine_name = b"SolComputeV6\0";
            let app_info = VkApplicationInfo {
                s_type: VK_STRUCTURE_TYPE_APPLICATION_INFO,
                p_next: ptr::null(),
                p_application_name: app_name.as_ptr() as *const c_char,
                application_version: 930,
                p_engine_name: engine_name.as_ptr() as *const c_char,
                engine_version: 600,
                api_version: VK_API_VERSION_1_1,
            };
            let inst_ci = VkInstanceCreateInfo {
                s_type: VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
                p_application_info: &app_info,
                enabled_layer_count: 0,
                pp_enabled_layer_names: ptr::null(),
                enabled_extension_count: 0,
                pp_enabled_extension_names: ptr::null(),
            };
            let mut instance: VkInstance = ptr::null_mut();
            if unsafe { create_instance(&inst_ci, ptr::null(), &mut instance) } != VK_SUCCESS || instance.is_null() {
                unsafe { dlclose(lib) };
                return (None, info);
            }

            let cleanup_inst = |inst: VkInstance, di: Option<PfnDestroyInstance>, lib_h: *mut c_void| {
                unsafe {
                    if let Some(f) = di {
                        f(inst, ptr::null());
                    }
                    dlclose(lib_h);
                }
            };

            let destroy_instance = unsafe { load_inst_fn::<PfnDestroyInstance>(gipa, instance, b"vkDestroyInstance\0") };
            let enum_phys = unsafe { load_inst_fn::<PfnEnumeratePhysicalDevices>(gipa, instance, b"vkEnumeratePhysicalDevices\0") };
            let get_props = unsafe { load_inst_fn::<PfnGetPhysicalDeviceProperties>(gipa, instance, b"vkGetPhysicalDeviceProperties\0") };
            let get_props2 = unsafe { load_inst_fn::<PfnGetPhysicalDeviceProperties2>(gipa, instance, b"vkGetPhysicalDeviceProperties2\0") };
            let get_mem_props = unsafe { load_inst_fn::<PfnGetPhysicalDeviceMemoryProperties>(gipa, instance, b"vkGetPhysicalDeviceMemoryProperties\0") };
            let get_qf_props = unsafe { load_inst_fn::<PfnGetPhysicalDeviceQueueFamilyProperties>(gipa, instance, b"vkGetPhysicalDeviceQueueFamilyProperties\0") };
            let create_device = unsafe { load_inst_fn::<PfnCreateDevice>(gipa, instance, b"vkCreateDevice\0") };
            let get_dev_proc = unsafe { load_inst_fn::<PfnGetDeviceProcAddr>(gipa, instance, b"vkGetDeviceProcAddr\0") };

            let (Some(destroy_instance), Some(enum_phys), Some(get_props), Some(get_mem_props), Some(get_qf_props), Some(create_device), Some(get_dev_proc)) =
                (destroy_instance, enum_phys, get_props, get_mem_props, get_qf_props, create_device, get_dev_proc)
            else {
                cleanup_inst(instance, destroy_instance, lib);
                return (None, info);
            };

            let mut dev_count = 0u32;
            if unsafe { enum_phys(instance, &mut dev_count, ptr::null_mut()) } != VK_SUCCESS || dev_count == 0 {
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }
            let mut phys_devs = vec![ptr::null_mut(); dev_count as usize];
            if unsafe { enum_phys(instance, &mut dev_count, phys_devs.as_mut_ptr()) } != VK_SUCCESS {
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            // Pick best physical device with a compute-capable queue family
            let mut best: Option<(VkPhysicalDevice, u32, VkPhysicalDeviceProperties, u32)> = None;
            for &pd in &phys_devs {
                if pd.is_null() {
                    continue;
                }
                let mut props: VkPhysicalDeviceProperties = unsafe { core::mem::zeroed() };
                unsafe { get_props(pd, &mut props) };
                let mut qf_count = 0u32;
                unsafe { get_qf_props(pd, &mut qf_count, ptr::null_mut()) };
                if qf_count == 0 {
                    continue;
                }
                let mut qfs = vec![unsafe { core::mem::zeroed::<VkQueueFamilyProperties>() }; qf_count as usize];
                unsafe { get_qf_props(pd, &mut qf_count, qfs.as_mut_ptr()) };
                let Some((qf_idx, _)) = qfs
                    .iter()
                    .enumerate()
                    .find(|(_, q)| (q.queue_flags & VK_QUEUE_COMPUTE_BIT) != 0 && q.queue_count > 0)
                else {
                    continue;
                };
                let rank = device_type_rank(props.device_type);
                if best.as_ref().is_none_or(|b| rank > b.3) {
                    best = Some((pd, qf_idx as u32, props, rank));
                }
            }

            let Some((phys_dev, qf_index, props, _)) = best else {
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            };

            let name_len = props.device_name.iter().position(|&b| b == 0).unwrap_or(props.device_name.len());
            info.available = true;
            info.device_name = String::from_utf8_lossy(&props.device_name[..name_len]).into_owned();
            info.device_type = device_type_label(props.device_type);
            info.is_hardware_gpu = props.device_type == 1 || props.device_type == 2;
            let maj = (props.api_version >> 22) & 0x7F;
            let min = (props.api_version >> 12) & 0x3FF;
            let pat = props.api_version & 0xFFF;
            info.api_version = format!("{maj}.{min}.{pat}");
            info.max_workgroup_invocations = props.limits.max_compute_work_group_invocations;
            info.max_workgroup_size = props.limits.max_compute_work_group_size;

            // Query Vulkan 1.1 subgroup properties if supported
            if props.api_version >= VK_API_VERSION_1_1
                && let Some(gp2) = get_props2
            {
                let mut sg = VkPhysicalDeviceSubgroupProperties {
                    s_type: VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES,
                    p_next: ptr::null_mut(),
                    subgroup_size: 0,
                    supported_stages: 0,
                    supported_operations: 0,
                    quad_operations_in_all_stages: 0,
                };
                let mut props2 = VkPhysicalDeviceProperties2 {
                    s_type: VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2,
                    p_next: (&mut sg as *mut VkPhysicalDeviceSubgroupProperties) as *mut c_void,
                    properties: unsafe { core::mem::zeroed() },
                };
                unsafe { gp2(phys_dev, &mut props2) };
                info.subgroup_size = sg.subgroup_size;
                info.subgroup_compute_supported = (sg.supported_stages & VK_SHADER_STAGE_COMPUTE_BIT) != 0;
            }

            let mut mem_props: VkPhysicalDeviceMemoryProperties = unsafe { core::mem::zeroed() };
            unsafe { get_mem_props(phys_dev, &mut mem_props) };

            let priority = 1.0f32;
            let q_ci = VkDeviceQueueCreateInfo {
                s_type: VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
                queue_family_index: qf_index,
                queue_count: 1,
                p_queue_priorities: &priority,
            };
            let dev_ci = VkDeviceCreateInfo {
                s_type: VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
                queue_create_info_count: 1,
                p_queue_create_infos: &q_ci,
                enabled_layer_count: 0,
                pp_enabled_layer_names: ptr::null(),
                enabled_extension_count: 0,
                pp_enabled_extension_names: ptr::null(),
                p_enabled_features: ptr::null(),
            };
            let mut device: VkDevice = ptr::null_mut();
            if unsafe { create_device(phys_dev, &dev_ci, ptr::null(), &mut device) } != VK_SUCCESS || device.is_null() {
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            let destroy_device_fn = unsafe {
                load_dev_fn::<PfnDestroyDevice>(get_dev_proc, device, b"vkDestroyDevice\0")
            };
            let Some(fns) = (|| -> Option<DeviceFns> {
                let destroy_device = destroy_device_fn?;
                unsafe {
                    Some(DeviceFns {
                        destroy_device,
                        device_wait_idle: load_dev_fn(get_dev_proc, device, b"vkDeviceWaitIdle\0")?,
                        queue_wait_idle: load_dev_fn(get_dev_proc, device, b"vkQueueWaitIdle\0")?,
                        get_device_queue: load_dev_fn(get_dev_proc, device, b"vkGetDeviceQueue\0")?,
                        create_buffer: load_dev_fn(get_dev_proc, device, b"vkCreateBuffer\0")?,
                        destroy_buffer: load_dev_fn(get_dev_proc, device, b"vkDestroyBuffer\0")?,
                        get_buffer_mem_reqs: load_dev_fn(get_dev_proc, device, b"vkGetBufferMemoryRequirements\0")?,
                        allocate_memory: load_dev_fn(get_dev_proc, device, b"vkAllocateMemory\0")?,
                        free_memory: load_dev_fn(get_dev_proc, device, b"vkFreeMemory\0")?,
                        bind_buffer_memory: load_dev_fn(get_dev_proc, device, b"vkBindBufferMemory\0")?,
                        map_memory: load_dev_fn(get_dev_proc, device, b"vkMapMemory\0")?,
                        unmap_memory: load_dev_fn(get_dev_proc, device, b"vkUnmapMemory\0")?,
                        flush_mapped_ranges: load_dev_fn(get_dev_proc, device, b"vkFlushMappedMemoryRanges\0")?,
                        invalidate_mapped_ranges: load_dev_fn(get_dev_proc, device, b"vkInvalidateMappedMemoryRanges\0")?,
                        create_shader_module: load_dev_fn(get_dev_proc, device, b"vkCreateShaderModule\0")?,
                        destroy_shader_module: load_dev_fn(get_dev_proc, device, b"vkDestroyShaderModule\0")?,
                        create_desc_set_layout: load_dev_fn(get_dev_proc, device, b"vkCreateDescriptorSetLayout\0")?,
                        destroy_desc_set_layout: load_dev_fn(get_dev_proc, device, b"vkDestroyDescriptorSetLayout\0")?,
                        create_pipeline_layout: load_dev_fn(get_dev_proc, device, b"vkCreatePipelineLayout\0")?,
                        destroy_pipeline_layout: load_dev_fn(get_dev_proc, device, b"vkDestroyPipelineLayout\0")?,
                        create_compute_pipelines: load_dev_fn(get_dev_proc, device, b"vkCreateComputePipelines\0")?,
                        destroy_pipeline: load_dev_fn(get_dev_proc, device, b"vkDestroyPipeline\0")?,
                        create_desc_pool: load_dev_fn(get_dev_proc, device, b"vkCreateDescriptorPool\0")?,
                        destroy_desc_pool: load_dev_fn(get_dev_proc, device, b"vkDestroyDescriptorPool\0")?,
                        alloc_desc_sets: load_dev_fn(get_dev_proc, device, b"vkAllocateDescriptorSets\0")?,
                        free_desc_sets: load_dev_fn(get_dev_proc, device, b"vkFreeDescriptorSets\0")?,
                        update_desc_sets: load_dev_fn(get_dev_proc, device, b"vkUpdateDescriptorSets\0")?,
                        create_cmd_pool: load_dev_fn(get_dev_proc, device, b"vkCreateCommandPool\0")?,
                        destroy_cmd_pool: load_dev_fn(get_dev_proc, device, b"vkDestroyCommandPool\0")?,
                        alloc_cmd_buffers: load_dev_fn(get_dev_proc, device, b"vkAllocateCommandBuffers\0")?,
                        reset_cmd_buffer: load_dev_fn(get_dev_proc, device, b"vkResetCommandBuffer\0")?,
                        begin_cmd_buffer: load_dev_fn(get_dev_proc, device, b"vkBeginCommandBuffer\0")?,
                        end_cmd_buffer: load_dev_fn(get_dev_proc, device, b"vkEndCommandBuffer\0")?,
                        cmd_bind_pipeline: load_dev_fn(get_dev_proc, device, b"vkCmdBindPipeline\0")?,
                        cmd_bind_desc_sets: load_dev_fn(get_dev_proc, device, b"vkCmdBindDescriptorSets\0")?,
                        cmd_push_constants: load_dev_fn(get_dev_proc, device, b"vkCmdPushConstants\0")?,
                        cmd_dispatch: load_dev_fn(get_dev_proc, device, b"vkCmdDispatch\0")?,
                        cmd_pipeline_barrier: load_dev_fn(get_dev_proc, device, b"vkCmdPipelineBarrier\0")?,
                        create_fence: load_dev_fn(get_dev_proc, device, b"vkCreateFence\0")?,
                        destroy_fence: load_dev_fn(get_dev_proc, device, b"vkDestroyFence\0")?,
                        wait_for_fences: load_dev_fn(get_dev_proc, device, b"vkWaitForFences\0")?,
                        reset_fences: load_dev_fn(get_dev_proc, device, b"vkResetFences\0")?,
                        queue_submit: load_dev_fn(get_dev_proc, device, b"vkQueueSubmit\0")?,
                    })
                }
            })() else {
                // Always destroy VkDevice before vkDestroyInstance (VUID-vkDestroyInstance-instance-00629).
                if let Some(destroy_device) = destroy_device_fn {
                    unsafe { destroy_device(device, ptr::null()) };
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            };

            let mut queue: VkQueue = ptr::null_mut();
            unsafe { (fns.get_device_queue)(device, qf_index, 0, &mut queue) };

            let mut cmd_pool: VkCommandPool = 0;
            let cp_ci = VkCommandPoolCreateInfo {
                s_type: VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                p_next: ptr::null(),
                flags: VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
                queue_family_index: qf_index,
            };
            if unsafe { (fns.create_cmd_pool)(device, &cp_ci, ptr::null(), &mut cmd_pool) } != VK_SUCCESS {
                unsafe { (fns.destroy_device)(device, ptr::null()) };
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            let mut cmd_buf: VkCommandBuffer = ptr::null_mut();
            let cb_ai = VkCommandBufferAllocateInfo {
                s_type: VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                p_next: ptr::null(),
                command_pool: cmd_pool,
                level: VK_COMMAND_BUFFER_LEVEL_PRIMARY,
                command_buffer_count: 1,
            };
            if unsafe { (fns.alloc_cmd_buffers)(device, &cb_ai, &mut cmd_buf) } != VK_SUCCESS {
                unsafe {
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            let pool_size = VkDescriptorPoolSize {
                descriptor_type: VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                descriptor_count: 32,
            };
            let dp_ci = VkDescriptorPoolCreateInfo {
                s_type: VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                p_next: ptr::null(),
                flags: VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT,
                max_sets: 8,
                pool_size_count: 1,
                p_pool_sizes: &pool_size,
            };
            let mut desc_pool: VkDescriptorPool = 0;
            if unsafe { (fns.create_desc_pool)(device, &dp_ci, ptr::null(), &mut desc_pool) } != VK_SUCCESS {
                unsafe {
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            let f_ci = VkFenceCreateInfo {
                s_type: VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
            };
            let mut fence: VkFence = 0;
            if unsafe { (fns.create_fence)(device, &f_ci, ptr::null(), &mut fence) } != VK_SUCCESS {
                unsafe {
                    (fns.destroy_desc_pool)(device, desc_pool, ptr::null());
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            }

            let Some(pipe_stats) = build_pipeline(device, &fns, SHADER_RGBA_FRAME_STATS_SPV, 3, 20) else {
                unsafe {
                    (fns.destroy_fence)(device, fence, ptr::null());
                    (fns.destroy_desc_pool)(device, desc_pool, ptr::null());
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            };
            let Some(pipe_resize) = build_pipeline(device, &fns, SHADER_RGBA_RESIZE_CROP_SPV, 2, 40) else {
                unsafe {
                    (fns.destroy_pipeline)(device, pipe_stats.pipeline, ptr::null());
                    (fns.destroy_pipeline_layout)(device, pipe_stats.pipeline_layout, ptr::null());
                    (fns.destroy_desc_set_layout)(device, pipe_stats.set_layout, ptr::null());
                    (fns.destroy_shader_module)(device, pipe_stats.shader, ptr::null());
                    (fns.destroy_fence)(device, fence, ptr::null());
                    (fns.destroy_desc_pool)(device, desc_pool, ptr::null());
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            };
            let Some(pipe_q8) = build_pipeline(device, &fns, SHADER_Q8_MATMUL_SPV, 4, 16) else {
                unsafe {
                    for p in [&pipe_stats, &pipe_resize] {
                        (fns.destroy_pipeline)(device, p.pipeline, ptr::null());
                        (fns.destroy_pipeline_layout)(device, p.pipeline_layout, ptr::null());
                        (fns.destroy_desc_set_layout)(device, p.set_layout, ptr::null());
                        (fns.destroy_shader_module)(device, p.shader, ptr::null());
                    }
                    (fns.destroy_fence)(device, fence, ptr::null());
                    (fns.destroy_desc_pool)(device, desc_pool, ptr::null());
                    (fns.destroy_cmd_pool)(device, cmd_pool, ptr::null());
                    (fns.destroy_device)(device, ptr::null());
                }
                cleanup_inst(instance, Some(destroy_instance), lib);
                return (None, info);
            };

            info.pipelines_ready = true;
            let engine = VulkanEngine {
                lib_handle: lib,
                destroy_instance,
                instance,
                device,
                queue,
                mem_props,
                fns,
                cmd_pool,
                cmd_buf,
                desc_pool,
                fence,
                pipe_stats,
                pipe_resize,
                pipe_q8,
                poisoned: AtomicBool::new(false),
            };
            (Some(engine), info)
        }

        fn find_memory_type(&self, type_bits: u32, required: VkFlags) -> Option<(u32, bool)> {
            let count = self.mem_props.memory_type_count.min(32);
            // First try host-visible + host-coherent
            let preferred = required | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            for i in 0..count {
                if (type_bits & (1 << i)) != 0
                    && (self.mem_props.memory_types[i as usize].property_flags & preferred) == preferred
                {
                    return Some((i, true));
                }
            }
            for i in 0..count {
                if (type_bits & (1 << i)) != 0
                    && (self.mem_props.memory_types[i as usize].property_flags & required) == required
                {
                    return Some((i, false));
                }
            }
            None
        }

        fn create_host_buffer(&self, size: usize) -> Option<HostBuffer> {
            let alloc_sz = size.max(16) as VkDeviceSize;
            let b_ci = VkBufferCreateInfo {
                s_type: VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                p_next: ptr::null(),
                flags: 0,
                size: alloc_sz,
                usage: VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                sharing_mode: VK_SHARING_MODE_EXCLUSIVE,
                queue_family_index_count: 0,
                p_queue_family_indices: ptr::null(),
            };
            let mut buffer: VkBuffer = 0;
            if unsafe { (self.fns.create_buffer)(self.device, &b_ci, ptr::null(), &mut buffer) } != VK_SUCCESS {
                return None;
            }
            let mut reqs = VkMemoryRequirements { size: 0, alignment: 0, memory_type_bits: 0 };
            unsafe { (self.fns.get_buffer_mem_reqs)(self.device, buffer, &mut reqs) };
            let Some((mem_idx, coherent)) =
                self.find_memory_type(reqs.memory_type_bits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)
            else {
                unsafe { (self.fns.destroy_buffer)(self.device, buffer, ptr::null()) };
                return None;
            };
            let a_ci = VkMemoryAllocateInfo {
                s_type: VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                p_next: ptr::null(),
                allocation_size: reqs.size,
                memory_type_index: mem_idx,
            };
            let mut memory: VkDeviceMemory = 0;
            if unsafe { (self.fns.allocate_memory)(self.device, &a_ci, ptr::null(), &mut memory) } != VK_SUCCESS {
                unsafe { (self.fns.destroy_buffer)(self.device, buffer, ptr::null()) };
                return None;
            }
            if unsafe { (self.fns.bind_buffer_memory)(self.device, buffer, memory, 0) } != VK_SUCCESS {
                unsafe {
                    (self.fns.free_memory)(self.device, memory, ptr::null());
                    (self.fns.destroy_buffer)(self.device, buffer, ptr::null());
                }
                return None;
            }
            Some(HostBuffer {
                device: self.device,
                destroy_buffer: self.fns.destroy_buffer,
                free_memory: self.fns.free_memory,
                buffer,
                memory,
                size: alloc_sz,
                coherent,
                leaked: AtomicBool::new(false),
            })
        }

        fn upload_buffer(&self, hb: &HostBuffer, data: &[u8]) -> bool {
            if data.len() as u64 > hb.size {
                return false;
            }
            let mut mapped: *mut c_void = ptr::null_mut();
            if unsafe { (self.fns.map_memory)(self.device, hb.memory, 0, VK_WHOLE_SIZE, 0, &mut mapped) } != VK_SUCCESS
                || mapped.is_null()
            {
                return false;
            }
            unsafe {
                ptr::copy_nonoverlapping(data.as_ptr(), mapped as *mut u8, data.len());
                if !hb.coherent {
                    let range = VkMappedMemoryRange {
                        s_type: VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                        p_next: ptr::null(),
                        memory: hb.memory,
                        offset: 0,
                        size: VK_WHOLE_SIZE,
                    };
                    let _ = (self.fns.flush_mapped_ranges)(self.device, 1, &range);
                }
                (self.fns.unmap_memory)(self.device, hb.memory);
            }
            true
        }

        fn download_buffer(&self, hb: &HostBuffer, out: &mut [u8]) -> bool {
            if out.len() as u64 > hb.size {
                return false;
            }
            let mut mapped: *mut c_void = ptr::null_mut();
            if unsafe { (self.fns.map_memory)(self.device, hb.memory, 0, VK_WHOLE_SIZE, 0, &mut mapped) } != VK_SUCCESS
                || mapped.is_null()
            {
                return false;
            }
            unsafe {
                if !hb.coherent {
                    let range = VkMappedMemoryRange {
                        s_type: VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
                        p_next: ptr::null(),
                        memory: hb.memory,
                        offset: 0,
                        size: VK_WHOLE_SIZE,
                    };
                    let _ = (self.fns.invalidate_mapped_ranges)(self.device, 1, &range);
                }
                ptr::copy_nonoverlapping(mapped as *const u8, out.as_mut_ptr(), out.len());
                (self.fns.unmap_memory)(self.device, hb.memory);
            }
            true
        }

        fn run_compute(
            &self,
            bundle: &ComputePipelineBundle,
            buffers: &[&HostBuffer],
            push_data: &[u8],
            gx: u32,
            gy: u32,
            gz: u32,
        ) -> bool {
            if self.poisoned.load(Ordering::Acquire) {
                return false;
            }
            if buffers.len() != bundle.binding_count as usize || push_data.len() != bundle.push_bytes as usize {
                return false;
            }
            let ds_ai = VkDescriptorSetAllocateInfo {
                s_type: VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                p_next: ptr::null(),
                descriptor_pool: self.desc_pool,
                descriptor_set_count: 1,
                p_set_layouts: &bundle.set_layout,
            };
            let mut desc_set: VkDescriptorSet = 0;
            if unsafe { (self.fns.alloc_desc_sets)(self.device, &ds_ai, &mut desc_set) } != VK_SUCCESS {
                return false;
            }

            let mut buf_infos = Vec::with_capacity(buffers.len());
            for hb in buffers {
                buf_infos.push(VkDescriptorBufferInfo {
                    buffer: hb.buffer,
                    offset: 0,
                    range: hb.size,
                });
            }
            let mut writes = Vec::with_capacity(buffers.len());
            for i in 0..buffers.len() {
                writes.push(VkWriteDescriptorSet {
                    s_type: VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                    p_next: ptr::null(),
                    dst_set: desc_set,
                    dst_binding: i as u32,
                    dst_array_element: 0,
                    descriptor_count: 1,
                    descriptor_type: VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    p_image_info: ptr::null(),
                    p_buffer_info: &buf_infos[i],
                    p_texel_buffer_view: ptr::null(),
                });
            }
            unsafe { (self.fns.update_desc_sets)(self.device, writes.len() as u32, writes.as_ptr(), 0, ptr::null()) };

            let recorded = (|| {
                if unsafe { (self.fns.reset_cmd_buffer)(self.cmd_buf, 0) } != VK_SUCCESS {
                    return false;
                }
                let begin = VkCommandBufferBeginInfo {
                    s_type: VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                    p_next: ptr::null(),
                    flags: VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
                    p_inheritance_info: ptr::null(),
                };
                if unsafe { (self.fns.begin_cmd_buffer)(self.cmd_buf, &begin) } != VK_SUCCESS {
                    return false;
                }
                unsafe {
                    (self.fns.cmd_bind_pipeline)(self.cmd_buf, VK_PIPELINE_BIND_POINT_COMPUTE, bundle.pipeline);
                    (self.fns.cmd_bind_desc_sets)(
                        self.cmd_buf,
                        VK_PIPELINE_BIND_POINT_COMPUTE,
                        bundle.pipeline_layout,
                        0,
                        1,
                        &desc_set,
                        0,
                        ptr::null(),
                    );
                    if !push_data.is_empty() {
                        (self.fns.cmd_push_constants)(
                            self.cmd_buf,
                            bundle.pipeline_layout,
                            VK_SHADER_STAGE_COMPUTE_BIT,
                            0,
                            push_data.len() as u32,
                            push_data.as_ptr() as *const c_void,
                        );
                    }
                    (self.fns.cmd_dispatch)(self.cmd_buf, gx, gy, gz);
                    let mem_barrier = VkMemoryBarrier {
                        s_type: VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                        p_next: ptr::null(),
                        src_access_mask: VK_ACCESS_SHADER_WRITE_BIT,
                        dst_access_mask: VK_ACCESS_HOST_READ_BIT,
                    };
                    (self.fns.cmd_pipeline_barrier)(
                        self.cmd_buf,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_HOST_BIT,
                        0,
                        1,
                        &mem_barrier,
                        0,
                        ptr::null(),
                        0,
                        ptr::null(),
                    );
                }
                if unsafe { (self.fns.end_cmd_buffer)(self.cmd_buf) } != VK_SUCCESS {
                    return false;
                }
                unsafe { (self.fns.reset_fences)(self.device, 1, &self.fence) == VK_SUCCESS }
            })();

            if !recorded {
                // Command buffer was never submitted to the GPU, so freeing `desc_set` is safe.
                unsafe {
                    let _ = (self.fns.free_desc_sets)(self.device, self.desc_pool, 1, &desc_set);
                }
                return false;
            }

            let submit = VkSubmitInfo {
                s_type: VK_STRUCTURE_TYPE_SUBMIT_INFO,
                p_next: ptr::null(),
                wait_semaphore_count: 0,
                p_wait_semaphores: ptr::null(),
                p_wait_dst_stage_mask: ptr::null(),
                command_buffer_count: 1,
                p_command_buffers: &self.cmd_buf,
                signal_semaphore_count: 0,
                p_signal_semaphores: ptr::null(),
            };
            let submit_res = unsafe { (self.fns.queue_submit)(self.queue, 1, &submit, self.fence) };
            let outcome = complete_submitted_dispatch(
                submit_res,
                // Bounded 250ms fence wait; on VK_TIMEOUT/error, complete_submitted_dispatch
                // drains the queue/device before releasing descriptors & DMA buffers.
                || unsafe { (self.fns.wait_for_fences)(self.device, 1, &self.fence, 1, 250_000_000) },
                || unsafe { (self.fns.queue_wait_idle)(self.queue) },
                || unsafe { (self.fns.device_wait_idle)(self.device) },
            );

            if outcome.poison_engine {
                self.poisoned.store(true, Ordering::Release);
                ENGINE_POISONED.store(true, Ordering::Release);
            }
            if outcome.safe_to_free_resources {
                unsafe {
                    let _ = (self.fns.free_desc_sets)(self.device, self.desc_pool, 1, &desc_set);
                }
            } else {
                // GPU idle could not be verified: intentionally leak descriptor set and
                // submitted HostBuffers instead of freeing memory under live GPU DMA.
                for hb in buffers {
                    hb.leak();
                }
            }
            outcome.succeeded
        }

        pub fn dispatch_frame_stats(
            &self,
            cur: &[u8],
            prev: Option<&[u8]>,
            width: usize,
            height: usize,
            stride_bytes: usize,
            diff_thresh: u16,
        ) -> Option<(RgbaFrameStats, Option<RgbaFrameDiff>)> {
            let (used_bytes, gx, gy) = super::validate_vk_frame_stats_args(
                cur.len(),
                width,
                height,
                stride_bytes,
            )?;
            let prev_slice = prev.filter(|p| p.len() >= used_bytes);
            let num_wg = (gx as usize).checked_mul(gy as usize)?;
            let out_bytes = num_wg.checked_mul(20)?;

            let buf_cur = self.create_host_buffer(used_bytes)?;
            if !self.upload_buffer(&buf_cur, &cur[..used_bytes]) {
                return None;
            }
            let buf_prev_own = if let Some(p) = prev_slice {
                let b = self.create_host_buffer(used_bytes)?;
                if !self.upload_buffer(&b, &p[..used_bytes]) {
                    return None;
                }
                Some(b)
            } else {
                None
            };
            let buf_prev_ref = buf_prev_own.as_ref().unwrap_or(&buf_cur);
            let buf_out = self.create_host_buffer(out_bytes)?;

            let pc: [u32; 5] = [
                width as u32,
                height as u32,
                (stride_bytes / 4) as u32,
                if prev_slice.is_some() { 1 } else { 0 },
                diff_thresh as u32,
            ];
            let pc_bytes: &[u8] = unsafe { core::slice::from_raw_parts(pc.as_ptr() as *const u8, 20) };

            if !self.run_compute(&self.pipe_stats, &[&buf_cur, buf_prev_ref, &buf_out], pc_bytes, gx, gy, 1) {
                return None;
            }

            let mut raw = vec![0u8; out_bytes];
            if !self.download_buffer(&buf_out, &mut raw) {
                return None;
            }

            let mut sum_luma = 0u64;
            let mut sum_edge = 0u64;
            let mut sum_nb = 0u64;
            let mut sum_sad = 0u64;
            let mut sum_chg = 0u64;
            let mut block_chg = [0u64; 16];
            let mut block_tot = [0u64; 16];

            for wy in 0..(gy as usize) {
                let py_center = (wy * 16 + 8).min(height - 1);
                let by = ((py_center * 4) / height).min(3);
                let wg_h = (height - wy * 16).min(16) as u64;
                for wx in 0..(gx as usize) {
                    let wg_id = wy * (gx as usize) + wx;
                    let off = wg_id * 20;
                    let l = u32::from_le_bytes(raw[off..off + 4].try_into().ok()?) as u64;
                    let e = u32::from_le_bytes(raw[off + 4..off + 8].try_into().ok()?) as u64;
                    let nb = u32::from_le_bytes(raw[off + 8..off + 12].try_into().ok()?) as u64;
                    let sad = u32::from_le_bytes(raw[off + 12..off + 16].try_into().ok()?) as u64;
                    let chg = u32::from_le_bytes(raw[off + 16..off + 20].try_into().ok()?) as u64;
                    sum_luma += l;
                    sum_edge += e;
                    sum_nb += nb;
                    sum_sad += sad;
                    sum_chg += chg;
                    let px_center = (wx * 16 + 8).min(width - 1);
                    let bx = ((px_center * 4) / width).min(3);
                    let wg_w = (width - wx * 16).min(16) as u64;
                    block_chg[by * 4 + bx] += chg;
                    block_tot[by * 4 + bx] += wg_w * wg_h;
                }
            }

            let total = (width as u64) * (height as u64);
            let edge_pairs = (width.saturating_sub(1) as u64) * (height as u64);
            let mean_luma = (sum_luma as f64 / total.max(1) as f64) as f32;
            let edge_energy = (sum_edge as f64 / edge_pairs.max(1) as f64) as f32;
            let non_black_ratio = (sum_nb as f64 / total.max(1) as f64) as f32;
            let stats = RgbaFrameStats {
                sum_luma,
                sum_edge,
                non_black_pixels: sum_nb,
                total_pixels: total,
                mean_luma,
                edge_energy,
                non_black_ratio,
                is_black_frame: total > 0 && non_black_ratio < 0.015 && mean_luma < 6.0,
            };

            let diff = prev_slice.map(|_| {
                let mut max_blk = 0.0f32;
                for i in 0..16 {
                    if block_tot[i] > 0 {
                        let r = (block_chg[i] as f64 / block_tot[i] as f64) as f32;
                        if r > max_blk {
                            max_blk = r;
                        }
                    }
                }
                RgbaFrameDiff {
                    total_sad: sum_sad,
                    changed_pixels: sum_chg,
                    total_pixels: total,
                    mean_abs_diff: (sum_sad as f64 / total.max(1) as f64) as f32,
                    changed_ratio: (sum_chg as f64 / total.max(1) as f64) as f32,
                    max_block_change_ratio: max_blk,
                }
            });

            Some((stats, diff))
        }

        #[allow(clippy::too_many_arguments)]
        pub fn dispatch_resize_crop(
            &self,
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
            let Some((src_bytes, dst_bytes, gx, gy)) = super::validate_vk_resize_crop_args(
                src.len(),
                src_w,
                src_h,
                src_stride,
                dst.len(),
                dst_w,
                dst_h,
                dst_stride,
            ) else {
                return false;
            };
            let cl = crop_l.min(src_w - 1);
            let ct = crop_t.min(src_h - 1);
            let cr = crop_r.clamp(cl + 1, src_w);
            let cb = crop_b.clamp(ct + 1, src_h);

            let Some(buf_src) = self.create_host_buffer(src_bytes) else { return false };
            if !self.upload_buffer(&buf_src, &src[..src_bytes]) {
                return false;
            }
            let Some(buf_dst) = self.create_host_buffer(dst_bytes) else { return false };

            let pc: [u32; 10] = [
                src_w as u32,
                src_h as u32,
                (src_stride / 4) as u32,
                dst_w as u32,
                dst_h as u32,
                (dst_stride / 4) as u32,
                cl as u32,
                ct as u32,
                (cr - cl) as u32,
                (cb - ct) as u32,
            ];
            let pc_bytes: &[u8] = unsafe { core::slice::from_raw_parts(pc.as_ptr() as *const u8, 40) };

            if !self.run_compute(&self.pipe_resize, &[&buf_src, &buf_dst], pc_bytes, gx, gy, 1) {
                return false;
            }
            self.download_buffer(&buf_dst, &mut dst[..dst_bytes])
        }

        pub fn dispatch_q8_matmul(
            &self,
            weights: &[i8],
            inputs_t: &[i8],
            scales: &[f32],
            rows: usize,
            batch: usize,
            cols: usize,
            out: &mut [f32],
        ) -> bool {
            let Some(v) = super::validate_vk_q8_matmul_args(
                weights.len(),
                inputs_t.len(),
                scales.len(),
                out.len(),
                rows,
                batch,
                cols,
            ) else {
                return false;
            };

            // Pack rows into 4-byte-aligned buffers (zero-padded tails)
            let mut w_pad = vec![0u8; v.w_pad_bytes];
            for r in 0..rows {
                let src_row = &weights[r * cols..(r + 1) * cols];
                let dst_row = &mut w_pad[r * v.k_pad..r * v.k_pad + cols];
                for i in 0..cols {
                    dst_row[i] = src_row[i] as u8;
                }
            }
            let mut x_pad = vec![0u8; v.x_pad_bytes];
            for c in 0..batch {
                let src_col = &inputs_t[c * cols..(c + 1) * cols];
                let dst_col = &mut x_pad[c * v.k_pad..c * v.k_pad + cols];
                for i in 0..cols {
                    dst_col[i] = src_col[i] as u8;
                }
            }

            let Some(buf_w) = self.create_host_buffer(w_pad.len()) else { return false };
            let Some(buf_x) = self.create_host_buffer(x_pad.len()) else { return false };
            let Some(buf_s) = self.create_host_buffer(v.scales_bytes) else { return false };
            let Some(buf_o) = self.create_host_buffer(v.out_bytes) else { return false };

            let scales_bytes: &[u8] =
                unsafe { core::slice::from_raw_parts(scales.as_ptr() as *const u8, v.scales_bytes) };
            if !self.upload_buffer(&buf_w, &w_pad)
                || !self.upload_buffer(&buf_x, &x_pad)
                || !self.upload_buffer(&buf_s, scales_bytes)
            {
                return false;
            }

            let pc: [u32; 4] = [rows as u32, batch as u32, v.k_words as u32, 0];
            let pc_bytes: &[u8] = unsafe { core::slice::from_raw_parts(pc.as_ptr() as *const u8, 16) };

            if !self.run_compute(&self.pipe_q8, &[&buf_w, &buf_x, &buf_s, &buf_o], pc_bytes, v.gx, v.gy, 1) {
                return false;
            }

            let out_bytes: &mut [u8] = unsafe {
                core::slice::from_raw_parts_mut(out.as_mut_ptr() as *mut u8, v.out_bytes)
            };
            self.download_buffer(&buf_o, out_bytes)
        }
    }

    static ENGINE_STATE: OnceLock<(Option<Mutex<VulkanEngine>>, VulkanComputeInfo)> = OnceLock::new();
    static ENGINE_POISONED: AtomicBool = AtomicBool::new(false);

    pub fn is_poisoned() -> bool {
        ENGINE_POISONED.load(Ordering::Acquire)
    }

    pub fn get_state() -> &'static (Option<Mutex<VulkanEngine>>, VulkanComputeInfo) {
        ENGINE_STATE.get_or_init(|| {
            let (eng, info) = VulkanEngine::try_init();
            (eng.map(Mutex::new), info)
        })
    }
}

/// Validated Vulkan `dispatch_q8_matmul` buffer sizes and grid dimensions (overflow-safe).
#[cfg(any(target_os = "android", test))]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct ValidatedQ8MatmulArgs {
    pub k_words: usize,
    pub k_pad: usize,
    pub w_pad_bytes: usize,
    pub x_pad_bytes: usize,
    pub scales_bytes: usize,
    pub out_bytes: usize,
    pub gx: u32,
    pub gy: u32,
}

/// Validates RGBA frame stats/diff GPU buffer geometry (enforces `stride_bytes >= width * 4`
/// and overflow-safe byte counts so shaders NEVER perform out-of-bounds GPU storage access).
#[cfg(any(target_os = "android", test))]
pub(crate) fn validate_vk_frame_stats_args(
    cur_len: usize,
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> Option<(usize, u32, u32)> {
    let row_bytes = width.checked_mul(4)?;
    if width == 0
        || height == 0
        || stride_bytes % 4 != 0
        || stride_bytes < row_bytes
        || width > u32::MAX as usize
        || height > u32::MAX as usize
        || (stride_bytes / 4) > u32::MAX as usize
    {
        return None;
    }
    let used_bytes = stride_bytes.checked_mul(height)?;
    if cur_len < used_bytes {
        return None;
    }
    let gx = width.checked_add(15)? / 16;
    let gy = height.checked_add(15)? / 16;
    if gx > u32::MAX as usize || gy > u32::MAX as usize {
        return None;
    }
    Some((used_bytes, gx as u32, gy as u32))
}

/// Validates RGBA resize/crop GPU buffer geometry (enforces `stride >= width * 4` on BOTH
/// source and destination buffers to prevent GPU OOB reads/writes).
#[cfg(any(target_os = "android", test))]
#[allow(clippy::too_many_arguments)]
pub(crate) fn validate_vk_resize_crop_args(
    src_len: usize,
    src_w: usize,
    src_h: usize,
    src_stride: usize,
    dst_len: usize,
    dst_w: usize,
    dst_h: usize,
    dst_stride: usize,
) -> Option<(usize, usize, u32, u32)> {
    let src_row_bytes = src_w.checked_mul(4)?;
    let dst_row_bytes = dst_w.checked_mul(4)?;
    if src_w == 0
        || src_h == 0
        || dst_w == 0
        || dst_h == 0
        || src_stride % 4 != 0
        || dst_stride % 4 != 0
        || src_stride < src_row_bytes
        || dst_stride < dst_row_bytes
        || src_w > u32::MAX as usize
        || src_h > u32::MAX as usize
        || dst_w > u32::MAX as usize
        || dst_h > u32::MAX as usize
        || (src_stride / 4) > u32::MAX as usize
        || (dst_stride / 4) > u32::MAX as usize
    {
        return None;
    }
    let src_bytes = src_stride.checked_mul(src_h)?;
    let dst_bytes = dst_stride.checked_mul(dst_h)?;
    if src_len < src_bytes || dst_len < dst_bytes {
        return None;
    }
    let gx = dst_w.checked_add(15)? / 16;
    let gy = dst_h.checked_add(15)? / 16;
    if gx > u32::MAX as usize || gy > u32::MAX as usize {
        return None;
    }
    Some((src_bytes, dst_bytes, gx as u32, gy as u32))
}

/// Validates Q8 matmul dimensions and buffer lengths using `usize::checked_mul` throughout
/// so integer overflow can NEVER bypass bounds checks or trigger `from_raw_parts_mut` UB.
#[cfg(any(target_os = "android", test))]
pub(crate) fn validate_vk_q8_matmul_args(
    weights_len: usize,
    inputs_t_len: usize,
    scales_len: usize,
    out_len: usize,
    rows: usize,
    batch: usize,
    cols: usize,
) -> Option<ValidatedQ8MatmulArgs> {
    if rows == 0 || batch == 0 || cols == 0 {
        return None;
    }
    let w_elems = rows.checked_mul(cols)?;
    let x_elems = batch.checked_mul(cols)?;
    let out_elems = rows.checked_mul(batch)?;
    if weights_len < w_elems || inputs_t_len < x_elems || scales_len < rows || out_len < out_elems {
        return None;
    }
    let k_words = cols.checked_add(3)? / 4;
    let k_pad = k_words.checked_mul(4)?;
    let w_pad_bytes = rows.checked_mul(k_pad)?;
    let x_pad_bytes = batch.checked_mul(k_pad)?;
    let scales_bytes = rows.checked_mul(4)?;
    let out_bytes = out_elems.checked_mul(4)?;
    if rows > u32::MAX as usize || batch > u32::MAX as usize || k_words > u32::MAX as usize {
        return None;
    }
    let gx = batch.checked_add(15)? / 16;
    let gy = rows.checked_add(15)? / 16;
    if gx > u32::MAX as usize || gy > u32::MAX as usize {
        return None;
    }
    Some(ValidatedQ8MatmulArgs {
        k_words,
        k_pad,
        w_pad_bytes,
        x_pad_bytes,
        scales_bytes,
        out_bytes,
        gx: gx as u32,
        gy: gy as u32,
    })
}

/// Probes the live Vulkan 1.1 Compute GPU & pipeline readiness (cached singleton).
pub fn probe_vulkan_info() -> VulkanComputeInfo {
    #[cfg(target_os = "android")]
    {
        vk_runtime::get_state().1.clone()
    }
    #[cfg(not(target_os = "android"))]
    {
        VulkanComputeInfo::default()
    }
}

/// Returns true if a real hardware Vulkan GPU compute pipeline is live and worth offloading to.
pub fn is_hardware_gpu_ready() -> bool {
    #[cfg(target_os = "android")]
    if vk_runtime::is_poisoned() {
        return false;
    }
    let info = probe_vulkan_info();
    info.available && info.is_hardware_gpu && info.pipelines_ready
}

/// Smart compute router decision for RGBA frame operations:
/// - Small images (`< 720p`) stay on Tier 1 ARM64 NEON ASM (0 submit latency).
/// - Large images (`>= 720p`) offload to Vulkan GPU when hardware GPU is ready.
#[inline]
pub fn should_route_frame_to_gpu(width: usize, height: usize) -> bool {
    width.saturating_mul(height) >= GPU_FRAME_MIN_PIXELS && is_hardware_gpu_ready()
}

/// Smart compute router decision for quantized INT8 matrix multiplication.
#[inline]
pub fn should_route_matmul_to_gpu(rows: usize, batch: usize, cols: usize) -> bool {
    let ops = rows.saturating_mul(batch).saturating_mul(cols);
    let large_enough = ops >= GPU_MATMUL_MIN_OPS && (batch >= 4 || rows.saturating_mul(cols) >= 262_144);
    large_enough && is_hardware_gpu_ready()
}

/// Smart-routed RGBA frame stats: Vulkan GPU for `>= 720p` hardware GPUs, else ARM64 NEON/SVE2 ASM.
pub fn frame_stats_smart(
    bytes: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
) -> RgbaFrameStats {
    #[cfg(target_os = "android")]
    if should_route_frame_to_gpu(width, height)
        && let Some(mtx) = &vk_runtime::get_state().0
        && let Ok(eng) = mtx.lock()
        && let Some((stats, _)) = eng.dispatch_frame_stats(bytes, None, width, height, stride_bytes, 24)
    {
        return stats;
    }
    crate::simd_arm64::frame_stats_rgba_simd(bytes, width, height, stride_bytes)
}

/// Smart-routed RGBA frame diff: Vulkan GPU for `>= 720p` hardware GPUs, else ARM64 NEON ASM.
pub fn frame_diff_smart(
    a: &[u8],
    b: &[u8],
    width: usize,
    height: usize,
    stride_bytes: usize,
    diff_thresh: u16,
) -> RgbaFrameDiff {
    #[cfg(target_os = "android")]
    if should_route_frame_to_gpu(width, height)
        && let Some(mtx) = &vk_runtime::get_state().0
        && let Ok(eng) = mtx.lock()
        && let Some((_, Some(diff))) = eng.dispatch_frame_stats(a, Some(b), width, height, stride_bytes, diff_thresh)
    {
        return diff;
    }
    crate::simd_arm64::frame_diff_rgba_simd(a, b, width, height, stride_bytes, diff_thresh)
}

/// Smart-routed RGBA ROI crop + bilinear resize: Vulkan GPU for large surfaces, else ARM64 NEON ASM.
#[allow(clippy::too_many_arguments)]
pub fn resize_crop_smart(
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
    #[cfg(target_os = "android")]
    if should_route_frame_to_gpu(dst_w.max(src_w), dst_h.max(src_h))
        && dst_w.saturating_mul(dst_h) >= 256 * 256
        && let Some(mtx) = &vk_runtime::get_state().0
        && let Ok(eng) = mtx.lock()
        && eng.dispatch_resize_crop(
            src, src_w, src_h, src_stride, crop_l, crop_t, crop_r, crop_b, dst, dst_w, dst_h, dst_stride,
        )
    {
        return true;
    }
    crate::simd_arm64::resize_crop_rgba_bilinear_simd(
        src, src_w, src_h, src_stride, crop_l, crop_t, crop_r, crop_b, dst, dst_w, dst_h, dst_stride,
    )
}

/// Smart-routed quantized INT8 GEMM/GEMV: Vulkan GPU for large matrices, else ARM64 SVE2/I8MM/DotProd/NEON ASM.
pub fn q8_matmul_smart(
    weights: &[i8],
    inputs_t: &[i8],
    scales: &[f32],
    rows: usize,
    batch: usize,
    cols: usize,
    out: &mut [f32],
) {
    #[cfg(target_os = "android")]
    if should_route_matmul_to_gpu(rows, batch, cols)
        && let Some(mtx) = &vk_runtime::get_state().0
        && let Ok(eng) = mtx.lock()
        && eng.dispatch_q8_matmul(weights, inputs_t, scales, rows, batch, cols, out)
    {
        return;
    }
    crate::simd_arm64::q8_gemm_simd(weights, inputs_t, scales, rows, batch, cols, out);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn embedded_spirv_binaries_have_valid_magic_and_alignment() {
        assert!(validate_embedded_spirv(SHADER_RGBA_FRAME_STATS_SPV));
        assert!(validate_embedded_spirv(SHADER_RGBA_RESIZE_CROP_SPV));
        assert!(validate_embedded_spirv(SHADER_Q8_MATMUL_SPV));
        let (s0, s1, s2) = embedded_spirv_sizes();
        assert!(s0 > 1000 && s1 > 1000 && s2 > 1000, "sizes=({s0},{s1},{s2})");
    }

    #[test]
    fn smart_router_falls_back_cleanly_to_arm64_simd_without_vulkan_gpu() {
        assert!(!should_route_frame_to_gpu(128, 128));
        assert!(!should_route_matmul_to_gpu(16, 1, 16));
        let mut frame = vec![100u8; 64 * 64 * 4];
        for i in (0..frame.len()).step_by(4) {
            frame[i + 3] = 255;
        }
        let st = frame_stats_smart(&frame, 64, 64, 64 * 4);
        assert!((st.mean_luma - 100.0).abs() < 2.0);
    }

    #[test]
    fn vulkan_timeout_drains_queue_before_freeing_resources_or_poisons_and_leaks() {
        use std::cell::RefCell;

        // Case 1: Normal VK_SUCCESS skips queue/device wait idle and frees cleanly.
        let events = RefCell::new(Vec::new());
        let c1 = complete_submitted_dispatch(
            0,
            || {
                events.borrow_mut().push("wait_fence");
                0
            },
            || {
                events.borrow_mut().push("queue_idle");
                0
            },
            || {
                events.borrow_mut().push("dev_idle");
                0
            },
        );
        assert_eq!(
            c1,
            DispatchCompletion {
                succeeded: true,
                safe_to_free_resources: true,
                poison_engine: false,
            }
        );
        assert_eq!(*events.borrow(), vec!["wait_fence"]);

        // Case 2: VK_TIMEOUT (2) -> drains via vkQueueWaitIdle -> safe to free, no poison.
        events.borrow_mut().clear();
        let c2 = complete_submitted_dispatch(
            0,
            || {
                events.borrow_mut().push("wait_fence");
                2 // VK_TIMEOUT
            },
            || {
                events.borrow_mut().push("queue_idle");
                0 // VK_SUCCESS
            },
            || {
                events.borrow_mut().push("dev_idle");
                0
            },
        );
        assert_eq!(
            c2,
            DispatchCompletion {
                succeeded: false,
                safe_to_free_resources: true,
                poison_engine: false,
            }
        );
        assert_eq!(*events.borrow(), vec!["wait_fence", "queue_idle"]);

        // Case 3: VK_TIMEOUT + vkQueueWaitIdle fails -> falls back to vkDeviceWaitIdle.
        events.borrow_mut().clear();
        let c3 = complete_submitted_dispatch(
            0,
            || {
                events.borrow_mut().push("wait_fence");
                2
            },
            || {
                events.borrow_mut().push("queue_idle");
                -4 // VK_ERROR_DEVICE_LOST
            },
            || {
                events.borrow_mut().push("dev_idle");
                0
            },
        );
        assert_eq!(
            c3,
            DispatchCompletion {
                succeeded: false,
                safe_to_free_resources: true,
                poison_engine: false,
            }
        );
        assert_eq!(*events.borrow(), vec!["wait_fence", "queue_idle", "dev_idle"]);

        // Case 4: VK_TIMEOUT + both queue and device wait fail -> MUST NOT free buffers/desc sets, MUST poison!
        events.borrow_mut().clear();
        let c4 = complete_submitted_dispatch(
            0,
            || {
                events.borrow_mut().push("wait_fence");
                2
            },
            || {
                events.borrow_mut().push("queue_idle");
                -4
            },
            || {
                events.borrow_mut().push("dev_idle");
                -4
            },
        );
        assert_eq!(
            c4,
            DispatchCompletion {
                succeeded: false,
                safe_to_free_resources: false,
                poison_engine: true,
            }
        );
        assert_eq!(*events.borrow(), vec!["wait_fence", "queue_idle", "dev_idle"]);

        // Case 5: vkQueueSubmit itself fails -> drains before freeing and poisons if drain fails.
        events.borrow_mut().clear();
        let c5 = complete_submitted_dispatch(
            -4,
            || {
                events.borrow_mut().push("wait_fence");
                0
            },
            || {
                events.borrow_mut().push("queue_idle");
                -4
            },
            || {
                events.borrow_mut().push("dev_idle");
                -4
            },
        );
        assert_eq!(
            c5,
            DispatchCompletion {
                succeeded: false,
                safe_to_free_resources: false,
                poison_engine: true,
            }
        );
        assert_eq!(*events.borrow(), vec!["queue_idle", "dev_idle"]);
    }

    #[test]
    fn vulkan_validators_block_understrided_buffers_and_integer_overflow_ub() {
        // stride < width * 4 MUST be rejected to prevent GPU OOB read/write
        assert!(validate_vk_frame_stats_args(1024 * 1024, 1280, 720, 1280 * 4 - 4).is_none());
        assert!(validate_vk_frame_stats_args(1280 * 4 * 720, 1280, 720, 1280 * 4).is_some());

        // resize_crop rejects understrided src OR dst
        assert!(
            validate_vk_resize_crop_args(
                1024 * 1024, 256, 256, 256 * 4 - 4,
                1024 * 1024, 128, 128, 128 * 4,
            )
            .is_none()
        );
        assert!(
            validate_vk_resize_crop_args(
                1024 * 1024, 256, 256, 256 * 4,
                1024 * 1024, 128, 128, 128 * 4 - 4,
            )
            .is_none()
        );
        assert!(
            validate_vk_resize_crop_args(
                256 * 256 * 4, 256, 256, 256 * 4,
                128 * 128 * 4, 128, 128, 128 * 4,
            )
            .is_some()
        );

        // q8_matmul rejects usize multiplication overflow before from_raw_parts_mut
        let huge = (usize::MAX / 2) + 1;
        assert!(validate_vk_q8_matmul_args(1024, 1024, 1024, 1024, huge, 4, 4).is_none());
        assert!(validate_vk_q8_matmul_args(1024, 1024, 1024, 1024, 4, huge, 4).is_none());
        assert!(validate_vk_q8_matmul_args(1024, 1024, 1024, 1024, 4, 4, usize::MAX).is_none());
        // Valid dimensions pass
        let ok = validate_vk_q8_matmul_args(64 * 16, 8 * 16, 64, 64 * 8, 64, 8, 16)
            .expect("valid q8 matmul args");
        assert_eq!(ok.out_bytes, 64 * 8 * 4);
    }
}
