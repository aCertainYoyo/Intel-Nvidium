package me.cortex.nvidium.mixin.iris;

import net.irisshaders.iris.shadows.frustum.BoxCuller;
import net.irisshaders.iris.shadows.frustum.advanced.SafeZoneCullingFrustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = SafeZoneCullingFrustum.class, remap = false)
public interface SafeZoneCullingFrustumAccessor {
    @Accessor("distanceCuller")
    BoxCuller nvidium$getDistanceCuller();
}
