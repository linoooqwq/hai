// STUN client (RFC 5389) for the host's P2P hole punching: a Binding Request to a public
// STUN server (stun.l.google.com / stun1.l.google.com, UDP 19302) learns the device's public
// IP:port as the router sees it, and comparing the two servers' mapped addresses classifies
// the NAT type. Pure C, POSIX/BSD sockets only, no threads, no extra dependencies; compiled
// with the NDK for aarch64-linux-android. See REMOTE_LAN_PHASE1_PLAN.md section 1.2.
#pragma once

#include <stdint.h>
#include <time.h>

// The NAT type as seen from the two STUN servers. STUN_NAT_FULL_CONE means "a cone NAT whose
// exact subtype (full / restricted / port-restricted) is not distinguished yet"; see the note
// in stun_client.c about the second-probe (change-address) step public Google STUN does not
// support.
enum stun_nat_type {
    STUN_NAT_UNKNOWN = 0,   // no usable response from either server
    STUN_NAT_OPEN,          // no NAT: the mapped address equals the local socket address
    STUN_NAT_FULL_CONE,     // cone NAT; exact subtype unknown (restricted / port-restricted not separated)
    STUN_NAT_RESTRICTED,    // reserved (needs the change-address probe, not available on Google STUN)
    STUN_NAT_PORT_RESTRICTED, // reserved (needs the change-address probe, not available on Google STUN)
    STUN_NAT_SYMMETRIC      // the two servers saw different mapped addresses
};

// One STUN probe result (EasyTier StunInfo fields, borrowed): public_ip is network byte order
// and 0 when unknown; public_port / min_port / max_port are host byte order; last_update_time
// is the time the probe ran.
struct stun_info {
    uint32_t public_ip;             /* network byte order, 0 if unknown */
    char public_ip_str[16];
    uint16_t public_port;           /* host byte order */
    uint16_t min_port;              /* host byte order: smallest mapped port seen */
    uint16_t max_port;              /* host byte order: largest mapped port seen */
    enum stun_nat_type nat_type;
    time_t last_update_time;
};

// Human-readable NAT type name for logs.
const char *stun_nat_type_name(enum stun_nat_type t);

// Query both STUN servers and classify the NAT type. 0 on success (both answered); -1 on
// failure (neither answered). On partial success (one answered) the known fields are filled,
// nat_type is STUN_NAT_UNKNOWN, and -1 is returned. timeout_ms is the total budget for the
// whole probe (both servers, retries included).
int stun_detect(struct stun_info *out, int timeout_ms);

// Same as stun_detect(), but against the given hostnames (port 19302). Used by
// devtools/stun_test.c to run the probe against local fake STUN servers; production
// callers use stun_detect() and the Google servers.
int stun_detect_servers(struct stun_info *out, int timeout_ms, const char *host_a, const char *host_b);

// Same probe, but on a caller-owned UDP socket (which the caller keeps using
// afterwards). The socket must already exist (bound or not); it is NOT closed
// here. This is what the hole-punch layer uses: the STUN probe, the punch
// packets and the direct game frames must all leave from the same local port,
// or the router hands them different public mappings. timeout_ms is the total
// budget for the whole probe.
int stun_detect_on_fd(int fd, struct stun_info *out, int timeout_ms);
