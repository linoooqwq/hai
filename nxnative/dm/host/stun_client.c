// STUN client (RFC 5389). Pure C, POSIX/BSD sockets only, no threads, no extra
// dependencies; compiles with the NDK for aarch64-linux-android. A Binding Request is
// sent to two public STUN servers; each answer's XOR-MAPPED-ADDRESS (MAPPED-ADDRESS as
// fallback) gives the device's public IP:port as the router sees it, and comparing the
// two servers' mapped addresses classifies the NAT type (REMOTE_LAN_PHASE1_PLAN.md 1.2,
// EasyTier's StunInfo in REMOTE_LAN_BORROW_LIST.md section 2).
//
// Both queries go out on ONE local UDP socket: the NAT classification only means
// something when the two servers see the same source port. (A fresh socket per
// server would give different source ports, and a cone NAT would then look
// symmetric because the mapped ports differ.)
#include "stun_client.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define STUN_PORT 19302
#define STUN_MAGIC_COOKIE 0x2112A442u
#define STUN_BINDING_REQUEST 0x0001
#define STUN_BINDING_RESPONSE 0x0101
#define STUN_ATTR_MAPPED_ADDRESS 0x0001
#define STUN_ATTR_XOR_MAPPED_ADDRESS 0x0020
#define STUN_MAX_ATTEMPTS 3
// The two Google STUN servers used to compare mapped addresses.
#define STUN_HOST_A "stun.l.google.com"
#define STUN_HOST_B "stun1.l.google.com"

// One mapped address as the STUN server saw it: IPv4, network byte order for both.
struct stun_addr {
    uint32_t ip;   /* network byte order */
    uint16_t port; /* host byte order */
};

static int now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int)(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

// Fill the 96-bit transaction ID from the best available entropy: /dev/urandom first,
// then rand() so the client is still functional on a restricted device.
static void random_tid(uint8_t tid[12]) {
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        ssize_t n = read(fd, tid, 12);
        close(fd);
        if (n == 12) return;
    }
    // Fallback only when /dev/urandom is unavailable: seed once so the
    // transaction IDs are not the same on every run.
    static int seeded = 0;
    if (!seeded) {
        srand((unsigned)(time(NULL) ^ getpid()));
        seeded = 1;
    }
    for (int i = 0; i < 12; i++) tid[i] = (uint8_t)(rand() & 0xff);
}

// Build a 20-byte RFC 5389 Binding Request: type 0x0001, magic cookie, 96-bit tid.
static void build_binding_request(uint8_t buf[20]) {
    buf[0] = 0; buf[1] = 1;                          // type = Binding Request
    buf[2] = 0; buf[3] = 0;                          // message length = 0 (no attributes)
    uint32_t cookie = htonl(STUN_MAGIC_COOKIE);   // wire order: 21 12 a4 42
    memcpy(buf + 4, &cookie, 4);                     // magic cookie
    uint8_t tid[12];
    random_tid(tid);
    memcpy(buf + 8, tid, 12);
}

// Parse an address attribute value (IPv4 only). When xor is set the port is XORed with
// the high 16 bits of the magic cookie and the IP with the cookie itself (RFC 5389 15.1).
static int parse_stun_addr(const uint8_t *a, int alen, int xor, struct stun_addr *out) {
    if (alen < 8) return 0;
    if ((a[1] & 0x7f) != 0x01) return 0;             // IPv4 family only
    uint16_t port = (uint16_t)((a[2] << 8) | a[3]);
    uint32_t ip = ((uint32_t)a[4] << 24) | ((uint32_t)a[5] << 16) | ((uint32_t)a[6] << 8) | a[7];
    if (xor) {
        port ^= (uint16_t)(STUN_MAGIC_COOKIE >> 16);
        ip ^= STUN_MAGIC_COOKIE;
    }
    // ip above is the host-order numeric value of the address bytes; the
    // caller-visible field is network byte order (as in_addr.s_addr), so
    // convert: without this, inet_ntop prints the octets reversed and the
    // open-NAT comparison against getsockname() never matches.
    out->ip = htonl(ip);
    out->port = port;
    return 1;
}

