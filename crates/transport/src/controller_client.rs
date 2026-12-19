//! UDP client and non-blocking coalescing session for genuine Controller-Only mode (no video, no audio).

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

    pub fn send(&mut self, payload: ControllerOnlyPayload) -> Result<(), TransportError> {
        let frame = self.channel.seal(payload)?;
        self.socket.send_to(&frame, self.remote)?;
        Ok(())
    }

    pub fn send_heartbeat(&mut self) -> Result<(), TransportError> {
        self.send(ControllerOnlyPayload::Heartbeat)
    }

    pub fn send_release_all(&mut self) -> Result<(), TransportError> {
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

/// Runtime telemetry for [`ControllerOnlySession`] (useful for diagnostics and soak testing).
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct SessionStats {
    pub sent_packets: u64,
    pub send_errors: u64,
    pub would_block_events: u64,
    pub socket_rebinds: u64,
    pub coalesced_gamepad: u64,
    pub dropped_discrete: u64,
    pub heartbeats_sent: u64,
}

#[derive(Default)]
struct PendingInputState {
    latest_gamepad: Option<ControllerOnlyPayload>,
    pending_mouse_dx: i32,
    pending_mouse_dy: i32,
    pending_scroll_dx: i32,
    pending_scroll_dy: i32,
    discrete_queue: VecDeque<ControllerOnlyPayload>,
    release_all_pending: bool,
    heartbeat_requested: bool,
    shutdown: bool,
    stats: SessionStats,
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

    fn take_batch(&mut self, out: &mut Vec<ControllerOnlyPayload>) {
        out.clear();
        if self.release_all_pending {
            self.release_all_pending = false;
            out.push(ControllerOnlyPayload::ReleaseAll);
            return;
        }
        while let Some(ev) = self.discrete_queue.pop_front() {
            out.push(ev);
        }
        if let Some(gp) = self.latest_gamepad.take() {
            out.push(gp);
        }
        if self.pending_mouse_dx != 0 || self.pending_mouse_dy != 0 {
            let dx = self
                .pending_mouse_dx
                .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
            let dy = self
                .pending_mouse_dy
                .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
            self.pending_mouse_dx -= i32::from(dx);
            self.pending_mouse_dy -= i32::from(dy);
            out.push(ControllerOnlyPayload::MouseMove { dx, dy });
        }
        if self.pending_scroll_dx != 0 || self.pending_scroll_dy != 0 {
            let dx = self
                .pending_scroll_dx
                .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
            let dy = self
                .pending_scroll_dy
                .clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16;
            self.pending_scroll_dx -= i32::from(dx);
            self.pending_scroll_dy -= i32::from(dy);
            out.push(ControllerOnlyPayload::Scroll { dx, dy });
        }
        if self.heartbeat_requested {
            self.heartbeat_requested = false;
            out.push(ControllerOnlyPayload::Heartbeat);
        }
    }
}

/// Non-blocking, bounded, coalescing Controller-Only session with built-in heartbeat
/// and automatic socket recovery.
///
/// Safe to call from the Android UI thread at 120–240 Hz: `enqueue()` never performs
/// encryption or network I/O and never blocks on socket congestion.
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
    let mut last_tx = Instant::now();
    let mut consecutive_errors: u32 = 0;

    loop {
        let (lock, cvar) = &*shared;
        let should_exit = {
            let Ok(mut state) = lock.lock() else {
                break;
            };
            if !state.has_work() {
                let Ok((guard, _)) = cvar.wait_timeout(state, wait_slice) else {
                    break;
                };
                state = guard;
            }
            if state.shutdown {
                true
            } else {
                state.take_batch(&mut batch);
                false
            }
        };

        if should_exit {
            let _ = client.send_release_all();
            break;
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
            let is_hb = matches!(payload, ControllerOnlyPayload::Heartbeat);
            match client.send(payload) {
                Ok(()) => {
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
                            let _ = client.send_heartbeat();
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
            state.stats.send_errors += errs;
            state.stats.would_block_events += would_blocks;
            state.stats.socket_rebinds += rebinds;
            state.stats.heartbeats_sent += heartbeats;
        }
    }
}
