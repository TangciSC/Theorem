package com.morescript.tools.geonodes.core;

/**
 * 节点类型 id 常量（跨包共享，避免各处硬编码字符串）。
 */
public final class GeoNodeTypeIds {

    /** 体素化到世界（输出节点，OUTPUT 选项；实现见 ui/GeoVoxelCoordinator）。 */
    public static final String VOXELIZE_WORLD = "voxelize_world";

    private GeoNodeTypeIds() {}
}
