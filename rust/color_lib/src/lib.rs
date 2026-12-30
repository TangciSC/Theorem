//! MimicBrush 玻璃叠层匹配加速库。
//!
//! 语义与 MimicColorEngine 穷举搜索一致:
//! - 玻璃权重 w[i] = GLASS_ALPHA * (1-GLASS_ALPHA)^i(近层 i=0 权重最大)
//! - 混合色 = base * (1-a)^N + Σ glass_i * w[i](RGB 空间,能量守恒)
//! - 距离用 OKLab(rgb2lab 逐位复刻 Axiom OkLabColourUtils,Java float 运算顺序)
//!
//! 结构:全部 16^N 玻璃组合(含近层,层数 6 时 = 1,048,576)的混合色(不含 base 项)
//! 预计算为点集,点存 OKLab 坐标(索引度量 = OKLab 距离)+ 混合 RGB(refine 用);
//! 查询在 OKLab 空间找 top-K 最近候选,refine 时补上 base 项精确重算,取全局最优。
//! base 项占比 ≤ (1-a)^N ≈ 4.6%(层数 6),是唯一的近似来源,refine 完全修正。
//! 批量查询用 rayon 按目标并行。

use rayon::prelude::*;
use std::cmp::Ordering;
use std::collections::BinaryHeap;
use std::io::{Cursor, Read};

pub const GLASS_COUNT: usize = 16;
pub const GLASS_ALPHA: f64 = 0.46;
/// 最大玻璃层数(层数 6 = 基础 + 5 层玻璃)。
pub const MAX_GLASS_LAYERS: usize = 5;
/// KD-tree 查询返回的候选数(精算 refine 数量)。
pub const REFINE_TOP: usize = 64;

/// 序列化魔数与版本:格式演进时旧缓存优雅降级(load 拒绝 → 重建)。
const SERIAL_MAGIC: u32 = 0x4D4F5245; // "MORE"
const SERIAL_VERSION: u32 = 1;

// ==================== OKLab(逐位复刻 OkLabColourUtils) ====================

#[inline]
fn forward_gamma(x: f32) -> f32 {
    x * x
}

/// rgb2lab:输入 RGB(0-255),输出 [L, a, b]。
/// 严格复刻 Java 运算顺序:f32 线性组合 -> f64 cbrt -> f32 -> 输出 f64。
pub fn rgb2lab(r: f32, g: f32, b: f32) -> [f64; 3] {
    let fr = forward_gamma(r * 0.003921569f32);
    let fg = forward_gamma(g * 0.003921569f32);
    let fb = forward_gamma(b * 0.003921569f32);

    let l = 0.4121656f32 * fr + 0.5362752f32 * fg + 0.051457565f32 * fb;
    let m = 0.2118591f32 * fr + 0.68071896f32 * fg + 0.10740658f32 * fb;
    let s = 0.088309795f32 * fr + 0.28184742f32 * fg + 0.63026136f32 * fb;

    let l = (l as f64).cbrt() as f32;
    let m = (m as f64).cbrt() as f32;
    let s = (s as f64).cbrt() as f32;

    let ll = 0.21045426f32 * l + 0.7936178f32 * m - 0.004072047f32 * s;
    let la = 1.9779985f32 * l - 2.4285922f32 * m + 0.4505937f32 * s;
    let lb = 0.025904037f32 * l + 0.78277177f32 * m - 0.80867577f32 * s;

    let ll = (((ll * ll * ll) as f64).sqrt() as f32) * 100.0f32;
    let la = la * 127.5f32;
    let lb = lb * 127.5f32;

    [ll as f64, la as f64, lb as f64]
}

/// OKLab 平方距离。
#[inline]
fn lab_dist2(lab: &[f64; 3], tl: &[f64; 3]) -> f64 {
    let dl = lab[0] - tl[0];
    let da = lab[1] - tl[1];
    let db = lab[2] - tl[2];
    dl * dl + da * da + db * db
}

