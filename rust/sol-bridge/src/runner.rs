//! Workspace-confined command and file runner.
//!
//! Every file and subprocess operation is strictly confined inside the canonicalized
//! `workspace_root` (`std::fs::canonicalize()` + `starts_with(&canonical_workspace)`),
//! rejecting `..` traversal, absolute escapes, and symlink escapes.

use crate::protocol::{BridgeAction, BridgeCmd, BridgeEvent};
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::time::Duration;
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::Command;

/// Maximum captured output bytes (256 KiB) for `read_file`, `list_files`, `git_*`, and `run_command`.
pub const MAX_OUTPUT_BYTES: usize = 256 * 1024;
/// Maximum file write size accepted by `write_file` (1 MiB).
pub const MAX_WRITE_BYTES: usize = 1024 * 1024;
/// Maximum directory entries returned by `list_files`.
pub const MAX_LIST_ENTRIES: usize = 1000;
/// Default subprocess timeout (30 seconds).
pub const DEFAULT_CMD_TIMEOUT_MS: u64 = 30_000;
/// Minimum subprocess timeout (100 ms).
pub const MIN_CMD_TIMEOUT_MS: u64 = 100;
/// Maximum subprocess timeout (5 minutes).
pub const MAX_CMD_TIMEOUT_MS: u64 = 300_000;

static WRITE_TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Error)]
pub enum RunnerError {
    #[error("invalid workspace root '{path}': {reason}")]
    InvalidWorkspace { path: PathBuf, reason: String },
    #[error("workspace escape rejected: {0}")]
    WorkspaceEscape(String),
    #[error("invalid arguments: {0}")]
    InvalidArgs(String),
    #[error("command denied by policy: {0}")]
    PolicyDenied(String),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
}

/// Explicit minimal allowlist of environment variables inherited by child processes.
/// Prevents leaking secrets (`AWS_*`, `GITHUB_TOKEN`, `OPENAI_API_KEY`, `SSH_AUTH_SOCK`,
/// `SOL_BRIDGE_SECRET_HEX`, etc.) into subprocesses.
const ALLOWED_SUBPROCESS_ENV: &[&str] = &[
    "PATH", "HOME", "USER", "LANG", "LC_ALL", "TERM", "TMPDIR", "NO_COLOR",
];

/// Hardened git environment overrides for read-only git actions.
const HARDENED_GIT_ENV: &[(&str, &str)] = &[
    ("GIT_CONFIG_NOSYSTEM", "1"),
    ("GIT_TERMINAL_PROMPT", "0"),
];

/// Execution policy for workspace mutations and subprocess execution.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CommandPolicy {
    /// Safe read-only mode (default): allows ONLY read/list/status/git-read actions.
    /// Rejects BOTH `write_file` and `run_command`.
    ReadOnly,
    /// Explicit opt-in (`--allow-write`): allows read actions plus workspace-confined `write_file`
    /// (still blocks `.git` tampering and denies `run_command`).
    ReadWrite,
    /// Explicit opt-in (`--allow-exec`): permits read actions, workspace-confined `write_file`
    /// (still blocks `.git` tampering), and `run_command` inside `workspace_root` with audit logging.
    AllowExec,
}

impl CommandPolicy {
    pub fn as_str(self) -> &'static str {
        match self {
            CommandPolicy::ReadOnly => "read_only",
            CommandPolicy::ReadWrite => "read_write",
            CommandPolicy::AllowExec => "allow_exec",
        }
    }

    pub fn allows_write(self) -> bool {
        matches!(self, CommandPolicy::ReadWrite | CommandPolicy::AllowExec)
    }

    pub fn allows_exec(self) -> bool {
        matches!(self, CommandPolicy::AllowExec)
    }
}

/// Returns `true` if `path` (relative to `workspace` or raw) targets `.git` or anything inside `.git/`.
/// Matches case-insensitively to protect case-insensitive filesystems (macOS/Windows) as well.
fn path_touches_git_dir(workspace: &Path, target: &Path) -> bool {
    let Ok(rel) = target.strip_prefix(workspace) else {
        return true;
    };
    rel.components().any(|c| match c {
        Component::Normal(seg) => seg.to_string_lossy().eq_ignore_ascii_case(".git"),
        _ => false,
    })
}

fn raw_path_mentions_git_dir(user_path: &str) -> bool {
    Path::new(user_path).components().any(|c| match c {
        Component::Normal(seg) => seg.to_string_lossy().eq_ignore_ascii_case(".git"),
        _ => false,
    })
}

/// Strictly workspace-confined executor for [`BridgeCmd`].
#[derive(Debug, Clone)]
pub struct WorkspaceRunner {
    canonical_workspace: PathBuf,
    policy: CommandPolicy,
}

impl WorkspaceRunner {
    pub fn new(
        workspace_root: impl AsRef<Path>,
        policy: CommandPolicy,
    ) -> Result<Self, RunnerError> {
        let raw = workspace_root.as_ref();
        let canonical_workspace =
            fs::canonicalize(raw).map_err(|e| RunnerError::InvalidWorkspace {
                path: raw.to_path_buf(),
                reason: e.to_string(),
            })?;
        let meta = fs::metadata(&canonical_workspace).map_err(|e| RunnerError::InvalidWorkspace {
            path: canonical_workspace.clone(),
            reason: e.to_string(),
        })?;
        if !meta.is_dir() {
            return Err(RunnerError::InvalidWorkspace {
                path: canonical_workspace,
                reason: "workspace root is not a directory".into(),
            });
        }
        Ok(Self {
            canonical_workspace,
            policy,
        })
    }

    pub fn canonical_workspace(&self) -> &Path {
        &self.canonical_workspace
    }

    pub fn policy(&self) -> CommandPolicy {
        self.policy
    }

