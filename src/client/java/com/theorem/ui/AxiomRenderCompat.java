package com.theorem.ui;

import com.moulberry.axiom.core_rendering.AxiomBufferUsage;
import com.moulberry.axiom.core_rendering.AxiomDrawBuffer;
import com.moulberry.axiom.core_rendering.AxiomRenderPipeline;
import com.moulberry.axiom.render.AxiomVertexData;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import java.util.function.Consumer;

/**
 * Axiom 渲染管线适配（Axiom 5.x → 6.x）。
 *
 * <p><b>为什么要这一层</b>：6.x 改掉了"画一批顶点"的形态。
 * <ul>
 *   <li><b>5.x</b>：{@code AxiomRenderer.renderPipeline(pipeline, fb, builtBuffer, ignoreDepth)} ——
 *       调用方只交出 {@code MeshData}，GL 缓冲生命周期在 Axiom 内部；深度行为由末尾 boolean 决定。</li>
 *   <li><b>6.x</b>：深度行为<b>固化进管线对象</b>；顶点必须先写进 {@code AxiomDrawBuffer} 才能渲染。</li>
 * </ul>
 *
 * <p><b>实际行为（反编译 Axiom 6.1.3/6.1.5 字节码核对）</b>：
 * {@link AxiomVertexData#upload()} 每次都会 {@code new AxiomDrawBuffer(...)}，
 * 而 {@code AxiomDrawBuffer} 的顶点上传会先 close 旧 {@code GpuBuffer} 再
 * {@code RenderSystem.getDevice().createBuffer(...)} 新建 —— 也就是说
 * <b>没有跨帧复用 GL 缓冲</b>。本类按「渲染线程 × 槽位」缓存的只是
 * {@link AxiomVertexData} 对象本身（避免同一帧内不同调用点互相覆盖几何），
 * 每次 {@link #draw} / {@link #drawBuilt} 仍是一次 GL 分配。
 *
 * <p>每帧重建的高频几何（线框等）应改用调用方自己的几何缓存，只在内容变化时
 * update/upload —— 见 {@code WireframeUtils} 的缓存实现；本类只保留给
 * "每次调用都要重建几何"的旧调用点。
 *
 * <p><b>线程模型</b>：{@code AxiomVertexData.upload()} 内部会
 * {@code RenderSystem.assertOnRenderThread()}，故缓存是 ThreadLocal、只在渲染线程取用。
 *
 * <p><b>槽位（slot）</b>：同一渲染帧内不同调用点要各自持有几何（一个对象只存一份），
 * 故按用途取固定槽位；槽位只区分对象，不代表 GL 缓冲跨帧复用。
 */
public final class AxiomRenderCompat {

    /** 槽位：工具线框主体（保留常量编号；WireframeUtils 已改为自带几何缓存，不再使用本槽位）。 */
    public static final int SLOT_WIREFRAME = 0;
    /** 槽位：运行工具（{@code RunTool}）的 gizmo 连线。 */
    public static final int SLOT_RUN_LINES = 1;
    /** 槽位：Mimic 画布的笔刷高亮。 */
    public static final int SLOT_MIMIC_HIGHLIGHT = 2;

    private static final int SLOT_COUNT = 3;

    /**
     * 线框的第二个槽位（当前无调用点，保留常量编号）。
     *
     * <p>注意：同一个 {@code AxiomDrawBuffer} 连续 upload 两次只有最后一份数据有效，
     * 所以"两条管线画同一份几何"应使用已上传的同一缓冲重复渲染（{@link #drawAgain}），
     * 而不是再 upload 一次。
     */
    public static final int SLOT_WIREFRAME_THROUGH = SLOT_COUNT;
    /** 运行工具叠加层（忽略深度）的第二个槽位（{@code RunTool} 使用）。 */
    public static final int SLOT_RUN_LINES_THROUGH = SLOT_COUNT + 1;
    /** 动态布料线框（每帧重建 LINES 几何；与粗线网格缓存互不干扰）。 */
    public static final int SLOT_CLOTH_LINES = SLOT_COUNT + 2;

    private static final int SLOT_TOTAL = SLOT_COUNT + 3;

    private static final ThreadLocal<AxiomVertexData[]> SLOTS =
        ThreadLocal.withInitial(() -> {
            AxiomVertexData[] arr = new AxiomVertexData[SLOT_TOTAL];
            for (int i = 0; i < arr.length; i++) arr[i] = new AxiomVertexData();
            return arr;
        });

    private AxiomRenderCompat() {}