// Validate a Binding Response: STUN magic cookie and the transaction ID must match the
// request, otherwise it is a stale or spoofed datagram and is ignored. Prefer
// XOR-MAPPED-ADDRESS, fall back to MAPPED-ADDRESS.
static int parse_binding_response(const uint8_t *buf, int len, const uint8_t *req, struct stun_addr *mapped) {
    if (len < 20) return 0;
    if (buf[0] != 0x01 || buf[1] != 0x01) return 0;  // type = Binding Response
    uint32_t cookie = ((uint32_t)buf[4] << 24) | ((uint32_t)buf[5] << 16) | ((uint32_t)buf[6] << 8) | buf[7];
    if (cookie != STUN_MAGIC_COOKIE) return 0;
    if (memcmp(buf + 8, req + 8, 12) != 0) return 0; // transaction id must match
    int have_xor = 0, have_plain = 0;
    int off = 20;
    while (off + 4 <= len) {
        uint16_t type = (uint16_t)((buf[off] << 8) | buf[off + 1]);
        uint16_t alen = (uint16_t)((buf[off + 2] << 8) | buf[off + 3]);
        off += 4;
        if (off + alen > len) break;
        if (type == STUN_ATTR_XOR_MAPPED_ADDRESS && !have_xor) {
            have_xor = parse_stun_addr(buf + off, alen, 1, mapped);
        } else if (type == STUN_ATTR_MAPPED_ADDRESS && !have_plain) {
            have_plain = parse_stun_addr(buf + off, alen, 0, mapped);
        }
        off += alen + (alen & 1);                    // attributes are 4-byte aligned
    }
    return have_xor || have_plain;
}

// Resolve one STUN server hostname to an AF_INET socket address.
static int resolve_stun(const char *host, struct sockaddr_in *sa) {
    struct addrinfo hints, *res = NULL;
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_DGRAM;
    if (getaddrinfo(host, NULL, &hints, &res) != 0 || !res) return 0;
    struct sockaddr_in *a = (struct sockaddr_in *)res->ai_addr;
    *sa = *a;
    sa->sin_port = htons(STUN_PORT);
    freeaddrinfo(res);
    return 1;
}

// Query one STUN server on the shared socket fd: send a Binding Request and wait for
// the matching response, retrying up to STUN_MAX_ATTEMPTS times while the caller's
// budget allows. Returns 1 on success (mapped filled), 0 on failure.
static int stun_query(int fd, const struct sockaddr_in *dst, int budget_ms, struct stun_addr *mapped) {
    uint8_t req[20];
    build_binding_request(req);
    int start = now_ms();
    for (int attempt = 0; attempt < STUN_MAX_ATTEMPTS; attempt++) {
        if (sendto(fd, req, sizeof req, 0, (const struct sockaddr *)dst, sizeof *dst) < 0) {
            return 0;
        }
        int elapsed = now_ms() - start;
        int wait = budget_ms - elapsed;
        if (wait < 1) wait = 1;
        struct pollfd p;
        p.fd = fd;
        p.events = POLLIN;
        int r = poll(&p, 1, wait);
        if (r > 0) {
            uint8_t buf[2048];
            struct sockaddr_in from;
            socklen_t fl = sizeof from;
            ssize_t n = recvfrom(fd, buf, sizeof buf, 0, (struct sockaddr *)&from, &fl);
            if (n > 0 && parse_binding_response(buf, (int)n, req, mapped)) {
                return 1;
            }
        }
        // Timeout or an unusable response: retry while budget remains.
    }
    return 0;
}

// Copy a mapped address into the caller-visible fields (public IP/port, min/max port).
static void stun_apply(struct stun_info *out, const struct stun_addr *m) {
    if (m->ip) {
        out->public_ip = m->ip;
        inet_ntop(AF_INET, &m->ip, out->public_ip_str, sizeof out->public_ip_str);
    }
    out->public_port = m->port;
    if (out->min_port == 0 || m->port < out->min_port) out->min_port = m->port;
    if (m->port > out->max_port) out->max_port = m->port;
}

const char *stun_nat_type_name(enum stun_nat_type t) {
    switch (t) {
        case STUN_NAT_OPEN: return "open";
        case STUN_NAT_FULL_CONE: return "full_cone";
        case STUN_NAT_RESTRICTED: return "restricted";
        case STUN_NAT_PORT_RESTRICTED: return "port_restricted";
        case STUN_NAT_SYMMETRIC: return "symmetric";
        case STUN_NAT_UNKNOWN:
        default: return "unknown";
    }
}

