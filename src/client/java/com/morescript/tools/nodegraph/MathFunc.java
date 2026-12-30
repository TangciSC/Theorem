package com.morescript.tools.nodegraph;

/**
 * 运算类节点纯数学函数(参考 Blender node_shader_math.cc / node_shader_map_range.cc)。
 * 全部 double 精度; safe divide 与 Blender math::safe_divide 语义一致。
 */
public final class MathFunc {

    private MathFunc() {}

    // ==================== Map Range ====================

    public static double mapRange(double value, double fromMin, double fromMax,
                                  double toMin, double toMax, double steps,
                                  String interpolation, boolean clamp) {
        double factor = safeDiv(value - fromMin, fromMax - fromMin);
        double result;
        switch (interpolation) {
            case "stepped" -> {
                double stepped = safeDiv(Math.floor(factor * (steps + 1.0)), steps);
                result = toMin + stepped * (toMax - toMin);
            }
            case "smoothstep" -> {
                double t = clamp01(factor);
                result = t * t * (3.0 - 2.0 * t);
            }
            case "smootherstep" -> {
                double t = clamp01(factor);
                result = t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
            }
            default -> result = toMin + factor * (toMax - toMin);
        }
        if (clamp && !"smoothstep".equals(interpolation) && !"smootherstep".equals(interpolation)) {
            result = clampRange(result, toMin, toMax);
        }
        return result;
    }

