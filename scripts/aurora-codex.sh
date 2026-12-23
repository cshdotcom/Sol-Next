#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
rt="${SOL_AGENT_RT_DIR:-$HOME/.cache/sol-agent-rt}"
term="${SOL_TERMUX_DIR:-$HOME/.cache/sol-termux}"
for bin in "$rt/arm64-v8a/libsol_agent_rt.so" "$term/jni/arm64-v8a/libsol_t_bash.so" "$term/jni/arm64-v8a/libsol_t_bun.so"; do
    [[ -s "$bin" ]] || { echo "Missing $bin" >&2; exit 1; }
done
: "${SOL_OCR_DIR:?Set SOL_OCR_DIR}"
if [[ $# == 0 ]]; then set -- :sol-core:test :app:testDebugUnitTest :app:assembleDebug; fi
exec ./gradlew --max-workers=3 "-Dorg.gradle.jvmargs=-Xmx8192m -XX:ReservedCodeCacheSize=512m" -Pkotlin.compiler.execution.strategy=in-process \
    -PsolLab=true -PsolAurora=true -PsolLite=false -PsolRouterApiUrl= \
    "-PsolAgentRtDir=$rt" "-PsolTermuxDir=$term" "-PsolOcrDir=$SOL_OCR_DIR" "$@"
