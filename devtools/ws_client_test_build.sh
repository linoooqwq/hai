#!/bin/bash
# Linux-native build of ws_client.c + ws_client_test.c against the vendored
# MbedTLS (same flags as build.py uses for the Android target).
# Usage: bash devtools/ws_client_test_build.sh [outdir]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
DM="$ROOT/nxnative/dm"
gcc -O2 -w -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  -I"$DM/third_party/mbedtls/include" -I"$DM/third_party/mbedtls" \
  -I"$DM/host" \
  "$ROOT/devtools/ws_client_test.c" \
  "$DM/host/ws_client.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/ws_client_test" -lm -lpthread
echo "built $OUT/ws_client_test"
