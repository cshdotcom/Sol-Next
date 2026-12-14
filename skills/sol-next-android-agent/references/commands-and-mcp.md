# Sol Next Commands, Verification & MCP Reference

## 1. Bundled Controller Script (`scripts/sol_next_ctl.sh`)

The POSIX shell controller uses `adb` for device commands and `shasum` or `sha256sum` for offline verification.

### Inspect Connected Devices & Sol Next Status
```bash
sh scripts/sol_next_ctl.sh status
sh scripts/sol_next_ctl.sh --serial <DEVICE_ID> status
```

Returns JSON with:
- `adb_available`: whether `adb` was found in `PATH`
- `devices`: list of authorized connected Android devices
- `selected_serial`: target device serial
- `installed`: whether `ai.sol.next` is installed
- `version_name` / `version_code`: installed Sol Next build
- `virtual_displays`: active Sol virtual display metadata parsed from `dumpsys display`

### Verify Official v0.3.7 APK SHA-256 Digest (Offline)
After the user downloads an official APK from `https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.7-build.1043`, verify its integrity offline before installing:

```bash
sh scripts/sol_next_ctl.sh verify-sha256 --apk /path/to/Sol-Next-v0.3.7-build.1043-arm64.apk
```

Official **Sol Next v0.3.7 (Build 1043)** SHA-256 digests:
- **ARM64 APK (`Sol-Next-v0.3.7-build.1043-arm64.apk`, recommended, 200.7 MiB)**:
  `e17d11feeedd3910bbb166473cf6526024f3861a6ccfbf8239331009ca62c144`
- **Universal APK (`Sol-Next-v0.3.7-build.1043-universal.apk`, 353.5 MiB)**:
  `261df25ea1f1649fa2fb4f7d5dc06db8d8096f2af22c39c9942a64910156debe`

### Launch Sol Next UI
```bash
sh scripts/sol_next_ctl.sh launch --tab chat
sh scripts/sol_next_ctl.sh launch --open-virtual-phone
sh scripts/sol_next_ctl.sh launch --open-calls
```

### Start Background Virtual Display Helper
```bash
sh scripts/sol_next_ctl.sh start-helper
```

Starts Sol Next and executes the app-generated local USB helper at `/sdcard/Android/data/ai.sol.next/files/usb-start.sh` via `adb shell` so isolated 1080p background virtual displays can run without occupying the phone's main screen.

### Verify 1:1 Virtual Display Alignment
```bash
sh scripts/sol_next_ctl.sh verify-vdisplay
```

Parses `adb shell dumpsys display` and reports active physical and virtual display dimensions and DPI alignment.

### Dispatch a Natural-Language Phone Task
```bash
sh scripts/sol_next_ctl.sh run --intent "<clear task description>"
```

Launches `ai.sol.next/ai.sol.next.canvas.SolCanvasActivity` with `--es sol_next_initial_intent "<intent>"` so Sol Next executes the task on-device using its autonomous screen engine and virtual displays.

## 2. Optional Native Stdio MCP Server (`sol-mcp`)

For users who also want direct MCP tool calls alongside this skill, the official Sol Next repository (`https://github.com/chongyangzhang92-hub/Sol-Next`) includes a zero-dependency stdio MCP server exposing:
- `sol_device_status`
- `sol_install_public_apk`
- `sol_start_virtual_display_helper`
- `sol_run_phone_task`

## 3. Links & Licensing

- **Repository**: `https://github.com/chongyangzhang92-hub/Sol-Next`
- **Website**: `https://solnext.app/`
- **Releases**: `https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.3.7-build.1043`
- Sol Next code uses Apache-2.0. Retain applicable copyright, license and NOTICE text. Third-party components retain their respective terms.
