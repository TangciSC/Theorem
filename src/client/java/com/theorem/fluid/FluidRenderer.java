package com.theorem.fluid;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.joml.Vector4fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * 流体屏幕空间渲染器（Minecraft 26.3 renderpearl 自定义管线）。
 *
 * <p>稳定接口：
 * <ul>
 *   <li>{@link #registerPipelines()}：客户端初始化早期调用，注册 7 条可选（optional）
 *       管线，供 {@code ShaderManager} 在资源重载时预编译。</li>
 *   <li>{@link #render(AxiomWorldRenderContext, FluidScene)}：在 Axiom 世界渲染钩子中调用；
 *       只读取 {@link FluidScene#getRenderPacked()} / {@link FluidScene#getSprayPacked()}
 *       当前快照，<b>绝不</b>推进模拟。</li>
 * </ul>
 *
 * <p>渲染流程（不依赖 MRT，因为 renderpearl 要求同一管线所有颜色目标共享同一个
 * BlendFunction）：
 * <ol>
 *   <li><b>P1 粒子深度</b>：从紧凑回读 {@code [x,y,z,foam]} 打包；CPU 做相机后方/近平面/
 *       左右上下视锥平面的保守球体裁剪；顶点格式仅 {@code Position} RGBA32F（16 B/顶点，
 *       每粒子 6 顶点 = 96 B），角点由 VS 用 {@code gl_VertexIndex % 6} 生成，VS 做相机空间
 *       billboard，FS 解析 ray/sphere 求交，输出 {@code 1/frontDistance}
 *       到 RGBA16F，{@link com.mojang.renderpearl.api.pipeline.BlendFunction#MAX} 混合 → 最近表面；</li>
 *   <li><b>P2 粒子厚度</b>：同一几何，输出 {@code (chord, chord*foam)}，加法混合；</li>
 *   <li><b>P3/P4 双边滤波 X/Y</b>：半分辨率（ceil(w/2)×ceil(h/2)）RGBA16F 目标；X 从全分辨率
 *       raw 采样并按两个全分辨率子行分别滤波合并（不漏行），Y 从半分辨率 X + 全分辨率 raw
 *       深度采样；同时平滑深度（1/d）、厚度与泡沫厚度；</li>
 *   <li><b>P4.5 内置池体</b>：POOL 预设自带的石池 box（{@code FluidScene.builtinBoxCount}
 *       个）以真实几何写进主颜色 + 主深度（深度测试+写入，不清屏），随后合成即可正确
 *       遮挡/折射；世界方块仍由原版地形绘制，不重复画；</li>
 *   <li><b>P5 合成</b>：先把主颜色 {@code copyTextureToTexture} 到 RGBA8 离屏 sceneCopy，
 *       再全屏采样 sceneCopy + 主深度 + 半分辨率 blurY（LINEAR），完成折射（带深度校验）、
 *       折射背景上的程序化焦散、Beer-Lambert 吸收/散射、Fresnel 天空反射、Blinn-Phong 高光、
 *       泡沫、边缘软过渡、ACES + sRGB，直接覆盖写回主颜色（不做 alpha 混合）；</li>
 *   <li><b>P6 水花</b>：在 composite 之后以 ADDITIVE 混合画入主颜色（主深度测试、不写深度、
 *       不清屏）。每个飞沫 6 顶点（Position = 相机相对 xyz + size），VS 用相机基生成面向
 *       相机的 quad（尺寸 size*1.8），FS 输出柔和冷白飞沫/水雾（径向衰减 + 小高光），
 *       被世界方块/石池深度遮挡。</li>
 * </ol>
 *
 * <p>坐标/深度约定：所有几何与 UBO 矩阵均为<b>相机相对</b>（ViewProj = Proj * viewRotation，
 * 不含平移），以避免大世界坐标的 float 精度损失；主深度按
 * {@code device.getDeviceInfo().isZZeroToOne()} 处理（GL: ndcZ=depth*2-1，Vulkan: ndcZ=depth）。
 * 主深度经 InvViewProj 反投影重建相机相对世界位置；流体 G-buffer 存 1/前向距离，
 * 合成时用像素射线乘前向距离恢复表面位置。若日后的 MC 版本改变深度/主目标格式约定，
 * 优先检查 UBO 的 {@code FluidParams1.y}（zZeroToOne）与 {@code CameraPos/CamForward} 的相机基。
 *
 * <p>容错：{@link #render} 最外层 catch Throwable；异常日志按 5 s 限频（前两次带堆栈），
 * 连续失败 8 次后退避 20 s；任何着色器/管线编译失败只记录日志并跳过本帧，不会触碰主画面。
 * 非有限粒子在 CPU 打包阶段被跳过，非有限泡沫归零。
 *
 * <p>可调参数（JVM 系统属性，默认值即高质量路径）：
 * <ul>
 *   <li>{@code -Dtheorem.fluid.renderer=off} 完全关闭；</li>
 *   <li>{@code -Dtheorem.fluid.debug=1} 调试视图（水体覆盖 + 厚度/泡沫着色）；</li>
 *   <li>{@code -Dtheorem.fluid.spray=0} 关闭水花/飞沫绘制（默认开启）；</li>
 *   <li>{@code -Dtheorem.fluid.culling=0} 关闭 CPU 粒子视锥裁剪（默认开启，仅用于对比调试）；</li>
 *   <li>{@code -Dtheorem.fluid.radiusFactor=0.92} 球半径 = cellSize * 该值；</li>
 *   <li>{@code -Dtheorem.fluid.foamThreshold=0.5} 泡沫阈值；</li>
 *   <li>{@code -Dtheorem.fluid.refraction=0.14} 折射偏移强度；</li>
 *   <li>{@code -Dtheorem.fluid.exposure=0.95} 色调映射前曝光；</li>
 *   <li>{@code -Dtheorem.fluid.filterRadius=2.0} 双边滤波世界半径 = cellSize * 该值；</li>
 *   <li>{@code -Dtheorem.fluid.depthFalloff=2.5} 双边深度容差 = cellSize * 该值；</li>
 *   <li>{@code -Dtheorem.fluid.absorption=0.80} Beer-Lambert 吸收系数缩放；</li>
 *   <li>{@code -Dtheorem.fluid.scatter=2.0} 内散射强度（ScatterColor.w）；</li>
 *   <li>{@code -Dtheorem.fluid.reflection=0.60} 天空/太阳反射整体强度；</li>
 *   <li>{@code -Dtheorem.fluid.foamBlend=0.55} 泡沫混合强度；</li>
 *   <li>{@code -Dtheorem.fluid.edgeSoftness=0.12} 与主深度交界的软边宽度（方块）；</li>
 *   <li>{@code -Dtheorem.fluid.specular=0.30} Blinn-Phong 高光与反射太阳 glint 强度。</li>
 * </ul>
 *
 * <p>线程约束：仅在客户端渲染线程调用。大对象（目标/缓冲/ByteBuffer）持久复用，仅在
 * 尺寸或最大粒子数增长时重建；每帧只创建一次 encoder 并 submit 一次。
 */
public final class FluidRenderer {
    private FluidRenderer() {
    }

    // ------------------------------------------------------------------ tuning
    private static final boolean ENABLED = !"off".equalsIgnoreCase(prop("theorem.fluid.renderer", "on"));
    private static final boolean DEBUG_VIEW = isOn(prop("theorem.fluid.debug", "0"));
    private static final boolean SPRAY_ENABLED = isOn(prop("theorem.fluid.spray", "1"));
    private static final boolean CULLING = isOn(prop("theorem.fluid.culling", "1"));
    private static final float RADIUS_FACTOR = propFloat("theorem.fluid.radiusFactor", 0.92f, 0.20f, 2.0f);
    private static final float FOAM_THRESHOLD = propFloat("theorem.fluid.foamThreshold", 0.50f, 0.0f, 1.0f);
    private static final float REFRACTION = propFloat("theorem.fluid.refraction", 0.14f, 0.0f, 0.60f);
    private static final float EXPOSURE = propFloat("theorem.fluid.exposure", 0.95f, 0.30f, 2.0f);
    private static final float FILTER_RADIUS = propFloat("theorem.fluid.filterRadius", 2.0f, 0.0f, 4.0f);
    private static final float DEPTH_FALLOFF = propFloat("theorem.fluid.depthFalloff", 2.5f, 0.2f, 10.0f);
    private static final float ABSORPTION_SCALE = propFloat("theorem.fluid.absorption", 0.80f, 0.0f, 4.0f);
    private static final float SCATTER_STRENGTH = propFloat("theorem.fluid.scatter", 2.0f, 0.0f, 8.0f);
    private static final float REFLECTION_STRENGTH = propFloat("theorem.fluid.reflection", 0.60f, 0.0f, 2.0f);
    private static final float FOAM_BLEND = propFloat("theorem.fluid.foamBlend", 0.55f, 0.0f, 1.0f);
    private static final float EDGE_SOFTNESS = propFloat("theorem.fluid.edgeSoftness", 0.12f, 0.001f, 2.0f);
    private static final float SPEC_STRENGTH = propFloat("theorem.fluid.specular", 0.30f, 0.0f, 4.0f);

    // ------------------------------------------------------------- UBO layout
    /** 88 floats = 352 bytes; must match {@code FluidParams} in fluid_common.glsl. */
    private static final int UBO_BYTES = 352;
    private static final int UBO_ALLOC_BYTES = 512;
    private static final int UBO_FLOAT_COUNT = 88;

    private static final int PARTICLE_VERTS = 6;
    /** Single vec4 Position (camera-relative xyz + foam); corners come from gl_VertexIndex. */
    private static final int PARTICLE_VERTEX_BYTES = 16;
    private static final int INITIAL_PARTICLE_CAPACITY = 16384;

    // Water spray / mist droplets: 6 vertices per droplet, Position = cam-rel xyz + radius.
    private static final int SPRAY_VERTS = 6;
    private static final int SPRAY_VERTEX_BYTES = 16;
    private static final int SPRAY_INITIAL_CAPACITY = FluidScene.SPRAY_CAPACITY; // 4096
    private static final float SPRAY_MAX_RADIUS = 4.0f;
    private static final float NEAR_PLANE = 0.05f;

    // Built-in preset basin (POOL stone boxes): 6 faces * 2 triangles per box.
    private static final int BOX_VERTS_PER_BOX = 36;
    /** vec4 Position (camera-relative xyz + AO shade) + vec4 Normal (world xyz). */
    private static final int BOX_VERTEX_BYTES = 32;
    private static final int BOX_INITIAL_CAPACITY = 16;
    private static final float[] BOX_NORMALS = {
        0f, 1f, 0f,     // +Y top
        0f, -1f, 0f,    // -Y bottom
        1f, 0f, 0f,     // +X
        -1f, 0f, 0f,    // -X
        0f, 0f, 1f,     // +Z
        0f, 0f, -1f     // -Z
    };
    /**
     * Corner indices per face (2 triangles). A corner index encodes
     * bit0 = x1, bit1 = y1, bit2 = z1 (0 selects the box min side).
     */
    private static final int[] BOX_FACE_CORNERS = {
        2, 6, 7, 2, 7, 3,   // +Y: (x0,y1,z0) (x0,y1,z1) (x1,y1,z1) / (x1,y1,z0)
        0, 1, 5, 0, 5, 4,   // -Y
        1, 3, 7, 1, 7, 5,   // +X
        4, 6, 2, 4, 2, 0,   // -X
        5, 7, 6, 5, 6, 4,   // +Z
        0, 2, 3, 0, 3, 1    // -Z
    };

    private static final long START_NANOS = System.nanoTime();

    // -------------------------------------------------------------- GPU state
    private static boolean registered;
    private static RenderTarget fluidDepthTarget;
    private static RenderTarget fluidThickTarget;
    private static RenderTarget blurXTarget;
    private static RenderTarget blurYTarget;
    private static RenderTarget sceneCopyTarget;
    private static int targetWidth = -1;
    private static int targetHeight = -1;
    private static int blurWidth = -1;
    private static int blurHeight = -1;

    private static GpuBuffer particleBuffer;
    private static int particleCapacity;
    private static ByteBuffer vertexByteBuffer;
    private static FloatBuffer vertexFloats;
    private static GpuBuffer uboBuffer;
    private static ByteBuffer uboByteBuffer;
    private static FloatBuffer uboFloats;
    private static GpuBuffer boxBuffer;
    private static int boxCapacity;
    private static ByteBuffer boxByteBuffer;
    private static FloatBuffer boxFloats;
    private static GpuBuffer sprayBuffer;
    private static int sprayCapacity;
    private static ByteBuffer sprayByteBuffer;
    private static FloatBuffer sprayFloats;

    // ----------------------------------------------------------- failure state
    private static long lastErrorLogNanos = Long.MIN_VALUE / 2;
    private static long errorBackoffUntilNanos;
    private static int consecutiveFailures;
    private static long pipelineRetryAtNanos;
    private static boolean loggedFirstRender;
    private static boolean loggedMainFormat;
    private static boolean loggedBoxPipelineMissing;
    private static boolean loggedSprayPipelineMissing;
    private static boolean loggedSprayDraw;
    private static int loggedBoxCount = -1;

    // ------------------------------------------------------ reusable scratch
    private static final Matrix4f MAT_VIEW_ROT = new Matrix4f();
    private static final Matrix4f MAT_VIEW_PROJ = new Matrix4f();
    private static final Matrix4f MAT_INV_VIEW_PROJ = new Matrix4f();
    private static final float[] MAT_FLOATS = new float[16];
    private static final Vector3f VEC_RIGHT = new Vector3f();
    private static final Vector3f VEC_UP = new Vector3f();
    private static final Vector3f VEC_FORWARD = new Vector3f();

    private static final Supplier<String> LABEL_DEPTH = () -> "Theorem Fluid Particle Depth";
    private static final Supplier<String> LABEL_THICK = () -> "Theorem Fluid Particle Thickness";
    private static final Supplier<String> LABEL_BLUR_X = () -> "Theorem Fluid Blur X";
    private static final Supplier<String> LABEL_BLUR_Y = () -> "Theorem Fluid Blur Y";
    private static final Supplier<String> LABEL_COMPOSITE = () -> "Theorem Fluid Composite";
    private static final Supplier<String> LABEL_BOX = () -> "Theorem Fluid Preset Boxes";
    private static final Supplier<String> LABEL_SPRAY = () -> "Theorem Fluid Spray";
    private static final Optional<Vector4fc> CLEAR_ZERO = Optional.of(new Vector4f(0f, 0f, 0f, 0f));

    // ================================================================ public API

    /** 客户端初始化早期调用：注册自定义 RenderPipeline（供着色器预编译）。 */
    public static void registerPipelines() {
        if (registered) {
            return;
        }
        registered = true;
        try {
            int count = FluidRenderPipelines.registerAll();
            System.out.println("[Theorem] FluidRenderer registered " + count + "/"
                + FluidRenderPipelines.ALL.size() + " optional pipelines (enabled=" + ENABLED + ")");
        } catch (Throwable t) {
            System.err.println("[Theorem] FluidRenderer pipeline registration failed: " + t);
        }
        try {
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> dispose());
        } catch (Throwable ignored) {
        }
    }

    /** 世界渲染完成后调用：读取 FluidScene 当前粒子回读数据并渲染水体（不推进模拟）。 */
    public static void render(AxiomWorldRenderContext ctx, FluidScene scene) {
        if (!ENABLED || ctx == null || scene == null) {
            return;
        }
        long now = System.nanoTime();
        if (now < errorBackoffUntilNanos) {
            return;
        }
        try {
            renderFrame(ctx, scene, now);
            consecutiveFailures = 0;
        } catch (Throwable t) {
            consecutiveFailures++;
            if (now - lastErrorLogNanos > 5_000_000_000L) {
                lastErrorLogNanos = now;
                System.err.println("[Theorem] FluidRenderer render failed (" + consecutiveFailures
                    + " in a row): " + t);
                if (consecutiveFailures <= 2) {
                    t.printStackTrace();
                }
            }
            if (consecutiveFailures >= 8) {
                consecutiveFailures = 0;
                errorBackoffUntilNanos = now + 20_000_000_000L;
                System.err.println("[Theorem] FluidRenderer backing off for 20 s after repeated failures");
            }
        }
    }

    /** 释放离屏目标与 GPU 缓冲（客户端退出时调用；幂等）。 */
    public static void dispose() {
        try {
            if (fluidDepthTarget != null) {
                fluidDepthTarget.destroyBuffers();
            }
            if (fluidThickTarget != null) {
                fluidThickTarget.destroyBuffers();
            }
            if (blurXTarget != null) {
                blurXTarget.destroyBuffers();
            }
            if (blurYTarget != null) {
                blurYTarget.destroyBuffers();
            }
            if (sceneCopyTarget != null) {
                sceneCopyTarget.destroyBuffers();
            }
        } catch (Throwable ignored) {
        }
        fluidDepthTarget = null;
        fluidThickTarget = null;
        blurXTarget = null;
        blurYTarget = null;
        sceneCopyTarget = null;
        targetWidth = -1;
        targetHeight = -1;
        try {
            if (particleBuffer != null) {
                particleBuffer.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (uboBuffer != null) {
                uboBuffer.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (boxBuffer != null) {
                boxBuffer.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (sprayBuffer != null) {
                sprayBuffer.close();
            }
        } catch (Throwable ignored) {
        }
        particleBuffer = null;
        uboBuffer = null;
        boxBuffer = null;
        sprayBuffer = null;
        particleCapacity = 0;
        boxCapacity = 0;
        sprayCapacity = 0;
        vertexByteBuffer = null;
        vertexFloats = null;
        uboByteBuffer = null;
        uboFloats = null;
        boxByteBuffer = null;
        boxFloats = null;
        sprayByteBuffer = null;
        sprayFloats = null;
        loggedBoxCount = -1;
        loggedSprayDraw = false;
    }

    // ================================================================ frame
    private static void renderFrame(AxiomWorldRenderContext ctx, FluidScene scene, long now) {
        // ---- 1. snapshot validation ----------------------------------------
        if (!scene.hasRenderData()) {
            return;
        }
        int particleCount = scene.getParticleCount();
        float[] renderData = scene.getRenderPacked();
        if (particleCount <= 0 || renderData == null || renderData.length < particleCount * 4) {
            return;
        }
        float cellSize = scene.cellSize;
        if (!(cellSize > 0f) || !Float.isFinite(cellSize)) {
            return;
        }

        // ---- 2. main target ------------------------------------------------
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return;
        }
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main == null || main.getColorTextureView() == null || main.getDepthTextureView() == null) {
            return;
        }
        int width = main.width;
        int height = main.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        if (main.getColorTexture() == null || main.getColorTexture().getFormat() != GpuFormat.RGBA8_UNORM) {
            if (!loggedMainFormat) {
                loggedMainFormat = true;
                System.err.println("[Theorem] FluidRenderer: main colour target is not RGBA8_UNORM ("
                    + (main.getColorTexture() == null ? "null" : main.getColorTexture().getFormat())
                    + "); fluid rendering skipped");
            }
            return;
        }
        GpuDevice device = RenderSystem.tryGetDevice();
        if (device == null) {
            return;
        }

        // ---- 3. compiled pipelines -----------------------------------------
        CompiledRenderPipeline pipeDepth = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.PARTICLE_DEPTH);
        CompiledRenderPipeline pipeThick = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.PARTICLE_THICKNESS);
        CompiledRenderPipeline pipeBlurX = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.BLUR_X);
        CompiledRenderPipeline pipeBlurY = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.BLUR_Y);
        CompiledRenderPipeline pipeComposite = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.COMPOSITE);
        CompiledRenderPipeline pipeBox = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.BOX);
        CompiledRenderPipeline pipeSpray = RenderSystem.getCompiledPipelineNullable(FluidRenderPipelines.SPRAY);
        if (pipeDepth == null || pipeThick == null || pipeBlurX == null || pipeBlurY == null
            || pipeComposite == null) {
            if (now >= pipelineRetryAtNanos) {
                pipelineRetryAtNanos = now + 15_000_000_000L;
                System.err.println("[Theorem] FluidRenderer pipelines unavailable (depth=" + (pipeDepth != null)
                    + ", thickness=" + (pipeThick != null) + ", blurX=" + (pipeBlurX != null)
                    + ", blurY=" + (pipeBlurY != null) + ", composite=" + (pipeComposite != null)
                    + "); check shader compile errors above; retry in 15 s");
            }
            return;
        }
        boolean drawBoxes = pipeBox != null;
        if (!drawBoxes && !loggedBoxPipelineMissing) {
            loggedBoxPipelineMissing = true;
            System.err.println("[Theorem] FluidRenderer box pipeline unavailable; water is rendered without the built-in stone basin");
        }
        boolean drawSpray = SPRAY_ENABLED && pipeSpray != null;
        if (SPRAY_ENABLED && !drawSpray && !loggedSprayPipelineMissing) {
            loggedSprayPipelineMissing = true;
            System.err.println("[Theorem] FluidRenderer spray pipeline unavailable; spray droplets are not drawn");
        }

        // ---- 4. offscreen targets ------------------------------------------
        ensureTargets(width, height);

        // ---- 5. persistent buffers -----------------------------------------
        ensureBuffers(device, particleCount);

        // ---- 6. camera + sky + UBO -----------------------------------------
        float radius = cellSize * RADIUS_FACTOR;
        float filterWorldRadius = cellSize * FILTER_RADIUS;
        float depthFalloff = cellSize * DEPTH_FALLOFF;
        if (!(radius > 1.0e-4f)) {
            return;
        }
        Matrix4fc projection = ctx.projection();
        if (projection == null) {
            return;
        }
        Quaternionf rotation = new Quaternionf(ctx.rotation());
        Vector3f right = VEC_RIGHT.set(1f, 0f, 0f).rotate(rotation);
        Vector3f up = VEC_UP.set(0f, 1f, 0f).rotate(rotation);
        Vector3f forward = VEC_FORWARD.set(0f, 0f, -1f).rotate(rotation);
        rotation.conjugate();
        MAT_VIEW_ROT.rotation(rotation);
        MAT_VIEW_PROJ.set(projection).mul(MAT_VIEW_ROT);
        MAT_INV_VIEW_PROJ.set(MAT_VIEW_PROJ).invert();

        float tanHalfFov = 0.57735026f;
        float m11 = projection.m11();
        if (Float.isFinite(m11) && Math.abs(m11) > 1.0e-5f) {
            tanHalfFov = Math.abs(1.0f / m11);
        }
        double camX = ctx.x();
        double camY = ctx.y();
        double camZ = ctx.z();
        float aspect = (float) width / (float) height;
        float zZeroToOne = device.getDeviceInfo().isZZeroToOne() ? 1f : 0f;
        float time = (now - START_NANOS) * 1.0e-9f;

        // Sky / sun from the extracted level render state (falls back gracefully).
        SkyRenderState sky = null;
        try {
            GameRenderer gr = mc.gameRenderer;
            GameRenderState grs = gr.gameRenderState();
            if (grs != null) {
                LevelRenderState lrs = grs.levelRenderState;
                if (lrs != null) {
                    sky = lrs.skyRenderState;
                }
            }
        } catch (Throwable ignored) {
            sky = null;
        }
        float sunAngle = sky != null && Float.isFinite(sky.sunAngle) ? sky.sunAngle : 0.55f;
        float sinAngle = (float) Math.sin(sunAngle);
        float cosAngle = (float) Math.cos(sunAngle);
        // vanilla sky: RotY(-90 deg) * RotX(sunAngle) * (0,1,0) = (-sin, cos, 0)
        float sunX = -sinAngle;
        float sunY = cosAngle;
        float sunZ = 0f;
        float day = smoothstep(-0.10f, 0.28f, sunY);
        float rain = 1f;
        if (sky != null && Float.isFinite(sky.rainBrightness)) {
            rain = clamp01(sky.rainBrightness);
        }
        float weather = 0.60f + 0.40f * rain;
        float sunIntensity = (0.08f + 2.32f * day) * weather;
        float sunR = 1.0f;
        float sunG = 0.86f;
        float sunB = 0.68f;
        float zenR = lerp(0.005f, 0.022f, day);
        float zenG = lerp(0.011f, 0.070f, day);
        float zenB = lerp(0.030f, 0.205f, day);
        float horR = lerp(0.022f, 0.36f, day);
        float horG = lerp(0.032f, 0.50f, day);
        float horB = lerp(0.060f, 0.68f, day);
        if (sky != null && sky.sunriseAndSunsetColor != null) {
            float sr = sky.sunriseAndSunsetColor.x();
            float sg = sky.sunriseAndSunsetColor.y();
            float sb = sky.sunriseAndSunsetColor.z();
            if (finite(sr) && finite(sg) && finite(sb)
                && sr >= 0f && sg >= 0f && sb >= 0f && sr <= 4f && sg <= 4f && sb <= 4f) {
                float flare = (1f - smoothstep(0f, 0.38f, Math.abs(sunY))) * Math.max(day, 0.25f);
                float k = 0.35f * flare;
                horR = lerp(horR, Math.min(1.5f, sr * 0.9f), k);
                horG = lerp(horG, Math.min(1.5f, sg * 0.9f), k);
                horB = lerp(horB, Math.min(1.5f, sb * 0.9f), k);
                float ks = 0.5f * flare;
                sunR = lerp(sunR, Math.min(1.5f, Math.max(0.2f, sr * 1.2f)), ks);
                sunG = lerp(sunG, Math.min(1.5f, Math.max(0.2f, sg * 1.2f)), ks);
                sunB = lerp(sunB, Math.min(1.5f, Math.max(0.2f, sb * 1.2f)), ks);
            }
        }
        if (sky != null && sky.skyColor != null) {
            float cr = clamp01(sky.skyColor.x());
            float cg = clamp01(sky.skyColor.y());
            float cb = clamp01(sky.skyColor.z());
            if (cr + cg + cb > 0.02f) {
                float k = 0.30f * day;
                horR = lerp(horR, srgbToLinear(cr), k);
                horG = lerp(horG, srgbToLinear(cg), k);
                horB = lerp(horB, srgbToLinear(cb), k);
            }
        }

        packUbo(camX, camY, camZ, time, right, up, forward, aspect, tanHalfFov,
            sunX, sunY, sunZ, sunIntensity, sunR, sunG, sunB,
            zenR, zenG, zenB, day, horR, horG, horB,
            radius, filterWorldRadius, depthFalloff, zZeroToOne, width, height);

        // ---- 7. pack particle vertices (CPU, camera-relative, frustum culled) --
        // Input is the compact render readback [x, y, z, foam] * n. One vertex is
        // just Position RGBA32F (16 B); each particle is emitted as 6 identical
        // vertices and the VS derives the quad corner from gl_VertexIndex % 6.
        FloatBuffer vf = vertexFloats;
        vf.clear();
        float fx = forward.x;
        float fy = forward.y;
        float fz = forward.z;
        float rxAxis = right.x;
        float ryAxis = right.y;
        float rzAxis = right.z;
        float uxAxis = up.x;
        float uyAxis = up.y;
        float uzAxis = up.z;
        // Conservative frustum-plane tests in camera space. A sphere is culled only
        // if it lies completely outside one plane (> radius), so spheres crossing
        // any screen edge are always kept.
        float tanH = tanHalfFov * aspect;
        float invLenH = 1f / (float) Math.sqrt(1f + tanH * tanH);
        float cosH = invLenH;
        float sinH = tanH * invLenH;
        float invLenV = 1f / (float) Math.sqrt(1f + tanHalfFov * tanHalfFov);
        float cosV = invLenV;
        float sinV = tanHalfFov * invLenV;
        double ox = scene.originX;
        double oy = scene.originY;
        double oz = scene.originZ;
        int packedParticles = 0;
        for (int i = 0; i < particleCount; i++) {
            int p = 4 * i;
            float lx = renderData[p];
            float ly = renderData[p + 1];
            float lz = renderData[p + 2];
            float foam = renderData[p + 3];
            if (!finite(lx) || !finite(ly) || !finite(lz)) {
                continue;
            }
            float rx = (float) (ox + lx - camX);
            float ry = (float) (oy + ly - camY);
            float rz = (float) (oz + lz - camZ);
            if (!finite(rx) || !finite(ry) || !finite(rz)) {
                continue;
            }
            if (CULLING) {
                float cx = rx * rxAxis + ry * ryAxis + rz * rzAxis;
                float cy = rx * uxAxis + ry * uyAxis + rz * uzAxis;
                float cz = rx * fx + ry * fy + rz * fz;
                if (cz + radius < NEAR_PLANE) {
                    continue; // fully behind the camera / in front of the near plane
                }
                if (cx * cosH - cz * sinH > radius) {
                    continue; // fully right of the viewport
                }
                if (-cx * cosH - cz * sinH > radius) {
                    continue; // fully left
                }
                if (cy * cosV - cz * sinV > radius) {
                    continue; // fully above
                }
                if (-cy * cosV - cz * sinV > radius) {
                    continue; // fully below
                }
            }
            if (!finite(foam)) {
                foam = 0f;
            }
            foam = clamp01(foam);
            for (int k = 0; k < PARTICLE_VERTS; k++) {
                vf.put(rx).put(ry).put(rz).put(foam);
            }
            packedParticles++;
        }
        int packedFloats = vf.position();
        vf.clear();
        if (packedParticles == 0) {
            return;
        }
        int vertexBytesUsed = packedFloats * Float.BYTES;
        vertexByteBuffer.limit(vertexBytesUsed);
        vertexByteBuffer.position(0);
        int uboFloatsUsed = uboFloats.position();
        uboFloats.clear();
        uboByteBuffer.limit(uboFloatsUsed * Float.BYTES);
        uboByteBuffer.position(0);
        int drawVertexCount = packedParticles * PARTICLE_VERTS;

        // ---- 7b. pack the built-in preset stone basin (camera-relative) -----
        int packedBoxes = 0;
        int boxVertexCount = 0;
        float[] boxes = drawBoxes ? scene.getBoxes() : null;
        if (boxes != null && scene.builtinBoxCount > 0) {
            int candidateBoxes = Math.min(scene.builtinBoxCount, boxes.length / 6);
            if (candidateBoxes > 0) {
                ensureBoxBuffer(device, candidateBoxes);
                FloatBuffer bf = boxFloats;
                bf.clear();
                for (int b = 0; b < candidateBoxes; b++) {
                    // POOL built-in box #0 is the bottom slab; its upward face is
                    // the submerged pool floor and gets the dark wet-stone look.
                    float floorFlag = (b == 0) ? 1.0f : 0.0f;
                    int o = 6 * b;
                    float bx0 = boxes[o];
                    float by0 = boxes[o + 1];
                    float bz0 = boxes[o + 2];
                    float bx1 = boxes[o + 3];
                    float by1 = boxes[o + 4];
                    float bz1 = boxes[o + 5];
                    if (!finite(bx0) || !finite(by0) || !finite(bz0)
                        || !finite(bx1) || !finite(by1) || !finite(bz1)) {
                        continue;
                    }
                    if (!(bx1 > bx0) || !(by1 > by0) || !(bz1 > bz0)) {
                        continue;
                    }
                    float rx0 = (float) (ox + bx0 - camX);
                    float ry0 = (float) (oy + by0 - camY);
                    float rz0 = (float) (oz + bz0 - camZ);
                    float rx1 = (float) (ox + bx1 - camX);
                    float ry1 = (float) (oy + by1 - camY);
                    float rz1 = (float) (oz + bz1 - camZ);
                    if (!finite(rx0) || !finite(ry0) || !finite(rz0)
                        || !finite(rx1) || !finite(ry1) || !finite(rz1)) {
                        continue;
                    }
                    for (int f = 0; f < 6; f++) {
                        float nx = BOX_NORMALS[f * 3];
                        float ny = BOX_NORMALS[f * 3 + 1];
                        float nz = BOX_NORMALS[f * 3 + 2];
                        for (int k = 0; k < 6; k++) {
                            int ci = BOX_FACE_CORNERS[f * 6 + k];
                            float vx = (ci & 1) != 0 ? rx1 : rx0;
                            float vy = (ci & 2) != 0 ? ry1 : ry0;
                            float vz = (ci & 4) != 0 ? rz1 : rz0;
                            // bottom vertices slightly darker: cheap vertical AO
                            float shade = (ci & 2) != 0 ? 1.0f : 0.80f;
                            bf.put(vx).put(vy).put(vz).put(shade).put(nx).put(ny).put(nz).put(floorFlag);
                        }
                    }
                    packedBoxes++;
                }
                int boxFloatsUsed = bf.position();
                bf.clear();
                if (packedBoxes > 0) {
                    boxByteBuffer.limit(boxFloatsUsed * Float.BYTES);
                    boxByteBuffer.position(0);
                    boxVertexCount = packedBoxes * BOX_VERTS_PER_BOX;
                }
            }
        }

        // ---- 7c. pack water spray / mist droplets (camera-relative, culled) ---
        int rawSprayCount = 0;
        int packedSprays = 0;
        int sprayVertexCount = 0;
        int sprayBytesUsed = 0;
        if (drawSpray) {
            int nSpray = Math.min(Math.max(scene.getSprayCount(), 0), FluidScene.SPRAY_CAPACITY);
            float[] sprayData = scene.getSprayPacked();
            rawSprayCount = nSpray;
            if (sprayData != null && nSpray > 0 && sprayData.length >= nSpray * 4) {
                ensureSprayBuffer(device, nSpray);
                FloatBuffer sf = sprayFloats;
                sf.clear();
                for (int i = 0; i < nSpray; i++) {
                    int p = 4 * i;
                    float lx = sprayData[p];
                    float ly = sprayData[p + 1];
                    float lz = sprayData[p + 2];
                    float size = sprayData[p + 3];
                    if (!finite(lx) || !finite(ly) || !finite(lz) || !finite(size)) {
                        continue;
                    }
                    if (!(size > 1.0e-4f)) {
                        continue; // zero / negative radius: nothing to draw
                    }
                    if (size > SPRAY_MAX_RADIUS) {
                        size = SPRAY_MAX_RADIUS; // defensive cap against stray data
                    }
                    float rx = (float) (ox + lx - camX);
                    float ry = (float) (oy + ly - camY);
                    float rz = (float) (oz + lz - camZ);
                    if (!finite(rx) || !finite(ry) || !finite(rz)) {
                        continue;
                    }
                    if (CULLING) {
                        float br = size * 1.8f;
                        float cx = rx * rxAxis + ry * ryAxis + rz * rzAxis;
                        float cy = rx * uxAxis + ry * uyAxis + rz * uzAxis;
                        float cz = rx * fx + ry * fy + rz * fz;
                        if (cz + br < NEAR_PLANE
                            || cx * cosH - cz * sinH > br || -cx * cosH - cz * sinH > br
                            || cy * cosV - cz * sinV > br || -cy * cosV - cz * sinV > br) {
                            continue;
                        }
                    }
                    for (int k = 0; k < SPRAY_VERTS; k++) {
                        sf.put(rx).put(ry).put(rz).put(size);
                    }
                    packedSprays++;
                }
                int sprayFloatsUsed = sf.position();
                sf.clear();
                if (packedSprays > 0) {
                    sprayBytesUsed = sprayFloatsUsed * Float.BYTES;
                    sprayByteBuffer.limit(sprayBytesUsed);
                    sprayByteBuffer.position(0);
                    sprayVertexCount = packedSprays * SPRAY_VERTS;
                }
            }
        }

        // ---- 8. encode all passes on one encoder, submit once ---------------
        GpuSampler linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        CommandEncoder encoder = device.createCommandEncoder();
        boolean submitted = false;
        try {
            encoder.writeToBuffer(uboBuffer.slice(0, UBO_BYTES), uboByteBuffer);
            encoder.writeToBuffer(particleBuffer.slice(0, vertexBytesUsed), vertexByteBuffer);
            if (boxVertexCount > 0) {
                encoder.writeToBuffer(boxBuffer.slice(0, boxVertexCount * BOX_VERTEX_BYTES), boxByteBuffer);
            }
            if (sprayVertexCount > 0) {
                encoder.writeToBuffer(sprayBuffer.slice(0, sprayBytesUsed), sprayByteBuffer);
            }

            try (RenderPass pass = encoder.createRenderPass(LABEL_DEPTH,
                fluidDepthTarget.getColorTextureView(), CLEAR_ZERO)) {
                pass.setPipeline(pipeDepth);
                pass.setUniform("FluidParams", uboBuffer);
                pass.setVertexBuffer(0, particleBuffer.slice(0, vertexBytesUsed));
                pass.draw(drawVertexCount, 1, 0, 0);
            }
            try (RenderPass pass = encoder.createRenderPass(LABEL_THICK,
                fluidThickTarget.getColorTextureView(), CLEAR_ZERO)) {
                pass.setPipeline(pipeThick);
                pass.setUniform("FluidParams", uboBuffer);
                pass.setVertexBuffer(0, particleBuffer.slice(0, vertexBytesUsed));
                pass.draw(drawVertexCount, 1, 0, 0);
            }
            try (RenderPass pass = encoder.createRenderPass(LABEL_BLUR_X,
                blurXTarget.getColorTextureView(), CLEAR_ZERO)) {
                pass.setPipeline(pipeBlurX);
                pass.setUniform("FluidParams", uboBuffer);
                pass.setUniform("FluidThickInput", fluidThickTarget.getColorTextureView(), nearest);
                pass.setUniform("FluidDepth", fluidDepthTarget.getColorTextureView(), nearest);
                pass.draw(3, 1, 0, 0);
            }
            try (RenderPass pass = encoder.createRenderPass(LABEL_BLUR_Y,
                blurYTarget.getColorTextureView(), CLEAR_ZERO)) {
                pass.setPipeline(pipeBlurY);
                pass.setUniform("FluidParams", uboBuffer);
                pass.setUniform("FluidBlurInput", blurXTarget.getColorTextureView(), nearest);
                pass.setUniform("FluidDepth", fluidDepthTarget.getColorTextureView(), nearest);
                pass.draw(3, 1, 0, 0);
            }

            // Built-in preset basin: opaque geometry into the main colour AND
            // depth targets before the scene copy / composite, so the water can
            // be occluded / refracted against real main depth.
            if (boxVertexCount > 0) {
                int boxBytesUsed = boxVertexCount * BOX_VERTEX_BYTES;
                try (RenderPass pass = encoder.createRenderPass(LABEL_BOX,
                    main.getColorTextureView(), Optional.empty(),
                    main.getDepthTextureView(), OptionalDouble.empty())) {
                    pass.setPipeline(pipeBox);
                    pass.setUniform("FluidParams", uboBuffer);
                    pass.setVertexBuffer(0, boxBuffer.slice(0, boxBytesUsed));
                    pass.draw(boxVertexCount, 1, 0, 0);
                }
            }

            // Copy the finished scene colour so the composite can sample it while
            // writing the main colour target (no feedback loop).
            encoder.copyTextureToTexture(main.getColorTexture(), sceneCopyTarget.getColorTexture(),
                0, 0, 0, 0, 0, width, height);

            try (RenderPass pass = encoder.createRenderPass(LABEL_COMPOSITE,
                main.getColorTextureView(), Optional.empty())) {
                pass.setPipeline(pipeComposite);
                pass.setUniform("FluidParams", uboBuffer);
                pass.setUniform("SceneColor", sceneCopyTarget.getColorTextureView(), linear);
                pass.setUniform("SceneDepth", main.getDepthTextureView(), nearest);
                pass.setUniform("FluidData", blurYTarget.getColorTextureView(), linear);
                pass.draw(3, 1, 0, 0);
            }

            // Water spray / mist: additive droplets after the composite, depth
            // tested against main depth (world terrain + built-in stone basin),
            // no depth write, colour/depth contents preserved (no clear).
            if (sprayVertexCount > 0) {
                try (RenderPass pass = encoder.createRenderPass(LABEL_SPRAY,
                    main.getColorTextureView(), Optional.empty(),
                    main.getDepthTextureView(), OptionalDouble.empty())) {
                    pass.setPipeline(pipeSpray);
                    pass.setUniform("FluidParams", uboBuffer);
                    pass.setVertexBuffer(0, sprayBuffer.slice(0, sprayBytesUsed));
                    pass.draw(sprayVertexCount, 1, 0, 0);
                }
            }

            encoder.submit();
            submitted = true;
        } finally {
            if (!submitted) {
                try {
                    encoder.submit();
                } catch (Throwable ignored) {
                }
            }
        }

        if (!loggedFirstRender) {
            loggedFirstRender = true;
            System.out.println("[Theorem] FluidRenderer first frame: " + width + "x" + height
                + ", particles=" + packedParticles + "/" + particleCount
                + ", particleVertexBytes=" + PARTICLE_VERTEX_BYTES
                + ", particleUploadBytes=" + vertexBytesUsed
                + ", blurTargets=" + blurWidth + "x" + blurHeight + " (halfRes)"
                + ", builtInBoxes=" + packedBoxes
                + ", spray=" + packedSprays + "/" + rawSprayCount
                + ", sprayVertexBytes=" + SPRAY_VERTEX_BYTES
                + ", sprayUploadBytes=" + sprayBytesUsed
                + ", backend=" + device.getDeviceInfo().backendName()
                + ", zZeroToOne=" + zZeroToOne
                + ", tanHalfFov=" + tanHalfFov
                + ", sunAngle=" + sunAngle + ", sunDir=(" + sunX + "," + sunY + "," + sunZ + ")"
                + ", day=" + day + ", rainBrightness=" + rain + ", sunIntensity=" + sunIntensity
                + ", skyZenith=(" + zenR + "," + zenG + "," + zenB + ")"
                + ", skyHorizon=(" + horR + "," + horG + "," + horB + ")"
                + ", radius=" + radius + ", filterRadiusWorld=" + filterWorldRadius
                + ", depthFalloff=" + depthFalloff
                + ", specular=" + SPEC_STRENGTH + ", reflection=" + REFLECTION_STRENGTH
                + ", scatter=" + SCATTER_STRENGTH + ", absorption=" + ABSORPTION_SCALE
                + ", foamThreshold=" + FOAM_THRESHOLD + ", foamBlend=" + FOAM_BLEND);
        }
        if (boxVertexCount > 0 && loggedBoxCount != packedBoxes) {
            loggedBoxCount = packedBoxes;
            System.out.println("[Theorem] FluidRenderer drawing " + packedBoxes + " built-in preset boxes ("
                + boxVertexCount + " vertices) into main colour+depth before composite");
        }
        if (sprayVertexCount > 0 && !loggedSprayDraw) {
            loggedSprayDraw = true;
            System.out.println("[Theorem] FluidRenderer spray pass: " + packedSprays + " droplets ("
                + rawSprayCount + " raw), " + sprayVertexCount + " vertices, " + sprayBytesUsed
                + " bytes; ADDITIVE RGBA8, depth-tested, no depth write");
        }
    }

    // ================================================================ helpers
    private static void ensureTargets(int width, int height) {
        int halfW = (width + 1) / 2;
        int halfH = (height + 1) / 2;
        if (fluidDepthTarget == null) {
            fluidDepthTarget = new TextureTarget("Theorem Fluid Depth", width, height, GpuFormat.RGBA16_FLOAT, null);
            fluidThickTarget = new TextureTarget("Theorem Fluid Thickness", width, height, GpuFormat.RGBA16_FLOAT, null);
            blurXTarget = new TextureTarget("Theorem Fluid Blur X", halfW, halfH, GpuFormat.RGBA16_FLOAT, null);
            blurYTarget = new TextureTarget("Theorem Fluid Blur Y", halfW, halfH, GpuFormat.RGBA16_FLOAT, null);
            sceneCopyTarget = new TextureTarget("Theorem Fluid Scene Copy", width, height, GpuFormat.RGBA8_UNORM, null);
            targetWidth = width;
            targetHeight = height;
            blurWidth = halfW;
            blurHeight = halfH;
            System.out.println("[Theorem] FluidRenderer created " + width + "x" + height + " targets (blur "
                + halfW + "x" + halfH + " half-res)");
        } else if (targetWidth != width || targetHeight != height) {
            fluidDepthTarget.resize(width, height);
            fluidThickTarget.resize(width, height);
            blurXTarget.resize(halfW, halfH);
            blurYTarget.resize(halfW, halfH);
            sceneCopyTarget.resize(width, height);
            targetWidth = width;
            targetHeight = height;
            blurWidth = halfW;
            blurHeight = halfH;
            System.out.println("[Theorem] FluidRenderer resized targets to " + width + "x" + height + " (blur "
                + halfW + "x" + halfH + " half-res)");
        }
    }

    private static void ensureBuffers(GpuDevice device, int particleCount) {
        if (particleBuffer == null || particleCapacity < particleCount) {
            int cap = INITIAL_PARTICLE_CAPACITY;
            while (cap < particleCount) {
                cap <<= 1;
            }
            if (cap < particleCount) {
                cap = particleCount;
            }
            if (particleBuffer != null) {
                try {
                    particleBuffer.close();
                } catch (Throwable ignored) {
                }
                particleBuffer = null;
            }
            long bytes = (long) cap * PARTICLE_VERTS * PARTICLE_VERTEX_BYTES;
            particleBuffer = device.createBuffer(() -> "Theorem Fluid Particle Vertices",
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, bytes);
            particleCapacity = cap;
            ByteBuffer bb = ByteBuffer.allocateDirect((int) bytes).order(ByteOrder.nativeOrder());
            vertexByteBuffer = bb;
            vertexFloats = bb.asFloatBuffer();
            System.out.println("[Theorem] FluidRenderer allocated particle vertex buffer: "
                + cap + " particles, " + PARTICLE_VERTEX_BYTES + " B/vertex, " + PARTICLE_VERTS
                + " verts/particle (" + (bytes / 1024) + " KiB)");
        }
        if (uboBuffer == null) {
            uboBuffer = device.createBuffer(() -> "Theorem Fluid Params",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, UBO_ALLOC_BYTES);
            uboByteBuffer = ByteBuffer.allocateDirect(UBO_ALLOC_BYTES).order(ByteOrder.nativeOrder());
            uboFloats = uboByteBuffer.asFloatBuffer();
        }
    }

    private static void ensureBoxBuffer(GpuDevice device, int boxCount) {
        if (boxBuffer != null && boxCapacity >= boxCount) {
            return;
        }
        int cap = BOX_INITIAL_CAPACITY;
        while (cap < boxCount) {
            cap <<= 1;
        }
        if (boxBuffer != null) {
            try {
                boxBuffer.close();
            } catch (Throwable ignored) {
            }
            boxBuffer = null;
        }
        long bytes = (long) cap * BOX_VERTS_PER_BOX * BOX_VERTEX_BYTES;
        boxBuffer = device.createBuffer(() -> "Theorem Fluid Preset Box Vertices",
            GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, bytes);
        boxCapacity = cap;
        ByteBuffer bb = ByteBuffer.allocateDirect((int) bytes).order(ByteOrder.nativeOrder());
        boxByteBuffer = bb;
        boxFloats = bb.asFloatBuffer();
    }

    private static void ensureSprayBuffer(GpuDevice device, int sprayCount) {
        if (sprayBuffer != null && sprayCapacity >= sprayCount) {
            return;
        }
        int cap = SPRAY_INITIAL_CAPACITY;
        while (cap < sprayCount) {
            cap <<= 1;
        }
        if (sprayBuffer != null) {
            try {
                sprayBuffer.close();
            } catch (Throwable ignored) {
            }
            sprayBuffer = null;
        }
        long bytes = (long) cap * SPRAY_VERTS * SPRAY_VERTEX_BYTES;
        sprayBuffer = device.createBuffer(() -> "Theorem Fluid Spray Vertices",
            GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, bytes);
        sprayCapacity = cap;
        ByteBuffer bb = ByteBuffer.allocateDirect((int) bytes).order(ByteOrder.nativeOrder());
        sprayByteBuffer = bb;
        sprayFloats = bb.asFloatBuffer();
        System.out.println("[Theorem] FluidRenderer allocated spray vertex buffer: "
            + cap + " droplets, " + SPRAY_VERTEX_BYTES + " B/vertex (" + (bytes / 1024) + " KiB)");
    }

    private static void packUbo(double camX, double camY, double camZ, float time,
                                Vector3f right, Vector3f up, Vector3f forward,
                                float aspect, float tanHalfFov,
                                float sunX, float sunY, float sunZ, float sunIntensity,
                                float sunR, float sunG, float sunB,
                                float zenR, float zenG, float zenB, float day,
                                float horR, float horG, float horB,
                                float radius, float filterWorldRadius, float depthFalloff,
                                float zZeroToOne, int width, int height) {
        FloatBuffer ub = uboFloats;
        ub.clear();
        MAT_VIEW_PROJ.get(MAT_FLOATS);
        ub.put(MAT_FLOATS);
        MAT_INV_VIEW_PROJ.get(MAT_FLOATS);
        ub.put(MAT_FLOATS);
        // CameraPos: xyz world camera position (noise anchoring only), w = time
        ub.put((float) camX).put((float) camY).put((float) camZ).put(time);
        // CamRight: xyz, w = aspect
        ub.put(right.x).put(right.y).put(right.z).put(aspect);
        // CamUp: xyz, w = tanHalfFovY
        ub.put(up.x).put(up.y).put(up.z).put(tanHalfFov);
        // CamForward: xyz, w = reflection strength (sky + sun glint)
        ub.put(forward.x).put(forward.y).put(forward.z).put(REFLECTION_STRENGTH);
        // SunDir: xyz to sun, w = intensity
        ub.put(sunX).put(sunY).put(sunZ).put(sunIntensity);
        // SunColor: rgb, w = exposure
        ub.put(sunR).put(sunG).put(sunB).put(EXPOSURE);
        // SkyZenith: rgb, w = dayFactor
        ub.put(zenR).put(zenG).put(zenB).put(day);
        // SkyHorizon: rgb, w = unused
        ub.put(horR).put(horG).put(horB).put(0f);
        // FluidParams0: radius, foamThreshold, refraction, filterWorldRadius
        ub.put(radius).put(FOAM_THRESHOLD).put(REFRACTION).put(filterWorldRadius);
        // FluidParams1: depthFalloff, zZeroToOne, absorptionScale, foamBlend
        ub.put(depthFalloff).put(zZeroToOne).put(ABSORPTION_SCALE).put(FOAM_BLEND);
        // ScreenInfo: width, height, 1/width, 1/height
        float fw = (float) width;
        float fh = (float) height;
        ub.put(fw).put(fh).put(1f / fw).put(1f / fh);
        // Absorption: rgb sigma, w = edge softness
        ub.put(0.85f).put(0.26f).put(0.10f).put(EDGE_SOFTNESS);
        // ScatterColor: rgb = blue-green in-scatter, w = scatter strength
        ub.put(0.010f).put(0.075f).put(0.140f).put(SCATTER_STRENGTH);
        // Extra: specStrength, foamBand, debugView, cloudStrength
        ub.put(SPEC_STRENGTH).put(0.30f).put(DEBUG_VIEW ? 1f : 0f).put(1.0f);
        if (ub.position() != UBO_FLOAT_COUNT) {
            throw new IllegalStateException("fluid UBO layout mismatch: wrote " + ub.position()
                + " floats, expected " + UBO_FLOAT_COUNT);
        }
    }

    // ---------------------------------------------------------- small utils
    private static String prop(String key, String def) {
        try {
            String v = System.getProperty(key);
            return v == null || v.isBlank() ? def : v.trim();
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean isOn(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v);
    }

    private static float propFloat(String key, float def, float min, float max) {
        try {
            float v = Float.parseFloat(prop(key, Float.toString(def)));
            if (!Float.isFinite(v)) {
                return def;
            }
            return Math.max(min, Math.min(max, v));
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean finite(float v) {
        return Float.isFinite(v);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3f - 2f * t);
    }

    private static float srgbToLinear(float c) {
        float x = clamp01(c);
        return x <= 0.04045f ? x / 12.92f : (float) Math.pow((x + 0.055f) / 1.055f, 2.4);
    }
}
