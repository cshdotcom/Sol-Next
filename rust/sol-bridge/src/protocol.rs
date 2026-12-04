//! AEAD v2 end-to-end encrypted relay protocol client and SSRF-validated pairing helpers.
//!
//! Exclusively uses `sol_proto` v2 envelopes (`PROTOCOL_VERSION == 2`) with strict AAD binding
//! on `(version, room_id, direction, seq, boot_id)`. Legacy v1 envelopes are unconditionally
//! rejected (zero downgrade surface). All outbound relay URLs are validated through
//! `sol_safety::validate_outbound_url`.

use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD as B64URL};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use sol_proto::{
    PROTOCOL_VERSION, ProtoError, RelayDirection, RelayEnvelopeV2, RelayPollResp, RelayPushReq,
    derive_room_auth_token, is_safe_path_segment, open_envelope_v2, seal_envelope_v2,
};
use sol_safety::{SsrfError, validate_outbound_url};
use std::fmt;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

/// Maximum decrypted command JSON size accepted from mobile (2 MiB).
pub const MAX_CMD_PLAINTEXT_BYTES: usize = 2 * 1024 * 1024;
/// Maximum HTTP response body size accepted from the relay server (4 MiB).
pub const MAX_RELAY_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
/// Maximum allowed `cmd_id` byte length.
pub const MAX_CMD_ID_LEN: usize = 128;

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("protocol crypto/envelope error: {0}")]
    Proto(#[from] ProtoError),
    #[error("relay URL rejected by SSRF policy: {0}")]
    Ssrf(#[from] SsrfError),
    #[error("invalid shared secret: {0}")]
    InvalidSecret(String),
    #[error("invalid room id: {0}")]
    InvalidRoomId(String),
    #[error("invalid pairing URI: {0}")]
    InvalidPairingUri(String),
    #[error("invalid command payload: {0}")]
    InvalidPayload(String),
    #[error("relay payload exceeded limit ({limit} bytes)")]
    ResponseTooLarge { limit: usize },
    #[error("relay HTTP error {status}: {body}")]
    HttpStatus { status: u16, body: String },
    #[error("relay poll returned ok=false")]
    RelayRejected,
    #[error("HTTP transport error: {0}")]
    Transport(#[from] reqwest::Error),
    #[error("JSON serialization error: {0}")]
    Json(#[from] serde_json::Error),
}

/// 256-bit pre-shared room secret. Redacted in `Debug` output and automatically
/// zeroized on drop so key material never lingers in memory or logs.
#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct SecretKey([u8; 32]);

impl SecretKey {
    pub fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }

    pub fn from_hex(raw: &str) -> Result<Self, ProtocolError> {
        let trimmed = raw.trim();
        let mut decoded = hex::decode(trimmed)
            .map_err(|e| ProtocolError::InvalidSecret(format!("invalid hex: {e}")))?;
        if decoded.len() != 32 {
            let len = decoded.len();
            decoded.zeroize();
            return Err(ProtocolError::InvalidSecret(format!(
                "expected 32 bytes (64 hex chars), got {len} bytes",
            )));
        }
        let mut key = [0u8; 32];
        key.copy_from_slice(&decoded);
        decoded.zeroize();
        Ok(Self(key))
    }

    pub fn from_base64url(raw: &str) -> Result<Self, ProtocolError> {
        let mut decoded = B64URL
            .decode(raw.trim().as_bytes())
            .map_err(|e| ProtocolError::InvalidSecret(format!("invalid base64url: {e}")))?;
        if decoded.len() != 32 {
            let len = decoded.len();
            decoded.zeroize();
            return Err(ProtocolError::InvalidSecret(format!(
                "expected 32 bytes, got {len} bytes",
            )));
        }
        let mut key = [0u8; 32];
        key.copy_from_slice(&decoded);
        decoded.zeroize();
        Ok(Self(key))
    }

    pub fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }
}

impl fmt::Debug for SecretKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SecretKey([REDACTED])")
    }
}

/// Supported structured desktop bridge actions.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum BridgeAction {
    Status,
    ListFiles,
    ReadFile,
    WriteFile,
    GitStatus,
    GitDiff,
    RunCommand,
}

/// Typed command sent from mobile to desktop inside a `MobileToDesktop` AEAD v2 envelope.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct BridgeCmd {
    pub cmd_id: String,
    pub action: BridgeAction,
    #[serde(default)]
    pub args: Vec<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub timeout_ms: Option<u64>,
}

