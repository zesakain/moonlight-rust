//! Transport layer: authenticated ChaCha20-Poly1305 UDP framing for genuine Controller-Only mode
//! and Rust Wake-on-LAN magic packet transmission.

pub mod controller_client;
pub mod crypto;
pub mod nvhttp_client;
pub mod wol;

pub use controller_client::ControllerOnlyClient;
pub use crypto::{SecureChannel, TransportError};
pub use nvhttp_client::{NvHttpClientError, fetch_server_info_http};
pub use wol::{build_wol_magic_packet, parse_mac_address, send_wol_packet};
