/*
 * Host loopback test for qplay_lwip_core: hand-crafted Ethernet frames
 * simulate the iPhone side of the USB NCM link (NDP, TCP, UDP) and assert
 * the stack callbacks plus the frames it emits back.
 *
 * Build & run: make -C host_test run   (see Makefile)
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../qplay_lwip_core.h"
#include "../qplay_pending.h"

static const uint8_t OUR_MAC[6] = {0x02, 0x00, 0x00, 0x00, 0x00, 0x01};
static const uint8_t PEER_MAC[6] = {0x02, 0x00, 0x00, 0x00, 0x00, 0x02};
static uint8_t OUR_ADDR[16];
static uint8_t PEER_ADDR[16];

static int failures;
#define CHECK(cond, msg) do { \
    if (!(cond)) { printf("FAIL: %s (%s:%d)\n", msg, __FILE__, __LINE__); failures++; } \
    else { printf("ok: %s\n", msg); } \
  } while (0)

/* ---- captured stack output ---- */
#define MAX_OUT_FRAMES 64
static uint8_t out_frames[MAX_OUT_FRAMES][2048];
static size_t out_lens[MAX_OUT_FRAMES];
static int out_count;

static int accepted_conn = -1;
static uint16_t accepted_dst_port;
static char tcp_rx[4096];
static size_t tcp_rx_len;
static int tcp_closed_count;
static int tcp_peer_fin_count;

static char udp_rx[2048];
static size_t udp_rx_len;
static uint16_t udp_rx_local_port;
static uint16_t udp_rx_peer_port;

static void cb_output(void *user, const uint8_t *frame, size_t len) {
    (void)user;
    if (out_count < MAX_OUT_FRAMES && len <= sizeof(out_frames[0])) {
        memcpy(out_frames[out_count], frame, len);
        out_lens[out_count] = len;
        out_count++;
    }
}
static int cb_accept(void *user, int conn_id, uint16_t dst_port,
                     const uint8_t peer[16], uint16_t peer_port) {
    (void)user; (void)peer; (void)peer_port;
    accepted_conn = conn_id;
    accepted_dst_port = dst_port;
    return 1;
}
static int cb_tcp_data(void *user, int conn_id, const uint8_t *data, size_t len) {
    (void)user; (void)conn_id;
    memcpy(tcp_rx + tcp_rx_len, data, len);
    tcp_rx_len += len;
    return 1;
}
static void cb_tcp_peer_fin(void *user, int conn_id) {
    (void)user; (void)conn_id;
    tcp_peer_fin_count++;
}
static void cb_tcp_closed(void *user, int conn_id) {
    (void)user; (void)conn_id;
    tcp_closed_count++;
}
static void cb_drained(void *user, int conn_id, size_t queued) {
    (void)user; (void)conn_id; (void)queued;
}
static void cb_udp(void *user, uint16_t local_port, const uint8_t peer[16],
                   uint16_t peer_port, const uint8_t *data, size_t len) {
    (void)user; (void)peer;
    udp_rx_local_port = local_port;
    udp_rx_peer_port = peer_port;
    memcpy(udp_rx, data, len);
    udp_rx_len = len;
}

/* ---- frame crafting ---- */
static uint16_t checksum(const uint8_t *data, size_t len, uint32_t init) {
    uint32_t sum = init;
    while (len > 1) {
        sum += (uint32_t)((data[0] << 8) | data[1]);
        data += 2;
        len -= 2;
    }
    if (len) sum += (uint32_t)(data[0] << 8);
    while (sum >> 16) sum = (sum & 0xffff) + (sum >> 16);
    return (uint16_t)~sum;
}

static uint32_t pseudo_init(const uint8_t src[16], const uint8_t dst[16],
                            uint32_t upper_len, uint8_t next) {
    uint32_t sum = 0;
    const uint8_t *parts[2] = {src, dst};
    for (int p = 0; p < 2; p++) {
        for (int i = 0; i < 16; i += 2) sum += (uint32_t)((parts[p][i] << 8) | parts[p][i + 1]);
    }
    sum += (upper_len >> 16) + (upper_len & 0xffff) + next;
    return sum;
}

