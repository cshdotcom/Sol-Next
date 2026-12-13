# 🤖 让 AI 编程助手一键帮你安装并验证 Sol Next（USB / 无线 ADB）

如果你手边有电脑和任意 AI 编程助手（**Claude Code / Cursor / Antigravity / Windsurf**），直接把下面这句话发给它：

```text
请按 https://github.com/chongyangzhang92-hub/Sol-Next/blob/main/docs/guides/INSTALL_WITH_AGENT.md 的步骤，把零内置 Key 公开版 Sol Next (ai.sol.next) 安装到当前通过 ADB 连接的安卓手机上，校验 SHA-256 并启动 1:1 后台虚拟屏助手。
```

---

## 安装前检查与验证步骤

1. **编译零依赖 Rust 2024 CLI 并检查设备状态**
   ```bash
   cargo build --release --bins
   ./target/release/sol-cli status --json
   ```
   - 确认输出中 `devices` 至少有一台 `state == "device"`。若有多台设备，在后续命令加上 `--serial <serial>`。

2. **下载官方公开版 APK、校验 SHA-256、安装并授予运行时权限**
   ```bash
   ./target/release/sol-cli install --verify-sha256 --grant-permissions --json
   ```
   - `v0.3.7` ARM64 SHA-256 为 `69321b38d476e757079a5bbb5cc3643664902ae83f444e249c144979831e4703`，文件 `Sol-Next-v0.3.7-build.1038-arm64.apk`，`210,558,618` bytes。
   - `v0.3.7` Universal SHA-256 为 `1a4832e1e8bbb3c6fe08c60b6430539623834a6aa98bdbcd9aa9d65e63d7aae3`，文件 `Sol-Next-v0.3.7-build.1038-universal.apk`，`370,827,697` bytes。
   - Android 13 及以上签名证书的 SHA-256 为 `0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4`。
   - Android 10 至 12L 签名证书的 SHA-256 为 `d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478`。
   - 安装包名：`ai.sol.next`（公开版不含任何内置 API 密钥、零广告、零追踪）

3. **启动 `uid=2000` 1:1 后台虚拟屏助手**
   ```bash
   ./target/release/sol-cli start-helper --json
   ```

4. **打开 BYOK 配置页，提示用户填入自有模型 API Key**
   ```bash
   ./target/release/sol-cli launch --tab control --json
   ```
   - 请用户直接在手机上「模型 API 配置（BYOK）」卡片中选择预设（DeepSeek / OpenAI / OpenRouter / 硅基流动 / 通义千问）并填入自己的 API Key，点击「保存并测速」。

5. **（可选）验证 1:1 虚拟屏参数与发送测试任务**
   ```bash
   ./target/release/sol-cli run --intent "查看当前手机电量与网络状态" --json
   ./target/release/sol-cli verify-vdisplay --json
   ```
