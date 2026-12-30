//! GPU 深轮采样后端（wgpu）—— P1.1 批量 + 稀疏采样。
//!
//! 职责边界：只负责「场景上传显存 + 把一批稀疏采样点投影成内点/守卫位图」，
//! 通过 [`voxel_lib::gpu::GpuDeepSampler`] 交回 `voxelize`。变体选择、前缀和、
//! 守卫样本的 f64 复核都在 voxel_lib（CPU），输出语义与后端无关。
//!
//! 关键设计（P1 实测逐格提交比 CPU 慢 3~4 倍后重构）：
//! - **稀疏**：CPU 只提交 `deep_lookup == 0`（无法推断、必须实测）的采样索引；
//! - **批量**：后台批处理线程把并发请求合并成**一次 dispatch**（一个线程 = 一个采样点），
//!   队列积累到样本上限或 150µs 后统一提交，彻底消除逐格提交的固定开销；
//! - **低回传**：只回读批内结果位图（每 32 个样本 4 字节），再按请求切片。

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, OnceLock};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use wgpu::util::DeviceExt;
use voxel_lib::gpu::{GpuDeepSampler, GpuSceneData, SparseOutcome};

/// 单批最多样本数（1M 样本 → positions 16MB / 结果位图 125KB×2）。
const MAX_SAMPLES_PER_BATCH: usize = 1 << 20;
const MAX_CELLS_PER_BATCH: usize = 4096;
/// 批处理合并窗口：等待更多并发请求的时间。
const COALESCE: Duration = Duration::from_micros(150);
/// 采样调用等待批处理回复的上限；超时则锁存失败并回退 CPU，避免永久阻塞。
/// 正常路径回读仍用阻塞 `Maintain::Wait`（保持最低延迟）；设备卡死时本超时保证
/// 调用方拿到 None 并回退，后台线程由 Drop 的有界等待 detach 兜底。
const SAMPLE_TIMEOUT: Duration = Duration::from_secs(30);
/// Session 析构时等待批处理线程退出的宽限；超时则 detach（线程持有 Arc<Core>，内存安全），
/// 避免 GPU 驱动异常时调用方被 join 永久卡住。
const DROP_GRACE: Duration = Duration::from_millis(500);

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

    /// 配置值 → 候选后端顺序：0 关闭（空）；1 自动（Vulkan 优先，失败依次回退
    /// DX12、GL）；2/3/4 强制对应后端。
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
    pipeline: wgpu::ComputePipeline,
    bind_layout: wgpu::BindGroupLayout,
    /// 仅用于日志/诊断（当前主路径通过 Session::backend_name 读取）。
    #[allow(dead_code)]
    backend: Backend,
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
                label: Some("voxel_gpu"),
                required_features: wgpu::Features::empty(),
                required_limits: limits,
                ..Default::default()
            },
            None,
        ))
        .ok()?;
        device.push_error_scope(wgpu::ErrorFilter::Validation);
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("voxel_gpu-sparse"),
            source: wgpu::ShaderSource::Wgsl(include_str!("shaders/voxel_sparse.wgsl").into()),
        });
        let read = |binding: u32| wgpu::BindGroupLayoutEntry {
            binding,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Buffer {
                ty: wgpu::BufferBindingType::Storage { read_only: true },
                has_dynamic_offset: false,
                min_binding_size: None,
            },
            count: None,
        };
        let rw = |binding: u32| wgpu::BindGroupLayoutEntry {
            binding,
            visibility: wgpu::ShaderStages::COMPUTE,
            ty: wgpu::BindingType::Buffer {
                ty: wgpu::BufferBindingType::Storage { read_only: false },
                has_dynamic_offset: false,
                min_binding_size: None,
            },
            count: None,
        };
        let entries = [
            read(0),
            read(1),
            read(2),
            read(3),
            read(4),
            wgpu::BindGroupLayoutEntry {
                binding: 5,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Uniform,
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            },
            rw(6),
            rw(7),
        ];
        let bind_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("voxel_gpu-bgl"),
            entries: &entries,
        });
        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("voxel_gpu-pl"),
            bind_group_layouts: &[&bind_layout],
            push_constant_ranges: &[],
        });
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("voxel_gpu"),
            layout: Some(&pipeline_layout),
            module: &shader,
            entry_point: Some("main"),
            compilation_options: Default::default(),
            cache: None,
        });
        let err = pollster::block_on(device.pop_error_scope());
        if let Some(e) = err {
            eprintln!("[voxel_gpu] 后端 {} 初始化失败: {e}", backend.name());
            return None;
        }
        Some(State { device, queue, pipeline, bind_layout, backend })
    }
}

