package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.shader.VkPipeline;
import me.cortex.nvidium.vk.shader.VkPipelineLayout;
import me.cortex.nvidium.vk.shader.VkShaderType;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.vkCmdDispatch;

public class SortRegionSectionPhase extends Phase {
    private final VkPipeline shader;

    public SortRegionSectionPhase(VkPipelineLayout layout) {
        Identifier path = Nvidium.USE_MESH_SHADER_PIPELINE
                ? Identifier.fromNamespaceAndPath("nvidium", "sorting/region_section_sorter.comp")
                : Identifier.fromNamespaceAndPath("nvidium", "mdi/region_section_sorter.comp");
        shader = VkPipeline.make()
                .addSource(VkShaderType.COMPUTE, path)
                .withLayout(layout)
                .withSubgroupSize32Lock(true)
                .compileCompute();
    }

    public void dispatch(CommandEncoder commandEncoder, VkCommandBuffer commandBuffer, int sortingRegionCount) {
        if (sortingRegionCount <= 0) {
            return;
        }
        shader.bind(commandBuffer);
        timing.begin(commandEncoder);
        vkCmdDispatch(commandBuffer, sortingRegionCount, 1, 1);
        timing.end(commandEncoder);
    }

    public void delete() {
        timing.free();
        shader.delete();
    }
}