/// Typed result sent from desktop to mobile inside a `DesktopToMobile` AEAD v2 envelope.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct BridgeEvent {
    pub cmd_id: String,
    pub ok: bool,
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub truncated: bool,
}

impl BridgeEvent {
    pub fn success(cmd_id: impl Into<String>, stdout: String, truncated: bool) -> Self {
        Self {
            cmd_id: cmd_id.into(),
            ok: true,
            exit_code: 0,
            stdout,
            stderr: String::new(),
            truncated,
        }
    }

    pub fn failure(cmd_id: impl Into<String>, exit_code: i32, stderr: impl Into<String>) -> Self {
        Self {
            cmd_id: cmd_id.into(),
            ok: false,
            exit_code,
            stdout: String::new(),
            stderr: stderr.into(),
            truncated: false,
        }
    }
}

/// Parsed and SSRF-validated v2 pairing configuration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairingConfig {
    pub relay_url: String,
    pub room_id: String,
    pub secret: SecretKey,
}

/// Validates a room identifier against strict path-segment rules (prevents injection/traversal).
pub fn validate_room_id(room_id: &str) -> Result<(), ProtocolError> {
    let trimmed = room_id.trim();
    if trimmed.len() < 3 || !is_safe_path_segment(trimmed) || trimmed != room_id {
        return Err(ProtocolError::InvalidRoomId(format!(
            "room id must be 3..=128 safe ASCII characters ([A-Za-z0-9._-]): '{room_id}'"
        )));
    }
    Ok(())
}

/// Validates and normalizes an outbound relay URL via `sol_safety::validate_outbound_url`.
pub fn validate_relay_url(relay_url: &str, allow_loopback: bool) -> Result<String, ProtocolError> {
    let parsed = validate_outbound_url(relay_url, allow_loopback)?;
    Ok(parsed.as_str().trim_end_matches('/').to_string())
}

/// Parses and validates a `solbridge://v2?relay=...&room=...&secret=...` pairing URI.
///
/// Rejects v1 pairing links and validates the embedded `relay` URL against SSRF rules.
pub fn parse_pairing_uri(uri: &str, allow_loopback: bool) -> Result<PairingConfig, ProtocolError> {
    let parsed = Url::parse(uri.trim())
        .map_err(|e| ProtocolError::InvalidPairingUri(format!("malformed URI: {e}")))?;

    if parsed.scheme() != "solbridge" {
        return Err(ProtocolError::InvalidPairingUri(format!(
            "unsupported scheme '{}'; expected 'solbridge'",
            parsed.scheme()
        )));
    }

    let version_host = parsed.host_str().unwrap_or_default();
    if version_host != "v2" {
        return Err(ProtocolError::InvalidPairingUri(format!(
            "unsupported pairing version '{version_host}'; v2 required (v1 downgrade rejected)"
        )));
    }

    let mut relay_raw: Option<String> = None;
    let mut room_raw: Option<String> = None;
    let mut secret_hex: Option<String> = None;
    let mut secret_b64: Option<String> = None;

    for (k, v) in parsed.query_pairs() {
        match k.as_ref() {
            "relay" => relay_raw = Some(v.into_owned()),
            "room" | "room_id" => room_raw = Some(v.into_owned()),
            "secret_hex" | "secret" => secret_hex = Some(v.into_owned()),
            "key" => secret_b64 = Some(v.into_owned()),
            _ => {}
        }
    }

    let relay_raw = relay_raw
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| ProtocolError::InvalidPairingUri("missing 'relay' parameter".into()))?;
    let relay_url = validate_relay_url(&relay_raw, allow_loopback)?;

    let room_id = room_raw
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| ProtocolError::InvalidPairingUri("missing 'room' parameter".into()))?;
    validate_room_id(&room_id)?;

    let secret = if let Some(h) = secret_hex {
        SecretKey::from_hex(&h)?
    } else if let Some(b) = secret_b64 {
        SecretKey::from_base64url(&b)?
    } else {
        return Err(ProtocolError::InvalidPairingUri(
            "missing 'secret_hex' or 'key' parameter".into(),
        ));
    };

    Ok(PairingConfig {
        relay_url,
        room_id,
        secret,
    })
}

