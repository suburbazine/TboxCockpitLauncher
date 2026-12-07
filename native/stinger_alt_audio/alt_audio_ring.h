#ifndef STINGER_ALT_AUDIO_RING_H
#define STINGER_ALT_AUDIO_RING_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>

/*
 * Pure-C, host-testable 4-byte-frame-aligned PCM16 jitter ring buffer with
 * click-free underrun silence fill for continuous real-time CarPlay AltAudio
 * (streamType=101) pacing.
 *
 * Ensures libSdBridge.so receives an unbroken 10.000 ms clock-locked stream
 * (e.g. 441 stereo frames = 1,764 B every 10 ms @ 44.1 kHz) even when Android
 * AudioFlinger pauses 30..440 ms between overlapping or preempted alerts.
 */

#define ALT_RING_CAP_BYTES       262144u /* ~1.48 s @ 44.1 kHz stereo PCM16 */
#define ALT_RING_IDLE_KEEP_MS    20u     /* Retain 20 ms pre-roll while quiet IDLE */
#define ALT_RING_IDLE_CAP_MS     500u    /* Never drop waking chimes during ~135 ms CarPlay OPEN */
#define ALT_RING_IDLE_TRIM_MS    300u
#define ALT_RING_MAX_ACTIVE_MS   600u    /* Trim backlog only if ring exceeds 600 ms */
#define ALT_RING_TRIM_TARGET_MS  250u    /* Trim target when backlog exceeds cap */
#define ALT_RING_FADE_FRAMES     64u     /* ~1.45 ms click-free edge ramp @ 44.1 kHz */

#define ALT_POP_SILENCE_FILL     0
#define ALT_POP_PARTIAL          1
#define ALT_POP_FULL             2

typedef struct {
    uint8_t  buf[ALT_RING_CAP_BYTES];
    uint32_t head;
    uint32_t len;
    uint32_t sample_rate;
    uint16_t channels;

    /* Last stereo sample emitted for click-free fade-out on gap start */
    int16_t  last_l;
    int16_t  last_r;
    int      in_gap;

    /* Telemetry */
    uint64_t total_gap_fills;
    uint64_t total_ring_drops;
} alt_pcm_ring_t;

static inline uint32_t alt_ring_frame_bytes(uint16_t channels) {
    uint32_t ch = (channels == 1u) ? 1u : 2u;
    return ch * 2u;
}

static inline uint32_t alt_ring_tick_bytes(uint32_t sample_rate, uint16_t channels) {
    uint32_t sr = (sample_rate >= 8000u && sample_rate <= 96000u) ? sample_rate : 44100u;
    uint32_t fb = alt_ring_frame_bytes(channels);
    uint32_t frames_10ms = sr / 100u;
    if (frames_10ms == 0u) frames_10ms = 441u;
    return frames_10ms * fb;
}

static inline void alt_ring_init(alt_pcm_ring_t *r, uint32_t sample_rate, uint16_t channels) {
    memset(r, 0, sizeof(*r));
    r->sample_rate = (sample_rate > 0u) ? sample_rate : 44100u;
    r->channels    = (channels == 1u || channels == 2u) ? channels : 2u;
}

static inline void alt_ring_clear(alt_pcm_ring_t *r) {
    if (!r) return;
    r->head   = 0u;
    r->len    = 0u;
    r->last_l = 0;
    r->last_r = 0;
    r->in_gap = 0;
}

static inline void alt_ring_drop_front(alt_pcm_ring_t *r, uint32_t drop_bytes) {
    if (!r || drop_bytes == 0u) return;
    if (drop_bytes >= r->len) {
        r->head = 0u;
        r->len  = 0u;
        return;
    }
    r->head = (r->head + drop_bytes) % ALT_RING_CAP_BYTES;
    r->len -= drop_bytes;
}