// Classify the NAT type from the two servers' mapped addresses and the local
// socket address. Kept as a pure function so it can be unit-tested without a
// network (see the /tmp harness, not committed). Distinguishing full cone from
// restricted / port-restricted needs a second probe with a changed source
// address (RFC 3489 "change-address"), which the public Google STUN servers do
// not support, so callers must treat full_cone as "a cone NAT whose exact
// subtype is unknown".
static enum stun_nat_type stun_classify(const struct stun_addr *a, const struct stun_addr *b,
                                        const struct stun_addr *local) {
    if (a->ip != b->ip || a->port != b->port) {
        return STUN_NAT_SYMMETRIC;   // the router mapped us differently per server
    }
    if (local->ip == a->ip && local->port == a->port) {
        return STUN_NAT_OPEN;        // no NAT: the mapped address is our own
    }
    return STUN_NAT_FULL_CONE;
}

// The probe itself: query both servers on fd (one socket, so both see the
// same source port) and classify the NAT type. The caller owns fd and
// decides whether to close it; out must already be zeroed with nat_type
// UNKNOWN and last_update_time set.
static int stun_detect_impl(int fd, struct stun_info *out, int timeout_ms,
                            const char *host_a, const char *host_b) {
    struct sockaddr_in srv_a, srv_b;
    int have_a = resolve_stun(host_a, &srv_a);
    int have_b = resolve_stun(host_b, &srv_b);
    if (!have_a && !have_b) return -1;

    struct sockaddr_in me;
    socklen_t ml = sizeof me;
    struct stun_addr local = { 0, 0 };
    if (getsockname(fd, (struct sockaddr *)&me, &ml) == 0) {
        local.ip = me.sin_addr.s_addr;
        local.port = ntohs(me.sin_port);
    }
    struct stun_addr mapped_a, mapped_b;
    memset(&mapped_a, 0, sizeof mapped_a);
    memset(&mapped_b, 0, sizeof mapped_b);
    int qa = have_a && stun_query(fd, &srv_a, timeout_ms / 2, &mapped_a);
    int qb = have_b && stun_query(fd, &srv_b, timeout_ms / 2, &mapped_b);
    // The socket may have been bound on first send; re-read the local address.
    if (getsockname(fd, (struct sockaddr *)&me, &ml) == 0) {
        local.ip = me.sin_addr.s_addr;
        local.port = ntohs(me.sin_port);
    }

    if (!qa && !qb) {
        out->nat_type = STUN_NAT_UNKNOWN;
        fprintf(stderr, "[lan] stun: no STUN response (neither server answered)\n");
        return -1;   // neither server answered: nothing usable to report
    }

    if (qa) stun_apply(out, &mapped_a);
    if (qb) stun_apply(out, &mapped_b);

    if (qa && qb) {
        out->nat_type = stun_classify(&mapped_a, &mapped_b, &local);
        fprintf(stderr, "[lan] stun: nat type %s, public %s:%u\n",
                stun_nat_type_name(out->nat_type), out->public_ip_str, out->public_port);
        return 0;
    }

    // Only one server answered: report what is known, but the NAT type is not usable.
    out->nat_type = STUN_NAT_UNKNOWN;
    fprintf(stderr, "[lan] stun: nat type %s, public %s:%u (one server answered)\n",
            stun_nat_type_name(out->nat_type), out->public_ip_str, out->public_port);
    return -1;
}

int stun_detect_servers(struct stun_info *out, int timeout_ms, const char *host_a, const char *host_b) {
    memset(out, 0, sizeof *out);
    out->nat_type = STUN_NAT_UNKNOWN;
    out->last_update_time = time(NULL);
    if (timeout_ms <= 0) timeout_ms = 5000;

    // One socket for both queries, so both servers see the same source port
    // and the mapped addresses are comparable (see the file header).
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    int r = stun_detect_impl(fd, out, timeout_ms, host_a, host_b);
    close(fd);
    return r;
}

// Probe on a caller-owned socket: same two-server query and classification,
// but the socket stays open for the caller (hole punching reuses it).
int stun_detect_on_fd(int fd, struct stun_info *out, int timeout_ms) {
    if (fd < 0) return -1;
    memset(out, 0, sizeof *out);
    out->nat_type = STUN_NAT_UNKNOWN;
    out->last_update_time = time(NULL);
    if (timeout_ms <= 0) timeout_ms = 5000;
    return stun_detect_impl(fd, out, timeout_ms, STUN_HOST_A, STUN_HOST_B);
}

int stun_detect(struct stun_info *out, int timeout_ms) {
    return stun_detect_servers(out, timeout_ms, STUN_HOST_A, STUN_HOST_B);
}
