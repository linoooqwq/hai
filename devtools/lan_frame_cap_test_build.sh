#!/bin/bash
# Linux-native build of lan_frame_cap_test.c against lan_relay.c and the vendored
# MbedTLS (same flags as build.py uses for the Android target).
# Usage: bash devtools/lan_frame_cap_test_build.sh [outdir]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
DM="$ROOT/nxnative/dm"
gcc -O2 -Wall -Wextra -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  -I"$DM/third_party/mbedtls/include" -I"$DM/third_party/mbedtls" \
  -I"$DM/host" \
  "$ROOT/devtools/lan_frame_cap_test.c" \
  "$DM/host/lan_relay.c" \
  "$DM/host/ws_client.c" \
  "$DM/host/stun_client.c" \
  "$DM/host/punch_client.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/lan_frame_cap_test" -lm -lpthread
echo "built $OUT/lan_frame_cap_test"
