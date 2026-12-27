package me.cortex.nvidium.mixin.minecraft;

import com.mojang.renderpearl.api.device.GpuBackend;
import me.cortex.nvidium.Nvidium;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PreferredGraphicsApi.class)
public class MixinPreferredGraphicsApi {
    @Inject(method = "getBackendsToTry", at = @At("HEAD"), cancellable = true)
    private void intelNvidium$preferVulkanWhenDefault(CallbackInfoReturnable<GpuBackend[]> cir) {
        if ((Object) this == PreferredGraphicsApi.DEFAULT
                && Nvidium.config.auto_prefer_vulkan
                && !Nvidium.FORCE_DISABLE
                && !Boolean.getBoolean("intelnvidium.preferOpenGL")) {
            Nvidium.LOGGER.info("Intel-Nvidium auto-preferring Vulkan backend (with OpenGL fallback)");
            cir.setReturnValue(PreferredGraphicsApi.VULKAN.getBackendsToTry());
        }
    }
}
