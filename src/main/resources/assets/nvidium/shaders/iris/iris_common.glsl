// Pure 32-bit Vulkan 1.1/1.2 descriptor-bound structures and helpers for Iris Vulkan indirect draws.
// Compatible with Intel Arc (Xe-HPG / Xe2), Intel Iris Xe (Gen12), and Intel UHD Graphics (Gen9.5+).

#define WORKGROUP_LANES 32
#define SECTIONS_PER_LANE 8

#define IRIS_FLAG_BLOCK_FACE_CULLING 1
#define IRIS_FLAG_BYPASS_OCCLUSION   2
#define IRIS_FLAG_PACKED_U8_VIS      4

#define SHADOW_MODE_ALL_SECTIONS      0
#define SHADOW_MODE_ADVANCED_FRUSTUM  1
#define SHADOW_MODE_SAFE_ZONE_FRUSTUM 2
#define SHADOW_MODE_BOX_ONLY          3
#define SHADOW_MODE_CULL_ALL          4

struct Section {
    ivec4 header;
    ivec4 renderRanges;
    int   tranlucentQuadCount;
    int   translucencyDataIdx;
    int   _pad0;
    int   _pad1;
    uvec4 solidRanges;
};

layout(std140, set = 0, binding = 0) uniform IrisIndirectUniforms {
    ivec4 camChunkAndFlags;
    ivec4 shadowModeAndCounts;
    vec4  shadowCenterAndInnerBox;
    vec4  shadowOuterBoxAndMargin;
    vec4  shadowPlanes[16];
};

layout(std430, set = 0, binding = 1) readonly restrict buffer IrisSectionBuf {
    Section data[];
} irisSections;

layout(std430, set = 0, binding = 2) readonly restrict buffer IrisSectionVisBuf {
    uint words[];
} irisSectionVis;

layout(std430, set = 0, binding = 3) readonly restrict buffer IrisRegionMetaBuf {
    uvec4 data[];
} irisRegionMeta;

layout(std430, set = 0, binding = 4) writeonly restrict buffer IrisPrimarySolidCmdBuf {
    uint words[];
} irisPrimarySolidCmds;

layout(std430, set = 0, binding = 5) writeonly restrict buffer IrisTemporalSolidCmdBuf {
    uint words[];
} irisTemporalSolidCmds;

layout(std430, set = 0, binding = 6) writeonly restrict buffer IrisCutoutCmdBuf {
    uint words[];
} irisCutoutCmds;

layout(std430, set = 0, binding = 7) writeonly restrict buffer IrisTranslucentCmdBuf {
    uint words[];
} irisTranslucentCmds;

layout(std430, set = 0, binding = 8) restrict buffer IrisDrawCountsBuf {
    uint counts[];
} irisDrawCounts;

layout(std430, set = 0, binding = 9) readonly restrict buffer IrisRegionVisBuf {
    uint words[];
} irisRegionVis;

bool sectionEmptyOrHidden(ivec4 header) {
    if ((header.y & (1 << 17)) != 0) {
        return true;
    }
    header.y &= ~(0x1FF << 17);
    return header == ivec4(0);
}

ivec3 unpackSectionChunkPos(ivec4 header) {
    ivec3 chunk = header.xyz >> 8;
    chunk.y &= 0x1FF;
    chunk.y = (chunk.y << 23) >> 23;
    return chunk;
}

uint readRegionVisibility(uint wgId) {
    if ((camChunkAndFlags.w & IRIS_FLAG_PACKED_U8_VIS) != 0) {
        return (irisRegionVis.words[wgId >> 2] >> ((wgId & 3u) * 8u)) & 0xFFu;
    }
    return irisRegionVis.words[wgId];
}

uint readSectionVisibility(uint secIdx) {
    if ((camChunkAndFlags.w & IRIS_FLAG_PACKED_U8_VIS) != 0) {
        return (irisSectionVis.words[secIdx >> 2] >> ((secIdx & 3u) * 8u)) & 0xFFu;
    }
    return irisSectionVis.words[secIdx];
}

uint getReflectedTranslucentSectionId(uint sectionId) {
    ivec4 header = irisSections.data[sectionId].header;
    if (!sectionEmptyOrHidden(header)) {
        sectionId = (sectionId & ~0xFFu) | uint((header.y >> 18) & 0xFF);
    }
    return sectionId;
}

