use std::sync::{
    atomic::{AtomicBool, AtomicU32, Ordering},
    Arc, Mutex,
};
use std::time::{Duration, Instant};

use anyhow::{Context, Result};
use lumadesk_audio::{opus_enc::LowLatencyOpusEncoder, AudioCapturer};
use lumadesk_capture::{
    enumerate_capture_windows, enumerate_displays, CaptureResult, ScreenCapturer,
};
use lumadesk_encode::{EncoderConfig, VideoEncoder};
use lumadesk_input::gamepad::{VirtualGamepadBridge, XUsbReport};
use lumadesk_input::{get_clipboard_text, lock_workstation, set_clipboard_text, InputInjector};
use lumadesk_net::privacy::{apply_privacy_mode, disable_privacy_curtain};
use lumadesk_net::server::{fit_stream_resolution, HostServer};
use lumadesk_proto::media::CursorPosPacket;
use lumadesk_proto::media::{InputEvent, VideoCodecId};
use serde_json::{json, Value};
use std::collections::VecDeque;
use strata_core::v5::{
    pacer::HighResFrameTimer,
    session::{
        CursorShape, RfiRequest, VideoFrame, VideoMetadata, FULL_RANGE, HDR10, KEYFRAME, YUV444,
    },
    signal::StreamProfile,
};
use windows::Win32::System::Power::{
    SetThreadExecutionState, ES_CONTINUOUS, ES_DISPLAY_REQUIRED, ES_SYSTEM_REQUIRED,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Codec {
    H264,
    H265,
}

pub struct CapturedVideo {
    pub frame: VideoFrame,
    pub recovery: Option<RfiRequest>,
    pub taken: AtomicBool,
}
use tokio::sync::mpsc;
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};

pub enum CaptureFrame {
    Cursor(CursorPosPacket, Option<CursorShape>),
    Haptics(u8, u8),
    Control(Value),
    Failed(String),
}

/// Monotonic 48kHz stereo sample clock (+480 per 10ms chunk) so `Session::send_opus`
/// always computes `offset == 480 > 0` and always attaches RFC 2198 RED redundancy.
pub(crate) fn next_audio_pts_48khz(sample_counter: &std::sync::atomic::AtomicU64) -> u32 {
    sample_counter.fetch_add(480, Ordering::Relaxed) as u32
}

pub enum CaptureCommand {
    Keyframe,
    Recovery(RfiRequest),
    Bitrate(u32),
    Format {
        full_range: bool,
        hdr10: bool,
        yuv444: bool,
        width: u32,
        height: u32,
        fps: Option<u32>,
        codec: Option<Codec>,
    },
    Privacy(String),
    HostApplyPrivacy(String),
    HostMute(bool),
    HostApplyHostMute(bool),
    Display(u32),
    Window(u64),
    Sources,
    Release,
    SetClipboard(String),
    GetClipboard,
    Lock,
}

pub(crate) enum InputThreadCommand {
    Apply(Vec<InputEvent>),
    ReleaseAll,
    SetDisplayRect(windows::Win32::Foundation::RECT),
    SetWindow(Option<u64>),
    SetAllowInput(bool),
    Keepalive,
    Shutdown,
}

pub(crate) trait InputTarget {
    fn set_display_rect(&mut self, rect: windows::Win32::Foundation::RECT);
    fn apply_events(&mut self, events: &[InputEvent]);
    fn release_all(&mut self);
    fn has_active_inputs(&self) -> bool;
    fn submit_gamepad(&mut self, report: XUsbReport, connect_if_missing: bool) -> bool;
    fn has_gamepad(&self) -> bool;
    fn drop_gamepad(&mut self) -> bool;
    fn poll_haptics(&mut self) -> Option<(u8, u8)>;
    fn query_window_rect(
        &self,
        hwnd: u64,
        width: u32,
        height: u32,
    ) -> Option<windows::Win32::Foundation::RECT>;
}

struct RealInputTarget {
    injector: InputInjector,
    gamepad: Option<VirtualGamepadBridge>,
    gamepad_retry: Instant,
}

impl RealInputTarget {
    fn new(rect: windows::Win32::Foundation::RECT) -> Self {
        Self {
            injector: InputInjector::new(rect),
            gamepad: None,
            gamepad_retry: Instant::now(),
        }
    }
}

impl InputTarget for RealInputTarget {
    fn set_display_rect(&mut self, rect: windows::Win32::Foundation::RECT) {
        self.injector.set_display_rect(rect);
    }

    fn apply_events(&mut self, events: &[InputEvent]) {
        self.injector.apply_events(events);
    }

    fn release_all(&mut self) {
        self.injector.release_all();
    }

    fn has_active_inputs(&self) -> bool {
        self.injector.has_active_inputs()
    }

    fn submit_gamepad(&mut self, report: XUsbReport, connect_if_missing: bool) -> bool {
        if self.gamepad.is_none() && connect_if_missing && Instant::now() >= self.gamepad_retry {
            self.gamepad = VirtualGamepadBridge::connect().ok();
            self.gamepad_retry = Instant::now() + Duration::from_secs(3);
        }
        if let Some(bridge) = &mut self.gamepad {
            let _ = bridge.submit_state(report);
            true
        } else {
            false
        }
    }

    fn has_gamepad(&self) -> bool {
        self.gamepad.is_some()
    }

    fn drop_gamepad(&mut self) -> bool {
        self.gamepad
            .take()
            .is_some_and(|bridge| bridge.is_rumbling())
    }

    fn poll_haptics(&mut self) -> Option<(u8, u8)> {
        self.gamepad
            .as_mut()
            .and_then(|bridge| bridge.poll_haptics())
            .map(|h| (h.left_motor, h.right_motor))
    }

    fn query_window_rect(
        &self,
        hwnd: u64,
        width: u32,
        height: u32,
    ) -> Option<windows::Win32::Foundation::RECT> {
        lumadesk_capture::current_window_rect_with_size(hwnd, width, height)
    }
}

fn spawn_input_thread<T: InputTarget + Send + 'static>(
    mut target: T,
    tx: mpsc::Sender<CaptureFrame>,
    stop: Arc<AtomicBool>,
    release: Arc<AtomicBool>,
    allow_input: Arc<AtomicBool>,
    initial_rect: windows::Win32::Foundation::RECT,
) -> Result<(
    std::sync::mpsc::SyncSender<InputThreadCommand>,
    std::thread::JoinHandle<()>,
)> {
    let (input_tx, rx) = std::sync::mpsc::sync_channel::<InputThreadCommand>(512);
    let thread = std::thread::Builder::new()
        .name("strata-v5-input".into())
        .spawn(move || {
            unsafe {
                use windows::Win32::System::Threading::{
                    GetCurrentThread, SetThreadPriority, THREAD_PRIORITY_HIGHEST,
                };
                let _ = SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_HIGHEST);
            }
            run_input_loop(
                &mut target,
                rx,
                &tx,
                &stop,
                &release,
                &allow_input,
                initial_rect,
            );
        })?;
    Ok((input_tx, thread))
}

struct InputLoopState<'a, T: InputTarget> {
    target: &'a mut T,
    tx: &'a mpsc::Sender<CaptureFrame>,
    allow_input: &'a AtomicBool,
    window: Option<u64>,
    window_size: (u32, u32),
    allow_input_control: bool,
    last_input: Instant,
    last_pad_input: Instant,
    last_haptics_poll: Instant,
    inactivity_pending: bool,
}

impl<'a, T: InputTarget> InputLoopState<'a, T> {
    fn do_release_all(&mut self) {
        self.target.release_all();
        self.inactivity_pending = false;
        if self.target.drop_gamepad() {
            let _ = self.tx.try_send(CaptureFrame::Haptics(0, 0));
        }
    }

