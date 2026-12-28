package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.*;

public class MdiMeshletExpanderPhase extends Phase {
    public static final int MAX_PRIMARY_MESHLETS = 393_216;
    public static final int MAX_TEMPORAL_MESHLETS = 65_536;
    public static final int MAX_TRANSLUCENT_MESHLETS = 65_536;
    public static final int TEMPORAL_MESHLET_BASE = MAX_PRIMARY_MESHLETS;
    public static final int TRANSLUCENT_MESHLET_BASE = MAX_PRIMARY_MESHLETS + MAX_TEMPORAL_MESHLETS;
    public static final int TOTAL_MESHLET_CAPACITY = MAX_PRIMARY_MESHLETS + MAX_TEMPORAL_MESHLETS + MAX_TRANSLUCENT_MESHLETS;

    // 4 VkDrawIndexedIndirectCommand slots padded to 32 bytes (8 uints) each
    public static final long INDIRECT_SLOT_SECTION_RASTER = 0L;
    public static final long INDIRECT_SLOT_PRIMARY = 32L;
    public static final long INDIRECT_SLOT_TEMPORAL = 64L;
    public static final long INDIRECT_SLOT_TRANSLUCENT = 96L;
    public static final long INDIRECT_BUFFER_SIZE = 128L;

    public static final int CUBE_FIRST_INDEX = 96;
    public static final int CUBE_INDEX_COUNT = 36;
    public static final int MESHLET_INDEX_COUNT = 96;

    private static final int[] CUBE_TRIS = {
            0, 1, 2,  1, 3, 2,
            0, 2, 6,  6, 4, 0,
            0, 4, 5,  5, 1, 0,
            1, 5, 7,  7, 3, 1,
            4, 6, 7,  7, 5, 4,
            2, 7, 6,  2, 3, 7
    };

    private final VkPipeline sectionCullShader;
    private final VkPipeline primaryMeshletShader;
    private final VkPipeline temporalMeshletShader;
    private final VkPipeline translucentMeshletShader;
    private final VkDeviceOnlyMappedBuffer staticIndexBuffer;

    public MdiMeshletExpanderPhase(VkRenderDevice device, UploadingBufferStream uploadStream, VkPipelineLayout layout) {
        this.sectionCullShader = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "mdi/section_cull.comp"))
                .withLayout(layout)
                .compileCompute();

        this.primaryMeshletShader = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "mdi/terrain_meshlet_builder.comp"))
                .withLayout(layout)
                .compileCompute();

        this.temporalMeshletShader = VkPipeline.make()
                .nextSourceShaderDefines(ShaderDefines.builder().define("TEMPORAL_PASS"))
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "mdi/terrain_meshlet_builder.comp"))
                .withLayout(layout)
                .compileCompute();

        this.translucentMeshletShader = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, Identifier.fromNamespaceAndPath("nvidium", "mdi/translucent_meshlet_builder.comp"))
                .withLayout(layout)
                .compileCompute();

        // 96 uint16 quad indices (16 quads) + 36 uint16 cube indices = 132 shorts = 264 bytes
        int totalIndices = MESHLET_INDEX_COUNT + CUBE_INDEX_COUNT;
        this.staticIndexBuffer = device.createDeviceOnlyMappedBuffer(
                totalIndices * 2L,
                VK_BUFFER_USAGE_INDEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "MdiStaticIndexBuffer"
        );

        long ptr = uploadStream.upload(this.staticIndexBuffer, 0, totalIndices * 2L);
        int cursor = 0;
        for (int q = 0; q < 16; q++) {
            int v = q * 4;
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 0));
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 1));
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 2));
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 2));
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 3));
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) (v + 0));
        }
        for (int idx : CUBE_TRIS) {
            MemoryUtil.memPutShort(ptr + (cursor++) * 2L, (short) idx);
        }
    }

    public VkDeviceOnlyMappedBuffer getStaticIndexBuffer() {
        return staticIndexBuffer;
    }

    public void bindStaticIndexBuffer(VkCommandBuffer commandBuffer) {
        vkCmdBindIndexBuffer(commandBuffer, staticIndexBuffer.getHandle(), 0, VK_INDEX_TYPE_UINT16);
    }

    public static void writeResetIndirectSlot(VkCommandBuffer commandBuffer, VkDeviceOnlyMappedBuffer indirectBuffer, long slotOffset, int indexCount, int firstIndex, int firstInstance) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer data = stack.calloc(20);
            data.putInt(0, indexCount);
            data.putInt(4, 0); // instanceCount = 0
            data.putInt(8, firstIndex);
            data.putInt(12, 0); // vertexOffset = 0
            data.putInt(16, firstInstance);
            vkCmdUpdateBuffer(commandBuffer, indirectBuffer.getHandle(), slotOffset, data);
        }
    }

    public void resetSectionRasterCommand(VkCommandBuffer commandBuffer, VkDeviceOnlyMappedBuffer indirectBuffer) {
        writeResetIndirectSlot(commandBuffer, indirectBuffer, INDIRECT_SLOT_SECTION_RASTER, CUBE_INDEX_COUNT, CUBE_FIRST_INDEX, 0);
    }

    public void resetTerrainMeshletCommands(VkCommandBuffer commandBuffer, VkDeviceOnlyMappedBuffer indirectBuffer) {
        writeResetIndirectSlot(commandBuffer, indirectBuffer, INDIRECT_SLOT_PRIMARY, MESHLET_INDEX_COUNT, 0, 0);
        writeResetIndirectSlot(commandBuffer, indirectBuffer, INDIRECT_SLOT_TEMPORAL, MESHLET_INDEX_COUNT, 0, TEMPORAL_MESHLET_BASE);
        writeResetIndirectSlot(commandBuffer, indirectBuffer, INDIRECT_SLOT_TRANSLUCENT, MESHLET_INDEX_COUNT, 0, TRANSLUCENT_MESHLET_BASE);
    }

    public void dispatchSectionCull(VkCommandBuffer commandBuffer, int regionCount) {
        if (regionCount <= 0) {
            return;
        }
        sectionCullShader.bind(commandBuffer);
        vkCmdDispatch(commandBuffer, regionCount, 1, 1);
    }

    public void dispatchMeshletBuilders(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount, boolean includeTemporal) {
        if (regionCount <= 0) {
            return;
        }
        timing.begin(commandEncoder);
        primaryMeshletShader.bind(commandBuffer);
        vkCmdDispatch(commandBuffer, regionCount, 1, 1);

        if (includeTemporal) {
            temporalMeshletShader.bind(commandBuffer);
            vkCmdDispatch(commandBuffer, regionCount, 1, 1);
        }

        translucentMeshletShader.bind(commandBuffer);
        vkCmdDispatch(commandBuffer, 1, 1, 1);
        timing.end(commandEncoder);
    }

    public void delete() {
        timing.free();
        sectionCullShader.delete();
        primaryMeshletShader.delete();
        temporalMeshletShader.delete();
        translucentMeshletShader.delete();
        staticIndexBuffer.delete();
    }
}
