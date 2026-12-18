/*
 * ws_client.c - minimal RFC 6455 WebSocket client (WSS) for the remote-LAN
 * relay (REMOTE_LAN Phase 1, Option B). Transport only: it moves WebSocket
 * messages over TLS and knows nothing about the relay protocol (JSON control
 * messages and 14-byte game-data frames live in lan_relay.c).
 *
 * The framing/TLS code is adapted from devtools/ws_test.c, which proved it
 * on a real Android device (76/1152-byte echo, text-frame echo, greeting
 * frames, fragmented frames, lowercase header names). Differences from the
 * test program: ws_recv() is non-blocking (the relay thread polls the raw
 * socket fd, then drains complete messages), and the receive path parses a
 * byte stream incrementally instead of blocking for one whole message.
 *
 * One connection is owned by one thread. Handles are small table indexes,
 * not file descriptors; use ws_poll_fd() when a raw socket fd is needed.
 */

#define _POSIX_C_SOURCE 200809L

#include "ws_client.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <stdint.h>
#include <stdbool.h>
#include <time.h>
#include <unistd.h>
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <netdb.h>
#include <arpa/inet.h>
#include <netinet/tcp.h>

#include "mbedtls/net_sockets.h"
#include "mbedtls/ssl.h"
#include "mbedtls/entropy.h"
#include "mbedtls/ctr_drbg.h"
#include "mbedtls/error.h"
#include "mbedtls/base64.h"
#include "mbedtls/sha1.h"
#include "mbedtls/x509_crt.h"
#include "mbedtls/version.h"

#define WS_GUID "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
#define WS_KEY_BYTES 16
#define WS_RX_CHUNK 4096
/* A browser User-Agent: the gateway sits behind Cloudflare, which blocks
 * non-browser clients on the WebSocket upgrade. */
#define WS_USER_AGENT "Mozilla/5.0 (Linux; Android 13; TB320FC) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

static void ws_log_error(const char *what, int ret)
{
    char buf[256];
    mbedtls_strerror(ret, buf, sizeof(buf));
    fprintf(stderr, "[ws_client] error: %s: -0x%04x %s\n", what, (unsigned int) -ret, buf);
}

static int64_t ws_now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* ------------------------------------------------------------------ */
/* URL parsing                                                         */
/* ------------------------------------------------------------------ */

typedef struct {
    char host[256];
    char port[8];
    char path[256];
} ws_url_t;

