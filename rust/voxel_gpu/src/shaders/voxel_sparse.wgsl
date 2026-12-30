// 稀疏批量深轮采样内核（P1.1）
//
// 与 P1 逐格内核的区别：
// - **一个线程 = 一个采样点**：CPU 只提交「无法推断、必须实测」的样本（稀疏）；
// - 整批请求合并成**一次 dispatch**：彻底消除逐格提交的固定开销；
// - 输出为批内全局位图（atomicOr），CPU 再按请求切片。
// 场景数据（BVH/三角形）常驻显存，每个 voxelize 会话只上传一次。

struct Params {
    count: u32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
};

@group(0) @binding(0) var<storage, read> node_bounds: array<f32>;
@group(0) @binding(1) var<storage, read> node_ctrl: array<u32>;
@group(0) @binding(2) var<storage, read> tris: array<f32>;
@group(0) @binding(3) var<storage, read> tri_orient: array<i32>;
// xyz = 采样点世界坐标；w = solid 标志（0 奇偶 / 1 winding）
@group(0) @binding(4) var<storage, read> positions: array<vec4<f32>>;
@group(0) @binding(5) var<uniform> params: Params;
@group(0) @binding(6) var<storage, read_write> out_bits: array<atomic<u32>>;
@group(0) @binding(7) var<storage, read_write> out_guard: array<atomic<u32>>;

const INTERNAL: u32 = 0xFFFFFFFFu;
const T_EPS: f32 = 1e-7;

fn node_min(n: u32, k: u32) -> f32 { return node_bounds[n * 6u + k]; }
fn node_max(n: u32, k: u32) -> f32 { return node_bounds[n * 6u + 3u + k]; }

fn aabb_x(p: vec3<f32>, n: u32) -> bool {
    if node_max(n, 0u) - p.x < 0.0 { return false; }
    return p.y >= node_min(n, 1u) && p.y <= node_max(n, 1u)
        && p.z >= node_min(n, 2u) && p.z <= node_max(n, 2u);
}
fn aabb_y(p: vec3<f32>, n: u32) -> bool {
    if node_max(n, 1u) - p.y < 0.0 { return false; }
    return p.x >= node_min(n, 0u) && p.x <= node_max(n, 0u)
        && p.z >= node_min(n, 2u) && p.z <= node_max(n, 2u);
}
fn aabb_z(p: vec3<f32>, n: u32) -> bool {
    if node_max(n, 2u) - p.z < 0.0 { return false; }
    return p.x >= node_min(n, 0u) && p.x <= node_max(n, 0u)
        && p.y >= node_min(n, 1u) && p.y <= node_max(n, 1u);
}
fn aabb_axis(p: vec3<f32>, n: u32, axis: u32) -> bool {
    if axis == 0u { return aabb_x(p, n); }
    if axis == 1u { return aabb_y(p, n); }
    return aabb_z(p, n);
}

fn tri_intersect(p: vec3<f32>, axis: u32, ti: u32, guard_det_rel: f32, guard_bary: f32, guard_t: f32) -> vec4<f32> {
    let b = ti * 9u;
    let v0 = vec3<f32>(tris[b], tris[b + 1u], tris[b + 2u]);
    let e1 = vec3<f32>(tris[b + 3u], tris[b + 4u], tris[b + 5u]);
    let e2 = vec3<f32>(tris[b + 6u], tris[b + 7u], tris[b + 8u]);
    var d: vec3<f32>;
    if axis == 0u { d = vec3<f32>(1.0, 0.0, 0.0); }
    else if axis == 1u { d = vec3<f32>(0.0, 1.0, 0.0); }
    else { d = vec3<f32>(0.0, 0.0, 1.0); }

    var res = vec4<f32>(0.0, 0.0, 0.0, 0.0);
    let pvec = cross(d, e2);
    let det = dot(e1, pvec);
    let det_scale = length(e1) * length(e2);
    if det == 0.0 { return res; }
    if abs(det) < guard_det_rel * det_scale { res.w = 1.0; }
    let inv = 1.0 / det;
    let tvec = p - v0;
    let u = dot(tvec, pvec) * inv;
    if (u > -guard_bary && u < guard_bary) || (u > 1.0 - guard_bary && u < 1.0 + guard_bary) { res.y = 1.0; }
    if u < -guard_bary || u > 1.0 + guard_bary { return res; }
    if u < 0.0 || u > 1.0 { return res; }
    let qvec = cross(tvec, e1);
    let v = dot(d, qvec) * inv;
    let w = 1.0 - u - v;
    if (v > -guard_bary && v < guard_bary) || (w > -guard_bary && w < guard_bary) { res.y = 1.0; }
    if v < -guard_bary || w < -guard_bary { return res; }
    if v < 0.0 || w < 0.0 { return res; }
    let t = dot(e2, qvec) * inv;
    if t > -guard_t && t < T_EPS + guard_t { res.z = 1.0; }
    if t <= T_EPS { return res; }
    res.x = 1.0;
    return res;
}

