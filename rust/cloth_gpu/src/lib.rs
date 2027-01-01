//! GPU 布料求解后端（wgpu compute）。
//!
//! 设计目标（与体素引擎 GPU 化思路一致）：
//! - 固定步内全部子步驻留在 GPU 状态上连续执行：一次上传、一次读回；
//! - **单工作组常驻求解内核**：整个子步区间只发一次 `dispatch(1,1,1)`，子步/约束颜色/
//!   接触阶段之间用 `storageBarrier()` 同步（逐颜色 dispatch 版本实测 dispatch 固定开销
//!   占主导：n=33 约 3.0ms/步）；
//! - 距离约束用图着色 Gauss-Seidel（同色约束无共享顶点，可并行；颜色间按序执行）；
//! - 世界接触：顶点-AABB 每粒子独立；三角面-AABB 采用“按顶点聚合 incident
//!   triangles + 位置快照”的无竞争并行语义（与 CPU 顺序版本有细微差异，见 README）；
//! - 自碰撞第一阶段由上层（physics_lib）在 GPU 子步区间之间用 CPU 求解。
//!
//! 会话按拓扑（n/逆质量/约束/三角面）缓存由 ffm_bridge 管理；本 crate 只负责一次
//! `Session` 的建立与 `run_substeps`。任何失败返回 false，上层回退纯 CPU 求解。

mod shader {
    pub const CLOTH: &str = include_str!("shaders/cloth.wgsl");
}

use physics_lib::cloth_gpu::ClothGpuSolver;
use std::collections::HashMap;
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use wgpu::util::DeviceExt;

/// 一次调用最多支持的世界盒数（合并后的盒；超过则回退 CPU）。
const BOX_CAP: usize = 8192;
/// 默认 GPU 接触轮次（三角面存在时；顶点-only 仍为 1 轮，与 CPU 入口一致）。
/// 3 轮在扩展大布套件上消除了 2 轮时 n49 披挂的 2.05cm 穿透告警与 2.5× 拉伸告警，
/// 代价约 5–10% 耗时（无面命中时仍由早停只跑 1 轮）。
const DEFAULT_GPU_PASSES: usize = 3;
/// 默认单工作组线程数（可按 THEOREM_CLOTH_GPU_WG 覆盖为 64..=1024）。
const DEFAULT_WG: u32 = 1024;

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

struct State {
    device: wgpu::Device,
    queue: wgpu::Queue,
    bind_layout: wgpu::BindGroupLayout,
    pipeline: wgpu::ComputePipeline,
    /// 实际使用的单工作组线程数（诊断/日志）。
    wg_size: u32,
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

fn storage_entry(binding: u32, read_write: bool) -> wgpu::BindGroupLayoutEntry {
    wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::COMPUTE,
        ty: wgpu::BindingType::Buffer {
            ty: wgpu::BufferBindingType::Storage { read_only: !read_write },
            has_dynamic_offset: false,
            min_binding_size: None,
        },
        count: None,
    }
}

/// 世界盒（已合并 AABB）的扁平均匀网格宽相。
///
/// 候选构建按“粒子/三角面扩展 AABB → 相交网格单元的盒索引 → 精确 AABB 复核 → 升序排序”
/// 进行，避免 `O((n + T) × 盒数)` 线性扫描（生产场景数百~数千个合并盒时这是主要 CPU 开销）。
/// 覆盖单元过多的巨型盒放入 `global` 列表（每个查询先测它）；网格尺寸自适应放大以限制总单元数。
/// 盒/查询都使用 f32 局部坐标，与求解器一致；世界盒通常静止，网格由 `Inner` 跨调用缓存。
struct BoxGrid {
    cell: f32,
    origin: [f32; 3],
    nx: i32,
    ny: i32,
    nz: i32,
    offsets: Vec<u32>,
    entries: Vec<u32>,
    global: Vec<u32>,
}

const BOX_GRID_CELL: f32 = 2.0;
const BOX_GRID_MAX_TOTAL_CELLS: usize = 131_072;
const BOX_GRID_MAX_BOX_CELLS: usize = 4096;
const BOX_GRID_MAX_QUERY_CELLS: usize = 64;

fn box_overlap(boxes: &[f32], bi: usize, lo: [f32; 3], hi: [f32; 3]) -> bool {
    let b = bi * 6;
    lo[0] <= boxes[b + 3]
        && hi[0] >= boxes[b]
        && lo[1] <= boxes[b + 4]
        && hi[1] >= boxes[b + 1]
        && lo[2] <= boxes[b + 5]
        && hi[2] >= boxes[b + 2]
}

