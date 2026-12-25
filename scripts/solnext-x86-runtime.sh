#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# Official openai/codex rust-v0.181.0-alpha.15, 62279012702d49d41e4328aea02c0404ed4af7a8.
# Neither the supplied archive nor the extracted Linux executable is ever run.
set -euo pipefail
umask 077
export LC_ALL=C

usage() {
  cat <<'HELP'
bash scripts/solnext-x86-runtime.sh --from FILE.zst SOL_AGENT_RT_DIR
bash scripts/solnext-x86-runtime.sh --fetch SOL_AGENT_RT_DIR
bash scripts/solnext-x86-runtime.sh --verify FILE
Only --fetch contacts GitHub. --verify checks an uncompressed CLI offline.
The output is SOL_AGENT_RT_DIR/x86_64/libsol_agent_rt.so. No file is replaced.
An existing arm64-v8a directory is left untouched. Requires Node and zstd.
HELP
}
fail() { printf '%s\n' "$*" >&2; exit 1; }

# GitHub release asset SHA-256 and size. The extracted ELF must also match
# the Linux x64 npm runtime pinned by fetch_android_components.sh.
url=https://github.com/openai/codex/releases/download/rust-v0.181.0-alpha.15/codex-x86_64-unknown-linux-musl.zst
packed=7c3d40f4ea270a636c250fac0d687923ad8975de84567ab4c6c445ccf58b82ae
bytes=96047766
elf=be4b757bf62726327e9dec05e4c9add999dc10fef30a264e391d6e78a7588ec9

check_file() {
  node - "$1" "$2" "$3" <<'NODE'
const fs = require("node:fs");
const {createHash} = require("node:crypto");
const [file,expected,size] = process.argv.slice(2);
function check(ok, reason) { if (!ok) throw Error(reason); }
try {
  const info = fs.lstatSync(file);
  check(info.isFile() && info.size > 0 && info.size <= 512 * 1024 * 1024, "Expected a regular release file");
  if (size !== "elf") check(info.size === Number(size), "Wrong compressed size");
  const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
  const hash = createHash("sha256");
  const buf = Buffer.alloc(1024 * 1024);
  let n;
  while ((n = fs.readSync(fd, buf, 0, buf.length, null))) hash.update(buf.subarray(0, n));
  check(hash.digest("hex") === expected, "SHA-256 mismatch with openai/codex 0.181.0-alpha.15");
  if (size === "elf") {
    function read(at, length) {
      check(Number.isSafeInteger(at) && at >= 0 && length <= buf.length && at + length <= info.size, "Invalid ELF offsets");
      const block = Buffer.alloc(length);
      check(fs.readSync(fd, block, 0, length, at) === length, "Truncated ELF");
      return block;
    }
    const h = read(0, 64);
    check(h.toString("hex",0,7) === "7f454c46020101" && h.readUInt16LE(18) === 62 &&
      [2,3].includes(h.readUInt16LE(16)) && h.readUInt16LE(54) === 56, "Expected x86_64 ELF64");
    const table = read(Number(h.readBigUInt64LE(32)), h.readUInt16LE(56)*56);
    let load = false;
    for (let i=0; i<table.length; i+=56) {
      const type = table.readUInt32LE(i);
      if (type === 1) load = true;
      check(type !== 3, "Unexpected external ELF interpreter");
      if (type !== 2) continue; // Static PIE may use PT_DYNAMIC for relocations.
      const dyn = read(Number(table.readBigUInt64LE(i+8)), Number(table.readBigUInt64LE(i+32)));
      for (let j=0; j<dyn.length; j+=16) {
        const tag = dyn.readBigUInt64LE(j);
        if (tag === 0n) break;
        check(tag !== 1n, "Unexpected DT_NEEDED shared library");
      }
    }
    check(load, "Missing ELF load segments");
  }
  fs.closeSync(fd);
  console.log("Verified", size === "elf" ? "x86_64 Linux musl CLI" : "zstd archive", info.size, "bytes", expected);
} catch (err) { console.error(err.message); process.exitCode = 1; }
NODE
}

case "${1:-}" in
  -h|--help|'') usage; exit 0 ;;
  --verify) [[ $# == 2 ]] || fail "Provide an extracted CLI"; check_file "$2" "$elf" elf; exit 0 ;;
  --from) [[ $# == 3 ]] || fail "Provide the .zst archive and output directory"; archive=$2; out=$3 ;;
  --fetch) [[ $# == 2 ]] || fail "Provide an output directory"; out=$2 ;;
  *) usage >&2; exit 2 ;;
esac
[[ -n "$out" && "$out" != / ]] || fail "Missing output directory"
command -v node >/dev/null && command -v zstd >/dev/null || fail "Node and zstd are required"
[[ "$out" == /* ]] || out="$PWD/$out"
dest="$out/x86_64/libsol_agent_rt.so"
[[ ! -L "$out" && ! -L "$out/x86_64" && ! -e "$dest" && ! -L "$dest" ]] ||
  fail "Refusing symlink or existing x86_64 CLI"
if [[ "$1" == --from ]]; then check_file "$archive" "$packed" "$bytes"; fi
mkdir -p "$out"
stage=$(mktemp -d "$out/.solnext-x86.XXXXXXXX")
trap 'rm -f "$stage/release.zst" "$stage/cli"; rmdir "$stage"' EXIT
if [[ "$1" == --fetch ]]; then
  archive="$stage/release.zst"
  curl --disable --proto '=https' --proto-redir '=https' --fail --silent --show-error --location \
    --max-filesize "$bytes" --connect-timeout 15 --max-time 600 --retry 2 --output "$archive" "$url"
  check_file "$archive" "$packed" "$bytes"
fi
zstd -qdc -M128MB < "$archive" > "$stage/cli"
check_file "$stage/cli" "$elf" elf
chmod 755 "$stage/cli"
mkdir -p "$out/x86_64"
# link(2) atomically fails on an existing name, including a dangling link.
node -e 'require("node:fs").linkSync(process.argv[1],process.argv[2])' "$stage/cli" "$dest"
printf 'Installed %s\n' "$dest"
