#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>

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
        default: return (int)s;
    }
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeOpenPty(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    int master = posix_openpt(O_RDWR | O_NOCTTY);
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

    int slave = open(slave_path, O_RDWR | O_NOCTTY);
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

    chmod(slave_path, 0666);

    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray result = (*env)->NewObjectArray(env, 3, strCls, NULL);
    char buf[32];
    snprintf(buf, sizeof(buf), "%d", master);
    (*env)->SetObjectArrayElement(env, result, 0, (*env)->NewStringUTF(env, buf));
    snprintf(buf, sizeof(buf), "%d", slave);
    (*env)->SetObjectArrayElement(env, result, 1, (*env)->NewStringUTF(env, buf));
    (*env)->SetObjectArrayElement(env, result, 2, (*env)->NewStringUTF(env, slave_path));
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
Java_io_github_trespssr_vagwine_usb_NativePty_nativeWrite(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray data, jint length) {
    (void)clazz;
    if (fd < 0 || data == NULL || length <= 0) return 0;

    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -ENOMEM;

    int total = 0;
    while (total < length) {
        ssize_t n = write(fd, bytes + total, (size_t)(length - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                poll(&pfd, 1, 50);
                continue;
            }
            total = -errno;
            break;
        }
        total += (int)n;
    }

    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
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
    chmod(path, 0666);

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

    int client = accept(server_fd, NULL, NULL);
    if (client < 0) {
        return -errno;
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
    if (offset + length > cap) return -EINVAL;

    jbyte *dst = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (!dst) return -ENOMEM;

    int total = 0;
    while (total < length) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, timeout_ms);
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
            continue;
        }
        ssize_t n = read(fd, dst + offset + total, (size_t)(length - total));
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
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
    }

    (*env)->ReleaseByteArrayElements(env, buffer, dst, 0);
    return total;
}

JNIEXPORT jint JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeWriteAll(
    JNIEnv *env, jclass clazz, jint fd, jbyteArray data, jint offset, jint length) {
    (void)clazz;
    if (fd < 0 || data == NULL || offset < 0 || length < 0) return -EINVAL;
    if (length == 0) return 0;

    jsize cap = (*env)->GetArrayLength(env, data);
    if (offset + length > cap) return -EINVAL;

    jbyte *src = (*env)->GetByteArrayElements(env, data, NULL);
    if (!src) return -ENOMEM;

    int total = 0;
    while (total < length) {
        ssize_t n = write(fd, src + offset + total, (size_t)(length - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            total = -errno;
            break;
        }
        total += (int)n;
    }

    (*env)->ReleaseByteArrayElements(env, data, src, JNI_ABORT);
    return total;
}

JNIEXPORT void JNICALL
Java_io_github_trespssr_vagwine_usb_NativePty_nativeCloseFd(
    JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) close(fd);
}
