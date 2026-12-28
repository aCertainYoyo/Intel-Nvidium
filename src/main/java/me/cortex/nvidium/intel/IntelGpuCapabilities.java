package me.cortex.nvidium.intel;

import me.cortex.nvidium.Nvidium;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.util.Set;

import static org.lwjgl.vulkan.EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
import static org.lwjgl.vulkan.EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;
import static org.lwjgl.vulkan.VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES;

public final class IntelGpuCapabilities {
    public static final int INTEL_VENDOR_ID = 0x8086;

    public final int vendorId;
    public final int deviceId;
    public final int deviceType;
    public final String deviceName;
    public final boolean isIntel;
    public final boolean isIntegrated;
    public final String architectureLabel;

    public final int defaultSubgroupSize;
    public final int minSubgroupSize;
    public final int maxSubgroupSize;
    public final int requiredSubgroupSizeStages;
    public final boolean supportsSubgroupSize32Lock;

    public final boolean supportsMeshShader;
    public final boolean supportsBufferDeviceAddress;
    public final boolean supportsSparseResidency;
    public final boolean supportsSparseGraphicsQueue;
    public final boolean supportsMemoryBudget;
    public final boolean supportsFragmentBarycentric;
    public final boolean supportsRepresentativeFragmentTest;

    public final long maxStorageBufferRange;
    public final long maxTexelBufferElements;
    public final long deviceLocalMemoryBytes;