impl BoxGrid {
    fn build(boxes: &[f32]) -> BoxGrid {
        let count = boxes.len() / 6;
        let mut mn = [f32::INFINITY; 3];
        let mut mx = [f32::NEG_INFINITY; 3];
        for b in boxes.chunks_exact(6) {
            for a in 0..3 {
                mn[a] = mn[a].min(b[a]);
                mx[a] = mx[a].max(b[a + 3]);
            }
        }
        if count == 0 || !mn[0].is_finite() || !mx[0].is_finite() {
            return BoxGrid {
                cell: BOX_GRID_CELL,
                origin: [0.0; 3],
                nx: 0,
                ny: 0,
                nz: 0,
                offsets: vec![0],
                entries: Vec::new(),
                global: Vec::new(),
            };
        }
        let mut cell = BOX_GRID_CELL;
        let (nx, ny, nz) = loop {
            let dx = (((mx[0] - mn[0]) / cell).floor() as i64 + 1).max(1);
            let dy = (((mx[1] - mn[1]) / cell).floor() as i64 + 1).max(1);
            let dz = (((mx[2] - mn[2]) / cell).floor() as i64 + 1).max(1);
            // 每轴上限 512，防止病态输入把单轴乘积推到 i32 溢出；超过则放大单元格。
            let total = dx.saturating_mul(dy).saturating_mul(dz);
            if total <= BOX_GRID_MAX_TOTAL_CELLS as i64 && dx <= 512 && dy <= 512 && dz <= 512 {
                break (dx as i32, dy as i32, dz as i32);
            }
            cell *= 2.0;
            if cell > 1.0e9 {
                break (dx.min(512) as i32, dy.min(512) as i32, dz.min(512) as i32);
            }
        };
        let total = (nx as usize) * (ny as usize) * (nz as usize);
        let mut counts = vec![0u32; total + 1];
        let mut global: Vec<u32> = Vec::new();
        let spans: Vec<Option<([i32; 3], [i32; 3])>> = (0..count)
            .map(|bi| {
                let b = bi * 6;
                let lo = [
                    (((boxes[b] - mn[0]) / cell).floor() as i32).clamp(0, nx - 1),
                    (((boxes[b + 1] - mn[1]) / cell).floor() as i32).clamp(0, ny - 1),
                    (((boxes[b + 2] - mn[2]) / cell).floor() as i32).clamp(0, nz - 1),
                ];
                let hi = [
                    (((boxes[b + 3] - mn[0]) / cell).floor() as i32).clamp(0, nx - 1),
                    (((boxes[b + 4] - mn[1]) / cell).floor() as i32).clamp(0, ny - 1),
                    (((boxes[b + 5] - mn[2]) / cell).floor() as i32).clamp(0, nz - 1),
                ];
                let n = (hi[0] as i64 - lo[0] as i64 + 1)
                    * (hi[1] as i64 - lo[1] as i64 + 1)
                    * (hi[2] as i64 - lo[2] as i64 + 1);
                if n > BOX_GRID_MAX_BOX_CELLS as i64 {
                    None
                } else {
                    Some((lo, hi))
                }
            })
            .collect();
        for (bi, span) in spans.iter().enumerate() {
            if span.is_none() {
                global.push(bi as u32);
                continue;
            }
            let (lo, hi) = span.unwrap();
            for cx in lo[0]..=hi[0] {
                for cy in lo[1]..=hi[1] {
                    for cz in lo[2]..=hi[2] {
                        let idx = ((cx as usize) * (ny as usize) + (cy as usize)) * (nz as usize)
                            + (cz as usize);
                        counts[idx + 1] += 1;
                    }
                }
            }
        }
        for i in 0..total {
            counts[i + 1] += counts[i];
        }
        let mut cursor = counts.clone();
        let mut entries = vec![0u32; counts[total] as usize];
        for (bi, span) in spans.iter().enumerate() {
            let Some((lo, hi)) = span else { continue };
            for cx in lo[0]..=hi[0] {
                for cy in lo[1]..=hi[1] {
                    for cz in lo[2]..=hi[2] {
                        let idx = ((cx as usize) * (ny as usize) + (cy as usize)) * (nz as usize)
                            + (cz as usize);
                        entries[cursor[idx] as usize] = bi as u32;
                        cursor[idx] += 1;
                    }
                }
            }
        }
        BoxGrid {
            cell,
            origin: mn,
            nx,
            ny,
            nz,
            offsets: counts,
            entries,
            global,
        }
    }

    fn query(
        &self,
        boxes: &[f32],
        lo: [f32; 3],
        hi: [f32; 3],
        out: &mut Vec<u32>,
        seen: &mut [u32],
        stamp: u32,
    ) {
        out.clear();
        if self.nx <= 0 || self.entries.is_empty() && self.global.is_empty() {
            return;
        }
        let cell_idx = |v: f32, origin: f32, max: i32| -> i32 {
            (((v - origin) / self.cell).floor() as i32).clamp(0, max - 1)
        };
        let c0 = [
            cell_idx(lo[0], self.origin[0], self.nx),
            cell_idx(lo[1], self.origin[1], self.ny),
            cell_idx(lo[2], self.origin[2], self.nz),
        ];
        let c1 = [
            cell_idx(hi[0], self.origin[0], self.nx),
            cell_idx(hi[1], self.origin[1], self.ny),
            cell_idx(hi[2], self.origin[2], self.nz),
        ];
        let n = (c1[0] as i64 - c0[0] as i64 + 1)
            * (c1[1] as i64 - c0[1] as i64 + 1)
            * (c1[2] as i64 - c0[2] as i64 + 1);
        if n > BOX_GRID_MAX_QUERY_CELLS as i64 || self.entries.is_empty() {
            // 查询 AABB 跨太多单元：直接线性扫描所有盒（仍然正确，极少发生）。
            for bi in 0..boxes.len() / 6 {
                if box_overlap(boxes, bi, lo, hi) {
                    out.push(bi as u32);
                }
            }
            return;
        }
        for &g in &self.global {
            seen[g as usize] = stamp;
            if box_overlap(boxes, g as usize, lo, hi) {
                out.push(g);
            }
        }
        for cx in c0[0]..=c1[0] {
            for cy in c0[1]..=c1[1] {
                for cz in c0[2]..=c1[2] {
                    let idx = ((cx as usize) * (self.ny as usize) + (cy as usize))
                        * (self.nz as usize)
                        + (cz as usize);
                    let s = self.offsets[idx] as usize;
                    let e = self.offsets[idx + 1] as usize;
                    for &raw in &self.entries[s..e] {
                        let bi = raw as usize;
                        if seen[bi] == stamp {
                            continue;
                        }
                        seen[bi] = stamp;
                        if box_overlap(boxes, bi, lo, hi) {
                            out.push(raw);
                        }
                    }
                }
            }
        }
        // 候选顺序保持盒下标升序（与直接遍历/旧线性宽相顺序一致，避免接触应用顺序变化）。
        out.sort_unstable();
    }
}

