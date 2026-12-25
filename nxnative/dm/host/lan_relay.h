/*
 * lan_relay.h - remote-LAN relay client (REMOTE_LAN Phase 1).
 *
 * Connects the host to the nx2a-lan relay over WSS (via ws_client.c) and
 * moves game traffic as 14-byte-header frames (relay-protocol.ts). The
 * relay is the user's own Altare gateway; its protocol is fixed and this
 * client follows it exactly (control messages are UPPERCASE JSON; data
 * frames carry protocol byte 0x11 and at most 1472 payload bytes).
 *
 * Design decision (2026-12-13, coordinator's call): the relay is never
 * changed. The 1152-byte ldn_info never crosses the wire: Scan synthesizes
 * it locally from the room list, and Connect / SyncNetwork run on the
 * relay's existing SCAN / CONNECT / SYNC messages. This file therefore
 * deals in rooms and members, not in ldn_info (the synthesis lives in
 * hle_ldn.c, which owns the ldn structs).
 *
 * Threading: one background thread (relay_thread) owns the WSS connection.
 * Sync calls (create/join/scan/connect/sync) block the caller until the
 * matching reply arrives or the timeout expires; they must NOT be called
 * with hle_ldn.c's g_lmu held (lan_worker needs that lock while they wait).
 * Outbound game frames go through a pipe the relay thread polls; inbound
 * frames arrive on a second pipe the caller polls. All dm_lan_relay_*
 * functions are safe to call from the LDN threads; the P2P functions are
 * called by the hole-punch code (B-line) and the relay thread.
 *
 * Room password: never sent in the clear. CREATE sends sha1(password);
 * JOIN sends proof = sha1(sha1(password)_raw || challenge_bytes).
 */

#ifndef NX2A_LAN_RELAY_H
#define NX2A_LAN_RELAY_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Game-data frame (relay-protocol.ts): 14-byte header + UDP payload. */
#define LAN_FRAME_HEADER 14
#define LAN_FRAME_TYPE_DATA 0x01
#define LAN_FRAME_PROTO_UDP 0x11
#define LAN_MAX_UDP_PAYLOAD 1472 /* one MTU: the game's RecvFrom buffer is 1472, so a game packet can never legitimately exceed it; the 76-byte cap rejected the game's 108-byte lobby broadcast (alpha09, room QPGCY2) */
#define LAN_MAX_FRAME (LAN_FRAME_HEADER + LAN_MAX_UDP_PAYLOAD)

/* Virtual network (Appendix C.1): 10.114.0.0/16, host is always .1.
 * Addresses are compared as s_addr values (network-order bytes); use
 * htonl() on the dotted-quad value or inet_pton() to build them, never
 * a bare hex literal (0xffff0000 is the wrong byte order here). */
/* Advertise data (LDN SetAdvertiseData payload, relay-protocol.ts):
 * at most 384 bytes on the wire as lowercase hex (768 chars). */
#define LAN_MAX_ADV_BYTES 384
#define LAN_MAX_ADV_HEX (LAN_MAX_ADV_BYTES * 2)

#define LAN_MAX_MEMBERS 8
#define LAN_MAX_ROOMS 16

/* Room password: LDN passphrase (up to 64 bytes) or DM_LAN_RELAY_PASSWORD. */
#define LAN_MAX_USERNAME 24
#define LAN_ROOM_CODE_LEN 6

/* ------------------------------------------------------------------ */
/* Config                                                              */
/* ------------------------------------------------------------------ */

/* Relay mode: DM_LAN_REMOTE=1 && DM_LAN=1. */
int dm_lan_relay_on(void);
/* Packet dump gate: DM_LAN_PKT_DUMP=1 (diagnostic c-2/c-3/c-4/c-5). */
int dm_lan_pkt_dump_on(void);
/* Queue overflow accounting (diagnostic c-4): hle_socket.c calls
 * dm_lan_relay_note_queue_overflow() when the relay queue drops its
 * oldest frame; dm_lan_relay_queue_overflows() reads the count. */
void dm_lan_relay_note_queue_overflow(void);
int dm_lan_relay_queue_overflows(void);
/* This device's virtual IP (network byte order), 0 when not in a room. */
uint32_t dm_lan_relay_virtual_ip(void);
/* Always 255.255.0.0 (network byte order). */
uint32_t dm_lan_relay_virtual_mask(void);

