package me.cortex.nvidium.iris;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkDeviceOnlyMappedBuffer;
import me.cortex.nvidium.vk.buffers.VkWrappedGpuBuffer;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

/**
 * Dynamically grown UINT32 shared quad index buffer (0, 1, 2, 2, 3, 0, ...) for Iris indexed indirect terrain draws.
 */
public final class IrisQuadIndexBuffer {
    private static final int MIN_QUAD_CAPACITY = 16_384;

    private final VkRenderDevice device;
    private VkDeviceOnlyMappedBuffer indexBuffer;
    private VkWrappedGpuBuffer wrappedGpuBuffer;
    private int quadCapacity;

    public IrisQuadIndexBuffer(VkRenderDevice device, UploadingBufferStream uploadStream) {
        this.device = device;
        ensureCapacity(uploadStream, MIN_QUAD_CAPACITY);
    }

    public void ensureCapacity(UploadingBufferStream uploadStream, int requiredQuads) {
        if (requiredQuads <= this.quadCapacity && this.indexBuffer != null) {
            return;
        }
        int newCapacity = Math.max(MIN_QUAD_CAPACITY, Integer.highestOneBit(Math.max(1, requiredQuads - 1)) << 1);
        if (newCapacity < requiredQuads) {
            newCapacity = requiredQuads;
        }

        if (this.wrappedGpuBuffer != null) {
            this.wrappedGpuBuffer.close();
        }
        if (this.indexBuffer != null) {
            this.indexBuffer.delete();
        }

        long byteSize = (long) newCapacity * 6L * 4L;
        this.indexBuffer = this.device.createDeviceOnlyMappedBuffer(
                byteSize,
                VK_BUFFER_USAGE_INDEX_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                0,
                () -> "IrisSharedQuadIndexBuffer"
        );
        this.wrappedGpuBuffer = new VkWrappedGpuBuffer(this.indexBuffer, GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST);
        this.quadCapacity = newCapacity;

        long ptr = uploadStream.upload(this.indexBuffer, 0, byteSize);
        for (int q = 0; q < newCapacity; q++) {
            int baseVertex = q << 2;
            long dst = ptr + (long) q * 24L;
            MemoryUtil.memPutInt(dst, baseVertex);
            MemoryUtil.memPutInt(dst + 4L, baseVertex + 1);
            MemoryUtil.memPutInt(dst + 8L, baseVertex + 2);
            MemoryUtil.memPutInt(dst + 12L, baseVertex + 2);
            MemoryUtil.memPutInt(dst + 16L, baseVertex + 3);
            MemoryUtil.memPutInt(dst + 20L, baseVertex);
        }
    }

    public GpuBuffer getGpuBuffer() {
        return this.wrappedGpuBuffer;
    }

    public void delete() {
        if (this.wrappedGpuBuffer != null) {
            this.wrappedGpuBuffer.close();
            this.wrappedGpuBuffer = null;
        }
        if (this.indexBuffer != null) {
            this.indexBuffer.delete();
            this.indexBuffer = null;
        }
        this.quadCapacity = 0;
    }
}
