/*
 * QPlay wired CarPlay user-space IPv6 stack core. See qplay_lwip_core.h.
 * lwIP is BSD 3-clause; see third_party/lwip/COPYING.
 */
#include "qplay_lwip_core.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "lwip/init.h"
#include "lwip/netif.h"
#include "lwip/pbuf.h"
#include "lwip/ethip6.h"
#include "lwip/tcp.h"
#include "lwip/timeouts.h"
#include "lwip/udp.h"
#include "netif/ethernet.h"

#define MAX_TCP_CONNS   32
#define MAX_LISTENERS   24
#define MAX_UDP_PCBS    32
#define TCP_SEND_QUEUE_MAX (2 * 1024 * 1024)
/* Loopback-forward port whitelist (mirrors LwipCarPlayTransport): the
 * only fixed AirPlay listen port is RTSP 7000; event/screen/iAP/audio/
 * timing/keepAlive all bind(0) ephemeral ports announced in SETUP.
 * The ephemeral range is probed from the device (see
 * qlwip_probe_ephemeral_range) instead of assuming the Linux default
 * start 32768: head units with a lower ip_local_port_range assign
 * bind(0) ports below 32768, which the old assumption whitelist-blocked.
 * Anything else aimed at us (ADB 5555, the Web display port, ...) is
 * dropped before it can create a PCB or reach a loopback service via
 * the platform layer; 5555/18080 stay blocked even inside the range. */
#define RTSP_PORT          7000
#define EPHEMERAL_PORT_MIN 32768
#define EPHEMERAL_PORT_MAX 65535
#define ADB_PORT           5555
#define WEB_DISPLAY_PORT   18080
/* UDP PCBs idle longer than this may be evicted for a new port (matches
 * the Kotlin proxy idle timeout); recently-used ones are never evicted,
 * the new port is refused instead. */
#define UDP_IDLE_EVICT_MS  120000u

static int denylisted_port(uint16_t port) {
    return port == ADB_PORT || port == WEB_DISPLAY_PORT;
}
#define ETH_HDR_LEN     14
#define IP6_HDR_LEN     40

struct tcp_conn {
    int used;
    int id;
    qlwip_t *owner;
    struct tcp_pcb *pcb;
    uint16_t dst_port;
    /* Outbound queue (loopback -> iPhone), linear buffer with head offset. */
    uint8_t *send_buf;
    size_t send_len;   /* valid bytes starting at send_head */
    size_t send_head;
    size_t send_cap;
    /* Inbound bytes held while the platform layer applies backpressure.
     * A byte queue, not a pbuf chain: pbuf tot_len is u16 and would
     * overflow under a 240KB window, corrupting tcp_recved accounting. */
    struct held_node *held_head;
    struct held_node *held_tail;
    int peer_fin_notified;
    size_t last_drained_notified;
    int peer_fin;
    int closing;       /* local close requested, waiting for queue drain */
    int notified;      /* on_tcp_closed already fired */
};

struct held_node {
    uint8_t *data;
    size_t len;
    struct held_node *next;
};

struct udp_entry {
    int used;
    qlwip_t *owner;
    uint16_t port;
    struct udp_pcb *pcb;
    uint8_t peer_addr[16];
    int peer_known;
    uint64_t last_used;
    uint32_t last_used_ms;
    /* Flow establishment evidence for eviction: a sprayed one-shot port
     * has in_count small and out_count 0; a live audio/timing flow has
     * replies (out_count > 0) or sustained inbound traffic. */
    uint32_t in_count;
    uint32_t out_count;
};

struct listener_entry {
    int used;
    qlwip_t *owner;
    uint16_t port;
    struct tcp_pcb *pcb;
    uint64_t last_used;
};

struct qlwip {
    qlwip_callbacks_t cb;
    void *user;
    struct netif netif;
    uint8_t link_local[16];
    uint8_t mac[6];
    uint8_t peer_addr[16];
    int peer_known;
    int next_conn_id;
    uint64_t tick;
    struct tcp_conn conns[MAX_TCP_CONNS];
    struct listener_entry listeners[MAX_LISTENERS];
    struct udp_entry udp[MAX_UDP_PCBS];
    qlwip_stats_t stats;
    uint16_t ephemeral_min;
    uint16_t ephemeral_max;
};

