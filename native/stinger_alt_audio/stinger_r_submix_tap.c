/*
 * stinger_r_submix_tap.c
 *
 * Self-contained 32-bit ARMv7a Android Audio HAL v2.0 (audio.r_submix.default.so)
 * replacement for Carlinkit Tbox Ultra (LSCH68001 / Android 15).
 *
 * Bind-mounted cleanly over /vendor/lib/hw/audio.r_submix.default.so (leaving /vendor
 * untouched and 100% BootGuard-safe).
 *
 * Why this exists:
 *   Carlinkit's SudingMediaFocusControl monitors Android's RecordingActivityMonitor
 *   and hijacks CarPlay from 48 kHz Media (suding.rplay.audio=1) to 24 kHz Voice (3)
 *   whenever ANY AudioRecord starts recording — even REMOTE_SUBMIX.
 *   By tapping AudioFlinger's REMOTE_SUBMIX output directly inside out_write() here,
 *   NavAudioBridgeMain registers the Android 15 AudioPolicy WITHOUT ever calling
 *   AudioRecord.startRecording():
 *     - Zero RecordingActivityMonitor events -> zero Voice-channel hijack!
 *     - Phase-continuous 48000 Hz -> 44100 Hz stereo PCM16 resampling matching
 *       Kia Stinger CK19's native AltAudio format (0x800, 44.1 kHz / 16-bit / Stereo).
 *     - Drift-free absolute CLOCK_MONOTONIC pacing with 40 ms initial pre-fill
 *       for zero-static, underrun-free playback over CarPlay AltAudio (streamType=101).
 */

#define _GNU_SOURCE
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <android/log.h>

#include "alt_audio_proto.h"

#define LOG_TAG "StingerRSubmixTap"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define HARDWARE_MODULE_TAG        0x48574d54U /* 'TMWH' */
#define HARDWARE_DEVICE_TAG        0x48574454U /* 'TDWH' */
#define AUDIO_MODULE_API_VER_0_1   0x0001U
#define HARDWARE_HAL_API_VER       0x0100U
#define AUDIO_DEVICE_API_VER_2_0   0x0200U

#define AUDIO_FORMAT_PCM_16_BIT    0x00000001U
#define AUDIO_CHANNEL_OUT_STEREO   0x00000003U
#define AUDIO_CHANNEL_IN_STEREO    0x0000000cU
#define AUDIO_DEVICE_OUT_R_SUBMIX  0x00008000U
#define AUDIO_DEVICE_OUT_BUS       0x01000000U
#define AUDIO_DEVICE_IN_R_SUBMIX   0x80000100U

#define SUBMIX_IN_RATE_HZ          48000U
#define SUBMIX_OUT_RATE_HZ         44100U
#define SUBMIX_CHANNELS            2U
#define SUBMIX_FRAME_BYTES         4U          /* 16-bit stereo */
#define SUBMIX_BUFFER_FRAMES       480U        /* 10 ms @ 48 kHz */
#define SUBMIX_BUFFER_BYTES        (SUBMIX_BUFFER_FRAMES * SUBMIX_FRAME_BYTES) /* 1920 B */
#define SUBMIX_PREFILL_NS          30000000LL  /* 30 ms ring-buffer lead (safe for AudioTrack) */
#define SUBMIX_GAP_RESYNC_NS       25000000LL  /* Re-anchor pacing after any >25 ms AudioFlinger pause */

/* Minimal AOSP 32-bit hardware/hardware.h + hardware/audio.h ABI structs */
struct hw_module_t;
struct hw_device_t;
struct audio_hw_device;
struct audio_stream;
struct audio_stream_out;
struct audio_stream_in;

typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t *module, const char *id, struct hw_device_t **device);
} hw_module_methods_t;

typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char *id;
    const char *name;
    const char *author;
    struct hw_module_methods_t *methods;
    void *dso;
    uint32_t reserved[25];
} hw_module_t;

typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct hw_module_t *module;
    uint32_t reserved[12];
    int (*close)(struct hw_device_t *device);
} hw_device_t;

typedef struct audio_config {
    uint32_t sample_rate;
    uint32_t channel_mask;
    uint32_t format;
} audio_config_t;

