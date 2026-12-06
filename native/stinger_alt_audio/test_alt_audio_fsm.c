#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "alt_audio_proto.h"
#include "alt_audio_fsm.h"
#include "alt_audio_ring.h"

typedef struct {
    int      start_calls;
    int      stop_calls;
    int      push_calls;
    uint32_t total_bytes_pushed;
    int      duck_calls;
    int      unduck_calls;
    int      dryrun_calls;
    uint32_t last_rate;
    uint16_t last_channels;
    uint32_t first_nonzero_push_idx;
    int      fake_handle_token;
} mock_bridge_t;

static void *mock_start(void *ctx, uint32_t rate, uint16_t ch) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    m->start_calls++;
    m->last_rate = rate;
    m->last_channels = ch;
    return &m->fake_handle_token;
}

static void mock_stop(void *ctx, void *h) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    assert(h == &m->fake_handle_token);
    m->stop_calls++;
}

static int mock_push(void *ctx, void *h, const uint8_t *pcm, uint32_t bytes) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    assert(h == &m->fake_handle_token);
    m->push_calls++;
    m->total_bytes_pushed += bytes;
    if (m->first_nonzero_push_idx == 0 && alt_pcm16_peak_abs(pcm, bytes) > 0u) {
        m->first_nonzero_push_idx = (uint32_t)m->push_calls;
    }
    return (int)bytes;
}

static void mock_duck(void *ctx, double ms) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    assert(ms > 0.0);
    m->duck_calls++;
}

static void mock_unduck(void *ctx, double ms) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    assert(ms > 0.0);
    m->unduck_calls++;
}

static void mock_dryrun(void *ctx, uint32_t peak, uint32_t bytes) {
    mock_bridge_t *m = (mock_bridge_t *)ctx;
    assert(peak > 0u && bytes > 0u);
    m->dryrun_calls++;
}

static void fill_pcm_const(uint8_t *buf, uint32_t bytes, int16_t val) {
    for (uint32_t i = 0; i + 1u < bytes; i += 2u) {
        buf[i]     = (uint8_t)((uint16_t)val & 0xFFu);
        buf[i + 1] = (uint8_t)(((uint16_t)val >> 8) & 0xFFu);
    }
}

static void make_fsm(alt_fsm_t *f, mock_bridge_t *m, int mode, int duck, int ready) {
    memset(m, 0, sizeof(*m));
    alt_fsm_ops_t ops = {
        .start_alt          = mock_start,
        .stop_alt           = mock_stop,
        .push_frame         = mock_push,
        .duck               = mock_duck,
        .unduck             = mock_unduck,
        .on_dryrun_activity = mock_dryrun,
    };
    alt_fsm_init(f, &ops, m);
    alt_fsm_cfg_t cfg = f->cfg;
    cfg.mode = mode;
    cfg.duck_enabled = duck;
    cfg.session_ready = ready;
    cfg.holdoff_ms = 450u;
    cfg.warmup_frames = 3u;
    alt_fsm_update_cfg(f, &cfg);
}

static void test_proto_roundtrip_and_validation(void) {
    alt_proto_hdr_t h = {
        .magic         = ALT_PROTO_MAGIC,
        .version       = ALT_PROTO_VERSION,
        .msg_type      = ALT_MSG_PCM_FRAME,
        .sample_rate   = 48000u,
        .channels      = 2u,
        .payload_bytes = ALT_FRAME_BYTES,
    };
    uint8_t wire[ALT_PROTO_HDR_BYTES];
    alt_proto_pack_hdr(wire, &h);

    alt_proto_hdr_t dec;
    assert(alt_proto_unpack_hdr(wire, &dec) == 0);
    assert(dec.magic == ALT_PROTO_MAGIC);
    assert(dec.version == ALT_PROTO_VERSION);
    assert(dec.msg_type == ALT_MSG_PCM_FRAME);
    assert(dec.sample_rate == 48000u);
    assert(dec.channels == 2u);
    assert(dec.payload_bytes == ALT_FRAME_BYTES);

    /* Bad magic rejected */
    wire[0] ^= 0xFFu;
    assert(alt_proto_unpack_hdr(wire, &dec) == -1);
    wire[0] ^= 0xFFu;

    /* Oversized payload rejected */
    h.payload_bytes = ALT_MAX_PAYLOAD_BYTES + 4u;
    alt_proto_pack_hdr(wire, &h);
    assert(alt_proto_unpack_hdr(wire, &dec) == -1);

    /* Unaligned stereo frame rejected */
    h.payload_bytes = 1918u;
    alt_proto_pack_hdr(wire, &h);
    assert(alt_proto_unpack_hdr(wire, &dec) == -1);
}

