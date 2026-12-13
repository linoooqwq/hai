/*
 * lan_random_test.c - unit test for the room-level session random plumbing.
 * The alpha11 device run showed the guest receiving lobby packets but
 * never sending: the guest's ldn.random was 16 zero bytes (from the scan
 * synthesis, never refreshed), while the host's was 16 random bytes from
 * arc4random_buf at CreateNetwork -- and the game's session keys come
 * from those 16 bytes, so the two sides derived different keys. This pins
 * the client side of the fix: build_create_msg must carry randomHex,
 * parse_rooms must read it (absent when invalid), and the room-random
 * accessor must hand it to the LDN layer. No relay is needed: the test
 * includes lan_relay.c and calls the static helpers directly.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "lan_relay.c"

static int failures = 0;
static void check(int cond, const char *what)
{
    printf("[lan_random_test] %s: %s\n", cond ? "ok" : "FAIL", what);
    fflush(stdout);
    if (!cond)
        failures++;
}

static const uint8_t TEST_RANDOM[16] = {
    0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
    0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff
};
static const char *TEST_RANDOM_HEX = "00112233445566778899aabbccddeeff";

int main(void)
{
    /* Hex encode/decode round trip (16 bytes <-> 32 chars). */
    char hex[33];
    check(dm_hex_encode(TEST_RANDOM, 16, hex, sizeof(hex)) == 0, "hex encode 16 bytes");
    check(strcmp(hex, TEST_RANDOM_HEX) == 0, "hex encode is lowercase 0011..ffee");
    uint8_t back[16];
    check(dm_hex_decode(TEST_RANDOM_HEX, back, sizeof(back)) == 16, "hex decode 32 chars -> 16 bytes");
    check(memcmp(back, TEST_RANDOM, 16) == 0, "hex round trip is byte-identical");
    /* dm_hex_decode rejects bad input. */
    check(dm_hex_decode("001122", back, sizeof(back)) != 16, "short hex does not decode to 16 bytes");
    check(dm_hex_decode("00112233445566778899aabbccddeefg", back, sizeof(back)) < 0, "non-hex char rejected");
    check(dm_hex_decode("00112233445566778899aabbccddeeff00", back, sizeof(back)) != 16, "34-char hex does not decode to 16 bytes");

    /* build_create_msg must carry randomHex when a random is given, and
     * omit it when NULL. g_challenge is the challenge the relay issued. */
    snprintf(g_challenge, sizeof(g_challenge), "%s", "AAAAAAAAAAAAAAAAAAAAAA==");
    char msg[2048];
    if (build_create_msg("Host", "0123456789abcdef0123456789abcdef01234567", "TestRoom", msg, sizeof(msg), 8317, TEST_RANDOM) != 0) {
        fprintf(stderr, "[lan_random_test] build_create_msg failed\n");
        return 1;
    }
    check(strstr(msg, "\"type\":\"CREATE\"") != NULL, "create message is a CREATE");
    check(strstr(msg, "\"lcVersion\":8317") != NULL, "create message carries lcVersion 8317");
    check(strstr(msg, "\"randomHex\":\"00112233445566778899aabbccddeeff\"") != NULL, "create message carries randomHex");
    if (build_create_msg("Host", "0123456789abcdef0123456789abcdef01234567", NULL, msg, sizeof(msg), 8317, NULL) != 0) {
        fprintf(stderr, "[lan_random_test] build_create_msg (no random) failed\n");
        return 1;
    }
    check(strstr(msg, "randomHex") == NULL, "create message without a random omits randomHex");
    check(strstr(msg, "\"lcVersion\":8317") != NULL, "create message without a random still carries lcVersion");

    /* parse_rooms must read randomHex (valid -> 16 bytes), and treat
     * anything else as absent (no garbage in the room). */
    lan_room_t rooms[4];
    const char *scan_ok = "{\"rooms\":[{\"roomCode\":\"ABCDEF\",\"roomName\":\"TestRoom\",\"host\":\"Host\",\"memberCount\":1,\"maxMembers\":8,\"hasPassword\":true,\"createdAt\":123,\"hostAdvHex\":\"\",\"lcVersion\":8317,\"randomHex\":\"00112233445566778899aabbccddeeff\"}]}";
    check(parse_rooms(scan_ok, rooms, 4) == 1, "scan with randomHex parses one room");
    check(rooms[0].has_random == 1, "room with valid randomHex has_random");
    check(memcmp(rooms[0].random, TEST_RANDOM, 16) == 0, "room random is the host's 16 bytes");
    check(rooms[0].lc_version == 8317, "room lcVersion still parses");
    const char *scan_bad = "{\"rooms\":[{\"roomCode\":\"ABCDEF\",\"host\":\"Host\",\"lcVersion\":8317,\"randomHex\":\"xyz\"}]}";
    check(parse_rooms(scan_bad, rooms, 4) == 1, "scan with bad randomHex still parses one room");
    check(rooms[0].has_random == 0, "room with bad randomHex has no random");
    const char *scan_none = "{\"rooms\":[{\"roomCode\":\"ABCDEF\",\"host\":\"Host\",\"lcVersion\":8317}]}";
    check(parse_rooms(scan_none, rooms, 4) == 1, "scan without randomHex parses one room");
    check(rooms[0].has_random == 0, "room without randomHex has no random");

    /* The room-random accessor: unknown until set, then the 16 bytes.
     * A bad hex is ignored and keeps the previous value. */
    uint8_t out[16];
    check(dm_lan_relay_room_random(out) == 0, "room random unknown before any SYNC");
    check(room_random_set("00112233445566778899aabbccddeeff") == 1, "room_random_set accepts valid hex");
    check(dm_lan_relay_room_random(out) == 1, "room random known after set");
    check(memcmp(out, TEST_RANDOM, 16) == 0, "room random accessor returns the 16 bytes");
    check(room_random_set("xyz") == 0, "room_random_set rejects bad hex");
    check(dm_lan_relay_room_random(out) == 1 && memcmp(out, TEST_RANDOM, 16) == 0, "bad hex keeps the previous random");
    check(room_random_set(NULL) == 0, "room_random_set rejects NULL");

    if (failures) {
        fprintf(stderr, "[lan_random_test] %d failure(s)\n", failures);
        return 1;
    }
    printf("[lan_random_test] all OK\n");
    return 0;
}
