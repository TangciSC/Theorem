// GPU 布料 XPBD 求解内核（wgpu / WGSL）——单工作组常驻求解。
//
// 设计：整个固定步（或一段子步区间）只发一次 dispatch，使用一个工作组（默认 1024 线程）；
// 子步、约束投影与接触阶段之间用 storageBarrier() 同步工作组内的存储内存可见性。
// 这样避免逐颜色/逐阶段 dispatch 的固定开销（实测逐 dispatch 版本 n=33 约 3.0ms/步）。
//
// 状态布局：[f32; 3n] 位置/速度/上一步位置/快照（非 vec4，减少传输与显存）。
// 约束：[vec4<f32>] (i, j, rest, compliance)，按图着色顺序排列；
// 颜色偏移：color_offsets[c]..color_offsets[c+1]。
// 世界盒：box_min/box_max（vec4<f32>），每个粒子/三角面只测候选盒或全部盒。
// 参数（params）：
//   0 h, 1 damp_factor, 2 speed_limit, 3 thickness, 4 face_thickness,
//   5 friction, 6 max_push, 7..9 accel, 10 iterations, 11 inv_h。
// info：[0] n, [1] m, [2] tri_count, [3] box_count, [4] color_count,
//       [5] first_substep, [6] last_substep, [7] contact_passes,
//       [8] use_candidates (1=顶点/三角面都用候选盒 CSR，0=直接遍历全部世界盒)。

const SAT_EPS: f32 = 1.0e-6;
const LEN_EPS: f32 = 1.0e-12;
const WG: u32 = __WG_SIZE__u;

@group(0) @binding(0) var<storage, read_write> pos: array<f32>;
@group(0) @binding(1) var<storage, read_write> vel: array<f32>;
@group(0) @binding(2) var<storage, read_write> prev: array<f32>;
@group(0) @binding(3) var<storage, read_write> snap: array<f32>;
@group(0) @binding(4) var<storage, read> inv_mass: array<f32>;
@group(0) @binding(5) var<storage, read> constraints: array<vec4<f32>>;
@group(0) @binding(6) var<storage, read> color_offsets: array<u32>;
@group(0) @binding(7) var<storage, read> triangles: array<u32>;
@group(0) @binding(8) var<storage, read> inc_offsets: array<u32>;
@group(0) @binding(9) var<storage, read> inc_tris: array<u32>;
@group(0) @binding(10) var<storage, read_write> lambdas: array<f32>;
@group(0) @binding(11) var<storage, read> box_min: array<vec4<f32>>;
@group(0) @binding(12) var<storage, read> box_max: array<vec4<f32>>;
@group(0) @binding(13) var<storage, read> cand_offsets: array<u32>;
@group(0) @binding(14) var<storage, read> cand_boxes: array<u32>;
@group(0) @binding(15) var<storage, read> params: array<f32>;
@group(0) @binding(16) var<storage, read> info: array<u32>;
@group(0) @binding(17) var<storage, read_write> tri_hits: array<vec4<f32>>;
@group(0) @binding(18) var<storage, read_write> prev_fixed: array<f32>;
@group(0) @binding(19) var<storage, read> tri_cand_offsets: array<u32>;
@group(0) @binding(20) var<storage, read> tri_cand_boxes: array<u32>;

// 单工作组内共享的“本接触轮是否发生面接触”标志（工作区原子）。
var<workgroup> face_hit_flag: atomic<u32>;

fn get_pos(i: u32) -> vec3<f32> {
    let b = i * 3u;
    return vec3<f32>(pos[b], pos[b + 1u], pos[b + 2u]);
}

fn set_pos(i: u32, p: vec3<f32>) {
    let b = i * 3u;
    pos[b] = p.x;
    pos[b + 1u] = p.y;
    pos[b + 2u] = p.z;
}

fn get_vel(i: u32) -> vec3<f32> {
    let b = i * 3u;
    return vec3<f32>(vel[b], vel[b + 1u], vel[b + 2u]);
}

