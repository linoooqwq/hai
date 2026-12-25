#!/bin/bash
# ws_test_build.sh - Linux-native build of devtools/ws_test.c for quick
# validation on this VM (x86-64). This does NOT prove the NDK arm64 build;
# it proves the WebSocket framing + MbedTLS logic against a live echo
# server before spending time on the cross-compile.
#
# Usage: bash devtools/ws_test_build.sh [output-dir]
# Output: <output-dir>/ws_test (default /tmp/ws_test_out/ws_test)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DM="$ROOT/nxnative/dm"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
# shellcheck disable=SC2086
gcc -O2 -w \
  -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  "-I$DM/third_party/mbedtls/include" \
  "-I$DM/third_party/mbedtls" \
  "$ROOT/devtools/ws_test.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/ws_test"
echo "built $OUT/ws_test"
