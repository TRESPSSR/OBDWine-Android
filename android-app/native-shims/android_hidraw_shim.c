#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/hidraw.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <unistd.h>

#define OP_GET_INFO    1
#define OP_GET_RDESC   2
#define OP_GET_NAME    3
#define OP_WRITE_OUT   4
#define OP_SET_FEATURE 5
#define OP_GET_FEATURE 6

#define MAX_HID_FDS 64
#define MAX_DIR_TRACK 32

typedef struct {
    int in_use;
    int data_fd;
    int ctrl_fd;
} hid_fd_entry_t;

typedef struct {
    int in_use;
    DIR *dirp;
    int saw_real_hidraw0;
    int emitted_hidraw0;
    struct dirent synth_d32;
    struct dirent64 synth_d64;
} dir_track_entry_t;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static hid_fd_entry_t g_hid_fds[MAX_HID_FDS];
static dir_track_entry_t g_dirs[MAX_DIR_TRACK];

#define FAST_FD_LIMIT 4096
static volatile int g_active_hid_count = 0;
static volatile int g_active_dir_count = 0;
static volatile int g_fd_ctrl_plus1[FAST_FD_LIMIT];

static void hidraw_atfork_child(void) {
    pthread_mutex_init(&g_lock, NULL);
}

static volatile int g_reals_inited = 0;
static int (*real_open)(const char *, int, ...) = NULL;
static int (*real_open64)(const char *, int, ...) = NULL;
static int (*real_openat)(int, const char *, int, ...) = NULL;
static int (*real_openat64)(int, const char *, int, ...) = NULL;
static int (*real_close)(int) = NULL;
static ssize_t (*real_read)(int, void *, size_t) = NULL;
static ssize_t (*real_write)(int, const void *, size_t) = NULL;
static int (*real_ioctl)(int, unsigned long, ...) = NULL;
static DIR *(*real_opendir)(const char *) = NULL;
static struct dirent *(*real_readdir)(DIR *) = NULL;
static struct dirent64 *(*real_readdir64)(DIR *) = NULL;
static int (*real_closedir)(DIR *) = NULL;
static int (*real_access)(const char *, int) = NULL;
static int (*real_stat)(const char *, struct stat *) = NULL;
static int (*real_lstat)(const char *, struct stat *) = NULL;
static int (*real_stat64)(const char *, struct stat64 *) = NULL;
static int (*real_lstat64)(const char *, struct stat64 *) = NULL;
static int (*real_fstat)(int, struct stat *) = NULL;
static int (*real_fstatat)(int, const char *, struct stat *, int) = NULL;
static int (*real_fstatat64)(int, const char *, struct stat64 *, int) = NULL;
static int (*real___fxstat)(int, int, struct stat *) = NULL;
static int (*real___xstat)(int, const char *, struct stat *) = NULL;
static int (*real___lxstat)(int, const char *, struct stat *) = NULL;
static int (*real___xstat64)(int, const char *, struct stat64 *) = NULL;
static int (*real___lxstat64)(int, const char *, struct stat64 *) = NULL;
static int (*real_mkdir)(const char *, mode_t) = NULL;
static int (*real_mkdirat)(int, const char *, mode_t) = NULL;
static int (*real_unlink)(const char *) = NULL;
static int (*real_unlinkat)(int, const char *, int) = NULL;
static int (*real_rmdir)(const char *) = NULL;
static int (*real_chdir)(const char *) = NULL;
static int (*real_chmod)(const char *, mode_t) = NULL;
static int (*real_rename)(const char *, const char *) = NULL;
static int (*real_symlink)(const char *, const char *) = NULL;
static char *(*real_realpath)(const char *, char *) = NULL;
static FILE *(*real_fopen)(const char *, const char *) = NULL;
static FILE *(*real_fopen64)(const char *, const char *) = NULL;
static int (*real_shm_open)(const char *, int, mode_t) = NULL;
static int (*real_shm_unlink)(const char *) = NULL;
static int (*real_connect)(int, const struct sockaddr *, socklen_t) = NULL;
static int (*real_bind)(int, const struct sockaddr *, socklen_t) = NULL;

