#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Verify both full snapshots before building the local 4096 fork.
bash scripts/solnext-codex-source.sh --verify
home="${CODEX_4096_DIR:-$HOME/Projects/openblue-codex-web-deployment}"
base="$home/vendor/codex-web-26.1103.60933"
runtime="$home/releases/native-26.1103.60933/runtime"
# Private source deliveries include the reviewed components alongside the Web fork.
if [[ -d "$PWD/codex-mobile/components/skills" && -d "$PWD/codex-mobile/components/openai-plugins" ]]; then
  runtime="$PWD/codex-mobile/components"
fi
default_asar="$base/scratch/ChatGPT.app/Contents/Resources/app.asar"
if [[ -f /Applications/ChatGPT.app/Contents/Resources/app.asar && -f /Applications/ChatGPT.app/Contents/Resources/webview.asar ]]; then
  default_asar=/Applications/ChatGPT.app/Contents/Resources/app.asar
fi
export CODEX_DESKTOP_ASAR="${CODEX_DESKTOP_ASAR:-$default_asar}"
export CODEX_DESKTOP_WEBVIEW_ASAR="${CODEX_DESKTOP_WEBVIEW_ASAR:-$(dirname "$CODEX_DESKTOP_ASAR")/webview.asar}"
export CODEX_4096_SKILLS="${CODEX_4096_SKILLS:-$runtime/skills}"
export CODEX_4096_PLUGINS="${CODEX_4096_PLUGINS:-$runtime/openai-plugins}"
export CODEX_WEB_MODULES="${CODEX_WEB_MODULES:-$base/node_modules}"
export SOL_OCR_DIR="${SOL_OCR_DIR:-$PWD/build/aurora-input/ocr}"
out="${CODEX_MOBILE_STAGE:-$PWD/build/codex-mobile}"
if [[ ! -f "$CODEX_WEB_MODULES/vite/package.json" ]]; then
  export CODEX_WEB_MODULES="$PWD/codex-mobile/codex-web/node_modules"
  [[ -f "$CODEX_WEB_MODULES/vite/package.json" ]] || npm ci --prefix codex-mobile/codex-web --ignore-scripts
fi
if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ]]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
fi
if [[ -z "${ANDROID_HOME:-}" && -d /opt/homebrew/share/android-commandlinetools ]]; then
  export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
fi
node codex-mobile/prepare.mjs "$out" --repack
node "$out/stage/node_modules/typescript/bin/tsc" -p "$out/stage/src/server/tsconfig.json" --noEmit
if [[ $# == 0 ]]; then set -- :sol-core:test :app:testDebugUnitTest :app:assembleDebug; fi
exec bash scripts/aurora-codex.sh "-PsolCodexWebAssets=$out/assets" "$@"
