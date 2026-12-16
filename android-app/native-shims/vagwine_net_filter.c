#define _GNU_SOURCE
#include <ctype.h>
#include <dlfcn.h>
#include <netdb.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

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

static int should_allow_net(void) {
    const char *v = getenv("VAGWINE_ALLOW_NET");
    return (v != NULL && strcmp(v, "1") == 0);
}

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
    if (!host || !*host || should_allow_net()) return 0;

    char clean[512];
    size_t len = strlen(host);
    if (len >= sizeof(clean)) len = sizeof(clean) - 1;
    memcpy(clean, host, len);
    clean[len] = '\0';
    while (len > 0 && clean[len - 1] == '.') {
        clean[--len] = '\0';
    }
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

typedef int (*fn_getaddrinfo_t)(const char *, const char *, const struct addrinfo *, struct addrinfo **);
typedef struct hostent *(*fn_gethostbyname_t)(const char *);
typedef struct hostent *(*fn_gethostbyname2_t)(const char *, int);
typedef int (*fn_gethostbyname_r_t)(const char *, struct hostent *, char *, size_t, struct hostent **, int *);
typedef int (*fn_gethostbyname2_r_t)(const char *, int, struct hostent *, char *, size_t, struct hostent **, int *);

int getaddrinfo(const char *node, const char *service, const struct addrinfo *hints, struct addrinfo **res) {
    if (is_blocked_host(node)) {
        fprintf(stderr, "[vagwine-net] Blocked getaddrinfo(%s)\n", node);
        if (res) *res = NULL;
        return EAI_NONAME;
    }
    static fn_getaddrinfo_t real_fn = NULL;
    if (!real_fn) real_fn = (fn_getaddrinfo_t)dlsym(RTLD_NEXT, "getaddrinfo");
    if (!real_fn) return EAI_SYSTEM;
    return real_fn(node, service, hints, res);
}

struct hostent *gethostbyname(const char *name) {
    if (is_blocked_host(name)) {
        fprintf(stderr, "[vagwine-net] Blocked gethostbyname(%s)\n", name);
        h_errno = HOST_NOT_FOUND;
        return NULL;
    }
    static fn_gethostbyname_t real_fn = NULL;
    if (!real_fn) real_fn = (fn_gethostbyname_t)dlsym(RTLD_NEXT, "gethostbyname");
    if (!real_fn) {
        h_errno = NO_RECOVERY;
        return NULL;
    }
    return real_fn(name);
}

struct hostent *gethostbyname2(const char *name, int af) {
    if (is_blocked_host(name)) {
        fprintf(stderr, "[vagwine-net] Blocked gethostbyname2(%s)\n", name);
        h_errno = HOST_NOT_FOUND;
        return NULL;
    }
    static fn_gethostbyname2_t real_fn = NULL;
    if (!real_fn) real_fn = (fn_gethostbyname2_t)dlsym(RTLD_NEXT, "gethostbyname2");
    if (!real_fn) {
        h_errno = NO_RECOVERY;
        return NULL;
    }
    return real_fn(name, af);
}

int gethostbyname_r(const char *name, struct hostent *ret, char *buf, size_t buflen, struct hostent **result, int *h_errnop) {
    if (is_blocked_host(name)) {
        fprintf(stderr, "[vagwine-net] Blocked gethostbyname_r(%s)\n", name);
        if (result) *result = NULL;
        if (h_errnop) *h_errnop = HOST_NOT_FOUND;
        return 1;
    }
    static fn_gethostbyname_r_t real_fn = NULL;
    if (!real_fn) real_fn = (fn_gethostbyname_r_t)dlsym(RTLD_NEXT, "gethostbyname_r");
    if (!real_fn) return -1;
    return real_fn(name, ret, buf, buflen, result, h_errnop);
}

int gethostbyname2_r(const char *name, int af, struct hostent *ret, char *buf, size_t buflen, struct hostent **result, int *h_errnop) {
    if (is_blocked_host(name)) {
        fprintf(stderr, "[vagwine-net] Blocked gethostbyname2_r(%s)\n", name);
        if (result) *result = NULL;
        if (h_errnop) *h_errnop = HOST_NOT_FOUND;
        return 1;
    }
    static fn_gethostbyname2_r_t real_fn = NULL;
    if (!real_fn) real_fn = (fn_gethostbyname2_r_t)dlsym(RTLD_NEXT, "gethostbyname2_r");
    if (!real_fn) return -1;
    return real_fn(name, af, ret, buf, buflen, result, h_errnop);
}
