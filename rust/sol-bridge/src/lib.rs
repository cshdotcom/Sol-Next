//! `sol-bridge` — 100% Rust 2024 cross-platform Desktop Remote Coding Bridge.
//!
//! Zero Node.js dependency. Uses AEAD v2 (`sol-proto`), strict SSRF protection (`sol-safety`),
//! atomic `0600` persisted anti-replay state (`ReplayWindow64`), and canonicalized workspace
//! confinement.

#![forbid(unsafe_code)]

pub mod protocol;
pub mod runner;
pub mod state;

use crate::protocol::{
    ProtocolError, RelayClient, SecretKey, build_push_request, now_unix_ms, open_desktop_command,
    seal_desktop_event, validate_relay_url, validate_room_id,
};
use crate::runner::{CommandPolicy, RunnerError, WorkspaceRunner};
use crate::state::{BootSyncOutcome, BridgePersistedState, StateError};
use sol_proto::{RelayPollResp, RelayPushReq};
use std::future::Future;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use thiserror::Error;
use zeroize::Zeroize;

pub const ENV_SECRET_HEX: &str = "SOL_BRIDGE_SECRET_HEX";
pub const DEFAULT_POLL_WAIT_SECS: u64 = 20;
pub const INITIAL_BACKOFF_MS: u64 = 500;
pub const MAX_BACKOFF_MS: u64 = 30_000;
pub const IDLE_EMPTY_POLL_THROTTLE_MS: u64 = 1_200;
pub const SHUTDOWN_FLUSH_TIMEOUT_SECS: u64 = 2;

pub const CLI_USAGE: &str = "\
sol-bridge — Sol Next Zero-Knowledge E2EE Desktop Remote Coding Bridge (Rust 2024)

USAGE:
  sol-bridge --relay <URL> --room <ROOM_ID> [OPTIONS]

REQUIRED:
  --relay <URL>            HTTPS relay base URL (validated by sol-safety SSRF policy)
  --room <ROOM_ID>         Room identifier (3..=128 chars: [A-Za-z0-9._-])
  SOL_BRIDGE_SECRET_HEX    Preferred: 32-byte shared secret in hex via environment variable
  --secret-hex <64-HEX>    Alternative CLI secret (discouraged: visible in process lists)

OPTIONS:
  --workspace <DIR>        Confined workspace root directory (default: current directory)
  --state-file <PATH>      Atomic 0600 persisted state file (default: ~/.sol-bridge/state-<room>.json)
  --allow-write            Permit workspace-confined write_file (default: strict read-only; .git always blocked)
  --allow-exec             Permit write_file + run_command subprocess execution (default: strict read-only)
  --allow-loopback         Permit http://127.0.0.1 or http://localhost relay URLs for local testing
  --poll-wait <SECS>       Relay long-poll timeout in seconds, 0..=60 (default: 20)
  -h, --help               Print this help message
";

