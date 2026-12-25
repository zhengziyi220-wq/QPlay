/*
 * Per-connection pending outbound payload for the lwIP JNI bridge.
 *
 * Header-only and platform independent so the host test can drive it with a
 * fake core: the JNI layer supplies send/exists/close callbacks bound to
 * qlwip_*, the test supplies a bounded sink.
 *
 * Two ordering rules live here (both were bugs in the inline JNI version):
 *  - Bytes never overtake: while older payload for a connection is parked
 *    (core queue was full), newer payload appends behind it instead of
 *    being offered to the core first, which would splice the stream.
 *  - Close never truncates: a close requested while payload is parked is
 *    deferred (close_after_flush) until the parked bytes have been handed
 *    to the core; only then is the core close issued, which itself drains
 *    before FIN. Closing immediately would drop the parked tail.
 */
#ifndef QPLAY_PENDING_H
#define QPLAY_PENDING_H

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define QPENDING_MAX_CONNS 32

struct qpending {
    int conn_id; /* 0 = free slot */
    uint8_t *data;
    size_t len;
    size_t off;
    int close_after_flush;
};

/* Hand bytes to the core queue; returns bytes accepted (may be short). */
typedef size_t (*qpending_send_fn)(void *user, int conn_id,
                                   const uint8_t *data, size_t len);
/* 1 while conn_id is a live core connection. */
typedef int (*qpending_exists_fn)(void *user, int conn_id);
/* Issue the core close (drains core queue, then FIN). */
typedef void (*qpending_close_fn)(void *user, int conn_id);

static inline struct qpending *qpending_find(struct qpending *table,
                                             int conn_id) {
    for (int i = 0; i < QPENDING_MAX_CONNS; i++) {
        if (table[i].conn_id == conn_id) return &table[i];
    }
    return NULL;
}

static inline void qpending_drop_slot(struct qpending *slot) {
    free(slot->data);
    memset(slot, 0, sizeof(*slot));
}

/* Drop any parked payload for conn_id (connection already ended). */
static inline void qpending_drop(struct qpending *table, int conn_id) {
    struct qpending *slot = qpending_find(table, conn_id);
    if (slot != NULL) qpending_drop_slot(slot);
}

/* Feed one slot into the core as room allows; frees the slot when empty
 * and issues a deferred close at that point. */
static inline void qpending_flush_slot(struct qpending *slot, void *user,
                                       qpending_send_fn send_fn,
                                       qpending_close_fn close_fn) {
    if (slot->conn_id == 0) return;
    while (slot->off < slot->len) {
        int conn_id = slot->conn_id;
        uint8_t *data = slot->data;
        size_t accepted = send_fn(user, conn_id, data + slot->off,
                                  slot->len - slot->off);
        /* A callback during send may have dropped this slot (connection
         * ended re-entrantly); never touch freed state afterwards. */
        if (slot->conn_id != conn_id || slot->data != data) return;
        if (accepted == 0) break;
        slot->off += accepted;
    }
    if (slot->off >= slot->len) {
        int conn_id = slot->conn_id;
        int do_close = slot->close_after_flush;
        qpending_drop_slot(slot);
        if (do_close) close_fn(user, conn_id);
    }
}

/* Flush every slot; parked payload for dead connections is dropped
 * (their closed callback already fired, nothing else would free it). */
static inline void qpending_flush_all(struct qpending *table, void *user,
                                      qpending_exists_fn exists_fn,
                                      qpending_send_fn send_fn,
                                      qpending_close_fn close_fn) {
    for (int i = 0; i < QPENDING_MAX_CONNS; i++) {
        struct qpending *slot = &table[i];
        if (slot->conn_id == 0) continue;
        if (!exists_fn(user, slot->conn_id)) {
            qpending_drop_slot(slot);
            continue;
        }
        qpending_flush_slot(slot, user, send_fn, close_fn);
    }
}

/* Append bytes behind whatever is already parked for conn_id.
 * Returns 0 on success, -1 when no slot / out of memory (caller aborts
 * the connection rather than silently dropping stream bytes). */
static inline int qpending_append(struct qpending *table, int conn_id,
                                  const uint8_t *data, size_t len) {
    struct qpending *slot = qpending_find(table, conn_id);
    if (slot == NULL) {
        for (int i = 0; i < QPENDING_MAX_CONNS; i++) {
            if (table[i].conn_id == 0) {
                slot = &table[i];
                break;
            }
        }
    }
    if (slot == NULL) return -1;
    size_t parked = slot->len - slot->off;
    /* Compact before resizing: after a partial flush (off > 0) the tail
     * sits at data+off, and realloc to parked+len can shrink the block
     * below slot->len, leaving the tail past the new end — the memmove
     * would read out of bounds and the tail bytes are already truncated
     * away. Compacting first keeps the slot valid even if realloc then
     * fails (same parked bytes, off reset to 0). */
    if (slot->off > 0) {
        memmove(slot->data, slot->data + slot->off, parked);
        slot->len = parked;
        slot->off = 0;
    }
    uint8_t *grown = (uint8_t *)realloc(slot->data, parked + len);
    if (grown == NULL) return -1;
    memcpy(grown + parked, data, len);
    slot->data = grown;
    slot->len = parked + len;
    slot->conn_id = conn_id;
    return 0;
}

/*
 * Offer payload for conn_id preserving stream order: parked older bytes
 * go first; only when nothing is parked may new bytes go straight to the
 * core, with any unaccepted remainder parked.
 */
static inline void qpending_send(struct qpending *table, void *user,
                                 qpending_exists_fn exists_fn,
                                 qpending_send_fn send_fn,
                                 qpending_close_fn close_fn,
                                 int conn_id, const uint8_t *data, size_t len) {
    /* Send raced past the connection's end: drop, never park. Parking it
     * would leak a slot forever (the closed callback already fired). */
    if (!exists_fn(user, conn_id)) return;
    struct qpending *slot = qpending_find(table, conn_id);
    if (slot != NULL) {
        /* Older bytes are parked: try to move them first, then append the
         * new bytes behind whatever remains. Offering new bytes to the
         * core before the parked tail is exactly the reordering bug. */
        qpending_flush_slot(slot, user, send_fn, close_fn);
        slot = qpending_find(table, conn_id);
        if (slot != NULL) {
            if (qpending_append(table, conn_id, data, len) != 0) {
                qpending_drop(table, conn_id);
                close_fn(user, conn_id);
            }
            return;
        }
        if (!exists_fn(user, conn_id)) return; /* deferred close fired */
    }
    size_t accepted = send_fn(user, conn_id, data, len);
    if (accepted < len) {
        if (qpending_append(table, conn_id, data + accepted, len - accepted) != 0) {
            /* No slot / OOM: abort rather than drop bytes mid-stream. */
            close_fn(user, conn_id);
        }
    }
}

/*
 * Close conn_id without truncating parked payload: with bytes parked the
 * close is deferred until they flush; otherwise it is issued at once.
 */
static inline void qpending_close(struct qpending *table, void *user,
                                  qpending_send_fn send_fn,
                                  qpending_close_fn close_fn,
                                  int conn_id) {
    struct qpending *slot = qpending_find(table, conn_id);
    if (slot == NULL || slot->off >= slot->len) {
        if (slot != NULL) qpending_drop_slot(slot);
        close_fn(user, conn_id);
        return;
    }
    slot->close_after_flush = 1;
    qpending_flush_slot(slot, user, send_fn, close_fn);
}

#endif /* QPLAY_PENDING_H */
