package me.cortex.nvidium.mixin.minecraft;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.intel.IntelGpuCapabilities;
import me.cortex.nvidium.intel.IntelRenderMode;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Collection;
import java.util.Set;

import static org.lwjgl.util.vma.Vma.VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT;

@Mixin(value = VulkanBackend.class)
public class MixinVulkanBackend {
    @Unique
    private static final FeatureSet INTEL_MESH_REQUIRED = new FeatureSet(
            "Intel-Nvidium VK_EXT_mesh_shader pipeline",
            Set.of(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16"),
                    new VulkanFeature(VulkanFeatureSets.VK11_FEATURES_STRUCT, "storageBuffer16BitAccess"),
                    new VulkanFeature(VulkanFeatureSets.VK11_FEATURES_STRUCT, "uniformAndStorageBuffer16BitAccess"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderInt8"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "storageBuffer8BitAccess"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "uniformAndStorageBuffer8BitAccess"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
                    new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class), "meshShader"),
                    new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class), "taskShader")
            )
    );

    @Unique
    private static final FeatureSet INTEL_COMPUTE_MDI_REQUIRED = new FeatureSet(
            "Intel-Nvidium Vulkan Compute-MDI pipeline",
            Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "fragmentStoresAndAtomics"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "vertexPipelineStoresAndAtomics"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "multiDrawIndirect")
            )
    );

    @Unique
    private static final FeatureSet INTEL_BDA_FEATURE = new FeatureSet(
            "Intel-Nvidium bufferDeviceAddress",
            Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")
            )
    );

    @Unique
    private static final FeatureSet INTEL_SPARSE_BUFFER_FEATURES = new FeatureSet(
            "Intel-Nvidium sparse buffer residency",
            Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "sparseBinding"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "sparseResidencyBuffer")
            )
    );

    @Unique
    private static final FeatureSet INTEL_SUBGROUP_CONTROL_FEATURES = new FeatureSet(
            "Intel-Nvidium VK_EXT_subgroup_size_control",
            Set.of(EXTSubgroupSizeControl.VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME),
            Set.of(
                    new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeaturesEXT.class), "subgroupSizeControl"),
                    new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeaturesEXT.class), "computeFullSubgroups")
            )
    );

    @Unique
    private static final FeatureSet INTEL_MEMORY_BUDGET_FEATURE = new FeatureSet(
            "Intel-Nvidium VK_EXT_memory_budget",
            Set.of(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME),
            Set.of()
    );

    @Unique
    private static final FeatureSet INTEL_REPRESENTATIVE_FRAGMENT_FEATURE = new FeatureSet(
            "Intel-Nvidium VK_NV_representative_fragment_test",
            Set.of(NVRepresentativeFragmentTest.VK_NV_REPRESENTATIVE_FRAGMENT_TEST_EXTENSION_NAME),
            Set.of(new VulkanFeature(
                    new VulkanPNextStruct(VkPhysicalDeviceRepresentativeFragmentTestFeaturesNV.class),
                    "representativeFragmentTest"
            ))
    );

    @Unique
    private static final FeatureSet INTEL_FRAGMENT_SHADER_BARYCENTRIC_FEATURE = new FeatureSet(
            "Intel-Nvidium VK_KHR_fragment_shader_barycentric",
            Set.of(KHRFragmentShaderBarycentric.VK_KHR_FRAGMENT_SHADER_BARYCENTRIC_EXTENSION_NAME),
            Set.of(new VulkanFeature(
                    new VulkanPNextStruct(VkPhysicalDeviceFragmentShaderBarycentricFeaturesKHR.class),
                    "fragmentShaderBarycentric"
            ))
    );

    @Unique
    private static final FeatureSet INTEL_DRAW_INDIRECT_COUNT_FEATURE = new FeatureSet(
            "Intel-Nvidium Vulkan 1.2 drawIndirectCount",
            Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount"))
    );

    @ModifyArg(
            method = "createDevice(Lcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
            at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;<init>(Ljava/lang/String;Ljava/util/Collection;)V"),
            index = 1
    )
    private Collection<FeatureSet> intelNvidium$injectVulkanFeatures(Collection<FeatureSet> enabledFeatureSets, @Local VulkanPhysicalDevice physicalDevice) {
        VkPhysicalDevice vkPhys = physicalDevice.vkPhysicalDevice();
        Set<String> supportedExtensions;
        try {
            supportedExtensions = VulkanUtils.enumerateExtensions(vkPhys);
        } catch (BackendCreationException e) {
            Nvidium.LOGGER.error("Failed to enumerate Vulkan device extensions", e);
            Nvidium.DISABLE_REASON = "Failed to enumerate Vulkan device extensions: " + e.getMessage();
            return enabledFeatureSets;
        }

        try {
            boolean meshSupported = INTEL_MESH_REQUIRED.isSupported(vkPhys, supportedExtensions);
            boolean computeMdiSupported = INTEL_COMPUTE_MDI_REQUIRED.isSupported(vkPhys, supportedExtensions);
            boolean bdaSupported = INTEL_BDA_FEATURE.isSupported(vkPhys, supportedExtensions);
            boolean sparseSupported = INTEL_SPARSE_BUFFER_FEATURES.isSupported(vkPhys, supportedExtensions);
            boolean subgroupControlSupported = INTEL_SUBGROUP_CONTROL_FEATURES.isSupported(vkPhys, supportedExtensions);
            boolean barycentricSupported = INTEL_FRAGMENT_SHADER_BARYCENTRIC_FEATURE.isSupported(vkPhys, supportedExtensions);
            boolean repFragSupported = INTEL_REPRESENTATIVE_FRAGMENT_FEATURE.isSupported(vkPhys, supportedExtensions);

            IntelGpuCapabilities caps = IntelGpuCapabilities.query(
                    vkPhys,
                    supportedExtensions,
                    meshSupported,
                    bdaSupported,
                    sparseSupported,
                    subgroupControlSupported,
                    barycentricSupported,
                    repFragSupported
            );
            Nvidium.GPU_CAPS = caps;

            Nvidium.LOGGER.info("Detected GPU: {} [vendor=0x{}, arch={}, integrated={}, subgroup={} ({}..{})]",
                    caps.deviceName,
                    Integer.toHexString(caps.vendorId),
                    caps.architectureLabel,
                    caps.isIntegrated,
                    caps.defaultSubgroupSize,
                    caps.minSubgroupSize,
                    caps.maxSubgroupSize
            );

            IntelRenderMode requested = Nvidium.config.render_mode;
            boolean useMesh;
            if (requested == IntelRenderMode.COMPUTE_MDI) {
                useMesh = false;
            } else if (requested == IntelRenderMode.MESH_SHADER) {
                if (meshSupported) {
                    useMesh = true;
                } else {
                    Nvidium.LOGGER.warn("Mesh shader mode requested, but GPU lacks VK_EXT_mesh_shader; falling back to Vulkan Compute-MDI pipeline");
                    useMesh = false;
                }
            } else {
                useMesh = meshSupported;
            }

            if (useMesh) {
                enabledFeatureSets.add(INTEL_MESH_REQUIRED);
                Nvidium.USE_MESH_SHADER_PIPELINE = true;
                Nvidium.SUPPORTS_BUFFER_DEVICE_ADDRESS = true;
                Nvidium.LOGGER.info("Activating Intel-Nvidium hardware VK_EXT_mesh_shader pipeline");
            } else if (computeMdiSupported) {
                enabledFeatureSets.add(INTEL_COMPUTE_MDI_REQUIRED);
                Nvidium.USE_MESH_SHADER_PIPELINE = false;
                if (bdaSupported) {
                    enabledFeatureSets.add(INTEL_BDA_FEATURE);
                    Nvidium.SUPPORTS_BUFFER_DEVICE_ADDRESS = true;
                } else {
                    Nvidium.SUPPORTS_BUFFER_DEVICE_ADDRESS = false;
                }
                Nvidium.LOGGER.info("Activating Intel-Nvidium Vulkan Compute-MDI vertex-pulling pipeline (BDA={})", Nvidium.SUPPORTS_BUFFER_DEVICE_ADDRESS);
            } else {
                Nvidium.IS_COMPATIBLE = false;
                Nvidium.IS_ENABLED = false;
                Nvidium.DISABLE_REASON = "Vulkan GPU lacks required fragmentStoresAndAtomics / multiDrawIndirect features.";
                Nvidium.LOGGER.warn("GPU does not meet minimum Vulkan Compute-MDI requirements; disabling Intel-Nvidium");
                return enabledFeatureSets;
            }

            // Optional extensions/features
            if (caps.shouldUseSparseBuffers()) {
                enabledFeatureSets.add(INTEL_SPARSE_BUFFER_FEATURES);
                Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER = true;
                Nvidium.LOGGER.info("Enabling Vulkan sparse terrain buffer residency");
            } else {
                Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER = false;
                Nvidium.LOGGER.info("Using contiguous VMA device terrain buffer arena (integrated={} / sparseSupported={})",
                        caps.isIntegrated, caps.supportsSparseResidency && caps.supportsSparseGraphicsQueue);
            }

            if (subgroupControlSupported && caps.supportsSubgroupSize32Lock) {
                enabledFeatureSets.add(INTEL_SUBGROUP_CONTROL_FEATURES);
                Nvidium.SUPPORT_SUBGROUP_SIZE_32_LOCK = true;
                Nvidium.LOGGER.info("Enabling VK_EXT_subgroup_size_control (SIMD32 lock on 32-wide stages)");
            } else {
                Nvidium.SUPPORT_SUBGROUP_SIZE_32_LOCK = false;
            }

            if (INTEL_MEMORY_BUDGET_FEATURE.isSupported(vkPhys, supportedExtensions)) {
                enabledFeatureSets.add(INTEL_MEMORY_BUDGET_FEATURE);
                Nvidium.LOGGER.info("Enabling VK_EXT_memory_budget for live Intel VRAM / shared-RAM budgeting");
            }

            if (useMesh && barycentricSupported) {
                enabledFeatureSets.add(INTEL_FRAGMENT_SHADER_BARYCENTRIC_FEATURE);
                Nvidium.SUPPORT_VK_KHR_fragment_shader_barycentric = true;
            } else {
                Nvidium.SUPPORT_VK_KHR_fragment_shader_barycentric = false;
            }

            if (repFragSupported) {
                enabledFeatureSets.add(INTEL_REPRESENTATIVE_FRAGMENT_FEATURE);
                Nvidium.SUPPORT_NV_representative_fragment_test = true;
            } else {
                Nvidium.SUPPORT_NV_representative_fragment_test = false;
            }

            if (INTEL_DRAW_INDIRECT_COUNT_FEATURE.isSupported(vkPhys, supportedExtensions)) {
                enabledFeatureSets.add(INTEL_DRAW_INDIRECT_COUNT_FEATURE);
                Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT = true;
                Nvidium.LOGGER.info("Enabling Vulkan 1.2 drawIndirectCount for GPU-driven Iris indirect draws");
            } else {
                Nvidium.SUPPORTS_DRAW_INDIRECT_COUNT = false;
            }

            // Workgroup width for terrain mesh & command builder shaders is always 32 (cross-subgroup safe across SIMD8/16/32)
            Nvidium.SUBGROUP_SIZE = 32;
            Nvidium.IS_OPENGL = false;
            Nvidium.IS_COMPATIBLE = true;
            Nvidium.IS_ENABLED = !Nvidium.FORCE_DISABLE;
            Nvidium.DISABLE_REASON = "";
        } catch (BackendCreationException e) {
            Nvidium.LOGGER.error("Error while configuring Intel-Nvidium Vulkan features", e);
            Nvidium.IS_COMPATIBLE = false;
            Nvidium.IS_ENABLED = false;
            Nvidium.DISABLE_REASON = "Vulkan feature query failed: " + e.getMessage();
        }

        return enabledFeatureSets;
    }

    @ModifyArg(
            method = "createVma(Lorg/lwjgl/vulkan/VkDevice;)J",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaCreateAllocator(Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;Lorg/lwjgl/PointerBuffer;)I"),
            index = 0
    )
    private static VmaAllocatorCreateInfo intelNvidium$configureVmaFlags(VmaAllocatorCreateInfo createInfo) {
        if (Nvidium.SUPPORTS_BUFFER_DEVICE_ADDRESS) {
            Nvidium.LOGGER.info("Enabling VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT");
            createInfo.flags(createInfo.flags() | VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT);
        }
        return createInfo;
    }
}