static int forwardable_tcp_port(qlwip_t *s, uint16_t port) {
    if (denylisted_port(port)) return 0;
    return port == RTSP_PORT ||
           (port >= s->ephemeral_min && port <= s->ephemeral_max);
}
static int forwardable_udp_port(qlwip_t *s, uint16_t port) {
    if (denylisted_port(port)) return 0;
    return port >= s->ephemeral_min && port <= s->ephemeral_max;
}

static int lwip_initialized;

/* lwIP NO_SYS needs a millisecond clock. */
u32_t sys_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (u32_t)((uint64_t)ts.tv_sec * 1000u + (uint64_t)ts.tv_nsec / 1000000u);
}

/* ------------------------------------------------------------------ */
/* connection bookkeeping                                              */
/* ------------------------------------------------------------------ */

static struct tcp_conn *conn_by_id(qlwip_t *s, int id) {
    for (int i = 0; i < MAX_TCP_CONNS; i++) {
        if (s->conns[i].used && s->conns[i].id == id) return &s->conns[i];
    }
    return NULL;
}

static void conn_notify_closed(struct tcp_conn *c) {
    if (!c->notified) {
        c->notified = 1;
        c->owner->cb.on_tcp_closed(c->owner->user, c->id);
    }
}

static void conn_free(struct tcp_conn *c) {
    while (c->held_head != NULL) {
        struct held_node *node = c->held_head;
        c->held_head = node->next;
        free(node->data);
        free(node);
    }
    c->held_tail = NULL;
    free(c->send_buf);
    memset(c, 0, sizeof(*c));
}

/* Move queued outbound bytes into lwIP; finish a pending close once the
 * queue is empty. Frees the conn slot when the PCB is closed. */
static void conn_flush(struct tcp_conn *c) {
    qlwip_t *s = c->owner;
    if (c->pcb == NULL) return;
    while (c->send_len > 0) {
        u16_t room = tcp_sndbuf(c->pcb);
        if (room == 0) break;
        size_t chunk = c->send_len < room ? c->send_len : room;
        if (tcp_write(c->pcb, c->send_buf + c->send_head, (u16_t)chunk,
                      TCP_WRITE_FLAG_COPY) != ERR_OK) {
            break;
        }
        c->send_head += chunk;
        c->send_len -= chunk;
        if (c->send_len == 0) c->send_head = 0;
    }
    tcp_output(c->pcb);
    /* Notify only on threshold crossings: Kotlin pacing waits for the
     * queue to drop below 512KB, per-ACK callbacks are pure overhead. */
    if (c->send_len == 0 ||
        (c->send_len < 512 * 1024 && c->last_drained_notified >= 512 * 1024)) {
        s->cb.on_tcp_drained(s->user, c->id, c->send_len);
    }
    c->last_drained_notified = c->send_len;
    /* Peer FIN alone does not close the PCB (TCP half-close): the Java
     * side may still have a response to send. Only a local close with an
     * empty queue finishes the connection. */
    if (c->send_len == 0 && c->closing) {
        struct tcp_pcb *pcb = c->pcb;
        c->pcb = NULL;
        tcp_arg(pcb, NULL);
        tcp_recv(pcb, NULL);
        tcp_sent(pcb, NULL);
        tcp_err(pcb, NULL);
        if (tcp_close(pcb) != ERR_OK) {
            tcp_abort(pcb);
        }
        conn_notify_closed(c);
        conn_free(c);
    }
}

/* ------------------------------------------------------------------ */
/* TCP callbacks                                                       */
/* ------------------------------------------------------------------ */

/* Deliver held inbound bytes; stops at the first chunk the platform
 * layer refuses. Only delivered bytes are acked via tcp_recved (in
 * <=32KB slices, the API takes u16), so the receive window tightens
 * naturally under backpressure. */
