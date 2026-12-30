package com.morescript.grayscale;

import com.mojang.blaze3d.platform.NativeImage;

import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;

/**
 * 通用灰度图:来源无关(节点图求值/图片导入/程序生成)的灰度数据契约,
 * 消费端无关(高度图/画布/纹理)均可接入。
 *
 * 值域统一为 0.0(黑) ~ 1.0(白),行主序存储;越界访问返回 0(图外 = 黑)。
 * 不可变:构造时防御性拷贝。
 */
public final class GrayscaleImage {

    /** 图片导入目标边长范围(与 ImageImport 一致)。 */
    public static final int MIN_SIZE = 16;
    public static final int MAX_SIZE = 4096;

    private final int width;
    private final int height;
    private final float[] values;

    /**
     * @param values 行主序,长度必须 = width × height,值应为 0-1(不强制校验值域)
     */
    public GrayscaleImage(int width, int height, float[] values) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("grayscale size must be positive: " + width + "x" + height);
        }
        if (values == null || values.length != width * height) {
            throw new IllegalArgumentException("grayscale values length " + (values == null ? "null" : values.length)
                + " != " + width + "x" + height);
        }
        this.width = width;
        this.height = height;
        this.values = values.clone();
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** 越界访问返回 0(图外 = 黑,热循环安全,不抛异常)。 */
    public float get(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) return 0f;
        return values[y * width + x];
    }

    /** 内部数组只读视图(消费端并行切分用,勿修改)。 */
    public float[] values() {
        return values;
    }

    // ==================== 变换 ====================

    /** 双线性缩放到目标尺寸(高度图/体素尺寸对齐用)。 */
    public GrayscaleImage resized(int w, int h) {
        if (w <= 0 || h <= 0) {
            throw new IllegalArgumentException("target size must be positive: " + w + "x" + h);
        }
        if (w == width && h == height) return this;
        float[] out = new float[w * h];
        float xScale = (width > 1 && w > 1) ? (float) (width - 1) / (w - 1) : 0f;
        float yScale = (height > 1 && h > 1) ? (float) (height - 1) / (h - 1) : 0f;
        for (int y = 0; y < h; y++) {
            float sy = (height > 1 && h > 1) ? y * yScale : 0f;
            int y0 = (int) sy;
            int y1 = Math.min(y0 + 1, height - 1);
            float fy = sy - y0;
            int rowOut = y * w;
            int row0 = y0 * width;
            int row1 = y1 * width;
            for (int x = 0; x < w; x++) {
                float sx = (width > 1 && w > 1) ? x * xScale : 0f;
                int x0 = (int) sx;
                int x1 = Math.min(x0 + 1, width - 1);
                float fx = sx - x0;
                float v00 = values[row0 + x0];
                float v01 = values[row0 + x1];
                float v10 = values[row1 + x0];
                float v11 = values[row1 + x1];
                float top = v00 + (v01 - v00) * fx;
                float bot = v10 + (v11 - v10) * fx;
                out[rowOut + x] = top + (bot - top) * fy;
            }
        }
        return new GrayscaleImage(w, h, out);
    }

    /** 逐像素映射(对比度/偏移/伽马等),结果 clamp 到 0-1。 */
    public GrayscaleImage map(DoubleUnaryOperator fn) {
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            double v = fn.applyAsDouble(values[i]);
            out[i] = (float) (v < 0 ? 0 : (v > 1 ? 1 : v));
        }
        return new GrayscaleImage(width, height, out);
    }

    /** 线性拉伸到 0-1(min→0,max→1);全零/等值时保持原值。 */
    public GrayscaleImage normalized() {
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (float v : values) {
            if (v < min) min = v;
            if (v > max) max = v;
        }
        float span = max - min;
        if (span < 1e-6f) return this;
        float inv = 1f / span;
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (values[i] - min) * inv;
        }
        return new GrayscaleImage(width, height, out);
    }

    // ==================== 来源工厂(与来源解耦) ====================

    /** 已归一化(0-1)的原始数据。 */
    public static GrayscaleImage fromArray(int w, int h, float[] raw) {
        return new GrayscaleImage(w, h, raw);
    }

    /** 0-255 字节灰度 → 0-1。 */
    public static GrayscaleImage fromByteArray(int w, int h, byte[] gray) {
        float[] out = new float[w * h];
        for (int i = 0; i < out.length; i++) {
            out[i] = (gray[i] & 0xFF) / 255f;
        }
        return new GrayscaleImage(w, h, out);
    }

    /** 程序生成:(x, y) 像素坐标 → 灰度(0-1),结果 clamp。 */
    public static GrayscaleImage fromFunction(int w, int h, DoubleBinaryOperator fn) {
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                double v = fn.applyAsDouble(x, y);
                out[row + x] = (float) (v < 0 ? 0 : (v > 1 ? 1 : v));
            }
        }
        return new GrayscaleImage(w, h, out);
    }

    /**
     * PNG 灰度导入:目标边长 = max(w,h) × scale(范围 16-4096),
     * 每格取覆盖源区域的区域平均亮度(与 ImageImport.fill 同采样与亮度公式)。
     */
    public static GrayscaleImage fromImage(NativeImage img, float scale) {
        if (img == null || scale <= 0f) return null;
        int imgW = img.getWidth();
        int imgH = img.getHeight();
        if (imgW <= 0 || imgH <= 0) return null;
        int target = Math.max(MIN_SIZE, Math.min(MAX_SIZE, (int) Math.round(Math.max(imgW, imgH) * scale)));
        float[] out = new float[target * target];
        for (int y = 0; y < target; y++) {
            int y0 = (int) Math.floor(y / scale);
            int y1 = (int) Math.ceil((y + 1) / scale);
            if (y1 <= y0) y1 = y0 + 1;
            if (y0 >= imgH) continue;
            if (y1 > imgH) y1 = imgH;
            for (int x = 0; x < target; x++) {
                int x0 = (int) Math.floor(x / scale);
                int x1 = (int) Math.ceil((x + 1) / scale);
                if (x1 <= x0) x1 = x0 + 1;
                if (x0 >= imgW) continue;
                if (x1 > imgW) x1 = imgW;
                long sum = 0;
                int n = 0;
                for (int iy = y0; iy < y1; iy++) {
                    for (int ix = x0; ix < x1; ix++) {
                        int argb = img.getPixel(ix, iy);
                        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
                        sum += (r * 299 + g * 587 + b * 114) / 1000;
                        n++;
                    }
                }
                if (n > 0) out[y * target + x] = (float) (sum / n) / 255f;
            }
        }
        return new GrayscaleImage(target, target, out);
    }
}
