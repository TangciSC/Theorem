//! 变体匹配共享引擎:voxel_lib 与 metaball_lib 共用的方块变体选择算法。
//!
//! 统一几何定义(以 voxel_lib 为准,metaball 原实现的分叉已消除):
//! - trapdoor(27..=32): 厚度 r*3/16 的薄片;
//! - piston(33..=38): 厚度 h+h/2 的薄片;
//! - wall/pane 槽位: 15 种 SLOT_PATS 模式;
//! - 统计头统一 12 项(与 Java VoxelizationHelper.HEADER_SIZE 一致)。
//!
//! 类型码协议与 VoxelBlockStates.java 的常量 MUST match。

use std::cell::RefCell;

// ==================== 类型码协议(单一真相源) ====================
//
// **本节是 Rust 侧类型码协议的唯一定义处。**
// voxel_lib 与 metaball_lib 均重导出/复用本节常量,不得再自行定义
// (历史上曾各存一份拷贝,仅靠注释约定,改一处漏一处即静默放错方块)。
//
// Java 侧 VoxelBlockStates.java 无法共享 Rust 常量,由 `protocol_signature()`
// 在启动时做握手校验 —— 见 `protocol_signature` 文档。

pub const TYPE_FULL: i32 = 0;
pub const SLAB_START: i32 = 1;
pub const STAIR_START: i32 = 3;
pub const TRAPDOOR_START: i32 = 27;
pub const PISTON_START: i32 = 33;
pub const WALL_START: i32 = 39;
pub const PANE_START: i32 = 54;
pub const TYPE_DAYLIGHT_DETECTOR: i32 = 69;
pub const TYPE_COUNT: usize = 70;

/// 统计头项数(voxel/metaball 统一,与 Java VoxelizationHelper.HEADER_SIZE 一致)。
pub const HEADER_SIZE: usize = 12;

/// 原生结果 body 每方块的步长:[x, y, z, type, fillPct]
/// (与 Java VoxelizationHelper.BLOCK_STRIDE 一致)。
pub const BLOCK_STRIDE: usize = 5;

// ==================== 变体类别位掩码 ====================
//
// **位序契约**:与 Java 侧 `VariantOptions` 的常量顺序一一对应。
// 此前这 7 个类别是 7 个 bool 位置参数,跨 JNI 按序传递 ——
// 顺序错一个即静默产出错误形状,新增第 8 个类别要改动每一个签名。
// 改为位掩码后,**新增类别 = 追加一个 bit**,调用链签名零变更。
//
// 两侧漂移由 `protocol_signature()` 的启动握手负责发现。

pub const VARIANT_SLABS: i32              = 1 << 0;
pub const VARIANT_STAIRS: i32             = 1 << 1;
pub const VARIANT_TRAPDOORS: i32          = 1 << 2;
pub const VARIANT_PISTONS: i32            = 1 << 3;
pub const VARIANT_WALLS: i32              = 1 << 4;
pub const VARIANT_PANES: i32              = 1 << 5;
pub const VARIANT_DAYLIGHT_DETECTORS: i32 = 1 << 6;

/// 当前变体类别数。新增类别时同步 +1。
pub const VARIANT_COUNT: usize = 7;
/// 全部类别开启。
pub const VARIANT_ALL: i32 = (1 << VARIANT_COUNT) - 1;