    fn process_cmd(&mut self, cmd: InputThreadCommand, skip_apply: bool) -> bool {
        match cmd {
            InputThreadCommand::Shutdown => return true,
            InputThreadCommand::SetDisplayRect(rect) => {
                self.window_size = (
                    (rect.right - rect.left).max(0) as u32,
                    (rect.bottom - rect.top).max(0) as u32,
                );
                self.target.set_display_rect(rect);
            }
            InputThreadCommand::SetWindow(next_window) => {
                self.window = next_window;
            }
            InputThreadCommand::SetAllowInput(allowed) => {
                let was_allowed = self.allow_input_control;
                self.allow_input_control = allowed;
                if was_allowed && !allowed {
                    self.do_release_all();
                }
            }
            InputThreadCommand::ReleaseAll => {
                self.do_release_all();
            }
            InputThreadCommand::Keepalive => {
                if self.allow_input_control && self.allow_input.load(Ordering::Acquire) {
                    self.last_input = Instant::now();
                }
            }
            InputThreadCommand::Apply(events) => {
                if skip_apply
                    || !self.allow_input_control
                    || !self.allow_input.load(Ordering::Acquire)
                {
                    return false;
                }
                let window_rect = self.window.map(|hwnd| {
                    self.target
                        .query_window_rect(hwnd, self.window_size.0, self.window_size.1)
                });
                let (events, resolved_rect) = filter_input_for_window(events, window_rect);
                if let Some(rect) = resolved_rect {
                    self.target.set_display_rect(rect);
                }
                if events.is_empty() {
                    return false;
                }
                let mut input_start = 0;
                for (index, event) in events.iter().enumerate() {
                    if let InputEvent::GamepadState {
                        buttons,
                        lt,
                        rt,
                        lx,
                        ly,
                        rx,
                        ry,
                    } = *event
                    {
                        if index > input_start {
                            self.target.apply_events(&events[input_start..index]);
                        }
                        input_start = index + 1;
                        let submitted = self.target.submit_gamepad(
                            XUsbReport {
                                buttons,
                                left_trigger: lt,
                                right_trigger: rt,
                                thumb_lx: lx,
                                thumb_ly: ly,
                                thumb_rx: rx,
                                thumb_ry: ry,
                            },
                            !event.is_release(),
                        );
                        if submitted {
                            self.last_pad_input = Instant::now();
                        }
                    }
                }
                if input_start < events.len() {
                    self.target.apply_events(&events[input_start..]);
                }
                self.last_input = Instant::now();
                self.inactivity_pending = self.target.has_active_inputs();
            }
        }
        false
    }
}

fn run_input_loop<T: InputTarget>(
    target: &mut T,
    rx: std::sync::mpsc::Receiver<InputThreadCommand>,
    tx: &mpsc::Sender<CaptureFrame>,
    stop: &AtomicBool,
    release: &AtomicBool,
    allow_input: &AtomicBool,
    initial_rect: windows::Win32::Foundation::RECT,
) {
    let now = Instant::now();
    let mut state = InputLoopState {
        target,
        tx,
        allow_input,
        window: None,
        window_size: (
            (initial_rect.right - initial_rect.left).max(0) as u32,
            (initial_rect.bottom - initial_rect.top).max(0) as u32,
        ),
        allow_input_control: allow_input.load(Ordering::Acquire),
        last_input: now,
        last_pad_input: now,
        last_haptics_poll: now,
        inactivity_pending: false,
    };

    loop {
        if stop.load(Ordering::Acquire) {
            break;
        }
        let release_pending = release.swap(false, Ordering::AcqRel);
        let live_allow = state.allow_input.load(Ordering::Acquire);
        if !live_allow && state.allow_input_control {
            state.allow_input_control = false;
            state.do_release_all();
        } else if release_pending {
            state.do_release_all();
        }

        while let Ok(cmd) = rx.try_recv() {
            if state.process_cmd(cmd, release_pending) {
                state.do_release_all();
                return;
            }
        }

        if state.inactivity_pending && state.last_input.elapsed() > Duration::from_secs(3) {
            state.do_release_all();
        }
        if state.target.has_gamepad() && state.last_pad_input.elapsed() > Duration::from_millis(750) {
            if state.target.drop_gamepad() {
                let _ = state.tx.try_send(CaptureFrame::Haptics(0, 0));
            }
        }
        if state.target.has_gamepad()
            && state.last_haptics_poll.elapsed() >= Duration::from_millis(12)
        {
            state.last_haptics_poll = Instant::now();
            if let Some((large, small)) = state.target.poll_haptics() {
                let _ = state.tx.try_send(CaptureFrame::Haptics(large, small));
            }
        }

        if stop.load(Ordering::Acquire) {
            break;
        }

        let next_cmd = if state.target.has_gamepad() || state.inactivity_pending {
            match rx.recv_timeout(Duration::from_millis(16)) {
                Ok(cmd) => Some(cmd),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => None,
                Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
            }
        } else {
            match rx.recv() {
                Ok(cmd) => Some(cmd),
                Err(std::sync::mpsc::RecvError) => break,
            }
        };

        if let Some(cmd) = next_cmd {
            let rel = release.swap(false, Ordering::AcqRel);
            if rel {
                state.do_release_all();
            }
            if state.process_cmd(cmd, rel) {
                break;
            }
        }
    }

    state.do_release_all();
}

pub struct CaptureWorker {
    pub frames: mpsc::Receiver<CaptureFrame>,
    pub audio: Option<mpsc::Receiver<(u32, Vec<u8>)>>,
    pub video: tokio::sync::watch::Receiver<Option<Arc<CapturedVideo>>>,
    commands: mpsc::Sender<CaptureCommand>,
    input_tx: std::sync::mpsc::SyncSender<InputThreadCommand>,
    policy: tokio::sync::watch::Sender<lumadesk_net::HostSettings>,
    allow_input: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    release: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
    input_thread: Option<std::thread::JoinHandle<()>>,
}

impl CaptureWorker {
    pub fn start(server: Arc<HostServer>, profile: StreamProfile) -> Result<Self> {
        let (tx, frames) = mpsc::channel(128);
        let (audio_tx, audio) = mpsc::channel(256);
        let (video_tx, video) = tokio::sync::watch::channel(None);
        let (commands, rx) = mpsc::channel(128);
        let init_settings = server.store.settings();
        let allow_input = Arc::new(AtomicBool::new(init_settings.allow_input_control));
        let (policy, settings) = tokio::sync::watch::channel(init_settings);
        let stop = Arc::new(AtomicBool::new(false));
        let release = Arc::new(AtomicBool::new(false));
        let default_rect = windows::Win32::Foundation::RECT::default();
        let (input_tx, input_thread) = spawn_input_thread(
            RealInputTarget::new(default_rect),
            tx.clone(),
            stop.clone(),
            release.clone(),
            allow_input.clone(),
            default_rect,
        )?;
        let worker_stop = stop.clone();
        let worker_input_tx = input_tx.clone();
        let thread = std::thread::Builder::new()
            .name("strata-v5-capture".into())
            .spawn(move || {
                let com = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
                let result = capture(
                    server,
                    profile,
                    &tx,
                    audio_tx,
                    video_tx,
                    settings,
                    rx,
                    worker_input_tx.clone(),
                    worker_stop,
                );
                let _ = worker_input_tx.try_send(InputThreadCommand::Shutdown);
                if let Err(error) = result {
                    let _ = tx.try_send(CaptureFrame::Failed(format!("{error:#}")));
                }
                if com.is_ok() {
                    unsafe { CoUninitialize() };
                }
            })?;
        Ok(Self {
            frames,
            audio: Some(audio),
            video,
            commands,
            input_tx,
            policy,
            allow_input,
            stop,
            release,
            thread: Some(thread),
            input_thread: Some(input_thread),
        })
    }

    pub fn update_policy(&self, settings: lumadesk_net::HostSettings) {
        let prev = self
            .allow_input
            .swap(settings.allow_input_control, Ordering::AcqRel);
        if prev != settings.allow_input_control {
            if !settings.allow_input_control {
                self.release.store(true, Ordering::Release);
            }
            let _ = self
                .input_tx
                .try_send(InputThreadCommand::SetAllowInput(settings.allow_input_control));
        }
        self.policy.send_replace(settings);
    }

    pub fn command_sender(&self) -> mpsc::Sender<CaptureCommand> {
        self.commands.clone()
    }

    pub fn send_input(&self, events: Vec<InputEvent>) {
        if events.is_empty() || !self.allow_input.load(Ordering::Acquire) {
            return;
        }
        if self.input_tx.try_send(InputThreadCommand::Apply(events)).is_err() {
            self.release.store(true, Ordering::Release);
        }
    }

    pub fn release_input(&self) {
        if self.input_tx.try_send(InputThreadCommand::ReleaseAll).is_err() {
            self.release.store(true, Ordering::Release);
        }
    }

    pub fn input_keepalive(&self) {
        if self.allow_input.load(Ordering::Acquire) {
            let _ = self.input_tx.try_send(InputThreadCommand::Keepalive);
        }
    }

    pub fn command(&self, command: CaptureCommand) {
        match command {
            CaptureCommand::Release => self.release_input(),
            other => {
                if self.commands.try_send(other).is_err() {
                    self.release_input();
                }
            }
        }
    }

    pub fn stop_and_join(&mut self) {
        self.stop.store(true, Ordering::Release);
        self.release.store(true, Ordering::Release);
        let _ = self.input_tx.try_send(InputThreadCommand::Shutdown);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
        if let Some(input_thread) = self.input_thread.take() {
            let _ = input_thread.join();
        }
    }
}

