#!/bin/bash
# Linux-native build of lan_lcver_test.c. The test includes lan_relay.c
# directly (to reach the static build_join_msg / parse_member_obj), so
# lan_relay.c is NOT also compiled on the command line.
# Usage: bash devtools/lan_lcver_test_build.sh [outdir]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
DM="$ROOT/nxnative/dm"
gcc -O2 -Wall -Wextra -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  -I"$DM/third_party/mbedtls/include" -I"$DM/third_party/mbedtls" \
  -I"$DM/host" \
  "$ROOT/devtools/lan_lcver_test.c" \
  "$DM/host/ws_client.c" \
  "$DM/host/stun_client.c" \
  "$DM/host/punch_client.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/lan_lcver_test" -lm -lpthread
echo "built $OUT/lan_lcver_test"
