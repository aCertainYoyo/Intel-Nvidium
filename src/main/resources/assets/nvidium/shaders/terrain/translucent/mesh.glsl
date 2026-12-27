#version 460

#extension GL_EXT_mesh_shader : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_shader_explicit_arithmetic_types_int8 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int16 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

layout(binding = 2) uniform sampler2D tex_light;

#import <nvidium:occlusion/scene.glsl>
#import <nvidium:terrain/vertex_format/vertex_format.glsl>

#ifdef RENDER_FOG
#import <sodium:include/fog.glsl>
#endif

#ifdef TRANSLUCENCY_SORTING_QUADS
vec3 depthPos = vec3(0.0);
shared float depthBuffers[32];
#endif

layout(local_size_x = 32) in;
layout(triangles, max_vertices = 128, max_primitives = 64) out;

#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
layout(location = 10) perprimitiveEXT flat out int PRIMITRASH[];
#else
layout(location = 1) out Interpolants {
#ifdef RENDER_FOG
    vec2 v_FragDistance;
#endif
    vec2 uv;
    vec3 v_colour;
} OUT[];
#endif

struct Task {
    vec4 originAndBaseData;
    uint quadCount;
    #ifdef TRANSLUCENCY_SORTING_QUADS
    uint jiggle;
    #endif
    int translucencyIndex;
};

taskPayloadSharedEXT Task task;

void emitQuadIndicies() {
    uint vertexBase = gl_LocalInvocationID.x << 2;
    gl_PrimitiveTriangleIndicesEXT[gl_LocalInvocationID.x * 2u] = uvec3(vertexBase + 0u, vertexBase + 1u, vertexBase + 2u);
    gl_PrimitiveTriangleIndicesEXT[gl_LocalInvocationID.x * 2u + 1u] = uvec3(vertexBase + 2u, vertexBase + 3u, vertexBase + 0u);
}

void emitVertex(uint vertexBaseId, uint innerId) {
    Vertex V = terrainData.data[vertexBaseId + innerId];
    uint outId = (gl_LocalInvocationID.x << 2) + innerId;
    vec3 pos = decodeVertexPosition(V) + task.originAndBaseData.xyz;
    gl_MeshVerticesEXT[outId].gl_Position = MVP * vec4(pos, 1.0);

#ifndef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
    #ifdef RENDER_FOG
    OUT[outId].v_FragDistance = getFragDistance(pos + subchunkOffset.xyz);
    #endif

    OUT[outId].uv = decodeVertexUV(V);

    vec4 tint = decodeVertexColour(V);
    tint *= sampleLight(decodeLightUV(V));
    tint *= tint.w;
    OUT[outId].v_colour = tint.rgb;
#endif
}

#ifdef TRANSLUCENCY_SORTING_QUADS
void computeDepth(uint vertexBaseId) {
    for (uint innerId = 0; innerId < 4u; innerId++) {
        Vertex V = terrainData.data[vertexBaseId + innerId];
        vec3 pos = decodeVertexPosition(V) + task.originAndBaseData.xyz;
        vec3 exactPos = pos + subchunkOffset.xyz;
        depthPos += exactPos;
    }
}

void swapQuads(uint idxA, uint idxB) {
    if (idxA == idxB) {
        return;
    }

    Vertex A0 = terrainData.data[(idxA << 2) + 0u];
    Vertex A1 = terrainData.data[(idxA << 2) + 1u];
    Vertex A2 = terrainData.data[(idxA << 2) + 2u];
    Vertex A3 = terrainData.data[(idxA << 2) + 3u];
    Vertex B0 = terrainData.data[(idxB << 2) + 0u];
    Vertex B1 = terrainData.data[(idxB << 2) + 1u];
    Vertex B2 = terrainData.data[(idxB << 2) + 2u];
    Vertex B3 = terrainData.data[(idxB << 2) + 3u];

    terrainData.data[(idxA << 2) + 0u] = B0;
    terrainData.data[(idxA << 2) + 1u] = B1;
    terrainData.data[(idxA << 2) + 2u] = B2;
    terrainData.data[(idxA << 2) + 3u] = B3;
    terrainData.data[(idxB << 2) + 0u] = A0;
    terrainData.data[(idxB << 2) + 1u] = A1;
    terrainData.data[(idxB << 2) + 2u] = A2;
    terrainData.data[(idxB << 2) + 3u] = A3;
}
#endif

