package me.cortex.nvidium.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.intel.IntelRenderMode;
import net.fabricmc.loader.api.FabricLoader;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class NvidiumConfig {
    public IntelRenderMode render_mode = IntelRenderMode.AUTO;
    public boolean auto_prefer_vulkan = true;
    public boolean enable_iris_support = true;
    public boolean disable_sparse_buffers = false;

    public boolean enable_temporal_coherence = true;
    public int max_geometry_memory = 2048;
    public boolean automatic_memory = true;

    public int region_keep_distance = 32;

    public boolean render_fog = true;
    public boolean use_sodium_vertex_format = false;
    public boolean cull_degenerate_triangles = true;
    public boolean use_nv_fragment_shader_barycentric = false;

    public TranslucencySortingLevel translucency_sorting_level = TranslucencySortingLevel.SODIUM;
    public StatisticsLoggingLevel statistics_level = StatisticsLoggingLevel.NONE;

    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
            .create();

    private NvidiumConfig() {
    }

    public static NvidiumConfig loadOrCreate() {
        var path = getConfigPath();
        if (Files.exists(path)) {
            try (FileReader reader = new FileReader(path.toFile())) {
                NvidiumConfig loaded = GSON.fromJson(reader, NvidiumConfig.class);
                if (loaded != null) {
                    if (loaded.render_mode == null) {
                        loaded.render_mode = IntelRenderMode.AUTO;
                    }
                    if (loaded.translucency_sorting_level == null) {
                        loaded.translucency_sorting_level = TranslucencySortingLevel.SODIUM;
                    }
                    if (loaded.statistics_level == null) {
                        loaded.statistics_level = StatisticsLoggingLevel.NONE;
                    }
                    return loaded;
                }
            } catch (Exception e) {
                Nvidium.LOGGER.error("Could not parse Intel-Nvidium config, using defaults", e);
            }
        }
        return new NvidiumConfig();
    }

    public void save() {
        try {
            Path target = getConfigPath();
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(this));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.writeString(getConfigPath(), GSON.toJson(this));
            } catch (IOException ex) {
                Nvidium.LOGGER.error("Failed to write Intel-Nvidium config file", ex);
            }
        }
    }

    private static Path getConfigPath() {
        try {
            return FabricLoader.getInstance()
                    .getConfigDir()
                    .resolve("intel-nvidium-config.json");
        } catch (Throwable ignored) {
            return Path.of("build", "intel-nvidium-config.json");
        }
    }
}