static void test_silence_stays_idle(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    make_fsm(&f, &m, ALT_MODE_LIVE, 1, 1);

    uint8_t silence[ALT_FRAME_BYTES];
    memset(silence, 0, sizeof(silence));
    for (int i = 0; i < 100; ++i) {
        alt_fsm_on_pcm(&f, silence, sizeof(silence), 48000u, 2u);
    }
    assert(f.state == ALT_STATE_IDLE);
    assert(m.start_calls == 0);
    assert(m.duck_calls == 0);
    assert(m.push_calls == 0);
}

static void test_wake_preroll_word_pause_and_holdoff_close(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    make_fsm(&f, &m, ALT_MODE_LIVE, 1, 1);

    uint8_t quiet[ALT_FRAME_BYTES];
    uint8_t loud[ALT_FRAME_BYTES];
    fill_pcm_const(quiet, sizeof(quiet), 4); /* below threshold 8 -> stays in pre-roll */
    fill_pcm_const(loud, sizeof(loud), 4000);

    /* 2 quiet pre-roll frames before speech attack */
    alt_fsm_on_pcm(&f, quiet, sizeof(quiet), 48000u, 2u);
    alt_fsm_on_pcm(&f, quiet, sizeof(quiet), 48000u, 2u);
    assert(f.state == ALT_STATE_IDLE);

    /* First active frame wakes AltAudio: 3 warmup + 2 preroll + 1 active = 6 pushes */
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_ACTIVE);
    assert(m.start_calls == 1);
    assert(m.duck_calls == 1);
    assert(m.unduck_calls == 0);
    assert(m.push_calls == 6);
    assert(m.last_rate == 48000u && m.last_channels == 2u);

    /* 200 ms pause between words (20 frames) must stay smoothly ACTIVE */
    uint8_t zero[ALT_FRAME_BYTES];
    memset(zero, 0, sizeof(zero));
    for (int i = 0; i < 20; ++i) {
        alt_fsm_on_pcm(&f, zero, sizeof(zero), 48000u, 2u);
    }
    assert(f.state == ALT_STATE_ACTIVE);
    assert(m.stop_calls == 0);

    /* Next word resets silence holdoff */
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.silent_ms == 0u);

    /* 450 ms of trailing silence closes AltAudio and unducks cleanly */
    for (int i = 0; i < 45; ++i) {
        alt_fsm_on_pcm(&f, zero, sizeof(zero), 48000u, 2u);
    }
    assert(f.state == ALT_STATE_IDLE);
    assert(m.stop_calls == 1);
    assert(m.duck_calls == 1);
    assert(m.unduck_calls == 1);
    assert(f.is_ducked == 0);
}

static void test_disconnect_and_session_drop_unduck_safely(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    make_fsm(&f, &m, ALT_MODE_LIVE, 1, 1);

    uint8_t loud[ALT_FRAME_BYTES];
    fill_pcm_const(loud, sizeof(loud), -6000);
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_ACTIVE && f.is_ducked == 1);

    /* Simulate client socket drop mid-sentence */
    alt_fsm_force_stop(&f);
    assert(f.state == ALT_STATE_IDLE && f.is_ducked == 0);
    assert(m.stop_calls == 1 && m.unduck_calls == 1);

    /* Re-open, then drop CarPlay session via config update */
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_ACTIVE && f.is_ducked == 1);
    alt_fsm_cfg_t dropped = f.cfg;
    dropped.session_ready = 0;
    alt_fsm_update_cfg(&f, &dropped);
    assert(f.state == ALT_STATE_IDLE && f.is_ducked == 0);
    assert(m.stop_calls == 2 && m.unduck_calls == 2);

    /* Incoming audio while session disconnected is ignored */
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_IDLE && m.start_calls == 2);
}

