#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netdb.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>

static const char *BLOCKED_DOMAINS[] = {
    "ross-tech.com",
    "www.ross-tech.com",
    "update.ross-tech.com",
    "updates.ross-tech.com",
    "update-server.ross-tech.com",
    "download.ross-tech.com",
    "vcds.ross-tech.com",
    "ross-tech.de",
    "www.ross-tech.de",
    NULL,
};

static int ascii_strcasecmp(const char *a, const char *b) {
    while (*a && *b) {
        int ca = tolower((unsigned char)*a);
        int cb = tolower((unsigned char)*b);
        if (ca != cb) return ca - cb;
        a++;
        b++;
    }
    return tolower((unsigned char)*a) - tolower((unsigned char)*b);
}

static int is_blocked_host(const char *host) {
    const char *allow = getenv("VAGWINE_ALLOW_NET");
    if (allow != NULL && strcmp(allow, "1") == 0) return 0;
    if (!host || !*host) return 0;

    char clean[512];
    size_t len = strlen(host);
    if (len >= sizeof(clean)) len = sizeof(clean) - 1;
    memcpy(clean, host, len);
    clean[len] = '\0';
    while (len > 0 && clean[len - 1] == '.') clean[--len] = '\0';
    if (len == 0) return 0;

    for (int i = 0; BLOCKED_DOMAINS[i] != NULL; i++) {
        const char *d = BLOCKED_DOMAINS[i];
        size_t dlen = strlen(d);
        if (ascii_strcasecmp(clean, d) == 0) return 1;
        if (len > dlen && clean[len - dlen - 1] == '.' &&
            ascii_strcasecmp(clean + (len - dlen), d) == 0) {
            return 1;
        }
    }
    return 0;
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

static volatile int g_reals_inited = 0;
static int (*real_open)(const char *, int, ...) = NULL;
static int (*real_open64)(const char *, int, ...) = NULL;
static int (*real_openat)(int, const char *, int, ...) = NULL;
static int (*real_openat64)(int, const char *, int, ...) = NULL;
static int (*real_mkdir)(const char *, mode_t) = NULL;
static int (*real_mkdirat)(int, const char *, mode_t) = NULL;
static int (*real_stat)(const char *, struct stat *) = NULL;
static int (*real_lstat)(const char *, struct stat *) = NULL;
static int (*real_stat64)(const char *, struct stat64 *) = NULL;
static int (*real_lstat64)(const char *, struct stat64 *) = NULL;
static int (*real_fstatat)(int, const char *, struct stat *, int) = NULL;
static int (*real_fstatat64)(int, const char *, struct stat64 *, int) = NULL;
static int (*real___xstat)(int, const char *, struct stat *) = NULL;
static int (*real___lxstat)(int, const char *, struct stat *) = NULL;
static int (*real_access)(const char *, int) = NULL;
static int (*real_unlink)(const char *) = NULL;
static int (*real_unlinkat)(int, const char *, int) = NULL;
static int (*real_rmdir)(const char *) = NULL;
static int (*real_chdir)(const char *) = NULL;
static int (*real_chmod)(const char *, mode_t) = NULL;
static int (*real_rename)(const char *, const char *) = NULL;
static int (*real_symlink)(const char *, const char *) = NULL;
static DIR *(*real_opendir)(const char *) = NULL;
static char *(*real_realpath)(const char *, char *) = NULL;
static FILE *(*real_fopen)(const char *, const char *) = NULL;
static FILE *(*real_fopen64)(const char *, const char *) = NULL;
static int (*real_shm_open)(const char *, int, mode_t) = NULL;
static int (*real_shm_unlink)(const char *) = NULL;
static int (*real_connect)(int, const struct sockaddr *, socklen_t) = NULL;
static int (*real_bind)(int, const struct sockaddr *, socklen_t) = NULL;
static int (*real_accept4)(int, struct sockaddr *, socklen_t *, int) = NULL;
static int (*real_mprotect)(void *, size_t, int) = NULL;
static long (*real_syscall)(long, ...) = NULL;
static int (*real_getaddrinfo)(const char *, const char *, const struct addrinfo *, struct addrinfo **) = NULL;
static struct hostent *(*real_gethostbyname)(const char *) = NULL;
static ssize_t (*real_readlink)(const char *, char *, size_t) = NULL;
static ssize_t (*real_readlinkat)(int, const char *, char *, size_t) = NULL;
static int (*real_execve)(const char *, char *const [], char *const []) = NULL;
static int (*real_execv)(const char *, char *const []) = NULL;
static int (*real_execvp)(const char *, char *const []) = NULL;
static int (*real_execvpe)(const char *, char *const [], char *const []) = NULL;
static int (*real_posix_spawn)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *, char *const [], char *const []) = NULL;
static int (*real_posix_spawnp)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *, char *const [], char *const []) = NULL;

