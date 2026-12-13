/*
 * lan_worker_notify_test.c - host/guest test for the relay membership
 * notification fix (the "zero packets after joining" bug). Usage:
 *   WS_CLIENT_INSECURE=1 lan_worker_notify_test host  wss://127.0.0.1:8446/nx2a-lan
 *   WS_CLIENT_INSECURE=1 lan_worker_notify_test guest <room-code> wss://127.0.0.1:8446/nx2a-lan
 *
 * Host: creates a network through the real LDN layer, then waits for the
 * state-change event to fire after the guest joins (the worker's idle
 * refresh must notice the join within ~100 ms) and for GetNetworkInfo to
 * show 2 nodes. Guest: scans, connects through the real LDN layer, then
 * sends one frame to the host over a CONNECTED UDP socket (Send with no
 * address) and one over an explicit SendTo; the host reads both on its
 * game socket. Exit code 0 on success. The password is a throwaway test
 * value.
 *
 * The LDN/socket sources are #included (not linked) so the test can call
 * their static functions directly. HLE_FORCE_BIG is redefined to a plain
 * function: its real form emits AArch64 adrp stubs, which do not assemble
 * on the x86_64 VM; the test never calls the big-stack entry points.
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

/* The state-change event stub counts signals; the host asserts the count
 * rises after the guest joins (the fix under test). */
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
#define GAME_PORT 12345   /* the host's game port (the frames' destination) */
#define GUEST_PORT 12346  /* the guest's game port: the two test processes share
                           * this VM, so they cannot both bind 12345 (on real
                           * devices the host and the guest are separate phones) */

static long long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* Guest sockaddr as Horizon has it: {u8 len, u8 family, be16 port, be32 address, 8 zero bytes}. */
static void make_sin(nx_sin *out, uint32_t ip_nbo, uint16_t port_host)
{
    memset(out, 0, sizeof *out);
    out->len = sizeof *out;
    out->family = 2;
    out->port = htons(port_host);
    out->addr = ip_nbo;
}

static int run_host(const char *url)
{
    setenv("DM_LAN", "1", 1);
    setenv("DM_LAN_REMOTE", "1", 1);
    setenv("DM_LAN_RELAY_URL", url, 1);
    setenv("DM_LAN_RELAY_PASSWORD", TEST_PW, 1);
    setenv("WS_CLIENT_INSECURE", "1", 1);
    if (ldn_init() != RES_OK) { fprintf(stderr, "[test] host: ldn init failed\n"); return 1; }
    g_ev = (void *) 1;   /* the state-change event: our stub counts its signals */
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
    printf("[test] host: room %s, state %d, signals %d\n", code ? code : "?", (int) g_state, g_sig_count);
    fflush(stdout);

    /* The game socket: bound to the game's port, non-blocking. */
    int s = lan_socket_(2, 2 | 0x20000000, 0);
    if (s < 0) { fprintf(stderr, "[test] host: socket failed\n"); return 1; }
    nx_sin bind_addr;
    make_sin(&bind_addr, htonl(INADDR_ANY), GAME_PORT);
    if (lan_bind_(s, &bind_addr, sizeof bind_addr) != 0) { fprintf(stderr, "[test] host: bind failed\n"); return 1; }

    /* The fix under test: the worker's idle refresh must fire the
     * state-change event when the guest joins (within ~100 ms), and the
     * network must then show 2 nodes. */
    int sig0 = g_sig_count;
    long long deadline = now_ms() + 10000;
    while (now_ms() < deadline && g_sig_count <= sig0) dm_guest_sleep_ns(50000000ll);
    if (g_sig_count <= sig0) { fprintf(stderr, "[test] host: no state-change event within 10 s of the guest joining\n"); return 1; }
    printf("[test] host: state-change event fired (signals %d -> %d)\n", sig0, g_sig_count);
    fflush(stdout);
    ldn_info info;
    if (ldn_netinfo(&info) != RES_OK || info.ldn.node_count != 2) {
        fprintf(stderr, "[test] host: GetNetworkInfo node_count = %d, want 2\n", (int) info.ldn.node_count);
        return 1;
    }
    printf("[test] host: GetNetworkInfo shows 2 nodes, state %d\n", (int) g_state);
    fflush(stdout);

    /* Both frames from the guest: one over a connected socket (Send with
     * no address), one over an explicit SendTo. */
    const char *want[2] = {"hello from guest", "hello via sendto"};
    int got = 0;
    deadline = now_ms() + 10000;
    while (now_ms() < deadline && got < 2) {
        uint8_t buf[256];
        nx_sin src;
        unsigned src_len = sizeof src;
        long r = lan_recvfrom(s, buf, sizeof buf, 0, &src, &src_len);
        if (r < 0) { dm_guest_sleep_ns(50000000ll); continue; }
        char src_ip[16] = "";
        struct in_addr a = {src.addr};
        inet_ntop(AF_INET, &a, src_ip, sizeof src_ip);
        printf("[test] host: frame %ld bytes from %s:%u: \"%.*s\"\n", r, src_ip, ntohs(src.port), (int) r, buf);
        fflush(stdout);
        if (strcmp(src_ip, "10.114.0.2") != 0 || ntohs(src.port) != GUEST_PORT || r != 16 ||
            memcmp(buf, want[got], 16) != 0) {
            fprintf(stderr, "[test] host: frame %d contents wrong (want \"%s\")\n", got, want[got]);
            return 1;
        }
        got++;
    }
    if (got < 2) { fprintf(stderr, "[test] host: only %d of 2 frames arrived\n", got); return 1; }
    printf("[test] host: both frames OK (connected Send + explicit SendTo)\n");
    printf("[test] all OK\n");
    return 0;
}