static int ws_parse_url(const char *url, ws_url_t *out)
{
    const char *p = url;
    memset(out, 0, sizeof(*out));
    if (strncmp(p, "wss://", 6) != 0) {
        fprintf(stderr, "[ws_client] error: url must start with wss:// (relay is WSS-only)\n");
        return -1;
    }
    p += 6;
    const char *slash = strchr(p, '/');
    const char *host_end = slash ? slash : p + strlen(p);
    const char *colon = memchr(p, ':', (size_t) (host_end - p));
    if (colon) {
        size_t hlen = (size_t) (colon - p);
        size_t plen = (size_t) (host_end - colon - 1);
        if (hlen == 0 || hlen >= sizeof(out->host) || plen == 0 ||
            plen >= sizeof(out->port)) {
            fprintf(stderr, "[ws_client] error: bad host/port in url\n");
            return -1;
        }
        memcpy(out->host, p, hlen);
        out->host[hlen] = '\0';
        memcpy(out->port, colon + 1, plen);
        out->port[plen] = '\0';
    } else {
        size_t hlen = (size_t) (host_end - p);
        if (hlen == 0 || hlen >= sizeof(out->host)) {
            fprintf(stderr, "[ws_client] error: bad host in url\n");
            return -1;
        }
        memcpy(out->host, p, hlen);
        out->host[hlen] = '\0';
        snprintf(out->port, sizeof(out->port), "%d", 443);
    }
    if (slash) {
        if (strlen(slash) >= sizeof(out->path)) {
            fprintf(stderr, "[ws_client] error: path too long\n");
            return -1;
        }
        strcpy(out->path, slash);
    } else {
        strcpy(out->path, "/");
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Trust anchors (same as ws_test.c)                                   */
/* ------------------------------------------------------------------ */

/* Returns 1 if a CA was loaded (verification can be required), 0 if none
 * was found (caller falls back to OPTIONAL and logs it loudly). Android
 * keeps its system CAs as DER files under /system/etc/security/cacerts/
 * (file names ending in .0); Linux keeps a PEM bundle. */
static int ws_load_ca(mbedtls_x509_crt *ca)
{
    static const char *bundles[] = {
        "/etc/ssl/certs/ca-certificates.crt",   /* Debian/Ubuntu */
        "/etc/pki/tls/certs/ca-bundle.crt",     /* Fedora/RHEL */
        NULL
    };
    for (int i = 0; bundles[i]; i++) {
        if (mbedtls_x509_crt_parse_file(ca, bundles[i]) == 0)
            return 1;
    }
    DIR *d = opendir("/system/etc/security/cacerts");
    if (!d)
        return 0;
    int loaded = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        size_t n = strlen(e->d_name);
        if (n < 3 || strcmp(e->d_name + n - 2, ".0") != 0)
            continue;
        char path[512];
        snprintf(path, sizeof(path), "/system/etc/security/cacerts/%s", e->d_name);
        FILE *f = fopen(path, "rb");
        if (!f)
            continue;
        fseek(f, 0, SEEK_END);
        long sz = ftell(f);
        fseek(f, 0, SEEK_SET);
        if (sz > 0 && sz < 65536) {
            unsigned char *der = malloc((size_t) sz);
            if (der && fread(der, 1, (size_t) sz, f) == (size_t) sz) {
                if (mbedtls_x509_crt_parse_der(ca, der, (size_t) sz) == 0)
                    loaded++;
            }
            free(der);
        }
        fclose(f);
    }
    closedir(d);
    return loaded > 0;
}

/* Case-insensitive response-header lookup (RFC 9110). Some servers send
 * header names lowercase; a case-sensitive strstr misses a correct value. */
static int ws_header_value(const char *resp, const char *name, char *buf, size_t cap)
{
    size_t nlen = strlen(name);
    const char *p = resp;
    while (*p) {
        const char *eol = strstr(p, "\r\n");
        if (!eol)
            break;
        const char *colon = memchr(p, ':', (size_t) (eol - p));
        if (colon && (size_t) (colon - p) == nlen && strncasecmp(p, name, nlen) == 0) {
            const char *v = colon + 1;
            while (v < eol && (*v == ' ' || *v == '\t'))
                v++;
            const char *vend = eol;
            while (vend > v && (vend[-1] == ' ' || vend[-1] == '\t'))
                vend--;
            size_t vlen = (size_t) (vend - v);
            if (vlen >= cap)
                return -1;
            memcpy(buf, v, vlen);
            buf[vlen] = '\0';
            return 0;
        }
        p = eol + 2;
    }
    return -1;
}

/* ------------------------------------------------------------------ */
/* Connection state                                                    */
/* ------------------------------------------------------------------ */

typedef enum {
    P_HDR,      /* need 2 header bytes */
    P_EXT,      /* need extended length bytes */
    P_MASK,     /* need 4 mask bytes */
    P_PAYLOAD   /* consuming the frame payload */
} ws_parse_state_t;

typedef struct {
    int in_use;
    mbedtls_net_context net;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config conf;
    mbedtls_x509_crt ca;
    mbedtls_ctr_drbg_context drbg;
    mbedtls_entropy_context entropy;
    int dead;               /* server closed, or a fatal error */
    /* Bytes read from TLS but not yet fed to the parser. */
    unsigned char rx[WS_RX_CHUNK];
    size_t rx_len;
    size_t rx_pos;
    /* Incremental frame parser state. */
    ws_parse_state_t p_state;
    int p_fin;
    int p_opcode;
    uint64_t p_len;         /* payload length of the current frame */
    uint64_t p_remaining;   /* payload bytes still to consume */
    int p_masked;
    unsigned char p_mask[4];
    size_t p_mask_pos;      /* mask index within the current frame payload */
    size_t p_hdr_need;      /* bytes still needed for the current header part */
    unsigned char p_hdr[10];
    size_t p_hdr_len;
    /* Message being reassembled from fragments. */
    unsigned char msg[WS_MAX_MESSAGE];
    size_t msg_len;
    int msg_opcode;         /* -1 when not inside a message */
    /* Ping payload being collected (control frames may arrive between
     * fragments of a data message, so this is separate from msg). */
    unsigned char ping_buf[125];
    size_t ping_len;
    /* A pong that could not be written at once (non-blocking socket). */
    unsigned char pong_pending[2 + 4 + 125];
    size_t pong_pending_len;
} ws_conn_t;

static ws_conn_t g_conns[WS_MAX_CLIENTS];
static pthread_mutex_t g_conns_mu = PTHREAD_MUTEX_INITIALIZER;

static ws_conn_t *ws_get(int ws)
{
    if (ws < 0 || ws >= WS_MAX_CLIENTS)
        return NULL;
    if (!g_conns[ws].in_use)
        return NULL;
    return &g_conns[ws];
}

/* Blocking write with a deadline (connect phase and ws_send). */
static int ws_write_all(ws_conn_t *c, const unsigned char *buf, size_t len,
                        int64_t deadline_ms)
{
    size_t off = 0;
    while (off < len) {
        int ret = mbedtls_ssl_write(&c->ssl, buf + off, len - off);
        if (ret > 0) {
            off += (size_t) ret;
            continue;
        }
        if (ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (ws_now_ms() > deadline_ms) {
                fprintf(stderr, "[ws_client] error: write timed out\n");
                return -1;
            }
            struct pollfd pfd = { .fd = c->net.fd, .events = POLLOUT };
            poll(&pfd, 1, 20);
            continue;
        }
        ws_log_error("ssl_write", ret);
        return -1;
    }
    return 0;
}

/* Blocking read of exactly len bytes, or fail (connect phase only). */
static int ws_read_exact(ws_conn_t *c, unsigned char *buf, size_t len,
                         int64_t deadline_ms)
{
    size_t off = 0;
    while (off < len) {
        int ret = mbedtls_ssl_read(&c->ssl, buf + off, len - off);
        if (ret > 0) {
            off += (size_t) ret;
            continue;
        }
        if (ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (ws_now_ms() > deadline_ms) {
                fprintf(stderr, "[ws_client] error: read timed out\n");
                return -1;
            }
            struct timespec ts = { 0, 5 * 1000 * 1000 };
            nanosleep(&ts, NULL);
            continue;
        }
        if (ret == 0) {
            fprintf(stderr, "[ws_client] error: connection closed by peer\n");
            return -1;
        }
        ws_log_error("ssl_read", ret);
        return -1;
    }
    return 0;
}

/* Flush a pong that could not go out at once. Best-effort: a failed flush
 * keeps the bytes for the next call; the relay's real keepalive is the
 * JSON heartbeat, so a lost pong is not fatal. */
static void ws_flush_pong(ws_conn_t *c)
{
    if (c->pong_pending_len == 0)
        return;
    int ret = mbedtls_ssl_write(&c->ssl, c->pong_pending, c->pong_pending_len);
    if (ret > 0 && (size_t) ret == c->pong_pending_len) {
        c->pong_pending_len = 0;
    } else if (ret > 0) {
        memmove(c->pong_pending, c->pong_pending + ret, c->pong_pending_len - (size_t) ret);
        c->pong_pending_len -= (size_t) ret;
    }
    /* ret <= 0 (WANT_WRITE or an error): keep the bytes for next time. */
}

/* ------------------------------------------------------------------ */
/* Connect                                                             */
/* ------------------------------------------------------------------ */

/* TCP connect with a timeout. Returns the socket fd, or -1. */
static int ws_tcp_connect(const ws_url_t *url, int timeout_ms)
{
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo *res = NULL;
    if (getaddrinfo(url->host, url->port, &hints, &res) != 0) {
        fprintf(stderr, "[ws_client] error: cannot resolve %s\n", url->host);
        return -1;
    }
    int fd = -1;
    for (struct addrinfo *ai = res; ai; ai = ai->ai_next) {
        fd = socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
        if (fd < 0)
            continue;
        /* Disable Nagle: the relay carries tiny 60-76 B game packets and
           Nagle would delay each send by up to ~200 ms. */
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        if (connect(fd, ai->ai_addr, ai->ai_addrlen) == 0)
            break;
        if (errno != EINPROGRESS) {
            close(fd);
            fd = -1;
            continue;
        }
        struct pollfd pfd = { .fd = fd, .events = POLLOUT };
        int r = poll(&pfd, 1, timeout_ms);
        if (r <= 0) {
            close(fd);
            fd = -1;
            continue;
        }
        int err = 0;
        socklen_t errlen = sizeof(err);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &errlen) != 0 || err != 0) {
            close(fd);
            fd = -1;
            continue;
        }
        break; /* connected */
    }
    freeaddrinfo(res);
    if (fd >= 0) {
        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);
    }
    return fd;
}

