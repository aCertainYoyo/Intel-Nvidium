package me.cortex.nvidium.iris;

import me.cortex.nvidium.mixin.iris.AdvancedShadowCullingFrustumAccessor;
import me.cortex.nvidium.mixin.iris.BoxCullerAccessor;
import me.cortex.nvidium.mixin.iris.BoxCullingFrustumAccessor;
import me.cortex.nvidium.mixin.iris.SafeZoneCullingFrustumAccessor;
import me.cortex.nvidium.mixin.sodium.ViewportAccessor;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.irisshaders.iris.shadows.frustum.BoxCuller;
import net.irisshaders.iris.shadows.frustum.CullEverythingFrustum;
import net.irisshaders.iris.shadows.frustum.advanced.AdvancedShadowCullingFrustum;
import net.irisshaders.iris.shadows.frustum.advanced.SafeZoneCullingFrustum;
import net.irisshaders.iris.shadows.frustum.fallback.BoxCullingFrustum;
import org.lwjgl.system.MemoryUtil;

/**
 * Extracts Iris shadow frustum clipping planes and distance/safe-zone bounds into the GPU uniform buffer
 * for per-section shadow culling in {@code iris_shadow_indirect.comp}.
 */
public final class IrisShadowExtractor {
    public static final int MODE_ALL_SECTIONS = 0;
    public static final int MODE_ADVANCED_FRUSTUM = 1;
    public static final int MODE_SAFE_ZONE_FRUSTUM = 2;
    public static final int MODE_BOX_ONLY = 3;
    public static final int MODE_CULL_ALL = 4;

    public static final int MAX_PLANES = 16;
    public static final float SECTION_MARGIN = 1.125f;

    private IrisShadowExtractor() {
    }

    /**
     * Writes the shadow frustum parameters into {@code uboAddr} (matching {@code IrisIndirectUniforms} layout).
     * Expects {@code uboAddr} to point to the start of the 320-byte uniform block.
     */
    public static int writeShadowUniforms(
            long uboAddr,
            Viewport shadowViewport,
            int camChunkX,
            int camChunkY,
            int camChunkZ,
            int flags,
            int visibleRegionCount,
            double fallbackCamX,
            double fallbackCamY,
            double fallbackCamZ
    ) {
        MemoryUtil.memSet(uboAddr, 0, 320L);

        // ivec4 camChunkAndFlags (offset 0)
        MemoryUtil.memPutInt(uboAddr, camChunkX);
        MemoryUtil.memPutInt(uboAddr + 4L, camChunkY);
        MemoryUtil.memPutInt(uboAddr + 8L, camChunkZ);
        MemoryUtil.memPutInt(uboAddr + 12L, flags);

        int mode = MODE_ALL_SECTIONS;
        int planeCount = 0;
        float centerX = (float) fallbackCamX;
        float centerY = (float) fallbackCamY;
        float centerZ = (float) fallbackCamZ;
        float innerBoxMaxDist = -1.0f;
        float outerBoxMaxDist = -1.0f;

        if (shadowViewport != null) {
            var vpAccess = (ViewportAccessor) (Object) shadowViewport;
            var transform = vpAccess.nvidium$getTransform();
            if (transform != null) {
                centerX = (float) transform.x;
                centerY = (float) transform.y;
                centerZ = (float) transform.z;
            }

            Object frustum = vpAccess.nvidium$getFrustum();
            if (frustum instanceof CullEverythingFrustum) {
                mode = MODE_CULL_ALL;
            } else if (frustum instanceof SafeZoneCullingFrustum safeZone) {
                mode = MODE_SAFE_ZONE_FRUSTUM;
                centerX = (float) safeZone.x;
                centerY = (float) safeZone.y;
                centerZ = (float) safeZone.z;

                var advAccess = (AdvancedShadowCullingFrustumAccessor) safeZone;
                var szAccess = (SafeZoneCullingFrustumAccessor) safeZone;
                BoxCuller voxelBox = advAccess.nvidium$getBoxCuller();
                BoxCuller distBox = szAccess.nvidium$getDistanceCuller();
                if (voxelBox != null) {
                    innerBoxMaxDist = (float) ((BoxCullerAccessor) voxelBox).nvidium$getMaxDistance();
                }
                if (distBox != null) {
                    outerBoxMaxDist = (float) ((BoxCullerAccessor) distBox).nvidium$getMaxDistance();
                }
                planeCount = copyPlanes(uboAddr + 64L, advAccess.nvidium$getPlanes(), advAccess.nvidium$getPlaneCount());
            } else if (frustum instanceof AdvancedShadowCullingFrustum adv) {
                mode = MODE_ADVANCED_FRUSTUM;
                centerX = (float) adv.x;
                centerY = (float) adv.y;
                centerZ = (float) adv.z;

                var advAccess = (AdvancedShadowCullingFrustumAccessor) adv;
                BoxCuller box = advAccess.nvidium$getBoxCuller();
                if (box != null) {
                    outerBoxMaxDist = (float) ((BoxCullerAccessor) box).nvidium$getMaxDistance();
                }
                planeCount = copyPlanes(uboAddr + 64L, advAccess.nvidium$getPlanes(), advAccess.nvidium$getPlaneCount());
            } else if (frustum instanceof BoxCullingFrustum boxFrustum) {
                mode = MODE_BOX_ONLY;
                BoxCuller box = ((BoxCullingFrustumAccessor) boxFrustum).nvidium$getBoxCuller();
                if (box != null) {
                    outerBoxMaxDist = (float) ((BoxCullerAccessor) box).nvidium$getMaxDistance();
                } else {
                    mode = MODE_ALL_SECTIONS;
                }
            }
        }

        // ivec4 shadowModeAndCounts (offset 16)
        MemoryUtil.memPutInt(uboAddr + 16L, mode);
        MemoryUtil.memPutInt(uboAddr + 20L, planeCount);
        MemoryUtil.memPutInt(uboAddr + 24L, visibleRegionCount);
        MemoryUtil.memPutInt(uboAddr + 28L, 0);

        // vec4 shadowCenterAndInnerBox (offset 32)
        MemoryUtil.memPutFloat(uboAddr + 32L, centerX);
        MemoryUtil.memPutFloat(uboAddr + 36L, centerY);
        MemoryUtil.memPutFloat(uboAddr + 40L, centerZ);
        MemoryUtil.memPutFloat(uboAddr + 44L, innerBoxMaxDist);

        // vec4 shadowOuterBoxAndMargin (offset 48)
        MemoryUtil.memPutFloat(uboAddr + 48L, outerBoxMaxDist);
        MemoryUtil.memPutFloat(uboAddr + 52L, SECTION_MARGIN);
        MemoryUtil.memPutFloat(uboAddr + 56L, 0.0f);
        MemoryUtil.memPutFloat(uboAddr + 60L, 0.0f);

        return mode;
    }

    private static int copyPlanes(long planesDst, float[][] planes, int count) {
        if (planes == null || count <= 0) {
            return 0;
        }
        int clamped = Math.min(count, Math.min(planes.length, MAX_PLANES));
        for (int i = 0; i < clamped; i++) {
            float[] p = planes[i];
            if (p != null && p.length >= 4) {
                long dst = planesDst + (long) i * 16L;
                MemoryUtil.memPutFloat(dst, p[0]);
                MemoryUtil.memPutFloat(dst + 4L, p[1]);
                MemoryUtil.memPutFloat(dst + 8L, p[2]);
                MemoryUtil.memPutFloat(dst + 12L, p[3]);
            }
        }
        return clamped;
    }
}
