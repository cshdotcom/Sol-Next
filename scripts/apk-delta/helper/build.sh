#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
set -euo pipefail
sdk=${1:?Usage: build.sh ANDROID_SDK OUTPUT_DIRECTORY}
out=${2:?Output directory required}
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
tools="$sdk/build-tools/${BUILD_TOOLS_VERSION:-36.0.0}"
android="$sdk/platforms/android-36/android.jar"
if [[ -z "${JAVA_HOME:-}" && -x /opt/homebrew/opt/openjdk@17/bin/javac ]]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@17
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"
mkdir -p "$out"
work=$(mktemp -d "$out/.helper.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
"$tools/aapt2" compile --dir "$here/res" -o "$work/res.zip"
"$tools/aapt2" link -I "$android" --manifest "$here/AndroidManifest.xml" \
    -o "$work/app.apk" "$work/res.zip"
core="$root/sol-core/src/main/java/ai/sol/next/core/net"
javac -J-Xmx256m -encoding UTF-8 --release 8 -classpath "$android" -d "$work/classes" \
    "$here"/*.java "$root/app/src/main/java/ai/sol/next/os/SolPatchTransfer.java" \
    "$core/ApkDelta.java" "$core/ApkChunkIndex.java"
jar cf "$work/helper.jar" -C "$work/classes" .
"$tools/d8" --release --min-api 29 --lib "$android" --output "$work/dex" "$work/helper.jar"
zip -q -0 -j "$work/app.apk" "$work/dex/classes.dex"
"$tools/zipalign" -f -p 4 "$work/app.apk" "$work/aligned.apk"
"$tools/zipalign" -c -p 4 "$work/aligned.apk"
mv "$work/aligned.apk" "$out/solnext-updater-unsigned.apk"
echo "$out/solnext-updater-unsigned.apk"
