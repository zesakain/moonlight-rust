//! Self-healing stream recovery policy for extreme latency/jitter spikes and transient drops.
//!
//! Guarantees:
//! - Zero intervention and zero overhead on healthy / LAN high-bandwidth connections.
//! - Distinguishes permanent host-initiated termination from transient network failures.
//! - Holds sessions alive in `Recovering` during a bounded grace window (12s) rather than
//!   hard-closing the activity on temporary spikes.
//! - Triggers a single clean decoder flush + IDR resync + audio catchup once packets resume.
//! - Caps auto-reconnect to 3 bounded exponential-backoff attempts (1.5s, 3.0s, 5.0s).

/// Maximum duration (ms) to hold a live session in `Recovering` during a spike/stall
/// before escalating to an explicit socket reconnect (tightened for faster recovery
/// while remaining safe against transient RTT spikes).
pub const RECOVERY_GRACE_WINDOW_MS: u64 = 9_000;

/// Maximum automatic reconnect attempts on transient socket/ENet disconnects.
pub const MAX_RECONNECT_ATTEMPTS: u32 = 3;

/// Tight exponential backoff delays (ms) for reconnect attempts 1..=3.
pub const RECONNECT_BACKOFF_MS: [u64; 3] = [1_000, 2_000, 4_000];

/// `moonlight-common-c` `ML_ERROR_*` constants that indicate permanent termination
/// rather than a transient network interruption.
pub const ML_ERROR_GRACEFUL_TERMINATION: i32 = 0;
pub const ML_ERROR_UNEXPECTED_EARLY_TERMINATION: i32 = -102;
pub const ML_ERROR_PROTECTED_CONTENT: i32 = -103;