static void deliver_held(struct tcp_conn *c) {
    qlwip_t *s = c->owner;
    while (c->held_head != NULL && c->pcb != NULL) {
        struct held_node *node = c->held_head;
        if (!s->cb.on_tcp_data(s->user, c->id, node->data, node->len)) {
            return;
        }
        c->held_head = node->next;
        if (c->held_head == NULL) c->held_tail = NULL;
        size_t remaining = node->len;
        while (remaining > 0) {
            u16_t slice = (u16_t)(remaining > 32768 ? 32768 : remaining);
            tcp_recved(c->pcb, slice);
            remaining -= slice;
        }
        free(node->data);
        free(node);
    }
}

static err_t on_tcp_recv(void *arg, struct tcp_pcb *pcb, struct pbuf *p, err_t err) {
    struct tcp_conn *c = (struct tcp_conn *)arg;
    (void)pcb;
    if (c == NULL || !c->used) {
        if (p != NULL) pbuf_free(p);
        return ERR_OK;
    }
    if (err != ERR_OK) {
        if (p != NULL) pbuf_free(p);
        return err;
    }
    if (p == NULL) {
        /* Peer FIN: inbound EOF only, outbound stays open (half-close). */
        c->peer_fin = 1;
        if (!c->peer_fin_notified) {
            c->peer_fin_notified = 1;
            c->owner->cb.on_tcp_peer_fin(c->owner->user, c->id);
        }
        return ERR_OK;
    }
    struct held_node *node = (struct held_node *)malloc(sizeof(struct held_node));
    uint8_t *copy = (uint8_t *)malloc(p->tot_len);
    if (node == NULL || copy == NULL) {
        free(node);
        free(copy);
        pbuf_free(p);
        /* Cannot hold the data and must not ack it: abort rather than
         * silently corrupt the stream. Only under total memory exhaustion. */
        struct tcp_pcb *dead = c->pcb;
        c->pcb = NULL;
        tcp_arg(dead, NULL);
        tcp_abort(dead);
        conn_notify_closed(c);
        conn_free(c);
        return ERR_ABRT;
    }
    node->len = pbuf_copy_partial(p, copy, p->tot_len, 0);
    node->data = copy;
    node->next = NULL;
    pbuf_free(p);
    if (c->held_tail != NULL) {
        c->held_tail->next = node;
    } else {
        c->held_head = node;
    }
    c->held_tail = node;
    deliver_held(c);
    return ERR_OK;
}

static err_t on_tcp_sent(void *arg, struct tcp_pcb *pcb, u16_t len) {
    struct tcp_conn *c = (struct tcp_conn *)arg;
    (void)pcb;
    (void)len;
    if (c != NULL && c->used) {
        conn_flush(c);
    }
    return ERR_OK;
}

static void on_tcp_err(void *arg, err_t err) {
    struct tcp_conn *c = (struct tcp_conn *)arg;
    (void)err;
    if (c == NULL || !c->used) return;
    /* lwIP has already freed the PCB. */
    c->pcb = NULL;
    conn_notify_closed(c);
    conn_free(c);
}

static err_t on_tcp_accept(void *arg, struct tcp_pcb *newpcb, err_t err) {
    struct listener_entry *listener = (struct listener_entry *)arg;
    qlwip_t *s = listener->owner;
    if (err != ERR_OK || newpcb == NULL) {
        return ERR_VAL;
    }
    struct tcp_conn *c = NULL;
    for (int i = 0; i < MAX_TCP_CONNS; i++) {
        if (!s->conns[i].used) {
            c = &s->conns[i];
            break;
        }
    }
    if (c == NULL) {
        tcp_abort(newpcb);
        s->stats.tcp_rejected++;
        return ERR_ABRT;
    }
    memset(c, 0, sizeof(*c));
    c->used = 1;
    c->owner = s;
    c->id = ++s->next_conn_id;
    c->pcb = newpcb;
    c->dst_port = listener->port;

    uint8_t peer[16];
    memcpy(peer, ip_2_ip6(&newpcb->remote_ip)->addr, 16);
    /* ip6 addr words are stored in network byte order in memory. */
    if (!s->cb.on_tcp_accept(s->user, c->id, listener->port, peer,
                             newpcb->remote_port)) {
        tcp_abort(newpcb);
        s->stats.tcp_rejected++;
        conn_free(c);
        return ERR_ABRT;
    }
    s->stats.tcp_accepts++;
    tcp_arg(newpcb, c);
    tcp_recv(newpcb, on_tcp_recv);
    tcp_sent(newpcb, on_tcp_sent);
    tcp_err(newpcb, on_tcp_err);
    tcp_nagle_disable(newpcb);
    return ERR_OK;
}

