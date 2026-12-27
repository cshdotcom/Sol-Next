#!/usr/bin/env bash
# Check the signed Aurora 1108 preview against its local pre-port APK.
set -euo pipefail
cd "$(dirname "$0")/.."
base="${1:-build/ccswitch-before-623492879.apk}"
apk="${2:-app/build/outputs/apk/debug/app-debug.apk}"
tools="${ANDROID_BUILD_TOOLS:-${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/36.0.0}"
[[ -s "$base" && -s "$apk" ]] || { echo 'Missing baseline or candidate APK' >&2; exit 1; }
old=$(wc -c <"$base")
new=$(wc -c <"$apk")
printf 'baseline=%d candidate=%d saved=%d bytes\n' "$old" "$new" "$((old - new))"
if ((old != 623492879 || new > old)); then
    echo 'Wrong baseline or APK exceeds the signed 1108 budget. Build with an empty APK output directory.' >&2
    exit 1
fi
signer() {
    "$tools/apksigner" verify --print-certs "$1" | grep -E '^Signer #[0-9]+ certificate SHA-256 digest:'
}
expected=6a1132d209734f643747bb37a70a330963f7d0d72b841a2df607348affe70b52
[[ "$(shasum -a 256 "$base" | cut -d' ' -f1)" == "$expected" ]] || { echo 'Baseline SHA-256 changed' >&2; exit 1; }
before=$(signer "$base")
after=$(signer "$apk")
[[ -n "$before" && "$before" == "$after" ]] || { echo 'APK signer changed' >&2; exit 1; }
manifest() {
    "$tools/aapt2" dump badging "$1" | grep -E '^(package|native-code):'
}
identity=$(manifest "$apk")
[[ "$identity" == "$(manifest "$base")" ]] || { echo 'APK identity changed' >&2; exit 1; }
echo "$identity"
node scripts/solnext-cc-switch-presets.mjs --check
python3 - "$apk" <<'PY'
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tarfile import open as tar_open
from zipfile import ZipFile
import json,sys

def require(ok,item):
    if not ok: raise SystemExit("Failed APK check: "+item)

def same(data,path):
    require(data == Path(path).read_bytes(), path)

with ZipFile(sys.argv[1]) as apk:
    entries = apk.namelist()
    require(len(set(entries)) == len(entries), "duplicate entries")
    presets = "solnext-models/cc-switch-presets.json"
    buf = apk.read("assets/"+presets)
    same(buf, "app/src/codexMobile/assets/"+presets)
    require(len(json.loads(buf)) >= 1438, "preset count")
    same(apk.read("assets/licenses/CC-Switch-MIT.txt"), "cc-switch/upstream/LICENSE")
    web = "assets/codex-mobile/desktop"
    with apk.open(web+".zip") as stream:
        digest = sha256()
        for chunk in iter(lambda: stream.read(1024*1024), b""): digest.update(chunk)
        require(digest.hexdigest() == apk.read(web+".sha256").decode().strip(), "desktop SHA-256")
        stream.seek(0)
        with ZipFile(stream) as inner:
            same(inner.read("boot.cjs"), "codex-mobile/android/boot.cjs")
            same(inner.read("scratch/asar/webview/phone.js"), "codex-mobile/android/phone.js")
    root = "assets/codex-go-source/"
    data = apk.read(root+"source.tgz")
    meta = json.loads(apk.read(root+"manifest.json"))
    digest = sha256(data).hexdigest()
    require(digest == meta["sourceSha256"] == apk.read(root+"source.sha256").decode().strip(), "source SHA-256")
    require(len(data) == meta["bytes"] and meta["versionCode"] == 1108, "source manifest")
    with tar_open(fileobj=BytesIO(data),mode="r:gz") as src:
        files = {m.name.removeprefix("./"):m for m in src if m.isfile()}
        require(not any(n.startswith("cc-switch/upstream/") for n in files), "desktop sources in APK")
        for name in ("cl100k_base.ranks","o200k_base.ranks","LICENSE-tiktoken.txt"):
            rel = "sol-core/src/main/resources/solusage/"+name
            same(apk.read("solusage/"+name), rel)
            require((rel in files) == name.endswith(".txt"), rel)
        for name in ("app/build.gradle.kts","scripts/self-build-on-device.sh",
                     "sol-core/src/main/kotlin/ai/sol/next/core/net/SolProviderGateway.kt",
                     "codex-mobile/android/boot.cjs","codex-mobile/android/phone.js",
                     "app/src/codexMobile/assets/"+presets,
                     *("app/src/main/java/ai/sol/next/"+x+".kt" for x in (
                        "superapp/SolCcSwitchStore","superapp/CcSwitchSqlImport","superapp/SolCcSwitchPresets",
                        "canvas/orbit/SolCcSwitchStudioSheet","bridge/SolSelfSourceSync","bridge/CcSwitchChatFailover",
                        "bridge/SolEmbeddedAgentRuntime","bridge/SolAndroidWorkbenchRuntime","bridge/OfficialCodex","bridge/AiStudioInference"))):
            same(src.extractfile(files[name]).read(),name)
    print("source="+digest+" runtime tables, web, licenses and native sources verified")
PY
