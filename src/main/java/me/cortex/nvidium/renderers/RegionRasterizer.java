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

    public RegionRasterizer(int debug, boolean writeDepth, VkPipelineLayout layout) {
        var builder = VkPipeline.make();
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            builder.addSource(VkShaderType.MESH, Identifier.fromNamespaceAndPath("nvidium", "occlusion/region_raster/mesh.glsl"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "occlusion/region_raster/fragment.frag"));
        } else {
            builder.addSource(VkShaderType.VERTEX, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.vert"))
                   .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "mdi/region_raster.frag"));
        }
        shader = builder
                .withLayout(layout)
                .withColorTargetState(debug == 1
                        ? ColorTargetState.DEFAULT
                        : new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE)
                )
                .withDepthTest(true)
                .withDepthWrite(debug == 1 && writeDepth)
                .withRepresentativeFragmentTest(debug == 0)
                .compile();
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int regionCount) {
        if (regionCount <= 0) {
            return;
        }
        shader.bind(commandBuffer);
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
    }
}
