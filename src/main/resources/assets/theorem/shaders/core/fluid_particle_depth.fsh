#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

layout(location = 0) in vec3 ViewPos;
layout(location = 1) flat in vec3 Center;
layout(location = 2) flat in float Foam;

layout(location = 0) out vec4 fragColor;

// Analytic ray/sphere intersection against the emissive particle sphere.
// Output R = 1 / forwardDistance so MAX blending keeps the nearest surface.
// (1/d is uniformly precise in half-float; linear d would bunch up at the far
// end. Empty pixels stay 0.0.)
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
    float t = b - s;
    if (t <= 0.0) {
        discard;
    }
    float fwd = rd.z * t;
    if (!(fwd > 0.0)) {
        discard;
    }
    float key = 1.0 / max(fwd, 0.01);
    fragColor = vec4(key, 0.0, 0.0, 0.0);
}
