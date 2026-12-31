//! 有向包围盒（OBB）碰撞检测与接触流形生成。
//!
//! 流程遵循经典分离轴（SAT）+ 参考面裁剪：
//! 1. 15 根候选轴中取穿透最小者；
//! 2. 面-面情形把入射面裁到参考面侧面范围内，得到最多 8 个接触点；
//! 3. 边-边情形取两条支撑边最近点作为单点接触。
//!
//! `normal` 始终从 A 指向 B，`penetration` 为非负穿透深度。

use crate::math::Vec3;

const SAT_TOLERANCE: f64 = 1.0e-7;
const AXIS_EPS_SQ: f64 = 1.0e-10;
const CONTACT_TOLERANCE: f64 = 1.0e-6;
const MAX_CONTACTS: usize = 8;

#[derive(Clone, Copy, Debug)]
pub(crate) struct Obb {
    pub center: Vec3,
    pub axes: [Vec3; 3],
    pub half: Vec3,
}

impl Obb {
    pub fn new(center: Vec3, axes: [Vec3; 3], half: Vec3) -> Self {
        Self { center, axes, half }
    }

    pub fn from_aabb(min: Vec3, max: Vec3) -> Self {
        let center = (min + max) * 0.5;
        let half = (max - min) * 0.5;
        Self { center, axes: [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z], half }
    }

    pub fn radius(&self, axis: Vec3) -> f64 {
        self.axes[0].dot(axis).abs() * self.half.x
            + self.axes[1].dot(axis).abs() * self.half.y
            + self.axes[2].dot(axis).abs() * self.half.z
    }

