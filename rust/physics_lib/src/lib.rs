//! Theorem 自研刚体物理内核。
//!
//! # 能力范围
//! * 六自由度刚体：解析球体、OBB 盒体、由多个局部 OBB/球组成的复合碰撞体，
//!   以及任意凸多面体（凸包）碰撞体；
//! * 全局加速度（含重力）、线性/角阻尼、恢复系数与摩擦；
//! * 球/盒/复合体/凸包与静态世界方块盒、其他刚体的碰撞（通用凸包 SAT + 参考面裁剪）；
//! * SAT 检测 + 参考面裁剪多点接触 + 顺序冲量求解 + 位置修正 + 休眠；
//! * 连续碰撞：按线速度、转动扫掠、角加速度与最小碰撞厚度自适应切分子步，避免高速穿透；
//! * 可选 CCD 子步轨迹采集：[`step_arrays_with_parts_traced`] 在每个连续子步之后输出
//!   刚体状态（不采集时走 `NoTrace` 空观察者，编译期内联为空操作，无额外开销）；
//! * 静态（固定）刚体：逆质量为零，可作为不可动障碍继续参与碰撞。
//!
//! # 与 Java/FFM 的边界
//! 所有跨语言数据都是 `f32` 紧凑数组，不使用跨 FFI 分配：
//! * 刚体：每体 [`BODY_STRIDE`] = 28 个 f32，布局见 [`BODY_STRIDE`] 文档；
//! * 世界盒：每盒 [`WORLD_BOX_STRIDE`] = 6 个 f32（min xyz, max xyz）；
//! * 碰撞部件：基础记录为 [`COLLIDER_PART_STRIDE`] = 7 个 f32（局部中心 xyz, 尺寸 xyz, 类型；
//!   类型 0=OBB 半尺寸，类型 1=解析球半径），类型 2 为变长凸包记录（布局见
//!   [`COLLIDER_PART_STRIDE`] 文档）；
//! * 参数：[`PARAM_COUNT`] = 8 个 f32（加速度 xyz, dt, 线性阻尼, 角阻尼, 世界摩擦, 世界恢复系数）。
//!
//! 输入数组只读，输出由调用方提供（在 [`step_arrays`] 之上再包一层 C ABI）。
//! 轨迹缓冲由调用方提供，布局见 [`step_arrays_with_parts_traced`]。
//! 本 crate 不依赖 MC 或第三方物理库。

mod collision;
pub mod cloth_gpu;
mod hull;
mod math;
mod soft;
mod soft_self;

use collision::{aabb_overlap, collide_obb, Contact, Manifold, Obb};
use hull::{collide_hull_hull, collide_hull_obb, collide_hull_sphere, Hull, WorldHull};
use math::{Mat3, Quat, Vec3};
use std::collections::BTreeMap;
use std::sync::Arc;

pub use soft::{
    cloth_step_arrays, cloth_step_arrays_mesh, cloth_step_arrays_self, CLOTH_CONSTRAINT_STRIDE,
    cloth_step_arrays_self_gpu, cloth_resolve_self_contacts_f32, merge_world_boxes_f32,
    CLOTH_PARAM_COUNT, CLOTH_SELF_PARAM_COUNT,
};
pub use cloth_gpu::ClothGpuSolver;

/// 每个刚体的 f32 元素个数。
///
/// 布局：
/// | 下标 | 含义 |
/// |---|---|
/// | 0..2 | 质心位置 x,y,z |
/// | 3..6 | 姿态四元数 x,y,z,w（局部 → 世界） |
/// | 7..9 | 局部包围盒半尺寸 x,y,z（用于宽相/世界查询；球体时三轴等于半径，复合体时包含全部部件） |
/// | 10..12 | 线速度 x,y,z（世界系，m/s） |
/// | 13..15 | 角速度 x,y,z（世界系，rad/s） |
/// | 16 | 质量（kg） |
/// | 17 | 恢复系数 |
/// | 18 | 摩擦系数 |
/// | 19 | 休眠计时（秒） |
/// | 20 | 是否休眠（> 0.5 为真） |
/// | 21 | 碰撞体类型：0=OBB，1=解析球体，2=复合体或凸包 |
/// | 22 | 碰撞体在碰撞部件记录数组中的起始记录下标（仅类型 2） |
/// | 23 | 碰撞体占用的部件记录数（仅类型 2）；凸包恒为 1 |
/// | 24 | 是否静态刚体（> 0.5 为真） |
/// | 25..27 | 保留（输出写 0） |
pub const BODY_STRIDE: usize = 28;
/// 每个静态世界 AABB 的 f32 元素个数：min x,y,z，max x,y,z。
pub const WORLD_BOX_STRIDE: usize = 6;
/// 每个复合碰撞体部件记录的基础 f32 元素个数：局部中心 x,y,z，尺寸 x,y,z，类型。
/// 类型 0=轴向 OBB（尺寸为半尺寸）；类型 1=解析球（尺寸三个分量均等于半径）。
///
/// 类型 2 是占据 1 个部件记录的变长凸包记录，紧跟 7 个 f32 头部之后依次为：
/// * 头部：`[0, 0, 0, nv, nf, 0, 2]`（nv=顶点数，nf=面数，均为 1..=4096 之间的整数）；
/// * `nv * 3` 个 f32 顶点坐标（刚体局部坐标，原点与坐标轴同刚体，原点即质心）；
/// * `nf` 个面，每个面为 `[n, i0, i1, ..., i(n-1)]`（n>=3，下标 0..nv-1；面环从外侧看
///   逆时针，外法线朝外）。
///
/// 刚体类型 2 的 offset..offset+count 个记录若恰为 1 个凸包记录则为凸包刚体（对外仍编码为
/// 类型 2，并保留 offset/count）；否则所有记录都必须是基础 OBB/球部件并组成复合体。
/// 凸包不能与其他部件混合。
pub const COLLIDER_PART_STRIDE: usize = 7;
/// 每次步进参数数组的 f32 元素个数。
pub const PARAM_COUNT: usize = 8;

const COLLIDER_OBB: f64 = 0.0;
const COLLIDER_SPHERE: f64 = 1.0;
const COLLIDER_COMPOUND: f64 = 2.0;
const PART_KIND_OBB: f64 = 0.0;
const PART_KIND_SPHERE: f64 = 1.0;
const PART_KIND_HULL: f64 = 2.0;
const SHAPE_TOLERANCE: f64 = 1.0e-7;

const WORLD: usize = usize::MAX;
const VELOCITY_ITERATIONS: usize = 24;
const PENETRATION_SLOP: f64 = 0.002;
const POSITION_CORRECTION: f64 = 0.8;
const RESTITUTION_THRESHOLD: f64 = 1.0;
const SLEEP_LINEAR_SPEED: f64 = 0.05;
const SLEEP_ANGULAR_SPEED: f64 = 0.08;
const SLEEP_DELAY: f64 = 0.6;
/// 休眠稳定性判据：接触点凸包（投影到接触法平面）允许包含质心投影的几何容差（米）。
const SUPPORT_TOLERANCE: f64 = 2.0e-4;
/// 接触法线分组阈值（点积），约 8° 内的法线视为同一支承方向。
const SUPPORT_NORMAL_COS: f64 = 0.99;
/// 连续碰撞的保守安全系数：单个连续子步内，任一点的最大位移不超过它与障碍物
/// 最小厚度之和的 5%。这样离散端点检测不可能跨过障碍物，同时把首次接触时的
/// 最大重叠限制在较浅范围内。
const CCD_SAFETY_FACTOR: f64 = 0.05;
/// 一次固定步进内允许的最多连续子步数。极高速情况下只推进已保证安全的时长
/// （时间膨胀），不会退回一个可能穿透的整步。常规速度下只会走 1 个子步。
const MAX_CCD_SUBSTEPS: usize = 256;
/// 轨迹样本中每个刚体的 f32 个数：位置 3 + 四元数 4 + 线速度 3 + 角速度 3。
const TRACE_BODY_STRIDE: usize = 13;

#[derive(Clone, Copy, Debug)]
struct Aabb {
    min: Vec3,
    max: Vec3,
}

#[derive(Clone, Copy, Debug)]
enum LocalShape {
    Box { half: Vec3 },
    Sphere { radius: f64 },
}

#[derive(Clone, Debug)]
struct LocalPart {
    center: Vec3,
    shape: LocalShape,
}

#[derive(Clone, Debug)]
enum Collider {
    Obb(Vec3),
    Sphere(f64),
    Compound(Vec<LocalPart>),
    Hull(Hull),
}

#[derive(Clone, Debug)]
enum WorldShape {
    Obb(Obb),
    Sphere { center: Vec3, radius: f64 },
    Hull(Arc<WorldHull>),
}

impl WorldShape {
    fn aabb(&self) -> (Vec3, Vec3) {
        match self {
            WorldShape::Obb(obb) => obb.aabb(),
            WorldShape::Sphere { center, radius } => {
                let extent = Vec3::new(*radius, *radius, *radius);
                (*center - extent, *center + extent)
            }
            WorldShape::Hull(hull) => hull.aabb(),
        }
    }
}

#[derive(Clone, Debug)]
struct WorldPart {
    shape: WorldShape,
    min: Vec3,
    max: Vec3,
}

#[derive(Clone, Debug)]
struct Body {
    position: Vec3,
    rotation: Quat,
    half: Vec3,
    linear_velocity: Vec3,
    angular_velocity: Vec3,
    mass: f64,
    restitution: f64,
    friction: f64,
    sleep_time: f64,
    asleep: bool,
    inverse_mass: f64,
    inertia_local: Mat3,
    inverse_inertia_local: Mat3,
    axes: [Vec3; 3],
    collider: Collider,
    is_static: bool,
    collider_offset: f32,
    collider_count: f32,
}

fn box_inertia(mass: f64, half: Vec3) -> Vec3 {
    Vec3::new(
        mass * (half.y * half.y + half.z * half.z) / 3.0,
        mass * (half.x * half.x + half.z * half.z) / 3.0,
        mass * (half.x * half.x + half.y * half.y) / 3.0,
    )
}

fn part_volume(part: &LocalPart) -> f64 {
    match part.shape {
        LocalShape::Box { half } => 8.0 * half.x * half.y * half.z,
        LocalShape::Sphere { radius } => (4.0 / 3.0) * std::f64::consts::PI * radius * radius * radius,
    }
}

/// 复合碰撞体的局部惯量张量：各部件自身惯量 + 完整平行轴项
/// `m * ((|d|²) I - d dᵀ)`，因此偏心质量分布会得到非零惯量积。
fn compound_inertia(mass: f64, boxes: &[LocalPart], fallback_half: Vec3) -> Mat3 {
    let total_volume: f64 = boxes.iter().map(part_volume).sum();
    if total_volume <= 1.0e-12 || !total_volume.is_finite() {
        return Mat3::from_diagonal(box_inertia(mass, fallback_half));
    }
    let density = mass / total_volume;
    let mut inertia = Mat3::ZERO;
    for b in boxes {
        let volume = part_volume(b);
        let part_mass = density * volume;
        let local = match b.shape {
            LocalShape::Box { half } => Vec3::new(
                part_mass * (half.y * half.y + half.z * half.z) / 3.0,
                part_mass * (half.x * half.x + half.z * half.z) / 3.0,
                part_mass * (half.x * half.x + half.y * half.y) / 3.0,
            ),
            LocalShape::Sphere { radius } => {
                let i = 0.4 * part_mass * radius * radius;
                Vec3::new(i, i, i)
            }
        };
        inertia = inertia.add(Mat3::from_diagonal(local));
        // 平行轴定理的张量形式，保留惯量积（≈ -m·dx·dy 等）。
        let d = b.center;
        let parallel = Mat3::IDENTITY
            .scale(d.length_sq())
            .sub(Mat3::from_outer_product(d));
        inertia = inertia.add(parallel.scale(part_mass));
    }
    inertia
}

/// 凸包（均匀密度实体）绕局部原点（质心）的惯量张量。
///
/// 用有向四面体积分：对每个面扇形三角化 `(p0, pi, pi+1)`，把原点作为第 4 个顶点，
/// 累加带符号体积 `V_tet = a·(b×c)/6` 与二阶矩
/// `V_tet/20 * (aaᵀ + bbᵀ + ccᵀ + (a+b+c)(a+b+c)ᵀ)`；单位密度惯量为
/// `trace(Cov)·E - Cov`，再乘 `density = mass / V`。体积异常时回退包围盒对角惯量。
fn hull_inertia(hull: &Hull, mass: f64, fallback_half: Vec3) -> Mat3 {
    let fallback = || Mat3::from_diagonal(box_inertia(mass, fallback_half));
    let mut signed_volume = 0.0_f64;
    let mut covariance = Mat3::ZERO;
    for face in &hull.faces {
        if face.indices.len() < 3 {
            continue;
        }
        let a = hull.vertices[face.indices[0]];
        for k in 1..(face.indices.len() - 1) {
            let b = hull.vertices[face.indices[k]];
            let c = hull.vertices[face.indices[k + 1]];
            let tetra_volume = a.dot(b.cross(c)) / 6.0;
            signed_volume += tetra_volume;
            let sum = a + b + c;
            let second_moment = Mat3::from_outer_product(a)
                .add(Mat3::from_outer_product(b))
                .add(Mat3::from_outer_product(c))
                .add(Mat3::from_outer_product(sum))
                .scale(tetra_volume / 20.0);
            covariance = covariance.add(second_moment);
        }
    }
    if !signed_volume.is_finite() || signed_volume <= 1.0e-12 || !covariance.is_finite() {
        return fallback();
    }
    let unit_inertia = Mat3::IDENTITY
        .scale(covariance.trace())
        .sub(covariance);
    let inertia = unit_inertia.scale(mass / signed_volume);
    if inertia.is_finite() {
        inertia
    } else {
        fallback()
    }
}

impl Body {
    fn new(
        position: Vec3,
        rotation: Quat,
        half: Vec3,
        linear_velocity: Vec3,
        angular_velocity: Vec3,
        mass: f64,
        restitution: f64,
        friction: f64,
        sleep_time: f64,
        asleep: bool,
        is_static: bool,
        collider: Collider,
        collider_offset: f32,
        collider_count: f32,
    ) -> Self {
        let inertia_local = match &collider {
            Collider::Obb(collider_half) => Mat3::from_diagonal(box_inertia(mass, *collider_half)),
            Collider::Sphere(radius) => {
                let value = 0.4 * mass * radius * radius;
                Mat3::from_diagonal(Vec3::new(value, value, value))
            }
            Collider::Compound(boxes) => compound_inertia(mass, boxes, half),
            Collider::Hull(hull) => hull_inertia(hull, mass, half),
        };
        let inverse_inertia_local = if is_static {
            Mat3::ZERO
        } else {
            inertia_local.inverse()
        };
        let asleep = if is_static { false } else { asleep };
        let moving_velocity = !asleep && !is_static;
        let axes = rotation.axes();
        Self {
            position,
            rotation,
            half,
            linear_velocity: if moving_velocity { linear_velocity } else { Vec3::ZERO },
            angular_velocity: if moving_velocity { angular_velocity } else { Vec3::ZERO },
            mass,
            restitution,
            friction,
            sleep_time: if is_static { 0.0 } else { sleep_time },
            asleep,
            inverse_mass: if is_static { 0.0 } else { 1.0 / mass },
            inertia_local,
            inverse_inertia_local,
            axes,
            collider,
            is_static,
            collider_offset,
            collider_count,
        }
    }

    fn refresh_axes(&mut self) {
        self.axes = self.rotation.axes();
    }

    fn bounding_obb(&self) -> Obb {
        Obb::new(self.position, self.axes, self.half)
    }

    /// 世界系碰撞部件（每个部件附 AABB 供部件级宽相）。
    fn world_parts(&self) -> Vec<WorldPart> {
        let mut parts = Vec::new();
        match &self.collider {
            Collider::Obb(half) => {
                parts.push(world_part(WorldShape::Obb(Obb::new(self.position, self.axes, *half))));
            }
            Collider::Sphere(radius) => {
                parts.push(world_part(WorldShape::Sphere { center: self.position, radius: *radius }));
            }
            Collider::Compound(boxes) => {
                for local in boxes {
                    let center = self.position
                        + self.axes[0] * local.center.x
                        + self.axes[1] * local.center.y
                        + self.axes[2] * local.center.z;
                    let shape = match local.shape {
                        LocalShape::Box { half } => WorldShape::Obb(Obb::new(center, self.axes, half)),
                        LocalShape::Sphere { radius } => WorldShape::Sphere { center, radius },
                    };
                    parts.push(world_part(shape));
                }
            }
            Collider::Hull(hull) => {
                let world = hull.to_world(self.position, self.axes);
                parts.push(world_part(WorldShape::Hull(Arc::new(world))));
            }
        }
        parts
    }

    /// 世界系张量作用：`R · M_local · Rᵀ · v`。`axes` 是旋转矩阵的三列，
    /// 先点乘各轴得到局部坐标，乘 `M_local`，再按轴组合回世界系。
    fn transform_world(&self, matrix_local: Mat3, v: Vec3) -> Vec3 {
        let local = Vec3::new(
            self.axes[0].dot(v),
            self.axes[1].dot(v),
            self.axes[2].dot(v),
        );
        let result = matrix_local.mul_vec(local);
        self.axes[0] * result.x + self.axes[1] * result.y + self.axes[2] * result.z
    }

    fn inertia_world_apply(&self, v: Vec3) -> Vec3 {
        self.transform_world(self.inertia_local, v)
    }

    fn inverse_inertia_world_apply(&self, v: Vec3) -> Vec3 {
        self.transform_world(self.inverse_inertia_local, v)
    }

    fn velocity_at(&self, r: Vec3) -> Vec3 {
        self.linear_velocity + self.angular_velocity.cross(r)
    }

    fn apply_impulse(&mut self, impulse: Vec3, r: Vec3) {
        self.linear_velocity += impulse * self.inverse_mass;
        self.angular_velocity += self.inverse_inertia_world_apply(r.cross(impulse));
    }

    fn angular_effective_mass(&self, r: Vec3, direction: Vec3) -> f64 {
        let angular = self
            .inverse_inertia_world_apply(r.cross(direction))
            .cross(r)
            .dot(direction);
        self.inverse_mass + angular
    }
}

fn world_part(shape: WorldShape) -> WorldPart {
    let (min, max) = shape.aabb();
    WorldPart { shape, min, max }
}

/// 球–球碰撞。法线从 a 指向 b，接触点在 a 的表面上。
fn collide_sphere_sphere(a_center: Vec3, a_radius: f64, b_center: Vec3, b_radius: f64) -> Option<Manifold> {
    let delta = b_center - a_center;
    let dist_sq = delta.length_sq();
    let distance = dist_sq.sqrt();
    let penetration = a_radius + b_radius - distance;
    if penetration < -SHAPE_TOLERANCE {
        return None;
    }
    let normal = if distance > 1.0e-12 { delta / distance } else { Vec3::UNIT_X };
    Some(Manifold {
        normal,
        contacts: vec![Contact {
            point: a_center + normal * a_radius,
            penetration: penetration.max(0.0),
        }],
    })
}

/// 球–OBB 碰撞。法线从球指向 OBB；球心在盒内时按最近面推出。
fn collide_sphere_obb(sphere_center: Vec3, radius: f64, obb: &Obb) -> Option<Manifold> {
    let delta = sphere_center - obb.center;
    let local = Vec3::new(
        obb.axes[0].dot(delta),
        obb.axes[1].dot(delta),
        obb.axes[2].dot(delta),
    );
    let clamped = Vec3::new(
        local.x.clamp(-obb.half.x, obb.half.x),
        local.y.clamp(-obb.half.y, obb.half.y),
        local.z.clamp(-obb.half.z, obb.half.z),
    );
    let diff = local - clamped;
    let dist_sq = diff.length_sq();
    if dist_sq > 1.0e-18 {
        let distance = dist_sq.sqrt();
        let penetration = radius - distance;
        if penetration < -SHAPE_TOLERANCE {
            return None;
        }
        let closest = obb.center
            + obb.axes[0] * clamped.x
            + obb.axes[1] * clamped.y
            + obb.axes[2] * clamped.z;
        let normal = (closest - sphere_center) / distance;
        return Some(Manifold {
            normal,
            contacts: vec![Contact { point: closest, penetration: penetration.max(0.0) }],
        });
    }
    // 球心在盒内/恰在表面：选穿透最浅的面，把球从该面向外推出。
    let mut axis_index = 0usize;
    let mut best_depth = f64::INFINITY;
    for i in 0..3 {
        let depth = obb.half[i] - local[i].abs();
        if depth < best_depth {
            best_depth = depth;
            axis_index = i;
        }
    }
    let sign = if local[axis_index] >= 0.0 { 1.0 } else { -1.0 };
    let normal = -obb.axes[axis_index] * sign; // sphere → OBB
    let mut face_local = local;
    face_local[axis_index] = sign * obb.half[axis_index];
    let contact_point = obb.center
        + obb.axes[0] * face_local.x
        + obb.axes[1] * face_local.y
        + obb.axes[2] * face_local.z;
    Some(Manifold {
        normal,
        contacts: vec![Contact { point: contact_point, penetration: (radius + best_depth).max(0.0) }],
    })
}

/// 世界系形状两两碰撞，返回的 `normal` 从 `a` 指向 `b`。
fn collide_world_shapes(a: &WorldShape, b: &WorldShape) -> Option<Manifold> {
    match (a, b) {
        (WorldShape::Obb(a), WorldShape::Obb(b)) => collide_obb(a, b),
        (WorldShape::Obb(obb), WorldShape::Sphere { center, radius }) => {
            let mut manifold = collide_sphere_obb(*center, *radius, obb)?;
            manifold.normal = -manifold.normal; // sphere→OBB 翻转为 OBB→sphere
            Some(manifold)
        }
        (WorldShape::Sphere { center, radius }, WorldShape::Obb(obb)) => {
            collide_sphere_obb(*center, *radius, obb)
        }
        (
            WorldShape::Sphere { center: ac, radius: ar },
            WorldShape::Sphere { center: bc, radius: br },
        ) => collide_sphere_sphere(*ac, *ar, *bc, *br),
        (WorldShape::Hull(hull), WorldShape::Obb(obb)) => collide_hull_obb(hull, obb),
        (WorldShape::Obb(obb), WorldShape::Hull(hull)) => {
            let mut manifold = collide_hull_obb(hull, obb)?; // hull→OBB
            manifold.normal = -manifold.normal; // OBB→hull
            Some(manifold)
        }
        (WorldShape::Hull(hull), WorldShape::Sphere { center, radius }) => {
            collide_hull_sphere(hull, *center, *radius)
        }
        (WorldShape::Sphere { center, radius }, WorldShape::Hull(hull)) => {
            let mut manifold = collide_hull_sphere(hull, *center, *radius)?; // hull→sphere
            manifold.normal = -manifold.normal; // sphere→hull
            Some(manifold)
        }
        (WorldShape::Hull(a), WorldShape::Hull(b)) => collide_hull_hull(a, b),
    }
}

#[derive(Clone, Copy, Debug)]
struct StepParams {
    acceleration: Vec3,
    dt: f64,
    linear_damping: f64,
    angular_damping: f64,
    world_friction: f64,
    world_restitution: f64,
}

#[derive(Clone, Debug)]
struct ContactConstraint {
    point: Vec3,
    penetration: f64,
    normal_impulse: f64,
    /// 已施加的二维切向冲量（世界系矢量，位于接触切平面内），用于累计并按 μ·Fn 钳制。
    tangent_impulse: Vec3,
    target_bounce: f64,
}

#[derive(Clone, Debug)]
struct PairConstraint {
    a: usize, // WORLD 或刚体下标
    b: usize, // 刚体下标
    normal: Vec3, // 从 a 指向 b
    restitution: f64,
    friction: f64,
    contacts: Vec<ContactConstraint>,
}

struct PositionCorrection {
    a: usize,
    b: usize,
    normal: Vec3,
    depth: f64,
}

fn make_contact_constraints(contacts: Vec<Contact>) -> Vec<ContactConstraint> {
    contacts
        .into_iter()
        .map(|contact| ContactConstraint {
            point: contact.point,
            penetration: contact.penetration,
            normal_impulse: 0.0,
            tangent_impulse: Vec3::ZERO,
            target_bounce: 0.0,
        })
        .collect()
}

/// 碰撞体在任意方向上宽度的下界：OBB 为最短半轴的两倍；解析球为直径；
/// 复合体所有部件都是其子集，所以并集宽度至少是“各部件最短宽度”的最大值；
/// 凸多面体的最小宽度沿某个面法线取得，取各面法线方向投影宽度的最小值（保守下界）。
fn ccd_width_lower_bound(body: &Body) -> f64 {
    match &body.collider {
        Collider::Obb(half) => 2.0 * half.x.min(half.y).min(half.z).max(0.0),
        Collider::Sphere(radius) => 2.0 * radius.max(0.0),
        Collider::Compound(boxes) => {
            let mut widest_min_width = 0.0_f64;
            for part in boxes {
                let width = match part.shape {
                    LocalShape::Box { half } => 2.0 * half.x.min(half.y).min(half.z).max(0.0),
                    LocalShape::Sphere { radius } => 2.0 * radius.max(0.0),
                };
                widest_min_width = widest_min_width.max(width);
            }
            widest_min_width
        }
        Collider::Hull(hull) => {
            // 任意方向宽度都不小于以刚体原点为球心、内切于凸包的球直径。
            // 凸多面体的最小宽度是差体 K−K 的内切半径，并不一定沿某个面法线；
            // 逐面法线取最小会高估最小宽度（例如扁双锥）。取各面平面到原点距离
            // 的最小值的两倍：它是所有方向宽度的保守下界（原点为质心，通常在体内）。
            let mut nearest_face = f64::INFINITY;
            for face in &hull.faces {
                // 外法线 n、面上一点 p：平面 n·x = n·p；原点到平面的距离为 n·p
                // （原点在凸包内时为正；若为负会被夹到 0，仍是保守下界）。
                nearest_face = nearest_face.min(face.normal.dot(face.point));
            }
            if nearest_face.is_finite() {
                2.0 * nearest_face.max(0.0)
            } else {
                0.0
            }
        }
    }
}

