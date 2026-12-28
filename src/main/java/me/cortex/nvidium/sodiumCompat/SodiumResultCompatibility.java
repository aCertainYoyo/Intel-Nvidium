package me.cortex.nvidium.sodiumCompat;

import it.unimi.dsi.fastutil.longs.LongArrays;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import net.minecraft.client.Minecraft;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryUtil;

public class SodiumResultCompatibility {

    public static RepackagedSectionOutput repackage(ChunkBuildOutput result, int formatSize) {
        return repackage(result, formatSize, IrisCheck.shouldUseIrisTerrainPath());
    }

    public static RepackagedSectionOutput repackage(ChunkBuildOutput result, int formatSize, boolean forceQuadSortedTranslucent) {
        int geometryBytes = result.meshes.values().stream().mapToInt(a -> a.getVertexData().getLength()).sum();
        var output = new NativeBuffer(geometryBytes);
        var offsets = new int[8];
        var solidOffsets = new int[8];
        var min = new Vector3i(2000);
        var max = new Vector3i(-2000);
        packageSectionGeometry(formatSize, forceQuadSortedTranslucent, output, offsets, solidOffsets, result, min, max);

        Vector3i size;
        {
            min.x = Math.clamp(min.x, 0, 15);
            min.y = Math.clamp(min.y, 0, 15);
            min.z = Math.clamp(min.z, 0, 15);

            max.x = Math.clamp(max.x, 0, 16);
            max.y = Math.clamp(max.y, 0, 16);
            max.z = Math.clamp(max.z, 0, 16);

            size = new Vector3i(max.x - min.x - 1, max.y - min.y - 1, max.z - min.z - 1);
            size.x = Math.clamp(size.x, 0, 15);
            size.y = Math.clamp(size.y, 0, 15);
            size.z = Math.clamp(size.z, 0, 15);
        }
        return new RepackagedSectionOutput((geometryBytes / formatSize) / 4, formatSize, output, offsets, solidOffsets, min, size);
    }

    private static void copyQuad(long from, long to, int formatSize) {
        MemoryUtil.memCopy(from, to, 4L * formatSize);
    }

    public static int[] computeRanges(int[] segments) {
        var ranges = new int[14];

        int offset = 0;
        for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
            var count = segments[i * 2];
            var facing = segments[i * 2 + 1];
            if (count > 0) {
                ranges[facing * 2 + 1] = count;
                ranges[facing * 2] = offset;
            }
            offset += count;
        }

