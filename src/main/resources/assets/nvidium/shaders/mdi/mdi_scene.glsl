// Pure 32-bit Vulkan 1.1/1.2 descriptor-bound scene & buffer definitions for Intel Compute-MDI pipeline
// Requires ZERO VK_EXT_mesh_shader, ZERO bufferDeviceAddress, and ZERO int8/int16/int64 shader features.

#define MINECRAFT_PROJECTION_GLSL

#define MDI_MAX_PRIMARY_MESHLETS     393216u
#define MDI_MAX_TEMPORAL_MESHLETS    65536u
#define MDI_MAX_TRANSLUCENT_MESHLETS 65536u
#define MDI_TEMPORAL_MESHLET_BASE    MDI_MAX_PRIMARY_MESHLETS
#define MDI_TRANSLUCENT_MESHLET_BASE (MDI_MAX_PRIMARY_MESHLETS + MDI_MAX_TEMPORAL_MESHLETS)
#define MDI_TOTAL_MESHLET_CAPACITY   (MDI_MAX_PRIMARY_MESHLETS + MDI_MAX_TEMPORAL_MESHLETS + MDI_MAX_TRANSLUCENT_MESHLETS)

// Indirect command word offsets (8 uints = 32 bytes per slot)
#define MDI_CMD_SECTION_RASTER 0u
#define MDI_CMD_PRIMARY        8u
#define MDI_CMD_TEMPORAL       16u
#define MDI_CMD_TRANSLUCENT    24u

struct Section {
    ivec4 header;
    ivec4 renderRanges;
    int   tranlucentQuadCount;
    int   translucencyDataIdx;
    int   _pad0;
    int   _pad1;
    uvec4 solidRanges;
};

// Matches RenderPipeline SCENE_SIZE byte-for-byte in std140 without int64/int16/int8 types
layout(std140, set = 0, binding = 0) uniform SceneData {
    mat4 MVP;
    #ifdef RENDER_FOG
    mat4 MVPInv;
    #endif
    mat4 ProjMat;
    ivec4 chunkPosition;
    vec4 subchunkOffset;

    uvec4 _bdaReserved[7];
    vec4 _lastPtrAndScreenSize;

    vec4 fogColour;
    vec2 environmentFog;
    vec2 renderFog;

    vec2 texCoordShrink;
    vec2 texelSize;

    uint flags;
    uint packedRegionCountAndFrameId;
};

vec2 getScreenSize() {
    return _lastPtrAndScreenSize.zw;
}

uint getRegionCount() {
    return packedRegionCountAndFrameId & 0xFFFFu;
}

uint getFrameId() {
    return (packedRegionCountAndFrameId >> 16) & 0xFFu;
}

bool useBlockFaceCulling() {
    return (flags & 1u) != 0u;
}

bool useRGSS() {
    return (flags & 2u) != 0u;
}

bool sectionEmpty(ivec4 header) {
    header.y &= ~(0x1FF << 17);
    return header == ivec4(0);
}

// Descriptor set 1: persistent storage buffers
layout(std430, set = 1, binding = 0) readonly restrict buffer MdiRegionIndicesBuf {
    uint data[];
} mdiRegionIndices;

layout(std430, set = 1, binding = 1) readonly restrict buffer MdiRegionDataBuf {
    uvec4 data[];
} mdiRegionData;

layout(std430, set = 1, binding = 2) restrict buffer MdiSectionDataBuf {
    Section data[];
} mdiSectionData;

layout(std430, set = 1, binding = 3) restrict buffer MdiRegionVisBuf {
    uint data[];
} mdiRegionVisibility;

layout(std430, set = 1, binding = 4) restrict buffer MdiSectionVisBuf {
    uint data[];
} mdiSectionVisibility;

layout(std430, set = 1, binding = 5) restrict buffer MdiSectionIndicesBuf {
    uvec4 data[];
} mdiSectionIndices;

layout(std430, set = 1, binding = 6) restrict buffer MdiTerrainCmdBuf {
    uvec4 data[];
} mdiTerrainCmd;

layout(std430, set = 1, binding = 7) restrict buffer MdiTranslucencyCmdBuf {
    uvec4 data[];
} mdiTranslucencyCmd;

layout(std430, set = 1, binding = 8) restrict buffer MdiTemporalCmdBuf {
    uvec4 data[];
} mdiTemporalCmd;

layout(std430, set = 1, binding = 9) readonly restrict buffer MdiSortingRegionsBuf {
    uint data[];
} mdiSortingRegions;

layout(std430, set = 1, binding = 10) restrict buffer MdiTerrainWordsBuf {
    uint words[];
} mdiTerrain;

layout(std430, set = 1, binding = 11) readonly restrict buffer MdiTransformsBuf {
    mat4 data[];
} mdiTransforms;

layout(std430, set = 1, binding = 12) readonly restrict buffer MdiOriginsBuf {
    uvec2 data[];
} mdiOrigins;

layout(std430, set = 1, binding = 13) restrict buffer MdiStatsBuf {
    uint data[];
} mdiStats;

layout(std430, set = 1, binding = 14) restrict buffer MdiIndirectBuf {
    uint words[];
} mdiIndirect;

layout(std430, set = 1, binding = 15) restrict buffer MdiSectionWorklistBuf {
    uvec2 data[];
} mdiSectionWorklist;

layout(std430, set = 1, binding = 16) restrict buffer MdiMeshletsBuf {
    uvec4 data[];
} mdiMeshlets;

// 32-bit unpackers matching RegionManager.setRegionMetadata (uvec4 reg: .xy = long a, .zw = long b)
bool regionIsEmpty(uvec4 reg) {
    return reg.x == 0xFFFFFFFFu && reg.y == 0xFFFFFFFFu;
}

ivec3 unpackRegionSize32(uvec4 reg) {
    return ivec3(int((reg.y >> 27) & 7u), int(reg.y >> 30), int((reg.y >> 24) & 7u));
}

int unpackRegionCount32(uvec4 reg) {
    return int((reg.y >> 16) & 0xFFu);
}

uint unpackRegionTransformId32(uvec4 reg) {
    return ((reg.z >> 30) | (reg.w << 2)) & 0x3FFu;
}

ivec3 unpackRegionPosition32(uvec4 reg) {
    uint rawX = ((reg.x >> 24) | (reg.y << 8)) & 0xFFFFFFu;
    int x = (int(rawX) << 8) >> 8;
    int y = (int(reg.x) << 8) >> 8;
    int z = int(reg.w) >> 8;
    return ivec3(x, y, z);
}

mat4 getRegionTransformation32(uvec4 reg) {
    return mdiTransforms.data[unpackRegionTransformId32(reg)];
}

ivec3 unpackOriginOffsetId32(uint id) {
    uvec2 val = mdiOrigins.data[id];
    int x = (int(val.x & 0x1FFFFFFu) << 7) >> 7;
    int z = (int(((val.x >> 25) | (val.y << 7)) & 0x1FFFFFFu) << 7) >> 7;
    int y = (int((val.y >> 18) & 0x3FFFu) << 18) >> 18;
    return ivec3(x, y, z);
}
