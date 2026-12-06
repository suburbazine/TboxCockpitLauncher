/*
 * Host unit tests for stinger_touchfix filter state machine (touch_filter.h).
 * Tests both synthetic edge cases AND full replay of all 996 real Kia Gen5
 * CarPlay touch events captured from an OEM head unit (logcat_sd_touch.txt).
 */

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "touch_filter.h"

/* Minimal Linux evdev constants for portable host testing */
#define EV_SYN          0x00
#define EV_KEY          0x01
#define EV_ABS          0x03
#define SYN_REPORT      0
#define SYN_MT_REPORT   2
#define BTN_TOUCH       330
#define KEY_VOLUMEUP    115
#define ABS_MT_TOUCH_MAJOR 0x30
#define ABS_MT_POSITION_X  0x35
#define ABS_MT_POSITION_Y  0x36
#define ABS_MT_TRACKING_ID 0x39

typedef struct {
    int total_frames;
    int key_frames;
    int touch_downs;
    int touch_ups;
    int unpaired_ups;
    bool is_down;
    int last_x;
    int last_y;
} rec_t;

static void record_emit(const tf_ev_t *evs, int count, int64_t now_ms, void *user) {
    (void)now_ms;
    rec_t *r = (rec_t *)user;
    r->total_frames++;
    bool has_btn = false;
    int btn = 0;
    bool has_touch = false;
    int x = -1, y = -1;
    for (int i = 0; i < count; i++) {
        if (evs[i].type == EV_KEY && evs[i].code == BTN_TOUCH) {
            has_btn = true; btn = evs[i].value; has_touch = true;
        } else if (evs[i].type == EV_ABS && evs[i].code == ABS_MT_POSITION_X) {
            x = evs[i].value; has_touch = true;
        } else if (evs[i].type == EV_ABS && evs[i].code == ABS_MT_POSITION_Y) {
            y = evs[i].value; has_touch = true;
        }
    }
    if (!has_touch) {
        r->key_frames++;
        return;
    }
    if (x >= 0) r->last_x = x;
    if (y >= 0) r->last_y = y;
    if (has_btn) {
        if (btn != 0) {
            if (!r->is_down) { r->touch_downs++; r->is_down = true; }
        } else {
            if (r->is_down) { r->touch_ups++; r->is_down = false; }
            else { r->unpaired_ups++; }
        }
    }
}

static tf_frame_t make_touch_frame(int x, int y, int down, bool include_xy_on_up) {
    tf_frame_t f;
    memset(&f, 0, sizeof(f));
    f.has_touch = true;
    f.has_btn_touch = true;
    f.btn_touch_val = down;
    int c = 0;
    if (down || include_xy_on_up) {
        f.has_x = true; f.x = x;
        f.has_y = true; f.y = y;
        f.mt_contacts = down ? 1 : 0;
        f.evs[c++] = (tf_ev_t){ EV_ABS, ABS_MT_TRACKING_ID, 0 };
        f.evs[c++] = (tf_ev_t){ EV_ABS, ABS_MT_POSITION_X,  x };
        f.evs[c++] = (tf_ev_t){ EV_ABS, ABS_MT_POSITION_Y,  y };
        f.evs[c++] = (tf_ev_t){ EV_ABS, ABS_MT_TOUCH_MAJOR, down ? 1 : 0 };
    }
    f.evs[c++] = (tf_ev_t){ EV_KEY, BTN_TOUCH, down };
    f.evs[c++] = (tf_ev_t){ EV_SYN, SYN_MT_REPORT, 0 };
    f.evs[c++] = (tf_ev_t){ EV_SYN, SYN_REPORT, 0 };
    f.count = c;
    return f;
}

static tf_frame_t make_key_frame(uint16_t code, int val) {
    tf_frame_t f;
    memset(&f, 0, sizeof(f));
    f.has_touch = false;
    f.evs[0] = (tf_ev_t){ EV_KEY, code, val };
    f.evs[1] = (tf_ev_t){ EV_SYN, SYN_REPORT, 0 };
    f.count = 2;
    return f;
}