typedef struct audio_stream {
    uint32_t (*get_sample_rate)(const struct audio_stream *stream);            /* 0x00 */
    int      (*set_sample_rate)(struct audio_stream *stream, uint32_t rate);   /* 0x04 */
    size_t   (*get_buffer_size)(const struct audio_stream *stream);            /* 0x08 */
    uint32_t (*get_channels)(const struct audio_stream *stream);               /* 0x0c */
    uint32_t (*get_format)(const struct audio_stream *stream);                 /* 0x10 */
    int      (*set_format)(struct audio_stream *stream, uint32_t format);      /* 0x14 */
    int      (*standby)(struct audio_stream *stream);                          /* 0x18 */
    int      (*dump)(const struct audio_stream *stream, int fd);               /* 0x1c */
    uint32_t (*get_device)(const struct audio_stream *stream);                 /* 0x20 */
    int      (*set_device)(struct audio_stream *stream, uint32_t device);      /* 0x24 */
    int      (*set_parameters)(struct audio_stream *stream, const char *kv);   /* 0x28 */
    char    *(*get_parameters)(const struct audio_stream *stream, const char *keys); /* 0x2c */
    int      (*add_audio_effect)(const struct audio_stream *stream, void *e);  /* 0x30 */
    int      (*remove_audio_effect)(const struct audio_stream *stream, void *e); /* 0x34 */
} audio_stream_t;

typedef struct audio_stream_out {
    audio_stream_t common;                                                     /* 0x00..0x37 */
    uint32_t (*get_latency)(const struct audio_stream_out *stream);            /* 0x38 */
    int      (*set_volume)(struct audio_stream_out *stream, float l, float r); /* 0x3c */
    ssize_t  (*write)(struct audio_stream_out *stream, const void *buf, size_t bytes); /* 0x40 */
    int      (*get_render_position)(const struct audio_stream_out *stream, uint32_t *dsp); /* 0x44 */
    int      (*get_next_write_timestamp)(const struct audio_stream_out *stream, int64_t *ts); /* 0x48 */
    int      (*set_callback)(struct audio_stream_out *stream, void *cb, void *cookie); /* 0x4c */
    int      (*pause)(struct audio_stream_out *stream);                        /* 0x50 */
    int      (*resume)(struct audio_stream_out *stream);                       /* 0x54 */
    int      (*drain)(struct audio_stream_out *stream, int type);              /* 0x58 */
    int      (*flush)(struct audio_stream_out *stream);                        /* 0x5c */
    int      (*get_presentation_position)(const struct audio_stream_out *stream,
                                          uint64_t *frames, struct timespec *ts); /* 0x60 */
    void    *pad_v3[10];
} audio_stream_out_t;

typedef struct audio_stream_in {
    audio_stream_t common;                                                     /* 0x00..0x37 */
    int      (*set_gain)(struct audio_stream_in *stream, float gain);          /* 0x38 */
    ssize_t  (*read)(struct audio_stream_in *stream, void *buf, size_t bytes); /* 0x3c */
    uint32_t (*get_input_frames_lost)(struct audio_stream_in *stream);         /* 0x40 */
    int      (*get_capture_position)(const struct audio_stream_in *stream,
                                     int64_t *frames, int64_t *time);          /* 0x44 */
    void    *pad_v3[10];
} audio_stream_in_t;

typedef struct audio_hw_device {
    hw_device_t common;                                                        /* 0x00..0x3f */
    uint32_t (*get_supported_devices)(const struct audio_hw_device *dev);      /* 0x40 */
    int      (*init_check)(const struct audio_hw_device *dev);                 /* 0x44 */
    int      (*set_voice_volume)(struct audio_hw_device *dev, float v);        /* 0x48 */
    int      (*set_master_volume)(struct audio_hw_device *dev, float v);       /* 0x4c */
    int      (*get_master_volume)(struct audio_hw_device *dev, float *v);      /* 0x50 */
    int      (*set_mode)(struct audio_hw_device *dev, int mode);               /* 0x54 */
    int      (*set_mic_mute)(struct audio_hw_device *dev, int state);          /* 0x58 */
    int      (*get_mic_mute)(const struct audio_hw_device *dev, int *state);   /* 0x5c */
    int      (*set_parameters)(struct audio_hw_device *dev, const char *kv);   /* 0x60 */
    char    *(*get_parameters)(const struct audio_hw_device *dev, const char *keys); /* 0x64 */
    size_t   (*get_input_buffer_size)(const struct audio_hw_device *dev,
                                      const audio_config_t *config);           /* 0x68 */
    int      (*open_output_stream)(struct audio_hw_device *dev, int handle, uint32_t devices,
                                   uint32_t flags, audio_config_t *config,
                                   struct audio_stream_out **stream_out, const char *address); /* 0x6c */
    void     (*close_output_stream)(struct audio_hw_device *dev, struct audio_stream_out *out); /* 0x70 */
    int      (*open_input_stream)(struct audio_hw_device *dev, int handle, uint32_t devices,
                                  audio_config_t *config, struct audio_stream_in **stream_in,
                                  uint32_t flags, const char *address, int source); /* 0x74 */
    void     (*close_input_stream)(struct audio_hw_device *dev, struct audio_stream_in *in); /* 0x78 */
    int      (*get_microphones)(const struct audio_hw_device *dev,
                                void *mic_array, size_t *mic_count);           /* 0x7c */
    int      (*dump)(const struct audio_hw_device *dev, int fd);               /* 0x80 */
    int      (*set_master_mute)(struct audio_hw_device *dev, int mute);        /* 0x84 */
    int      (*get_master_mute)(const struct audio_hw_device *dev, int *mute); /* 0x88 */
    void    *pad_v3[13];
} audio_hw_device_t;