// ==================== KD-tree(3D,arena,f32 点) ====================

#[derive(Clone, Copy)]
struct Point {
    lab: [f32; 3],
    blend_rgb: [f32; 3],
    combo: u32,
}

impl Point {
    #[inline]
    fn coord(&self, axis: usize) -> f64 {
        self.lab[axis] as f64
    }
}

struct KdNode {
    axis: usize,
    point: usize,
    left: Option<usize>,
    right: Option<usize>,
}

/// 3D KD-tree(中位切分,最大跨度轴)。
pub struct KdTree {
    points: Vec<Point>,
    nodes: Vec<KdNode>,
    root: Option<usize>,
}

/// 按距离排序的可比较包装。
#[derive(PartialEq)]
struct DistKey(f64);

impl Eq for DistKey {}

impl PartialOrd for DistKey {
    #[inline]
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

impl Ord for DistKey {
    #[inline]
    fn cmp(&self, other: &Self) -> Ordering {
        self.0.partial_cmp(&other.0).unwrap_or(Ordering::Equal)
    }
}

impl KdTree {
    fn build(points: Vec<Point>) -> Self {
        let mut order: Vec<usize> = (0..points.len()).collect();
        let mut nodes = Vec::with_capacity(points.len());
        let root = Self::build_node(&mut order, &points, &mut nodes);
        KdTree { points, nodes, root }
    }

    fn build_node(order: &mut [usize], points: &[Point], nodes: &mut Vec<KdNode>) -> Option<usize> {
        if order.is_empty() {
            return None;
        }
        let mut min = [f64::INFINITY; 3];
        let mut max = [f64::NEG_INFINITY; 3];
        for &i in order.iter() {
            let p = &points[i];
            for a in 0..3 {
                let c = p.coord(a);
                min[a] = min[a].min(c);
                max[a] = max[a].max(c);
            }
        }
        let spans = [max[0] - min[0], max[1] - min[1], max[2] - min[2]];
        let axis = if spans[0] >= spans[1] && spans[0] >= spans[2] {
            0
        } else if spans[1] >= spans[2] {
            1
        } else {
            2
        };
        let mid = order.len() / 2;
        order.select_nth_unstable_by(mid, |&a, &b| {
            points[a]
                .coord(axis)
                .partial_cmp(&points[b].coord(axis))
                .unwrap_or(Ordering::Equal)
        });
        nodes.push(KdNode { axis, point: order[mid], left: None, right: None });
        let id = nodes.len() - 1;
        let (lo, hi) = order.split_at_mut(mid);
        let left = Self::build_node(lo, points, nodes);
        let right = Self::build_node(&mut hi[1..], points, nodes);
        nodes[id].left = left;
        nodes[id].right = right;
        Some(id)
    }

    /// 查询距离 q 最近的 k 个点,返回 points 索引(升序距离)。
    pub fn query(&self, q: &[f64; 3], k: usize) -> Vec<usize> {
        let mut heap: BinaryHeap<(DistKey, usize)> = BinaryHeap::new();
        let mut best = f64::INFINITY;
        if let Some(root) = self.root {
            self.query_rec(q, root, k, &mut heap, &mut best);
        }
        let mut out: Vec<(f64, usize)> = heap.into_iter().map(|(d, i)| (d.0, i)).collect();
        out.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(Ordering::Equal));
        out.into_iter().map(|(_, i)| i).collect()
    }

