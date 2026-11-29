/*===========================================================================
 * MD5 (RFC 1321)
 *
 * [V4.8.36] rewritten: the previous implementation produced wrong digests
 * (device known-answer test: MD5("") != d41d8cd9..., MD5("abc") != 90015098...),
 * which made every .cu transfer fail its final integrity check even though the
 * whole file had been received correctly (flash content == .cu proven by
 * section CRC32).
 *
 * Compact reference algorithm (RFC 1321 pseudocode form); verified against the
 * standard test vectors and against the .cu file hash.
 *===========================================================================*/
#include "md5.h"

static const uint32_t md5_k[64] = {
    0xD76AA478u, 0xE8C7B756u, 0x242070DBu, 0xC1BDCEEEu, 0xF57C0FAFu, 0x4787C62Au, 0xA8304613u, 0xFD469501u,
    0x698098D8u, 0x8B44F7AFu, 0xFFFF5BB1u, 0x895CD7BEu, 0x6B901122u, 0xFD987193u, 0xA679438Eu, 0x49B40821u,
    0xF61E2562u, 0xC040B340u, 0x265E5A51u, 0xE9B6C7AAu, 0xD62F105Du, 0x02441453u, 0xD8A1E681u, 0xE7D3FBC8u,
    0x21E1CDE6u, 0xC33707D6u, 0xF4D50D87u, 0x455A14EDu, 0xA9E3E905u, 0xFCEFA3F8u, 0x676F02D9u, 0x8D2A4C8Au,
    0xFFFA3942u, 0x8771F681u, 0x6D9D6122u, 0xFDE5380Cu, 0xA4BEEA44u, 0x4BDECFA9u, 0xF6BB4B60u, 0xBEBFBC70u,
    0x289B7EC6u, 0xEAA127FAu, 0xD4EF3085u, 0x04881D05u, 0xD9D4D039u, 0xE6DB99E5u, 0x1FA27CF8u, 0xC4AC5665u,
    0xF4292244u, 0x432AFF97u, 0xAB9423A7u, 0xFC93A039u, 0x655B59C3u, 0x8F0CCC92u, 0xFFEFF47Du, 0x85845DD1u,
    0x6FA87E4Fu, 0xFE2CE6E0u, 0xA3014314u, 0x4E0811A1u, 0xF7537E82u, 0xBD3AF235u, 0x2AD7D2BBu, 0xEB86D391u,
};

static const uint8_t md5_s[64] = {
    7u, 12u, 17u, 22u, 7u, 12u, 17u, 22u, 7u, 12u, 17u, 22u, 7u, 12u, 17u, 22u,
    5u, 9u, 14u, 20u, 5u, 9u, 14u, 20u, 5u, 9u, 14u, 20u, 5u, 9u, 14u, 20u,
    4u, 11u, 16u, 23u, 4u, 11u, 16u, 23u, 4u, 11u, 16u, 23u, 4u, 11u, 16u, 23u,
    6u, 10u, 15u, 21u, 6u, 10u, 15u, 21u, 6u, 10u, 15u, 21u, 6u, 10u, 15u, 21u,
};

#define ROTL32(x, n) (((x) << (n)) | ((x) >> (32 - (n))))

static void md5_process(MD5_CTX *ctx, const uint8_t blk[64])
{
    uint32_t m[16];
    uint32_t a = ctx->state[0];
    uint32_t b = ctx->state[1];
    uint32_t c = ctx->state[2];
    uint32_t d = ctx->state[3];
    int i;

    for (i = 0; i < 16; i++) {
        m[i] = (uint32_t)blk[i * 4] |
               ((uint32_t)blk[i * 4 + 1] << 8) |
               ((uint32_t)blk[i * 4 + 2] << 16) |
               ((uint32_t)blk[i * 4 + 3] << 24);
    }

    for (i = 0; i < 64; i++) {
        uint32_t f, tmp;
        int g;

        if (i < 16) {
            f = (b & c) | ((~b) & d);
            g = i;
        } else if (i < 32) {
            f = (d & b) | ((~d) & c);
            g = (5 * i + 1) & 15;
        } else if (i < 48) {
            f = b ^ c ^ d;
            g = (3 * i + 5) & 15;
        } else {
            f = c ^ (b | (~d));
            g = (7 * i) & 15;
        }
        tmp = d;
        d = c;
        c = b;
        b = b + ROTL32(a + f + md5_k[i] + m[g], md5_s[i]);
        a = tmp;
    }

    ctx->state[0] += a;
    ctx->state[1] += b;
    ctx->state[2] += c;
    ctx->state[3] += d;
}