/// 碰撞体上任意一点到质心的最大距离上界，用于转动扫掠速度（凸包顶点即极值点）。
fn ccd_sweep_radius(body: &Body) -> f64 {
    match &body.collider {
        Collider::Obb(half) => {
            (half.x * half.x + half.y * half.y + half.z * half.z).sqrt().max(0.0)
        }
        Collider::Sphere(radius) => radius.max(0.0),
        Collider::Compound(boxes) => boxes
            .iter()
            .map(|part| {
                let local = match part.shape {
                    LocalShape::Box { half } => half.length(),
                    LocalShape::Sphere { radius } => radius.max(0.0),
                };
                part.center.length() + local
            })
            .fold(0.0_f64, f64::max),
        Collider::Hull(hull) => hull
            .vertices
            .iter()
            .map(|vertex| vertex.length())
            .fold(0.0_f64, f64::max),
    }
}

/// 当前角速度与陀螺角加速度给出的转动速率上界（rad/s）。
/// 用剩余时间外推角加速度，宁可偏保守；接触冲量会在下一个连续子步前重新计入。
fn ccd_angular_rate(body: &Body, span: f64) -> f64 {
    let omega = body.angular_velocity;
    let speed = omega.length();
    if speed <= 1.0e-12 {
        return 0.0;
    }
    let angular_momentum = body.inertia_world_apply(omega);
    let gyro_acceleration = body
        .inverse_inertia_world_apply(-omega.cross(angular_momentum))
        .length();
    speed + gyro_acceleration * span * 1.5
}

fn ccd_motion_limit(rate: f64, combined_width: f64) -> f64 {
    if rate <= 1.0e-12 {
        f64::INFINITY
    } else {
        CCD_SAFETY_FACTOR * combined_width.max(0.0) / rate
    }
}

/// 与刚体扫掠 AABB 相交的世界盒中，最小的任一轴厚度。没有相交则返回 None。
fn ccd_world_hazard_width(
    body_aabb: (Vec3, Vec3),
    world_boxes: &[Aabb],
    travel: f64,
) -> Option<f64> {
    let extent = Vec3::new(travel, travel, travel);
    let min = body_aabb.0 - extent;
    let max = body_aabb.1 + extent;
    let mut min_width: Option<f64> = None;
    for world in world_boxes {
        if !aabb_overlap(min, max, world.min, world.max) {
            continue;
        }
        let width = (world.max.x - world.min.x)
            .min(world.max.y - world.min.y)
            .min(world.max.z - world.min.z);
        if width > 0.0 {
            min_width = Some(min_width.map_or(width, |current| current.min(width)));
        }
    }
    min_width
}

/// 计算下一连续子步的安全时长上界。
///
/// 线速度、角速度带来的点位移、扫掠半径、重力/陀螺外推以及世界盒的最小厚度
/// 共同决定：在安全时长内任一点的位移不超过 CCD_SAFETY_FACTOR × 相关最小厚度之和。
/// 只有当扫掠 AABB 确实接近世界盒或其他刚体时，才对该方向施加限制，
/// 让远处的快速物体仍可一次走完。
fn ccd_safe_dt(
    bodies: &[Body],
    widths: &[f64],
    radii: &[f64],
    world_boxes: &[Aabb],
    params: &StepParams,
    remaining: f64,
) -> f64 {
    let n = bodies.len();
    if n == 0 || remaining <= 0.0 {
        return remaining.max(0.0);
    }
    let aabbs: Vec<(Vec3, Vec3)> = bodies.iter().map(|body| body.bounding_obb().aabb()).collect();
    let spin_rates: Vec<f64> = (0..n)
        .map(|i| ccd_angular_rate(&bodies[i], remaining) * radii[i])
        .collect();
    let accel_span = params.acceleration.length() * remaining;
    let mut limit = remaining;

    for i in 0..n {
        let body = &bodies[i];
        if body.is_static || body.asleep {
            continue;
        }
        let rate = body.linear_velocity.length() + accel_span + spin_rates[i];
        let travel = rate * remaining;
        if let Some(world_width) = ccd_world_hazard_width(aabbs[i], world_boxes, travel) {
            limit = limit.min(ccd_motion_limit(rate, widths[i] + world_width));
        }
    }

    for i in 0..n {
        let i_active = !bodies[i].is_static && !bodies[i].asleep;
        for j in (i + 1)..n {
            let j_active = !bodies[j].is_static && !bodies[j].asleep;
            if !i_active && !j_active {
                continue;
            }
            let relative_linear =
                (bodies[i].linear_velocity - bodies[j].linear_velocity).length();
            let relative_accel = if i_active && j_active { 0.0 } else { accel_span };
            let rate = relative_linear + relative_accel + spin_rates[i] + spin_rates[j];
            let relative_travel = rate * remaining;
            let extent = Vec3::new(relative_travel, relative_travel, relative_travel);
            if !aabb_overlap(aabbs[i].0 - extent, aabbs[i].1 + extent, aabbs[j].0, aabbs[j].1) {
                continue;
            }
            limit = limit.min(ccd_motion_limit(rate, widths[i] + widths[j]));
        }
    }
    limit.clamp(0.0, remaining)
}

/// 轨迹采样观察者：`step_bodies` 在任何子步之前的初始时刻以及每个 CCD 子步结束后
/// 调用 `on_sample`。非采集路径使用 [`NoTrace`]；它的空实现会被内联消除，因此
/// 不采集时不会产生任何额外开销，也不会改变物理行为。
trait StepObserver {
    fn on_sample(&mut self, bodies: &[Body], advanced: f64);
}

/// 不采集轨迹时的零大小观察者。
struct NoTrace;

impl StepObserver for NoTrace {
    #[inline(always)]
    fn on_sample(&mut self, _bodies: &[Body], _advanced: f64) {}
}

/// 轨迹写入器：直接编码进调用方提供的 f32 缓冲（不额外分配）。
///
/// 布局：`out[0] = sample_count`，随后每个样本 `1 + 13 * body_count` 个 f32
/// （时间分数 + 每刚体 位置3/四元数4/线速度3/角速度3）。容量不足以容纳下一个
/// 样本时只标记无效、停止写入；物理步进继续，最终由 `finish` 把 header 写成 0。
struct TraceWriter<'a> {
    out: &'a mut [f32],
    body_count: usize,
    sample_count: usize,
    valid: bool,
    dt: f64,
}

impl<'a> TraceWriter<'a> {
    fn new(out: &'a mut [f32], body_count: usize, dt: f64) -> Self {
        Self {
            out,
            body_count,
            sample_count: 0,
            valid: true,
            dt,
        }
    }

    /// 写入（若有效）样本数 header；返回有效样本数（容量不足时 header=0、返回 0）。
    fn finish(self) -> usize {
        if self.valid && self.sample_count > 0 && !self.out.is_empty() {
            self.out[0] = self.sample_count as f32;
            self.sample_count
        } else {
            if !self.out.is_empty() {
                self.out[0] = 0.0;
            }
            0
        }
    }
}

impl StepObserver for TraceWriter<'_> {
    fn on_sample(&mut self, bodies: &[Body], advanced: f64) {
        if !self.valid {
            return;
        }
        debug_assert_eq!(bodies.len(), self.body_count);
        let stride = 1 + TRACE_BODY_STRIDE * self.body_count;
        let start = 1 + self.sample_count * stride;
        if start + stride > self.out.len() {
            self.valid = false; // 容量不足：header 最终写 0，不报错
            return;
        }
        let time_fraction = if self.dt > 0.0 {
            advanced / self.dt
        } else {
            0.0
        };
        self.out[start] = time_fraction as f32;
        let mut cursor = start + 1;
        for body in bodies {
            let values = [
                body.position.x,
                body.position.y,
                body.position.z,
                body.rotation.x,
                body.rotation.y,
                body.rotation.z,
                body.rotation.w,
                body.linear_velocity.x,
                body.linear_velocity.y,
                body.linear_velocity.z,
                body.angular_velocity.x,
                body.angular_velocity.y,
                body.angular_velocity.z,
            ];
            for value in values {
                self.out[cursor] = value as f32;
                cursor += 1;
            }
        }
        self.sample_count += 1;
    }
}

/// 带可选轨迹观察者的纯刚体步进（不含 FFI 编解码），带保守推进式连续碰撞检测。
///
/// * 返回本次实际推进的时长（正常等于 `params.dt`；`MAX_CCD_SUBSTEPS` 预算耗尽或
///   安全步长退化时小于它，即时间膨胀）；
/// * `observer` 先在时间 0 收到初始状态样本，之后每个 CCD 子步结束时收到一次；
///   非采集调用方传 `&mut NoTrace`，空实现内联后不产生任何额外开销。
fn step_bodies<O: StepObserver>(
    bodies: &mut [Body],
    world_boxes: &[Aabb],
    params: &StepParams,
    observer: &mut O,
) -> f64 {
    // 样本 0：任何 CCD 子步之前的初始状态（时间 0）。
    observer.on_sample(bodies, 0.0);
    if bodies.is_empty() || params.dt <= 0.0 {
        return 0.0;
    }
    // 世界方块逐个给出时会在接缝处产生独立的 OBB；轴对齐静态盒刚体（固定平台）也有
    // 同样的逐盒 SAT 问题。把二者按材质分组后做“分层并集合并”：先按 Y 边界分层，
    // 每层投影到 XZ 合并矩形，再沿 Y 合并同底面层，消除共面顶面（含不同厚度方块）与
    // 相邻静态盒的接缝。吸收进世界几何的静态盒刚体不再参与 body-body 碰撞。
    let (solids, absorbed) = build_step_solids(bodies, world_boxes, params);
    let solid_aabbs: Vec<Aabb> = solids.iter().map(|solid| solid.aabb).collect();
    let widths: Vec<f64> = bodies.iter().map(ccd_width_lower_bound).collect();
    let radii: Vec<f64> = bodies.iter().map(ccd_sweep_radius).collect();
    let mut remaining = params.dt;
    let mut substeps = 0usize;
    let mut advanced = 0.0_f64;
    while remaining > 1.0e-12 && substeps < MAX_CCD_SUBSTEPS {
        let safe_dt = ccd_safe_dt(bodies, &widths, &radii, &solid_aabbs, params, remaining);
        let dt = remaining.min(safe_dt);
        if dt <= 1.0e-12 {
            break;
        }
        let sub_params = StepParams { dt, ..*params };
        step_bodies_once(bodies, &solids, &absorbed, &sub_params);
        // 注意：物理推进仍用 `remaining -= dt`；`advanced` 只用于轨迹时间分数，
        // 不参与任何步长/位置计算，因此不影响与旧路径的逐位一致性。
        remaining -= dt;
        substeps += 1;
        advanced += dt;
        observer.on_sample(bodies, advanced);
    }
    // 如果预算耗尽仍有剩余，选择不推进剩余时间（时间膨胀），而不是冒险用一个可能
    // 穿透的整步补完。常规速度永远不会走到这里。
    advanced
}

/// 邻接容差：世界盒相邻面差 ≤ 1e-7 m 视为相接（f32 世界坐标/形状偏移的舍入余量）。
const MERGE_EPS: f64 = 1.0e-7;

/// 参与世界碰撞的来源盒：世界方块盒（使用全局世界材质）或被吸收的轴对齐静态盒刚体
/// （保留其自身恢复系数/摩擦）。几何合并**不按材质分组**：材质只在接触点处按来源盒
/// 解析，因此相邻但材质不同的平台也能合并消除接缝伪影，同时各自保留正确的摩擦/回弹。
#[derive(Clone, Copy, Debug)]
struct MaterialBox {
    aabb: Aabb,
    restitution: f64,
    friction: f64,
}

/// 合并后的世界碰撞盒，附带与之重叠的原始来源盒（供接触点材质解析）。
#[derive(Clone, Debug)]
struct SolidBox {
    aabb: Aabb,
    sources: Vec<MaterialBox>,
}

fn point_aabb_distance_sq(aabb: &Aabb, point: Vec3) -> f64 {
    let dx = (aabb.min.x - point.x).max(point.x - aabb.max.x).max(0.0);
    let dy = (aabb.min.y - point.y).max(point.y - aabb.max.y).max(0.0);
    let dz = (aabb.min.z - point.z).max(point.z - aabb.max.z).max(0.0);
    dx * dx + dy * dy + dz * dz
}

impl SolidBox {
    /// 接触点处的世界材质 `(restitution, friction)`：优先取包含该点的来源盒（容差
    /// 1 µm），多个来源重叠或接触点落在来源接缝上时按确定性排序取第一个；不在任何
    /// 来源内时取点到盒距离最近的来源。
    fn material_at(&self, point: Vec3) -> (f64, f64) {
        const EPS: f64 = 1.0e-6;
        let mut nearest: Option<(f64, f64, f64)> = None;
        for source in &self.sources {
            let b = &source.aabb;
            if point.x >= b.min.x - EPS
                && point.x <= b.max.x + EPS
                && point.y >= b.min.y - EPS
                && point.y <= b.max.y + EPS
                && point.z >= b.min.z - EPS
                && point.z <= b.max.z + EPS
            {
                return (source.restitution, source.friction);
            }
            let distance_sq = point_aabb_distance_sq(b, point);
            let replace = match nearest {
                None => true,
                Some((best, _, _)) => distance_sq < best,
            };
            if replace {
                nearest = Some((distance_sq, source.restitution, source.friction));
            }
        }
        nearest
            .map(|(_, restitution, friction)| (restitution, friction))
            .unwrap_or((0.0, 0.0))
    }
}

/// 构造本步的世界碰撞几何：世界方块盒 + 可表示为轴对齐盒的静态刚体部件，统一做分层
/// 并集合并（不按材质分组），并为每个合并盒记录与之重叠的来源盒用于接触点材质解析；
/// 返回 (solids, absorbed)，absorbed[i] 为 true 的静态刚体已并入 solids，不再参与
/// body-body 碰撞。
fn build_step_solids(
    bodies: &[Body],
    world_boxes: &[Aabb],
    params: &StepParams,
) -> (Vec<SolidBox>, Vec<bool>) {
    let mut absorbed = vec![false; bodies.len()];
    let mut sources: Vec<MaterialBox> = world_boxes
        .iter()
        .map(|aabb| MaterialBox {
            aabb: *aabb,
            restitution: params.world_restitution,
            friction: params.world_friction,
        })
        .collect();
    for (index, body) in bodies.iter().enumerate() {
        if !body.is_static {
            continue;
        }
        let Some(parts) = axis_aligned_static_box_parts(body) else {
            continue;
        };
        absorbed[index] = true;
        for aabb in parts {
            sources.push(MaterialBox {
                aabb,
                restitution: body.restitution,
                friction: body.friction,
            });
        }
    }
    if sources.is_empty() {
        return (Vec::new(), absorbed);
    }
    // 来源排序决定重叠/接缝处的材质优先级，并保证跨进程确定性。
    sources.sort_by(|a, b| {
        a.aabb.min.x.total_cmp(&b.aabb.min.x)
            .then_with(|| a.aabb.min.y.total_cmp(&b.aabb.min.y))
            .then_with(|| a.aabb.min.z.total_cmp(&b.aabb.min.z))
            .then_with(|| a.aabb.max.x.total_cmp(&b.aabb.max.x))
            .then_with(|| a.aabb.max.y.total_cmp(&b.aabb.max.y))
            .then_with(|| a.aabb.max.z.total_cmp(&b.aabb.max.z))
            .then_with(|| a.restitution.total_cmp(&b.restitution))
            .then_with(|| a.friction.total_cmp(&b.friction))
    });
    let aabbs: Vec<Aabb> = sources.iter().map(|source| source.aabb).collect();
    let mut solids: Vec<SolidBox> = Vec::new();
    for aabb in merge_world_boxes(&aabbs) {
        let mut contributors: Vec<MaterialBox> = sources
            .iter()
            .filter(|source| aabb_overlap(source.aabb.min, source.aabb.max, aabb.min, aabb.max))
            .copied()
            .collect();
        if contributors.is_empty() {
            // 理论上不会发生（合并盒并集覆盖全部来源）；保守地取中心最近的来源材质。
            let center = (aabb.min + aabb.max) * 0.5;
            if let Some(nearest) = sources.iter().min_by(|a, b| {
                point_aabb_distance_sq(&a.aabb, center)
                    .total_cmp(&point_aabb_distance_sq(&b.aabb, center))
            }) {
                contributors.push(*nearest);
            }
        }
        solids.push(SolidBox { aabb, sources: contributors });
    }
    solids.sort_by(|a, b| {
        a.aabb.min.x.total_cmp(&b.aabb.min.x)
            .then_with(|| a.aabb.min.y.total_cmp(&b.aabb.min.y))
            .then_with(|| a.aabb.min.z.total_cmp(&b.aabb.min.z))
            .then_with(|| a.aabb.max.x.total_cmp(&b.aabb.max.x))
            .then_with(|| a.aabb.max.y.total_cmp(&b.aabb.max.y))
            .then_with(|| a.aabb.max.z.total_cmp(&b.aabb.max.z))
    });
    (solids, absorbed)
}

/// 若静态刚体的全部碰撞部件都是轴对齐 OBB（世界轴方向），返回其世界 AABB 列表，可
/// 并入世界几何；含球/凸包/斜置 OBB 的静态体返回 None，继续走 body-body 精确碰撞。
fn axis_aligned_static_box_parts(body: &Body) -> Option<Vec<Aabb>> {
    if !body.is_static {
        return None;
    }
    let parts = body.world_parts();
    if parts.is_empty() {
        return None;
    }
    let mut boxes = Vec::with_capacity(parts.len());
    for part in &parts {
        match &part.shape {
            WorldShape::Obb(obb) => {
                if !obb_is_axis_aligned(obb) {
                    return None;
                }
                boxes.push(Aabb { min: part.min, max: part.max });
            }
            _ => return None,
        }
    }
    Some(boxes)
}

fn obb_is_axis_aligned(obb: &Obb) -> bool {
    const EPS: f64 = 1.0e-9;
    for axis in obb.axes {
        let ax = axis.x.abs();
        let ay = axis.y.abs();
        let az = axis.z.abs();
        let aligned = (ax > 1.0 - EPS && ay < EPS && az < EPS)
            || (ay > 1.0 - EPS && ax < EPS && az < EPS)
            || (az > 1.0 - EPS && ax < EPS && ay < EPS);
        if !aligned {
            return false;
        }
    }
    true
}

/// 合并世界盒/静态盒，消除接缝处的逐块 SAT 伪影。实现为沿 Y 轴的**分层并集合并**：
/// 1. 收集所有 Y 边界，把区间划成若干水平层；
/// 2. 对每一层，取完整覆盖该层的盒，投影成 XZ 矩形，先沿 X、再沿 Z 合并相同另一轴
///    范围的相邻/重叠矩形（共面顶面但厚度不同的整块+上半砖因此会在公共顶层合并）；
/// 3. 生成各层盒后沿 Y 合并底面相同的相邻层；最后全坐标排序保证确定性。
/// 合并只做区间并集扩展：仅当另外两轴区间按位一致且本轴相邻（≤1e-7 m）或重叠时合并；
/// 不填补超过容差的间隙，也不改变几何并集（容差内的微缝会被桥接）。
fn merge_world_boxes(world_boxes: &[Aabb]) -> Vec<Aabb> {
    if world_boxes.len() <= 1 {
        return world_boxes.to_vec();
    }
    let boxes: Vec<[f64; 6]> = world_boxes
        .iter()
        .map(|b| [b.min.x, b.min.y, b.min.z, b.max.x, b.max.y, b.max.z])
        .collect();
    let mut ys: Vec<f64> = Vec::with_capacity(boxes.len() * 2);
    for b in &boxes {
        ys.push(b[1]);
        ys.push(b[4]);
    }
    ys.sort_by(|a, b| a.total_cmp(b));
    ys.dedup_by(|a, b| a.total_cmp(b) == std::cmp::Ordering::Equal);
    let mut layer_boxes: Vec<[f64; 6]> = Vec::new();
    for layer in ys.windows(2) {
        let (y0, y1) = (layer[0], layer[1]);
        if y1 - y0 <= 1.0e-12 {
            continue;
        }
        let mut rects: Vec<[f64; 4]> = Vec::new();
        for b in &boxes {
            if b[1] <= y0 && b[4] >= y1 {
                rects.push([b[0], b[2], b[3], b[5]]);
            }
        }
        if rects.is_empty() {
            continue;
        }
        let rects = merge_rects_along_axis(rects, 0);
        let rects = merge_rects_along_axis(rects, 2);
        for r in rects {
            layer_boxes.push([r[0], y0, r[1], r[2], y1, r[3]]);
        }
    }
    merge_boxes_along_axis(layer_boxes, 1)
        .into_iter()
        .map(|b| Aabb {
            min: Vec3::new(b[0], b[1], b[2]),
            max: Vec3::new(b[3], b[4], b[5]),
        })
        .collect()
}

/// 合并 XZ 矩形（[min_x, min_z, max_x, max_z]）沿 axis=0(X) 或 2(Z) 的相邻/重叠区间：
/// 只有另一轴区间按位一致才合并，保证并集不被扩大（容差内除外）。
fn merge_rects_along_axis(mut rects: Vec<[f64; 4]>, axis: usize) -> Vec<[f64; 4]> {
    let (a, a_max, o, o_max) = if axis == 0 {
        (0usize, 2usize, 1usize, 3usize)
    } else {
        (1usize, 3usize, 0usize, 2usize)
    };
    let mut groups: BTreeMap<(u64, u64), Vec<[f64; 4]>> = BTreeMap::new();
    for r in rects.drain(..) {
        groups
            .entry((r[o].to_bits(), r[o_max].to_bits()))
            .or_default()
            .push(r);
    }
    let mut merged = Vec::new();
    for (_, mut group) in groups {
        group.sort_by(|p, q| {
            p[a].total_cmp(&q[a])
                .then_with(|| p[a_max].total_cmp(&q[a_max]))
                .then_with(|| p[o].total_cmp(&q[o]))
                .then_with(|| p[o_max].total_cmp(&q[o_max]))
        });
        let mut current = group[0];
        for next in group.into_iter().skip(1) {
            if next[a] <= current[a_max] + MERGE_EPS {
                if next[a_max] > current[a_max] {
                    current[a_max] = next[a_max];
                }
            } else {
                merged.push(current);
                current = next;
            }
        }
        merged.push(current);
    }
    merged.sort_by(|a, b| {
        a[0].total_cmp(&b[0])
            .then_with(|| a[1].total_cmp(&b[1]))
            .then_with(|| a[2].total_cmp(&b[2]))
            .then_with(|| a[3].total_cmp(&b[3]))
    });
    merged
}

fn merge_boxes_along_axis(mut boxes: Vec<[f64; 6]>, axis: usize) -> Vec<[f64; 6]> {
    let (u, v) = match axis {
        0 => (1, 2),
        1 => (0, 2),
        _ => (0, 1),
    };
    let mut groups: BTreeMap<(u64, u64, u64, u64), Vec<[f64; 6]>> = BTreeMap::new();
    for b in boxes.drain(..) {
        let key = (
            b[u].to_bits(),
            b[u + 3].to_bits(),
            b[v].to_bits(),
            b[v + 3].to_bits(),
        );
        groups.entry(key).or_default().push(b);
    }
    let mut merged = Vec::new();
    for (_, mut group) in groups {
        group.sort_by(|a, b| {
            a[axis]
                .total_cmp(&b[axis])
                .then_with(|| a[axis + 3].total_cmp(&b[axis + 3]))
        });
        let mut current = group[0];
        for next in group.into_iter().skip(1) {
            if next[axis] <= current[axis + 3] + MERGE_EPS {
                if next[axis + 3] > current[axis + 3] {
                    current[axis + 3] = next[axis + 3];
                }
            } else {
                merged.push(current);
                current = next;
            }
        }
        merged.push(current);
    }
    // 稳定排序，使碰撞求解顺序与输出/轨迹保持确定性。
    merged.sort_by(|a, b| {
        a[0].total_cmp(&b[0])
            .then_with(|| a[1].total_cmp(&b[1]))
            .then_with(|| a[2].total_cmp(&b[2]))
            .then_with(|| a[3].total_cmp(&b[3]))
            .then_with(|| a[4].total_cmp(&b[4]))
            .then_with(|| a[5].total_cmp(&b[5]))
    });
    merged
}

