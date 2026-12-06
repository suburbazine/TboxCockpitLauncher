#ifndef STINGER_AVSYNC_MATH_H
#define STINGER_AVSYNC_MATH_H

#include <stdint.h>
#include <time.h>

#define AVSYNC_MIN_MS (-300)
#define AVSYNC_MAX_MS (1000)

typedef struct {
    uint64_t last_frames;
    int      has_last;
} avsync_stream_state_t;

static inline int32_t avsync_clamp_ms(int32_t ms) {
    if (ms < AVSYNC_MIN_MS) return AVSYNC_MIN_MS;
    if (ms > AVSYNC_MAX_MS) return AVSYNC_MAX_MS;
    return ms;
}

static inline uint32_t avsync_adjust_latency_ms(uint32_t base_ms, int32_t offset_ms) {
    int64_t total = (int64_t)base_ms + (int64_t)avsync_clamp_ms(offset_ms);
    if (total < 1) return 1U;
    if (total > 2000) return 2000U;
    return (uint32_t)total;
}

static inline void avsync_reset_state(avsync_stream_state_t *st) {
    if (!st) return;
    st->last_frames = 0;
    st->has_last = 0;
}

/*
 * Adjusts (frames, timestamp) returned by HAL get_presentation_position().
 *
 * Positive offset_ms: audio physically reaches the Kia speakers LATER than
 * Qualcomm ADSP thinks -> at real monotonic time `ts`, the frame reaching the
 * listener's ears is `frames - offset_frames` (clamped monotonic >= last_frames).
 *
 * Negative offset_ms: audio is ahead of video -> shift `ts` earlier by |offset_ms|
 * while keeping `frames` valid (<= framesWritten) and `ts <= CLOCK_MONOTONIC`.
 */
static inline void avsync_adjust_presentation(
        avsync_stream_state_t *st,
        uint32_t sample_rate,
        int32_t offset_ms,
        uint64_t *frames,
        struct timespec *ts) {
    if (!st || !frames || !ts) return;
    if (sample_rate == 0) sample_rate = 48000U;
    offset_ms = avsync_clamp_ms(offset_ms);

    uint64_t f = *frames;

    if (offset_ms > 0) {
        uint64_t off_frames = ((uint64_t)offset_ms * (uint64_t)sample_rate) / 1000ULL;
        uint64_t adj = (f > off_frames) ? (f - off_frames) : 0ULL;

        /* Detect normal live slider increase (small backward step <= 2s) and hold
         * monotonic so AudioFlinger TimestampVerifier never drops the timestamp. */
        if (st->has_last && adj < st->last_frames) {
            uint64_t back = st->last_frames - adj;
            if (back <= (uint64_t)sample_rate * 2ULL) {
                adj = st->last_frames;
            }
        }
        st->last_frames = adj;
        st->has_last = 1;
        *frames = adj;
    } else if (offset_ms < 0) {
        int64_t shift_ns = (int64_t)(-offset_ms) * 1000000LL;
        int64_t total_ns = (int64_t)ts->tv_sec * 1000000000LL + (int64_t)ts->tv_nsec;
        total_ns -= shift_ns;
        if (total_ns < 0) total_ns = 0;
        ts->tv_sec = (time_t)(total_ns / 1000000000LL);
        ts->tv_nsec = (long)(total_ns % 1000000000LL);
        st->last_frames = f;
        st->has_last = 1;
    } else {
        st->last_frames = f;
        st->has_last = 1;
    }
}

#endif /* STINGER_AVSYNC_MATH_H */
