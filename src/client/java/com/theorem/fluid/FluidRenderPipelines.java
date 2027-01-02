package com.theorem.fluid;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Optional;

/**
 * Static render-pipeline description objects for the screen-space fluid renderer.
 *
 * <p>All pipelines are registered as <b>optional</b> ({@link RenderPipelines#registerOptional})
 * so a shader compile failure in the fluid renderer can never break the vanilla resource
 * reload; {@link FluidRenderer} checks availability with
 * {@code RenderSystem.getCompiledPipelineNullable} and disables itself with a throttled
 * log if a core (depth/thickness/blur/composite) pipeline is missing. The {@link #BOX}
 * and {@link #SPRAY} pipelines are individually optional: if either is unavailable the
 * water still renders, only the stone basin or the spray droplets are skipped.
 *
 * <p>Pipeline list (see {@link #ALL}):
 * <ul>
 *   <li>{@link #PARTICLE_DEPTH} — particle billboards, ray/sphere in the FS, writes
 *       {@code 1/frontDistance} into RGBA16F with {@link BlendFunction#MAX};</li>
 *   <li>{@link #PARTICLE_THICKNESS} — same geometry, writes {@code (chord, chord*foam)}
 *       with {@link BlendFunction#ADDITIVE};</li>
 *   <li>{@link #BLUR_X} / {@link #BLUR_Y} — separable depth-aware bilateral filter over
 *       {@code (1/depth, thickness, foamThickness)};</li>
 *   <li>{@link #COMPOSITE} — fullscreen water shading, writes RGBA8_UNORM straight into
 *       the main colour target.</li>
 *   <li>{@link #BOX} — built-in POOL preset stone basin (camera-relative AABB faces
 *       shaded with a procedural masonry material), drawn with depth test + depth write
 *       into the main colour + depth targets before the composite.</li>
 *   <li>{@link #SPRAY} — water spray / mist droplets (6 vertices per droplet, corner
 *       generated in the VS from {@code gl_VertexIndex % 6}), additive blending into the
 *       main colour target after the composite, depth tested against main depth without
 *       writing depth.</li>
 * </ul>
 *
 * <p>Note: renderpearl requires every colour target of one pipeline to share one
 * {@code BlendFunction}, which is why depth (MAX) and thickness (ADDITIVE) are two
 * separate single-target passes instead of one MRT pass.
 */
final class FluidRenderPipelines {
    private static final Identifier SQUAD_VS = Identifier.withDefaultNamespace("core/screenquad");

    /**
     * Slim particle format: Position = camera-relative xyz + foam (w) for particles,
     * xyz + world radius (w) for spray. 16 bytes per vertex; the quad corner is
     * generated in the vertex shader from {@code gl_VertexIndex % 6} (each particle is
     * emitted as 6 consecutive vertices), so no Corner attribute is stored.
     */
    static final VertexFormat PARTICLE_VERTEX_FORMAT = VertexFormat.builder(0)
        .addAttribute("Position", GpuFormat.RGBA32_FLOAT)
        .build();

    static final BindGroupLayout PARTICLE_LAYOUT = BindGroupLayout.builder()
        .withUniform("FluidParams", UniformType.UNIFORM_BUFFER)
        .build();