void MD5_Init(MD5_CTX *ctx)
{
    ctx->total[0] = 0;
    ctx->total[1] = 0;
    ctx->state[0] = 0x67452301u;
    ctx->state[1] = 0xEFCDAB89u;
    ctx->state[2] = 0x98BADCFEu;
    ctx->state[3] = 0x10325476u;
}

void MD5_Update(MD5_CTX *ctx, const uint8_t *input, uint32_t ilen)
{
    uint32_t left, fill;

    if (ilen == 0u) { return; }

    left = ctx->total[0] & 0x3Fu;
    fill = 64u - left;

    ctx->total[0] += ilen;
    if (ctx->total[0] < ilen) { ctx->total[1]++; }

    if (left != 0u && ilen >= fill) {
        memcpy((void *)(ctx->buffer + left), input, fill);
        md5_process(ctx, ctx->buffer);
        input += fill;
        ilen  -= fill;
        left = 0u;
    }

    while (ilen >= 64u) {
        md5_process(ctx, input);
        input += 64u;
        ilen  -= 64u;
    }

    if (ilen > 0u) {
        memcpy((void *)(ctx->buffer + left), input, ilen);
    }
}

void MD5_Final(uint8_t output[16], MD5_CTX *ctx)
{
    static const uint8_t pad[64] = { 0x80 };
    uint8_t  msglen[8];
    uint32_t last, padn, low, high;

    low  = ctx->total[0] << 3;
    high = (ctx->total[0] >> 29) | (ctx->total[1] << 3);

    msglen[0] = (uint8_t)(low);
    msglen[1] = (uint8_t)(low >> 8);
    msglen[2] = (uint8_t)(low >> 16);
    msglen[3] = (uint8_t)(low >> 24);
    msglen[4] = (uint8_t)(high);
    msglen[5] = (uint8_t)(high >> 8);
    msglen[6] = (uint8_t)(high >> 16);
    msglen[7] = (uint8_t)(high >> 24);

    last = ctx->total[0] & 0x3Fu;
    padn = (last < 56u) ? (56u - last) : (120u - last);
    MD5_Update(ctx, pad, padn);
    MD5_Update(ctx, msglen, 8u);

    output[0]  = (uint8_t)(ctx->state[0]);
    output[1]  = (uint8_t)(ctx->state[0] >> 8);
    output[2]  = (uint8_t)(ctx->state[0] >> 16);
    output[3]  = (uint8_t)(ctx->state[0] >> 24);
    output[4]  = (uint8_t)(ctx->state[1]);
    output[5]  = (uint8_t)(ctx->state[1] >> 8);
    output[6]  = (uint8_t)(ctx->state[1] >> 16);
    output[7]  = (uint8_t)(ctx->state[1] >> 24);
    output[8]  = (uint8_t)(ctx->state[2]);
    output[9]  = (uint8_t)(ctx->state[2] >> 8);
    output[10] = (uint8_t)(ctx->state[2] >> 16);
    output[11] = (uint8_t)(ctx->state[2] >> 24);
    output[12] = (uint8_t)(ctx->state[3]);
    output[13] = (uint8_t)(ctx->state[3] >> 8);
    output[14] = (uint8_t)(ctx->state[3] >> 16);
    output[15] = (uint8_t)(ctx->state[3] >> 24);
}
