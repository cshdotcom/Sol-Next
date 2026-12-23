// Copyright (c) 2026 codex go — Sol Next Project (Apache-2.0)

//! Zero-dependency POSIX PTY runtime for Sol Next's embedded Termux environment.
//!
//! Spawns real interactive shell sessions (`bash -l`, `codex`, `python3`, `bun`) attached to a
//! kernel pseudo-terminal (`/dev/ptmx` + `/dev/pts/N`) with proper `setsid()`, `TIOCSCTTY`,
//! `TIOCSWINSZ` resize, non-blocking `poll()` reads, and process-group signaling (`SIGINT`/`SIGKILL`).

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Deserialize)]
pub struct PtySpawnSpec {
    pub exec_path: String,
    pub argv: Vec<String>,
    pub envp: Vec<String>,
    pub cwd: String,
    #[serde(default = "default_rows")]
    pub rows: u16,
    #[serde(default = "default_cols")]
    pub cols: u16,
}

fn default_rows() -> u16 {
    24
}

fn default_cols() -> u16 {
    80
}

#[derive(Debug, Clone, Serialize)]
pub struct PtySpawnResult {
    pub ok: bool,
    pub master_fd: i32,
    pub pid: i32,
    pub error: String,
}

#[cfg(unix)]
mod unix_impl {
    use super::*;
    use std::ffi::{CStr, CString};
    use std::os::raw::{c_char, c_int, c_short, c_ulong, c_ushort, c_void};
    use std::sync::Mutex;

    static PTSNAME_LOCK: Mutex<()> = Mutex::new(());

    #[repr(C)]
    struct Winsize {
        ws_row: c_ushort,
        ws_col: c_ushort,
        ws_xpixel: c_ushort,
        ws_ypixel: c_ushort,
    }

    #[repr(C)]
    struct PollFd {
        fd: c_int,
        events: c_short,
        revents: c_short,
    }

    const O_RDWR: c_int = 2;
    const F_SETFD: c_int = 2;
    const FD_CLOEXEC: c_int = 1;
    const POLLIN: c_short = 0x0001;
    const POLLHUP: c_short = 0x0010;
    const POLLERR: c_short = 0x0008;
    const WNOHANG: c_int = 1;

    #[cfg(any(target_os = "android", target_os = "linux"))]
    const O_NOCTTY: c_int = 0x0100;
    #[cfg(target_os = "macos")]
    const O_NOCTTY: c_int = 0x20000;

    #[cfg(any(target_os = "android", target_os = "linux"))]
    const TIOCSCTTY: c_ulong = 0x540E;
    #[cfg(target_os = "macos")]
    const TIOCSCTTY: c_ulong = 0x2000_7461;

    #[cfg(any(target_os = "android", target_os = "linux"))]
    const TIOCSWINSZ: c_ulong = 0x5414;
    #[cfg(target_os = "macos")]
    const TIOCSWINSZ: c_ulong = 0x8008_7467;

    #[cfg(any(target_os = "android", target_os = "linux"))]
    const SIGWINCH: c_int = 28;
    #[cfg(target_os = "macos")]
    const SIGWINCH: c_int = 28;

    const SIGINT: c_int = 2;
    const SIGQUIT: c_int = 3;
    const SIGPIPE: c_int = 13;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    const SIGTSTP: c_int = 20;
    #[cfg(target_os = "macos")]
    const SIGTSTP: c_int = 18;
    const SIG_DFL: usize = 0;

