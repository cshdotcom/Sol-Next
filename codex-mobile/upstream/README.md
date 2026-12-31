# Android upstream source archives

The repository includes all three source archives as ordinary Git files. From the repository root, run the following commands with Bash, Git, gzip, tar and either `sha256sum` or `shasum`. Both commands work offline.

```sh
bash scripts/solnext-codex-source.sh --verify
bash scripts/solnext-codex-source.sh --extract build/upstream-sources
```

Choose a new directory for extraction. The [script](../../scripts/solnext-codex-source.sh) checks each archive's SHA-256, embedded Git commit and upstream metadata before extracting. The archives preserve upstream tests and build helpers, including Python files. Verification and extraction do not run these helpers. Building the CLI from source needs a separate ARM64 Linux toolchain and network access. See `bash scripts/solnext-codex-source.sh --help`.

| Archive | Upstream revision | SHA-256 |
| --- | --- | --- |
| `openai-codex-0.181.0-alpha.15.tar.gz` | [openai/codex at 6227901](https://github.com/openai/codex/tree/62279012702d49d41e4328aea02c0404ed4af7a8) | `c7fe943bd9346051e7d9991008c5ebd3a349fcb6a4cc3788bf161183838d948c` |
| `codex-web-7045904.tar.gz` | [0xcaff/codex-web at 7045904](https://github.com/0xcaff/codex-web/tree/704590431654ed216cb06d73d6a6771d0c5a9ae7) | `21fe93dc0642ab9db96073aec96c1c78a35302864a68b70cf79b1a87565694ac` |
| `cc-switch-4.0.55.tar.gz` | [farion1231/cc-switch at 82082b4](https://github.com/farion1231/cc-switch/tree/82082b4c32a037206b04cfa071ebbde67ec785dd) | `a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed` |

## Provenance and licenses

- The [Codex CLI archive](https://codeload.github.com/openai/codex/tar.gz/62279012702d49d41e4328aea02c0404ed4af7a8) includes OpenAI's Apache-2.0 `LICENSE`, `NOTICE` and the notices for bundled third-party sources. Keep these files with the source.
- The web bridge declares MIT in its upstream `package.json`. See the [MIT notice for martin and the codex-web contributors](../../app/src/main/assets/licenses/web-adapter-MIT.txt). The [upstream tarball](https://codeload.github.com/0xcaff/codex-web/tar.gz/7045904) uses the same `codex-web-7045904/` directory prefix. Its gzip encoding can differ. The uncompressed tar stream has SHA-256 `a78a721234b264b10a4dc51ab9d09e2963b4cd3eaf17dfa5f3817c5099ff1c7e`. Android adaptations live in [codex-web](../codex-web/). The separately licensed desktop renderer is a separate build input.
- The [CC Switch archive](https://codeload.github.com/farion1231/cc-switch/tar.gz/82082b4c32a037206b04cfa071ebbde67ec785dd) includes Jason Young's [MIT license](../../cc-switch/LICENSE). Version 4.0.55 supplies legacy provider presets. See [CC Switch source and Android changes](../../cc-switch/UPSTREAM.md) for the 4.0.63 catalog.