_Static_assert(sizeof(hw_module_t) == 128, "hw_module_t size");
_Static_assert(offsetof(hw_module_t, methods) == 0x14, "hw_module_t.methods");
_Static_assert(offsetof(audio_hw_device_t, common.close) == 0x3c, "hw_device_t.close");
_Static_assert(offsetof(audio_hw_device_t, open_output_stream) == 0x6c, "open_output_stream");
_Static_assert(offsetof(audio_hw_device_t, close_output_stream) == 0x70, "close_output_stream");
_Static_assert(offsetof(audio_hw_device_t, open_input_stream) == 0x74, "open_input_stream");
_Static_assert(offsetof(audio_hw_device_t, close_input_stream) == 0x78, "close_input_stream");
_Static_assert(offsetof(audio_hw_device_t, get_microphones) == 0x7c, "get_microphones");
_Static_assert(offsetof(audio_hw_device_t, dump) == 0x80, "dump");
_Static_assert(offsetof(audio_hw_device_t, set_master_mute) == 0x84, "set_master_mute");
_Static_assert(offsetof(audio_hw_device_t, get_master_mute) == 0x88, "get_master_mute");
_Static_assert(offsetof(audio_stream_out_t, write) == 0x40, "out.write");
_Static_assert(offsetof(audio_stream_out_t, get_presentation_position) == 0x60, "out.get_pres_pos");
_Static_assert(offsetof(audio_stream_in_t, read) == 0x3c, "in.read");

/* ---------------- Stream instances ---------------- */

typedef struct {
    audio_stream_out_t stream;
    pthread_mutex_t mu;
    uint32_t sample_rate;
    int sock_fd;
    int64_t last_conn_attempt_ns;
    int pacing_active;
    int64_t pace_origin_ns;
    int64_t last_write_end_ns;
    uint64_t paced_frames;
    uint64_t total_frames;
    /* Phase-continuous linear stereo resampler (48000 -> 44100 Hz) */
    int has_prev;
    int16_t prev_l;
    int16_t prev_r;
    double phase; /* fractional input frame offset relative to current chunk */
    uint8_t tx_pkt[ALT_PROTO_HDR_BYTES + ALT_MAX_PAYLOAD_BYTES];
} submix_out_t;

typedef struct {
    audio_stream_in_t stream;
    uint32_t sample_rate;
} submix_in_t;

typedef struct {
    audio_hw_device_t dev;
    int mic_mute;
} submix_hw_dev_t;

static int64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static void sleep_until_ns(int64_t target_ns) {
    struct timespec ts;
    ts.tv_sec  = (time_t)(target_ns / 1000000000LL);
    ts.tv_nsec = (long)(target_ns % 1000000000LL);
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL) == EINTR) {
    }
}

static int send_all_nb(int fd, const uint8_t *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, buf + sent, len - sent, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return -1;
        }
        sent += (size_t)n;
    }
    return 0;
}

static void close_sock_locked(submix_out_t *out) {
    if (out->sock_fd >= 0) {
        close(out->sock_fd);
        out->sock_fd = -1;
    }
}

static void ensure_sock_locked(submix_out_t *out, int64_t now_ns) {
    if (out->sock_fd >= 0) return;
    if (now_ns - out->last_conn_attempt_ns < 500000000LL) return; /* retry at most 2 Hz */
    out->last_conn_attempt_ns = now_ns;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return;

    struct timeval tv;
    tv.tv_sec = 0;
    tv.tv_usec = 50000; /* 50 ms write timeout so AudioFlinger never blocks */
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t nlen = strlen(STINGER_ALT_SOCKET_NAME);
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, STINGER_ALT_SOCKET_NAME, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);

    if (connect(fd, (struct sockaddr *)&addr, alen) < 0) {
        close(fd);
        return;
    }
    out->sock_fd = fd;
    ALOGI("Connected r_submix output tap -> @%s (fd=%d)", STINGER_ALT_SOCKET_NAME, fd);
}

/* Phase-continuous stereo PCM16 resampler (src_rate -> SUBMIX_OUT_RATE_HZ = 44100 Hz).
 * Writes resampled bytes into dst_pcm (capacity max_dst_bytes) and returns bytes produced. */