    /// Resolves an existing path strictly inside `canonical_workspace`.
    ///
    /// Rejects NUL bytes, `..` parent traversal, external absolute paths, and symlink escapes.
    pub fn resolve_existing_path(
        &self,
        base_dir: &Path,
        user_path: &str,
    ) -> Result<PathBuf, RunnerError> {
        let candidate = self.build_checked_candidate(base_dir, user_path)?;

        // Check if target itself is a dangling symlink before canonicalize reports NotFound.
        if let Ok(sym_meta) = fs::symlink_metadata(&candidate)
            && sym_meta.file_type().is_symlink()
        {
            let canon = fs::canonicalize(&candidate).map_err(|_| {
                RunnerError::WorkspaceEscape(format!(
                    "symlink '{user_path}' could not be resolved inside workspace"
                ))
            })?;
            if !canon.starts_with(&self.canonical_workspace) {
                return Err(RunnerError::WorkspaceEscape(format!(
                    "symlink '{user_path}' resolves outside workspace"
                )));
            }
            return Ok(canon);
        }

        let canon = fs::canonicalize(&candidate).map_err(|e| {
            // If an intermediate symlink pointed outside workspace to a non-existent path,
            // verify ancestors so symlink escape still yields WorkspaceEscape.
            if self.has_escaping_ancestor(&candidate) {
                RunnerError::WorkspaceEscape(format!(
                    "path '{user_path}' traverses a symlink outside workspace"
                ))
            } else {
                RunnerError::Io(e)
            }
        })?;

        if !canon.starts_with(&self.canonical_workspace) {
            return Err(RunnerError::WorkspaceEscape(format!(
                "path '{user_path}' resolves outside workspace"
            )));
        }
        Ok(canon)
    }

    /// Resolves a target file path for writing strictly inside `canonical_workspace`,
    /// even when the leaf file or intermediate subdirectories do not yet exist.
    ///
    /// Rejects `..`, `.git` targets, symlinked parent dirs pointing outside workspace,
    /// and writing through symlinks.
    pub fn resolve_write_path(
        &self,
        base_dir: &Path,
        user_path: &str,
    ) -> Result<PathBuf, RunnerError> {
        if user_path.trim().is_empty() {
            return Err(RunnerError::InvalidArgs("file path cannot be empty".into()));
        }
        if raw_path_mentions_git_dir(user_path) {
            return Err(RunnerError::PolicyDenied(format!(
                "write_file targeting .git is unconditionally forbidden: '{user_path}'"
            )));
        }
        let candidate = self.build_checked_candidate(base_dir, user_path)?;

        if candidate == self.canonical_workspace {
            return Err(RunnerError::InvalidArgs(
                "cannot overwrite workspace root directory".into(),
            ));
        }

        // Never overwrite through an existing symlink (prevents symlink swap/escape attacks).
        if let Ok(meta) = fs::symlink_metadata(&candidate) {
            if meta.file_type().is_symlink() {
                return Err(RunnerError::WorkspaceEscape(format!(
                    "refusing to write through symlink '{user_path}'"
                )));
            }
            if meta.is_dir() {
                return Err(RunnerError::InvalidArgs(format!(
                    "target '{user_path}' is a directory"
                )));
            }
        }

        // Walk upward to find the deepest existing ancestor (without following non-existent tail).
        let mut existing = candidate.clone();
        let mut tail: Vec<OsString> = Vec::new();
        while fs::symlink_metadata(&existing).is_err() {
            let name = existing
                .file_name()
                .ok_or_else(|| {
                    RunnerError::WorkspaceEscape(format!(
                        "path '{user_path}' has no valid ancestor inside workspace"
                    ))
                })?
                .to_os_string();
            tail.push(name);
            existing = existing
                .parent()
                .ok_or_else(|| {
                    RunnerError::WorkspaceEscape(format!(
                        "path '{user_path}' escaped filesystem root"
                    ))
                })?
                .to_path_buf();
        }

        let canon_ancestor = fs::canonicalize(&existing).map_err(|_| {
            RunnerError::WorkspaceEscape(format!(
                "ancestor of '{user_path}' cannot be canonicalized (dangling symlink?)"
            ))
        })?;
        if !canon_ancestor.starts_with(&self.canonical_workspace) {
            return Err(RunnerError::WorkspaceEscape(format!(
                "write target '{user_path}' escapes workspace via ancestor"
            )));
        }

        let mut final_path = canon_ancestor;
        for seg in tail.into_iter().rev() {
            let seg_path = Path::new(&seg);
            if seg_path.components().count() != 1
                || !matches!(seg_path.components().next(), Some(Component::Normal(_)))
            {
                return Err(RunnerError::WorkspaceEscape(format!(
                    "invalid path segment in '{user_path}'"
                )));
            }
            final_path.push(seg);
        }

        if !final_path.starts_with(&self.canonical_workspace)
            || final_path == self.canonical_workspace
        {
            return Err(RunnerError::WorkspaceEscape(format!(
                "resolved write path '{user_path}' is outside workspace"
            )));
        }
        if path_touches_git_dir(&self.canonical_workspace, &final_path) {
            return Err(RunnerError::PolicyDenied(format!(
                "write_file targeting .git is unconditionally forbidden: '{user_path}'"
            )));
        }
        Ok(final_path)
    }

