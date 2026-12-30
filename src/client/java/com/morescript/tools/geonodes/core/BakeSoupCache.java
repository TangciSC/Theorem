package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 烘焙 Phase 1（几何预计算）的帧几何缓存：保存每帧展开好的 {@link TriangleSoup}。
 *
 * <h2>为什么单独一层</h2>
 * <p>两阶段烘焙把「几何求值/展开（较快）」与「体素化（较慢）」拆开：Phase 1 先把所有帧的三角汤
 * 提前算好放进本缓存（worker 内），Phase 2 再逐帧拿三角汤喂给 {@link GeoVoxelBackend}。
 * 这样慢阶段可以连续批处理、不需要在 worker 里同时做图求值，也能在 Phase 1 结束时就报出
 * 「几何总量超限」而不是烘焙到一半才失败。
 *
 * <h2>内存上限</h2>
 * <p>按「顶点总数」和「三角总数」双重计量：
 * <ul>
 *   <li>{@link #MAX_VERTICES} = 1,500,000（{@code 3*V} 个 double ≈ 36MB）；</li>
 *   <li>{@link #MAX_TRIANGLES} = 2,000,000（{@code 3*F} 个 int ≈ 24MB）。</li>
 * </ul>
 * 任一超限时 {@link #put} 返回 false、不插入、并把 {@link #overflow()} 置 true —— 调用方据此停止烘焙
 * 并告警（绝不静默丢帧）。重复写入同一帧会先扣掉旧帧占用再判断（覆盖不误判超限）。
 *
 * <h2>纯度</h2>
 * <p>纯 Java（只依赖 core 的 {@link TriangleSoup} 与 JDK），可脱离 MC 单测；
 * <b>非线程安全</b>：本缓存由烘焙 worker 独占（Phase 1 写、Phase 2 读），主线程不读写。
 */
public final class BakeSoupCache {

    /** 顶点总数上限（3*V 个 double ≈ 36MB）。 */
    public static final long MAX_VERTICES = 1_500_000L;
    /** 三角总数上限（3*F 个 int ≈ 24MB）。 */
    public static final long MAX_TRIANGLES = 2_000_000L;

    /** 帧号有序（可导航；Phase 2 按帧号升序逐个体素化，进度可复现）。 */
    private final TreeMap<Integer, TriangleSoup> soups = new TreeMap<>();
    private long vertexCount;
    private long triangleCount;
    private boolean overflow;

    /** 清空全部帧并把溢出标志归零（等同 {@link #clear()}）。 */
    public void reset() {
        clear();
    }

    /**
     * 存入一帧三角形汤。空 soup（无顶点/无面）也允许存 —— 表示该帧没有几何，Phase 2 会产出
     * 「空协议」（回放时清空该帧的世界方块）。
     *
     * @return false = 超过 {@link #MAX_VERTICES}/{@link #MAX_TRIANGLES}（未插入；{@link #overflow()} 置 true），
     *         或 soup 为 null（视为非法输入，不置 overflow）
     */
    public boolean put(int frame, TriangleSoup soup) {
        if (soup == null) {
            return false;
        }
        long addVertices = soup.vertices.length / 3L;
        long addTriangles = soup.faces.length / 3L;
        TriangleSoup old = soups.get(frame);
        long oldVertices = old == null ? 0L : old.vertices.length / 3L;
        long oldTriangles = old == null ? 0L : old.faces.length / 3L;
        // 覆盖同帧：先扣旧帧占用再判断，避免重复烘焙同一帧时误判超限
        if (vertexCount - oldVertices + addVertices > MAX_VERTICES
                || triangleCount - oldTriangles + addTriangles > MAX_TRIANGLES) {
            overflow = true;
            return false;
        }
        soups.put(frame, soup);
        vertexCount = vertexCount - oldVertices + addVertices;
        triangleCount = triangleCount - oldTriangles + addTriangles;
        return true;
    }

    /** 读某帧三角汤；未缓存/该帧无几何（空 soup 对象仍会返回，{@code isEmpty()} 为 true）。 */
    public TriangleSoup get(int frame) {
        return soups.get(frame);
    }

    /** 已缓存帧数。 */
    public int size() {
        return soups.size();
    }

    /** 已缓存顶点总数。 */
    public long vertexCount() {
        return vertexCount;
    }

    /** 已缓存三角总数。 */
    public long triangleCount() {
        return triangleCount;
    }

    /** 帧号升序只读副本（Phase 2 遍历用；调用方修改列表不影响缓存）。 */
    public List<Integer> frames() {
        return new ArrayList<>(soups.keySet());
    }

    /** 清空全部帧、计数与溢出标志。 */
    public void clear() {
        soups.clear();
        vertexCount = 0L;
        triangleCount = 0L;
        overflow = false;
    }

    /** 上一次 put 是否触发过顶点/三角上限（{@link #reset()} / {@link #clear()} 后归零）。 */
    public boolean overflow() {
        return overflow;
    }

    @Override
    public String toString() {
        return "BakeSoupCache[frames=" + soups.size() + ", V=" + vertexCount + "/" + MAX_VERTICES
                + ", F=" + triangleCount + "/" + MAX_TRIANGLES + ", overflow=" + overflow + "]";
    }
}