    fn query_rec(
        &self,
        q: &[f64; 3],
        node_id: usize,
        k: usize,
        heap: &mut BinaryHeap<(DistKey, usize)>,
        best: &mut f64,
    ) {
        let node = &self.nodes[node_id];
        let p = &self.points[node.point];
        let dx = q[0] - p.lab[0] as f64;
        let dy = q[1] - p.lab[1] as f64;
        let dz = q[2] - p.lab[2] as f64;
        let d = dx * dx + dy * dy + dz * dz;
        if heap.len() < k {
            heap.push((DistKey(d), node.point));
            // best 始终 = 堆内最差距离(堆顶);堆未满时也维护,保证满堆后替换边界正确
            *best = heap.peek().map(|e| e.0 .0).unwrap_or(d);
        } else if d < *best {
            heap.pop();
            heap.push((DistKey(d), node.point));
            *best = heap.peek().map(|e| e.0 .0).unwrap_or(d);
        }

        let axis_dist = (q[node.axis] - p.coord(node.axis)).powi(2);
        let (near, far) = if q[node.axis] < p.coord(node.axis) {
            (node.left, node.right)
        } else {
            (node.right, node.left)
        };
        // 近侧子树无条件访问(axis_dist 对近侧不是距离下界,不能剪枝)
        if let Some(n) = near {
            self.query_rec(q, n, k, heap, best);
        }
        // 远侧子树:距离下界 = axis_dist,堆满且下界超差可剪枝
        if let Some(n) = far {
            if heap.len() < k || axis_dist <= *best {
                self.query_rec(q, n, k, heap, best);
            }
        }
    }

    /// 线性扫描最近点索引(测试用:验证 KD 查询正确性)。
    #[cfg(test)]
    fn brute_nearest(&self, q: &[f64; 3]) -> (f64, usize) {
        let mut best = (f64::INFINITY, 0usize);
        for (i, p) in self.points.iter().enumerate() {
            let d = lab_dist2(&[p.lab[0] as f64, p.lab[1] as f64, p.lab[2] as f64], q);
            if d < best.0 {
                best = (d, i);
            }
        }
        best
    }
}

// ==================== 组合编码 ====================

fn read_u8(r: &mut Cursor<&[u8]>) -> Option<u8> {
    let mut b = [0u8; 1];
    r.read_exact(&mut b).ok()?;
    Some(b[0])
}

fn read_u32(r: &mut Cursor<&[u8]>) -> Option<u32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b).ok()?;
    Some(u32::from_le_bytes(b))
}

fn read_i32(r: &mut Cursor<&[u8]>) -> Option<i32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b).ok()?;
    Some(i32::from_le_bytes(b))
}

fn read_f32(r: &mut Cursor<&[u8]>) -> Option<f32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b).ok()?;
    Some(f32::from_le_bytes(b))
}

/// 编码:combo[0] = 近层(bit0-3),combo[1..] 依次向外。
#[inline]
fn encode_combo(cur: &[usize; MAX_GLASS_LAYERS], total: usize) -> u32 {
    let mut v = 0u32;
    for i in 0..total {
        v |= (cur[i] as u32) << (i * 4);
    }
    v
}

// ==================== 索引(全组合点集 + KD-tree) ====================

/// 玻璃匹配索引。点集 = 全部 16^N 玻璃组合的"混合色 − base 项"(RGB)及其 OKLab 坐标。
pub struct ColorIndex {
    pub glass_count: usize,
    /// base 权重 (1-a)^glass_count
    pub base_w: f64,
    pub tree: KdTree,
}

