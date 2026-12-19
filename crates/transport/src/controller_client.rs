//! UDP client and non-blocking standalone coalescing session for virtual controller / input.
//!
//! Guarantees:
//! - Runs on its own dedicated thread & UDP socket, completely isolated from video decoding.
//! - Latest-state-wins coalescing for analog/gamepad, saturating accumulation for mouse/scroll.
//! - Analog micro-deadzone (`256 / 32767`) so touchscreen noise does not flood the link.
//! - Strict token-bucket hard cap (`< 300 Kbps`, target ideal `30–80 Kbps`) including IP+UDP overhead.
//! - Adaptive tick rate (`120 Hz` normal, `60 Hz` paced, `~45 Hz` throttled) driven by `rtt_ratio`.
//! - `ReleaseAll` always bypasses rate limiting so held keys/buttons never get stuck.
//!
//! Inspired by Google's BBR congestion control algorithm (Cardwell et al.).

use std::collections::VecDeque;
use std::io::ErrorKind;
use std::net::{SocketAddr, UdpSocket};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use moonlight_protocol::ControllerOnlyPayload;

use crate::crypto::{SecureChannel, TransportError};

/// Maximum queued discrete events (key/mouse button transitions) before dropping the oldest.
pub const MAX_DISCRETE_QUEUE: usize = 64;

/// Default periodic heartbeat interval (companion host times out at 3s).
pub const DEFAULT_HEARTBEAT_INTERVAL: Duration = Duration::from_millis(1000);

/// Hard bandwidth ceiling for the standalone input channel (`300 Kbps` = `37_500 bytes/sec`).
pub const INPUT_BANDWIDTH_CAP_BYTES_PER_SEC: u64 = 24_000;

/// Conservative per-packet IPv4 + UDP header overhead added to every frame length estimate.
pub const IP_UDP_OVERHEAD_BYTES: usize = 28;

/// Token-bucket burst ceiling (keeps instantaneous spikes strictly bounded).
const TOKEN_BUCKET_BURST_BYTES: f64 = 2_400.0;

/// Normal input scheduler tick interval (`120 Hz` ≈ 8.3 ms).
pub const INPUT_TICK_INTERVAL_NORMAL: Duration = Duration::from_millis(8);

/// Degraded-network input scheduler tick interval (`60 Hz` ≈ 16.7 ms).
pub const INPUT_TICK_INTERVAL_DEGRADED: Duration = Duration::from_millis(16);

/// BBR-style paced tick interval (`60 Hz` ≈ 16.7 ms) when `rtt_ratio` starts inflating (`1.3 < r <= 1.8`).
pub const INPUT_TICK_INTERVAL_BBR_PACED: Duration = Duration::from_millis(16);

/// BBR-style throttled tick interval (`~45 Hz` ≈ 22 ms) when `rtt_ratio` indicates uplink bloat (`> 1.8`).
pub const INPUT_TICK_INTERVAL_BBR_THROTTLED: Duration = Duration::from_millis(22);

/// Clean-path RTT inflation ratio (`current_rtt / RTprop <= 1.3`): keep full normal tick rate.
pub const BBR_RTT_RATIO_CLEAN: f32 = 1.3;

/// Lower hysteresis margin (`<= 1.2`) required to recover from Paced (`60 Hz`) back to Clean (`120 Hz`).
pub const BBR_RTT_RATIO_CLEAN_RECOVER: f32 = 1.2;

/// Congested uplink RTT inflation ratio (`current_rtt / RTprop > 1.8`): throttle PPS to ~45 Hz.
pub const BBR_RTT_RATIO_CONGESTED: f32 = 1.8;

/// Lower hysteresis margin (`<= 1.6`) required to recover from Throttled (`~45 Hz`) back to Paced (`60 Hz`).
pub const BBR_RTT_RATIO_CONGESTED_RECOVER: f32 = 1.6;

/// Consecutive healthy ratio updates required before stepping input tick rate back up.
pub const BBR_PACING_RECOVER_TICKS: u32 = 3;

/// Micro-deadzone for analog axes (out of `32_767`, ~0.78%) suppressing touchscreen jitter noise.
pub const ANALOG_MICRO_DEADZONE: i16 = 256;

/// Tighter micro-deadzone (out of `32_767`, ~1.56%) applied during BBR-style uplink pacing.
pub const ANALOG_MICRO_DEADZONE_PACED: i16 = 512;

/// Adaptive input pacing tier with asymmetric hysteresis (fast down, smooth up).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub enum InputPacingTier {
    /// Clean pipe (`rtt_ratio <= 1.3`, not degraded): `120 Hz` (`8 ms`), deadzone `256`.
    #[default]
    Clean,
    /// Mild inflation (`1.3 < rtt_ratio <= 1.8`): `60 Hz` (`16 ms`), deadzone `512`.
    Paced,
    /// Congested uplink (`rtt_ratio > 1.8`): `~45 Hz` (`22 ms`), deadzone `512`.
    Throttled,
}

impl InputPacingTier {
    #[inline]
    pub const fn tick_interval(self) -> Duration {
        match self {
            Self::Clean => INPUT_TICK_INTERVAL_NORMAL,
            Self::Paced => INPUT_TICK_INTERVAL_BBR_PACED,
            Self::Throttled => INPUT_TICK_INTERVAL_BBR_THROTTLED,
        }
    }

