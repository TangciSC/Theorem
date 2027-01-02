//! GPU 流体求解后端（wgpu compute）：3D MAC 网格 PIC/FLIP。
//!
//! 设计要点：
//! - 单个 `step` 内的全部子步、全部 kernel 在一次 compute pass 中提交（一次 submit）；
//! - P2G 使用三线性权重 + 16.16 定点整数 atomicAdd（WGSL 无 f32 原子）：整数加法可交换，
//!   因此累加结果与原子执行顺序无关，运行逐位确定；
//! - 压力投影：自由表面（AIR 单元 p=0）+ 固体单元 Neumann 边界；红黑 SOR，原地更新；
//! - 固体障碍：把世界 AABB 体素化到网格单元（外圈一层也标记为固体，形成封闭水槽）；
//!   粒子进入固体单元时沿最近可离开面推出并清零法向速度；
//! - FLIP/PIC 混合（默认 0.97 FLIP）+ RK2 中点平流 + 速度钳制；
//! - 每粒子 foam（`vel.w`）：自由表面附近高速粒子生成、按 `foam_decay` 衰减；
//! - `read_frame` 回读粒子（位置/速度/泡沫）与最大速度；渲染可直接用 GPU 缓冲。
//!
//! 该 crate 独立于 `cloth_gpu`（各自持有 wgpu 设备/管线），FFI 层按需封装。

mod shader {
    pub const FLUID: &str = include_str!("shaders/fluid.wgsl");
}

pub mod render;

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use wgpu::util::DeviceExt;

pub const BACKEND_VULKAN: i32 = 2;
pub const BACKEND_DX12: i32 = 3;
pub const BACKEND_GL: i32 = 4;

/// 持久水花/飞沫槽位数量（必须为 2 的幂，供环形分配位掩码使用）。
pub const SPRAY_CAPACITY: usize = 8192;
/// 每步最多输出给渲染的水花/飞沫粒子数量（需与 Java FluidScene.SPRAY_CAPACITY 同步）。
pub const SPRAY_OUT_CAPACITY: usize = 4096;
/// 水花发射/运动参数（内部默认；对主水体确定性与物理无影响）。
const SPRAY_THRESHOLD: f32 = 2.2;
const SPRAY_EMIT_RATE: f32 = 1.8;
const SPRAY_DRAG: f32 = 1.0;
const SPRAY_LIFE_MIN: f32 = 0.7;
const SPRAY_LIFE_MAX: f32 = 1.5;
const SPRAY_SIZE_FACTOR_MIN: f32 = 0.18;
const SPRAY_SIZE_FACTOR_MAX: f32 = 0.38;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Backend {
    Vulkan,
    Dx12,
    Gl,
}

impl Backend {
    pub fn name(self) -> &'static str {
        match self {
            Backend::Vulkan => "vulkan",
            Backend::Dx12 => "dx12",
            Backend::Gl => "gl",
        }
    }

    fn wgpu_backends(self) -> wgpu::Backends {
        match self {
            Backend::Vulkan => wgpu::Backends::VULKAN,
            Backend::Dx12 => wgpu::Backends::DX12,
            Backend::Gl => wgpu::Backends::GL,
        }
    }

    /// 0 关闭；1 自动（Vulkan→DX12→GL）；2/3/4 强制对应后端。
    pub fn chain(mode: i32) -> Vec<Backend> {
        match mode {
            2 => vec![Backend::Vulkan],
            3 => vec![Backend::Dx12],
            4 => vec![Backend::Gl],
            1 => vec![Backend::Vulkan, Backend::Dx12, Backend::Gl],
            _ => Vec::new(),
        }
    }
}

/// 求解参数。坐标全部为“流体本地坐标”（域左下前角为原点），域尺寸 = `nx*h × ny*h × nz*h`。
#[derive(Clone, Debug)]
pub struct FluidConfig {
    pub nx: u32,
    pub ny: u32,
    pub nz: u32,
    /// 粒子缓冲容量（>= 初始粒子数）；当前活跃粒子数 = 初始粒子数。
    pub capacity: u32,
    /// 网格单元边长（方块/世界格）。
    pub cell_size: f32,
    pub gravity: [f32; 3],
    pub wind: [f32; 3],
    /// 运动粘度（单元²/秒；0 关闭显式扩散）。
    pub viscosity: f32,
    /// FLIP 比例 0..1（1 = 纯 FLIP；0.97 保留细节同时抑制噪声累积）。
    pub flip_ratio: f32,
    /// 每个子步的红黑 SOR 压力迭代次数（一次迭代 = red + black 两个 dispatch）。
    pub pressure_iterations: u32,
    /// SOR 超松弛因子（1 = Gauss-Seidel；1.7–1.9 通常更快）。
    pub sor_omega: f32,
    /// 静止密度（每单元粒子权重和；常规晶格 seeding 约 1.0）。
    pub rest_density: f32,
    /// 体积漂移修正增益（>0 抑制压缩导致的体积损失；0 关闭）。
    pub density_correction: f32,
    /// 粒子速度上限（同时限制 P2G 定点累加范围）。
    pub max_speed: f32,
    /// 每次 `step` 拆分的子步数（CFL 稳定由调用方按 h/max_speed 选择；默认 2）。
    pub substeps: u32,
    pub foam_threshold: f32,
    pub foam_gain: f32,
    pub foam_decay: f32,
    /// 粒子距固体壁面的最小距离（以 h 为单位，默认 0.04）。
    pub wall_margin_h: f32,
}

impl Default for FluidConfig {
    fn default() -> Self {
        Self {
            nx: 64,
            ny: 48,
            nz: 48,
            capacity: 131_072,
            cell_size: 0.25,
            gravity: [0.0, -9.81, 0.0],
            wind: [0.0, 0.0, 0.0],
            viscosity: 0.0,
            flip_ratio: 0.97,
            pressure_iterations: 40,
            sor_omega: 1.7,
            rest_density: 1.0,
            density_correction: 0.25,
            max_speed: 20.0,
            substeps: 2,
            foam_threshold: 3.5,
            foam_gain: 0.10,
            foam_decay: 0.90,
            wall_margin_h: 0.04,
        }
    }
}

impl FluidConfig {
    pub fn extents(&self) -> [f32; 3] {
        [
            self.nx as f32 * self.cell_size,
            self.ny as f32 * self.cell_size,
            self.nz as f32 * self.cell_size,
        ]
    }

