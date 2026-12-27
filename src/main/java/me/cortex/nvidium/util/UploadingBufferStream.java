package me.cortex.nvidium.util;

import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import me.cortex.nvidium.vk.buffers.VkPersistentClientMappedBuffer;

import java.util.ArrayDeque;
import java.util.Deque;

import static me.cortex.nvidium.util.SegmentedManager.SIZE_LIMIT;
import static org.lwjgl.util.vma.Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
import static org.lwjgl.vulkan.VK13.*;

public class UploadingBufferStream implements ITickable {
    private final VkRenderDevice device;
    private final SegmentedManager allocationArena = new SegmentedManager();
    private final VkPersistentClientMappedBuffer uploadBuffer;

    private final Deque<UploadFrame> frames = new ArrayDeque<>();
    private final LongArrayList thisFrameAllocations = new LongArrayList();
    private final Deque<UploadData> uploadList = new ArrayDeque<>();
    private final LongArrayList flushList = new LongArrayList();

    public UploadingBufferStream(VkRenderDevice device, long size) {
        this.device = device;
        this.allocationArena.setLimit(size);
        this.uploadBuffer = device.createClientMappedBuffer(size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT, () -> "UploadStagingBuffer");
        TickableManager.register(this);
    }

    private long caddr = -1;
    private long offset = 0;

    public long upload(VkBuffer buffer, long destOffset, long size) {
        if (size > Integer.MAX_VALUE || size <= 0) {
            throw new IllegalArgumentException("Invalid upload size: " + size);
        }
        if (destOffset < 0 || destOffset + size > buffer.getSize()) {
            throw new IllegalStateException("Upload out of bounds: offset=" + destOffset + " size=" + size + " bufferSize=" + buffer.getSize());
        }

        long addr;
        if (this.caddr == -1 || !this.allocationArena.expand(this.caddr, (int) size)) {
            this.caddr = this.allocationArena.alloc((int) size);
            if (this.caddr == SIZE_LIMIT) {
                this.commit();
                int attempts = 10;
                while (--attempts != 0 && this.caddr == SIZE_LIMIT) {
                    Nvidium.LOGGER.warn("Upload staging buffer full; flushing pending GPU transfer commands");
                    device.getVkDevice().createCommandEncoder().submit();
                    device.getVkDevice().graphicsQueue().waitIdle();
                    this.tick();
                    this.caddr = this.allocationArena.alloc((int) size);
                }
                if (this.caddr == SIZE_LIMIT) {
                    throw new IllegalStateException("Could not allocate upload staging segment of size " + size);
                }
            }
            this.flushList.add(this.caddr);
            this.offset = size;
            addr = this.caddr;
        } else {
            addr = this.caddr + this.offset;
            this.offset += size;
        }

        if (addr + size > this.uploadBuffer.getSize()) {
            throw new IllegalStateException("Staging upload overflow");
        }

        this.uploadList.add(new UploadData(buffer, addr, destOffset, size));
        return this.uploadBuffer.clientAddress() + addr;
    }

    public void commit() {
        for (long alloc : flushList) {
            this.uploadBuffer.flush(alloc, this.allocationArena.getSize(alloc));
            this.thisFrameAllocations.add(alloc);
        }
        this.flushList.clear();

        if (!this.uploadList.isEmpty()) {
            VulkanCommandEncoder commandEncoder = device.getVkDevice().createCommandEncoder();
            for (var entry : this.uploadList) {
                device.copyBuffer(this.uploadBuffer, entry.target, entry.uploadOffset, entry.targetOffset, entry.size);
            }
            this.uploadList.clear();

            device.barrier(commandEncoder.commandBuffer(),
                    VK_PIPELINE_STAGE_2_COPY_BIT,
                    VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    Nvidium.uploadConsumerStageMask2(),
                    VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_UNIFORM_READ_BIT
            );
        }

        this.caddr = -1;
        this.offset = 0;
    }

    @Override
    public void tick() {
        this.commit();
        if (!this.thisFrameAllocations.isEmpty()) {
            this.frames.add(new UploadFrame(device.getVkDevice().createCommandEncoder().createFence(), new LongArrayList(this.thisFrameAllocations)));
            this.thisFrameAllocations.clear();
        }

        while (!this.frames.isEmpty()) {
            if (!this.frames.peek().fence.awaitCompletion(0)) {
                break;
            }
            var frame = this.frames.pop();
            frame.allocations.forEach(allocationArena::free);
            frame.fence.close();
        }
    }

    public void delete() {
        TickableManager.remove(this);
        this.uploadBuffer.delete();
        this.frames.forEach(frame -> frame.fence.close());
    }

    private record UploadFrame(GpuFence fence, LongArrayList allocations) {
    }

    private record UploadData(VkBuffer target, long uploadOffset, long targetOffset, long size) {
    }
}