fn set_vel(i: u32, p: vec3<f32>) {
    let b = i * 3u;
    vel[b] = p.x;
    vel[b + 1u] = p.y;
    vel[b + 2u] = p.z;
}

fn get_prev(i: u32) -> vec3<f32> {
    let b = i * 3u;
    return vec3<f32>(prev[b], prev[b + 1u], prev[b + 2u]);
}

fn set_prev(i: u32, p: vec3<f32>) {
    let b = i * 3u;
    prev[b] = p.x;
    prev[b + 1u] = p.y;
    prev[b + 2u] = p.z;
}

fn set_prev_fixed(i: u32, p: vec3<f32>) {
    let b = i * 3u;
    prev_fixed[b] = p.x;
    prev_fixed[b + 1u] = p.y;
    prev_fixed[b + 2u] = p.z;
}

fn get_snap(i: u32) -> vec3<f32> {
    let b = i * 3u;
    return vec3<f32>(snap[b], snap[b + 1u], snap[b + 2u]);
}

fn set_snap(i: u32, p: vec3<f32>) {
    let b = i * 3u;
    snap[b] = p.x;
    snap[b + 1u] = p.y;
    snap[b + 2u] = p.z;
}

/// 非弹性法向响应 + 速度级库仑摩擦（与 CPU apply_contact_velocity 同式）。
fn apply_contact_velocity(v: vec3<f32>, normal: vec3<f32>, friction: f32) -> vec3<f32> {
    var vv = v;
    let vn = dot(vv, normal);
    if (vn < 0.0) {
        let normal_impulse = -vn;
        vv = vv + normal * normal_impulse;
        if (friction > 0.0) {
            let vt = vv - normal * dot(vv, normal);
            let tlen = length(vt);
            if (tlen > LEN_EPS) {
                let max_dv = friction * normal_impulse;
                let scale = min(max_dv / tlen, 1.0);
                vv = vv - vt * scale;
            }
        }
    }
    return vv;
}

struct PushResult {
    hit: bool,
    pos: vec3<f32>,
    normal: vec3<f32>,
};

/// 粒子-AABB 碰撞（与 CPU collide_particle_box 同式，含贴面优先轴序 Y/X/Z）。
fn collide_particle_box(p: vec3<f32>, bmin: vec3<f32>, bmax: vec3<f32>, radius: f32) -> PushResult {
    let inside = p.x > bmin.x && p.x < bmax.x
        && p.y > bmin.y && p.y < bmax.y
        && p.z > bmin.z && p.z < bmax.z;
    if (!inside) {
        let q = clamp(p, bmin, bmax);
        let d = p - q;
        let dist = length(d);
        if (dist >= radius) {
            return PushResult(false, p, vec3<f32>(0.0));
        }
        if (dist > LEN_EPS) {
            let n = d / dist;
            return PushResult(true, p + n * (radius - dist), n);
        }
    }
    let dx0 = p.x - bmin.x;
    let dx1 = bmax.x - p.x;
    let dy0 = p.y - bmin.y;
    let dy1 = bmax.y - p.y;
    let dz0 = p.z - bmin.z;
    let dz1 = bmax.z - p.z;
    var best = dy1;
    var normal = vec3<f32>(0.0, 1.0, 0.0);
    if (dy0 < best) { best = dy0; normal = vec3<f32>(0.0, -1.0, 0.0); }
    if (dx0 < best) { best = dx0; normal = vec3<f32>(-1.0, 0.0, 0.0); }
    if (dx1 < best) { best = dx1; normal = vec3<f32>(1.0, 0.0, 0.0); }
    if (dz0 < best) { best = dz0; normal = vec3<f32>(0.0, 0.0, -1.0); }
    if (dz1 < best) { normal = vec3<f32>(0.0, 0.0, 1.0); }
    let push = max(best, 0.0) + radius;
    return PushResult(true, p + normal * push, normal);
}

