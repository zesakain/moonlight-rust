//! Transport layer: authenticated ChaCha20-Poly1305 UDP framing for genuine Controller-Only mode,
//! Rust mDNS discovery, pairing primitives, NvHTTP host probing, and Wake-on-LAN.

pub mod controller_client;
pub mod crypto;
pub mod host_store;
pub mod mdns;
pub mod nvhttp_client;
pub mod nvhttp_mtls;
pub mod pairing;
pub mod rtsp_client;
pub mod wol;

pub use controller_client::{
    ANALOG_MICRO_DEADZONE, ANALOG_MICRO_DEADZONE_PACED, BBR_PACING_RECOVER_TICKS,
    BBR_RTT_RATIO_CLEAN, BBR_RTT_RATIO_CLEAN_RECOVER, BBR_RTT_RATIO_CONGESTED,
    BBR_RTT_RATIO_CONGESTED_RECOVER, BbrPacingController, ControllerOnlyClient,
    ControllerOnlySession, DEFAULT_HEARTBEAT_INTERVAL, INPUT_BANDWIDTH_CAP_BYTES_PER_SEC,
    INPUT_TICK_INTERVAL_BBR_PACED, INPUT_TICK_INTERVAL_BBR_THROTTLED, INPUT_TICK_INTERVAL_DEGRADED,
    INPUT_TICK_INTERVAL_NORMAL, IP_UDP_OVERHEAD_BYTES, InputBandwidthGuard, InputPacingTier,
    MAX_DISCRETE_QUEUE, SessionStats, bbr_analog_deadzone, bbr_input_tick_interval,
};
pub use crypto::{SecureChannel, TransportError};
pub use host_store::{
    DEFAULT_LAN_PROBE_TIMEOUT, HostRecord, HostStore, HostStoreError, is_lan_address,
    is_tailscale_address, resolve_best_endpoint, select_endpoint_with_probe,
};
pub use mdns::{DiscoveredHost, MdnsError, discover_gamestream_hosts};
pub use nvhttp_client::{
    DEFAULT_HTTP_PORT, HostConnectivityReport, HostProbeResult, NvHttpClientError, PortCheckResult,
    fetch_server_info_http, parse_host_and_port, probe_host, test_host_connectivity,
};
pub use nvhttp_mtls::{
    ClientIdentity, LaunchResult, MtlsError, cancel_app_mtls, fetch_applist_mtls, launch_app_mtls,
    pair_with_host, unpair_host_mtls,
};
pub use pairing::{
    PairStepResponse, aes128_ecb_decrypt, aes128_ecb_encrypt, derive_pairing_aes_key, generate_pin,
    parse_pair_response, random_bytes_16,
};
pub use rtsp_client::{
    DEFAULT_RTSP_PORT, RtspClientError, RtspNegotiatedSession, perform_rtsp_handshake,
};
pub use wol::{build_wol_magic_packet, parse_mac_address, send_wol_packet};
