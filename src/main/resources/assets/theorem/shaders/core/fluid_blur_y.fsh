#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

uniform sampler2D FluidBlurInput;    // half-res horizontal pass output
uniform sampler2D FluidDepth;        // full-res raw RGBA16F depth mask (silhouette test)

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// Half-resolution vertical pass of the bilateral filter. Output rows are sampled
// in half-res texels (2 full-res pixels apart); the Gaussian sigma and depth
// falloff are still expressed in full-res pixels so the kernel shape matches the
// horizontal pass. The raw full-res depth is checked at both full-res sub-rows of
// each neighbour to keep silhouettes crisp.
void main() {
    vec2 uv = clamp(texCoord, vec2(0.0), vec2(1.0));
    vec4 c0 = texture(FluidBlurInput, uv);
    float k0 = c0.r;
    if (!(k0 > 0.0)) {
        fragColor = vec4(0.0);
        return;
    }
    float dist0 = 1.0 / max(k0, 1.0e-6);
    vec2 texel = ScreenInfo.zw;              // full-res texel size
    float tanHalf = max(CamUp.w, 1.0e-3);
    float pxPerM = 0.5 * ScreenInfo.y / (tanHalf * max(dist0, 0.05));
    int radiusFull = clamp(int(FluidParams0.w * pxPerM), 1, 24);
    float sigma = max(float(radiusFull) * 0.5, 0.5);
    float falloff = max(FluidParams1.x, 1.0e-3);
    int radiusHalf = max(1, radiusFull / 2);

    vec4 sum = vec4(0.0);
    float wsum = 0.0;
    for (int j = -radiusHalf; j <= radiusHalf; j++) {
        float fj = float(j);
        vec2 u = clamp(uv + vec2(0.0, 2.0 * texel.y * fj), vec2(0.0), vec2(1.0));

        // Raw full-res depth of both sub-rows represented by this half-res row.
        float knA = texture(FluidDepth, clamp(u + vec2(0.0, -0.5 * texel.y), vec2(0.0), vec2(1.0))).r;
        float knB = texture(FluidDepth, clamp(u + vec2(0.0, 0.5 * texel.y), vec2(0.0), vec2(1.0))).r;
        if (!(max(knA, knB) > 0.0)) {
            continue;
        }
        vec4 prev = texture(FluidBlurInput, u);
        if (!(prev.r > 0.0)) {
            continue;
        }
        float dn = 1.0 / max(prev.r, 1.0e-6);
        float dz = (dn - dist0) / falloff;
        float dpx = 2.0 * fj;                // distance in full-res pixels
        float w = exp(-(dpx * dpx) / (2.0 * sigma * sigma)) * exp(-dz * dz);
        sum += vec4(dn, max(prev.g, 0.0), max(prev.b, 0.0), 0.0) * w;
        wsum += w;
    }
    if (!(wsum > 1.0e-6)) {
        fragColor = vec4(0.0);
        return;
    }
    float inv = 1.0 / wsum;
    float avgDist = max(sum.x * inv, 1.0e-3);
    fragColor = vec4(1.0 / avgDist, sum.y * inv, sum.z * inv, 0.0);
}
