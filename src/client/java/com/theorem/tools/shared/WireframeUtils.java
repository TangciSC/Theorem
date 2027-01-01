package com.theorem.tools.shared;

import com.github.quickhull3d.Point3d;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.moulberry.axiom.core_rendering.AxiomDrawBuffer;
import com.moulberry.axiom.core_rendering.AxiomRenderPipelines;
import com.moulberry.axiom.core_rendering.AxiomRenderer;
import com.moulberry.axiom.render.AxiomVertexData;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.utils.RenderHelper;
import com.theorem.ui.AxiomRenderCompat;
import org.joml.Matrix4f;

import java.util.*;

/**
 * 工具线框（粗线）渲染。
 *
 * <p><b>性能模型（P0 优化）</b>：Axiom 6.x 的 {@code AxiomVertexData.upload()} <b>每次都会
 * new 一个 {@code AxiomDrawBuffer} 并在 GL 侧 createBuffer</b>（并非跨帧复用，见反编译
 * {@code AxiomVertexData}/{@code AxiomDrawBuffer} 字节码），所以旧实现"每帧 clear+update+upload"
 * 等于每帧重建 GPU 缓冲；同时每条边展开成 12 顶点（crossLines 时 24），大网格（导入模型、
 * 多形状、长线条、装配节点）顶点可达数十万甚至上百万，卡顿随顶点数线性放大。
 *
 * <p>本类的做法：
 * <ol>
 *   <li>线框几何只构建一次，按「顶点内容 + 边集内容 + 线宽 + 是否十字线」哈希缓存；
 *       网格/参数不变时每帧只重画已有的 {@code AxiomDrawBuffer}，不再重发顶点、不再建缓冲。</li>
 *   <li>几何按<b>世界坐标</b>缓存，每帧只把模型视图矩阵（{@code ctx.poseStack} 初始矩阵 ×
 *       T(−相机)}）push 给 Axiom 后重画 —— 与 Axiom 自带 {@code RenderableLine}、
 *       本项目 {@code MimicWorldCanvas} 的已验证路径一致（shader 侧
 *       {@code gl_Position = ProjMat * ModelViewMat * Position}）。</li>
 *   <li>彩虹模式颜色逐帧变化（逐边或全局），几何无法跨帧复用，保持旧的每帧重建行为。</li>
 * </ol>
 *
 * <p>线程模型：Axiom 的 {@code AxiomVertexData} 只能在渲染线程使用，故缓存为 ThreadLocal；
 * 缓存条目有上限（条数 + 顶点总量），超出时关闭最久未用的条目释放 GL 缓冲。
 */
public final class WireframeUtils {

    /** 单条边展开后的顶点数：双面四边形 = 2 个三角形 = 12 个顶点（与旧实现逐字一致）。 */
    private static final int VERTS_PER_EDGE = 12;
    /** 几何缓存条目上限。 */
    private static final int MAX_CACHED_MESHES = 64;
    /** 几何缓存顶点总量上限（POSITION_COLOR 为 16 B/顶点，约 64 MB 顶点数据）。 */
    private static final long MAX_CACHED_VERTICES = 4_000_000L;
    /**
     * 单个 GL 缓冲的边数上限。MC 的 BufferBuilder 顶点上限是 16,777,215；
     * 每条边展开成 12 顶点（crossLines 为 24），故 1M 边 = 12M 顶点仍安全。
     * 超过则分块上传/分块绘制——百万顶点模型的线框就是这样避免 BufferBuilder 溢出的。
     */
    private static final int MAX_EDGES_PER_CHUNK = 1_000_000;

    /** 单块边数上限：crossLines 时每条边 24 顶点，需减半。 */
    private static int maxEdgesPerChunk(boolean crossLines) {
        return crossLines ? 600_000 : MAX_EDGES_PER_CHUNK;
    }

    public static long encodeEdge(int a, int b) {
        return a < b ? ((long) a << 32) | (b & 0xFFFFFFFFL) : ((long) b << 32) | (a & 0xFFFFFFFFL);
    }