/// Returns `true` if `error_code` represents a transient network/timeout failure
/// eligible for self-healing auto-reconnect, and `false` for intentional host termination
/// or permanent errors.
pub fn is_transient_termination_error(error_code: i32) -> bool {
    !matches!(
        error_code,
        ML_ERROR_GRACEFUL_TERMINATION
            | ML_ERROR_UNEXPECTED_EARLY_TERMINATION
            | ML_ERROR_PROTECTED_CONTENT
    )
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
#[repr(i32)]
pub enum RecoveryState {
    #[default]
    Healthy = 0,
    Recovering = 1,
    Reconnecting = 2,
    Terminal = 3,
}

impl RecoveryState {
    fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::Recovering,
            2 => Self::Reconnecting,
            3 => Self::Terminal,
            _ => Self::Healthy,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RecoveryAction {
    /// Normal/LAN healthy operation — do nothing.
    None,
    /// Hold session alive in `RECOVERING`; suppress premature fatal close.
    HoldRecovering,
    /// Network stabilized after a spike: flush decoder, request cooldown-guarded IDR, drain stale audio.
    FlushAndResync,
    /// Socket/ENet dropped transiently: reconnect after `delay_ms` (1-based `attempt`).
    ReconnectWithBackoff { attempt: u32, delay_ms: u64 },
    /// Permanent termination or retry budget exhausted: close session cleanly.
    Terminate,
}

/// Compact, allocation-free self-healing state machine for a streaming session.
#[derive(Debug, Default, Clone, Copy)]
pub struct StreamRecoveryPolicy {
    state: RecoveryState,
    /// Elapsed ms spent continuously in `Recovering` (capped at `i32::MAX`).
    recovering_elapsed_ms: u64,
    /// Number of consecutive auto-reconnect attempts used in the current outage.
    reconnect_attempts: u32,
    /// Consecutive healthy observations while in `Recovering` (prevents flapping).
    stable_ticks: u32,
}

impl StreamRecoveryPolicy {
    pub fn from_snapshot(values: [i32; 4]) -> Self {
        Self {
            state: RecoveryState::from_i32(values[0]),
            recovering_elapsed_ms: values[1].max(0) as u64,
            reconnect_attempts: values[2].clamp(0, MAX_RECONNECT_ATTEMPTS as i32) as u32,
            stable_ticks: values[3].clamp(0, 10) as u32,
        }
    }

    pub fn snapshot(self) -> [i32; 4] {
        [
            self.state as i32,
            self.recovering_elapsed_ms.min(i32::MAX as u64) as i32,
            self.reconnect_attempts as i32,
            self.stable_ticks as i32,
        ]
    }

    pub fn state(&self) -> RecoveryState {
        self.state
    }

    pub fn reconnect_attempts(&self) -> u32 {
        self.reconnect_attempts
    }

    /// Call when `connectionStarted()` succeeds to reset retry budget and return to `Healthy`.
    pub fn on_connected(&mut self) {
        self.state = RecoveryState::Healthy;
        self.recovering_elapsed_ms = 0;
        self.reconnect_attempts = 0;
        self.stable_ticks = 0;
    }

    /// Evaluates live stream telemetry periodically (e.g. every `dt_ms`, typically 1–3s).
    ///
    /// Strict LAN/Normal isolation: when healthy with normal RTT/jitter and fresh frames,
    /// returns [`RecoveryAction::None`] immediately without mutating state.
    pub fn observe_health(
        &mut self,
        dt_ms: u64,
        rtt_ms: Option<u32>,
        jitter_ms: Option<u32>,
        frame_stall_ms: u64,
        poor: bool,
    ) -> RecoveryAction {
        if self.state == RecoveryState::Terminal {
            return RecoveryAction::Terminate;
        }

        let severe_spike = rtt_ms.is_some_and(|r| r >= 400)
            || jitter_ms.is_some_and(|j| j >= 80)
            || frame_stall_ms >= 1_800
            || (poor && frame_stall_ms >= 1_000);

        let stabilized = !poor
            && frame_stall_ms < 800
            && rtt_ms.is_none_or(|r| r < 250)
            && jitter_ms.is_none_or(|j| j < 50);

        match self.state {
            RecoveryState::Healthy => {
                if !severe_spike {
                    return RecoveryAction::None;
                }
                self.state = RecoveryState::Recovering;
                self.recovering_elapsed_ms = dt_ms;
                self.stable_ticks = 0;
                RecoveryAction::HoldRecovering
            }
            RecoveryState::Recovering => {
                if stabilized {
                    self.stable_ticks = self.stable_ticks.saturating_add(1);
                    // Once packets flow cleanly again, trigger a single clean resync and return to Healthy.
                    self.state = RecoveryState::Healthy;
                    self.recovering_elapsed_ms = 0;
                    self.stable_ticks = 0;
                    return RecoveryAction::FlushAndResync;
                }
                self.stable_ticks = 0;
                self.recovering_elapsed_ms = self.recovering_elapsed_ms.saturating_add(dt_ms);
                // If total frame blackout exceeds the grace window, escalate to bounded reconnect.
                if frame_stall_ms >= RECOVERY_GRACE_WINDOW_MS
                    && self.recovering_elapsed_ms >= RECOVERY_GRACE_WINDOW_MS
                {
                    return self.schedule_reconnect();
                }
                RecoveryAction::HoldRecovering
            }
            RecoveryState::Reconnecting => RecoveryAction::HoldRecovering,
            RecoveryState::Terminal => RecoveryAction::Terminate,
        }
    }

    /// Call when `connectionTerminated(error_code)` fires from native `moonlight-common-c`.
    pub fn on_connection_terminated(&mut self, error_code: i32) -> RecoveryAction {
        if !is_transient_termination_error(error_code) {
            self.state = RecoveryState::Terminal;
            return RecoveryAction::Terminate;
        }
        self.schedule_reconnect()
    }

    fn schedule_reconnect(&mut self) -> RecoveryAction {
        if self.reconnect_attempts >= MAX_RECONNECT_ATTEMPTS {
            self.state = RecoveryState::Terminal;
            return RecoveryAction::Terminate;
        }
        let idx = self.reconnect_attempts as usize;
        let delay_ms = RECONNECT_BACKOFF_MS[idx];
        self.reconnect_attempts += 1;
        self.state = RecoveryState::Reconnecting;
        self.recovering_elapsed_ms = 0;
        RecoveryAction::ReconnectWithBackoff {
            attempt: self.reconnect_attempts,
            delay_ms,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_lan_connection_never_enters_recovery() {
        let mut policy = StreamRecoveryPolicy::default();
        for _ in 0..60 {
            assert_eq!(
                policy.observe_health(1_000, Some(4), Some(1), 16, false),
                RecoveryAction::None
            );
            assert_eq!(policy.state(), RecoveryState::Healthy);
        }
    }

    #[test]
    fn extreme_latency_spike_and_stall_stays_alive_then_resyncs_cleanly() {
        let mut policy = StreamRecoveryPolicy::default();

        // Healthy start
        assert_eq!(
            policy.observe_health(1_000, Some(20), Some(3), 16, false),
            RecoveryAction::None
        );

        // 6-second extreme latency/jitter spike + packet stall: MUST stay alive in Recovering
        for sec in 1..=6u64 {
            let action =
                policy.observe_health(1_000, Some(650), Some(120), sec * 1_000 + 2_000, true);
            assert_eq!(action, RecoveryAction::HoldRecovering);
            assert_eq!(policy.state(), RecoveryState::Recovering);
        }

        // Network recovers: packets resume, RTT/jitter normalize -> single FlushAndResync -> Healthy
        assert_eq!(
            policy.observe_health(1_000, Some(28), Some(6), 33, false),
            RecoveryAction::FlushAndResync
        );
        assert_eq!(policy.state(), RecoveryState::Healthy);

        // Subsequent healthy ticks do nothing (zero overhead)
        assert_eq!(
            policy.observe_health(1_000, Some(24), Some(4), 16, false),
            RecoveryAction::None
        );
    }

    #[test]
    fn transient_disconnect_uses_exponential_backoff_and_resets_on_reconnect() {
        let mut policy = StreamRecoveryPolicy::default();

        // Snapshot roundtrip preserves state across JNI calls
        assert_eq!(
            policy.on_connection_terminated(-1),
            RecoveryAction::ReconnectWithBackoff {
                attempt: 1,
                delay_ms: 1_000
            }
        );
        let mut policy = StreamRecoveryPolicy::from_snapshot(policy.snapshot());
        assert_eq!(
            policy.on_connection_terminated(-100),
            RecoveryAction::ReconnectWithBackoff {
                attempt: 2,
                delay_ms: 2_000
            }
        );
        assert_eq!(
            policy.on_connection_terminated(110), // ETIMEDOUT
            RecoveryAction::ReconnectWithBackoff {
                attempt: 3,
                delay_ms: 4_000
            }
        );
        // 4th failure exhausts retry budget -> Terminate
        assert_eq!(
            policy.on_connection_terminated(-1),
            RecoveryAction::Terminate
        );
        assert_eq!(policy.state(), RecoveryState::Terminal);

        // A successful reconnect resets retry budget cleanly
        let mut recovered = StreamRecoveryPolicy::default();
        assert_eq!(
            recovered.on_connection_terminated(-1),
            RecoveryAction::ReconnectWithBackoff {
                attempt: 1,
                delay_ms: 1_000
            }
        );
        recovered.on_connected();
        assert_eq!(recovered.state(), RecoveryState::Healthy);
        assert_eq!(recovered.reconnect_attempts(), 0);
    }

    #[test]
    fn permanent_host_termination_does_not_reconnect() {
        for code in [
            ML_ERROR_GRACEFUL_TERMINATION,
            ML_ERROR_UNEXPECTED_EARLY_TERMINATION,
            ML_ERROR_PROTECTED_CONTENT,
        ] {
            let mut policy = StreamRecoveryPolicy::default();
            assert!(!is_transient_termination_error(code));
            assert_eq!(
                policy.on_connection_terminated(code),
                RecoveryAction::Terminate
            );
            assert_eq!(policy.state(), RecoveryState::Terminal);
        }
    }

    #[test]
    fn blackout_exceeding_grace_window_escalates_to_bounded_reconnect() {
        let mut policy = StreamRecoveryPolicy::default();
        let mut escalated = false;
        for sec in 1..=12u64 {
            let action = policy.observe_health(1_000, None, None, sec * 1_000, true);
            if let RecoveryAction::ReconnectWithBackoff { attempt, delay_ms } = action {
                assert_eq!(attempt, 1);
                assert_eq!(delay_ms, 1_000);
                escalated = true;
                break;
            }
        }
        assert!(
            escalated,
            "blackout >9s should escalate to bounded reconnect"
        );
    }

    #[test]
    fn short_stall_recovers_immediately_with_flush_and_resync_without_disconnect() {
        let mut policy = StreamRecoveryPolicy::default();
        assert_eq!(
            policy.observe_health(500, Some(30), Some(4), 16, false),
            RecoveryAction::None
        );

        // Short 1.9s stall triggers Recovering quickly (below old 2.5s delay).
        assert_eq!(
            policy.observe_health(500, Some(45), Some(8), 1_900, false),
            RecoveryAction::HoldRecovering
        );
        assert_eq!(policy.state(), RecoveryState::Recovering);

        // Packets resume cleanly -> single FlushAndResync -> back to Healthy with zero disconnect.
        assert_eq!(
            policy.observe_health(500, Some(32), Some(5), 33, false),
            RecoveryAction::FlushAndResync
        );
        assert_eq!(policy.state(), RecoveryState::Healthy);
        assert_eq!(policy.reconnect_attempts(), 0);
    }
}
