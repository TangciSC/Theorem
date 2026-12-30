package com.morescript.tools.geonodes.core;

/**
 * 字段求值助手（单值广播 + 字段求值 + 长度校验）。
 * <p>节点实现只用本类，不直接强转数组，避免手写重复的类型处理。
 */
public final class FieldEvaluator {

    private FieldEvaluator() {}

    /** 求值/广播为 float[size]。支持 VECTOR 字段逐元素取平均（Blender 隐式转换）。 */
    public static float[] evalFloat(SocketValue v, FieldContext ctx) {
        if (v == null) return new float[ctx.size()];
        if (v.isField()) {
            Field f = v.asField();
            Object out = f.evaluate(ctx);
            if (f.type() == SocketType.VECTOR) {
                if (!(out instanceof float[] vec) || vec.length != ctx.size() * 3) {
                    throw new IllegalStateException("VECTOR 字段求值结果非法: " + describe(out, ctx.size() * 3));
                }
                float[] avg = new float[ctx.size()];
                for (int i = 0; i < avg.length; i++) {
                    avg[i] = (vec[i * 3] + vec[i * 3 + 1] + vec[i * 3 + 2]) / 3f;
                }
                return avg;
            }
            if (f.type() == SocketType.COLOR) {
                if (!(out instanceof float[] col) || col.length != ctx.size() * 4) {
                    throw new IllegalStateException("COLOR 字段求值结果非法: " + describe(out, ctx.size() * 4));
                }
                // Color→Float：Blender 隐式转换按 Rec.709 亮度
                float[] gray = new float[ctx.size()];
                for (int i = 0; i < gray.length; i++) {
                    gray[i] = 0.2126f * col[i * 4] + 0.7152f * col[i * 4 + 1] + 0.0722f * col[i * 4 + 2];
                }
                return gray;
            }
            if (!(out instanceof float[] arr) || arr.length != ctx.size()) {
                throw new IllegalStateException("FLOAT 字段求值结果非法: " + describe(out, ctx.size()));
            }
            return arr;
        }
        float value = v.asFloat();
        float[] out = new float[ctx.size()];
        java.util.Arrays.fill(out, value);
        return out;
    }

    /** 求值/广播为 float[3*size]。FLOAT 字段按标量广播（Blender 隐式转换：数值→矢量）。 */
    public static float[] evalVec3(SocketValue v, FieldContext ctx) {
        if (v == null) return new float[ctx.size() * 3];
        if (v.isField()) {
            Field f = v.asField();
            if (f.type() == SocketType.FLOAT) {
                float[] scal = evalFloat(v, ctx);
                float[] vec = new float[ctx.size() * 3];
                for (int i = 0; i < scal.length; i++) {
                    vec[i * 3] = scal[i];
                    vec[i * 3 + 1] = scal[i];
                    vec[i * 3 + 2] = scal[i];
                }
                return vec;
            }
            if (f.type() == SocketType.COLOR) {
                Object out = f.evaluate(ctx);
                if (!(out instanceof float[] col) || col.length != ctx.size() * 4) {
                    throw new IllegalStateException("COLOR 字段求值结果非法: " + describe(out, ctx.size() * 4));
                }
                // Color→Vector：取 RGB 三分量（Blender 隐式转换；截图示例 颜色渐变.颜色 → 缩放）
                float[] vec = new float[ctx.size() * 3];
                for (int i = 0; i < ctx.size(); i++) {
                    vec[i * 3] = col[i * 4];
                    vec[i * 3 + 1] = col[i * 4 + 1];
                    vec[i * 3 + 2] = col[i * 4 + 2];
                }
                return vec;
            }
            Object out = f.evaluate(ctx);
            if (!(out instanceof float[] arr) || arr.length != ctx.size() * 3) {
                throw new IllegalStateException("VECTOR 字段求值结果非法: " + describe(out, ctx.size() * 3));
            }
            return arr;
        }
        float[] value = v.asVec3();
        float[] out = new float[ctx.size() * 3];
        for (int i = 0; i < ctx.size(); i++) {
            out[i * 3] = value[0];
            out[i * 3 + 1] = value[1];
            out[i * 3 + 2] = value[2];
        }
        return out;
    }

