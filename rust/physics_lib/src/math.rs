//! 物理内核使用的最小三维数学库（不依赖第三方 crate）。
//!
//! 所有函数只处理 `f64`，FFI 层在边界处转换为 `f32`。

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub(crate) struct Vec3 {
    pub x: f64,
    pub y: f64,
    pub z: f64,
}

impl Vec3 {
    pub const ZERO: Self = Self { x: 0.0, y: 0.0, z: 0.0 };
    pub const UNIT_X: Self = Self { x: 1.0, y: 0.0, z: 0.0 };
    pub const UNIT_Y: Self = Self { x: 0.0, y: 1.0, z: 0.0 };
    pub const UNIT_Z: Self = Self { x: 0.0, y: 0.0, z: 1.0 };

    pub const fn new(x: f64, y: f64, z: f64) -> Self {
        Self { x, y, z }
    }

    pub fn dot(self, other: Self) -> f64 {
        self.x * other.x + self.y * other.y + self.z * other.z
    }

    pub fn cross(self, other: Self) -> Self {
        Self {
            x: self.y * other.z - self.z * other.y,
            y: self.z * other.x - self.x * other.z,
            z: self.x * other.y - self.y * other.x,
        }
    }

    pub fn length_sq(self) -> f64 {
        self.dot(self)
    }

    pub fn length(self) -> f64 {
        self.length_sq().sqrt()
    }

    #[cfg(test)]
    pub fn normalized(self) -> Self {
        let length = self.length();
        if length <= 1.0e-12 || !length.is_finite() {
            Self::ZERO
        } else {
            self / length
        }
    }

    pub fn is_finite(self) -> bool {
        self.x.is_finite() && self.y.is_finite() && self.z.is_finite()
    }
}

impl std::ops::Add for Vec3 {
    type Output = Self;

    fn add(self, rhs: Self) -> Self {
        Self::new(self.x + rhs.x, self.y + rhs.y, self.z + rhs.z)
    }
}

impl std::ops::AddAssign for Vec3 {
    fn add_assign(&mut self, rhs: Self) {
        *self = *self + rhs;
    }
}

impl std::ops::SubAssign for Vec3 {
    fn sub_assign(&mut self, rhs: Self) {
        *self = *self - rhs;
    }
}

impl std::ops::Sub for Vec3 {
    type Output = Self;

    fn sub(self, rhs: Self) -> Self {
        Self::new(self.x - rhs.x, self.y - rhs.y, self.z - rhs.z)
    }
}

impl std::ops::Neg for Vec3 {
    type Output = Self;

    fn neg(self) -> Self {
        Self::new(-self.x, -self.y, -self.z)
    }
}

impl std::ops::Mul<f64> for Vec3 {
    type Output = Self;

    fn mul(self, rhs: f64) -> Self {
        Self::new(self.x * rhs, self.y * rhs, self.z * rhs)
    }
}

impl std::ops::Div<f64> for Vec3 {
    type Output = Self;

    fn div(self, rhs: f64) -> Self {
        Self::new(self.x / rhs, self.y / rhs, self.z / rhs)
    }
}

impl std::ops::Index<usize> for Vec3 {
    type Output = f64;

    fn index(&self, index: usize) -> &Self::Output {
        match index {
            0 => &self.x,
            1 => &self.y,
            2 => &self.z,
            _ => panic!("Vec3 index out of range: {index}"),
        }
    }
}

impl std::ops::IndexMut<usize> for Vec3 {
    fn index_mut(&mut self, index: usize) -> &mut Self::Output {
        match index {
            0 => &mut self.x,
            1 => &mut self.y,
            2 => &mut self.z,
            _ => panic!("Vec3 index out of range: {index}"),
        }
    }
}

/// 行主序 3×3 矩阵。惯量张量用它保存局部/世界系下的完整矩阵（含惯量积）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct Mat3 {
    pub rows: [[f64; 3]; 3],
}

