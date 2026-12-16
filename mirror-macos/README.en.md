# Mac mirroring for codex go · 0.3.6

[简体中文](README.md) · English · [Android guide](../docs/guides/v036-en.md) · [Repository home](../README.md)

Use your Mac keyboard and mouse on an Android phone’s main display. Watch codex go virtual displays in separate windows. For example, start a two-screen shopping comparison on your phone, watch both stores on the Mac, then take over one task to check a product detail. You can record a specific screen or save two main-screen snapshots side by side.

| Goal | Where to go | What you need |
| --- | --- | --- |
| Control the phone | Select the device → 打开镜像 (Open mirror) | An Android device authorized for debugging. Basic mirroring works independently of the Android app. |
| Watch several virtual displays | 虚拟屏 (Virtual displays) → 并排观察 (Watch side by side) | A codex go task with active virtual displays |
| Take over one task | 在手机上打开 (Open on phone) → 多屏工作台 (Multi-screen workspace) | The physical phone or its controllable main-screen mirror |
| Compare before and after | 主屏预览 (Main screen preview) → 标记这帧以便核对 (Mark frame) → 与现在核对 (Compare now) | Two snapshots of the main display |

**Versions.** The Mac companion is version 0.3.6 Build 1032 for Apple silicon and macOS 14 or later. Its six shortcuts target [codex go for Android 0.3.7 Build 1043](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.7-build.1043). Install each separately. The Mac interface is primarily in Chinese. This guide pairs the actual labels with English translations. The Mac release is provided as source with a local build script. No Apple-notarized installer is provided.

## 1. Build and open the Mac app

