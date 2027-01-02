#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

layout(location = 0) in vec2 Corner;
layout(location = 1) flat in vec3 CenterRel;
layout(location = 2) flat in float SpraySize;

layout(location = 0) out vec4 fragColor;

// Soft cool-white spray droplet / mist, additive (ONE, ONE) into the main RGBA8
// colour target. Output is premultiplied; alpha output stays 0 so the main
// target's alpha channel is untouched by the additive blend.
void main() {
    float r2 = dot(Corner, Corner);
    if (r2 >= 1.0) {
        discard;
    }
    float r = sqrt(r2);

    // Wide faint mist halo + compact bright droplet core.
    float halo = pow(1.0 - r, 2.6);
    float core = pow(max(0.0, 1.0 - r * 1.9), 3.0);

    // Small cool-white highlight offset toward the upper-left of the droplet.
    vec2 hp = Corner - vec2(-0.20, 0.24);
    float glint = exp(-dot(hp, hp) * 26.0) * core;

    float day = clamp(SkyZenith.w, 0.0, 1.0);
    float sunN = clamp(SunDir.w * (1.0 / 2.4), 0.0, 1.0);
    float light = mix(0.38, 1.0, day) * (0.72 + 0.28 * sunN);

    vec3 cool = vec3(0.80, 0.93, 1.00);
    vec3 col = cool * (0.68 * halo + 0.46 * core) * light;
    col += vec3(1.0, 0.99, 0.97) * (glint * 0.58 * light);

    float alpha = clamp(halo * 0.68 + core * 0.32, 0.0, 1.0) * mix(0.55, 1.0, day);
    fragColor = vec4(col * alpha, 0.0);
}
