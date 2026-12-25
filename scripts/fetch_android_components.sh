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
  curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 "https://registry.npmjs.org/@openai/codex/-/codex-0.181.0-alpha.15-linux-$arch.tgz" -o "$tmp/$arch.tgz"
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
fetch_cli arm64-v8a arm64 aarch64-unknown-linux-musl 69f1c7fb1c53cd185d04e6543f715f1a5d703df330df949fc3f9621a52e75174
fetch_cli x86_64 x64 x86_64-unknown-linux-musl be4b757bf62726327e9dec05e4c9add999dc10fef30a264e391d6e78a7588ec9
fetch_ocr det f42c0fbd294d95eac1a550e131b277dac97462c8025fa4b6c3cec1b7894bd3d5
fetch_ocr rec e16e242de5937ad92609223f19bc2aff3727ee40b095f996907c24749bad251b
printf 'Build from the repository root\n./gradlew :app:assembleDebug -PsolLab=true -PsolAgentRtDir="%s/runtime" -PsolOcrDir="%s/ocr"\n' "$out" "$out"
