/*
 * JNI bridge for the QPlay lwIP CarPlay stack.
 *
 * Owns the single stack thread: every qlwip_* call and every callback into
 * Kotlin happens there. Other threads only enqueue commands. Inbound frame
 * queue is bounded (drop + count when full -- a dropped video frame beats
 * a stalled USB reader); TCP payload commands are paced by the Kotlin
 * reader via on_tcp_drained, with a per-connection pending buffer here
 * absorbing partial accepts from the core queue.
 */
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "qplay_lwip_core.h"
#include "qplay_pending.h"

#define FRAME_QUEUE_MAX   512

enum cmd_type {
    CMD_INPUT_FRAME,
    CMD_TCP_SEND,
    CMD_TCP_CLOSE,
    CMD_TCP_RESUME,
    CMD_UDP_SEND,
    CMD_DESTROY,
};

struct cmd {
    enum cmd_type type;
    int conn_id;
    uint16_t local_port;
    uint16_t peer_port;
    uint8_t *data;
    size_t len;
    struct cmd *next;
};


struct bridge {
    JavaVM *vm;
    jobject callbacks;    /* global ref */
    jmethodID m_output;
    jmethodID m_accept;
    jmethodID m_tcp_data;
    jmethodID m_tcp_closed;
    jmethodID m_peer_fin;
    jmethodID m_drained;
    jmethodID m_udp_data;

    uint8_t link_local[16];
    uint8_t mac[6];

    pthread_t thread;
    pthread_mutex_t lock;
    pthread_cond_t cond;
    struct cmd *head;
    struct cmd *tail;
    int frame_queue_len;
    size_t tcp_queue_bytes;
    int destroying;
    int stack_ready;      /* 0 pending, 1 ok, -1 failed */
    pthread_cond_t ready_cond;
    uint64_t frames_dropped;
    int running;

    qlwip_t *stack;       /* stack thread only */
    struct qpending pending[QPENDING_MAX_CONNS];
};

/* ------------------------------------------------------------------ */
/* callbacks into Kotlin (stack thread)                                */
/* ------------------------------------------------------------------ */

static JNIEnv *attach_env(struct bridge *b) {
    JNIEnv *env = NULL;
    if ((*b->vm)->GetEnv(b->vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*b->vm)->AttachCurrentThread(b->vm, &env, NULL) != JNI_OK) {
            return NULL;
        }
    }
    return env;
}

static jbyteArray to_byte_array(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr != NULL && len > 0) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
    }
    return arr;
}

static void cb_output(void *user, const uint8_t *frame, size_t len) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return;
    jbyteArray arr = to_byte_array(env, frame, len);
    if (arr != NULL) {
        (*env)->CallVoidMethod(env, b->callbacks, b->m_output, arr);
        (*env)->DeleteLocalRef(env, arr);
    }
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static int cb_accept(void *user, int conn_id, uint16_t dst_port,
                     const uint8_t peer[16], uint16_t peer_port) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return 0;
    jbyteArray arr = to_byte_array(env, peer, 16);
    jboolean ok = (*env)->CallBooleanMethod(env, b->callbacks, b->m_accept,
                                            conn_id, (jint)dst_port, arr,
                                            (jint)peer_port);
    if (arr != NULL) (*env)->DeleteLocalRef(env, arr);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    return ok == JNI_TRUE;
}

static int cb_tcp_data(void *user, int conn_id, const uint8_t *data, size_t len) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return 0;
    jbyteArray arr = to_byte_array(env, data, len);
    jboolean ok = (*env)->CallBooleanMethod(env, b->callbacks, b->m_tcp_data,
                                            conn_id, arr);
    if (arr != NULL) (*env)->DeleteLocalRef(env, arr);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    return ok == JNI_TRUE;
}

