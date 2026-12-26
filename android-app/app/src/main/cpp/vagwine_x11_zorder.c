#define _GNU_SOURCE
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "VagWineX11ZOrder"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

/* X11 opcodes, atoms, masks, and event types (verified against X11/X.h, Xatom.h, Xproto.h). */
#define X_OP_CHANGE_WINDOW_ATTRIBUTES 2u
#define X_OP_GET_WINDOW_ATTRIBUTES 3u
#define X_OP_CONFIGURE_WINDOW 12u
#define X_OP_GET_GEOMETRY 14u
#define X_OP_QUERY_TREE 15u
#define X_OP_GET_PROPERTY 20u
#define X_OP_SET_INPUT_FOCUS 42u
#define X_OP_GET_INPUT_FOCUS 43u

#define X_CW_EVENT_MASK 0x00000800u
#define X_SUBSTRUCTURE_NOTIFY_MASK 0x00080000u
#define X_PROPERTY_CHANGE_MASK 0x00400000u

#define X_CW_SIBLING 0x0020u
#define X_CW_STACK_MODE 0x0040u
#define X_STACK_ABOVE 0u
#define X_IS_VIEWABLE 2u

#define X_ATOM_WINDOW 33u
#define X_ATOM_WM_TRANSIENT_FOR 68u

#define X_EV_CREATE_NOTIFY 16u
#define X_EV_MAP_NOTIFY 19u
#define X_EV_CONFIGURE_NOTIFY 22u
#define X_EV_PROPERTY_NOTIFY 28u

#define MAX_TREE_CHILDREN 1024
#define MAX_VIEWABLE_WINDOWS 128
#define X11_QUERY_BATCH 64
#define MAX_DIRTY_CONTAINERS 8
#define MAX_EXTRA_BYTES 65536u
#define MAX_CHAIN_DEPTH 8

typedef struct {
    int fd;
    uint32_t root_window;
    uint16_t seq;
} X11Conn;

typedef struct {
    uint32_t win;
    uint32_t transient_for;
    uint16_t width;
    uint16_t height;
    uint8_t override_redirect;
    int depth;
} ViewableWin;

typedef struct {
    uint32_t container;
    uint32_t newly_mapped_win;
    int saw_map;
} DirtyContainer;

static pthread_mutex_t g_guard_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_guard_cond = PTHREAD_COND_INITIALIZER;
static int g_guard_running = 0;
static int g_guard_stopping = 0;
static pthread_t g_guard_thread;
static int g_stop_pipe[2] = {-1, -1};
static int g_active_q_fd = -1;
static int g_active_ev_fd = -1;
static char g_sock_path[108];
static uint64_t g_cycle_suppress_until_ms = 0u;

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000u + (uint64_t)(ts.tv_nsec / 1000000L);
}

static void put_u16_le(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static void put_u32_le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static uint16_t get_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t get_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static int write_all_fd(int fd, const uint8_t *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, buf + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        sent += (size_t)n;
    }
    return 0;
}

static int read_all_fd(int fd, uint8_t *buf, size_t len) {
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, buf + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        got += (size_t)n;
    }
    return 0;
}

static int discard_fd(int fd, size_t len) {
    uint8_t scratch[256];
    size_t rem = len;
    while (rem > 0) {
        size_t chunk = rem < sizeof(scratch) ? rem : sizeof(scratch);
        if (read_all_fd(fd, scratch, chunk) != 0) return -1;
        rem -= chunk;
    }
    return 0;
}

