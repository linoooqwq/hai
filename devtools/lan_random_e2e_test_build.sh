#!/bin/bash
# Linux-native build of lan_random_e2e_test.c: the LDN/socket sources
# are #included by the test (so it can call their static functions), and
# the relay client + MbedTLS are linked as in lan_relay_test_build.sh.
# Needs /tmp/gen/game_profile.h (regenerate after a VM restart with:
# python3 nxnative/dm/games/game.py header 0100000000010000 /tmp/gen/game_profile.h).
# Usage: bash devtools/lan_random_e2e_test_build.sh [outdir]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-/tmp/ws_test_out}"
mkdir -p "$OUT"
DM="$ROOT/nxnative/dm"
gcc -O2 -w -DMBEDTLS_CONFIG_FILE='"mbedtls_nx2a.h"' \
  -I"$DM/third_party/mbedtls/include" -I"$DM/third_party/mbedtls" \
  -I"$DM/host" -I/tmp/gen \
  "$ROOT/devtools/lan_random_e2e_test.c" \
  "$DM/host/lan_relay.c" \
  "$DM/host/ws_client.c" \
  "$DM/host/stun_client.c" \
  "$DM/host/punch_client.c" \
  "$DM"/third_party/mbedtls/library/*.c \
  -o "$OUT/lan_random_e2e_test" -lm -lpthread
echo "built $OUT/lan_random_e2e_test"