static void test_dryrun_and_disabled_never_open_stream(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    uint8_t loud[ALT_FRAME_BYTES];
    fill_pcm_const(loud, sizeof(loud), 8000);

    make_fsm(&f, &m, ALT_MODE_DRYRUN, 1, 1);
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_IDLE);
    assert(m.start_calls == 0 && m.duck_calls == 0 && m.dryrun_calls == 1);

    make_fsm(&f, &m, ALT_MODE_DISABLED, 1, 1);
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_IDLE);
    assert(m.start_calls == 0 && m.duck_calls == 0 && m.dryrun_calls == 0);
}

static void test_no_duck_mode_and_idle_tick_timeout(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    make_fsm(&f, &m, ALT_MODE_LIVE, 0 /* no duck */, 1);

    uint8_t loud[ALT_FRAME_BYTES];
    fill_pcm_const(loud, sizeof(loud), 5000);
    alt_fsm_on_pcm(&f, loud, sizeof(loud), 48000u, 2u);
    assert(f.state == ALT_STATE_ACTIVE);
    assert(m.duck_calls == 0 && m.unduck_calls == 0);

    /* Sender stops transmitting completely; poll idle ticks advance holdoff */
    for (int i = 0; i < 8; ++i) {
        alt_fsm_on_idle_tick(&f, 50u); /* 400 ms */
    }
    assert(f.state == ALT_STATE_ACTIVE);
    alt_fsm_on_idle_tick(&f, 50u); /* 450 ms -> auto-close */
    assert(f.state == ALT_STATE_IDLE);
    assert(m.stop_calls == 1 && m.duck_calls == 0 && m.unduck_calls == 0);
}

static void test_ring_overlapping_gap_keeps_alt_audio_fed(void) {
    alt_fsm_t f;
    mock_bridge_t m;
    make_fsm(&f, &m, ALT_MODE_LIVE, 0, 1);

    alt_pcm_ring_t ring;
    alt_ring_init(&ring, 44100u, 2u);
    const uint32_t tick_b = alt_ring_tick_bytes(44100u, 2u);
    assert(tick_b == 1764u);

    uint8_t loud[1764];
    uint8_t tick[1764];
    fill_pcm_const(loud, sizeof(loud), 10000);

    /* Event #1: 50 ms (5 ticks) pushed to ring & pumped */
    for (int i = 0; i < 5; ++i) {
        alt_ring_push(&ring, loud, tick_b, 44100u, 2u, f.state == ALT_STATE_ACTIVE);
        int rc = alt_ring_pop_tick(&ring, tick, tick_b);
        assert(rc == ALT_POP_FULL);
        alt_fsm_on_pcm(&f, tick, tick_b, 44100u, 2u);
    }
    assert(f.state == ALT_STATE_ACTIVE);
    assert(m.start_calls == 1);
    int pushes_before_gap = m.push_calls;
    uint32_t bytes_before_gap = m.total_bytes_pushed;

    /* 200 ms mid-session AudioFlinger gap (ZERO writes into ring!) -> TX pacer MUST keep pushing 1764 B/tick */
    for (int i = 0; i < 20; ++i) {
        int rc = alt_ring_pop_tick(&ring, tick, tick_b);
        assert(rc == ALT_POP_SILENCE_FILL);
        if (i == 0) {
            /* First gap tick ramps smoothly down from last_l=10000 to 0 (no harsh step!) */
            int16_t s0 = alt_rd_i16(tick);
            int16_t s_end = alt_rd_i16(tick + tick_b - 4u);
            assert(s0 == 10000 && s_end == 0);
        } else {
            assert(alt_pcm16_peak_abs(tick, tick_b) == 0u);
        }
        alt_fsm_on_pcm(&f, tick, tick_b, 44100u, 2u);
    }
    assert(f.state == ALT_STATE_ACTIVE);
    assert(m.stop_calls == 0);
    assert(m.push_calls == pushes_before_gap + 20);
    assert(m.total_bytes_pushed == bytes_before_gap + 20u * tick_b);
    assert(ring.total_gap_fills == 20u);

    /* Event #2 arrives while channel is STILL open: smooth fade-in, zero underrun, resets holdoff */
    alt_ring_push(&ring, loud, tick_b, 44100u, 2u, 1);
    int rc2 = alt_ring_pop_tick(&ring, tick, tick_b);
    assert(rc2 == ALT_POP_FULL);
    assert(alt_rd_i16(tick) == 0); /* fade-in starts cleanly at 0 */
    assert(alt_rd_i16(tick + tick_b - 4u) == 10000); /* reaches full amplitude */
    alt_fsm_on_pcm(&f, tick, tick_b, 44100u, 2u);
    assert(f.state == ALT_STATE_ACTIVE && f.silent_ms == 0u);

    /* Trailing 450 ms silence cleanly releases AltAudio */
    for (int i = 0; i < 46; ++i) {
        alt_ring_pop_tick(&ring, tick, tick_b);
        alt_fsm_on_pcm(&f, tick, tick_b, 44100u, 2u);
    }
    assert(f.state == ALT_STATE_IDLE);
    assert(m.start_calls == 1 && m.stop_calls == 1);
}