struct Request {
    cell: [i32; 3],
    res: u32,
    solid: bool,
    samples: Vec<u32>,
    reply: mpsc::Sender<Option<SparseOutcome>>,
}

#[derive(Default)]
struct QueueState {
    pending: Vec<Request>,
    stop: bool,
}

/// 单会话的 GPU 资源（场景缓冲常驻；批处理共用一套动态缓冲）。
/// 场景缓冲只通过 bind group 使用，字段本身不直接读取，故允许 dead_code。
#[allow(dead_code)]
struct Core {
    state: Arc<State>,
    /// `GpuSceneData::build` 选定的整数原点；采样点用 `cell - origin` 局部化。
    origin: [i32; 3],
    /// 批处理失败/超时后锁存，后续请求直接回退 CPU。
    failed: Arc<AtomicBool>,
    node_bounds: wgpu::Buffer,
    node_ctrl: wgpu::Buffer,
    tris: wgpu::Buffer,
    tri_orient: wgpu::Buffer,
    positions: wgpu::Buffer,
    uniform: wgpu::Buffer,
    out_bits: wgpu::Buffer,
    out_guard: wgpu::Buffer,
    staging_bits: wgpu::Buffer,
    staging_guard: wgpu::Buffer,
    bind_group: wgpu::BindGroup,
}

