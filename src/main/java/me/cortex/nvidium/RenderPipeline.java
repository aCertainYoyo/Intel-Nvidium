package me.cortex.nvidium;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import it.unimi.dsi.fastutil.ints.*;
import me.cortex.nvidium.config.StatisticsLoggingLevel;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.iris.IrisVulkanPipeline;
import me.cortex.nvidium.managers.RegionManager;
import me.cortex.nvidium.managers.RegionVisibilityTracker;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.mixin.minecraft.FrontendCommandEncoderAccessor;
import me.cortex.nvidium.mixin.minecraft.TextureAtlasAccessor;
import me.cortex.nvidium.renderers.*;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import me.cortex.nvidium.util.*;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gpu.GPULimits;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.*;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.lang.Math;
import java.util.BitSet;
import java.util.List;

import static me.cortex.nvidium.vk.buffers.VkSparseAddressableBuffer.alignUp;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

public class RenderPipeline {
    final int DEBUG_RENDER_LEVEL = 0; // 0: no debug, 1: region debug, 2: section debug
    final boolean WRITE_DEPTH = false;

    private final VkRenderDevice device;
    private final UploadingBufferStream uploadStream;
    private final DownloadTaskStream downloadStream;
    private final SectionManager sectionManager;

    private PrimaryTerrainRasterizer terrainRasterizer;
    private RegionRasterizer regionRasterizer;
    private SortRegionSectionPhase regionSectionSorter;
    private SectionRasterizer sectionRasterizer;
    private CmdBufferBuilder cmdBufferBuilder;
    private TemporalTerrainRasterizer temporalRasterizer;
    private TranslucentTerrainRasterizer translucencyTerrainRasterizer;
    private MdiMeshletExpanderPhase mdiExpander;
    private final IrisVulkanPipeline irisPipeline;
    public final RegionVisibilityTracker regionVisibilityTracking;

    private static final int SCENE_SIZE = (int) alignUp(
            4 * 4 * 4 + // mat4 MVP
            4 * 4 * 4 + // mat4 MVPInv (Optional, for FOG)
            4 * 4 * 4 + // mat4 ProjMat
            4 * 4 +     // ivec4 chunkPosition
            4 * 4 +     // vec4 subchunkOffset
            8 * 15 +    // 15 BDA pointers (or padding in Compute-MDI mode)
            4 * 2 +     // vec2 screenSize
            4 * 4 +     // vec4 fogColour
            2 * 4 +     // vec2 environmentFog
            2 * 4 +     // vec2 renderFog
            4 * 2 +     // vec2 texCoordShrink
            4 * 2 +     // vec2 texelSize
            4 +         // uint flags
            4           // uint16 regionCount + uint8 frameId + 1B pad
            , 4);

    private final VkPipelineLayout layout;

    private final VkDeviceOnlyMappedBuffer sceneUniform;
    private final VkDeviceOnlyMappedBuffer regionVisibility;
    private final VkDeviceOnlyMappedBuffer sectionVisibility;
    private final VkDeviceOnlyMappedBuffer sectionIndices;
    private final VkDeviceOnlyMappedBuffer terrainCommandBuffer;
    private final VkDeviceOnlyMappedBuffer translucencyCommandBuffer;
    private final VkDeviceOnlyMappedBuffer temporalCommandBuffer;
    private final VkDeviceOnlyMappedBuffer regionSortingList;
    private final VkDeviceOnlyMappedBuffer statisticsBuffer;
    private final VkDeviceOnlyMappedBuffer transformationArray;
    private final VkDeviceOnlyMappedBuffer originOffsetArray;

    // Additional storage buffers used only in Compute-MDI mode (Intel Iris Xe / Intel UHD Graphics / non-mesh path)
    private final VkDeviceOnlyMappedBuffer mdiRegionIndicesBuffer;
    private final VkDeviceOnlyMappedBuffer mdiIndirectBuffer;
    private final VkDeviceOnlyMappedBuffer mdiSectionWorklistBuffer;
    private final VkDeviceOnlyMappedBuffer mdiMeshletsBuffer;

    private final BitSet regionVisibilityTracker;
    private final IntSet regionsToSort = new IntOpenHashSet();

    private static final class Statistics {
        public int frustumCount;
        public int regionCount;
        public int solidSectionCount;
        public int translucentSectionCount;
        public int temporalSectionCount;
        public int quadCount;
        public int cullCount;
    }

    private final Statistics stats;

    public RenderPipeline(VkRenderDevice device, UploadingBufferStream uploadStream, DownloadTaskStream downloadStream, SectionManager sectionManager) {
        this(device, uploadStream, downloadStream, sectionManager, false);
    }

