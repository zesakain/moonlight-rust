//! Low-latency playback policy shared by platform renderers.
//!
//! A decoder backlog is not a network jitter buffer: dependent encoded frames
//! must not be discarded individually. The caller should request a decoder
//! refresh when the queue exceeds this limit, letting the depacketizer discard
//! obsolete dependencies and resume at a keyframe.

/// Official user-selectable FPS profiles (including cinema 24 FPS).
pub const SUPPORTED_FPS_PROFILES: [u32; 5] = [24, 30, 60, 90, 120];

/// Returns `true` if `fps` is one of the official Moonlight Rust FPS profiles.
pub fn is_supported_fps_profile(fps: u32) -> bool {
    SUPPORTED_FPS_PROFILES.contains(&fps)
}

/// Nominal inter-frame interval in microseconds (`~41_666 us` at 24 FPS, `~16_666 us` at 60 FPS).
/// Returns `0` for `fps == 0`.
pub fn frame_interval_us(fps: u32) -> u64 {
    if fps == 0 {
        return 0;
    }
    1_000_000 / u64::from(fps)
}

/// Maximum pending encoded frames before requesting recovery on a dependent
/// picture. Allow a small burst, targeting roughly 150 ms of queued video.
/// Zero/invalid rates disable early recovery until negotiation succeeds.
pub fn video_queue_limit(fps: u32) -> u32 {
    if fps == 0 {
        return 0;
    }
    (fps.saturating_mul(150) / 1000).max(3)
}

/// Decoder refresh is expensive on constrained links. Only intervene for a
/// sustained backlog, and leave enough time for the host to deliver a keyframe.
pub fn video_queue_recovery_due(
    fps: u32,
    pending: u32,
    overload_ms: u64,
    since_refresh_ms: u64,
) -> bool {
    let limit = video_queue_limit(fps);
    limit != 0 && pending > limit && overload_ms >= 250 && since_refresh_ms >= 2_000
}

/// Measured cooldown for IDR/PLI keyframe requests so a dying network is never
/// flooded with an IDR storm. Normal/LAN paths recover faster (1s), while
/// degraded links enforce a 2.5s cooldown so the previous keyframe can arrive.
pub fn idr_cooldown_ready(since_last_idr_ms: u64, degraded: bool) -> bool {
    let min_interval = if degraded { 2_500 } else { 1_000 };
    since_last_idr_ms >= min_interval
}

/// Bitrate ceiling (kbps) below which 1080p unstable-link protections activate.
/// Streams at or above 10 Mbps (e.g., LAN / high-bandwidth) are strictly isolated.
pub const LOW_BW_1080P_THRESHOLD_KBPS: u32 = 10_000;

/// Bitrate ceiling (kbps) for dedicated <5 Mbps 1080p & 720p optimizations.
pub const SUB_5M_THRESHOLD_KBPS: u32 = 5_000;

/// Bitrate threshold (kbps) below which persistent 1080p congestion recommends
/// stepping down temporarily to 720p on reconnect (advisory only; never forces user preset).
pub const DOWNSCALE_720P_THRESHOLD_KBPS: u32 = 5_000;

/// Exact 1080p match so 1440p, 4K, and Native presets are NEVER touched.
pub fn is_exact_1080p(width: u32, height: u32) -> bool {
    width == 1920 && height == 1080
}

/// Exact 720p match so 360p, 480p, 1440p, 4K, and Native presets are NEVER touched.
pub fn is_exact_720p(width: u32, height: u32) -> bool {
    width == 1280 && height == 720
}

/// Strict isolation guard for <5 Mbps 1080p (1920x1080) or 720p (1280x720) streams.
/// Returns `false` for all other resolutions (360p, 480p, 1440p, 4K, Native) and for >=5 Mbps.
pub fn is_sub_5m_1080p_or_720p(width: u32, height: u32, bitrate_kbps: u32) -> bool {
    (is_exact_1080p(width, height) || is_exact_720p(width, height))
        && bitrate_kbps > SURVIVAL_THRESHOLD_KBPS
        && bitrate_kbps < SUB_5M_THRESHOLD_KBPS
}

/// Strict high-bandwidth isolation guard for exact 1080p low-bandwidth (<10 Mbps) unstable links.
/// Returns `true` ONLY when resolution is exactly 1920x1080, bitrate is strictly below 10 Mbps,
/// and the network exhibits real instability (`poor`, high jitter >=25ms, or RTT >=100ms).
pub fn is_1080p_low_bw_unstable(
    width: u32,
    height: u32,
    bitrate_kbps: u32,
    rtt_ms: Option<u32>,
    jitter_ms: Option<u32>,
    poor: bool,
) -> bool {
    if !is_exact_1080p(width, height)
        || bitrate_kbps == 0
        || bitrate_kbps >= LOW_BW_1080P_THRESHOLD_KBPS
    {
        return false;
    }
    poor || jitter_ms.is_some_and(|j| j >= 25) || rtt_ms.is_some_and(|r| r >= 100)
}

/// Recommended UDP packet size respecting strict preset isolation:
/// - LAN (>30 Mbps or any LAN): 1392B (untouched!)
/// - 720p <200 Kbps Survival Mode: 512B
/// - WAN 1080p/720p <5 Mbps: 768B (reduces fragmented I-frame loss)
/// - All other WAN presets (360p, 480p, 1440p, 4K, Native, >=5 Mbps): 1024B (untouched!)
pub fn recommended_packet_size(
    width: u32,
    height: u32,
    bitrate_kbps: u32,
    is_lan: bool,
    survival_720p: bool,
) -> u32 {
    if survival_720p && is_exact_720p(width, height) {
        return 512;
    }
    if is_lan {
        return 1392;
    }
    if is_sub_5m_1080p_or_720p(width, height, bitrate_kbps) {
        return 768;
    }
    1024
}

/// Stream-aware queue limit:
/// - Exact 1080p or 720p at <5 Mbps (unstable): tight `3` frames (zero backlog)
/// - Exact 1080p at 5–10 Mbps (unstable): ~80 ms (`2..=4` frames)
/// - All other presets (360p, 480p, 1440p, 4K, Native, or >=10 Mbps LAN): identical to [`video_queue_limit`].
pub fn video_queue_limit_for_stream(
    fps: u32,
    width: u32,
    height: u32,
    bitrate_kbps: u32,
    unstable: bool,
) -> u32 {
    if !unstable || bitrate_kbps == 0 {
        return video_queue_limit(fps);
    }
    if is_sub_5m_1080p_or_720p(width, height, bitrate_kbps) {
        return if fps == 0 { 0 } else { 3 };
    }
    if !is_exact_1080p(width, height) || bitrate_kbps >= LOW_BW_1080P_THRESHOLD_KBPS {
        return video_queue_limit(fps);
    }
    if fps == 0 {
        return 0;
    }
    (fps.saturating_mul(80) / 1000).clamp(2, 4)
}

