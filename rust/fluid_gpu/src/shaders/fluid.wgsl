// 3D PIC/FLIP 流体求解（wgpu compute）。
//
// 布局（全部为本地坐标，原点在域左下前角；域 = nx*ny*nz 个边长为 h 的立方体单元）：
//   - 速度面（MAC 交错网格）：
//       x 面 u(i,j,k)：节点 (i,j,k) 位置 (i*h, (j+.5)h, (k+.5)h)
//       y 面 v(i,j,k)：节点 (i,j,k) 位置 ((i+.5)h, j*h, (k+.5)h)
//       z 面 w(i,j,k)：节点 (i,j,k) 位置 ((i+.5)h, (j+.5)h, k*h)
//     都存放在 (nx+1)(ny+1)(nz+1) 个 node 的 grid.xyz 里。
//   - 单元量（密度、cell_class、压力、rhs）存放在 node(i,j,k)（i<nx,j<ny,k<nz）。
//   - 外层一圈单元与 solid 掩码标记的单元为 SOLID；P2G 用三线性权重、16.16 定点整数
//     atomicAdd 累加（顺序无关，因此 P2G 逐位确定）。
//   - 自由表面：粒子数 > 0 的单元为 FLUID；空气单元压力为 0（Dirichlet）。
//   - 压力缩放：p' = p*dt/(rho*h)，project 为 u -= grad(p')。
//   - G2P：FLIP/PIC 混合 + RK2 中点平流；固体单元内粒子沿最近可离开面推出；
//     域边界与 solid 单元的法向速度清零。
//   - 泡沫：vel.w 存每粒子 foam（自由表面附近高速粒子生成、缓慢衰减），供渲染使用。

struct Params {
  dims: vec4<u32>,       // nx, ny, nz, active particle count
  grid: vec4<f32>,       // h, 1/h, dt, flip_ratio
  gravity: vec4<f32>,    // gravity xyz, unused
  wind: vec4<f32>,       // wind xyz, unused
  p0: vec4<f32>,         // viscosity, sor omega, rest density, density correction gain
  p1: vec4<f32>,         // max speed, foam speed threshold, foam gain, foam decay
  p2: vec4<f32>,         // particle wall margin, unused, unused, unused
  push: vec4<f32>,       // push sphere center xyz, radius (0 = off)
  push_vel: vec4<f32>,   // push sphere velocity xyz, strength 0..1
  extents: vec4<f32>,    // nx*h, ny*h, nz*h, unused
  spray0: vec4<f32>,     // emit speed threshold, full dt, drag per second, emission rate
  spray1: vec4<f32>,     // size min (world), size max (world), life min, life max
  spray2: vec4<u32>,     // ring capacity (power of two), out capacity, seed, unused
  dispatch: vec4<u32>,   // node row span, particle row span, unused, unused
};

@group(0) @binding(0) var<uniform> P: Params;
@group(0) @binding(1) var<storage, read_write> pos: array<vec4<f32>>;
@group(0) @binding(2) var<storage, read_write> vel: array<vec4<f32>>;
@group(0) @binding(3) var<storage, read_write> accum: array<atomic<i32>>;
@group(0) @binding(4) var<storage, read_write> grid: array<vec4<f32>>;
@group(0) @binding(5) var<storage, read_write> grid_prev: array<vec4<f32>>;
@group(0) @binding(6) var<storage, read_write> grid_tmp: array<vec4<f32>>;
@group(0) @binding(7) var<storage, read_write> cell_class: array<u32>;
@group(0) @binding(8) var<storage, read> solid: array<u32>;
@group(0) @binding(9) var<storage, read_write> pressure: array<f32>;
@group(0) @binding(10) var<storage, read_write> rhs: array<f32>;
@group(0) @binding(11) var<storage, read_write> stats: array<atomic<u32>>;
@group(0) @binding(12) var<storage, read_write> spray_pos: array<vec4<f32>>;   // xyz, life remaining
@group(0) @binding(13) var<storage, read_write> spray_vel: array<vec4<f32>>;   // vx,vy,vz,size
@group(0) @binding(14) var<storage, read_write> spray_out: array<vec4<f32>>;   // x,y,z,size (render snapshot)
@group(0) @binding(15) var<storage, read_write> spray_meta: array<atomic<u32>>; // [0] persistent ring cursor

