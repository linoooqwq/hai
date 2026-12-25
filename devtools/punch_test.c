// Standalone hole-punch state machine test: drives punch_client with a fake
// clock and a recording send callback, no sockets and no network (this VM's
// sandbox blocks UDP sendto). Build and run:
//   gcc -Wall -Wextra devtools/punch_test.c nxnative/dm/host/punch_client.c -o /tmp/punch_test
//   /tmp/punch_test
#include <stdio.h>
#include <string.h>
#include <arpa/inet.h>
#include "../nxnative/dm/host/punch_client.h"

static int fails = 0;
#define CHECK(cond, msg) do { \
    if (cond) { printf("PASS %s\n", msg); } \
    else { printf("FAIL %s\n", msg); fails++; } \
} while (0)

static int sent_count;
static uint8_t last_pkt[64];
static size_t last_len;
static uint32_t last_ip;
static uint16_t last_port;

static int record_send(void *ctx, const void *data, size_t len, uint32_t ip, uint16_t port) {
    (void)ctx;
    sent_count++;
    last_len = len < sizeof last_pkt ? len : sizeof last_pkt;
    memcpy(last_pkt, data, last_len);
    last_ip = ip;
    last_port = port;
    return 0;
}

// Build a punch packet as the peer would: magic + node id + token.
static void peer_packet(uint8_t *buf, uint32_t node_id) {
    memcpy(buf, "NX2A-PUNCH", 10);
    uint32_t id = htonl(node_id), tok = htonl(0x11223344u);
    memcpy(buf + 10, &id, 4);
    memcpy(buf + 14, &tok, 4);
}

int main(void) {
    struct punch_ctx c;
    uint8_t pkt[18];
    uint32_t peer_ip;
    inet_pton(AF_INET, "203.0.113.7", &peer_ip);

    // 1. Start sends at ~10 Hz, then times out to RELAY after 5 s.
    punch_init(&c, 0, record_send, NULL);
    CHECK(punch_start(&c, peer_ip, 54321, 0) == 0, "punch_start from idle");
    CHECK(c.state == PUNCH_TRYING, "state trying after start");
    CHECK(sent_count == 1 && last_len == 18 && last_port == 54321, "first punch sent at once");
    CHECK(memcmp(last_pkt, "NX2A-PUNCH", 10) == 0, "punch packet magic");
    uint32_t nid;
    memcpy(&nid, last_pkt + 10, 4);
    CHECK(ntohl(nid) == 0, "punch packet carries our node id 0");
    int64_t now = 0;
    while (now < 4900) { now += 100; punch_tick(&c, now); }
    CHECK(sent_count == 50, "about 10 punch packets per second");
    CHECK(punch_tick(&c, 5000) == PUNCH_RELAY, "timeout at 5 s falls back to relay");
    int sent_after_timeout = sent_count;
    punch_tick(&c, 6000);
    CHECK(sent_count == sent_after_timeout, "no more punch packets after timeout");

    // 2. A punch packet from the peer goes DIRECT and stops the sending.
    punch_init(&c, 1, record_send, NULL);
    sent_count = 0;
    punch_start(&c, peer_ip, 54321, 1000);
    peer_packet(pkt, 0);
    CHECK(punch_on_packet(&c, pkt, sizeof pkt, peer_ip, 54321, 1200) == 1, "peer punch packet consumed");
    CHECK(c.state == PUNCH_DIRECT, "peer punch packet goes direct");
    sent_count = 0;
    punch_tick(&c, 2000);
    CHECK(sent_count == 0, "no punch packets once direct");

    // 3. Non-punch packets and wrong-endpoint punch packets are not the peer.
    punch_init(&c, 1, record_send, NULL);
    punch_start(&c, peer_ip, 54321, 0);
    uint8_t game[76];
    memset(game, 0xAB, sizeof game);
    CHECK(punch_on_packet(&c, game, sizeof game, peer_ip, 54321, 100) == 0, "game data is not a punch packet");
    CHECK(c.state == PUNCH_TRYING, "game data leaves the attempt running");
    uint32_t stranger_ip;
    inet_pton(AF_INET, "198.51.100.9", &stranger_ip);
    peer_packet(pkt, 0);
    CHECK(punch_on_packet(&c, pkt, sizeof pkt, stranger_ip, 9999, 200) == 1, "stranger punch packet consumed, not delivered");
    CHECK(c.state == PUNCH_TRYING, "stranger punch packet does not go direct");

    // 4. A punch packet that arrives before punch_start learns the peer.
    punch_init(&c, 1, record_send, NULL);
    peer_packet(pkt, 0);
    CHECK(punch_on_packet(&c, pkt, sizeof pkt, peer_ip, 54321, 0) == 1, "early peer punch packet consumed");
    CHECK(c.state == PUNCH_DIRECT && c.peer_known && c.peer.ip == peer_ip, "early punch learns the peer and goes direct");

    // 5. A direct path silent for 10 s falls back to the relay.
    punch_init(&c, 1, record_send, NULL);
    punch_start(&c, peer_ip, 54321, 0);
    peer_packet(pkt, 0);
    punch_on_packet(&c, pkt, sizeof pkt, peer_ip, 54321, 500);
    punch_note_direct(&c, 500);
    CHECK(punch_tick(&c, 500 + 9999) == PUNCH_DIRECT, "direct path alive at 9.999 s of silence");
    CHECK(punch_tick(&c, 500 + 10000) == PUNCH_RELAY, "direct path silent 10 s falls back to relay");

    // 6. Direct traffic resets the silence timer.
    punch_init(&c, 1, record_send, NULL);
    punch_start(&c, peer_ip, 54321, 0);
    peer_packet(pkt, 0);
    punch_on_packet(&c, pkt, sizeof pkt, peer_ip, 54321, 500);
    punch_note_direct(&c, 9000);
    CHECK(punch_tick(&c, 18999) == PUNCH_DIRECT, "recent direct traffic keeps the path up");

    if (fails == 0) printf("ALL PUNCH TESTS PASSED\n");
    else printf("%d PUNCH TEST(S) FAILED\n", fails);
    return fails == 0 ? 0 : 1;
}
