/*
 * lan_relay.c - remote-LAN relay client (REMOTE_LAN Phase 1).
 *
 * Talks to the nx2a-lan relay (relay-protocol.ts) over WSS via ws_client.c.
 * The relay is fixed: this client follows its protocol exactly and never
 * asks it to change. The 1152-byte ldn_info never crosses the wire (see
 * lan_relay.h); this file deals in rooms, members and 14-byte game frames.
 *
 * One background thread owns the WSS connection. Sync calls block the
 * caller on a condition variable until the matching reply arrives; game
 * traffic flows through two pipes (outbound: caller -> thread, inbound:
 * thread -> lan_worker's poll set). All ws_send calls go through one
 * mutex: MbedTLS cannot take concurrent writes on one connection.
 */

#define _GNU_SOURCE /* pthread_setname_np, usleep */

#include "lan_relay.h"
#include "ws_client.h"
#include "stun_client.h"
#include "punch_client.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <stdint.h>
#include <stdbool.h>
#include <time.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <arpa/inet.h>
#include <sys/socket.h>

#include "mbedtls/sha1.h"
#include "mbedtls/base64.h"

#define LAN_LOG(...) do { fprintf(stderr, "[lan_relay] %9.3fs ", lan_log_elapsed()); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LAN_RELAY_DEFAULT_URL "wss://mika.go.altare.global/nx2a-lan"
#define LAN_HEARTBEAT_MS 10000
/* Periodic member sync (alpha19): the server pushes a SYNC on ADV, but a
 * missed push (or a server that predates the push) would leave the guest's
 * member table — and its g_info.adv — frozen at join time. Poll while in a
 * room so the table tracks every re-advertise within one interval. */
#define LAN_SYNC_POLL_MS 2000
#define LAN_SILENCE_LIMIT_MS 30000
#define LAN_RECONNECT_DELAY_MS 2000
#define LAN_SYNC_TIMEOUT_MS 5000
#define LAN_CONNECT_TIMEOUT_MS 10000

static int64_t lan_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* Seconds since the relay started, for LAN_LOG (diagnostic c-4): main.c's
 * dm_log_elapsed() is the same clock the [dm] LOG macro uses, but it is
 * not linkable from the standalone test harnesses (they do not link
 * main.c), so the relay keeps its own zero, set lazily on first use
 * (the race on first use is benign: two threads set nearly the same
 * value, and the result is only a log timestamp). */
static int64_t g_log_t0_ms;
static double lan_log_elapsed(void)
{
    if (g_log_t0_ms == 0)
        g_log_t0_ms = lan_now_ms();
    return (lan_now_ms() - g_log_t0_ms) / 1000.0;
}

/* Config                                                              */
/* ------------------------------------------------------------------ */

int dm_lan_relay_on(void)
{
    static int on = -1;
    if (on < 0) {
        const char *remote = getenv("DM_LAN_REMOTE");
        const char *lan = getenv("DM_LAN");
        on = remote && *remote == '1' && lan && *lan == '1';
        if (on)
            LAN_LOG("remote play over the relay is on (DM_LAN_REMOTE=1)");
    }
    return on;
}

/* Packet dump on/off switch: DM_LAN_PKT_DUMP=1 logs one line per relay
 * frame in and out (PIPE IN / WS OUT, diagnostic c-2). Default off.
 * Read once, like dm_lan_relay_on(). */
static int dm_lan_pkt_dump(void)
{
    static int on = -1;
    if (on < 0) {
        const char *e = getenv("DM_LAN_PKT_DUMP");
        on = e && *e == '1';
        if (on)
            LAN_LOG("packet dump is on (DM_LAN_PKT_DUMP=1)");
    }
    return on;
}

/* Public gate for the packet dump (diagnostic c-2/c-3/c-4/c-5): hle_ldn.c
 * (c-5) and hle_socket.c read it through here; the static helper above
 * stays private to this file. */
int dm_lan_pkt_dump_on(void)
{
    return dm_lan_pkt_dump();
}

/* Relay queue overflows (diagnostic c-4): hle_socket.c's
 * dm_lan_relay_deliver drops the oldest frame when the 32-item queue is
 * full; it reports each drop here so the shutdown summary can print the
 * count. The counter lives here (not in hle_socket.c) so the test
 * harnesses, which do not link hle_socket.c, still link. */
static _Atomic int g_queue_overflows;

void dm_lan_relay_note_queue_overflow(void)
{
    g_queue_overflows++;
}

int dm_lan_relay_queue_overflows(void)
{
    return g_queue_overflows;
}

const char *dm_lan_relay_url(void)
{
    const char *u = getenv("DM_LAN_RELAY_URL");
    return u && *u ? u : LAN_RELAY_DEFAULT_URL;
}

uint32_t dm_lan_relay_virtual_mask(void)
{
    /* 255.255.0.0 as an s_addr value (network-order bytes); computed at
     * runtime so the byte order is right on any host. */
    struct in_addr m;
    if (inet_pton(AF_INET, "255.255.0.0", &m) != 1)
        return 0;
    return m.s_addr;
}

/* ------------------------------------------------------------------ */
/* Minimal JSON: build with snprintf, parse by key lookup. The relay   */
/* only ever sends the dozen message shapes in relay-protocol.ts, so  */
/* a small strict reader is enough; nothing here is a general parser. */
/* ------------------------------------------------------------------ */

/* Append a JSON-escaped string (with quotes) to a buffer. */
static int json_esc_append(char *dst, size_t cap, size_t *pos, const char *s)
{
    if (*pos + 1 >= cap)
        return -1;
    dst[(*pos)++] = '"';
    for (const unsigned char *p = (const unsigned char *) s; *p; p++) {
        const char *e = NULL;
        char tmp[8];
        if (*p == '"')
            e = "\\\"";
        else if (*p == '\\')
            e = "\\\\";
        else if (*p == '\n')
            e = "\\n";
        else if (*p == '\r')
            e = "\\r";
        else if (*p == '\t')
            e = "\\t";
        else if (*p < 0x20) {
            snprintf(tmp, sizeof(tmp), "\\u%04x", *p);
            e = tmp;
        }
        if (e) {
            size_t n = strlen(e);
            if (*pos + n >= cap)
                return -1;
            memcpy(dst + *pos, e, n);
            *pos += n;
        } else {
            if (*pos + 1 >= cap)
                return -1;
            dst[(*pos)++] = (char) *p;
        }
    }
    if (*pos + 1 >= cap)
        return -1;
    dst[(*pos)++] = '"';
    dst[*pos] = '\0';
    return 0;
}

/* Find "key" and read the string value that follows it. Returns 0. */
static int json_get_str(const char *text, const char *key, char *buf, size_t cap)
{
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(text, pat);
    if (!p)
        return -1;
    p = strchr(p + strlen(pat), ':');
    if (!p)
        return -1;
    p++;
    while (*p == ' ' || *p == '\t')
        p++;
    if (*p != '"')
        return -1;
    p++;
    size_t n = 0;
    while (*p && *p != '"') {
        char ch = *p;
        if (ch == '\\' && p[1]) {
            p++;
            switch (*p) {
            case 'n': ch = '\n'; break;
            case 'r': ch = '\r'; break;
            case 't': ch = '\t'; break;
            case 'u':
                /* Relay usernames and room names never contain \u escapes;
                 * keep the escape verbatim rather than mis-decoding it. */
                if (n + 6 >= cap)
                    return -1;
                memcpy(buf + n, "\\u", 2);
                n += 2;
                p++;
                for (int i = 0; i < 4 && *p; i++)
                    buf[n++] = *p++;
                p--;
                ch = 0;
                break;
            default: ch = *p; break;
            }
        }
        if (ch) {
            if (n + 1 >= cap)
                return -1;
            buf[n++] = ch;
        }
        p++;
    }
    if (*p != '"')
        return -1;
    buf[n] = '\0';
    return 0;
}

/* Find "key" and read the integer value that follows it. Returns 0. */
static int json_get_int(const char *text, const char *key, long long *out)
{
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(text, pat);
    if (!p)
        return -1;
    p = strchr(p + strlen(pat), ':');
    if (!p)
        return -1;
    char *end = NULL;
    long long v = strtoll(p + 1, &end, 10);
    if (end == p + 1)
        return -1;
    *out = v;
    return 0;
}

/* Find "key" and read the boolean value that follows it. Returns 0. */
static int json_get_bool(const char *text, const char *key, int *out)
{
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(text, pat);
    if (!p)
        return -1;
    p = strchr(p + strlen(pat), ':');
    if (!p)
        return -1;
    p++;
    while (*p == ' ' || *p == '\t')
        p++;
    if (strncmp(p, "true", 4) == 0) {
        *out = 1;
        return 0;
    }
    if (strncmp(p, "false", 5) == 0) {
        *out = 0;
        return 0;
    }
    return -1;
}

/* Locate the array under "key": returns the pointer just past '[' and the
 * pointer to the matching ']' (brace-aware), or NULL when absent. */
static const char *json_array_span(const char *text, const char *key, const char **end_out)
{
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(text, pat);
    if (!p)
        return NULL;
    p = strchr(p + strlen(pat), '[');
    if (!p)
        return NULL;
    p++;
    int depth = 1;
    const char *q = p;
    while (*q) {
        if (*q == '[' || *q == '{')
            depth++;
        else if (*q == ']' || *q == '}') {
            depth--;
            if (depth == 0) {
                *end_out = q;
                return p;
            }
        } else if (*q == '"') {
            q++;
            while (*q && *q != '"') {
                if (*q == '\\' && q[1])
                    q++;
                q++;
            }
        }
        q++;
    }
    return NULL;
}

/* Copy the next top-level {...} object out of an array span into buf.
 * *cursor is advanced past the object. Returns 0, or -1 when none left. */
static int json_next_object(const char **cursor, const char *end, char *buf, size_t cap)
{
    const char *p = *cursor;
    while (p < end && *p != '{')
        p++;
    if (p >= end || *p != '{')
        return -1;
    int depth = 0;
    const char *q = p;
    while (q < end) {
        if (*q == '{')
            depth++;
        else if (*q == '}') {
            depth--;
            if (depth == 0) {
                q++;
                break;
            }
        } else if (*q == '"') {
            q++;
            while (q < end && *q != '"') {
                if (*q == '\\' && q + 1 < end)
                    q++;
                q++;
            }
        }
        q++;
    }
    if (depth != 0)
        return -1;
    size_t n = (size_t) (q - p);
    if (n >= cap)
        return -1;
    memcpy(buf, p, n);
    buf[n] = '\0';
    *cursor = q;
    return 0;
}

/* ------------------------------------------------------------------ */
/* Auth: sha1(password) and proof = sha1(sha1(password)_raw || challenge) */
/* ------------------------------------------------------------------ */

static void sha1_hex(const unsigned char *data, size_t len, char out[41])
{
    unsigned char digest[20];
    mbedtls_sha1(data, len, digest);
    static const char hexd[] = "0123456789abcdef";
    for (int i = 0; i < 20; i++) {
        out[i * 2] = hexd[digest[i] >> 4];
        out[i * 2 + 1] = hexd[digest[i] & 0xf];
    }
    out[40] = '\0';
}

static void sha1_raw(const unsigned char *data, size_t len, unsigned char out[20])
{
    mbedtls_sha1(data, len, out);
}

/* ------------------------------------------------------------------ */
/* Hex codec for the advertise payload (relay-protocol.ts: the relay   */
/* carries advertise data as lowercase hex, at most 768 chars). The    */
/* decoder accepts either case, matching the server's isAdvHex.        */
/* ------------------------------------------------------------------ */

int dm_hex_encode(const uint8_t *data, size_t len, char *out, size_t cap)
{
    if (2 * len + 1 > cap)
        return -1;
    static const char hexd[] = "0123456789abcdef";
    for (size_t i = 0; i < len; i++) {
        out[i * 2] = hexd[data[i] >> 4];
        out[i * 2 + 1] = hexd[data[i] & 0xf];
    }
    out[2 * len] = '\0';
    return 0;
}

int dm_hex_decode(const char *hex, uint8_t *out, size_t cap)
{
    size_t n = strlen(hex);
    if (n % 2 != 0 || n / 2 > cap)
        return -1;
    for (size_t i = 0; i < n / 2; i++) {
        int hi = -1, lo = -1;
        char a = hex[i * 2], b = hex[i * 2 + 1];
        if (a >= '0' && a <= '9') hi = a - '0';
        else if (a >= 'a' && a <= 'f') hi = a - 'a' + 10;
        else if (a >= 'A' && a <= 'F') hi = a - 'A' + 10;
        if (b >= '0' && b <= '9') lo = b - '0';
        else if (b >= 'a' && b <= 'f') lo = b - 'a' + 10;
        else if (b >= 'A' && b <= 'F') lo = b - 'A' + 10;
        if (hi < 0 || lo < 0)
            return -1;
        out[i] = (uint8_t) ((hi << 4) | lo);
    }
    return (int) (n / 2);
}

/* ------------------------------------------------------------------ */
/* Game-data frame codec (relay-protocol.ts: 14-byte header)          */
/* ------------------------------------------------------------------ */