#[derive(Debug, Error)]
pub enum BridgeError {
    #[error("CLI argument error: {0}")]
    Cli(String),
    #[error(transparent)]
    State(#[from] StateError),
    #[error(transparent)]
    Protocol(#[from] ProtocolError),
    #[error(transparent)]
    Runner(#[from] RunnerError),
}

/// Validated runtime configuration for `sol-bridge`.
#[derive(Debug, Clone)]
pub struct BridgeConfig {
    pub relay_url: String,
    pub room_id: String,
    pub secret: SecretKey,
    pub workspace: PathBuf,
    pub state_file: PathBuf,
    pub policy: CommandPolicy,
    pub allow_loopback: bool,
    pub poll_wait_secs: u64,
}

#[derive(Debug)]
pub enum CliParseOutcome {
    Run(BridgeConfig),
    Help(&'static str),
}

/// Parses CLI arguments using the process environment (`SOL_BRIDGE_SECRET_HEX`, `HOME`, etc.).
pub fn parse_cli_args<I, S>(args: I) -> Result<CliParseOutcome, BridgeError>
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    parse_cli_args_with_env(args, |key| std::env::var(key).ok())
}

/// Parses CLI arguments with an injectable environment lookup (safe & parallel-testable).
pub fn parse_cli_args_with_env<I, S, F>(
    args: I,
    env_get: F,
) -> Result<CliParseOutcome, BridgeError>
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
    F: Fn(&str) -> Option<String>,
{
    let raw_args: Vec<String> = args
        .into_iter()
        .map(|s| s.as_ref().to_string())
        .collect();

    let mut relay_raw: Option<String> = None;
    let mut room_raw: Option<String> = None;
    let mut secret_hex_raw: Option<String> = None;
    let mut workspace_raw: Option<PathBuf> = None;
    let mut state_file_raw: Option<PathBuf> = None;
    let mut allow_write = false;
    let mut allow_exec = false;
    let mut allow_loopback = false;
    let mut poll_wait_secs = DEFAULT_POLL_WAIT_SECS;

    let mut idx = 0usize;
    while idx < raw_args.len() {
        let arg = &raw_args[idx];
        let (flag, inline_val) = match arg.split_once('=') {
            Some((k, v)) if k.starts_with("--") => (k, Some(v.to_string())),
            _ => (arg.as_str(), None),
        };

        let take_value = |flag_name: &str,
                          inline: Option<String>,
                          cur_idx: &mut usize|
         -> Result<String, BridgeError> {
            if let Some(v) = inline {
                return Ok(v);
            }
            *cur_idx += 1;
            raw_args
                .get(*cur_idx)
                .cloned()
                .ok_or_else(|| BridgeError::Cli(format!("missing value for {flag_name}")))
        };

        match flag {
            "-h" | "--help" => return Ok(CliParseOutcome::Help(CLI_USAGE)),
            "--relay" => relay_raw = Some(take_value("--relay", inline_val, &mut idx)?),
            "--room" => room_raw = Some(take_value("--room", inline_val, &mut idx)?),
            "--secret-hex" => {
                secret_hex_raw = Some(take_value("--secret-hex", inline_val, &mut idx)?)
            }
            "--workspace" => {
                workspace_raw = Some(PathBuf::from(take_value("--workspace", inline_val, &mut idx)?))
            }
            "--state-file" => {
                state_file_raw = Some(PathBuf::from(take_value(
                    "--state-file",
                    inline_val,
                    &mut idx,
                )?))
            }
            "--poll-wait" => {
                let raw = take_value("--poll-wait", inline_val, &mut idx)?;
                let parsed = raw
                    .trim()
                    .parse::<u64>()
                    .map_err(|_| BridgeError::Cli(format!("invalid --poll-wait value: '{raw}'")))?;
                poll_wait_secs = parsed.min(60);
            }
            "--allow-write" => {
                if inline_val.is_some() {
                    return Err(BridgeError::Cli(
                        "--allow-write does not take a value".into(),
                    ));
                }
                allow_write = true;
            }
            "--allow-exec" => {
                if inline_val.is_some() {
                    return Err(BridgeError::Cli(
                        "--allow-exec does not take a value".into(),
                    ));
                }
                allow_exec = true;
            }
            "--allow-loopback" => {
                if inline_val.is_some() {
                    return Err(BridgeError::Cli(
                        "--allow-loopback does not take a value".into(),
                    ));
                }
                allow_loopback = true;
            }
            other => {
                return Err(BridgeError::Cli(format!(
                    "unknown argument '{other}' (pass --help for usage)"
                )));
            }
        }
        idx += 1;
    }

    let relay_input = relay_raw
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| BridgeError::Cli("missing required --relay <URL>".into()))?;
    let relay_url = validate_relay_url(&relay_input, allow_loopback)?;

    let room_id = room_raw
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| BridgeError::Cli("missing required --room <ROOM_ID>".into()))?;
    validate_room_id(&room_id)?;

    let env_secret = env_get(ENV_SECRET_HEX).filter(|s| !s.trim().is_empty());
    let cli_secret = secret_hex_raw.filter(|s| !s.trim().is_empty());
    if cli_secret.is_some() {
        tracing::warn!(
            "--secret-hex passed via CLI argument may be visible in process listings; prefer setting {ENV_SECRET_HEX}"
        );
    }
    // Prefer SOL_BRIDGE_SECRET_HEX environment variable when present; fall back to CLI --secret-hex.
    let mut secret_hex = env_secret.or(cli_secret).ok_or_else(|| {
        BridgeError::Cli(format!(
            "missing shared secret: set {ENV_SECRET_HEX} (preferred) or provide --secret-hex <64-HEX>"
        ))
    })?;
    let secret_res = SecretKey::from_hex(&secret_hex);
    secret_hex.zeroize();
    let secret = secret_res?;

    let workspace = match workspace_raw {
        Some(p) => p,
        None => std::env::current_dir()
            .map_err(|e| BridgeError::Cli(format!("cannot determine current dir: {e}")))?,
    };

    let state_file = match state_file_raw {
        Some(p) => p,
        None => default_state_file_path(&room_id, &env_get),
    };

    let policy = if allow_exec {
        CommandPolicy::AllowExec
    } else if allow_write {
        CommandPolicy::ReadWrite
    } else {
        CommandPolicy::ReadOnly
    };

    Ok(CliParseOutcome::Run(BridgeConfig {
        relay_url,
        room_id,
        secret,
        workspace,
        state_file,
        policy,
        allow_loopback,
        poll_wait_secs,
    }))
}

fn default_state_file_path<F>(room_id: &str, env_get: &F) -> PathBuf
where
    F: Fn(&str) -> Option<String>,
{
    let home = env_get("HOME")
        .or_else(|| env_get("USERPROFILE"))
        .filter(|h| !h.trim().is_empty());

    match home {
        Some(h) => PathBuf::from(h)
            .join(".sol-bridge")
            .join(format!("state-{room_id}.json")),
        None => PathBuf::from(format!(".sol-bridge-state-{room_id}.json")),
    }
}

/// Summary of processing one [`RelayPollResp`] batch.
#[derive(Debug)]
pub struct PollBatchOutcome {
    pub processed_commands: usize,
    pub rejected_envelopes: usize,
    pub resync_immediately: bool,
    pub outgoing_pushes: Vec<RelayPushReq>,
}

/// Core bridge state machine combining AEAD v2 crypto, persistent anti-replay window,
/// relay `boot_id` resync, and workspace-confined execution.
#[derive(Debug)]
pub struct BridgeEngine {
    room_id: String,
    secret: SecretKey,
    state_path: PathBuf,
    state: BridgePersistedState,
    runner: WorkspaceRunner,
}

impl BridgeEngine {
    pub fn new(config: &BridgeConfig) -> Result<Self, BridgeError> {
        validate_room_id(&config.room_id)?;
        let state = BridgePersistedState::load_or_init(&config.state_file, &config.room_id)?;
        let runner = WorkspaceRunner::new(&config.workspace, config.policy)?;
        Ok(Self {
            room_id: config.room_id.clone(),
            secret: config.secret.clone(),
            state_path: config.state_file.clone(),
            state,
            runner,
        })
    }

    pub fn state(&self) -> &BridgePersistedState {
        &self.state
    }

    pub fn state_path(&self) -> &Path {
        &self.state_path
    }

    pub fn last_polled_seq(&self) -> u64 {
        self.state.last_polled_seq
    }

    pub fn runner(&self) -> &WorkspaceRunner {
        &self.runner
    }

    /// Reconciles relay `boot_id`, authenticates and deduplicates all envelopes in `resp`,
    /// executes accepted commands, persists state + bounded `pending_outgoing` outbox atomically,
    /// and produces outbound pushes.
    pub async fn handle_poll_response(
        &mut self,
        resp: RelayPollResp,
    ) -> Result<PollBatchOutcome, BridgeError> {
        let (outcome, _, _) = self.handle_poll_response_inner(resp, true).await?;
        Ok(outcome)
    }