/// Decrypts and authenticates an incoming `MobileToDesktop` AEAD v2 envelope into a [`BridgeCmd`].
///
/// Unconditionally rejects v1 envelopes, wrong-direction reflections, room mismatches,
/// and tampered AAD/sequence fields.
pub fn open_desktop_command(
    secret: &SecretKey,
    expected_room_id: &str,
    envelope: &RelayEnvelopeV2,
) -> Result<BridgeCmd, ProtocolError> {
    if envelope.v != PROTOCOL_VERSION {
        return Err(ProtocolError::Proto(ProtoError::VersionMismatch(envelope.v)));
    }
    let plaintext = open_envelope_v2(
        secret.as_bytes(),
        expected_room_id,
        RelayDirection::MobileToDesktop,
        envelope,
    )?;
    if plaintext.len() > MAX_CMD_PLAINTEXT_BYTES {
        return Err(ProtocolError::InvalidPayload(format!(
            "command plaintext too large ({} > {MAX_CMD_PLAINTEXT_BYTES} bytes)",
            plaintext.len()
        )));
    }
    let cmd: BridgeCmd = serde_json::from_slice(&plaintext)?;
    if cmd.cmd_id.trim().is_empty() || cmd.cmd_id.len() > MAX_CMD_ID_LEN {
        return Err(ProtocolError::InvalidPayload(
            "cmd_id must be 1..=128 non-whitespace bytes".into(),
        ));
    }
    Ok(cmd)
}

/// Encrypts a [`BridgeEvent`] into a `DesktopToMobile` AEAD v2 envelope.
pub fn seal_desktop_event(
    secret: &SecretKey,
    room_id: &str,
    seq: u64,
    boot_id: &str,
    ts_ms: i64,
    event: &BridgeEvent,
) -> Result<RelayEnvelopeV2, ProtocolError> {
    let plaintext = serde_json::to_vec(event)?;
    let envelope = seal_envelope_v2(
        secret.as_bytes(),
        room_id,
        RelayDirection::DesktopToMobile,
        seq,
        boot_id,
        ts_ms,
        &plaintext,
    )?;
    Ok(envelope)
}

/// Wraps a sealed v2 envelope in an authenticated [`RelayPushReq`] using the domain-separated
/// room authentication MAC (`derive_room_auth_token`).
pub fn build_push_request(
    secret: &SecretKey,
    room_id: &str,
    envelope: RelayEnvelopeV2,
) -> RelayPushReq {
    let room_auth_mac = derive_room_auth_token(secret.as_bytes(), room_id);
    RelayPushReq {
        room_id: room_id.to_string(),
        room_auth_mac,
        envelope,
    }
}

/// Returns current UNIX timestamp in milliseconds.
pub fn now_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// HTTP client for communicating with the zero-knowledge relay server.
#[derive(Debug, Clone)]
pub struct RelayClient {
    http: reqwest::Client,
    base_url: String,
    room_id: String,
    room_auth_mac: String,
    request_timeout: Duration,
}

impl RelayClient {
    /// Creates a new SSRF-validated relay client with redirects disabled (fail-closed)
    /// using the default long-poll timeout alignment.
    pub fn new(
        relay_url: &str,
        allow_loopback: bool,
        room_id: &str,
        secret: &SecretKey,
    ) -> Result<Self, ProtocolError> {
        Self::new_with_poll_wait(relay_url, allow_loopback, room_id, secret, 20)
    }

    /// Creates a new SSRF-validated relay client whose HTTP timeout is aligned to
    /// `(poll_wait_secs + 15).max(35)` seconds so long-polls up to 60s never time out early.
    pub fn new_with_poll_wait(
        relay_url: &str,
        allow_loopback: bool,
        room_id: &str,
        secret: &SecretKey,
        poll_wait_secs: u64,
    ) -> Result<Self, ProtocolError> {
        let base_url = validate_relay_url(relay_url, allow_loopback)?;
        validate_room_id(room_id)?;
        let room_auth_mac = derive_room_auth_token(secret.as_bytes(), room_id);
        let timeout_secs = poll_wait_secs.min(60).saturating_add(15).max(35);
        let request_timeout = Duration::from_secs(timeout_secs);

        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(10))
            .timeout(request_timeout)
            .build()?;