impl Drop for CaptureWorker {
    fn drop(&mut self) {
        self.stop_and_join();
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
struct ColorMode {
    full_range: bool,
    hdr10: bool,
    yuv444: bool,
    width: u32,
    height: u32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct NormalizedCaptureConfig {
    pub full_range: bool,
    pub hdr10: bool,
    pub yuv444: bool,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub codec: Codec,
}

pub(crate) fn normalize_capture_config(
    src_w: u32,
    src_h: u32,
    full_range: bool,
    hdr10: bool,
    yuv444: bool,
    req_w: u32,
    req_h: u32,
    fps: u32,
    codec: Codec,
) -> NormalizedCaptureConfig {
    let (width, height) = fit_stream_resolution(src_w, src_h, req_w, req_h).unwrap_or((req_w, req_h));
    NormalizedCaptureConfig {
        full_range,
        hdr10,
        yuv444: yuv444 && !hdr10,
        width,
        height,
        fps,
        codec,
    }
}

pub(crate) fn should_rebuild_capture_path(
    src_w: u32,
    src_h: u32,
    current_color: (bool, bool, bool, u32, u32),
    current_fps: u32,
    current_codec: Codec,
    next_color: (bool, bool, bool, u32, u32),
    next_fps: u32,
    next_codec: Codec,
) -> bool {
    let current = normalize_capture_config(
        src_w,
        src_h,
        current_color.0,
        current_color.1,
        current_color.2,
        current_color.3,
        current_color.4,
        current_fps,
        current_codec,
    );
    let next = normalize_capture_config(
        src_w,
        src_h,
        next_color.0,
        next_color.1,
        next_color.2,
        next_color.3,
        next_color.4,
        next_fps,
        next_codec,
    );
    current != next
}

#[derive(Default)]
struct PrivacyCurtain(bool);

impl Drop for PrivacyCurtain {
    fn drop(&mut self) {
        if self.0 {
            disable_privacy_curtain();
        }
    }
}

struct HostMute {
    active: bool,
    restore: fn() -> bool,
}

impl Default for HostMute {
    fn default() -> Self {
        Self {
            active: false,
            restore: lumadesk_audio::mute::restore_original_audio_endpoint,
        }
    }
}

impl HostMute {
    fn apply(&mut self, enable: impl FnOnce() -> Result<()>) -> Result<()> {
        match enable() {
            Ok(()) => {
                self.active = true;
                Ok(())
            }
            Err(error) => {
                (self.restore)();
                Err(error)
            }
        }
    }
}

impl Drop for HostMute {
    fn drop(&mut self) {
        if self.active {
            (self.restore)();
        }
    }
}

const DPB_SAFE_DEPTH: usize = 3;

fn recover_reference(
    request: RfiRequest,
    history: &VecDeque<(u32, u64)>,
    mut invalidate: impl FnMut(u64) -> bool,
) -> bool {
    let Some(id) = request.last_good_frame_id else {
        return false;
    };
    let Some(at) = history.iter().position(|(frame, _)| *frame == id) else {
        return false;
    };
    let missing_count = history.len() - 1 - at;
    if !(1..=DPB_SAFE_DEPTH).contains(&missing_count) {
        return false;
    }
    history
        .iter()
        .skip(at + 1)
        .all(|(_, timestamp)| invalidate(*timestamp))
}

struct CapturePath {
    encoder: VideoEncoder,
    source: ScreenCapturer,
    full_range: bool,
    codec: Codec,
    width: u32,
    height: u32,
}

impl CapturePath {
    fn new(
        display: u32,
        window: Option<u64>,
        codec: Codec,
        fps: u32,
        bitrate: u32,
        color: ColorMode,
        hardware_cursor: bool,
    ) -> Result<Self> {
        let create = |hdr10| match window {
            Some(hwnd) => ScreenCapturer::new_for_window(display, hwnd),
            None => ScreenCapturer::new_with_options(display, hdr10, hardware_cursor),
        };
        let encode = |source: &ScreenCapturer, codec: Codec, hdr10: bool, yuv444: bool| {
            let (width, height) = source.native_size();
            let (out_width, out_height) =
                fit_stream_resolution(width, height, color.width, color.height)?;
            let config = EncoderConfig {
                codec: if codec == Codec::H265 {
                    VideoCodecId::Hevc
                } else {
                    VideoCodecId::H264
                },
                src_width: width,
                src_height: height,
                out_width,
                out_height,
                fps,
                bitrate_kbps: bitrate,
                full_range: color.full_range && !hdr10,
                hdr10,
                yuv444,
            };
            let encoder = VideoEncoder::new(config, Some(&source.device), Some(&source.context))?;
            Ok::<_, anyhow::Error>((encoder, out_width, out_height))
        };
        if color.hdr10 && codec == Codec::H265 && window.is_none() {
            let hdr = (|| -> Result<Self> {
                let mut source = create(true)?;
                anyhow::ensure!(source.target.desktop_hdr_enabled != Some(false));
                anyhow::ensure!(
                    matches!(source.capture_frame(300)?, CaptureResult::Frame(_))
                        && source.has_fp16_frame()
                );
                let (mut encoder, width, height) = encode(&source, codec, true, false)?;
                anyhow::ensure!(encoder.is_hdr10);
                encoder
                    .validate_hdr_capture(&source.last_frame().context("missing HDR surface")?)?;
                Ok(Self {
                    source,
                    encoder,
                    full_range: false,
                    codec,
                    width,
                    height,
                })
            })();
            if let Ok(path) = hdr {
                return Ok(path);
            }
        }
        let source = create(false)?;
        let ((encoder, width, height), codec) = match encode(&source, codec, false, color.yuv444) {
            Ok(encoder) => (encoder, codec),
            Err(_) => match encode(&source, codec, false, false) {
                Ok(encoder) => (encoder, codec),
                Err(_) if codec == Codec::H265 => {
                    (encode(&source, Codec::H264, false, false)?, Codec::H264)
                }
                Err(error) => return Err(error),
            },
        };
        Ok(Self {
            source,
            encoder,
            full_range: color.full_range,
            codec,
            width,
            height,
        })
    }

    fn format_frames(&self, fps: u32, bitrate_kbps: u32, window_hwnd: Option<u64>) -> [CaptureFrame; 2] {
        let codec_name = if self.codec == Codec::H265 {
            "hevc"
        } else {
            "h264"
        };
        let window_hwnd_val = window_hwnd.map(|h| h.to_string());
        [
            CaptureFrame::Control(json!({
                "type": "format",
                "width": self.width,
                "height": self.height,
                "fps": fps,
                "codec": codec_name,
                "bitrate_kbps": bitrate_kbps,
                "full_range": self.full_range,
                "hdr10": self.encoder.is_hdr10,
                "yuv444": self.encoder.is_yuv444,
                "window_hwnd": window_hwnd_val,
            })),
            CaptureFrame::Control(json!({
                "type": "stream_started",
                "width": self.width,
                "height": self.height,
                "fps": fps,
                "codec": codec_name,
                "bitrate_kbps": bitrate_kbps,
                "audio_codec": "opus",
                "sample_rate": 48000,
                "channels": 2,
                "full_range": self.full_range,
                "hdr10": self.encoder.is_hdr10,
                "yuv444": self.encoder.is_yuv444,
                "window_hwnd": window_hwnd_val,
            })),
        ]
    }
}

struct CaptureAwake;

impl CaptureAwake {
    fn new() -> Self {
        unsafe {
            SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED)
        };
        Self
    }
}

impl Drop for CaptureAwake {
    fn drop(&mut self) {
        unsafe { SetThreadExecutionState(ES_CONTINUOUS) };
    }
}

fn capture(
    server: Arc<HostServer>,
    profile: StreamProfile,
    tx: &mpsc::Sender<CaptureFrame>,
    audio_tx: mpsc::Sender<(u32, Vec<u8>)>,
    video: tokio::sync::watch::Sender<Option<Arc<CapturedVideo>>>,
    mut policy: tokio::sync::watch::Receiver<lumadesk_net::HostSettings>,
    mut commands: mpsc::Receiver<CaptureCommand>,
    input_tx: std::sync::mpsc::SyncSender<InputThreadCommand>,
    stop: Arc<AtomicBool>,
) -> Result<()> {
    let _awake = CaptureAwake::new();
    let mut codec = if profile.codec == "hevc" {
        Codec::H265
    } else {
        Codec::H264
    };
    let mut settings = policy.borrow_and_update().clone();
    let displays = enumerate_displays()?;
    let mut display = displays
        .iter()
        .find(|item| item.info.primary)
        .or(displays.first())
        .context("未找到可捕获的显示器")?
        .info
        .index;
    let mut fps = u32::from(profile.fps).clamp(15, settings.max_fps.clamp(15, 120));
    let mut bitrate = profile.bitrate_kbps.clamp(500, 50_000);
    let mut color = ColorMode {
        full_range: profile.full_range_sdr,
        hdr10: profile.hdr,
        yuv444: profile.true_color_444 && !profile.hdr,
        width: u32::from(profile.width),
        height: u32::from(profile.height),
    };
    let hardware_cursor = profile.hardware_cursor;
    let mut path = Some(CapturePath::new(
        display,
        None,
        codec,
        fps,
        bitrate,
        color,
        hardware_cursor,
    )?);
    let mut format_changed = true;
    let mut privacy = PrivacyCurtain::default();
    if settings.privacy_mode != "off" {
        apply_privacy_mode(&settings.privacy_mode);
        privacy.0 = true;
    }
    let mut host_mute = HostMute::default();
    if settings.host_mute_enabled {
        if let Err(error) = host_mute.apply(|| lumadesk_audio::mute::enable_host_mute().map(|_| ()))
        {
            server.report_host_mute_failure(error.to_string());
        }
    }
    let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(
        path.as_ref().unwrap().source.target.rect,
    ));
    let _ = input_tx.try_send(InputThreadCommand::SetAllowInput(
        settings.allow_input_control,
    ));
    let mut window = None;
    let mut keyframe = true;
    let started = Instant::now();
    let mut audio = None;
    let audio_pts_samples = Arc::new(std::sync::atomic::AtomicU64::new(0));
    let mut timer = HighResFrameTimer::new(fps)?;
    let cursor_sampler = CursorSampler::start(tx.clone())?;
    let mut frame_id = 0u32;
    let mut history = VecDeque::<(u32, u64)>::new();
    let mut recovery = None;
    let mut last_frame = Instant::now();
    let mut last_dxgi_cursor_active = false;
    let mut next_dxgi_probe = Instant::now() + Duration::from_secs(3);
    while !stop.load(Ordering::Acquire) {
        timer.wait_next();
        if policy.has_changed().unwrap_or(false) {
            let prev_allow = settings.allow_input_control;
            settings = policy.borrow_and_update().clone();
            if prev_allow != settings.allow_input_control {
                let _ = input_tx.try_send(InputThreadCommand::SetAllowInput(
                    settings.allow_input_control,
                ));
            }
        }
        if !settings.allow_remote_control {
            break;
        }
        if profile.audio_enabled && settings.audio_enabled && audio.is_none() {
            let mut opus = LowLatencyOpusEncoder::new(128_000)?;
            let audio_tx_c = audio_tx.clone();
            let pts_counter = audio_pts_samples.clone();
            audio = Some(AudioCapturer::start(move |pcm| {
                if let Ok(bytes) = opus.encode_10ms_stereo(pcm) {
                    let cur = next_audio_pts_48khz(&pts_counter);
                    let _ = audio_tx_c.try_send((cur, bytes));
                }
            })?);
        } else if !settings.audio_enabled {
            audio.take();
        }
        while let Ok(command) = commands.try_recv() {
            match command {
                CaptureCommand::Keyframe => keyframe = true,
                CaptureCommand::Recovery(request) => {
                    let recovered = recover_reference(request, &history, |lost| {
                        path.as_mut()
                            .is_some_and(|path| path.encoder.invalidate_ref_frame(lost))
                    });
                    if recovered {
                        recovery = Some(request);
                    } else {
                        recovery = None;
                        keyframe = true;
                    }
                }
                CaptureCommand::Bitrate(kbps) if bitrate != kbps => {
                    bitrate = kbps;
                    if let Some(p) = path.as_mut() {
                        p.encoder.set_bitrate_kbps(kbps);
                    }
                }
                CaptureCommand::Format {
                    full_range,
                    hdr10,
                    yuv444,
                    width,
                    height,
                    fps: requested_fps,
                    codec: requested_codec,
                } => {
                    let next_codec = requested_codec.unwrap_or(codec);
                    let next_fps = requested_fps
                        .unwrap_or(fps)
                        .clamp(15, settings.max_fps.clamp(15, 120));
                    let next_color = ColorMode {
                        full_range,
                        hdr10,
                        yuv444: yuv444 && !hdr10,
                        width,
                        height,
                    };
                    let (src_w, src_h) = path
                        .as_ref()
                        .map(|p| p.source.native_size())
                        .unwrap_or((color.width, color.height));
                    let rebuild = path.is_none()
                        || should_rebuild_capture_path(
                            src_w,
                            src_h,
                            (
                                color.full_range,
                                color.hdr10,
                                color.yuv444,
                                color.width,
                                color.height,
                            ),
                            fps,
                            codec,
                            (
                                next_color.full_range,
                                next_color.hdr10,
                                next_color.yuv444,
                                next_color.width,
                                next_color.height,
                            ),
                            next_fps,
                            next_codec,
                        );
                    color = next_color;
                    if rebuild {
                        // Drop existing DXGI OutputDuplication before re-creating so Windows
                        // never rejects DuplicateOutput and forces a fallback to slower WGC.
                        drop(path.take());
                        history.clear();
                        recovery = None;
                        match CapturePath::new(
                            display,
                            window,
                            next_codec,
                            next_fps,
                            bitrate,
                            next_color,
                            hardware_cursor,
                        ) {
                            Ok(next) => {
                                path = Some(next);
                                color = next_color;
                                codec = next_codec;
                                fps = next_fps;
                                timer = HighResFrameTimer::new(fps)?;
                                format_changed = true;
                                keyframe = true;
                            }
                            Err(_) => {
                                path = Some(CapturePath::new(
                                    display,
                                    window,
                                    codec,
                                    fps,
                                    bitrate,
                                    color,
                                    hardware_cursor,
                                )?);
                            }
                        }
                    }
                }
                CaptureCommand::Privacy(mode) if settings.allow_input_control => {
                    apply_privacy_mode(&mode);
                    privacy.0 = mode != "off";
                    let mut st = server.store.settings();
                    if st.privacy_mode != mode {
                        st.privacy_mode = mode.clone();
                        server.store.update_settings(st);
                        server.notify_host_state_changed();
                    }
                    let _ =
                        tx.try_send(CaptureFrame::Control(json!({"type":"privacy","mode":mode})));
                }
                CaptureCommand::HostApplyPrivacy(mode) => {
                    apply_privacy_mode(&mode);
                    privacy.0 = mode != "off";
                    let _ =
                        tx.try_send(CaptureFrame::Control(json!({"type":"privacy","mode":mode})));
                }
                CaptureCommand::HostMute(mute) if settings.allow_input_control => {
                    if mute && !host_mute.active {
                        match lumadesk_audio::mute::enable_host_mute() {
                            Ok(_) => host_mute.active = true,
                            Err(error) => {
                                lumadesk_audio::mute::restore_original_audio_endpoint();
                                let _ = tx.try_send(CaptureFrame::Control(
                                    json!({"type":"notice","message":error.to_string()}),
                                ));
                            }
                        }
                    } else if !mute && host_mute.active {
                        lumadesk_audio::mute::restore_original_audio_endpoint();
                        host_mute.active = false;
                    }
                    let mut st = server.store.settings();
                    if st.host_mute_enabled != host_mute.active {
                        st.host_mute_enabled = host_mute.active;
                        server.store.update_settings(st);
                        server.notify_host_state_changed();
                    }
                    let _ = tx.try_send(CaptureFrame::Control(
                        json!({"type":"host_mute","muted":host_mute.active}),
                    ));
                }
                CaptureCommand::HostApplyHostMute(mute) => {
                    if mute && !host_mute.active {
                        match lumadesk_audio::mute::enable_host_mute() {
                            Ok(_) => host_mute.active = true,
                            Err(error) => {
                                lumadesk_audio::mute::restore_original_audio_endpoint();
                                server.report_host_mute_failure(error.to_string());
                                let _ = tx.try_send(CaptureFrame::Control(
                                    json!({"type":"notice","message":error.to_string()}),
                                ));
                            }
                        }
                    } else if !mute && host_mute.active {
                        lumadesk_audio::mute::restore_original_audio_endpoint();
                        host_mute.active = false;
                    }
                    let _ = tx.try_send(CaptureFrame::Control(
                        json!({"type":"host_mute","muted":host_mute.active}),
                    ));
                }
                CaptureCommand::Display(index) => {
                    drop(path.take());
                    history.clear();
                    recovery = None;
                    match CapturePath::new(index, None, codec, fps, bitrate, color, hardware_cursor)
                    {
                        Ok(next) => {
                            let _ = input_tx.try_send(InputThreadCommand::ReleaseAll);
                            let _ = input_tx.try_send(InputThreadCommand::SetWindow(None));
                            let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(
                                next.source.target.rect,
                            ));
                            display = index;
                            window = None;
                            path = Some(next);
                            format_changed = true;
                            keyframe = true;
                        }
                        Err(_) => {
                            path = Some(CapturePath::new(
                                display,
                                window,
                                codec,
                                fps,
                                bitrate,
                                color,
                                hardware_cursor,
                            )?);
                        }
                    }
                }
                CaptureCommand::Window(hwnd) if hwnd == 0 => {
                    drop(path.take());
                    history.clear();
                    recovery = None;
                    match CapturePath::new(
                        display,
                        None,
                        codec,
                        fps,
                        bitrate,
                        color,
                        hardware_cursor,
                    ) {
                        Ok(next) => {
                            let _ = input_tx.try_send(InputThreadCommand::ReleaseAll);
                            let _ = input_tx.try_send(InputThreadCommand::SetWindow(None));
                            let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(
                                next.source.target.rect,
                            ));
                            window = None;
                            path = Some(next);
                            format_changed = true;
                            keyframe = true;
                        }
                        Err(_) => {
                            path = Some(CapturePath::new(
                                display,
                                window,
                                codec,
                                fps,
                                bitrate,
                                color,
                                hardware_cursor,
                            )?);
                        }
                    }
                }
                CaptureCommand::Window(hwnd) => {
                    drop(path.take());
                    history.clear();
                    recovery = None;
                    match CapturePath::new(
                        display,
                        Some(hwnd),
                        codec,
                        fps,
                        bitrate,
                        color,
                        hardware_cursor,
                    ) {
                        Ok(next) => {
                            if let Some(rect) = next.source.current_window_rect(hwnd) {
                                let _ = input_tx.try_send(InputThreadCommand::ReleaseAll);
                                let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(rect));
                                let _ = input_tx.try_send(InputThreadCommand::SetWindow(Some(hwnd)));
                                window = Some(hwnd);
                                path = Some(next);
                                format_changed = true;
                                keyframe = true;
                            } else {
                                path = Some(CapturePath::new(
                                    display,
                                    window,
                                    codec,
                                    fps,
                                    bitrate,
                                    color,
                                    hardware_cursor,
                                )?);
                            }
                        }
                        Err(_) => {
                            path = Some(CapturePath::new(
                                display,
                                window,
                                codec,
                                fps,
                                bitrate,
                                color,
                                hardware_cursor,
                            )?);
                        }
                    }
                }
                CaptureCommand::Sources => {
                    let displays: Vec<_> = enumerate_displays()
                        .unwrap_or_default()
                        .into_iter()
                        .map(|item| item.info)
                        .collect();
                    let windows: Vec<_> = enumerate_capture_windows()
                        .unwrap_or_default()
                        .into_iter()
                        .map(|item| serialize_capture_window_json(&item))
                        .collect();
                    let _ = tx.try_send(CaptureFrame::Control(
                        json!({"type":"sources","displays":displays,"windows":windows}),
                    ));
                }
                CaptureCommand::Release => {
                    let _ = input_tx.try_send(InputThreadCommand::ReleaseAll);
                }
                CaptureCommand::SetClipboard(text) if settings.allow_clipboard => {
                    let _ = set_clipboard_text(&text);
                }
                CaptureCommand::GetClipboard if settings.allow_clipboard => {
                    if let Some(text) = get_clipboard_text().filter(|s| s.len() <= 131_072) {
                        let _ = tx.try_send(CaptureFrame::Control(
                            json!({"type":"clipboard","text":text}),
                        ));
                    }
                }
                CaptureCommand::Lock if settings.allow_input_control => {
                    let _ = lock_workstation();
                }
                _ => {}
            }
        }

        // Periodically probe DXGI Desktop Duplication recovery after Lock Screen / UAC fallback.
        if window.is_none()
            && !path.as_ref().unwrap().source.is_using_dxgi()
            && Instant::now() >= next_dxgi_probe
        {
            next_dxgi_probe = Instant::now() + Duration::from_secs(3);
            let prev_size = path.as_ref().unwrap().source.native_size();
            if path.as_mut().unwrap().source.try_recover_dxgi(color.hdr10) {
                let next_rect = path.as_ref().unwrap().source.target.rect;
                let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(next_rect));
                if path.as_ref().unwrap().source.native_size() != prev_size {
                    drop(path.take());
                    history.clear();
                    recovery = None;
                    let next = CapturePath::new(
                        display, None, codec, fps, bitrate, color, hardware_cursor,
                    )?;
                    let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(
                        next.source.target.rect,
                    ));
                    path = Some(next);
                    format_changed = true;
                }
                keyframe = true;
            }
        }

        let texture = match path.as_mut().unwrap().source.capture_frame(0)? {
            CaptureResult::Frame(texture) => Some(texture),
            CaptureResult::Timeout
                if keyframe || last_frame.elapsed() >= Duration::from_millis(500) =>
            {
                path.as_ref().unwrap().source.last_frame()
            }
            CaptureResult::Timeout => None,
            CaptureResult::DeviceLost => {
                drop(path.take());
                history.clear();
                recovery = None;
                let next = match CapturePath::new(
                    display, window, codec, fps, bitrate, color, hardware_cursor,
                ) {
                    Ok(next) => next,
                    Err(error) if window.is_some() => {
                        tracing::warn!("Window capture unavailable, restoring desktop capture: {error:#}");
                        window = None;
                        let _ = input_tx.try_send(InputThreadCommand::ReleaseAll);
                        let _ = input_tx.try_send(InputThreadCommand::SetWindow(None));
                        CapturePath::new(display, None, codec, fps, bitrate, color, hardware_cursor)?
                    }
                    Err(error) => return Err(error),
                };
                let _ = input_tx.try_send(InputThreadCommand::SetDisplayRect(
                    next.source.target.rect,
                ));
                path = Some(next);
                format_changed = true;
                keyframe = true;
                None
            }
        };
        let source = &mut path.as_mut().unwrap().source;
        if source.backend_name == "DXGI" {
            last_dxgi_cursor_active = true;
            if let Some(cursor) = source.take_cursor_update() {
                cursor_sampler
                    .target
                    .lock()
                    .unwrap()
                    .replace((source.target.rect, cursor.shape_id));
                if let Some(shape) = cursor.shape_changed {
                    let shape = CursorShape {
                        id: shape.shape_id,
                        width: shape.width,
                        height: shape.height,
                        hotspot_x: shape.hotspot_x,
                        hotspot_y: shape.hotspot_y,
                        rgba_deflate: lumadesk_net::pacer::compress_raw_deflate(&shape.rgba32),
                    };
                    let position = CursorPosPacket {
                        cursor_seq: cursor_sampler.sequence.fetch_add(1, Ordering::Relaxed),
                        shape_id: if cursor.visible { cursor.shape_id } else { 0 },
                        x_norm: cursor.x_norm,
                        y_norm: cursor.y_norm,
                    };
                    let _ = tx.try_send(CaptureFrame::Cursor(position, Some(shape)));
                }
            }
        } else {
            cursor_sampler.target.lock().unwrap().take();
            if last_dxgi_cursor_active {
                last_dxgi_cursor_active = false;
                let hide = CursorPosPacket {
                    cursor_seq: cursor_sampler.sequence.fetch_add(1, Ordering::Relaxed),
                    shape_id: 0,
                    x_norm: 0,
                    y_norm: 0,
                };
                let _ = tx.try_send(CaptureFrame::Cursor(hide, None));
            }
        }
        if format_changed {
            let [f0, f1] = path.as_ref().unwrap().format_frames(fps, bitrate, window);
            if tx.try_send(f0).is_err() {
                continue;
            }
            let _ = tx.try_send(f1);
            format_changed = false;
        }
        if let Some(texture) = texture {
            let p = path.as_mut().unwrap();
            if keyframe {
                p.encoder.force_keyframe();
            }
            keyframe = false;
            let timestamp = started.elapsed().as_micros() as u64;
            for frame in p
                .encoder
                .encode_d3d11_texture(&p.source.context, &texture, timestamp)?
            {
                frame_id = frame_id.wrapping_add(1);
                history.push_back((frame_id, frame.timestamp_us));
                if history.len() > 240 {
                    history.pop_front();
                }
                let mut flags = 0;
                if frame.is_keyframe {
                    flags |= KEYFRAME;
                }
                if p.full_range {
                    flags |= FULL_RANGE;
                }
                if p.encoder.is_hdr10 {
                    flags |= HDR10;
                }
                if p.encoder.is_yuv444 {
                    flags |= YUV444;
                }
                let mut candidate = Some(VideoFrame {
                    metadata: VideoMetadata {
                        frame_id,
                        pts_us: frame.timestamp_us,
                        width: p.width as u16,
                        height: p.height as u16,
                        codec: if p.codec == Codec::H265 {
                            VideoCodecId::Hevc
                        } else {
                            VideoCodecId::H264
                        },
                        flags,
                    },
                    bytes: frame.data,
                });
                let is_key = (flags & KEYFRAME) != 0;
                video.send_if_modified(|current| {
                    if let Some(prev) = current.as_ref() {
                        if (prev.frame.metadata.flags & KEYFRAME) != 0
                            && !is_key
                            && !prev.taken.load(Ordering::Acquire)
                        {
                            return false;
                        }
                    }
                    let frame = candidate.take().expect("captured video candidate");
                    *current = Some(Arc::new(CapturedVideo {
                        frame,
                        recovery: recovery.take(),
                        taken: AtomicBool::new(false),
                    }));
                    true
                });
            }
            last_frame = Instant::now();
        }
    }
    Ok(())
}

