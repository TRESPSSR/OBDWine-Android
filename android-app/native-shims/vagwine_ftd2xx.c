#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <windows.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef PVOID FT_HANDLE;
typedef ULONG FT_STATUS;
typedef ULONG FT_DEVICE;

enum {
    FT_OK = 0,
    FT_INVALID_HANDLE = 1,
    FT_DEVICE_NOT_FOUND = 2,
    FT_DEVICE_NOT_OPENED = 3,
    FT_IO_ERROR = 4,
    FT_INSUFFICIENT_RESOURCES = 5,
    FT_INVALID_PARAMETER = 6,
    FT_INVALID_BAUD_RATE = 7,
    FT_NOT_SUPPORTED = 17,
    FT_OTHER_ERROR = 18
};

#define FT_LIST_NUMBER_ONLY 0x80000000u
#define FT_LIST_BY_INDEX    0x40000000u
#define FT_LIST_ALL         0x20000000u
#define FT_OPEN_BY_SERIAL_NUMBER 1u
#define FT_OPEN_BY_DESCRIPTION   2u
#define FT_OPEN_BY_LOCATION      4u

#define FT_EVENT_RXCHAR 1u
#define FT_EVENT_MODEM_STATUS 2u

#define RPC_MAGIC 0x56465444u /* "VFTD" */

enum {
    CMD_LIST_INFO        = 0x01,
    CMD_OPEN             = 0x02,
    CMD_CLOSE            = 0x03,
    CMD_RESET            = 0x04,
    CMD_PURGE            = 0x05,
    CMD_SET_BAUD         = 0x06,
    CMD_SET_DIVISOR      = 0x07,
    CMD_SET_DATA         = 0x08,
    CMD_SET_FLOW         = 0x09,
    CMD_SET_MODEM_CTRL   = 0x0A,
    CMD_SET_LATENCY      = 0x0B,
    CMD_GET_LATENCY      = 0x0C,
    CMD_SET_CHARS        = 0x0D,
    CMD_SET_BITMODE      = 0x0E,
    CMD_GET_BITMODE      = 0x0F,
    CMD_GET_MODEM_STATUS = 0x10,
    CMD_GET_STATUS       = 0x11,
    CMD_READ             = 0x12,
    CMD_WRITE            = 0x13,
    CMD_READ_EE          = 0x14,
    CMD_WAIT_EVENT       = 0x15,
    CMD_AUTH             = 0x1A,
    CMD_GET_QUEUE_STATUS = 0x1B,
    CMD_SET_TIMEOUTS     = 0x1C
};

#define FLAG_RX_PUMP 0x0001u

#pragma pack(push, 1)
typedef struct {
    uint32_t magic;
    uint16_t cmd;
    uint16_t flags;
    uint32_t handle;
    uint32_t len;
} RpcReqHeader;

typedef struct {
    uint32_t magic;
    uint32_t status;
    uint32_t len;
} RpcRespHeader;

typedef struct {
    uint32_t count;
    uint32_t flags;
    uint32_t type;
    uint32_t id;
    uint32_t loc_id;
    char serial[16];
    char description[64];
    char manufacturer[32];
} RpcDeviceInfoPayload;
#pragma pack(pop)

#define RPC_DEVICE_INFO_MIN_LEN 100u

typedef struct {
    DWORD Flags;
    DWORD Type;
    DWORD ID;
    DWORD LocId;
    char SerialNumber[16];
    char Description[64];
    FT_HANDLE ftHandle;
} FT_DEVICE_LIST_INFO_NODE_COMPAT;

typedef struct {
    DWORD Signature1;
    DWORD Signature2;
    DWORD Version;
    WORD VendorId;
    WORD ProductId;
    char *Manufacturer;
    char *ManufacturerId;
    char *Description;
    char *SerialNumber;
    WORD MaxPower;
    WORD PnP;
    WORD SelfPowered;
    WORD RemoteWakeup;
} FT_PROGRAM_DATA_COMPAT;

#define MAX_FT_SLOTS 16u
#define RX_BUF_CAP 65536u
#define TX_BUF_CAP 8192u
#define TX_SHORT_WRITE_MAX_RETRIES 8u
#define ASYNC_TX_MIN_BAUD 38400u
#define FT_HANDLE_TAG_MASK 0xFFFF0000u
#define FT_HANDLE_TAG_VAL  0x46540000u

typedef struct FtDeviceCtx {
    int in_use;
    int cs_inited;
    uint32_t slot_idx;
    uint32_t gen;
    uint32_t broker_handle;
    SOCKET ctrl_sock;
    SOCKET status_sock;
    SOCKET rx_sock;
    SOCKET ev_sock;
    SOCKET wait_sock;
    DWORD ctrl_sock_to;
    DWORD status_sock_to;
    DWORD rx_sock_to;
    CRITICAL_SECTION sock_cs;
    CRITICAL_SECTION ctrl_cs;
    CRITICAL_SECTION status_cs;
    CRITICAL_SECTION tx_cs;
    CRITICAL_SECTION rx_io_cs;
    CRITICAL_SECTION rx_buf_cs;
    CRITICAL_SECTION ev_cs;
    CRITICAL_SECTION wait_cs;
    CRITICAL_SECTION w32_cs;
    HANDLE rx_data_ev;
    HANDLE rx_space_ev;
    HANDLE rx_purge_ev;
    HANDLE wait_cancel_ev;
    HANDLE tx_data_ev;
    HANDLE tx_space_ev;
    HANDLE tx_drained_ev;
    volatile LONG read_timeout_ms;
    volatile LONG write_timeout_ms;
    HANDLE event_handle;
    DWORD event_mask;
    DWORD wait_mask;
    volatile LONG wait_cancel_gen;
    DCB w32_dcb;
    COMMTIMEOUTS w32_timeouts;
    int w32_timeouts_set;
    DWORD w32_comm_mask;
    DWORD w32_last_error;
    volatile LONG closing;
    volatile LONG refcount;
    HANDLE event_thread;
    HANDLE rx_pump_thread;
    volatile LONG rx_pump_active;
    volatile LONG rx_dead;
    uint32_t rx_purging;
    int rx_char_event_pending;
    volatile LONG empty_poll_streak;
    uint32_t modem_status_cache;
    DWORD modem_status_ts_ms;
    volatile LONG modem_status_valid;
    volatile LONG modem_status_gen;
    HANDLE tx_pump_thread;
    volatile LONG tx_pump_active;
    volatile LONG tx_dead;
    volatile LONG tx_error;
    volatile LONG tx_purge_gen;
    volatile LONG last_baud;
    volatile LONG break_active;
    uint32_t tx_head;
    uint32_t tx_tail;
    uint32_t tx_count;
    int tx_in_flight;
    uint32_t tx_in_flight_bytes;
    uint8_t tx_buf[TX_BUF_CAP];
    uint8_t tx_rpc_buf[TX_BUF_CAP];
    uint32_t rx_head;
    uint32_t rx_tail;
    uint32_t rx_count;
    uint32_t rx_purge_gen;
    uint8_t rx_buf[RX_BUF_CAP];
    uint8_t rx_rpc_buf[RX_BUF_CAP];
} FtDeviceCtx;

static CRITICAL_SECTION g_lock;
static FtDeviceCtx g_slots[MAX_FT_SLOTS];
static volatile LONG g_wsa_ready = 0;
static volatile LONG g_debug_enabled = -1;

static void copy_cstr_bounded(char *dst, const char *src, size_t max_bytes) {
    if (!dst || max_bytes == 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }
    size_t len = strnlen(src, max_bytes - 1);
    if (len > 0) memcpy(dst, src, len);
    dst[len] = '\0';
}

static FT_HANDLE encode_handle(uint32_t slot, uint32_t gen) {
    uint32_t val = FT_HANDLE_TAG_VAL | ((gen & 0xFFFu) << 4) | (slot & 0xFu);
    return (FT_HANDLE)(uintptr_t)val;
}

static FtDeviceCtx *acquire_handle(FT_HANDLE h) {
    if (!h || h == INVALID_HANDLE_VALUE) return NULL;
    uint64_t raw64 = (uint64_t)(uintptr_t)h;
    if ((raw64 >> 32) != 0) return NULL;
    uint32_t val = (uint32_t)raw64;
    if ((val & FT_HANDLE_TAG_MASK) != FT_HANDLE_TAG_VAL) return NULL;
    uint32_t slot = val & 0xFu;
    uint32_t gen = (val >> 4) & 0xFFFu;
    if (slot >= MAX_FT_SLOTS || gen == 0u) return NULL;
    EnterCriticalSection(&g_lock);
    FtDeviceCtx *ctx = &g_slots[slot];
    if (!ctx->in_use || ctx->closing || ctx->gen != gen) {
        LeaveCriticalSection(&g_lock);
        return NULL;
    }
    InterlockedIncrement(&ctx->refcount);
    LeaveCriticalSection(&g_lock);
    return ctx;
}

static void release_handle(FtDeviceCtx *ctx) {
    if (ctx) InterlockedDecrement(&ctx->refcount);
}

static void local_rx_clear(FtDeviceCtx *ctx) {
    ctx->rx_head = 0;
    ctx->rx_tail = 0;
    ctx->rx_count = 0;
}

static void local_rx_purge(FtDeviceCtx *ctx) {
    EnterCriticalSection(&ctx->rx_buf_cs);
    local_rx_clear(ctx);
    ctx->rx_purge_gen++;
    ctx->rx_char_event_pending = 0;
    if (!InterlockedCompareExchange(&ctx->rx_dead, 0, 0) &&
        !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        if (ctx->rx_data_ev) ResetEvent(ctx->rx_data_ev);
    } else {
        if (ctx->rx_data_ev) SetEvent(ctx->rx_data_ev);
    }
    if (ctx->rx_purging == 0u || InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        if (ctx->rx_space_ev) SetEvent(ctx->rx_space_ev);
    }
    if (ctx->rx_purge_ev) SetEvent(ctx->rx_purge_ev);
    LeaveCriticalSection(&ctx->rx_buf_cs);
}

static void local_rx_purge_begin(FtDeviceCtx *ctx) {
    EnterCriticalSection(&ctx->rx_buf_cs);
    ctx->rx_purging++;
    ctx->rx_purge_gen++;
    local_rx_clear(ctx);
    ctx->rx_char_event_pending = 0;
    if (!InterlockedCompareExchange(&ctx->rx_dead, 0, 0) &&
        !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        if (ctx->rx_data_ev) ResetEvent(ctx->rx_data_ev);
        if (ctx->rx_space_ev) ResetEvent(ctx->rx_space_ev);
    }
    if (ctx->rx_purge_ev) SetEvent(ctx->rx_purge_ev);
    LeaveCriticalSection(&ctx->rx_buf_cs);
}

static void local_rx_purge_end(FtDeviceCtx *ctx) {
    EnterCriticalSection(&ctx->rx_buf_cs);
    if (ctx->rx_purging > 0u) ctx->rx_purging--;
    ctx->rx_purge_gen++;
    local_rx_clear(ctx);
    ctx->rx_char_event_pending = 0;
    if (!InterlockedCompareExchange(&ctx->rx_dead, 0, 0) &&
        !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        if (ctx->rx_data_ev) ResetEvent(ctx->rx_data_ev);
    }
    if ((ctx->rx_purging == 0u && ctx->rx_count < RX_BUF_CAP) ||
        InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        if (ctx->rx_space_ev) SetEvent(ctx->rx_space_ev);
    }
    LeaveCriticalSection(&ctx->rx_buf_cs);
}

static void mark_rx_dead(FtDeviceCtx *ctx) {
    InterlockedExchange(&ctx->rx_dead, 1);
    EnterCriticalSection(&ctx->rx_buf_cs);
    local_rx_clear(ctx);
    ctx->rx_purge_gen++;
    ctx->rx_char_event_pending = 0;
    if (ctx->rx_data_ev) SetEvent(ctx->rx_data_ev);
    if (ctx->rx_space_ev) SetEvent(ctx->rx_space_ev);
    if (ctx->rx_purge_ev) SetEvent(ctx->rx_purge_ev);
    LeaveCriticalSection(&ctx->rx_buf_cs);
    if (ctx->wait_cancel_ev) SetEvent(ctx->wait_cancel_ev);
}

static void local_tx_clear(FtDeviceCtx *ctx) {
    ctx->tx_head = 0u;
    ctx->tx_tail = 0u;
    ctx->tx_count = 0u;
}

static uint32_t local_tx_pop(FtDeviceCtx *ctx, uint8_t *dst, uint32_t want) {
    uint32_t n = (want < ctx->tx_count) ? want : ctx->tx_count;
    if (n == 0u) return 0u;
    uint32_t first = TX_BUF_CAP - ctx->tx_head;
    if (n < first) first = n;
    memcpy(dst, ctx->tx_buf + ctx->tx_head, first);
    uint32_t second = n - first;
    if (second > 0u) {
        memcpy(dst + first, ctx->tx_buf, second);
    }
    ctx->tx_head = (ctx->tx_head + n) % TX_BUF_CAP;
    ctx->tx_count -= n;
    return n;
}

static uint32_t local_tx_push(FtDeviceCtx *ctx, const uint8_t *src, uint32_t len) {
    uint32_t space = TX_BUF_CAP - ctx->tx_count;
    uint32_t n = (len < space) ? len : space;
    if (n == 0u) return 0u;
    uint32_t first = TX_BUF_CAP - ctx->tx_tail;
    if (n < first) first = n;
    memcpy(ctx->tx_buf + ctx->tx_tail, src, first);
    uint32_t second = n - first;
    if (second > 0u) {
        memcpy(ctx->tx_buf, src + first, second);
    }
    ctx->tx_tail = (ctx->tx_tail + n) % TX_BUF_CAP;
    ctx->tx_count += n;
    return n;
}

static uint32_t local_rx_pop(FtDeviceCtx *ctx, uint8_t *dst, uint32_t want) {
    uint32_t n = (want < ctx->rx_count) ? want : ctx->rx_count;
    if (n == 0) return 0;
    uint32_t first = RX_BUF_CAP - ctx->rx_head;
    if (n < first) first = n;
    memcpy(dst, ctx->rx_buf + ctx->rx_head, first);
    uint32_t second = n - first;
    if (second > 0) {
        memcpy(dst + first, ctx->rx_buf, second);
    }
    ctx->rx_head = (ctx->rx_head + n) % RX_BUF_CAP;
    ctx->rx_count -= n;
    return n;
}

static void local_rx_push(FtDeviceCtx *ctx, const uint8_t *src, uint32_t len) {
    if (len == 0) return;
    if (len >= RX_BUF_CAP) {
        src += (len - RX_BUF_CAP);
        len = RX_BUF_CAP;
        local_rx_clear(ctx);
    } else if (ctx->rx_count + len > RX_BUF_CAP) {
        uint32_t drop = ctx->rx_count + len - RX_BUF_CAP;
        ctx->rx_head = (ctx->rx_head + drop) % RX_BUF_CAP;
        ctx->rx_count -= drop;
    }
    uint32_t first = RX_BUF_CAP - ctx->rx_tail;
    if (len < first) first = len;
    memcpy(ctx->rx_buf + ctx->rx_tail, src, first);
    uint32_t second = len - first;
    if (second > 0) {
        memcpy(ctx->rx_buf, src + first, second);
    }
    ctx->rx_tail = (ctx->rx_tail + len) % RX_BUF_CAP;
    ctx->rx_count += len;
}

static int debug_on(void) {
    LONG cur = g_debug_enabled;
    if (cur >= 0) return (int)cur;
    char buf[16] = {0};
    DWORD n = GetEnvironmentVariableA("VAGWINE_FTDI_DEBUG", buf, sizeof(buf));
    int on = (n > 0 && buf[0] == '1') ? 1 : 0;
    g_debug_enabled = on;
    return on;
}

static uint16_t get_broker_port(void) {
    char buf[32] = {0};
    DWORD n = GetEnvironmentVariableA("VAGWINE_FTDI_PORT", buf, sizeof(buf));
    if (n == 0 || n >= sizeof(buf)) return 0;
    unsigned long port = strtoul(buf, NULL, 10);
    if (port == 0 || port > 65535) return 0;
    return (uint16_t)port;
}

