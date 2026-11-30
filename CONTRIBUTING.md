# Contributing to Sol Next

Thank you for your interest in **Sol Next**! This project is created and maintained by **重阳 (Chongyang)** under the [Sol Next Source-Available License v1.0](LICENSE) (All Rights Reserved).

## Important Licensing Notice

- **Viewing, studying, and personal non-commercial use** of official builds are free and welcome.
- **Any secondary/derivative development (二次开发), derivative products, redistribution, or commercial use strictly requires prior written consent** from **重阳 (Chongyang)** (`chongyangzhang92@gmail.com`).
- **Upstream contributions** (bug reports, documentation fixes, and Pull Requests submitted back to this official repository) are very welcome!

## How to Contribute Upstream

1. Open an [Issue](https://github.com/chongyangzhang92-hub/Sol-Next/issues) or [Discussion](https://github.com/chongyangzhang92-hub/Sol-Next/discussions) to align on bug fixes or improvements.
2. If you wish to build a downstream or derivative project, please contact `chongyangzhang92@gmail.com` for written authorization first.
3. Run tests before submitting an upstream Pull Request:
   - Rust kernel: `cargo test --manifest-path rust/sol-kernel/Cargo.toml --release`
   - Pure Kotlin core: `./gradlew :sol-core:test`
   - Android app release unit tests: `./gradlew :app:testReleaseUnitTest -PsolPublicEdition=true`

## Pull Request Rules

1. **Originality & Licensing**: All upstream contributions must be your original work and are contributed for inclusion under the [Sol Next Source-Available License v1.0](LICENSE). Preserve all copyright headers and `NOTICE`.
2. **Zero Secrets**: Never commit API keys, signing keystores, tokens, or private endpoints.
3. **Clean Builds**: Keep zero lint errors and all automated unit tests green.