    /**
     * 重建几何并用给定管线绘制。
     *
     * <p>一次调用完成：清空旧几何 → 用 {@code builder} 写新顶点 → 上传 → 绘制。
     * 注意：Axiom 6.1.3/6.1.5 的 upload 每次仍会新建 {@code AxiomDrawBuffer} + GL 缓冲，
     * 不存在跨帧 GL 缓冲复用；每帧重建的高频几何请改用调用方自己的缓存。
     *
     * @param slot     用途槽位，见 {@code SLOT_*}
     * @param pipeline 目标管线；其自身的深度设置即所需行为
     * @param mode     绘制模式
     * @param format   顶点格式（须与管线期望一致）
     * @param builder  顶点写入回调（在 {@code update()} 内同步执行）
     */
    public static void draw(int slot, AxiomRenderPipeline pipeline,
                            com.mojang.renderpearl.api.pipeline.PrimitiveTopology mode, VertexFormat format,
                            Consumer<VertexConsumer> builder) {
        if (pipeline == null || mode == null || format == null || builder == null) return;

        AxiomVertexData data = slotData(slot);
        // 先清空：几何每帧重建，不清会与上一帧内容叠加
        data.clear();
        data.update(mode, format, builder);
        if (data.isEmpty()) return;               // 没有顶点就不提交空绘制
        pipeline.render(data.upload());
    }

    /**
     * 用另一条管线**复用同一份已构建的几何**再画一次。
     *
     * <p>典型场景：线框先画"受深度遮挡"的实体部分，再用忽略深度的管线叠加画一遍。
     * 几何只构建一次，第二次只是换管线渲染 —— 不重新写顶点，也不新建 GL 缓冲。
     *
     * <p>若该槽位还没有几何（{@link #draw} 从未成功执行过），本方法什么也不做。
     */
    public static void drawAgain(int slot, AxiomRenderPipeline pipeline) {
        if (pipeline == null) return;
        AxiomVertexData data = slotData(slot);
        if (data.isEmpty()) return;
        // needsUpload 已在上一次 draw 中消费掉 → upload() 直接返回既有缓冲，不重建
        pipeline.render(data.upload());
    }

    /** 释放本渲染线程的全部几何缓冲（模组卸载/资源重载时调用；平时不必手动）。 */
    public static void releaseAll() {
        for (AxiomVertexData d : SLOTS.get()) {
            d.close();
        }
        for (AxiomDrawBuffer b : DIRECT_BUFFERS.get()) {
            b.close();
        }
    }

    // ---------------------------------------------------------------- 直接提交 MeshData（建筑式调用点用）

    /**
     * 每个槽位缓存一个 {@code AxiomDrawBuffer} 对象。
     *
     * <p>注意：Axiom 6.1.3/6.1.5 的 {@code AxiomDrawBuffer.upload(MeshData)} 会先
     * close 旧 {@code GpuBuffer} 再 {@code createBuffer} 新建（已核对字节码），
     * 所以这里复用的只是 {@code AxiomDrawBuffer} <b>对象本身</b>，
     * <b>不会</b>跨帧复用 GL 缓冲；每次 upload 仍是一次 GL 分配。
     */
    private static final ThreadLocal<AxiomDrawBuffer[]> DIRECT_BUFFERS =
        ThreadLocal.withInitial(() -> new AxiomDrawBuffer[SLOT_TOTAL]);

    /**
     * 提交一份已构建的顶点数据（调用方自建 {@code VertexConsumerProvider} 时用）。
     *
     * <p>与 {@link #draw(int, AxiomRenderPipeline, com.mojang.renderpearl.api.pipeline.PrimitiveTopology, VertexFormat, Consumer)}
     * 的区别：这里顶点已由调用方写好，本方法只负责"装进缓冲 + 绘制"。
     * 缓冲<b>对象</b>按 {@code slot} 复用，但每次 upload 都会 close 旧 GpuBuffer 再 createBuffer
     * （Axiom 6.1.3/6.1.5 行为，不是跨帧复用 GL 缓冲）。
     *
     * <p><b>注意</b>：{@code AxiomDrawBuffer.upload(built)} 会 close 传入的 {@code MeshData}，
     * 因此同一个 {@code MeshData} 只能提交一次。
     *
     * @param slot     用途槽位，见 {@code SLOT_*}
     * @param pipeline 目标管线
     * @param built    已构建的顶点数据
     */
    public static void drawBuilt(int slot, AxiomRenderPipeline pipeline, MeshData built) {
        if (pipeline == null || built == null) return;
        int idx = (slot < 0 || slot >= SLOT_TOTAL) ? 0 : slot;
        AxiomDrawBuffer[] arr = DIRECT_BUFFERS.get();
        AxiomDrawBuffer buf = arr[idx];
        if (buf == null) {
            buf = new AxiomDrawBuffer(AxiomBufferUsage.STATIC_WRITE);
            arr[idx] = buf;
        }
        buf.upload(built);
        pipeline.render(buf);
    }

    private static AxiomVertexData slotData(int slot) {
        int idx = (slot < 0 || slot >= SLOT_TOTAL) ? 0 : slot;
        return SLOTS.get()[idx];
    }
}
