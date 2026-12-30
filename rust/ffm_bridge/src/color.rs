//! 颜色匹配 FFM 导出（对应 JNI 的 `NativeColorMimic`，见 `rust/color_jni/src/lib.rs`）。
//!
//! ## 有状态：与其它模块不同
//!
//! 本模块**不是纯函数**。玻璃叠层索引（`ColorIndex`，层数 6 时 16^5 = 1,048,576 个点）
//! 的构建成本远高于单次查询，因此沿用 JNI 版的设计：构建一次存进进程级全局，
//! 后续 `match_many` / `save_index` 复用。
//!
//! 状态机（与 JNI 逐条对应）：
//!
//! | 调用 | 效果 |
//! |---|---|
//! | [`morescript_color_build_suffix_table`] | 覆盖全局索引（成功时） |
//! | [`morescript_color_match_many`] | 只读全局索引；无索引 → `ERR_INVALID` |
//! | [`morescript_color_save_index`] | 只读全局索引并序列化；无索引/层数不符 → 写 0 字节 |
//! | [`morescript_color_load_index`] | 覆盖全局索引（校验通过时） |
//!
//! ⚠️ **本状态属于 `ffm_bridge.dll` 自己**：`color_jni.dll` 里另有一份互不相通的索引。
//! Java 侧一旦走 FFM 路径，就必须四个调用全部走 FFM；混用会出现
//! 「build 成功但 save 返回空」这类看起来像 bug 的现象。
//!
//! ## 参数语义
//!
//! `layers` = 总层数（基础层 + 玻璃层），玻璃层数 `glass_count = layers - 1 ∈ [1,5]`
//! （即 `layers ∈ [2,6]`）。RGB 一律为 0–255 的浮点值。
//!
//! ## 与 JNI 版的行为差异（均为「把静默失败变成显式错误码」）
//!
//! | 场景 | JNI | 本层 |
//! |---|---|---|
//! | 入参非法 | 静默 `return`（void）或返回 `null` | 返回 `ERR_*` 负数 |
//! | 未建索引就 `match_many` | 静默什么都不写 | `ERR_INVALID` |
//! | `glass_rgb` 少于 48 个 f32 | 静默 `return` | `ERR_INVALID` |
//! | 输出缓冲不足 | 不存在（JNI 自己分配数组） | `ERR_CAPACITY`，**且不写半个缓冲区** |

use std::sync::RwLock;

use color_lib::{ColorIndex, GLASS_COUNT, MAX_GLASS_LAYERS, REFINE_TOP};

use crate::{
    ffi_guard, guard, in_slice, write_out, ERR_CAPACITY, ERR_INVALID, ERR_NULL, ERR_PANIC,
};

/// 进程级玻璃叠层索引（与 JNI 版同构：`build` 建、`match`/`save` 用、`load` 换）。
static INDEX: RwLock<Option<ColorIndex>> = RwLock::new(None);

/// 写入全局索引；锁中毒（上次写入者 panic）时取回内部值继续写 —— 与 JNI 版一致，
/// 避免一次 panic 让后续所有调用永久失败。
fn index_write(idx: Option<ColorIndex>) {
    match INDEX.write() {
        Ok(mut g) => *g = idx,
        Err(e) => *e.into_inner() = idx,
    }
}

/// 只读访问全局索引；同样对锁中毒做恢复（JNI 版读路径直接放弃，这里选择继续工作）。
fn with_index<T>(f: impl FnOnce(Option<&ColorIndex>) -> T) -> T {
    match INDEX.read() {
        Ok(g) => f(g.as_ref()),
        Err(e) => f(e.into_inner().as_ref()),
    }
}

