//! 布料 MVP：XPBD 粒子/距离约束求解器（与刚体内核并列，无跨模块状态）。
//!
//! 面向“建模工具曲面布料”：网格顶点即粒子；约束由 Java 侧按曲面三角网格构建
//! （结构边 = 唯一网格边；弯曲 = 共享一条边的两个三角形的对顶点连线）。求解器只处理
//! 数组：不持有任何跨调用状态，不使用 RNG，结果完全由输入决定。
//!
//! # FFI 布局（均为 f32）
//! * 位置 `positions`：`n * 3`（x,y,z）；速度 `velocities`：`n * 3`（初始速度，输出新速度）。
//! * 逆质量 `inverse_masses`：`n`（0 = 固定粒子，>0 = 自由粒子；MVP 中自由粒子通常为 1）。
//! * 约束 `constraints`：`m * [`CLOTH_CONSTRAINT_STRIDE`]=4：`[i, j, rest_length, compliance]`；
//!   `i/j` 为整数粒子下标；`compliance` 为 XPBD 柔度（0 = 刚性，越大越软）。
//! * 世界盒 `world_boxes`：`k * 6`：`min xyz, max xyz`（与刚体内核相同）。
//! * 参数 `params`：`[`CLOTH_PARAM_COUNT`] = 12`：
//!   `[dt, gravity_x, gravity_y, gravity_z, wind_x, wind_y, wind_z, damping,
//!     friction, thickness, substeps, iterations]`。
//!   `wind` 为额外恒定加速度（m/s²，MVP 简化模型）；`damping` 为 1/s 速度阻尼；
//!   `friction` 为粒子-世界碰撞的库仑摩擦系数（0..1）；`thickness` 为粒子碰撞半径（m）；
//!   `substeps` ∈ [1, 16]，`iterations` ∈ [1, 8]。
//! * 输出：`2 * n * 3`：前 `n * 3` 为位置，后 `n * 3` 为速度。
//!
//! # 算法
//! 固定步内做 `substeps` 个子步：速度积分（重力 + 风、指数阻尼）→ 位置预测 →
//! `iterations` 轮 XPBD 距离约束投影 → 由约束后的位置差分得到候选速度 → 粒子-AABB
//! 碰撞。世界盒先按刚体内核同一算法做分层并集合并（消除相邻方块共享面/接缝造成的
//! 内部重复面与卡住问题）。碰撞的**位置推出不计入速度**：速度只对入射法向分量做
//! 非弹性响应（restitution=0，去掉向内法向速度）并在切向上施加库仑摩擦（切向速度
//! 最多减少 `μ × 法向冲量`）；因此初始贴面/嵌入固体只会被推出到表面，不会被弹飞。
//! 无撕裂（MVP）。提供三角面列表时（`cloth_step_arrays_mesh`）还会对三角面做世界
//! AABB 的 SAT 碰撞（覆盖边/面内部穿模）；只传粒子的旧入口保持顶点碰撞语义。
//! 新入口 `cloth_step_arrays_self` 额外支持**布料自碰撞**（顶点-三角形、边-边，见
//! `soft_self` 模块）：每子步在顶点/三角面世界接触后运行一轮自碰撞距离修正，若
//! 自碰撞或三角面世界接触发生，则追加一轮“距离约束 → 接触”；旧入口不启用自碰撞。
//! 防穿透：每个子步速度积分后按 `vmax = thickness/h` 限幅（Müller 等 XPBD 实践），
//! 使单个子步的位置预测不超过碰撞厚度，避免高速粒子穿过薄方块；默认 8 子步、
//! thickness=0.02 m 时约 19.2 m/s（常见 3–8 m 落体的末速度低于此值，不影响正常手感）。
//! 三角面碰撞使用 SAT（13 轴）检测相交；当布面平面切过盒子（薄板/栅栏穿过布面）时
//! 优先沿布面法线把面移出，避免只在布面内横向推三角而扭曲整张布。修正按质量权重分给
//! 三角形三个顶点，每个碰撞轮次每个顶点最多被推动一次；面确实穿入时每子步追加一轮
//! “距离约束 → 接触”，最后一轮为接触，避免约束把刚推出的面重新拉回方块内。
//! 三角面碰撞的膨胀 skin 为 `0.9 × thickness`（顶点仍用完整 thickness）：静止贴地时
//! 三角面位于 skin 之外，不触发 SAT；只有真正向盒内 sag 的面/边才进入面碰撞。

use crate::math::Vec3;
use crate::soft_self::{resolve_self_contacts, SelfCollisionParams};
use crate::cloth_gpu::ClothGpuSolver;
use crate::{merge_world_boxes, Aabb};

/// 布料参数数组长度（f32 元素）。布局见模块文档。
pub const CLOTH_PARAM_COUNT: usize = 12;
/// 每条布料约束记录的 f32 元素数：`[i, j, rest_length, compliance]`。
pub const CLOTH_CONSTRAINT_STRIDE: usize = 4;
/// 自碰撞参数个数（f32 元素）：`[self_thickness, self_friction, enabled, reserved]`。
pub const CLOTH_SELF_PARAM_COUNT: usize = 4;

const MAX_SUBSTEPS: usize = 16;
const MAX_ITERATIONS: usize = 8;
/// 世界面碰撞命中时最多进行的接触轮数（每轮先投影距离约束，再接触）。
/// 2 轮不足以处理薄板/槽壁边缘同一顶点被多个面从不同方向推的深穿；4 轮只在面命中时
/// 才额外执行（无面命中仍是 1 轮），用于逐步收敛。
const MAX_CONTACT_PASSES: usize = 6;
/// 每个子步最多执行自碰撞的 contact pass 数。只在上一轮自碰撞确有线/点接触时才继续；
/// 并在达到该上限后停止自碰撞（世界面接触仍可继续），避免折叠/披挂场景每子步 6 次
/// 重建自碰撞宽相造成 3–6× 变慢。
const MAX_SELF_PASSES_PER_SUBSTEP: usize = 1;
const TRIANGLE_SAT_EPS: f64 = 1.0e-6;

#[derive(Clone, Copy)]
struct Constraint {
    i: usize,
    j: usize,
    rest: f64,
    compliance: f64,
}

#[derive(Clone, Copy, Debug)]
struct ClothBox {
    min: Vec3,
    max: Vec3,
}

#[derive(Clone, Copy, Debug)]
struct ClothTri {
    a: usize,
    b: usize,
    c: usize,
}

fn decode_vec3_f32_finite(values: &[f32], label: &str) -> Result<Vec<Vec3>, &'static str> {
    if values.len() % 3 != 0 {
        return Err(match label {
            "positions" => "positions length must be a multiple of 3",
            _ => "velocities length must be a multiple of 3",
        });
    }
    let mut out = Vec::with_capacity(values.len() / 3);
    for chunk in values.chunks_exact(3) {
        let v = Vec3::new(chunk[0] as f64, chunk[1] as f64, chunk[2] as f64);
        if !v.is_finite() {
            return Err(match label {
                "positions" => "positions must be finite",
                _ => "velocities must be finite",
            });
        }
        out.push(v);
    }
    Ok(out)
}

fn decode_world(world: &[f32]) -> Result<Vec<ClothBox>, &'static str> {
    if world.len() % 6 != 0 {
        return Err("world boxes length must be a multiple of 6");
    }
    let mut boxes = Vec::with_capacity(world.len() / 6);
    for chunk in world.chunks_exact(6) {
        let min = Vec3::new(chunk[0] as f64, chunk[1] as f64, chunk[2] as f64);
        let max = Vec3::new(chunk[3] as f64, chunk[4] as f64, chunk[5] as f64);
        if !min.is_finite() || !max.is_finite() {
            return Err("world boxes must be finite");
        }
        if min.x > max.x || min.y > max.y || min.z > max.z {
            return Err("world box min must not exceed max");
        }
        boxes.push(ClothBox { min, max });
    }
    Ok(boxes)
}

/// 粒子（半径 `radius`）与轴对齐盒的碰撞修正。发生接触时把粒子推到盒外（距表面
/// `radius`），返回外法线与本次推出距离（供位置级库仑摩擦使用）。
fn collide_particle_box(pos: &mut Vec3, b: &ClothBox, radius: f64) -> Option<Vec3> {
    let inside = pos.x > b.min.x
        && pos.x < b.max.x
        && pos.y > b.min.y
        && pos.y < b.max.y
        && pos.z > b.min.z
        && pos.z < b.max.z;
    if !inside {
        let q = Vec3::new(
            pos.x.clamp(b.min.x, b.max.x),
            pos.y.clamp(b.min.y, b.max.y),
            pos.z.clamp(b.min.z, b.max.z),
        );
        let d = *pos - q;
        let dist = d.length();
        if dist >= radius {
            return None;
        }
        if dist > 1.0e-12 {
            let n = d / dist;
            let push = radius - dist;
            *pos += n * push;
            return Some(n);
        }
        // 正好位于盒面上（dist==0）：退回“最近面”处理。
    }
    // 粒子在盒内或恰好贴面：沿穿透最浅的面推出到面外 radius 处。
    let dx0 = pos.x - b.min.x;
    let dx1 = b.max.x - pos.x;
    let dy0 = pos.y - b.min.y;
    let dy1 = b.max.y - pos.y;
    let dz0 = pos.z - b.min.z;
    let dz1 = b.max.z - pos.z;
    // 贴面/贴棱（dist==0）时多个面的距离同为 0：优先按 Y 轴（顶面 +Y / 底面 -Y）推出，
    // 再按 X、Z。旧实现从 X 面开始严格比较 `<`，导致正好平放在台面上的布，x=min/x=max
    // 边界顶点被水平向外推而内部顶点向上推，贴面布被逐步弹飞（对抗审查 D09）。
    let mut best = dy1;
    let mut normal = Vec3::new(0.0, 1.0, 0.0);
    if dy0 < best {
        best = dy0;
        normal = Vec3::new(0.0, -1.0, 0.0);
    }
    if dx0 < best {
        best = dx0;
        normal = Vec3::new(-1.0, 0.0, 0.0);
    }
    if dx1 < best {
        best = dx1;
        normal = Vec3::new(1.0, 0.0, 0.0);
    }
    if dz0 < best {
        best = dz0;
        normal = Vec3::new(0.0, 0.0, -1.0);
    }
    if dz1 < best {
        normal = Vec3::new(0.0, 0.0, 1.0);
    }
    let push = best.max(0.0) + radius;
    *pos += normal * push;
    Some(normal)
}

/// 非弹性法向响应 + 速度级库仑摩擦（粒子/三角面接触共用）。
fn apply_contact_velocity(v: &mut Vec3, normal: Vec3, friction: f64) {
    let vn = v.dot(normal);
    if vn < 0.0 {
        let normal_impulse = -vn;
        *v += normal * normal_impulse; // 去掉向内法向速度（无回弹）
        if friction > 0.0 {
            let vt = *v - normal * v.dot(normal);
            let tlen = vt.length();
            if tlen > 1.0e-12 {
                let max_dv = friction * normal_impulse;
                let scale = (max_dv / tlen).min(1.0);
                *v -= vt * scale;
            }
        }
    }
}

