#version 460
#define UNROLL_LOOP

#extension GL_EXT_mesh_shader : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_shader_explicit_arithmetic_types_int8 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int16 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

#import <nvidium:occlusion/scene.glsl>

layout(local_size_x = 1) in;

struct Task {
    uint _visOutBase;
    uint _offset;
    mat4 regionTransform;
    ivec3 chunkShift;
};
taskPayloadSharedEXT Task task;

void main() {
    if (regionVisibility.data[gl_WorkGroupID.x] == uint8_t(0)) {
        EmitMeshTasksEXT(0, 0, 0);
        return;
    }

    #ifdef STATISTICS_REGIONS
        atomicAdd(statistics_buffer.data[0], 1);
    #endif

    uint offset = uint(regionIndicies.data[gl_WorkGroupID.x]);
    Region data = regionData.data[offset];
    uint count = uint(unpackRegionCount(data) + 1);

    task._visOutBase = offset << 8;
    task._offset = offset << 8;
    task.regionTransform = getRegionTransformation(data);
    task.chunkShift = (-chunkPosition.xyz) - unpackOriginOffsetId(unpackRegionTransformId(data));

    EmitMeshTasksEXT(count, 1, 1);
}
