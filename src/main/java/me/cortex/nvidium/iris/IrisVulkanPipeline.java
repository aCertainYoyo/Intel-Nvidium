package me.cortex.nvidium.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import it.unimi.dsi.fastutil.ints.IntAVLTreeSet;
import it.unimi.dsi.fastutil.ints.IntSortedSet;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.managers.RegionManager;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.mixin.iris.VulkanWorldCommandsAccessor;
import me.cortex.nvidium.mixin.iris.WorldRenderPassAccessor;
import me.cortex.nvidium.mixin.minecraft.FrontendCommandEncoderAccessor;
import me.cortex.nvidium.mixin.minecraft.FrontendRenderPassAccessor;
import me.cortex.nvidium.mixin.sodium.ShaderChunkRendererAccessor;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.buffers.VkWrappedGpuBuffer;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.WorldRenderPass;
import net.irisshaders.iris.vulkan.VulkanBindingState;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.irisshaders.iris.vulkan.VulkanWorldCommands;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount;
import static org.lwjgl.vulkan.VK13.*;

/**
 * GPU-driven Iris 1.12.3+ Vulkan terrain and shadow bridge for Intel-Nvidium.
 * Executes Intel-Nvidium's GPU frustum, directional face, and hardware depth occlusion culling directly
 * into Iris's native {@code ExtendedShader} {@code VulkanGraphicsPipeline} via {@code vkCmdDrawIndexedIndirectCount}.
 */
public final class IrisVulkanPipeline {
    private static final int UBO_SIZE = 320;
    private static final int INDIRECT_CMD_BYTES = VkDrawIndexedIndirectCommand.SIZEOF; // 20 bytes
    private static final int PUSH_DESCRIPTOR_BINDINGS = 10;

    private static final int INITIAL_SOLID_CMD_CAPACITY = 65_536;
    private static final int INITIAL_CUTOUT_CMD_CAPACITY = 32_768;
    private static final int INITIAL_TRANSLUCENT_CMD_CAPACITY = 16_384;

    private final VkRenderDevice device;
    private final UploadingBufferStream uploadStream;
    private final SectionManager sectionManager;

    private final long descriptorSetLayout;
    private final long pipelineLayout;
    private final VkPipeline mainIndirectCompute;
    private final VkPipeline shadowIndirectCompute;

    private final IrisQuadIndexBuffer sharedQuadIndexBuffer;
    private final VkWrappedGpuBuffer wrappedTerrainArenaBuffer;

    // Safe u_SectionTimeInfo R32_SINT texel buffer (slot 0 = all -1 for instant fade, slots 1..N = live chunk fade timestamps)
    private final int texelRegionCapacity;
    private final VkDeviceOnlyMappedBuffer sectionTimeBuffer;
    private final VkWrappedGpuBuffer wrappedSectionTimeBuffer;

    // Main-camera indirect resources (PrimarySolid is double-buffered so frame N+1 reads slot A while frame N+1 compute writes slot B)
    private final VkDeviceOnlyMappedBuffer mainUbo;
    private final VkDeviceOnlyMappedBuffer mainRegionMetaBuffer;
    private final VkDeviceOnlyMappedBuffer mainDrawCountsBuffer;
    private final VkDeviceOnlyMappedBuffer[] mainPrimarySolidBuffers = new VkDeviceOnlyMappedBuffer[2];
    private final VkWrappedGpuBuffer[] wrappedMainPrimarySolid = new VkWrappedGpuBuffer[2];
    private VkDeviceOnlyMappedBuffer mainTemporalSolidBuffer;
    private VkWrappedGpuBuffer wrappedMainTemporalSolid;
    private VkDeviceOnlyMappedBuffer mainCutoutBuffer;
    private VkWrappedGpuBuffer wrappedMainCutout;
    private VkDeviceOnlyMappedBuffer mainTranslucentBuffer;
    private VkWrappedGpuBuffer wrappedMainTranslucent;

    private int mainSolidCmdCapacity = INITIAL_SOLID_CMD_CAPACITY;
    private int mainCutoutCmdCapacity = INITIAL_CUTOUT_CMD_CAPACITY;
    private int mainTranslucentCmdCapacity = INITIAL_TRANSLUCENT_CMD_CAPACITY;

    // Per-region CPU draw metadata for main pass: 6 ints per visible region [regionId, solidBase, solidMax, cutoutBase, cutoutMax, transBase, transMax]
    private static final int REGION_DRAW_META_STRIDE = 7;
    private int currentPrimarySlot = 0;
    private int[] prevMainRegionDraws = new int[0];
    private int prevMainVisibleRegions = 0;
    private int prevMainDrawCountsSlotOffsetBytes = 0;
    private final VkDeviceOnlyMappedBuffer[] mainPrimaryCountBuffers = new VkDeviceOnlyMappedBuffer[2];

    private int[] currMainRegionDraws;
    private int currMainVisibleRegions = 0;
    private boolean currMainDispatchedInPrepare = false;

    // Isolated Shadow-pass indirect resources (never aliases or overwrites main-camera visibility/temporal state)
    private final VkDeviceOnlyMappedBuffer shadowUbo;
    private final VkDeviceOnlyMappedBuffer shadowRegionMetaBuffer;
    private final VkDeviceOnlyMappedBuffer shadowDrawCountsBuffer;
    private VkDeviceOnlyMappedBuffer shadowSolidBuffer;
    private VkWrappedGpuBuffer wrappedShadowSolid;
    private VkDeviceOnlyMappedBuffer shadowCutoutBuffer;
    private VkWrappedGpuBuffer wrappedShadowCutout;
    private VkDeviceOnlyMappedBuffer shadowTranslucentBuffer;
    private VkWrappedGpuBuffer wrappedShadowTranslucent;

    private int shadowSolidCmdCapacity = INITIAL_SOLID_CMD_CAPACITY;
    private int shadowCutoutCmdCapacity = INITIAL_CUTOUT_CMD_CAPACITY;
    private int shadowTranslucentCmdCapacity = INITIAL_TRANSLUCENT_CMD_CAPACITY;
    private int[] shadowRegionDraws;
    private int shadowVisibleRegions = 0;