    async fn handle_poll_response_inner(
        &mut self,
        resp: RelayPollResp,
        advance_cursor_immediately: bool,
    ) -> Result<(PollBatchOutcome, u64, Option<u64>), BridgeError> {
        let sync = self
            .state
            .reconcile_relay_boot(&resp.boot_id, resp.current_seq);

        match sync {
            BootSyncOutcome::ResyncPollFromZero => {
                tracing::warn!(
                    room_id = %self.room_id,
                    new_boot_id = %self.state.boot_id,
                    relay_current_seq = resp.current_seq,
                    replay_highest_seq = self.state.replay_window.highest_seq,
                    "relay restarted with lower seq; reset last_polled_seq=0 while preserving ReplayWindow64"
                );
                self.state.save_atomic(&self.state_path)?;
                if resp.items.is_empty() {
                    return Ok((
                        PollBatchOutcome {
                            processed_commands: 0,
                            rejected_envelopes: 0,
                            resync_immediately: true,
                            outgoing_pushes: Vec::new(),
                        },
                        resp.current_seq,
                        None,
                    ));
                }
            }
            BootSyncOutcome::BootIdAdopted => {
                tracing::info!(
                    room_id = %self.room_id,
                    boot_id = %self.state.boot_id,
                    "adopted relay boot_id"
                );
                self.state.save_atomic(&self.state_path)?;
            }
            BootSyncOutcome::Unchanged => {}
        }

        let mut processed_commands = 0usize;
        let mut rejected_envelopes = 0usize;
        let mut outgoing_pushes = Vec::new();
        let mut max_valid_item_seq: Option<u64> = None;

        for envelope in &resp.items {
            // 1. Authenticate AEAD v2 envelope FIRST (rejects v1, reflection, tampering)
            //    so unauthenticated packets can NEVER advance ReplayWindow64 OR max_valid_item_seq!
            let cmd = match open_desktop_command(&self.secret, &self.room_id, envelope) {
                Ok(c) => c,
                Err(err) => {
                    tracing::warn!(
                        room_id = %self.room_id,
                        seq = envelope.seq,
                        error = %err,
                        "rejected invalid/unauthenticated relay envelope; skipping without advancing item cursor"
                    );
                    rejected_envelopes += 1;
                    continue;
                }
            };

            max_valid_item_seq =
                Some(max_valid_item_seq.map_or(envelope.seq, |m| m.max(envelope.seq)));

            // 2. Enforce 64-slot sliding anti-replay window.
            if let Err(err) = self.state.replay_window.check_and_accept(envelope.seq) {
                tracing::warn!(
                    room_id = %self.room_id,
                    seq = envelope.seq,
                    cmd_id = %cmd.cmd_id,
                    error = %err,
                    "rejected replayed command"
                );
                rejected_envelopes += 1;
                continue;
            }

            // 3. Persist updated ReplayWindow64 atomically BEFORE running the command
            //    so a crash mid-command cannot allow post-restart replay!
            self.state.save_atomic(&self.state_path)?;

            // 4. Execute workspace-confined command.
            let event = self.runner.execute(&cmd).await;

            // 5. Seal DesktopToMobile v2 response with strictly monotonic out_seq
            //    and durably enqueue it in `pending_outgoing` BEFORE pushing!
            let out_seq = self.state.next_out_seq();
            let boot_tag = if self.state.boot_id.is_empty() {
                "bridge-init"
            } else {
                self.state.boot_id.as_str()
            };
            let out_env = seal_desktop_event(
                &self.secret,
                &self.room_id,
                out_seq,
                boot_tag,
                now_unix_ms(),
                &event,
            )?;
            let push_req = build_push_request(&self.secret, &self.room_id, out_env);
            self.state.enqueue_pending_outgoing(push_req.clone());
            self.state.save_atomic(&self.state_path)?;
            outgoing_pushes.push(push_req);
            processed_commands += 1;
        }

        if advance_cursor_immediately
            && self
                .state
                .advance_polled_seq(resp.current_seq, max_valid_item_seq)
        {
            self.state.save_atomic(&self.state_path)?;
        }

        Ok((
            PollBatchOutcome {
                processed_commands,
                rejected_envelopes,
                resync_immediately: false,
                outgoing_pushes,
            },
            resp.current_seq,
            max_valid_item_seq,
        ))
    }

    /// Flushes all durably queued `pending_outgoing` replies to the relay in FIFO order,
    /// atomically removing each item from `state.json` ONLY after its push succeeds.
    pub async fn flush_pending_outgoing(
        &mut self,
        relay: &RelayClient,
    ) -> Result<usize, BridgeError> {
        let mut flushed = 0usize;
        while let Some(next_req) = self.state.pending_outgoing.first().cloned() {
            if let Err(err) = push_with_retry(relay, &next_req).await {
                tracing::error!(
                    seq = next_req.envelope.seq,
                    remaining = self.state.pending_outgoing.len(),
                    error = %err,
                    "relay push failed after retries; retaining reply in durable pending_outgoing queue"
                );
                return Err(BridgeError::Protocol(err));
            }
            self.state.pending_outgoing.remove(0);
            self.state.save_atomic(&self.state_path)?;
            flushed += 1;
        }
        Ok(flushed)
    }

