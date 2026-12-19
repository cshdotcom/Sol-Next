# codex go Commands, Verification & MCP Reference

## 1. Bundled Controller Script (`scripts/sol_next_ctl.sh`)

The POSIX shell controller uses `adb` for device commands and `shasum` or `sha256sum` for offline verification.

### Inspect Connected Devices & codex go Status
```bash
sh scripts/sol_next_ctl.sh status
sh scripts/sol_next_ctl.sh --serial <DEVICE_ID> status
```

Returns JSON with:
- `adb_available`: whether `adb` was found in `PATH`
- `devices`: list of authorized connected Android devices
- `selected_serial`: target device serial
- `installed`: whether `ai.sol.next` is installed
- `version_name` / `version_code`: installed codex go build
- `virtual_displays`: active Sol virtual display metadata parsed from `dumpsys display`

### Verify Official v0.3.8 APK SHA-256 Digest (Offline)
Use the [resumable ARM64 installer](https://dl.solnext.app/fast/) or the [GitHub release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1081). In-app updates deliver ARM64. The [universal installer](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) is available for manual installation. Verify each APK before installing it.

```bash
sh scripts/sol_next_ctl.sh verify-sha256 --apk /path/to/Sol-Next-v0.3.8-build.1081-arm64.apk
```

Official **codex go v0.3.8** SHA-256 digests:
- **ARM64 APK (`Sol-Next-v0.3.8-build.1081-arm64.apk`, recommended, 565.2 MiB)**:
  `3bc3c44ac05b8e278fa3d0cad5678eeb4b69fb9bdbb8308d60a076b7c64fa096`
- **Universal APK (legacy Build 1059, manual only, `Sol-Next-v0.3.8-build.1059-universal.apk`, 779.7 MiB)**:
  `7509a4567662a25f058bf5f80a72295fbb98cb792aa29a550bf79e202ffbd773`

### Launch codex go UI
```bash
sh scripts/sol_next_ctl.sh launch --tab chat
sh scripts/sol_next_ctl.sh launch --open-virtual-phone
sh scripts/sol_next_ctl.sh launch --open-calls
```

### Start Background Virtual Display Helper
```bash
sh scripts/sol_next_ctl.sh start-helper
```

Starts codex go and executes the app-generated local USB helper at `/sdcard/Android/data/ai.sol.next/files/usb-start.sh` via `adb shell` so isolated 1080p background virtual displays can run without occupying the phone's main screen.

### Verify 1:1 Virtual Display Alignment
```bash
sh scripts/sol_next_ctl.sh verify-vdisplay
```

Parses `adb shell dumpsys display` and reports active physical and virtual display dimensions and DPI alignment.

### Dispatch a Natural-Language Phone Task
```bash
sh scripts/sol_next_ctl.sh run --intent "<clear task description>"
```

Launches `ai.sol.next/ai.sol.next.canvas.SolCanvasActivity` with `--es sol_next_initial_intent "<intent>"` so codex go executes the task on-device using its autonomous screen engine and virtual displays.

## 2. Optional Native Stdio MCP Server (`sol-mcp`)

For users who also want direct MCP tool calls alongside this skill, the official codex go repository (`https://github.com/chongyangzhang92-hub/codex-go`) includes a zero-dependency stdio MCP server exposing:
- `sol_device_status`
- `sol_install_public_apk`
- `sol_start_virtual_display_helper`
- `sol_run_phone_task`

## 3. Links & Licensing

- **Repository**: `https://github.com/chongyangzhang92-hub/codex-go`
- **Website**: `https://solnext.app/`
- **Releases**: `https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1081`
- codex go code uses Apache-2.0. Retain applicable copyright, license and NOTICE text. Third-party components retain their respective terms.
