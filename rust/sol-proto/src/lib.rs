//! `sol-proto` — Single Source of Truth for Sol Next vNext across:
//! - `sol-server` (Rust VPS Backend)
//! - `sol-bridge` (Rust Desktop Remote Coding Bridge)
//! - `sol-grounding` / `sol-safety` / `sol-kernel` (Android Native Core)
//!
//! Compile-time DTO, Schema validation, OTA integrity, and AEAD v2 E2EE Relay Envelope.

use aes_gcm::{
    Aes256Gcm, Nonce,
    aead::{Aead, KeyInit, Payload},
};
use base64::{Engine as _, engine::general_purpose::STANDARD as B64};
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use thiserror::Error;
use zeroize::Zeroize;

pub type HmacSha256 = Hmac<Sha256>;

pub const PROTOCOL_VERSION: u8 = 2;
pub const MAX_PLUGIN_NAME_LEN: usize = 64;
pub const MAX_PLUGIN_TAGLINE_LEN: usize = 140;
pub const MAX_PLUGIN_DESC_LEN: usize = 2000;
pub const MAX_PLUGIN_RULE_LEN: usize = 4000;
pub const MAX_POST_CONTENT_LEN: usize = 1500;
pub const MAX_TAGS_PER_POST: usize = 8;
pub const MAX_TAG_LEN: usize = 32;
pub const MAX_PERMISSIONS_PER_PLUGIN: usize = 16;
pub const MAX_PERMISSION_LEN: usize = 64;
pub const MAX_SLASH_COMMANDS: usize = 8;
pub const MAX_SLASH_COMMAND_LEN: usize = 48;
pub const MAX_QUICK_ACTIONS: usize = 8;
pub const MAX_QUICK_ACTION_LABEL_LEN: usize = 48;
pub const MAX_QUICK_ACTION_PROMPT_LEN: usize = 512;
pub const MAX_PLUGIN_MANIFEST_SERIALIZED_BYTES: usize = 32 * 1024;
pub const MAX_EMBEDDED_CARD_ID_LEN: usize = 80;
pub const MAX_EMBEDDED_CARD_TAGLINE_LEN: usize = 240;
pub const MAX_EMBEDDED_CARD_ICON_EMOJI_LEN: usize = 16;
pub const MAX_EMBEDDED_CARD_BRAND_ID_LEN: usize = 64;

#[derive(Debug, Error)]
pub enum ProtoError {
    #[error("validation error: {0}")]
    Validation(String),
    #[error("crypto error: {0}")]
    Crypto(String),
    #[error("replay rejected: seq={0}, highest={1}")]
    ReplayRejected(u64, u64),
    #[error("protocol version mismatch: expected v2, got v{0}")]
    VersionMismatch(u8),
}

