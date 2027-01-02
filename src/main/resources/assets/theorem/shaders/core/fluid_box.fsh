#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

layout(location = 0) in vec3 RelPos;
layout(location = 1) in vec3 WorldNormal;
layout(location = 2) in float Shade;
layout(location = 3) flat in float FloorFlag;

layout(location = 0) out vec4 fragColor;

// Dressed warm sandstone / limestone for the POOL preset's built-in basin.
// Writes display-referred sRGB into the main RGBA8 colour target (opaque, depth
// tested + depth written through the default GREATER_THAN_OR_EQUAL reversed-Z
// state), so the water composite can then refract / occlude against it.
void main() {
    vec3 n = normalize(WorldNormal);
    vec3 wp = CameraPos.xyz + RelPos;   // world position anchors the masonry pattern
    float day = clamp(SkyZenith.w, 0.0, 1.0);

    // Project world position onto the face plane: UVs in metres.
    vec2 uv;
    if (abs(n.y) > 0.5) {
        uv = wp.xz;
    } else if (abs(n.x) > 0.5) {
        uv = vec2(wp.z, wp.y);
    } else {
        uv = vec2(wp.x, wp.y);
    }

    // Upward faces: warm sandstone rim, except the submerged floor slab (box#0,
    // FloorFlag) which uses dark wet stone. Keeping the pool bottom dark lets
    // the blue-green volume scatter read instead of a bright warm bottom.
    vec3 base;
    if (n.y > 0.5) {
        if (FloorFlag > 0.5) {
            base = vec3(0.105, 0.125, 0.130);        // linear wet stone albedo
        } else {
            base = pow(vec3(0.66, 0.60, 0.51), vec3(2.2));
        }
    } else {
        base = pow(vec3(0.57, 0.53, 0.48), vec3(2.2));
    }

    // Running-bond ashlar blocks: ~1.3 m wide, ~0.6 m high, half offset per row.
    vec2 cell = vec2(uv.x * 0.75, uv.y * 1.55);
    cell.x += floor(cell.y) * 0.5;
    vec2 cid = floor(cell);
    vec2 cf = fract(cell);
    float edge = min(min(cf.x, 1.0 - cf.x), min(cf.y, 1.0 - cf.y));
    float mortar = smoothstep(0.012, 0.070, edge);
    float blockId = fluidHash21(cid + vec2(17.0, 31.0));
    float n1 = fluidFbm(uv * 1.9 + vec2(blockId * 13.0, 4.0));
    float grain = fluidFbm(uv * 11.0 + vec2(3.0, 7.0));
    float pattern = mix(0.70, 1.0, mortar)
        * (0.84 + 0.32 * n1)
        * (0.95 + 0.10 * grain)
        * (0.88 + 0.24 * blockId);
    base *= pattern;

    // Underside faces are dark and dusty (rarely visible).
    if (n.y < -0.5) {
        base *= 0.55;
    }

    float ndl = max(dot(n, SunDir.xyz), 0.0);
    vec3 ambient = mix(vec3(0.085, 0.100, 0.130), vec3(0.300, 0.350, 0.440), 0.5 + 0.5 * n.y);
    ambient *= mix(0.22, 1.0, day);
    vec3 sunCol = SunColor.rgb * SunDir.w;
    vec3 lit = base * (ambient + sunCol * ndl * 0.62) * max(Shade, 0.0);

    // A touch of sky-tinted bounce on glancing angles so the walls do not read
    // as flat plastic under the daylight sky.
    vec3 v = normalize(-RelPos);
    float fres = pow(1.0 - clamp(dot(n, v), 0.0, 1.0), 4.0);
    lit += vec3(0.28, 0.36, 0.50) * fres * 0.10 * day;

    vec3 mapped = fluidTonemap(lit * SunColor.w);
    fragColor = vec4(fluidLinearToSrgb(mapped), 1.0);
}
