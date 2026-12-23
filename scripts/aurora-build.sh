#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ ${SOL_ENABLE_DSH:-0} != 1 ]]; then
    exec bash scripts/aurora-codex.sh "$@"
fi
host="${SOL_DSH_HOST_DIR:-../agent-platform/engines/dsh-host/android-host}"
host="$(cd "$host" && pwd -P)"
: "${SOL_OCR_DIR:?Provide the directory with det.onnx and rec.onnx}"
: "${SOL_RUNTIME_SHA:?Provide the signed Codex component SHA-256}"
: "${SOL_RUNTIME_URL:?Provide its HTTPS release URL}"
if [[ -z ${SOL_STUDIO_DSH_RUNTIME:-} ]]; then
    apk="${SOL_STUDIO_APK:-../agent-platform/dist/Sol-Studio-arm64-v8a.apk}"
    hash="$(shasum -a 256 "$apk" | awk '{print $1}')"
    [[ "$hash" == 2d2ea5a599b828f1b9363d1c3587cb1c6dd7cc99715bf632e1d29e39d00424c4 ]] || {
        echo 'Unexpected Studio package. Supply a source-built SOL_STUDIO_DSH_RUNTIME instead.' >&2
        exit 1
    }
    export SOL_STUDIO_DSH_RUNTIME="$PWD/build/aurora-runtime/$hash"
    dest="$SOL_STUDIO_DSH_RUNTIME/arm64-v8a"
    mkdir -p "$dest/jniLibs/arm64-v8a"
    unzip -oq "$apk" 'assets/runtime/*' -d "$dest"
    for name in proot proot-loader android-shmem talloc; do
        unzip -op "$apk" "lib/arm64-v8a/lib$name.so" > "$dest/jniLibs/arm64-v8a/lib$name.so"
    done
fi
if [[ $# == 0 ]]; then set -- :sol-core:test :app:testDebugUnitTest :app:assembleDebug; fi
exec ./gradlew --max-workers=3 "-Dorg.gradle.jvmargs=-Xmx8192m -XX:ReservedCodeCacheSize=512m" -Pkotlin.compiler.execution.strategy=in-process \
    -PsolLab=true -PsolLite=true -PsolRouterApiUrl= -PsolStudioDshAbi=arm64-v8a \
    "-PsolDshHostDir=$host" "-PsolOcrDir=$SOL_OCR_DIR" \
    "-PsolRuntimeSha=$SOL_RUNTIME_SHA" "-PsolRuntimeUrl=$SOL_RUNTIME_URL" "$@"
