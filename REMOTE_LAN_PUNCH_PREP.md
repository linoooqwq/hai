# Remote LAN B-line: prep for the 9 host changes (hole punching + LDN/socket wiring)

> Update 2026-12-13: A-line landed the 9 changes in `65dee41c` (merged into
> this branch as `2068ea05`), so the table below is now the record of what
> A-line did, not a to-do list. The punch wiring on top of it is done too:
> `stun_detect_on_fd()` (STUN on the shared P2P socket) plus the P2P
> functions in `lan_relay.c` (`dm_lan_p2p_start` / `dm_lan_p2p_send_udp` /
> `dm_lan_p2p_on_packet`, STUN helper thread, relay-thread P2P socket poll
> and punch tick, `DM_LAN_P2P` switch). What is left is live verification
> on real devices (see "Verification" at the end).
>
> Status: STUN done (`104757ae`), punch state machine done (this branch),
> `lan_relay.c` not landed yet (A-line, branch `lan/ws-client`, `ws_client.c`
> at `b27d6733`). Nothing below is wired in yet: the 9 changes below all call
> into `lan_relay.h`, which A-line defines. When `lan_relay.c` lands, wire
> each point, compile, and run the loopback test.
>
> Line numbers are for `hle_ldn.c` / `hle_socket.c` at `cf32ed15` (unchanged
> by the STUN/punch commits, which only added files). Virtual network is
> `10.114.0.0/16` throughout (host `10.114.0.1`, broadcast `10.114.255.255`,
> mask `255.255.0.0`); there is no `10.0.0.x` anywhere in this branch.

## What is already done (this branch)

- `nxnative/dm/host/stun_client.h/.c` + `devtools/stun_test.c` (`104757ae`):
  RFC 5389 Binding Request to `stun.l.google.com` / `stun1.l.google.com:19302`,
  one socket for both queries, NAT classification (open / full_cone /
  symmetric / unknown), symmetric skips the punch attempt.
- `nxnative/dm/host/punch_client.h/.c` + `devtools/punch_test.c` (this
  branch): the hole-punch state machine, no sockets of its own. The caller
  owns the game UDP socket and passes a `punch_send_fn`; every datagram on
  that socket goes through `punch_on_packet()` first (1 = punch packet,
  consume it; 0 = game data). `punch_tick()` sends at 10 Hz, times out to
  `PUNCH_RELAY` after 5 s, and falls back after 10 s of direct-path silence.
  Punch packet: 18 bytes, magic `"NX2A-PUNCH"` + node id (BE u32) + token
  (BE u32). See the open question on the packet length below.

## The 9 change points

### `hle_ldn.c` (6 points)

