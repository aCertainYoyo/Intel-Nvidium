package me.cortex.nvidium.sodiumCompat;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.iris.IrisBridgeHooks;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.fabricmc.loader.api.FabricLoader;

public class IrisCheck {
    public static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");

    public static boolean isIrisShaderPackActive() {
        return IRIS_LOADED && IrisBridgeHooks.isShaderPackInUse();
    }

    public static boolean isRenderingShadows() {
        return IRIS_LOADED && IrisBridgeHooks.isRenderingShadows();
    }

    public static boolean shouldUseIrisTerrainPath() {
        return Nvidium.config.enable_iris_support && isIrisShaderPackActive();
    }

    public static boolean shouldDisableFrustumCulling() {
        return IRIS_LOADED && shouldUseIrisTerrainPath() && IrisBridgeHooks.shouldDisableFrustumCulling();
    }

    public static boolean shouldDisableOcclusionCulling() {
        return IRIS_LOADED && shouldUseIrisTerrainPath() && IrisBridgeHooks.shouldDisableOcclusionCulling();
    }

    /**
     * Returns true when Intel-Nvidium should remain enabled (either no Iris shaderpack is active,
     * or Iris Vulkan support is enabled in Intel-Nvidium's configuration).
     */
    public static boolean checkIrisShouldDisable() {
        if (!IRIS_LOADED || !IrisBridgeHooks.isShaderPackInUse()) {
            return true;
        }
        return Nvidium.config.enable_iris_support;
    }

    public static ChunkVertexType resolveChunkVertexType(ChunkVertexType incomingVertexType) {
        if (shouldUseIrisTerrainPath()) {
            return IrisBridgeHooks.resolveChunkVertexType(incomingVertexType);
        }
        return Nvidium.config.use_sodium_vertex_format
                ? ChunkMeshFormats.COMPACT
                : NvidiumCompactChunkVertex.INSTANCE;
    }
}
