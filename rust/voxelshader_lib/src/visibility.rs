//! 视角优先：视锥提取 + 逐面可见性掩码（ADR-003 §4.2 / §5.3）。
//!
//! **视角优先准则的第一性实现**：只有「暴露面 ∧ 从当前摄像机可见」的面才会被着色。
//! 不可见面由调用方决定是否用廉价通路占位（[`crate::lighting::ShadeParams::cast_shadows`]）。
//!
//! 视锥平面用 Gribb–Hartmann 方法从 `view_projection` 矩阵提取；
//! 判断采用「内侧 `dot(n, p) + d ≥ 0`」约定。

use rayon::prelude::*;

use crate::grid::{Grid, FACE_DIRS};

/// 视锥平面：内侧满足 `dot(n, p) + d ≥ 0`。
#[derive(Clone, Copy, Debug)]
pub struct Plane {
    pub n: [f32; 3],
    pub d: f32,
}

impl Plane {
    pub fn normalized(n: [f32; 3], d: f32) -> Plane {
        let len = (n[0] * n[0] + n[1] * n[1] + n[2] * n[2]).sqrt();
        if len > 1e-12 {
            Plane { n: [n[0] / len, n[1] / len, n[2] / len], d: d / len }
        } else {
            // 退化平面：不参与剔除（d 极大使内侧测试恒真）
            Plane { n: [0.0, 0.0, 0.0], d: f32::MAX }
        }
    }

    #[inline]
    pub fn signed_distance(&self, p: [f32; 3]) -> f32 {
        self.n[0] * p[0] + self.n[1] * p[1] + self.n[2] * p[2] + self.d
    }
}

/// 6 个视锥平面（左/右/下/上/近/远）。
#[derive(Clone, Copy, Debug)]
pub struct Frustum {
    pub planes: [Plane; 6],
}

impl Frustum {
    /// 从 `view_projection` 矩阵（**列主序**，与 JOML `Matrix4f.get(float[])` 一致）提取平面。
    pub fn from_view_projection(vp: &[f32; 16]) -> Frustum {
        // glam 的 Mat4::from_cols_array 接受列主序数组
        let m = glam::Mat4::from_cols_array(vp);
        let r0 = m.row(0);
        let r1 = m.row(1);
        let r2 = m.row(2);
        let r3 = m.row(3);
        let mk = |v: glam::Vec4| Plane::normalized([v.x, v.y, v.z], v.w);
        Frustum {
            planes: [
                mk(r3 + r0), // 左
                mk(r3 - r0), // 右
                mk(r3 + r1), // 下
                mk(r3 - r1), // 上
                mk(r3 + r2), // 近
                mk(r3 - r2), // 远
            ],
        }
    }

    /// 点是否在视锥内。
    #[inline]
    pub fn contains_point(&self, p: [f32; 3]) -> bool {
        self.planes.iter().all(|pl| pl.signed_distance(p) >= 0.0)
    }

    /// 轴对齐盒是否与视锥相交（保守：不排除假阳性）。
    #[inline]
    pub fn intersects_aabb(&self, min: [f32; 3], max: [f32; 3]) -> bool {
        for pl in self.planes.iter() {
            // 取沿法线最远的角（positive vertex）；它在平面外侧 ⇒ 盒完全在外侧
            let px = if pl.n[0] >= 0.0 { max[0] } else { min[0] };
            let py = if pl.n[1] >= 0.0 { max[1] } else { min[1] };
            let pz = if pl.n[2] >= 0.0 { max[2] } else { min[2] };
            if pl.signed_distance([px, py, pz]) < 0.0 {
                return false;
            }
        }
        true
    }
}