/// 投影一个子步内的距离约束。可以在一轮接触后再调用：拉格朗日乘子继续累积，
/// 因此不会把约束目标重置掉，同时让接触修正沿着网格传播。
fn project_constraints(
    pos: &mut [Vec3],
    constraints: &[Constraint],
    inv_mass: &[f64],
    lambdas: &mut [f64],
    h: f64,
    iterations: usize,
) {
    for _iteration in 0..iterations {
        for (ci, c) in constraints.iter().enumerate() {
            let wi = inv_mass[c.i];
            let wj = inv_mass[c.j];
            let wsum = wi + wj;
            if wsum <= 0.0 || c.rest <= 0.0 {
                continue;
            }
            let delta = pos[c.j] - pos[c.i];
            let len = delta.length();
            if !(len > 1.0e-12) || !len.is_finite() {
                continue;
            }
            let normal = delta / len;
            let violation = len - c.rest;
            let alpha = c.compliance / (h * h);
            let dlambda = (-violation - alpha * lambdas[ci]) / (wsum + alpha);
            lambdas[ci] += dlambda;
            let correction = normal * dlambda;
            pos[c.i] -= correction * wi;
            pos[c.j] += correction * wj;
        }
    }
}

fn decode_triangle_indices(values: &[f32], particle_count: usize) -> Result<Vec<ClothTri>, &'static str> {
    if values.len() % 3 != 0 {
        return Err("triangle index length must be a multiple of 3");
    }
    let mut triangles = Vec::with_capacity(values.len() / 3);
    for chunk in values.chunks_exact(3) {
        let mut idx = [0usize; 3];
        for (slot, raw) in idx.iter_mut().zip(chunk.iter()) {
            let v = *raw as f64;
            if !v.is_finite()
                || v < 0.0
                || (v - v.trunc()).abs() > 1.0e-3
                || v.round() as usize >= particle_count
            {
                return Err("triangle particle index out of range");
            }
            *slot = v.round() as usize;
        }
        triangles.push(ClothTri { a: idx[0], b: idx[1], c: idx[2] });
    }
    Ok(triangles)
}

fn triangle_bounds(a: Vec3, b: Vec3, c: Vec3) -> (Vec3, Vec3) {
    let min = Vec3::new(a.x.min(b.x).min(c.x), a.y.min(b.y).min(c.y), a.z.min(b.z).min(c.z));
    let max = Vec3::new(a.x.max(b.x).max(c.x), a.y.max(b.y).max(c.y), a.z.max(b.z).max(c.z));
    (min, max)
}

fn bounds_overlap(min: Vec3, max: Vec3, box_: &ClothBox) -> bool {
    max.x >= box_.min.x
        && min.x <= box_.max.x
        && max.y >= box_.min.y
        && min.y <= box_.max.y
        && max.z >= box_.min.z
        && min.z <= box_.max.z
}

/// 三角形与 AABB 的分离轴测试，返回把三角形推出盒子所需的平移（单位方向 + 距离）。
///
/// 轴集合：盒三轴、三角形法线、三条边分别与盒三轴的叉积（共 13 轴）。若三角形平面
/// 切过盒内，则优先返回布面法线方向：薄板/栅栏穿过布面时最小 SAT 轴常在布面内，
/// 只沿该轴推会把相邻三角形互相拉扯并留下穿模。否则取 SAT 最小平移轴。调用方负责
/// 把平移按逆质量分给三角形的自由顶点。
fn triangle_box_mtv(a: Vec3, b: Vec3, c: Vec3, box_: &ClothBox) -> Option<(Vec3, f64)> {
    let center = Vec3::new(
        (box_.min.x + box_.max.x) * 0.5,
        (box_.min.y + box_.max.y) * 0.5,
        (box_.min.z + box_.max.z) * 0.5,
    );
    let half = Vec3::new(
        (box_.max.x - box_.min.x) * 0.5,
        (box_.max.y - box_.min.y) * 0.5,
        (box_.max.z - box_.min.z) * 0.5,
    );
    let v0 = a - center;
    let v1 = b - center;
    let v2 = c - center;
    let edge0 = v1 - v0;
    let edge1 = v2 - v1;
    let edge2 = v0 - v2;
    let normal = edge0.cross(edge1);

    // 薄障碍物（竖板/栅栏）穿过布面时，最小 SAT 轴常在布面内（横向推三角），
    // 与拉伸约束对抗后会把整张布留在板内或横向扭曲。只要布面平面确实切开盒子，
    // 就优先沿布面法线把三角面推出盒子：这是布料“翻过/落在障碍物一侧”的自然方向，
    // 也能让同一张连续布面的相邻三角形朝同一侧移动。
    let normal_len = normal.length();
    if normal_len > 1.0e-12 {
        let n = normal / normal_len;
        let r_n = half.x * n.x.abs() + half.y * n.y.abs() + half.z * n.z.abs();
        let t = v0.dot(n); // 三角形平面到盒心的有符号法向偏移
        if t.abs() < r_n - TRIANGLE_SAT_EPS {
            let positive = r_n - t;
            let negative = r_n + t;
            let (depth, direction) = if positive <= negative { (positive, n) } else { (negative, -n) };
            if depth > TRIANGLE_SAT_EPS {
                return Some((direction, depth));
            }
        }
    }

    let mut best_depth = f64::INFINITY;
    let mut best_axis = Vec3::ZERO;
    let mut test_axis = |axis: Vec3| -> bool {
        let length = axis.length();
        if length <= 1.0e-12 {
            return true;
        }
        let n = axis / length;
        let p0 = v0.dot(n);
        let p1 = v1.dot(n);
        let p2 = v2.dot(n);
        let tri_min = p0.min(p1).min(p2);
        let tri_max = p0.max(p1).max(p2);
        let r = half.x * n.x.abs() + half.y * n.y.abs() + half.z * n.z.abs();
        if tri_max < -r - TRIANGLE_SAT_EPS || tri_min > r + TRIANGLE_SAT_EPS {
            return false;
        }
        // 三角形是零厚度曲面，法线轴上的投影可能退化为一个点；此时不能用“区间交集
        // 长度”当穿透深度，而要用把三角形平移到最近盒面之外所需的距离。对任意轴：
        // 正向移出需 r - tri_min，负向移出需 tri_max + r。
        let positive = r - tri_min;
        let negative = tri_max + r;
        let (depth, direction) = if positive <= negative { (positive, n) } else { (negative, -n) };
        if depth < best_depth {
            best_depth = depth;
            best_axis = direction;
        }
        true
    };

    for axis in [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z] {
        if !test_axis(axis) {
            return None;
        }
    }
    if !test_axis(normal) {
        return None;
    }
    for edge in [edge0, edge1, edge2] {
        for axis in [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z] {
            if !test_axis(edge.cross(axis)) {
                return None;
            }
        }
    }

    if !best_depth.is_finite()
        || best_depth <= TRIANGLE_SAT_EPS
        || best_axis.length_sq() <= 0.0
    {
        return None;
    }
    Some((best_axis, best_depth))
}

/// 粒子-AABB 碰撞（沿用原速度冻结/无回弹/库仑摩擦语义）。返回是否发生了位置推出。
fn resolve_vertex_contacts(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    candidates: &[Vec<usize>],
    boxes: &[ClothBox],
    thickness: f64,
    friction: f64,
) -> bool {
    let mut touched = false;
    for i in 0..pos.len() {
        if inv_mass[i] <= 0.0 || candidates[i].is_empty() {
            continue;
        }
        for &bi in &candidates[i] {
            if let Some(normal) = collide_particle_box(&mut pos[i], &boxes[bi], thickness) {
                apply_contact_velocity(&mut vel[i], normal, friction);
                touched = true;
            }
        }
    }
    touched
}

/// 三角面（含其边）与膨胀 AABB 的 SAT 碰撞。
///
/// 行为（第十三阶段加固）：
/// * 固定顶点落在膨胀盒内时，该三角面与盒的接触无法通过移动自由顶点满足：跳过该
///   三角面-盒对的 SAT 推出，避免“自由顶点为固定点补足深度”造成的能量注入/爆炸。
/// * 单次接触的推出深度限制为 `2×thickness`（此处 thickness 为面 skin），每个顶点
///   每轮 contact pass 具有同样大小的累计位移预算；取代旧的“每顶点每轮只推一次”
///   （first-wins 会让同一顶点的其他相交面永远得不到修正）。
/// * 所有自由顶点按逆质量分摊（等权时三角形整体平移 depth）；固定顶点权重为 0。
/// * 位置修正不进入 `(pos - prev)/h` 的速度计算；速度只对入射法向分量做非弹性响应
///   并施加库仑摩擦。
fn resolve_triangle_contacts(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    triangles: &[ClothTri],
    boxes: &[ClothBox],
    thickness: f64,
    friction: f64,
) -> (bool, f64) {
    if triangles.is_empty() || boxes.is_empty() {
        return (false, 0.0);
    }
    let expanded: Vec<ClothBox> = boxes
        .iter()
        .map(|b| {
            let d = Vec3::new(thickness, thickness, thickness);
            ClothBox { min: b.min - d, max: b.max + d }
        })
        .collect();
    let max_push = (thickness * 3.0).max(1.0e-4);
    // 每个顶点在本轮 contact pass 的剩余位移预算；深穿时逐步收敛，不再一次整面平移。
    let mut remaining = vec![max_push; pos.len()];
    let mut touched = false;
    let mut max_overlap = 0.0_f64;
    for tri in triangles {
        let w0 = inv_mass[tri.a];
        let w1 = inv_mass[tri.b];
        let w2 = inv_mass[tri.c];
        let wsum = w0 + w1 + w2;
        if wsum <= 0.0 {
            continue;
        }
        for bx in &expanded {
            let a = pos[tri.a];
            let b = pos[tri.b];
            let c = pos[tri.c];
            // 用当前顶点重新计算三角形 AABB：前面的盒可能已经移动了它。
            let (tri_min, tri_max) = triangle_bounds(a, b, c);
            if !bounds_overlap(tri_min, tri_max, bx) {
                continue;
            }
            // 固定的三角形顶点在膨胀盒内：移动自由顶点也无法把固定点带出盒外，SAT 会
            // 永远命中并反复放大自由顶点位移（能量注入）。这里跳过该三角面-盒对；
            // 固定点附近的残余穿模属于“把布料钉在方块表面/skin 内”的不可满足约束。
            let mut pinned_blocked = false;
            for (vi, wi) in [(tri.a, w0), (tri.b, w1), (tri.c, w2)] {
                if wi <= 0.0 {
                    let p = pos[vi];
                    if p.x > bx.min.x
                        && p.x < bx.max.x
                        && p.y > bx.min.y
                        && p.y < bx.max.y
                        && p.z > bx.min.z
                        && p.z < bx.max.z
                    {
                        pinned_blocked = true;
                        break;
                    }
                }
            }
            if pinned_blocked {
                continue;
            }
            let Some((normal, overlap)) = triangle_box_mtv(a, b, c, bx) else {
                continue;
            };
            max_overlap = max_overlap.max(overlap);
            let depth = overlap.min(max_push) + 1.0e-7;
            let factor = 3.0 / wsum;
            // 先求使每个自由顶点都不超过剩余预算的统一缩放系数。
            let mut alpha = 1.0_f64;
            for (vi, wi) in [(tri.a, w0), (tri.b, w1), (tri.c, w2)] {
                if wi <= 0.0 {
                    continue;
                }
                let mv = depth * factor * wi;
                if mv > 0.0 {
                    if remaining[vi] <= 0.0 {
                        alpha = 0.0;
                        break;
                    }
                    alpha = alpha.min(remaining[vi] / mv);
                }
            }
            if alpha <= 0.0 {
                continue;
            }
            let alpha = alpha.min(1.0);
            let mut moved = false;
            for (vi, wi) in [(tri.a, w0), (tri.b, w1), (tri.c, w2)] {
                if wi <= 0.0 {
                    continue;
                }
                let mv = depth * factor * wi * alpha;
                if mv > 0.0 {
                    pos[vi] += normal * mv;
                    remaining[vi] = (remaining[vi] - mv).max(0.0);
                    apply_contact_velocity(&mut vel[vi], normal, friction);
                    moved = true;
                }
            }
            if moved {
                touched = true;
            }
        }
    }
    (touched, max_overlap)
}

