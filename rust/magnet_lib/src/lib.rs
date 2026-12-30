//! 磁场线追踪(与 MagnetNetwork.fieldLinesJava 逐位一致,确定性参考)。
//!
//! GH Point Charge 模型:磁极 1/r^D 场,正极(发射)球面斐波那契布种子,
//! 沿场 RK4 积分(方向 × 步长格)。每条场线独立 → rayon 完美并行。

use rayon::prelude::*;

/// 软核半径(防磁极奇异)。
const SOFT_CORE: f64 = 0.5;
/// 种子球半径 = 极距 × 此比例。
const SEED_RATIO: f64 = 0.08;
/// 捕获半径 = 极距 × 此比例。
const CAPTURE_RATIO: f64 = 0.05;
/// 场弱终止阈值。
const FIELD_EPS: f64 = 1e-9;

/// 磁场采样(GH Point Charge:C·r̂/r^D,软核;磁极固定序求和,与 Java 同构)。
#[inline]
fn sample_field(poles: &[f64], decay: usize, px: f64, py: f64, pz: f64) -> [f64; 3] {
    let mut bx = 0.0f64;
    let mut by = 0.0f64;
    let mut bz = 0.0f64;
    for i in (0..poles.len()).step_by(4) {
        let (cx, cy, cz) = (poles[i], poles[i + 1], poles[i + 2]);
        let c = poles[i + 3];
        let (dx, dy, dz) = (px - cx, py - cy, pz - cz);
        let r = (dx * dx + dy * dy + dz * dz).sqrt();
        let re = r.max(SOFT_CORE);
        let inv = 1.0 / re.powi(decay as i32 + 1);
        bx += c * dx * inv;
        by += c * dy * inv;
        bz += c * dz * inv;
    }
    [bx, by, bz]
}