    unsafe extern "C" {
        fn posix_openpt(flags: c_int) -> c_int;
        fn grantpt(fd: c_int) -> c_int;
        fn unlockpt(fd: c_int) -> c_int;
        fn ptsname(fd: c_int) -> *const c_char;
        fn open(path: *const c_char, oflag: c_int, ...) -> c_int;
        fn close(fd: c_int) -> c_int;
        fn fcntl(fd: c_int, cmd: c_int, ...) -> c_int;
        fn ioctl(fd: c_int, req: c_ulong, ...) -> c_int;
        fn fork() -> c_int;
        fn setsid() -> c_int;
        fn dup2(oldfd: c_int, newfd: c_int) -> c_int;
        fn chdir(path: *const c_char) -> c_int;
        fn execve(
            path: *const c_char,
            argv: *const *const c_char,
            envp: *const *const c_char,
        ) -> c_int;
        fn _exit(status: c_int) -> !;
        fn signal(sig: c_int, handler: usize) -> usize;
        fn kill(pid: c_int, sig: c_int) -> c_int;
        fn waitpid(pid: c_int, status: *mut c_int, options: c_int) -> c_int;
        fn read(fd: c_int, buf: *mut c_void, count: usize) -> isize;
        fn write(fd: c_int, buf: *const c_void, count: usize) -> isize;
        fn poll(fds: *mut PollFd, nfds: c_ulong, timeout: c_int) -> c_int;
    }