/// 尝试在 GPU 上执行整个固定步（自碰撞事件之间分段）；失败返回 None，由调用方回退 CPU。
///
/// GPU 的每个子步内部执行：积分/预测 → 图着色约束投影 → 速度更新 → 固定轮次世界接触。
/// 自碰撞在 `substep % self_interval == 0` 的子步结束后由 CPU 求解（位置/速度经 f32 往返）。
#[allow(clippy::too_many_arguments)]
fn try_gpu_step(
    gpu: &dyn ClothGpuSolver,
    positions: &[f32],
    velocities: &[f32],
    params: &[f32],
    boxes: &[ClothBox],
    inv_mass: &[f64],
    triangles: &[ClothTri],
    self_enabled: bool,
    self_collision: SelfCollisionParams,
    self_interval: usize,
    n: usize,
    substeps: usize,
) -> Option<Vec<f32>> {
    let mut boxes_f32 = Vec::with_capacity(boxes.len() * 6);
    for b in boxes {
        boxes_f32.extend_from_slice(&[
            b.min.x as f32,
            b.min.y as f32,
            b.min.z as f32,
            b.max.x as f32,
            b.max.y as f32,
            b.max.z as f32,
        ]);
    }
    let mut pos_f32: Vec<f32> = positions.to_vec();
    let mut vel_f32: Vec<f32> = velocities.to_vec();
    let mut out = vec![0.0f32; n * 6];
    let self_tris: Vec<[usize; 3]> = if self_enabled {
        triangles.iter().map(|t| [t.a, t.b, t.c]).collect()
    } else {
        Vec::new()
    };
    // 把 CPU 自碰撞对齐到固定步/等长子块边界（而不是子步 0 后再回读）：
    // n=49/65 默认 8 子步、self_interval=8 时每固定步只在步末做 1 次自碰撞、只发 1 次 GPU 调用；
    // substeps=16 时在 8/16 子步后各一次，substeps=4 时在步末一次（自碰撞次数与旧调度一致）。
    let self_count = if self_enabled {
        1 + substeps.saturating_sub(1) / self_interval.max(1)
    } else {
        0
    };
    let chunk = if self_count > 0 {
        ((substeps + self_count - 1) / self_count).max(1)
    } else {
        substeps
    };
    let mut start = 0usize;
    while start < substeps {
        let end = if self_count > 0 { (start + chunk).min(substeps) } else { substeps };
        if !gpu.run_substeps(
            &pos_f32, &vel_f32, &boxes_f32, params, start, end, &mut out,
        ) {
            return None;
        }
        pos_f32.copy_from_slice(&out[..n * 3]);
        vel_f32.copy_from_slice(&out[n * 3..n * 6]);
        if self_enabled {
            let mut pos64 = Vec::with_capacity(n);
            let mut vel64 = Vec::with_capacity(n);
            for i in 0..n {
                let b = i * 3;
                pos64.push(Vec3::new(
                    pos_f32[b] as f64,
                    pos_f32[b + 1] as f64,
                    pos_f32[b + 2] as f64,
                ));
                vel64.push(Vec3::new(
                    vel_f32[b] as f64,
                    vel_f32[b + 1] as f64,
                    vel_f32[b + 2] as f64,
                ));
            }
            resolve_self_contacts(
                &mut pos64,
                &mut vel64,
                inv_mass,
                &self_tris,
                self_collision.thickness,
                self_collision.friction,
            );
            for i in 0..n {
                let b = i * 3;
                pos_f32[b] = pos64[i].x as f32;
                pos_f32[b + 1] = pos64[i].y as f32;
                pos_f32[b + 2] = pos64[i].z as f32;
                vel_f32[b] = vel64[i].x as f32;
                vel_f32[b + 1] = vel64[i].y as f32;
                vel_f32[b + 2] = vel64[i].z as f32;
            }
        }
        start = end;
    }
    let mut res = Vec::with_capacity(n * 6);
    res.extend_from_slice(&pos_f32);
    res.extend_from_slice(&vel_f32);
    Some(res)
}

/// 执行一次布料固定步进（纯函数）。
///
/// 只做顶点-AABB 碰撞（旧入口，语义与加入三角面碰撞前一致）。成功时返回
/// `2 * n * 3` 个 f32（位置后接速度）。
pub fn cloth_step_arrays(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
) -> Result<Vec<f32>, &'static str> {
    cloth_step_arrays_impl(
        positions,
        velocities,
        inverse_masses,
        constraints,
        params,
        world_boxes,
        &[],
        SelfCollisionParams::DISABLED,
    )
}

/// 执行一次带三角面碰撞的布料固定步进（纯函数）。
///
/// `triangle_indices` 为 `3 * 三角形数` 个 f32 顶点下标。存在三角面时每个子步执行
/// 顶点+三角面接触、额外的距离约束轮次、以及最后一次接触，避免面内部/边穿入世界盒。
pub fn cloth_step_arrays_mesh(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
    triangle_indices: &[f32],
) -> Result<Vec<f32>, &'static str> {
    cloth_step_arrays_impl(
        positions,
        velocities,
        inverse_masses,
        constraints,
        params,
        world_boxes,
        triangle_indices,
        SelfCollisionParams::DISABLED,
    )
}

/// 执行一次带三角面世界碰撞与**布料自碰撞**的固定步进（纯函数）。
///
/// `self_params` 为 4 个 f32：`[self_thickness, self_friction, enabled, reserved]`。
/// `self_thickness` 为顶点-三角形/边-边的最小自分离距离（m，0 表示无自碰撞）；
/// `self_friction` 为自接触库仑摩擦（0..1）；`enabled` 为 0 或 1；`reserved` 保留。
/// `enabled == 0` 或 `self_thickness == 0` 时行为与 [`cloth_step_arrays_mesh`] 相同。
pub fn cloth_step_arrays_self(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
    triangle_indices: &[f32],
    self_params: &[f32],
) -> Result<Vec<f32>, &'static str> {
    let self_collision = validate_self_params(self_params)?;
    cloth_step_arrays_impl(
        positions,
        velocities,
        inverse_masses,
        constraints,
        params,
        world_boxes,
        triangle_indices,
        self_collision,
    )
}

fn validate_self_params(self_params: &[f32]) -> Result<SelfCollisionParams, &'static str> {
    if self_params.len() != CLOTH_SELF_PARAM_COUNT {
        return Err("self_params length must be 4");
    }
    for raw in self_params {
        if !raw.is_finite() {
            return Err("self_params must be finite");
        }
    }
    let self_thickness = self_params[0] as f64;
    if self_thickness < 0.0 {
        return Err("self thickness must be non-negative");
    }
    let self_friction = self_params[1] as f64;
    if !(0.0..=1.0).contains(&self_friction) {
        return Err("self friction must be in [0, 1]");
    }
    let enabled_raw = self_params[2] as f64;
    if enabled_raw != 0.0 && enabled_raw != 1.0 {
        return Err("self enabled must be 0 or 1");
    }
    Ok(SelfCollisionParams {
        enabled: enabled_raw == 1.0,
        thickness: self_thickness,
        friction: self_friction,
    })
}

/// 执行一次带三角面世界碰撞与自碰撞的布料固定步进（GPU 版本）。
///
/// GPU 后端负责约束投影与世界接触（`gpu` 由调用方按拓扑建立会话）；自碰撞仍由 CPU
/// 在 GPU 子步区间之间求解（自碰撞频率与顺序沿用 CPU 版本：按 `self_interval` 在子步
/// 末尾触发；与 CPU 在接触轮次开始前触发略有顺序差异，见 `cloth_gpu` 说明）。
/// GPU 任一步失败时自动回退纯 CPU 求解，返回 `(输出, 是否实际使用 GPU)`。
pub fn cloth_step_arrays_self_gpu(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
    triangle_indices: &[f32],
    self_params: &[f32],
    gpu: &dyn ClothGpuSolver,
) -> Result<(Vec<f32>, bool), &'static str> {
    let self_collision = validate_self_params(self_params)?;
    // 快速验证路径：GPU 直接消费原始 f32 数组，只为自碰撞构建三角面/逆质量的最小结构；
    // 不构建完整的 f64 约束/位置数组。任何输入非法或 GPU 失败都回退 CPU 求解器，
    // 由它给出与旧入口完全一致的结果/错误信息。
    if let Some(prep) = prepare_gpu_fast(
        positions,
        velocities,
        inverse_masses,
        constraints,
        params,
        world_boxes,
        triangle_indices,
        self_collision,
    ) {
        if let Some(out) = try_gpu_step(
            gpu,
            positions,
            velocities,
            params,
            &prep.boxes,
            &prep.inv_mass,
            &prep.triangles,
            prep.self_enabled,
            self_collision,
            prep.self_interval,
            prep.n,
            prep.substeps,
        ) {
            // 防御：GPU 输出必须有限且长度正确；否则回退 CPU（不把异常状态带回 Java）。
            if out.len() == prep.n * 6 && out.iter().all(|v| v.is_finite()) {
                return Ok((out, true));
            }
        }
    }
    let out = cloth_step_arrays_impl(
        positions,
        velocities,
        inverse_masses,
        constraints,
        params,
        world_boxes,
        triangle_indices,
        self_collision,
    )?;
    Ok((out, false))
}