const FLUID: u32 = 0u;
const AIR: u32 = 1u;
const SOLID: u32 = 2u;
const FIXED: f32 = 65536.0;
const ACC_STRIDE: u32 = 8u;
const FIXED_LIMIT: f32 = 2000000000.0;

fn NX() -> u32 { return P.dims.x + 1u; }
fn NY() -> u32 { return P.dims.y + 1u; }
fn NZ() -> u32 { return P.dims.z + 1u; }
fn numNodes() -> u32 { return NX() * NY() * NZ(); }
// 大网格/多粒子的一维工作组数可能超过 65535；Host 以 2D dispatch 执行并用行跨度还原索引。
fn nodeIndex(id: vec3<u32>) -> u32 { return id.x + id.y * P.dispatch.x; }
fn particleIndex(id: vec3<u32>) -> u32 { return id.x + id.y * P.dispatch.y; }
fn node(i: u32, j: u32, k: u32) -> u32 { return i + NX() * (j + NY() * k); }
fn nodeI(c: vec3<i32>) -> u32 { return node(u32(c.x), u32(c.y), u32(c.z)); }
fn coordOf(idx: u32) -> vec3<u32> {
  let nx = NX();
  let ny = NY();
  return vec3<u32>(idx % nx, (idx / nx) % ny, idx / (nx * ny));
}
fn h() -> f32 { return P.grid.x; }
fn dt() -> f32 { return P.grid.z; }
fn inCells(c: vec3<i32>) -> bool {
  return all(c >= vec3<i32>(0)) && all(c < vec3<i32>(P.dims.xyz));
}
fn cellSolid(c: vec3<i32>) -> bool {
  if (!inCells(c)) { return true; }
  return solid[nodeI(c)] != 0u;
}
fn typeAt(c: vec3<i32>) -> u32 {
  if (!inCells(c)) { return SOLID; }
  return cell_class[nodeI(c)];
}

/// 仅“内部障碍”（世界/场景盒体）算作固体；域外圈水槽壁不算，避免水面拍壁/拍到顶时满屏泡沫。
fn interiorSolid(c: vec3<i32>) -> bool {
  let lo = vec3<i32>(1);
  let hi = vec3<i32>(P.dims.xyz) - vec3<i32>(1);
  if (any(c < lo) || any(c >= hi)) { return false; }
  return typeAt(c) == SOLID;
}

// ---------------------------------------------------------------- clear / P2G

@compute @workgroup_size(64)
fn clear_grid(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let b = idx * ACC_STRIDE;
  for (var c = 0u; c < ACC_STRIDE; c++) {
    atomicStore(&accum[b + c], 0);
  }
}

fn splat(slot: u32, g: vec3<f32>, value: f32, want_value: bool) {
  let dims_i = vec3<i32>(P.dims.xyz);
  let b = clamp(vec3<i32>(floor(g)), vec3<i32>(0), dims_i - vec3<i32>(1));
  let f = clamp(g - vec3<f32>(b), vec3<f32>(0.0), vec3<f32>(1.0));
  for (var dk = 0; dk < 2; dk++) {
    for (var dj = 0; dj < 2; dj++) {
      for (var di = 0; di < 2; di++) {
        let w = select(1.0 - f.x, f.x, di == 1)
              * select(1.0 - f.y, f.y, dj == 1)
              * select(1.0 - f.z, f.z, dk == 1);
        let idx = nodeI(b + vec3<i32>(di, dj, dk)) * ACC_STRIDE;
        if (want_value) {
          let wv = clamp(round(value * w * FIXED), -FIXED_LIMIT, FIXED_LIMIT);
          let ww = clamp(round(w * FIXED), 0.0, FIXED_LIMIT);
          atomicAdd(&accum[idx + slot], i32(wv));
          atomicAdd(&accum[idx + 3u + slot], i32(ww));
        } else {
          let ww = clamp(round(w * FIXED), 0.0, FIXED_LIMIT);
          atomicAdd(&accum[idx + 6u], i32(ww));
        }
      }
    }
  }
}