/* Relay URL: DM_LAN_RELAY_URL, or wss://mika.go.altare.global/nx2a-lan. */
const char *dm_lan_relay_url(void);

/* ------------------------------------------------------------------ */
/* Lifecycle                                                           */
/* ------------------------------------------------------------------ */

/* Connect the WSS transport and wait for the relay's CHALLENGE. The room
 * is joined later (create/join); SCAN works without a room. Returns 0 on
 * success, -1 on error. Safe to call twice (second call is a no-op). */
int dm_lan_relay_start(void);
/* Leave the room (if any), close the connection, stop the thread. */
void dm_lan_relay_stop(void);
/* 1 when the transport is up (WSS connected, challenge received). */
int dm_lan_relay_connected(void);

/* ------------------------------------------------------------------ */
/* Rooms                                                               */
/* ------------------------------------------------------------------ */

typedef struct {
    char room_code[LAN_ROOM_CODE_LEN + 1];
    char room_name[33];
    char host[LAN_MAX_USERNAME + 1];
    int member_count;
    int max_members;
    int has_password;
    uint64_t created_at; /* ms since epoch, as the relay reports it */
    /* The host's latest advertise payload (SCAN_RESP hostAdvHex, decoded).
     * host_adv_len is 0 when the host has not advertised anything. */
    uint8_t host_adv[LAN_MAX_ADV_BYTES];
    int host_adv_len;
    /* Local-communication version the host reported on CREATE (0 when
     * the host did not report one). */
    int lc_version;
    /* The host's 16-byte session random (SCAN_RESP randomHex, decoded).
     * The game's session keys come from it, so a guest that does not
     * know it derives different keys from the host and never sends.
     * has_random is 0 when the relay did not report one. */
    uint8_t random[16];
    int has_random;
    /* The host's 16-byte network session id (SCAN_RESP sessionHex,
     * decoded). The guest must adopt the host's session verbatim (the
     * three reference LDN implementations all take it from ScanResp /
     * SyncNetwork whole). has_session is 0 when the relay did not
     * report one. */
    uint8_t session[16];
    int has_session;
} lan_room_t;

typedef struct {
    char username[LAN_MAX_USERNAME + 1];
    char virtual_ip[16]; /* dotted quad */
    int is_host;
    int online;
    /* Public endpoint the member reported for hole punching, if any. */
    char endpoint_host[65];
    int endpoint_port; /* 0 when unknown */
    /* This member's latest advertise payload (SYNC advHex, decoded).
     * adv_len is 0 when the member has not advertised anything. */
    uint8_t adv[LAN_MAX_ADV_BYTES];
    int adv_len;
    /* This member's local-communication version (SYNC / MEMBER_JOINED
     * lcVersion). 0 when the relay has not reported one. */
    int lc_version;
} lan_member_t;

/* Create a room (this device becomes host, 10.114.0.1). username/password
 * may be NULL (falls back to the LDN user name / DM_LAN_RELAY_PASSWORD).
 * room_name may be NULL (the relay names it EXE-<code>). lc_version is
 * the game's local-communication version (CreateNetwork's NetworkConfig);
 * it is sent on CREATE so guests can see it in SCAN_RESP (0 = unknown).
 * random is the host's 16-byte session random (g_info.ldn.random, from
 * arc4random_buf at CreateNetwork); it is sent on CREATE as randomHex so
 * guests can derive the same session keys (NULL = do not send it).
 * session is the host's 16-byte network session id (g_info.id.session,
 * from arc4random_buf at CreateNetwork, or the session the game passed
 * in); it is sent on CREATE as sessionHex so guests adopt it verbatim
 * (NULL = do not send it).
 * On success the room code is written to room_code_out (7 bytes incl. NUL). */
int dm_lan_relay_create(const char *username, const char *password,
                        const char *room_name, char *room_code_out,
                        int lc_version, const uint8_t *random,
                        const uint8_t *session);
/* Join a room by its 6-character code. Same username/password rules.
 * lc_version is this device's local-communication version (Connect's
 * version argument); it is sent on JOIN so the host can see it in the
 * member list (0 = unknown). */