static void ensure_wsa(void) {
    EnterCriticalSection(&g_lock);
    if (!g_wsa_ready) {
        WSADATA wsa;
        if (WSAStartup(MAKEWORD(2, 2), &wsa) == 0) {
            g_wsa_ready = 1;
        }
    }
    LeaveCriticalSection(&g_lock);
}

static int hex_nibble(char ch) {
    if (ch >= '0' && ch <= '9') return ch - '0';
    if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
    if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
    return -1;
}

static int send_all(SOCKET s, const void *buf, uint32_t len);
static int recv_all(SOCKET s, void *buf, uint32_t len);
static FT_STATUS rpc_call_sock_ex(
    SOCKET s,
    uint16_t cmd,
    uint16_t flags,
    uint32_t handle,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len,
    int *out_transport_err
);

static SOCKET connect_broker(void) {
    uint16_t port = get_broker_port();
    if (port == 0) return INVALID_SOCKET;
    ensure_wsa();
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return INVALID_SOCKET;
    BOOL one = TRUE;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof(one));
    DWORD sock_to = 5000u;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&sock_to, sizeof(sock_to));
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, (const char *)&sock_to, sizeof(sock_to));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    addr.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        closesocket(s);
        return INVALID_SOCKET;
    }

    char hex_tok[128] = {0};
    DWORD tn = GetEnvironmentVariableA("VAGWINE_FTDI_TOKEN", hex_tok, sizeof(hex_tok));
    if (tn > 0 && tn < sizeof(hex_tok) && (tn % 2u) == 0u) {
        uint8_t tok[64];
        uint32_t tok_len = (uint32_t)(tn / 2u);
        for (uint32_t i = 0; i < tok_len; i++) {
            int hi = hex_nibble(hex_tok[i * 2u]);
            int lo = hex_nibble(hex_tok[i * 2u + 1u]);
            if (hi < 0 || lo < 0) {
                closesocket(s);
                return INVALID_SOCKET;
            }
            tok[i] = (uint8_t)((hi << 4) | lo);
        }
        int terr = 0;
        FT_STATUS auth_st = rpc_call_sock_ex(s, CMD_AUTH, 0, 0, tok, tok_len, NULL, 0, NULL, &terr);
        if (terr || auth_st != FT_OK) {
            closesocket(s);
            return INVALID_SOCKET;
        }
    }
    return s;
}

#define RPC_COALESCE_MAX 4096u

static int send_all(SOCKET s, const void *buf, uint32_t len) {
    const char *p = (const char *)buf;
    uint32_t off = 0;
    while (off < len) {
        int n = send(s, p + off, (int)(len - off), 0);
        if (n == SOCKET_ERROR) {
            if (WSAGetLastError() == WSAEINTR) continue;
            return -1;
        }
        if (n <= 0) return -1;
        off += (uint32_t)n;
    }
    return 0;
}

static int recv_all(SOCKET s, void *buf, uint32_t len) {
    char *p = (char *)buf;
    uint32_t off = 0;
    while (off < len) {
        int n = recv(s, p + off, (int)(len - off), 0);
        if (n == SOCKET_ERROR) {
            if (WSAGetLastError() == WSAEINTR) continue;
            return -1;
        }
        if (n <= 0) return -1;
        off += (uint32_t)n;
    }
    return 0;
}

static FT_STATUS rpc_call_sock_ex(
    SOCKET s,
    uint16_t cmd,
    uint16_t flags,
    uint32_t handle,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len,
    int *out_transport_err
) {
    if (out_transport_err) *out_transport_err = 0;
    if (out_resp_len) *out_resp_len = 0;
    if (s == INVALID_SOCKET) {
        if (out_transport_err) *out_transport_err = 1;
        return FT_DEVICE_NOT_FOUND;
    }
    uint8_t io_buf[sizeof(RpcReqHeader) + RPC_COALESCE_MAX];
    uint32_t send_payload_len = (req_payload != NULL) ? req_len : 0u;
    RpcReqHeader req;
    req.magic = RPC_MAGIC;
    req.cmd = cmd;
    req.flags = flags;
    req.handle = handle;
    req.len = send_payload_len;
    if (send_payload_len <= RPC_COALESCE_MAX) {
        memcpy(io_buf, &req, sizeof(req));
        if (send_payload_len > 0u) {
            memcpy(io_buf + sizeof(req), req_payload, send_payload_len);
        }
        if (send_all(s, io_buf, (uint32_t)sizeof(req) + send_payload_len) != 0) {
            if (out_transport_err) *out_transport_err = 1;
            return FT_IO_ERROR;
        }
    } else {
        if (send_all(s, &req, (uint32_t)sizeof(req)) != 0 ||
            send_all(s, req_payload, send_payload_len) != 0) {
            if (out_transport_err) *out_transport_err = 1;
            return FT_IO_ERROR;
        }
    }

    /* Strict half-duplex (1 RPC in flight per socket): read header + body together when delivered in one segment. */
    uint32_t got = 0;
    while (got < (uint32_t)sizeof(RpcRespHeader)) {
        int n = recv(s, (char *)(io_buf + got), (int)((uint32_t)sizeof(io_buf) - got), 0);
        if (n == SOCKET_ERROR) {
            if (WSAGetLastError() == WSAEINTR) continue;
            if (out_transport_err) *out_transport_err = 1;
            return FT_IO_ERROR;
        }
        if (n <= 0) {
            if (out_transport_err) *out_transport_err = 1;
            return FT_IO_ERROR;
        }
        got += (uint32_t)n;
    }
    RpcRespHeader resp;
    memcpy(&resp, io_buf, sizeof(resp));
    if (resp.magic != RPC_MAGIC) {
        if (out_transport_err) *out_transport_err = 1;
        return FT_IO_ERROR;
    }
    uint32_t extra_have = got - (uint32_t)sizeof(RpcRespHeader);
    uint32_t to_read = resp.len;
    if (extra_have > to_read) {
        if (out_transport_err) *out_transport_err = 1;
        return FT_IO_ERROR;
    }
    uint32_t copied = 0;
    if (to_read > 0u) {
        uint32_t direct = (resp_buf != NULL && resp_cap > 0u)
            ? ((to_read < resp_cap) ? to_read : resp_cap)
            : 0u;
        uint32_t copy_now = (extra_have < direct) ? extra_have : direct;
        if (copy_now > 0u) {
            memcpy(resp_buf, io_buf + sizeof(RpcRespHeader), copy_now);
            copied = copy_now;
        }
        if (copied < direct) {
            uint32_t more_direct = direct - copied;
            if (recv_all(s, (uint8_t *)resp_buf + copied, more_direct) != 0) {
                if (out_transport_err) *out_transport_err = 1;
                return FT_IO_ERROR;
            }
            copied = direct;
        }
        uint32_t body_pulled = (extra_have > copied) ? extra_have : copied;
        uint32_t rem = to_read - body_pulled;
        while (rem > 0u) {
            uint32_t chunk = (rem < (uint32_t)sizeof(io_buf)) ? rem : (uint32_t)sizeof(io_buf);
            if (recv_all(s, io_buf, chunk) != 0) {
                if (out_transport_err) *out_transport_err = 1;
                return FT_IO_ERROR;
            }
            rem -= chunk;
        }
    }
    if (out_resp_len) *out_resp_len = copied;
    return (FT_STATUS)resp.status;
}

static FT_STATUS rpc_call_sock(
    SOCKET s,
    uint16_t cmd,
    uint16_t flags,
    uint32_t handle,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len
) {
    return rpc_call_sock_ex(s, cmd, flags, handle, req_payload, req_len, resp_buf, resp_cap, out_resp_len, NULL);
}

static FT_STATUS rpc_oneshot(
    uint16_t cmd,
    uint16_t flags,
    uint32_t handle,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len
) {
    SOCKET s = connect_broker();
    if (s == INVALID_SOCKET) {
        return FT_DEVICE_NOT_FOUND;
    }
    FT_STATUS st = rpc_call_sock(s, cmd, flags, handle, req_payload, req_len, resp_buf, resp_cap, out_resp_len);
    closesocket(s);
    return st;
}

static FT_STATUS rpc_ctrl(
    FtDeviceCtx *ctx,
    uint16_t cmd,
    uint16_t flags,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len
) {
    if (!ctx) return FT_INVALID_HANDLE;
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) return FT_INVALID_HANDLE;

    EnterCriticalSection(&ctx->ctrl_cs);
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        LeaveCriticalSection(&ctx->ctrl_cs);
        return FT_INVALID_HANDLE;
    }
    EnterCriticalSection(&ctx->sock_cs);
    SOCKET s = ctx->ctrl_sock;
    LeaveCriticalSection(&ctx->sock_cs);
    if (s == INVALID_SOCKET) {
        SOCKET ns = connect_broker();
        if (ns != INVALID_SOCKET) {
            EnterCriticalSection(&ctx->sock_cs);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) == 0 && ctx->ctrl_sock == INVALID_SOCKET) {
                ctx->ctrl_sock = ns;
                ctx->ctrl_sock_to = 5000u;
                s = ns;
                ns = INVALID_SOCKET;
            } else {
                s = ctx->ctrl_sock;
            }
            LeaveCriticalSection(&ctx->sock_cs);
            if (ns != INVALID_SOCKET) closesocket(ns);
        }
    }
    if (s != INVALID_SOCKET && cmd == CMD_WRITE) {
        DWORD wto = (DWORD)InterlockedCompareExchange(&ctx->write_timeout_ms, 0, 0);
        DWORD wto_sock;
        if (wto == 0u) {
            wto_sock = 7000u;
        } else if (wto >= 33000u) {
            wto_sock = 35000u;
        } else {
            wto_sock = wto + 2000u;
        }
        if (wto_sock < 5000u) wto_sock = 5000u;
        if (wto_sock != ctx->ctrl_sock_to) {
            if (setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&wto_sock, sizeof(wto_sock)) == 0 &&
                setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, (const char *)&wto_sock, sizeof(wto_sock)) == 0) {
                ctx->ctrl_sock_to = wto_sock;
            }
        }
    }
    int terr = 0;
    FT_STATUS st = rpc_call_sock_ex(
        s, cmd, flags, ctx->broker_handle,
        req_payload, req_len, resp_buf, resp_cap, out_resp_len, &terr
    );
    if (terr && s != INVALID_SOCKET) {
        SOCKET to_close = INVALID_SOCKET;
        EnterCriticalSection(&ctx->sock_cs);
        if (ctx->ctrl_sock == s) {
            to_close = ctx->ctrl_sock;
            ctx->ctrl_sock = INVALID_SOCKET;
            ctx->ctrl_sock_to = 0u;
        }
        LeaveCriticalSection(&ctx->sock_cs);
        if (to_close != INVALID_SOCKET) closesocket(to_close);
    }
    LeaveCriticalSection(&ctx->ctrl_cs);
    if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
        mark_rx_dead(ctx);
    }
    return st;
}

static FT_STATUS rpc_status_locked(
    FtDeviceCtx *ctx,
    uint16_t cmd,
    uint16_t flags,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len
) {
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) return FT_INVALID_HANDLE;
    EnterCriticalSection(&ctx->sock_cs);
    SOCKET s = ctx->status_sock;
    LeaveCriticalSection(&ctx->sock_cs);
    if (s == INVALID_SOCKET) {
        SOCKET ns = connect_broker();
        if (ns != INVALID_SOCKET) {
            DWORD sto = 5000u;
            setsockopt(ns, SOL_SOCKET, SO_RCVTIMEO, (const char *)&sto, sizeof(sto));
            setsockopt(ns, SOL_SOCKET, SO_SNDTIMEO, (const char *)&sto, sizeof(sto));
            EnterCriticalSection(&ctx->sock_cs);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) == 0 && ctx->status_sock == INVALID_SOCKET) {
                ctx->status_sock = ns;
                ctx->status_sock_to = sto;
                s = ns;
                ns = INVALID_SOCKET;
            } else {
                s = ctx->status_sock;
            }
            LeaveCriticalSection(&ctx->sock_cs);
            if (ns != INVALID_SOCKET) closesocket(ns);
        }
    }
    int terr = 0;
    FT_STATUS st = rpc_call_sock_ex(
        s, cmd, flags, ctx->broker_handle,
        req_payload, req_len, resp_buf, resp_cap, out_resp_len, &terr
    );
    if (terr && s != INVALID_SOCKET) {
        SOCKET to_close = INVALID_SOCKET;
        EnterCriticalSection(&ctx->sock_cs);
        if (ctx->status_sock == s) {
            to_close = ctx->status_sock;
            ctx->status_sock = INVALID_SOCKET;
            ctx->status_sock_to = 0u;
        }
        LeaveCriticalSection(&ctx->sock_cs);
        if (to_close != INVALID_SOCKET) closesocket(to_close);
    }
    return st;
}

static FT_STATUS rpc_status(
    FtDeviceCtx *ctx,
    uint16_t cmd,
    uint16_t flags,
    const void *req_payload,
    uint32_t req_len,
    void *resp_buf,
    uint32_t resp_cap,
    uint32_t *out_resp_len
) {
    if (!ctx) return FT_INVALID_HANDLE;
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) return FT_INVALID_HANDLE;
    EnterCriticalSection(&ctx->status_cs);
    FT_STATUS st = rpc_status_locked(ctx, cmd, flags, req_payload, req_len, resp_buf, resp_cap, out_resp_len);
    LeaveCriticalSection(&ctx->status_cs);
    if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
        mark_rx_dead(ctx);
    }
    return st;
}

static void tx_flush(FtDeviceCtx *ctx) {
    if (!ctx) return;
    DWORD start_ms = GetTickCount();
    while (1) {
        EnterCriticalSection(&ctx->tx_cs);
        int drained = (ctx->tx_count == 0u && !ctx->tx_in_flight);
        LeaveCriticalSection(&ctx->tx_cs);
        if (drained ||
            InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
            InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0 ||
            InterlockedCompareExchange(&ctx->tx_error, 0, 0) != (LONG)FT_OK) {
            break;
        }
        DWORD elapsed = (DWORD)(GetTickCount() - start_ms);
        if (elapsed >= 5000u) break;
        DWORD wait_ms = 5000u - elapsed;
        if (wait_ms > 50u) wait_ms = 50u;
        if (ctx->tx_drained_ev) {
            WaitForSingleObject(ctx->tx_drained_ev, wait_ms);
        } else {
            Sleep(1);
        }
    }
}

static void tx_purge_local(FtDeviceCtx *ctx) {
    if (!ctx) return;
    EnterCriticalSection(&ctx->tx_cs);
    local_tx_clear(ctx);
    InterlockedIncrement(&ctx->tx_purge_gen);
    InterlockedExchange(&ctx->tx_error, (LONG)FT_OK);
    if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
    if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->tx_data_ev) {
        ResetEvent(ctx->tx_data_ev);
    }
    if (!ctx->tx_in_flight && ctx->tx_drained_ev) {
        SetEvent(ctx->tx_drained_ev);
    }
    LeaveCriticalSection(&ctx->tx_cs);
    tx_flush(ctx);
}