    #[inline]
    pub const fn tick_hz(self) -> u32 {
        match self {
            Self::Clean => 120,
            Self::Paced => 60,
            Self::Throttled => 45,
        }
    }

    #[inline]
    pub const fn deadzone(self) -> i16 {
        match self {
            Self::Clean => ANALOG_MICRO_DEADZONE,
            Self::Paced | Self::Throttled => ANALOG_MICRO_DEADZONE_PACED,
        }
    }
}

/// Inspired by Google's BBR congestion control algorithm (Cardwell et al.).
/// Zero-allocation asymmetric hysteresis controller preventing `120 ↔ 60 ↔ 45 Hz` flapping.
#[derive(Debug, Default, Clone, Copy)]
pub struct BbrPacingController {
    tier: InputPacingTier,
    healthy_streak: u32,
}

impl BbrPacingController {
    pub const fn new() -> Self {
        Self {
            tier: InputPacingTier::Clean,
            healthy_streak: 0,
        }
    }

    pub const fn tier(&self) -> InputPacingTier {
        self.tier
    }

    /// Updates the pacing tier.
    ///
    /// - **Fast step-down:** enters `Paced` immediately when `> 1.3`, `Throttled` when `> 1.8`.
    /// - **Smooth step-up:** requires `BBR_PACING_RECOVER_TICKS` consecutive updates below the
    ///   hysteresis margin (`<= 1.6` for `Throttled → Paced`, `<= 1.2` for `Paced → Clean`).
    pub fn update(&mut self, rtt_ratio: f32, degraded: bool) -> InputPacingTier {
        let ratio = if rtt_ratio.is_finite() {
            rtt_ratio.max(1.0)
        } else {
            1.0
        };

        // Fast step-down on inflation spikes.
        if ratio > BBR_RTT_RATIO_CONGESTED {
            self.tier = InputPacingTier::Throttled;
            self.healthy_streak = 0;
            return self.tier;
        }
        if (degraded || ratio > BBR_RTT_RATIO_CLEAN) && self.tier == InputPacingTier::Clean {
            self.tier = InputPacingTier::Paced;
            self.healthy_streak = 0;
            return self.tier;
        }

        // Smooth step-up with asymmetric hysteresis (never jumps 45 Hz -> 120 Hz directly).
        match self.tier {
            InputPacingTier::Clean => {
                self.healthy_streak = 0;
            }
            InputPacingTier::Throttled => {
                if ratio <= BBR_RTT_RATIO_CONGESTED_RECOVER {
                    self.healthy_streak = self.healthy_streak.saturating_add(1);
                    if self.healthy_streak >= BBR_PACING_RECOVER_TICKS {
                        self.tier = InputPacingTier::Paced;
                        self.healthy_streak = 0;
                    }
                } else {
                    self.healthy_streak = 0;
                }
            }
            InputPacingTier::Paced => {
                if !degraded && ratio <= BBR_RTT_RATIO_CLEAN_RECOVER {
                    self.healthy_streak = self.healthy_streak.saturating_add(1);
                    if self.healthy_streak >= BBR_PACING_RECOVER_TICKS {
                        self.tier = InputPacingTier::Clean;
                        self.healthy_streak = 0;
                    }
                } else {
                    self.healthy_streak = 0;
                }
            }
        }
        self.tier
    }

    pub fn reset(&mut self) {
        self.tier = InputPacingTier::Clean;
        self.healthy_streak = 0;
    }
}

/// Inspired by Google's BBR congestion control algorithm (Cardwell et al.).
/// Selects the adaptive input scheduler tick interval from `rtt_ratio` (`current_rtt / RTprop`).
///
/// - Clean pipe (`rtt_ratio <= 1.3`, not degraded): `120 Hz` (`8 ms`).
/// - Mild inflation (`1.3 < rtt_ratio <= 1.8`): `60 Hz` (`16 ms`).
/// - Elevated uplink queue (`rtt_ratio > 1.8`): `~45 Hz` (`22 ms`).
#[inline]
pub fn bbr_input_tick_interval(rtt_ratio: f32, degraded: bool) -> Duration {
    let ratio = if rtt_ratio.is_finite() {
        rtt_ratio.max(1.0)
    } else {
        1.0
    };
    if ratio > BBR_RTT_RATIO_CONGESTED {
        INPUT_TICK_INTERVAL_BBR_THROTTLED
    } else if degraded || ratio > BBR_RTT_RATIO_CLEAN {
        INPUT_TICK_INTERVAL_BBR_PACED
    } else {
        INPUT_TICK_INTERVAL_NORMAL
    }
}

/// Inspired by Google's BBR congestion control algorithm (Cardwell et al.).
/// Tightens analog coalescing deadzone while uplink RTT is inflating above `RTprop`.
#[inline]
pub fn bbr_analog_deadzone(rtt_ratio: f32, degraded: bool) -> i16 {
    let ratio = if rtt_ratio.is_finite() {
        rtt_ratio.max(1.0)
    } else {
        1.0
    };
    if degraded || ratio > BBR_RTT_RATIO_CLEAN {
        ANALOG_MICRO_DEADZONE_PACED
    } else {
        ANALOG_MICRO_DEADZONE
    }
}