    /// 基本合法性检查（尺寸/参数范围/容量）。
    pub fn validate(&self) -> Result<(), String> {
        if self.nx < 4 || self.ny < 4 || self.nz < 4 {
            return Err("grid dimensions must each be >= 4".into());
        }
        // 不设网格单元数/粒子容量的人工上限：实际约束来自设备/主机内存。
        // 下面仍保留 32-bit 索引与数值有限性等结构性校验。
        if self.capacity == 0 {
            return Err("capacity must be >= 1".into());
        }
        if !(self.cell_size.is_finite() && self.cell_size > 0.0) {
            return Err("cell_size must be finite and > 0".into());
        }
        if !(self.flip_ratio.is_finite() && (0.0..=1.0).contains(&self.flip_ratio)) {
            return Err("flip_ratio must be in 0..=1".into());
        }
        if !(self.sor_omega.is_finite() && self.sor_omega > 0.0 && self.sor_omega < 2.0) {
            return Err("sor_omega must be in (0, 2)".into());
        }
        if !(self.max_speed.is_finite() && self.max_speed > 0.0) {
            return Err("max_speed must be finite and > 0".into());
        }
        if self.substeps == 0 || self.substeps > 32 {
            return Err("substeps must be in 1..=32".into());
        }
        if self.pressure_iterations > 512 {
            return Err("pressure_iterations must be <= 512".into());
        }
        for (name, v) in [
            ("gravity", self.gravity),
            ("wind", self.wind),
        ] {
            if !v.iter().all(|x| x.is_finite()) {
                return Err(format!("{name} must be finite"));
            }
        }
        if !self.rest_density.is_finite() || self.rest_density < 0.0 {
            return Err("rest_density must be finite and >= 0".into());
        }
        if !self.viscosity.is_finite() || self.viscosity < 0.0 {
            return Err("viscosity must be finite and >= 0".into());
        }
        if !self.foam_threshold.is_finite() || !self.foam_gain.is_finite() || !self.foam_decay.is_finite() {
            return Err("foam parameters must be finite".into());
        }
        if !self.foam_gain.is_finite() || self.foam_gain < 0.0 || !(0.0..=1.0).contains(&self.foam_decay) {
            return Err("foam_gain must be >= 0 and foam_decay in 0..=1".into());
        }
        if !self.wall_margin_h.is_finite() || self.wall_margin_h < 0.0 || self.wall_margin_h >= 0.5 {
            return Err("wall_margin_h must be in [0, 0.5)".into());
        }
        Ok(())
    }
}

/// 一帧回读结果：只包含活跃粒子。
#[derive(Clone, Debug)]
pub struct FluidFrame {
    pub count: usize,
    /// 3*count：本地坐标 x,y,z。
    pub positions: Vec<f32>,
    /// 3*count：本地坐标 vx,vy,vz。
    pub velocities: Vec<f32>,
    /// count：泡沫 0..1。
    pub foam: Vec<f32>,
    pub max_speed: f32,
}

/// 紧凑渲染回读帧：只含渲染需要的字段，避免回读速度/旧布局。
#[derive(Clone, Debug)]
pub struct RenderFrame {
    pub count: usize,
    /// 4*count：x,y,z,foam（本地坐标）。
    pub positions: Vec<f32>,
    /// 4*spray_count：x,y,z,size（本地坐标，size 为世界半径）。
    pub spray: Vec<f32>,
    pub spray_count: usize,
    pub max_speed: f32,
}

#[derive(Clone, Debug)]
pub struct SessionStats {
    pub backend: &'static str,
    pub particles: usize,
    pub capacity: usize,
    pub grid: [u32; 3],
    pub cells: u64,
    pub pressure_iterations: u32,
    pub substeps: u32,
}

const ACC_STRIDE: usize = 8;
/// wgpu 保证/常见的单轴 compute 工作组上限；更大的一维工作量拆成 2D dispatch。
const MAX_WORKGROUPS_PER_DIM: u32 = 65_535;
/// stats[0]=最大速度；stats[5]=本步水花输出数；其余保留。
const STATS_WORDS: usize = 16;
/// 绑定点数：0 uniform，1..=15 storage（8=solid 只读；12..=15 水花缓冲）。
const BINDING_COUNT: u32 = 16;
const SOLID_BINDING: u32 = 8;

struct State {
    device: wgpu::Device,
    queue: wgpu::Queue,
    bind_layout: wgpu::BindGroupLayout,
    clear_grid: wgpu::ComputePipeline,
    p2g: wgpu::ComputePipeline,
    normalize_grid: wgpu::ComputePipeline,
    apply_forces: wgpu::ComputePipeline,
    diffuse: wgpu::ComputePipeline,
    copy_tmp_to_grid: wgpu::ComputePipeline,
    divergence: wgpu::ComputePipeline,
    rb_red: wgpu::ComputePipeline,
    rb_black: wgpu::ComputePipeline,
    project: wgpu::ComputePipeline,
    g2p: wgpu::ComputePipeline,
    update_foam: wgpu::ComputePipeline,
    update_spray: wgpu::ComputePipeline,
    emit_spray: wgpu::ComputePipeline,
    error_flag: Arc<AtomicBool>,
}