fn axis_value(p: vec3<f32>, axis: u32, solid: bool, guard_det_rel: f32, guard_bary: f32, guard_t: f32) -> vec4<f32> {
    var stack: array<u32, 32>;
    var sp: u32 = 0u;
    var idx: u32 = 0u;
    var acc = vec4<f32>(0.0, 0.0, 0.0, 0.0);
    loop {
        if aabb_axis(p, idx, axis) {
            let cnt = node_ctrl[idx * 3u + 1u];
            if cnt != INTERNAL {
                let first = node_ctrl[idx * 3u + 0u];
                for (var i: u32 = 0u; i < cnt; i = i + 1u) {
                    let r = tri_intersect(p, axis, first + i, guard_det_rel, guard_bary, guard_t);
                    if r.x > 0.5 {
                        if solid {
                            acc.x = acc.x + f32(tri_orient[(first + i) * 3u + axis]);
                        } else {
                            acc.x = acc.x + 1.0;
                        }
                    }
                    acc.y = max(acc.y, r.y);
                    acc.z = max(acc.z, r.z);
                    acc.w = max(acc.w, r.w);
                }
            } else {
                stack[sp] = node_ctrl[idx * 3u + 2u];
                sp = sp + 1u;
                idx = node_ctrl[idx * 3u + 0u];
                continue;
            }
        }
        if sp == 0u { break; }
        sp = sp - 1u;
        idx = stack[sp];
    }
    return acc;
}

fn axis_inside(v: f32, solid: bool) -> bool {
    if solid { return v != 0.0; }
    return u32(abs(v)) % 2u == 1u;
}

fn sample_inside(p: vec3<f32>, solid: bool, guard_det_rel: f32, guard_bary: f32, guard_t: f32) -> vec4<f32> {
    let a = axis_value(p, 0u, solid, guard_det_rel, guard_bary, guard_t);
    let b = axis_value(p, 1u, solid, guard_det_rel, guard_bary, guard_t);
    let ia = axis_inside(a.x, solid);
    let ib = axis_inside(b.x, solid);
    if ia == ib {
        return vec4<f32>(select(0.0, 1.0, ia), max(a.y, b.y), max(a.z, b.z), max(a.w, b.w));
    }
    let c = axis_value(p, 2u, solid, guard_det_rel, guard_bary, guard_t);
    return vec4<f32>(select(0.0, 1.0, axis_inside(c.x, solid)),
        max(max(a.y, b.y), c.y), max(max(a.z, b.z), c.z), max(max(a.w, b.w), c.w));
}

@compute @workgroup_size(256)
fn main(@builtin(global_invocation_id) gid3: vec3<u32>) {
    let gid = gid3.x;
    if gid >= params.count { return; }
    let item = positions[gid];
    let p = item.xyz;
    let solid = item.w > 0.5;
    // 守卫阈值目前用固定常量（P0 实测 0 错配且覆盖足够）；后续可参数化
    let s = sample_inside(p, solid, 1e-6, 1e-4, 1e-4);
    let w = gid >> 5u;
    let bit = 1u << (gid & 31u);
    if s.x > 0.5 { atomicOr(&out_bits[w], bit); }
    if s.y > 0.5 || s.z > 0.5 || s.w > 0.5 { atomicOr(&out_guard[w], bit); }
}