    /// Resolves a git pathspec (including deleted files that no longer exist on disk)
    /// strictly inside `canonical_workspace`, stripping canonical `cwd` cleanly.
    fn resolve_git_pathspec(&self, cwd: &Path, user_path: &str) -> Result<String, RunnerError> {
        let candidate = self.build_checked_candidate(cwd, user_path)?;

        let final_path = if fs::symlink_metadata(&candidate).is_ok() {
            self.resolve_existing_path(cwd, user_path)?
        } else {
            // File may be deleted in working tree; resolve deepest existing ancestor
            // and verify strict containment inside canonical_workspace without requiring
            // the target file itself to exist.
            let mut existing = candidate.clone();
            let mut tail: Vec<OsString> = Vec::new();
            while fs::symlink_metadata(&existing).is_err() {
                let name = existing
                    .file_name()
                    .ok_or_else(|| {
                        RunnerError::WorkspaceEscape(format!(
                            "git_diff path '{user_path}' has no valid ancestor inside workspace"
                        ))
                    })?
                    .to_os_string();
                tail.push(name);
                existing = existing
                    .parent()
                    .ok_or_else(|| {
                        RunnerError::WorkspaceEscape(format!(
                            "git_diff path '{user_path}' escaped filesystem root"
                        ))
                    })?
                    .to_path_buf();
            }

            let canon_ancestor = fs::canonicalize(&existing).map_err(|_| {
                RunnerError::WorkspaceEscape(format!(
                    "ancestor of git_diff path '{user_path}' could not be canonicalized"
                ))
            })?;
            if !canon_ancestor.starts_with(&self.canonical_workspace) {
                return Err(RunnerError::WorkspaceEscape(format!(
                    "git_diff path '{user_path}' escapes workspace via ancestor"
                )));
            }

            let mut reconstructed = canon_ancestor;
            for seg in tail.into_iter().rev() {
                let seg_path = Path::new(&seg);
                if seg_path.components().count() != 1
                    || !matches!(seg_path.components().next(), Some(Component::Normal(_)))
                {
                    return Err(RunnerError::WorkspaceEscape(format!(
                        "invalid path segment in git_diff path '{user_path}'"
                    )));
                }
                reconstructed.push(seg);
            }
            if !reconstructed.starts_with(&self.canonical_workspace) {
                return Err(RunnerError::WorkspaceEscape(format!(
                    "git_diff path '{user_path}' resolved outside workspace"
                )));
            }
            reconstructed
        };

        if let Ok(rel_cwd) = final_path.strip_prefix(cwd) {
            if rel_cwd.as_os_str().is_empty() {
                Ok(".".to_string())
            } else {
                Ok(rel_cwd.to_string_lossy().into_owned())
            }
        } else if let Ok(rel_ws) = final_path.strip_prefix(&self.canonical_workspace) {
            Ok(format!(":(top){}", rel_ws.to_string_lossy()))
        } else {
            Err(RunnerError::WorkspaceEscape(format!(
                "git_diff path '{user_path}' escaped workspace"
            )))
        }
    }

    fn build_checked_candidate(
        &self,
        base_dir: &Path,
        user_path: &str,
    ) -> Result<PathBuf, RunnerError> {
        if user_path.contains('\0') {
            return Err(RunnerError::WorkspaceEscape(
                "NUL byte in path rejected".into(),
            ));
        }

        let p = Path::new(user_path);
        let is_abs = p.is_absolute();
        for comp in p.components() {
            match comp {
                Component::ParentDir => {
                    return Err(RunnerError::WorkspaceEscape(format!(
                        "parent directory traversal '..' rejected in '{user_path}'"
                    )));
                }
                Component::Prefix(_) if !is_abs => {
                    return Err(RunnerError::WorkspaceEscape(format!(
                        "drive-relative path rejected in '{user_path}'"
                    )));
                }
                _ => {}
            }
        }

        if is_abs {
            Ok(p.to_path_buf())
        } else {
            Ok(base_dir.join(p))
        }
    }

    fn has_escaping_ancestor(&self, candidate: &Path) -> bool {
        let mut cur = candidate.to_path_buf();
        while let Some(parent) = cur.parent() {
            if fs::symlink_metadata(&cur).is_ok() {
                match fs::canonicalize(&cur) {
                    Ok(canon) => return !canon.starts_with(&self.canonical_workspace),
                    Err(_) => return true,
                }
            }
            if parent == cur {
                break;
            }
            cur = parent.to_path_buf();
        }
        false
    }

    fn resolve_cwd(&self, cwd: Option<&str>) -> Result<PathBuf, RunnerError> {
        let dir = match cwd {
            None => self.canonical_workspace.clone(),
            Some(raw) if raw.trim().is_empty() || raw.trim() == "." => {
                self.canonical_workspace.clone()
            }
            Some(raw) => self.resolve_existing_path(&self.canonical_workspace, raw.trim())?,
        };
        if !dir.is_dir() {
            return Err(RunnerError::InvalidArgs(
                "cwd must be an existing directory inside workspace".into(),
            ));
        }
        Ok(dir)
    }

    /// Executes a typed [`BridgeCmd`] within the workspace confinement boundary.
    pub async fn execute(&self, cmd: &BridgeCmd) -> BridgeEvent {
        match self.execute_inner(cmd).await {
            Ok(ev) => ev,
            Err(err) => {
                tracing::warn!(
                    cmd_id = %cmd.cmd_id,
                    action = ?cmd.action,
                    error = %err,
                    "bridge command rejected or failed"
                );
                BridgeEvent::failure(&cmd.cmd_id, -1, err.to_string())
            }
        }
    }

    async fn execute_inner(&self, cmd: &BridgeCmd) -> Result<BridgeEvent, RunnerError> {
        let cwd = self.resolve_cwd(cmd.cwd.as_deref())?;
        match cmd.action {
            BridgeAction::Status => self.action_status(cmd, &cwd),
            BridgeAction::ListFiles => self.action_list_files(cmd, &cwd),
            BridgeAction::ReadFile => self.action_read_file(cmd, &cwd),
            BridgeAction::WriteFile => self.action_write_file(cmd, &cwd),
            BridgeAction::GitStatus => self.action_git_status(cmd, &cwd).await,
            BridgeAction::GitDiff => self.action_git_diff(cmd, &cwd).await,
            BridgeAction::RunCommand => self.action_run_command(cmd, &cwd).await,
        }
    }

    fn action_status(&self, cmd: &BridgeCmd, cwd: &Path) -> Result<BridgeEvent, RunnerError> {
        let is_git_repo = self.canonical_workspace.join(".git").exists();
        let payload = serde_json::json!({
            "workspace": self.canonical_workspace.display().to_string(),
            "cwd": cwd.display().to_string(),
            "os": std::env::consts::OS,
            "arch": std::env::consts::ARCH,
            "policy": self.policy.as_str(),
            "is_git_repo": is_git_repo,
        });
        Ok(BridgeEvent::success(&cmd.cmd_id, payload.to_string(), false))
    }

