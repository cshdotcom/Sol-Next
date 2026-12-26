#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# Use a trusted private release only. Check its SHA-256 against the release list first.
set -euo pipefail
usage() {
    cat <<'USAGE'
bash scripts/codex-mobile-from-apk.sh trusted-arm64.apk [--rebuild-web] [--prepare-only | Gradle tasks]
bash scripts/codex-mobile-from-apk.sh trusted-arm64.apk --web-only

The default reuses desktop.zip and rebuilds Android. --rebuild-web rebuilds the
Web bridge, preload and mobile adapters before Android. --prepare-only skips
Gradle. --web-only rebuilds the Web package without staging native tools or OCR.
Set CODEX_IMPORT_DIR for output and CODEX_WEB_MODULES for installed node_modules.
USAGE
}
if [[ $# == 0 ]]; then usage >&2; exit 2; fi
if [[ "$1" == --help || "$1" == -h ]]; then usage; exit 0; fi
apk="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
shift
mode=import
prepare=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --prepare-only) prepare=true ;;
        --rebuild-web) if [[ "$mode" != web-only ]]; then mode=rebuild; fi ;;
        --web-only) mode=web-only; prepare=true ;;
        *) break ;;
    esac
    shift
done
if [[ "$prepare" == true && $# -gt 0 ]]; then usage >&2; exit 2; fi
cd "$(dirname "$0")/.."
unset UNZIP UNZIPOPT ZIPINFO ZIPINFOOPT ZIP ZIPOPT
node scripts/solnext-verify-apk.mjs "$apk"
if [[ "$mode" == import ]]; then
    if ! node -e '
      const { execFileSync } = require("node:child_process");
      const fs = require("node:fs");
      const os = require("node:os");
      const path = require("node:path");
      const apk = process.argv[1];
      const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "sol-apk-check-"));
      let ok = false;
      try {
        execFileSync("unzip", ["-qq", apk, "assets/codex-mobile/desktop.zip", "-d", tmp]);
        const dz = path.join(tmp, "assets/codex-mobile/desktop.zip");
        const list = execFileSync("unzip", ["-Z1", dz], { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 }).split(/\r?\n/);
        if (list.includes("scratch/asar/webview/i18n.js")) {
          const html = execFileSync("unzip", ["-p", dz, "scratch/asar/webview/index.html"], { encoding: "utf8" });
          const i18nTags = html.match(/<script\b[^>]*\bsrc=["'\'']\/i18n\.js(?:\?[^"'\'']*)?["'\''][^>]*>\s*<\/script>/gi) || [];
          ok = i18nTags.length === 1;
        }
      } catch {
        ok = false;
      } finally {
        fs.rmSync(tmp, { recursive: true, force: true });
      }
      if (!ok) process.exitCode = 1;
    ' "$apk"; then
        echo "Cached desktop.zip in APK lacks scratch/asar/webview/i18n.js; rebuilding Web assets (--rebuild-web)" >&2
        mode=rebuild
    fi
fi
if [[ "$mode" != import ]]; then
    if [[ -z "${CODEX_WEB_MODULES:-}" ]]; then
        export CODEX_WEB_MODULES="$PWD/codex-mobile/codex-web/node_modules"
        if [[ ! -f "$CODEX_WEB_MODULES/vite/bin/vite.js" || ! -f "$CODEX_WEB_MODULES/typescript/bin/tsc" ]]; then
            npm ci --prefix codex-mobile/codex-web --ignore-scripts --include=dev
        fi
    fi
    [[ -f "$CODEX_WEB_MODULES/vite/bin/vite.js" && -f "$CODEX_WEB_MODULES/typescript/bin/tsc" ]] ||
        { echo "Set CODEX_WEB_MODULES to the installed node_modules directory" >&2; exit 1; }
fi
output="${CODEX_IMPORT_DIR:-$PWD/build/codex-apk-input}"
mkdir -p "$output"
output="$(cd "$output" && pwd)"
bundle="$(mktemp -d "$output/input-XXXXXXXX")"
trap 'rm -rf -- "$bundle"' EXIT
node codex-mobile/apk-input.mjs "$apk" "$bundle" "$mode"
if [[ "$mode" != import ]]; then
    node codex-mobile/prepare.mjs "$bundle" --from-apk
    node "$bundle/stage/node_modules/typescript/bin/tsc" -p "$bundle/stage/src/server/tsconfig.json" --noEmit
fi
printf '%s\n' "${bundle##*/}" > "$bundle/.active"
mv -f "$bundle/.active" "$output/active"
trap - EXIT
printf 'Prepared %s\n' "$bundle/assets/codex-mobile/desktop.zip"
if [[ "$prepare" == true ]]; then exit 0; fi
export SOL_AGENT_RT_DIR="$bundle/rt" SOL_TERMUX_DIR="$bundle/termux" SOL_OCR_DIR="$bundle/ocr"
if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ]]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
fi
if [[ -z "${ANDROID_HOME:-}" && -d /opt/homebrew/share/android-commandlinetools ]]; then
    export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
fi
if [[ $# == 0 ]]; then set -- :sol-core:test :app:testDebugUnitTest :app:assembleDebug; fi
exec bash scripts/aurora-codex.sh "-PsolCodexWebAssets=$bundle/assets" "$@"