__attribute__((constructor))
static void init_reals(void) {
    if (__builtin_expect(__atomic_load_n(&g_reals_inited, __ATOMIC_ACQUIRE) != 0, 1)) return;
    real_open = dlsym(RTLD_NEXT, "open");
    real_open64 = dlsym(RTLD_NEXT, "open64");
    real_openat = dlsym(RTLD_NEXT, "openat");
    real_openat64 = dlsym(RTLD_NEXT, "openat64");
    real_mkdir = dlsym(RTLD_NEXT, "mkdir");
    real_mkdirat = dlsym(RTLD_NEXT, "mkdirat");
    real_stat = dlsym(RTLD_NEXT, "stat");
    real_lstat = dlsym(RTLD_NEXT, "lstat");
    real_stat64 = dlsym(RTLD_NEXT, "stat64");
    real_lstat64 = dlsym(RTLD_NEXT, "lstat64");
    real_fstatat = dlsym(RTLD_NEXT, "fstatat");
    real_fstatat64 = dlsym(RTLD_NEXT, "fstatat64");
    real___xstat = dlsym(RTLD_NEXT, "__xstat");
    real___lxstat = dlsym(RTLD_NEXT, "__lxstat");
    real_access = dlsym(RTLD_NEXT, "access");
    real_unlink = dlsym(RTLD_NEXT, "unlink");
    real_unlinkat = dlsym(RTLD_NEXT, "unlinkat");
    real_rmdir = dlsym(RTLD_NEXT, "rmdir");
    real_chdir = dlsym(RTLD_NEXT, "chdir");
    real_chmod = dlsym(RTLD_NEXT, "chmod");
    real_rename = dlsym(RTLD_NEXT, "rename");
    real_symlink = dlsym(RTLD_NEXT, "symlink");
    real_opendir = dlsym(RTLD_NEXT, "opendir");
    real_realpath = dlsym(RTLD_NEXT, "realpath");
    real_fopen = dlsym(RTLD_NEXT, "fopen");
    real_fopen64 = dlsym(RTLD_NEXT, "fopen64");
    real_shm_open = dlsym(RTLD_NEXT, "shm_open");
    real_shm_unlink = dlsym(RTLD_NEXT, "shm_unlink");
    real_connect = dlsym(RTLD_NEXT, "connect");
    real_bind = dlsym(RTLD_NEXT, "bind");
    real_accept4 = dlsym(RTLD_NEXT, "accept4");
    real_mprotect = dlsym(RTLD_NEXT, "mprotect");
    real_syscall = dlsym(RTLD_NEXT, "syscall");
    real_getaddrinfo = dlsym(RTLD_NEXT, "getaddrinfo");
    real_gethostbyname = dlsym(RTLD_NEXT, "gethostbyname");
    real_readlink = dlsym(RTLD_NEXT, "readlink");
    real_readlinkat = dlsym(RTLD_NEXT, "readlinkat");
    real_execve = dlsym(RTLD_NEXT, "execve");
    real_execv = dlsym(RTLD_NEXT, "execv");
    real_execvp = dlsym(RTLD_NEXT, "execvp");
    real_execvpe = dlsym(RTLD_NEXT, "execvpe");
    real_posix_spawn = dlsym(RTLD_NEXT, "posix_spawn");
    real_posix_spawnp = dlsym(RTLD_NEXT, "posix_spawnp");
    __atomic_store_n(&g_reals_inited, 1, __ATOMIC_RELEASE);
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
    char rbuf[PATH_MAX];
    return real_open(remap_path(pathname, rbuf, sizeof(rbuf)), flags, mode);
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
    char rbuf[PATH_MAX];
    return real_openat(dirfd, remap_path(pathname, rbuf, sizeof(rbuf)), flags, mode);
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
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_openat64 ? real_openat64(dirfd, p, flags, mode) : real_openat(dirfd, p, flags, mode);
}

