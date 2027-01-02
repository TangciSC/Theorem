//! # FFM (Foreign Function & Memory) 导出层
//!
//! 为 Java 侧 `java.lang.foreign` 提供 C ABI 入口，替代 JNI。
//!
//! ## 为什么换 FFM（维护性优先）
//!
//! | 维度 | JNI | FFM |
//! |---|---|---|
//! | 函数名 | 必须是 `Java_<包名下划线>_<类>_<方法>`，包/类改名就断 | 任意名字，与 Java 侧常量表对应即可 |
//! | 参数传递 | 每次都要 `JNIEnv` + `JClass` 两个隐含参数 | 纯业务参数 |
//! | 数组访问 | `get_array_elements_critical` / `new_*_array` / `set_*_array_region` 三件套 | 裸指针，读写即用 |
//! | 类型安全 | 靠命名约定，写错到运行时才炸 | Java 侧 `FunctionDescriptor` 显式声明，布局不符即报错 |
//! | 异常 | `catch_unwind` 后还要手工 `ThrowNew` | 返回错误码，Java 侧统一翻译 |
//!
//! 性能实测两者差异落在测量噪音内（多线程场景尤其如此），
//! 故选型依据是**可维护性**而非吞吐。
//!
//! ## ABI 约定
//!
//! * **输入数组**：`*const T` + `len`（借用，不复制）
//! * **输出数组**：`*mut T` + `cap`，返回实际写入**元素个数**
//! * **返回值**：`>= 0` 成功；负数见 [`ERR_NULL`] / [`ERR_CAPACITY`] / [`ERR_PANIC`] / [`ERR_INVALID`]
//! * **bool**：`i32`，`0` 为假、非 0 为真
//! * **panic**：一律 catch，绝不跨 FFI unwind（那是 UB）
//!
//! ## 内存所有权
//!
//! 本层**不分配任何跨 FFI 生命周期的内存**：输入由调用方持有，
//! 输出写进调用方预分配的缓冲。Java 侧用 `Arena` 保证存活期，
//! 因此不存在「谁负责 free」的问题 —— 这也是相对 JNI 返回
//! `jbyteArray` 时那种「Rust 分配、JVM 回收」隐式约定的简化。

use std::panic::{catch_unwind, AssertUnwindSafe};

mod color;
mod fluid;
mod mesh;
mod metaball;
mod misc;
mod noise;
mod physics;

pub use color::*;
pub use fluid::*;
pub use mesh::*;
pub use metaball::*;
pub use misc::*;
pub use noise::*;
pub use physics::*;

// ==================================================================
// 错误码（Java 侧 FfmStatus 必须与此保持一致）
// ==================================================================

/// 入参含空指针。
pub const ERR_NULL: i64 = -1;
/// 输出缓冲不足（调用方应按容量查询函数扩容后重试）。
pub const ERR_CAPACITY: i64 = -2;
/// 参数非法（越界、长度不匹配等）。
pub const ERR_INVALID: i64 = -3;
/// 计算过程 panic（已 catch）。
pub const ERR_PANIC: i64 = -100;

// ==================================================================
// 通用工具
// ==================================================================

/// 由裸指针构造只读切片。
///
/// # Safety
/// 调用方必须保证 `ptr` 在返回切片的使用期内有效，且指向至少 `len` 个 `T`。
/// `len == 0` 时允许 `ptr` 为空（返回空切片）。
#[inline]
pub(crate) unsafe fn in_slice<'a, T>(ptr: *const T, len: usize) -> &'a [T] {
    if len == 0 || ptr.is_null() {
        &[]
    } else {
        std::slice::from_raw_parts(ptr, len)
    }
}

/// 由裸指针构造可变切片（用于 in-place 输出）。
///
/// # Safety
/// 同 [`in_slice`]，但额外要求 `ptr` 指向的内存不被其他引用别名。
#[inline]
pub(crate) unsafe fn in_slice_mut<'a, T>(ptr: *mut T, len: usize) -> &'a mut [T] {
    if len == 0 || ptr.is_null() {
        &mut []
    } else {
        std::slice::from_raw_parts_mut(ptr, len)
    }
}

/// 把切片写进调用方缓冲，返回写入元素个数。
///
/// # Safety
/// `out` 必须指向至少 `cap` 个 `T` 且可写。
#[inline]
pub(crate) unsafe fn write_out<T: Copy>(src: &[T], out: *mut T, cap: usize) -> i64 {
    if src.len() > cap {
        return ERR_CAPACITY;
    }
    if !src.is_empty() {
        std::ptr::copy_nonoverlapping(src.as_ptr(), out, src.len());
    }
    src.len() as i64
}

/// 统一 panic 保护：panic 时返回 `$on_err`。
///
/// 跨 FFI 边界 unwind 是未定义行为，必须挡住。
///
/// 注意宏体里用**完整路径** `::std::panic::*`：宏在调用方模块展开，
/// 若依赖 `lib.rs` 顶部的 `use`，子模块会报「cannot find function `catch_unwind`」。
macro_rules! ffi_guard {
    ($on_err:expr, $body:expr) => {
        match ::std::panic::catch_unwind(::std::panic::AssertUnwindSafe(|| $body)) {
            Ok(v) => v,
            Err(_) => return $on_err,
        }
    };
}
pub(crate) use ffi_guard;

/// 供各模块复用的 `catch_unwind` 包装（返回 `Option`，便于组合）。
#[inline]
pub(crate) fn guard<T>(f: impl FnOnce() -> T) -> Option<T> {
    catch_unwind(AssertUnwindSafe(f)).ok()
}

/// 检查两个布尔语义的整型入参。
#[inline]
pub(crate) fn truthy(v: i32) -> bool {
    v != 0
}
