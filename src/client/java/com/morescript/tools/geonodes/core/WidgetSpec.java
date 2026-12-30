package com.morescript.tools.geonodes.core;

/**
 * 控件描述（不可变）。所有显示文本都是 i18n 键，不存显示文本。
 *
 * @param kind          控件种类
 * @param propKey       存取 {@link GeoNode#props} 的键；端口内嵌控件的 propKey == 端口 id
 * @param labelKey      i18n 标签键；null 表示端口内嵌控件使用端口名
 * @param min           数值下限；COLOR 时复用为 G 分量
 * @param max           数值上限；COLOR 时复用为 B 分量
 * @param defaultValue  默认值：Float/Integer/Boolean/String/float[3]/float[4]；COLOR 时为 R 分量
 * @param format        printf 格式（可空）
 * @param comboValues   COMBO 的持久化值（英文常量，如 "ADD"）
 * @param comboLabelKeys COMBO 的显示键，与 comboValues 等长
 * @param visibleProp   条件显隐：props[visibleProp] 等于 visibleValue 时显示；null 表示总是显示
 * @param visibleValue  条件显隐比较值
 */
public record WidgetSpec(
        WidgetKind kind,
        String propKey,
        String labelKey,
        float min,
        float max,
        Object defaultValue,
        String format,
        String[] comboValues,
        String[] comboLabelKeys,
        String visibleProp,
        Object visibleValue) {

    public WidgetSpec {
        if (propKey == null || propKey.isEmpty()) {
            throw new IllegalArgumentException("WidgetSpec.propKey 不能为空");
        }
    }

    // ------------------------------------------------------------------
    // 工厂
    // ------------------------------------------------------------------

    public static WidgetSpec intWidget(String propKey, String labelKey, int def, int min, int max) {
        return new WidgetSpec(WidgetKind.INT, propKey, labelKey, min, max, def, "%d", null, null, null, null);
    }

    public static WidgetSpec floatWidget(String propKey, String labelKey, float def, float min, float max) {
        return new WidgetSpec(WidgetKind.FLOAT, propKey, labelKey, min, max, def, "%.3f", null, null, null, null);
    }

    public static WidgetSpec floatSlider(String propKey, String labelKey, float def, float min, float max, String format) {
        return new WidgetSpec(WidgetKind.FLOAT_SLIDER, propKey, labelKey, min, max, def,
                format == null ? "%.3f" : format, null, null, null, null);
    }

    public static WidgetSpec boolWidget(String propKey, String labelKey, boolean def) {
        return new WidgetSpec(WidgetKind.BOOL, propKey, labelKey, 0f, 0f, def, null, null, null, null, null);
    }

    public static WidgetSpec combo(String propKey, String labelKey, String def,
                                   String[] values, String[] labelKeys) {
        return new WidgetSpec(WidgetKind.COMBO, propKey, labelKey, 0f, 0f, def, null,
                values, labelKeys, null, null);
    }

    /** COLOR 控件：RGBA 默认值，存为 float[4]；min/max 复用为 G/B 分量的历史做法已废弃。 */
    public static WidgetSpec color(String propKey, String labelKey, float r, float g, float b, float a) {
        return new WidgetSpec(WidgetKind.COLOR, propKey, labelKey, 0f, 0f,
                new float[]{r, g, b, a}, null, null, null, null, null);
    }

    public static WidgetSpec text(String propKey, String labelKey, String def) {
        return new WidgetSpec(WidgetKind.TEXT, propKey, labelKey, 0f, 0f, def, null, null, null, null, null);
    }

    /**
     * 色带控件（Editor 用 RampEditor 渲染）：数据存 props[propKey] = List&lt;ColorFunc.RampStop&gt;。
     * 默认值由节点定义时写入 props（见 NodesSupport.rampWidget）。
     */
    public static WidgetSpec ramp(String propKey, String labelKey) {
        return new WidgetSpec(WidgetKind.RAMP, propKey, labelKey, 0f, 0f, null, null, null, null, null, null);
    }

    public WidgetSpec withVisible(String prop, Object value) {
        return new WidgetSpec(kind, propKey, labelKey, min, max, defaultValue, format,
                comboValues, comboLabelKeys, prop, value);
    }

    public boolean numericKind() {
        return kind == WidgetKind.INT || kind == WidgetKind.FLOAT || kind == WidgetKind.FLOAT_SLIDER;
    }
}
