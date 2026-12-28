package me.cortex.nvidium.mixin.sodium;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter;
import me.cortex.nvidium.sodiumCompat.IrisCheck;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.oit.OitStage;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class MixinSodiumWorldRenderer implements INvidiumWorldRendererGetter {
    @Shadow
    private RenderSectionManager renderSectionManager;
    @Shadow
    private FogParameters lastFogParameters;
    @Shadow
    private UniformBufferManager uniformBufferManager;

    @Shadow
    public abstract void reload();

    @Unique
    private Viewport viewport;
    @Unique
    private Viewport shadowViewport;

    @Override
    public NvidiumWorldRenderer getRenderer() {
        if (Nvidium.IS_ENABLED && renderSectionManager != null) {
            return ((INvidiumWorldRendererGetter) renderSectionManager).getRenderer();
        }
        return null;
    }

    @Inject(method = "setupTerrain", at = @At(value = "HEAD"))
    public void nvidium$trackViewport(Camera camera, Viewport viewport, FogParameters fogParameters, boolean spectator, boolean updateChunksImmediately, Matrix4f cullMatrix, CallbackInfo ci) {
        if (IrisCheck.isRenderingShadows()) {
            this.shadowViewport = viewport;
        } else {
            this.viewport = viewport;
        }
    }

    @Inject(method = "prepareChunkRendering", at = @At("HEAD"), cancellable = true)
    public void nvidium$prepareChunkRendering(ChunkRenderMatrices matrices, double x, double y, double z, CallbackInfo ci) {
        if (!Nvidium.IS_ENABLED) {
            return;
        }
        NvidiumWorldRenderer renderer = this.getRenderer();
        if (renderer == null) {
            return;
        }
        if (!renderer.matchesCurrentIrisState()) {
            if (!IrisCheck.isRenderingShadows()) {
                this.reload();
            }
            return;
        }

        ci.cancel();
        if (renderer.isIrisMode() && IrisCheck.isRenderingShadows()) {
            renderer.prepareIrisShadowFrame(this.shadowViewport, x, y, z);
        } else {
            renderer.prepareFrame(this.viewport, this.lastFogParameters, matrices, x, y, z);
        }
    }

    @Inject(method = "renderLayer", at = @At(value = "HEAD"), cancellable = true)
    public void nvidium$renderLayer(ChunkRenderMatrices matrices, TerrainRenderPass pass, double x, double y, double z, FogParameters fogParameters, GpuSampler terrainSampler, RenderPass renderPass, OitStage stage, CallbackInfo ci) {
        if (!Nvidium.IS_ENABLED) {
            return;
        }
        NvidiumWorldRenderer renderer = this.getRenderer();
        if (renderer == null || !renderer.matchesCurrentIrisState()) {
            return;
        }

        ci.cancel();

        if (renderer.isIrisMode()) {
            CameraTransform cameraTransform = new CameraTransform(x, y, z);
            if (this.uniformBufferManager != null) {
                this.uniformBufferManager.update(matrices, fogParameters, cameraTransform);
            }
            var chunkRenderer = this.renderSectionManager.getChunkRenderer();

            if (IrisCheck.isRenderingShadows()) {
                renderer.renderIrisShadowPass(pass, renderPass, chunkRenderer, this.uniformBufferManager, terrainSampler, cameraTransform, stage);
            } else if (pass == DefaultTerrainRenderPasses.SOLID) {
                renderer.renderIrisMainSolid(pass, (FrontendRenderPass) renderPass, chunkRenderer, this.uniformBufferManager, terrainSampler, cameraTransform, stage);
            } else if (pass == DefaultTerrainRenderPasses.CUTOUT || pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
                renderer.renderIrisMainPass(pass, (FrontendRenderPass) renderPass, chunkRenderer, this.uniformBufferManager, terrainSampler, cameraTransform, stage);
            }
            return;
        }

        // Non-Iris native Nvidium path (CUTOUT is merged with SOLID)
        if (pass == DefaultTerrainRenderPasses.SOLID) {
            renderer.renderFrame(pass, (FrontendRenderPass) renderPass, terrainSampler);
        } else if (pass == DefaultTerrainRenderPasses.TRANSLUCENT) {
            renderer.renderTranslucent(pass, (FrontendRenderPass) renderPass, terrainSampler, stage);
        }
    }

    @Inject(method = "endFrame", at = @At(value = "HEAD"))
    public void nvidium$endFrame(CallbackInfo ci) {
        if (Nvidium.IS_ENABLED && this.renderSectionManager != null) {
            NvidiumWorldRenderer renderer = this.getRenderer();
            if (renderer != null) {
                renderer.endFrame();
            }
        }
    }
}
