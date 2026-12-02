# Sol Next — 项目概览与模块目录导览（Project Overview & Directory Guide）

> 作者：**重阳（Chongyang）** · 正式版本：**`v0.3.0`（Build 1005）** · 协议：**Sol Next Source-Available License v1.0**（个人学习体验免费；任何二次开发、修改再分发或商业使用须事先取得原作者书面同意）· 平台：**仅支持 Android 10–17（API 29–37），当前不支持鸿蒙系统（HarmonyOS）与 iOS**

**Sol Next** 是面向 **Android 10–17** 的端侧自主 AI 手机智能体与后台独立虚拟屏操作平台，坚持**「用户至上 · 用户隐私至上」**与**「尊重世界各国法律法规」**，提供 1–4 块 1080p 独立虚拟屏并发办事、全品类手游实时 60FPS / 5 指 120Hz 接管共驾、AI 自动接打电话、实时伴随语音、端侧加密隐私保护与自有模型接入（BYOK）体验。

## 仓库目录导览

- `app/`：Android 客户端界面、交互层与后台独立虚拟屏驱动（含主屏不中断 1–4 屏虚拟手机、放大画中画精准触控、3D 活体星宠伴侣、AI 接打电话助手、端侧实时语音、12 套高对比度护眼主题与可一键关闭悬浮组件）
- `sol-core/`：核心任务规划、通用跨应用执行、全品类游戏大脑、多协议模型网关与零云端消耗本地效率工具模块
- `rust/sol-kernel/`：高性能端侧原生计算、60Hz 视觉伺服、实时画面防卡死管线、64-bit 高解析本地音频与端侧语音前处理引擎
- `src/`：配套桌面命令行控制工具（`sol-cli`）与标准 `stdio` MCP Server（`sol-mcp`）
- `docs/`：多语言项目主页（26 国语言）、实机展示页、安全隐私合规说明与在线加密论文阅览室
- `paper/`：AES-256-GCM 加密归档的配套学术论文容器

## 底层技术原理与学术研究

为保护核心知识产权，公开仓库文档仅提供产品级概览与目录说明，**不在公开文档中披露底层算法、数学公式或内部管线原理**。如您对底层技术原理、工程方法与学术评测感兴趣，欢迎前往加密论文阅览室查阅：
- **在线加密阅览室**：[https://chongyangzhang92-hub.github.io/Sol-Next/paper.html](https://chongyangzhang92-hub.github.io/Sol-Next/paper.html)
- **申请阅读密码**：请联系原作者 **重阳（Chongyang）**（`chongyangzhang92@gmail.com` 或 [GitHub Discussions](https://github.com/chongyangzhang92-hub/Sol-Next/discussions)）

## 许可协议与安全审计说明

本项目遵循 [Sol Next Source-Available License v1.0](LICENSE) 公开源代码（`Copyright (c) 2026 重阳 (Chongyang), All Rights Reserved`）：
- **允许**：个人非商业下载使用、阅读源码、个人学习以及隐私与安全审计（核验零后门、零广告、零追踪）。
- **需要事先书面授权**：任何二次开发、衍生产品、修改再分发、集成或商业使用均**必须事先取得原作者 `重阳 (Chongyang)`（`chongyangzhang92@gmail.com`）的书面授权同意**，并按 [NOTICE](NOTICE) 保留原作者署名与仓库链接。