impl Mat3 {
    pub const ZERO: Self = Self { rows: [[0.0; 3]; 3] };
    pub const IDENTITY: Self = Self {
        rows: [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]],
    };

    /// 以三个列向量构造矩阵（`axes` 恰为旋转矩阵的三列）。
    #[cfg(test)]
    pub fn from_columns(columns: [Vec3; 3]) -> Self {
        Self {
            rows: [
                [columns[0].x, columns[1].x, columns[2].x],
                [columns[0].y, columns[1].y, columns[2].y],
                [columns[0].z, columns[1].z, columns[2].z],
            ],
        }
    }

    pub fn from_diagonal(diagonal: Vec3) -> Self {
        Self {
            rows: [
                [diagonal.x, 0.0, 0.0],
                [0.0, diagonal.y, 0.0],
                [0.0, 0.0, diagonal.z],
            ],
        }
    }

    pub fn from_outer_product(v: Vec3) -> Self {
        Self {
            rows: [
                [v.x * v.x, v.x * v.y, v.x * v.z],
                [v.y * v.x, v.y * v.y, v.y * v.z],
                [v.z * v.x, v.z * v.y, v.z * v.z],
            ],
        }
    }

    pub fn mul_vec(self, v: Vec3) -> Vec3 {
        Vec3::new(
            self.rows[0][0] * v.x + self.rows[0][1] * v.y + self.rows[0][2] * v.z,
            self.rows[1][0] * v.x + self.rows[1][1] * v.y + self.rows[1][2] * v.z,
            self.rows[2][0] * v.x + self.rows[2][1] * v.y + self.rows[2][2] * v.z,
        )
    }

    #[cfg(test)]
    pub fn mul(self, rhs: Self) -> Self {
        let mut rows = [[0.0; 3]; 3];
        for i in 0..3 {
            for j in 0..3 {
                rows[i][j] = self.rows[i][0] * rhs.rows[0][j]
                    + self.rows[i][1] * rhs.rows[1][j]
                    + self.rows[i][2] * rhs.rows[2][j];
            }
        }
        Self { rows }
    }

    pub fn add(self, rhs: Self) -> Self {
        let mut rows = [[0.0; 3]; 3];
        for i in 0..3 {
            for j in 0..3 {
                rows[i][j] = self.rows[i][j] + rhs.rows[i][j];
            }
        }
        Self { rows }
    }

    pub fn sub(self, rhs: Self) -> Self {
        let mut rows = [[0.0; 3]; 3];
        for i in 0..3 {
            for j in 0..3 {
                rows[i][j] = self.rows[i][j] - rhs.rows[i][j];
            }
        }
        Self { rows }
    }

    pub fn scale(self, factor: f64) -> Self {
        let mut rows = [[0.0; 3]; 3];
        for i in 0..3 {
            for j in 0..3 {
                rows[i][j] = self.rows[i][j] * factor;
            }
        }
        Self { rows }
    }

    #[cfg(test)]
    pub fn transpose(self) -> Self {
        let mut rows = [[0.0; 3]; 3];
        for i in 0..3 {
            for j in 0..3 {
                rows[i][j] = self.rows[j][i];
            }
        }
        Self { rows }
    }

    pub fn trace(self) -> f64 {
        self.rows[0][0] + self.rows[1][1] + self.rows[2][2]
    }

    pub fn is_finite(self) -> bool {
        self.rows.iter().flatten().all(|value| value.is_finite())
    }

    pub fn determinant(self) -> f64 {
        let m = self.rows;
        m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
            - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
            + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
    }

    /// 3×3 逆矩阵。奇异、非有限或量级上不可逆时返回零矩阵，供求解器安全退化。
    pub fn inverse(self) -> Self {
        let m = self.rows;
        let c00 = m[1][1] * m[2][2] - m[1][2] * m[2][1];
        let c01 = m[1][2] * m[2][0] - m[1][0] * m[2][2];
        let c02 = m[1][0] * m[2][1] - m[1][1] * m[2][0];
        let det = self.determinant();
        let scale = m
            .iter()
            .flatten()
            .fold(0.0_f64, |acc, value| acc.max(value.abs()));
        if !det.is_finite()
            || !scale.is_finite()
            || scale <= 0.0
            || det.abs() <= 1.0e-18 * scale * scale * scale
        {
            return Self::ZERO;
        }
        let inv_det = 1.0 / det;
        let rows = [
            [
                c00 * inv_det,
                (m[0][2] * m[2][1] - m[0][1] * m[2][2]) * inv_det,
                (m[0][1] * m[1][2] - m[0][2] * m[1][1]) * inv_det,
            ],
            [
                c01 * inv_det,
                (m[0][0] * m[2][2] - m[0][2] * m[2][0]) * inv_det,
                (m[0][2] * m[1][0] - m[0][0] * m[1][2]) * inv_det,
            ],
            [
                c02 * inv_det,
                (m[0][1] * m[2][0] - m[0][0] * m[2][1]) * inv_det,
                (m[0][0] * m[1][1] - m[0][1] * m[1][0]) * inv_det,
            ],
        ];
        let result = Self { rows };
        if result.is_finite() {
            result
        } else {
            Self::ZERO
        }
    }
}