@compute @workgroup_size(64)
fn p2g(@builtin(global_invocation_id) id: vec3<u32>) {
  let i = particleIndex(id);
  if (i >= P.dims.w) { return; }
  let g = pos[i].xyz * P.grid.y;
  let vmax = P.p1.x;
  let v = clamp(vel[i].xyz, vec3<f32>(-vmax), vec3<f32>(vmax));
  splat(0u, g - vec3<f32>(0.0, 0.5, 0.5), v.x, true);
  splat(1u, g - vec3<f32>(0.5, 0.0, 0.5), v.y, true);
  splat(2u, g - vec3<f32>(0.5, 0.5, 0.0), v.z, true);
  splat(0u, g - vec3<f32>(0.5, 0.5, 0.5), 0.0, false);
  let c = clamp(vec3<i32>(floor(g)), vec3<i32>(0), vec3<i32>(P.dims.xyz) - vec3<i32>(1));
  atomicAdd(&accum[nodeI(c) * ACC_STRIDE + 7u], 1);
}

// 归一化加权和、保存旧网格（FLIP delta）、按粒子数 + solid 掩码分类单元。
@compute @workgroup_size(64)
fn normalize_grid(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let b = idx * ACC_STRIDE;
  var v = vec4<f32>(0.0);
  for (var c = 0u; c < 3u; c++) {
    let ws = f32(atomicLoad(&accum[b + 3u + c]));
    if (ws > 0.0) { v[c] = f32(atomicLoad(&accum[b + c])) / ws; }
  }
  v.w = f32(atomicLoad(&accum[b + 6u])) / FIXED;
  grid[idx] = v;
  grid_prev[idx] = v;
  let q = coordOf(idx);
  var t = SOLID;
  if (q.x < P.dims.x && q.y < P.dims.y && q.z < P.dims.z) {
    if (solid[idx] == 0u && atomicLoad(&accum[b + 7u]) > 0) {
      t = FLUID;
    } else if (solid[idx] == 0u) {
      t = AIR;
    }
  }
  cell_class[idx] = t;
}

// ---------------------------------------------------------------- forces / viscosity

fn wallFace(c: vec3<i32>, axis: u32) -> bool {
  var o = vec3<i32>(0);
  o[axis] = 1;
  return typeAt(c - o) == SOLID || typeAt(c) == SOLID;
}

fn faceWorld(c: vec3<u32>, axis: u32) -> vec3<f32> {
  var off = vec3<f32>(0.5);
  off[axis] = 0.0;
  return (vec3<f32>(c) + off) * h();
}

@compute @workgroup_size(64)
fn apply_forces(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let q = coordOf(idx);
  let c = vec3<i32>(q);
  var v = grid[idx];
  let d = dt();
  for (var a = 0u; a < 3u; a++) {
    var comp = v[a] + (P.gravity[a] + P.wind[a]) * d;
    if (P.push.w > 0.0 && P.push_vel.w > 0.0) {
      let fp = faceWorld(q, a);
      let dd = length(fp - P.push.xyz);
      if (dd < P.push.w) {
        let s = P.push_vel.w * (1.0 - dd / P.push.w);
        comp = mix(comp, P.push_vel[a], s);
      }
    }
    if (wallFace(c, a)) { comp = 0.0; }
    v[a] = comp;
  }
  v.w = grid[idx].w;
  grid[idx] = v;
}

@compute @workgroup_size(64)
fn diffuse(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let c = vec3<i32>(coordOf(idx));
  let v = grid[idx];
  var o = v;
  let k = min(P.p0.x * dt() * P.grid.y * P.grid.y, 1.0 / 6.0);
  let lim = vec3<i32>(P.dims.xyz);
  for (var a = 0u; a < 3u; a++) {
    if (wallFace(c, a)) { continue; }
    var lap = 0.0;
    for (var e = 0u; e < 3u; e++) {
      var d = vec3<i32>(0);
      d[e] = 1;
      let cp = c + d;
      let cm = c - d;
      if (all(cp <= lim)) { lap += grid[nodeI(cp)][a] - v[a]; }
      if (all(cm >= vec3<i32>(0))) { lap += grid[nodeI(cm)][a] - v[a]; }
    }
    o[a] = v[a] + k * lap;
  }
  grid_tmp[idx] = vec4<f32>(o.xyz, v.w);
}