static uint32_t resample_stereo_48k_to_44k1(
    submix_out_t *out,
    const int16_t *src,
    uint32_t src_frames,
    uint8_t *dst_pcm,
    uint32_t max_dst_bytes
) {
    if (src_frames == 0u) return 0u;
    if (out->sample_rate == SUBMIX_OUT_RATE_HZ) {
        uint32_t bytes = src_frames * SUBMIX_FRAME_BYTES;
        if (bytes > max_dst_bytes) bytes = max_dst_bytes & ~3u;
        memcpy(dst_pcm, src, bytes);
        return bytes;
    }

    const double step = (double)out->sample_rate / (double)SUBMIX_OUT_RATE_HZ; /* 48000/44100 = 1.08843537... */
    const uint32_t max_out_frames = max_dst_bytes / SUBMIX_FRAME_BYTES;
    uint32_t out_frames = 0u;
    double pos = out->phase;

    while (pos < (double)src_frames && out_frames < max_out_frames) {
        int idx0 = (int)floor(pos);
        double frac = pos - (double)idx0;
        int16_t l0, r0, l1, r1;

        if (idx0 < 0) {
            l0 = out->has_prev ? out->prev_l : src[0];
            r0 = out->has_prev ? out->prev_r : src[1];
            l1 = src[0];
            r1 = src[1];
        } else {
            uint32_t u0 = (uint32_t)idx0;
            uint32_t u1 = (u0 + 1u < src_frames) ? (u0 + 1u) : (src_frames - 1u);
            l0 = src[u0 * 2u + 0u];
            r0 = src[u0 * 2u + 1u];
            l1 = src[u1 * 2u + 0u];
            r1 = src[u1 * 2u + 1u];
        }

        double fl = (double)l0 + ((double)l1 - (double)l0) * frac;
        double fr = (double)r0 + ((double)r1 - (double)r0) * frac;
        if (fl > 32767.0) fl = 32767.0; else if (fl < -32768.0) fl = -32768.0;
        if (fr > 32767.0) fr = 32767.0; else if (fr < -32768.0) fr = -32768.0;

        int16_t sl = (int16_t)lrint(fl);
        int16_t sr = (int16_t)lrint(fr);
        uint32_t o = out_frames * 4u;
        dst_pcm[o + 0u] = (uint8_t)((uint16_t)sl & 0xFFu);
        dst_pcm[o + 1u] = (uint8_t)(((uint16_t)sl >> 8) & 0xFFu);
        dst_pcm[o + 2u] = (uint8_t)((uint16_t)sr & 0xFFu);
        dst_pcm[o + 3u] = (uint8_t)(((uint16_t)sr >> 8) & 0xFFu);

        out_frames++;
        pos += step;
    }

    out->prev_l = src[(src_frames - 1u) * 2u + 0u];
    out->prev_r = src[(src_frames - 1u) * 2u + 1u];
    out->has_prev = 1;
    out->phase = pos - (double)src_frames;
    return out_frames * SUBMIX_FRAME_BYTES;
}

/* ---------------- audio_stream_out implementation ---------------- */

static uint32_t out_get_sample_rate(const struct audio_stream *s) {
    return ((const submix_out_t *)s)->sample_rate;
}
static int out_set_sample_rate(struct audio_stream *s, uint32_t rate) {
    (void)s; (void)rate; return -ENOSYS;
}
static size_t out_get_buffer_size(const struct audio_stream *s) {
    (void)s; return SUBMIX_BUFFER_BYTES;
}
static uint32_t out_get_channels(const struct audio_stream *s) {
    (void)s; return AUDIO_CHANNEL_OUT_STEREO;
}
static uint32_t out_get_format(const struct audio_stream *s) {
    (void)s; return AUDIO_FORMAT_PCM_16_BIT;
}
static int out_set_format(struct audio_stream *s, uint32_t fmt) {
    (void)s; (void)fmt; return -ENOSYS;
}
static int out_dump(const struct audio_stream *s, int fd) {
    (void)s; (void)fd; return 0;
}
static uint32_t out_get_device(const struct audio_stream *s) {
    (void)s; return AUDIO_DEVICE_OUT_R_SUBMIX;
}
static int out_set_device(struct audio_stream *s, uint32_t dev) {
    (void)s; (void)dev; return 0;
}
static int out_set_parameters(struct audio_stream *s, const char *kv) {
    (void)s; (void)kv; return 0;
}
static char *out_get_parameters(const struct audio_stream *s, const char *keys) {
    (void)s; (void)keys; return strdup("");
}
static int out_add_effect(const struct audio_stream *s, void *e) {
    (void)s; (void)e; return 0;
}
static int out_remove_effect(const struct audio_stream *s, void *e) {
    (void)s; (void)e; return 0;
}
static uint32_t out_get_latency(const struct audio_stream_out *s) {
    (void)s; return 20U;
}
static int out_set_volume(struct audio_stream_out *s, float l, float r) {
    (void)s; (void)l; (void)r; return -ENOSYS;
}
static int out_get_render_position(const struct audio_stream_out *s, uint32_t *dsp) {
    const submix_out_t *out = (const submix_out_t *)s;
    uint64_t tf = __atomic_load_n(&out->total_frames, __ATOMIC_RELAXED);
    if (dsp) *dsp = (uint32_t)(tf & 0xFFFFFFFFULL);
    return 0;
}
static int out_get_next_write_timestamp(const struct audio_stream_out *s, int64_t *ts) {
    (void)s; (void)ts; return -ENOSYS;
}
static int out_get_presentation_position(const struct audio_stream_out *s,
                                         uint64_t *frames, struct timespec *ts) {
    const submix_out_t *out = (const submix_out_t *)s;
    if (frames) *frames = __atomic_load_n(&out->total_frames, __ATOMIC_RELAXED);
    if (ts) clock_gettime(CLOCK_MONOTONIC, ts);
    return 0;
}