int mkdir(const char *pathname, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_mkdir(remap_path(pathname, rbuf, sizeof(rbuf)), mode);
}

int mkdirat(int dirfd, const char *pathname, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_mkdirat(dirfd, remap_path(pathname, rbuf, sizeof(rbuf)), mode);
}

int stat(const char *pathname, struct stat *st) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_stat(remap_path(pathname, rbuf, sizeof(rbuf)), st);
}

int lstat(const char *pathname, struct stat *st) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_lstat(remap_path(pathname, rbuf, sizeof(rbuf)), st);
}

int stat64(const char *pathname, struct stat64 *st) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_stat64 ? real_stat64(p, st) : real_stat(p, (struct stat *)st);
}

int lstat64(const char *pathname, struct stat64 *st) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_lstat64 ? real_lstat64(p, st) : real_lstat(p, (struct stat *)st);
}

int fstatat(int dirfd, const char *pathname, struct stat *st, int flags) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_fstatat(dirfd, remap_path(pathname, rbuf, sizeof(rbuf)), st, flags);
}

int fstatat64(int dirfd, const char *pathname, struct stat64 *st, int flags) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real_fstatat64 ? real_fstatat64(dirfd, p, st, flags) : real_fstatat(dirfd, p, (struct stat *)st, flags);
}

int __xstat(int ver, const char *pathname, struct stat *st) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real___xstat ? real___xstat(ver, p, st) : real_stat(p, st);
}

int __lxstat(int ver, const char *pathname, struct stat *st) {
    init_reals();
    char rbuf[PATH_MAX];
    const char *p = remap_path(pathname, rbuf, sizeof(rbuf));
    return real___lxstat ? real___lxstat(ver, p, st) : real_lstat(p, st);
}

int access(const char *pathname, int mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_access(remap_path(pathname, rbuf, sizeof(rbuf)), mode);
}

int unlink(const char *pathname) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_unlink(remap_path(pathname, rbuf, sizeof(rbuf)));
}

int unlinkat(int dirfd, const char *pathname, int flags) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_unlinkat(dirfd, remap_path(pathname, rbuf, sizeof(rbuf)), flags);
}

int rmdir(const char *pathname) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_rmdir(remap_path(pathname, rbuf, sizeof(rbuf)));
}

int chdir(const char *pathname) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_chdir(remap_path(pathname, rbuf, sizeof(rbuf)));
}

int chmod(const char *pathname, mode_t mode) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_chmod(remap_path(pathname, rbuf, sizeof(rbuf)), mode);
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

DIR *opendir(const char *name) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_opendir(remap_path(name, rbuf, sizeof(rbuf)));
}