impl Core {
    fn new(state: Arc<State>, scene: &GpuSceneData, failed: Arc<AtomicBool>) -> Option<Self> {
        let d = &state.device;
        let node_bounds = d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gpu-node-bounds"),
            contents: bytemuck::cast_slice(&scene.node_bounds),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let node_ctrl = d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gpu-node-ctrl"),
            contents: bytemuck::cast_slice(&scene.node_ctrl),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let tris = d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gpu-tris"),
            contents: bytemuck::cast_slice(&scene.tri),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let tri_orient = d.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gpu-tri-orient"),
            contents: bytemuck::cast_slice(&scene.tri_orient),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let positions = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-positions"),
            size: (MAX_SAMPLES_PER_BATCH * 16) as u64,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let uniform = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-uniform"),
            size: 32,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let words = MAX_SAMPLES_PER_BATCH / 32;
        let out_bits = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-out-bits"),
            size: (words * 4) as u64,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let out_guard = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-out-guard"),
            size: (words * 4) as u64,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let staging_bits = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-staging-bits"),
            size: (words * 4) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let staging_guard = d.create_buffer(&wgpu::BufferDescriptor {
            label: Some("gpu-staging-guard"),
            size: (words * 4) as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let bind_group = d.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("gpu-bg"),
            layout: &state.bind_layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: node_bounds.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: node_ctrl.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: tris.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: tri_orient.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: positions.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 5, resource: uniform.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 6, resource: out_bits.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 7, resource: out_guard.as_entire_binding() },
            ],
        });
        Some(Core {
            state, origin: scene.origin, failed, node_bounds, node_ctrl, tris, tri_orient, positions, uniform,
            out_bits, out_guard, staging_bits, staging_guard, bind_group,
        })
    }

    /// 执行一个批次：把稀疏采样点投影成内点/守卫位图，按请求切分后回传。
    fn run_batch(&self, batch: Vec<Request>) {
        if self.failed.load(Ordering::Relaxed) {
            for r in batch {
                let _ = r.reply.send(None);
            }
            return;
        }
        let d = &self.state.device;
        let q = &self.state.queue;
        let total: usize = batch.iter().map(|r| r.samples.len()).sum();
        if total == 0 || total > MAX_SAMPLES_PER_BATCH {
            let ok = total == 0;
            for r in batch {
                let _ = r.reply.send(if ok { Some(SparseOutcome { inside: Vec::new(), guard: Vec::new() }) } else { None });
            }
            return;
        }

        let mut positions: Vec<[f32; 4]> = Vec::with_capacity(total);
        for r in batch.iter() {
            let inv = 1.0 / r.res as f32;
            let res = r.res as u32;
            // 与场景同一原点：cell 是世界整数坐标，先做 i64 整数差再转 f32，
            // 避免大世界坐标在 f32 中丢掉亚格小数位。
            let base = [
                (r.cell[0] as i64 - self.origin[0] as i64) as f32,
                (r.cell[1] as i64 - self.origin[1] as i64) as f32,
                (r.cell[2] as i64 - self.origin[2] as i64) as f32,
            ];
            for &idx in r.samples.iter() {
                let i = idx / (res * res);
                let rem = idx - i * res * res;
                let j = rem / res;
                let k = rem - j * res;
                positions.push([
                    base[0] + (i as f32 + 0.5) * inv,
                    base[1] + (j as f32 + 0.5) * inv,
                    base[2] + (k as f32 + 0.5) * inv,
                    if r.solid { 1.0 } else { 0.0 },
                ]);
            }
        }
        q.write_buffer(&self.positions, 0, bytemuck::cast_slice(&positions));
        let params: [u32; 4] = [total as u32, 0, 0, 0];
        q.write_buffer(&self.uniform, 0, bytemuck::cast_slice(&params));

        let words = total.div_ceil(32);
        let bytes = (words * 4) as u64;
        // 结果缓冲按批复用，必须先清零（atomicOr 不会覆盖上一批残留位）
        let zeros = vec![0u8; bytes as usize];
        q.write_buffer(&self.out_bits, 0, &zeros);
        q.write_buffer(&self.out_guard, 0, &zeros);
        let mut enc = d.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: None });
        {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
            pass.set_pipeline(&self.state.pipeline);
            pass.set_bind_group(0, &self.bind_group, &[]);
            pass.dispatch_workgroups(total.div_ceil(256) as u32, 1, 1);
        }
        enc.copy_buffer_to_buffer(&self.out_bits, 0, &self.staging_bits, 0, bytes);
        enc.copy_buffer_to_buffer(&self.out_guard, 0, &self.staging_guard, 0, bytes);
        q.submit(Some(enc.finish()));

        let (bits, guard) = match (
            read_map(d, &self.staging_bits, bytes),
            read_map(d, &self.staging_guard, bytes),
        ) {
            (Some(b), Some(g)) => (b, g),
            _ => {
                self.failed.store(true, Ordering::Relaxed);
                for r in batch {
                    let _ = r.reply.send(None);
                }
                return;
            }
        };
        let bits: Vec<u32> = bits.chunks_exact(4).map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]])).collect();
        let guard: Vec<u32> = guard.chunks_exact(4).map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]])).collect();

        let mut offset = 0usize;
        for r in batch.into_iter() {
            let n = r.samples.len();
            let nw = n.div_ceil(32);
            let mut inside = vec![0u32; nw];
            let mut g = vec![0u32; nw];
            for i in 0..n {
                let gi = offset + i;
                if (bits[gi / 32] >> (gi % 32)) & 1 != 0 {
                    inside[i / 32] |= 1u32 << (i % 32);
                }
                if (guard[gi / 32] >> (gi % 32)) & 1 != 0 {
                    g[i / 32] |= 1u32 << (i % 32);
                }
            }
            offset += n;
            let _ = r.reply.send(Some(SparseOutcome { inside, guard: g }));
        }
    }
}