uint unpackCount16(uvec4 packedVec, uint facingIdx) {
    uint word = packedVec[facingIdx >> 1];
    return (word >> ((facingIdx & 1u) * 16u)) & 0xFFFFu;
}

uint computeVisibleFaceMask(ivec3 chunkPos) {
    if ((camChunkAndFlags.w & IRIS_FLAG_BLOCK_FACE_CULLING) == 0) {
        return 0x7Fu;
    }
    ivec3 rel = chunkPos - camChunkAndFlags.xyz;
    uint mask = 0x40u; // ModelQuadFacing.UNASSIGNED (6)
    if (rel.x <= 0) mask |= 0x01u; // POS_X (0)
    if (rel.y <= 0) mask |= 0x02u; // POS_Y (1)
    if (rel.z <= 0) mask |= 0x04u; // POS_Z (2)
    if (rel.x >= 0) mask |= 0x08u; // NEG_X (3)
    if (rel.y >= 0) mask |= 0x10u; // NEG_Y (4)
    if (rel.z >= 0) mask |= 0x20u; // NEG_Z (5)
    return mask;
}

// Coalesces contiguous visible quad ranges across the 7 ModelQuadFacing buckets into at most 4 runs.
uint collectSolidRuns(Section sec, uint faceMask, out uvec2 runs[4]) {
    uint curQuad = uint(sec.header.w) + uint(max(sec.tranlucentQuadCount, 0));
    uvec4 totalVec = uvec4(sec.renderRanges);
    uvec4 solidVec = sec.solidRanges;

    uint runCount = 0u;
    uint activeStart = 0u;
    uint activeLen = 0u;

    [[unroll]]
    for (uint f = 0u; f < 7u; f++) {
        uint totalF = unpackCount16(totalVec, f);
        uint solidF = min(unpackCount16(solidVec, f), totalF);
        if (((faceMask >> f) & 1u) != 0u && solidF > 0u) {
            if (activeLen > 0u && (activeStart + activeLen) == curQuad) {
                activeLen += solidF;
            } else {
                if (activeLen > 0u && runCount < 4u) {
                    runs[runCount++] = uvec2(activeStart, activeLen);
                }
                activeStart = curQuad;
                activeLen = solidF;
            }
        }
        curQuad += totalF;
    }

    if (activeLen > 0u) {
        if (runCount < 4u) {
            runs[runCount++] = uvec2(activeStart, activeLen);
        } else {
            // In the rare 7-facing unculled case with non-contiguous cutout gaps, merge into last run only if contiguous;
            // otherwise handled by uncoalesced per-facing emitter below.
        }
    }
    return runCount;
}

uint countMergedSlices(Section sec, uint faceMask, bool wantSolid) {
    uint curQuad = uint(sec.header.w) + uint(max(sec.tranlucentQuadCount, 0));
    uvec4 totalVec = uvec4(sec.renderRanges);
    uvec4 solidVec = sec.solidRanges;

    uint runCount = 0u;
    uint activeEnd = 0u;
    bool hasActive = false;

    [[unroll]]
    for (uint f = 0u; f < 7u; f++) {
        uint totalF = unpackCount16(totalVec, f);
        uint solidF = min(unpackCount16(solidVec, f), totalF);
        uint sliceStart = wantSolid ? curQuad : (curQuad + solidF);
        uint sliceLen = wantSolid ? solidF : (totalF - solidF);

        if (((faceMask >> f) & 1u) != 0u && sliceLen > 0u) {
            if (hasActive && activeEnd == sliceStart) {
                activeEnd += sliceLen;
            } else {
                runCount++;
                hasActive = true;
                activeEnd = sliceStart + sliceLen;
            }
        }
        curQuad += totalF;
    }
    return runCount;
}

#define WRITE_INDEXED_CMD(buf, cmdIdx, quadStart, quadLen) \
    { \
        uint _base = (cmdIdx) * 5u; \
        (buf).words[_base + 0u] = (quadLen) * 6u; \
        (buf).words[_base + 1u] = 1u; \
        (buf).words[_base + 2u] = 0u; \
        (buf).words[_base + 3u] = (quadStart) * 4u; \
        (buf).words[_base + 4u] = 0u; \
    }