char *realpath(const char *pathname, char *resolved_path) {
    init_reals();
    char rbuf[PATH_MAX];
    return real_realpath(remap_path(pathname, rbuf, sizeof(rbuf)), resolved_path);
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

static int remap_af_unix(const struct sockaddr *addr, socklen_t len, struct sockaddr_un *out, socklen_t *out_len) {
    if (!addr || addr->sa_family != AF_UNIX || len <= sizeof(sa_family_t)) return 0;
    const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
    const char *raw_path = un->sun_path;
    /* Handle both normal "/tmp/.X11-unix/X0" and abstract "\0/tmp/.X11-unix/X0" */
    if (raw_path[0] == '\0' && len > sizeof(sa_family_t) + 1) {
        raw_path = un->sun_path + 1;
        if (strncmp(raw_path, "/tmp/.X11-unix/", 15) != 0) return 0;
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
    if (remap_af_unix(addr, addrlen, &remapped, &rlen)) {
        return real_connect(sockfd, (const struct sockaddr *)&remapped, rlen);
    }
    return real_connect(sockfd, addr, addrlen);
}

int bind(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    init_reals();
    struct sockaddr_un remapped;
    socklen_t rlen = 0;
    if (remap_af_unix(addr, addrlen, &remapped, &rlen)) {
        return real_bind(sockfd, (const struct sockaddr *)&remapped, rlen);
    }
    return real_bind(sockfd, addr, addrlen);
}

int accept(int sockfd, struct sockaddr *addr, socklen_t *addrlen) {
    init_reals();
    if (!real_accept4) {
        real_accept4 = dlsym(RTLD_NEXT, "accept4");
    }
    if (!real_accept4) {
        errno = ENOSYS;
        return -1;
    }
    return real_accept4(sockfd, addr, addrlen, 0);
}

int shmget(key_t key, size_t size, int shmflg) {
    (void)key;
    (void)size;
    (void)shmflg;
    errno = ENOSYS;
    return -1;
}

void *shmat(int shmid, const void *shmaddr, int shmflg) {
    (void)shmid;
    (void)shmaddr;
    (void)shmflg;
    errno = ENOSYS;
    return (void *)-1;
}

int shmdt(const void *shmaddr) {
    (void)shmaddr;
    errno = ENOSYS;
    return -1;
}

int shmctl(int shmid, int cmd, struct shmid_ds *buf) {
    (void)shmid;
    (void)cmd;
    (void)buf;
    errno = ENOSYS;
    return -1;
}

static int parse_maps_line(
    const char *line,
    uintptr_t start,
    uintptr_t end,
    size_t *covered,
    int *all_private,
    int *needs_read
) {
    const char *p = line;
    uintptr_t vstart = 0;
    uintptr_t vend = 0;
    while (isxdigit((unsigned char)*p)) {
        char c = *p++;
        uintptr_t d = (uintptr_t)(isdigit((unsigned char)c) ? (c - '0') : (tolower((unsigned char)c) - 'a' + 10));
        vstart = (vstart << 4) | d;
    }
    if (*p != '-') return 0;
    p++;
    while (isxdigit((unsigned char)*p)) {
        char c = *p++;
        uintptr_t d = (uintptr_t)(isdigit((unsigned char)c) ? (c - '0') : (tolower((unsigned char)c) - 'a' + 10));
        vend = (vend << 4) | d;
    }
    while (*p == ' ' || *p == '\t') p++;
    if (!p[0] || !p[1] || !p[2] || !p[3]) return 0;

    uintptr_t ov_start = (vstart > start) ? vstart : start;
    uintptr_t ov_end = (vend < end) ? vend : end;
    if (ov_start < ov_end) {
        if (p[3] != 'p') {
            *all_private = 0;
            return -1;
        }
        if (p[0] != 'r') {
            *needs_read = 1;
        }
        *covered += (size_t)(ov_end - ov_start);
    }
    return 1;
}

static int inspect_private_mapping(uintptr_t start, size_t map_len, int *needs_read) {
    if (!real_open) {
        real_open = dlsym(RTLD_NEXT, "open");
    }
    if (!real_open) return 0;
    int fd = real_open("/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0;

    uintptr_t end = start + map_len;
    size_t covered = 0;
    int all_private = 1;
    *needs_read = 0;

    char buf[2048];
    char line[512];
    size_t llen = 0;
    int skipping = 0;
    ssize_t nr;
    while ((nr = read(fd, buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < nr; i++) {
            char c = buf[i];
            if (c == '\n') {
                line[llen] = '\0';
                if (llen > 0 && parse_maps_line(line, start, end, &covered, &all_private, needs_read) < 0) {
                    close(fd);
                    return 0;
                }
                llen = 0;
                skipping = 0;
            } else if (!skipping) {
                if (llen + 1 < sizeof(line)) {
                    line[llen++] = c;
                } else {
                    skipping = 1;
                }
            }
        }
    }
    if (llen > 0 && all_private) {
        line[llen] = '\0';
        parse_maps_line(line, start, end, &covered, &all_private, needs_read);
    }
    close(fd);
    return all_private && covered == map_len;
}

static __thread int g_in_mprotect_fallback = 0;
static volatile int g_mprotect_lock = 0;

int mprotect(void *addr, size_t len, int prot) {
    if (!real_mprotect) {
        real_mprotect = dlsym(RTLD_NEXT, "mprotect");
        if (!real_mprotect) {
            errno = ENOSYS;
            return -1;
        }
    }

    int rc = real_mprotect(addr, len, prot);
    if (rc == 0) return 0;

    int saved_errno = errno;
    if (saved_errno != EACCES || (prot & PROT_EXEC) == 0 || len == 0 || g_in_mprotect_fallback) {
        errno = saved_errno;
        return -1;
    }

    long ps = sysconf(_SC_PAGESIZE);
    size_t page_sz = (ps > 0) ? (size_t)ps : 4096u;
    uintptr_t start = (uintptr_t)addr;
    if ((start & (page_sz - 1u)) != 0 || len > SIZE_MAX - (page_sz - 1u)) {
        errno = saved_errno;
        return -1;
    }
    size_t map_len = (len + page_sz - 1u) & ~(page_sz - 1u);
    if (map_len == 0 || start > UINTPTR_MAX - map_len) {
        errno = saved_errno;
        return -1;
    }

    g_in_mprotect_fallback = 1;
    while (__atomic_test_and_set(&g_mprotect_lock, __ATOMIC_ACQUIRE)) {
        /* serialize anonymous remap of a shared target VA across threads */
    }

    int result = -1;
    int needs_read = 0;
    if (!inspect_private_mapping(start, map_len, &needs_read)) {
        goto out_unlock;
    }
    if (needs_read && real_mprotect((void *)start, map_len, PROT_READ) != 0) {
        goto out_unlock;
    }

    void *tmp = mmap(NULL, map_len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tmp == MAP_FAILED) {
        goto out_unlock;
    }
    memcpy(tmp, (const void *)start, map_len);

    if (real_mprotect(tmp, map_len, prot) != 0) {
        munmap(tmp, map_len);
        goto out_unlock;
    }

    void *moved = mremap(tmp, map_len, map_len, MREMAP_MAYMOVE | MREMAP_FIXED, (void *)start);
    if (moved == (void *)start) {
        result = 0;
        goto out_unlock;
    }

    if (real_mprotect(tmp, map_len, PROT_READ) == 0) {
        void *anon = mmap((void *)start, map_len, PROT_READ | PROT_WRITE,
                          MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        if (anon == (void *)start) {
            memcpy((void *)start, tmp, map_len);
            if (real_mprotect((void *)start, map_len, prot) == 0) {
                result = 0;
            }
        }
    }
    munmap(tmp, map_len);

out_unlock:
    __atomic_clear(&g_mprotect_lock, __ATOMIC_RELEASE);
    g_in_mprotect_fallback = 0;
    if (result != 0) {
        errno = saved_errno;
    }
    return result;
}

long syscall(long number, ...) {
    init_reals();
    va_list ap;
    va_start(ap, number);
    long a1 = va_arg(ap, long);
    long a2 = va_arg(ap, long);
    long a3 = va_arg(ap, long);
    long a4 = va_arg(ap, long);
    long a5 = va_arg(ap, long);
    long a6 = va_arg(ap, long);
    va_end(ap);

    switch (number) {
        case SYS_mprotect:
            return (long)mprotect((void *)(uintptr_t)a1, (size_t)a2, (int)a3);
        case 202: /* __NR_accept on AArch64 */
            return (long)accept((int)a1, (struct sockaddr *)(uintptr_t)a2, (socklen_t *)(uintptr_t)a3);
        case 99:  /* __NR_set_robust_list */
        case 194: /* __NR_shmget */
        case 195: /* __NR_shmctl */
        case 196: /* __NR_shmat */
        case 197: /* __NR_shmdt */
        case 272: /* __NR_kcmp */
        case 288: /* __NR_pkey_mprotect */
        case 289: /* __NR_pkey_alloc */
        case 290: /* __NR_pkey_free */
        case 293: /* __NR_rseq */
        case 425: /* __NR_io_uring_setup */
        case 426: /* __NR_io_uring_enter */
        case 427: /* __NR_io_uring_register */
            errno = ENOSYS;
            return -1;
        default:
            break;
    }

    if (!real_syscall) {
        real_syscall = dlsym(RTLD_NEXT, "syscall");
    }
    if (!real_syscall) {
        errno = ENOSYS;
        return -1;
    }
    return real_syscall(number, a1, a2, a3, a4, a5, a6);
}

int getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **res) {
    init_reals();
    if (is_blocked_host(node)) {
        fprintf(stderr, "[vagwine-arm64-compat] Blocked getaddrinfo(%s)\n", node);
        if (res) *res = NULL;
        return EAI_NONAME;
    }
    return real_getaddrinfo(node, service, hints, res);
}

struct hostent *gethostbyname(const char *name) {
    init_reals();
    if (is_blocked_host(name)) {
        fprintf(stderr, "[vagwine-arm64-compat] Blocked gethostbyname(%s)\n", name);
        h_errno = HOST_NOT_FOUND;
        return NULL;
    }
    return real_gethostbyname(name);
}

static int is_arm64_rootfs_elf(const char *path) {
    const char *rootfs = getenv("VAGWINE_ROOTFS");
    const char *ld_linux = getenv("VAGWINE_LD_LINUX");
    if (!rootfs || !*rootfs) return 0;
    size_t rlen = strlen(rootfs);
    if (strncmp(path, rootfs, rlen) != 0 || path[rlen] != '/') return 0;
    if (ld_linux && *ld_linux && strcmp(path, ld_linux) == 0) return 0;

    int fd = real_open(path, O_RDONLY);
    if (fd < 0) return 0;
    Elf64_Ehdr ehdr;
    ssize_t n = read(fd, &ehdr, sizeof(ehdr));
    close(fd);
    if (n < (ssize_t)20) return 0;
    if (memcmp(ehdr.e_ident, ELFMAG, SELFMAG) != 0) return 0;
    if (ehdr.e_ident[EI_CLASS] != ELFCLASS64) return 0;
    if (ehdr.e_machine != EM_AARCH64) return 0;
    return (ehdr.e_type == ET_EXEC || ehdr.e_type == ET_DYN);
}

static const char *resolve_exec_candidate(const char *file, char *buf, size_t buflen) {
    if (strchr(file, '/') != NULL) return file;
    const char *path_env = getenv("PATH");
    if (!path_env || !*path_env) return file;
    const char *p = path_env;
    while (*p) {
        const char *colon = strchr(p, ':');
        size_t dlen = colon ? (size_t)(colon - p) : strlen(p);
        if (dlen > 0 && dlen + 1 + strlen(file) + 1 <= buflen) {
            memcpy(buf, p, dlen);
            buf[dlen] = '/';
            strcpy(buf + dlen + 1, file);
            if (real_access(buf, X_OK) == 0) return buf;
        }
        if (!colon) break;
        p = colon + 1;
    }
    return file;
}

static int build_ld_exec_argv(
    const char *pathname,
    char *const orig_argv[],
    const char **out_ld,
    char ***out_argv
) {
    const char *ld_linux = getenv("VAGWINE_LD_LINUX");
    const char *libpath = getenv("VAGWINE_GLIBC_LIBPATH");
    const char *preload = getenv("VAGWINE_ARM64_PRELOAD");
    const char *box64 = getenv("VAGWINE_BOX64_BIN");
    if (!ld_linux || !*ld_linux || !libpath || !*libpath) return 0;

    const char *actual_target = NULL;
    if (box64 && *box64 && (strcmp(pathname, box64) == 0 || strcmp(pathname, "/proc/self/exe") == 0)) {
        actual_target = box64;
    } else if (strcmp(pathname, ld_linux) == 0) {
        int already_wrapped = (orig_argv[0] != NULL && orig_argv[1] != NULL &&
                               strcmp(orig_argv[1], "--library-path") == 0);
        if (already_wrapped) return 0;
        if (box64 && *box64) {
            actual_target = box64;
        }
    } else if (is_arm64_rootfs_elf(pathname)) {
        actual_target = pathname;
    }

    if (!actual_target) return 0;

    size_t orig_count = 0;
    while (orig_argv[orig_count] != NULL) orig_count++;
    size_t tail = (orig_count > 1) ? (orig_count - 1) : 0;
    int has_preload = (preload && *preload);
    size_t extra = 4 + (has_preload ? 2 : 0);

    char **new_argv = calloc(extra + tail + 1, sizeof(char *));
    if (!new_argv) return 0;

    size_t idx = 0;
    new_argv[idx++] = (char *)ld_linux;
    new_argv[idx++] = (char *)"--library-path";
    new_argv[idx++] = (char *)libpath;
    if (has_preload) {
        new_argv[idx++] = (char *)"--preload";
        new_argv[idx++] = (char *)preload;
    }
    new_argv[idx++] = (char *)actual_target;
    for (size_t i = 1; i < orig_count; i++) {
        new_argv[idx++] = orig_argv[i];
    }
    new_argv[idx] = NULL;

    *out_ld = ld_linux;
    *out_argv = new_argv;
    return 1;
}

ssize_t readlink(const char *pathname, char *buf, size_t bufsiz) {
    init_reals();
    const char *box64 = getenv("VAGWINE_BOX64_BIN");
    if (strcmp(pathname, "/proc/self/exe") == 0 && box64 && *box64) {
        size_t len = strlen(box64);
        size_t n = len < bufsiz ? len : bufsiz;
        if (n > 0) memcpy(buf, box64, n);
        return (ssize_t)n;
    }
    char rbuf[PATH_MAX];
    return real_readlink(remap_path(pathname, rbuf, sizeof(rbuf)), buf, bufsiz);
}

ssize_t readlinkat(int dirfd, const char *pathname, char *buf, size_t bufsiz) {
    init_reals();
    const char *box64 = getenv("VAGWINE_BOX64_BIN");
    if (pathname[0] == '/' && strcmp(pathname, "/proc/self/exe") == 0 && box64 && *box64) {
        size_t len = strlen(box64);
        size_t n = len < bufsiz ? len : bufsiz;
        if (n > 0) memcpy(buf, box64, n);
        return (ssize_t)n;
    }
    char rbuf[PATH_MAX];
    return real_readlinkat(dirfd, remap_path(pathname, rbuf, sizeof(rbuf)), buf, bufsiz);
}

int execve(const char *pathname, char *const argv[], char *const envp[]) {
    init_reals();
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(pathname, argv, &ld, &new_argv)) {
        int rc = real_execve(ld, new_argv, envp);
        free(new_argv);
        return rc;
    }
    return real_execve(pathname, argv, envp);
}

int execv(const char *pathname, char *const argv[]) {
    init_reals();
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(pathname, argv, &ld, &new_argv)) {
        int rc = real_execv(ld, new_argv);
        free(new_argv);
        return rc;
    }
    return real_execv(pathname, argv);
}

int execvp(const char *file, char *const argv[]) {
    init_reals();
    char resolved[PATH_MAX];
    const char *cand = resolve_exec_candidate(file, resolved, sizeof(resolved));
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(cand, argv, &ld, &new_argv)) {
        int rc = real_execvp(ld, new_argv);
        free(new_argv);
        return rc;
    }
    return real_execvp(file, argv);
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    init_reals();
    char resolved[PATH_MAX];
    const char *cand = resolve_exec_candidate(file, resolved, sizeof(resolved));
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(cand, argv, &ld, &new_argv)) {
        int rc = real_execvpe ? real_execvpe(ld, new_argv, envp) : real_execve(ld, new_argv, envp);
        free(new_argv);
        return rc;
    }
    return real_execvpe ? real_execvpe(file, argv, envp) : real_execve(file, argv, envp);
}

int posix_spawn(
    pid_t *pid,
    const char *path,
    const posix_spawn_file_actions_t *file_actions,
    const posix_spawnattr_t *attrp,
    char *const argv[],
    char *const envp[]
) {
    init_reals();
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(path, argv, &ld, &new_argv)) {
        int rc = real_posix_spawn(pid, ld, file_actions, attrp, new_argv, envp);
        free(new_argv);
        return rc;
    }
    return real_posix_spawn(pid, path, file_actions, attrp, argv, envp);
}

int posix_spawnp(
    pid_t *pid,
    const char *file,
    const posix_spawn_file_actions_t *file_actions,
    const posix_spawnattr_t *attrp,
    char *const argv[],
    char *const envp[]
) {
    init_reals();
    char resolved[PATH_MAX];
    const char *cand = resolve_exec_candidate(file, resolved, sizeof(resolved));
    const char *ld = NULL;
    char **new_argv = NULL;
    if (build_ld_exec_argv(cand, argv, &ld, &new_argv)) {
        int rc = real_posix_spawnp(pid, ld, file_actions, attrp, new_argv, envp);
        free(new_argv);
        return rc;
    }
    return real_posix_spawnp(pid, file, file_actions, attrp, argv, envp);
}
