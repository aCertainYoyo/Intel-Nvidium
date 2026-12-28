package me.cortex.nvidium.managers;

import it.unimi.dsi.fastutil.longs.*;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.sodiumCompat.INvidiumWorldRendererGetter;
import me.cortex.nvidium.sodiumCompat.IRepackagedResult;
import me.cortex.nvidium.util.BufferArena;
import me.cortex.nvidium.util.SegmentedManager;
import me.cortex.nvidium.util.UploadingBufferStream;
import me.cortex.nvidium.vk.VkFencePool;
import me.cortex.nvidium.vk.VkRenderDevice;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkSortOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import net.minecraft.core.SectionPos;
import org.joml.Vector3i;
import org.joml.Vector4i;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;

import static me.cortex.nvidium.Nvidium.LOGGER;

public class SectionManager {
    public static final int SECTION_SIZE = 64;

    @FunctionalInterface
    public interface SectionTimeCallback {
        void onSectionTimeUpdated(int regionId, int localSectionIndex, int timeDeltaMs);
    }

    private final RegionManager regionManager;

    private final Long2IntOpenHashMap section2id = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap section2terrain = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap section2index = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap section2idxDataCount = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap section2sliceCounts = new Long2IntOpenHashMap();

    private final int[] regionSolidSliceCounts;
    private final int[] regionCutoutSliceCounts;
    private final int[] regionTranslucentSliceCounts;
    private int maxObservedSliceQuads = 4096;
    private SectionTimeCallback sectionTimeCallback;

    private final int quadVertexSize;
    public final UploadingBufferStream uploadStream;
    public final BufferArena terrainAreana;

    private final Long2ObjectOpenHashMap<int[]> translucencyQuadCounts = new Long2ObjectOpenHashMap<>();
    private final VkRenderDevice device;
    private final LongSet hiddenSectionKeys = new LongOpenHashSet();

    private static int computeOptimalMaxRegions() {
        int keep = Nvidium.config.region_keep_distance;
        boolean integrated = Nvidium.GPU_CAPS != null && Nvidium.GPU_CAPS.isIntegrated;
        if (keep <= 64) {
            return integrated ? 6_144 : 10_240;
        }
        if (keep <= 128) {
            return integrated ? 12_288 : 20_480;
        }
        return integrated ? 24_576 : 36_864;
    }

    public SectionManager(VkRenderDevice device, VkFencePool fencePool, long fallbackMemorySize, UploadingBufferStream uploadStream, int quadVertexSize, NvidiumWorldRenderer worldRenderer) {
        int maxRegions = computeOptimalMaxRegions();

        this.device = device;
        this.uploadStream = uploadStream;
        this.quadVertexSize = quadVertexSize;

        this.terrainAreana = new BufferArena(device, fencePool, fallbackMemorySize, quadVertexSize);
        this.regionManager = new RegionManager(device, maxRegions, maxRegions * 256, uploadStream, worldRenderer::enqueueRegionSort);

        this.regionSolidSliceCounts = new int[maxRegions];
        this.regionCutoutSliceCounts = new int[maxRegions];
        this.regionTranslucentSliceCounts = new int[maxRegions];

        this.section2id.defaultReturnValue(-1);
        this.section2terrain.defaultReturnValue(-1);
        this.section2index.defaultReturnValue(-1);
        this.section2sliceCounts.defaultReturnValue(0);
        this.translucencyQuadCounts.defaultReturnValue(null);
    }

    public int getQuadVertexSize() {
        return this.quadVertexSize;
    }

    public int getRegionSolidSliceCapacity(int regionId) {
        return this.regionSolidSliceCounts[regionId];
    }

    public int getRegionCutoutSliceCapacity(int regionId) {
        return this.regionCutoutSliceCounts[regionId];
    }

    public int getRegionTranslucentSliceCapacity(int regionId) {
        return this.regionTranslucentSliceCounts[regionId];
    }

    public int getMaxObservedSliceQuads() {
        return this.maxObservedSliceQuads;
    }

    public void setSectionTimeCallback(SectionTimeCallback callback) {
        this.sectionTimeCallback = callback;
    }

    public void uploadIndexBuffer(IntBuffer indexBuffer, int[] quadCountData, long upload) {
        int quadOffset = 0;
        for (var facing : ModelQuadFacing.values()) {
            for (int i = 0; i < quadCountData[facing.ordinal()]; i++) {
                int idx = (indexBuffer.get((quadOffset + i) * 6) / 4) + quadOffset;
                MemoryUtil.memPutInt(upload + (long) (quadOffset + i) * 4, idx);
            }
            quadOffset += quadCountData[facing.ordinal()];
        }
    }

