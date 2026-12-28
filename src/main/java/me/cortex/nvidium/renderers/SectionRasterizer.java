package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Optional;

import static org.lwjgl.vulkan.EXTMeshShader.vkCmdDrawMeshTasksEXT;
import static org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect;

public class SectionRasterizer extends Phase {
    private final VkPipeline shader;
    private final VkPipeline depthOnlyShader;

    public SectionRasterizer(int debug, boolean writeDepth, VkPipelineLayout layout) {
        this.shader = compileVariant(debug, writeDepth, layout, false);
        this.depthOnlyShader = compileVariant(0, false, layout, true);
    }

    private static VkPipeline compileVariant(int debug, boolean writeDepth, VkPipelineLayout layout, boolean depthOnly) {
        var builder = VkPipeline.make();
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            builder.addSource(VkShaderType.TASK, Identifier.fromNamespaceAndPath("nvidium", "occlusion/section_raster/task.glsl"))
                   .addSource(VkShaderType.MESH, Identifier.fromNamespaceAndPath("nvidium", "occlusion/section_raster/mesh.glsl"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "occlusion/section_raster/fragment.glsl"));
        } else {
            builder.addSource(VkShaderType.VERTEX, Identifier.fromNamespaceAndPath("nvidium", "mdi/section_raster.vert"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "mdi/section_raster.frag"));
        }
        builder.withLayout(layout);
        if (depthOnly) {
            builder.withNoColorTargets();
        } else {
            builder.withColorTargetState(debug == 2
                    ? ColorTargetState.DEFAULT
                    : new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE)
            );
        }
        return builder
                .withDepthTest(true)
                .withDepthWrite(debug == 2 && writeDepth && !depthOnly)
                .withRepresentativeFragmentTest(debug == 0)
                .compile();
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount, VkDeviceOnlyMappedBuffer mdiIndirectBuffer) {
        raster(commandEncoder, commandBuffer, regionCount, mdiIndirectBuffer, false);
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount, VkDeviceOnlyMappedBuffer mdiIndirectBuffer, boolean depthOnly) {
        if (regionCount <= 0) {
            return;
        }
        (depthOnly ? depthOnlyShader : shader).bind(commandBuffer);
        timing.begin(commandEncoder);
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            vkCmdDrawMeshTasksEXT(commandBuffer, regionCount, 1, 1);
        } else {
            vkCmdDrawIndexedIndirect(commandBuffer, mdiIndirectBuffer.getHandle(), MdiMeshletExpanderPhase.INDIRECT_SLOT_SECTION_RASTER, 1, 32);
        }
        timing.end(commandEncoder);
    }

    public void delete() {
        timing.free();
        shader.delete();
        depthOnlyShader.delete();
    }
}
