/*
 * lan_hex_test.c - unit tests for dm_hex_encode / dm_hex_decode (the
 * advertise-payload hex codec in lan_relay.c). The relay carries
 * advertise data as lowercase hex, at most 768 chars (384 bytes);
 * the decoder accepts either case, matching the server's isAdvHex.
 * Exit code 0 when every check passes; prints "pass/total".
 */

#include <stdio.h>
#include <string.h>

#include "lan_relay.h"

static int passed, total;

#define CHECK(cond) do { \
    total++; \
    if (cond) passed++; \
    else fprintf(stderr, "[lan_hex_test] FAIL line %d: %s\n", __LINE__, #cond); \
} while (0)

int main(void)
{
    /* Known vector. */
    uint8_t v[] = {0x00, 0x01, 0x0a, 0xff, 0x37, 0x72};
    char hex[32];
    CHECK(dm_hex_encode(v, sizeof(v), hex, sizeof(hex)) == 0);
    CHECK(strcmp(hex, "00010aff3772") == 0);

    /* Round trip of every byte value. */
    uint8_t all[256];
    for (int i = 0; i < 256; i++)
        all[i] = (uint8_t) i;
    char big[513];
    CHECK(dm_hex_encode(all, sizeof(all), big, sizeof(big)) == 0);
    uint8_t back[256];
    CHECK(dm_hex_decode(big, back, sizeof(back)) == 256);
    CHECK(memcmp(all, back, 256) == 0);

    /* Empty payload: empty hex, decodes to 0 bytes. */
    char empty[1];
    CHECK(dm_hex_encode(NULL, 0, empty, sizeof(empty)) == 0);
    CHECK(strcmp(empty, "") == 0);
    CHECK(dm_hex_decode("", back, sizeof(back)) == 0);

    /* The decoder accepts uppercase hex too. */
    CHECK(dm_hex_decode("00010AFF3772", back, sizeof(back)) == 6);
    CHECK(memcmp(v, back, 6) == 0);

    /* Odd length and non-hex characters are rejected. */
    CHECK(dm_hex_decode("abc", back, sizeof(back)) < 0);
    CHECK(dm_hex_decode("zz", back, sizeof(back)) < 0);
    CHECK(dm_hex_decode("0g", back, sizeof(back)) < 0);

    /* Capacity: the full 384-byte payload (768 hex chars) fits; one
     * byte more does not. */
    uint8_t max[LAN_MAX_ADV_BYTES];
    memset(max, 0x5a, sizeof(max));
    char max_hex[LAN_MAX_ADV_HEX + 1];
    CHECK(dm_hex_encode(max, sizeof(max), max_hex, sizeof(max_hex)) == 0);
    CHECK(strlen(max_hex) == LAN_MAX_ADV_HEX);
    uint8_t back_max[LAN_MAX_ADV_BYTES];
    CHECK(dm_hex_decode(max_hex, back_max, sizeof(back_max)) == LAN_MAX_ADV_BYTES);
    CHECK(memcmp(max, back_max, sizeof(max)) == 0);
    char small[4];
    CHECK(dm_hex_encode(v, sizeof(v), small, sizeof(small)) < 0);
    CHECK(dm_hex_decode(max_hex, back, 10) < 0);

    printf("[lan_hex_test] %d/%d passed\n", passed, total);
    return (passed == total) ? 0 : 1;
}
