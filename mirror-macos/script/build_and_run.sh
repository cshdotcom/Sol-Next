#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-run}
case "$mode" in run|--verify|--debug|--logs|--telemetry|--package) ;; *)echo "Usage: $0 [--verify|--debug|--logs|--telemetry|--package]" >&2;exit 2;;esac
app='dist/Sol Next Mirror.app'
if [[ "$mode" != --package ]]; then
  # Only stop a previous development copy built in this checkout.
  for pid in $(pgrep -x SolMirror || true); do
    if [[ "$(ps -p "$pid" -o command=)" == "$PWD/$app/Contents/MacOS/SolMirror"* ]]; then kill -TERM "$pid";fi
  done
fi
name=scrcpy-macos-aarch64-v5.1
hash=7b7a3323ab4936bcfee60b4312c58406a8367339f528f5d3a0b871798a8eaa26
mkdir -p vendor dist
src="vendor/$name.tar.gz"
if [[ ! -f "$src" ]];then
  curl --fail --location --proto '=https' -o "$src.part" "https://github.com/Genymobile/scrcpy/releases/download/v5.1/$name.tar.gz"
  mv "$src.part" "$src"
fi
echo "$hash  $src"|shasum -a 256 -c -
tar xzf "$src" -C vendor
swift build -c release --arch arm64
bin="$(swift build -c release --arch arm64 --show-bin-path)"
mkdir -p "$app/Contents/"{MacOS,Resources/engine}
rs="$app/Contents/Resources"
cp "$bin/SolMirror" "$app/Contents/MacOS/"
cp Resources/Info.plist "$app/Contents/"
cp LICENSE Resources/NOTICE.txt "$rs/"
cp vendor/"$name"/{adb,scrcpy,scrcpy-server,scrcpy.png,disconnected.png,LICENSE} "$rs/engine/"
folder=dist/Sol.iconset
mkdir -p "$folder"
for size in 16 32 128 256 512; do
  sips -z "$size" "$size" Resources/Sol.png --out "$folder/icon_${size}x${size}.png" >/dev/null
  sips -z "$((2*size))" "$((2*size))" Resources/Sol.png --out "$folder/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$folder" -o "$rs/Sol.icns"
for tool in adb scrcpy; do codesign --force -s - --options runtime "$rs/engine/$tool";done
codesign --force -s - --options runtime --identifier ai.sol.next.mirror "$app"
codesign --verify --strict --deep --verbose=2 "$app"
case "$mode" in
  --package) ditto -c -k --keepParent "$app" dist/Sol-Next-Mirror-v0.3.6-macOS-arm64.zip;exit;;
  --debug) exec lldb "$app/Contents/MacOS/SolMirror";;
esac
if [[ -n "${SOL_MIRROR_ONLY:-}" ]];then
  /usr/bin/open -n "$app" --args --only-devices "$SOL_MIRROR_ONLY"
else
  /usr/bin/open -n "$app"
fi
case "$mode" in
  --verify) sleep 3;pgrep -x SolMirror;;
  --logs) /usr/bin/log stream --info --style compact --predicate 'process == "SolMirror"';;
  --telemetry) /usr/bin/log stream --info --style compact --predicate 'subsystem == "ai.sol.next.mirror"';;
esac