/// [`morescript_color_save_index`] 的序列化长度公式（与 `color_lib` 的 `serialize` 布局一致）：
/// `u32 magic | u32 version | u32 glass_count | u32 n | n × Point(28B) | n × KdNode(16B) | i32 root`
/// = `16 + n*28 + n*16 + 4 = 20 + 44n`，其中 `n = 16^glass_count`。
#[inline]
fn serialized_len(glass_count: usize) -> i64 {
    let n = 16i64.pow(glass_count as u32);
    20 + n * 44
}

// ==================================================================
// 构建索引
// ==================================================================

/// 构建玻璃叠层匹配索引（`NativeColorMimic.buildSuffixTable`）。
///
/// * `glass_rgb`：**借用**调用方内存，长度须 ≥ `GLASS_COUNT * 3`（48）；
///   只取前 48 个 f32，布局为 16 种玻璃的 `(r,g,b)` 依次排列。
/// * `layers`：总层数，玻璃层数 `layers - 1` 必须落在 `1..=MAX_GLASS_LAYERS(5)`
///   （即 `layers ∈ 2..=6`；`layers` 为 1 或越界都返回 `ERR_INVALID`）。
///
/// 返回 `1` 成功；`ERR_NULL`（`glass_len > 0` 却是空指针）/ `ERR_INVALID`（层数或长度非法）/
/// `ERR_PANIC`（构建 panic，已 catch，全局索引保持原值）。
///
/// 与 JNI 的差异：JNI 是 `void`，任何失败都静默返回，调用方无从得知索引是否真的建好；
/// 这里返回状态码供 Java 侧判定。**成功时才覆盖**全局索引，失败不破坏已有索引。
#[no_mangle]
pub extern "C" fn morescript_color_build_suffix_table(
    layers: i32,
    glass_rgb: *const f32,
    glass_len: usize,
) -> i64 {
    // 空指针仅在「声明有长度」时才算错（长度 0 允许空指针，见 lib.rs 的 in_slice 约定）
    if glass_rgb.is_null() && glass_len > 0 {
        return ERR_NULL;
    }
    // layers 是 i32，先做范围判断再转 usize（负数不能直接 as 转换）
    let glass_count = layers - 1;
    if glass_count < 1 || glass_count > MAX_GLASS_LAYERS as i32 {
        return ERR_INVALID;
    }
    // SAFETY: 调用方保证 glass_rgb 在调用期间有效且至少 glass_len 个 f32
    let data = unsafe { in_slice(glass_rgb, glass_len) };
    if data.len() < GLASS_COUNT * 3 {
        return ERR_INVALID;
    }

    let mut glass = [[0f64; 3]; GLASS_COUNT];
    for (i, g) in glass.iter_mut().enumerate() {
        g[0] = data[i * 3] as f64;
        g[1] = data[i * 3 + 1] as f64;
        g[2] = data[i * 3 + 2] as f64;
    }

    // 构建是大头（层数 6 时约百万点 + KD-tree），panic 必须挡住
    let idx = ffi_guard!(ERR_PANIC, ColorIndex::build(glass_count as usize, &glass));
    index_write(Some(idx));
    1
}

// ==================================================================
// 批量匹配
// ==================================================================

