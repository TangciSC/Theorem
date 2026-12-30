package com.morescript.tools.tree;

import java.util.ArrayList;
import java.util.List;

/**
 * 程序化树的骨架：纯数据（节点 + 父子关系 + 半径），不含任何方块/网格信息。
 *
 * <p>节点按**创建顺序**存放，因此子节点下标一定大于父节点下标 ——
 * 管道模型的半径回推、平滑与网格生成都依赖这个不变量。
 */
public final class TreeSkeleton {

    /** 一个骨架节点（世界坐标 + 半径）。 */
    public static final class Node {
        public double x, y, z;
        /** 方块单位半径。 */
        public float radius;
        /** 父节点下标；根 = -1。 */
        public int parent = -1;
        /** 子节点数量（生成后统计，管道模型用）。 */
        public int children;
        /** 距根的分叉深度。 */
        public int depth;
        /** 是否主干节点（主干节点由 gizmo 样条决定）。 */
        public boolean trunk;

        public Node(double x, double y, double z, float radius, int parent, int depth, boolean trunk) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.parent = parent;
            this.depth = depth;
            this.trunk = trunk;
        }
    }

    public final List<Node> nodes = new ArrayList<>();

    /** 末梢节点（没有子节点的枝叶端点；二期树叶的锚点）。 */
    public final List<Integer> tips = new ArrayList<>();

    public int add(Node node) {
        int index = nodes.size();
        nodes.add(node);
        if (node.parent >= 0) {
            nodes.get(node.parent).children++;
        }
        return index;
    }

    public int size() {
        return nodes.size();
    }

    public boolean isEmpty() {
        return nodes.isEmpty();
    }

    /** 统计末梢节点。 */
    public void markTips() {
        tips.clear();
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).children == 0) {
                tips.add(i);
            }
        }
    }

    /**
     * 包围盒（含半径外扩），返回 {@code [minX,minY,minZ,maxX,maxY,maxZ]}。
     */
    public double[] bounds() {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Node n : nodes) {
            double r = n.radius;
            if (n.x - r < minX) minX = n.x - r;
            if (n.y - r < minY) minY = n.y - r;
            if (n.z - r < minZ) minZ = n.z - r;
            if (n.x + r > maxX) maxX = n.x + r;
            if (n.y + r > maxY) maxY = n.y + r;
            if (n.z + r > maxZ) maxZ = n.z + r;
        }
        return new double[] { minX, minY, minZ, maxX, maxY, maxZ };
    }
}
