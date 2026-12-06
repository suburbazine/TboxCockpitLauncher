#ifndef STINGER_TOUCH_FILTER_H
#define STINGER_TOUCH_FILTER_H

#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <stdlib.h>

/*
 * Kia Gen5 (CK19 / HYUNDAI MOBIS CarPlay srcVersion 210.81) Touch Debounce Filter
 *
 * Root cause observed in 996 live CarPlay touch events (91 finger lifts):
 *   On 17.6% (16/91) of finger lifts, the head unit transmits the final
 *   (x, y, down=1) sample 3-5 ms AFTER the (x, y, down=0) release packet at
 *   identical coordinates, with no subsequent down=0, leaving BTN_TOUCH stuck
 *   pressed in Android InputDispatcher until the next physical tap.
 *
 * Shortest genuine re-tap after release observed: 282 ms.
 * Max gap between keepalive down=1 samples during a genuine hold: 201 ms.
 *
 * Strategy:
 *   - 0 ms added latency on all normal taps, holds, drags, swipes, and keys.
 *   - If a single-touch down=1 arrives within PHANTOM_WINDOW_MS (50 ms) of a
 *     release at the same spot (|dx|,|dy| <= PHANTOM_TOL_PX), hold it in
 *     SUSPECT state instead of emitting DOWN immediately.
 *   - If no confirming down=1 at the same spot arrives within SUSPECT_EXPIRE_MS
 *     (180 ms), or if a new tap arrives elsewhere, silently drop the phantom
 *     (zero stuck keys, zero phantom double-taps).
 *   - If a confirming down=1 at the same spot DOES arrive within 180 ms
 *     (genuine ultra-fast double-tap & hold), replay the held frame + current
 *     frame immediately.
 */

#define TF_MAX_FRAME_EVENTS   64
#define TF_PHANTOM_WINDOW_MS  50
#define TF_SUSPECT_EXPIRE_MS  180
#define TF_PHANTOM_TOL_PX     4
#define TF_PROMOTE_TOL_PX     12

typedef struct {
    uint16_t type;
    uint16_t code;
    int32_t  value;
} tf_ev_t;

typedef struct {
    tf_ev_t  evs[TF_MAX_FRAME_EVENTS];
    int      count;
    bool     has_touch;
    bool     has_btn_touch;
    int      btn_touch_val;
    bool     has_x;
    bool     has_y;
    int      x;
    int      y;
    int      mt_contacts;
} tf_frame_t;

typedef enum {
    TF_IDLE = 0,
    TF_SUSPECT = 1,
    TF_ACTIVE = 2
} tf_state_t;

typedef void (*tf_emit_fn)(const tf_ev_t *evs, int count, int64_t now_ms, void *user);
typedef void (*tf_log_fn)(const char *msg, int x, int y, int64_t dt_ms, void *user);

typedef struct {
    tf_state_t state;
    int64_t    last_up_ms;
    int        last_up_x;
    int        last_up_y;
    int        active_x;
    int        active_y;

    /* Held suspect frame */
    tf_frame_t suspect_frame;
    int64_t    suspect_ms;
    int        suspect_x;
    int        suspect_y;
    int64_t    suspect_dt_ms;

    /* Telemetry counters */
    uint64_t   frames_in;
    uint64_t   frames_out;
    uint64_t   phantoms_dropped;
    uint64_t   suspects_promoted;

    tf_emit_fn emit;
    tf_log_fn  on_phantom;
    void      *user;
} tf_ctx_t;

static inline int tf_iabs(int v) { return v < 0 ? -v : v; }

static inline void tf_init(tf_ctx_t *ctx, tf_emit_fn emit, tf_log_fn on_phantom, void *user) {
    memset(ctx, 0, sizeof(*ctx));
    ctx->state = TF_IDLE;
    ctx->last_up_ms = -1000000;
    ctx->last_up_x = -9999;
    ctx->last_up_y = -9999;
    ctx->emit = emit;
    ctx->on_phantom = on_phantom;
    ctx->user = user;
}