/// 单个连续子步内的离散碰撞与求解（不含 FFI 编解码）。
fn step_bodies_once(
    bodies: &mut [Body],
    solids: &[SolidBox],
    absorbed: &[bool],
    params: &StepParams,
) {
    let n = bodies.len();
    let world_parts: Vec<Vec<WorldPart>> = bodies.iter().map(Body::world_parts).collect();
    let body_aabbs: Vec<(Vec3, Vec3)> = bodies.iter().map(|body| body.bounding_obb().aabb()).collect();
    let mut constraints: Vec<PairConstraint> = Vec::new();

    // ---- 物体-物体：先做，碰撞可使休眠刚体苏醒 ----
    for i in 0..n {
        for j in (i + 1)..n {
            if absorbed[i] || absorbed[j] {
                continue; // 已并入世界几何的轴对齐静态盒，由下面的世界碰撞分支处理
            }
            let i_active = !bodies[i].is_static && !bodies[i].asleep;
            let j_active = !bodies[j].is_static && !bodies[j].asleep;
            if !i_active && !j_active {
                continue;
            }
            if !aabb_overlap(body_aabbs[i].0, body_aabbs[i].1, body_aabbs[j].0, body_aabbs[j].1) {
                continue;
            }
            let restitution = bodies[i].restitution.max(bodies[j].restitution).clamp(0.0, 1.0);
            let friction = (bodies[i].friction * bodies[j].friction).max(0.0).sqrt();
            for part_i in &world_parts[i] {
                for part_j in &world_parts[j] {
                    if !aabb_overlap(part_i.min, part_i.max, part_j.min, part_j.max) {
                        continue;
                    }
                    let Some(manifold) = collide_world_shapes(&part_i.shape, &part_j.shape) else {
                        continue;
                    };
                    // 静态刚体永不"苏醒"；休眠的动态刚体被活动刚体碰到时唤醒。
                    // 只有相对速度达到显著量级才清空其休眠计时（硬碰撞）；静止堆叠中
                    // 一个刚体先睡、另一个仍清醒时，轻微接触不能把先睡者永远唤醒，
                    // 否则两者会互相唤醒、永远无法同时休眠。被唤醒的休眠体仍会完整
                    // 参与本步约束求解，只是保留已积累的稳定支承时间。
                    let hard_wake = manifold.contacts.iter().any(|contact| {
                        relative_velocity_at(Some(&bodies[i]), &bodies[j], contact.point).length()
                            > SLEEP_LINEAR_SPEED
                    });
                    if !bodies[i].is_static && bodies[i].asleep {
                        bodies[i].asleep = false;
                        if hard_wake {
                            bodies[i].sleep_time = 0.0;
                        }
                    }
                    if !bodies[j].is_static && bodies[j].asleep {
                        bodies[j].asleep = false;
                        if hard_wake {
                            bodies[j].sleep_time = 0.0;
                        }
                    }
                    constraints.push(PairConstraint {
                        a: i,
                        b: j,
                        normal: manifold.normal,
                        restitution,
                        friction,
                        contacts: make_contact_constraints(manifold.contacts),
                    });
                }
            }
        }
    }

    // ---- 世界碰撞：世界盒为 A，刚体为 B，法线由世界指向刚体 ----
    let world_obbs: Vec<Obb> = solids
        .iter()
        .map(|solid| Obb::from_aabb(solid.aabb.min, solid.aabb.max))
        .collect();
    for i in 0..n {
        if bodies[i].is_static || bodies[i].asleep {
            continue;
        }
        let (body_min, body_max) = body_aabbs[i];
        for (world_index, world_obb) in world_obbs.iter().enumerate() {
            let solid = &solids[world_index];
            let world = &solid.aabb;
            if !aabb_overlap(body_min, body_max, world.min, world.max) {
                continue;
            }
            let world_shape = WorldShape::Obb(*world_obb);
            for part in &world_parts[i] {
                if !aabb_overlap(part.min, part.max, world.min, world.max) {
                    continue;
                }
                let Some(manifold) = collide_world_shapes(&world_shape, &part.shape) else {
                    continue;
                };
                // 合并盒可能跨多个材质不同的来源盒（例如世界地面与固定的静态平台共面
                // 相邻）：按每个接触点所在的来源盒解析世界材质，再把接触点按材质分组为
                // 独立约束，兼顾“接缝法线一致”与“各材质摩擦/回弹正确”。
                let mut by_material: BTreeMap<(u64, u64), Vec<Contact>> = BTreeMap::new();
                for contact in &manifold.contacts {
                    let (solid_restitution, solid_friction) = solid.material_at(contact.point);
                    by_material
                        .entry((solid_restitution.to_bits(), solid_friction.to_bits()))
                        .or_default()
                        .push(*contact);
                }
                for ((restitution_bits, friction_bits), contacts) in by_material {
                    let restitution = bodies[i]
                        .restitution
                        .max(f64::from_bits(restitution_bits))
                        .clamp(0.0, 1.0);
                    let friction = (bodies[i].friction * f64::from_bits(friction_bits))
                        .max(0.0)
                        .sqrt();
                    constraints.push(PairConstraint {
                        a: WORLD,
                        b: i,
                        normal: manifold.normal,
                        restitution,
                        friction,
                        contacts: make_contact_constraints(contacts),
                    });
                }
            }
        }
    }

    // 休眠只允许发生在“接触点凸包包含质心投影”的稳定支承上；倒立尖物、悬在边缘的
    // 刚体即使角/线速度很小也不能被冻结，否则慢倾倒会在 0.6 s 后被永远定格。
    let (supported, contacted) = contact_support_flags(bodies, &constraints);
    integrate_velocities(bodies, params);
    setup_bounce_targets(&mut constraints, bodies);
    solve_velocity_constraints(&mut constraints, bodies);
    integrate_positions(bodies, params.dt);
    correct_positions(&constraints, bodies);
    update_sleep(bodies, &supported, &contacted, params.dt);
}

fn integrate_velocities(bodies: &mut [Body], params: &StepParams) {
    let lin_damp = (-params.linear_damping * params.dt).exp();
    let ang_damp = (-params.angular_damping * params.dt).exp();
    for body in bodies.iter_mut().filter(|body| !body.asleep && !body.is_static) {
        body.linear_velocity += params.acceleration * params.dt;

        // 欧拉方程陀螺项：dω/dt = I⁻¹(τ − ω × (Iω))，这里 τ = 0。
        let angular_momentum = body.inertia_world_apply(body.angular_velocity);
        let gyro_torque = -(body.angular_velocity.cross(angular_momentum));
        body.angular_velocity += body.inverse_inertia_world_apply(gyro_torque) * params.dt;

        body.linear_velocity = body.linear_velocity * lin_damp;
        body.angular_velocity = body.angular_velocity * ang_damp;
    }
}

fn relative_velocity_at(a: Option<&Body>, b: &Body, point: Vec3) -> Vec3 {
    let rb = point - b.position;
    let vb = b.velocity_at(rb);
    match a {
        Some(a) => {
            let ra = point - a.position;
            vb - a.velocity_at(ra)
        }
        None => vb,
    }
}

fn setup_bounce_targets(constraints: &mut [PairConstraint], bodies: &[Body]) {
    for constraint in constraints.iter_mut() {
        let a_body = if constraint.a == WORLD { None } else { Some(&bodies[constraint.a]) };
        let b_body = &bodies[constraint.b];
        let normal = constraint.normal;
        for contact in constraint.contacts.iter_mut() {
            let relative = relative_velocity_at(a_body, b_body, contact.point);
            let normal_speed = relative.dot(normal);
            contact.target_bounce = if normal_speed < -RESTITUTION_THRESHOLD {
                -constraint.restitution * normal_speed
            } else {
                0.0
            };
            contact.normal_impulse = 0.0;
            contact.tangent_impulse = Vec3::ZERO;
        }
    }
}

fn solve_velocity_constraints(constraints: &mut [PairConstraint], bodies: &mut [Body]) {
    for _ in 0..VELOCITY_ITERATIONS {
        for ci in 0..constraints.len() {
            let a_index = constraints[ci].a;
            let b_index = constraints[ci].b;
            let normal = constraints[ci].normal;
            let friction_coefficient = constraints[ci].friction;

            for ki in 0..constraints[ci].contacts.len() {
                let point = constraints[ci].contacts[ki].point;
                let target = constraints[ci].contacts[ki].target_bounce;
                let old_normal_impulse = constraints[ci].contacts[ki].normal_impulse;

                let rb = point - bodies[b_index].position;
                let ra = if a_index == WORLD { Vec3::ZERO } else { point - bodies[a_index].position };

                // ---- 法向冲量 ----
                let relative = relative_velocity_at(
                    if a_index == WORLD { None } else { Some(&bodies[a_index]) },
                    &bodies[b_index],
                    point,
                );
                let normal_speed = relative.dot(normal);
                let mut effective_mass = bodies[b_index].angular_effective_mass(rb, normal);
                if a_index != WORLD {
                    effective_mass += bodies[a_index].angular_effective_mass(ra, normal);
                }
                if effective_mass > 1.0e-12 {
                    let lambda = (target - normal_speed) / effective_mass;
                    let new_impulse = (old_normal_impulse + lambda).max(0.0);
                    let delta = new_impulse - old_normal_impulse;
                    constraints[ci].contacts[ki].normal_impulse = new_impulse;
                    if delta != 0.0 {
                        let impulse = normal * delta;
                        bodies[b_index].apply_impulse(impulse, rb);
                        if a_index != WORLD {
                            bodies[a_index].apply_impulse(-impulse, ra);
                        }
                    }
                }

                // ---- 库仑摩擦：沿当前相对切向速度的反方向施加，上限 μ·Fn ----
                let normal_impulse = constraints[ci].contacts[ki].normal_impulse;
                if friction_coefficient <= 0.0 || normal_impulse <= 0.0 {
                    continue;
                }
                let relative = relative_velocity_at(
                    if a_index == WORLD { None } else { Some(&bodies[a_index]) },
                    &bodies[b_index],
                    point,
                );
                let tangent_velocity = relative - normal * relative.dot(normal);
                let tangent_speed = tangent_velocity.length();
                if tangent_speed <= 1.0e-8 {
                    continue;
                }
                let tangent = tangent_velocity * (-1.0 / tangent_speed);
                let mut tangent_mass = bodies[b_index].angular_effective_mass(rb, tangent);
                if a_index != WORLD {
                    tangent_mass += bodies[a_index].angular_effective_mass(ra, tangent);
                }
                if tangent_mass <= 1.0e-12 {
                    continue;
                }
                // 按接触累计切向冲量，而不是每轮重新施加一份 μ·Fn；否则多轮迭代后总摩擦
                // 可能远超库仑上限，表现为物体异常粘滞。
                let old_tangent_impulse = constraints[ci].contacts[ki].tangent_impulse;
                let candidate = old_tangent_impulse + tangent * (tangent_speed / tangent_mass);
                let max_friction_impulse = friction_coefficient * normal_impulse;
                let candidate_len = candidate.length();
                let new_tangent_impulse = if candidate_len > max_friction_impulse && candidate_len > 0.0 {
                    candidate * (max_friction_impulse / candidate_len)
                } else {
                    candidate
                };
                constraints[ci].contacts[ki].tangent_impulse = new_tangent_impulse;
                let friction_delta = new_tangent_impulse - old_tangent_impulse;
                if friction_delta.length_sq() > 1.0e-24 {
                    bodies[b_index].apply_impulse(friction_delta, rb);
                    if a_index != WORLD {
                        bodies[a_index].apply_impulse(-friction_delta, ra);
                    }
                }
            }
        }
    }
}

fn integrate_positions(bodies: &mut [Body], dt: f64) {
    for body in bodies.iter_mut().filter(|body| !body.asleep && !body.is_static) {
        body.position += body.linear_velocity * dt;
        if body.angular_velocity.length_sq() > 1.0e-24 {
            body.rotation = body.rotation.integrate_world(body.angular_velocity, dt);
            body.refresh_axes();
        }
    }
}

fn correct_positions(constraints: &[PairConstraint], bodies: &mut [Body]) {
    // 复合/球/盒刚体的一次碰撞会产生多条共享同一法线的接触约束（例如同一地面的多块方块，
    // 或复合体的多个子盒压在同一表面）。先按"约束对象对 + 法线方向"分组，每个方向只应用
    // 最大穿透修正一次，避免位置被叠加顶起；不同方向的墙面/角落仍分别修正。
    let mut corrections: Vec<PositionCorrection> = Vec::new();
    for constraint in constraints {
        let max_depth = constraint
            .contacts
            .iter()
            .map(|contact| contact.penetration)
            .fold(0.0_f64, f64::max);
        let correction_depth = (max_depth - PENETRATION_SLOP).max(0.0) * POSITION_CORRECTION;
        if correction_depth <= 0.0 {
            continue;
        }
        let inverse_a = if constraint.a == WORLD { 0.0 } else { bodies[constraint.a].inverse_mass };
        let inverse_b = bodies[constraint.b].inverse_mass;
        let inverse_mass_sum = inverse_a + inverse_b;
        if inverse_mass_sum <= 0.0 {
            continue;
        }
        if let Some(existing) = corrections.iter_mut().find(|existing| {
            existing.a == constraint.a
                && existing.b == constraint.b
                && existing.normal.dot(constraint.normal) > 0.999
        }) {
            existing.depth = existing.depth.max(correction_depth);
        } else {
            corrections.push(PositionCorrection {
                a: constraint.a,
                b: constraint.b,
                normal: constraint.normal,
                depth: correction_depth,
            });
        }
    }
    for correction in corrections {
        let inverse_a = if correction.a == WORLD { 0.0 } else { bodies[correction.a].inverse_mass };
        let inverse_b = bodies[correction.b].inverse_mass;
        let inverse_mass_sum = inverse_a + inverse_b;
        if inverse_mass_sum <= 0.0 {
            continue;
        }
        let impulse = correction.depth / inverse_mass_sum;
        if correction.a != WORLD {
            bodies[correction.a].position -= correction.normal * (impulse * inverse_a);
        }
        bodies[correction.b].position += correction.normal * (impulse * inverse_b);
    }
}

/// 为每个刚体收集本步接触点及“对它的支承法线”：世界约束的 a=WORLD，对 b 的支承
/// 方向是 normal；刚体-刚体约束对 b 的方向是 normal，对 a 的方向相反。
fn contact_support_flags(bodies: &[Body], constraints: &[PairConstraint]) -> (Vec<bool>, Vec<bool>) {
    let mut contacts: Vec<Vec<(Vec3, Vec3)>> = (0..bodies.len()).map(|_| Vec::new()).collect();
    for constraint in constraints {
        if constraint.a != WORLD && constraint.a < contacts.len() {
            for contact in &constraint.contacts {
                contacts[constraint.a].push((-constraint.normal, contact.point));
            }
        }
        if constraint.b < contacts.len() {
            for contact in &constraint.contacts {
                contacts[constraint.b].push((constraint.normal, contact.point));
            }
        }
    }
    let supported: Vec<bool> = (0..bodies.len())
        .map(|i| body_com_supported(&bodies[i], &contacts[i]))
        .collect();
    let contacted: Vec<bool> = contacts.iter().map(|list| !list.is_empty()).collect();
    (supported, contacted)
}

/// 质心在接触法平面上的投影是否落在接触点凸包内（带小容差）。
/// 只有这种稳定支承上的慢刚体才允许进入休眠；单点接触偏移、边缘悬空或倒立尖物
/// 即使速度很小也不会被冻结，会继续在重力矩下倾倒。
fn body_com_supported(body: &Body, contacts: &[(Vec3, Vec3)]) -> bool {
    if body.is_static || body.asleep || contacts.is_empty() {
        return false;
    }
    let mut groups: Vec<(Vec3, Vec<Vec3>)> = Vec::new();
    for &(normal, point) in contacts {
        let length = normal.length();
        if !(length > 1.0e-9) || !length.is_finite() {
            continue;
        }
        let n = normal / length;
        if let Some(group) = groups
            .iter_mut()
            .find(|(group_normal, _)| group_normal.dot(n) >= SUPPORT_NORMAL_COS)
        {
            group.1.push(point);
        } else {
            groups.push((n, vec![point]));
        }
    }
    groups
        .iter()
        .any(|(normal, points)| origin_in_contact_hull(body.position, points, *normal))
}

fn origin_in_contact_hull(center_of_mass: Vec3, points: &[Vec3], normal: Vec3) -> bool {
    let helper = if normal.x.abs() < 0.9 { Vec3::UNIT_X } else { Vec3::UNIT_Y };
    let tangent = normal.cross(helper);
    let tangent_length = tangent.length();
    if !(tangent_length > 1.0e-9) {
        return false;
    }
    let u = tangent / tangent_length;
    let v = normal.cross(u);
    let mut projected: Vec<(f64, f64)> = points
        .iter()
        .map(|point| {
            let rel = *point - center_of_mass;
            (rel.dot(u), rel.dot(v))
        })
        .filter(|(x, y)| x.is_finite() && y.is_finite())
        .collect();
    if projected.is_empty() {
        return false;
    }
    projected.sort_by(|a, b| {
        a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal))
    });
    projected.dedup_by(|a, b| {
        let dx = a.0 - b.0;
        let dy = a.1 - b.1;
        dx * dx + dy * dy <= 1.0e-12
    });
    let hull = convex_hull_2d(&projected);
    match hull.len() {
        0 => false,
        1 => hull[0].0.hypot(hull[0].1) <= SUPPORT_TOLERANCE,
        2 => point_to_segment_distance_origin(hull[0], hull[1]) <= SUPPORT_TOLERANCE,
        _ => {
            for i in 0..hull.len() {
                let a = hull[i];
                let b = hull[(i + 1) % hull.len()];
                let edge_x = b.0 - a.0;
                let edge_y = b.1 - a.1;
                let edge_length = edge_x.hypot(edge_y);
                if edge_length <= 1.0e-12 {
                    continue;
                }
                // 逆时针凸包：原点在每条边左侧（含线上）才算包含；容差按到直线距离计。
                let signed_distance = (edge_x * (-a.1) - edge_y * (-a.0)) / edge_length;
                if signed_distance < -SUPPORT_TOLERANCE {
                    return false;
                }
            }
            true
        }
    }
}

fn convex_hull_2d(points: &[(f64, f64)]) -> Vec<(f64, f64)> {
    if points.len() <= 1 {
        return points.to_vec();
    }
    let cross = |o: (f64, f64), a: (f64, f64), b: (f64, f64)| {
        (a.0 - o.0) * (b.1 - o.1) - (a.1 - o.1) * (b.0 - o.0)
    };
    let mut lower: Vec<(f64, f64)> = Vec::new();
    for &p in points {
        while lower.len() >= 2 {
            let n = lower.len();
            if cross(lower[n - 2], lower[n - 1], p) > 1.0e-14 {
                break;
            }
            lower.pop();
        }
        lower.push(p);
    }
    let mut upper: Vec<(f64, f64)> = Vec::new();
    for &p in points.iter().rev() {
        while upper.len() >= 2 {
            let n = upper.len();
            if cross(upper[n - 2], upper[n - 1], p) > 1.0e-14 {
                break;
            }
            upper.pop();
        }
        upper.push(p);
    }
    lower.pop();
    upper.pop();
    lower.extend(upper);
    lower
}

fn point_to_segment_distance_origin(a: (f64, f64), b: (f64, f64)) -> f64 {
    let dx = b.0 - a.0;
    let dy = b.1 - a.1;
    let length_sq = dx * dx + dy * dy;
    if length_sq <= 1.0e-18 {
        return a.0.hypot(a.1);
    }
    let t = (-(a.0 * dx + a.1 * dy) / length_sq).clamp(0.0, 1.0);
    let x = a.0 + dx * t;
    let y = a.1 + dy * t;
    x.hypot(y)
}

fn update_sleep(bodies: &mut [Body], supported: &[bool], contacted: &[bool], dt: f64) {
    for (i, body) in bodies.iter_mut().enumerate() {
        if body.is_static {
            body.sleep_time = 0.0;
            continue;
        }
        if body.asleep {
            // 保留休眠计时作为“稳定支承信用”：被静止接触轻唤醒的刚体不应从头
            // 再等 0.6 s，否则堆叠中的两个刚体会错开一步并互相唤醒。
            continue;
        }
        let slow = body.linear_velocity.length_sq() <= SLEEP_LINEAR_SPEED * SLEEP_LINEAR_SPEED
            && body.angular_velocity.length_sq() <= SLEEP_ANGULAR_SPEED * SLEEP_ANGULAR_SPEED;
        if contacted[i] && slow {
            // 接触流形在近乎对齐的面之间偶尔只生成一条边的 2 个接触点，
            // 会让稳定堆叠短暂被判为“支承不包含质心”。休眠计时只累计真正
            // 获得稳定支承的时长，不因这种瞬时抖动清零；真正倒立/悬空的物体
            // 始终得不到支承时长，也就不会被冻结。
            if supported[i] {
                body.sleep_time += dt;
            }
            if supported[i] && body.sleep_time >= SLEEP_DELAY {
                body.asleep = true;
                // 保留 SLEEP_DELAY 作为信用，供轻唤醒后立即重新入睡；硬碰撞会清零。
                body.sleep_time = SLEEP_DELAY;
                body.linear_velocity = Vec3::ZERO;
                body.angular_velocity = Vec3::ZERO;
            }
        } else {
            body.sleep_time = 0.0;
        }
    }
}

#[derive(Clone, Debug)]
enum DecodedPart {
    Part(LocalPart),
    Hull(Hull),
}

/// 解码一个整数计数字段（f32 中必须是精确整数且在 [minimum, maximum] 内）。
fn decode_integer_field(
    value: f32,
    minimum: usize,
    maximum: usize,
    message: &'static str,
) -> Result<usize, &'static str> {
    let raw = value as f64;
    if !raw.is_finite()
        || raw.fract() != 0.0
        || raw < minimum as f64
        || raw > maximum as f64
    {
        return Err(message);
    }
    Ok(raw as usize)
}

/// 顺序解析变长碰撞部件记录流：
/// * kind 0：7 个 f32 `[cx,cy,cz,hx,hy,hz,0]`（OBB 半尺寸）；
/// * kind 1：7 个 f32 `[cx,cy,cz,r,r,r,1]`（解析球）；
/// * kind 2：7 个 f32 头部 `[0,0,0,nv,nf,0,2]` + `nv*3` 个顶点 + `nf` 个
///   `[n,i0,...,i(n-1)]` 面环（凸包，占据 1 个部件记录）。
///
/// 越界、非整数、非有限、截断、尾部不完整数据、非闭合/退化网格、未知 kind 一律返回 Err。
fn decode_collider_parts(parts: &[f32]) -> Result<Vec<DecodedPart>, &'static str> {
    let mut decoded: Vec<DecodedPart> = Vec::new();
    let mut cursor = 0usize;
    while cursor < parts.len() {
        if parts.len() - cursor < COLLIDER_PART_STRIDE {
            return Err("collider part record is truncated");
        }
        let header = &parts[cursor..cursor + COLLIDER_PART_STRIDE];
        if !header.iter().all(|value| value.is_finite()) {
            return Err("collider part is not finite");
        }
        let center = Vec3::new(header[0] as f64, header[1] as f64, header[2] as f64);
        let half = Vec3::new(header[3] as f64, header[4] as f64, header[5] as f64);
        let kind = header[6] as f64;
        if (kind - PART_KIND_OBB).abs() < 1.0e-6 {
            if half.x <= 0.0 || half.y <= 0.0 || half.z <= 0.0 {
                return Err("collider box half extents must be positive");
            }
            decoded.push(DecodedPart::Part(LocalPart {
                center,
                shape: LocalShape::Box { half },
            }));
            cursor += COLLIDER_PART_STRIDE;
        } else if (kind - PART_KIND_SPHERE).abs() < 1.0e-6 {
            let radius = half.x;
            if radius <= 0.0
                || (half.y - radius).abs() > 1.0e-4 * radius.max(1.0)
                || (half.z - radius).abs() > 1.0e-4 * radius.max(1.0)
            {
                return Err("collider sphere part extents must all equal its positive radius");
            }
            decoded.push(DecodedPart::Part(LocalPart {
                center,
                shape: LocalShape::Sphere { radius },
            }));
            cursor += COLLIDER_PART_STRIDE;
        } else if (kind - PART_KIND_HULL).abs() < 1.0e-6 {
            // 凸包头部固定为 [0,0,0,nv,nf,0,2]：中心/填充必须为零，nv/nf 为整数。
            if header[0] != 0.0
                || header[1] != 0.0
                || header[2] != 0.0
                || header[5] != 0.0
            {
                return Err("hull header center/padding fields must be zero");
            }
            let vertex_count = decode_integer_field(
                header[3],
                4,
                hull::MAX_HULL_VERTICES,
                "hull vertex count must be an integer in 4..=4096",
            )?;
            let face_count = decode_integer_field(
                header[4],
                4,
                hull::MAX_HULL_FACES,
                "hull face count must be an integer in 4..=4096",
            )?;
            cursor += COLLIDER_PART_STRIDE;
            let vertex_floats = vertex_count * 3;
            if parts.len() - cursor < vertex_floats {
                return Err("hull vertex data is truncated");
            }
            let mut vertices = Vec::with_capacity(vertex_count);
            for chunk in parts[cursor..cursor + vertex_floats].chunks_exact(3) {
                let vertex = Vec3::new(chunk[0] as f64, chunk[1] as f64, chunk[2] as f64);
                if !vertex.is_finite() {
                    return Err("hull vertex is not finite");
                }
                vertices.push(vertex);
            }
            cursor += vertex_floats;
            let mut faces: Vec<Vec<usize>> = Vec::with_capacity(face_count);
            for _ in 0..face_count {
                if cursor >= parts.len() {
                    return Err("hull face data is truncated");
                }
                let index_count = decode_integer_field(
                    parts[cursor],
                    3,
                    vertex_count,
                    "hull face index count is invalid",
                )?;
                cursor += 1;
                if parts.len() - cursor < index_count {
                    return Err("hull face data is truncated");
                }
                let mut indices = Vec::with_capacity(index_count);
                for k in 0..index_count {
                    indices.push(decode_integer_field(
                        parts[cursor + k],
                        0,
                        vertex_count - 1,
                        "hull face index is out of range or not an integer",
                    )?);
                }
                cursor += index_count;
                faces.push(indices);
            }
            let hull = Hull::from_mesh(vertices, faces)?;
            decoded.push(DecodedPart::Hull(hull));
        } else {
            return Err("unknown collider part kind");
        }
    }
    Ok(decoded)
}