int dm_lan_frame_encode(uint32_t src_ip, uint32_t dst_ip,
                        uint16_t src_port, uint16_t dst_port,
                        const void *data, size_t len,
                        uint8_t *out, size_t cap)
{
    if (len > LAN_MAX_UDP_PAYLOAD)
        return -1;
    if (cap < LAN_FRAME_HEADER + len)
        return -1;
    out[0] = LAN_FRAME_TYPE_DATA;
    out[1] = LAN_FRAME_PROTO_UDP;
    memcpy(out + 2, &src_ip, 4);
    memcpy(out + 6, &dst_ip, 4);
    out[10] = (uint8_t) ((src_port >> 8) & 0xff);
    out[11] = (uint8_t) (src_port & 0xff);
    out[12] = (uint8_t) ((dst_port >> 8) & 0xff);
    out[13] = (uint8_t) (dst_port & 0xff);
    if (len)
        memcpy(out + LAN_FRAME_HEADER, data, len);
    return (int) (LAN_FRAME_HEADER + len);
}

long dm_lan_frame_decode(const uint8_t *frame, size_t len,
                         uint32_t *src_ip, uint32_t *dst_ip,
                         uint16_t *src_port, uint16_t *dst_port,
                         const uint8_t **payload)
{
    if (len < LAN_FRAME_HEADER)
        return -1;
    if (frame[0] != LAN_FRAME_TYPE_DATA || frame[1] != LAN_FRAME_PROTO_UDP)
        return -1;
    size_t plen = len - LAN_FRAME_HEADER;
    if (plen > LAN_MAX_UDP_PAYLOAD)
        return -1;
    if (src_ip)
        memcpy(src_ip, frame + 2, 4);
    if (dst_ip)
        memcpy(dst_ip, frame + 6, 4);
    if (src_port)
        *src_port = (uint16_t) ((frame[10] << 8) | frame[11]);
    if (dst_port)
        *dst_port = (uint16_t) ((frame[12] << 8) | frame[13]);
    if (payload)
        *payload = frame + LAN_FRAME_HEADER;
    return (long) plen;
}

/* ------------------------------------------------------------------ */
/* State                                                               */
/* ------------------------------------------------------------------ */

typedef struct {
    char username[LAN_MAX_USERNAME + 1];
    char virtual_ip[16];
    int is_host;
    int online;
    char endpoint_host[65];
    int endpoint_port;
    char nat_type[33];
    /* This member's latest advertise payload (SYNC advHex, decoded). */
    uint8_t adv[LAN_MAX_ADV_BYTES];
    int adv_len;
    /* This member's local-communication version (SYNC / MEMBER_JOINED
     * lcVersion). 0 when the relay has not reported one. */
    int lc_version;
} member_state_t;

typedef struct {
    int active;
    char want[16]; /* CREATE_OK, JOIN_OK, SCAN_RESP, CONNECT_OK, SYNC */
    int done;
    int result; /* 0 ok, -1 error */
    char fail_code[32];
    lan_room_t rooms[LAN_MAX_ROOMS];
    int n_rooms;
    lan_member_t members[LAN_MAX_MEMBERS];
    int n_members;
    char room_code[8];
    char virtual_ip[16];
    char target_host[65];
    int target_port;
    char mode[8];
} waiter_t;

typedef struct {
    char peer_ip[16];
    lan_p2p_state_t state;
    char endpoint_host[65];
    int endpoint_port;
    int rtt_ms;
    char mode[8]; /* "p2p" or "relay", as the relay last reported it */
    struct punch_ctx punch; /* hole-punch machine for this peer (B-line) */
    int punch_inited;       /* punch ctx initialized */
} p2p_peer_t;

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cond = PTHREAD_COND_INITIALIZER;
static pthread_mutex_t g_send_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_t g_thread;
static _Atomic int g_running;
static _Atomic int g_started;
static int g_ws = -1;
static int g_transport_up;
static int g_start_result; /* 0 ok, -1 failed */
static int g_start_done;
static int g_in_room;
static char g_room_code[8];
static char g_username[LAN_MAX_USERNAME + 1];
static char g_password[65];
/* Our lc_version as sent on JOIN, kept for the reconnect re-JOIN. */
static int g_lc_version;
/* The current room's 16-byte session random (the host's, from CREATE /
 * SYNC randomHex). g_room_random_known is 0 until the relay reports one. */
static uint8_t g_room_random[16];
static int g_room_random_known;
/* The current room's 16-byte network session id (the host's, from CREATE /
 * SYNC sessionHex). g_room_session_known is 0 until the relay reports one. */
static uint8_t g_room_session[16];
static int g_room_session_known;
static char g_challenge[512];
static int64_t g_challenge_at_ms;
static char g_virtual_ip[16];
static uint32_t g_virtual_ip_nbo;
static member_state_t g_members[LAN_MAX_MEMBERS];
static int g_n_members;
static int g_pipe_in[2];  /* thread -> lan_worker (read end is polled) */
static int g_pipe_out[2]; /* caller -> relay thread */
static waiter_t g_waiter;
static int64_t g_last_seen_ms;
static int g_seq;
static p2p_peer_t g_peers[LAN_MAX_MEMBERS];
static _Atomic int g_frames_dropped;

/* P2P hole punching (B-line): one UDP socket for STUN, punch packets and
 * direct game frames -- they must all leave from the same local port, or
 * the router hands them different public mappings. The socket is created
 * when the first punch attempt is armed and polled by the relay thread
 * once STUN is done (while the STUN helper owns recvfrom on it, the relay
 * thread must not steal its responses). */
static int g_p2p_fd = -1;
static char g_our_endpoint_host[65]; /* our public endpoint, once STUN succeeds */
static int g_our_endpoint_port;
static char g_our_nat[32];
static int g_stun_started;           /* STUN helper thread spawned */
static int g_stun_done;              /* STUN finished (success or failure) */
static int g_p2p_unavailable;        /* STUN failed or symmetric NAT: relay only */
static unsigned g_stun_gen;          /* STUN generation: a stale helper's result is dropped */
/* Punch packets that arrived before their sender's PEER_ENDPOINT did:
 * the peer already proved the path, so the attempt goes direct at once. */
static struct {
    char host[65];
    int port;
    int64_t at_ms;
} g_pending_punch[LAN_MAX_MEMBERS];

/* Store the current room's session random from its 32-char hex form
 * (CREATE / SYNC randomHex). Returns 1 when the hex is valid (exactly
 * 32 hex chars decoding to 16 bytes), 0 when it is not: a bad value is
 * ignored, the previous random (if any) is kept, and no bad data ever
 * reaches g_info. g_mu held. */
static int room_random_set(const char *hex)
{
    if (!hex)
        return 0;
    uint8_t buf[16];
    if (dm_hex_decode(hex, buf, sizeof(buf)) != 16)
        return 0;
    memcpy(g_room_random, buf, sizeof(g_room_random));
    g_room_random_known = 1;
    return 1;
}

/* The current room's 16-byte session random (the host's, from CREATE /
 * SYNC randomHex). Copies it into out and returns 1 when known, 0 when
 * the relay has not reported one yet. The LDN layer refreshes
 * g_info.ldn.random from it, so a guest derives the same session keys
 * as the host. */
int dm_lan_relay_room_random(uint8_t out[16])
{
    pthread_mutex_lock(&g_mu);
    int known = g_room_random_known;
    if (known)
        memcpy(out, g_room_random, 16);
    pthread_mutex_unlock(&g_mu);
    return known;
}

/* Store the current room's network session id from its 32-char hex form
 * (CREATE / SYNC sessionHex). Returns 1 when the hex is valid (exactly
 * 32 hex chars decoding to 16 bytes), 0 when it is not: a bad value is
 * ignored, the previous session (if any) is kept, and no bad data ever
 * reaches g_info. g_mu held. */
static int room_session_set(const char *hex)
{
    if (!hex)
        return 0;
    uint8_t buf[16];
    if (dm_hex_decode(hex, buf, sizeof(buf)) != 16)
        return 0;
    memcpy(g_room_session, buf, sizeof(g_room_session));
    g_room_session_known = 1;
    return 1;
}

/* The current room's 16-byte network session id (the host's, from CREATE /
 * SYNC sessionHex). Copies it into out and returns 1 when known, 0 when
 * the relay has not reported one yet. The LDN layer refreshes
 * g_info.id.session from it, so a guest adopts the host's session
 * verbatim instead of synthesising one from the room code. */
int dm_lan_relay_room_session(uint8_t out[16])
{
    pthread_mutex_lock(&g_mu);
    int known = g_room_session_known;
    if (known)
        memcpy(out, g_room_session, 16);
    pthread_mutex_unlock(&g_mu);
    return known;
}

/* P2P helpers (implemented at the end of this file). */
static int dm_lan_p2p_enabled(void);
static int p2p_send_cb(void *ctx, const void *data, size_t len, uint32_t ip, uint16_t port);
static int p2p_ensure_socket_locked(void);
static void p2p_kick_stun_locked(void);
static void maybe_start_punch_locked(p2p_peer_t *peer);
static void p2p_reset_locked(void);
static void p2p_drain_socket(void);
static void p2p_tick_all(void);
static p2p_peer_t *peer_find_by_endpoint(const char *host, int port);
static int peer_endpoint_locked(p2p_peer_t *peer, char *host_out, size_t host_cap,
                                int *port_out);

static void set_nonblock(int fd)
{
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0)
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

/* All ws_send calls go through this mutex: MbedTLS cannot take
 * concurrent writes on one connection. */
static int relay_send_ws(int type, const void *data, size_t len)
{
    pthread_mutex_lock(&g_send_mu);
    int ws = g_ws;
    int r = (ws < 0) ? -1 : ws_send(ws, type, data, len);
    pthread_mutex_unlock(&g_send_mu);
    return r;
}

static int relay_send_text(const char *text)
{
    return relay_send_ws(WS_TEXT, text, strlen(text));
}

/* ------------------------------------------------------------------ */
/* JSON object helpers for the nested endpoint/members shapes          */
/* ------------------------------------------------------------------ */

/* Copy the balanced {...} object under "key" into buf. Returns 0. */
static int json_object_span(const char *text, const char *key, char *buf, size_t cap)
{
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(text, pat);
    if (!p)
        return -1;
    p = strchr(p + strlen(pat), ':');
    if (!p)
        return -1;
    p++;
    while (*p == ' ' || *p == '\t')
        p++;
    if (*p != '{')
        return -1;
    int depth = 0;
    const char *q = p;
    while (*q) {
        if (*q == '{')
            depth++;
        else if (*q == '}') {
            depth--;
            if (depth == 0) {
                q++;
                break;
            }
        } else if (*q == '"') {
            q++;
            while (*q && *q != '"') {
                if (*q == '\\' && q[1])
                    q++;
                q++;
            }
        }
        q++;
    }
    if (depth != 0)
        return -1;
    size_t n = (size_t) (q - p);
    if (n >= cap)
        return -1;
    memcpy(buf, p, n);
    buf[n] = '\0';
    return 0;
}

/* Parse one member object ({username, virtualIp, isHost, online,
 * endpoint:{host,port} | null}) into out. Returns 0. */
static int parse_member_obj(const char *obj, lan_member_t *out)
{
    memset(out, 0, sizeof(*out));
    if (json_get_str(obj, "username", out->username, sizeof(out->username)) != 0)
        return -1;
    if (json_get_str(obj, "virtualIp", out->virtual_ip, sizeof(out->virtual_ip)) != 0)
        return -1;
    int b = 0;
    if (json_get_bool(obj, "isHost", &b) == 0)
        out->is_host = b;
    if (json_get_bool(obj, "online", &b) == 0)
        out->online = b;
    char ep[256];
    if (json_object_span(obj, "endpoint", ep, sizeof(ep)) == 0) {
        json_get_str(ep, "host", out->endpoint_host, sizeof(out->endpoint_host));
        long long port = 0;
        if (json_get_int(ep, "port", &port) == 0)
            out->endpoint_port = (int) port;
    }
    /* The member's latest advertise payload (SYNC advHex). A bad value
     * is ignored (the member simply has no advertise data). */
    char adv_hex[LAN_MAX_ADV_HEX + 32];
    if (json_get_str(obj, "advHex", adv_hex, sizeof(adv_hex)) == 0) {
        int n = dm_hex_decode(adv_hex, out->adv, sizeof(out->adv));
        out->adv_len = (n > 0) ? n : 0;
    }
    /* The member's local-communication version (SYNC / MEMBER_JOINED
     * lcVersion). Absent means the relay has not reported one (0). */
    long long v = 0;
    if (json_get_int(obj, "lcVersion", &v) == 0)
        out->lc_version = (int) v;
    return 0;
}

/* Parse the "members" array of a CREATE_OK / JOIN_OK / SYNC message. */
static int parse_members(const char *text, lan_member_t *out, int max)
{
    const char *end = NULL;
    const char *span = json_array_span(text, "members", &end);
    if (!span)
        return 0;
    const char *cur = span;
    /* 2048: one member object carries advHex (up to 768 chars) on top of
     * the username, virtual IP and endpoint. */
    char obj[2048];
    int n = 0;
    while (n < max && json_next_object(&cur, end, obj, sizeof(obj)) == 0) {
        if (parse_member_obj(obj, &out[n]) == 0)
            n++;
    }
    return n;
}

