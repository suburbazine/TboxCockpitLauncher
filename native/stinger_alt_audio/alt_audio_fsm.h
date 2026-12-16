#ifndef STINGER_ALT_AUDIO_FSM_H
#define STINGER_ALT_AUDIO_FSM_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include "alt_audio_proto.h"

/*
 * Pure-C, host-testable state machine governing CarPlay AltAudio (streamType=101)
 * stream open/close, pre-roll attack preservation, silence holdoff, and guaranteed
 * 1:1 duck/unduck pairing.
 */

#define ALT_MODE_DISABLED   0
#define ALT_MODE_DRYRUN     1
#define ALT_MODE_LIVE       2

#define ALT_STATE_IDLE      0
#define ALT_STATE_ACTIVE    1

#define ALT_PREROLL_SLOTS        2u    /* 20 ms pre-roll ring */
#define ALT_WARMUP_FRAMES        3u    /* 30 ms leading silence so Kia AltAudio gate settles cleanly */
#define ALT_MAX_PRIME_FRAMES     2u    /* <=20 ms synchronous prime (strictly inside 32 ms CarPlay AltAudio latency) */
#define ALT_MAX_CONSEC_PUSH_ERRS 10u   /* Auto-close wedged handle after 100 ms of consecutive push errors */
#define ALT_DEFAULT_PEAK_TH      8u    /* > 8 LSB (~ -72 dBFS) counts as active audio */
#define ALT_DEFAULT_HOLDOFF      450u  /* ms of silence before closing AltAudio */
#define ALT_DUCK_MS              180.0
#define ALT_UNDUCK_MS            250.0

typedef struct {
    void *(*start_alt)(void *user_ctx, uint32_t sample_rate, uint16_t channels);
    void  (*stop_alt)(void *user_ctx, void *alt_handle);
    int   (*push_frame)(void *user_ctx, void *alt_handle, const uint8_t *pcm, uint32_t bytes);
    void  (*duck)(void *user_ctx, double duration_ms);
    void  (*unduck)(void *user_ctx, double duration_ms);
    void  (*on_dryrun_activity)(void *user_ctx, uint32_t peak_abs, uint32_t bytes);
} alt_fsm_ops_t;

typedef struct {
    int      mode;              /* ALT_MODE_DISABLED / DRYRUN / LIVE */
    int      duck_enabled;      /* 0 or 1 */
    int      session_ready;     /* 1 when CarPlay session is connected */
    uint32_t peak_threshold;    /* LSB threshold */
    uint32_t holdoff_ms;        /* silence holdoff before stopping AltAudio */
    uint32_t warmup_frames;     /* number of silent 10ms warmup frames on start */
} alt_fsm_cfg_t;

typedef struct {
    alt_fsm_cfg_t cfg;
    alt_fsm_ops_t ops;
    void         *user_ctx;

    int      state;             /* ALT_STATE_IDLE or ALT_STATE_ACTIVE */
    void    *alt_handle;
    int      is_ducked;
    uint32_t silent_ms;
    uint32_t active_rate;
    uint16_t active_channels;

    /* Circular pre-roll buffer of recent silent/attack PCM frames */
    uint8_t  preroll[ALT_PREROLL_SLOTS][ALT_FRAME_BYTES];
    uint16_t preroll_len[ALT_PREROLL_SLOTS];
    uint32_t preroll_head;
    uint32_t preroll_count;

    /* Telemetry counters */
    uint64_t total_opens;
    uint64_t total_closes;
    uint64_t total_frames_pushed;
    uint64_t total_dryrun_frames;
    uint64_t total_ducks;
    uint64_t total_unducks;
    uint64_t total_start_failures;
    uint64_t total_push_errors;
    uint64_t total_error_resets;
    uint32_t consec_push_errors;
    int      last_push_rc;
} alt_fsm_t;

static inline uint32_t alt_pcm16_peak_abs(const uint8_t *pcm, uint32_t bytes) {
    if (!pcm || bytes < 2u) return 0u;
    uint32_t peak = 0u;
    uint32_t count = bytes / 2u;
    for (uint32_t i = 0u; i < count; ++i) {
        int16_t s = (int16_t)((uint16_t)pcm[i * 2u] | ((uint16_t)pcm[i * 2u + 1u] << 8));
        uint32_t a = (s < 0) ? (uint32_t)(-(int32_t)s) : (uint32_t)s;
        if (a > peak) peak = a;
    }
    return peak;
}

