package me.cortex.nvidium.mixin.sodium;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = ShaderChunkRenderer.class, remap = false)
public interface ShaderChunkRendererAccessor {
    @Invoker("begin")
    void nvidium$begin(TerrainRenderPass pass, OitStage stage);

    @Invoker("end")
    void nvidium$end();

    @Accessor("activeProgram")
    RenderPipeline nvidium$getActiveProgram();
}