fn unit_axis(k: u32) -> vec3<f32> {
    if (k == 0u) { return vec3<f32>(1.0, 0.0, 0.0); }
    if (k == 1u) { return vec3<f32>(0.0, 1.0, 0.0); }
    return vec3<f32>(0.0, 0.0, 1.0);
}

struct SatAxis {
    separated: bool,
    depth: f32,
    direction: vec3<f32>,
};

/// 单个 SAT 轴测试（与 CPU test_axis 对应）。
fn sat_axis(axis: vec3<f32>, v0: vec3<f32>, v1: vec3<f32>, v2: vec3<f32>, half: vec3<f32>) -> SatAxis {
    let len = length(axis);
    if (len <= LEN_EPS) {
        return SatAxis(false, 0.0, vec3<f32>(0.0));
    }
    let n = axis / len;
    let p0 = dot(v0, n);
    let p1 = dot(v1, n);
    let p2 = dot(v2, n);
    let tri_min = min(p0, min(p1, p2));
    let tri_max = max(p0, max(p1, p2));
    let r = half.x * abs(n.x) + half.y * abs(n.y) + half.z * abs(n.z);
    if (tri_max < -r - SAT_EPS || tri_min > r + SAT_EPS) {
        return SatAxis(true, 0.0, vec3<f32>(0.0));
    }
    let positive = r - tri_min;
    let negative = tri_max + r;
    if (positive <= negative) {
        return SatAxis(false, positive, n);
    }
    return SatAxis(false, negative, -n);
}

struct Mtv {
    hit: bool,
    normal: vec3<f32>,
    depth: f32,
};

fn point_inside(p: vec3<f32>, bmin: vec3<f32>, bmax: vec3<f32>) -> bool {
    return p.x > bmin.x && p.x < bmax.x
        && p.y > bmin.y && p.y < bmax.y
        && p.z > bmin.z && p.z < bmax.z;
}

/// 三角面-膨胀 AABB SAT（CPU triangle_box_mtv 的 f32 版本；优先布面法线方向）。
fn triangle_box_mtv(a: vec3<f32>, b: vec3<f32>, c: vec3<f32>, bmin: vec3<f32>, bmax: vec3<f32>) -> Mtv {
    let center = (bmin + bmax) * 0.5;
    let half = (bmax - bmin) * 0.5;
    let v0 = a - center;
    let v1 = b - center;
    let v2 = c - center;
    let edge0 = v1 - v0;
    let edge1 = v2 - v1;
    let edge2 = v0 - v2;
    let n_raw = cross(edge0, edge1);

    // 布面平面切开盒子：优先沿布面法线推出（与 CPU 相同）。
    let n_len = length(n_raw);
    if (n_len > LEN_EPS) {
        let n = n_raw / n_len;
        let r_n = half.x * abs(n.x) + half.y * abs(n.y) + half.z * abs(n.z);
        let t = dot(v0, n);
        if (abs(t) < r_n - SAT_EPS) {
            let positive = r_n - t;
            let negative = r_n + t;
            var depth = positive;
            var direction = n;
            if (negative < positive) { depth = negative; direction = -n; }
            if (depth > SAT_EPS) {
                return Mtv(true, direction, depth);
            }
        }
    }

    var best_depth = 3.0e38f;
    var best_axis = vec3<f32>(0.0);
    for (var k = 0u; k < 3u; k++) {
        let r = sat_axis(unit_axis(k), v0, v1, v2, half);
        if (r.separated) { return Mtv(false, vec3<f32>(0.0), 0.0); }
        if (r.depth < best_depth) { best_depth = r.depth; best_axis = r.direction; }
    }
    let rn = sat_axis(n_raw, v0, v1, v2, half);
    if (rn.separated) { return Mtv(false, vec3<f32>(0.0), 0.0); }
    if (rn.depth < best_depth) { best_depth = rn.depth; best_axis = rn.direction; }
    for (var ei = 0u; ei < 3u; ei++) {
        var edge = edge0;
        if (ei == 1u) { edge = edge1; }
        if (ei == 2u) { edge = edge2; }
        for (var ai = 0u; ai < 3u; ai++) {
            let r = sat_axis(cross(edge, unit_axis(ai)), v0, v1, v2, half);
            if (r.separated) { return Mtv(false, vec3<f32>(0.0), 0.0); }
            if (r.depth < best_depth) { best_depth = r.depth; best_axis = r.direction; }
        }
    }
    if (best_depth > 1.0e30f || best_depth <= SAT_EPS || dot(best_axis, best_axis) <= 0.0) {
        return Mtv(false, vec3<f32>(0.0), 0.0);
    }
    return Mtv(true, best_axis, best_depth);
}