/// 仅对给定状态执行一次 CPU 布料自碰撞（不推进约束/世界接触）。
///
/// 供 Java 持久化 GPU 会话的“自碰撞开”路径在每个固定步的 GPU 结果之后调用：GPU 负责
/// 约束与世界接触，这里复用与 [`cloth_step_arrays_self_gpu`] 内部完全相同的 f64 自碰撞
/// 求解与 f32↔f64 转换，保持原有接触语义与顺序。返回位置后接速度（`6n` 个 f32）。
pub fn cloth_resolve_self_contacts_f32(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    triangles: &[f32],
    self_params: &[f32],
) -> Result<Vec<f32>, &'static str> {
    let self_collision = validate_self_params(self_params)?;
    let mut pos = decode_vec3_f32_finite(positions, "positions")?;
    let mut vel = decode_vec3_f32_finite(velocities, "velocities")?;
    let n = pos.len();
    if n == 0 || vel.len() != n {
        return Err("velocities length must match positions");
    }
    if inverse_masses.len() != n {
        return Err("inverse_masses length must match particle count");
    }
    if triangles.len() % 3 != 0 {
        return Err("triangles length must be a multiple of 3");
    }
    let mut inv_mass = Vec::with_capacity(n);
    for raw in inverse_masses {
        let w = *raw as f64;
        if !w.is_finite() || w < 0.0 {
            return Err("inverse_masses must be finite and non-negative");
        }
        inv_mass.push(w);
    }
    let mut tris = Vec::with_capacity(triangles.len() / 3);
    for chunk in triangles.chunks_exact(3) {
        let mut idx = [0usize; 3];
        for (slot, raw) in idx.iter_mut().zip(chunk.iter()) {
            let v = *raw as f64;
            if !v.is_finite()
                || v < 0.0
                || (v - v.trunc()).abs() > 1.0e-3
                || v.round() as usize >= n
            {
                return Err("triangle index out of range");
            }
            *slot = v.round() as usize;
        }
        tris.push(idx);
    }
    if self_collision.enabled && !tris.is_empty() && self_collision.thickness > 0.0 {
        resolve_self_contacts(
            &mut pos,
            &mut vel,
            &inv_mass,
            &tris,
            self_collision.thickness,
            self_collision.friction,
        );
    }
    let mut out = Vec::with_capacity(n * 6);
    for p in &pos {
        out.extend_from_slice(&[p.x as f32, p.y as f32, p.z as f32]);
    }
    for v in &vel {
        out.extend_from_slice(&[v.x as f32, v.y as f32, v.z as f32]);
    }
    Ok(out)
}

struct GpuFastInput {
    boxes: Vec<ClothBox>,
    inv_mass: Vec<f64>,
    triangles: Vec<ClothTri>,
    self_enabled: bool,
    self_interval: usize,
    n: usize,
    substeps: usize,
}

#[allow(clippy::too_many_arguments)]
fn prepare_gpu_fast(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
    triangle_indices: &[f32],
    self_collision: SelfCollisionParams,
) -> Option<GpuFastInput> {
    if positions.len() % 3 != 0 || positions.is_empty() {
        return None;
    }
    let n = positions.len() / 3;
    if velocities.len() != positions.len()
        || inverse_masses.len() != n
        || constraints.len() % CLOTH_CONSTRAINT_STRIDE != 0
        || params.len() != CLOTH_PARAM_COUNT
        || world_boxes.len() % 6 != 0
        || triangle_indices.len() % 3 != 0
    {
        return None;
    }
    if positions.iter().any(|v| !v.is_finite())
        || velocities.iter().any(|v| !v.is_finite())
        || inverse_masses.iter().any(|w| !w.is_finite() || *w < 0.0)
        || params.iter().any(|v| !v.is_finite())
    {
        return None;
    }
    let dt = params[0] as f64;
    let damping = params[7] as f64;
    let friction = params[8] as f64;
    let thickness = params[9] as f64;
    if !(dt > 0.0)
        || damping < 0.0
        || !(0.0..=1.0).contains(&friction)
        || thickness < 0.0
    {
        return None;
    }
    let substeps_f = params[10] as f64;
    let iterations_f = params[11] as f64;
    let substeps = substeps_f.round() as usize;
    let iterations = iterations_f.round() as usize;
    if !(1..=MAX_SUBSTEPS).contains(&substeps)
        || (substeps_f - substeps as f64).abs() > 1.0e-3
        || !(1..=MAX_ITERATIONS).contains(&iterations)
        || (iterations_f - iterations as f64).abs() > 1.0e-3
    {
        return None;
    }
    for chunk in constraints.chunks_exact(CLOTH_CONSTRAINT_STRIDE) {
        let fi = chunk[0] as f64;
        let fj = chunk[1] as f64;
        for index in [fi, fj] {
            if !index.is_finite()
                || index < 0.0
                || (index - index.trunc()).abs() > 1.0e-3
                || index.round() as usize >= n
            {
                return None;
            }
        }
        if fi.round() as usize == fj.round() as usize {
            return None;
        }
        let rest = chunk[2] as f64;
        let compliance = chunk[3] as f64;
        if !rest.is_finite() || rest < 0.0 || !compliance.is_finite() || compliance < 0.0 {
            return None;
        }
    }
    let mut raw_aabbs = Vec::with_capacity(world_boxes.len() / 6);
    for chunk in world_boxes.chunks_exact(6) {
        let min = Vec3::new(chunk[0] as f64, chunk[1] as f64, chunk[2] as f64);
        let max = Vec3::new(chunk[3] as f64, chunk[4] as f64, chunk[5] as f64);
        if !min.is_finite()
            || !max.is_finite()
            || min.x > max.x
            || min.y > max.y
            || min.z > max.z
        {
            return None;
        }
        raw_aabbs.push(Aabb { min, max });
    }
    let boxes: Vec<ClothBox> = if raw_aabbs.is_empty() {
        Vec::new()
    } else {
        merge_world_boxes(&raw_aabbs)
            .into_iter()
            .map(|b| ClothBox { min: b.min, max: b.max })
            .collect()
    };
    let tri_count = triangle_indices.len() / 3;
    let self_active = self_collision.enabled && tri_count > 0 && self_collision.thickness > 0.0;
    let mut triangles = Vec::with_capacity(if self_active { tri_count } else { 0 });
    for chunk in triangle_indices.chunks_exact(3) {
        let mut idx = [0usize; 3];
        for (slot, raw) in idx.iter_mut().zip(chunk.iter()) {
            let v = *raw as f64;
            if !v.is_finite()
                || v < 0.0
                || (v - v.trunc()).abs() > 1.0e-3
                || v.round() as usize >= n
            {
                return None;
            }
            *slot = v.round() as usize;
        }
        if self_active {
            triangles.push(ClothTri { a: idx[0], b: idx[1], c: idx[2] });
        }
    }
    let inv_mass: Vec<f64> = if self_active {
        inverse_masses.iter().map(|w| *w as f64).collect()
    } else {
        Vec::new()
    };
    let self_interval = if tri_count >= 4000 { 8 } else { 4 };
    Some(GpuFastInput {
        boxes,
        inv_mass,
        triangles,
        self_enabled: self_active,
        self_interval,
        n,
        substeps,
    })
}

/// 将 f32 世界盒数组解码并按布料/刚体同一分层并集规则合并，返回合并后的 f32 数组。
///
/// 持久化 GPU 会话入口用它把原始世界方块盒先合并成少量大盒（保留旧逐固定步入口的语义，
/// 避免数百个相邻方块盒在每个三角面/顶点接触里重复遍历）。任何非法盒返回错误，由调用方回退。
pub fn merge_world_boxes_f32(world_boxes: &[f32]) -> Result<Vec<f32>, &'static str> {
    let raw = decode_world(world_boxes)?;
    if raw.is_empty() {
        return Ok(Vec::new());
    }
    let aabbs: Vec<Aabb> = raw.iter().map(|b| Aabb { min: b.min, max: b.max }).collect();
    let merged = merge_world_boxes(&aabbs);
    let mut out = Vec::with_capacity(merged.len() * 6);
    for b in merged {
        out.extend_from_slice(&[
            b.min.x as f32,
            b.min.y as f32,
            b.min.z as f32,
            b.max.x as f32,
            b.max.y as f32,
            b.max.z as f32,
        ]);
    }
    Ok(out)
}

