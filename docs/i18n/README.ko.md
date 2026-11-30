# Sol Next / SolNext / Sol-Next (`v0.2.0` · Official Release · Build 21)

**Android 10–16을 위한 초고속·저토큰·프라이버시 최우선 Rust 2024 + Kotlin 모바일 AI 에이전트 & 자체 온디바이스 스위트 (Source-Available)**  
Author: **重阳 (Chongyang)** (`chongyangzhang92@gmail.com`) · License: **Sol Next Source-Available License v1.0 (Consent Required for Derivative Works) + `NOTICE`** · Platform: **Android 10–16 only** *(HarmonyOS and iOS are not supported)*

[简体中文](../../README.md) · [English](../../README.en.md) · [繁體中文](README.zh-TW.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Español](README.es.md) · [Français](README.fr.md) · [Deutsch](README.de.md) · [Português](README.pt.md)

---

> **Recommended Setup**: **DeepSeek 공식 직결 API**(`https://api.deepseek.com/v1`)에서 API 키 입력 후 **「모델 불러오기」**를 눌러 **Flash**(없으면 **Chat**)를 선택하고 **사고 강도를 최저로 설정**하는 것을 권장합니다.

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

**Android 10–16(API 29–36) 전용**(HarmonyOS 및 iOS 미지원). **사용자 최우선·개인정보 보호 최우선**과 **세계 각국 법령 준수** 원칙 아래 **41.6 MB ARM64 APK**로 경량화했으며, 자체 개발 온디바이스 모듈(64-bit 고해상도 오디오, 오프라인 음성, 네이티브 오프라인 지도, 네이티브 QR, 오리지널 고대비 테마 및 3D UI, WPS 호환 네이티브 오피스, 하드웨어 진단), **54개 제로 토큰 오프라인 도구**, 백그라운드 가상 화면 실행, 민감 작업 사용자 승인, 내장 API 키·광고·추적 0개(BYOK / Ollama), **459/459 자동 테스트 통과**, 데스크톱 Rust CLI 및 MCP 서버를 제공합니다. 핵심 기술 원리는 **AES-256-GCM 암호화 논문**에 보관되어 있습니다(`chongyangzhang92@gmail.com`).

- **Repository & Official Release (`v0.2.0`)**: [GitHub](https://github.com/chongyangzhang92-hub/Sol-Next) · [Release APKs (`v0.2.0`)](https://github.com/chongyangzhang92-hub/Sol-Next/releases/tag/v0.2.0) · [Official Homepage](https://chongyangzhang92-hub.github.io/Sol-Next/) · [Security, Privacy & Compliance](https://chongyangzhang92-hub.github.io/Sol-Next/security-and-privacy.html)
- **Full Research Paper**: [🔒 Encrypted Paper Vault — Contact Original Author (`chongyangzhang92@gmail.com`) for Decryption Password](../../paper/README.md) · [Paper Page](https://chongyangzhang92-hub.github.io/Sol-Next/paper.html)

> **Source-Available License v1.0 (Consent Required for Derivative Works)**: Published under the [Sol Next Source-Available License v1.0](../../LICENSE) (`Copyright (c) 2026 重阳 (Chongyang), All Rights Reserved`). Personal non-commercial use, source reading, and privacy/security auditing are free; **any secondary/derivative development, modification, redistribution, integration, or commercial use strictly requires prior written consent from the author (`chongyangzhang92@gmail.com`)** ([NOTICE](../../NOTICE)).
>
> *Dedicated with gratitude to every real-world user, Google's Android / Material 3 ecosystem, and the pioneer author of Mika.*