        return ranges;
    }

    private static int copyRange(BuiltSectionMeshParts meshData, int offset, int count, long dst, int formatSize, Vector3i min, Vector3i max) {
        if (count <= 0) {
            return 0;
        }
        long src = MemoryUtil.memAddress(meshData.getVertexData().getDirectBuffer()) + (long) offset * formatSize;
        MemoryUtil.memCopy(src, dst, (long) count * formatSize);

        for (int j = 0; j < count; j++) {
            long base = dst + (long) j * formatSize;
            updateSectionBounds(min, max, base, formatSize);
        }

        return count / 4;
    }

    private static void packageSectionGeometry(
            int formatSize,
            boolean forceQuadSortedTranslucent,
            NativeBuffer output,
            int[] outOffsets,
            int[] outSolidOffsets,
            ChunkBuildOutput result,
            Vector3i min,
            Vector3i max
    ) {
        int offset = 0;
        long outPtr = MemoryUtil.memAddress(output.getDirectBuffer());

        var translucentData = result.meshes.get(DefaultTerrainRenderPasses.TRANSLUCENT);
        boolean copyUnsortedTranslucent = !forceQuadSortedTranslucent
                && (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.SODIUM
                || Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.NONE);

        if (translucentData != null && copyUnsortedTranslucent) {
            var translucentRanges = computeRanges(translucentData.getVertexSegments());
            for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                offset += copyRange(
                        translucentData,
                        translucentRanges[i * 2],
                        translucentRanges[i * 2 + 1],
                        outPtr + offset * 4L * formatSize,
                        formatSize,
                        min,
                        max
                );
            }
        } else if (translucentData != null) {
            double camX = 0.0;
            double camY = 0.0;
            double camZ = 0.0;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null && mc.gameRenderer.mainCamera() != null) {
                var cameraPos = mc.gameRenderer.mainCamera().position();
                camX = cameraPos.x;
                camY = cameraPos.y;
                camZ = cameraPos.z;
            }

            float cpx = (float) (camX - (result.section.getChunkX() << 4));
            float cpy = (float) (camY - (result.section.getChunkY() << 4));
            float cpz = (float) (camZ - (result.section.getChunkZ() << 4));

            float len = (float) Math.sqrt(cpx * cpx + cpy * cpy + cpz * cpz);
            if (len > 1e-4f) {
                float scale = Math.min(len, 32.0f) / len;
                cpx *= scale;
                cpy *= scale;
                cpz *= scale;
            }

            int quadCount = translucentData.getVertexData().getLength() / (formatSize * 4);

            int quadId = 0;
            long[] srcs = new long[7];
            long[] sortingData = new long[quadCount];
            var ranges = computeRanges(translucentData.getVertexSegments());

            for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                var off = ranges[i * 2];
                var count = ranges[i * 2 + 1];

                long src = MemoryUtil.memAddress(translucentData.getVertexData().getDirectBuffer()) + (long) off * formatSize;
                srcs[i] = src;

                float cx = 0;
                float cy = 0;
                float cz = 0;
                for (int j = 0; j < count; j++) {
                    long base = src + (long) j * formatSize;

                    float x = decodeVertexX(base, formatSize);
                    float y = decodeVertexY(base, formatSize);
                    float z = decodeVertexZ(base, formatSize);
                    updateSectionBounds(min, max, x, y, z);

                    cx += x;
                    cy += y;
                    cz += z;

                    if ((j & 3) == 3) {
                        cx *= 0.25f;
                        cy *= 0.25f;
                        cz *= 0.25f;

                        float dx = cx - cpx;
                        float dy = cy - cpy;
                        float dz = cz - cpz;

                        float dist = dx * dx + dy * dy + dz * dz;
                        int sortDistance = (int) (dist * (1 << 12));

                        long packedSortingData = (((long) sortDistance) << 32) | ((((long) j >> 2) << 3) | i);
                        sortingData[quadId++] = packedSortingData;

                        cx = 0;
                        cy = 0;
                        cz = 0;
                    }
                }
            }

            if (quadId != sortingData.length) {
                throw new IllegalStateException("Expected " + sortingData.length + " translucent quads, packed " + quadId);
            }

            LongArrays.radixSort(sortingData);

            for (int i = 0; i < sortingData.length; i++) {
                long data = sortingData[i];
                long quadSrc = srcs[(int) (data & 7)] + ((data >> 3) & ((1L << 29) - 1)) * 4L * formatSize;
                long quadDst = outPtr + ((sortingData.length - 1) - i) * 4L * formatSize;
                copyQuad(quadSrc, quadDst, formatSize);
            }
            offset += quadCount;
        }

        outOffsets[7] = offset;
        outSolidOffsets[7] = 0;

        var solid = result.meshes.get(DefaultTerrainRenderPasses.SOLID);
        var cutout = result.meshes.get(DefaultTerrainRenderPasses.CUTOUT);

        var solidRanges = solid != null ? computeRanges(solid.getVertexSegments()) : null;
        var cutoutRanges = cutout != null ? computeRanges(cutout.getVertexSegments()) : null;

        for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
            int poff = offset;
            int solidCount = 0;
            if (solid != null) {
                solidCount = copyRange(
                        solid,
                        solidRanges[i * 2],
                        solidRanges[i * 2 + 1],
                        outPtr + offset * 4L * formatSize,
                        formatSize,
                        min,
                        max
                );
                offset += solidCount;
            }
            if (cutout != null) {
                offset += copyRange(
                        cutout,
                        cutoutRanges[i * 2],
                        cutoutRanges[i * 2 + 1],
                        outPtr + offset * 4L * formatSize,
                        formatSize,
                        min,
                        max
                );
            }
            outSolidOffsets[i] = (short) solidCount;
            outOffsets[i] = (short) (offset - poff);
        }

        if (offset * 4 * formatSize != output.getLength()) {
            throw new IllegalStateException("Intel-Nvidium bad build result got " + offset * 4 * formatSize + " instead of " + output.getLength() + " at " +
                    result.section.getChunkX() + " " + result.section.getChunkY() + " " + result.section.getChunkZ());
        }
    }

    public static float decodeVertexX(long vertex, int formatSize) {
        if (formatSize != NvidiumCompactChunkVertex.STRIDE) {
            int hi = MemoryUtil.memGetInt(vertex);
            int lo = MemoryUtil.memGetInt(vertex + 4);
            return scalePos((((hi >> 0) & 0x3FF) << 10) | ((lo >> 0) & 0x3FF));
        }
        return decodePosition(MemoryUtil.memGetShort(vertex));
    }

    public static float decodeVertexY(long vertex, int formatSize) {
        if (formatSize != NvidiumCompactChunkVertex.STRIDE) {
            int hi = MemoryUtil.memGetInt(vertex);
            int lo = MemoryUtil.memGetInt(vertex + 4);
            return scalePos((((hi >> 10) & 0x3FF) << 10) | ((lo >> 10) & 0x3FF));
        }
        return decodePosition(MemoryUtil.memGetShort(vertex + 2));
    }

    public static float decodeVertexZ(long vertex, int formatSize) {
        if (formatSize != NvidiumCompactChunkVertex.STRIDE) {
            int hi = MemoryUtil.memGetInt(vertex);
            int lo = MemoryUtil.memGetInt(vertex + 4);
            return scalePos((((hi >> 20) & 0x3FF) << 10) | ((lo >> 20) & 0x3FF));
        }
        return decodePosition(MemoryUtil.memGetShort(vertex + 4));
    }

    private static float decodePosition(short v) {
        return Short.toUnsignedInt(v) * (1f / 2048.0f) - 8.0f;
    }

    private static float scalePos(int pos) {
        float vertexScale = 32f / (float) ((1 << 20) - 1);
        return (((float) pos) * vertexScale) - 8.0f;
    }

    private static void updateSectionBounds(Vector3i min, Vector3i max, long vertex, int formatSize) {
        updateSectionBounds(
                min,
                max,
                decodeVertexX(vertex, formatSize),
                decodeVertexY(vertex, formatSize),
                decodeVertexZ(vertex, formatSize)
        );
    }

    private static void updateSectionBounds(Vector3i min, Vector3i max, float x, float y, float z) {
        min.x = (int) Math.min(min.x, Math.floor(x));
        min.y = (int) Math.min(min.y, Math.floor(y));
        min.z = (int) Math.min(min.z, Math.floor(z));

        max.x = (int) Math.max(max.x, Math.ceil(x));
        max.y = (int) Math.max(max.y, Math.ceil(y));
        max.z = (int) Math.max(max.z, Math.ceil(z));
    }
}