static void cb_tcp_closed(void *user, int conn_id) {
    struct bridge *b = (struct bridge *)user;
    /* Drop any pending outbound payload for the dead connection. */
    qpending_drop(b->pending, conn_id);
    JNIEnv *env = attach_env(b);
    if (env == NULL) return;
    (*env)->CallVoidMethod(env, b->callbacks, b->m_tcp_closed, conn_id);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void cb_peer_fin(void *user, int conn_id) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return;
    (*env)->CallVoidMethod(env, b->callbacks, b->m_peer_fin, conn_id);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void cb_drained(void *user, int conn_id, size_t queued) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return;
    (*env)->CallVoidMethod(env, b->callbacks, b->m_drained, conn_id, (jlong)queued);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void cb_udp(void *user, uint16_t local_port, const uint8_t peer[16],
                   uint16_t peer_port, const uint8_t *data, size_t len) {
    struct bridge *b = (struct bridge *)user;
    JNIEnv *env = attach_env(b);
    if (env == NULL) return;
    jbyteArray peer_arr = to_byte_array(env, peer, 16);
    jbyteArray arr = to_byte_array(env, data, len);
    (*env)->CallVoidMethod(env, b->callbacks, b->m_udp_data,
                           (jint)local_port, peer_arr, (jint)peer_port, arr);
    if (peer_arr != NULL) (*env)->DeleteLocalRef(env, peer_arr);
    if (arr != NULL) (*env)->DeleteLocalRef(env, arr);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

/* ------------------------------------------------------------------ */
/* command queue                                                       */
/* ------------------------------------------------------------------ */

#define TCP_QUEUE_MAX_BYTES (2 * 1024 * 1024)

static void enqueue(struct bridge *b, struct cmd *cmd) {
    pthread_mutex_lock(&b->lock);
    /* Bound queued TCP payload: the Kotlin reader paces on drained
     * callbacks, but those are asynchronous -- without a hard bound here
     * a busy stack thread lets the reader queue without limit. */
    while (cmd->type == CMD_TCP_SEND && !b->destroying &&
           b->tcp_queue_bytes > TCP_QUEUE_MAX_BYTES) {
        pthread_cond_wait(&b->cond, &b->lock);
    }
    if (cmd->type == CMD_TCP_SEND && b->destroying) {
        pthread_mutex_unlock(&b->lock);
        free(cmd->data);
        free(cmd);
        return;
    }
    if (cmd->type == CMD_TCP_SEND) b->tcp_queue_bytes += cmd->len;
    if (cmd->type == CMD_INPUT_FRAME) {
        if (b->frame_queue_len >= FRAME_QUEUE_MAX) {
            b->frames_dropped++;
            pthread_mutex_unlock(&b->lock);
            free(cmd->data);
            free(cmd);
            return;
        }
        b->frame_queue_len++;
    }
    cmd->next = NULL;
    if (b->tail != NULL) {
        b->tail->next = cmd;
    } else {
        b->head = cmd;
    }
    b->tail = cmd;
    pthread_cond_signal(&b->cond);
    pthread_mutex_unlock(&b->lock);
}

static struct cmd *dequeue_locked(struct bridge *b) {
    struct cmd *cmd = b->head;
    if (cmd != NULL) {
        b->head = cmd->next;
        if (b->head == NULL) b->tail = NULL;
        if (cmd->type == CMD_INPUT_FRAME && b->frame_queue_len > 0) {
            b->frame_queue_len--;
        }
        if (cmd->type == CMD_TCP_SEND) {
            b->tcp_queue_bytes -= cmd->len < b->tcp_queue_bytes
                ? cmd->len : b->tcp_queue_bytes;
            pthread_cond_broadcast(&b->cond);
        }
    }
    return cmd;
}

/* qpending callbacks bound to the core (stack thread only). The pending
 * queue itself (ordering + close-deferral rules) lives in qplay_pending.h
 * so the host test can drive it without JNI. */
static size_t pending_send(void *user, int conn_id, const uint8_t *data,
                           size_t len) {
    struct bridge *b = (struct bridge *)user;
    return qlwip_tcp_send(b->stack, conn_id, data, len);
}
static int pending_exists(void *user, int conn_id) {
    struct bridge *b = (struct bridge *)user;
    return qlwip_tcp_exists(b->stack, conn_id);
}
static void pending_close(void *user, int conn_id) {
    struct bridge *b = (struct bridge *)user;
    qlwip_tcp_close(b->stack, conn_id);
}

/* Feed pending outbound payload into the core queue as room allows. */
static void flush_pending(struct bridge *b) {
    qpending_flush_all(b->pending, b, pending_exists, pending_send,
                       pending_close);
}

static void handle_cmd(struct bridge *b, struct cmd *cmd) {
    switch (cmd->type) {
        case CMD_INPUT_FRAME:
            qlwip_input_frame(b->stack, cmd->data, cmd->len);
            break;
        case CMD_TCP_SEND:
            /* Ordering + parking rules in qplay_pending.h: newer bytes
             * never overtake parked older bytes. */
            qpending_send(b->pending, b, pending_exists, pending_send,
                          pending_close, cmd->conn_id, cmd->data, cmd->len);
            break;
        case CMD_TCP_CLOSE:
            /* Deferred while payload is parked: closing at once would
             * truncate the parked tail (see qplay_pending.h). */
            qpending_close(b->pending, b, pending_send, pending_close,
                           cmd->conn_id);
            break;
        case CMD_TCP_RESUME:
            qlwip_tcp_resume(b->stack, cmd->conn_id);
            break;
        case CMD_UDP_SEND:
            qlwip_udp_send(b->stack, cmd->local_port, cmd->peer_port,
                           cmd->data, cmd->len);
            break;
        case CMD_DESTROY:
            break;
    }
}

static void *stack_thread(void *arg) {
    struct bridge *b = (struct bridge *)arg;
    JNIEnv *env = attach_env(b);
    (void)env;

    qlwip_callbacks_t cb = {
        .on_output_frame = cb_output,
        .on_tcp_accept = cb_accept,
        .on_tcp_data = cb_tcp_data,
        .on_tcp_peer_fin = cb_peer_fin,
        .on_tcp_closed = cb_tcp_closed,
        .on_tcp_drained = cb_drained,
        .on_udp_data = cb_udp,
    };
    b->stack = qlwip_create(&cb, b, b->link_local, b->mac);
    if (b->stack != NULL) {
        /* Probe this device's real ephemeral range instead of assuming
         * >=32768 (some head units configure a lower range; bind(0)
         * listeners then land below 32768 and were whitelist-blocked).
         * The core keeps 5555/18080 blocked even inside the range. */
        uint16_t eph_min = 0, eph_max = 0;
        if (qlwip_probe_ephemeral_range(&eph_min, &eph_max)) {
            qlwip_set_ephemeral_range(b->stack, eph_min, eph_max);
        }
    }
    pthread_mutex_lock(&b->lock);
    b->stack_ready = b->stack != NULL ? 1 : -1;
    pthread_cond_broadcast(&b->ready_cond);
    pthread_mutex_unlock(&b->lock);

    int destroy = 0;
    while (!destroy) {
        struct cmd *cmd = NULL;
        pthread_mutex_lock(&b->lock);
        if (b->head == NULL) {
            struct timespec ts;
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_nsec += 50 * 1000 * 1000;
            if (ts.tv_nsec >= 1000000000L) {
                ts.tv_sec += 1;
                ts.tv_nsec -= 1000000000L;
            }
            pthread_cond_timedwait(&b->cond, &b->lock, &ts);
        }
        cmd = dequeue_locked(b);
        pthread_mutex_unlock(&b->lock);

        if (b->stack != NULL) {
            if (cmd != NULL) {
                if (cmd->type == CMD_DESTROY) destroy = 1;
                else handle_cmd(b, cmd);
            }
            flush_pending(b);
            qlwip_poll(b->stack);
        } else if (cmd != NULL && cmd->type == CMD_DESTROY) {
            destroy = 1;
        }
        if (cmd != NULL) {
            free(cmd->data);
            free(cmd);
        }
    }

    if (b->stack != NULL) {
        qlwip_destroy(b->stack);
        b->stack = NULL;
    }
    /* Drain leftover commands. */
    pthread_mutex_lock(&b->lock);
    struct cmd *cmd;
    while ((cmd = dequeue_locked(b)) != NULL) {
        free(cmd->data);
        free(cmd);
    }
    pthread_mutex_unlock(&b->lock);
    (*b->vm)->DetachCurrentThread(b->vm);
    return NULL;
}

/* ------------------------------------------------------------------ */
/* JNI entry points                                                    */
/* ------------------------------------------------------------------ */

static struct cmd *new_cmd(enum cmd_type type, const uint8_t *data, size_t len) {
    struct cmd *cmd = (struct cmd *)calloc(1, sizeof(struct cmd));
    if (cmd == NULL) return NULL;
    cmd->type = type;
    if (data != NULL && len > 0) {
        cmd->data = (uint8_t *)malloc(len);
        if (cmd->data == NULL) {
            free(cmd);
            return NULL;
        }
        memcpy(cmd->data, data, len);
        cmd->len = len;
    }
    return cmd;
}

static void enqueue_bytes(JNIEnv *env, struct bridge *b, enum cmd_type type,
                          int conn_id, uint16_t local_port, uint16_t peer_port,
                          jbyteArray arr) {
    if (b == NULL || arr == NULL) return;
    jsize len = (*env)->GetArrayLength(env, arr);
    jbyte *bytes = (*env)->GetByteArrayElements(env, arr, NULL);
    if (bytes == NULL) return;
    struct cmd *cmd = new_cmd(type, (const uint8_t *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, arr, bytes, JNI_ABORT);
    if (cmd == NULL) {
        /* Never silently drop TCP payload: abort the connection. */
        if (type == CMD_TCP_SEND) {
            struct cmd *close_cmd = new_cmd(CMD_TCP_CLOSE, NULL, 0);
            if (close_cmd != NULL) {
                close_cmd->conn_id = conn_id;
                enqueue(b, close_cmd);
            }
        }
        return;
    }
    cmd->conn_id = conn_id;
    cmd->local_port = local_port;
    cmd->peer_port = peer_port;
    enqueue(b, cmd);
}

JNIEXPORT jlong JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeCreate(
        JNIEnv *env, jobject thiz, jobject callbacks,
        jbyteArray link_local, jbyteArray mac) {
    (void)thiz;
    struct bridge *b = (struct bridge *)calloc(1, sizeof(struct bridge));
    if (b == NULL) return 0;
    (*env)->GetJavaVM(env, &b->vm);
    b->callbacks = (*env)->NewGlobalRef(env, callbacks);
    jclass cls = (*env)->GetObjectClass(env, callbacks);
    b->m_output = (*env)->GetMethodID(env, cls, "onOutputFrame", "([B)V");
    b->m_accept = (*env)->GetMethodID(env, cls, "onTcpAccept", "(II[BI)Z");
    b->m_tcp_data = (*env)->GetMethodID(env, cls, "onTcpData", "(I[B)Z");
    b->m_tcp_closed = (*env)->GetMethodID(env, cls, "onTcpClosed", "(I)V");
    b->m_peer_fin = (*env)->GetMethodID(env, cls, "onTcpPeerFin", "(I)V");
    b->m_drained = (*env)->GetMethodID(env, cls, "onTcpDrained", "(IJ)V");
    b->m_udp_data = (*env)->GetMethodID(env, cls, "onUdpData", "(I[BI[B)V");
    (*env)->DeleteLocalRef(env, cls);
    if (b->m_output == NULL || b->m_accept == NULL || b->m_tcp_data == NULL ||
        b->m_tcp_closed == NULL || b->m_peer_fin == NULL ||
        b->m_drained == NULL || b->m_udp_data == NULL) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteGlobalRef(env, b->callbacks);
        free(b);
        return 0;
    }
    (*env)->GetByteArrayRegion(env, link_local, 0, 16, (jbyte *)b->link_local);
    (*env)->GetByteArrayRegion(env, mac, 0, 6, (jbyte *)b->mac);
    pthread_mutex_init(&b->lock, NULL);
    pthread_cond_init(&b->cond, NULL);
    pthread_cond_init(&b->ready_cond, NULL);
    b->running = 1;
    if (pthread_create(&b->thread, NULL, stack_thread, b) != 0) {
        (*env)->DeleteGlobalRef(env, b->callbacks);
        free(b);
        return 0;
    }
    /* Synchronous handshake: a failed qlwip_create must surface as a
     * failed start, not a black hole that swallows every command. */
    pthread_mutex_lock(&b->lock);
    while (b->stack_ready == 0) {
        pthread_cond_wait(&b->ready_cond, &b->lock);
    }
    int ready = b->stack_ready;
    pthread_mutex_unlock(&b->lock);
    if (ready < 0) {
        struct cmd *cmd = new_cmd(CMD_DESTROY, NULL, 0);
        if (cmd != NULL) enqueue(b, cmd);
        pthread_join(b->thread, NULL);
        (*env)->DeleteGlobalRef(env, b->callbacks);
        free(b);
        return 0;
    }
    return (jlong)(intptr_t)b;
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeDestroy(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void)thiz;
    struct bridge *b = (struct bridge *)(intptr_t)handle;
    if (b == NULL) return;
    struct cmd *cmd = new_cmd(CMD_DESTROY, NULL, 0);
    pthread_mutex_lock(&b->lock);
    b->destroying = 1;
    pthread_cond_broadcast(&b->cond);
    if (cmd != NULL) {
        /* Jump the queue: teardown must not wait behind a backlog. */
        cmd->next = b->head;
        b->head = cmd;
        if (b->tail == NULL) b->tail = cmd;
        pthread_cond_signal(&b->cond);
    }
    pthread_mutex_unlock(&b->lock);
    pthread_join(b->thread, NULL);
    for (int i = 0; i < QPENDING_MAX_CONNS; i++) free(b->pending[i].data);
    (*env)->DeleteGlobalRef(env, b->callbacks);
    pthread_mutex_destroy(&b->lock);
    pthread_cond_destroy(&b->cond);
    pthread_cond_destroy(&b->ready_cond);
    free(b);
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeInputFrame(
        JNIEnv *env, jobject thiz, jlong handle, jbyteArray frame) {
    (void)thiz;
    enqueue_bytes(env, (struct bridge *)(intptr_t)handle,
                  CMD_INPUT_FRAME, 0, 0, 0, frame);
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeTcpSend(
        JNIEnv *env, jobject thiz, jlong handle, jint conn_id, jbyteArray data) {
    (void)thiz;
    enqueue_bytes(env, (struct bridge *)(intptr_t)handle,
                  CMD_TCP_SEND, conn_id, 0, 0, data);
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeTcpClose(
        JNIEnv *env, jobject thiz, jlong handle, jint conn_id) {
    (void)env; (void)thiz;
    struct bridge *b = (struct bridge *)(intptr_t)handle;
    if (b == NULL) return;
    struct cmd *cmd = new_cmd(CMD_TCP_CLOSE, NULL, 0);
    if (cmd == NULL) return;
    cmd->conn_id = conn_id;
    enqueue(b, cmd);
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeTcpResume(
        JNIEnv *env, jobject thiz, jlong handle, jint conn_id) {
    (void)env; (void)thiz;
    struct bridge *b = (struct bridge *)(intptr_t)handle;
    if (b == NULL) return;
    struct cmd *cmd = new_cmd(CMD_TCP_RESUME, NULL, 0);
    if (cmd == NULL) return;
    cmd->conn_id = conn_id;
    enqueue(b, cmd);
}

JNIEXPORT void JNICALL
Java_com_shilapi_xcertplay_network_LwipNative_nativeUdpSend(
        JNIEnv *env, jobject thiz, jlong handle,
        jint local_port, jint peer_port, jbyteArray data) {
    (void)thiz;
    enqueue_bytes(env, (struct bridge *)(intptr_t)handle,
                  CMD_UDP_SEND, 0, (uint16_t)local_port,
                  (uint16_t)peer_port, data);
}
