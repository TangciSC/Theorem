package com.morescript.tools.geonodes.core;

/**
 * 连线（图数据）：按端口**稳定 id** 连接，不用下标。
 */
public final class GeoLink {

    public int id;
    public int fromNode;
    public String fromPortId;
    public int toNode;
    public String toPortId;

    public GeoLink() {}

    public GeoLink(int id, int fromNode, String fromPortId, int toNode, String toPortId) {
        this.id = id;
        this.fromNode = fromNode;
        this.fromPortId = fromPortId;
        this.toNode = toNode;
        this.toPortId = toPortId;
    }

    public GeoLink copy() {
        return new GeoLink(id, fromNode, fromPortId, toNode, toPortId);
    }

    @Override
    public String toString() {
        return "GeoLink[" + fromNode + "." + fromPortId + " -> " + toNode + "." + toPortId + "]";
    }
}