impl State {
    fn new(backend: Backend) -> Option<State> {
        let instance = wgpu::Instance::new(&wgpu::InstanceDescriptor {
            backends: backend.wgpu_backends(),
            ..Default::default()
        });
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            compatible_surface: None,
            force_fallback_adapter: false,
        }))?;
        let limits = adapter.limits();
        let (device, queue) = pollster::block_on(adapter.request_device(
            &wgpu::DeviceDescriptor {
                label: Some("fluid_gpu"),
                required_features: wgpu::Features::empty(),
                required_limits: limits.clone(),
                ..Default::default()
            },
            None,
        ))
        .ok()?;
        let error_flag = Arc::new(AtomicBool::new(false));
        {
            let flag = error_flag.clone();
            device.on_uncaptured_error(Box::new(move |e| {
                flag.store(true, Ordering::Relaxed);
                eprintln!("[fluid_gpu] wgpu error: {e}");
            }));
        }
        device.push_error_scope(wgpu::ErrorFilter::Validation);
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("fluid_gpu-fluid"),
            source: wgpu::ShaderSource::Wgsl(shader::FLUID.into()),
        });
        let mut entries = Vec::with_capacity(BINDING_COUNT as usize);
        entries.push(wgpu::BindGroupLayoutEntry {
            binding: 0,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Buffer {
                ty: wgpu::BufferBindingType::Uniform,
                has_dynamic_offset: false,
                min_binding_size: None,
            },
            count: None,
        });
        for binding in 1..BINDING_COUNT {
            entries.push(wgpu::BindGroupLayoutEntry {
                binding,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Storage { read_only: binding == SOLID_BINDING },
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            });
        }
        let bind_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("fluid_gpu-bgl"),
            entries: &entries,
        });
        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("fluid_gpu-pl"),
            bind_group_layouts: &[&bind_layout],
            push_constant_ranges: &[],
        });
        let make = |entry: &'static str| -> wgpu::ComputePipeline {
            device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some(entry),
                layout: Some(&pipeline_layout),
                module: &shader,
                entry_point: Some(entry),
                compilation_options: Default::default(),
                cache: None,
            })
        };
        let clear_grid = make("clear_grid");
        let p2g = make("p2g");
        let normalize_grid = make("normalize_grid");
        let apply_forces = make("apply_forces");
        let diffuse = make("diffuse");
        let copy_tmp_to_grid = make("copy_tmp_to_grid");
        let divergence = make("divergence");
        let rb_red = make("rb_red");
        let rb_black = make("rb_black");
        let project = make("project");
        let g2p = make("g2p");
        let update_foam = make("update_foam");
        let update_spray = make("update_spray");
        let emit_spray = make("emit_spray");
        let err = pollster::block_on(device.pop_error_scope());
        if let Some(e) = err {
            eprintln!("[fluid_gpu] backend {} init failed: {e}", backend.name());
            return None;
        }
        Some(State {
            device,
            queue,
            bind_layout,
            clear_grid,
            p2g,
            normalize_grid,
            apply_forces,
            diffuse,
            copy_tmp_to_grid,
            divergence,
            rb_red,
            rb_black,
            project,
            g2p,
            update_foam,
            update_spray,
            emit_spray,
            error_flag,
        })
    }
}

fn states() -> &'static Mutex<HashMap<Backend, Option<Arc<State>>>> {
    static STATES: OnceLock<Mutex<HashMap<Backend, Option<Arc<State>>>>> = OnceLock::new();
    STATES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn get_state(backend: Backend) -> Option<Arc<State>> {
    let mut map = states().lock().ok()?;
    if let Some(entry) = map.get(&backend) {
        return entry.clone();
    }
    let state = State::new(backend).map(Arc::new);
    map.insert(backend, state.clone());
    state
}

#[repr(C)]
#[derive(Clone, Copy, Debug, bytemuck::Pod, bytemuck::Zeroable)]
struct GpuParams {
    dims: [u32; 4],
    grid: [f32; 4],
    gravity: [f32; 4],
    wind: [f32; 4],
    p0: [f32; 4],
    p1: [f32; 4],
    p2: [f32; 4],
    push: [f32; 4],
    push_vel: [f32; 4],
    extents: [f32; 4],
    spray0: [f32; 4],
    spray1: [f32; 4],
    spray2: [u32; 4],
    /// dispatch.x/y 为节点/粒子 2D 调度的行跨度（工作组数 × 64）。
    dispatch: [u32; 4],
}

/// 把一维工作组数拆成 x/y 均不超过单轴上限的 2D dispatch。
/// 返回 `([x, y], 行跨度)`；WGSL 用 `id.x + id.y * 行跨度` 还原线性索引。
fn dispatch_2d(groups: u32) -> ([u32; 2], u32) {
    let x = groups.min(MAX_WORKGROUPS_PER_DIM).max(1);
    let y = groups.div_ceil(x);
    debug_assert!(y <= MAX_WORKGROUPS_PER_DIM);
    ([x, y], x * 64)
}

/// 把一个世界 AABB 列表（每 6 个 f32：min xyz, max xyz；本地坐标）体素化到 solid 单元掩码。
/// 外圈一层单元始终为 solid（封闭水槽），返回长度为 numNodes 的掩码（仅有效单元被置位）。
pub fn build_solid_mask(
    nx: u32,
    ny: u32,
    nz: u32,
    h: f32,
    boxes: &[f32],
) -> Vec<u32> {
    try_build_solid_mask(nx, ny, nz, h, boxes).expect("solid mask allocation failed")
}

/// 可失败版本：大网格下掩码可达数百 MB，分配失败返回错误而不是中止进程。
fn try_build_solid_mask(
    nx: u32,
    ny: u32,
    nz: u32,
    h: f32,
    boxes: &[f32],
) -> Result<Vec<u32>, String> {
    let nn128 = (nx as u128 + 1) * (ny as u128 + 1) * (nz as u128 + 1);
    if nn128 > u32::MAX as u128 {
        return Err(format!("grid node count {nn128} exceeds 32-bit index range"));
    }
    let nn = nn128 as usize;
    let mut mask = Vec::new();
    mask.try_reserve_exact(nn)
        .map_err(|_| format!("out of memory allocating solid mask ({nn} nodes)"))?;
    mask.resize(nn, 0u32);
    let nxf = (nx + 1) as usize;
    let nyf = (ny + 1) as usize;
    let node = |i: usize, j: usize, k: usize| i + nxf * (j + nyf * k);
    // 外圈
    for i in 0..nx as usize {
        for j in 0..ny as usize {
            for k in 0..nz as usize {
                if i == 0 || j == 0 || k == 0 || i + 1 == nx as usize || j + 1 == ny as usize || k + 1 == nz as usize {
                    mask[node(i, j, k)] = 1;
                }
            }
        }
    }
    let inv = 1.0 / h;
    let mut idx = 0usize;
    while idx + 6 <= boxes.len() {
        let b = &boxes[idx..idx + 6];
        idx += 6;
        if !b.iter().all(|x| x.is_finite()) {
            continue;
        }
        let (mnx, mny, mnz) = (b[0].min(b[3]), b[1].min(b[4]), b[2].min(b[5]));
        let (mxx, mxy, mxz) = (b[0].max(b[3]), b[1].max(b[4]), b[2].max(b[5]));
        if mxx - mnx < 1e-6 || mxy - mny < 1e-6 || mxz - mnz < 1e-6 {
            continue;
        }
        let i0 = ((mnx * inv).floor() as i64).max(0);
        let j0 = ((mny * inv).floor() as i64).max(0);
        let k0 = ((mnz * inv).floor() as i64).max(0);
        let i1 = ((mxx * inv).ceil() as i64 - 1).min(nx as i64 - 1);
        let j1 = ((mxy * inv).ceil() as i64 - 1).min(ny as i64 - 1);
        let k1 = ((mxz * inv).ceil() as i64 - 1).min(nz as i64 - 1);
        if i0 > i1 || j0 > j1 || k0 > k1 {
            continue;
        }
        for i in i0..=i1 {
            for j in j0..=j1 {
                for k in k0..=k1 {
                    // 只标记与盒体内部有正重叠的单元（贴面不标记）。
                    let cx0 = i as f32 * h;
                    let cy0 = j as f32 * h;
                    let cz0 = k as f32 * h;
                    let cx1 = cx0 + h;
                    let cy1 = cy0 + h;
                    let cz1 = cz0 + h;
                    let ox = (mxx.min(cx1) - mnx.max(cx0)).max(0.0);
                    let oy = (mxy.min(cy1) - mny.max(cy0)).max(0.0);
                    let oz = (mxz.min(cz1) - mnz.max(cz0)).max(0.0);
                    if ox > 1e-5 && oy > 1e-5 && oz > 1e-5 {
                        mask[node(i as usize, j as usize, k as usize)] = 1;
                    }
                }
            }
        }
    }
    Ok(mask)
}