    public static Set<Long> extractEdges(int[][] faces, Set<Long> diagonals) {
        Set<Long> edges = new HashSet<>();
        for (int[] face : faces) {
            for (int k = 0; k < face.length; k++) {
                int a = face[k], b = face[(k + 1) % face.length];
                long key = encodeEdge(a, b);
                if (diagonals == null || !diagonals.contains(key)) {
                    edges.add(key);
                }
            }
        }
        return edges;
    }

    public static void renderEdges(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges, float r, float g, float b) {
        renderEdges(ctx, verts, edges, r, g, b, r, g, b, 0.35f);
    }

    public static void renderEdges(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        float or, float og, float ob, float tr, float tg, float tb, float ta) {
        renderThickEdges(ctx, verts, edges, or, og, ob, tr, tg, tb, ta, 2.0f);
    }

    public static void renderThickEdges(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        float or, float og, float ob, float tr, float tg, float tb, float ta, float thickness) {
        renderThickEdges(ctx, verts, edges, or, og, ob, tr, tg, tb, ta, thickness,
            com.theorem.ide.TheoremConfig.isWireframeCrossLines(),
            com.theorem.ide.TheoremConfig.isWireframeRainbow(),
            com.theorem.ide.TheoremConfig.isRainbowPerEdge(),
            com.theorem.ide.TheoremConfig.getRainbowSpeed());
    }

    public static void renderThickEdges(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        float or, float og, float ob, float tr, float tg, float tb, float ta, float thickness,
        boolean crossLines, boolean rainbow, boolean rainbowPerEdge, float rainbowSpeed) {

        if (verts == null || verts.length == 0 || edges == null || edges.isEmpty()) return;

        if (rainbow) {
            // 彩虹颜色逐帧变化（逐边或全局），几何无法跨帧复用：保持旧的每帧重建行为。
            renderRainbowThickEdges(ctx, verts, edges, thickness, crossLines, rainbowPerEdge, rainbowSpeed, ta);
            return;
        }

        long key = geometryKey(verts, edges, thickness, crossLines);
        renderWithKey(ctx, verts, edges, thickness, crossLines, tr, tg, tb, ta, key);
    }

    /**
     * 调用方自带缓存 key 的版本（大模型专用）：避免每帧遍历百万顶点做内容哈希。
     * 调用方必须保证 key 在「顶点/边/线宽/十字线」任一变化时变化。
     */
    public static void renderThickEdgesWithKey(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        float tr, float tg, float tb, float ta, float thickness, boolean crossLines,
        boolean rainbow, boolean rainbowPerEdge, float rainbowSpeed, long key) {
        if (verts == null || verts.length == 0 || edges == null || edges.isEmpty()) return;
        if (rainbow) {
            renderRainbowThickEdges(ctx, verts, edges, thickness, crossLines, rainbowPerEdge, rainbowSpeed, ta);
            return;
        }
        renderWithKey(ctx, verts, edges, thickness, crossLines, tr, tg, tb, ta, key);
    }

    private static void renderWithKey(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        float thickness, boolean crossLines, float tr, float tg, float tb, float ta, long key) {
        // 即使调用方给了 key，几何相关的参数也必须参与缓存 key（线宽/十字线会改几何）
        long effectiveKey = mix(mix(key, Float.floatToIntBits(thickness)), crossLines ? 1L : 0L);
        MeshCache cache = MESH_CACHE.get();
        CachedMesh mesh = cache.get(effectiveKey);
        if (mesh == null) {
            mesh = buildCachedMesh(verts, edges, thickness, crossLines);
            if (mesh == null) return;
            cache.put(effectiveKey, mesh);
        }
        for (AxiomDrawBuffer buffer : mesh.buffers) {
            drawBuffer(ctx, buffer, false, tr, tg, tb, ta);
        }
    }

