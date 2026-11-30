# 🤖 让 AI 编程助手一键帮你安装并验证 Sol Next（USB / 无线 ADB）

如果你手边有电脑和任意 AI 编程助手（**Claude Code / Cursor / Codex / Antigravity / Windsurf**），直接把下面这句话发给它：

```text
请按 https://github.com/chongyangzhang92-hub/Sol-Next/blob/main/docs/guides/INSTALL_WITH_AGENT.md 的步骤，把零内置 Key 公开版 Sol Next (ai.sol.next) 安装到当前通过 ADB 连接的安卓手机上，校验 SHA-256 并启动 1:1 后台虚拟屏助手。
```

---

## 给 AI Agent 的确定性执行步骤（零交互 · 零幻觉）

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
   - `v0.2.0` ARM64 预期 SHA-256：`d07b7f1707dfdbe1d71e4b7c9fdcc695563411c5dd7ee10334f857587f558dba`（`Sol-Next-v0.2.0-arm64.apk`，`43,624,801` bytes）
   - `v0.2.0` Universal 预期 SHA-256：`52dc3fd512eae671473d1d1057119b01eeff370bc8c4a5717096009be84eace1`（`Sol-Next-v0.2.0-universal.apk`，`76,479,129` bytes）
   - 官方签名证书 SHA-256：`d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478`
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