/// 类型码协议的指纹,供 Java 侧启动握手校验。
///
/// Java 侧用相同算法对自己的常量算一遍并比对;不一致说明两侧协议已漂移,
/// 应禁用原生路径并显式报错,而不是继续静默放错方块。
///
/// 算法:对下列值按固定顺序做 FNV-1a 64 位哈希 ——
/// `TYPE_FULL, SLAB_START, STAIR_START, TRAPDOOR_START, PISTON_START,
///  WALL_START, PANE_START, TYPE_DAYLIGHT_DETECTOR, TYPE_COUNT,
///  HEADER_SIZE, BLOCK_STRIDE, VARIANT_COUNT, VARIANT_ALL`
/// 每个值按 i64 小端 8 字节喂入。
///
/// 返回 i64 而非 u64:JNI 无无符号类型,Java 侧接 long。
pub fn protocol_signature() -> i64 {
    const FIELDS: [i64; 13] = [
        TYPE_FULL as i64,
        SLAB_START as i64,
        STAIR_START as i64,
        TRAPDOOR_START as i64,
        PISTON_START as i64,
        WALL_START as i64,
        PANE_START as i64,
        TYPE_DAYLIGHT_DETECTOR as i64,
        TYPE_COUNT as i64,
        HEADER_SIZE as i64,
        BLOCK_STRIDE as i64,
        VARIANT_COUNT as i64,
        VARIANT_ALL as i64,
    ];
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for v in FIELDS {
        for b in v.to_le_bytes() {
            h ^= b as u64;
            h = h.wrapping_mul(0x100_0000_01b3);
        }
    }
    h as i64
}

// ==================== 3D 前缀和(线程局部缓冲复用) ====================

thread_local! {
    static PREFSUM_BUF: RefCell<Vec<i32>> = RefCell::new(Vec::new());
}

/// 从线程局部缓冲取(或新建)指定大小的前缀和数组,供构建后构造 PrefSum3D。
pub fn take_buf(total: usize) -> Vec<i32> {
    PREFSUM_BUF.with(|buf| {
        let mut v = buf.borrow_mut();
        v.clear();
        v.resize(total, 0);
        std::mem::take(&mut *v)
    })
}

/// 归还任意大小的缓冲到线程局部池(供外部 2D 前缀和等复用)。
pub fn return_buf(mut s: Vec<i32>) {
    s.clear();
    PREFSUM_BUF.with(|buf| {
        *buf.borrow_mut() = s;
    });
}

pub struct PrefSum3D {
    s: Vec<i32>,
    res: i32,
    stride_x: usize,
    stride_y: usize,
    // 注:z 方向 stride 恒为 1,索引运算直接用字面量 1(见 build_with / query),
    // 故不保留 stride_z 字段。
}

impl Drop for PrefSum3D {
    fn drop(&mut self) {
        // 归还线程局部缓冲,供下次复用(避免每次重新分配)。
        PREFSUM_BUF.with(|buf| {
            *buf.borrow_mut() = std::mem::take(&mut self.s);
        });
    }
}

impl PrefSum3D {
    /// 用已填充的前缀和数组构造(res 为分辨率,数组长度 (res+1)^3)。
    pub fn from_buf(s: Vec<i32>, res: i32) -> Self {
        let n = res as usize;
        PrefSum3D {
            s,
            res,
            stride_y: n + 1,
            stride_x: (n + 1) * (n + 1),
        }
    }

    /// 通用构建:inside(x,y,z) 逐格采样(单位格心),voxel 侧使用专用高性能构建。
    pub fn build_with(res: i32, inside: &mut impl FnMut(i32, i32, i32) -> bool) -> Self {
        let n = res as usize;
        let stride_y = n + 1;
        let stride_x = (n + 1) * (n + 1);
        let total = (n + 1) * (n + 1) * (n + 1);
        let mut s = take_buf(total);
        for i in 0..res {
            let ioff = (i as usize + 1) * stride_x;
            for j in 0..res {
                let ij = ioff + (j as usize + 1) * stride_y;
                for k in 0..res {
                    let idx = ij + (k as usize + 1);
                    let val = if inside(i, j, k) { 1 } else { 0 };
                    let da = s[idx - stride_x];
                    let db = s[idx - stride_y];
                    let dc = s[idx - 1];
                    let dab = s[idx - stride_x - stride_y];
                    let dac = s[idx - stride_x - 1];
                    let dbc = s[idx - stride_y - 1];
                    let dabc = s[idx - stride_x - stride_y - 1];
                    s[idx] = val + da + db + dc - dab - dac - dbc + dabc;
                }
            }
        }
        PrefSum3D { s, res, stride_x, stride_y }
    }

