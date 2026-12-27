package me.cortex.nvidium.mixin.minecraft;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.intel.IntelGpuCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import static org.lwjgl.vulkan.VK10.VK_QUEUE_SPARSE_BINDING_BIT;

@Mixin(VulkanPhysicalDevice.class)
public class MixinVulkanPhysicalDevice {
    @ModifyArg(
            method = "<init>",
            at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanUtils;hasAllBits(II)Z", ordinal = 0),
            index = 1
    )
    private int intelNvidium$requestSparseGraphicsQueueIfAvailable(int flags, @Local(argsOnly = true) VkPhysicalDevice vkPhysicalDevice) {
        if (Nvidium.config.disable_sparse_buffers) {
            return flags;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (IntelGpuCapabilities.checkHasSparseGraphicsQueue(vkPhysicalDevice, stack)) {
                Nvidium.LOGGER.info("Graphics queue supports VK_QUEUE_SPARSE_BINDING_BIT; requesting sparse-capable queue");
                return flags | VK_QUEUE_SPARSE_BINDING_BIT;
            }
        } catch (Throwable t) {
            Nvidium.LOGGER.warn("Could not query sparse queue capabilities, continuing without sparse queue flag", t);
        }
        return flags;
    }
}