/// 批量颜色匹配（`NativeColorMimic.matchMany`）。
///
/// * `n`：目标个数。`n <= 0` 直接返回 `0`（与 JNI 的「`n == 0` 早退」一致）；
/// * `targets` / `base_rgb`：长度均须 ≥ `n * 3`，布局为 `(r,g,b)` 三元组依次排列；
/// * `out_combo`：`n` 个 i32，每层 4 bit 的组合编码（层 0 = 近层），与 JNI 的 `int[]` 逐位一致；
/// * `out_dist`：`n` 个 f32，OKLab 距离（JNI 的 `float[]`）。
///
/// 返回写入的元素个数（= `n`，两个输出缓冲都是）；`n == 0` 时返回 `0`。
/// 失败：`ERR_NULL` / `ERR_INVALID`（长度不足、或**尚未构建索引**）/ `ERR_CAPACITY`。
///
/// `_layers` 为保留参数：JNI 版的 `matchMany` 同样收下不用（层数信息已在索引内）。
///
/// 与 JNI 的差异：
/// 1. JNI 未建索引时静默返回、输出数组保持原值；这里返回 `ERR_INVALID`，调用方能发现漏调 `build`；
/// 2. 两个输出缓冲的容量**先一起校验再写**，不会出现「combo 写了、dist 没写」的半写入。
#[no_mangle]
pub extern "C" fn morescript_color_match_many(
    _layers: i32,
    n: i32,
    targets: *const f32,
    targets_len: usize,
    base_rgb: *const f32,
    base_len: usize,
    out_combo: *mut i32,
    out_combo_cap: usize,
    out_dist: *mut f32,
    out_dist_cap: usize,
) -> i64 {
    if n <= 0 {
        return 0;
    }
    let n = n as usize;
    if targets.is_null() || base_rgb.is_null() || out_combo.is_null() || out_dist.is_null() {
        return ERR_NULL;
    }
    if targets_len < n * 3 || base_len < n * 3 {
        return ERR_INVALID;
    }
    // 两个输出缓冲一起判容量：避免一个写了一个没写的半成品
    if out_combo_cap < n || out_dist_cap < n {
        return ERR_CAPACITY;
    }
    // SAFETY: 调用方保证指针有效且长度正确
    let t_data = unsafe { in_slice(targets, targets_len) };
    let b_data = unsafe { in_slice(base_rgb, base_len) };

    let computed = with_index(|idx| {
        let index = idx?;
        let mut targets_f: Vec<[f64; 3]> = Vec::with_capacity(n);
        let mut base_f: Vec<[f64; 3]> = Vec::with_capacity(n);
        for i in 0..n {
            targets_f.push([
                t_data[i * 3] as f64,
                t_data[i * 3 + 1] as f64,
                t_data[i * 3 + 2] as f64,
            ]);
            base_f.push([
                b_data[i * 3] as f64,
                b_data[i * 3 + 1] as f64,
                b_data[i * 3 + 2] as f64,
            ]);
        }
        // 批量查询在色库侧是 rayon 并行，单点 panic 不能跨 FFI。
        // 这里用 `guard`（返回 Option）而非 `ffi_guard!`：后者的 `return` 会直接
        // 退出整个 FFI 函数，没法在闭包里表达「算失败就当作没有索引」。
        let results = guard(|| index.match_many(&targets_f, &base_f, REFINE_TOP))?;
        let combos: Vec<i32> = results.iter().map(|(_, c)| *c as i32).collect();
        let dists: Vec<f32> = results.iter().map(|(d, _)| *d as f32).collect();
        Some((combos, dists))
    });

    let Some((combos, dists)) = computed else {
        return ERR_INVALID; // 尚未构建索引
    };

    // SAFETY: 调用方保证 out_combo / out_dist 分别至少 out_combo_cap / out_dist_cap 个元素
    let w1 = unsafe { write_out(&combos, out_combo, out_combo_cap) };
    if w1 < 0 {
        return w1;
    }
    let w2 = unsafe { write_out(&dists, out_dist, out_dist_cap) };
    if w2 < 0 {
        return w2;
    }
    w2
}

// ==================================================================
// 序列化 / 反序列化
// ==================================================================

/// [`morescript_color_save_index`] 需要的输出缓冲字节数。
///
/// 返回：当前全局索引的层数与 `layers` 相符时的序列化长度；否则 `0`
/// （无索引 / 层数不符 —— 此时 `save_index` 会写出 0 字节，与 JNI 的「空数组」一致）。
/// `layers` 越界返回 `ERR_INVALID`。
///
/// 与 JNI 的差异：JNI 只能先 `serialize()` 出完整字节数组再问长度（层数 6 时 44 MB）；
/// 这里按固定布局直接算，O(1) 且不分配。
#[no_mangle]
pub extern "C" fn morescript_color_save_index_len(layers: i32) -> i64 {
    let glass_count = layers - 1;
    if glass_count < 1 || glass_count > MAX_GLASS_LAYERS as i32 {
        return ERR_INVALID;
    }
    with_index(|idx| match idx {
        Some(index) if index.glass_count + 1 == layers as usize => {
            serialized_len(index.glass_count)
        }
        _ => 0,
    })
}

