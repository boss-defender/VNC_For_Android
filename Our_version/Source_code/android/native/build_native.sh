#!/usr/bin/env bash
# Rebuild the static aarch64 PTY helper used by the interactive shell.
#
# Needs Zig (any recent version); the project keeps one under
# Work/tools/zig.  The output is committed as a prebuilt so a normal
# ./build.sh does not need a native toolchain.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../../../.." && pwd)"
ZIG="${ZIG:-$ROOT/Work/tools/zig/zig}"
OUT="$HERE/../prebuilt/arm64-v8a/libptyexec.so"
[ -x "$ZIG" ] || { echo "zig not found at $ZIG (set ZIG=...)" >&2; exit 1; }
mkdir -p "$(dirname "$OUT")"
"$ZIG" cc -target aarch64-linux-musl -static -Os -s -o "$OUT" "$HERE/ptyexec.c"
ls -l "$OUT"