static inline uint32_t alt_bytes_to_ms(uint32_t bytes, uint32_t rate_hz, uint16_t channels) {
    if (rate_hz == 0u || channels == 0u) return ALT_FRAME_MS;
    uint64_t frames = (uint64_t)bytes / (uint64_t)(channels * 2u);
    uint64_t ms = (frames * 1000ull + (uint64_t)rate_hz / 2ull) / (uint64_t)rate_hz;
    return (ms == 0ull) ? 1u : (uint32_t)ms;
}

/*
 * Single-owner streamType=101 (CarPlay AltAudio, audioType=3) arbitration guards.
 *
 * Kia Gen5 (CK19) and libSdBridge.so allow AT MOST ONE concurrent streamType=101
 * session. When no Media is playing, SudingMediaFocusControl switches
 * suding.rplay.audio=4 (Navigation) and sdCarplaySvc opens a native 48 kHz type=3
 * stream carrying loopback silence (because NavAudioBridgeMain already rerouted
 * USAGE_ASSISTANCE_NAVIGATION_GUIDANCE onto stinger_nav). Opening a second type=3
 * stream from StingerAltAudio corrupts sdCarplaySvc's socket fd and triggers
 * LIBUSB_ERROR_IO / Kia USB VBUS power-cycle reboots.
 *
 * Invariant: native type=3 and StingerAltAudio type=3 may NEVER be open together.
 */
static inline int alt_should_suppress_native_alt(int mode, int fsm_state) {
    return (mode == ALT_MODE_LIVE || fsm_state == ALT_STATE_ACTIVE) ? 1 : 0;
}

static inline int alt_can_open_shim_alt(int native_alt_active) {
    return native_alt_active ? 0 : 1;
}

static inline void alt_fsm_clear_preroll(alt_fsm_t *f) {
    f->preroll_head = 0u;
    f->preroll_count = 0u;
    memset(f->preroll_len, 0, sizeof(f->preroll_len));
}

static inline void alt_fsm_init(alt_fsm_t *f, const alt_fsm_ops_t *ops, void *user_ctx) {
    memset(f, 0, sizeof(*f));
    if (ops) f->ops = *ops;
    f->user_ctx = user_ctx;
    f->cfg.mode = ALT_MODE_DRYRUN;
    f->cfg.duck_enabled = 0;
    f->cfg.session_ready = 0;
    f->cfg.peak_threshold = ALT_DEFAULT_PEAK_TH;
    f->cfg.holdoff_ms = ALT_DEFAULT_HOLDOFF;
    f->cfg.warmup_frames = ALT_WARMUP_FRAMES;
    f->state = ALT_STATE_IDLE;
}

static inline void alt_fsm_force_stop(alt_fsm_t *f) {
    if (!f) return;
    if (f->is_ducked) {
        if (f->ops.unduck) {
            f->ops.unduck(f->user_ctx, ALT_UNDUCK_MS);
        }
        f->is_ducked = 0;
        f->total_unducks++;
    }
    if (f->state == ALT_STATE_ACTIVE) {
        if (f->alt_handle && f->ops.stop_alt) {
            f->ops.stop_alt(f->user_ctx, f->alt_handle);
        }
        f->alt_handle = NULL;
        f->state = ALT_STATE_IDLE;
        f->silent_ms = 0u;
        f->consec_push_errors = 0u;
        f->total_closes++;
    }
    alt_fsm_clear_preroll(f);
}

/*
 * Pushes one PCM frame through ops.push_frame with error accounting and automatic
 * recovery teardown if consecutive push failures indicate a wedged CarPlay handle.
 * Returns 0 if stream remains healthy, -1 if an error reset closed the stream.
 */