fn wg_size_from_env(limits: &wgpu::Limits) -> u32 {
    let desired = std::env::var("THEOREM_CLOTH_GPU_WG")
        .ok()
        .and_then(|s| s.parse::<u32>().ok())
        .filter(|&v| (64..=1024).contains(&v))
        .unwrap_or(DEFAULT_WG);
    let max = limits
        .max_compute_invocations_per_workgroup
        .min(limits.max_compute_workgroup_size_x)
        .max(1);
    desired.min(max)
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
                label: Some("cloth_gpu"),
                required_features: wgpu::Features::empty(),
                required_limits: limits.clone(),
                ..Default::default()
            },
            None,
        ))
        .ok()?;
        device.push_error_scope(wgpu::ErrorFilter::Validation);
        let wg_size = wg_size_from_env(&limits);
        let source = shader::CLOTH.replace("__WG_SIZE__", &wg_size.to_string());
        let shader_module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("cloth_gpu-cloth"),
            source: wgpu::ShaderSource::Wgsl(source.into()),
        });
        // 0..20 全部 storage；0,1,2,3,10,17,18 可写，其余只读（19/20 为三角面候选宽相）。
        let mut entries = Vec::with_capacity(21);
        for binding in 0..=20u32 {
            let rw = matches!(binding, 0 | 1 | 2 | 3 | 10 | 17 | 18);
            entries.push(storage_entry(binding, rw));
        }
        let bind_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("cloth_gpu-bgl"),
            entries: &entries,
        });
        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("cloth_gpu-pl"),
            bind_group_layouts: &[&bind_layout],
            push_constant_ranges: &[],
        });
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("cloth_gpu-solve"),
            layout: Some(&pipeline_layout),
            module: &shader_module,
            entry_point: Some("solve_range"),
            compilation_options: Default::default(),
            cache: None,
        });
        let err = pollster::block_on(device.pop_error_scope());
        if let Some(e) = err {
            eprintln!("[cloth_gpu] 后端 {} 初始化失败: {e}", backend.name());
            return None;
        }
        Some(State { device, queue, bind_layout, pipeline, wg_size })
    }
}

/// 动态会话统计（诊断/测试）。
#[derive(Clone, Debug)]
pub struct SessionStats {
    pub n: usize,
    pub constraints: usize,
    pub triangles: usize,
    pub colors: usize,
    pub passes: usize,
    pub workgroup: u32,
    pub backend: &'static str,
}

#[allow(dead_code)]
struct Inner {
    state: Arc<State>,
    n: usize,
    m: usize,
    tri_count: usize,
    color_count: usize,
    cand_cap: usize,
    tri_cand_cap: usize,
    /// 会话建立时的逆质量宿主副本（只用于每帧候选盒宽相，不参与求解）。
    host_inv_mass: Vec<f32>,

    pos: wgpu::Buffer,
    vel: wgpu::Buffer,
    prev: wgpu::Buffer,
    snap: wgpu::Buffer,
    inv_mass: wgpu::Buffer,
    constraints: wgpu::Buffer,
    color_offsets: wgpu::Buffer,
    triangles: wgpu::Buffer,
    inc_offsets: wgpu::Buffer,
    inc_tris: wgpu::Buffer,
    lambdas: wgpu::Buffer,
    box_min: wgpu::Buffer,
    box_max: wgpu::Buffer,
    cand_offsets: wgpu::Buffer,
    cand_boxes: wgpu::Buffer,
    tri_cand_offsets: wgpu::Buffer,
    tri_cand_boxes: wgpu::Buffer,
    /// 三角面顶点下标宿主副本（只用于每帧候选盒宽相）。
    tri_host: Vec<u32>,
    /// 上一次运行的世界盒内容与由它构建的空间网格（世界静止时跨帧复用，避免每帧 O(盒×网格) 重建）。
    box_grid_key: Vec<f32>,
    box_grid: Option<BoxGrid>,
    params: wgpu::Buffer,
    info_buf: wgpu::Buffer,
    tri_hits: wgpu::Buffer,
    prev_fixed: wgpu::Buffer,
    staging: wgpu::Buffer,
    bind_group: wgpu::BindGroup,
}

fn checked_u32(v: f32, what: &str, limit: usize) -> Result<u32, String> {
    if !v.is_finite() || (v - v.trunc()).abs() > 1.0e-3 || v < 0.0 || v.round() as usize >= limit {
        return Err(format!("{what} 索引非法: {v}"));
    }
    Ok(v.round() as u32)
}

fn read_map(device: &wgpu::Device, buffer: &wgpu::Buffer, bytes: u64) -> Option<Vec<u8>> {
    let slice = buffer.slice(0..bytes.max(4));
    let (tx, rx) = mpsc::channel();
    slice.map_async(wgpu::MapMode::Read, move |r| {
        let _ = tx.send(r);
    });
    let _ = device.poll(wgpu::Maintain::Wait);
    rx.recv().ok()?.ok()?;
    let out = slice.get_mapped_range().to_vec();
    buffer.unmap();
    Some(out)
}

fn passes_from_env() -> usize {
    std::env::var("THEOREM_CLOTH_GPU_PASSES")
        .ok()
        .and_then(|s| s.parse::<usize>().ok())
        .filter(|&p| (1..=6).contains(&p))
        .unwrap_or(DEFAULT_GPU_PASSES)
}