/* Parse the "rooms" array of a SCAN_RESP message. */
static int parse_rooms(const char *text, lan_room_t *out, int max)
{
    const char *end = NULL;
    const char *span = json_array_span(text, "rooms", &end);
    if (!span)
        return 0;
    const char *cur = span;
    /* 2048: one room object carries hostAdvHex (up to 768 chars) on top
     * of the code, name, host and counters. */
    char obj[2048];
    int n = 0;
    while (n < max && json_next_object(&cur, end, obj, sizeof(obj)) == 0) {
        lan_room_t *r = &out[n];
        memset(r, 0, sizeof(*r));
        if (json_get_str(obj, "roomCode", r->room_code, sizeof(r->room_code)) != 0)
            continue;
        json_get_str(obj, "roomName", r->room_name, sizeof(r->room_name));
        json_get_str(obj, "host", r->host, sizeof(r->host));
        long long v = 0;
        if (json_get_int(obj, "memberCount", &v) == 0)
            r->member_count = (int) v;
        if (json_get_int(obj, "maxMembers", &v) == 0)
            r->max_members = (int) v;
        int b = 0;
        if (json_get_bool(obj, "hasPassword", &b) == 0)
            r->has_password = b;
        if (json_get_int(obj, "createdAt", &v) == 0)
            r->created_at = (uint64_t) v;
        /* The host's latest advertise payload (hostAdvHex) and the
         * local-communication version it reported on CREATE. A bad
         * value is ignored (the room simply has no advertise data). */
        char adv_hex[LAN_MAX_ADV_HEX + 32];
        if (json_get_str(obj, "hostAdvHex", adv_hex, sizeof(adv_hex)) == 0) {
            int n = dm_hex_decode(adv_hex, r->host_adv, sizeof(r->host_adv));
            r->host_adv_len = (n > 0) ? n : 0;
        }
        if (json_get_int(obj, "lcVersion", &v) == 0)
            r->lc_version = (int) v;
        /* The host's 16-byte session random (randomHex, 32 hex chars).
         * Anything else is ignored (the room simply has no random). */
        char rand_hex[64];
        if (json_get_str(obj, "randomHex", rand_hex, sizeof(rand_hex)) == 0) {
            uint8_t buf[16];
            if (dm_hex_decode(rand_hex, buf, sizeof(buf)) == 16) {
                memcpy(r->random, buf, sizeof(r->random));
                r->has_random = 1;
            }
        }
        /* The host's 16-byte network session id (sessionHex, 32 hex
         * chars). Anything else is ignored (the room simply has no
         * session). */
        char sess_hex[64];
        if (json_get_str(obj, "sessionHex", sess_hex, sizeof(sess_hex)) == 0) {
            uint8_t buf[16];
            if (dm_hex_decode(sess_hex, buf, sizeof(buf)) == 16) {
                memcpy(r->session, buf, sizeof(r->session));
                r->has_session = 1;
            }
        }
        n++;
    }
    return n;
}

/* ------------------------------------------------------------------ */
/* Member + peer tables (g_mu held by callers)                         */
/* ------------------------------------------------------------------ */

static void members_set(lan_member_t *list, int n)
{
    g_n_members = 0;
    for (int i = 0; i < n && i < LAN_MAX_MEMBERS; i++) {
        member_state_t *m = &g_members[g_n_members++];
        memset(m, 0, sizeof(*m));
        snprintf(m->username, sizeof(m->username), "%s", list[i].username);
        snprintf(m->virtual_ip, sizeof(m->virtual_ip), "%s", list[i].virtual_ip);
        m->is_host = list[i].is_host;
        m->online = list[i].online;
        snprintf(m->endpoint_host, sizeof(m->endpoint_host), "%s", list[i].endpoint_host);
        m->endpoint_port = list[i].endpoint_port;
        int adv_len = list[i].adv_len;
        if (adv_len > LAN_MAX_ADV_BYTES)
            adv_len = LAN_MAX_ADV_BYTES;
        if (adv_len > 0)
            memcpy(m->adv, list[i].adv, (size_t) adv_len);
        m->adv_len = adv_len;
        m->lc_version = list[i].lc_version;
    }
}

static member_state_t *member_find(const char *username)
{
    for (int i = 0; i < g_n_members; i++)
        if (strcasecmp(g_members[i].username, username) == 0)
            return &g_members[i];
    return NULL;
}

static member_state_t *member_find_ip(const char *virtual_ip)
{
    for (int i = 0; i < g_n_members; i++)
        if (strcmp(g_members[i].virtual_ip, virtual_ip) == 0)
            return &g_members[i];
    return NULL;
}

static void member_upsert(const lan_member_t *in)
{
    member_state_t *m = member_find(in->username);
    if (!m) {
        if (g_n_members >= LAN_MAX_MEMBERS)
            return;
        m = &g_members[g_n_members++];
        memset(m, 0, sizeof(*m));
    }
    snprintf(m->username, sizeof(m->username), "%s", in->username);
    snprintf(m->virtual_ip, sizeof(m->virtual_ip), "%s", in->virtual_ip);
    m->is_host = in->is_host;
    m->online = in->online;
    snprintf(m->endpoint_host, sizeof(m->endpoint_host), "%s", in->endpoint_host);
    m->endpoint_port = in->endpoint_port;
    int adv_len = in->adv_len;
    if (adv_len > LAN_MAX_ADV_BYTES)
        adv_len = LAN_MAX_ADV_BYTES;
    if (adv_len > 0)
        memcpy(m->adv, in->adv, (size_t) adv_len);
    m->adv_len = adv_len;
    m->lc_version = in->lc_version;
}

static p2p_peer_t *peer_find(const char *peer_ip)
{
    for (int i = 0; i < LAN_MAX_MEMBERS; i++)
        if (g_peers[i].peer_ip[0] && strcmp(g_peers[i].peer_ip, peer_ip) == 0)
            return &g_peers[i];
    return NULL;
}

static p2p_peer_t *peer_get(const char *peer_ip)
{
    p2p_peer_t *p = peer_find(peer_ip);
    if (p)
        return p;
    for (int i = 0; i < LAN_MAX_MEMBERS; i++) {
        if (!g_peers[i].peer_ip[0]) {
            memset(&g_peers[i], 0, sizeof(g_peers[i]));
            snprintf(g_peers[i].peer_ip, sizeof(g_peers[i].peer_ip), "%s", peer_ip);
            snprintf(g_peers[i].mode, sizeof(g_peers[i].mode), "relay");
            return &g_peers[i];
        }
    }
    return NULL;
}

/* Wake a sync waiter with an error (transport lost). g_mu held. */
static void waiter_fail_locked(void)
{
    if (g_waiter.active && !g_waiter.done) {
        g_waiter.done = 1;
        g_waiter.result = -1;
        snprintf(g_waiter.fail_code, sizeof(g_waiter.fail_code), "transport_lost");
        pthread_cond_broadcast(&g_cond);
    }
}

/* ------------------------------------------------------------------ */
/* Incoming message dispatch (relay thread only)                       */
/* ------------------------------------------------------------------ */

static void dispatch_control(const char *text);
static void dispatch_binary(const uint8_t *data, size_t len);

/* Write one length-prefixed frame to the inbound pipe (non-blocking;
 * a full pipe drops the frame: UDP semantics, and the relay thread must
 * never block on a slow reader). */
static void pipe_in_write(const uint8_t *frame, size_t len)
{
    uint8_t buf[2 + LAN_MAX_FRAME];
    buf[0] = (uint8_t) ((len >> 8) & 0xff);
    buf[1] = (uint8_t) (len & 0xff);
    memcpy(buf + 2, frame, len);
    ssize_t w = write(g_pipe_in[1], buf, len + 2);
    if (w != (ssize_t) (len + 2))
        g_frames_dropped++;
}

/* Format the first n bytes of data as lowercase hex (2*n chars + NUL).
 * Diagnostic c-3: the first 32 bytes of a 158B game packet. */
static void hex_dump(char *out, const uint8_t *data, size_t n)
{
    static const char digits[] = "0123456789abcdef";
    size_t i;
    for (i = 0; i < n; i++) {
        out[2 * i] = digits[data[i] >> 4];
        out[2 * i + 1] = digits[data[i] & 0xf];
    }
    out[2 * n] = '\0';
}

/* Diagnostic (alpha17/alpha19): sizes that get a full-payload hex dump.
 * The confirmation-window sizes (60/62/76/78, case 12), plus 94B and the
 * host's 364B single packet (alpha19: their content was never captured —
 * the 364B is the likely connection/join response), plus 158B (the host
 * broadcast heartbeat; alpha16-18 logged only its first 32 bytes). */
static int is_window_size(long plen)
{
    return plen == 60 || plen == 62 || plen == 76 || plen == 78 ||
           plen == 94 || plen == 158 || plen == 364;
}

static void dispatch_binary(const uint8_t *data, size_t len)
{
    uint32_t src = 0, dst = 0;
    uint16_t sport = 0, dport = 0;
    const uint8_t *payload = NULL;
    /* dm_lan_frame_decode returns the UDP payload length (the game
     * packet size, e.g. 158), the same number SendTo/RecvFrom log. */
    long plen = dm_lan_frame_decode(data, len, &src, &dst, &sport, &dport, &payload);
    if (plen < 0) {
        g_frames_dropped++;
        LAN_LOG("dropped a malformed data frame (%zu bytes)", len);
        return;
    }
    /* Diagnostic c-2 (alpha15): one line per frame received from the
     * relay, gated by DM_LAN_PKT_DUMP=1. With the host's SendTo and
     * WS OUT lines it shows whether a packet ever reached the guest's
     * relay thread. */
    if (dm_lan_pkt_dump()) {
        uint32_t s = ntohl(src), d = ntohl(dst);
        if (is_window_size(plen)) {
            /* Diagnostic c-3/c-4/c-6 (alpha16/alpha17/alpha19): the FULL
             * payload of a dumped packet (sizes 60/62/76/78, case 12;
             * alpha19 adds 94B, 158B and 364B — the 364B is the likely
             * connection/join response and its content was never
             * captured). The largest dumped packet is 364B, so the hex
             * buffer holds 364*2+1 chars. Only these sizes get hex, to
             * keep the log volume down. */
            char hex[729];
            size_t n = (size_t) plen;
            hex_dump(hex, payload, n);
            LAN_LOG("PIPE IN %ldB <- %u.%u.%u.%u:%u %u.%u.%u.%u:%u hex=%s",
                    plen,
                    (s >> 24) & 0xff, (s >> 16) & 0xff, (s >> 8) & 0xff, s & 0xff, sport,
                    (d >> 24) & 0xff, (d >> 16) & 0xff, (d >> 8) & 0xff, d & 0xff, dport,
                    hex);
        } else {
            LAN_LOG("PIPE IN %ldB <- %u.%u.%u.%u:%u %u.%u.%u.%u:%u",
                    plen,
                    (s >> 24) & 0xff, (s >> 16) & 0xff, (s >> 8) & 0xff, s & 0xff, sport,
                    (d >> 24) & 0xff, (d >> 16) & 0xff, (d >> 8) & 0xff, d & 0xff, dport);
        }
    }
    pipe_in_write(data, len);
}