    pub fn res(&self) -> i32 {
        self.res
    }

    /// 闭区间前缀和查询(越界自动 clamp)。
    pub fn query(&self, x0: i32, x1: i32, y0: i32, y1: i32, z0: i32, z1: i32) -> i32 {
        let r = self.res;
        let x1c = x1.clamp(0, r); let x0c = x0.clamp(0, r);
        let y1c = y1.clamp(0, r); let y0c = y0.clamp(0, r);
        let z1c = z1.clamp(0, r); let z0c = z0.clamp(0, r);
        if x1c <= x0c || y1c <= y0c || z1c <= z0c { return 0; }
        let (x1u, x0u, y1u, y0u, z1u, z0u) = (
            x1c as usize, x0c as usize, y1c as usize, y0c as usize,
            z1c as usize, z0c as usize,
        );
        let idx = |x: usize, y: usize, z: usize| x * self.stride_x + y * self.stride_y + z;
        let i111 = self.s[idx(x1u, y1u, z1u)];
        let i110 = self.s[idx(x1u, y1u, z0u)];
        let i101 = self.s[idx(x1u, y0u, z1u)];
        let i011 = self.s[idx(x0u, y1u, z1u)];
        let i100 = self.s[idx(x1u, y0u, z0u)];
        let i010 = self.s[idx(x0u, y1u, z0u)];
        let i001 = self.s[idx(x0u, y0u, z1u)];
        let i000 = self.s[idx(x0u, y0u, z0u)];
        i111 - i110 - i101 - i011 + i100 + i010 + i001 - i000
    }
}

// ==================== 变体体积表 ====================

const WALL_TOTAL: usize = 15;
const PANE_TOTAL: usize = 15;

/// 15 种墙/玻璃板槽位模式 [east, west, north, south] 贯穿。
const SLOT_PATS: [[bool; 4]; 15] = [
    [false, false, false, false],
    [false, true,  false, false],
    [true,  false, false, false],
    [false, false, false, true],
    [false, false, true,  false],
    [true,  true,  false, false],
    [false, false, true,  true],
    [false, true,  false, true],
    [false, true,  true,  false],
    [true,  false, false, true],
    [true,  false, true,  false],
    [true,  true,  false, true],
    [true,  true,  true,  false],
    [false, true,  true,  true],
    [true,  false, true,  true],
];

fn slotted_total(pat: usize, center_lo: i32, center_hi: i32, r: i32) -> i32 {
    let pat = &SLOT_PATS[pat];
    let i_lo = if pat[0] { 0 } else { center_lo * r / 16 };
    let i_hi = if pat[1] { r } else { (center_hi + 1) * r / 16 };
    let k_lo = if pat[3] { 0 } else { center_lo * r / 16 };
    let k_hi = if pat[2] { r } else { (center_hi + 1) * r / 16 };
    (i_hi - i_lo) * r * (k_hi - k_lo)
}

/// 三种分辨率(16/32/64)下各变体的满体积参考值。
pub fn precompute_totals() -> [[i32; TYPE_COUNT]; 3] {
    let mut totals = [[0i32; TYPE_COUNT]; 3];
    for (ri, &r) in [16i32, 32, 64].iter().enumerate() {
        totals[ri][TYPE_FULL as usize] = r * r * r;
        totals[ri][1] = r * (r / 2) * r;
        totals[ri][2] = r * (r / 2) * r;
        for t in 3..=10 {
            totals[ri][t] = r * r * r * 3 / 4;
        }
        for t in 11..=18 {
            totals[ri][t] = r * r * r * 7 / 8;
        }
        for t in 19..=26 {
            totals[ri][t] = r * r * r * 5 / 8;
        }
        for t in 27..=32 {
            totals[ri][t] = r * r * r * 3 / 16;
        }
        for t in 33..=38 {
            totals[ri][t] = r * r * r * 3 / 4;
        }
        for wt in 0..WALL_TOTAL {
            totals[ri][WALL_START as usize + wt] = slotted_total(wt, 5, 10, r);
        }
        for pt in 0..PANE_TOTAL {
            totals[ri][PANE_START as usize + pt] = slotted_total(pt, 7, 8, r);
        }
        totals[ri][TYPE_DAYLIGHT_DETECTOR as usize] = r * (6 * r / 16) * r;
    }
    totals
}