static inline void alt_ring_push(
    alt_pcm_ring_t *r,
    const uint8_t *pcm,
    uint32_t bytes,
    uint32_t sample_rate,
    uint16_t channels,
    int is_active_stream
) {
    if (!r || !pcm || bytes == 0u) return;
    uint32_t sr = (sample_rate > 0u) ? sample_rate : r->sample_rate;
    uint16_t ch = (channels == 1u || channels == 2u) ? channels : r->channels;
    if (sr != r->sample_rate || ch != r->channels) {
        alt_ring_clear(r);
        r->sample_rate = sr;
        r->channels    = ch;
    }

    uint32_t fb = alt_ring_frame_bytes(ch);
    bytes -= (bytes % fb);
    if (bytes == 0u) return;

    /* Clamp single gigantic push to ring capacity */
    uint32_t max_cap = ALT_RING_CAP_BYTES - (ALT_RING_CAP_BYTES % fb);
    if (bytes > max_cap) {
        pcm   += (bytes - max_cap);
        bytes  = max_cap;
        r->total_ring_drops++;
    }

    /* Make space if needed */
    if (r->len + bytes > max_cap) {
        uint32_t need_drop = (r->len + bytes) - max_cap;
        need_drop = ((need_drop + fb - 1u) / fb) * fb;
        alt_ring_drop_front(r, need_drop);
        r->total_ring_drops++;
    }

    uint32_t tail = (r->head + r->len) % ALT_RING_CAP_BYTES;
    uint32_t first = ALT_RING_CAP_BYTES - tail;
    if (first > bytes) first = bytes;
    memcpy(r->buf + tail, pcm, first);
    if (bytes > first) {
        memcpy(r->buf, pcm + first, bytes - first);
    }
    r->len += bytes;

    /* Enforce latency ceiling so stale bursts never accumulate lag, while keeping
     * ample headroom (>500 ms) so short chimes are NEVER dropped during the ~135 ms
     * CarPlay AltAudio RTSP open handshake. */
    uint32_t tick_b = alt_ring_tick_bytes(r->sample_rate, r->channels);
    uint32_t max_ms = is_active_stream ? ALT_RING_MAX_ACTIVE_MS : ALT_RING_IDLE_CAP_MS;
    uint32_t tgt_ms = is_active_stream ? ALT_RING_TRIM_TARGET_MS : ALT_RING_IDLE_TRIM_MS;
    uint32_t cap_b  = (tick_b * max_ms) / 10u;
    if (cap_b > max_cap) cap_b = max_cap;
    if (r->len > cap_b) {
        uint32_t tgt_b = (tick_b * tgt_ms) / 10u;
        if (tgt_b >= r->len) tgt_b = cap_b;
        uint32_t drop = r->len - tgt_b;
        drop -= (drop % fb);
        if (drop > 0u) {
            alt_ring_drop_front(r, drop);
            r->total_ring_drops++;
        }
    }
}

/*
 * Prepend bytes (or silence if pcm == NULL) to the front of the ring buffer.
 * Used after a paced AltAudio OPEN to queue remaining leading gate-unmute silence
 * and the waking PCM frame for exact 10 ms TX pacing without bursting >20 ms into
 * the head unit's 32 ms AltAudio jitter buffer.
 */
static inline void alt_ring_push_front(
    alt_pcm_ring_t *r,
    const uint8_t *pcm,
    uint32_t bytes
) {
    if (!r || bytes == 0u) return;
    uint32_t fb = alt_ring_frame_bytes(r->channels);
    bytes -= (bytes % fb);
    if (bytes == 0u) return;

    uint32_t max_cap = ALT_RING_CAP_BYTES - (ALT_RING_CAP_BYTES % fb);
    if (bytes > max_cap) {
        bytes = max_cap;
    }
    if (r->len + bytes > max_cap) {
        /* Trim newest tail only if ring would exceed 1.48 s physical capacity */
        uint32_t excess = (r->len + bytes) - max_cap;
        excess = ((excess + fb - 1u) / fb) * fb;
        if (excess >= r->len) {
            r->len = 0u;
            r->head = 0u;
        } else {
            r->len -= excess;
        }
        r->total_ring_drops++;
    }

    uint32_t new_head = (r->head + ALT_RING_CAP_BYTES - bytes) % ALT_RING_CAP_BYTES;
    uint32_t first = ALT_RING_CAP_BYTES - new_head;
    if (first > bytes) first = bytes;
    if (pcm) {
        memcpy(r->buf + new_head, pcm, first);
        if (bytes > first) {
            memcpy(r->buf, pcm + first, bytes - first);
        }
    } else {
        memset(r->buf + new_head, 0, first);
        if (bytes > first) {
            memset(r->buf, 0, bytes - first);
        }
    }
    r->head = new_head;
    r->len += bytes;
}