/// 单位四元数，`x,y,z` 为虚部，`w` 为实部，表示「局部 → 世界」的主动旋转。
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct Quat {
    pub x: f64,
    pub y: f64,
    pub z: f64,
    pub w: f64,
}

impl Quat {
    pub const IDENTITY: Self = Self { x: 0.0, y: 0.0, z: 0.0, w: 1.0 };

    pub const fn new(x: f64, y: f64, z: f64, w: f64) -> Self {
        Self { x, y, z, w }
    }

    pub fn from_axis_angle(axis: Vec3, angle: f64) -> Self {
        let half = angle * 0.5;
        let s = half.sin();
        Self::new(axis.x * s, axis.y * s, axis.z * s, half.cos())
    }

    pub fn length(self) -> f64 {
        (self.x * self.x + self.y * self.y + self.z * self.z + self.w * self.w).sqrt()
    }

    pub fn normalized(self) -> Self {
        let len = self.length();
        if len <= 1.0e-12 || !len.is_finite() {
            return Self::IDENTITY;
        }
        let inv = 1.0 / len;
        Self::new(self.x * inv, self.y * inv, self.z * inv, self.w * inv)
    }

    /// Hamilton 乘积：旋转效果等价于先应用 `rhs`，再应用 `self`。
    pub fn mul(self, rhs: Self) -> Self {
        Self::new(
            self.w * rhs.x + self.x * rhs.w + self.y * rhs.z - self.z * rhs.y,
            self.w * rhs.y - self.x * rhs.z + self.y * rhs.w + self.z * rhs.x,
            self.w * rhs.z + self.x * rhs.y - self.y * rhs.x + self.z * rhs.w,
            self.w * rhs.w - self.x * rhs.x - self.y * rhs.y - self.z * rhs.z,
        )
    }

    /// 对向量执行 `q * v * q⁻¹`（主动旋转）。
    pub fn rotate(self, v: Vec3) -> Vec3 {
        let qv = Vec3::new(self.x, self.y, self.z);
        let t = qv.cross(v) * 2.0;
        v + t * self.w + qv.cross(t)
    }

    /// 四元数对应的旋转矩阵三列，即局部 X/Y/Z 轴在世界中的方向。
    pub fn axes(self) -> [Vec3; 3] {
        [
            self.rotate(Vec3::UNIT_X),
            self.rotate(Vec3::UNIT_Y),
            self.rotate(Vec3::UNIT_Z),
        ]
    }

