//! 独立的 wgpu 离屏渲染器（高视觉演示/验收）：解析场景 + 屏幕空间流体。
//!
//! 仅依赖 wgpu/本 crate；不涉及 Minecraft 渲染。用途：
//! - 无头生成 PNG/PPM 截图验证视觉质量（OnlySt/fluid-v20-bench 等）；
//! - 作为 Minecraft 端自定义渲染管线（Java/GLSL 或 renderpearl）的算法参照。
//!
//! 算法：
//!   1) 场景：全屏光线步进（天空渐变 + 太阳辉光 + 方格石材地面 + 最多 8 个 AABB 障碍），
//!      输出 HDR RGB（RGBA16F）与沿相机 forward 的距离（R32F）。
//!   2) 粒子：每个粒子一个朝向相机的面片，片元做精确 ray-sphere 求交：
//!      - 最近表面深度到 R32F（另用 D32F 深度测试保证最近者获胜）；
//!      - 厚度（弦长）与 foam*弦长 加性混合到 RG32F。
//!   3) 深度双边滤波（可分离 X/Y，半径按世界球半径投影到像素 + 深度差权重）。
//!   4) 合成：由深度重建世界坐标/法线；Schlick Fresnel；天空+太阳反射；屏幕空间折射
//!      （偏移后用场景深度校验，避免采样到前景）；Beer-Lambert 吸收 + 散射；
//!      Blinn-Phong 双尺度高光；泡沫（厚度加权 foam + 噪声）；边缘软过渡；ACES 色调映射
//!      输出 RGBA8Srgb。

use crate::Session;
use wgpu::util::DeviceExt;

const RENDER_SHADER: &str = include_str!("shaders/render.wgsl");
const MAX_RENDER_BOXES: usize = 8;

/// 渲染/相机配置。
#[derive(Clone, Debug)]
pub struct RenderConfig {
    pub width: u32,
    pub height: u32,
    pub yaw_deg: f32,
    pub pitch_deg: f32,
    pub fov_deg: f32,
    /// 相机距离 = max(domain extents) * distance_factor
    pub distance_factor: f32,
    /// 观察目标 y = target_y_fraction * domain extents.y
    pub target_y_fraction: f32,
    /// 渲染球半径 = cell_size * sphere_radius_factor（视觉半径；物理粒子间距约 cell_size）
    pub sphere_radius_factor: f32,
    pub foam_threshold: f32,
    pub refraction_strength: f32,
    pub exposure: f32,
    pub filter_radius_factor: f32,
    pub depth_falloff_factor: f32,
    /// 指向太阳的方向（世界/本地坐标），会自动归一化。
    pub sun_dir: [f32; 3],
    pub sun_intensity: f32,
}

impl Default for RenderConfig {
    fn default() -> Self {
        Self {
            width: 1280,
            height: 720,
            yaw_deg: 35.0,
            pitch_deg: 11.0,
            fov_deg: 44.0,
            distance_factor: 1.55,
            target_y_fraction: 0.42,
            sphere_radius_factor: 0.92,
            foam_threshold: 0.55,
            refraction_strength: 0.14,
            exposure: 0.95,
            filter_radius_factor: 1.6,
            depth_falloff_factor: 2.0,
            sun_dir: [-0.45, 0.82, 0.35],
            sun_intensity: 2.4,
        }
    }
}

#[repr(C)]
#[derive(Clone, Copy, bytemuck::Pod, bytemuck::Zeroable)]
struct CameraUniform {
    eye: [f32; 4],
    forward: [f32; 4],
    right: [f32; 4],
    up: [f32; 4],
    sun: [f32; 4],
    sun_color: [f32; 4],
    params: [f32; 4],
    post: [f32; 4],
    resolution: [f32; 4],
    box_min: [[f32; 4]; MAX_RENDER_BOXES],
    box_max: [[f32; 4]; MAX_RENDER_BOXES],
    box_color: [[f32; 4]; MAX_RENDER_BOXES],
    extra: [u32; 4],
}

