//! What the application's performance overlay shows (glue5's ui/perf.rs):
//! the last frames' times on the renderer's thread and on the GPU, and the
//! renderer's counts, gathered only while it is on.
//!
//! GPU time is each batch's span on the GPU, summed over a frame's batches
//! (the game's rendering: what presenting adds, the upscaling and the
//! overlay, is not in it): on Apple GPUs from its command buffers'
//! completion times, elsewhere from timestamps of empty compute passes
//! (GPUs without timestamps leave it out).

use std::collections::VecDeque;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::time::{Duration, Instant};

use crate::done::{Staging, StagingPool, Work};

/// Frames kept for the graph.
pub const FRAMES: usize = 120;

static ON: AtomicBool = AtomicBool::new(false);
/// Android PowerManager thermal status (0..6); 255 means unavailable.
static THERMAL_STATUS: AtomicU8 = AtomicU8::new(255);
static MEMORY_PRESSURE: AtomicBool = AtomicBool::new(false);
static LIVE: Mutex<Live> = Mutex::new(Live::new());
static SMART: Mutex<SmartState> = Mutex::new(SmartState::new());

struct SmartState {
    enabled: bool,
    auto_apply: bool,
    target_fps: u32,
    controller: Option<crate::adaptive::Controller>,
    recommendation: Option<u32>,
    bottleneck: Option<&'static str>,
}

impl SmartState {
    const fn new() -> Self {
        Self { enabled: false, auto_apply: false, target_fps: 60, controller: None, recommendation: None, bottleneck: None }
    }
}

/// Enables the opt-in adaptive analyser and sets the player's current FPS target.
/// A zero target means uncapped; the analyser conservatively uses 60 as its baseline.
pub fn set_smart_performance(enabled: bool, target_fps: u32, auto_apply: bool) {
    let target = if target_fps == 0 { 60 } else { target_fps.clamp(30, 60) };
    let mut smart = SMART.lock().unwrap();
    if !enabled {
        smart.enabled = false;
        smart.auto_apply = false;
        smart.controller = None;
        smart.recommendation = None;
        smart.bottleneck = None;
        return;
    }
    if !smart.enabled || smart.target_fps != target {
        smart.controller = Some(if cfg!(target_os = "android") {
            crate::adaptive::Controller::new_mobile(target)
        } else {
            crate::adaptive::Controller::new(target)
        });
        smart.recommendation = None;
        smart.bottleneck = None;
    }
    smart.enabled = true;
    smart.auto_apply = auto_apply;
    smart.target_fps = target;
}

/// Current live cap selected by the analyser, only when automatic pacing is
/// explicitly enabled. This is applied to presentation pacing, not persisted
/// back into the user's preferred max_fps setting.
pub fn effective_fps_cap() -> Option<u32> {
    let smart = SMART.lock().unwrap();
    if !smart.enabled || !smart.auto_apply { return None; }
    let mut cap = smart.controller.as_ref().map_or(smart.target_fps, |controller| controller.fps_cap());
    match THERMAL_STATUS.load(Ordering::Relaxed) {
        4..=6 => cap = cap.min(30), // critical / emergency / shutdown warning
        3 => cap = cap.min(45),     // severe
        _ => {}
    }
    Some(cap)
}

/// Receives Android PowerManager thermal status. 255 clears unavailable data.
pub fn set_thermal_status(status: Option<u8>) {
    THERMAL_STATUS.store(status.map_or(255, |value| value.min(6)), Ordering::Relaxed);
}

/// Enables tighter cache limits when Android reports critically low free RAM.
pub fn set_memory_pressure(pressure: bool) {
    MEMORY_PRESSURE.store(pressure, Ordering::Relaxed);
}

/// Poll Android's available RAM at most once per second. Under pressure, the
/// upload staging pool retains less mapped memory for reuse.
static MEMORY_LAST_POLL: Mutex<Option<Instant>> = Mutex::new(None);