    public RenderPipeline(VkRenderDevice device, UploadingBufferStream uploadStream, DownloadTaskStream downloadStream, SectionManager sectionManager, boolean irisMode) {
        this.device = device;
        this.uploadStream = uploadStream;
        this.downloadStream = downloadStream;
        this.sectionManager = sectionManager;
        this.compiledForFog = Nvidium.config.render_fog;

        boolean isMesh = Nvidium.USE_MESH_SHADER_PIPELINE;
        this.layout = new VkPipelineLayout(device);

        this.terrainRasterizer = new PrimaryTerrainRasterizer(layout);
        this.regionRasterizer = new RegionRasterizer(DEBUG_RENDER_LEVEL, WRITE_DEPTH, layout);
        this.regionSectionSorter = new SortRegionSectionPhase(layout);
        this.sectionRasterizer = new SectionRasterizer(DEBUG_RENDER_LEVEL, WRITE_DEPTH, layout);
        this.cmdBufferBuilder = new CmdBufferBuilder(layout);
        this.temporalRasterizer = new TemporalTerrainRasterizer(layout);
        this.translucencyTerrainRasterizer = new TranslucentTerrainRasterizer(layout);
        this.mdiExpander = isMesh ? null : new MdiMeshletExpanderPhase(device, uploadStream, layout);

        int maxRegions = sectionManager.getRegionManager().maxRegions();
        long visElemBytes = isMesh ? 1L : 4L;
        long secIdxElemBytes = isMesh ? 4L : 16L;
        long sortElemBytes = isMesh ? 2L : 4L;

        this.sceneUniform = device.createDeviceOnlyMappedBuffer(
                SCENE_SIZE + maxRegions * 2L,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "SceneUniform"
        );
        this.regionVisibility = device.createDeviceOnlyMappedBuffer(
                maxRegions * visElemBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                0,
                () -> "RegionVisibility"
        );
        this.sectionVisibility = device.createDeviceOnlyMappedBuffer(
                maxRegions * 256L * visElemBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "SectionVisibility"
        );
        this.sectionIndices = device.createDeviceOnlyMappedBuffer(
                maxRegions * 256L * secIdxElemBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "SectionIndices"
        );
        this.terrainCommandBuffer = device.createDeviceOnlyMappedBuffer(
                maxRegions * 16L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                0,
                () -> "TerrainCommandBuffer"
        );
        this.translucencyCommandBuffer = device.createDeviceOnlyMappedBuffer(
                maxRegions * 16L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                0,
                () -> "TranslucentCommandBuffer"
        );
        this.temporalCommandBuffer = device.createDeviceOnlyMappedBuffer(
                maxRegions * 16L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT,
                0,
                () -> "TemporalCommandBuffer"
        );
        this.regionSortingList = device.createDeviceOnlyMappedBuffer(
                maxRegions * sortElemBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "RegionSortingList"
        );
        this.transformationArray = device.createDeviceOnlyMappedBuffer(
                RegionManager.MAX_TRANSFORMATION_COUNT * (4L * 4L * 4L),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "TransformationArray"
        );
        this.originOffsetArray = device.createDeviceOnlyMappedBuffer(
                RegionManager.MAX_TRANSFORMATION_COUNT * 8L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "OriginOffsetArray"
        );
        this.statisticsBuffer = device.createDeviceOnlyMappedBuffer(
                6 * 4L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "StatisticsBuffer"
        );

        if (!isMesh) {
            this.mdiRegionIndicesBuffer = device.createDeviceOnlyMappedBuffer(
                    maxRegions * 4L,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    0,
                    () -> "MdiRegionIndices"
            );
            this.mdiIndirectBuffer = device.createDeviceOnlyMappedBuffer(
                    MdiMeshletExpanderPhase.INDIRECT_BUFFER_SIZE,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    0,
                    () -> "MdiIndirectCommands"
            );
            this.mdiSectionWorklistBuffer = device.createDeviceOnlyMappedBuffer(
                    maxRegions * 256L * 8L,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    0,
                    () -> "MdiSectionWorklist"
            );
            this.mdiMeshletsBuffer = device.createDeviceOnlyMappedBuffer(
                    (long) MdiMeshletExpanderPhase.TOTAL_MESHLET_CAPACITY * 32L,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    0,
                    () -> "MdiMeshlets"
            );

            this.layout.updateMdiStorageBuffers(
                    this.mdiRegionIndicesBuffer,
                    sectionManager.getRegionManager().getRegionBuffer(),
                    sectionManager.getRegionManager().sectionBuffer,
                    this.regionVisibility,
                    this.sectionVisibility,
                    this.sectionIndices,
                    this.terrainCommandBuffer,
                    this.translucencyCommandBuffer,
                    this.temporalCommandBuffer,
                    this.regionSortingList,
                    sectionManager.terrainAreana.buffer,
                    this.transformationArray,
                    this.originOffsetArray,
                    this.statisticsBuffer,
                    this.mdiIndirectBuffer,
                    this.mdiSectionWorklistBuffer,
                    this.mdiMeshletsBuffer
            );
        } else {
            this.mdiRegionIndicesBuffer = null;
            this.mdiIndirectBuffer = null;
            this.mdiSectionWorklistBuffer = null;
            this.mdiMeshletsBuffer = null;
        }

        this.regionVisibilityTracker = new BitSet(maxRegions);
        this.regionVisibilityTracking = new RegionVisibilityTracker(device, layout, downloadStream, maxRegions);
        this.stats = new Statistics();
        this.irisPipeline = (irisMode && IrisCheck.IRIS_LOADED)
                ? new IrisVulkanPipeline(device, uploadStream, sectionManager)
                : null;

        // Initialize transformationArray to identity matrices
        {
            long ptr = this.uploadStream.upload(this.transformationArray, 0, RegionManager.MAX_TRANSFORMATION_COUNT * (4 * 4 * 4));
            var transform = new Matrix4f().identity();
            for (int i = 0; i < RegionManager.MAX_TRANSFORMATION_COUNT; i++) {
                transform.getToAddress(ptr);
                ptr += 4 * 4 * 4;
            }
        }

        VulkanCommandEncoder commandEncoder = device.getVkDevice().createCommandEncoder();
        vkCmdFillBuffer(commandEncoder.commandBuffer(), regionVisibility.getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(commandEncoder.commandBuffer(), sectionVisibility.getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(commandEncoder.commandBuffer(), originOffsetArray.getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(commandEncoder.commandBuffer(), statisticsBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
        if (!isMesh) {
            mdiExpander.resetSectionRasterCommand(commandEncoder.commandBuffer(), mdiIndirectBuffer);
            mdiExpander.resetTerrainMeshletCommands(commandEncoder.commandBuffer(), mdiIndirectBuffer);
        }
        uploadStream.commit();
        commandEncoder.submit();
    }

    public void setTransformation(int id, Matrix4fc transform) {
        if (id < 0 || id >= RegionManager.MAX_TRANSFORMATION_COUNT) {
            throw new IllegalArgumentException("Id out of bounds: " + id);
        }
        long ptr = this.uploadStream.upload(this.transformationArray, id * (4L * 4L * 4L), 4 * 4 * 4);
        transform.getToAddress(ptr);
    }

    public void setOrigin(int id, int x, int y, int z) {
        if (id < 0 || id >= RegionManager.MAX_TRANSFORMATION_COUNT) {
            throw new IllegalArgumentException("Id out of bounds: " + id);
        }
        long ptr = this.uploadStream.upload(this.originOffsetArray, id * 8L, 8);
        long pos = 0;
        pos |= x & 0x1ffffffL;
        pos |= ((long) (z & 0x1ffffff)) << 25;
        pos |= ((long) (y & 0x3fff)) << 50;
        MemoryUtil.memPutLong(ptr, pos);
    }

    short[] regionMap;
    private int prevRegionCount;
    private int visibleRegions;
    private int regionSortSize;
    private int frameId;
    private boolean compiledForFog = false;

    public void prepareFrame(Viewport viewport, FogParameters fogParameters, ChunkRenderMatrices crm, double px, double py, double pz) {
        boolean isMesh = Nvidium.USE_MESH_SHADER_PIPELINE;
        Vector3i blockPos = new Vector3i((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz));
        Vector3i chunkPos = new Vector3i(blockPos.x >> 4, blockPos.y >> 4, blockPos.z >> 4);

        int screenWidth = Minecraft.getInstance().getWindow().getWidth();
        int screenHeight = Minecraft.getInstance().getWindow().getHeight();

        var textureAtlas = (TextureAtlasAccessor) Minecraft.getInstance()
                .getTextureManager()
                .getTexture(TextureAtlas.LOCATION_BLOCKS);

        double subTexelPrecision = (1 << GPULimits.getSubTexelPrecisionBits());
        double subTexelOffset = 1.0f / CompactChunkVertex.TEXTURE_MAX_VALUE;

        float subTexelWidth = (float) (subTexelOffset - (((1.0D / textureAtlas.nvidium$getWidth()) / subTexelPrecision)));
        float subTexelHeight = (float) (subTexelOffset - (((1.0D / textureAtlas.nvidium$getHeight()) / subTexelPrecision)));

        visibleRegions = 0;
        var rm = sectionManager.getRegionManager();

        {
            boolean filled = false;
            boolean disableFrustum = IrisCheck.shouldDisableFrustumCulling();
            long secVisStride = isMesh ? 256L : (256L * 4L);
            IntSortedSet regions = new IntAVLTreeSet();
            for (int i = 0; i < rm.maxRegionIndex(); i++) {
                if (!rm.regionExists(i)) continue;
                if ((Nvidium.config.region_keep_distance != 257 && Nvidium.config.region_keep_distance != 32 &&
                        Nvidium.config.region_keep_distance > Minecraft.getInstance().options.getEffectiveRenderDistance())
                        && !rm.withinSquare(Nvidium.config.region_keep_distance + 4, i, chunkPos.x, chunkPos.y, chunkPos.z)) {
                    removeRegion(i);
                    continue;
                }

                if (disableFrustum || (viewport != null && rm.isRegionVisible(viewport, i))) {
                    regions.add(((rm.distance(i, chunkPos.x, chunkPos.y, chunkPos.z)) << 16) | i);
                    visibleRegions++;
                    regionVisibilityTracker.set(i);

                    if (rm.isRegionInACameraAxis(i, px, py, pz)) {
                        regionsToSort.add(i);
                    }
                } else {
                    if (regionVisibilityTracker.get(i)) {
                        if (Nvidium.config.enable_temporal_coherence) {
                            vkCmdFillBuffer(
                                    device.getVkDevice().createCommandEncoder().commandBuffer(),
                                    sectionVisibility.getHandle(),
                                    (long) i * secVisStride,
                                    secVisStride,
                                    0
                            );
                            filled = true;
                        }
                    }
                    regionVisibilityTracker.clear(i);
                }
            }

            if (filled) {
                device.bufferBarrier(device.getVkDevice().createCommandEncoder().commandBuffer(),
                        VK_PIPELINE_STAGE_2_CLEAR_BIT,
                        VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        Nvidium.rasterWriteStageMask2() | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        sectionVisibility
                );
            }

            regionMap = new short[regions.size()];
            if (visibleRegions == 0) {
                prevRegionCount = 0;
                if (this.irisPipeline != null) {
                    this.irisPipeline.prepareMainPass(
                            regionMap,
                            0,
                            chunkPos.x,
                            chunkPos.y,
                            chunkPos.z,
                            IrisCheck.shouldDisableOcclusionCulling(),
                            this.regionVisibility,
                            this.sectionVisibility
                    );
                }
                sectionManager.commitChanges();
                uploadStream.commit();
                TickableManager.TickAll();
                return;
            }

            if (isMesh) {
                long addr = uploadStream.upload(sceneUniform, SCENE_SIZE, visibleRegions * 2L);
                int j = 0;
                for (int i : regions) {
                    regionMap[j] = (short) i;
                    MemoryUtil.memPutShort(addr + ((long) j << 1), (short) i);
                    j++;
                }
            } else {
                long addr = uploadStream.upload(mdiRegionIndicesBuffer, 0, visibleRegions * 4L);
                int j = 0;
                for (int i : regions) {
                    int regIdx = i & 0xFFFF;
                    regionMap[j] = (short) regIdx;
                    MemoryUtil.memPutInt(addr + ((long) j << 2), regIdx);
                    j++;
                }
            }

            if (Nvidium.config.statistics_level != StatisticsLoggingLevel.NONE) {
                stats.frustumCount = regions.size();
            }
        }

        {
            Vector3f delta = new Vector3f((float) (px - (chunkPos.x << 4)), (float) (py - (chunkPos.y << 4)), (float) (pz - (chunkPos.z << 4)));
            delta.negate();
            long addr = uploadStream.upload(sceneUniform, 0, SCENE_SIZE);
            new Matrix4f(crm.projection())
                    .mul(crm.modelView())
                    .translate(delta)
                    .getToAddress(addr);
            addr += 4 * 4 * 4;
            if (this.compiledForFog) {
                new Matrix4f(crm.projection())
                        .mul(crm.modelView())
                        .invert()
                        .getToAddress(addr);
                addr += 4 * 4 * 4;
            }
            crm.projection().getToAddress(addr);
            addr += 4 * 4 * 4;
            new Vector4i(chunkPos.x, chunkPos.y, chunkPos.z, 0).getToAddress(addr);
            addr += 16;
            new Vector4f(delta, 0).getToAddress(addr);
            addr += 16;
            MemoryUtil.memPutLong(addr, isMesh ? (sceneUniform.getDeviceAddress() + SCENE_SIZE) : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionManager.getRegionManager().getRegionBufferAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionManager.getRegionManager().getSectionBufferAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? regionVisibility.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionVisibility.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionIndices.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? terrainCommandBuffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? translucencyCommandBuffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? temporalCommandBuffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? regionSortingList.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionManager.terrainAreana.buffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? sectionManager.terrainAreana.buffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? this.transformationArray.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, isMesh ? this.originOffsetArray.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutLong(addr, (isMesh && statisticsBuffer != null) ? statisticsBuffer.getDeviceAddress() : 0L);
            addr += 8;
            MemoryUtil.memPutFloat(addr, ((float) screenWidth) / 2.0f);
            addr += 4;
            MemoryUtil.memPutFloat(addr, ((float) screenHeight) / 2.0f);
            addr += 4;
            new Vector4f(fogParameters.red(), fogParameters.green(), fogParameters.blue(), fogParameters.alpha()).getToAddress(addr);
            addr += 16;
            new Vector2f(fogParameters.environmentalStart(), fogParameters.environmentalEnd()).getToAddress(addr);
            addr += 8;
            new Vector2f(fogParameters.renderStart(), fogParameters.renderEnd()).getToAddress(addr);
            addr += 8;
            MemoryUtil.memPutFloat(addr, subTexelWidth);
            addr += 4;
            MemoryUtil.memPutFloat(addr, subTexelHeight);
            addr += 4;
            MemoryUtil.memPutFloat(addr, 1.0f / textureAtlas.nvidium$getWidth());
            addr += 4;
            MemoryUtil.memPutFloat(addr, 1.0f / textureAtlas.nvidium$getHeight());
            addr += 4;
            int flags = 0;
            flags |= SodiumClientMod.options().performance.useBlockFaceCulling ? 1 : 0;
            if (Minecraft.getInstance().options.textureFiltering().get() == TextureFilteringMethod.RGSS) {
                flags |= 2;
            }
            MemoryUtil.memPutInt(addr, flags);
            addr += 4;
            int packedCountAndFrame = (visibleRegions & 0xFFFF) | (((frameId++) & 0xFF) << 16);
            MemoryUtil.memPutInt(addr, packedCountAndFrame);
        }

        if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.NONE) {
            regionsToSort.clear();
        }

        regionSortSize = this.regionsToSort.size();
        if (regionSortSize != 0) {
            if (isMesh) {
                long regionSortUpload = uploadStream.upload(regionSortingList, 0, regionSortSize * 2L);
                for (int region : regionsToSort) {
                    MemoryUtil.memPutShort(regionSortUpload, (short) region);
                    regionSortUpload += 2;
                }
            } else {
                long regionSortUpload = uploadStream.upload(regionSortingList, 0, regionSortSize * 4L);
                for (int region : regionsToSort) {
                    MemoryUtil.memPutInt(regionSortUpload, region);
                    regionSortUpload += 4;
                }
            }
            regionsToSort.clear();
        }

        if (this.irisPipeline != null) {
            this.irisPipeline.prepareMainPass(
                    regionMap,
                    visibleRegions,
                    chunkPos.x,
                    chunkPos.y,
                    chunkPos.z,
                    IrisCheck.shouldDisableOcclusionCulling(),
                    this.regionVisibility,
                    this.sectionVisibility
            );
        }

        sectionManager.commitChanges();
        uploadStream.commit();
        TickableManager.TickAll();
    }

    private void bindGraphicsPipelineState(VkCommandBuffer commandBuffer) {
        sceneUniform.bind(commandBuffer, layout, SCENE_SIZE, VK_PIPELINE_BIND_POINT_GRAPHICS);
        if (!Nvidium.USE_MESH_SHADER_PIPELINE) {
            layout.bindMdiDescriptorSet(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS);
            mdiExpander.bindStaticIndexBuffer(commandBuffer);
        }
    }

    private void bindComputePipelineState(VkCommandBuffer commandBuffer) {
        sceneUniform.bind(commandBuffer, layout, SCENE_SIZE, VK_PIPELINE_BIND_POINT_COMPUTE);
        if (!Nvidium.USE_MESH_SHADER_PIPELINE) {
            layout.bindMdiDescriptorSet(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE);
        }
    }

    public void renderFrame(TerrainRenderPass pass, FrontendRenderPass renderPass, GpuSampler terrainSampler) {
        if (sectionManager.getRegionManager().regionCount() == 0) {
            return;
        }

        boolean isMesh = Nvidium.USE_MESH_SHADER_PIPELINE;
        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoder vkCommandEncoder = (VulkanCommandEncoder) ((FrontendCommandEncoderAccessor) commandEncoder).nvidium$getCommandEncoderBackend();
        VkCommandBuffer commandBuffer = vkCommandEncoder.commandBuffer();

        // 1. Primary Terrain (last frame's visible commands) + Region Occlusion Raster
        bindGraphicsPipelineState(commandBuffer);
        if (prevRegionCount != 0) {
            terrainRasterizer.raster(commandEncoder, commandBuffer, layout, pass, prevRegionCount,
                    isMesh ? terrainCommandBuffer : mdiIndirectBuffer, terrainSampler);
        }
        regionRasterizer.raster(commandEncoder, commandBuffer, visibleRegions);
        device.endRendering(commandBuffer);

        if (isMesh) {
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                    regionVisibility
            );
        } else {
            // Reset section rasterizer indirect command & cull hidden regions in compute before section rasterization
            mdiExpander.resetSectionRasterCommand(commandBuffer, mdiIndirectBuffer);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    regionVisibility, mdiIndirectBuffer
            );
            bindComputePipelineState(commandBuffer);
            mdiExpander.dispatchSectionCull(commandBuffer, visibleRegions);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    mdiIndirectBuffer, mdiSectionWorklistBuffer, sectionVisibility
            );
        }

        // 2. Section Occlusion Raster
        device.beginRendering(commandBuffer, renderPass);
        bindGraphicsPipelineState(commandBuffer);
        sectionRasterizer.raster(commandEncoder, commandBuffer, visibleRegions, mdiIndirectBuffer);
        device.endRendering(commandBuffer);

        device.bufferBarrier(commandBuffer,
                Nvidium.rasterWriteStageMask2(),
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                sectionVisibility
        );

        // 3. Region Section Sorter & Command Buffer Builder
        bindComputePipelineState(commandBuffer);
        if (regionSortSize != 0) {
            regionSectionSorter.dispatch(commandEncoder, commandBuffer, regionSortSize);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                    sectionManager.getRegionManager().sectionBuffer
            );
        }

        cmdBufferBuilder.dispatch(commandEncoder, commandBuffer, visibleRegions);

        if (isMesh) {
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                    sectionIndices, terrainCommandBuffer, translucencyCommandBuffer, temporalCommandBuffer
            );
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
                    terrainCommandBuffer, translucencyCommandBuffer, temporalCommandBuffer
            );
        } else {
            // Expand visible section commands into 16-quad meshlets for Primary, Temporal, and Translucent indirect draws
            mdiExpander.resetTerrainMeshletCommands(commandBuffer, mdiIndirectBuffer);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    sectionIndices, terrainCommandBuffer, translucencyCommandBuffer, temporalCommandBuffer, mdiIndirectBuffer
            );
            mdiExpander.dispatchMeshletBuilders(commandEncoder, commandBuffer, visibleRegions, Nvidium.config.enable_temporal_coherence);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT,
                    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                    mdiIndirectBuffer, mdiMeshletsBuffer, sectionManager.terrainAreana.buffer
            );
        }

        prevRegionCount = visibleRegions;

        // 4. Temporal Terrain + Region Visibility Tracking
        device.beginRendering(commandBuffer, renderPass);
        bindGraphicsPipelineState(commandBuffer);
        if (Nvidium.config.enable_temporal_coherence && visibleRegions > 0) {
            temporalRasterizer.raster(commandEncoder, commandBuffer, layout, pass, visibleRegions,
                    isMesh ? temporalCommandBuffer : mdiIndirectBuffer, terrainSampler);
        }
        regionVisibilityTracking.computeVisibility(commandBuffer, visibleRegions);
    }

    void enqueueRegionSort(int regionId) {
        this.regionsToSort.add(regionId);
    }

    private void removeRegion(int id) {
        sectionManager.removeRegionById(id);
        regionVisibilityTracking.resetRegion(id);
    }

    public void removeARegion() {
        int id = regionVisibilityTracking.findMostLikelyLeastSeenRegion(sectionManager.getRegionManager().maxRegionIndex());
        if (id >= 0) {
            removeRegion(id);
        }
    }

    public void renderTranslucent(TerrainRenderPass pass, FrontendRenderPass renderPass, GpuSampler terrainSampler, OitStage stage) {
        if (prevRegionCount == 0) {
            return;
        }
        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoder vkCommandEncoder = (VulkanCommandEncoder) ((FrontendCommandEncoderAccessor) commandEncoder).nvidium$getCommandEncoderBackend();
        VkCommandBuffer commandBuffer = vkCommandEncoder.commandBuffer();

        bindGraphicsPipelineState(commandBuffer);
        translucencyTerrainRasterizer.raster(commandEncoder, commandBuffer, layout, pass, renderPass, prevRegionCount,
                Nvidium.USE_MESH_SHADER_PIPELINE ? translucencyCommandBuffer : mdiIndirectBuffer, terrainSampler, stage);
    }

    public void prepareIrisShadowFrame(Viewport shadowViewport, double px, double py, double pz) {
        if (this.irisPipeline == null) {
            return;
        }
        this.irisPipeline.prepareShadowPass(shadowViewport, px, py, pz, this.regionVisibility);
    }

    public void renderIrisMainSolid(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        if (this.irisPipeline == null || sectionManager.getRegionManager().regionCount() == 0) {
            return;
        }

        if (this.irisPipeline.wasMainDispatchedInPrepare()) {
            this.irisPipeline.drawMainCurrentPass(
                    pass,
                    renderPass,
                    chunkRenderer,
                    uniformBufferManager,
                    terrainSampler,
                    cameraTransform,
                    stage,
                    false
            );
            this.irisPipeline.finishMainOcclusionSwap();
            this.prevRegionCount = this.visibleRegions;
            return;
        }

        boolean isMesh = Nvidium.USE_MESH_SHADER_PIPELINE;
        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoder vkCommandEncoder = (VulkanCommandEncoder) ((FrontendCommandEncoderAccessor) commandEncoder).nvidium$getCommandEncoderBackend();
        VkCommandBuffer commandBuffer = vkCommandEncoder.commandBuffer();

        // 1. Draw previous frame's visible SOLID terrain into Iris GBuffer attachments + mainDepth
        this.irisPipeline.drawMainPrevPrimarySolid(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage
        );

        // 2. Pause Iris's classic VkRenderPass to run GPU hardware depth occlusion culling + compute builders
        var paused = this.irisPipeline.pauseIrisWorldPass(renderPass, commandBuffer);
        if (paused == null) {
            return;
        }

        VulkanGpuTextureView mainDepth = (VulkanGpuTextureView) Minecraft.getInstance().gameRenderer.mainRenderTarget().getDepthTextureView();
        int depthWidth = mainDepth.getWidth(0);
        int depthHeight = mainDepth.getHeight(0);

        if (this.visibleRegions > 0) {
            device.beginDepthOnlyRendering(commandBuffer, depthWidth, depthHeight, mainDepth);
            bindGraphicsPipelineState(commandBuffer);
            regionRasterizer.raster(commandEncoder, commandBuffer, this.visibleRegions, true);
            device.endRendering(commandBuffer);

            if (isMesh) {
                device.bufferBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR,
                        VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT,
                        VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                        regionVisibility
                );
            } else {
                mdiExpander.resetSectionRasterCommand(commandBuffer, mdiIndirectBuffer);
                device.bufferBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        regionVisibility, mdiIndirectBuffer
                );
                bindComputePipelineState(commandBuffer);
                mdiExpander.dispatchSectionCull(commandBuffer, this.visibleRegions);
                device.bufferBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                        VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        mdiIndirectBuffer, mdiSectionWorklistBuffer, sectionVisibility
                );
            }

            device.beginDepthOnlyRendering(commandBuffer, depthWidth, depthHeight, mainDepth);
            bindGraphicsPipelineState(commandBuffer);
            sectionRasterizer.raster(commandEncoder, commandBuffer, this.visibleRegions, mdiIndirectBuffer, true);
            device.endRendering(commandBuffer);

            device.bufferBarrier(commandBuffer,
                    Nvidium.rasterWriteStageMask2(),
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    sectionVisibility
            );

            bindComputePipelineState(commandBuffer);
            if (this.regionSortSize != 0) {
                regionSectionSorter.dispatch(commandEncoder, commandBuffer, this.regionSortSize);
                device.bufferBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                        sectionManager.getRegionManager().sectionBuffer
                );
            }

            cmdBufferBuilder.dispatch(commandEncoder, commandBuffer, this.visibleRegions);
            device.bufferBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT,
                    sectionVisibility, regionVisibility, sectionManager.getRegionManager().sectionBuffer
            );

            this.irisPipeline.dispatchMainIndirect(commandBuffer, this.regionVisibility, this.sectionVisibility);

            bindComputePipelineState(commandBuffer);
            regionVisibilityTracking.computeVisibility(commandBuffer, this.visibleRegions);
        }

        this.prevRegionCount = this.visibleRegions;

        // 3. Resume Iris's VkRenderPass with VK_ATTACHMENT_LOAD_OP_LOAD preserving GBuffer color + depth
        this.irisPipeline.resumeIrisWorldPass(paused, commandBuffer);

        // 4. Draw newly disoccluded temporal SOLID sections in the current frame
        if (Nvidium.config.enable_temporal_coherence && this.visibleRegions > 0) {
            this.irisPipeline.drawMainCurrentPass(
                    pass,
                    renderPass,
                    chunkRenderer,
                    uniformBufferManager,
                    terrainSampler,
                    cameraTransform,
                    stage,
                    true
            );
        }

        this.irisPipeline.finishMainOcclusionSwap();
    }

    public void renderIrisMainPass(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        if (this.irisPipeline == null) {
            return;
        }
        this.irisPipeline.drawMainCurrentPass(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage,
                false
        );
    }

    public void renderIrisShadowPass(
            TerrainRenderPass pass,
            RenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        if (this.irisPipeline == null) {
            return;
        }
        this.irisPipeline.drawShadowPass(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage
        );
    }

    public void endFrame() {
        if (visibleRegions == 0) {
            return;
        }

        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoder vkCommandEncoder = (VulkanCommandEncoder) ((FrontendCommandEncoderAccessor) commandEncoder).nvidium$getCommandEncoderBackend();
        VkCommandBuffer commandBuffer = vkCommandEncoder.commandBuffer();

        regionVisibilityTracking.tickDownload(commandBuffer, visibleRegions, regionVisibility, regionMap);

        if (Nvidium.config.statistics_level.ordinal() > StatisticsLoggingLevel.FRUSTUM.ordinal()) {
            device.bufferBarrier(commandBuffer,
                    Nvidium.geometryStageMask2() | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COPY_BIT,
                    VK_ACCESS_2_TRANSFER_READ_BIT,
                    statisticsBuffer
            );
            downloadStream.download(statisticsBuffer, 0, 6 * 4, addr -> {
                stats.regionCount = MemoryUtil.memGetInt(addr);
                stats.solidSectionCount = MemoryUtil.memGetInt(addr + 4);
                stats.translucentSectionCount = MemoryUtil.memGetInt(addr + 8);
                stats.temporalSectionCount = MemoryUtil.memGetInt(addr + 12);
                stats.quadCount = MemoryUtil.memGetInt(addr + 16);
                stats.cullCount = MemoryUtil.memGetInt(addr + 20);
            });
            vkCmdFillBuffer(device.getVkDevice().createCommandEncoder().commandBuffer(), statisticsBuffer.getHandle(), 0, 6 * 4, 0);
        }
    }

    public void delete() {
        device.getVkDevice().createCommandEncoder().submit();
        device.getVkDevice().graphicsQueue().waitIdle();

        sceneUniform.delete();
        regionVisibility.delete();
        sectionVisibility.delete();
        sectionIndices.delete();
        terrainCommandBuffer.delete();
        translucencyCommandBuffer.delete();
        temporalCommandBuffer.delete();
        regionSortingList.delete();

        terrainRasterizer.delete();
        regionRasterizer.delete();
        regionSectionSorter.delete();
        sectionRasterizer.delete();
        cmdBufferBuilder.delete();
        temporalRasterizer.delete();
        regionVisibilityTracking.delete();
        translucencyTerrainRasterizer.delete();
        if (mdiExpander != null) {
            mdiExpander.delete();
        }
        if (irisPipeline != null) {
            irisPipeline.delete();
        }
        this.transformationArray.delete();
        this.originOffsetArray.delete();

        if (mdiRegionIndicesBuffer != null) mdiRegionIndicesBuffer.delete();
        if (mdiIndirectBuffer != null) mdiIndirectBuffer.delete();
        if (mdiSectionWorklistBuffer != null) mdiSectionWorklistBuffer.delete();
        if (mdiMeshletsBuffer != null) mdiMeshletsBuffer.delete();

        if (statisticsBuffer != null) {
            statisticsBuffer.delete();
        }

        this.layout.delete();
    }

    public void addDebugInfo(List<String> info) {
        if (Nvidium.config.statistics_level != StatisticsLoggingLevel.NONE) {
            StringBuilder builder = new StringBuilder();
            builder.append("Statistics: ");
            if (Nvidium.config.statistics_level.ordinal() >= StatisticsLoggingLevel.FRUSTUM.ordinal()) {
                builder.append("F: ").append(stats.frustumCount);
            }
            if (Nvidium.config.statistics_level.ordinal() >= StatisticsLoggingLevel.REGIONS.ordinal()) {
                builder.append(", R: ").append(stats.regionCount);
            }
            if (Nvidium.config.statistics_level.ordinal() >= StatisticsLoggingLevel.SECTIONS.ordinal()) {
                builder.append(", S: ").append(stats.solidSectionCount);
                builder.append(", TR: ").append(stats.translucentSectionCount);
                if (Nvidium.config.enable_temporal_coherence) {
                    builder.append(", TMP: ").append(stats.temporalSectionCount);
                }
            }
            if (Nvidium.config.statistics_level.ordinal() >= StatisticsLoggingLevel.QUADS.ordinal()) {
                builder.append(", Q: ").append(stats.quadCount);
            }
            if (Nvidium.config.statistics_level.ordinal() >= StatisticsLoggingLevel.CULL.ordinal() && Nvidium.USE_MESH_SHADER_PIPELINE) {
                builder.append(", C: ").append(stats.cullCount);
            }
            info.addAll(List.of(builder.toString().split("\n")));
        }

        info.add("Primary Terrain time: " + String.format("%.03f", terrainRasterizer.getTiming().getAverageMs()) + "ms");
        info.add("Translucent time: " + String.format("%.03f", translucencyTerrainRasterizer.getTiming().getAverageMs()) + "ms");
        if (Nvidium.config.enable_temporal_coherence) {
            info.add("Temporal time: " + String.format("%.03f", temporalRasterizer.getTiming().getAverageMs()) + "ms");
        }
        info.add("Region/Section Occlusion: "
                + String.format("%.03f", regionRasterizer.getTiming().getAverageMs()) + "ms / "
                + String.format("%.03f", sectionRasterizer.getTiming().getAverageMs()) + "ms");
        info.add("CmdBuilder" + (mdiExpander != null ? "/Meshlets: " : ": ")
                + String.format("%.03f", cmdBufferBuilder.getTiming().getAverageMs()) + "ms"
                + (mdiExpander != null ? (" / " + String.format("%.03f", mdiExpander.getTiming().getAverageMs()) + "ms") : ""));
        if (Nvidium.config.translucency_sorting_level != TranslucencySortingLevel.NONE) {
            info.add("SectionSorter time: " + String.format("%.03f", regionSectionSorter.getTiming().getAverageMs()) + "ms");
        }
    }

    public void reloadShaders() {
        device.getVkDevice().createCommandEncoder().submit();
        device.getVkDevice().graphicsQueue().waitIdle();

        this.compiledForFog = Nvidium.config.render_fog;

        terrainRasterizer.delete();
        regionRasterizer.delete();
        regionSectionSorter.delete();
        sectionRasterizer.delete();
        cmdBufferBuilder.delete();
        temporalRasterizer.delete();
        translucencyTerrainRasterizer.delete();
        if (mdiExpander != null) {
            mdiExpander.delete();
        }

        terrainRasterizer = new PrimaryTerrainRasterizer(layout);
        regionRasterizer = new RegionRasterizer(DEBUG_RENDER_LEVEL, WRITE_DEPTH, layout);
        regionSectionSorter = new SortRegionSectionPhase(layout);
        sectionRasterizer = new SectionRasterizer(DEBUG_RENDER_LEVEL, WRITE_DEPTH, layout);
        cmdBufferBuilder = new CmdBufferBuilder(layout);
        temporalRasterizer = new TemporalTerrainRasterizer(layout);
        translucencyTerrainRasterizer = new TranslucentTerrainRasterizer(layout);
        if (!Nvidium.USE_MESH_SHADER_PIPELINE) {
            mdiExpander = new MdiMeshletExpanderPhase(device, uploadStream, layout);
        }
    }
}
