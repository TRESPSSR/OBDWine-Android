#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/hidraw.h>
#include <netdb.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

static int test_dns(const char *host) {
    struct addrinfo hints;
    struct addrinfo *res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    int rc = getaddrinfo(host, NULL, &hints, &res);
    if (rc != 0 || res == NULL) {
        printf("DNS_BLOCKED host=%s rc=%d\n", host, rc);
        return 0;
    }
    char ip[INET6_ADDRSTRLEN] = "unknown";
    if (res->ai_family == AF_INET) {
        struct sockaddr_in *sin = (struct sockaddr_in *)res->ai_addr;
        inet_ntop(AF_INET, &sin->sin_addr, ip, sizeof(ip));
    } else if (res->ai_family == AF_INET6) {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)res->ai_addr;
        inet_ntop(AF_INET6, &sin6->sin6_addr, ip, sizeof(ip));
    }
    freeaddrinfo(res);
    printf("DNS_RESOLVED host=%s ip=%s\n", host, ip);
    return 1;
}

static int test_hidraw(const char *path) {
    int saw_dir_entry = 0;
    DIR *d = opendir("/dev");
    if (d != NULL) {
        struct dirent *de;
        const char *base = strrchr(path, '/');
        base = base ? base + 1 : path;
        while ((de = readdir(d)) != NULL) {
            if (strcmp(de->d_name, base) == 0) {
                saw_dir_entry = 1;
                break;
            }
        }
        closedir(d);
    }

    int fd = open(path, O_RDWR | O_NONBLOCK);
    if (fd < 0) {
        fprintf(stderr, "HIDRAW_OPEN_FAIL path=%s dir_seen=%d errno=%d (%s)\n",
                path, saw_dir_entry, errno, strerror(errno));
        return 2;
    }

    struct hidraw_devinfo info;
    memset(&info, 0, sizeof(info));
    if (ioctl(fd, HIDIOCGRAWINFO, &info) != 0) {
        fprintf(stderr, "HIDRAW_IOCTL_INFO_FAIL errno=%d (%s)\n", errno, strerror(errno));
        close(fd);
        return 3;
    }

    int rdesc_size = 0;
    if (ioctl(fd, HIDIOCGRDESCSIZE, &rdesc_size) != 0) {
        fprintf(stderr, "HIDRAW_IOCTL_RDESCSIZE_FAIL errno=%d (%s)\n", errno, strerror(errno));
        close(fd);
        return 4;
    }

    struct hidraw_report_descriptor rdesc;
    memset(&rdesc, 0, sizeof(rdesc));
    if (rdesc_size < 0) rdesc_size = 0;
    rdesc.size = (unsigned int)(rdesc_size > HID_MAX_DESCRIPTOR_SIZE ? HID_MAX_DESCRIPTOR_SIZE : rdesc_size);
    if (rdesc.size > 0 && ioctl(fd, HIDIOCGRDESC, &rdesc) != 0) {
        fprintf(stderr, "HIDRAW_IOCTL_RDESC_FAIL errno=%d (%s)\n", errno, strerror(errno));
        close(fd);
        return 5;
    }

    char name[128] = "unknown";
    if (ioctl(fd, HIDIOCGRAWNAME(sizeof(name)), name) < 0) {
        snprintf(name, sizeof(name), "unnamed");
    }

    close(fd);
    printf("HIDRAW_OK dir_seen=%d vid=0x%04x pid=0x%04x rdesc=%d name=%s\n",
           saw_dir_entry,
           (unsigned int)(info.vendor & 0xFFFF),
           (unsigned int)(info.product & 0xFFFF),
           rdesc_size,
           name);
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "--dns") == 0) {
        return test_dns(argv[2]);
    }
    if (argc >= 3 && strcmp(argv[1], "--hidraw") == 0) {
        return test_hidraw(argv[2]);
    }
    fprintf(stderr, "Usage: hidraw_probe --dns <host> | --hidraw <path>\n");
    return 64;
}
