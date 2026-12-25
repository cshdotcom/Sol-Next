// Copyright (c) 2026 codex go — Sol Next Project (Apache-2.0)

//! W^X-compliant native symlink dispatcher (`libsol_t_exec.so`) for Sol Next's embedded Termux
//! workstation on Android 10–17 (`targetSdk = 36`).
//!
//! Android 10+ SELinux denies `execve()` and `mmap(PROT_EXEC)` on `app_data_file` (`filesDir`),
//! while allowing both on `apk_data_file` (`applicationInfo.nativeLibraryDir`). Every binary and
//! shared library ships in `jniLibs/<abi>/libsol_t_*.so` (16KB page aligned) and is exposed in
//! `$PREFIX/bin/<tool>` via POSIX symlinks pointing to this dispatcher or direct static binaries.

use std::env;
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

#[cfg(unix)]
use std::os::unix::process::CommandExt;

#[derive(Debug, Clone, PartialEq, Eq)]
enum DispatchPlan {
    Direct {
        exe: PathBuf,
        argv0: String,
        args: Vec<String>,
        extra_env: Vec<(String, String)>,
    },
    MuslLoader {
        loader: PathBuf,
        lib_path: String,
        target: PathBuf,
        argv0: String,
        args: Vec<String>,
        extra_env: Vec<(String, String)>,
    },
    PrintAndExit {
        text: String,
        code: u8,
    },
}

fn infer_prefix(argv0: &str, env_prefix: Option<&str>) -> PathBuf {
    if let Some(p) = env_prefix
        && !p.trim().is_empty()
    {
        return PathBuf::from(p.trim());
    }
    let p = Path::new(argv0);
    if let Some(parent) = p.parent() {
        let name = parent.file_name().and_then(|n| n.to_str()).unwrap_or("");
        if name == "bin"
            && let Some(prefix) = parent.parent()
        {
            return prefix.to_path_buf();
        }
        if name == "git-core"
            && let Some(prefix) = parent.parent().and_then(|d| d.parent())
        {
            return prefix.to_path_buf();
        }
    }
    PathBuf::from("/data/user/0/ai.sol.next/files/termux/usr")
}

