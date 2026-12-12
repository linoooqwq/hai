/*
 * ws_client_test.c - standalone smoke test for ws_client.h (Option B).
 * Connects to a WSS echo server, sends a 76-byte and a 1152-byte binary
 * frame plus a short text frame, and verifies each echo byte-for-byte
 * through the non-blocking ws_recv() API. Usage:
 *   WS_CLIENT_INSECURE=1 ws_client_test [wss://host[:port][/path]]
 * The env var is needed for the local self-signed test servers only.
 * Exit code 0 on success.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <poll.h>

#include "ws_client.h"

static void fill_pattern(unsigned char *buf, size_t len)
{
    for (size_t i = 0; i < len; i++)
        buf[i] = (unsigned char) ((i * 7 + 3) & 0xff);
}

/* Poll until one message arrives (up to 10 s), then check it. Messages
 * whose length cannot be the echo (e.g. a greeting text frame) are
 * skipped with a note, like ws_test.c does. */
static int recv_check(int ws, const unsigned char *want, size_t n, const char *what)
{
    unsigned char buf[2048];
    int type = 0;
    for (int waited = 0; waited < 10000; waited += 10) {
        struct pollfd pfd = { .fd = ws_poll_fd(ws), .events = POLLIN };
        if (poll(&pfd, 1, 10) < 0) {
            fprintf(stderr, "[ws_client_test] error: poll failed\n");
            return -1;
        }
        long got = ws_recv(ws, buf, sizeof(buf), &type);
        if (got < 0) {
            fprintf(stderr, "[ws_client_test] error: recv failed for %s\n", what);
            return -1;
        }
        if (got == 0)
            continue;
        if ((size_t) got != n) {
            printf("[ws_client_test] note: skipped %s frame, %ld bytes\n",
                   type == WS_TEXT ? "text" : "binary", got);
            fflush(stdout);
            continue;
        }
        if (memcmp(want, buf, n) != 0) {
            fprintf(stderr, "[ws_client_test] error: echo mismatch for %s (got %ld bytes, type %d)\n",
                    what, got, type);
            return -1;
        }
        printf("[ws_client_test] %s OK (%ld bytes, type %s)\n", what, got,
               type == WS_TEXT ? "text" : "binary");
        fflush(stdout);
        return 0;
    }
    fprintf(stderr, "[ws_client_test] error: timed out waiting for %s\n", what);
    return -1;
}

int main(int argc, char **argv)
{
    const char *url = argc > 1 ? argv[1] : "wss://127.0.0.1:8443/";
    int ws = ws_connect(url, 10000);
    if (ws < 0) {
        fprintf(stderr, "[ws_client_test] error: connect failed\n");
        return 1;
    }
    printf("[ws_client_test] connected to %s\n", url);
    fflush(stdout);

    unsigned char send_buf[2048];
    fill_pattern(send_buf, 76);
    if (ws_send(ws, WS_BINARY, send_buf, 76) != 0)
        return 1;
    printf("[ws_client_test] sent 76 bytes\n");
    if (recv_check(ws, send_buf, 76, "76-byte echo") != 0)
        return 1;

    fill_pattern(send_buf, 1152);
    if (ws_send(ws, WS_BINARY, send_buf, 1152) != 0)
        return 1;
    printf("[ws_client_test] sent 1152 bytes\n");
    if (recv_check(ws, send_buf, 1152, "1152-byte echo") != 0)
        return 1;

    static const unsigned char hello[] = "hello relay";
    if (ws_send(ws, WS_TEXT, hello, sizeof(hello) - 1) != 0)
        return 1;
    printf("[ws_client_test] sent text\n");
    if (recv_check(ws, hello, sizeof(hello) - 1, "text echo") != 0)
        return 1;

    ws_close(ws);
    printf("[ws_client_test] all OK\n");
    return 0;
}
