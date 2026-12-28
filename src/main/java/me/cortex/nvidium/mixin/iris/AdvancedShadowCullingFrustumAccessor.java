package me.cortex.nvidium.mixin.iris;

import net.irisshaders.iris.shadows.frustum.BoxCuller;
import net.irisshaders.iris.shadows.frustum.advanced.AdvancedShadowCullingFrustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = AdvancedShadowCullingFrustum.class, remap = false)
public interface AdvancedShadowCullingFrustumAccessor {
    @Accessor("planes")
    float[][] nvidium$getPlanes();

    @Accessor("planeCount")
    int nvidium$getPlaneCount();

    @Accessor("boxCuller")
    BoxCuller nvidium$getBoxCuller();
}
