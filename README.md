# Intel-Nvidium

GPU-driven **Vulkan** terrain rendering backend for [Sodium](https://modrinth.com/mod/sodium) on **Intel GPUs** for **Minecraft 26.3 (Fabric)**.

Built on Minecraft 26.3's native `RenderPearl` Vulkan backend, **Intel-Nvidium** brings Nvidium's persistent GPU chunk cache and hierarchical GPU occlusion culling to both discrete **Intel Arc** graphics cards and integrated **Intel Arc / Iris Xe / UHD Graphics** processors.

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

## Features

- **Auto-Prefer Vulkan**: Automatically selects Minecraft 26.3's built-in Vulkan backend when `Graphics API` is left on `Default` (with safe fallback to OpenGL if Vulkan is unavailable).
- **Live Intel Memory Budgeting**: Uses `VK_EXT_memory_budget` to size the geometry cache dynamically for discrete Intel Arc VRAM as well as integrated Intel shared system RAM.
- **Minecraft 26.3 OIT Support**: Full support for both traditional alpha-blended translucency and Minecraft 26.3's Wavelet Order-Independent Transparency (`Improved Transparency`).
- **Iris Compatibility**: Automatically yields terrain rendering to Iris whenever a shader pack is enabled.

## Requirements

- **Minecraft**: `26.3`
- **Mod Loader**: Fabric Loader `>= 0.18.4` + Fabric API
- **Sodium**: `0.9.2` – `0.9.4+mc26.3`
- **Graphics API**: Vulkan (`Options -> Video Settings -> Graphics API -> Vulkan`, enabled automatically when left on `Default`)
- **Drivers**: Up-to-date Intel Graphics Driver on Windows or Mesa `ANV` on Linux

## Building & Testing

Requires **JDK 25**:

```bash
./gradlew build
```

`./gradlew test` compiles every `VK_EXT_mesh_shader` and `VK_COMPUTE_MDI` GLSL shader permutation (cutout, temporal, translucent, OIT stages, vertex formats, fog, sorting modes, and statistics) to Vulkan 1.2 SPIR-V via `Shaderc` and validates descriptor reflection via `SPIRV-Cross`.

Built mod JARs are written to `build/libs/`.

## JVM Flags

| Property | Description |
|---|---|
| `-Dintelnvidium.disable=true` | Start with Intel-Nvidium disabled (uses Sodium's renderer) |
| `-Dintelnvidium.preferOpenGL=true` | Do not auto-switch `Default` Graphics API to Vulkan |
| `-Dintelnvidium.forceSparse=true` | Force sparse buffer residency on integrated GPUs supporting it |
| `-Dintelnvidium.debug=true` | Enable verbose debug logging and SPIR-V debug symbols |

## License & Credits

Licensed under **LGPL-3.0** (see `LICENSE`).

Ported and adapted for Intel GPUs by **aCertainYoyo**, based on [Nvidium](https://github.com/MCRcortex/nvidium) by **Cortex** and the Minecraft 26.x continuation by **drouarb**.