static int ws_http_upgrade(ws_conn_t *c, const ws_url_t *url, int64_t deadline_ms)
{
    unsigned char key_raw[WS_KEY_BYTES];
    if (mbedtls_ctr_drbg_random(&c->drbg, key_raw, sizeof(key_raw)) != 0) {
        fprintf(stderr, "[ws_client] error: drbg random failed for Sec-WebSocket-Key\n");
        return -1;
    }
    char key_b64[32];
    size_t key_len = 0;
    if (mbedtls_base64_encode((unsigned char *) key_b64, sizeof(key_b64), &key_len,
                               key_raw, sizeof(key_raw)) != 0) {
        fprintf(stderr, "[ws_client] error: base64 encode of key failed\n");
        return -1;
    }
    key_b64[key_len] = '\0';

    /* key_b64 is 24 chars (base64 of 16 bytes); the GUID is 36. */
    char concat[24 + 36 + 1];
    memcpy(concat, key_b64, key_len);
    memcpy(concat + key_len, WS_GUID, sizeof(WS_GUID) - 1);
    concat[key_len + sizeof(WS_GUID) - 1] = '\0';
    unsigned char digest[20];
    if (mbedtls_sha1((const unsigned char *) concat, strlen(concat), digest) != 0) {
        fprintf(stderr, "[ws_client] error: sha1 failed\n");
        return -1;
    }
    char accept[64];
    size_t accept_len = 0;
    if (mbedtls_base64_encode((unsigned char *) accept, sizeof(accept), &accept_len,
                               digest, sizeof(digest)) != 0) {
        fprintf(stderr, "[ws_client] error: base64 encode of accept failed\n");
        return -1;
    }
    accept[accept_len] = '\0';

    char req[1024];
    int n = snprintf(req, sizeof(req),
                     "GET %s HTTP/1.1\r\n"
                     "Host: %s:%s\r\n"
                     "User-Agent: %s\r\n"
                     "Upgrade: websocket\r\n"
                     "Connection: Upgrade\r\n"
                     "Sec-WebSocket-Key: %s\r\n"
                     "Sec-WebSocket-Version: 13\r\n"
                     "\r\n",
                     url->path, url->host, url->port, WS_USER_AGENT, key_b64);
    if (n < 0 || (size_t) n >= sizeof(req)) {
        fprintf(stderr, "[ws_client] error: upgrade request too long\n");
        return -1;
    }
    if (ws_write_all(c, (const unsigned char *) req, (size_t) n, deadline_ms) != 0)
        return -1;

    char resp[4096];
    size_t rlen = 0;
    while (rlen + 1 < sizeof(resp)) {
        unsigned char ch;
        if (ws_read_exact(c, &ch, 1, deadline_ms) != 0)
            return -1;
        resp[rlen++] = (char) ch;
        resp[rlen] = '\0';
        if (rlen >= 4 && memcmp(resp + rlen - 4, "\r\n\r\n", 4) == 0)
            break;
    }
    if (strncmp(resp, "HTTP/1.1 101", 12) != 0 && strncmp(resp, "HTTP/1.0 101", 12) != 0) {
        fprintf(stderr, "[ws_client] error: upgrade rejected: %.64s\n", resp);
        return -1;
    }
    char got_accept[64];
    if (ws_header_value(resp, "sec-websocket-accept", got_accept, sizeof(got_accept)) != 0) {
        fprintf(stderr, "[ws_client] error: Sec-WebSocket-Accept header missing\n");
        return -1;
    }
    if (strcmp(got_accept, accept) != 0) {
        fprintf(stderr, "[ws_client] error: Sec-WebSocket-Accept mismatch (got '%s')\n",
                got_accept);
        return -1;
    }
    return 0;
}