type CursorTarget = (windows::Win32::Foundation::RECT, u32);

struct CursorSampler {
    target: Arc<Mutex<Option<CursorTarget>>>,
    sequence: Arc<AtomicU32>,
    stop: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl CursorSampler {
    fn start(tx: mpsc::Sender<CaptureFrame>) -> Result<Self> {
        use windows::Win32::UI::WindowsAndMessaging::{GetCursorInfo, CURSORINFO, CURSOR_SHOWING};
        let timer = HighResFrameTimer::new(240)?;
        let target = Arc::new(Mutex::new(None::<CursorTarget>));
        let sequence = Arc::new(AtomicU32::new(1));
        let stop = Arc::new(AtomicBool::new(false));
        let (worker_target, worker_seq, worker_stop) =
            (target.clone(), sequence.clone(), stop.clone());
        let thread = std::thread::Builder::new()
            .name("strata-v5-cursor".into())
            .spawn(move || {
                let mut timer = timer;
                let mut previous = None;
                while !worker_stop.load(Ordering::Acquire) {
                    timer.wait_next();
                    let state = *worker_target.lock().unwrap();
                    let next = state.and_then(|(rect, shape_id)| {
                        let mut info = CURSORINFO {
                            cbSize: std::mem::size_of::<CURSORINFO>() as u32,
                            ..Default::default()
                        };
                        unsafe { GetCursorInfo(&mut info) }.ok()?;
                        let (x, y) = (info.ptScreenPos.x, info.ptScreenPos.y);
                        if (info.flags.0 & CURSOR_SHOWING.0) == 0
                            || x < rect.left
                            || y < rect.top
                            || x >= rect.right
                            || y >= rect.bottom
                        {
                            return None;
                        }
                        let norm = |value: i32, edge: i32, limit: i32| {
                            (((value - edge) as f64 / f64::from((limit - edge).max(1)))
                                * f64::from(u16::MAX)) as u16
                        };
                        Some((
                            shape_id,
                            norm(x, rect.left, rect.right),
                            norm(y, rect.top, rect.bottom),
                        ))
                    });
                    if next != previous {
                        let (shape_id, x_norm, y_norm) = next.unwrap_or_default();
                        let cursor = CursorPosPacket {
                            cursor_seq: worker_seq.fetch_add(1, Ordering::Relaxed),
                            shape_id,
                            x_norm,
                            y_norm,
                        };
                        if tx.try_send(CaptureFrame::Cursor(cursor, None)).is_ok() {
                            previous = next;
                        }
                    }
                }
            })?;
        Ok(Self {
            target,
            sequence,
            stop,
            thread: Some(thread),
        })
    }
}

impl Drop for CursorSampler {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

fn serialize_capture_window_json(item: &lumadesk_proto::control::CaptureWindowInfo) -> Value {
    json!({
        "hwnd": item.hwnd.to_string(),
        "title": item.title,
        "process_name": item.process_name,
        "width": item.width,
        "height": item.height,
    })
}

fn filter_input_for_window(
    events: Vec<InputEvent>,
    window_rect: Option<Option<windows::Win32::Foundation::RECT>>,
) -> (Vec<InputEvent>, Option<windows::Win32::Foundation::RECT>) {
    match window_rect {
        None => (events, None),
        Some(Some(rect)) => (events, Some(rect)),
        Some(None) => (events.into_iter().filter(|e| e.is_release()).collect(), None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[test]
    fn rfi_invalidates_all_dirty_frames_within_dpb_depth_and_forces_idr_beyond() {
        // missing_count = 2 (within 1..=3): must invalidate both 120 and 130 in order.
        let history = VecDeque::from([(19, 110), (20, 120), (21, 130)]);
        let mut invalidated = Vec::new();
        assert!(recover_reference(
            RfiRequest {
                last_good_frame_id: Some(19)
            },
            &history,
            |lost| {
                invalidated.push(lost);
                true
            }
        ));
        assert_eq!(invalidated, vec![120, 130]);

        // missing_count = 3 (boundary of 4-frame DPB): invalidates all 3 dirty frames.
        let history3 = VecDeque::from([(19, 110), (20, 120), (21, 130), (22, 140)]);
        let mut invalidated3 = Vec::new();
        assert!(recover_reference(
            RfiRequest {
                last_good_frame_id: Some(19)
            },
            &history3,
            |lost| {
                invalidated3.push(lost);
                true
            }
        ));
        assert_eq!(invalidated3, vec![120, 130, 140]);

        // If any dirty frame fails to invalidate, must return false to trigger forced IDR.
        let mut calls = 0;
        assert!(!recover_reference(
            RfiRequest {
                last_good_frame_id: Some(19)
            },
            &history3,
            |_| {
                calls += 1;
                calls != 2
            }
        ));
        assert_eq!(calls, 2);

        // missing_count >= 4 (evicted from 4-frame DPB): must return false without invalidating.
        let history4 = VecDeque::from([(19, 110), (20, 120), (21, 130), (22, 140), (23, 150)]);
        assert!(!recover_reference(
            RfiRequest {
                last_good_frame_id: Some(19)
            },
            &history4,
            |_| panic!("missing_count >= 4 must trigger IDR directly")
        ));

        // missing_count == 0, unknown frame_id, and None must return false.
        assert!(!recover_reference(
            RfiRequest {
                last_good_frame_id: Some(23)
            },
            &history4,
            |_| panic!("missing_count == 0 must trigger IDR")
        ));
        assert!(!recover_reference(
            RfiRequest {
                last_good_frame_id: Some(999)
            },
            &history4,
            |_| panic!("unknown frame_id must trigger IDR")
        ));
        assert!(!recover_reference(
            RfiRequest {
                last_good_frame_id: None
            },
            &history,
            |_| panic!("None requires IDR")
        ));
    }

    #[test]
    fn active_mute_is_restored_on_drop() {
        static RESTORES: AtomicUsize = AtomicUsize::new(0);
        fn restore() -> bool {
            RESTORES.fetch_add(1, Ordering::Relaxed);
            true
        }
        let mut mute = HostMute {
            active: false,
            restore,
        };
        let mut enabled = false;
        mute.apply(|| {
            enabled = true;
            Ok(())
        })
        .unwrap();
        assert!(enabled && mute.active);
        drop(mute);
        assert_eq!(RESTORES.load(Ordering::Relaxed), 1);
    }

    fn process_cpu_time_100ns() -> u64 {
        use windows::Win32::Foundation::FILETIME;
        use windows::Win32::System::Threading::{GetCurrentProcess, GetProcessTimes};
        let mut created = FILETIME::default();
        let mut exited = FILETIME::default();
        let mut kernel = FILETIME::default();
        let mut user = FILETIME::default();
        unsafe {
            let _ = GetProcessTimes(
                GetCurrentProcess(),
                &mut created,
                &mut exited,
                &mut kernel,
                &mut user,
            );
        }
        let to_u64 = |ft: FILETIME| ((ft.dwHighDateTime as u64) << 32) | (ft.dwLowDateTime as u64);
        to_u64(kernel) + to_u64(user)
    }

    #[test]
    #[ignore]
    fn m2_rtx4060_hardware_capture_2k_120hz_rfi_and_idle_cpu_gate() -> Result<()> {
        let displays = enumerate_displays()?;
        let primary = displays
            .iter()
            .find(|d| d.info.primary)
            .or(displays.first())
            .context("no display found")?;
        println!(
            "Display: {} ({}x{} @{}Hz, adapter={})",
            primary.info.name,
            primary.info.width,
            primary.info.height,
            primary.info.refresh_hz,
            primary.adapter_name
        );

        let color = ColorMode {
            full_range: true,
            hdr10: false,
            yuv444: false,
            width: 2560,
            height: 1440,
        };
        let mut path = CapturePath::new(primary.info.index, None, Codec::H265, 120, 24_000, color, true)?;
        println!(
            "Init OK (single pass): backend={}, encoder={}, hw={}, zero_copy={}, rfi_enabled={}, out={}x{}",
            path.source.backend_name,
            path.encoder.encoder_name,
            path.encoder.is_hardware,
            path.encoder.is_zero_copy_d3d11,
            path.encoder.rfi_enabled,
            path.width,
            path.height
        );
        assert_eq!(path.source.backend_name, "DXGI", "unexpected fallback away from DXGI");
        assert!(path.encoder.is_hardware, "expected hardware encoder");
        assert!(path.encoder.is_zero_copy_d3d11, "expected zero-copy D3D11");
        assert!(
            path.encoder.encoder_name.contains("Native NVENC"),
            "expected Native NVENC, got {}",
            path.encoder.encoder_name
        );
        assert!(path.encoder.rfi_enabled, "expected NVENC RFI enabled");

        // Ensure at least one initial DXGI desktop surface is captured before 120Hz loop
        let init_deadline = Instant::now() + Duration::from_secs(2);
        while path.source.last_frame().is_none() && Instant::now() < init_deadline {
            let _ = path.source.capture_frame(50)?;
        }
        assert!(path.source.last_frame().is_some(), "missing initial DXGI frame");

        let mut timer = HighResFrameTimer::new(120)?;
        let mut history: VecDeque<(u32, u64)> = VecDeque::with_capacity(256);
        let mut tick_us: Vec<f64> = Vec::with_capacity(400);
        let mut prev_tick = Instant::now();
        let start = prev_tick;
        let run_for = Duration::from_secs(3);

        let mut frame_id = 0u32;
        let mut encoded_frames = 0u32;
        let mut total_bytes = 0usize;
        let mut dxgi_new = 0u32;
        let mut dxgi_timeout = 0u32;
        let mut rfi_invoked = false;
        let mut rfi_ok = false;
        let mut post_rfi_frames = 0u32;

        while start.elapsed() < run_for {
            timer.wait_next();
            let now = Instant::now();
            if encoded_frames > 0 {
                tick_us.push(now.duration_since(prev_tick).as_secs_f64() * 1_000_000.0);
            }
            prev_tick = now;

            let tex = match path.source.capture_frame(0)? {
                CaptureResult::Frame(tex) => {
                    dxgi_new += 1;
                    tex
                }
                CaptureResult::Timeout => {
                    dxgi_timeout += 1;
                    path.source.last_frame().context("missing cached DXGI frame")?
                }
                CaptureResult::DeviceLost => anyhow::bail!("unexpected DXGI DeviceLost"),
            };

            let ts_us = start.elapsed().as_micros() as u64;
            for frame in path
                .encoder
                .encode_d3d11_texture(&path.source.context, &tex, ts_us)?
            {
                frame_id = frame_id.wrapping_add(1);
                encoded_frames += 1;
                total_bytes += frame.data.len();
                if rfi_ok {
                    post_rfi_frames += 1;
                }
                history.push_back((frame_id, frame.timestamp_us));
                if history.len() > 240 {
                    history.pop_front();
                }
            }

            if !rfi_invoked && encoded_frames >= 60 && history.len() >= 10 {
                rfi_invoked = true;
                let good_id = frame_id.saturating_sub(2);
                rfi_ok = recover_reference(
                    RfiRequest {
                        last_good_frame_id: Some(good_id),
                    },
                    &history,
                    |lost_ts| path.encoder.invalidate_ref_frame(lost_ts),
                );
            }
        }
        let elapsed_s = start.elapsed().as_secs_f64();
        let output_fps = f64::from(encoded_frames) / elapsed_s;
        tick_us.sort_by(|a, b| a.total_cmp(b));
        let avg_ms = tick_us.iter().sum::<f64>() / (tick_us.len().max(1) as f64) / 1000.0;
        let p50_ms = tick_us[tick_us.len() / 2] / 1000.0;
        let p95_ms = tick_us[(tick_us.len() * 95) / 100] / 1000.0;
        let p99_ms = tick_us[(tick_us.len() * 99) / 100] / 1000.0;
        let max_ms = *tick_us.last().unwrap_or(&0.0) / 1000.0;

        println!(
            "3s 2K@120Hz Capture+NVENC: encoded={} frames in {:.3}s ({:.2} fps), bytes={}, dxgi_new={}, dxgi_timeout={}",
            encoded_frames, elapsed_s, output_fps, total_bytes, dxgi_new, dxgi_timeout
        );
        println!(
            "HighResFrameTimer(120) intervals: avg={:.3}ms p50={:.3}ms p95={:.3}ms p99={:.3}ms max={:.3}ms (target=8.333ms)",
            avg_ms, p50_ms, p95_ms, p99_ms, max_ms
        );
        println!(
            "NVENC RFI: invoked={}, ok={}, post_rfi_frames={}",
            rfi_invoked, rfi_ok, post_rfi_frames
        );

        assert!(output_fps >= 118.0, "output fps {output_fps:.2} < 118.0");
        assert!(total_bytes > 50_000, "unexpectedly small bitstream {total_bytes}");
        assert!(rfi_invoked && rfi_ok, "NVENC invalidate_ref_frame failed");
        assert!(post_rfi_frames >= 250, "expected >=250 frames after RFI, got {post_rfi_frames}");
        drop(path);

        // Verify idle non-streaming host background loops have no CPU busy-spin
        let temp_dir = std::env::temp_dir().join(format!("strata-idle-cpu-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir(&temp_dir)?;
        let store = lumadesk_net::HostStateStore::load_or_create(temp_dir.join("host.json"));
        let mut settings = store.settings();
        settings.signaling_mode = "direct_only".into();
        store.update_settings(settings);
        let server = Arc::new(HostServer::new(store));
        let group = crate::device_group::DeviceGroup::new(server.clone());
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()?;
        let t1 = rt.spawn(group.clone().run());
        let t2 = rt.spawn(group.clone().run_v5_lan());
        let t3 = rt.spawn(group.clone().run_v5_assist());
        std::thread::sleep(Duration::from_millis(200));

        let cpu_before = process_cpu_time_100ns();
        let wall_before = Instant::now();
        std::thread::sleep(Duration::from_millis(1500));
        let wall_100ns = (wall_before.elapsed().as_nanos() / 100) as f64;
        let cpu_delta = process_cpu_time_100ns().saturating_sub(cpu_before) as f64;
        let idle_cpu_pct = (cpu_delta / wall_100ns.max(1.0)) * 100.0;
        println!(
            "Idle host background threads CPU (1.5s wall, 1-core normalized): {:.3}%",
            idle_cpu_pct
        );
        assert!(
            idle_cpu_pct < 2.0,
            "idle background CPU too high: {idle_cpu_pct:.3}%"
        );

        t1.abort();
        t2.abort();
        t3.abort();
        drop(rt);
        let _ = std::fs::remove_dir_all(&temp_dir);
        Ok(())
    }

    #[test]
    fn v5_0_3_normalized_resolution_avoids_spurious_nvenc_rebuild() {
        // Initial profile requested (0, 0) on a 2560x1440 monitor -> actual output is 2560x1440.
        // Client quality payload with explicit (2560, 1440) and identical fps/codec/color must NOT trigger DXGI+NVENC rebuild.
        assert!(!should_rebuild_capture_path(
            2560,
            1440,
            (true, false, false, 0, 0),
            60,
            Codec::H265,
            (true, false, false, 2560, 1440),
            60,
            Codec::H265,
        ));
        // Repeated explicit (1920, 1080) must also not rebuild.
        assert!(!should_rebuild_capture_path(
            2560,
            1440,
            (true, false, false, 1920, 1080),
            60,
            Codec::H265,
            (true, false, false, 1920, 1080),
            60,
            Codec::H265,
        ));
        // Actual changes to resolution, fps, 4:4:4, or codec DO rebuild.
        assert!(should_rebuild_capture_path(
            2560,
            1440,
            (true, false, false, 0, 0),
            60,
            Codec::H265,
            (true, false, false, 1920, 1080),
            60,
            Codec::H265,
        ));
        assert!(should_rebuild_capture_path(
            2560,
            1440,
            (true, false, false, 0, 0),
            60,
            Codec::H265,
            (true, false, false, 2560, 1440),
            120,
            Codec::H265,
        ));
        assert!(should_rebuild_capture_path(
            2560,
            1440,
            (true, false, false, 0, 0),
            60,
            Codec::H265,
            (true, false, true, 2560, 1440),
            60,
            Codec::H265,
        ));
    }

    #[test]
    fn v5_1_0_window_sources_metadata_and_minimized_release_filter() {
        let info = lumadesk_proto::control::CaptureWindowInfo {
            hwnd: 0x12345,
            title: "Notepad".into(),
            process_name: "notepad.exe".into(),
            width: 1280,
            height: 720,
        };
        let v = serialize_capture_window_json(&info);
        assert_eq!(v["hwnd"], "74565");
        assert_eq!(v["title"], "Notepad");
        assert_eq!(v["process_name"], "notepad.exe");
        assert_eq!(v["width"], 1280);
        assert_eq!(v["height"], 720);

        let fallback_info = lumadesk_proto::control::CaptureWindowInfo {
            hwnd: 99,
            title: "Untitled".into(),
            process_name: String::new(),
            width: 0,
            height: 0,
        };
        let v_fb = serialize_capture_window_json(&fallback_info);
        assert_eq!(v_fb["process_name"], "");
        assert_eq!(v_fb["width"], 0);
        assert_eq!(v_fb["height"], 0);

        // Minimized window (Some(None)) drops press/move events but keeps release events
        let batch = vec![
            InputEvent::MouseMoveAbs { x_norm: 100, y_norm: 200 },
            InputEvent::MouseButton { button: 1, down: true },
            InputEvent::MouseButton { button: 1, down: false },
            InputEvent::KeyEvent { vk: 65, scancode: 30, down: true, extended: false },
            InputEvent::KeyEvent { vk: 65, scancode: 30, down: false, extended: false },
        ];
        let (filtered, rect) = filter_input_for_window(batch.clone(), Some(None));
        assert!(rect.is_none());
        assert_eq!(filtered.len(), 2);
        assert!(filtered.iter().all(|e| e.is_release()));

        // Active window (Some(Some(rect))) preserves all events and returns rect
        let r = windows::Win32::Foundation::RECT { left: 10, top: 20, right: 810, bottom: 620 };
        let (full, ret_rect) = filter_input_for_window(batch, Some(Some(r)));
        assert_eq!(full.len(), 5);
        assert_eq!(ret_rect.unwrap().right, 810);
    }

    #[test]
    fn v5_1_1_monotonic_audio_pts_produces_exact_480_sample_offsets() {
        let pts_samples = std::sync::atomic::AtomicU64::new(0);
        let pts0 = next_audio_pts_48khz(&pts_samples);
        let pts1 = next_audio_pts_48khz(&pts_samples);
        let pts2 = next_audio_pts_48khz(&pts_samples);
        assert_eq!(pts0, 0);
        assert_eq!(pts1, 480);
        assert_eq!(pts2, 960);
        assert_eq!(pts1.wrapping_sub(pts0), 480);
        assert_eq!(pts2.wrapping_sub(pts1), 480);
    }

    #[test]
    fn v5_1_2_dedicated_input_thread_processes_immediately_without_capture_sleep() {
        use std::sync::mpsc as std_mpsc;
        use windows::Win32::Foundation::RECT;

        #[derive(Clone)]
        struct RecordedOp {
            thread_name: Option<String>,
            at: Instant,
            kind: &'static str,
            count: usize,
        }

        struct MockTarget {
            ops_tx: std_mpsc::Sender<RecordedOp>,
            held: bool,
            gamepad: bool,
            rumbling: bool,
            haptics_sent: bool,
            rect: RECT,
            window_minimized: Arc<AtomicBool>,
        }

        impl InputTarget for MockTarget {
            fn set_display_rect(&mut self, rect: RECT) {
                self.rect = rect;
            }
            fn apply_events(&mut self, events: &[InputEvent]) {
                for ev in events {
                    match ev {
                        InputEvent::KeyEvent { down, .. } | InputEvent::MouseButton { down, .. } => {
                            self.held = *down;
                        }
                        _ => {}
                    }
                }
                let _ = self.ops_tx.send(RecordedOp {
                    thread_name: std::thread::current().name().map(str::to_string),
                    at: Instant::now(),
                    kind: "apply",
                    count: events.len(),
                });
            }
            fn release_all(&mut self) {
                self.held = false;
                let _ = self.ops_tx.send(RecordedOp {
                    thread_name: std::thread::current().name().map(str::to_string),
                    at: Instant::now(),
                    kind: "release",
                    count: 0,
                });
            }
            fn has_active_inputs(&self) -> bool {
                self.held
            }
            fn submit_gamepad(&mut self, _report: XUsbReport, connect_if_missing: bool) -> bool {
                if !self.gamepad && connect_if_missing {
                    self.gamepad = true;
                    self.rumbling = true;
                    self.haptics_sent = false;
                }
                self.gamepad
            }
            fn has_gamepad(&self) -> bool {
                self.gamepad
            }
            fn drop_gamepad(&mut self) -> bool {
                self.gamepad = false;
                std::mem::replace(&mut self.rumbling, false)
            }
            fn poll_haptics(&mut self) -> Option<(u8, u8)> {
                if self.gamepad && !self.haptics_sent {
                    self.haptics_sent = true;
                    Some((180, 90))
                } else {
                    None
                }
            }
            fn query_window_rect(&self, _hwnd: u64, width: u32, height: u32) -> Option<RECT> {
                if self.window_minimized.load(Ordering::Acquire) {
                    None
                } else {
                    Some(RECT {
                        left: 100,
                        top: 200,
                        right: 100 + width as i32,
                        bottom: 200 + height as i32,
                    })
                }
            }
        }

        let (ops_tx, ops_rx) = std_mpsc::channel();
        let (frame_tx, mut frame_rx) = mpsc::channel(32);
        let stop = Arc::new(AtomicBool::new(false));
        let release = Arc::new(AtomicBool::new(false));
        let allow_input = Arc::new(AtomicBool::new(true));
        let minimized = Arc::new(AtomicBool::new(false));
        let initial_rect = RECT {
            left: 0,
            top: 0,
            right: 1920,
            bottom: 1080,
        };
        let (input_tx, input_join) = spawn_input_thread(
            MockTarget {
                ops_tx,
                held: false,
                gamepad: false,
                rumbling: false,
                haptics_sent: false,
                rect: initial_rect,
                window_minimized: minimized.clone(),
            },
            frame_tx,
            stop.clone(),
            release.clone(),
            allow_input.clone(),
            initial_rect,
        )
        .unwrap();

        // Simulate a slow 30fps capture thread actively sleeping in `timer.wait_next()` for 180ms.
        let capture_sleeping = Arc::new(AtomicBool::new(true));
        let sleep_flag = capture_sleeping.clone();
        let capture_blocker = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(180));
            sleep_flag.store(false, Ordering::Release);
        });

        let sent_at = Instant::now();
        input_tx
            .try_send(InputThreadCommand::Apply(vec![InputEvent::KeyEvent {
                vk: 0x41,
                scancode: 0x1E,
                down: true,
                extended: false,
            }]))
            .unwrap();

        let applied = ops_rx.recv_timeout(Duration::from_millis(40)).unwrap();
        assert_eq!((applied.kind, applied.count), ("apply", 1));
        assert_eq!(applied.thread_name.as_deref(), Some("strata-v5-input"));
        assert!(
            applied.at.saturating_duration_since(sent_at) < Duration::from_millis(40),
            "input stalled behind capture loop sleep"
        );
        assert!(
            capture_sleeping.load(Ordering::Acquire),
            "expected input to execute while capture thread is still sleeping"
        );

        // Revoking allow_input_control immediately invokes release_all() on strata-v5-input.
        allow_input.store(false, Ordering::Release);
        input_tx
            .try_send(InputThreadCommand::SetAllowInput(false))
            .unwrap();
        let released = ops_rx.recv_timeout(Duration::from_millis(40)).unwrap();
        assert_eq!(released.kind, "release");
        assert!(capture_sleeping.load(Ordering::Acquire));

        // Minimized window filters out press/move events and passes through release events.
        allow_input.store(true, Ordering::Release);
        input_tx
            .try_send(InputThreadCommand::SetAllowInput(true))
            .unwrap();
        input_tx
            .try_send(InputThreadCommand::SetWindow(Some(1234)))
            .unwrap();
        minimized.store(true, Ordering::Release);
        input_tx
            .try_send(InputThreadCommand::Apply(vec![
                InputEvent::KeyEvent {
                    vk: 0x42,
                    scancode: 0x30,
                    down: true,
                    extended: false,
                },
                InputEvent::KeyEvent {
                    vk: 0x42,
                    scancode: 0x30,
                    down: false,
                    extended: false,
                },
            ]))
            .unwrap();
        let rel_only = ops_rx.recv_timeout(Duration::from_millis(40)).unwrap();
        assert_eq!((rel_only.kind, rel_only.count), ("apply", 1));

        // Gamepad input triggers 16ms haptics polling and zero-rumble cleanup on ReleaseAll.
        minimized.store(false, Ordering::Release);
        input_tx
            .try_send(InputThreadCommand::Apply(vec![InputEvent::GamepadState {
                buttons: 0x1000,
                lt: 0,
                rt: 0,
                lx: 0,
                ly: 0,
                rx: 0,
                ry: 0,
            }]))
            .unwrap();
        let wait_haptic = Instant::now() + Duration::from_millis(120);
        let mut got_haptics = false;
        while Instant::now() < wait_haptic {
            if let Ok(CaptureFrame::Haptics(180, 90)) = frame_rx.try_recv() {
                got_haptics = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(4));
        }
        assert!(got_haptics, "expected haptics event from 16ms input thread poll");
        input_tx.try_send(InputThreadCommand::ReleaseAll).unwrap();
        let _ = ops_rx.recv_timeout(Duration::from_millis(40)).unwrap();
        let mut got_stop_haptics = false;
        let wait_stop = Instant::now() + Duration::from_millis(80);
        while Instant::now() < wait_stop {
            if let Ok(CaptureFrame::Haptics(0, 0)) = frame_rx.try_recv() {
                got_stop_haptics = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(2));
        }
        assert!(got_stop_haptics, "expected Haptics(0, 0) on ReleaseAll");

        stop.store(true, Ordering::Release);
        let _ = input_tx.try_send(InputThreadCommand::Shutdown);
        let _ = input_join.join();
        let _ = capture_blocker.join();
    }
}
