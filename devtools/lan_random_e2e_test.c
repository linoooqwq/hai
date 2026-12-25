/*
 * lan_random_e2e_test.c - end-to-end test for the room-level session
 * random (ldn.random) and network session id (id.session) through the
 * real relay, driving the HLE the way the game does (ldn_create /
 * ldn_scan / ldn_connect / GetSecurityParameter).
 *
 * The alpha11 device run showed the guest receiving lobby packets but
 * never sending: the guest's ldn.random was 16 zero bytes (scan
 * synthesis, never refreshed) while the host's was 16 random bytes from
 * arc4random_buf at CreateNetwork -- and the game's session keys come
 * from those 16 bytes. This pins the fix: after the guest joins,
 * its g_info.ldn.random must equal the host's 16 bytes (carried on
 * CREATE as randomHex, relayed in SCAN_RESP / SYNC, decoded by the
 * scan synthesis and refreshed by relay_refresh_nodes). It also pins
 * the direction-1 diagnostic: the host must see the guest's
 * lc_version (8317) in its GetNetworkInfo.
 *
 * The alpha13 device run then showed the same symptom with random
 * fully correct, and the session id different on both sides: the
 * host's is 16 random bytes, the guest's was 6 bytes of room code +
 * 10 zero bytes (the scan synthesis stashed the room code in
 * id.session). This pins the session fix the same way: after the guest
 * joins, its g_info.id.session (scan, connect, and what
 * GetSecurityParameter returns) must equal the host's 16 bytes
 * (carried on CREATE as sessionHex, relayed in SCAN_RESP / SYNC /
 * JOIN_OK, decoded by the scan synthesis and refreshed by
 * relay_refresh_nodes). The room code now lives in the scan table
 * (g_scan_room_code), keyed by session, so Connect still finds it.
 *
 * Usage:
 *   lan_random_e2e_test host <url>
 *   lan_random_e2e_test guest <room-code> <host-random-hex> <host-session-hex> <url>
 * The host prints ROOM <code>, RANDOM <32 hex> and SESSION <32 hex>;
 * the driver passes all three to the guest. The LDN/socket sources are
 * #included (not linked) so the test can call their static functions
 * directly. HLE_FORCE_BIG is redefined to a plain function (as in
 * lan_worker_notify_test.c).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <time.h>
#include <arpa/inet.h>
#include <sys/socket.h>

#include "hle.h"

/* The state-change event stub counts signals. */
static volatile int g_sig_count;
void hle_signal_system_event(void *ev) { (void) ev; __atomic_add_fetch(&g_sig_count, 1, __ATOMIC_RELAXED); }
void hle_rebind_system_event(void *ev, int autoclear) { (void) ev; (void) autoclear; }
double dm_log_elapsed(void) { return 0; }
void dm_guest_sleep_ns(int64_t ns) { struct timespec ts = {(time_t)(ns / 1000000000ll), (long)(ns % 1000000000ll)}; nanosleep(&ts, NULL); }

#undef HLE_FORCE_BIG
#define HLE_FORCE_BIG(mangled, why, ret, cname, ...) \
    static ret cname(__VA_ARGS__); \
    __attribute__((used, DM_SECTION("swforce"))) static const hle_force_ent hle_force_##cname = {mangled, (void *)cname, why}; \
    static ret cname(__VA_ARGS__)
#include "hle_ldn.c"
#include "hle_socket.c"
#include "lan_relay.h"

#define TEST_PW "testpw123"
#define GUEST_VERSION 8317

