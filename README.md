# Intel-Nvidium

GPU-driven **Vulkan** terrain rendering backend for [Sodium](https://modrinth.com/mod/sodium) and [Iris Shaders](https://modrinth.com/mod/iris) on **Intel GPUs** for **Minecraft 26.3 (Fabric)**.

Built on Minecraft 26.3's native `RenderPearl` Vulkan backend, **Intel-Nvidium** brings Nvidium's persistent GPU chunk cache and hierarchical GPU occlusion culling to both discrete **Intel Arc** graphics cards and integrated **Intel Arc / Iris Xe / UHD Graphics** processors—with full native **Iris 1.12.3+ Vulkan** shaderpack support.

## Supported Intel Hardware & Pipelines

Intel-Nvidium automatically selects the best Vulkan pipeline for your Intel GPU:

1. **Hardware Mesh Shader Pipeline (`VK_EXT_mesh_shader`)** — *Intel Arc Discrete & Integrated GPUs (Alchemist Xe-HPG, Battlemage Xe2, Lunar Lake, Meteor Lake, Arrow Lake, Panther Lake)*
   - Full Task + Mesh shader terrain pipeline over `VK_EXT_mesh_shader` and `bufferDeviceAddress`.
   - Workgroup-wide Shared Local Memory (SLM) triangle and section compaction safe across Intel variable SIMD widths (`SIMD8`, `SIMD16`, and `SIMD32`), paired with `VK_EXT_subgroup_size_control` (`SIMD32` lock on 32-wide stages) when supported.
   - Uniform control-flow barriers across quad-sorting mesh workgroups to prevent Intel EU barrier deadlocks.
   - Optional sparse residency (`sparseResidencyBuffer`) on discrete GPUs with automatic contiguous VMA arena fallback when sparse graphics queues or integrated shared memory are detected.

2. **Vulkan Compute-MDI Vertex-Pulling Pipeline (`VK_COMPUTE_MDI`)** — *Intel Iris Xe (Gen12) & Intel UHD Graphics (Gen9.5–Gen12, e.g. UHD 620 / 630 / 730 / 770)*
   - Runs the full GPU-driven Nvidium region/section depth occlusion pipeline, directional face-range culling, bitonic translucency sorting, and persistent GPU terrain cache **without requiring `VK_EXT_mesh_shader`, `bufferDeviceAddress`, or 8/16/64-bit shader integers**.
   - Expands visible chunk face slices on the GPU into 16-quad software meshlets and renders each terrain pass with a single indirect instanced vertex-pulling draw (`vkCmdDrawIndexedIndirect`).

## Iris 1.12.3+ Vulkan Shaderpack Support

Instead of disabling GPU-driven rendering when a shader pack is active, Intel-Nvidium stays active alongside **Iris 1.12.3+ (Vulkan)** on both Intel Arc and Intel Iris Xe / UHD Graphics:

- **Native `ExtendedShader` Indirect Execution**: Preserves Iris's extended terrain vertex attributes (`XHFPTerrainVertex`: `mc_Entity`, `iris_Normal`, `at_tangent`, `mc_midTexCoord`, `at_midBlock`, PBR normals/specular, and `mc_chunkFade` texel buffer timestamps) inside Intel-Nvidium's persistent GPU terrain arena and feeds compacted `VkDrawIndexedIndirectCommand` lists directly into Iris's unmodified `VulkanGraphicsPipeline` via `vkCmdDrawIndexedIndirectCount` (with automatic fallback to `vkCmdDrawIndexedIndirect`).
- **Hardware Depth Occlusion in Main GBuffer Passes**: Draws previous-frame visible solid terrain into Iris's GBuffer targets and Reverse-Z depth attachment, pauses Iris's `VkRenderPass` to run depth-only `RegionRasterizer` + `SectionRasterizer` occlusion tests and `iris_terrain_indirect.comp`, resumes Iris's `VkRenderPass` with `VK_ATTACHMENT_LOAD_OP_LOAD`, and renders disoccluded temporal solid, split alpha-cutout, and back-to-front sorted translucent passes.
- **Isolated GPU Shadow-Map Indirect Pipeline**: Runs a dedicated `iris_shadow_indirect.comp` pass against Iris's `AdvancedShadowCullingFrustum`, `SafeZoneCullingFrustum` (for voxelized / GI / path-traced packs), and `BoxCullingFrustum` without disturbing main-camera temporal visibility state, keeping cached `Region Keep Distance` terrain casting distant shadows beyond server view distance.

## Features

- **Auto-Prefer Vulkan**: Automatically selects Minecraft 26.3's built-in Vulkan backend when `Graphics API` is left on `Default` (with safe fallback to OpenGL if Vulkan is unavailable).
- **Live Intel Memory Budgeting**: Uses `VK_EXT_memory_budget` to size the geometry cache dynamically for discrete Intel Arc VRAM as well as integrated Intel shared system RAM.
- **Minecraft 26.3 OIT Support**: Full support for both traditional alpha-blended translucency and Minecraft 26.3's Wavelet Order-Independent Transparency (`Improved Transparency`).
- **In-Game Toggle for Iris Support**: Toggle `Iris Vulkan Shaderpack Support` anytime in `Video Settings -> Intel-Nvidium`.

## Requirements

- **Minecraft**: `26.3`
- **Mod Loader**: Fabric Loader `>= 0.18.4` + Fabric API
- **Sodium**: `0.9.2` – `0.9.4+mc26.3`
- **Iris Shaders** *(optional)*: `1.12.3+mc26.3` (Vulkan)
- **Graphics API**: Vulkan (`Options -> Video Settings -> Graphics API -> Vulkan`, enabled automatically when left on `Default`)
- **Drivers**: Up-to-date Intel Graphics Driver on Windows or Mesa `ANV` on Linux

## Building & Testing

Requires **JDK 25**:

```bash
./gradlew build
```

`./gradlew test` compiles every `VK_EXT_mesh_shader`, `VK_COMPUTE_MDI`, and `Iris` Vulkan GLSL shader permutation to Vulkan 1.2 SPIR-V via `Shaderc` and validates descriptor reflection via `SPIRV-Cross`.

Built mod JARs are written to `build/libs/`.

## JVM Flags

| Property | Description |
|---|---|
| `-Dintelnvidium.disable=true` | Start with Intel-Nvidium disabled (uses Sodium's renderer) |
| `-Dintelnvidium.preferOpenGL=true` | Do not auto-switch `Default` Graphics API to Vulkan |
| `-Dintelnvidium.forceSparse=true` | Force sparse buffer residency on integrated GPUs supporting it |
| `-Dintelnvidium.debug=true` | Enable verbose debug logging and SPIR-V debug symbols |

## License & Credits

Licensed under **MIT** (see `LICENSE`).

Ported and adapted for Intel GPUs by **aCertainYoyo**, based on [Nvidium](https://github.com/MCRcortex/nvidium) by **Cortex** and the Minecraft 26.x continuation by **drouarb**.
