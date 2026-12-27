#version 460
#define UNROLL_LOOP

#extension GL_EXT_mesh_shader : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_shader_explicit_arithmetic_types_int8 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int16 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

#ifdef CULL_DEGENERATE_TRIANGLES
#extension GL_KHR_shader_subgroup_shuffle : require
#endif

layout(binding = 2) uniform sampler2D tex_light;

#import <nvidium:occlusion/scene.glsl>
#import <nvidium:terrain/vertex_format/vertex_format.glsl>

#ifdef RENDER_FOG
#import <sodium:include/fog.glsl>
#endif

// Fixed 32-lane workgroup (16 quads) with cross-subgroup SLM prefix sum so SIMD8, SIMD16, and SIMD32 on Intel Xe all behave identically
layout (local_size_x = 32) in;
layout (triangles, max_vertices = 64, max_primitives = 32) out;

#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
layout(location = 10) perprimitiveEXT flat out int PRIMITRASH[];
#else
layout (location = 1) out Interpolants {
    #ifdef RENDER_FOG
    vec2 v_FragDistance;
    #endif
    vec2 uv;
    vec3 v_colour;
} OUT[];
#endif

struct Task {
    uvec4 binStarts;
    uvec4 binOffsets;

    vec3 origin;
    uint quadCount;
    uint transformationId;
};

taskPayloadSharedEXT Task task;

shared uint wgTriPrefix[32];

uint getOffset() {
    uint gii = gl_GlobalInvocationID.x >> 1;
    bvec4 le = lessThan(uvec4(gii), task.binStarts);
    uint retval = task.binOffsets.w;
    if (le.y) {
        retval = task.binOffsets.x;
    } else if (le.z) {
        retval = task.binOffsets.y;
    } else if (le.w) {
        retval = task.binOffsets.z;
    }
    return retval + gii;
}

vec4 transformVertex(Vertex V) {
    mat4 transformMat = transformationArray.data[task.transformationId];
    vec3 pos = decodeVertexPosition(V) + task.origin;
    return MVP * (transformMat * vec4(pos, 1.0));
}

Vertex Vc;
vec4 pVc;
Vertex V;
vec4 pV;

void putVertex(uint id, Vertex V) {
#ifndef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
    #ifdef RENDER_FOG
    vec3 pos = decodeVertexPosition(V) + task.origin;
    vec3 exactPos = pos + subchunkOffset.xyz;
    OUT[id].v_FragDistance = getFragDistance(exactPos);
    #endif

    OUT[id].uv = decodeVertexUV(V);
    OUT[id].v_colour = computeMultiplier(V);
#endif
}

void main() {
    uint quadId = 0xFFFFFFFFu;
    bool draw = false;
    bool peerDraw = false;
    bool triangle1 = false;

    if (task.quadCount > (gl_GlobalInvocationID.x >> 1)) {
        quadId = getOffset();

        if (quadId != 0xFFFFFFFFu) {
            triangle1 = (gl_LocalInvocationIndex & 1u) == 1u;

            Vc = terrainData.data[(quadId << 2) + (triangle1 ? 2u : 0u)];
            V = terrainData.data[(quadId << 2) + (triangle1 ? 3u : 1u)];

            pVc = transformVertex(Vc);
            pV = transformVertex(V);

            draw = true;
            peerDraw = true;

    #ifdef CULL_DEGENERATE_TRIANGLES
            {
                vec2 ssmin = ((pVc.xy / pVc.w) + 1.0) * screenSize;
                vec2 ssmax = ssmin;

                // Adjacent even/odd pair always resides within the same SIMD8 / SIMD16 / SIMD32 Intel subgroup
                vec2 pVc2 = subgroupShuffleXor(ssmin, 1u);
                ssmin = min(ssmin, pVc2);
                ssmax = max(ssmax, pVc2);

                vec2 point = ((pV.xy / pV.w) + 1.0) * screenSize;
                vec2 tmin = min(ssmin, point);
                vec2 tmax = max(ssmax, point);

                float degenBias = 0.01f;
                draw = all(notEqual(round(tmin - degenBias), round(tmax + degenBias)));
                peerDraw = subgroupShuffleXor(draw, 1u);
            }
    #endif
        }
    }

    // Workgroup-wide prefix sum in SLM (uniform control flow, safe across SIMD8/16/32)
    uint lane = gl_LocalInvocationIndex;
    uint myDraw = uint(draw);
    wgTriPrefix[lane] = myDraw;
    barrier();

    uint addend = (lane >= 1u) ? wgTriPrefix[lane - 1u] : 0u;
    barrier();
    wgTriPrefix[lane] += addend;
    barrier();

    addend = (lane >= 2u) ? wgTriPrefix[lane - 2u] : 0u;
    barrier();
    wgTriPrefix[lane] += addend;
    barrier();

    addend = (lane >= 4u) ? wgTriPrefix[lane - 4u] : 0u;
    barrier();
    wgTriPrefix[lane] += addend;
    barrier();

    addend = (lane >= 8u) ? wgTriPrefix[lane - 8u] : 0u;
    barrier();
    wgTriPrefix[lane] += addend;
    barrier();

    addend = (lane >= 16u) ? wgTriPrefix[lane - 16u] : 0u;
    barrier();
    wgTriPrefix[lane] += addend;
    barrier();

    uint triCount = wgTriPrefix[31];
    uint triId = wgTriPrefix[lane] - myDraw;

    SetMeshOutputsEXT(triCount == 0u ? 0u : 64u, triCount);

    #ifdef STATISTICS_CULL
    if (lane == 0u && triCount < 32u) {
        uint validInputs = min((task.quadCount << 1) - (gl_WorkGroupID.x << 5), 32u);
        if (validInputs > triCount) {
            atomicAdd(statistics_buffer.data[5], validInputs - triCount);
        }
    }
    #endif

    if (!(draw || peerDraw)) {
        return;
    }

    uint qId = (lane & ~1u) * 2u;
    gl_MeshVerticesEXT[qId + uint(triangle1)].gl_Position = pVc;
    putVertex(qId + uint(triangle1), Vc);

    if (draw) {
        uint uId = qId + uint(triangle1) + 2u;
        gl_MeshVerticesEXT[uId].gl_Position = pV;
        putVertex(uId, V);

        gl_PrimitiveTriangleIndicesEXT[triId] = uvec3(qId + uint(triangle1), uId, qId + uint(!triangle1));
        #ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
        PRIMITRASH[triId] = int(quadId << 1) | int(triangle1);
        #endif
    }
}
