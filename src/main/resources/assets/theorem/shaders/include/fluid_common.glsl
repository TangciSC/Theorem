#ifndef THEOREM_FLUID_COMMON_GLSL
#define THEOREM_FLUID_COMMON_GLSL

// ---------------------------------------------------------------------------
// Theorem fluid renderer: shared UBO layout + helpers.
//
// FluidParams is a std140 block filled by com.theorem.fluid.FluidRenderer:
//   [ 0..15] ViewProj      projection * viewRotation (NO translation; all
//                          geometry is passed camera-relative)
//   [16..31] InvViewProj   inverse of the above, camera-relative unprojection
//   [32..35] CameraPos     xyz = camera world position (only used for world
//                          anchored procedural noise), w = time in seconds
//   [36..39] CamRight      xyz = camera right (world), w = aspect
//   [40..43] CamUp         xyz = camera up (world), w = tanHalfFovY
//   [44..47] CamForward    xyz = camera forward (world), w = reflection strength
//   [48..51] SunDir        xyz = unit vector TO sun, w = sun intensity
//   [52..55] SunColor      rgb = warm sun tint, w = exposure
//   [56..59] SkyZenith     rgb, w = dayFactor (0 night .. 1 day)
//   [60..63] SkyHorizon    rgb, w = unused
//   [64..67] FluidParams0  x = sphere radius (blocks), y = foam threshold,
//                          z = refraction strength, w = filter world radius
//   [68..71] FluidParams1  x = depth falloff (blocks), y = zZeroToOne flag,
//                          z = absorption scale, w = foam blend
//   [72..75] ScreenInfo    width, height, 1/width, 1/height
//   [76..79] Absorption    rgb = Beer-Lambert sigma, w = edge softness (blocks)
//   [80..83] ScatterColor  rgb = in-scatter colour, w = scatter strength
//   [84..87] Extra         x = specular strength, y = foam band,
//                          z = debug view flag, w = cloud strength
// ---------------------------------------------------------------------------
layout(std140) uniform FluidParams {
    mat4 ViewProj;
    mat4 InvViewProj;
    vec4 CameraPos;
    vec4 CamRight;
    vec4 CamUp;
    vec4 CamForward;
    vec4 SunDir;
    vec4 SunColor;
    vec4 SkyZenith;
    vec4 SkyHorizon;
    vec4 FluidParams0;
    vec4 FluidParams1;
    vec4 ScreenInfo;
    vec4 Absorption;
    vec4 ScatterColor;
    vec4 Extra;
};

float fluidHash21(vec2 p) {
    vec3 p3 = fract(vec3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float fluidValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = fluidHash21(i);
    float b = fluidHash21(i + vec2(1.0, 0.0));
    float c = fluidHash21(i + vec2(0.0, 1.0));
    float d = fluidHash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fluidFbm(vec2 p) {
    return fluidValueNoise(p) * 0.55
        + fluidValueNoise(p * 2.07 + vec2(11.3, 4.7)) * 0.30
        + fluidValueNoise(p * 4.31 + vec2(3.1, 19.2)) * 0.15;
}

vec3 fluidSrgbToLinear(vec3 c) {
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

vec3 fluidLinearToSrgb(vec3 c) {
    vec3 x = max(c, vec3(0.0));
    vec3 lo = x * 12.92;
    vec3 hi = 1.055 * pow(x, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), x));
}

vec3 fluidTonemap(vec3 c) {
    vec3 x = max(c, vec3(0.0));
    return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), vec3(0.0), vec3(1.0));
}

// Sky used for water reflections. Camera/world agnostic: dir is a world-space
// direction. Colours were tuned against the offline wgpu renderer (pool3-*.png).
vec3 fluidSkyColor(vec3 dir) {
    float day = clamp(SkyZenith.w, 0.0, 1.0);
    float t = clamp(dir.y * 0.5 + 0.5, 0.0, 1.0);
    vec3 ground = vec3(0.055, 0.065, 0.080);
    vec3 horizon = SkyHorizon.rgb;
    vec3 zenith = SkyZenith.rgb;
    vec3 c = t > 0.5
        ? mix(horizon, zenith, smoothstep(0.50, 1.0, t))
        : mix(ground, horizon, smoothstep(0.30, 0.50, t));

    float warm = pow(max(1.0 - abs(dir.y), 0.0), 6.0);
    c = mix(c, vec3(0.78, 0.68, 0.58), warm * 0.15 * day);

    if (dir.y > 0.02) {
        float tm = CameraPos.w;
        vec2 cuv = vec2(dir.x, dir.z) / (dir.y + 0.18) * 1.15;
        float n = fluidFbm(cuv + vec2(tm * 0.012, tm * 0.006));
        float n2 = fluidFbm(cuv * 2.3 - vec2(tm * 0.008, 0.0));
        float cloud = smoothstep(0.52, 0.82, n * 0.72 + n2 * 0.28);
        float fade = smoothstep(0.02, 0.16, dir.y) * (1.0 - smoothstep(0.55, 0.95, dir.y));
        c = mix(c, vec3(0.88, 0.91, 0.96) * mix(0.22, 1.0, day), cloud * fade * 0.50 * Extra.w);
    }

    // Only the broad atmospheric glow lives here; the compact sun glint used
    // for water reflections is added (and scaled by reflectionStrength and the
    // specular knob) in fluid_composite.fsh so it cannot flood the pool.
    float sd = max(dot(dir, SunDir.xyz), 0.0);
    c += SunColor.rgb * (pow(sd, 48.0) * 0.25) * mix(0.12, 1.0, day);
    return c;
}

#endif
