#ifndef __CRC32_H__
#define __CRC32_H__

#include "config.h"

uint32_t CRC32_Init(void);
uint32_t CRC32_Update(uint32_t crc, const uint8_t *data, uint32_t len);
uint32_t CRC32_Final(uint32_t crc);

#endif
