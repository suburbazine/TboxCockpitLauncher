#include <assert.h>
#include <stdio.h>
#include "avsync_math.h"

int main(void) {
    /* 1. Latency adjustments & clamping */
    assert(avsync_adjust_latency_ms(16, 0) == 16);
    assert(avsync_adjust_latency_ms(16, 250) == 266);
    assert(avsync_adjust_latency_ms(16, -50) == 1);
    assert(avsync_adjust_latency_ms(100, -40) == 60);
    assert(avsync_adjust_latency_ms(20, 5000) == 1020);

    /* 2. Positive offset (audio arrives 200 ms late at Kia speakers @ 48 kHz = 9600 frames) */
    avsync_stream_state_t st;
    avsync_reset_state(&st);
    uint64_t f = 48000;
    struct timespec ts = { .tv_sec = 10, .tv_nsec = 500000000L };
    avsync_adjust_presentation(&st, 48000, 200, &f, &ts);
    assert(f == 38400);
    assert(ts.tv_sec == 10 && ts.tv_nsec == 500000000L);

    /* 3. Early frames (< offset_frames) clamp cleanly at 0 */
    avsync_reset_state(&st);
    f = 4000;
    avsync_adjust_presentation(&st, 48000, 200, &f, &ts);
    assert(f == 0);

    /* 4. Monotonicity during live slider increase (200 ms -> 350 ms while playing) */
    avsync_reset_state(&st);
    f = 100000;
    avsync_adjust_presentation(&st, 48000, 200, &f, &ts);
    assert(f == 90400);
    f = 101000; /* +20.8 ms later, user bumped slider to +350 ms (16800 frames) */
    avsync_adjust_presentation(&st, 48000, 350, &f, &ts);
    assert(f == 90400); /* Held monotonic instead of stepping back to 84200! */
    f = 110000; /* Stream catches up past 90400 + 16800 = 107200 */
    avsync_adjust_presentation(&st, 48000, 350, &f, &ts);
    assert(f == 93200);

    /* 5. Standby reset allows new stream starting from frame 0 */
    avsync_reset_state(&st);
    f = 19200;
    avsync_adjust_presentation(&st, 48000, 200, &f, &ts);
    assert(f == 9600);

    /* 6. Negative offset (-50 ms) shifts timestamp backward, preserves frames */
    avsync_reset_state(&st);
    f = 48000;
    ts.tv_sec = 10; ts.tv_nsec = 20000000L; /* 10.020s -> 9.970s */
    avsync_adjust_presentation(&st, 48000, -50, &f, &ts);
    assert(f == 48000);
    assert(ts.tv_sec == 9 && ts.tv_nsec == 970000000L);

    printf("ALL 6 AV-SYNC MATH UNIT TESTS PASSED!\n");
    return 0;
}
