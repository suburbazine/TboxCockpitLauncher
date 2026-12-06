/*
 * stinger_audio_avsync.c
 *
 * Thin 32-bit ARM proxy HAL for Qualcomm audio.primary.lito.so on Carlinkit Tbox Ultra.
 * Bind-mounted at /vendor/lib/hw/audio.primary.lito.so while stock HAL is bound at
 * /vendor/lib/hw/audio.primary.default.so (inside vendor linker namespace).
 *
 * Intercepts ONLY output stream get_latency() and get_presentation_position()
 * (plus standby() reset) so Android video players (YouTube, Netflix, Plex, Chrome,
 * ExoPlayer, MediaPlayer, and StingerLauncher's AV Sync Metronome) automatically align
 * video presentation to the true Kia Stinger CarPlay + Harman Kardon speaker timing.
 */

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <android/log.h>

#include "avsync_math.h"

#define LOG_TAG "stinger_avsync"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define REAL_HAL_PATH   "/vendor/lib/hw/audio.primary.default.so"
#define OFFSET_FILE     "/data/local/tmp/stinger_avsync_ms"
#define MAX_OUT_SLOTS   32

/* Minimal AOSP 32-bit hardware/hardware.h + hardware/audio.h ABI definitions
 * verified byte-for-byte against stock /vendor/lib/hw/audio.primary.lito.so. */

#define HARDWARE_MODULE_TAG  0x48574d54U /* 'TMWH' */
#define AUDIO_DEVICE_OUT_TELEPHONY_TX 0x00010000U
#define AUDIO_OUTPUT_FLAG_INCALL_MUSIC 0x00010000U

struct hw_module_t;
struct hw_device_t;
struct audio_hw_device;
struct audio_stream;
struct audio_stream_out;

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

typedef uint32_t (*fn_get_sample_rate)(const struct audio_stream *stream);
typedef int      (*fn_standby)(struct audio_stream *stream);
typedef uint32_t (*fn_get_latency)(const struct audio_stream_out *stream);
typedef int      (*fn_get_pres_pos)(const struct audio_stream_out *stream,
                                    uint64_t *frames, struct timespec *timestamp);

typedef struct audio_stream {
    fn_get_sample_rate get_sample_rate; /* 0x00 */
    void *set_sample_rate;              /* 0x04 */
    void *get_buffer_size;              /* 0x08 */
    void *get_channels;                 /* 0x0c */
    void *get_format;                   /* 0x10 */
    void *set_format;                   /* 0x14 */
    fn_standby standby;                 /* 0x18 */
    void *dump;                         /* 0x1c */
    void *get_device;                   /* 0x20 */
    void *set_device;                   /* 0x24 */
    void *set_parameters;               /* 0x28 */
    void *get_parameters;               /* 0x2c */
    void *add_audio_effect;             /* 0x30 */
    void *remove_audio_effect;          /* 0x34 */
} audio_stream_t;

typedef struct audio_stream_out {
    audio_stream_t common;              /* 0x00..0x37 */
    fn_get_latency get_latency;         /* 0x38 */
    void *set_volume;                   /* 0x3c */
    void *write;                        /* 0x40 */
    void *get_render_position;          /* 0x44 */
    void *get_next_write_timestamp;     /* 0x48 */
    void *set_callback;                 /* 0x4c */
    void *pause;                        /* 0x50 */
    void *resume;                       /* 0x54 */
    void *drain;                        /* 0x58 */
    void *flush;                        /* 0x5c */
    fn_get_pres_pos get_presentation_position; /* 0x60 */
} audio_stream_out_t;

typedef int  (*fn_open_output_stream)(struct audio_hw_device *dev,
                                      int handle,
                                      uint32_t devices,
                                      uint32_t flags,
                                      void *config,
                                      struct audio_stream_out **stream_out,
                                      const char *address);
typedef void (*fn_close_output_stream)(struct audio_hw_device *dev,
                                       struct audio_stream_out *stream_out);

typedef struct audio_hw_device {
    hw_device_t common;                 /* 0x00..0x3f */
    void *get_supported_devices;        /* 0x40 */
    void *init_check;                   /* 0x44 */
    void *set_voice_volume;             /* 0x48 */
    void *set_master_volume;            /* 0x4c */
    void *get_master_volume;            /* 0x50 */
    void *set_mode;                     /* 0x54 */
    void *set_mic_mute;                 /* 0x58 */
    void *get_mic_mute;                 /* 0x5c */
    void *set_parameters;               /* 0x60 */
    void *get_parameters;               /* 0x64 */
    void *get_input_buffer_size;        /* 0x68 */
    fn_open_output_stream open_output_stream;   /* 0x6c */
    fn_close_output_stream close_output_stream; /* 0x70 */
} audio_hw_device_t;

