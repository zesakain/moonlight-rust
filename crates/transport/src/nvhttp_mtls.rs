//! Complete Rust HTTPS mTLS client, client X.509 identity manager, Sunshine 5-step pairing,
//! `/applist`, `/launch`, `/resume`, `/cancel`, and `/unpair` implementation.
//!
//! Replaces legacy Java `NvHTTP.java`, `PairingManager.java`, and `AndroidCryptoProvider.java`.

use std::fs;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use chacha20poly1305::aead::OsRng;
use moonlight_protocol::nvhttp::{NvAppInfo, NvHttpError, parse_app_list};
use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair};
use rsa::RsaPrivateKey;
use rsa::pkcs1v15::SigningKey;
use rsa::pkcs8::{DecodePrivateKey, EncodePrivateKey, LineEnding};
use rsa::signature::{SignatureEncoding, Signer};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, SignatureScheme, StreamOwned};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use thiserror::Error;

use crate::pairing::{
    aes128_ecb_decrypt, aes128_ecb_encrypt, derive_pairing_aes_key, parse_pair_response,
    random_bytes_16,
};

#[derive(Debug, Error)]
pub enum MtlsError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("TLS error: {0}")]
    Tls(#[from] rustls::Error),
    #[error("RSA / certificate error: {0}")]
    Crypto(String),
    #[error("HTTP error: {0}")]
    Http(String),
    #[error("XML parse error: {0}")]
    Xml(#[from] NvHttpError),
    #[error("pairing failed: {0}")]
    Pairing(String),
}

#[derive(Debug, Clone)]
pub struct ClientIdentity {
    pub unique_id: String,
    pub cert_pem: String,
    pub key_pem: String,
    pub cert_der: Vec<u8>,
}

impl ClientIdentity {
    /// Loads existing client identity (`client.crt`, `client.key`, `unique_id.txt`) from `dir`,
    /// or generates a fresh RSA-2048 X.509 self-signed identity compatible with Sunshine/Apollo.
    pub fn load_or_generate(dir: &Path) -> Result<Self, MtlsError> {
        fs::create_dir_all(dir)?;
        let cert_path = dir.join("client.crt");
        let key_path = dir.join("client.key");
        let uid_path = dir.join("unique_id.txt");

        if cert_path.exists() && key_path.exists() && uid_path.exists() {
            let cert_pem = fs::read_to_string(&cert_path)?;
            let key_pem = fs::read_to_string(&key_path)?;
            let unique_id = fs::read_to_string(&uid_path)?.trim().to_string();
            let cert_der = pem_to_first_der(&cert_pem)?;
            if !unique_id.is_empty() && !cert_der.is_empty() {
                return Ok(Self {
                    unique_id,
                    cert_pem,
                    key_pem,
                    cert_der,
                });
            }
        }

        let rsa_key = RsaPrivateKey::new(&mut OsRng, 2048)
            .map_err(|e| MtlsError::Crypto(format!("RSA-2048 keygen failed: {e}")))?;
        let key_pem = rsa_key
            .to_pkcs8_pem(LineEnding::LF)
            .map_err(|e| MtlsError::Crypto(format!("PKCS8 encode failed: {e}")))?
            .to_string();
        let key_pair = KeyPair::from_pem(&key_pem)
            .map_err(|e| MtlsError::Crypto(format!("rcgen KeyPair failed: {e}")))?;

        let mut params = CertificateParams::default();
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, "NVIDIA GameStream Client");
        params.distinguished_name = dn;
        let cert = params
            .self_signed(&key_pair)
            .map_err(|e| MtlsError::Crypto(format!("self-sign cert failed: {e}")))?;
        let cert_pem = cert.pem();
        let cert_der = cert.der().to_vec();

        let uid_bytes = random_bytes_16();
        let unique_id = hex::encode(&uid_bytes[..8]);

        fs::write(&cert_path, &cert_pem)?;
        fs::write(&key_path, &key_pem)?;
        fs::write(&uid_path, &unique_id)?;

        Ok(Self {
            unique_id,
            cert_pem,
            key_pem,
            cert_der,
        })
    }

    /// Signs `data` with RSA-SHA256 PKCS#1 v1.5 (required by Sunshine pairing step 4).
    pub fn sign_sha256(&self, data: &[u8]) -> Result<Vec<u8>, MtlsError> {
        let rsa_key = RsaPrivateKey::from_pkcs8_pem(&self.key_pem)
            .map_err(|e| MtlsError::Crypto(format!("PKCS8 decode failed: {e}")))?;
        let signing_key = SigningKey::<Sha256>::new(rsa_key);
        Ok(signing_key.sign(data).to_vec())
    }

    /// Extracts the X.509 certificate's trailing signature BIT STRING bytes (used in Sunshine pairing step 3).
    pub fn cert_signature_bytes(&self) -> Result<Vec<u8>, MtlsError> {
        extract_x509_signature(&self.cert_der)
    }

    fn build_rustls_config(&self) -> Result<Arc<ClientConfig>, MtlsError> {
        let mut cert_reader = std::io::BufReader::new(self.cert_pem.as_bytes());
        let certs: Vec<CertificateDer<'static>> = rustls_pemfile::certs(&mut cert_reader)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| MtlsError::Crypto(format!("parse client cert PEM: {e}")))?;

        let mut key_reader = std::io::BufReader::new(self.key_pem.as_bytes());
        let key: PrivateKeyDer<'static> = rustls_pemfile::private_key(&mut key_reader)
            .map_err(|e| MtlsError::Crypto(format!("parse client key PEM: {e}")))?
            .ok_or_else(|| MtlsError::Crypto("no private key in PEM".to_string()))?;

        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let config = ClientConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()?
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(SunshineSelfSignedVerifier))
            .with_client_auth_cert(certs, key)?;

        Ok(Arc::new(config))
    }
}

