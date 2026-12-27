package me.cortex.nvidium.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import me.cortex.nvidium.vk.VkRenderDevice;
import me.cortex.nvidium.vk.buffers.VkBuffer;
import me.cortex.nvidium.vk.buffers.VkPersistentClientMappedBuffer;

import static org.lwjgl.util.vma.Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;

public class DownloadTaskStream implements ITickable {
    public interface IDownloadFinishedCallback {
        void accept(long addr);
    }

    private record Download(long addr, int size, IDownloadFinishedCallback callback) {
    }

    private final SegmentedManager allocator = new SegmentedManager();
    private final VkRenderDevice device;
    private final VkPersistentClientMappedBuffer buffer;

    private int cidx;
    private final ObjectList<Download>[] allocations;

    @SuppressWarnings("unchecked")
    public DownloadTaskStream(VkRenderDevice device, int frames, long size) {
        this.device = device;
        this.allocator.setLimit(size);
        this.buffer = device.createClientMappedBuffer(size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT, () -> "DownloadStagingBuffer");
        TickableManager.register(this);
        this.allocations = new ObjectList[frames];
        for (int i = 0; i < frames; i++) {
            this.allocations[i] = new ObjectArrayList<>();
        }
    }

    public void download(VkBuffer source, long offset, int size, IDownloadFinishedCallback callback) {
        long addr = allocator.alloc(size);
        if (addr == SegmentedManager.SIZE_LIMIT) {
            return;
        }
        device.copyBuffer(source, buffer, offset, addr, size);
        allocations[cidx].add(new Download(addr, size, callback));
    }

    @Override
    public void tick() {
        cidx = (cidx + 1) % allocations.length;
        for (var download : allocations[cidx]) {
            // Invalidate CPU cache before reading back from potentially non-coherent Intel HOST_CACHED memory
            buffer.invalidate(download.addr, download.size);
            download.callback.accept(download.addr + buffer.clientAddress());
            allocator.free(download.addr);
        }
        allocations[cidx].clear();
    }

    public void delete() {
        TickableManager.remove(this);
        buffer.delete();
    }
}