/* ------------------------------------------------------------------ */
/* UDP callbacks                                                       */
/* ------------------------------------------------------------------ */

static void on_udp_recv(void *arg, struct udp_pcb *pcb, struct pbuf *p,
                        const ip_addr_t *addr, u16_t port) {
    struct udp_entry *entry = (struct udp_entry *)arg;
    qlwip_t *s = entry->owner;
    (void)pcb;
    if (p == NULL) return;
    uint8_t peer[16];
    memcpy(peer, ip_2_ip6(addr)->addr, 16);
    memcpy(entry->peer_addr, peer, 16);
    entry->peer_known = 1;
    entry->in_count++;
    entry->last_used = ++s->tick;
    entry->last_used_ms = sys_now();
    /* Flatten (datagrams here are small: audio/NTP/keepalive). */
    uint8_t stack_buf[2048];
    uint8_t *buf = stack_buf;
    if (p->tot_len > sizeof(stack_buf)) {
        buf = (uint8_t *)malloc(p->tot_len);
        if (buf == NULL) {
            pbuf_free(p);
            return;
        }
    }
    size_t len = pbuf_copy_partial(p, buf, p->tot_len, 0);
    s->stats.udp_in++;
    s->cb.on_udp_data(s->user, entry->port, peer, port, buf, len);
    if (buf != stack_buf) free(buf);
    pbuf_free(p);
}

/* ------------------------------------------------------------------ */
/* on-demand PCBs                                                      */
/* ------------------------------------------------------------------ */

static void ensure_listener(qlwip_t *s, uint16_t port) {
    s->tick++;
    for (int i = 0; i < MAX_LISTENERS; i++) {
        if (s->listeners[i].used && s->listeners[i].port == port) {
            s->listeners[i].last_used = s->tick;
            return;
        }
    }
    int slot = -1;
    for (int i = 0; i < MAX_LISTENERS; i++) {
        if (!s->listeners[i].used) { slot = i; break; }
    }
    if (slot < 0) {
        /* Table full: evict the least recently used listener with no
         * active connection. Ephemeral ports rotate every session, so
         * without eviction the table exhausts within a few reconnects. */
        uint64_t oldest = UINT64_MAX;
        for (int i = 0; i < MAX_LISTENERS; i++) {
            int busy = 0;
            for (int j = 0; j < MAX_TCP_CONNS; j++) {
                if (s->conns[j].used && s->conns[j].dst_port == s->listeners[i].port) {
                    busy = 1;
                    break;
                }
            }
            if (!busy && s->listeners[i].last_used < oldest) {
                oldest = s->listeners[i].last_used;
                slot = i;
            }
        }
        if (slot < 0) return;
        tcp_close(s->listeners[slot].pcb);
        s->listeners[slot].used = 0;
    }
    struct tcp_pcb *pcb = tcp_new_ip_type(IPADDR_TYPE_V6);
    if (pcb == NULL) return;
    ip_addr_t local;
    IP_ADDR6(&local, 0, 0, 0, 0);
    memcpy(ip_2_ip6(&local)->addr, s->link_local, 16);
    ip6_addr_assign_zone(ip_2_ip6(&local), IP6_UNICAST, &s->netif);
    if (tcp_bind(pcb, &local, port) != ERR_OK) {
        tcp_close(pcb);
        return;
    }
    struct tcp_pcb *listen_pcb = tcp_listen_with_backlog(pcb, 8);
    if (listen_pcb == NULL) {
        tcp_close(pcb);
        return;
    }
    s->listeners[slot].used = 1;
    s->listeners[slot].owner = s;
    s->listeners[slot].port = port;
    s->listeners[slot].pcb = listen_pcb;
    s->listeners[slot].last_used = s->tick;
    tcp_arg(listen_pcb, &s->listeners[slot]);
    tcp_accept(listen_pcb, on_tcp_accept);
}

