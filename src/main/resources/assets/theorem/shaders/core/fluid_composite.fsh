#version 330
#extension GL_ARB_separate_shader_objects : require

#include <theorem:fluid_common.glsl>

uniform sampler2D SceneColor;   // copy of the main colour target (RGBA8, sRGB stored)
uniform sampler2D SceneDepth;   // main depth target (D32, reversed-Z)
uniform sampler2D FluidData;    // blurred fluid: R=1/frontDistance, G=thickness, B=foamThickness

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// ---------------------------------------------------------------------------
// Screen-space fluid compositing. Mirrors rust/fluid_gpu/src/shaders/render.wgsl
// but takes scene colour / depth from Minecraft's main target instead of ray
// traced boxes. Everything is camera-relative (InvViewProj has no translation);
// CameraPos.xyz is only added back for world-anchored procedural noise.
// ---------------------------------------------------------------------------

vec3 unproject(float depth, vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    float ndcZ = FluidParams1.y > 0.5 ? depth : depth * 2.0 - 1.0;
    vec4 p = InvViewProj * vec4(ndc, ndcZ, 1.0);
    float w = abs(p.w) < 1.0e-7 ? (p.w < 0.0 ? -1.0e-7 : 1.0e-7) : p.w;
    return p.xyz / w;
}

vec3 cameraRay(vec2 uv) {
    vec3 d = unproject(0.0, uv) - unproject(1.0, uv);
    // Reversed-Z maps depth 1 to the near plane, depth 0 to the far plane. If a
    // backend / matrix ever uses the opposite convention, orient by forward.
    if (dot(d, CamForward.xyz) < 0.0) {
        d = -d;
    }
    float len2 = dot(d, d);
    if (len2 < 1.0e-12) {
        return CamForward.xyz;
    }
    return d * inversesqrt(len2);
}

vec3 worldAtUv(vec2 uv, float key) {
    vec3 dir = cameraRay(uv);
    float dist = 1.0 / max(key, 1.0e-6);
    float along = dot(dir, CamForward.xyz);
    return dir * (dist / max(along, 1.0e-4));
}

// Restrained procedural caustics: thin bright filaments where two animated
// value-noise fields cross, gated by a slower warp mask. Returns ~[0, 1.35].
float fluidCaustic(vec2 p, float t) {
    vec2 q = p * 2.1;
    float a = fluidValueNoise(q + vec2(t * 0.23, -t * 0.17));
    float b = fluidValueNoise(q * 2.03 + vec2(3.7, -t * 0.21));
    float warp = fluidValueNoise(q * 0.61 + vec2(-t * 0.11, 7.3));
    float filaments = clamp(1.0 - abs(a - b) * 2.6, 0.0, 1.0);
    filaments = filaments * filaments * filaments;
    float mask = smoothstep(0.35, 0.75, warp);
    return filaments * mask * 1.35;
}