static void dispatch_control(const char *text)
{
    char type[32];
    if (json_get_str(text, "type", type, sizeof(type)) != 0) {
        LAN_LOG("dropped a control message without a type");
        return;
    }
    pthread_mutex_lock(&g_mu);
    if (strcmp(type, "CHALLENGE") == 0) {
        char ch[512];
        if (json_get_str(text, "challenge", ch, sizeof(ch)) == 0) {
            snprintf(g_challenge, sizeof(g_challenge), "%s", ch);
            g_challenge_at_ms = lan_now_ms();
            pthread_cond_broadcast(&g_cond);
        }
    } else if (strcmp(type, "CREATE_OK") == 0 || strcmp(type, "JOIN_OK") == 0) {
        char code[8] = "", vip[16] = "";
        json_get_str(text, "roomCode", code, sizeof(code));
        json_get_str(text, "virtualIp", vip, sizeof(vip));
        lan_member_t members[LAN_MAX_MEMBERS];
        int n = parse_members(text, members, LAN_MAX_MEMBERS);
        snprintf(g_room_code, sizeof(g_room_code), "%s", code);
        snprintf(g_virtual_ip, sizeof(g_virtual_ip), "%s", vip);
        struct in_addr a;
        g_virtual_ip_nbo = inet_pton(AF_INET, vip, &a) == 1 ? a.s_addr : 0;
        members_set(members, n);
        /* The room's session random (randomHex, room-level): remember it
         * so the LDN layer can refresh g_info.ldn.random from it. */
        char rand_hex[64];
        if (json_get_str(text, "randomHex", rand_hex, sizeof(rand_hex)) == 0)
            room_random_set(rand_hex);
        /* The room's network session id (sessionHex, room-level):
         * remember it so the LDN layer can refresh g_info.id.session
         * from it. */
        char sess_hex[64];
        if (json_get_str(text, "sessionHex", sess_hex, sizeof(sess_hex)) == 0)
            room_session_set(sess_hex);
        g_in_room = 1;
        LAN_LOG("%s: room %s, our virtual IP %s (%d members)",
                type, g_room_code, g_virtual_ip, n);
        if (g_waiter.active && !g_waiter.done &&
            strcmp(g_waiter.want, type) == 0) {
            snprintf(g_waiter.room_code, sizeof(g_waiter.room_code), "%s", code);
            snprintf(g_waiter.virtual_ip, sizeof(g_waiter.virtual_ip), "%s", vip);
            memcpy(g_waiter.members, members, sizeof(members));
            g_waiter.n_members = n;
            g_waiter.done = 1;
            g_waiter.result = 0;
            pthread_cond_broadcast(&g_cond);
        }
        /* We are in a room: probe our public endpoint for hole punching
         * (once per process; the STUN thread reports it and starts the
         * punch for every peer whose endpoint is already known). If the
         * probe already finished, re-report the endpoint so the new
         * room's members learn it. */
        p2p_kick_stun_locked();
        if (g_stun_done && g_our_endpoint_host[0])
            dm_lan_relay_report_endpoint(g_our_endpoint_host, g_our_endpoint_port, g_our_nat);
    } else if (strcmp(type, "JOIN_FAIL") == 0) {
        char fail_code[32] = "", phase[16] = "";
        json_get_str(text, "code", fail_code, sizeof(fail_code));
        json_get_str(text, "phase", phase, sizeof(phase));
        LAN_LOG("JOIN_FAIL (%s, phase %s)", fail_code, phase);
        if (g_waiter.active && !g_waiter.done) {
            snprintf(g_waiter.fail_code, sizeof(g_waiter.fail_code), "%s", fail_code);
            g_waiter.done = 1;
            g_waiter.result = -1;
            pthread_cond_broadcast(&g_cond);
        }
    } else if (strcmp(type, "MEMBER_JOINED") == 0) {
        char obj[1024];
        if (json_object_span(text, "member", obj, sizeof(obj)) == 0) {
            lan_member_t m;
            if (parse_member_obj(obj, &m) == 0) {
                member_upsert(&m);
                LAN_LOG("member joined: %s (%s)", m.username, m.virtual_ip);
            }
        }
    } else if (strcmp(type, "MEMBER_LEFT") == 0) {
        char username[25] = "", vip[16] = "", reason[16] = "";
        int room_closed = 0;
        json_get_str(text, "username", username, sizeof(username));
        json_get_str(text, "virtualIp", vip, sizeof(vip));
        json_get_str(text, "reason", reason, sizeof(reason));
        json_get_bool(text, "roomClosed", &room_closed);
        member_state_t *m = member_find(username);
        if (m)
            m->online = 0;
        LAN_LOG("member left: %s (%s, %s)", username, vip, reason);
        if (room_closed) {
            g_in_room = 0;
            g_room_code[0] = '\0';
            g_virtual_ip[0] = '\0';
            g_virtual_ip_nbo = 0;
            g_n_members = 0;
            p2p_reset_locked();
            waiter_fail_locked();
        }
    } else if (strcmp(type, "SCAN_RESP") == 0) {
        if (g_waiter.active && !g_waiter.done &&
            strcmp(g_waiter.want, "SCAN_RESP") == 0) {
            g_waiter.n_rooms = parse_rooms(text, g_waiter.rooms, LAN_MAX_ROOMS);
            g_waiter.done = 1;
            g_waiter.result = 0;
            pthread_cond_broadcast(&g_cond);
        }
    } else if (strcmp(type, "CONNECT_OK") == 0) {
        char target_user[25] = "", target_ip[16] = "", mode[8] = "";
        char ep[256];
        json_get_str(text, "targetUsername", target_user, sizeof(target_user));
        json_get_str(text, "targetIp", target_ip, sizeof(target_ip));
        json_get_str(text, "mode", mode, sizeof(mode));
        p2p_peer_t *peer = peer_get(target_ip);
        if (peer) {
            snprintf(peer->mode, sizeof(peer->mode), "%s", mode);
            if (json_object_span(text, "targetEndpoint", ep, sizeof(ep)) == 0) {
                json_get_str(ep, "host", peer->endpoint_host, sizeof(peer->endpoint_host));
                long long port = 0;
                if (json_get_int(ep, "port", &port) == 0)
                    peer->endpoint_port = (int) port;
            }
        }
        member_state_t *m = member_find(target_user);
        if (m && peer) {
            snprintf(m->endpoint_host, sizeof(m->endpoint_host), "%s", peer->endpoint_host);
            m->endpoint_port = peer->endpoint_port;
        }
        if (peer)
            maybe_start_punch_locked(peer);
        if (g_waiter.active && !g_waiter.done &&
            strcmp(g_waiter.want, "CONNECT_OK") == 0) {
            snprintf(g_waiter.target_host, sizeof(g_waiter.target_host), "%s",
                     peer ? peer->endpoint_host : "");
            g_waiter.target_port = peer ? peer->endpoint_port : 0;
            snprintf(g_waiter.mode, sizeof(g_waiter.mode), "%s", mode);
            g_waiter.done = 1;
            g_waiter.result = 0;
            pthread_cond_broadcast(&g_cond);
        }
    } else if (strcmp(type, "SYNC") == 0) {
        lan_member_t members[LAN_MAX_MEMBERS];
        int n = parse_members(text, members, LAN_MAX_MEMBERS);
        members_set(members, n);
        /* The room's session random (randomHex, room-level). */
        char rand_hex[64];
        if (json_get_str(text, "randomHex", rand_hex, sizeof(rand_hex)) == 0)
            room_random_set(rand_hex);
        /* The room's network session id (sessionHex, room-level). */
        char sess_hex[64];
        if (json_get_str(text, "sessionHex", sess_hex, sizeof(sess_hex)) == 0)
            room_session_set(sess_hex);
        /* A member's public endpoint may have arrived with the sync:
         * start the punch toward anyone we can now reach. */
        for (int i = 0; i < n; i++) {
            p2p_peer_t *peer = peer_get(members[i].virtual_ip);
            if (peer)
                maybe_start_punch_locked(peer);
        }
        if (g_waiter.active && !g_waiter.done &&
            strcmp(g_waiter.want, "SYNC") == 0) {
            memcpy(g_waiter.members, members, sizeof(members));
            g_waiter.n_members = n;
            g_waiter.done = 1;
            g_waiter.result = 0;
            pthread_cond_broadcast(&g_cond);
        }
    } else if (strcmp(type, "PEER_ENDPOINT") == 0) {
        char username[25] = "", vip[16] = "";
        char ep[256];
        json_get_str(text, "username", username, sizeof(username));
        json_get_str(text, "virtualIp", vip, sizeof(vip));
        if (json_object_span(text, "endpoint", ep, sizeof(ep)) == 0) {
            char host[65] = "";
            long long port = 0;
            json_get_str(ep, "host", host, sizeof(host));
            json_get_int(ep, "port", &port);
            p2p_peer_t *peer = peer_get(vip);
            if (peer) {
                snprintf(peer->endpoint_host, sizeof(peer->endpoint_host), "%s", host);
                peer->endpoint_port = (int) port;
            }
            member_state_t *m = member_find(username);
            if (m) {
                snprintf(m->endpoint_host, sizeof(m->endpoint_host), "%s", host);
                m->endpoint_port = (int) port;
            }
            LAN_LOG("peer endpoint: %s (%s) at %s:%d", username, vip, host, (int) port);
            if (peer)
                maybe_start_punch_locked(peer);
        }
    } else if (strcmp(type, "HEARTBEAT") == 0) {
        /* Ack; liveness is updated for every message already. */
    } else if (strcmp(type, "PUNCH_OK") == 0 || strcmp(type, "PUNCH_FAIL") == 0) {
        char peer_ip[16] = "", mode[8] = "";
        long long rtt = 0;
        json_get_str(text, "peerIp", peer_ip, sizeof(peer_ip));
        json_get_str(text, "mode", mode, sizeof(mode));
        json_get_int(text, "rttMs", &rtt);
        p2p_peer_t *peer = peer_get(peer_ip);
        if (peer) {
            if (strcmp(type, "PUNCH_OK") == 0) {
                peer->state = LAN_P2P_UP;
                peer->rtt_ms = (int) rtt;
                snprintf(peer->mode, sizeof(peer->mode), "p2p");
            } else {
                peer->state = LAN_P2P_FAILED;
                snprintf(peer->mode, sizeof(peer->mode), "relay");
            }
            LAN_LOG("punch %s from %s (rtt %d ms)",
                    strcmp(type, "PUNCH_OK") == 0 ? "ok" : "fail", peer_ip, (int) rtt);
        }
    } else {
        LAN_LOG("ignoring unknown control message: %s", type);
    }
    pthread_mutex_unlock(&g_mu);
}

/* ------------------------------------------------------------------ */
/* Relay thread: connect phase, main loop, outbound pipe              */
/* ------------------------------------------------------------------ */

static uint8_t g_out_stash[2048];
static size_t g_out_len;

/* Drain all complete messages currently available on the WSS socket.
 * Returns 1 when at least one message was dispatched, 0 when nothing
 * was waiting, -1 when the transport died. */
static int relay_drain_ws(void)
{
    static uint8_t buf[16384];
    int type = 0;
    int got_any = 0;
    for (;;) {
        long n = ws_recv(g_ws, buf, sizeof(buf), &type);
        if (n < 0)
            return -1;
        if (n == 0)
            return got_any;
        got_any = 1;
        g_last_seen_ms = lan_now_ms();
        if (type == WS_TEXT) {
            char *text = (char *) malloc((size_t) n + 1);
            if (!text)
                return got_any;
            memcpy(text, buf, (size_t) n);
            text[n] = '\0';
            dispatch_control(text);
            free(text);
        } else {
            dispatch_binary(buf, (size_t) n);
        }
    }
}

/* Poll the socket once and drain what is there. 1 = got a message,
 * 0 = timeout, -1 = transport error. */
static int relay_pump_once(int timeout_ms)
{
    int fd = g_ws >= 0 ? ws_poll_fd(g_ws) : -1;
    struct pollfd p = {fd, POLLIN, 0};
    int r = poll(&p, 1, timeout_ms);
    if (r < 0)
        return errno == EINTR ? 0 : -1;
    if (r == 0)
        return 0;
    if (p.revents & (POLLERR | POLLHUP | POLLNVAL))
        return -1;
    return relay_drain_ws();
}

/* Close the WSS connection and wake any sync waiter with an error. */
static void relay_close_ws(void)
{
    pthread_mutex_lock(&g_send_mu);
    int ws = g_ws;
    g_ws = -1;
    pthread_mutex_unlock(&g_send_mu);
    if (ws >= 0)
        ws_close(ws);
    pthread_mutex_lock(&g_mu);
    g_transport_up = 0;
    waiter_fail_locked();
    pthread_mutex_unlock(&g_mu);
}

/* Build a CREATE message. lc_version is the host's local-communication
 * version (CreateNetwork's NetworkConfig); the relay reports it to
 * guests in SCAN_RESP. Returns 0. */
static int build_create_msg(const char *username, const char *password_hash,
                            const char *room_name, char *out, size_t cap,
                            int lc_version, const uint8_t *random,
                            const uint8_t *session)
{
    char challenge[512];
    pthread_mutex_lock(&g_mu);
    snprintf(challenge, sizeof(challenge), "%s", g_challenge);
    pthread_mutex_unlock(&g_mu);
    char user_esc[128], hash_esc[64], ch_esc[1024], name_esc[128];
    size_t pos = 0;
    if (json_esc_append(user_esc, sizeof(user_esc), &pos, username) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(hash_esc, sizeof(hash_esc), &pos, password_hash) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(ch_esc, sizeof(ch_esc), &pos, challenge) != 0)
        return -1;
    if (lc_version < 0)
        lc_version = 0;
    /* The host's 16-byte session random as 32 lowercase hex chars, so
     * guests derive the same session keys. NULL means do not send it. */
    char rand_hex[33] = "";
    if (random && dm_hex_encode(random, 16, rand_hex, sizeof(rand_hex)) != 0)
        return -1;
    /* The host's 16-byte network session id as 32 lowercase hex chars,
     * so guests adopt it verbatim. NULL means do not send it. */
    char sess_hex[33] = "";
    if (session && dm_hex_encode(session, 16, sess_hex, sizeof(sess_hex)) != 0)
        return -1;
    int n;
    if (room_name && *room_name) {
        pos = 0;
        if (json_esc_append(name_esc, sizeof(name_esc), &pos, room_name) != 0)
            return -1;
        n = snprintf(out, cap,
                     "{\"type\":\"CREATE\",\"username\":%s,\"passwordHash\":%s,"
                     "\"challenge\":%s,\"roomName\":%s,\"lcVersion\":%d%s%s%s%s%s%s}",
                     user_esc, hash_esc, ch_esc, name_esc, lc_version,
                     random ? ",\"randomHex\":\"" : "",
                     random ? rand_hex : "",
                     random ? "\"" : "",
                     session ? ",\"sessionHex\":\"" : "",
                     session ? sess_hex : "",
                     session ? "\"" : "");
    } else {
        n = snprintf(out, cap,
                     "{\"type\":\"CREATE\",\"username\":%s,\"passwordHash\":%s,"
                     "\"challenge\":%s,\"lcVersion\":%d%s%s%s%s%s%s}",
                     user_esc, hash_esc, ch_esc, lc_version,
                     random ? ",\"randomHex\":\"" : "",
                     random ? rand_hex : "",
                     random ? "\"" : "",
                     session ? ",\"sessionHex\":\"" : "",
                     session ? sess_hex : "",
                     session ? "\"" : "");
    }
    return (n > 0 && (size_t) n < cap) ? 0 : -1;
}

