package com.morescript.tools.geonodes.core;

/**
 * 端口/值类型（几何节点 socket 类型）。
 * <p>与 {@link AttributeType} 的区别：Socket 类型描述"图里流动的值"，包含 GEOMETRY/STRING/MENU
 * 这些不能作为几何属性存储的类型。
 */
public enum SocketType {
    FLOAT(1, 0xFFA1A1AA),
    INT(1, 0xFF22D3EE),
    BOOL(1, 0xFFF472B6),
    VECTOR(3, 0xFF818CF8),
    COLOR(4, 0xFFFBBF24),
    GEOMETRY(0, 0xFF34D399),
    STRING(0, 0xFF9CA3AF),
    MENU(0, 0xFFFB923C);

    private final int components;
    private final int colorArgb;

    SocketType(int components, int colorArgb) {
        this.components = components;
        this.colorArgb = colorArgb;
    }

    public int components() {
        return components;
    }

    /** 编辑器端口/连线颜色（0xAARRGGBB，纯 Java 常量，UI 层自行转 ImGui 打包格式）。 */
    public int colorArgb() {
        return colorArgb;
    }

    public boolean isNumeric() {
        return this == FLOAT || this == INT;
    }

    public boolean isGeometry() {
        return this == GEOMETRY;
    }
}
