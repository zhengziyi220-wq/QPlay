/*
 * QPlay wired CarPlay user-space IPv6 stack core (lwIP, NO_SYS raw API).
 *
 * Platform independent and single-threaded: every qlwip_* function must be
 * called from the one stack thread that owns the instance (the JNI layer
 * provides that thread; the host test pumps it directly). Callbacks fire on
 * that same thread.
 *
 * The stack terminates TCP/UDP from the iPhone's USB NCM link and hands the
 * streams to the platform layer, which forwards them to the existing Java
 * AirPlay sockets on 127.0.0.1. Listen/UDP PCBs are created on demand by
 * peeking at inbound frames, because the Java side binds ephemeral ports
 * mid-session that cannot be registered in advance.
 *
 * lwIP is BSD 3-clause; see third_party/lwip/COPYING.
 */
#ifndef QPLAY_LWIP_CORE_H
#define QPLAY_LWIP_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct qlwip qlwip_t;

typedef struct {
    /* One complete Ethernet frame to send over the NCM link. */
    void (*on_output_frame)(void *user, const uint8_t *frame, size_t len);
    /* Inbound TCP connection to local dst_port. Return 1 to accept (the
     * platform layer connected its loopback forward), 0 to abort. */
    int (*on_tcp_accept)(void *user, int conn_id, uint16_t dst_port,
                         const uint8_t peer_addr[16], uint16_t peer_port);
    /* Inbound TCP payload. Return 1 when queued; 0 applies backpressure
     * (data is held and redelivered after qlwip_tcp_resume). */
    int (*on_tcp_data)(void *user, int conn_id, const uint8_t *data, size_t len);
    /* Peer sent FIN: inbound EOF. Outbound stays open until the platform
     * layer calls qlwip_tcp_close (TCP half-close). */
    void (*on_tcp_peer_fin)(void *user, int conn_id);
    /* Connection fully ended (error, or local close completed).
     * Fires exactly once per accepted connection. */
    void (*on_tcp_closed)(void *user, int conn_id);
    /* Outbound send queue depth changed; lets the platform layer unblock
     * its loopback reader when the queue drains. */
    void (*on_tcp_drained)(void *user, int conn_id, size_t queued_bytes);
    /* Inbound UDP datagram addressed to local_port. */
    void (*on_udp_data)(void *user, uint16_t local_port,
                        const uint8_t peer_addr[16], uint16_t peer_port,
                        const uint8_t *data, size_t len);
} qlwip_callbacks_t;

typedef struct {
    uint64_t frames_in;
    uint64_t frames_out;
    uint64_t frames_dropped;
    uint64_t tcp_accepts;
    uint64_t tcp_rejected;
    uint64_t udp_in;
    uint64_t udp_out;
    /* Inbound frames dropped because dst port is not an AirPlay port
     * (RTSP 7000 / the device ephemeral range); see peek_and_prepare. */
    uint64_t port_blocked;
    /* UDP PCB table full of recently-used entries; new port refused. */
    uint64_t udp_rejected;
} qlwip_stats_t;

/* link_local: our fe80::/64 address (16 bytes). mac: our Ethernet MAC. */
qlwip_t *qlwip_create(const qlwip_callbacks_t *callbacks, void *user,
                      const uint8_t link_local[16], const uint8_t mac[6]);
void qlwip_destroy(qlwip_t *stack);

/*
 * Ephemeral (bind(0)) port range used by the loopback-forward whitelist.
 * The AirPlay listeners bind(0), so the whitelist must cover whatever
 * range this device actually assigns -- assuming >=32768 breaks head
 * units configured with a lower ip_local_port_range (their listeners land
 * below 32768 and get blocked). Default before probing is the historical
 * 32768..65535. Known fixed services (ADB 5555, Web display 18080) stay
 * blocked even when they fall inside the probed range, as does anything
 * below 1024 (RTSP 7000 excepted for TCP).
 *
 * qlwip_probe_ephemeral_range reads /proc/sys/net/ipv4/ip_local_port_range
 * (Linux/Android); returns 1 and fills min/max on success, 0 when the
 * file is unreadable or malformed (caller keeps the default).
 * qlwip_set_ephemeral_range validates and clamps: min is raised to 1024,
 * an inverted/empty range is ignored.
 */
int qlwip_probe_ephemeral_range(uint16_t *min_port, uint16_t *max_port);
void qlwip_set_ephemeral_range(qlwip_t *stack, uint16_t min_port,
                               uint16_t max_port);

/* Feed one inbound Ethernet frame from the NCM link. */
void qlwip_input_frame(qlwip_t *stack, const uint8_t *frame, size_t len);

/* Queue payload towards the iPhone. Returns bytes accepted into the queue
 * (the queue is bounded; callers block/retry when it returns short). */
size_t qlwip_tcp_send(qlwip_t *stack, int conn_id, const uint8_t *data, size_t len);
/* Close after queued payload drains. */
void qlwip_tcp_close(qlwip_t *stack, int conn_id);
/* 1 while conn_id is a live connection slot. The JNI pending queue uses
 * this to drop parked payload for connections that already ended (their
 * on_tcp_closed already fired, so nothing else would free the slot). */
int qlwip_tcp_exists(qlwip_t *stack, int conn_id);
/* Redeliver held inbound data after on_tcp_data applied backpressure. */
void qlwip_tcp_resume(qlwip_t *stack, int conn_id);

/* Send one UDP datagram from local_port to the learned iPhone peer.
 * Returns 1 on success, 0 when no peer is known yet or lwIP refused. */
int qlwip_udp_send(qlwip_t *stack, uint16_t local_port, uint16_t peer_port,
                   const uint8_t *data, size_t len);

/* Drive lwIP timers (TCP retransmit, ND expiry). Call periodically. */
void qlwip_poll(qlwip_t *stack);

void qlwip_stats(const qlwip_t *stack, qlwip_stats_t *out);
/* Learned iPhone IPv6 address, or NULL before the first inbound frame. */
const uint8_t *qlwip_peer_addr(const qlwip_t *stack);

#ifdef __cplusplus
}
#endif

#endif /* QPLAY_LWIP_CORE_H */