__attribute__((constructor))
static void init_reals(void) {
    if (__builtin_expect(__atomic_load_n(&g_reals_inited, __ATOMIC_ACQUIRE) != 0, 1)) return;
    pthread_atfork(NULL, NULL, hidraw_atfork_child);
    real_open = dlsym(RTLD_NEXT, "open");
    real_open64 = dlsym(RTLD_NEXT, "open64");
    real_openat = dlsym(RTLD_NEXT, "openat");
    real_openat64 = dlsym(RTLD_NEXT, "openat64");
    real_close = dlsym(RTLD_NEXT, "close");
    real_read = dlsym(RTLD_NEXT, "read");
    real_write = dlsym(RTLD_NEXT, "write");
    real_ioctl = dlsym(RTLD_NEXT, "ioctl");
    real_opendir = dlsym(RTLD_NEXT, "opendir");
    real_readdir = dlsym(RTLD_NEXT, "readdir");
    real_readdir64 = dlsym(RTLD_NEXT, "readdir64");
    real_closedir = dlsym(RTLD_NEXT, "closedir");
    real_access = dlsym(RTLD_NEXT, "access");
    real_stat = dlsym(RTLD_NEXT, "stat");
    real_lstat = dlsym(RTLD_NEXT, "lstat");
    real_stat64 = dlsym(RTLD_NEXT, "stat64");
    real_lstat64 = dlsym(RTLD_NEXT, "lstat64");
    real_fstat = dlsym(RTLD_NEXT, "fstat");
    real_fstatat = dlsym(RTLD_NEXT, "fstatat");
    real_fstatat64 = dlsym(RTLD_NEXT, "fstatat64");
    real___fxstat = dlsym(RTLD_NEXT, "__fxstat");
    real___xstat = dlsym(RTLD_NEXT, "__xstat");
    real___lxstat = dlsym(RTLD_NEXT, "__lxstat");
    real___xstat64 = dlsym(RTLD_NEXT, "__xstat64");
    real___lxstat64 = dlsym(RTLD_NEXT, "__lxstat64");
    real_mkdir = dlsym(RTLD_NEXT, "mkdir");
    real_mkdirat = dlsym(RTLD_NEXT, "mkdirat");
    real_unlink = dlsym(RTLD_NEXT, "unlink");
    real_unlinkat = dlsym(RTLD_NEXT, "unlinkat");
    real_rmdir = dlsym(RTLD_NEXT, "rmdir");
    real_chdir = dlsym(RTLD_NEXT, "chdir");
    real_chmod = dlsym(RTLD_NEXT, "chmod");
    real_rename = dlsym(RTLD_NEXT, "rename");
    real_symlink = dlsym(RTLD_NEXT, "symlink");
    real_realpath = dlsym(RTLD_NEXT, "realpath");
    real_fopen = dlsym(RTLD_NEXT, "fopen");
    real_fopen64 = dlsym(RTLD_NEXT, "fopen64");
    real_shm_open = dlsym(RTLD_NEXT, "shm_open");
    real_shm_unlink = dlsym(RTLD_NEXT, "shm_unlink");
    real_connect = dlsym(RTLD_NEXT, "connect");
    real_bind = dlsym(RTLD_NEXT, "bind");
    __atomic_store_n(&g_reals_inited, 1, __ATOMIC_RELEASE);
}

static const char *get_hid_sock(void) {
    const char *s = getenv("VAGWINE_HID_SOCK");
    return (s != NULL && s[0] != '\0') ? s : NULL;
}

static const char *remap_path(const char *path, char *buf, size_t buflen) {
    if (!path) return NULL;
    const char *x11 = getenv("VAGWINE_X11_DIR");
    const char *tmp = getenv("VAGWINE_TMPDIR");
    const char *rootfs = getenv("VAGWINE_ROOTFS");

    if (x11 && *x11) {
        if (strcmp(path, "/tmp/.X11-unix") == 0) {
            snprintf(buf, buflen, "%s", x11);
            return buf;
        }
        if (strncmp(path, "/tmp/.X11-unix/", 15) == 0) {
            snprintf(buf, buflen, "%s/%s", x11, path + 15);
            return buf;
        }
    }
    if (tmp && *tmp) {
        if (strcmp(path, "/tmp") == 0) {
            snprintf(buf, buflen, "%s", tmp);
            return buf;
        }
        if (strncmp(path, "/tmp/", 5) == 0) {
            snprintf(buf, buflen, "%s/%s", tmp, path + 5);
            return buf;
        }
        if (strcmp(path, "/dev/shm") == 0) {
            snprintf(buf, buflen, "%s/shm", tmp);
            return buf;
        }
        if (strncmp(path, "/dev/shm/", 9) == 0) {
            snprintf(buf, buflen, "%s/shm/%s", tmp, path + 9);
            return buf;
        }
    }
    if (rootfs && *rootfs) {
        if (strcmp(path, "/etc/resolv.conf") == 0 ||
            strcmp(path, "/etc/hosts") == 0 ||
            strcmp(path, "/etc/nsswitch.conf") == 0 ||
            strcmp(path, "/etc/fonts") == 0 || strncmp(path, "/etc/fonts/", 11) == 0 ||
            strcmp(path, "/usr/share/fonts") == 0 || strncmp(path, "/usr/share/fonts/", 17) == 0 ||
            strcmp(path, "/usr/share/X11") == 0 || strncmp(path, "/usr/share/X11/", 15) == 0 ||
            strcmp(path, "/usr/lib/locale") == 0 || strncmp(path, "/usr/lib/locale/", 16) == 0 ||
            strcmp(path, "/usr/lib/aarch64-linux-gnu/gconv") == 0 || strncmp(path, "/usr/lib/aarch64-linux-gnu/gconv/", 33) == 0 ||
            strcmp(path, "/etc/ssl") == 0 || strncmp(path, "/etc/ssl/", 9) == 0) {
            snprintf(buf, buflen, "%s%s", rootfs, path);
            return buf;
        }
    }
    return path;
}