    static final BindGroupLayout BLUR_X_LAYOUT = BindGroupLayout.builder()
        .withUniform("FluidThickInput", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidParams", UniformType.UNIFORM_BUFFER)
        .build();

    static final BindGroupLayout BLUR_Y_LAYOUT = BindGroupLayout.builder()
        .withUniform("FluidBlurInput", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidParams", UniformType.UNIFORM_BUFFER)
        .build();

    static final BindGroupLayout COMPOSITE_LAYOUT = BindGroupLayout.builder()
        .withUniform("SceneColor", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidData", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("FluidParams", UniformType.UNIFORM_BUFFER)
        .build();

    /** Position = camera-relative xyz + AO shade (w); Normal = world normal xyz + floor flag (w). */
    static final VertexFormat BOX_VERTEX_FORMAT = VertexFormat.builder(0)
        .addAttribute("Position", GpuFormat.RGBA32_FLOAT)
        .addAttribute("Normal", GpuFormat.RGBA32_FLOAT)
        .build();

    static final BindGroupLayout BOX_LAYOUT = BindGroupLayout.builder()
        .withUniform("FluidParams", UniformType.UNIFORM_BUFFER)
        .build();

    private static Identifier shader(String path) {
        return Identifier.fromNamespaceAndPath("theorem", path);
    }

    private static Identifier pipelineId(String path) {
        return Identifier.fromNamespaceAndPath("theorem", "fluid/" + path);
    }

    private static final class States {
        static final ColorTargetState DEPTH_MAX = new ColorTargetState(
            Optional.of(BlendFunction.MAX), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
        static final ColorTargetState ADDITIVE = new ColorTargetState(
            Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
        static final ColorTargetState HDR_OPAQUE = new ColorTargetState(
            Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
        static final ColorTargetState LDR_OPAQUE = new ColorTargetState(
            Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL);
        static final ColorTargetState ADDITIVE_LDR = new ColorTargetState(
            Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL);
    }

    static final RenderPipeline PARTICLE_DEPTH = RenderPipeline.builder()
        .withLocation(pipelineId("particle_depth"))
        .withVertexShader(shader("core/fluid_particle"))
        .withFragmentShader(shader("core/fluid_particle_depth"))
        .withBindGroupLayout(PARTICLE_LAYOUT)
        .withColorTargetState(States.DEPTH_MAX)
        .withDepthStencilState(Optional.empty())
        .withVertexBinding(0, PARTICLE_VERTEX_FORMAT)
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline PARTICLE_THICKNESS = RenderPipeline.builder()
        .withLocation(pipelineId("particle_thickness"))
        .withVertexShader(shader("core/fluid_particle"))
        .withFragmentShader(shader("core/fluid_particle_thickness"))
        .withBindGroupLayout(PARTICLE_LAYOUT)
        .withColorTargetState(States.ADDITIVE)
        .withDepthStencilState(Optional.empty())
        .withVertexBinding(0, PARTICLE_VERTEX_FORMAT)
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline BLUR_X = RenderPipeline.builder()
        .withLocation(pipelineId("blur_x"))
        .withVertexShader(SQUAD_VS)
        .withFragmentShader(shader("core/fluid_blur_x"))
        .withBindGroupLayout(BLUR_X_LAYOUT)
        .withColorTargetState(States.HDR_OPAQUE)
        .withDepthStencilState(Optional.empty())
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline BLUR_Y = RenderPipeline.builder()
        .withLocation(pipelineId("blur_y"))
        .withVertexShader(SQUAD_VS)
        .withFragmentShader(shader("core/fluid_blur_y"))
        .withBindGroupLayout(BLUR_Y_LAYOUT)
        .withColorTargetState(States.HDR_OPAQUE)
        .withDepthStencilState(Optional.empty())
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline COMPOSITE = RenderPipeline.builder()
        .withLocation(pipelineId("composite"))
        .withVertexShader(SQUAD_VS)
        .withFragmentShader(shader("core/fluid_composite"))
        .withBindGroupLayout(COMPOSITE_LAYOUT)
        .withColorTargetState(States.LDR_OPAQUE)
        .withDepthStencilState(Optional.empty())
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline BOX = RenderPipeline.builder()
        .withLocation(pipelineId("box"))
        .withVertexShader(shader("core/fluid_box"))
        .withFragmentShader(shader("core/fluid_box"))
        .withBindGroupLayout(BOX_LAYOUT)
        .withColorTargetState(States.LDR_OPAQUE)
        .withDepthStencilState(DepthStencilState.DEFAULT)
        .withVertexBinding(0, BOX_VERTEX_FORMAT)
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final RenderPipeline SPRAY = RenderPipeline.builder()
        .withLocation(pipelineId("spray"))
        .withVertexShader(shader("core/fluid_spray"))
        .withFragmentShader(shader("core/fluid_spray"))
        .withBindGroupLayout(PARTICLE_LAYOUT)
        .withColorTargetState(States.ADDITIVE_LDR)
        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
        .withVertexBinding(0, PARTICLE_VERTEX_FORMAT)
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withCull(false)
        .build();

    static final List<RenderPipeline> ALL = List.of(
        PARTICLE_DEPTH, PARTICLE_THICKNESS, BLUR_X, BLUR_Y, COMPOSITE, BOX, SPRAY);

    private FluidRenderPipelines() {
    }

    /** Registers all fluid pipelines as optional (never fails the resource reload). */
    static int registerAll() {
        int ok = 0;
        for (RenderPipeline pipeline : ALL) {
            try {
                RenderPipelines.registerOptional(pipeline);
                ok++;
            } catch (Throwable t) {
                System.err.println("[Theorem] FluidRenderer failed to register pipeline "
                    + pipeline.getLocation() + ": " + t);
            }
        }
        return ok;
    }
}