fn valid_boxes(boxes: &[f32]) -> Result<usize, String> {
    if boxes.len() % 6 != 0 {
        return Err("solid boxes must be a multiple of 6 floats".into());
    }
    for (bi, b) in boxes.chunks_exact(6).enumerate() {
        if !b.iter().all(|x| x.is_finite()) {
            return Err(format!("solid box {bi} has non-finite values"));
        }
    }
    Ok(boxes.len() / 6)
}

/// 一个持久化流体会话：拓扑（网格/固体/容量）固定，粒子数固定为初始粒子数。
pub struct Session {
    state: Arc<State>,
    config: FluidConfig,
    active: usize,
    extents: [f32; 3],
    solid_mask: Vec<u32>,
    num_nodes: u32,
    node_wg: [u32; 2],
    particle_wg: [u32; 2],
    node_stride: u32,
    particle_stride: u32,
    params: wgpu::Buffer,
    pos: wgpu::Buffer,
    vel: wgpu::Buffer,
    accum: wgpu::Buffer,
    grid: wgpu::Buffer,
    grid_prev: wgpu::Buffer,
    grid_tmp: wgpu::Buffer,
    cell_class: wgpu::Buffer,
    solid: wgpu::Buffer,
    pressure: wgpu::Buffer,
    rhs: wgpu::Buffer,
    stats: wgpu::Buffer,
    spray_pos: wgpu::Buffer,
    spray_vel: wgpu::Buffer,
    spray_out: wgpu::Buffer,
    spray_meta: wgpu::Buffer,
    staging_pos: wgpu::Buffer,
    staging_vel: wgpu::Buffer,
    staging_stats: wgpu::Buffer,
    staging_spray: wgpu::Buffer,
    bind_group: wgpu::BindGroup,
    last_max_speed: f32,
    push_sphere: [f32; 4],
    push_velocity: [f32; 4],
    spray_seed: u32,
    pub backend: &'static str,
}