static int out_standby(struct audio_stream *s) {
    submix_out_t *out = (submix_out_t *)s;
    pthread_mutex_lock(&out->mu);
    out->pacing_active = 0;
    out->last_write_end_ns = 0;
    out->paced_frames = 0;
    out->has_prev = 0;
    out->phase = 0.0;
    pthread_mutex_unlock(&out->mu);
    return 0;
}

static ssize_t out_write(struct audio_stream_out *s, const void *buffer, size_t bytes) {
    submix_out_t *out = (submix_out_t *)s;
    if (!buffer || bytes == 0u) return 0;

    uint32_t in_frames = (uint32_t)(bytes / SUBMIX_FRAME_BYTES);
    int64_t now = mono_ns();
    int64_t target_ns = 0;

    pthread_mutex_lock(&out->mu);
    ensure_sock_locked(out, now);

    /* Re-anchor pacing immediately if AudioFlinger paused >25 ms between overlapping/preempted
     * AudioTracks so we never fast-forward/drain the next AudioTrack buffer during catch-up. */
    if (!out->pacing_active ||
        (out->last_write_end_ns > 0 && (now - out->last_write_end_ns) > SUBMIX_GAP_RESYNC_NS)) {
        out->pacing_active = 1;
        out->pace_origin_ns = now;
        out->paced_frames = 0;
        out->has_prev = 0;
        out->phase = 0.0;
    }

    if (out->sock_fd >= 0 && in_frames > 0u) {
        const uint8_t *src_bytes = (const uint8_t *)buffer;
        uint32_t rem_frames = in_frames;
        while (rem_frames > 0u) {
            /* Slice large AudioFlinger buffers into <=480-frame (10 ms) SALT packets */
            uint32_t slice = (rem_frames > SUBMIX_BUFFER_FRAMES) ? SUBMIX_BUFFER_FRAMES : rem_frames;
            uint32_t out_bytes = resample_stereo_48k_to_44k1(
                out, (const int16_t *)src_bytes, slice,
                out->tx_pkt + ALT_PROTO_HDR_BYTES, ALT_MAX_PAYLOAD_BYTES);
            if (out_bytes > 0u) {
                alt_proto_hdr_t hdr;
                hdr.magic         = ALT_PROTO_MAGIC;
                hdr.version       = ALT_PROTO_VERSION;
                hdr.msg_type      = ALT_MSG_PCM_FRAME;
                hdr.sample_rate   = SUBMIX_OUT_RATE_HZ;
                hdr.channels      = SUBMIX_CHANNELS;
                hdr.payload_bytes = out_bytes;
                alt_proto_pack_hdr(out->tx_pkt, &hdr);
                if (send_all_nb(out->sock_fd, out->tx_pkt, ALT_PROTO_HDR_BYTES + out_bytes) != 0) {
                    ALOGW("Lost @%s connection (%s); will reconnect", STINGER_ALT_SOCKET_NAME, strerror(errno));
                    close_sock_locked(out);
                    break;
                }
            }
            src_bytes  += (size_t)slice * SUBMIX_FRAME_BYTES;
            rem_frames -= slice;
        }
    }

    /* Drift-free CLOCK_MONOTONIC real-time pacing with 30 ms ring-buffer lead */
    out->paced_frames += in_frames;
    __atomic_add_fetch(&out->total_frames, in_frames, __ATOMIC_RELAXED);

    int64_t elapsed_audio_ns = (int64_t)((out->paced_frames * 1000000000ULL) / out->sample_rate);
    target_ns = out->pace_origin_ns + elapsed_audio_ns - SUBMIX_PREFILL_NS;
    if (now > target_ns + 100000000LL) {
        out->pace_origin_ns = now;
        out->paced_frames = in_frames;
        target_ns = 0;
    }
    pthread_mutex_unlock(&out->mu);

    if (target_ns > now) {
        sleep_until_ns(target_ns);
    }

    pthread_mutex_lock(&out->mu);
    out->last_write_end_ns = mono_ns();
    pthread_mutex_unlock(&out->mu);
    return (ssize_t)bytes;
}