/// Stream-aware queue recovery policy:
/// - Exact 1080p <5 Mbps (unstable): `overload_ms >= 100` + `3.5s` IDR cooldown
/// - Exact 720p <5 Mbps (unstable): `overload_ms >= 100` + `3.0s` IDR cooldown
/// - Exact 1080p 5–10 Mbps (unstable): `overload_ms >= 120` + `3.0s` IDR cooldown
/// - All other presets (360p, 480p, 1440p, 4K, Native, or >=10 Mbps LAN): identical to [`video_queue_recovery_due`].
#[allow(clippy::too_many_arguments)]
pub fn video_queue_recovery_due_for_stream(
    fps: u32,
    pending: u32,
    overload_ms: u64,
    since_refresh_ms: u64,
    width: u32,
    height: u32,
    bitrate_kbps: u32,
    unstable: bool,
) -> bool {
    if !unstable || bitrate_kbps == 0 {
        return video_queue_recovery_due(fps, pending, overload_ms, since_refresh_ms);
    }
    if is_sub_5m_1080p_or_720p(width, height, bitrate_kbps) {
        let limit = video_queue_limit_for_stream(fps, width, height, bitrate_kbps, true);
        let min_cooldown = if is_exact_1080p(width, height) {
            3_500
        } else {
            3_000
        };
        return limit != 0
            && pending > limit
            && overload_ms >= 100
            && since_refresh_ms >= min_cooldown;
    }
    let low_bw_1080p = is_exact_1080p(width, height) && bitrate_kbps < LOW_BW_1080P_THRESHOLD_KBPS;
    if !low_bw_1080p {
        return video_queue_recovery_due(fps, pending, overload_ms, since_refresh_ms);
    }
    let limit = video_queue_limit_for_stream(fps, width, height, bitrate_kbps, true);
    limit != 0 && pending > limit && overload_ms >= 120 && since_refresh_ms >= 3_000
}

/// Stream-aware IDR cooldown:
/// - Exact 1080p <5 Mbps (degraded): `3.5s`
/// - Exact 720p <5 Mbps or Exact 1080p 5–10 Mbps (degraded): `3.0s`
/// - All other presets (360p, 480p, 1440p, 4K, Native, or >=10 Mbps LAN): identical to [`idr_cooldown_ready`].
pub fn idr_cooldown_ready_for_stream(
    since_last_idr_ms: u64,
    degraded: bool,
    width: u32,
    height: u32,
    bitrate_kbps: u32,
) -> bool {
    if !degraded || bitrate_kbps == 0 {
        return idr_cooldown_ready(since_last_idr_ms, degraded);
    }
    if is_exact_1080p(width, height) && bitrate_kbps < SUB_5M_THRESHOLD_KBPS {
        return since_last_idr_ms >= 3_500;
    }
    if (is_exact_720p(width, height) && bitrate_kbps < SUB_5M_THRESHOLD_KBPS)
        || (is_exact_1080p(width, height) && bitrate_kbps < LOW_BW_1080P_THRESHOLD_KBPS)
    {
        return since_last_idr_ms >= 3_000;
    }
    idr_cooldown_ready(since_last_idr_ms, degraded)
}

/// Adaptive profile hint produced ONLY for unstable exact 1080p <10 Mbps links.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LowBw1080pHint {
    /// Burst-trimmed next-session bitrate (kbps), or `0` if unchanged.
    pub next_bitrate_kbps: u32,
    /// Graceful FPS step-down (e.g. `30` when configured `>30`), or `0` if unchanged.
    pub target_fps: u32,
    /// Advisory flag when 1080p is persistently stalled below 5 Mbps.
    pub suggest_720p_downscale: bool,
}

/// Evaluates burst-cutting bitrate and graceful FPS step-down (60 -> 30 fps) for
/// exact 1080p (1920x1080) <10 Mbps unstable streams.
///
/// Strictly returns `None` for any high-bandwidth (>=10 Mbps) or non-1080p preset
/// (360p, 480p, 720p, 1440p, 4K, Native).
#[allow(clippy::too_many_arguments)]
pub fn evaluate_1080p_low_bw_hint(
    width: u32,
    height: u32,
    configured_fps: u32,
    active_kbps: u32,
    rtt_ms: Option<u32>,
    jitter_ms: Option<u32>,
    poor: bool,
    bad_windows: u32,
    good_windows: u32,
) -> Option<LowBw1080pHint> {
    if !is_exact_1080p(width, height)
        || active_kbps == 0
        || active_kbps >= LOW_BW_1080P_THRESHOLD_KBPS
    {
        return None;
    }

    // Recovery hysteresis: after 10 consecutive healthy windows, restore configured FPS & 1080p.
    if good_windows >= 10 && !poor && jitter_ms.is_none_or(|j| j < 20) {
        return Some(LowBw1080pHint {
            next_bitrate_kbps: 0,
            target_fps: configured_fps,
            suggest_720p_downscale: false,
        });
    }

    let unstable = is_1080p_low_bw_unstable(width, height, active_kbps, rtt_ms, jitter_ms, poor);
    if !unstable || bad_windows < 2 {
        return None;
    }

    // Cut bitrate bursts aggressively (-45%) while preserving a liveable floor.
    let floor = if active_kbps > 2_500 { 1_500 } else { 750 };
    let next_bitrate = (active_kbps * 55 / 100).max(floor).min(active_kbps);
    // Step down FPS from 60+ -> 30 so bits-per-frame double and 1080p I-frames shrink.
    let target_fps = if configured_fps > 30 { 30 } else { 0 };
    // Below 5 Mbps with 3+ sustained bad windows, advise temporary 720p on next connect.
    let suggest_720p = active_kbps < DOWNSCALE_720P_THRESHOLD_KBPS && bad_windows >= 3;

    Some(LowBw1080pHint {
        next_bitrate_kbps: if next_bitrate < active_kbps {
            next_bitrate
        } else {
            0
        },
        target_fps,
        suggest_720p_downscale: suggest_720p,
    })
}

/// Bitrate ceiling (kbps) for automatic Ultra-Low-Bandwidth Survival Mode.
/// Any stream above 250 kbps (unless manually opted in) is strictly isolated.
pub const SURVIVAL_THRESHOLD_KBPS: u32 = 250;

/// Absolute minimum bitrate floor (kbps) unlocked ONLY in Survival Mode.
pub const SURVIVAL_MIN_BITRATE_KBPS: u32 = 80;

/// Default target bitrate (kbps) when entering 720p Survival Mode.
pub const SURVIVAL_DEFAULT_BITRATE_KBPS: u32 = 150;

/// Strict IDR cooldown (ms) in Survival Mode so a single 720p I-frame burst
/// does not saturate a <200 kbps pipe for multiple seconds.
pub const SURVIVAL_IDR_COOLDOWN_MS: u64 = 6_000;

/// Tight maximum queue limit in Survival Mode (zero backlog tolerance).
pub const SURVIVAL_QUEUE_LIMIT: u32 = 2;

/// Strict isolation guard for Ultra-Low-Bandwidth Survival Mode (<200-250 kbps).
/// Always returns `false` for normal/LAN (>10 Mbps) and 1080p <10 Mbps streams
/// unless `manual_survival` is explicitly enabled.
pub fn is_survival_mode_active(bitrate_kbps: u32, manual_survival: bool) -> bool {
    manual_survival || (bitrate_kbps > 0 && bitrate_kbps <= SURVIVAL_THRESHOLD_KBPS)
}

/// Strict IDR cooldown check for Survival Mode (6.0s minimum between requests).
pub fn survival_idr_cooldown_ready(since_last_idr_ms: u64) -> bool {
    since_last_idr_ms >= SURVIVAL_IDR_COOLDOWN_MS
}

/// Runtime survival plan for 720p <200 kbps extreme degradation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SurvivalPlan {
    /// Target bitrate in kbps (80..=250, unlocked below the normal 500 kbps floor).
    pub next_bitrate_kbps: u32,
    /// Collapsed FPS cadence (5, 10, or 15 fps) so each frame gets adequate bits.
    pub target_fps: u32,
    /// Minimum ms between rendered frames on the client (`latest-frame-wins` pacing).
    pub min_render_interval_ms: u32,
    /// Mute/pause client audio so Opus stereo doesn't consume 35-50% of a <200 kbps pipe.
    pub pause_client_audio: bool,
    /// Compact UDP payload size (512B) to reduce fragmentation & FEC overhead.
    pub packet_size_bytes: u32,
    /// Strict IDR cooldown (ms) to prevent I-frame storms.
    pub idr_cooldown_ms: u64,
}