    public static double[] mapRange(double[] value, double[] fromMin, double[] fromMax,
                                    double[] toMin, double[] toMax, double[] steps,
                                    String interpolation, boolean clamp) {
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            out[i] = mapRange(value[i], fromMin[i], fromMax[i], toMin[i], toMax[i],
                steps[i], interpolation, clamp);
        }
        return out;
    }

    private static double clampRange(double value, double a, double b) {
        return a > b ? clamp(value, b, a) : clamp(value, a, b);
    }

    // ==================== Math ====================

    public static boolean mathUnary(String op) {
        return switch (op) {
            case "sqrt", "inverse_sqrt", "absolute", "exponent", "sign", "round", "floor",
                 "ceil", "trunc", "fraction", "sine", "cosine", "tangent", "arcsine",
                 "arccosine", "arctangent", "sinh", "cosh", "tanh", "radians", "degrees" -> true;
            default -> false;
        };
    }

    public static boolean mathBinary(String op) {
        return switch (op) {
            case "add", "subtract", "multiply", "divide", "power", "logarithm", "minimum",
                 "maximum", "less_than", "greater_than", "modulo", "arctan2", "snap",
                 "pingpong", "floored_modulo" -> true;
            default -> false;
        };
    }

    public static boolean mathTernary(String op) {
        return !mathUnary(op) && !mathBinary(op);
    }

    public static double math(String op, double a, double b, double c) {
        double r;
        switch (op) {
            case "add" -> r = a + b;
            case "subtract" -> r = a - b;
            case "multiply" -> r = a * b;
            case "divide" -> r = safeDiv(a, b);
            case "multiply_add" -> r = a * b + c;
            case "power" -> r = Math.pow(a, b);
            case "logarithm" -> r = safeDiv(Math.log(a), Math.log(b));
            case "sqrt" -> r = Math.sqrt(a);
            case "inverse_sqrt" -> r = safeDiv(1.0, Math.sqrt(a));
            case "absolute" -> r = Math.abs(a);
            case "exponent" -> r = Math.exp(a);
            case "minimum" -> r = Math.min(a, b);
            case "maximum" -> r = Math.max(a, b);
            case "less_than" -> r = a < b ? 1.0 : 0.0;
            case "greater_than" -> r = a > b ? 1.0 : 0.0;
            case "sign" -> r = Math.signum(a);
            case "compare" -> r = Math.abs(a - b) <= c ? 1.0 : 0.0;
            case "smooth_min" -> {
                double k = c;
                double h = Math.max(0.0, k - Math.abs(a - b));
                r = safeDiv(h * h * h * k, 6.0);
                r = Math.min(a, b) - r;
            }
            case "smooth_max" -> r = -smoothMin(-a, -b, c);
            case "round" -> r = Math.floor(a + 0.5);
            case "floor" -> r = Math.floor(a);
            case "ceil" -> r = Math.ceil(a);
            case "trunc" -> r = a < 0 ? Math.ceil(a) : Math.floor(a);
            case "fraction" -> r = a - Math.floor(a);
            case "modulo" -> r = b == 0.0 ? 0.0 : a % b;
            case "floored_modulo" -> {
                double m = a - Math.floor(safeDiv(a, b)) * b;
                r = b == 0.0 ? 0.0 : m;
            }
            case "wrap" -> {
                double range = b - c;
                r = range == 0.0 ? c : a - range * Math.floor(safeDiv(a - c, range));
            }
            case "snap" -> r = b == 0.0 ? 0.0 : Math.floor(safeDiv(a, b)) * b;
            case "pingpong" -> {
                if (b == 0.0) { r = 0.0; break; }
                double f = safeDiv(a - b, b * 2.0);
                r = Math.abs((f - Math.floor(f)) * b * 2.0 - b);
            }
            case "sine" -> r = Math.sin(a);
            case "cosine" -> r = Math.cos(a);
            case "tangent" -> r = Math.tan(a);
            case "arcsine" -> r = Math.asin(clamp(a, -1.0, 1.0));
            case "arccosine" -> r = Math.acos(clamp(a, -1.0, 1.0));
            case "arctangent" -> r = Math.atan(a);
            case "arctan2" -> r = Math.atan2(a, b);
            case "sinh" -> r = Math.sinh(a);
            case "cosh" -> r = Math.cosh(a);
            case "tanh" -> r = Math.tanh(a);
            case "radians" -> r = Math.toRadians(a);
            case "degrees" -> r = Math.toDegrees(a);
            default -> r = 0.0;
        }
        return Double.isNaN(r) || Double.isInfinite(r) ? 0.0 : r;
    }

    private static double smoothMin(double a, double b, double k) {
        double h = Math.max(0.0, k - Math.abs(a - b));
        return Math.min(a, b) - safeDiv(h * h * h * k, 6.0);
    }

    // ==================== Mix scalar ====================

    public static double mixScalar(double fac, double a, double b, String blend, boolean clampResult) {
        double r = ColorFunc.mixColor(fac, new double[]{ a, a, a }, new double[]{ b, b, b },
            blendMode(blend))[0];
        return clampResult ? clamp01(r) : r;
    }

    public static int blendMode(String blend) {
        return switch (blend) {
            case "add" -> ColorFunc.ADD;
            case "multiply" -> ColorFunc.MULT;
            case "subtract" -> ColorFunc.SUB;
            case "screen" -> ColorFunc.SCREEN;
            case "divide" -> ColorFunc.DIV;
            case "difference" -> ColorFunc.DIFF;
            case "darken" -> ColorFunc.DARK;
            case "lighten" -> ColorFunc.LIGHT;
            case "overlay" -> ColorFunc.OVERLAY;
            case "dodge" -> ColorFunc.DODGE;
            case "burn" -> ColorFunc.BURN;
            case "hue" -> ColorFunc.HUE;
            case "saturation" -> ColorFunc.SAT;
            case "value" -> ColorFunc.VAL;
            case "color" -> ColorFunc.COLOR;
            case "soft_light" -> ColorFunc.SOFT;
            case "linear_light" -> ColorFunc.LINEAR;
            case "exclusion" -> ColorFunc.EXCLUSION;
            default -> ColorFunc.BLEND;
        };
    }

    // ==================== utils ====================

    private static double safeDiv(double a, double b) {
        return b == 0.0 ? 0.0 : a / b;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static double clamp01(double v) {
        return clamp(v, 0.0, 1.0);
    }
}
