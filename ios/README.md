# Codex Go for iOS (SwiftUI · iOS 17+)

Native iOS edition of **Codex Go** (`ai.sol.next.ios`) built with SwiftUI, featuring ultra-low-latency multi-protocol inference, HTTP/3 QUIC 0-RTT + MPTCP mobile networking, local sandboxed coding workspace, and a built-in package/APK verifier + zero-cable LAN installer.

> **平台与功能边界说明**：**`iOS 和鸿蒙版本暂不支持虚拟屏任务`**（`iOS and HarmonyOS versions do not support virtual-screen tasks yet`）。本版本已彻底移除虚拟屏手机自动化模块；当发起虚拟屏任务时，应用会明确提示 `iOS 和鸿蒙版本暂不支持虚拟屏任务`。如需后台虚拟屏自动化，请使用 Android 版本。

---

## 下载哪个文件？ / Which File to Download?

- **iPhone / iPad（iOS 17+，推荐直接下载预编译 `.ipa`）**：
  - 文件名：**`CodexGo-v0.3.8-build.1085-iOS.ipa`**（ARM64，`338,699` 字节）
  - 官网高速直连：https://dl.solnext.app/v0.3.8/CodexGo-v0.3.8-build.1085-iOS.ipa
  - GitHub Release：https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1093/CodexGo-v0.3.8-build.1085-iOS.ipa
  - SHA-256：`15e8ee81ef056d008135285f2622a1f8742f277cb75866ab43d300c02f190d38`
- **开发者源码编译**：直接克隆仓库并使用本目录 [`ios/`](./)。

---

## 怎么安装？ / How to Install

### 方式一：侧载 `.ipa` 直装（无需 Mac，推荐普通用户）
1. 下载上方 **`CodexGo-v0.3.8-build.1085-iOS.ipa`**。
2. 任选一种常见 iOS 侧载工具导入并安装：
   - **AltStore / SideStore**（SideStore 支持手机本地免电脑自动续签，推荐）
   - **Sideloadly**（Windows / macOS 连接数据线一键导入 `.ipa`）
   - **TrollStore**（支持永久签名安装的设备免 7 天续签）
   - **企业签名 / 个人开发者证书 / 爱思助手签名工具**
3. **首次打开前信任证书**：打开 iPhone「**设置 → 通用 → VPN 与设备管理**」→ 点击你的签名证书 → 点击「**信任**」。
   - *说明*：免费 Apple ID 个人签名有效期 7 天（SideStore 可自动续签）；个人/企业开发者证书有效期 1 年。

### 方式二：Xcode 源码编译安装（开发者）
1. 克隆仓库并进入 `ios/` 目录：
   ```bash
   git clone https://github.com/chongyangzhang92-hub/codex-go.git
   cd codex-go/ios
   ```
2. 用 **Xcode 16+** 打开 `ios/CodexGo.xcodeproj`，选中 CodexGo 应用目标，在 **Signing & Capabilities** 选择你的 Apple Developer Team，连接 iPhone/iPad 点击 **Run** 即可真机安装。

---

## 内置安装包 / APK 局域网安装器说明

- iOS 版内置 `.apk` / `.hap` / `.ipa` 完整性校验（ZIP 魔数 + SHA-256）以及**免数据线局域网 Wi-Fi 一键 HTTP 安装服务**。
- **系统限制透明说明**：Apple iOS 内核无法在 iPhone 本机直接运行 Android `.apk` 二进制程序；iPhone 本机请通过上述 `.ipa` 安装，同时你可以在 iOS App 内选中本地 `.apk` / `.hap` 文件一键开启局域网链接，让同 Wi-Fi 下的 Android / 鸿蒙设备直接扫码或点击安装。

---

## 核心特性 / Core Highlights

- **全 4 协议满血低延迟引擎**：
  - **OpenAI Responses API** (`/v1/responses`) & **OpenAI Chat Completions** (`/v1/chat/completions`, `stream_options`, DeepSeek `64K` 输出 + `reasoning_content` 续传, `prompt_cache_key`)
  - **Anthropic Messages API** (`/v1/messages`, Extended Thinking + 签名 thinking 续传, **3 断点 Prompt Caching**, 并行工具合并, 最高 `64K` 输出)
  - **Google Gemini Native API** (`:streamGenerateContent?alt=sse`, Gemini 2.5 `thinkingBudget` & Gemini 3 `thinkingLevel`, `thoughtSignature` 续传, `65K` 输出)
  - **自动协议识别**：已知 Chat-Only 官方端点零探测直连 + 5 分钟按路由能力缓存
- **iOS 极限移动端网络栈**：
  - `URLSession` 开启 `assumesHTTP3Capable = true`（HTTP/3 QUIC 0-RTT）、Apple MPTCP（`multipathServiceType = .interactive`）、`networkServiceType = .responsiveData`（Wi-Fi WMM 优先）、TLS 1.3
  - `NWPathMonitor` 监听 Wi-Fi ↔ 5G ↔ VPN 切换并自动后台无凭据预热连接

## Build & Test

```bash
swift test
```