/// 回读映射缓冲（阻塞直到驱动完成，正常路径最低延迟）。
///
/// 设备卡死时这里可能一直阻塞；调用方 `sample_sparse` 的 `SAMPLE_TIMEOUT` 会返回
/// None 并锁存失败，`Session::drop` 有界等待后 detach，避免调用方被永久拖住。
fn read_map(device: &wgpu::Device, buffer: &wgpu::Buffer, bytes: u64) -> Option<Vec<u8>> {
    let slice = buffer.slice(0..bytes.max(4));
    let (tx, rx) = mpsc::channel();
    slice.map_async(wgpu::MapMode::Read, move |r| { let _ = tx.send(r); });
    let _ = device.poll(wgpu::Maintain::Wait);
    rx.recv().ok()?.ok()?;
    let out = slice.get_mapped_range().to_vec();
    buffer.unmap();
    Some(out)
}

/// 一次体素化调用的 GPU 会话：场景常驻 + 后台批处理线程。
pub struct Session {
    queue: Arc<(Mutex<QueueState>, Condvar)>,
    handle: Option<JoinHandle<()>>,
    failed: Arc<AtomicBool>,
    backend: &'static str,
}

impl Session {
    /// 按配置模式创建会话；模式 0/未知或后端不可用时返回 Err（调用方回退 CPU）。
    pub fn new(scene: &GpuSceneData, mode: i32) -> Result<Self, String> {
        let mut last_err = String::from("GPU 关闭");
        for backend in Backend::chain(mode) {
            let state = match get_state(backend) {
                Some(s) => s,
                None => {
                    last_err = format!("{} 不可用", backend.name());
                    continue;
                }
            };
            let failed = Arc::new(AtomicBool::new(false));
            let core = match Core::new(state, scene, failed.clone()) {
                Some(c) => Arc::new(c),
                None => {
                    last_err = format!("{} 会话创建失败", backend.name());
                    continue;
                }
            };
            let queue = Arc::new((Mutex::new(QueueState::default()), Condvar::new()));
            let q2 = queue.clone();
            let core2 = core.clone();
            let handle = std::thread::Builder::new()
                .name("voxel-gpu-batch".into())
                .spawn(move || batch_loop(core2, q2))
                .map_err(|e| format!("批处理线程创建失败: {e}"))?;
            return Ok(Session { queue, handle: Some(handle), failed, backend: backend.name() });
        }
        Err(last_err)
    }

    pub fn backend_name(&self) -> &'static str {
        self.backend
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        {
            let (lock, cv) = &*self.queue;
            if let Ok(mut st) = lock.lock() {
                st.stop = true;
            }
            cv.notify_all();
        }
        if let Some(h) = self.handle.take() {
            // 有界等待：正常路径线程几乎立刻退出；GPU 失败/卡死时最多等 DROP_GRACE，
            // 之后 detach（线程仍持有 Arc<Core>，内存安全），避免 join 永久阻塞调用方。
            let deadline = Instant::now() + DROP_GRACE;
            while !h.is_finished() && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(2));
            }
            if h.is_finished() {
                let _ = h.join();
            }
        }
    }
}