/// Accepts Sunshine / Apollo self-signed TLS certificates (which have no public CA chain).
#[derive(Debug)]
struct SunshineSelfSignedVerifier;

impl ServerCertVerifier for SunshineSelfSignedVerifier {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        #[allow(deprecated)]
        let provider = rustls::crypto::ring::default_provider();
        provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LaunchResult {
    pub rtsp_session_url: String,
}

/// Performs an HTTP/1.1 GET request (plain TCP, port `47989`).
pub fn http_get(host: &str, port: u16, path: &str, timeout: Duration) -> Result<String, MtlsError> {
    let addr = resolve_socket_addr(host, port)?;
    let mut stream = TcpStream::connect_timeout(&addr, timeout)?;
    stream.set_read_timeout(Some(timeout))?;
    stream.set_write_timeout(Some(timeout))?;
    send_http_get(&mut stream, host, port, path)
}

/// Performs an HTTPS mTLS GET request (port `47984`) authenticated with `identity`.
pub fn https_get_mtls(
    identity: &ClientIdentity,
    host: &str,
    https_port: u16,
    path: &str,
    timeout: Duration,
) -> Result<String, MtlsError> {
    let addr = resolve_socket_addr(host, https_port)?;
    let tcp = TcpStream::connect_timeout(&addr, timeout)?;
    tcp.set_read_timeout(Some(timeout))?;
    tcp.set_write_timeout(Some(timeout))?;

    let config = identity.build_rustls_config()?;
    let server_name = ServerName::try_from("sunshine.local")
        .map_err(|e| MtlsError::Crypto(format!("invalid SNI: {e}")))?;
    let conn = ClientConnection::new(config, server_name)?;
    let mut tls = StreamOwned::new(conn, tcp);
    send_http_get(&mut tls, host, https_port, path)
}

/// Executes the complete Sunshine / Apollo 5-step pairing handshake in pure Rust.
/// Returns the paired server's X.509 PEM certificate on success.
pub fn pair_with_host(
    identity: &ClientIdentity,
    host: &str,
    http_port: u16,
    https_port: u16,
    pin: &str,
    timeout: Duration,
) -> Result<String, MtlsError> {
    let salt = random_bytes_16();
    let aes_key = derive_pairing_aes_key(&salt, pin);
    let uid = &identity.unique_id;

    // Step 1: Exchange client cert and salt, receive server cert
    let cert_hex = hex::encode(identity.cert_pem.as_bytes());
    let salt_hex = hex::encode(salt);
    let step1_path = format!(
        "/pair?uniqueid={uid}&devicename=roth&updateState=1&phrase=getservercert&salt={salt_hex}&clientcert={cert_hex}"
    );
    let step1_xml = http_get(host, http_port, &step1_path, timeout)?;
    let step1 = parse_pair_response(&step1_xml);
    if !step1.paired {
        return Err(MtlsError::Pairing(
            "host rejected pairing step 1 (already in progress or denied)".to_string(),
        ));
    }
    let server_cert_hex = step1
        .plaincert_hex
        .ok_or_else(|| MtlsError::Pairing("missing <plaincert> in step 1".to_string()))?;
    let server_cert_bytes = hex::decode(&server_cert_hex)
        .map_err(|e| MtlsError::Pairing(format!("invalid server cert hex: {e}")))?;
    let server_cert_pem = String::from_utf8_lossy(&server_cert_bytes).into_owned();

    // Step 2: Send AES-encrypted random client challenge
    let client_challenge = random_bytes_16();
    let enc_challenge = aes128_ecb_encrypt(&aes_key, &client_challenge);
    let step2_path = format!(
        "/pair?uniqueid={uid}&devicename=roth&updateState=1&clientchallenge={}",
        hex::encode(&enc_challenge)
    );
    let step2_xml = http_get(host, http_port, &step2_path, timeout)?;
    let step2 = parse_pair_response(&step2_xml);
    if !step2.paired {
        return Err(MtlsError::Pairing(
            "wrong PIN or pairing rejected at step 2".to_string(),
        ));
    }
    let challenge_resp_hex = step2
        .challenge_response_hex
        .ok_or_else(|| MtlsError::Pairing("missing <challengeresponse>".to_string()))?;
    let challenge_resp_enc = hex::decode(&challenge_resp_hex)
        .map_err(|e| MtlsError::Pairing(format!("invalid challengeresponse hex: {e}")))?;
    let challenge_resp_dec = aes128_ecb_decrypt(&aes_key, &challenge_resp_enc)
        .ok_or_else(|| MtlsError::Pairing("failed to decrypt challengeresponse".to_string()))?;
    if challenge_resp_dec.len() < 48 {
        return Err(MtlsError::Pairing(
            "decrypted challengeresponse shorter than 48 bytes (wrong PIN?)".to_string(),
        ));
    }
    let server_challenge = &challenge_resp_dec[32..48];

    // Step 3: Send AES-encrypted SHA-256(server_challenge || client_cert_sig || client_secret)
    let client_secret = random_bytes_16();
    let client_sig = identity.cert_signature_bytes()?;
    let mut hasher = Sha256::new();
    hasher.update(server_challenge);
    hasher.update(&client_sig);
    hasher.update(client_secret);
    let challenge_hash = hasher.finalize();
    let enc_server_challenge_resp = aes128_ecb_encrypt(&aes_key, &challenge_hash);

    let step3_path = format!(
        "/pair?uniqueid={uid}&devicename=roth&updateState=1&serverchallengeresp={}",
        hex::encode(&enc_server_challenge_resp)
    );
    let step3_xml = http_get(host, http_port, &step3_path, timeout)?;
    let step3 = parse_pair_response(&step3_xml);
    if !step3.paired {
        return Err(MtlsError::Pairing("pairing failed at step 3".to_string()));
    }

    // Step 4: Send client_secret || RSA-SHA256(client_secret)
    let signed_secret = identity.sign_sha256(&client_secret)?;
    let mut client_pairing_secret = Vec::with_capacity(16 + signed_secret.len());
    client_pairing_secret.extend_from_slice(&client_secret);
    client_pairing_secret.extend_from_slice(&signed_secret);

    let step4_path = format!(
        "/pair?uniqueid={uid}&devicename=roth&updateState=1&clientpairingsecret={}",
        hex::encode(&client_pairing_secret)
    );
    let step4_xml = http_get(host, http_port, &step4_path, timeout)?;
    let step4 = parse_pair_response(&step4_xml);
    if !step4.paired {
        return Err(MtlsError::Pairing(
            "host rejected client pairing secret at step 4".to_string(),
        ));
    }

    // Step 5: Finalize pairing over HTTPS mTLS
    let step5_path =
        format!("/pair?uniqueid={uid}&devicename=roth&updateState=1&phrase=pairchallenge");
    let step5_xml = https_get_mtls(identity, host, https_port, &step5_path, timeout)?;
    let step5 = parse_pair_response(&step5_xml);
    if !step5.paired {
        return Err(MtlsError::Pairing(
            "HTTPS mTLS pairchallenge failed at step 5".to_string(),
        ));
    }

    Ok(server_cert_pem)
}

/// Fetches and parses `/applist` over HTTPS mTLS.
pub fn fetch_applist_mtls(
    identity: &ClientIdentity,
    host: &str,
    https_port: u16,
    timeout: Duration,
) -> Result<Vec<NvAppInfo>, MtlsError> {
    let path = format!("/applist?uniqueid={}", identity.unique_id);
    let xml = https_get_mtls(identity, host, https_port, &path, timeout)?;
    Ok(parse_app_list(&xml)?)
}

/// Launches or resumes an app on Sunshine/Apollo over HTTPS mTLS and returns the RTSP session URL.
#[allow(clippy::too_many_arguments)]
pub fn launch_app_mtls(
    identity: &ClientIdentity,
    host: &str,
    https_port: u16,
    app_id: u32,
    width: u32,
    height: u32,
    fps: u32,
    ri_key_hex: &str,
    ri_key_id: u32,
    local_audio: bool,
    resume: bool,
    timeout: Duration,
) -> Result<LaunchResult, MtlsError> {
    let verb = if resume { "resume" } else { "launch" };
    let local_audio_int = if local_audio { 1 } else { 0 };
    let path = format!(
        "/{verb}?uniqueid={}&appid={app_id}&mode={width}x{height}x{fps}&additionalStates=1&sops=0&rikey={ri_key_hex}&rikeyid={ri_key_id}&localAudioPlayMode={local_audio_int}&surroundAudioInfo=196610&remoteControllersBitmap=1&gcmap=1&gcpersist=0",
        identity.unique_id
    );
    let xml = https_get_mtls(identity, host, https_port, &path, timeout)?;
    let rtsp_url =
        extract_xml_tag(&xml, "sessionUrl0").unwrap_or_else(|| format!("rtsp://{host}:48010"));
    Ok(LaunchResult {
        rtsp_session_url: rtsp_url,
    })
}

/// Cancels (quits) the currently running app on Sunshine/Apollo over HTTPS mTLS.
pub fn cancel_app_mtls(
    identity: &ClientIdentity,
    host: &str,
    https_port: u16,
    timeout: Duration,
) -> Result<bool, MtlsError> {
    let path = format!("/cancel?uniqueid={}", identity.unique_id);
    let xml = https_get_mtls(identity, host, https_port, &path, timeout)?;
    Ok(extract_xml_tag(&xml, "cancel").as_deref() == Some("1"))
}

/// Unpairs this client from Sunshine/Apollo.
pub fn unpair_host_mtls(
    identity: &ClientIdentity,
    host: &str,
    http_port: u16,
    timeout: Duration,
) -> Result<bool, MtlsError> {
    let path = format!("/unpair?uniqueid={}", identity.unique_id);
    let xml = http_get(host, http_port, &path, timeout)?;
    Ok(xml.contains("status_code=\"200\""))
}

fn resolve_socket_addr(host: &str, port: u16) -> Result<std::net::SocketAddr, MtlsError> {
    format!("{host}:{port}")
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| {
            MtlsError::Io(std::io::Error::new(
                std::io::ErrorKind::NotFound,
                format!("failed to resolve {host}:{port}"),
            ))
        })
}