/* Compile-time ABI guards verified against stock /vendor/lib/hw/audio.primary.lito.so */
_Static_assert(sizeof(hw_module_t) == 128, "hw_module_t size mismatch");
_Static_assert(offsetof(hw_module_t, methods) == 0x14, "hw_module_t.methods offset");
_Static_assert(offsetof(audio_hw_device_t, common.close) == 0x3c, "hw_device_t.close offset");
_Static_assert(offsetof(audio_hw_device_t, open_output_stream) == 0x6c, "open_output_stream offset");
_Static_assert(offsetof(audio_hw_device_t, close_output_stream) == 0x70, "close_output_stream offset");
_Static_assert(offsetof(audio_stream_out_t, common.standby) == 0x18, "standby offset");
_Static_assert(offsetof(audio_stream_out_t, get_latency) == 0x38, "get_latency offset");
_Static_assert(offsetof(audio_stream_out_t, get_presentation_position) == 0x60, "get_pres_pos offset");

typedef struct {
    struct audio_stream_out *stream;
    fn_get_latency orig_get_latency;
    fn_get_pres_pos orig_get_pres_pos;
    fn_standby orig_standby;
    uint32_t sample_rate;
    avsync_stream_state_t state;
} out_slot_t;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static void *g_real_dl = NULL;
static const hw_module_t *g_real_hmi = NULL;
static fn_open_output_stream g_orig_open_out = NULL;
static fn_close_output_stream g_orig_close_out = NULL;
static out_slot_t g_slots[MAX_OUT_SLOTS];

/* Cached AV-sync offset reader (stat-gated every 50 ms for ~0% overhead) */
static int32_t g_cached_offset_ms = 0;
static int64_t g_last_check_ms = 0;
static time_t  g_last_mtime = 0;
static long    g_last_mtime_ns = 0;

static int64_t now_mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

static int32_t get_avsync_offset_ms(void) {
    int64_t now = now_mono_ms();
    pthread_mutex_lock(&g_lock);
    if (now - g_last_check_ms < 50LL) {
        int32_t v = g_cached_offset_ms;
        pthread_mutex_unlock(&g_lock);
        return v;
    }
    g_last_check_ms = now;

    struct stat st;
    if (stat(OFFSET_FILE, &st) == 0) {
        if (st.st_mtim.tv_sec != g_last_mtime || st.st_mtim.tv_nsec != g_last_mtime_ns) {
            int fd = open(OFFSET_FILE, O_RDONLY | O_CLOEXEC);
            if (fd >= 0) {
                char buf[32];
                ssize_t n = read(fd, buf, sizeof(buf) - 1);
                close(fd);
                if (n > 0) {
                    buf[n] = '\0';
                    int32_t val = avsync_clamp_ms((int32_t)strtol(buf, NULL, 10));
                    if (val != g_cached_offset_ms) {
                        ALOGI("AV sync offset updated: %d ms -> %d ms", g_cached_offset_ms, val);
                        g_cached_offset_ms = val;
                    }
                    g_last_mtime = st.st_mtim.tv_sec;
                    g_last_mtime_ns = st.st_mtim.tv_nsec;
                }
            }
        }
    }
    int32_t v = g_cached_offset_ms;
    pthread_mutex_unlock(&g_lock);
    return v;
}

static out_slot_t *find_slot_locked(const struct audio_stream_out *s) {
    for (int i = 0; i < MAX_OUT_SLOTS; i++) {
        if (g_slots[i].stream == s) return &g_slots[i];
    }
    return NULL;
}

static uint32_t proxy_get_latency(const struct audio_stream_out *stream) {
    fn_get_latency orig = NULL;
    pthread_mutex_lock(&g_lock);
    out_slot_t *slot = find_slot_locked(stream);
    if (slot) orig = slot->orig_get_latency;
    pthread_mutex_unlock(&g_lock);

    uint32_t base = orig ? orig(stream) : 20U;
    int32_t off = get_avsync_offset_ms();
    return avsync_adjust_latency_ms(base, off);
}

static int proxy_get_pres_pos(const struct audio_stream_out *stream,
                              uint64_t *frames, struct timespec *timestamp) {
    fn_get_pres_pos orig = NULL;
    uint32_t sr = 48000U;
    pthread_mutex_lock(&g_lock);
    out_slot_t *slot = find_slot_locked(stream);
    if (slot) {
        orig = slot->orig_get_pres_pos;
        sr = slot->sample_rate;
    }
    pthread_mutex_unlock(&g_lock);

    if (!orig) return -ENOSYS;
    int ret = orig(stream, frames, timestamp);
    if (ret == 0 && frames && timestamp) {
        int32_t off = get_avsync_offset_ms();
        pthread_mutex_lock(&g_lock);
        slot = find_slot_locked(stream);
        if (slot) {
            avsync_adjust_presentation(&slot->state, sr, off, frames, timestamp);
        }
        pthread_mutex_unlock(&g_lock);
    }
    return ret;
}

static int proxy_standby(struct audio_stream *stream) {
    fn_standby orig = NULL;
    pthread_mutex_lock(&g_lock);
    out_slot_t *slot = find_slot_locked((const struct audio_stream_out *)stream);
    if (slot) {
        orig = slot->orig_standby;
        avsync_reset_state(&slot->state);
    }
    pthread_mutex_unlock(&g_lock);
    return orig ? orig(stream) : 0;
}

