#version 460

#import <nvidium:mdi/mdi_scene.glsl>

#define ADD_SIZE (0.1f)

layout(location = 0) flat out uint v_sectionId;
layout(location = 1) flat out uint v_payload;

void main() {
    uvec2 item = mdiSectionWorklist.data[gl_InstanceIndex];
    uint sectionId = item.x;
    v_sectionId = sectionId;
    v_payload = item.y;

    ivec4 header = mdiSectionData.data[sectionId].header;
    uvec4 regData = mdiRegionData.data[sectionId >> 8];
    uint transformId = unpackRegionTransformId32(regData);
    ivec3 chunkShift = (-chunkPosition.xyz) - unpackOriginOffsetId32(transformId);

    vec3 mins = vec3(header.xyz & 0xF) - ADD_SIZE;
    vec3 maxs = mins + vec3((header.xyz >> 4) & 0xF) + 1.0f + (ADD_SIZE * 2.0f);
    ivec3 chunk = ivec3(header.xyz) >> 8;
    chunk.y &= 0x1ff;
    chunk.y <<= 32 - 9;
    chunk.y >>= 32 - 9;

    vec3 corner = vec3((chunk + chunkShift) << 4);
    uint c = uint(gl_VertexIndex) & 7u;
    corner += vec3(
        ((c & 1u) == 0u) ? mins.x : maxs.x,
        ((c & 4u) == 0u) ? mins.y : maxs.y,
        ((c & 2u) == 0u) ? mins.z : maxs.z
    );

    gl_Position = MVP * (mdiTransforms.data[transformId] * vec4(corner, 1.0));
}
