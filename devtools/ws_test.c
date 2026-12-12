/*
 * ws_test.c - standalone validation for Option B (hand-rolled RFC 6455
 * WebSocket client + vendored MbedTLS 3.x), REMOTE_LAN Phase 1.
 *
 * Connects to a WSS echo server (default wss://echo.websocket.org), sends
 * a 76-byte and a 1152-byte binary frame, and verifies the echo byte for
 * byte. The echo may come back as a text frame (some servers echo binary
 * as text), and the server may send an unsolicited greeting frame first;
 * both are tolerated: only the frame whose length matches the sent size
 * is checked. This is the validation step of REMOTE_LAN_PHASE1_PLAN.md
 * section 1 / section 6.1. It is NOT game code: no lan_worker, no relay,
 * no virtual IP routing here.
 *
 * Usage: ws_test [--insecure] [wss://host[:port][/path]]
 *
 * --insecure skips certificate verification (test-only escape hatch for a
 * local self-signed WSS server, per the plan's Step 4 fallback). Default
 * is to verify against the system CA store and fail on a bad chain.
 *
 * Exit code 0 on success, non-zero on failure. Log lines start with
 * [ws_test]. Build: see devtools/ws_test_build.sh for the Linux-native
 * build, or nxnative/dm/android/build.py --exe for the Android binary.
 */

#define _POSIX_C_SOURCE 200809L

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
#include <sys/socket.h>
#include <sys/types.h>
#include <netdb.h>
#include <arpa/inet.h>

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
#define RECV_TIMEOUT_MS 10000

static void log_error(const char *what, int ret)
{
    char buf[256];
    mbedtls_strerror(ret, buf, sizeof(buf));
    fprintf(stderr, "[ws_test] error: %s: -0x%04x %s\n", what, (unsigned int) -ret, buf);
}

static int64_t now_ms(void)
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
    int use_tls;
} ws_url_t;