/// 计算变体 ty 在分辨率 r 下的占位体积(含对角线切分组合)。
/// 几何定义统一为 voxel 语义:trapdoor = r*3/16 薄片,piston = h+h/2 薄片。
pub fn variant_volume(
    ty: i32, r: i32, h: i32, full: i32,
    query: &mut impl FnMut(i32, i32, i32, i32, i32, i32) -> i32,
) -> i32 {
    match ty {
        0 => full,
        1 => query(0, r, 0, h, 0, r),
        2 => query(0, r, h, r, 0, r),
        3 => query(0, r, 0, h, 0, h) + query(0, r, 0, r, h, r),
        4 => query(0, r, 0, h, h, r) + query(0, r, 0, r, 0, h),
        5 => query(0, r, h, r, 0, h) + query(0, r, 0, r, h, r),
        6 => query(0, r, h, r, h, r) + query(0, r, 0, r, 0, h),
        7 => query(h, r, 0, h, 0, r) + query(0, h, 0, r, 0, r),
        8 => query(0, h, 0, h, 0, r) + query(h, r, 0, r, 0, r),
        9 => query(h, r, h, r, 0, r) + query(0, h, 0, r, 0, r),
        10 => query(0, h, h, r, 0, r) + query(h, r, 0, r, 0, r),
        11 => full - query(0, h, h, r, 0, h),
        12 => full - query(h, r, h, r, h, r),
        13 => full - query(0, h, h, r, h, r),
        14 => full - query(h, r, h, r, 0, h),
        15 => full - query(0, h, 0, h, 0, h),
        16 => full - query(h, r, 0, h, h, r),
        17 => full - query(0, h, 0, h, h, r),
        18 => full - query(h, r, 0, h, 0, h),
        19 => query(h, r, 0, h, h, r) + query(0, r, h, r, 0, r),
        20 => query(0, h, 0, h, 0, h) + query(0, r, h, r, 0, r),
        21 => query(0, h, 0, h, h, r) + query(0, r, h, r, 0, r),
        22 => query(h, r, 0, h, 0, h) + query(0, r, h, r, 0, r),
        23 => query(0, r, 0, h, 0, r) + query(h, r, h, r, h, r),
        24 => query(0, r, 0, h, 0, r) + query(0, h, h, r, 0, h),
        25 => query(0, r, 0, h, 0, r) + query(0, h, h, r, h, r),
        26 => query(0, r, 0, h, 0, r) + query(h, r, h, r, 0, h),
        27 => query(0, r, 0, r * 3 / 16, 0, r),
        28 => query(0, r, r - r * 3 / 16, r, 0, r),
        29 => query(r - r * 3 / 16, r, 0, r, 0, r),
        30 => query(0, r * 3 / 16, 0, r, 0, r),
        31 => query(0, r, 0, r, 0, r * 3 / 16),
        32 => query(0, r, 0, r, r - r * 3 / 16, r),
        33 => query(0, r, 0, h + h / 2, 0, r),
        34 => query(0, r, h - h / 2, r, 0, r),
        35 => query(0, h + h / 2, 0, r, 0, r),
        36 => query(h - h / 2, r, 0, r, 0, r),
        37 => query(0, r, 0, r, 0, h + h / 2),
        38 => query(0, r, 0, r, h - h / 2, r),
        69 => query(0, r, 0, r * 6 / 16, 0, r),
        ty if ty >= WALL_START && ty < PANE_START => {
            let pat = (ty - WALL_START) as usize;
            let pat_data = &SLOT_PATS[pat];
            let i_lo = if pat_data[0] { 0 } else { 5 * r / 16 };
            let i_hi = if pat_data[1] { r } else { 11 * r / 16 };
            let k_lo = if pat_data[3] { 0 } else { 5 * r / 16 };
            let k_hi = if pat_data[2] { r } else { 11 * r / 16 };
            query(i_lo, i_hi, 0, r, k_lo, k_hi)
        },
        ty if ty >= PANE_START => {
            let pat = (ty - PANE_START) as usize;
            let pat_data = &SLOT_PATS[pat];
            let i_lo = if pat_data[0] { 0 } else { 7 * r / 16 };
            let i_hi = if pat_data[1] { r } else { 9 * r / 16 };
            let k_lo = if pat_data[3] { 0 } else { 7 * r / 16 };
            let k_hi = if pat_data[2] { r } else { 9 * r / 16 };
            query(i_lo, i_hi, 0, r, k_lo, k_hi)
        },
        _ => 0,
    }
}

