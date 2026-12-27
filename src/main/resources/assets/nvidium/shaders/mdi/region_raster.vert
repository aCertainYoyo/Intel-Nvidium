#version 460

#import <nvidium:mdi/mdi_scene.glsl>

#define ADD_SIZE (0.1f / 16.0f)

layout(location = 0) flat out uint v_visIndex;

void main() {
    uint visIndex = uint(gl_InstanceIndex);
    v_visIndex = visIndex;

    uint regionId = mdiRegionIndices.data[visIndex];
    uvec4 data = mdiRegionData.data[regionId];

    if (regionIsEmpty(data)) {
        if (gl_VertexIndex == 0) {
            mdiRegionVisibility.data[visIndex] = 0u;
        }
        gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
        return;
    }

    ivec3 pos = unpackRegionPosition32(data);
    pos -= chunkPosition.xyz;
    pos -= unpackOriginOffsetId32(unpackRegionTransformId32(data));
    ivec3 size = unpackRegionSize32(data);

    vec3 start = vec3(pos) - ADD_SIZE;
    vec3 end = start + 1.0f + vec3(size) + (ADD_SIZE * 2.0f);

    uint c = uint(gl_VertexIndex) & 7u;
    vec3 corner = vec3(
        ((c & 1u) == 0u) ? start.x : end.x,
        ((c & 4u) == 0u) ? start.y : end.y,
        ((c & 2u) == 0u) ? start.z : end.z
    ) * 16.0f;

    gl_Position = MVP * (getRegionTransformation32(data) * vec4(corner, 1.0));

    if (gl_VertexIndex == 0) {
        bool cameraInRegion = all(lessThan(start * 16.0f + subchunkOffset.xyz, vec3(ADD_SIZE * 16.0f)))
                           && all(lessThan(vec3(-ADD_SIZE * 16.0f), end * 16.0f + subchunkOffset.xyz));
        mdiRegionVisibility.data[visIndex] = cameraInRegion ? 1u : 0u;
    }
}