// ---------------------------------------------------------------------------
// 1. Auth DTOs (100% compatible with Android client)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegisterReq {
    pub identifier: String,
    #[serde(default = "default_country_code")]
    pub country_code: String,
    pub password: String,
    #[serde(default)]
    pub display_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LoginReq {
    pub identifier: String,
    #[serde(default = "default_country_code")]
    pub country_code: String,
    pub password: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateProfileReq {
    pub display_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChangePasswordReq {
    pub old_password: String,
    pub new_password: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeleteAccountReq {
    #[serde(default)]
    pub password: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GoogleIdTokenReq {
    pub id_token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GithubTokenReq {
    pub access_token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UserPayload {
    pub ok: bool,
    pub uid: String,
    pub provider: String,
    pub identifier: String,
    pub identifier_type: String,
    pub display_name: String,
    pub phone_masked: String,
    pub email: String,
    pub plan: String,
    pub entitlements: Vec<String>,
    #[serde(default)]
    pub has_password: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expires_at_ms: Option<i64>,
}

fn default_country_code() -> String {
    "+86".to_string()
}

// ---------------------------------------------------------------------------
// 2. Open Plugin Plaza DTOs (Strict Typed Validation)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PluginQuickActionDto {
    pub label: String,
    pub prompt: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PluginManifestDto {
    pub id: String,
    pub name: String,
    pub tagline: String,
    #[serde(default)]
    pub description: String,
    #[serde(default = "default_plugin_version")]
    pub version: String,
    #[serde(default)]
    pub author_name: String,
    #[serde(default)]
    pub author_handle: String,
    #[serde(default = "default_category")]
    pub category: String,
    #[serde(default = "default_kind")]
    pub kind: String,
    #[serde(default = "default_emoji")]
    pub icon_emoji: String,
    #[serde(default)]
    pub brand_id: String,
    #[serde(default)]
    pub repo_url: String,
    #[serde(default)]
    pub mcp_endpoint_url: String,
    #[serde(default)]
    pub permissions: Vec<String>,
    #[serde(default)]
    pub slash_commands: Vec<String>,
    #[serde(default)]
    pub system_prompt_rule: String,
    #[serde(default)]
    pub quick_actions: Vec<PluginQuickActionDto>,
    #[serde(default)]
    pub downloads: i64,
    #[serde(default)]
    pub stars: i64,
    #[serde(default)]
    pub verified: bool,
    #[serde(default)]
    pub owner_uid: String,
    #[serde(default)]
    pub created_at_ms: i64,
}

fn default_plugin_version() -> String {
    "1.0.0".to_string()
}
fn default_category() -> String {
    "productivity".to_string()
}
fn default_kind() -> String {
    "skill_pack".to_string()
}
fn default_emoji() -> String {
    "🧩".to_string()
}

impl PluginManifestDto {
    pub fn validate_submission(&self) -> Result<(), ProtoError> {
        let id = self.id.trim();
        if id.len() < 3
            || id.len() > 64
            || id.contains("..")
            || id.ends_with('.')
            || !id.bytes().next().is_some_and(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
            || !id
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'_' | b'-'))
        {
            return Err(ProtoError::Validation(
                "invalid plugin id (must match [a-z0-9][a-z0-9._-]{2,63} without '..')".into(),
            ));
        }
        let name = self.name.trim();
        if name.is_empty() || name.chars().count() > MAX_PLUGIN_NAME_LEN {
            return Err(ProtoError::Validation("invalid plugin name length".into()));
        }
        let tagline = self.tagline.trim();
        if tagline.is_empty() || tagline.chars().count() > MAX_PLUGIN_TAGLINE_LEN {
            return Err(ProtoError::Validation("invalid plugin tagline length".into()));
        }
        if self.description.chars().count() > MAX_PLUGIN_DESC_LEN {
            return Err(ProtoError::Validation("description too long".into()));
        }
        if self.system_prompt_rule.chars().count() > MAX_PLUGIN_RULE_LEN {
            return Err(ProtoError::Validation("systemPromptRule too long".into()));
        }
        if self.permissions.len() > MAX_PERMISSIONS_PER_PLUGIN {
            return Err(ProtoError::Validation("too many permissions".into()));
        }
        for perm in &self.permissions {
            if perm.trim().is_empty() || perm.chars().count() > MAX_PERMISSION_LEN {
                return Err(ProtoError::Validation(
                    "permission entry must be 1..64 chars".into(),
                ));
            }
        }
        if self.slash_commands.len() > MAX_SLASH_COMMANDS {
            return Err(ProtoError::Validation("too many slashCommands".into()));
        }
        for cmd in &self.slash_commands {
            if cmd.trim().is_empty() || cmd.chars().count() > MAX_SLASH_COMMAND_LEN {
                return Err(ProtoError::Validation(
                    "slashCommand entry must be 1..48 chars".into(),
                ));
            }
        }
        if self.quick_actions.len() > MAX_QUICK_ACTIONS {
            return Err(ProtoError::Validation("too many quickActions".into()));
        }
        for qa in &self.quick_actions {
            if qa.label.trim().is_empty() || qa.label.chars().count() > MAX_QUICK_ACTION_LABEL_LEN {
                return Err(ProtoError::Validation(
                    "quickAction label must be 1..48 chars".into(),
                ));
            }
            if qa.prompt.trim().is_empty()
                || qa.prompt.chars().count() > MAX_QUICK_ACTION_PROMPT_LEN
            {
                return Err(ProtoError::Validation(
                    "quickAction prompt must be 1..512 chars".into(),
                ));
            }
        }
        let has_capability = !self.system_prompt_rule.trim().is_empty()
            || !self.mcp_endpoint_url.trim().is_empty()
            || !self.quick_actions.is_empty();
        if !has_capability {
            return Err(ProtoError::Validation(
                "plugin must define systemPromptRule, mcpEndpointUrl, or quickActions".into(),
            ));
        }
        if !self.mcp_endpoint_url.trim().is_empty() && !self.mcp_endpoint_url.trim().starts_with("https://") {
            return Err(ProtoError::Validation("mcpEndpointUrl must use https://".into()));
        }
        if !self.repo_url.trim().is_empty() && !self.repo_url.trim().starts_with("https://") {
            return Err(ProtoError::Validation("repoUrl must use https://".into()));
        }
        let serialized_len = serde_json::to_vec(self)
            .map_err(|e| ProtoError::Validation(format!("manifest serialization failed: {e}")))?
            .len();
        if serialized_len > MAX_PLUGIN_MANIFEST_SERIALIZED_BYTES {
            return Err(ProtoError::Validation(
                "plugin manifest exceeds 32 KiB serialized size limit".into(),
            ));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// 3. Global Social Square DTOs (Zero Forged Author / Typed Cards)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct EmbeddedPluginCardDto {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub tagline: String,
    #[serde(default)]
    pub icon_emoji: String,
    #[serde(default)]
    pub brand_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SocialPostDto {
    pub id: String,
    pub author_uid: String,
    pub author_name: String,
    pub author_handle: String,
    #[serde(default)]
    pub author_bio: String,
    #[serde(default)]
    pub author_verified: bool,
    #[serde(default)]
    pub author_badge: String,
    pub content: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub plugin_card: Option<EmbeddedPluginCardDto>,
    #[serde(default)]
    pub parent_post_id: String,
    #[serde(default)]
    pub like_count: i64,
    #[serde(default)]
    pub repost_count: i64,
    #[serde(default)]
    pub reply_count: i64,
    #[serde(default)]
    pub liked_by_me: bool,
    #[serde(default)]
    pub reposted_by_me: bool,
    #[serde(default)]
    pub following_author: bool,
    pub created_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreatePostReq {
    pub content: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub plugin_card: Option<EmbeddedPluginCardDto>,
    #[serde(default)]
    pub parent_post_id: String,
    #[serde(default)]
    pub author_handle: String,
    #[serde(default)]
    pub author_bio: String,
}

impl CreatePostReq {
    pub fn validate(&self) -> Result<(), ProtoError> {
        let text = self.content.trim();
        if text.is_empty() || text.chars().count() > MAX_POST_CONTENT_LEN {
            return Err(ProtoError::Validation("post content must be 1..1500 chars".into()));
        }
        if self.tags.len() > MAX_TAGS_PER_POST {
            return Err(ProtoError::Validation("too many tags (max 8)".into()));
        }
        for t in &self.tags {
            if t.chars().count() > MAX_TAG_LEN {
                return Err(ProtoError::Validation("tag too long".into()));
            }
        }
        if let Some(card) = &self.plugin_card
            && (card.id.trim().is_empty()
                || card.id.chars().count() > MAX_EMBEDDED_CARD_ID_LEN
                || card.name.trim().is_empty()
                || card.name.chars().count() > 64
                || card.tagline.chars().count() > MAX_EMBEDDED_CARD_TAGLINE_LEN
                || card.icon_emoji.chars().count() > MAX_EMBEDDED_CARD_ICON_EMOJI_LEN
                || card.brand_id.chars().count() > MAX_EMBEDDED_CARD_BRAND_ID_LEN)
        {
            return Err(ProtoError::Validation("invalid embedded pluginCard".into()));
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FollowReq {
    pub target_uid: String,
    #[serde(default = "default_true")]
    pub follow: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BumpFriendReq {
    pub peer_uid: String,
    #[serde(default = "default_via")]
    pub via: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReportReq {
    pub post_id: String,
    #[serde(default)]
    pub reason: String,
}

fn default_true() -> bool {
    true
}
fn default_via() -> String {
    "ble".to_string()
}

// ---------------------------------------------------------------------------
// 4. OTA Manifest & Path Containment Validation
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaLatestManifest {
    pub tag: String,
    pub version_name: String,
    pub version_code: u64,
    pub arm64_url: String,
    pub arm64_sha256: String,
    pub arm64_size_bytes: u64,
    #[serde(default)]
    pub arm64_github_url: String,
    pub universal_url: String,
    pub universal_sha256: String,
    pub universal_size_bytes: u64,
    #[serde(default)]
    pub universal_github_url: String,
    pub notes: String,
    #[serde(default)]
    pub mirrors: Vec<String>,
    #[serde(default)]
    pub universal_mirrors: Vec<String>,
    #[serde(default)]
    pub website: String,
}

/// Strict allowlist for OTA path segments: prevents `..`, `/`, `\`, NUL, and control chars.
pub fn is_safe_path_segment(seg: &str) -> bool {
    !seg.is_empty()
        && seg.len() <= 128
        && seg != "."
        && seg != ".."
        && !seg.contains("..")
        && seg
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

/// Strict 64-hex SHA-256 format verification (fail-closed, never accepts blank digests!).
pub fn is_valid_sha256_hex(digest: &str) -> bool {
    digest.len() == 64 && digest.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Monotonic OTA comparison: strictly requires `remote_version_code > current_version_code`
/// when `current_version_code >= 1000` (prevents legacy `9.5.4` downgrade loops!).
pub fn is_ota_update_newer(
    current_version_code: u64,
    remote_version_code: u64,
) -> bool {
    remote_version_code > current_version_code
}

// ---------------------------------------------------------------------------
// 5. AEAD v2 End-to-End Encrypted Desktop Relay Protocol + ReplayWindow<64>
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RelayDirection {
    MobileToDesktop,
    DesktopToMobile,
}

impl RelayDirection {
    pub fn as_tag(self) -> &'static str {
        match self {
            RelayDirection::MobileToDesktop => "m2d",
            RelayDirection::DesktopToMobile => "d2m",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RelayEnvelopeV2 {
    pub v: u8,
    pub room_id: String,
    pub dir: RelayDirection,
    pub seq: u64,
    pub boot_id: String,
    pub nonce_b64: String,
    pub ct_b64: String,
    pub ts_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RelayPushReq {
    pub room_id: String,
    pub room_auth_mac: String,
    pub envelope: RelayEnvelopeV2,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RelayPollResp {
    pub ok: bool,
    pub boot_id: String,
    pub current_seq: u64,
    pub items: Vec<RelayEnvelopeV2>,
}

/// Derives a room authentication token (separate domain from E2EE key!) so the relay server
/// can authenticate room membership without EVER learning the E2EE payload key.
pub fn derive_room_auth_token(shared_secret_32: &[u8; 32], room_id: &str) -> String {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(shared_secret_32).expect("HMAC key");
    mac.update(b"sol-relay-room-auth-v2:");
    mac.update(room_id.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

/// Derives the 256-bit AEAD encryption key from the shared secret via domain-separated SHA-256.
pub fn derive_e2ee_key(shared_secret_32: &[u8; 32], room_id: &str) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"sol-e2ee-aead-v2:");
    h.update(shared_secret_32);
    h.update(b":");
    h.update(room_id.as_bytes());
    let mut out = [0u8; 32];
    out.copy_from_slice(&h.finalize());
    out
}

/// Fallible canonical AAD builder binding protocol version, room_id, direction, sequence number,
/// and boot_id. Rejects `|` inside `room_id` (and empty `room_id`) to prevent field-delimiter
/// ambiguity while staying 100% wire-compatible with Android Kotlin `SolDesktopBridgeManager.kt`.
pub fn try_build_envelope_aad(
    room_id: &str,
    dir: RelayDirection,
    seq: u64,
    boot_id: &str,
) -> Result<Vec<u8>, ProtoError> {
    if room_id.is_empty() || room_id.contains('|') {
        return Err(ProtoError::Validation(
            "room_id must be non-empty and must not contain '|'".into(),
        ));
    }
    Ok(format!("sol-v{PROTOCOL_VERSION}|{room_id}|{}|{seq}|{boot_id}", dir.as_tag()).into_bytes())
}

/// Canonical AAD binding protocol version, room_id, direction, sequence number, and boot_id.
/// Prevents cross-room, reflection (dir flip), downgrade (v1), and seq substitution attacks!
/// Panics if `room_id` is empty or contains `|` (prefer `try_build_envelope_aad` for fallible callers).
pub fn build_envelope_aad(
    room_id: &str,
    dir: RelayDirection,
    seq: u64,
    boot_id: &str,
) -> Vec<u8> {
    try_build_envelope_aad(room_id, dir, seq, boot_id)
        .expect("room_id must be non-empty and must not contain '|'")
}

pub fn seal_envelope_v2(
    shared_secret_32: &[u8; 32],
    room_id: &str,
    dir: RelayDirection,
    seq: u64,
    boot_id: &str,
    ts_ms: i64,
    plaintext: &[u8],
) -> Result<RelayEnvelopeV2, ProtoError> {
    let aad = try_build_envelope_aad(room_id, dir, seq, boot_id)?;
    let mut key = derive_e2ee_key(shared_secret_32, room_id);
    let cipher = Aes256Gcm::new_from_slice(&key)
        .map_err(|e| ProtoError::Crypto(format!("cipher init: {e}")))?;
    key.zeroize();

    let mut nonce_bytes = [0u8; 12];
    getrandom::getrandom(&mut nonce_bytes)
        .map_err(|e| ProtoError::Crypto(format!("csprng: {e}")))?;
    let ct = cipher
        .encrypt(
            Nonce::from_slice(&nonce_bytes),
            Payload { msg: plaintext, aad: &aad },
        )
        .map_err(|_| ProtoError::Crypto("aead encrypt failed".into()))?;

    Ok(RelayEnvelopeV2 {
        v: PROTOCOL_VERSION,
        room_id: room_id.to_string(),
        dir,
        seq,
        boot_id: boot_id.to_string(),
        nonce_b64: B64.encode(nonce_bytes),
        ct_b64: B64.encode(ct),
        ts_ms,
    })
}

pub fn open_envelope_v2(
    shared_secret_32: &[u8; 32],
    expected_room_id: &str,
    expected_dir: RelayDirection,
    envelope: &RelayEnvelopeV2,
) -> Result<Vec<u8>, ProtoError> {
    if envelope.v != PROTOCOL_VERSION {
        return Err(ProtoError::VersionMismatch(envelope.v));
    }
    if expected_room_id.is_empty()
        || expected_room_id.contains('|')
        || envelope.room_id.contains('|')
    {
        return Err(ProtoError::Validation(
            "room_id must be non-empty and must not contain '|'".into(),
        ));
    }
    if envelope.room_id != expected_room_id {
        return Err(ProtoError::Crypto("room_id mismatch".into()));
    }
    if envelope.dir != expected_dir {
        return Err(ProtoError::Crypto("direction reflection rejected".into()));
    }
    let aad = try_build_envelope_aad(&envelope.room_id, envelope.dir, envelope.seq, &envelope.boot_id)?;
    let nonce_vec = B64
        .decode(envelope.nonce_b64.as_bytes())
        .map_err(|_| ProtoError::Crypto("invalid nonce b64".into()))?;
    if nonce_vec.len() != 12 {
        return Err(ProtoError::Crypto("invalid nonce len".into()));
    }
    let ct = B64
        .decode(envelope.ct_b64.as_bytes())
        .map_err(|_| ProtoError::Crypto("invalid ct b64".into()))?;

    let mut key = derive_e2ee_key(shared_secret_32, expected_room_id);
    let cipher = Aes256Gcm::new_from_slice(&key)
        .map_err(|e| ProtoError::Crypto(format!("cipher init: {e}")))?;
    key.zeroize();

    cipher
        .decrypt(
            Nonce::from_slice(&nonce_vec),
            Payload { msg: &ct, aad: &aad },
        )
        .map_err(|_| ProtoError::Crypto("aead authentication failed".into()))
}

/// 64-slot sliding anti-replay window (RFC 6479 style), serializable for disk persistence!
/// Handles concurrent out-of-order commands cleanly while rejecting duplicates and stale replays.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct ReplayWindow64 {
    pub highest_seq: u64,
    pub bitmap: u64,
}

impl ReplayWindow64 {
    pub fn check_and_accept(&mut self, seq: u64) -> Result<(), ProtoError> {
        if seq == 0 {
            return Err(ProtoError::ReplayRejected(seq, self.highest_seq));
        }
        if seq > self.highest_seq {
            let shift = seq - self.highest_seq;
            if shift >= 64 {
                self.bitmap = 1;
            } else {
                self.bitmap = (self.bitmap << shift) | 1;
            }
            self.highest_seq = seq;
            Ok(())
        } else {
            let diff = self.highest_seq - seq;
            if diff >= 64 {
                return Err(ProtoError::ReplayRejected(seq, self.highest_seq));
            }
            let mask = 1u64 << diff;
            if (self.bitmap & mask) != 0 {
                return Err(ProtoError::ReplayRejected(seq, self.highest_seq));
            }
            self.bitmap |= mask;
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aead_v2_roundtrip_and_tamper_rejection() {
        let secret = [0x42u8; 32];
        let env = seal_envelope_v2(
            &secret,
            "room_abc",
            RelayDirection::MobileToDesktop,
            7,
            "boot-1",
            1700000000000,
            b"git status",
        )
        .unwrap();
        let pt = open_envelope_v2(&secret, "room_abc", RelayDirection::MobileToDesktop, &env).unwrap();
        assert_eq!(pt, b"git status");

        // Reflection attack (wrong direction) MUST fail
        assert!(open_envelope_v2(&secret, "room_abc", RelayDirection::DesktopToMobile, &env).is_err());

        // Downgrade to v1 MUST fail
        let mut v1 = env.clone();
        v1.v = 1;
        assert!(open_envelope_v2(&secret, "room_abc", RelayDirection::MobileToDesktop, &v1).is_err());

        // Sequence tampering MUST fail AAD authentication
        let mut tampered = env.clone();
        tampered.seq = 8;
        assert!(open_envelope_v2(&secret, "room_abc", RelayDirection::MobileToDesktop, &tampered).is_err());
    }

    #[test]
    fn replay_window_handles_out_of_order_and_blocks_replays() {
        let mut w = ReplayWindow64::default();
        assert!(w.check_and_accept(0).is_err());
        assert!(w.check_and_accept(5).is_ok());
        assert!(w.check_and_accept(3).is_ok()); // concurrent out-of-order allowed
        assert!(w.check_and_accept(3).is_err()); // replay blocked
        assert!(w.check_and_accept(5).is_err()); // duplicate blocked
        assert!(w.check_and_accept(100).is_ok());
        assert!(w.check_and_accept(30).is_err()); // outside 64 window blocked
    }

    #[test]
    fn ota_path_and_sha256_strict_validation() {
        assert!(is_safe_path_segment("Sol-Next-v0.3.2-arm64.apk"));
        assert!(!is_safe_path_segment(".."));
        assert!(!is_safe_path_segment("../etc/passwd"));
        assert!(!is_safe_path_segment("a/b"));
        assert!(!is_valid_sha256_hex(""));
        assert!(!is_valid_sha256_hex("abc"));
        assert!(is_valid_sha256_hex(
            "524b5abff4e3b6130c4a78aaf4e221c5ff39c0a15a346df05c9c9f27bd549f40"
        ));
        // Prevents 9.5.4 (vc=0) downgrade over Build 1012
        assert!(!is_ota_update_newer(1012, 0));
        assert!(is_ota_update_newer(1012, 1013));
    }

    #[test]
    fn plugin_manifest_rejects_empty_dotdot_and_http_mcp() {
        let mut p = PluginManifestDto {
            id: "bad..id".into(),
            name: "Test".into(),
            tagline: "Tag".into(),
            description: "".into(),
            version: "1.0.0".into(),
            author_name: "".into(),
            author_handle: "".into(),
            category: "dev".into(),
            kind: "mcp".into(),
            icon_emoji: "🧩".into(),
            brand_id: "".into(),
            repo_url: "https://github.com/example/plugin".into(),
            mcp_endpoint_url: "https://mcp.example.com/v1".into(),
            permissions: vec![],
            slash_commands: vec![],
            system_prompt_rule: "".into(),
            quick_actions: vec![],
            downloads: 0,
            stars: 0,
            verified: false,
            owner_uid: "".into(),
            created_at_ms: 0,
        };
        // P1-2: "bad..id" MUST fail even when all URLs are valid https://!
        assert!(p.validate_submission().is_err());

        p.id = "good.plugin-1".into();
        assert!(p.validate_submission().is_ok());

        // Trailing dot rejected
        p.id = "bad.id.".into();
        assert!(p.validate_submission().is_err());

        p.id = "good.plugin-1".into();
        p.mcp_endpoint_url = "http://evil.local/mcp".into();
        assert!(p.validate_submission().is_err()); // http:// rejected
        p.mcp_endpoint_url = "https://mcp.example.com/v1".into();
        assert!(p.validate_submission().is_ok());
    }

    #[test]
    fn dto_nested_string_length_and_size_caps_enforced() {
        let base_plugin = || PluginManifestDto {
            id: "good.plugin-1".into(),
            name: "Test".into(),
            tagline: "Tag".into(),
            description: "".into(),
            version: "1.0.0".into(),
            author_name: "".into(),
            author_handle: "".into(),
            category: "dev".into(),
            kind: "mcp".into(),
            icon_emoji: "🧩".into(),
            brand_id: "".into(),
            repo_url: "".into(),
            mcp_endpoint_url: "https://mcp.example.com/v1".into(),
            permissions: vec!["network".into()],
            slash_commands: vec!["/run".into()],
            system_prompt_rule: "Be helpful.".into(),
            quick_actions: vec![PluginQuickActionDto {
                label: "Run".into(),
                prompt: "Execute task".into(),
            }],
            downloads: 0,
            stars: 0,
            verified: false,
            owner_uid: "".into(),
            created_at_ms: 0,
        };

        assert!(base_plugin().validate_submission().is_ok());

        // permissions item > 64 chars rejected
        let mut p = base_plugin();
        p.permissions = vec!["p".repeat(65)];
        assert!(p.validate_submission().is_err());

        // slash_commands item > 48 chars rejected
        let mut p = base_plugin();
        p.slash_commands = vec!["/".to_string() + &"a".repeat(48)];
        assert!(p.validate_submission().is_err());

        // quick_actions.label > 48 chars rejected
        let mut p = base_plugin();
        p.quick_actions[0].label = "L".repeat(49);
        assert!(p.validate_submission().is_err());

        // quick_actions.prompt > 512 chars rejected
        let mut p = base_plugin();
        p.quick_actions[0].prompt = "P".repeat(513);
        assert!(p.validate_submission().is_err());

        // total serialized size > 32 KiB rejected
        let mut p = base_plugin();
        p.author_name = "A".repeat(33 * 1024);
        assert!(p.validate_submission().is_err());

        // CreatePostReq embedded plugin_card caps
        let base_post = || CreatePostReq {
            content: "Hello Sol!".into(),
            tags: vec!["rust".into()],
            plugin_card: Some(EmbeddedPluginCardDto {
                id: "good.plugin".into(),
                name: "Good Plugin".into(),
                tagline: "Short tagline".into(),
                icon_emoji: "🧩".into(),
                brand_id: "brand_1".into(),
            }),
            parent_post_id: "".into(),
            author_handle: "".into(),
            author_bio: "".into(),
        };
        assert!(base_post().validate().is_ok());

        let mut post = base_post();
        post.plugin_card.as_mut().unwrap().id = "a".repeat(81);
        assert!(post.validate().is_err());

        let mut post = base_post();
        post.plugin_card.as_mut().unwrap().tagline = "t".repeat(241);
        assert!(post.validate().is_err());

        let mut post = base_post();
        post.plugin_card.as_mut().unwrap().icon_emoji = "x".repeat(17);
        assert!(post.validate().is_err());

        let mut post = base_post();
        post.plugin_card.as_mut().unwrap().brand_id = "b".repeat(65);
        assert!(post.validate().is_err());
    }

    #[test]
    fn aead_v2_rejects_pipe_delimiter_in_room_id() {
        let secret = [0x42u8; 32];
        assert!(matches!(
            try_build_envelope_aad("room|injected", RelayDirection::MobileToDesktop, 1, "boot-1"),
            Err(ProtoError::Validation(_))
        ));
        assert!(matches!(
            seal_envelope_v2(
                &secret,
                "room|m2d|1",
                RelayDirection::MobileToDesktop,
                2,
                "boot-1",
                1700000000000,
                b"ls",
            ),
            Err(ProtoError::Validation(_))
        ));
        let valid_env = seal_envelope_v2(
            &secret,
            "room_ok",
            RelayDirection::MobileToDesktop,
            1,
            "boot-1",
            1700000000000,
            b"ok",
        )
        .unwrap();
        let mut bad_env = valid_env.clone();
        bad_env.room_id = "room|bad".into();
        assert!(matches!(
            open_envelope_v2(&secret, "room|bad", RelayDirection::MobileToDesktop, &bad_env),
            Err(ProtoError::Validation(_))
        ));
    }
}
