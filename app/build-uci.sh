#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds an unmodified, separate UCI process. Usage: bash build-uci.sh OUT NDK
# Offline builds can keep the original .tgz or .tar.gz beside this file or set
# SOL_BOARD_UCI_ARCHIVE to a local copy. Its SHA-256 must always match.
set -euo pipefail
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=1798584504
if [[ $# != 2 ]]; then echo 'Usage: bash build-uci.sh OUT NDK' >&2; exit 64; fi
version=4214d898896ce536a79c9d92494f7a5d22e99044
digest=b915b6b58946387f603d6183374fbf48aad435a206015f00f1d9ea601adcd96b
# AAPT expands *.gz assets and drops the extension. Preserve the original
# archive bytes and their digest by packaging with a .tgz extension.
name="Fairy-Stockfish-$version.tgz"
legacy="Fairy-Stockfish-$version.tar.gz"
url="https://codeload.github.com/fairy-stockfish/Fairy-Stockfish/tar.gz/$version"
self="$(cd "$(dirname "$0")" && pwd -P)/$(basename "$0")"
ndk=$(cd "$2" && pwd -P)
mkdir -p "$1"
out=$(cd "$1" && pwd -P)
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo 'Use a macOS or Linux NDK host' >&2; exit 69 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
cc="$bin/aarch64-linux-android29-clang++"
for tool in "$cc" "$bin/llvm-readelf" "$bin/llvm-strip"; do
  [[ -x "$tool" ]] || { echo "Missing NDK tool $tool" >&2; exit 69; }
done
sum256() {
  if command -v sha256sum >/dev/null; then sha256sum <"$1"
  else shasum -a 256 <"$1"; fi | awk '{print $1}'
}
jobs=${SOL_BOARD_UCI_JOBS:-4}
[[ $jobs =~ ^([1-9]|1[0-6])$ ]] || { echo 'SOL_BOARD_UCI_JOBS must be 1..16' >&2; exit 64; }
assets="$out/assets/board-engine"
jni="$out/jni/arm64-v8a"
work=$(mktemp -d "$out/.build-uci.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
tmp="$work/assets"
mkdir -p "$tmp" "$work/obj"
cached=${SOL_BOARD_UCI_ARCHIVE:-}
if [[ -z "$cached" ]]; then
  for candidate in "$(dirname "$self")/$name" "$(dirname "$self")/$legacy" \
      "$assets/$name" "$assets/$legacy" "$out/$name" "$out/$legacy"; do
    if [[ -f "$candidate" ]]; then cached=$candidate; break; fi
  done
fi
if [[ -n "$cached" ]]; then
  cp "$cached" "$tmp/$name"
else
  curl --fail --location --silent --show-error --retry 2 --connect-timeout 15 --max-time 150 \
    --proto '=https' --proto-redir '=https' --output "$tmp/$name" "$url"
fi
if [[ $(sum256 "$tmp/$name") != "$digest" ]]; then
  echo "SHA-256 mismatch for $name" >&2; exit 65
fi
tar -xzf "$tmp/$name" -C "$work"
root="$work/Fairy-Stockfish-$version"
cp "$root/Copying.txt" "$tmp/COPYING"
cp "$root/AUTHORS" "$tmp/AUTHORS"
cp "$self" "$tmp/build-uci.sh"
printf '%s  %s\n' "$digest" "$name" > "$tmp/SHA256SUMS"
{
  echo "Fairy-Stockfish $version"
  echo "Upstream source $url"
  echo 'Unmodified source. Separate executable under the GNU GPL. See COPYING and AUTHORS.'
  echo 'Build on macOS or Linux with Bash and Android NDK. Keep this source archive beside the script.'
  echo 'bash build-uci.sh ./out "$ANDROID_NDK_HOME"'
  grep '^Pkg.Revision' "$ndk/source.properties"
} > "$tmp/README.txt"
cd "$root/src"
sources=(
  benchmark.cpp bitbase.cpp bitboard.cpp endgame.cpp engine.cpp evaluate.cpp main.cpp
  material.cpp misc.cpp movegen.cpp movepick.cpp pawns.cpp position.cpp psqt.cpp
  search.cpp thread.cpp timeman.cpp tt.cpp uci.cpp ucioption.cpp tune.cpp syzygy/tbprobe.cpp
  nnue/network.cpp nnue/nnue_accumulator.cpp nnue/nnue_misc.cpp
  partner.cpp parser.cpp piece.cpp variant.cpp xboard.cpp
  nnue/features/half_ka_v2_variants.cpp nnue/features/half_kp_shogi.cpp memory.cpp
)
flags=(-std=c++17 -O3 -fPIE -pthread -ffunction-sections -fdata-sections -fno-exceptions
  -fstack-protector-strong -D_FORTIFY_SOURCE=2 -DNDEBUG -DIS_64BIT -DUSE_NEON=8
  -DUSE_POPCNT -DLARGEBOARDS -DPRECOMPUTED_MAGICS -DNNUE_EMBEDDING_OFF
  -DGIT_SHA=4214d898 -DGIT_DATE=20261229 "-ffile-prefix-map=$work=.")
objects=()
pids=()
join_jobs() {
  local status=0 pid
  for pid in "${pids[@]}"; do wait "$pid" || status=$?; done
  pids=()
  return "$status"
}
for source in "${sources[@]}"; do
  obj="$work/obj/${source//\//_}.o"
  objects+=("$obj")
  "$cc" "${flags[@]}" -c "$source" -o "$obj" &
  pids+=("$!")
  if [[ ${#pids[@]} == "$jobs" ]]; then join_jobs; fi
done
if [[ ${#pids[@]} -gt 0 ]]; then join_jobs; fi
exe=libsol_board_uci.so
# Executable with Bionic interpreter, not a dlopen library. Link libc++ statically.
"$cc" -pie -fPIE -pthread -static-libstdc++ "${objects[@]}" \
  -Wl,--gc-sections,--build-id=sha1,-z,relro,-z,now,-z,noexecstack \
  -Wl,-z,max-page-size=16384,-z,common-page-size=16384 -o "$work/$exe"
"$bin/llvm-strip" --strip-all "$work/$exe"
"$bin/llvm-readelf" -hW -lW -dW "$work/$exe" > "$work/elf"
grep -q 'Machine:.*AArch64' "$work/elf"
grep -q 'Type:.*DYN' "$work/elf"
grep -q 'FLAGS_1.*PIE' "$work/elf"
grep -q 'Requesting program interpreter: /system/bin/linker64' "$work/elf"
if grep -E 'NEEDED.*(libc\+\+|libstdc\+\+)|TEXTREL' "$work/elf"; then exit 1; fi
awk '$1 == "LOAD" {loads++; if ($NF != "0x4000") bad=1} END {exit (!loads || bad)}' "$work/elf"
mkdir -p "$jni" "$assets"
# The previous generator left a .tar.gz here on incremental builds.
if [[ -f "$assets/$legacy" ]]; then mv "$assets/$legacy" "$work/old.tar.gz"; fi
for file in "$tmp"/*; do mv -f "$file" "$assets/"; done
chmod 755 "$work/$exe"
mv -f "$work/$exe" "$jni/$exe"
printf 'Verified executable %s  %s\n' "$(sum256 "$jni/$exe")" "$jni/$exe"