/// 根据开关与 slab_penalty 过滤可用变体。
/// 按变体位掩码筛出可用类型码。
///
/// `wall_allowed` 由调用方按几何条件决定(墙类需要 slab_penalty 达标)。
pub fn active_variants_mask(mask: i32, wall_allowed: bool) -> Vec<i32> {
    let on = |bit: i32| (mask & bit) != 0;
    (0i32..TYPE_COUNT as i32).filter(|&ty| {
        ty == TYPE_FULL
            || (ty >= SLAB_START && ty < STAIR_START && on(VARIANT_SLABS))
            || (ty >= STAIR_START && ty < TRAPDOOR_START && on(VARIANT_STAIRS))
            || (ty >= TRAPDOOR_START && ty < PISTON_START && on(VARIANT_TRAPDOORS))
            || (ty >= PISTON_START && ty < WALL_START && on(VARIANT_PISTONS))
            || (ty >= WALL_START && ty < PANE_START && on(VARIANT_WALLS) && wall_allowed)
            || (ty >= PANE_START && ty != TYPE_DAYLIGHT_DETECTOR && on(VARIANT_PANES))
            || (ty == TYPE_DAYLIGHT_DETECTOR && on(VARIANT_DAYLIGHT_DETECTORS))
    }).collect()
}

/// 一轮变体匹配的结果:Finish(Option<(ty, fill)>) 直接返回;Next 进入下一分辨率。
pub enum RoundResult {
    Finish(Option<(i32, i32)>),
    Next,
}

/// [`pick_variant_round`] 的详细信息版本：`Next` 时额外给出「最高分候选」与
/// 「平票集合是否跨变体族」。
///
/// 深轮策略需要这两个信息（见 voxel_lib 的 `DeepRoundMode`）：
/// - 同族平票（例如两个楼梯朝向的取舍）在 r32 就地决胜几乎不改变视觉族；
/// - 跨族平票（例如整块 vs 楼梯、活板门 vs 玻璃板）才值得支付 r64 的高昂代价。
pub enum RoundResultEx {
    Finish(Option<(i32, i32)>),
    /// 平票升级。`best_ty` = 最高分候选；`cross_family` = 平票集合跨变体族（含 TYPE_FULL）。
    Next { best_ty: i32, cross_family: bool },
}

/// 类型码 → 变体族。族内差异通常只是朝向/半高；族间差异是可见的方块种类变化。
fn variant_family(ty: i32) -> u8 {
    match ty {
        0 => 0,
        1..=2 => 1,
        3..=26 => 2,
        27..=32 => 3,
        33..=38 => 4,
        39..=53 => 5,
        54..=68 => 6,
        69 => 7,
        _ => 8,
    }
}

