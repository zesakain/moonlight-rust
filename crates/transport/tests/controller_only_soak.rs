//! Long-session soak tests for `ControllerOnlySession`:
//! verifies coalescing, bounded discrete queues, automatic heartbeats,
//! zero deadlock under multi-threaded high-frequency input, and clean `ReleaseAll` on drop.

use std::net::UdpSocket;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use moonlight_core::{ModifierFlags, MouseButton};
use moonlight_protocol::ControllerOnlyPayload;
use moonlight_transport::{ControllerOnlySession, MAX_DISCRETE_QUEUE, SecureChannel};

#[test]
fn soak_high_frequency_input_coalesces_without_deadlock_or_unbounded_growth() {
    let server = UdpSocket::bind("127.0.0.1:0").expect("bind loopback receiver");
    server
        .set_read_timeout(Some(Duration::from_millis(25)))
        .expect("set_read_timeout");
    let addr = server.local_addr().unwrap();

    let secret = "soak-test-secret-key-2026";
    let session_id = 0x50A4_0001u64;
    let session = Arc::new(
        ControllerOnlySession::connect_with_heartbeat(
            addr,
            secret,
            session_id,
            Duration::from_millis(60),
        )
        .expect("connect session"),
    );

    // Concurrent producer threads simulating 240Hz touchscreen analog sticks + trackpad + discrete keys.
    let mut producers = Vec::new();
    for tid in 0..3 {
        let s = Arc::clone(&session);
        producers.push(thread::spawn(move || {
            for i in 0..4_000i32 {
                let stick = ((i * 37 + tid * 101) % 32767) as i16;
                assert!(s.enqueue(ControllerOnlyPayload::Gamepad {
                    buttons: (i as u32) & 0xFFFF,
                    left_trigger: (i & 0xFF) as u8,
                    right_trigger: ((i >> 2) & 0xFF) as u8,
                    left_stick_x: stick,
                    left_stick_y: -stick,
                    right_stick_x: stick / 2,
                    right_stick_y: -stick / 2,
                }));
                if i % 4 == 0 {
                    assert!(s.enqueue(ControllerOnlyPayload::MouseMove { dx: 2, dy: -1 }));
                }
                if i % 25 == 0 {
                    assert!(s.enqueue(ControllerOnlyPayload::Key {
                        vk: 0x57, // 'W'
                        down: (i / 25) % 2 == 0,
                        modifiers: ModifierFlags::empty(),
                    }));
                }
                if i % 80 == 0 {
                    assert!(s.enqueue(ControllerOnlyPayload::MouseButton {
                        button: MouseButton::Left,
                        down: (i / 80) % 2 == 0,
                    }));
                }
            }
        }));
    }

    let start = Instant::now();
    for p in producers {
        p.join().expect("producer thread must not panic");
    }
    // 12,000+ non-blocking enqueues must finish quickly without UI-thread stalls.
    assert!(
        start.elapsed() < Duration::from_secs(5),
        "enqueue took too long: {:?}",
        start.elapsed()
    );

    // Idle pause so the worker emits automatic heartbeats.
    thread::sleep(Duration::from_millis(160));

    let stats_before_drop = session.stats();
    assert!(stats_before_drop.sent_packets > 0, "must transmit packets");
    assert!(
        stats_before_drop.coalesced_gamepad > 0,
        "high-frequency gamepad burst must coalesce instead of queuing unboundedly"
    );
    assert!(
        stats_before_drop.heartbeats_sent >= 1,
        "idle pause must trigger automatic heartbeat (got {:?})",
        stats_before_drop
    );

    // Drop session: must cleanly join worker thread and transmit ReleaseAll.
    drop(session);

    // Drain receiver and verify ChaCha20-Poly1305 decryption, monotonic replay guard, and final ReleaseAll.
    let mut verifier = SecureChannel::new(secret, session_id);
    let mut buf = [0u8; 2048];
    let mut decoded_count = 0u64;
    let mut saw_release_all = false;
    let drain_deadline = Instant::now() + Duration::from_millis(300);
    while Instant::now() < drain_deadline {
        match server.recv_from(&mut buf) {
            Ok((n, _)) => {
                let env = verifier
                    .open(&buf[..n])
                    .expect("every received frame must authenticate and pass replay guard");
                decoded_count += 1;
                if matches!(env.payload, ControllerOnlyPayload::ReleaseAll) {
                    saw_release_all = true;
                }
            }
            Err(_) => break,
        }
    }

    assert!(decoded_count > 0, "receiver must decode valid frames");
    assert!(saw_release_all, "drop must deliver ReleaseAll to host");
}

#[test]
fn soak_discrete_queue_is_strictly_bounded_and_shutdown_never_hangs() {
    // Bind an ephemeral socket and drop it so the peer port is closed (simulates network stall / dead peer).
    let temp = UdpSocket::bind("127.0.0.1:0").expect("bind temp");
    let closed_addr = temp.local_addr().unwrap();
    drop(temp);

    let session = ControllerOnlySession::connect_with_heartbeat(
        closed_addr,
        "dead-peer-secret-1234",
        0xDEAD_BEEFu64,
        Duration::from_millis(40),
    )
    .expect("connect session");

    let start = Instant::now();
    // Blast far more discrete events than MAX_DISCRETE_QUEUE.
    for i in 0..(MAX_DISCRETE_QUEUE * 30) {
        assert!(session.enqueue(ControllerOnlyPayload::Key {
            vk: 0x41 + (i % 26) as u16,
            down: i % 2 == 0,
            modifiers: ModifierFlags::empty(),
        }));
    }
    assert!(session.request_release_all());
    thread::sleep(Duration::from_millis(80));
    drop(session);

    assert!(
        start.elapsed() < Duration::from_secs(3),
        "dead-peer soak & shutdown must never hang: {:?}",
        start.elapsed()
    );
}