/// Evaluates Ultra-Low-Bandwidth Survival Mode (<200-250 kbps).
///
/// Strictly returns `None` for any healthy/LAN (>10 Mbps) or 1080p <10 Mbps stream
/// (`active_kbps > 500` and `!manual_survival`).
pub fn evaluate_survival_plan(
    active_kbps: u32,
    rtt_ms: Option<u32>,
    jitter_ms: Option<u32>,
    poor: bool,
    bad_windows: u32,
    good_windows: u32,
    manual_survival: bool,
) -> Option<SurvivalPlan> {
    let already_in_survival = is_survival_mode_active(active_kbps, manual_survival);
    let collapsed_below_500 = active_kbps > 0 && active_kbps <= 500 && poor && bad_windows >= 3;
    if !already_in_survival && !collapsed_below_500 {
        return None;
    }

    let severe_jitter = rtt_ms.is_some_and(|r| r >= 400) || jitter_ms.is_some_and(|j| j >= 80);

    let next_bitrate = if manual_survival && active_kbps > SURVIVAL_THRESHOLD_KBPS {
        SURVIVAL_DEFAULT_BITRATE_KBPS
    } else if collapsed_below_500 && active_kbps > SURVIVAL_THRESHOLD_KBPS {
        if severe_jitter {
            120
        } else {
            SURVIVAL_DEFAULT_BITRATE_KBPS
        }
    } else if (poor || severe_jitter) && bad_windows >= 2 {
        (active_kbps * 70 / 100).clamp(SURVIVAL_MIN_BITRATE_KBPS, SURVIVAL_THRESHOLD_KBPS)
    } else if !manual_survival && !poor && good_windows >= 10 {
        // Conservative hysteresis recovery (+30%) once stable for 10 consecutive windows.
        (active_kbps * 130 / 100).clamp(SURVIVAL_MIN_BITRATE_KBPS, 500)
    } else {
        active_kbps.clamp(SURVIVAL_MIN_BITRATE_KBPS, SURVIVAL_THRESHOLD_KBPS)
    };

    let target_fps = if next_bitrate <= 100 {
        5
    } else if next_bitrate <= 150 {
        10
    } else {
        15
    };

    Some(SurvivalPlan {
        next_bitrate_kbps: next_bitrate,
        target_fps,
        min_render_interval_ms: 1_000 / target_fps,
        pause_client_audio: next_bitrate <= SURVIVAL_THRESHOLD_KBPS,
        packet_size_bytes: 512,
        idr_cooldown_ms: SURVIVAL_IDR_COOLDOWN_MS,
    })
}

/// Session-local congestion observer. The compatibility protocol negotiates a
/// fixed bitrate, so recommendations apply to the NEXT connection only.
/// Observe every three seconds while connected. A stable high WAN RTT alone is
/// not congestion; look for loss or sustained inflation relative to this path.
#[derive(Debug, Default, Clone, Copy)]
pub struct CongestionObserver {
    baseline_rtt_ms: u32,
    bad_windows: u32,
    good_windows: u32,
    recommendation: u32,
}

impl CongestionObserver {
    /// Compact snapshot for a platform adapter; no native handles or allocation.
    pub fn from_snapshot(values: [i32; 4]) -> Self {
        Self {
            baseline_rtt_ms: values[0].clamp(0, 60_000) as u32,
            bad_windows: values[1].clamp(0, 3) as u32,
            good_windows: values[2].clamp(0, 10) as u32,
            recommendation: values[3].clamp(0, 150_000) as u32,
        }
    }

    pub fn snapshot(self) -> [i32; 4] {
        [
            self.baseline_rtt_ms as i32,
            self.bad_windows as i32,
            self.good_windows as i32,
            self.recommendation as i32,
        ]
    }

    /// Returns a changed recommendation, bounded by the user's configured cap.
    /// Do not repeatedly reduce a fixed active stream: a new connection must
    /// actually test the lower rate before reducing it again.
    pub fn observe(
        &mut self,
        active_kbps: u32,
        ceiling_kbps: u32,
        rtt_ms: Option<u32>,
        poor: bool,
    ) -> Option<u32> {
        let ceiling = ceiling_kbps.clamp(500, 150_000);
        let active = active_kbps.clamp(500, ceiling);
        let rtt = rtt_ms.filter(|&rtt| (1..=60_000).contains(&rtt));
        if let Some(rtt) = rtt
            && (self.baseline_rtt_ms == 0 || rtt < self.baseline_rtt_ms)
        {
            self.baseline_rtt_ms = rtt;
        }
        let inflated =
            rtt.is_some_and(|rtt| rtt > self.baseline_rtt_ms + 30.max(self.baseline_rtt_ms / 2));
        // Extreme degradation guard: only active under severe high RTT + loss or >= 500ms RTT.
        // Normal / LAN high-bandwidth links never enter this branch.
        let extreme = (poor && rtt.is_some_and(|r| r >= 300)) || rtt.is_some_and(|r| r >= 500);
        if poor || inflated || extreme {
            self.bad_windows = (self.bad_windows + 1).min(3);
            self.good_windows = 0;
        } else if rtt.is_some() {
            self.bad_windows = 0;
            self.good_windows = (self.good_windows + 1).min(10);
        } else {
            // Missing telemetry is not evidence of healthy bandwidth.
            self.bad_windows = 0;
            self.good_windows = 0;
        }

        let severe_high_bitrate = active > 30_000 && (poor || rtt.is_some_and(|r| r >= 150));
        let candidate = if extreme && self.bad_windows >= 2 {
            // Emergency fast step-down: keep video alive rather than freezing.
            let floor = if active > 1_000 { 750 } else { 500 };
            (active * 40 / 100).max(floor)
        } else if self.bad_windows >= 3 {
            if severe_high_bitrate {
                (active / 2).max(15_000)
            } else {
                (active * 70 / 100).max(500)
            }
        } else if self.good_windows >= 10
            && active < ceiling
            && (self.recommendation == 0 || self.recommendation >= active)
        {
            // Hysteresis passed (10 healthy windows): recover faster when far below a
            // high-bandwidth ceiling, otherwise step up conservatively by 10%.
            let step = if ceiling > 10_000 && active.saturating_mul(2) <= ceiling {
                (active / 5).max(500)
            } else {
                (active / 10).max(250)
            };
            (active + step).min(ceiling)
        } else {
            return None;
        };
        let previous = if self.recommendation == 0 {
            active
        } else {
            self.recommendation
        };
        if candidate == previous {
            return None;
        }
        self.recommendation = candidate;
        Some(candidate)
    }
}

// ---------------------------------------------------------------------------
// BBR-inspired Congestion Estimator (Client-side only)
// Inspired by Google's BBR congestion control algorithm (Cardwell et al.)
// ---------------------------------------------------------------------------

/// Sliding window (ms) for tracking minimum round-trip propagation time (`RTprop`).
pub const RTPROP_WINDOW_MS: u64 = 10_000;

/// Number of recent throughput samples retained in the windowed `BtlBw` max filter.
pub const BTLBW_WINDOW_SAMPLES: usize = 10;

/// Number of recent RTT samples retained in the windowed `RTprop` min filter (zero allocation).
const RTPROP_WINDOW_SLOTS: usize = 16;