static int is_virtual_hidraw_path(const char *path) {
    if (!path || !get_hid_sock()) return 0;
    return strcmp(path, "/dev/hidraw0") == 0;
}

static int read_exact_fd(int fd, void *buf, size_t len) {
    init_reals();
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = real_read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
                if (poll(&pfd, 1, 1000) > 0) continue;
            }
            return -1;
        }
        if (n == 0) {
            errno = EPIPE;
            return -1;
        }
        got += (size_t)n;
    }
    return 0;
}

static int write_all_fd(int fd, const void *buf, size_t len) {
    init_reals();
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = real_write(fd, p + sent, len - sent);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        sent += (size_t)n;
    }
    return 0;
}

static int connect_broker_channel(char role_byte) {
    init_reals();
    const char *sock_path = get_hid_sock();
    if (!sock_path) {
        errno = ENOENT;
        return -1;
    }
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (real_connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int saved = errno;
        real_close(fd);
        errno = saved;
        return -1;
    }
    if (write_all_fd(fd, &role_byte, 1) != 0) {
        int saved = errno;
        real_close(fd);
        errno = saved;
        return -1;
    }
    char ack = 0;
    if (read_exact_fd(fd, &ack, 1) != 0 || ack != 'K') {
        real_close(fd);
        errno = EIO;
        return -1;
    }
    return fd;
}

static int find_ctrl_fd_locked(int data_fd) {
    for (int i = 0; i < MAX_HID_FDS; i++) {
        if (g_hid_fds[i].in_use && g_hid_fds[i].data_fd == data_fd) {
            return g_hid_fds[i].ctrl_fd;
        }
    }
    return -1;
}

static int lookup_ctrl_fd(int data_fd) {
    if (__builtin_expect(__atomic_load_n(&g_active_hid_count, __ATOMIC_ACQUIRE) == 0, 1)) {
        return -1;
    }
    if (data_fd >= 0 && data_fd < FAST_FD_LIMIT) {
        return __atomic_load_n(&g_fd_ctrl_plus1[data_fd], __ATOMIC_ACQUIRE) - 1;
    }
    pthread_mutex_lock(&g_lock);
    int ctrl = find_ctrl_fd_locked(data_fd);
    pthread_mutex_unlock(&g_lock);
    return ctrl;
}

static int rpc_call(
    int ctrl_fd,
    uint8_t op,
    uint32_t arg_or_len,
    const uint8_t *req_payload,
    uint32_t req_len,
    int32_t *out_status,
    uint8_t *resp_payload,
    uint32_t max_resp,
    uint32_t *out_resp_len
) {
    uint8_t hdr[5];
    hdr[0] = op;
    hdr[1] = (uint8_t)(arg_or_len & 0xFF);
    hdr[2] = (uint8_t)((arg_or_len >> 8) & 0xFF);
    hdr[3] = (uint8_t)((arg_or_len >> 16) & 0xFF);
    hdr[4] = (uint8_t)((arg_or_len >> 24) & 0xFF);

    if (write_all_fd(ctrl_fd, hdr, sizeof(hdr)) != 0) return -1;
    if (req_len > 0 && req_payload != NULL) {
        if (write_all_fd(ctrl_fd, req_payload, req_len) != 0) return -1;
    }

    uint8_t rhdr[8];
    if (read_exact_fd(ctrl_fd, rhdr, sizeof(rhdr)) != 0) return -1;

    int32_t status = (int32_t)(
        (uint32_t)rhdr[0] |
        ((uint32_t)rhdr[1] << 8) |
        ((uint32_t)rhdr[2] << 16) |
        ((uint32_t)rhdr[3] << 24)
    );
    uint32_t plen = (uint32_t)rhdr[4] |
        ((uint32_t)rhdr[5] << 8) |
        ((uint32_t)rhdr[6] << 16) |
        ((uint32_t)rhdr[7] << 24);

    if (plen > 0) {
        uint8_t discard[256];
        uint32_t to_copy = plen <= max_resp ? plen : max_resp;
        if (to_copy > 0 && resp_payload != NULL) {
            if (read_exact_fd(ctrl_fd, resp_payload, to_copy) != 0) return -1;
        }
        uint32_t rem = plen - to_copy;
        while (rem > 0) {
            uint32_t chunk = rem > sizeof(discard) ? sizeof(discard) : rem;
            if (read_exact_fd(ctrl_fd, discard, chunk) != 0) return -1;
            rem -= chunk;
        }
        if (out_resp_len) *out_resp_len = to_copy;
    } else if (out_resp_len) {
        *out_resp_len = 0;
    }

    if (out_status) *out_status = status;
    return 0;
}

