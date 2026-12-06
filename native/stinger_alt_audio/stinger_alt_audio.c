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
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <android/log.h>
#include <sys/system_properties.h>

#include "alt_audio_proto.h"
#include "alt_audio_fsm.h"

#define LOG_TAG "StingerAltAudio"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define DISABLE_FLAG_PATH "/data/local/tmp/stinger_alt_audio_disable"
#define STATUS_FILE_PATH  "/data/local/tmp/stinger_alt_audio.status"

#define CARPLAY_AUDIO_TYPE_MEDIA  0
#define CARPLAY_AUDIO_TYPE_ALT    3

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

static pthread_mutex_t g_ctrl_mu = PTHREAD_MUTEX_INITIALIZER;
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
static uint64_t       g_dryrun_last_log_ms = 0;

static uint64_t mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)ts.tv_nsec / 1000000ull;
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
    if (!real_audio_push_frame) real_audio_push_frame = (fn_audio_push_frame_t)dlsym(RTLD_NEXT, "carplay_reverse_audio_push_frame");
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
            "ducks=%llu\n"
            "unducks=%llu\n",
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
            (unsigned long long)g_fsm.total_ducks,
            (unsigned long long)g_fsm.total_unducks);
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
    cfg.duck_enabled = read_prop_int("persist.stinger.alt_duck", 0) ? 1 : 0;
    cfg.holdoff_ms = (uint32_t)read_prop_int("persist.stinger.alt_holdoff_ms", (int)ALT_DEFAULT_HOLDOFF);
    cfg.peak_threshold = (uint32_t)read_prop_int("persist.stinger.alt_peak_th", (int)ALT_DEFAULT_PEAK_TH);
    g_ext_flag = read_prop_int("persist.stinger.alt_ext_flag", 1) ? 1 : 0;

    /* Consider CarPlay ready once either server_init or a Media start has been observed */
    int rplay_conn = read_prop_int("sys.suding.rplay.connected", 0);
    cfg.session_ready = (g_session_connected || rplay_conn == 1 || g_have_media_params) ? 1 : 0;

    alt_fsm_update_cfg(&g_fsm, &cfg);
}

/* ---------------- FSM callbacks (called under g_ctrl_mu) ---------------- */

static void *cb_start_alt(void *user_ctx, uint32_t sample_rate, uint16_t channels) {
    (void)user_ctx;
    resolve_symbols_locked();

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
        if (rc < 0) return rc;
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
            return (got == 0) ? 0 : -2; /* clean idle timeout if nothing partial read */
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
    if (listen(fd, 2) < 0) {
        ALOGE("listen(@%s) failed: %s", STINGER_ALT_SOCKET_NAME, strerror(errno));
        close(fd);
        return -1;
    }
    ALOGI("Listening on abstract Unix socket @%s", STINGER_ALT_SOCKET_NAME);
    return fd;
}

