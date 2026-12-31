//! 凸包（凸多面体）碰撞检测：通用 SAT、参考面裁剪、边-边接触与球-凸包最近点。
//!
//! * `Hull` 保存刚体局部坐标下的顶点/面/边，原点即质心；
//! * `WorldHull` 是某一帧世界坐标下的缓存（顶点、面法线/平面点、边、中心、半径）；
//! * 所有 `collide_*` 返回的 `Manifold.normal` 都从第一个参数指向第二个参数。
//!
//! 面环按「从外侧看逆时针」存放，故参考面边方向 `e` 满足 `ref_normal × e` 指向面内。

use std::collections::HashMap;

use crate::collision::{clip_polygon, closest_points_on_segments, Contact, Manifold, Obb};
use crate::math::Vec3;

pub(crate) const MAX_HULL_VERTICES: usize = 4096;
pub(crate) const MAX_HULL_FACES: usize = 4096;

const SAT_TOLERANCE: f64 = 1.0e-7;
const AXIS_EPS_SQ: f64 = 1.0e-10;
const CONTACT_TOLERANCE: f64 = 1.0e-6;
const SHAPE_TOLERANCE: f64 = 1.0e-7;
const CLIP_TOLERANCE: f64 = 1.0e-6;
const MAX_CONTACTS: usize = 8;
/// 候选轴去重时的方向量化精度（单位向量每分量乘该系数后取整）。
const AXIS_QUANTIZATION: f64 = 1.0e5;

#[derive(Clone, Debug)]
pub(crate) struct HullFace {
    /// 面环顶点下标（从外侧看逆时针）。
    pub indices: Vec<usize>,
    /// 单位外法线。
    pub normal: Vec3,
    /// 面上一点（取面环第一个顶点，保证严格位于面平面内）。
    pub point: Vec3,
}

#[derive(Clone, Debug)]
pub(crate) struct Hull {
    pub vertices: Vec<Vec3>,
    pub faces: Vec<HullFace>,
    /// 无向边（按顶点下标去重）。
    pub edges: Vec<(usize, usize)>,
}

#[derive(Clone, Debug)]
pub(crate) struct WorldHull {
    pub vertices: Vec<Vec3>,
    pub faces: Vec<HullFace>,
    pub edges: Vec<(usize, usize)>,
    pub center: Vec3,
    pub radius: f64,
}

/// 由顶点与面环构造面几何和边表；自动把每个面环校正为从外侧看逆时针。
fn build_geometry(
    vertices: &[Vec3],
    face_indices: Vec<Vec<usize>>,
) -> Result<(Vec<HullFace>, Vec<(usize, usize)>), &'static str> {
    if vertices.is_empty() {
        return Err("hull has no vertices");
    }
    if !vertices.iter().all(|vertex| vertex.is_finite()) {
        return Err("hull vertex is not finite");
    }
    let mut interior = Vec3::ZERO;
    for &vertex in vertices {
        interior += vertex;
    }
    interior = interior / (vertices.len() as f64);
    let mut faces = Vec::with_capacity(face_indices.len());
    let mut incidence: std::collections::HashMap<(usize, usize), usize> =
        std::collections::HashMap::new();
    for mut indices in face_indices {
        if indices.len() < 3 {
            return Err("hull face needs at least three vertices");
        }
        for &index in &indices {
            if index >= vertices.len() {
                return Err("hull face index is out of range");
            }
        }
        // Newell 法线：对凸平面多边形与叉积等价，且对共线/重复顶点更稳健。
        let mut normal = Vec3::ZERO;
        let mut extent = 0.0_f64;
        for k in 0..indices.len() {
            let a = vertices[indices[k]];
            let b = vertices[indices[(k + 1) % indices.len()]];
            normal.x += (a.y - b.y) * (a.z + b.z);
            normal.y += (a.z - b.z) * (a.x + b.x);
            normal.z += (a.x - b.x) * (a.y + b.y);
            extent = extent.max((a - vertices[indices[0]]).length());
        }
        let length = normal.length();
        if !length.is_finite() || extent <= 0.0 || !(length > 1.0e-14 * extent * extent) {
            return Err("hull face is degenerate");
        }
        normal = normal / length;
        let mut center = Vec3::ZERO;
        for &index in &indices {
            center += vertices[index];
        }
        center = center / (indices.len() as f64);
        let outward = normal.dot(center - interior);
        if !outward.is_finite() || outward == 0.0 {
            return Err("hull face is degenerate");
        }
        if outward < 0.0 {
            normal = -normal;
            indices.reverse();
        }
        for k in 0..indices.len() {
            let i = indices[k];
            let j = indices[(k + 1) % indices.len()];
            if i == j {
                return Err("hull face has a repeated vertex");
            }
            let key = if i < j { (i, j) } else { (j, i) };
            *incidence.entry(key).or_insert(0) += 1;
        }
        faces.push(HullFace {
            point: vertices[indices[0]],
            indices,
            normal,
        });
    }
    if faces.len() < 4 {
        return Err("hull needs at least four faces");
    }
    // 闭合凸多面体的每条无向边恰被两个面共享；不闭合的网格会让体积/惯量积分失真。
    if incidence.values().any(|&count| count != 2) {
        return Err("hull mesh is not closed");
    }
    let mut edges: Vec<(usize, usize)> = incidence.into_keys().collect();
    edges.sort_unstable();
    Ok((faces, edges))
}

