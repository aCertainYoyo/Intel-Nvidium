#version 460
#define UNROLL_LOOP

#extension GL_EXT_mesh_shader : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_shader_explicit_arithmetic_types_int8 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int16 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

#import <nvidium:occlusion/scene.glsl>
layout(early_fragment_tests) in;

layout(location = 3) perprimitiveEXT flat in int PRIMITRASH;

#ifdef DEBUG
layout(location = 0) out vec4 colour;
void main() {
    uint uid = bitfieldReverse(uint(PRIMITRASH) * 132471u + 123571u);
    colour = vec4(float((uid >> 0) & 7u) / 7.0, float((uid >> 3) & 7u) / 7.0, float((uid >> 6) & 7u) / 7.0, 1.0);
    sectionVisibility.data[PRIMITRASH >> 8] = uint8_t(PRIMITRASH);
}
#else
void main() {
    sectionVisibility.data[PRIMITRASH >> 8] = uint8_t(PRIMITRASH);
}
#endif
