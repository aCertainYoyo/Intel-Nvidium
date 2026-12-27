package me.cortex.nvidium.intel;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.EXTMemoryBudget.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceMemoryProperties2;

public final class IntelMemoryBudget {
    private IntelMemoryBudget() {
    }

    public static long queryTotalDeviceLocalBytes(VkPhysicalDevice physicalDevice) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
            long total = 0L;
            int heapCount = memProps.memoryHeapCount();
            for (int i = 0; i < heapCount; i++) {
                VkMemoryHeap heap = memProps.memoryHeaps(i);
                if ((heap.flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    total = Math.max(total, heap.size());
                }
            }
            return total;
        }
    }

    /**
     * Computes a safe geometry cache budget in MiB for Intel discrete Arc VRAM and integrated shared-RAM GPUs.
     */
    public static long computeAutomaticBudgetMB(VkPhysicalDevice physicalDevice, IntelGpuCapabilities caps, long currentAllocatedTerrainBytes) {
        long minBudgetMB = caps != null && caps.isIntegrated ? 512L : 1024L;
        long maxIntegratedCapMB = 4096L;

        if (caps != null && caps.supportsMemoryBudget) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPhysicalDeviceMemoryBudgetPropertiesEXT budgetProps = VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT);
                VkPhysicalDeviceMemoryProperties2 memProps2 = VkPhysicalDeviceMemoryProperties2.calloc(stack)
                        .sType$Default()
                        .pNext(budgetProps.address());

                vkGetPhysicalDeviceMemoryProperties2(physicalDevice, memProps2);
                VkPhysicalDeviceMemoryProperties baseProps = memProps2.memoryProperties();

                long bestAvailableBytes = 0L;
                int heapCount = baseProps.memoryHeapCount();
                for (int i = 0; i < heapCount; i++) {
                    if ((baseProps.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                        long budget = budgetProps.heapBudget(i);
                        long usage = budgetProps.heapUsage(i);
                        // Re-add our own already-committed terrain arena bytes so budget does not shrink against itself
                        long freeForTerrain = Math.max(0L, budget - Math.max(0L, usage - currentAllocatedTerrainBytes));
                        bestAvailableBytes = Math.max(bestAvailableBytes, freeForTerrain);
                    }
                }

                if (bestAvailableBytes > 0L) {
                    long availableMB = bestAvailableBytes / (1024L * 1024L);
                    if (caps.isIntegrated) {
                        // Leave ample shared system memory for JVM + OS on integrated Intel GPUs
                        long target = (availableMB * 45L) / 100L;
                        return Math.clamp(target, minBudgetMB, maxIntegratedCapMB);
                    } else {
                        // Discrete Intel Arc GPU: leave 1024 MiB headroom for framebuffers, OIT targets, and textures
                        long target = Math.max(minBudgetMB, availableMB - 1024L);
                        return Math.clamp(target, minBudgetMB, 16384L);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        long totalBytes = caps != null ? caps.deviceLocalMemoryBytes : queryTotalDeviceLocalBytes(physicalDevice);
        long totalMB = totalBytes / (1024L * 1024L);
        if (totalMB <= 0L) {
            return 2048L;
        }
        if (caps != null && caps.isIntegrated) {
            return Math.clamp(totalMB / 3L, minBudgetMB, maxIntegratedCapMB);
        }
        return Math.clamp(Math.max(minBudgetMB, (totalMB * 60L) / 100L), minBudgetMB, 16384L);
    }
}