impl Hull {
    /// 用局部坐标顶点与面环（下标列表）构造凸包几何。
    pub fn from_mesh(
        vertices: Vec<Vec3>,
        face_indices: Vec<Vec<usize>>,
    ) -> Result<Self, &'static str> {
        if vertices.len() > MAX_HULL_VERTICES || face_indices.len() > MAX_HULL_FACES {
            return Err("hull exceeds vertex/face limits");
        }
        let (faces, edges) = build_geometry(&vertices, face_indices)?;
        Ok(Self {
            vertices,
            faces,
            edges,
        })
    }

    /// 把局部凸包变换到世界系（`center` 为世界质心，`axes` 为旋转矩阵三列）。
    pub fn to_world(&self, center: Vec3, axes: [Vec3; 3]) -> WorldHull {
        let to_point = |p: Vec3| center + axes[0] * p.x + axes[1] * p.y + axes[2] * p.z;
        let to_direction = |d: Vec3| axes[0] * d.x + axes[1] * d.y + axes[2] * d.z;
        let vertices: Vec<Vec3> = self.vertices.iter().map(|&v| to_point(v)).collect();
        let faces: Vec<HullFace> = self
            .faces
            .iter()
            .map(|face| HullFace {
                indices: face.indices.clone(),
                normal: to_direction(face.normal),
                point: to_point(face.point),
            })
            .collect();
        let radius = self
            .vertices
            .iter()
            .map(|vertex| vertex.length())
            .fold(0.0_f64, f64::max);
        WorldHull {
            vertices,
            faces,
            edges: self.edges.clone(),
            center,
            radius,
        }
    }
}