    /// Performs a single relay poll + command execution + durable response push cycle.
    ///
    /// Guarantees:
    /// 1. Any previously unsent `pending_outgoing` replies are flushed FIRST (on retry or restart).
    /// 2. `last_polled_seq` is NEVER advanced until AFTER pushing all replies succeeds.
    pub async fn poll_once(
        &mut self,
        relay: &RelayClient,
        wait_secs: u64,
    ) -> Result<PollBatchOutcome, BridgeError> {
        // 1. Flush any unsent replies persisted from a previous failure/restart BEFORE polling!
        if !self.state.pending_outgoing.is_empty() {
            self.flush_pending_outgoing(relay).await?;
        }

        // 2. Poll relay and process batch without advancing `last_polled_seq` yet.
        let resp = relay.poll(self.state.last_polled_seq, wait_secs).await?;
        let (outcome, resp_current_seq, max_valid_item_seq) =
            self.handle_poll_response_inner(resp, false).await?;

        if outcome.resync_immediately {
            return Ok(outcome);
        }

        // 3. Flush newly generated replies durably before advancing `last_polled_seq`.
        if !self.state.pending_outgoing.is_empty() {
            self.flush_pending_outgoing(relay).await?;
        }

        // 4. Advance and persist `last_polled_seq` ONLY after all outbound pushes succeeded!
        if self
            .state
            .advance_polled_seq(resp_current_seq, max_valid_item_seq)
        {
            self.state.save_atomic(&self.state_path)?;
        }

        Ok(outcome)
    }
}

async fn push_with_retry(relay: &RelayClient, req: &RelayPushReq) -> Result<(), ProtocolError> {
    let mut delay_ms = 200u64;
    for attempt in 1..=3 {
        match relay.push(req).await {
            Ok(()) => return Ok(()),
            Err(err) if attempt < 3 => {
                tracing::warn!(
                    attempt,
                    seq = req.envelope.seq,
                    error = %err,
                    "relay push failed; retrying"
                );
                tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                delay_ms *= 2;
            }
            Err(err) => return Err(err),
        }
    }
    Ok(())
}

async fn flush_on_shutdown(engine: &mut BridgeEngine, relay: &RelayClient) {
    if engine.state().pending_outgoing.is_empty() {
        return;
    }
    tracing::info!(
        pending = engine.state().pending_outgoing.len(),
        "flushing pending outgoing replies before shutdown"
    );
    match tokio::time::timeout(
        Duration::from_secs(SHUTDOWN_FLUSH_TIMEOUT_SECS),
        engine.flush_pending_outgoing(relay),
    )
    .await
    {
        Ok(Ok(n)) => tracing::info!(flushed = n, "flushed pending outgoing replies cleanly"),
        Ok(Err(err)) => tracing::warn!(
            error = %err,
            remaining = engine.state().pending_outgoing.len(),
            "shutdown flush incomplete; remaining replies persisted in state.json"
        ),
        Err(_) => tracing::warn!(
            remaining = engine.state().pending_outgoing.len(),
            "shutdown flush timed out; remaining replies persisted in state.json"
        ),
    }
}

/// Runs the continuous relay polling loop with exponential backoff and clean shutdown
/// (flushing any pending outgoing replies within a bounded 2s timeout on cancellation).
pub async fn run_polling_loop<F>(
    engine: &mut BridgeEngine,
    relay: &RelayClient,
    poll_wait_secs: u64,
    shutdown: F,
) -> Result<(), BridgeError>
where
    F: Future<Output = ()>,
{
    tokio::pin!(shutdown);
    let mut backoff_ms = INITIAL_BACKOFF_MS;

    loop {
        let poll_started = Instant::now();
        let poll_res = tokio::select! {
            _ = &mut shutdown => {
                tracing::info!("shutdown signal received; exiting polling loop");
                None
            }
            res = engine.poll_once(relay, poll_wait_secs) => Some(res),
        };

        let Some(poll_res) = poll_res else {
            flush_on_shutdown(engine, relay).await;
            return Ok(());
        };

        match poll_res {
            Ok(outcome) => {
                backoff_ms = INITIAL_BACKOFF_MS;
                if outcome.resync_immediately {
                    continue;
                }
                // Guard against tight 0ms spin loops (which would trip Nginx 429 rate limits)
                // when a long-poll request returns empty immediately (e.g. unregistered/expired room).
                if poll_wait_secs > 0
                    && outcome.processed_commands == 0
                    && poll_started.elapsed() < Duration::from_secs(1)
                {
                    let cancelled = tokio::select! {
                        _ = &mut shutdown => {
                            tracing::info!("shutdown signal received during idle poll throttle; exiting");
                            true
                        }
                        _ = tokio::time::sleep(Duration::from_millis(IDLE_EMPTY_POLL_THROTTLE_MS)) => false,
                    };
                    if cancelled {
                        flush_on_shutdown(engine, relay).await;
                        return Ok(());
                    }
                }
            }
            Err(err) => {
                tracing::warn!(
                    backoff_ms,
                    error = %err,
                    "relay poll cycle failed; backing off"
                );
                let cancelled = tokio::select! {
                    _ = &mut shutdown => {
                        tracing::info!("shutdown signal received during backoff; exiting");
                        true
                    }
                    _ = tokio::time::sleep(Duration::from_millis(backoff_ms)) => false,
                };
                if cancelled {
                    flush_on_shutdown(engine, relay).await;
                    return Ok(());
                }
                backoff_ms = (backoff_ms.saturating_mul(2)).min(MAX_BACKOFF_MS);
            }
        }
    }
}

/// Starts the full `sol-bridge` service and runs until `Ctrl+C`.
pub async fn run_bridge(config: BridgeConfig) -> Result<(), BridgeError> {
    let relay = RelayClient::new_with_poll_wait(
        &config.relay_url,
        config.allow_loopback,
        &config.room_id,
        &config.secret,
        config.poll_wait_secs,
    )?;
    let mut engine = BridgeEngine::new(&config)?;

    tracing::info!(
        room_id = %config.room_id,
        relay = %relay.base_url(),
        workspace = %engine.runner().canonical_workspace().display(),
        state_file = %engine.state_path().display(),
        policy = engine.runner().policy().as_str(),
        last_polled_seq = engine.last_polled_seq(),
        replay_highest_seq = engine.state().replay_window.highest_seq,
        "sol-bridge started (AEAD v2 E2EE)"
    );

    let shutdown = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    run_polling_loop(&mut engine, &relay, config.poll_wait_secs, shutdown).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{BridgeAction, BridgeCmd, BridgeEvent};
    use sol_proto::{RelayDirection, open_envelope_v2, seal_envelope_v2};
    use std::collections::HashMap;
    use std::fs;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use tokio::sync::Mutex;

    static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(1);

    fn temp_workspace(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let seq = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sol-bridge-int-{tag}-{}-{nanos}-{seq}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn make_m2d_cmd(
        secret: &SecretKey,
        room_id: &str,
        seq: u64,
        boot_id: &str,
        cmd: &BridgeCmd,
    ) -> sol_proto::RelayEnvelopeV2 {
        let bytes = serde_json::to_vec(cmd).unwrap();
        seal_envelope_v2(
            secret.as_bytes(),
            room_id,
            RelayDirection::MobileToDesktop,
            seq,
            boot_id,
            now_unix_ms(),
            &bytes,
        )
        .unwrap()
    }

    #[test]
    fn cli_arg_parsing_supports_flags_env_secret_and_rejects_ssrf() {
        let secret_hex = hex::encode([0xABu8; 32]);
        let mut env_map = HashMap::new();
        env_map.insert(ENV_SECRET_HEX.to_string(), secret_hex.clone());
        env_map.insert("HOME".to_string(), "/tmp/fakehome".to_string());

        // Uses SOL_BRIDGE_SECRET_HEX fallback + default ReadOnly policy
        let parsed = parse_cli_args_with_env(
            [
                "--relay",
                "https://relay.example.com/v1/bridge",
                "--room",
                "room_cli_01",
                "--workspace",
                "/tmp",
            ],
            |k| env_map.get(k).cloned(),
        )
        .unwrap();

        match parsed {
            CliParseOutcome::Run(cfg) => {
                assert_eq!(cfg.relay_url, "https://relay.example.com/v1/bridge");
                assert_eq!(cfg.room_id, "room_cli_01");
                assert_eq!(cfg.policy, CommandPolicy::ReadOnly);
                assert_eq!(
                    cfg.state_file,
                    PathBuf::from("/tmp/fakehome/.sol-bridge/state-room_cli_01.json")
                );
            }
            CliParseOutcome::Help(_) => panic!("expected Run config"),
        }

        // Explicit --allow-write yields CommandPolicy::ReadWrite
        let parsed_rw = parse_cli_args_with_env(
            [
                "--relay=https://relay.example.com/v1",
                "--room=room_cli_rw",
                "--allow-write",
            ],
            |k| env_map.get(k).cloned(),
        )
        .unwrap();
        match parsed_rw {
            CliParseOutcome::Run(cfg) => {
                assert_eq!(cfg.policy, CommandPolicy::ReadWrite);
            }
            CliParseOutcome::Help(_) => panic!("expected Run config"),
        }

        // Explicit --secret-hex, --state-file, --allow-exec
        let parsed2 = parse_cli_args_with_env(
            [
                "--relay=https://relay.example.com/v1",
                "--room=room_cli_02",
                &format!("--secret-hex={secret_hex}"),
                "--state-file=/tmp/custom.state",
                "--allow-exec",
            ],
            |_| None,
        )
        .unwrap();
        match parsed2 {
            CliParseOutcome::Run(cfg) => {
                assert_eq!(cfg.policy, CommandPolicy::AllowExec);
                assert_eq!(cfg.state_file, PathBuf::from("/tmp/custom.state"));
            }
            CliParseOutcome::Help(_) => panic!("expected Run config"),
        }

        // SSRF relay URL rejected at CLI parse time
        let ssrf_err = parse_cli_args_with_env(
            [
                "--relay",
                "https://169.254.169.254/latest/meta-data",
                "--room",
                "room_cli_03",
                "--secret-hex",
                &secret_hex,
            ],
            |_| None,
        )
        .unwrap_err();
        assert!(matches!(ssrf_err, BridgeError::Protocol(ProtocolError::Ssrf(_))));
    }

    #[tokio::test]
    async fn engine_blocks_post_restart_command_replay_and_unauthenticated_poisoning() {
        let dir = temp_workspace("restart-replay");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("bridge.state.json");
        let secret = SecretKey::from_bytes([0x33u8; 32]);
        let room = "room_persist_01";

        let cfg = BridgeConfig {
            relay_url: "https://relay.example.com/v1".into(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadWrite,
            allow_loopback: false,
            poll_wait_secs: 5,
        };

        let cmd1 = BridgeCmd {
            cmd_id: "write-once".into(),
            action: BridgeAction::WriteFile,
            args: vec!["counter.txt".into(), "first-run".into()],
            cwd: None,
            timeout_ms: None,
        };
        let env1 = make_m2d_cmd(&secret, room, 1, "boot-1", &cmd1);

        // First run executes seq=1
        {
            let mut engine = BridgeEngine::new(&cfg).unwrap();
            let out = engine
                .handle_poll_response(RelayPollResp {
                    ok: true,
                    boot_id: "boot-1".into(),
                    current_seq: 1,
                    items: vec![env1.clone()],
                })
                .await
                .unwrap();
            assert_eq!(out.processed_commands, 1);
            assert_eq!(out.outgoing_pushes.len(), 1);
            assert_eq!(fs::read_to_string(ws.join("counter.txt")).unwrap(), "first-run");
        }

        // Modify file locally to verify a replayed write_file will NOT overwrite it after restart
        fs::write(ws.join("counter.txt"), "sentinel-after-restart").unwrap();

        // Simulate full restart of sol-bridge loading the persisted state file
        {
            let mut restarted = BridgeEngine::new(&cfg).unwrap();

            // 1. Replay of previously executed seq=1 MUST be rejected!
            let replay_out = restarted
                .handle_poll_response(RelayPollResp {
                    ok: true,
                    boot_id: "boot-1".into(),
                    current_seq: 1,
                    items: vec![env1.clone()],
                })
                .await
                .unwrap();
            assert_eq!(replay_out.processed_commands, 0);
            assert_eq!(replay_out.rejected_envelopes, 1);
            assert!(replay_out.outgoing_pushes.is_empty());
            assert_eq!(
                fs::read_to_string(ws.join("counter.txt")).unwrap(),
                "sentinel-after-restart"
            );

            // 2. Unauthenticated forged packet with huge seq=999_999 MUST NOT poison ReplayWindow64
            //    OR advance last_polled_seq when current_seq == 0!
            let mut forged = env1.clone();
            forged.seq = 999_999;
            let forged_out = restarted
                .handle_poll_response(RelayPollResp {
                    ok: true,
                    boot_id: "boot-1".into(),
                    current_seq: 0,
                    items: vec![forged],
                })
                .await
                .unwrap();
            assert_eq!(forged_out.processed_commands, 0);
            assert_eq!(forged_out.rejected_envelopes, 1);
            assert_eq!(restarted.state().replay_window.highest_seq, 1);
            assert_eq!(
                restarted.last_polled_seq(),
                1,
                "forged unauthenticated envelope MUST NOT advance last_polled_seq"
            );

            // 3. Legitimate seq=2 still succeeds cleanly!
            let cmd2 = BridgeCmd {
                cmd_id: "read-check".into(),
                action: BridgeAction::ReadFile,
                args: vec!["counter.txt".into()],
                cwd: None,
                timeout_ms: None,
            };
            let env2 = make_m2d_cmd(&secret, room, 2, "boot-1", &cmd2);
            let ok_out = restarted
                .handle_poll_response(RelayPollResp {
                    ok: true,
                    boot_id: "boot-1".into(),
                    current_seq: 2,
                    items: vec![env2],
                })
                .await
                .unwrap();
            assert_eq!(ok_out.processed_commands, 1);
            let pt = open_envelope_v2(
                secret.as_bytes(),
                room,
                RelayDirection::DesktopToMobile,
                &ok_out.outgoing_pushes[0].envelope,
            )
            .unwrap();
            let ev: BridgeEvent = serde_json::from_slice(&pt).unwrap();
            assert!(ev.ok);
            assert_eq!(ev.stdout, "sentinel-after-restart");
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn relay_boot_id_restart_resync_recovers_polling_over_http_without_stalling() {
        let dir = temp_workspace("boot-resync");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("bridge.state.json");
        let secret = SecretKey::from_bytes([0x77u8; 32]);
        let room = "room_resync_01";

        #[derive(Default)]
        struct MockRelayState {
            boot_id: String,
            current_seq: u64,
            queue: Vec<(u64, sol_proto::RelayEnvelopeV2)>,
            received_pushes: Vec<RelayPushReq>,
            seen_since_queries: Vec<u64>,
        }

        let cmd_boot1 = BridgeCmd {
            cmd_id: "c-boot1".into(),
            action: BridgeAction::Status,
            args: vec![],
            cwd: None,
            timeout_ms: None,
        };
        let env_boot1 = make_m2d_cmd(&secret, room, 5, "boot-1", &cmd_boot1);

        let relay_state = Arc::new(Mutex::new(MockRelayState {
            boot_id: "boot-1".into(),
            current_seq: 5,
            queue: vec![(5, env_boot1.clone())],
            received_pushes: Vec::new(),
            seen_since_queries: Vec::new(),
        }));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server_state = Arc::clone(&relay_state);
        let server_task = tokio::spawn(async move {
            loop {
                let (mut stream, _) = match listener.accept().await {
                    Ok(pair) => pair,
                    Err(_) => break,
                };
                let st = Arc::clone(&server_state);
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut tmp = [0u8; 4096];
                    let mut header_end = None;
                    let mut content_len = 0usize;

                    loop {
                        let n = match stream.read(&mut tmp).await {
                            Ok(0) | Err(_) => return,
                            Ok(n) => n,
                        };
                        buf.extend_from_slice(&tmp[..n]);
                        if header_end.is_none()
                            && let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n")
                        {
                            header_end = Some(pos + 4);
                            let hdrs = String::from_utf8_lossy(&buf[..pos]);
                            for line in hdrs.lines() {
                                if let Some((k, v)) = line.split_once(':')
                                    && k.eq_ignore_ascii_case("content-length")
                                {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                        if let Some(end) = header_end
                            && buf.len() >= end + content_len
                        {
                            break;
                        }
                    }

                    let end = header_end.unwrap();
                    let req_head = String::from_utf8_lossy(&buf[..end]).into_owned();
                    let req_line = req_head.lines().next().unwrap_or("");
                    let mut parts = req_line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let target = parts.next().unwrap_or("/");
                    let body = &buf[end..end + content_len];

                    let resp_body = if method == "GET" && target.starts_with("/poll") {
                        let mut since = 0u64;
                        if let Some((_, qs)) = target.split_once('?') {
                            for kv in qs.split('&') {
                                if let Some(("since", v)) = kv.split_once('=') {
                                    since = v.parse().unwrap_or(0);
                                }
                            }
                        }
                        let mut guard = st.lock().await;
                        guard.seen_since_queries.push(since);
                        let items: Vec<_> = guard
                            .queue
                            .iter()
                            .filter(|(qseq, _)| *qseq > since)
                            .map(|(_, env)| env.clone())
                            .collect();
                        let resp = RelayPollResp {
                            ok: true,
                            boot_id: guard.boot_id.clone(),
                            current_seq: guard.current_seq,
                            items,
                        };
                        serde_json::to_vec(&resp).unwrap()
                    } else if method == "POST" && target == "/push" {
                        let push_req: RelayPushReq = serde_json::from_slice(body).unwrap();
                        st.lock().await.received_pushes.push(push_req);
                        br#"{"ok":true}"#.to_vec()
                    } else {
                        br#"{"ok":false}"#.to_vec()
                    };

                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        resp_body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&resp_body).await;
                });
            }
        });

        let relay_url = format!("http://{addr}");
        let cfg = BridgeConfig {
            relay_url: relay_url.clone(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadWrite,
            allow_loopback: true,
            poll_wait_secs: 0,
        };

        let relay_client = RelayClient::new(&relay_url, true, room, &secret).unwrap();
        let mut engine = BridgeEngine::new(&cfg).unwrap();

        // Poll 1: receives seq=5 under boot-1 -> last_polled_seq becomes 5
        let out1 = engine.poll_once(&relay_client, 0).await.unwrap();
        assert_eq!(out1.processed_commands, 1);
        assert_eq!(engine.state().boot_id, "boot-1");
        assert_eq!(engine.last_polled_seq(), 5);

        // Simulate RELAY RESTART: new boot_id="boot-2", relay queue resets to current_seq=1
        // containing both an old replayed envelope (seq=5) and a fresh command (seq=6)!
        let cmd_boot2 = BridgeCmd {
            cmd_id: "c-boot2".into(),
            action: BridgeAction::WriteFile,
            args: vec!["recovered.txt".into(), "alive-after-relay-restart".into()],
            cwd: None,
            timeout_ms: None,
        };
        let env_boot2 = make_m2d_cmd(&secret, room, 6, "boot-2", &cmd_boot2);
        {
            let mut guard = relay_state.lock().await;
            guard.boot_id = "boot-2".into();
            guard.current_seq = 2;
            guard.queue = vec![(1, env_boot1.clone()), (2, env_boot2)];
        }

        // Poll 2: polls since=5, sees boot-2 with current_seq=2 < 5 and items=[]
        // -> triggers resync_immediately and resets last_polled_seq=0!
        let out2 = engine.poll_once(&relay_client, 0).await.unwrap();
        assert!(out2.resync_immediately);
        assert_eq!(engine.state().boot_id, "boot-2");
        assert_eq!(engine.last_polled_seq(), 0);
        // ReplayWindow64 MUST still remember seq=5!
        assert_eq!(engine.state().replay_window.highest_seq, 5);

        // Poll 3: polls since=0, receives queued items [seq=5 (replayed!), seq=6 (new!)]
        // -> rejects replayed seq=5, executes fresh seq=6 without stalling!
        let out3 = engine.poll_once(&relay_client, 0).await.unwrap();
        assert!(!out3.resync_immediately);
        assert_eq!(out3.rejected_envelopes, 1, "old seq=5 replay MUST be blocked after relay restart");
        assert_eq!(out3.processed_commands, 1, "new seq=6 MUST execute after resync");
        assert_eq!(engine.last_polled_seq(), 2);
        assert_eq!(
            fs::read_to_string(ws.join("recovered.txt")).unwrap(),
            "alive-after-relay-restart"
        );

        let guard = relay_state.lock().await;
        assert_eq!(guard.seen_since_queries, vec![0, 5, 0]);
        assert_eq!(guard.received_pushes.len(), 2);

        server_task.abort();
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn polling_loop_handles_transient_503_backoff_and_boot_resync_then_exits_cleanly() {
        let dir = temp_workspace("poll-loop");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("bridge.state.json");
        let secret = SecretKey::from_bytes([0x99u8; 32]);
        let room = "room_loop_01";

        let cmd1 = BridgeCmd {
            cmd_id: "loop-1".into(),
            action: BridgeAction::WriteFile,
            args: vec!["loop_ok.txt".into(), "resynced".into()],
            cwd: None,
            timeout_ms: None,
        };
        let env1 = make_m2d_cmd(&secret, room, 10, "boot-new", &cmd1);

        let poll_count = Arc::new(AtomicU64::new(0));
        let (done_tx, done_rx) = tokio::sync::oneshot::channel::<()>();
        let done_tx = Arc::new(Mutex::new(Some(done_tx)));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let srv_polls = Arc::clone(&poll_count);
        let srv_done = Arc::clone(&done_tx);
        let srv_env = env1.clone();
        let server_task = tokio::spawn(async move {
            loop {
                let (mut stream, _) = match listener.accept().await {
                    Ok(p) => p,
                    Err(_) => break,
                };
                let polls = Arc::clone(&srv_polls);
                let done = Arc::clone(&srv_done);
                let env = srv_env.clone();
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    let n = match stream.read(&mut buf).await {
                        Ok(0) | Err(_) => return,
                        Ok(n) => n,
                    };
                    let head = String::from_utf8_lossy(&buf[..n]);
                    let line = head.lines().next().unwrap_or("");
                    let mut parts = line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let target = parts.next().unwrap_or("/");

                    let (status_line, body) = if method == "GET" && target.starts_with("/poll") {
                        let step = polls.fetch_add(1, Ordering::SeqCst);
                        match step {
                            // 1st poll: transient 503 -> triggers backoff
                            0 => ("HTTP/1.1 503 Service Unavailable", br#"{"ok":false}"#.to_vec()),
                            // 2nd poll: relay restarted (boot-new, current_seq=1 < persisted 8), returns [] -> resync!
                            1 => {
                                let resp = RelayPollResp {
                                    ok: true,
                                    boot_id: "boot-new".into(),
                                    current_seq: 1,
                                    items: vec![],
                                };
                                ("HTTP/1.1 200 OK", serde_json::to_vec(&resp).unwrap())
                            }
                            // 3rd poll (since=0): delivers command!
                            _ => {
                                let resp = RelayPollResp {
                                    ok: true,
                                    boot_id: "boot-new".into(),
                                    current_seq: 1,
                                    items: vec![env],
                                };
                                ("HTTP/1.1 200 OK", serde_json::to_vec(&resp).unwrap())
                            }
                        }
                    } else if method == "POST" && target == "/push" {
                        if let Some(tx) = done.lock().await.take() {
                            let _ = tx.send(());
                        }
                        ("HTTP/1.1 200 OK", br#"{"ok":true}"#.to_vec())
                    } else {
                        ("HTTP/1.1 404 Not Found", br#"{"ok":false}"#.to_vec())
                    };

                    let header = format!(
                        "{status_line}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&body).await;
                });
            }
        });

        // Pre-seed persisted state as if bridge previously polled up to seq=8 under "boot-old"
        let mut initial = BridgePersistedState::new(room);
        initial.boot_id = "boot-old".into();
        initial.last_polled_seq = 8;
        initial.replay_window.check_and_accept(8).unwrap();
        initial.save_atomic(&state_file).unwrap();

        let relay_url = format!("http://{addr}");
        let cfg = BridgeConfig {
            relay_url: relay_url.clone(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadWrite,
            allow_loopback: true,
            poll_wait_secs: 0,
        };

        let relay_client = RelayClient::new(&relay_url, true, room, &secret).unwrap();
        let mut engine = BridgeEngine::new(&cfg).unwrap();

        let shutdown = async {
            let _ = done_rx.await;
        };

        tokio::time::timeout(
            Duration::from_secs(5),
            run_polling_loop(&mut engine, &relay_client, 0, shutdown),
        )
        .await
        .expect("polling loop should recover and shut down within 5s")
        .unwrap();

        assert_eq!(engine.state().boot_id, "boot-new");
        assert_eq!(engine.state().replay_window.highest_seq, 10);
        assert_eq!(fs::read_to_string(ws.join("loop_ok.txt")).unwrap(), "resynced");

        server_task.abort();
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn pending_outgoing_persists_across_push_failure_and_restart_before_advancing_cursor() {
        let dir = temp_workspace("pending-outbox");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("bridge.state.json");
        let secret = SecretKey::from_bytes([0x44u8; 32]);
        let room = "room_outbox_01";

        let cmd = BridgeCmd {
            cmd_id: "outbox-cmd-1".into(),
            action: BridgeAction::Status,
            args: vec![],
            cwd: None,
            timeout_ms: None,
        };
        let env1 = make_m2d_cmd(&secret, room, 1, "boot-1", &cmd);

        let fail_pushes = Arc::new(std::sync::atomic::AtomicBool::new(true));
        let received_pushes = Arc::new(Mutex::new(Vec::<RelayPushReq>::new()));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let srv_fail = Arc::clone(&fail_pushes);
        let srv_pushes = Arc::clone(&received_pushes);
        let srv_env = env1.clone();
        let server_task = tokio::spawn(async move {
            loop {
                let (mut stream, _) = match listener.accept().await {
                    Ok(p) => p,
                    Err(_) => break,
                };
                let fail_flag = Arc::clone(&srv_fail);
                let pushes = Arc::clone(&srv_pushes);
                let env = srv_env.clone();
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut tmp = [0u8; 4096];
                    let mut header_end = None;
                    let mut content_len = 0usize;
                    loop {
                        let n = match stream.read(&mut tmp).await {
                            Ok(0) | Err(_) => return,
                            Ok(n) => n,
                        };
                        buf.extend_from_slice(&tmp[..n]);
                        if header_end.is_none()
                            && let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n")
                        {
                            header_end = Some(pos + 4);
                            let hdrs = String::from_utf8_lossy(&buf[..pos]);
                            for line in hdrs.lines() {
                                if let Some((k, v)) = line.split_once(':')
                                    && k.eq_ignore_ascii_case("content-length")
                                {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                        if let Some(end) = header_end
                            && buf.len() >= end + content_len
                        {
                            break;
                        }
                    }
                    let end = header_end.unwrap();
                    let head = String::from_utf8_lossy(&buf[..end]);
                    let line = head.lines().next().unwrap_or("");
                    let mut parts = line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let target = parts.next().unwrap_or("/");
                    let body = &buf[end..end + content_len];

                    let (status_line, resp_body) = if method == "GET" && target.starts_with("/poll")
                    {
                        let resp = RelayPollResp {
                            ok: true,
                            boot_id: "boot-1".into(),
                            current_seq: 1,
                            items: vec![env],
                        };
                        ("HTTP/1.1 200 OK", serde_json::to_vec(&resp).unwrap())
                    } else if method == "POST" && target == "/push" {
                        if fail_flag.load(Ordering::SeqCst) {
                            ("HTTP/1.1 503 Service Unavailable", br#"{"ok":false}"#.to_vec())
                        } else {
                            let req: RelayPushReq = serde_json::from_slice(body).unwrap();
                            pushes.lock().await.push(req);
                            ("HTTP/1.1 200 OK", br#"{"ok":true}"#.to_vec())
                        }
                    } else {
                        ("HTTP/1.1 404 Not Found", br#"{"ok":false}"#.to_vec())
                    };

                    let header = format!(
                        "{status_line}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        resp_body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&resp_body).await;
                });
            }
        });

        let relay_url = format!("http://{addr}");
        let cfg = BridgeConfig {
            relay_url: relay_url.clone(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadOnly,
            allow_loopback: true,
            poll_wait_secs: 0,
        };
        let relay_client = RelayClient::new(&relay_url, true, room, &secret).unwrap();

        // Attempt 1: push fails with 503 -> last_polled_seq MUST remain 0 AND reply persisted on disk!
        {
            let mut engine = BridgeEngine::new(&cfg).unwrap();
            assert!(engine.poll_once(&relay_client, 0).await.is_err());
            assert_eq!(engine.last_polled_seq(), 0);
            assert_eq!(engine.state().pending_outgoing.len(), 1);
            assert!(received_pushes.lock().await.is_empty());
        }

        // Relay recovers; simulate full process restart loading `state.json`
        fail_pushes.store(false, Ordering::SeqCst);
        {
            let mut restarted = BridgeEngine::new(&cfg).unwrap();
            assert_eq!(restarted.state().pending_outgoing.len(), 1);
            assert_eq!(restarted.last_polled_seq(), 0);

            // Next poll_once flushes persisted pending_outgoing FIRST, deduplicates seq=1 via ReplayWindow64,
            // and advances last_polled_seq to 1 without losing or duplicating the reply!
            let out = restarted.poll_once(&relay_client, 0).await.unwrap();
            assert_eq!(out.processed_commands, 0);
            assert_eq!(out.rejected_envelopes, 1);
            assert!(restarted.state().pending_outgoing.is_empty());
            assert_eq!(restarted.last_polled_seq(), 1);
        }

        let pushes = received_pushes.lock().await;
        assert_eq!(
            pushes.len(),
            1,
            "persisted reply MUST be delivered exactly once after restart"
        );

        server_task.abort();
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn shutdown_flushes_pending_outgoing_replies_cleanly() {
        let dir = temp_workspace("shutdown-flush");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("bridge.state.json");
        let secret = SecretKey::from_bytes([0x55u8; 32]);
        let room = "room_shutdown_01";

        let received_pushes = Arc::new(Mutex::new(Vec::<RelayPushReq>::new()));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let srv_pushes = Arc::clone(&received_pushes);
        let server_task = tokio::spawn(async move {
            loop {
                let (mut stream, _) = match listener.accept().await {
                    Ok(p) => p,
                    Err(_) => break,
                };
                let pushes = Arc::clone(&srv_pushes);
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut tmp = [0u8; 4096];
                    let mut header_end = None;
                    let mut content_len = 0usize;
                    loop {
                        let n = match stream.read(&mut tmp).await {
                            Ok(0) | Err(_) => return,
                            Ok(n) => n,
                        };
                        buf.extend_from_slice(&tmp[..n]);
                        if header_end.is_none()
                            && let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n")
                        {
                            header_end = Some(pos + 4);
                            let hdrs = String::from_utf8_lossy(&buf[..pos]);
                            for line in hdrs.lines() {
                                if let Some((k, v)) = line.split_once(':')
                                    && k.eq_ignore_ascii_case("content-length")
                                {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                        if let Some(end) = header_end
                            && buf.len() >= end + content_len
                        {
                            break;
                        }
                    }
                    let end = header_end.unwrap();
                    let head = String::from_utf8_lossy(&buf[..end]);
                    let line = head.lines().next().unwrap_or("");
                    let mut parts = line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let target = parts.next().unwrap_or("/");
                    let body = &buf[end..end + content_len];

                    let resp_body = if method == "POST" && target == "/push" {
                        let req: RelayPushReq = serde_json::from_slice(body).unwrap();
                        pushes.lock().await.push(req);
                        br#"{"ok":true}"#.to_vec()
                    } else {
                        let resp = RelayPollResp {
                            ok: true,
                            boot_id: "boot-1".into(),
                            current_seq: 0,
                            items: vec![],
                        };
                        serde_json::to_vec(&resp).unwrap()
                    };

                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        resp_body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&resp_body).await;
                });
            }
        });

        let relay_url = format!("http://{addr}");
        let cfg = BridgeConfig {
            relay_url: relay_url.clone(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadOnly,
            allow_loopback: true,
            poll_wait_secs: 0,
        };

        // Pre-seed a pending outgoing reply on disk
        let ev = BridgeEvent::success("pre-queued", "ok".into(), false);
        let out_env =
            seal_desktop_event(&secret, room, 1, "boot-1", now_unix_ms(), &ev).unwrap();
        let mut initial = BridgePersistedState::new(room);
        initial.enqueue_pending_outgoing(build_push_request(&secret, room, out_env));
        initial.save_atomic(&state_file).unwrap();

        let relay_client = RelayClient::new(&relay_url, true, room, &secret).unwrap();
        let mut engine = BridgeEngine::new(&cfg).unwrap();

        // Immediate shutdown signal -> polling loop MUST flush pending_outgoing cleanly before exit!
        run_polling_loop(&mut engine, &relay_client, 0, async {}).await.unwrap();

        assert!(engine.state().pending_outgoing.is_empty());
        assert_eq!(received_pushes.lock().await.len(), 1);

        server_task.abort();
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn polling_loop_throttles_fast_empty_long_poll_responses() {
        use std::sync::Arc;
        use std::sync::atomic::{AtomicUsize, Ordering};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let dir = temp_workspace("idle-poll-throttle");
        let ws = dir.join("ws");
        fs::create_dir_all(&ws).unwrap();
        let state_file = dir.join("state.json");
        let secret = SecretKey::from_hex(&"55".repeat(32)).unwrap();
        let room = "room-idle-throttle";

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let poll_hits = Arc::new(AtomicUsize::new(0));
        let srv_hits = Arc::clone(&poll_hits);

        let server_task = tokio::spawn(async move {
            loop {
                let (mut stream, _) = match listener.accept().await {
                    Ok(p) => p,
                    Err(_) => break,
                };
                let hits = Arc::clone(&srv_hits);
                tokio::spawn(async move {
                    let mut tmp = [0u8; 4096];
                    let _ = stream.read(&mut tmp).await;
                    hits.fetch_add(1, Ordering::SeqCst);
                    // Simulate unregistered/expired room returning empty 200 immediately in 0ms
                    let resp = RelayPollResp {
                        ok: true,
                        boot_id: "boot-unreg".into(),
                        current_seq: 0,
                        items: vec![],
                    };
                    let body = serde_json::to_vec(&resp).unwrap();
                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(header.as_bytes()).await;
                    let _ = stream.write_all(&body).await;
                });
            }
        });

        let relay_url = format!("http://{addr}");
        let cfg = BridgeConfig {
            relay_url: relay_url.clone(),
            room_id: room.into(),
            secret: secret.clone(),
            workspace: ws.clone(),
            state_file: state_file.clone(),
            policy: CommandPolicy::ReadOnly,
            allow_loopback: true,
            poll_wait_secs: 20,
        };
        let relay_client =
            RelayClient::new_with_poll_wait(&relay_url, true, room, &secret, 20).unwrap();
        let mut engine = BridgeEngine::new(&cfg).unwrap();

        // Run for 300ms: without idle throttle this would spin hundreds of polls;
        // with the 1200ms throttle it MUST issue at most 1 poll and exit cleanly on shutdown!
        run_polling_loop(
            &mut engine,
            &relay_client,
            20,
            tokio::time::sleep(Duration::from_millis(300)),
        )
        .await
        .unwrap();

        let count = poll_hits.load(Ordering::SeqCst);
        assert_eq!(
            count, 1,
            "fast empty long-poll MUST throttle to avoid 0ms 429 spin storm, got {count} hits"
        );

        server_task.abort();
        let _ = fs::remove_dir_all(&dir);
    }
}
