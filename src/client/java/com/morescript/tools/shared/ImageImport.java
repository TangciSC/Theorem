package com.morescript.tools.shared;

import com.morescript.ide.MoreScriptIDE;
import com.mojang.blaze3d.platform.NativeImage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 图片导入器(PNG): 扫描 config/morescript/assets/textures/ 目录,
 * 解码 PNG 并按"区域平均亮度 > 阈值"映射为二值画布。
 *
 * 与画布解耦: 通过 CanvasSink 回调填充, 便于 MimicBrush 之外复用;
 * 未来扩展其他格式(SVG 等)只需扩展 load() 分派。
 */
public final class ImageImport {

    /** 画布目标(正方形)最大边长。 */
    public static final int MAX_SIZE = 4096;
    /** 画布目标最小边长。 */
    public static final int MIN_SIZE = 16;

    /** 画布回调: 由调用方把填充结果写入自己的画布。 */
    public interface CanvasSink {
        /** 画布尺寸变化(正方形, 调用方重建网格, 左上对齐保留原内容)。 */
        void resize(int size);

        /** 填充单个格子。 */
        void setCell(int x, int y, boolean filled);

        /** 标记画布已修改(触发重采样/自动缩放)。 */
        void markDirty();
    }

    private ImageImport() {}

    /** 扫描 config/morescript/assets/textures/ 目录的 PNG 文件(按名称排序)。 */
    public static List<String> listImages() {
        Path dir = Path.of("config", "morescript", "assets", "textures");
        List<String> found = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            for (var p : stream) {
                String name = p.getFileName().toString().toLowerCase();
                if (name.endsWith(".png")) {
                    found.add(p.getFileName().toString());
                }
            }
        } catch (Exception ignored) {
        }
        found.sort(String::compareToIgnoreCase);
        return found;
    }

    /**
     * 解码 PNG 文件。失败返回 null 并在 IDE 输出面板报告。
     */
    public static NativeImage load(String fileName) {
        try {
            Path path = Path.of("config", "morescript", "assets", "textures", fileName);
            try (var in = Files.newInputStream(path)) {
                return NativeImage.read(in);
            }
        } catch (Exception e) {
            MoreScriptIDE.addOutput("[MimicBrush] 图片加载失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 把已解码图片按比例映射为二值画布(左上对齐, 保持宽高比):
     * 画布边长 = max(imgW, imgH) × ratio; 每格取覆盖源区域的平均亮度,
     * 大于 threshold 视为填充(invert 时反转: 低于阈值视为填充)。
     */
    public static void fill(NativeImage img, float ratio, int threshold, boolean invert, CanvasSink sink) {
        int imgW = img.getWidth();
        int imgH = img.getHeight();
        if (imgW <= 0 || imgH <= 0) return;
        int target = Math.max(MIN_SIZE, Math.min(MAX_SIZE, (int) Math.round(Math.max(imgW, imgH) * ratio)));
        sink.resize(target);
        for (int y = 0; y < target; y++) {
            int y0 = (int) Math.floor(y / ratio);
            int y1 = (int) Math.ceil((y + 1) / ratio);
            if (y1 <= y0) y1 = y0 + 1;
            if (y0 >= imgH) continue;
            if (y1 > imgH) y1 = imgH;
            for (int x = 0; x < target; x++) {
                int x0 = (int) Math.floor(x / ratio);
                int x1 = (int) Math.ceil((x + 1) / ratio);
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
                if (n > 0) {
                    boolean filled = sum / n > threshold;
                    sink.setCell(x, y, invert ? !filled : filled);
                }
            }
        }
        sink.markDirty();
    }
}