@compute @workgroup_size(64)
fn copy_tmp_to_grid(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  grid[idx] = vec4<f32>(grid_tmp[idx].xyz, grid[idx].w);
}

// ---------------------------------------------------------------- pressure

@compute @workgroup_size(64)
fn divergence(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let c = vec3<i32>(coordOf(idx));
  if (typeAt(c) != FLUID) {
    rhs[idx] = 0.0;
    pressure[idx] = 0.0;
    return;
  }
  let v = grid[idx];
  var D = (grid[nodeI(c + vec3<i32>(1, 0, 0))].x - v.x)
        + (grid[nodeI(c + vec3<i32>(0, 1, 0))].y - v.y)
        + (grid[nodeI(c + vec3<i32>(0, 0, 1))].z - v.z);
  let rest = P.p0.z;
  if (rest > 0.0 && P.p0.w > 0.0) {
    let compression = (v.w - rest) / rest;
    if (compression > 0.0) {
      D -= P.p0.w * compression * h() / dt();
    }
  }
  rhs[idx] = -D;
}

fn neighbourSum(c: vec3<i32>) -> vec2<f32> {
  var diag = 0.0;
  var s = 0.0;
  for (var e = 0u; e < 3u; e++) {
    for (var sgn = -1; sgn <= 1; sgn += 2) {
      var d = vec3<i32>(0);
      d[e] = sgn;
      let n = c + d;
      let t = typeAt(n);
      if (t != SOLID) { diag += 1.0; }
      if (t == FLUID) { s += pressure[nodeI(n)]; }
    }
  }
  return vec2<f32>(diag, s);
}

fn rbUpdate(idx: u32, parity: u32) {
  if (idx >= numNodes()) { return; }
  let q = coordOf(idx);
  if (((q.x + q.y + q.z) & 1u) != parity) { return; }
  let c = vec3<i32>(q);
  if (typeAt(c) != FLUID) { return; }
  let ns = neighbourSum(c);
  if (ns.x == 0.0) { return; }
  let gs = (rhs[idx] + ns.y) / ns.x;
  let w = P.p0.y;
  pressure[idx] = (1.0 - w) * pressure[idx] + w * gs;
}

@compute @workgroup_size(64)
fn rb_red(@builtin(global_invocation_id) id: vec3<u32>) { rbUpdate(nodeIndex(id), 0u); }

@compute @workgroup_size(64)
fn rb_black(@builtin(global_invocation_id) id: vec3<u32>) { rbUpdate(nodeIndex(id), 1u); }

fn pAt(c: vec3<i32>) -> f32 {
  if (typeAt(c) == FLUID) { return pressure[nodeI(c)]; }
  return 0.0;
}

@compute @workgroup_size(64)
fn project(@builtin(global_invocation_id) id: vec3<u32>) {
  let idx = nodeIndex(id);
  if (idx >= numNodes()) { return; }
  let c = vec3<i32>(coordOf(idx));
  var v = grid[idx];
  let pc = pAt(c);
  for (var a = 0u; a < 3u; a++) {
    var o = vec3<i32>(0);
    o[a] = 1;
    let ta = typeAt(c - o);
    let tb = typeAt(c);
    if (ta == SOLID || tb == SOLID) {
      v[a] = 0.0;
    } else if (ta == FLUID || tb == FLUID) {
      v[a] = v[a] - (pc - pAt(c - o));
    }
  }
  v.w = grid[idx].w;
  grid[idx] = v;
}

// ---------------------------------------------------------------- G2P + advection

fn faceValid(c: vec3<i32>, axis: u32) -> bool {
  var o = vec3<i32>(0);
  o[axis] = 1;
  return typeAt(c - o) == FLUID || typeAt(c) == FLUID;
}