/// Queuing inflation ratio (`current_rtt / RTprop`) at or below which the path is clean.
pub const BBR_RTT_RATIO_CLEAN: f32 = 1.3;

/// Lower hysteresis margin required before clearing `RECOVERING` / stepping back to clean.
pub const BBR_RTT_RATIO_CLEAN_RECOVER: f32 = 1.2;

/// Queuing inflation ratio above which the path is suspected of bufferbloat.
pub const BBR_RTT_RATIO_ELEVATED: f32 = 1.6;

/// Consecutive elevated windows accompanied by real loss or video queue backlog
/// required before confirming `RECOVERING` (prevents input-induced false positives).
pub const BBR_CONFIRM_WINDOWS: u32 = 2;

/// Consecutive healthy windows (`rtt_ratio <= 1.2`, zero loss/backlog) required
/// before clearing `RECOVERING` (asymmetric recovery hysteresis).
pub const BBR_RECOVERY_HEALTHY_WINDOWS: u32 = 3;

/// Minimum delivered throughput (kbps) considered active load for `BtlBw` updates
/// so idle/static frames never overwrite or depress the estimated bottleneck rate.
pub const BTLBW_MIN_ACTIVE_KBPS: u32 = 250;

/// Client-side BBR-inspired `RTprop` + `BtlBw` estimator.
///
/// Inspired by Google's BBR congestion control algorithm (Cardwell et al.).
/// Does not modify Sunshine/Apollo's UDP or RTSP wire protocol.
/// Uses fixed-size arrays (zero heap allocation in hot paths).
#[derive(Debug, Clone, Copy)]
pub struct BbrEstimator {
    rtt_samples: [(u64, u32); RTPROP_WINDOW_SLOTS],
    rtt_head: usize,
    rtt_len: usize,
    rtprop_ms: u32,
    current_rtt_ms: u32,
    bw_samples: [u32; BTLBW_WINDOW_SAMPLES],
    bw_head: usize,
    bw_len: usize,
    btlbw_kbps: u32,
    confirmed_bad_windows: u32,
    healthy_recovery_windows: u32,
    recovering_confirmed: bool,
}

impl Default for BbrEstimator {
    fn default() -> Self {
        Self::new()
    }
}

impl BbrEstimator {
    pub const fn new() -> Self {
        Self {
            rtt_samples: [(0, 0); RTPROP_WINDOW_SLOTS],
            rtt_head: 0,
            rtt_len: 0,
            rtprop_ms: 0,
            current_rtt_ms: 0,
            bw_samples: [0; BTLBW_WINDOW_SAMPLES],
            bw_head: 0,
            bw_len: 0,
            btlbw_kbps: 0,
            confirmed_bad_windows: 0,
            healthy_recovery_windows: 0,
            recovering_confirmed: false,
        }
    }

    /// Resets `RTprop`, `BtlBw`, and recovery confirmation state immediately on
    /// endpoint change (e.g., LAN ↔ Tailscale switch or reconnect) so stale
    /// baseline RTT never skews `rtt_ratio`.
    pub fn on_endpoint_changed(&mut self) {
        *self = Self::new();
    }

    /// Feeds one observation window into the estimator.
    ///
    /// Returns `true` ONLY when real bufferbloat/congestion is confirmed:
    /// `rtt_ratio > BBR_RTT_RATIO_ELEVATED` sustained for `>= BBR_CONFIRM_WINDOWS`
    /// consecutive windows **accompanied by** real packet loss (`has_loss`) or
    /// sustained video queue backlog (`has_backlog`).
    ///
    /// Brief RTT spikes caused by dense virtual-controller input without loss or
    /// backlog will raise [`Self::rtt_ratio`] (allowing adaptive input pacing)
    /// without triggering a false `RECOVERING` transition.
    pub fn observe(
        &mut self,
        now_ms: u64,
        rtt_ms: Option<u32>,
        received_kbps: Option<u32>,
        has_loss: bool,
        has_backlog: bool,
    ) -> bool {
        if let Some(rtt) = rtt_ms.filter(|&r| (1..=60_000).contains(&r)) {
            self.current_rtt_ms = rtt;
            self.push_rtt_sample(now_ms, rtt);
            self.recompute_rtprop(now_ms);
        }

        // Only fold delivered throughput into BtlBw during active load with no backlog.
        // Prevents idle/static frames (very low kbps) from polluting the max-BW window.
        if !has_backlog && let Some(bw) = received_kbps.filter(|&b| self.is_active_bw_sample(b)) {
            self.bw_samples[self.bw_head] = bw;
            self.bw_head = (self.bw_head + 1) % BTLBW_WINDOW_SAMPLES;
            if self.bw_len < BTLBW_WINDOW_SAMPLES {
                self.bw_len += 1;
            }
            let mut max_bw = 0u32;
            for &sample in &self.bw_samples[..self.bw_len] {
                if sample > max_bw {
                    max_bw = sample;
                }
            }
            self.btlbw_kbps = max_bw;
        }

        let ratio = self.rtt_ratio();
        let inflated = ratio > BBR_RTT_RATIO_ELEVATED;
        let corroborated = has_loss || has_backlog;

        if inflated && corroborated {
            self.healthy_recovery_windows = 0;
            self.confirmed_bad_windows = self.confirmed_bad_windows.saturating_add(1).min(10);
            if self.confirmed_bad_windows >= BBR_CONFIRM_WINDOWS {
                self.recovering_confirmed = true;
            }
        } else if ratio <= BBR_RTT_RATIO_CLEAN_RECOVER && !corroborated {
            self.confirmed_bad_windows = 0;
            if self.recovering_confirmed {
                self.healthy_recovery_windows =
                    self.healthy_recovery_windows.saturating_add(1).min(10);
                if self.healthy_recovery_windows >= BBR_RECOVERY_HEALTHY_WINDOWS {
                    self.recovering_confirmed = false;
                    self.healthy_recovery_windows = 0;
                }
            } else {
                self.healthy_recovery_windows = 0;
            }
        } else {
            // Transient RTT spike without loss/backlog (or loss with clean RTT):
            // do not escalate to RECOVERING; reset recovery streak and gently decay bad counter.
            self.healthy_recovery_windows = 0;
            if !self.recovering_confirmed {
                self.confirmed_bad_windows = self.confirmed_bad_windows.saturating_sub(1);
            }
        }

        self.recovering_confirmed
    }

    #[inline]
    fn is_active_bw_sample(&self, bw_kbps: u32) -> bool {
        if bw_kbps < BTLBW_MIN_ACTIVE_KBPS {
            return false;
        }
        // Ignore static/idle trickle below 25% of an established active estimate.
        if self.btlbw_kbps > 0 && bw_kbps < self.btlbw_kbps / 4 {
            return false;
        }
        true
    }

    fn push_rtt_sample(&mut self, now_ms: u64, rtt_ms: u32) {
        self.rtt_samples[self.rtt_head] = (now_ms, rtt_ms);
        self.rtt_head = (self.rtt_head + 1) % RTPROP_WINDOW_SLOTS;
        if self.rtt_len < RTPROP_WINDOW_SLOTS {
            self.rtt_len += 1;
        }
    }

    fn recompute_rtprop(&mut self, now_ms: u64) {
        let mut min_rtt = u32::MAX;
        for &(ts, rtt) in &self.rtt_samples[..self.rtt_len] {
            if rtt > 0 && now_ms.saturating_sub(ts) <= RTPROP_WINDOW_MS && rtt < min_rtt {
                min_rtt = rtt;
            }
        }
        self.rtprop_ms = if min_rtt == u32::MAX {
            self.current_rtt_ms
        } else {
            min_rtt
        };
    }