fn send_http_get<S: Read + Write>(
    stream: &mut S,
    host: &str,
    port: u16,
    path: &str,
) -> Result<String, MtlsError> {
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\nUser-Agent: MoonlightRust/0.1\r\n\r\n"
    );
    stream.write_all(req.as_bytes())?;
    stream.flush()?;

    let mut raw = Vec::new();
    let _ = stream.read_to_end(&mut raw);
    let text = String::from_utf8_lossy(&raw);
    let (headers, body) = text
        .split_once("\r\n\r\n")
        .ok_or_else(|| MtlsError::Http("missing HTTP header/body separator".to_string()))?;

    let is_chunked = headers.lines().any(|l| {
        l.to_ascii_lowercase()
            .contains("transfer-encoding: chunked")
    });
    if is_chunked {
        Ok(decode_chunked_body(body))
    } else {
        Ok(body.to_string())
    }
}

fn decode_chunked_body(body: &str) -> String {
    let mut out = String::new();
    let mut rest = body;
    while let Some((size_line, after_size)) = rest.split_once("\r\n") {
        let Ok(size) = usize::from_str_radix(size_line.trim(), 16) else {
            break;
        };
        if size == 0 || after_size.len() < size {
            break;
        }
        out.push_str(&after_size[..size]);
        rest = after_size[size..].trim_start_matches("\r\n");
    }
    out
}

