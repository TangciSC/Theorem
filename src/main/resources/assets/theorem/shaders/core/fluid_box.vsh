#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

// Built-in preset basin geometry (POOL stone boxes).
// Position = camera-relative world xyz, w = per-vertex ambient-occlusion shade.
// Normal   = world-space face normal, w = floor flag (1 for the POOL bottom
//            slab box#0, whose upward face is the submerged pool floor).
layout(location = 0) in vec4 Position;
layout(location = 1) in vec4 Normal;

layout(location = 0) out vec3 RelPos;
layout(location = 1) out vec3 WorldNormal;
layout(location = 2) out float Shade;
layout(location = 3) flat out float FloorFlag;

void main() {
    RelPos = Position.xyz;
    WorldNormal = Normal.xyz;
    Shade = Position.w;
    FloorFlag = Normal.w;
    gl_Position = ViewProj * vec4(Position.xyz, 1.0);
}
