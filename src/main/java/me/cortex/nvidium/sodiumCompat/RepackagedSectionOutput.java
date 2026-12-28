package me.cortex.nvidium.sodiumCompat;

import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import org.joml.Vector3i;

// Computed on the chunk build thread rather than the render thread
public record RepackagedSectionOutput(int quads,
                                      int formatSize,
                                      NativeBuffer geometry,
                                      int[] offsets,
                                      int[] solidOffsets,
                                      Vector3i min,
                                      Vector3i size) {
    public RepackagedSectionOutput(int quads, NativeBuffer geometry, int[] offsets, Vector3i min, Vector3i size) {
        this(quads, NvidiumCompactChunkVertex.STRIDE, geometry, offsets, offsets.clone(), min, size);
    }

    public void delete() {
        geometry.free();
    }
}