static DWORD WINAPI rx_pump_thread(LPVOID arg) {
    FtDeviceCtx *ctx = (FtDeviceCtx *)arg;
    int consecutive_terr = 0;
    while (!InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        uint32_t free_space = 0u;
        uint32_t start_gen = 0u;
        EnterCriticalSection(&ctx->rx_buf_cs);
        if (ctx->rx_purging > 0u || ctx->rx_count >= RX_BUF_CAP) {
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->rx_space_ev) {
                ResetEvent(ctx->rx_space_ev);
            }
            LeaveCriticalSection(&ctx->rx_buf_cs);
            if (ctx->rx_space_ev) {
                WaitForSingleObject(ctx->rx_space_ev, 50);
            } else {
                Sleep(5);
            }
            continue;
        }
        free_space = RX_BUF_CAP - ctx->rx_count;
        start_gen = ctx->rx_purge_gen;
        LeaveCriticalSection(&ctx->rx_buf_cs);

        EnterCriticalSection(&ctx->sock_cs);
        SOCKET s = ctx->rx_sock;
        LeaveCriticalSection(&ctx->sock_cs);
        if (s == INVALID_SOCKET && !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
            SOCKET ns = connect_broker();
            if (ns != INVALID_SOCKET) {
                DWORD rto_sock = 5000u;
                setsockopt(ns, SOL_SOCKET, SO_RCVTIMEO, (const char *)&rto_sock, sizeof(rto_sock));
                setsockopt(ns, SOL_SOCKET, SO_SNDTIMEO, (const char *)&rto_sock, sizeof(rto_sock));
                EnterCriticalSection(&ctx->sock_cs);
                if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->rx_sock == INVALID_SOCKET) {
                    ctx->rx_sock = ns;
                    ctx->rx_sock_to = rto_sock;
                    s = ns;
                    ns = INVALID_SOCKET;
                } else {
                    s = ctx->rx_sock;
                }
                LeaveCriticalSection(&ctx->sock_cs);
                if (ns != INVALID_SOCKET) closesocket(ns);
            }
        }
        if (s == INVALID_SOCKET) {
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) break;
            consecutive_terr++;
            if (consecutive_terr >= 2) {
                mark_rx_dead(ctx);
                break;
            }
            Sleep(20);
            continue;
        }

        uint32_t req[3] = {1u, 200u, free_space};
        uint32_t rlen = 0u;
        int terr = 0;
        FT_STATUS st = rpc_call_sock_ex(
            s,
            CMD_READ,
            FLAG_RX_PUMP,
            ctx->broker_handle,
            req,
            (uint32_t)sizeof(req),
            ctx->rx_rpc_buf,
            free_space,
            &rlen,
            &terr
        );
        if (terr) {
            SOCKET to_close = INVALID_SOCKET;
            EnterCriticalSection(&ctx->sock_cs);
            if (ctx->rx_sock == s) {
                to_close = ctx->rx_sock;
                ctx->rx_sock = INVALID_SOCKET;
                ctx->rx_sock_to = 0u;
            }
            LeaveCriticalSection(&ctx->sock_cs);
            if (to_close != INVALID_SOCKET) closesocket(to_close);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) break;
            consecutive_terr++;
            if (consecutive_terr >= 2) {
                mark_rx_dead(ctx);
                break;
            }
            Sleep(10);
            continue;
        }
        if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
            mark_rx_dead(ctx);
            break;
        }
        consecutive_terr = 0;
        if (st == FT_OK && rlen > 0u) {
            int pushed = 0;
            EnterCriticalSection(&ctx->rx_buf_cs);
            if (ctx->rx_purging == 0u &&
                ctx->rx_purge_gen == start_gen &&
                !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
                local_rx_push(ctx, ctx->rx_rpc_buf, rlen);
                ctx->rx_char_event_pending = 1;
                if (ctx->rx_data_ev) SetEvent(ctx->rx_data_ev);
                if (ctx->rx_count >= RX_BUF_CAP && ctx->rx_space_ev) {
                    ResetEvent(ctx->rx_space_ev);
                }
                InterlockedExchange(&ctx->empty_poll_streak, 0);
                pushed = 1;
            }
            LeaveCriticalSection(&ctx->rx_buf_cs);
            if (pushed) {
                EnterCriticalSection(&ctx->ev_cs);
                HANDLE ev = ctx->event_handle;
                DWORD mask = ctx->event_mask;
                if (!InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                    ev != NULL &&
                    (mask & FT_EVENT_RXCHAR)) {
                    SetEvent(ev);
                }
                LeaveCriticalSection(&ctx->ev_cs);
            }
        } else if (st != FT_OK) {
            Sleep(20);
        }
    }
    InterlockedExchange(&ctx->rx_pump_active, 0);
    release_handle(ctx);
    return 0;
}

static DWORD WINAPI tx_pump_thread(LPVOID arg) {
    FtDeviceCtx *ctx = (FtDeviceCtx *)arg;
    while (!InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        uint32_t n = 0u;
        EnterCriticalSection(&ctx->tx_cs);
        if (ctx->tx_count == 0u ||
            InterlockedCompareExchange(&ctx->tx_error, 0, 0) != (LONG)FT_OK) {
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->tx_data_ev) {
                ResetEvent(ctx->tx_data_ev);
            }
            if (ctx->tx_drained_ev) SetEvent(ctx->tx_drained_ev);
            LeaveCriticalSection(&ctx->tx_cs);
            if (ctx->tx_data_ev) {
                WaitForSingleObject(ctx->tx_data_ev, 50);
            } else {
                Sleep(5);
            }
            continue;
        }
        n = local_tx_pop(ctx, ctx->tx_rpc_buf, TX_BUF_CAP);
        LONG start_purge_gen = InterlockedCompareExchange(&ctx->tx_purge_gen, 0, 0);
        ctx->tx_in_flight = 1;
        ctx->tx_in_flight_bytes = n;
        if (ctx->tx_drained_ev) ResetEvent(ctx->tx_drained_ev);
        if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
        LeaveCriticalSection(&ctx->tx_cs);

        uint32_t offset = 0u;
        uint32_t retries = 0u;
        FT_STATUS st = FT_OK;
        while (offset < n &&
               !InterlockedCompareExchange(&ctx->closing, 0, 0) &&
               InterlockedCompareExchange(&ctx->tx_purge_gen, 0, 0) == start_purge_gen) {
            uint32_t rem = n - offset;
            uint32_t written = 0u;
            uint32_t rlen = 0u;
            st = rpc_ctrl(ctx, CMD_WRITE, 0, ctx->tx_rpc_buf + offset, rem, &written, sizeof(written), &rlen);
            if (st != FT_OK) {
                break;
            }
            if (rlen != (uint32_t)sizeof(written) || written > rem || written == 0u) {
                st = FT_IO_ERROR;
                break;
            }
            if (written == rem) {
                offset = n;
                break;
            }
            offset += written;
            retries++;
            if (retries >= TX_SHORT_WRITE_MAX_RETRIES) {
                st = FT_IO_ERROR;
                break;
            }
        }

        int is_closing = (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0);
        int was_purged = (InterlockedCompareExchange(&ctx->tx_purge_gen, 0, 0) != start_purge_gen);
        if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
            InterlockedExchange(&ctx->tx_dead, 1);
            EnterCriticalSection(&ctx->tx_cs);
            local_tx_clear(ctx);
            ctx->tx_in_flight = 0;
            ctx->tx_in_flight_bytes = 0u;
            if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
            if (ctx->tx_drained_ev) SetEvent(ctx->tx_drained_ev);
            LeaveCriticalSection(&ctx->tx_cs);
            break;
        }
        EnterCriticalSection(&ctx->tx_cs);
        if (st != FT_OK && !is_closing && !was_purged &&
            InterlockedCompareExchange(&ctx->closing, 0, 0) == 0 &&
            InterlockedCompareExchange(&ctx->tx_purge_gen, 0, 0) == start_purge_gen) {
            InterlockedCompareExchange(&ctx->tx_error, (LONG)st, (LONG)FT_OK);
            local_tx_clear(ctx);
            if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
        }
        ctx->tx_in_flight = 0;
        ctx->tx_in_flight_bytes = 0u;
        if (ctx->tx_count == 0u) {
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->tx_data_ev) {
                ResetEvent(ctx->tx_data_ev);
            }
            if (ctx->tx_drained_ev) SetEvent(ctx->tx_drained_ev);
        }
        LeaveCriticalSection(&ctx->tx_cs);
    }
    InterlockedExchange(&ctx->tx_pump_active, 0);
    release_handle(ctx);
    return 0;
}

static DWORD WINAPI event_watch_thread(LPVOID arg) {
    FtDeviceCtx *ctx = (FtDeviceCtx *)arg;
    int rx_was_signaled = 0;
    while (!InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);

        EnterCriticalSection(&ctx->ev_cs);
        HANDLE ev = ctx->event_handle;
        DWORD mask = ctx->event_mask;
        uint32_t bhandle = ctx->broker_handle;
        LeaveCriticalSection(&ctx->ev_cs);

        if (!ev || mask == 0) {
            rx_was_signaled = 0;
            Sleep(25);
            continue;
        }
        if (InterlockedCompareExchange(&ctx->rx_pump_active, 0, 0) != 0 &&
            (mask & ~FT_EVENT_RXCHAR) == 0u) {
            if ((mask & FT_EVENT_RXCHAR) && local_rx > 0u) {
                EnterCriticalSection(&ctx->ev_cs);
                if (!InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                    ctx->event_handle == ev &&
                    (ctx->event_mask & FT_EVENT_RXCHAR)) {
                    SetEvent(ev);
                }
                LeaveCriticalSection(&ctx->ev_cs);
                Sleep(rx_was_signaled ? 5 : 1);
                rx_was_signaled = 1;
            } else {
                rx_was_signaled = 0;
                Sleep(25);
            }
            continue;
        }
        if ((mask & FT_EVENT_RXCHAR) && local_rx > 0) {
            EnterCriticalSection(&ctx->ev_cs);
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                ctx->event_handle == ev &&
                (ctx->event_mask & FT_EVENT_RXCHAR)) {
                SetEvent(ev);
            }
            LeaveCriticalSection(&ctx->ev_cs);
            Sleep(rx_was_signaled ? 5 : 1);
            rx_was_signaled = 1;
            continue;
        }
        EnterCriticalSection(&ctx->sock_cs);
        SOCKET s = ctx->ev_sock;
        LeaveCriticalSection(&ctx->sock_cs);
        if (s == INVALID_SOCKET && !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
            SOCKET ns = connect_broker();
            if (ns != INVALID_SOCKET) {
                EnterCriticalSection(&ctx->sock_cs);
                if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->ev_sock == INVALID_SOCKET) {
                    ctx->ev_sock = ns;
                    s = ns;
                    ns = INVALID_SOCKET;
                } else {
                    s = ctx->ev_sock;
                }
                LeaveCriticalSection(&ctx->sock_cs);
                if (ns != INVALID_SOCKET) closesocket(ns);
            }
        }
        if (s == INVALID_SOCKET) {
            rx_was_signaled = 0;
            Sleep(50);
            continue;
        }
        uint32_t wait_req[2] = {mask, 200u};
        uint32_t signaled_mask = 0;
        uint32_t rlen = 0;
        int terr = 0;
        FT_STATUS st = rpc_call_sock_ex(
            s, CMD_WAIT_EVENT, 0, bhandle,
            wait_req, sizeof(wait_req), &signaled_mask, sizeof(signaled_mask), &rlen, &terr
        );
        if (InterlockedCompareExchange(&ctx->closing, 0, 0)) break;
        if (st == FT_OK && rlen == 4 && (signaled_mask & mask)) {
            EnterCriticalSection(&ctx->ev_cs);
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                ctx->event_handle == ev &&
                (ctx->event_mask & signaled_mask)) {
                SetEvent(ev);
            }
            LeaveCriticalSection(&ctx->ev_cs);
            if (signaled_mask & FT_EVENT_RXCHAR) {
                Sleep(rx_was_signaled ? 5 : 1);
                rx_was_signaled = 1;
            } else {
                rx_was_signaled = 0;
            }
        } else {
            rx_was_signaled = 0;
            if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
                local_rx_purge(ctx);
                Sleep(50);
            } else if (terr) {
                SOCKET to_close = INVALID_SOCKET;
                EnterCriticalSection(&ctx->sock_cs);
                if (ctx->ev_sock == s) {
                    to_close = ctx->ev_sock;
                    ctx->ev_sock = INVALID_SOCKET;
                }
                LeaveCriticalSection(&ctx->sock_cs);
                if (to_close != INVALID_SOCKET) closesocket(to_close);
                Sleep(25);
            } else if (st != FT_OK) {
                Sleep(50);
            }
        }
    }
    release_handle(ctx);
    return 0;
}

static FT_STATUS query_device_info(RpcDeviceInfoPayload *info) {
    memset(info, 0, sizeof(*info));
    uint32_t rlen = 0;
    FT_STATUS st = rpc_oneshot(CMD_LIST_INFO, 0, 0, NULL, 0, info, (uint32_t)sizeof(*info), &rlen);
    if (st != FT_OK || rlen < RPC_DEVICE_INFO_MIN_LEN) return st != FT_OK ? st : FT_DEVICE_NOT_FOUND;
    if (rlen < (uint32_t)sizeof(*info)) {
        memset(info->manufacturer, 0, sizeof(info->manufacturer));
    }
    info->serial[sizeof(info->serial) - 1] = '\0';
    info->description[sizeof(info->description) - 1] = '\0';
    info->manufacturer[sizeof(info->manufacturer) - 1] = '\0';
    return FT_OK;
}

static FT_STATUS query_device_info_ctrl(FtDeviceCtx *ctx, RpcDeviceInfoPayload *info) {
    memset(info, 0, sizeof(*info));
    uint32_t rlen = 0;
    FT_STATUS st = rpc_ctrl(ctx, CMD_LIST_INFO, 0, NULL, 0, info, (uint32_t)sizeof(*info), &rlen);
    if (st != FT_OK || rlen < RPC_DEVICE_INFO_MIN_LEN) return st != FT_OK ? st : FT_DEVICE_NOT_FOUND;
    if (rlen < (uint32_t)sizeof(*info)) {
        memset(info->manufacturer, 0, sizeof(info->manufacturer));
    }
    info->serial[sizeof(info->serial) - 1] = '\0';
    info->description[sizeof(info->description) - 1] = '\0';
    info->manufacturer[sizeof(info->manufacturer) - 1] = '\0';
    return FT_OK;
}

FT_STATUS WINAPI FT_CreateDeviceInfoList(LPDWORD lpdwNumDevs) {
    if (!lpdwNumDevs) return FT_INVALID_PARAMETER;
    RpcDeviceInfoPayload info;
    FT_STATUS st = query_device_info(&info);
    if (st != FT_OK) {
        *lpdwNumDevs = 0;
        return FT_OK;
    }
    *lpdwNumDevs = info.count;
    if (debug_on()) {
        OutputDebugStringA("[vagwine-ftd2xx] FT_CreateDeviceInfoList\n");
    }
    return FT_OK;
}

FT_STATUS WINAPI FT_GetDeviceInfoList(FT_DEVICE_LIST_INFO_NODE_COMPAT *pDest, LPDWORD lpdwNumDevs) {
    if (!lpdwNumDevs) return FT_INVALID_PARAMETER;
    RpcDeviceInfoPayload info;
    if (query_device_info(&info) != FT_OK || info.count == 0) {
        *lpdwNumDevs = 0;
        return FT_OK;
    }
    if (pDest && *lpdwNumDevs >= 1) {
        memset(pDest, 0, sizeof(*pDest));
        pDest[0].Flags = info.flags;
        pDest[0].Type = info.type;
        pDest[0].ID = info.id;
        pDest[0].LocId = info.loc_id;
        copy_cstr_bounded(pDest[0].SerialNumber, info.serial, sizeof(pDest[0].SerialNumber));
        copy_cstr_bounded(pDest[0].Description, info.description, sizeof(pDest[0].Description));
    }
    *lpdwNumDevs = info.count;
    return FT_OK;
}

FT_STATUS WINAPI FT_GetDeviceInfoDetail(
    DWORD dwIndex,
    LPDWORD lpdwFlags,
    LPDWORD lpdwType,
    LPDWORD lpdwID,
    LPDWORD lpdwLocId,
    LPVOID lpSerialNumber,
    LPVOID lpDescription,
    FT_HANDLE *pftHandle
) {
    RpcDeviceInfoPayload info;
    if (query_device_info(&info) != FT_OK || dwIndex >= info.count) {
        return FT_DEVICE_NOT_FOUND;
    }
    if (lpdwFlags) *lpdwFlags = info.flags;
    if (lpdwType) *lpdwType = info.type;
    if (lpdwID) *lpdwID = info.id;
    if (lpdwLocId) *lpdwLocId = info.loc_id;
    if (lpSerialNumber) copy_cstr_bounded((char *)lpSerialNumber, info.serial, 16);
    if (lpDescription) copy_cstr_bounded((char *)lpDescription, info.description, 64);
    if (pftHandle) *pftHandle = NULL;
    return FT_OK;
}