fn cloth_step_arrays_impl(
    positions: &[f32],
    velocities: &[f32],
    inverse_masses: &[f32],
    constraints: &[f32],
    params: &[f32],
    world_boxes: &[f32],
    triangle_indices: &[f32],
    self_collision: SelfCollisionParams,
) -> Result<Vec<f32>, &'static str> {
    let mut pos = decode_vec3_f32_finite(positions, "positions")?;
    let mut vel = decode_vec3_f32_finite(velocities, "velocities")?;
    let n = pos.len();
    if vel.len() != n {
        return Err("velocities length must match positions");
    }
    if inverse_masses.len() != n {
        return Err("inverse_masses length must match particle count");
    }
    if constraints.len() % CLOTH_CONSTRAINT_STRIDE != 0 {
        return Err("constraints length must be a multiple of 4");
    }
    if params.len() != CLOTH_PARAM_COUNT {
        return Err("params length must be 12");
    }
    let raw_boxes = decode_world(world_boxes)?;
    // 与刚体内核相同的分层并集合并：相邻方块（含不同高度/台阶）合并为公共盒，
    // 消除共享面/接缝处的内部重复面（否则贴缝粒子会在两个盒之间来回推出、卡在并集内部）。
    let boxes: Vec<ClothBox> = if raw_boxes.is_empty() {
        raw_boxes
    } else {
        let aabbs: Vec<Aabb> = raw_boxes
            .iter()
            .map(|b| Aabb { min: b.min, max: b.max })
            .collect();
        merge_world_boxes(&aabbs)
            .into_iter()
            .map(|b| ClothBox { min: b.min, max: b.max })
            .collect()
    };

    let mut inv_mass = Vec::with_capacity(n);
    for (index, raw) in inverse_masses.iter().enumerate() {
        let w = *raw as f64;
        if !w.is_finite() || w < 0.0 {
            let _ = index;
            return Err("inverse_masses must be finite and non-negative");
        }
        inv_mass.push(w);
    }

    for raw in params {
        if !raw.is_finite() {
            return Err("params must be finite");
        }
    }
    let dt = params[0] as f64;
    if !(dt > 0.0) {
        return Err("dt must be positive");
    }
    let acceleration = Vec3::new(
        params[1] as f64 + params[4] as f64,
        params[2] as f64 + params[5] as f64,
        params[3] as f64 + params[6] as f64,
    );
    let damping = params[7] as f64;
    if damping < 0.0 {
        return Err("damping must be non-negative");
    }
    let friction = params[8] as f64;
    if !(0.0..=1.0).contains(&friction) {
        return Err("friction must be in [0, 1]");
    }
    let thickness = params[9] as f64;
    if thickness < 0.0 {
        return Err("thickness must be non-negative");
    }
    let substeps_f = params[10] as f64;
    let iterations_f = params[11] as f64;
    let substeps = substeps_f.round() as usize;
    let iterations = iterations_f.round() as usize;
    if !(1..=MAX_SUBSTEPS).contains(&substeps) || (substeps_f - substeps as f64).abs() > 1.0e-3 {
        return Err("substeps must be an integer in 1..=16");
    }
    if !(1..=MAX_ITERATIONS).contains(&iterations) || (iterations_f - iterations as f64).abs() > 1.0e-3
    {
        return Err("iterations must be an integer in 1..=8");
    }

    let mut decoded_constraints = Vec::with_capacity(constraints.len() / CLOTH_CONSTRAINT_STRIDE);
    for chunk in constraints.chunks_exact(CLOTH_CONSTRAINT_STRIDE) {
        let fi = chunk[0] as f64;
        let fj = chunk[1] as f64;
        for index in [fi, fj] {
            if !index.is_finite()
                || index < 0.0
                || (index - index.trunc()).abs() > 1.0e-3
                || index.round() as usize >= n
            {
                return Err("constraint particle index out of range");
            }
        }
        let i = fi.round() as usize;
        let j = fj.round() as usize;
        if i == j {
            return Err("constraint endpoints must differ");
        }
        let rest = chunk[2] as f64;
        let compliance = chunk[3] as f64;
        if !rest.is_finite() || rest < 0.0 {
            return Err("constraint rest length must be finite and non-negative");
        }
        if !compliance.is_finite() || compliance < 0.0 {
            return Err("constraint compliance must be finite and non-negative");
        }
        decoded_constraints.push(Constraint { i, j, rest, compliance });
    }
    let triangles = decode_triangle_indices(triangle_indices, n)?;
    // 自碰撞需要顶点-三角形与边-边拓扑：从三角面一次性构建唯一边（BTreeSet 保证顺序确定）。
    let self_enabled = self_collision.enabled && !triangles.is_empty();
    // 自碰撞调用间隔（按三角面数自适应）：自碰撞为实验性 opt-in，降低调用频率可显著减少
    // 宽相/窄相开销；8 子步默认时 n=17/33 每固定步 2 次（子步 0、4），n=65（≥4000 面）
    // 每固定步 1 次（子步 0）。实测折叠布仍 0 自交，披挂/折叠耗时明显低于每子步运行。
    let self_interval: usize = if triangles.len() >= 4000 { 8 } else { 4 };
    let self_triangles: Vec<[usize; 3]> = if self_enabled {
        triangles.iter().map(|t| [t.a, t.b, t.c]).collect()
    } else {
        Vec::new()
    };
    let mut lambdas = vec![0.0_f64; decoded_constraints.len()];
    let mut prev = vec![Vec3::ZERO; n];
    let h = dt / substeps as f64;
    let damp_factor = (-damping * h).exp();
    let speed_limit = if thickness > 0.0 {
        thickness / h
    } else {
        f64::INFINITY
    };
    // 面的碰撞厚度略小于顶点半径：顶点碰撞先把粒子停在 thickness 处，三角面此时
    // 位于 face_thickness 之外即可跳过 SAT；只有真正向盒内 sag 的面才进入面碰撞。
    let face_thickness = (thickness * 0.9).max(0.0);

    // 每个固定步只做一次粒子-世界 AABB 宽相：按本步最大可能位移外扩粒子的搜索框，
    // 生成候选盒列表；子步内只测候选（避免 粒子数 × 世界盒数 × 子步 的重复全扫）。
    let mut max_speed = 0.0_f64;
    for v in &vel {
        max_speed = max_speed.max(v.length());
    }
    max_speed += acceleration.length() * dt;
    let broad_margin = thickness + max_speed * dt * 2.0 + 0.05;
    let contact_passes = if triangles.is_empty() { 1 } else { MAX_CONTACT_PASSES };
    let mut candidates: Vec<Vec<usize>> = vec![Vec::new(); n];
    if !boxes.is_empty() {
        for (i, p) in pos.iter().enumerate() {
            if inv_mass[i] <= 0.0 {
                continue;
            }
            let lo = *p - Vec3::new(broad_margin, broad_margin, broad_margin);
            let hi = *p + Vec3::new(broad_margin, broad_margin, broad_margin);
            for (bi, b) in boxes.iter().enumerate() {
                if lo.x <= b.max.x
                    && hi.x >= b.min.x
                    && lo.y <= b.max.y
                    && hi.y >= b.min.y
                    && lo.z <= b.max.z
                    && hi.z >= b.min.z
                {
                    candidates[i].push(bi);
                }
            }
        }
    }

    for substep in 0..substeps {
        // 1) 速度积分：重力 + 风加速度；指数阻尼。
        for i in 0..n {
            if inv_mass[i] <= 0.0 {
                vel[i] = Vec3::ZERO;
                continue;
            }
            let mut v = vel[i] + acceleration * h;
            v = v * damp_factor;
            if v.length_sq() > speed_limit * speed_limit {
                v = v * (speed_limit / v.length());
            }
            vel[i] = v;
        }
        // 2) 位置预测。
        prev.copy_from_slice(&pos);
        for i in 0..n {
            if inv_mass[i] > 0.0 {
                pos[i] += vel[i] * h;
            }
        }
        // 3) XPBD 距离约束投影（每子步重置拉格朗日乘子）。
        for lambda in lambdas.iter_mut() {
            *lambda = 0.0;
        }
        project_constraints(&mut pos, &decoded_constraints, &inv_mass, &mut lambdas, h, iterations);
        // 4) 由约束后的位置计算候选速度（此时尚未做碰撞位置推出）。
        for i in 0..n {
            if inv_mass[i] > 0.0 {
                vel[i] = (pos[i] - prev[i]) / h;
            } else {
                vel[i] = Vec3::ZERO;
            }
        }
        // 5) 世界 AABB 接触：先粒子后三角面。位置推出不计入速度；速度只对入射
        //    法向分量做非弹性响应并在切向施加库仑摩擦。面/边确实穿入时追加一轮
        //    “距离约束 → 接触”，最后一次仍为接触；顶点接触沿用旧路径，不额外加轮。
        let mut self_passes = 0usize;
        let mut run_self = self_enabled && substep % self_interval == 0;
        for pass in 0..contact_passes {
            if pass > 0 {
                        project_constraints(&mut pos, &decoded_constraints, &inv_mass, &mut lambdas, h, iterations);
                            }
            // 先自碰撞，再世界接触：每一轮以世界碰撞收尾，保证输出不会把布留在方块里。
            let self_hit = if run_self && self_passes < MAX_SELF_PASSES_PER_SUBSTEP {
                self_passes += 1;
                resolve_self_contacts(
                    &mut pos,
                    &mut vel,
                    &inv_mass,
                    &self_triangles,
                    self_collision.thickness,
                    self_collision.friction,
                )
            } else {
                false
            };
                let _vertex_hit = resolve_vertex_contacts(
                &mut pos,
                &mut vel,
                &inv_mass,
                &candidates,
                &boxes,
                thickness,
                friction,
            );
                let (face_hit, face_overlap) = resolve_triangle_contacts(
                &mut pos,
                &mut vel,
                &inv_mass,
                &triangles,
                &boxes,
                face_thickness,
                friction,
            );
            // 后续 pass 只有在“本轮确实发生了自碰撞接触”时才需要再次自碰撞；
            // 仅世界面在持续接触（例如披挂棱角）时不必每个 pass 都重做自碰撞宽相。
            run_self = self_hit;
            // 任一轮面/自碰撞都没有命中时即可停止追加轮次：后续轮只会再次投影约束再做
            // 无命中的接触，既无必要又会在每子步固定跑满 6 轮（性能热点）。
            // （旧条件只判断 pass==0，首轮一旦命中就固定跑满 MAX_CONTACT_PASSES 轮。）
            if !face_hit && !self_hit {
                break;
            }
            // 残余面穿透已很小（≤0.25×face_thickness）且没有自碰撞接触时提前结束：此时三角面
            // 至多位于面 skin 的浅层，继续轮次收益有限而会反复投影约束；披挂/槽沿接触密集
            // 场景实测可省一半以上接触轮次。
            if !self_hit && face_overlap <= face_thickness * 0.25 {
                break;
            }
        }
    }

    let mut out = Vec::with_capacity(n * 6);
    for p in &pos {
        out.push(p.x as f32);
        out.push(p.y as f32);
        out.push(p.z as f32);
    }
    for v in &vel {
        out.push(v.x as f32);
        out.push(v.y as f32);
        out.push(v.z as f32);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DT: f32 = 1.0 / 120.0;

    fn params(
        gravity: [f32; 3],
        wind: [f32; 3],
        damping: f32,
        friction: f32,
        thickness: f32,
        substeps: f32,
        iterations: f32,
    ) -> Vec<f32> {
        vec![
            DT,
            gravity[0],
            gravity[1],
            gravity[2],
            wind[0],
            wind[1],
            wind[2],
            damping,
            friction,
            thickness,
            substeps,
            iterations,
        ]
    }

    /// 规则网格布料：返回 (positions, inv_masses, constraints)。顶点顺序 row-major
    /// `index = row * cols + col`；`orientation` 为 "xz"（水平）或 "xy"（竖直）。
    struct Grid {
        positions: Vec<f32>,
        inv: Vec<f32>,
        constraints: Vec<f32>,
        cols: usize,
        rows: usize,
    }

    fn grid(
        cols: usize,
        rows: usize,
        spacing: f64,
        orientation: &str,
        pin: &dyn Fn(usize, usize) -> bool,
        stretch_compliance: f32,
        bend_compliance: f32,
    ) -> Grid {
        let mut positions = Vec::with_capacity(cols * rows * 3);
        let mut inv = Vec::with_capacity(cols * rows);
        for r in 0..rows {
            for c in 0..cols {
                let a = c as f64 * spacing;
                let b = r as f64 * spacing;
                match orientation {
                    "xz" => {
                        positions.extend_from_slice(&[a as f32, 2.0, b as f32]);
                    }
                    _ => {
                        let y = (rows - 1 - r) as f64 * spacing;
                        positions.extend_from_slice(&[a as f32, y as f32, 0.0]);
                    }
                }
                inv.push(if pin(c, r) { 0.0 } else { 1.0 });
            }
        }
        let idx = |c: usize, r: usize| (r * cols + c) as f32;
        let mut constraints: Vec<f32> = Vec::new();
        let mut push = |i: f32, j: f32, compliance: f32| {
            let ii = i as usize;
            let jj = j as usize;
            let dx = positions[ii * 3] - positions[jj * 3];
            let dy = positions[ii * 3 + 1] - positions[jj * 3 + 1];
            let dz = positions[ii * 3 + 2] - positions[jj * 3 + 2];
            let rest = (dx * dx + dy * dy + dz * dz).sqrt();
            constraints.extend_from_slice(&[i, j, rest, compliance]);
        };
        // 结构边：水平 + 垂直 + 每个小格一条三角剖分对角线（与真实曲面三角网格一致）。
        for r in 0..rows {
            for c in 0..cols {
                if c + 1 < cols {
                    push(idx(c, r), idx(c + 1, r), stretch_compliance);
                }
                if r + 1 < rows {
                    push(idx(c, r), idx(c, r + 1), stretch_compliance);
                }
                if c + 1 < cols && r + 1 < rows {
                    push(idx(c, r), idx(c + 1, r + 1), stretch_compliance);
                }
            }
        }
        // 弯曲：每个小格另一条对角线（= 共享结构对角线的两三角形对顶点连线）。
        for r in 0..rows.saturating_sub(1) {
            for c in 0..cols.saturating_sub(1) {
                push(idx(c, r + 1), idx(c + 1, r), bend_compliance);
            }
        }
        drop(push);
        Grid { positions, inv, constraints, cols, rows }
    }

    fn step(grid: &Grid, velocities: &[f32], parameters: &[f32], boxes: &[f32]) -> (Vec<f32>, Vec<f32>) {
        let out = cloth_step_arrays(&grid.positions, velocities, &grid.inv, &grid.constraints, parameters, boxes).unwrap();
        let n = out.len() / 6;
        (out[..n * 3].to_vec(), out[n * 3..].to_vec())
    }

    fn run(steps: usize, mut g: Grid, v0: &[f32], parameters: &[f32], boxes: &[f32]) -> Grid {
        let mut v = v0.to_vec();
        for _ in 0..steps {
            let (p, nv) = step(&g, &v, parameters, boxes);
            g.positions = p;
            v = nv;
        }
        g
    }

    fn max_structural_stretch(g: &Grid, rest_constraints: &[(usize, usize, f32)]) -> f64 {
        let mut worst = 0.0_f64;
        for &(i, j, rest) in rest_constraints {
            let dx = (g.positions[i * 3] - g.positions[j * 3]) as f64;
            let dy = (g.positions[i * 3 + 1] - g.positions[j * 3 + 1]) as f64;
            let dz = (g.positions[i * 3 + 2] - g.positions[j * 3 + 2]) as f64;
            worst = worst.max((dx * dx + dy * dy + dz * dz).sqrt() / rest as f64);
        }
        worst
    }

    #[test]
    fn rest_cloth_stays_at_rest() {
        let g = grid(5, 5, 0.5, "xz", &|_, _| false, 0.0, 0.0);
        let mut v = vec![0.0_f32; g.positions.len()];
        let p = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.5, 0.02, 4.0, 2.0);
        for _ in 0..10 {
            let (np, nv) = step(&g, &v, &p, &[]);
            for (a, b) in g.positions.iter().zip(np.iter()) {
                assert!((a - b).abs() < 1.0e-5, "rest cloth drifted: {a} -> {b}");
            }
            for value in &nv {
                assert!(value.abs() < 1.0e-4, "rest cloth gained velocity: {value}");
            }
            v = nv;
        }
    }

    #[test]
    fn hanging_cloth_is_stable_and_pins_stay_fixed() {
        let cols = 7;
        let rows = 12;
        let spacing = 0.5_f64;
        let g0 = grid(cols, rows, spacing, "xy", &|_, r| r == 0, 1.0e-6, 2.0e-4);
        let rest_edges: Vec<(usize, usize, f32)> = g0
            .constraints
            .chunks_exact(4)
            .take(cols * (rows - 1) + (cols - 1) * rows + (cols - 1) * (rows - 1))
            .map(|c| (c[0] as usize, c[1] as usize, c[2]))
            .collect();
        let pinned_positions: Vec<f32> = (0..cols).flat_map(|c| g0.positions[c * 3..c * 3 + 3].to_vec()).collect();
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let v0 = vec![0.0_f32; g0.positions.len()];
        let g = run(240, g0, &v0, &p, &[]);
        for value in &g.positions {
            assert!(value.is_finite(), "cloth exploded: non-finite position");
        }
        for (c, expected) in pinned_positions.chunks_exact(3).enumerate() {
            let i = c * 3;
            assert!((g.positions[i] - expected[0]).abs() < 1.0e-5);
            assert!((g.positions[i + 1] - expected[1]).abs() < 1.0e-5);
            assert!((g.positions[i + 2] - expected[2]).abs() < 1.0e-5);
        }
        let stretch = max_structural_stretch(&g, &rest_edges);
        println!("hanging cloth max structural stretch = {stretch:.5}");
        assert!(stretch < 1.08, "cloth stretched too far: {stretch}");
        let bottom_start = g.positions[(rows - 1) * cols * 3 + 1];
        assert!(bottom_start < 2.0, "bottom row should hang below its initial 2.0, got {bottom_start}");
    }

    #[test]
    fn free_cloth_falls_onto_ground_without_tunneling() {
        let g0 = grid(7, 7, 0.5, "xz", &|_, _| false, 1.0e-6, 1.0e-4);
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let ground = [-20.0_f32, -1.0, -20.0, 20.0, 0.0, 20.0];
        let v0 = vec![0.0_f32; g0.positions.len()];
        let g = run(300, g0, &v0, &p, &ground);
        let thickness = 0.02_f64;
        let mut min_y = f64::INFINITY;
        let mut max_speed_y = 0.0_f64;
        for i in 0..49 {
            let y = g.positions[i * 3 + 1] as f64;
            min_y = min_y.min(y);
            assert!(y >= thickness - 1.0e-3, "particle {i} tunneled into ground: y={y}");
            max_speed_y = max_speed_y.max((g.positions[i * 3 + 1] as f64).abs());
        }
        println!("ground rest min_y = {min_y:.4}");
        assert!(min_y < thickness + 0.02, "cloth should come to rest on the ground, min_y={min_y}");
        assert!(max_speed_y.is_finite());
    }

    #[test]
    fn friction_slows_sliding_cloth() {
        let make = || grid(5, 5, 0.5, "xz", &|_, _| false, 1.0e-6, 1.0e-4);
        let ground = [-20.0_f32, -1.0, -20.0, 20.0, 0.0, 20.0];
        let mut start = make();
        // 放在地面上表面（厚度 0.02）并给切向初速度。
        for i in 0..25 {
            start.positions[i * 3 + 1] = 0.02;
        }
        let v0: Vec<f32> = (0..25).flat_map(|_| vec![2.0_f32, 0.0, 0.0]).collect();
        let frictionless = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.02, 0.0, 0.02, 8.0, 1.0);
        let friction = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.02, 0.8, 0.02, 8.0, 1.0);
        let a = run(60, start, &v0, &frictionless, &ground);
        let mut b = make();
        for i in 0..25 {
            b.positions[i * 3 + 1] = 0.02;
        }
        let b = run(60, b, &v0, &friction, &ground);
        let mean_x = |g: &Grid| -> f64 {
            let mut sum = 0.0;
            for i in 0..25 {
                sum += (g.positions[i * 3] - make().positions[i * 3]) as f64;
            }
            sum / 25.0
        };
        let dx_a = mean_x(&a);
        let dx_b = mean_x(&b);
        println!("slide displacement: frictionless={dx_a:.3} m, friction=0.8 -> {dx_b:.3} m");
        assert!(dx_a > 0.25, "frictionless cloth should slide, dx={dx_a}");
        assert!(dx_b < dx_a * 0.6, "friction should slow sliding: {dx_b} vs {dx_a}");
    }

    #[test]
    fn initially_touching_or_embedded_cloth_is_not_launched() {
        // 审查反例：初始贴地（y=0）或嵌入（y=-0.01）的布料，旧实现把推出的
        // thickness 位移 / h 变成约 19–36 m/s 的弹飞速度。现在推出不计入速度。
        let ground = [-20.0_f32, -1.0, -20.0, 20.0, 0.0, 20.0];
        let parameters = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        for (label, y0) in [("touching", 0.0_f32), ("embedded", -0.01_f32)] {
            let mut g = grid(5, 5, 0.5, "xz", &|_, _| false, 1.0e-6, 1.0e-4);
            for i in 0..25 {
                g.positions[i * 3 + 1] = y0;
            }
            let mut v = vec![0.0_f32; 75];
            let mut max_y = f32::NEG_INFINITY;
            let mut max_speed = 0.0_f32;
            for _ in 0..120 {
                let (p, nv) = step(&g, &v, &parameters, &ground);
                g.positions = p;
                v = nv;
                for i in 0..25 {
                    max_y = max_y.max(g.positions[i * 3 + 1]);
                }
                for value in &v {
                    max_speed = max_speed.max(value.abs());
                }
            }
            let mut min_y = f32::INFINITY;
            for i in 0..25 {
                min_y = min_y.min(g.positions[i * 3 + 1]);
            }
            println!("{label}: y0={y0}, maxY={max_y:.4}, finalMinY={min_y:.4}, maxSpeed={max_speed:.4}");
            assert!(max_y < 0.05, "{label}: initially overlapping cloth was launched: maxY={max_y}");
            assert!(max_speed < 0.5, "{label}: launch velocity too high: {max_speed}");
            assert!(
                min_y >= 0.02 - 1.0e-3 && min_y < 0.03,
                "{label}: cloth should rest at thickness 0.02 above ground, got minY={min_y}"
            );
        }
        // 上边固定在表面（y=0）时：固定粒子保持原位，其余粒子被推出但不弹飞。
        let mut pinned = grid(5, 5, 0.5, "xz", &|_, r| r == 0, 1.0e-6, 1.0e-4);
        for i in 0..25 {
            pinned.positions[i * 3 + 1] = 0.0;
        }
        let mut v = vec![0.0_f32; 75];
        let mut max_y = f32::NEG_INFINITY;
        for _ in 0..120 {
            let (p, nv) = step(&pinned, &v, &parameters, &ground);
            pinned.positions = p;
            v = nv;
            for i in 0..25 {
                max_y = max_y.max(pinned.positions[i * 3 + 1]);
            }
        }
        println!("pinned-top touching: maxY={max_y:.4}");
        assert!(max_y < 0.05, "pinned-top touching cloth was launched: maxY={max_y}");
        for i in 0..5 {
            assert!(
                pinned.positions[i * 3 + 1].abs() < 1.0e-4,
                "pinned particle {i} must stay on the surface, y={}",
                pinned.positions[i * 3 + 1]
            );
        }
    }

    #[test]
    fn high_speed_velocity_is_capped_and_does_not_tunnel_thin_box() {
        // 限幅：单粒子以 -1000 m/s 初始速度自由运动一个固定步；vmax=thickness/h≈19.2 m/s。
        let parameters = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.02, 8.0, 1.0);
        let inv = [1.0_f32];
        let out = cloth_step_arrays(&[0.0, 0.5, 0.0], &[0.0, -1000.0, 0.0], &inv, &[], &parameters, &[]).unwrap();
        let vy = out[4];
        let dy = out[1] - 0.5;
        println!("speed cap: vy={vy:.4} m/s, dy={dy:.4} m");
        assert!((vy + 19.2).abs() < 0.01, "velocity must be capped to thickness/h (19.2): {vy}");
        assert!((dy + 8.0 * 0.02).abs() < 0.002, "per-step displacement must be <= substeps*thickness: {dy}");

        // 防穿透：粒子以 -60 m/s 射向 0.0625 m 薄盒（box y=[0,0.0625]），应在盒顶停住。
        let thin_box = [-1.0_f32, 0.0, -1.0, 1.0, 0.0625, 1.0];
        let mut pos = vec![0.0_f32, 0.5, 0.0];
        let mut vel = vec![0.0_f32, -60.0, 0.0];
        for _ in 0..60 {
            let step = cloth_step_arrays(&pos, &vel, &inv, &[], &parameters, &thin_box).unwrap();
            pos = step[..3].to_vec();
            vel = step[3..6].to_vec();
        }
        let rest_y = 0.0625_f32 + 0.02_f32;
        println!("thin box: y={:.5} (expect {rest_y:.5}), vy={:.4}", pos[1], vel[1]);
        assert!(
            pos[1] >= rest_y - 1.0e-3,
            "particle tunneled through 0.0625 m thin box: y={}",
            pos[1]
        );
        assert!(
            pos[1] <= rest_y + 0.01,
            "particle should rest on top of the thin box: y={}",
            pos[1]
        );
        for value in pos.iter().chain(vel.iter()) {
            assert!(value.is_finite());
        }
    }

    #[test]
    fn adjacent_boxes_are_merged_so_particles_inside_their_seam_escape() {
        // 审查反例：两个相邻盒共享竖直面，粒子在 x=0.98（右盒内、靠近共享面）时
        // 左盒推 +X、右盒推 -X，永远卡在并集内部。合并后应按并集最近外表面一次推出。
        let boxes = [
            -1.0_f32, -1.0, -1.0, 0.0, 1.0, 1.0,
            0.0, -1.0, -1.0, 1.0, 1.0, 1.0,
        ];
        let parameters = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.02, 8.0, 1.0);
        for x0 in [0.02_f32, -0.02_f32] {
            let mut pos = vec![x0, 0.0, 0.0];
            let mut vel = vec![0.0_f32; 3];
            let inv = [1.0_f32];
            for _ in 0..10 {
                let out = cloth_step_arrays(&pos, &vel, &inv, &[], &parameters, &boxes).unwrap();
                pos = out[..3].to_vec();
                vel = out[3..6].to_vec();
            }
            println!("seam escape: x0={x0} -> x={:.4}, |v|={:.5}", pos[0], (vel[0] * vel[0] + vel[1] * vel[1] + vel[2] * vel[2]).sqrt());
            assert!(pos[0].abs() > 1.0 + 0.015, "particle stuck inside merged box union: x={}", pos[0]);
            assert!((pos[0] - x0).signum() == x0.signum(), "particle should exit through the nearest outer face");
            assert!((pos[1]).abs() < 1.0e-6, "no gravity: y should stay 0, got {}", pos[1]);
            for value in &vel {
                assert!(value.abs() < 1.0e-4, "pure depenetration must not add velocity: {value}");
            }
        }
    }

    #[test]
    fn stretch_and_bending_compliance_soften_the_cloth() {
        // 拉伸：悬垂条带，柔度越大伸长越多。
        let pinned_top = |_: usize, r: usize| r == 0;
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let v0 = |n: usize| vec![0.0_f32; n];
        let stiff0 = grid(3, 13, 0.5, "xy", &pinned_top, 0.0, 2.0e-4);
        let v = v0(stiff0.positions.len());
        let stiff = run(240, grid(3, 13, 0.5, "xy", &pinned_top, 0.0, 2.0e-4), &v, &p, &[]);
        let soft = run(240, grid(3, 13, 0.5, "xy", &pinned_top, 5.0e-3, 2.0e-4), &v, &p, &[]);
        let bottom_y = |g: &Grid| -> f32 {
            let row = 12;
            (0..3).map(|c| g.positions[(row * 3 + c) * 3 + 1]).sum::<f32>() / 3.0
        };
        println!("stretch: stiff bottom_y={:.3}, soft bottom_y={:.3}", bottom_y(&stiff), bottom_y(&soft));
        assert!(bottom_y(&soft) < bottom_y(&stiff) - 0.05, "softer stretch compliance should elongate more");

        // 弯曲：水平布条左右两列固定，重力下中间下垂；弯曲柔度大者下垂更多。
        let pin_edges = |c: usize, _: usize| c == 0 || c == 8;
        let p2 = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let v2 = v0(9 * 3 * 3);
        let stiff_bend = run(120, grid(9, 3, 0.5, "xz", &pin_edges, 1.0e-6, 1.0e-8), &v2, &p2, &[]);
        let soft_bend = run(120, grid(9, 3, 0.5, "xz", &pin_edges, 1.0e-6, 5.0e-4), &v2, &p2, &[]);
        let far_y = |g: &Grid| -> f32 {
            (0..3).map(|r| g.positions[(r * 9 + 4) * 3 + 1]).sum::<f32>() / 3.0
        };
        println!("bending: stiff far_y={:.3}, soft far_y={:.3}", far_y(&stiff_bend), far_y(&soft_bend));
        assert!(far_y(&soft_bend) < far_y(&stiff_bend) - 0.04, "softer bending compliance should sag more");
        let _ = stiff0;
    }

    #[test]
    fn cloth_step_is_deterministic_and_output_layout_is_positions_then_velocities() {
        let g = grid(6, 6, 0.5, "xz", &|_, _| false, 1.0e-6, 1.0e-4);
        let v: Vec<f32> = (0..36).flat_map(|i| vec![0.3_f32 * (i % 3) as f32, 0.0, -0.2]).collect();
        let p = params([0.0, -9.81, 0.0], [1.0, 0.0, 0.5], 0.05, 0.5, 0.02, 8.0, 2.0);
        let ground = [-10.0_f32, -1.0, -10.0, 10.0, 0.0, 10.0];
        let a = cloth_step_arrays(&g.positions, &v, &g.inv, &g.constraints, &p, &ground).unwrap();
        let b = cloth_step_arrays(&g.positions, &v, &g.inv, &g.constraints, &p, &ground).unwrap();
        assert_eq!(a.len(), 36 * 6);
        assert_eq!(a, b, "cloth step must be deterministic");
        let n = 36;
        for i in 0..n {
            assert!(a[i * 3].is_finite() && a[i * 3 + 1].is_finite() && a[i * 3 + 2].is_finite());
            let vx = a[n * 3 + i * 3];
            let vy = a[n * 3 + i * 3 + 1];
            let vz = a[n * 3 + i * 3 + 2];
            assert!(vx.is_finite() && vy.is_finite() && vz.is_finite());
        }
    }

    #[test]
    fn pinned_particles_never_move_or_gain_velocity() {
        let g = grid(4, 4, 0.5, "xz", &|c, _| c == 0, 0.0, 0.0);
        let v0 = vec![0.0_f32; g.positions.len()];
        let p = params([0.0, -9.81, 0.0], [3.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let (pos, vel) = step(&g, &v0, &p, &[]);
        for r in 0..4 {
            let i = r * 4; // 第 0 列（布局 row-major）
            for k in 0..3 {
                assert_eq!(pos[i * 3 + k], g.positions[i * 3 + k], "pinned particle moved");
                assert_eq!(vel[i * 3 + k], 0.0, "pinned particle gained velocity");
            }
        }
    }

    #[test]
    fn invalid_inputs_are_rejected() {
        let g = grid(3, 3, 0.5, "xz", &|_, _| false, 0.0, 0.0);
        let v = vec![0.0_f32; g.positions.len()];
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 4.0, 1.0);
        let ok = |pos: &[f32], vel: &[f32], inv: &[f32], c: &[f32], pp: &[f32], w: &[f32]| {
            cloth_step_arrays(pos, vel, inv, c, pp, w).is_ok()
        };
        assert!(ok(&g.positions, &v, &g.inv, &g.constraints, &p, &[]));
        let mut bad = g.positions.clone();
        bad[1] = f32::NAN;
        assert!(!ok(&bad, &v, &g.inv, &g.constraints, &p, &[]));
        assert!(!ok(&g.positions, &v[..v.len() - 3], &g.inv, &g.constraints, &p, &[]));
        let mut inv = g.inv.clone();
        inv[0] = -1.0;
        assert!(!ok(&g.positions, &v, &inv, &g.constraints, &p, &[]));
        let mut c = g.constraints.clone();
        c[0] = 99.0;
        assert!(!ok(&g.positions, &v, &g.inv, &c, &p, &[]));
        let mut c2 = g.constraints.clone();
        c2[1] = c2[0];
        assert!(!ok(&g.positions, &v, &g.inv, &c2, &p, &[]));
        let mut p2 = p.clone();
        p2[0] = 0.0;
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p2, &[]));
        let mut p3 = p.clone();
        p3[10] = 0.0;
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p3, &[]));
        let mut p4 = p.clone();
        p4[11] = 9.0;
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p4, &[]));
        let mut p5 = p.clone();
        p5[8] = 1.5;
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p5, &[]));
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p, &[1.0, 2.0, 3.0, 0.5, 0.5, 0.5]));
        assert!(!ok(&g.positions, &v, &g.inv, &g.constraints, &p[..11], &[]));
    }

    #[test]
    fn large_cloth_smoke_and_performance() {
        let cols = 33;
        let rows = 33;
        let g0 = grid(cols, rows, 0.5, "xz", &|_, _| false, 1.0e-6, 1.0e-4);
        let n = cols * rows;
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        let ground = [-20.0_f32, -1.0, -20.0, 20.0, 0.0, 20.0];
        let mut v = vec![0.0_f32; n * 3];
        let mut pos = g0.positions;
        let mut constraints = g0.constraints;
        let inv = g0.inv;
        let start = std::time::Instant::now();
        let steps = 60;
        for _ in 0..steps {
            let out = cloth_step_arrays(&pos, &v, &inv, &constraints, &p, &ground).unwrap();
            pos = out[..n * 3].to_vec();
            v = out[n * 3..].to_vec();
        }
        let elapsed = start.elapsed().as_secs_f64();
        println!(
            "large cloth {cols}x{rows} ({} particles, {} constraints): {:.3} ms/step (test executable; use --release for representative timing)",
            n, constraints.len() / 4, elapsed * 1000.0 / steps as f64
        );
        for value in pos.iter().chain(v.iter()) {
            assert!(value.is_finite());
        }
        let _ = &mut constraints;
    }

    #[test]
    fn triangle_sat_detects_face_only_penetration() {
        let tri_a = Vec3::new(0.0, 2.0, 0.0);
        let tri_b = Vec3::new(2.0, 2.0, 0.0);
        let tri_c = Vec3::new(2.0, 0.0, 0.0);
        let box_ = ClothBox {
            min: Vec3::new(0.2 - 0.02, 0.5 - 0.02, -0.5 - 0.02),
            max: Vec3::new(1.2 + 0.02, 1.5 + 0.02, 0.5 + 0.02),
        };
        let (normal, depth) = triangle_box_mtv(tri_a, tri_b, tri_c, &box_)
            .expect("block intersects the triangle face");
        println!("tri sat: normal={normal:?} depth={depth}");
        let moved_a = tri_a + normal * depth;
        let moved_b = tri_b + normal * depth;
        let moved_c = tri_c + normal * depth;
        assert!(
            triangle_box_mtv(moved_a, moved_b, moved_c, &box_).is_none(),
            "moving by the MTV must separate the triangle"
        );
    }

    #[test]
    fn mesh_step_pushes_triangle_out_of_intersecting_box() {
        let positions = [0.0_f32, 2.0, 0.0, 2.0, 2.0, 0.0, 2.0, 0.0, 0.0];
        let velocities = [0.0_f32; 9];
        let inv = [1.0_f32, 1.0, 1.0];
        let params = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.5, 0.02, 8.0, 1.0);
        let boxes = [0.2_f32, 0.5, -0.5, 1.2, 1.5, 0.5];
        let triangles = [0.0_f32, 1.0, 2.0];
        let out = cloth_step_arrays_mesh(
            &positions,
            &velocities,
            &inv,
            &[],
            &params,
            &boxes,
            &triangles,
        )
        .unwrap();
        println!("mesh step out: {:?}", &out[..9]);
        let moved = Vec3::new(out[0] as f64, out[1] as f64, out[2] as f64);
        let moved2 = Vec3::new(out[3] as f64, out[4] as f64, out[5] as f64);
        let moved3 = Vec3::new(out[6] as f64, out[7] as f64, out[8] as f64);
        assert!((moved.z - 0.0).abs() + (moved2.z - 0.0).abs() + (moved3.z - 0.0).abs() > 0.01,
            "mesh step should move the intersecting triangle");
    }

    #[test]
    fn surface_corner_tie_break_prefers_vertical_normal() {
        // 顶点正好位于盒顶面与侧棱/角：旧实现按 X→Y→Z 的 `<` 比较会把 x=min 边界推成 -X，
        // 导致正好平放在台面上的布被水平弹飞（对抗审查 D09）。现应优先 +Y/-Y。
        let b = ClothBox {
            min: Vec3::new(0.0, 0.0, 0.0),
            max: Vec3::new(1.0, 1.0, 1.0),
        };
        let mut p = Vec3::new(0.0, 1.0, 0.0);
        let n = collide_particle_box(&mut p, &b, 0.02).expect("corner contact");
        assert!(n.y > 0.99 && n.x.abs() < 1.0e-12 && n.z.abs() < 1.0e-12, "normal {n:?}");
        assert!((p.x).abs() < 1.0e-12 && (p.z).abs() < 1.0e-12 && (p.y - 1.02).abs() < 1.0e-9, "p {p:?}");
        let mut q = Vec3::new(1.0, 1.0, 1.0);
        let n2 = collide_particle_box(&mut q, &b, 0.02).expect("corner contact");
        assert!(n2.y > 0.99, "normal {n2:?}");
        assert!((q.y - 1.02).abs() < 1.0e-9 && (q.x - 1.0).abs() < 1.0e-12 && (q.z - 1.0).abs() < 1.0e-12);
        // 底面角仍向下（-Y），不能推到盒内。
        let mut r = Vec3::new(0.0, 0.0, 0.0);
        let n3 = collide_particle_box(&mut r, &b, 0.02).expect("corner contact");
        assert!(n3.y < -0.99 && (r.y + 0.02).abs() < 1.0e-9, "bottom corner {n3:?} {r:?}");
    }

    #[test]
    fn pinned_vertex_on_box_surface_does_not_explode() {
        // 2×2 布（2 三角形）平放在 1×1×0.5 盒顶面；一个角固定（inv=0）在盒面上（面 skin 内）。
        // 旧实现对该不可满足的三角面-盒接触反复给自由顶点“补足固定点深度”，能量注入爆炸。
        // 现应跳过不可满足面 SAT，自由顶点由顶点碰撞稳定在盒顶上方，固定点保持不动。
        let mut positions = vec![
            0.0_f32, 0.5, 0.0, 1.0, 0.5, 0.0,
            0.0, 0.5, 1.0, 1.0, 0.5, 1.0,
        ];
        let inv = [0.0_f32, 1.0, 1.0, 1.0];
        let mut velocities = vec![0.0_f32; positions.len()];
        let constraints = [
            0.0_f32, 1.0, 1.0, 1.0e-8,
            0.0, 2.0, 1.0, 1.0e-8,
            1.0, 3.0, 1.0, 1.0e-8,
            2.0, 3.0, 1.0, 1.0e-8,
            0.0, 3.0, std::f32::consts::SQRT_2, 1.0e-8,
        ];
        let triangles = [0.0_f32, 1.0, 3.0, 0.0, 3.0, 2.0];
        let boxes = [0.0_f32, 0.0, 0.0, 1.0, 0.5, 1.0];
        let p = params([0.0, -9.81, 0.0], [0.0, 0.0, 0.0], 0.05, 0.5, 0.02, 8.0, 1.0);
        for _ in 0..180 {
            let out = cloth_step_arrays_mesh(
                &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles,
            )
            .unwrap();
            let n = positions.len();
            positions.copy_from_slice(&out[..n]);
            velocities.copy_from_slice(&out[n..]);
        }
        println!("pinned-on-surface positions: {:?}", positions);
        for value in &positions {
            assert!(value.is_finite(), "non-finite position after pinned surface contact");
        }
        // 固定角点在原始 (0,0.5,0)（inv=0 不应移动）。
        assert!(
            positions[0].abs() < 1.0e-4
                && (positions[1] - 0.5).abs() < 1.0e-4
                && positions[2].abs() < 1.0e-4,
            "pinned vertex moved: {:?}",
            &positions[..3]
        );
        // 自由顶点不应被甩到远处（旧实现 2s 后可超过 7~8 m/帧并拉伸 20×）。
        for i in 0..4 {
            let (x, y, z) = (positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2]);
            assert!(x.abs() < 2.0 && y.abs() < 2.0 && z.abs() < 2.0, "free vertex flew away: ({x},{y},{z})");
        }
    }

    struct OffSolver;
    impl ClothGpuSolver for OffSolver {
        fn run_substeps(
            &self,
            _positions: &[f32],
            _velocities: &[f32],
            _boxes: &[f32],
            _params: &[f32],
            _first_substep: usize,
            _last_substep: usize,
            _out: &mut [f32],
        ) -> bool {
            false
        }
        fn backend_name(&self) -> &'static str {
            "off"
        }
    }

    struct FillSolver {
        value: f32,
    }
    impl ClothGpuSolver for FillSolver {
        fn run_substeps(
            &self,
            _positions: &[f32],
            _velocities: &[f32],
            _boxes: &[f32],
            _params: &[f32],
            _first_substep: usize,
            _last_substep: usize,
            out: &mut [f32],
        ) -> bool {
            out.fill(self.value);
            true
        }
        fn backend_name(&self) -> &'static str {
            "fill"
        }
    }

    #[test]
    fn gpu_entry_falls_back_to_cpu_on_backend_failure() {
        let positions = [1.0_f32, 2.0, 3.0];
        let velocities = [0.1_f32, 0.0, -0.2];
        let inv = [1.0_f32];
        let constraints: [f32; 0] = [];
        let triangles: [f32; 0] = [];
        let boxes: [f32; 0] = [];
        let p = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.0, 8.0, 1.0);
        let sp = [0.02_f32, 0.35, 0.0, 0.0];
        let cpu = cloth_step_arrays_self(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp,
        )
        .unwrap();
        let (out, used) = cloth_step_arrays_self_gpu(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp, &OffSolver,
        )
        .unwrap();
        assert!(!used, "backend failure must report CPU fallback");
        assert_eq!(out, cpu, "fallback output must match CPU exactly");
    }

    #[test]
    fn gpu_entry_rejects_non_finite_output_and_falls_back() {
        let positions = [1.0_f32, 2.0, 3.0];
        let velocities = [0.0_f32, 0.0, 0.0];
        let inv = [1.0_f32];
        let constraints: [f32; 0] = [];
        let triangles: [f32; 0] = [];
        let boxes: [f32; 0] = [];
        let p = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.0, 8.0, 1.0);
        let sp = [0.02_f32, 0.35, 0.0, 0.0];
        let cpu = cloth_step_arrays_self(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp,
        )
        .unwrap();
        let (out, used) = cloth_step_arrays_self_gpu(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp,
            &FillSolver { value: f32::NAN },
        )
        .unwrap();
        assert!(!used, "non-finite GPU output must be rejected");
        assert_eq!(out, cpu, "rejected GPU output must fall back to CPU exactly");
    }

    #[test]
    fn gpu_entry_uses_solver_output_when_valid() {
        let positions = [1.0_f32, 2.0, 3.0];
        let velocities = [0.1_f32, 0.0, 0.0];
        let inv = [1.0_f32];
        let constraints: [f32; 0] = [];
        let triangles: [f32; 0] = [];
        let boxes: [f32; 0] = [];
        let p = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.0, 8.0, 1.0);
        let sp = [0.02_f32, 0.35, 0.0, 0.0];
        let (out, used) = cloth_step_arrays_self_gpu(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp,
            &FillSolver { value: 7.0 },
        )
        .unwrap();
        assert!(used, "valid GPU output should be used");
        assert_eq!(out, vec![7.0_f32; 6]);
    }

    #[test]
    fn gpu_entry_validates_inputs_before_calling_backend() {
        let positions = [1.0_f32, 2.0]; // 非 3 的倍数
        let velocities = [0.0_f32, 0.0];
        let inv = [1.0_f32];
        let constraints: [f32; 0] = [];
        let triangles: [f32; 0] = [];
        let boxes: [f32; 0] = [];
        let p = params([0.0, 0.0, 0.0], [0.0, 0.0, 0.0], 0.0, 0.0, 0.0, 8.0, 1.0);
        let sp = [0.02_f32, 0.35, 0.0, 0.0];
        let err = cloth_step_arrays_self_gpu(
            &positions, &velocities, &inv, &constraints, &p, &boxes, &triangles, &sp,
            &FillSolver { value: 7.0 },
        )
        .unwrap_err();
        assert!(err.contains("positions"), "unexpected error: {err}");
    }

    #[test]
    fn self_contacts_f32_identity_without_triangles() {
        let positions = [1.0_f32, 2.0, 3.0, -1.0, 0.5, 2.0];
        let velocities = [0.25_f32, -0.5, 0.125, 0.0, 0.0, 0.0];
        let inv = [1.0_f32, 0.5];
        let triangles: [f32; 0] = [];
        let sp = [0.02_f32, 0.35, 1.0, 0.0];
        let out =
            cloth_resolve_self_contacts_f32(&positions, &velocities, &inv, &triangles, &sp).unwrap();
        assert_eq!(out.len(), 12);
        assert_eq!(&out[..6], &positions);
        assert_eq!(&out[6..], &velocities);
    }

    #[test]
    fn self_contacts_f32_rejects_invalid_inputs() {
        let positions = [0.0_f32; 9];
        let velocities = [0.0_f32; 9];
        let inv = [1.0_f32; 3];
        let tri = [0.0_f32, 1.0, 2.0];
        let bad_tri = [0.0_f32, 1.0, 7.0];
        let sp = [0.02_f32, 0.35, 1.0, 0.0];
        assert!(
            cloth_resolve_self_contacts_f32(&positions, &velocities, &inv, &bad_tri, &sp).is_err()
        );
        let bad_sp = [0.02_f32, 1.5, 1.0, 0.0];
        assert!(
            cloth_resolve_self_contacts_f32(&positions, &velocities, &inv, &tri, &bad_sp).is_err()
        );
    }

    #[test]
    fn merge_world_boxes_f32_merges_adjacent_and_rejects_invalid() {
        // 三个相邻单位盒：x 方向两块在 y∈[0,1] 合并，再与上方同底面的第三块沿 y 合并。
        let raw = [
            -1.0_f32, 0.0, -1.0, 0.0, 1.0, 1.0, // [-1,0]x[0,1]x[-1,1]
            0.0_f32, 0.0, -1.0, 1.0, 1.0, 1.0,  // [0,1]x[0,1]x[-1,1]
            -1.0_f32, 1.0, -1.0, 1.0, 2.0, 1.0, // [-1,1]x[1,2]x[-1,1]
        ];
        let merged = merge_world_boxes_f32(&raw).unwrap();
        assert_eq!(merged.len(), 6, "three adjacent boxes must merge into one");
        assert_eq!(&merged[..6], &[-1.0, 0.0, -1.0, 1.0, 2.0, 1.0]);
        assert!(merge_world_boxes_f32(&[0.0; 5]).is_err());
        assert!(merge_world_boxes_f32(&[1.0, 0.0, 0.0, 0.0, 1.0, 1.0]).is_err());
    }

}