// 三线性插值某一速度分量（仅使用相邻单元至少一侧为 FLUID 的面）；返回 (sum, weight)。
fn sampleComp(g_world: vec3<f32>, axis: u32, old: bool) -> vec2<f32> {
  var off = vec3<f32>(0.5);
  off[axis] = 0.0;
  let g = g_world - off;
  let b = clamp(vec3<i32>(floor(g)), vec3<i32>(0), vec3<i32>(P.dims.xyz) - vec3<i32>(1));
  let f = clamp(g - vec3<f32>(b), vec3<f32>(0.0), vec3<f32>(1.0));
  var s = 0.0;
  var ws = 0.0;
  for (var dk = 0; dk < 2; dk++) {
    for (var dj = 0; dj < 2; dj++) {
      for (var di = 0; di < 2; di++) {
        let c = b + vec3<i32>(di, dj, dk);
        let w = select(1.0 - f.x, f.x, di == 1)
              * select(1.0 - f.y, f.y, dj == 1)
              * select(1.0 - f.z, f.z, dk == 1);
        if (w > 0.0 && faceValid(c, axis)) {
          var value = 0.0;
          if (old) { value = grid_prev[nodeI(c)][axis]; } else { value = grid[nodeI(c)][axis]; }
          s += w * value;
          ws += w;
        }
      }
    }
  }
  return vec2<f32>(s, ws);
}

fn sampleVel(world_pos: vec3<f32>, fallback: vec3<f32>, old: bool) -> vec3<f32> {
  let g = world_pos * P.grid.y;
  var v = fallback;
  for (var a = 0u; a < 3u; a++) {
    let r = sampleComp(g, a, old);
    if (r.y > 0.0) { v[a] = r.x / r.y; }
  }
  return v;
}

// 从 solid 单元中推出到最近的可离开面（最多 3 次，处理角落/多格重叠）。
fn resolveSolid(p0: vec3<f32>, v: ptr<function, vec3<f32>>) -> vec3<f32> {
  var p = p0;
  let hh = h();
  let eps = 0.02 * hh;
  for (var it = 0; it < 3; it++) {
    let c = vec3<i32>(floor(p / hh));
    if (!cellSolid(c)) { break; }
    let cmin = vec3<f32>(c) * hh;
    let cmax = cmin + vec3<f32>(hh);
    var best = 1.0e30;
    var best_p = p;
    var best_axis = 0u;
    var best_sign = 0.0;
    for (var a = 0u; a < 3u; a++) {
      var o = vec3<i32>(0);
      o[a] = 1;
      if (!cellSolid(c - o)) {
        let dist = p[a] - cmin[a] + eps;
        if (dist < best) {
          best = dist;
          best_p = p;
          best_p[a] = cmin[a] - eps;
          best_axis = a;
          best_sign = -1.0;
        }
      }
      if (!cellSolid(c + o)) {
        let dist = cmax[a] - p[a] + eps;
        if (dist < best) {
          best = dist;
          best_p = p;
          best_p[a] = cmax[a] + eps;
          best_axis = a;
          best_sign = 1.0;
        }
      }
    }
    if (best > 1.0e29) { break; }
    p = best_p;
    let vv = *v;
    var nv = vv;
    // 从负侧（min 面）离开：朝负方向的法向速度清零；正侧对称。
    if (best_axis == 0u) {
      nv.x = select(max(vv.x, 0.0), min(vv.x, 0.0), best_sign > 0.0);
    } else if (best_axis == 1u) {
      nv.y = select(max(vv.y, 0.0), min(vv.y, 0.0), best_sign > 0.0);
    } else {
      nv.z = select(max(vv.z, 0.0), min(vv.z, 0.0), best_sign > 0.0);
    }
    *v = nv;
  }
  return p;
}

