# Sol Next / SolNext / Sol-Next (`v0.2.0` · Official Release · Build 21)

**面向 Android 10–16 的原生 Rust 2024 + Kotlin 行動 AI 智慧體與潔淨室自研端側套件（`v0.2.0` 正式版）**  
Author: **重阳 (Chongyang)** (`chongyangzhang92@gmail.com`) · License: **Sol Next Source-Available License v1.0 (Consent Required for Derivative Works) + `NOTICE`** · Platform: **Android 10–16 only** *(HarmonyOS and iOS are not supported)*

[简体中文](../../README.md) · [English](../../README.en.md) · [繁體中文](README.zh-TW.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Español](README.es.md) · [Français](README.fr.md) · [Deutsch](README.de.md) · [Português](README.pt.md)

---

> **Recommended Setup**：推薦使用 **DeepSeek 官方直連 API**（`https://api.deepseek.com/v1`）——輸入完 API Key 後點擊**「拉取模型」**，優先選擇 **Flash**（若清單無 Flash 則選 **Chat**），並將**思考強度設為最低**。

## Live On-Device Demo — Unaccelerated 26.2 s Taobao Run (Recorded on `v0.1.0` · `v0.2.0` Is 3.5× Faster)

> **Why Sol Next (`SolNext` / `Sol-Next`) Works for Daily Use (Unlike Demo-Toy Competitors):** Most competing mobile AI agents take 1–3 minutes per cross-app task, lock your foreground screen, burn excessive cloud tokens, and fail on long workflows. **Sol Next** runs real apps quietly inside an **isolated background virtual display** without interrupting your screen. The **100% unaccelerated** 26.2 s / 20-step Taobao recording below was **filmed on `v0.1.0`** — in **`v0.2.0` Official Release, execution speed is 3.5× faster, task-completion capability is substantially stronger, and long-horizon tasks can run autonomously in the background continuously for months!**

<div align="center">
  <img src="../media/demo/sol-next-demo-preview.gif" alt="Sol Next 26.2s Live On-Device Demo" width="260" />
</div>

<details>
<summary>▶ Expand HD MP4 player (760 KB)</summary>

https://github.com/user-attachments/assets/4262a5d1-2993-46b8-aebd-5c29f3fddd08

</details>

## `v0.2.0` Official Release — Live On-Device UI Showcase

<div align="center">
  <img src="../media/v020/sol-next-v020-showcase-banner.png" alt="Sol Next (SolNext / Sol-Next) v0.2.0 5-Panel Live Android UI Showcase" width="100%" />
</div>

## Overview

僅支援 **Android 10–16（API 29–36）**，目前不支援鴻蒙系統（HarmonyOS）與 iOS。堅持**「用戶至上，用戶隱私至上」**與**「尊重世界各國法律法規」**，ARM64 APK 瘦身至 **41.6 MB**，全面配備潔淨室自研端側核心模組（64-bit 高解析音訊、端側離線語音、原生離線地圖、原生二維碼、12 套原創高對比護眼主題與 3D 液態玻璃介面、原生辦公套件互通 WPS、電池與藍牙監測）、**54 項零 Token 離線工具**、後台獨立虛擬屏靜默執行、高危操作強制人工確認、零內建密鑰 / 零廣告 / 零追蹤（BYOK / Ollama）、**459/459 自動化測試全綠**，並附桌面 Rust CLI 與 MCP Server。底層技術原理與學術研究均歸檔於 **AES-256-GCM 加密配套論文**（聯絡 `chongyangzhang92@gmail.com`）。

- **Repository & Official Release (`v0.2.0`)**: [GitHub](https://github.com/chongyangzhang92-hub/Sol-Next) · [Release APKs (`v0.2.0`)](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.2.0) · [Official Homepage](https://chongyangzhang92-hub.github.io/Sol-Next/) · [Security, Privacy & Compliance](https://chongyangzhang92-hub.github.io/Sol-Next/security-and-privacy.html)
- **Full Research Paper**: [🔒 Encrypted Paper Vault — Contact Original Author (`chongyangzhang92@gmail.com`) for Decryption Password](../../paper/README.md) · [Paper Page](https://chongyangzhang92-hub.github.io/Sol-Next/paper.html)

> **Source-Available License v1.0（二次開發須事先取得書面同意）**：本專案遵循 [Sol Next Source-Available License v1.0](../../LICENSE) 公開原始碼（`Copyright (c) 2026 重阳 (Chongyang), All Rights Reserved`）：允許個人免費下載體驗、閱讀原始碼與隱私/安全審計；**但任何二次開發、修改再分發、整合或商業使用均必須事先取得原作者 `重阳 (Chongyang)`（`chongyangzhang92@gmail.com`）的書面授權同意**，並保留原作者署名（詳見 [NOTICE](../../NOTICE)）。
>
> *Dedicated with gratitude to every real-world user, Google's Android / Material 3 ecosystem, and the pioneer author of Mika.*