/// 序列化全局索引（`NativeColorMimic.saveIndex`）。
///
/// * `out`：`*mut i8`（Java `byte[]`），长度须 ≥ [`morescript_color_save_index_len`]；
/// * 返回**写入的字节数**；无索引或 `index.glass_count + 1 != layers` 时返回 `0`
///   （JNI 版对应「返回长度 0 的 byte[]」，语义一致）。
///
/// 失败：`ERR_NULL`（`out` 为空指针）/ `ERR_CAPACITY`（缓冲不足，**不写半个缓冲区**）。
///
/// 与 JNI 的差异：JNI 自己 `new_byte_array` 返回给 JVM；这里写进调用方缓冲，
/// 所有权完全在 Java 的 `Arena` 上。字节序列**逐位一致**（同为 little-endian 布局）。
#[no_mangle]
pub extern "C" fn morescript_color_save_index(
    layers: i32,
    out: *mut i8,
    out_cap: usize,
) -> i64 {
    if out.is_null() {
        return ERR_NULL;
    }
    let bytes = with_index(|idx| match idx {
        Some(index) if layers >= 1 && index.glass_count + 1 == layers as usize => {
            Some(index.serialize())
        }
        _ => None,
    });
    let Some(bytes) = bytes else {
        return 0; // 无索引 / 层数不符：与 JNI 的空数组等价
    };
    if bytes.len() > out_cap {
        return ERR_CAPACITY;
    }
    // Java byte 有符号：u8 → i8 位级重解释（与 JNI 的 set_byte_array_region 前转换一致）
    let signed: Vec<i8> = bytes.iter().map(|&b| b as i8).collect();
    // SAFETY: 调用方保证 out 至少 out_cap 个 i8，且上面已确认 bytes.len() <= out_cap
    unsafe { write_out(&signed, out, out_cap) }
}

/// 载入全局索引（`NativeColorMimic.loadIndex`）。
///
/// * `data`：`*const i8`（Java `byte[]`），借用不复制；
/// * `layers`：总层数，必须与数据里的 `glass_count + 1` 相符。
///
/// 返回 `1` 成功（已替换全局索引）/ `0` 数据非法或层数不符（全局索引保持原值）/
/// `ERR_NULL`（`data_len > 0` 却是空指针）。
///
/// 与 JNI 的差异：JNI 返回 `boolean`（`false` 同时表示「数据坏」和「层数不符」，
/// 无法区分）；这里 `0` 同样合并两种情形，但额外用 `ERR_NULL` 区分「指针为空」这种
/// 编程错误。魔数/版本/完整性校验由 `color_lib::ColorIndex::load` 负责，与 JNI 同源。
#[no_mangle]
pub extern "C" fn morescript_color_load_index(
    layers: i32,
    data: *const i8,
    data_len: usize,
) -> i64 {
    if data.is_null() && data_len > 0 {
        return ERR_NULL;
    }
    // SAFETY: 调用方保证 data 在调用期间有效且至少 data_len 个 i8
    let raw = unsafe { in_slice(data, data_len) };
    let bytes: Vec<u8> = raw.iter().map(|&b| b as u8).collect();

    // 数据校验（魔数/版本/索引完整性）全在 color_lib 里，panic 不能跨 FFI
    let loaded = guard(|| ColorIndex::load(&bytes)).flatten();
    let Some(index) = loaded else {
        return 0;
    };
    if index.glass_count + 1 != layers as usize {
        return 0;
    }
    index_write(Some(index));
    1
}