static void *alt_audio_server_thread(void *arg) {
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
        if (ar <= 0) {
            pthread_mutex_lock(&g_ctrl_mu);
            refresh_runtime_cfg_locked();
            alt_fsm_on_idle_tick(&g_fsm, 500u);
            write_status_locked();
            pthread_mutex_unlock(&g_ctrl_mu);
            continue;
        }

        int cli_fd = accept(srv_fd, NULL, NULL);
        if (cli_fd < 0) {
            if (errno == EINTR) continue;
            ALOGW("accept failed: %s", strerror(errno));
            usleep(100000);
            continue;
        }
        ALOGI("Nav capture client connected (fd=%d)", cli_fd);

        uint64_t last_status_ms = 0;
        while (1) {
            int r = read_exact_timeout(cli_fd, hdr_buf, ALT_PROTO_HDR_BYTES, 50);
            if (r == 0) {
                /* 50 ms idle tick */
                pthread_mutex_lock(&g_ctrl_mu);
                int prev_state = g_fsm.state;
                refresh_runtime_cfg_locked();
                alt_fsm_on_idle_tick(&g_fsm, 50u);
                uint64_t now = mono_ms();
                if (g_fsm.state != prev_state || (now - last_status_ms) >= 2000ull) {
                    write_status_locked();
                    last_status_ms = now;
                }
                pthread_mutex_unlock(&g_ctrl_mu);
                continue;
            }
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

            pthread_mutex_lock(&g_ctrl_mu);
            int prev_state = g_fsm.state;
            refresh_runtime_cfg_locked();
            if (hdr.msg_type == ALT_MSG_PCM_FRAME) {
                alt_fsm_on_pcm(&g_fsm, pcm_buf, hdr.payload_bytes, hdr.sample_rate, hdr.channels);
            } else if (hdr.msg_type == ALT_MSG_FLUSH_STOP) {
                alt_fsm_force_stop(&g_fsm);
            } else if (hdr.msg_type == ALT_MSG_HEARTBEAT) {
                alt_fsm_on_idle_tick(&g_fsm, 50u);
            }
            uint64_t now = mono_ms();
            if (g_fsm.state != prev_state || (now - last_status_ms) >= 1000ull) {
                write_status_locked();
                last_status_ms = now;
            }
            pthread_mutex_unlock(&g_ctrl_mu);
        }

        close(cli_fd);
        pthread_mutex_lock(&g_ctrl_mu);
        alt_fsm_force_stop(&g_fsm);
        write_status_locked();
        pthread_mutex_unlock(&g_ctrl_mu);
    }
    return NULL;
}

/* Must be called with g_ctrl_mu held. Fork-safe: only spawns the socket worker
 * inside the live forked CarPlay worker child that actually invokes libSdBridge.so,
 * never in sdCarplaySvc's single-threaded supervisor parent before fork(). */
static void ensure_worker_started_locked(void) {
    pid_t me = getpid();
    if (g_worker_pid == me) return;
    g_worker_pid = me;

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

    pthread_t tid;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (pthread_create(&tid, &attr, alt_audio_server_thread, NULL) != 0) {
        ALOGE("Failed to create alt_audio_server_thread (pid=%d)", (int)me);
    } else {
        ALOGI("StingerAltAudio worker started in pid=%d (mode=%d duck=%d)",
              (int)me, g_fsm.cfg.mode, g_fsm.cfg.duck_enabled);
    }
    pthread_attr_destroy(&attr);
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
    if (g_worker_pid == getpid()) {
        alt_fsm_force_stop(&g_fsm);
        write_status_locked();
    }
    fn_server_stop_t fn = real_server_stop;
    pthread_mutex_unlock(&g_ctrl_mu);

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
    fn_audio_start_t fn = real_audio_start;
    if (audio_type == CARPLAY_AUDIO_TYPE_MEDIA) {
        g_have_media_params = 1;
        g_cached_ctx_cb     = ctx_or_cb;
        g_cached_latency_ms = latency_ms;
        g_cached_rate       = sample_rate;
        g_cached_bits       = bits_per_ch;
        g_cached_channels   = channels;
        g_session_connected = 1;
        write_status_locked();
    }
    pthread_mutex_unlock(&g_ctrl_mu);

    ALOGI("Intercepted carplay_reverse_audio_start(pid=%d type=%d ctx=%p lat=%d rate=%d bits=%d ch=%d)",
          (int)getpid(), audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels);
    return fn ? fn(audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels) : NULL;
}

void *carplay_reverse_audio_start_ext(
    int audio_type, void *ctx_or_cb, int latency_ms,
    int sample_rate, int bits_per_ch, int channels, int ext_flag
) {
    pthread_mutex_lock(&g_ctrl_mu);
    ensure_worker_started_locked();
    resolve_symbols_locked();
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
    return fn ? fn(audio_type, ctx_or_cb, latency_ms, sample_rate, bits_per_ch, channels, ext_flag) : NULL;
}
