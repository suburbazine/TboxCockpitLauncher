#include <errno.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "alt_audio_proto.h"

/*
 * Standalone in-car CarPlay AltAudio smoke-test utility.
 * Streams a cosine-enveloped 48 kHz / 16-bit / Stereo sine chime directly into
 * "@stinger_nav_alt" (libstinger_alt_audio.so inside sdCarplaySvc) to verify
 * Kia Gen5's independent Navigation (AltAudio streamType=101) channel while
 * Spotify plays on Media (mainAudio streamType=100).
 *
 * Usage: alt_audio_selftest [freq_hz] [duration_ms]
 * Default: 880 Hz for 1200 ms.
 */

static int write_all(int fd, const uint8_t *buf, size_t len) {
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

int main(int argc, char **argv) {
    double freq_hz = (argc >= 2) ? atof(argv[1]) : 880.0;
    int duration_ms = (argc >= 3) ? atoi(argv[2]) : 1200;
    int rate = (argc >= 4) ? atoi(argv[3]) : (int)ALT_DEFAULT_RATE_HZ;
    if (freq_hz < 100.0 || freq_hz > 8000.0) freq_hz = 880.0;
    if (duration_ms < 100 || duration_ms > 10000) duration_ms = 1200;
    if (rate != 44100 && rate != 48000) rate = (int)ALT_DEFAULT_RATE_HZ;

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        perror("socket");
        return 1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t nlen = strlen(STINGER_ALT_SOCKET_NAME);
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, STINGER_ALT_SOCKET_NAME, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);

    if (connect(fd, (struct sockaddr *)&addr, alen) < 0) {
        fprintf(stderr, "Failed to connect to @%s: %s\n", STINGER_ALT_SOCKET_NAME, strerror(errno));
        close(fd);
        return 2;
    }

    const int frames_per_chunk = rate / 100; /* 10 ms = 480 @48k or 441 @44.1k */
    const uint32_t chunk_bytes = (uint32_t)(frames_per_chunk * 4);
    printf("Connected to @%s: streaming %.0f Hz tone for %d ms (%d Hz stereo 16-bit)...\n",
           STINGER_ALT_SOCKET_NAME, freq_hz, duration_ms, rate);

    const int total_chunks = duration_ms / 10;
    const int total_samples = total_chunks * frames_per_chunk;
    const int ramp = rate / 50; /* 20 ms fade in/out */

    uint8_t pkt[ALT_PROTO_HDR_BYTES + ALT_MAX_PAYLOAD_BYTES];
    alt_proto_hdr_t hdr = {
        .magic         = ALT_PROTO_MAGIC,
        .version       = ALT_PROTO_VERSION,
        .msg_type      = ALT_MSG_PCM_FRAME,
        .sample_rate   = (uint32_t)rate,
        .channels      = ALT_DEFAULT_CHANNELS,
        .payload_bytes = chunk_bytes,
    };
    alt_proto_pack_hdr(pkt, &hdr);

    struct timespec next_ts;
    clock_gettime(CLOCK_MONOTONIC, &next_ts);
    const long step_ns = 10000000L; /* exact 10.000 ms */

    int sample_idx = 0;
    for (int c = 0; c < total_chunks; ++c) {
        uint8_t *pcm = pkt + ALT_PROTO_HDR_BYTES;
        for (int i = 0; i < frames_per_chunk; ++i, ++sample_idx) {
            double env = 1.0;
            if (sample_idx < ramp) env = (double)sample_idx / (double)ramp;
            else if (sample_idx > total_samples - ramp) env = (double)(total_samples - sample_idx) / (double)ramp;
            if (env < 0.0) env = 0.0;
            double v = sin(2.0 * 3.14159265358979323846 * freq_hz * (double)sample_idx / (double)rate);
            int16_t s = (int16_t)(v * env * 14000.0); /* ~ -7.4 dBFS clean headroom */
            uint8_t lo = (uint8_t)((uint16_t)s & 0xFFu);
            uint8_t hi = (uint8_t)(((uint16_t)s >> 8) & 0xFFu);
            pcm[i * 4 + 0] = lo;
            pcm[i * 4 + 1] = hi;
            pcm[i * 4 + 2] = lo;
            pcm[i * 4 + 3] = hi;
        }
        if (write_all(fd, pkt, ALT_PROTO_HDR_BYTES + chunk_bytes) != 0) {
            perror("send PCM");
            close(fd);
            return 3;
        }
        /* Pre-fill first 40 ms (4 chunks) immediately to prime Kia's 32 ms jitter buffer,
         * then pace strictly by absolute CLOCK_MONOTONIC to guarantee zero drift. */
        if (c >= 4) {
            next_ts.tv_nsec += step_ns;
            if (next_ts.tv_nsec >= 1000000000L) {
                next_ts.tv_sec += 1;
                next_ts.tv_nsec -= 1000000000L;
            }
            clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next_ts, NULL);
        }
    }

    /* Send 500 ms of trailing silence so FSM closes cleanly via holdoff */
    memset(pkt + ALT_PROTO_HDR_BYTES, 0, chunk_bytes);
    for (int c = 0; c < 50; ++c) {
        if (write_all(fd, pkt, ALT_PROTO_HDR_BYTES + chunk_bytes) != 0) break;
        next_ts.tv_nsec += step_ns;
        if (next_ts.tv_nsec >= 1000000000L) {
            next_ts.tv_sec += 1;
            next_ts.tv_nsec -= 1000000000L;
        }
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next_ts, NULL);
    }

    alt_proto_hdr_t stop_hdr = {
        .magic         = ALT_PROTO_MAGIC,
        .version       = ALT_PROTO_VERSION,
        .msg_type      = ALT_MSG_FLUSH_STOP,
        .sample_rate   = (uint32_t)rate,
        .channels      = ALT_DEFAULT_CHANNELS,
        .payload_bytes = 0u,
    };
    alt_proto_pack_hdr(pkt, &stop_hdr);
    write_all(fd, pkt, ALT_PROTO_HDR_BYTES);

    close(fd);
    printf("Done! Check /data/local/tmp/stinger_alt_audio.status and logcat -s StingerAltAudio\n");
    return 0;
}