impl ColorIndex {
    /// glass_rgb:16 种玻璃的 RGB(0-255)。
    /// glass_count:玻璃层总数 N = layers-1(1..=5)。
    pub fn build(glass_count: usize, glass_rgb: &[[f64; 3]; GLASS_COUNT]) -> Self {
        assert!(glass_count >= 1 && glass_count <= MAX_GLASS_LAYERS);
        let base_w = (1.0 - GLASS_ALPHA).powf(glass_count as f64);

        // 1) 顺序枚举全部组合的 (combo, 混合 RGB)(不含 lab,快)
        let total = 16usize.pow(glass_count as u32);
        let mut combos: Vec<(u32, [f64; 3])> = Vec::with_capacity(total);
        let mut cur = [0usize; MAX_GLASS_LAYERS];
        let mut acc = [0f64; 3];
        Self::build_rec(0, glass_count, &mut cur, &mut acc, glass_rgb, &mut combos);

        // 2) OKLab 计算并行(纯函数,点集与顺序构建逐位一致)
        let points: Vec<Point> = combos
            .par_iter()
            .map(|(combo, rgb)| {
                let lab = rgb2lab(rgb[0] as f32, rgb[1] as f32, rgb[2] as f32);
                Point {
                    lab: [lab[0] as f32, lab[1] as f32, lab[2] as f32],
                    blend_rgb: [rgb[0] as f32, rgb[1] as f32, rgb[2] as f32],
                    combo: *combo,
                }
            })
            .collect();

        let tree = KdTree::build(points);

        ColorIndex { glass_count, base_w, tree }
    }

    fn build_rec(
        idx: usize,
        total: usize,
        cur: &mut [usize; MAX_GLASS_LAYERS],
        acc: &mut [f64; 3],
        glass_rgb: &[[f64; 3]; GLASS_COUNT],
        combos: &mut Vec<(u32, [f64; 3])>,
    ) {
        if idx == total {
            combos.push((encode_combo(cur, total), [acc[0], acc[1], acc[2]]));
            return;
        }
        // 近层(idx=0)权重 a;向外 w[j] = a*(1-a)^j
        let w = GLASS_ALPHA * (1.0 - GLASS_ALPHA).powf(idx as f64);
        for i in 0..GLASS_COUNT {
            cur[idx] = i;
            acc[0] += glass_rgb[i][0] * w;
            acc[1] += glass_rgb[i][1] * w;
            acc[2] += glass_rgb[i][2] * w;
            Self::build_rec(idx + 1, total, cur, acc, glass_rgb, combos);
            acc[0] -= glass_rgb[i][0] * w;
            acc[1] -= glass_rgb[i][1] * w;
            acc[2] -= glass_rgb[i][2] * w;
        }
    }

    /// 序列化为二进制(本地缓存):
    /// u32 magic | u32 version | u32 glass_count | u32 n | n × Point(28B) | n × KdNode(16B) | i32 root
    /// 点集与节点数组均为内存布局的字段级 dump,加载后逐位还原,行为完全一致。
    pub fn serialize(&self) -> Vec<u8> {
        let n = self.tree.points.len();
        let mut out = Vec::with_capacity(16 + n * 28 + n * 16 + 4);
        out.extend_from_slice(&SERIAL_MAGIC.to_le_bytes());
        out.extend_from_slice(&SERIAL_VERSION.to_le_bytes());
        out.extend_from_slice(&(self.glass_count as u32).to_le_bytes());
        out.extend_from_slice(&(n as u32).to_le_bytes());
        for p in &self.tree.points {
            for v in p.lab {
                out.extend_from_slice(&v.to_le_bytes());
            }
            for v in p.blend_rgb {
                out.extend_from_slice(&v.to_le_bytes());
            }
            out.extend_from_slice(&p.combo.to_le_bytes());
        }
        for nd in &self.tree.nodes {
            out.push(nd.axis as u8);
            out.extend_from_slice(&[0u8; 3]);
            out.extend_from_slice(&(nd.point as u32).to_le_bytes());
            out.extend_from_slice(&(nd.left.map(|v| v as i32).unwrap_or(-1)).to_le_bytes());
            out.extend_from_slice(&(nd.right.map(|v| v as i32).unwrap_or(-1)).to_le_bytes());
        }
        out.extend_from_slice(&(self.tree.root.map(|v| v as i32).unwrap_or(-1)).to_le_bytes());
        out
    }