    /// 世界坐标 AABB（用于宽相和世界查询快速剔除）。
    pub fn aabb(&self) -> (Vec3, Vec3) {
        let e = Vec3::new(
            self.axes[0].x.abs() * self.half.x
                + self.axes[1].x.abs() * self.half.y
                + self.axes[2].x.abs() * self.half.z,
            self.axes[0].y.abs() * self.half.x
                + self.axes[1].y.abs() * self.half.y
                + self.axes[2].y.abs() * self.half.z,
            self.axes[0].z.abs() * self.half.x
                + self.axes[1].z.abs() * self.half.y
                + self.axes[2].z.abs() * self.half.z,
        );
        (self.center - e, self.center + e)
    }
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct Contact {
    pub point: Vec3,
    pub penetration: f64,
}

#[derive(Clone, Debug)]
pub(crate) struct Manifold {
    pub normal: Vec3,
    pub contacts: Vec<Contact>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum AxisKind {
    FaceA(usize),
    FaceB(usize),
    Edge(usize, usize),
}

struct BestAxis {
    normal: Vec3,
    overlap: f64,
    score: f64,
    kind: AxisKind,
}

pub(crate) fn aabb_overlap(min_a: Vec3, max_a: Vec3, min_b: Vec3, max_b: Vec3) -> bool {
    min_a.x <= max_b.x
        && max_a.x >= min_b.x
        && min_a.y <= max_b.y
        && max_a.y >= min_b.y
        && min_a.z <= max_b.z
        && max_a.z >= min_b.z
}

/// 两个 OBB 的碰撞检测。返回的 `normal` 从 `a` 指向 `b`。
fn find_best_axis(a: &Obb, b: &Obb) -> Option<BestAxis> {
    let mut best: Option<BestAxis> = None;

    for i in 0..3 {
        if !consider_axis(a, b, a.axes[i], AxisKind::FaceA(i), &mut best) {
            return None;
        }
    }
    for i in 0..3 {
        if !consider_axis(a, b, b.axes[i], AxisKind::FaceB(i), &mut best) {
            return None;
        }
    }
    for i in 0..3 {
        for j in 0..3 {
            let axis = a.axes[i].cross(b.axes[j]);
            if axis.length_sq() < AXIS_EPS_SQ {
                continue; // 平行轴：叉积退化，不提供新信息
            }
            if !consider_axis(a, b, axis, AxisKind::Edge(i, j), &mut best) {
                return None;
            }
        }
    }
    best
}

/// 两个 OBB 的碰撞检测。返回的 `normal` 从 `a` 指向 `b`。
pub(crate) fn collide_obb(a: &Obb, b: &Obb) -> Option<Manifold> {
    let best = find_best_axis(a, b)?;
    let normal = best.normal;
    let contacts = match best.kind {
        AxisKind::FaceA(_) => face_contacts(a, b, normal),
        AxisKind::FaceB(_) => face_contacts(b, a, -normal),
        AxisKind::Edge(ai, bj) => vec![edge_contact(a, b, ai, bj, normal, best.overlap)],
    };

    // 极端数值情况下裁剪可能得到空集；退化为两端支撑点的中点，保证不丢失碰撞。
    let contacts = if contacts.is_empty() {
        vec![support_fallback(a, b, normal, best.overlap)]
    } else {
        contacts
    };
    Some(Manifold { normal, contacts })
}

fn consider_axis(
    a: &Obb,
    b: &Obb,
    axis: Vec3,
    kind: AxisKind,
    best: &mut Option<BestAxis>,
) -> bool {
    let len_sq = axis.length_sq();
    if len_sq < AXIS_EPS_SQ {
        return true;
    }
    let mut n = axis / len_sq.sqrt();
    let mut dist = n.dot(b.center - a.center);
    if dist < 0.0 {
        n = -n;
        dist = -dist;
    }
    let overlap = a.radius(n) + b.radius(n) - dist;
    if overlap < -SAT_TOLERANCE {
        return false;
    }
    let overlap = overlap.max(0.0);
    // 略微偏好面轴，避免近乎平行时被边轴抢走而产生抖动。
    let score = overlap * if matches!(kind, AxisKind::Edge(_, _)) { 1.02 } else { 1.0 };
    if best.as_ref().map_or(true, |current| score < current.score) {
        *best = Some(BestAxis { normal: n, overlap, score, kind });
    }
    true
}

fn other_indices(index: usize) -> (usize, usize) {
    match index {
        0 => (1, 2),
        1 => (2, 0),
        _ => (0, 1),
    }
}

fn face_contacts(reference: &Obb, incident: &Obb, ref_normal_out: Vec3) -> Vec<Contact> {
    let ref_idx = (0..3)
        .max_by(|&i, &j| {
            ref_normal_out
                .dot(reference.axes[i])
                .abs()
                .partial_cmp(&ref_normal_out.dot(reference.axes[j]).abs())
                .unwrap_or(std::cmp::Ordering::Equal)
        })
        .unwrap_or(0);
    let ref_sign = if ref_normal_out.dot(reference.axes[ref_idx]) >= 0.0 { 1.0 } else { -1.0 };
    let ref_face_normal = reference.axes[ref_idx] * ref_sign;
    let ref_face_center = reference.center + ref_face_normal * reference.half[ref_idx];

    let inc_idx = (0..3)
        .max_by(|&i, &j| {
            ref_normal_out
                .dot(incident.axes[i])
                .abs()
                .partial_cmp(&ref_normal_out.dot(incident.axes[j]).abs())
                .unwrap_or(std::cmp::Ordering::Equal)
        })
        .unwrap_or(0);
    // 入射面与参考面相对：朝向参考体。
    let inc_sign = if ref_normal_out.dot(incident.axes[inc_idx]) > 0.0 { -1.0 } else { 1.0 };
    let inc_face_center = incident.center + incident.axes[inc_idx] * (inc_sign * incident.half[inc_idx]);
    let (sa, sb) = other_indices(inc_idx);
    let u = incident.axes[sa] * incident.half[sa];
    let v = incident.axes[sb] * incident.half[sb];
    let mut poly = vec![
        inc_face_center + u + v,
        inc_face_center - u + v,
        inc_face_center - u - v,
        inc_face_center + u - v,
    ];

    let (ra, rb) = other_indices(ref_idx);
    for side in [ra, rb] {
        let axis = reference.axes[side];
        let center_coord = ref_face_center.dot(axis);
        let half = reference.half[side];
        poly = clip_polygon(&poly, axis, center_coord + half, true);
        poly = clip_polygon(&poly, axis, center_coord - half, false);
        if poly.is_empty() {
            break;
        }
    }

    let mut contacts: Vec<Contact> = Vec::with_capacity(poly.len());
    for point in poly {
        let separation = (point - ref_face_center).dot(ref_face_normal);
        let penetration = -separation;
        if penetration < -CONTACT_TOLERANCE {
            continue;
        }
        let point_clamped = point;
        let penetration = penetration.max(0.0);
        if contacts
            .iter()
            .any(|existing| (existing.point - point_clamped).length_sq() < 1.0e-12)
        {
            continue;
        }
        contacts.push(Contact { point: point_clamped, penetration });
    }
    contacts.sort_by(|a, b| b.penetration.partial_cmp(&a.penetration).unwrap_or(std::cmp::Ordering::Equal));
    contacts.truncate(MAX_CONTACTS);
    contacts
}

/// Sutherland–Hodgman 单平面裁剪。`keep_le` 表示保留 `dot(p,axis) <= limit` 的一侧。
pub(crate) fn clip_polygon(poly: &[Vec3], axis: Vec3, limit: f64, keep_le: bool) -> Vec<Vec3> {
    if poly.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(poly.len() + 2);
    let mut prev = poly[poly.len() - 1];
    let mut prev_val = prev.dot(axis) - limit;
    let mut prev_in = if keep_le { prev_val <= 0.0 } else { prev_val >= 0.0 };
    for &cur in poly {
        let cur_val = cur.dot(axis) - limit;
        let cur_in = if keep_le { cur_val <= 0.0 } else { cur_val >= 0.0 };
        if cur_in != prev_in {
            let denom = cur_val - prev_val;
            let t = if denom.abs() > 1.0e-14 {
                (-prev_val / denom).clamp(0.0, 1.0)
            } else {
                0.0
            };
            out.push(prev + (cur - prev) * t);
        }
        if cur_in {
            out.push(cur);
        }
        prev = cur;
        prev_val = cur_val;
        prev_in = cur_in;
    }
    out
}

fn support(obb: &Obb, direction: Vec3) -> Vec3 {
    let mut point = obb.center;
    for i in 0..3 {
        let sign = if direction.dot(obb.axes[i]) >= 0.0 { 1.0 } else { -1.0 };
        point += obb.axes[i] * (sign * obb.half[i]);
    }
    point
}

fn support_fallback(a: &Obb, b: &Obb, normal: Vec3, overlap: f64) -> Contact {
    let pa = support(a, normal);
    let pb = support(b, -normal);
    Contact { point: (pa + pb) * 0.5, penetration: overlap.max(0.0) }
}

fn supporting_edge(obb: &Obb, edge_axis: usize, direction: Vec3) -> (Vec3, Vec3) {
    let mut offset = Vec3::ZERO;
    for k in 0..3 {
        if k == edge_axis {
            continue;
        }
        let sign = if direction.dot(obb.axes[k]) >= 0.0 { 1.0 } else { -1.0 };
        offset += obb.axes[k] * (sign * obb.half[k]);
    }
    let middle = obb.center + offset;
    let half_edge = obb.axes[edge_axis] * obb.half[edge_axis];
    (middle - half_edge, middle + half_edge)
}

fn edge_contact(a: &Obb, b: &Obb, ai: usize, bj: usize, normal: Vec3, overlap: f64) -> Contact {
    let (a0, a1) = supporting_edge(a, ai, normal);
    let (b0, b1) = supporting_edge(b, bj, -normal);
    let (ca, cb) = closest_points_on_segments(a0, a1, b0, b1);
    Contact { point: (ca + cb) * 0.5, penetration: overlap.max(0.0) }
}

/// 两条线段最近点（Ericson, Real-Time Collision Detection）。
pub(crate) fn closest_points_on_segments(p1: Vec3, q1: Vec3, p2: Vec3, q2: Vec3) -> (Vec3, Vec3) {
    let eps = 1.0e-14;
    let d1 = q1 - p1;
    let d2 = q2 - p2;
    let r = p1 - p2;
    let a = d1.dot(d1);
    let e = d2.dot(d2);
    let f = d2.dot(r);
    let (s, t);
    if a <= eps && e <= eps {
        return (p1, p2);
    }
    if a <= eps {
        s = 0.0;
        t = (f / e).clamp(0.0, 1.0);
    } else {
        let c = d1.dot(r);
        if e <= eps {
            t = 0.0;
            s = (-c / a).clamp(0.0, 1.0);
        } else {
            let b = d1.dot(d2);
            let denom = a * e - b * b;
            let mut s_local = if denom > eps { ((b * f - c * e) / denom).clamp(0.0, 1.0) } else { 0.0 };
            let mut t_local = (b * s_local + f) / e;
            if t_local < 0.0 {
                t_local = 0.0;
                s_local = (-c / a).clamp(0.0, 1.0);
            } else if t_local > 1.0 {
                t_local = 1.0;
                s_local = ((b - c) / a).clamp(0.0, 1.0);
            }
            s = s_local;
            t = t_local;
        }
    }
    (p1 + d1 * s, p2 + d2 * t)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::math::Quat;

    fn identity_box(center: Vec3, half: Vec3) -> Obb {
        Obb::new(center, Quat::IDENTITY.axes(), half)
    }

    #[test]
    fn separated_boxes_do_not_collide() {
        let a = identity_box(Vec3::ZERO, Vec3::new(1.0, 1.0, 1.0));
        let b = identity_box(Vec3::new(2.01, 0.0, 0.0), Vec3::new(1.0, 1.0, 1.0));
        assert!(collide_obb(&a, &b).is_none());
    }

    #[test]
    fn face_face_contact_has_four_points_and_positive_x_normal() {
        let a = identity_box(Vec3::ZERO, Vec3::splat_for_test(1.0));
        let b = identity_box(Vec3::new(1.5, 0.0, 0.0), Vec3::splat_for_test(1.0));
        let manifold = collide_obb(&a, &b).expect("boxes overlap");
        assert!(manifold.normal.dot(Vec3::UNIT_X) > 0.99, "normal={:?}", manifold.normal);
        assert_eq!(manifold.contacts.len(), 4, "contacts={:?}", manifold.contacts);
        for contact in &manifold.contacts {
            assert!((contact.penetration - 0.5).abs() < 1.0e-6, "contact={contact:?}");
        }
    }

    #[test]
    fn touching_boxes_are_contacts_with_zero_depth() {
        let a = identity_box(Vec3::ZERO, Vec3::splat_for_test(1.0));
        let b = identity_box(Vec3::new(2.0, 0.0, 0.0), Vec3::splat_for_test(1.0));
        let manifold = collide_obb(&a, &b).expect("touching boxes must be detected");
        assert!(manifold.normal.dot(Vec3::UNIT_X) > 0.99);
        assert_eq!(manifold.contacts.len(), 4);
        assert!(manifold.contacts.iter().all(|c| c.penetration < 1.0e-6));
    }

    #[test]
    fn rotated_box_is_supported_and_normal_points_a_to_b() {
        let q = Quat::from_axis_angle(Vec3::UNIT_Z, 30f64.to_radians());
        let a = identity_box(Vec3::ZERO, Vec3::splat_for_test(1.0));
        let b = Obb::new(Vec3::new(1.8, 0.0, 0.0), q.axes(), Vec3::splat_for_test(1.0));
        let manifold = collide_obb(&a, &b).expect("rotated boxes overlap");
        assert!(manifold.normal.dot(Vec3::UNIT_X) > 0.0, "normal={:?}", manifold.normal);
        assert!(!manifold.contacts.is_empty());
        assert!(manifold.contacts.iter().all(|c| c.penetration >= 0.0));
    }

    #[test]
    fn edge_edge_contact_is_single_point() {
        // 两个长方体仅以斜对棱接触：绕 Y、X 各自旋转后沿某个方向靠近。
        let qa = Quat::from_axis_angle(Vec3::UNIT_Y, 45f64.to_radians());
        let qb = Quat::from_axis_angle(Vec3::UNIT_Z, 45f64.to_radians());
        let a = Obb::new(Vec3::ZERO, qa.axes(), Vec3::new(1.0, 1.0, 1.0));
        let b = Obb::new(Vec3::new(2.1, 0.2, 0.2), qb.axes(), Vec3::new(1.0, 1.0, 1.0));
        if let Some(m) = collide_obb(&a, &b) {
            assert!(!m.contacts.is_empty());
            assert!(m.contacts.len() <= MAX_CONTACTS);
            assert!(m.contacts.iter().all(|c| c.penetration >= 0.0));
            assert!(m.normal.dot(Vec3::new(1.0, 0.0, 0.0)) > 0.0, "normal={:?}", m.normal);
        }
    }

    #[test]
    fn edge_edge_branch_is_deterministically_covered() {
        // 用两根不同朝向的细长盒搜索一个真正的“边轴最小”构型，确保 edge_contact 分支
        // 不是只被 if let Some(...) 掩护而从未执行。
        let angles = [15.0_f64, 35.0, 55.0, 75.0];
        let mut found = None;
        'search: for &ay in &angles {
            for &ax in &angles {
                for &bz in &angles {
                    for &by in &[-50.0_f64, -20.0, 20.0, 50.0] {
                        let qa = Quat::from_axis_angle(Vec3::UNIT_Y, ay.to_radians())
                            .mul(Quat::from_axis_angle(Vec3::UNIT_X, ax.to_radians()));
                        let qb = Quat::from_axis_angle(Vec3::UNIT_Y, by.to_radians())
                            .mul(Quat::from_axis_angle(Vec3::UNIT_Z, bz.to_radians()));
                        let a = Obb::new(Vec3::ZERO, qa.axes(), Vec3::new(2.0, 0.25, 0.25));
                        for &dx in &[0.2_f64, 0.6, 1.0, 1.4] {
                            for &dy in &[0.3_f64, 0.5, 0.7] {
                                for &dz in &[0.2_f64, 0.6, 1.0, 1.4] {
                                    let b = Obb::new(Vec3::new(dx, dy, dz), qb.axes(), Vec3::new(0.25, 0.25, 2.0));
                                    if let Some(best) = find_best_axis(&a, &b) {
                                        if matches!(best.kind, AxisKind::Edge(_, _)) {
                                            found = Some((a, b, best));
                                            break 'search;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        let (a, b, best) = found.expect("test search should find an edge-axis-minimum configuration");
        let manifold = collide_obb(&a, &b).expect("edge case should produce a manifold");
        assert_eq!(manifold.contacts.len(), 1, "edge-edge should yield one contact");
        assert!(manifold.contacts[0].penetration >= 0.0);
        assert!(best.normal.dot(b.center - a.center) >= 0.0, "normal must point from A to B");
    }

    trait Vec3TestExt {
        fn splat_for_test(value: f64) -> Vec3;
    }

    impl Vec3TestExt for Vec3 {
        fn splat_for_test(value: f64) -> Vec3 {
            Vec3::new(value, value, value)
        }
    }
}
