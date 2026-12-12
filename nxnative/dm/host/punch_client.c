// Hole-punch state machine (see punch_client.h). Pure C, no sockets, no
// threads, no extra dependencies; compiles with the NDK for
// aarch64-linux-android.
//
// Punch packet layout (plan section 4.6; the plan's "16-byte payload" does
// not add up, so the layout below is the definition both ends implement):
//   bytes 0-9:   magic "NX2A-PUNCH"
//   bytes 10-13: sender node id, big-endian u32
//   bytes 14-17: random token, big-endian u32
// Total 18 bytes. The token is per attempt and is not validated by the peer;
// it exists so punch packets are distinguishable in logs and captures.
#include "punch_client.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static const char PUNCH_MAGIC[10] = "NX2A-PUNCH";

static uint32_t random_u32(void) {
    uint32_t v = 0;
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        ssize_t n = read(fd, &v, sizeof v);
        close(fd);
        if (n == (ssize_t)sizeof v) return v;
    }
    static int seeded = 0;
    if (!seeded) {
        srand((unsigned)(time(NULL) ^ getpid()));
        seeded = 1;
    }
    return (uint32_t)rand();
}

static void peer_str(const struct punch_peer *p, char *buf, size_t cap) {
    struct in_addr a = { p->ip };
    char ip[16];
    inet_ntop(AF_INET, &a, ip, sizeof ip);
    snprintf(buf, cap, "%s:%u", ip, p->port);
}

static int build_packet(const struct punch_ctx *c, uint8_t *buf) {
    memcpy(buf, PUNCH_MAGIC, 10);
    uint32_t id = htonl(c->node_id), tok = htonl(c->token);
    memcpy(buf + 10, &id, 4);
    memcpy(buf + 14, &tok, 4);
    return PUNCH_PACKET_LEN;
}

static int send_punch(struct punch_ctx *c) {
    uint8_t pkt[PUNCH_PACKET_LEN];
    build_packet(c, pkt);
    if (!c->send) return -1;
    return c->send(c->send_ctx, pkt, sizeof pkt, c->peer.ip, c->peer.port);
}

const char *punch_state_name(enum punch_state s) {
    switch (s) {
        case PUNCH_IDLE: return "idle";
        case PUNCH_TRYING: return "trying";
        case PUNCH_DIRECT: return "direct";
        case PUNCH_RELAY: return "relay";
        default: return "unknown";
    }
}

void punch_init(struct punch_ctx *c, uint32_t node_id, punch_send_fn send, void *send_ctx) {
    memset(c, 0, sizeof *c);
    c->state = PUNCH_IDLE;
    c->node_id = node_id;
    c->send = send;
    c->send_ctx = send_ctx;
}

int punch_start(struct punch_ctx *c, uint32_t peer_ip, uint16_t peer_port, int64_t now_ms) {
    if (c->state != PUNCH_IDLE) return -1;
    c->peer.ip = peer_ip;
    c->peer.port = peer_port;
    c->peer_known = 1;
    c->token = random_u32();
    c->started_ms = now_ms;
    c->next_send_ms = now_ms;
    c->last_direct_rx_ms = now_ms;
    c->state = PUNCH_TRYING;
    char ps[24];
    peer_str(&c->peer, ps, sizeof ps);
    fprintf(stderr, "[lan] p2p punch attempt: sending to %s\n", ps);
    if (send_punch(c) == 0) c->next_send_ms = now_ms + PUNCH_INTERVAL_MS;
    return 0;
}

int punch_on_packet(struct punch_ctx *c, const void *data, size_t len,
                    uint32_t src_ip, uint16_t src_port, int64_t now_ms) {
    const uint8_t *p = data;
    if (len != PUNCH_PACKET_LEN || memcmp(p, PUNCH_MAGIC, 10) != 0) return 0;
    // A punch packet: consume it, never deliver it to the game.
    if (c->state == PUNCH_IDLE) {
        // The peer started punching before we did: learn it and go direct.
        c->peer.ip = src_ip;
        c->peer.port = src_port;
        c->peer_known = 1;
        c->last_direct_rx_ms = now_ms;
        c->state = PUNCH_DIRECT;
        char ps[24];
        peer_str(&c->peer, ps, sizeof ps);
        fprintf(stderr, "[lan] p2p punch ok: direct path to %s (peer punched first)\n", ps);
        return 1;
    }
    if (c->state == PUNCH_TRYING) {
        if (c->peer_known && (src_ip != c->peer.ip || src_port != c->peer.port)) return 1;
        c->last_direct_rx_ms = now_ms;
        c->state = PUNCH_DIRECT;
        char ps[24];
        peer_str(&c->peer, ps, sizeof ps);
        fprintf(stderr, "[lan] p2p punch ok: direct path to %s\n", ps);
        return 1;
    }
    if (c->state == PUNCH_DIRECT) {
        c->last_direct_rx_ms = now_ms;
        return 1;
    }
    return 1;   // PUNCH_RELAY: still a punch packet, still not game data
}

enum punch_state punch_tick(struct punch_ctx *c, int64_t now_ms) {
    if (c->state == PUNCH_TRYING) {
        if (now_ms - c->started_ms >= PUNCH_TIMEOUT_MS) {
            c->state = PUNCH_RELAY;
            fprintf(stderr, "[lan] p2p punch fail: timeout\n");
            fprintf(stderr, "[lan] relay fallback: using relay path\n");
            return c->state;
        }
        if (now_ms >= c->next_send_ms) {
            send_punch(c);   // a failed send is retried on the next tick
            c->next_send_ms = now_ms + PUNCH_INTERVAL_MS;
        }
    } else if (c->state == PUNCH_DIRECT) {
        if (now_ms - c->last_direct_rx_ms >= PUNCH_SILENCE_MS) {
            c->state = PUNCH_RELAY;
            fprintf(stderr, "[lan] p2p direct path silent for 10 s\n");
            fprintf(stderr, "[lan] relay fallback: using relay path\n");
        }
    }
    return c->state;
}

void punch_note_direct(struct punch_ctx *c, int64_t now_ms) {
    if (c->state == PUNCH_DIRECT) c->last_direct_rx_ms = now_ms;
}
