//! Transport layer: authenticated ChaCha20-Poly1305 UDP framing for genuine Controller-Only mode,
//! Rust mDNS discovery, pairing primitives, NvHTTP host probing, and Wake-on-LAN.

pub mod controller_client;
pub mod crypto;
pub mod mdns;
pub mod nvhttp_client;
pub mod pairing;
pub mod wol;

pub use controller_client::ControllerOnlyClient;
pub use crypto::{SecureChannel, TransportError};
pub use mdns::{DiscoveredHost, MdnsError, discover_gamestream_hosts};
pub use nvhttp_client::{
    DEFAULT_HTTP_PORT, HostProbeResult, NvHttpClientError, fetch_server_info_http,
    parse_host_and_port, probe_host,
};
pub use pairing::{PairStepResponse, derive_pairing_aes_key, generate_pin, parse_pair_response};
pub use wol::{build_wol_magic_packet, parse_mac_address, send_wol_packet};