@compute @workgroup_size(64)
fn g2p(@builtin(global_invocation_id) id: vec3<u32>) {
  let i = particleIndex(id);
  if (i >= P.dims.w) { return; }
  let x = pos[i].xyz;
  let old_v = vel[i].xyz;
  let foam = vel[i].w;
  let v_new = sampleVel(x, old_v, false);
  let v_old = sampleVel(x, old_v, true);
  let flip = old_v + (v_new - v_old);
  var v = mix(v_new, flip, P.grid.w);
  let d = dt();
  // RK2 中点平流使用投影后的新网格
  let v1 = sampleVel(x, v, false);
  let xm = x + 0.5 * d * v1;
  let v2 = sampleVel(xm, v, false);
  var xn = x + d * v2;
  // 域边界（外层 solid 单元）夹取；法向速度清零
  let margin = P.p2.x;
  let lo = vec3<f32>(h() + margin);
  let hi = vec3<f32>(P.extents.xyz) - vec3<f32>(h() + margin);
  for (var a = 0u; a < 3u; a++) {
    if (xn[a] < lo[a]) { xn[a] = lo[a]; v[a] = max(v[a], 0.0); }
    if (xn[a] > hi[a]) { xn[a] = hi[a]; v[a] = min(v[a], 0.0); }
  }
  let vp = &v;
  xn = resolveSolid(xn, vp);
  var vv = *vp;
  let vmax = P.p1.x;
  // 逐分量钳制（显式 min/max，避免某些后端对向量 clamp 的边界行为差异）。
  vv = min(max(vv, vec3<f32>(-vmax)), vec3<f32>(vmax));
  // 再做一次速度模长钳制：真正的最大速率 ≤ vmax（分量钳制允许 √3·vmax）。
  let speed_now = length(vv);
  if (speed_now > vmax) {
    vv = vv * (vmax / speed_now);
  }
  pos[i] = vec4<f32>(xn, 1.0);
  vel[i] = vec4<f32>(vv, foam);
  atomicMax(&stats[0], bitcast<u32>(length(vv)));
}

// ---------------------------------------------------------------- foam

@compute @workgroup_size(64)
fn update_foam(@builtin(global_invocation_id) id: vec3<u32>) {
  let i = particleIndex(id);
  if (i >= P.dims.w) { return; }
  let p = pos[i].xyz;
  let c = vec3<i32>(floor(p / h()));
  var surface = false;
  var near_solid = false;
  if (typeAt(c) == FLUID) {
    for (var a = 0u; a < 3u; a++) {
      var o = vec3<i32>(0);
      o[a] = 1;
      if (typeAt(c + o) == AIR || typeAt(c - o) == AIR) {
        surface = true;
      }
      if (interiorSolid(c + o) || interiorSolid(c - o)) {
        near_solid = true;
      }
      if (interiorSolid(c + o * 2) || interiorSolid(c - o * 2)) {
        near_solid = true;
      }
    }
  }
  let speed = length(vel[i].xyz);
  let threshold = P.p1.y;
  let gain = P.p1.z;
  let decay = P.p1.w;
  var foam = vel[i].w * decay;
  // 泡沫来自撞岸/撞底等冲击卷吸空气（近固体 + 自由表面 + 高速），而不是自由落体阶段。
  if (surface && near_solid) {
    let foam_target = clamp((speed - threshold) * gain, 0.0, 1.0);
    foam = max(foam, foam_target);
  }
  vel[i] = vec4<f32>(vel[i].xyz, clamp(foam, 0.0, 1.0));
  // 把 foam 同时写入 pos.w（原本固定为 1），让紧凑渲染回读只需拷贝 pos 缓冲
  // 即可拿到 xyz+foam；物理 step 只使用 pos.xyz，不受影响。
  pos[i] = vec4<f32>(pos[i].xyz, clamp(foam, 0.0, 1.0));
}

// ---------------------------------------------------------------- secondary spray / droplets
//
// 高速自由表面粒子（靠近内部固体或已带泡沫、速度超过阈值）发射小飞沫：
//   - 持久环形槽 spray_pos/spray_vel：最多 SPRAY_CAPACITY 个存活飞沫；
//   - 每步先 update_spray 积分上一步存活飞沫，再 emit_spray 从当前粒子场补发新飞沫；
//   - 两者都把存活/新生飞沫追加到 spray_out（最多 SPRAY_OUT_CAPACITY 个），供回读渲染；
//   - 输出顺序依赖原子追加，非逐位确定（渲染为加色、顺序无关），不影响主水体确定性。

const SPRAY_GRAVITY: f32 = 1.0;