    public void uploadChunkSort(ChunkSortOutput sortOutput) {
        if (sortOutput.getSorter() == null) {
            return;
        }
        NativeBuffer indexBuffer = sortOutput.getSorter().getIndexBuffer();
        if (indexBuffer == null) {
            return;
        }

        RenderSection section = sortOutput.section;
        long sectionKey = SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        var quadCountData = this.translucencyQuadCounts.get(sectionKey);
        if (quadCountData == null) {
            return;
        }

        if (quadCountData[7] * 6 * 4 != indexBuffer.getLength()) {
            LOGGER.error("ChunkSortOutput integrity check failed at {} {} {}, aborting (totalQuads={};indexBuffer={})",
                    section.getChunkX(), section.getChunkY(), section.getChunkZ(), quadCountData[7], indexBuffer.getLength() / 24);
            return;
        }

        int indexDataAddress;
        {
            var idxBufferLength = ((indexBuffer.getLength() / 6) + (quadVertexSize - 1)) / quadVertexSize;
            IntBuffer idxBuffer = indexBuffer.getDirectBuffer().asIntBuffer();

            indexDataAddress = this.section2index.get(sectionKey);
            if (indexDataAddress != -1 && !this.terrainAreana.canReuse(indexDataAddress, idxBufferLength)) {
                this.section2index.remove(sectionKey);
                this.section2idxDataCount.remove(sectionKey);
                this.terrainAreana.free(indexDataAddress);
                indexDataAddress = -1;
            }

            if (indexDataAddress == -1) {
                indexDataAddress = this.terrainAreana.allocQuads(idxBufferLength);
            }
            if (indexDataAddress == SegmentedManager.SIZE_LIMIT) {
                return;
            }

            this.section2index.put(sectionKey, indexDataAddress);
            this.section2idxDataCount.put(sectionKey, indexBuffer.getLength() / 24);

            long upload = terrainAreana.upload(uploadStream, indexDataAddress);
            uploadIndexBuffer(idxBuffer, quadCountData, upload);
        }

        int sectionIdx = this.section2id.get(sectionKey);
        if (sectionIdx == -1) {
            LOGGER.error("Got translucency data but no section found for {}", sectionKey);
            return;
        }

        long metadata = regionManager.setSectionData(sectionIdx);
        metadata += 32 + 4;
        MemoryUtil.memPutInt(metadata, indexDataAddress * quadVertexSize);
    }

    public void uploadChunkBuildResult(ChunkBuildOutput result) {
        var output = ((IRepackagedResult) result).getOutput();

        RenderSection section = result.section;
        long sectionKey = SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());

        if (output == null || output.quads() == 0) {
            deleteSection(sectionKey);
            return;
        }

        if (output.formatSize() != this.quadVertexSize) {
            return;
        }