FT_STATUS WINAPI FT_ListDevices(PVOID pArg1, PVOID pArg2, DWORD Flags) {
    RpcDeviceInfoPayload info;
    if (query_device_info(&info) != FT_OK) {
        if ((Flags & FT_LIST_NUMBER_ONLY) && pArg1) {
            *(DWORD *)pArg1 = 0;
            return FT_OK;
        }
        return FT_DEVICE_NOT_FOUND;
    }
    if (Flags & FT_LIST_NUMBER_ONLY) {
        if (!pArg1) return FT_INVALID_PARAMETER;
        *(DWORD *)pArg1 = info.count;
        return FT_OK;
    }
    if (info.count == 0) return FT_DEVICE_NOT_FOUND;
    if (Flags & FT_LIST_BY_INDEX) {
        DWORD idx = (DWORD)(uintptr_t)pArg1;
        if (idx >= info.count || !pArg2) return FT_DEVICE_NOT_FOUND;
        if (Flags & FT_OPEN_BY_SERIAL_NUMBER) {
            copy_cstr_bounded((char *)pArg2, info.serial, 16);
        } else if (Flags & FT_OPEN_BY_DESCRIPTION) {
            copy_cstr_bounded((char *)pArg2, info.description, 64);
        } else if (Flags & FT_OPEN_BY_LOCATION) {
            *(DWORD *)pArg2 = info.loc_id;
        } else {
            return FT_INVALID_PARAMETER;
        }
        return FT_OK;
    }
    if (Flags & FT_LIST_ALL) {
        if (!pArg1 || !pArg2) return FT_INVALID_PARAMETER;
        if (Flags & FT_OPEN_BY_LOCATION) {
            DWORD *locs = (DWORD *)pArg1;
            locs[0] = info.loc_id;
        } else {
            char **ptrs = (char **)pArg1;
            if (ptrs[0]) {
                if (Flags & FT_OPEN_BY_SERIAL_NUMBER) {
                    copy_cstr_bounded(ptrs[0], info.serial, 16);
                } else {
                    copy_cstr_bounded(ptrs[0], info.description, 64);
                }
            }
        }
        *(DWORD *)pArg2 = info.count;
        return FT_OK;
    }
    return FT_INVALID_PARAMETER;
}

static FT_STATUS open_by_index(uint32_t idx, FT_HANDLE *pHandle) {
    if (!pHandle) return FT_INVALID_PARAMETER;
    *pHandle = NULL;
    SOCKET ctrl = connect_broker();
    if (ctrl == INVALID_SOCKET) return FT_DEVICE_NOT_FOUND;
    uint32_t handle_out = 0;
    uint32_t rlen = 0;
    FT_STATUS st = rpc_call_sock(ctrl, CMD_OPEN, 0, 0, &idx, sizeof(idx), &handle_out, sizeof(handle_out), &rlen);
    if (st != FT_OK || rlen != 4 || handle_out == 0) {
        closesocket(ctrl);
        return st != FT_OK ? st : FT_DEVICE_NOT_FOUND;
    }
    SOCKET rx = connect_broker();

    EnterCriticalSection(&g_lock);
    int found = -1;
    for (uint32_t i = 0; i < MAX_FT_SLOTS; i++) {
        if (!g_slots[i].in_use) {
            found = (int)i;
            break;
        }
    }
    if (found < 0) {
        LeaveCriticalSection(&g_lock);
        rpc_call_sock(ctrl, CMD_CLOSE, 0, handle_out, NULL, 0, NULL, 0, NULL);
        closesocket(ctrl);
        if (rx != INVALID_SOCKET) closesocket(rx);
        return FT_INSUFFICIENT_RESOURCES;
    }

    uint32_t slot = (uint32_t)found;
    FtDeviceCtx *ctx = &g_slots[slot];
    if (!ctx->cs_inited) {
        InitializeCriticalSection(&ctx->sock_cs);
        InitializeCriticalSection(&ctx->ctrl_cs);
        InitializeCriticalSection(&ctx->status_cs);
        InitializeCriticalSection(&ctx->tx_cs);
        InitializeCriticalSection(&ctx->rx_io_cs);
        InitializeCriticalSection(&ctx->rx_buf_cs);
        InitializeCriticalSection(&ctx->ev_cs);
        InitializeCriticalSection(&ctx->wait_cs);
        InitializeCriticalSection(&ctx->w32_cs);
        ctx->rx_data_ev = CreateEventA(NULL, TRUE, FALSE, NULL);
        ctx->rx_space_ev = CreateEventA(NULL, TRUE, TRUE, NULL);
        ctx->rx_purge_ev = CreateEventA(NULL, FALSE, FALSE, NULL);
        ctx->wait_cancel_ev = CreateEventA(NULL, FALSE, FALSE, NULL);
        ctx->tx_data_ev = CreateEventA(NULL, TRUE, FALSE, NULL);
        ctx->tx_space_ev = CreateEventA(NULL, TRUE, TRUE, NULL);
        ctx->tx_drained_ev = CreateEventA(NULL, TRUE, TRUE, NULL);
        ctx->cs_inited = 1;
    }
    ctx->slot_idx = slot;
    if (ctx->gen == 0u) ctx->gen = 1u;
    ctx->broker_handle = handle_out;
    ctx->ctrl_sock = ctrl;
    ctx->status_sock = INVALID_SOCKET;
    ctx->rx_sock = rx;
    ctx->ev_sock = INVALID_SOCKET;
    ctx->wait_sock = INVALID_SOCKET;
    ctx->ctrl_sock_to = 5000u;
    ctx->status_sock_to = 0u;
    ctx->rx_sock_to = (rx != INVALID_SOCKET) ? 5000u : 0u;
    ctx->read_timeout_ms = 5000;
    ctx->write_timeout_ms = 2000;
    ctx->event_handle = NULL;
    ctx->event_mask = 0;
    ctx->wait_mask = 0u;
    ctx->wait_cancel_gen = 0;
    memset(&ctx->w32_dcb, 0, sizeof(ctx->w32_dcb));
    ctx->w32_dcb.DCBlength = (DWORD)sizeof(DCB);
    ctx->w32_dcb.BaudRate = 9600u;
    ctx->w32_dcb.fBinary = 1u;
    ctx->w32_dcb.ByteSize = 8u;
    ctx->w32_dcb.Parity = NOPARITY;
    ctx->w32_dcb.StopBits = ONESTOPBIT;
    ctx->w32_timeouts.ReadIntervalTimeout = 0u;
    ctx->w32_timeouts.ReadTotalTimeoutMultiplier = 0u;
    ctx->w32_timeouts.ReadTotalTimeoutConstant = 5000u;
    ctx->w32_timeouts.WriteTotalTimeoutMultiplier = 0u;
    ctx->w32_timeouts.WriteTotalTimeoutConstant = 2000u;
    ctx->w32_timeouts_set = 0;
    ctx->w32_comm_mask = 0u;
    ctx->w32_last_error = 0u;
    ctx->closing = 0;
    ctx->refcount = 0;
    ctx->event_thread = NULL;
    ctx->rx_pump_thread = NULL;
    ctx->rx_pump_active = 0;
    ctx->rx_dead = 0;
    ctx->rx_purging = 0u;
    ctx->rx_char_event_pending = 0;
    ctx->empty_poll_streak = 0;
    ctx->modem_status_cache = 0u;
    ctx->modem_status_ts_ms = 0u;
    ctx->modem_status_valid = 0;
    ctx->modem_status_gen = 0;
    ctx->tx_pump_thread = NULL;
    ctx->tx_pump_active = 0;
    ctx->tx_dead = 0;
    ctx->tx_error = (LONG)FT_OK;
    ctx->tx_purge_gen = 0;
    ctx->last_baud = 9600;
    ctx->break_active = 0;
    local_tx_clear(ctx);
    ctx->tx_in_flight = 0;
    ctx->tx_in_flight_bytes = 0u;
    local_rx_clear(ctx);
    ctx->rx_purge_gen = 0u;
    if (ctx->rx_data_ev) ResetEvent(ctx->rx_data_ev);
    if (ctx->rx_space_ev) SetEvent(ctx->rx_space_ev);
    if (ctx->rx_purge_ev) ResetEvent(ctx->rx_purge_ev);
    if (ctx->wait_cancel_ev) ResetEvent(ctx->wait_cancel_ev);
    if (ctx->tx_data_ev) ResetEvent(ctx->tx_data_ev);
    if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
    if (ctx->tx_drained_ev) SetEvent(ctx->tx_drained_ev);
    ctx->in_use = 1;
    FT_HANDLE h = encode_handle(slot, ctx->gen);
    LeaveCriticalSection(&g_lock);

    if (ctx->rx_data_ev && ctx->rx_space_ev && ctx->rx_purge_ev && ctx->wait_cancel_ev) {
        InterlockedIncrement(&ctx->refcount);
        InterlockedExchange(&ctx->rx_pump_active, 1);
        HANDLE rx_th = CreateThread(NULL, 0, rx_pump_thread, ctx, 0, NULL);
        if (rx_th != NULL) {
            EnterCriticalSection(&ctx->rx_buf_cs);
            ctx->rx_pump_thread = rx_th;
            LeaveCriticalSection(&ctx->rx_buf_cs);
        } else {
            InterlockedExchange(&ctx->rx_pump_active, 0);
            release_handle(ctx);
        }
    }
    if (ctx->tx_data_ev && ctx->tx_space_ev && ctx->tx_drained_ev) {
        InterlockedIncrement(&ctx->refcount);
        InterlockedExchange(&ctx->tx_pump_active, 1);
        HANDLE tx_th = CreateThread(NULL, 0, tx_pump_thread, ctx, 0, NULL);
        if (tx_th != NULL) {
            EnterCriticalSection(&ctx->tx_cs);
            ctx->tx_pump_thread = tx_th;
            LeaveCriticalSection(&ctx->tx_cs);
        } else {
            InterlockedExchange(&ctx->tx_pump_active, 0);
            release_handle(ctx);
        }
    }

    *pHandle = h;
    return FT_OK;
}

FT_STATUS WINAPI FT_Open(int deviceNumber, FT_HANDLE *pHandle) {
    if (deviceNumber != 0) return FT_DEVICE_NOT_FOUND;
    return open_by_index(0, pHandle);
}

FT_STATUS WINAPI FT_OpenEx(PVOID pArg1, DWORD Flags, FT_HANDLE *pHandle) {
    if (!pHandle) return FT_INVALID_PARAMETER;
    RpcDeviceInfoPayload info;
    if (query_device_info(&info) != FT_OK || info.count == 0) return FT_DEVICE_NOT_FOUND;
    info.serial[15] = '\0';
    info.description[63] = '\0';
    if (Flags & FT_OPEN_BY_SERIAL_NUMBER) {
        if (!pArg1 || _stricmp((const char *)pArg1, info.serial) != 0) return FT_DEVICE_NOT_FOUND;
    } else if (Flags & FT_OPEN_BY_DESCRIPTION) {
        if (!pArg1 || _stricmp((const char *)pArg1, info.description) != 0) return FT_DEVICE_NOT_FOUND;
    } else if (Flags & FT_OPEN_BY_LOCATION) {
        if ((DWORD)(uintptr_t)pArg1 != info.loc_id) return FT_DEVICE_NOT_FOUND;
    }
    return open_by_index(0, pHandle);
}

FT_STATUS WINAPI FT_Close(FT_HANDLE ftHandle) {
    if (!ftHandle || ftHandle == INVALID_HANDLE_VALUE) return FT_INVALID_HANDLE;
    uint64_t raw64 = (uint64_t)(uintptr_t)ftHandle;
    if ((raw64 >> 32) != 0) return FT_INVALID_HANDLE;
    uint32_t val = (uint32_t)raw64;
    if ((val & FT_HANDLE_TAG_MASK) != FT_HANDLE_TAG_VAL) return FT_INVALID_HANDLE;
    uint32_t slot = val & 0xFu;
    uint32_t gen = (val >> 4) & 0xFFFu;
    if (slot >= MAX_FT_SLOTS || gen == 0u) return FT_INVALID_HANDLE;

    EnterCriticalSection(&g_lock);
    FtDeviceCtx *ctx = &g_slots[slot];
    if (!ctx->in_use || ctx->gen != gen) {
        LeaveCriticalSection(&g_lock);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedExchange(&ctx->closing, 1) != 0) {
        LeaveCriticalSection(&g_lock);
        return FT_INVALID_HANDLE;
    }
    uint32_t bhandle = ctx->broker_handle;
    LeaveCriticalSection(&g_lock);

    /* Unblock any in-flight recv/send threads FIRST without touching rx_io_cs/rx_buf_cs/ctrl_cs/ev_cs/wait_cs. */
    InterlockedIncrement(&ctx->wait_cancel_gen);
    EnterCriticalSection(&ctx->sock_cs);
    SOCKET ev_s = ctx->ev_sock;
    SOCKET wait_s = ctx->wait_sock;
    SOCKET rx_s = ctx->rx_sock;
    SOCKET status_s = ctx->status_sock;
    SOCKET ctrl_s = ctx->ctrl_sock;
    if (ev_s != INVALID_SOCKET) shutdown(ev_s, SD_BOTH);
    if (wait_s != INVALID_SOCKET) shutdown(wait_s, SD_BOTH);
    if (rx_s != INVALID_SOCKET) shutdown(rx_s, SD_BOTH);
    if (status_s != INVALID_SOCKET) shutdown(status_s, SD_BOTH);
    if (ctrl_s != INVALID_SOCKET) shutdown(ctrl_s, SD_BOTH);
    LeaveCriticalSection(&ctx->sock_cs);

    EnterCriticalSection(&ctx->tx_cs);
    if (ctx->tx_data_ev) SetEvent(ctx->tx_data_ev);
    if (ctx->tx_space_ev) SetEvent(ctx->tx_space_ev);
    if (ctx->tx_drained_ev) SetEvent(ctx->tx_drained_ev);
    HANDLE tx_th = ctx->tx_pump_thread;
    ctx->tx_pump_thread = NULL;
    LeaveCriticalSection(&ctx->tx_cs);

    EnterCriticalSection(&ctx->rx_buf_cs);
    if (ctx->rx_data_ev) SetEvent(ctx->rx_data_ev);
    if (ctx->rx_space_ev) SetEvent(ctx->rx_space_ev);
    if (ctx->rx_purge_ev) SetEvent(ctx->rx_purge_ev);
    HANDLE rx_th = ctx->rx_pump_thread;
    ctx->rx_pump_thread = NULL;
    LeaveCriticalSection(&ctx->rx_buf_cs);

    if (ctx->wait_cancel_ev) SetEvent(ctx->wait_cancel_ev);

    /* Best-effort CMD_CLOSE over a fresh timed socket so blocked ctrl_sock cannot deadlock close. */
    rpc_oneshot(CMD_CLOSE, 0, bhandle, NULL, 0, NULL, 0, NULL);

    EnterCriticalSection(&ctx->ev_cs);
    HANDLE ev_th = ctx->event_thread;
    ctx->event_thread = NULL;
    LeaveCriticalSection(&ctx->ev_cs);

    if (ev_th) {
        WaitForSingleObject(ev_th, 5000);
        CloseHandle(ev_th);
    }
    if (rx_th) {
        WaitForSingleObject(rx_th, 5000);
        CloseHandle(rx_th);
    }
    if (tx_th) {
        WaitForSingleObject(tx_th, 5000);
        CloseHandle(tx_th);
    }

    for (int waited = 0; waited < 10000 && InterlockedCompareExchange(&ctx->refcount, 0, 0) > 0; waited += 5) {
        Sleep(5);
    }

    if (InterlockedCompareExchange(&ctx->refcount, 0, 0) > 0) {
        /* Quarantine slot instead of freeing sockets/slot while a thread still holds ctx. */
        if (debug_on()) {
            OutputDebugStringA("[vagwine-ftd2xx] FT_Close: refcount > 0 after wait; quarantining slot\n");
        }
        return FT_OK;
    }

    EnterCriticalSection(&ctx->sock_cs);
    ev_s = ctx->ev_sock;
    wait_s = ctx->wait_sock;
    ctrl_s = ctx->ctrl_sock;
    status_s = ctx->status_sock;
    rx_s = ctx->rx_sock;
    ctx->ev_sock = INVALID_SOCKET;
    ctx->wait_sock = INVALID_SOCKET;
    ctx->ctrl_sock = INVALID_SOCKET;
    ctx->status_sock = INVALID_SOCKET;
    ctx->rx_sock = INVALID_SOCKET;
    ctx->ctrl_sock_to = 0u;
    ctx->status_sock_to = 0u;
    ctx->rx_sock_to = 0u;
    LeaveCriticalSection(&ctx->sock_cs);
    if (ev_s != INVALID_SOCKET) closesocket(ev_s);
    if (wait_s != INVALID_SOCKET) closesocket(wait_s);
    if (ctrl_s != INVALID_SOCKET) closesocket(ctrl_s);
    if (status_s != INVALID_SOCKET) closesocket(status_s);
    if (rx_s != INVALID_SOCKET) closesocket(rx_s);

    EnterCriticalSection(&ctx->tx_cs);
    local_tx_clear(ctx);
    ctx->tx_in_flight = 0;
    ctx->tx_in_flight_bytes = 0u;
    InterlockedExchange(&ctx->tx_error, (LONG)FT_OK);
    InterlockedExchange(&ctx->tx_purge_gen, 0);
    LeaveCriticalSection(&ctx->tx_cs);

    local_rx_purge(ctx);

    EnterCriticalSection(&g_lock);
    ctx->broker_handle = 0;
    ctx->event_handle = NULL;
    ctx->event_mask = 0;
    ctx->wait_mask = 0u;
    ctx->w32_comm_mask = 0u;
    ctx->w32_timeouts_set = 0;
    ctx->w32_last_error = 0u;
    ctx->in_use = 0;
    ctx->gen = (ctx->gen + 1u) & 0xFFFu;
    if (ctx->gen == 0u) ctx->gen = 1u;
    LeaveCriticalSection(&g_lock);
    return FT_OK;
}

