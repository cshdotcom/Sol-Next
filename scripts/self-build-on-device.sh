#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# On-device self-optimization & self-compilation helper for Codex Go.
# Automatically synced into `$SOL_SOURCE_DIR/scripts/self-build-on-device.sh` on install.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SOURCE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SOURCE_DIR"

if [[ -f "$SOURCE_DIR/.sol-device-env.sh" ]]; then
    # shellcheck disable=SC1091
    source "$SOURCE_DIR/.sol-device-env.sh"
fi

SDK_ROOT="${SOL_ON_DEVICE_SDK_ROOT:-${HOME:-$SOURCE_DIR/.home}/.sol-sdk}"
JDK_DIR="$SDK_ROOT/jdk17"
ANDROID_SDK_DIR="$SDK_ROOT/android-sdk"
OUT_DIR="$SOURCE_DIR/build/self-compiled"

usage() {
    cat <<'USAGE'
Codex Go On-Device Self-Optimization & Self-Compilation Helper

Usage:
  bash scripts/self-build-on-device.sh --status
      Show source tree path, git status, installed APK path, and available toolchains.

  bash scripts/self-build-on-device.sh --rehydrate-assets
      Restore tokenizer tables, large binary assets and the mobile web/runtime
      payload directly from the currently installed APK ($SOL_INSTALLED_APK).

  bash scripts/self-build-on-device.sh --test-web
      Run codex-mobile Bun test suite directly on the phone.

  bash scripts/self-build-on-device.sh --bootstrap-sdk
      Download & configure standalone Linux aarch64 OpenJDK 17 + Android SDK tools
      under $HOME/.sol-sdk so `./gradlew` can compile APKs directly on the phone.

  bash scripts/self-build-on-device.sh --build-apk [--debug | --release]
      Rehydrate assets from $SOL_INSTALLED_APK, compile Codex Go via Gradle on-device,
      and write the resulting APK into build/self-compiled/.

  bash scripts/self-build-on-device.sh --export-sdcard [dest_dir]
      Copy a readable snapshot of the source tree to /sdcard/CodexGo/source (or dest_dir).
USAGE
}

