#version 460
#define UNROLL_LOOP

#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
#extension GL_EXT_mesh_shader : require
#extension GL_EXT_fragment_shader_barycentric : require
#endif
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_shader_explicit_arithmetic_types_int8 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int16 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

layout(set = 0, binding = 1) uniform sampler2D tex_diffuse;
#ifndef OIT_ALPHA_ONLY
layout(binding = 2) uniform sampler2D tex_light;
#endif

#import <nvidium:occlusion/scene.glsl>
#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
#import <nvidium:terrain/vertex_format/vertex_format.glsl>
#endif
#import <minecraft:include/oit.glsl>

#ifdef RENDER_FOG
#define USE_FOG
#import <sodium:include/fog.glsl>
#endif

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
layout(location = 10) perprimitiveEXT flat in int PRIMITRASH;

Vertex V0;
Vertex Vp;
Vertex V2;

void computeOutputColour(inout vec3 color) {
    vec3 multiplier = gl_BaryCoordEXT.x * computeMultiplier(V0)
                    + gl_BaryCoordEXT.y * computeMultiplier(Vp)
                    + gl_BaryCoordEXT.z * computeMultiplier(V2);
    color *= multiplier;
}
#else
layout(location = 1) in Interpolants {
    #ifdef RENDER_FOG
    vec2 v_FragDistance;
    #endif
    vec2 uv;
    vec3 v_colour;
};
#endif

#ifdef RENDER_FOG
void applyFog(inout vec4 outColor, vec4 fogColor) {
#ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
    vec4 clip = (MVPInv * vec4((gl_FragCoord.xy / screenSize) - 1.0, gl_FragCoord.z, 1.0));
    vec3 pos = clip.xyz / clip.w;
    vec2 v_FragDistance = getFragDistance(pos);
#endif
    outColor = _linearFog(outColor, v_FragDistance, fogColor, environmentFog, renderFog, 1.0);
}
#endif

vec4 sampleNearest(vec2 sampleUv, vec2 du, vec2 dv, vec2 texelScreenSize) {
    vec2 uvTexelCoords = sampleUv / texelSize;
    vec2 texelCenter = round(uvTexelCoords) - 0.5f;
    vec2 texelOffset = uvTexelCoords - texelCenter;

    texelOffset = (texelOffset - 0.5f) * texelSize / texelScreenSize + 0.5f;
    texelOffset = clamp(texelOffset, 0.0f, 1.0f);

    vec2 uvCorrected = (texelCenter + texelOffset) * texelSize;
    return textureGrad(tex_diffuse, uvCorrected, du, dv);
}

vec4 sampleRGSS(vec2 sampleUv, vec2 du, vec2 dv, vec2 texelScreenSize) {
    float maxTexelSize = max(texelScreenSize.x, texelScreenSize.y);
    float minPixelSize = min(float(texelSize.x), float(texelSize.y));

    float transitionStart = minPixelSize * 1.0;
    float transitionEnd = minPixelSize * 2.0;
    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);

    float duLength = length(du);
    float dvLength = length(dv);
    float minDerivative = min(duLength, dvLength);
    float maxDerivative = max(duLength, dvLength);

    float effectiveDerivative = sqrt(minDerivative * maxDerivative);
    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize));

    const vec2 offsets[4] = vec2[](
        vec2(0.125, 0.375),
        vec2(-0.125, -0.375),
        vec2(0.375, -0.125),
        vec2(-0.375, 0.125)
    );

    vec4 rgssColor = vec4(0.0);
    for (int i = 0; i < 4; ++i) {
        vec2 offsetUV = sampleUv + offsets[i] * texelSize;
        rgssColor += textureLod(tex_diffuse, offsetUV, mipLevelExact);
    }
    rgssColor *= 0.25;

    vec4 nearestColor = sampleNearest(sampleUv, du, dv, texelScreenSize);
    return mix(nearestColor, rgssColor, blendFactor);
}

void main() {
    #ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
        uint quadId = uint(PRIMITRASH) >> 1;
        bool triangle0 = (uint(PRIMITRASH) & 1u) == 0u;
        uvec3 TRI_INDICIES = triangle0 ? uvec3(0, 1, 2) : uvec3(2, 3, 0);
        V0 = terrainData.data[(quadId << 2) + TRI_INDICIES.x];
        Vp = terrainData.data[(quadId << 2) + TRI_INDICIES.y];
        V2 = terrainData.data[(quadId << 2) + TRI_INDICIES.z];

        float HALF_SHIFT = (1.0f / TEXTURE_MAX_SCALE) / 2.0f;
        vec2 uv0 = decodeVertexUV(V0);
        vec2 uvp = decodeVertexUV(Vp);
        vec2 uv2 = decodeVertexUV(V2);
        vec2 uvr = gl_BaryCoordEXT.x * uv0 + gl_BaryCoordEXT.y * uvp + gl_BaryCoordEXT.z * uv2;
        vec2 sampleUv = clamp(uvr, min(min(uv0, uv2), uvp) + HALF_SHIFT, max(max(uv0, uv2), uvp) - HALF_SHIFT);

        vec2 du = dFdx(uvr);
        vec2 dv = dFdy(uvr);
    #else
        vec2 sampleUv = uv;
        vec2 du = dFdx(uv);
        vec2 dv = dFdy(uv);
    #endif

    vec2 texelScreenSize = sqrt(du * du + dv * dv);
    vec4 color = useRGSS() ? sampleRGSS(sampleUv, du, dv, texelScreenSize) : sampleNearest(sampleUv, du, dv, texelScreenSize);

    #ifdef USE_NV_FRAGMENT_SHADER_BARYCENTRIC
        computeOutputColour(color.rgb);
    #else
        color.rgb *= v_colour;
    #endif

    #ifdef ALPHA_CUTOUT
        if (color.a < ALPHA_CUTOUT) {
            discard;
        }
    #endif

    #ifdef OIT_ALPHA_ONLY
        executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
        #ifdef OIT_ACCUMULATE
            color = sampleColorForAccumulation(color);
            vec4 fogColor = vec4(fogColour.rgb * color.a, fogColour.a);
        #else
            vec4 fogColor = fogColour;
        #endif

        #ifdef RENDER_FOG
            applyFog(color, fogColor);
        #endif

        fragColor = color;
    #endif
}
