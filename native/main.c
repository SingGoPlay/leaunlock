/*
 * leaunlock_native — zygisk module for ColorOS (OnePlus PJZ110, Android 17)
 *
 * Replicates the "LE Audio discovery gates" part of Flyfish233's
 * lea-native-filter zygisk .so, against OUR ROM's libbluetooth_jni.so
 * (offsets hardcoded, prologue-verified before hooking).
 *
 * Gates (see docs/FINDINGS_native_filter.md):
 *   A 0xaeae04  EIR report fn      — parse EIR, register bypass cache, merge LE uuids
 *   B 0xdf6f6c  ADV filter         — force-allow devices in cache
 *   C 0x701008  discoverable gate  — return true if EIR contains 0x184E
 *   D 0x653988  BTA lea whitelist  — clear suppress flag for cached devices
 *   E 0x6372c0  GATT UUID helper   — force true for cached devices
 *
 * Only runs inside com.android.bluetooth. No audio-tuning hooks (F/G/H skipped).
 */
#include <stdint.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <string.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>
#include <stdlib.h>
#include <fcntl.h>
#include <time.h>
#include <sys/syscall.h>
#include <android/log.h>

#define TAG "leaunlock-native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* ------------------------------------------------------------------ */
/* 全链路追踪（v0.12）：写进和 Java 侧同一个文件，按时间天然对齐       */
/*   /data/misc/bluedroid/leaunlock_trace.log                          */
/*   Java 侧写 S0..S9 阶段，native 侧写 NATIVE / S4.ADV                */
/* ------------------------------------------------------------------ */
static const char *TRACE_PATH = "/data/misc/bluedroid/leaunlock_trace.log";