static int open_virtual_hidraw(int flags) {
    int data_fd = connect_broker_channel('D');
    if (data_fd < 0) return -1;
    int ctrl_fd = connect_broker_channel('C');
    if (ctrl_fd < 0) {
        int saved = errno;
        real_close(data_fd);
        errno = saved;
        return -1;
    }
    if (flags & O_NONBLOCK) {
        int fl = fcntl(data_fd, F_GETFL, 0);
        if (fl >= 0) fcntl(data_fd, F_SETFL, fl | O_NONBLOCK);
    }

    pthread_mutex_lock(&g_lock);
    int placed = 0;
    for (int i = 0; i < MAX_HID_FDS; i++) {
        if (!g_hid_fds[i].in_use) {
            g_hid_fds[i].in_use = 1;
            g_hid_fds[i].data_fd = data_fd;
            g_hid_fds[i].ctrl_fd = ctrl_fd;
            if (data_fd >= 0 && data_fd < FAST_FD_LIMIT) {
                __atomic_store_n(&g_fd_ctrl_plus1[data_fd], ctrl_fd + 1, __ATOMIC_RELEASE);
            }
            __atomic_add_fetch(&g_active_hid_count, 1, __ATOMIC_RELEASE);
            placed = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);

    if (!placed) {
        real_close(ctrl_fd);
        real_close(data_fd);
        errno = EMFILE;
        return -1;
    }
    return data_fd;
}

int open(const char *pathname, int flags, ...) {
    init_reals();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (is_virtual_hidraw_path(pathname)) {
        return open_virtual_hidraw(flags);
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_open(p, flags, mode);
}

int open64(const char *pathname, int flags, ...) {
    init_reals();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (is_virtual_hidraw_path(pathname)) {
        return open_virtual_hidraw(flags);
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_open64 ? real_open64(p, flags, mode) : real_open(p, flags, mode);
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    init_reals();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (is_virtual_hidraw_path(pathname)) {
        return open_virtual_hidraw(flags);
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_openat(dirfd, p, flags, mode);
}

int openat64(int dirfd, const char *pathname, int flags, ...) {
    init_reals();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (is_virtual_hidraw_path(pathname)) {
        return open_virtual_hidraw(flags);
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_openat64 ? real_openat64(dirfd, p, flags, mode) : real_openat(dirfd, p, flags, mode);
}

int __open_2(const char *pathname, int flags) {
    return open(pathname, flags);
}

int close(int fd) {
    init_reals();
    if (__builtin_expect(lookup_ctrl_fd(fd) < 0, 1)) {
        return real_close(fd);
    }
    int ctrl = -1;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_HID_FDS; i++) {
        if (g_hid_fds[i].in_use && g_hid_fds[i].data_fd == fd) {
            ctrl = g_hid_fds[i].ctrl_fd;
            g_hid_fds[i].in_use = 0;
            g_hid_fds[i].data_fd = -1;
            g_hid_fds[i].ctrl_fd = -1;
            if (fd >= 0 && fd < FAST_FD_LIMIT) {
                __atomic_store_n(&g_fd_ctrl_plus1[fd], 0, __ATOMIC_RELEASE);
            }
            __atomic_sub_fetch(&g_active_hid_count, 1, __ATOMIC_RELEASE);
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (ctrl >= 0) real_close(ctrl);
    return real_close(fd);
}

ssize_t read(int fd, void *buf, size_t count) {
    init_reals();
    if (lookup_ctrl_fd(fd) < 0) {
        return real_read(fd, buf, count);
    }
    uint8_t len_hdr[2];
    ssize_t hn = real_read(fd, len_hdr, 2);
    if (hn < 0) return -1;
    if (hn == 0) return 0;
    if (hn == 1) {
        if (read_exact_fd(fd, len_hdr + 1, 1) != 0) return -1;
    }
    uint16_t pkt_len = (uint16_t)len_hdr[0] | ((uint16_t)len_hdr[1] << 8);
    if (pkt_len == 0) return 0;

    uint8_t tmp[4096];
    uint16_t to_read = pkt_len <= sizeof(tmp) ? pkt_len : (uint16_t)sizeof(tmp);
    if (read_exact_fd(fd, tmp, to_read) != 0) return -1;
    uint16_t extra = pkt_len - to_read;
    while (extra > 0) {
        uint8_t drop[256];
        uint16_t chunk = extra > sizeof(drop) ? (uint16_t)sizeof(drop) : extra;
        if (read_exact_fd(fd, drop, chunk) != 0) return -1;
        extra -= chunk;
    }

    size_t copy_len = count < to_read ? count : to_read;
    if (copy_len > 0 && buf != NULL) {
        memcpy(buf, tmp, copy_len);
    }
    return (ssize_t)copy_len;
}

ssize_t write(int fd, const void *buf, size_t count) {
    init_reals();
    int ctrl = lookup_ctrl_fd(fd);
    if (ctrl < 0) {
        return real_write(fd, buf, count);
    }
    int32_t status = -1;
    uint32_t rlen = 0;
    pthread_mutex_lock(&g_lock);
    int ok = rpc_call(ctrl, OP_WRITE_OUT, (uint32_t)count, (const uint8_t *)buf, (uint32_t)count, &status, NULL, 0, &rlen);
    pthread_mutex_unlock(&g_lock);
    if (ok != 0) return -1;
    if (status < 0) {
        errno = -status;
        return -1;
    }
    return (ssize_t)status;
}

int ioctl(int fd, unsigned long req, ...) {
    init_reals();
    va_list ap;
    va_start(ap, req);
    void *arg = va_arg(ap, void *);
    va_end(ap);

    int ctrl = lookup_ctrl_fd(fd);
    if (ctrl < 0) {
        return real_ioctl(fd, req, arg);
    }

    if (_IOC_TYPE(req) != 'H') {
        errno = ENOTTY;
        return -1;
    }

    unsigned long nr = _IOC_NR(req);
    unsigned long sz = _IOC_SIZE(req);
    int32_t status = -1;
    uint32_t rlen = 0;
    uint8_t resp[HID_MAX_DESCRIPTOR_SIZE + 16];

    pthread_mutex_lock(&g_lock);
    int ret = -1;

    switch (nr) {
        case 0x01: { /* HIDIOCGRDESCSIZE */
            if (!arg) { errno = EFAULT; break; }
            if (rpc_call(ctrl, OP_GET_RDESC, 0, NULL, 0, &status, resp, sizeof(resp), &rlen) == 0 && status >= 0) {
                *(int *)arg = (int)rlen;
                ret = 0;
            } else {
                errno = (status < 0) ? -status : EIO;
            }
            break;
        }
        case 0x02: { /* HIDIOCGRDESC */
            if (!arg) { errno = EFAULT; break; }
            struct hidraw_report_descriptor *desc = (struct hidraw_report_descriptor *)arg;
            if (rpc_call(ctrl, OP_GET_RDESC, 0, NULL, 0, &status, resp, sizeof(resp), &rlen) == 0 && status >= 0) {
                uint32_t cap = desc->size;
                if (cap > HID_MAX_DESCRIPTOR_SIZE) cap = HID_MAX_DESCRIPTOR_SIZE;
                uint32_t copy = rlen < cap ? rlen : cap;
                memcpy(desc->value, resp, copy);
                desc->size = copy;
                ret = 0;
            } else {
                errno = (status < 0) ? -status : EIO;
            }
            break;
        }
        case 0x03: { /* HIDIOCGRAWINFO */
            if (!arg) { errno = EFAULT; break; }
            if (rpc_call(ctrl, OP_GET_INFO, 0, NULL, 0, &status, resp, sizeof(resp), &rlen) == 0 && status >= 0 && rlen >= 8) {
                struct hidraw_devinfo *info = (struct hidraw_devinfo *)arg;
                uint32_t bustype = (uint32_t)resp[0] | ((uint32_t)resp[1] << 8) | ((uint32_t)resp[2] << 16) | ((uint32_t)resp[3] << 24);
                int16_t vendor = (int16_t)((uint16_t)resp[4] | ((uint16_t)resp[5] << 8));
                int16_t product = (int16_t)((uint16_t)resp[6] | ((uint16_t)resp[7] << 8));
                info->bustype = bustype;
                info->vendor = vendor;
                info->product = product;
                ret = 0;
            } else {
                errno = (status < 0) ? -status : EIO;
            }
            break;
        }
        case 0x04: { /* HIDIOCGRAWNAME */
            if (!arg || sz == 0) { errno = EINVAL; break; }
            if (rpc_call(ctrl, OP_GET_NAME, (uint32_t)sz, NULL, 0, &status, resp, sizeof(resp), &rlen) == 0 && status >= 0) {
                size_t copy = rlen < (sz - 1) ? rlen : (sz - 1);
                memcpy(arg, resp, copy);
                ((char *)arg)[copy] = '\0';
                ret = (int)(copy + 1);
            } else {
                errno = (status < 0) ? -status : EIO;
            }
            break;
        }
        case 0x05: { /* HIDIOCGRAWPHYS */
            const char *phys = "usb-android-hidraw0";
            if (!arg || sz == 0) { errno = EINVAL; break; }
            size_t plen = strlen(phys);
            size_t copy = plen < (sz - 1) ? plen : (sz - 1);
            memcpy(arg, phys, copy);
            ((char *)arg)[copy] = '\0';
            ret = (int)(copy + 1);
            break;
        }
        case 0x08: { /* HIDIOCGRAWUNIQ */
            if (!arg || sz == 0) { errno = EINVAL; break; }
            ((char *)arg)[0] = '\0';
            ret = 1;
            break;
        }
        case 0x06: { /* HIDIOCSFEATURE */
            if (!arg || sz == 0) { errno = EINVAL; break; }
            if (rpc_call(ctrl, OP_SET_FEATURE, (uint32_t)sz, (const uint8_t *)arg, (uint32_t)sz, &status, NULL, 0, &rlen) == 0) {
                if (status >= 0) ret = status;
                else errno = -status;
            } else {
                errno = EIO;
            }
            break;
        }
        case 0x07: { /* HIDIOCGFEATURE */
            if (!arg || sz == 0) { errno = EINVAL; break; }
            uint8_t report_id = ((const uint8_t *)arg)[0];
            if (rpc_call(ctrl, OP_GET_FEATURE, (uint32_t)sz, &report_id, 1, &status, resp, sizeof(resp), &rlen) == 0) {
                if (status >= 0) {
                    size_t copy = rlen < sz ? rlen : sz;
                    memcpy(arg, resp, copy);
                    ret = (int)copy;
                } else {
                    errno = -status;
                }
            } else {
                errno = EIO;
            }
            break;
        }
        default:
            errno = ENOTTY;
            break;
    }

    pthread_mutex_unlock(&g_lock);
    return ret;
}

DIR *opendir(const char *name) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(name, rbuf, sizeof(rbuf));
    DIR *d = real_opendir(p);
    if (d != NULL && (strcmp(name, "/dev") == 0 || strcmp(name, "/dev/") == 0) && get_hid_sock() != NULL) {
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < MAX_DIR_TRACK; i++) {
            if (!g_dirs[i].in_use) {
                memset(&g_dirs[i], 0, sizeof(g_dirs[i]));
                g_dirs[i].in_use = 1;
                g_dirs[i].dirp = d;
                __atomic_add_fetch(&g_active_dir_count, 1, __ATOMIC_RELEASE);
                break;
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
    return d;
}

struct dirent *readdir(DIR *dirp) {
    init_reals();
    struct dirent *de = real_readdir(dirp);
    if (__builtin_expect(__atomic_load_n(&g_active_dir_count, __ATOMIC_ACQUIRE) == 0, 1)) return de;
    if (!get_hid_sock()) return de;

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_DIR_TRACK; i++) {
        if (g_dirs[i].in_use && g_dirs[i].dirp == dirp) {
            if (de != NULL) {
                if (strcmp(de->d_name, "hidraw0") == 0) {
                    g_dirs[i].saw_real_hidraw0 = 1;
                }
                pthread_mutex_unlock(&g_lock);
                return de;
            }
            if (!g_dirs[i].saw_real_hidraw0 && !g_dirs[i].emitted_hidraw0) {
                g_dirs[i].emitted_hidraw0 = 1;
                struct dirent *s = &g_dirs[i].synth_d32;
                memset(s, 0, sizeof(*s));
                s->d_ino = 999900;
                s->d_type = DT_CHR;
                s->d_reclen = sizeof(*s);
                strncpy(s->d_name, "hidraw0", sizeof(s->d_name) - 1);
                pthread_mutex_unlock(&g_lock);
                return s;
            }
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return de;
}

struct dirent64 *readdir64(DIR *dirp) {
    init_reals();
    struct dirent64 *de = real_readdir64 ? real_readdir64(dirp) : NULL;
    if (__builtin_expect(__atomic_load_n(&g_active_dir_count, __ATOMIC_ACQUIRE) == 0, 1)) return de;
    if (!get_hid_sock()) return de;

    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_DIR_TRACK; i++) {
        if (g_dirs[i].in_use && g_dirs[i].dirp == dirp) {
            if (de != NULL) {
                if (strcmp(de->d_name, "hidraw0") == 0) {
                    g_dirs[i].saw_real_hidraw0 = 1;
                }
                pthread_mutex_unlock(&g_lock);
                return de;
            }
            if (!g_dirs[i].saw_real_hidraw0 && !g_dirs[i].emitted_hidraw0) {
                g_dirs[i].emitted_hidraw0 = 1;
                struct dirent64 *s = &g_dirs[i].synth_d64;
                memset(s, 0, sizeof(*s));
                s->d_ino = 999900;
                s->d_type = DT_CHR;
                s->d_reclen = sizeof(*s);
                strncpy(s->d_name, "hidraw0", sizeof(s->d_name) - 1);
                pthread_mutex_unlock(&g_lock);
                return s;
            }
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return de;
}

int closedir(DIR *dirp) {
    init_reals();
    if (__builtin_expect(__atomic_load_n(&g_active_dir_count, __ATOMIC_ACQUIRE) == 0, 1)) {
        return real_closedir(dirp);
    }
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_DIR_TRACK; i++) {
        if (g_dirs[i].in_use && g_dirs[i].dirp == dirp) {
            g_dirs[i].in_use = 0;
            g_dirs[i].dirp = NULL;
            __atomic_sub_fetch(&g_active_dir_count, 1, __ATOMIC_RELEASE);
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return real_closedir(dirp);
}

static void fill_fake_hidraw_stat(struct stat *st) {
    memset(st, 0, sizeof(*st));
    st->st_ino = 999900;
    st->st_mode = S_IFCHR | 0660;
    st->st_nlink = 1;
    st->st_rdev = makedev(240, 0);
}

int fstat(int fd, struct stat *st) {
    init_reals();
    if (lookup_ctrl_fd(fd) >= 0) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    return real_fstat(fd, st);
}

int __fxstat(int ver, int fd, struct stat *st) {
    init_reals();
    if (lookup_ctrl_fd(fd) >= 0) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    return real___fxstat ? real___fxstat(ver, fd, st) : fstat(fd, st);
}

int stat(const char *path, struct stat *st) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    return real_stat(remap_path(path, rbuf, sizeof(rbuf)), st);
}

int lstat(const char *path, struct stat *st) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    return real_lstat(remap_path(path, rbuf, sizeof(rbuf)), st);
}

static void fill_fake_hidraw_stat64(struct stat64 *st) {
    memset(st, 0, sizeof(*st));
    st->st_ino = 999900;
    st->st_mode = S_IFCHR | 0660;
    st->st_nlink = 1;
    st->st_rdev = makedev(240, 0);
}

int __xstat(int ver, const char *path, struct stat *st) {
    init_reals();
    if (st != NULL && is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real___xstat ? real___xstat(ver, p, st) : stat(p, st);
}

int __lxstat(int ver, const char *path, struct stat *st) {
    init_reals();
    if (st != NULL && is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real___lxstat ? real___lxstat(ver, p, st) : lstat(p, st);
}

int stat64(const char *path, struct stat64 *st) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat64(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real_stat64 ? real_stat64(p, st) : real_stat(p, (struct stat *)st);
}

int lstat64(const char *path, struct stat64 *st) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat64(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real_lstat64 ? real_lstat64(p, st) : real_lstat(p, (struct stat *)st);
}

int __xstat64(int ver, const char *path, struct stat64 *st) {
    init_reals();
    if (st != NULL && is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat64(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real___xstat64 ? real___xstat64(ver, p, st) : stat64(p, st);
}

int __lxstat64(int ver, const char *path, struct stat64 *st) {
    init_reals();
    if (st != NULL && is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat64(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real___lxstat64 ? real___lxstat64(ver, p, st) : lstat64(p, st);
}

int fstatat(int dirfd, const char *path, struct stat *st, int flags) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    return real_fstatat(dirfd, remap_path(path, rbuf, sizeof(rbuf)), st, flags);
}

int fstatat64(int dirfd, const char *path, struct stat64 *st, int flags) {
    init_reals();
    if (is_virtual_hidraw_path(path)) {
        fill_fake_hidraw_stat64(st);
        return 0;
    }
    char rbuf[PATH_MAX];
    const char *p = remap_path(path, rbuf, sizeof(rbuf));
    return real_fstatat64 ? real_fstatat64(dirfd, p, st, flags) : real_fstatat(dirfd, p, (struct stat *)st, flags);
}

int access(const char *path, int mode) {
    init_reals();
    if (is_virtual_hidraw_path(path)) return 0;
    char rbuf[PATH_MAX];
    return real_access(remap_path(path, rbuf, sizeof(rbuf)), mode);
}

int mkdir(const char *path, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_mkdir(remap_path(path, rbuf, sizeof(rbuf)), mode);
}

int mkdirat(int dirfd, const char *path, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_mkdirat(dirfd, remap_path(path, rbuf, sizeof(rbuf)), mode);
}

int unlink(const char *path) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_unlink(remap_path(path, rbuf, sizeof(rbuf)));
}

int unlinkat(int dirfd, const char *path, int flags) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_unlinkat(dirfd, remap_path(path, rbuf, sizeof(rbuf)), flags);
}

int rmdir(const char *path) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_rmdir(remap_path(path, rbuf, sizeof(rbuf)));
}

int chdir(const char *path) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_chdir(remap_path(path, rbuf, sizeof(rbuf)));
}

int chmod(const char *path, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_chmod(remap_path(path, rbuf, sizeof(rbuf)), mode);
}

int rename(const char *oldpath, const char *newpath) {
    init_reals();
    char rbuf1[PATH_MAX];
    char rbuf2[PATH_MAX];
    return real_rename(
        remap_path(oldpath, rbuf1, sizeof(rbuf1)),
        remap_path(newpath, rbuf2, sizeof(rbuf2))
    );
}

int symlink(const char *target, const char *linkpath) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_symlink(target, remap_path(linkpath, rbuf, sizeof(rbuf)));
}

char *realpath(const char *path, char *resolved_path) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_realpath(remap_path(path, rbuf, sizeof(rbuf)), resolved_path);
}

FILE *fopen(const char *pathname, const char *mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_fopen(remap_path(pathname, rbuf, sizeof(rbuf)), mode);
}

FILE *fopen64(const char *pathname, const char *mode) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_fopen64 ? real_fopen64(p, mode) : real_fopen(p, mode);
}

int shm_open(const char *name, int oflag, mode_t mode) {
    init_reals();
    const char *tmp = getenv("VAGWINE_TMPDIR");
    if (tmp && *tmp) {
        const char *n = name;
        while (*n == '/') n++;
        char sbuf[PATH_MAX];
        snprintf(sbuf, sizeof(sbuf), "%s/shm/%s", tmp, n);
        return real_open(sbuf, oflag | O_NOFOLLOW | O_CLOEXEC, mode);
    }
    return real_shm_open(name, oflag, mode);
}

int shm_unlink(const char *name) {
    init_reals();
    const char *tmp = getenv("VAGWINE_TMPDIR");
    if (tmp && *tmp) {
        const char *n = name;
        while (*n == '/') n++;
        char sbuf[PATH_MAX];
        snprintf(sbuf, sizeof(sbuf), "%s/shm/%s", tmp, n);
        return real_unlink(sbuf);
    }
    return real_shm_unlink(name);
}

static int remap_sockaddr(const struct sockaddr *addr, socklen_t len, struct sockaddr_un *out, socklen_t *out_len) {
    if (!addr || addr->sa_family != AF_UNIX || len <= sizeof(sa_family_t)) return 0;
    const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
    const char *raw_path = un->sun_path;
    if (raw_path[0] == '\0' && len > sizeof(sa_family_t) + 1) {
        raw_path = un->sun_path + 1;
        if (strncmp(raw_path, "/tmp/.X11-unix/", 15) != 0) return 0;
    } else if (raw_path[0] == '\0') {
        return 0;
    }
    char rbuf[sizeof(out->sun_path)];
    const char *rp = remap_path(raw_path, rbuf, sizeof(rbuf));
    if (rp == raw_path) return 0;

    memset(out, 0, sizeof(*out));
    out->sun_family = AF_UNIX;
    strncpy(out->sun_path, rp, sizeof(out->sun_path) - 1);
    *out_len = (socklen_t)(sizeof(sa_family_t) + strlen(out->sun_path) + 1);
    return 1;
}

int connect(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    init_reals();
    struct sockaddr_un remapped;
    socklen_t rlen = 0;
    if (remap_sockaddr(addr, addrlen, &remapped, &rlen)) {
        return real_connect(sockfd, (const struct sockaddr *)&remapped, rlen);
    }
    return real_connect(sockfd, addr, addrlen);
}

int bind(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    init_reals();
    struct sockaddr_un remapped;
    socklen_t rlen = 0;
    if (remap_sockaddr(addr, addrlen, &remapped, &rlen)) {
        return real_bind(sockfd, (const struct sockaddr *)&remapped, rlen);
    }
    return real_bind(sockfd, addr, addrlen);
}