/// 逐格计算「暴露 ∧ 面向相机 ∧ 视锥内」的面掩码。
///
/// 三层筛选（视角优先准则，ADR-003 §5.3）：
/// 1. **暴露**：相邻格不占据（[`Grid::exposed_mask`]）
/// 2. **面向相机**：`n · (camPos − 面心) > 0`（背面剔除）
/// 3. **在视锥内**：面中心对 6 个平面的内侧测试
///
/// 第 2 层是必需的：−Z 面虽在视锥内，却被本格自身的 +Z 面挡住，
/// 摄像机不可能看到它（只有第 3 层会把它误判为可见）。
///
/// `frustum == None` 时退化为"只算暴露面"（无视角优先，用于对照与调试）。
pub fn face_visibility(
    grid: &Grid,
    frustum: Option<&Frustum>,
    camera: Option<[f32; 3]>,
    exposed_only: bool,
) -> Vec<u8> {
    let dims = grid.dims;
    let n = dims.len();
    let mut mask = vec![0u8; n];
    if n == 0 {
        return mask;
    }
    let stride_yz = dims.stride_yz();
    let size_z = dims.size_z;
    let (min_x, min_y, min_z) = (dims.min_x, dims.min_y, dims.min_z);
    let pad = dims.pad;

    mask.par_iter_mut().enumerate().for_each(|(i, out)| {
        if grid.solid[i] == 0 {
            return;
        }
        let exposed = grid.exposed_mask(
            (i / stride_yz) as i32,
            ((i % stride_yz) / size_z) as i32,
            (i % size_z) as i32,
        );
        if exposed == 0 {
            return;
        }
        if exposed_only || frustum.is_none() || camera.is_none() {
            *out = exposed;
            return;
        }
        let f = frustum.unwrap();
        let cam = camera.unwrap();

        let bx = (i / stride_yz) as i32;
        let by = ((i % stride_yz) / size_z) as i32;
        let bz = (i % size_z) as i32;
        let wx = (bx - pad + min_x) as f32;
        let wy = (by - pad + min_y) as f32;
        let wz = (bz - pad + min_z) as f32;

        let bmin = [wx, wy, wz];
        let bmax = [wx + 1.0, wy + 1.0, wz + 1.0];
        if !f.intersects_aabb(bmin, bmax) {
            // 整格都在视锥外：跳过全部 6 面（视角优先的第一层剪枝）
            return;
        }

        let mut m = 0u8;
        for (bit, (dx, dy, dz)) in FACE_DIRS.iter().enumerate() {
            if exposed & (1 << bit) == 0 {
                continue;
            }
            let c = [wx + 0.5 + *dx as f32 * 0.5, wy + 0.5 + *dy as f32 * 0.5, wz + 0.5 + *dz as f32 * 0.5];

            // 背面剔除：法线须朝向摄像机
            let to_cam = [cam[0] - c[0], cam[1] - c[1], cam[2] - c[2]];
            let facing = *dx as f32 * to_cam[0] + *dy as f32 * to_cam[1] + *dz as f32 * to_cam[2];
            if facing <= 0.0 {
                continue;
            }

            if f.contains_point(c) {
                m |= 1 << bit;
            }
        }
        *out = m;
    });

    mask
}

