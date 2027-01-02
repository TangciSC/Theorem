// 高性能离线/演示渲染：解析场景（天空 + 地面 + 障碍盒）→ 粒子球盖缓冲 →
// 深度双边滤波 → 屏幕空间水体合成（折射/Fresnel/吸收/泡沫/高光）→ ACES + sRGB。
//
// 全部数学在“相机基”下完成（不依赖矩阵约定）：
//   camera space: x=right, y=up, z=-forward（前进方向为 -z）；深度 d = 沿 forward 的距离。
//   投影：clip.x = x * f/aspect, clip.y = y * f, clip.w = d, clip.z = ndcZ*d，
//         ndcZ = (d-near)/(far-near)（near→0、far→1）。

struct Camera {
  eye: vec4<f32>,        // xyz eye, w = time (s)
  forward: vec4<f32>,    // xyz forward, w = tanHalfFov
  right: vec4<f32>,      // xyz right, w = aspect
  up: vec4<f32>,         // xyz up, w = near
  sun: vec4<f32>,        // xyz dir TO sun, w = sun intensity
  sun_color: vec4<f32>,  // rgb, w = far
  params: vec4<f32>,     // x sphere radius, y foam threshold, z refraction strength, w unused
  post: vec4<f32>,       // x filter world radius, y depth falloff, z exposure, w unused
  resolution: vec4<f32>, // w, h, 1/w, 1/h
  box_min: array<vec4<f32>, 8>,
  box_max: array<vec4<f32>, 8>,
  box_color: array<vec4<f32>, 8>,
  extra: vec4<u32>,      // x box count, ...
};

@group(0) @binding(0) var<uniform> C: Camera;

// ---------------------------------------------------------------- helpers

fn ndcOf(px: vec2<f32>) -> vec2<f32> {
  return vec2<f32>(px.x * C.resolution.z * 2.0 - 1.0, 1.0 - px.y * C.resolution.w * 2.0);
}

fn camRay(ndc: vec2<f32>) -> vec3<f32> {
  let tan_half = C.forward.w;
  let aspect = C.right.w;
  return normalize(vec3<f32>(ndc.x * tan_half * aspect, ndc.y * tan_half, -1.0));
}

fn worldDir(cam_dir: vec3<f32>) -> vec3<f32> {
  return normalize(C.right.xyz * cam_dir.x + C.up.xyz * cam_dir.y - C.forward.xyz * cam_dir.z);
}

fn projectClip(p: vec3<f32>) -> vec4<f32> {
  let d = -p.z;
  let f = 1.0 / C.forward.w;
  let aspect = C.right.w;
  let near = C.up.w;
  let far = C.sun_color.w;
  let ndc_z = (d - near) / (far - near);
  return vec4<f32>(p.x * f / aspect, p.y * f, ndc_z * d, d);
}

fn skyColor(dir: vec3<f32>) -> vec3<f32> {
  let t = clamp(dir.y * 0.5 + 0.5, 0.0, 1.0);
  let ground = vec3<f32>(0.055, 0.065, 0.080);
  let horizon = vec3<f32>(0.36, 0.50, 0.68);
  let zenith = vec3<f32>(0.022, 0.070, 0.205);
  var c = select(
    mix(ground, horizon, smoothstep(0.30, 0.50, t)),
    mix(horizon, zenith, smoothstep(0.50, 1.0, t)),
    t > 0.5
  );
  // 低空暖色大气 + 云（仅地平线附近可见的柔和薄云，给水面反射提供层次）
  let warm = pow(max(1.0 - abs(dir.y), 0.0), 6.0);
  c = mix(c, vec3<f32>(0.78, 0.68, 0.58), warm * 0.15);
  if (dir.y > 0.02) {
    let cuv = vec2<f32>(dir.x, dir.z) / (dir.y + 0.18) * 1.15;
    let n = fbm(cuv + vec2<f32>(C.eye.w * 0.012, C.eye.w * 0.006));
    let n2 = fbm(cuv * 2.3 - vec2<f32>(C.eye.w * 0.008, 0.0));
    let cloud = smoothstep(0.52, 0.82, n * 0.72 + n2 * 0.28);
    let fade = smoothstep(0.02, 0.16, dir.y) * (1.0 - smoothstep(0.55, 0.95, dir.y));
    c = mix(c, vec3<f32>(0.88, 0.91, 0.96), cloud * fade * 0.50);
  }
  let sun = C.sun.xyz;
  let sd = max(dot(dir, sun), 0.0);
  c += C.sun_color.xyz * (pow(sd, 1600.0) * 12.0 + pow(sd, 48.0) * 0.35);
  return c;
}

