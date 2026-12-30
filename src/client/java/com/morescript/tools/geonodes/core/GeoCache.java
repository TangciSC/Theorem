package com.morescript.tools.geonodes.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 求值结果缓存（架构 §5.4）：
 * <p>键 = {@code (graph.structureHash(), frame.frameKey(), frame.fps(), frame.seed())}。
 * 结构哈希已覆盖图内容（节点/类型/props/连线），所以不再单独把 graphRevision 放进键里；
 * 帧用 1/1000 量化（{@link FrameContext#frameKey()}），同帧播放/拖拽重复求值直接命中。
 * <p>容量 1..4（LRU，访问序）：编辑期间"当前图 + 相邻几帧"就够了，几何结果可能很大，不放大缓存。
 * <p>线程安全：全部公开方法 synchronized（求值器本身就地清理连线，串行化同时保护两者）。
 */
public final class GeoCache {

    public static final int MIN_CAPACITY = 1;
    public static final int MAX_CAPACITY = 4;
    /** 默认容量：前帧 + 当前帧，播放/拖拽最常用的两帧。 */
    public static final int DEFAULT_CAPACITY = 2;

    private final GeoEvaluator evaluator;
    private final int capacity;
    private final LinkedHashMap<Key, EvalResult> entries;

    public GeoCache() {
        this(new GeoEvaluator(), DEFAULT_CAPACITY);
    }

    public GeoCache(int capacity) {
        this(new GeoEvaluator(), capacity);
    }

    public GeoCache(GeoEvaluator evaluator, int capacity) {
        this.evaluator = evaluator == null ? new GeoEvaluator() : evaluator;
        this.capacity = Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, capacity));
        this.entries = new LinkedHashMap<>(8, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, EvalResult> eldest) {
                return size() > GeoCache.this.capacity;
            }
        };
    }

    /** 命中返回缓存结果；未命中返回 {@code null}（不触发求值）。 */
    public synchronized EvalResult get(GeoGraph graph, FrameContext frame) {
        if (graph == null) return null;
        return entries.get(key(graph, frame));
    }

    /** 显式写入缓存（键同样由 graph+frame 计算；图/结果为空则忽略）。 */
    public synchronized void put(GeoGraph graph, FrameContext frame, EvalResult result) {
        if (graph == null || result == null) return;
        entries.put(key(graph, frame), result);
    }

    /** 先查缓存，未命中则用内部求值器求值并回填。 */
    public synchronized EvalResult evaluate(GeoGraph graph, FrameContext frame) {
        if (graph == null) return evaluator.evaluate(null, frame);
        FrameContext fc = frame == null ? FrameContext.of(0, 20) : frame;
        Key k = key(graph, fc);
        EvalResult hit = entries.get(k);
        if (hit != null) return hit;
        EvalResult result = evaluator.evaluate(graph, fc);
        entries.put(k, result);
        return result;
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    public int capacity() {
        return capacity;
    }

    /** 缓存键：图结构哈希 + 量化帧 + fps + seed。 */
    private record Key(long structureHash, int frameKey, int fps, long seed) {}

    private static Key key(GeoGraph graph, FrameContext frame) {
        FrameContext fc = frame == null ? FrameContext.of(0, 20) : frame;
        return new Key(graph.structureHash(), fc.frameKey(), fc.fps(), fc.seed());
    }
}
