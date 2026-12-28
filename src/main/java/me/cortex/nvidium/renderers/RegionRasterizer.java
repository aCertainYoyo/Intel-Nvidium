package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Optional;

import static org.lwjgl.vulkan.EXTMeshShader.vkCmdDrawMeshTasksEXT;
import static org.lwjgl.vulkan.VK10.vkCmdDrawIndexed;

public class RegionRasterizer extends Phase {
    private final VkPipeline shader;
    private final VkPipeline depthOnlyShader;

    public RegionRasterizer(int debug, boolean writeDepth, VkPipelineLayout layout) {
        this.shader = compileVariant(debug, writeDepth, layout, false);
        this.depthOnlyShader = compileVariant(0, false, layout, true);
    }

    private static VkPipeline compileVariant(int debug, boolean writeDepth, VkPipelineLayout layout, boolean depthOnly) {
        var builder = VkPipeline.make();
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            builder.addSource(VkShaderType.MESH, Identifier.fromNamespaceAndPath("nvidium", "occlusion/region_raster/mesh.glsl"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "occlusion/region_raster/fragment.frag"));
        } else {
            builder.addSource(VkShaderType.VERTEX, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.vert"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.frag"));
        }
        builder.withLayout(layout);
        if (depthOnly) {
            builder.withNoColorTargets();
        } else {
            builder.withColorTargetState(debug == 1
                    ? ColorTargetState.DEFAULT
                    : new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE)
            );
        }
        return builder
                .withDepthTest(true)
                .withDepthWrite(debug == 1 && writeDepth && !depthOnly)
                .withRepresentativeFragmentTest(debug == 0)
                .compile();
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount) {
        raster(commandEncoder, commandBuffer, regionCount, false);
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount, boolean depthOnly) {
        if (regionCount <= 0) {
            return;
        }
        (depthOnly ? depthOnlyShader : shader).bind(commandBuffer);
        timing.begin(commandEncoder);
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            vkCmdDrawMeshTasksEXT(commandBuffer, regionCount, 1, 1);
        } else {
            vkCmdDrawIndexed(commandBuffer, MdiMeshletExpanderPhase.CUBE_INDEX_COUNT, regionCount, MdiMeshletExpanderPhase.CUBE_FIRST_INDEX, 0, 0);
        }
        timing.end(commandEncoder);
    }

    public void delete() {
        timing.free();
        shader.delete();
        depthOnlyShader.delete();
    }
}