static void ntrace(const char *cat, const char *fmt, ...) {
    char msg[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tmv;
    localtime_r(&ts.tv_sec, &tmv);

    char line[352];
    int n = snprintf(line, sizeof(line), "%02d:%02d:%02d.%03d %d-%d %s %s\n",
                     tmv.tm_hour, tmv.tm_min, tmv.tm_sec,
                     (int)(ts.tv_nsec / 1000000),
                     (int)getpid(), (int)syscall(__NR_gettid), cat, msg);
    if (n <= 0) return;
    if (n > (int)sizeof(line)) n = (int)sizeof(line);

    int fd = open(TRACE_PATH, O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd < 0) {
        /* 可能是 root 调试留下的 0600 文件：目录可写，删了重建 */
        unlink(TRACE_PATH);
        fd = open(TRACE_PATH, O_WRONLY | O_CREAT | O_APPEND, 0666);
    }
    if (fd < 0) return;
    ssize_t w = write(fd, line, (size_t)n);
    (void)w;
    close(fd);
}

/* 每个 detour 对"每个地址"只记一次，避免 ADV 热路径把盘写爆 */
#define NA_LOG_SLOTS 24
static uint64_t g_na_addr[6][NA_LOG_SLOTS];
static int g_na_n[6];

static int na_addr_new(int detour, uint64_t a) {
    int i;
    for (i = 0; i < g_na_n[detour]; i++)
        if (g_na_addr[detour][i] == a) return 0;
    if (g_na_n[detour] >= NA_LOG_SLOTS) return 0;
    g_na_addr[detour][g_na_n[detour]++] = a;
    return 1;
}

static void fmt_addr(uint64_t a, char *out, size_t outsz) {
    snprintf(out, outsz, "%02X:%02X:%02X:%02X:%02X:%02X",
             (unsigned)((a >> 40) & 0xFF), (unsigned)((a >> 32) & 0xFF),
             (unsigned)((a >> 24) & 0xFF), (unsigned)((a >> 16) & 0xFF),
             (unsigned)((a >> 8) & 0xFF),  (unsigned)(a & 0xFF));
}

/* ------------------------------------------------------------------ */
/* minimal libc bits (we link -lc anyway, but keep prototypes local)   */
extern int snprintf(char*, size_t, const char*, ...);

/* diagnostic marker: append a line to a file inside the bluetooth process's
 * own data dir (works for com.android.bluetooth, silently no-op elsewhere) */
static void mark(const char *what) {
    static const char *P = "/data/misc/bluedroid/leaunlock_native.log";
    int fd = open(P, O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd < 0) {
        /* 可能残留了别的属主/权限的文件（例如 root 调试时创建的 0600）：
         * 目录属 bluetooth 且可写，所以可以直接删掉重建。 */
        unlink(P);
        fd = open(P, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    }
    if (fd < 0) return;
    char buf[160];
    int n = snprintf(buf, sizeof(buf), "pid=%d %s\n", (int)getpid(), what);
    if (n > 0) { ssize_t w = write(fd, buf, (size_t)n); (void)w; }
    close(fd);
}

static void markf(const char *fmt, ...) {
    char msg[160];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    mark(msg);
}

/* ------------------------------------------------------------------ */
/* TTL bypass cache: 64 slots of {addr48, last_seen_ms}                */
#define CACHE_SLOTS 64
#define CACHE_TTL_MS 120000 /* 120 s, same as flyfish */

struct cache_slot {
    uint64_t addr48;     /* device address, low 48 bits */
    uint64_t seen_ms;    /* CLOCK_BOOTTIME ms */
    uint8_t  valid;
    uint8_t  _pad[7];
};
static struct cache_slot g_cache[CACHE_SLOTS];
static pthread_mutex_t g_cache_mu = PTHREAD_MUTEX_INITIALIZER;

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (uint64_t)ts.tv_sec * 1000 + (uint64_t)ts.tv_nsec / 1000000;
}

static void cache_expire(uint64_t now) {
    for (int i = 0; i < CACHE_SLOTS; i++)
        if (g_cache[i].valid && now - g_cache[i].seen_ms > CACHE_TTL_MS)
            g_cache[i].valid = 0;
}

static void cache_put(uint64_t addr48) {
    uint64_t now = now_ms();
    pthread_mutex_lock(&g_cache_mu);
    cache_expire(now);
    /* hit? refresh */
    for (int i = 0; i < CACHE_SLOTS; i++) {
        if (g_cache[i].valid && g_cache[i].addr48 == addr48) {
            g_cache[i].seen_ms = now;
            pthread_mutex_unlock(&g_cache_mu);
            return;
        }
    }
    /* empty slot, else evict oldest */
    int slot = -1; uint64_t oldest = ~0ULL;
    for (int i = 0; i < CACHE_SLOTS; i++) {
        if (!g_cache[i].valid) { slot = i; break; }
        if (g_cache[i].seen_ms < oldest) { oldest = g_cache[i].seen_ms; slot = i; }
    }
    if (slot >= 0) {
        g_cache[slot].addr48 = addr48;
        g_cache[slot].seen_ms = now;
        g_cache[slot].valid = 1;
    }
    pthread_mutex_unlock(&g_cache_mu);
}

static int cache_has(uint64_t addr48) {
    uint64_t now = now_ms();
    int found = 0;
    pthread_mutex_lock(&g_cache_mu);
    cache_expire(now);
    for (int i = 0; i < CACHE_SLOTS; i++)
        if (g_cache[i].valid && g_cache[i].addr48 == addr48) { found = 1; break; }
    pthread_mutex_unlock(&g_cache_mu);
    return found;
}

/* read 48-bit address from a bdaddr pointer (little endian 6 bytes) */
static uint64_t read_addr48(const void *p) {
    const uint8_t *b = (const uint8_t *)p;
    return (uint64_t)b[0] | ((uint64_t)b[1] << 8) | ((uint64_t)b[2] << 16) |
           ((uint64_t)b[3] << 24) | ((uint64_t)b[4] << 32) | ((uint64_t)b[5] << 40);
}

/* ------------------------------------------------------------------ */
/* EIR/ADV parser (mirrors flyfish 0x153b4)                            */
#define EIR_UUID16_INCOMPLETE 0x02
#define EIR_UUID16_COMPLETE   0x03
#define EIR_UUID16_SERVICE    0x16
#define UUID16_LE_AUDIO       0x184E
#define UUID16_PACS           0x1850
#define UUID16_ASCS           0x184E
#define MAX_EIR_UUIDS 8

struct eir_ctx {
    uint16_t uuids[MAX_EIR_UUIDS]; /* collected service uuids */
    uint32_t nuuids;
    uint8_t  has_le_audio;         /* contains 0x184E */
    uint8_t  has_csis;             /* contains 0x1846 */
    uint8_t  truncated;
    uint8_t  has_rsi;              /* AD type 0x2E present */
    uint8_t  rsi[6];               /* Resolvable Set Identifier: 3B hash + 3B prand */
};

/* data = {const uint8_t* begin; const uint8_t* end}  (std::string/vector span) */
struct eir_span { const uint8_t *begin, *end; };

static void eir_parse(const uint8_t *p, size_t len, struct eir_ctx *ctx) {
    memset(ctx, 0, sizeof(*ctx));
    size_t i = 0;
    while (i < len) {
        uint8_t l = p[i];
        if (l == 0 || i + 1 + l > len) { ctx->truncated = 1; break; }
        uint8_t t = p[i + 1];
        const uint8_t *v = p + i + 2;
        size_t vl = l - 1;
        if ((t == EIR_UUID16_INCOMPLETE || t == EIR_UUID16_COMPLETE || t == EIR_UUID16_SERVICE)) {
            for (size_t k = 0; k + 2 <= vl; k += 2) {
                uint16_t u = (uint16_t)(v[k] | (v[k + 1] << 8));
                if (u == UUID16_LE_AUDIO) ctx->has_le_audio = 1;
                if (u == 0x1846) ctx->has_csis = 1;
                if (ctx->nuuids < MAX_EIR_UUIDS) {
                    int dup = 0;
                    for (uint32_t j = 0; j < ctx->nuuids; j++)
                        if (ctx->uuids[j] == u) { dup = 1; break; }
                    if (!dup) ctx->uuids[ctx->nuuids++] = u;
                }
            }
        }
        else if (t == 0x2E && vl >= 6) {          /* Resolvable Set Identifier */
            ctx->has_rsi = 1;
            memcpy(ctx->rsi, v, 6);
        }
        i += 1 + l;
    }
}

/* ------------------------------------------------------------------ */
/* tiny arm64 inline hooker                                             */
/* patch: LDR X16, #8 ; BR X16 ; .quad detour   (16 bytes)             */
/* trampoline: original 4 insns + same 16-byte jump back to target+16  */

struct hook {
    uintptr_t target;    /* absolute runtime address */
    void     *detour;
    void     *orig;      /* trampoline */
    uint32_t  saved[4];
};

static int insn_reloc_ok(uint32_t w) {
    /* reject PC-relative insns we don't relocate: ADR/ADRP/B/BL/CBZ/CBNZ/TBZ/TBNZ/LDR(lit)/B.cond */
    if ((w & 0x9F000000) == 0x90000000) return 0; /* ADRP */
    if ((w & 0x9F000000) == 0x10000000) return 0; /* ADR  */
    if ((w & 0x7C000000) == 0x14000000) return 0; /* B/BL */
    if ((w & 0x7E000000) == 0x34000000) return 0; /* CBZ/CBNZ */
    if ((w & 0x7E000000) == 0x36000000) return 0; /* TBZ/TBNZ */
    if ((w & 0xFF000000) == 0x54000000) return 0; /* B.cond */
    if ((w & 0x3B000000) == 0x18000000) return 0; /* LDR literal */
    return 1;
}

static int hook_install(struct hook *h) {
    uint32_t *tgt = (uint32_t *)h->target;
    for (int i = 0; i < 4; i++)
        if (!insn_reloc_ok(tgt[i])) { LOGE("hook %lx: insn %d not relocatable: %08x", h->target, i, tgt[i]); return -1; }

    /* build trampoline in RWX memory */
    size_t pagesz = (size_t)sysconf(_SC_PAGESIZE);
    void *tramp = mmap(NULL, pagesz, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tramp == MAP_FAILED) return -1;
    uint32_t *t = (uint32_t *)tramp;
    memcpy(t, tgt, 16);
    t[4] = 0x58000050;              /* LDR X16, #8   */
    t[5] = 0xD61F0200;              /* BR  X16       */
    *(uintptr_t *)(t + 6) = h->target + 16;
    __builtin___clear_cache((char *)tramp, (char *)tramp + 32);

    h->orig = tramp;
    memcpy(h->saved, tgt, 16);

    /* patch target */
    uintptr_t page = h->target & ~(uintptr_t)(pagesz - 1);
    if (mprotect((void *)page, pagesz * 2, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        LOGE("hook %lx: mprotect failed", h->target); return -1;
    }
    uint32_t patch[4];
    patch[0] = 0x58000050;          /* LDR X16, #8   */
    patch[1] = 0xD61F0200;          /* BR  X16       */
    *(uintptr_t *)(patch + 2) = (uintptr_t)h->detour;
    memcpy(tgt, patch, 16);
    __builtin___clear_cache((char *)tgt, (char *)tgt + 16);
    LOGI("hooked %lx -> detour %p (tramp %p)", h->target, h->detour, tramp);
    return 0;
}

/* ------------------------------------------------------------------ */
/* target function types + originals                                   */

/* A: EIR report fn.
 * signature (from caller analysis):
 *   fn(w0, w1, bdaddr* x2, w3, w4, w5, w6, w7,
 *      stack: uint16_t arg8, uint8_t arg9, eir_span arg10)
 * We declare 8 reg args + 3 stack args. */
typedef int (*fn_A_t)(uint32_t, uint32_t, const void *, uint32_t, uint32_t,
                      uint32_t, uint32_t, uint32_t,
                      uint16_t, const struct eir_span *);
static fn_A_t orig_A;

/* C: discoverable report gate: fn(void*, eir_span) -> bool */
typedef int (*fn_C_t)(void *, const struct eir_span *, uint64_t, uint64_t,
                      uint64_t, uint64_t, uint64_t, uint64_t);
static fn_C_t orig_C;

/* D: BTA lea whitelist: fn(void *ctx, void *out_flag_or_name, void *out2) — flag out at 3rd arg (sub x5, x29,#-0x30 style); flyfish detour used (x0, x1) with x1 = out flag. We keep generic 3-arg and clear *x1 if cached. */
typedef int (*fn_D_t)(const void *, void *, void *, uint64_t,
                      uint64_t, uint64_t, uint64_t, uint64_t);
static fn_D_t orig_D;

/* E: GATT UUID helper —— 真实签名有两个参数：
 *    bool oplus_handle_filter_uuid(RawAddress const &addr, bluetooth::Uuid const &uuid)
 *    ★ 只转发第一个参数会导致 x1 为垃圾值 → 解引用空指针 SIGSEGV（v0.7 实测崩溃点）。
 *    一律转发 8 个通用参数，避免同类问题。 */
typedef int (*fn_E_t)(const void *, const void *, uint64_t, uint64_t,
                      uint64_t, uint64_t, uint64_t, uint64_t);
static fn_E_t orig_E;

/* F: OPPO 白名单查询 */
typedef int (*fn_F_t)(const char *, const void *, uint64_t, uint64_t, uint64_t,
                      uint64_t, uint64_t, uint64_t);
static fn_F_t orig_F;
static int g_seen_F;

/* B: ADV filter: fn(x0, x1, w2) -> bool (w2==0 path forced when cached) */
typedef int (*fn_B_t)(const void *, const void *, uint32_t, uint64_t,
                      uint64_t, uint64_t, uint64_t, uint64_t);
static fn_B_t orig_B;

/* ------------------------------------------------------------------ */
/* detours                                                              */

/* A: before calling orig, parse the EIR span and register/refresh the cache.
 * The EIR span is the 10th argument (stack). We simply register the address
 * when the advertised data contains 0x184E. Merging LE uuids into the classic
 * EIR (flyfish 0x1578c) is skipped for v1: gate C/D/E already force the
 * entry to appear; merge would only prettify the classic entry's uuid list. */
static int g_detour_seen;
static int g_seen_B, g_seen_C, g_seen_D, g_seen_E;
static int g_seen_C_lea;

static int detour_A(uint32_t a0, uint32_t a1, const void *a2, uint32_t a3,
                    uint32_t a4, uint32_t a5, uint32_t a6, uint32_t a7,
                    uint16_t s0, const struct eir_span *s1) {
    if (!g_detour_seen) { g_detour_seen = 1; mark("detour A fired (hooks live)"); LOGI("detour A fired"); }
    if (a2 && s1 && s1->begin && s1->end > s1->begin) {
        struct eir_ctx ctx;
        eir_parse(s1->begin, (size_t)(s1->end - s1->begin), &ctx);
        if (ctx.has_le_audio) {
            uint64_t ad48 = read_addr48(a2);
            cache_put(ad48);
            if (na_addr_new(0, ad48)) {
                char ad[18];
                fmt_addr(ad48, ad, sizeof(ad));
                ntrace("S4.ADV", "addr=%s 广播含 0x184E(LE Audio) -> 加入放行缓存 (EIR uuid 数=%u CSIS=%d)",
                       ad, ctx.nuuids, ctx.has_csis);
            }
            if (ctx.has_rsi && na_addr_new(5, ad48)) {
                char ad[18];
                fmt_addr(ad48, ad, sizeof(ad));
                ntrace("S4.RSI", "addr=%s RSI=%02X%02X%02X %02X%02X%02X (hash/prand) CSIS=%d",
                       ad, ctx.rsi[0], ctx.rsi[1], ctx.rsi[2],
                       ctx.rsi[3], ctx.rsi[4], ctx.rsi[5], ctx.has_csis);
            }
        }
    }
    return orig_A(a0, a1, a2, a3, a4, a5, a6, a7, s0, s1);
}

/* 记录 ColorOS 查询过哪些白名单（最多 8 个），便于确认 0xfd1f98 是否被走到 */
static const char *g_wl_seen[8];
static int g_wl_n;

static unsigned wl_hash(const char *s) {
    unsigned h = 2166136261u;
    while (*s) { h ^= (unsigned char)*s++; h *= 16777619u; }
    return h;
}

/* G: GD 层白名单 */
typedef int (*fn_G_t)(const void *, uint64_t, uint64_t, uint64_t, uint64_t, uint64_t, uint64_t, uint64_t);
static fn_G_t orig_G;
static int g_seen_G;

static int detour_G(const void *a0, uint64_t a1, uint64_t a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (!g_seen_G) {
        g_seen_G = 1;
        LOGI("detour G: force isLEAudioDeviceInWhiteList -> true");
        markf("detour G fired (gd whitelist -> true)");
    }
    return 1;
}

static int detour_F(const char *name, const void *dev, uint64_t a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (name) {
        if (strcmp(name, "OplusAutoPairingWhiteList") == 0 ||
            strcmp(name, "OplusLeAudioWhiteList") == 0) {
            if (!g_seen_F) {
                g_seen_F = 1;
                LOGI("detour F: force whitelist true -> %s", name);
                markf("detour F fired (%s -> true)", name);
            }
            return 1;
        }
        /* 只记录名字，避免高频刷盘 */
        if (g_wl_n < 8) {
            unsigned h = wl_hash(name);
            int dup = 0;
            for (int i = 0; i < g_wl_n; i++)
                if (wl_hash(g_wl_seen[i]) == h) { dup = 1; break; }
            if (!dup) {
                static char g_wl_buf[8][64];
                int slot = g_wl_n;
                int n = 0;
                const char *p = name;
                while (*p && n < 63) g_wl_buf[slot][n++] = *p++;
                g_wl_buf[slot][n] = 0;
                markf("whitelist queried: %s", g_wl_buf[slot]);
                g_wl_seen[slot] = g_wl_buf[slot];
                g_wl_n = slot + 1;
            }
        }
    }
    return orig_F(name, dev, a2, a3, a4, a5, a6, a7);
}

static int detour_B(const void *a0, const void *a1, uint32_t a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (!g_seen_B) { g_seen_B = 1; mark("detour B fired (ADV filter)"); }
    int ret = orig_B(a0, a1, a2, a3, a4, a5, a6, a7);
    if (!ret && a2 == 0 && a0) {
        uint64_t ad48 = read_addr48(a0);
        if (cache_has(ad48)) {
            ret = 1;
            if (na_addr_new(1, ad48)) {
                char ad[18];
                fmt_addr(ad48, ad, sizeof(ad));
                ntrace("S4.ADV", "ADV 过滤闸门：强制放行 addr=%s（缓存命中）", ad);
            }
        }
    }
    return ret;
}

static int detour_C(void *a0, const struct eir_span *a1, uint64_t a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (!g_seen_C) { g_seen_C = 1; mark("detour C fired (discoverable gate)"); }
    if (a1 && a1->begin && a1->end > a1->begin) {
        struct eir_ctx ctx;
        eir_parse(a1->begin, (size_t)(a1->end - a1->begin), &ctx);
        if (ctx.has_le_audio) {
            if (!g_seen_C_lea) {
                g_seen_C_lea = 1;
                ntrace("S4.ADV", "可发现性闸门：EIR 含 0x184E -> 强制 true（首次）");
            }
            return 1;   /* GAP Flags do not suppress LE pairing entries */
        }
    }
    return orig_C(a0, a1, a2, a3, a4, a5, a6, a7);
}

static int detour_D(const void *a0, void *a1, void *a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (!g_seen_D) { g_seen_D = 1; mark("detour D fired (lea whitelist)"); }
    int ret = orig_D(a0, a1, a2, a3, a4, a5, a6, a7);
    if (a0 && a1) {
        uint64_t ad48 = read_addr48(a0);
        if (cache_has(ad48)) {
            *(uint8_t *)a1 = 0;   /* clear suppress flag */
            if (na_addr_new(3, ad48)) {
                char ad[18];
                fmt_addr(ad48, ad, sizeof(ad));
                ntrace("S4.ADV", "OPPO lea 白名单：清除 suppress 标志 addr=%s", ad);
            }
        }
    }
    return ret;
}

static int detour_E(const void *a0, const void *a1, uint64_t a2, uint64_t a3,
                    uint64_t a4, uint64_t a5, uint64_t a6, uint64_t a7) {
    if (!g_seen_E) { g_seen_E = 1; mark("detour E fired (uuid helper)"); }
    int ret = orig_E(a0, a1, a2, a3, a4, a5, a6, a7);
    if (a0) {
        uint64_t ad48 = read_addr48(a0);
        if (cache_has(ad48)) {
            ret = 1;
            if (na_addr_new(4, ad48)) {
                char ad[18];
                fmt_addr(ad48, ad, sizeof(ad));
                ntrace("S4.ADV", "GATT uuid 辅助闸门：强制 true addr=%s", ad);
            }
        }
    }
    return ret;
}

/* ------------------------------------------------------------------ */
/* zygisk glue                                                          */

/* target offsets in libbluetooth_jni.so (vaddr == file offset), PJZ110 ColorOS17 */
#define OFF_A 0xaeae04UL
#define OFF_B 0xdf6f6cUL
#define OFF_C 0x701008UL
#define OFF_D 0x653988UL
#define OFF_E 0x6372c0UL
/* F: OPPO 白名单查询 —— bool f(const char *whitelist_name, const void *device)
 *    0xfd1f98 是 ColorOS 所有白名单的统一入口（OplusAutoPairingWhiteList / OplusLeAudioWhiteList / …）。
 *    对 LE Audio 相关的两个名单强制返回 true ⇒ 让 ColorOS 走它自己的
 *    "自动配对集合成员" 路径（0x636a04 → 0x55931c），副耳才有可能被自动绑定。 */
#define OFF_F 0xfd1f98UL
/* G: GD 层 LE Audio 白名单判定 —— bool isLEAudioDeviceInWhiteList(const RawAddress&)
 *    0x77a6fc（oplus_le_impl.h:1090/1100 那两行日志就在它里面）
 *    返回 false 时协议栈不认为这是"可信的 LEA 设备"，CSIS 读 SIRK 会被跳过
 *    → 结不到真 SIRK → 两只耳被拆成两个组。这里强制 true。 */
#define OFF_G 0x77a6fcUL

static int g_onLoad_done;

static struct hook g_hooks[7];
static _Atomic int g_installed;

/* expected first word at every target: paciasp */
static int prologue_ok(uintptr_t addr) {
    return *(volatile uint32_t *)addr == 0xd503233fU;
}

static uintptr_t g_lib_base;

static int install_hooks(void) {
    struct { uintptr_t off; void *detour; const char *name; } defs[7] = {
        { OFF_A, (void *)detour_A, "EIR-report"  },
        { OFF_B, (void *)detour_B, "ADV-filter"  },
        { OFF_C, (void *)detour_C, "disc-gate"   },
        { OFF_D, (void *)detour_D, "lea-whitelist" },
        { OFF_E, (void *)detour_E, "uuid-helper" },
        { OFF_F, (void *)detour_F, "oplus-whitelist" },
        { OFF_G, (void *)detour_G, "gd-whitelist" },
    };
    int ok = 0, fail = 0;
    for (int i = 0; i < 7; i++) {
        uintptr_t t = g_lib_base + defs[i].off;
        if (!prologue_ok(t)) {
            LOGE("%s: bad prologue at %lx (ROM changed?)", defs[i].name, t);
            ntrace("NATIVE", "hook 失败 %s @0x%lx 序言不匹配（ROM 变了？需要重新定位偏移）", defs[i].name, (unsigned long)t);
            fail++;
            continue;
        }
        g_hooks[i].target = t;
        g_hooks[i].detour = defs[i].detour;
        if (hook_install(&g_hooks[i]) == 0) {
            switch (i) {
                case 0: orig_A = (fn_A_t)g_hooks[i].orig; break;
                case 1: orig_B = (fn_B_t)g_hooks[i].orig; break;
                case 2: orig_C = (fn_C_t)g_hooks[i].orig; break;
                case 3: orig_D = (fn_D_t)g_hooks[i].orig; break;
                case 4: orig_E = (fn_E_t)g_hooks[i].orig; break;
                case 5: orig_F = (fn_F_t)g_hooks[i].orig; break;
                case 6: orig_G = (fn_G_t)g_hooks[i].orig; break;
            }
            ok++;
        } else fail++;
    }
    LOGI("install: %d ok, %d failed", ok, fail);
    markf("install: %d ok, %d failed", ok, fail);
    ntrace("NATIVE", "install: %d ok / %d failed  base=0x%lx", ok, fail, (unsigned long)g_lib_base);
    return ok > 0 ? 0 : -1;
}

static int is_bluetooth_process(void) {
    char buf[128] = {0};
    int fd = open("/proc/self/cmdline", O_RDONLY);
    if (fd < 0) return 0;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    return strcmp(buf, "com.android.bluetooth") == 0;
}

static int g_worker_started;
static void start_worker_once(void);

static int phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    const char *n = info->dlpi_name ? info->dlpi_name : "";
    if (strstr(n, "libbluetooth_jni.so") || strstr(n, "bt-jni.so")) {
        *(uintptr_t *)data = (uintptr_t)info->dlpi_addr;
        return 1;
    }
    return 0;
}

static void *worker(void *arg) {
    for (int i = 0; i < 300; i++) {   /* 300 x 200ms = 60s */
        uintptr_t base = 0;
        dl_iterate_phdr(phdr_cb, &base);
        if (base) {
            g_lib_base = base;
            LOGI("bt-jni found at %lx", base);
            mark("bt-jni found");
            ntrace("NATIVE", "libbluetooth_jni.so 已加载 base=0x%lx", (unsigned long)base);
            if (install_hooks() == 0) {
                LOGI("source-backed ASCS discovery restored; GAP Flags do not suppress LE pairing entries");
                mark("hooks installed");
            } else {
                mark("hooks FAILED");
            }
            atomic_store(&g_installed, 1);
            return NULL;
        }
        usleep(200000);
    }
    LOGE("bt-jni was not loaded before timeout; native filter disabled");
    return NULL;
}

static void start_worker_once(void) {
    if (g_worker_started) return;
    g_worker_started = 1;
    mark("worker started");
    pthread_t th;
    if (pthread_create(&th, NULL, worker, NULL) == 0)
        pthread_detach(th);
    else
        LOGE("could not start native worker");
}

/* ---- zygisk API v2/v4 (recovered from flyfish entry disassembly) ----
 * entry(api, env):
 *   api is a struct; fn at [api+0x8] = registerModule(abi*) -> bool
 *   abi layout (48 bytes):
 *     +0x00: api_version (2)
 *     +0x08: this/module-instance ptr (opaque, passed back to callbacks)
 *     +0x10: onLoad(api, env)
 *     +0x18: preAppSpecialize(api, args)
 *     +0x20: postAppSpecialize(api, args)
 *     +0x28: preServerSpecialize(api, args)
 *     +0x30: postServerSpecialize(api, args)
 * preAppSpecialize receives args struct; [args+0x30] = jintArray (via JNI we
 * read process name). We take the simpler route: read /proc/self/cmdline.
 */

struct zygisk_api_v2 { void *f[2]; }; /* f[0]=?, f[1]=registerModule */

typedef int (*zygisk_register_fn)(void *api, void *abi);

static int g_is_bt_process;

static void mod_onLoad(void *api, void *env) {
    /* 只有我们自己在 entry 里调用它；loader 不会调（ABI 无 onLoad 槽位）。 */
    LOGI("onLoad called api=%p env=%p pid=%d bt=%d", api, env, (int)getpid(), is_bluetooth_process());
    /* 此时仍在特化之前：cmdline 还是 zygote，且 SELinux 域未切换 ⇒ 不做判定、不落盘。 */
}

/* ★★ ABI 更正（据 Flyfish vtable 反汇编 + 本机实测）：
 *   abi 结构体里【没有 onLoad 槽位】，loader 只回调下面 4 个：
 *     0x10 preAppSpecialize    0x18 postAppSpecialize
 *     0x20 preServerSpecialize 0x28 postServerSpecialize
 *   （onLoad 由模块自己的 entry 通过 vtable[0] 调用，见 zygisk.hpp。）
 *
 * 特化完成后（SELinux 域已是 bluetooth、/proc/self/cmdline 也已正确）才做判定与落盘。
 */
static void mod_preApp(void *impl, void *args) {
    (void)impl; (void)args;
    LOGI("preAppSpecialize pid=%d", (int)getpid());
}

#define AID_BLUETOOTH 1002

static void mod_postApp(void *impl, void *args) {
    (void)impl; (void)args;
    /* ★ 此时 setuid/setgid/setcon 已完成，但 Java 层的 setArgV0 还没执行
     *   ⇒ /proc/self/cmdline 仍是 "zygote64"，只能用 uid 判定。
     *   uid=1002 (bluetooth) 且 SELinux 域已是 bluetooth ⇒ 可落盘。 */
    unsigned uid = (unsigned)getuid();
    LOGI("postAppSpecialize pid=%d uid=%u cmdline-bt=%d", (int)getpid(), uid, is_bluetooth_process());
    if (uid != AID_BLUETOOTH) return;
    mark("post-app: uid=1002 (bluetooth)");
    start_worker_once();
}

static void mod_preServer(void *impl, void *args) {
    (void)impl; (void)args;
    LOGI("preServerSpecialize pid=%d", (int)getpid());
}

static void mod_postServer(void *impl, void *args) {
    (void)impl; (void)args;
    LOGI("postServerSpecialize pid=%d", (int)getpid());
}

static void mod_nop(void) {}

static int g_abi_self_marker;

static struct {
    uint64_t api_version;   /* 0x00 */
    void    *self;          /* 0x08 */
    void    *preApp;        /* 0x10 */
    void    *postApp;       /* 0x18 */
    void    *preServer;     /* 0x20 */
    void    *postServer;    /* 0x28 */
} g_abi = {
    .api_version = 2,
    .self = (void *)&g_abi_self_marker,   /* 非 NULL，避免 loader 以 impl!=NULL 作守卫 */
    .preApp = (void *)mod_preApp,
    .postApp = (void *)mod_postApp,
    .preServer = (void *)mod_preServer,
    .postServer = (void *)mod_postServer,
};

__attribute__((visibility("default")))
void zygisk_module_entry(void *api, void *env) {
    LOGI("entry called api=%p env=%p", api, env);
    mark("entry");
    zygisk_register_fn reg = ((void **)api)[1]; /* registerModule at api+0x8 */
    if (!reg) { LOGE("no registerModule"); return; }
    if (!reg(api, &g_abi)) { LOGE("registerModule failed"); return; }
    /* ★ 官方 zygisk.hpp 的 entry 在 registerModule 成功后由模块自行调用 onLoad。
     *   我们直接调；用 guard 防止 loader 也回调 abi->onLoad 时重复执行。 */
    if (!g_onLoad_done) { g_onLoad_done = 1; mod_onLoad(api, env); }
}