static void ws_conn_free(ws_conn_t *c)
{
    mbedtls_ssl_close_notify(&c->ssl);
    mbedtls_net_free(&c->net);
    mbedtls_ssl_free(&c->ssl);
    mbedtls_ssl_config_free(&c->conf);
    mbedtls_x509_crt_free(&c->ca);
    mbedtls_ctr_drbg_free(&c->drbg);
    mbedtls_entropy_free(&c->entropy);
    memset(c, 0, sizeof(*c));
}

int ws_connect(const char *url_str, int timeout_ms)
{
    if (timeout_ms <= 0)
        timeout_ms = 10000;
    ws_url_t url;
    if (ws_parse_url(url_str, &url) != 0)
        return -1;
    int64_t deadline_ms = ws_now_ms() + timeout_ms;

    pthread_mutex_lock(&g_conns_mu);
    int slot = -1;
    for (int i = 0; i < WS_MAX_CLIENTS; i++) {
        if (!g_conns[i].in_use) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        pthread_mutex_unlock(&g_conns_mu);
        fprintf(stderr, "[ws_client] error: no free connection slot\n");
        return -1;
    }
    ws_conn_t *c = &g_conns[slot];
    memset(c, 0, sizeof(*c));
    c->in_use = 1;
    c->msg_opcode = -1;
    c->p_state = P_HDR;
    c->p_hdr_need = 2;
    pthread_mutex_unlock(&g_conns_mu);

    mbedtls_net_init(&c->net);
    mbedtls_ssl_init(&c->ssl);
    mbedtls_ssl_config_init(&c->conf);
    mbedtls_x509_crt_init(&c->ca);
    mbedtls_ctr_drbg_init(&c->drbg);
    mbedtls_entropy_init(&c->entropy);

    int ret;
    if ((ret = mbedtls_ctr_drbg_seed(&c->drbg, mbedtls_entropy_func,
                                     &c->entropy, (const unsigned char *) "ws_client",
                                     9)) != 0) {
        ws_log_error("ctr_drbg_seed", ret);
        goto fail;
    }
    int fd = ws_tcp_connect(&url, timeout_ms);
    if (fd < 0) {
        fprintf(stderr, "[ws_client] error: TCP connect to %s:%s failed\n",
                url.host, url.port);
        goto fail;
    }
    c->net.fd = fd;

    int verify_required = ws_load_ca(&c->ca);
    /* Test-only escape hatch (mirrors ws_test --insecure): WS_CLIENT_INSECURE=1
     * skips verification so a local self-signed relay can be tested. Never
     * set in production; the relay's public certificate verifies normally. */
    if (getenv("WS_CLIENT_INSECURE")) {
        fprintf(stderr, "[ws_client] WARNING: WS_CLIENT_INSECURE set, certificate verification OFF (test only)\n");
        verify_required = 0;
    }
    if ((ret = mbedtls_ssl_config_defaults(&c->conf,
                                           MBEDTLS_SSL_IS_CLIENT,
                                           MBEDTLS_SSL_TRANSPORT_STREAM,
                                           MBEDTLS_SSL_PRESET_DEFAULT)) != 0) {
        ws_log_error("ssl_config_defaults", ret);
        goto fail;
    }
    mbedtls_ssl_conf_authmode(&c->conf, verify_required
                              ? MBEDTLS_SSL_VERIFY_REQUIRED
                              : MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_ca_chain(&c->conf, &c->ca, NULL);
    mbedtls_ssl_conf_rng(&c->conf, mbedtls_ctr_drbg_random, &c->drbg);
    if ((ret = mbedtls_ssl_setup(&c->ssl, &c->conf)) != 0) {
        ws_log_error("ssl_setup", ret);
        goto fail;
    }
    if ((ret = mbedtls_ssl_set_hostname(&c->ssl, url.host)) != 0) {
        ws_log_error("ssl_set_hostname", ret);
        goto fail;
    }
    mbedtls_ssl_set_bio(&c->ssl, &c->net, mbedtls_net_send, mbedtls_net_recv, NULL);
    while ((ret = mbedtls_ssl_handshake(&c->ssl)) != 0) {
        if (ret != MBEDTLS_ERR_SSL_WANT_READ && ret != MBEDTLS_ERR_SSL_WANT_WRITE) {
            ws_log_error("ssl_handshake", ret);
            goto fail;
        }
        if (ws_now_ms() > deadline_ms) {
            fprintf(stderr, "[ws_client] error: TLS handshake timed out\n");
            goto fail;
        }
        struct timespec ts = { 0, 5 * 1000 * 1000 };
        nanosleep(&ts, NULL);
    }
    uint32_t flags = mbedtls_ssl_get_verify_result(&c->ssl);
    if (!verify_required) {
        fprintf(stderr, "[ws_client] WARNING: no CA store loaded, certificate verification OFF (flags 0x%08x)\n",
                (unsigned int) flags);
    } else if (flags != 0) {
        fprintf(stderr, "[ws_client] error: certificate verification failed (flags 0x%08x)\n",
                (unsigned int) flags);
        goto fail;
    }
    if (ws_http_upgrade(c, &url, deadline_ms) != 0)
        goto fail;

    /* Non-blocking from here on: ws_recv() must never block. */
    int sflags = fcntl(c->net.fd, F_GETFL, 0);
    fcntl(c->net.fd, F_SETFL, sflags | O_NONBLOCK);
    return slot;

fail:
    pthread_mutex_lock(&g_conns_mu);
    ws_conn_free(c);
    pthread_mutex_unlock(&g_conns_mu);
    return -1;
}

/* ------------------------------------------------------------------ */
/* Send                                                                */
/* ------------------------------------------------------------------ */

int ws_send(int ws, int type, const void *data, size_t len)
{
    ws_conn_t *c = ws_get(ws);
    if (!c || c->dead)
        return -1;
    if (type != WS_TEXT && type != WS_BINARY) {
        fprintf(stderr, "[ws_client] error: bad frame type %d\n", type);
        return -1;
    }
    if (len > WS_MAX_MESSAGE) {
        fprintf(stderr, "[ws_client] error: message too large (%zu bytes)\n", len);
        return -1;
    }
    ws_flush_pong(c);
    unsigned char hdr[14];
    size_t hlen = 2;
    hdr[0] = (unsigned char) (0x80 | type); /* FIN + opcode */
    if (len < 126) {
        hdr[1] = (unsigned char) (0x80 | len);
    } else if (len <= 0xffff) {
        hdr[1] = 0x80 | 126;
        hdr[2] = (unsigned char) ((len >> 8) & 0xff);
        hdr[3] = (unsigned char) (len & 0xff);
        hlen = 4;
    } else {
        hdr[1] = 0x80 | 127;
        for (int i = 0; i < 8; i++)
            hdr[2 + i] = (unsigned char) ((len >> (56 - 8 * i)) & 0xff);
        hlen = 10;
    }
    unsigned char mask[4];
    if (mbedtls_ctr_drbg_random(&c->drbg, mask, sizeof(mask)) != 0) {
        fprintf(stderr, "[ws_client] error: drbg random failed for frame mask\n");
        return -1;
    }
    memcpy(hdr + hlen, mask, 4);
    hlen += 4;
    int64_t deadline_ms = ws_now_ms() + 5000;
    if (ws_write_all(c, hdr, hlen, deadline_ms) != 0) {
        c->dead = 1;
        return -1;
    }
    const unsigned char *payload = (const unsigned char *) data;
    unsigned char chunk[4096];
    size_t off = 0;
    while (off < len) {
        size_t n = len - off < sizeof(chunk) ? len - off : sizeof(chunk);
        for (size_t i = 0; i < n; i++)
            chunk[i] = payload[off + i] ^ mask[(off + i) & 3];
        if (ws_write_all(c, chunk, n, deadline_ms) != 0) {
            c->dead = 1;
            return -1;
        }
        off += n;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Receive (non-blocking, incremental)                                 */
/* ------------------------------------------------------------------ */

/* Called when a frame's payload has been fully consumed. Returns 1 when a
 * complete message is assembled into c->msg, 0 otherwise, -1 on fatal
 * error. A zero-length data message is ignored (the relay never sends
 * one, and length 0 is ws_recv's "nothing yet" signal). */
static int ws_frame_complete(ws_conn_t *c)
{
    c->p_state = P_HDR;
    c->p_hdr_len = 0;
    c->p_hdr_need = 2;
    if (c->p_opcode == 0x8) { /* close */
        fprintf(stderr, "[ws_client] error: server sent close\n");
        return -1;
    }
    if (c->p_opcode == 0x9) { /* ping: reply pong with the same payload */
        unsigned char pm[4];
        if (mbedtls_ctr_drbg_random(&c->drbg, pm, sizeof(pm)) != 0)
            return -1;
        unsigned char pong[2 + 4 + 125];
        pong[0] = 0x8a;
        pong[1] = (unsigned char) (0x80 | c->ping_len);
        memcpy(pong + 2, pm, 4);
        for (size_t i = 0; i < c->ping_len; i++)
            pong[6 + i] = c->ping_buf[i] ^ pm[i & 3];
        size_t plen = 6 + c->ping_len;
        memcpy(c->pong_pending, pong, plen);
        c->pong_pending_len = plen;
        ws_flush_pong(c);
        c->ping_len = 0;
        return 0;
    }
    /* Data or continuation frame. */
    if (!c->p_fin)
        return 0;
    if (c->msg_len == 0) {
        fprintf(stderr, "[ws_client] note: ignoring zero-length message\n");
        c->msg_opcode = -1;
        return 0;
    }
    return 1;
}

/* Feed one buffered byte into the frame parser. Returns 1 when a complete
 * message has been assembled into c->msg, 0 otherwise, -1 on fatal error. */
static int ws_parse_byte(ws_conn_t *c, unsigned char b)
{
    switch (c->p_state) {
    case P_HDR:
        c->p_hdr[c->p_hdr_len++] = b;
        if (c->p_hdr_len < 2)
            return 0;
        c->p_fin = (c->p_hdr[0] & 0x80) != 0;
        c->p_opcode = c->p_hdr[0] & 0x0f;
        c->p_masked = (c->p_hdr[1] & 0x80) != 0;
        if (c->p_opcode != 0x1 && c->p_opcode != 0x2 && c->p_opcode != 0x0 &&
            c->p_opcode != 0x8 && c->p_opcode != 0x9) {
            fprintf(stderr, "[ws_client] error: unexpected opcode 0x%x\n", c->p_opcode);
            return -1;
        }
        if (c->p_opcode == 0x0 && c->msg_opcode < 0) {
            fprintf(stderr, "[ws_client] error: continuation frame without a message\n");
            return -1;
        }
        if ((c->p_opcode == 0x1 || c->p_opcode == 0x2) && c->msg_opcode >= 0) {
            fprintf(stderr, "[ws_client] error: new data frame inside a fragmented message\n");
            return -1;
        }
        if (c->p_opcode == 0x9 && (c->p_hdr[1] & 0x7f) > 125) {
            /* Control frames are at most 125 bytes; the length byte alone
             * proves this one is not (126/127 mean extended length). */
            fprintf(stderr, "[ws_client] error: ping larger than 125 bytes\n");
            return -1;
        }
        if (c->p_opcode != 0x0)
            c->msg_opcode = c->p_opcode;
        uint64_t len = c->p_hdr[1] & 0x7f;
        if (len == 126) {
            c->p_state = P_EXT;
            c->p_hdr_len = 0;
            c->p_hdr_need = 2;
        } else if (len == 127) {
            c->p_state = P_EXT;
            c->p_hdr_len = 0;
            c->p_hdr_need = 8;
        } else {
            c->p_len = len;
            c->p_remaining = len;
            c->p_mask_pos = 0;
            c->p_hdr_len = 0;
            c->p_hdr_need = 4;
            if (len == 0)
                return ws_frame_complete(c);
            c->p_state = c->p_masked ? P_MASK : P_PAYLOAD;
        }
        return 0;
    case P_EXT: {
        c->p_hdr[c->p_hdr_len++] = b;
        if (c->p_hdr_len < c->p_hdr_need)
            return 0;
        uint64_t ext = 0;
        for (size_t i = 0; i < c->p_hdr_need; i++)
            ext = (ext << 8) | c->p_hdr[i];
        c->p_len = ext;
        c->p_remaining = ext;
        c->p_mask_pos = 0;
        c->p_hdr_len = 0;
        c->p_hdr_need = 4;
        if (ext == 0)
            return ws_frame_complete(c);
        c->p_state = c->p_masked ? P_MASK : P_PAYLOAD;
        return 0;
    }
    case P_MASK:
        c->p_mask[c->p_hdr_len++] = b;
        if (c->p_hdr_len < 4)
            return 0;
        c->p_hdr_len = 0;
        if (c->p_remaining == 0)
            return ws_frame_complete(c);
        c->p_state = P_PAYLOAD;
        return 0;
    case P_PAYLOAD:
        break;
    }

    /* P_PAYLOAD: consume one payload byte. */
    if (c->p_masked)
        b ^= c->p_mask[c->p_mask_pos & 3];
    c->p_mask_pos++;
    c->p_remaining--;
    if (c->p_opcode == 0x9) {
        c->ping_buf[c->ping_len++] = b;
    } else if (c->p_opcode == 0x8) {
        /* Close payload: ignore it. */
    } else {
        if (c->msg_len >= WS_MAX_MESSAGE) {
            fprintf(stderr, "[ws_client] error: message larger than %d bytes\n", WS_MAX_MESSAGE);
            return -1;
        }
        c->msg[c->msg_len++] = b;
    }
    if (c->p_remaining == 0)
        return ws_frame_complete(c);
    return 0;
}

long ws_recv(int ws, void *buf, size_t cap, int *type)
{
    ws_conn_t *c = ws_get(ws);
    if (!c || c->dead)
        return -1;
    ws_flush_pong(c);

    /* Drain whatever TLS has available right now (non-blocking socket).
     * A clean close (close_notify) or an error must NOT discard bytes
     * already read: parse the buffered bytes first, and only report the
     * close/error when no complete message comes out of them. */
    int closed = 0;
    for (;;) {
        int ret = mbedtls_ssl_read(&c->ssl, c->rx + c->rx_len,
                                   sizeof(c->rx) - c->rx_len);
        if (ret > 0) {
            c->rx_len += (size_t) ret;
            if (c->rx_len == sizeof(c->rx))
                break;
            continue;
        }
        if (ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE)
            break; /* nothing more right now */
        if (ret == 0) {
            closed = 1;
            break;
        }
        ws_log_error("ssl_read", ret);
        closed = 1;
        break;
    }

    /* Feed the buffered bytes through the parser. */
    while (c->rx_pos < c->rx_len) {
        int r = ws_parse_byte(c, c->rx[c->rx_pos++]);
        if (r < 0) {
            c->dead = 1;
            return -1;
        }
        if (r == 1) {
            if (c->msg_len > cap) {
                fprintf(stderr, "[ws_client] error: message larger than buffer\n");
                c->dead = 1;
                return -1;
            }
            memcpy(buf, c->msg, c->msg_len);
            if (type)
                *type = c->msg_opcode;
            long out = (long) c->msg_len;
            c->msg_len = 0;
            c->msg_opcode = -1;
            if (c->rx_pos == c->rx_len) {
                c->rx_pos = 0;
                c->rx_len = 0;
            }
            if (closed)
                c->dead = 1; /* delivered the last message; next call reports the close */
            return out;
        }
    }
    c->rx_pos = 0;
    c->rx_len = 0;
    if (closed) {
        fprintf(stderr, "[ws_client] error: connection closed by peer\n");
        c->dead = 1;
        return -1;
    }
    return 0; /* no complete message yet */
}

/* ------------------------------------------------------------------ */
/* Close / poll fd                                                    */
/* ------------------------------------------------------------------ */

void ws_close(int ws)
{
    ws_conn_t *c = ws_get(ws);
    if (!c)
        return;
    pthread_mutex_lock(&g_conns_mu);
    ws_conn_free(c);
    pthread_mutex_unlock(&g_conns_mu);
}

int ws_poll_fd(int ws)
{
    ws_conn_t *c = ws_get(ws);
    if (!c || c->dead)
        return -1;
    return c->net.fd;
}
