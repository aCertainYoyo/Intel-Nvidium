#version 460

#import <nvidium:mdi/mdi_scene.glsl>
layout(early_fragment_tests) in;

layout(location = 0) flat in uint v_visIndex;

#ifdef DEBUG
layout(location = 0) out vec4 colour;
void main() {
    uint uid = v_visIndex * 132471u + 123571u;
    colour = vec4(float((uid >> 0) & 7u) / 7.0, float((uid >> 3) & 7u) / 7.0, float((uid >> 6) & 7u) / 7.0, 1.0);
    mdiRegionVisibility.data[v_visIndex] = 1u;
}
#else
void main() {
    mdiRegionVisibility.data[v_visIndex] = 1u;
}
#endif
