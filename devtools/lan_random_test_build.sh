#!/bin/bash
# Linux-native build of lan_random_test.c. The test includes lan_relay.c
# directly (to reach the static build_create_msg / parse_rooms /
# room_random_set), so lan_relay.c is NOT also compiled on the command line.
# Usage: bash devtools/lan_random_test_build.sh [outdir]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
DM="$ROOT/nxnative/dm"
gcc -O2 -Wall -Wextra -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  -I"$DM/third_party/mbedtls/include" -I"$DM/third_party/mbedtls" \
  -I"$DM/host" \
  "$ROOT/devtools/lan_random_test.c" \
  "$DM/host/ws_client.c" \
  "$DM/host/stun_client.c" \
  "$DM/host/punch_client.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/lan_random_test" -lm -lpthread
echo "built $OUT/lan_random_test"