pub struct Renderer {
    state: std::sync::Arc<crate::State>,
    cfg: RenderConfig,
    camera_buf: wgpu::Buffer,
    camera_bg: wgpu::BindGroup,
    particle_bg: wgpu::BindGroup,
    blur_x_bg: wgpu::BindGroup,
    blur_y_bg: wgpu::BindGroup,
    composite_bg: wgpu::BindGroup,
    pipeline_scene: wgpu::RenderPipeline,
    pipeline_particle_depth: wgpu::RenderPipeline,
    pipeline_particle_thickness: wgpu::RenderPipeline,
    pipeline_blur_x: wgpu::RenderPipeline,
    pipeline_blur_y: wgpu::RenderPipeline,
    pipeline_composite: wgpu::RenderPipeline,
    scene_color_view: wgpu::TextureView,
    scene_depth_view: wgpu::TextureView,
    fluid_depth_raw_view: wgpu::TextureView,
    fluid_blur_x_view: wgpu::TextureView,
    fluid_blur_y_view: wgpu::TextureView,
    thickness_view: wgpu::TextureView,
    fluid_depth_attachment_view: wgpu::TextureView,
    final_texture: wgpu::Texture,
    final_view: wgpu::TextureView,
    readback: wgpu::Buffer,
    padded_row: u32,
    boxes: Vec<[f32; 6]>,
    box_colors: Vec<[f32; 3]>,
}

fn make_texture(
    device: &wgpu::Device,
    label: &'static str,
    width: u32,
    height: u32,
    format: wgpu::TextureFormat,
    usage: wgpu::TextureUsages,
) -> wgpu::Texture {
    device.create_texture(&wgpu::TextureDescriptor {
        label: Some(label),
        size: wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
        mip_level_count: 1,
        sample_count: 1,
        dimension: wgpu::TextureDimension::D2,
        format,
        usage,
        view_formats: &[],
    })
}

fn tex_entry(binding: u32, sample_type: wgpu::TextureSampleType) -> wgpu::BindGroupLayoutEntry {
    wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::FRAGMENT,
        ty: wgpu::BindingType::Texture {
            sample_type,
            view_dimension: wgpu::TextureViewDimension::D2,
            multisampled: false,
        },
        count: None,
    }
}