pub fn poll_memory_pressure() {
    #[cfg(target_os = "android")]
    {
        let mut last = MEMORY_LAST_POLL.lock().unwrap();
        if last.is_some_and(|at| at.elapsed() < Duration::from_secs(1)) {
            return;
        }
        *last = Some(Instant::now());
        if let Ok(info) = std::fs::read_to_string("/proc/meminfo") {
            if let Some(kb) = info.lines().find_map(|line| {
                line.strip_prefix("MemAvailable:")
                    .and_then(|value| value.split_whitespace().next())
                    .and_then(|value| value.parse::<u64>().ok())
            }) {
                set_memory_pressure(kb < 768 * 1024);
            }
        }
    }
}

/// Poll Android's PowerManager thermal status file at most once per second.
static THERMAL_LAST_POLL: Mutex<Option<Instant>> = Mutex::new(None);

pub fn poll_thermal_status() {
    #[cfg(target_os = "android")]
    {
        let mut last = THERMAL_LAST_POLL.lock().unwrap();
        if last.is_some_and(|at| at.elapsed() < Duration::from_secs(1)) {
            return;
        }
        *last = Some(Instant::now());
        if let Some(dir) = std::env::var_os("GLUE5_APP_FILES_DIR") {
            let path = std::path::PathBuf::from(dir).join("thermal-status");
            if let Ok(value) = std::fs::read_to_string(path) {
                set_thermal_status(value.trim().parse::<u8>().ok());
            }
        }
    }
}

pub(crate) fn memory_pressure() -> bool {
    MEMORY_PRESSURE.load(Ordering::Relaxed)
}

/// The overlay's figures and optional Smart Performance recommendation.
#[derive(Clone, Default)]
pub struct Snapshot {
    /// Present-to-present intervals, in milliseconds, oldest first.
    pub frame_ms: Vec<f32>,
    /// The renderer thread's busy time per frame, in milliseconds.
    pub render_ms: Vec<f32>,
    /// GPU time per frame, in milliseconds (empty: not measured here).
    pub gpu_ms: Vec<f32>,
    /// The last frame's draws, passes and submits.
    pub draws: u32,
    pub passes: u32,
    pub submits: u32,
    /// What the renderer holds in textures and buffers, in bytes.
    pub gpu_bytes: u64,
    /// Whether the opt-in Smart Performance analyser is active.
    pub smart_enabled: bool,
    /// Suggested cap, when sustained measurements justify a change.
    pub smart_recommended_cap: Option<u32>,
    /// Conservative diagnosis from measured renderer/GPU time; advisory only.
    pub smart_bottleneck: Option<&'static str>,
}

struct Live {
    frame_ms: VecDeque<f32>,
    render_ms: VecDeque<f32>,
    gpu_ms: VecDeque<f32>,
    counts: (u32, u32, u32),
    gpu_bytes: u64,
    /// GPU seconds of the frame's batches completed so far.
    #[cfg(target_vendor = "apple")]
    gpu_pending: f64,
}

impl Live {
    const fn new() -> Live {
        Live {
            frame_ms: VecDeque::new(),
            render_ms: VecDeque::new(),
            gpu_ms: VecDeque::new(),
            counts: (0, 0, 0),
            gpu_bytes: 0,
            #[cfg(target_vendor = "apple")]
            gpu_pending: 0.0,
        }
    }
}

fn push(q: &mut VecDeque<f32>, v: f32) {
    if q.len() == FRAMES {
        q.pop_front();
    }
    q.push_back(v);
}

/// Turns the gathering on or off (off forgets what it had).
pub fn set_on(on: bool) {
    if ON.swap(on, Ordering::Relaxed) && !on {
        *LIVE.lock().unwrap() = Live::new();
    }
}

pub(crate) fn on() -> bool {
    ON.load(Ordering::Relaxed)
}

pub fn snapshot() -> Snapshot {
    let live = LIVE.lock().unwrap();
    let smart = SMART.lock().unwrap();
    Snapshot {
        frame_ms: live.frame_ms.iter().copied().collect(),
        render_ms: live.render_ms.iter().copied().collect(),
        gpu_ms: live.gpu_ms.iter().copied().collect(),
        draws: live.counts.0,
        passes: live.counts.1,
        submits: live.counts.2,
        gpu_bytes: live.gpu_bytes,
        smart_enabled: smart.enabled,
        smart_recommended_cap: smart.recommendation,
        smart_bottleneck: smart.bottleneck,
    }
}