impl GpuDeepSampler for Session {
    fn sample_sparse(
        &self,
        cell: [i32; 3],
        res: u32,
        solid: bool,
        samples: &[u32],
    ) -> Option<SparseOutcome> {
        if !(res == 32 || res == 64) {
            return None;
        }
        if samples.is_empty() {
            return Some(SparseOutcome { inside: Vec::new(), guard: Vec::new() });
        }
        if self.failed.load(Ordering::Relaxed) {
            return None;
        }
        let (tx, rx) = mpsc::channel();
        {
            let (lock, cv) = &*self.queue;
            let mut st = lock.lock().ok()?;
            st.pending.push(Request {
                cell,
                res,
                solid,
                samples: samples.to_vec(),
                reply: tx,
            });
            cv.notify_all();
        }
        // 有界等待批处理回复；若批处理线程卡死或会话已被另一请求标记失败，尽快回退 CPU。
        let deadline = Instant::now() + SAMPLE_TIMEOUT;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                self.failed.store(true, Ordering::Relaxed);
                return None;
            }
            match rx.recv_timeout(remaining.min(Duration::from_millis(100))) {
                Ok(opt) => {
                    if opt.is_none() {
                        self.failed.store(true, Ordering::Relaxed);
                    }
                    return opt;
                }
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    if self.failed.load(Ordering::Relaxed) {
                        return None;
                    }
                }
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    self.failed.store(true, Ordering::Relaxed);
                    return None;
                }
            }
        }
    }

    fn backend_name(&self) -> &'static str {
        Session::backend_name(self)
    }
}

fn batch_loop(core: Arc<Core>, queue: Arc<(Mutex<QueueState>, Condvar)>) {
    let (lock, cv) = &*queue;
    loop {
        let mut st = match lock.lock() {
            Ok(s) => s,
            Err(_) => return,
        };
        while st.pending.is_empty() && !st.stop {
            st = match cv.wait(st) {
                Ok(s) => s,
                Err(_) => return,
            };
        }
        if st.stop {
            return;
        }
        let deadline = Instant::now() + COALESCE;
        loop {
            let samples: usize = st.pending.iter().map(|r| r.samples.len()).sum();
            if samples >= MAX_SAMPLES_PER_BATCH || st.pending.len() >= MAX_CELLS_PER_BATCH || st.stop {
                break;
            }
            let now = Instant::now();
            if now >= deadline {
                break;
            }
            match cv.wait_timeout(st, deadline - now) {
                Ok((s, _)) => {
                    st = s;
                    if st.stop { break; }
                }
                Err(_) => return,
            }
        }
        let mut taken = 0usize;
        let mut samples = 0usize;
        for r in st.pending.iter() {
            if taken >= MAX_CELLS_PER_BATCH || samples + r.samples.len() > MAX_SAMPLES_PER_BATCH {
                break;
            }
            samples += r.samples.len();
            taken += 1;
        }
        if taken == 0 {
            taken = 1;
        }
        let batch: Vec<Request> = st.pending.drain(0..taken).collect();
        drop(st);
        core.run_batch(batch);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auto_chain_falls_back_in_order() {
        assert_eq!(
            Backend::chain(1),
            vec![Backend::Vulkan, Backend::Dx12, Backend::Gl]
        );
        assert_eq!(Backend::chain(2), vec![Backend::Vulkan]);
        assert_eq!(Backend::chain(3), vec![Backend::Dx12]);
        assert_eq!(Backend::chain(4), vec![Backend::Gl]);
        assert!(Backend::chain(0).is_empty());
        assert!(Backend::chain(99).is_empty());
    }

    /// 超过单批上限会触发一次失败；此后会话应锁存失败并立即回退，且 drop 不阻塞。
    #[test]
    fn oversized_batch_latches_failure_and_short_circuits() {
        let verts = [0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0];
        let faces = [0, 1, 2];
        let scene = GpuSceneData::build(&verts, &faces);
        let session = match Session::new(&scene, 2) {
            Ok(s) => s,
            Err(_) => return,
        };
        let huge: Vec<u32> = (0..=MAX_SAMPLES_PER_BATCH as u32).collect();
        assert!(session.sample_sparse([0, 0, 0], 32, true, &huge).is_none());

        let t = Instant::now();
        assert!(session.sample_sparse([0, 0, 0], 32, true, &[0]).is_none());
        assert!(
            t.elapsed() < Duration::from_millis(500),
            "failed session must short-circuit GPU fallback"
        );
        let d = Instant::now();
        drop(session);
        assert!(
            d.elapsed() < Duration::from_secs(2),
            "Session::drop must not hang after a failed batch"
        );
    }
}