impl Renderer {
    /// `boxes` 为场景障碍盒（本地坐标，6 个 f32 一组；≤8 个）。颜色由内置调色板按序号分配。
    pub fn new(session: &Session, boxes: &[[f32; 6]], cfg: RenderConfig) -> Result<Self, String> {
        if cfg.width < 16 || cfg.height < 16 || cfg.width > 8192 || cfg.height > 8192 {
            return Err("render width/height must be in 16..=8192".into());
        }
        let state = session.state.clone();
        let d = &state.device;
        d.push_error_scope(wgpu::ErrorFilter::Validation);
        let mut boxes_out: Vec<[f32; 6]> = Vec::new();
        for b in boxes.iter().take(MAX_RENDER_BOXES) {
            if b.iter().all(|x| x.is_finite()) {
                boxes_out.push(*b);
            }
        }
        let palette: [[f32; 3]; 8] = [
            [0.34, 0.29, 0.23],
            [0.30, 0.31, 0.34],
            [0.36, 0.31, 0.27],
            [0.27, 0.31, 0.29],
            [0.40, 0.36, 0.30],
            [0.32, 0.28, 0.40],
            [0.38, 0.29, 0.20],
            [0.25, 0.30, 0.36],
        ];
        let box_colors: Vec<[f32; 3]> = (0..boxes_out.len()).map(|i| palette[i % palette.len()]).collect();

        let module = d.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("fluid_gpu-render"),
            source: wgpu::ShaderSource::Wgsl(RENDER_SHADER.into()),
        });

        let camera_bgl = d.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("fluid-render-camera-bgl"),
            entries: &[wgpu::BindGroupLayoutEntry {
                binding: 0,
                visibility: wgpu::ShaderStages::VERTEX_FRAGMENT,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Uniform,
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            }],
        });
        let particle_bgl = d.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("fluid-render-particle-bgl"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::VERTEX,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Storage { read_only: true },
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::VERTEX,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Storage { read_only: true },
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
            ],
        });
        let tex1_bgl = d.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("fluid-render-tex1-bgl"),
            entries: &[tex_entry(0, wgpu::TextureSampleType::Float { filterable: false })],
        });
        let tex4_bgl = d.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("fluid-render-tex4-bgl"),
            entries: &[
                tex_entry(0, wgpu::TextureSampleType::Float { filterable: false }),
                tex_entry(1, wgpu::TextureSampleType::Float { filterable: false }),
                tex_entry(2, wgpu::TextureSampleType::Float { filterable: false }),
                tex_entry(3, wgpu::TextureSampleType::Float { filterable: false }),
            ],
        });
        let layout1 = d.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("fluid-render-l1"),
            bind_group_layouts: &[&camera_bgl],
            push_constant_ranges: &[],
        });
        let layout2 = d.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("fluid-render-l2"),
            bind_group_layouts: &[&camera_bgl, &particle_bgl],
            push_constant_ranges: &[],
        });
        let layout3 = d.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("fluid-render-l3"),
            bind_group_layouts: &[&camera_bgl, &tex1_bgl],
            push_constant_ranges: &[],
        });
        let layout4 = d.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("fluid-render-l4"),
            bind_group_layouts: &[&camera_bgl, &tex4_bgl],
            push_constant_ranges: &[],
        });

        let make_pipeline = |label: &'static str,
                             layout: &wgpu::PipelineLayout,
                             vs: &'static str,
                             fs: &'static str,
                             targets: &[Option<wgpu::ColorTargetState>],
                             depth: Option<wgpu::DepthStencilState>| {
            d.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
                label: Some(label),
                layout: Some(layout),
                vertex: wgpu::VertexState {
                    module: &module,
                    entry_point: Some(vs),
                    compilation_options: Default::default(),
                    buffers: &[],
                },
                fragment: Some(wgpu::FragmentState {
                    module: &module,
                    entry_point: Some(fs),
                    compilation_options: Default::default(),
                    targets,
                }),
                primitive: wgpu::PrimitiveState {
                    topology: wgpu::PrimitiveTopology::TriangleList,
                    strip_index_format: None,
                    front_face: wgpu::FrontFace::Ccw,
                    cull_mode: None,
                    unclipped_depth: false,
                    polygon_mode: wgpu::PolygonMode::Fill,
                    conservative: false,
                },
                depth_stencil: depth,
                multisample: wgpu::MultisampleState::default(),
                multiview: None,
                cache: None,
            })
        };
        let target = |format: wgpu::TextureFormat, blend: Option<wgpu::BlendState>| -> Option<wgpu::ColorTargetState> {
            Some(wgpu::ColorTargetState {
                format,
                blend,
                write_mask: wgpu::ColorWrites::ALL,
            })
        };
        let additive = Some(wgpu::BlendState {
            color: wgpu::BlendComponent { src_factor: wgpu::BlendFactor::One, dst_factor: wgpu::BlendFactor::One, operation: wgpu::BlendOperation::Add },
            alpha: wgpu::BlendComponent { src_factor: wgpu::BlendFactor::One, dst_factor: wgpu::BlendFactor::One, operation: wgpu::BlendOperation::Add },
        });
        let depth_state = wgpu::DepthStencilState {
            format: wgpu::TextureFormat::Depth32Float,
            depth_write_enabled: true,
            depth_compare: wgpu::CompareFunction::Less,
            stencil: wgpu::StencilState::default(),
            bias: wgpu::DepthBiasState::default(),
        };
        let pipeline_scene = make_pipeline(
            "fluid-render-scene",
            &layout1,
            "vs_full",
            "fs_scene",
            &[target(wgpu::TextureFormat::Rgba16Float, None), target(wgpu::TextureFormat::R32Float, None)],
            None,
        );
        let pipeline_particle_depth = make_pipeline(
            "fluid-render-pdepth",
            &layout2,
            "vs_particle",
            "fs_particle_depth",
            &[target(wgpu::TextureFormat::R32Float, None)],
            Some(depth_state.clone()),
        );
        let pipeline_particle_thickness = make_pipeline(
            "fluid-render-pthick",
            &layout2,
            "vs_particle",
            "fs_particle_thickness",
            &[target(wgpu::TextureFormat::Rgba16Float, additive.clone())],
            None,
        );
        let pipeline_blur_x = make_pipeline(
            "fluid-render-blurx",
            &layout3,
            "vs_full",
            "fs_blur_x",
            &[target(wgpu::TextureFormat::R32Float, None)],
            None,
        );
        let pipeline_blur_y = make_pipeline(
            "fluid-render-blury",
            &layout3,
            "vs_full",
            "fs_blur_y",
            &[target(wgpu::TextureFormat::R32Float, None)],
            None,
        );
        let pipeline_composite = make_pipeline(
            "fluid-render-composite",
            &layout4,
            "vs_full",
            "fs_composite",
            &[target(wgpu::TextureFormat::Rgba8UnormSrgb, None)],
            None,
        );

        let w = cfg.width;
        let h = cfg.height;
        let scene_color = make_texture(
            d, "fluid-scene-color", w, h, wgpu::TextureFormat::Rgba16Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let scene_depth = make_texture(
            d, "fluid-scene-depth", w, h, wgpu::TextureFormat::R32Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let fluid_depth_raw = make_texture(
            d, "fluid-depth-raw", w, h, wgpu::TextureFormat::R32Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let fluid_blur_x = make_texture(
            d, "fluid-depth-blurx", w, h, wgpu::TextureFormat::R32Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let fluid_blur_y = make_texture(
            d, "fluid-depth-blury", w, h, wgpu::TextureFormat::R32Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let thickness = make_texture(
            d, "fluid-thickness", w, h, wgpu::TextureFormat::Rgba16Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
        );
        let fluid_depth_attachment = make_texture(
            d, "fluid-depth-attachment", w, h, wgpu::TextureFormat::Depth32Float,
            wgpu::TextureUsages::RENDER_ATTACHMENT,
        );
        let final_texture = make_texture(
            d, "fluid-final", w, h, wgpu::TextureFormat::Rgba8UnormSrgb,
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
        );
        let scene_color_view = scene_color.create_view(&wgpu::TextureViewDescriptor::default());
        let scene_depth_view = scene_depth.create_view(&wgpu::TextureViewDescriptor::default());
        let fluid_depth_raw_view = fluid_depth_raw.create_view(&wgpu::TextureViewDescriptor::default());
        let fluid_blur_x_view = fluid_blur_x.create_view(&wgpu::TextureViewDescriptor::default());
        let fluid_blur_y_view = fluid_blur_y.create_view(&wgpu::TextureViewDescriptor::default());
        let thickness_view = thickness.create_view(&wgpu::TextureViewDescriptor::default());
        let fluid_depth_attachment_view = fluid_depth_attachment.create_view(&wgpu::TextureViewDescriptor::default());
        let final_view = final_texture.create_view(&wgpu::TextureViewDescriptor::default());

        let camera_buf = d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("fluid-render-camera"),
            contents: bytemuck::bytes_of(&CameraUniform {
                eye: [0.0; 4],
                forward: [0.0, 0.0, -1.0, 1.0],
                right: [1.0, 0.0, 0.0, 1.0],
                up: [0.0, 1.0, 0.0, 0.1],
                sun: [0.0, 1.0, 0.0, 3.0],
                sun_color: [1.0, 0.9, 0.8, 200.0],
                params: [0.2, 0.22, 0.14, 0.0],
                post: [0.3, 0.4, 1.0, 0.0],
                resolution: [w as f32, h as f32, 1.0 / w as f32, 1.0 / h as f32],
                box_min: [[0.0; 4]; MAX_RENDER_BOXES],
                box_max: [[0.0; 4]; MAX_RENDER_BOXES],
                box_color: [[0.0; 4]; MAX_RENDER_BOXES],
                extra: [0; 4],
            }),
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
        });
        let camera_bg = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-render-camera-bg"),
            layout: &camera_bgl,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: camera_buf.as_entire_binding() }],
        });
        let particle_bg = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-render-particle-bg"),
            layout: &particle_bgl,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: session.pos.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: session.vel.as_entire_binding() },
            ],
        });
        let blur_x_bg = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-render-blurx-bg"),
            layout: &tex1_bgl,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&fluid_depth_raw_view) }],
        });
        let blur_y_bg = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-render-blury-bg"),
            layout: &tex1_bgl,
            entries: &[wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&fluid_blur_x_view) }],
        });
        let composite_bg = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-render-composite-bg"),
            layout: &tex4_bgl,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: wgpu::BindingResource::TextureView(&scene_color_view) },
                wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::TextureView(&scene_depth_view) },
                wgpu::BindGroupEntry { binding: 2, resource: wgpu::BindingResource::TextureView(&fluid_blur_y_view) },
                wgpu::BindGroupEntry { binding: 3, resource: wgpu::BindingResource::TextureView(&thickness_view) },
            ],
        });
        let padded_row = (w * 4).div_ceil(256) * 256;
        let readback = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-render-readback"),
            size: (padded_row as u64) * (h as u64),
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let err = pollster::block_on(d.pop_error_scope());
        if let Some(e) = err {
            return Err(format!("renderer init failed: {e}"));
        }
        Ok(Self {
            state,
            cfg,
            camera_buf,
            camera_bg,
            particle_bg,
            blur_x_bg,
            blur_y_bg,
            composite_bg,
            pipeline_scene,
            pipeline_particle_depth,
            pipeline_particle_thickness,
            pipeline_blur_x,
            pipeline_blur_y,
            pipeline_composite,
            scene_color_view,
            scene_depth_view,
            fluid_depth_raw_view,
            fluid_blur_x_view,
            fluid_blur_y_view,
            thickness_view,
            fluid_depth_attachment_view,
            final_texture,
            final_view,
            readback,
            padded_row,
            boxes: boxes_out,
            box_colors,
        })
    }

    pub fn config(&self) -> &RenderConfig {
        &self.cfg
    }

    fn build_camera(&self, session: &Session, time: f32) -> CameraUniform {
        let ext = session.extents();
        let c = &self.cfg;
        let target = [ext[0] * 0.5, ext[1] * c.target_y_fraction, ext[2] * 0.5];
        let dist = ext[0].max(ext[1]).max(ext[2]) * c.distance_factor;
        let yaw = c.yaw_deg.to_radians();
        let pitch = c.pitch_deg.to_radians();
        let eye = [
            target[0] + pitch.cos() * yaw.cos() * dist,
            target[1] + pitch.sin() * dist,
            target[2] + pitch.cos() * yaw.sin() * dist,
        ];
        let f = normalize3([target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]]);
        let right = normalize3(cross3(f, [0.0, 1.0, 0.0]));
        let up = cross3(right, f);
        let tan_half = (0.5 * c.fov_deg.to_radians()).tan();
        let aspect = c.width as f32 / c.height as f32;
        let sun = normalize3(c.sun_dir);
        let mut u = CameraUniform {
            eye: [eye[0], eye[1], eye[2], time],
            forward: [f[0], f[1], f[2], tan_half],
            right: [right[0], right[1], right[2], aspect],
            up: [up[0], up[1], up[2], 0.1],
            sun: [sun[0], sun[1], sun[2], c.sun_intensity],
            sun_color: [1.0, 0.86, 0.68, 220.0],
            params: [session.config.cell_size * c.sphere_radius_factor, c.foam_threshold, c.refraction_strength, 0.0],
            post: [
                session.config.cell_size * c.filter_radius_factor,
                session.config.cell_size * c.depth_falloff_factor,
                c.exposure,
                0.0,
            ],
            resolution: [c.width as f32, c.height as f32, 1.0 / c.width as f32, 1.0 / c.height as f32],
            box_min: [[0.0; 4]; MAX_RENDER_BOXES],
            box_max: [[0.0; 4]; MAX_RENDER_BOXES],
            box_color: [[0.0; 4]; MAX_RENDER_BOXES],
            extra: [self.boxes.len() as u32, 0, 0, 0],
        };
        for (i, b) in self.boxes.iter().enumerate() {
            let (mn, mx) = (
                [b[0].min(b[3]), b[1].min(b[4]), b[2].min(b[5])],
                [b[0].max(b[3]), b[1].max(b[4]), b[2].max(b[5])],
            );
            u.box_min[i] = [mn[0], mn[1], mn[2], 0.0];
            u.box_max[i] = [mx[0], mx[1], mx[2], 0.0];
            let col = self.box_colors[i];
            u.box_color[i] = [col[0], col[1], col[2], 0.0];
        }
        u
    }

    /// 渲染一帧并回读 RGBA8（sRGB 字节，自上而下紧密排列）。
    pub fn render(&mut self, session: &Session, time: f32) -> Result<Vec<u8>, String> {
        let cam = self.build_camera(session, time);
        self.state.queue.write_buffer(&self.camera_buf, 0, bytemuck::bytes_of(&cam));
        let w = self.cfg.width;
        let h = self.cfg.height;
        let mut enc = self
            .state
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("fluid-render") });
        // 1) scene
        {
            let attachments = [
                Some(wgpu::RenderPassColorAttachment {
                    view: &self.scene_color_view,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.0, g: 0.0, b: 0.0, a: 1.0 }),
                        store: wgpu::StoreOp::Store,
                    },
                }),
                Some(wgpu::RenderPassColorAttachment {
                    view: &self.scene_depth_view,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color { r: 1000.0, g: 0.0, b: 0.0, a: 0.0 }),
                        store: wgpu::StoreOp::Store,
                    },
                }),
            ];
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("fluid-render-scene"),
                color_attachments: &attachments,
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&self.pipeline_scene);
            pass.set_bind_group(0, &self.camera_bg, &[]);
            pass.draw(0..3, 0..1);
        }
        // 2) fluid depth
        {
            let attachments = [Some(wgpu::RenderPassColorAttachment {
                view: &self.fluid_depth_raw_view,
                resolve_target: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.0, g: 0.0, b: 0.0, a: 0.0 }),
                    store: wgpu::StoreOp::Store,
                },
            })];
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("fluid-render-pdepth"),
                color_attachments: &attachments,
                depth_stencil_attachment: Some(wgpu::RenderPassDepthStencilAttachment {
                    view: &self.fluid_depth_attachment_view,
                    depth_ops: Some(wgpu::Operations { load: wgpu::LoadOp::Clear(1.0), store: wgpu::StoreOp::Store }),
                    stencil_ops: None,
                }),
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&self.pipeline_particle_depth);
            pass.set_bind_group(0, &self.camera_bg, &[]);
            pass.set_bind_group(1, &self.particle_bg, &[]);
            pass.draw(0..6, 0..session.active as u32);
        }
        // 3) thickness + foam
        {
            let attachments = [Some(wgpu::RenderPassColorAttachment {
                view: &self.thickness_view,
                resolve_target: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.0, g: 0.0, b: 0.0, a: 0.0 }),
                    store: wgpu::StoreOp::Store,
                },
            })];
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("fluid-render-pthick"),
                color_attachments: &attachments,
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&self.pipeline_particle_thickness);
            pass.set_bind_group(0, &self.camera_bg, &[]);
            pass.set_bind_group(1, &self.particle_bg, &[]);
            pass.draw(0..6, 0..session.active as u32);
        }
        // 4) blur X / Y
        for (label, pipeline, view, bg) in [
            ("fluid-render-blurx", &self.pipeline_blur_x, &self.fluid_blur_x_view, &self.blur_x_bg),
            ("fluid-render-blury", &self.pipeline_blur_y, &self.fluid_blur_y_view, &self.blur_y_bg),
        ] {
            let attachments = [Some(wgpu::RenderPassColorAttachment {
                view,
                resolve_target: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.0, g: 0.0, b: 0.0, a: 0.0 }),
                    store: wgpu::StoreOp::Store,
                },
            })];
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some(label),
                color_attachments: &attachments,
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(pipeline);
            pass.set_bind_group(0, &self.camera_bg, &[]);
            pass.set_bind_group(1, bg, &[]);
            pass.draw(0..3, 0..1);
        }
        // 5) composite → final LDR
        {
            let attachments = [Some(wgpu::RenderPassColorAttachment {
                view: &self.final_view,
                resolve_target: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Clear(wgpu::Color { r: 0.0, g: 0.0, b: 0.0, a: 1.0 }),
                    store: wgpu::StoreOp::Store,
                },
            })];
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("fluid-render-composite"),
                color_attachments: &attachments,
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&self.pipeline_composite);
            pass.set_bind_group(0, &self.camera_bg, &[]);
            pass.set_bind_group(1, &self.composite_bg, &[]);
            pass.draw(0..3, 0..1);
        }
        // 6) copy final → readback
        enc.copy_texture_to_buffer(
            wgpu::TexelCopyTextureInfo {
                texture: &self.final_texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            wgpu::TexelCopyBufferInfo {
                buffer: &self.readback,
                layout: wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(self.padded_row),
                    rows_per_image: Some(h),
                },
            },
            wgpu::Extent3d { width: w, height: h, depth_or_array_layers: 1 },
        );
        self.state.queue.submit(Some(enc.finish()));
        let slice = self.readback.slice(..);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| {
            let _ = tx.send(r);
        });
        let _ = self.state.device.poll(wgpu::Maintain::Wait);
        let map_res = rx.recv().map_err(|_| "readback channel closed".to_string())?;
        map_res.map_err(|e| format!("readback map failed: {e}"))?;
        let data = slice.get_mapped_range().to_vec();
        self.readback.unmap();
        let row_bytes = (w * 4) as usize;
        let mut out = Vec::with_capacity(row_bytes * h as usize);
        for y in 0..h as usize {
            let start = y * self.padded_row as usize;
            out.extend_from_slice(&data[start..start + row_bytes]);
        }
        if session.error_flag() {
            return Err("GPU error during rendering (see stderr)".into());
        }
        Ok(out)
    }
}

fn cross3(a: [f32; 3], b: [f32; 3]) -> [f32; 3] {
    [
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    ]
}

fn normalize3(v: [f32; 3]) -> [f32; 3] {
    let l = (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt();
    if l > 1e-12 { [v[0] / l, v[1] / l, v[2] / l] } else { [0.0, 0.0, -1.0] }
}