fn sprayRand(state: ptr<function, u32>) -> f32 {
  *state = *state * 1664525u + 1013904223u;
  return f32((*state >> 8u) & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

@compute @workgroup_size(64)
fn update_spray(@builtin(global_invocation_id) id: vec3<u32>) {
  let i = id.x;
  if (i >= P.spray2.x) { return; }
  let state = spray_pos[i];
  if (!(state.w > 0.0)) { return; }
  let dt = P.spray0.y;
  let vel = spray_vel[i];
  var life = state.w - dt;
  if (life <= 0.0) {
    spray_pos[i] = vec4<f32>(state.xyz, 0.0);
    return;
  }
  var p = state.xyz + vel.xyz * dt;
  var v = vel.xyz + (P.gravity.xyz + P.wind.xyz) * dt;
  v *= max(0.0, 1.0 - P.spray0.z * dt);
  let hh = h();
  let c = vec3<i32>(floor(p / hh));
  if (cellSolid(c)) {
    spray_pos[i] = vec4<f32>(state.xyz, 0.0);
    return;
  }
  let lo = vec3<f32>(hh);
  let hi = P.extents.xyz - vec3<f32>(hh);
  if (any(p < lo) || any(p > hi)) {
    spray_pos[i] = vec4<f32>(state.xyz, 0.0);
    return;
  }
  spray_pos[i] = vec4<f32>(p, life);
  spray_vel[i] = vec4<f32>(v, vel.w);
  let out_idx = atomicAdd(&stats[5], 1u);
  if (out_idx < P.spray2.y) {
    spray_out[out_idx] = vec4<f32>(p, vel.w);
  }
}

@compute @workgroup_size(64)
fn emit_spray(@builtin(global_invocation_id) id: vec3<u32>) {
  let i = particleIndex(id);
  if (i >= P.dims.w) { return; }
  let p = pos[i].xyz;
  let hh = h();
  let c = vec3<i32>(floor(p / hh));
  if (typeAt(c) != FLUID) { return; }
  let speed = length(vel[i].xyz);
  let threshold = P.spray0.x;
  if (!(speed > threshold)) { return; }
  var surface = false;
  var near_solid = false;
  for (var a = 0u; a < 3u; a++) {
    var o = vec3<i32>(0);
    o[a] = 1;
    if (typeAt(c + o) == AIR || typeAt(c - o) == AIR) { surface = true; }
    if (interiorSolid(c + o) || interiorSolid(c - o)) { near_solid = true; }
    if (interiorSolid(c + o * 2) || interiorSolid(c - o * 2)) { near_solid = true; }
  }
  if (!surface) { return; }
  // 只在冲击区（近固体或已产生泡沫）发飞沫，避免自由落体阶段产生喷泉。
  if (!(near_solid || vel[i].w > 0.04)) { return; }
  var rng = i * 747796405u + P.spray2.z * 2891336453u + 0x9E3779B9u;
  let r0 = sprayRand(&rng);
  let prob = clamp((speed - threshold) * P.spray0.w * P.spray0.y, 0.0, 0.45);
  if (r0 >= prob) { return; }
  let r1 = sprayRand(&rng);
  let r2 = sprayRand(&rng);
  let r3 = sprayRand(&rng);
  let r4 = sprayRand(&rng);
  let r5 = sprayRand(&rng);
  let r6 = sprayRand(&rng);
  let r7 = sprayRand(&rng);
  let r8 = sprayRand(&rng);
  let r9 = sprayRand(&rng);
  let r10 = sprayRand(&rng);
  let life = mix(P.spray1.z, P.spray1.w, r1);
  let size = mix(P.spray1.x, P.spray1.y, r2);
  let jitter = (vec3<f32>(r3, r4, r5) - vec3<f32>(0.5)) * (hh * 0.35);
  let x = p + jitter + vec3<f32>(0.0, size * 0.6, 0.0);
  let dir = normalize(vec3<f32>(r6 - 0.5, 0.35 + 0.65 * r7, r8 - 0.5) + vec3<f32>(0.0, 0.25, 0.0));
  let burst = 0.75 + 0.22 * (speed - threshold);
  let v = vel[i].xyz * 0.55 + dir * burst + P.wind.xyz * 0.12;
  let ring = atomicAdd(&spray_meta[0], 1u) & (P.spray2.x - 1u);
  // 仅在寿命大于 0 时写入槽；极端情况下覆盖旧飞沫是可接受的环形策略。
  spray_pos[ring] = vec4<f32>(x, max(life, 0.05));
  spray_vel[ring] = vec4<f32>(v, size);
  let out_idx = atomicAdd(&stats[5], 1u);
  if (out_idx < P.spray2.y) {
    spray_out[out_idx] = vec4<f32>(x, size);
  }
}