| # | Where | Current code | Relay-mode branch | Needs from `lan_relay.h` |
|---|---|---|---|---|
| 1 | `dm_lan_addr()`, L25 | `getifaddrs()` walk, returns the Wi-Fi address | Early return: virtual IP + mask `255.255.0.0` | `dm_lan_relay_on()`, `dm_lan_relay_virtual_ip()`, `dm_lan_relay_virtual_mask()` (plan §3.1) |
| 2 | `ldn_init()`, L267 | Binds the UDP socket on 11452 (L271), starts `lan_worker` | After the UDP bind, call `dm_lan_relay_start()` (WSS connect + JOIN/CREATE); the relay pipe read end joins `lan_worker`'s poll set (L219-229) alongside `g_udp`/`g_tcp` | `dm_lan_relay_start()`, `dm_lan_relay_recv_pipe()` |
| 3 | `ldn_scan()`, L303 | Broadcasts `PK_SCAN` on `g_udp`, sleeps 1 s, filters `g_scan[]` | Instead of the broadcast, call `dm_lan_relay_scan()` and fill `g_scan[]` from its result; the filter loop (L314+) and the 1 s wait stay as they are | `dm_lan_relay_scan()` — A-line decided the `ldn_info` is synthesized locally from room members, not fetched from the relay (the live relay's `SCAN_RESP` carries only a room summary) |
| 4 | `ldn_create()`, L336 | Binds a TCP listener on 11452 (L338), node 0 | Skip the TCP listener (`g_tcp` stays -1; `lan_worker` already tolerates fd -1 in its poll set), call `dm_lan_relay_create()` with the fresh `ldn_info` | `dm_lan_relay_create()` |
| 5 | `ldn_connect()`, L366 | TCP-connects to node 0's IPv4:11452 (L369-374), sends `PK_CONNECT`, waits 3 s for `PK_SYNC` | Instead of TCP, call `dm_lan_relay_connect()` with this station's `ldn_node`; the 3 s wait loop (L389) stays — the sync arrives through the relay pipe and `on_host()` (L214) handles it unchanged | `dm_lan_relay_connect()` |
| 6 | `host_sync()`, L189 | Sends `PK_SYNC` by TCP to each connected station (`g_sta[]`) | Call `dm_lan_relay_sync()` with `g_info`; the node-slot bookkeeping above it (L190-192) stays | `dm_lan_relay_sync()` |

Notes: `nifm_ipcfg()` (L56) and `h_ldn_Ip` (L408) need no change — both go
through `dm_lan_addr()`, so point 1 covers them. `fake_mac()` (L183) already
derives `02:00:0a:72:00:01` from `10.114.0.1`; no change.

### `hle_socket.c` (3 points)

| # | Where | Current code | Relay-mode branch | Needs from `lan_relay.h` / `punch_client.h` |
|---|---|---|---|---|
| 1 | `lan_sendto_()`, L211 | `sendto(h, ...)` on the host socket | Before `sendto()`: if the destination is in `10.114.0.0/16`, route it through the relay client instead and return the byte count. Routing (direct P2P vs relay) is one call — `dm_lan_relay_send_udp()` decides by punch state — so this file never sees the punch machine directly | `dm_lan_relay_send_udp()` (encapsulates the frame; the frame format is A-line's, inside `lan_relay.c`) |
| 2 | `lan_recvfrom_()`, L205 | `recvfrom(h, ...)` on the host socket | Before `recvfrom()`: drain the relayed-packet queue for this socket (filled by `lan_worker` from the relay pipe, matched by destination port). Punch packets arriving on the real socket go through `punch_on_packet()` first — consumed there, never delivered to the game | Relay RX queue (filled from `dm_lan_relay_recv_pipe()`); `punch_on_packet()` |
| 3 | `lan_name_()`, L179 (+ `lan_bind_()`, L162) | `getsockname()` on the host fd | When relay mode is on and the socket is bound, synthesize the address from the virtual IP + the port recorded at bind time. Needs a `virtual_port[]` array parallel to `g_fd[]`, filled in `lan_bind_()` | `dm_lan_relay_on()`, `dm_lan_relay_virtual_ip()` |

Notes: `lan_sendto_()` with `a == NULL` (connected send, L212) takes the
connected path; virtual-IP routing only applies to the addressed path.
`sk_lo()` offline-loopback behaviour is untouched — all branches are gated
on relay mode, and relay mode implies `DM_LAN=1`.

## Wiring the punch machine (after `lan_relay.h` lands)

1. `lan_relay.c` owns one `struct punch_ctx` per session. On `PEER_ENDPOINT`
   (relay → client, plan §4.6): if STUN said symmetric (or `DM_LAN_P2P=0`),
   skip and stay on relay; else `punch_start()` with the peer endpoint.
2. The punch send callback is `sendto()` on the game UDP socket — the same
   socket `lan_sendto_()` uses, so the NAT mapping already exists.
3. `lan_worker` (or the relay thread, whichever owns the game socket's poll)
   calls `punch_tick()` regularly and feeds every datagram on that socket to
   `punch_on_packet()` before the game sees it.
4. On `PUNCH_DIRECT`, `dm_lan_relay_send_udp()` sends game packets as raw UDP
   to the peer (same 14-byte frame format as relayed traffic, plan §4.3 —
   see open question 2). Every direct game packet received calls
   `punch_note_direct()`. On `PUNCH_RELAY`, send `PUNCH_FAIL` to the relay
   (plan §4.6) and use relay forwarding; on `PUNCH_DIRECT`, send `PUNCH_OK`.

## Open questions (not blockers for the code above)

1. **Punch packet length.** Plan §4.6 says "a 16-byte payload `NX2A-PUNCH`
   + 4-byte node id + 4-byte random token", which does not add up
   (`"NX2A-PUNCH"` is 10 bytes; 10+4+4 = 18). This branch implements the
   18-byte layout and documents it in `punch_client.c`. Both ends run our
   code, so consistency is what matters; if the plan is amended, only the
   constant and the builder change.
2. **Data frame byte.** Plan §4.3 says the data frame is type `0x01`,
   proto `0x01`, 14-byte header. The live relay (verified 2026-12-13)
   uses protocol byte `0x11` and a 76-byte payload cap. A-line owns the
   frame format inside `dm_lan_relay_send_udp()`; the 9 points above do
   not depend on which byte it is.
3. **LDN control synthesis.** Decided (2026-12-13): `lan_relay.c`
   synthesizes `ldn_info` locally from room members; the relay is not
   changed. Points 3–6 above assume that.

## Verification (2026-12-13, this VM)

- `gcc -Wall -Wextra`: `lan_relay.c`, `stun_client.c`, `punch_client.c`,
  `hle_socket.c` compile with zero warnings. `hle_ldn.c` compiles to
  assembly with no new warnings (only the pre-existing misleading-
  indentation notes); the x86 assembler rejects its `HLE_FORCE_BIG` adrp
  sequence, which is expected -- that file only assembles for ARM (the
  base commit fails the same way). The `dm_lan_p2p_start` call is present
  in the emitted assembly.
- Unit tests: `punch_test` 20/20 pass, `stun_test` builds (live STUN
  cannot run here: the sandbox blocks all UDP `sendto`).
- End-to-end against the local test relay (`ws-echo/relay_test_server.js`
  on `wss://127.0.0.1:8446/nx2a-lan`, `lan_relay_test` host + guest):
  room created, guest joined, 16-byte frame `10.114.0.2:12345` ->
  `10.114.0.1:12345` delivered byte-for-byte, both processes exit 0.
  On both ends STUN fails fast (`no STUN response`) and the log says
  `hole punching unavailable (STUN failed); staying on the relay` -- the
  relay fallback works. The live punch (two real NATs, `PUNCH_OK`,
  direct frames) still needs two devices on two home Wi-Fis and cannot
  be verified on this VM.
