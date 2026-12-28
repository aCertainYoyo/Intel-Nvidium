package me.cortex.nvidium.mixin.iris;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import net.irisshaders.iris.vulkan.VulkanBindingState;
import net.irisshaders.iris.vulkan.VulkanWorldCommands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = VulkanWorldCommands.class, remap = false)
public interface VulkanWorldCommandsAccessor {
    @Accessor("descriptor")
    RenderPassDescriptor nvidium$getDescriptor();

    @Accessor("bindings")
    VulkanBindingState nvidium$getBindings();
}
