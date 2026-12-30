# codex go — Repository Rules, Build Commands & Compliance Notice

## Project Metadata
- **Author**: `codex go` (`chongyangzhang92@gmail.com`)
- **Official Release**: `v0.3.9` (ARM64 Build 1119). Only ARM64 receives OTA updates. Universal Build 1059 remains available for manual installation. The Build 1119 tag includes the Android app source. The official APK includes separately licensed components.
- **Platform Scope**: Full virtual-screen phone automation on **Android 10–17 (API 29–37)**, plus native **iOS (SwiftUI, iOS 17+, prebuilt ARM64 `.ipa` in Release & source in `ios/`)** and **HarmonyOS (HarmonyOS 2/3/4 via ARM64 `.apk`, HarmonyOS NEXT 5.0+ native ArkTS source in `harmonyos/`)**. **Important**: iOS and HarmonyOS versions do not support virtual-screen tasks yet (`iOS 和鸿蒙版本暂不支持虚拟屏任务`).
- **Model access and performance**. Use your account or configure your own provider with CC Switch. Available credit and rate limits depend on the provider and account. The phone gateway limits concurrent work to keep controls responsive.
- **License**: **Apache License 2.0** (see `LICENSE` and `NOTICE`). Copyright (c) 2026 codex go.
- Use, modification, redistribution, integration and commercial use are permitted under Apache-2.0. Retain applicable notices.
- AI-assisted development follows the same license. Third-party components retain their licenses.

## High-Level Engineering & Documentation Rules
- **Release notes** Describe only user-visible changes in the order 【新增】 (Added), 【优化】 (Improved), 【修复】 (Fixed). Omit implementation details and technical explanations.
- **Users First, Privacy First & Lawful Compliance**: Zero embedded API keys, zero ad SDKs, zero behavioral tracking, zero covert uploads; respect applicable laws and regulations worldwide.
- **Public Documentation Scope**: Public documentation may describe the open-source implementation. The separately licensed encrypted research manuscript retains its copyright and access conditions. Do not publish plaintext copies of that manuscript without permission.
- **Security Hygiene**: Never commit API keys, signing keystores, tokens, or private endpoints (`0` Python files; native Rust 2024 + Kotlin).

## Build & Verification Commands
- **Rust native library tests**: `cargo test --manifest-path rust/sol-kernel/Cargo.toml --release`
- **Desktop Rust CLI & MCP binaries**: `cargo build --release --bins`
- **Pure Kotlin core tests**: `./gradlew :sol-core:test`
- **Android release unit tests**: `./gradlew :app:testReleaseUnitTest -PsolPublicEdition=true`
- **Android lint**: `./gradlew :app:lintRelease -PsolPublicEdition=true`

## Dot (Cloud-Computer Proactive Companion)

codex go also ships **Dot** — a full recreation of the ChatGPT Dot / Muse proactive companion experience running on a cloud computer (async remote task execution, goal tracking, scheduled check-ins, and BYOK model switching such as `deepseek-flash`, OpenAI, Claude, or Gemini; independently built and unaffiliated with OpenAI).

## Built-in Full Self-Compiling Source (`codex-go-source`)

The latest codex go APK embeds the complete self-compiling source bundle (`codex-go-source`), automatically synced on install or upgrade to the local workspace and `/sdcard/CodexGo/`, together with `scripts/self-build-on-device.sh` (`--status`, `--test-web`, `--rehydrate-assets`, `--bootstrap-sdk`, `--build-apk`).

- The on-device Codex CLI agent can directly inspect its own codebase, patch Kotlin/Rust/web code, recompile an installable preview APK on the phone, and verify performance regressions on the exact same device.
- Real-device proof: diagnosed 60/120Hz touch frame-rate drop, patched Kotlin source & window attributes, compiled and installed a preview build on-device, and measured 578 scroll frames with 0 Missed Vsync, p50 8ms / p90 9ms / p95 10ms / p99 12ms locked at 120Hz.
- Live real-device screenshot: https://solnext.app/media/v038/codex-go-self-compile-120hz.jpg

- **Official X User Group (Global / 加入官方 X 用户交流群)**: https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l (Creator: https://x.com/sqr5u4)