static struct udp_entry *ensure_udp(qlwip_t *s, uint16_t port) {
    s->tick++;
    for (int i = 0; i < MAX_UDP_PCBS; i++) {
        if (s->udp[i].used && s->udp[i].port == port) {
            s->udp[i].last_used = s->tick;
            s->udp[i].last_used_ms = sys_now();
            return &s->udp[i];
        }
    }
    int slot = -1;
    for (int i = 0; i < MAX_UDP_PCBS; i++) {
        if (!s->udp[i].used) { slot = i; break; }
    }
    if (slot < 0) {
        /* Table full. Eviction must not let port rotation/spray starve a
         * legitimate new flow, nor kill a live one:
         *  1. Prefer the oldest *unestablished* entry (no outbound reply
         *     ever, at most 2 inbound datagrams): sprayed one-shot ports
         *     and rotated-out session ports look like this, and eviction
         *     is safe -- inbound traffic to that port recreates its PCB
         *     in peek_and_prepare, outbound via qlwip_udp_send.
         *  2. Else evict the oldest long-idle entry (rotated ephemeral
         *     port from an earlier stream/session).
         *  3. Else (full of established, recently-used flows) refuse the
         *     new port and count it; evicting a live audio/timing flow
         *     would silently kill it. */
        uint32_t now = sys_now();
        uint64_t oldest = UINT64_MAX;
        for (int i = 0; i < MAX_UDP_PCBS; i++) {
            if (s->udp[i].out_count == 0 && s->udp[i].in_count <= 2 &&
                s->udp[i].last_used < oldest) {
                oldest = s->udp[i].last_used;
                slot = i;
            }
        }
        if (slot < 0) {
            oldest = UINT64_MAX;
            for (int i = 0; i < MAX_UDP_PCBS; i++) {
                if ((uint32_t)(now - s->udp[i].last_used_ms) > UDP_IDLE_EVICT_MS &&
                    s->udp[i].last_used < oldest) {
                    oldest = s->udp[i].last_used;
                    slot = i;
                }
            }
        }
        if (slot < 0) {
            s->stats.udp_rejected++;
            return NULL;
        }
        udp_remove(s->udp[slot].pcb);
        s->udp[slot].used = 0;
    }
    struct udp_pcb *pcb = udp_new_ip_type(IPADDR_TYPE_V6);
    if (pcb == NULL) return NULL;
    ip_addr_t local;
    IP_ADDR6(&local, 0, 0, 0, 0);
    memcpy(ip_2_ip6(&local)->addr, s->link_local, 16);
    ip6_addr_assign_zone(ip_2_ip6(&local), IP6_UNICAST, &s->netif);
    if (udp_bind(pcb, &local, port) != ERR_OK) {
        udp_remove(pcb);
        return NULL;
    }
    memset(&s->udp[slot], 0, sizeof(s->udp[slot]));
    s->udp[slot].used = 1;
    s->udp[slot].owner = s;
    s->udp[slot].port = port;
    s->udp[slot].pcb = pcb;
    s->udp[slot].last_used = s->tick;
    s->udp[slot].last_used_ms = sys_now();
    udp_recv(pcb, on_udp_recv, &s->udp[slot]);
    return &s->udp[slot];
}

/* ------------------------------------------------------------------ */
/* netif                                                               */
/* ------------------------------------------------------------------ */