/* Build eth+ipv6 frame; payload already includes its own header.
 * checksum_offset >= 0: fill that 2-byte field inside payload. */
static size_t build_frame(uint8_t *out, const uint8_t dst_mac[6],
                          const uint8_t src[16], const uint8_t dst[16],
                          uint8_t next, const uint8_t *payload, size_t payload_len,
                          int checksum_offset) {
    memcpy(out, dst_mac, 6);
    memcpy(out + 6, PEER_MAC, 6);
    out[12] = 0x86; out[13] = 0xdd;
    uint8_t *ip6 = out + 14;
    memset(ip6, 0, 40);
    ip6[0] = 0x60;
    ip6[4] = (uint8_t)(payload_len >> 8);
    ip6[5] = (uint8_t)payload_len;
    ip6[6] = next;
    ip6[7] = 255;
    memcpy(ip6 + 8, src, 16);
    memcpy(ip6 + 24, dst, 16);
    memcpy(ip6 + 40, payload, payload_len);
    if (checksum_offset >= 0) {
        uint8_t *field = ip6 + 40 + checksum_offset;
        field[0] = field[1] = 0;
        uint16_t c = checksum(ip6 + 40, payload_len,
                              pseudo_init(src, dst, (uint32_t)payload_len, next));
        if (c == 0 && next == 17) c = 0xffff;
        field[0] = (uint8_t)(c >> 8);
        field[1] = (uint8_t)c;
    }
    return 14 + 40 + payload_len;
}

static void put16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v; }
static void put32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}
static uint16_t get16(const uint8_t *p) { return (uint16_t)((p[0] << 8) | p[1]); }
static uint32_t get32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}

/* Find an output frame whose IPv6 next-header is `next` and (for TCP/UDP)
 * whose source port matches; returns index or -1, searching from `from`. */
static int find_out(int from, uint8_t next, uint16_t src_port) {
    for (int i = from; i < out_count; i++) {
        const uint8_t *f = out_frames[i];
        if (out_lens[i] < 54 || f[12] != 0x86 || f[13] != 0xdd) continue;
        if (f[14 + 6] != next) continue;
        if ((next == 6 || next == 17) && get16(f + 54) != src_port) continue;
        return i;
    }
    return -1;
}


/* ---- qpending: ordering + close deferral with a bounded fake core ---- */
struct fake_core {
    char sink[256];
    size_t sink_len;
    size_t room; /* bytes the fake core accepts before refusing */
    int close_calls;
    int alive;
};
static size_t fake_send(void *user, int conn_id, const uint8_t *data,
                        size_t len) {
    struct fake_core *fc = (struct fake_core *)user;
    (void)conn_id;
    size_t accept = len < fc->room ? len : fc->room;
    memcpy(fc->sink + fc->sink_len, data, accept);
    fc->sink_len += accept;
    fc->room -= accept;
    return accept;
}
static int fake_exists(void *user, int conn_id) {
    struct fake_core *fc = (struct fake_core *)user;
    (void)conn_id;
    return fc->alive;
}
static void fake_close(void *user, int conn_id) {
    struct fake_core *fc = (struct fake_core *)user;
    (void)conn_id;
    fc->close_calls++;
    fc->alive = 0;
}
static void test_pending(void) {
    struct qpending table[QPENDING_MAX_CONNS];
    memset(table, 0, sizeof(table));
    struct fake_core fc;
    memset(&fc, 0, sizeof(fc));
    fc.alive = 1;
    fc.room = 4; /* core queue nearly full */
    /* "abcdefgh" partially accepted, tail "efgh" parked. */
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  7, (const uint8_t *)"abcdefgh", 8);
    CHECK(fc.sink_len == 4 && memcmp(fc.sink, "abcd", 4) == 0,
          "pending: partial accept parks tail");
    /* Room frees up, newer bytes arrive: they must not overtake "efgh". */
    fc.room = 100;
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  7, (const uint8_t *)"XYZ", 3);
    CHECK(fc.sink_len == 11 && memcmp(fc.sink, "abcdefghXYZ", 11) == 0,
          "pending: newer bytes never overtake parked tail");
    /* Close with parked tail: deferred until the tail flushes. */
    fc.room = 0;
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  7, (const uint8_t *)"tail", 4);
    qpending_close(table, &fc, fake_send, fake_close, 7);
    CHECK(fc.close_calls == 0, "pending: close deferred while tail parked");
    fc.room = 2;
    qpending_flush_all(table, &fc, fake_exists, fake_send, fake_close);
    CHECK(fc.close_calls == 0 && fc.sink_len == 13,
          "pending: partial flush does not close early");
    fc.room = 100;
    qpending_flush_all(table, &fc, fake_exists, fake_send, fake_close);
    CHECK(fc.sink_len == 15 && memcmp(fc.sink + 11, "tail", 4) == 0 &&
          fc.close_calls == 1,
          "pending: close issued only after tail flushed (no truncation)");
    /* Close with nothing parked: immediate. */
    fc.alive = 1;
    qpending_close(table, &fc, fake_send, fake_close, 7);
    CHECK(fc.close_calls == 2, "pending: idle close is immediate");
    /* Send after death is dropped, never parked. */
    fc.alive = 0;
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  7, (const uint8_t *)"ghost", 5);
    CHECK(qpending_find(table, 7) == NULL,
          "pending: send to dead conn not parked");
}