fn map_npm_args(args: &[String]) -> Option<Vec<String>> {
    if args.is_empty() {
        return Some(vec!["--help".to_string()]);
    }
    match args[0].as_str() {
        "-v" | "--version" => None,
        "i" | "install" => {
            if args.len() == 1 || args[1..].iter().all(|a| a.starts_with('-')) {
                let mut out = vec!["install".to_string()];
                out.extend(args[1..].iter().cloned());
                Some(out)
            } else {
                let mut out = vec!["add".to_string()];
                out.extend(args[1..].iter().cloned());
                Some(out)
            }
        }
        "uninstall" | "un" | "rm" => {
            let mut out = vec!["remove".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        "run" | "run-script" => {
            let mut out = vec!["run".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        "test" | "t" => {
            let mut out = vec!["test".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        "start" => {
            let mut out = vec!["run".to_string(), "start".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        "init" => {
            let mut out = vec!["init".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        "exec" => {
            let mut out = vec!["x".to_string()];
            out.extend(args[1..].iter().cloned());
            Some(out)
        }
        _ => Some(args.to_vec()),
    }
}

fn parse_shebang(script: &Path) -> Option<(String, Vec<String>)> {
    let f = File::open(script).ok()?;
    let mut reader = BufReader::new(f);
    let mut first = String::new();
    reader.read_line(&mut first).ok()?;
    let line = first.trim_end_matches(['\r', '\n']);
    let rest = line.strip_prefix("#!")?.trim();
    if rest.is_empty() {
        return None;
    }
    let parts: Vec<&str> = rest.split_whitespace().collect();
    if parts.is_empty() {
        return None;
    }
    let first_base = Path::new(parts[0])
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or(parts[0]);
    if first_base == "env" {
        let mut idx = 1usize;
        while idx < parts.len() && parts[idx].starts_with('-') {
            idx += 1;
        }
        if idx >= parts.len() {
            return None;
        }
        let interp = Path::new(parts[idx])
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or(parts[idx])
            .to_string();
        let extra = parts[idx + 1..].iter().map(|s| s.to_string()).collect();
        Some((interp, extra))
    } else {
        let extra = parts[1..].iter().map(|s| s.to_string()).collect();
        Some((first_base.to_string(), extra))
    }
}

/// Optional packs register a two-line descriptor. Pass the installed script as an argument
/// to a bundled interpreter without evaluating any part of the command in a shell.
fn pack_plan(
    name: &str,
    args: &[String],
    native_lib_dir: &Path,
    prefix: &Path,
    root: &Path,
) -> Option<Result<DispatchPlan, String>> {
    if !root.is_absolute()
        || name.len() > 32
        || !name.starts_with(|c: char| c.is_ascii_lowercase())
        || !name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
    {
        return None;
    }
    let descriptor = prefix.join("libexec/pack-bins").join(name);
    let metadata = descriptor.symlink_metadata().ok()?;
    if !metadata.is_file() || metadata.len() > 8192 {
        return None;
    }
    let raw = std::fs::read_to_string(descriptor).ok()?;
    let mut lines = raw.lines();
    let runtime = lines.next()?;
    let script = Path::new(lines.next()?);
    if lines.next().is_some()
        || !matches!(runtime, "bun" | "node" | "python3" | "bash")
        || !script.is_absolute()
    {
        return None;
    }
    let script = script.canonicalize().ok()?;
    let root = root.canonicalize().ok()?;
    let mut parts = script.strip_prefix(&root).ok()?.iter();
    let pack = parts.next()?;
    if parts.next()? != "versions" {
        return None;
    }
    let version = parts.next()?;
    if !root.join(pack).join("versions").join(version).join(".ready").is_file() || !script.is_file() {
        return None;
    }
    let mut forwarded = Vec::with_capacity(args.len() + 1);
    forwarded.push(script.to_str()?.to_owned());
    forwarded.extend_from_slice(args);
    Some(build_plan(runtime, runtime, &forwarded, native_lib_dir, prefix))
}

fn build_plan(
    tool: &str,
    raw_argv0: &str,
    args: &[String],
    native_lib_dir: &Path,
    prefix: &Path,
) -> Result<DispatchPlan, String> {
    let loader = native_lib_dir.join("libsol_t_ldmusl.so");
    let lib_dir = prefix.join("lib");
    let lib_path = format!("{}:{}", lib_dir.display(), native_lib_dir.display());
    let musl = |bin_name: &str, argv0: &str, a: Vec<String>, extra_env: Vec<(String, String)>| {
        DispatchPlan::MuslLoader {
            loader: loader.clone(),
            lib_path: lib_path.clone(),
            target: native_lib_dir.join(bin_name),
            argv0: argv0.to_string(),
            args: a,
            extra_env,
        }
    };

    match tool {
        "python" | "python3" | "python3.12" => {
            let py_lib = lib_dir.join("python3.12");
            let dynload = py_lib.join("lib-dynload");
            let site_pkgs = py_lib.join("site-packages");
            let existing_pypath = env::var("PYTHONPATH").unwrap_or_default();
            let mut pypath_parts = vec![py_lib.display().to_string()];
            // venv deliberately clears PYTHONPATH before running ensurepip.
            // Reinserting the global pip here shadows the venv's own install.
            // The mobile runtime uses site.py to honour pyvenv.cfg instead.
            if !py_lib.join("ensurepip/.solnext-mobile").is_file() {
                pypath_parts.push(site_pkgs.display().to_string());
            }
            pypath_parts.push(dynload.display().to_string());
            if !existing_pypath.trim().is_empty() {
                pypath_parts.insert(0, existing_pypath);
            }
            Ok(musl(
                "libsol_t_python3.so",
                raw_argv0,
                args.to_vec(),
                vec![
                    ("PYTHONHOME".into(), prefix.display().to_string()),
                    ("PYTHONPATH".into(), pypath_parts.join(":")),
                ],
            ))
        }
        "pip" | "pip3" | "pip3.12" => {
            let mut full = vec!["-m".to_string(), "pip".to_string()];
            full.extend(args.iter().cloned());
            build_plan("python3", "python3", &full, native_lib_dir, prefix)
        }
        "pkg" => {
            let script = prefix.join("libexec/sol-pkg.py");
            let mut full = vec![script.display().to_string()];
            full.extend(args.iter().cloned());
            build_plan("python3", "python3", &full, native_lib_dir, prefix)
        }
        "bun" => Ok(musl("libsol_t_bun.so", "bun", args.to_vec(), vec![])),
        "bunx" | "npx" => {
            let mut full = vec!["x".to_string()];
            full.extend(args.iter().cloned());
            Ok(musl("libsol_t_bun.so", "bun", full, vec![]))
        }
        "node" => {
            if args.len() == 1 && (args[0] == "-v" || args[0] == "--version") {
                return Ok(DispatchPlan::PrintAndExit {
                    text: "v22.14.0\n".to_string(),
                    code: 0,
                });
            }
            Ok(musl("libsol_t_bun.so", "bun", args.to_vec(), vec![]))
        }
        "npm" => match map_npm_args(args) {
            None => Ok(DispatchPlan::PrintAndExit {
                text: "10.9.0\n".to_string(),
                code: 0,
            }),
            Some(mapped) => Ok(musl("libsol_t_bun.so", "bun", mapped, vec![])),
        },
        "git" => Ok(musl(
            "libsol_t_git.so",
            "git",
            args.to_vec(),
            vec![
                (
                    "GIT_EXEC_PATH".into(),
                    prefix.join("libexec/git-core").display().to_string(),
                ),
                (
                    "GIT_TEMPLATE_DIR".into(),
                    prefix.join("share/git-core/templates").display().to_string(),
                ),
            ],
        )),
        "git-remote-http" | "git-remote-https" | "git-remote-ftp" | "git-remote-ftps" => {
            Ok(musl("libsol_t_git_remote_http.so", tool, args.to_vec(), vec![]))
        }
        "git-http-fetch" => Ok(musl("libsol_t_git_http_fetch.so", tool, args.to_vec(), vec![])),
        "sqlite3" => Ok(musl("libsol_t_sqlite3.so", "sqlite3", args.to_vec(), vec![])),
        "jq" => Ok(musl("libsol_t_jq.so", "jq", args.to_vec(), vec![])),
        "codex" => Ok(DispatchPlan::Direct {
            exe: native_lib_dir.join("libsol_agent_rt.so"),
            argv0: "codex".to_string(),
            args: args.to_vec(),
            extra_env: vec![],
        }),
        "bash" | "rg" | "fd" | "curl" => Ok(DispatchPlan::Direct {
            exe: native_lib_dir.join(format!("libsol_t_{tool}.so")),
            argv0: tool.to_string(),
            args: args.to_vec(),
            extra_env: vec![],
        }),
        "busybox" => {
            let bionic_lib = prefix.join("bionic-lib").display().to_string();
            Ok(DispatchPlan::Direct {
                exe: native_lib_dir.join("libsol_t_busybox.so"),
                argv0: "busybox".to_string(),
                args: args.to_vec(),
                extra_env: vec![("LD_LIBRARY_PATH".into(), bionic_lib)],
            })
        }
        "sol-run" => {
            let Some(script_arg) = args.first() else {
                return Err("Usage: sol-run <script> [args...]".to_string());
            };
            let script_path = PathBuf::from(script_arg);
            let (interp, mut interp_args) = parse_shebang(&script_path)
                .unwrap_or_else(|| ("bash".to_string(), Vec::new()));
            interp_args.push(script_arg.clone());
            interp_args.extend(args[1..].iter().cloned());
            match interp.as_str() {
                "python" | "python3" | "python3.12" | "node" | "bun" | "bash" => {
                    build_plan(&interp, &interp, &interp_args, native_lib_dir, prefix)
                }
                "sh" | "ash" => {
                    let bionic_lib = prefix.join("bionic-lib").display().to_string();
                    Ok(DispatchPlan::Direct {
                        exe: native_lib_dir.join("libsol_t_busybox.so"),
                        argv0: interp,
                        args: interp_args,
                        extra_env: vec![("LD_LIBRARY_PATH".into(), bionic_lib)],
                    })
                }
                other => {
                    let cand = prefix.join("bin").join(other);
                    Ok(DispatchPlan::Direct {
                        exe: cand,
                        argv0: other.to_string(),
                        args: interp_args,
                        extra_env: vec![],
                    })
                }
            }
        }
        other if !other.is_empty() && other != "sol-exec" && other != "sol_t_exec" && other != "libsol_t_exec.so" => {
            if let Some(root) = env::var_os("SOL_PACKS_ROOT")
                && let Some(plan) = pack_plan(other, args, native_lib_dir, prefix, Path::new(&root))
            {
                return plan;
            }
            // Any symlinked BusyBox applet (sh, awk, sed, tar, grep, ls, vi, nc, etc.) dispatches
            // to Termux's Android-native Bionic BusyBox 1.38.0 with isolated LD_LIBRARY_PATH.
            let bionic_lib = prefix.join("bionic-lib").display().to_string();
            Ok(DispatchPlan::Direct {
                exe: native_lib_dir.join("libsol_t_busybox.so"),
                argv0: other.to_string(),
                args: args.to_vec(),
                extra_env: vec![("LD_LIBRARY_PATH".into(), bionic_lib)],
            })
        }
        other => Err(format!("sol_t_exec: unknown tool dispatch `{other}`")),
    }
}

fn main() -> ExitCode {
    let raw_args: Vec<String> = env::args().collect();
    if raw_args.is_empty() {
        return ExitCode::from(127);
    }
    let self_exe = env::current_exe().unwrap_or_else(|_| PathBuf::from(&raw_args[0]));
    let native_lib_dir = env::var_os("SOL_NATIVE_LIB_DIR")
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)
        .or_else(|| self_exe.parent().map(Path::to_path_buf))
        .unwrap_or_else(|| PathBuf::from("."));

    let env_prefix = env::var("SOL_TERMUX_PREFIX")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| env::var("PREFIX").ok().filter(|s| !s.trim().is_empty()));
    let prefix = infer_prefix(&raw_args[0], env_prefix.as_deref());

    let invoked_base = Path::new(&raw_args[0])
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("sol-exec");

    let (tool, pass_args): (&str, &[String]) =
        if (invoked_base == "libsol_t_exec.so" || invoked_base == "sol_t_exec" || invoked_base == "sol-exec")
            && raw_args.len() >= 2
        {
            (&raw_args[1], &raw_args[2..])
        } else {
            (invoked_base, &raw_args[1..])
        };

    let plan = match build_plan(tool, &raw_args[0], pass_args, &native_lib_dir, &prefix) {
        Ok(p) => p,
        Err(msg) => {
            eprintln!("{msg}");
            return ExitCode::from(127);
        }
    };

    match plan {
        DispatchPlan::PrintAndExit { text, code } => {
            print!("{text}");
            ExitCode::from(code)
        }
        DispatchPlan::Direct {
            exe,
            argv0,
            args,
            extra_env,
        } => {
            let mut cmd = Command::new(&exe);
            cmd.args(&args);
            for (k, v) in extra_env {
                cmd.env(k, v);
            }
            #[cfg(unix)]
            {
                cmd.arg0(&argv0);
                let err = cmd.exec();
                eprintln!("sol_t_exec: failed to exec {}: {err}", exe.display());
                ExitCode::from(126)
            }
            #[cfg(not(unix))]
            {
                let _ = argv0;
                match cmd.status() {
                    Ok(st) => ExitCode::from(st.code().unwrap_or(1) as u8),
                    Err(err) => {
                        eprintln!("sol_t_exec: failed to run {}: {err}", exe.display());
                        ExitCode::from(126)
                    }
                }
            }
        }
        DispatchPlan::MuslLoader {
            loader,
            lib_path,
            target,
            argv0,
            args,
            extra_env,
        } => {
            let mut cmd = Command::new(&loader);
            cmd.arg("--argv0")
                .arg(&argv0)
                .arg("--library-path")
                .arg(&lib_path)
                .arg(&target)
                .args(&args);
            for (k, v) in extra_env {
                cmd.env(k, v);
            }
            #[cfg(unix)]
            {
                let err = cmd.exec();
                eprintln!(
                    "sol_t_exec: failed to exec {} for {}: {err}",
                    loader.display(),
                    target.display()
                );
                ExitCode::from(126)
            }
            #[cfg(not(unix))]
            {
                match cmd.status() {
                    Ok(st) => ExitCode::from(st.code().unwrap_or(1) as u8),
                    Err(err) => {
                        eprintln!("sol_t_exec: failed to run {}: {err}", loader.display());
                        ExitCode::from(126)
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn infers_prefix_from_bin_and_git_core() {
        assert_eq!(
            infer_prefix("/data/user/0/ai.sol.next/files/termux/usr/bin/python3", None),
            PathBuf::from("/data/user/0/ai.sol.next/files/termux/usr")
        );
        assert_eq!(
            infer_prefix(
                "/data/user/0/ai.sol.next/files/termux/usr/libexec/git-core/git-remote-https",
                None
            ),
            PathBuf::from("/data/user/0/ai.sol.next/files/termux/usr")
        );
    }

    #[test]
    fn maps_npm_and_python_pip_git_plans() {
        let native = Path::new("/data/app/lib/arm64");
        let prefix = Path::new("/data/user/0/ai.sol.next/files/termux/usr");

        assert_eq!(
            map_npm_args(&["i".into(), "express".into()]),
            Some(vec!["add".into(), "express".into()])
        );
        assert_eq!(
            map_npm_args(&["install".into()]),
            Some(vec!["install".into()])
        );
        assert_eq!(map_npm_args(&["--version".into()]), None);

        let pip_plan = build_plan("pip", "pip", &["list".into()], native, prefix).unwrap();
        match pip_plan {
            DispatchPlan::MuslLoader { target, args, .. } => {
                assert_eq!(target, native.join("libsol_t_python3.so"));
                assert_eq!(args, vec!["-m", "pip", "list"]);
            }
            other => panic!("unexpected pip plan: {other:?}"),
        }

        let git_plan = build_plan("git", "git", &["status".into()], native, prefix).unwrap();
        match git_plan {
            DispatchPlan::MuslLoader {
                target, extra_env, ..
            } => {
                assert_eq!(target, native.join("libsol_t_git.so"));
                assert!(extra_env.iter().any(|(k, _)| k == "GIT_EXEC_PATH"));
            }
            other => panic!("unexpected git plan: {other:?}"),
        }
    }

    #[test]
    fn installed_pack_plan_forwards_arguments_without_running_scripts() {
        let native = Path::new("/data/app/lib/arm64");
        let tmp = env::temp_dir().join(format!("sol_pack_plan_{}", std::process::id()));
        let bin = tmp.join("libexec/pack-bins");
        let root = tmp.join("packs");
        let version = root.join("reports/versions/1.0");
        std::fs::create_dir_all(&bin).unwrap();
        std::fs::create_dir_all(&version).unwrap();
        let script = version.join("example report.mjs");
        std::fs::write(&script, "").unwrap();
        let descriptor = bin.join("report");
        let descriptor_text = format!("bun\n{}\n", script.display());
        std::fs::write(&descriptor, &descriptor_text).unwrap();
        let args = vec!["--title".to_string(), "test file".to_string()];
        let plan = || pack_plan("report", &args, native, &tmp, &root);
        assert!(plan().is_none());
        std::fs::write(version.join(".ready"), "ready").unwrap();
        match plan().unwrap().unwrap() {
            DispatchPlan::MuslLoader { target, args, .. } => {
                assert_eq!(target, native.join("libsol_t_bun.so"));
                assert_eq!(args[0], script.canonicalize().unwrap().to_str().unwrap());
                assert_eq!(args[1..], ["--title", "test file"]);
            }
            other => panic!("unexpected plan {other:?}"),
        }
        for invalid in [
            format!("/bin/sh\n{}\n", script.display()),
            format!("{descriptor_text}unexpected\n"),
            format!("bun\n{}\n", descriptor.display()),
        ] {
            std::fs::write(&descriptor, invalid).unwrap();
            assert!(plan().is_none());
        }
        assert!(pack_plan("../report", &args, native, &tmp, &root).is_none());
        std::fs::remove_dir_all(&tmp).unwrap();
    }
}