/// Consecutive non-WouldBlock socket errors before rebinding the UDP socket.
const REBIND_ERROR_THRESHOLD: u32 = 3;

pub struct ControllerOnlyClient {
    socket: UdpSocket,
    remote: SocketAddr,
    channel: SecureChannel,
}

impl ControllerOnlyClient {
    pub fn connect(
        remote: SocketAddr,
        pairing_secret: &str,
        session_id: u64,
    ) -> Result<Self, TransportError> {
        let socket = bind_nonblocking_socket(remote)?;
        Ok(Self {
            socket,
            remote,
            channel: SecureChannel::new(pairing_secret, session_id),
        })
    }

    /// Recreates the underlying non-blocking UDP socket after a network change or Doze wake
    /// while preserving `SecureChannel` sequence numbers so the host replay guard stays in sync.
    pub fn rebind_socket(&mut self) -> Result<(), TransportError> {
        self.socket = bind_nonblocking_socket(self.remote)?;
        Ok(())
    }

    /// Encrypts and transmits `payload`, returning the wire byte count including IP+UDP overhead.
    pub fn send(&mut self, payload: ControllerOnlyPayload) -> Result<usize, TransportError> {
        let frame = self.channel.seal(payload)?;
        self.socket.send_to(&frame, self.remote)?;
        Ok(frame.len() + IP_UDP_OVERHEAD_BYTES)
    }

    pub fn send_heartbeat(&mut self) -> Result<usize, TransportError> {
        self.send(ControllerOnlyPayload::Heartbeat)
    }

    pub fn send_release_all(&mut self) -> Result<usize, TransportError> {
        self.send(ControllerOnlyPayload::ReleaseAll)
    }
}

fn bind_nonblocking_socket(remote: SocketAddr) -> Result<UdpSocket, TransportError> {
    let bind_addr = if remote.is_ipv6() {
        "[::]:0"
    } else {
        "0.0.0.0:0"
    };
    let socket = UdpSocket::bind(bind_addr)?;
    socket.set_nonblocking(true)?;
    Ok(socket)
}

/// Token-bucket hard bandwidth guard (`< 300 Kbps`) with rolling 1-second telemetry.
pub struct InputBandwidthGuard {
    tokens: f64,
    last_refill: Instant,
    rate_bytes_per_sec: f64,
    window_start: Instant,
    window_bytes: u64,
    window_packets: u64,
    pub current_kbps: u32,
    pub peak_kbps: u32,
    pub current_pps: u32,
    pub total_wire_bytes: u64,
    pub rate_limited_drops: u64,
}

impl InputBandwidthGuard {
    pub fn new(cap_bytes_per_sec: u64) -> Self {
        let now = Instant::now();
        let rate = cap_bytes_per_sec.max(1) as f64;
        Self {
            tokens: TOKEN_BUCKET_BURST_BYTES.min(rate),
            last_refill: now,
            rate_bytes_per_sec: rate,
            window_start: now,
            window_bytes: 0,
            window_packets: 0,
            current_kbps: 0,
            peak_kbps: 0,
            current_pps: 0,
            total_wire_bytes: 0,
            rate_limited_drops: 0,
        }
    }

    /// Returns `true` if `estimated_wire_bytes` fits inside the `< 300 Kbps` token bucket.
    pub fn allow(&mut self, estimated_wire_bytes: usize) -> bool {
        let now = Instant::now();
        let elapsed = now.duration_since(self.last_refill).as_secs_f64();
        self.last_refill = now;
        let max_burst = TOKEN_BUCKET_BURST_BYTES.min(self.rate_bytes_per_sec);
        self.tokens = (self.tokens + elapsed * self.rate_bytes_per_sec).min(max_burst);

        let cost = estimated_wire_bytes as f64;
        if self.tokens < cost {
            self.rate_limited_drops += 1;
            return false;
        }
        self.tokens -= cost;
        true
    }

    /// Records a transmitted packet's wire size (including IP+UDP overhead) for telemetry.
    pub fn record_sent(&mut self, wire_bytes: usize) {
        let now = Instant::now();
        self.total_wire_bytes = self.total_wire_bytes.saturating_add(wire_bytes as u64);
        self.window_bytes = self.window_bytes.saturating_add(wire_bytes as u64);
        self.window_packets = self.window_packets.saturating_add(1);

        let elapsed = now.duration_since(self.window_start).as_secs_f64();
        if elapsed >= 0.5 {
            let kbps = ((self.window_bytes as f64 * 8.0) / (elapsed * 1_000.0)).round() as u32;
            let pps = (self.window_packets as f64 / elapsed).round() as u32;
            self.current_kbps = kbps;
            self.current_pps = pps;
            if kbps > self.peak_kbps {
                self.peak_kbps = kbps;
            }
            self.window_start = now;
            self.window_bytes = 0;
            self.window_packets = 0;
        }
    }
}

