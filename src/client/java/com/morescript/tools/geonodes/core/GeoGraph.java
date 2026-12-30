package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 几何节点图（图数据）：节点 + 连线 + schema 版本。
 * <p>纯数据结构，线程不安全（编辑器/求值器各自持锁或用快照）。
 */
public final class GeoGraph {

    /** 当前 schema 版本；加载时由 GeoGraphIo 迁移到该版本。 */
    public static final int CURRENT_VERSION = 1;

    public String name = "untitled";
    public int version = CURRENT_VERSION;
    public final List<GeoNode> nodes = new ArrayList<>();
    public final List<GeoLink> links = new ArrayList<>();

    public GeoNode node(int id) {
        for (GeoNode n : nodes) {
            if (n.id == id) return n;
        }
        return null;
    }

    public GeoNode nodeByType(String typeId) {
        for (GeoNode n : nodes) {
            if (typeId.equals(n.typeId)) return n;
        }
        return null;
    }

    public List<GeoLink> linksInto(int nodeId, String portId) {
        List<GeoLink> out = new ArrayList<>();
        for (GeoLink l : links) {
            if (l.toNode == nodeId && portId.equals(l.toPortId)) out.add(l);
        }
        return out;
    }

    public List<GeoLink> linksInto(int nodeId) {
        List<GeoLink> out = new ArrayList<>();
        for (GeoLink l : links) {
            if (l.toNode == nodeId) out.add(l);
        }
        return out;
    }

    public List<GeoLink> linksFrom(int nodeId) {
        List<GeoLink> out = new ArrayList<>();
        for (GeoLink l : links) {
            if (l.fromNode == nodeId) out.add(l);
        }
        return out;
    }

    public int nextNodeId() {
        int max = 0;
        for (GeoNode n : nodes) max = Math.max(max, n.id);
        return max + 1;
    }

    public int nextLinkId() {
        int max = 0;
        for (GeoLink l : links) max = Math.max(max, l.id);
        return max + 1;
    }

    /** 深拷贝（用于快照/求值期隔离）。 */
    public GeoGraph copy() {
        GeoGraph g = new GeoGraph();
        g.name = name;
        g.version = version;
        for (GeoNode n : nodes) g.nodes.add(n.copy());
        for (GeoLink l : links) g.links.add(l.copy());
        return g;
    }

    /** 结构哈希（忽略画布坐标与随机访问顺序；用于缓存失效判定）。 */
    public long structureHash() {
        long h = 1125899906842597L;
        h = 31 * h + name.hashCode();
        h = 31 * h + version;
        for (GeoNode n : nodes) {
            h = 31 * h + n.id;
            h = 31 * h + n.typeId.hashCode();
            for (var e : n.props.entrySet()) {
                h = 31 * h + e.getKey().hashCode();
                Object v = e.getValue();
                if (v instanceof float[] f) {
                    for (float x : f) h = 31 * h + Float.floatToIntBits(x);
                } else if (v instanceof int[] ia) {
                    for (int x : ia) h = 31 * h + x;
                } else {
                    h = 31 * h + (v == null ? 0 : v.hashCode());
                }
            }
        }
        for (GeoLink l : links) {
            h = 31 * h + l.fromNode;
            h = 31 * h + l.fromPortId.hashCode();
            h = 31 * h + l.toNode;
            h = 31 * h + l.toPortId.hashCode();
        }
        return h;
    }

    @Override
    public String toString() {
        return "GeoGraph[" + name + ", nodes=" + nodes.size() + ", links=" + links.size() + "]";
    }
}