void main() {
    uint wgQuadStart = gl_WorkGroupID.x << 5;
    uint validQuads = (task.quadCount > wgQuadStart) ? min(task.quadCount - wgQuadStart, 32u) : 0u;
    uint currentPrimCount = validQuads << 1;
    SetMeshOutputsEXT(currentPrimCount << 1, currentPrimCount);

    bool isValidLane = gl_GlobalInvocationID.x < task.quadCount;
    uint id = 0u;

    if (isValidLane) {
        emitQuadIndicies();
        #ifdef TRANSLUCENCY_SORTING_SODIUM
        if (task.translucencyIndex == -1) {
            id = (floatBitsToUint(task.originAndBaseData.w) + gl_GlobalInvocationID.x) << 2;
        } else {
            id = (floatBitsToUint(task.originAndBaseData.w) + translucencyIndexData.data[uint(task.translucencyIndex) + gl_GlobalInvocationID.x]) << 2;
        }
        #else
        id = (floatBitsToUint(task.originAndBaseData.w) + gl_GlobalInvocationID.x) << 2;
        #endif
    }

    #ifdef TRANSLUCENCY_SORTING_QUADS
    // Keep ALL threads in uniform control flow across barriers to prevent Intel EU thread deadlocks
    if (isValidLane && gl_GlobalInvocationID.x >= task.jiggle) {
        computeDepth(id);
        depthBuffers[gl_LocalInvocationID.x] = dot(depthPos, depthPos) * ((1.0f / 4.0f) * (1.0f / 4.0f));
    } else {
        depthBuffers[gl_LocalInvocationID.x] = -99999999.0f;
    }

    groupMemoryBarrier();
    memoryBarrier();
    barrier();

    if (gl_LocalInvocationID.x < 16u) {
        uint baseQuadPtr = floatBitsToUint(task.originAndBaseData.w) + wgQuadStart;
        uint idA = gl_LocalInvocationID.x << 1;
        uint idB = idA + 1u;
        float a = depthBuffers[idA];
        float b = depthBuffers[idB];

        if (a > 0.0001f && b > 0.0001f && a < b) {
            swapQuads(idA + baseQuadPtr, idB + baseQuadPtr);
        }
    }

    groupMemoryBarrier();
    memoryBarrier();
    barrier();

    if (!isValidLane) {
        return;
    }

    if (gl_GlobalInvocationID.x < task.jiggle) {
        uint outBase = gl_LocalInvocationID.x << 2;
        gl_MeshVerticesEXT[outBase + 0u].gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
        gl_MeshVerticesEXT[outBase + 1u].gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
        gl_MeshVerticesEXT[outBase + 2u].gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
        gl_MeshVerticesEXT[outBase + 3u].gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
    } else {
        emitVertex(id, 0u);
        emitVertex(id, 1u);
        emitVertex(id, 2u);
        emitVertex(id, 3u);
    }
    #else
    if (!isValidLane) {
        return;
    }
    emitVertex(id, 0u);
    emitVertex(id, 1u);
    emitVertex(id, 2u);
    emitVertex(id, 3u);
    #endif

    #ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
    PRIMITRASH[(gl_LocalInvocationID.x << 1)] = int((id >> 2) << 1) | 0;
    PRIMITRASH[(gl_LocalInvocationID.x << 1) | 1u] = int((id >> 2) << 1) | 1;
    #endif
}