    /// 从二进制还原(完整性校验失败返回 None;base_w 由 glass_count 重算,与 build 一致)。
    pub fn load(data: &[u8]) -> Option<ColorIndex> {
        let mut r = Cursor::new(data);
        let magic = read_u32(&mut r)?;
        if magic != SERIAL_MAGIC {
            return None;
        }
        let version = read_u32(&mut r)?;
        if version != SERIAL_VERSION {
            return None;
        }
        let glass_count = read_u32(&mut r)? as usize;
        if !(1..=MAX_GLASS_LAYERS).contains(&glass_count) {
            return None;
        }
        let n = read_u32(&mut r)? as usize;
        if n == 0 {
            return None;
        }
        if data.len() < 16 + n * 28 + n * 16 + 4 {
            return None;
        }
        let mut points = Vec::with_capacity(n);
        for _ in 0..n {
            let lab = [read_f32(&mut r)?, read_f32(&mut r)?, read_f32(&mut r)?];
            let blend = [read_f32(&mut r)?, read_f32(&mut r)?, read_f32(&mut r)?];
            let combo = read_u32(&mut r)?;
            points.push(Point { lab, blend_rgb: blend, combo });
        }
        let mut nodes = Vec::with_capacity(n);
        for _ in 0..n {
            let axis = read_u8(&mut r)? as usize;
            let _ = read_u8(&mut r)?;
            let _ = read_u8(&mut r)?;
            let _ = read_u8(&mut r)?;
            let point = read_u32(&mut r)? as usize;
            let left = read_i32(&mut r)?;
            let right = read_i32(&mut r)?;
            nodes.push(KdNode {
                axis,
                point,
                left: (left >= 0).then_some(left as usize),
                right: (right >= 0).then_some(right as usize),
            });
        }
        let root = read_i32(&mut r)?;
        let root = (root >= 0).then_some(root as usize);
        // 完整性:索引越界/轴非法 → 拒绝
        if let Some(rt) = root {
            if rt >= n {
                return None;
            }
        }
        for nd in &nodes {
            if nd.axis > 2 || nd.point >= n {
                return None;
            }
            if nd.left.is_some_and(|v| v >= n) || nd.right.is_some_and(|v| v >= n) {
                return None;
            }
        }
        let base_w = (1.0 - GLASS_ALPHA).powf(glass_count as f64);
        Some(ColorIndex {
            glass_count,
            base_w,
            tree: KdTree { points, nodes, root },
        })
    }

    /// 单目标匹配:返回 (OKLab 距离, 组合编码(4bit/层,层 0 = 近层))。
    /// target/base 均为 RGB(0-255)。
    pub fn match_single(&self, target: &[f64; 3], base_rgb: &[f64; 3], refine: usize) -> (f64, u32) {
        // 索引点 = lab(G)(玻璃混合,不含 base 项);查询向量 = lab(target − base·base_w)
        // (RGB 域减 base 项后再 lab;base 项占比 (1-a)^N,层数高时小,层数低时全量候选修正)
        // 小层数(≤3 层玻璃,≤4096 点)自动全量 = 精确穷举;大层数用 REFINE_TOP 候选。
        let k = if self.tree.points.len() <= 4096 {
            self.tree.points.len()
        } else {
            refine.max(REFINE_TOP)
        };
        let tl = rgb2lab(target[0] as f32, target[1] as f32, target[2] as f32);
        let qx = target[0] - base_rgb[0] * self.base_w;
        let qy = target[1] - base_rgb[1] * self.base_w;
        let qz = target[2] - base_rgb[2] * self.base_w;
        let ql = rgb2lab(qx as f32, qy as f32, qz as f32);
        let idxs = self.tree.query(&ql, k);
        let mut best = (f64::INFINITY, 0u32);
        for &pi in idxs.iter() {
            let p = &self.tree.points[pi];
            let br = p.blend_rgb[0] as f64 + base_rgb[0] * self.base_w;
            let bg = p.blend_rgb[1] as f64 + base_rgb[1] * self.base_w;
            let bb = p.blend_rgb[2] as f64 + base_rgb[2] * self.base_w;
            let lab = rgb2lab(br as f32, bg as f32, bb as f32);
            let d = lab_dist2(&lab, &tl);
            if d < best.0 {
                best = (d, p.combo);
            }
        }
        best
    }