FT_STATUS WINAPI FT_ResetDevice(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_purge_local(ctx);
    local_rx_purge_begin(ctx);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    FT_STATUS st = rpc_ctrl(ctx, CMD_RESET, 0, NULL, 0, NULL, 0, NULL);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    if (st == FT_OK) InterlockedExchange(&ctx->break_active, 0);
    local_rx_purge_end(ctx);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_ResetPort(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_purge_local(ctx);
    local_rx_purge_begin(ctx);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    FT_STATUS st = rpc_ctrl(ctx, CMD_RESET, 1, NULL, 0, NULL, 0, NULL);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    if (st == FT_OK) InterlockedExchange(&ctx->break_active, 0);
    local_rx_purge_end(ctx);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_CyclePort(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_purge_local(ctx);
    local_rx_purge_begin(ctx);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    FT_STATUS st = rpc_ctrl(ctx, CMD_RESET, 1, NULL, 0, NULL, 0, NULL);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    if (st == FT_OK) InterlockedExchange(&ctx->break_active, 0);
    local_rx_purge_end(ctx);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_Rescan(void) { return FT_OK; }
FT_STATUS WINAPI FT_Reload(WORD wVid, WORD wPid) { (void)wVid; (void)wPid; return FT_OK; }
FT_STATUS WINAPI FT_GetComPortNumber(FT_HANDLE ftHandle, LPLONG lplComPortNumber) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!lplComPortNumber) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    *lplComPortNumber = -1;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_GetLibraryVersion(LPDWORD lpdwVersion) {
    if (!lpdwVersion) return FT_INVALID_PARAMETER;
    *lpdwVersion = 0x00030207u; /* 03.02.07 matching Ross-Tech VCDS RT-USB.dll */
    return FT_OK;
}

FT_STATUS WINAPI FT_GetDriverVersion(FT_HANDLE ftHandle, LPDWORD lpdwVersion) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!lpdwVersion) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    *lpdwVersion = 0x00021000u; /* 2.10.00 */
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_GetDeviceInfo(FT_HANDLE ftHandle, FT_DEVICE *lpftDevice, LPDWORD lpdwID, PCHAR SerialNumber, PCHAR Description, LPVOID Dummy) {
    (void)Dummy;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    RpcDeviceInfoPayload info;
    FT_STATUS st = query_device_info_ctrl(ctx, &info);
    release_handle(ctx);
    if (st != FT_OK) return st;
    if (lpftDevice) *lpftDevice = info.type;
    if (lpdwID) *lpdwID = info.id;
    if (SerialNumber) copy_cstr_bounded(SerialNumber, info.serial, 16);
    if (Description) copy_cstr_bounded(Description, info.description, 64);
    return FT_OK;
}

FT_STATUS WINAPI FT_SetBaudRate(FT_HANDLE ftHandle, ULONG BaudRate) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint32_t b = (uint32_t)BaudRate;
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_BAUD, 0, &b, sizeof(b), NULL, 0, NULL);
    if (st == FT_OK) {
        InterlockedExchange(&ctx->last_baud, (LONG)BaudRate);
    }
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetDivisor(FT_HANDLE ftHandle, USHORT Divisor) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint16_t d = (uint16_t)Divisor;
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_DIVISOR, 0, &d, sizeof(d), NULL, 0, NULL);
    if (st == FT_OK) {
        InterlockedExchange(&ctx->last_baud, 0);
    }
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetDataCharacteristics(FT_HANDLE ftHandle, UCHAR WordLength, UCHAR StopBits, UCHAR Parity) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint8_t p[3] = {WordLength, StopBits, Parity};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_DATA, 0, p, sizeof(p), NULL, 0, NULL);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetFlowControl(FT_HANDLE ftHandle, USHORT FlowControl, UCHAR XonChar, UCHAR XoffChar) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint8_t p[4] = {(uint8_t)(FlowControl & 0xFF), (uint8_t)((FlowControl >> 8) & 0xFF), XonChar, XoffChar};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_FLOW, 0, p, sizeof(p), NULL, 0, NULL);
    release_handle(ctx);
    return st;
}

static FT_STATUS set_modem_ctrl(FT_HANDLE ftHandle, uint8_t op, uint8_t val) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (op == 3u && val != 0u) {
        InterlockedExchange(&ctx->break_active, 1);
    }
    tx_flush(ctx);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    uint8_t p[2] = {op, val};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_MODEM_CTRL, 0, p, 2, NULL, 0, NULL);
    InterlockedIncrement(&ctx->modem_status_gen);
    InterlockedExchange(&ctx->modem_status_valid, 0);
    if (op == 3u && (val == 0u || st != FT_OK)) {
        InterlockedExchange(&ctx->break_active, 0);
    }
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetDtr(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 1, 1); }
FT_STATUS WINAPI FT_ClrDtr(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 1, 0); }
FT_STATUS WINAPI FT_SetRts(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 2, 1); }
FT_STATUS WINAPI FT_ClrRts(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 2, 0); }
FT_STATUS WINAPI FT_SetBreakOn(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 3, 1); }
FT_STATUS WINAPI FT_SetBreakOff(FT_HANDLE ftHandle) { return set_modem_ctrl(ftHandle, 3, 0); }

FT_STATUS WINAPI FT_SetLatencyTimer(FT_HANDLE ftHandle, UCHAR ucLatency) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint8_t v = ucLatency;
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_LATENCY, 0, &v, 1, NULL, 0, NULL);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_GetLatencyTimer(FT_HANDLE ftHandle, PUCHAR pucLatency) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!pucLatency) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    uint32_t rlen = 0;
    uint8_t v = 16;
    FT_STATUS st = rpc_ctrl(ctx, CMD_GET_LATENCY, 0, NULL, 0, &v, 1, &rlen);
    *pucLatency = v;
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetChars(FT_HANDLE ftHandle, UCHAR EventChar, UCHAR EventCharEnabled, UCHAR ErrorChar, UCHAR ErrorCharEnabled) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint8_t p[4] = {EventChar, EventCharEnabled, ErrorChar, ErrorCharEnabled};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_CHARS, 0, p, sizeof(p), NULL, 0, NULL);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_Purge(FT_HANDLE ftHandle, ULONG Mask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    uint32_t m = (uint32_t)Mask;
    if (m & 2u) {
        tx_purge_local(ctx);
    } else {
        tx_flush(ctx);
    }
    if (m & 1u) {
        local_rx_purge_begin(ctx);
    }
    FT_STATUS st = rpc_ctrl(ctx, CMD_PURGE, 0, &m, sizeof(m), NULL, 0, NULL);
    if (m & 1u) {
        local_rx_purge_end(ctx);
    }
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetTimeouts(FT_HANDLE ftHandle, ULONG ReadTimeout, ULONG WriteTimeout) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    InterlockedExchange(&ctx->read_timeout_ms, (LONG)ReadTimeout);
    LONG prev_wto = InterlockedCompareExchange(&ctx->write_timeout_ms, 0, 0);
    EnterCriticalSection(&ctx->sock_cs);
    int ctrl_live = (ctx->ctrl_sock != INVALID_SOCKET);
    LeaveCriticalSection(&ctx->sock_cs);
    if (ctrl_live && (LONG)WriteTimeout == prev_wto) {
        release_handle(ctx);
        return FT_OK;
    }
    uint32_t t[2] = {(uint32_t)ReadTimeout, (uint32_t)WriteTimeout};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_TIMEOUTS, 0, t, sizeof(t), NULL, 0, NULL);
    if (st == FT_OK) {
        InterlockedExchange(&ctx->write_timeout_ms, (LONG)WriteTimeout);
    }
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_SetUSBParameters(FT_HANDLE ftHandle, ULONG ulInTransferSize, ULONG ulOutTransferSize) {
    (void)ulInTransferSize; (void)ulOutTransferSize;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_SetDeadmanTimeout(FT_HANDLE ftHandle, ULONG ulDeadmanTimeout) {
    (void)ulDeadmanTimeout;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_SetResetPipeRetryCount(FT_HANDLE ftHandle, DWORD dwCount) {
    (void)dwCount;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_SetBitMode(FT_HANDLE ftHandle, UCHAR ucMask, UCHAR ucEnable) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    tx_flush(ctx);
    uint8_t p[2] = {ucMask, ucEnable};
    FT_STATUS st = rpc_ctrl(ctx, CMD_SET_BITMODE, 0, p, sizeof(p), NULL, 0, NULL);
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_GetBitMode(FT_HANDLE ftHandle, PUCHAR pucMode) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!pucMode) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    uint32_t rlen = 0;
    uint8_t v = 0;
    FT_STATUS st = rpc_ctrl(ctx, CMD_GET_BITMODE, 0, NULL, 0, &v, 1, &rlen);
    *pucMode = v;
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_GetModemStatus(FT_HANDLE ftHandle, ULONG *pModemStatus) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!pModemStatus) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        *pModemStatus = 0u;
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0 ||
        InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0) {
        *pModemStatus = 0u;
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }
    EnterCriticalSection(&ctx->status_cs);
    DWORD now_ms = GetTickCount();
    if (InterlockedCompareExchange(&ctx->modem_status_valid, 0, 0) != 0 &&
        (DWORD)(now_ms - ctx->modem_status_ts_ms) <= 2u) {
        *pModemStatus = ctx->modem_status_cache;
        LeaveCriticalSection(&ctx->status_cs);
        if ((InterlockedIncrement(&ctx->empty_poll_streak) & 63) == 0) Sleep(0);
        release_handle(ctx);
        return FT_OK;
    }
    LONG gen = InterlockedCompareExchange(&ctx->modem_status_gen, 0, 0);
    uint32_t ms = 0u;
    uint32_t rlen = 0u;
    FT_STATUS st = rpc_status_locked(ctx, CMD_GET_MODEM_STATUS, 0, NULL, 0, &ms, sizeof(ms), &rlen);
    if (st == FT_OK && rlen == 4u && InterlockedCompareExchange(&ctx->modem_status_gen, 0, 0) == gen) {
        ctx->modem_status_cache = ms;
        ctx->modem_status_ts_ms = GetTickCount();
        InterlockedExchange(&ctx->modem_status_valid, 1);
    }
    LeaveCriticalSection(&ctx->status_cs);
    if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
        mark_rx_dead(ctx);
    }
    *pModemStatus = (st == FT_OK) ? ms : 0u;
    release_handle(ctx);
    return st;
}

FT_STATUS WINAPI FT_GetStatus(FT_HANDLE ftHandle, DWORD *dwRxBytes, DWORD *dwTxBytes, DWORD *dwEventDWord) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        if (dwRxBytes) *dwRxBytes = 0u;
        if (dwTxBytes) *dwTxBytes = 0u;
        if (dwEventDWord) *dwEventDWord = 0u;
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0 ||
        InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0) {
        if (dwRxBytes) *dwRxBytes = 0u;
        if (dwTxBytes) *dwTxBytes = 0u;
        if (dwEventDWord) *dwEventDWord = 0u;
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }
    LONG tx_err = InterlockedCompareExchange(&ctx->tx_error, 0, 0);
    if (tx_err != (LONG)FT_OK) {
        if (dwRxBytes) *dwRxBytes = 0u;
        if (dwTxBytes) *dwTxBytes = 0u;
        if (dwEventDWord) *dwEventDWord = 0u;
        release_handle(ctx);
        return (FT_STATUS)tx_err;
    }
    if (InterlockedCompareExchange(&ctx->rx_pump_active, 0, 0) != 0) {
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t local_rx = ctx->rx_count;
        uint32_t ev = (local_rx > 0u || ctx->rx_char_event_pending) ? FT_EVENT_RXCHAR : 0u;
        if (dwEventDWord) ctx->rx_char_event_pending = 0;
        LeaveCriticalSection(&ctx->rx_buf_cs);

        EnterCriticalSection(&ctx->tx_cs);
        uint32_t local_tx = ctx->tx_count + ctx->tx_in_flight_bytes;
        LeaveCriticalSection(&ctx->tx_cs);

        if (dwEventDWord) {
            EnterCriticalSection(&ctx->ev_cs);
            int want_modem = ((ctx->event_mask & FT_EVENT_MODEM_STATUS) != 0u);
            LeaveCriticalSection(&ctx->ev_cs);
            if (want_modem) {
                uint32_t vals[3] = {0, 0, 0};
                uint32_t rlen = 0u;
                FT_STATUS st = rpc_status(ctx, CMD_GET_STATUS, 0, NULL, 0, vals, sizeof(vals), &rlen);
                if (st != FT_OK) {
                    if (dwRxBytes) *dwRxBytes = 0u;
                    if (dwTxBytes) *dwTxBytes = 0u;
                    *dwEventDWord = 0u;
                    release_handle(ctx);
                    return st;
                }
                if (rlen >= (uint32_t)sizeof(vals)) {
                    ev |= (vals[2] & FT_EVENT_MODEM_STATUS);
                }
            }
        }
        if (local_rx == 0u) {
            if ((InterlockedIncrement(&ctx->empty_poll_streak) & 63) == 0) Sleep(0);
        } else {
            InterlockedExchange(&ctx->empty_poll_streak, 0);
        }
        if (dwRxBytes) *dwRxBytes = local_rx;
        if (dwTxBytes) *dwTxBytes = local_tx;
        if (dwEventDWord) *dwEventDWord = ev;
        release_handle(ctx);
        return FT_OK;
    }

    EnterCriticalSection(&ctx->rx_buf_cs);
    uint32_t local_rx = ctx->rx_count;
    LeaveCriticalSection(&ctx->rx_buf_cs);
    uint32_t vals[3] = {0, 0, 0};
    uint32_t rlen = 0u;
    FT_STATUS st = rpc_status(ctx, CMD_GET_STATUS, 0, NULL, 0, vals, sizeof(vals), &rlen);
    if (st == FT_OK && rlen >= (uint32_t)sizeof(vals) && vals[0] == 0u) {
        /* Safe to re-read local_rx when broker has 0 bytes (cannot double-count; catches concurrent refill/purge). */
        EnterCriticalSection(&ctx->rx_buf_cs);
        local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);
    }
    release_handle(ctx);
    if (st != FT_OK) {
        if (dwRxBytes) *dwRxBytes = 0;
        if (dwTxBytes) *dwTxBytes = 0;
        if (dwEventDWord) *dwEventDWord = 0;
        return st;
    }
    if (rlen < (uint32_t)sizeof(vals)) {
        vals[0] = 0;
        vals[1] = 0;
        vals[2] = 0;
    }
    if (dwRxBytes) *dwRxBytes = vals[0] + local_rx;
    if (dwTxBytes) *dwTxBytes = vals[1];
    if (dwEventDWord) *dwEventDWord = vals[2] | (local_rx > 0 ? FT_EVENT_RXCHAR : 0u);
    return st;
}

