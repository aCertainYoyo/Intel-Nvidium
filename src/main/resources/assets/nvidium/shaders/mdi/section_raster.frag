#version 460

#import <nvidium:mdi/mdi_scene.glsl>
layout(early_fragment_tests) in;

layout(location = 0) flat in uint v_sectionId;
layout(location = 1) flat in uint v_payload;

#ifdef DEBUG
layout(location = 0) out vec4 colour;
void main() {
    uint uid = bitfieldReverse(v_sectionId * 132471u + 123571u);
    colour = vec4(float((uid >> 0) & 7u) / 7.0, float((uid >> 3) & 7u) / 7.0, float((uid >> 6) & 7u) / 7.0, 1.0);
    mdiSectionVisibility.data[v_sectionId] = v_payload;
}
#else
void main() {
    mdiSectionVisibility.data[v_sectionId] = v_payload;
}
#endif