/* Regression: append after a partial flush (off > 0). The append must
 * compact the parked tail before resizing; resizing to parked+len first
 * can shrink the block below slot->len, putting the tail past the new
 * end (heap over-read in the compaction memmove, tail bytes lost).
 * Park 20B, flush 15B (off=15, parked=5), append 3B: the old order
 * realloc'd 20B -> 8B and then read bytes 15..19 of an 8B block. */
static void test_pending_partial_flush_append(void) {
    struct qpending table[QPENDING_MAX_CONNS];
    memset(table, 0, sizeof(table));
    struct fake_core fc;
    memset(&fc, 0, sizeof(fc));
    fc.alive = 1;
    fc.room = 0; /* core queue full: all 20 bytes park */
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  9, (const uint8_t *)"0123456789ABCDEFGHIJ", 20);
    CHECK(fc.sink_len == 0 && qpending_find(table, 9) != NULL,
          "pending-append: 20B parked while core full");
    /* Room for 15 of the 20: partial flush leaves off=15, parked=5. */
    fc.room = 15;
    qpending_flush_all(table, &fc, fake_exists, fake_send, fake_close);
    struct qpending *slot = qpending_find(table, 9);
    CHECK(fc.sink_len == 15 && slot != NULL &&
          slot->off == 15 && slot->len == 20,
          "pending-append: partial flush leaves off=15 parked=5");
    /* Newer 3B append behind the parked tail (core full again, so the
     * pre-append flush inside qpending_send makes no progress). */
    fc.room = 0;
    qpending_send(table, &fc, fake_exists, fake_send, fake_close,
                  9, (const uint8_t *)"xyz", 3);
    slot = qpending_find(table, 9);
    CHECK(slot != NULL && slot->off == 0 && slot->len == 8 &&
          memcmp(slot->data, "FGHIJxyz", 8) == 0,
          "pending-append: tail compacted intact, append behind it");
    /* Drain: stream must be exactly the original 20B plus the 3B. */
    fc.room = 100;
    qpending_flush_all(table, &fc, fake_exists, fake_send, fake_close);
    CHECK(fc.sink_len == 23 &&
          memcmp(fc.sink, "0123456789ABCDEFGHIJxyz", 23) == 0 &&
          qpending_find(table, 9) == NULL,
          "pending-append: full stream flushed in order, slot freed");
}