static long long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int run_host(const char *url)
{
    setenv("DM_LAN", "1", 1);
    setenv("DM_LAN_REMOTE", "1", 1);
    setenv("DM_LAN_RELAY_URL", url, 1);
    setenv("DM_LAN_RELAY_PASSWORD", TEST_PW, 1);
    setenv("WS_CLIENT_INSECURE", "1", 1);
    if (ldn_init() != RES_OK) { fprintf(stderr, "[test] host: ldn init failed\n"); return 1; }
    g_ev = (void *) 1;
    if (ldn_reopen(ST_AP) != RES_OK) { fprintf(stderr, "[test] host: open AP failed\n"); return 1; }
    ldn_netconf nc;
    memset(&nc, 0, sizeof nc);
    nc.intent.lc_id = 0x0100000000010000ull;
    nc.intent.scene_id = 1;
    nc.channel = 6;
    nc.node_count_max = 8;
    nc.lc_version = 8317;
    ldn_secconf sc;
    memset(&sc, 0, sizeof sc);
    sc.security_mode = 1;
    sc.passphrase_size = (uint16_t) strlen(TEST_PW);
    memcpy(sc.passphrase, TEST_PW, sc.passphrase_size);
    ldn_userconf uc;
    memset(&uc, 0, sizeof uc);
    snprintf(uc.user_name, sizeof uc.user_name, "%s", "Host");
    if (ldn_create(&nc, &sc, &uc, NULL) != RES_OK) { fprintf(stderr, "[test] host: create failed\n"); return 1; }
    const char *code = dm_lan_relay_room_code();
    printf("ROOM %s\n", code ? code : "?");
    fflush(stdout);
    /* The host's 16-byte session random, as the guest must end up with. */
    ldn_info info;
    if (ldn_netinfo(&info) != RES_OK) { fprintf(stderr, "[test] host: GetNetworkInfo failed\n"); return 1; }
    char hex[33];
    if (dm_hex_encode(info.ldn.random, 16, hex, sizeof(hex)) != 0) { fprintf(stderr, "[test] host: hex encode failed\n"); return 1; }
    printf("RANDOM %s\n", hex);
    fflush(stdout);
    /* The host's 16-byte network session id, as the guest must end up with. */
    char sess_hex[33];
    if (dm_hex_encode((const uint8_t *)&info.id.session, 16, sess_hex, sizeof(sess_hex)) != 0) { fprintf(stderr, "[test] host: hex encode failed\n"); return 1; }
    printf("SESSION %s\n", sess_hex);
    fflush(stdout);
    printf("[test] host: room %s, state %d, random %s session %s\n", code ? code : "?", (int) g_state, hex, sess_hex);
    fflush(stdout);

    /* Wait for the guest to join (state-change event + 2 nodes). */
    int sig0 = g_sig_count;
    long long deadline = now_ms() + 10000;
    while (now_ms() < deadline && g_sig_count <= sig0) dm_guest_sleep_ns(50000000ll);
    if (g_sig_count <= sig0) { fprintf(stderr, "[test] host: no state-change event within 10 s of the guest joining\n"); return 1; }
    if (ldn_netinfo(&info) != RES_OK || info.ldn.node_count != 2) {
        fprintf(stderr, "[test] host: GetNetworkInfo node_count = %d, want 2\n", (int) info.ldn.node_count);
        return 1;
    }
    /* Direction 1 (diagnostic): the host must see the guest's lc_version. */
    int guest_ver = -1;
    for (int i = 0; i < LDN_NODES; i++)
        if (info.ldn.nodes[i].connected && info.ldn.nodes[i].node_id != 0)
            guest_ver = info.ldn.nodes[i].lc_version;
    if (guest_ver != GUEST_VERSION) {
        fprintf(stderr, "[test] host: guest lc_version = %d, want %d\n", guest_ver, GUEST_VERSION);
        return 1;
    }
    printf("[test] host: guest lc_version %d OK, 2 nodes\n", guest_ver);
    fflush(stdout);
    /* Stay in the room a while so the guest's checks see the room. */
    dm_guest_sleep_ns(3000000000ll);
    printf("[test] all OK\n");
    return 0;
}

