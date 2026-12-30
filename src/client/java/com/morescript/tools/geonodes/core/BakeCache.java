package com.morescript.tools.geonodes.core;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * 帧缓存：逐帧烘焙产出的原生协议快照（{@code int[]}，前 12 头 + 每 5 int 一个方块）。
 *
 * <h2>用途</h2>
 * <p>「烘焙动画」把时间轴每一帧的体素化结果保存下来，回放时只需 {@code new TreeMap} 查表 +
 * 脏差量写世界（毫秒级、无需 worker 重新计算）。这是 Blender bake 的简化版：
 * 用固定内存换掉每帧实时体素化的开销。
 *
 * <h2>内存模型</h2>
 * <p>只保存<b>原生协议数组本身</b>（不解析成 BlockState / 不建 Axiom 区域），每个方块占
 * {@code BLOCK_STRIDE=5} 个 int，即 20 字节 + 12 项头（48 字节）。总预算
 * {@link #MAX_CACHED_BLOCKS} = 200 万方块 ≈ 40MB —— 超出时 {@link #put} 返回 false 且
 * <b>不插入</b>，由调用方停止烘焙并告警（绝不静默丢帧）。
 *
 * <h2>失效</h2>
 * <p>{@link #reset} 记录图的 {@code structureHash}；之后图被编辑（哈希变化）则 {@link #matches}
 * 返回 false，调用方应清缓存回落到实时重建。哈希失配时 {@link #frame} 仍能读到旧数据，
 * 但语义上已过期 —— 调用方不应在失配状态下使用。
 *
 * <h2>线程与纯度</h2>
 * <p>纯 Java（只依赖 JDK），无 MC/Axiom 依赖，可独立单测；<b>非线程安全</b>：
 * 只在渲染线程读写（与本系统其它状态机一致）。
 */
public final class BakeCache {

    /** 缓存方块总数上限（20B/方块协议 → 约 40MB）；达到上限后 {@link #put} 拒绝新帧。 */
    public static final long MAX_CACHED_BLOCKS = 2_000_000L;

    /** 原生协议头长度（与 {@code VoxelizationHelper.HEADER_SIZE} / Rust {@code HEADER_SIZE} 一致）。 */
    private static final int HEADER_SIZE = 12;
    /** 原生协议每方块步长（与 Rust {@code BLOCK_STRIDE} 一致）。 */
    private static final int BLOCK_STRIDE = 5;

    /** 按帧号有序（可导航：first/last/区间遍历）；value 为原生协议数组（调用方交出所有权）。 */
    private final TreeMap<Integer, int[]> frames = new TreeMap<>();
    /** 是否已由 {@link #reset} 配置（未配置时 {@link #matches} 恒 false，避免默认 0 哈希误判）。 */
    private boolean configured;
    private long structureHash;
    private int fps = 24;
    private int step = 1;
    private long cachedBlocks;

    /** 重置为一次新烘焙：清空旧帧、记录图哈希与时间轴参数（fps/step 非法值夹到 ≥1）。 */
    public void reset(long structureHash, int fps, int step) {
        clear();
        this.structureHash = structureHash;
        this.configured = true;
        this.fps = Math.max(1, fps);
        this.step = Math.max(1, step);
    }

    /** 图哈希是否与 {@link #reset} 时一致（false = 缓存已过期 / 尚未配置，调用方应 clear 回落实时）。 */
    public boolean matches(long structureHash) {
        return configured && this.structureHash == structureHash;
    }

    public boolean hasFrame(int frame) {
        return frames.containsKey(frame);
    }

    /** 读某帧协议；未缓存返回 null（{@code int[0]} 是合法的「该帧清空」标记，不是 null）。 */
    public int[] frame(int frame) {
        return frames.get(frame);
    }

    /**
     * 存入一帧。{@code nativeProtocol} 所有权移交给缓存：调用方此后不得修改该数组。
     *
     * @return false = 超过 {@link #MAX_CACHED_BLOCKS}（未插入）；null 协议同样拒绝
     */
    public boolean put(int frame, int[] nativeProtocol) {
        if (nativeProtocol == null) {
            return false;
        }
        long add = blocks(nativeProtocol);
        int[] old = frames.get(frame);
        long oldBlocks = old == null ? 0L : blocks(old);
        // 覆盖已有帧：新帧先扣掉旧帧占用再判断，避免"重复烘焙同一帧"误判超限
        if (cachedBlocks - oldBlocks + add > MAX_CACHED_BLOCKS) {
            return false;
        }
        frames.put(frame, nativeProtocol);
        cachedBlocks = cachedBlocks - oldBlocks + add;
        return true;
    }

    /** 已缓存帧数。 */
    public int size() {
        return frames.size();
    }

    /** 已缓存方块总数（按协议长度估算，空协议/清空帧计 0）。 */
    public long cachedBlocks() {
        return cachedBlocks;
    }

    /** 最小（第一）帧号；缓存为空返回 -1。 */
    public int firstFrame() {
        return frames.isEmpty() ? -1 : frames.firstKey();
    }

    /** 最大（最后）帧号；缓存为空返回 -1。 */
    public int lastFrame() {
        return frames.isEmpty() ? -1 : frames.lastKey();
    }

    public int step() {
        return step;
    }

    public int fps() {
        return fps;
    }

    /**
     * 清空缓存并让哈希失效（{@link #matches} 之后返回 false，除非再次 {@link #reset}）。
     * 保留 fps/step 无意义（下次 reset 会重设）。
     */
    public void clear() {
        frames.clear();
        cachedBlocks = 0L;
        structureHash = 0L;
        configured = false;
    }

    /** 只读视图（按帧号有序；统计/调试用）。数组本身仍归缓存所有，读取方不得修改。 */
    public Map<Integer, int[]> frames() {
        return Collections.unmodifiableMap(frames);
    }

    /** 一个协议数组估算的方块数：{@code length>=12 ? (length-12)/5 : 0}。 */
    private static long blocks(int[] protocol) {
        if (protocol.length < HEADER_SIZE) {
            return 0L;
        }
        return (protocol.length - HEADER_SIZE) / BLOCK_STRIDE;
    }

    @Override
    public String toString() {
        return "BakeCache[frames=" + frames.size() + ", blocks=" + cachedBlocks
                + ", range=" + firstFrame() + ".." + lastFrame()
                + ", step=" + step + ", fps=" + fps + ", hash=" + structureHash + "]";
    }
}