/* ---------------- audio_stream_in minimal stub (validates AudioRecord init) ---------------- */

static uint32_t in_get_sample_rate(const struct audio_stream *s) {
    return ((const submix_in_t *)s)->sample_rate;
}
static int in_set_sample_rate(struct audio_stream *s, uint32_t r) { (void)s; (void)r; return -ENOSYS; }
static size_t in_get_buffer_size(const struct audio_stream *s) { (void)s; return SUBMIX_BUFFER_BYTES; }
static uint32_t in_get_channels(const struct audio_stream *s) { (void)s; return AUDIO_CHANNEL_IN_STEREO; }
static uint32_t in_get_format(const struct audio_stream *s) { (void)s; return AUDIO_FORMAT_PCM_16_BIT; }
static int in_set_format(struct audio_stream *s, uint32_t f) { (void)s; (void)f; return -ENOSYS; }
static int in_standby(struct audio_stream *s) { (void)s; return 0; }
static int in_dump(const struct audio_stream *s, int fd) { (void)s; (void)fd; return 0; }
static uint32_t in_get_device(const struct audio_stream *s) { (void)s; return AUDIO_DEVICE_IN_R_SUBMIX; }
static int in_set_device(struct audio_stream *s, uint32_t d) { (void)s; (void)d; return 0; }
static int in_set_parameters(struct audio_stream *s, const char *kv) { (void)s; (void)kv; return 0; }
static char *in_get_parameters(const struct audio_stream *s, const char *k) { (void)s; (void)k; return strdup(""); }
static int in_add_effect(const struct audio_stream *s, void *e) { (void)s; (void)e; return 0; }
static int in_remove_effect(const struct audio_stream *s, void *e) { (void)s; (void)e; return 0; }
static int in_set_gain(struct audio_stream_in *s, float g) { (void)s; (void)g; return 0; }
static uint32_t in_get_frames_lost(struct audio_stream_in *s) { (void)s; return 0; }
static ssize_t in_read(struct audio_stream_in *s, void *buf, size_t bytes) {
    (void)s;
    if (buf && bytes > 0u) memset(buf, 0, bytes);
    usleep(10000);
    return (ssize_t)bytes;
}

/* ---------------- audio_hw_device implementation ---------------- */

static uint32_t adev_get_supported_devices(const struct audio_hw_device *dev) {
    (void)dev;
    return AUDIO_DEVICE_OUT_R_SUBMIX | AUDIO_DEVICE_OUT_BUS | AUDIO_DEVICE_IN_R_SUBMIX;
}
static int adev_init_check(const struct audio_hw_device *dev) { (void)dev; return 0; }
static int adev_set_voice_volume(struct audio_hw_device *dev, float v) { (void)dev; (void)v; return -ENOSYS; }
static int adev_set_master_volume(struct audio_hw_device *dev, float v) { (void)dev; (void)v; return -ENOSYS; }
static int adev_get_master_volume(struct audio_hw_device *dev, float *v) { (void)dev; (void)v; return -ENOSYS; }
static int adev_set_mode(struct audio_hw_device *dev, int mode) { (void)dev; (void)mode; return 0; }
static int adev_set_mic_mute(struct audio_hw_device *dev, int state) {
    ((submix_hw_dev_t *)dev)->mic_mute = state;
    return 0;
}
static int adev_get_mic_mute(const struct audio_hw_device *dev, int *state) {
    if (state) *state = ((const submix_hw_dev_t *)dev)->mic_mute;
    return 0;
}
static int adev_set_parameters(struct audio_hw_device *dev, const char *kv) { (void)dev; (void)kv; return 0; }
static char *adev_get_parameters(const struct audio_hw_device *dev, const char *k) { (void)dev; (void)k; return strdup(""); }
static size_t adev_get_input_buffer_size(const struct audio_hw_device *dev, const audio_config_t *cfg) {
    (void)dev; (void)cfg;
    return SUBMIX_BUFFER_BYTES;
}

