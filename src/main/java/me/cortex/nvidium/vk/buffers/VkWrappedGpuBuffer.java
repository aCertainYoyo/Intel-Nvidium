package me.cortex.nvidium.vk.buffers;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;

/**
 * Lightweight non-owning RenderPearl {@link VulkanGpuBuffer} view over an Intel-Nvidium {@link VkBuffer}.
 * Allows binding Intel-Nvidium device buffers directly into RenderPearl and Iris Vulkan render passes.
 */
public final class VkWrappedGpuBuffer extends VulkanGpuBuffer {
    private boolean closed;

    public VkWrappedGpuBuffer(VkBuffer buffer, int renderPearlUsage) {
        super(buffer.getHandle(), renderPearlUsage, buffer.getSize());
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        throw new UnsupportedOperationException("VkWrappedGpuBuffer is device-local");
    }

    @Override
    public void destroy() {
        this.closed = true;
    }

    @Override
    public void close() {
        this.closed = true;
    }
}
