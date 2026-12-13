// Hole-punch state machine for P2P-first remote LAN (REMOTE_LAN_PHASE1_PLAN.md
// sections 1.2 and 4.6). Pure C, no sockets of its own: the caller owns the UDP
// socket (the game's socket, so the NAT mapping already exists) and passes a
// send callback; the caller also feeds it every datagram that arrives on that
// socket, and it says whether the datagram was a punch packet (consume it) or
// game data (deliver it to the game). Time is injected (milliseconds), so the
// whole machine is unit-testable without a network.
//
// Flow: punch_start() on the peer endpoint learned from the relay, then
// punch_tick() sends one punch packet every 100 ms. The first punch packet
// from the peer's public endpoint declares success (PUNCH_DIRECT). After
// 5000 ms with no punch packet, the punch has failed (PUNCH_RELAY) and all
// traffic goes through the relay. A direct path that goes silent for 10 s
// falls back to the relay mid-session; the caller reports direct game
// traffic with punch_note_direct().
#pragma once

#include <stddef.h>
#include <stdint.h>

enum punch_state {
    PUNCH_IDLE = 0,    // no punch attempt running
    PUNCH_TRYING,       // sending punch packets, waiting for the peer's
    PUNCH_DIRECT,       // punch succeeded: game traffic goes peer-to-peer
    PUNCH_RELAY         // punch failed or the direct path went silent: use the relay
};

// Punch timing (plan sections 1.2, 4.6, 6.6-6.7).
#define PUNCH_TIMEOUT_MS 5000   // give up and fall back to the relay
#define PUNCH_INTERVAL_MS 100   // ~10 punch packets per second
#define PUNCH_SILENCE_MS 10000  // direct path silent this long: fall back
#define PUNCH_PACKET_LEN 18     // "NX2A-PUNCH" (10) + node id (4) + token (4)

// One endpoint: ip in network byte order, port in host byte order
// (same convention as stun_client.h).
struct punch_peer {
    uint32_t ip;
    uint16_t port;
};

// Send one datagram to ip:port (same convention as punch_peer). Implemented
// by the caller, usually a sendto() on the game's UDP socket. Returns 0 on
// success, -1 on error.
typedef int (*punch_send_fn)(void *ctx, const void *data, size_t len,
                             uint32_t ip, uint16_t port);

struct punch_ctx {
    enum punch_state state;
    uint32_t node_id;              // our node id (0 = host), in the punch packet
    uint32_t token;                // random per attempt, in the punch packet
    struct punch_peer peer;        // the peer's public endpoint
    int peer_known;                // peer endpoint set (by punch_start or a punch packet)
    int64_t started_ms;            // when the current attempt started
    int64_t next_send_ms;          // when the next punch packet goes out
    int64_t last_direct_rx_ms;     // last direct traffic from the peer
    punch_send_fn send;            // caller-provided datagram send
    void *send_ctx;
};

const char *punch_state_name(enum punch_state s);

// Set up the context. node_id is our LDN node id; send is called for every
// punch packet. No network activity happens here.
void punch_init(struct punch_ctx *c, uint32_t node_id, punch_send_fn send, void *send_ctx);

// Start punching the peer's public endpoint at now_ms. Sends the first punch
// packet at once. Only from PUNCH_IDLE; returns 0 on success, -1 otherwise.
int punch_start(struct punch_ctx *c, uint32_t peer_ip, uint16_t peer_port, int64_t now_ms);

// Feed one datagram that arrived on the game socket. Returns 1 when it was a
// punch packet (consume it, do not deliver it to the game), 0 when it is not
// a punch packet (deliver it as game data). A punch packet from the peer
// moves TRYING to DIRECT; one that arrives before punch_start() learns the
// peer from its source address and goes DIRECT.
int punch_on_packet(struct punch_ctx *c, const void *data, size_t len,
                    uint32_t src_ip, uint16_t src_port, int64_t now_ms);

// Drive the machine at now_ms: sends punch packets at PUNCH_INTERVAL_MS
// while TRYING, times out to PUNCH_RELAY after PUNCH_TIMEOUT_MS, and falls
// back to PUNCH_RELAY when DIRECT goes silent for PUNCH_SILENCE_MS.
// Returns the current state. Call it regularly (e.g. from lan_worker).
enum punch_state punch_tick(struct punch_ctx *c, int64_t now_ms);

// Report direct game traffic received from the peer (resets the silence
// timer). Call it for every game datagram that arrived over the direct path.
void punch_note_direct(struct punch_ctx *c, int64_t now_ms);
