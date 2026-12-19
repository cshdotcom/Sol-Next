# 🤖 让 AI 编程助手一键帮你安装并验证 codex go（USB / 无线 ADB）

如果你手边有电脑和任意 AI 编程助手（**Claude Code / Cursor / Antigravity / Windsurf**），直接把下面这句话发给它：

```text
请按 https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/guides/INSTALL_WITH_AGENT.md 的步骤，把 codex go v0.3.8（ARM64 Build 1081，x86_64 仅提供旧版 Universal 1059，ai.sol.next）安装到当前通过 ADB 连接的安卓手机上。安装前校验 SHA-256，安装后核对版本号。等我登录并确认权限后再启动后台虚拟屏助手。
```

---

## 安装前检查与验证步骤

手机可直接使用 [ARM64 高速下载](https://dl.solnext.app/fast/)。以下 ADB 步骤使用本仓库 main 分支的桌面 CLI 安装官方 APK。公开的 Android 源码对应 Build 1043，无法直接编译出 Build 1081。

1. **编译零依赖 Rust 2024 CLI 并检查设备状态**
   ```bash
   cargo build --release --bins
   ./target/release/sol-cli --version
   ./target/release/sol-cli status --json
   ```
   - 确认 CLI 输出为 `sol-cli v0.3.8-build.1081`。若版本不符，请先更新工具再安装。
   - 确认输出中 `devices` 至少有一台 `state == "device"`。若有多台设备，在后续命令加上 `--serial <serial>`。

2. **下载官方 APK，校验 SHA-256 并安装**

   多数手机选择 ARM64。x86_64 设备请将下方命令的 `--abi arm64` 改为 `--abi universal`。Universal 为旧版 Build 1059，仅支持手动更新。已有正式版请直接覆盖安装，避免降级。
   ```bash
   ./target/release/sol-cli install --abi arm64 --mirror china --verify-sha256 --json
   ./target/release/sol-cli status --json
   ```
   - [ARM64 · 565.2 MiB](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1081-arm64.apk)，文件 `Sol-Next-v0.3.8-build.1081-arm64.apk`，582,390,554 字节，SHA-256 为 `3bc3c44ac05b8e278fa3d0cad5678eeb4b69fb9bdbb8308d60a076b7c64fa096`。
   - [Universal · 旧版 1059 · 779.7 MiB](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk)，文件 `Sol-Next-v0.3.8-build.1059-universal.apk`，817,590,278 字节，SHA-256 为 `7509a4567662a25f058bf5f80a72295fbb98cb792aa29a550bf79e202ffbd773`。
   - Android 13 及以上签名证书的 SHA-256 为 `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`。
   - Android 10 至 12L 签名证书的 SHA-256 为 `d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478`。
   - 检查安装结果中的 `sha256Verified` 为 `true`。再确认设备状态中的 `packageId` 为 `ai.sol.next`、`versionName` 为 `0.3.8`、`versionCode` 为 `1081`（旧版 Universal 为 1059）。

3. **启动应用，按引导完成登录和权限配置**
   ```bash
   ./target/release/sol-cli launch --json
   ```
   - 请用户在手机上注册或登录，按需确认权限，并在侧边栏的 CC Switch 中配置模型。

4. **如需虚拟屏，启动后台助手**
   ```bash
   ./target/release/sol-cli start-helper --json
   ```

5. **（可选）验证 1:1 虚拟屏参数与发送测试任务**
   ```bash
   ./target/release/sol-cli run --intent "查看当前手机电量与网络状态" --json
   ./target/release/sol-cli verify-vdisplay --json
   ```
