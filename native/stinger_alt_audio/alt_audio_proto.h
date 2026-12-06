#ifndef STINGER_ALT_AUDIO_PROTO_H
#define STINGER_ALT_AUDIO_PROTO_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>

/*
 * Wire protocol between Android system-UID AudioPolicy capture daemon
 * (stinger_nav_capture.dex) and sdCarplaySvc LD_PRELOAD shim
 * (libstinger_alt_audio.so) over abstract Unix socket "@stinger_nav_alt".
 */

#define STINGER_ALT_SOCKET_NAME "stinger_nav_alt"

#define ALT_PROTO_MAGIC       0x544C4153u /* 'SALT' little-endian */
#define ALT_PROTO_VERSION     1u
#define ALT_PROTO_HDR_BYTES   16u

#define ALT_MSG_PCM_FRAME     1u
#define ALT_MSG_HEARTBEAT     2u
#define ALT_MSG_FLUSH_STOP    3u

#define ALT_DEFAULT_RATE_HZ   48000u
#define ALT_DEFAULT_CHANNELS  2u
#define ALT_DEFAULT_BITS      16u
#define ALT_FRAME_MS          10u
#define ALT_FRAME_BYTES       1920u /* 480 frames * 2 ch * 2 bytes */
#define ALT_MAX_PAYLOAD_BYTES 15360u /* 80 ms cap */

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t msg_type;
    uint32_t sample_rate;
    uint16_t channels;
    uint16_t payload_bytes;
} alt_proto_hdr_t;

static inline void alt_put_le16(uint8_t *dst, uint16_t v) {
    dst[0] = (uint8_t)(v & 0xFFu);
    dst[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static inline void alt_put_le32(uint8_t *dst, uint32_t v) {
    dst[0] = (uint8_t)(v & 0xFFu);
    dst[1] = (uint8_t)((v >> 8) & 0xFFu);
    dst[2] = (uint8_t)((v >> 16) & 0xFFu);
    dst[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static inline uint16_t alt_get_le16(const uint8_t *src) {
    return (uint16_t)((uint16_t)src[0] | ((uint16_t)src[1] << 8));
}

static inline uint32_t alt_get_le32(const uint8_t *src) {
    return (uint32_t)src[0] |
           ((uint32_t)src[1] << 8) |
           ((uint32_t)src[2] << 16) |
           ((uint32_t)src[3] << 24);
}

static inline void alt_proto_pack_hdr(uint8_t out[ALT_PROTO_HDR_BYTES], const alt_proto_hdr_t *h) {
    alt_put_le32(out + 0, h->magic);
    alt_put_le16(out + 4, h->version);
    alt_put_le16(out + 6, h->msg_type);
    alt_put_le32(out + 8, h->sample_rate);
    alt_put_le16(out + 12, h->channels);
    alt_put_le16(out + 14, h->payload_bytes);
}

/* Returns 0 on valid header, -1 on invalid magic/version/payload bounds. */
static inline int alt_proto_unpack_hdr(const uint8_t in[ALT_PROTO_HDR_BYTES], alt_proto_hdr_t *out) {
    if (!in || !out) return -1;
    out->magic         = alt_get_le32(in + 0);
    out->version       = alt_get_le16(in + 4);
    out->msg_type      = alt_get_le16(in + 6);
    out->sample_rate   = alt_get_le32(in + 8);
    out->channels      = alt_get_le16(in + 12);
    out->payload_bytes = alt_get_le16(in + 14);

    if (out->magic != ALT_PROTO_MAGIC) return -1;
    if (out->version != ALT_PROTO_VERSION) return -1;
    if (out->msg_type != ALT_MSG_PCM_FRAME &&
        out->msg_type != ALT_MSG_HEARTBEAT &&
        out->msg_type != ALT_MSG_FLUSH_STOP) {
        return -1;
    }
    if (out->payload_bytes > ALT_MAX_PAYLOAD_BYTES) return -1;
    if (out->msg_type == ALT_MSG_PCM_FRAME) {
        if (out->channels < 1u || out->channels > 2u) return -1;
        if (out->sample_rate < 8000u || out->sample_rate > 96000u) return -1;
        if (out->payload_bytes == 0u || (out->payload_bytes % (out->channels * 2u)) != 0u) return -1;
    }
    return 0;
}

#endif /* STINGER_ALT_AUDIO_PROTO_H */