/// Conservative wire size estimate (frame + IP/UDP header) for token-bucket admission.
fn estimate_wire_bytes(payload: &ControllerOnlyPayload) -> usize {
    let body = match payload {
        ControllerOnlyPayload::Gamepad { .. } => 210,
        ControllerOnlyPayload::MouseMove { .. } | ControllerOnlyPayload::Scroll { .. } => 130,
        ControllerOnlyPayload::Key { .. } | ControllerOnlyPayload::MouseButton { .. } => 140,
        ControllerOnlyPayload::Heartbeat | ControllerOnlyPayload::ReleaseAll => 110,
    };
    body + IP_UDP_OVERHEAD_BYTES
}

/// Applies micro-deadzone suppression to an analog axis delta check.
#[inline]
fn analog_changed(prev: i16, next: i16, deadzone: i16) -> bool {
    if next == 0 && prev != 0 {
        return true; // Always transmit return-to-center cleanly.
    }
    prev.abs_diff(next) > deadzone.max(0) as u16
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct GamepadSnapshot {
    buttons: u32,
    left_trigger: u8,
    right_trigger: u8,
    left_stick_x: i16,
    left_stick_y: i16,
    right_stick_x: i16,
    right_stick_y: i16,
}

impl GamepadSnapshot {
    fn from_payload(payload: &ControllerOnlyPayload) -> Option<Self> {
        match *payload {
            ControllerOnlyPayload::Gamepad {
                buttons,
                left_trigger,
                right_trigger,
                left_stick_x,
                left_stick_y,
                right_stick_x,
                right_stick_y,
            } => Some(Self {
                buttons,
                left_trigger,
                right_trigger,
                left_stick_x,
                left_stick_y,
                right_stick_x,
                right_stick_y,
            }),
            _ => None,
        }
    }

    fn differs_meaningfully(&self, other: &Self, deadzone: i16) -> bool {
        self.buttons != other.buttons
            || self.left_trigger.abs_diff(other.left_trigger) > 1
            || self.right_trigger.abs_diff(other.right_trigger) > 1
            || analog_changed(self.left_stick_x, other.left_stick_x, deadzone)
            || analog_changed(self.left_stick_y, other.left_stick_y, deadzone)
            || analog_changed(self.right_stick_x, other.right_stick_x, deadzone)
            || analog_changed(self.right_stick_y, other.right_stick_y, deadzone)
    }
}

/// Runtime telemetry for [`ControllerOnlySession`] (useful for HUD, diagnostics, and soak tests).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct SessionStats {
    pub sent_packets: u64,
    pub total_wire_bytes: u64,
    pub current_kbps: u32,
    pub peak_kbps: u32,
    pub current_pps: u32,
    pub rate_limited_drops: u64,
    pub send_errors: u64,
    pub would_block_events: u64,
    pub socket_rebinds: u64,
    pub coalesced_gamepad: u64,
    pub deduped_gamepad: u64,
    pub dropped_discrete: u64,
    pub heartbeats_sent: u64,
    /// Latest BBR-style RTT ratio (`current_rtt / RTprop`) scaled by 100 (e.g. `130` = `1.30x`).
    pub current_rtt_ratio_x100: u32,
    /// Active adaptive scheduler tick rate in Hz (`120`, `60`, or `45`).
    pub current_tick_hz: u32,
}

struct PendingInputState {
    latest_gamepad: Option<ControllerOnlyPayload>,
    last_sent_gamepad: Option<GamepadSnapshot>,
    pending_mouse_dx: i32,
    pending_mouse_dy: i32,
    pending_scroll_dx: i32,
    pending_scroll_dy: i32,
    discrete_queue: VecDeque<ControllerOnlyPayload>,
    release_all_pending: bool,
    heartbeat_requested: bool,
    degraded: bool,
    rtt_ratio: f32,
    pacing: BbrPacingController,
    shutdown: bool,
    stats: SessionStats,
}

impl Default for PendingInputState {
    fn default() -> Self {
        Self {
            latest_gamepad: None,
            last_sent_gamepad: None,
            pending_mouse_dx: 0,
            pending_mouse_dy: 0,
            pending_scroll_dx: 0,
            pending_scroll_dy: 0,
            discrete_queue: VecDeque::new(),
            release_all_pending: false,
            heartbeat_requested: false,
            degraded: false,
            rtt_ratio: 1.0,
            pacing: BbrPacingController::new(),
            shutdown: false,
            stats: SessionStats {
                current_rtt_ratio_x100: 100,
                current_tick_hz: 120,
                ..SessionStats::default()
            },
        }
    }
}

impl PendingInputState {
    fn has_work(&self) -> bool {
        self.shutdown
            || self.release_all_pending
            || self.heartbeat_requested
            || self.latest_gamepad.is_some()
            || self.pending_mouse_dx != 0
            || self.pending_mouse_dy != 0
            || self.pending_scroll_dx != 0
            || self.pending_scroll_dy != 0
            || !self.discrete_queue.is_empty()
    }

