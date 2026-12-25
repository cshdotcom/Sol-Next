# Sol Next — Repository Rules, Build Commands & Compliance Notice

## Project Metadata
- **Author**: `codex go` (`chongyangzhang92@gmail.com`)
- **Official Release**: `v0.3.8` (Build 1101; public Android source baseline at Build 1101 plus native `ios/` and `harmonyos/` sources)
- **Platform Scope**: Full virtual-screen automation on **Android 10–17 (API 29–37)**, plus native **iOS (iOS 17+, `.ipa` + `ios/`)** and **HarmonyOS (2/3/4 via ARM64 `.apk`, NEXT 5.0+ via `harmonyos/`)**. Note: iOS and HarmonyOS versions do not support virtual-screen tasks yet (`iOS 和鸿蒙版本暂不支持虚拟屏任务`).
- **Model access and performance**. Use your account or configure your own provider with CC Switch. Available credit and rate limits depend on the provider and account. The phone gateway limits concurrent work to keep controls responsive.
- **License**: **Apache License 2.0** (see `LICENSE` and `NOTICE`). Copyright (c) 2026 codex go.
- Use, modification, redistribution, integration and commercial use are permitted under Apache-2.0. Retain applicable notices.
- AI-assisted development follows the same license. Third-party components retain their licenses.

## High-Level Engineering & Documentation Rules
- **Users First, Privacy First & Lawful Compliance**: Zero embedded API keys, zero ad SDKs, zero behavioral tracking, zero covert uploads; respect applicable laws and regulations worldwide.
- **Public Documentation Scope**: Public documentation may describe the open-source implementation. The separately licensed encrypted research manuscript retains its copyright and access conditions. Do not publish plaintext copies of that manuscript without permission.
- **Security Hygiene**: Never commit API keys, signing keystores, tokens, or private endpoints (`0` Python files; native Rust 2024 + Kotlin).

## Build & Verification Commands
- **Rust native library tests**: `cargo test --manifest-path rust/sol-kernel/Cargo.toml --release`
- **Desktop Rust CLI & MCP binaries**: `cargo build --release --bins`
- **Pure Kotlin core tests**: `./gradlew :sol-core:test`
- **Android release unit tests**: `./gradlew :app:testReleaseUnitTest -PsolPublicEdition=true`
- **Android lint**: `./gradlew :app:lintRelease -PsolPublicEdition=true`