    pub fn spawn_pty(spec: &PtySpawnSpec) -> PtySpawnResult {
        if spec.exec_path.trim().is_empty() {
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "empty exec_path".to_string(),
            };
        }
        let Ok(exec_c) = CString::new(spec.exec_path.as_str()) else {
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "invalid exec_path NUL".to_string(),
            };
        };
        let Ok(cwd_c) = CString::new(if spec.cwd.is_empty() { "/" } else { spec.cwd.as_str() }) else {
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "invalid cwd NUL".to_string(),
            };
        };

        let mut argv_cs: Vec<CString> = Vec::with_capacity(spec.argv.len().max(1));
        if spec.argv.is_empty() {
            argv_cs.push(exec_c.clone());
        } else {
            for a in &spec.argv {
                let Ok(cs) = CString::new(a.as_str()) else {
                    return PtySpawnResult {
                        ok: false,
                        master_fd: -1,
                        pid: -1,
                        error: "invalid argv NUL".to_string(),
                    };
                };
                argv_cs.push(cs);
            }
        }
        let mut argv_ptrs: Vec<*const c_char> = argv_cs.iter().map(|s| s.as_ptr()).collect();
        argv_ptrs.push(core::ptr::null());

        let mut envp_cs: Vec<CString> = Vec::with_capacity(spec.envp.len());
        for e in &spec.envp {
            if let Ok(cs) = CString::new(e.as_str()) {
                envp_cs.push(cs);
            }
        }
        let mut envp_ptrs: Vec<*const c_char> = envp_cs.iter().map(|s| s.as_ptr()).collect();
        envp_ptrs.push(core::ptr::null());

        let master_fd = unsafe { posix_openpt(O_RDWR | O_NOCTTY) };
        if master_fd < 0 {
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "posix_openpt failed".to_string(),
            };
        }
        unsafe {
            fcntl(master_fd, F_SETFD, FD_CLOEXEC);
        }
        if unsafe { grantpt(master_fd) } != 0 || unsafe { unlockpt(master_fd) } != 0 {
            unsafe { close(master_fd) };
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "grantpt/unlockpt failed".to_string(),
            };
        }

        let slave_path = {
            let _guard = PTSNAME_LOCK.lock().ok();
            let raw_ptr = unsafe { ptsname(master_fd) };
            if raw_ptr.is_null() {
                unsafe { close(master_fd) };
                return PtySpawnResult {
                    ok: false,
                    master_fd: -1,
                    pid: -1,
                    error: "ptsname failed".to_string(),
                };
            }
            unsafe { CStr::from_ptr(raw_ptr) }.to_bytes().to_vec()
        };
        let Ok(slave_c) = CString::new(slave_path) else {
            unsafe { close(master_fd) };
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "invalid slave ptsname".to_string(),
            };
        };

        let slave_fd = unsafe { open(slave_c.as_ptr(), O_RDWR | O_NOCTTY, 0) };
        if slave_fd < 0 {
            unsafe { close(master_fd) };
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "open slave pty failed".to_string(),
            };
        }
        unsafe {
            fcntl(slave_fd, F_SETFD, FD_CLOEXEC);
        }

        let ws = Winsize {
            ws_row: spec.rows.clamp(8, 200),
            ws_col: spec.cols.clamp(20, 320),
            ws_xpixel: 0,
            ws_ypixel: 0,
        };
        unsafe {
            ioctl(master_fd, TIOCSWINSZ, &ws as *const Winsize);
        }

        let pid = unsafe { fork() };
        if pid < 0 {
            unsafe {
                close(slave_fd);
                close(master_fd);
            }
            return PtySpawnResult {
                ok: false,
                master_fd: -1,
                pid: -1,
                error: "fork failed".to_string(),
            };
        }

        if pid == 0 {
            // Child process: strictly async-signal-safe syscalls only (zero allocations).
            unsafe {
                if master_fd > 2 {
                    close(master_fd);
                }
                setsid();
                ioctl(slave_fd, TIOCSCTTY, 0 as c_int);
                ioctl(slave_fd, TIOCSWINSZ, &ws as *const Winsize);
                dup2(slave_fd, 0);
                dup2(slave_fd, 1);
                dup2(slave_fd, 2);
                if slave_fd > 2 {
                    close(slave_fd);
                }
                // Close inherited high descriptors so Android sockets/Binder FDs never leak.
                for fd in 3..512 {
                    close(fd);
                }
                signal(SIGINT, SIG_DFL);
                signal(SIGQUIT, SIG_DFL);
                signal(SIGPIPE, SIG_DFL);
                signal(SIGTSTP, SIG_DFL);
                let _ = chdir(cwd_c.as_ptr());
                execve(exec_c.as_ptr(), argv_ptrs.as_ptr(), envp_ptrs.as_ptr());
                _exit(127);
            }
        }

        unsafe {
            close(slave_fd);
        }

        // Keep CString buffers alive until after fork() returns in parent.
        drop(argv_cs);
        drop(envp_cs);
        drop(slave_c);
        drop(cwd_c);
        drop(exec_c);

        PtySpawnResult {
            ok: true,
            master_fd,
            pid,
            error: String::new(),
        }
    }

    pub fn resize_pty(master_fd: i32, pid: i32, rows: u16, cols: u16) -> bool {
        if master_fd < 0 {
            return false;
        }
        let ws = Winsize {
            ws_row: rows.clamp(8, 200),
            ws_col: cols.clamp(20, 320),
            ws_xpixel: 0,
            ws_ypixel: 0,
        };
        let rc = unsafe { ioctl(master_fd, TIOCSWINSZ, &ws as *const Winsize) };
        if pid > 0 {
            unsafe {
                kill(-pid, SIGWINCH);
            }
        }
        rc == 0
    }

    pub fn read_pty(master_fd: i32, max_bytes: usize, timeout_ms: i32) -> (i32, Vec<u8>) {
        if master_fd < 0 || max_bytes == 0 {
            return (-1, Vec::new());
        }
        let mut pfd = PollFd {
            fd: master_fd,
            events: POLLIN,
            revents: 0,
        };
        let pr = unsafe { poll(&mut pfd as *mut PollFd, 1, timeout_ms.clamp(0, 5000)) };
        if pr == 0 {
            // Timed out with no data available yet.
            return (0, Vec::new());
        }
        if pr < 0 {
            return (-2, Vec::new());
        }
        if (pfd.revents & POLLIN) == 0 && (pfd.revents & (POLLHUP | POLLERR)) != 0 {
            return (-1, Vec::new());
        }
        let cap = max_bytes.min(65536);
        let mut buf = vec![0u8; cap];
        let n = unsafe { read(master_fd, buf.as_mut_ptr() as *mut c_void, cap) };
        if n <= 0 {
            return (-1, Vec::new());
        }
        buf.truncate(n as usize);
        (n as i32, buf)
    }

    pub fn write_pty(master_fd: i32, data: &[u8]) -> i32 {
        if master_fd < 0 || data.is_empty() {
            return 0;
        }
        let mut total = 0usize;
        while total < data.len() {
            let n = unsafe {
                write(
                    master_fd,
                    data[total..].as_ptr() as *const c_void,
                    data.len() - total,
                )
            };
            if n <= 0 {
                return if total > 0 { total as i32 } else { -1 };
            }
            total += n as usize;
        }
        total as i32
    }

    pub fn close_pty(master_fd: i32) -> bool {
        if master_fd < 0 {
            return false;
        }
        unsafe { close(master_fd) == 0 }
    }

    pub fn kill_process_group(pid: i32, sig: i32) -> bool {
        if pid <= 1 {
            return false;
        }
        let rc = unsafe { kill(-pid, sig) };
        if rc == 0 {
            true
        } else {
            unsafe { kill(pid, sig) == 0 }
        }
    }

    pub fn wait_pid(pid: i32, no_hang: bool) -> i32 {
        if pid <= 1 {
            return -1;
        }
        let mut status: c_int = 0;
        let opts = if no_hang { WNOHANG } else { 0 };
        let rc = unsafe { waitpid(pid, &mut status as *mut c_int, opts) };
        if rc <= 0 {
            return -1;
        }
        if (status & 0x7F) == 0 {
            (status >> 8) & 0xFF
        } else {
            128 + (status & 0x7F)
        }
    }
}

