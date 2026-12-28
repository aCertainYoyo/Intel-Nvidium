package me.cortex.nvidium.sodiumCompat;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.config.StatisticsLoggingLevel;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.util.GlslPreprocessor;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.function.Function;

public class ShaderLoader {
    public static String parse(Identifier path) {
        return parse(path, ShaderDefines.builder());
    }

    public static String parse(Identifier path, ShaderDefines.Builder builder) {
        boolean zZeroToOne = true;
        var dev = RenderSystem.tryGetDevice();
        if (dev != null) {
            zZeroToOne = dev.getDeviceInfo().isZZeroToOne();
        }
        return parse(path, builder, GlslPreprocessor::resolve, zZeroToOne);
    }

    public static String parse(
            Identifier path,
            ShaderDefines.Builder builder,
            Function<Identifier, List<String>> resolver,
            boolean zZeroToOne
    ) {
        builder.define("NVIDIUM_SUBGROUP_SIZE", Nvidium.SUBGROUP_SIZE);

        if (Nvidium.IS_DEBUG) {
            builder.define("DEBUG");
        }

        for (int i = 1; i <= Nvidium.config.statistics_level.ordinal(); i++) {
            builder.define("STATISTICS_" + StatisticsLoggingLevel.values()[i].name());
        }

        if (Nvidium.config.translucency_sorting_level.ordinal() >= TranslucencySortingLevel.SECTIONS.ordinal()) {
            builder.define("TRANSLUCENCY_SORTING_SECTIONS");
        }
        if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.QUADS) {
            builder.define("TRANSLUCENCY_SORTING_QUADS");
        }
        if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.SODIUM) {
            builder.define("TRANSLUCENCY_SORTING_SODIUM");
        }

        if (Nvidium.config.render_fog) {
            builder.define("RENDER_FOG");
        }

        if (Nvidium.config.use_sodium_vertex_format) {
            builder.define("USE_SODIUM_VERTEX_FORMAT");
        }
        if (Nvidium.config.cull_degenerate_triangles) {
            builder.define("CULL_DEGENERATE_TRIANGLES");
        }
        if (Nvidium.USE_MESH_SHADER_PIPELINE
                && Nvidium.SUPPORT_VK_KHR_fragment_shader_barycentric
                && Nvidium.config.use_nv_fragment_shader_barycentric) {
            builder.define("USE_NV_FRAGMENT_SHADER_BARYCENTRIC");
        }

        if (zZeroToOne) {
            builder.define("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE");
        }

        builder.define("TEXTURE_MAX_SCALE", String.valueOf(NvidiumCompactChunkVertex.TEXTURE_MAX_VALUE));

        GlslPreprocessor preprocessor = new GlslPreprocessor(builder.build(), resolver);
        return preprocessor.process(path);
    }
}