static err_t link_output(struct netif *netif, struct pbuf *p) {
    qlwip_t *s = (qlwip_t *)netif->state;
    uint8_t stack_buf[2048];
    uint8_t *buf = stack_buf;
    if (p->tot_len > sizeof(stack_buf)) {
        buf = (uint8_t *)malloc(p->tot_len);
        if (buf == NULL) return ERR_MEM;
    }
    size_t len = pbuf_copy_partial(p, buf, p->tot_len, 0);
    s->stats.frames_out++;
    s->cb.on_output_frame(s->user, buf, len);
    if (buf != stack_buf) free(buf);
    return ERR_OK;
}

static err_t qlwip_netif_init(struct netif *netif) {
    qlwip_t *s = (qlwip_t *)netif->state;
    netif->name[0] = 'c';
    netif->name[1] = 'p';
    netif->mtu = 1500;
    netif->hwaddr_len = 6;
    memcpy(netif->hwaddr, s->mac, 6);
    netif->flags = NETIF_FLAG_BROADCAST | NETIF_FLAG_ETHARP |
                   NETIF_FLAG_ETHERNET | NETIF_FLAG_MLD6;
    netif->output_ip6 = ethip6_output;
    netif->linkoutput = link_output;
    return ERR_OK;
}

/* ------------------------------------------------------------------ */
/* public API                                                          */
/* ------------------------------------------------------------------ */

qlwip_t *qlwip_create(const qlwip_callbacks_t *callbacks, void *user,
                      const uint8_t link_local[16], const uint8_t mac[6]) {
    qlwip_t *s = (qlwip_t *)calloc(1, sizeof(qlwip_t));
    if (s == NULL) return NULL;
    s->cb = *callbacks;
    s->user = user;
    s->ephemeral_min = EPHEMERAL_PORT_MIN;
    s->ephemeral_max = EPHEMERAL_PORT_MAX;
    memcpy(s->link_local, link_local, 16);
    memcpy(s->mac, mac, 6);

    if (!lwip_initialized) {
        lwip_init();
        lwip_initialized = 1;
    }
    if (netif_add(&s->netif, s, qlwip_netif_init, ethernet_input) == NULL) {
        free(s);
        return NULL;
    }
    ip6_addr_t addr;
    memcpy(&addr.addr, link_local, 16);
    addr.zone = 0;
    netif_ip6_addr_set(&s->netif, 0, &addr);
    /* Skip DAD: the address is config-generated and the link has exactly
     * two stations. The TUN path let the kernel run DAD; noted in design. */
    netif_ip6_addr_set_state(&s->netif, 0, IP6_ADDR_PREFERRED);
    netif_set_default(&s->netif);
    netif_set_up(&s->netif);
    netif_set_link_up(&s->netif);
    return s;
}

int qlwip_probe_ephemeral_range(uint16_t *min_port, uint16_t *max_port) {
    FILE *f = fopen("/proc/sys/net/ipv4/ip_local_port_range", "r");
    if (f == NULL) return 0;
    unsigned int lo = 0, hi = 0;
    int matched = fscanf(f, "%u %u", &lo, &hi);
    fclose(f);
    if (matched != 2 || lo == 0 || hi > 65535 || lo > hi) return 0;
    if (min_port != NULL) *min_port = (uint16_t)lo;
    if (max_port != NULL) *max_port = (uint16_t)hi;
    return 1;
}

void qlwip_set_ephemeral_range(qlwip_t *s, uint16_t min_port,
                               uint16_t max_port) {
    if (s == NULL || min_port > max_port || max_port < 1024) return;
    /* Never whitelist privileged ports even if the device range starts
     * below 1024; bind(0) for an unprivileged app cannot land there. */
    s->ephemeral_min = min_port < 1024 ? 1024 : min_port;
    s->ephemeral_max = max_port;
}