static int run_guest(const char *code, const char *host_hex, const char *host_sess_hex, const char *url)
{
    uint8_t want[16];
    if (dm_hex_decode(host_hex, want, sizeof(want)) != 16) {
        fprintf(stderr, "[test] guest: host random hex is not 32 hex chars\n");
        return 1;
    }
    uint8_t want_sess[16];
    if (dm_hex_decode(host_sess_hex, want_sess, sizeof(want_sess)) != 16) {
        fprintf(stderr, "[test] guest: host session hex is not 32 hex chars\n");
        return 1;
    }
    setenv("DM_LAN", "1", 1);
    setenv("DM_LAN_REMOTE", "1", 1);
    setenv("DM_LAN_RELAY_URL", url, 1);
    setenv("DM_LAN_RELAY_PASSWORD", TEST_PW, 1);
    setenv("WS_CLIENT_INSECURE", "1", 1);
    if (ldn_init() != RES_OK) { fprintf(stderr, "[test] guest: ldn init failed\n"); return 1; }
    g_ev = (void *) 1;
    if (ldn_reopen(ST_STA) != RES_OK) { fprintf(stderr, "[test] guest: open station failed\n"); return 1; }
    ldn_filter f;
    memset(&f, 0, sizeof f);   /* flag 0: match every network */
    ldn_info found[LDN_SCAN_MAX];
    int n = 0;
    const ldn_info *room = NULL;
    for (int attempt = 0; attempt < 5 && !room; attempt++) {
        if (ldn_scan(found, &n, LDN_SCAN_MAX, &f) != RES_OK) { fprintf(stderr, "[test] guest: scan failed\n"); return 1; }
        for (int i = 0; i < n; i++) {
            char c[8] = "";
            if (relay_room_code_of(&found[i], c, sizeof c) == 0 && strcmp(c, code) == 0) { room = &found[i]; break; }
        }
        if (!room) dm_guest_sleep_ns(1000000000ll);
    }
    if (!room) { fprintf(stderr, "[test] guest: room %s not found in scan\n", code); return 1; }
    /* The scan synthesis must already have filled ldn.random from the
     * room's randomHex, and id.session from the room's sessionHex. */
    if (memcmp(room->ldn.random, want, 16) != 0) {
        fprintf(stderr, "[test] guest: scanned ldn.random does not match the host's 16 bytes\n");
        return 1;
    }
    printf("[test] guest: scanned ldn.random matches the host's 16 bytes\n");
    fflush(stdout);
    if (memcmp(&room->id.session, want_sess, 16) != 0) {
        fprintf(stderr, "[test] guest: scanned id.session does not match the host's 16 bytes\n");
        return 1;
    }
    printf("[test] guest: scanned id.session matches the host's 16 bytes\n");
    fflush(stdout);
    ldn_secconf sc;
    memset(&sc, 0, sizeof sc);
    sc.security_mode = 1;
    sc.passphrase_size = (uint16_t) strlen(TEST_PW);
    memcpy(sc.passphrase, TEST_PW, sc.passphrase_size);
    ldn_userconf uc;
    memset(&uc, 0, sizeof uc);
    snprintf(uc.user_name, sizeof uc.user_name, "%s", "Guest");
    ldn_info room_copy = *room;
    if (ldn_connect(&room_copy, &sc, &uc, GUEST_VERSION) != RES_OK) { fprintf(stderr, "[test] guest: connect failed\n"); return 1; }
    if (g_state != ST_STA_CONNECTED) { fprintf(stderr, "[test] guest: state %d, want %d (connected)\n", (int) g_state, ST_STA_CONNECTED); return 1; }
    /* Let the worker's idle refresh run a few rounds (it refreshes
     * g_info.ldn.random from the synced room random, and
     * g_info.id.session from the synced room session). */
    dm_guest_sleep_ns(1000000000ll);
    ldn_info info;
    if (ldn_netinfo(&info) != RES_OK || info.ldn.node_count != 2) {
        fprintf(stderr, "[test] guest: GetNetworkInfo node_count = %d, want 2\n", (int) info.ldn.node_count);
        return 1;
    }
    if (memcmp(info.ldn.random, want, 16) != 0) {
        fprintf(stderr, "[test] guest: g_info.ldn.random does not match the host's 16 bytes after join\n");
        return 1;
    }
    printf("[test] guest: g_info.ldn.random matches the host's 16 bytes after join\n");
    fflush(stdout);
    if (memcmp(&info.id.session, want_sess, 16) != 0) {
        fprintf(stderr, "[test] guest: g_info.id.session does not match the host's 16 bytes after join\n");
        return 1;
    }
    printf("[test] guest: g_info.id.session matches the host's 16 bytes after join\n");
    fflush(stdout);
    /* What the game reads: GetSecurityParameter must hand back the
     * host's random and session, not the guest's own synthesis. */
    ldn_secparam sec;
    if (ldn_secprm(&sec) != RES_OK) {
        fprintf(stderr, "[test] guest: GetSecurityParameter failed\n");
        return 1;
    }
    if (memcmp(sec.random, want, 16) != 0) {
        fprintf(stderr, "[test] guest: secparam random does not match the host's 16 bytes\n");
        return 1;
    }
    if (memcmp(&sec.session, want_sess, 16) != 0) {
        fprintf(stderr, "[test] guest: secparam session does not match the host's 16 bytes\n");
        return 1;
    }
    printf("[test] guest: secparam random and session match the host's 16 bytes\n");
    fflush(stdout);
    printf("[test] all OK\n");
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "usage: %s host <url> | %s guest <room-code> <host-random-hex> <host-session-hex> <url>\n", argv[0], argv[0]);
        return 1;
    }
    if (strcmp(argv[1], "host") == 0) return run_host(argv[2]);
    if (strcmp(argv[1], "guest") == 0 && argc >= 6) return run_guest(argv[2], argv[3], argv[4], argv[5]);
    fprintf(stderr, "usage: %s host <url> | %s guest <room-code> <host-random-hex> <host-session-hex> <url>\n", argv[0], argv[0]);
    return 1;
}
