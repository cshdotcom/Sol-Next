#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Lab only. The matching base must have the same package, version and debug certificate.
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME}"
tools="$ANDROID_HOME/build-tools/36.0.0"
out="${1:?Pass an absolute output APK path}"
version="${2:?Pass the Lab version code}"
[[ "$out" = /* && "$version" =~ ^[0-9]+$ ]]
runtime=$(cd "${SOL_AGENT_RT_DIR:-.gradle/sol-components/runtime}" && pwd)
termux=$(cd "${SOL_TERMUX_DIR:-$HOME/.cache/sol-termux}" && pwd)
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
cd "$stage"
mkdir -p lib/arm64-v8a
cp "$runtime/arm64-v8a/libsol_agent_rt.so" lib/arm64-v8a/
printf '%s  %s\n' 8258eb0e4ebc1e36afd199f9f043b3b7c81fd3bbd164f497838d5a3c0566c8a5 lib/arm64-v8a/libsol_agent_rt.so | shasum -a 256 -c -
for kind in t py; do
    cp "$termux/jni/arm64-v8a"/libsol_"$kind"_*.so lib/arm64-v8a/
done
test -s lib/arm64-v8a/libsol_t_bun.so
test -s lib/arm64-v8a/libsol_t_bash.so
cat > AndroidManifest.xml <<MANIFEST
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="ai.sol.next.coretest"
    split="config.solruntime" android:versionCode="$version" android:versionName="0.3.7">
    <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="36"/>
    <application android:hasCode="false" android:extractNativeLibs="true"/>
</manifest>
MANIFEST
"$tools/aapt2" link --manifest AndroidManifest.xml -I "$ANDROID_HOME/platforms/android-36/android.jar" -o split.apk
zip -q -X split.apk lib/arm64-v8a/*.so
"$tools/zipalign" -P 16 -f 4 split.apk aligned.apk
"$tools/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android --v4-signing-enabled false --out "$out" aligned.apk
"$tools/apksigner" verify --print-certs "$out"
shasum -a 256 "$out"