FT_STATUS WINAPI FT_GetQueueStatus(FT_HANDLE ftHandle, DWORD *dwRxBytes) {
    if (!dwRxBytes) return FT_INVALID_PARAMETER;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        *dwRxBytes = 0u;
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0 ||
        InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0) {
        *dwRxBytes = 0u;
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }
    if (InterlockedCompareExchange(&ctx->rx_pump_active, 0, 0) != 0) {
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);
        if (local_rx == 0u) {
            if ((InterlockedIncrement(&ctx->empty_poll_streak) & 63) == 0) Sleep(0);
        } else {
            InterlockedExchange(&ctx->empty_poll_streak, 0);
        }
        *dwRxBytes = local_rx;
        release_handle(ctx);
        return FT_OK;
    }
    EnterCriticalSection(&ctx->rx_buf_cs);
    uint32_t local_rx = ctx->rx_count;
    LeaveCriticalSection(&ctx->rx_buf_cs);
    uint32_t broker_rx = 0;
    uint32_t rlen = 0;
    FT_STATUS st = rpc_status(ctx, CMD_GET_QUEUE_STATUS, 0, NULL, 0, &broker_rx, sizeof(broker_rx), &rlen);
    if (st == FT_OK && rlen == 4u && broker_rx == 0u) {
        /* Safe to re-read local_rx when broker has 0 bytes (cannot double-count; catches concurrent refill/purge). */
        EnterCriticalSection(&ctx->rx_buf_cs);
        local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);
    }
    release_handle(ctx);
    *dwRxBytes = (st == FT_OK) ? (local_rx + ((rlen == 4u) ? broker_rx : 0u)) : 0u;
    return st;
}

FT_STATUS WINAPI FT_GetQueueStatusEx(FT_HANDLE ftHandle, DWORD *dwRxBytes) {
    return FT_GetQueueStatus(ftHandle, dwRxBytes);
}

FT_STATUS WINAPI FT_GetEventStatus(FT_HANDLE ftHandle, DWORD *dwEventDWord) {
    if (!dwEventDWord) return FT_INVALID_PARAMETER;
    return FT_GetStatus(ftHandle, NULL, NULL, dwEventDWord);
}

FT_STATUS WINAPI FT_SetEventNotification(FT_HANDLE ftHandle, DWORD Mask, PVOID Param) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    EnterCriticalSection(&ctx->ev_cs);
    ctx->event_mask = Mask;
    ctx->event_handle = (HANDLE)Param;
    if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && Mask != 0 && Param != NULL && ctx->event_thread == NULL) {
        InterlockedIncrement(&ctx->refcount);
        HANDLE th = CreateThread(NULL, 0, event_watch_thread, ctx, 0, NULL);
        if (th != NULL) {
            ctx->event_thread = th;
        } else {
            release_handle(ctx);
        }
    }
    LeaveCriticalSection(&ctx->ev_cs);
    if ((Mask & FT_EVENT_RXCHAR) && Param != NULL && !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);
        if (local_rx > 0u) {
            EnterCriticalSection(&ctx->ev_cs);
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                ctx->event_handle == (HANDLE)Param &&
                (ctx->event_mask & FT_EVENT_RXCHAR)) {
                SetEvent((HANDLE)Param);
            }
            LeaveCriticalSection(&ctx->ev_cs);
        }
    }
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_SetWaitMask(FT_HANDLE ftHandle, DWORD Mask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    EnterCriticalSection(&ctx->ev_cs);
    ctx->wait_mask = Mask;
    InterlockedIncrement(&ctx->wait_cancel_gen);
    LeaveCriticalSection(&ctx->ev_cs);
    if (ctx->wait_cancel_ev) SetEvent(ctx->wait_cancel_ev);
    EnterCriticalSection(&ctx->sock_cs);
    SOCKET ws = ctx->wait_sock;
    if (ws != INVALID_SOCKET) shutdown(ws, SD_BOTH);
    LeaveCriticalSection(&ctx->sock_cs);
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_WaitOnMask(FT_HANDLE ftHandle, DWORD *Mask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!Mask) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    *Mask = 0u;
    EnterCriticalSection(&ctx->ev_cs);
    DWORD cur_mask = ctx->wait_mask;
    LONG my_gen = InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0);
    uint32_t bhandle = ctx->broker_handle;
    LeaveCriticalSection(&ctx->ev_cs);
    if (cur_mask == 0u) {
        release_handle(ctx);
        return FT_OK;
    }

    EnterCriticalSection(&ctx->wait_cs);
    FT_STATUS st = FT_OK;
    DWORD out_mask = 0u;
    int retried_stale = 0;
    if (InterlockedCompareExchange(&ctx->rx_pump_active, 0, 0) != 0 && cur_mask == FT_EVENT_RXCHAR) {
        if (ctx->wait_cancel_ev) ResetEvent(ctx->wait_cancel_ev);
        while (1) {
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
                InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
                out_mask = 0u;
                st = FT_OK;
                break;
            }
            if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0) {
                out_mask = 0u;
                st = FT_DEVICE_NOT_FOUND;
                break;
            }
            EnterCriticalSection(&ctx->rx_buf_cs);
            uint32_t local_rx = ctx->rx_count;
            LeaveCriticalSection(&ctx->rx_buf_cs);
            if (local_rx > 0u) {
                out_mask = FT_EVENT_RXCHAR;
                st = FT_OK;
                break;
            }
            HANDLE hs[2] = {ctx->rx_data_ev, ctx->wait_cancel_ev};
            WaitForMultipleObjects(2, hs, FALSE, 200u);
        }
        LeaveCriticalSection(&ctx->wait_cs);
        release_handle(ctx);
        *Mask = out_mask;
        return st;
    }
    while (1) {
        if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
            InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
            out_mask = 0u;
            st = FT_OK;
            break;
        }
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t local_rx = ctx->rx_count;
        LeaveCriticalSection(&ctx->rx_buf_cs);
        if ((cur_mask & FT_EVENT_RXCHAR) && local_rx > 0u) {
            out_mask = FT_EVENT_RXCHAR;
            st = FT_OK;
            break;
        }
        int reused_sock = 0;
        EnterCriticalSection(&ctx->sock_cs);
        SOCKET s = ctx->wait_sock;
        LeaveCriticalSection(&ctx->sock_cs);
        if (s != INVALID_SOCKET) {
            reused_sock = 1;
        } else {
            SOCKET ns = connect_broker();
            if (ns != INVALID_SOCKET) {
                DWORD wait_to = 2000u;
                setsockopt(ns, SOL_SOCKET, SO_RCVTIMEO, (const char *)&wait_to, sizeof(wait_to));
                setsockopt(ns, SOL_SOCKET, SO_SNDTIMEO, (const char *)&wait_to, sizeof(wait_to));
                EnterCriticalSection(&ctx->sock_cs);
                if (InterlockedCompareExchange(&ctx->closing, 0, 0) == 0 &&
                    InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) == my_gen &&
                    ctx->wait_sock == INVALID_SOCKET) {
                    ctx->wait_sock = ns;
                    s = ns;
                    ns = INVALID_SOCKET;
                } else {
                    s = ctx->wait_sock;
                }
                LeaveCriticalSection(&ctx->sock_cs);
                if (ns != INVALID_SOCKET) closesocket(ns);
                if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
                    InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
                    out_mask = 0u;
                    st = FT_OK;
                    break;
                }
            }
        }
        if (s == INVALID_SOCKET) {
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
                InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
                out_mask = 0u;
                st = FT_OK;
            } else {
                st = FT_DEVICE_NOT_FOUND;
            }
            break;
        }
        uint32_t wait_req[2] = {(uint32_t)cur_mask, 200u};
        uint32_t signaled_mask = 0u;
        uint32_t rlen = 0u;
        int terr = 0;
        st = rpc_call_sock_ex(
            s, CMD_WAIT_EVENT, 0, bhandle,
            wait_req, (uint32_t)sizeof(wait_req),
            &signaled_mask, (uint32_t)sizeof(signaled_mask),
            &rlen, &terr
        );
        if (terr) {
            SOCKET to_close = INVALID_SOCKET;
            EnterCriticalSection(&ctx->sock_cs);
            if (ctx->wait_sock == s) {
                to_close = ctx->wait_sock;
                ctx->wait_sock = INVALID_SOCKET;
            }
            LeaveCriticalSection(&ctx->sock_cs);
            if (to_close != INVALID_SOCKET) closesocket(to_close);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
                InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
                out_mask = 0u;
                st = FT_OK;
                break;
            }
            if (reused_sock && !retried_stale) {
                retried_stale = 1;
                continue;
            }
            break;
        }
        if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 ||
            InterlockedCompareExchange(&ctx->wait_cancel_gen, 0, 0) != my_gen) {
            out_mask = 0u;
            st = FT_OK;
            break;
        }
        if (st == FT_OK && rlen == 4u) {
            if (signaled_mask & cur_mask) {
                out_mask = signaled_mask & cur_mask;
                st = FT_OK;
                break;
            }
            retried_stale = 0;
            continue;
        }
        if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
            local_rx_purge(ctx);
            break;
        }
        if (st == FT_OK) {
            st = FT_IO_ERROR;
        }
        break;
    }
    LeaveCriticalSection(&ctx->wait_cs);
    release_handle(ctx);
    *Mask = out_mask;
    return st;
}

FT_STATUS WINAPI FT_StopInTask(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_OK;
}
FT_STATUS WINAPI FT_RestartInTask(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_Write(FT_HANDLE ftHandle, LPVOID lpBuffer, DWORD dwBytesToWrite, LPDWORD lpBytesWritten) {
    if (lpBytesWritten) *lpBytesWritten = 0;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (dwBytesToWrite == 0) {
        release_handle(ctx);
        return FT_OK;
    }
    if (!lpBuffer) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    InterlockedExchange(&ctx->empty_poll_streak, 0);
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0 ||
        InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0) {
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }
    LONG tx_err = InterlockedCompareExchange(&ctx->tx_error, 0, 0);
    if (tx_err != (LONG)FT_OK) {
        release_handle(ctx);
        return (FT_STATUS)tx_err;
    }

    const uint8_t *src = (const uint8_t *)lpBuffer;
    uint32_t total_written = 0u;
    FT_STATUS st = FT_OK;

    if (InterlockedCompareExchange(&ctx->tx_pump_active, 0, 0) != 0 &&
        (ULONG)InterlockedCompareExchange(&ctx->last_baud, 0, 0) >= ASYNC_TX_MIN_BAUD &&
        InterlockedCompareExchange(&ctx->break_active, 0, 0) == 0) {
        DWORD wto = (DWORD)InterlockedCompareExchange(&ctx->write_timeout_ms, 0, 0);
        if (wto == 0u) wto = 5000u;
        DWORD start_ms = GetTickCount();
        while (total_written < (uint32_t)dwBytesToWrite) {
            EnterCriticalSection(&ctx->tx_cs);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
                LeaveCriticalSection(&ctx->tx_cs);
                st = FT_INVALID_HANDLE;
                break;
            }
            if (InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0 ||
                InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0) {
                LeaveCriticalSection(&ctx->tx_cs);
                st = FT_DEVICE_NOT_FOUND;
                break;
            }
            LONG loop_tx_err = InterlockedCompareExchange(&ctx->tx_error, 0, 0);
            if (loop_tx_err != (LONG)FT_OK) {
                LeaveCriticalSection(&ctx->tx_cs);
                st = (FT_STATUS)loop_tx_err;
                break;
            }
            uint32_t space = TX_BUF_CAP - ctx->tx_count;
            if (space > 0u) {
                uint32_t rem = (uint32_t)dwBytesToWrite - total_written;
                uint32_t take = (rem < space) ? rem : space;
                uint32_t pushed = local_tx_push(ctx, src + total_written, take);
                if (ctx->tx_drained_ev) ResetEvent(ctx->tx_drained_ev);
                if (ctx->tx_data_ev) SetEvent(ctx->tx_data_ev);
                if (ctx->tx_count >= TX_BUF_CAP &&
                    !InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                    ctx->tx_space_ev) {
                    ResetEvent(ctx->tx_space_ev);
                }
                LeaveCriticalSection(&ctx->tx_cs);
                total_written += pushed;
                continue;
            }
            if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->tx_space_ev) {
                ResetEvent(ctx->tx_space_ev);
            }
            LeaveCriticalSection(&ctx->tx_cs);
            DWORD elapsed = (DWORD)(GetTickCount() - start_ms);
            if (elapsed >= wto) {
                st = FT_IO_ERROR;
                break;
            }
            DWORD wait_ms = wto - elapsed;
            if (wait_ms > 50u) wait_ms = 50u;
            if (ctx->tx_space_ev) {
                WaitForSingleObject(ctx->tx_space_ev, wait_ms);
            } else {
                Sleep(1);
            }
        }
        release_handle(ctx);
        if (lpBytesWritten) *lpBytesWritten = total_written;
        return st;
    }

    tx_flush(ctx);
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0 ||
        InterlockedCompareExchange(&ctx->tx_dead, 0, 0) != 0) {
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }
    tx_err = InterlockedCompareExchange(&ctx->tx_error, 0, 0);
    if (tx_err != (LONG)FT_OK) {
        release_handle(ctx);
        return (FT_STATUS)tx_err;
    }
    while (total_written < (uint32_t)dwBytesToWrite) {
        uint32_t chunk = (uint32_t)dwBytesToWrite - total_written;
        if (chunk > 524288u) chunk = 524288u;
        uint32_t written = 0;
        uint32_t rlen = 0;
        st = rpc_ctrl(ctx, CMD_WRITE, 0, src + total_written, chunk, &written, sizeof(written), &rlen);
        if (rlen == 4) total_written += written;
        if (st != FT_OK || written < chunk) break;
    }
    release_handle(ctx);
    if (lpBytesWritten) *lpBytesWritten = total_written;
    return st;
}

