package com.morescript.tools.geonodes.core;

/**
 * 内嵌属性控件的种类（MVP 子集，对齐旧 RuleGraph 的 WidgetKind 去掉 RAMP/CURVE）。
 */
public enum WidgetKind {
    INT,
    FLOAT,
    FLOAT_SLIDER,
    BOOL,
    COMBO,
    COLOR,
    TEXT,
    /** 色带（色标列表）编辑器：props[propKey] = List&lt;ColorFunc.RampStop&gt;；由编辑器渲染渐变条+色标。 */
    RAMP
}
