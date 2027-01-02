#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

uniform sampler2D FluidThickInput;   // full-res RGBA16F: (chord, chord*foam)
uniform sampler2D FluidDepth;        // full-res RGBA16F: R = 1 / forwardDistance

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// Half-resolution horizontal pass of the depth-aware bilateral filter.
// Each output pixel centre covers a 2x2 block of full-res texels. Both full-res
// rows (above and below the output centre) are filtered independently with their
// own depth-adaptive radius and merged into one sample, so no row is skipped and
// there is no checkerboard / missed-particle artefact. Offsets and radii stay in
// full-resolution pixels (ScreenInfo.zw is the full-res texel size).
// Output: (1/avgDistance, avgThickness, avgFoam, 0).
void main() {
    vec2 uv = clamp(texCoord, vec2(0.0), vec2(1.0));
    vec2 texel = ScreenInfo.zw;
    float falloff = max(FluidParams1.x, 1.0e-3);
    float tanHalf = max(CamUp.w, 1.0e-3);

    vec4 sum = vec4(0.0);
    float wsum = 0.0;

    for (int row = 0; row < 2; row++) {
        float yOff = (row == 0) ? -0.5 : 0.5;
        float y = clamp(uv.y + yOff * texel.y, 0.0, 1.0);
        vec2 cuv = vec2(uv.x, y);
        float k0 = texture(FluidDepth, cuv).r;
        if (!(k0 > 0.0)) {
            continue;
        }
        float dist0 = 1.0 / max(k0, 1.0e-6);
        float pxPerM = 0.5 * ScreenInfo.y / (tanHalf * max(dist0, 0.05));
        int radius = clamp(int(FluidParams0.w * pxPerM), 1, 24);
        float sigma = max(float(radius) * 0.5, 0.5);

        for (int i = -radius; i <= radius; i++) {
            float fi = float(i);
            vec2 u = clamp(vec2(uv.x + fi * texel.x, y), vec2(0.0), vec2(1.0));
            float kn = texture(FluidDepth, u).r;
            if (!(kn > 0.0)) {
                continue;
            }
            float dn = 1.0 / max(kn, 1.0e-6);
            float dz = (dn - dist0) / falloff;
            float w = exp(-fi * fi / (2.0 * sigma * sigma)) * exp(-dz * dz);
            vec4 thick = texture(FluidThickInput, u);
            sum += vec4(dn, max(thick.r, 0.0), max(thick.g, 0.0), 0.0) * w;
            wsum += w;
        }
    }
    if (!(wsum > 1.0e-6)) {
        fragColor = vec4(0.0);
        return;
    }
    float inv = 1.0 / wsum;
    float avgDist = max(sum.x * inv, 1.0e-3);
    fragColor = vec4(1.0 / avgDist, sum.y * inv, sum.z * inv, 0.0);
}