impl Session {
    /// 创建会话。`initial_positions` 为本地坐标 xyz 扁平数组（3 的倍数）；`solid_boxes` 为
    /// 本地坐标 AABB（6 个 f32 一组）。`gpu_mode`：1 自动，2 Vulkan，3 DX12，4 GL。
    pub fn new(
        config: FluidConfig,
        initial_positions: &[f32],
        solid_boxes: &[f32],
        gpu_mode: i32,
    ) -> Result<Self, String> {
        config.validate()?;
        valid_boxes(solid_boxes)?;
        if initial_positions.len() % 3 != 0 {
            return Err("initial_positions length must be a multiple of 3".into());
        }
        let active = initial_positions.len() / 3;
        if active == 0 {
            return Err("initial_positions must not be empty".into());
        }
        if active > config.capacity as usize {
            return Err(format!(
                "initial particle count {active} exceeds capacity {}",
                config.capacity
            ));
        }
        if config.capacity as usize > u32::MAX as usize {
            return Err("particle capacity exceeds 32-bit range".into());
        }
        let extents = config.extents();
        let h = config.cell_size;
        let margin = h * config.wall_margin_h;
        let cap4 = (config.capacity as usize)
            .checked_mul(4)
            .ok_or_else(|| "particle buffer size overflow".to_string())?;
        let mut pos_data = Vec::new();
        pos_data
            .try_reserve_exact(cap4)
            .map_err(|_| format!("out of memory allocating particle data ({cap4} f32)"))?;
        pos_data.resize(cap4, 0.0f32);
        for i in 0..active {
            let x = initial_positions[i * 3];
            let y = initial_positions[i * 3 + 1];
            let z = initial_positions[i * 3 + 2];
            if !(x.is_finite() && y.is_finite() && z.is_finite()) {
                return Err(format!("initial particle {i} has non-finite position"));
            }
            // 夹到流体内部（外层 solid 单元之内），防止初始即卡在固体里。
            let cx = x.clamp(h + margin, extents[0] - h - margin);
            let cy = y.clamp(h + margin, extents[1] - h - margin);
            let cz = z.clamp(h + margin, extents[2] - h - margin);
            pos_data[i * 4] = cx;
            pos_data[i * 4 + 1] = cy;
            pos_data[i * 4 + 2] = cz;
            pos_data[i * 4 + 3] = 1.0;
        }
        let nodes128 = (config.nx as u128 + 1)
            * (config.ny as u128 + 1)
            * (config.nz as u128 + 1);
        if nodes128 > u32::MAX as u128 {
            return Err(format!(
                "grid node count {nodes128} exceeds 32-bit index range (reduce cells or enlarge cell size)"
            ));
        }
        let num_nodes = nodes128 as usize;
        let (node_wg, node_stride) = dispatch_2d((num_nodes as u32).div_ceil(64));
        let (particle_wg, particle_stride) = dispatch_2d((active as u32).div_ceil(64));
        // 2D dispatch 会把最后一个工作组补齐到 64 个索引；确认补齐后的偏移仍在 u32 内，
        // 避免极大网格在 WGSL 的 u32 线性索引里回绕到低地址。
        let node_span = node_wg[0] as u64 * node_wg[1] as u64 * 64;
        if node_span > u32::MAX as u64 {
            return Err(format!(
                "grid node count {num_nodes} exceeds 32-bit dispatch index range (reduce cells or enlarge cell size)"
            ));
        }
        let particle_span = particle_wg[0] as u64 * particle_wg[1] as u64 * 64;
        if particle_span > u32::MAX as u64 {
            return Err("particle count exceeds 32-bit dispatch index range".into());
        }
        let solid_mask = try_build_solid_mask(config.nx, config.ny, config.nz, h, solid_boxes)?;

        // 选后端
        let mut state_opt = None;
        let mut last_err = String::from("no GPU backend available");
        for backend in Backend::chain(gpu_mode) {
            match get_state(backend) {
                Some(s) => {
                    state_opt = Some(s);
                    break;
                }
                None => {
                    last_err = format!("backend {} unavailable", backend.name());
                }
            }
        }
        let state = state_opt.ok_or(last_err)?;
        let d = &state.device;

        let storage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST;
        let storage_src = storage | wgpu::BufferUsages::COPY_SRC;
        let mk = |label: &'static str, contents: &[u8], usage: wgpu::BufferUsages| -> wgpu::Buffer {
            d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents,
                usage,
            })
        };
        let params = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-params"),
            size: std::mem::size_of::<GpuParams>() as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let pos = mk(
            "fluid-pos",
            bytemuck::cast_slice(&pos_data),
            storage_src,
        );
        // GPU 缓冲由 WebGPU 规范保证零初始化，避免为速度缓冲再分配一份容量×16B 的主机内存。
        let vel = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-vel"),
            size: (config.capacity as u64)
                .checked_mul(16)
                .ok_or_else(|| "particle velocity buffer size overflow".to_string())?,
            usage: storage_src,
            mapped_at_creation: false,
        });
        let accum = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-accum"),
            size: (num_nodes * ACC_STRIDE * 4) as u64,
            usage: storage,
            mapped_at_creation: false,
        });
        let mk_nodes = |label: &'static str| -> wgpu::Buffer {
            d.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: (num_nodes * 16) as u64,
                usage: storage,
                mapped_at_creation: false,
            })
        };
        let grid = mk_nodes("fluid-grid");
        let grid_prev = mk_nodes("fluid-grid-prev");
        let grid_tmp = mk_nodes("fluid-grid-tmp");
        let cell_class = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-cell-class"),
            size: (num_nodes * 4) as u64,
            usage: storage,
            mapped_at_creation: false,
        });
        let solid = mk("fluid-solid", bytemuck::cast_slice(&solid_mask), storage);
        let mk_scalar = |label: &'static str| -> wgpu::Buffer {
            d.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: (num_nodes * 4) as u64,
                usage: storage,
                mapped_at_creation: false,
            })
        };
        let pressure = mk_scalar("fluid-pressure");
        let rhs = mk_scalar("fluid-rhs");
        let stats = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-stats"),
            size: (STATS_WORDS * 4) as u64,
            usage: storage_src,
            mapped_at_creation: false,
        });
        // 次级水花/飞沫缓冲：持久环形槽 + 本步输出快照 + 环形游标。
        let spray_pos = mk(
            "fluid-spray-pos",
            &vec![0u8; SPRAY_CAPACITY * 16],
            storage,
        );
        let spray_vel = mk(
            "fluid-spray-vel",
            &vec![0u8; SPRAY_CAPACITY * 16],
            storage,
        );
        let spray_out = mk(
            "fluid-spray-out",
            &vec![0u8; SPRAY_OUT_CAPACITY * 16],
            storage_src,
        );
        let spray_meta = mk("fluid-spray-meta", &[0u8; 16], storage);
        let staging_pos = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-staging-pos"),
            size: (config.capacity as usize * 16) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let staging_vel = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-staging-vel"),
            size: (config.capacity as usize * 16) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let staging_stats = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-staging-stats"),
            size: (STATS_WORDS * 4) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let staging_spray = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("fluid-staging-spray"),
            size: (SPRAY_OUT_CAPACITY * 16) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let bind_group = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("fluid-bg"),
            layout: &state.bind_layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: pos.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: vel.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: accum.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: grid.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 5, resource: grid_prev.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 6, resource: grid_tmp.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 7, resource: cell_class.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 8, resource: solid.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 9, resource: pressure.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 10, resource: rhs.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 11, resource: stats.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 12, resource: spray_pos.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 13, resource: spray_vel.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 14, resource: spray_out.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 15, resource: spray_meta.as_entire_binding() },
            ],
        });
        let backend_name = Backend::chain(gpu_mode)
            .into_iter()
            .find(|b| {
                // 找出实际成功的那个后端：State 里没有保存名字，按相同指针匹配缓存。
                get_state(*b).map(|s| Arc::ptr_eq(&s, &state)).unwrap_or(false)
            })
            .map(|b| b.name())
            .unwrap_or("unknown");
        Ok(Session {
            state,
            config: config.clone(),
            active,
            extents,
            solid_mask,
            num_nodes: num_nodes as u32,
            node_wg,
            particle_wg,
            node_stride,
            particle_stride,
            params,
            pos,
            vel,
            accum,
            grid,
            grid_prev,
            grid_tmp,
            cell_class,
            solid,
            pressure,
            rhs,
            stats,
            spray_pos,
            spray_vel,
            spray_out,
            spray_meta,
            staging_pos,
            staging_vel,
            staging_stats,
            staging_spray,
            bind_group,
            last_max_speed: 0.0,
            push_sphere: [0.0; 4],
            push_velocity: [0.0; 4],
            spray_seed: 0,
            backend: backend_name,
        })
    }

    pub fn stats(&self) -> SessionStats {
        SessionStats {
            backend: self.backend,
            particles: self.active,
            capacity: self.config.capacity as usize,
            grid: [self.config.nx, self.config.ny, self.config.nz],
            cells: self.config.nx as u64 * self.config.ny as u64 * self.config.nz as u64,
            pressure_iterations: self.config.pressure_iterations,
            substeps: self.config.substeps,
        }
    }

    pub fn config(&self) -> &FluidConfig {
        &self.config
    }

    /// 可变参数访问（仅用于更新不会改变网格/缓冲布局的动力学参数：重力、风、粘度、
    /// FLIP 比例、迭代/子步、泡沫、最大速度等；不要改 nx/ny/nz/capacity/cell_size）。
    pub fn config_mut(&mut self) -> &mut FluidConfig {
        &mut self.config
    }

    pub fn extents(&self) -> [f32; 3] {
        self.extents
    }

    /// 只读固体掩码（与网格节点同布局；仅有效单元有值）。
    pub fn solid_mask(&self) -> &[u32] {
        &self.solid_mask
    }

    /// 本地坐标某点是否位于固体单元。
    pub fn is_solid_at(&self, p: [f32; 3]) -> bool {
        let h = self.config.cell_size;
        let i = (p[0] / h).floor();
        let j = (p[1] / h).floor();
        let k = (p[2] / h).floor();
        if i < 0.0 || j < 0.0 || k < 0.0 {
            return true;
        }
        let (i, j, k) = (i as u32, j as u32, k as u32);
        if i >= self.config.nx || j >= self.config.ny || k >= self.config.nz {
            return true;
        }
        let nxf = self.config.nx + 1;
        let nyf = self.config.ny + 1;
        let idx = (i + nxf * (j + nyf * k)) as usize;
        self.solid_mask.get(idx).copied().unwrap_or(1) != 0
    }

    /// 设置交互推球（本地坐标；半径 <= 0 关闭）。
    pub fn set_push_sphere(&mut self, center: [f32; 3], radius: f32, velocity: [f32; 3], strength: f32) {
        self.push_sphere = [center[0], center[1], center[2], radius.max(0.0)];
        self.push_velocity = [velocity[0], velocity[1], velocity[2], strength.clamp(0.0, 1.0)];
    }

    fn make_params(&self, sub_dt: f32, full_dt: f32, seed: u32) -> GpuParams {
        let h = self.config.cell_size;
        GpuParams {
            dims: [self.config.nx, self.config.ny, self.config.nz, self.active as u32],
            grid: [self.config.cell_size, 1.0 / self.config.cell_size, sub_dt, self.config.flip_ratio],
            gravity: [self.config.gravity[0], self.config.gravity[1], self.config.gravity[2], 0.0],
            wind: [self.config.wind[0], self.config.wind[1], self.config.wind[2], 0.0],
            p0: [
                self.config.viscosity,
                self.config.sor_omega,
                self.config.rest_density,
                self.config.density_correction,
            ],
            p1: [
                self.config.max_speed,
                self.config.foam_threshold,
                self.config.foam_gain,
                self.config.foam_decay,
            ],
            p2: [
                self.config.cell_size * self.config.wall_margin_h,
                0.0,
                0.0,
                0.0,
            ],
            push: self.push_sphere,
            push_vel: self.push_velocity,
            extents: [self.extents[0], self.extents[1], self.extents[2], 0.0],
            spray0: [SPRAY_THRESHOLD, full_dt, SPRAY_DRAG, SPRAY_EMIT_RATE],
            spray1: [
                h * SPRAY_SIZE_FACTOR_MIN,
                h * SPRAY_SIZE_FACTOR_MAX,
                SPRAY_LIFE_MIN,
                SPRAY_LIFE_MAX,
            ],
            spray2: [
                SPRAY_CAPACITY as u32,
                SPRAY_OUT_CAPACITY as u32,
                seed,
                0,
            ],
            dispatch: [self.node_stride, self.particle_stride, 0, 0],
        }
    }

    fn check_error(&self) -> Result<(), String> {
        if self.state.error_flag.swap(false, Ordering::Relaxed) {
            return Err("GPU validation/execution error (see stderr)".into());
        }
        Ok(())
    }

    /// 在 GPU 上推进一步（含 `substeps` 个子步、一次提交）。不读回；需渲染/回读时调用
    /// [`Session::read_frame`]。`dt` 为本次调用代表的模拟时间（1/60 等）。
    pub fn step(&mut self, dt: f32) -> Result<(), String> {
        self.check_error()?;
        if !(dt.is_finite() && dt > 0.0) {
            return Err("dt must be finite and > 0".into());
        }
        let substeps = self.config.substeps.max(1);
        let sub_dt = dt / substeps as f32;
        self.spray_seed = self.spray_seed.wrapping_add(1);
        let params = self.make_params(sub_dt, dt, self.spray_seed);
        self.state
            .queue
            .write_buffer(&self.params, 0, bytemuck::bytes_of(&params));
        // 清 stats（max speed 等）
        self.state
            .queue
            .write_buffer(&self.stats, 0, bytemuck::cast_slice::<u32, u8>(&[0u32; STATS_WORDS]));
        let node_wg = self.node_wg;
        let part_wg = self.particle_wg;
        let mut enc = self
            .state
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("fluid-step") });
        {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("fluid-step"),
                timestamp_writes: None,
            });
            pass.set_bind_group(0, &self.bind_group, &[]);
            for _ in 0..substeps {
                pass.set_pipeline(&self.state.clear_grid);
                pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                pass.set_pipeline(&self.state.p2g);
                pass.dispatch_workgroups(part_wg[0], part_wg[1], 1);
                pass.set_pipeline(&self.state.normalize_grid);
                pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                pass.set_pipeline(&self.state.apply_forces);
                pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                if self.config.viscosity > 0.0 {
                    pass.set_pipeline(&self.state.diffuse);
                    pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                    pass.set_pipeline(&self.state.copy_tmp_to_grid);
                    pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                }
                pass.set_pipeline(&self.state.divergence);
                pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                for _ in 0..self.config.pressure_iterations {
                    pass.set_pipeline(&self.state.rb_red);
                    pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                    pass.set_pipeline(&self.state.rb_black);
                    pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                }
                pass.set_pipeline(&self.state.project);
                pass.dispatch_workgroups(node_wg[0], node_wg[1], 1);
                pass.set_pipeline(&self.state.g2p);
                pass.dispatch_workgroups(part_wg[0], part_wg[1], 1);
                pass.set_pipeline(&self.state.update_foam);
                pass.dispatch_workgroups(part_wg[0], part_wg[1], 1);
            }
            // 次级水花：每步只更新/发射一次（使用完整 dt），与主水体同一 compute pass。
            pass.set_pipeline(&self.state.update_spray);
            pass.dispatch_workgroups((SPRAY_CAPACITY as u32).div_ceil(64), 1, 1);
            pass.set_pipeline(&self.state.emit_spray);
            pass.dispatch_workgroups(part_wg[0], part_wg[1], 1);
        }
        self.state.queue.submit(Some(enc.finish()));
        Ok(())
    }

    /// 回读活跃粒子的位置/速度/泡沫与最大速度（阻塞等待 GPU）。
    pub fn read_frame(&mut self) -> Result<FluidFrame, String> {
        self.check_error()?;
        let active = self.active as u32;
        let pos_bytes = self.active as u64 * 16;
        let vel_bytes = self.active as u64 * 16;
        let stats_bytes = (STATS_WORDS * 4) as u64;
        let mut enc = self
            .state
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("fluid-read") });
        enc.copy_buffer_to_buffer(&self.pos, 0, &self.staging_pos, 0, pos_bytes);
        enc.copy_buffer_to_buffer(&self.vel, 0, &self.staging_vel, 0, vel_bytes);
        enc.copy_buffer_to_buffer(&self.stats, 0, &self.staging_stats, 0, stats_bytes);
        self.state.queue.submit(Some(enc.finish()));
        let (tx, rx) = mpsc::channel::<(&'static str, Result<(), wgpu::BufferAsyncError>)>();
        let s_pos = self.staging_pos.slice(0..pos_bytes);
        let s_vel = self.staging_vel.slice(0..vel_bytes);
        let s_stats = self.staging_stats.slice(0..stats_bytes);
        {
            let tx = tx.clone();
            s_pos.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("pos", r));
            });
        }
        {
            let tx = tx.clone();
            s_vel.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("vel", r));
            });
        }
        {
            let tx = tx.clone();
            s_stats.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("stats", r));
            });
        }
        drop(tx);
        let _ = self.state.device.poll(wgpu::Maintain::Wait);
        let mut pos_ok = false;
        let mut vel_ok = false;
        let mut stats_ok = false;
        for _ in 0..3 {
            match rx.recv() {
                Ok((name, r)) => {
                    if r.is_err() {
                        return Err(format!("buffer map failed for {name}"));
                    }
                    match name {
                        "pos" => pos_ok = true,
                        "vel" => vel_ok = true,
                        _ => stats_ok = true,
                    }
                }
                Err(_) => break,
            }
        }
        if !(pos_ok && vel_ok && stats_ok) {
            return Err("buffer mapping incomplete".into());
        }
        let pos_bytes = s_pos.get_mapped_range().to_vec();
        let vel_bytes = s_vel.get_mapped_range().to_vec();
        let stats_bytes = s_stats.get_mapped_range().to_vec();
        let pos_f = bytemuck::cast_slice::<u8, f32>(&pos_bytes);
        let vel_f = bytemuck::cast_slice::<u8, f32>(&vel_bytes);
        let stats_u = bytemuck::cast_slice::<u8, u32>(&stats_bytes);
        let count = active as usize;
        let mut positions = Vec::with_capacity(count * 3);
        let mut velocities = Vec::with_capacity(count * 3);
        let mut foam = Vec::with_capacity(count);
        for i in 0..count {
            positions.extend_from_slice(&pos_f[i * 4..i * 4 + 3]);
            velocities.extend_from_slice(&vel_f[i * 4..i * 4 + 3]);
            foam.push(vel_f[i * 4 + 3]);
        }
        let max_speed = f32::from_bits(stats_u[0]);
        self.staging_pos.unmap();
        self.staging_vel.unmap();
        self.staging_stats.unmap();
        self.last_max_speed = if max_speed.is_finite() { max_speed } else { 0.0 };
        self.check_error()?;
        Ok(FluidFrame {
            count,
            positions,
            velocities,
            foam,
            max_speed: self.last_max_speed,
        })
    }

    /// 紧凑渲染回读：只拷贝 `pos`（已是 xyz+foam）、水花输出快照与 stats。
    /// 不读取速度缓冲，且渲染/FFI 只需 4n 个 f32；水花粒子每步最多
    /// [`SPRAY_OUT_CAPACITY`] 个。
    pub fn read_render_frame(&mut self) -> Result<RenderFrame, String> {
        self.check_error()?;
        let count = self.active;
        let pos_bytes = count as u64 * 16;
        let stats_bytes = (STATS_WORDS * 4) as u64;
        let spray_bytes = (SPRAY_OUT_CAPACITY * 16) as u64;
        let mut enc = self
            .state
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("fluid-read-render"),
            });
        enc.copy_buffer_to_buffer(&self.pos, 0, &self.staging_pos, 0, pos_bytes);
        enc.copy_buffer_to_buffer(&self.spray_out, 0, &self.staging_spray, 0, spray_bytes);
        enc.copy_buffer_to_buffer(&self.stats, 0, &self.staging_stats, 0, stats_bytes);
        self.state.queue.submit(Some(enc.finish()));
        let (tx, rx) = mpsc::channel::<(&'static str, Result<(), wgpu::BufferAsyncError>)>();
        let s_pos = self.staging_pos.slice(0..pos_bytes);
        let s_spray = self.staging_spray.slice(0..spray_bytes);
        let s_stats = self.staging_stats.slice(0..stats_bytes);
        {
            let tx = tx.clone();
            s_pos.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("pos", r));
            });
        }
        {
            let tx = tx.clone();
            s_spray.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("spray", r));
            });
        }
        {
            let tx = tx.clone();
            s_stats.map_async(wgpu::MapMode::Read, move |r| {
                let _ = tx.send(("stats", r));
            });
        }
        drop(tx);
        let _ = self.state.device.poll(wgpu::Maintain::Wait);
        let mut pos_ok = false;
        let mut spray_ok = false;
        let mut stats_ok = false;
        for _ in 0..3 {
            match rx.recv() {
                Ok((name, r)) => {
                    if r.is_err() {
                        return Err(format!("buffer map failed for {name}"));
                    }
                    match name {
                        "pos" => pos_ok = true,
                        "spray" => spray_ok = true,
                        _ => stats_ok = true,
                    }
                }
                Err(_) => break,
            }
        }
        if !(pos_ok && spray_ok && stats_ok) {
            return Err("buffer mapping incomplete".into());
        }
        let pos_bytes_vec = s_pos.get_mapped_range().to_vec();
        let spray_bytes_vec = s_spray.get_mapped_range().to_vec();
        let stats_bytes_vec = s_stats.get_mapped_range().to_vec();
        let pos_f = bytemuck::cast_slice::<u8, f32>(&pos_bytes_vec);
        let spray_f = bytemuck::cast_slice::<u8, f32>(&spray_bytes_vec);
        let stats_u = bytemuck::cast_slice::<u8, u32>(&stats_bytes_vec);
        let mut positions = Vec::with_capacity(count * 4);
        for i in 0..count {
            positions.extend_from_slice(&pos_f[i * 4..i * 4 + 4]);
        }
        let raw_spray = stats_u
            .get(5)
            .copied()
            .unwrap_or(0)
            .min(SPRAY_OUT_CAPACITY as u32) as usize;
        let spray_count = raw_spray.min(spray_f.len() / 4);
        let mut spray = Vec::with_capacity(spray_count * 4);
        spray.extend_from_slice(&spray_f[..spray_count * 4]);
        self.staging_pos.unmap();
        self.staging_spray.unmap();
        self.staging_stats.unmap();
        let max_speed = stats_u
            .first()
            .copied()
            .map(f32::from_bits)
            .unwrap_or(0.0);
        self.last_max_speed = if max_speed.is_finite() { max_speed } else { 0.0 };
        self.check_error()?;
        Ok(RenderFrame {
            count,
            positions,
            spray,
            spray_count,
            max_speed: self.last_max_speed,
        })
    }

    /// 最近一次 `read_frame` 得到的最大粒子速度。
    pub fn last_max_speed(&self) -> f32 {
        self.last_max_speed
    }

    /// 只读访问内部 GPU 缓冲（供渲染器/诊断；不改变所有权）。
    pub fn gpu_buffers(&self) -> FluidGpuBuffers<'_> {
        FluidGpuBuffers {
            pos: &self.pos,
            vel: &self.vel,
            grid: &self.grid,
            cell_class: &self.cell_class,
            pressure: &self.pressure,
            particle_count: self.active,
        }
    }

    pub(crate) fn error_flag(&self) -> bool {
        self.state.error_flag.load(Ordering::Relaxed)
    }
}