/// 接触轮内额外重复投影距离约束的最大轮次（2 即 pass 1/2 前各投影一次，3 轮接触时共 3 次投影）。
/// 第十六阶段 A/B 显示减少投影会明显抬高拉伸与穿透（extra=1 → 8 个 gpu_large WARN；
/// 关闭全部额外投影 → 11 WARN、最大拉伸 3.46×），因此固定为 2，不开放环境变量降级。
const CONTACT_REPROJECT_EXTRA: u32 = 2;

/// 一次布料拓扑的 GPU 会话。
pub struct Session {
    inner: Mutex<Inner>,
    backend: &'static str,
    n: usize,
    m: usize,
    tri_count: usize,
    color_count: usize,
    passes: usize,
    workgroup: u32,
}

impl Session {
    /// 由拓扑（逆质量 / 约束 / 三角面）建立会话。mode 语义同 [`Backend::chain`]。
    pub fn new(inverse_masses: &[f32], constraints: &[f32], triangles: &[f32], mode: i32) -> Result<Self, String> {
        let n = inverse_masses.len();
        if n == 0 {
            return Err("粒子数为 0".into());
        }
        if constraints.len() % 4 != 0 {
            return Err("constraints 长度必须是 4 的倍数".into());
        }
        if triangles.len() % 3 != 0 {
            return Err("triangles 长度必须是 3 的倍数".into());
        }
        let m = constraints.len() / 4;
        let tri_count = triangles.len() / 3;
        if n > (u32::MAX as usize) / 3 {
            return Err("粒子数过大".into());
        }
        for (i, &w) in inverse_masses.iter().enumerate() {
            if !w.is_finite() || w < 0.0 {
                return Err(format!("inverse_masses[{i}] 非法"));
            }
        }
        // 校验约束并按边着色（约束图：约束=边，顶点=粒子）。
        let mut colors = vec![0u32; m];
        let mut incident_colors: Vec<Vec<u32>> = vec![Vec::new(); n];
        let mut max_color: u32 = 0;
        for ci in 0..m {
            let b = ci * 4;
            let i = checked_u32(constraints[b], "constraint.i", n)? as usize;
            let j = checked_u32(constraints[b + 1], "constraint.j", n)? as usize;
            if i == j {
                return Err("约束端点不能相同".into());
            }
            let rest = constraints[b + 2];
            let compliance = constraints[b + 3];
            if !rest.is_finite() || rest < 0.0 || !compliance.is_finite() || compliance < 0.0 {
                return Err("约束 rest/compliance 非法".into());
            }
            let mut forb: Vec<u32> = Vec::with_capacity(
                incident_colors[i].len() + incident_colors[j].len(),
            );
            forb.extend_from_slice(&incident_colors[i]);
            forb.extend_from_slice(&incident_colors[j]);
            forb.sort_unstable();
            forb.dedup();
            let mut c = 0u32;
            for &f in &forb {
                if f == c {
                    c += 1;
                } else if f > c {
                    break;
                }
            }
            colors[ci] = c;
            incident_colors[i].push(c);
            incident_colors[j].push(c);
            max_color = max_color.max(c);
        }
        let color_count = if m == 0 { 0 } else { max_color as usize + 1 };
        drop(incident_colors);

        // 按颜色分组排序约束。
        let mut counts = vec![0usize; color_count];
        for &c in &colors {
            counts[c as usize] += 1;
        }
        let mut offsets = vec![0u32; color_count + 1];
        for c in 0..color_count {
            offsets[c + 1] = offsets[c] + counts[c] as u32;
        }
        let mut cursor: Vec<u32> = offsets[..color_count].to_vec();
        let mut sorted_constraints = vec![0.0f32; constraints.len()];
        for ci in 0..m {
            let c = colors[ci] as usize;
            let dst = cursor[c] as usize;
            let src = ci * 4;
            sorted_constraints[dst * 4..dst * 4 + 4].copy_from_slice(&constraints[src..src + 4]);
            cursor[c] += 1;
        }

        // 三角面校验 + 顶点→incident triangle CSR（按三角面编号升序）。
        for t in 0..tri_count {
            for k in 0..3 {
                checked_u32(triangles[t * 3 + k], "triangle", n)?;
            }
        }
        let mut inc_counts = vec![0u32; n];
        for t in 0..tri_count {
            for k in 0..3 {
                let v = triangles[t * 3 + k] as usize;
                inc_counts[v] += 1;
            }
        }
        let mut inc_offsets = vec![0u32; n + 1];
        for i in 0..n {
            inc_offsets[i + 1] = inc_offsets[i] + inc_counts[i];
        }
        let mut inc_cursor: Vec<u32> = inc_offsets[..n].to_vec();
        let mut inc_tris = vec![0u32; 3 * tri_count];
        for t in 0..tri_count {
            for k in 0..3 {
                let v = triangles[t * 3 + k] as usize;
                inc_tris[inc_cursor[v] as usize] = t as u32;
                inc_cursor[v] += 1;
            }
        }

        let passes = passes_from_env();
        let mut last_err = String::from("GPU 关闭或不可用");
        for backend in Backend::chain(mode) {
            let state = match get_state(backend) {
                Some(s) => s,
                None => {
                    last_err = format!("{} 不可用", backend.name());
                    continue;
                }
            };
            let inner = Inner::new(
                state,
                n,
                m,
                tri_count,
                color_count,
                inverse_masses,
                &sorted_constraints,
                &offsets,
                triangles,
                &inc_offsets,
                &inc_tris,
            );
            let workgroup = inner.state.wg_size;
            return Ok(Session {
                inner: Mutex::new(inner),
                backend: backend.name(),
                n,
                m,
                tri_count,
                color_count,
                passes,
                workgroup,
            });
        }
        Err(last_err)
    }

