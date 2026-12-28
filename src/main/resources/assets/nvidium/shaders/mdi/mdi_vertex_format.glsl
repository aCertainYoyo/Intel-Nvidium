#define COLOR_SCALE (1.0 / 255.0)

#ifdef USE_SODIUM_VERTEX_FORMAT
const uint POSITION_BITS      = 20u;
const uint POSITION_MAX_COORD = 1u << POSITION_BITS;
const uint TEXTURE_BITS       = 15u;
const uint TEXTURE_MAX_COORD  = 1u << TEXTURE_BITS;
const uint TEXTURE_MAX_VALUE  = TEXTURE_MAX_COORD - 1u;
const float VERTEX_SCALE      = 32.0 / float(POSITION_MAX_COORD);
const float VERTEX_OFFSET     = -8.0;

struct MdiVertex {
    uint hi;
    uint lo;
    uint color;
    uint uv;
    uint data;
};

MdiVertex loadMdiVertex(uint vertexIdx) {
    uint base = vertexIdx * 5u;
    MdiVertex v;
    v.hi    = mdiTerrain.words[base + 0u];
    v.lo    = mdiTerrain.words[base + 1u];
    v.color = mdiTerrain.words[base + 2u];
    v.uv    = mdiTerrain.words[base + 3u];
    v.data  = mdiTerrain.words[base + 4u];
    return v;
}

vec3 decodeMdiVertexPosition(MdiVertex v) {
    uvec3 hi = (uvec3(v.hi) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    uvec3 lo = (uvec3(v.lo) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    uvec3 pos = (hi << 10u) | lo;
    return (vec3(pos) * VERTEX_SCALE) + VERTEX_OFFSET;
}

vec2 decodeMdiVertexUV(MdiVertex v) {
    uvec2 packedUv = uvec2(v.uv & 0xFFFFu, v.uv >> 16);
    vec2 rawUv = vec2(packedUv & TEXTURE_MAX_VALUE) / float(TEXTURE_MAX_COORD);
    vec2 bias = mix(vec2(-1.0), vec2(1.0), bvec2(packedUv >> TEXTURE_BITS));
    return (bias * texCoordShrink) + rawUv;
}

vec2 decodeMdiLightUV(MdiVertex v) {
    return vec2(float(v.data & 0xFFu), float((v.data >> 8) & 0xFFu)) / 256.0;
}

vec4 decodeMdiVertexColour(MdiVertex v) {
    uvec3 packed_color = (uvec3(v.color) >> uvec3(0u, 8u, 16u)) & uvec3(0xFFu);
    return vec4(vec3(packed_color) * COLOR_SCALE, 1.0);
}

void swapMdiQuadInPlace(uint idxA, uint idxB) {
    uint baseA = idxA * 20u;
    uint baseB = idxB * 20u;
    for (uint w = 0u; w < 20u; w++) {
        uint tmp = mdiTerrain.words[baseA + w];
        mdiTerrain.words[baseA + w] = mdiTerrain.words[baseB + w];
        mdiTerrain.words[baseB + w] = tmp;
    }
}
#else
#define MODEL_SCALE  (32.0 / 65536.0)
#define MODEL_ORIGIN 8.0

#define MdiVertex uvec4

MdiVertex loadMdiVertex(uint vertexIdx) {
    uint base = vertexIdx << 2;
    return uvec4(
        mdiTerrain.words[base + 0u],
        mdiTerrain.words[base + 1u],
        mdiTerrain.words[base + 2u],
        mdiTerrain.words[base + 3u]
    );
}

vec3 decodeMdiVertexPosition(MdiVertex v) {
    uvec3 packed_position = uvec3(
        (v.x >>  0) & 0xFFFFu,
        (v.x >> 16) & 0xFFFFu,
        (v.y >>  0) & 0xFFFFu
    );
    return (vec3(packed_position) * MODEL_SCALE) - MODEL_ORIGIN;
}

vec4 decodeMdiVertexColour(MdiVertex v) {
    uvec3 packed_color = (uvec3(v.z) >> uvec3(0u, 8u, 16u)) & uvec3(0xFFu);
    return vec4(vec3(packed_color) * COLOR_SCALE, 1.0);
}

vec2 decodeMdiVertexUV(MdiVertex v) {
    return vec2(float(v.w & 0xFFFFu), float(v.w >> 16)) * (1.0f / float(TEXTURE_MAX_SCALE));
}

vec2 decodeMdiLightUV(MdiVertex v) {
    uvec2 light = uvec2(v.y >> 24, v.z >> 24) & uvec2(0xFFu);
    return vec2(light) / 256.0;
}

void swapMdiQuadInPlace(uint idxA, uint idxB) {
    uint baseA = idxA << 4;
    uint baseB = idxB << 4;
    for (uint w = 0u; w < 16u; w++) {
        uint tmp = mdiTerrain.words[baseA + w];
        mdiTerrain.words[baseA + w] = mdiTerrain.words[baseB + w];
        mdiTerrain.words[baseB + w] = tmp;
    }
}
#endif
