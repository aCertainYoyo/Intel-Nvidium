#version 460

layout(set = 0, binding = 2) uniform sampler2D tex_light;

#import <nvidium:mdi/mdi_scene.glsl>
#import <nvidium:mdi/mdi_vertex_format.glsl>

#ifdef RENDER_FOG
#import <sodium:include/fog.glsl>
#endif

layout(location = 1) out Interpolants {
    #ifdef RENDER_FOG
    vec2 v_FragDistance;
    #endif
    vec2 uv;
    vec3 v_colour;
} OUT;

vec4 sampleMdiLight(vec2 uv) {
    #ifdef OIT_ALPHA_ONLY
    return vec4(1.0);
    #else
    return vec4(texture(tex_light, uv).rgb, 1.0);
    #endif
}

void main() {
    uint meshletIdx = uint(gl_InstanceIndex);
    uvec4 d0 = mdiMeshlets.data[meshletIdx * 2u];
    uvec4 d1 = mdiMeshlets.data[meshletIdx * 2u + 1u];

    uint quadBase = d0.x;
    uint quadCount = d0.y;
    uint transformId = d0.z;
    uint modeAndTransIdx = d0.w;
    vec3 origin = uintBitsToFloat(d1.xyz);

    uint localVert = uint(gl_VertexIndex);
    uint quadInMeshlet = localVert >> 2;
    uint corner = localVert & 3u;

    if (quadInMeshlet >= quadCount) {
        gl_Position = vec4(2.0, 2.0, 2.0, 0.0);
        #ifdef RENDER_FOG
        OUT.v_FragDistance = vec2(0.0);
        #endif
        OUT.uv = vec2(0.0);
        OUT.v_colour = vec3(0.0);
        return;
    }

    uint quadId;
    if ((modeAndTransIdx & 0x80000000u) != 0u) {
        uint transOffset = (modeAndTransIdx & 0x7FFFFFFFu) + quadInMeshlet;
        quadId = quadBase + mdiTerrain.words[transOffset];
    } else {
        quadId = quadBase + quadInMeshlet;
    }

    MdiVertex V = loadMdiVertex((quadId << 2) + corner);
    vec3 localPos = decodeMdiVertexPosition(V) + origin;
    mat4 transformMat = mdiTransforms.data[transformId];
    vec4 transformed = transformMat * vec4(localPos, 1.0);

    gl_Position = MVP * transformed;

    #ifdef RENDER_FOG
    OUT.v_FragDistance = getFragDistance(transformed.xyz + subchunkOffset.xyz);
    #endif

    OUT.uv = decodeMdiVertexUV(V);
    vec4 tint = decodeMdiVertexColour(V) * sampleMdiLight(decodeMdiLightUV(V));
    OUT.v_colour = tint.rgb * tint.a;
}