static int adev_open_output_stream(
    struct audio_hw_device *dev,
    int handle,
    uint32_t devices,
    uint32_t flags,
    audio_config_t *config,
    struct audio_stream_out **stream_out,
    const char *address
) {
    (void)dev; (void)handle; (void)devices; (void)flags;
    if (!stream_out) return -EINVAL;

    submix_out_t *out = (submix_out_t *)calloc(1, sizeof(submix_out_t));
    if (!out) return -ENOMEM;

    pthread_mutex_init(&out->mu, NULL);
    out->sock_fd = -1;
    out->sample_rate = (config && config->sample_rate > 0u) ? config->sample_rate : SUBMIX_IN_RATE_HZ;
    if (config) {
        if (config->sample_rate == 0u)  config->sample_rate  = SUBMIX_IN_RATE_HZ;
        if (config->channel_mask == 0u) config->channel_mask = AUDIO_CHANNEL_OUT_STEREO;
        if (config->format == 0u)       config->format       = AUDIO_FORMAT_PCM_16_BIT;
    }

    out->stream.common.get_sample_rate     = out_get_sample_rate;
    out->stream.common.set_sample_rate     = out_set_sample_rate;
    out->stream.common.get_buffer_size     = out_get_buffer_size;
    out->stream.common.get_channels        = out_get_channels;
    out->stream.common.get_format          = out_get_format;
    out->stream.common.set_format          = out_set_format;
    out->stream.common.standby             = out_standby;
    out->stream.common.dump                = out_dump;
    out->stream.common.get_device          = out_get_device;
    out->stream.common.set_device          = out_set_device;
    out->stream.common.set_parameters      = out_set_parameters;
    out->stream.common.get_parameters      = out_get_parameters;
    out->stream.common.add_audio_effect    = out_add_effect;
    out->stream.common.remove_audio_effect = out_remove_effect;
    out->stream.get_latency                = out_get_latency;
    out->stream.set_volume                 = out_set_volume;
    out->stream.write                      = out_write;
    out->stream.get_render_position        = out_get_render_position;
    out->stream.get_next_write_timestamp   = out_get_next_write_timestamp;
    out->stream.get_presentation_position  = out_get_presentation_position;

    *stream_out = &out->stream;
    ALOGI("Opened r_submix output tap (rate=%u -> %u Hz, addr=%s)",
          out->sample_rate, SUBMIX_OUT_RATE_HZ, address ? address : "(null)");
    return 0;
}

static void adev_close_output_stream(struct audio_hw_device *dev, struct audio_stream_out *s) {
    (void)dev;
    if (!s) return;
    submix_out_t *out = (submix_out_t *)s;
    pthread_mutex_lock(&out->mu);
    if (out->sock_fd >= 0) {
        alt_proto_hdr_t hdr;
        hdr.magic         = ALT_PROTO_MAGIC;
        hdr.version       = ALT_PROTO_VERSION;
        hdr.msg_type      = ALT_MSG_FLUSH_STOP;
        hdr.sample_rate   = SUBMIX_OUT_RATE_HZ;
        hdr.channels      = SUBMIX_CHANNELS;
        hdr.payload_bytes = 0u;
        alt_proto_pack_hdr(out->tx_pkt, &hdr);
        send_all_nb(out->sock_fd, out->tx_pkt, ALT_PROTO_HDR_BYTES);
        close_sock_locked(out);
    }
    pthread_mutex_unlock(&out->mu);
    pthread_mutex_destroy(&out->mu);
    free(out);
    ALOGI("Closed r_submix output tap");
}

static int adev_open_input_stream(
    struct audio_hw_device *dev,
    int handle,
    uint32_t devices,
    audio_config_t *config,
    struct audio_stream_in **stream_in,
    uint32_t flags,
    const char *address,
    int source
) {
    (void)dev; (void)handle; (void)devices; (void)flags; (void)address; (void)source;
    if (!stream_in) return -EINVAL;

    submix_in_t *in = (submix_in_t *)calloc(1, sizeof(submix_in_t));
    if (!in) return -ENOMEM;

    in->sample_rate = (config && config->sample_rate > 0u) ? config->sample_rate : SUBMIX_IN_RATE_HZ;
    if (config) {
        if (config->sample_rate == 0u)  config->sample_rate  = SUBMIX_IN_RATE_HZ;
        if (config->channel_mask == 0u) config->channel_mask = AUDIO_CHANNEL_IN_STEREO;
        if (config->format == 0u)       config->format       = AUDIO_FORMAT_PCM_16_BIT;
    }

    in->stream.common.get_sample_rate     = in_get_sample_rate;
    in->stream.common.set_sample_rate     = in_set_sample_rate;
    in->stream.common.get_buffer_size     = in_get_buffer_size;
    in->stream.common.get_channels        = in_get_channels;
    in->stream.common.get_format          = in_get_format;
    in->stream.common.set_format          = in_set_format;
    in->stream.common.standby             = in_standby;
    in->stream.common.dump                = in_dump;
    in->stream.common.get_device          = in_get_device;
    in->stream.common.set_device          = in_set_device;
    in->stream.common.set_parameters      = in_set_parameters;
    in->stream.common.get_parameters      = in_get_parameters;
    in->stream.common.add_audio_effect    = in_add_effect;
    in->stream.common.remove_audio_effect = in_remove_effect;
    in->stream.set_gain                   = in_set_gain;
    in->stream.read                       = in_read;
    in->stream.get_input_frames_lost      = in_get_frames_lost;

    *stream_in = &in->stream;
    return 0;
}