/// 一轮 16/32/64 分辨率的变体匹配（详细信息版）：打分、eps 过滤、收敛判定。
/// 原地更新 active 为下一轮候选集。
pub fn pick_variant_round_ex(
    r: i32, h: i32, full: i32, fill_pct: i32,
    slab_penalty: f32,
    active: &mut Vec<i32>,
    totals_at_res: &[i32; TYPE_COUNT],
    voxel_eps: f32,
    query: &mut impl FnMut(i32, i32, i32, i32, i32, i32) -> i32,
) -> RoundResultEx {
    let mut scores: Vec<(i32, f32, i32)> = Vec::with_capacity(active.len());
    for &ty in active.iter() {
        let inside = variant_volume(ty, r, h, full, query);
        if ty == TYPE_FULL && inside == totals_at_res[TYPE_FULL as usize] {
            return RoundResultEx::Finish(Some((TYPE_FULL, 100)));
        }
        let total = totals_at_res[ty as usize];
        let mut score = (3 * inside - 2 * total) as f32;
        if ty != TYPE_FULL { score /= slab_penalty; }
        scores.push((ty, score, inside));
    }

    let eps = voxel_eps * totals_at_res[TYPE_FULL as usize] as f32;
    let best = scores.iter().max_by(|a, b| a.1.partial_cmp(&b.1).unwrap()).unwrap();
    if best.1 <= 0.0 { return RoundResultEx::Finish(None); }

    let candidates: Vec<&(i32, f32, i32)> = scores.iter().filter(|s| s.1 >= best.1 - eps).collect();
    if candidates.len() == 1 {
        return RoundResultEx::Finish(Some((candidates[0].0, fill_pct)));
    }

    if r == 64 {
        // 与低分辨率一致的 score 决胜(最贴合变体优先)。
        return RoundResultEx::Finish(Some((best.0, fill_pct)));
    }

    // 平票集合的族分布（用于「仅跨族才升级 r64」策略）
    let mut fams = [false; 9];
    for s in &candidates {
        fams[variant_family(s.0) as usize] = true;
    }
    let mut fam_count = 0usize;
    for f in fams {
        if f { fam_count += 1; }
    }

    active.clear();
    active.extend(candidates.iter().map(|s| s.0));
    RoundResultEx::Next { best_ty: best.0, cross_family: fam_count > 1 }
}