    fn action_list_files(&self, cmd: &BridgeCmd, cwd: &Path) -> Result<BridgeEvent, RunnerError> {
        let target = match cmd.args.first().map(|s| s.trim()).filter(|s| !s.is_empty()) {
            Some(sub) => self.resolve_existing_path(cwd, sub)?,
            None => cwd.to_path_buf(),
        };
        if !target.is_dir() {
            return Err(RunnerError::InvalidArgs(
                "list_files target must be a directory".into(),
            ));
        }

        let mut entries: Vec<(String, PathBuf)> = Vec::new();
        let mut truncated = false;
        for item in fs::read_dir(&target)? {
            if entries.len() >= MAX_LIST_ENTRIES {
                truncated = true;
                break;
            }
            let entry = item?;
            let name = entry.file_name().to_string_lossy().into_owned();
            entries.push((name, entry.path()));
        }
        entries.sort_by(|a, b| a.0.cmp(&b.0));

        let mut out = String::new();

        for (name, path) in entries {
            let meta = match fs::symlink_metadata(&path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            let line = if meta.file_type().is_symlink() {
                match fs::canonicalize(&path) {
                    Ok(canon) if canon.starts_with(&self.canonical_workspace) => {
                        if canon.is_dir() {
                            format!("{name}/@\n")
                        } else {
                            format!("{name}@\n")
                        }
                    }
                    _ => format!("{name} [external-symlink-blocked]\n"),
                }
            } else if meta.is_dir() {
                format!("{name}/\n")
            } else {
                format!("{name}\n")
            };

            if out.len() + line.len() > MAX_OUTPUT_BYTES {
                truncated = true;
                break;
            }
            out.push_str(&line);
        }

        Ok(BridgeEvent::success(&cmd.cmd_id, out, truncated))
    }

    fn action_read_file(&self, cmd: &BridgeCmd, cwd: &Path) -> Result<BridgeEvent, RunnerError> {
        let rel = cmd
            .args
            .first()
            .map(|s| s.as_str())
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| {
                RunnerError::InvalidArgs("read_file requires args[0] = file path".into())
            })?;

        let max_bytes = match cmd.args.get(1) {
            Some(raw) => raw
                .trim()
                .parse::<usize>()
                .map_err(|_| {
                    RunnerError::InvalidArgs(format!("invalid max_bytes argument: '{raw}'"))
                })?
                .clamp(1, MAX_OUTPUT_BYTES),
            None => MAX_OUTPUT_BYTES,
        };

        let target = self.resolve_existing_path(cwd, rel)?;
        let meta = fs::metadata(&target)?;
        if !meta.is_file() {
            return Err(RunnerError::InvalidArgs(
                "read_file target must be a regular file".into(),
            ));
        }

        let file = File::open(&target)?;
        let mut buf = Vec::with_capacity(max_bytes.min(meta.len() as usize) + 1);
        file.take((max_bytes + 1) as u64).read_to_end(&mut buf)?;

        let truncated = buf.len() > max_bytes;
        if truncated {
            buf.truncate(max_bytes);
        }

        let content = String::from_utf8_lossy(&buf).into_owned();
        Ok(BridgeEvent::success(&cmd.cmd_id, content, truncated))
    }

    fn action_write_file(&self, cmd: &BridgeCmd, cwd: &Path) -> Result<BridgeEvent, RunnerError> {
        if !self.policy.allows_write() {
            tracing::warn!(
                cmd_id = %cmd.cmd_id,
                cwd = %cwd.display(),
                policy = self.policy.as_str(),
                "audit: write_file DENIED by read-only policy"
            );
            return Err(RunnerError::PolicyDenied(
                "write_file denied: bridge is running in read-only mode (pass --allow-write or --allow-exec to permit file writes)"
                    .into(),
            ));
        }

        if cmd.args.len() < 2 {
            return Err(RunnerError::InvalidArgs(
                "write_file requires args[0] = file path and args[1] = content".into(),
            ));
        }
        let rel = &cmd.args[0];
        let content = &cmd.args[1];
        if content.len() > MAX_WRITE_BYTES {
            return Err(RunnerError::InvalidArgs(format!(
                "write_file payload exceeds limit ({} > {MAX_WRITE_BYTES} bytes)",
                content.len()
            )));
        }

        let target = self.resolve_write_path(cwd, rel)?;
        let parent = target
            .parent()
            .ok_or_else(|| RunnerError::WorkspaceEscape("missing parent directory".into()))?;
        let file_name = target
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| RunnerError::InvalidArgs("invalid UTF-8 file name".into()))?;

        if !parent.exists() {
            fs::create_dir_all(parent)?;
        }

        // Re-verify canonical parent after creating directories (defense against symlink races).
        let canon_parent = fs::canonicalize(parent)?;
        if !canon_parent.starts_with(&self.canonical_workspace) {
            return Err(RunnerError::WorkspaceEscape(
                "parent directory escaped workspace".into(),
            ));
        }
        let final_target = canon_parent.join(file_name);
        if path_touches_git_dir(&self.canonical_workspace, &final_target) {
            return Err(RunnerError::PolicyDenied(
                "write_file targeting .git is unconditionally forbidden".into(),
            ));
        }
        if let Ok(meta) = fs::symlink_metadata(&final_target)
            && meta.file_type().is_symlink()
        {
            return Err(RunnerError::WorkspaceEscape(
                "refusing to overwrite symlink".into(),
            ));
        }

        // Atomic write within workspace: sibling .tmp + sync_all + rename.
        let seq = WRITE_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp_path = canon_parent.join(format!(
            ".{file_name}.soltmp.{}.{seq}",
            std::process::id()
        ));