/// The renderer's counters at the last frame, to take the next one's from.
#[derive(Default)]
pub(crate) struct Mark {
    draws: u64,
    passes: u64,
    epoch: u64,
    busy: Duration,
    /// When a frame was last taken.
    at: Option<Instant>,
    /// When the memory was last added up.
    memory_at: Option<Instant>,
}

impl Mark {
    /// A frame was presented, `ms` after the one before: what it took from
    /// the counters (`draws`, `passes`, `busy` since the statistics were
    /// last logged, `epoch` the submits so far). True when the memory is
    /// due to be added up ([`gpu_bytes`]).
    pub(crate) fn frame(&mut self, ms: f32, draws: u64, passes: u64, busy: Duration, epoch: u64) -> bool {
        let mut live = LIVE.lock().unwrap();
        push(&mut live.frame_ms, ms);
        {
            let mut smart = SMART.lock().unwrap();
            if smart.enabled {
                // Judge the live frame against the cap currently in force,
                // not the aspirational ceiling. A stable 45-FPS fallback must
                // not be misclassified as overloaded against a 60-FPS budget.
                let budget_fps = smart.controller.as_ref().map_or(smart.target_fps, |controller| controller.fps_cap());
                let budget_ms = 1000.0 / budget_fps as f32;
                let render_ms = live.render_ms.back().copied();
                let gpu_ms = live.gpu_ms.back().copied();
                smart.bottleneck = match (render_ms, gpu_ms) {
                    (Some(render), Some(gpu)) if gpu >= budget_ms * 0.80 && gpu >= render => Some("GPU-bound"),
                    (Some(render), Some(gpu)) if render >= budget_ms * 0.80 => Some("renderer-bound"),
                    (Some(render), None) if render >= budget_ms * 0.80 => Some("renderer-bound"),
                    (Some(_), Some(_)) if ms > budget_ms * 1.12 => Some("frame-pacing"),
                    (Some(_), None) if ms > budget_ms * 1.12 => Some("frame-pacing"),
                    (Some(_), Some(_)) => Some("headroom"),
                    _ => None,
                };
                if let Some(controller) = smart.controller.as_mut() {
                    if let crate::adaptive::Decision::RecommendCap { fps_cap } =
                        controller.observe(crate::adaptive::FrameMetrics { frame_ms: ms, render_ms, gpu_ms }, budget_ms)
                    {
                        smart.recommendation = Some(fps_cap);
                    }
                }
            }
        }
        // The statistics' counters restart at each log, and nothing was
        // taken while the overlay was off: what they hold then is not this
        // frame's, so it only becomes the base (the last figures stay).
        let fresh = self.at.is_some_and(|t| t.elapsed() < Duration::from_millis(500));
        self.at = Some(Instant::now());
        if fresh && draws >= self.draws && passes >= self.passes && busy >= self.busy {
            push(&mut live.render_ms, (busy - self.busy).as_secs_f32() * 1000.0);
            let submits = epoch.saturating_sub(self.epoch);
            live.counts = ((draws - self.draws) as u32, (passes - self.passes) as u32, submits as u32);
        }
        (self.draws, self.passes, self.busy, self.epoch) = (draws, passes, busy, epoch);
        let due = self.memory_at.is_none_or(|t| t.elapsed() >= Duration::from_secs(1));
        if due {
            self.memory_at = Some(Instant::now());
        }
        due
    }

    /// Starts over (the statistics' counters were reset).
    pub(crate) fn reset(&mut self) {
        (self.draws, self.passes, self.busy) = (0, 0, Duration::ZERO);
        self.at = None;
    }
}

pub(crate) fn gpu_bytes(bytes: u64) {
    LIVE.lock().unwrap().gpu_bytes = bytes;
}

#[cfg(not(target_vendor = "apple"))]
fn gpu_frame(ms: f32) {
    push(&mut LIVE.lock().unwrap().gpu_ms, ms);
}

/// Times the GPU's batches, at each flush.
pub(crate) struct GpuTimer {
    #[cfg(not(target_vendor = "apple"))]
    timestamps: Option<Timestamps>,
}

