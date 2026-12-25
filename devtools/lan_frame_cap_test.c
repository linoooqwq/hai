/*
 * lan_frame_cap_test.c - regression test for the 108-byte lobby packet
 * (alpha09, room QPGCY2: the host's 10x SendTo(3, 108, ...) all failed
 * with -1 errno 100). The relay protocol used to cap a UDP payload at
 * LAN_MAX_UDP_PAYLOAD = 76, so dm_lan_frame_encode rejected the game's
 * 108-byte broadcast before it ever reached the pipe; the cap is now
 * 1472 (one MTU, the game's own RecvFrom buffer size). This test pins
 * the new cap at both levels:
 *   - dm_lan_frame_encode: 16/76/108/1472 all encode, 1473 fails
 *   - dm_lan_relay_send_udp through a live relay room: 16/108/1472
 *     all return their length with the transport up, so a game-sized
 *     packet actually leaves the client.
 * Usage: WS_CLIENT_INSECURE=1 lan_frame_cap_test [wss://127.0.0.1:8446/nx2a-lan]
 * Exit code 0 when every check passes.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <arpa/inet.h>

#include "lan_relay.h"

int main(int argc, char **argv)
{
    printf("[lan_frame_cap_test] LAN_MAX_UDP_PAYLOAD=%d LAN_MAX_FRAME=%d\n",
           LAN_MAX_UDP_PAYLOAD, LAN_MAX_FRAME);
    fflush(stdout);

    uint8_t frame[2048];
    uint8_t data[1472];
    memset(data, 0xab, sizeof(data));
    uint32_t src = inet_addr("10.114.0.1");
    uint32_t dst = inet_addr("10.114.255.255");

    int r16 = dm_lan_frame_encode(src, dst, 12345, 12345, data, 16, frame, sizeof(frame));
    int r76 = dm_lan_frame_encode(src, dst, 12345, 12345, data, 76, frame, sizeof(frame));
    int r108 = dm_lan_frame_encode(src, dst, 12345, 12345, data, 108, frame, sizeof(frame));
    int r1472 = dm_lan_frame_encode(src, dst, 12345, 12345, data, 1472, frame, sizeof(frame));
    int r1473 = dm_lan_frame_encode(src, dst, 12345, 12345, data, 1473, frame, sizeof(frame));
    printf("[lan_frame_cap_test] encode 16 -> %d (want 30)\n", r16);
    printf("[lan_frame_cap_test] encode 76 -> %d (want 90)\n", r76);
    printf("[lan_frame_cap_test] encode 108 -> %d (want 122)\n", r108);
    printf("[lan_frame_cap_test] encode 1472 -> %d (want 1486)\n", r1472);
    printf("[lan_frame_cap_test] encode 1473 -> %d (want -1)\n", r1473);
    fflush(stdout);
    int ok = (r16 == 30 && r76 == 90 && r108 == 122 && r1472 == 1486 && r1473 == -1);

    const char *url = argc > 1 ? argv[1] : "wss://127.0.0.1:8446/nx2a-lan";
    setenv("DM_LAN_RELAY_URL", url, 1);
    if (dm_lan_relay_start() != 0) {
        fprintf(stderr, "[lan_frame_cap_test] relay start failed\n");
        return 1;
    }
    char code[8] = "";
    if (dm_lan_relay_create("Host", "testpw123", "TestRoom", code, 8317, NULL, NULL) != 0) {
        fprintf(stderr, "[lan_frame_cap_test] create failed\n");
        dm_lan_relay_stop();
        return 1;
    }
    printf("[lan_frame_cap_test] room %s, transport up: %d\n", code, dm_lan_relay_connected());
    fflush(stdout);
    int s16 = dm_lan_relay_send_udp(src, dst, 12345, 12345, data, 16);
    int s108 = dm_lan_relay_send_udp(src, dst, 12345, 12345, data, 108);
    int s1472 = dm_lan_relay_send_udp(src, dst, 12345, 12345, data, 1472);
    int up = dm_lan_relay_connected();
    printf("[lan_frame_cap_test] transport up: %d\n", up);
    printf("[lan_frame_cap_test] send_udp 16 -> %d (want 16)\n", s16);
    printf("[lan_frame_cap_test] send_udp 108 -> %d (want 108)\n", s108);
    printf("[lan_frame_cap_test] send_udp 1472 -> %d (want 1472)\n", s1472);
    fflush(stdout);
    ok = ok && (up == 1) && (s16 == 16) && (s108 == 108) && (s1472 == 1472);
    dm_lan_relay_stop();
    printf("[lan_frame_cap_test] %s\n", ok ? "all OK" : "FAILED");
    return ok ? 0 : 1;
}