// ==================== 每粒子/每约束操作 ====================

fn integrate_one(i: u32) {
    let w = inv_mass[i];
    set_prev(i, get_pos(i));
    if (w <= 0.0) {
        set_vel(i, vec3<f32>(0.0));
        return;
    }
    let h = params[0];
    var v = (get_vel(i) + vec3<f32>(params[7], params[8], params[9]) * h) * params[1];
    let speed_limit = params[2];
    let ls = dot(v, v);
    if (ls > speed_limit * speed_limit) {
        v = v * (speed_limit / sqrt(ls));
    }
    set_vel(i, v);
    set_pos(i, get_pos(i) + v * h);
}

fn project_one(idx: u32) {
    let con = constraints[idx];
    let i = u32(con.x + 0.5);
    let j = u32(con.y + 0.5);
    let rest = con.z;
    let compliance = con.w;
    let wi = inv_mass[i];
    let wj = inv_mass[j];
    let wsum = wi + wj;
    if (wsum <= 0.0 || rest <= 0.0) { return; }
    let delta = get_pos(j) - get_pos(i);
    let len = length(delta);
    if (!(len > LEN_EPS) || !(len < 1.0e30f)) { return; }
    let normal = delta / len;
    let violation = len - rest;
    let h = params[0];
    let alpha = compliance / (h * h);
    let lambda = lambdas[idx];
    let dlambda = (-violation - alpha * lambda) / (wsum + alpha);
    lambdas[idx] = lambda + dlambda;
    let correction = normal * dlambda;
    set_pos(i, get_pos(i) - correction * wi);
    set_pos(j, get_pos(j) + correction * wj);
}

fn velocity_one(i: u32) {
    if (inv_mass[i] > 0.0) {
        set_vel(i, (get_pos(i) - get_prev(i)) * params[11]);
    } else {
        set_vel(i, vec3<f32>(0.0));
    }
}

fn vertex_contact_one(i: u32, tri_count: u32) {
    var p = get_pos(i);
    var v = get_vel(i);
    if (inv_mass[i] > 0.0) {
        let radius = params[3];
        let friction = params[5];
        if (info[8] != 0u) {
            let c0 = cand_offsets[i];
            let c1 = cand_offsets[i + 1u];
            for (var k = c0; k < c1; k++) {
                let bi = cand_boxes[k];
                let r = collide_particle_box(p, box_min[bi].xyz, box_max[bi].xyz, radius);
                if (r.hit) {
                    p = r.pos;
                    v = apply_contact_velocity(v, r.normal, friction);
                }
            }
        } else {
            let box_count = info[3];
            for (var bi = 0u; bi < box_count; bi++) {
                let r = collide_particle_box(p, box_min[bi].xyz, box_max[bi].xyz, radius);
                if (r.hit) {
                    p = r.pos;
                    v = apply_contact_velocity(v, r.normal, friction);
                }
            }
        }
    }
    set_pos(i, p);
    set_vel(i, v);
    // 三角面接触使用本 pass 的位置快照（所有顶点在 face_contact 前已写入）。
    if (tri_count > 0u) {
        set_snap(i, p);
    }
}