static inline int alt_fsm_do_push(alt_fsm_t *f, const uint8_t *pcm, uint32_t bytes) {
    if (!f || !f->ops.push_frame || !f->alt_handle || !pcm || bytes == 0u) return 0;
    int rc = f->ops.push_frame(f->user_ctx, f->alt_handle, pcm, bytes);
    if (rc < 0) {
        f->total_push_errors++;
        f->consec_push_errors++;
        f->last_push_rc = rc;
        if (f->consec_push_errors >= ALT_MAX_CONSEC_PUSH_ERRS) {
            f->total_error_resets++;
            alt_fsm_force_stop(f);
            return -1;
        }
        return 0;
    }
    f->total_frames_pushed++;
    f->consec_push_errors = 0u;
    return 0;
}

/*
 * Opens CarPlay AltAudio (ALT_MODE_LIVE) and primes at most ALT_MAX_PRIME_FRAMES (<=20 ms)
 * synchronously so Kia's 32 ms AltAudio jitter buffer is never burst-overstuffed.
 * Caller paces any remaining silent gate-unmute ticks and the waking audio frame at 10 ms.
 * Returns 1 if transitioned to ALT_STATE_ACTIVE, 0 otherwise.
 */
static inline int alt_fsm_open_paced(
    alt_fsm_t *f,
    uint32_t sample_rate,
    uint16_t channels,
    uint32_t prime_frames,
    uint32_t frame_bytes
) {
    if (!f || f->state == ALT_STATE_ACTIVE) return 0;
    if (f->cfg.mode != ALT_MODE_LIVE || !f->cfg.session_ready) return 0;
    if (!f->ops.start_alt) return 0;

    void *h = f->ops.start_alt(f->user_ctx, sample_rate, channels);
    if (!h) {
        f->total_start_failures++;
        return 0;
    }

    f->alt_handle = h;
    f->state = ALT_STATE_ACTIVE;
    f->silent_ms = 0u;
    f->consec_push_errors = 0u;
    f->active_rate = sample_rate;
    f->active_channels = channels;
    f->total_opens++;

    if (f->cfg.duck_enabled && !f->is_ducked) {
        if (f->ops.duck) {
            f->ops.duck(f->user_ctx, ALT_DUCK_MS);
        }
        f->is_ducked = 1;
        f->total_ducks++;
    }

    alt_fsm_clear_preroll(f);

    if (prime_frames > ALT_MAX_PRIME_FRAMES) prime_frames = ALT_MAX_PRIME_FRAMES;
    if (f->ops.push_frame && prime_frames > 0u && frame_bytes > 0u) {
        uint8_t zero_frame[ALT_FRAME_BYTES];
        memset(zero_frame, 0, sizeof(zero_frame));
        uint32_t warm_bytes = (frame_bytes <= ALT_FRAME_BYTES) ? frame_bytes : ALT_FRAME_BYTES;
        for (uint32_t i = 0u; i < prime_frames; ++i) {
            if (alt_fsm_do_push(f, zero_frame, warm_bytes) < 0) {
                return 0;
            }
        }
    }
    return 1;
}

static inline void alt_fsm_update_cfg(alt_fsm_t *f, const alt_fsm_cfg_t *new_cfg) {
    if (!f || !new_cfg) return;
    alt_fsm_cfg_t sanitized = *new_cfg;
    if (sanitized.holdoff_ms < 150u) sanitized.holdoff_ms = 150u;
    if (sanitized.holdoff_ms > 2000u) sanitized.holdoff_ms = 2000u;
    if (sanitized.warmup_frames > 20u) sanitized.warmup_frames = 20u;

    int must_stop = 0;
    if (f->state == ALT_STATE_ACTIVE) {
        if (sanitized.mode != ALT_MODE_LIVE || !sanitized.session_ready) {
            must_stop = 1;
        }
    }
    f->cfg = sanitized;
    if (must_stop) {
        alt_fsm_force_stop(f);
    }
}

static inline void alt_fsm_push_preroll(alt_fsm_t *f, const uint8_t *pcm, uint32_t bytes) {
    if (bytes == 0u || bytes > ALT_FRAME_BYTES) return;
    uint32_t slot = f->preroll_head;
    memcpy(f->preroll[slot], pcm, bytes);
    f->preroll_len[slot] = (uint16_t)bytes;
    f->preroll_head = (slot + 1u) % ALT_PREROLL_SLOTS;
    if (f->preroll_count < ALT_PREROLL_SLOTS) {
        f->preroll_count++;
    }
}

