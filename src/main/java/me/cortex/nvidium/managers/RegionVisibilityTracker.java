package me.cortex.nvidium.managers;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.renderers.MdiMeshletExpanderPhase;
import me.cortex.nvidium.util.DownloadTaskStream;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Optional;

import static org.lwjgl.vulkan.EXTMeshShader.vkCmdDrawMeshTasksEXT;
import static org.lwjgl.vulkan.VK10.vkCmdDrawIndexed;
import static org.lwjgl.vulkan.VK13.*;

public class RegionVisibilityTracker {
    private final VkPipeline shader;
    private final VkRenderDevice device;

    private final DownloadTaskStream downStream;
    private final int[] frustum;
    private final int[] visible;

    public RegionVisibilityTracker(VkRenderDevice device, VkPipelineLayout layout, DownloadTaskStream downStream, int maxRegions) {
        this.device = device;
        this.downStream = downStream;
        this.visible = new int[maxRegions];
        this.frustum = new int[maxRegions];

        var builder = VkPipeline.make();
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            builder.addSource(VkShaderType.MESH, Identifier.fromNamespaceAndPath("nvidium", "occlusion/queries/region/mesh.glsl"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "occlusion/queries/region/fragment.frag"));
        } else {
            builder.addSource(VkShaderType.VERTEX, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.vert"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.frag"));
        }
        shader = builder
                .withLayout(layout)
                .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
                .withDepthTest(true)
                .withDepthWrite(false)
                .withRepresentativeFragmentTest(true)
                .compile();
    }

    private int fram = 0;

    public void computeVisibility(VkCommandBuffer commandBuffer, int regionCount) {
        if (regionCount <= 0) {
            return;
        }
        shader.bind(commandBuffer);
        fram++;
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            vkCmdDrawMeshTasksEXT(commandBuffer, regionCount, 1, 1);
        } else {
            vkCmdDrawIndexed(commandBuffer, MdiMeshletExpanderPhase.CUBE_INDEX_COUNT, regionCount, MdiMeshletExpanderPhase.CUBE_FIRST_INDEX, 0, 0);
        }
    }

    public void tickDownload(VkCommandBuffer commandBuffer, int regionCount, VkBuffer regionVisibilityBuffer, short[] regionMapping) {
        if (regionCount <= 0 || regionMapping == null) {
            return;
        }
        device.bufferBarrier(commandBuffer,
                Nvidium.rasterWriteStageMask2(),
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                VK_PIPELINE_STAGE_2_COPY_BIT,
                VK_ACCESS_2_TRANSFER_READ_BIT,
                regionVisibilityBuffer
        );

        boolean isMesh = Nvidium.USE_MESH_SHADER_PIPELINE;
        int downloadBytes = isMesh ? regionCount : (regionCount * 4);
        short[] mappingSnapshot = regionMapping.clone();

        downStream.download(regionVisibilityBuffer, 0, downloadBytes, ptr -> {
            for (int i = 0; i < mappingSnapshot.length; i++) {
                int regIdx = Short.toUnsignedInt(mappingSnapshot[i]);
                if (regIdx >= frustum.length) {
                    continue;
                }
                boolean wasVisible = isMesh
                        ? (MemoryUtil.memGetByte(ptr + i) == 1)
                        : (MemoryUtil.memGetInt(ptr + (long) i * 4L) != 0);
                frustum[regIdx]++;
                if (wasVisible) {
                    visible[regIdx] = fram;
                }
            }
        });
    }

    public void delete() {
        shader.delete();
    }

    public void resetRegion(int id) {
        frustum[id] = 0;
        visible[id] = 0;
    }

    public int findMostLikelyLeastSeenRegion(int maxIndex) {
        int maxRank = Integer.MIN_VALUE;
        int id = -1;
        for (int i = 0; i < maxIndex; i++) {
            if (frustum[i] <= 200) {
                continue;
            }
            int rank = -visible[i];
            if (maxRank < rank) {
                maxRank = rank;
                id = i;
            }
        }
        return id;
    }
}