/* Build a JOIN message. The proof is sha1(sha1(password)_raw bytes ||
 * challenge_bytes), hex-encoded; the challenge is echoed back too. */
static int build_join_msg(const char *room_code, const char *username,
                          const char *password, char *out, size_t cap,
                          int lc_version)
{
    unsigned char pw_sha[20];
    sha1_raw((const unsigned char *) password, strlen(password), pw_sha);
    char challenge[512];
    pthread_mutex_lock(&g_mu);
    snprintf(challenge, sizeof(challenge), "%s", g_challenge);
    pthread_mutex_unlock(&g_mu);
    unsigned char ch_bytes[128];
    size_t ch_len = sizeof(ch_bytes);
    if (mbedtls_base64_decode(ch_bytes, sizeof(ch_bytes), &ch_len,
                               (const unsigned char *) challenge,
                               strlen(challenge)) != 0)
        return -1;
    unsigned char proof_in[20 + 128];
    memcpy(proof_in, pw_sha, 20);
    memcpy(proof_in + 20, ch_bytes, ch_len);
    char proof[41];
    sha1_hex(proof_in, 20 + ch_len, proof);

    char user_esc[128], code_esc[32], proof_esc[64], ch_esc[1024];
    size_t pos = 0;
    if (json_esc_append(user_esc, sizeof(user_esc), &pos, username) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(code_esc, sizeof(code_esc), &pos, room_code) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(proof_esc, sizeof(proof_esc), &pos, proof) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(ch_esc, sizeof(ch_esc), &pos, challenge) != 0)
        return -1;
    if (lc_version < 0)
        lc_version = 0;
    int n = snprintf(out, cap,
                     "{\"type\":\"JOIN\",\"roomCode\":%s,\"username\":%s,"
                     "\"proof\":%s,\"challenge\":%s,\"lcVersion\":%d}",
                     code_esc, user_esc, proof_esc, ch_esc, lc_version);
    return (n > 0 && (size_t) n < cap) ? 0 : -1;
}

/* Sync call from the relay thread itself (rejoin): set the waiter, send,
 * then pump messages until it completes or the deadline passes. The
 * relay thread is the dispatcher, so it cannot use the cond-var wait
 * that LDN threads use. */
