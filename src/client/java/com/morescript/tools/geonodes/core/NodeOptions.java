package com.morescript.tools.geonodes.core;

/**
 * 节点能力标志（编辑器与求值器共用，避免按类型字符串硬编码特判）。
 */
public enum NodeOptions {
    /** 生成器：无几何输入、产生几何（图元节点）。 */
    GENERATOR,
    /** 几何处理器：消费并产出几何。 */
    GEOMETRY_PROCESSOR,
    /** 输出/终点节点（预览器），其几何输入即图输出。 */
    OUTPUT,
    /** 可输出字段（数学/输入类节点），实现"单值/字段"双态。 */
    FIELD_CAPABLE,
    /** 编辑器可为该节点显示几何统计/预览。 */
    PREVIEWABLE
}