        Ok(Self {
            http,
            base_url,
            room_id: room_id.to_string(),
            room_auth_mac,
            request_timeout,
        })
    }

    pub fn request_timeout(&self) -> Duration {
        self.request_timeout
    }

    pub fn base_url(&self) -> &str {
        &self.base_url
    }

    pub fn room_id(&self) -> &str {
        &self.room_id
    }

    pub fn room_auth_mac(&self) -> &str {
        &self.room_auth_mac
    }

    /// Long-polls the relay for pending `MobileToDesktop` envelopes after `since`.
    pub async fn poll(&self, since: u64, wait_secs: u64) -> Result<RelayPollResp, ProtocolError> {
        let mut url = Url::parse(&format!("{}/poll", self.base_url))
            .map_err(|e| ProtocolError::Ssrf(SsrfError::InvalidUrl(e.to_string())))?;
        let since_str = since.to_string();
        let wait_str = wait_secs.clamp(0, 60).to_string();
        url.query_pairs_mut()
            .append_pair("room_id", &self.room_id)
            .append_pair("dir", "mobile_to_desktop")
            .append_pair("since", &since_str)
            .append_pair("wait", &wait_str);

        let mut resp = self
            .http
            .get(url)
            .header("X-Room-Auth", &self.room_auth_mac)
            .send()
            .await?;

        let status = resp.status();
        let mut body = Vec::new();
        while let Some(chunk) = resp.chunk().await? {
            if body.len().saturating_add(chunk.len()) > MAX_RELAY_RESPONSE_BYTES {
                return Err(ProtocolError::ResponseTooLarge {
                    limit: MAX_RELAY_RESPONSE_BYTES,
                });
            }
            body.extend_from_slice(&chunk);
        }

        if !status.is_success() {
            let preview = String::from_utf8_lossy(&body[..body.len().min(512)]).into_owned();
            return Err(ProtocolError::HttpStatus {
                status: status.as_u16(),
                body: preview,
            });
        }

        let parsed: RelayPollResp = serde_json::from_slice(&body)?;
        if !parsed.ok {
            return Err(ProtocolError::RelayRejected);
        }
        Ok(parsed)
    }

    /// Pushes an authenticated [`RelayPushReq`] carrying a `DesktopToMobile` v2 envelope.
    pub async fn push(&self, req: &RelayPushReq) -> Result<(), ProtocolError> {
        let url = format!("{}/push", self.base_url);
        let resp = self
            .http
            .post(url)
            .header("X-Room-Auth", &self.room_auth_mac)
            .json(req)
            .send()
            .await?;

        let status = resp.status();
        if !status.is_success() {
            let text = resp.text().await.unwrap_or_default();
            let preview: String = text.chars().take(512).collect();
            return Err(ProtocolError::HttpStatus {
                status: status.as_u16(),
                body: preview,
            });
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_secret() -> SecretKey {
        SecretKey::from_bytes([0x5Au8; 32])
    }

    #[test]
    fn aead_v2_roundtrip_and_strict_rejection_of_v1_reflection_and_tampering() {
        let secret = test_secret();
        let room = "room_test_01";
        let cmd = BridgeCmd {
            cmd_id: "cmd-42".into(),
            action: BridgeAction::GitStatus,
            args: vec![],
            cwd: None,
            timeout_ms: Some(5000),
        };
        let cmd_bytes = serde_json::to_vec(&cmd).unwrap();

        // Mobile -> Desktop envelope
        let m2d = seal_envelope_v2(
            secret.as_bytes(),
            room,
            RelayDirection::MobileToDesktop,
            7,
            "boot-1",
            1_700_000_000_000,
            &cmd_bytes,
        )
        .unwrap();

        // Valid decrypt roundtrip
        let decoded = open_desktop_command(&secret, room, &m2d).unwrap();
        assert_eq!(decoded, cmd);

        // Downgrade to v1 MUST be rejected
        let mut v1_env = m2d.clone();
        v1_env.v = 1;
        let err = open_desktop_command(&secret, room, &v1_env).unwrap_err();
        assert!(matches!(
            err,
            ProtocolError::Proto(ProtoError::VersionMismatch(1))
        ));

        // Tampered seq MUST fail AAD authentication
        let mut tampered_seq = m2d.clone();
        tampered_seq.seq = 8;
        assert!(open_desktop_command(&secret, room, &tampered_seq).is_err());

        // Tampered boot_id MUST fail AAD authentication
        let mut tampered_boot = m2d.clone();
        tampered_boot.boot_id = "boot-999".into();
        assert!(open_desktop_command(&secret, room, &tampered_boot).is_err());

        // Wrong room_id MUST fail
        assert!(open_desktop_command(&secret, "room_other", &m2d).is_err());

        // Desktop -> Mobile encrypt roundtrip
        let event = BridgeEvent::success("cmd-42", "## main\n".into(), false);
        let d2m = seal_desktop_event(
            &secret,
            room,
            1,
            "boot-1",
            1_700_000_000_500,
            &event,
        )
        .unwrap();
        assert_eq!(d2m.v, PROTOCOL_VERSION);
        assert_eq!(d2m.dir, RelayDirection::DesktopToMobile);

        // Reflection attack: feeding DesktopToMobile back into desktop command opener MUST fail
        assert!(open_desktop_command(&secret, room, &d2m).is_err());

        // Mobile opens DesktopToMobile cleanly
        let opened_event_bytes = open_envelope_v2(
            secret.as_bytes(),
            room,
            RelayDirection::DesktopToMobile,
            &d2m,
        )
        .unwrap();
        let opened_event: BridgeEvent = serde_json::from_slice(&opened_event_bytes).unwrap();
        assert_eq!(opened_event, event);

        // Push request uses domain-separated room auth MAC
        let push_req = build_push_request(&secret, room, d2m);
        assert_eq!(
            push_req.room_auth_mac,
            derive_room_auth_token(secret.as_bytes(), room)
        );
    }

    #[test]
    fn relay_and_pairing_urls_block_ssrf_and_v1_downgrade() {
        // Legitimate HTTPS public relay allowed
        assert_eq!(
            validate_relay_url("https://relay.sol-next.example/v1/bridge/", false).unwrap(),
            "https://relay.sol-next.example/v1/bridge"
        );

        // Plain HTTP non-loopback rejected
        assert!(validate_relay_url("http://relay.sol-next.example/v1/bridge", false).is_err());
        assert!(validate_relay_url("http://relay.sol-next.example/v1/bridge", true).is_err());

        // Loopback rejected unless explicitly allowed
        assert!(validate_relay_url("http://127.0.0.1:8080/bridge", false).is_err());
        assert!(validate_relay_url("http://127.0.0.1:8080/bridge", true).is_ok());

        // Private / metadata / IPv4-mapped IPv6 blocked even with allow_loopback=true
        assert!(validate_relay_url("https://169.254.169.254/latest/meta-data", true).is_err());
        assert!(validate_relay_url("https://192.168.1.1/relay", true).is_err());
        assert!(validate_relay_url("https://[::ffff:127.0.0.1]/relay", true).is_err());
        assert!(validate_relay_url("https://metadata.google.internal/v1", true).is_err());

        let secret_hex = hex::encode([0x11u8; 32]);
        // Valid v2 pairing URI
        let ok_uri = format!(
            "solbridge://v2?relay=https%3A%2F%2Frelay.example.com%2Fv1&room=room_abc&secret_hex={secret_hex}"
        );
        let cfg = parse_pairing_uri(&ok_uri, false).unwrap();
        assert_eq!(cfg.relay_url, "https://relay.example.com/v1");
        assert_eq!(cfg.room_id, "room_abc");

        // v1 pairing URI rejected
        let v1_uri = format!(
            "solbridge://v1?relay=https%3A%2F%2Frelay.example.com%2Fv1&room=room_abc&secret_hex={secret_hex}"
        );
        assert!(parse_pairing_uri(&v1_uri, false).is_err());

        // Pairing URI pointing to cloud metadata SSRF rejected
        let ssrf_uri = format!(
            "solbridge://v2?relay=https%3A%2F%2F169.254.169.254%2Flatest&room=room_abc&secret_hex={secret_hex}"
        );
        assert!(parse_pairing_uri(&ssrf_uri, false).is_err());
    }

    #[test]
    fn secret_key_debug_is_redacted_and_zeroizes() {
        let mut key = test_secret();
        let dbg = format!("{key:?}");
        assert!(!dbg.contains("5a"));
        assert!(!dbg.contains("90"));
        assert!(dbg.contains("REDACTED"));
        key.zeroize();
        assert_eq!(key.as_bytes(), &[0u8; 32]);
    }

    #[test]
    fn relay_client_timeout_aligns_with_poll_wait() {
        let secret = test_secret();
        let c_short =
            RelayClient::new_with_poll_wait("https://relay.example.com/v1", false, "room_1", &secret, 5)
                .unwrap();
        assert_eq!(c_short.request_timeout(), Duration::from_secs(35));

        let c_long = RelayClient::new_with_poll_wait(
            "https://relay.example.com/v1",
            false,
            "room_1",
            &secret,
            60,
        )
        .unwrap();
        assert_eq!(c_long.request_timeout(), Duration::from_secs(75));
    }
}