FT_STATUS WINAPI FT_Read(FT_HANDLE ftHandle, LPVOID lpBuffer, DWORD dwBytesToRead, LPDWORD lpBytesReturned) {
    if (lpBytesReturned) *lpBytesReturned = 0;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (dwBytesToRead == 0) {
        release_handle(ctx);
        return FT_OK;
    }
    if (!lpBuffer) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
        release_handle(ctx);
        return FT_INVALID_HANDLE;
    }
    if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0) {
        release_handle(ctx);
        return FT_DEVICE_NOT_FOUND;
    }

    uint8_t *dst = (uint8_t *)lpBuffer;
    uint32_t total_read = 0;
    FT_STATUS st = FT_OK;

    if (InterlockedCompareExchange(&ctx->rx_pump_active, 0, 0) != 0) {
        EnterCriticalSection(&ctx->rx_io_cs);
        DWORD rto = (DWORD)InterlockedCompareExchange(&ctx->read_timeout_ms, 0, 0);
        DWORD start_ms = GetTickCount();
        EnterCriticalSection(&ctx->rx_buf_cs);
        uint32_t start_purge_gen = ctx->rx_purge_gen;
        LeaveCriticalSection(&ctx->rx_buf_cs);

        while (total_read < (uint32_t)dwBytesToRead) {
            uint32_t remaining = (uint32_t)dwBytesToRead - total_read;
            DWORD wait_ms = 200u;
            EnterCriticalSection(&ctx->rx_buf_cs);
            if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0) {
                LeaveCriticalSection(&ctx->rx_buf_cs);
                break;
            }
            if (ctx->rx_purge_gen != start_purge_gen) {
                LeaveCriticalSection(&ctx->rx_buf_cs);
                st = FT_OK;
                break;
            }
            uint32_t from_local = local_rx_pop(ctx, dst + total_read, remaining);
            if (from_local > 0u) {
                if (ctx->rx_count == 0u &&
                    !InterlockedCompareExchange(&ctx->rx_dead, 0, 0) &&
                    !InterlockedCompareExchange(&ctx->closing, 0, 0) &&
                    ctx->rx_data_ev) {
                    ResetEvent(ctx->rx_data_ev);
                }
                if (ctx->rx_purging == 0u && ctx->rx_count < RX_BUF_CAP && ctx->rx_space_ev) {
                    SetEvent(ctx->rx_space_ev);
                }
            }
            total_read += from_local;
            if (total_read >= (uint32_t)dwBytesToRead) {
                LeaveCriticalSection(&ctx->rx_buf_cs);
                st = FT_OK;
                break;
            }
            if (InterlockedCompareExchange(&ctx->rx_dead, 0, 0) != 0) {
                LeaveCriticalSection(&ctx->rx_buf_cs);
                st = FT_DEVICE_NOT_FOUND;
                break;
            }
            if (rto != 0u) {
                DWORD elapsed = (DWORD)(GetTickCount() - start_ms);
                if (elapsed >= rto) {
                    LeaveCriticalSection(&ctx->rx_buf_cs);
                    st = FT_OK;
                    break;
                }
                wait_ms = rto - elapsed;
                if (wait_ms > 200u) wait_ms = 200u;
            }
            if (ctx->rx_purge_ev) ResetEvent(ctx->rx_purge_ev);
            LeaveCriticalSection(&ctx->rx_buf_cs);

            HANDLE hs[2] = {ctx->rx_data_ev, ctx->rx_purge_ev};
            WaitForMultipleObjects(2, hs, FALSE, wait_ms);
        }
        LeaveCriticalSection(&ctx->rx_io_cs);
        if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 && total_read == 0u && st == FT_OK) {
            st = FT_INVALID_HANDLE;
        }
        release_handle(ctx);
        if (lpBytesReturned) *lpBytesReturned = total_read;
        return st;
    }

    EnterCriticalSection(&ctx->rx_io_cs);
    while (total_read < (uint32_t)dwBytesToRead && !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
        uint32_t remaining = (uint32_t)dwBytesToRead - total_read;
        uint32_t from_local;
        uint32_t free_space;
        uint32_t purge_gen;

        EnterCriticalSection(&ctx->rx_buf_cs);
        from_local = local_rx_pop(ctx, dst + total_read, remaining);
        free_space = RX_BUF_CAP - ctx->rx_count;
        purge_gen = ctx->rx_purge_gen;
        LeaveCriticalSection(&ctx->rx_buf_cs);

        total_read += from_local;
        if (total_read >= (uint32_t)dwBytesToRead) {
            st = FT_OK;
            break;
        }

        remaining = (uint32_t)dwBytesToRead - total_read;
        uint32_t need = (remaining > RX_BUF_CAP) ? RX_BUF_CAP : remaining;
        uint32_t extra = (free_space < 4096u) ? free_space : 4096u;
        uint32_t fetch_max = need + extra;
        if (fetch_max > RX_BUF_CAP) fetch_max = RX_BUF_CAP;
        if (fetch_max < need) fetch_max = need;

        uint32_t rto = (uint32_t)InterlockedCompareExchange(&ctx->read_timeout_ms, 0, 0);
        uint32_t slice_rto = (rto == 0u) ? 5000u : rto;
        if (slice_rto > 60000u) slice_rto = 60000u;
        uint32_t req[3] = {need, slice_rto, fetch_max};
        uint32_t rlen = 0;
        int terr = 0;
        EnterCriticalSection(&ctx->sock_cs);
        SOCKET s = ctx->rx_sock;
        LeaveCriticalSection(&ctx->sock_cs);
        if (s == INVALID_SOCKET && !InterlockedCompareExchange(&ctx->closing, 0, 0)) {
            SOCKET ns = connect_broker();
            if (ns != INVALID_SOCKET) {
                EnterCriticalSection(&ctx->sock_cs);
                if (!InterlockedCompareExchange(&ctx->closing, 0, 0) && ctx->rx_sock == INVALID_SOCKET) {
                    ctx->rx_sock = ns;
                    ctx->rx_sock_to = 5000u;
                    s = ns;
                    ns = INVALID_SOCKET;
                } else {
                    s = ctx->rx_sock;
                }
                LeaveCriticalSection(&ctx->sock_cs);
                if (ns != INVALID_SOCKET) closesocket(ns);
            }
        }
        if (s != INVALID_SOCKET) {
            DWORD rto_sock = (DWORD)(slice_rto + 2000u);
            if (rto_sock < 5000u) rto_sock = 5000u;
            if (rto_sock != ctx->rx_sock_to) {
                if (setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&rto_sock, sizeof(rto_sock)) == 0) {
                    ctx->rx_sock_to = rto_sock;
                }
            }
        }
        st = rpc_call_sock_ex(
            s,
            CMD_READ,
            0,
            ctx->broker_handle,
            req,
            sizeof(req),
            ctx->rx_rpc_buf,
            RX_BUF_CAP,
            &rlen,
            &terr
        );
        if (terr && s != INVALID_SOCKET) {
            SOCKET to_close = INVALID_SOCKET;
            EnterCriticalSection(&ctx->sock_cs);
            if (ctx->rx_sock == s) {
                to_close = ctx->rx_sock;
                ctx->rx_sock = INVALID_SOCKET;
                ctx->rx_sock_to = 0u;
            }
            LeaveCriticalSection(&ctx->sock_cs);
            if (to_close != INVALID_SOCKET) closesocket(to_close);
        }

        if (st == FT_DEVICE_NOT_FOUND || st == FT_INVALID_HANDLE) {
            local_rx_purge(ctx);
            break;
        }

        int purged = 0;
        uint32_t take = 0;
        EnterCriticalSection(&ctx->rx_buf_cs);
        if (ctx->rx_purge_gen != purge_gen) {
            purged = 1;
        } else if (rlen > 0u) {
            take = (rlen < need) ? rlen : need;
            if (rlen > take) {
                local_rx_push(ctx, ctx->rx_rpc_buf + take, rlen - take);
            }
        }
        LeaveCriticalSection(&ctx->rx_buf_cs);

        if (purged) {
            if (st != FT_OK && total_read > 0u) {
                st = FT_OK;
            }
            break;
        }
        if (take > 0u) {
            memcpy(dst + total_read, ctx->rx_rpc_buf, take);
            total_read += take;
        }
        if (st != FT_OK) {
            if (total_read > 0u) {
                st = FT_OK;
            }
            break;
        }
        if (rlen < need && rto != 0u) {
            break;
        }
    }
    LeaveCriticalSection(&ctx->rx_io_cs);
    if (InterlockedCompareExchange(&ctx->closing, 0, 0) != 0 && total_read == 0u && st == FT_OK) {
        st = FT_INVALID_HANDLE;
    }
    release_handle(ctx);

    if (lpBytesReturned) *lpBytesReturned = total_read;
    return st;
}

FT_STATUS WINAPI FT_ReadEE(FT_HANDLE ftHandle, DWORD dwWordOffset, LPWORD lpwValue) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!lpwValue) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    uint32_t off = (uint32_t)dwWordOffset;
    uint16_t word = 0;
    uint32_t rlen = 0;
    FT_STATUS st = rpc_ctrl(ctx, CMD_READ_EE, 0, &off, sizeof(off), &word, sizeof(word), &rlen);
    if (st == FT_OK && rlen == 2) *lpwValue = word;
    release_handle(ctx);
    return st;
}

/* Never mutate hardware EEPROM from Wine */
static FT_STATUS reject_ee_write(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    release_handle(ctx);
    return FT_NOT_SUPPORTED;
}

FT_STATUS WINAPI FT_WriteEE(FT_HANDLE ftHandle, DWORD dwWordOffset, WORD wValue) { (void)dwWordOffset; (void)wValue; return reject_ee_write(ftHandle); }
FT_STATUS WINAPI FT_EraseEE(FT_HANDLE ftHandle) { return reject_ee_write(ftHandle); }
FT_STATUS WINAPI FT_EE_Program(FT_HANDLE ftHandle, PVOID pData) { (void)pData; return reject_ee_write(ftHandle); }
FT_STATUS WINAPI FT_EE_ProgramEx(FT_HANDLE ftHandle, PVOID pData, char *Manufacturer, char *ManufacturerId, char *Description, char *SerialNumber) {
    (void)pData; (void)Manufacturer; (void)ManufacturerId; (void)Description; (void)SerialNumber;
    return reject_ee_write(ftHandle);
}
FT_STATUS WINAPI FT_EEPROM_Program(FT_HANDLE ftHandle, PVOID eepromData, DWORD eepromDataSize, char *Manufacturer, char *ManufacturerId, char *Description, char *SerialNumber) {
    (void)eepromData; (void)eepromDataSize; (void)Manufacturer; (void)ManufacturerId; (void)Description; (void)SerialNumber;
    return reject_ee_write(ftHandle);
}

static int is_upper_alnum(unsigned char c) {
    return (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
}

FT_STATUS WINAPI FT_EE_ReadEx(FT_HANDLE ftHandle, PVOID pData, char *Manufacturer, char *ManufacturerId, char *Description, char *SerialNumber) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    RpcDeviceInfoPayload info;
    FT_STATUS st = query_device_info_ctrl(ctx, &info);
    release_handle(ctx);
    if (st != FT_OK) return FT_DEVICE_NOT_FOUND;
    DWORD vid = (info.id >> 16) & 0xFFFFu;
    DWORD pid = info.id & 0xFFFFu;
    int is_ross = (vid == 0x0403u && (pid == 0xFA20u || pid == 0xFA24u || pid == 0xFA30u));
    char mfg_buf[32];
    memset(mfg_buf, 0, sizeof(mfg_buf));
    if (info.manufacturer[0] != '\0') {
        copy_cstr_bounded(mfg_buf, info.manufacturer, sizeof(mfg_buf));
    } else if (is_ross) {
        memcpy(mfg_buf, "Ross-Tech", 10);
    } else {
        memcpy(mfg_buf, "FTDI", 5);
    }
    if (Manufacturer) copy_cstr_bounded(Manufacturer, mfg_buf, sizeof(mfg_buf));
    if (ManufacturerId) {
        char mfg_id[16];
        memset(mfg_id, 0, sizeof(mfg_id));
        if (is_ross || _strnicmp(mfg_buf, "Ross-Tech", 9) == 0) {
            mfg_id[0] = 'R';
            mfg_id[1] = 'T';
        } else if (is_upper_alnum((unsigned char)info.serial[0]) &&
                   is_upper_alnum((unsigned char)info.serial[1])) {
            mfg_id[0] = info.serial[0];
            mfg_id[1] = info.serial[1];
        } else {
            mfg_id[0] = 'F';
            mfg_id[1] = 'T';
        }
        copy_cstr_bounded(ManufacturerId, mfg_id, sizeof(mfg_id));
    }
    if (Description) copy_cstr_bounded(Description, info.description, 64);
    if (SerialNumber) copy_cstr_bounded(SerialNumber, info.serial, 16);
    if (pData) {
        FT_PROGRAM_DATA_COMPAT *pd = (FT_PROGRAM_DATA_COMPAT *)pData;
        pd->VendorId = (WORD)vid;
        pd->ProductId = (WORD)pid;
        pd->MaxPower = 100;
    }
    return FT_OK;
}

FT_STATUS WINAPI FT_EE_Read(FT_HANDLE ftHandle, PVOID pData) {
    FT_PROGRAM_DATA_COMPAT *pd = (FT_PROGRAM_DATA_COMPAT *)pData;
    if (pd) {
        return FT_EE_ReadEx(ftHandle, pData, pd->Manufacturer, pd->ManufacturerId, pd->Description, pd->SerialNumber);
    }
    return FT_EE_ReadEx(ftHandle, NULL, NULL, NULL, NULL, NULL);
}

FT_STATUS WINAPI FT_EEPROM_Read(FT_HANDLE ftHandle, PVOID eepromData, DWORD eepromDataSize, char *Manufacturer, char *ManufacturerId, char *Description, char *SerialNumber) {
    (void)eepromData; (void)eepromDataSize;
    return FT_EE_ReadEx(ftHandle, NULL, Manufacturer, ManufacturerId, Description, SerialNumber);
}

FT_STATUS WINAPI FT_EE_UASize(FT_HANDLE ftHandle, LPDWORD lpdwSize) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!lpdwSize) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    *lpdwSize = 0;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_EE_UARead(FT_HANDLE ftHandle, PUCHAR pucData, DWORD dwDataLen, LPDWORD lpdwBytesRead) {
    (void)pucData; (void)dwDataLen;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (lpdwBytesRead) *lpdwBytesRead = 0;
    release_handle(ctx);
    return FT_OK;
}

FT_STATUS WINAPI FT_EE_UAWrite(FT_HANDLE ftHandle, PUCHAR pucData, DWORD dwDataLen) {
    (void)pucData; (void)dwDataLen;
    return reject_ee_write(ftHandle);
}

FT_STATUS WINAPI FT_EE_ReadConfig(FT_HANDLE ftHandle, UCHAR ucAddress, PUCHAR pucValue) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!pucValue) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    (void)ucAddress;
    *pucValue = 0;
    release_handle(ctx);
    return FT_NOT_SUPPORTED;
}

FT_STATUS WINAPI FT_EE_WriteConfig(FT_HANDLE ftHandle, UCHAR ucAddress, UCHAR ucValue) {
    (void)ucAddress; (void)ucValue;
    return reject_ee_write(ftHandle);
}

FT_STATUS WINAPI FT_EE_ReadECC(FT_HANDLE ftHandle, UCHAR ucOption, LPWORD lpwValue) {
    (void)ucOption;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FT_INVALID_HANDLE;
    if (!lpwValue) {
        release_handle(ctx);
        return FT_INVALID_PARAMETER;
    }
    *lpwValue = 0;
    release_handle(ctx);
    return FT_OK;
}

/* W32 compatibility / stub exports to satisfy full RT-USB.dll export table */
FT_STATUS WINAPI FT_IoCtl(FT_HANDLE ftHandle, DWORD dwIoControlCode, LPVOID lpInBuf, DWORD nInBufSize, LPVOID lpOutBuf, DWORD nOutBufSize, LPDWORD lpBytesReturned, LPOVERLAPPED lpOverlapped) {
    (void)dwIoControlCode; (void)lpInBuf; (void)nInBufSize; (void)lpOutBuf; (void)nOutBufSize; (void)lpOverlapped;
    if (lpBytesReturned) *lpBytesReturned = 0;
    return reject_ee_write(ftHandle);
}

FT_HANDLE WINAPI FT_W32_CreateFile(LPCSTR lpszName, DWORD dwAccess, DWORD dwShareMode, LPSECURITY_ATTRIBUTES lpSecurityAttributes, DWORD dwCreate, DWORD dwAttrsAndFlags, HANDLE hTemplate) {
    (void)lpszName; (void)dwAccess; (void)dwShareMode; (void)lpSecurityAttributes; (void)dwCreate; (void)dwAttrsAndFlags; (void)hTemplate;
    FT_HANDLE h = NULL;
    if (FT_Open(0, &h) == FT_OK) return h;
    return INVALID_HANDLE_VALUE;
}
BOOL WINAPI FT_W32_CloseHandle(FT_HANDLE ftHandle) { return FT_Close(ftHandle) == FT_OK; }
#define W32_EV_MODEM_MASK (EV_CTS | EV_DSR | EV_RLSD | EV_RING)

static void set_w32_err(FtDeviceCtx *ctx, DWORD err) {
    if (ctx) {
        EnterCriticalSection(&ctx->w32_cs);
        ctx->w32_last_error = err;
        LeaveCriticalSection(&ctx->w32_cs);
    }
    SetLastError(err);
}

static DWORD ft_status_to_win32_err(FT_STATUS st) {
    switch (st) {
        case FT_OK: return ERROR_SUCCESS;
        case FT_INVALID_HANDLE: return ERROR_INVALID_HANDLE;
        case FT_DEVICE_NOT_FOUND: return ERROR_DEVICE_NOT_CONNECTED;
        case FT_DEVICE_NOT_OPENED: return ERROR_INVALID_HANDLE;
        case FT_INVALID_PARAMETER: return ERROR_INVALID_PARAMETER;
        case FT_INVALID_BAUD_RATE: return ERROR_INVALID_PARAMETER;
        case FT_NOT_SUPPORTED: return ERROR_NOT_SUPPORTED;
        case FT_INSUFFICIENT_RESOURCES: return ERROR_NOT_ENOUGH_MEMORY;
        default: return ERROR_IO_DEVICE;
    }
}

