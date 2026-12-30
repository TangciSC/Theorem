package com.morescript.jni;

import com.morescript.ffm.binding.AetherflowBinding;
import com.morescript.ffm.binding.ColorBinding;
import com.morescript.ffm.binding.MagnetBinding;
import com.morescript.ffm.binding.MeshBinding;
import com.morescript.ffm.binding.MetaballBinding;
import com.morescript.ffm.binding.NoiseBinding;
import com.morescript.ffm.binding.PatinaBinding;
import com.morescript.ffm.binding.VoxelShaderBinding;

/**
 * 原生加速可用性查询。
 *
 * <h2>职责变更（26.2 FFM 迁移）</h2>
 * JNI 时代本类负责两件事：从 jar 提取 {@code *_jni.dll} 到临时文件、用
 * {@code System.load()} 装载，并提供 {@code ensureXxxLoaded()} 供各模块在静态块里调用。
 *
 * <p>迁移到 FFM 后，<b>加载与符号解析全部由
 * {@link com.morescript.ffm.NativeLibraryLoader} 承担</b>，本类只剩一个职责：
 * 给各 Engine（{@code MagnetNetwork} / {@code WoolNetwork} / {@code CurvatureEngine} /
 * {@code LightField} 等）提供「原生加速是否可用」的统一查询入口。
 *
 * <p><b>为什么保留这个类而不是让调用点直接用 binding</b>：
 * 这些 Engine 的门禁写法是 {@code if (NativeLibLoader.isXxxLoaded())}，
 * 保留同名方法可让<b>调用点零改动</b>；同时把「模块 ↔ binding」的对应关系
 * 集中在一处，将来模块增删只改本文件。
 *
 * <p><b>已删除</b>：{@code loadLib} / {@code ensureLoaded} / {@code ensureVoxelLoaded} /
 * {@code ensureMetaballLoaded} / {@code ensureColorLoaded} / {@code ensurePatinaLoaded} /
 * {@code ensureAetherflowLoaded} / {@code ensureMagnetLoaded} / {@code ensureVoxelShaderLoaded}，
 * 以及原先调用它们的 7 处。
 *
 * <p>删除理由：这些方法会 {@code System.load} 已从发行包剔除的 {@code *_jni.dll}；
 * 资源缺失时回退 {@code System.loadLibrary} 会抛 {@link UnsatisfiedLinkError}，
 * 保留即为运行期地雷。FFM 的符号解析是<b>惰性</b>的（首次用到某 binding 时才
 * {@code libraryLookup + downcallHandle}），无需显式预热。
 */
public final class NativeLibLoader {

    private NativeLibLoader() {}

    // ==================================================================
    // 可用性查询（供各 Engine 门禁使用）
    // ==================================================================

    /** 噪声模块（perlin / simplex / … / 批量预览）原生加速是否可用。 */
    public static boolean isLoaded() {
        return NoiseBinding.isAvailable();
    }

    /** 体素化（{@link NativeMesh}）原生加速是否可用。 */
    public static boolean isVoxelLoaded() {
        return MeshBinding.isAvailable();
    }

    /** 元球体素化（{@link NativeMetaball}）原生加速是否可用。 */
    public static boolean isMetaballLoaded() {
        return MetaballBinding.isAvailable();
    }

    /** 颜色匹配（{@link NativeColorMimic}）原生加速是否可用。 */
    public static boolean isColorLoaded() {
        return ColorBinding.isAvailable();
    }

    /** 曲率（{@link NativePatina}）原生加速是否可用。 */
    public static boolean isPatinaLoaded() {
        return PatinaBinding.isAvailable();
    }

    /** 以太流（{@link NativeAetherflow}）原生加速是否可用。 */
    public static boolean isAetherflowLoaded() {
        return AetherflowBinding.isAvailable();
    }

    /** 磁场力线（{@link NativeMagnet}）原生加速是否可用。 */
    public static boolean isMagnetLoaded() {
        return MagnetBinding.isAvailable();
    }

    /** 体素着色（{@link NativeVoxelShader}）原生加速是否可用。 */
    public static boolean isVoxelShaderLoaded() {
        return VoxelShaderBinding.isAvailable();
    }
}
