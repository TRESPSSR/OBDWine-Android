#include <errno.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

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

static uint32_t mask_shift(uint32_t mask) {
    if (mask == 0u) return 0u;
    uint32_t s = 0u;
    while ((mask & 1u) == 0u) {
        mask >>= 1u;
        s++;
    }
    return s;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_x11_NativeX11Wallpaper_nativeSetRootWallpaper(
    JNIEnv *env,
    jclass clazz,
    jstring j_sock_path,
    jint width,
    jint height,
    jintArray j_argb_pixels,
    jint prev_pixmap_id) {
    (void)clazz;
    if (j_sock_path == NULL || j_argb_pixels == NULL || width <= 0 || height <= 0 ||
        width > 65535 || height > 65535) {
        return 0;
    }

    uint64_t expected_count = (uint64_t)(uint32_t)width * (uint64_t)(uint32_t)height;
    jsize arr_len = (*env)->GetArrayLength(env, j_argb_pixels);
    if (arr_len < 0 || (uint64_t)(uint32_t)arr_len < expected_count) {
        return 0;
    }

    const char *sock_path = (*env)->GetStringUTFChars(env, j_sock_path, NULL);
    if (sock_path == NULL) return 0;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        (*env)->ReleaseStringUTFChars(env, j_sock_path, sock_path);
        return 0;
    }

    struct timeval tv;
    tv.tv_sec = 2;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        close(fd);
        (*env)->ReleaseStringUTFChars(env, j_sock_path, sock_path);
        return 0;
    }
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);
    int conn_rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    (*env)->ReleaseStringUTFChars(env, j_sock_path, sock_path);
    if (conn_rc != 0) {
        close(fd);
        return 0;
    }

    /* X11 little-endian ClientPrefix setup message (12 bytes). */
    uint8_t setup_req[12];
    memset(setup_req, 0, sizeof(setup_req));
    setup_req[0] = 'l';
    put_u16_le(setup_req + 2, 11);
    put_u16_le(setup_req + 4, 0);
    if (write_all_fd(fd, setup_req, sizeof(setup_req)) != 0) {
        close(fd);
        return 0;
    }

    uint8_t setup_hdr[8];
    if (read_all_fd(fd, setup_hdr, sizeof(setup_hdr)) != 0 || setup_hdr[0] != 1) {
        close(fd);
        return 0;
    }
    uint16_t extra_words = get_u16_le(setup_hdr + 6);
    size_t payload_len = (size_t)extra_words * 4u;
    if (payload_len < 72u || payload_len > 1048576u) {
        close(fd);
        return 0;
    }

    uint8_t *payload = (uint8_t *)malloc(payload_len);
    if (payload == NULL) {
        close(fd);
        return 0;
    }
    if (read_all_fd(fd, payload, payload_len) != 0) {
        free(payload);
        close(fd);
        return 0;
    }

    uint32_t res_id_base = get_u32_le(payload + 4);
    uint16_t vendor_len = get_u16_le(payload + 16);
    uint16_t max_req_words = get_u16_le(payload + 18);
    uint8_t num_screens = payload[20];
    uint8_t num_formats = payload[21];

    size_t formats_off = 32u + (((size_t)vendor_len + 3u) & ~3u);
    size_t screens_off = formats_off + ((size_t)num_formats * 8u);
    if (num_screens < 1u || screens_off + 40u > payload_len) {
        free(payload);
        close(fd);
        return 0;
    }

    const uint8_t *scr = payload + screens_off;
    uint32_t root_window = get_u32_le(scr + 0);
    uint32_t root_visual = get_u32_le(scr + 32);
    uint8_t root_depth = scr[38];
    uint8_t allowed_depths_len = scr[39];

    uint8_t root_bpp = 32u;
    for (uint8_t i = 0; i < num_formats; i++) {
        size_t off = formats_off + (size_t)i * 8u;
        if (off + 8u <= payload_len && payload[off] == root_depth) {
            root_bpp = payload[off + 1];
            break;
        }
    }

    uint32_t red_mask = 0x00FF0000u;
    uint32_t green_mask = 0x0000FF00u;
    uint32_t blue_mask = 0x000000FFu;
    size_t cur = screens_off + 40u;
    int found_visual = 0;
    for (uint8_t d = 0; d < allowed_depths_len && !found_visual; d++) {
        if (cur + 8u > payload_len) break;
        uint16_t visuals_len = get_u16_le(payload + cur + 2);
        cur += 8u;
        for (uint16_t v = 0; v < visuals_len; v++) {
            if (cur + 24u > payload_len) break;
            if (get_u32_le(payload + cur) == root_visual) {
                red_mask = get_u32_le(payload + cur + 8);
                green_mask = get_u32_le(payload + cur + 12);
                blue_mask = get_u32_le(payload + cur + 16);
                found_visual = 1;
                break;
            }
            cur += 24u;
        }
    }
    free(payload);

    if (root_bpp != 32u && root_bpp != 24u) {
        close(fd);
        return 0;
    }

    uint16_t seq = 0u;
    uint32_t pixmap_id = res_id_base | 1u;
    uint32_t gc_id = res_id_base | 2u;

    /* CreatePixmap (16 bytes) + CreateGC (16 bytes) */
    uint8_t setup_objs[32];
    setup_objs[0] = 53; /* CreatePixmap */
    setup_objs[1] = root_depth;
    put_u16_le(setup_objs + 2, 4);
    put_u32_le(setup_objs + 4, pixmap_id);
    put_u32_le(setup_objs + 8, root_window);
    put_u16_le(setup_objs + 12, (uint16_t)width);
    put_u16_le(setup_objs + 14, (uint16_t)height);
    seq++;

    setup_objs[16] = 55; /* CreateGC */
    setup_objs[17] = 0;
    put_u16_le(setup_objs + 18, 4);
    put_u32_le(setup_objs + 20, gc_id);
    put_u32_le(setup_objs + 24, pixmap_id);
    put_u32_le(setup_objs + 28, 0u);
    seq++;
    if (write_all_fd(fd, setup_objs, sizeof(setup_objs)) != 0) {
        close(fd);
        return 0;
    }

    jint *pixels = (*env)->GetIntArrayElements(env, j_argb_pixels, NULL);
    if (pixels == NULL) {
        close(fd);
        return 0;
    }

    size_t bpp_bytes = (size_t)root_bpp / 8u;
    size_t row_bytes = ((size_t)width * bpp_bytes + 3u) & ~3u;
    size_t max_req_bytes = (size_t)max_req_words * 4u;
    if (max_req_bytes < 4096u) max_req_bytes = 4096u;
    size_t avail_data_bytes = max_req_bytes - 28u;
    if (avail_data_bytes > 65536u) avail_data_bytes = 65536u;
    size_t rows_per_chunk = avail_data_bytes / row_bytes;
    if (rows_per_chunk < 1u) rows_per_chunk = 1u;
    if (24u + (rows_per_chunk * row_bytes) > max_req_bytes) {
        rows_per_chunk = (max_req_bytes - 24u) / row_bytes;
    }
    if (rows_per_chunk < 1u) {
        (*env)->ReleaseIntArrayElements(env, j_argb_pixels, pixels, JNI_ABORT);
        close(fd);
        return 0;
    }

    size_t max_chunk_padded = (24u + rows_per_chunk * row_bytes + 3u) & ~3u;
    uint8_t *chunk_buf = (uint8_t *)malloc(max_chunk_padded);
    if (chunk_buf == NULL) {
        (*env)->ReleaseIntArrayElements(env, j_argb_pixels, pixels, JNI_ABORT);
        close(fd);
        return 0;
    }

    uint32_t r_shift = mask_shift(red_mask);
    uint32_t g_shift = mask_shift(green_mask);
    uint32_t b_shift = mask_shift(blue_mask);
    int identity_xrgb = (red_mask == 0x00FF0000u && green_mask == 0x0000FF00u && blue_mask == 0x000000FFu);

    int write_ok = 1;
    for (int y = 0; y < height && write_ok; y += (int)rows_per_chunk) {
        int chunk_rows = height - y;
        if (chunk_rows > (int)rows_per_chunk) chunk_rows = (int)rows_per_chunk;

        size_t raw_bytes = (size_t)chunk_rows * row_bytes;
        size_t req_bytes = (24u + raw_bytes + 3u) & ~3u;
        memset(chunk_buf, 0, 24u);
        if (req_bytes > 24u + raw_bytes) {
            memset(chunk_buf + 24u + raw_bytes, 0, req_bytes - (24u + raw_bytes));
        }

        chunk_buf[0] = 72; /* PutImage */
        chunk_buf[1] = 2;  /* ZPixmap */
        put_u16_le(chunk_buf + 2, (uint16_t)(req_bytes / 4u));
        put_u32_le(chunk_buf + 4, pixmap_id);
        put_u32_le(chunk_buf + 8, gc_id);
        put_u16_le(chunk_buf + 12, (uint16_t)width);
        put_u16_le(chunk_buf + 14, (uint16_t)chunk_rows);
        put_u16_le(chunk_buf + 16, 0);
        put_u16_le(chunk_buf + 18, (uint16_t)y);
        chunk_buf[20] = 0; /* left_pad */
        chunk_buf[21] = root_depth;

        uint8_t *dst = chunk_buf + 24u;
        const jint *src = pixels + ((size_t)y * (size_t)width);
        size_t count = (size_t)chunk_rows * (size_t)width;
        if (root_bpp == 32u) {
            if (identity_xrgb) {
                for (size_t i = 0; i < count; i++) {
                    uint32_t px = (uint32_t)src[i] & 0x00FFFFFFu;
                    put_u32_le(dst + i * 4u, px);
                }
            } else {
                for (size_t i = 0; i < count; i++) {
                    uint32_t argb = (uint32_t)src[i];
                    uint32_t r = (argb >> 16) & 0xFFu;
                    uint32_t g = (argb >> 8) & 0xFFu;
                    uint32_t b = argb & 0xFFu;
                    uint32_t px = ((r << r_shift) & red_mask) |
                                  ((g << g_shift) & green_mask) |
                                  ((b << b_shift) & blue_mask);
                    put_u32_le(dst + i * 4u, px);
                }
            }
        } else {
            for (int row = 0; row < chunk_rows; row++) {
                uint8_t *dst_row = dst + ((size_t)row * row_bytes);
                const jint *src_row = src + ((size_t)row * (size_t)width);
                size_t raw_row = (size_t)width * 3u;
                if (row_bytes > raw_row) {
                    memset(dst_row + raw_row, 0, row_bytes - raw_row);
                }
                for (int col = 0; col < width; col++) {
                    uint32_t argb = (uint32_t)src_row[col];
                    dst_row[(size_t)col * 3u + 0u] = (uint8_t)(argb & 0xFFu);
                    dst_row[(size_t)col * 3u + 1u] = (uint8_t)((argb >> 8) & 0xFFu);
                    dst_row[(size_t)col * 3u + 2u] = (uint8_t)((argb >> 16) & 0xFFu);
                }
            }
        }

        if (write_all_fd(fd, chunk_buf, req_bytes) != 0) {
            write_ok = 0;
        } else {
            seq++;
        }
    }

    free(chunk_buf);
    (*env)->ReleaseIntArrayElements(env, j_argb_pixels, pixels, JNI_ABORT);

    if (!write_ok) {
        close(fd);
        return 0;
    }

    /* Phase A: FreeGC(8) + ChangeWindowAttributes(16) + ClearArea(16) + GetInputFocus(4) */
    uint8_t finish_reqs[44];
    memset(finish_reqs, 0, sizeof(finish_reqs));

    finish_reqs[0] = 60; /* FreeGC */
    put_u16_le(finish_reqs + 2, 2);
    put_u32_le(finish_reqs + 4, gc_id);

    finish_reqs[8] = 2; /* ChangeWindowAttributes */
    put_u16_le(finish_reqs + 10, 4);
    put_u32_le(finish_reqs + 12, root_window);
    put_u32_le(finish_reqs + 16, 1u); /* CWBackPixmap */
    put_u32_le(finish_reqs + 20, pixmap_id);

    finish_reqs[24] = 61; /* ClearArea */
    finish_reqs[25] = 0;  /* exposures=false */
    put_u16_le(finish_reqs + 26, 4);
    put_u32_le(finish_reqs + 28, root_window);

    finish_reqs[40] = 43; /* GetInputFocus (sync before RetainPermanent) */
    put_u16_le(finish_reqs + 42, 1);

    uint16_t sync_seq = (uint16_t)(seq + 4u); /* FreeGC + ChangeWin + ClearArea + GetInputFocus */

    if (write_all_fd(fd, finish_reqs, sizeof(finish_reqs)) != 0) {
        close(fd);
        return 0;
    }

    int sync_ok = 0;
    for (int pkt_i = 0; pkt_i < 64; pkt_i++) {
        uint8_t pkt[32];
        if (read_all_fd(fd, pkt, sizeof(pkt)) != 0) {
            sync_ok = 0;
            break;
        }
        uint8_t pkt_type = pkt[0];
        uint16_t pkt_seq = get_u16_le(pkt + 2);
        if (pkt_type == 0u) {
            sync_ok = 0;
            break;
        }
        if (pkt_type == 1u) {
            uint32_t extra_words = get_u32_le(pkt + 4);
            size_t rem = (size_t)extra_words * 4u;
            uint8_t scratch[256];
            int drain_ok = 1;
            while (rem > 0u) {
                size_t chunk = rem < sizeof(scratch) ? rem : sizeof(scratch);
                if (read_all_fd(fd, scratch, chunk) != 0) {
                    drain_ok = 0;
                    break;
                }
                rem -= chunk;
            }
            if (!drain_ok) {
                sync_ok = 0;
                break;
            }
            if (pkt_seq == sync_seq) {
                sync_ok = 1;
                break;
            }
        }
    }

    if (sync_ok) {
        /* Phase B: RetainPermanent only after zero X11 errors, then KillClient previous retained slot. */
        uint8_t retain_reqs[16];
        memset(retain_reqs, 0, sizeof(retain_reqs));
        size_t req_len = 0u;
        uint16_t b_seq = sync_seq;

        retain_reqs[req_len + 0] = 112; /* SetCloseDownMode */
        retain_reqs[req_len + 1] = 1;   /* RetainPermanent */
        put_u16_le(retain_reqs + req_len + 2, 1);
        req_len += 4u;
        b_seq++;

        uint16_t kill_seq = 0u;
        if (prev_pixmap_id != 0 && (uint32_t)prev_pixmap_id != pixmap_id) {
            retain_reqs[req_len + 0] = 113; /* KillClient */
            retain_reqs[req_len + 1] = 0;
            put_u16_le(retain_reqs + req_len + 2, 2);
            put_u32_le(retain_reqs + req_len + 4, (uint32_t)prev_pixmap_id);
            req_len += 8u;
            kill_seq = (uint16_t)(++b_seq);
        }

        retain_reqs[req_len + 0] = 43; /* GetInputFocus (sync) */
        put_u16_le(retain_reqs + req_len + 2, 1);
        req_len += 4u;
        uint16_t retain_seq = (uint16_t)(++b_seq);

        sync_ok = 0;
        if (write_all_fd(fd, retain_reqs, req_len) == 0) {
            for (int pkt_i = 0; pkt_i < 16; pkt_i++) {
                uint8_t pkt[32];
                if (read_all_fd(fd, pkt, sizeof(pkt)) != 0) {
                    sync_ok = 0;
                    break;
                }
                uint8_t pkt_type = pkt[0];
                uint16_t pkt_seq = get_u16_le(pkt + 2);
                if (pkt_type == 0u) {
                    if (kill_seq != 0u && pkt_seq == kill_seq) {
                        /* Stale prev_pixmap_id BadValue is expected if the old client already exited. */
                        continue;
                    }
                    sync_ok = 0;
                    break;
                }
                if (pkt_type == 1u) {
                    uint32_t extra_words = get_u32_le(pkt + 4);
                    size_t rem = (size_t)extra_words * 4u;
                    uint8_t scratch[256];
                    int drain_ok = 1;
                    while (rem > 0u) {
                        size_t chunk = rem < sizeof(scratch) ? rem : sizeof(scratch);
                        if (read_all_fd(fd, scratch, chunk) != 0) {
                            drain_ok = 0;
                            break;
                        }
                        rem -= chunk;
                    }
                    if (!drain_ok) {
                        sync_ok = 0;
                        break;
                    }
                    if (pkt_seq == retain_seq) {
                        sync_ok = 1;
                        break;
                    }
                }
            }
        }
    }
    close(fd);
    return sync_ok ? (jint)pixmap_id : 0;
}
