/*
 * lan_relay_test.c - two-process smoke test for lan_relay.c against a
 * real (local) relay server. Usage:
 *   WS_CLIENT_INSECURE=1 lan_relay_test host  wss://127.0.0.1:8446/nx2a-lan
 *   WS_CLIENT_INSECURE=1 lan_relay_test guest <room-code> wss://127.0.0.1:8446/nx2a-lan
 * The host creates a room, prints its code, and waits for one game frame
 * on the inbound pipe. The guest joins, scans, syncs members, and sends
 * that frame (16 bytes, "hello from guest") to the host's virtual IP.
 * Exit code 0 on success. The password is a throwaway test value.
 *
 * Advertise data: the host creates with lcVersion 8317 and advertises a
 * 372-byte payload (the size the Rockman EXE host sends). The guest
 * checks the room it scans carries adv_size 372, the bytes byte-for-byte
 * and lc_version 8317, and that the host member's SYNC entry and the
 * member snapshot carry the same advertise data.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <poll.h>
#include <arpa/inet.h>

#include "lan_relay.h"

#define ADV_LEN 372
#define ADV_VERSION 8317
/* The guest's lc_version: distinct from the host's 8317 so the host can
 * tell whose version it is seeing in the member list. */
#define GUEST_VERSION 8318

/* The host's 16-byte session random: a fixed pattern so the guest can
 * verify it arrives byte-for-byte (via SCAN_RESP randomHex and SYNC). */
static const uint8_t HOST_RANDOM[16] = {
    0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
    0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff
};

/* The host's 16-byte network session id: a fixed pattern, distinct from
 * HOST_RANDOM, so the guest can verify it arrives byte-for-byte (via
 * SCAN_RESP sessionHex and SYNC) and adopts it verbatim. */
static const uint8_t HOST_SESSION[16] = {
    0xfe, 0xdc, 0xba, 0x98, 0x76, 0x54, 0x32, 0x10,
    0x01, 0x23, 0x45, 0x67, 0x89, 0xab, 0xcd, 0xef
};

/* The advertise payload pattern (same as ws_test's): (i*7+3)&0xff. */
static void adv_fill(uint8_t *buf, size_t len)
{
    for (size_t i = 0; i < len; i++)
        buf[i] = (uint8_t) ((i * 7 + 3) & 0xff);
}

static int adv_check(const uint8_t *buf, int len)
{
    if (len != ADV_LEN)
        return -1;
    uint8_t want[ADV_LEN];
    adv_fill(want, ADV_LEN);
    return memcmp(buf, want, ADV_LEN) == 0 ? 0 : -1;
}

static int read_exact(int fd, void *buf, size_t n, int timeout_ms)
{
    uint8_t *p = buf;
    while (n > 0) {
        struct pollfd pfd = {fd, POLLIN, 0};
        if (poll(&pfd, 1, timeout_ms) <= 0)
            return -1;
        ssize_t r = read(fd, p, n);
        if (r <= 0)
            return -1;
        p += r;
        n -= (size_t) r;
    }
    return 0;
}