        int translucentQuadCount = 0;
        var translucentData = result.meshes.get(DefaultTerrainRenderPasses.TRANSLUCENT);
        if (translucentData != null) {
            int[] quadOffsets = new int[8];
            for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                var count = translucentData.getVertexSegments()[i * 2];
                var facing = translucentData.getVertexSegments()[i * 2 + 1];
                if (count > 0) {
                    quadOffsets[facing] = count / 4;
                    quadOffsets[7] += count / 4;
                }
            }
            translucencyQuadCounts.put(sectionKey, quadOffsets);
            translucentQuadCount = quadOffsets[7];
        } else {
            translucencyQuadCounts.remove(sectionKey);
        }

        int terrainAddress;
        {
            terrainAddress = this.section2terrain.get(sectionKey);
            if (terrainAddress != -1 && !this.terrainAreana.canReuse(terrainAddress, output.quads())) {
                this.section2terrain.remove(sectionKey);
                this.terrainAreana.free(terrainAddress);
                terrainAddress = -1;
            }

            if (terrainAddress == -1) {
                terrainAddress = this.terrainAreana.allocQuads(output.quads());
            }

            if (terrainAddress == SegmentedManager.SIZE_LIMIT) {
                Nvidium.LOGGER.error("Terrain arena out of memory! quad_used={} MiB, arena={} MiB, limit={} MiB",
                        this.terrainAreana.getUsedMB(),
                        this.terrainAreana.getAllocatedMB(),
                        ((INvidiumWorldRendererGetter) (SodiumWorldRenderer.instance())).getRenderer().getMaxGeometryMemory());
                deleteSection(sectionKey);
                return;
            }

            this.section2terrain.put(sectionKey, terrainAddress);

            long geometryUpload = terrainAreana.upload(uploadStream, terrainAddress);
            MemoryUtil.memCopy(MemoryUtil.memAddress(output.geometry().getDirectBuffer()), geometryUpload, output.geometry().getLength());
        }

        boolean isFirstUpload = !this.section2id.containsKey(sectionKey);
        int sectionIdx = this.section2id.computeIfAbsent(
                sectionKey,
                key -> this.regionManager.allocateSection(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key))
        );
        int regionId = sectionIdx >>> 8;

        int solidSlices = 0;
        int cutoutSlices = 0;
        int maxQuadsInSlice = output.offsets()[7];
        for (int f = 0; f < ModelQuadFacing.COUNT; f++) {
            int totalF = output.offsets()[f] & 0xFFFF;
            int solidF = output.solidOffsets()[f] & 0xFFFF;
            int cutoutF = Math.max(0, totalF - solidF);
            if (solidF > 0) {
                solidSlices++;
                if (solidF > maxQuadsInSlice) {
                    maxQuadsInSlice = solidF;
                }
            }
            if (cutoutF > 0) {
                cutoutSlices++;
                if (cutoutF > maxQuadsInSlice) {
                    maxQuadsInSlice = cutoutF;
                }
            }
        }
        int translucentSlices = output.offsets()[7] > 0 ? 1 : 0;
        if (maxQuadsInSlice > this.maxObservedSliceQuads) {
            this.maxObservedSliceQuads = maxQuadsInSlice;
        }

        int newPackedSlices = (solidSlices & 0xF) | ((cutoutSlices & 0xF) << 4) | ((translucentSlices & 1) << 8);
        int oldPackedSlices = this.section2sliceCounts.put(sectionKey, newPackedSlices);
        this.regionSolidSliceCounts[regionId] += solidSlices - (oldPackedSlices & 0xF);
        this.regionCutoutSliceCounts[regionId] += cutoutSlices - ((oldPackedSlices >>> 4) & 0xF);
        this.regionTranslucentSliceCounts[regionId] += translucentSlices - ((oldPackedSlices >>> 8) & 1);

        if (this.sectionTimeCallback != null) {
            int localSectionIdx = LocalSectionIndex.pack(
                    section.getChunkX() & 7,
                    section.getChunkY() & 3,
                    section.getChunkZ() & 7
            );
            int timeDelta = isFirstUpload
                    ? (int) Math.max(0L, System.currentTimeMillis() - this.regionManager.getRegionCreationTimeMs(regionId))
                    : -1;
            this.sectionTimeCallback.onSectionTimeUpdated(regionId, localSectionIdx, timeDelta);
        }

        long baseMetadata = regionManager.setSectionData(sectionIdx);
        long metadata = baseMetadata;
        boolean hideSectionBitSet = this.hiddenSectionKeys.contains(sectionKey);
        Vector3i min = output.min();
        Vector3i size = output.size();

        int px = section.getChunkX() << 8 | size.x << 4 | min.x;
        int py = (section.getChunkY() & 0x1FF) << 8 | size.y << 4 | min.y | (hideSectionBitSet ? 1 << 17 : 0) | ((regionManager.getSectionRefId(sectionIdx)) << 18);
        int pz = section.getChunkZ() << 8 | size.z << 4 | min.z;
        int pw = terrainAddress;
        new Vector4i(px, py, pz, pw).getToAddress(metadata);
        metadata += 4 * 4;

        for (int i = 0; i < 4; i++) {
            int geo = (output.offsets()[i * 2] & 0xffff) | (output.offsets()[i * 2 + 1] & 0xffff) << 16;
            MemoryUtil.memPutInt(metadata, geo);
            metadata += 4;
        }
        MemoryUtil.memPutInt(metadata, output.offsets()[7]);
        metadata += 4;

        if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.SODIUM) {
            if (result.containsNewIndexData()) {
                MemoryUtil.memPutInt(metadata, -1);
                int idxIndex = this.section2index.remove(sectionKey);
                if (idxIndex != -1) {
                    this.terrainAreana.free(idxIndex);
                }
            } else {
                int trIdx = this.section2index.get(sectionKey);
                if (this.section2idxDataCount.get(sectionKey) != translucentQuadCount) {
                    MemoryUtil.memPutInt(metadata, -1);
                    int idxIndex = this.section2index.remove(sectionKey);
                    if (idxIndex != -1) {
                        this.terrainAreana.free(idxIndex);
                    }
                } else {
                    MemoryUtil.memPutInt(metadata, (trIdx != -1 ? trIdx * quadVertexSize : -1));
                }
            }
        } else {
            MemoryUtil.memPutInt(metadata, -1);
        }

        MemoryUtil.memPutInt(baseMetadata + 40, 0);
        MemoryUtil.memPutInt(baseMetadata + 44, 0);
        long solidMetadata = baseMetadata + 48;
        for (int i = 0; i < 4; i++) {
            int solidGeo = (output.solidOffsets()[i * 2] & 0xffff) | ((output.solidOffsets()[i * 2 + 1] & 0xffff) << 16);
            MemoryUtil.memPutInt(solidMetadata + i * 4L, solidGeo);
        }
    }

    public void setHideBit(int x, int y, int z, boolean hide) {
        long sectionKey = SectionPos.asLong(x, y, z);

        if (hide) {
            if (!this.hiddenSectionKeys.add(sectionKey)) {
                return;
            }
        } else {
            if (!this.hiddenSectionKeys.remove(sectionKey)) {
                return;
            }
        }

        int sectionId = this.section2id.get(sectionKey);
        if (sectionId != -1) {
            long metadata = this.regionManager.setSectionData(sectionId);
            MemoryUtil.memPutInt(metadata + 4, (MemoryUtil.memGetInt(metadata + 4) & ~(1 << 17)) | (hide ? 1 : 0) << 17);
        }
    }

    public void deleteSection(RenderSection section) {
        deleteSection(SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
    }

    private void deleteSection(long sectionKey) {
        int sectionIdx = this.section2id.remove(sectionKey);
        if (sectionIdx != -1) {
            int regionId = sectionIdx >>> 8;
            int oldPackedSlices = this.section2sliceCounts.remove(sectionKey);
            if (oldPackedSlices != 0) {
                this.regionSolidSliceCounts[regionId] = Math.max(0, this.regionSolidSliceCounts[regionId] - (oldPackedSlices & 0xF));
                this.regionCutoutSliceCounts[regionId] = Math.max(0, this.regionCutoutSliceCounts[regionId] - ((oldPackedSlices >>> 4) & 0xF));
                this.regionTranslucentSliceCounts[regionId] = Math.max(0, this.regionTranslucentSliceCounts[regionId] - ((oldPackedSlices >>> 8) & 1));
            }
            if (this.sectionTimeCallback != null) {
                int localSectionIdx = LocalSectionIndex.pack(
                        SectionPos.x(sectionKey) & 7,
                        SectionPos.y(sectionKey) & 3,
                        SectionPos.z(sectionKey) & 7
                );
                this.sectionTimeCallback.onSectionTimeUpdated(regionId, localSectionIdx, -1);
            }

            int terrainIndex = this.section2terrain.remove(sectionKey);
            if (terrainIndex != -1) {
                this.terrainAreana.free(terrainIndex);
            }
            this.section2idxDataCount.remove(sectionKey);
            int indexIdx = this.section2index.remove(sectionKey);
            if (indexIdx != -1) {
                this.terrainAreana.free(indexIdx);
            }
            this.translucencyQuadCounts.remove(sectionKey);
            this.regionManager.removeSection(sectionIdx);
        }
    }

    public void destroy() {
        this.regionManager.destroy();
        this.terrainAreana.delete();
    }

    public void commitChanges() {
        this.regionManager.commitChanges();
    }

    public RegionManager getRegionManager() {
        return regionManager;
    }

    public void removeRegionById(int regionId) {
        if (!this.regionManager.regionExists(regionId)) return;
        long rk = this.regionManager.regionIdToKey(regionId);
        int X = SectionPos.x(rk) << 3;
        int Y = SectionPos.y(rk) << 2;
        int Z = SectionPos.z(rk) << 3;
        for (int x = X; x < X + 8; x++) {
            for (int y = Y; y < Y + 4; y++) {
                for (int z = Z; z < Z + 8; z++) {
                    this.deleteSection(SectionPos.asLong(x, y, z));
                }
            }
        }
    }
}