static int run_guest(const char *code, const char *url)
{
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
    printf("[test] guest: scanned room %s, %d node(s)\n", code, (int) room->ldn.node_count);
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
    if (ldn_connect(&room_copy, &sc, &uc, 8317) != RES_OK) { fprintf(stderr, "[test] guest: connect failed\n"); return 1; }
    if (g_state != ST_STA_CONNECTED) { fprintf(stderr, "[test] guest: state %d, want %d (connected)\n", (int) g_state, ST_STA_CONNECTED); return 1; }
    ldn_info info;
    if (ldn_netinfo(&info) != RES_OK || info.ldn.node_count != 2) {
        fprintf(stderr, "[test] guest: GetNetworkInfo node_count = %d, want 2\n", (int) info.ldn.node_count);
        return 1;
    }
    printf("[test] guest: joined %s, state %d, 2 nodes\n", code, (int) g_state);
    fflush(stdout);

    /* The game socket: bound to the guest's port (not the host's: the two
     * test processes share this VM), connected to the host. */
    int s = lan_socket_(2, 2 | 0x20000000, 0);
    if (s < 0) { fprintf(stderr, "[test] guest: socket failed\n"); return 1; }
    nx_sin bind_addr;
    make_sin(&bind_addr, htonl(INADDR_ANY), GUEST_PORT);
    if (lan_bind_(s, &bind_addr, sizeof bind_addr) != 0) { fprintf(stderr, "[test] guest: bind failed\n"); return 1; }
    uint32_t host_vip_nbo = htonl(room->ldn.nodes[0].ipv4);
    nx_sin host_addr;
    make_sin(&host_addr, host_vip_nbo, GAME_PORT);
    if (lan_connect_(s, &host_addr, sizeof host_addr) != 0) { fprintf(stderr, "[test] guest: connect failed\n"); return 1; }
    /* Send with no address (connected socket): must go through the relay. */
    if (lan_sendto(s, "hello from guest", 16, 0, NULL, 0) != 16) { fprintf(stderr, "[test] guest: connected send failed\n"); return 1; }
    printf("[test] guest: connected send OK\n");
    fflush(stdout);
    /* Explicit SendTo to the host. */
    if (lan_sendto(s, "hello via sendto", 16, 0, &host_addr, sizeof host_addr) != 16) { fprintf(stderr, "[test] guest: explicit sendto failed\n"); return 1; }
    printf("[test] guest: explicit sendto OK\n");
    /* Stay in the room a while so the host's checks see 2 nodes and the
     * frames land before this process disconnects. */
    dm_guest_sleep_ns(3000000000ll);
    printf("[test] all OK\n");
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "usage: %s host <url> | %s guest <room-code> <url>\n", argv[0], argv[0]);
        return 1;
    }
    if (strcmp(argv[1], "host") == 0) return run_host(argv[2]);
    if (strcmp(argv[1], "guest") == 0 && argc >= 4) return run_guest(argv[2], argv[3]);
    fprintf(stderr, "usage: %s host <url> | %s guest <room-code> <url>\n", argv[0], argv[0]);
    return 1;
}
