#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <android/log.h>
#include <sys/system_properties.h>

#include "alt_audio_proto.h"
#include "alt_audio_fsm.h"
#include "alt_audio_ring.h"

#define LOG_TAG "StingerAltAudio"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define DISABLE_FLAG_PATH "/data/local/tmp/stinger_alt_audio_disable"
#define STATUS_FILE_PATH  "/data/local/tmp/stinger_alt_audio.status"

#define CARPLAY_AUDIO_TYPE_MEDIA  0
#define CARPLAY_AUDIO_TYPE_ALT    3

#define ALT_TX_TICK_NS                10000000LL /* Exact 10.000 ms CLOCK_MONOTONIC tick */
#define ALT_LIVE_WARMUP_FRAMES        6u         /* 60 ms total unmute silence: 20 ms prime + 40 ms paced @ 10 ms */
#define ALT_LIVE_PRIME_FRAMES         2u         /* Never burst >20 ms synchronously into Kia's 32 ms AltAudio buffer */
#define ALT_LIVE_HOLDOFF_MS           600u       /* 600 ms silence holdoff keeps consecutive alerts on open channel */
#define ALT_REOPEN_COOLDOWN_MS        180ull     /* Min wait after stop_ext(h,1) before next start_ext(...,1) */

/* Verified Thumb-2 ARMv7 AAPCS signatures for libSdBridge.so exports */
typedef int   (*fn_server_init_t)(void *ctx);
typedef void  (*fn_server_stop_t)(void *ctx);
typedef void *(*fn_audio_start_t)(int audio_type, void *ctx_or_cb, int latency_ms,
                                  int sample_rate, int bits_per_ch, int channels);
typedef void *(*fn_audio_start_ext_t)(int audio_type, void *ctx_or_cb, int latency_ms,
                                      int sample_rate, int bits_per_ch, int channels, int ext_flag);
typedef void  (*fn_audio_stop_t)(void *handle);
typedef void  (*fn_audio_stop_ext_t)(void *handle, int flag);
typedef int   (*fn_audio_push_frame_t)(void *handle, const void *pcm_data, int byte_len);
typedef int   (*fn_alt_duck_t)(double duration_ms);
typedef int   (*fn_alt_unduck_t)(double duration_ms);

/* Lock hierarchy: g_ctrl_mu and g_ring_mu are NEVER held simultaneously! */
static pthread_mutex_t g_ctrl_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_ring_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_ring_cv;
static int             g_ring_cv_init = 0;

static pid_t           g_worker_pid = 0;

static fn_server_init_t      real_server_init      = NULL;
static fn_server_stop_t      real_server_stop      = NULL;
static fn_audio_start_t      real_audio_start      = NULL;
static fn_audio_start_ext_t  real_audio_start_ext  = NULL;
static fn_audio_stop_t       real_audio_stop       = NULL;
static fn_audio_stop_ext_t   real_audio_stop_ext   = NULL;
static fn_audio_push_frame_t real_audio_push_frame = NULL;
static fn_alt_duck_t         real_alt_duck         = NULL;
static fn_alt_unduck_t       real_alt_unduck       = NULL;

/* Cached live parameters observed from sdCarplaySvc's own Media start call */
static volatile int   g_session_connected = 0;
static int            g_have_media_params = 0;
static void          *g_cached_ctx_cb     = NULL;
static int            g_cached_latency_ms = 0;
static int            g_cached_rate       = 48000;
static int            g_cached_bits       = 16;
static int            g_cached_channels   = 2;
static int            g_ext_flag          = 1;

static alt_fsm_t      g_fsm;
static uint64_t       g_dryrun_last_log_ms  = 0;
static uint64_t       g_last_close_ms       = 0;
static uint64_t       g_last_push_err_log_ms = 0;
static uint64_t       g_stat_cooldown_waits = 0;

/* Single-owner streamType=101 (CARPLAY_AUDIO_TYPE_ALT) arbitration state (guarded by g_ctrl_mu) */
static uint64_t       g_dummy_native_alt_buf[32];
#define NATIVE_ALT_DUMMY_HANDLE ((void *)g_dummy_native_alt_buf)
static void          *g_native_alt_real_handle = NULL;
static uint64_t       g_stat_native_alt_suppressed = 0;
static uint64_t       g_stat_shim_alt_deferred = 0;

/* Decoupled jitter ring buffer (guarded strictly by g_ring_mu) */
static alt_pcm_ring_t g_ring;
static int            g_ring_flush_req   = 0;
static int            g_ring_active_hint = 0;
static uint64_t       g_stat_gap_fills   = 0;
static uint64_t       g_stat_ring_drops  = 0;

static int64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static uint64_t mono_ms(void) {
    return (uint64_t)(mono_ns() / 1000000LL);
}

static void sleep_until_ns(int64_t target_ns) {
    struct timespec ts;
    ts.tv_sec  = (time_t)(target_ns / 1000000000LL);
    ts.tv_nsec = (long)(target_ns % 1000000000LL);
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL) == EINTR) {
    }
}

static int read_prop_int(const char *key, int def_val) {
    char buf[PROP_VALUE_MAX];
    memset(buf, 0, sizeof(buf));
    int len = __system_property_get(key, buf);
    if (len <= 0) return def_val;
    char *end = NULL;
    long v = strtol(buf, &end, 10);
    if (end == buf) return def_val;
    return (int)v;
}

