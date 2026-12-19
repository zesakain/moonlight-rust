//! Low-latency playback policy shared by platform renderers.
//!
//! A decoder backlog is not a network jitter buffer: dependent encoded frames
//! must not be discarded individually. The caller should request a decoder
//! refresh when the queue exceeds this limit, letting the depacketizer discard
//! obsolete dependencies and resume at a keyframe.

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
}