    /**
     * 动态边线渲染（布料等每帧移动的高频网格）：用 Axiom 的 LINES 管线，每条边只写
     * 2 个顶点（POSITION_COLOR_NORMAL_LINE_WIDTH），无几何哈希/粗线带展开/每帧分配边集合。
     * 调用方传入已固化的 long[] 边数组（见 ClothScene.getRenderEdgeKeys）。
     */
    public static void renderDynamicEdges(AxiomWorldRenderContext ctx, Point3d[] verts, long[] edges,
                                          float r, float g, float b, float alpha, float lineWidth) {
        if (verts == null || verts.length == 0 || edges == null || edges.length == 0) return;
        int colR = Math.max(0, Math.min(255, Math.round(r * 255f)));
        int colG = Math.max(0, Math.min(255, Math.round(g * 255f)));
        int colB = Math.max(0, Math.min(255, Math.round(b * 255f)));
        int argb = 0xFF000000 | (colR << 16) | (colG << 8) | colB;
        float width = Math.max(1.0f, lineWidth);
        Matrix4f modelView = modelViewMatrix(ctx);
        RenderHelper.pushModelViewMatrix(modelView);
        try {
            AxiomRenderer.setLineWidthLegacy(width);
            AxiomRenderer.setShaderColour(r, g, b, alpha);
            AxiomRenderCompat.draw(AxiomRenderCompat.SLOT_CLOTH_LINES,
                AxiomRenderPipelines.LINES_WITHOUT_WRITE_DEPTH, PrimitiveTopology.LINES,
                DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH, buf -> {
                    int count = edges.length;
                    for (int ei = 0; ei < count; ei++) {
                        long key = edges[ei];
                        int ia = (int) (key >>> 32);
                        int ib = (int) (key & 0xFFFFFFFFL);
                        if (ia < 0 || ib < 0 || ia >= verts.length || ib >= verts.length) continue;
                        Point3d pa = verts[ia];
                        Point3d pb = verts[ib];
                        double dx = pb.x - pa.x, dy = pb.y - pa.y, dz = pb.z - pa.z;
                        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (len < 1.0e-9) continue;
                        float nx = (float) (dx / len), ny = (float) (dy / len), nz = (float) (dz / len);
                        buf.addVertex((float) pa.x, (float) pa.y, (float) pa.z).setColor(argb)
                            .setNormal(nx, ny, nz).setLineWidth(width);
                        buf.addVertex((float) pb.x, (float) pb.y, (float) pb.z).setColor(argb)
                            .setNormal(nx, ny, nz).setLineWidth(width);
                    }
                });
            if (alpha > 0.0f) {
                AxiomRenderer.setShaderColour(r, g, b, alpha * 0.3f);
                AxiomRenderCompat.drawAgain(AxiomRenderCompat.SLOT_CLOTH_LINES,
                    AxiomRenderPipelines.LINES_IGNORE_DEPTH);
            }
        } finally {
            AxiomRenderer.setShaderColour(1f, 1f, 1f, 1f);
            RenderHelper.popModelViewStack();
        }
    }

    // ---------------------------------------------------------------- 几何构建

    /** 构建一份世界坐标的线框几何并上传成可复用的 GL 缓冲。 */
    private static CachedMesh buildCachedMesh(Point3d[] verts, Set<Long> edges, float thickness, boolean crossLines) {
        List<Long> all = new ArrayList<>(edges);
        List<AxiomVertexData> datas = new ArrayList<>();
        List<AxiomDrawBuffer> buffers = new ArrayList<>();
        long vertexCount = 0;
        try {
            for (int from = 0; from < all.size(); from += MAX_EDGES_PER_CHUNK) {
                int to = Math.min(all.size(), from + MAX_EDGES_PER_CHUNK);
                Set<Long> chunk = new HashSet<>(all.subList(from, to));
                AxiomVertexData data = new AxiomVertexData();
                datas.add(data);
                data.update(PrimitiveTopology.TRIANGLES, DefaultVertexFormat.POSITION_COLOR,
                    buf -> emitEdges(buf, verts, chunk, thickness, crossLines, false, false, 0f));
                AxiomDrawBuffer buffer = data.upload();
                if (buffer == null) {
                    for (AxiomVertexData d : datas) {
                        try { d.close(); } catch (Throwable ignored) { }
                    }
                    return null;
                }
                buffers.add(buffer);
                vertexCount += (long) chunk.size() * VERTS_PER_EDGE * (crossLines ? 2L : 1L);
            }
            return new CachedMesh(datas, buffers, vertexCount);
        } catch (Throwable t) {
            for (AxiomVertexData d : datas) {
                try { d.close(); } catch (Throwable ignored) { }
            }
            throw t;
        }
    }