fn hash21(p: vec2<f32>) -> f32 {
  var p3 = fract(vec3<f32>(p.x, p.y, p.x) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

fn vnoise(p: vec2<f32>) -> f32 {
  let i = floor(p);
  let f = fract(p);
  let u = f * f * (3.0 - 2.0 * f);
  let a = hash21(i);
  let b = hash21(i + vec2<f32>(1.0, 0.0));
  let c = hash21(i + vec2<f32>(0.0, 1.0));
  let d = hash21(i + vec2<f32>(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

fn fbm(p: vec2<f32>) -> f32 {
  return vnoise(p) * 0.55 + vnoise(p * 2.07 + vec2<f32>(11.3, 4.7)) * 0.30
    + vnoise(p * 4.31 + vec2<f32>(3.1, 19.2)) * 0.15;
}

fn tonemap(c: vec3<f32>) -> vec3<f32> {
  let x = max(c, vec3<f32>(0.0));
  return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), vec3<f32>(0.0), vec3<f32>(1.0));
}

struct FullOut {
  @builtin(position) clip: vec4<f32>,
};

@vertex
fn vs_full(@builtin(vertex_index) vi: u32) -> FullOut {
  var pts = array<vec2<f32>, 3>(vec2<f32>(-1.0, -1.0), vec2<f32>(3.0, -1.0), vec2<f32>(-1.0, 3.0));
  var o: FullOut;
  o.clip = vec4<f32>(pts[vi], 0.0, 1.0);
  return o;
}

// ---------------------------------------------------------------- scene (ray traced)

struct SceneOut {
  @location(0) color: vec4<f32>,
  @location(1) depth: f32,
};

fn rayAabb(ro: vec3<f32>, rd: vec3<f32>, bmin: vec3<f32>, bmax: vec3<f32>) -> f32 {
  let inv = 1.0 / select(rd, vec3<f32>(1.0e-20), abs(rd) < vec3<f32>(1.0e-9));
  let t0 = (bmin - ro) * inv;
  let t1 = (bmax - ro) * inv;
  let tmin = min(t0, t1);
  let tmax = max(t0, t1);
  let enter = max(max(tmin.x, tmin.y), tmin.z);
  let exit = min(min(tmax.x, tmax.y), tmax.z);
  if (enter > exit || exit < 0.0) { return -1.0; }
  return select(enter, exit, enter < 0.0);
}

fn boxNormal(p: vec3<f32>, bmin: vec3<f32>, bmax: vec3<f32>) -> vec3<f32> {
  let d0 = abs(p - bmin);
  let d1 = abs(bmax - p);
  var n = vec3<f32>(0.0);
  let e0 = min(d0.x, min(d0.y, d0.z));
  let e1 = min(d1.x, min(d1.y, d1.z));
  if (e0 < e1) {
    if (d0.x <= d0.y && d0.x <= d0.z) { n = vec3<f32>(-1.0, 0.0, 0.0); }
    else if (d0.y <= d0.z) { n = vec3<f32>(0.0, -1.0, 0.0); }
    else { n = vec3<f32>(0.0, 0.0, -1.0); }
  } else {
    if (d1.x <= d1.y && d1.x <= d1.z) { n = vec3<f32>(1.0, 0.0, 0.0); }
    else if (d1.y <= d1.z) { n = vec3<f32>(0.0, 1.0, 0.0); }
    else { n = vec3<f32>(0.0, 0.0, 1.0); }
  }
  return n;
}

// 向太阳方向求遮挡（仅盒体；地面不遮挡）。
fn shadowFactor(p: vec3<f32>, n: vec3<f32>, self_box: i32) -> f32 {
  let ro = p + n * 0.01;
  let rd = C.sun.xyz;
  let count = min(C.extra.x, 8u);
  var shadow = 1.0;
  for (var i = 0u; i < count; i++) {
    if (i32(i) == self_box) { continue; }
    let t = rayAabb(ro, rd, C.box_min[i].xyz, C.box_max[i].xyz);
    if (t > 0.001) { shadow = min(shadow, 0.22); }
  }
  return shadow;
}

fn floorColor(p: vec3<f32>) -> vec3<f32> {
  let t = p.xz / 2.0;
  let cell = floor(t);
  let f = fract(t);
  let line = min(min(f.x, 1.0 - f.x), min(f.y, 1.0 - f.y));
  let checker = (i32(cell.x + cell.y) & 1) == 0;
  var base = select(vec3<f32>(0.080, 0.086, 0.096), vec3<f32>(0.130, 0.125, 0.114), checker);
  let grout = smoothstep(0.0, 0.035, line);
  base *= mix(0.45, 1.0, grout);
  let n = fbm(p.xz * 1.7);
  base *= 0.80 + 0.40 * n;
  return base;
}

@fragment
fn fs_scene(in: FullOut) -> SceneOut {
  let rd_cam = camRay(ndcOf(in.clip.xy));
  let rd = worldDir(rd_cam);
  let ro = C.eye.xyz;
  var best_t = 1.0e9;
  var kind = 0; // 0 sky, 1 floor, 2 box
  var box_idx = -1;

  if (rd.y < -1.0e-5) {
    let tf = -ro.y / rd.y;
    if (tf > 0.001 && tf < best_t) {
      best_t = tf;
      kind = 1;
    }
  }
  let count = min(C.extra.x, 8u);
  for (var i = 0u; i < count; i++) {
    let tb = rayAabb(ro, rd, C.box_min[i].xyz, C.box_max[i].xyz);
    if (tb > 0.001 && tb < best_t) {
      best_t = tb;
      kind = 2;
      box_idx = i32(i);
    }
  }

  var out: SceneOut;
  if (kind == 0) {
    out.color = vec4<f32>(skyColor(rd), 1.0);
    out.depth = 1000.0;
    return out;
  }
  let p = ro + rd * best_t;
  var n = vec3<f32>(0.0, 1.0, 0.0);
  var base = vec3<f32>(0.0);
  if (kind == 1) {
    base = floorColor(p);
    n = vec3<f32>(0.0, 1.0, 0.0);
  } else {
    let bi = u32(box_idx);
    base = C.box_color[bi].xyz;
    n = boxNormal(p, C.box_min[bi].xyz, C.box_max[bi].xyz);
    // 轻微噪声让盒体不那么塑料
    base *= 0.86 + 0.28 * fbm(p.xz + p.yy * 1.3);
  }
  let sun = C.sun.xyz;
  let ndl = max(dot(n, sun), 0.0);
  let sh = shadowFactor(p, n, box_idx);
  let sun_c = C.sun_color.xyz * C.sun.w;
  let ambient = mix(vec3<f32>(0.20, 0.23, 0.28), vec3<f32>(0.42, 0.52, 0.68), 0.5 + 0.5 * n.y) * 0.45;
  var lit = base * (ambient + sun_c * ndl * sh);
  // 简单的天空反射高光（让石材/盒子有些润泽）
  let v = normalize(ro - p);
  let hvec = normalize(sun + v);
  let spec = pow(max(dot(n, hvec), 0.0), 64.0) * 0.06 * sh;
  lit += sun_c * spec;
  // 远处融入大气，弱化地平线处的无限棋盘格
  let fog = clamp((best_t - 24.0) / 110.0, 0.0, 0.80);
  let fogged = mix(lit, skyColor(rd), fog);
  out.color = vec4<f32>(fogged, 1.0);
  out.depth = best_t * dot(rd, C.forward.xyz);
  return out;
}

// ---------------------------------------------------------------- particles (sphere impostors)

@group(1) @binding(0) var<storage, read> pos: array<vec4<f32>>;
@group(1) @binding(1) var<storage, read> vel: array<vec4<f32>>;

struct ParticleOut {
  @builtin(position) clip: vec4<f32>,
  @location(0) view_pos: vec3<f32>,
  @location(1) @interpolate(flat) center: vec3<f32>,
  @location(2) @interpolate(flat) foam: f32,
  @location(3) @interpolate(flat) speed: f32,
};

@vertex
fn vs_particle(@builtin(vertex_index) vi: u32, @builtin(instance_index) ii: u32) -> ParticleOut {
  var quad = array<vec2<f32>, 6>(
    vec2<f32>(-1.0, -1.0), vec2<f32>(1.0, -1.0), vec2<f32>(-1.0, 1.0),
    vec2<f32>(-1.0, 1.0), vec2<f32>(1.0, -1.0), vec2<f32>(1.0, 1.0));
  let world = pos[ii].xyz;
  let rel = world - C.eye.xyz;
  let c = vec3<f32>(dot(rel, C.right.xyz), dot(rel, C.up.xyz), -dot(rel, C.forward.xyz));
  let r = C.params.x;
  let p = c + vec3<f32>(quad[vi] * r * 1.45, 0.0);
  var o: ParticleOut;
  o.clip = projectClip(p);
  o.view_pos = p;
  o.center = c;
  o.foam = vel[ii].w;
  o.speed = length(vel[ii].xyz);
  return o;
}

struct SphereHit {
  pos: vec3<f32>,
  normal: vec3<f32>,
  chord: f32,
  ok: bool,
};

fn raySphere(view_pos: vec3<f32>, c: vec3<f32>) -> SphereHit {
  let r = C.params.x;
  let rd = normalize(view_pos);
  let b = dot(rd, c);
  let disc = b * b - dot(c, c) + r * r;
  var h: SphereHit;
  h.ok = disc > 0.0;
  let s = sqrt(max(disc, 0.0));
  h.pos = rd * (b - s);
  h.normal = (h.pos - c) / r;
  h.chord = 2.0 * s;
  return h;
}

struct DepthOut {
  @location(0) depth: f32,
  @builtin(frag_depth) frag_depth: f32,
};

@fragment
fn fs_particle_depth(in: ParticleOut) -> DepthOut {
  let hit = raySphere(in.view_pos, in.center);
  if (!hit.ok) { discard; }
  let d = -hit.pos.z;
  var o: DepthOut;
  o.depth = d;
  let cp = projectClip(hit.pos);
  o.frag_depth = cp.z / cp.w;
  return o;
}

@fragment
fn fs_particle_thickness(in: ParticleOut) -> @location(0) vec4<f32> {
  let hit = raySphere(in.view_pos, in.center);
  if (!hit.ok) { discard; }
  return vec4<f32>(hit.chord, hit.chord * clamp(in.foam, 0.0, 1.0), 0.0, 0.0);
}

// ---------------------------------------------------------------- bilateral blur

@group(1) @binding(0) var tex_blur_in: texture_2d<f32>;

fn bilinear_skip(p: vec2<i32>, dir: vec2<i32>) -> f32 {
  let size = vec2<i32>(textureDimensions(tex_blur_in));
  let clamp_p = clamp(p, vec2<i32>(0), size - vec2<i32>(1));
  let d0 = textureLoad(tex_blur_in, clamp_p, 0).r;
  if (d0 <= 0.0) { return 0.0; }
  let f = 1.0 / C.forward.w;
  let px_per_m = 0.5 * C.resolution.y * f / max(d0, 0.05);
  let radius = clamp(i32(C.post.x * px_per_m), 1, 24);
  let sigma = f32(radius) * 0.5;
  let falloff = C.post.y;
  var sum = 0.0;
  var wsum = 0.0;
  for (var i = -radius; i <= radius; i++) {
    let q = clamp(clamp_p + dir * i, vec2<i32>(0), size - vec2<i32>(1));
    let d = textureLoad(tex_blur_in, q, 0).r;
    if (d <= 0.0) { continue; }
    let fi = f32(i);
    let dz = (d - d0) / falloff;
    let w = exp(-fi * fi / (2.0 * sigma * sigma)) * exp(-dz * dz);
    sum += d * w;
    wsum += w;
  }
  return sum / max(wsum, 1.0e-6);
}

@fragment
fn fs_blur_x(in: FullOut) -> @location(0) f32 {
  return bilinear_skip(vec2<i32>(in.clip.xy), vec2<i32>(1, 0));
}

@fragment
fn fs_blur_y(in: FullOut) -> @location(0) f32 {
  return bilinear_skip(vec2<i32>(in.clip.xy), vec2<i32>(0, 1));
}

// ---------------------------------------------------------------- composite

@group(1) @binding(0) var tex_scene_color: texture_2d<f32>;
@group(1) @binding(1) var tex_scene_depth: texture_2d<f32>;
@group(1) @binding(2) var tex_fluid_depth: texture_2d<f32>;
@group(1) @binding(3) var tex_thickness: texture_2d<f32>;

fn worldPosAt(p: vec2<i32>, d: f32) -> vec3<f32> {
  let size = vec2<i32>(textureDimensions(tex_scene_color));
  let q = clamp(p, vec2<i32>(0), size - vec2<i32>(1));
  let ndc = ndcOf(vec2<f32>(q) + vec2<f32>(0.5));
  let rd_cam = camRay(ndc);
  let t = d / max(-rd_cam.z, 1.0e-4);
  let pc = rd_cam * t;
  return C.eye.xyz + C.right.xyz * pc.x + C.up.xyz * pc.y - C.forward.xyz * pc.z;
}

fn fluidDepthAt(p: vec2<i32>, size: vec2<i32>) -> f32 {
  let q = clamp(p, vec2<i32>(0), size - vec2<i32>(1));
  return textureLoad(tex_fluid_depth, q, 0).r;
}

fn surfaceNormal(p: vec2<i32>, size: vec2<i32>, world_pos: vec3<f32>, d: f32) -> vec3<f32> {
  let px1 = p + vec2<i32>(1, 0);
  let px0 = p - vec2<i32>(1, 0);
  let py1 = p + vec2<i32>(0, 1);
  let py0 = p - vec2<i32>(0, 1);
  let dpx1 = fluidDepthAt(px1, size);
  let dpx0 = fluidDepthAt(px0, size);
  let dpy1 = fluidDepthAt(py1, size);
  let dpy0 = fluidDepthAt(py0, size);
  var ddx = worldPosAt(px1, dpx1) - world_pos;
  if (dpx1 <= 0.0) { ddx = world_pos - worldPosAt(px0, dpx0); }
  else if (dpx0 > 0.0) {
    let alt = world_pos - worldPosAt(px0, dpx0);
    if (abs(dot(alt, C.forward.xyz)) < abs(dot(ddx, C.forward.xyz))) { ddx = alt; }
  }
  var ddy = worldPosAt(py1, dpy1) - world_pos;
  if (dpy1 <= 0.0) { ddy = world_pos - worldPosAt(py0, dpy0); }
  else if (dpy0 > 0.0) {
    let alt = world_pos - worldPosAt(py0, dpy0);
    if (abs(dot(alt, C.forward.xyz)) < abs(dot(ddy, C.forward.xyz))) { ddy = alt; }
  }
  var n = normalize(cross(ddy, ddx));
  let v = normalize(C.eye.xyz - world_pos);
  if (dot(n, v) < 0.0) { n = -n; }
  // 细小的程序化波纹，打破完全平滑的“果冻”表面
  let t = C.eye.w;
  let w = world_pos.xz;
  let ripple = vec2<f32>(
    sin(w.x * 6.7 + t * 1.9 + sin(w.y * 3.1 + t * 0.7)),
    sin(w.y * 7.9 - t * 1.6 + sin(w.x * 2.3 - t * 0.5))
  ) * 0.045;
  return normalize(n + vec3<f32>(ripple.x, 0.0, ripple.y));
}

/// 水下焦散：双噪声脊线的乘积，形成流动的亮线网络（仅用于折射进入水体的背景）。
fn caustic(uv: vec2<f32>, t: f32) -> f32 {
  let p = uv * 1.35 + vec2<f32>(t * 0.055, t * 0.040);
  let a = fbm(p + vec2<f32>(sin(p.y * 2.3 + t * 0.55), cos(p.x * 1.9 - t * 0.35)));
  let b = fbm(p * 1.93 + vec2<f32>(t * 0.08, -t * 0.06));
  let ridge_a = 1.0 - abs(a * 2.0 - 1.0);
  let ridge_b = 1.0 - abs(b * 2.0 - 1.0);
  return pow(clamp(ridge_a * ridge_b, 0.0, 1.0), 2.6);
}

@fragment
fn fs_composite(in: FullOut) -> @location(0) vec4<f32> {
  let size = vec2<i32>(textureDimensions(tex_scene_color));
  let p = clamp(vec2<i32>(in.clip.xy), vec2<i32>(0), size - vec2<i32>(1));
  let scene_col = textureLoad(tex_scene_color, p, 0).rgb;
  let scene_d = textureLoad(tex_scene_depth, p, 0).r;
  let d = textureLoad(tex_fluid_depth, p, 0).r;
  let exposure = C.post.z;
  if (d <= 0.0 || d > scene_d + 0.03) {
    return vec4<f32>(tonemap(scene_col * exposure), 1.0);
  }
  let world_pos = worldPosAt(p, d);
  var n = surfaceNormal(p, size, world_pos, d);
  let v = normalize(C.eye.xyz - world_pos);
  let sun = C.sun.xyz;
  let sun_c = C.sun_color.xyz * C.sun.w;
  let cos_t = clamp(dot(n, v), 0.0, 1.0);
  let f0 = vec3<f32>(0.02);
  let fresnel = f0 + (vec3<f32>(1.0) - f0) * pow(1.0 - cos_t, 5.0);

  // 反射：天空 + 太阳高光
  let rdir = reflect(-v, n);
  var refl = skyColor(rdir);
  // 反射到地面以下时给一点暗色（避免水面倒映“天空地下”过亮）
  if (rdir.y < 0.0) { refl = mix(refl, vec3<f32>(0.05, 0.06, 0.07), 0.7); }

  // 折射：屏幕空间偏移 + 深度校验
  let thick = textureLoad(tex_thickness, p, 0).x;
  let foam_acc = textureLoad(tex_thickness, p, 0).y;
  let uv = vec2<f32>(in.clip.x / C.resolution.x, in.clip.y / C.resolution.y);
  let distort = n.xz * C.params.z * clamp(thick, 0.0, 3.0) / max(d, 0.5);
  let suv = clamp(uv + vec2<f32>(distort.x, -distort.y), vec2<f32>(0.002), vec2<f32>(0.998));
  let sp = vec2<i32>(suv * vec2<f32>(C.resolution.x, C.resolution.y));
  let sc = clamp(sp, vec2<i32>(0), size - vec2<i32>(1));
  var behind = textureLoad(tex_scene_color, sc, 0).rgb;
  let behind_d = textureLoad(tex_scene_depth, sc, 0).r;
  if (behind_d < d - 0.05) { behind = scene_col; }

  // 吸收 + 散射（Beer-Lambert）
  let sigma = vec3<f32>(0.85, 0.26, 0.10);
  let transmit = exp(-sigma * thick * 0.55);
  let scatter_col = vec3<f32>(0.010, 0.060, 0.100);
  // 透过水面看到的背景叠加上流动焦散，增加水下通透层次。
  let t_caustic = C.eye.w;
  let caust = caustic(world_pos.xz * 1.15, t_caustic);
  behind *= 1.0 + vec3<f32>(0.95, 1.05, 1.10) * caust * 1.35 * clamp(thick * 0.8, 0.0, 1.0);
  let refracted = behind * transmit + scatter_col * (1.0 - transmit);

  // 太阳镜面高光（Blinn-Phong，两个尺度）
  let hvec = normalize(sun + v);
  let ndh = max(dot(n, hvec), 0.0);
  let spec = sun_c * (pow(ndh, 280.0) * 1.45 + pow(ndh, 44.0) * 0.065);
  // 反射里的太阳光斑也需要（反射方向直接看太阳）
  let sun_ref = pow(max(dot(rdir, sun), 0.0), 900.0) * 10.0 + pow(max(dot(rdir, sun), 0.0), 64.0) * 0.4;
  refl += C.sun_color.xyz * sun_ref;

  var col = mix(refracted, refl, fresnel) + spec;

  // 泡沫
  let foam_ratio = foam_acc / max(thick, 1.0e-5);
  let t = C.eye.w;
  let fn1 = fbm(world_pos.xz * 3.1 + vec2<f32>(t * 0.21, -t * 0.13));
  let fn2 = fbm(world_pos.xz * 7.5 + vec2<f32>(-t * 0.35, t * 0.23));
  let foam_detail = fn1 * 0.65 + fn2 * 0.35;
  let foam_mask = smoothstep(C.params.y, C.params.y + 0.30, foam_ratio + (foam_detail - 0.5) * 0.42);
  let foam_col = vec3<f32>(0.92, 0.96, 1.0) * (0.55 + 0.45 * max(dot(n, sun), 0.0)) + sun_c * 0.05;
  col = mix(col, foam_col, clamp(foam_mask * 0.72, 0.0, 1.0));

  // 边缘软过渡：流体深度接近场景深度时淡出，减少硬切
  let edge = smoothstep(0.0, 0.12, scene_d - d);
  let final_col = mix(scene_col, col, edge);
  return vec4<f32>(tonemap(final_col * exposure), 1.0);
}