/// 供渲染/调试读取 GPU 状态缓冲的只读视图。
pub struct FluidGpuBuffers<'a> {
    pub pos: &'a wgpu::Buffer,
    pub vel: &'a wgpu::Buffer,
    pub grid: &'a wgpu::Buffer,
    pub cell_class: &'a wgpu::Buffer,
    pub pressure: &'a wgpu::Buffer,
    pub particle_count: usize,
}

/// 在 GPU 上读取缓冲（渲染模块需要 device 来创建 bind group，故暴露 crate 内部访问器）。
impl Session {
    pub(crate) fn state(&self) -> &State {
        &self.state
    }
    pub(crate) fn active(&self) -> usize {
        self.active
    }
    pub(crate) fn params_for_display(&self) -> [f32; 6] {
        [self.config.cell_size, self.extents[0], self.extents[1], self.extents[2], self.config.foam_threshold, self.config.flip_ratio]
    }
}

/// 粒子 seeding 辅助：在本地坐标 AABB 内按间距 `spacing`（建议 ≈ cell_size）生成粒子，
/// 带确定性抖动（LCG）避免完美晶格的剪切伪影。返回 xyz 扁平数组。
pub fn seed_box(
    min: [f32; 3],
    max: [f32; 3],
    spacing: f32,
    jitter: f32,
    seed: u32,
) -> Vec<f32> {
    let mut out = Vec::new();
    if spacing <= 0.0 {
        return out;
    }
    let mut state = seed.wrapping_mul(747796405).wrapping_add(2891336453);
    let mut rnd = || -> f32 {
        state = state.wrapping_mul(1664525).wrapping_add(1013904223);
        ((state >> 8) & 0x00FFFFFF) as f32 / 16777216.0
    };
    let nx = ((max[0] - min[0]) / spacing).floor().max(0.0) as i32;
    let ny = ((max[1] - min[1]) / spacing).floor().max(0.0) as i32;
    let nz = ((max[2] - min[2]) / spacing).floor().max(0.0) as i32;
    for i in 0..nx {
        for j in 0..ny {
            for k in 0..nz {
                let jx = (rnd() - 0.5) * 2.0 * jitter * spacing;
                let jy = (rnd() - 0.5) * 2.0 * jitter * spacing;
                let jz = (rnd() - 0.5) * 2.0 * jitter * spacing;
                out.push(min[0] + (i as f32 + 0.5) * spacing + jx);
                out.push(min[1] + (j as f32 + 0.5) * spacing + jy);
                out.push(min[2] + (k as f32 + 0.5) * spacing + jz);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn solid_mask_marks_boundary_and_box() {
        let m = build_solid_mask(8, 8, 8, 0.5, &[1.0, 1.0, 1.0, 1.5, 1.5, 1.5]);
        let nxf = 9usize;
        let nyf = 9usize;
        let node = |i: usize, j: usize, k: usize| i + nxf * (j + nyf * k);
        assert_eq!(m[node(0, 4, 4)], 1, "boundary must be solid");
        assert_eq!(m[node(7, 4, 4)], 1, "boundary must be solid");
        // 盒 [1.0,1.5]^3 覆盖 h=0.5 时恰好是单元 (2,2,2)。
        assert_eq!(m[node(2, 2, 2)], 1, "box cell must be solid");
        assert_eq!(m[node(1, 2, 2)], 0, "left touching cell must not be solid");
        assert_eq!(m[node(3, 2, 2)], 0, "right touching cell must not be solid");
        // 贴面但不重叠的单元不应被标记
        let m2 = build_solid_mask(8, 8, 8, 0.5, &[1.0, 1.0, 1.0, 2.0, 1.5, 1.5]);
        assert_eq!(m2[node(2, 2, 2)], 1);
        assert_eq!(m2[node(3, 2, 2)], 1);
        assert_eq!(m2[node(1, 2, 2)], 0);
        assert_eq!(m2[node(4, 2, 2)], 0);
    }

    #[test]
    fn seed_box_is_deterministic_and_counts() {
        let a = seed_box([0.0; 3], [1.0; 3], 0.5, 0.05, 42);
        let b = seed_box([0.0; 3], [1.0; 3], 0.5, 0.05, 42);
        assert_eq!(a, b);
        assert_eq!(a.len() % 3, 0);
        assert_eq!(a.len(), 2 * 2 * 2 * 3);
        for v in &a {
            assert!(v.is_finite());
        }
    }

    #[test]
    fn config_validation_rejects_bad_values() {
        let mut c = FluidConfig::default();
        c.flip_ratio = 1.5;
        assert!(c.validate().is_err());
        let mut c = FluidConfig::default();
        c.substeps = 0;
        assert!(c.validate().is_err());
        assert!(FluidConfig::default().validate().is_ok());
    }
}
