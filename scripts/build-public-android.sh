#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the public ARM64 client with the builder's own release certificate.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
root="$(pwd -P)"
fail() { printf 'Build stopped: %s\n' "$*" >&2; exit 1; }
mode=upstream
action=build
offline=false
for option in "$@"; do
case "$option" in
    --help|-h) cat <<'HELP'
bash scripts/build-public-android.sh [--components] [--offline] [--prepare-only | --test]
Requires JDK 17, Android SDK 36 + NDK 29, Node 22.12+ and Rust (see docs/BUILD-ANDROID.md).
The default downloads pinned upstream components. It never downloads an Android app.
--components uses independent CLI, terminal, OCR and desktop files without a previous APK.
--offline uses only local inputs and previously populated development tool caches.
--prepare-only verifies inputs and builds Web assets without creating a signing key.
For an existing signing identity set SOL_KEYSTORE (absolute), SOL_KEYSTORE_PASSWORD,
SOL_KEY_ALIAS and optionally SOL_KEY_PASSWORD. No install, upload or official signing is performed.
HELP
        exit 0 ;;
    --prepare-only|--test)
        [[ "$action" == build ]] || fail "Choose either --prepare-only or --test"
        action="$option" ;;
    --offline) offline=true ;;
    --components) mode=components ;;
    *) fail "See --help" ;;