/// 三角面接触阶段 A：每个三角形只计算一次 MTV（最多保留前 2 个盒命中），
/// 写入 `tri_hits[2*t + slot] = (normal xyz, depth)`；未命中写 0。
fn face_mtv_triangle(t: u32) {
    let b = t * 3u;
    let ia = triangles[b];
    let ib = triangles[b + 1u];
    let ic = triangles[b + 2u];
    let wa = inv_mass[ia];
    let wb = inv_mass[ib];
    let wc = inv_mass[ic];
    let wsum = wa + wb + wc;
    var h0 = vec4<f32>(0.0);
    var h1 = vec4<f32>(0.0);
    if (wsum > 0.0) {
        let a = get_snap(ia);
        let bb = get_snap(ib);
        let c = get_snap(ic);
        let tri_min = min(a, min(bb, c));
        let tri_max = max(a, max(bb, c));
        let ft = vec3<f32>(params[4]);
        let max_push = params[6];
        let box_count = info[3];
        var hits = 0u;
        var first_box = 0u;
        var last_box = box_count;
        if (info[8] != 0u) {
            first_box = tri_cand_offsets[t];
            last_box = tri_cand_offsets[t + 1u];
        }
        for (var k = first_box; k < last_box; k += 1u) {
            var bi = k;
            if (info[8] != 0u) {
                bi = tri_cand_boxes[k];
            }
            let bmin = box_min[bi].xyz - ft;
            let bmax = box_max[bi].xyz + ft;
            if (tri_max.x < bmin.x || tri_min.x > bmax.x
                || tri_max.y < bmin.y || tri_min.y > bmax.y
                || tri_max.z < bmin.z || tri_min.z > bmax.z) {
                continue;
            }
            if ((wa <= 0.0 && point_inside(a, bmin, bmax))
                || (wb <= 0.0 && point_inside(bb, bmin, bmax))
                || (wc <= 0.0 && point_inside(c, bmin, bmax))) {
                continue;
            }
            let mtv = triangle_box_mtv(a, bb, c, bmin, bmax);
            if (!mtv.hit) { continue; }
            let depth = min(mtv.depth, max_push) + 1.0e-7;
            let rec = vec4<f32>(mtv.normal.x, mtv.normal.y, mtv.normal.z, depth);
            if (hits == 0u) {
                h0 = rec;
                hits = 1u;
            } else if (hits == 1u) {
                h1 = rec;
                hits = 2u;
            }
        }
    }
    tri_hits[t * 2u] = h0;
    tri_hits[t * 2u + 1u] = h1;
}

/// 三角面接触阶段 B：按顶点聚合 incident triangles，应用三角形 MTV 的顶点份额；
/// 每个顶点每轮接触有 `max_push` 的累计位移预算（与 CPU 的每顶点预算一致）。
fn face_apply_vertex(i: u32) {
    let wi = inv_mass[i];
    if (wi <= 0.0) { return; }
    let c0 = inc_offsets[i];
    let c1 = inc_offsets[i + 1u];
    if (c0 == c1) { return; }
    let friction = params[5];
    let max_push = params[6];
    var remaining = max_push;
    var p = get_snap(i);
    var v = get_vel(i);
    var moved = false;
    for (var e = c0; e < c1; e++) {
        let t = inc_tris[e];
        let b = t * 3u;
        let ia = triangles[b];
        let ib = triangles[b + 1u];
        let ic = triangles[b + 2u];
        let wsum = inv_mass[ia] + inv_mass[ib] + inv_mass[ic];
        if (wsum <= 0.0) { continue; }
        let factor = 3.0 / wsum;
        for (var slot = 0u; slot < 2u; slot++) {
            var rec = tri_hits[t * 2u];
            if (slot == 1u) { rec = tri_hits[t * 2u + 1u]; }
            if (rec.w <= 0.0) { continue; }
            let mv = rec.w * factor * wi;
            if (mv <= 0.0 || remaining <= 0.0) { continue; }
            let alpha = min(remaining / mv, 1.0);
            let moved_by = mv * alpha;
            let normal = rec.xyz;
            p = p + normal * moved_by;
            remaining = max(remaining - moved_by, 0.0);
            v = apply_contact_velocity(v, normal, friction);
            moved = true;
        }
    }
    set_pos(i, p);
    set_vel(i, v);
    if (moved) {
        atomicOr(&face_hit_flag, 1u);
    }
}