/// A frame's timestamps on their way back, in `buffer`.
#[cfg(not(target_vendor = "apple"))]
pub(crate) struct Pending {
    buffer: wgpu::Buffer,
    pairs: u32,
    period: f32,
}

/// None on Apple GPUs (completion handlers time their batches).
#[cfg(target_vendor = "apple")]
pub(crate) enum Pending {}

/// A staging buffer read back with a batch, and what then becomes of it.
pub(crate) type Map = (wgpu::Buffer, Box<dyn FnOnce(Staging) -> Work + Send>);

impl Pending {
    pub(crate) fn map(self) -> Map {
        #[cfg(not(target_vendor = "apple"))]
        {
            let Pending { buffer, pairs, period } = self;
            (buffer, Box::new(move |staging| Work::GpuTime { staging, pairs, period }))
        }
        #[cfg(target_vendor = "apple")]
        match self {}
    }
}

impl GpuTimer {
    pub(crate) fn new(device: &wgpu::Device, queue: &wgpu::Queue) -> GpuTimer {
        #[cfg(not(target_vendor = "apple"))]
        return GpuTimer {
            timestamps: device
                .features()
                .contains(wgpu::Features::TIMESTAMP_QUERY)
                .then(|| Timestamps::new(device, queue)),
        };
        #[cfg(target_vendor = "apple")]
        {
            let _ = (device, queue);
            GpuTimer {}
        }
    }

    /// A batch's command encoders (`frame`: the last batch of a frame),
    /// timed while the overlay is on: on Apple GPUs between empty command
    /// buffers' completion times, elsewhere between timestamps written
    /// before the first and after the last (read back with the frame's last
    /// batch).
    pub(crate) fn time(
        &mut self,
        device: &wgpu::Device,
        encoders: &mut Vec<wgpu::CommandEncoder>,
        frame: bool,
        pool: &StagingPool,
    ) -> Option<Pending> {
        #[cfg(not(target_vendor = "apple"))]
        {
            let t = self.timestamps.as_mut()?;
            if !on() {
                t.pairs = 0;
                return None;
            }
            t.time(device, encoders, frame, pool)
        }
        #[cfg(target_vendor = "apple")]
        {
            let _ = pool;
            if !on() || (encoders.is_empty() && !frame) {
                return None;
            }
            // Empty command buffers around the batch: the span between the
            // first one's end and the last one's start (wgpu does not let
            // raw commands into an encoder that has its own).
            let ended = std::sync::Arc::new(Mutex::new(None::<f64>));
            let mut before = device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("timing") });
            {
                let ended = ended.clone();
                on_done(&mut before, move |_, end| *ended.lock().unwrap() = Some(end));
            }
            let mut after = device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("timing") });
            on_done(&mut after, move |start, _| {
                let mut live = LIVE.lock().unwrap();
                if let Some(end) = ended.lock().unwrap().take()
                    && start > end
                {
                    live.gpu_pending += start - end;
                }
                if frame {
                    let ms = std::mem::take(&mut live.gpu_pending) * 1000.0;
                    push(&mut live.gpu_ms, ms as f32);
                }
            });
            encoders.insert(0, before);
            encoders.push(after);
            None
        }
    }
}

/// Calls `done` with the GPU start and end times (in seconds) of the
/// command buffer `encoder` makes, once the GPU is past it (`encoder` must
/// have no commands of wgpu's).
#[cfg(target_vendor = "apple")]
fn on_done(encoder: &mut wgpu::CommandEncoder, done: impl Fn(f64, f64) + 'static) {
    use block2::RcBlock;
    use objc2::runtime::ProtocolObject;
    use objc2_metal::MTLCommandBuffer;
    let done = RcBlock::new(move |c: std::ptr::NonNull<ProtocolObject<dyn MTLCommandBuffer>>| {
        let c = unsafe { c.as_ref() };
        done(c.GPUStartTime(), c.GPUEndTime());
    });
    unsafe {
        encoder.as_hal_mut::<wgpu::hal::api::Metal, _, _>(|e| {
            if let Some(commands) = e.and_then(|e| e.raw_command_buffer()) {
                commands.addCompletedHandler(RcBlock::as_ptr(&done));
            }
        })
    };
}

