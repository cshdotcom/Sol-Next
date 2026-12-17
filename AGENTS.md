# codex go — Repository Rules, Build Commands & Compliance Notice

## Project Metadata
- **Author**: `重阳 (Chongyang)` (`chongyangzhang92@gmail.com`)
- **Official Release**: `v0.3.8` (ARM64 Build 1069). Only ARM64 receives OTA updates. Universal Build 1059 remains available for manual installation. The public Android source remains at Build 1043. The official APK includes separately licensed components.
- **Platform Scope**: Android 10–17 (API 29–37) only. HarmonyOS and iOS are not supported.
- **License**: **Apache License 2.0** (see `LICENSE` and `NOTICE`). Copyright (c) 2026 重阳 (Chongyang).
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