    pub fn stats(&self) -> SessionStats {
        SessionStats {
            n: self.n,
            constraints: self.m,
            triangles: self.tri_count,
            colors: self.color_count,
            passes: self.passes,
            workgroup: self.workgroup,
            backend: self.backend,
        }
    }
}

impl Inner {
    #[allow(clippy::too_many_arguments)]
    fn new(
        state: Arc<State>,
        n: usize,
        m: usize,
        tri_count: usize,
        color_count: usize,
        inverse_masses: &[f32],
        sorted_constraints: &[f32],
        color_offsets: &[u32],
        triangles: &[f32],
        inc_offsets: &[u32],
        inc_tris: &[u32],
    ) -> Inner {
        let d = &state.device;
        let storage_ro = wgpu::BufferUsages::STORAGE;
        let storage_rw = wgpu::BufferUsages::STORAGE;
        let dynamic = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST;

        let f32_slice = |v: &[f32]| -> Vec<u8> { bytemuck::cast_slice(v).to_vec() };
        let u32_slice = |v: &[u32]| -> Vec<u8> { bytemuck::cast_slice(v).to_vec() };

        let mk_init = |label: &'static str, bytes: &[u8], usage: wgpu::BufferUsages| -> wgpu::Buffer {
            d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents: if bytes.is_empty() { &[0u8; 4][..] } else { bytes },
                usage,
            })
        };
        let mk_zero = |label: &'static str, bytes: u64, usage: wgpu::BufferUsages| -> wgpu::Buffer {
            d.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: bytes.max(4),
                usage,
                mapped_at_creation: false,
            })
        };
        let byte_len = |count: usize, stride: usize| -> u64 { ((count * stride).max(4)) as u64 };

        let inv_mass = mk_init("cloth-gpu-inv-mass", &f32_slice(inverse_masses), storage_ro);
        let constraints_buf = mk_init(
            "cloth-gpu-constraints",
            &f32_slice(sorted_constraints),
            storage_ro,
        );
        let color_offsets_buf = mk_init("cloth-gpu-color-offsets", &u32_slice(color_offsets), storage_ro);
        let triangles_buf = mk_init("cloth-gpu-triangles", &f32_slice(triangles), storage_ro);
        let inc_offsets_buf = mk_init("cloth-gpu-inc-offsets", &u32_slice(inc_offsets), storage_ro);
        let inc_tris_buf = mk_init("cloth-gpu-inc-tris", &u32_slice(inc_tris), storage_ro);

        let state_bytes = byte_len(n * 3, 4);
        let pos = mk_zero(
            "cloth-gpu-pos",
            state_bytes,
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::COPY_SRC,
        );
        let vel = mk_zero(
            "cloth-gpu-vel",
            state_bytes,
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::COPY_SRC,
        );
        let prev = mk_zero("cloth-gpu-prev", state_bytes, storage_rw);
        let snap = mk_zero("cloth-gpu-snap", state_bytes, storage_rw);
        let lambdas = mk_zero("cloth-gpu-lambdas", byte_len(m, 4), storage_rw);
        let box_min = mk_zero("cloth-gpu-box-min", (BOX_CAP * 16) as u64, dynamic);
        let box_max = mk_zero("cloth-gpu-box-max", (BOX_CAP * 16) as u64, dynamic);
        let cand_offsets = mk_zero("cloth-gpu-cand-offsets", byte_len(n + 1, 4), dynamic);
        let cand_cap = (n.saturating_mul(64)).max(4096).min(1 << 22);
        let cand_boxes = mk_zero("cloth-gpu-cand-boxes", byte_len(cand_cap, 4), dynamic);
        let tri_cand_cap = (tri_count.saturating_mul(64)).max(4096).min(1 << 22);
        let tri_cand_offsets =
            mk_zero("cloth-gpu-tri-cand-offsets", byte_len(tri_count + 1, 4), dynamic);
        let tri_cand_boxes =
            mk_zero("cloth-gpu-tri-cand-boxes", byte_len(tri_cand_cap, 4), dynamic);
        let tri_host: Vec<u32> = triangles.iter().map(|&v| v.round() as u32).collect();
        let params = mk_zero("cloth-gpu-params", 16 * 4, dynamic);
        let info_buf = mk_zero("cloth-gpu-info", 16 * 4, dynamic);
        let tri_hits = mk_zero("cloth-gpu-tri-hits", byte_len(tri_count * 2, 16), storage_rw);
        let prev_fixed = mk_zero(
            "cloth-gpu-prev-fixed",
            state_bytes,
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        );

        let staging = mk_zero(
            "cloth-gpu-staging",
            state_bytes * 3,
            wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
        );

        let bind_group = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("cloth-gpu-bg"),
            layout: &state.bind_layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: pos.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: vel.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: prev.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: snap.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: inv_mass.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 5, resource: constraints_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 6, resource: color_offsets_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 7, resource: triangles_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 8, resource: inc_offsets_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 9, resource: inc_tris_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 10, resource: lambdas.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 11, resource: box_min.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 12, resource: box_max.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 13, resource: cand_offsets.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 14, resource: cand_boxes.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 15, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 16, resource: info_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 17, resource: tri_hits.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 18, resource: prev_fixed.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 19, resource: tri_cand_offsets.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 20, resource: tri_cand_boxes.as_entire_binding() },
            ],
        });
        Inner {
            state,
            n,
            m,
            tri_count,
            color_count,
            cand_cap,
            tri_cand_cap,
            host_inv_mass: inverse_masses.to_vec(),
            pos,
            vel,
            prev,
            snap,
            inv_mass,
            constraints: constraints_buf,
            color_offsets: color_offsets_buf,
            triangles: triangles_buf,
            inc_offsets: inc_offsets_buf,
            inc_tris: inc_tris_buf,
            lambdas,
            box_min,
            box_max,
            cand_offsets,
            cand_boxes,
            tri_cand_offsets,
            tri_cand_boxes,
            tri_host,
            box_grid_key: Vec::new(),
            box_grid: None,
            params,
            info_buf,
            tri_hits,
            prev_fixed,
            staging,
            bind_group,
        }
    }

    fn run(
        &mut self,
        positions: &[f32],
        velocities: &[f32],
        boxes: &[f32],
        params_in: &[f32],
        first_substep: usize,
        last_substep: usize,
        out: &mut [f32],
        gpu_passes: usize,
        frame_mode: bool,
        fixed_steps: usize,
    ) -> bool {
        let n = self.n;
        let expected_out = n * if frame_mode { 9 } else { 6 };
        if positions.len() != n * 3
            || velocities.len() != n * 3
            || out.len() != expected_out
            || boxes.len() % 6 != 0
            || params_in.len() != physics_lib::CLOTH_PARAM_COUNT
            || n > 65535 * 64
        {
            return false;
        }
        let box_count = boxes.len() / 6;
        if box_count > BOX_CAP {
            return false;
        }
        let Some((gpu_params, substeps, iterations)) = build_gpu_params(params_in) else {
            return false;
        };
        if substeps == 0
            || iterations == 0
            || iterations > 8
        {
            return false;
        }
        if frame_mode {
            if !(1..=8).contains(&fixed_steps) {
                return false;
            }
        } else if fixed_steps != 1 || first_substep >= last_substep || last_substep > substeps {
            return false;
        }

        // 候选盒（与 CPU 同宽相公式；在 CPU 侧构建后上传）。
        let dt = params_in[0];
        let thickness = params_in[9];
        let accel = [
            params_in[1] + params_in[4],
            params_in[2] + params_in[5],
            params_in[3] + params_in[6],
        ];
        let mut max_speed = 0.0f32;
        for i in 0..n {
            let x = velocities[i * 3];
            let y = velocities[i * 3 + 1];
            let z = velocities[i * 3 + 2];
            max_speed = max_speed.max((x * x + y * y + z * z).sqrt());
        }
        let accel_len = (accel[0] * accel[0] + accel[1] * accel[1] + accel[2] * accel[2]).sqrt();
        // 帧级批处理一帧最多 fixed_steps 个固定步：候选盒外扩余量必须覆盖整帧位移，
        // 否则布料在帧内进入未候选的盒会漏接触。位置/三角面候选都在帧首位置构建。
        let span_steps = if frame_mode { fixed_steps } else { 1 };
        max_speed += accel_len * dt * span_steps as f32;
        let margin = thickness + max_speed * dt * 2.0 * span_steps as f32 + 0.05;
        // 少量世界盒（常见 1–3 个合并盒）直接在着色器里遍历，省去 CPU 候选构建与上传；
        // 盒很多时（含帧级批处理）构建顶点 + 三角面候选 CSR。候选超出容量时回退直接遍历。
        let mut use_candidates = box_count > 4;
        let mut cand_off = vec![0u32; n + 1];
        let mut cand_list: Vec<u32> = Vec::new();
        let mut tri_off = vec![0u32; self.tri_count + 1];
        let mut tri_list: Vec<u32> = Vec::new();
        if use_candidates {
            if self.box_grid_key.as_slice() != boxes {
                self.box_grid = Some(BoxGrid::build(boxes));
                self.box_grid_key.clear();
                self.box_grid_key.extend_from_slice(boxes);
            }
            let grid = self.box_grid.as_ref().unwrap();
            let mut seen = vec![0u32; box_count];
            let mut tmp: Vec<u32> = Vec::new();
            let mut stamp = 0u32;
            for i in 0..n {
                if self.host_inv_mass[i] > 0.0 {
                    let base = i * 3;
                    let p = [positions[base], positions[base + 1], positions[base + 2]];
                    stamp = stamp.wrapping_add(1);
                    if stamp == 0 {
                        seen.fill(0);
                        stamp = 1;
                    }
                    grid.query(
                        boxes,
                        [p[0] - margin, p[1] - margin, p[2] - margin],
                        [p[0] + margin, p[1] + margin, p[2] + margin],
                        &mut tmp,
                        &mut seen,
                        stamp,
                    );
                    cand_list.extend_from_slice(&tmp);
                }
                cand_off[i + 1] = cand_list.len() as u32;
            }
            if cand_list.len() > self.cand_cap {
                use_candidates = false;
                cand_list.clear();
            }
            if use_candidates {
                for t in 0..self.tri_count {
                    let a = self.tri_host[t * 3] as usize * 3;
                    let b = self.tri_host[t * 3 + 1] as usize * 3;
                    let c = self.tri_host[t * 3 + 2] as usize * 3;
                    let lo = [
                        positions[a].min(positions[b]).min(positions[c]) - margin,
                        positions[a + 1].min(positions[b + 1]).min(positions[c + 1]) - margin,
                        positions[a + 2].min(positions[b + 2]).min(positions[c + 2]) - margin,
                    ];
                    let hi = [
                        positions[a].max(positions[b]).max(positions[c]) + margin,
                        positions[a + 1].max(positions[b + 1]).max(positions[c + 1]) + margin,
                        positions[a + 2].max(positions[b + 2]).max(positions[c + 2]) + margin,
                    ];
                    stamp = stamp.wrapping_add(1);
                    if stamp == 0 {
                        seen.fill(0);
                        stamp = 1;
                    }
                    grid.query(boxes, lo, hi, &mut tmp, &mut seen, stamp);
                    tri_list.extend_from_slice(&tmp);
                    tri_off[t + 1] = tri_list.len() as u32;
                }
                if tri_list.len() > self.tri_cand_cap {
                    use_candidates = false;
                    tri_list.clear();
                }
            }
        }
        let mut box_min_v = vec![[0.0f32; 4]; box_count];
        let mut box_max_v = vec![[0.0f32; 4]; box_count];
        for b in 0..box_count {
            let bb = b * 6;
            box_min_v[b] = [boxes[bb], boxes[bb + 1], boxes[bb + 2], 0.0];
            box_max_v[b] = [boxes[bb + 3], boxes[bb + 4], boxes[bb + 5], 0.0];
        }

        let contact_passes = if self.tri_count == 0 || box_count == 0 {
            1
        } else {
            gpu_passes
        };
        let mut info_vals = [0u32; 16];
        info_vals[0] = n as u32;
        info_vals[1] = self.m as u32;
        info_vals[2] = self.tri_count as u32;
        info_vals[3] = box_count as u32;
        info_vals[4] = self.color_count as u32;
        info_vals[5] = if frame_mode { 0 } else { first_substep as u32 };
        info_vals[6] = if frame_mode { substeps as u32 } else { last_substep as u32 };
        info_vals[7] = contact_passes as u32;
        info_vals[8] = if use_candidates { 1 } else { 0 };
        info_vals[9] = CONTACT_REPROJECT_EXTRA;
        info_vals[10] = if frame_mode { fixed_steps as u32 } else { 1 };

        let d = &self.state.device;
        let q = &self.state.queue;
        q.write_buffer(&self.pos, 0, bytemuck::cast_slice(positions));
        q.write_buffer(&self.vel, 0, bytemuck::cast_slice(velocities));
        if box_count > 0 {
            q.write_buffer(&self.box_min, 0, bytemuck::cast_slice(&box_min_v));
            q.write_buffer(&self.box_max, 0, bytemuck::cast_slice(&box_max_v));
        }
        if use_candidates {
            q.write_buffer(&self.cand_offsets, 0, bytemuck::cast_slice(&cand_off));
            if !cand_list.is_empty() {
                q.write_buffer(&self.cand_boxes, 0, bytemuck::cast_slice(&cand_list));
            }
            q.write_buffer(&self.tri_cand_offsets, 0, bytemuck::cast_slice(&tri_off));
            if !tri_list.is_empty() {
                q.write_buffer(&self.tri_cand_boxes, 0, bytemuck::cast_slice(&tri_list));
            }
        }
        q.write_buffer(&self.params, 0, bytemuck::cast_slice(&gpu_params));
        q.write_buffer(&self.info_buf, 0, bytemuck::cast_slice(&info_vals));

        let mut enc = d.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: None });
        {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: None,
                timestamp_writes: None,
            });
            pass.set_pipeline(&self.state.pipeline);
            pass.set_bind_group(0, &self.bind_group, &[]);
            pass.dispatch_workgroups(1, 1, 1);
        }
        let bytes = (n * 3 * 4) as u64;
        // 位置与速度打包进同一个 staging（一次 map/poll 往返，减少固定同步开销）。
        enc.copy_buffer_to_buffer(&self.pos, 0, &self.staging, 0, bytes);
        enc.copy_buffer_to_buffer(&self.vel, 0, &self.staging, bytes, bytes);
        if frame_mode {
            enc.copy_buffer_to_buffer(&self.prev_fixed, 0, &self.staging, bytes * 2, bytes);
        }
        q.submit(Some(enc.finish()));

        let read_bytes = if frame_mode { bytes * 3 } else { bytes * 2 };
        let Some(data) = read_map(d, &self.staging, read_bytes) else {
            return false;
        };
        let count = n * 3;
        for i in 0..count {
            let o = i * 4;
            out[i] = f32::from_ne_bytes([data[o], data[o + 1], data[o + 2], data[o + 3]]);
            let vo = o + bytes as usize;
            out[count + i] =
                f32::from_ne_bytes([data[vo], data[vo + 1], data[vo + 2], data[vo + 3]]);
            if frame_mode {
                let po = vo + bytes as usize;
                out[count * 2 + i] =
                    f32::from_ne_bytes([data[po], data[po + 1], data[po + 2], data[po + 3]]);
            }
        }
        true
    }
}

