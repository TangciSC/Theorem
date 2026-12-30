package com.morescript.misc.illusion;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;

import com.morescript.tools.shared.BlockColorPalette;
import com.morescript.tools.shared.OklabColor;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 视错觉建筑：把一张图"反投影"到空间里。
 *
 * <h2>原理</h2>
 * <p>给定眼睛位置 E 和一个目标体积（Axiom 选区），把体积在 E 处的**投影轮廓**当成画框；
 * 图中每个像素对应一条从 E 出发的射线，方块就落在这条射线上 ——
 * 于是从 E 看过去所有方块正好投影回各自的像素，拼成完整的一张图；换个角度就只是一堆方块。
 *
 * <p>"自由深度"体现在：每个像素沿射线落点的远近可以不同。深度由像素明暗决定
 * （亮 = 靠近），强度可调；0 是平贴的画，1 是起伏很大的立体雕塑。
 *
 * <h2>几何与方块分离</h2>
 * <p>{@link #trace} 只算几何（落在哪一格、对应哪个像素），不碰世界也不碰方块类型，
 * 因此可以脱离游戏离线验证；{@link #build} 再把它落成方块。
 */
public final class IllusionBuilder {

    /**
     * 参数。
     */
    public record Params(double eyeX, double eyeY, double eyeZ,
                         double dirX, double dirY, double dirZ,
                         int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                         int blocksPerPixel, boolean colorMode, float depthStrength) {
    }

    /** 一个落点：世界格子 + 对应像素 + 该像素的 sRGB。 */
    public record Cell(int x, int y, int z, int pixelX, int pixelY, int rgb) {
    }

    /** 几何结果（带相机框架，便于离线核对）。 */
    public record Trace(List<Cell> cells, int skipped,
                        double vx, double vy, double vz,
                        double rx, double ry, double rz,
                        double ux, double uy, double uz,
                        double uMin, double uMax, double vMin, double vMax,
                        int nx, int ny, int bpp) {
    }

    /** 生成结果。 */
    public record Result(ChunkedBlockRegion region, int pixels, int skipped) {
    }

    /** 判断某格是否空气（离线测试可传"全空"）。 */
    public interface AirQuery {
        boolean isAir(int x, int y, int z);
    }

    private IllusionBuilder() {}

    // ==================================================================
    // 几何
    // ==================================================================

    /**
     * 计算每个像素的落点格（纯几何，不访问世界）。
     *
     * @throws IllegalArgumentException 消息是 i18n 键
     */
    public static Trace trace(BufferedImage image, Params p) {
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        int bpp = Math.max(1, p.blocksPerPixel());

        double ex = p.eyeX();
        double ey = p.eyeY();
        double ez = p.eyeZ();
        double cx = (p.minX() + p.maxX() + 1) / 2.0;
        double cy = (p.minY() + p.maxY() + 1) / 2.0;
        double cz = (p.minZ() + p.maxZ() + 1) / 2.0;

        // 视线优先用玩家摄像机的朝向；没给（0,0,0）才退回"朝体积中心看"。
        double vx = p.dirX();
        double vy = p.dirY();
        double vz = p.dirZ();
        double vlen = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (vlen > 1e-6) {
            vx /= vlen;
            vy /= vlen;
            vz /= vlen;
        } else {
            vx = cx - ex;
            vy = cy - ey;
            vz = cz - ez;
            vlen = Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (vlen < 1e-6) throw new IllegalArgumentException("misc.illusion.err.eye_inside");
            vx /= vlen;
            vy /= vlen;
            vz /= vlen;
        }

        // right = view × worldUp，up = right × view
        double rx = vy * 0 - vz * 1;
        double ry = vz * 0 - vx * 0;
        double rz = vx * 1 - vy * 0;
        double rlen = Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (rlen < 1e-6) {
            rx = 1;
            ry = 0;
            rz = 0;
            rlen = 1;
        }
        rx /= rlen;
        ry /= rlen;
        rz /= rlen;
        double ux = ry * vz - rz * vy;
        double uy = rz * vx - rx * vz;
        double uz = rx * vy - ry * vx;

        double uMin = Double.MAX_VALUE;
        double uMax = -Double.MAX_VALUE;
        double vMin = Double.MAX_VALUE;
        double vMax = -Double.MAX_VALUE;
        boolean any = false;
        for (int i = 0; i < 8; i++) {
            double x = ((i & 1) == 0 ? p.minX() : p.maxX() + 1);
            double y = ((i & 2) == 0 ? p.minY() : p.maxY() + 1);
            double z = ((i & 4) == 0 ? p.minZ() : p.maxZ() + 1);
            double dx = x - ex;
            double dy = y - ey;
            double dz = z - ez;
            double depth = dx * vx + dy * vy + dz * vz;
            if (depth <= 1e-3) continue;
            any = true;
            double u = (dx * rx + dy * ry + dz * rz) / depth;
            double v = (dx * ux + dy * uy + dz * uz) / depth;
            uMin = Math.min(uMin, u);
            uMax = Math.max(uMax, u);
            vMin = Math.min(vMin, v);
            vMax = Math.max(vMax, v);
        }
        if (!any || uMax <= uMin || vMax <= vMin) {
            throw new IllegalArgumentException("misc.illusion.err.eye_inside");
        }

        // 分辨率上限：一个方块在距离 t 处约占 1/t 弧度，所以体积能容纳的列数 ≈ 角宽 × 距离。
        // 超过这个数量的列，方块在投影上会互相重叠 —— 所以先把 bpp 抬到"每格至少 1 个方块"。
        double midDepth = Math.sqrt((cx - ex) * (cx - ex) + (cy - ey) * (cy - ey) + (cz - ez) * (cz - ez));
        // 只用到物理容量的 75%：让方块在投影上略小于像素，留出重叠余量，
        // 否则相邻方块会互相压边（文献里"元素要显著小于像素投影尺寸"的那条）。
        int maxNx = Math.max(1, (int) Math.floor((uMax - uMin) * midDepth * 0.75));
        int maxNy = Math.max(1, (int) Math.floor((vMax - vMin) * midDepth * 0.75));
        bpp = Math.max(bpp, Math.max((imgW + maxNx - 1) / maxNx, (imgH + maxNy - 1) / maxNy));
        int nx = Math.max(1, (imgW + bpp - 1) / bpp);
        int ny = Math.max(1, (imgH + bpp - 1) / bpp);

        // 保持图片宽高比：在投影范围内 letterbox
        double aspect = (double) nx / ny;
        double frameW = uMax - uMin;
        double frameH = vMax - vMin;
        if (frameW / frameH > aspect) {
            double w = frameH * aspect;
            double mid = (uMin + uMax) / 2;
            uMin = mid - w / 2;
            uMax = mid + w / 2;
        } else {
            double h = frameW / aspect;
            double mid = (vMin + vMax) / 2;
            vMin = mid - h / 2;
            vMax = mid + h / 2;
        }

        List<Cell> cells = new ArrayList<>();
        int skipped = 0;
        for (int j = 0; j < ny; j++) {
            for (int i = 0; i < nx; i++) {
                int px = Math.min(imgW - 1, (int) ((i + 0.5) * bpp));
                int py = Math.min(imgH - 1, (int) ((j + 0.5) * bpp));
                int argb = image.getRGB(px, py);
                if (((argb >>> 24) & 0xFF) < 128) {
                    skipped++;
                    continue;
                }
                int rgb = argb & 0xFFFFFF;

                double u = uMin + (i + 0.5) * (uMax - uMin) / nx;
                double v = vMax - (j + 0.5) * (vMax - vMin) / ny;

                double dx = vx + rx * u + ux * v;
                double dy = vy + ry * u + uy * v;
                double dz = vz + rz * u + uz * v;
                double dlen = Math.sqrt(dx * dx + dy * dy + dz * dz);
                dx /= dlen;
                dy /= dlen;
                dz /= dlen;

                double tEnter = 0.5;
                double tExit = Double.MAX_VALUE;
                double[] o = {ex, ey, ez};
                double[] d = {dx, dy, dz};
                double[] lo = {p.minX(), p.minY(), p.minZ()};
                double[] hi = {p.maxX() + 1.0, p.maxY() + 1.0, p.maxZ() + 1.0};
                boolean hit = true;
                for (int a = 0; a < 3; a++) {
                    if (Math.abs(d[a]) < 1e-9) {
                        if (o[a] < lo[a] || o[a] > hi[a]) {
                            hit = false;
                            break;
                        }
                        continue;
                    }
                    double t1 = (lo[a] - o[a]) / d[a];
                    double t2 = (hi[a] - o[a]) / d[a];
                    tEnter = Math.max(tEnter, Math.min(t1, t2));
                    tExit = Math.min(tExit, Math.max(t1, t2));
                }
                if (!hit || tExit <= tEnter) {
                    skipped++;
                    continue;
                }

                double lum = luminance(rgb);
                double frac = 0.5 - (lum - 0.5) * p.depthStrength();
                if (frac < 0.05) frac = 0.05;
                if (frac > 0.95) frac = 0.95;
                double t = tEnter + (tExit - tEnter) * frac;

                // 取**中心最接近射线**的那一格（round 而不是 floor）：
                // 方块中心在 n+0.5，floor 会让中心最多偏 0.5 格，投影上大约就是半个像素的抖动。
                int bx = (int) Math.round(ex + dx * t - 0.5);
                int by = (int) Math.round(ey + dy * t - 0.5);
                int bz = (int) Math.round(ez + dz * t - 0.5);
                if (bx < p.minX() || bx > p.maxX() || by < p.minY() || by > p.maxY()
                        || bz < p.minZ() || bz > p.maxZ()) {
                    skipped++;
                    continue;
                }
                // 方块颜色取它**覆盖区域的平均色**，而不是中心那一个像素。
                // 方块是 1×1×1 的体积，在投影上必然覆盖不止一个像素；
                // 取中心色会让画面出现"每个方块各说各话"的噪点，取平均才和眼睛看到的一致。
                int avg = averageCoverage(image, p, ex, ey, ez, vx, vy, vz, rx, ry, rz, ux, uy, uz,
                        uMin, uMax, vMin, vMax, bx, by, bz, rgb);
                cells.add(new Cell(bx, by, bz, px, py, avg));
            }
        }
        return new Trace(List.copyOf(cells), skipped, vx, vy, vz, rx, ry, rz, ux, uy, uz,
                uMin, uMax, vMin, vMax, nx, ny, bpp);
    }

    /** 取方块在屏幕上覆盖区域的平均色。 */
    private static int averageCoverage(BufferedImage img, Params p,
                                       double ex, double ey, double ez,
                                       double vx, double vy, double vz,
                                       double rx, double ry, double rz,
                                       double ux, double uy, double uz,
                                       double uMin, double uMax, double vMin, double vMax,
                                       int bx, int by, int bz, int fallback) {
        int w = img.getWidth();
        int h = img.getHeight();
        double minU = Double.MAX_VALUE, maxU = -Double.MAX_VALUE;
        double minV = Double.MAX_VALUE, maxV = -Double.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            double x = bx + ((i & 1) == 0 ? 0 : 1);
            double y = by + ((i & 2) == 0 ? 0 : 1);
            double z = bz + ((i & 4) == 0 ? 0 : 1);
            double dx = x - ex;
            double dy = y - ey;
            double dz = z - ez;
            double depth = dx * vx + dy * vy + dz * vz;
            if (depth <= 1e-3) return fallback;
            double u = (dx * rx + dy * ry + dz * rz) / depth;
            double v = (dx * ux + dy * uy + dz * uz) / depth;
            minU = Math.min(minU, u);
            maxU = Math.max(maxU, u);
            minV = Math.min(minV, v);
            maxV = Math.max(maxV, v);
        }
        int px0 = (int) Math.floor((minU - uMin) / (uMax - uMin) * w);
        int px1 = (int) Math.ceil((maxU - uMin) / (uMax - uMin) * w);
        int py0 = (int) Math.floor((vMax - maxV) / (vMax - vMin) * h);
        int py1 = (int) Math.ceil((vMax - minV) / (vMax - vMin) * h);
        px0 = Math.max(0, px0);
        py0 = Math.max(0, py0);
        px1 = Math.min(w - 1, px1);
        py1 = Math.min(h - 1, py1);
        if (px1 < px0 || py1 < py0) return fallback;
        long r = 0;
        long g = 0;
        long b = 0;
        int n = 0;
        for (int y = py0; y <= py1; y++) {
            for (int x = px0; x <= px1; x++) {
                int c = img.getRGB(x, y);
                if (((c >>> 24) & 0xFF) < 128) continue;
                r += (c >> 16) & 0xFF;
                g += (c >> 8) & 0xFF;
                b += c & 0xFF;
                n++;
            }
        }
        if (n == 0) return fallback;
        int rr = (int) (r / n);
        int gg = (int) (g / n);
        int bb = (int) (b / n);
        return (rr << 16) | (gg << 8) | bb;
    }

    // ==================================================================
    // 落方块
    // ==================================================================

    public static Result build(Level level, BufferedImage image, Params p) {
        return build(image, p, (x, y, z) -> level.getBlockState(new BlockPos(x, y, z)).isAir());
    }

    public static Result build(BufferedImage image, Params p, AirQuery air) {
        Trace trace = trace(image, p);
        BlockColorPalette palette = p.colorMode() ? BlockColorPalette.get(true, true, false) : null;
        BlockState light = stateOf("white_concrete", Blocks.STONE.defaultBlockState());
        BlockState dark = stateOf("black_concrete", Blocks.STONE.defaultBlockState());

        ChunkedBlockRegion region = new ChunkedBlockRegion();
        int placed = 0;
        int skipped = trace.skipped();
        for (Cell c : trace.cells()) {
            if (!air.isAir(c.x(), c.y(), c.z())) {
                skipped++;
                continue;
            }
            BlockState state;
            if (palette != null) {
                state = palette.nearest(OklabColor.fromRgb(c.rgb())).state;
            } else {
                state = luminance(c.rgb()) < 0.5 ? dark : light;
            }
            region.addBlock(c.x(), c.y(), c.z(), state);
            placed++;
        }
        return new Result(region, placed, skipped);
    }

    /** 按注册名取方块（版本间字段名会变，走注册表最稳）。 */
    private static BlockState stateOf(String path, BlockState fallback) {
        var block = BuiltInRegistries.BLOCK.getValue(Identifier.fromNamespaceAndPath("minecraft", path));
        return block == null ? fallback : block.defaultBlockState();
    }

    private static double luminance(int rgb) {
        double r = ((rgb >> 16) & 0xFF) / 255.0;
        double g = ((rgb >> 8) & 0xFF) / 255.0;
        double b = (rgb & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }
}
