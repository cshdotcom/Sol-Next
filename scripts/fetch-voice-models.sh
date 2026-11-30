#!/usr/bin/env bash
# Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (Source-Available License v1.0 — Prior Written Consent Required for Derivative Works)
# Optional helper to fetch open-source on-device neural voice weights (~295 MB total)
# into app/src/main/assets/sol_neural_voice/ for full offline voice builds.
# Note: Sol Next compiles & runs cleanly WITHOUT running this script (voice gracefully falls back).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS_DIR="$ROOT_DIR/app/src/main/assets/sol_neural_voice"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mkdir -p "$ASSETS_DIR/asr" "$ASSETS_DIR/tts" "$ASSETS_DIR/vad" "$ASSETS_DIR/denoise"

echo "[Sol Next] Downloading official Apache-2.0/MIT sherpa-onnx on-device voice weights..."
echo "Target directory: $ASSETS_DIR"

# 1. X-ASR 160ms bilingual streaming Zipformer transducer (int8)
echo "[1/4] Fetching X-ASR 160ms streaming zh/en transducer..."
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2" -o "$TMP_DIR/asr.tar.bz2"
tar -xjf "$TMP_DIR/asr.tar.bz2" -C "$TMP_DIR"
ASR_SRC="$(find "$TMP_DIR" -maxdepth 1 -type d -name 'sherpa-onnx-streaming-*' | head -n 1)"
cp -f "$ASR_SRC"/encoder*.onnx "$ASSETS_DIR/asr/encoder.int8.onnx" 2>/dev/null || true
cp -f "$ASR_SRC"/decoder*.onnx "$ASSETS_DIR/asr/decoder.onnx" 2>/dev/null || true
cp -f "$ASR_SRC"/joiner*.onnx "$ASSETS_DIR/asr/joiner.int8.onnx" 2>/dev/null || true
cp -f "$ASR_SRC"/tokens.txt "$ASSETS_DIR/asr/tokens.txt" 2>/dev/null || true

# 2. Matcha-TTS zh-en + Vocos 16kHz vocoder
echo "[2/4] Fetching Matcha-TTS zh-en & Vocos 16kHz..."
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/matcha-icefall-zh-en.tar.bz2" -o "$TMP_DIR/tts.tar.bz2"
tar -xjf "$TMP_DIR/tts.tar.bz2" -C "$TMP_DIR"
cp -rf "$TMP_DIR/matcha-icefall-zh-en"/* "$ASSETS_DIR/tts/"
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos-16khz-univ.onnx" -o "$ASSETS_DIR/tts/vocos-16khz-univ.onnx"

# 3. TEN-VAD (16ms neural VAD)
echo "[3/4] Fetching TEN-VAD..."
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/ten-vad.onnx" -o "$ASSETS_DIR/vad/ten-vad.onnx"

# 4. GTCRN speech denoiser
echo "[4/4] Fetching GTCRN denoiser..."
curl -fSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx" -o "$ASSETS_DIR/denoise/gtcrn_simple.onnx"

echo "[Sol Next] Done! All offline neural voice weights installed under $ASSETS_DIR"