static ULONG compute_w32_read_timeout(const COMMTIMEOUTS *to, DWORD nbytes, int has_nbytes) {
    if (to->ReadIntervalTimeout == MAXDWORD &&
        to->ReadTotalTimeoutMultiplier == 0u &&
        to->ReadTotalTimeoutConstant == 0u) {
        return 1u;
    }
    if (!has_nbytes) {
        if (to->ReadTotalTimeoutConstant > 0u) return (ULONG)to->ReadTotalTimeoutConstant;
        if (to->ReadTotalTimeoutMultiplier > 0u) return (ULONG)to->ReadTotalTimeoutMultiplier;
        return 0u;
    }
    uint64_t total = (uint64_t)to->ReadTotalTimeoutConstant +
                     (uint64_t)to->ReadTotalTimeoutMultiplier * (uint64_t)nbytes;
    if (total > 0xFFFFFFFFull) total = 0xFFFFFFFFull;
    return (ULONG)total;
}

BOOL WINAPI FT_W32_ReadFile(FT_HANDLE ftHandle, LPVOID lpBuffer, DWORD nBufferSize, LPDWORD lpBytesReturned, LPOVERLAPPED lpOverlapped) {
    (void)lpOverlapped;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        if (lpBytesReturned) *lpBytesReturned = 0u;
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    COMMTIMEOUTS to;
    int to_set = 0;
    EnterCriticalSection(&ctx->w32_cs);
    if (ctx->w32_timeouts_set) {
        to = ctx->w32_timeouts;
        to_set = 1;
    }
    LeaveCriticalSection(&ctx->w32_cs);
    if (to_set && nBufferSize > 0u) {
        ULONG rt = compute_w32_read_timeout(&to, nBufferSize, 1);
        InterlockedExchange(&ctx->read_timeout_ms, (LONG)rt);
    }
    FT_STATUS st = FT_Read(ftHandle, lpBuffer, nBufferSize, lpBytesReturned);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_WriteFile(FT_HANDLE ftHandle, LPVOID lpBuffer, DWORD nBufferSize, LPDWORD lpBytesWritten, LPOVERLAPPED lpOverlapped) {
    (void)lpOverlapped;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        if (lpBytesWritten) *lpBytesWritten = 0;
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    FT_STATUS st = FT_Write(ftHandle, lpBuffer, nBufferSize, lpBytesWritten);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_GetOverlappedResult(FT_HANDLE ftHandle, LPOVERLAPPED lpOverlapped, LPDWORD lpdwBytesTransferred, BOOL bWait) {
    (void)ftHandle; (void)lpOverlapped; (void)bWait;
    if (lpdwBytesTransferred) *lpdwBytesTransferred = 0;
    return FALSE;
}
BOOL WINAPI FT_W32_ClearCommBreak(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    FT_STATUS st = FT_SetBreakOff(ftHandle);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}

static BOOL check_handle_valid(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return FALSE;
    release_handle(ctx);
    return TRUE;
}

BOOL WINAPI FT_W32_ClearCommError(FT_HANDLE ftHandle, LPDWORD lpdwErrors, PVOID lpftComstat) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    DWORD rx = 0u;
    FT_STATUS st = FT_GetQueueStatus(ftHandle, &rx);
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    if (lpdwErrors) *lpdwErrors = 0u;
    if (lpftComstat) {
        EnterCriticalSection(&ctx->tx_cs);
        DWORD tx_in_q = ctx->tx_count + ctx->tx_in_flight_bytes;
        LeaveCriticalSection(&ctx->tx_cs);
        COMSTAT *cs = (COMSTAT *)lpftComstat;
        memset(cs, 0, sizeof(COMSTAT));
        cs->cbInQue = rx;
        cs->cbOutQue = tx_in_q;
    }
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
BOOL WINAPI FT_W32_EscapeCommFunction(FT_HANDLE ftHandle, DWORD dwFunc) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    FT_STATUS st = FT_OK;
    switch (dwFunc) {
        case SETDTR:   st = FT_SetDtr(ftHandle); break;
        case CLRDTR:   st = FT_ClrDtr(ftHandle); break;
        case SETRTS:   st = FT_SetRts(ftHandle); break;
        case CLRRTS:   st = FT_ClrRts(ftHandle); break;
        case SETBREAK: st = FT_SetBreakOn(ftHandle); break;
        case CLRBREAK: st = FT_SetBreakOff(ftHandle); break;
        case SETXOFF:
        case SETXON:
            st = FT_OK;
            break;
        default:
            st = FT_INVALID_PARAMETER;
            break;
    }
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_GetCommModemStatus(FT_HANDLE ftHandle, LPDWORD lpdwModemStatus) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        if (lpdwModemStatus) *lpdwModemStatus = 0u;
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    ULONG ms = 0;
    FT_STATUS st = FT_GetModemStatus(ftHandle, &ms);
    if (lpdwModemStatus) *lpdwModemStatus = (st == FT_OK) ? ms : 0u;
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_GetCommState(FT_HANDLE ftHandle, PVOID lpftDcb) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!lpftDcb) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    DCB *dcb = (DCB *)lpftDcb;
    EnterCriticalSection(&ctx->w32_cs);
    *dcb = ctx->w32_dcb;
    LeaveCriticalSection(&ctx->w32_cs);
    dcb->DCBlength = (DWORD)sizeof(DCB);
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
BOOL WINAPI FT_W32_GetCommTimeouts(FT_HANDLE ftHandle, PVOID pTimeouts) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!pTimeouts) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    COMMTIMEOUTS *to = (COMMTIMEOUTS *)pTimeouts;
    EnterCriticalSection(&ctx->w32_cs);
    *to = ctx->w32_timeouts;
    LeaveCriticalSection(&ctx->w32_cs);
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
DWORD WINAPI FT_W32_GetLastError(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) return ERROR_INVALID_HANDLE;
    EnterCriticalSection(&ctx->w32_cs);
    DWORD err = ctx->w32_last_error;
    LeaveCriticalSection(&ctx->w32_cs);
    release_handle(ctx);
    return err;
}
BOOL WINAPI FT_W32_PurgeComm(FT_HANDLE ftHandle, DWORD dwMask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    ULONG ft_mask = 0;
    if (dwMask & (0x0002u | 0x0008u)) ft_mask |= 1u; /* PURGE_RXABORT | PURGE_RXCLEAR -> FT_PURGE_RX */
    if (dwMask & (0x0001u | 0x0004u)) ft_mask |= 2u; /* PURGE_TXABORT | PURGE_TXCLEAR -> FT_PURGE_TX */
    FT_STATUS st = FT_Purge(ftHandle, ft_mask);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_SetCommBreak(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    FT_STATUS st = FT_SetBreakOn(ftHandle);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_SetCommMask(FT_HANDLE ftHandle, ULONG ulEventMask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    EnterCriticalSection(&ctx->w32_cs);
    ctx->w32_comm_mask = (DWORD)ulEventMask;
    LeaveCriticalSection(&ctx->w32_cs);
    DWORD ft_mask = 0u;
    if (ulEventMask & EV_RXCHAR) ft_mask |= FT_EVENT_RXCHAR;
    if (ulEventMask & W32_EV_MODEM_MASK) ft_mask |= FT_EVENT_MODEM_STATUS;
    FT_STATUS st = FT_SetWaitMask(ftHandle, ft_mask);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_SetCommState(FT_HANDLE ftHandle, PVOID lpftDcb) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!lpftDcb) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    const DCB *dcb = (const DCB *)lpftDcb;
    FT_STATUS st = FT_OK;
    if (dcb->BaudRate > 0u) {
        st = FT_SetBaudRate(ftHandle, (ULONG)dcb->BaudRate);
        if (st != FT_OK) {
            set_w32_err(ctx, ft_status_to_win32_err(st));
            release_handle(ctx);
            return FALSE;
        }
    }
    UCHAR byte_size = (dcb->ByteSize == 7u || dcb->ByteSize == 8u) ? dcb->ByteSize : 8u;
    UCHAR stop_bits = 0u;
    switch (dcb->StopBits) {
        case ONESTOPBIT:   stop_bits = 0u; break;
        case ONE5STOPBITS: stop_bits = 1u; break;
        case TWOSTOPBITS:  stop_bits = 2u; break;
        default:           stop_bits = 0u; break;
    }
    UCHAR parity = (dcb->Parity <= 4u) ? dcb->Parity : (UCHAR)NOPARITY;
    st = FT_SetDataCharacteristics(ftHandle, byte_size, stop_bits, parity);
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    USHORT flow = 0u;
    if (dcb->fOutxCtsFlow || dcb->fRtsControl == RTS_CONTROL_HANDSHAKE) {
        flow = 0x0100u; /* FT_FLOW_RTS_CTS */
    } else if (dcb->fOutxDsrFlow || dcb->fDtrControl == DTR_CONTROL_HANDSHAKE) {
        flow = 0x0200u; /* FT_FLOW_DTR_DSR */
    } else if (dcb->fOutX || dcb->fInX) {
        flow = 0x0400u; /* FT_FLOW_XON_XOFF */
    }
    st = FT_SetFlowControl(ftHandle, flow, (UCHAR)dcb->XonChar, (UCHAR)dcb->XoffChar);
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    if (dcb->fDtrControl == DTR_CONTROL_ENABLE) {
        st = FT_SetDtr(ftHandle);
    } else if (dcb->fDtrControl == DTR_CONTROL_DISABLE) {
        st = FT_ClrDtr(ftHandle);
    }
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    if (dcb->fRtsControl == RTS_CONTROL_ENABLE) {
        st = FT_SetRts(ftHandle);
    } else if (dcb->fRtsControl == RTS_CONTROL_DISABLE) {
        st = FT_ClrRts(ftHandle);
    }
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    EnterCriticalSection(&ctx->w32_cs);
    ctx->w32_dcb = *dcb;
    ctx->w32_dcb.DCBlength = (DWORD)sizeof(DCB);
    LeaveCriticalSection(&ctx->w32_cs);
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
BOOL WINAPI FT_W32_SetCommTimeouts(FT_HANDLE ftHandle, PVOID pTimeouts) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!pTimeouts) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    const COMMTIMEOUTS *to = (const COMMTIMEOUTS *)pTimeouts;
    ULONG rt = compute_w32_read_timeout(to, 0u, 0);
    ULONG wt = (to->WriteTotalTimeoutConstant > 0u)
        ? (ULONG)to->WriteTotalTimeoutConstant
        : ((to->WriteTotalTimeoutMultiplier > 0u) ? (ULONG)to->WriteTotalTimeoutMultiplier : 2000u);
    FT_STATUS st = FT_SetTimeouts(ftHandle, rt, wt);
    if (st == FT_OK) {
        EnterCriticalSection(&ctx->w32_cs);
        ctx->w32_timeouts = *to;
        ctx->w32_timeouts_set = 1;
        LeaveCriticalSection(&ctx->w32_cs);
    }
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_SetupComm(FT_HANDLE ftHandle, DWORD dwReadBufferSize, DWORD dwWriteBufferSize) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    FT_STATUS st = FT_SetUSBParameters(ftHandle, dwReadBufferSize, dwWriteBufferSize);
    set_w32_err(ctx, ft_status_to_win32_err(st));
    release_handle(ctx);
    return st == FT_OK;
}
BOOL WINAPI FT_W32_WaitCommEvent(FT_HANDLE ftHandle, PULONG pulEvent, LPOVERLAPPED lpOverlapped) {
    if (pulEvent) *pulEvent = 0u;
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!pulEvent) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    if (lpOverlapped != NULL) {
        set_w32_err(ctx, ERROR_NOT_SUPPORTED);
        release_handle(ctx);
        return FALSE;
    }
    DWORD saved_mask = 0u;
    EnterCriticalSection(&ctx->w32_cs);
    saved_mask = ctx->w32_comm_mask;
    LeaveCriticalSection(&ctx->w32_cs);
    DWORD ft_ev = 0u;
    FT_STATUS st = FT_WaitOnMask(ftHandle, &ft_ev);
    if (st != FT_OK) {
        set_w32_err(ctx, ft_status_to_win32_err(st));
        release_handle(ctx);
        return FALSE;
    }
    ULONG ev = 0u;
    if (ft_ev & FT_EVENT_RXCHAR) ev |= EV_RXCHAR;
    if (ft_ev & FT_EVENT_MODEM_STATUS) {
        DWORD modem_bits = saved_mask & (DWORD)W32_EV_MODEM_MASK;
        ev |= (modem_bits != 0u) ? modem_bits : EV_CTS;
    }
    *pulEvent = ev;
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
BOOL WINAPI FT_W32_GetCommMask(FT_HANDLE ftHandle, LPDWORD lpdwEventMask) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    if (!lpdwEventMask) {
        set_w32_err(ctx, ERROR_INVALID_PARAMETER);
        release_handle(ctx);
        return FALSE;
    }
    EnterCriticalSection(&ctx->w32_cs);
    *lpdwEventMask = ctx->w32_comm_mask;
    LeaveCriticalSection(&ctx->w32_cs);
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
BOOL WINAPI FT_W32_CancelIo(FT_HANDLE ftHandle) {
    FtDeviceCtx *ctx = acquire_handle(ftHandle);
    if (!ctx) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
    }
    InterlockedIncrement(&ctx->wait_cancel_gen);
    if (ctx->wait_cancel_ev) SetEvent(ctx->wait_cancel_ev);
    EnterCriticalSection(&ctx->sock_cs);
    SOCKET ws = ctx->wait_sock;
    if (ws != INVALID_SOCKET) shutdown(ws, SD_BOTH);
    LeaveCriticalSection(&ctx->sock_cs);
    set_w32_err(ctx, ERROR_SUCCESS);
    release_handle(ctx);
    return TRUE;
}
FT_STATUS WINAPI FT_ComPortIdle(FT_HANDLE ftHandle) { return check_handle_valid(ftHandle) ? FT_OK : FT_INVALID_HANDLE; }
FT_STATUS WINAPI FT_ComPortCancelIdle(FT_HANDLE ftHandle) { return check_handle_valid(ftHandle) ? FT_OK : FT_INVALID_HANDLE; }

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID lpvReserved) {
    (void)hinstDLL;
    if (fdwReason == DLL_PROCESS_ATTACH) {
        InitializeCriticalSection(&g_lock);
        DisableThreadLibraryCalls(hinstDLL);
    } else if (fdwReason == DLL_PROCESS_DETACH) {
        if (lpvReserved != NULL) return TRUE;
        for (uint32_t i = 0; i < MAX_FT_SLOTS; i++) {
            if (g_slots[i].cs_inited) {
                if (g_slots[i].rx_data_ev) { CloseHandle(g_slots[i].rx_data_ev); g_slots[i].rx_data_ev = NULL; }
                if (g_slots[i].rx_space_ev) { CloseHandle(g_slots[i].rx_space_ev); g_slots[i].rx_space_ev = NULL; }
                if (g_slots[i].rx_purge_ev) { CloseHandle(g_slots[i].rx_purge_ev); g_slots[i].rx_purge_ev = NULL; }
                if (g_slots[i].wait_cancel_ev) { CloseHandle(g_slots[i].wait_cancel_ev); g_slots[i].wait_cancel_ev = NULL; }
                if (g_slots[i].tx_data_ev) { CloseHandle(g_slots[i].tx_data_ev); g_slots[i].tx_data_ev = NULL; }
                if (g_slots[i].tx_space_ev) { CloseHandle(g_slots[i].tx_space_ev); g_slots[i].tx_space_ev = NULL; }
                if (g_slots[i].tx_drained_ev) { CloseHandle(g_slots[i].tx_drained_ev); g_slots[i].tx_drained_ev = NULL; }
                DeleteCriticalSection(&g_slots[i].sock_cs);
                DeleteCriticalSection(&g_slots[i].ctrl_cs);
                DeleteCriticalSection(&g_slots[i].status_cs);
                DeleteCriticalSection(&g_slots[i].tx_cs);
                DeleteCriticalSection(&g_slots[i].rx_io_cs);
                DeleteCriticalSection(&g_slots[i].rx_buf_cs);
                DeleteCriticalSection(&g_slots[i].ev_cs);
                DeleteCriticalSection(&g_slots[i].wait_cs);
                DeleteCriticalSection(&g_slots[i].w32_cs);
                g_slots[i].cs_inited = 0;
            }
        }
        DeleteCriticalSection(&g_lock);
    }
    return TRUE;
}