static int run_host(void)
{
    char code[8] = "";
    if (dm_lan_relay_create("Host", "testpw123", "TestRoom", code, ADV_VERSION, HOST_RANDOM, HOST_SESSION) != 0) {
        fprintf(stderr, "[lan_relay_test] host: create failed\n");
        return 1;
    }
    printf("ROOM %s\n", code);
    fflush(stdout);
    /* Advertise a 372-byte payload right after CREATE (what the game's
     * SetAdvertiseData does once the room exists). */
    uint8_t adv[ADV_LEN];
    adv_fill(adv, ADV_LEN);
    if (dm_lan_relay_advertise(adv, ADV_LEN) != 0) {
        fprintf(stderr, "[lan_relay_test] host: advertise failed\n");
        return 1;
    }
    printf("[lan_relay_test] host: advertised %d bytes, lcVersion %d\n", ADV_LEN, ADV_VERSION);
    fflush(stdout);
    lan_member_t self;
    if (dm_lan_relay_self(&self) != 0) {
        fprintf(stderr, "[lan_relay_test] host: no self member\n");
        return 1;
    }
    printf("[lan_relay_test] host: room %s, self %s (%s)\n", code, self.username, self.virtual_ip);
    fflush(stdout);

    int pfd = dm_lan_relay_recv_pipe();
    if (pfd < 0) {
        fprintf(stderr, "[lan_relay_test] host: no recv pipe\n");
        return 1;
    }
    /* The guest sends two frames: the 16-byte greeting, then a 108-byte
     * one (the size of the game's lobby broadcast; the old 76-byte frame
     * cap rejected it at the encoder, alpha09 room QPGCY2). Both must
     * arrive byte-for-byte. */
    for (int want = 0; want < 2; want++) {
        uint8_t lenb[2];
        if (read_exact(pfd, lenb, 2, 20000) != 0) {
            fprintf(stderr, "[lan_relay_test] host: timed out waiting for frame %d\n", want);
            return 1;
        }
        size_t flen = ((size_t) lenb[0] << 8) | lenb[1];
        if (flen > LAN_MAX_FRAME) {
            fprintf(stderr, "[lan_relay_test] host: bad frame length %zu\n", flen);
            return 1;
        }
        uint8_t frame[LAN_MAX_FRAME];
        if (read_exact(pfd, frame, flen, 5000) != 0) {
            fprintf(stderr, "[lan_relay_test] host: short frame\n");
            return 1;
        }
        uint32_t src = 0, dst = 0;
        uint16_t sport = 0, dport = 0;
        const uint8_t *payload = NULL;
        long plen = dm_lan_frame_decode(frame, flen, &src, &dst, &sport, &dport, &payload);
        if (plen < 0) {
            fprintf(stderr, "[lan_relay_test] host: frame decode failed\n");
            return 1;
        }
        char src_s[16] = "", dst_s[16] = "";
        struct in_addr a = {src};
        inet_ntop(AF_INET, &a, src_s, sizeof(src_s));
        a.s_addr = dst;
        inet_ntop(AF_INET, &a, dst_s, sizeof(dst_s));
        if (strcmp(src_s, "10.114.0.2") != 0 || strcmp(dst_s, "10.114.0.1") != 0 ||
            sport != 12345 || dport != 12345) {
            fprintf(stderr, "[lan_relay_test] host: frame %d endpoints wrong (%s:%u -> %s:%u)\n",
                    want, src_s, sport, dst_s, dport);
            return 1;
        }
        if (want == 0) {
            printf("[lan_relay_test] host: frame %ld bytes %s:%u -> %s:%u: \"%.*s\"\n",
                   plen, src_s, sport, dst_s, dport, (int) plen, payload);
            fflush(stdout);
            if (plen != 16 || memcmp(payload, "hello from guest", 16) != 0) {
                fprintf(stderr, "[lan_relay_test] host: frame contents wrong\n");
                return 1;
            }
            printf("[lan_relay_test] host: frame OK\n");
        } else {
            uint8_t want108[108];
            for (int i = 0; i < 108; i++)
                want108[i] = (uint8_t) ((i * 7 + 3) & 0xff);
            printf("[lan_relay_test] host: frame %ld bytes %s:%u -> %s:%u (108-byte pattern)\n",
                   plen, src_s, sport, dst_s, dport);
            fflush(stdout);
            if (plen != 108 || memcmp(payload, want108, 108) != 0) {
                fprintf(stderr, "[lan_relay_test] host: 108-byte frame contents wrong (len %ld)\n", plen);
                return 1;
            }
            printf("[lan_relay_test] host: 108-byte frame OK\n");
        }
        fflush(stdout);
    }
    printf("[lan_relay_test] host: p2p state toward guest: %d (0 off, 3 failed)\n",
           (int) dm_lan_p2p_state("10.114.0.2"));
    /* The guest's lc_version must reach the host's member list: the
     * alpha10 device run showed the guest at lc_version 0 on the host
     * (JOIN carried no lcVersion), so the host never progressed the
     * session and the guest never replied. Retry briefly: the
     * MEMBER_JOINED carrying it arrives just before the frames. */
    int guest_ver = -1;
    for (int attempt = 0; attempt < 10 && guest_ver != GUEST_VERSION; attempt++) {
        lan_member_t members[LAN_MAX_MEMBERS];
        int n = dm_lan_relay_members_snapshot(members, LAN_MAX_MEMBERS);
        for (int i = 0; i < n; i++)
            if (strcmp(members[i].username, "Guest") == 0)
                guest_ver = members[i].lc_version;
        if (guest_ver != GUEST_VERSION)
            usleep(200000);
    }
    printf("[lan_relay_test] host: guest member lc_version %d (want %d)\n",
           guest_ver, GUEST_VERSION);
    fflush(stdout);
    if (guest_ver != GUEST_VERSION) {
        fprintf(stderr, "[lan_relay_test] host: guest lc_version wrong (%d, want %d)\n",
                guest_ver, GUEST_VERSION);
        return 1;
    }
    return 0;
}