impl Session {
    /// 帧级批处理：在 GPU 状态上连续执行 `fixed_steps` 个固定步（每个固定步含完整子步/接触），
    /// 一次上传/一次读回。输出 `9*n` 个 f32：最终位置、最终速度、最后一个固定步开始前的位置
    /// （供 Java 端 `previousPositions` 插值）。支持多个合并世界盒（>4 时自动构建顶点/三角面
    /// 候选盒 CSR，帧首按整帧位移外扩余量；候选超容量时回退直接遍历），不处理布料自碰撞
    /// （由调用方在自碰撞关闭时使用）。
    pub fn run_frame(
        &self,
        positions: &[f32],
        velocities: &[f32],
        boxes: &[f32],
        params: &[f32],
        fixed_steps: usize,
        out: &mut [f32],
    ) -> bool {
        match self.inner.lock() {
            Ok(mut inner) => inner.run(
                positions,
                velocities,
                boxes,
                params,
                0,
                0,
                out,
                self.passes,
                true,
                fixed_steps,
            ),
            Err(_) => false,
        }
    }
}

impl ClothGpuSolver for Session {
    fn run_substeps(
        &self,
        positions: &[f32],
        velocities: &[f32],
        boxes: &[f32],
        params: &[f32],
        first_substep: usize,
        last_substep: usize,
        out: &mut [f32],
    ) -> bool {
        match self.inner.lock() {
            Ok(mut inner) => inner.run(
                positions,
                velocities,
                boxes,
                params,
                first_substep,
                last_substep,
                out,
                self.passes,
                false,
                1,
            ),
            Err(_) => false,
        }
    }