fn decode_body(
    data: &[f32],
    index: usize,
    collider_parts: &[DecodedPart],
) -> Result<Body, &'static str> {
    let base = index * BODY_STRIDE;
    let position = Vec3::new(data[base] as f64, data[base + 1] as f64, data[base + 2] as f64);
    if !position.is_finite() {
        return Err("body position is not finite");
    }
    let raw_rotation = Quat::new(
        data[base + 3] as f64,
        data[base + 4] as f64,
        data[base + 5] as f64,
        data[base + 6] as f64,
    );
    if !raw_rotation.x.is_finite()
        || !raw_rotation.y.is_finite()
        || !raw_rotation.z.is_finite()
        || !raw_rotation.w.is_finite()
        || raw_rotation.length() < 1.0e-6
    {
        return Err("body quaternion is invalid");
    }
    let rotation = raw_rotation.normalized();
    let half = Vec3::new(data[base + 7] as f64, data[base + 8] as f64, data[base + 9] as f64);
    if !half.is_finite() || half.x <= 0.0 || half.y <= 0.0 || half.z <= 0.0 {
        return Err("body half extents must be positive");
    }
    let linear_velocity = Vec3::new(
        data[base + 10] as f64,
        data[base + 11] as f64,
        data[base + 12] as f64,
    );
    let angular_velocity = Vec3::new(
        data[base + 13] as f64,
        data[base + 14] as f64,
        data[base + 15] as f64,
    );
    if !linear_velocity.is_finite() || !angular_velocity.is_finite() {
        return Err("body velocity is not finite");
    }
    let mass = data[base + 16] as f64;
    let restitution_raw = data[base + 17] as f64;
    let friction_raw = data[base + 18] as f64;
    if !mass.is_finite() || mass <= 0.0 {
        return Err("body mass must be positive");
    }
    if !restitution_raw.is_finite() || !friction_raw.is_finite() {
        return Err("body material is not finite");
    }
    let sleep_time_raw = data[base + 19] as f64;
    if !sleep_time_raw.is_finite() || sleep_time_raw < 0.0 {
        return Err("body sleep timer is invalid");
    }
    let asleep = data[base + 20] > 0.5;
    let collider_type = data[base + 21] as f64;
    let offset_raw = data[base + 22] as f64;
    let count_raw = data[base + 23] as f64;
    let is_static = data[base + 24] > 0.5;
    if !collider_type.is_finite() || !offset_raw.is_finite() || !count_raw.is_finite() {
        return Err("body collider metadata is not finite");
    }
    let (collider, collider_offset, collider_count) = if (collider_type - COLLIDER_OBB).abs() < 1.0e-6 {
        (Collider::Obb(half), 0.0_f32, 0.0_f32)
    } else if (collider_type - COLLIDER_SPHERE).abs() < 1.0e-6 {
        let radius = half.x;
        if (half.y - radius).abs() > 1.0e-4 * radius.max(1.0)
            || (half.z - radius).abs() > 1.0e-4 * radius.max(1.0)
        {
            return Err("sphere bounding half extents must equal radius");
        }
        (Collider::Sphere(radius), 0.0_f32, 0.0_f32)
    } else if (collider_type - COLLIDER_COMPOUND).abs() < 1.0e-6 {
        if offset_raw < 0.0 || count_raw < 1.0 || (offset_raw.round() - offset_raw).abs() > 1.0e-3
            || (count_raw.round() - count_raw).abs() > 1.0e-3
        {
            return Err("compound collider offset/count is invalid");
        }
        let offset = offset_raw.round() as usize;
        let count = count_raw.round() as usize;
        let Some(end) = offset.checked_add(count) else {
            return Err("compound collider range overflow");
        };
        if end > collider_parts.len() {
            return Err("compound collider range exceeds parts");
        }
        let range = &collider_parts[offset..end];
        let collider = if range.len() == 1 {
            match &range[0] {
                DecodedPart::Hull(hull) => Collider::Hull(hull.clone()),
                DecodedPart::Part(part) => Collider::Compound(vec![part.clone()]),
            }
        } else {
            let mut parts = Vec::with_capacity(range.len());
            for decoded_part in range {
                match decoded_part {
                    DecodedPart::Part(part) => parts.push(part.clone()),
                    DecodedPart::Hull(_) => {
                        return Err("hull collider cannot be mixed with other collider parts");
                    }
                }
            }
            Collider::Compound(parts)
        };
        (collider, offset as f32, count as f32)
    } else {
        return Err("unknown collider type");
    };
    Ok(Body::new(
        position,
        rotation,
        half,
        linear_velocity,
        angular_velocity,
        mass,
        restitution_raw.clamp(0.0, 1.0),
        friction_raw.clamp(0.0, 2.0),
        sleep_time_raw,
        asleep,
        is_static,
        collider,
        collider_offset,
        collider_count,
    ))
}

fn encode_body(body: &Body, out: &mut [f32], index: usize) {
    let base = index * BODY_STRIDE;
    out[base..base + BODY_STRIDE].fill(0.0);
    out[base] = body.position.x as f32;
    out[base + 1] = body.position.y as f32;
    out[base + 2] = body.position.z as f32;
    out[base + 3] = body.rotation.x as f32;
    out[base + 4] = body.rotation.y as f32;
    out[base + 5] = body.rotation.z as f32;
    out[base + 6] = body.rotation.w as f32;
    out[base + 7] = body.half.x as f32;
    out[base + 8] = body.half.y as f32;
    out[base + 9] = body.half.z as f32;
    out[base + 10] = body.linear_velocity.x as f32;
    out[base + 11] = body.linear_velocity.y as f32;
    out[base + 12] = body.linear_velocity.z as f32;
    out[base + 13] = body.angular_velocity.x as f32;
    out[base + 14] = body.angular_velocity.y as f32;
    out[base + 15] = body.angular_velocity.z as f32;
    out[base + 16] = body.mass as f32;
    out[base + 17] = body.restitution as f32;
    out[base + 18] = body.friction as f32;
    out[base + 19] = body.sleep_time as f32;
    out[base + 20] = if body.asleep { 1.0 } else { 0.0 };
    out[base + 21] = match &body.collider {
        Collider::Obb(_) => COLLIDER_OBB as f32,
        Collider::Sphere(_) => COLLIDER_SPHERE as f32,
        Collider::Compound(_) | Collider::Hull(_) => COLLIDER_COMPOUND as f32,
    };
    out[base + 22] = body.collider_offset;
    out[base + 23] = body.collider_count;
    out[base + 24] = if body.is_static { 1.0 } else { 0.0 };
}

fn decode_params(params: &[f32]) -> Result<StepParams, &'static str> {
    if params.len() != PARAM_COUNT {
        return Err("params must contain exactly 8 floats");
    }
    let acceleration = Vec3::new(params[0] as f64, params[1] as f64, params[2] as f64);
    let dt = params[3] as f64;
    let linear_damping = params[4] as f64;
    let angular_damping = params[5] as f64;
    let world_friction = params[6] as f64;
    let world_restitution = params[7] as f64;
    if !acceleration.is_finite() {
        return Err("acceleration is not finite");
    }
    if !dt.is_finite() || dt <= 1.0e-6 || dt > 0.1 {
        return Err("dt must be in (1e-6, 0.1]");
    }
    if !linear_damping.is_finite() || linear_damping < 0.0 {
        return Err("linear damping must be non-negative");
    }
    if !angular_damping.is_finite() || angular_damping < 0.0 {
        return Err("angular damping must be non-negative");
    }
    if !world_friction.is_finite() || world_friction < 0.0 || !world_restitution.is_finite() {
        return Err("world material is invalid");
    }
    Ok(StepParams {
        acceleration,
        dt,
        linear_damping,
        angular_damping,
        world_friction: world_friction.clamp(0.0, 2.0),
        world_restitution: world_restitution.clamp(0.0, 1.0),
    })
}

fn decode_world(world_boxes: &[f32]) -> Result<Vec<Aabb>, &'static str> {
    if world_boxes.len() % WORLD_BOX_STRIDE != 0 {
        return Err("world boxes length must be a multiple of 6");
    }
    let mut boxes = Vec::with_capacity(world_boxes.len() / WORLD_BOX_STRIDE);
    for chunk in world_boxes.chunks_exact(WORLD_BOX_STRIDE) {
        let min = Vec3::new(chunk[0] as f64, chunk[1] as f64, chunk[2] as f64);
        let max = Vec3::new(chunk[3] as f64, chunk[4] as f64, chunk[5] as f64);
        if !min.is_finite() || !max.is_finite() {
            return Err("world box is not finite");
        }
        if min.x > max.x || min.y > max.y || min.z > max.z {
            return Err("world box has min greater than max");
        }
        // 退化的零厚度碰撞盒（例如某些装饰方块）对刚体没有可求解的推出方向，直接忽略。
        if max.x - min.x <= 1.0e-6 || max.y - min.y <= 1.0e-6 || max.z - min.z <= 1.0e-6 {
            continue;
        }
        boxes.push(Aabb { min, max });
    }
    Ok(boxes)
}

/// 解码并严格校验一次数组步进的完整输入；`step_arrays_with_parts` 与
/// `step_arrays_with_parts_traced` 共用，保证两条路径的校验顺序与结果完全一致。
fn decode_step_inputs(
    bodies: &[f32],
    world_boxes: &[f32],
    collider_parts: &[f32],
    params: &[f32],
) -> Result<(Vec<Body>, Vec<Aabb>, StepParams), &'static str> {
    if bodies.len() % BODY_STRIDE != 0 {
        return Err("bodies length must be a multiple of BODY_STRIDE");
    }
    let body_count = bodies.len() / BODY_STRIDE;
    let step_params = decode_params(params)?;
    let world = decode_world(world_boxes)?;
    let parts = decode_collider_parts(collider_parts)?;

    let mut decoded = Vec::with_capacity(body_count);
    for i in 0..body_count {
        decoded.push(decode_body(bodies, i, &parts)?);
    }
    // 严格输入校验：所有解码出的部件记录都必须被某个刚体的记录区间引用，
    // 避免一条合法凸包记录后面尾随的完整记录被静默忽略。
    let mut referenced = vec![false; parts.len()];
    for body in &decoded {
        if matches!(&body.collider, Collider::Compound(_) | Collider::Hull(_)) {
            let offset = body.collider_offset.max(0.0).round() as usize;
            let count = body.collider_count.max(0.0).round() as usize;
            for flag in referenced.iter_mut().skip(offset).take(count) {
                *flag = true;
            }
        }
    }
    if referenced.iter().any(|used| !used) {
        return Err("collider parts contain unreferenced record data");
    }
    Ok((decoded, world, step_params))
}

/// 把步进后的刚体编码回 `n * BODY_STRIDE` 个 f32。
fn encode_bodies(bodies: &[Body]) -> Vec<f32> {
    let mut output = vec![0.0_f32; bodies.len() * BODY_STRIDE];
    for (i, body) in bodies.iter().enumerate() {
        encode_body(body, &mut output, i);
    }
    output
}

/// 对紧凑数组执行一次固定步长刚体模拟（附复合碰撞体的局部盒数组）。
///
/// * `bodies`：`n * BODY_STRIDE` 个 f32；布局见 [`BODY_STRIDE`]；
/// * `world_boxes`：`m * WORLD_BOX_STRIDE` 个 f32；无碰撞盒时传空切片；
/// * `collider_parts`：变长部件记录流（f32 元素总数由调用方按记录布局给出）；基础记录
///   7 个 f32，凸包记录为 7 + nv*3 + Σ(1+n_face) 个 f32；仅当刚体为类型 2 时通过
///   记录下标/个数引用（凸包必须恰好是 1 个记录）；每条记录都必须被至少一个刚体引用，
///   未被引用的记录（例如凸包之后的尾随数据）视为多余数据返回 Err；
/// * `params`：8 个 f32；
/// * 返回：更新后的 `n * BODY_STRIDE` 个 f32（不修改输入）。
pub fn step_arrays_with_parts(
    bodies: &[f32],
    world_boxes: &[f32],
    collider_parts: &[f32],
    params: &[f32],
) -> Result<Vec<f32>, &'static str> {
    let (mut decoded, world, step_params) =
        decode_step_inputs(bodies, world_boxes, collider_parts, params)?;
    // 非采集路径：NoTrace 的空实现内联后无任何额外开销；忽略实际推进时长返回值，
    // 保持原有调用语义不变。
    let _advanced = step_bodies(&mut decoded, &world, &step_params, &mut NoTrace);
    Ok(encode_bodies(&decoded))
}

/// 带 CCD 子步轨迹采集的数组步进；最终状态与 [`step_arrays_with_parts`] 逐位一致
/// （同一输入下不因是否采集轨迹而改变任何步长/求解/位置结果）。
///
/// # 轨迹布局（f32，Java 侧严格按此解析）
/// * `trace_out[0]`：样本数（整数值 f32）；0 表示无有效轨迹（缓冲为空或容量不足）。
/// * 随后每个样本 `s`（0..sample_count）占 `1 + 13 * body_count` 个 f32：
///   * 第 1 个：`time_fraction` = 该样本累计推进时间 / `params.dt`（样本 0 为 0）；
///   * 随后按刚体顺序，每体 13 个 f32：`px,py,pz, qx,qy,qz,qw, vx,vy,vz, wx,wy,wz`
///     （世界系位置、单位四元数、线速度、角速度）。
/// * 样本 0 是任何 CCD 子步之前的初始状态（与输入 body 解码后一致）；之后每个
///   CCD 子步 `step_bodies_once` 结束后追加一个样本，最多 `1 + MAX_CCD_SUBSTEPS`
///   （当前 257）个样本。正常走完一步时末样本 `time_fraction == 1`；若
///   `MAX_CCD_SUBSTEPS` 预算耗尽（时间膨胀）则末样本 < 1，暴露实际推进比例。
///
/// # 容量语义
/// 总需求为 `1 + sample_count * (1 + 13 * body_count)` 个 f32；最坏情况容量为
/// `1 + (1 + MAX_CCD_SUBSTEPS) * (1 + 13 * body_count)`。容量不足（含空切片）时
/// **不会报错、不会改变最终状态**：库内正常完成物理步进，把 `trace_out[0]` 写成 0
/// （容量≥1 时）并返回 0 个样本，调用方据此回退到端点插值。
///
/// 返回 `(最终状态, 有效样本数)`。
pub fn step_arrays_with_parts_traced(
    bodies: &[f32],
    world_boxes: &[f32],
    collider_parts: &[f32],
    params: &[f32],
    trace_out: &mut [f32],
) -> Result<(Vec<f32>, usize), &'static str> {
    let (mut decoded, world, step_params) =
        decode_step_inputs(bodies, world_boxes, collider_parts, params)?;
    let body_count = decoded.len();
    let mut writer = TraceWriter::new(trace_out, body_count, step_params.dt);
    let _advanced = step_bodies(&mut decoded, &world, &step_params, &mut writer);
    let sample_count = writer.finish();
    Ok((encode_bodies(&decoded), sample_count))
}