    fn enqueue(&mut self, payload: ControllerOnlyPayload) {
        if self.shutdown {
            return;
        }
        match payload {
            ControllerOnlyPayload::Gamepad { .. } => {
                // Micro-deadzone + delta-only suppression when nothing is pending.
                // Tightens automatically when BBR pacing tier is Paced/Throttled.
                let deadzone = self.pacing.tier().deadzone();
                if self.latest_gamepad.is_none()
                    && let (Some(prev), Some(next)) = (
                        self.last_sent_gamepad,
                        GamepadSnapshot::from_payload(&payload),
                    )
                    && !prev.differs_meaningfully(&next, deadzone)
                {
                    self.stats.deduped_gamepad += 1;
                    return;
                }
                if self.latest_gamepad.is_some() {
                    self.stats.coalesced_gamepad += 1;
                }
                self.latest_gamepad = Some(payload);
            }
            ControllerOnlyPayload::MouseMove { dx, dy } => {
                self.pending_mouse_dx = self.pending_mouse_dx.saturating_add(i32::from(dx));
                self.pending_mouse_dy = self.pending_mouse_dy.saturating_add(i32::from(dy));
            }
            ControllerOnlyPayload::Scroll { dx, dy } => {
                self.pending_scroll_dx = self.pending_scroll_dx.saturating_add(i32::from(dx));
                self.pending_scroll_dy = self.pending_scroll_dy.saturating_add(i32::from(dy));
            }
            ControllerOnlyPayload::ReleaseAll => {
                self.clear_pending();
                self.last_sent_gamepad = None;
                self.release_all_pending = true;
            }
            ControllerOnlyPayload::Heartbeat => {
                self.heartbeat_requested = true;
            }
            discrete => {
                if self.discrete_queue.len() >= MAX_DISCRETE_QUEUE {
                    self.discrete_queue.pop_front();
                    self.stats.dropped_discrete += 1;
                }
                self.discrete_queue.push_back(discrete);
            }
        }
    }

    fn clear_pending(&mut self) {
        self.latest_gamepad = None;
        self.pending_mouse_dx = 0;
        self.pending_mouse_dy = 0;
        self.pending_scroll_dx = 0;
        self.pending_scroll_dy = 0;
        self.discrete_queue.clear();
    }

    fn take_batch(&mut self, out: &mut Vec<ControllerOnlyPayload>, allow_continuous: bool) {
        out.clear();
        if self.release_all_pending {
            self.release_all_pending = false;
            out.push(ControllerOnlyPayload::ReleaseAll);
            return;
        }
        // Discrete button/key transitions always go first with zero pacing delay.
        while let Some(ev) = self.discrete_queue.pop_front() {
            out.push(ev);
        }
        if allow_continuous {
            if let Some(gp) = self.latest_gamepad.take() {
                self.last_sent_gamepad = GamepadSnapshot::from_payload(&gp);
                out.push(gp);
            }
            if self.pending_mouse_dx != 0 || self.pending_mouse_dy != 0 {
                let dx =
                    self.pending_mouse_dx
                        .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
                let dy =
                    self.pending_mouse_dy
                        .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
                self.pending_mouse_dx -= i32::from(dx);
                self.pending_mouse_dy -= i32::from(dy);
                out.push(ControllerOnlyPayload::MouseMove { dx, dy });
            }
            if self.pending_scroll_dx != 0 || self.pending_scroll_dy != 0 {
                let dx =
                    self.pending_scroll_dx
                        .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
                let dy =
                    self.pending_scroll_dy
                        .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
                self.pending_scroll_dx -= i32::from(dx);
                self.pending_scroll_dy -= i32::from(dy);
                out.push(ControllerOnlyPayload::Scroll { dx, dy });
            }
        }
        if self.heartbeat_requested {
            self.heartbeat_requested = false;
            out.push(ControllerOnlyPayload::Heartbeat);
        }
    }
}

/// Non-blocking, bounded, coalescing, `< 300 Kbps` rate-capped standalone input session.
///
/// Safe to call from the Android UI thread at 120–240 Hz: `enqueue()` never performs
/// encryption or network I/O and never shares locks with video decoding or rendering.
pub struct ControllerOnlySession {
    shared: Arc<(Mutex<PendingInputState>, Condvar)>,
    worker: Option<JoinHandle<()>>,
}

impl ControllerOnlySession {
    pub fn connect(
        remote: SocketAddr,
        pairing_secret: &str,
        session_id: u64,
    ) -> Result<Self, TransportError> {
        Self::connect_with_heartbeat(
            remote,
            pairing_secret,
            session_id,
            DEFAULT_HEARTBEAT_INTERVAL,
        )
    }

    pub fn connect_with_heartbeat(
        remote: SocketAddr,
        pairing_secret: &str,
        session_id: u64,
        heartbeat_interval: Duration,
    ) -> Result<Self, TransportError> {
        let mut client = ControllerOnlyClient::connect(remote, pairing_secret, session_id)?;
        let _ = client.send_heartbeat();

        let shared = Arc::new((Mutex::new(PendingInputState::default()), Condvar::new()));
        let worker_shared = Arc::clone(&shared);
        let worker = thread::Builder::new()
            .name("moonlight-co-tx".to_string())
            .spawn(move || run_worker(client, worker_shared, heartbeat_interval))?;

        Ok(Self {
            shared,
            worker: Some(worker),
        })
    }

