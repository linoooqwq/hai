/*
 * ws_client.h - minimal RFC 6455 WebSocket client (WSS) for the remote-LAN
 * relay (REMOTE_LAN Phase 1, Option B). Transport only: it moves WebSocket
 * messages over TLS and knows nothing about the relay protocol (JSON control
 * messages and 14-byte game-data frames live in lan_relay.c).
 *
 * One connection is owned by one thread (the relay thread in lan_relay.c):
 * it calls ws_poll_fd() to wait for readability, then ws_recv() to drain
 * complete messages, and ws_send() for outbound traffic. The handle is a
 * small table index, NOT a file descriptor; use ws_poll_fd() when a raw
 * socket fd is needed for poll().
 *
 * Reuses the framing/TLS code proven by devtools/ws_test.c (same MbedTLS
 * config, same HTTP-upgrade accept check, same masking and reassembly).
 */

#ifndef NX2A_WS_CLIENT_H
#define NX2A_WS_CLIENT_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Message types, matching the WebSocket opcodes. */
#define WS_TEXT   1
#define WS_BINARY 2

/* Maximum concurrent connections. */
#define WS_MAX_CLIENTS 4

/* Largest single message accepted (relay control messages are at most
 * 8 KiB; game-data frames are at most 90 bytes). */
#define WS_MAX_MESSAGE 16384

/*
 * Connect to a wss:// URL (ws:// is rejected: the relay is WSS-only).
 * Blocks for at most timeout_ms for TCP + TLS + HTTP upgrade.
 * Returns a handle (>= 0) or -1 on error.
 * The socket is left non-blocking after connect: ws_recv() never blocks.
 */
int ws_connect(const char *url, int timeout_ms);

/*
 * Send one complete message (masked, as a client must). type is WS_TEXT or
 * WS_BINARY. Blocks briefly (up to a few seconds) while the kernel accepts
 * the bytes. Returns 0 on success, -1 on error.
 */
int ws_send(int ws, int type, const void *data, size_t len);

/*
 * Try to receive one complete message. Returns the payload length (> 0)
 * and sets *type to WS_TEXT or WS_BINARY; returns 0 when no complete
 * message is available yet; returns -1 on error or when the server
 * closed the connection. Ping frames are answered with pong internally
 * and never delivered. A message larger than cap is an error.
 */
long ws_recv(int ws, void *buf, size_t cap, int *type);

/* Close the connection and release the handle. Safe to call with -1. */
void ws_close(int ws);

/* The underlying TCP socket fd for poll(), or -1 for a bad handle. */
int ws_poll_fd(int ws);

#ifdef __cplusplus
}
#endif

#endif /* NX2A_WS_CLIENT_H */