    /// Baseline clean-path RTT (`RTprop`) in milliseconds over the 10-second window.
    pub fn rtprop_ms(&self) -> u32 {
        self.rtprop_ms
    }

    /// Latest valid RTT sample in milliseconds.
    pub fn current_rtt_ms(&self) -> u32 {
        self.current_rtt_ms
    }

    /// Windowed maximum delivered bandwidth (`BtlBw`) in kbps (0 if no samples yet).
    pub fn btlbw_kbps(&self) -> u32 {
        self.btlbw_kbps
    }

    /// Queuing inflation ratio: `current_rtt / RTprop`. Returns `1.0` until baseline exists.
    pub fn rtt_ratio(&self) -> f32 {
        if self.rtprop_ms == 0 || self.current_rtt_ms == 0 {
            return 1.0;
        }
        (self.current_rtt_ms as f32 / self.rtprop_ms as f32).max(1.0)
    }

    /// Returns `true` when the path is close to `RTprop` (`rtt_ratio <= 1.3`).
    pub fn is_clean(&self) -> bool {
        self.rtt_ratio() <= BBR_RTT_RATIO_CLEAN
    }

    /// Returns `true` only when elevated RTT is corroborated by loss or backlog.
    pub fn is_recovering_confirmed(&self) -> bool {
        self.recovering_confirmed
    }

    pub fn confirmed_bad_windows(&self) -> u32 {
        self.confirmed_bad_windows
    }

    pub fn healthy_recovery_windows(&self) -> u32 {
        self.healthy_recovery_windows
    }

    /// Aggressive early stabilization hint: returns `true` on the first sign of
    /// RTT inflation (`rtt_ratio > 1.3`), packet loss, or video queue backlog so
    /// input pacing can step down *before* the queue fills up.
    /// Does NOT trigger false `RECOVERING` (see [`Self::is_recovering_confirmed`]).
    #[inline]
    pub fn should_stabilize_early(&self, has_loss: bool, has_backlog: bool) -> bool {
        has_loss || has_backlog || self.rtt_ratio() > BBR_RTT_RATIO_CLEAN
    }