static void adev_close_input_stream(struct audio_hw_device *dev, struct audio_stream_in *in) {
    (void)dev;
    free(in);
}

static int adev_get_microphones(const struct audio_hw_device *dev, void *mic_array, size_t *mic_count) {
    (void)dev;
    (void)mic_array;
    if (mic_count) *mic_count = 0;
    return -ENOSYS;
}

static int adev_dump(const struct audio_hw_device *dev, int fd) {
    (void)dev;
    if (fd >= 0) {
        static const char msg[] = "StingerRSubmixTap HAL v2.0 (active @stinger_nav_alt)\n";
        ssize_t ignored = write(fd, msg, sizeof(msg) - 1u);
        (void)ignored;
    }
    return 0;
}

static int adev_set_master_mute(struct audio_hw_device *dev, int mute) {
    (void)dev; (void)mute; return -ENOSYS;
}

static int adev_get_master_mute(const struct audio_hw_device *dev, int *mute) {
    (void)dev; (void)mute; return -ENOSYS;
}

static int adev_close(struct hw_device_t *device) {
    free(device);
    return 0;
}

static int submix_module_open(const struct hw_module_t *module, const char *id,
                              struct hw_device_t **device) {
    if (!id || strcmp(id, "audio_hw_if") != 0 || !device) return -EINVAL;

    submix_hw_dev_t *hdev = (submix_hw_dev_t *)calloc(1, sizeof(submix_hw_dev_t));
    if (!hdev) return -ENOMEM;

    hdev->dev.common.tag     = HARDWARE_DEVICE_TAG;
    hdev->dev.common.version = AUDIO_DEVICE_API_VER_2_0;
    hdev->dev.common.module  = (struct hw_module_t *)module;
    hdev->dev.common.close   = adev_close;

    hdev->dev.get_supported_devices = adev_get_supported_devices;
    hdev->dev.init_check            = adev_init_check;
    hdev->dev.set_voice_volume      = adev_set_voice_volume;
    hdev->dev.set_master_volume     = adev_set_master_volume;
    hdev->dev.get_master_volume     = adev_get_master_volume;
    hdev->dev.set_mode              = adev_set_mode;
    hdev->dev.set_mic_mute          = adev_set_mic_mute;
    hdev->dev.get_mic_mute          = adev_get_mic_mute;
    hdev->dev.set_parameters        = adev_set_parameters;
    hdev->dev.get_parameters        = adev_get_parameters;
    hdev->dev.get_input_buffer_size = adev_get_input_buffer_size;
    hdev->dev.open_output_stream    = adev_open_output_stream;
    hdev->dev.close_output_stream   = adev_close_output_stream;
    hdev->dev.open_input_stream     = adev_open_input_stream;
    hdev->dev.close_input_stream    = adev_close_input_stream;
    hdev->dev.get_microphones       = adev_get_microphones;
    hdev->dev.dump                  = adev_dump;
    hdev->dev.set_master_mute       = adev_set_master_mute;
    hdev->dev.get_master_mute       = adev_get_master_mute;

    *device = &hdev->dev.common;
    ALOGI("StingerRSubmixTap HAL v2.0 opened (direct @%s output tap)", STINGER_ALT_SOCKET_NAME);
    return 0;
}

static struct hw_module_methods_t g_module_methods = {
    .open = submix_module_open,
};

__attribute__((visibility("default")))
hw_module_t HMI = {
    .tag                = HARDWARE_MODULE_TAG,
    .module_api_version = AUDIO_MODULE_API_VER_0_1,
    .hal_api_version    = HARDWARE_HAL_API_VER,
    .id                 = "audio",
    .name               = "Stinger CarPlay AltAudio Remote Submix Tap HAL",
    .author             = "StingerLauncher",
    .methods            = &g_module_methods,
};