void main() {
    vec2 uv = clamp(texCoord, vec2(0.0), vec2(1.0));
    vec3 sceneCol = clamp(texture(SceneColor, uv).rgb, vec3(0.0), vec3(1.0));
    float sceneDepth = texture(SceneDepth, uv).r;

    vec4 fluid = texture(FluidData, uv);
    float key = fluid.r;
    if (!(key > 0.0)) {
        fragColor = vec4(sceneCol, 1.0);
        return;
    }
    float d = 1.0 / max(key, 1.0e-6);
    if (!(d > 0.0) || d > 1.0e6) {
        fragColor = vec4(sceneCol, 1.0);
        return;
    }

    vec3 sceneRel = unproject(sceneDepth, uv);
    float sceneDist = dot(sceneRel, CamForward.xyz);
    // The nearest fluid surface is behind the opaque scene: nothing to draw.
    if (d > sceneDist + 0.06) {
        fragColor = vec4(sceneCol, 1.0);
        return;
    }

    float thick = max(fluid.g, 0.0);
    float foamAcc = max(fluid.b, 0.0);

    if (Extra.z > 0.5) {
        float dbg = clamp(thick * 0.5, 0.0, 1.0);
        vec3 cdbg = mix(vec3(0.05, 0.25, 0.55), vec3(0.2, 0.9, 1.0), dbg)
            + vec3(0.6, 0.4, 0.1) * clamp(foamAcc / max(thick, 1.0e-5), 0.0, 1.0);
        fragColor = vec4(mix(sceneCol, cdbg, 0.8), 1.0);
        return;
    }

    vec3 ray = cameraRay(uv);
    vec3 surfRel = ray * (d / max(dot(ray, CamForward.xyz), 1.0e-4));
    vec3 v = normalize(-surfRel);
    // 2-pixel footprint: smooths the union-of-spheres depth gradient a little
    // more so residual specular sparkle is reduced (tangent direction is
    // unchanged for planar regions; only curvature noise is filtered).
    vec2 px = ScreenInfo.zw * 2.0;

    // ---- surface normal from the smoothed fluid depth gradient -----------
    vec2 uvX1 = clamp(uv + vec2(px.x, 0.0), vec2(0.0), vec2(1.0));
    vec2 uvX0 = clamp(uv - vec2(px.x, 0.0), vec2(0.0), vec2(1.0));
    vec2 uvY1 = clamp(uv + vec2(0.0, px.y), vec2(0.0), vec2(1.0));
    vec2 uvY0 = clamp(uv - vec2(0.0, px.y), vec2(0.0), vec2(1.0));
    float kx1 = texture(FluidData, uvX1).r;
    float kx0 = texture(FluidData, uvX0).r;
    float ky1 = texture(FluidData, uvY1).r;
    float ky0 = texture(FluidData, uvY0).r;

    vec3 ddx;
    if (kx1 > 0.0) {
        ddx = worldAtUv(uvX1, kx1) - surfRel;
    } else {
        ddx = surfRel - worldAtUv(uvX0, kx0);
    }
    if (kx1 > 0.0 && kx0 > 0.0) {
        vec3 alt = surfRel - worldAtUv(uvX0, kx0);
        if (abs(dot(alt, CamForward.xyz)) < abs(dot(ddx, CamForward.xyz))) {
            ddx = alt;
        }
    }
    vec3 ddy;
    if (ky1 > 0.0) {
        ddy = worldAtUv(uvY1, ky1) - surfRel;
    } else {
        ddy = surfRel - worldAtUv(uvY0, ky0);
    }
    if (ky1 > 0.0 && ky0 > 0.0) {
        vec3 alt = surfRel - worldAtUv(uvY0, ky0);
        if (abs(dot(alt, CamForward.xyz)) < abs(dot(ddy, CamForward.xyz))) {
            ddy = alt;
        }
    }
    vec3 n = cross(ddy, ddx);
    float nl2 = dot(n, n);
    if (nl2 < 1.0e-12) {
        n = -CamForward.xyz;
    } else {
        n *= inversesqrt(nl2);
    }
    if (dot(n, v) < 0.0) {
        n = -n;
    }

    // ---- fine procedural ripples (break up the smooth reconstructed normal) --
    vec3 worldRef = CameraPos.xyz + surfRel;
    float tm = CameraPos.w;
    vec2 w = worldRef.xz;
    vec2 ripple = vec2(
        sin(w.x * 6.7 + tm * 1.9 + sin(w.y * 3.1 + tm * 0.7)),
        sin(w.y * 7.9 - tm * 1.6 + sin(w.x * 2.3 - tm * 0.5))
    ) * 0.032;
    n = normalize(n + vec3(ripple.x, 0.0, ripple.y));

    float cosT = clamp(dot(n, v), 0.0, 1.0);
    vec3 f0 = vec3(0.02);
    vec3 fresnel = f0 + (vec3(1.0) - f0) * pow(1.0 - cosT, 5.0);

    vec3 sun = SunDir.xyz;
    vec3 rdir = reflect(-v, n);
    // Environment reflection: sky gradient + clouds + a compact sun glint.
    // Everything is scaled by reflectionStrength (CamForward.w) and the glint
    // is additionally gated by the specular knob (Extra.x), so lowering
    // specular now tames both white-clump sources.
    float reflStrength = max(CamForward.w, 0.0);
    float sunNorm = clamp(SunDir.w * (1.0 / 2.4), 0.0, 1.5);
    float sd = max(dot(rdir, sun), 0.0);
    vec3 skyRefl = fluidSkyColor(rdir);
    vec3 glint = SunColor.rgb * (pow(sd, 1400.0) * 4.0 + pow(sd, 120.0) * 0.10)
        * sunNorm * Extra.x;
    vec3 refl = (skyRefl + glint) * reflStrength;
    if (rdir.y < 0.0) {
        refl = mix(refl, vec3(0.05, 0.06, 0.07) * reflStrength, 0.7);
    }

    // ---- refraction: perturbed screen UV with depth validation -----------
    vec2 nScreen = vec2(dot(n, CamRight.xyz), dot(n, CamUp.xyz));
    float refrScale = FluidParams0.z * clamp(thick, 0.0, 3.0) / max(d, 0.5);
    vec2 suv = clamp(uv + nScreen * refrScale, vec2(0.002), vec2(0.998));
    vec3 refrCol = texture(SceneColor, suv).rgb;
    float refrDepth = texture(SceneDepth, suv).r;
    vec3 refrRel = unproject(refrDepth, suv);
    float refrDist = dot(refrRel, CamForward.xyz);
    if (refrDist < d + 0.05) {
        refrCol = sceneCol;
    }
    vec3 behind = fluidSrgbToLinear(clamp(refrCol, vec3(0.0), vec3(1.0)));

    // Procedural caustics on the refracted background only (this branch is
    // water-only; pixels outside the fluid returned earlier). Kept subtle and
    // faded with the day factor so it never over-exposes night scenes.
    float causticDay = mix(0.30, 1.0, clamp(SkyZenith.w, 0.0, 1.0));
    float causticGate = clamp(thick * 0.8, 0.0, 1.0);
    float caustic = fluidCaustic(w, tm) * causticGate * causticDay;
    behind *= 1.0 + 0.34 * caustic;

    // ---- Beer-Lambert absorption + in-scattering --------------------------
    vec3 sigma = Absorption.rgb;
    float absorbScale = FluidParams1.z;
    vec3 transmit = exp(-sigma * thick * absorbScale);
    vec3 scatterCol = ScatterColor.rgb * ScatterColor.w;
    vec3 refracted = behind * transmit + scatterCol * (1.0 - transmit);

    // ---- reflection + Blinn-Phong specular --------------------------------
    vec3 col = mix(refracted, refl, fresnel);

    vec3 hvec = normalize(sun + v);
    float ndh = max(dot(n, hvec), 0.0);
    col += SunColor.rgb * SunDir.w * (pow(ndh, 260.0) * 1.8 + pow(ndh, 40.0) * 0.08) * Extra.x;

    // ---- foam from the accumulated foam thickness + animated noise --------
    float foamRatio = foamAcc / max(thick, 1.0e-5);
    float fn1 = fluidFbm(w * 3.1 + vec2(tm * 0.21, -tm * 0.13));
    float fn2 = fluidFbm(w * 7.5 + vec2(-tm * 0.35, tm * 0.23));
    float foamDetail = fn1 * 0.65 + fn2 * 0.35;
    float foamMask = smoothstep(FluidParams0.y, FluidParams0.y + Extra.y,
        foamRatio + (foamDetail - 0.5) * 0.42);
    vec3 foamCol = vec3(0.86, 0.94, 1.0) * (0.55 + 0.45 * max(dot(n, sun), 0.0))
        + SunColor.rgb * SunDir.w * 0.05;
    col = mix(col, foamCol, clamp(foamMask * FluidParams1.w, 0.0, 1.0));

    // ---- soft intersection with the opaque scene ---------------------------
    // Tone-map only the water (incl. the refracted scene under it), then blend
    // with the untouched display-referred scene colour at fluid boundaries.
    // Blending in display space keeps pixels outside the water bit-identical to
    // the vanilla frame and avoids a dark ACES halo around the fluid mask.
    float edge = smoothstep(0.0, max(Absorption.w, 2.0e-3), sceneDist - d);
    vec3 waterDisplay = fluidLinearToSrgb(fluidTonemap(col * SunColor.w));
    fragColor = vec4(mix(sceneCol, waterDisplay, edge), 1.0);
}