    /** 彩虹模式：颜色逐帧变化，只能每帧重建（与旧实现一致）。 */
    private static void renderRainbowThickEdges(AxiomWorldRenderContext ctx, Point3d[] verts, Set<Long> edges,
        double thickness, boolean crossLines, boolean rainbowPerEdge, float rainbowSpeed, float ta) {
        List<Long> all = new ArrayList<>(edges);
        for (int from = 0; from < all.size(); from += MAX_EDGES_PER_CHUNK) {
            int to = Math.min(all.size(), from + MAX_EDGES_PER_CHUNK);
            Set<Long> chunk = new HashSet<>(all.subList(from, to));
            AxiomVertexData data = new AxiomVertexData();
            try {
                data.update(PrimitiveTopology.TRIANGLES, DefaultVertexFormat.POSITION_COLOR,
                    buf -> emitEdges(buf, verts, chunk, thickness, crossLines, true, rainbowPerEdge, rainbowSpeed));
                AxiomDrawBuffer buffer = data.upload();
                if (buffer != null) drawBuffer(ctx, buffer, true, 1f, 1f, 1f, ta);
            } finally {
                try { data.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 把边集展开成双面四边形顶点（世界坐标）。
     *
     * <p>顶点写入顺序、颜色与偏移计算与旧实现逐字相同，保证默认外观不变。
     */
    private static void emitEdges(VertexConsumer buf, Point3d[] verts, Set<Long> edges,
        double thickness, boolean crossLines, boolean rainbow, boolean rainbowPerEdge, float rainbowSpeed) {

        float half = (float) thickness * 0.03f;

        float[] rainbowBuf = new float[3];
        float globalEr = 1f, globalEg = 1f, globalEb = 1f;
        if (rainbow && !rainbowPerEdge) {
            com.theorem.ide.TheoremConfig.rainbowColorAt(rainbowBuf, 0, 0, 0, false, rainbowSpeed);
            globalEr = rainbowBuf[0]; globalEg = rainbowBuf[1]; globalEb = rainbowBuf[2];
        }

        for (long edge : edges) {
            int a = (int) (edge >>> 32);
            int b = (int) (edge & 0xFFFFFFFFL);
            Point3d p1 = verts[a];
            Point3d p2 = verts[b];

            double dx = p2.x - p1.x, dy = p2.y - p1.y, dz = p2.z - p1.z;
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1e-6) continue;
            dx /= len; dy /= len; dz /= len;

            double cmx = (p1.x + p2.x) * -0.5;
            double cmy = (p1.y + p2.y) * -0.5;
            double cmz = (p1.z + p2.z) * -0.5;
            double cmlen = Math.sqrt(cmx * cmx + cmy * cmy + cmz * cmz);
            if (cmlen > 1e-6) { cmx /= cmlen; cmy /= cmlen; cmz /= cmlen; }

            double px = cmy * dz - cmz * dy;
            double py = cmz * dx - cmx * dz;
            double pz = cmx * dy - cmy * dx;
            double plen = Math.sqrt(px * px + py * py + pz * pz);
            if (plen < 0.05) {
                if (Math.abs(dy) < 0.99) { px = -dz; py = 0; pz = dx; }
                else                    { px = dy; py = -dx; pz = 0; }
                plen = Math.sqrt(px * px + py * py + pz * pz);
            }
            if (plen < 1e-6) continue;
            px = px / plen * half;
            py = py / plen * half;
            pz = pz / plen * half;

            float er, eg, eb;
            if (rainbow && rainbowPerEdge) {
                double mx = (p1.x + p2.x) * 0.5;
                double my = (p1.y + p2.y) * 0.5;
                double mz = (p1.z + p2.z) * 0.5;
                com.theorem.ide.TheoremConfig.rainbowColorAt(rainbowBuf, mx, my, mz, false, rainbowSpeed);
                er = rainbowBuf[0]; eg = rainbowBuf[1]; eb = rainbowBuf[2];
            } else if (rainbow) {
                er = globalEr; eg = globalEg; eb = globalEb;
            } else {
                er = 1f; eg = 1f; eb = 1f;
            }

            emitQuad(buf, p1, p2, px, py, pz, er, eg, eb);

            if (crossLines) {
                double cx = dy * pz - dz * py;
                double cy = dz * px - dx * pz;
                double cz = dx * py - dy * px;
                emitQuad(buf, p1, p2, cx, cy, cz, er, eg, eb);
            }
        }
    }

    private static void emitQuad(VertexConsumer buf, Point3d p1, Point3d p2,
            double ox, double oy, double oz, float r, float g, float b) {
        float v0x = (float)(p1.x + ox), v0y = (float)(p1.y + oy), v0z = (float)(p1.z + oz);
        float v1x = (float)(p1.x - ox), v1y = (float)(p1.y - oy), v1z = (float)(p1.z - oz);
        float v2x = (float)(p2.x + ox), v2y = (float)(p2.y + oy), v2z = (float)(p2.z + oz);
        float v3x = (float)(p2.x - ox), v3y = (float)(p2.y - oy), v3z = (float)(p2.z - oz);

        int cr = (int)(r*255), cg = (int)(g*255), cb = (int)(b*255), ca = 255;

        buf.addVertex(v0x, v0y, v0z).setColor(cr, cg, cb, ca);
        buf.addVertex(v1x, v1y, v1z).setColor(cr, cg, cb, ca);
        buf.addVertex(v2x, v2y, v2z).setColor(cr, cg, cb, ca);
        buf.addVertex(v2x, v2y, v2z).setColor(cr, cg, cb, ca);
        buf.addVertex(v1x, v1y, v1z).setColor(cr, cg, cb, ca);
        buf.addVertex(v3x, v3y, v3z).setColor(cr, cg, cb, ca);

        buf.addVertex(v0x, v0y, v0z).setColor(cr, cg, cb, ca);
        buf.addVertex(v2x, v2y, v2z).setColor(cr, cg, cb, ca);
        buf.addVertex(v1x, v1y, v1z).setColor(cr, cg, cb, ca);
        buf.addVertex(v2x, v2y, v2z).setColor(cr, cg, cb, ca);
        buf.addVertex(v3x, v3y, v3z).setColor(cr, cg, cb, ca);
        buf.addVertex(v1x, v1y, v1z).setColor(cr, cg, cb, ca);
    }

    // ---------------------------------------------------------------- 绘制

    /**
     * 用给定缓冲重画一遍：先画受深度的实体层，再用忽略深度的管线叠加半透明层。
     *
     * <p>几何是世界坐标，故每帧把模型视图矩阵 push 给 Axiom（shader 侧
     * {@code ProjMat * ModelViewMat * Position}），与 Axiom 自带 RenderableLine 同款。
     */
    private static void drawBuffer(AxiomWorldRenderContext ctx, AxiomDrawBuffer buffer, boolean rainbow,
            float tr, float tg, float tb, float ta) {
        Matrix4f modelView = modelViewMatrix(ctx);
        RenderHelper.pushModelViewMatrix(modelView);
        try {
            AxiomRenderPipelines.POSITION_COLOR_WITHOUT_WRITE_DEPTH.render(buffer);
            if (rainbow) {
                AxiomRenderer.setShaderColour(1f, 1f, 1f, ta);
            } else {
                AxiomRenderer.setShaderColour(tr, tg, tb, ta);
            }
            AxiomRenderPipelines.POSITION_COLOR_IGNORE_DEPTH.render(buffer);
        } finally {
            RenderHelper.popModelViewStack();
            AxiomRenderer.setShaderColour(1f, 1f, 1f, 1f);
        }
    }

    /** 模型视图矩阵 = ctx.poseStack 初始矩阵（视图旋转）× T(−相机位置)。 */
    private static Matrix4f modelViewMatrix(AxiomWorldRenderContext ctx) {
        PoseStack poseStack = ctx.poseStack();
        poseStack.pushPose();
        poseStack.translate(-ctx.position().x, -ctx.position().y, -ctx.position().z);
        Matrix4f matrix = new Matrix4f(poseStack.last().pose());
        poseStack.popPose();
        return matrix;
    }

    // ---------------------------------------------------------------- 缓存

    /**
     * 几何缓存的 key：顶点内容 + 边集内容 + 线宽 + 是否十字线。
     *
     * <p>用内容哈希而不是对象引用：部分工具（装配节点、磁极预览等）每帧重建数组/集合，
     * 内容不变时仍能命中；同时网格被原地改动时也不会误用旧几何。
     */
    private static long geometryKey(Point3d[] verts, Set<Long> edges, float thickness, boolean crossLines) {
        long h = 0x9E3779B97F4A7C15L;
        h = mix(h, Float.floatToIntBits(thickness));
        h = mix(h, crossLines ? 1L : 0L);
        h = mix(h, verts.length);
        for (Point3d p : verts) {
            h = mix(h, Double.doubleToLongBits(p.x));
            h = mix(h, Double.doubleToLongBits(p.y));
            h = mix(h, Double.doubleToLongBits(p.z));
        }
        // 边集与遍历顺序无关：先逐边混合再求和
        long edgeHash = 0L;
        for (long edge : edges) {
            long z = edge * 0x9E3779B97F4A7C15L;
            z ^= z >>> 30; z *= 0xBF58476D1CE4E5B9L;
            z ^= z >>> 27; z *= 0x94D049BB133111EBL;
            z ^= z >>> 31;
            edgeHash += z;
        }
        h = mix(h, edgeHash);
        h = mix(h, edges.size());
        return h;
    }

    private static long mix(long h, long v) {
        long z = h ^ (v + 0x9E3779B97F4A7C15L);
        z ^= z >>> 30; z *= 0xBF58476D1CE4E5B9L;
        z ^= z >>> 27; z *= 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return z;
    }

    private static final ThreadLocal<MeshCache> MESH_CACHE = ThreadLocal.withInitial(MeshCache::new);
    private static final ThreadLocal<AxiomVertexData> RAINBOW_DATA = ThreadLocal.withInitial(AxiomVertexData::new);

    /** 一份可直接重画的线框几何。 */
    private static final class CachedMesh {
        final List<AxiomVertexData> datas;
        final List<AxiomDrawBuffer> buffers;
        final long vertexCount;

        CachedMesh(List<AxiomVertexData> datas, List<AxiomDrawBuffer> buffers, long vertexCount) {
            this.datas = datas;
            this.buffers = buffers;
            this.vertexCount = vertexCount;
        }

        void close() {
            for (AxiomVertexData data : datas) {
                try { data.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 按最近最少使用淘汰的几何缓存。 */
    private static final class MeshCache {
        private final LinkedHashMap<Long, CachedMesh> entries = new LinkedHashMap<>(16, 0.75f, true);
        private long totalVertices;

        CachedMesh get(long key) {
            return entries.get(key);
        }

        void put(long key, CachedMesh mesh) {
            CachedMesh old = entries.put(key, mesh);
            if (old != null) {
                totalVertices -= old.vertexCount;
                old.close();
            }
            totalVertices += mesh.vertexCount;
            evictIfNeeded();
        }

        /** 超出条数或顶点总量上限时，从最久未用的条目开始释放（刚插入的条目保留）。 */
        private void evictIfNeeded() {
            if (entries.size() <= 1) return;
            Iterator<Map.Entry<Long, CachedMesh>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext() && entries.size() > 1
                    && (entries.size() > MAX_CACHED_MESHES || totalVertices > MAX_CACHED_VERTICES)) {
                Map.Entry<Long, CachedMesh> eldest = iterator.next();
                iterator.remove();
                totalVertices -= eldest.getValue().vertexCount;
                eldest.getValue().close();
            }
        }
    }

    private WireframeUtils() {}
}
