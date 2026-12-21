# codex go — 项目概览与模块目录导览（Project Overview & Directory Guide）

> 作者：**重阳（Chongyang）** · 正式版本：**`v0.3.8`（Build 1085，Android 公开源码基线至 Build 1043，原生 iOS/鸿蒙源码见 `ios/`、`harmonyos/`）** · 协议：**Apache License 2.0** · 平台：**Android 10–17（完整含虚拟屏）+ 原生 iOS（iOS 17+）与鸿蒙（2/3/4 & NEXT 5.0+），注：iOS 和鸿蒙版本暂不支持虚拟屏任务**

**codex go** 是面向 **Android 10–17** 的端侧自主 AI 手机智能体与后台独立虚拟屏操作平台，坚持**「用户至上 · 用户隐私至上」**与**「尊重世界各国法律法规」**，提供 1–4 块 1080p 独立虚拟屏并发办事、全品类手游实时 60FPS / 5 指 120Hz 接管共驾、AI 自动接打电话、实时伴随语音、端侧加密隐私保护与自有模型接入（BYOK）体验。

## 仓库目录导览

- `app/`：Android 客户端界面、交互层与后台独立虚拟屏驱动（含主屏不中断 1–4 屏虚拟手机、放大画中画精准触控、3D 活体星宠伴侣、AI 接打电话助手、端侧实时语音、12 套高对比度护眼主题与可一键关闭悬浮组件）
- `sol-core/`：核心任务规划、通用跨应用执行、全品类游戏大脑、多协议模型网关与零云端消耗本地效率工具模块
- `rust/sol-kernel/`：高性能端侧原生计算、60Hz 视觉伺服、实时画面防卡死管线、64-bit 高解析本地音频与端侧语音前处理引擎
- `ios/`：原生 iOS 客户端（SwiftUI · iOS 17+，HTTP/3 QUIC 0-RTT & MPTCP，预编译 ARM64 `.ipa` 直装，内置安装包/APK 局域网安装助手；暂不支持虚拟屏任务）
- `harmonyos/`：原生鸿蒙 NEXT 客户端（ArkTS Stage Model · API 12+，内置 APK/HAP 安装器唤起系统安装器或卓易通；暂不支持虚拟屏任务）
- `src/`：配套桌面命令行控制工具（`sol-cli`）与标准 `stdio` MCP Server（`sol-mcp`）
- `docs/`：多语言项目主页（26 国语言）、实机展示页、安全隐私合规说明与在线加密论文阅览室
- `paper/`：AES-256-GCM 加密归档的配套学术论文容器

## 底层技术原理与学术研究

源代码和实现文档适用 Apache-2.0。独立归档的研究论文继续适用其原有版权与访问条件。如您对底层技术原理、工程方法与学术评测感兴趣，欢迎前往加密论文阅览室查阅：
- **在线加密阅览室**：[https://solnext.app/paper.html](https://solnext.app/paper.html)
- **申请阅读密码**：请联系原作者 **重阳（Chongyang）**（`chongyangzhang92@gmail.com` 或 [GitHub Discussions](https://github.com/chongyangzhang92-hub/codex-go/discussions)）

## 许可协议与安全审计说明

© 2026 重阳（Chongyang）。codex go 公开源码（Android 至 Build 1043）采用 Apache License 2.0，可依据协议使用、修改、分发和商用。请保留适用的版权与 NOTICE 声明。第三方组件和配套论文适用各自许可。 [LICENSE](LICENSE) · [NOTICE](NOTICE)