/// 计算磁场线。返回每条场线 pts(3*n 交错,首 = 种子点;终止提前则截断)。
#[allow(clippy::too_many_arguments)]
pub fn field_lines(
    poles: &[f64],
    repel: &[f64],
    domain: &[f64],
    decay: usize,
    density: usize,
    step: f64,
    max_steps: usize,
) -> Vec<Vec<f64>> {
    let k = poles.len() / 4;
    if k == 0 || domain.len() < 6 {
        return Vec::new();
    }
    let density = density.max(1);
    let max_steps = max_steps.max(1);

    // 极距(最小磁极间距;单极用 16 兜底)
    let mut pole_dist = 16.0f64;
    for i in 0..k {
        for j in (i + 1)..k {
            let (dx, dy, dz) = (
                poles[i * 4] - poles[j * 4],
                poles[i * 4 + 1] - poles[j * 4 + 1],
                poles[i * 4 + 2] - poles[j * 4 + 2],
            );
            let d = (dx * dx + dy * dy + dz * dz).sqrt();
            if d > 0.01 && d < pole_dist {
                pole_dist = d;
            }
        }
    }
    let seed_r = pole_dist * SEED_RATIO;
    let capture_r2 = (pole_dist * CAPTURE_RATIO).powi(2);

    // 种子:正强度极(发射源)周围斐波那契球面均匀分布(确定性)
    let golden = std::f64::consts::PI * (3.0 - 5.0f64.sqrt());
    let mut seeds: Vec<[f64; 3]> = Vec::new();
    for i in 0..k {
        let c = poles[i * 4 + 3];
        if c <= 0.0 {
            continue; // 仅 N 极发射
        }
        let (px, py, pz) = (poles[i * 4], poles[i * 4 + 1], poles[i * 4 + 2]);
        for s in 0..density {
            let y = 1.0 - (s as f64 + 0.5) / density as f64 * 2.0;
            let rr = (1.0 - y * y).max(0.0).sqrt();
            let th = s as f64 * golden;
            seeds.push([
                px + rr * th.cos() * seed_r,
                py + y * seed_r,
                pz + rr * th.sin() * seed_r,
            ]);
        }
    }
    if seeds.is_empty() {
        return Vec::new();
    }

    seeds
        .par_iter()
        .map(|sp| {
            let (mut px, mut py, mut pz) = (sp[0], sp[1], sp[2]);
            let mut pts = vec![0.0f64; max_steps * 3];
            pts[0] = px;
            pts[1] = py;
            pts[2] = pz;
            let mut n = 1usize;
            for _j in 1..max_steps {
                // RK4:方向 × step(与 Java 同构)
                let v1 = sample_field(poles, decay, px, py, pz);
                let l1 = (v1[0] * v1[0] + v1[1] * v1[1] + v1[2] * v1[2]).sqrt();
                if l1 < FIELD_EPS {
                    break;
                }
                let k1 = [v1[0] / l1 * step, v1[1] / l1 * step, v1[2] / l1 * step];
                let p2 = [px + k1[0] * 0.5, py + k1[1] * 0.5, pz + k1[2] * 0.5];
                let v2 = sample_field(poles, decay, p2[0], p2[1], p2[2]);
                let l2 = (v2[0] * v2[0] + v2[1] * v2[1] + v2[2] * v2[2]).sqrt();
                let k2 = if l2 < FIELD_EPS {
                    [0.0, 0.0, 0.0]
                } else {
                    [v2[0] / l2 * step, v2[1] / l2 * step, v2[2] / l2 * step]
                };
                let p3 = [px + k2[0] * 0.5, py + k2[1] * 0.5, pz + k2[2] * 0.5];
                let v3 = sample_field(poles, decay, p3[0], p3[1], p3[2]);
                let l3 = (v3[0] * v3[0] + v3[1] * v3[1] + v3[2] * v3[2]).sqrt();
                let k3 = if l3 < FIELD_EPS {
                    [0.0, 0.0, 0.0]
                } else {
                    [v3[0] / l3 * step, v3[1] / l3 * step, v3[2] / l3 * step]
                };
                let p4 = [px + k3[0], py + k3[1], pz + k3[2]];
                let v4 = sample_field(poles, decay, p4[0], p4[1], p4[2]);
                let l4 = (v4[0] * v4[0] + v4[1] * v4[1] + v4[2] * v4[2]).sqrt();
                let k4 = if l4 < FIELD_EPS {
                    [0.0, 0.0, 0.0]
                } else {
                    [v4[0] / l4 * step, v4[1] / l4 * step, v4[2] / l4 * step]
                };
                px += (k1[0] + 2.0 * k2[0] + 2.0 * k3[0] + k4[0]) / 6.0;
                py += (k1[1] + 2.0 * k2[1] + 2.0 * k3[1] + k4[1]) / 6.0;
                pz += (k1[2] + 2.0 * k2[2] + 2.0 * k3[2] + k4[2]) / 6.0;
                // 终止:到达磁极(捕获半径内)
                let mut captured = false;
                for i in 0..k {
                    let (dx, dy, dz) = (
                        px - poles[i * 4],
                        py - poles[i * 4 + 1],
                        pz - poles[i * 4 + 2],
                    );
                    if dx * dx + dy * dy + dz * dz < capture_r2 {
                        captured = true;
                        break;
                    }
                }
                if captured {
                    break;
                }
                // 出界终止
                if px < domain[0] || px > domain[3] || py < domain[1] || py > domain[4]
                    || pz < domain[2] || pz > domain[5]
                {
                    break;
                }
                // 排斥球内终止
                if repel.len() >= 4 {
                    let mut inside = false;
                    for ri in (0..repel.len()).step_by(4) {
                        let (rx, ry, rz, rr) = (repel[ri], repel[ri + 1], repel[ri + 2], repel[ri + 3]);
                        let (dx, dy, dz) = (px - rx, py - ry, pz - rz);
                        if dx * dx + dy * dy + dz * dz < rr * rr {
                            inside = true;
                            break;
                        }
                    }
                    if inside {
                        break;
                    }
                }
                pts[n * 3] = px;
                pts[n * 3 + 1] = py;
                pts[n * 3 + 2] = pz;
                n += 1;
            }
            pts.truncate(n * 3);
            pts
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 确定性自检:同输入两次运行逐位相同。
    #[test]
    fn deterministic() {
        let poles = [0.0, 0.0, 0.0, 1.0, 4.0, 0.0, 0.0, -1.0];
        let dom = [-2.0, -2.0, -2.0, 6.0, 4.0, 2.0];
        let a = field_lines(&poles, &[], &dom, 2, 12, 0.5, 200);
        let b = field_lines(&poles, &[], &dom, 2, 12, 0.5, 200);
        assert_eq!(a.len(), b.len());
        for (la, lb) in a.iter().zip(b.iter()) {
            assert_eq!(la, lb, "deterministic run mismatch");
        }
    }

    /// 冒烟:N-S 磁极对,场线从 N 极出发;朝向 S 极一侧的线应被捕获(终点接近 S 极)。
    #[test]
    fn dipole_smoke() {
        let poles = [0.0, 0.0, 0.0, 1.0, 4.0, 0.0, 0.0, -1.0];
        let dom = [-2.0, -2.0, -2.0, 6.0, 4.0, 2.0];
        let lines = field_lines(&poles, &[], &dom, 2, 12, 0.5, 400);
        assert_eq!(lines.len(), 12);
        // 每条线有多个点(确实积分了)
        for line in &lines {
            assert!(line.len() >= 3 * 3, "line too short");
        }
        // 至少一条线被 S 极捕获(终点接近 S 极 (4,0,0))
        let captured = lines.iter().any(|line| {
            let last = &line[line.len() - 3..];
            let d = ((last[0] - 4.0).powi(2) + last[1].powi(2) + last[2].powi(2)).sqrt();
            d < 1.5
        });
        assert!(captured, "at least one field line should be captured by the S pole");
    }

    /// 负强度极不发射(全部为 S 极 → 无场线)。
    #[test]
    fn no_source() {
        let poles = [0.0, 0.0, 0.0, -1.0];
        let dom = [-2.0, -2.0, -2.0, 6.0, 4.0, 2.0];
        let lines = field_lines(&poles, &[], &dom, 2, 12, 0.5, 200);
        assert!(lines.is_empty());
    }
}