int main(void) {
    test_pending();
    test_pending_partial_flush_append();
    memset(OUR_ADDR, 0, 16);
    OUR_ADDR[0] = 0xfe; OUR_ADDR[1] = 0x80; OUR_ADDR[15] = 1;
    memcpy(PEER_ADDR, OUR_ADDR, 16);
    PEER_ADDR[15] = 2;

    qlwip_callbacks_t cb = {
        .on_output_frame = cb_output,
        .on_tcp_accept = cb_accept,
        .on_tcp_data = cb_tcp_data,
        .on_tcp_peer_fin = cb_tcp_peer_fin,
        .on_tcp_closed = cb_tcp_closed,
        .on_tcp_drained = cb_drained,
        .on_udp_data = cb_udp,
    };
    qlwip_t *stack = qlwip_create(&cb, NULL, OUR_ADDR, OUR_MAC);
    CHECK(stack != NULL, "stack created");
    if (stack == NULL) return 1;
    qlwip_poll(stack);
    out_count = 0; /* drop any MLD report from netif up */

    uint8_t frame[2048];

    /* --- NDP: neighbor solicitation for fe80::1 --- */
    {
        uint8_t ns[32];
        memset(ns, 0, sizeof(ns));
        ns[0] = 135; /* NS */
        memcpy(ns + 8, OUR_ADDR, 16);       /* target */
        ns[24] = 1; ns[25] = 1;             /* SLLA option, len 1 */
        memcpy(ns + 26, PEER_MAC, 6);
        uint8_t solicited[16] = {0xff, 0x02, 0, 0, 0, 0, 0, 0,
                                 0, 0, 0, 0x01, 0xff, 0, 0, 0x01};
        uint8_t mcast_mac[6] = {0x33, 0x33, 0xff, 0x00, 0x00, 0x01};
        size_t len = build_frame(frame, mcast_mac, PEER_ADDR, solicited, 58,
                                 ns, sizeof(ns), 2);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        int na = -1;
        for (int i = 0; i < out_count; i++) {
            const uint8_t *f = out_frames[i];
            if (out_lens[i] > 54 && f[14 + 6] == 58 && f[54] == 136) na = i;
        }
        CHECK(na >= 0, "NDP: NA emitted in reply to NS");
        if (na >= 0) {
            CHECK(memcmp(out_frames[na], PEER_MAC, 6) == 0,
                  "NDP: NA addressed to peer MAC");
        }
        CHECK(qlwip_peer_addr(stack) != NULL &&
              memcmp(qlwip_peer_addr(stack), PEER_ADDR, 16) == 0,
              "peer address learned");
    }

    /* --- TCP: SYN -> SYN-ACK -> ACK -> data both ways -> FIN --- */
    uint32_t peer_seq = 1000;
    uint32_t our_seq = 0;
    {
        uint8_t syn[24];
        memset(syn, 0, sizeof(syn));
        put16(syn, 50000);
        put16(syn + 2, 7000);
        put32(syn + 4, peer_seq);
        syn[12] = 6 << 4;        /* data offset 24 bytes */
        syn[13] = 0x02;          /* SYN */
        put16(syn + 14, 65535);
        syn[20] = 2; syn[21] = 4; put16(syn + 22, 1440); /* MSS */
        int before = out_count;
        size_t len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                                 syn, sizeof(syn), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        int synack = find_out(before, 6, 7000);
        CHECK(synack >= 0, "TCP: SYN-ACK emitted");
        if (synack >= 0) {
            const uint8_t *tcp = out_frames[synack] + 54;
            CHECK((tcp[13] & 0x12) == 0x12, "TCP: SYN+ACK flags");
            CHECK(get32(tcp + 8) == peer_seq + 1, "TCP: ack = peer seq + 1");
            our_seq = get32(tcp + 4);
        }
        peer_seq += 1;

        uint8_t ack[20];
        memset(ack, 0, sizeof(ack));
        put16(ack, 50000);
        put16(ack + 2, 7000);
        put32(ack + 4, peer_seq);
        put32(ack + 8, our_seq + 1);
        ack[12] = 5 << 4;
        ack[13] = 0x10; /* ACK */
        put16(ack + 14, 65535);
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                          ack, sizeof(ack), 16);
        qlwip_input_frame(stack, frame, len);
        our_seq += 1;
        CHECK(accepted_conn > 0 && accepted_dst_port == 7000,
              "TCP: accept callback with dst port 7000");

        const char *hello = "hello-carplay";
        uint8_t data[20 + 32];
        memset(data, 0, 20);
        put16(data, 50000);
        put16(data + 2, 7000);
        put32(data + 4, peer_seq);
        put32(data + 8, our_seq);
        data[12] = 5 << 4;
        data[13] = 0x18; /* PSH+ACK */
        put16(data + 14, 65535);
        memcpy(data + 20, hello, strlen(hello));
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                          data, 20 + strlen(hello), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(tcp_rx_len == strlen(hello) &&
              memcmp(tcp_rx, hello, strlen(hello)) == 0,
              "TCP: inbound payload delivered to callback");
        peer_seq += (uint32_t)strlen(hello);

        const char *world = "world";
        int before2 = out_count;
        size_t queued = qlwip_tcp_send(stack, accepted_conn,
                                       (const uint8_t *)world, strlen(world));
        CHECK(queued == strlen(world), "TCP: outbound queued");
        qlwip_poll(stack);
        int seg = -1;
        for (int i = before2; i < out_count; i++) {
            const uint8_t *f = out_frames[i];
            if (out_lens[i] > 74 && f[14 + 6] == 6 && get16(f + 54) == 7000 &&
                memcmp(f + 74, world, strlen(world)) == 0) {
                seg = i;
            }
        }
        CHECK(seg >= 0, "TCP: outbound payload emitted as segment");
        if (seg >= 0) {
            CHECK(get32(out_frames[seg] + 54 + 4) == our_seq,
                  "TCP: outbound seq correct");
            our_seq += (uint32_t)strlen(world);
        }

        /* Peer FIN */
        uint8_t fin[20];
        memset(fin, 0, sizeof(fin));
        put16(fin, 50000);
        put16(fin + 2, 7000);
        put32(fin + 4, peer_seq);
        put32(fin + 8, our_seq);
        fin[12] = 5 << 4;
        fin[13] = 0x11; /* FIN+ACK */
        put16(fin + 14, 65535);
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                          fin, sizeof(fin), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(tcp_peer_fin_count == 1, "TCP: peer FIN callback (half-close)");
        CHECK(tcp_closed_count == 0, "TCP: not fully closed on peer FIN");
        CHECK(qlwip_tcp_exists(stack, accepted_conn) == 1,
              "TCP: exists while live");
        qlwip_tcp_close(stack, accepted_conn);
        qlwip_poll(stack);
        CHECK(tcp_closed_count == 1, "TCP: closed after local close");
        CHECK(qlwip_tcp_exists(stack, accepted_conn) == 0,
              "TCP: not exists after close (pending-slot cleanup signal)");
        CHECK(qlwip_tcp_exists(stack, 9999) == 0, "TCP: unknown id not exists");
    }

    /* --- UDP: inbound datagram + outbound reply --- */
    {
        const char *ping = "ping";
        uint8_t udp[8 + 16];
        put16(udp, 50001);
        put16(udp + 2, 40000);
        put16(udp + 4, (uint16_t)(8 + strlen(ping)));
        put16(udp + 6, 0);
        memcpy(udp + 8, ping, strlen(ping));
        size_t len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                                 udp, 8 + strlen(ping), 6);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(udp_rx_len == strlen(ping) && memcmp(udp_rx, ping, strlen(ping)) == 0 &&
              udp_rx_local_port == 40000 && udp_rx_peer_port == 50001,
              "UDP: inbound datagram delivered with ports");

        int before = out_count;
        const char *pong = "pong";
        int sent = qlwip_udp_send(stack, 40000, 50001,
                                  (const uint8_t *)pong, strlen(pong));
        CHECK(sent == 1, "UDP: outbound accepted");
        qlwip_poll(stack);
        int seg = find_out(before, 17, 40000);
        CHECK(seg >= 0, "UDP: outbound datagram emitted");
        if (seg >= 0) {
            const uint8_t *f = out_frames[seg];
            CHECK(get16(f + 54 + 2) == 50001, "UDP: outbound dst port");
            CHECK(memcmp(f + 62, pong, strlen(pong)) == 0, "UDP: outbound payload");
            CHECK(memcmp(f, PEER_MAC, 6) == 0, "UDP: outbound to peer MAC (ND resolved)");
        }
    }

    /* --- Port whitelist: non-AirPlay dst ports dropped, no PCB/accept --- */
    {
        qlwip_stats_t before_stats;
        qlwip_stats(stack, &before_stats);
        int accepts_before = accepted_conn;
        /* SYN to ADB 5555 */
        uint8_t syn[24];
        memset(syn, 0, sizeof(syn));
        put16(syn, 50000);
        put16(syn + 2, 5555);
        put32(syn + 4, 2000);
        syn[12] = 6 << 4;
        syn[13] = 0x02;
        put16(syn + 14, 65535);
        syn[20] = 2; syn[21] = 4; put16(syn + 22, 1440);
        int before = out_count;
        size_t len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                                 syn, sizeof(syn), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(find_out(before, 6, 5555) < 0, "whitelist: no SYN-ACK for 5555");
        CHECK(accepted_conn == accepts_before, "whitelist: no accept for 5555");

        /* UDP to 5555 */
        udp_rx_len = 0;
        uint8_t udp[8 + 4];
        put16(udp, 50001);
        put16(udp + 2, 5555);
        put16(udp + 4, 12);
        put16(udp + 6, 0);
        memcpy(udp + 8, "evil", 4);
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                          udp, sizeof(udp), 6);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(udp_rx_len == 0, "whitelist: UDP to 5555 not delivered");

        /* SYN to an ephemeral port (event/screen/iAP style) still works */
        put16(syn + 2, 40001);
        before = out_count;
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                          syn, sizeof(syn), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(find_out(before, 6, 40001) >= 0,
              "whitelist: SYN-ACK for ephemeral 40001");

        qlwip_stats_t after_stats;
        qlwip_stats(stack, &after_stats);
        CHECK(after_stats.port_blocked == before_stats.port_blocked + 2,
              "whitelist: blocked frames counted");
    }

    /* --- UDP PCB cap: full of recent entries -> new port refused --- */
    {
        /* One entry exists (40000). Fill the remaining 31 slots. */
        int fill_ok = 1;
        for (int i = 0; i < 31; i++) {
            if (!qlwip_udp_send(stack, (uint16_t)(41000 + i), 50001,
                                (const uint8_t *)"x", 1)) {
                fill_ok = 0;
            }
        }
        CHECK(fill_ok, "UDP cap: filling 32 PCBs accepted");
        CHECK(qlwip_udp_send(stack, 42000, 50001,
                             (const uint8_t *)"x", 1) == 0,
              "UDP cap: 33rd recent port refused, live ones not evicted");
        CHECK(qlwip_udp_send(stack, 40000, 50001,
                             (const uint8_t *)"x", 1) == 1,
              "UDP cap: existing port still sends");
        qlwip_stats_t cap_stats;
        qlwip_stats(stack, &cap_stats);
        CHECK(cap_stats.udp_rejected >= 1, "UDP cap: refusal counted");
    }

    /* --- Ephemeral range: probed low range, 5555/18080 still blocked --- */
    {
        uint16_t lo = 0, hi = 0;
        int probed = qlwip_probe_ephemeral_range(&lo, &hi);
        printf("info: probe ephemeral range ok=%d %u-%u\n", probed, lo, hi);
        /* Simulate a head unit whose bind(0) range starts at 1024. */
        qlwip_set_ephemeral_range(stack, 1024, 65535);
        uint8_t syn[24];
        memset(syn, 0, sizeof(syn));
        put16(syn, 50000);
        put32(syn + 4, 3000);
        syn[12] = 6 << 4;
        syn[13] = 0x02;
        put16(syn + 14, 65535);
        syn[20] = 2; syn[21] = 4; put16(syn + 22, 1440);
        /* Listener below the old 32768 assumption now reachable. */
        put16(syn + 2, 20000);
        int before = out_count;
        size_t len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                                 syn, sizeof(syn), 16);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(find_out(before, 6, 20000) >= 0,
              "ephemeral: SYN-ACK for 20000 inside probed low range");
        /* ADB / Web display stay blocked even inside the range. */
        const uint16_t blocked_ports[2] = {5555, 18080};
        for (int i = 0; i < 2; i++) {
            put16(syn + 2, blocked_ports[i]);
            before = out_count;
            len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 6,
                              syn, sizeof(syn), 16);
            qlwip_input_frame(stack, frame, len);
            qlwip_poll(stack);
            CHECK(find_out(before, 6, blocked_ports[i]) < 0,
                  blocked_ports[i] == 5555
                      ? "ephemeral: 5555 blocked inside range"
                      : "ephemeral: 18080 blocked inside range");
        }
        /* UDP to 5555 also blocked inside the range. */
        udp_rx_len = 0;
        uint8_t udp[8 + 4];
        put16(udp, 50001);
        put16(udp + 2, 5555);
        put16(udp + 4, 12);
        put16(udp + 6, 0);
        memcpy(udp + 8, "evil", 4);
        len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                          udp, sizeof(udp), 6);
        qlwip_input_frame(stack, frame, len);
        qlwip_poll(stack);
        CHECK(udp_rx_len == 0, "ephemeral: UDP 5555 blocked inside range");
        /* Invalid range ignored; restore the historical default. */
        qlwip_set_ephemeral_range(stack, 60000, 50000);
        qlwip_set_ephemeral_range(stack, 32768, 65535);
    }

    qlwip_stats_t stats;
    qlwip_stats(stack, &stats);
    printf("stats: in=%llu out=%llu dropped=%llu tcp_accepts=%llu udp_in=%llu udp_out=%llu\n",
           (unsigned long long)stats.frames_in,
           (unsigned long long)stats.frames_out,
           (unsigned long long)stats.frames_dropped,
           (unsigned long long)stats.tcp_accepts,
           (unsigned long long)stats.udp_in,
           (unsigned long long)stats.udp_out);

    qlwip_destroy(stack);

    /* --- UDP spray eviction on a fresh stack --- */
    {
        qlwip_t *stack2 = qlwip_create(&cb, NULL, OUR_ADDR, OUR_MAC);
        CHECK(stack2 != NULL, "UDP spray: second stack created");
        if (stack2 != NULL) {
            qlwip_poll(stack2);
            /* One established flow: inbound + outbound reply. */
            uint8_t udp[8 + 4];
            put16(udp, 50001);
            put16(udp + 4, 12);
            put16(udp + 6, 0);
            memcpy(udp + 8, "ping", 4);
            put16(udp + 2, 44000);
            size_t len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                                     udp, sizeof(udp), 6);
            qlwip_input_frame(stack2, frame, len);
            qlwip_poll(stack2);
            CHECK(qlwip_udp_send(stack2, 44000, 50001,
                                 (const uint8_t *)"pong", 4) == 1,
                  "UDP spray: established flow replies");
            /* Spray 31 one-shot ports: table now full (32). */
            for (int i = 0; i < 31; i++) {
                put16(udp + 2, (uint16_t)(44100 + i));
                len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                                  udp, sizeof(udp), 6);
                qlwip_input_frame(stack2, frame, len);
                qlwip_poll(stack2);
            }
            /* A legitimate new flow must get in by evicting the oldest
             * unestablished spray entry, not wait out the idle timeout. */
            udp_rx_len = 0;
            udp_rx_local_port = 0;
            put16(udp + 2, 44200);
            len = build_frame(frame, OUR_MAC, PEER_ADDR, OUR_ADDR, 17,
                              udp, sizeof(udp), 6);
            qlwip_input_frame(stack2, frame, len);
            qlwip_poll(stack2);
            CHECK(udp_rx_local_port == 44200 && udp_rx_len == 4,
                  "UDP spray: legit new flow evicts unestablished spray");
            /* The established flow was not the victim. */
            CHECK(qlwip_udp_send(stack2, 44000, 50001,
                                 (const uint8_t *)"pong", 4) == 1,
                  "UDP spray: established flow survives eviction");
            qlwip_destroy(stack2);
        }
    }
    printf(failures ? "RESULT: %d FAILURES\n" : "RESULT: ALL PASS\n", failures);
    return failures ? 1 : 0;
}