void qlwip_destroy(qlwip_t *s) {
    if (s == NULL) return;
    for (int i = 0; i < MAX_TCP_CONNS; i++) {
        struct tcp_conn *c = &s->conns[i];
        if (!c->used) continue;
        if (c->pcb != NULL) {
            tcp_arg(c->pcb, NULL);
            tcp_recv(c->pcb, NULL);
            tcp_sent(c->pcb, NULL);
            tcp_err(c->pcb, NULL);
            tcp_abort(c->pcb);
            c->pcb = NULL;
        }
        conn_free(c);
    }
    for (int i = 0; i < MAX_LISTENERS; i++) {
        if (s->listeners[i].used) {
            tcp_close(s->listeners[i].pcb);
            s->listeners[i].used = 0;
        }
    }
    for (int i = 0; i < MAX_UDP_PCBS; i++) {
        if (s->udp[i].used) {
            udp_remove(s->udp[i].pcb);
            s->udp[i].used = 0;
        }
    }
    netif_set_link_down(&s->netif);
    netif_set_down(&s->netif);
    netif_remove(&s->netif);
    free(s);
}

/* Peek at an inbound frame: learn the peer, and create the listen/UDP PCB
 * for the destination port before lwIP sees the packet. Returns 0 when
 * the frame should be dropped without feeding lwIP. */
static int peek_and_prepare(qlwip_t *s, const uint8_t *frame, size_t len) {
    if (len < ETH_HDR_LEN + IP6_HDR_LEN) return 0;
    uint16_t ethertype = (uint16_t)((frame[12] << 8) | frame[13]);
    if (ethertype != 0x86dd) return 0;
    const uint8_t *ip6 = frame + ETH_HDR_LEN;
    if ((ip6[0] & 0xf0) != 0x60) return 0;
    const uint8_t *src = ip6 + 8;
    const uint8_t *dst = ip6 + 24;
    int dst_is_us = memcmp(dst, s->link_local, 16) == 0;
    int dst_is_multicast = dst[0] == 0xff;
    if (!dst_is_us && !dst_is_multicast) return 0;
    if (memcmp(src, s->link_local, 16) != 0 && src[0] != 0xff) {
        memcpy(s->peer_addr, src, 16);
        s->peer_known = 1;
    }
    if (!dst_is_us) return 1; /* multicast: NDP/MLD, lwIP decides */

    /* Walk the extension-header chain to find TCP/UDP. */
    uint8_t next = ip6[6];
    size_t off = ETH_HDR_LEN + IP6_HDR_LEN;
    int found_upper = 0;
    for (int hops = 0; hops < 8; hops++) {
        if (next == 6 || next == 17) { found_upper = 1; break; }
        if (next == 0 || next == 43 || next == 60) { /* hop/routing/dest opts */
            if (off + 2 > len) return 1;
            size_t ext_len = ((size_t)frame[off + 1] + 1) * 8;
            next = frame[off];
            off += ext_len;
            if (off > len) return 1;
            continue;
        }
        return 1; /* ICMPv6, fragments, anything else: lwIP handles it */
    }
    if (!found_upper || off + 4 > len) return 1;
    uint16_t dst_port = (uint16_t)((frame[off + 2] << 8) | frame[off + 3]);
    if (dst_port == 0) return 1;
    if (next == 17) {
        if (!forwardable_udp_port(s, dst_port)) {
            s->stats.port_blocked++;
            return 0;
        }
        ensure_udp(s, dst_port);
    } else if (next == 6) {
        if (!forwardable_tcp_port(s, dst_port)) {
            s->stats.port_blocked++;
            return 0;
        }
        if (off + 14 > len) return 1;
        uint8_t flags = frame[off + 13];
        if ((flags & 0x02) && !(flags & 0x10)) { /* SYN without ACK */
            ensure_listener(s, dst_port);
        }
    }
    return 1;
}

void qlwip_input_frame(qlwip_t *s, const uint8_t *frame, size_t len) {
    if (s == NULL || frame == NULL || len == 0) return;
    s->stats.frames_in++;
    if (!peek_and_prepare(s, frame, len)) {
        s->stats.frames_dropped++;
        return;
    }
    struct pbuf *p = pbuf_alloc(PBUF_RAW, (u16_t)len, PBUF_POOL);
    if (p == NULL) {
        s->stats.frames_dropped++;
        return;
    }
    if (pbuf_take(p, frame, (u16_t)len) != ERR_OK) {
        pbuf_free(p);
        s->stats.frames_dropped++;
        return;
    }
    if (s->netif.input(p, &s->netif) != ERR_OK) {
        pbuf_free(p);
        s->stats.frames_dropped++;
    }
}

