package me.cortex.nvidium.util;

import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.VkFencePool;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import me.cortex.nvidium.vk.buffers.VkSparseAddressableBuffer;

import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;

public class BufferArena {
    private final SegmentedManager segments = new SegmentedManager();
    public final VkBuffer buffer;
    private long totalQuads;
    private final int vertexFormatSize;
    private final long memorySize;

    public BufferArena(VkRenderDevice device, VkFencePool fencePool, long requestedMemoryBytes, int vertexFormatSize) {
        this.vertexFormatSize = vertexFormatSize;

        long effectiveMemory = Math.max(256L * 1024L * 1024L, requestedMemoryBytes);
        if (!Nvidium.USE_MESH_SHADER_PIPELINE && Nvidium.GPU_CAPS != null && Nvidium.GPU_CAPS.maxStorageBufferRange > 0) {
            // In descriptor-bound Compute-MDI mode, clamp arena size to physical device maxStorageBufferRange
            long maxDescriptorRange = Nvidium.GPU_CAPS.maxStorageBufferRange & ~63L;
            if (maxDescriptorRange >= 128L * 1024L * 1024L && effectiveMemory > maxDescriptorRange) {
                Nvidium.LOGGER.info("Clamping Compute-MDI terrain buffer arena from {} MiB to device maxStorageBufferRange {} MiB",
                        effectiveMemory / (1024L * 1024L), maxDescriptorRange / (1024L * 1024L));
                effectiveMemory = maxDescriptorRange;
            }
        }
        this.memorySize = effectiveMemory;

        int arenaUsage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        if (Nvidium.SUPPORTS_PERSISTENT_SPARSE_ADDRESSABLE_BUFFER && Nvidium.USE_MESH_SHADER_PIPELINE) {
            buffer = device.createSparseBuffer(fencePool, 80_000_000_000L, arenaUsage, 0,
                    () -> "TerrainArenaSparse");
        } else {
            buffer = device.createDeviceOnlyMappedBuffer(this.memorySize, arenaUsage, 0,
                    () -> "TerrainArenaVMA");
            this.segments.setLimit(this.memorySize / (4L * this.vertexFormatSize));
        }
        // Reserve quad 0 as empty sentinel
        this.allocQuads(1);
    }

    public int allocQuads(int quadCount) {
        int addr = (int) segments.alloc(quadCount);
        if (addr == SegmentedManager.SIZE_LIMIT) {
            return addr;
        }
        totalQuads += quadCount;

        if (buffer instanceof VkSparseAddressableBuffer psab) {
            psab.ensureAllocated(Integer.toUnsignedLong(addr) * 4L * vertexFormatSize, (long) quadCount * 4L * vertexFormatSize);
        }
        return addr;
    }

    public void free(int addr) {
        int count = segments.free(addr);
        totalQuads -= count;
        if (buffer instanceof VkSparseAddressableBuffer psab) {
            psab.deallocate(Integer.toUnsignedLong(addr) * 4L * vertexFormatSize, (long) count * 4L * vertexFormatSize);
        }
    }

    public long upload(UploadingBufferStream stream, int addr) {
        return stream.upload(buffer, Integer.toUnsignedLong(addr) * 4L * vertexFormatSize, (int) segments.getSize(addr) * 4 * vertexFormatSize);
    }

    public void delete() {
        buffer.delete();
    }

    public int getAllocatedMB() {
        if (buffer instanceof VkSparseAddressableBuffer psab) {
            return (int) ((psab.getPagesCommitted() * VkSparseAddressableBuffer.PAGE_SIZE) / (1024 * 1024));
        } else {
            return (int) (memorySize / (1024 * 1024));
        }
    }

    public int getUsedMB() {
        return (int) ((totalQuads * vertexFormatSize * 4) / (1024 * 1024));
    }

    public long getMemoryUsed() {
        if (buffer instanceof VkSparseAddressableBuffer psab) {
            return psab.getPagesCommitted() * VkSparseAddressableBuffer.PAGE_SIZE;
        } else {
            return memorySize;
        }
    }

    public float getFragmentation() {
        long used = getMemoryUsed();
        if (used <= 0L) {
            return 0.0f;
        }
        long expected = totalQuads * vertexFormatSize * 4;
        return (float) ((double) expected / used);
    }

    public boolean canReuse(int addr, int quads) {
        return this.segments.getSize(addr) == quads;
    }
}