/// 无复合碰撞体部件的便捷入口（OBB/解析球体刚体）。
pub fn step_arrays(
    bodies: &[f32],
    world_boxes: &[f32],
    params: &[f32],
) -> Result<Vec<f32>, &'static str> {
    step_arrays_with_parts(bodies, world_boxes, &[], params)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DT: f32 = 1.0 / 120.0;

    fn make_body(position: [f32; 3], half: [f32; 3], mass: f32) -> Vec<f32> {
        let mut body = vec![0.0_f32; BODY_STRIDE];
        body[0..3].copy_from_slice(&position);
        body[6] = 1.0; // quat w
        body[7..10].copy_from_slice(&half);
        body[16] = mass;
        body[17] = 0.0;
        body[18] = 0.5;
        body
    }

    fn make_params(acceleration: [f32; 3], linear_damping: f32, angular_damping: f32) -> Vec<f32> {
        make_params_full(acceleration, DT, linear_damping, angular_damping, 0.8, 0.0)
    }

    fn make_params_full(
        acceleration: [f32; 3],
        dt: f32,
        linear_damping: f32,
        angular_damping: f32,
        world_friction: f32,
        world_restitution: f32,
    ) -> Vec<f32> {
        vec![
            acceleration[0],
            acceleration[1],
            acceleration[2],
            dt,
            linear_damping,
            angular_damping,
            world_friction,
            world_restitution,
        ]
    }

    fn world_box(min: [f32; 3], max: [f32; 3]) -> Vec<f32> {
        vec![min[0], min[1], min[2], max[0], max[1], max[2]]
    }

    fn run(mut state: Vec<f32>, world: &[f32], params: &[f32], steps: usize) -> Vec<f32> {
        for _ in 0..steps {
            state = step_arrays(&state, world, params).expect("step should succeed");
        }
        state
    }

    fn run_with_parts(
        mut state: Vec<f32>,
        world: &[f32],
        parts: &[f32],
        params: &[f32],
        steps: usize,
    ) -> Vec<f32> {
        for _ in 0..steps {
            state = step_arrays_with_parts(&state, world, parts, params).expect("step should succeed");
        }
        state
    }

    fn make_sphere(position: [f32; 3], radius: f32, mass: f32) -> Vec<f32> {
        let mut body = make_body(position, [radius, radius, radius], mass);
        body[21] = 1.0;
        body
    }

    fn xyz(state: &[f32], _index: usize, base: usize) -> [f32; 3] {
        [state[base], state[base + 1], state[base + 2]]
    }

    /// 构造一条凸包部件记录的 f32 流（头部固定 `[0,0,0,nv,nf,0,2]`）。
    fn hull_record(vertices: &[[f32; 3]], faces: &[Vec<usize>]) -> Vec<f32> {
        let mut record = Vec::new();
        record.extend_from_slice(&[
            0.0,
            0.0,
            0.0,
            vertices.len() as f32,
            faces.len() as f32,
            0.0,
            2.0,
        ]);
        for vertex in vertices {
            record.extend_from_slice(vertex);
        }
        for face in faces {
            record.push(face.len() as f32);
            record.extend(face.iter().map(|&index| index as f32));
        }
        record
    }

    fn box_mesh(half: [f32; 3]) -> (Vec<[f32; 3]>, Vec<Vec<usize>>) {
        let [hx, hy, hz] = half;
        let mut vertices = Vec::with_capacity(8);
        for index in 0..8u8 {
            let sx = if index & 4 != 0 { 1.0 } else { -1.0 };
            let sy = if index & 2 != 0 { 1.0 } else { -1.0 };
            let sz = if index & 1 != 0 { 1.0 } else { -1.0 };
            vertices.push([sx * hx, sy * hy, sz * hz]);
        }
        let faces = vec![
            vec![6, 7, 5, 4],
            vec![2, 0, 1, 3],
            vec![6, 2, 3, 7],
            vec![0, 4, 5, 1],
            vec![1, 5, 7, 3],
            vec![0, 2, 6, 4],
        ];
        (vertices, faces)
    }

    fn make_hull_body(
        position: [f32; 3],
        half: [f32; 3],
        mass: f32,
        rotation: [f32; 4],
        _parts: &[f32],
        offset: f32,
        count: f32,
    ) -> Vec<f32> {
        let mut body = make_body(position, half, mass);
        body[3..7].copy_from_slice(&rotation);
        body[21] = 2.0;
        body[22] = offset;
        body[23] = count;
        body
    }

    fn quat_record(quat: Quat) -> [f32; 4] {
        [quat.x as f32, quat.y as f32, quat.z as f32, quat.w as f32]
    }

    fn to_f32_vertices(vertices: &[Vec3]) -> Vec<[f32; 3]> {
        vertices
            .iter()
            .map(|vertex| [vertex.x as f32, vertex.y as f32, vertex.z as f32])
            .collect()
    }

    fn quat_from_to(from: Vec3, to: Vec3) -> Quat {
        let from = from.normalized();
        let to = to.normalized();
        let cross = from.cross(to);
        let dot = from.dot(to).clamp(-1.0, 1.0);
        if cross.length_sq() < 1.0e-24 {
            if dot >= 0.0 {
                Quat::IDENTITY
            } else {
                Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI)
            }
        } else {
            Quat::from_axis_angle(cross.normalized(), dot.acos())
        }
    }

    /// 正二十面体（外接球半径 `radius`）：按边长筛出 20 个三角面并校正为外法线逆时针。
    fn regular_icosahedron(radius: f64) -> (Vec<Vec3>, Vec<Vec<usize>>) {
        let phi = (1.0 + 5.0_f64.sqrt()) / 2.0;
        let raw = [
            (0.0, 1.0, phi),
            (0.0, -1.0, phi),
            (0.0, 1.0, -phi),
            (0.0, -1.0, -phi),
            (1.0, phi, 0.0),
            (-1.0, phi, 0.0),
            (1.0, -phi, 0.0),
            (-1.0, -phi, 0.0),
            (phi, 0.0, 1.0),
            (-phi, 0.0, 1.0),
            (phi, 0.0, -1.0),
            (-phi, 0.0, -1.0),
        ];
        let scale = radius / (1.0 + phi * phi).sqrt();
        let vertices: Vec<Vec3> = raw
            .iter()
            .map(|&(x, y, z)| Vec3::new(x * scale, y * scale, z * scale))
            .collect();
        let mut edge_length = f64::INFINITY;
        for i in 0..vertices.len() {
            for j in (i + 1)..vertices.len() {
                edge_length = edge_length.min((vertices[i] - vertices[j]).length());
            }
        }
        let mut faces = Vec::new();
        for i in 0..vertices.len() {
            for j in (i + 1)..vertices.len() {
                for k in (j + 1)..vertices.len() {
                    let dij = (vertices[i] - vertices[j]).length();
                    let djk = (vertices[j] - vertices[k]).length();
                    let dki = (vertices[k] - vertices[i]).length();
                    if (dij - edge_length).abs() < 1.0e-6
                        && (djk - edge_length).abs() < 1.0e-6
                        && (dki - edge_length).abs() < 1.0e-6
                    {
                        let mut face = vec![i, j, k];
                        let mut normal = (vertices[j] - vertices[i]).cross(vertices[k] - vertices[i]);
                        if normal.dot(vertices[i] + vertices[j] + vertices[k]) < 0.0 {
                            face.swap(1, 2);
                            normal = -normal;
                        }
                        let _ = normal;
                        faces.push(face);
                    }
                }
            }
        }
        assert_eq!(faces.len(), 20, "icosahedron should have 20 faces");
        (vertices, faces)
    }

    fn regular_icosahedron_inradius(vertices: &[Vec3], faces: &[Vec<usize>]) -> f64 {
        let face = &faces[0];
        let a = vertices[face[0]];
        let b = vertices[face[1]];
        let c = vertices[face[2]];
        let normal = (b - a).cross(c - a).normalized();
        normal.dot(a).abs()
    }

    /// 四棱锥（正方形底）：局部原点在实体质心（距底面 height/4）。
    fn square_pyramid_mesh(base_half: f64, height: f64) -> (Vec<Vec3>, Vec<Vec<usize>>) {
        let base_y = -height / 4.0;
        let apex_y = height * 3.0 / 4.0;
        let vertices = vec![
            Vec3::new(-base_half, base_y, -base_half),
            Vec3::new(base_half, base_y, -base_half),
            Vec3::new(base_half, base_y, base_half),
            Vec3::new(-base_half, base_y, base_half),
            Vec3::new(0.0, apex_y, 0.0),
        ];
        let faces = vec![
            vec![0, 1, 2, 3],
            vec![0, 1, 4],
            vec![1, 2, 4],
            vec![2, 3, 4],
            vec![3, 0, 4],
        ];
        (vertices, faces)
    }

    /// 正 n 边形锥体：局部原点在实体质心（距底面 height/4）。`sides=0` 或 1 时视为尖锥。
    fn polygonal_cone_mesh(sides: usize, base_radius: f64, height: f64) -> (Vec<Vec3>, Vec<Vec<usize>>) {
        let base_y = -height / 4.0;
        let apex_y = height * 3.0 / 4.0;
        let mut vertices = Vec::with_capacity(sides + 1);
        for index in 0..sides {
            let angle = std::f64::consts::TAU * (index as f64) / (sides as f64);
            vertices.push(Vec3::new(
                base_radius * angle.cos(),
                base_y,
                base_radius * angle.sin(),
            ));
        }
        let apex = vertices.len();
        vertices.push(Vec3::new(0.0, apex_y, 0.0));
        let mut faces = vec![(0..sides).collect::<Vec<usize>>()];
        for index in 0..sides {
            faces.push(vec![index, (index + 1) % sides, apex]);
        }
        (vertices, faces)
    }

    /// 圆台（截锥）：底面半径 `bottom_radius`、顶面半径 `top_radius`、高 `height`，
    /// 局部原点在实体质心（均匀密度）。返回（顶点、面、质心距底面高度）。
    fn frustum_mesh(
        sides: usize,
        top_radius: f64,
        bottom_radius: f64,
        height: f64,
    ) -> (Vec<Vec3>, Vec<Vec<usize>>, f64) {
        let r = bottom_radius;
        let t = top_radius;
        let com_height = height * (r * r + 2.0 * r * t + 3.0 * t * t)
            / (4.0 * (r * r + r * t + t * t));
        let mut vertices = Vec::with_capacity(sides * 2);
        let mut push_ring = |radius: f64, y: f64| {
            for index in 0..sides {
                let angle = std::f64::consts::TAU * (index as f64) / (sides as f64);
                vertices.push(Vec3::new(radius * angle.cos(), y, radius * angle.sin()));
            }
        };
        push_ring(bottom_radius, -com_height);
        push_ring(top_radius, height - com_height);
        let mut faces = vec![(0..sides).collect::<Vec<usize>>()];
        faces.push((sides..(2 * sides)).collect::<Vec<usize>>());
        for index in 0..sides {
            let next = (index + 1) % sides;
            faces.push(vec![index, next, sides + next, sides + index]);
        }
        (vertices, faces, com_height)
    }

    #[test]
    fn free_fall_uses_semi_implicit_euler() {
        let body = make_body([0.0, 10.0, 0.0], [0.5, 0.5, 0.5], 2.0);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run(body, &[], &params, 120);
        let pos = xyz(&state, 0, 0);
        let velocity = xyz(&state, 0, 10);
        assert!((pos[1] - 5.054).abs() < 0.03, "y={}", pos[1]);
        assert!((velocity[1] + 9.81).abs() < 0.03, "vy={}", velocity[1]);
        assert_eq!(state[20], 0.0, "free-falling body must not sleep");
    }

    #[test]
    fn box_falls_onto_ground_and_sleeps_at_rest() {
        let body = make_body([0.0, 1.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run(body, &ground, &params, 600);
        let pos = xyz(&state, 0, 0);
        let velocity = xyz(&state, 0, 10);
        assert!((pos[1] - 0.5).abs() < 0.03, "resting y={}", pos[1]);
        assert!(velocity[1].abs() < 0.02, "resting vy={}", velocity[1]);
        assert!(state[20] > 0.5, "resting body should sleep: {:?}", &state[0..24]);
    }

    #[test]
    fn restitution_makes_a_dropped_box_bounce() {
        let mut body = make_body([0.0, 2.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        body[17] = 0.8;
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let mut state = body;
        let mut hit = false;
        let mut highest_after_hit = 0.0_f32;
        for _ in 0..600 {
            state = step_arrays(&state, &ground, &params).unwrap();
            let y = state[1];
            let vy = state[11];
            if vy > 0.2 {
                hit = true;
            }
            if hit {
                highest_after_hit = highest_after_hit.max(y);
            }
        }
        assert!(hit, "box should rebound upwards");
        assert!(highest_after_hit > 1.2, "bounce apex too low: {highest_after_hit}");
    }

    #[test]
    fn bounce_apex_matches_restitution_and_does_not_gain_energy() {
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        for (restitution, expected_apex_center) in [(0.2_f32, 0.7_f32), (0.5, 1.75), (0.8, 3.7), (1.0, 5.5)] {
            let mut body = make_body([0.0, 5.5, 0.0], [0.5, 0.5, 0.5], 1.0);
            body[17] = restitution;
            let mut state = body;
            let mut hit = false;
            let mut apex = 0.0_f32;
            for _ in 0..480 {
                state = step_arrays(&state, &ground, &params).unwrap();
                if state[11] > 0.1 {
                    hit = true;
                }
                if hit {
                    apex = apex.max(state[1]);
                }
            }
            assert!(hit, "restitution={restitution} should bounce");
            let tolerance = if restitution > 0.9 { 1.0 } else { 0.6 };
            assert!((apex - expected_apex_center).abs() < tolerance,
                "e={restitution} apex center={apex}, expected about {expected_apex_center}");
            assert!(apex < 5.5 + tolerance, "e={restitution} gained energy: apex={apex}");
        }
    }

    #[test]
    fn analytic_sphere_does_not_collide_like_its_bounding_box() {
        // 世界小方柱的最近角在 (0.4, 0.4, 0)，距原点约 0.566 > 0.5：解析球不应碰撞；
        // 同一尺寸的 OBB 立方体代理在 x/y 轴上的投影重叠 0.1，会被推开。
        let pillar = world_box([0.4, 0.4, -1.0], [0.9, 0.9, 1.0]);
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let sphere = make_sphere([0.0, 0.0, 0.0], 0.5, 1.0);
        let sphere_out = run(sphere, &pillar, &params, 1);
        assert_eq!([sphere_out[0], sphere_out[1], sphere_out[2]], [0.0, 0.0, 0.0],
            "analytic sphere must ignore bounding-box corner overlap");
        assert_eq!([sphere_out[10], sphere_out[11], sphere_out[12]], [0.0, 0.0, 0.0]);

        let proxy_box = make_body([0.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let box_out = run(proxy_box, &pillar, &params, 1);
        let moved = box_out[0].abs() + box_out[1].abs();
        assert!(moved > 1.0e-4, "OBB proxy should be pushed out of the pillar, moved={moved}");
    }

    #[test]
    fn sphere_sphere_collision_uses_radius_and_center_normal() {
        let mut a = make_sphere([-1.0, 0.0, 0.0], 0.5, 1.0);
        let mut b = make_sphere([1.0, 0.0, 0.0], 0.5, 1.0);
        a[10] = 1.0;
        b[10] = -1.0;
        a[17] = 0.8;
        b[17] = 0.8;
        a[18] = 0.0;
        b[18] = 0.0;
        let state = run([a, b].concat(), &[], &make_params([0.0, 0.0, 0.0], 0.0, 0.0), 144);
        let va = state[10];
        let vb = state[BODY_STRIDE + 10];
        assert!((va + 0.8).abs() < 0.08, "sphere A vx={va}");
        assert!((vb - 0.8).abs() < 0.08, "sphere B vx={vb}");
    }

    #[test]
    fn analytic_sphere_rests_and_sleeps_on_coplanar_ground() {
        let seam = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 0.0]),
            world_box([0.0, -1.0, -1.0], [1.0, 0.0, 0.0]),
            world_box([-1.0, -1.0, 0.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -1.0, 0.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        let mut sphere = make_sphere([0.0, 2.0, 0.0], 0.5, 1.0);
        sphere[17] = 0.2;
        sphere[18] = 0.5;
        let state = run(sphere, &seam, &make_params([0.0, -9.81, 0.0], 0.0, 0.0), 600);
        assert!((state[1] - 0.5).abs() < 0.03, "sphere resting y={}", state[1]);
        assert!(state[20] > 0.5, "sphere should sleep at rest");
    }

    #[test]
    fn compound_collider_uses_parts_not_bounding_box() {
        // 复合体由 x=±0.75 的两个小盒组成，中间 x∈[-0.5,0.5] 是空的；
        // 世界方柱位于中间空隙正下方。包围盒代理会停在柱顶，复合碰撞体应直接穿过。
        let mut body = make_body([0.0, 1.5, 0.0], [1.0, 0.25, 0.25], 1.0);
        body[17] = 0.0;
        body[18] = 0.0;
        body[21] = 2.0;
        body[22] = 0.0;
        body[23] = 2.0;
        let parts = [
            -0.75, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0,
             0.75, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0,
        ];
        let pillar = world_box([-0.2, -1.0, -0.2], [0.2, 0.0, 0.2]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run_with_parts(body, &pillar, &parts, &params, 120);
        assert!(state[1] < -1.0,
            "compound body should pass through the gap, y={} (bounding-box proxy would rest at 0.25)", state[1]);
    }

    #[test]
    fn static_body_blocks_dynamic_body_without_moving() {
        let mut fixed = make_body([0.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        fixed[17] = 0.8;
        fixed[18] = 0.0;
        fixed[24] = 1.0;
        let mut moving = make_body([-1.5, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        moving[10] = 2.0;
        moving[17] = 0.8;
        moving[18] = 0.0;
        let state = run([fixed, moving].concat(), &[],
            &make_params([0.0, 0.0, 0.0], 0.0, 0.0), 120);
        assert_eq!([state[0], state[1], state[2]], [0.0, 0.0, 0.0], "static body must not move");
        assert_eq!([state[10], state[11], state[12]], [0.0, 0.0, 0.0], "static body must not gain velocity");
        let moving_vx = state[BODY_STRIDE + 10];
        assert!(moving_vx < -0.2, "dynamic body should rebound from static body, vx={moving_vx}");
        assert!(state[BODY_STRIDE + 0] < -1.0, "dynamic body should move back, x={}", state[BODY_STRIDE]);
    }

    #[test]
    fn adjacent_world_blocks_do_not_multiply_position_correction() {
        // 刚体穿透地面 0.1 m，且同时压住四块共面方块（接触缝）。位置修正应对同一法线方向
        // 只生效一次：结果应与一整块大地面的修正一致，而不是被四块方块各顶一次。
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let single = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let seam = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 0.0]),
            world_box([0.0, -1.0, -1.0], [1.0, 0.0, 0.0]),
            world_box([-1.0, -1.0, 0.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -1.0, 0.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        let make = || {
            let mut body = make_body([0.0, 0.4, 0.0], [0.5, 0.5, 0.5], 1.0);
            body[17] = 0.0;
            body[18] = 0.0;
            body
        };
        let single_state = run(make(), &single, &params, 1);
        let seam_state = run(make(), &seam, &params, 1);
        let single_y = single_state[1];
        let seam_y = seam_state[1];
        assert!(single_y > 0.45 && single_y < 0.5, "single correction y={single_y}");
        assert!((seam_y - single_y).abs() < 1.0e-4,
            "four coplanar blocks must correct like one plane: seam_y={seam_y}, single_y={single_y}");
    }

    #[test]
    fn equal_masses_exchange_velocity_with_restitution() {
        let mut a = make_body([-1.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let mut b = make_body([1.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        a[10] = 1.0;
        b[10] = -1.0;
        a[17] = 0.8;
        b[17] = 0.8;
        a[18] = 0.0;
        b[18] = 0.0;
        let mut state = [a, b].concat();
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        for _ in 0..144 {
            state = step_arrays(&state, &[], &params).unwrap();
        }
        let va = state[10];
        let vb = state[BODY_STRIDE + 10];
        assert!((va + 0.8).abs() < 0.08, "va={va}");
        assert!((vb - 0.8).abs() < 0.08, "vb={vb}");
    }

    #[test]
    fn heavier_box_keeps_momentum_after_inelastic_collision() {
        let mut a = make_body([-1.0, 0.0, 0.0], [0.5, 0.5, 0.5], 10.0);
        let mut b = make_body([1.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        a[10] = 1.0;
        b[10] = 0.0;
        a[17] = 0.0;
        b[17] = 0.0;
        a[18] = 0.0;
        b[18] = 0.0;
        let mut state = [a, b].concat();
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        for _ in 0..144 {
            state = step_arrays(&state, &[], &params).unwrap();
        }
        let va = state[10];
        let vb = state[BODY_STRIDE + 10];
        let expected = 10.0 / 11.0;
        assert!((va - expected).abs() < 0.08, "va={va} expected={expected}");
        assert!((vb - expected).abs() < 0.08, "vb={vb} expected={expected}");
        let momentum = 10.0 * va + 1.0 * vb;
        assert!((momentum - 10.0).abs() < 0.5, "momentum={momentum}");
    }

    #[test]
    fn tilted_box_landing_generates_angular_velocity() {
        let mut body = make_body([0.0, 1.2, 0.0], [0.5, 0.5, 0.5], 1.0);
        let half_angle = 15f32.to_radians();
        body[3] = 0.0;
        body[4] = 0.0;
        body[5] = half_angle.sin();
        body[6] = half_angle.cos();
        body[17] = 0.2;
        body[18] = 0.6;
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let mut state = body;
        let mut max_angular = 0.0_f32;
        for _ in 0..360 {
            state = step_arrays(&state, &ground, &params).unwrap();
            let magnitude = (state[13] * state[13] + state[14] * state[14] + state[15] * state[15]).sqrt();
            max_angular = max_angular.max(magnitude);
        }
        assert!(max_angular > 0.2, "expected corner impact torque, max omega={max_angular}");
    }

    #[test]
    fn sliding_friction_respects_coulomb_limit() {
        // 方块贴着地面以 4 m/s 水平滑动。μ = sqrt(0.5 * 0.8) ≈ 0.632，理论减速度 ≈ 6.2 m/s²，
        // 0.5 s 后速度仍应约 0.9 m/s。修复前的求解器每轮重复施加一份 μ·Fn，会立即把速度磨到 0。
        let mut body = make_body([0.0, 0.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        body[10] = 4.0;
        body[17] = 0.0;
        body[18] = 0.5;
        let ground = world_box([-20.0, -1.0, -20.0], [20.0, 0.0, 20.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run(body, &ground, &params, 60);
        let vx = state[10];
        assert!(vx > 0.35 && vx < 1.7, "sliding vx after 0.5 s = {vx}, expected roughly 0.9");
        assert!(state[1] > 0.45 && state[1] < 0.55, "box should stay on the ground, y={}", state[1]);
    }

    #[test]
    fn two_box_stack_comes_to_rest() {
        let bottom = make_body([0.0, 0.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        let mut top = make_body([0.0, 1.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        top[18] = 0.6;
        let mut state = [bottom, top].concat();
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        for _ in 0..600 {
            state = step_arrays(&state, &ground, &params).unwrap();
        }
        let bottom_y = state[1];
        let top_y = state[BODY_STRIDE + 1];
        assert!((bottom_y - 0.5).abs() < 0.04, "bottom y={bottom_y}");
        assert!((top_y - 1.5).abs() < 0.06, "top y={top_y}");
        assert!(state[20] > 0.5, "bottom should sleep");
        assert!(state[BODY_STRIDE + 20] > 0.5, "top should sleep");
    }

    #[test]
    fn sleeping_body_wakes_when_hit() {
        // 一个休眠的盒子放在地面上，另一个盒子水平撞向它。
        let mut sleeper = make_body([0.0, 0.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        sleeper[17] = 0.0;
        sleeper[18] = 0.0;
        sleeper[20] = 1.0;
        sleeper[19] = 0.0;
        let mut projectile = make_body([-3.0, 0.5, 0.0], [0.5, 0.5, 0.5], 1.0);
        projectile[10] = 4.0;
        projectile[17] = 0.0;
        projectile[18] = 0.0;
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let mut state = [sleeper, projectile].concat();
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let mut woke = false;
        for _ in 0..240 {
            state = step_arrays(&state, &ground, &params).unwrap();
            if state[20] < 0.5 {
                woke = true;
            }
        }
        assert!(woke, "sleeping body should wake on contact");
        assert!(state[10] > 0.2, "sleeper should gain velocity, vx={}", state[10]);
    }

    #[test]
    fn fast_sphere_does_not_tunnel_thin_ground() {
        // 球半径 0.5，地面是厚 0.05 的薄板；-600 m/s 时单个 1/120 s 步会移动 5 m。
        // 没有连续碰撞时，第一步就会从 y=1.5 跳到 y=-3.5，直接越过薄板。
        let ground = world_box([-10.0, -0.05, -10.0], [10.0, 0.0, 10.0]);
        let mut sphere = make_sphere([0.0, 1.5, 0.0], 0.5, 1.0);
        sphere[11] = -600.0;
        sphere[17] = 0.0;
        sphere[18] = 0.0;
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let state = run(sphere, &ground, &params, 60);
        let y = state[1];
        assert!(y > 0.4, "fast sphere tunnelled through thin ground: y={y}");
        assert!(y < 0.75, "sphere should stop on the slab, y={y}");
    }

    #[test]
    fn fast_box_does_not_tunnel_thin_wall() {
        // 薄墙厚 0.05，位于 x=0..0.05；盒子以 +600 m/s 沿 x 撞向墙面。
        let wall = world_box([0.0, -5.0, -5.0], [0.05, 5.0, 5.0]);
        let mut body = make_body([-3.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        body[10] = 600.0;
        body[17] = 0.0;
        body[18] = 0.0;
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let state = run(body, &wall, &params, 60);
        let x = state[0];
        assert!(x < -0.4, "fast box tunnelled through thin wall: x={x}");
        assert!(x > -0.9, "box should stop near the wall, x={x}");
        assert!(state[10].abs() < 0.5, "normal speed should stop, vx={}", state[10]);
    }

    #[test]
    fn fast_compound_does_not_tunnel_thin_ground() {
        // 两个 0.5 m 小盒组成的复合体（x=±0.5），以 -600 m/s 冲向 0.05 m 薄板；
        // 两个子盒都应被薄板挡住，而不是整体穿过去。
        let ground = world_box([-10.0, -0.05, -10.0], [10.0, 0.0, 10.0]);
        let mut body = make_body([0.0, 1.5, 0.0], [1.0, 0.25, 0.25], 1.0);
        body[11] = -600.0;
        body[17] = 0.0;
        body[18] = 0.0;
        body[21] = 2.0;
        body[22] = 0.0;
        body[23] = 2.0;
        let parts = [
            -0.5, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0,
             0.5, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0,
        ];
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let state = run_with_parts(body, &ground, &parts, &params, 60);
        let y = state[1];
        assert!(y > 0.15, "fast compound tunnelled through thin ground: y={y}");
        assert!(y < 0.55, "compound should stop on the slab, y={y}");
    }

    #[test]
    fn fast_opposing_spheres_collide_instead_of_tunnelling() {
        // 两球各以 320 m/s 相向运动；一个固定步相对位移约 5.33 m。
        // 没有连续碰撞时，它们会在一两步内直接互换位置（4 m 间距、直径共 1 m）。
        let mut a = make_sphere([-2.0, 0.0, 0.0], 0.5, 1.0);
        let mut b = make_sphere([2.0, 0.0, 0.0], 0.5, 1.0);
        a[10] = 320.0;
        b[10] = -320.0;
        a[17] = 0.8;
        b[17] = 0.8;
        a[18] = 0.0;
        b[18] = 0.0;
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let state = run([a, b].concat(), &[], &params, 30);
        let va = state[10];
        let vb = state[BODY_STRIDE + 10];
        assert!(va < -100.0, "sphere A should rebound left, vx={va}");
        assert!(vb > 100.0, "sphere B should rebound right, vx={vb}");
    }

    #[test]
    fn fast_sphere_does_not_tunnel_static_body() {
        // 静态刚体（薄板，厚 0.1 m）不在世界方块数组中，必须由刚体-刚体连续检测挡住。
        let mut fixed = make_body([0.0, 0.0, 0.0], [0.05, 5.0, 5.0], 1.0);
        fixed[24] = 1.0;
        fixed[17] = 0.0;
        fixed[18] = 0.0;
        let mut sphere = make_sphere([-3.0, 0.0, 0.0], 0.5, 1.0);
        sphere[10] = 600.0;
        sphere[17] = 0.0;
        sphere[18] = 0.0;
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let state = run([fixed, sphere].concat(), &[], &params, 60);
        let x = state[BODY_STRIDE];
        assert!(x < -0.35, "fast sphere tunnelled through static thin body: x={x}");
        assert!(x > -0.9, "sphere should stop near the static body, x={x}");
    }

    #[test]
    fn spinning_slender_box_does_not_miss_thin_floor() {
        // 细长盒以每固定步 36° 绕 Z 自转，扫过 y=0 的 0.05 m 薄板。
        // 离散采样角 0°、36°、72°、108°… 都避开接触角区间；只有连续扫掠才会在
        // 约 76° 处碰到薄板，产生线速度/角速度变化。
        let ground = world_box([-50.0, -0.05, -50.0], [50.0, 0.0, 50.0]);
        let mut rod = make_body([0.0, 1.95, 0.0], [2.0, 0.05, 0.05], 1.0);
        rod[17] = 0.0;
        rod[18] = 0.0;
        let initial_omega = 36.0_f32.to_radians() * 120.0;
        rod[15] = initial_omega;
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        let mut state = rod;
        let mut changed = false;
        for _ in 0..30 {
            state = step_arrays(&state, &ground, &params).expect("step should succeed");
            if (state[15] - initial_omega).abs() > 0.2
                || state[11].abs() > 0.05
                || state[1] > 2.05
            {
                changed = true;
                break;
            }
        }
        assert!(changed,
            "spinning rod should hit the thin floor via angular sweep: omega_z={}, vy={}, y={}",
            state[15], state[11], state[1]);
    }

    #[test]
    fn invalid_inputs_are_rejected() {
        let body = make_body([0.0, 0.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        assert!(step_arrays(&body[..BODY_STRIDE - 1], &[], &params).is_err());
        assert!(step_arrays(&body, &[0.0; 5], &params).is_err());
        assert!(step_arrays(&body, &[], &params[..PARAM_COUNT - 1]).is_err());

        let mut nan_body = body.clone();
        nan_body[0] = f32::NAN;
        assert!(step_arrays(&nan_body, &[], &params).is_err());

        let mut zero_mass = body.clone();
        zero_mass[16] = 0.0;
        assert!(step_arrays(&zero_mass, &[], &params).is_err());

        let mut zero_quat = body.clone();
        zero_quat[6] = 0.0;
        assert!(step_arrays(&zero_quat, &[], &params).is_err());

        let mut small_half = body.clone();
        small_half[7] = 0.0;
        assert!(step_arrays(&small_half, &[], &params).is_err());

        let mut bad_params = params.clone();
        bad_params[3] = 0.0;
        assert!(step_arrays(&body, &[], &bad_params).is_err());

        let bad_box = world_box([1.0, 0.0, 0.0], [0.0, 1.0, 1.0]);
        assert!(step_arrays(&body, &bad_box, &params).is_err());

        let mut bad_collider = body.clone();
        bad_collider[21] = 7.0;
        assert!(step_arrays(&bad_collider, &[], &params).is_err());

        let mut bad_compound = body.clone();
        bad_compound[21] = 2.0;
        bad_compound[22] = 0.0;
        bad_compound[23] = 1.0;
        assert!(step_arrays_with_parts(&bad_compound, &[], &[], &params).is_err());
        assert!(step_arrays_with_parts(&bad_compound, &[], &[0.0; 5], &params).is_err());
    }

    fn reject_hull_parts(parts: &[f32]) -> bool {
        let body = make_hull_body(
            [0.0, 1.0, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            parts,
            0.0,
            1.0,
        );
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        step_arrays_with_parts(&body, &[], parts, &params).is_err()
    }

    #[test]
    fn hull_part_decodes_and_steps_through_arrays() {
        let (vertices, faces) = box_mesh([0.5, 0.5, 0.5]);
        let parts = hull_record(&vertices, &faces);

        // 静止在 y=0 地面上的盒形凸包：4 点面接触、法线向上、以及类型/offset/count 编码。
        let touching = make_hull_body(
            [0.0, 0.5, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &parts,
            0.0,
            1.0,
        );
        let decoded_parts = decode_collider_parts(&parts).expect("valid hull records");
        assert_eq!(decoded_parts.len(), 1);
        assert!(matches!(decoded_parts[0], DecodedPart::Hull(_)));
        let decoded = decode_body(&touching, 0, &decoded_parts).expect("valid hull body");
        assert!(matches!(decoded.collider, Collider::Hull(_)));
        let world_parts = decoded.world_parts();
        assert_eq!(world_parts.len(), 1);
        let ground_obb =
            Obb::from_aabb(Vec3::new(-10.0, -1.0, -10.0), Vec3::new(10.0, 0.0, 10.0));
        let ground_shape = WorldShape::Obb(ground_obb);
        let manifold =
            collide_world_shapes(&ground_shape, &world_parts[0].shape).expect("touching hull collides");
        assert!(
            manifold.normal.dot(Vec3::UNIT_Y) > 0.999,
            "world→hull normal should point up: {:?}",
            manifold.normal
        );
        assert_eq!(
            manifold.contacts.len(),
            4,
            "hull-on-ground face contact must be a 4-point support: {:?}",
            manifold.contacts
        );

        // 完整数组步进：从 1 m 高处落下，最终在 y≈0.5 入睡且仍编码为类型 2 / 记录 0..1。
        let falling = make_hull_body(
            [0.0, 1.0, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &parts,
            0.0,
            1.0,
        );
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run_with_parts(falling, &ground, &parts, &params, 600);
        assert!((state[1] - 0.5).abs() < 0.03, "hull resting y={}", state[1]);
        assert!(state[20] > 0.5, "hull should sleep at rest: {:?}", &state[0..24]);
        assert_eq!(state[21], 2.0);
        assert_eq!(state[22], 0.0);
        assert_eq!(state[23], 1.0);

        // 与同尺寸 OBB 盒的落体结果一致。
        let obb_body = make_body([0.0, 1.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let obb_state = run(obb_body, &ground, &params, 600);
        assert!(
            (state[1] - obb_state[1]).abs() < 0.02,
            "box hull rest height {} should match OBB {}",
            state[1],
            obb_state[1]
        );
        assert!(
            (state[0] - obb_state[0]).abs() < 0.02 && (state[2] - obb_state[2]).abs() < 0.02,
            "box hull final position should match OBB"
        );
        assert_eq!(state[20] > 0.5, obb_state[20] > 0.5);
    }

    #[test]
    fn hull_decode_rejects_malformed_records() {
        let (vertices, faces) = box_mesh([0.5, 0.5, 0.5]);
        let valid = hull_record(&vertices, &faces);
        assert!(!reject_hull_parts(&valid), "sanity: valid hull must decode");

        // 旧测试的短数组 / 截断头部 / 截断记录体。
        for length in 1..7 {
            assert!(reject_hull_parts(&vec![0.0_f32; length]), "len={length} must be rejected");
        }
        for cut in 1..=8 {
            let mut truncated = valid.clone();
            truncated.truncate(valid.len() - cut);
            assert!(reject_hull_parts(&truncated), "truncating {cut} floats must be rejected");
        }
        // 尾部多余的不完整数据。
        let mut trailing = valid.clone();
        trailing.extend_from_slice(&[0.0, 0.0, 0.0]);
        assert!(reject_hull_parts(&trailing), "trailing data must be rejected");
        // 追加一条完整但未被任何刚体引用的合法 OBB 记录：视为多余数据。
        let mut unreferenced = valid.clone();
        unreferenced.extend_from_slice(&[0.0, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0]);
        assert!(
            reject_hull_parts(&unreferenced),
            "unreferenced trailing record must be rejected"
        );

        // 未知 kind。
        assert!(reject_hull_parts(&[0.0, 0.0, 0.0, 0.5, 0.5, 0.5, 7.0]));
        assert!(reject_hull_parts(&[0.0, 0.0, 0.0, 0.5, 0.5, 0.5, -1.0]));

        // 头部字段非有限 / 非法计数 / 非整数。
        let mut bad = valid.clone();
        bad[7] = f32::NAN; // 第一个顶点的 x
        assert!(reject_hull_parts(&bad), "NaN vertex must be rejected");
        let mut bad = valid.clone();
        bad[7 + 3 * 8 + 1] = 9.0; // 第一个面的第一个索引（越界）
        assert!(reject_hull_parts(&bad), "out-of-range face index must be rejected");
        let mut bad = valid.clone();
        bad[3] = 4.5; // nv 非整数
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[4] = 5.5; // nf 非整数
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[7 + 3 * 8] = 3.5; // 面顶点数非整数
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[7 + 3 * 8 + 1] = 1.5; // 面索引非整数
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[7 + 3 * 8] = 9.0; // 面顶点数 > nv
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[7 + 3 * 8] = 2.0; // 面顶点数 < 3
        assert!(reject_hull_parts(&bad));
        let mut bad = valid.clone();
        bad[0] = 1.0; // 凸包头部中心字段必须为零
        assert!(reject_hull_parts(&bad));
        // nv/nf 上限。
        let mut bad = valid.clone();
        bad[3] = 5000.0;
        assert!(reject_hull_parts(&bad), "nv > 4096 must be rejected");
        let mut bad = valid.clone();
        bad[4] = 5000.0;
        assert!(reject_hull_parts(&bad), "nf > 4096 must be rejected");

        // 非闭合 / 退化网格：少一个面。
        let mut open_faces = faces.clone();
        open_faces.pop();
        let open = hull_record(&vertices, &open_faces);
        assert!(reject_hull_parts(&open), "open hull mesh must be rejected");
        // 退化法线：所有顶点共面（且无法形成闭合体）。
        let flat_vertices = [
            [0.0_f32, 0.0, 0.0],
            [1.0, 0.0, 0.0],
            [0.0, 1.0, 0.0],
            [1.0, 1.0, 0.0],
        ];
        let flat_faces = vec![vec![0, 1, 2], vec![1, 3, 2]];
        assert!(reject_hull_parts(&hull_record(&flat_vertices, &flat_faces)));
        // 面索引越界。
        let mut bad_faces = faces.clone();
        bad_faces[0][0] = 8;
        assert!(reject_hull_parts(&hull_record(&vertices, &bad_faces)));

        // 凸包 + 其他部件混合（count=2）。
        let mut mixed = valid.clone();
        mixed.extend_from_slice(&[0.0, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0]);
        let mixed_body = make_hull_body(
            [0.0, 1.0, 0.0],
            [1.0, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &mixed,
            0.0,
            2.0,
        );
        let params = make_params([0.0, 0.0, 0.0], 0.0, 0.0);
        assert!(step_arrays_with_parts(&mixed_body, &[], &mixed, &params).is_err(),
            "hull mixed with box parts must be rejected");

        // 复合体引用范围越界（只有一个记录却引用 2 个）。
        let out_of_range = make_hull_body(
            [0.0, 1.0, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &valid,
            0.0,
            2.0,
        );
        assert!(step_arrays_with_parts(&out_of_range, &[], &valid, &params).is_err());
    }

    #[test]
    fn hull_hull_stack_comes_to_rest_and_sleeps() {
        let (vertices, faces) = box_mesh([0.5, 0.5, 0.5]);
        let parts = hull_record(&vertices, &faces);
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let bottom = make_hull_body(
            [0.0, 0.5, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &parts,
            0.0,
            1.0,
        );
        let mut top = make_hull_body(
            [0.0, 1.5, 0.0],
            [0.5, 0.5, 0.5],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &parts,
            0.0,
            1.0,
        );
        top[18] = 0.6;
        let params = make_params([0.0, -9.81, 0.0], 0.0, 0.0);
        let state = run_with_parts([bottom, top].concat(), &ground, &parts, &params, 600);
        let bottom_y = state[1];
        let top_y = state[BODY_STRIDE + 1];
        assert!((bottom_y - 0.5).abs() < 0.04, "bottom hull y={bottom_y}");
        assert!((top_y - 1.5).abs() < 0.06, "top hull y={top_y}");
        assert!(top_y > 1.2, "upper hull must not sink into the lower one: y={top_y}");
        assert!(state[20] > 0.5, "bottom hull should sleep");
        assert!(state[BODY_STRIDE + 20] > 0.5, "top hull should sleep");
    }

    #[test]
    fn hull_sphere_and_obb_dispatch_preserve_normal_direction() {
        let (vertices, faces) = box_mesh([0.5, 0.5, 0.5]);
        let vertices: Vec<Vec3> = vertices
            .iter()
            .map(|vertex| Vec3::new(vertex[0] as f64, vertex[1] as f64, vertex[2] as f64))
            .collect();
        let hull = Hull::from_mesh(vertices, faces).expect("box hull");
        let world = Arc::new(hull.to_world(Vec3::ZERO, Quat::IDENTITY.axes()));
        let shape = WorldShape::Hull(world);

        let sphere_above = WorldShape::Sphere {
            center: Vec3::new(0.0, 1.0, 0.0),
            radius: 0.6,
        };
        let manifold = collide_world_shapes(&shape, &sphere_above).expect("hull–sphere overlap");
        assert!(manifold.normal.dot(Vec3::UNIT_Y) > 0.999, "normal={:?}", manifold.normal);
        assert!((manifold.contacts[0].penetration - 0.1).abs() < 1.0e-6);
        assert!((manifold.contacts[0].point - Vec3::new(0.0, 0.5, 0.0)).length() < 1.0e-6);
        let reversed = collide_world_shapes(&sphere_above, &shape).expect("sphere–hull overlap");
        assert!(reversed.normal.dot(Vec3::UNIT_Y) < -0.999, "normal={:?}", reversed.normal);
        assert!((reversed.contacts[0].penetration - 0.1).abs() < 1.0e-6);

        let sphere_side = WorldShape::Sphere {
            center: Vec3::new(1.0, 0.0, 0.0),
            radius: 0.6,
        };
        let side = collide_world_shapes(&shape, &sphere_side).expect("hull–sphere side overlap");
        assert!(side.normal.dot(Vec3::UNIT_X) > 0.999, "normal={:?}", side.normal);
        assert!((side.contacts[0].penetration - 0.1).abs() < 1.0e-6);
        assert!((side.contacts[0].point - Vec3::new(0.5, 0.0, 0.0)).length() < 1.0e-6);
        let side_reversed = collide_world_shapes(&sphere_side, &shape).expect("sphere–hull side overlap");
        assert!(side_reversed.normal.dot(Vec3::UNIT_X) < -0.999);

        assert!(collide_world_shapes(
            &shape,
            &WorldShape::Sphere { center: Vec3::new(0.0, 2.0, 0.0), radius: 0.5 }
        )
        .is_none());

        let obb = WorldShape::Obb(Obb::from_aabb(
            Vec3::new(0.25, -0.5, -0.5),
            Vec3::new(1.25, 0.5, 0.5),
        ));
        let hull_to_obb = collide_world_shapes(&shape, &obb).expect("hull–OBB overlap");
        assert!(hull_to_obb.normal.dot(Vec3::UNIT_X) > 0.999, "normal={:?}", hull_to_obb.normal);
        assert_eq!(hull_to_obb.contacts.len(), 4, "contacts={:?}", hull_to_obb.contacts);
        let obb_to_hull = collide_world_shapes(&obb, &shape).expect("OBB–hull overlap");
        assert!(obb_to_hull.normal.dot(Vec3::UNIT_X) < -0.999, "normal={:?}", obb_to_hull.normal);
        assert_eq!(obb_to_hull.contacts.len(), 4);

        // hull–hull：法线从第一个参数指向第二个参数，交换顺序翻转。
        let other = WorldShape::Hull(Arc::new(hull.to_world(
            Vec3::new(0.75, 0.0, 0.0),
            Quat::IDENTITY.axes(),
        )));
        let hull_to_hull = collide_world_shapes(&shape, &other).expect("hull–hull overlap");
        assert!(hull_to_hull.normal.dot(Vec3::UNIT_X) > 0.999, "normal={:?}", hull_to_hull.normal);
        assert_eq!(hull_to_hull.contacts.len(), 4, "contacts={:?}", hull_to_hull.contacts);
        let hull_to_hull_reversed = collide_world_shapes(&other, &shape).expect("hull–hull overlap");
        assert!(
            hull_to_hull_reversed.normal.dot(Vec3::UNIT_X) < -0.999,
            "normal={:?}",
            hull_to_hull_reversed.normal
        );
    }

    #[test]
    fn rotated_box_hull_inertia_matches_rotated_diagonal() {
        let half = Vec3::new(0.7, 0.4, 0.25);
        let mass = 3.0;
        let rotation =
            Quat::from_axis_angle(Vec3::new(1.0, 2.0, 3.0).normalized(), 40f64.to_radians());
        let axes = rotation.axes();
        let (vertices, faces) = {
            let (base, faces) = box_mesh([half.x as f32, half.y as f32, half.z as f32]);
            let base: Vec<Vec3> = base
                .iter()
                .map(|vertex| Vec3::new(vertex[0] as f64, vertex[1] as f64, vertex[2] as f64))
                .collect();
            (base, faces)
        };
        let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| rotation.rotate(vertex)).collect();
        let hull = Hull::from_mesh(rotated, faces.clone()).expect("rotated box hull");
        let inertia = hull_inertia(&hull, mass, half);
        let rotation_matrix = Mat3::from_columns(axes);
        let diagonal = Mat3::from_diagonal(box_inertia(mass, half));
        let expected = rotation_matrix.mul(diagonal).mul(rotation_matrix.transpose());
        for i in 0..3 {
            for j in 0..3 {
                assert!(
                    (inertia.rows[i][j] - expected.rows[i][j]).abs() < 1.0e-7,
                    "entry ({i},{j}): got {} want {}",
                    inertia.rows[i][j],
                    expected.rows[i][j]
                );
            }
        }
        assert!(
            inertia.rows[0][1].abs() > 1.0e-3 && inertia.rows[0][2].abs() > 1.0e-3,
            "rotated box must have nonzero inertia products: {inertia:?}"
        );

        // 同一个张量既可由「网格已旋转 + 刚体无旋转」得到，也可由「网格未旋转 + 刚体旋转」
        // 通过世界系变换得到。
        let _body_local = Body::new(
            Vec3::ZERO,
            Quat::IDENTITY,
            half,
            Vec3::ZERO,
            Vec3::ZERO,
            mass,
            0.0,
            0.5,
            0.0,
            false,
            false,
            Collider::Hull(hull.clone()),
            0.0,
            1.0,
        );
        for i in 0..3 {
            for j in 0..3 {
                assert!((_body_local.inertia_local.rows[i][j] - expected.rows[i][j]).abs() < 1.0e-7);
            }
        }
        let flat_hull = Hull::from_mesh(vertices, faces).expect("axis-aligned box hull");
        let body = Body::new(
            Vec3::ZERO,
            rotation,
            half,
            Vec3::ZERO,
            Vec3::ZERO,
            mass,
            0.0,
            0.5,
            0.0,
            false,
            false,
            Collider::Hull(flat_hull),
            0.0,
            1.0,
        );
        let direction = Vec3::new(0.3, -0.7, 1.1);
        let got = body.inertia_world_apply(direction);
        let want = expected.mul_vec(direction);
        assert!((got - want).length() < 1.0e-7, "world inertia applied got={got:?} want={want:?}");
        let inverse_got = body.inverse_inertia_world_apply(got);
        assert!((inverse_got - direction).length() < 1.0e-7, "inverse inertia round trip");
    }

    #[test]
    fn icosahedron_hull_inertia_is_nearly_isotropic() {
        let (vertices, faces) = regular_icosahedron(1.0);
        let hull = Hull::from_mesh(vertices, faces).expect("icosahedron hull");
        let inertia = hull_inertia(&hull, 2.0, Vec3::new(1.0, 1.0, 1.0));
        let mean = inertia.trace() / 3.0;
        assert!(mean.is_finite() && mean > 0.0, "icosahedron inertia trace={mean}");
        for i in 0..3 {
            for j in 0..3 {
                if i == j {
                    assert!(
                        (inertia.rows[i][j] - mean).abs() < 1.0e-9 * mean,
                        "icosahedron inertia not isotropic: {inertia:?}"
                    );
                } else {
                    assert!(
                        inertia.rows[i][j].abs() < 1.0e-9 * mean,
                        "icosahedron inertia has off-diagonal: {inertia:?}"
                    );
                }
            }
        }
        // 均匀实体惯量应为正定：对角元满足三角不等式（任意两主惯量之和大于第三）。
        let diagonal = [inertia.rows[0][0], inertia.rows[1][1], inertia.rows[2][2]];
        for axis in 0..3 {
            let other = (axis + 1) % 3;
            let third = (axis + 2) % 3;
            assert!(diagonal[axis] < diagonal[other] + diagonal[third] + 1.0e-9);
        }
    }

    #[test]
    fn eccentric_compound_inertia_has_parallel_axis_products() {
        let parts = vec![
            LocalPart {
                center: Vec3::new(0.5, 0.25, 0.0),
                shape: LocalShape::Box { half: Vec3::new(0.3, 0.2, 0.1) },
            },
            LocalPart {
                center: Vec3::new(-0.2, 0.5, 0.4),
                shape: LocalShape::Box { half: Vec3::new(0.2, 0.15, 0.25) },
            },
            LocalPart {
                center: Vec3::new(0.1, -0.3, -0.2),
                shape: LocalShape::Sphere { radius: 0.15 },
            },
        ];
        let mass = 2.5;
        let fallback = Vec3::new(0.6, 0.6, 0.6);
        let got = compound_inertia(mass, &parts, fallback);

        // 独立逐项计算：各部件自身惯量 + m·(|d|² δij - di·dj)。
        let volumes: Vec<f64> = parts.iter().map(part_volume).collect();
        let total: f64 = volumes.iter().sum();
        let density = mass / total;
        let mut expected = Mat3::ZERO;
        for (part, volume) in parts.iter().zip(volumes.iter()) {
            let part_mass = density * volume;
            let local = match part.shape {
                LocalShape::Box { half } => box_inertia(part_mass, half),
                LocalShape::Sphere { radius } => {
                    let value = 0.4 * part_mass * radius * radius;
                    Vec3::new(value, value, value)
                }
            };
            expected = expected.add(Mat3::from_diagonal(local));
            let d = part.center;
            for i in 0..3 {
                for j in 0..3 {
                    let delta = if i == j { 1.0 } else { 0.0 };
                    expected.rows[i][j] += part_mass * (d.length_sq() * delta - d[i] * d[j]);
                }
            }
        }
        for i in 0..3 {
            for j in 0..3 {
                assert!(
                    (got.rows[i][j] - expected.rows[i][j]).abs() < 1.0e-12,
                    "compound inertia ({i},{j}): got {} want {}",
                    got.rows[i][j],
                    expected.rows[i][j]
                );
            }
        }
        assert!(
            got.rows[0][1].abs() > 1.0e-3 && got.rows[0][2].abs() > 1.0e-3 && got.rows[1][2].abs() > 1.0e-3,
            "eccentric compound must have nonzero inertia products: {got:?}"
        );
        // 惯性张量对称。
        for i in 0..3 {
            for j in 0..3 {
                assert!((got.rows[i][j] - got.rows[j][i]).abs() < 1.0e-15);
            }
        }

        // 对称双盒（x=±0.75）：惯量积为零，结果与原对角公式完全一致。
        let symmetric = vec![
            LocalPart {
                center: Vec3::new(-0.75, 0.0, 0.0),
                shape: LocalShape::Box { half: Vec3::new(0.25, 0.25, 0.25) },
            },
            LocalPart {
                center: Vec3::new(0.75, 0.0, 0.0),
                shape: LocalShape::Box { half: Vec3::new(0.25, 0.25, 0.25) },
            },
        ];
        let symmetric_inertia = compound_inertia(2.0, &symmetric, Vec3::new(1.0, 0.25, 0.25));
        let local = box_inertia(1.0, Vec3::new(0.25, 0.25, 0.25)); // 每个盒的质量为 1
        assert!((symmetric_inertia.rows[0][0] - 2.0 * local.x).abs() < 1.0e-12);
        assert!((symmetric_inertia.rows[1][1] - 2.0 * (local.y + 0.75 * 0.75)).abs() < 1.0e-12);
        assert!((symmetric_inertia.rows[2][2] - 2.0 * (local.z + 0.75 * 0.75)).abs() < 1.0e-12);
        for i in 0..3 {
            for j in 0..3 {
                if i != j {
                    assert!(symmetric_inertia.rows[i][j].abs() < 1.0e-12);
                }
            }
        }
    }

    fn icosahedron_edge_setup(radius: f64) -> (Hull, Quat, Vec3, Vec<Vec3>, Vec<Vec<usize>>) {
        let (vertices, faces) = regular_icosahedron(radius);
        let hull = Hull::from_mesh(vertices.clone(), faces.clone()).expect("icosahedron hull");
        let mut edge = (0usize, 1usize);
        let mut min_distance = f64::INFINITY;
        for i in 0..vertices.len() {
            for j in (i + 1)..vertices.len() {
                let distance = (vertices[i] - vertices[j]).length();
                if distance < min_distance {
                    min_distance = distance;
                    edge = (i, j);
                }
            }
        }
        let mut adjacent_normals = Vec::new();
        for face in &faces {
            if face.contains(&edge.0) && face.contains(&edge.1) {
                let a = vertices[face[0]];
                let b = vertices[face[1]];
                let c = vertices[face[2]];
                adjacent_normals.push((b - a).cross(c - a).normalized());
            }
        }
        assert_eq!(adjacent_normals.len(), 2);
        // 棱是最低特征 ⇔ 世界“上”方向 u 满足 -u 落在该棱的法锥（两相邻面外法线的正锥）内。
        let up = -(adjacent_normals[0] * 0.6 + adjacent_normals[1] * 0.4).normalized();
        let rotation = quat_from_to(up, Vec3::UNIT_Y);
        let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| rotation.rotate(vertex)).collect();
        let min_y = rotated.iter().map(|vertex| vertex.y).fold(f64::INFINITY, f64::min);
        let low: Vec<usize> = rotated
            .iter()
            .enumerate()
            .filter(|(_, vertex)| (vertex.y - min_y).abs() < 1.0e-9)
            .map(|(index, _)| index)
            .collect();
        assert_eq!(low.len(), 2, "an edge must be the unique support feature");
        assert!(low.contains(&edge.0) && low.contains(&edge.1));
        let position = Vec3::new(0.0, -min_y, 0.0);
        (hull, rotation, position, vertices, faces)
    }

    fn simulation_metrics(state: &[f32], initial: Quat, offset: usize) -> (f64, f64, Vec3, Quat) {
        let base = offset * BODY_STRIDE;
        let final_rotation = Quat::new(
            state[base + 3] as f64,
            state[base + 4] as f64,
            state[base + 5] as f64,
            state[base + 6] as f64,
        );
        let dot = (final_rotation.x * initial.x
            + final_rotation.y * initial.y
            + final_rotation.z * initial.z
            + final_rotation.w * initial.w)
            .abs()
            .clamp(0.0, 1.0);
        let tilt_degrees = 2.0 * dot.acos().to_degrees();
        let position = Vec3::new(
            state[base] as f64,
            state[base + 1] as f64,
            state[base + 2] as f64,
        );
        let angular_speed = Vec3::new(
            state[base + 13] as f64,
            state[base + 14] as f64,
            state[base + 15] as f64,
        )
        .length();
        (tilt_degrees, angular_speed, position, final_rotation)
    }

    #[test]
    fn icosahedron_edge_landing_falls_onto_a_face_and_sleeps() {
        let radius = 0.85_f64;
        let (hull, rotation, position, vertices, faces) = icosahedron_edge_setup(radius);
        let parts = hull_record(&to_f32_vertices(&vertices), &faces);
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let inradius = regular_icosahedron_inradius(&vertices, &faces);
        assert!(
            (inradius - radius * 0.794654).abs() < 1.0e-4,
            "test geometry sanity: inradius={inradius}"
        );

        // 初始棱着地：接触必须只来自最低两个顶点；接触凸包（线段）不包含质心投影。
        let world_hull = hull.to_world(position, rotation.axes());
        let ground_obb =
            Obb::from_aabb(Vec3::new(-10.0, -1.0, -10.0), Vec3::new(10.0, 0.0, 10.0));
        let manifold = collide_world_shapes(
            &WorldShape::Obb(ground_obb),
            &WorldShape::Hull(Arc::new(world_hull)),
        )
        .expect("edge landing should collide with the ground");
        assert_eq!(
            manifold.contacts.len(),
            2,
            "edge contact must be exactly two points: {:?}",
            manifold.contacts
        );
        assert!(
            manifold.normal.dot(Vec3::UNIT_Y) > 0.999,
            "ground→hull normal should be vertical: {:?}",
            manifold.normal
        );
        let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| rotation.rotate(vertex)).collect();
        let mut lowest: Vec<Vec3> = rotated.iter().map(|&vertex| vertex + position).collect();
        lowest.sort_by(|a, b| a.y.partial_cmp(&b.y).unwrap());
        assert!((lowest[0].y - lowest[1].y).abs() < 1.0e-9);
        assert!((lowest[1].y - lowest[2].y).abs() > 1.0e-3, "the two lowest vertices must form the edge");
        for contact in &manifold.contacts {
            let near_lowest = lowest[..2]
                .iter()
                .any(|vertex| (*vertex - contact.point).length() < 1.0e-4);
            assert!(
                near_lowest,
                "contact {:?} must be at one of the two lowest vertices",
                contact.point
            );
            assert!(contact.penetration < 1.0e-6);
        }
        let contact_2d: Vec<(f64, f64)> = manifold
            .contacts
            .iter()
            .map(|contact| (contact.point.x - position.x, contact.point.z - position.z))
            .collect();
        let distance_from_com = point_to_segment_distance_origin(contact_2d[0], contact_2d[1]);
        assert!(
            distance_from_com > 0.05,
            "COM projection must not lie on the edge contact segment (distance={distance_from_com})"
        );

        // 休眠门控：接触凸包不包含质心投影时，清醒刚体不得获得稳定支承。
        let decoded_parts = decode_collider_parts(&parts).expect("valid hull parts");
        let body_bytes = make_hull_body(
            [position.x as f32, position.y as f32, position.z as f32],
            [radius as f32; 3],
            1.0,
            quat_record(rotation),
            &parts,
            0.0,
            1.0,
        );
        let decoded_body = decode_body(&body_bytes, 0, &decoded_parts).expect("valid hull body");
        let support_contacts: Vec<(Vec3, Vec3)> = manifold
            .contacts
            .iter()
            .map(|contact| (manifold.normal, contact.point))
            .collect();
        assert!(
            !body_com_supported(&decoded_body, &support_contacts),
            "edge contact whose hull misses the COM projection must not permit sleep"
        );

        // 动力学：零初速、无额外扰动（0.6/0.4 法锥权重已使棱为唯一最低特征）。
        let mut state = body_bytes;
        state[17] = 0.05;
        state[18] = 0.5;
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.05, 0.1, 0.8, 0.05);
        let mut slept_at = None;
        for step in 0..2400 {
            state = step_arrays_with_parts(&state, &ground, &parts, &params).unwrap();
            if state[20] > 0.5 && slept_at.is_none() {
                slept_at = Some(step);
            }
        }
        let (tilt, angular_speed, final_position, final_rotation) =
            simulation_metrics(&state, rotation, 0);
        assert!(
            state[20] > 0.5 && slept_at.is_some(),
            "icosahedron should fall onto a face and sleep within 20 s (step 2400)"
        );
        assert!(
            (final_position.y - inradius).abs() < 0.02,
            "final center height {} should equal the inradius {}",
            final_position.y,
            inradius
        );
        // 棱支持 → 相邻面平放的转动角是法锥半角（≈20.9°）；0.6/0.4 权重下理论值为 16.7°。
        assert!(
            tilt >= 15.0,
            "icosahedron should noticeably rotate from edge pose to a face (tilt={tilt}°)"
        );
        let final_axes = final_rotation.axes();
        let up_local = Vec3::new(final_axes[0].y, final_axes[1].y, final_axes[2].y);
        let best_alignment = hull
            .faces
            .iter()
            .map(|face| face.normal.dot(-up_local))
            .fold(f64::NEG_INFINITY, f64::max);
        assert!(
            best_alignment > 0.9998,
            "one face normal must be vertical at rest (alignment={best_alignment})"
        );
        assert!(angular_speed < 0.01, "settled body should be at rest, |ω|={angular_speed}");
    }

    #[test]
    fn sharp_pyramid_and_cone_topple_from_apex_but_rest_on_base() {
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.05, 0.1, 0.8, 0.05);
        let height = 2.0_f64;
        let shapes: Vec<(&str, Vec<Vec3>, Vec<Vec<usize>>)> = vec![
            ("square_pyramid", square_pyramid_mesh(0.5, height).0, square_pyramid_mesh(0.5, height).1),
            ("cone16", polygonal_cone_mesh(16, 0.5, height).0, polygonal_cone_mesh(16, 0.5, height).1),
        ];
        for (label, vertices, faces) in shapes {
            let parts = hull_record(&to_f32_vertices(&vertices), &faces);
            let half_xz = vertices
                .iter()
                .map(|vertex| vertex.x.abs().max(vertex.z.abs()))
                .fold(0.0_f64, f64::max);
            let half_y = 0.75 * height; // 局部原点在质心：顶点 y∈[-h/4, 3h/4]

            // 底面朝下（直立）：4 点/16 点底面支撑，稳定并入眠。
            let mut upright_body = make_hull_body(
                [0.0, (height / 4.0) as f32, 0.0],
                [half_xz as f32, half_y as f32, half_xz as f32],
                1.0,
                [0.0, 0.0, 0.0, 1.0],
                &parts,
                0.0,
                1.0,
            );
            upright_body[17] = 0.05;
            upright_body[18] = 0.5;
            let upright_state = run_with_parts(upright_body, &ground, &parts, &params, 600);
            let (upright_tilt, _, upright_position, _) =
                simulation_metrics(&upright_state, Quat::IDENTITY, 0);
            assert!(
                upright_state[20] > 0.5,
                "{label}: base-down body should sleep: {:?}",
                &upright_state[0..24]
            );
            assert!(
                (upright_position.y - height / 4.0).abs() < 0.02,
                "{label}: base-down center y={}",
                upright_position.y
            );
            assert!(
                upright_tilt < 2.0,
                "{label}: base-down body must stay upright, tilt={upright_tilt}°"
            );

            // 尖顶朝下 + 1° 初始倾角（生产 ShapeTool 的确定性微小扰动），零初速。
            let flip = Quat::from_axis_angle(Vec3::UNIT_Z, std::f64::consts::PI);
            let initial = Quat::from_axis_angle(Vec3::UNIT_X, 1.0_f64.to_radians()).mul(flip);
            let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| initial.rotate(vertex)).collect();
            let min_y = rotated.iter().map(|vertex| vertex.y).fold(f64::INFINITY, f64::min);
            let max_abs_y = rotated
                .iter()
                .map(|vertex| vertex.y.abs())
                .fold(0.0_f64, f64::max);
            let position = Vec3::new(0.0, -min_y, 0.0);
            let mut inverted = make_hull_body(
                [position.x as f32, position.y as f32, position.z as f32],
                [half_xz as f32, max_abs_y as f32, half_xz as f32],
                1.0,
                quat_record(initial),
                &parts,
                0.0,
                1.0,
            );
            inverted[17] = 0.05;
            inverted[18] = 0.5;

            // 初始接触只有尖顶一个点，其投影偏移质心 → 不得被支撑门控冻结。
            let world_hull = Hull::from_mesh(vertices.clone(), faces.clone())
                .expect("valid sharp hull")
                .to_world(position, initial.axes());
            let ground_obb =
                Obb::from_aabb(Vec3::new(-10.0, -1.0, -10.0), Vec3::new(10.0, 0.0, 10.0));
            let manifold = collide_world_shapes(
                &WorldShape::Obb(ground_obb),
                &WorldShape::Hull(Arc::new(world_hull)),
            )
            .expect("tilted sharp shape should touch the ground at its tip");
            assert_eq!(
                manifold.contacts.len(),
                1,
                "{label}: apex contact should be a single point: {:?}",
                manifold.contacts
            );
            let decoded_parts = decode_collider_parts(&parts).expect("valid hull parts");
            let decoded_body =
                decode_body(&inverted, 0, &decoded_parts).expect("valid sharp hull body");
            assert!(
                !body_com_supported(&decoded_body, &[(manifold.normal, manifold.contacts[0].point)]),
                "{label}: single apex contact with COM projection outside must not permit sleep"
            );

            let mut state = inverted;
            for _ in 0..1200 {
                state = step_arrays_with_parts(&state, &ground, &parts, &params).unwrap();
            }
            let (tilt_from_upright, angular_speed, final_position, _) =
                simulation_metrics(&state, flip, 0);
            assert!(
                state[20] > 0.5,
                "{label}: inverted tip should topple and sleep within 10 s: {:?}",
                &state[0..24]
            );
            assert!(
                tilt_from_upright > 45.0,
                "{label}: inverted tip should fall over (tilt from upright={tilt_from_upright}°)"
            );
            assert!(
                final_position.y < 0.6,
                "{label}: fallen body center y={} should be low (resting on a side face)",
                final_position.y
            );
            assert!(angular_speed < 0.01, "{label}: fallen body should be at rest");
        }
    }

    #[test]
    fn frustum_tipping_threshold_matches_geometry_and_sleeps() {
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.05, 0.1, 0.8, 0.05);
        let height = 6.0_f64;
        let bottom_radius = 2.2_f64;
        let sides = 16usize;

        struct Case {
            top_radius: f64,
            tilt_degrees: f64,
            steps: usize,
            should_fall: bool,
        }
        // 均匀密度圆台顶面平放时的真实稳定阈值：atan(top_radius / COM 距顶面高度)。
        let cases = [
            Case { top_radius: 0.2, tilt_degrees: 0.0, steps: 600, should_fall: false },
            Case { top_radius: 0.2, tilt_degrees: 1.0, steps: 3000, should_fall: false },
            Case { top_radius: 0.5, tilt_degrees: 1.0, steps: 3000, should_fall: false },
            Case { top_radius: 0.2, tilt_degrees: 2.0, steps: 3600, should_fall: false },
            Case { top_radius: 0.5, tilt_degrees: 5.0, steps: 3600, should_fall: false },
            Case { top_radius: 0.05, tilt_degrees: 1.0, steps: 2400, should_fall: true },
            Case { top_radius: 0.2, tilt_degrees: 4.0, steps: 1800, should_fall: true },
            Case { top_radius: 0.5, tilt_degrees: 8.0, steps: 1800, should_fall: true },
        ];
        for case in cases {
            let (vertices, faces, com_height) =
                frustum_mesh(sides, case.top_radius, bottom_radius, height);
            let upright_height = height - com_height;
            let threshold = (case.top_radius / upright_height).atan().to_degrees();
            assert_eq!(
                case.tilt_degrees > threshold,
                case.should_fall,
                "test case r={} tilt={}° should bracket the geometric threshold {:.2}°",
                case.top_radius,
                case.tilt_degrees,
                threshold
            );
            let parts = hull_record(&to_f32_vertices(&vertices), &faces);
            let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
            let initial =
                Quat::from_axis_angle(Vec3::UNIT_X, case.tilt_degrees.to_radians()).mul(flip);
            let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| initial.rotate(vertex)).collect();
            let min_y = rotated.iter().map(|vertex| vertex.y).fold(f64::INFINITY, f64::min);
            let max_abs_y = rotated
                .iter()
                .map(|vertex| vertex.y.abs())
                .fold(0.0_f64, f64::max);
            let half_xz = bottom_radius; // 底面半径即局部 x/z 最大绝对坐标
            let mut body = make_hull_body(
                [0.0, (-min_y) as f32, 0.0],
                [half_xz as f32, max_abs_y as f32, half_xz as f32],
                1.0,
                quat_record(initial),
                &parts,
                0.0,
                1.0,
            );
            body[17] = 0.05;
            body[18] = 0.5;
            let mut state = body;
            let mut slept_at = None;
            for step in 0..case.steps {
                state = step_arrays_with_parts(&state, &ground, &parts, &params).unwrap();
                if state[20] > 0.5 && slept_at.is_none() {
                    slept_at = Some(step);
                }
            }
            let (tilt_from_upright, angular_speed, position, _) =
                simulation_metrics(&state, flip, 0);
            assert!(
                state[20] > 0.5 && slept_at.is_some(),
                "frustum r={} tilt={}°: expected asleep within {} steps (threshold {:.2}°)",
                case.top_radius,
                case.tilt_degrees,
                case.steps,
                threshold
            );
            assert!(angular_speed < 0.01, "settled frustum should be at rest");
            if case.should_fall {
                assert!(
                    tilt_from_upright > 45.0,
                    "frustum r={} tilt={}° (> threshold {:.2}°) should topple: tilt={tilt_from_upright}°",
                    case.top_radius,
                    case.tilt_degrees,
                    threshold
                );
                assert!(
                    position.y < 2.5,
                    "toppled frustum r={} should lie on its side: y={}",
                    case.top_radius,
                    position.y
                );
            } else {
                assert!(
                    tilt_from_upright < 2.0,
                    "frustum r={} tilt={}° (< threshold {:.2}°) should recover upright: tilt={tilt_from_upright}°",
                    case.top_radius,
                    case.tilt_degrees,
                    threshold
                );
                assert!(
                    (position.y - upright_height).abs() < 0.02,
                    "upright frustum r={} center y={} expected {}",
                    case.top_radius,
                    position.y,
                    upright_height
                );
            }
        }
    }

    /// 审计反例：薄板（半尺寸 10×0.6×10）完整包含小盒（0.05×0.3×0.3）时，
    /// SAT 必须选择最小平移轴（Y 或 Z、0.9 m），而不是内体自身最窄的 X（10.05 m）。
    #[test]
    fn contained_hull_reports_minimal_translation_axis() {
        let (av, af) = box_mesh([10.0, 0.6, 10.0]);
        let (bv, bf) = box_mesh([0.05, 0.3, 0.3]);
        let a = Hull::from_mesh(
            av.iter().map(|v| Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)).collect(),
            af,
        )
        .expect("slab hull");
        let b = Hull::from_mesh(
            bv.iter().map(|v| Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)).collect(),
            bf,
        )
        .expect("small box hull");
        let aw = a.to_world(Vec3::ZERO, Quat::IDENTITY.axes());
        let bw = b.to_world(Vec3::ZERO, Quat::IDENTITY.axes());
        let m = collide_hull_hull(&aw, &bw).expect("contained body must produce a manifold");
        let max_pen = m.contacts.iter().map(|c| c.penetration).fold(0.0_f64, f64::max);
        assert!(
            (max_pen - 0.9).abs() < 1.0e-6,
            "minimal exit is 0.9 along Y/Z, got penetration {max_pen}, normal {:?}",
            m.normal
        );
        assert!(
            m.normal.y.abs() > 0.999 || m.normal.z.abs() > 0.999,
            "normal should be Y or Z, got {:?}",
            m.normal
        );
    }

    /// 审计反例：正四面体的最小宽度（2，沿对边方向）小于面法线方向的宽度（4/√3≈2.309）。
    /// `ccd_width_lower_bound` 必须取保守下界（内切球直径 2/√3≈1.155），否则 CCD 会在
    /// 某些方向高估厚度而漏检。
    #[test]
    fn ccd_width_lower_bound_never_exceeds_true_thin_width() {
        let verts = [
            [1.0_f32, 1.0, 1.0],
            [1.0, -1.0, -1.0],
            [-1.0, 1.0, -1.0],
            [-1.0, -1.0, 1.0],
        ];
        let faces = vec![vec![0, 2, 1], vec![0, 1, 3], vec![0, 3, 2], vec![1, 2, 3]];
        let parts = hull_record(&verts, &faces);
        let decoded = decode_collider_parts(&parts).expect("valid tetrahedron hull");
        let data = make_hull_body(
            [0.0, 0.0, 0.0],
            [1.0, 1.0, 1.0],
            1.0,
            [0.0, 0.0, 0.0, 1.0],
            &parts,
            0.0,
            1.0,
        );
        let body = decode_body(&data, 0, &decoded).expect("tetrahedron body");
        let bound = ccd_width_lower_bound(&body);
        assert!(bound > 0.0, "bound must be positive");
        assert!(
            bound <= 2.0 + 1.0e-9,
            "bound {bound} must not exceed the true minimal width 2.0"
        );
        let dirs = [
            Vec3::UNIT_X,
            Vec3::UNIT_Y,
            Vec3::UNIT_Z,
            Vec3::new(1.0, 1.0, 0.0).normalized(),
            Vec3::new(1.0, 0.0, 1.0).normalized(),
            Vec3::new(0.0, 1.0, 1.0).normalized(),
            Vec3::new(1.0, 1.0, 1.0).normalized(),
        ];
        for dir in dirs {
            let projections: Vec<f64> = verts
                .iter()
                .map(|v| dir.dot(Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)))
                .collect();
            let max = projections.iter().cloned().fold(f64::NEG_INFINITY, f64::max);
            let min = projections.iter().cloned().fold(f64::INFINITY, f64::min);
            let width = max - min;
            assert!(
                bound <= width + 1.0e-9,
                "bound {bound} exceeds width {width} along {dir:?}"
            );
        }
    }

    /// 审计反例 audit_10：实心棱锥内偏上的小盒（质心在棱锥质心上方）最短退出是向下 2.0 m，
    /// 而不是朝质心方向向上 4.4 m；法线必须由 t_plus/t_minus 决定。
    #[test]
    fn contained_off_center_uses_shortest_exit_direction() {
        // 局部原点为质心 y=0：底 y=-1.5（[-10,10]^2），顶点 (0,4.5,0)。
        let vertices = vec![
            Vec3::new(-10.0, -1.5, -10.0),
            Vec3::new(10.0, -1.5, -10.0),
            Vec3::new(10.0, -1.5, 10.0),
            Vec3::new(-10.0, -1.5, 10.0),
            Vec3::new(0.0, 4.5, 0.0),
        ];
        let faces = vec![
            vec![0, 1, 2, 3],
            vec![0, 4, 1],
            vec![1, 4, 2],
            vec![2, 4, 3],
            vec![3, 4, 0],
        ];
        let pyramid = Hull::from_mesh(vertices, faces).expect("pyramid hull");
        let (bv, bf) = box_mesh([0.2, 0.2, 0.2]);
        let box_hull = Hull::from_mesh(
            bv.iter().map(|v| Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)).collect(),
            bf,
        )
        .expect("small box hull");
        // 世界系：棱锥质心 y=1.5（底 y=0），小盒中心 y=1.8（完全在棱锥内）。
        let a = pyramid.to_world(Vec3::new(0.0, 1.5, 0.0), Quat::IDENTITY.axes());
        let b = box_hull.to_world(Vec3::new(0.0, 1.8, 0.0), Quat::IDENTITY.axes());
        let m = collide_hull_hull(&a, &b).expect("contained box must produce a manifold");
        let max_pen = m.contacts.iter().map(|c| c.penetration).fold(0.0_f64, f64::max);
        assert!(m.normal.y < -0.999, "expected exit toward -Y, got normal {:?}", m.normal);
        assert!((max_pen - 2.0).abs() < 1.0e-6, "expected 2.0 m exit, got {max_pen}");
    }

    /// 审计反例 audit_03：绕 Z 转 2e-6 rad 的长盒与轴对齐长盒沿旋转后的 X 轴分离 2e-5 m。
    /// 量化 key 相同的近平行轴不得被误去重，否则会产生虚假接触。
    #[test]
    fn near_parallel_axes_are_not_merged_into_false_contact() {
        let (av, af) = box_mesh([1.0, 10.0, 10.0]);
        let a = Hull::from_mesh(
            av.iter().map(|v| Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)).collect(),
            af.clone(),
        )
        .expect("box A");
        let b = Hull::from_mesh(
            av.iter().map(|v| Vec3::new(v[0] as f64, v[1] as f64, v[2] as f64)).collect(),
            af,
        )
        .expect("box B");
        let aw = a.to_world(Vec3::ZERO, Quat::IDENTITY.axes());
        let rotation = Quat::from_axis_angle(Vec3::UNIT_Z, 2.0e-6);
        let bw = b.to_world(Vec3::new(2.0, 20.000002, 0.0), rotation.axes());
        assert!(
            collide_hull_hull(&aw, &bw).is_none(),
            "boxes separated by ~2e-5 m along B's rotated X axis must not produce a contact"
        );
    }

    /// 取轨迹中第 `sample` 个样本（`1 + 13 * body_count` 个 f32：时间分数 + 每刚体字段）。
    fn traced_sample(trace: &[f32], body_count: usize, sample: usize) -> &[f32] {
        let stride = 1 + TRACE_BODY_STRIDE * body_count;
        let start = 1 + sample * stride;
        &trace[start..start + stride]
    }

    /// 取一个轨迹样本中第 `body_index` 个刚体的 13 个字段
    /// （位置 3 + 四元数 4 + 线速度 3 + 角速度 3）。
    fn traced_body_fields(sample: &[f32], body_index: usize) -> &[f32] {
        let start = 1 + TRACE_BODY_STRIDE * body_index;
        &sample[start..start + TRACE_BODY_STRIDE]
    }

    /// 从 `BODY_STRIDE` 布局的最终状态取出与轨迹样本对应的 13 个字段。
    fn state_body_fields(state: &[f32], body_index: usize) -> [f32; TRACE_BODY_STRIDE] {
        let base = body_index * BODY_STRIDE;
        let mut fields = [0.0_f32; TRACE_BODY_STRIDE];
        fields[0..3].copy_from_slice(&state[base..base + 3]);
        fields[3..7].copy_from_slice(&state[base + 3..base + 7]);
        fields[7..10].copy_from_slice(&state[base + 10..base + 13]);
        fields[10..13].copy_from_slice(&state[base + 13..base + 16]);
        fields
    }

    /// 逐位比较最终状态（要求误差严格为 0，而不是近似相等）。
    fn assert_states_bitwise_equal(left: &[f32], right: &[f32]) {
        assert_eq!(left.len(), right.len(), "state lengths differ");
        for (index, (a, b)) in left.iter().zip(right.iter()).enumerate() {
            assert_eq!(
                a.to_bits(),
                b.to_bits(),
                "state[{index}] differs: {a} vs {b}"
            );
        }
    }

    /// 轨迹基础语义：无接触自由落体（两个刚体，其中 body 1 输入了未归一化四元数和非零
    /// 线/角速度）时 traced 与普通步进逐位一致；样本数恰为 2（初始 + 1 个子步）；
    /// time_fraction 0→1；首样本等于输入解码后的状态；末样本 13 字段与最终输出一致。
    #[test]
    fn traced_free_fall_records_start_and_end_and_is_bitwise_identical() {
        let mut body_a = make_body([0.0, 10.0, 0.0], [0.5, 0.5, 0.5], 2.0);
        body_a[11] = -1.0; // 已有一点下落速度，仍无接触
        let mut body_b = make_body([3.0, 8.0, 0.0], [0.25, 0.25, 0.25], 1.5);
        body_b[5] = 1.0;
        body_b[6] = 1.0; // 未归一化输入：解码后应为 (0, 0, 1/√2, 1/√2)
        body_b[10] = 0.5;
        body_b[13] = 0.25;
        body_b[15] = 1.0;
        let bodies = [body_a, body_b].concat();
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let body_count = 2usize;
        let stride = 1 + TRACE_BODY_STRIDE * body_count;
        let mut trace = vec![0.0_f32; 1 + 2 * stride];

        let plain = step_arrays_with_parts(&bodies, &[], &[], &params).expect("plain free fall");
        let (state, sample_count) =
            step_arrays_with_parts_traced(&bodies, &[], &[], &params, &mut trace)
                .expect("traced free fall");
        assert_states_bitwise_equal(&state, &plain);
        assert_eq!(
            sample_count, 2,
            "free fall should be the initial sample + one CCD substep"
        );
        assert_eq!(trace[0], 2.0);
        let first = traced_sample(&trace, body_count, 0);
        let last = traced_sample(&trace, body_count, 1);
        assert_eq!(first[0], 0.0, "sample 0 time fraction must be 0");
        assert_eq!(last[0], 1.0, "sample 1 time fraction must be 1");

        // 首样本 = 输入 body 解码后的状态（body_b 的四元数应已被归一化）。
        let (decoded, _, _) =
            decode_step_inputs(&bodies, &[], &[], &params).expect("decode valid inputs");
        assert_eq!(decoded.len(), body_count);
        for (index, body) in decoded.iter().enumerate() {
            let fields = traced_body_fields(first, index);
            let expected = [
                body.position.x as f32,
                body.position.y as f32,
                body.position.z as f32,
                body.rotation.x as f32,
                body.rotation.y as f32,
                body.rotation.z as f32,
                body.rotation.w as f32,
                body.linear_velocity.x as f32,
                body.linear_velocity.y as f32,
                body.linear_velocity.z as f32,
                body.angular_velocity.x as f32,
                body.angular_velocity.y as f32,
                body.angular_velocity.z as f32,
            ];
            assert_eq!(
                fields, &expected[..],
                "start sample of body {index} must equal the decoded input state"
            );
        }
        let start_b = traced_body_fields(first, 1);
        let quaternion_norm = (start_b[3].powi(2)
            + start_b[4].powi(2)
            + start_b[5].powi(2)
            + start_b[6].powi(2))
        .sqrt();
        assert!(
            (quaternion_norm - 1.0).abs() < 1.0e-6,
            "trace quaternion must be normalized (input was (0,0,1,1)), norm={quaternion_norm}"
        );

        // 末样本 = 最终状态（位置/四元数/线速度/角速度）。
        for index in 0..body_count {
            let fields = traced_body_fields(last, index);
            let expected = state_body_fields(&state, index);
            assert_eq!(
                fields, &expected[..],
                "last sample of body {index} must equal the final state"
            );
        }
    }

    /// 高速反弹（解析球 r=0.2、v0=-50 m/s、零阻尼、恢复 1、薄地面 y∈[-0.05,0]、dt=1/120）：
    /// 单次固定步内 CCD 拆成多个子步，轨迹同时包含下落、接触和反弹上升。
    /// 真实子步轨迹的最小间隙 min(球心 y - r) ≈ -0.002 m（≤ 0.01 m，确实经过接触），
    /// 而仅用首末样本做端点线性插值的间隙 ≈ 0.20 m（> 0.05 m）：端点插值会跳过接触点。
    /// 同时断言时间分数严格递增、末=1、相邻样本位移有界、末样本==最终状态、逐位等价。
    #[test]
    fn traced_high_speed_bounce_captures_ccd_contact_missed_by_endpoint_lerp() {
        let radius = 0.2_f64;
        for (acceleration_y, label) in [(-9.81_f32, "gravity"), (-30.0_f32, "accelerated")] {
            let mut sphere = make_sphere([0.0, 0.4, 0.0], radius as f32, 1.0);
            sphere[11] = -50.0;
            sphere[17] = 1.0; // restitution = 1
            sphere[18] = 0.0; // friction = 0
            let ground = world_box([-10.0, -0.05, -10.0], [10.0, 0.0, 10.0]);
            let params =
                make_params_full([0.0, acceleration_y, 0.0], DT, 0.0, 0.0, 0.0, 0.0);
            let plain = step_arrays(&sphere, &ground, &params).expect("plain step");
            let body_count = 1usize;
            let stride = 1 + TRACE_BODY_STRIDE * body_count;
            let mut trace = vec![0.0_f32; 1 + (1 + MAX_CCD_SUBSTEPS) * stride];
            let (state, sample_count) =
                step_arrays_with_parts_traced(&sphere, &ground, &[], &params, &mut trace)
                    .expect("traced step");
            assert_states_bitwise_equal(&state, &plain);
            assert!(
                sample_count > 2,
                "{label}: high-speed contact must split into multiple CCD substeps, got {sample_count}"
            );
            assert_eq!(trace[0] as usize, sample_count);
            assert!(sample_count <= 1 + MAX_CCD_SUBSTEPS);

            let mut previous_time = -1.0_f32;
            let mut previous_position = [0.0_f32; 3];
            let mut first_position = [0.0_f32; 3];
            let mut last_position = [0.0_f32; 3];
            let mut minimum_gap = f64::INFINITY;
            let mut minimum_gap_index = 0usize;
            let mut maximum_step = 0.0_f64;
            for sample_index in 0..sample_count {
                let sample = traced_sample(&trace, body_count, sample_index);
                let time_fraction = sample[0];
                assert!(
                    time_fraction > previous_time,
                    "{label}: time fractions must strictly increase (sample {sample_index}: {time_fraction} after {previous_time})"
                );
                assert!(
                    (0.0..=1.0).contains(&time_fraction),
                    "{label}: time fraction out of range: {time_fraction}"
                );
                previous_time = time_fraction;
                let fields = traced_body_fields(sample, 0);
                let position = [fields[0], fields[1], fields[2]];
                if sample_index == 0 {
                    first_position = position;
                }
                last_position = position;
                let gap = fields[1] as f64 - radius;
                if gap < minimum_gap {
                    minimum_gap = gap;
                    minimum_gap_index = sample_index;
                }
                if sample_index > 0 {
                    let dx = (position[0] - previous_position[0]) as f64;
                    let dy = (position[1] - previous_position[1]) as f64;
                    let dz = (position[2] - previous_position[2]) as f64;
                    maximum_step = maximum_step.max((dx * dx + dy * dy + dz * dz).sqrt());
                }
                previous_position = position;
            }
            assert_eq!(trace[1], 0.0, "{label}: sample 0 time fraction must be 0");
            let last_sample = traced_sample(&trace, body_count, sample_count - 1);
            assert_eq!(
                last_sample[0], 1.0,
                "{label}: last time fraction must be 1"
            );
            // 真实子步轨迹经过接触：最小间隙 ≤ 0.01 m（实测约 -0.002 m）。
            assert!(
                minimum_gap <= 0.01,
                "{label}: traced CCD trajectory never reached contact (min gap {minimum_gap} m)"
            );
            assert!(
                minimum_gap > -0.05,
                "{label}: CCD trajectory penetrated unreasonably deep (min gap {minimum_gap} m)"
            );
            assert!(
                minimum_gap_index > 0 && minimum_gap_index + 1 < sample_count,
                "{label}: contact must be captured by an intermediate sample, got index {minimum_gap_index} of {sample_count}"
            );
            // 仅端点线性插值（首样本 → 末样本）的最小间隙明显更差（实测约 0.20 m）。
            let endpoint_gap = first_position[1].min(last_position[1]) as f64 - radius;
            assert!(
                endpoint_gap > 0.05,
                "{label}: endpoint-only linear interpolation should miss contact, gap={endpoint_gap} m"
            );
            assert!(
                endpoint_gap - minimum_gap > 0.1,
                "{label}: trace should improve the minimum gap substantially"
            );
            // 相邻样本位移有界：近地面每个子步受 CCD 安全步长约束（0.05*(0.4+0.05)=0.0225 m）；
            // 离开危险区后的最后一个子步可走完剩余时间（本用例实测最大约 0.103 m），
            // 仍远小于整步自由飞行 50/120≈0.417 m。
            assert!(
                maximum_step < 0.13,
                "{label}: adjacent trace samples jump too far ({maximum_step} m)"
            );
            let full_step_travel = 50.0 * DT as f64;
            assert!(
                maximum_step < full_step_travel * 0.3,
                "{label}: substep displacement {maximum_step} m vs full-step travel {full_step_travel} m"
            );
            // 末样本与最终状态一致；球已反弹（末速度向上、末高度高于接触点）。
            let last_fields = traced_body_fields(last_sample, 0);
            assert_eq!(
                last_fields,
                &state_body_fields(&state, 0)[..],
                "{label}: last sample must equal the final state"
            );
            assert!(
                state[11] > 0.0,
                "{label}: sphere should move upward after the bounce, vy={}",
                state[11]
            );
            assert!(
                state[1] > radius as f32,
                "{label}: final center should be above the contact point, y={}",
                state[1]
            );
        }
    }

    /// 轨迹缓冲容量语义：空/过短时不得报错、不得改变最终状态；容量≥1 时 trace[0]=0。
    /// 同时验证“刚好够”的边界：单刚体 free fall 的 2 个样本需要 1+2*14=29 个 f32。
    #[test]
    fn traced_short_buffer_skips_trace_without_changing_state() {
        let mut sphere = make_sphere([0.0, 0.4, 0.0], 0.2, 1.0);
        sphere[11] = -50.0;
        sphere[17] = 1.0;
        sphere[18] = 0.0;
        let ground = world_box([-10.0, -0.05, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.0, 0.0);
        let plain = step_arrays(&sphere, &ground, &params).expect("plain step");
        let stride = 1 + TRACE_BODY_STRIDE;

        // 空缓冲：不 panic，不写任何东西。
        let mut empty: [f32; 0] = [];
        let (state, samples) =
            step_arrays_with_parts_traced(&sphere, &ground, &[], &params, &mut empty)
                .expect("empty trace buffer must not fail");
        assert_eq!(samples, 0);
        assert_states_bitwise_equal(&state, &plain);

        // 容量 1（只有 header）、刚好 1 个样本、2 个样本（真实需要 >2）都必须判无效。
        for capacity in [1usize, stride, 1 + 2 * stride] {
            let mut trace = vec![7.0_f32; capacity];
            let (state, samples) =
                step_arrays_with_parts_traced(&sphere, &ground, &[], &params, &mut trace)
                    .expect("short trace buffer must not fail");
            assert_eq!(samples, 0, "capacity {capacity} is too small for the bounce trace");
            assert_states_bitwise_equal(&state, &plain);
            assert_eq!(
                trace[0], 0.0,
                "capacity {capacity}: trace[0] must mark an invalid trace"
            );
        }

        // free fall：容量 28 不足 → trace[0]=0；容量 29 恰好容纳 2 个样本 → 有效。
        let body = make_body([0.0, 5.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let free_params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let plain_free = step_arrays(&body, &[], &free_params).expect("plain free fall");
        let mut too_small = vec![7.0_f32; 1 + 2 * stride - 1];
        let (state, samples) =
            step_arrays_with_parts_traced(&body, &[], &[], &free_params, &mut too_small)
                .expect("short buffer must not fail");
        assert_eq!(samples, 0);
        assert_eq!(too_small[0], 0.0);
        assert_states_bitwise_equal(&state, &plain_free);
        let mut exact = vec![7.0_f32; 1 + 2 * stride];
        let (state, samples) =
            step_arrays_with_parts_traced(&body, &[], &[], &free_params, &mut exact)
                .expect("exactly sized buffer");
        assert_eq!(samples, 2);
        assert_eq!(exact[0], 2.0);
        assert_states_bitwise_equal(&state, &plain_free);
    }

    /// 非法输入在 traced 路径与普通路径返回完全相同的错误（错误文本也一致），
    /// 即使 trace_out 为空也不影响输入校验。
    #[test]
    fn traced_invalid_inputs_fail_identically_to_plain_step() {
        let body = make_body([0.0, 1.0, 0.0], [0.5, 0.5, 0.5], 1.0);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let check = |bodies: &[f32], world: &[f32], parts: &[f32], params: &[f32]| {
            let plain_error = step_arrays_with_parts(bodies, world, parts, params).err();
            assert!(plain_error.is_some(), "plain step must reject this input");
            let mut trace = vec![0.0_f32; 1 + 2 * (1 + TRACE_BODY_STRIDE)];
            let traced_error =
                step_arrays_with_parts_traced(bodies, world, parts, params, &mut trace).err();
            assert_eq!(
                plain_error, traced_error,
                "traced step must reject with the same error as the plain step"
            );
            let mut empty: [f32; 0] = [];
            let traced_empty_error =
                step_arrays_with_parts_traced(bodies, world, parts, params, &mut empty).err();
            assert_eq!(
                plain_error, traced_empty_error,
                "empty trace buffer must not alter input validation"
            );
        };
        // bodies 长度不是 BODY_STRIDE 的倍数
        check(&body[..BODY_STRIDE - 1], &[], &[], &params);
        // world 长度非法 / min > max
        check(&body, &[0.0; 5], &[], &params);
        check(
            &body,
            &world_box([1.0, 0.0, 0.0], [0.0, 1.0, 1.0]),
            &[],
            &params,
        );
        // params 长度非法 / dt = 0
        check(&body, &[], &[], &params[..PARAM_COUNT - 1]);
        let mut zero_dt = params.clone();
        zero_dt[3] = 0.0;
        check(&body, &[], &[], &zero_dt);
        // NaN 位置
        let mut nan_body = body.clone();
        nan_body[0] = f32::NAN;
        check(&nan_body, &[], &[], &params);
        // 未知碰撞体类型 / 引用了不存在的部件记录
        let mut bad_collider = body.clone();
        bad_collider[21] = 7.0;
        check(&bad_collider, &[], &[], &params);
        let mut bad_compound = body.clone();
        bad_compound[21] = 2.0;
        bad_compound[22] = 0.0;
        bad_compound[23] = 1.0;
        check(&bad_compound, &[], &[], &params);
        check(&bad_compound, &[], &[0.0; 5], &params);
        // sanity：同一组构造的合法输入在两条路径都成功。
        let mut trace = vec![0.0_f32; 1 + 2 * (1 + TRACE_BODY_STRIDE)];
        assert!(step_arrays_with_parts(&body, &[], &[], &params).is_ok());
        assert!(step_arrays_with_parts_traced(&body, &[], &[], &params, &mut trace).is_ok());
    }

    /// MAX_CCD_SUBSTEPS 耗尽的极端用例：球贴着厚 0.05 的薄地面以 vx=800 m/s 滑动，
    /// 每子步都受世界厚度约束且始终处于 CCD 危险区，1/120 s 内只能完成 256 个子步：
    /// 轨迹恰有 257 个样本，末样本 time_fraction ≈ 0.86395 < 1（时间膨胀），最终状态与
    /// 普通 step 逐位一致；末样本 x 位移 ≈ 800 * time_fraction * dt（而不是 800*dt=6.67 m）。
    #[test]
    fn traced_substep_budget_exhaustion_reports_time_dilation() {
        let mut sphere = make_sphere([0.0, 0.2, 0.0], 0.2, 1.0);
        sphere[10] = 800.0; // vx
        sphere[17] = 0.0;
        sphere[18] = 0.0;
        let floor = world_box([-100.0, -0.05, -100.0], [100.0, 0.0, 100.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.0, 0.0);
        let plain = step_arrays(&sphere, &floor, &params).expect("plain step");
        let stride = 1 + TRACE_BODY_STRIDE;
        let mut trace = vec![0.0_f32; 1 + (1 + MAX_CCD_SUBSTEPS) * stride];
        let (state, sample_count) =
            step_arrays_with_parts_traced(&sphere, &floor, &[], &params, &mut trace)
                .expect("traced step");
        assert_states_bitwise_equal(&state, &plain);
        assert_eq!(
            sample_count,
            1 + MAX_CCD_SUBSTEPS,
            "budget exhaustion must expose all 256 CCD substeps plus the initial sample"
        );
        assert_eq!(trace[0] as usize, sample_count);
        let mut previous_time = -1.0_f32;
        for sample_index in 0..sample_count {
            let sample = traced_sample(&trace, 1, sample_index);
            assert!(
                sample[0] > previous_time,
                "time fractions must strictly increase at sample {sample_index}"
            );
            previous_time = sample[0];
        }
        assert_eq!(trace[1], 0.0, "sample 0 time fraction must be 0");
        let last_sample = traced_sample(&trace, 1, sample_count - 1);
        let last_fraction = last_sample[0];
        assert!(
            last_fraction < 1.0,
            "time dilation must leave the last time fraction < 1, got {last_fraction}"
        );
        assert!(
            last_fraction > 0.8,
            "expected about 0.864 of the step to be simulated, got {last_fraction}"
        );
        assert_eq!(
            traced_body_fields(last_sample, 0),
            &state_body_fields(&state, 0)[..],
            "last sample must equal the final state"
        );
        let simulated_time = last_fraction as f64 * DT as f64;
        let expected_x = 800.0 * simulated_time;
        assert!(
            (state[0] as f64 - expected_x).abs() < 1.0e-3,
            "x={} should match 800 m/s * {simulated_time} s",
            state[0]
        );
        assert!(
            state[0] < 6.0,
            "time-dilated step must not travel the full 800*dt=6.67 m: x={}",
            state[0]
        );
    }

    #[test]
    fn vertical_symmetric_apex_drop_stays_upright_without_artificial_tilt() {
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let h = 2.0_f64;
        let shapes: Vec<(&str, Vec<Vec3>, Vec<Vec<usize>>)> = vec![
            ("pyramid", square_pyramid_mesh(0.5, h).0, square_pyramid_mesh(0.5, h).1),
            ("cone16", polygonal_cone_mesh(16, 0.5, h).0, polygonal_cone_mesh(16, 0.5, h).1),
        ];
        let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
        let artificial_tilt = Quat::from_axis_angle(
            Vec3::new(1.0, 0.0, 0.6).normalized(),
            1.0_f64.to_radians(),
        );
        for friction in [0.0_f64, 0.5] {
            let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, friction as f32, 0.3);
            for (label, vertices, faces) in &shapes {
                let parts = hull_record(&to_f32_vertices(vertices), faces);
                let half_xz = vertices
                    .iter()
                    .map(|vertex| vertex.x.abs().max(vertex.z.abs()))
                    .fold(0.0_f64, f64::max);
                let gap = 1.0;
                let position_y = gap + 0.75 * h;
                for (kind, initial) in [
                    ("exact", flip),
                    ("artificial_tilt", artificial_tilt.mul(flip)),
                ] {
                    let mut body = make_hull_body(
                        [0.0, position_y as f32, 0.0],
                        [half_xz as f32, (0.75 * h) as f32, half_xz as f32],
                        1.0,
                        quat_record(initial),
                        &parts,
                        0.0,
                        1.0,
                    );
                    body[17] = 0.0;
                    body[18] = friction as f32;
                    let mut state = body;
                    for _ in 0..360 {
                        state =
                            step_arrays_with_parts(&state, &ground, &parts, &params).unwrap();
                    }
                    let (tilt, angular_speed, pos, _) = simulation_metrics(&state, flip, 0);
                    let drift = (pos.x * pos.x + pos.z * pos.z).sqrt();
                    if kind == "exact" {
                        // 对称垂直下落：接触点正对质心，不能出现任何横向漂移或偏转。
                        assert!(
                            drift < 1.0e-5,
                            "{label}/friction={friction}: exact vertical apex drop drifted {drift} m"
                        );
                        assert!(
                            tilt < 1.0e-3,
                            "{label}/friction={friction}: exact vertical apex drop tilted {tilt}°"
                        );
                        assert!(
                            angular_speed < 1.0e-3,
                            "{label}/friction={friction}: exact vertical apex drop spun {angular_speed} rad/s"
                        );
                        assert!(
                            state[20] > 0.5,
                            "{label}/friction={friction}: a perfectly symmetric apex drop may balance; expected sleep"
                        );
                        assert!(
                            (pos.y - 1.5).abs() < 0.01,
                            "{label}/friction={friction}: apex-balanced center y={} should stay at 1.5",
                            pos.y
                        );
                    } else {
                        // 反证：若在生成时偷偷注入 1° 摆放倾角，理想的对称落体会翻滚。
                        assert!(
                            tilt > 45.0,
                            "{label}/friction={friction}: a 1° artificial tilt must topple (tilt={tilt}°)"
                        );
                    }
                }
            }
        }
    }


    #[test]
    fn near_critical_rocking_settles_within_tuned_bounds() {
        let ground = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.05, 0.1, 0.8, 0.05);
        let height = 6.0_f64;
        let bottom_radius = 2.2_f64;
        let sides = 16usize;
        // (顶半径, 初始倾角, 允许入睡的最大步数, 是否应倒下)
        let cases = [
            (0.2_f64, 1.0_f64, 1200usize, false),
            (0.5, 1.0, 1380, false),
            (0.5, 5.0, 3240, false),
            (0.2, 4.0, 1200, true),
        ];
        for (top_radius, tilt_degrees, max_steps, should_fall) in cases {
            let (vertices, faces, com_height) =
                frustum_mesh(sides, top_radius, bottom_radius, height);
            let upright_height = height - com_height;
            let threshold = (top_radius / upright_height).atan().to_degrees();
            let parts = hull_record(&to_f32_vertices(&vertices), &faces);
            let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
            let initial = Quat::from_axis_angle(Vec3::UNIT_X, tilt_degrees.to_radians()).mul(flip);
            let rotated: Vec<Vec3> = vertices.iter().map(|&vertex| initial.rotate(vertex)).collect();
            let min_y = rotated.iter().map(|vertex| vertex.y).fold(f64::INFINITY, f64::min);
            let max_abs_y = rotated.iter().map(|vertex| vertex.y.abs()).fold(0.0_f64, f64::max);
            let mut body = make_hull_body(
                [0.0, (-min_y) as f32, 0.0],
                [bottom_radius as f32, max_abs_y as f32, bottom_radius as f32],
                1.0,
                quat_record(initial),
                &parts,
                0.0,
                1.0,
            );
            body[17] = 0.05;
            body[18] = 0.5;
            let mut state = body;
            let mut slept_at = None;
            for step in 0..max_steps {
                state = step_arrays_with_parts(&state, &ground, &parts, &params).unwrap();
                if state[20] > 0.5 && slept_at.is_none() {
                    slept_at = Some(step);
                    break;
                }
            }
            let (tilt, angular_speed, _, _) = simulation_metrics(&state, flip, 0);
            println!(
                "ROCK r={top_radius} tilt={tilt_degrees}° threshold={threshold:.2}° slept_at={slept_at:?} final_tilt={tilt:.2}° |w|={angular_speed:.4}"
            );
            assert!(
                slept_at.is_some(),
                "frustum r={top_radius} tilt={tilt_degrees}°: expected sleep within {max_steps} steps"
            );
            assert!(
                angular_speed < 0.01,
                "frustum r={top_radius} tilt={tilt_degrees}°: settled body should be at rest, |w|={angular_speed}"
            );
            if should_fall {
                assert!(
                    tilt > 45.0,
                    "frustum r={top_radius} tilt={tilt_degrees}° (> {threshold:.2}°) should topple, tilt={tilt}°"
                );
            } else {
                assert!(
                    tilt < 5.0,
                    "frustum r={top_radius} tilt={tilt_degrees}° (< {threshold:.2}°) should rock back upright, tilt={tilt}°"
                );
            }
        }
    }

    #[test]
    fn world_box_seams_behave_like_continuous_ground() {
        // 真实方块地面由 1×1×1 的 OBB 拼成；尖顶若正好落在四块方块的接缝/棱上，
        // 未合并时逐块 SAT 会给出带水平分量的斜法线，对称落体被无故推偏。合并相邻
        // 世界盒后，接缝应与整块大地面的结果一致（零漂移、零偏转、平衡入睡）。
        let h = 4.0_f64;
        let (vertices, faces) = polygonal_cone_mesh(24, 1.5, h);
        let parts = hull_record(&to_f32_vertices(&vertices), &faces);
        let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let single = world_box([-10.0, -1.0, -10.0], [10.0, 0.0, 10.0]);
        let seam = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 0.0]),
            world_box([0.0, -1.0, -1.0], [1.0, 0.0, 0.0]),
            world_box([-1.0, -1.0, 0.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -1.0, 0.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        let center = world_box([-0.5, -1.0, -0.5], [0.5, 0.0, 0.5]);
        let edge = [
            world_box([-1.0, -1.0, -0.5], [1.0, 0.0, 0.0]),
            world_box([-1.0, -1.0, 0.0], [1.0, 0.0, 0.5]),
        ]
        .concat();
        // 整块方块（y[-1,0]）+ 相邻上半砖（y[-0.5,0]）：顶面同为 y=0，但 Y 范围不同。
        // 分层并集合并后公共顶层 [-1,1]×[-0.5,0] 顶面应连续，与单块平面一致。
        let full_plus_top_slab = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -0.5, -1.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        for (label, world) in [
            ("single", single),
            ("seam4", seam),
            ("center", center),
            ("edge2", edge),
            ("full_plus_top_slab", full_plus_top_slab),
        ] {
            let mut body = make_hull_body(
                [0.0, 3.0 + 3.0, 0.0],
                [1.5, 3.0, 1.5],
                1.0,
                quat_record(flip),
                &parts,
                0.0,
                1.0,
            );
            body[17] = 0.0;
            body[18] = 0.5;
            let mut state = body;
            for _ in 0..600 {
                state = step_arrays_with_parts(&state, &world, &parts, &params).unwrap();
            }
            let (tilt, angular_speed, pos, _) = simulation_metrics(&state, flip, 0);
            let drift = (pos.x * pos.x + pos.z * pos.z).sqrt();
            assert!(
                drift < 1.0e-5,
                "{label}: block seam must not cause horizontal drift, drift={drift} m"
            );
            assert!(
                tilt < 1.0e-3,
                "{label}: block seam must not cause tilt, tilt={tilt}°"
            );
            assert!(
                angular_speed < 1.0e-3,
                "{label}: block seam must not spin the body, |w|={angular_speed}"
            );
            assert!(
                state[20] > 0.5,
                "{label}: symmetric apex landing should balance and sleep"
            );
            assert!(
                (pos.y - 2.998).abs() < 0.01,
                "{label}: apex-balanced center y={} should stay near 2.998",
                pos.y
            );
        }
    }

    #[test]
    fn static_box_platform_seams_behave_like_one_platform() {
        // 工具的“固定为静态刚体”常被当作平台：两个相邻轴对齐静态 OBB 若仍走逐盒
        // body-body SAT，尖顶落在接缝同样会被斜法线推偏。轴对齐静态盒并入世界几何
        // （保留自身材质）并按共面并集合并后，接缝应等同单个静态大平台。
        let h = 4.0_f64;
        let (vertices, faces) = polygonal_cone_mesh(24, 1.5, h);
        let parts = hull_record(&to_f32_vertices(&vertices), &faces);
        let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let static_platform = |center: [f32; 3], half: [f32; 3]| {
            let mut fixed = make_body(center, half, 1.0);
            fixed[24] = 1.0;
            fixed[17] = 0.0;
            fixed[18] = 0.5;
            fixed
        };
        let single = vec![static_platform([0.0, -0.5, 0.0], [1.0, 0.5, 1.0])];
        let seam = vec![
            static_platform([-0.5, -0.5, 0.0], [0.5, 0.5, 1.0]),
            static_platform([0.5, -0.5, 0.0], [0.5, 0.5, 1.0]),
        ];
        for (label, fixed) in [("single", single), ("two_seam", seam)] {
            let mut cone = make_hull_body(
                [0.0, 6.0, 0.0],
                [1.5, 3.0, 1.5],
                1.0,
                quat_record(flip),
                &parts,
                0.0,
                1.0,
            );
            cone[17] = 0.0;
            cone[18] = 0.5;
            let mut state = cone;
            for fixed_body in &fixed {
                state.extend_from_slice(fixed_body);
            }
            for _ in 0..600 {
                state = step_arrays_with_parts(&state, &[], &parts, &params).unwrap();
            }
            let (tilt, angular_speed, pos, _) = simulation_metrics(&state, flip, 0);
            let drift = (pos.x * pos.x + pos.z * pos.z).sqrt();
            assert!(
                drift < 1.0e-5,
                "{label}: static platform seam must not cause drift, drift={drift} m"
            );
            assert!(
                tilt < 1.0e-3,
                "{label}: static platform seam must not cause tilt, tilt={tilt}°"
            );
            assert!(
                angular_speed < 1.0e-3,
                "{label}: static platform seam must not spin the body, |w|={angular_speed}"
            );
            assert!(
                state[20] > 0.5,
                "{label}: symmetric apex landing on static platform should balance and sleep"
            );
            assert!(
                (pos.y - 2.998).abs() < 0.01,
                "{label}: apex-balanced center y={} should stay near 2.998",
                pos.y
            );
        }
    }

    #[test]
    fn material_mismatch_seams_behave_like_continuous_ground() {
        // 复审残余：世界默认材质 (rest 0, fric 0.8) 与静态体默认材质 (rest 0.2, fric 0.5)
        // 不同，或相邻静态平台材质不同时，“按材质分组再合并”会保留接缝并重新出现斜法线。
        // 现在几何统一合并、接触点按来源盒解析材质，这些接缝应与单块平台一致。
        let h = 4.0_f64;
        let (vertices, faces) = polygonal_cone_mesh(24, 1.5, h);
        let parts = hull_record(&to_f32_vertices(&vertices), &faces);
        let flip = Quat::from_axis_angle(Vec3::UNIT_X, std::f64::consts::PI);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let static_platform = |center: [f32; 3], half: [f32; 3], restitution: f32, friction: f32| {
            let mut fixed = make_body(center, half, 1.0);
            fixed[24] = 1.0;
            fixed[17] = restitution;
            fixed[18] = friction;
            fixed
        };
        let cases: Vec<(&str, Vec<f32>, Vec<Vec<f32>>)> = vec![
            (
                "world_plus_static_default",
                world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 1.0]),
                vec![static_platform([0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 0.2, 0.5)],
            ),
            (
                "static_diff_friction",
                Vec::new(),
                vec![
                    static_platform([-0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 0.2, 0.5),
                    static_platform([0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 0.2, 0.6),
                ],
            ),
            (
                "static_diff_restitution",
                Vec::new(),
                vec![
                    static_platform([-0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 0.2, 0.5),
                    static_platform([0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 0.3, 0.5),
                ],
            ),
        ];
        for (label, world_boxes, fixed_bodies) in cases {
            let mut cone = make_hull_body(
                [0.0, 6.0, 0.0],
                [1.5, 3.0, 1.5],
                1.0,
                quat_record(flip),
                &parts,
                0.0,
                1.0,
            );
            cone[17] = 0.0;
            cone[18] = 0.5;
            let mut state = cone;
            for fixed_body in &fixed_bodies {
                state.extend_from_slice(fixed_body);
            }
            for _ in 0..600 {
                state = step_arrays_with_parts(&state, &world_boxes, &parts, &params).unwrap();
            }
            let (tilt, angular_speed, pos, _) = simulation_metrics(&state, flip, 0);
            let drift = (pos.x * pos.x + pos.z * pos.z).sqrt();
            assert!(
                drift < 1.0e-5,
                "{label}: mixed-material seam must not cause drift, drift={drift} m"
            );
            assert!(
                tilt < 1.0e-3,
                "{label}: mixed-material seam must not cause tilt, tilt={tilt}°"
            );
            assert!(
                angular_speed < 1.0e-3,
                "{label}: mixed-material seam must not spin the body, |w|={angular_speed}"
            );
            assert!(
                state[20] > 0.5,
                "{label}: symmetric apex landing on mixed-material seam should sleep"
            );
            assert!(
                (pos.y - 2.998).abs() < 0.01,
                "{label}: apex-balanced center y={} should stay near 2.998",
                pos.y
            );
        }
    }

    #[test]
    fn merged_solid_resolves_material_by_contact_source() {
        // 几何统一合并后，单个合并世界盒覆盖世界地面与静态平台两种材质；接触点按所在
        // 来源盒取材质，不能把其中一个材质套用到整个合并盒。
        let static_box = {
            let mut fixed = make_body([0.5, -0.5, 0.0], [0.5, 0.5, 1.0], 1.0);
            fixed[24] = 1.0;
            fixed[17] = 0.8;
            fixed[18] = 0.5;
            fixed
        };
        let world = world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 1.0]);
        let params = make_params_full([0.0, -9.81, 0.0], DT, 0.0, 0.0, 0.8, 0.0);
        let (bodies, decoded_world, step_params) =
            decode_step_inputs(&static_box, &world, &[], &params).unwrap();
        let (solids, absorbed) = build_step_solids(&bodies, &decoded_world, &step_params);
        assert_eq!(solids.len(), 1, "world + coplanar static half must merge into one box");
        assert_eq!(absorbed, vec![true], "axis-aligned static box must be absorbed");
        let solid = &solids[0];
        let (rest_world, friction_world) = solid.material_at(Vec3::new(-0.5, 0.0, 0.0));
        assert!(
            (rest_world - 0.0).abs() < 1e-6 && (friction_world - 0.8).abs() < 1e-6,
            "world region material mismatch: rest={rest_world} friction={friction_world}"
        );
        let (rest_static, friction_static) = solid.material_at(Vec3::new(0.5, 0.0, 0.0));
        assert!(
            (rest_static - 0.8).abs() < 1e-6 && (friction_static - 0.5).abs() < 1e-6,
            "static region material mismatch: rest={rest_static} friction={friction_static}"
        );
        // 接缝/重叠点的选择必须确定（同一材质重复查询一致）。
        let seam_first = solid.material_at(Vec3::new(0.0, 0.0, 0.0));
        let seam_second = solid.material_at(Vec3::new(0.0, 0.0, 0.0));
        assert_eq!(seam_first, seam_second, "material lookup at seam must be deterministic");
        assert!(
            (seam_first.0 - 0.0).abs() < 1e-6 && (seam_first.1 - 0.8).abs() < 1e-6
                || (seam_first.0 - 0.8).abs() < 1e-6 && (seam_first.1 - 0.5).abs() < 1e-6,
            "seam material must come from one of the source boxes: {seam_first:?}"
        );
    }

    #[test]
    fn merge_world_boxes_preserves_union_and_removes_seams() {
        let floor = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 0.0]),
            world_box([0.0, -1.0, -1.0], [1.0, 0.0, 0.0]),
            world_box([-1.0, -1.0, 0.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -1.0, 0.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        let merged = merge_world_boxes(&decode_world(&floor).unwrap());
        assert_eq!(merged.len(), 1, "2x2 adjacent floor blocks must merge into one box");
        let b = merged[0];
        assert!((b.min.x + 1.0).abs() < 1e-9 && (b.max.x - 1.0).abs() < 1e-9);
        assert!((b.min.y + 1.0).abs() < 1e-9 && b.max.y.abs() < 1e-9);
        assert!((b.min.z + 1.0).abs() < 1e-9 && (b.max.z - 1.0).abs() < 1e-9);

        // 整块 + 相邻上半砖：顶面同为 y=0 但 Y 范围不同。分层合并后公共顶层
        // [-1,1]×[-0.5,0] 合并成一个盒，底层保留为 [-1,0]×[-1,-0.5]；并集体积不变。
        let partial = [
            world_box([-1.0, -1.0, -1.0], [0.0, 0.0, 1.0]),
            world_box([0.0, -0.5, -1.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        let merged_partial = merge_world_boxes(&decode_world(&partial).unwrap());
        assert_eq!(
            merged_partial.len(),
            2,
            "full block + top slab should become a merged top layer plus the lower layer"
        );
        let top = merged_partial
            .iter()
            .find(|b| (b.min.y + 0.5).abs() < 1e-9)
            .expect("top layer at y[-0.5,0]");
        assert!(
            (top.min.x + 1.0).abs() < 1e-9
                && (top.max.x - 1.0).abs() < 1e-9
                && top.max.y.abs() < 1e-9
                && (top.min.z + 1.0).abs() < 1e-9
                && (top.max.z - 1.0).abs() < 1e-9,
            "top layer must span both the full block and the top slab: {:?}",
            top
        );
        let bottom = merged_partial
            .iter()
            .find(|b| (b.min.y + 1.0).abs() < 1e-9)
            .expect("bottom layer at y[-1,-0.5]");
        assert!(
            (bottom.min.x + 1.0).abs() < 1e-9
                && bottom.max.x.abs() < 1e-9
                && (bottom.max.y + 0.5).abs() < 1e-9,
            "lower layer must remain the full block's left part: {:?}",
            bottom
        );
        let volume: f64 = merged_partial
            .iter()
            .map(|b| (b.max.x - b.min.x) * (b.max.y - b.min.y) * (b.max.z - b.min.z))
            .sum();
        assert!((volume - 3.0).abs() < 1e-9, "merged union volume must stay 3, got {volume}");

        let gap = [
            world_box([-2.0, -1.0, -1.0], [-1.0, 0.0, 1.0]),
            world_box([0.0, -1.0, -1.0], [1.0, 0.0, 1.0]),
        ]
        .concat();
        assert_eq!(
            merge_world_boxes(&decode_world(&gap).unwrap()).len(),
            2,
            "blocks separated by a gap must not merge"
        );

        let stack = [
            world_box([-1.0, -1.0, -1.0], [1.0, 0.0, 1.0]),
            world_box([-1.0, 0.0, -1.0], [1.0, 1.0, 1.0]),
        ]
        .concat();
        let merged_stack = merge_world_boxes(&decode_world(&stack).unwrap());
        assert_eq!(merged_stack.len(), 1, "vertically stacked blocks should merge");
        assert!((merged_stack[0].min.y + 1.0).abs() < 1e-9);
        assert!((merged_stack[0].max.y - 1.0).abs() < 1e-9);

        let mixed = [
            world_box([-1.0, -1.0, -1.0], [1.0, 0.0, 1.0]),
            world_box([0.0, -1.0, 0.0], [2.0, 0.0, 2.0]),
        ]
        .concat();
        assert_eq!(
            merge_world_boxes(&decode_world(&mixed).unwrap()).len(),
            2,
            "boxes whose other-axis intervals differ must not merge"
        );
    }



}