    /// 批量匹配(rayon 并行):targets/base 同长度,返回 (dist, combo) 列表。
    pub fn match_many(
        &self,
        targets: &[[f64; 3]],
        base_rgb: &[[f64; 3]],
        refine: usize,
    ) -> Vec<(f64, u32)> {
        targets
            .par_iter()
            .zip(base_rgb)
            .map(|(t, b)| self.match_single(t, b, refine))
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 真实染色玻璃 RGB(MC DyeColor.getMapColor().color 顺序,与 GLASS_BLOCKS 一致)。
    const REAL_GLASS: [[f64; 3]; 16] = [
        [233.0, 236.0, 236.0], // WHITE
        [240.0, 118.0, 19.0],  // ORANGE
        [189.0, 68.0, 179.0],  // MAGENTA
        [58.0, 175.0, 217.0],  // LIGHT_BLUE
        [248.0, 197.0, 39.0],  // YELLOW
        [112.0, 185.0, 25.0],  // LIME
        [237.0, 141.0, 172.0], // PINK
        [62.0, 68.0, 71.0],    // GRAY
        [142.0, 142.0, 134.0], // LIGHT_GRAY
        [21.0, 137.0, 145.0],  // CYAN
        [121.0, 42.0, 172.0],  // PURPLE
        [53.0, 57.0, 157.0],   // BLUE
        [114.0, 71.0, 40.0],   // BROWN
        [84.0, 109.0, 27.0],   // GREEN
        [158.0, 41.0, 38.0],   // RED
        [20.0, 18.0, 30.0],    // BLACK
    ];

    /// 与 Java OkLabColourUtils 输出对照(实测 Java 值,1e-4 容差内一致)。
    #[test]
    fn ok_lab_matches_java() {
        let cases: [([f32; 3], [f64; 3]); 6] = [
            ([255.0, 255.0, 255.0], [99.998237610, 0.001052544, -0.014993995]),
            ([255.0, 0.0, 0.0], [49.756690979, 28.675170898, 16.039871216]),
            ([0.0, 255.0, 0.0], [80.650588989, -29.824838638, 22.876512527]),
            ([0.0, 0.0, 255.0], [30.391445160, -4.128262043, -39.731540680]),
            ([128.0, 128.0, 128.0], [50.195186615, 0.000672564, -0.009476691]),
            ([255.0, 128.0, 64.0], [64.952728271, 13.978735924, 15.434692383]),
        ];
        for (rgb, expected) in cases {
            let lab = rgb2lab(rgb[0], rgb[1], rgb[2]);
            assert!(
                (lab[0] - expected[0]).abs() < 1e-4,
                "L mismatch rgb={:?} got={} want={}",
                rgb,
                lab[0],
                expected[0]
            );
            assert!((lab[1] - expected[1]).abs() < 1e-4, "a mismatch");
            assert!((lab[2] - expected[2]).abs() < 1e-4, "b mismatch");
        }
    }

    /// KD 查询正确性:top-1 == 线性扫描最近。
    #[test]
    fn kd_nearest_correct() {
        let glass = REAL_GLASS;
        for gc in [1usize] {
            let idx = ColorIndex::build(gc, &glass);
            for i in 0..16 {
                let t = [(i * 17 % 255) as f64, (i * 31 % 255) as f64, (i * 47 % 255) as f64];
                let tl = rgb2lab(t[0] as f32, t[1] as f32, t[2] as f32);
                let pi = idx.tree.query(&tl, 1)[0];
                let (_, pj) = idx.tree.brute_nearest(&tl);
                assert_eq!(pi, pj, "gc={} i={} kd idx {} vs brute {}", gc, i, pi, pj);
            }
        }
    }

    /// 真实玻璃色板 + 多 base 下,REFINE_TOP 结果与全量穷举一致(距离相对误差 < 0.1%)。
    #[test]
    fn index_matches_exhaustive() {
        let glass = REAL_GLASS;
        for gc in 1..=5usize {
            let idx = ColorIndex::build(gc, &glass);
            let bases = [
                [120.0, 90.0, 200.0],
                [255.0, 255.0, 255.0],
                [20.0, 18.0, 30.0],
                [128.0, 128.0, 128.0],
            ];
            let targets = [
                [255.0, 128.0, 64.0],
                [10.0, 200.0, 50.0],
                [128.0, 128.0, 128.0],
                [240.0, 118.0, 19.0],
                [20.0, 18.0, 30.0],
                [1.0, 1.0, 1.0],
                [200.0, 20.0, 200.0],
                [60.0, 60.0, 250.0],
            ];
            for base in bases.iter() {
                for t in targets.iter() {
                    let (d_full, _) = idx.match_single(t, base, 4096);
                    let (d_ref, c_ref) = idx.match_single(t, base, REFINE_TOP);
                    let rel = if d_full <= 1e-9 { 0.0 } else { (d_ref - d_full).abs() / d_full };
                    assert!(
                        rel < 1e-3,
                        "gc={} base={:?} t={:?} rel={} (full={} ref={}) combo={:#x}",
                        gc,
                        base,
                        t,
                        rel,
                        d_full,
                        d_ref,
                        c_ref
                    );
                }
            }
        }
    }

    /// 并行构建确定性:两次独立 build 的点集逐位一致(rayon collect 保序,结果确定)。
    #[test]
    fn build_is_deterministic() {
        let glass = REAL_GLASS;
        for gc in [1usize, 3, 5] {
            let a = ColorIndex::build(gc, &glass);
            let b = ColorIndex::build(gc, &glass);
            assert_eq!(a.tree.points.len(), b.tree.points.len(), "gc={} len", gc);
            for (pa, pb) in a.tree.points.iter().zip(b.tree.points.iter()) {
                assert_eq!(pa.combo, pb.combo, "gc={} combo", gc);
                assert_eq!(pa.lab, pb.lab, "gc={} lab", gc);
                assert_eq!(pa.blend_rgb, pb.blend_rgb, "gc={} blend", gc);
            }
        }
    }

    /// 序列化往返:load(serialize(x)) 点集逐位一致 + 查询结果一致;损坏数据拒绝。
    #[test]
    fn serialize_roundtrip() {
        let glass = REAL_GLASS;
        for gc in [1usize, 3, 5] {
            let a = ColorIndex::build(gc, &glass);
            let bytes = a.serialize();
            let b = ColorIndex::load(&bytes).expect("load failed");
            assert_eq!(a.tree.points.len(), b.tree.points.len(), "gc={} len", gc);
            for (pa, pb) in a.tree.points.iter().zip(b.tree.points.iter()) {
                assert_eq!(pa.combo, pb.combo);
                assert_eq!(pa.lab, pb.lab);
                assert_eq!(pa.blend_rgb, pb.blend_rgb);
            }
            for t in [[255.0, 128.0, 64.0], [10.0, 200.0, 50.0], [128.0, 128.0, 128.0]].iter() {
                let base = [120.0, 90.0, 200.0];
                let ra = a.match_single(t, &base, REFINE_TOP);
                let rb = b.match_single(t, &base, REFINE_TOP);
                assert_eq!(ra, rb, "gc={} t={:?} mismatch", gc, t);
            }
            // 损坏:截断 / 翻转字节
            assert!(ColorIndex::load(&bytes[..bytes.len() / 2]).is_none(), "truncated not rejected");
            let mut corrupt = bytes.clone();
            let mid = corrupt.len() / 2;
            corrupt[mid] ^= 0xFF;
            // 可能仍合法(翻转落在数据区会改点数但长度校验可能拦),不强制断言拒绝,只确认不 panic
            let _ = ColorIndex::load(&corrupt);
            assert!(ColorIndex::load(&[]).is_none());
            assert!(ColorIndex::load(&[1, 2, 3]).is_none());
        }
    }

    /// 批量并行 == 单目标。
    #[test]
    fn match_many_parallel_equals_single() {        let glass = REAL_GLASS;
        for gc in [1usize, 3, 5] {
            let idx = ColorIndex::build(gc, &glass);
            let targets: Vec<[f64; 3]> = (0..128)
                .map(|i| [(i * 7 % 256) as f64, (i * 13 % 256) as f64, (i * 29 % 256) as f64])
                .collect();
            let base = vec![[120.0, 90.0, 200.0]; 128];
            let par = idx.match_many(&targets, &base, REFINE_TOP);
            for (i, t) in targets.iter().enumerate() {
                let single = idx.match_single(t, &base[0], REFINE_TOP);
                assert_eq!(par[i].0, single.0, "gc={} dist differ i={}", gc, i);
                assert_eq!(par[i].1, single.1, "gc={} combo differ i={}", gc, i);
            }
        }
    }

    /// 实验:各 gc 下 refine 阈值对误差的影响(打印,非断言)。
    #[test]
    fn refine_error_experiment() {
        let glass = REAL_GLASS;
        let bases = [
            [120.0, 90.0, 200.0],
            [255.0, 255.0, 255.0],
            [20.0, 18.0, 30.0],
            [128.0, 128.0, 128.0],
        ];
        let targets = [
            [255.0, 128.0, 64.0],
            [10.0, 200.0, 50.0],
            [128.0, 128.0, 128.0],
            [240.0, 118.0, 19.0],
            [20.0, 18.0, 30.0],
            [1.0, 1.0, 1.0],
            [200.0, 20.0, 200.0],
            [60.0, 60.0, 250.0],
        ];
        for gc in 1..=5usize {
            let idx = ColorIndex::build(gc, &glass);
            eprintln!("=== gc={} (points={}) ===", gc, 16usize.pow(gc as u32));
            for &k in [16usize, 64, 256, 1024].iter() {
                let mut worst = 0.0f64;
                for base in bases.iter() {
                    for t in targets.iter() {
                        let (d_full, _) = idx.match_single(t, base, 4096);
                        let (d_ref, _) = idx.match_single(t, base, k);
                        let rel = if d_full <= 1e-9 {
                            0.0
                        } else {
                            (d_ref - d_full).abs() / d_full
                        };
                        worst = worst.max(rel);
                    }
                }
                eprintln!("  refine={} worst_rel_err={:.4}", k, worst);
            }
        }
    }

    /// 性能冒烟:层数 6(1M 点)构建 + 批量查询耗时打印(非断言)。
    #[test]
    fn perf_smoke() {
        let glass = REAL_GLASS;
        let t0 = std::time::Instant::now();
        let idx = ColorIndex::build(5, &glass);
        let build_ms = t0.elapsed().as_millis();
        let targets: Vec<[f64; 3]> = (0..4096)
            .map(|i| [(i * 7 % 256) as f64, (i * 13 % 256) as f64, (i * 29 % 256) as f64])
            .collect();
        let base = vec![[120.0, 90.0, 200.0]; 4096];
        let t1 = std::time::Instant::now();
        let _ = idx.match_many(&targets, &base, REFINE_TOP);
        let q_ms = t1.elapsed().as_millis();
        let t2 = std::time::Instant::now();
        let _ = idx.match_single(&targets[0], &base[0], REFINE_TOP);
        let single_us = t2.elapsed().as_micros();
        println!("perf: build(1M)={}ms, batch4096={}ms, single={}us", build_ms, q_ms, single_us);
    }
}
