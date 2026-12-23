#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
core="$here/../../sol-core/src/main/java/ai/sol/next/core/net"
bin=""
if [[ -n "${JAVA_HOME:-}" ]]; then
    bin="$JAVA_HOME/bin/"
elif [[ -x /opt/homebrew/opt/openjdk@17/bin/javac ]]; then
    bin="/opt/homebrew/opt/openjdk@17/bin/"
fi
classes="$(mktemp -d "${TMPDIR:-/tmp}/solnext-delta.XXXXXXXX")"
cleanup() {
    # Only remove the files emitted by javac under this invocation's private directory.
    local file
    for file in "$classes"/*.class "$classes"/ai/sol/next/core/net/*.class; do
        [[ ! -f "$file" ]] || rm "$file"
    done
    if [[ -d "$classes/ai/sol/next/core/net" ]]; then
        (cd "$classes" && rmdir -p ai/sol/next/core/net)
    fi
    rmdir "$classes"
}
trap cleanup EXIT
sources=("$core/ApkDelta.java" "$here/DeltaTool.java")
main=ai.sol.next.core.net.DeltaTool
if [[ "${1:-}" == index ]]; then
    shift
    sources=("$core/ApkChunkIndex.java" "$here/IndexTool.java")
    main=IndexTool
    if [[ "${1:-}" == test ]]; then
        sources+=("$here/IndexTest.java")
        main=IndexTest
    fi
elif [[ "${1:-}" == test ]]; then
    sources+=("$here/DeltaToolTest.java")
    main=ai.sol.next.core.net.DeltaToolTest
fi
"${bin}javac" --release 17 -encoding UTF-8 -d "$classes" "${sources[@]}"
"${bin}java" -Xmx384m -cp "$classes" "$main" "$@"
