package com.morescript.misc.dougong;

/**
 * 扫描范围（闭区间）。
 *
 * @param minX 最小 X
 * @param minY 最小 Y
 * @param minZ 最小 Z
 * @param maxX 最大 X
 * @param maxY 最大 Y
 * @param maxZ 最大 Z
 */
public record Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {

    public Bounds {
        if (maxX < minX || maxY < minY || maxZ < minZ) {
            throw new IllegalArgumentException("选区为空");
        }
    }

    public int width() {
        return maxX - minX + 1;
    }

    public int height() {
        return maxY - minY + 1;
    }

    public int depth() {
        return maxZ - minZ + 1;
    }

    public long volume() {
        return (long) width() * height() * depth();
    }

    public boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }
}