static void test_synthetic(void) {
    tf_ctx_t ctx;
    rec_t rec;

    /* Test 1: Swapped-order phantom 3ms after release (even when UP omits XY!) */
    memset(&rec, 0, sizeof(rec));
    tf_init(&ctx, record_emit, NULL, &rec);
    tf_frame_t f;
    f = make_touch_frame(203, 354, 1, true); tf_process_frame(&ctx, &f, 1000);
    assert(rec.touch_downs == 1 && rec.is_down);
    f = make_touch_frame(203, 354, 0, false); tf_process_frame(&ctx, &f, 1150);
    assert(rec.touch_ups == 1 && !rec.is_down);
    f = make_touch_frame(203, 354, 1, true); tf_process_frame(&ctx, &f, 1153); /* +3ms phantom */
    assert(ctx.state == TF_SUSPECT && !rec.is_down && rec.touch_downs == 1);
    int rem = tf_tick(&ctx, 1200);
    assert(rem > 0 && ctx.state == TF_SUSPECT);
    rem = tf_tick(&ctx, 1340); /* > 180ms */
    assert(rem == -1 && ctx.state == TF_IDLE && ctx.phantoms_dropped == 1);
    assert(rec.touch_downs == 1 && rec.touch_ups == 1 && !rec.is_down);

    /* Test 2: Fast typing next key 80ms after phantom -> phantom dropped, next key fires immediately */
    f = make_touch_frame(500, 300, 1, true); tf_process_frame(&ctx, &f, 2000);
    f = make_touch_frame(500, 300, 0, true); tf_process_frame(&ctx, &f, 2100);
    f = make_touch_frame(500, 300, 1, true); tf_process_frame(&ctx, &f, 2104); /* +4ms phantom */
    assert(ctx.state == TF_SUSPECT);
    f = make_touch_frame(120, 310, 1, true); tf_process_frame(&ctx, &f, 2180); /* Next key! */
    assert(ctx.state == TF_ACTIVE && rec.is_down && rec.last_x == 120);
    assert(ctx.phantoms_dropped == 2 && rec.touch_downs == 3);
    f = make_touch_frame(120, 310, 0, true); tf_process_frame(&ctx, &f, 2260);
    assert(ctx.state == TF_IDLE && rec.touch_ups == 3);

    /* Test 3: Genuine ultra-fast double-tap & hold (30ms gap + confirming hold at +50ms) */
    f = make_touch_frame(300, 200, 1, true); tf_process_frame(&ctx, &f, 3000);
    f = make_touch_frame(300, 200, 0, true); tf_process_frame(&ctx, &f, 3100);
    f = make_touch_frame(300, 200, 1, true); tf_process_frame(&ctx, &f, 3130); /* Held in SUSPECT */
    assert(ctx.state == TF_SUSPECT);
    f = make_touch_frame(301, 200, 1, true); tf_process_frame(&ctx, &f, 3150); /* Confirmed hold! */
    assert(ctx.state == TF_ACTIVE && ctx.suspects_promoted == 1 && rec.touch_downs == 5);
    f = make_touch_frame(301, 200, 0, true); tf_process_frame(&ctx, &f, 3300);
    assert(ctx.state == TF_IDLE && rec.touch_ups == 5);

    /* Test 4: Non-touch hardware keys pass through untouched even during SUSPECT */
    f = make_key_frame(KEY_VOLUMEUP, 1); tf_process_frame(&ctx, &f, 4000);
    f = make_key_frame(KEY_VOLUMEUP, 0); tf_process_frame(&ctx, &f, 4050);
    assert(rec.key_frames == 2);

    /* Test 5: Linux kernel BTN_TOUCH deduplication on next tap after a dropped phantom!
     * Raw gaei still had BTN_TOUCH=1 from the suppressed phantom, so the next tap
     * arrives with ABS_MT_* + SYN_MT_REPORT + SYN_REPORT ONLY (no EV_KEY/BTN_TOUCH).
     * Filter MUST synthesize BTN_TOUCH=1 so our clean uinput clone transitions cleanly! */
    f = make_touch_frame(161, 357, 1, true); tf_process_frame(&ctx, &f, 5000);
    f = make_touch_frame(161, 357, 0, true); tf_process_frame(&ctx, &f, 5100);
    f = make_touch_frame(161, 357, 1, true); tf_process_frame(&ctx, &f, 5104); /* Phantom -> SUSPECT */
    tf_tick(&ctx, 5400); /* Dropped -> IDLE */
    assert(ctx.state == TF_IDLE && !rec.is_down);
    /* Next real tap at (537, 314) arrives WITHOUT BTN_TOUCH due to kernel dedup */
    memset(&f, 0, sizeof(f));
    f.has_touch = true; f.has_btn_touch = false;
    f.has_x = true; f.x = 537; f.has_y = true; f.y = 314; f.mt_contacts = 1;
    f.evs[0] = (tf_ev_t){ EV_ABS, ABS_MT_TRACKING_ID, 0 };
    f.evs[1] = (tf_ev_t){ EV_ABS, ABS_MT_POSITION_X, 537 };
    f.evs[2] = (tf_ev_t){ EV_ABS, ABS_MT_POSITION_Y, 314 };
    f.evs[3] = (tf_ev_t){ EV_SYN, SYN_MT_REPORT, 0 };
    f.evs[4] = (tf_ev_t){ EV_SYN, SYN_REPORT, 0 };
    f.count = 5;
    tf_process_frame(&ctx, &f, 5816);
    assert(ctx.state == TF_ACTIVE && rec.is_down && rec.touch_downs == 7 && rec.last_x == 537);
    f = make_touch_frame(537, 314, 0, true); tf_process_frame(&ctx, &f, 5950);
    assert(ctx.state == TF_IDLE && !rec.is_down && rec.touch_ups == 7);

    printf("[PASS] Synthetic edge-case tests passed (dropped=%llu, promoted=%llu, keys=%d)\n",
           (unsigned long long)ctx.phantoms_dropped,
           (unsigned long long)ctx.suspects_promoted,
           rec.key_frames);
}

