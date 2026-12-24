#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0u;
    return ((uint64_t)ts.tv_sec * 1000u) + ((uint64_t)ts.tv_nsec / 1000000u);
}

static int64_t monotonic_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    int64_t sec = (int64_t)ts.tv_sec;
    int64_t nsec = (int64_t)ts.tv_nsec;
    if (sec < 0 || nsec < 0 || nsec >= 1000000000LL ||
        sec > (INT64_MAX / 1000000000LL) - 1) {
        return -1;
    }
    return (sec * 1000000000LL) + nsec;
}

/* Matches Linux UAPI struct termios2 / TCGETS2 without colliding with <termios.h>. */
struct vagwine_termios2 {
    tcflag_t c_iflag;
    tcflag_t c_oflag;
    tcflag_t c_cflag;
    tcflag_t c_lflag;
    cc_t c_line;
    cc_t c_cc[19];
    speed_t c_ispeed;
    speed_t c_ospeed;
};

#ifndef TCGETS2
#define VAGWINE_TCGETS2 _IOR('T', 0x2A, struct vagwine_termios2)
#else
#define VAGWINE_TCGETS2 TCGETS2
#endif

static int baud_from_termios(const struct termios *t) {
    speed_t s = cfgetospeed(t);
    switch (s) {
        case B50: return 50;
        case B75: return 75;
        case B110: return 110;
        case B134: return 134;
        case B150: return 150;
        case B200: return 200;
        case B300: return 300;
        case B600: return 600;
        case B1200: return 1200;
        case B1800: return 1800;
        case B2400: return 2400;
        case B4800: return 4800;
        case B9600: return 9600;
        case B19200: return 19200;
        case B38400: return 38400;
        case B57600: return 57600;
        case B115200: return 115200;
        case B230400: return 230400;
        case B460800: return 460800;
        case B921600: return 921600;
#ifdef B1000000
        case B1000000: return 1000000;
#endif
#ifdef B1152000
        case B1152000: return 1152000;
#endif
#ifdef B1500000
        case B1500000: return 1500000;
#endif
#ifdef B2000000
        case B2000000: return 2000000;
#endif
#ifdef B2500000
        case B2500000: return 2500000;
#endif
#ifdef B3000000
        case B3000000: return 3000000;
#endif
#ifdef B3500000
        case B3500000: return 3500000;
#endif
#ifdef B4000000
        case B4000000: return 4000000;
#endif
        default: return 0;
    }
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeOpenPty(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) return NULL;

    if (grantpt(master) != 0 || unlockpt(master) != 0) {
        close(master);
        return NULL;
    }

    char slave_path[256];
    if (ptsname_r(master, slave_path, sizeof(slave_path)) != 0) {
        close(master);
        return NULL;
    }

    int slave = open(slave_path, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (slave < 0) {
        close(master);
        return NULL;
    }

    struct termios tio;
    if (tcgetattr(slave, &tio) == 0) {
        cfmakeraw(&tio);
        cfsetispeed(&tio, B9600);
        cfsetospeed(&tio, B9600);
        tio.c_cflag |= (CLOCAL | CREAD | CS8);
        tcsetattr(slave, TCSANOW, &tio);
    }

    int flags = fcntl(master, F_GETFL, 0);
    if (flags >= 0) {
        fcntl(master, F_SETFL, flags | O_NONBLOCK);
    }

    chmod(slave_path, 0600);

    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray result = strCls ? (*env)->NewObjectArray(env, 3, strCls, NULL) : NULL;
    if (!result) {
        close(slave);
        close(master);
        return NULL;
    }
    char buf[32];
    snprintf(buf, sizeof(buf), "%d", master);
    jstring jMaster = (*env)->NewStringUTF(env, buf);
    snprintf(buf, sizeof(buf), "%d", slave);
    jstring jSlave = (*env)->NewStringUTF(env, buf);
    jstring jPath = (*env)->NewStringUTF(env, slave_path);
    if (!jMaster || !jSlave || !jPath || (*env)->ExceptionCheck(env)) {
        close(slave);
        close(master);
        return NULL;
    }
    (*env)->SetObjectArrayElement(env, result, 0, jMaster);
    (*env)->SetObjectArrayElement(env, result, 1, jSlave);
    (*env)->SetObjectArrayElement(env, result, 2, jPath);
    return result;
}

JNIEXPORT jintArray JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeReadTermiosState(
    JNIEnv *env, jclass clazz, jint slave_fd) {
    (void)clazz;
    if (slave_fd < 0) return NULL;

    int baud = 9600;
    tcflag_t cflag = CS8;

    struct vagwine_termios2 t2;
    memset(&t2, 0, sizeof(t2));
    if (ioctl(slave_fd, VAGWINE_TCGETS2, &t2) == 0) {
        cflag = t2.c_cflag;
        if (t2.c_ospeed > 0 && t2.c_ospeed <= 4000000) {
            baud = (int)t2.c_ospeed;
        } else {
            struct termios t;
            if (tcgetattr(slave_fd, &t) == 0) {
                baud = baud_from_termios(&t);
            }
        }
    } else {
        struct termios t;
        if (tcgetattr(slave_fd, &t) != 0) {
            return NULL;
        }
        cflag = t.c_cflag;
        baud = baud_from_termios(&t);
    }
    if (baud <= 0) {
        baud = 9600;
    }

    int data_bits = 8;
    switch (cflag & CSIZE) {
        case CS5: data_bits = 5; break;
        case CS6: data_bits = 6; break;
        case CS7: data_bits = 7; break;
        case CS8: data_bits = 8; break;
    }
    int stop_bits = (cflag & CSTOPB) ? 2 : 1;
    int parity = 0; /* 0=NONE, 1=ODD, 2=EVEN */
    if (cflag & PARENB) {
        parity = (cflag & PARODD) ? 1 : 2;
    }

    int mctl = 0;
    if (ioctl(slave_fd, TIOCMGET, &mctl) != 0) {
        mctl = TIOCM_DTR | TIOCM_RTS;
    }
    int dtr = (mctl & TIOCM_DTR) ? 1 : 0;
    int rts = (mctl & TIOCM_RTS) ? 1 : 0;

    jint out[6] = {baud, data_bits, stop_bits, parity, dtr, rts};
    jintArray arr = (*env)->NewIntArray(env, 6);
    if (arr != NULL) {
        (*env)->SetIntArrayRegion(env, arr, 0, 6, out);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativePollRead(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray buffer, jint timeout_ms) {
    (void)clazz;
    if (fd < 0 || buffer == NULL) return -1;
    jsize cap = (*env)->GetArrayLength(env, buffer);
    if (cap <= 0) return 0;

    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    pfd.revents = 0;

    int pr = poll(&pfd, 1, timeout_ms);
    if (pr < 0) {
        return (errno == EINTR) ? 0 : -errno;
    }
    if (pr == 0) {
        return 0;
    }
    if ((pfd.revents & (POLLERR | POLLNVAL)) != 0) {
        return -EIO;
    }
    if ((pfd.revents & POLLHUP) != 0 && (pfd.revents & POLLIN) == 0) {
        return -EIO;
    }

    jbyte tmp[4096];
    size_t max_read = (size_t)cap < sizeof(tmp) ? (size_t)cap : sizeof(tmp);
    ssize_t n = read(fd, tmp, max_read);
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
            return 0;
        }
        return -errno;
    }
    if (n == 0) {
        return 0;
    }
    (*env)->SetByteArrayRegion(env, buffer, 0, (jsize)n, tmp);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeSetTimerSlackNs(
    JNIEnv *env, jclass clazz, jlong slack_ns) {
    (void)env;
    (void)clazz;
    if (slack_ns < 0 || (uint64_t)slack_ns > (uint64_t)ULONG_MAX) {
        return -EINVAL;
    }
    if (prctl(PR_SET_TIMERSLACK, (unsigned long)(uint64_t)slack_ns, 0, 0, 0) != 0) {
        int err = errno;
        return err > 0 ? -err : -1;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeGetTimerSlackNs(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    long slack = prctl(PR_GET_TIMERSLACK, 0, 0, 0, 0);
    if (slack < 0) {
        return -1L;
    }
    return (jlong)slack;
}

JNIEXPORT jlong JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeMonotonicNowNs(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jlong)monotonic_ns();
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeSleepUntilMonotonicNs(
    JNIEnv *env, jclass clazz, jlong target_ns, jlong spin_threshold_ns) {
    (void)env;
    (void)clazz;
    if (target_ns <= 0) {
        return -EINVAL;
    }
    int64_t spin = (int64_t)spin_threshold_ns;
    if (spin < 0) {
        spin = 0;
    } else if (spin > 10000000LL) {
        spin = 10000000LL;
    }
    int64_t target = (int64_t)target_ns;
    int64_t now = monotonic_ns();
    if (now < 0) {
        return -EIO;
    }
    if (now >= target) {
        return 0;
    }
    if ((target - now) > 5000000000LL) {
        return -EINVAL;
    }

    (void)prctl(PR_SET_TIMERSLACK, 1UL, 0, 0, 0);

    int eintr_count = 0;
    while ((target - now) > spin) {
        int64_t sleep_target = target - spin;
        struct timespec ts;
        ts.tv_sec = (time_t)(sleep_target / 1000000000LL);
        ts.tv_nsec = (long)(sleep_target % 1000000000LL);
        int rc = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
        if (rc != 0 && rc != EINTR) {
            return -rc;
        }
        now = monotonic_ns();
        if (now < 0) {
            return -EIO;
        }
        if (rc == EINTR && now < sleep_target && ++eintr_count >= 16) {
            return -EINTR;
        }
    }

    for (;;) {
        now = monotonic_ns();
        if (now < 0) {
            return -EIO;
        }
        if (now >= target) {
            break;
        }
#if defined(__aarch64__) || defined(__arm__)
        __asm__ __volatile__("yield" ::: "memory");
#endif
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeWrite(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray data, jint offset, jint length) {
    (void)clazz;
    if (fd < 0 || data == NULL || offset < 0 || length < 0) return -EINVAL;
    if (length == 0) return 0;
    jsize cap = (*env)->GetArrayLength(env, data);
    if (offset > cap || length > cap - offset) return -EINVAL;

    jbyte stack_buf[4096];
    jbyte *heap_buf = NULL;
    const jbyte *bytes;
    if (length <= (jint)sizeof(stack_buf)) {
        (*env)->GetByteArrayRegion(env, data, offset, length, stack_buf);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return -EINVAL;
        }
        bytes = stack_buf;
    } else {
        heap_buf = (jbyte *)malloc((size_t)length);
        if (!heap_buf) return -ENOMEM;
        (*env)->GetByteArrayRegion(env, data, offset, length, heap_buf);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            free(heap_buf);
            return -EINVAL;
        }
        bytes = heap_buf;
    }

    uint64_t deadline = monotonic_ms() + 1000u;
    int total = 0;
    while (total < length) {
        ssize_t n = write(fd, bytes + total, (size_t)(length - total));
        if (n == 0) {
            if (total == 0) total = -EIO;
            break;
        }
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                uint64_t now = monotonic_ms();
                if (now >= deadline) {
                    total = (total > 0) ? total : -ETIMEDOUT;
                    break;
                }
                int rem = (int)(deadline - now);
                if (rem > 50) rem = 50;
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                int pr = poll(&pfd, 1, rem);
                if (pr < 0 && errno != EINTR) {
                    if (total == 0) total = -errno;
                    break;
                }
                if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
                    if (total == 0) total = -EIO;
                    break;
                }
                continue;
            }
            if (total == 0) total = -errno;
            break;
        }
        total += (int)n;
    }

    if (heap_buf) free(heap_buf);
    return total;
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeClosePty(
    JNIEnv *env, jclass clazz, jint master_fd, jint slave_fd) {
    (void)env;
    (void)clazz;
    if (master_fd >= 0) close(master_fd);
    if (slave_fd >= 0) close(slave_fd);
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeFlushPty(
    JNIEnv *env, jclass clazz, jint master_fd, jint slave_fd,
    jboolean flush_tx, jboolean flush_rx) {
    (void)env;
    (void)clazz;
    /* Linux PTY directions:
     *   Wine -> USB (TX) queues into master_fd's input buffer -> tcflush(master_fd, TCIFLUSH)
     *   USB -> Wine (RX) queues into slave_fd's input buffer  -> tcflush(slave_fd, TCIFLUSH)
     */
    if (flush_tx && master_fd >= 0) tcflush(master_fd, TCIFLUSH);
    if (flush_rx && slave_fd >= 0) tcflush(slave_fd, TCIFLUSH);
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeBindUnixServer(
    JNIEnv *env, jclass clazz, jstring socket_path) {
    (void)clazz;
    if (!socket_path) return -EINVAL;
    const char *path = (*env)->GetStringUTFChars(env, socket_path, NULL);
    if (!path) return -ENOMEM;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        int err = -errno;
        (*env)->ReleaseStringUTFChars(env, socket_path, path);
        return err;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) {
        close(fd);
        (*env)->ReleaseStringUTFChars(env, socket_path, path);
        return -ENAMETOOLONG;
    }
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);
    unlink(path);

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int err = -errno;
        close(fd);
        (*env)->ReleaseStringUTFChars(env, socket_path, path);
        return err;
    }
    chmod(path, 0600);

    if (listen(fd, 8) != 0) {
        int err = -errno;
        close(fd);
        unlink(path);
        (*env)->ReleaseStringUTFChars(env, socket_path, path);
        return err;
    }

    (*env)->ReleaseStringUTFChars(env, socket_path, path);
    return fd;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeAcceptUnixClient(
    JNIEnv *env, jclass clazz, jint server_fd, jint timeout_ms) {
    (void)env;
    (void)clazz;
    if (server_fd < 0) return -EINVAL;

    struct pollfd pfd = { .fd = server_fd, .events = POLLIN, .revents = 0 };
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr < 0) {
        return (errno == EINTR) ? -EAGAIN : -errno;
    }
    if (pr == 0) {
        return -EAGAIN;
    }
    if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
        return -EBADF;
    }

    int client = accept4(server_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
    if (client < 0) {
        if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) {
            return -EAGAIN;
        }
        return -errno;
    }
    struct ucred cred;
    socklen_t cred_len = sizeof(cred);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &cred, &cred_len) != 0 ||
        cred_len != sizeof(cred) ||
        cred.uid != getuid()) {
        close(client);
        return -EAGAIN;
    }
    return client;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeReadExact(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray buffer, jint offset, jint length, jint timeout_ms) {
    (void)clazz;
    if (fd < 0 || buffer == NULL || offset < 0 || length < 0) return -EINVAL;
    if (length == 0) return 0;

    jsize cap = (*env)->GetArrayLength(env, buffer);
    if (offset > cap || length > cap - offset) return -EINVAL;

    jbyte stack_buf[4096];
    jbyte *heap_buf = NULL;
    jbyte *dst;
    if (length <= (jint)sizeof(stack_buf)) {
        dst = stack_buf;
    } else {
        heap_buf = (jbyte *)malloc((size_t)length);
        if (!heap_buf) return -ENOMEM;
        dst = heap_buf;
    }

    uint64_t wait_ms = timeout_ms > 0 ? (uint64_t)timeout_ms : 1000u;
    uint64_t deadline = monotonic_ms() + wait_ms;
    int extended_for_partial = 0;
    int total = 0;
    int is_sock = 1;
    int fd_nonblock = 1;
    int need_poll = 0;
    while (total < length) {
        if (need_poll) {
            uint64_t now = monotonic_ms();
            if (now >= deadline) {
                if (total == 0) {
                    total = -ETIMEDOUT;
                    break;
                }
                if (!extended_for_partial) {
                    extended_for_partial = 1;
                    deadline = now + 2000u;
                } else {
                    total = -ECONNRESET;
                    break;
                }
            }
            uint64_t diff = deadline - now;
            int rem = (diff > 60000u) ? 60000 : (int)diff;
            struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
            int pr = poll(&pfd, 1, rem);
            if (pr < 0) {
                if (errno == EINTR) continue;
                total = -errno;
                break;
            }
            if (pr == 0) {
                if (total == 0) {
                    total = -ETIMEDOUT;
                    break;
                }
                if (!extended_for_partial) {
                    extended_for_partial = 1;
                    deadline = monotonic_ms() + 2000u;
                    continue;
                }
                total = -ECONNRESET;
                break;
            }
            if ((pfd.revents & (POLLERR | POLLNVAL)) != 0) {
                total = -EIO;
                break;
            }
            if ((pfd.revents & POLLHUP) != 0 && (pfd.revents & POLLIN) == 0) {
                total = (total == 0) ? 0 : -ECONNRESET;
                break;
            }
            need_poll = 0;
        }

        ssize_t n;
        if (is_sock) {
            n = recv(fd, dst + total, (size_t)(length - total), MSG_DONTWAIT);
            if (n < 0 && errno == ENOTSOCK) {
                is_sock = 0;
                int fl = fcntl(fd, F_GETFL, 0);
                if (fl < 0 || (fl & O_NONBLOCK) == 0) {
                    fd_nonblock = 0;
                    need_poll = 1;
                    continue;
                }
                n = read(fd, dst + total, (size_t)(length - total));
            }
        } else {
            n = read(fd, dst + total, (size_t)(length - total));
        }

        if (n < 0) {
            if (errno == EINTR) {
                if (!fd_nonblock) need_poll = 1;
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                need_poll = 1;
                continue;
            }
            total = -errno;
            break;
        }
        if (n == 0) {
            if (total == 0) {
                total = 0;
            } else {
                total = -ECONNRESET;
            }
            break;
        }
        total += (int)n;
        if (total < length) {
            if (!extended_for_partial) {
                uint64_t min_deadline = monotonic_ms() + 2000u;
                if (deadline < min_deadline) {
                    deadline = min_deadline;
                }
                extended_for_partial = 1;
            }
            if (!fd_nonblock) {
                need_poll = 1;
            }
        }
    }

    if (total > 0) {
        (*env)->SetByteArrayRegion(env, buffer, offset, (jsize)total, dst);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            total = -EINVAL;
        }
    }
    if (heap_buf) free(heap_buf);
    return total;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeWriteAll(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray data, jint offset, jint length, jint timeout_ms) {
    (void)clazz;
    if (fd < 0 || data == NULL || offset < 0 || length < 0) return -EINVAL;
    if (length == 0) return 0;

    jsize cap = (*env)->GetArrayLength(env, data);
    if (offset > cap || length > cap - offset) return -EINVAL;

    jbyte stack_buf[4096];
    jbyte *heap_buf = NULL;
    const jbyte *src;
    if (length <= (jint)sizeof(stack_buf)) {
        (*env)->GetByteArrayRegion(env, data, offset, length, stack_buf);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return -EINVAL;
        }
        src = stack_buf;
    } else {
        heap_buf = (jbyte *)malloc((size_t)length);
        if (!heap_buf) return -ENOMEM;
        (*env)->GetByteArrayRegion(env, data, offset, length, heap_buf);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            free(heap_buf);
            return -EINVAL;
        }
        src = heap_buf;
    }

    uint64_t wait_ms = timeout_ms > 0 ? (uint64_t)timeout_ms : 2000u;
    uint64_t deadline = monotonic_ms() + wait_ms;
    int total = 0;
    while (total < length) {
        ssize_t n = send(fd, src + total, (size_t)(length - total), MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0 && errno == ENOTSOCK) {
            n = write(fd, src + total, (size_t)(length - total));
        }
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                uint64_t now = monotonic_ms();
                if (now >= deadline) {
                    total = -ETIMEDOUT;
                    break;
                }
                uint64_t diff = deadline - now;
                int rem = (diff > 100u) ? 100 : (int)diff;
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                int pr = poll(&pfd, 1, rem);
                if (pr < 0 && errno != EINTR) {
                    total = -errno;
                    break;
                }
                if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
                    total = -EPIPE;
                    break;
                }
                continue;
            }
            total = -errno;
            break;
        }
        if (n == 0) {
            total = -ECONNRESET;
            break;
        }
        total += (int)n;
    }

    if (heap_buf) free(heap_buf);
    return total;
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeShutdownFd(
    JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) shutdown(fd, SHUT_RDWR);
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeCloseFd(
    JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) close(fd);
}