static inline void tf_emit_frame(tf_ctx_t *ctx, const tf_frame_t *f, int64_t now_ms) {
    if (ctx->emit && f->count > 0) {
        ctx->emit(f->evs, f->count, now_ms, ctx->user);
        ctx->frames_out++;
    }
}

/* Emit a touch frame ensuring EV_KEY/BTN_TOUCH is explicitly present before SYN_REPORT
 * (handles Linux kernel input deduplication when raw gaei still had BTN_TOUCH=1 from a
 * previously suppressed phantom press!). */
static inline void tf_emit_frame_with_btn(tf_ctx_t *ctx, const tf_frame_t *f,
                                          int want_btn, int64_t now_ms) {
    if (!ctx->emit || f->count <= 0) return;
    if (f->has_btn_touch && f->btn_touch_val == want_btn) {
        tf_emit_frame(ctx, f, now_ms);
        return;
    }
    tf_ev_t patched[TF_MAX_FRAME_EVENTS];
    int out_n = 0;
    bool inserted = false;
    for (int i = 0; i < f->count && out_n < TF_MAX_FRAME_EVENTS - 1; i++) {
        /* EV_SYN=0, SYN_REPORT=0 */
        if (!inserted && f->evs[i].type == 0 && f->evs[i].code == 0) {
            patched[out_n].type  = 1;   /* EV_KEY */
            patched[out_n].code  = 330; /* BTN_TOUCH */
            patched[out_n].value = want_btn;
            out_n++;
            inserted = true;
        }
        if (f->evs[i].type == 1 && f->evs[i].code == 330) {
            continue; /* Replace existing BTN_TOUCH with want_btn */
        }
        patched[out_n++] = f->evs[i];
    }
    if (!inserted && out_n < TF_MAX_FRAME_EVENTS) {
        patched[out_n].type  = 1;
        patched[out_n].code  = 330;
        patched[out_n].value = want_btn;
        out_n++;
    }
    ctx->emit(patched, out_n, now_ms, ctx->user);
    ctx->frames_out++;
}

/* Call when poll() times out or before processing next frame.
 * Returns recommended next poll timeout in ms (-1 for infinite). */
static inline int tf_tick(tf_ctx_t *ctx, int64_t now_ms) {
    if (ctx->state == TF_SUSPECT) {
        int64_t elapsed = now_ms - ctx->suspect_ms;
        if (elapsed >= TF_SUSPECT_EXPIRE_MS) {
            ctx->phantoms_dropped++;
            if (ctx->on_phantom) {
                ctx->on_phantom("dropped_timeout", ctx->suspect_x, ctx->suspect_y,
                                ctx->suspect_dt_ms, ctx->user);
            }
            ctx->state = TF_IDLE;
            return -1;
        }
        int rem = (int)(TF_SUSPECT_EXPIRE_MS - elapsed);
        return rem > 0 ? rem : 1;
    }
    return -1;
}