static int relay_thread_sync(const char *want, const char *msg, int timeout_ms,
                             waiter_t *out)
{
    pthread_mutex_lock(&g_mu);
    if (g_waiter.active) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    memset(&g_waiter, 0, sizeof(g_waiter));
    g_waiter.active = 1;
    snprintf(g_waiter.want, sizeof(g_waiter.want), "%s", want);
    pthread_mutex_unlock(&g_mu);
    if (relay_send_text(msg) != 0) {
        pthread_mutex_lock(&g_mu);
        g_waiter.active = 0;
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    int64_t deadline = lan_now_ms() + timeout_ms;
    int result = -1;
    while (lan_now_ms() < deadline) {
        pthread_mutex_lock(&g_mu);
        int done = g_waiter.done;
        if (done) {
            result = g_waiter.result;
            if (out)
                *out = g_waiter;
        }
        pthread_mutex_unlock(&g_mu);
        if (done)
            break;
        if (relay_pump_once(100) < 0)
            break;
    }
    pthread_mutex_lock(&g_mu);
    g_waiter.active = 0;
    pthread_mutex_unlock(&g_mu);
    return result;
}

/* One connect attempt: WSS + CHALLENGE, then re-JOIN a saved room.
 * Returns 0 when the transport is up, -1 on failure. */
static int relay_connect_phase(void)
{
    const char *url = dm_lan_relay_url();
    int ws = ws_connect(url, LAN_CONNECT_TIMEOUT_MS);
    if (ws < 0) {
        LAN_LOG("connect to %s failed", url);
        return -1;
    }
    pthread_mutex_lock(&g_mu);
    g_ws = ws;
    pthread_mutex_unlock(&g_mu);
    g_last_seen_ms = lan_now_ms();
    int64_t start = lan_now_ms();
    int64_t deadline = start + LAN_CONNECT_TIMEOUT_MS;
    int ok = 0;
    while (lan_now_ms() < deadline) {
        pthread_mutex_lock(&g_mu);
        int fresh = g_challenge_at_ms >= start && g_challenge[0] != '\0';
        pthread_mutex_unlock(&g_mu);
        if (fresh) {
            ok = 1;
            break;
        }
        if (relay_pump_once(200) < 0)
            break;
    }
    if (!ok) {
        LAN_LOG("no CHALLENGE from the relay at %s", url);
        relay_close_ws();
        return -1;
    }
    pthread_mutex_lock(&g_mu);
    g_transport_up = 1;
    pthread_mutex_unlock(&g_mu);
    LAN_LOG("connected to %s", url);
    /* Reconnect path: the seat is held 30 s, so JOIN with the same name
     * gets the same virtual IP back. A re-CREATE would mint a new room
     * code, which is why reconnects always JOIN. */
    char room[8] = "", user[25] = "", pass[65] = "";
    int lcver = 0;
    pthread_mutex_lock(&g_mu);
    snprintf(room, sizeof(room), "%s", g_room_code);
    snprintf(user, sizeof(user), "%s", g_username);
    snprintf(pass, sizeof(pass), "%s", g_password);
    lcver = g_lc_version;
    pthread_mutex_unlock(&g_mu);
    if (room[0]) {
        char msg[2048];
        if (build_join_msg(room, user, pass, msg, sizeof(msg), lcver) == 0) {
            if (relay_thread_sync("JOIN_OK", msg, LAN_SYNC_TIMEOUT_MS, NULL) == 0)
                LAN_LOG("rejoined room %s after reconnect", room);
            else
                LAN_LOG("rejoin of room %s failed after reconnect", room);
        }
    }
    return 0;
}

/* Drain the outbound pipe (caller -> thread) and send complete frames. */
static void relay_drain_out_pipe(void)
{
    ssize_t r = read(g_pipe_out[0], g_out_stash + g_out_len,
                     sizeof(g_out_stash) - g_out_len);
    if (r < 0)
        return; /* EAGAIN: nothing new */
    if (r == 0)
        return;
    g_out_len += (size_t) r;
    while (g_out_len >= 2) {
        size_t flen = ((size_t) g_out_stash[0] << 8) | g_out_stash[1];
        if (flen == 0 || flen > LAN_MAX_FRAME) {
            /* Corrupt length: drop one byte and resync. */
            memmove(g_out_stash, g_out_stash + 1, g_out_len - 1);
            g_out_len--;
            continue;
        }
        if (g_out_len < 2 + flen)
            break; /* wait for the rest */
        /* Diagnostic c-2 (alpha15): log the frame and relay_send_ws's
         * return, gated by DM_LAN_PKT_DUMP=1. Until now the return was
         * ignored, so a dead WS could silently drop frames; rc=0 means
         * the frame went onto the WS, rc=-1 means it did not. The
         * length is the UDP payload length, the same number SendTo
         * and PIPE IN log. */
        int rc = relay_send_ws(WS_BINARY, g_out_stash + 2, flen);
        if (dm_lan_pkt_dump()) {
            uint32_t dst = 0;
            uint16_t dport = 0;
            const uint8_t *payload = NULL;
            long plen = dm_lan_frame_decode(g_out_stash + 2, flen,
                                            NULL, &dst, NULL, &dport, &payload);
            if (plen >= 0) {
                uint32_t d = ntohl(dst);
                if (is_window_size(plen)) {
                    /* Diagnostic c-3/c-4/c-6 (alpha16/alpha17/alpha19): the
                     * FULL payload of a dumped packet (sizes 60/62/76/78,
                     * case 12; alpha19 adds 94B, 158B and 364B — see
                     * dispatch_binary). Only these sizes get the hex, to
                     * keep the log volume down. */
                    char hex[729];
                    size_t n = (size_t) plen;
                    hex_dump(hex, payload, n);
                    LAN_LOG("WS OUT %ldB -> %u.%u.%u.%u:%u rc=%d hex=%s",
                            plen,
                            (d >> 24) & 0xff, (d >> 16) & 0xff,
                            (d >> 8) & 0xff, d & 0xff, dport, rc, hex);
                } else {
                    LAN_LOG("WS OUT %ldB -> %u.%u.%u.%u:%u rc=%d",
                            plen,
                            (d >> 24) & 0xff, (d >> 16) & 0xff,
                            (d >> 8) & 0xff, d & 0xff, dport, rc);
                }
            } else {
                LAN_LOG("WS OUT %zuB rc=%d (undecodable frame)", flen, rc);
            }
        }
        memmove(g_out_stash, g_out_stash + 2 + flen, g_out_len - 2 - flen);
        g_out_len -= 2 + flen;
    }
    if (g_out_len == sizeof(g_out_stash)) {
        /* Stash full without a complete frame: drop it all. */
        g_out_len = 0;
        g_frames_dropped++;
    }
}

static void *relay_thread(void *arg)
{
    (void) arg;
    pthread_setname_np(pthread_self(), "lan-relay");
    int first = 1;
    int64_t next_heartbeat = 0;
    int64_t next_sync = 0;
    while (g_running) {
        if (!g_transport_up) {
            if (relay_connect_phase() == 0) {
                next_heartbeat = lan_now_ms() + LAN_HEARTBEAT_MS;
                next_sync = lan_now_ms() + LAN_SYNC_POLL_MS;
                if (first) {
                    pthread_mutex_lock(&g_mu);
                    g_start_result = 0;
                    g_start_done = 1;
                    pthread_cond_broadcast(&g_cond);
                    pthread_mutex_unlock(&g_mu);
                }
            } else {
                if (first) {
                    pthread_mutex_lock(&g_mu);
                    g_start_result = -1;
                    g_start_done = 1;
                    pthread_cond_broadcast(&g_cond);
                    pthread_mutex_unlock(&g_mu);
                }
                for (int i = 0; i < 20 && g_running; i++)
                    usleep(100000);
                first = 0;
                continue;
            }
            first = 0;
        }
        while (g_running && g_transport_up) {
            struct pollfd p[3];
            int wfd = g_ws >= 0 ? ws_poll_fd(g_ws) : -1;
            p[0] = (struct pollfd){wfd, POLLIN, 0};
            p[1] = (struct pollfd){g_pipe_out[0], POLLIN, 0};
            int np = 2;
            /* The P2P socket joins the poll set only once STUN is done:
             * while the STUN helper owns recvfrom on it, this thread must
             * not steal its responses. The 100 ms timeout is also the
             * punch tick: it paces the 10 Hz punch packets. */
            pthread_mutex_lock(&g_mu);
            int p2p_fd = (g_stun_done && g_p2p_fd >= 0) ? g_p2p_fd : -1;
            pthread_mutex_unlock(&g_mu);
            if (p2p_fd >= 0) {
                p[2] = (struct pollfd){p2p_fd, POLLIN, 0};
                np = 3;
            }
            int r = poll(p, np, 100);
            if (r > 0) {
                if (p[0].revents & (POLLIN | POLLERR | POLLHUP)) {
                    if (relay_drain_ws() < 0)
                        break;
                }
                if (p[1].revents & POLLIN)
                    relay_drain_out_pipe();
                if (np == 3 && (p[2].revents & (POLLIN | POLLERR | POLLHUP)))
                    p2p_drain_socket();
            }
            p2p_tick_all();
            int64_t now = lan_now_ms();
            if (now >= next_heartbeat) {
                char hb[64];
                snprintf(hb, sizeof(hb), "{\"type\":\"HEARTBEAT\",\"seq\":%d}", ++g_seq);
                relay_send_text(hb);
                next_heartbeat = now + LAN_HEARTBEAT_MS;
            }
            if (now >= next_sync) {
                /* Periodic member sync (alpha19): ask the server for the
                 * current member table while in a room. The reply SYNC is
                 * applied by the normal message path (members_set), so the
                 * local table — and the guest's g_info.adv — tracks every
                 * re-advertise even if a server push was missed. Fire and
                 * forget: no waiter, no blocking of this thread. */
                if (g_in_room)
                    relay_send_text("{\"type\":\"SYNC\"}");
                next_sync = now + LAN_SYNC_POLL_MS;
            }
            if (now - g_last_seen_ms > LAN_SILENCE_LIMIT_MS) {
                LAN_LOG("no relay traffic for %d s, reconnecting",
                        LAN_SILENCE_LIMIT_MS / 1000);
                break;
            }
        }
        if (g_running && g_transport_up)
            relay_close_ws();
    }
    return NULL;
}

/* ------------------------------------------------------------------ */
/* Sync-call machinery (LDN threads)                                   */
/* ------------------------------------------------------------------ */

/* Send a control message and wait for the matching reply. Copies the
 * waiter's payload into out (may be NULL). Returns 0 on success, -1
 * on error or timeout. */
static int relay_sync_call(const char *want, const char *msg, int timeout_ms,
                           waiter_t *out)
{
    pthread_mutex_lock(&g_mu);
    if (!g_transport_up) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    if (g_waiter.active) {
        pthread_mutex_unlock(&g_mu);
        LAN_LOG("a sync call is already in flight");
        return -1;
    }
    memset(&g_waiter, 0, sizeof(g_waiter));
    g_waiter.active = 1;
    snprintf(g_waiter.want, sizeof(g_waiter.want), "%s", want);
    pthread_mutex_unlock(&g_mu);
    if (relay_send_text(msg) != 0) {
        pthread_mutex_lock(&g_mu);
        g_waiter.active = 0;
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    int64_t deadline = lan_now_ms() + timeout_ms;
    pthread_mutex_lock(&g_mu);
    while (!g_waiter.done) {
        int64_t remain = deadline - lan_now_ms();
        if (remain <= 0)
            break;
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        int64_t wait_ms = remain < 50 ? remain : 50;
        ts.tv_sec += (time_t) (wait_ms / 1000);
        ts.tv_nsec += (long) (wait_ms % 1000) * 1000000;
        if (ts.tv_nsec >= 1000000000) {
            ts.tv_sec++;
            ts.tv_nsec -= 1000000000;
        }
        pthread_cond_timedwait(&g_cond, &g_mu, &ts);
    }
    int result = g_waiter.done ? g_waiter.result : -1;
    if (out)
        *out = g_waiter;
    g_waiter.active = 0;
    pthread_mutex_unlock(&g_mu);
    return result;
}

/* Resolve the identity for a room call: explicit args win, then the
 * DM_LAN_RELAY_NAME / DM_LAN_RELAY_PASSWORD environment, then "Player".
 * A room needs a non-empty password (the relay hashes it). */
static int resolve_identity(const char *username, const char *password,
                            char *user_out, char *pass_out, char *hash_out)
{
    const char *u = (username && *username) ? username : getenv("DM_LAN_RELAY_NAME");
    if (!u || !*u)
        u = "Player";
    snprintf(user_out, LAN_MAX_USERNAME + 1, "%s", u);
    const char *p = (password && *password) ? password : getenv("DM_LAN_RELAY_PASSWORD");
    if (!p || !*p) {
        LAN_LOG("no room password: pass the LDN passphrase or set DM_LAN_RELAY_PASSWORD");
        return -1;
    }
    snprintf(pass_out, 65, "%s", p);
    sha1_hex((const unsigned char *) pass_out, strlen(pass_out), hash_out);
    return 0;
}

/* ------------------------------------------------------------------ */
/* Public API: lifecycle                                               */
/* ------------------------------------------------------------------ */

uint32_t dm_lan_relay_virtual_ip(void)
{
    pthread_mutex_lock(&g_mu);
    uint32_t ip = g_virtual_ip_nbo;
    pthread_mutex_unlock(&g_mu);
    return ip;
}

int dm_lan_relay_start(void)
{
    if (g_started)
        return g_transport_up ? 0 : -1;
    pthread_mutex_lock(&g_mu);
    if (g_started) {
        int up = g_transport_up;
        pthread_mutex_unlock(&g_mu);
        return up ? 0 : -1;
    }
    if (pipe(g_pipe_in) != 0 || pipe(g_pipe_out) != 0) {
        LAN_LOG("pipe() failed: %s", strerror(errno));
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    set_nonblock(g_pipe_in[0]);
    set_nonblock(g_pipe_in[1]);
    set_nonblock(g_pipe_out[0]);
    set_nonblock(g_pipe_out[1]);
    g_running = 1;
    g_started = 1;
    g_ws = -1;
    g_last_seen_ms = lan_now_ms();
    if (pthread_create(&g_thread, NULL, relay_thread, NULL) != 0) {
        g_running = 0;
        g_started = 0;
        close(g_pipe_in[0]);
        close(g_pipe_in[1]);
        close(g_pipe_out[0]);
        close(g_pipe_out[1]);
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    int64_t deadline = lan_now_ms() + 15000;
    while (!g_start_done && lan_now_ms() < deadline) {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_sec += 1;
        pthread_cond_timedwait(&g_cond, &g_mu, &ts);
    }
    int result = g_start_done ? g_start_result : -1;
    pthread_mutex_unlock(&g_mu);
    return result;
}

void dm_lan_relay_stop(void)
{
    if (!g_started)
        return;
    g_running = 0;
    pthread_join(g_thread, NULL);
    pthread_mutex_lock(&g_mu);
    int ws = g_ws;
    g_ws = -1;
    close(g_pipe_in[0]);
    close(g_pipe_in[1]);
    close(g_pipe_out[0]);
    close(g_pipe_out[1]);
    g_started = 0;
    g_transport_up = 0;
    g_in_room = 0;
    g_room_code[0] = '\0';
    g_username[0] = '\0';
    g_password[0] = '\0';
    g_lc_version = 0;
    g_room_random_known = 0;
    g_room_session_known = 0;
    g_challenge[0] = '\0';
    g_virtual_ip[0] = '\0';
    g_virtual_ip_nbo = 0;
    g_n_members = 0;
    g_start_done = 0;
    g_start_result = 0;
    p2p_reset_locked();
    if (g_p2p_fd >= 0) {
        close(g_p2p_fd);
        g_p2p_fd = -1;
    }
    pthread_mutex_unlock(&g_mu);
    if (ws >= 0)
        ws_close(ws);
    /* Diagnostic c-4: shutdown summary, gated by DM_LAN_PKT_DUMP=1 (so a
     * switch-off run stays silent). g_frames_dropped was incremented but
     * never read until now; the queue overflow count comes from
     * hle_socket.c via dm_lan_relay_queue_overflows(). */
    if (dm_lan_pkt_dump())
        LAN_LOG("relay stopped: frames dropped %d, queue overflows %d",
                (int) g_frames_dropped, dm_lan_relay_queue_overflows());
}

int dm_lan_relay_connected(void)
{
    return g_transport_up;
}

/* ------------------------------------------------------------------ */
/* Public API: rooms                                                   */
/* ------------------------------------------------------------------ */

int dm_lan_relay_create(const char *username, const char *password,
                        const char *room_name, char *room_code_out,
                        int lc_version, const uint8_t *random,
                        const uint8_t *session)
{
    char user[LAN_MAX_USERNAME + 1], pass[65], hash[41];
    if (resolve_identity(username, password, user, pass, hash) != 0)
        return -1;
    pthread_mutex_lock(&g_mu);
    snprintf(g_username, sizeof(g_username), "%s", user);
    snprintf(g_password, sizeof(g_password), "%s", pass);
    pthread_mutex_unlock(&g_mu);
    char msg[2048];
    if (build_create_msg(user, hash, room_name, msg, sizeof(msg), lc_version, random, session) != 0)
        return -1;
    waiter_t w;
    int r = relay_sync_call("CREATE_OK", msg, LAN_SYNC_TIMEOUT_MS, &w);
    if (r != 0 && strcmp(w.fail_code, "challenge_expired") == 0) {
        /* The relay issued a fresh challenge with the failure; retry once. */
        if (build_create_msg(user, hash, room_name, msg, sizeof(msg), lc_version, random, session) == 0)
            r = relay_sync_call("CREATE_OK", msg, LAN_SYNC_TIMEOUT_MS, &w);
    }
    if (r == 0 && room_code_out)
        snprintf(room_code_out, 8, "%s", w.room_code);
    /* We are the host: the room's session random is the one we sent. */
    if (r == 0 && random) {
        pthread_mutex_lock(&g_mu);
        memcpy(g_room_random, random, 16);
        g_room_random_known = 1;
        pthread_mutex_unlock(&g_mu);
    }
    /* We are the host: the room's network session id is the one we sent. */
    if (r == 0 && session) {
        pthread_mutex_lock(&g_mu);
        memcpy(g_room_session, session, 16);
        g_room_session_known = 1;
        pthread_mutex_unlock(&g_mu);
    }
    return r;
}

int dm_lan_relay_join(const char *room_code, const char *username,
                      const char *password, int lc_version)
{
    char user[LAN_MAX_USERNAME + 1], pass[65], hash[41];
    if (resolve_identity(username, password, user, pass, hash) != 0)
        return -1;
    pthread_mutex_lock(&g_mu);
    snprintf(g_username, sizeof(g_username), "%s", user);
    snprintf(g_password, sizeof(g_password), "%s", pass);
    g_lc_version = lc_version;
    pthread_mutex_unlock(&g_mu);
    char msg[2048];
    if (build_join_msg(room_code, user, pass, msg, sizeof(msg), lc_version) != 0)
        return -1;
    waiter_t w;
    int r = relay_sync_call("JOIN_OK", msg, LAN_SYNC_TIMEOUT_MS, &w);
    if (r != 0 && strcmp(w.fail_code, "challenge_expired") == 0) {
        if (build_join_msg(room_code, user, pass, msg, sizeof(msg), lc_version) == 0)
            r = relay_sync_call("JOIN_OK", msg, LAN_SYNC_TIMEOUT_MS, &w);
    }
    return r;
}

int dm_lan_relay_leave(void)
{
    pthread_mutex_lock(&g_mu);
    int in_room = g_in_room;
    pthread_mutex_unlock(&g_mu);
    if (!in_room)
        return 0;
    relay_send_text("{\"type\":\"LEAVE\"}");
    pthread_mutex_lock(&g_mu);
    g_in_room = 0;
    g_room_code[0] = '\0';
    g_virtual_ip[0] = '\0';
    g_virtual_ip_nbo = 0;
    g_n_members = 0;
    /* The room's session random and session id die with the room: a
     * later CREATE / JOIN in the same process must not see the old
     * room's values (a host that then joins as a guest would otherwise
     * keep refreshing from its own stale room). */
    g_room_random_known = 0;
    g_room_session_known = 0;
    p2p_reset_locked();
    pthread_mutex_unlock(&g_mu);
    return 0;
}

const char *dm_lan_relay_room_code(void)
{
    return g_room_code;
}

int dm_lan_relay_advertise(const uint8_t *data, size_t len)
{
    if (len > LAN_MAX_ADV_BYTES || (len > 0 && !data))
        return -1;
    if (!g_started || !g_transport_up)
        return -1;
    pthread_mutex_lock(&g_mu);
    int in_room = g_in_room;
    pthread_mutex_unlock(&g_mu);
    if (!in_room)
        return -1;
    /* The relay keeps the latest payload per member; a later
     * SetAdvertiseData overwrites the earlier one. An empty payload
     * clears it (the server accepts the empty hex string). No reply
     * is expected, so this never blocks on a waiter. */
    char hex[LAN_MAX_ADV_HEX + 1];
    if (dm_hex_encode(data ? data : (const uint8_t *) "", len, hex, sizeof(hex)) != 0)
        return -1;
    char msg[1024];
    int n = snprintf(msg, sizeof(msg), "{\"type\":\"ADV\",\"dataHex\":\"%s\"}", hex);
    if (n <= 0 || (size_t) n >= sizeof(msg))
        return -1;
    return relay_send_text(msg);
}

int dm_lan_relay_scan(lan_room_t *out, int max)
{
    waiter_t w;
    if (relay_sync_call("SCAN_RESP", "{\"type\":\"SCAN\"}",
                        LAN_SYNC_TIMEOUT_MS, &w) != 0)
        return -1;
    int n = w.n_rooms < max ? w.n_rooms : max;
    if (out && n > 0)
        memcpy(out, w.rooms, sizeof(lan_room_t) * (size_t) n);
    return n;
}

int dm_lan_relay_sync_members(lan_member_t *out, int max)
{
    waiter_t w;
    if (relay_sync_call("SYNC", "{\"type\":\"SYNC\"}",
                        LAN_SYNC_TIMEOUT_MS, &w) != 0)
        return -1;
    int n = w.n_members < max ? w.n_members : max;
    if (out && n > 0)
        memcpy(out, w.members, sizeof(lan_member_t) * (size_t) n);
    return n;
}

int dm_lan_relay_members_snapshot(lan_member_t *out, int max)
{
    pthread_mutex_lock(&g_mu);
    if (!g_in_room) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    int n = g_n_members < max ? g_n_members : max;
    for (int i = 0; i < n; i++) {
        memset(&out[i], 0, sizeof(out[i]));
        snprintf(out[i].username, sizeof(out[i].username), "%s", g_members[i].username);
        snprintf(out[i].virtual_ip, sizeof(out[i].virtual_ip), "%s", g_members[i].virtual_ip);
        out[i].is_host = g_members[i].is_host;
        out[i].online = g_members[i].online;
        snprintf(out[i].endpoint_host, sizeof(out[i].endpoint_host), "%s", g_members[i].endpoint_host);
        out[i].endpoint_port = g_members[i].endpoint_port;
        int adv_len = g_members[i].adv_len;
        if (adv_len > LAN_MAX_ADV_BYTES)
            adv_len = LAN_MAX_ADV_BYTES;
        if (adv_len > 0)
            memcpy(out[i].adv, g_members[i].adv, (size_t) adv_len);
        out[i].adv_len = adv_len;
        out[i].lc_version = g_members[i].lc_version;
    }
    pthread_mutex_unlock(&g_mu);
    return n;
}

int dm_lan_relay_connect_peer(const char *target_username,
                              char *endpoint_host, size_t host_cap,
                              int *endpoint_port, char *mode, size_t mode_cap)
{
    char user_esc[128];
    size_t pos = 0;
    if (json_esc_append(user_esc, sizeof(user_esc), &pos, target_username) != 0)
        return -1;
    char msg[512];
    int n = snprintf(msg, sizeof(msg), "{\"type\":\"CONNECT\",\"targetUsername\":%s}", user_esc);
    if (n <= 0 || (size_t) n >= sizeof(msg))
        return -1;
    waiter_t w;
    if (relay_sync_call("CONNECT_OK", msg, LAN_SYNC_TIMEOUT_MS, &w) != 0)
        return -1;
    if (endpoint_host)
        snprintf(endpoint_host, host_cap, "%s", w.target_host);
    if (endpoint_port)
        *endpoint_port = w.target_port;
    if (mode)
        snprintf(mode, mode_cap, "%s", w.mode);
    return 0;
}

int dm_lan_relay_self(lan_member_t *out)
{
    pthread_mutex_lock(&g_mu);
    if (!g_in_room) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    memset(out, 0, sizeof(*out));
    snprintf(out->username, sizeof(out->username), "%s", g_username);
    snprintf(out->virtual_ip, sizeof(out->virtual_ip), "%s", g_virtual_ip);
    member_state_t *m = member_find(g_username);
    out->is_host = m ? m->is_host : 0;
    out->online = 1;
    pthread_mutex_unlock(&g_mu);
    return 0;
}

/* ------------------------------------------------------------------ */
/* Public API: game traffic                                            */
/* ------------------------------------------------------------------ */

int dm_lan_relay_send_udp(uint32_t src_ip, uint32_t dst_ip,
                          uint16_t src_port, uint16_t dst_port,
                          const void *data, size_t len)
{
    if (!g_started || !g_transport_up)
        return -1;
    /* Direct path first when a punch succeeded for this peer; a failed
     * direct send falls through to the relay, never drops the packet. */
    char dst_str[16];
    struct in_addr a = {dst_ip};
    if (inet_ntop(AF_INET, &a, dst_str, sizeof(dst_str))) {
        pthread_mutex_lock(&g_mu);
        p2p_peer_t *peer = peer_find(dst_str);
        int direct_up = peer && peer->state == LAN_P2P_UP;
        pthread_mutex_unlock(&g_mu);
        if (direct_up && dm_lan_p2p_send_udp(dst_str, src_port, dst_port, data, len) == (int) len)
            return (int) len;
    }
    uint8_t frame[LAN_MAX_FRAME];
    int flen = dm_lan_frame_encode(src_ip, dst_ip, src_port, dst_port,
                                   data, len, frame, sizeof(frame));
    if (flen < 0)
        return -1;
    uint8_t buf[2 + LAN_MAX_FRAME];
    buf[0] = (uint8_t) ((flen >> 8) & 0xff);
    buf[1] = (uint8_t) (flen & 0xff);
    memcpy(buf + 2, frame, (size_t) flen);
    ssize_t w = write(g_pipe_out[1], buf, (size_t) flen + 2);
    if (w != (ssize_t) (flen + 2)) {
        g_frames_dropped++;
        return -1;
    }
    return (int) len;
}

int dm_lan_relay_recv_pipe(void)
{
    return g_started ? g_pipe_in[0] : -1;
}

/* ------------------------------------------------------------------ */
/* P2P hole punching (B-line integration point)                       */
/*                                                                     */
/* The signaling is wired here; the punch mechanics live in            */
/* stun_client.c (public endpoint + NAT type) and punch_client.c       */
/* (the punch state machine). One UDP socket carries all three: the    */
/* STUN probe, the punch packets and the direct game frames must all   */
/* leave from the same local port, or the router hands them different  */
/* public mappings. Until a punch succeeds, all game traffic goes      */
/* through the relay -- the fallback is automatic because the relay    */
/* keeps forwarding either way.                                        */
/*                                                                     */
/* Flow: dm_lan_p2p_start() arms the attempt (the STUN probe runs in   */
/* a helper thread and reports our endpoint with ENDPOINT); the relay  */
/* thread delivers the peer's endpoint (PEER_ENDPOINT / CONNECT_OK /   */
/* SYNC) and maybe_start_punch_locked() starts the punch once both      */
/* endpoints are known. The relay thread polls the P2P socket, feeds   */
/* punch packets to the state machine, and injects direct game frames  */
/* into the inbound pipe exactly like relayed ones.                    */
/* ------------------------------------------------------------------ */

int dm_lan_p2p_start(const char *peer_ip)
{
    if (!dm_lan_p2p_enabled()) {
        LAN_LOG("hole punching is off (DM_LAN_P2P=0); staying on the relay");
        return -1;
    }
    pthread_mutex_lock(&g_mu);
    if (!g_started || !g_transport_up) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    if (p2p_ensure_socket_locked() != 0) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    p2p_peer_t *peer = peer_get(peer_ip);
    if (!peer) {
        pthread_mutex_unlock(&g_mu);
        return -1;
    }
    p2p_kick_stun_locked();
    maybe_start_punch_locked(peer);
    pthread_mutex_unlock(&g_mu);
    return 0;
}

lan_p2p_state_t dm_lan_p2p_state(const char *peer_ip)
{
    pthread_mutex_lock(&g_mu);
    p2p_peer_t *peer = peer_find(peer_ip);
    lan_p2p_state_t s = peer ? peer->state : LAN_P2P_OFF;
    pthread_mutex_unlock(&g_mu);
    return s;
}

int dm_lan_p2p_peer_endpoint(const char *peer_ip, char *host_out, size_t host_cap,
                             int *port_out)
{
    pthread_mutex_lock(&g_mu);
    p2p_peer_t *peer = peer_find(peer_ip);
    if (!peer || !peer->endpoint_host[0]) {
        member_state_t *m = member_find_ip(peer_ip);
        if (!m || !m->endpoint_host[0]) {
            pthread_mutex_unlock(&g_mu);
            return -1;
        }
        snprintf(host_out, host_cap, "%s", m->endpoint_host);
        if (port_out)
            *port_out = m->endpoint_port;
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    snprintf(host_out, host_cap, "%s", peer->endpoint_host);
    if (port_out)
        *port_out = peer->endpoint_port;
    pthread_mutex_unlock(&g_mu);
    return 0;
}

int dm_lan_p2p_send_udp(const char *peer_ip,
                        uint16_t src_port, uint16_t dst_port,
                        const void *data, size_t len)
{
    pthread_mutex_lock(&g_mu);
    p2p_peer_t *peer = peer_find(peer_ip);
    int fd = g_p2p_fd;
    char host[65] = "";
    int port = 0;
    int up = peer && peer->state == LAN_P2P_UP &&
             peer_endpoint_locked(peer, host, sizeof(host), &port) == 0;
    uint32_t src_ip = g_virtual_ip_nbo;
    pthread_mutex_unlock(&g_mu);
    if (!up || fd < 0 || !host[0] || !port)
        return -1;
    struct in_addr dst_a;
    if (inet_pton(AF_INET, peer_ip, &dst_a) != 1)
        return -1;
    uint8_t frame[LAN_MAX_FRAME];
    int flen = dm_lan_frame_encode(src_ip, dst_a.s_addr, src_port, dst_port,
                                   data, len, frame, sizeof(frame));
    if (flen < 0)
        return -1;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    if (inet_pton(AF_INET, host, &a.sin_addr) != 1)
        return -1;
    a.sin_port = htons((uint16_t) port);
    ssize_t n = sendto(fd, frame, (size_t) flen, 0, (struct sockaddr *) &a, sizeof(a));
    return n == flen ? (int) len : -1;
}

int dm_lan_p2p_on_packet(const uint8_t *data, size_t len,
                         const char *src_host, int src_port)
{
    if (len < 10 || memcmp(data, "NX2A-PUNCH", 10) != 0)
        return 0;
    struct in_addr src_a;
    if (inet_pton(AF_INET, src_host, &src_a) != 1)
        return 1;   /* a punch packet from an unparsable address: consume it */
    int64_t now = lan_now_ms();
    pthread_mutex_lock(&g_mu);
    p2p_peer_t *peer = peer_find_by_endpoint(src_host, src_port);
    if (!peer) {
        /* No peer matches this endpoint yet: the peer punched before its
         * PEER_ENDPOINT reached us. Remember it; maybe_start_punch picks
         * it up and goes direct without a redundant attempt. */
        for (int i = 0; i < LAN_MAX_MEMBERS; i++) {
            if (!g_pending_punch[i].host[0] ||
                (strcmp(g_pending_punch[i].host, src_host) == 0 &&
                 g_pending_punch[i].port == src_port)) {
                snprintf(g_pending_punch[i].host, sizeof(g_pending_punch[i].host), "%s", src_host);
                g_pending_punch[i].port = src_port;
                g_pending_punch[i].at_ms = now;
                break;
            }
        }
        pthread_mutex_unlock(&g_mu);
        return 1;
    }
    char vip[16] = "";
    snprintf(vip, sizeof(vip), "%s", peer->peer_ip);
    int became_direct = 0;
    int rtt = 0;
    if (peer->state == LAN_P2P_TRYING || peer->state == LAN_P2P_OFF) {
        if (!peer->punch_inited) {
            uint32_t node_id = g_virtual_ip_nbo ? (ntohl(g_virtual_ip_nbo) & 0xff) : 0;
            punch_init(&peer->punch, node_id, p2p_send_cb, NULL);
            peer->punch_inited = 1;
        }
        punch_on_packet(&peer->punch, data, len, src_a.s_addr, (uint16_t) src_port, now);
        if (peer->punch.state == PUNCH_DIRECT) {
            peer->state = LAN_P2P_UP;
            rtt = (int) (now - peer->punch.started_ms);
            peer->rtt_ms = rtt;
            snprintf(peer->mode, sizeof(peer->mode), "p2p");
            became_direct = 1;
        }
    } else if (peer->state == LAN_P2P_UP) {
        /* Stray punch packets after success: consume them and refresh
         * the silence timer so the path is not dropped mid-game. */
        punch_on_packet(&peer->punch, data, len, src_a.s_addr, (uint16_t) src_port, now);
    }
    pthread_mutex_unlock(&g_mu);
    if (became_direct)
        dm_lan_relay_punch_result(vip, 1, rtt);
    return 1;
}

int dm_lan_relay_report_endpoint(const char *host, int port, const char *nat_type)
{
    if (!g_started || !g_transport_up)
        return -1;
    char host_esc[256], nat_esc[128];
    size_t pos = 0;
    if (json_esc_append(host_esc, sizeof(host_esc), &pos, host) != 0)
        return -1;
    pos = 0;
    if (json_esc_append(nat_esc, sizeof(nat_esc), &pos,
                        nat_type ? nat_type : "unknown") != 0)
        return -1;
    char msg[1024];
    int n = snprintf(msg, sizeof(msg),
                     "{\"type\":\"ENDPOINT\",\"endpoint\":{\"host\":%s,\"port\":%d,"
                     "\"family\":\"ipv4\",\"natType\":%s},\"candidates\":[]}",
                     host_esc, port, nat_esc);
    if (n <= 0 || (size_t) n >= sizeof(msg))
        return -1;
    return relay_send_text(msg);
}

int dm_lan_relay_punch_result(const char *peer_ip, int ok, int rtt_ms)
{
    if (!g_started || !g_transport_up)
        return -1;
    char ip_esc[64];
    size_t pos = 0;
    if (json_esc_append(ip_esc, sizeof(ip_esc), &pos, peer_ip) != 0)
        return -1;
    char msg[512];
    int n;
    if (ok) {
        n = snprintf(msg, sizeof(msg),
                     "{\"type\":\"PUNCH_OK\",\"peerIp\":%s,\"rttMs\":%d,\"mode\":\"p2p\"}",
                     ip_esc, rtt_ms);
    } else {
        n = snprintf(msg, sizeof(msg),
                     "{\"type\":\"PUNCH_FAIL\",\"peerIp\":%s,\"reason\":\"punch_failed\"}",
                     ip_esc);
    }
    if (n <= 0 || (size_t) n >= sizeof(msg))
        return -1;
    return relay_send_text(msg);
}

/* ------------------------------------------------------------------ */
/* P2P helpers (B-line)                                                */
/*                                                                     */
/* All *_locked helpers run with g_mu held. The punch send callback    */
/* deliberately takes no lock: punch_tick runs with g_mu held, so a    */
/* lock there would deadlock; g_p2p_fd is only ever assigned once at   */
/* creation and cleared in dm_lan_relay_stop() after the relay thread  */
/* has been joined, so a plain read is safe.                           */
/* ------------------------------------------------------------------ */

/* P2P on/off switch: DM_LAN_P2P=0 disables hole punching (relay only).
 * Default on. Read once, like dm_lan_relay_on(). */
static int dm_lan_p2p_enabled(void)
{
    static int enabled = -1;
    if (enabled < 0) {
        const char *v = getenv("DM_LAN_P2P");
        enabled = !v || *v != '0';
        if (!enabled)
            LAN_LOG("hole punching is off (DM_LAN_P2P=0)");
    }
    return enabled;
}

/* Create the P2P UDP socket (bound to an ephemeral port) if needed. */
static int p2p_ensure_socket_locked(void)
{
    if (g_p2p_fd >= 0)
        return 0;
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0)
        return -1;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    a.sin_port = 0;
    if (bind(fd, (struct sockaddr *) &a, sizeof(a)) != 0) {
        close(fd);
        return -1;
    }
    set_nonblock(fd);
    g_p2p_fd = fd;
    return 0;
}

/* Send one punch packet to the peer's public endpoint, on the P2P socket.
 * This is the punch machine's send callback (see punch_client.h). */
static int p2p_send_cb(void *ctx, const void *data, size_t len, uint32_t ip, uint16_t port)
{
    (void) ctx;
    int fd = g_p2p_fd;   /* plain read: see the section header above */
    if (fd < 0)
        return -1;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = ip;
    a.sin_port = htons(port);
    ssize_t n = sendto(fd, data, len, 0, (struct sockaddr *) &a, sizeof(a));
    return n == (ssize_t) len ? 0 : -1;
}

/* Find the peer whose public endpoint matches host:port (peer record
 * first, member list as fallback). g_mu held. */
static p2p_peer_t *peer_find_by_endpoint(const char *host, int port)
{
    for (int i = 0; i < LAN_MAX_MEMBERS; i++) {
        if (!g_peers[i].peer_ip[0])
            continue;
        if (g_peers[i].endpoint_host[0] &&
            strcmp(g_peers[i].endpoint_host, host) == 0 &&
            g_peers[i].endpoint_port == port)
            return &g_peers[i];
        member_state_t *m = member_find_ip(g_peers[i].peer_ip);
        if (m && m->endpoint_host[0] &&
            strcmp(m->endpoint_host, host) == 0 &&
            m->endpoint_port == port)
            return &g_peers[i];
    }
    return NULL;
}

/* Resolve a peer's public endpoint (peer record first, member list as
 * fallback). Returns 0 on success. g_mu held. */
static int peer_endpoint_locked(p2p_peer_t *peer, char *host_out, size_t host_cap,
                                int *port_out)
{
    if (peer->endpoint_host[0]) {
        snprintf(host_out, host_cap, "%s", peer->endpoint_host);
        if (port_out)
            *port_out = peer->endpoint_port;
        return 0;
    }
    member_state_t *m = member_find_ip(peer->peer_ip);
    if (m && m->endpoint_host[0]) {
        snprintf(host_out, host_cap, "%s", m->endpoint_host);
        if (port_out)
            *port_out = m->endpoint_port;
        return 0;
    }
    return -1;
}

/* Reset all punch state (room left or closed). The socket stays open for
 * the next room. g_mu held. */
static void p2p_reset_locked(void)
{
    memset(g_peers, 0, sizeof(g_peers));
    memset(g_pending_punch, 0, sizeof(g_pending_punch));
    g_our_endpoint_host[0] = '\0';
    g_our_endpoint_port = 0;
    g_our_nat[0] = '\0';
    g_stun_started = 0;
    g_stun_done = 0;
    g_p2p_unavailable = 0;
    /* Bump the generation so a STUN helper still running from the old
     * session drops its result instead of reporting a stale endpoint. */
    g_stun_gen++;
}

/* Start the punch toward a peer once both endpoints are known. Called
 * whenever a piece arrives: our STUN result, the peer's endpoint
 * (PEER_ENDPOINT / CONNECT_OK / SYNC), or an explicit dm_lan_p2p_start().
 * No-ops unless everything is in place. g_mu held. */
static void maybe_start_punch_locked(p2p_peer_t *peer)
{
    if (!peer || !dm_lan_p2p_enabled() || g_p2p_unavailable)
        return;
    if (peer->state != LAN_P2P_OFF)
        return;   /* already trying, up, or failed */
    if (!g_stun_done || !g_our_endpoint_host[0])
        return;   /* STUN still running: the STUN thread retries this peer */
    char host[65];
    int port = 0;
    if (peer_endpoint_locked(peer, host, sizeof(host), &port) != 0 ||
        !host[0] || !port)
        return;   /* no peer endpoint yet */
    if (p2p_ensure_socket_locked() != 0) {
        peer->state = LAN_P2P_FAILED;
        return;
    }
    int64_t now = lan_now_ms();
    if (!peer->punch_inited) {
        /* Node id for the punch packet: the last octet of our virtual IP
         * (host .1, guest .2, ...): unique per room member, no LDN state. */
        uint32_t node_id = g_virtual_ip_nbo ? (ntohl(g_virtual_ip_nbo) & 0xff) : 0;
        punch_init(&peer->punch, node_id, p2p_send_cb, NULL);
        peer->punch_inited = 1;
    }
    struct in_addr a;
    if (inet_pton(AF_INET, host, &a) != 1)
        return;
    /* The peer may have punched us before we knew its endpoint: its
     * punch packet is in the pending list, so the path is already
     * proven. Start the machine anyway (it sends our punch packet back:
     * the peer needs one to confirm its own direction), then mark the
     * path up at once instead of waiting for a second packet. */
    for (int i = 0; i < LAN_MAX_MEMBERS; i++) {
        if (g_pending_punch[i].host[0] &&
            strcmp(g_pending_punch[i].host, host) == 0 &&
            g_pending_punch[i].port == port &&
            now - g_pending_punch[i].at_ms < 30000) {
            if (punch_start(&peer->punch, a.s_addr, (uint16_t) port, now) == 0) {
                peer->punch.state = PUNCH_DIRECT;
                peer->punch.last_direct_rx_ms = now;
                peer->state = LAN_P2P_UP;
                peer->rtt_ms = (int) (now - g_pending_punch[i].at_ms);
                snprintf(peer->mode, sizeof(peer->mode), "p2p");
                LAN_LOG("punch ok: direct path to %s (peer punched first)", peer->peer_ip);
                dm_lan_relay_punch_result(peer->peer_ip, 1, peer->rtt_ms);
            } else {
                peer->state = LAN_P2P_FAILED;
            }
            g_pending_punch[i].host[0] = '\0';
            return;
        }
    }
    if (punch_start(&peer->punch, a.s_addr, (uint16_t) port, now) == 0)
        peer->state = LAN_P2P_TRYING;
    else
        peer->state = LAN_P2P_FAILED;
}

/* STUN probe thread: runs the probe on a dup of the P2P socket (the relay
 * thread keeps polling the original, and dm_lan_relay_stop() can close it
 * without pulling the socket out from under the probe), reports our public
 * endpoint, then starts the punch for every peer whose endpoint is known.
 * Symmetric NAT and STUN failure both mean relay-only for this session. */
static void *p2p_stun_thread(void *arg)
{
    int fd = (int) (intptr_t) arg;
    unsigned gen = 0;
    pthread_mutex_lock(&g_mu);
    gen = g_stun_gen;
    pthread_mutex_unlock(&g_mu);
    pthread_setname_np(pthread_self(), "lan-p2p-stun");
    struct stun_info info;
    int r = stun_detect_on_fd(fd, &info, 5000);
    close(fd);
    pthread_mutex_lock(&g_mu);
    if (gen != g_stun_gen) {
        /* A room was left (or the relay stopped) while we probed: this
         * result belongs to a dead session. Drop it. */
        pthread_mutex_unlock(&g_mu);
        return NULL;
    }
    g_stun_done = 1;
    if (r == 0 && info.nat_type != STUN_NAT_SYMMETRIC &&
        info.nat_type != STUN_NAT_UNKNOWN) {
        snprintf(g_our_endpoint_host, sizeof(g_our_endpoint_host), "%s", info.public_ip_str);
        g_our_endpoint_port = info.public_port;
        snprintf(g_our_nat, sizeof(g_our_nat), "%s", stun_nat_type_name(info.nat_type));
        /* Report before starting punches: the relay forwards it as
         * PEER_ENDPOINT, so the peer can punch back. */
        dm_lan_relay_report_endpoint(g_our_endpoint_host, g_our_endpoint_port, g_our_nat);
        for (int i = 0; i < LAN_MAX_MEMBERS; i++)
            if (g_peers[i].peer_ip[0])
                maybe_start_punch_locked(&g_peers[i]);
    } else {
        g_p2p_unavailable = 1;
        for (int i = 0; i < LAN_MAX_MEMBERS; i++)
            if (g_peers[i].peer_ip[0] && g_peers[i].state == LAN_P2P_OFF)
                g_peers[i].state = LAN_P2P_FAILED;
        LAN_LOG("hole punching unavailable (%s); staying on the relay",
                r == 0 ? "symmetric NAT" : "STUN failed");
    }
    pthread_mutex_unlock(&g_mu);
    return NULL;
}

/* Spawn the STUN helper once per session (no-op when already running or
 * when hole punching is off). g_mu held. */
static void p2p_kick_stun_locked(void)
{
    if (!dm_lan_p2p_enabled() || g_stun_started)
        return;
    if (p2p_ensure_socket_locked() != 0) {
        g_p2p_unavailable = 1;
        return;
    }
    int fd = dup(g_p2p_fd);
    if (fd < 0) {
        g_p2p_unavailable = 1;
        return;
    }
    g_stun_gen++;
    pthread_t th;
    if (pthread_create(&th, NULL, p2p_stun_thread, (void *) (intptr_t) fd) != 0) {
        close(fd);
        g_p2p_unavailable = 1;
        return;
    }
    pthread_detach(th);
    g_stun_started = 1;
}

/* Drain the P2P socket (relay thread only, after STUN is done). Punch
 * packets go to the state machine; anything else is a direct game frame
 * and is injected into the inbound pipe exactly like a relayed one. */
static void p2p_drain_socket(void)
{
    int fd;
    pthread_mutex_lock(&g_mu);
    fd = g_p2p_fd;
    pthread_mutex_unlock(&g_mu);
    if (fd < 0)
        return;
    for (int i = 0; i < 32; i++) {
        uint8_t buf[2048];
        struct sockaddr_in from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(fd, buf, sizeof(buf), 0, (struct sockaddr *) &from, &fl);
        if (n <= 0)
            return;
        char src_host[65] = "";
        struct in_addr a = { from.sin_addr.s_addr };
        inet_ntop(AF_INET, &a, src_host, sizeof(src_host));
        int src_port = ntohs(from.sin_port);
        if (dm_lan_p2p_on_packet(buf, (size_t) n, src_host, src_port) == 1)
            continue;
        /* A late STUN response looks like a malformed frame; drop it quietly.
         * The magic cookie (0x2112A442, bytes 4-7) identifies any STUN
         * message. The old check also required the Binding success type
         * (0x0101), so a Binding error response (0x0111) slipped through:
         * its first two bytes (0x01, 0x11) equal the frame header's DATA/UDP,
         * so it was delivered as a game packet (a 156-byte STUN error became
         * a 142B read, a 58-byte one a 44B read). A relay-framed game packet
         * can never carry the cookie here: bytes 4-7 hold IP bytes
         * (10.114.0.x), never 0x2112A442. */
        if (n >= 20 && memcmp(buf + 4, "\x21\x12\xa4\x42", 4) == 0)
            continue;
        pthread_mutex_lock(&g_mu);
        p2p_peer_t *peer = peer_find_by_endpoint(src_host, src_port);
        if (peer && peer->state == LAN_P2P_UP)
            punch_note_direct(&peer->punch, lan_now_ms());
        pthread_mutex_unlock(&g_mu);
        dispatch_binary(buf, (size_t) n);
    }
}

/* Tick every punch machine (relay thread, about every 100 ms). A timed-out
 * attempt and a direct path gone silent both fall back to the relay, and
 * the peer is told with PUNCH_FAIL. The sends happen after the lock is
 * released (they take the WS send mutex, never g_mu). */
static void p2p_tick_all(void)
{
    pthread_mutex_lock(&g_mu);
    if (!g_stun_done) {
        pthread_mutex_unlock(&g_mu);
        return;
    }
    int64_t now = lan_now_ms();
    char failed[LAN_MAX_MEMBERS][16];
    int n_failed = 0;
    for (int i = 0; i < LAN_MAX_MEMBERS; i++) {
        p2p_peer_t *peer = &g_peers[i];
        if (!peer->peer_ip[0] || !peer->punch_inited)
            continue;
        if (peer->state != LAN_P2P_TRYING && peer->state != LAN_P2P_UP)
            continue;
        enum punch_state s = punch_tick(&peer->punch, now);
        if (s == PUNCH_RELAY) {
            peer->state = LAN_P2P_FAILED;
            snprintf(peer->mode, sizeof(peer->mode), "relay");
            snprintf(failed[n_failed], sizeof(failed[n_failed]), "%s", peer->peer_ip);
            n_failed++;
        }
    }
    for (int i = 0; i < LAN_MAX_MEMBERS; i++)
        if (g_pending_punch[i].host[0] && now - g_pending_punch[i].at_ms >= 30000)
            g_pending_punch[i].host[0] = '\0';
    pthread_mutex_unlock(&g_mu);
    for (int i = 0; i < n_failed; i++)
        dm_lan_relay_punch_result(failed[i], 0, 0);
}