/// 一轮 16/32/64 分辨率的变体匹配:打分、eps 过滤、收敛判定。
/// 原地更新 active 为下一轮候选集。
pub fn pick_variant_round(
    r: i32, h: i32, full: i32, fill_pct: i32,
    slab_penalty: f32,
    active: &mut Vec<i32>,
    totals_at_res: &[i32; TYPE_COUNT],
    voxel_eps: f32,
    query: &mut impl FnMut(i32, i32, i32, i32, i32, i32) -> i32,
) -> RoundResult {
    match pick_variant_round_ex(
        r, h, full, fill_pct, slab_penalty, active, totals_at_res, voxel_eps, query,
    ) {
        RoundResultEx::Finish(v) => RoundResult::Finish(v),
        RoundResultEx::Next { .. } => RoundResult::Next,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn totals_match_protocol() {
        let totals = precompute_totals();
        for (ri, &r) in [16i32, 32, 64].iter().enumerate() {
            assert_eq!(totals[ri][0], r * r * r, "full r={r}");
            assert_eq!(totals[ri][1], r * (r / 2) * r, "slab r={r}");
            assert_eq!(totals[ri][3], r * r * r * 3 / 4, "stair r={r}");
            assert_eq!(totals[ri][27], r * r * r * 3 / 16, "trapdoor r={r}");
            assert_eq!(totals[ri][33], r * r * r * 3 / 4, "piston r={r}");
            assert_eq!(totals[ri][69], r * (6 * r / 16) * r, "daylight r={r}");
        }
    }

    /// 统一几何自洽:满格体素时各变体的查询体积必须等于 totals 参考值。
    #[test]
    fn variant_volume_matches_total() {
        let totals = precompute_totals();
        for (ri, &r) in [16i32, 32, 64].iter().enumerate() {
            let ps = PrefSum3D::build_with(r, &mut |_, _, _| true);
            let h = r / 2;
            let full = ps.query(0, r, 0, r, 0, r);
            let mut q = |a: i32, b: i32, c: i32, d: i32, e: i32, f: i32| ps.query(a, b, c, d, e, f);
            for ty in 0..TYPE_COUNT as i32 {
                let v = variant_volume(ty, r, h, full, &mut q);
                assert_eq!(v, totals[ri][ty as usize], "ty={ty} r={r}");
            }
        }
    }

    // ==================== 类型码协议自洽 ====================

    /// 各类别起始码必须严格递增,且首码为 0。
    #[test]
    fn protocol_ranges_are_ordered() {
        let starts = [
            ("TYPE_FULL", TYPE_FULL),
            ("SLAB_START", SLAB_START),
            ("STAIR_START", STAIR_START),
            ("TRAPDOOR_START", TRAPDOOR_START),
            ("PISTON_START", PISTON_START),
            ("WALL_START", WALL_START),
            ("PANE_START", PANE_START),
            ("TYPE_DAYLIGHT_DETECTOR", TYPE_DAYLIGHT_DETECTOR),
        ];
        assert_eq!(starts[0].1, 0, "首个类型码必须为 0");
        for w in starts.windows(2) {
            assert!(
                w[0].1 < w[1].1,
                "类别起始码必须严格递增:{} = {} 不小于 {} = {}",
                w[0].0, w[0].1, w[1].0, w[1].1
            );
        }
    }

    /// `TYPE_COUNT` 必须恰好等于末类别码 + 1 —— 防止加了新类别却忘记同步计数,
    /// 那会让 Java 侧 `typeCounts[ty]++` 越界或 `lookup` 静默回退 FULL。
    #[test]
    fn type_count_covers_all_codes() {
        assert_eq!(
            TYPE_COUNT as i32,
            TYPE_DAYLIGHT_DETECTOR + 1,
            "TYPE_COUNT 应为末类别码 + 1"
        );
    }

    /// wall 与 pane 各占 15 个槽位(15 种 SLOT_PATS 连接模式)。
    #[test]
    fn wall_and_pane_spans_are_fifteen() {
        assert_eq!(PANE_START - WALL_START, 15, "wall 应占 15 个槽位");
        assert_eq!(
            TYPE_DAYLIGHT_DETECTOR - PANE_START, 15,
            "pane 应占 15 个槽位"
        );
    }

    /// 每个类别区间的宽度都必须为正,且区间连续无空洞、无重叠。
    #[test]
    fn protocol_ranges_are_contiguous() {
        let bounds = [
            TYPE_FULL,
            SLAB_START,
            STAIR_START,
            TRAPDOOR_START,
            PISTON_START,
            WALL_START,
            PANE_START,
            TYPE_DAYLIGHT_DETECTOR,
            TYPE_COUNT as i32,
        ];
        // 相邻边界差 = 该类别宽度,必须 >= 1;累加应恰好覆盖 [0, TYPE_COUNT)
        let mut covered = 0;
        for w in bounds.windows(2) {
            let width = w[1] - w[0];
            assert!(width >= 1, "类别宽度必须 >= 1,实际 {width}(区间 {:?})", w);
            covered += width;
        }
        assert_eq!(
            covered, TYPE_COUNT as i32,
            "各类别宽度累加应恰好等于 TYPE_COUNT(无空洞无重叠)"
        );
    }

    // ==================== 变体位掩码语义 ====================

    /// 掩码为 0 时只剩 TYPE_FULL;掩码为 VARIANT_ALL 时覆盖全部类型码
    /// (墙类额外受 wall_allowed 约束)。
    #[test]
    fn variant_mask_bounds() {
        assert_eq!(active_variants_mask(0, true), vec![TYPE_FULL],
            "掩码 0 应只剩 TYPE_FULL");
        assert_eq!(active_variants_mask(0, false), vec![TYPE_FULL]);

        let all_allow = active_variants_mask(VARIANT_ALL, true);
        assert_eq!(all_allow.len(), TYPE_COUNT,
            "全掩码 + wall_allowed 应覆盖全部 {} 个类型码", TYPE_COUNT);

        let all_deny = active_variants_mask(VARIANT_ALL, false);
        assert_eq!(all_deny.len(), TYPE_COUNT - 15,
            "wall_allowed=false 应排除 15 个墙类槽位");
        assert!(!all_deny.iter().any(|&ty| ty >= WALL_START && ty < PANE_START),
            "wall_allowed=false 时结果不应含墙类码");
    }

    /// 每个单独的位只应放开自己那一段码区间(墙类需 wall_allowed)。
    #[test]
    fn variant_mask_bits_are_independent() {
        let cases: [(i32, i32, i32); 7] = [
            (VARIANT_SLABS,              SLAB_START,     STAIR_START),
            (VARIANT_STAIRS,             STAIR_START,    TRAPDOOR_START),
            (VARIANT_TRAPDOORS,          TRAPDOOR_START, PISTON_START),
            (VARIANT_PISTONS,            PISTON_START,   WALL_START),
            (VARIANT_WALLS,              WALL_START,     PANE_START),
            (VARIANT_PANES,              PANE_START,     TYPE_DAYLIGHT_DETECTOR),
            (VARIANT_DAYLIGHT_DETECTORS, TYPE_DAYLIGHT_DETECTOR, TYPE_DAYLIGHT_DETECTOR + 1),
        ];
        for (bit, from, to) in cases {
            let got = active_variants_mask(bit, true);
            let mut want: Vec<i32> = vec![TYPE_FULL];
            for ty in from..to {
                if ty != TYPE_FULL { want.push(ty); }
            }
            assert_eq!(got, want,
                "位 0x{:x} 应恰好放开 [{}, {}) 区间", bit, from, to);
        }
    }

    /// 位序必须与 Java 侧 VariantOptions 一致(1<<0 .. 1<<6,连续无空洞)。
    #[test]
    fn variant_bits_are_contiguous_from_zero() {
        let bits = [
            VARIANT_SLABS, VARIANT_STAIRS, VARIANT_TRAPDOORS, VARIANT_PISTONS,
            VARIANT_WALLS, VARIANT_PANES, VARIANT_DAYLIGHT_DETECTORS,
        ];
        assert_eq!(bits.len(), VARIANT_COUNT);
        for (i, &b) in bits.iter().enumerate() {
            assert_eq!(b, 1 << i, "第 {i} 个类别位应为 1<<{i}");
        }
        assert_eq!(VARIANT_ALL, bits.iter().fold(0, |a, &b| a | b));
    }

    /// `protocol_signature()` 必须确定、非零,且对协议改动敏感。
    ///
    /// 此处硬编码的期望值是「当前协议」的指纹。**若本断言变红,说明协议
    /// 发生了变化 —— 必须同步更新 Java 侧 VoxelBlockStates.java / VariantOptions.java
    /// 并重新采集此值**,否则两侧漂移会静默放错方块。
    ///
    /// 变更史:
    /// - 初版(11 字段,类型码 + HEADER_SIZE + BLOCK_STRIDE):-8792362790105563002
    /// - 现版(13 字段,追加 VARIANT_COUNT + VARIANT_ALL):838380842359923358
    #[test]
    fn protocol_signature_is_stable() {
        let sig = protocol_signature();
        assert_ne!(sig, 0, "指纹不应为 0");
        assert_eq!(sig, protocol_signature(), "指纹必须确定");
        assert_eq!(
            sig, 838_380_842_359_923_358_i64,
            "\n类型码协议指纹变化!当前 = {sig}\n\
             若这是有意的协议变更,请:\n\
             1) 同步修改 Java 侧 VoxelBlockStates.java 的常量\n\
             2) 更新本断言的期望值\n\
             3) 确认 Java 侧握手校验读取的是同一算法"
        );
    }
}