/// 面中心的世界坐标（供 Java 侧对照与调试）。
#[inline]
pub fn face_center(block: [f32; 3], face: usize) -> [f32; 3] {
    let (dx, dy, dz) = FACE_DIRS[face];
    [
        block[0] + 0.5 + dx as f32 * 0.5,
        block[1] + 0.5 + dy as f32 * 0.5,
        block[2] + 0.5 + dz as f32 * 0.5,
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grid::Dims;

    /// 右手系透视投影（列主序），相机朝 −Z：与 MC/JOML 约定一致。
    fn perspective(fov_y_deg: f32, aspect: f32, znear: f32, zfar: f32) -> [f32; 16] {
        let f = 1.0 / (fov_y_deg.to_radians() / 2.0).tan();
        let mut m = [0.0f32; 16];
        m[0] = f / aspect;
        m[5] = f;
        m[10] = (zfar + znear) / (znear - zfar);
        m[11] = -1.0;
        m[14] = (2.0 * zfar * znear) / (znear - zfar);
        m
    }

    /// 平移视图矩阵（列主序）。
    fn translate(x: f32, y: f32, z: f32) -> [f32; 16] {
        let mut m = [0.0f32; 16];
        m[0] = 1.0;
        m[5] = 1.0;
        m[10] = 1.0;
        m[15] = 1.0;
        m[12] = x;
        m[13] = y;
        m[14] = z;
        m
    }

    /// `a * b`（列主序数组）。
    ///
    /// **此前写成 `(mb * ma)`，实际传入的是逆矩阵**，导致视锥平面整体取反、
    /// 全部可见性断言失败。矩阵乘法顺序错误是隐形错误：不报错，只是"结果反了"。
    fn mul(a: &[f32; 16], b: &[f32; 16]) -> [f32; 16] {
        let ma = glam::Mat4::from_cols_array(a);
        let mb = glam::Mat4::from_cols_array(b);
        (ma * mb).to_cols_array()
    }

    /// 相机视图矩阵（列主序）：位于 `eye`，看向 `target`，world up = +Y。
    ///
    /// **为什么必须要有它**：仅用 `translate()` 只能平移相机，朝向恒为 −Z；
    /// 于是"斜上方看"的用例实际上仍在朝 −Z 看，测出来的可见面与预期不符。
    /// 早期版本的可见性用例就是这么写错的。
    fn look_at(eye: [f32; 3], target: [f32; 3]) -> [f32; 16] {
        let e = glam::Vec3::from(eye);
        let t = glam::Vec3::from(target);
        let f = (t - e).normalize(); // 前
        let up = glam::Vec3::Y;
        let s = f.cross(up).normalize(); // 右
        let u = s.cross(f); // 上
        let mut m = glam::Mat4::IDENTITY;
        m.x_axis = glam::Vec4::new(s.x, u.x, -f.x, 0.0);
        m.y_axis = glam::Vec4::new(s.y, u.y, -f.y, 0.0);
        m.z_axis = glam::Vec4::new(s.z, u.z, -f.z, 0.0);
        m.w_axis = glam::Vec4::new(-s.dot(e), -u.dot(e), f.dot(e), 1.0);
        m.to_cols_array()
    }

    fn empty_grid(w: usize) -> (Dims, Vec<i8>, Vec<u8>) {
        let d = Dims::new(w, w, w, 0, 0, 0, 0);
        (d, vec![0i8; d.len()], vec![0u8; d.len()])
    }

    #[test]
    fn point_in_front_is_inside_frustum() {
        let vp = mul(&perspective(70.0, 1.0, 0.1, 100.0), &translate(0.0, 0.0, -10.0));
        let f = Frustum::from_view_projection(&vp);
        assert!(f.contains_point([0.0, 0.0, 0.0]), "原点在相机前方 10 格");
    }

    #[test]
    fn point_behind_camera_is_culled() {
        let vp = mul(&perspective(70.0, 1.0, 0.1, 100.0), &translate(0.0, 0.0, -10.0));
        let f = Frustum::from_view_projection(&vp);
        // 相机在原点朝 −Z（视图平移把世界 −10 映射到相机原点）
        // 世界 z=+10 恰在相机处 → 在近平面前方；z=+15 落在相机背后
        assert!(!f.contains_point([0.0, 0.0, 15.0]), "相机背后应被剔除");
        assert!(f.contains_point([0.0, 0.0, 5.0]), "相机前方 5 格应可见");
    }

    #[test]
    fn far_point_is_culled() {
        let vp = mul(&perspective(70.0, 1.0, 0.1, 100.0), &translate(0.0, 0.0, -10.0));
        let f = Frustum::from_view_projection(&vp);
        assert!(!f.contains_point([0.0, 0.0, -500.0]), "超出远平面");
    }

    #[test]
    fn aabb_intersection_is_conservative() {
        let vp = mul(&perspective(70.0, 1.0, 0.1, 100.0), &translate(0.0, 0.0, -10.0));
        let f = Frustum::from_view_projection(&vp);
        // 跨越近平面的盒（世界 z ≈ −10）：必须判为相交（保守）
        assert!(f.intersects_aabb([-0.5, -0.5, -10.5], [0.5, 0.5, -9.5]));
        // 完全在相机背后的盒（世界 z ∈ [16,17]）：必须剔除
        assert!(!f.intersects_aabb([-0.5, -0.5, 16.0], [0.5, 0.5, 17.0]));
    }

    #[test]
    fn exposed_only_ignores_frustum() {
        let d = Dims::new(3, 3, 3, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let i = |x: usize, y: usize, z: usize| x * d.stride_yz() + y * d.size_z + z;
        solid[i(1, 1, 1)] = 1;
        let fill = vec![0u8; d.len()];
        let g = Grid::new(d, &solid, &fill);

        let m = face_visibility(&g, None, None, true);
        assert_eq!(m[i(1, 1, 1)], 0b0011_1111, "6 面全暴露");

        // 相机位于 (1.5, 1.5, 20.5) 看向方块：只有朝相机的 +Z 面可见
        let cam = [1.5f32, 1.5, 20.5];
        let vp = mul(&perspective(70.0, 1.0, 0.1, 200.0), &look_at(cam, [1.5, 1.5, 1.5]));
        let f = Frustum::from_view_projection(&vp);
        let m2 = face_visibility(&g, Some(&f), Some(cam), false);
        assert_eq!(m2[i(1, 1, 1)], 1 << 4, "只应看到朝向相机的 +Z 面");
    }

    #[test]
    fn back_facing_face_is_culled() {
        let d = Dims::new(3, 3, 3, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let i = |x: usize, y: usize, z: usize| x * d.stride_yz() + y * d.size_z + z;
        solid[i(1, 1, 1)] = 1;
        let fill = vec![0u8; d.len()];
        let g = Grid::new(d, &solid, &fill);

        // 相机在 −Z 側看向方块：可见面是 −Z（bit 5），+Z 被背面剔除
        let cam = [1.5f32, 1.5, -20.5];
        let vp = mul(&perspective(70.0, 1.0, 0.1, 200.0), &look_at(cam, [1.5, 1.5, 1.5]));
        let f = Frustum::from_view_projection(&vp);
        let m = face_visibility(&g, Some(&f), Some(cam), false);
        assert_eq!(m[i(1, 1, 1)], 1 << 5, "应只看到 −Z 面");
    }

    #[test]
    fn oblique_camera_sees_two_faces() {
        let d = Dims::new(3, 3, 3, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let i = |x: usize, y: usize, z: usize| x * d.stride_yz() + y * d.size_z + z;
        solid[i(1, 1, 1)] = 1;
        let fill = vec![0u8; d.len()];
        let g = Grid::new(d, &solid, &fill);

        // 相机在 +X+Z 斜侧看向方块：应同时看到 +X 与 +Z；−X/−Z 被背面剔除
        let cam = [24.5f32, 1.5, 24.5];
        let vp = mul(&perspective(70.0, 1.0, 0.1, 200.0), &look_at(cam, [1.5, 1.5, 1.5]));
        let f = Frustum::from_view_projection(&vp);
        let m = face_visibility(&g, Some(&f), Some(cam), false);
        let got = m[i(1, 1, 1)];
        assert_eq!(got & (1 << 0), 1 << 0, "+X 应可见");
        assert_eq!(got & (1 << 4), 1 << 4, "+Z 应可见");
        assert_eq!(got & (1 << 1), 0, "−X 应被剔除");
        assert_eq!(got & (1 << 5), 0, "−Z 应被剔除");
    }

    #[test]
    fn occluded_neighbour_faces_dropped() {
        let d = Dims::new(4, 3, 3, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let i = |x: usize, y: usize, z: usize| x * d.stride_yz() + y * d.size_z + z;
        solid[i(1, 1, 1)] = 1;
        solid[i(2, 1, 1)] = 1;
        let fill = vec![0u8; d.len()];
        let g = Grid::new(d, &solid, &fill);
        let m = face_visibility(&g, None, None, true);
        assert_eq!(m[i(1, 1, 1)] & 1, 0, "+X 面被邻居遮住");
        assert_eq!(m[i(2, 1, 1)] & 0b10, 0, "−X 面被邻居遮住");
    }

    #[test]
    fn face_center_matches_normal_offset() {
        let c = face_center([10.0, 20.0, 30.0], 2); // +Y
        assert_eq!(c, [10.5, 21.0, 30.5]);
        let c2 = face_center([10.0, 20.0, 30.0], 5); // −Z
        assert_eq!(c2, [10.5, 20.5, 30.0]);
    }

    #[test]
    fn empty_grid_produces_empty_mask() {
        let (d, solid, fill) = empty_grid(4);
        let g = Grid::new(d, &solid, &fill);
        let m = face_visibility(&g, None, None, true);
        assert!(m.iter().all(|b| *b == 0));
    }
}