fn pem_to_first_der(pem: &str) -> Result<Vec<u8>, MtlsError> {
    let mut reader = std::io::BufReader::new(pem.as_bytes());
    let cert = rustls_pemfile::certs(&mut reader)
        .next()
        .ok_or_else(|| MtlsError::Crypto("no CERTIFICATE block in PEM".to_string()))?
        .map_err(|e| MtlsError::Crypto(format!("PEM decode error: {e}")))?;
    Ok(cert.to_vec())
}

/// Extracts the raw signature bytes from a DER-encoded X.509 certificate:
/// `Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue BIT STRING }`.
fn extract_x509_signature(der: &[u8]) -> Result<Vec<u8>, MtlsError> {
    let (_, outer_content) = parse_der_tlv(der)?;
    let (tbs_len, _) = parse_der_tlv_with_total_len(outer_content)?;
    let after_tbs = &outer_content[tbs_len..];
    let (alg_len, _) = parse_der_tlv_with_total_len(after_tbs)?;
    let sig_tlv = &after_tbs[alg_len..];
    let (tag, sig_bits) = parse_der_tlv(sig_tlv)?;
    if tag != 0x03 || sig_bits.is_empty() {
        return Err(MtlsError::Crypto(
            "expected BIT STRING for X.509 signatureValue".to_string(),
        ));
    }
    // First byte of DER BIT STRING is the number of unused bits (0 for RSA signatures)
    Ok(sig_bits[1..].to_vec())
}

