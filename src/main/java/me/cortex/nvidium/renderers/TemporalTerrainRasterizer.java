package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.textures.GpuSampler;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT;
import static org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect;

public class TemporalTerrainRasterizer extends Phase {
    private final VkPipeline shader;

    public TemporalTerrainRasterizer(VkPipelineLayout layout) {
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            shader = VkPipeline.make()
                    .addSource(VkShaderType.TASK, Identifier.fromNamespaceAndPath("nvidium", "terrain/temporal_task.glsl"))
                    .addSource(VkShaderType.MESH, Identifier.fromNamespaceAndPath("nvidium", "terrain/mesh.glsl"))
                    .nextSourceShaderDefines(ShaderDefines.builder().define("ALPHA_CUTOUT", 0.5f))
                    .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "terrain/frag.frag"))
                    .withLayout(layout)
                    .withColorTargetState(ColorTargetState.DEFAULT)
                    .withDepthTest(true)
                    .withDepthWrite(true)
                    .withSubgroupSize32Lock(true)
                    .compile();
        } else {
            shader = VkPipeline.make()
                    .addSource(VkShaderType.VERTEX, Identifier.fromNamespaceAndPath("nvidium", "mdi/terrain.vert"))
                    .nextSourceShaderDefines(ShaderDefines.builder().define("ALPHA_CUTOUT", 0.5f))
                    .addSource(VkShaderType.FRAGMENT, Identifier.fromNamespaceAndPath("nvidium", "mdi/terrain.frag"))
                    .withLayout(layout)
                    .withColorTargetState(ColorTargetState.DEFAULT)
                    .withDepthTest(true)
                    .withDepthWrite(true)
                    .compile();
        }
    }

    public void raster(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, VkPipelineLayout layout, TerrainRenderPass pass, int regionCount, VkDeviceOnlyMappedBuffer indirectBuffer, GpuSampler terrainSampler) {
        shader.bind(commandBuffer);
        PrimaryTerrainRasterizer.bindTextures(commandBuffer, layout, pass, terrainSampler);

        timing.begin(commandEncoder);
        if (Nvidium.USE_MESH_SHADER_PIPELINE) {
            vkCmdDrawMeshTasksIndirectEXT(commandBuffer, indirectBuffer.getHandle(), 0, regionCount, 16);
        } else {
            vkCmdDrawIndexedIndirect(commandBuffer, indirectBuffer.getHandle(), MdiMeshletExpanderPhase.INDIRECT_SLOT_TEMPORAL, 1, 32);
        }
        timing.end(commandEncoder);
    }

    public void delete() {
        timing.free();
        shader.delete();
    }
}