static void x11_set_rcv_timeout(X11Conn *c, int timeout_ms) {
    if (c->fd < 0) return;
    struct timeval tv;
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;
    setsockopt(c->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
}

static void x11_close(X11Conn *c) {
    if (c->fd >= 0) {
        close(c->fd);
        c->fd = -1;
    }
}

static int x11_connect(const char *sock_path, X11Conn *out) {
    memset(out, 0, sizeof(*out));
    out->fd = -1;
    if (sock_path == NULL || strlen(sock_path) >= sizeof(((struct sockaddr_un *)0)->sun_path)) {
        return -1;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct timeval tv;
    tv.tv_sec = 2;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }

    uint8_t setup_req[12];
    memset(setup_req, 0, sizeof(setup_req));
    setup_req[0] = 'l';
    put_u16_le(setup_req + 2, 11);
    put_u16_le(setup_req + 4, 0);
    if (write_all_fd(fd, setup_req, sizeof(setup_req)) != 0) {
        close(fd);
        return -1;
    }

    uint8_t setup_hdr[8];
    if (read_all_fd(fd, setup_hdr, sizeof(setup_hdr)) != 0 || setup_hdr[0] != 1) {
        close(fd);
        return -1;
    }

    uint16_t extra_words = get_u16_le(setup_hdr + 6);
    size_t payload_len = (size_t)extra_words * 4u;
    if (payload_len < 72u || payload_len > 1048576u) {
        close(fd);
        return -1;
    }

    uint8_t *payload = (uint8_t *)malloc(payload_len);
    if (payload == NULL) {
        close(fd);
        return -1;
    }
    if (read_all_fd(fd, payload, payload_len) != 0) {
        free(payload);
        close(fd);
        return -1;
    }

    uint16_t vendor_len = get_u16_le(payload + 16);
    uint8_t num_screens = payload[20];
    uint8_t num_formats = payload[21];
    size_t formats_off = 32u + (((size_t)vendor_len + 3u) & ~3u);
    size_t screens_off = formats_off + ((size_t)num_formats * 8u);
    if (num_screens < 1u || screens_off + 40u > payload_len) {
        free(payload);
        close(fd);
        return -1;
    }

    out->root_window = get_u32_le(payload + screens_off);
    out->fd = fd;
    out->seq = 0;
    free(payload);
    return 0;
}

static uint16_t x11_next_seq(X11Conn *c) {
    c->seq = (uint16_t)(c->seq + 1u);
    return c->seq;
}

/*
 * Reads reply matching `expected_seq`.
 * Returns: 1 on valid Reply, 0 on X11 Error (e.g. BadWindow without desync), -1 on I/O failure.
 */
static int x11_read_reply(
    X11Conn *c,
    uint16_t expected_seq,
    uint8_t hdr_out[32],
    uint8_t **extra_out,
    size_t *extra_len_out) {
    if (extra_out != NULL) *extra_out = NULL;
    if (extra_len_out != NULL) *extra_len_out = 0;

    for (;;) {
        uint8_t pkt[32];
        if (read_all_fd(c->fd, pkt, sizeof(pkt)) != 0) {
            return -1;
        }
        uint8_t type = pkt[0];
        uint16_t seq = get_u16_le(pkt + 2);

        if (type == 0u) {
            /* X11 Error packet is always 32 bytes. */
            if (seq == expected_seq) return 0;
            continue;
        }
        if (type != 1u) {
            /* Unexpected X11 event on query socket; discard and keep waiting for reply. */
            continue;
        }

        uint32_t extra_words = get_u32_le(pkt + 4);
        size_t extra_bytes = (size_t)extra_words * 4u;
        if (extra_bytes > 16777216u) {
            return -1;
        }

        if (seq != expected_seq) {
            if (extra_bytes > 0 && discard_fd(c->fd, extra_bytes) != 0) return -1;
            continue;
        }

        memcpy(hdr_out, pkt, 32u);
        if (extra_bytes == 0u) {
            return 1;
        }

        if (extra_bytes > MAX_EXTRA_BYTES) {
            if (discard_fd(c->fd, extra_bytes) != 0) return -1;
            return 0;
        }
        if (extra_out == NULL) {
            if (discard_fd(c->fd, extra_bytes) != 0) return -1;
            return 1;
        }

        uint8_t *buf = (uint8_t *)malloc(extra_bytes);
        if (buf == NULL) {
            if (discard_fd(c->fd, extra_bytes) != 0) return -1;
            return -1;
        }
        if (read_all_fd(c->fd, buf, extra_bytes) != 0) {
            free(buf);
            return -1;
        }
        *extra_out = buf;
        if (extra_len_out != NULL) *extra_len_out = extra_bytes;
        return 1;
    }
}

static int x11_sync(X11Conn *c) {
    uint8_t req[4];
    req[0] = X_OP_GET_INPUT_FOCUS;
    req[1] = 0u;
    put_u16_le(req + 2, 1u);
    uint16_t seq = x11_next_seq(c);
    if (write_all_fd(c->fd, req, sizeof(req)) != 0) return -1;
    uint8_t hdr[32];
    int rc = x11_read_reply(c, seq, hdr, NULL, NULL);
    return rc < 0 ? -1 : 0;
}

static int x11_select_input_async(int fd, uint32_t win, uint32_t event_mask) {
    uint8_t req[16];
    req[0] = X_OP_CHANGE_WINDOW_ATTRIBUTES;
    req[1] = 0u;
    put_u16_le(req + 2, 4u);
    put_u32_le(req + 4, win);
    put_u32_le(req + 8, X_CW_EVENT_MASK);
    put_u32_le(req + 12, event_mask);
    return write_all_fd(fd, req, sizeof(req));
}

static int x11_query_tree(
    X11Conn *c,
    uint32_t win,
    uint32_t *parent_out,
    uint32_t *children_out,
    int max_children,
    int *count_out) {
    if (parent_out != NULL) *parent_out = 0u;
    if (count_out != NULL) *count_out = 0;

    uint8_t req[8];
    req[0] = X_OP_QUERY_TREE;
    req[1] = 0u;
    put_u16_le(req + 2, 2u);
    put_u32_le(req + 4, win);
    uint16_t seq = x11_next_seq(c);
    if (write_all_fd(c->fd, req, sizeof(req)) != 0) return -1;

    uint8_t hdr[32];
    uint8_t *extra = NULL;
    size_t extra_len = 0u;
    int rc = x11_read_reply(c, seq, hdr, &extra, &extra_len);
    if (rc <= 0) return rc;

    if (parent_out != NULL) *parent_out = get_u32_le(hdr + 12);
    uint16_t n_children = get_u16_le(hdr + 16);
    int total_n = (int)n_children;
    if ((size_t)total_n * 4u > extra_len) {
        total_n = (int)(extra_len / 4u);
    }
    int start_idx = 0;
    int copy_n = total_n;
    if (copy_n > max_children) {
        /* X11 QueryTree is bottom-to-top; tail-slice to keep topmost children. */
        start_idx = total_n - max_children;
        copy_n = max_children;
    }
    if (children_out != NULL && copy_n > 0) {
        for (int i = 0; i < copy_n; i++) {
            children_out[i] = get_u32_le(extra + (size_t)(start_idx + i) * 4u);
        }
    }
    if (count_out != NULL) *count_out = copy_n;
    free(extra);
    return 1;
}

static int x11_is_viewable_nonzero_ex(
    X11Conn *c,
    uint32_t win,
    int skip_override_redirect,
    uint16_t *w_out,
    uint16_t *h_out,
    uint8_t *override_redirect_out) {
    uint8_t req_attr[8];
    req_attr[0] = X_OP_GET_WINDOW_ATTRIBUTES;
    req_attr[1] = 0u;
    put_u16_le(req_attr + 2, 2u);
    put_u32_le(req_attr + 4, win);
    uint16_t seq_attr = x11_next_seq(c);
    if (write_all_fd(c->fd, req_attr, sizeof(req_attr)) != 0) return -1;

    uint8_t hdr[32];
    int rc = x11_read_reply(c, seq_attr, hdr, NULL, NULL);
    if (rc <= 0) return rc;
    uint16_t win_class = get_u16_le(hdr + 12);
    if (win_class == 2u) return 0; /* Ignore InputOnly helper windows. */
    if (hdr[26] != X_IS_VIEWABLE) return 0;
    if (skip_override_redirect && hdr[27] != 0u) return 0;
    if (override_redirect_out != NULL) *override_redirect_out = hdr[27];

    uint8_t req_geom[8];
    req_geom[0] = X_OP_GET_GEOMETRY;
    req_geom[1] = 0u;
    put_u16_le(req_geom + 2, 2u);
    put_u32_le(req_geom + 4, win);
    uint16_t seq_geom = x11_next_seq(c);
    if (write_all_fd(c->fd, req_geom, sizeof(req_geom)) != 0) return -1;

    rc = x11_read_reply(c, seq_geom, hdr, NULL, NULL);
    if (rc <= 0) return rc;

    uint16_t w = get_u16_le(hdr + 16);
    uint16_t h = get_u16_le(hdr + 18);
    if (w <= 1u || h <= 1u) return 0;
    if (w_out != NULL) *w_out = w;
    if (h_out != NULL) *h_out = h;
    return 1;
}

static int x11_set_input_focus(X11Conn *c, uint32_t win) {
    uint8_t req[12];
    memset(req, 0, sizeof(req));
    req[0] = X_OP_SET_INPUT_FOCUS;
    req[1] = 1u; /* RevertToPointerRoot */
    put_u16_le(req + 2, 3u);
    put_u32_le(req + 4, win);
    put_u32_le(req + 8, 0u); /* CurrentTime */
    x11_next_seq(c);
    return write_all_fd(c->fd, req, sizeof(req));
}

static int x11_configure_above(X11Conn *c, uint32_t win, uint32_t sibling_or_zero) {
    if (sibling_or_zero != 0u) {
        uint8_t req[20];
        memset(req, 0, sizeof(req));
        req[0] = X_OP_CONFIGURE_WINDOW;
        put_u16_le(req + 2, 5u);
        put_u32_le(req + 4, win);
        put_u16_le(req + 8, (uint16_t)(X_CW_SIBLING | X_CW_STACK_MODE));
        put_u32_le(req + 12, sibling_or_zero);
        put_u32_le(req + 16, X_STACK_ABOVE);
        x11_next_seq(c);
        return write_all_fd(c->fd, req, sizeof(req));
    } else {
        uint8_t req[16];
        memset(req, 0, sizeof(req));
        req[0] = X_OP_CONFIGURE_WINDOW;
        put_u16_le(req + 2, 4u);
        put_u32_le(req + 4, win);
        put_u16_le(req + 8, (uint16_t)X_CW_STACK_MODE);
        put_u32_le(req + 12, X_STACK_ABOVE);
        x11_next_seq(c);
        return write_all_fd(c->fd, req, sizeof(req));
    }
}

static int find_viewable_index(const ViewableWin *list, int count, uint32_t win) {
    if (win == 0u) return -1;
    for (int i = 0; i < count; i++) {
        if (list[i].win == win) return i;
    }
    return -1;
}

static int stop_requested(int stop_fd);

static int enforce_transient_stacking(
    X11Conn *q,
    uint32_t container,
    int log_stack,
    uint32_t newly_mapped_win,
    int stop_fd) {
    uint32_t children[MAX_TREE_CHILDREN];
    int n_children = 0;
    int rc = x11_query_tree(q, container, NULL, children, MAX_TREE_CHILDREN, &n_children);
    if (rc < 0) return -1;
    if (rc == 0 || n_children < 2) return 0;

    uint32_t cand_win[MAX_VIEWABLE_WINDOWS];
    uint8_t cand_or[MAX_VIEWABLE_WINDOWS];
    int cand_count = 0;

    /* Pass 1: chunked GetWindowAttributes to filter viewable non-InputOnly windows. */
    uint8_t attr_req[X11_QUERY_BATCH * 8];
    uint16_t seq_attr[X11_QUERY_BATCH];
    for (int base = 0; base < n_children && cand_count < MAX_VIEWABLE_WINDOWS; base += X11_QUERY_BATCH) {
        int batch = n_children - base;
        if (batch > X11_QUERY_BATCH) batch = X11_QUERY_BATCH;
        for (int j = 0; j < batch; j++) {
            uint8_t *pa = attr_req + (size_t)j * 8u;
            pa[0] = X_OP_GET_WINDOW_ATTRIBUTES;
            pa[1] = 0u;
            put_u16_le(pa + 2, 2u);
            put_u32_le(pa + 4, children[base + j]);
            seq_attr[j] = x11_next_seq(q);
        }

        if (stop_requested(stop_fd)) return -1;
        if (write_all_fd(q->fd, attr_req, (size_t)batch * 8u) != 0) return -1;

        for (int j = 0; j < batch; j++) {
            if (stop_requested(stop_fd)) return -1;
            uint8_t hdr_attr[32];
            int rc_attr = x11_read_reply(q, seq_attr[j], hdr_attr, NULL, NULL);
            if (rc_attr < 0) return -1;
            if (rc_attr != 1) continue;
            uint16_t win_class = get_u16_le(hdr_attr + 12);
            if (win_class == 2u) continue; /* Ignore InputOnly helper windows. */
            if (hdr_attr[26] != X_IS_VIEWABLE) continue;
            if (cand_count < MAX_VIEWABLE_WINDOWS) {
                cand_win[cand_count] = children[base + j];
                cand_or[cand_count] = hdr_attr[27];
                cand_count++;
            }
        }
    }

    if (cand_count < 2) return 0;

    ViewableWin viewable[MAX_VIEWABLE_WINDOWS];
    int vc = 0;

    /* Pass 2: chunked GetGeometry + GetProperty(WM_TRANSIENT_FOR) for viewable candidates only. */
    uint8_t detail_req[X11_QUERY_BATCH * 32];
    uint16_t seq_geom[X11_QUERY_BATCH];
    uint16_t seq_trans[X11_QUERY_BATCH];
    for (int base = 0; base < cand_count; base += X11_QUERY_BATCH) {
        int batch = cand_count - base;
        if (batch > X11_QUERY_BATCH) batch = X11_QUERY_BATCH;
        size_t req_pos = 0u;
        for (int j = 0; j < batch; j++) {
            uint8_t *pg = detail_req + req_pos;
            pg[0] = X_OP_GET_GEOMETRY;
            pg[1] = 0u;
            put_u16_le(pg + 2, 2u);
            put_u32_le(pg + 4, cand_win[base + j]);
            seq_geom[j] = x11_next_seq(q);
            req_pos += 8u;

            uint8_t *pt = detail_req + req_pos;
            memset(pt, 0, 24u);
            pt[0] = X_OP_GET_PROPERTY;
            pt[1] = 0u; /* delete = False */
            put_u16_le(pt + 2, 6u);
            put_u32_le(pt + 4, cand_win[base + j]);
            put_u32_le(pt + 8, X_ATOM_WM_TRANSIENT_FOR);
            put_u32_le(pt + 12, X_ATOM_WINDOW);
            put_u32_le(pt + 16, 0u);
            put_u32_le(pt + 20, 1u);
            seq_trans[j] = x11_next_seq(q);
            req_pos += 24u;
        }

        if (stop_requested(stop_fd)) return -1;
        if (write_all_fd(q->fd, detail_req, req_pos) != 0) return -1;

        for (int j = 0; j < batch; j++) {
            if (stop_requested(stop_fd)) return -1;
            uint8_t hdr_geom[32];
            uint8_t hdr_trans[32];
            uint8_t *extra = NULL;
            size_t extra_len = 0u;

            int rc_geom = x11_read_reply(q, seq_geom[j], hdr_geom, NULL, NULL);
            if (rc_geom < 0) return -1;

            int rc_trans = x11_read_reply(q, seq_trans[j], hdr_trans, &extra, &extra_len);
            if (rc_trans < 0) return -1;

            uint32_t trans = 0u;
            if (rc_trans == 1 && hdr_trans[1] == 32u && get_u32_le(hdr_trans + 16) >= 1u &&
                extra != NULL && extra_len >= 4u) {
                trans = get_u32_le(extra);
            }
            free(extra);

            if (rc_geom != 1) continue;
            uint16_t w = get_u16_le(hdr_geom + 16);
            uint16_t h = get_u16_le(hdr_geom + 18);
            if (w <= 1u || h <= 1u) continue;

            viewable[vc].win = cand_win[base + j];
            viewable[vc].transient_for = trans;
            viewable[vc].width = w;
            viewable[vc].height = h;
            viewable[vc].override_redirect = cand_or[base + j];
            viewable[vc].depth = 0;
            vc++;
        }
    }

    if (vc < 2) return 0;

    if (log_stack) {
        char line[512];
        size_t pos = 0;
        int hdr_len = snprintf(line, sizeof(line), "Container 0x%x stack (%d): [", container, vc);
        if (hdr_len > 0) pos = (size_t)hdr_len < sizeof(line) ? (size_t)hdr_len : sizeof(line) - 1u;
        for (int i = 0; i < vc && pos + 4u < sizeof(line); i++) {
            int n = snprintf(
                line + pos,
                sizeof(line) - pos,
                "%s0x%x(%ux%u,t=0x%x)",
                i == 0 ? "" : " ",
                viewable[i].win,
                viewable[i].width,
                viewable[i].height,
                viewable[i].transient_for);
            if (n < 0) break;
            pos += (size_t)n < (sizeof(line) - pos) ? (size_t)n : (sizeof(line) - pos - 1u);
        }
        if (pos + 2u <= sizeof(line)) {
            line[pos++] = ']';
            line[pos] = '\0';
        }
        LOGI("%s", line);
    }

    int raised_any = 0;
    int need_sync = 0;
    if (newly_mapped_win != 0u) {
        int mapped_idx = find_viewable_index(viewable, vc, newly_mapped_win);
        if (mapped_idx >= 0 && viewable[mapped_idx].override_redirect == 0u) {
            if (mapped_idx < vc - 1) {
                if (x11_configure_above(q, newly_mapped_win, 0u) != 0) {
                    return -1;
                }
                ViewableWin moved = viewable[mapped_idx];
                for (int m = mapped_idx; m < vc - 1; m++) {
                    viewable[m] = viewable[m + 1];
                }
                viewable[vc - 1] = moved;
                raised_any = 1;
                LOGI("Raised newly mapped window 0x%x to top in container 0x%x",
                     newly_mapped_win, container);
            }
            if (x11_set_input_focus(q, newly_mapped_win) != 0) {
                return -1;
            }
            need_sync = 1;
        }
    }

    int max_depth = 0;
    for (int i = 0; i < vc; i++) {
        int d = 0;
        uint32_t visited[MAX_CHAIN_DEPTH + 1];
        int visited_cnt = 1;
        visited[0] = viewable[i].win;
        uint32_t cur_owner = viewable[i].transient_for;
        while (cur_owner != 0u && d < MAX_CHAIN_DEPTH) {
            int seen = 0;
            for (int v = 0; v < visited_cnt; v++) {
                if (visited[v] == cur_owner) {
                    seen = 1;
                    break;
                }
            }
            if (seen) {
                d = 0;
                break;
            }
            int owner_idx = find_viewable_index(viewable, vc, cur_owner);
            if (owner_idx < 0) break;
            visited[visited_cnt++] = cur_owner;
            d++;
            cur_owner = viewable[owner_idx].transient_for;
        }
        viewable[i].depth = d;
        if (d > max_depth) max_depth = d;
    }

    int suppress_transient = 0;
    if (newly_mapped_win == 0u && !log_stack && max_depth > 0) {
        pthread_mutex_lock(&g_guard_mu);
        suppress_transient = (monotonic_ms() < g_cycle_suppress_until_ms) ? 1 : 0;
        pthread_mutex_unlock(&g_guard_mu);
    }

    if (max_depth > 0 && !suppress_transient) {
        uint32_t last_raised_transient = 0u;
        uint32_t owner_top_keys[MAX_VIEWABLE_WINDOWS];
        uint32_t owner_top_vals[MAX_VIEWABLE_WINDOWS];
        int owner_top_count = 0;
        for (int d = 1; d <= max_depth; d++) {
            uint32_t tier[MAX_VIEWABLE_WINDOWS];
            int tier_count = 0;
            for (int i = 0; i < vc; i++) {
                if (viewable[i].depth == d) {
                    tier[tier_count++] = viewable[i].win;
                }
            }
            for (int k = 0; k < tier_count; k++) {
                if (stop_requested(stop_fd)) return -1;
                int idx = find_viewable_index(viewable, vc, tier[k]);
                if (idx < 0) continue;
                uint32_t owner_win = viewable[idx].transient_for;
                uint32_t sibling = owner_win;
                int owner_top_slot = -1;
                for (int s = 0; s < owner_top_count; s++) {
                    if (owner_top_keys[s] == owner_win) {
                        sibling = owner_top_vals[s];
                        owner_top_slot = s;
                        break;
                    }
                }
                int sib_idx = find_viewable_index(viewable, vc, sibling);
                if (sib_idx < 0) {
                    sibling = owner_win;
                    sib_idx = find_viewable_index(viewable, vc, owner_win);
                }
                if (sib_idx >= 0 && idx < sib_idx) {
                    if (x11_configure_above(q, viewable[idx].win, sibling) != 0) {
                        return -1;
                    }
                    ViewableWin moved = viewable[idx];
                    for (int m = idx; m < sib_idx; m++) {
                        viewable[m] = viewable[m + 1];
                    }
                    viewable[sib_idx] = moved;
                    raised_any = 1;
                    need_sync = 1;
                    last_raised_transient = moved.win;
                    if (owner_top_slot >= 0) {
                        owner_top_vals[owner_top_slot] = moved.win;
                    } else if (owner_top_count < MAX_VIEWABLE_WINDOWS) {
                        owner_top_keys[owner_top_count] = owner_win;
                        owner_top_vals[owner_top_count] = moved.win;
                        owner_top_count++;
                    }
                    LOGI("Raised transient 0x%x above 0x%x (owner 0x%x) in container 0x%x",
                         moved.win, sibling, owner_win, container);
                } else if (sib_idx >= 0 && idx > sib_idx) {
                    /* Already above sibling: advance top tracker so later siblings stack above it. */
                    if (owner_top_slot >= 0) {
                        owner_top_vals[owner_top_slot] = viewable[idx].win;
                    } else if (owner_top_count < MAX_VIEWABLE_WINDOWS) {
                        owner_top_keys[owner_top_count] = owner_win;
                        owner_top_vals[owner_top_count] = viewable[idx].win;
                        owner_top_count++;
                    }
                }
            }
        }
        if (last_raised_transient != 0u) {
            if (x11_set_input_focus(q, last_raised_transient) != 0) {
                return -1;
            }
            need_sync = 1;
        }
    }

    if (raised_any || need_sync) {
        if (x11_sync(q) != 0) return -1;
    }
    return 0;
}

static void add_dirty_container(
    DirtyContainer *dirty,
    int *dirty_count,
    uint32_t container,
    int saw_map,
    uint32_t newly_mapped_win) {
    if (container == 0u) return;
    for (int i = 0; i < *dirty_count; i++) {
        if (dirty[i].container == container) {
            if (saw_map) dirty[i].saw_map = 1;
            if (newly_mapped_win != 0u) dirty[i].newly_mapped_win = newly_mapped_win;
            return;
        }
    }
    if (*dirty_count < MAX_DIRTY_CONTAINERS) {
        dirty[*dirty_count].container = container;
        dirty[*dirty_count].newly_mapped_win = newly_mapped_win;
        dirty[*dirty_count].saw_map = saw_map;
        (*dirty_count)++;
    }
}

static void subscribe_existing_windows(int ev_fd, X11Conn *q, int stop_fd) {
    (void)x11_select_input_async(ev_fd, q->root_window, X_SUBSTRUCTURE_NOTIFY_MASK);
    uint32_t children[MAX_TREE_CHILDREN];
    uint32_t grand[MAX_TREE_CHILDREN];
    int n_children = 0;
    if (x11_query_tree(q, q->root_window, NULL, children, MAX_TREE_CHILDREN, &n_children) > 0) {
        for (int i = 0; i < n_children; i++) {
            if (stop_requested(stop_fd)) return;
            (void)x11_select_input_async(
                ev_fd, children[i], X_SUBSTRUCTURE_NOTIFY_MASK | X_PROPERTY_CHANGE_MASK);
            int n_grand = 0;
            if (x11_query_tree(q, children[i], NULL, grand, MAX_TREE_CHILDREN, &n_grand) > 0) {
                for (int g = 0; g < n_grand; g++) {
                    if (stop_requested(stop_fd)) return;
                    (void)x11_select_input_async(ev_fd, grand[g], X_PROPERTY_CHANGE_MASK);
                }
            }
        }
    }
}

static int stop_requested(int stop_fd) {
    struct pollfd pfd;
    pfd.fd = stop_fd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    return poll(&pfd, 1, 0) > 0;
}

static void *guard_worker(void *arg) {
    (void)arg;
    char sock_path[sizeof(g_sock_path)];
    int stop_fd;

    pthread_mutex_lock(&g_guard_mu);
    strncpy(sock_path, g_sock_path, sizeof(sock_path) - 1);
    sock_path[sizeof(sock_path) - 1] = '\0';
    stop_fd = g_stop_pipe[0];
    pthread_mutex_unlock(&g_guard_mu);

    int consecutive_failures = 0;
    while (!stop_requested(stop_fd) && consecutive_failures < 40) {
        X11Conn ev_conn = {.fd = -1, .root_window = 0u, .seq = 0u};
        X11Conn q_conn = {.fd = -1, .root_window = 0u, .seq = 0u};

        for (int attempt = 0; attempt < 100; attempt++) {
            if (stop_requested(stop_fd)) break;
            if (x11_connect(sock_path, &ev_conn) == 0) {
                if (x11_connect(sock_path, &q_conn) == 0) break;
                x11_close(&ev_conn);
            }
            struct pollfd sp = {.fd = stop_fd, .events = POLLIN, .revents = 0};
            if (poll(&sp, 1, 100) > 0) break;
        }

        if (stop_requested(stop_fd)) {
            x11_close(&ev_conn);
            x11_close(&q_conn);
            break;
        }

        if (ev_conn.fd < 0 || q_conn.fd < 0) {
            LOGW("Failed to connect X11 transient guard to %s", sock_path);
            x11_close(&ev_conn);
            x11_close(&q_conn);
            consecutive_failures++;
            struct pollfd sp = {.fd = stop_fd, .events = POLLIN, .revents = 0};
            if (poll(&sp, 1, 250) > 0) break;
            continue;
        }

        consecutive_failures = 0;
        x11_set_rcv_timeout(&q_conn, 2000);
        pthread_mutex_lock(&g_guard_mu);
        g_active_ev_fd = ev_conn.fd;
        g_active_q_fd = q_conn.fd;
        pthread_mutex_unlock(&g_guard_mu);

        subscribe_existing_windows(ev_conn.fd, &q_conn, stop_fd);
        if (stop_requested(stop_fd)) {
            pthread_mutex_lock(&g_guard_mu);
            if (g_active_ev_fd == ev_conn.fd) g_active_ev_fd = -1;
            if (g_active_q_fd == q_conn.fd) g_active_q_fd = -1;
            pthread_mutex_unlock(&g_guard_mu);
            x11_close(&ev_conn);
            x11_close(&q_conn);
            break;
        }
        (void)enforce_transient_stacking(&q_conn, q_conn.root_window, 0, 0u, stop_fd);
        LOGI("Transient guard active on %s (root=0x%x)", sock_path, q_conn.root_window);

        int disconnected = 0;
        DirtyContainer pending_dirty[MAX_DIRTY_CONTAINERS];
        int pending_dirty_count = 0;
        uint64_t pending_deadline_ms = 0u;
        while (!stop_requested(stop_fd) && !disconnected) {
            int poll_timeout_ms = -1;
            if (pending_dirty_count > 0) {
                uint64_t now_ms = monotonic_ms();
                if (now_ms >= pending_deadline_ms) {
                    poll_timeout_ms = 0;
                } else {
                    uint64_t rem_ms = pending_deadline_ms - now_ms;
                    poll_timeout_ms = rem_ms > 20u ? 20 : (int)rem_ms;
                }
            }

            struct pollfd pfds[2];
            pfds[0].fd = ev_conn.fd;
            pfds[0].events = POLLIN;
            pfds[0].revents = 0;
            pfds[1].fd = stop_fd;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;

            int pr = poll(pfds, 2, poll_timeout_ms);
            if (pr < 0) {
                if (errno == EINTR) continue;
                disconnected = 1;
                break;
            }
            if ((pfds[1].revents & (POLLIN | POLLERR | POLLHUP)) != 0) break;
            if ((pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) != 0 &&
                (pfds[0].revents & POLLIN) == 0) {
                disconnected = 1;
                break;
            }

            if (pr > 0 && (pfds[0].revents & POLLIN) != 0) {
                int added_non_map = 0;
                for (int ev_budget = 0; ev_budget < 64; ev_budget++) {
                    if (stop_requested(stop_fd)) {
                        disconnected = 1;
                        break;
                    }
                    uint8_t ev[32];
                    if (read_all_fd(ev_conn.fd, ev, sizeof(ev)) != 0) {
                        disconnected = 1;
                        break;
                    }
                    uint8_t ev_type = ev[0] & 0x7Fu;
                    if (ev_type == X_EV_CREATE_NOTIFY) {
                        uint32_t parent = get_u32_le(ev + 4);
                        uint32_t win = get_u32_le(ev + 8);
                        if (parent == q_conn.root_window) {
                            (void)x11_select_input_async(
                                ev_conn.fd, win, X_SUBSTRUCTURE_NOTIFY_MASK | X_PROPERTY_CHANGE_MASK);
                        } else {
                            (void)x11_select_input_async(ev_conn.fd, win, X_PROPERTY_CHANGE_MASK);
                        }
                    } else if (ev_type == X_EV_MAP_NOTIFY) {
                        uint32_t container = get_u32_le(ev + 4);
                        uint32_t mapped_win = get_u32_le(ev + 8);
                        uint8_t override_redirect = ev[12];
                        if (container == q_conn.root_window) {
                            (void)x11_select_input_async(
                                ev_conn.fd, mapped_win, X_SUBSTRUCTURE_NOTIFY_MASK | X_PROPERTY_CHANGE_MASK);
                        } else {
                            (void)x11_select_input_async(ev_conn.fd, mapped_win, X_PROPERTY_CHANGE_MASK);
                        }
                        add_dirty_container(
                            pending_dirty,
                            &pending_dirty_count,
                            container,
                            1,
                            override_redirect == 0u ? mapped_win : 0u);
                    } else if (ev_type == X_EV_CONFIGURE_NOTIFY) {
                        uint32_t container = get_u32_le(ev + 4);
                        add_dirty_container(pending_dirty, &pending_dirty_count, container, 0, 0u);
                        added_non_map = 1;
                    } else if (ev_type == X_EV_PROPERTY_NOTIFY) {
                        uint32_t win = get_u32_le(ev + 4);
                        uint32_t atom = get_u32_le(ev + 8);
                        if (atom == X_ATOM_WM_TRANSIENT_FOR) {
                            uint32_t parent = 0u;
                            if (!stop_requested(stop_fd) &&
                                x11_query_tree(&q_conn, win, &parent, NULL, 0, NULL) > 0 &&
                                parent != 0u) {
                                add_dirty_container(pending_dirty, &pending_dirty_count, parent, 0, 0u);
                                added_non_map = 1;
                            }
                        }
                    }

                    struct pollfd more = {.fd = ev_conn.fd, .events = POLLIN, .revents = 0};
                    if (poll(&more, 1, 0) <= 0) break;
                }
                if (added_non_map && pending_deadline_ms == 0u && pending_dirty_count > 0) {
                    pending_deadline_ms = monotonic_ms() + 20u;
                }
            }

            if (disconnected || stop_requested(stop_fd)) break;
            if (pending_dirty_count > 0) {
                int has_map = 0;
                for (int i = 0; i < pending_dirty_count; i++) {
                    if (pending_dirty[i].saw_map) {
                        has_map = 1;
                        break;
                    }
                }
                if (has_map || monotonic_ms() >= pending_deadline_ms) {
                    for (int i = 0; i < pending_dirty_count; i++) {
                        if (stop_requested(stop_fd) ||
                            enforce_transient_stacking(
                                &q_conn,
                                pending_dirty[i].container,
                                pending_dirty[i].saw_map,
                                pending_dirty[i].newly_mapped_win,
                                stop_fd) != 0) {
                            disconnected = 1;
                            break;
                        }
                    }
                    pending_dirty_count = 0;
                    pending_deadline_ms = 0u;
                }
            }
        }

        pthread_mutex_lock(&g_guard_mu);
        if (g_active_ev_fd == ev_conn.fd) g_active_ev_fd = -1;
        if (g_active_q_fd == q_conn.fd) g_active_q_fd = -1;
        pthread_mutex_unlock(&g_guard_mu);
        x11_close(&ev_conn);
        x11_close(&q_conn);
        if (disconnected && !stop_requested(stop_fd)) {
            consecutive_failures++;
            LOGW("Transient guard disconnected; retrying (%d/40)", consecutive_failures);
            struct pollfd sp = {.fd = stop_fd, .events = POLLIN, .revents = 0};
            if (poll(&sp, 1, 250) > 0) break;
        }
    }
    return NULL;
}

static void stop_guard_locked(void) {
    while (g_guard_stopping) {
        pthread_cond_wait(&g_guard_cond, &g_guard_mu);
    }
    if (!g_guard_running) return;
    g_guard_stopping = 1;
    if (g_stop_pipe[1] >= 0) {
        uint8_t byte = 1u;
        ssize_t unused = write(g_stop_pipe[1], &byte, 1u);
        (void)unused;
    }
    /* Wake any blocked X11 recv()/send() immediately so stop() returns in <10 ms. */
    if (g_active_q_fd >= 0) shutdown(g_active_q_fd, SHUT_RDWR);
    if (g_active_ev_fd >= 0) shutdown(g_active_ev_fd, SHUT_RDWR);
    pthread_t th = g_guard_thread;
    g_guard_running = 0;
    pthread_mutex_unlock(&g_guard_mu);
    pthread_join(th, NULL);
    pthread_mutex_lock(&g_guard_mu);
    if (g_stop_pipe[0] >= 0) {
        close(g_stop_pipe[0]);
        g_stop_pipe[0] = -1;
    }
    if (g_stop_pipe[1] >= 0) {
        close(g_stop_pipe[1]);
        g_stop_pipe[1] = -1;
    }
    g_guard_stopping = 0;
    pthread_cond_broadcast(&g_guard_cond);
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_x11_NativeX11WindowGuard_nativeStartGuard(
    JNIEnv *env,
    jclass clazz,
    jstring j_sock_path) {
    (void)clazz;
    if (j_sock_path == NULL) return;
    const char *sock_path = (*env)->GetStringUTFChars(env, j_sock_path, NULL);
    if (sock_path == NULL) return;

    pthread_mutex_lock(&g_guard_mu);
    stop_guard_locked();
    if (strlen(sock_path) < sizeof(g_sock_path) && pipe2(g_stop_pipe, O_NONBLOCK | O_CLOEXEC) == 0) {
        strncpy(g_sock_path, sock_path, sizeof(g_sock_path) - 1);
        g_sock_path[sizeof(g_sock_path) - 1] = '\0';
        if (pthread_create(&g_guard_thread, NULL, guard_worker, NULL) == 0) {
            g_guard_running = 1;
        } else {
            close(g_stop_pipe[0]);
            close(g_stop_pipe[1]);
            g_stop_pipe[0] = -1;
            g_stop_pipe[1] = -1;
        }
    }
    pthread_mutex_unlock(&g_guard_mu);
    (*env)->ReleaseStringUTFChars(env, j_sock_path, sock_path);
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_x11_NativeX11WindowGuard_nativeStopGuard(
    JNIEnv *env,
    jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_guard_mu);
    stop_guard_locked();
    pthread_mutex_unlock(&g_guard_mu);
}

JNIEXPORT jboolean JNICALL
Java_io_github_trespssr_vagwine_x11_NativeX11WindowGuard_nativeCycleTopWindow(
    JNIEnv *env,
    jclass clazz,
    jstring j_sock_path) {
    (void)clazz;
    if (j_sock_path == NULL) return JNI_FALSE;
    const char *sock_path = (*env)->GetStringUTFChars(env, j_sock_path, NULL);
    if (sock_path == NULL) return JNI_FALSE;

    X11Conn q = {.fd = -1, .root_window = 0u, .seq = 0u};
    int conn_rc = x11_connect(sock_path, &q);
    (*env)->ReleaseStringUTFChars(env, j_sock_path, sock_path);
    if (conn_rc != 0) return JNI_FALSE;

    uint32_t container = q.root_window;
    uint32_t root_children[MAX_TREE_CHILDREN];
    int n_root = 0;
    uint32_t viewable_wins[MAX_VIEWABLE_WINDOWS];
    int vc = 0;

    if (x11_query_tree(&q, q.root_window, NULL, root_children, MAX_TREE_CHILDREN, &n_root) > 0) {
        for (int i = 0; i < n_root && vc < MAX_VIEWABLE_WINDOWS; i++) {
            if (x11_is_viewable_nonzero_ex(&q, root_children[i], 1, NULL, NULL, NULL) > 0) {
                viewable_wins[vc++] = root_children[i];
            }
        }
        /* If root has a single virtual-desktop container holding >= 2 viewable windows, cycle inside it. */
        if (vc == 1) {
            uint32_t desk = viewable_wins[0];
            uint32_t desk_children[MAX_TREE_CHILDREN];
            int n_desk = 0;
            uint32_t desk_viewable[MAX_VIEWABLE_WINDOWS];
            int dvc = 0;
            if (x11_query_tree(&q, desk, NULL, desk_children, MAX_TREE_CHILDREN, &n_desk) > 0) {
                for (int i = 0; i < n_desk && dvc < MAX_VIEWABLE_WINDOWS; i++) {
                    if (x11_is_viewable_nonzero_ex(&q, desk_children[i], 1, NULL, NULL, NULL) > 0) {
                        desk_viewable[dvc++] = desk_children[i];
                    }
                }
                if (dvc >= 2) {
                    container = desk;
                    memcpy(viewable_wins, desk_viewable, (size_t)dvc * sizeof(uint32_t));
                    vc = dvc;
                }
            }
        }
    }

    jboolean result = JNI_FALSE;
    if (vc >= 2) {
        uint32_t bottom_win = viewable_wins[0];
        pthread_mutex_lock(&g_guard_mu);
        uint64_t prev_suppress = g_cycle_suppress_until_ms;
        g_cycle_suppress_until_ms = monotonic_ms() + 1200u;
        pthread_mutex_unlock(&g_guard_mu);
        if (x11_configure_above(&q, bottom_win, 0u) == 0 &&
            x11_set_input_focus(&q, bottom_win) == 0 &&
            x11_sync(&q) == 0) {
            LOGI("Cycled bottom window 0x%x to top in container 0x%x", bottom_win, container);
            result = JNI_TRUE;
        } else {
            pthread_mutex_lock(&g_guard_mu);
            g_cycle_suppress_until_ms = prev_suppress;
            pthread_mutex_unlock(&g_guard_mu);
        }
    }

    x11_close(&q);
    return result;
}