static void test_ring_partial_and_burst_latency_cap(void) {
    alt_pcm_ring_t ring;
    alt_ring_init(&ring, 44100u, 2u);
    const uint32_t tick_b = alt_ring_tick_bytes(44100u, 2u);
    uint8_t loud[1764];
    uint8_t tick[1764];
    fill_pcm_const(loud, sizeof(loud), 6000);

    /* Partial chunk (< 10 ms) pops cleanly with fade-out tail padding */
    alt_ring_push(&ring, loud, 800u, 44100u, 2u, 1);
    int rc = alt_ring_pop_tick(&ring, tick, tick_b);
    assert(rc == ALT_POP_PARTIAL);
    assert(alt_rd_i16(tick + 796u) == 6000);
    assert(alt_rd_i16(tick + tick_b - 4u) == 0);
    assert(ring.len == 0u);

    /* 200 ms waking chime accumulated while CarPlay AltAudio OPEN handshake runs: ZERO drops! */
    alt_ring_clear(&ring);
    ring.total_ring_drops = 0u;
    for (int i = 0; i < 20; ++i) {
        alt_ring_push(&ring, loud, tick_b, 44100u, 2u, 0 /* idle/opening */);
    }
    assert(ring.total_ring_drops == 0u);
    assert(ring.len == 20u * tick_b);

    /* 700 ms burst while ACTIVE trims oldest excess cleanly to 250 ms latency target */
    alt_ring_clear(&ring);
    for (int i = 0; i < 70; ++i) {
        alt_ring_push(&ring, loud, tick_b, 44100u, 2u, 1);
    }
    assert(ring.total_ring_drops > 0u);
    assert(ring.len <= (tick_b * ALT_RING_MAX_ACTIVE_MS) / 10u);
    assert((ring.len % 4u) == 0u);

    /* Sample-rate switch resets ring cleanly */
    alt_ring_push(&ring, loud, 1600u, 48000u, 2u, 1);
    assert(ring.sample_rate == 48000u && ring.len == 1600u);
}

int main(void) {
    test_proto_roundtrip_and_validation();
    test_silence_stays_idle();
    test_wake_preroll_word_pause_and_holdoff_close();
    test_disconnect_and_session_drop_unduck_safely();
    test_dryrun_and_disabled_never_open_stream();
    test_no_duck_mode_and_idle_tick_timeout();
    test_ring_overlapping_gap_keeps_alt_audio_fed();
    test_ring_partial_and_burst_latency_cap();
    printf("ALL 8 STINGER ALT_AUDIO C UNIT TESTS PASSED!\n");
    return 0;
}