static int parse_url(const char *url, ws_url_t *out)
{
    const char *p = url;
    memset(out, 0, sizeof(*out));
    if (strncmp(p, "wss://", 6) == 0) {
        out->use_tls = 1;
        p += 6;
    } else if (strncmp(p, "ws://", 5) == 0) {
        out->use_tls = 0;
        p += 5;
    } else {
        fprintf(stderr, "[ws_test] error: url must start with ws:// or wss://\n");
        return -1;
    }
    const char *slash = strchr(p, '/');
    const char *host_end = slash ? slash : p + strlen(p);
    const char *colon = memchr(p, ':', (size_t) (host_end - p));
    if (colon) {
        size_t hlen = (size_t) (colon - p);
        size_t plen = (size_t) (host_end - colon - 1);
        if (hlen == 0 || hlen >= sizeof(out->host) || plen == 0 ||
            plen >= sizeof(out->port)) {
            fprintf(stderr, "[ws_test] error: bad host/port in url\n");
            return -1;
        }
        memcpy(out->host, p, hlen);
        out->host[hlen] = '\0';
        memcpy(out->port, colon + 1, plen);
        out->port[plen] = '\0';
    } else {
        size_t hlen = (size_t) (host_end - p);
        if (hlen == 0 || hlen >= sizeof(out->host)) {
            fprintf(stderr, "[ws_test] error: bad host in url\n");
            return -1;
        }
        memcpy(out->host, p, hlen);
        out->host[hlen] = '\0';
        snprintf(out->port, sizeof(out->port), "%d", out->use_tls ? 443 : 80);
    }
    if (slash) {
        if (strlen(slash) >= sizeof(out->path)) {
            fprintf(stderr, "[ws_test] error: path too long\n");
            return -1;
        }
        strcpy(out->path, slash);
    } else {
        strcpy(out->path, "/");
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* TLS plumbing                                                        */
/* ------------------------------------------------------------------ */

/* Load trust anchors. Returns 1 if a CA was loaded (verification can be
 * required), 0 if none was found (caller falls back to OPTIONAL and logs
 * it loudly). Android keeps its system CAs as DER files under
 * /system/etc/security/cacerts/*.0; Linux keeps a PEM bundle. */
static int load_ca(mbedtls_x509_crt *ca)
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
    /* Android system CA store: one DER certificate per *.0 file. */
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

typedef struct {
    mbedtls_net_context net;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config conf;
    mbedtls_x509_crt ca;
    mbedtls_ctr_drbg_context drbg;
    mbedtls_entropy_context entropy;
    int verify_required;
} tls_t;

static int tls_connect(tls_t *t, const ws_url_t *url, int insecure,
                       int64_t *handshake_ms)
{
    int ret;
    mbedtls_net_init(&t->net);
    mbedtls_ssl_init(&t->ssl);
    mbedtls_ssl_config_init(&t->conf);
    mbedtls_x509_crt_init(&t->ca);
    mbedtls_ctr_drbg_init(&t->drbg);
    mbedtls_entropy_init(&t->entropy);

    if ((ret = mbedtls_ctr_drbg_seed(&t->drbg, mbedtls_entropy_func,
                                     &t->entropy, (const unsigned char *) "ws_test",
                                     7)) != 0) {
        log_error("ctr_drbg_seed", ret);
        return -1;
    }
    if ((ret = mbedtls_net_connect(&t->net, url->host, url->port,
                                   MBEDTLS_NET_PROTO_TCP)) != 0) {
        log_error("net_connect", ret);
        return -1;
    }
    if (!url->use_tls)
        return 0; /* plaintext ws://, no TLS layer */

    t->verify_required = load_ca(&t->ca) && !insecure;
    if ((ret = mbedtls_ssl_config_defaults(&t->conf,
                                           MBEDTLS_SSL_IS_CLIENT,
                                           MBEDTLS_SSL_TRANSPORT_STREAM,
                                           MBEDTLS_SSL_PRESET_DEFAULT)) != 0) {
        log_error("ssl_config_defaults", ret);
        return -1;
    }
    mbedtls_ssl_conf_authmode(&t->conf, t->verify_required
                              ? MBEDTLS_SSL_VERIFY_REQUIRED
                              : MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_ca_chain(&t->conf, &t->ca, NULL);
    mbedtls_ssl_conf_rng(&t->conf, mbedtls_ctr_drbg_random, &t->drbg);
    if ((ret = mbedtls_ssl_setup(&t->ssl, &t->conf)) != 0) {
        log_error("ssl_setup", ret);
        return -1;
    }
    if ((ret = mbedtls_ssl_set_hostname(&t->ssl, url->host)) != 0) {
        log_error("ssl_set_hostname", ret);
        return -1;
    }
    mbedtls_ssl_set_bio(&t->ssl, &t->net, mbedtls_net_send, mbedtls_net_recv, NULL);
    int64_t start = now_ms();
    while ((ret = mbedtls_ssl_handshake(&t->ssl)) != 0) {
        if (ret != MBEDTLS_ERR_SSL_WANT_READ && ret != MBEDTLS_ERR_SSL_WANT_WRITE) {
            log_error("ssl_handshake", ret);
            return -1;
        }
    }
    *handshake_ms = now_ms() - start;
    uint32_t flags = mbedtls_ssl_get_verify_result(&t->ssl);
    fprintf(stderr, "[ws_test] tls verify: %s (flags 0x%08x)\n",
            t->verify_required ? "required" : "OPTIONAL",
            (unsigned int) flags);
    if (t->verify_required && flags != 0) {
        fprintf(stderr, "[ws_test] error: certificate verification failed\n");
        return -1;
    }
    return 0;
}

static void tls_close(tls_t *t)
{
    mbedtls_ssl_close_notify(&t->ssl);
    mbedtls_net_free(&t->net);
    mbedtls_ssl_free(&t->ssl);
    mbedtls_ssl_config_free(&t->conf);
    mbedtls_x509_crt_free(&t->ca);
    mbedtls_ctr_drbg_free(&t->drbg);
    mbedtls_entropy_free(&t->entropy);
}

/* Write all bytes through TLS (or plain TCP for ws://). */
static int tls_write_all(tls_t *t, const unsigned char *buf, size_t len)
{
    size_t off = 0;
    while (off < len) {
        int ret = mbedtls_ssl_write(&t->ssl, buf + off, len - off);
        if (ret < 0) {
            if (ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE)
                continue;
            log_error("ssl_write", ret);
            return -1;
        }
        off += (size_t) ret;
    }
    return 0;
}

/* Read exactly len bytes (or fail). */
static int tls_read_exact(tls_t *t, unsigned char *buf, size_t len)
{
    size_t off = 0;
    int64_t deadline = now_ms() + RECV_TIMEOUT_MS;
    while (off < len) {
        int ret = mbedtls_ssl_read(&t->ssl, buf + off, len - off);
        if (ret > 0) {
            off += (size_t) ret;
            continue;
        }
        if (ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE) {
            if (now_ms() > deadline) {
                fprintf(stderr, "[ws_test] error: read timed out\n");
                return -1;
            }
            struct timespec ts = { 0, 5 * 1000 * 1000 };
            nanosleep(&ts, NULL);
            continue;
        }
        if (ret == 0) {
            fprintf(stderr, "[ws_test] error: connection closed by peer\n");
            return -1;
        }
        log_error("ssl_read", ret);
        return -1;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* WebSocket framing (RFC 6455, client side)                           */
/* ------------------------------------------------------------------ */

/* Case-insensitive response-header lookup. HTTP header names are
 * case-insensitive (RFC 9110), and some servers send them lowercase:
 * echo.websocket.org (Fly.io) replies "sec-websocket-accept:" and a
 * case-sensitive strstr for "Sec-WebSocket-Accept:" misses it even when
 * the value is correct. Copies the trimmed value into buf; returns 0 on
 * success, -1 when the header is absent or the value does not fit. */
static int header_value(const char *resp, const char *name, char *buf, size_t cap)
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

static int ws_http_upgrade(tls_t *t, const ws_url_t *url, char *accept_out,
                           size_t accept_cap)
{
    unsigned char key_raw[WS_KEY_BYTES];
    if (mbedtls_ctr_drbg_random(&t->drbg, key_raw, sizeof(key_raw)) != 0) {
        fprintf(stderr, "[ws_test] error: drbg random failed for Sec-WebSocket-Key\n");
        return -1;
    }
    char key_b64[32];
    size_t key_len = 0;
    if (mbedtls_base64_encode((unsigned char *) key_b64, sizeof(key_b64), &key_len,
                               key_raw, sizeof(key_raw)) != 0) {
        fprintf(stderr, "[ws_test] error: base64 encode of key failed\n");
        return -1;
    }
    key_b64[key_len] = '\0';

    /* Expected accept: base64(sha1(key + GUID)). */
    char concat[64];
    snprintf(concat, sizeof(concat), "%s%s", key_b64, WS_GUID);
    unsigned char digest[20];
    if (mbedtls_sha1((const unsigned char *) concat, strlen(concat), digest) != 0) {
        fprintf(stderr, "[ws_test] error: sha1 failed\n");
        return -1;
    }
    size_t accept_len = 0;
    if (mbedtls_base64_encode((unsigned char *) accept_out, accept_cap, &accept_len,
                               digest, sizeof(digest)) != 0) {
        fprintf(stderr, "[ws_test] error: base64 encode of accept failed\n");
        return -1;
    }
    accept_out[accept_len] = '\0';

    char req[1024];
    int n = snprintf(req, sizeof(req),
                     "GET %s HTTP/1.1\r\n"
                     "Host: %s:%s\r\n"
                     "Upgrade: websocket\r\n"
                     "Connection: Upgrade\r\n"
                     "Sec-WebSocket-Key: %s\r\n"
                     "Sec-WebSocket-Version: 13\r\n"
                     "\r\n",
                     url->path, url->host, url->port, key_b64);
    if (n < 0 || (size_t) n >= sizeof(req)) {
        fprintf(stderr, "[ws_test] error: upgrade request too long\n");
        return -1;
    }
    if (tls_write_all(t, (const unsigned char *) req, (size_t) n) != 0)
        return -1;

    /* Read headers until the blank line. */
    char resp[4096];
    size_t rlen = 0;
    while (rlen + 1 < sizeof(resp)) {
        unsigned char c;
        if (tls_read_exact(t, &c, 1) != 0)
            return -1;
        resp[rlen++] = (char) c;
        resp[rlen] = '\0';
        if (rlen >= 4 && memcmp(resp + rlen - 4, "\r\n\r\n", 4) == 0)
            break;
    }
    if (strncmp(resp, "HTTP/1.1 101", 12) != 0 && strncmp(resp, "HTTP/1.0 101", 12) != 0) {
        fprintf(stderr, "[ws_test] error: upgrade rejected: %.64s\n", resp);
        return -1;
    }
    char got_accept[64];
    if (header_value(resp, "sec-websocket-accept", got_accept, sizeof(got_accept)) != 0) {
        fprintf(stderr, "[ws_test] error: Sec-WebSocket-Accept header missing\n");
        return -1;
    }
    if (strcmp(got_accept, accept_out) != 0) {
        fprintf(stderr, "[ws_test] error: Sec-WebSocket-Accept mismatch (got '%s', want '%s')\n",
                got_accept, accept_out);
        return -1;
    }
    return 0;
}

/* Send one binary frame (client frames are always masked). */
static int ws_send_binary(tls_t *t, const unsigned char *payload, size_t len)
{
    unsigned char hdr[14];
    size_t hlen = 2;
    hdr[0] = 0x82; /* FIN + binary opcode */
    if (len < 126) {
        hdr[1] = 0x80 | (unsigned char) len;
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
    if (mbedtls_ctr_drbg_random(&t->drbg, mask, sizeof(mask)) != 0) {
        fprintf(stderr, "[ws_test] error: drbg random failed for frame mask\n");
        return -1;
    }
    memcpy(hdr + hlen, mask, 4);
    hlen += 4;
    if (tls_write_all(t, hdr, hlen) != 0)
        return -1;
    /* Mask the payload on the fly in 4 KB chunks. */
    unsigned char chunk[4096];
    size_t off = 0;
    while (off < len) {
        size_t n = len - off < sizeof(chunk) ? len - off : sizeof(chunk);
        for (size_t i = 0; i < n; i++)
            chunk[i] = payload[off + i] ^ mask[(off + i) & 3];
        if (tls_write_all(t, chunk, n) != 0)
            return -1;
        off += n;
    }
    return 0;
}

/* Receive one complete message, reassembling continuation frames.
 * Replies to ping with pong. Accepts text (0x1) and binary (0x2) data
 * frames: some echo servers (echo.websocket.org behind Fly.io) echo a
 * binary message back as text, and may first send a greeting text frame
 * ("Request served by ..."). The caller checks length and payload, so
 * this function only reports what arrived. Returns payload length, or
 * -1 on error; *opcode_out gets the first frame's opcode. */
static long ws_recv_msg(tls_t *t, unsigned char *buf, size_t cap, int *opcode_out)
{
    size_t total = 0;
    int msg_opcode = -1;
    for (;;) {
        unsigned char h[2];
        if (tls_read_exact(t, h, 2) != 0)
            return -1;
        int fin = (h[0] & 0x80) != 0;
        int opcode = h[0] & 0x0f;
        int masked = (h[1] & 0x80) != 0;
        uint64_t len = h[1] & 0x7f;
        if (len == 126) {
            unsigned char e[2];
            if (tls_read_exact(t, e, 2) != 0)
                return -1;
            len = ((uint64_t) e[0] << 8) | e[1];
        } else if (len == 127) {
            unsigned char e[8];
            if (tls_read_exact(t, e, 8) != 0)
                return -1;
            len = 0;
            for (int i = 0; i < 8; i++)
                len = (len << 8) | e[i];
        }
        unsigned char mask[4] = { 0, 0, 0, 0 };
        if (masked && tls_read_exact(t, mask, 4) != 0)
            return -1;
        if (opcode == 0x8) { /* close */
            fprintf(stderr, "[ws_test] error: server sent close\n");
            return -1;
        }
        if (opcode == 0x9) { /* ping: reply pong with the same payload */
            unsigned char ping[128];
            if (len > 125) { /* RFC 6455: control frames are at most 125 bytes */
                fprintf(stderr, "[ws_test] error: ping larger than 125 bytes\n");
                return -1;
            }
            if (len > 0 && tls_read_exact(t, ping, (size_t) len) != 0)
                return -1;
            if (masked) {
                for (uint64_t i = 0; i < len; i++)
                    ping[i] ^= mask[i & 3];
            }
            unsigned char ph[2] = { 0x8a, (unsigned char) (0x80 | len) };
            unsigned char pm[4];
            if (mbedtls_ctr_drbg_random(&t->drbg, pm, sizeof(pm)) != 0)
                return -1;
            unsigned char pong[1030];
            memcpy(pong, ph, 2);
            memcpy(pong + 2, pm, 4);
            for (uint64_t i = 0; i < len; i++)
                pong[6 + i] = ping[i] ^ pm[i & 3];
            if (tls_write_all(t, pong, 6 + (size_t) len) != 0)
                return -1;
            continue;
        }
        if (opcode != 0x2 && opcode != 0x1 && opcode != 0x0) {
            fprintf(stderr, "[ws_test] error: unexpected opcode 0x%x\n", opcode);
            return -1;
        }
        if (opcode == 0x0 && msg_opcode < 0) {
            fprintf(stderr, "[ws_test] error: continuation frame without a message\n");
            return -1;
        }
        if (opcode != 0x0)
            msg_opcode = opcode;
        if (total + len > cap) {
            fprintf(stderr, "[ws_test] error: message larger than buffer\n");
            return -1;
        }
        if (len > 0) {
            if (tls_read_exact(t, buf + total, (size_t) len) != 0)
                return -1;
            if (masked) {
                for (uint64_t i = 0; i < len; i++)
                    buf[total + i] ^= mask[i & 3];
            }
            total += (size_t) len;
        }
        if (fin) {
            *opcode_out = msg_opcode;
            return (long) total;
        }
    }
}

/* ------------------------------------------------------------------ */
/* main                                                                */
/* ------------------------------------------------------------------ */

static void fill_pattern(unsigned char *buf, size_t len)
{
    for (size_t i = 0; i < len; i++)
        buf[i] = (unsigned char) ((i * 7 + 3) & 0xff);
}

int main(int argc, char **argv)
{
    const char *url_str = "wss://echo.websocket.org";
    int insecure = 0;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--insecure") == 0) {
            insecure = 1;
        } else {
            url_str = argv[i];
        }
    }
    if (insecure)
        fprintf(stderr, "[ws_test] WARNING: --insecure, certificate verification OFF\n");
    fprintf(stderr, "[ws_test] mbedtls %s\n", MBEDTLS_VERSION_STRING);

    ws_url_t url;
    if (parse_url(url_str, &url) != 0)
        return 2;
    if (!url.use_tls) {
        /* Plain ws:// is out of scope: the relay is WSS-only (Altare
         * exposes HTTPS 443). A local test server must be wss:// too;
         * a self-signed certificate is accepted with a warning (see
         * load_ca / VERIFY_OPTIONAL). */
        fprintf(stderr, "[ws_test] error: ws:// without TLS is not supported, use wss://\n");
        return 2;
    }

    tls_t t;
    memset(&t, 0, sizeof(t));
    int64_t handshake_ms = 0;
    if (tls_connect(&t, &url, insecure, &handshake_ms) != 0)
        return 3;
    printf("[ws_test] connected\n");
    fflush(stdout);

    char accept[64];
    if (ws_http_upgrade(&t, &url, accept, sizeof(accept)) != 0) {
        tls_close(&t);
        return 4;
    }
    printf("[ws_test] tls_handshake_ms: %lld ms\n", (long long) handshake_ms);
    fflush(stdout);

    static const size_t sizes[2] = { 76, 1152 };
    unsigned char send_buf[2048];
    unsigned char recv_buf[2048];
    for (int i = 0; i < 2; i++) {
        size_t n = sizes[i];
        fill_pattern(send_buf, n);
        int64_t start = now_ms();
        if (ws_send_binary(&t, send_buf, n) != 0) {
            tls_close(&t);
            return 5;
        }
        printf("[ws_test] sent %zu bytes\n", n);
        fflush(stdout);
        /* The echo may arrive as a text frame, and the server may send an
         * unsolicited frame first (a greeting). Skip frames whose length
         * cannot be the echo; verify the one that matches by payload. */
        int ok = 0;
        for (int attempt = 0; attempt < 5 && !ok; attempt++) {
            int opcode = 0;
            long got = ws_recv_msg(&t, recv_buf, sizeof(recv_buf), &opcode);
            if (got < 0) {
                tls_close(&t);
                return 6;
            }
            if ((size_t) got != n) {
                const char *kind = opcode == 0x1 ? "text" : "binary";
                if (opcode == 0x1 && got > 0 && got <= 256) {
                    char preview[49];
                    size_t plen = (size_t) got < 48 ? (size_t) got : 48;
                    for (size_t k = 0; k < plen; k++) {
                        unsigned char c = recv_buf[k];
                        preview[k] = (c >= 0x20 && c < 0x7f) ? (char) c : '.';
                    }
                    preview[plen] = '\0';
                    printf("[ws_test] note: skipped %s frame, %ld bytes: \"%s\"\n",
                           kind, got, preview);
                } else {
                    printf("[ws_test] note: skipped %s frame, %ld bytes\n", kind, got);
                }
                fflush(stdout);
                continue;
            }
            if (memcmp(send_buf, recv_buf, n) != 0) {
                fprintf(stderr, "[ws_test] error: echo payload mismatch for %zu bytes (%s frame)\n",
                        n, opcode == 0x1 ? "text" : "binary");
                tls_close(&t);
                return 7;
            }
            ok = 1;
        }
        if (!ok) {
            fprintf(stderr, "[ws_test] error: no matching echo for %zu bytes after 5 frames\n", n);
            tls_close(&t);
            return 7;
        }
        int64_t rtt = now_ms() - start;
        printf("[ws_test] received %zu bytes OK\n", n);
        printf("[ws_test] rtt_ms: %lld ms\n", (long long) rtt);
        fflush(stdout);
    }

    tls_close(&t);
    return 0;
}
