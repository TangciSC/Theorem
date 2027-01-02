#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

// Water spray / mist droplet billboard.
// Position = camera-relative world xyz, w = world-space radius of the droplet.
// Each droplet is emitted as 6 consecutive vertices; the quad corner comes from
// gl_VertexIndex so only the 16-byte Position attribute is stored.
layout(location = 0) in vec4 Position;

layout(location = 0) out vec2 Corner;
layout(location = 1) flat out vec3 CenterRel;
layout(location = 2) flat out float SpraySize;

void main() {
    int vi = gl_VertexIndex % 6;
    vec2 corner = vec2(
        (vi == 1 || vi == 3 || vi == 4) ? 1.0 : -1.0,
        (vi == 2 || vi == 4 || vi == 5) ? 1.0 : -1.0);
    vec3 rel = Position.xyz;
    float size = max(Position.w, 0.0);
    float ext = size * 2.1;   // billboard half-extent (soft halo around the droplet)
    vec3 worldRel = rel + CamRight.xyz * (corner.x * ext) + CamUp.xyz * (corner.y * ext);
    gl_Position = ViewProj * vec4(worldRel, 1.0);
    Corner = corner;
    CenterRel = rel;
    SpraySize = size;
}
