package me.cortex.nvidium.mixin.iris;

import net.irisshaders.iris.shadows.frustum.BoxCuller;
import net.irisshaders.iris.shadows.frustum.fallback.BoxCullingFrustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BoxCullingFrustum.class, remap = false)
public interface BoxCullingFrustumAccessor {
    @Accessor("boxCuller")
    BoxCuller nvidium$getBoxCuller();
}
