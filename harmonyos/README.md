# Codex Go for HarmonyOS / 鸿蒙版 (ArkTS · Stage Model API 12+)

Native HarmonyOS NEXT edition of **Codex Go** (`ai.sol.next.harmony`) built with ArkTS Stage Model, featuring ultra-low-latency multi-protocol inference, HarmonyOS `@ohos.net.connection` + HTTP/2 streaming, local sandboxed workspace, and a built-in APK/HAP validator + one-tap system installer / EasyAbroad (卓易通) handoff.

> **平台与功能边界说明**：**`iOS 和鸿蒙版本暂不支持虚拟屏任务`**（`iOS and HarmonyOS versions do not support virtual-screen tasks yet`）。本版本已彻底移除虚拟屏手机自动化模块；当发起虚拟屏任务时，应用会明确提示 `iOS 和鸿蒙版本暂不支持虚拟屏任务`。如需后台虚拟屏自动化，请使用 Android 版本。

---

## 先确认你的鸿蒙系统版本，再看下载哪个 & 怎么安装

### 情况一：鸿蒙 2.x / 3.x / 4.x（HarmonyOS 2 / 3 / 4）
- **下载哪个文件**：直接下载官方 Android ARM64 安装包（573.6 MiB）**`Sol-Next-v0.3.8-build.1104-arm64.apk`**
  - 高速下载页（推荐）：https://dl.solnext.app/fast/
  - 官网直连：https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1104-arm64.apk
  - GitHub Release：https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1104/Sol-Next-v0.3.8-build.1104-arm64.apk
- **怎么安装**：
  1. 下载完成后直接点击 `.apk` 文件按系统提示安装即可。
  2. 如果弹出纯净模式提示，前往「**设置 → 系统和更新 → 纯净模式**」关闭增强防护或允许外部来源安装。
  3. *提醒*：鸿蒙设备暂不支持虚拟屏任务。

### 情况二：纯血鸿蒙 / 鸿蒙 NEXT（HarmonyOS NEXT 5.0+ · API 12+）
纯血鸿蒙系统不再直接运行未封装的 `.apk`，提供两种安装方式：

#### 方式 A：安装纯原生鸿蒙 `.hap`（推荐开发者 / 追求原汁原味体验）
1. 克隆仓库并获取本目录 [`harmonyos/`](./)：
   ```bash
   git clone https://github.com/chongyangzhang92-hub/codex-go.git
   ```
2. 下载并打开华为官方 **DevEco Studio 5.0+**，选择 **Open** 打开 `codex-go/harmonyos/` 目录。
3. 使用数据线连接鸿蒙 NEXT 手机（打开开发者选项与 USB 调试），进入 **File → Project Structure → Signing Configs**，勾选 **Automatically generate signature（自动签名）** 登录华为账号完成签名。
4. 点击顶部绿色 **Run** 按钮（或 **Build → Build Hap(s)**），即可一键编译并安装原生 `.hap` 到手机。
   - *说明*：由于纯血鸿蒙 `.hap` 安装包必须绑定华为开发者证书签名才允许在真机安装，目前仓库完整开源 ArkTS 工程以便本地一键签名安装。

#### 方式 B：免电脑通过华为「卓易通 / EasyAbroad」安装（推荐普通用户）
1. 打开手机上的 **华为应用市场**，搜索并安装官方兼容工具 **「卓易通」**（海外机型为 EasyAbroad）。
2. 下载 **`Sol-Next-v0.3.8-build.1104-arm64.apk`**（[高速下载](https://dl.solnext.app/fast/) · [官网直连](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1104-arm64.apk)）。
3. 在手机「文件管理」中找到下载好的 `.apk`，点击选择用 **「卓易通」** 打开即可完成安装。
4. 原生版仅检查本地 APK / HAP 文件的扩展名和 ZIP 文件头，随后通过系统 `ohos.want.action.viewData` 请求打开。请在安装前自行核对来源、签名和完整性。实际安装能力取决于设备和现有兼容应用。

---

## 核心特性 / Core Highlights

- **全 4 协议满血低延迟引擎**：
  - OpenAI Responses API、OpenAI Chat Completions（`stream_options`、DeepSeek `64K` + `reasoning_content` 续传）、Anthropic Messages（Extended Thinking + 签名思考续传 + 3 断点 Prompt Caching + `64K` 输出）、Google Gemini Native（`thinkingConfig` + `thoughtSignature` + `65K` 输出）及零探测自动协议识别。
- **鸿蒙极速网络栈**：
  - `@ohos.net.connection` 实时监听 Wi-Fi ↔ 5G ↔ VPN 切网并防抖预热 TLS，`@ohos.net.http` 零缓冲 `requestInStream` SSE 实时输出。

本地工作区支持列目录、读取和写入 UTF-8 文本。聊天页仅向模型提供已接入的文件工具，未启用网页抓取。

## Run Core Unit Tests

```bash
bun test
```