int dm_lan_relay_join(const char *room_code, const char *username,
                      const char *password, int lc_version);
/* Leave the current room (host leaving closes the room for everyone). */
int dm_lan_relay_leave(void);
/* The room code we are in, or "" when not in a room. */
const char *dm_lan_relay_room_code(void);

/* Send our latest advertise payload to the relay (ADV, fire and forget:
 * no reply is expected). data is the LDN SetAdvertiseData payload, at
 * most LAN_MAX_ADV_BYTES; it is hex-encoded (lowercase) on the wire and
 * the relay keeps the latest one per member. Returns 0 when sent, -1
 * when the relay is not started, the transport is down, or we are not
 * in a room. Safe to call from the LDN threads (no waiter is used). */
int dm_lan_relay_advertise(const uint8_t *data, size_t len);

/* Ask the relay for its public room list. Fills at most max rooms, returns
 * the count or -1 on error. Works without being in a room. */
int dm_lan_relay_scan(lan_room_t *out, int max);
/* Ask the relay for a full snapshot of the current room's members. Fills
 * at most max members, returns the count or -1 on error. */
/* The current room's 16-byte session random (the host's, from CREATE /
 * SYNC randomHex). Copies it into out and returns 1 when known, 0 when
 * the relay has not reported one yet. The LDN layer refreshes
 * g_info.ldn.random from it, so a guest derives the same session keys
 * as the host. */
int dm_lan_relay_room_random(uint8_t out[16]);
/* The current room's 16-byte network session id (the host's, from CREATE /
 * SYNC sessionHex). Copies it into out and returns 1 when known, 0 when
 * the relay has not reported one yet. The LDN layer refreshes
 * g_info.id.session from it, so a guest adopts the host's session
 * verbatim instead of synthesising one from the room code. */
int dm_lan_relay_room_session(uint8_t out[16]);
int dm_lan_relay_sync_members(lan_member_t *out, int max);
/* Our own member entry (username + virtual IP), or -1 when not in a room. */
int dm_lan_relay_self(lan_member_t *out);

/* ------------------------------------------------------------------ */
/* Game traffic                                                        */
/* ------------------------------------------------------------------ */

/* Send one UDP packet through the relay (or directly, once P2P is up --
 * the routing decision lives here). IPs are in network byte order.
 * Returns the payload length on success, -1 on error. Never blocks the
 * caller for long: the frame is queued for the relay thread. */
int dm_lan_relay_send_udp(uint32_t src_ip, uint32_t dst_ip,
                          uint16_t src_port, uint16_t dst_port,
                          const void *data, size_t len);

/* Read end of the pipe inbound relayed frames arrive on. Add it to
 * lan_worker's poll set. Each item is a length-prefixed frame:
 * [uint16 big-endian total_len][14-byte header + payload]. Returns -1
 * when the relay is not started. */
int dm_lan_relay_recv_pipe(void);

/* Encode one game-data frame (14-byte header + payload) into out.
 * Returns the frame length, or -1 when the payload is too large. */
int dm_lan_frame_encode(uint32_t src_ip, uint32_t dst_ip,
                        uint16_t src_port, uint16_t dst_port,
                        const void *data, size_t len,
                        uint8_t *out, size_t cap);
/* Decode one frame. Returns the payload length, or -1 when the frame is
 * short, has the wrong type/protocol, or is too large. */
long dm_lan_frame_decode(const uint8_t *frame, size_t len,
                         uint32_t *src_ip, uint32_t *dst_ip,
                         uint16_t *src_port, uint16_t *dst_port,
                         const uint8_t **payload);

/* Hex helpers for the advertise payload (the relay carries it as
 * lowercase hex, at most LAN_MAX_ADV_HEX chars). dm_hex_encode writes
 * 2*len lowercase hex chars plus NUL into out (cap must hold 2*len+1)
 * and returns 0, or -1 when the data does not fit. dm_hex_decode reads
 * a hex string (either case) into out and returns the byte count, or -1
 * on an odd length, a non-hex character, or overflow. */
int dm_hex_encode(const uint8_t *data, size_t len, char *out, size_t cap);
int dm_hex_decode(const char *hex, uint8_t *out, size_t cap);

