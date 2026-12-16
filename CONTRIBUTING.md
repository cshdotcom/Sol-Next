# Contributing to codex go

Thank you for your interest in **codex go**! This project is created and maintained by **重阳 (Chongyang)** under the [Apache License 2.0](LICENSE).

## Licensing

The published source for codex go is available under [Apache License 2.0](LICENSE). Use, modification, redistribution and commercial use are permitted under its terms. Preserve applicable copyright and NOTICE statements. Third-party components and the research paper retain their own licenses. Contributions are welcome.

## How to Contribute Upstream

1. Open an [Issue](https://github.com/chongyangzhang92-hub/codex-go/issues) or [Discussion](https://github.com/chongyangzhang92-hub/codex-go/discussions) to align on bug fixes or improvements.
2. Downstream and derivative work is permitted under Apache-2.0. Follow its notice and redistribution requirements.
3. Run tests before submitting an upstream Pull Request:
   - Rust kernel: `cargo test --manifest-path rust/sol-kernel/Cargo.toml --release`
   - Pure Kotlin core: `./gradlew :sol-core:test`
   - Android app release unit tests: `./gradlew :app:testReleaseUnitTest -PsolPublicEdition=true`

## Pull Request Rules

1. **Originality & Licensing**: All upstream contributions must be your original work and are contributed for inclusion under the [Apache License 2.0](LICENSE). Preserve all copyright headers and `NOTICE`.
2. **Zero Secrets**: Never commit API keys, signing keystores, tokens, or private endpoints.
3. **Clean Builds**: Keep zero lint errors and all automated unit tests green.
