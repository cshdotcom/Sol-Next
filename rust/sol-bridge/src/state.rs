//! Persistent bridge state with atomic `0600` disk durability and anti-replay protection.
//!
//! Restarting `sol-bridge` reloads the persisted [`ReplayWindow64`] so previously executed
//! commands can never be replayed across restarts. Relay restarts (`boot_id` changes) resync
//! the polling cursor without losing replay protection or stalling the poll loop.

use serde::{Deserialize, Serialize};
use sol_proto::{RelayPushReq, ReplayWindow64};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use thiserror::Error;

/// Maximum number of unsent outbound replies retained durably in `state.json`.
pub const MAX_PENDING_OUTGOING: usize = 64;

#[cfg(unix)]
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};

static TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Error)]
pub enum StateError {
    #[error("state I/O error at {path}: {source}")]
    Io {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("corrupt persisted state at {path}: {source}")]
    Corrupt {
        path: PathBuf,
        #[source]
        source: serde_json::Error,
    },
    #[error("state file room_id mismatch: expected '{expected}', found '{found}'")]
    RoomMismatch { expected: String, found: String },
    #[error("invalid state file path: {0}")]
    InvalidPath(String),
}

/// Outcome of reconciling a relay poll response's `(boot_id, current_seq)` with local state.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BootSyncOutcome {
    /// Same relay `boot_id` (or empty `boot_id`); cursor and replay window unchanged.
    Unchanged,
    /// Relay `boot_id` updated without needing to rewind `last_polled_seq`.
    BootIdAdopted,
    /// Relay restarted with a new `boot_id` and `current_seq < last_polled_seq`;
    /// `last_polled_seq` was reset to `0` while preserving `replay_window`.
    ResyncPollFromZero,
}

/// Durable state for a single `sol-bridge` room.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BridgePersistedState {
    pub room_id: String,
    pub boot_id: String,
    pub out_seq: u64,
    pub last_polled_seq: u64,
    pub replay_window: ReplayWindow64,
    /// Bounded durable outbox of sealed replies awaiting confirmed relay push.
    #[serde(default)]
    pub pending_outgoing: Vec<RelayPushReq>,
}

fn push_req_eq(a: &RelayPushReq, b: &RelayPushReq) -> bool {
    a.room_id == b.room_id
        && a.room_auth_mac == b.room_auth_mac
        && a.envelope.v == b.envelope.v
        && a.envelope.room_id == b.envelope.room_id
        && a.envelope.dir == b.envelope.dir
        && a.envelope.seq == b.envelope.seq
        && a.envelope.boot_id == b.envelope.boot_id
        && a.envelope.nonce_b64 == b.envelope.nonce_b64
        && a.envelope.ct_b64 == b.envelope.ct_b64
        && a.envelope.ts_ms == b.envelope.ts_ms
}

impl PartialEq for BridgePersistedState {
    fn eq(&self, other: &Self) -> bool {
        self.room_id == other.room_id
            && self.boot_id == other.boot_id
            && self.out_seq == other.out_seq
            && self.last_polled_seq == other.last_polled_seq
            && self.replay_window == other.replay_window
            && self.pending_outgoing.len() == other.pending_outgoing.len()
            && self
                .pending_outgoing
                .iter()
                .zip(other.pending_outgoing.iter())
                .all(|(a, b)| push_req_eq(a, b))
    }
}

impl Eq for BridgePersistedState {}

impl BridgePersistedState {
    /// Creates fresh initial state for a newly initialized room.
    pub fn new(room_id: impl Into<String>) -> Self {
        Self {
            room_id: room_id.into(),
            boot_id: String::new(),
            out_seq: 0,
            last_polled_seq: 0,
            replay_window: ReplayWindow64::default(),
            pending_outgoing: Vec::new(),
        }
    }

    /// Enqueues an outbound reply in the bounded persistent outbox (`MAX_PENDING_OUTGOING`).
    pub fn enqueue_pending_outgoing(&mut self, req: RelayPushReq) {
        if self.pending_outgoing.len() >= MAX_PENDING_OUTGOING {
            let overflow = self.pending_outgoing.len() + 1 - MAX_PENDING_OUTGOING;
            self.pending_outgoing.drain(..overflow);
        }
        self.pending_outgoing.push(req);
    }