// ==================== 单工作组全步求解 ====================

@compute @workgroup_size(__WG_SIZE__)
fn solve_range(@builtin(local_invocation_id) lid: vec3<u32>) {
    let tid = lid.x;
    let n = info[0];
    let m = info[1];
    let tri_count = info[2];
    let box_count = info[3];
    let color_count = info[4];
    let first = info[5];
    let last = info[6];
    let pass_count = info[7];
    let reproject = info[9];
    let fixed_steps = max(info[10], 1u);
    let iterations = i32(params[10] + 0.5);

    for (var frame_step = 0u; frame_step < fixed_steps; frame_step += 1u) {
        // 帧级批处理：在最后一个固定步开始时记录位置，供 Java 端渲染插值（previousPositions）。
        if (frame_step + 1u == fixed_steps) {
            var j = tid;
            while (j < n) {
                set_prev_fixed(j, get_pos(j));
                j += WG;
            }
            storageBarrier();
        }
    for (var sub = first; sub < last; sub += 1u) {
        var i = tid;
        while (i < n) {
            integrate_one(i);
            i += WG;
        }
        var k = tid;
        while (k < m) {
            lambdas[k] = 0.0;
            k += WG;
        }
        storageBarrier();

        for (var it = 0; it < iterations; it += 1) {
            for (var c = 0u; c < color_count; c += 1u) {
                let start = color_offsets[c];
                let end = color_offsets[c + 1u];
                var e = start + tid;
                while (e < end) {
                    project_one(e);
                    e += WG;
                }
                storageBarrier();
            }
        }

        i = tid;
        while (i < n) {
            velocity_one(i);
            i += WG;
        }
        storageBarrier();

        if (box_count > 0u) {
            for (var cpass = 0u; cpass < pass_count; cpass += 1u) {
                if (cpass > 0u && cpass <= reproject) {
                    for (var it = 0; it < iterations; it += 1) {
                        for (var c = 0u; c < color_count; c += 1u) {
                            let start = color_offsets[c];
                            let end = color_offsets[c + 1u];
                            var e = start + tid;
                            while (e < end) {
                                project_one(e);
                                e += WG;
                            }
                            storageBarrier();
                        }
                    }
                }
                i = tid;
                while (i < n) {
                    vertex_contact_one(i, tri_count);
                    i += WG;
                }
                storageBarrier();
                if (tri_count > 0u) {
                    if (tid == 0u) {
                        atomicStore(&face_hit_flag, 0u);
                    }
                    workgroupBarrier();
                    // 阶段 A：每个三角形只做一次 SAT（最多保留 2 个盒命中）。
                    i = tid;
                    while (i < tri_count) {
                        face_mtv_triangle(i);
                        i += WG;
                    }
                    storageBarrier();
                    // 阶段 B：每个顶点按 incident triangles 应用自己的份额与预算。
                    i = tid;
                    while (i < n) {
                        face_apply_vertex(i);
                        i += WG;
                    }
                    storageBarrier();
                    workgroupBarrier();
                    // 本轮没有任何面接触 → 与 CPU 一致地提前结束后续接触轮。
                    if (atomicLoad(&face_hit_flag) == 0u) {
                        break;
                    }
                }
            }
        }
        storageBarrier();
    }
    }
}