impl WorldHull {
    /// 由世界系顶点/面环直接构造（目前用于把 OBB 临时转成凸多面体）。
    pub fn from_world_mesh(
        center: Vec3,
        vertices: Vec<Vec3>,
        face_indices: Vec<Vec<usize>>,
    ) -> Result<Self, &'static str> {
        let (faces, edges) = build_geometry(&vertices, face_indices)?;
        let radius = vertices
            .iter()
            .map(|vertex| (*vertex - center).length())
            .fold(0.0_f64, f64::max);
        Ok(Self {
            vertices,
            faces,
            edges,
            center,
            radius,
        })
    }

    pub fn aabb(&self) -> (Vec3, Vec3) {
        let mut min = Vec3::new(f64::INFINITY, f64::INFINITY, f64::INFINITY);
        let mut max = Vec3::new(f64::NEG_INFINITY, f64::NEG_INFINITY, f64::NEG_INFINITY);
        for &vertex in &self.vertices {
            min.x = min.x.min(vertex.x);
            min.y = min.y.min(vertex.y);
            min.z = min.z.min(vertex.z);
            max.x = max.x.max(vertex.x);
            max.y = max.y.max(vertex.y);
            max.z = max.z.max(vertex.z);
        }
        (min, max)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum AxisKind {
    FaceA,
    FaceB,
    Edge,
}

struct BestAxis {
    normal: Vec3,
    overlap: f64,
    score: f64,
    kind: AxisKind,
}

fn project_interval(hull: &WorldHull, axis: Vec3) -> (f64, f64) {
    let mut min = f64::INFINITY;
    let mut max = f64::NEG_INFINITY;
    for &vertex in &hull.vertices {
        let projection = vertex.dot(axis);
        min = min.min(projection);
        max = max.max(projection);
    }
    (min, max)
}

fn axis_key(normal: Vec3) -> (i64, i64, i64) {
    let mut key = [
        (normal.x * AXIS_QUANTIZATION).round() as i64,
        (normal.y * AXIS_QUANTIZATION).round() as i64,
        (normal.z * AXIS_QUANTIZATION).round() as i64,
    ];
    let negate = key[0] < 0 || (key[0] == 0 && (key[1] < 0 || (key[1] == 0 && key[2] < 0)));
    if negate {
        key = [-key[0], -key[1], -key[2]];
    }
    (key[0], key[1], key[2])
}

fn consider_axis(
    a: &WorldHull,
    b: &WorldHull,
    axis: Vec3,
    kind: AxisKind,
    seen: &mut HashMap<(i64, i64, i64), Vec<Vec3>>,
    best: &mut Option<BestAxis>,
) -> bool {
    let length_sq = axis.length_sq();
    if length_sq < AXIS_EPS_SQ {
        return true;
    }
    let unit = axis / length_sq.sqrt();
    if !unit.is_finite() {
        return true;
    }
    // 去重只跳过“方向几乎完全相同”的轴（点积容差 1e-12）。仅按 1e-5 量化 key 判断
    // 会把夹角 2e-6 rad 的近平行轴误合并：若先处理的轴有正重叠、被合并的轴其实分离，
    // 就会漏掉一个分离轴而产生虚假接触。量化 key 只作桶，桶内仍需严格比较方向。
    let bucket = seen.entry(axis_key(unit)).or_default();
    if bucket.iter().any(|existing| existing.dot(unit).abs() >= 1.0 - 1.0e-12) {
        return true;
    }
    bucket.push(unit);
    let (min_a, max_a) = project_interval(a, unit);
    let (min_b, max_b) = project_interval(b, unit);
    // SAT 的穿透深度必须是“沿该轴分离所需的最小平移量”。两个区间相交长度
    // `min(maxA,maxB)-max(minA,minB)` 在“一个物体完全包含于另一个”时只等于
    // 内体自身的宽度，会低估真正的推出距离并选错轴（如薄板内的小盒）。
    // 正确公式为 min(maxA-minB, maxB-minA)。
    let t_plus = max_a - min_b; // 沿 +axis 移动 B 分离所需
    let t_minus = max_b - min_a; // 沿 -axis 移动 B 分离所需
    if t_plus.min(t_minus) < -SAT_TOLERANCE {
        return false;
    }
    // 法线必须指向真实最短退出方向，而不是简单朝向 B 的质心：非对称包含时
    // （如小盒在大棱锥内偏上）最短退出可能朝向质心的反方向。相等时才用质心差定向。
    let (depth, normal) = if t_plus < t_minus {
        (t_plus, unit)
    } else if t_minus < t_plus {
        (t_minus, -unit)
    } else if unit.dot(b.center - a.center) >= 0.0 {
        (t_plus, unit)
    } else {
        (t_minus, -unit)
    };
    let overlap = depth.max(0.0);
    let score = overlap * if kind == AxisKind::Edge { 1.02 } else { 1.0 };
    if best.as_ref().map_or(true, |current| score < current.score) {
        *best = Some(BestAxis {
            normal,
            overlap,
            score,
            kind,
        });
    }
    true
}

/// 两个凸包的世界系碰撞检测。返回的 `normal` 从 `a` 指向 `b`。
pub(crate) fn collide_hull_hull(a: &WorldHull, b: &WorldHull) -> Option<Manifold> {
    if a.vertices.is_empty() || b.vertices.is_empty() || a.faces.is_empty() || b.faces.is_empty() {
        return None;
    }
    let mut best: Option<BestAxis> = None;
    let mut seen: HashMap<(i64, i64, i64), Vec<Vec3>> = HashMap::new();

    for face in &a.faces {
        if !consider_axis(a, b, face.normal, AxisKind::FaceA, &mut seen, &mut best) {
            return None;
        }
    }
    for face in &b.faces {
        if !consider_axis(a, b, face.normal, AxisKind::FaceB, &mut seen, &mut best) {
            return None;
        }
    }
    for &(a0, a1) in &a.edges {
        let edge_a = a.vertices[a1] - a.vertices[a0];
        for &(b0, b1) in &b.edges {
            let edge_b = b.vertices[b1] - b.vertices[b0];
            let axis = edge_a.cross(edge_b);
            if axis.length_sq() <= AXIS_EPS_SQ {
                continue; // 近平行边叉积退化，不提供新轴
            }
            if !consider_axis(a, b, axis, AxisKind::Edge, &mut seen, &mut best) {
                return None;
            }
        }
    }
    let best = best?;
    let (normal, contacts) = match best.kind {
        AxisKind::FaceA => face_contacts(a, b, best.normal, true),
        AxisKind::FaceB => face_contacts(a, b, best.normal, false),
        AxisKind::Edge => (
            best.normal,
            vec![edge_contact(a, b, best.normal, best.overlap)],
        ),
    };
    let contacts = if contacts.is_empty() {
        vec![support_fallback(a, b, normal, best.overlap)]
    } else {
        contacts
    };
    Some(Manifold { normal, contacts })
}

fn support_point(hull: &WorldHull, direction: Vec3) -> Vec3 {
    let mut best = hull.vertices[0];
    let mut best_projection = best.dot(direction);
    for &vertex in &hull.vertices[1..] {
        let projection = vertex.dot(direction);
        if projection > best_projection {
            best_projection = projection;
            best = vertex;
        }
    }
    best
}

fn support_fallback(a: &WorldHull, b: &WorldHull, normal: Vec3, overlap: f64) -> Contact {
    let pa = support_point(a, normal);
    let pb = support_point(b, -normal);
    Contact {
        point: (pa + pb) * 0.5,
        penetration: overlap.max(0.0),
    }
}

/// 在面上选与给定方向最对齐的面，返回（面下标，对齐度）。
fn best_aligned_face(hull: &WorldHull, direction: Vec3) -> (usize, f64) {
    let mut best_index = 0usize;
    let mut best_alignment = f64::NEG_INFINITY;
    for (index, face) in hull.faces.iter().enumerate() {
        let alignment = face.normal.dot(direction);
        if alignment > best_alignment {
            best_alignment = alignment;
            best_index = index;
        }
    }
    (best_index, best_alignment)
}

/// 面轴接触：参考面裁剪入射多边形。
///
/// 参考面取 A（外法线 ≈ `best_normal`）或 B（外法线 ≈ `-best_normal`）中与接触法线
/// 最对齐者，返回（流形法线，接触点）。
fn face_contacts(
    a: &WorldHull,
    b: &WorldHull,
    best_normal: Vec3,
    prefer_a: bool,
) -> (Vec3, Vec<Contact>) {
    let (a_index, a_alignment) = best_aligned_face(a, best_normal);
    let (b_index, b_alignment) = best_aligned_face(b, -best_normal);
    let use_a = if prefer_a {
        a_alignment >= b_alignment - 1.0e-9
    } else {
        a_alignment > b_alignment + 1.0e-9
    };
    let alignment = if use_a { a_alignment } else { b_alignment };
    if alignment <= 1.0e-6 {
        // 两侧都没有朝向接触法线的面（极端数值/非凸输入），交给支撑点退化。
        return (best_normal, Vec::new());
    }
    let (reference, incident, reference_index, ref_out_normal) = if use_a {
        let face = &a.faces[a_index];
        (a, b, a_index, face.normal)
    } else {
        let face = &b.faces[b_index];
        (b, a, b_index, face.normal)
    };
    let normal = if use_a {
        ref_out_normal
    } else {
        -ref_out_normal
    };
    let ref_face = &reference.faces[reference_index];
    let ref_point = ref_face.point;

    // 入射面：法线与参考外法线最反向（最朝向参考体）。
    let mut incident_index = 0usize;
    let mut incident_alignment = f64::INFINITY;
    for (index, face) in incident.faces.iter().enumerate() {
        let alignment = face.normal.dot(ref_out_normal);
        if alignment < incident_alignment {
            incident_alignment = alignment;
            incident_index = index;
        }
    }
    let incident_face = &incident.faces[incident_index];
    let mut poly: Vec<Vec3> = incident_face
        .indices
        .iter()
        .map(|&index| incident.vertices[index])
        .collect();

    // Sutherland–Hodgman：裁剪到参考面每条边的内侧半空间。
    // 环从外侧看逆时针，`inward = ref_normal × edge` 指向面内，因此内侧满足
    // `(p - v_i)·inward >= 0`（带 CLIP_TOLERANCE 的容差）。
    let reference_ring = &ref_face.indices;
    for k in 0..reference_ring.len() {
        let vertex_i = reference.vertices[reference_ring[k]];
        let vertex_j = reference.vertices[reference_ring[(k + 1) % reference_ring.len()]];
        let edge = vertex_j - vertex_i;
        let inward = ref_out_normal.cross(edge);
        let length = inward.length();
        if !(length > 1.0e-12) || !length.is_finite() {
            continue;
        }
        let inward = inward / length;
        let limit = vertex_i.dot(inward) - CLIP_TOLERANCE;
        poly = clip_polygon(&poly, inward, limit, false);
        if poly.is_empty() {
            break;
        }
    }

    let mut contacts: Vec<Contact> = Vec::with_capacity(poly.len());
    for point in poly {
        let penetration = -(point - ref_point).dot(ref_out_normal);
        if penetration < -CONTACT_TOLERANCE {
            continue;
        }
        if contacts
            .iter()
            .any(|existing| (existing.point - point).length_sq() < 1.0e-12)
        {
            continue;
        }
        contacts.push(Contact {
            point,
            penetration: penetration.max(0.0),
        });
    }
    contacts.sort_by(|left, right| {
        right
            .penetration
            .partial_cmp(&left.penetration)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    if contacts.len() > MAX_CONTACTS {
        contacts = select_spread_contacts(contacts, MAX_CONTACTS);
    }
    (normal, contacts)
}

/// 从按穿透降序排列的接触点中选最多 `max` 个：保留最深点，之后每次加入离已选集合
/// 最远的点。这样平面多边形（可能远多于 8 个顶点）的接触凸包仍覆盖整个支撑区域，
/// 不会因为简单截断成连续 8 个顶点而丢失质心投影、导致无法入睡或支撑偏斜。
fn select_spread_contacts(contacts: Vec<Contact>, max: usize) -> Vec<Contact> {
    if contacts.len() <= max || max == 0 {
        return contacts;
    }
    let mut selected: Vec<Contact> = Vec::with_capacity(max);
    let mut used = vec![false; contacts.len()];
    used[0] = true;
    selected.push(contacts[0].clone());
    while selected.len() < max {
        let mut best_index: Option<usize> = None;
        let mut best_distance_sq = -1.0_f64;
        for (index, contact) in contacts.iter().enumerate() {
            if used[index] {
                continue;
            }
            let mut nearest_sq = f64::INFINITY;
            for existing in &selected {
                nearest_sq = nearest_sq.min((contact.point - existing.point).length_sq());
            }
            if nearest_sq > best_distance_sq {
                best_distance_sq = nearest_sq;
                best_index = Some(index);
            }
        }
        match best_index {
            Some(index) => {
                used[index] = true;
                selected.push(contacts[index].clone());
            }
            None => break,
        }
    }
    // 选点用最远点采样保住支撑凸包，输出仍按穿透降序（第一项恒为最深点）。
    selected.sort_by(|left, right| {
        right
            .penetration
            .partial_cmp(&left.penetration)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    selected
}

/// 选沿 `direction` 的支撑边（两端点投影和最大；同分时保留全部候选）。
fn supporting_edges(hull: &WorldHull, direction: Vec3) -> Vec<(Vec3, Vec3)> {
    let mut best_sum = f64::NEG_INFINITY;
    for &(i, j) in &hull.edges {
        let sum = hull.vertices[i].dot(direction) + hull.vertices[j].dot(direction);
        if sum > best_sum {
            best_sum = sum;
        }
    }
    let tolerance = 1.0e-9 * (1.0 + hull.radius);
    let mut edges = Vec::new();
    for &(i, j) in &hull.edges {
        let sum = hull.vertices[i].dot(direction) + hull.vertices[j].dot(direction);
        if sum >= best_sum - tolerance {
            edges.push((hull.vertices[i], hull.vertices[j]));
        }
    }
    edges
}

/// 边轴接触：A 沿 +n、B 沿 -n 的支撑边最近点中点。
fn edge_contact(a: &WorldHull, b: &WorldHull, normal: Vec3, overlap: f64) -> Contact {
    let edges_a = supporting_edges(a, normal);
    let edges_b = supporting_edges(b, -normal);
    let mut best: Option<(f64, Vec3, Vec3)> = None;
    for &(a0, a1) in &edges_a {
        for &(b0, b1) in &edges_b {
            let (ca, cb) = closest_points_on_segments(a0, a1, b0, b1);
            let distance_sq = (ca - cb).length_sq();
            if best.map_or(true, |(current, _, _)| distance_sq < current) {
                best = Some((distance_sq, ca, cb));
            }
        }
    }
    match best {
        Some((_, ca, cb)) => Contact {
            point: (ca + cb) * 0.5,
            penetration: overlap.max(0.0),
        },
        None => support_fallback(a, b, normal, overlap),
    }
}

fn obb_as_world_hull(obb: &Obb) -> Option<WorldHull> {
    let mut vertices = Vec::with_capacity(8);
    for index in 0..8u8 {
        let sx = if index & 4 != 0 { 1.0 } else { -1.0 };
        let sy = if index & 2 != 0 { 1.0 } else { -1.0 };
        let sz = if index & 1 != 0 { 1.0 } else { -1.0 };
        vertices.push(
            obb.center
                + obb.axes[0] * (sx * obb.half.x)
                + obb.axes[1] * (sy * obb.half.y)
                + obb.axes[2] * (sz * obb.half.z),
        );
    }
    // 以下环序本身已是外法线逆时针；`build_geometry` 仍会按顶点均值再校正一次。
    let face_indices = vec![
        vec![6, 7, 5, 4], // +X
        vec![2, 0, 1, 3], // -X
        vec![6, 2, 3, 7], // +Y
        vec![0, 4, 5, 1], // -Y
        vec![1, 5, 7, 3], // +Z
        vec![0, 2, 6, 4], // -Z
    ];
    WorldHull::from_world_mesh(obb.center, vertices, face_indices).ok()
}

/// 凸包–OBB。返回的 `normal` 从凸包指向 OBB。
pub(crate) fn collide_hull_obb(hull: &WorldHull, obb: &Obb) -> Option<Manifold> {
    let obb_hull = obb_as_world_hull(obb)?;
    collide_hull_hull(hull, &obb_hull)
}

/// 凸包某个面多边形上离 `point`（假定位于该面平面内）最近的点。
fn closest_point_on_face(point: Vec3, face: &HullFace, vertices: &[Vec3]) -> Vec3 {
    let count = face.indices.len();
    let normal = face.normal;
    let mut inside = true;
    for k in 0..count {
        let a = vertices[face.indices[k]];
        let b = vertices[face.indices[(k + 1) % count]];
        let edge = b - a;
        let edge_length = edge.length();
        if edge_length <= 1.0e-12 {
            continue;
        }
        // 面环从外侧看逆时针：内侧点满足 ((b-a) × (p-a))·n >= 0。
        let signed_distance = edge.cross(point - a).dot(normal) / edge_length;
        if signed_distance < -1.0e-7 {
            inside = false;
            break;
        }
    }
    if inside {
        return point;
    }
    let mut best = vertices[face.indices[0]];
    let mut best_distance_sq = f64::INFINITY;
    for k in 0..count {
        let a = vertices[face.indices[k]];
        let b = vertices[face.indices[(k + 1) % count]];
        let edge = b - a;
        let length_sq = edge.length_sq();
        let t = if length_sq > 1.0e-18 {
            ((point - a).dot(edge) / length_sq).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let candidate = a + edge * t;
        let distance_sq = (point - candidate).length_sq();
        if distance_sq < best_distance_sq {
            best_distance_sq = distance_sq;
            best = candidate;
        }
    }
    best
}

/// 凸包–解析球。返回的 `normal` 从凸包指向球心。
pub(crate) fn collide_hull_sphere(hull: &WorldHull, center: Vec3, radius: f64) -> Option<Manifold> {
    if hull.faces.is_empty() || hull.vertices.is_empty() {
        return None;
    }
    let mut max_plane_distance = f64::NEG_INFINITY;
    let mut max_plane_face = 0usize;
    let mut closest_distance_sq = f64::INFINITY;
    let mut closest_point = Vec3::ZERO;
    let mut closest_face = 0usize;
    for (face_index, face) in hull.faces.iter().enumerate() {
        let plane_distance = face.normal.dot(center - face.point);
        if plane_distance > max_plane_distance {
            max_plane_distance = plane_distance;
            max_plane_face = face_index;
        }
        if plane_distance > 0.0 {
            let projected = center - face.normal * plane_distance;
            let candidate = closest_point_on_face(projected, face, &hull.vertices);
            let distance_sq = (center - candidate).length_sq();
            if distance_sq < closest_distance_sq {
                closest_distance_sq = distance_sq;
                closest_point = candidate;
                closest_face = face_index;
            }
        }
    }
    if max_plane_distance <= 0.0 {
        // 球心在凸包内（或恰在表面）：取离球心最近的面的外法线作为推出方向。
        let face = &hull.faces[max_plane_face];
        let normal = face.normal;
        let contact = center - normal * max_plane_distance;
        let penetration = (radius - max_plane_distance).max(0.0);
        return Some(Manifold {
            normal,
            contacts: vec![Contact {
                point: contact,
                penetration,
            }],
        });
    }
    let distance = closest_distance_sq.sqrt();
    if !distance.is_finite() || distance > radius + SHAPE_TOLERANCE {
        return None;
    }
    let normal = if distance > 1.0e-12 {
        (center - closest_point) / distance
    } else {
        // 球心恰在凸包表面：用最近面的外法线，避免 0 向量。
        hull.faces[closest_face].normal
    };
    Some(Manifold {
        normal,
        contacts: vec![Contact {
            point: closest_point,
            penetration: (radius - distance).max(0.0),
        }],
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::math::Quat;

    fn box_hull(half: Vec3) -> Hull {
        let (hx, hy, hz) = (half.x, half.y, half.z);
        let vertices = vec![
            Vec3::new(-hx, -hy, -hz),
            Vec3::new(hx, -hy, -hz),
            Vec3::new(-hx, hy, -hz),
            Vec3::new(hx, hy, -hz),
            Vec3::new(-hx, -hy, hz),
            Vec3::new(hx, -hy, hz),
            Vec3::new(-hx, hy, hz),
            Vec3::new(hx, hy, hz),
        ];
        // 故意打乱绕序，检查自动校正朝外与逆时针。
        let faces = vec![
            vec![0, 2, 3, 1],
            vec![4, 5, 7, 6],
            vec![0, 1, 5, 4],
            vec![2, 6, 7, 3],
            vec![0, 4, 6, 2],
            vec![1, 3, 7, 5],
        ];
        Hull::from_mesh(vertices, faces).expect("cube hull")
    }

    fn cube_hull(half: f64) -> Hull {
        box_hull(Vec3::new(half, half, half))
    }

    #[test]
    fn hull_mesh_orients_faces_outward_and_builds_unique_edges() {
        let hull = cube_hull(0.5);
        assert_eq!(hull.vertices.len(), 8);
        assert_eq!(hull.faces.len(), 6);
        assert_eq!(hull.edges.len(), 12);
        for face in &hull.faces {
            assert!((face.normal.length() - 1.0).abs() < 1.0e-12);
            assert!((face.point.length() - 0.75_f64.sqrt()).abs() < 1.0e-12);
            // 外法线与面上一点同向（原点在凸包内部）。
            assert!(face.normal.dot(face.point) > 0.0);
            let ring = &face.indices;
            for k in 0..ring.len() {
                let a = hull.vertices[ring[k]];
                let b = hull.vertices[ring[(k + 1) % ring.len()]];
                // 逆时针环：相邻边与面法线满足 (b-a) 在面内，Newell 法线与叉积一致。
                let c = hull.vertices[ring[(k + 2) % ring.len()]];
                assert!((b - a).cross(c - b).dot(face.normal) > 0.0);
            }
        }
    }

    #[test]
    fn degenerate_or_open_hull_meshes_are_rejected() {
        let tetra = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(0.0, 0.0, 1.0),
        ];
        let closed = vec![vec![0, 2, 1], vec![0, 1, 3], vec![0, 3, 2], vec![1, 2, 3]];
        assert!(Hull::from_mesh(tetra.clone(), closed).is_ok());
        // 缺一个面 → 非闭合。
        assert!(Hull::from_mesh(
            tetra.clone(),
            vec![vec![0, 2, 1], vec![0, 1, 3], vec![0, 3, 2]]
        )
        .is_err());
        // 共面点 → 退化法线。
        let flat = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(1.0, 1.0, 0.0),
        ];
        assert!(Hull::from_mesh(flat, vec![vec![0, 1, 2], vec![1, 3, 2]]).is_err());
    }

    #[test]
    fn cube_hull_against_ground_obb_has_four_contacts_and_up_normal() {
        let hull = cube_hull(0.5);
        let world = hull.to_world(Vec3::new(0.0, 0.5, 0.0), Quat::IDENTITY.axes());
        let ground = Obb::from_aabb(Vec3::new(-10.0, -1.0, -10.0), Vec3::new(10.0, 0.0, 10.0));
        let manifold = collide_hull_obb(&world, &ground).expect("touching cube must collide");
        assert!(
            manifold.normal.dot(Vec3::UNIT_Y) < -0.999,
            "normal should point hull→ground: {:?}",
            manifold.normal
        );
        assert_eq!(
            manifold.contacts.len(),
            4,
            "contacts={:?}",
            manifold.contacts
        );
        for contact in &manifold.contacts {
            assert!(
                contact.penetration < 1.0e-5,
                "resting penetration={}",
                contact.penetration
            );
        }
        // 反向（OBB 为 A）由 collide_world_shapes 翻转；这里直接验证 collide_hull_hull 的朝向。
        let ground_hull = obb_as_world_hull(&ground).unwrap();
        let manifold_ab =
            collide_hull_hull(&ground_hull, &world).expect("touching cube must collide");
        assert!(manifold_ab.normal.dot(Vec3::UNIT_Y) > 0.999);
        assert_eq!(manifold_ab.contacts.len(), 4);
    }

    #[test]
    fn cube_hull_against_cube_hull_has_expected_face_contacts() {
        let hull = cube_hull(0.5);
        let a = hull.to_world(Vec3::ZERO, Quat::IDENTITY.axes());
        let b = hull.to_world(Vec3::new(0.75, 0.0, 0.0), Quat::IDENTITY.axes());
        let manifold = collide_hull_hull(&a, &b).expect("overlapping cubes must collide");
        assert!(
            manifold.normal.dot(Vec3::UNIT_X) > 0.999,
            "normal={:?}",
            manifold.normal
        );
        assert_eq!(
            manifold.contacts.len(),
            4,
            "contacts={:?}",
            manifold.contacts
        );
        for contact in &manifold.contacts {
            assert!(
                (contact.penetration - 0.25).abs() < 1.0e-6,
                "contact={contact:?}"
            );
            // 接触点是入射面（B 的 -X 面，x=0.25）被参考面裁剪后的顶点。
            assert!(
                (contact.point.x - 0.25).abs() < 1.0e-6,
                "contact={contact:?}"
            );
            assert!(contact.point.y.abs() <= 0.5 + 1.0e-9);
            assert!(contact.point.z.abs() <= 0.5 + 1.0e-9);
        }
    }

    #[test]
    fn hull_sphere_covers_inside_outside_and_separation() {
        let hull = cube_hull(0.5);
        let world = hull.to_world(Vec3::ZERO, Quat::IDENTITY.axes());

        let top = collide_hull_sphere(&world, Vec3::new(0.0, 1.0, 0.0), 0.6)
            .expect("sphere overlaps top");
        assert!(top.normal.dot(Vec3::UNIT_Y) > 0.999);
        assert!((top.contacts[0].penetration - 0.1).abs() < 1.0e-9);
        assert!((top.contacts[0].point - Vec3::new(0.0, 0.5, 0.0)).length() < 1.0e-9);

        let side = collide_hull_sphere(&world, Vec3::new(1.0, 0.0, 0.0), 0.6)
            .expect("sphere overlaps side");
        assert!(side.normal.dot(Vec3::UNIT_X) > 0.999);
        assert!((side.contacts[0].penetration - 0.1).abs() < 1.0e-9);
        assert!((side.contacts[0].point - Vec3::new(0.5, 0.0, 0.0)).length() < 1.0e-9);

        // 球心在内部：沿最近（最浅）的面推出，穿透 = radius - s（s<=0）。
        let inside =
            collide_hull_sphere(&world, Vec3::new(0.0, 0.2, 0.0), 0.8).expect("inside sphere");
        assert!(
            inside.normal.dot(Vec3::UNIT_Y) > 0.999,
            "inside normal={:?}",
            inside.normal
        );
        assert!((inside.contacts[0].penetration - 1.1).abs() < 1.0e-9);
        assert!((inside.contacts[0].point - Vec3::new(0.0, 0.5, 0.0)).length() < 1.0e-9);

        // 斜向最近点在角点/棱上。
        let corner =
            collide_hull_sphere(&world, Vec3::new(1.0, 1.0, 0.0), 0.8).expect("corner overlap");
        let expected_normal = Vec3::new(1.0, 1.0, 0.0).normalized();
        assert!((corner.normal - expected_normal).length() < 1.0e-9);
        assert!((corner.contacts[0].penetration - (0.8 - 0.5_f64.sqrt())).abs() < 1.0e-9);
        assert!((corner.contacts[0].point - Vec3::new(0.5, 0.5, 0.0)).length() < 1.0e-9);

        assert!(collide_hull_sphere(&world, Vec3::new(0.0, 2.0, 0.0), 0.5).is_none());
    }

    #[test]
    fn crossed_rotated_rods_contact_on_their_support_edges() {
        let half = 0.1_f64;
        let overlap = 0.02_f64;
        // A：沿 X 的细长盒，绕 X 旋转 45°，最高特征是 y=s√2 的一条棱。
        let a_hull = box_hull(Vec3::new(1.0, half, half));
        let qa = Quat::from_axis_angle(Vec3::UNIT_X, 45f64.to_radians());
        let a = a_hull.to_world(Vec3::ZERO, qa.axes());
        // B：沿 Z 的细长盒，绕 Z 旋转 45°，最低特征是 y=-s√2 的一条棱，横跨在 A 上方。
        let b_hull = box_hull(Vec3::new(half, half, 1.0));
        let qb = Quat::from_axis_angle(Vec3::UNIT_Z, 45f64.to_radians());
        let top_of_a = half * 2.0_f64.sqrt();
        let b = b_hull.to_world(Vec3::new(0.0, 2.0 * top_of_a - overlap, 0.0), qb.axes());
        let manifold = collide_hull_hull(&a, &b).expect("crossed rods should touch");
        assert!(
            manifold.normal.dot(Vec3::UNIT_Y) > 0.999,
            "edge-edge normal should be +Y (A→B): {:?}",
            manifold.normal
        );
        assert_eq!(
            manifold.contacts.len(),
            1,
            "edge-edge contact should be a single point: {:?}",
            manifold.contacts
        );
        let contact = manifold.contacts[0];
        assert!(
            (contact.penetration - overlap).abs() < 1.0e-6,
            "contact={contact:?}"
        );
        assert!(contact.point.x.abs() < 1.0e-6 && contact.point.z.abs() < 1.0e-6);
        assert!((contact.point.y - (top_of_a - overlap / 2.0)).abs() < 1.0e-6);
    }

    #[test]
    fn rotated_obb_against_hull_uses_generic_sat() {
        let hull = cube_hull(0.5);
        let world = hull.to_world(Vec3::ZERO, Quat::IDENTITY.axes());
        let q = Quat::from_axis_angle(Vec3::UNIT_Z, 30f64.to_radians());
        let obb = Obb::new(Vec3::new(0.8, 0.0, 0.0), q.axes(), Vec3::new(0.5, 0.5, 0.5));
        let manifold = collide_hull_obb(&world, &obb).expect("rotated OBB overlaps cube hull");
        assert!(
            manifold.normal.dot(Vec3::UNIT_X) > 0.9,
            "normal={:?}",
            manifold.normal
        );
        assert!(!manifold.contacts.is_empty() && manifold.contacts.len() <= MAX_CONTACTS);
        assert!(manifold
            .contacts
            .iter()
            .all(|contact| contact.penetration >= 0.0));
        assert!(manifold.contacts.iter().all(|contact| {
            contact.point.x.abs() < 1.5
                && contact.point.y.abs() < 1.0
                && contact.point.z.abs() < 1.0
        }));
    }
}
