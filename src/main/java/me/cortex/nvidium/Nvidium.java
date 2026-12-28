package me.cortex.nvidium;

import me.cortex.nvidium.config.NvidiumConfig;
import me.cortex.nvidium.intel.IntelGpuCapabilities;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.lwjgl.vulkan.EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
import static org.lwjgl.vulkan.EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_FRAGMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT;
import static org.lwjgl.vulkan.VK13.*;

public class Nvidium {
    public static final String MOD_ID = "intel-nvidium";
    public static final String MOD_VERSION;
    public static final Logger LOGGER = LoggerFactory.getLogger("Intel-Nvidium");

    public static boolean IS_COMPATIBLE = false;
    public static boolean IS_ENABLED = false;
    public static boolean IS_OPENGL = false;
    public static boolean IS_DEBUG = Boolean.getBoolean("nvidium.isDebug") || Boolean.getBoolean("intelnvidium.debug");
    public static boolean FORCE_DISABLE = Boolean.getBoolean("intelnvidium.disable");

    public static boolean USE_MESH_SHADER_PIPELINE = false;
    public static boolean SUPPORTS_BUFFER_DEVICE_ADDRESS = false;
    public static boolean SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER = false;
    public static boolean SUPPORT_SUBGROUP_SIZE_32_LOCK = false;
    public static boolean SUPPORT_NV_representative_fragment_test = false;
    public static boolean SUPPORT_VK_KHR_fragment_shader_barycentric = false;
    public static boolean SUPPORTS_DRAW_INDIRECT_COUNT = false;
    public static int SUBGROUP_SIZE = 32;

    public static IntelGpuCapabilities GPU_CAPS = null;
    public static String DISABLE_REASON = "";

    public static NvidiumConfig config = NvidiumConfig.loadOrCreate();

    static {
        String resolvedVersion = "dev";
        try {
            ModContainer mod = FabricLoader.getInstance().getModContainer(MOD_ID)
                    .or(() -> FabricLoader.getInstance().getModContainer("nvidium"))
                    .orElse(null);
            if (mod != null) {
                var version = mod.getMetadata().getVersion().getFriendlyString();
                var commitVal = mod.getMetadata().getCustomValue("commit");
                var commit = commitVal != null ? commitVal.getAsString() : "dev";
                resolvedVersion = version + "-" + commit;
            }
        } catch (Throwable ignored) {
        }
        MOD_VERSION = resolvedVersion;
    }

    public static void checkSystemIsCapable() {
        LOGGER.warn("Minecraft started in OpenGL mode; Intel-Nvidium requires the Vulkan backend (Options -> Video Settings -> Graphics API -> Vulkan).");
        IS_COMPATIBLE = false;
        IS_ENABLED = false;
        IS_OPENGL = true;
        DISABLE_REASON = "Minecraft started in OpenGL mode. Switch Graphics API to Vulkan in Video Settings and restart.";
    }

    public static long geometryStageMask2() {
        return USE_MESH_SHADER_PIPELINE
                ? (VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT | VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT)
                : VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT;
    }

    public static long rasterWriteStageMask2() {
        return USE_MESH_SHADER_PIPELINE
                ? (VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT)
                : (VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT);
    }

    public static long uploadConsumerStageMask2() {
        return geometryStageMask2() | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT;
    }

    public static int sceneUboShaderStages() {
        return USE_MESH_SHADER_PIPELINE
                ? (VK_SHADER_STAGE_TASK_BIT_EXT | VK_SHADER_STAGE_MESH_BIT_EXT | VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_COMPUTE_BIT)
                : (VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_COMPUTE_BIT);
    }

    public static int lightSamplerShaderStages() {
        return USE_MESH_SHADER_PIPELINE
                ? (VK_SHADER_STAGE_MESH_BIT_EXT | VK_SHADER_STAGE_FRAGMENT_BIT)
                : (VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
    }

    public static String activeBackendSummary() {
        String mode = USE_MESH_SHADER_PIPELINE ? "VK_EXT_mesh_shader" : "VK_COMPUTE_MDI";
        if (GPU_CAPS == null) {
            return mode;
        }
        return mode + " (" + GPU_CAPS.deviceName + ")";
    }
}