Use an [Xcode installation with Swift 6](https://www.swift.org/install/macos/) compatible with your Mac, or the corresponding [Apple Command Line Tools](https://developer.apple.com/documentation/xcode/installing-the-command-line-tools). If neither is installed, run `xcode-select --install` and finish the installer first. Check your environment in Terminal.

```sh
uname -m
sw_vers -productVersion
xcode-select -p
xcrun --sdk macosx --show-sdk-path
swift --version
git --version
```

Look for `arm64`, macOS 14 or newer, a valid macOS SDK path and Swift 6.x. If Xcode is installed but Swift still reports 5.x, select an Xcode installation with Swift 6 under Xcode → Settings → Locations → Command Line Tools, then check again.

Start in the folder where you want to keep the repository. **Already at the codex-go repository root?** Start at line three. Finish any recordings before rebuilding. Except in packaging mode, the script attempts to close a previous development instance launched from this checkout.

```sh
git clone https://github.com/chongyangzhang92-hub/codex-go.git
cd codex-go
cd mirror-macos
swift test
./script/build_and_run.sh --verify
```

The first build requires Internet access. The script downloads the [official scrcpy 5.1 macOS ARM64 archive](https://github.com/Genymobile/scrcpy/releases/tag/v5.1), verifies its SHA-256 and bundles `adb`, `scrcpy` and the device server. **You do not need to install adb or scrcpy separately.** Use the packaged app. Running the Swift executable alone skips the bundled engine.

- `--verify` builds, packages, applies an ad hoc signature, checks the signature, launches the app and checks for a running process. Look for **Sol Next · 设备工作台** (Device console). The launch check does not test a phone connection.
- To reopen the app from the repository root, run `open "mirror-macos/dist/Sol Next Mirror.app"`.
- To package without launching, run `./script/build_and_run.sh --package` inside `mirror-macos`. The ZIP is at `mirror-macos/dist/Sol-Next-Mirror-v0.3.6-macOS-arm64.zip` relative to the repository root. The build uses local ad hoc signing. A different Mac may restrict the app because it lacks [Apple notarization](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution). Build from trusted source on the target Mac.

## 2. Connect a phone

Only authorize devices you own or have permission to debug. To reveal Developer options on most phones, tap Build number seven times under About phone. See [Android’s developer options guide](https://developer.android.com/studio/debug/dev-options) for manufacturer-specific paths.

### USB cable

1. Enable **USB debugging** in Developer options. Unlock the phone and connect it to your Mac with a data-capable USB cable. Verify the debugging request is from this Mac before approving it on the phone.
2. Click the sidebar refresh icon or press **⌘R**. Select the USB device and check the full identifier at the top. If you see 等待设备授权 (Waiting for authorization), look for the prompt on the phone.

### Wireless debugging in two steps

For [wireless debugging on Android phones](https://developer.android.com/tools/adb), use Android 11 or later and connect the Mac and phone to the same trusted Wi-Fi network. Enable **Wireless debugging** in Developer options. Click 无线连接 (Wireless connection) at the bottom left of the Mac window. This version accepts only `IPv4:port` addresses.

| Step | On the phone | On the Mac |
| --- | --- | --- |
| 1. Pair once | Tap **Pair device with pairing code** and keep the dialog open. | In 首次配对 (First pairing), enter the IP address and **pairing port** shown in that dialog. Enter the six-digit code separately and click 配对 (Pair). |
| 2. Connect | Return to the **main Wireless debugging page**. Read its IP address and port. | In 已配对设备 (Paired device), enter the IP address and **connection port** from the main page. Click 连接 (Connect). Select the Wi-Fi entry and verify the device ID. |

The two ports can differ. If already paired, start at step 2. Check the current port after a network change or after turning wireless debugging back on. The app passes the code to the local tool through standard input and keeps it out of command-line arguments and app settings.

## 3. Control the main screen and watch other displays

**First connection check.** Click 打开镜像 (Open mirror). Open Settings on the phone and check that the live Mac window follows. Right-click inside that window and check that the phone goes back. This tests video and input without signing in or starting a task.

- **Main screen.** Click 打开镜像 (Open mirror) to open the live window. Click, drag or type there. Right-click goes back and middle-click goes home. The console also offers 返回 (Back), 主页 (Home) and 最近 (Recents). To observe only, enable 只看主屏，停用控制 (View only) under 偏好 (Preferences) before opening the mirror. The console’s 主屏预览 (Main screen preview) shows snapshots.
- **Phone shortcuts.** 在手机上打开 (Open on phone) offers 任务进度 (Task progress), 多屏工作台 (Multi-screen workspace), 成果与版本 (Results and versions), 等待跟进 (Pending follow-ups), 任务规划 (Task planning) and 消息值守 (Message monitoring). Each requests a page in the release Android app on the selected phone. Check the page and handle sign-in, initial permissions and confirmations yourself.
- **Virtual displays.** Start a virtual-screen task in codex go on the phone. Under 虚拟屏 (Virtual displays), click 刷新 (Refresh). Click 观察 (Watch) next to one display, or 并排观察 (Watch side by side) when several are available. These windows are view-only with audio and automatic clipboard sync disabled.
- **Take over and hand back.** Use the physical phone or its controllable main-screen mirror. Open 多屏工作台 (Multi-screen workspace), check the task and screen contents, then select 接管 or 人工接管 (Take over). When finished, click 交回 or 交回 Sol (Hand back). Mac window numbers are Android display IDs. Check the actual task before taking control.

Selecting another device clears the console’s preview and marked frame. Existing live windows stay attached to their original devices. Reopen the console from the Sol Next menu bar icon using 设备工作台 (Device console).

## 4. Compare two frames or record a screen

1. In 主屏预览, click 查看当前画面 (Capture current screen). If a preview is already shown, use the top-right 刷新预览 (Refresh preview) icon. Check its timestamp and click 标记这帧以便核对 (Mark frame).
2. Perform the action, such as opening a saved result. Wait until the details appear, then click 与现在核对 (Compare now). The 画面核对 (Frame comparison) window shows 标记时 (Marked) and 当前预览 (Current preview) with timestamps. Click 刷新当前画面 (Refresh current frame) if needed. Verify the result in the original app before repeating an action.
3. Click 导出这两帧… (Export both frames) to save a **single PNG containing both complete main-screen captures**. Click 完成 (Done), then × 清除标记 (Clear mark) to start over. The preview and marked frame stay in memory unless exported.

For video, check available storage first. If the target screen is already mirrored, stop that window. Click 镜像并录制 (Mirror and record) for the main screen or 录制 (Record) beside a virtual display. Choose an MP4 destination on the Mac. After stopping, wait for the completion message and verify playback before quitting or unplugging.

## 5. Preferences, privacy and ending a session

- 画质 (Quality) is saved per device and applies the next time you open a mirror. 节能 (Economy) caps the long edge at 896 px and frame rate at 30 fps, 均衡 (Balanced) at 1440 px and 45 fps, and 细节 (Detail) at 2160 px and 60 fps. Network conditions, encoder capacity and temperature affect actual performance.
- Device discovery runs roughly every three seconds in the foreground and six in the background. 定时预览 (Periodic preview) starts off. It refreshes only with an open main mirror and the console in the foreground.
- 偏好 (Preferences) also offers screen-off mirroring, hardware keyboard emulation (UHID), audio and always-on-top windows. Clipboard synchronization is off by default, limited to one device at a time and disabled on reconnection. When enabled, use the system copy and paste shortcuts. Check the focused field before pasting.
- Automatic opening is configurable per device. The first automatic launch is view-only. Reconnection never resumes recording, and repeated interruptions stop automatic retries. Video travels over the debugging connection between the phone and Mac. Inspect screenshots and recordings for private information before sharing.
- Click 结束镜像 (End mirror) for the main screen, 停止 (Stop) for a virtual display or 全停 (Stop all) in the sidebar. The menu item 停止全部镜像 also stops all windows. Choose 退出 Sol Next 镜像 (Quit) in the menu bar to exit. **Closing a mirror leaves the phone task running.** Stop the task separately on Android if needed. When finished, turn off debugging, revoke USB debugging authorizations or forget this Mac in the phone’s wireless debugging settings.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Missing or unauthorized phone | Unlock it, check the data cable, approve the debugging prompt, reconnect and press ⌘R. |
| Paired but disconnected | Read the connection port again on the main Wireless debugging page. Guest networks can isolate clients. Try a trusted network or USB. |
| Cannot control or type | Use the live main window. Turn off view-only mode, disable UHID if needed, and reopen the mirror. |
| No virtual displays or only some windows open | Confirm the task is active on the phone. Let the first window initialize, refresh, switch to Economy and open one display at a time. |
| Black preview | Unlock the device and try an ordinary page. Android may block capture of protected content. |
| Missing engine or failed checksum | Run the packaging script inside `mirror-macos`. If the archive checksum differs, verify the source and download it again. Keep verification enabled. |

For development, set `SOL_MIRROR_ONLY` to a comma-separated list of test device identifiers to restrict the device list at launch. See the [source](Sources/), [tests](Tests/MirrorCoreTests/) and [third-party notices](Resources/NOTICE.txt). Tests cover device selection, display parsing, read-only isolation, address validation and startup sequencing. Four windows were observed on an isolated Android emulator. Wireless pairing, keyboard behavior and sustained frame rates across physical devices still need device-specific verification.