    private IntelGpuCapabilities(
            int vendorId,
            int deviceId,
            int deviceType,
            String deviceName,
            int defaultSubgroupSize,
            int minSubgroupSize,
            int maxSubgroupSize,
            int requiredSubgroupSizeStages,
            boolean supportsSubgroupSizeControlExt,
            boolean supportsMeshShader,
            boolean supportsBufferDeviceAddress,
            boolean supportsSparseResidency,
            boolean supportsSparseGraphicsQueue,
            boolean supportsMemoryBudget,
            boolean supportsFragmentBarycentric,
            boolean supportsRepresentativeFragmentTest,
            long maxStorageBufferRange,
            long maxTexelBufferElements,
            long deviceLocalMemoryBytes
    ) {
        this.vendorId = vendorId;
        this.deviceId = deviceId;
        this.deviceType = deviceType;
        this.deviceName = deviceName;
        this.isIntel = vendorId == INTEL_VENDOR_ID;
        this.isIntegrated = deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
        this.architectureLabel = classifyArchitecture(vendorId, deviceType, deviceName, supportsMeshShader, supportsBufferDeviceAddress);

        this.defaultSubgroupSize = defaultSubgroupSize > 0 ? defaultSubgroupSize : 32;
        this.minSubgroupSize = minSubgroupSize > 0 ? minSubgroupSize : this.defaultSubgroupSize;
        this.maxSubgroupSize = maxSubgroupSize > 0 ? maxSubgroupSize : this.defaultSubgroupSize;
        this.requiredSubgroupSizeStages = requiredSubgroupSizeStages;

        int desiredStages = VK_SHADER_STAGE_COMPUTE_BIT | (supportsMeshShader ? (VK_SHADER_STAGE_MESH_BIT_EXT | VK_SHADER_STAGE_TASK_BIT_EXT) : 0);
        this.supportsSubgroupSize32Lock = supportsSubgroupSizeControlExt
                && this.minSubgroupSize <= 32
                && this.maxSubgroupSize >= 32
                && (this.requiredSubgroupSizeStages & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                && (!supportsMeshShader || (this.requiredSubgroupSizeStages & desiredStages) == desiredStages);

        this.supportsMeshShader = supportsMeshShader;
        this.supportsBufferDeviceAddress = supportsBufferDeviceAddress;
        this.supportsSparseResidency = supportsSparseResidency;
        this.supportsSparseGraphicsQueue = supportsSparseGraphicsQueue;
        this.supportsMemoryBudget = supportsMemoryBudget;
        this.supportsFragmentBarycentric = supportsFragmentBarycentric;
        this.supportsRepresentativeFragmentTest = supportsRepresentativeFragmentTest;
        this.maxStorageBufferRange = maxStorageBufferRange;
        this.maxTexelBufferElements = maxTexelBufferElements > 0 ? maxTexelBufferElements : 65_536L;
        this.deviceLocalMemoryBytes = deviceLocalMemoryBytes;
    }

    public static IntelGpuCapabilities query(
            VkPhysicalDevice physicalDevice,
            Set<String> supportedExtensions,
            boolean supportsMeshFeatures,
            boolean supportsBdaFeature,
            boolean supportsSparseFeatures,
            boolean supportsSubgroupControlFeatures,
            boolean supportsBarycentricFeature,
            boolean supportsRepresentativeFragFeature
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceSubgroupSizeControlProperties subgroupControlProps = VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES);

            VkPhysicalDeviceSubgroupProperties subgroupProps = VkPhysicalDeviceSubgroupProperties.calloc(stack)
                    .sType$Default()
                    .pNext(subgroupControlProps.address());

            VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
                    .sType$Default()
                    .pNext(subgroupProps.address());

            vkGetPhysicalDeviceProperties2(physicalDevice, props2);

            VkPhysicalDeviceProperties coreProps = props2.properties();
            int vendorId = coreProps.vendorID();
            int deviceId = coreProps.deviceID();
            int deviceType = coreProps.deviceType();
            String deviceName = coreProps.deviceNameString();
            long maxSsboRange = Integer.toUnsignedLong(coreProps.limits().maxStorageBufferRange());
            long maxTexelElements = Integer.toUnsignedLong(coreProps.limits().maxTexelBufferElements());

            boolean hasSparseGraphicsQueue = checkHasSparseGraphicsQueue(physicalDevice, stack);
            long deviceLocalBytes = IntelMemoryBudget.queryTotalDeviceLocalBytes(physicalDevice);

            boolean hasMemoryBudget = supportedExtensions.contains(EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME);

            return new IntelGpuCapabilities(
                    vendorId,
                    deviceId,
                    deviceType,
                    deviceName,
                    subgroupProps.subgroupSize(),
                    subgroupControlProps.minSubgroupSize(),
                    subgroupControlProps.maxSubgroupSize(),
                    subgroupControlProps.requiredSubgroupSizeStages(),
                    supportsSubgroupControlFeatures,
                    supportsMeshFeatures,
                    supportsBdaFeature,
                    supportsSparseFeatures,
                    hasSparseGraphicsQueue,
                    hasMemoryBudget,
                    supportsBarycentricFeature,
                    supportsRepresentativeFragFeature,
                    maxSsboRange,
                    maxTexelElements,
                    deviceLocalBytes
            );
        }
    }

    public static boolean checkHasSparseGraphicsQueue(VkPhysicalDevice physicalDevice, MemoryStack stack) {
        IntBuffer countBuf = stack.callocInt(1);
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, null);
        int count = countBuf.get(0);
        if (count <= 0) {
            return false;
        }
        VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(count, stack);
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, countBuf, families);
        int required = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_SPARSE_BINDING_BIT;
        for (int i = 0; i < count; i++) {
            if ((families.get(i).queueFlags() & required) == required && families.get(i).queueCount() > 0) {
                return true;
            }
        }
        return false;
    }

    public boolean shouldUseSparseBuffers() {
        if (Nvidium.config.disable_sparse_buffers) {
            return false;
        }
        if (!supportsSparseResidency || !supportsSparseGraphicsQueue || !Nvidium.USE_MESH_SHADER_PIPELINE) {
            return false;
        }
        // On integrated Intel GPUs sharing system memory, WDDM sparse page table remapping adds driver overhead;
        // default to contiguous VMA buffers unless explicitly forced via -Dintelnvidium.forceSparse=true
        if (isIntegrated && !Boolean.getBoolean("intelnvidium.forceSparse")) {
            return false;
        }
        return true;
    }

    private static String classifyArchitecture(int vendorId, int deviceType, String name, boolean meshShader, boolean bda) {
        String lower = name == null ? "" : name.toLowerCase();
        if (vendorId == INTEL_VENDOR_ID) {
            if (lower.contains("b580") || lower.contains("b570") || lower.contains("battlemage") || lower.contains("140v") || lower.contains("130v")) {
                return "Intel Xe2 (Battlemage / Lunar Lake)";
            }
            if (lower.contains("arc") || meshShader) {
                return deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU
                        ? "Intel Arc Discrete (Xe-HPG+)"
                        : "Intel Arc Integrated (Xe-LPG+)";
            }
            if (lower.contains("iris") || bda) {
                return "Intel Iris Xe / Gen12 (Xe-LP)";
            }
            return "Intel UHD / HD Graphics (Gen9-Gen11)";
        }
        return meshShader ? "Vulkan Mesh-Capable GPU" : "Vulkan Compute-MDI GPU";
    }
}
