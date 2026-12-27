# CC Switch source for Codex Go

The repository includes the original MIT-licensed source from [farion1231/cc-switch](https://github.com/farion1231/cc-switch) and a separate Android patch. Keep the [MIT license](LICENSE) with copies of the upstream software. The APK uses the Kotlin integration and the generated provider catalog. The desktop source archive and Android patch stay in this repository.

## Restore a development checkout

From the repository root, use Node.js 24+, Git and tar on macOS or Linux.

```sh
node cc-switch/restore-source.mjs
```

This offline command verifies both SHA-256 digests, extracts into a temporary directory, compares the license, applies the patch and moves the result to `cc-switch/upstream/`. A nonempty directory, a file or a symbolic link at the destination stops the command. To leave an existing checkout in place, pass a different new or empty directory.

```sh
node cc-switch/restore-source.mjs "$(mktemp -d)"
```

The patch covers `src-tauri/Cargo.toml`, `Cargo.lock`, the Android entry point, mobile tray compatibility and platform checks for desktop-only features. The checkout contains the original upstream platform helpers, including the WSL reader. Restoring it does not run them.

Build output, local configuration, dependency caches and generated Android projects are excluded. To regenerate the separate Tauri host, install dependencies with `pnpm install --frozen-lockfile` inside the restored checkout and use `pnpm tauri android init` with an Android development toolchain. Codex Go's Android build works directly from the Kotlin sources and checked-in assets.

## Pinned inputs

- [CC Switch v4.0.63](https://github.com/farion1231/cc-switch/commit/8bd49eb5993e3e291353d111dc171e35b515ff4c) is included as `cc-switch/cc-switch-4.0.63.tar.gz`. The unmodified [archive](https://codeload.github.com/farion1231/cc-switch/tar.gz/8bd49eb5993e3e291353d111dc171e35b515ff4c) has SHA-256 `0ee7b828112d76bd446d7882a2fbd8412a853c9e21ef070a10454c0f32ae77c8`.
- The eight-file [Android patch](android-overlay.patch) has SHA-256 `ee5a1036ebd1c814462e9d8668af5caa5d1835d3e8b0aae392250ae9e3eef1c2`.
- [CC Switch v4.0.55](https://github.com/farion1231/cc-switch/commit/82082b4c32a037206b04cfa071ebbde67ec785dd) retains older catalog entries for existing installations. Only catalog generation and verification need this separate [archive](https://codeload.github.com/farion1231/cc-switch/tar.gz/82082b4c32a037206b04cfa071ebbde67ec785dd). Save it as `codex-mobile/upstream/cc-switch-4.0.55.tar.gz`. Its SHA-256 is `a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed`. The generator checks the hash before extracting any files.

See [ANDROID.md](ANDROID.md) for catalog verification and the scope of the mobile implementation.
