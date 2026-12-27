#version 460

layout(set = 0, binding = 1) uniform sampler2D tex_diffuse;
#ifndef OIT_ALPHA_ONLY
layout(set = 0, binding = 2) uniform sampler2D tex_light;
#endif

#import <nvidium:mdi/mdi_scene.glsl>
#import <minecraft:include/oit.glsl>

#ifdef RENDER_FOG
#define USE_FOG
#import <sodium:include/fog.glsl>
#endif

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

layout(location = 1) in Interpolants {
    #ifdef RENDER_FOG
    vec2 v_FragDistance;
    #endif
    vec2 uv;
    vec3 v_colour;
};

#ifdef RENDER_FOG
void applyFog(inout vec4 outColor, vec4 fogColor) {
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
    vec2 du = dFdx(uv);
    vec2 dv = dFdy(uv);
    vec2 texelScreenSize = sqrt(du * du + dv * dv);
    vec4 color = useRGSS() ? sampleRGSS(uv, du, dv, texelScreenSize) : sampleNearest(uv, du, dv, texelScreenSize);
    color.rgb *= v_colour;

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