detect_java_home() {
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
        printf '%s\n' "$JAVA_HOME"
        return 0
    fi
    for candidate in "$JDK_DIR" "$SDK_ROOT"/jdk* "${PREFIX:-/data/data/com.termux/files/usr}/lib/jvm/java-17-openjdk" /usr/lib/jvm/java-17-openjdk-arm64; do
        if [[ -x "$candidate/bin/java" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    if command -v java >/dev/null 2>&1; then
        local jbin
        jbin="$(command -v java)"
        dirname "$(dirname "$(readlink -f "$jbin" 2>/dev/null || printf '%s' "$jbin")")"
        return 0
    fi
    return 1
}

detect_android_home() {
    if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME" ]]; then
        printf '%s\n' "$ANDROID_HOME"
        return 0
    fi
    for candidate in "$ANDROID_SDK_DIR" "${HOME:-}/android-sdk" "/opt/homebrew/share/android-commandlinetools"; do
        if [[ -d "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

cmd_status() {
    echo "=== Codex Go On-Device Source & Build Status ==="
    echo "SOURCE_DIR        : $SOURCE_DIR"
    echo "SOL_INSTALLED_APK : ${SOL_INSTALLED_APK:-<unset>}"
    echo "SOL_APP_ID        : ${SOL_APP_ID:-ai.sol.next}"
    echo "SOL_VERSION       : ${SOL_VERSION_NAME:-unknown} (build ${SOL_VERSION_CODE:-unknown})"
    echo "ARCH              : $(uname -m 2>/dev/null || echo unknown)"
    echo "SDK_ROOT          : $SDK_ROOT"
    echo ""
    echo "Toolchains:"
    for tool in git bun node python3 curl tar unzip cargo rustc aapt2 d8 apksigner; do
        if command -v "$tool" >/dev/null 2>&1; then
            printf "  [OK]   %-10s %s\n" "$tool" "$(command -v "$tool")"
        else
            printf "  [MISS] %-10s not on PATH\n" "$tool"
        fi
    done
    local jh ah
    if jh="$(detect_java_home 2>/dev/null)"; then
        printf "  [OK]   %-10s %s\n" "JAVA_HOME" "$jh"
    else
        printf "  [MISS] %-10s run --bootstrap-sdk to install OpenJDK 17\n" "JAVA_HOME"
    fi
    if ah="$(detect_android_home 2>/dev/null)"; then
        printf "  [OK]   %-10s %s\n" "ANDROID_HOME" "$ah"
    else
        printf "  [MISS] %-10s run --bootstrap-sdk to install Android SDK\n" "ANDROID_HOME"
    fi
    echo ""
    if [[ -d "$SOURCE_DIR/.git" ]] && command -v git >/dev/null 2>&1; then
        echo "Git status:"
        git -C "$SOURCE_DIR" status --short | head -n 30 || true
    fi
}

cmd_rehydrate_assets() {
    local apk="${SOL_INSTALLED_APK:-}"
    if [[ -z "$apk" || ! -f "$apk" ]]; then
        echo "ERROR: SOL_INSTALLED_APK is missing or unreadable: $apk" >&2
        return 1
    fi
    echo "Rehydrating binary assets from installed APK: $apk"
    if command -v python3 >/dev/null 2>&1; then
        python3 - "$apk" "$SOURCE_DIR" <<'PY'
import os, sys, zipfile
apk_path, src_dir = sys.argv[1], sys.argv[2]
tokenizer_tables = ("solusage/cl100k_base.ranks", "solusage/o200k_base.ranks")
exact_mapping = {
    **{name: f"sol-core/src/main/resources/{name}" for name in tokenizer_tables},
    "assets/tinyclip.onnx": "app/src/main/assets/tinyclip.onnx",
    "assets/termux/python312_ensurepip.tar": "app/src/codexMobile/assets/termux/python312_ensurepip.tar",
    "assets/codex-mobile/desktop.zip": "build/codex-mobile/assets/codex-mobile/desktop.zip",
    "assets/codex-mobile/desktop.sha256": "build/codex-mobile/assets/codex-mobile/desktop.sha256",
    "lib/arm64-v8a/libsol_kernel.so": "build/rehydrated/kernel/arm64-v8a/libsol_kernel.so",
    "lib/arm64-v8a/libsol_t_exec.so": "build/rehydrated/kernel/arm64-v8a/libsol_t_exec.so",
    "lib/arm64-v8a/libsol_agent_rt.so": "build/rehydrated/agent-rt/arm64-v8a/libsol_agent_rt.so",
}

def extract_one(zf, zname, rel):
    dst = os.path.join(src_dir, rel)
    info = zf.getinfo(zname)
    if os.path.isfile(dst) and os.path.getsize(dst) == info.file_size:
        return False
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    tmp = dst + ".tmp"
    with zf.open(zname) as src, open(tmp, "wb") as out:
        while True:
            chunk = src.read(1024 * 1024)
            if not chunk:
                break
            out.write(chunk)
    os.replace(tmp, dst)
    print(f"  [OK]   {rel} ({os.path.getsize(dst)} bytes)")
    return True

with zipfile.ZipFile(apk_path, "r") as zf:
    names = zf.namelist()
    name_set = set(names)
    for name in tokenizer_tables:
        if name not in name_set or zf.getinfo(name).file_size <= 0:
            sys.exit(f"ERROR: Missing or empty tokenizer resource in APK: {name}")
    for zname, rel in exact_mapping.items():
        if zname in tokenizer_tables:
            # Keep local edits in a source tree that was already synchronized.
            dst = os.path.join(src_dir, rel)
            if os.path.isfile(dst) and os.path.getsize(dst) > 0:
                continue
        if zname in name_set:
            extract_one(zf, zname, rel)
    for zname in names:
        if zname in exact_mapping:
            continue
        if zname.startswith("lib/arm64-v8a/libsol_t_") or zname.startswith("lib/arm64-v8a/libsol_py_"):
            base = os.path.basename(zname)
            extract_one(zf, zname, f"build/rehydrated/termux/jni/arm64-v8a/{base}")
        elif zname.startswith("assets/termux/") and not zname.endswith("/"):
            sub = zname[len("assets/"):]
            extract_one(zf, zname, f"build/rehydrated/termux/assets/{sub}")
PY
    else
        echo "ERROR: python3 is required for rehydration" >&2
        return 1
    fi
}

cmd_test_web() {
    if ! command -v bun >/dev/null 2>&1; then
        echo "ERROR: bun not found on PATH" >&2
        return 1
    fi
    bun test "$SOURCE_DIR/codex-mobile/tests/"
}

cmd_bootstrap_sdk() {
    mkdir -p "$SDK_ROOT" "$ANDROID_SDK_DIR/cmdline-tools"
    local arch
    arch="$(uname -m)"
    local jdk_arch="aarch64"
    if [[ "$arch" == "x86_64" || "$arch" == "amd64" ]]; then
        jdk_arch="x64"
    fi
    if [[ ! -x "$JDK_DIR/bin/java" ]]; then
        echo "Downloading Adoptium OpenJDK 17 ($jdk_arch Linux)..."
        local jdk_tar="$SDK_ROOT/jdk17.tar.gz"
        curl -fL --retry 3 "https://api.adoptium.net/v3/binary/latest/17/ga/linux/${jdk_arch}/jdk/hotspot/normal/eclipse" -o "$jdk_tar"
        rm -rf "$JDK_DIR" "$SDK_ROOT/jdk17-tmp"
        mkdir -p "$SDK_ROOT/jdk17-tmp"
        tar -xzf "$jdk_tar" -C "$SDK_ROOT/jdk17-tmp"
        local inner
        inner="$(find "$SDK_ROOT/jdk17-tmp" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
        mv "$inner" "$JDK_DIR"
        rm -rf "$SDK_ROOT/jdk17-tmp" "$jdk_tar"
    fi
    if [[ ! -x "$ANDROID_SDK_DIR/cmdline-tools/latest/bin/sdkmanager" ]]; then
        echo "Downloading Android Command-Line Tools..."
        local tools_zip="$SDK_ROOT/cmdline-tools.zip"
        curl -fL --retry 3 "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -o "$tools_zip"
        rm -rf "$SDK_ROOT/cmdline-tmp" "$ANDROID_SDK_DIR/cmdline-tools/latest"
        mkdir -p "$SDK_ROOT/cmdline-tmp"
        python3 - "$tools_zip" "$SDK_ROOT/cmdline-tmp" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as zf:
    zf.extractall(sys.argv[2])
PY
        mv "$SDK_ROOT/cmdline-tmp/cmdline-tools" "$ANDROID_SDK_DIR/cmdline-tools/latest"
        chmod +x "$ANDROID_SDK_DIR/cmdline-tools/latest/bin/"*
        rm -rf "$SDK_ROOT/cmdline-tmp" "$tools_zip"
    fi
    export JAVA_HOME="$JDK_DIR"
    export ANDROID_HOME="$ANDROID_SDK_DIR"
    export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
    yes | sdkmanager --sdk_root="$ANDROID_SDK_DIR" --licenses >/dev/null 2>&1 || true
    sdkmanager --sdk_root="$ANDROID_SDK_DIR" "platform-tools" "platforms;android-36" "build-tools;35.0.0"
    printf 'sdk.dir=%s\n' "$ANDROID_SDK_DIR" > "$SOURCE_DIR/local.properties"
    echo "SDK bootstrap complete: JAVA_HOME=$JAVA_HOME ANDROID_HOME=$ANDROID_HOME"
}

cmd_build_apk() {
    local variant="debug"
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --debug) variant="debug" ;;
            --release) variant="release" ;;
            *) echo "Unknown build option: $1" >&2; return 2 ;;
        esac
        shift
    done

    # A source checkout can be built without an installed APK. A compact phone
    # archive, however, needs the runtime tables before Gradle packages resources.
    if [[ -n "${SOL_INSTALLED_APK:-}" ]]; then
        cmd_rehydrate_assets || return 1
    fi
    local table
    for table in cl100k_base o200k_base; do
        if [[ ! -s "$SOURCE_DIR/sol-core/src/main/resources/solusage/$table.ranks" ]]; then
            echo "ERROR: Missing tokenizer table $table. Set SOL_INSTALLED_APK to the installed APK." >&2
            return 1
        fi
    done

    local jh ah
    jh="$(detect_java_home)" || {
        echo "ERROR: OpenJDK 17 not found. Run: bash scripts/self-build-on-device.sh --bootstrap-sdk" >&2
        return 1
    }
    ah="$(detect_android_home)" || {
        echo "ERROR: ANDROID_HOME not found. Run: bash scripts/self-build-on-device.sh --bootstrap-sdk" >&2
        return 1
    }
    export JAVA_HOME="$jh"
    export ANDROID_HOME="$ah"
    export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
    printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$SOURCE_DIR/local.properties"
    chmod +x "$SOURCE_DIR/gradlew"

    mkdir -p "$OUT_DIR"
    local heap="${SOL_SELF_BUILD_HEAP:--Xmx2560m}"
    local gradle_args=(
        "-PsolArm64Only=true"
        "-PsolSkipSelfSourceArchive=true"
        "-Pkotlin.compiler.execution.strategy=in-process"
        "-Dorg.gradle.jvmargs=${heap} -Dfile.encoding=UTF-8"
        "--no-daemon"
        "--no-build-cache"
    )
    if [[ -d "$SOURCE_DIR/build/codex-mobile/assets/codex-mobile" ]]; then
        gradle_args+=("-PsolCodexWebAssets=build/codex-mobile/assets")
        # On a handset there is no desktop NDK host toolchain. Gradle verifies
        # the installed APK's complete UCI bundle, or omits it for legacy builds.
        if [[ "$(uname -m)" == aarch64 || "$(uname -s)" == Android ]]; then
            gradle_args+=("-PsolBoardFromApk=${SOL_INSTALLED_APK:-}")
        fi
    fi
    # Reuse prebuilt Rust JNI kernel, Codex CLI, and Termux runtime extracted from the installed APK
    # whenever cargo/NDK are not installed on the phone!
    if [[ -f "$SOURCE_DIR/build/rehydrated/kernel/arm64-v8a/libsol_kernel.so" ]] && ! command -v cargo >/dev/null 2>&1; then
        gradle_args+=("-PsolPrebuiltKernelDir=$SOURCE_DIR/build/rehydrated/kernel")
    fi
    if [[ -f "$SOURCE_DIR/build/rehydrated/agent-rt/arm64-v8a/libsol_agent_rt.so" ]]; then
        gradle_args+=("-PsolAgentRtDir=$SOURCE_DIR/build/rehydrated/agent-rt")
    fi
    if [[ -d "$SOURCE_DIR/build/rehydrated/termux" ]]; then
        gradle_args+=("-PsolTermuxDir=$SOURCE_DIR/build/rehydrated/termux")
    fi
    # On ARM64 Linux / Android handsets, AGP's default Maven aapt2 is x86_64; override if a native arm64 aapt2 is available.
    if [[ "$(uname -m 2>/dev/null || echo unknown)" == "aarch64" ]]; then
        local arm_aapt2=""
        for cand in "${SOL_ARM64_AAPT2:-}" "$SDK_ROOT/bin/aapt2" "$(command -v aapt2 2>/dev/null || true)"; do
            if [[ -n "$cand" && -x "$cand" ]]; then
                arm_aapt2="$cand"
                break
            fi
        done
        if [[ -n "$arm_aapt2" ]]; then
            gradle_args+=("-Pandroid.aapt2FromMavenOverride=$arm_aapt2")
        else
            echo "NOTE: Running on aarch64 without a native ARM64 aapt2 binary (set SOL_ARM64_AAPT2 or place arm64 aapt2 in $SDK_ROOT/bin/aapt2 if :processResources fails)." >&2
        fi
    fi

    if [[ "$variant" == "release" ]]; then
        ./gradlew :app:assembleRelease -PsolPublicEdition=true -PsolMobileReleaseChannel=public "${gradle_args[@]}"
        local apk
        apk="$(find app/build/outputs/apk/release -name '*.apk' | head -n 1)"
        cp -f "$apk" "$OUT_DIR/codex-go-self-release.apk"
        echo "Built release APK: $OUT_DIR/codex-go-self-release.apk"
        echo "Install via sol_device_shell: pm install -r -t \"$OUT_DIR/codex-go-self-release.apk\""
    else
        ./gradlew :app:assembleDebug -PsolAurora=true -PsolLab=true "${gradle_args[@]}"
        local apk
        apk="$(find app/build/outputs/apk/debug -name '*.apk' | head -n 1)"
        cp -f "$apk" "$OUT_DIR/codex-go-self-debug.apk"
        echo "Built debug APK: $OUT_DIR/codex-go-self-debug.apk"
        echo "Install via sol_device_shell: pm install -r -t \"$OUT_DIR/codex-go-self-debug.apk\""
    fi
}

cmd_export_sdcard() {
    local dest="${1:-/sdcard/CodexGo/source}"
    mkdir -p "$dest"
    if command -v tar >/dev/null 2>&1; then
        tar --exclude='.git' --exclude='build' --exclude='.gradle' --exclude='app/build' \
            --exclude='sol-core/build' --exclude='rust/target' -cf - -C "$SOURCE_DIR" . | tar -xf - -C "$dest"
        echo "Exported source tree to: $dest"
    else
        cp -r "$SOURCE_DIR"/. "$dest"/
        echo "Copied source tree to: $dest"
    fi
}

case "${1:-}" in
    --status) cmd_status ;;
    --rehydrate-assets) cmd_rehydrate_assets ;;
    --test-web) cmd_test_web ;;
    --bootstrap-sdk) cmd_bootstrap_sdk ;;
    --build-apk) shift; cmd_build_apk "$@" ;;
    --export-sdcard) shift; cmd_export_sdcard "${1:-/sdcard/CodexGo/source}" ;;
    -h|--help|"") usage ;;
    *) echo "Unknown command: $1" >&2; usage >&2; exit 2 ;;
esac