    /// Switches adaptive tick rate between `120 Hz` (normal) and `60 Hz` (degraded network).
    pub fn set_degraded(&self, degraded: bool) {
        let (lock, _) = &*self.shared;
        if let Ok(mut state) = lock.lock() {
            state.degraded = degraded;
            let ratio = state.rtt_ratio;
            let tier = state.pacing.update(ratio, degraded);
            state.stats.current_tick_hz = tier.tick_hz();
        }
    }

    /// Updates the BBR-style `rtt_ratio` (`current_rtt / RTprop`) with asymmetric hysteresis.
    ///
    /// - Fast step-down: `> 1.3` → `60 Hz` (`16 ms`), `> 1.8` → `~45 Hz` (`22 ms`), deadzone `512`.
    /// - Smooth step-up: requires 3 consecutive updates `<= 1.6` (`45 → 60 Hz`) and `<= 1.2` (`60 → 120 Hz`).
    pub fn set_rtt_ratio(&self, rtt_ratio: f32) {
        let ratio = if rtt_ratio.is_finite() {
            rtt_ratio.clamp(1.0, 10.0)
        } else {
            1.0
        };
        let (lock, _) = &*self.shared;
        if let Ok(mut state) = lock.lock() {
            state.rtt_ratio = ratio;
            state.stats.current_rtt_ratio_x100 = (ratio * 100.0).round() as u32;
            let degraded = state.degraded;
            let tier = state.pacing.update(ratio, degraded);
            state.stats.current_tick_hz = tier.tick_hz();
        }
    }

    /// Resets pacing hysteresis immediately on endpoint change (e.g., LAN ↔ Tailscale switch).
    pub fn reset_pacing(&self) {
        let (lock, _) = &*self.shared;
        if let Ok(mut state) = lock.lock() {
            state.rtt_ratio = 1.0;
            state.pacing.reset();
            state.stats.current_rtt_ratio_x100 = 100;
            state.stats.current_tick_hz = state.pacing.tier().tick_hz();
        }
    }

    /// Enqueues an input payload without blocking on network I/O.
    /// High-frequency gamepad/mouse/scroll events are coalesced; discrete events use a bounded ring.
    pub fn enqueue(&self, payload: ControllerOnlyPayload) -> bool {
        let (lock, cvar) = &*self.shared;
        let Ok(mut state) = lock.lock() else {
            return false;
        };
        if state.shutdown {
            return false;
        }
        state.enqueue(payload);
        cvar.notify_one();
        true
    }

    pub fn request_heartbeat(&self) -> bool {
        self.enqueue(ControllerOnlyPayload::Heartbeat)
    }

    pub fn request_release_all(&self) -> bool {
        self.enqueue(ControllerOnlyPayload::ReleaseAll)
    }

    pub fn stats(&self) -> SessionStats {
        let (lock, _) = &*self.shared;
        lock.lock().map(|s| s.stats).unwrap_or_default()
    }
}

impl Drop for ControllerOnlySession {
    fn drop(&mut self) {
        let (lock, cvar) = &*self.shared;
        if let Ok(mut state) = lock.lock() {
            state.clear_pending();
            state.shutdown = true;
            cvar.notify_all();
        }
        if let Some(handle) = self.worker.take() {
            let _ = handle.join();
        }
    }
}