/* Retain only the most recent <= keep_bytes (frame-aligned) while IDLE */
static inline void alt_ring_trim_idle_preroll(alt_pcm_ring_t *r) {
    if (!r) return;
    uint32_t fb = alt_ring_frame_bytes(r->channels);
    uint32_t keep = (alt_ring_tick_bytes(r->sample_rate, r->channels) * ALT_RING_IDLE_KEEP_MS) / 10u;
    keep -= (keep % fb);
    if (r->len > keep) {
        alt_ring_drop_front(r, r->len - keep);
    }
}

static inline int16_t alt_rd_i16(const uint8_t *p) {
    return (int16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static inline void alt_wr_i16(uint8_t *p, int16_t v) {
    p[0] = (uint8_t)((uint16_t)v & 0xFFu);
    p[1] = (uint8_t)(((uint16_t)v >> 8) & 0xFFu);
}

/*
 * Pop exactly tick_bytes into out_pcm.
 * If fewer than tick_bytes are available, zero-fills the remainder with a short
 * linear fade-out from the last emitted sample so CarPlay AltAudio never clicks
 * or underruns during mid-session track switches / overlapping alerts.
 */
static inline int alt_ring_pop_tick(alt_pcm_ring_t *r, uint8_t *out_pcm, uint32_t tick_bytes) {
    if (!r || !out_pcm || tick_bytes == 0u) return ALT_POP_SILENCE_FILL;
    uint32_t fb = alt_ring_frame_bytes(r->channels);
    tick_bytes -= (tick_bytes % fb);
    if (tick_bytes == 0u) return ALT_POP_SILENCE_FILL;

    uint32_t take = (r->len >= tick_bytes) ? tick_bytes : r->len;
    take -= (take % fb);

    if (take > 0u) {
        uint32_t first = ALT_RING_CAP_BYTES - r->head;
        if (first > take) first = take;
        memcpy(out_pcm, r->buf + r->head, first);
        if (take > first) {
            memcpy(out_pcm + first, r->buf, take - first);
        }
        alt_ring_drop_front(r, take);

        /* Smooth ~1.4 ms fade-in when resuming from a silence gap */
        if (r->in_gap) {
            uint32_t frames = take / fb;
            uint32_t ramp = (frames < ALT_RING_FADE_FRAMES) ? frames : ALT_RING_FADE_FRAMES;
            for (uint32_t i = 0u; i < ramp; ++i) {
                int32_t num = (int32_t)i;
                int32_t den = (int32_t)ramp;
                uint32_t off = i * fb;
                int16_t l = (int16_t)((alt_rd_i16(out_pcm + off) * num) / den);
                alt_wr_i16(out_pcm + off, l);
                if (r->channels == 2u) {
                    int16_t rv = (int16_t)((alt_rd_i16(out_pcm + off + 2u) * num) / den);
                    alt_wr_i16(out_pcm + off + 2u, rv);
                }
            }
        }

        /* Save last real sample for potential fade-out */
        uint32_t last_off = take - fb;
        r->last_l = alt_rd_i16(out_pcm + last_off);
        r->last_r = (r->channels == 2u) ? alt_rd_i16(out_pcm + last_off + 2u) : r->last_l;
    }

    if (take == tick_bytes) {
        r->in_gap = 0;
        return ALT_POP_FULL;
    }

    /* Underrun gap fill: pad remaining bytes to exact tick_bytes */
    uint32_t pad = tick_bytes - take;
    uint8_t *dst = out_pcm + take;
    memset(dst, 0, pad);

    if (r->last_l != 0 || r->last_r != 0) {
        uint32_t pad_frames = pad / fb;
        uint32_t ramp = (pad_frames < ALT_RING_FADE_FRAMES) ? pad_frames : ALT_RING_FADE_FRAMES;
        for (uint32_t i = 0u; i < ramp; ++i) {
            int32_t rem = (int32_t)(ramp - i);
            int32_t den = (int32_t)ramp;
            uint32_t off = i * fb;
            int16_t l = (int16_t)(((int32_t)r->last_l * rem) / den);
            alt_wr_i16(dst + off, l);
            if (r->channels == 2u) {
                int16_t rv = (int16_t)(((int32_t)r->last_r * rem) / den);
                alt_wr_i16(dst + off + 2u, rv);
            }
        }
        r->last_l = 0;
        r->last_r = 0;
    }

    r->in_gap = 1;
    r->total_gap_fills++;
    return (take > 0u) ? ALT_POP_PARTIAL : ALT_POP_SILENCE_FILL;
}

#endif /* STINGER_ALT_AUDIO_RING_H */