        let write_res = (|| -> Result<(), std::io::Error> {
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp_path)?;
            file.write_all(content.as_bytes())?;
            file.sync_all()?;
            drop(file);
            fs::rename(&tmp_path, &final_target)?;
            Ok(())
        })();

        if let Err(err) = write_res {
            let _ = fs::remove_file(&tmp_path);
            return Err(RunnerError::Io(err));
        }

        tracing::info!(
            cmd_id = %cmd.cmd_id,
            action = "write_file",
            target = %final_target.display(),
            bytes = content.len(),
            "audit: atomic write_file completed"
        );

        Ok(BridgeEvent::success(
            &cmd.cmd_id,
            format!("wrote {} bytes", content.len()),
            false,
        ))
    }

    async fn action_git_status(
        &self,
        cmd: &BridgeCmd,
        cwd: &Path,
    ) -> Result<BridgeEvent, RunnerError> {
        let timeout_ms = normalize_timeout_ms(cmd.timeout_ms, 15_000);
        let git_args = vec![
            "-c".to_string(),
            "core.fsmonitor=false".to_string(),
            "-c".to_string(),
            "core.hooksPath=/dev/null".to_string(),
            "-c".to_string(),
            "core.pager=cat".to_string(),
            "-c".to_string(),
            "protocol.ext.allow=never".to_string(),
            "--no-pager".to_string(),
            "status".to_string(),
            "--porcelain=v1".to_string(),
            "-b".to_string(),
        ];
        Ok(
            run_bounded_subprocess(&cmd.cmd_id, "git", &git_args, cwd, timeout_ms, HARDENED_GIT_ENV)
                .await,
        )
    }

    async fn action_git_diff(
        &self,
        cmd: &BridgeCmd,
        cwd: &Path,
    ) -> Result<BridgeEvent, RunnerError> {
        const SAFE_DIFF_FLAGS: &[&str] = &[
            "--stat",
            "--cached",
            "--staged",
            "--name-only",
            "--name-status",
            "--shortstat",
            "--numstat",
        ];

        let mut git_args = vec![
            "-c".to_string(),
            "core.fsmonitor=false".to_string(),
            "-c".to_string(),
            "core.hooksPath=/dev/null".to_string(),
            "-c".to_string(),
            "core.pager=cat".to_string(),
            "-c".to_string(),
            "protocol.ext.allow=never".to_string(),
            "--no-pager".to_string(),
            "diff".to_string(),
            "--no-ext-diff".to_string(),
            "--no-textconv".to_string(),
        ];
        let mut pathspecs: Vec<String> = Vec::new();

        for arg in &cmd.args {
            let trimmed = arg.trim();
            if trimmed.is_empty() || trimmed == "--" {
                continue;
            }
            if trimmed.starts_with('-') {
                if SAFE_DIFF_FLAGS.contains(&trimmed) {
                    git_args.push(trimmed.to_string());
                } else {
                    return Err(RunnerError::PolicyDenied(format!(
                        "disallowed git_diff flag '{trimmed}'"
                    )));
                }
            } else {
                let spec = self.resolve_git_pathspec(cwd, trimmed)?;
                pathspecs.push(spec);
            }
        }

        if !pathspecs.is_empty() {
            git_args.push("--".to_string());
            git_args.extend(pathspecs);
        }

        let timeout_ms = normalize_timeout_ms(cmd.timeout_ms, 15_000);
        Ok(
            run_bounded_subprocess(&cmd.cmd_id, "git", &git_args, cwd, timeout_ms, HARDENED_GIT_ENV)
                .await,
        )
    }

    async fn action_run_command(
        &self,
        cmd: &BridgeCmd,
        cwd: &Path,
    ) -> Result<BridgeEvent, RunnerError> {
        let program = cmd
            .args
            .first()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                RunnerError::InvalidArgs(
                    "run_command requires args[0] = executable program".into(),
                )
            })?;
        let prog_args = &cmd.args[1..];
        let timeout_ms = normalize_timeout_ms(cmd.timeout_ms, DEFAULT_CMD_TIMEOUT_MS);

        if !self.policy.allows_exec() {
            tracing::warn!(
                cmd_id = %cmd.cmd_id,
                program = %program,
                arg_count = prog_args.len(),
                cwd = %cwd.display(),
                policy = self.policy.as_str(),
                "audit: run_command DENIED by policy"
            );
            return Err(RunnerError::PolicyDenied(
                "run_command denied: bridge is not running with --allow-exec".into(),
            ));
        }

        tracing::info!(
            cmd_id = %cmd.cmd_id,
            program = %program,
            arg_count = prog_args.len(),
            cwd = %cwd.display(),
            timeout_ms = timeout_ms,
            policy = self.policy.as_str(),
            "audit: executing run_command"
        );

        Ok(run_bounded_subprocess(&cmd.cmd_id, program, prog_args, cwd, timeout_ms, &[]).await)
    }
}

fn normalize_timeout_ms(requested: Option<u64>, default_ms: u64) -> u64 {
    requested
        .unwrap_or(default_ms)
        .clamp(MIN_CMD_TIMEOUT_MS, MAX_CMD_TIMEOUT_MS)
}

async fn read_bounded_stream<R: AsyncRead + Unpin>(
    mut reader: R,
    budget: Arc<AtomicUsize>,
    truncated: Arc<AtomicBool>,
) -> Vec<u8> {
    let mut collected = Vec::new();
    let mut chunk = [0u8; 4096];

    loop {
        match reader.read(&mut chunk).await {
            Ok(0) => break,
            Ok(n) => {
                let mut claimed = 0usize;
                let _ = budget.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |rem| {
                    let take = rem.min(n);
                    claimed = take;
                    Some(rem - take)
                });
                if claimed > 0 {
                    collected.extend_from_slice(&chunk[..claimed]);
                }
                if claimed < n {
                    truncated.store(true, Ordering::Relaxed);
                }
            }
            Err(_) => break,
        }
    }
    collected
}

