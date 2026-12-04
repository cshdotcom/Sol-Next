#!/usr/bin/env bash
# Sol Next 6.5.2 Ceiling Architecture — Real-Device Acceptance Harness
# Usage: ./scripts/verify_652_ceiling_device.sh [adb-serial]
set -euo pipefail

ADB="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb"
SER="${1:-$("$ADB" devices | awk 'NR>1 && $2=="device"{print $1; exit}')}"
if [[ -z "$SER" ]]; then
  echo "ERROR: No connected Android device found. Plug in your physical phone (e.g. Samsung W26 / Xiaomi / Huawei) with USB debugging enabled and rerun."
  exit 1
fi

PKG="ai.sol.next.dev"
ACT="$PKG/ai.sol.next.canvas.SolCanvasActivity"
APK="$(cd "$(dirname "$0")/.." && pwd)/app/build/outputs/apk/release/app-arm64-v8a-release.apk"
OUT_DIR="/tmp/sol-652-device-report-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT_DIR"

MODEL="$("$ADB" -s "$SER" shell getprop ro.product.model | tr -d '\r')"
SDK="$("$ADB" -s "$SER" shell getprop ro.build.version.sdk | tr -d '\r')"
SIZE="$("$ADB" -s "$SER" shell wm size | tr -d '\r')"
echo "=== Sol Next 6.5.2 Ceiling Real-Device Acceptance ==="
echo "Serial: $SER | Model: $MODEL | API: $SDK | $SIZE"
echo "Artifacts: $OUT_DIR"

echo "[1/6] Installing signed Release APK & enabling SolIME + Accessibility..."
"$ADB" -s "$SER" install -r -g "$APK" >/dev/null
"$ADB" -s "$SER" shell settings put secure enabled_accessibility_services "$PKG/ai.sol.next.os.SolOsAccessibilityService" || true
"$ADB" -s "$SER" shell settings put secure accessibility_enabled 1 || true
"$ADB" -s "$SER" shell ime enable "$PKG/ai.sol.next.os.SolInputMethodService" || true
"$ADB" -s "$SER" shell ime set "$PKG/ai.sol.next.os.SolInputMethodService" || true
"$ADB" -s "$SER" shell sh "/storage/emulated/0/Android/data/$PKG/files/usb-start.sh" >/dev/null 2>&1 || true

echo "[2/6] Verifying SolIME + Foldable 3D Bucket + Telemetry UI..."
"$ADB" -s "$SER" shell am start -W -n "$ACT" --es sol_next_open_tab control >/dev/null
sleep 2
"$ADB" -s "$SER" exec-out screencap -p > "$OUT_DIR/01-control-center.png"

echo "[3/6] Pillar 1 — Cold Built-in API Multi-Step Chinese Input + Auto JIT Distillation..."
"$ADB" -s "$SER" shell am start -W -n "$ACT" --ez sol_next_new_chat true --es sol_next_open_tab chat >/dev/null
sleep 1.2
"$ADB" -s "$SER" shell am start -W -n "$ACT" --es sol_next_initial_intent "打开系统设置并在搜索框输入中文测试" >/dev/null
sleep 14
"$ADB" -s "$SER" exec-out screencap -p > "$OUT_DIR/02-cold-built-in-api.png"

echo "[4/6] Pillar 1 & 4 — Airplane-Mode Offline Parameterized JIT System-0 Replay (0 LLM, 0 OCR, 0 Screenshot)..."
"$ADB" -s "$SER" shell cmd connectivity airplane-mode enable >/dev/null 2>&1 || true
"$ADB" -s "$SER" shell svc wifi disable >/dev/null 2>&1 || true
"$ADB" -s "$SER" shell svc data disable >/dev/null 2>&1 || true
sleep 1.5
"$ADB" -s "$SER" shell am start -W -n "$ACT" --ez sol_next_new_chat true --es sol_next_open_tab chat >/dev/null
sleep 1.2
"$ADB" -s "$SER" shell am start -W -n "$ACT" --es sol_next_initial_intent "打开系统设置并在搜索框输入蓝牙配对" >/dev/null
sleep 4
"$ADB" -s "$SER" exec-out screencap -p > "$OUT_DIR/03-offline-jit-param-replay.png"

echo "[5/6] Pillar 4 — Offline Zero-GUI Direct System API (< 15ms, 0 LLM)..."
"$ADB" -s "$SER" shell am start -W -n "$ACT" --ez sol_next_new_chat true --es sol_next_open_tab chat >/dev/null
sleep 1.0
"$ADB" -s "$SER" shell am start -W -n "$ACT" --es sol_next_initial_intent "查看电量和存储空间" >/dev/null
sleep 2.5
"$ADB" -s "$SER" exec-out screencap -p > "$OUT_DIR/04-offline-zerogui-api.png"

echo "[6/6] Restoring network & capturing post-run Hedged Token Ledger + Negative Store telemetry..."
"$ADB" -s "$SER" shell cmd connectivity airplane-mode disable >/dev/null 2>&1 || true
"$ADB" -s "$SER" shell svc wifi enable >/dev/null 2>&1 || true
"$ADB" -s "$SER" shell svc data enable >/dev/null 2>&1 || true
sleep 1.5
"$ADB" -s "$SER" shell am start -W -n "$ACT" --es sol_next_open_tab control >/dev/null
sleep 1.5
"$ADB" -s "$SER" exec-out screencap -p > "$OUT_DIR/05-postrun-telemetry.png"

echo "DONE! Inspect screenshots in $OUT_DIR"