static void test_real_kia_capture(const char *csv_path) {
    FILE *fp = fopen(csv_path, "r");
    if (!fp) {
        fprintf(stderr, "[SKIP] Capture CSV not found at %s\n", csv_path);
        return;
    }
    tf_ctx_t ctx;
    rec_t rec;
    memset(&rec, 0, sizeof(rec));
    tf_init(&ctx, record_emit, NULL, &rec);

    int64_t ts = 0;
    int x = 0, y = 0, d = 0;
    int n = 0;
    while (fscanf(fp, "%lld,%d,%d,%d", (long long *)&ts, &x, &y, &d) == 4) {
        tf_frame_t f = make_touch_frame(x, y, d, true);
        tf_process_frame(&ctx, &f, ts);
        n++;
    }
    fclose(fp);
    tf_tick(&ctx, ts + 500);

    printf("[REAL] Replayed %d Kia Gen5 events -> downs=%d, ups=%d, phantoms_dropped=%llu, "
           "promoted=%llu, unpaired_ups=%d, stuck_end=%d\n",
           n, rec.touch_downs, rec.touch_ups,
           (unsigned long long)ctx.phantoms_dropped,
           (unsigned long long)ctx.suspects_promoted,
           rec.unpaired_ups, (int)rec.is_down);

    assert(n == 996);
    assert(ctx.phantoms_dropped == 16);
    assert(ctx.suspects_promoted == 0);
    assert(rec.touch_downs == 91);
    assert(rec.touch_ups == 91);
    assert(rec.unpaired_ups == 0);
    assert(!rec.is_down);
    assert(ctx.state == TF_IDLE);
    printf("[PASS] All 996 real Kia Stinger Gen5 events verified 100%% clean!\n");
}

int main(int argc, char **argv) {
    test_synthetic();
    if (argc > 1) {
        test_real_kia_capture(argv[1]);
    }
    return 0;
}
