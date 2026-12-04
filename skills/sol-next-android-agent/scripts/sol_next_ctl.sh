#!/usr/bin/env sh
# Sol Next Android Agent Controller (Zero-Dependency POSIX Shell Edition)
# Deterministic local ADB control over Android 10-17 devices running Sol Next (ai.sol.next).
set -eu

PACKAGE_ID="ai.sol.next"
MAIN_ACTIVITY="ai.sol.next/ai.sol.next.canvas.SolCanvasActivity"
ARM64_SHA="524b5abff4e3b6130c4a78aaf4e221c5ff39c0a15a346df05c9c9f27bd549f40"
UNIV_SHA="b401013a4018d9fa105f95c4b4c0ecd1e66ddb5c1a799ef9c88624d0fcc7c183"

SERIAL=""
if [ "${1:-}" = "--serial" ]; then
  SERIAL="${2:-}"
  shift 2
fi

CMD="${1:-status}"
shift 1 || true

adb_cmd() {
  if [ -n "$SERIAL" ]; then
    adb -s "$SERIAL" "$@"
  else
    adb "$@"
  fi
}

case "$CMD" in
  status)
    command -v adb >/dev/null 2>&1 || { echo '{"ok":false,"error":"adb not found in PATH"}'; exit 1; }
    DEV_COUNT=$(adb devices | awk 'NR>1 && $2=="device"{c++} END{print c+0}')
    if [ "$DEV_COUNT" -eq 0 ]; then
      echo '{"ok":false,"adb_available":true,"error":"No authorized Android device found"}'
      exit 1
    fi
    PKG_PATH=$(adb_cmd shell pm path "$PACKAGE_ID" 2>/dev/null | tr -d '\r' || true)
    INSTALLED="false"
    case "$PKG_PATH" in *package:*) INSTALLED="true" ;; esac
    VD_COUNT=$(adb_cmd shell dumpsys display 2>/dev/null | grep -iE 'DisplayDeviceInfo\{"[^"]*(sol|virtual)' | wc -l | tr -d ' ')
    printf '{"ok":true,"adb_available":true,"package":"%s","installed":%s,"virtual_display_count":%s}\n' "$PACKAGE_ID" "$INSTALLED" "${VD_COUNT:-0}"
    ;;
  verify-sha256)
    APK_PATH=""
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --apk) APK_PATH="${2:-}"; shift 2 ;;
        *) APK_PATH="$1"; shift 1 ;;
      esac
    done
    [ -f "$APK_PATH" ] || { echo '{"ok":false,"error":"APK file not found"}'; exit 1; }
    ACTUAL=$( (shasum -a 256 "$APK_PATH" 2>/dev/null || sha256sum "$APK_PATH") | awk '{print $1}' )
    if [ "$ACTUAL" = "$ARM64_SHA" ] || [ "$ACTUAL" = "$UNIV_SHA" ]; then
      printf '{"ok":true,"sha256":"%s","verified":true}\n' "$ACTUAL"
    else
      printf '{"ok":false,"sha256":"%s","verified":false,"error":"SHA-256 mismatch"}\n' "$ACTUAL"
      exit 1
    fi
    ;;
  verify-vdisplay)
    OUT=$(adb_cmd shell dumpsys display 2>/dev/null | grep 'DisplayDeviceInfo{' || true)
    VD_COUNT=$(printf '%s\n' "$OUT" | grep -iE 'sol|virtual' | wc -l | tr -d ' ')
    printf '{"ok":true,"virtual_display_count":%s}\n' "${VD_COUNT:-0}"
    ;;
  start-helper)
    adb_cmd shell am start -n "$MAIN_ACTIVITY" >/dev/null 2>&1 || true
    adb_cmd shell sh "/sdcard/Android/data/${PACKAGE_ID}/files/usb-start.sh"
    echo '{"ok":true,"helper_started":true}'
    ;;
  launch)
    adb_cmd shell am start -n "$MAIN_ACTIVITY"
    echo '{"ok":true,"launched":true}'
    ;;
  run)
    INTENT=""
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --intent) INTENT="${2:-}"; shift 2 ;;
        *) INTENT="$1"; shift 1 ;;
      esac
    done
    [ -n "$INTENT" ] || { echo '{"ok":false,"error":"intent must not be empty"}'; exit 1; }
    adb_cmd shell am start -n "$MAIN_ACTIVITY" --es sol_next_initial_intent "$INTENT"
    echo '{"ok":true,"dispatched":true}'
    ;;
  *)
    echo "Usage: sol_next_ctl.sh [--serial ID] {status|verify-sha256 --apk FILE|verify-vdisplay|start-helper|launch|run --intent TEXT}" >&2
    exit 2
    ;;
esac