    /// 用世界角速度积分姿态：`q' = exp(ω·dt) * q`。
    pub fn integrate_world(self, omega: Vec3, dt: f64) -> Self {
        let speed = omega.length();
        if speed <= 1.0e-12 {
            return self;
        }
        let delta = Self::from_axis_angle(omega / speed, speed * dt);
        delta.mul(self).normalized()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rotate_like_shape_tool(pitch_deg: f64, yaw_deg: f64, roll_deg: f64, p: Vec3) -> Vec3 {
        let cos_y = yaw_deg.to_radians().cos();
        let sin_y = yaw_deg.to_radians().sin();
        let x1 = p.x * cos_y - p.z * sin_y;
        let y1 = p.y;
        let z1 = p.x * sin_y + p.z * cos_y;

        let cos_p = pitch_deg.to_radians().cos();
        let sin_p = pitch_deg.to_radians().sin();
        let x2 = x1;
        let y2 = y1 * cos_p - z1 * sin_p;
        let z2 = y1 * sin_p + z1 * cos_p;

        let cos_r = roll_deg.to_radians().cos();
        let sin_r = roll_deg.to_radians().sin();
        Vec3::new(
            x2 * cos_r - y2 * sin_r,
            x2 * sin_r + y2 * cos_r,
            z2,
        )
    }

    #[test]
    fn quaternion_matches_shape_tool_euler_order() {
        let cases: [(f64, f64, f64); 7] = [
            (0.0, 0.0, 0.0),
            (30.0, 0.0, 0.0),
            (0.0, 90.0, 0.0),
            (0.0, -35.0, 0.0),
            (25.0, 40.0, -20.0),
            (-75.0, 130.0, 165.0),
            (180.0, -180.0, 180.0),
        ];
        for &(pitch, yaw, roll) in &cases {
            // ShapeTool.rotatePoint 先绕 Y 轴按其自身公式旋转 yaw，再绕 X 轴 pitch，
            // 最后绕 Z 轴 roll。它的 Y 轴正向与标准右手 Y 轴相反，故这里取 -yaw。
            let qy = Quat::from_axis_angle(Vec3::UNIT_Y, -yaw.to_radians());
            let qx = Quat::from_axis_angle(Vec3::UNIT_X, pitch.to_radians());
            let qz = Quat::from_axis_angle(Vec3::UNIT_Z, roll.to_radians());
            let q = qz.mul(qx).mul(qy).normalized();

            for p in [
                Vec3::new(1.0, 0.0, 0.0),
                Vec3::new(0.0, 1.0, 0.0),
                Vec3::new(0.0, 0.0, 1.0),
                Vec3::new(2.5, -3.0, 4.25),
            ] {
                let got = q.rotate(p);
                let want = rotate_like_shape_tool(pitch, yaw, roll, p);
                let diff = (got - want).length();
                assert!(diff < 1.0e-10, "euler=({pitch},{yaw},{roll}) p={p:?} got={got:?} want={want:?}");
            }
        }
    }

    #[test]
    fn axis_angle_rotations_follow_right_hand_rule() {
        let qy = Quat::from_axis_angle(Vec3::UNIT_Y, 90f64.to_radians());
        let got = qy.rotate(Vec3::UNIT_X);
        assert!((got - Vec3::new(0.0, 0.0, -1.0)).length() < 1.0e-12, "got={got:?}");

        // 四元数连续旋转的乘法顺序：q1*q2 先作用 q2。
        let qz = Quat::from_axis_angle(Vec3::UNIT_Z, 90f64.to_radians());
        let combo = qz.mul(qy);
        let got = combo.rotate(Vec3::UNIT_X); // Y 90: X -> -Z，再 Z 90 不变
        assert!((got - Vec3::new(0.0, 0.0, -1.0)).length() < 1.0e-12, "got={got:?}");
    }

    #[test]
    fn mat3_inverse_products_and_column_rotation() {
        let symmetric = Mat3 {
            rows: [[4.0, 1.0, 0.5], [1.0, 3.0, 0.25], [0.5, 0.25, 2.0]],
        };
        let inverse = symmetric.inverse();
        let identity = symmetric.mul(inverse);
        for i in 0..3 {
            for j in 0..3 {
                let expected = if i == j { 1.0 } else { 0.0 };
                assert!((identity.rows[i][j] - expected).abs() < 1.0e-12);
            }
        }
        // 行列式为 0 的矩阵返回零矩阵而不是 NaN/Inf。
        let singular = Mat3 {
            rows: [[1.0, 2.0, 3.0], [2.0, 4.0, 6.0], [0.0, 0.0, 1.0]],
        };
        assert_eq!(singular.inverse(), Mat3::ZERO);
        // R·diag·Rᵀ 对旋转不变方向的向量应只做各向同性缩放。
        let rotation = Quat::from_axis_angle(Vec3::new(1.0, 2.0, -1.0).normalized(), 0.9);
        let r = Mat3::from_columns(rotation.axes());
        let diagonal = Mat3::from_diagonal(Vec3::new(5.0, 5.0, 5.0));
        let world = r.mul(diagonal).mul(r.transpose());
        let v = Vec3::new(0.3, -0.4, 1.2);
        assert!((world.mul_vec(v) - v * 5.0).length() < 1.0e-12);
        // 转置/乘法与列向量一致。
        let transposed = r.transpose();
        assert!((r.mul_vec(v) - Vec3::new(
            r.rows[0][0] * v.x + r.rows[0][1] * v.y + r.rows[0][2] * v.z,
            r.rows[1][0] * v.x + r.rows[1][1] * v.y + r.rows[1][2] * v.z,
            r.rows[2][0] * v.x + r.rows[2][1] * v.y + r.rows[2][2] * v.z,
        )).length() < 1.0e-15);
        let rotated_back = transposed.mul_vec(r.mul_vec(v));
        assert!((rotated_back - v).length() < 1.0e-12);
    }
}