    /// Returns the `rtt_ratio` to feed into `ControllerOnlySession::set_rtt_ratio()`.
    /// Steps up aggressively when loss or backlog is present so uplink bursts
    /// are trimmed immediately before bufferbloat peaks.
    #[inline]
    pub fn recommended_input_rtt_ratio(&self, has_loss: bool, has_backlog: bool) -> f32 {
        let base = self.rtt_ratio();
        if has_backlog {
            base.max(1.85)
        } else if has_loss {
            base.max(1.35)
        } else {
            base
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_budget_scales_with_negotiated_fps() {
        assert_eq!(video_queue_limit(30), 4);
        assert_eq!(video_queue_limit(60), 9);
        assert_eq!(video_queue_limit(120), 18);
    }

    #[test]
    fn invalid_rate_and_small_bursts() {
        assert_eq!(video_queue_limit(0), 0);
        assert_eq!(video_queue_limit(10), 3);
        assert!(video_queue_limit(u32::MAX) > 0);
    }

    #[test]
    fn burst_backlog_does_not_create_repeated_keyframe_requests() {
        assert!(!video_queue_recovery_due(30, 7, 10, 3_000));
        assert!(!video_queue_recovery_due(30, 7, 250, 500));
        assert!(video_queue_recovery_due(30, 7, 250, 2_000));
        assert!(!video_queue_recovery_due(30, 4, 500, 3_000));
        assert!(!video_queue_recovery_due(0, 100, 500, 3_000));
    }

    #[test]
    fn sustained_congestion_recommends_one_reduction_per_connection() {
        let mut observer = CongestionObserver::default();
        assert_eq!(observer.observe(5_000, 5_000, Some(35), false), None);
        assert_eq!(observer.observe(5_000, 5_000, Some(100), false), None);
        assert_eq!(observer.observe(5_000, 5_000, Some(105), false), None);
        assert_eq!(
            observer.observe(5_000, 5_000, Some(110), false),
            Some(3_500)
        );
        for _ in 0..20 {
            assert_eq!(observer.observe(5_000, 5_000, Some(110), true), None);
        }
        for _ in 0..20 {
            assert_eq!(observer.observe(5_000, 5_000, Some(35), false), None);
        }
    }

    #[test]
    fn stable_long_distance_path_and_recovery_are_not_over_throttled() {
        let mut observer = CongestionObserver::default();
        for _ in 0..9 {
            assert_eq!(observer.observe(2_000, 3_000, Some(140), false), None);
        }
        assert_eq!(
            observer.observe(2_000, 3_000, Some(140), false),
            Some(2_250)
        );
        let mut observer = CongestionObserver::from_snapshot(observer.snapshot());
        for _ in 0..2 {
            assert_eq!(observer.observe(2_000, 3_000, Some(140), true), None);
        }
        assert_eq!(observer.observe(2_000, 3_000, Some(140), true), Some(1_400));
    }

    #[test]
    fn burst_loss_missing_telemetry_and_floor() {
        let mut observer = CongestionObserver::default();
        for _ in 0..20 {
            assert_eq!(observer.observe(750, 3_000, None, false), None);
        }
        assert_eq!(observer.observe(750, 3_000, None, true), None);
        assert_eq!(observer.observe(750, 3_000, Some(50), false), None);
        for _ in 0..2 {
            assert_eq!(observer.observe(750, 3_000, None, true), None);
        }
        assert_eq!(observer.observe(750, 3_000, None, true), Some(525));
        let mut floor = CongestionObserver::default();
        for _ in 0..4 {
            assert_eq!(floor.observe(500, 500, None, true), None);
        }
    }

    #[test]
    fn normal_high_bandwidth_lan_is_completely_untouched() {
        let mut observer = CongestionObserver::default();
        // 50 Mbps on healthy 4ms LAN: never triggers emergency drop or throttling.
        for _ in 0..30 {
            assert_eq!(observer.observe(50_000, 50_000, Some(4), false), None);
        }
        // Small normal burst within queue limit never triggers recovery.
        assert!(!video_queue_recovery_due(60, 4, 500, 5_000));
        // Normal LAN IDR cooldown stays fast (1s).
        assert!(!idr_cooldown_ready(999, false));
        assert!(idr_cooldown_ready(1_000, false));
    }

    #[test]
    fn extreme_degradation_emergency_drops_fast_with_hysteresis_and_idr_cooldown() {
        let mut observer = CongestionObserver::default();
        // Establish healthy baseline, then hit extreme RTT (450ms) + poor link.
        assert_eq!(observer.observe(20_000, 50_000, Some(20), false), None);
        // 1st extreme window: no reaction yet (ignores single spike).
        assert_eq!(observer.observe(20_000, 50_000, Some(450), true), None);
        // 2nd consecutive extreme window: emergency 40% step-down (20 Mbps -> 8 Mbps).
        assert_eq!(
            observer.observe(20_000, 50_000, Some(450), true),
            Some(8_000)
        );

        // Hysteresis: fluctuating good/bad windows must NOT flap bitrate back up.
        let mut next_conn = CongestionObserver::default();
        for _ in 0..5 {
            assert_eq!(next_conn.observe(8_000, 50_000, Some(25), false), None);
        }
        assert_eq!(next_conn.observe(8_000, 50_000, Some(200), true), None);
        for _ in 0..9 {
            assert_eq!(next_conn.observe(8_000, 50_000, Some(25), false), None);
        }
        // After 10 consecutive healthy windows, recovers smoothly (+20% toward high-bw ceiling).
        assert_eq!(
            next_conn.observe(8_000, 50_000, Some(25), false),
            Some(9_600)
        );

        // IDR storm cooldown on degraded link: blocks <2.5s, allows >=2.5s.
        assert!(!idr_cooldown_ready(1_500, true));
        assert!(!idr_cooldown_ready(2_499, true));
        assert!(idr_cooldown_ready(2_500, true));
    }

    #[test]
    fn low_bw_1080p_unstable_bounds_backlog_prevents_idr_storm_and_steps_down_gracefully() {
        // 1080p @ 6 Mbps with high jitter (40ms) -> unstable guard activates.
        assert!(is_1080p_low_bw_unstable(
            1920,
            1080,
            6_000,
            Some(85),
            Some(40),
            false
        ));

        // Queue limit tightens from 9 frames (60fps normal) to 4 frames so backlog never piles up.
        assert_eq!(video_queue_limit(60), 9);
        assert_eq!(video_queue_limit_for_stream(60, 1920, 1080, 6_000, true), 4);

        // Faster backlog detection (120ms vs 250ms) + strict 3.0s IDR storm cooldown.
        assert!(!video_queue_recovery_due_for_stream(
            60, 5, 119, 3_500, 1920, 1080, 6_000, true
        ));
        assert!(!video_queue_recovery_due_for_stream(
            60, 5, 150, 2_999, 1920, 1080, 6_000, true
        ));
        assert!(video_queue_recovery_due_for_stream(
            60, 5, 150, 3_000, 1920, 1080, 6_000, true
        ));
        assert!(!idr_cooldown_ready_for_stream(
            2_500, true, 1920, 1080, 6_000
        ));
        assert!(idr_cooldown_ready_for_stream(
            3_000, true, 1920, 1080, 6_000
        ));

        // 2 bad windows at 1080p 6 Mbps + jitter -> -45% burst cut (3.3 Mbps) + FPS step-down 60 -> 30.
        let hint =
            evaluate_1080p_low_bw_hint(1920, 1080, 60, 6_000, Some(120), Some(35), true, 2, 0)
                .expect("should produce 1080p <10Mbps hint");
        assert_eq!(hint.next_bitrate_kbps, 3_300);
        assert_eq!(hint.target_fps, 30);
        assert!(!hint.suggest_720p_downscale);

        // Persistent congestion below 5 Mbps (3 bad windows) -> recommends temporary 720p on reconnect.
        let severe =
            evaluate_1080p_low_bw_hint(1920, 1080, 60, 4_000, Some(180), Some(45), true, 3, 0)
                .expect("should produce <5Mbps 720p fallback hint");
        assert_eq!(severe.next_bitrate_kbps, 2_200);
        assert_eq!(severe.target_fps, 30);
        assert!(severe.suggest_720p_downscale);

        // Recovery hysteresis: 10 consecutive healthy windows restore 60 fps and clear 720p fallback.
        let recovered =
            evaluate_1080p_low_bw_hint(1920, 1080, 60, 4_000, Some(22), Some(4), false, 0, 10)
                .expect("should emit recovery hint after 10 good windows");
        assert_eq!(recovered.target_fps, 60);
        assert!(!recovered.suggest_720p_downscale);
    }

    #[test]
    fn high_bandwidth_1080p_lan_is_strictly_isolated_from_low_bw_optimizations() {
        // 1080p @ 10 Mbps (boundary) and 50 Mbps LAN must NEVER trigger low-bw 1080p overrides.
        for kbps in [10_000u32, 35_000, 80_000] {
            assert!(!is_1080p_low_bw_unstable(
                1920,
                1080,
                kbps,
                Some(200),
                Some(60),
                true
            ));
            assert_eq!(
                video_queue_limit_for_stream(60, 1920, 1080, kbps, true),
                video_queue_limit(60)
            );
            assert_eq!(
                video_queue_recovery_due_for_stream(60, 10, 200, 2_500, 1920, 1080, kbps, true),
                video_queue_recovery_due(60, 10, 200, 2_500)
            );
            assert_eq!(
                idr_cooldown_ready_for_stream(1_000, false, 1920, 1080, kbps),
                idr_cooldown_ready(1_000, false)
            );
            assert_eq!(
                evaluate_1080p_low_bw_hint(1920, 1080, 60, kbps, Some(150), Some(50), true, 3, 0),
                None
            );
        }

        // Stable 1080p <10 Mbps with low RTT/jitter also stays untouched.
        assert!(!is_1080p_low_bw_unstable(
            1920,
            1080,
            8_000,
            Some(18),
            Some(5),
            false
        ));
        assert_eq!(
            evaluate_1080p_low_bw_hint(1920, 1080, 60, 8_000, Some(18), Some(5), false, 0, 5),
            None
        );
    }

    #[test]
    fn survival_mode_720p_sub_200kbps_unlocks_floor_collapses_fps_pauses_audio_and_strict_idr() {
        // Automatic entry when 500 kbps floor is STILL congested for 3 bad windows.
        let entry = evaluate_survival_plan(500, Some(450), Some(90), true, 3, 0, false)
            .expect("must unlock survival mode below 500 kbps floor");
        assert_eq!(entry.next_bitrate_kbps, 120);
        assert_eq!(entry.target_fps, 10);
        assert_eq!(entry.min_render_interval_ms, 100);
        assert!(entry.pause_client_audio);
        assert_eq!(entry.packet_size_bytes, 512);
        assert_eq!(entry.idr_cooldown_ms, 6_000);

        // Further degradation at 120 kbps drops safely to 84 kbps (floor 80 kbps) & 5 FPS.
        let deep = evaluate_survival_plan(120, Some(500), Some(110), true, 2, 0, false)
            .expect("must step down below 120 kbps toward 80 kbps floor");
        assert_eq!(deep.next_bitrate_kbps, 84);
        assert_eq!(deep.target_fps, 5);
        assert_eq!(deep.min_render_interval_ms, 200);
        assert!(deep.pause_client_audio);

        // Floor never drops below 80 kbps.
        let floor = evaluate_survival_plan(90, Some(600), Some(120), true, 3, 0, false)
            .expect("must clamp cleanly at 80 kbps floor");
        assert_eq!(floor.next_bitrate_kbps, SURVIVAL_MIN_BITRATE_KBPS);

        // Strict 6.0s IDR cooldown blocks bursts <6s and allows >=6s.
        assert!(!survival_idr_cooldown_ready(3_000));
        assert!(!survival_idr_cooldown_ready(5_999));
        assert!(survival_idr_cooldown_ready(6_000));

        // Conservative recovery after 10 consecutive healthy windows (+30%).
        let recover = evaluate_survival_plan(150, Some(30), Some(5), false, 0, 10, false)
            .expect("must recover conservatively after 10 good windows");
        assert_eq!(recover.next_bitrate_kbps, 195);
        assert_eq!(recover.target_fps, 15);
    }

    #[test]
    fn survival_mode_is_completely_isolated_from_lan_and_1080p_streams() {
        for kbps in [1_500u32, 6_000, 10_000, 50_000] {
            assert!(!is_survival_mode_active(kbps, false));
            assert_eq!(
                evaluate_survival_plan(kbps, Some(500), Some(100), true, 3, 0, false),
                None
            );
        }
        // Manual survival opt-in activates cleanly even from a high configured bitrate.
        let manual = evaluate_survival_plan(15_000, Some(20), Some(2), false, 0, 0, true)
            .expect("manual survival must activate cleanly");
        assert_eq!(manual.next_bitrate_kbps, SURVIVAL_DEFAULT_BITRATE_KBPS);
        assert_eq!(manual.target_fps, 10);
        assert!(manual.pause_client_audio);
    }

    #[test]
    fn sub_5m_1080p_and_720p_optimizations_are_active_and_tuned() {
        // 1080p <5 Mbps: queue=3, fast 100ms overload, 3.5s IDR cooldown, 768B WAN / 1392B LAN.
        assert!(is_sub_5m_1080p_or_720p(1920, 1080, 3_000));
        assert_eq!(video_queue_limit_for_stream(60, 1920, 1080, 3_000, true), 3);
        assert!(!video_queue_recovery_due_for_stream(
            60, 4, 100, 3_499, 1920, 1080, 3_000, true
        ));
        assert!(video_queue_recovery_due_for_stream(
            60, 4, 100, 3_500, 1920, 1080, 3_000, true
        ));
        assert!(!idr_cooldown_ready_for_stream(
            3_000, true, 1920, 1080, 3_000
        ));
        assert!(idr_cooldown_ready_for_stream(
            3_500, true, 1920, 1080, 3_000
        ));
        assert_eq!(
            recommended_packet_size(1920, 1080, 3_000, false, false),
            768
        );
        assert_eq!(
            recommended_packet_size(1920, 1080, 3_000, true, false),
            1392
        );

        // 720p <5 Mbps: queue=3, fast 100ms overload, 3.0s IDR cooldown, 768B WAN / 1392B LAN.
        assert!(is_sub_5m_1080p_or_720p(1280, 720, 2_000));
        assert_eq!(video_queue_limit_for_stream(60, 1280, 720, 2_000, true), 3);
        assert!(video_queue_recovery_due_for_stream(
            60, 4, 100, 3_000, 1280, 720, 2_000, true
        ));
        assert!(!idr_cooldown_ready_for_stream(
            2_500, true, 1280, 720, 2_000
        ));
        assert!(idr_cooldown_ready_for_stream(3_000, true, 1280, 720, 2_000));
        assert_eq!(recommended_packet_size(1280, 720, 2_000, false, false), 768);
        assert_eq!(recommended_packet_size(1280, 720, 150, false, true), 512);
    }

    #[test]
    fn other_resolution_presets_are_never_touched() {
        // 360p, 480p, 1440p, 4K, and Native (2400x1080) must remain 100% untouched.
        for (w, h) in [
            (640u32, 360u32),
            (854, 480),
            (2560, 1440),
            (3840, 2160),
            (2400, 1080),
        ] {
            assert!(!is_1080p_low_bw_unstable(
                w,
                h,
                3_000,
                Some(200),
                Some(50),
                true
            ));
            assert!(!is_sub_5m_1080p_or_720p(w, h, 3_000));
            assert_eq!(
                video_queue_limit_for_stream(60, w, h, 3_000, true),
                video_queue_limit(60)
            );
            assert_eq!(
                video_queue_recovery_due_for_stream(60, 10, 250, 2_000, w, h, 3_000, true),
                video_queue_recovery_due(60, 10, 250, 2_000)
            );
            assert_eq!(
                idr_cooldown_ready_for_stream(2_500, true, w, h, 3_000),
                idr_cooldown_ready(2_500, true)
            );
            assert_eq!(
                evaluate_1080p_low_bw_hint(w, h, 60, 3_000, Some(150), Some(40), true, 3, 0),
                None
            );
            assert_eq!(recommended_packet_size(w, h, 3_000, false, false), 1024);
            assert_eq!(recommended_packet_size(w, h, 50_000, true, false), 1392);
        }
    }

    #[test]
    fn all_standard_profiles_respect_exact_resolution_floor_and_ceiling() {
        // 1. 720p @ 60fps 15 Mbps LAN -> normal ceiling untouched, 1392B, no survival/low-bw override.
        let mut lan720 = CongestionObserver::default();
        assert_eq!(lan720.observe(15_000, 15_000, Some(5), false), None);
        assert_eq!(
            recommended_packet_size(1280, 720, 15_000, true, false),
            1392
        );
        assert_eq!(
            evaluate_survival_plan(15_000, Some(5), Some(1), false, 0, 5, false),
            None
        );

        // 2. 1080p @ 60fps 50 Mbps LAN -> >30 Mbps high-bw LAN untouched, 1392B, 9-frame normal queue.
        let mut lan1080 = CongestionObserver::default();
        assert_eq!(lan1080.observe(50_000, 50_000, Some(4), false), None);
        assert_eq!(
            recommended_packet_size(1920, 1080, 50_000, true, false),
            1392
        );
        assert_eq!(
            video_queue_limit_for_stream(60, 1920, 1080, 50_000, false),
            9
        );

        // 3. 1080p @ 60fps 8 Mbps (<10 Mbps unstable) -> floor >=500 kbps, 4-frame queue, 3.0s IDR.
        let hint1080 =
            evaluate_1080p_low_bw_hint(1920, 1080, 60, 8_000, Some(140), Some(30), true, 2, 0)
                .expect("1080p 8Mbps unstable must emit hint");
        assert!(hint1080.next_bitrate_kbps >= 500 && hint1080.next_bitrate_kbps < 8_000);
        assert_eq!(video_queue_limit_for_stream(60, 1920, 1080, 8_000, true), 4);

        // 4. 1080p @ 60fps 3 Mbps (<5 Mbps) -> 768B WAN, 3-frame queue, 3.5s IDR.
        assert_eq!(
            recommended_packet_size(1920, 1080, 3_000, false, false),
            768
        );
        assert_eq!(video_queue_limit_for_stream(60, 1920, 1080, 3_000, true), 3);

        // 5. 720p @ 15fps 150 Kbps (Survival Mode) -> 80-250 kbps floor, 512B, 6.0s IDR, audio paused.
        let surv = evaluate_survival_plan(150, Some(300), Some(60), true, 2, 0, true)
            .expect("720p survival must emit plan");
        assert!(
            (SURVIVAL_MIN_BITRATE_KBPS..=SURVIVAL_THRESHOLD_KBPS).contains(&surv.next_bitrate_kbps)
        );
        assert_eq!(recommended_packet_size(1280, 720, 150, false, true), 512);
        assert!(surv.pause_client_audio);
        assert_eq!(surv.idr_cooldown_ms, 6_000);
    }

    #[test]
    fn fps_24_profile_is_supported_unclamped_with_safe_pacing_and_queue_budget() {
        assert!(is_supported_fps_profile(24));
        assert!(is_supported_fps_profile(30));
        assert!(is_supported_fps_profile(60));
        assert!(is_supported_fps_profile(90));
        assert!(is_supported_fps_profile(120));

        // 24 FPS inter-frame interval is ~41.67 ms (41_666 us).
        assert_eq!(frame_interval_us(24), 41_666);

        // Queue limit at 24 FPS stays >= 3 frames (~125 ms) so normal jitter never triggers false backlog.
        assert_eq!(video_queue_limit(24), 3);
        assert!(!video_queue_recovery_due(24, 3, 500, 3_000));
        assert!(video_queue_recovery_due(24, 4, 250, 2_000));

        // 1080p <10 Mbps hint must NOT clamp or bump 24 FPS up to 30 FPS.
        let hint =
            evaluate_1080p_low_bw_hint(1920, 1080, 24, 6_000, Some(130), Some(35), true, 2, 0)
                .expect("1080p 24fps <10Mbps unstable still cuts bitrate burst");
        assert_eq!(hint.target_fps, 0);
        assert_eq!(hint.next_bitrate_kbps, 3_300);

        // 24 FPS normal/LAN queue limit is identical to base video_queue_limit.
        assert_eq!(
            video_queue_limit_for_stream(24, 1920, 1080, 30_000, false),
            3
        );
    }

    #[test]
    fn bbr_dense_input_rtt_spike_without_loss_does_not_trigger_false_recovering() {
        let mut bbr = BbrEstimator::new();

        // Establish clean baseline RTprop = 20 ms and BtlBw = 8_000 kbps.
        assert!(!bbr.observe(0, Some(20), Some(8_000), false, false));
        assert_eq!(bbr.rtprop_ms(), 20);
        assert_eq!(bbr.btlbw_kbps(), 8_000);
        assert!(bbr.is_clean());

        // Brief RTT spikes caused by heavy input bursts WITHOUT packet loss or video backlog.
        for i in 1..=4u64 {
            let triggered = bbr.observe(i * 1_000, Some(50), Some(7_800), false, false);
            assert!(
                !triggered,
                "RTT spike without loss or backlog must NOT trigger false RECOVERING"
            );
            assert!(
                bbr.rtt_ratio() > BBR_RTT_RATIO_ELEVATED,
                "rtt_ratio must rise so adaptive input pacing can throttle PPS"
            );
            assert!(!bbr.is_clean());
        }
        assert!(!bbr.is_recovering_confirmed());
        assert_eq!(bbr.confirmed_bad_windows(), 0);

        // Once RTT settles back near RTprop, path is clean again.
        assert!(!bbr.observe(5_000, Some(22), Some(8_000), false, false));
        assert!(bbr.is_clean());
    }

    #[test]
    fn bbr_real_bufferbloat_with_loss_or_backlog_triggers_recovering_promptly() {
        let mut bbr = BbrEstimator::new();

        // Clean baseline: RTprop = 25 ms, BtlBw = 10_000 kbps.
        assert!(!bbr.observe(0, Some(25), Some(10_000), false, false));
        assert_eq!(bbr.rtprop_ms(), 25);
        assert_eq!(bbr.btlbw_kbps(), 10_000);

        // 1st elevated window with real loss: not yet confirmed (single-window guard).
        assert!(!bbr.observe(1_000, Some(75), Some(4_000), true, false));
        assert_eq!(bbr.confirmed_bad_windows(), 1);
        assert!(!bbr.is_recovering_confirmed());

        // 2nd consecutive elevated window with video backlog: confirms RECOVERING immediately.
        assert!(bbr.observe(2_000, Some(90), Some(3_000), false, true));
        assert!(bbr.is_recovering_confirmed());
        // Throughput during backlog must NOT inflate BtlBw.
        assert_eq!(bbr.btlbw_kbps(), 10_000);

        // Recovery requires asymmetric hysteresis: 3 consecutive healthy windows <= 1.2.
        assert!(bbr.observe(3_000, Some(28), Some(9_500), false, false)); // 1/3
        assert!(bbr.observe(4_000, Some(27), Some(9_800), false, false)); // 2/3
        assert!(!bbr.observe(5_000, Some(26), Some(9_900), false, false)); // 3/3 -> cleared
        assert!(!bbr.is_recovering_confirmed());
        assert!(bbr.is_clean());
    }

    #[test]
    fn bbr_endpoint_change_resets_rtprop_and_btlbw_cleanly() {
        let mut bbr = BbrEstimator::new();

        // Simulate Tailscale baseline: RTprop = 65 ms, BtlBw = 4_000 kbps.
        bbr.observe(0, Some(65), Some(4_000), false, false);
        assert_eq!(bbr.rtprop_ms(), 65);
        assert_eq!(bbr.btlbw_kbps(), 4_000);

        // Confirm RECOVERING on Tailscale congestion.
        assert!(!bbr.observe(1_000, Some(130), Some(2_000), true, false));
        assert!(bbr.observe(2_000, Some(140), Some(1_800), false, true));
        assert!(bbr.is_recovering_confirmed());

        // Switch endpoint to LAN: baseline must reset immediately without stale Tailscale RTT.
        bbr.on_endpoint_changed();
        assert_eq!(bbr.rtprop_ms(), 0);
        assert_eq!(bbr.btlbw_kbps(), 0);
        assert!(!bbr.is_recovering_confirmed());
        assert_eq!(bbr.confirmed_bad_windows(), 0);
        assert!(bbr.is_clean());

        // First LAN observation establishes a fresh 4 ms baseline cleanly.
        assert!(!bbr.observe(3_000, Some(4), Some(45_000), false, false));
        assert_eq!(bbr.rtprop_ms(), 4);
        assert_eq!(bbr.btlbw_kbps(), 45_000);
    }

    #[test]
    fn bbr_idle_static_frames_do_not_depress_btlbw_before_burst() {
        let mut bbr = BbrEstimator::new();

        // Active stream establishes BtlBw = 12_000 kbps.
        bbr.observe(0, Some(20), Some(12_000), false, false);
        assert_eq!(bbr.btlbw_kbps(), 12_000);

        // Feed far more idle/static frames than BTLBW_WINDOW_SAMPLES (10).
        for i in 1..=20u64 {
            bbr.observe(i * 1_000, Some(20), Some(120), false, false);
            bbr.observe(i * 1_000 + 500, Some(20), Some(1_500), false, false);
        }
        // BtlBw must NOT be overwritten/depressed by idle or low-activity frames.
        assert_eq!(bbr.btlbw_kbps(), 12_000);

        // Real burst above previous max updates BtlBw upward cleanly.
        bbr.observe(25_000, Some(20), Some(18_000), false, false);
        assert_eq!(bbr.btlbw_kbps(), 18_000);
    }

    #[test]
    fn bbr_rtprop_window_expires_stale_baseline_after_10_seconds() {
        let mut bbr = BbrEstimator::new();
        bbr.observe(0, Some(15), Some(5_000), false, false);
        assert_eq!(bbr.rtprop_ms(), 15);

        // Within 10s window, 15 ms remains RTprop.
        bbr.observe(8_000, Some(30), Some(5_000), false, false);
        assert_eq!(bbr.rtprop_ms(), 15);

        // Beyond 10s window (11_000 ms), old 15 ms sample expires and RTprop updates to 30 ms.
        bbr.observe(11_000, Some(35), Some(5_000), false, false);
        assert_eq!(bbr.rtprop_ms(), 30);
    }

    #[test]
    fn bbr_aggressive_bufferbloat_signals_early_stabilization_without_flapping() {
        let mut bbr = BbrEstimator::new();
        assert!(!bbr.observe(0, Some(20), Some(10_000), false, false));
        assert!(!bbr.should_stabilize_early(false, false));
        assert_eq!(bbr.recommended_input_rtt_ratio(false, false), 1.0);

        // Single early loss event with clean RTT still advises gentle pacing trim (1.35)
        // WITHOUT triggering false RECOVERING.
        assert!(!bbr.observe(1_000, Some(22), Some(9_000), true, false));
        assert!(bbr.should_stabilize_early(true, false));
        assert!(bbr.recommended_input_rtt_ratio(true, false) >= 1.35);
        assert!(!bbr.is_recovering_confirmed());

        // Video backlog immediately pushes recommended input pacing to throttle tier (>= 1.85).
        assert!(!bbr.observe(2_000, Some(38), Some(5_000), false, true));
        assert!(bbr.recommended_input_rtt_ratio(false, true) >= 1.85);
    }
}