size_t qlwip_tcp_send(qlwip_t *s, int conn_id, const uint8_t *data, size_t len) {
    struct tcp_conn *c = conn_by_id(s, conn_id);
    if (c == NULL || c->pcb == NULL) return 0;
    size_t room = TCP_SEND_QUEUE_MAX - c->send_len;
    size_t accept = len < room ? len : room;
    if (accept == 0) return 0;
    /* Compact / grow the queue buffer. */
    if (c->send_head > 0 && c->send_head + c->send_len + accept > c->send_cap) {
        memmove(c->send_buf, c->send_buf + c->send_head, c->send_len);
        c->send_head = 0;
    }
    if (c->send_head + c->send_len + accept > c->send_cap) {
        size_t new_cap = c->send_cap ? c->send_cap : 65536;
        while (new_cap < c->send_head + c->send_len + accept) new_cap *= 2;
        uint8_t *grown = (uint8_t *)realloc(c->send_buf, new_cap);
        if (grown == NULL) return 0;
        c->send_buf = grown;
        c->send_cap = new_cap;
    }
    memcpy(c->send_buf + c->send_head + c->send_len, data, accept);
    c->send_len += accept;
    conn_flush(c);
    return accept;
}

void qlwip_tcp_close(qlwip_t *s, int conn_id) {
    struct tcp_conn *c = conn_by_id(s, conn_id);
    if (c == NULL) return;
    c->closing = 1;
    conn_flush(c);
}

int qlwip_tcp_exists(qlwip_t *s, int conn_id) {
    return conn_by_id(s, conn_id) != NULL;
}

void qlwip_tcp_resume(qlwip_t *s, int conn_id) {
    struct tcp_conn *c = conn_by_id(s, conn_id);
    if (c == NULL) return;
    deliver_held(c);
}

int qlwip_udp_send(qlwip_t *s, uint16_t local_port, uint16_t peer_port,
                   const uint8_t *data, size_t len) {
    if (!s->peer_known) return 0;
    struct udp_entry *entry = ensure_udp(s, local_port);
    if (entry == NULL) return 0;
    struct pbuf *p = pbuf_alloc(PBUF_TRANSPORT, (u16_t)len, PBUF_POOL);
    if (p == NULL) return 0;
    if (pbuf_take(p, data, (u16_t)len) != ERR_OK) {
        pbuf_free(p);
        return 0;
    }
    ip_addr_t peer;
    IP_ADDR6(&peer, 0, 0, 0, 0);
    memcpy(ip_2_ip6(&peer)->addr,
           entry->peer_known ? entry->peer_addr : s->peer_addr, 16);
    ip6_addr_assign_zone(ip_2_ip6(&peer), IP6_UNICAST, &s->netif);
    err_t err = udp_sendto(entry->pcb, p, &peer, peer_port);
    pbuf_free(p);
    if (err != ERR_OK) return 0;
    entry->out_count++;
    entry->last_used = ++s->tick;
    entry->last_used_ms = sys_now();
    s->stats.udp_out++;
    return 1;
}

void qlwip_poll(qlwip_t *s) {
    if (s == NULL) return;
    sys_check_timeouts();
    /* Retry flushes that stalled on ERR_MEM (heap/segment exhaustion
     * has no ACK-driven retry event) and closes waiting on drain. */
    for (int i = 0; i < MAX_TCP_CONNS; i++) {
        struct tcp_conn *c = &s->conns[i];
        if (c->used && c->pcb != NULL && (c->send_len > 0 || c->closing)) {
            conn_flush(c);
        }
    }
}

void qlwip_stats(const qlwip_t *s, qlwip_stats_t *out) {
    *out = s->stats;
}

const uint8_t *qlwip_peer_addr(const qlwip_t *s) {
    return s->peer_known ? s->peer_addr : NULL;
}