    /// Loads persisted state from `path`, verifying `room_id` matches.
    /// If `path` does not exist yet, initializes fresh state and persists it atomically.
    ///
    /// Fails closed on corrupt JSON or mismatched `room_id` — NEVER silently resets
    /// `replay_window`.
    pub fn load_or_init(path: &Path, expected_room_id: &str) -> Result<Self, StateError> {
        if !path.exists() {
            let fresh = Self::new(expected_room_id);
            fresh.save_atomic(path)?;
            return Ok(fresh);
        }

        let loaded = Self::load(path)?;
        if loaded.room_id != expected_room_id {
            return Err(StateError::RoomMismatch {
                expected: expected_room_id.to_string(),
                found: loaded.room_id,
            });
        }
        Ok(loaded)
    }

    /// Loads and deserializes state strictly from `path`.
    pub fn load(path: &Path) -> Result<Self, StateError> {
        let bytes = fs::read(path).map_err(|source| StateError::Io {
            path: path.to_path_buf(),
            source,
        })?;
        serde_json::from_slice(&bytes).map_err(|source| StateError::Corrupt {
            path: path.to_path_buf(),
            source,
        })
    }

    /// Atomically persists state via sibling `.tmp` file + `sync_all` + `0600` mode + `rename`.
    pub fn save_atomic(&self, path: &Path) -> Result<(), StateError> {
        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.is_empty())
            .ok_or_else(|| StateError::InvalidPath(path.display().to_string()))?;

        let parent = match path.parent() {
            Some(p) if !p.as_os_str().is_empty() => p,
            _ => Path::new("."),
        };

        let parent_existed = parent.exists();
        if !parent_existed {
            fs::create_dir_all(parent).map_err(|source| StateError::Io {
                path: parent.to_path_buf(),
                source,
            })?;
            #[cfg(unix)]
            {
                let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
            }
        }

        let payload = serde_json::to_vec_pretty(self).map_err(|source| StateError::Corrupt {
            path: path.to_path_buf(),
            source,
        })?;

        let counter = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let pid = std::process::id();
        let tmp_name = format!(".{file_name}.{pid}.{counter}.tmp");
        let tmp_path = parent.join(tmp_name);

        let write_result = (|| -> Result<(), StateError> {
            let mut opts = OpenOptions::new();
            opts.write(true).create_new(true);
            #[cfg(unix)]
            {
                opts.mode(0o600);
            }

            let mut file = opts.open(&tmp_path).map_err(|source| StateError::Io {
                path: tmp_path.clone(),
                source,
            })?;

            file.write_all(&payload).map_err(|source| StateError::Io {
                path: tmp_path.clone(),
                source,
            })?;
            file.sync_all().map_err(|source| StateError::Io {
                path: tmp_path.clone(),
                source,
            })?;
            drop(file);

            #[cfg(unix)]
            {
                fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600)).map_err(
                    |source| StateError::Io {
                        path: tmp_path.clone(),
                        source,
                    },
                )?;
            }

            fs::rename(&tmp_path, path).map_err(|source| StateError::Io {
                path: path.to_path_buf(),
                source,
            })?;

            #[cfg(unix)]
            {
                if let Ok(dir_handle) = File::open(parent) {
                    let _ = dir_handle.sync_all();
                }
            }