static int run_guest(const char *code)
{
    if (dm_lan_relay_join(code, "Guest", "testpw123", GUEST_VERSION) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: join failed\n");
        return 1;
    }
    lan_member_t self;
    if (dm_lan_relay_self(&self) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: no self member\n");
        return 1;
    }
    printf("[lan_relay_test] guest: joined %s, self %s (%s)\n", code, self.username, self.virtual_ip);
    fflush(stdout);

    lan_room_t rooms[LAN_MAX_ROOMS];
    /* The host advertises right after CREATE, but the ADV and the SCAN
     * are on different connections: retry a few times so a slow relay
     * cannot flake the check. */
    int n = 0;
    const lan_room_t *room = NULL;
    for (int attempt = 0; attempt < 5 && !room; attempt++) {
        int n = dm_lan_relay_scan(rooms, LAN_MAX_ROOMS);
        if (n < 1) {
            fprintf(stderr, "[lan_relay_test] guest: scan found no rooms\n");
            return 1;
        }
        for (int i = 0; i < n; i++) {
            if (strcmp(rooms[i].room_code, code) == 0) {
                room = &rooms[i];
                break;
            }
        }
        if (room && (room->host_adv_len != ADV_LEN || room->lc_version != ADV_VERSION ||
                     !room->has_random || memcmp(room->random, HOST_RANDOM, 16) != 0 ||
                     !room->has_session || memcmp(room->session, HOST_SESSION, 16) != 0)) {
            /* Room listed but the advertise data / version / random /
             * session has not landed yet. */
            room = NULL;
            sleep(1);
        }
    }
    if (!room) {
        fprintf(stderr, "[lan_relay_test] guest: room %s never showed adv/lc_version/random/session\n", code);
        return 1;
    }
    printf("[lan_relay_test] guest: scan found %d room(s), %s (%s) adv %d bytes lc_version %d\n",
           1, room->room_code, room->room_name, room->host_adv_len, room->lc_version);
    fflush(stdout);
    if (adv_check(room->host_adv, room->host_adv_len) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: room advertise bytes wrong\n");
        return 1;
    }
    printf("[lan_relay_test] guest: room advertise data OK\n");
    fflush(stdout);
    printf("[lan_relay_test] guest: room session random OK (matches the host's 16 bytes)\n");
    fflush(stdout);
    printf("[lan_relay_test] guest: room session id OK (matches the host's 16 bytes)\n");
    fflush(stdout);

    lan_member_t members[LAN_MAX_MEMBERS];
    n = dm_lan_relay_sync_members(members, LAN_MAX_MEMBERS);
    if (n != 2) {
        fprintf(stderr, "[lan_relay_test] guest: sync members = %d, want 2\n", n);
        return 1;
    }
    const char *host_ip = NULL;
    const lan_member_t *host_member = NULL;
    for (int i = 0; i < n; i++)
        if (members[i].is_host) {
            host_ip = members[i].virtual_ip;
            host_member = &members[i];
        }
    if (!host_ip) {
        fprintf(stderr, "[lan_relay_test] guest: no host in member list\n");
        return 1;
    }
    printf("[lan_relay_test] guest: host is %s\n", host_ip);
    fflush(stdout);
    if (adv_check(host_member->adv, host_member->adv_len) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: host member advertise bytes wrong (len %d)\n",
                host_member->adv_len);
        return 1;
    }
    printf("[lan_relay_test] guest: host member advertise data OK\n");
    fflush(stdout);
    /* The room's session random, as SYNC reports it (room-level): the
     * LDN layer refreshes g_info.ldn.random from this, so the guest
     * derives the same session keys as the host. */
    uint8_t rr[16];
    if (!dm_lan_relay_room_random(rr) || memcmp(rr, HOST_RANDOM, 16) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: room session random wrong after SYNC\n");
        return 1;
    }
    printf("[lan_relay_test] guest: room session random OK after SYNC\n");
    fflush(stdout);
    /* The room's network session id, as SYNC reports it (room-level):
     * the LDN layer refreshes g_info.id.session from this, so the guest
     * adopts the host's session verbatim. */
    uint8_t rs[16];
    if (!dm_lan_relay_room_session(rs) || memcmp(rs, HOST_SESSION, 16) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: room session id wrong after SYNC\n");
        return 1;
    }
    printf("[lan_relay_test] guest: room session id OK after SYNC\n");
    fflush(stdout);

    /* The two functions hle_ldn.c's Connect path uses: the cached
     * snapshot (no round trip) and the CONNECT call that nudges the
     * host with our endpoint so the punch can start. */
    n = dm_lan_relay_members_snapshot(members, LAN_MAX_MEMBERS);
    if (n != 2) {
        fprintf(stderr, "[lan_relay_test] guest: snapshot members = %d, want 2\n", n);
        return 1;
    }
    const lan_member_t *snap_host = NULL;
    for (int i = 0; i < n; i++)
        if (members[i].is_host)
            snap_host = &members[i];
    if (!snap_host || adv_check(snap_host->adv, snap_host->adv_len) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: snapshot host advertise bytes wrong\n");
        return 1;
    }
    printf("[lan_relay_test] guest: snapshot host advertise data OK\n");
    fflush(stdout);
    char ep_host[65] = ""; int ep_port = 0; char mode[8] = "";
    if (dm_lan_relay_connect_peer("Host", ep_host, sizeof(ep_host), &ep_port, mode, sizeof(mode)) != 0) {
        fprintf(stderr, "[lan_relay_test] guest: connect_peer failed\n");
        return 1;
    }
    printf("[lan_relay_test] guest: connect to Host: mode %s, endpoint %s:%d\n", mode, ep_host, ep_port);
    fflush(stdout);

    /* Arm the punch toward the host (what hle_ldn.c's Connect does). On
     * this VM STUN fails (the sandbox blocks UDP), so no punch starts
     * and the frame below still goes through the relay -- that fallback
     * is the point. On a real network the state goes UP here. */
    if (dm_lan_p2p_start(host_ip) == 0)
        printf("[lan_relay_test] guest: punch armed toward %s, state %d\n",
               host_ip, (int) dm_lan_p2p_state(host_ip));
    fflush(stdout);

    struct in_addr src_a, dst_a;
    if (inet_pton(AF_INET, self.virtual_ip, &src_a) != 1 ||
        inet_pton(AF_INET, host_ip, &dst_a) != 1) {
        fprintf(stderr, "[lan_relay_test] guest: bad virtual IP\n");
        return 1;
    }
    static const char msg[] = "hello from guest";
    if (dm_lan_relay_send_udp(src_a.s_addr, dst_a.s_addr, 12345, 12345,
                              msg, sizeof(msg) - 1) != (int) (sizeof(msg) - 1)) {
        fprintf(stderr, "[lan_relay_test] guest: send_udp failed\n");
        return 1;
    }
    printf("[lan_relay_test] guest: frame sent\n");
    fflush(stdout);
    /* Second frame: 108 bytes, the size of the game's lobby broadcast.
     * The old 76-byte frame cap rejected it at the encoder (alpha09),
     * so a guest that only ever sent 16-byte frames never caught it. */
    uint8_t big[108];
    for (int i = 0; i < 108; i++)
        big[i] = (uint8_t) ((i * 7 + 3) & 0xff);
    if (dm_lan_relay_send_udp(src_a.s_addr, dst_a.s_addr, 12345, 12345,
                              big, sizeof(big)) != (int) sizeof(big)) {
        fprintf(stderr, "[lan_relay_test] guest: 108-byte send_udp failed\n");
        return 1;
    }
    printf("[lan_relay_test] guest: 108-byte frame sent\n");
    fflush(stdout);
    sleep(1);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "usage: %s host <url> | %s guest <room> <url>\n", argv[0], argv[0]);
        return 1;
    }
    const char *url = argv[argc - 1];
    setenv("DM_LAN_RELAY_URL", url, 1);
    if (dm_lan_relay_start() != 0) {
        fprintf(stderr, "[lan_relay_test] error: relay start failed\n");
        return 1;
    }
    printf("[lan_relay_test] connected to %s\n", url);
    fflush(stdout);
    int rc;
    if (strcmp(argv[1], "host") == 0)
        rc = run_host();
    else if (strcmp(argv[1], "guest") == 0 && argc == 4)
        rc = run_guest(argv[2]);
    else {
        fprintf(stderr, "usage: %s host <url> | %s guest <room> <url>\n", argv[0], argv[0]);
        rc = 1;
    }
    dm_lan_relay_stop();
    printf("[lan_relay_test] %s\n", rc == 0 ? "all OK" : "FAILED");
    return rc;
}
