#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# Source snapshots for the upstream CLI, 4096 web bridge and CC Switch.
set -euo pipefail

usage() {
    cat <<'HELP'
bash scripts/solnext-codex-source.sh --verify
bash scripts/solnext-codex-source.sh --extract NEW_DIRECTORY
bash scripts/solnext-codex-source.sh --build-arm64 NEW_DIRECTORY

Verification and extraction are offline. Use a new directory for each operation.
The ARM64 build runs on a prepared ARM64 Linux host with internet access.
It downloads upstream build dependencies and produces the Android CLI payload.
Install Rust 1.99.1 including aarch64-unknown-linux-musl, Zig 0.14.0 and the
packages listed in .github/scripts/install-musl-build-tools.sh, plus binutils,
CMake and Python >=3.11. The script never installs packages on the host.
The desktop renderer and Android toolchain are separate build inputs.
HELP
}
fail() { printf '%s\n' "$*" >&2; exit 1; }

case "${1:---verify}" in
    --verify) [[ $# -le 1 ]] || fail "Unexpected argument" ;;
    --extract|--build-arm64) [[ $# == 2 && -n "$2" ]] || fail "Provide a new output directory" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
esac
mode="${1:---verify}"
base="$(cd "$(dirname "$0")/../codex-mobile/upstream" && pwd -P)"
web="$base/codex-web-7045904.tar.gz"
cli="$base/openai-codex-0.181.0-alpha.15.tar.gz"
switch_src="$base/cc-switch-4.0.55.tar.gz"
switch_commit=82082b4c32a037206b04cfa071ebbde67ec785dd
switch_root="cc-switch-$switch_commit"
web_commit=704590431654ed216cb06d73d6a6771d0c5a9ae7
cli_commit=62279012702d49d41e4328aea02c0404ed4af7a8
web_root="codex-web-${web_commit:0:7}"
cli_root="codex-$cli_commit"

check_snapshot() {
    local archive=$1 expected_hash=$2 expected_commit=$3 actual_hash actual_commit
    if command -v sha256sum >/dev/null; then
        actual_hash="$(sha256sum < "$archive")"
    else
        actual_hash="$(shasum -a 256 < "$archive")"
    fi
    [[ "${actual_hash%% *}" == "$expected_hash" ]] || fail "SHA-256 mismatch in $archive"
    # get-tar-commit-id reads only the first block. Drain gzip to check the CRC too.
    actual_commit="$(gzip -dc "$archive" | { git get-tar-commit-id; cat >/dev/null; })"
    [[ "$actual_commit" == "$expected_commit" ]] || fail "Wrong Git commit in $archive"
}

check_snapshot "$web" 21fe93dc0642ab9db96073aec96c1c78a35302864a68b70cf79b1a87565694ac "$web_commit"
check_snapshot "$cli" c7fe943bd9346051e7d9991008c5ebd3a349fcb6a4cc3788bf161183838d948c "$cli_commit"
check_snapshot "$switch_src" a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed "$switch_commit"
tar -xOzf "$switch_src" "$switch_root/LICENSE" | grep -Fx 'MIT License' >/dev/null || fail "Missing CC Switch license"
printf 'Verified farion1231/cc-switch 4.0.55 MIT %s\n' "$switch_commit"
manifest="$(tar -xOzf "$web" "$web_root/package.json")"
for field in '"name": "codex-web"' '"version": "0.0.1"' '"license": "MIT"' '0xcaff/codex-web.git'; do
    [[ "$manifest" == *"$field"* ]] || fail "Missing web package field $field"
done
manifest="$(tar -xOzf "$cli" "$cli_root/codex-rs/Cargo.toml")"
grep -Fx 'version = "0.181.0-alpha.15"' <<< "$manifest" >/dev/null || fail "Wrong Codex workspace version"
grep -Fx 'license = "Apache-2.0"' <<< "$manifest" >/dev/null || fail "Wrong Codex workspace license"
tar -xOzf "$cli" "$cli_root/LICENSE" | grep -F 'Version 2.0, January 2004' >/dev/null || fail "Missing Apache license"
tar -xOzf "$cli" "$cli_root/NOTICE" | grep -Fx 'OpenAI Codex' >/dev/null || fail "Missing Codex notices"
printf 'Verified 0xcaff/codex-web 0.0.1 MIT %s\nVerified openai/codex 0.181.0-alpha.15 Apache-2.0 %s\n' "$web_commit" "$cli_commit"
[[ "$mode" != --verify ]] || exit 0

target=aarch64-unknown-linux-musl
if [[ "$mode" == --build-arm64 ]]; then
    [[ "$(uname -s)-$(uname -m)" == Linux-aarch64 ]] || fail "Run --build-arm64 on ARM64 Linux"
    for tool in rustc cargo zig curl cmake make pkg-config strip readelf sha256sum python3; do
        command -v "$tool" >/dev/null || fail "Missing build tool $tool"
    done
    command -v aarch64-linux-musl-gcc >/dev/null || command -v musl-gcc >/dev/null || fail "Install musl-tools"
    export RUSTUP_TOOLCHAIN=1.99.1
    [[ "$(rustc --version)" == "rustc 1.99.1 "* ]] || fail "Expected Rust 1.99.1"
    [[ -d "$(rustc --print target-libdir --target "$target")" ]] || fail "Missing Rust target $target"
    [[ "$(zig version)" == 0.14.0 ]] || fail "Expected Zig 0.14.0"
    python3 -c 'import tomllib' || fail "Expected Python 3.11 or newer for upstream build helpers"
fi

mkdir -p -- "$(dirname -- "$2")"
mkdir -- "$2" || fail "Choose a new directory. Existing files are never overwritten."
out="$(cd -- "$2" && pwd -P)"
tar -xzf "$web" -C "$out"
tar -xzf "$cli" -C "$out"
tar -xzf "$switch_src" -C "$out"
[[ -f "$out/$switch_root/src/config/codexProviderPresets.ts" &&
   -f "$out/$switch_root/src-tauri/src/lib.rs" ]] || fail "Incomplete CC Switch source extraction"
printf 'CC Switch source %s\n' "$out/$switch_root"
[[ -f "$out/$web_root/src/server/main.ts" && -f "$out/$cli_root/codex-rs/cli/src/main.rs" &&
   -f "$out/$cli_root/codex-rs/app-server/src/lib.rs" ]] || fail "Incomplete source extraction"
printf 'Web source %s\nCLI source %s\n' "$out/$web_root" "$out/$cli_root"
[[ "$mode" == --build-arm64 ]] || exit 0

# Follow the pinned rust-release.yml Cargo job in a private build directory.
# Run its verified musl and V8 dependency steps without invoking apt or sudo.
export TARGET="$target" GITHUB_WORKSPACE="$out/$cli_root" RUNNER_TEMP="$out/tools"
export GITHUB_ENV="$RUNNER_TEMP/env" CARGO_HOME="$out/cargo-home" CARGO_TARGET_DIR="$out/target"
export CARGO_NET_GIT_FETCH_WITH_CLI=true CODEX_MUSL_RELEASE_LINK_FLAGS=1
export AWS_LC_SYS_NO_JITTER_ENTROPY=1 AWS_LC_SYS_NO_JITTER_ENTROPY_aarch64_unknown_linux_musl=1
export STABLE_GIT_COMMIT="$cli_commit"
mkdir "$RUNNER_TEMP" "$CARGO_HOME"
: > "$GITHUB_ENV"
cp "$GITHUB_WORKSPACE/.github/scripts/install-musl-openssl.sh" "$RUNNER_TEMP/"
sed '/^sudo apt-get /d' "$GITHUB_WORKSPACE/.github/scripts/install-musl-build-tools.sh" > "$RUNNER_TEMP/musl.sh"
sed -n '/^      run: |$/,$ { /^      run: |$/d; s/^        //; p; }' \
    "$GITHUB_WORKSPACE/.github/actions/setup-rusty-v8/action.yml" > "$RUNNER_TEMP/v8.sh"
grep -F 'RUSTY_V8_ARCHIVE=' "$RUNNER_TEMP/v8.sh" >/dev/null || fail "Missing V8 setup"
cd "$GITHUB_WORKSPACE/codex-rs"
bash "$RUNNER_TEMP/musl.sh"
bash "$RUNNER_TEMP/v8.sh"
while IFS= read -r entry; do
    [[ "$entry" =~ ^[a-zA-Z_][a-zA-Z0-9_]*= ]] || fail "Unexpected build environment entry"
    export "$entry"
done < "$GITHUB_ENV"

# This release tag leaves local workspace entries at 0.0.0 in Cargo.lock.
# Refresh them before locking the bwrap and CLI builds.
cargo update --workspace
release="$CARGO_TARGET_DIR/$target/release"
cargo build --locked --target "$target" --release --bin bwrap
strip --strip-debug --strip-unneeded "$release/bwrap"
CODEX_BWRAP_SHA256="$(sha256sum < "$release/bwrap" | cut -d' ' -f1)"
export CODEX_BWRAP_SHA256
cargo build --locked --target "$target" --release --bin codex --bin codex-code-mode-host \
    --bin codex-exec-server --bin codex-responses-api-proxy
binary="$release/codex"
strip --strip-debug --strip-unneeded "$binary"
LC_ALL=C readelf -h "$binary" | grep -F 'AArch64' >/dev/null || fail "Expected AArch64 ELF"
headers="$(LC_ALL=C readelf -l -d "$binary")"
[[ "$headers" != *INTERP* && "$headers" != *NEEDED* ]] || fail "Expected a static executable"
[[ "$("$binary" --version)" == 'codex-cli 0.181.0-alpha.15' ]] || fail "Unexpected CLI build"
runtime="$out/rt/arm64-v8a/libsol_agent_rt.so"
install -Dm755 "$binary" "$runtime"
sha256sum "$runtime"
printf 'export SOL_AGENT_RT_DIR=%q\n' "$out/rt"
