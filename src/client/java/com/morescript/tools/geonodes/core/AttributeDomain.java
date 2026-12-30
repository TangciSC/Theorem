package com.morescript.tools.geonodes.core;

/**
 * 属性域（Blender AttrDomain 的 MC 本土化子集）。
 * <p>MVP 支持 POINT/EDGE/FACE/CORNER；INSTANCE 为 Phase 3 预留。
 */
public enum AttributeDomain {
    /** 顶点。 */
    POINT,
    /** 边。 */
    EDGE,
    /** 面。 */
    FACE,
    /** 面角（所有面的角按顺序拼接）。 */
    CORNER,
    /** 实例（预留，暂无实现）。 */
    INSTANCE;

    public boolean isImplemented() {
        return this != INSTANCE;
    }
}
