# Build the Android ARM64 release · 从源码构建 Android 正式版

[Download the Build 1130 source ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/v0.3.9-build.1130.zip) · [中文说明](#中文说明) · [Source archives and licenses](../codex-mobile/upstream/README.md)

The release tag `v0.3.9-build.1130` includes the Android build scripts and source. Extract the ZIP to a new directory. You can also use a checkout of the source tag. Neither method needs a GitHub account, Git LFS, local project configuration, a private server, or the publisher's signing credentials.

The default build works without a previous Android APK, a local desktop installation or personal plugin folders. It downloads third-party components, including a compiled desktop renderer. The original Electron renderer source is not part of this repository. Check the licenses below before using or distributing a build.

## Requirements

- A macOS or Linux x86-64 Android NDK host with a native development toolchain. The release build was exercised on Apple silicon. Allow room for the Android SDK, Gradle and Cargo caches, the upstream component cache and multiple GB of intermediate files. Gradle can use up to 8 GiB of heap.
- JDK 17 on PATH with `JAVA_HOME` set, Node.js 22.12+ (tested with Node 24), npm, Rust with Cargo and rustup, Bash, Git, curl, gzip, tar, Info-ZIP zip/unzip, bsdtar and either sha256sum or shasum. On Debian/Ubuntu, bsdtar is in `libarchive-tools`.
- Android command-line tools with `sdkmanager` on PATH. Set `ANDROID_HOME` to the installed SDK. Use the SDK manager to review the required SDK licenses. Gradle uses Build Tools 34 and the output checks use 36.

```bash
sdkmanager --sdk_root="$ANDROID_HOME" "platforms;android-36" "build-tools;34.0.0" "build-tools;36.0.0" "ndk;29.0.13846066"
rustup target add aarch64-linux-android x86_64-linux-android
```

The Rust builder prepares both targets even though the release APK contains only ARM64. Use the Gradle wrapper in the ZIP. Run the following command from its root.

```bash
bash scripts/build-public-android.sh
```

The script signs and verifies `app/build/outputs/apk/release/app-arm64-v8a-release.apk`. Check the final APK digest and signer printed after verification. Use `--test` to include the Android release and core unit tests or `--prepare-only` to validate inputs and rebuild the web layer without signing an APK. The helper does not install or publish anything.

## What goes into the APK

| Component | Source or input |
| --- | --- |
| Android app, core, Rust kernel, Termux launcher and mobile web adapters | Built locally from this tree. The APK embeds an app source bundle. |
| Fairy-Stockfish | The NDK compiles the unmodified [GPL source archive](../app/Fairy-Stockfish-4214d898896ce536a79c9d92494f7a5d22e99044.tgz) into a separate process. The APK includes this archive, build script and license. |
| Codex CLI, original web bridge and CC Switch | [Upstream source snapshots](../codex-mobile/upstream/) are regular Git files. Run `bash scripts/solnext-codex-source.sh --verify` offline. For a separate CLI build on an ARM64 Linux host see `bash scripts/solnext-codex-source.sh --help`. The standard APK build uses the verified prebuilt CLI. |
| Desktop UI | [Pinned OpenAI desktop archives](../scripts/fetch-android-desktop.mjs) from [macOS build 49173](https://persistent.oaistatic.com/codex-app-prod/ChatGPT-darwin-arm64-26.1218.102019.zip), version 26.1218.102019. The builder verifies and reads app.asar and webview.asar as data. It never installs the macOS app. |
| Skills and plugin catalog | [39 skills](https://github.com/openai/skills/tree/49f948faa9258a0c61caceaf225e179651397431/skills/.curated) and [62 local plugins plus 3 remote catalog references](https://github.com/openai/plugins/tree/d420d13051bffe4543ed39e30fa46b87148e47dd). The build verifies the selected files. It does not install or authorize remote plugins. |
| Terminal tools and Python | [Pinned upstream packages](../scripts/fetch-android-termux.mjs) supply 95 ARM64 libraries and the Python standard library. Files ending in .apk on Alpine mirrors are Alpine Linux packages. Python is repacked with deterministic USTAR metadata. |
| OCR and CLI | [Pinned public inputs](../scripts/fetch_android_components.sh) provide the ARM64 CLI, PP-OCRv6 detector and recognizer, and RapidOCR dictionary. |

Third-party licenses apply independently. Public availability does not grant general redistribution rights. For example, the [earnings-preview license](https://github.com/openai/plugins/blob/d420d13051bffe4543ed39e30fa46b87148e47dd/plugins/public-equity-investing/skills/earnings-preview/LICENSE.txt) limits use and distribution. This repository does not grant permission to redistribute OpenAI desktop assets or plugin packages. Keep downloaded inputs private.

## Offline builds and independent inputs

**Default build.** Unset `CODEX_GO_INPUT_APK` if you used an earlier build kit. This script rejects that override. Verified inputs are cached under `${XDG_CACHE_HOME:-$HOME/.cache}/codex-go/1122-upstream`. The builder uses HTTP ranges for the two desktop archives, with a verified full desktop ZIP as a fallback if byte ranges are unavailable. It checks compressed data and expanded archives. It never falls back to a Codex Go APK. Missing or corrupted inputs stop offline builds. If GitHub changes the compression of a source snapshot its digest check will fail. Use matching files with the manual workflow below instead of disabling verification. For an incomplete terminal cache, move the affected cache directory aside and rerun online.

**Repeat a build without internet.** Complete an online build with `--test` to populate the Gradle, Cargo, npm and runtime caches. Keep the same toolchain and caches when extracting another ZIP. Unset any explicit input APK and run the command below. A missing dependency stops the offline build. `--prepare-only` by itself does not populate Gradle or Cargo dependencies.

```bash
unset CODEX_GO_INPUT_APK
bash scripts/build-public-android.sh --offline --test
```

**Manual inputs.** Use `--components` for pre-provisioned files. The following example prepares them from the same upstream sources in a new private directory. Use your own matching inputs instead if you already have them.

```bash
inputs="$(mktemp -d "$HOME/codex-go-inputs.XXXXXXXX")"
bash scripts/fetch_android_components.sh "$inputs" --arm64-only
node scripts/fetch-android-termux.mjs "$inputs/termux"
node scripts/fetch-android-desktop.mjs "$inputs/cache" "$inputs/desktop"
export SOL_AGENT_RT_DIR="$inputs/runtime"
export SOL_OCR_DIR="$inputs/ocr"
export SOL_TERMUX_DIR="$inputs/termux"
export CODEX_DESKTOP_ASAR="$inputs/desktop/app.asar"
export CODEX_DESKTOP_WEBVIEW_ASAR="$inputs/desktop/webview.asar"
export CODEX_4096_SKILLS="$inputs/desktop/skills/skills/.curated"
export CODEX_4096_PLUGINS="$inputs/desktop/plugins"
bash scripts/build-public-android.sh --components --test
```

- The terminal directory must contain the 95 matching files under `jni/arm64-v8a/` and `assets/termux/python312_stdlib.tar` or its gzip version. The checker accepts only the [original tar digest](../scripts/android-1122-inputs.json) or the [canonical USTAR digest](../scripts/fetch-android-termux.mjs).
- Both modes build the same Android release target. `--components --offline --test` combines independent local inputs with preinstalled development dependencies. The APK checker requires the 226 release assets and native libraries and verifies the SHA-256 of all 100 pinned runtime files. No official signing credentials are needed.

## Signing and updates

By default the builder creates a local PKCS12 key and a password file in `${XDG_DATA_HOME:-$HOME/.local/share}/codex-go/android-release/`. Protect and back up the directory privately. Use the same key for subsequent builds. To provide your own key, export `SOL_KEYSTORE` (absolute path outside the tree), `SOL_KEYSTORE_PASSWORD`, `SOL_KEY_ALIAS` and, if different, `SOL_KEY_PASSWORD`. Keep credentials out of source files and the packaged `gradle.properties`. Start with a clean ZIP and avoid signing overrides in your user Gradle configuration.

The signed public release uses package `ai.sol.next`. A local key produces a different signer and APK digest. Use a separate test device or emulator. Android will reject an in-place replacement of the official app with this build or an official OTA over a differently signed local build. Keep your existing data and installation safe. Online services still require an eligible account or provider configuration.

## 中文说明

下载本页顶部的源码 ZIP 并解压。1130 正式版标签包含安卓源码和构建脚本。准备 JDK 17、Node 24、npm、Rust、Android SDK 和上面列出的命令行工具，设置 `JAVA_HOME` 和 `ANDROID_HOME`，按上面的 `sdkmanager`、`rustup` 命令安装对应组件。在解压后的根目录运行以下命令。

```bash
bash scripts/build-public-android.sh --test
```

首次构建需要联网。脚本直接从上游获取并校验运行组件，不需要旧版 Android APK、桌面端安装或个人插件目录。旧配置如有 `CODEX_GO_INPUT_APK`，先运行 `unset CODEX_GO_INPUT_APK`。脚本会构建并签名 ARM64 Release，产物位于 `app/build/outputs/apk/release/app-arm64-v8a-release.apk`。省略 `--test` 可跳过单元测试。

**开源范围**　仓库提供 Android、Rust、移动端适配层、构建与校验脚本以及 CLI、Web 桥接、CC Switch 和棋类引擎的源码快照。桌面界面仍使用 OpenAI 官方 49173 的编译资源，仓库不含原始渲染器工程。CLI 默认使用预编译版本。运行组件和插件各自适用上游许可，部分插件有[仅限内部使用的条款](https://github.com/openai/plugins/blob/d420d13051bffe4543ed39e30fa46b87148e47dd/plugins/public-equity-investing/skills/earnings-preview/LICENSE.txt)。请勿将下载的组件、个人配置或签名文件提交到仓库。对外分发前需自行确认授权。

**重复构建**　第一次在线运行 `--test` 后，保留 Gradle、Cargo、npm 和本机组件缓存。将源码解压到新目录，执行以下命令即可断网重编。离线缺少依赖时会停止。仅运行 `--prepare-only` 无法准备全部编译依赖。

```bash
unset CODEX_GO_INPUT_APK
bash scripts/build-public-android.sh --offline --test
```

**自备组件**　有预先准备好的组件时，可按[上方示例](#offline-builds-and-independent-inputs)传入绝对路径，并用 `--components` 构建。默认模式会自动准备同一套组件。缓存位于 `${XDG_CACHE_HOME:-$HOME/.cache}/codex-go/1122-upstream`。如终端缓存损坏，请移走其中的 `termux` 目录后重新联网构建。Alpine 镜像上的 .apk 文件是 Linux 软件包。

首次运行会在上面列出的本机私有目录生成独立证书和密码，请妥善备份。切勿把凭据写入项目里的 `gradle.properties`，该文件会随源码打入 APK。自签版与官方版包名相同、签名不同，无法互相覆盖升级。请使用独立测试设备或模拟器，保留原机应用和数据。