            Ok(())
        })();

        if write_result.is_err() {
            let _ = fs::remove_file(&tmp_path);
        }

        write_result
    }

    /// Allocates and returns the next strictly monotonic outbound sequence number (`>= 1`).
    pub fn next_out_seq(&mut self) -> u64 {
        self.out_seq = self.out_seq.saturating_add(1).max(1);
        self.out_seq
    }

    /// Reconciles relay `(boot_id, current_seq)` with local state.
    ///
    /// - If the relay restarted (`resp_boot_id != self.boot_id`) and its sequence counter
    ///   dropped below `self.last_polled_seq`, resets `self.last_polled_seq = 0` and adopts
    ///   the new `boot_id` so polling recovers immediately without stalling.
    /// - NEVER resets `self.replay_window` (neither for the same `boot_id` nor across relay
    ///   restarts), preventing an untrusted relay from forcing a replay-window reset.
    pub fn reconcile_relay_boot(
        &mut self,
        resp_boot_id: &str,
        resp_current_seq: u64,
    ) -> BootSyncOutcome {
        if resp_boot_id.is_empty() {
            return BootSyncOutcome::Unchanged;
        }
        if resp_boot_id != self.boot_id {
            if resp_current_seq < self.last_polled_seq {
                self.last_polled_seq = 0;
                self.boot_id = resp_boot_id.to_string();
                return BootSyncOutcome::ResyncPollFromZero;
            }
            self.boot_id = resp_boot_id.to_string();
            return BootSyncOutcome::BootIdAdopted;
        }
        BootSyncOutcome::Unchanged
    }

    /// Advances `last_polled_seq` after processing a relay poll batch.
    pub fn advance_polled_seq(&mut self, resp_current_seq: u64, max_item_seq: Option<u64>) -> bool {
        let prev = self.last_polled_seq;
        if resp_current_seq > self.last_polled_seq {
            self.last_polled_seq = resp_current_seq;
        } else if resp_current_seq == 0
            && let Some(item_seq) = max_item_seq
            && item_seq > self.last_polled_seq
        {
            self.last_polled_seq = item_seq;
        }
        self.last_polled_seq != prev
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sol-bridge-state-test-{tag}-{}-{nanos}-{seq}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn atomic_persistence_preserves_replay_window_across_restarts() {
        let dir = unique_temp_dir("replay");
        let state_path = dir.join("bridge_state.json");

        let mut state = BridgePersistedState::load_or_init(&state_path, "room_alpha").unwrap();
        state.boot_id = "boot-1".to_string();
        state.last_polled_seq = 5;
        assert_eq!(state.next_out_seq(), 1);
        assert!(state.replay_window.check_and_accept(1).is_ok());
        assert!(state.replay_window.check_and_accept(5).is_ok());
        assert!(state.replay_window.check_and_accept(3).is_ok());
        state.save_atomic(&state_path).unwrap();

        // Ensure no leftover .tmp files remain after atomic rename
        let entries: Vec<_> = fs::read_dir(&dir)
            .unwrap()
            .filter_map(Result::ok)
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(entries, vec!["bridge_state.json".to_string()]);

        #[cfg(unix)]
        {
            let mode = fs::metadata(&state_path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600, "state file MUST have 0600 permissions on Unix");
        }

        // Simulate full process restart by reloading state from disk
        let mut reloaded = BridgePersistedState::load_or_init(&state_path, "room_alpha").unwrap();
        assert_eq!(reloaded, state);

        // Previously executed sequences MUST be rejected after restart
        assert!(reloaded.replay_window.check_and_accept(1).is_err());
        assert!(reloaded.replay_window.check_and_accept(3).is_err());
        assert!(reloaded.replay_window.check_and_accept(5).is_err());

        // Unseen sequence within window and higher sequence MUST be accepted
        assert!(reloaded.replay_window.check_and_accept(4).is_ok());
        assert!(reloaded.replay_window.check_and_accept(6).is_ok());

        // Mismatched room_id MUST fail closed
        let err = BridgePersistedState::load_or_init(&state_path, "room_other").unwrap_err();
        assert!(matches!(err, StateError::RoomMismatch { .. }));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_state_file_fails_closed_without_resetting_replay_window() {
        let dir = unique_temp_dir("corrupt");
        let state_path = dir.join("bridge_state.json");
        fs::write(&state_path, b"{corrupt json").unwrap();

        let err = BridgePersistedState::load_or_init(&state_path, "room_alpha").unwrap_err();
        assert!(matches!(err, StateError::Corrupt { .. }));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn relay_boot_id_restart_resyncs_poll_cursor_without_losing_replay_protection() {
        let mut state = BridgePersistedState::new("room_beta");
        assert_eq!(
            state.reconcile_relay_boot("boot-1", 0),
            BootSyncOutcome::BootIdAdopted
        );
        state.last_polled_seq = 12;
        assert!(state.replay_window.check_and_accept(10).is_ok());
        assert!(state.replay_window.check_and_accept(12).is_ok());

        // Same boot_id with lower seq does NOT rewind cursor or reset replay window
        assert_eq!(
            state.reconcile_relay_boot("boot-1", 3),
            BootSyncOutcome::Unchanged
        );
        assert_eq!(state.last_polled_seq, 12);
        assert!(state.replay_window.check_and_accept(10).is_err());

        // Relay restarts with new boot_id and regressed current_seq -> resyncs poll cursor to 0
        assert_eq!(
            state.reconcile_relay_boot("boot-2", 2),
            BootSyncOutcome::ResyncPollFromZero
        );
        assert_eq!(state.boot_id, "boot-2");
        assert_eq!(state.last_polled_seq, 0);

        // Replay window MUST remain intact across relay restart
        assert!(state.replay_window.check_and_accept(10).is_err());
        assert!(state.replay_window.check_and_accept(12).is_err());
        assert!(state.replay_window.check_and_accept(13).is_ok());
    }
}
