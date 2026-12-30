package com.morescript.api.color;

public final class ColorUtil {

    private ColorUtil() {}

    public static int clamp(int lo, int v, int hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    public static int labToRgb(double L, double a, double b) {
        double fy = (L + 16) / 116;
        double fx = a / 500 + fy;
        double fz = fy - b / 200;
        double fx3 = fx * fx * fx;
        double fz3 = fz * fz * fz;
        double x = (fx3 > 0.008856) ? fx3 : (fx - 16.0 / 116) / 7.787;
        double y = (L > 8) ? Math.pow((L + 16) / 116, 3) : L / 903.3;
        double z = (fz3 > 0.008856) ? fz3 : (fz - 16.0 / 116) / 7.787;
        x *= 0.95047;
        z *= 1.08883;
        double r = 3.2406 * x - 1.5372 * y - 0.4986 * z;
        double g = -0.9689 * x + 1.8758 * y + 0.0415 * z;
        double bVal = 0.0557 * x - 0.2040 * y + 1.0570 * z;
        r = (r > 0.0031308) ? 1.055 * Math.pow(r, 1 / 2.4) - 0.055 : 12.92 * r;
        g = (g > 0.0031308) ? 1.055 * Math.pow(g, 1 / 2.4) - 0.055 : 12.92 * g;
        bVal = (bVal > 0.0031308) ? 1.055 * Math.pow(bVal, 1 / 2.4) - 0.055 : 12.92 * bVal;
        int ri = clamp(0, (int) Math.round(r * 255), 255);
        int gi = clamp(0, (int) Math.round(g * 255), 255);
        int bi = clamp(0, (int) Math.round(bVal * 255), 255);
        return (ri << 16) | (gi << 8) | bi;
    }

    public static net.minecraft.world.phys.Vec3 rgbToLab(int rgb) {
        double r = ((rgb >> 16) & 0xFF) / 255.0;
        double g = ((rgb >> 8) & 0xFF) / 255.0;
        double b = (rgb & 0xFF) / 255.0;
        r = (r > 0.04045) ? Math.pow((r + 0.055) / 1.055, 2.4) : r / 12.92;
        g = (g > 0.04045) ? Math.pow((g + 0.055) / 1.055, 2.4) : g / 12.92;
        b = (b > 0.04045) ? Math.pow((b + 0.055) / 1.055, 2.4) : b / 12.92;
        double x = 0.4124564 * r + 0.3575761 * g + 0.1804375 * b;
        double y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b;
        double z = 0.0193339 * r + 0.1191920 * g + 0.9503041 * b;
        x /= 0.95047;
        z /= 1.08883;
        double fx = (x > 0.008856) ? Math.cbrt(x) : 7.787 * x + 16.0 / 116;
        double fy = (y > 0.008856) ? Math.cbrt(y) : 7.787 * y + 16.0 / 116;
        double fz = (z > 0.008856) ? Math.cbrt(z) : 7.787 * z + 16.0 / 116;
        return new net.minecraft.world.phys.Vec3(116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz));
    }

    // ==================== HSL / 彩虹色(渲染热路径) ====================

    /** 时间基色相:周期 = 10000ms / speed。 */
    private static float baseHue(float speed) {
        long periodMs = (long)(10000 / Math.max(0.1f, speed));
        if (periodMs < 1) periodMs = 1;
        return (float)(System.currentTimeMillis() % periodMs) / periodMs;
    }

    /** 带坐标偏移的彩虹色,零分配。 */
    public static void rainbowColorAt(float[] out, double x, double y, double z, boolean dim, float speed) {
        float baseHue = baseHue(speed);
        float off = (float)((x * 0.307 + y * 0.514 + z * 0.179) % 1.0);
        float hue = (baseHue + off) % 1.0f;
        if (hue < 0) hue += 1.0f;
        hslToRgb(out, hue, 1.0f, dim ? 0.25f : 0.5f);
    }

    public static float[] rainbowColorAt(double x, double y, double z, boolean dim, float speed) {
        float[] out = new float[3];
        rainbowColorAt(out, x, y, z, dim, speed);
        return out;
    }

    /** 单色相彩虹色。 */
    public static float[] rainbowColor(float speed, boolean dim) {
        float hue = baseHue(speed);
        float[] out = new float[3];
        hslToRgb(out, hue, 1.0f, dim ? 0.25f : 0.5f);
        return out;
    }

    /** 单通道彩虹色,零分配。 */
    public static float rainbowChannel(float speed, boolean dim, int channel) {
        float hue = baseHue(speed);
        return hslChannel(hue, 1.0f, dim ? 0.25f : 0.5f, channel);
    }

    /** HSL → RGB,零分配。 */
    public static void hslToRgb(float[] out, float h, float s, float l) {
        float c = (1 - Math.abs(2 * l - 1)) * s;
        float x = c * (1 - Math.abs((h * 6) % 2 - 1));
        float m = l - c / 2;
        float r, g, b;
        if      (h < 1f / 6) { r = c; g = x; b = 0; }
        else if (h < 2f / 6) { r = x; g = c; b = 0; }
        else if (h < 3f / 6) { r = 0; g = c; b = x; }
        else if (h < 4f / 6) { r = 0; g = x; b = c; }
        else if (h < 5f / 6) { r = x; g = 0; b = c; }
        else                 { r = c; g = 0; b = x; }
        out[0] = r + m;
        out[1] = g + m;
        out[2] = b + m;
    }

    /** HSL 单通道,零分配。 */
    public static float hslChannel(float h, float s, float l, int channel) {
        float c = (1 - Math.abs(2 * l - 1)) * s;
        float x = c * (1 - Math.abs((h * 6) % 2 - 1));
        float m = l - c / 2;
        float v;
        if      (h < 1f / 6) { v = channel == 0 ? c : channel == 1 ? x : 0; }
        else if (h < 2f / 6) { v = channel == 0 ? x : channel == 1 ? c : 0; }
        else if (h < 3f / 6) { v = channel == 0 ? 0 : channel == 1 ? c : x; }
        else if (h < 4f / 6) { v = channel == 0 ? 0 : channel == 1 ? x : c; }
        else if (h < 5f / 6) { v = channel == 0 ? x : channel == 1 ? 0 : c; }
        else                 { v = channel == 0 ? c : channel == 1 ? 0 : x; }
        return v + m;
    }
}