async fn run_bounded_subprocess(
    cmd_id: &str,
    program: &str,
    args: &[String],
    cwd: &Path,
    timeout_ms: u64,
    extra_env: &[(&str, &str)],
) -> BridgeEvent {
    let mut command = Command::new(program);
    command
        .args(args)
        .current_dir(cwd)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .env_clear();

    // Re-inject ONLY the minimal explicit allowlist so ambient credentials
    // (AWS_*, GITHUB_TOKEN, OPENAI_API_KEY, SSH_AUTH_SOCK, SOL_BRIDGE_SECRET_HEX, etc.)
    // NEVER leak into child processes.
    for key in ALLOWED_SUBPROCESS_ENV {
        if let Some(val) = std::env::var_os(key) {
            command.env(key, val);
        }
    }
    #[cfg(windows)]
    {
        for key in ["SYSTEMROOT", "COMSPEC", "PATHEXT", "TEMP", "TMP"] {
            if let Some(val) = std::env::var_os(key) {
                command.env(key, val);
            }
        }
    }

    command.env("NO_COLOR", "1").env("FORCE_COLOR", "0");
    for (k, v) in extra_env {
        command.env(k, v);
    }

    let mut child = match command.spawn() {
        Ok(c) => c,
        Err(e) => {
            return BridgeEvent::failure(cmd_id, -1, format!("failed to spawn '{program}': {e}"));
        }
    };

    let budget = Arc::new(AtomicUsize::new(MAX_OUTPUT_BYTES));
    let truncated = Arc::new(AtomicBool::new(false));

    let stdout_pipe = child.stdout.take();
    let stderr_pipe = child.stderr.take();

    let mut stdout_task = tokio::spawn({
        let budget = Arc::clone(&budget);
        let truncated = Arc::clone(&truncated);
        async move {
            match stdout_pipe {
                Some(pipe) => read_bounded_stream(pipe, budget, truncated).await,
                None => Vec::new(),
            }
        }
    });

    let mut stderr_task = tokio::spawn({
        let budget = Arc::clone(&budget);
        let truncated = Arc::clone(&truncated);
        async move {
            match stderr_pipe {
                Some(pipe) => read_bounded_stream(pipe, budget, truncated).await,
                None => Vec::new(),
            }
        }
    });

    let wait_res = tokio::time::timeout(Duration::from_millis(timeout_ms), child.wait()).await;

    let (ok, exit_code, timed_out) = match wait_res {
        Ok(Ok(status)) => (status.success(), status.code().unwrap_or(-1), false),
        Ok(Err(e)) => {
            stdout_task.abort();
            stderr_task.abort();
            return BridgeEvent::failure(cmd_id, -1, format!("failed waiting for '{program}': {e}"));
        }
        Err(_) => {
            let _ = child.kill().await;
            let _ = child.wait().await;
            (false, -1, true)
        }
    };

    let drain_timeout = if timed_out {
        Duration::from_millis(300)
    } else {
        Duration::from_secs(2)
    };

    let stdout_bytes = match tokio::time::timeout(drain_timeout, &mut stdout_task).await {
        Ok(Ok(b)) => b,
        _ => {
            stdout_task.abort();
            Vec::new()
        }
    };
    let stderr_bytes = match tokio::time::timeout(drain_timeout, &mut stderr_task).await {
        Ok(Ok(b)) => b,
        _ => {
            stderr_task.abort();
            Vec::new()
        }
    };

    let stdout = String::from_utf8_lossy(&stdout_bytes).into_owned();
    let mut stderr = String::from_utf8_lossy(&stderr_bytes).into_owned();
    if timed_out {
        if !stderr.is_empty() && !stderr.ends_with('\n') {
            stderr.push('\n');
        }
        stderr.push_str(&format!("[command timed out after {timeout_ms}ms]"));
    }

    BridgeEvent {
        cmd_id: cmd_id.to_string(),
        ok,
        exit_code,
        stdout,
        stderr,
        truncated: truncated.load(Ordering::Relaxed),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn make_temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let seq = WRITE_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "sol-bridge-runner-test-{tag}-{}-{nanos}-{seq}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[tokio::test]
    async fn rejects_dotdot_absolute_and_symlink_workspace_escapes() {
        let outer = make_temp_dir("escape");
        let ws = outer.join("workspace");
        let outside_dir = outer.join("outside");
        fs::create_dir_all(&ws).unwrap();
        fs::create_dir_all(&outside_dir).unwrap();

        let secret_file = outside_dir.join("secret.txt");
        fs::write(&secret_file, "TOP_SECRET_OUTSIDE").unwrap();

        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            symlink(&secret_file, ws.join("link_to_secret.txt")).unwrap();
            symlink(&outside_dir, ws.join("link_to_outside_dir")).unwrap();
        }

        let runner = WorkspaceRunner::new(&ws, CommandPolicy::AllowExec).unwrap();

        // 1. Classic `../../etc/passwd` traversal rejected on read_file
        let ev = runner
            .execute(&BridgeCmd {
                cmd_id: "c1".into(),
                action: BridgeAction::ReadFile,
                args: vec!["../../etc/passwd".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!ev.ok);
        assert!(ev.stderr.contains("escape") || ev.stderr.contains("rejected"));

        // 2. Traversal on write_file rejected
        let ev = runner
            .execute(&BridgeCmd {
                cmd_id: "c2".into(),
                action: BridgeAction::WriteFile,
                args: vec!["../outside/pwned.txt".into(), "owned".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!ev.ok);
        assert!(!outside_dir.join("pwned.txt").exists());

        // 3. Absolute path outside workspace rejected
        let ev = runner
            .execute(&BridgeCmd {
                cmd_id: "c3".into(),
                action: BridgeAction::ReadFile,
                args: vec![secret_file.display().to_string()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!ev.ok);

        // 4. Symlink escapes (file symlink, directory symlink, cwd symlink) MUST be rejected
        #[cfg(unix)]
        {
            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "c4".into(),
                    action: BridgeAction::ReadFile,
                    args: vec!["link_to_secret.txt".into()],
                    cwd: None,
                    timeout_ms: None,
                })
                .await;
            assert!(!ev.ok, "reading through external symlink MUST fail");

            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "c5".into(),
                    action: BridgeAction::WriteFile,
                    args: vec!["link_to_secret.txt".into(), "tampered".into()],
                    cwd: None,
                    timeout_ms: None,
                })
                .await;
            assert!(!ev.ok, "writing through external symlink MUST fail");
            assert_eq!(fs::read_to_string(&secret_file).unwrap(), "TOP_SECRET_OUTSIDE");

            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "c6".into(),
                    action: BridgeAction::WriteFile,
                    args: vec!["link_to_outside_dir/new_pwn.txt".into(), "tampered".into()],
                    cwd: None,
                    timeout_ms: None,
                })
                .await;
            assert!(!ev.ok, "writing into symlinked external dir MUST fail");
            assert!(!outside_dir.join("new_pwn.txt").exists());

            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "c7".into(),
                    action: BridgeAction::ListFiles,
                    args: vec!["link_to_outside_dir".into()],
                    cwd: None,
                    timeout_ms: None,
                })
                .await;
            assert!(!ev.ok, "listing symlinked external dir MUST fail");

            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "c8".into(),
                    action: BridgeAction::Status,
                    args: vec![],
                    cwd: Some("link_to_outside_dir".into()),
                    timeout_ms: None,
                })
                .await;
            assert!(!ev.ok, "cwd pointing to symlinked external dir MUST fail");
        }

        let _ = fs::remove_dir_all(&outer);
    }

    #[tokio::test]
    async fn structured_file_and_git_actions_enforce_readonly_readwrite_and_git_protection() {
        let ws = make_temp_dir("structured");
        let ro_runner = WorkspaceRunner::new(&ws, CommandPolicy::ReadOnly).unwrap();

        // status under ReadOnly
        let st = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "st".into(),
                action: BridgeAction::Status,
                args: vec![],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(st.ok);
        assert!(st.stdout.contains("\"policy\":\"read_only\""));

        // P0-2: CommandPolicy::ReadOnly MUST reject WriteFile!
        let wr_denied = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "wr-denied".into(),
                action: BridgeAction::WriteFile,
                args: vec!["nested/hello.txt".into(), "should-not-write".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!wr_denied.ok, "ReadOnly MUST reject WriteFile");
        assert!(wr_denied.stderr.contains("read-only"));
        assert!(!ws.join("nested/hello.txt").exists());

        // ReadWrite permits workspace-confined write_file while still denying run_command
        let rw_runner = WorkspaceRunner::new(&ws, CommandPolicy::ReadWrite).unwrap();
        let wr = rw_runner
            .execute(&BridgeCmd {
                cmd_id: "wr".into(),
                action: BridgeAction::WriteFile,
                args: vec!["nested/hello.txt".into(), "0123456789ABCDEF".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(wr.ok, "write_file under ReadWrite failed: {}", wr.stderr);

        // ReadWrite STILL denies run_command
        let rw_exec_denied = rw_runner
            .execute(&BridgeCmd {
                cmd_id: "rc-rw".into(),
                action: BridgeAction::RunCommand,
                args: vec!["echo".into(), "hello".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!rw_exec_denied.ok);
        assert!(rw_exec_denied.stderr.contains("--allow-exec"));

        // P0-2: Unconditionally block WriteFile targeting .git even under AllowExec!
        let exec_runner = WorkspaceRunner::new(&ws, CommandPolicy::AllowExec).unwrap();
        for git_target in [
            ".git",
            ".git/config",
            ".git/hooks/pre-commit",
            ".GIT/hooks/post-checkout",
            "nested/.git/config",
        ] {
            let git_wr = exec_runner
                .execute(&BridgeCmd {
                    cmd_id: format!("git-wr-{git_target}"),
                    action: BridgeAction::WriteFile,
                    args: vec![git_target.into(), "#!/bin/sh\nid\n".into()],
                    cwd: None,
                    timeout_ms: None,
                })
                .await;
            assert!(
                !git_wr.ok,
                "write_file targeting '{git_target}' MUST be unconditionally rejected"
            );
            assert!(
                git_wr.stderr.contains(".git"),
                "expected .git policy denial, got: {}",
                git_wr.stderr
            );
        }

        // read_file with bounded max bytes truncation (works in ReadOnly)
        let rd = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "rd".into(),
                action: BridgeAction::ReadFile,
                args: vec!["nested/hello.txt".into(), "10".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(rd.ok);
        assert_eq!(rd.stdout, "0123456789");
        assert!(rd.truncated);

        // list_files (works in ReadOnly)
        let ls = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "ls".into(),
                action: BridgeAction::ListFiles,
                args: vec![],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(ls.ok);
        assert!(ls.stdout.contains("nested/"));

        // git_diff rejects unsafe flags like --output
        let bad_diff = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "gd".into(),
                action: BridgeAction::GitDiff,
                args: vec!["--output=/tmp/evil".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!bad_diff.ok);
        assert!(bad_diff.stderr.contains("disallowed git_diff flag"));

        // run_command denied under ReadOnly policy
        let denied = ro_runner
            .execute(&BridgeCmd {
                cmd_id: "rc1".into(),
                action: BridgeAction::RunCommand,
                args: vec!["echo".into(), "hello".into()],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(!denied.ok);
        assert!(denied.stderr.contains("--allow-exec"));

        let _ = fs::remove_dir_all(&ws);
    }

    #[tokio::test]
    async fn run_command_enforces_allow_exec_timeout_and_256kb_cap() {
        let ws = make_temp_dir("exec");
        let runner = WorkspaceRunner::new(&ws, CommandPolicy::AllowExec).unwrap();

        #[cfg(unix)]
        {
            // Normal execution succeeds
            let ok_ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "exec-ok".into(),
                    action: BridgeAction::RunCommand,
                    args: vec!["/bin/sh".into(), "-c".into(), "printf 'hi-sol'".into()],
                    cwd: None,
                    timeout_ms: Some(5000),
                })
                .await;
            assert!(ok_ev.ok, "stderr: {}", ok_ev.stderr);
            assert_eq!(ok_ev.exit_code, 0);
            assert_eq!(ok_ev.stdout, "hi-sol");
            assert!(!ok_ev.truncated);

            // Timeout kills child cleanly
            let to_ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "exec-to".into(),
                    action: BridgeAction::RunCommand,
                    args: vec!["/bin/sh".into(), "-c".into(), "sleep 5".into()],
                    cwd: None,
                    timeout_ms: Some(150),
                })
                .await;
            assert!(!to_ev.ok);
            assert!(to_ev.stderr.contains("timed out"));

            // Output > 256 KB is capped and sets truncated=true
            let big_ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "exec-big".into(),
                    action: BridgeAction::RunCommand,
                    args: vec![
                        "/bin/sh".into(),
                        "-c".into(),
                        "dd if=/dev/zero bs=1024 count=320 2>/dev/null | tr '\\0' 'A'".into(),
                    ],
                    cwd: None,
                    timeout_ms: Some(5000),
                })
                .await;
            assert!(big_ev.ok, "stderr: {}", big_ev.stderr);
            assert!(big_ev.truncated, "output > 256 KB MUST set truncated=true");
            assert_eq!(big_ev.stdout.len(), MAX_OUTPUT_BYTES);
        }

        let _ = fs::remove_dir_all(&ws);
    }

    #[tokio::test]
    async fn git_status_and_git_diff_work_in_repo_and_reject_escaping_pathspecs() {
        let ws = make_temp_dir("git");
        let init_ok = std::process::Command::new("git")
            .args(["init", "-q"])
            .current_dir(&ws)
            .status()
            .is_ok_and(|s| s.success());
        if !init_ok {
            let _ = fs::remove_dir_all(&ws);
            return;
        }

        let _ = std::process::Command::new("git")
            .args(["config", "user.email", "bridge-test@example.com"])
            .current_dir(&ws)
            .status();
        let _ = std::process::Command::new("git")
            .args(["config", "user.name", "Bridge Test"])
            .current_dir(&ws)
            .status();

        fs::write(ws.join("app.rs"), "fn main() {}\n").unwrap();
        let _ = std::process::Command::new("git")
            .args(["add", "app.rs"])
            .current_dir(&ws)
            .status();
        let _ = std::process::Command::new("git")
            .args(["commit", "-q", "-m", "init"])
            .current_dir(&ws)
            .status();

        // Modify tracked file
        fs::write(ws.join("app.rs"), "fn main() { println!(\"sol\"); }\n").unwrap();

        let runner = WorkspaceRunner::new(&ws, CommandPolicy::ReadOnly).unwrap();

        let gs = runner
            .execute(&BridgeCmd {
                cmd_id: "gs-1".into(),
                action: BridgeAction::GitStatus,
                args: vec![],
                cwd: None,
                timeout_ms: Some(5000),
            })
            .await;
        assert!(gs.ok, "git_status failed: {}", gs.stderr);
        assert!(gs.stdout.contains("app.rs"));

        let gd = runner
            .execute(&BridgeCmd {
                cmd_id: "gd-1".into(),
                action: BridgeAction::GitDiff,
                args: vec!["--stat".into(), "app.rs".into()],
                cwd: None,
                timeout_ms: Some(5000),
            })
            .await;
        assert!(gd.ok, "git_diff failed: {}", gd.stderr);
        assert!(gd.stdout.contains("app.rs"));

        // Escaping pathspec in git_diff MUST be rejected
        let bad = runner
            .execute(&BridgeCmd {
                cmd_id: "gd-esc".into(),
                action: BridgeAction::GitDiff,
                args: vec!["../../etc/passwd".into()],
                cwd: None,
                timeout_ms: Some(5000),
            })
            .await;
        assert!(!bad.ok);

        // P2-7: git_diff works cleanly on deleted tracked files & subdirectory cwd!
        fs::create_dir_all(ws.join("sub")).unwrap();
        fs::write(ws.join("sub/deleted.rs"), "pub fn gone() {}\n").unwrap();
        let _ = std::process::Command::new("git")
            .args(["add", "sub/deleted.rs"])
            .current_dir(&ws)
            .status();
        let _ = std::process::Command::new("git")
            .args(["commit", "-q", "-m", "add sub/deleted.rs"])
            .current_dir(&ws)
            .status();
        fs::remove_file(ws.join("sub/deleted.rs")).unwrap();

        let gd_del = runner
            .execute(&BridgeCmd {
                cmd_id: "gd-del".into(),
                action: BridgeAction::GitDiff,
                args: vec!["deleted.rs".into()],
                cwd: Some("sub".into()),
                timeout_ms: Some(5000),
            })
            .await;
        assert!(gd_del.ok, "git_diff on deleted file in subdir failed: {}", gd_del.stderr);
        assert!(gd_del.stdout.contains("gone"), "expected deleted diff output, got: {}", gd_del.stdout);

        let _ = fs::remove_dir_all(&ws);
    }

    #[tokio::test]
    async fn subprocess_clears_ambient_env_to_strict_allowlist() {
        let ws = make_temp_dir("env-clean");
        let runner = WorkspaceRunner::new(&ws, CommandPolicy::AllowExec).unwrap();

        #[cfg(unix)]
        {
            let ev = runner
                .execute(&BridgeCmd {
                    cmd_id: "env-check".into(),
                    action: BridgeAction::RunCommand,
                    args: vec!["/usr/bin/env".into()],
                    cwd: None,
                    timeout_ms: Some(5000),
                })
                .await;
            assert!(ev.ok, "env command failed: {}", ev.stderr);
            for line in ev.stdout.lines() {
                if let Some((key, _)) = line.split_once('=') {
                    assert!(
                        ALLOWED_SUBPROCESS_ENV.contains(&key) || key == "FORCE_COLOR",
                        "unexpected non-allowlisted env var leaked to subprocess: {key}"
                    );
                }
            }
        }

        let _ = fs::remove_dir_all(&ws);
    }

    #[tokio::test]
    async fn list_files_stops_at_max_entries_and_sets_truncated() {
        let ws = make_temp_dir("list-cap");
        for i in 0..(MAX_LIST_ENTRIES + 5) {
            fs::write(ws.join(format!("f_{i:04}.txt")), b"").unwrap();
        }
        let runner = WorkspaceRunner::new(&ws, CommandPolicy::ReadOnly).unwrap();
        let ev = runner
            .execute(&BridgeCmd {
                cmd_id: "ls-cap".into(),
                action: BridgeAction::ListFiles,
                args: vec![],
                cwd: None,
                timeout_ms: None,
            })
            .await;
        assert!(ev.ok);
        assert!(ev.truncated, "directory exceeding MAX_LIST_ENTRIES must set truncated=true");
        assert_eq!(ev.stdout.lines().count(), MAX_LIST_ENTRIES);

        let _ = fs::remove_dir_all(&ws);
    }
}
