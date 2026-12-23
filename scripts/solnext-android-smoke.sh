#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# Offline component tests. Use the installed, signed debug APK as the source of
# the CLI, Bun, shell, Git, skills, plugins, PTY and file watcher.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ $# == 2 ]] || { echo 'Usage: bash scripts/solnext-android-smoke.sh TEST_SERIAL verified-arm64.apk' >&2; exit 2; }
serial=$1
apk=$2
pkg=ai.sol.next.aurora
device() { adb -s "$serial" "$@"; }
[[ "$(device get-state)" == device ]] || exit 1
installed="$(device shell pm path --user 0 "$pkg" | tr -d '\r' | sed -n '1s/^package://p')"
[[ "$installed" =~ ^/data/app/[[:alnum:]._~/=+-]+/base.apk$ ]] || { echo "Install the private package and open it once first." >&2; exit 1; }
expected="$(node -e 'const h=require("node:crypto").createHash("sha256");require("node:fs").createReadStream(process.argv[1]).on("data",d=>h.update(d)).on("end",()=>console.log(h.digest("hex")))' "$apk")"
actual="$(device shell sha256sum "$installed" | cut -d" " -f1 | tr -d '\r')"
[[ "$expected" == "$actual" ]] || { echo "Installed APK hash differs" >&2; exit 1; }
echo "Installed APK verified $actual"
tmp="$(device shell run-as "$pkg" mktemp -d cache/solnext-qa.XXXXXX | tr -d '\r')"
[[ "$tmp" =~ ^cache/solnext-qa\.[a-zA-Z0-9]{6}$ ]] || exit 1
trap 'device shell run-as "$pkg" rm -r "$tmp"' EXIT
COPYFILE_DISABLE=1 tar -cf - -C codex-mobile tests/runtime-smoke.mjs tests/worker-watcher.test.ts tests/mobile-transfer.test.ts \
  -C android pty.test.cjs | device shell -T run-as "$pkg" tar -xf - -C "$tmp"
device shell -T run-as "$pkg" sh -s "$tmp" "$installed" <<'ANDROID_TEST'
set -eu
prefix=$PWD/files/termux/usr
cd "$1"
apk=$2
unzip -p "$apk" assets/codex-mobile/desktop.zip > desktop.zip
sha="$(unzip -p "$apk" assets/codex-mobile/desktop.sha256)"
test "$(sha256sum desktop.zip | cut -d' ' -f1)" = "$sha"
echo "Embedded runtime verified $sha"
unzip -q desktop.zip 'skills/*' 'marketplace/*' 'src/server/electron/parcel-watcher.ts' 'src/server/mobile-transport.ts' \
    'node_modules/@parcel/watcher/index.js' 'pty.cjs'
rm desktop.zip
mkdir codex-web tmp home
ln -s ../src codex-web/src
export PREFIX=$prefix SOL_TERMUX_PREFIX=$prefix PATH=$prefix/bin:/system/bin SHELL=$prefix/bin/bash
export HOME=$PWD/home TMPDIR=$PWD/tmp TERM=xterm-256color LANG=C.UTF-8 BUN_CONFIG_NO_INSTALL=1
test -x "$SHELL" && test -x "$prefix/bin/bun" || { echo "Launch the app once to initialize the runtime." >&2; exit 1; }
(
  # Keep the offline probes and their caches inside this run's disposable tree.
  mkdir tools
  cd tools
  export XDG_CACHE_HOME=$HOME/.cache TMP=$TMPDIR TEMP=$TMPDIR BUN_INSTALL_CACHE_DIR=$TMPDIR/bun
  export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ALLOW_PROTOCOL=file GIT_TERMINAL_PROMPT=0
  export PYTHONDONTWRITEBYTECODE=1 PYTHONUTF8=1 PIP_NO_INDEX=1 PIP_DISABLE_PIP_VERSION_CHECK=1
  export PIP_CONFIG_FILE=/dev/null PIP_CACHE_DIR=$TMPDIR/pip SSL_CERT_FILE=$PREFIX/etc/tls/cert.pem
  export CURL_CA_BUNDLE=$SSL_CERT_FILE GIT_SSL_CAINFO=$SSL_CERT_FILE NODE_EXTRA_CA_CERTS=$SSL_CERT_FILE
  test -s "$SSL_CERT_FILE"
  python3 -m pip --version >/dev/null
  python3 -m venv .venv
  .venv/bin/python -m pip --version >/dev/null
  .venv/bin/python - <<'PY_CHECK'
import os, pathlib, pip, ssl, sys
root = pathlib.Path(".venv").resolve()
assert sys.prefix != sys.base_prefix and pathlib.Path(sys.prefix).resolve() == root, sys.prefix
assert pathlib.Path(pip.__file__).resolve().is_relative_to(root), pip.__file__
ctx = ssl.create_default_context(cafile=os.environ["SSL_CERT_FILE"])
roots = ctx.cert_store_stats()["x509_ca"]
assert roots > 0 and ctx.check_hostname and ctx.verify_mode == ssl.CERT_REQUIRED
print(f"PASS Python {sys.version.split()[0]} offline venv, local pip {pip.__version__}, {roots} trusted CAs")
PY_CHECK
  git init -q --template= repo
  cd repo
  printf '%s\n' '{"answer":42}' > fixture.json
  git add fixture.json
  git -c user.name=SolNext -c user.email=offline@solnext.invalid commit -qm offline
  git show HEAD:fixture.json > committed.json
  test "$(jq -er '.answer' committed.json)" = 42
  found="$(fd --color never --type f '^fixture[.]json$')"
  test "${found#./}" = fixture.json
  rg -q --no-config '"answer":42' fixture.json
  sqlite3 probe.db 'CREATE TABLE sample (n INTEGER); INSERT INTO sample VALUES (41);'
  test "$(sqlite3 probe.db 'SELECT n+1 FROM sample;')" = 42
  curl -q -V > curl.version
  rg -q '^Protocols: .*https' curl.version
  echo 'PASS Git commit/read, jq, fd, rg, SQLite write/read, curl HTTPS support'
  node -e 'require("node:assert/strict").equal(JSON.parse(require("node:fs").readFileSync("fixture.json","utf8")).answer,42)'
  cat > probe.ts <<'TS_CHECK'
const sample: { answer: number } = await Bun.file("fixture.json").json();
if (sample.answer !== 42) throw new Error("TypeScript fixture mismatch");
TS_CHECK
  bun --no-install probe.ts
  echo 'PASS Node API and Bun TypeScript'
)
bun tests/runtime-smoke.mjs .
bun --no-install -e 'if(typeof require("@parcel/watcher").subscribe!=="function")process.exit(1)'
bun test tests/worker-watcher.test.ts tests/mobile-transfer.test.ts
SOL_WEB_PARENT=$$ bun pty.test.cjs
ANDROID_TEST