    fn backend_name(&self) -> &'static str {
        self.backend
    }
}

/// 由 physics_lib 的 12 个 f32 参数计算 GPU 参数块，返回 (参数块, 子步数, 迭代数)。
fn build_gpu_params(p: &[f32]) -> Option<([f32; 16], usize, usize)> {
    if p.len() != physics_lib::CLOTH_PARAM_COUNT {
        return None;
    }
    for &v in p {
        if !v.is_finite() {
            return None;
        }
    }
    let dt = p[0] as f64;
    if !(dt > 0.0) {
        return None;
    }
    let substeps_f = p[10] as f64;
    let iterations_f = p[11] as f64;
    let substeps = substeps_f.round() as usize;
    let iterations = iterations_f.round() as usize;
    if !(1..=16).contains(&substeps)
        || (substeps_f - substeps as f64).abs() > 1.0e-3
        || !(1..=8).contains(&iterations)
        || (iterations_f - iterations as f64).abs() > 1.0e-3
    {
        return None;
    }
    let damping = p[7] as f64;
    let friction = p[8] as f64;
    let thickness = p[9] as f64;
    if damping < 0.0 || !(0.0..=1.0).contains(&friction) || thickness < 0.0 {
        return None;
    }
    let h = dt / substeps as f64;
    let damp_factor = (-damping * h).exp();
    let speed_limit = if thickness > 0.0 { thickness / h } else { 1.0e30 };
    let face_thickness = (thickness * 0.9).max(0.0);
    let max_push = (face_thickness * 3.0).max(1.0e-4);
    let ax = p[1] as f64 + p[4] as f64;
    let ay = p[2] as f64 + p[5] as f64;
    let az = p[3] as f64 + p[6] as f64;
    let mut out = [0.0f32; 16];
    out[0] = h as f32;
    out[1] = (damp_factor as f32).max(0.0);
    out[2] = (speed_limit.min(1.0e30)) as f32;
    out[3] = thickness as f32;
    out[4] = face_thickness as f32;
    out[5] = friction as f32;
    out[6] = max_push as f32;
    out[7] = ax as f32;
    out[8] = ay as f32;
    out[9] = az as f32;
    out[10] = iterations as f32;
    out[11] = (1.0 / h) as f32;
    Some((out, substeps, iterations))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn brute_force(boxes: &[f32], lo: [f32; 3], hi: [f32; 3]) -> Vec<u32> {
        (0..boxes.len() / 6)
            .filter(|&bi| box_overlap(boxes, bi, lo, hi))
            .map(|bi| bi as u32)
            .collect()
    }

    #[test]
    fn box_grid_matches_bruteforce_with_random_queries() {
        let mut seed = 0x1234_5678_9abc_def0u64;
        let mut rnd = || -> f32 {
            seed = seed
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            ((seed >> 33) as f32) / ((1u64 << 31) as f32)
        };
        let mut boxes: Vec<f32> = Vec::new();
        for _ in 0..180 {
            let x = rnd() * 16.0 - 8.0;
            let z = rnd() * 16.0 - 8.0;
            let y = rnd() * 2.0;
            let w = 0.5 + rnd() * 1.5;
            let h = 0.5 + rnd() * 2.0;
            let d = 0.5 + rnd() * 1.5;
            boxes.extend_from_slice(&[x, y, z, x + w, y + h, z + d]);
        }
        // 巨型地面盒（覆盖很多网格单元）+ 一个重复盒。
        boxes.extend_from_slice(&[-20.0, -1.0, -20.0, 20.0, 0.0, 20.0]);
        let dup = boxes[..6].to_vec();
        boxes.extend_from_slice(&dup);
        let grid = BoxGrid::build(&boxes);
        let mut seen = vec![0u32; boxes.len() / 6];
        let mut out = Vec::new();
        let mut stamp = 0u32;
        for q in 0..240 {
            let lo = [rnd() * 24.0 - 12.0, rnd() * 4.0 - 1.5, rnd() * 24.0 - 12.0];
            let hi = [
                lo[0] + 0.2 + rnd() * 6.0,
                lo[1] + 0.2 + rnd() * 3.0,
                lo[2] + 0.2 + rnd() * 6.0,
            ];
            stamp = stamp.wrapping_add(1);
            grid.query(&boxes, lo, hi, &mut out, &mut seen, stamp);
            assert_eq!(out, brute_force(&boxes, lo, hi), "query {q} must match brute force");
        }
    }

    #[test]
    fn box_grid_empty_and_outside_queries_are_safe() {
        let empty = BoxGrid::build(&[]);
        let mut out = vec![7u32];
        let mut seen: Vec<u32> = Vec::new();
        empty.query(&[], [0.0; 3], [1.0; 3], &mut out, &mut seen, 1);
        assert!(out.is_empty());
        let boxes = [0.0_f32, 0.0, 0.0, 1.0, 1.0, 1.0];
        let grid = BoxGrid::build(&boxes);
        let mut seen = vec![0u32; 1];
        grid.query(&boxes, [10.0; 3], [11.0; 3], &mut out, &mut seen, 1);
        assert!(out.is_empty());
        grid.query(&boxes, [-1.0; 3], [0.5; 3], &mut out, &mut seen, 2);
        assert_eq!(out, vec![0]);
    }
}