/// An empty command buffer that calls `done` with its GPU start and end
/// times (in seconds) once the GPU is past it.
#[cfg(target_vendor = "apple")]
pub(crate) fn marker(device: &wgpu::Device, done: impl Fn(f64, f64) + 'static) -> wgpu::CommandBuffer {
    let mut encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("timing") });
    on_done(&mut encoder, done);
    encoder.finish()
}

/// Batches timed per frame, at most (frames have a few).
#[cfg(not(target_vendor = "apple"))]
const BATCHES: u32 = 32;

/// Query sets in turn: one per frame that may still be on the GPU.
#[cfg(not(target_vendor = "apple"))]
const SETS: usize = 4;

#[cfg(not(target_vendor = "apple"))]
struct Timestamps {
    sets: Vec<(wgpu::QuerySet, wgpu::Buffer)>,
    /// Nanoseconds per tick.
    period: f32,
    /// The set this frame's batches write, and how many have.
    set: usize,
    pairs: u32,
}

#[cfg(not(target_vendor = "apple"))]
impl Timestamps {
    fn new(device: &wgpu::Device, queue: &wgpu::Queue) -> Timestamps {
        let sets = (0..SETS)
            .map(|_| {
                let set = device.create_query_set(&wgpu::QuerySetDescriptor {
                    label: Some("frame timestamps"),
                    ty: wgpu::QueryType::Timestamp,
                    count: BATCHES * 2,
                });
                let resolve = device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some("frame timestamps"),
                    size: BATCHES as u64 * 16,
                    usage: wgpu::BufferUsages::QUERY_RESOLVE | wgpu::BufferUsages::COPY_SRC,
                    mapped_at_creation: false,
                });
                (set, resolve)
            })
            .collect();
        Timestamps { sets, period: queue.get_timestamp_period(), set: 0, pairs: 0 }
    }

    fn time(
        &mut self,
        device: &wgpu::Device,
        encoders: &mut Vec<wgpu::CommandEncoder>,
        frame: bool,
        pool: &StagingPool,
    ) -> Option<Pending> {
        let (set, resolve) = &self.sets[self.set];
        // An empty compute pass writing a timestamp where it begins or ends.
        let stamp = |encoder: &mut wgpu::CommandEncoder, begin: Option<u32>, end: Option<u32>| {
            encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("timing"),
                timestamp_writes: Some(wgpu::ComputePassTimestampWrites {
                    query_set: set,
                    beginning_of_pass_write_index: begin,
                    end_of_pass_write_index: end,
                }),
            });
        };
        let timed = self.pairs < BATCHES && !encoders.is_empty();
        if timed {
            let mut first = device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("timing") });
            stamp(&mut first, Some(self.pairs * 2), None);
            encoders.insert(0, first);
            stamp(encoders.last_mut().unwrap(), None, Some(self.pairs * 2 + 1));
            self.pairs += 1;
        }
        if !frame || self.pairs == 0 {
            return None;
        }
        if encoders.is_empty() {
            encoders.push(device.create_command_encoder(&Default::default()));
        }
        let last = encoders.last_mut().unwrap();
        let bytes = self.pairs as u64 * 16;
        let staging = pool.get(device, bytes);
        last.resolve_query_set(set, 0..self.pairs * 2, resolve, 0);
        last.copy_buffer_to_buffer(resolve, 0, &staging, 0, bytes);
        let pending = Pending { buffer: staging, pairs: self.pairs, period: self.period };
        self.set = (self.set + 1) % SETS;
        self.pairs = 0;
        Some(pending)
    }
}

/// A frame's timestamps, read back: the GPU time of its batches.
#[cfg(not(target_vendor = "apple"))]
pub(crate) fn timestamps_done(data: &[u8], pairs: u32, period: f32) {
    let at = |k: usize| u64::from_le_bytes(data[k * 8..k * 8 + 8].try_into().unwrap());
    let ns: f64 = (0..pairs as usize)
        .map(|i| (at(i * 2), at(i * 2 + 1)))
        .filter(|&(begin, end)| begin != 0 && end > begin)
        .map(|(begin, end)| (end - begin) as f64 * period as f64)
        .sum();
    if on() {
        gpu_frame((ns / 1e6) as f32);
    }
}
