#!/usr/bin/env bash
# Fetch the public Android binaries used by Sol Next. No private signing material required.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
out="${1:-$root/.gradle/sol-components}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
verify_component() {
  local digest=$1 file=$2
  if command -v sha256sum >/dev/null; then
    printf '%s  %s\n' "$digest" "$file" | sha256sum -c -
  else
    printf '%s  %s\n' "$digest" "$file" | shasum -a 256 -c -
  fi
}
fetch_cli() {
  local abi=$1 arch=$2 triple=$3 sha=$4
  local binary="$out/runtime/$abi/libsol_agent_rt.so"
  mkdir -p "$(dirname "$binary")"
  if [[ -s "$binary" ]] && verify_component "$sha" "$binary";then return;fi
  curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 "https://registry.npmjs.org/@openai/codex/-/codex-0.177.4-linux-$arch.tgz" -o "$tmp/$arch.tgz"
  tar -xOzf "$tmp/$arch.tgz" "package/vendor/$triple/bin/codex" > "$tmp/$arch.bin"
  verify_component "$sha" "$tmp/$arch.bin"
  install -m 755 "$tmp/$arch.bin" "$binary"
}
fetch_ocr() {
  local name=$1 sha=$2 dst
  dst="$out/ocr/$name.onnx"
  mkdir -p "$out/ocr"
  if [[ -s "$dst" ]] && verify_component "$sha" "$dst";then return;fi
  curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv6/$name/PP-OCRv6_${name}_tiny.onnx" -o "$tmp/$name.onnx"
  verify_component "$sha" "$tmp/$name.onnx"
  install -m 644 "$tmp/$name.onnx" "$dst"
}
fetch_cli arm64-v8a arm64 aarch64-unknown-linux-musl 8258eb0e4ebc1e36afd199f9f043b3b7c81fd3bbd164f497838d5a3c0566c8a5
fetch_cli x86_64 x64 x86_64-unknown-linux-musl 3a06dba71debee8e224a2456767df20081b94478eae5341af05a8ba5f132885f
fetch_ocr det f42c0fbd294d95eac1a550e131b277dac97462c8025fa4b6c3cec1b7894bd3d5
fetch_ocr rec e16e242de5937ad92609223f19bc2aff3727ee40b095f996907c24749bad251b
printf 'Build from the repository root\n./gradlew :app:assembleDebug -PsolLab=true -PsolAgentRtDir="%s/runtime" -PsolOcrDir="%s/ocr"\n' "$out" "$out"
