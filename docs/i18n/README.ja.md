# Sol Next / SolNext / Sol-Next (`v0.2.0` · Official Release · Build 21)

**Android 10–16 向けの高速・省トークン・プライバシー最優先 Rust 2024 + Kotlin モバイル AI エージェント＆独自オンデバイススイート（Source-Available）**  
Author: **重阳 (Chongyang)** (`chongyangzhang92@gmail.com`) · License: **Sol Next Source-Available License v1.0 (Consent Required for Derivative Works) + `NOTICE`** · Platform: **Android 10–16 only** *(HarmonyOS and iOS are not supported)*

[简体中文](../../README.md) · [English](../../README.en.md) · [繁體中文](README.zh-TW.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Español](README.es.md) · [Français](README.fr.md) · [Deutsch](README.de.md) · [Português](README.pt.md)

---

> **Recommended Setup**: **DeepSeek 公式ダイレクト API**（`https://api.deepseek.com/v1`）で API キー入力後に**「モデルを取得」**をタップし、**Flash**（なければ **Chat**）を選択して**思考強度を最低に設定**することを推奨します。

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

**Android 10–16（API 29–36）専用**（HarmonyOS・iOS 非対応）。**ユーザー最優先・プライバシー最優先**および**世界各国の法令遵守**を掲げ、**41.6 MB ARM64 APK** に軽量化。独自開発オンデバイスモジュール（64-bit ハイレゾ音声、オフライン音声認識、ネイティブオフライン地図、独自 QR、オリジナル高コントラストテーマ＆ 3D UI、WPS 互換ネイティブオフィス、ハードウェア診断）、**54 種のゼロトークンオフラインツール**、バックグラウンド仮想画面実行、重要操作の人間承認、API キー埋め込みゼロ・広告ゼロ・トラッキングゼロ（BYOK / Ollama）、**459/459 自動テスト合格**、デスクトップ Rust CLI・MCP サーバーを提供。基礎技術原理は **AES-256-GCM 暗号化論文**に保管されています（連絡先：`chongyangzhang92@gmail.com`）。

- **Repository & Official Release (`v0.2.0`)**: [GitHub](https://github.com/chongyangzhang92-hub/Sol-Next) · [Release APKs (`v0.2.0`)](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.2.0) · [Official Homepage](https://chongyangzhang92-hub.github.io/Sol-Next/) · [Security, Privacy & Compliance](https://chongyangzhang92-hub.github.io/Sol-Next/security-and-privacy.html)
- **Full Research Paper**: [🔒 Encrypted Paper Vault — Contact Original Author (`chongyangzhang92@gmail.com`) for Decryption Password](../../paper/README.md) · [Paper Page](https://chongyangzhang92-hub.github.io/Sol-Next/paper.html)

> **Source-Available License v1.0 (Consent Required for Derivative Works)**: Published under the [Sol Next Source-Available License v1.0](../../LICENSE) (`Copyright (c) 2026 重阳 (Chongyang), All Rights Reserved`). Personal non-commercial use, source reading, and privacy/security auditing are free; **any secondary/derivative development, modification, redistribution, integration, or commercial use strictly requires prior written consent from the author (`chongyangzhang92@gmail.com`)** ([NOTICE](../../NOTICE)).
>
> *Dedicated with gratitude to every real-world user, Google's Android / Material 3 ecosystem, and the pioneer author of Mika.*