/* ------------------------------------------------------------------ */
/* P2P hole punching (B-line integration point)                       */
/*                                                                     */
/* The relay only signals: it forwards ENDPOINT / PEER_ENDPOINT /      */
/* PUNCH_OK / PUNCH_FAIL between room members and remembers each        */
/* member's public endpoint. The actual STUN probe and UDP punch        */
/* packets are the punch layer's job (stun_client.c, B-line).           */
/*                                                                     */
/* Flow: dm_lan_p2p_start() runs STUN (5 s budget), reports our public  */
/* endpoint with dm_lan_relay_report_endpoint(), and the relay thread   */
/* delivers the peer's endpoint through dm_lan_p2p_peer_endpoint().     */
/* The punch layer sends its UDP punch packets itself, then reports     */
/* the outcome with dm_lan_relay_punch_result(). Until a punch          */
/* succeeds, all game traffic goes through the relay -- the fallback    */
/* is automatic because the relay keeps forwarding either way.         */
/* ------------------------------------------------------------------ */

typedef enum {
    LAN_P2P_OFF = 0,    /* no punch attempted (relay only) */
    LAN_P2P_TRYING,     /* STUN done, punch packets in flight */
    LAN_P2P_UP,         /* direct path confirmed, game traffic goes direct */
    LAN_P2P_FAILED      /* punch failed, relay is the path for this session */
} lan_p2p_state_t;

/* Start the punch attempt toward peer_ip (a virtual IP, e.g. 10.114.0.1).
 * Arms the attempt and returns immediately: the STUN probe runs in a
 * helper thread, our endpoint is reported to the room, and the punch
 * starts once the peer's endpoint is known. Returns 0 when the attempt
 * is armed, -1 when P2P is unavailable (DM_LAN_P2P=0, no socket, or not
 * connected: the caller keeps using the relay). */
int dm_lan_p2p_start(const char *peer_ip);
/* Current punch state for peer_ip. */
lan_p2p_state_t dm_lan_p2p_state(const char *peer_ip);
/* The peer's public endpoint as the relay last reported it (0 when
 * unknown). The punch layer uses it as the punch target. */
int dm_lan_p2p_peer_endpoint(const char *peer_ip, char *host_out, size_t host_cap,
                             int *port_out);
/* Send one game UDP packet directly to the peer (only when the state is
 * LAN_P2P_UP). Returns the payload length, or -1. */
int dm_lan_p2p_send_udp(const char *peer_ip,
                        uint16_t src_port, uint16_t dst_port,
                        const void *data, size_t len);
/* Called by the punch layer for every UDP packet arriving from outside
 * the relay: returns 1 when the packet is a punch packet (consumed),
 * 0 when it is ordinary game traffic (route it normally). */
int dm_lan_p2p_on_packet(const uint8_t *data, size_t len,
                         const char *src_host, int src_port);
/* Report our public endpoint to the room (ENDPOINT). Called after STUN. */
int dm_lan_relay_report_endpoint(const char *host, int port, const char *nat_type);
/* Report a punch outcome to the peer through the relay. ok=1 sends
 * PUNCH_OK (with the measured RTT), ok=0 sends PUNCH_FAIL. */
int dm_lan_relay_punch_result(const char *peer_ip, int ok, int rtt_ms);
/* Ask the relay for a full snapshot of the current room (CONNECT_OK).
 * target_username is the peer to connect to (usually the host). On
 * success fills endpoint_host/port ("" / 0 when the peer reported none)
 * and mode ("p2p" or "relay"). Best effort: a failure leaves the relay
 * path in place. Returns 0 on success, -1 on error. */
int dm_lan_relay_connect_peer(const char *target_username,
                              char *endpoint_host, size_t host_cap,
                              int *endpoint_port, char *mode, size_t mode_cap);
/* The member list as the relay thread last saw it (no network round
 * trip). Fills at most max members, returns the count or -1 when not
 * in a room. hle_ldn.c rebuilds its nodes from this snapshot. */
int dm_lan_relay_members_snapshot(lan_member_t *out, int max);

#ifdef __cplusplus
}
#endif

#endif /* NX2A_LAN_RELAY_H */