static int is_kill_switch_set(void) {
    return access(DISABLE_FLAG_PATH, F_OK) == 0;
}

static void resolve_symbols_locked(void) {
    if (!real_server_init)      real_server_init      = (fn_server_init_t)dlsym(RTLD_NEXT, "carplay_reverse_server_init");
    if (!real_server_stop)      real_server_stop      = (fn_server_stop_t)dlsym(RTLD_NEXT, "carplay_reverse_server_stop");
    if (!real_audio_start)      real_audio_start      = (fn_audio_start_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_start");
    if (!real_audio_start_ext)  real_audio_start_ext  = (fn_audio_start_ext_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_start_ext");
    if (!real_audio_stop)       real_audio_stop       = (fn_audio_stop_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_stop");
    if (!real_audio_stop_ext)   real_audio_stop_ext   = (fn_audio_stop_ext_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_stop_ext");
    if (!__atomic_load_n(&real_audio_push_frame, __ATOMIC_ACQUIRE)) {
        fn_audio_push_frame_t fn = (fn_audio_push_frame_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_push_frame");
        __atomic_store_n(&real_audio_push_frame, fn, __ATOMIC_RELEASE);
    }
    if (!real_alt_duck)         real_alt_duck         = (fn_alt_duck_t)dlsym(RTLD_NEXT, "carplay_reverse_alt_audio_duck");
    if (!real_alt_unduck)       real_alt_unduck       = (fn_alt_unduck_t)dlsym(RTLD_NEXT, "carplay_reverse_alt_audio_unduck");
}

static void write_status_locked(void) {
    FILE *fp = fopen(STATUS_FILE_PATH, "w");
    if (!fp) return;
    fprintf(fp,
            "worker_pid=%d\n"
            "mode=%d\n"
            "duck=%d\n"
            "session_connected=%d\n"
            "have_media_params=%d\n"
            "cached_ctx=%p\n"
            "cached_latency=%d\n"
            "cached_rate=%d\n"
            "cached_bits=%d\n"
            "cached_channels=%d\n"
            "state=%s\n"
            "is_ducked=%d\n"
            "opens=%llu\n"
            "closes=%llu\n"
            "frames_pushed=%llu\n"
            "dryrun_frames=%llu\n"
            "gap_fills=%llu\n"
            "ring_drops=%llu\n"
            "start_failures=%llu\n"
            "push_errors=%llu\n"
            "last_push_rc=%d\n"
            "error_resets=%llu\n"
            "cooldown_waits=%llu\n"
            "ducks=%llu\n"
            "unducks=%llu\n"
            "native_alt_active=%d\n"
            "native_alt_suppressed=%llu\n"
            "shim_alt_deferred=%llu\n",
            (int)g_worker_pid,
            g_fsm.cfg.mode,
            g_fsm.cfg.duck_enabled,
            g_session_connected,
            g_have_media_params,
            g_cached_ctx_cb,
            g_cached_latency_ms,
            g_cached_rate,
            g_cached_bits,
            g_cached_channels,
            (g_fsm.state == ALT_STATE_ACTIVE) ? "ACTIVE" : "IDLE",
            g_fsm.is_ducked,
            (unsigned long long)g_fsm.total_opens,
            (unsigned long long)g_fsm.total_closes,
            (unsigned long long)g_fsm.total_frames_pushed,
            (unsigned long long)g_fsm.total_dryrun_frames,
            (unsigned long long)g_stat_gap_fills,
            (unsigned long long)g_stat_ring_drops,
            (unsigned long long)g_fsm.total_start_failures,
            (unsigned long long)g_fsm.total_push_errors,
            g_fsm.last_push_rc,
            (unsigned long long)g_fsm.total_error_resets,
            (unsigned long long)g_stat_cooldown_waits,
            (unsigned long long)g_fsm.total_ducks,
            (unsigned long long)g_fsm.total_unducks,
            (g_native_alt_real_handle != NULL) ? 1 : 0,
            (unsigned long long)g_stat_native_alt_suppressed,
            (unsigned long long)g_stat_shim_alt_deferred);
    fclose(fp);
    chmod(STATUS_FILE_PATH, 0644);
}

static void refresh_runtime_cfg_locked(void) {
    alt_fsm_cfg_t cfg = g_fsm.cfg;
    if (is_kill_switch_set()) {
        cfg.mode = ALT_MODE_DISABLED;
    } else {
        int m = read_prop_int("persist.stinger.alt_audio", ALT_MODE_DRYRUN);
        if (m < ALT_MODE_DISABLED) m = ALT_MODE_DISABLED;
        if (m > ALT_MODE_LIVE) m = ALT_MODE_LIVE;
        cfg.mode = m;
    }
    cfg.duck_enabled   = read_prop_int("persist.stinger.alt_duck", 0) ? 1 : 0;
    cfg.holdoff_ms     = (uint32_t)read_prop_int("persist.stinger.alt_holdoff_ms", (int)ALT_LIVE_HOLDOFF_MS);
    cfg.peak_threshold = (uint32_t)read_prop_int("persist.stinger.alt_peak_th", (int)ALT_DEFAULT_PEAK_TH);
    cfg.warmup_frames  = (uint32_t)read_prop_int("persist.stinger.alt_warmup_frames", (int)ALT_LIVE_WARMUP_FRAMES);
    g_ext_flag         = read_prop_int("persist.stinger.alt_ext_flag", 1) ? 1 : 0;

    /* Consider CarPlay ready once either server_init or a Media start has been observed */
    int rplay_conn = read_prop_int("sys.suding.rplay.connected", 0);
    cfg.session_ready = (g_session_connected || rplay_conn == 1 || g_have_media_params) ? 1 : 0;

    alt_fsm_update_cfg(&g_fsm, &cfg);
}

/* ---------------- FSM callbacks (called under g_ctrl_mu) ---------------- */

static void *cb_start_alt(void *user_ctx, uint32_t sample_rate, uint16_t channels) {
    (void)user_ctx;
    resolve_symbols_locked();

    if (!alt_can_open_shim_alt(g_native_alt_real_handle != NULL)) {
        g_stat_shim_alt_deferred++;
        ALOGW("Refusing StingerAltAudio open: native CarPlay AltAudio handle=%p is currently active",
              g_native_alt_real_handle);
        return NULL;
    }

    void *ctx_cb = g_have_media_params ? g_cached_ctx_cb : NULL;
    int latency  = g_have_media_params ? g_cached_latency_ms : 32;
    int rate_ovr = read_prop_int("persist.stinger.alt_rate", 0);
    int rate     = (rate_ovr > 0) ? rate_ovr : ((sample_rate > 0u) ? (int)sample_rate : g_cached_rate);
    int bits     = g_cached_bits;
    int ch       = (channels > 0u) ? (int)channels : g_cached_channels;

    void *h = NULL;
    if (g_ext_flag && real_audio_start_ext) {
        ALOGI("Opening CarPlay AltAudio (type=3 streamType=101 ext=1 ctx=%p lat=%d rate=%d bits=%d ch=%d)",
              ctx_cb, latency, rate, bits, ch);
        h = real_audio_start_ext(CARPLAY_AUDIO_TYPE_ALT, ctx_cb, latency, rate, bits, ch, 1);
    } else if (real_audio_start) {
        ALOGI("Opening CarPlay AltAudio (type=3 streamType=101 plain ctx=%p lat=%d rate=%d bits=%d ch=%d)",
              ctx_cb, latency, rate, bits, ch);
        h = real_audio_start(CARPLAY_AUDIO_TYPE_ALT, ctx_cb, latency, rate, bits, ch);
    } else {
        ALOGE("Cannot open AltAudio: real carplay_reverse_audio_start(_ext) unresolved!");
        return NULL;
    }

    if (!h) {
        ALOGE("AltAudio start returned NULL handle!");
    } else {
        ALOGI("CarPlay AltAudio OPEN handle=%p", h);
    }
    return h;
}

static void cb_stop_alt(void *user_ctx, void *alt_handle) {
    (void)user_ctx;
    if (!alt_handle) return;
    resolve_symbols_locked();
    ALOGI("Closing CarPlay AltAudio handle=%p (ext=%d)", alt_handle, g_ext_flag);
    if (g_ext_flag && real_audio_stop_ext) {
        real_audio_stop_ext(alt_handle, 1);
    } else if (real_audio_stop) {
        real_audio_stop(alt_handle);
    }
    g_last_close_ms = mono_ms();
}

/* libSdBridge.so carplay_reverse_audio_push_frame allocates a 1480-byte local stack
 * buffer for audio_convert_noff; chunking to <=960 B (240 stereo 16-bit frames)
 * keeps ample headroom even under 44.1->48 kHz conversion. */
#define ALT_MAX_PUSH_BYTES 960u

static int cb_push_frame(void *user_ctx, void *alt_handle, const uint8_t *pcm, uint32_t bytes) {
    (void)user_ctx;
    if (!alt_handle || !pcm || bytes == 0u) return -1;
    if (!real_audio_push_frame) return -1;
    uint32_t off = 0u;
    while (off < bytes) {
        uint32_t chunk = bytes - off;
        if (chunk > ALT_MAX_PUSH_BYTES) chunk = ALT_MAX_PUSH_BYTES;
        chunk &= ~3u; /* preserve 4-byte stereo 16-bit frame alignment */
        if (chunk == 0u) break;
        int rc = real_audio_push_frame(alt_handle, pcm + off, (int)chunk);
        if (rc < 0) {
            uint64_t now = mono_ms();
            if (now - g_last_push_err_log_ms >= 1000ull) {
                g_last_push_err_log_ms = now;
                ALOGW("carplay_reverse_audio_push_frame failed rc=%d (off=%u/%u handle=%p)",
                      rc, off, bytes, alt_handle);
            }
            return rc;
        }
        off += chunk;
    }
    return 0;
}

static void cb_duck(void *user_ctx, double duration_ms) {
    (void)user_ctx;
    resolve_symbols_locked();
    if (real_alt_duck) {
        int rc = real_alt_duck(duration_ms);
        ALOGI("Sent CarPlay duckAudio(%.0f ms) rc=%d", duration_ms, rc);
    }
}

static void cb_unduck(void *user_ctx, double duration_ms) {
    (void)user_ctx;
    resolve_symbols_locked();
    if (real_alt_unduck) {
        int rc = real_alt_unduck(duration_ms);
        ALOGI("Sent CarPlay unduckAudio(%.0f ms) rc=%d", duration_ms, rc);
    }
}

static void cb_dryrun_activity(void *user_ctx, uint32_t peak_abs, uint32_t bytes) {
    (void)user_ctx;
    uint64_t now = mono_ms();
    if (now - g_dryrun_last_log_ms >= 1000ull) {
        g_dryrun_last_log_ms = now;
        ALOGI("[DRY-RUN] Active nav PCM observed: peak=%u bytes=%u (have_media_params=%d ctx=%p lat=%d rate=%d bits=%d ch=%d)",
              peak_abs, bytes, g_have_media_params, g_cached_ctx_cb,
              g_cached_latency_ms, g_cached_rate, g_cached_bits, g_cached_channels);
    }
}

/* ---------------- Socket reader helper ---------------- */

static int read_exact_timeout(int fd, uint8_t *buf, size_t len, int timeout_ms) {
    size_t got = 0;
    while (got < len) {
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, timeout_ms);
        if (pr == 0) {
            return (got == 0) ? 0 : -2;
        }
        if (pr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            if (!(pfd.revents & POLLIN)) return -1;
        }
        ssize_t n = recv(fd, buf + got, len - got, 0);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return -1;
        }
        got += (size_t)n;
    }
    return 1;
}

static int bind_abstract_listener(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        ALOGE("socket(AF_UNIX) failed: %s", strerror(errno));
        return -1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t name_len = strlen(STINGER_ALT_SOCKET_NAME);
    addr.sun_path[0] = '\0'; /* Linux abstract namespace */
    memcpy(addr.sun_path + 1, STINGER_ALT_SOCKET_NAME, name_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

    if (bind(fd, (struct sockaddr *)&addr, addr_len) < 0) {
        ALOGE("bind(@%s) failed: %s", STINGER_ALT_SOCKET_NAME, strerror(errno));
        close(fd);
        return -1;
    }
    if (listen(fd, 4) < 0) {
        ALOGE("listen(@%s) failed: %s", STINGER_ALT_SOCKET_NAME, strerror(errno));
        close(fd);
        return -1;
    }
    ALOGI("Listening on abstract Unix socket @%s", STINGER_ALT_SOCKET_NAME);
    return fd;
}

/*
 * Thread 1 (RX): Reads SALT PCM packets from @stinger_nav_alt without ever blocking
 * on libSdBridge.so or file I/O, pushing frames into the jitter ring buffer.
 */
static void *alt_audio_rx_thread(void *arg) {
    (void)arg;
    int srv_fd = -1;
    uint8_t hdr_buf[ALT_PROTO_HDR_BYTES];
    uint8_t pcm_buf[ALT_MAX_PAYLOAD_BYTES];

    while (1) {
        if (srv_fd < 0) {
            srv_fd = bind_abstract_listener();
            if (srv_fd < 0) {
                sleep(2);
                continue;
            }
        }

        struct pollfd apfd;
        apfd.fd = srv_fd;
        apfd.events = POLLIN;
        apfd.revents = 0;
        int ar = poll(&apfd, 1, 500);
        if (ar <= 0) continue;

        int cli_fd = accept(srv_fd, NULL, NULL);
        if (cli_fd < 0) {
            if (errno == EINTR) continue;
            ALOGW("accept failed: %s", strerror(errno));
            usleep(100000);
            continue;
        }
        ALOGI("Nav capture client connected (fd=%d)", cli_fd);

        while (1) {
            int r = read_exact_timeout(cli_fd, hdr_buf, ALT_PROTO_HDR_BYTES, 250);
            if (r == 0) continue;
            if (r < 0) {
                ALOGI("Nav capture client disconnected (r=%d)", r);
                break;
            }

            alt_proto_hdr_t hdr;
            if (alt_proto_unpack_hdr(hdr_buf, &hdr) != 0) {
                ALOGW("Invalid SALT header from client; closing socket");
                break;
            }

            if (hdr.payload_bytes > 0u) {
                int pr = read_exact_timeout(cli_fd, pcm_buf, hdr.payload_bytes, 250);
                if (pr <= 0) {
                    ALOGW("Incomplete PCM payload (%u bytes); closing socket", hdr.payload_bytes);
                    break;
                }
            }

            if (hdr.msg_type == ALT_MSG_PCM_FRAME) {
                pthread_mutex_lock(&g_ring_mu);
                alt_ring_push(&g_ring, pcm_buf, hdr.payload_bytes,
                              hdr.sample_rate, hdr.channels, g_ring_active_hint);
                pthread_cond_signal(&g_ring_cv);
                pthread_mutex_unlock(&g_ring_mu);
            } else if (hdr.msg_type == ALT_MSG_FLUSH_STOP) {
                pthread_mutex_lock(&g_ring_mu);
                alt_ring_clear(&g_ring);
                g_ring_flush_req = 1;
                pthread_cond_signal(&g_ring_cv);
                pthread_mutex_unlock(&g_ring_mu);
            }
        }

        close(cli_fd);
    }
    return NULL;
}

/*
 * Thread 2 (TX Pacer): Drives CarPlay AltAudio (streamType=101) on a drift-free
 * exact 10.000 ms CLOCK_MONOTONIC cadence while ACTIVE.
 *
 * Whenever Android AudioFlinger pauses between overlapping or preempted alerts
 * (e.g. 50..440 ms), this pacer automatically injects click-free silence frames
 * on schedule so Kia's 44.1 kHz CarPlay AltAudio buffer NEVER starves or underruns!
 */
static void *alt_audio_tx_thread(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, -10);

    uint8_t tick_buf[ALT_FRAME_BYTES];
    int64_t  tx_origin_ns   = 0;
    int64_t  tx_ticks       = 0;
    uint64_t last_cfg_ms    = 0;
    uint64_t last_status_ms = 0;

    while (1) {
        int is_active = 0;
        pthread_mutex_lock(&g_ctrl_mu);
        is_active = (g_fsm.state == ALT_STATE_ACTIVE);
        pthread_mutex_unlock(&g_ctrl_mu);

        if (!is_active) {
            /* IDLE: wait cleanly on g_ring_cv for at least 1 full 10 ms tick or flush */
            uint32_t sr = 44100u;
            uint16_t ch = 2u;
            uint32_t tick_bytes = alt_ring_tick_bytes(sr, ch);
            int have_tick = 0;
            int flush_now = 0;

            pthread_mutex_lock(&g_ring_mu);
            g_ring_active_hint = 0;
            sr = g_ring.sample_rate;
            ch = g_ring.channels;
            tick_bytes = alt_ring_tick_bytes(sr, ch);
            if (tick_bytes > ALT_FRAME_BYTES) tick_bytes = ALT_FRAME_BYTES;

            if (!g_ring_flush_req && g_ring.len < tick_bytes) {
                int64_t wait_until = mono_ns() + 100000000LL; /* 100 ms idle poll */
                struct timespec ts;
                ts.tv_sec  = (time_t)(wait_until / 1000000000LL);
                ts.tv_nsec = (long)(wait_until % 1000000000LL);
                pthread_cond_timedwait(&g_ring_cv, &g_ring_mu, &ts);
                sr = g_ring.sample_rate;
                ch = g_ring.channels;
                tick_bytes = alt_ring_tick_bytes(sr, ch);
                if (tick_bytes > ALT_FRAME_BYTES) tick_bytes = ALT_FRAME_BYTES;
            }

            if (g_ring_flush_req) {
                g_ring_flush_req = 0;
                alt_ring_clear(&g_ring);
                flush_now = 1;
            } else if (g_ring.len >= tick_bytes) {
                alt_ring_pop_tick(&g_ring, tick_buf, tick_bytes);
                have_tick = 1;
                if (alt_pcm16_peak_abs(tick_buf, tick_bytes) > ALT_DEFAULT_PEAK_TH) {
                    /* Raise active cap BEFORE blocking ~135 ms inside cb_start_alt() so RX never trims waking chime! */
                    g_ring_active_hint = 1;
                }
            }
            uint64_t gf = g_ring.total_gap_fills;
            uint64_t rd = g_ring.total_ring_drops;
            pthread_mutex_unlock(&g_ring_mu);

            uint64_t now_ms = mono_ms();
            int want_paced_open = 0;
            uint64_t cooldown_rem_ms = 0;
            uint32_t paced_silence_frames = 0u;

            pthread_mutex_lock(&g_ctrl_mu);
            g_stat_gap_fills  = gf;
            g_stat_ring_drops = rd;
            if (flush_now || (now_ms - last_cfg_ms) >= 250ull || have_tick) {
                refresh_runtime_cfg_locked();
                last_cfg_ms = now_ms;
            }
            if (!flush_now && have_tick &&
                g_fsm.cfg.mode == ALT_MODE_LIVE &&
                g_fsm.cfg.session_ready &&
                alt_pcm16_peak_abs(tick_buf, tick_bytes) > g_fsm.cfg.peak_threshold) {
                want_paced_open = 1;
                if (g_last_close_ms > 0ull && now_ms >= g_last_close_ms &&
                    (now_ms - g_last_close_ms) < ALT_REOPEN_COOLDOWN_MS) {
                    cooldown_rem_ms = ALT_REOPEN_COOLDOWN_MS - (now_ms - g_last_close_ms);
                }
            }
            pthread_mutex_unlock(&g_ctrl_mu);

            /* Wait out post-close teardown cooldown with NO locks held so RX keeps buffering chimes */
            if (want_paced_open && cooldown_rem_ms > 0ull) {
                sleep_until_ns(mono_ns() + (int64_t)cooldown_rem_ms * 1000000LL);
                now_ms = mono_ms();
            }

            pthread_mutex_lock(&g_ctrl_mu);
            if (want_paced_open && cooldown_rem_ms > 0ull) {
                g_stat_cooldown_waits++;
            }
            int prev_state = g_fsm.state;
            if (flush_now) {
                alt_fsm_force_stop(&g_fsm);
            } else if (want_paced_open) {
                uint32_t total_warm = g_fsm.cfg.warmup_frames;
                uint32_t prime = (total_warm < ALT_LIVE_PRIME_FRAMES) ? total_warm : ALT_LIVE_PRIME_FRAMES;
                paced_silence_frames = (total_warm > prime) ? (total_warm - prime) : 0u;
                alt_fsm_open_paced(&g_fsm, sr, ch, prime, tick_bytes);
            } else if (have_tick) {
                alt_fsm_on_pcm(&g_fsm, tick_buf, tick_bytes, sr, ch);
            }
            int transitioned_active = (prev_state != ALT_STATE_ACTIVE && g_fsm.state == ALT_STATE_ACTIVE);
            int still_idle = (g_fsm.state != ALT_STATE_ACTIVE);
            if (transitioned_active || (now_ms - last_status_ms) >= 2000ull) {
                write_status_locked();
                last_status_ms = now_ms;
            }
            pthread_mutex_unlock(&g_ctrl_mu);

            if (transitioned_active) {
                /* Prepend waking frame + remaining paced unmute silence to front of ring so the
                 * 10.000 ms TX loop delivers every frame without overstuffing Kia's 32 ms buffer. */
                pthread_mutex_lock(&g_ring_mu);
                g_ring_active_hint = 1;
                alt_ring_push_front(&g_ring, tick_buf, tick_bytes);
                if (paced_silence_frames > 0u) {
                    alt_ring_push_front(&g_ring, NULL, paced_silence_frames * tick_bytes);
                }
                pthread_mutex_unlock(&g_ring_mu);

                /* Anchor exact 10.000 ms CLOCK_MONOTONIC TX cadence immediately after 20 ms prime */
                tx_origin_ns = mono_ns();
                tx_ticks = 0;
            } else if (still_idle) {
                pthread_mutex_lock(&g_ring_mu);
                g_ring_active_hint = 0;
                pthread_mutex_unlock(&g_ring_mu);
            }
            continue;
        }

        /* ACTIVE: sleep until next exact 10.000 ms CLOCK_MONOTONIC deadline (holding NO locks!) */
        tx_ticks++;
        int64_t target_ns = tx_origin_ns + tx_ticks * ALT_TX_TICK_NS;
        int64_t now_ns = mono_ns();
        if (target_ns > now_ns) {
            sleep_until_ns(target_ns);
            now_ns = mono_ns();
        } else if (now_ns > target_ns + 200000000LL) {
            /* Re-anchor after major scheduler stall / suspend */
            tx_origin_ns = now_ns;
            tx_ticks = 0;
        }

        /* Pop exactly 10 ms of real PCM or click-free faded silence from jitter ring */
        uint32_t sr = 44100u;
        uint16_t ch = 2u;
        uint32_t tick_bytes = 0u;
        int flush_now = 0;

        pthread_mutex_lock(&g_ring_mu);
        if (g_ring_flush_req) {
            g_ring_flush_req = 0;
            alt_ring_clear(&g_ring);
            flush_now = 1;
        } else {
            sr = g_ring.sample_rate;
            ch = g_ring.channels;
            tick_bytes = alt_ring_tick_bytes(sr, ch);
            if (tick_bytes > ALT_FRAME_BYTES) tick_bytes = ALT_FRAME_BYTES;
            alt_ring_pop_tick(&g_ring, tick_buf, tick_bytes);
        }
        uint64_t gf = g_ring.total_gap_fills;
        uint64_t rd = g_ring.total_ring_drops;
        pthread_mutex_unlock(&g_ring_mu);

        uint64_t now_ms = (uint64_t)(now_ns / 1000000LL);
        pthread_mutex_lock(&g_ctrl_mu);
        g_stat_gap_fills  = gf;
        g_stat_ring_drops = rd;
        if (flush_now || (now_ms - last_cfg_ms) >= 250ull) {
            refresh_runtime_cfg_locked();
            last_cfg_ms = now_ms;
        }
        if (flush_now) {
            alt_fsm_force_stop(&g_fsm);
        } else {
            alt_fsm_on_pcm(&g_fsm, tick_buf, tick_bytes, sr, ch);
        }
        int closed_now = (g_fsm.state != ALT_STATE_ACTIVE);
        if (closed_now) {
            /* Write status file only after stream closes (never block active 10 ms audio loop!) */
            write_status_locked();
            last_status_ms = now_ms;
        }
        pthread_mutex_unlock(&g_ctrl_mu);

        if (closed_now) {
            pthread_mutex_lock(&g_ring_mu);
            g_ring_active_hint = 0;
            alt_ring_clear(&g_ring);
            pthread_mutex_unlock(&g_ring_mu);
        }
    }
    return NULL;
}

/* Must be called with g_ctrl_mu held. Fork-safe: only spawns the RX + TX worker
 * threads inside the live forked CarPlay worker child that actually invokes
 * libSdBridge.so, never in sdCarplaySvc's single-threaded supervisor parent. */
static void ensure_worker_started_locked(void) {
    pid_t me = getpid();
    if (g_worker_pid == me) return;
    g_worker_pid = me;

    pthread_mutex_lock(&g_ring_mu);
    if (!g_ring_cv_init) {
        pthread_condattr_t ca;
        pthread_condattr_init(&ca);
        pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
        pthread_cond_init(&g_ring_cv, &ca);
        pthread_condattr_destroy(&ca);
        g_ring_cv_init = 1;
    }
    alt_ring_init(&g_ring, 44100u, 2u);
    g_ring_flush_req   = 0;
    g_ring_active_hint = 0;
    pthread_mutex_unlock(&g_ring_mu);

    alt_fsm_ops_t ops;
    memset(&ops, 0, sizeof(ops));
    ops.start_alt          = cb_start_alt;
    ops.stop_alt           = cb_stop_alt;
    ops.push_frame         = cb_push_frame;
    ops.duck               = cb_duck;
    ops.unduck             = cb_unduck;
    ops.on_dryrun_activity = cb_dryrun_activity;

    resolve_symbols_locked();
    alt_fsm_init(&g_fsm, &ops, NULL);
    refresh_runtime_cfg_locked();
    write_status_locked();

    pthread_t rx_tid, tx_tid;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    int rx_ok = (pthread_create(&rx_tid, &attr, alt_audio_rx_thread, NULL) == 0);
    int tx_ok = (pthread_create(&tx_tid, &attr, alt_audio_tx_thread, NULL) == 0);
    pthread_attr_destroy(&attr);

    if (!rx_ok || !tx_ok) {
        ALOGE("Failed creating AltAudio threads in pid=%d (rx=%d tx=%d)", (int)me, rx_ok, tx_ok);
    } else {
        ALOGI("StingerAltAudio RX+TX pacer started in pid=%d (mode=%d duck=%d warmup=%u)",
              (int)me, g_fsm.cfg.mode, g_fsm.cfg.duck_enabled, g_fsm.cfg.warmup_frames);
    }
}

__attribute__((constructor))
static void stinger_alt_audio_ctor(void) {
    /* CRITICAL: Clear LD_PRELOAD immediately so 64-bit /system/bin/sh children
     * spawned via system()/popen() by 32-bit sdCarplaySvc (USB role-switch,
     * configfs, etc.) never inherit a 32-bit /system/lib preload!
     * Forked sdCarplaySvc worker children (no exec) still keep this library mapped. */
    unsetenv("LD_PRELOAD");
    ALOGI("StingerAltAudio LD_PRELOAD loaded (pid=%d, cleared LD_PRELOAD for children)", (int)getpid());
}

/* ---------------- LD_PRELOAD Interposers over libSdBridge.so ---------------- */

int carplay_reverse_server_init(void *ctx) {
    pthread_mutex_lock(&g_ctrl_mu);
    ensure_worker_started_locked();
    resolve_symbols_locked();
    fn_server_init_t fn = real_server_init;
    pthread_mutex_unlock(&g_ctrl_mu);

    int rc = fn ? fn(ctx) : -1;
    pthread_mutex_lock(&g_ctrl_mu);
    g_session_connected = 1;
    refresh_runtime_cfg_locked();
    write_status_locked();
    pthread_mutex_unlock(&g_ctrl_mu);
    ALOGI("Intercepted carplay_reverse_server_init (pid=%d) rc=%d", (int)getpid(), rc);
    return rc;
}

void carplay_reverse_server_stop(void *ctx) {
    pthread_mutex_lock(&g_ctrl_mu);
    resolve_symbols_locked();
    g_session_connected = 0;
    g_native_alt_real_handle = NULL;
    if (g_worker_pid == getpid()) {
        alt_fsm_force_stop(&g_fsm);
        write_status_locked();
    }
    fn_server_stop_t fn = real_server_stop;
    pthread_mutex_unlock(&g_ctrl_mu);

    pthread_mutex_lock(&g_ring_mu);
    alt_ring_clear(&g_ring);
    g_ring_active_hint = 0;
    pthread_mutex_unlock(&g_ring_mu);

    ALOGI("Intercepted carplay_reverse_server_stop (pid=%d, AltAudio torn down)", (int)getpid());
    if (fn) fn(ctx);
}

void *carplay_reverse_audio_start(
    int audio_type, void *ctx_or_cb, int latency_ms,
    int sample_rate, int bits_per_ch, int channels
) {
    pthread_mutex_lock(&g_ctrl_mu);
    ensure_worker_started_locked();
    resolve_symbols_locked();
    refresh_runtime_cfg_locked();
    if (audio_type == CARPLAY_AUDIO_TYPE_ALT &&
        alt_should_suppress_native_alt(g_fsm.cfg.mode, g_fsm.state)) {
        g_session_connected = 1;
        g_stat_native_alt_suppressed++;
        int cur_mode = g_fsm.cfg.mode;
        int cur_state = g_fsm.state;
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
        ALOGI("Suppressed duplicate native carplay_reverse_audio_start(pid=%d type=3 rate=%d ch=%d; owned by StingerAltAudio mode=%d state=%d)",
              (int)getpid(), sample_rate, channels, cur_mode, cur_state);
        return NATIVE_ALT_DUMMY_HANDLE;
    }
    fn_audio_start_t fn = real_audio_start;
    if (audio_type == CARPLAY_AUDIO_TYPE_MEDIA) {
        g_have_media_params = 1;
        g_cached_ctx_cb     = ctx_or_cb;
        g_cached_latency_ms = latency_ms;
        g_cached_rate       = sample_rate;
        g_cached_bits       = bits_per_ch;
        g_cached_channels   = channels;
    }
    g_session_connected = 1;
    write_status_locked();
    pthread_mutex_unlock(&g_ctrl_mu);

    ALOGI("Intercepted carplay_reverse_audio_start(pid=%d type=%d ctx=%p lat=%d rate=%d bits=%d ch=%d)",
          (int)getpid(), audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels);
    void *h = fn ? fn(audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels) : NULL;
    if (audio_type == CARPLAY_AUDIO_TYPE_ALT && h != NULL) {
        pthread_mutex_lock(&g_ctrl_mu);
        g_native_alt_real_handle = h;
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
    }
    return h;
}

void *carplay_reverse_audio_start_ext(
    int audio_type, void *ctx_or_cb, int latency_ms,
    int sample_rate, int bits_per_ch, int channels, int ext_flag
) {
    pthread_mutex_lock(&g_ctrl_mu);
    ensure_worker_started_locked();
    resolve_symbols_locked();
    refresh_runtime_cfg_locked();
    if (audio_type == CARPLAY_AUDIO_TYPE_ALT &&
        alt_should_suppress_native_alt(g_fsm.cfg.mode, g_fsm.state)) {
        g_session_connected = 1;
        g_stat_native_alt_suppressed++;
        int cur_mode = g_fsm.cfg.mode;
        int cur_state = g_fsm.state;
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
        ALOGI("Suppressed duplicate native carplay_reverse_audio_start_ext(pid=%d type=3 rate=%d ch=%d ext=%d; owned by StingerAltAudio mode=%d state=%d)",
              (int)getpid(), sample_rate, channels, ext_flag, cur_mode, cur_state);
        return NATIVE_ALT_DUMMY_HANDLE;
    }
    fn_audio_start_ext_t fn = real_audio_start_ext;
    if (audio_type == CARPLAY_AUDIO_TYPE_MEDIA) {
        g_have_media_params = 1;
        g_cached_ctx_cb     = ctx_or_cb;
        g_cached_latency_ms = latency_ms;
        g_cached_rate       = sample_rate;
        g_cached_bits       = bits_per_ch;
        g_cached_channels   = channels;
    }
    g_session_connected = 1;
    write_status_locked();
    pthread_mutex_unlock(&g_ctrl_mu);

    ALOGI("Intercepted carplay_reverse_audio_start_ext(pid=%d type=%d ctx=%p lat=%d rate=%d bits=%d ch=%d ext=%d)",
          (int)getpid(), audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels, ext_flag);
    void *h = fn ? fn(audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels, ext_flag) : NULL;
    if (audio_type == CARPLAY_AUDIO_TYPE_ALT && h != NULL) {
        pthread_mutex_lock(&g_ctrl_mu);
        g_native_alt_real_handle = h;
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
    }
    return h;
}

int carplay_reverse_audio_push_frame(void *handle, const void *pcm_data, int byte_len) {
    if (handle == NATIVE_ALT_DUMMY_HANDLE) {
        return 0;
    }
    fn_audio_push_frame_t fn = __atomic_load_n(&real_audio_push_frame, __ATOMIC_ACQUIRE);
    if (!fn) {
        pthread_mutex_lock(&g_ctrl_mu);
        resolve_symbols_locked();
        fn = __atomic_load_n(&real_audio_push_frame, __ATOMIC_ACQUIRE);
        pthread_mutex_unlock(&g_ctrl_mu);
    }
    return fn ? fn(handle, pcm_data, byte_len) : -1;
}

void carplay_reverse_audio_stop(void *handle) {
    if (handle == NATIVE_ALT_DUMMY_HANDLE) {
        ALOGI("Suppressed native carplay_reverse_audio_stop (dummy AltAudio handle)");
        return;
    }
    pthread_mutex_lock(&g_ctrl_mu);
    resolve_symbols_locked();
    int was_native_alt = (handle != NULL && handle == g_native_alt_real_handle);
    if (was_native_alt) {
        g_native_alt_real_handle = NULL;
    }
    fn_audio_stop_t fn = real_audio_stop;
    pthread_mutex_unlock(&g_ctrl_mu);

    if (fn) fn(handle);
    if (was_native_alt) {
        pthread_mutex_lock(&g_ctrl_mu);
        g_last_close_ms = mono_ms();
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
    }
}

void carplay_reverse_audio_stop_ext(void *handle, int flag) {
    if (handle == NATIVE_ALT_DUMMY_HANDLE) {
        ALOGI("Suppressed native carplay_reverse_audio_stop_ext(flag=%d; dummy AltAudio handle)", flag);
        return;
    }
    pthread_mutex_lock(&g_ctrl_mu);
    resolve_symbols_locked();
    int was_native_alt = (handle != NULL && handle == g_native_alt_real_handle);
    if (was_native_alt) {
        g_native_alt_real_handle = NULL;
    }
    fn_audio_stop_ext_t fn = real_audio_stop_ext;
    pthread_mutex_unlock(&g_ctrl_mu);

    if (fn) fn(handle, flag);
    if (was_native_alt) {
        pthread_mutex_lock(&g_ctrl_mu);
        g_last_close_ms = mono_ms();
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
    }
}