static inline void alt_fsm_on_pcm(
    alt_fsm_t *f,
    const uint8_t *pcm,
    uint32_t bytes,
    uint32_t sample_rate,
    uint16_t channels
) {
    if (!f || !pcm || bytes == 0u) return;

    if (f->cfg.mode == ALT_MODE_DISABLED || !f->cfg.session_ready) {
        if (f->state == ALT_STATE_ACTIVE) {
            alt_fsm_force_stop(f);
        }
        return;
    }

    uint32_t peak = alt_pcm16_peak_abs(pcm, bytes);
    int is_active = (peak > f->cfg.peak_threshold);
    uint32_t frame_ms = alt_bytes_to_ms(bytes, sample_rate, channels);

    if (f->cfg.mode == ALT_MODE_DRYRUN) {
        if (f->state == ALT_STATE_ACTIVE) {
            alt_fsm_force_stop(f);
        }
        if (is_active) {
            f->total_dryrun_frames++;
            if (f->ops.on_dryrun_activity) {
                f->ops.on_dryrun_activity(f->user_ctx, peak, bytes);
            }
        }
        return;
    }

    /* ALT_MODE_LIVE */
    if (f->state == ALT_STATE_IDLE) {
        if (!is_active) {
            alt_fsm_push_preroll(f, pcm, bytes);
            return;
        }
        if (!f->ops.start_alt) return;
        void *h = f->ops.start_alt(f->user_ctx, sample_rate, channels);
        if (!h) {
            f->total_start_failures++;
            return;
        }

        f->alt_handle = h;
        f->state = ALT_STATE_ACTIVE;
        f->silent_ms = 0u;
        f->consec_push_errors = 0u;
        f->active_rate = sample_rate;
        f->active_channels = channels;
        f->total_opens++;

        if (f->cfg.duck_enabled && !f->is_ducked) {
            if (f->ops.duck) {
                f->ops.duck(f->user_ctx, ALT_DUCK_MS);
            }
            f->is_ducked = 1;
            f->total_ducks++;
        }

        /* Leading silent warmup frames so head-unit AltAudio gate opens click-free */
        if (f->ops.push_frame && f->cfg.warmup_frames > 0u) {
            uint8_t zero_frame[ALT_FRAME_BYTES];
            memset(zero_frame, 0, sizeof(zero_frame));
            uint32_t warm_bytes = (bytes <= ALT_FRAME_BYTES) ? bytes : ALT_FRAME_BYTES;
            for (uint32_t i = 0u; i < f->cfg.warmup_frames; ++i) {
                if (alt_fsm_do_push(f, zero_frame, warm_bytes) < 0) return;
            }
        }

        /* Flush pre-roll ring in chronological order */
        if (f->ops.push_frame && f->preroll_count > 0u) {
            uint32_t start_idx = (f->preroll_count == ALT_PREROLL_SLOTS) ? f->preroll_head : 0u;
            for (uint32_t i = 0u; i < f->preroll_count; ++i) {
                uint32_t slot = (start_idx + i) % ALT_PREROLL_SLOTS;
                if (f->preroll_len[slot] > 0u) {
                    if (alt_fsm_do_push(f, f->preroll[slot], f->preroll_len[slot]) < 0) return;
                }
            }
        }
        alt_fsm_clear_preroll(f);

        /* Push current waking frame */
        alt_fsm_do_push(f, pcm, bytes);
        return;
    }

    /* Currently ALT_STATE_ACTIVE */
    if (alt_fsm_do_push(f, pcm, bytes) < 0) {
        return;
    }

    if (is_active) {
        f->silent_ms = 0u;
    } else {
        f->silent_ms += frame_ms;
        if (f->silent_ms >= f->cfg.holdoff_ms) {
            alt_fsm_force_stop(f);
        }
    }
}

static inline void alt_fsm_on_idle_tick(alt_fsm_t *f, uint32_t elapsed_ms) {
    if (!f || f->state != ALT_STATE_ACTIVE) return;
    if (f->cfg.mode != ALT_MODE_LIVE || !f->cfg.session_ready) {
        alt_fsm_force_stop(f);
        return;
    }
    f->silent_ms += elapsed_ms;
    if (f->silent_ms >= f->cfg.holdoff_ms) {
        alt_fsm_force_stop(f);
    }
}

#endif /* STINGER_ALT_AUDIO_FSM_H */