/* Process one complete SYN_REPORT-terminated evdev frame. */
static inline void tf_process_frame(tf_ctx_t *ctx, const tf_frame_t *f, int64_t now_ms) {
    ctx->frames_in++;

    /* Expire any timed-out suspect first */
    tf_tick(ctx, now_ms);

    /* Non-touch frames (steering wheel, media keys, knobs) always pass straight through */
    if (!f->has_touch) {
        tf_emit_frame(ctx, f, now_ms);
        return;
    }

    /* Determine effective down/up state and coordinates for this touch frame */
    bool frame_down;
    if (f->has_btn_touch) {
        frame_down = (f->btn_touch_val != 0);
    } else if (f->mt_contacts > 0 || (f->has_x && f->has_y)) {
        frame_down = true;
    } else {
        frame_down = false;
    }

    int x = f->has_x ? f->x : (ctx->state == TF_ACTIVE ? ctx->active_x : ctx->last_up_x);
    int y = f->has_y ? f->y : (ctx->state == TF_ACTIVE ? ctx->active_y : ctx->last_up_y);
    bool is_multi = (f->mt_contacts >= 2);

    switch (ctx->state) {
    case TF_IDLE:
        if (frame_down) {
            int64_t dt = now_ms - ctx->last_up_ms;
            if (!is_multi &&
                dt >= 0 && dt <= TF_PHANTOM_WINDOW_MS &&
                tf_iabs(x - ctx->last_up_x) <= TF_PHANTOM_TOL_PX &&
                tf_iabs(y - ctx->last_up_y) <= TF_PHANTOM_TOL_PX) {
                /* Hold suspected swapped-order phantom packet */
                ctx->suspect_frame = *f;
                ctx->suspect_ms = now_ms;
                ctx->suspect_x = x;
                ctx->suspect_y = y;
                ctx->suspect_dt_ms = dt;
                ctx->state = TF_SUSPECT;
            } else {
                /* Legitimate touch start: 0 ms added latency.
                 * Explicitly ensure BTN_TOUCH=1 in case raw gaei deduped it after a dropped phantom! */
                tf_emit_frame_with_btn(ctx, f, 1, now_ms);
                ctx->active_x = x;
                ctx->active_y = y;
                ctx->state = TF_ACTIVE;
            }
        } else {
            /* Duplicate/stray UP while already IDLE: update timestamp, do not confuse state */
            ctx->last_up_ms = now_ms;
            if (f->has_x) ctx->last_up_x = x;
            if (f->has_y) ctx->last_up_y = y;
        }
        break;

    case TF_SUSPECT:
        if (!frame_down) {
            /* Release arrived for a suppressed phantom -> cleanly discard both */
            ctx->phantoms_dropped++;
            if (ctx->on_phantom) {
                ctx->on_phantom("dropped_on_up", ctx->suspect_x, ctx->suspect_y,
                                ctx->suspect_dt_ms, ctx->user);
            }
            ctx->last_up_ms = now_ms;
            ctx->last_up_x = x;
            ctx->last_up_y = y;
            ctx->state = TF_IDLE;
        } else {
            int64_t since_suspect = now_ms - ctx->suspect_ms;
            if (since_suspect <= TF_SUSPECT_EXPIRE_MS &&
                tf_iabs(x - ctx->suspect_x) <= TF_PROMOTE_TOL_PX &&
                tf_iabs(y - ctx->suspect_y) <= TF_PROMOTE_TOL_PX) {
                /* Confirmed real ultra-fast double-tap & hold -> promote both frames */
                ctx->suspects_promoted++;
                tf_emit_frame_with_btn(ctx, &ctx->suspect_frame, 1, ctx->suspect_ms);
                tf_emit_frame(ctx, f, now_ms);
                ctx->active_x = x;
                ctx->active_y = y;
                ctx->state = TF_ACTIVE;
            } else {
                /* New touch at a different location -> old suspect was definitely a phantom */
                ctx->phantoms_dropped++;
                if (ctx->on_phantom) {
                    ctx->on_phantom("dropped_new_tap", ctx->suspect_x, ctx->suspect_y,
                                    ctx->suspect_dt_ms, ctx->user);
                }
                tf_emit_frame_with_btn(ctx, f, 1, now_ms);
                ctx->active_x = x;
                ctx->active_y = y;
                ctx->state = TF_ACTIVE;
            }
        }
        break;

    case TF_ACTIVE:
        if (!frame_down) {
            tf_emit_frame_with_btn(ctx, f, 0, now_ms);
            ctx->last_up_ms = now_ms;
            ctx->last_up_x = f->has_x ? x : ctx->active_x;
            ctx->last_up_y = f->has_y ? y : ctx->active_y;
            ctx->state = TF_IDLE;
        } else {
            tf_emit_frame(ctx, f, now_ms);
            if (f->has_x) ctx->active_x = x;
            if (f->has_y) ctx->active_y = y;
        }
        break;
    }
}

#endif /* STINGER_TOUCH_FILTER_H */