esac
done
[[ -z "${CODEX_GO_INPUT_APK:-}" ]] || fail "Unset CODEX_GO_INPUT_APK. This build never takes a previous Android APK."
if [[ "$mode" == components ]]; then
    for var in SOL_AGENT_RT_DIR SOL_TERMUX_DIR SOL_OCR_DIR CODEX_DESKTOP_ASAR \
        CODEX_DESKTOP_WEBVIEW_ASAR CODEX_4096_SKILLS CODEX_4096_PLUGINS; do
        [[ "${!var:-}" = /* ]] || fail "Set $var to an absolute path (see docs/BUILD-ANDROID.md)"
    done
fi
npm_flags=(--ignore-scripts --include=dev --include=optional --no-audit --no-fund)
gradle_flags=(--no-daemon --no-build-cache)
gradle_cmd=(bash gradlew)
if [[ "$offline" == true ]]; then
    npm_flags+=(--offline)
    gradle_flags+=(--offline)
    export CARGO_NET_OFFLINE=true
    if [[ "$action" != --prepare-only ]]; then
        gradle_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
        # Offline must never start a wrapper download. Use the distribution
        # installed by this repository's exact Gradle 8.11.1 binary URL.
        dist="$gradle_home/wrapper/dists/gradle-8.11.1-bin/bpt9gzteqjrbo1mjrsomdt32c"
        gradle_cmd=(bash "$dist/gradle-8.11.1/bin/gradle")
        [[ -f "$dist/gradle-8.11.1-bin.zip.ok" && -f "${gradle_cmd[1]}" && \
           -f "$dist/gradle-8.11.1/lib/gradle-launcher-8.11.1.jar" ]] || fail "Gradle 8.11.1 missing. Run once online."
    fi
fi
# A developer's private environment must not silently select a vault or old native build.
unset SOL_VAULT_FILE SOL_PUBLIC_DEEPSEEK_KEY SOL_PREBUILT_KERNEL_DIR SOL_CERT_SHA256
unset CODEX_WEB_MODULES UNZIP UNZIPOPT ZIPINFO ZIPINFOOPT ZIP ZIPOPT
for program in node npm bash gzip rustc cargo java keytool curl zip unzip tar bsdtar git; do
    command -v "$program" >/dev/null || fail "Missing $program (see docs/BUILD-ANDROID.md)"
done
node -e 'const [a,b]=process.versions.node.split(".").map(Number); if(a<22 || (a===22 && b<12)) process.exit(1)' || fail "Use Node 22.12+ or 24"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$ANDROID_HOME" ]] || fail "Set ANDROID_HOME to the Android SDK"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
for component in platforms/android-36/android.jar ndk/29.0.13846066/source.properties \
    build-tools/34.0.0/source.properties build-tools/36.0.0/aapt build-tools/36.0.0/apksigner build-tools/36.0.0/dexdump; do
    [[ -f "$ANDROID_HOME/$component" ]] || fail "Missing SDK component $component"
done
for target in aarch64-linux-android x86_64-linux-android; do
    [[ -d "$(rustc --print target-libdir --target "$target")" ]] || fail "Run rustup target add $target"
done
# The ZIP includes the upstream source snapshots. Verify even on cache hits.
bash scripts/solnext-codex-source.sh --verify
export SOL_BOARD_UCI_ARCHIVE="$root/app/Fairy-Stockfish-4214d898896ce536a79c9d92494f7a5d22e99044.tgz"
node -e 'const b = require("node:fs").readFileSync(process.env.SOL_BOARD_UCI_ARCHIVE);
  if (require("node:crypto").createHash("sha256").update(b).digest("hex") !== "b915b6b58946387f603d6183374fbf48aad435a206015f00f1d9ea601adcd96b") process.exit(1)' || fail "Invalid board engine source"
if grep -Eiq '^[[:space:]]*sol(Keystore|KeyPassword|KeyAlias|VaultFile|PublicDeepSeekKey)' gradle.properties; then
    fail "Keep private signing and vault settings out of the packaged gradle.properties"
fi
cache="$root/build/public-android"
mkdir -p "$cache"
objects="${XDG_CACHE_HOME:-$HOME/.cache}/codex-go/1122-upstream"
if [[ "$mode" != components ]]; then
    [[ "$objects" = /* && "$objects" != "$root/"* ]] || fail "Keep the component cache outside the source directory"
fi
# Stage in a unique directory so stale runtime files cannot enter the new APK.
stage="$(mktemp -d "$cache/stage.XXXXXXXX")"
trap 'rm -rf -- "$stage"' EXIT
bundle="$stage/bundle"
mkdir "$bundle"
(
    unset SOL_KEYSTORE SOL_KEYSTORE_PASSWORD SOL_KEY_ALIAS SOL_KEY_PASSWORD TAR_OPTIONS
    if [[ "$mode" == upstream ]]; then
        mkdir -p "$objects"
        objects="$(cd "$objects" && pwd -P)"
        [[ "$objects" != "$root" && "$objects" != "$root/"* ]] || fail "Unsafe component cache"
        if [[ "$offline" == false ]]; then
            bash scripts/fetch_android_components.sh "$objects/tools" --arm64-only
            node scripts/fetch-android-termux.mjs "$objects/termux"
            node scripts/fetch-android-desktop.mjs "$objects/desktop" "$stage/desktop"
        else
            node scripts/fetch-android-desktop.mjs "$objects/desktop" "$stage/desktop" --offline
        fi
        export SOL_AGENT_RT_DIR="$objects/tools/runtime" SOL_OCR_DIR="$objects/tools/ocr"
        export SOL_TERMUX_DIR="$objects/termux"
        export CODEX_DESKTOP_ASAR="$stage/desktop/app.asar"
        export CODEX_DESKTOP_WEBVIEW_ASAR="$stage/desktop/webview.asar"
        export CODEX_4096_SKILLS="$stage/desktop/skills/skills/.curated"
        export CODEX_4096_PLUGINS="$stage/desktop/plugins"
    fi
    node scripts/android-inputs.mjs "$bundle"
    npm ci --prefix codex-mobile/codex-web "${npm_flags[@]}"
    export CODEX_WEB_MODULES="$root/codex-mobile/codex-web/node_modules"
    node codex-mobile/prepare.mjs "$bundle" --repack
    node "$bundle/stage/node_modules/typescript/bin/tsc" -p "$bundle/stage/src/server/tsconfig.json" --noEmit
)
if [[ "$action" == --prepare-only ]]; then
    echo "Inputs verified and Web rebuilt. No keys created; temporary files will be removed."
    exit 0
fi
if [[ -z "${SOL_KEYSTORE:-}" ]]; then
    [[ -z "${SOL_KEYSTORE_PASSWORD:-}${SOL_KEY_ALIAS:-}${SOL_KEY_PASSWORD:-}" ]] || fail "Incomplete signing environment"
    keydir="${XDG_DATA_HOME:-$HOME/.local/share}/codex-go/android-release"
    [[ "$keydir" = /* ]] || fail "Use an absolute XDG_DATA_HOME"
    mkdir -p "$(dirname "$keydir")"
    keydir="$(cd "$(dirname "$keydir")" && pwd -P)/android-release"
    [[ "$keydir" != "$root/"* && ! -L "$keydir" ]] || fail "Keep signing keys outside the source tree"
    if mkdir -m 700 "$keydir" 2>/dev/null; then
        SOL_KEYSTORE_PASSWORD="$(node -p 'require("node:crypto").randomBytes(32).toString("hex")')"
        export SOL_KEYSTORE_PASSWORD
        keytool -genkeypair -noprompt -storetype PKCS12 -alias codexgo \
          -keystore "$keydir/release.p12" -storepass:env SOL_KEYSTORE_PASSWORD \
          -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Codex Go Independent Build"
        printf '%s\n' "$SOL_KEYSTORE_PASSWORD" > "$keydir/password"
    fi
    [[ -f "$keydir/release.p12" && -s "$keydir/password" ]] || fail "Incomplete signing directory $keydir. Restore your key before rebuilding"
    export SOL_KEYSTORE="$keydir/release.p12" SOL_KEY_ALIAS=codexgo
    SOL_KEYSTORE_PASSWORD="$(cat "$keydir/password")"
    export SOL_KEYSTORE_PASSWORD
    echo "Local signing directory: $keydir (back up privately)"
else
    [[ "$SOL_KEYSTORE" = /* && -f "$SOL_KEYSTORE" && -n "${SOL_KEYSTORE_PASSWORD:-}" && -n "${SOL_KEY_ALIAS:-}" ]] \
        || fail "Set a complete signing identity (see --help)"
fi
[[ -n "$SOL_KEYSTORE_PASSWORD" ]] || fail "Empty keystore password"
node -e 'const fs = require("node:fs"); if (fs.realpathSync(process.env.SOL_KEYSTORE).startsWith(process.cwd() + "/")) process.exit(1)' || fail "Move your keystore outside the source tree"
# Confirm the selected certificate and check the signed output against it.
keytool -exportcert -alias "$SOL_KEY_ALIAS" -keystore "$SOL_KEYSTORE" \
    -storepass:env SOL_KEYSTORE_PASSWORD -file "$stage/cert.der"
tasks=(:app:assembleRelease)
if [[ "$action" == --test ]]; then tasks+=(:sol-core:test :app:testReleaseUnitTest); fi
"${gradle_cmd[@]}" "${gradle_flags[@]}" --max-workers="${CODEX_GO_WORKERS:-3}" \
    "-Dorg.gradle.jvmargs=-Xmx8192m -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=6 -XX:ReservedCodeCacheSize=512m" \
    -Pkotlin.compiler.execution.strategy=in-process \
    -PsolPublicEdition=true -PsolArm64Only=true -PsolLab=false -PsolAurora=false -PsolLite=false \
    -PsolMobileReleaseChannel=public -PsolUpdateRepo=chongyangzhang92-hub/codex-go \
    -PsolCertSha256= -PsolVaultFile= -PsolPrebuiltKernelDir= -PsolSkipSelfSourceArchive=false \
    "-PsolAgentRtDir=$bundle/rt" "-PsolTermuxDir=$bundle/termux" "-PsolOcrDir=$bundle/ocr" \
    "-PsolCodexWebAssets=$bundle/assets" "${tasks[@]}"
unset SOL_KEYSTORE_PASSWORD SOL_KEY_PASSWORD
node scripts/check-public-android.mjs "$ANDROID_HOME/build-tools/36.0.0" "$stage/cert.der" \
    app/build/outputs/apk/release/app-arm64-v8a-release.apk
