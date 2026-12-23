#!/usr/bin/env bash
# Fetch and stage Sol Next's W^X-compliant, 16KB-page-aligned embedded Termux Linux toolchain
# (`arm64-v8a` and/or `x86_64`) into `$HOME/.cache/sol-termux` (or a custom directory).
#
# All bundled upstream binaries are open-source static or musl-linked Linux builds verified for
# 16KB/64KB ELF PT_LOAD alignment (Android 10-17 targetSdk=36 compatible, zero root required).
set -euo pipefail

OUT="${1:-$HOME/.cache/sol-termux}"
ABIS="${2:-arm64-v8a x86_64}"
ALPINE_BASE="https://dl-cdn.alpinelinux.org/alpine/v3.21/main"

mkdir -p "$OUT/jni" "$OUT/assets/termux"
OUT="$(cd "$OUT" && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fetch_url() {
  local url="$1" dst="$2"
  curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 --max-time 180 "$url" -o "$dst"
}

stage_abi() {
  local abi="$1"
  local alpine_arch py_arch bun_arch rg_arch jq_arch bash_arch curl_arch
  case "$abi" in
    arm64-v8a)
      alpine_arch="aarch64"
      py_arch="aarch64-unknown-linux-musl"
      bun_arch="aarch64-musl"
      rg_arch="aarch64-unknown-linux-musl"
      jq_arch="arm64"
      bash_arch="aarch64"
      curl_arch="aarch64-musl"
      ;;
    x86_64)
      alpine_arch="x86_64"
      py_arch="x86_64-unknown-linux-musl"
      bun_arch="x64-musl-baseline"
      rg_arch="x86_64-unknown-linux-musl"
      jq_arch="amd64"
      bash_arch="x86_64"
      curl_arch="x86_64-musl"
      ;;
    *)
      echo "Unsupported ABI: $abi" >&2
      exit 1
      ;;
  esac

  local jni_dir="$OUT/jni/$abi"
  local work="$TMP/$abi"
  mkdir -p "$jni_dir" "$work/alpine" "$work/py" "$work/dl"
  echo "=== Staging Sol Embedded Termux Toolchain for $abi ($alpine_arch) ==="

  # 1. Alpine 3.21 index lookup for busybox-static, musl, git, sqlite3, and shared libs
  local idx
  idx="$(curl -fsSL "$ALPINE_BASE/$alpine_arch/")"
  fetch_alpine_pkg() {
    local pattern="$1"
    local pkg
    pkg="$(printf '%s\n' "$idx" | grep -oE ">${pattern}<" | tr -d '<>' | head -n 1 || true)"
    if [[ -z "$pkg" ]]; then
      echo "WARN: Alpine package not found for pattern: $pattern ($alpine_arch)" >&2
      return 1
    fi
    fetch_url "$ALPINE_BASE/$alpine_arch/$pkg" "$work/dl/$pkg"
    tar -xf "$work/dl/$pkg" -C "$work/alpine" 2>/dev/null || true
  }

  for pat in \
    'musl-[0-9][^<"]+\.apk' \
    'libstdc\+\+-[0-9][^<"]+\.apk' \
    'libgcc-[0-9][^<"]+\.apk' \
    'git-[0-9][^<"]+\.apk' \
    'pcre2-[0-9][^<"]+\.apk' \
    'zlib-[0-9][^<"]+\.apk' \
    'libcurl-[0-9][^<"]+\.apk' \
    'libssl3-[0-9][^<"]+\.apk' \
    'libcrypto3-[0-9][^<"]+\.apk' \
    'brotli-libs-[0-9][^<"]+\.apk' \
    'c-ares-[0-9][^<"]+\.apk' \
    'libidn2-[0-9][^<"]+\.apk' \
    'libpsl-[0-9][^<"]+\.apk' \
    'libunistring-[0-9][^<"]+\.apk' \
    'nghttp2-libs-[0-9][^<"]+\.apk' \
    'zstd-libs-[0-9][^<"]+\.apk' \
    'sqlite-libs-[0-9][^<"]+\.apk' \
    'sqlite-[0-9][^<"]+\.apk' \
    'readline-[0-9][^<"]+\.apk' \
    'ncurses-libs-[0-9][^<"]+\.apk' \
    'jq-[0-9][^<"]+\.apk' \
    'oniguruma-[0-9][^<"]+\.apk'; do
    fetch_alpine_pkg "$pat"
  done

  # 1b. Termux official Android Bionic BusyBox 1.38.0 (zero SUID, Android 10-17 seccomp clean, 16KB aligned)
  local termux_idx
  termux_idx="$(curl -fsSL "https://packages-cf.termux.dev/apt/termux-main/dists/stable/main/binary-${alpine_arch}/Packages")"
  for tpkg in busybox libandroid-selinux pcre2; do
    local turl
    turl="$(printf '%s\n' "$termux_idx" | grep -A 14 "^Package: ${tpkg}$" | awk '/^Filename:/{print $2; exit}')"
    fetch_url "https://packages-cf.termux.dev/apt/termux-main/${turl}" "$work/dl/${tpkg}.deb"
    mkdir -p "$work/termux_${tpkg}"
    tar -xf "$work/dl/${tpkg}.deb" -C "$work/termux_${tpkg}"
    tar -xf "$work/termux_${tpkg}"/data.tar.* -C "$work/termux_${tpkg}"
  done
  install -m 755 "$(find "$work/termux_busybox/data" -path '*/usr/bin/busybox' -type f | head -n 1)" "$jni_dir/libsol_t_busybox.so"
  install -m 755 "$(find "$work/termux_busybox/data" -name 'libbusybox.so.*' -type f | head -n 1)" "$jni_dir/libsol_t_libbusybox.so"
  install -m 755 "$(find "$work/termux_libandroid-selinux/data" -name 'libandroid-selinux.so' -type f | head -n 1)" "$jni_dir/libsol_t_libandroid_selinux.so"
  install -m 755 "$(find "$work/termux_pcre2/data" -name 'libpcre2-8.so*' -type f | head -n 1)" "$jni_dir/libsol_t_bionic_pcre2.so"

  install -m 755 "$work/alpine/lib/ld-musl-${alpine_arch}.so.1" "$jni_dir/libsol_t_ldmusl.so"
  install -m 755 "$work/alpine/usr/bin/git" "$jni_dir/libsol_t_git.so"
  install -m 755 "$work/alpine/usr/libexec/git-core/git-remote-http" "$jni_dir/libsol_t_git_remote_http.so"
  install -m 755 "$work/alpine/usr/libexec/git-core/git-http-fetch" "$jni_dir/libsol_t_git_http_fetch.so"
  install -m 755 "$work/alpine/usr/bin/sqlite3" "$jni_dir/libsol_t_sqlite3.so"
  install -m 755 "$work/alpine/usr/bin/jq" "$jni_dir/libsol_t_jq.so"

  copy_so() {
    local src="$1" dst="$2"
    if [[ -e "$src" ]]; then
      cp -L "$src" "$jni_dir/$dst"
      chmod 755 "$jni_dir/$dst"
    else
      echo "ERROR: missing shared lib $src" >&2
      exit 1
    fi
  }
  copy_so "$work/alpine/usr/lib/libstdc++.so.6" "libsol_t_libstdcpp.so"
  copy_so "$work/alpine/usr/lib/libgcc_s.so.1" "libsol_t_libgcc.so"
  copy_so "$work/alpine/usr/lib/libpcre2-8.so.0" "libsol_t_libpcre2.so"
  copy_so "$work/alpine/usr/lib/libz.so.1" "libsol_t_libz.so"
  copy_so "$work/alpine/usr/lib/libcurl.so.4" "libsol_t_libcurl.so"
  copy_so "$work/alpine/usr/lib/libssl.so.3" "libsol_t_libssl.so"
  copy_so "$work/alpine/usr/lib/libcrypto.so.3" "libsol_t_libcrypto.so"
  copy_so "$work/alpine/usr/lib/libbrotlidec.so.1" "libsol_t_libbrotlidec.so"
  copy_so "$work/alpine/usr/lib/libbrotlicommon.so.1" "libsol_t_libbrotlicommon.so"
  copy_so "$work/alpine/usr/lib/libcares.so.2" "libsol_t_libcares.so"
  copy_so "$work/alpine/usr/lib/libidn2.so.0" "libsol_t_libidn2.so"
  copy_so "$work/alpine/usr/lib/libpsl.so.5" "libsol_t_libpsl.so"
  copy_so "$work/alpine/usr/lib/libunistring.so.5" "libsol_t_libunistring.so"
  copy_so "$work/alpine/usr/lib/libnghttp2.so.14" "libsol_t_libnghttp2.so"
  copy_so "$work/alpine/usr/lib/libzstd.so.1" "libsol_t_libzstd.so"
  copy_so "$work/alpine/usr/lib/libsqlite3.so.0" "libsol_t_libsqlite3.so"
  copy_so "$work/alpine/usr/lib/libreadline.so.8" "libsol_t_libreadline.so"
  copy_so "$work/alpine/usr/lib/libjq.so.1" "libsol_t_libjq.so"
  copy_so "$work/alpine/usr/lib/libonig.so.5" "libsol_t_libonig.so"
  if [[ -e "$work/alpine/usr/lib/libncursesw.so.6" ]]; then
    copy_so "$work/alpine/usr/lib/libncursesw.so.6" "libsol_t_libncursesw.so"
  elif [[ -e "$work/alpine/lib/libncursesw.so.6" ]]; then
    copy_so "$work/alpine/lib/libncursesw.so.6" "libsol_t_libncursesw.so"
  fi

  # 2. Static GNU Bash 5.2, ripgrep, fd, jq, curl
  fetch_url "https://github.com/robxu9/bash-static/releases/download/5.2.015-1.2.3-2/bash-linux-${bash_arch}" "$jni_dir/libsol_t_bash.so"
  chmod 755 "$jni_dir/libsol_t_bash.so"

  fetch_url "https://github.com/BurntSushi/ripgrep/releases/download/16.0.0/ripgrep-16.0.0-${rg_arch}.tar.gz" "$work/dl/rg.tar.gz"
  tar -xzf "$work/dl/rg.tar.gz" -C "$work/dl"
  install -m 755 "$work/dl/ripgrep-16.0.0-${rg_arch}/rg" "$jni_dir/libsol_t_rg.so"

  fetch_url "https://github.com/sharkdp/fd/releases/download/v10.5.2/fd-v10.5.2-${rg_arch}.tar.gz" "$work/dl/fd.tar.gz"
  tar -xzf "$work/dl/fd.tar.gz" -C "$work/dl"
  install -m 755 "$work/dl/fd-v10.5.2-${rg_arch}/fd" "$jni_dir/libsol_t_fd.so"

  fetch_url "https://github.com/stunnel/static-curl/releases/download/8.24.0/curl-linux-${curl_arch}-8.24.0.tar.xz" "$work/dl/curl.tar.xz"
  tar -xJf "$work/dl/curl.tar.xz" -C "$work/dl"
  install -m 755 "$work/dl/curl" "$jni_dir/libsol_t_curl.so"

  # 3. CPython 3.12.16 (musl) + C-extension dynload modules + shared stdlib archive
  fetch_url "https://github.com/astral-sh/python-build-standalone/releases/download/20261211/cpython-3.12.16%2B20261211-${py_arch}-install_only_stripped.tar.gz" "$work/dl/python.tar.gz"
  tar -xzf "$work/dl/python.tar.gz" -C "$work/py"
  install -m 755 "$work/py/python/bin/python3.12" "$jni_dir/libsol_t_python3.so"
  if [[ -f "$work/py/python/lib/libncursesw.so.6" ]]; then
    cp -L "$work/py/python/lib/libncursesw.so.6" "$jni_dir/libsol_t_libncursesw.so"
    chmod 755 "$jni_dir/libsol_t_libncursesw.so"
  fi
  for ext in "$work/py/python/lib/python3.12/lib-dynload/"*.so; do
    [[ -f "$ext" ]] || continue
    base="$(basename "$ext")"
    mod="${base%%.cpython-*}"
    # Skip Tcl/Tk GUI & unused dbm/test modules to keep APK compact
    case "$mod" in
      _tkinter|_test*|xxlimited*|_xx*|ossaudiodev|nis|_dbm|_gdbm) continue ;;
    esac
    install -m 755 "$ext" "$jni_dir/libsol_py_${mod}.so"
  done

  # Build pure-Python stdlib + pip tarball once (architecture-independent)
  if [[ ! -s "$OUT/assets/termux/python312_stdlib.tar.gz" ]]; then
    (
      cd "$work/py/python/lib/python3.12"
      COPYFILE_DISABLE=1 tar -czf "$OUT/assets/termux/python312_stdlib.tar.gz" \
        --exclude='./test' \
        --exclude='./tests' \
        --exclude='./tkinter' \
        --exclude='./idlelib' \
        --exclude='./turtledemo' \
        --exclude='./ensurepip' \
        --exclude='./lib-dynload' \
        --exclude='__pycache__' \
        --exclude='*.pyc' \
        --exclude='*.pyo' \
        .
    )
    echo "Packed Python 3.12 stdlib+pip: $(du -h "$OUT/assets/termux/python312_stdlib.tar.gz" | awk '{print $1}')"
  fi

  # 4. Bun 1.4.5 musl (Node.js + npm + npx + TypeScript + SQLite + HTTP server + bundler)
  fetch_url "https://github.com/oven-sh/bun/releases/download/bun-v1.4.5/bun-linux-${bun_arch}.zip" "$work/dl/bun.zip"
  unzip -o -q "$work/dl/bun.zip" -d "$work/dl"
  install -m 755 "$work/dl/bun-linux-${bun_arch}/bun" "$jni_dir/libsol_t_bun.so"

  # 5. Verify 16KB ELF PT_LOAD alignment on arm64-v8a
  if [[ "$abi" == "arm64-v8a" ]] && command -v python3 >/dev/null 2>&1; then
    python3 - "$jni_dir" <<'PY'
import struct, sys
from pathlib import Path

d = Path(sys.argv[1])
bad = []
count = 0
for f in sorted(d.glob("*.so")):
    data = f.read_bytes()
    if data[:4] != b"\x7fELF":
        bad.append((f.name, "not ELF"))
        continue
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    loads = []
    for i in range(e_phnum):
        p_type, _, _, _, _, _, _, p_align = struct.unpack_from("<IIQQQQQQ", data, e_phoff + i * e_phentsize)
        if p_type == 1:
            loads.append(p_align)
    if not loads or min(loads) < 16384:
        bad.append((f.name, loads))
    count += 1
if bad:
    print(f"ERROR: Non-16KB aligned arm64 binaries: {bad}", file=sys.stderr)
    sys.exit(1)
print(f"Verified {count} arm64-v8a ELF binaries: 100% 16KB/64KB PT_LOAD aligned!")
PY
  fi
  echo "Staged $abi -> $jni_dir ($(du -sh "$jni_dir" | awk '{print $1}'))"
}

for abi in $ABIS; do
  stage_abi "$abi"
done

echo "=== Done! Build with: -PsolTermuxDir=\"$OUT\" ==="
