#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

layout(location = 0) in vec3 ViewPos;
layout(location = 1) flat in vec3 Center;
layout(location = 2) flat in float Foam;

layout(location = 0) out vec4 fragColor;

// Additive fluid thickness: R = chord length of the sphere along the view ray
// (blocks), G = chord * foam. The spheres are the same as the depth pass, so
// the sum approximates how much fluid light travels through (SSFR "thickness").
void main() {
    float r = FluidParams0.x;
    vec3 rd = normalize(ViewPos);
    float b = dot(rd, Center);
    float rr = dot(Center, Center);
    float disc = b * b - rr + r * r;
    if (disc <= 0.0) {
        discard;
    }
    float s = sqrt(disc);
    if (b - s <= 0.0) {
        discard;
    }
    float chord = 2.0 * s;
    float foam = clamp(Foam, 0.0, 1.0);
    fragColor = vec4(chord, chord * foam, 0.0, 0.0);
}
