#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

// Position = camera-relative world xyz (world - camera), w = foam (0..1).
// Each particle is emitted as 6 consecutive vertices (two triangles); the
// billboard corner is derived from gl_VertexIndex so the slim vertex buffer
// needs only the single 16-byte Position attribute.
layout(location = 0) in vec4 Position;

layout(location = 0) out vec3 ViewPos;   // camera space: x=right, y=up, z=forward
layout(location = 1) flat out vec3 Center;
layout(location = 2) flat out float Foam;

void main() {
    int vi = gl_VertexIndex % 6;
    vec2 corner = vec2(
        (vi == 1 || vi == 3 || vi == 4) ? 1.0 : -1.0,
        (vi == 2 || vi == 4 || vi == 5) ? 1.0 : -1.0);
    vec3 rel = Position.xyz;
    vec3 c = vec3(dot(rel, CamRight.xyz), dot(rel, CamUp.xyz), dot(rel, CamForward.xyz));
    float r = FluidParams0.x;
    // Billboard is slightly larger than the sphere so the ray/sphere
    // intersection in the fragment shader never gets clipped by the quad.
    vec3 p = c + vec3(corner * (r * 1.45), 0.0);
    vec3 worldRel = CamRight.xyz * p.x + CamUp.xyz * p.y + CamForward.xyz * p.z;
    gl_Position = ViewProj * vec4(worldRel, 1.0);
    ViewPos = p;
    Center = c;
    Foam = Position.w;
}
