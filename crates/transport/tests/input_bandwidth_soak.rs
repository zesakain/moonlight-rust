//! Standalone input channel bandwidth soak test:
//! spams rapid analog stick sweeps + simultaneous button presses + mouse deltas for 2 seconds
//! and verifies that measured wire bandwidth (including IP+UDP+MLRC+AEAD overhead) stays
//! strictly under `< 300 Kbps` with zero blockage, deadlock, or panic.

use std::net::UdpSocket;
use std::thread;
use std::time::{Duration, Instant};

use moonlight_core::ModifierFlags;
use moonlight_protocol::ControllerOnlyPayload;
use moonlight_transport::{ControllerOnlySession, IP_UDP_OVERHEAD_BYTES};

#[test]
fn soak_spam_input_stays_strictly_under_300kbps() {
    let server = UdpSocket::bind("127.0.0.1:0").expect("bind loopback");
    server
        .set_nonblocking(true)
        .expect("set server nonblocking");
    let addr = server.local_addr().unwrap();

    let session = ControllerOnlySession::connect_with_heartbeat(
        addr,
        "bandwidth-guard-secret-2026",
        0xBA9D_0001u64,
        Duration::from_millis(500),
    )
    .expect("connect session");

    let start = Instant::now();
    let test_duration = Duration::from_secs(2);
    let mut recv_buf = [0u8; 2048];
    let mut rx_packets = 0u64;
    let mut rx_wire_bytes = 0u64;
    let mut iter = 0i32;

    while start.elapsed() < test_duration {
        // Spam high-frequency analog sweeps + button toggles + mouse jitter.
        let stick = ((iter * 421) % 32_767) as i16;
        assert!(session.enqueue(ControllerOnlyPayload::Gamepad {
            buttons: (iter as u32) & 0xFFFF,
            left_trigger: (iter & 0xFF) as u8,
            right_trigger: ((iter >> 1) & 0xFF) as u8,
            left_stick_x: stick,
            left_stick_y: -stick,
            right_stick_x: stick / 2,
            right_stick_y: -stick / 2,
        }));
        assert!(session.enqueue(ControllerOnlyPayload::MouseMove { dx: 3, dy: -2 }));
        if iter % 5 == 0 {
            assert!(session.enqueue(ControllerOnlyPayload::Key {
                vk: 0x41 + ((iter / 5) % 26) as u16,
                down: (iter / 5) % 2 == 0,
                modifiers: ModifierFlags::empty(),
            }));
        }
        iter += 1;

        // Continuously drain loopback socket while spamming.
        while let Ok((n, _)) = server.recv_from(&mut recv_buf) {
            rx_packets += 1;
            rx_wire_bytes += (n + IP_UDP_OVERHEAD_BYTES) as u64;
        }
        thread::sleep(Duration::from_millis(2));
    }

    let elapsed_secs = start.elapsed().as_secs_f64();
    let stats = session.stats();
    drop(session);

    // Final drain
    while let Ok((n, _)) = server.recv_from(&mut recv_buf) {
        rx_packets += 1;
        rx_wire_bytes += (n + IP_UDP_OVERHEAD_BYTES) as u64;
    }

    let avg_kbps = (rx_wire_bytes as f64 * 8.0) / (elapsed_secs * 1_000.0);
    let avg_pps = rx_packets as f64 / elapsed_secs;
    println!(
        "INPUT SPAM SOAK: iter={iter} rx_packets={rx_packets} avg_kbps={avg_kbps:.1} peak_kbps={} avg_pps={avg_pps:.1} coalesced={} deduped={} rate_limited={}",
        stats.peak_kbps, stats.coalesced_gamepad, stats.deduped_gamepad, stats.rate_limited_drops
    );

    assert!(rx_packets > 20, "must actually transmit input packets");
    assert!(
        avg_kbps < 300.0,
        "average input wire bandwidth {avg_kbps:.1} kbps exceeded 300 kbps hard cap"
    );
    assert!(
        stats.coalesced_gamepad > 0 || stats.rate_limited_drops > 0,
        "coalescing or token bucket must actively bound spam bursts"
    );
}