fn parse_der_tlv(input: &[u8]) -> Result<(u8, &[u8]), MtlsError> {
    let (_, (tag, content)) = parse_der_tlv_inner(input)?;
    Ok((tag, content))
}

fn parse_der_tlv_with_total_len(input: &[u8]) -> Result<(usize, &[u8]), MtlsError> {
    let (total, (_, content)) = parse_der_tlv_inner(input)?;
    Ok((total, content))
}

fn parse_der_tlv_inner(input: &[u8]) -> Result<(usize, (u8, &[u8])), MtlsError> {
    if input.len() < 2 {
        return Err(MtlsError::Crypto("truncated DER TLV".to_string()));
    }
    let tag = input[0];
    let len_byte = input[1];
    let (header_len, content_len) = if (len_byte & 0x80) == 0 {
        (2usize, len_byte as usize)
    } else {
        let num_bytes = (len_byte & 0x7F) as usize;
        if num_bytes == 0 || num_bytes > 4 || input.len() < 2 + num_bytes {
            return Err(MtlsError::Crypto("invalid DER length".to_string()));
        }
        let mut len = 0usize;
        for &b in &input[2..2 + num_bytes] {
            len = (len << 8) | (b as usize);
        }
        (2 + num_bytes, len)
    };
    let total = header_len + content_len;
    if total > input.len() {
        return Err(MtlsError::Crypto("DER TLV exceeds buffer".to_string()));
    }
    Ok((total, (tag, &input[header_len..total])))
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    Some(xml[start..end].trim().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_reloads_and_signs_with_rust_client_identity() {
        let dir = std::env::temp_dir().join("moonlight_rust_mtls_identity_test");
        let _ = fs::remove_dir_all(&dir);

        let id1 = ClientIdentity::load_or_generate(&dir).unwrap();
        assert_eq!(id1.unique_id.len(), 16);
        assert!(id1.cert_pem.contains("BEGIN CERTIFICATE"));
        assert!(id1.key_pem.contains("BEGIN PRIVATE KEY"));

        let sig = id1.cert_signature_bytes().unwrap();
        assert_eq!(sig.len(), 256); // RSA-2048 signature is 256 bytes

        let signed = id1.sign_sha256(b"sunshine-pairing-secret").unwrap();
        assert_eq!(signed.len(), 256);

        let id2 = ClientIdentity::load_or_generate(&dir).unwrap();
        assert_eq!(id1.unique_id, id2.unique_id);
        assert_eq!(id1.cert_pem, id2.cert_pem);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn decodes_http_chunked_transfer_encoding() {
        let chunked = "5\r\n<root\r\n8\r\n></root>\r\n0\r\n\r\n";
        assert_eq!(decode_chunked_body(chunked), "<root></root>");
    }
}