    public IrisVulkanPipeline(VkRenderDevice device, UploadingBufferStream uploadStream, SectionManager sectionManager) {
        this.device = device;
        this.uploadStream = uploadStream;
        this.sectionManager = sectionManager;

        int maxRegions = sectionManager.getRegionManager().maxRegions();
        this.currMainRegionDraws = new int[maxRegions * REGION_DRAW_META_STRIDE];
        this.shadowRegionDraws = new int[maxRegions * REGION_DRAW_META_STRIDE];

        VkDevice rawDevice = device.getVkDevice().vkDevice();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(PUSH_DESCRIPTOR_BINDINGS, stack);
            bindings.get(0)
                    .binding(0)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            for (int b = 1; b < PUSH_DESCRIPTOR_BINDINGS; b++) {
                bindings.get(b)
                        .binding(b)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1)
                        .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }

            VkDescriptorSetLayoutCreateInfo setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            LongBuffer pOut = stack.mallocLong(1);
            int res = vkCreateDescriptorSetLayout(rawDevice, setInfo, null, pOut);
            if (res != VK_SUCCESS) {
                throw new IllegalStateException("Failed to create Iris indirect descriptor set layout: " + res);
            }
            this.descriptorSetLayout = pOut.get(0);

            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .pSetLayouts(stack.longs(this.descriptorSetLayout));
            res = vkCreatePipelineLayout(rawDevice, layoutInfo, null, pOut);
            if (res != VK_SUCCESS) {
                throw new IllegalStateException("Failed to create Iris indirect pipeline layout: " + res);
            }
            this.pipelineLayout = pOut.get(0);
        }

        this.mainIndirectCompute = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "iris/iris_terrain_indirect.comp"))
                .withRawLayout(this.pipelineLayout)
                .withSubgroupSize32Lock(true)
                .compileCompute();

        this.shadowIndirectCompute = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "iris/iris_shadow_indirect.comp"))
                .withRawLayout(this.pipelineLayout)
                .withSubgroupSize32Lock(true)
                .compileCompute();

        this.sharedQuadIndexBuffer = new IrisQuadIndexBuffer(device, uploadStream);
        this.wrappedTerrainArenaBuffer = new VkWrappedGpuBuffer(
                sectionManager.terrainAreana.buffer,
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST
        );

        long maxTexelElems = (Nvidium.GPU_CAPS != null && Nvidium.GPU_CAPS.maxTexelBufferElements > 0)
                ? Nvidium.GPU_CAPS.maxTexelBufferElements
                : 65_536L;
        int maxTexelRegions = (int) Math.min(Integer.MAX_VALUE, maxTexelElems / 256L);
        this.texelRegionCapacity = Math.max(16, Math.min(maxRegions + 1, maxTexelRegions));
        this.sectionTimeBuffer = device.createDeviceOnlyMappedBuffer(
                (long) this.texelRegionCapacity * 256L * 4L,
                VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisSectionTimeTexelBuffer"
        );
        this.wrappedSectionTimeBuffer = new VkWrappedGpuBuffer(
                this.sectionTimeBuffer,
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST
        );

        this.mainUbo = device.createDeviceOnlyMappedBuffer(
                UBO_SIZE,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisMainIndirectUBO"
        );
        this.mainRegionMetaBuffer = device.createDeviceOnlyMappedBuffer(
                (long) maxRegions * 32L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisMainRegionMeta"
        );
        this.mainDrawCountsBuffer = device.createDeviceOnlyMappedBuffer(
                (long) maxRegions * 16L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisMainDrawCounts"
        );
        for (int s = 0; s < 2; s++) {
            final int slot = s;
            this.mainPrimarySolidBuffers[s] = createIndirectCmdBuffer(this.mainSolidCmdCapacity, "IrisMainPrimarySolid_" + slot);
            this.wrappedMainPrimarySolid[s] = wrapIndirectBuffer(this.mainPrimarySolidBuffers[s]);
            this.mainPrimaryCountBuffers[s] = device.createDeviceOnlyMappedBuffer(
                    (long) maxRegions * 16L,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    0,
                    () -> "IrisMainPrimaryCounts_" + slot
            );
        }
        this.mainTemporalSolidBuffer = createIndirectCmdBuffer(this.mainSolidCmdCapacity, "IrisMainTemporalSolid");
        this.wrappedMainTemporalSolid = wrapIndirectBuffer(this.mainTemporalSolidBuffer);
        this.mainCutoutBuffer = createIndirectCmdBuffer(this.mainCutoutCmdCapacity, "IrisMainCutout");
        this.wrappedMainCutout = wrapIndirectBuffer(this.mainCutoutBuffer);
        this.mainTranslucentBuffer = createIndirectCmdBuffer(this.mainTranslucentCmdCapacity, "IrisMainTranslucent");
        this.wrappedMainTranslucent = wrapIndirectBuffer(this.mainTranslucentBuffer);

        this.shadowUbo = device.createDeviceOnlyMappedBuffer(
                UBO_SIZE,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisShadowIndirectUBO"
        );
        this.shadowRegionMetaBuffer = device.createDeviceOnlyMappedBuffer(
                (long) maxRegions * 32L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisShadowRegionMeta"
        );
        this.shadowDrawCountsBuffer = device.createDeviceOnlyMappedBuffer(
                (long) maxRegions * 16L,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisShadowDrawCounts"
        );
        this.shadowSolidBuffer = createIndirectCmdBuffer(this.shadowSolidCmdCapacity, "IrisShadowSolid");
        this.wrappedShadowSolid = wrapIndirectBuffer(this.shadowSolidBuffer);
        this.shadowCutoutBuffer = createIndirectCmdBuffer(this.shadowCutoutCmdCapacity, "IrisShadowCutout");
        this.wrappedShadowCutout = wrapIndirectBuffer(this.shadowCutoutBuffer);
        this.shadowTranslucentBuffer = createIndirectCmdBuffer(this.shadowTranslucentCmdCapacity, "IrisShadowTranslucent");
        this.wrappedShadowTranslucent = wrapIndirectBuffer(this.shadowTranslucentBuffer);

        this.sectionManager.setSectionTimeCallback(this::updateSectionFadeTimestamp);

        VulkanCommandEncoder initEncoder = device.getVkDevice().createCommandEncoder();
        vkCmdFillBuffer(initEncoder.commandBuffer(), this.sectionTimeBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0xFFFFFFFF);
        vkCmdFillBuffer(initEncoder.commandBuffer(), this.mainDrawCountsBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(initEncoder.commandBuffer(), this.mainPrimaryCountBuffers[0].getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(initEncoder.commandBuffer(), this.mainPrimaryCountBuffers[1].getHandle(), 0, VK_WHOLE_SIZE, 0);
        vkCmdFillBuffer(initEncoder.commandBuffer(), this.shadowDrawCountsBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
        uploadStream.commit();
        initEncoder.submit();
    }

    private VkDeviceOnlyMappedBuffer createIndirectCmdBuffer(int cmdCapacity, String name) {
        return device.createDeviceOnlyMappedBuffer(
                (long) Math.max(256, cmdCapacity) * INDIRECT_CMD_BYTES,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> name
        );
    }

    private static VkWrappedGpuBuffer wrapIndirectBuffer(VkDeviceOnlyMappedBuffer buffer) {
        return new VkWrappedGpuBuffer(buffer, GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST);
    }

    private void updateSectionFadeTimestamp(int regionId, int localSectionIndex, int timeDeltaMs) {
        int texelRegionSlot = regionId + 1;
        if (texelRegionSlot <= 0 || texelRegionSlot >= this.texelRegionCapacity) {
            return;
        }
        long byteOffset = (((long) texelRegionSlot << 8) | (localSectionIndex & 0xFF)) << 2;
        long ptr = this.uploadStream.upload(this.sectionTimeBuffer, byteOffset, 4L);
        MemoryUtil.memPutInt(ptr, timeDeltaMs);
    }

    private void ensureMainCapacities(int totalSolidCmds, int totalCutoutCmds, int totalTranslucentCmds) {
        int writeSlot = this.currentPrimarySlot ^ 1;
        if (totalSolidCmds > this.mainSolidCmdCapacity) {
            this.mainSolidCmdCapacity = nextCapacity(this.mainSolidCmdCapacity, totalSolidCmds);
            this.wrappedMainPrimarySolid[writeSlot].close();
            this.mainPrimarySolidBuffers[writeSlot].delete();
            this.mainPrimarySolidBuffers[writeSlot] = createIndirectCmdBuffer(this.mainSolidCmdCapacity, "IrisMainPrimarySolid_" + writeSlot);
            this.wrappedMainPrimarySolid[writeSlot] = wrapIndirectBuffer(this.mainPrimarySolidBuffers[writeSlot]);

            this.wrappedMainTemporalSolid.close();
            this.mainTemporalSolidBuffer.delete();
            this.mainTemporalSolidBuffer = createIndirectCmdBuffer(this.mainSolidCmdCapacity, "IrisMainTemporalSolid");
            this.wrappedMainTemporalSolid = wrapIndirectBuffer(this.mainTemporalSolidBuffer);
        } else if (this.mainPrimarySolidBuffers[writeSlot].getSize() < (long) this.mainSolidCmdCapacity * INDIRECT_CMD_BYTES) {
            this.wrappedMainPrimarySolid[writeSlot].close();
            this.mainPrimarySolidBuffers[writeSlot].delete();
            this.mainPrimarySolidBuffers[writeSlot] = createIndirectCmdBuffer(this.mainSolidCmdCapacity, "IrisMainPrimarySolid_" + writeSlot);
            this.wrappedMainPrimarySolid[writeSlot] = wrapIndirectBuffer(this.mainPrimarySolidBuffers[writeSlot]);
        }

        if (totalCutoutCmds > this.mainCutoutCmdCapacity) {
            this.mainCutoutCmdCapacity = nextCapacity(this.mainCutoutCmdCapacity, totalCutoutCmds);
            this.wrappedMainCutout.close();
            this.mainCutoutBuffer.delete();
            this.mainCutoutBuffer = createIndirectCmdBuffer(this.mainCutoutCmdCapacity, "IrisMainCutout");
            this.wrappedMainCutout = wrapIndirectBuffer(this.mainCutoutBuffer);
        }

        if (totalTranslucentCmds > this.mainTranslucentCmdCapacity) {
            this.mainTranslucentCmdCapacity = nextCapacity(this.mainTranslucentCmdCapacity, totalTranslucentCmds);
            this.wrappedMainTranslucent.close();
            this.mainTranslucentBuffer.delete();
            this.mainTranslucentBuffer = createIndirectCmdBuffer(this.mainTranslucentCmdCapacity, "IrisMainTranslucent");
            this.wrappedMainTranslucent = wrapIndirectBuffer(this.mainTranslucentBuffer);
        }
    }

    private void ensureShadowCapacities(int totalSolidCmds, int totalCutoutCmds, int totalTranslucentCmds) {
        if (totalSolidCmds > this.shadowSolidCmdCapacity) {
            this.shadowSolidCmdCapacity = nextCapacity(this.shadowSolidCmdCapacity, totalSolidCmds);
            this.wrappedShadowSolid.close();
            this.shadowSolidBuffer.delete();
            this.shadowSolidBuffer = createIndirectCmdBuffer(this.shadowSolidCmdCapacity, "IrisShadowSolid");
            this.wrappedShadowSolid = wrapIndirectBuffer(this.shadowSolidBuffer);
        }
        if (totalCutoutCmds > this.shadowCutoutCmdCapacity) {
            this.shadowCutoutCmdCapacity = nextCapacity(this.shadowCutoutCmdCapacity, totalCutoutCmds);
            this.wrappedShadowCutout.close();
            this.shadowCutoutBuffer.delete();
            this.shadowCutoutBuffer = createIndirectCmdBuffer(this.shadowCutoutCmdCapacity, "IrisShadowCutout");
            this.wrappedShadowCutout = wrapIndirectBuffer(this.shadowCutoutBuffer);
        }
        if (totalTranslucentCmds > this.shadowTranslucentCmdCapacity) {
            this.shadowTranslucentCmdCapacity = nextCapacity(this.shadowTranslucentCmdCapacity, totalTranslucentCmds);
            this.wrappedShadowTranslucent.close();
            this.shadowTranslucentBuffer.delete();
            this.shadowTranslucentBuffer = createIndirectCmdBuffer(this.shadowTranslucentCmdCapacity, "IrisShadowTranslucent");
            this.wrappedShadowTranslucent = wrapIndirectBuffer(this.shadowTranslucentBuffer);
        }
    }

    private static int nextCapacity(int current, int required) {
        int next = Math.max(current << 1, Integer.highestOneBit(Math.max(1, required - 1)) << 1);
        return Math.max(next, required);
    }

    /**
     * Stages per-region metadata and UBO for the main GBuffer pass. Called during {@code prepareFrame} before any render pass opens.
     */
    public void prepareMainPass(
            short[] visibleRegionMap,
            int visibleCount,
            int camChunkX,
            int camChunkY,
            int camChunkZ,
            boolean bypassOcclusion,
            VkBuffer regionVisibilityBuffer,
            VkBuffer sectionVisibilityBuffer
    ) {
        this.sharedQuadIndexBuffer.ensureCapacity(this.uploadStream, this.sectionManager.getMaxObservedSliceQuads());
        this.currMainVisibleRegions = visibleCount;
        this.currMainDispatchedInPrepare = false;

        if (visibleCount <= 0) {
            return;
        }

        int totalSolid = 0;
        int totalCutout = 0;
        int totalTranslucent = 0;

        long metaPtr = this.uploadStream.upload(this.mainRegionMetaBuffer, 0, (long) visibleCount * 32L);
        for (int j = 0; j < visibleCount; j++) {
            int regId = Short.toUnsignedInt(visibleRegionMap[j]);
            int maxSolid = this.sectionManager.getRegionSolidSliceCapacity(regId);
            int maxCutout = this.sectionManager.getRegionCutoutSliceCapacity(regId);
            int maxTrans = this.sectionManager.getRegionTranslucentSliceCapacity(regId);

            int base = j * REGION_DRAW_META_STRIDE;
            this.currMainRegionDraws[base] = regId;
            this.currMainRegionDraws[base + 1] = totalSolid;
            this.currMainRegionDraws[base + 2] = maxSolid;
            this.currMainRegionDraws[base + 3] = totalCutout;
            this.currMainRegionDraws[base + 4] = maxCutout;
            this.currMainRegionDraws[base + 5] = totalTranslucent;
            this.currMainRegionDraws[base + 6] = maxTrans;

            long entry = metaPtr + (long) j * 32L;
            MemoryUtil.memPutInt(entry, regId);
            MemoryUtil.memPutInt(entry + 4L, totalSolid);
            MemoryUtil.memPutInt(entry + 8L, totalCutout);
            MemoryUtil.memPutInt(entry + 12L, totalTranslucent);
            MemoryUtil.memPutInt(entry + 16L, totalSolid);
            MemoryUtil.memPutInt(entry + 20L, maxSolid);
            MemoryUtil.memPutInt(entry + 24L, maxCutout);
            MemoryUtil.memPutInt(entry + 28L, maxTrans);

            totalSolid += maxSolid;
            totalCutout += maxCutout;
            totalTranslucent += maxTrans;
        }

        ensureMainCapacities(Math.max(1, totalSolid), Math.max(1, totalCutout), Math.max(1, totalTranslucent));

        int flags = 0;
        if (SodiumClientMod.options().performance.useBlockFaceCulling) {
            flags |= 1;
        }
        if (bypassOcclusion) {
            flags |= 2;
        }
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            flags |= 4;
        }

        long uboPtr = this.uploadStream.upload(this.mainUbo, 0, UBO_SIZE);
        MemoryUtil.memSet(uboPtr, 0, UBO_SIZE);
        MemoryUtil.memPutInt(uboPtr, camChunkX);
        MemoryUtil.memPutInt(uboPtr + 4L, camChunkY);
        MemoryUtil.memPutInt(uboPtr + 8L, camChunkZ);
        MemoryUtil.memPutInt(uboPtr + 12L, flags);
        MemoryUtil.memPutInt(uboPtr + 24L, visibleCount);

        if (bypassOcclusion) {
            // Commit uploads and build indirect commands immediately outside the GBuffer VkRenderPass
            this.sectionManager.commitChanges();
            this.uploadStream.commit();
            VkCommandBuffer cmd = currentCommandBuffer();
            dispatchMainIndirect(cmd, regionVisibilityBuffer, sectionVisibilityBuffer);
            this.currMainDispatchedInPrepare = true;
        }
    }

    /**
     * Dispatches {@code iris_terrain_indirect.comp} on {@code commandBuffer}. Must be called outside an active {@code VkRenderPass}.
     */
    public void dispatchMainIndirect(VkCommandBuffer commandBuffer, VkBuffer regionVisibilityBuffer, VkBuffer sectionVisibilityBuffer) {
        if (this.currMainVisibleRegions <= 0) {
            return;
        }
        int writeSlot = this.currentPrimarySlot ^ 1;

        if (!Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT) {
            vkCmdFillBuffer(commandBuffer, this.mainPrimarySolidBuffers[writeSlot].getHandle(), 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(commandBuffer, this.mainTemporalSolidBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(commandBuffer, this.mainCutoutBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(commandBuffer, this.mainTranslucentBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            this.device.bufferBarrier(
                    commandBuffer,
                    VK_PIPELINE_STAGE_2_CLEAR_BIT,
                    VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    this.mainPrimarySolidBuffers[writeSlot],
                    this.mainTemporalSolidBuffer,
                    this.mainCutoutBuffer,
                    this.mainTranslucentBuffer
            );
        }

        pushIndirectDescriptors(
                commandBuffer,
                this.mainUbo,
                this.sectionManager.getRegionManager().sectionBuffer,
                sectionVisibilityBuffer,
                this.mainRegionMetaBuffer,
                this.mainPrimarySolidBuffers[writeSlot],
                this.mainTemporalSolidBuffer,
                this.mainCutoutBuffer,
                this.mainTranslucentBuffer,
                this.mainDrawCountsBuffer,
                regionVisibilityBuffer
        );

        this.mainIndirectCompute.bind(commandBuffer);
        vkCmdDispatch(commandBuffer, this.currMainVisibleRegions, 1, 1);

        // Copy primary draw counts into writeSlot's dedicated count buffer so next frame's Step A can read them cleanly
        this.device.bufferBarrier(
                commandBuffer,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_COPY_BIT | VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                VK_ACCESS_2_TRANSFER_READ_BIT | VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
                this.mainDrawCountsBuffer,
                this.mainPrimarySolidBuffers[writeSlot],
                this.mainTemporalSolidBuffer,
                this.mainCutoutBuffer,
                this.mainTranslucentBuffer
        );

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                    .srcOffset(0)
                    .dstOffset(0)
                    .size((long) this.currMainVisibleRegions * 16L);
            vkCmdCopyBuffer(
                    commandBuffer,
                    this.mainDrawCountsBuffer.getHandle(),
                    this.mainPrimaryCountBuffers[writeSlot].getHandle(),
                    copy
            );
        }

        this.device.bufferBarrier(
                commandBuffer,
                VK_PIPELINE_STAGE_2_COPY_BIT,
                VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
                this.mainPrimaryCountBuffers[writeSlot]
        );
    }

    /**
     * Prepares and dispatches the isolated Iris shadow-pass indirect command lists outside any {@code VkRenderPass}.
     */
    public void prepareShadowPass(
            Viewport shadowViewport,
            double px,
            double py,
            double pz,
            VkBuffer dummyVisBuffer
    ) {
        this.sectionManager.commitChanges();
        this.sharedQuadIndexBuffer.ensureCapacity(this.uploadStream, this.sectionManager.getMaxObservedSliceQuads());

        RegionManager rm = this.sectionManager.getRegionManager();
        int camChunkX = ((int) Math.floor(px)) >> 4;
        int camChunkY = ((int) Math.floor(py)) >> 4;
        int camChunkZ = ((int) Math.floor(pz)) >> 4;

        IntSortedSet visibleShadowSet = new IntAVLTreeSet();
        for (int i = 0; i < rm.maxRegionIndex(); i++) {
            if (!rm.regionExists(i)) {
                continue;
            }
            if (shadowViewport == null || rm.isRegionVisible(shadowViewport, i)) {
                int dist = rm.distance(i, camChunkX, camChunkY, camChunkZ);
                visibleShadowSet.add((dist << 16) | (i & 0xFFFF));
            }
        }

        this.shadowVisibleRegions = visibleShadowSet.size();
        if (this.shadowVisibleRegions == 0) {
            this.uploadStream.commit();
            return;
        }

        int totalSolid = 0;
        int totalCutout = 0;
        int totalTranslucent = 0;

        long metaPtr = this.uploadStream.upload(this.shadowRegionMetaBuffer, 0, (long) this.shadowVisibleRegions * 32L);
        int j = 0;
        for (int packed : visibleShadowSet) {
            int regId = packed & 0xFFFF;
            int maxSolid = this.sectionManager.getRegionSolidSliceCapacity(regId);
            int maxCutout = this.sectionManager.getRegionCutoutSliceCapacity(regId);
            int maxTrans = this.sectionManager.getRegionTranslucentSliceCapacity(regId);

            int base = j * REGION_DRAW_META_STRIDE;
            this.shadowRegionDraws[base] = regId;
            this.shadowRegionDraws[base + 1] = totalSolid;
            this.shadowRegionDraws[base + 2] = maxSolid;
            this.shadowRegionDraws[base + 3] = totalCutout;
            this.shadowRegionDraws[base + 4] = maxCutout;
            this.shadowRegionDraws[base + 5] = totalTranslucent;
            this.shadowRegionDraws[base + 6] = maxTrans;

            long entry = metaPtr + (long) j * 32L;
            MemoryUtil.memPutInt(entry, regId);
            MemoryUtil.memPutInt(entry + 4L, totalSolid);
            MemoryUtil.memPutInt(entry + 8L, totalCutout);
            MemoryUtil.memPutInt(entry + 12L, totalTranslucent);
            MemoryUtil.memPutInt(entry + 16L, 0);
            MemoryUtil.memPutInt(entry + 20L, maxSolid);
            MemoryUtil.memPutInt(entry + 24L, maxCutout);
            MemoryUtil.memPutInt(entry + 28L, maxTrans);

            totalSolid += maxSolid;
            totalCutout += maxCutout;
            totalTranslucent += maxTrans;
            j++;
        }

        ensureShadowCapacities(Math.max(1, totalSolid), Math.max(1, totalCutout), Math.max(1, totalTranslucent));

        int flags = Nvidium.USE_MESH_SHADER_PIPELINE ? 4 : 0;
        long uboPtr = this.uploadStream.upload(this.shadowUbo, 0, UBO_SIZE);
        int mode = IrisShadowExtractor.writeShadowUniforms(
                uboPtr,
                shadowViewport,
                camChunkX,
                camChunkY,
                camChunkZ,
                flags,
                this.shadowVisibleRegions,
                px,
                py,
                pz
        );

        this.uploadStream.commit();
        if (mode == IrisShadowExtractor.MODE_CULL_ALL) {
            this.shadowVisibleRegions = 0;
            return;
        }

        VkCommandBuffer cmd = currentCommandBuffer();
        if (!Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT) {
            vkCmdFillBuffer(cmd, this.shadowSolidBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(cmd, this.shadowCutoutBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(cmd, this.shadowTranslucentBuffer.getHandle(), 0, VK_WHOLE_SIZE, 0);
            this.device.bufferBarrier(
                    cmd,
                    VK_PIPELINE_STAGE_2_CLEAR_BIT,
                    VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    this.shadowSolidBuffer,
                    this.shadowCutoutBuffer,
                    this.shadowTranslucentBuffer
            );
        }

        pushIndirectDescriptors(
                cmd,
                this.shadowUbo,
                rm.sectionBuffer,
                dummyVisBuffer,
                this.shadowRegionMetaBuffer,
                this.shadowSolidBuffer,
                this.shadowSolidBuffer,
                this.shadowCutoutBuffer,
                this.shadowTranslucentBuffer,
                this.shadowDrawCountsBuffer,
                dummyVisBuffer
        );

        this.shadowIndirectCompute.bind(cmd);
        vkCmdDispatch(cmd, this.shadowVisibleRegions, 1, 1);

        this.device.bufferBarrier(
                cmd,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
                this.shadowDrawCountsBuffer,
                this.shadowSolidBuffer,
                this.shadowCutoutBuffer,
                this.shadowTranslucentBuffer
        );
    }

    public boolean wasMainDispatchedInPrepare() {
        return this.currMainDispatchedInPrepare;
    }

    public void drawMainPrevPrimarySolid(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        if (this.prevMainVisibleRegions <= 0) {
            return;
        }
        int readSlot = this.currentPrimarySlot;
        executeIrisPassDraws(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage,
                this.prevMainRegionDraws,
                this.prevMainVisibleRegions,
                false,
                1,
                this.mainPrimarySolidBuffers[readSlot],
                this.wrappedMainPrimarySolid[readSlot],
                this.mainPrimaryCountBuffers[readSlot],
                0
        );
    }

    public void drawMainCurrentPass(
            TerrainRenderPass pass,
            FrontendRenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage,
            boolean temporalOnlySolid
    ) {
        if (this.currMainVisibleRegions <= 0) {
            return;
        }

        int writeSlot = this.currentPrimarySlot ^ 1;
        VkDeviceOnlyMappedBuffer cmdBuf;
        VkWrappedGpuBuffer wrappedCmdBuf;
        int metaOffsetIdx;
        int countWordInRegion;
        boolean reverseOrder = false;

        if (pass == DefaultTerrainRenderPasses.SOLID) {
            metaOffsetIdx = 1;
            if (temporalOnlySolid) {
                cmdBuf = this.mainTemporalSolidBuffer;
                wrappedCmdBuf = this.wrappedMainTemporalSolid;
                countWordInRegion = 1;
            } else {
                cmdBuf = this.mainPrimarySolidBuffers[writeSlot];
                wrappedCmdBuf = this.wrappedMainPrimarySolid[writeSlot];
                countWordInRegion = 0;
            }
        } else if (pass == DefaultTerrainRenderPasses.CUTOUT) {
            metaOffsetIdx = 3;
            cmdBuf = this.mainCutoutBuffer;
            wrappedCmdBuf = this.wrappedMainCutout;
            countWordInRegion = 2;
        } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
            metaOffsetIdx = 5;
            cmdBuf = this.mainTranslucentBuffer;
            wrappedCmdBuf = this.wrappedMainTranslucent;
            countWordInRegion = 3;
            reverseOrder = true;
        } else {
            return;
        }

        executeIrisPassDraws(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage,
                this.currMainRegionDraws,
                this.currMainVisibleRegions,
                reverseOrder,
                metaOffsetIdx,
                cmdBuf,
                wrappedCmdBuf,
                this.mainDrawCountsBuffer,
                countWordInRegion
        );
    }

    public void drawShadowPass(
            TerrainRenderPass pass,
            RenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage
    ) {
        if (this.shadowVisibleRegions <= 0) {
            return;
        }

        VkDeviceOnlyMappedBuffer cmdBuf;
        VkWrappedGpuBuffer wrappedCmdBuf;
        int metaOffsetIdx;
        int countWordInRegion;
        boolean reverseOrder = false;

        if (pass == DefaultTerrainRenderPasses.SOLID) {
            metaOffsetIdx = 1;
            cmdBuf = this.shadowSolidBuffer;
            wrappedCmdBuf = this.wrappedShadowSolid;
            countWordInRegion = 0;
        } else if (pass == DefaultTerrainRenderPasses.CUTOUT) {
            metaOffsetIdx = 3;
            cmdBuf = this.shadowCutoutBuffer;
            wrappedCmdBuf = this.wrappedShadowCutout;
            countWordInRegion = 2;
        } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
            metaOffsetIdx = 5;
            cmdBuf = this.shadowTranslucentBuffer;
            wrappedCmdBuf = this.wrappedShadowTranslucent;
            countWordInRegion = 3;
            reverseOrder = true;
        } else {
            return;
        }

        executeIrisPassDraws(
                pass,
                renderPass,
                chunkRenderer,
                uniformBufferManager,
                terrainSampler,
                cameraTransform,
                stage,
                this.shadowRegionDraws,
                this.shadowVisibleRegions,
                reverseOrder,
                metaOffsetIdx,
                cmdBuf,
                wrappedCmdBuf,
                this.shadowDrawCountsBuffer,
                countWordInRegion
        );
    }

    /**
     * Cleanly pauses Iris's classic {@code VkRenderPass} on {@code commandBuffer} so Intel-Nvidium can run
     * hardware depth-only dynamic rendering ({@code RegionRasterizer} + {@code SectionRasterizer}) and compute culling.
     * Returns a snapshot descriptor if paused, or {@code null} if {@code renderPass} is not an owned Iris {@code VulkanWorldCommands} pass.
     */
    public PausedIrisPass pauseIrisWorldPass(FrontendRenderPass renderPass, VkCommandBuffer commandBuffer) {
        var backend = ((FrontendRenderPassAccessor) renderPass).nvidium$getBackend();
        if (!(backend instanceof WorldRenderPass worldPass)) {
            return null;
        }
        var commands = ((WorldRenderPassAccessor) worldPass).nvidium$getCommands();
        if (!(commands instanceof VulkanWorldCommands vkCommands) || !vkCommands.isOwned()) {
            return null;
        }
        RenderPassDescriptor activeDesc = ((VulkanWorldCommandsAccessor) vkCommands).nvidium$getDescriptor();
        if (activeDesc == null) {
            return null;
        }

        vkCmdEndRenderPass(commandBuffer);
        this.device.barrier(
                commandBuffer,
                VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT
        );

        RenderPassDescriptor.Builder loadBuilder = RenderPassDescriptor.builder(activeDesc.label())
                .withRenderArea(activeDesc.renderArea());
        for (var color : activeDesc.colorAttachments()) {
            if (color != null) {
                loadBuilder.withColorAttachment(color.textureView(), Optional.empty());
            } else {
                loadBuilder.withColorAttachment(null, Optional.empty());
            }
        }
        if (activeDesc.depthAttachment() != null) {
            loadBuilder.withDepthAttachment(activeDesc.depthAttachment().textureView(), OptionalDouble.empty());
        }

        return new PausedIrisPass(vkCommands, loadBuilder.build());
    }

    public void resumeIrisWorldPass(PausedIrisPass paused, VkCommandBuffer commandBuffer) {
        if (paused == null) {
            return;
        }
        VulkanBindingState bindings = ((VulkanWorldCommandsAccessor) paused.vkCommands()).nvidium$getBindings();
        if (bindings != null) {
            bindings.reset();
        }

        this.device.barrier(
                commandBuffer,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_INPUT_BIT | VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT | VK_ACCESS_2_INDEX_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
        );

        RenderPass.RenderArea area = paused.loadDescriptor().renderArea();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ((VulkanRenderBackend) Iris.getRenderBackend()).getRenderPassCache().begin(commandBuffer, stack, paused.loadDescriptor());

            VkViewport.Buffer vp = VkViewport.calloc(1, stack)
                    .x(area.x())
                    .y(area.y())
                    .width(area.width())
                    .height(area.height())
                    .minDepth(0.0f)
                    .maxDepth(1.0f);
            vkCmdSetViewport(commandBuffer, 0, vp);

            VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
            scissor.get(0).offset().set(area.x(), area.y());
            scissor.get(0).extent().set(area.width(), area.height());
            vkCmdSetScissor(commandBuffer, 0, scissor);
        }
    }

    public void finishMainOcclusionSwap() {
        int writeSlot = this.currentPrimarySlot ^ 1;
        int neededInts = this.currMainVisibleRegions * REGION_DRAW_META_STRIDE;
        if (this.prevMainRegionDraws.length < neededInts) {
            this.prevMainRegionDraws = new int[neededInts];
        }
        if (neededInts > 0) {
            System.arraycopy(this.currMainRegionDraws, 0, this.prevMainRegionDraws, 0, neededInts);
        }
        this.prevMainVisibleRegions = this.currMainVisibleRegions;
        this.currentPrimarySlot = writeSlot;
    }

    private void executeIrisPassDraws(
            TerrainRenderPass pass,
            RenderPass renderPass,
            ChunkRenderer chunkRenderer,
            UniformBufferManager uniformBufferManager,
            GpuSampler terrainSampler,
            CameraTransform cameraTransform,
            OitStage stage,
            int[] regionDrawArray,
            int regionCount,
            boolean reverseOrder,
            int metaOffsetIdx,
            VkDeviceOnlyMappedBuffer rawIndirectBuffer,
            VkWrappedGpuBuffer wrappedIndirectBuffer,
            VkDeviceOnlyMappedBuffer drawCountsBuffer,
            int countWordInRegion
    ) {
        if (regionCount <= 0 || !(chunkRenderer instanceof ShaderChunkRendererAccessor shaderAccess)) {
            return;
        }

        // Quick scan to check if at least one visible region has geometry in this pass
        boolean anyNonEmptyRegion = false;
        for (int j = 0; j < regionCount; j++) {
            if (regionDrawArray[j * REGION_DRAW_META_STRIDE + metaOffsetIdx + 1] > 0) {
                anyNonEmptyRegion = true;
                break;
            }
        }
        if (!anyNonEmptyRegion) {
            return;
        }

        shaderAccess.nvidium$begin(pass, stage);
        try {
            RenderPipeline activeProgram = shaderAccess.nvidium$getActiveProgram();
            if (activeProgram == null) {
                return;
            }

            renderPass.setPipeline(RenderSystem.getCompiledPipeline(activeProgram));
            renderPass.setIndexBuffer(this.sharedQuadIndexBuffer.getGpuBuffer(), IndexType.INT);
            renderPass.setUniform("u_Globals", uniformBufferManager.getUniformBuffer());
            renderPass.setUniform("u_SectionTimeInfo", this.wrappedSectionTimeBuffer);
            renderPass.setUniform(
                    "u_LightTex",
                    Minecraft.getInstance().gameRenderer.lightmap(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR)
            );
            renderPass.setUniform("u_BlockTex", pass.getAtlas(), terrainSampler);
            renderPass.setVertexBuffer(0, this.wrappedTerrainArenaBuffer.slice());

            VkCommandBuffer cmd = currentCommandBuffer();
            RegionManager rm = this.sectionManager.getRegionManager();
            long nowMs = System.currentTimeMillis();
            boolean useIndirectCount = Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer pushBuf = stack.malloc(20);
                long pushAddr = MemoryUtil.memAddress(pushBuf);

                int start = reverseOrder ? (regionCount - 1) : 0;
                int end = reverseOrder ? -1 : regionCount;
                int step = reverseOrder ? -1 : 1;

                for (int j = start; j != end; j += step) {
                    int base = j * REGION_DRAW_META_STRIDE;
                    int regId = regionDrawArray[base];
                    if (!rm.regionExists(regId)) {
                        continue;
                    }
                    int cmdStart = regionDrawArray[base + metaOffsetIdx];
                    int maxDraws = regionDrawArray[base + metaOffsetIdx + 1];
                    if (maxDraws <= 0) {
                        continue;
                    }

                    float relX = (float) ((rm.getRegionCoordX(regId) << 7) - cameraTransform.intX);
                    float relY = (float) ((rm.getRegionCoordY(regId) << 6) - cameraTransform.intY);
                    float relZ = (float) ((rm.getRegionCoordZ(regId) << 7) - cameraTransform.intZ);

                    long elapsed = Math.max(0L, nowMs - rm.getRegionCreationTimeMs(regId));
                    int currentTimeDelta = elapsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) elapsed;
                    int texelRegionId = (regId + 1 < this.texelRegionCapacity) ? (regId + 1) : 0;

                    MemoryUtil.memPutFloat(pushAddr, relX);
                    MemoryUtil.memPutFloat(pushAddr + 4L, relY);
                    MemoryUtil.memPutFloat(pushAddr + 8L, relZ);
                    MemoryUtil.memPutInt(pushAddr + 12L, currentTimeDelta);
                    MemoryUtil.memPutInt(pushAddr + 16L, texelRegionId);
                    pushBuf.position(0).limit(20);

                    renderPass.pushConstants(pushBuf);

                    long cmdByteOffset = (long) cmdStart * INDIRECT_CMD_BYTES;
                    if (useIndirectCount) {
                        // Trigger WorldRenderPass.beforeDraw() (binds ExtendedShader, descriptors, DrawUniforms, and pushes buf20)
                        renderPass.drawIndexedIndirect(wrappedIndirectBuffer.slice(cmdByteOffset, INDIRECT_CMD_BYTES), 0);
                        long countByteOffset = ((long) j * 4L + countWordInRegion) * 4L;
                        vkCmdDrawIndexedIndirectCount(
                                cmd,
                                rawIndirectBuffer.getHandle(),
                                cmdByteOffset,
                                drawCountsBuffer.getHandle(),
                                countByteOffset,
                                maxDraws,
                                INDIRECT_CMD_BYTES
                        );
                    } else {
                        long sliceBytes = (long) maxDraws * INDIRECT_CMD_BYTES;
                        renderPass.drawIndexedIndirect(wrappedIndirectBuffer.slice(cmdByteOffset, sliceBytes), maxDraws);
                    }
                }
            }
        } finally {
            shaderAccess.nvidium$end();
        }
    }

    private void pushIndirectDescriptors(
            VkCommandBuffer commandBuffer,
            VkBuffer ubo,
            VkBuffer sectionBuffer,
            VkBuffer sectionVisBuffer,
            VkBuffer regionMetaBuffer,
            VkBuffer primarySolidBuffer,
            VkBuffer temporalSolidBuffer,
            VkBuffer cutoutBuffer,
            VkBuffer translucentBuffer,
            VkBuffer drawCountsBuffer,
            VkBuffer regionVisBuffer
    ) {
        VkBuffer[] buffers = {
                ubo,
                sectionBuffer,
                sectionVisBuffer,
                regionMetaBuffer,
                primarySolidBuffer,
                temporalSolidBuffer,
                cutoutBuffer,
                translucentBuffer,
                drawCountsBuffer,
                regionVisBuffer
        };

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorBufferInfo.Buffer infos = VkDescriptorBufferInfo.calloc(PUSH_DESCRIPTOR_BINDINGS, stack);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(PUSH_DESCRIPTOR_BINDINGS, stack);

            for (int i = 0; i < PUSH_DESCRIPTOR_BINDINGS; i++) {
                infos.get(i)
                        .buffer(buffers[i].getHandle())
                        .offset(0)
                        .range(i == 0 ? UBO_SIZE : VK_WHOLE_SIZE);

                writes.get(i)
                        .sType$Default()
                        .dstBinding(i)
                        .dstArrayElement(0)
                        .descriptorCount(1)
                        .descriptorType(i == 0 ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.create(infos.get(i).address(), 1));
            }

            vkCmdPushDescriptorSetKHR(
                    commandBuffer,
                    VK_PIPELINE_BIND_POINT_COMPUTE,
                    this.pipelineLayout,
                    0,
                    writes
            );
        }
    }

    private static VkCommandBuffer currentCommandBuffer() {
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        VulkanCommandEncoder vkEncoder = (VulkanCommandEncoder) ((FrontendCommandEncoderAccessor) encoder).nvidium$getCommandEncoderBackend();
        return vkEncoder.commandBuffer();
    }

    public void delete() {
        this.sectionManager.setSectionTimeCallback(null);

        this.mainIndirectCompute.delete();
        this.shadowIndirectCompute.delete();
        this.sharedQuadIndexBuffer.delete();

        this.wrappedTerrainArenaBuffer.close();
        this.wrappedSectionTimeBuffer.close();
        this.sectionTimeBuffer.delete();

        this.mainUbo.delete();
        this.mainRegionMetaBuffer.delete();
        this.mainDrawCountsBuffer.delete();
        for (int s = 0; s < 2; s++) {
            this.wrappedMainPrimarySolid[s].close();
            this.mainPrimarySolidBuffers[s].delete();
            this.mainPrimaryCountBuffers[s].delete();
        }
        this.wrappedMainTemporalSolid.close();
        this.mainTemporalSolidBuffer.delete();
        this.wrappedMainCutout.close();
        this.mainCutoutBuffer.delete();
        this.wrappedMainTranslucent.close();
        this.mainTranslucentBuffer.delete();

        this.shadowUbo.delete();
        this.shadowRegionMetaBuffer.delete();
        this.shadowDrawCountsBuffer.delete();
        this.wrappedShadowSolid.close();
        this.shadowSolidBuffer.delete();
        this.wrappedShadowCutout.close();
        this.shadowCutoutBuffer.delete();
        this.wrappedShadowTranslucent.close();
        this.shadowTranslucentBuffer.delete();

        VkDevice rawDevice = this.device.getVkDevice().vkDevice();
        vkDestroyPipelineLayout(rawDevice, this.pipelineLayout, null);
        vkDestroyDescriptorSetLayout(rawDevice, this.descriptorSetLayout, null);
    }

    public record PausedIrisPass(VulkanWorldCommands vkCommands, RenderPassDescriptor loadDescriptor) {
    }
}
