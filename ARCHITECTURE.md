# Sol Next — 项目概览与模块目录导览（Project Overview & Directory Guide）

> 作者：**重阳（Chongyang）** · 正式版本：**`v0.2.0`（Build 21）** · 协议：**Sol Next Source-Available License v1.0**（个人学习体验免费；任何二次开发、修改再分发或商业使用须事先取得原作者书面同意）· 平台：**仅支持 Android 10–16（API 29–36），当前不支持鸿蒙系统（HarmonyOS）与 iOS**

**Sol Next** 是一个基于原生 Rust 2024 + Kotlin 构建的移动 AI 智能体与洁净室自研端侧引擎套件，坚持**「用户至上，用户隐私至上」**与**「尊重世界各国法律法规」**，致力于提供流畅、低云端 Token、本地优先、透明可审计的主力机日常体验。

## 仓库目录导览

- `app/`：Android Material 3 / Jetpack Compose 客户端界面与交互层（零内置密钥、零广告、零追踪，支持 BYOK 与本地 Ollama，包含 3D 液态玻璃界面、12 套原创高对比度护眼主题、3D 活体伴侣与可一键关闭的漫步灵动岛）
- `sol-core/`：纯 Kotlin 核心业务与端侧工具模块（覆盖 54 项零 Token 本地离线工具、原生办公套件、原生二维码编解码、原生离线地图、硬件状态监测与开放接口层）
- `rust/sol-kernel/`：Rust 2024 端侧原生计算与媒体处理库（64-bit 高解析音频引擎与端侧语音前处理）
- `src/`：零第三方依赖的 Rust 2024 桌面 CLI（`sol-cli`）与标准 `stdio` MCP Server（`sol-mcp`）
- `docs/`：双语项目主页、实机展示页、安全隐私合规说明与在线加密论文阅览室
- `paper/`：AES-256-GCM 加密归档的配套学术论文容器

## 底层技术原理与学术研究

为保护核心知识产权，公开仓库文档仅提供产品级概览与目录说明，**不在公开文档中披露底层算法、数学公式或内部管线原理**。如您对底层技术原理、工程方法与学术评测感兴趣，欢迎前往加密论文阅览室查阅：
- **在线加密阅览室**：[https://chongyangzhang92-hub.github.io/Sol-Next/paper.html](https://chongyangzhang92-hub.github.io/Sol-Next/paper.html)
- **申请阅读密码**：请联系原作者 **重阳（Chongyang）**（`chongyangzhang92@gmail.com` 或 [GitHub Discussions](https://github.com/chongyangzhang92-hub/Sol-Next/discussions)）

## 许可协议与安全审计说明

本项目遵循 [Sol Next Source-Available License v1.0](LICENSE) 公开源代码（`Copyright (c) 2026 重阳 (Chongyang), All Rights Reserved`）：
- **允许**：个人非商业下载使用、阅读源码、个人学习以及隐私与安全审计（核验零后门、零广告、零追踪）。
- **需要事先书面授权**：任何二次开发、衍生产品、修改再分发、集成或商业使用均**必须事先取得原作者 `重阳 (Chongyang)`（`chongyangzhang92@gmail.com`）的书面授权同意**，并按 [NOTICE](NOTICE) 保留原作者署名与仓库链接。
