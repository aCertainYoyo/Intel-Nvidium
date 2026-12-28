package me.cortex.nvidium.iris;

import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.shadows.ShadowRenderingState;

/**
 * Isolated Iris API entrypoints. Only loaded when {@code FabricLoader.getInstance().isModLoaded("iris")} is true.
 */
public final class IrisBridgeHooks {
    private IrisBridgeHooks() {
    }

    public static boolean isShaderPackInUse() {
        return IrisApi.getInstance().isShaderPackInUse();
    }

    public static boolean isRenderingShadows() {
        return ShadowRenderingState.areShadowsCurrentlyBeingRendered();
    }

    public static boolean shouldDisableFrustumCulling() {
        WorldRenderingPipeline pipeline = Iris.getPipelineManager().getPipelineNullable();
        return pipeline != null && pipeline.shouldDisableFrustumCulling();
    }

    public static boolean shouldDisableOcclusionCulling() {
        WorldRenderingPipeline pipeline = Iris.getPipelineManager().getPipelineNullable();
        return pipeline != null && pipeline.shouldDisableOcclusionCulling();
    }

    public static ChunkVertexType resolveChunkVertexType(ChunkVertexType fallback) {
        ChunkVertexType irisType = WorldRenderingSettings.INSTANCE.getVertexFormat();
        return irisType != null ? irisType : fallback;
    }
}