#[cfg(not(unix))]
mod unix_impl {
    use super::*;
    pub fn spawn_pty(_spec: &PtySpawnSpec) -> PtySpawnResult {
        PtySpawnResult {
            ok: false,
            master_fd: -1,
            pid: -1,
            error: "PTY unsupported on non-Unix host".to_string(),
        }
    }
    pub fn resize_pty(_master_fd: i32, _pid: i32, _rows: u16, _cols: u16) -> bool {
        false
    }
    pub fn read_pty(_master_fd: i32, _max_bytes: usize, _timeout_ms: i32) -> (i32, Vec<u8>) {
        (-1, Vec::new())
    }
    pub fn write_pty(_master_fd: i32, _data: &[u8]) -> i32 {
        -1
    }
    pub fn close_pty(_master_fd: i32) -> bool {
        false
    }
    pub fn kill_process_group(_pid: i32, _sig: i32) -> bool {
        false
    }
    pub fn wait_pid(_pid: i32, _no_hang: bool) -> i32 {
        -1
    }
}

pub use unix_impl::*;

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    #[test]
    fn spawns_real_pty_and_exchanges_io_cleanly() {
        let spec = PtySpawnSpec {
            exec_path: "/bin/sh".to_string(),
            argv: vec![
                "sh".to_string(),
                "-c".to_string(),
                "read line; echo GOT_${line}_42".to_string(),
            ],
            envp: vec!["PATH=/usr/bin:/bin".to_string(), "TERM=xterm-256color".to_string()],
            cwd: "/tmp".to_string(),
            rows: 30,
            cols: 100,
        };
        let spawned = spawn_pty(&spec);
        assert!(spawned.ok, "spawn failed: {}", spawned.error);
        assert!(spawned.master_fd >= 0);
        assert!(spawned.pid > 1);
        assert!(
            resize_pty(spawned.master_fd, spawned.pid, 40, 120),
            "resize_pty failed: {}",
            std::io::Error::last_os_error()
        );
        assert!(write_pty(spawned.master_fd, b"SOL_PTY_OK\n") > 0);

        let mut collected = Vec::new();
        for _ in 0..30 {
            let (status, chunk) = read_pty(spawned.master_fd, 4096, 150);
            if status > 0 {
                collected.extend_from_slice(&chunk);
                if String::from_utf8_lossy(&collected).contains("GOT_SOL_PTY_OK_42") {
                    break;
                }
            } else if status < 0 {
                break;
            }
        }
        let text = String::from_utf8_lossy(&collected);
        assert!(text.contains("GOT_SOL_PTY_OK_42"), "unexpected PTY output: {text:?}");
        let code = wait_pid(spawned.pid, false);
        assert_eq!(code, 0);
        assert!(close_pty(spawned.master_fd));
    }
}
