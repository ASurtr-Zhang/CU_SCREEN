#ifndef __MD5_H__
#define __MD5_H__

#include <string.h>
#include "config.h"

typedef struct {
    uint32_t total[2];
    uint32_t state[4];
    uint8_t  buffer[64];
} MD5_CTX;

void MD5_Init(MD5_CTX *ctx);
void MD5_Update(MD5_CTX *ctx, const uint8_t *input, uint32_t ilen);
void MD5_Final(uint8_t output[16], MD5_CTX *ctx);

#endif