static int proxy_open_output_stream(struct audio_hw_device *dev,
                                    int handle,
                                    uint32_t devices,
                                    uint32_t flags,
                                    void *config,
                                    struct audio_stream_out **stream_out,
                                    const char *address) {
    int ret = g_orig_open_out(dev, handle, devices, flags, config, stream_out, address);
    if (ret != 0 || !stream_out || !*stream_out) return ret;

    /* Leave telephony / incall streams untouched */
    if ((devices & AUDIO_DEVICE_OUT_TELEPHONY_TX) || (flags & AUDIO_OUTPUT_FLAG_INCALL_MUSIC)) {
        return ret;
    }

    struct audio_stream_out *s = *stream_out;
    uint32_t sr = (s->common.get_sample_rate) ? s->common.get_sample_rate(&s->common) : 48000U;
    if (sr == 0) sr = 48000U;

    pthread_mutex_lock(&g_lock);
    out_slot_t *slot = find_slot_locked(s);
    if (!slot) {
        for (int i = 0; i < MAX_OUT_SLOTS; i++) {
            if (g_slots[i].stream == NULL) {
                slot = &g_slots[i];
                break;
            }
        }
    }
    if (slot) {
        slot->stream = s;
        slot->orig_get_latency = s->get_latency;
        slot->orig_get_pres_pos = s->get_presentation_position;
        slot->orig_standby = s->common.standby;
        slot->sample_rate = sr;
        avsync_reset_state(&slot->state);

        if (s->get_latency) s->get_latency = proxy_get_latency;
        if (s->get_presentation_position) s->get_presentation_position = proxy_get_pres_pos;
        if (s->common.standby) s->common.standby = proxy_standby;
        ALOGI("Wrapped output stream handle=%d flags=0x%x sr=%u (offset=%d ms)",
              handle, flags, sr, g_cached_offset_ms);
    }
    pthread_mutex_unlock(&g_lock);
    return ret;
}

static void proxy_close_output_stream(struct audio_hw_device *dev,
                                      struct audio_stream_out *stream_out) {
    if (stream_out) {
        pthread_mutex_lock(&g_lock);
        out_slot_t *slot = find_slot_locked(stream_out);
        if (slot) {
            stream_out->get_latency = slot->orig_get_latency;
            stream_out->get_presentation_position = slot->orig_get_pres_pos;
            stream_out->common.standby = slot->orig_standby;
            memset(slot, 0, sizeof(*slot));
        }
        pthread_mutex_unlock(&g_lock);
    }
    g_orig_close_out(dev, stream_out);
}

extern hw_module_t HMI;

static int proxy_module_open(const struct hw_module_t *module,
                             const char *id,
                             struct hw_device_t **device) {
    pthread_mutex_lock(&g_lock);
    if (!g_real_dl) {
        g_real_dl = dlopen(REAL_HAL_PATH, RTLD_NOW);
        if (!g_real_dl) {
            ALOGE("dlopen(%s) failed: %s", REAL_HAL_PATH, dlerror());
            pthread_mutex_unlock(&g_lock);
            return -ENOENT;
        }
        g_real_hmi = (const hw_module_t *)dlsym(g_real_dl, "HMI");
        if (!g_real_hmi || g_real_hmi == &HMI || g_real_hmi == module ||
            !g_real_hmi->methods || !g_real_hmi->methods->open) {
            ALOGE("dlsym(HMI) invalid or recursive in %s (real=%p self=%p)", REAL_HAL_PATH, g_real_hmi, &HMI);
            pthread_mutex_unlock(&g_lock);
            return -ELOOP;
        }
        ALOGI("Loaded stock HAL %s (%s)", REAL_HAL_PATH, g_real_hmi->name ? g_real_hmi->name : "?");
    }
    const hw_module_t *real_hmi = g_real_hmi;
    pthread_mutex_unlock(&g_lock);

    /* Prime offset cache immediately on HAL open */
    (void)get_avsync_offset_ms();

    int ret = real_hmi->methods->open(real_hmi, id, device);
    if (ret != 0 || !device || !*device) return ret;

    audio_hw_device_t *adev = (audio_hw_device_t *)(*device);
    pthread_mutex_lock(&g_lock);
    if (adev->open_output_stream && adev->open_output_stream != proxy_open_output_stream) {
        g_orig_open_out = adev->open_output_stream;
        adev->open_output_stream = proxy_open_output_stream;
    }
    if (adev->close_output_stream && adev->close_output_stream != proxy_close_output_stream) {
        g_orig_close_out = adev->close_output_stream;
        adev->close_output_stream = proxy_close_output_stream;
    }
    pthread_mutex_unlock(&g_lock);

    ALOGI("AV-sync HAL proxy active (initial offset=%d ms)", g_cached_offset_ms);
    return 0;
}

static hw_module_methods_t g_proxy_methods = {
    .open = proxy_module_open,
};

__attribute__((visibility("default")))
hw_module_t HMI = {
    .tag = HARDWARE_MODULE_TAG,
    .module_api_version = 0x0001,
    .hal_api_version = 0x0100,
    .id = "audio",
    .name = "Stinger AV-Sync Proxy Audio HAL",
    .author = "Xtremission",
    .methods = &g_proxy_methods,
    .dso = NULL,
};
