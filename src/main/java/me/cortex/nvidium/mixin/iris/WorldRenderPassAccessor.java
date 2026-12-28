package me.cortex.nvidium.mixin.iris;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.irisshaders.iris.backend.WorldPassCommands;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = WorldRenderPass.class, remap = false)
public interface WorldRenderPassAccessor {
    @Accessor("iris")
    IrisRenderingPipeline nvidium$getIris();

    @Accessor("commands")
    WorldPassCommands nvidium$getCommands();

    @Accessor("depth")
    GpuTextureView nvidium$getDepth();

    @Accessor("area")
    RenderPass.RenderArea nvidium$getArea();
}