    /** 求值/广播为 int[size]。FLOAT/COLOR 字段按截断/亮度隐式转换。 */
    public static int[] evalInt(SocketValue v, FieldContext ctx) {
        if (v == null) return new int[ctx.size()];
        if (v.isField()) {
            Field f = v.asField();
            if (f.type() != SocketType.INT) {
                float[] fl = evalFloat(v, ctx);
                int[] iv = new int[ctx.size()];
                for (int i = 0; i < iv.length; i++) iv[i] = (int) fl[i];
                return iv;
            }
            Object out = f.evaluate(ctx);
            if (!(out instanceof int[] arr) || arr.length != ctx.size()) {
                throw new IllegalStateException("INT 字段求值结果非法: " + describe(out, ctx.size()));
            }
            return arr;
        }
        int value = v.asInt();
        int[] out = new int[ctx.size()];
        java.util.Arrays.fill(out, value);
        return out;
    }

    /** 求值/广播为 boolean[size]。FLOAT/COLOR 字段按非零隐式转换。 */
    public static boolean[] evalBool(SocketValue v, FieldContext ctx) {
        if (v == null) return new boolean[ctx.size()];
        if (v.isField()) {
            Field f = v.asField();
            if (f.type() == SocketType.FLOAT || f.type() == SocketType.COLOR) {
                float[] fl = evalFloat(v, ctx);
                boolean[] bv = new boolean[ctx.size()];
                for (int i = 0; i < bv.length; i++) bv[i] = fl[i] != 0f;
                return bv;
            }
            Object out = f.evaluate(ctx);
            if (!(out instanceof boolean[] arr) || arr.length != ctx.size()) {
                throw new IllegalStateException("BOOL 字段求值结果非法: " + describe(out, ctx.size()));
            }
            return arr;
        }
        boolean value = v.asBool();
        boolean[] out = new boolean[ctx.size()];
        java.util.Arrays.fill(out, value);
        return out;
    }

    /** 求值/广播为 float[4*size]。FLOAT 字段按灰度广播、VECTOR 字段取 XYZ+Alpha=1。 */
    public static float[] evalColor(SocketValue v, FieldContext ctx) {
        if (v == null) return new float[ctx.size() * 4];
        if (v.isField()) {
            Field f = v.asField();
            if (f.type() == SocketType.FLOAT) {
                float[] scal = evalFloat(v, ctx);
                float[] col = new float[ctx.size() * 4];
                for (int i = 0; i < scal.length; i++) {
                    col[i * 4] = scal[i];
                    col[i * 4 + 1] = scal[i];
                    col[i * 4 + 2] = scal[i];
                    col[i * 4 + 3] = 1f;
                }
                return col;
            }
            if (f.type() == SocketType.VECTOR) {
                // Vector→Color（Blender 隐式转换）：XYZ → RGB，Alpha = 1
                float[] vec = evalVec3(v, ctx);
                float[] col = new float[ctx.size() * 4];
                for (int i = 0; i < ctx.size(); i++) {
                    col[i * 4] = vec[i * 3];
                    col[i * 4 + 1] = vec[i * 3 + 1];
                    col[i * 4 + 2] = vec[i * 3 + 2];
                    col[i * 4 + 3] = 1f;
                }
                return col;
            }
            Object out = f.evaluate(ctx);
            if (!(out instanceof float[] arr) || arr.length != ctx.size() * 4) {
                throw new IllegalStateException("COLOR 字段求值结果非法: " + describe(out, ctx.size() * 4));
            }
            return arr;
        }
        float[] value = v.asColor();
        float[] out = new float[ctx.size() * 4];
        for (int i = 0; i < ctx.size(); i++) {
            System.arraycopy(value, 0, out, i * 4, 4);
        }
        return out;
    }

    /** 常数字段：size 个相同 float。 */
    public static Field constantFloat(final float value) {
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext ctx) {
                float[] out = new float[ctx.size()];
                java.util.Arrays.fill(out, value);
                return out;
            }
        };
    }

    /** 常数字段：size 个相同 vec3（返回 float[3*size]）。 */
    public static Field constantVec3(final float[] value) {
        final float x = value[0], y = value[1], z = value[2];
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.VECTOR;
            }

            @Override
            public Object evaluate(FieldContext ctx) {
                float[] out = new float[ctx.size() * 3];
                for (int i = 0; i < ctx.size(); i++) {
                    out[i * 3] = x;
                    out[i * 3 + 1] = y;
                    out[i * 3 + 2] = z;
                }
                return out;
            }
        };
    }

    private static String describe(Object out, int expected) {
        if (out == null) return "null (expected length " + expected + ")";
        if (out instanceof float[] f) return "float[" + f.length + "] (expected " + expected + ")";
        if (out instanceof int[] i) return "int[" + i.length + "] (expected " + expected + ")";
        if (out instanceof boolean[] b) return "boolean[" + b.length + "] (expected " + expected + ")";
        return out.getClass().getSimpleName();
    }
}
