package com.morescript.jni;

import com.morescript.ffm.binding.PatinaBinding;

/**
 * Patina 曲度计算的原生绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code CurvatureEngine}）无需改动。
 *
 * <p><b>失败语义（与迁移前一致）</b>：原生库不可用、参数非法（如 {@code coords}
 * 长度不是 3 的倍数、{@code solid} 短于体积）或计算 panic 时返回 {@code null}，
 * 调用方据此回退 Java 实现 —— 原生库缺失不应让工具不可用。
 *
 * <p>注意 FFM 绑定抛出的 {@code FfmException} 同样会被调用方的
 * {@code catch (Throwable)} 兜住并走回退路径，端到端行为不变。
 */
public class NativePatina {

    /**
     * 批量曲度计算。
     *
     * @param solid   平铺字节网格（索引 {@code x*sizeY*sizeZ + y*sizeZ + z}，含 pad）
     * @param coords  {@code 3*k} 交错的世界坐标 {@code (x,y,z)}
     * @param radius  采样半径
     * @param pad     网格填充
     * @param wLayer  曼哈顿层权重（Java 标定后传入，语义不可在原生侧重算）
     * @param wFlat   各半径平面基准
     * @param wCorner 凸角基准
     * @return 长度 {@code coords.length / 3} 的曲度数组；失败返回 {@code null}
     */
    public static float[] curvatures(
        byte[] solid,
        int sizeX, int sizeY, int sizeZ,
        int[] coords,
        int radius,
        int pad,
        int minX, int minY, int minZ,
        float[] wLayer, float[] wFlat, float[] wCorner
    ) {
        return PatinaBinding.curvatures(solid, sizeX, sizeY, sizeZ, coords,
            radius, pad, minX, minY, minZ, wLayer, wFlat, wCorner);
    }

    /** FFM 绑定是否可用（不可用时 {@link #curvatures} 恒返回 null）。 */
    public static boolean isNativeAvailable() {
        return PatinaBinding.isAvailable();
    }
}