fn run_worker(
    mut client: ControllerOnlyClient,
    shared: Arc<(Mutex<PendingInputState>, Condvar)>,
    heartbeat_interval: Duration,
) {
    let wait_slice = heartbeat_interval.min(Duration::from_millis(250));
    let mut batch = Vec::with_capacity(MAX_DISCRETE_QUEUE + 4);
    let mut guard = InputBandwidthGuard::new(INPUT_BANDWIDTH_CAP_BYTES_PER_SEC);
    let mut last_tx = Instant::now();
    let mut last_tick = Instant::now() - INPUT_TICK_INTERVAL_NORMAL;
    let mut consecutive_errors: u32 = 0;

    loop {
        let (lock, cvar) = &*shared;
        let (should_exit, advanced_continuous) = {
            let Ok(mut state) = lock.lock() else {
                break;
            };
            if !state.has_work() {
                let Ok((g, _)) = cvar.wait_timeout(state, wait_slice) else {
                    break;
                };
                state = g;
            }
            if state.shutdown {
                (true, false)
            } else {
                // Enforce BBR-style adaptive tick pacing with asymmetric hysteresis.
                // Discrete button/key transitions and ReleaseAll ALWAYS bypass tick sleep
                // while continuous analog/mouse/scroll stay coalesced until min_tick elapses.
                let min_tick = state.pacing.tier().tick_interval();
                let allow_continuous = last_tick.elapsed() >= min_tick;
                if !allow_continuous
                    && !state.release_all_pending
                    && state.discrete_queue.is_empty()
                {
                    let remaining = min_tick - last_tick.elapsed();
                    drop(state);
                    thread::sleep(remaining);
                    continue;
                }
                state.take_batch(&mut batch, allow_continuous);
                (false, allow_continuous)
            }
        };

        if should_exit {
            let _ = client.send_release_all();
            break;
        }

        if advanced_continuous {
            last_tick = Instant::now();
        }

        if batch.is_empty() && last_tx.elapsed() >= heartbeat_interval {
            batch.push(ControllerOnlyPayload::Heartbeat);
        }

        let mut sent_ok = 0u64;
        let mut errs = 0u64;
        let mut would_blocks = 0u64;
        let mut rebinds = 0u64;
        let mut heartbeats = 0u64;

        for payload in batch.drain(..) {
            let is_release_all = matches!(payload, ControllerOnlyPayload::ReleaseAll);
            let is_hb = matches!(payload, ControllerOnlyPayload::Heartbeat);
            // Hard <300 Kbps token-bucket guard; ReleaseAll always bypasses so nothing sticks.
            if !is_release_all && !guard.allow(estimate_wire_bytes(&payload)) {
                continue;
            }
            match client.send(payload) {
                Ok(wire_bytes) => {
                    guard.record_sent(wire_bytes);
                    sent_ok += 1;
                    if is_hb {
                        heartbeats += 1;
                    }
                    consecutive_errors = 0;
                    last_tx = Instant::now();
                }
                Err(TransportError::Io(ref io_err))
                    if io_err.kind() == ErrorKind::WouldBlock
                        || io_err.kind() == ErrorKind::Interrupted =>
                {
                    would_blocks += 1;
                    thread::yield_now();
                }
                Err(_) => {
                    errs += 1;
                    consecutive_errors = consecutive_errors.saturating_add(1);
                    if consecutive_errors >= REBIND_ERROR_THRESHOLD {
                        consecutive_errors = 0;
                        if client.rebind_socket().is_ok() {
                            rebinds += 1;
                            if let Ok(bytes) = client.send_heartbeat() {
                                guard.record_sent(bytes);
                            }
                            last_tx = Instant::now();
                        }
                    }
                }
            }
        }

        if (sent_ok > 0 || errs > 0 || would_blocks > 0 || rebinds > 0 || heartbeats > 0)
            && let Ok(mut state) = lock.lock()
        {
            state.stats.sent_packets += sent_ok;
            state.stats.total_wire_bytes = guard.total_wire_bytes;
            state.stats.current_kbps = guard.current_kbps;
            state.stats.peak_kbps = guard.peak_kbps;
            state.stats.current_pps = guard.current_pps;
            state.stats.rate_limited_drops = guard.rate_limited_drops;
            state.stats.send_errors += errs;
            state.stats.would_block_events += would_blocks;
            state.stats.socket_rebinds += rebinds;
            state.stats.heartbeats_sent += heartbeats;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_bucket_enforces_strict_sub_300kbps_cap() {
        let mut guard = InputBandwidthGuard::new(INPUT_BANDWIDTH_CAP_BYTES_PER_SEC);
        let mut allowed = 0u64;
        let mut dropped = 0u64;
        for _ in 0..100 {
            if guard.allow(238) {
                allowed += 1;
            } else {
                dropped += 1;
            }
        }
        assert!(allowed > 0, "initial burst must allow packets");
        assert!(
            dropped > 0,
            "spam burst must be rate-limited below 300 Kbps"
        );
        assert_eq!(guard.rate_limited_drops, dropped);
    }

    #[test]
    fn micro_deadzone_suppresses_noise_but_passes_real_movement_and_center() {
        assert!(!analog_changed(1000, 1100, ANALOG_MICRO_DEADZONE)); // within 256 deadzone
        assert!(analog_changed(1000, 1500, ANALOG_MICRO_DEADZONE)); // real movement
        assert!(analog_changed(100, 0, ANALOG_MICRO_DEADZONE)); // return-to-center always passes
    }

    #[test]
    fn bbr_adaptive_input_pacing_scales_tick_rate_and_deadzone_with_rtt_ratio() {
        // Clean path (<= 1.3): normal 120 Hz (8 ms) & tight 256 deadzone.
        assert_eq!(
            bbr_input_tick_interval(1.0, false),
            INPUT_TICK_INTERVAL_NORMAL
        );
        assert_eq!(
            bbr_input_tick_interval(1.3, false),
            INPUT_TICK_INTERVAL_NORMAL
        );
        assert_eq!(bbr_analog_deadzone(1.2, false), ANALOG_MICRO_DEADZONE);

        // Mild uplink inflation (1.3 < ratio <= 1.8): paced 60 Hz (16 ms) & deadzone 512.
        assert_eq!(
            bbr_input_tick_interval(1.5, false),
            INPUT_TICK_INTERVAL_BBR_PACED
        );
        assert_eq!(bbr_analog_deadzone(1.5, false), ANALOG_MICRO_DEADZONE_PACED);
        // Micro movement of 350 is suppressed while paced, allowed when clean.
        assert!(analog_changed(1000, 1350, ANALOG_MICRO_DEADZONE));
        assert!(!analog_changed(1000, 1350, ANALOG_MICRO_DEADZONE_PACED));

        // Severe uplink inflation (> 1.8): throttled ~45 Hz (22 ms) & deadzone 512.
        assert_eq!(
            bbr_input_tick_interval(2.2, false),
            INPUT_TICK_INTERVAL_BBR_THROTTLED
        );
        assert_eq!(
            bbr_input_tick_interval(2.2, true),
            INPUT_TICK_INTERVAL_BBR_THROTTLED
        );
        assert_eq!(bbr_analog_deadzone(2.2, false), ANALOG_MICRO_DEADZONE_PACED);

        // Returning to clean ratio immediately restores normal tick rate & deadzone.
        assert_eq!(
            bbr_input_tick_interval(1.1, false),
            INPUT_TICK_INTERVAL_NORMAL
        );
        assert_eq!(bbr_analog_deadzone(1.1, false), ANALOG_MICRO_DEADZONE);
    }

    #[test]
    fn bbr_pacing_hysteresis_prevents_flapping_around_1_3_and_1_8() {
        let mut ctrl = BbrPacingController::new();
        assert_eq!(ctrl.tier(), InputPacingTier::Clean);

        // Fast step-down into Paced as soon as rtt_ratio crosses 1.3.
        assert_eq!(ctrl.update(1.35, false), InputPacingTier::Paced);
        // Oscillating around 1.25..1.35 must NOT flap back to Clean (120 Hz).
        for ratio in [1.25, 1.32, 1.22, 1.31, 1.28, 1.34] {
            assert_eq!(ctrl.update(ratio, false), InputPacingTier::Paced);
        }

        // Fast step-down into Throttled (~45 Hz) when crossing 1.8.
        assert_eq!(ctrl.update(1.85, false), InputPacingTier::Throttled);
        // Oscillating around 1.65..1.85 must NOT flap back to Paced.
        for ratio in [1.75, 1.68, 1.82, 1.70, 1.79] {
            assert_eq!(ctrl.update(ratio, false), InputPacingTier::Throttled);
        }

        // 3 consecutive updates <= 1.6 step up smoothly Throttled -> Paced (NOT directly to Clean!).
        assert_eq!(ctrl.update(1.50, false), InputPacingTier::Throttled); // 1/3
        assert_eq!(ctrl.update(1.10, false), InputPacingTier::Throttled); // 2/3
        assert_eq!(ctrl.update(1.10, false), InputPacingTier::Paced); // 3/3 -> Paced first!

        // 3 more consecutive updates <= 1.2 step up smoothly Paced -> Clean (120 Hz).
        assert_eq!(ctrl.update(1.15, false), InputPacingTier::Paced); // 1/3
        assert_eq!(ctrl.update(1.12, false), InputPacingTier::Paced); // 2/3
        assert_eq!(ctrl.update(1.10, false), InputPacingTier::Clean); // 3/3 -> Clean!
    }

    #[test]
    fn discrete_button_events_bypass_analog_coalescing_when_throttled() {
        let mut state = PendingInputState::default();
        state.pacing.update(2.0, false); // Throttled (~45 Hz)
        assert_eq!(state.pacing.tier(), InputPacingTier::Throttled);

        // Queue both a continuous analog update and a discrete key press.
        state.enqueue(ControllerOnlyPayload::Gamepad {
            buttons: 0,
            left_trigger: 0,
            right_trigger: 0,
            left_stick_x: 12_000,
            left_stick_y: -8_000,
            right_stick_x: 0,
            right_stick_y: 0,
        });
        state.enqueue(ControllerOnlyPayload::Key {
            vk: 0x41,
            down: true,
            modifiers: moonlight_core::ModifierFlags::empty(),
        });

        // When min_tick has NOT elapsed (allow_continuous = false):
        // ONLY the discrete button event is emitted; analog stays coalesced.
        let mut batch = Vec::new();
        state.take_batch(&mut batch, false);
        assert_eq!(batch.len(), 1);
        assert!(matches!(batch[0], ControllerOnlyPayload::Key { .. }));
        assert!(state.latest_gamepad.is_some());

        // When min_tick elapses (allow_continuous = true), coalesced analog emits cleanly.
        state.take_batch(&mut batch, true);
        assert_eq!(batch.len(), 1);
        assert!(matches!(batch[0], ControllerOnlyPayload::Gamepad { .. }));
        assert!(state.latest_gamepad.is_none());
    }

    #[test]
    fn button_press_stays_instant_during_recovering_throttle() {
        let server = UdpSocket::bind("127.0.0.1:0").expect("bind loopback");
        server
            .set_read_timeout(Some(Duration::from_millis(200)))
            .expect("set read timeout");
        let addr = server.local_addr().unwrap();

        let session = ControllerOnlySession::connect(addr, "instant-btn-secret-2026", 0xBEEF_0001)
            .expect("connect session");
        // Drain initial heartbeat.
        let mut buf = [0u8; 2048];
        let _ = server.recv_from(&mut buf);

        // Force degraded + Throttled (~45 Hz) mode.
        session.set_degraded(true);
        session.set_rtt_ratio(2.5);
        assert_eq!(session.stats().current_tick_hz, 45);

        // Send a button press and measure delivery latency — must NOT block behind tick sleep.
        let t0 = Instant::now();
        assert!(session.enqueue(ControllerOnlyPayload::Key {
            vk: 0x20,
            down: true,
            modifiers: moonlight_core::ModifierFlags::empty(),
        }));
        let (n, _) = server
            .recv_from(&mut buf)
            .expect("button packet must arrive promptly");
        let elapsed = t0.elapsed();
        assert!(n > 0);
        assert!(
            elapsed < Duration::from_millis(50),
            "discrete button took {elapsed:?} while throttled"
        );
    }
}
