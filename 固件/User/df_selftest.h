#ifndef __DF_SELFTEST_H__
#define __DF_SELFTEST_H__

#include "config.h"

/*===========================================================================
 * DataFlash 上电读写自检 (R1-057)
 *
 * 目的: 用一次真实"写 → 回读 → CRC/内容比对"证明 EEPROM_* 落在 CH586M 的
 *   DataFlash (绝对基址 0x70000) 上, 而不是 SDK 原副本写死的 W 系列 0xF0000。
 *   app 上电时调用一次, 结果显示在自检页 (DF OK / DF FAIL); 失败同时计入
 *   g_errors.flash_verify_errors (CMD=0x2A 可见)。
 *
 * 返回: 1 = 通过; 0 = 失败 (擦/写/回读/CRC 任一步失败)。
 * 页面与槽位分配见 User/config.h 的 DF_SELFTEST_*; 该页 (相对 0x2000) 与
 * KEY1 (0x4000) / OTA 元数据 (0x5000) / boot 状态 (0x6000) / SN02 (0x7000)
 * 都不同页。
 * 调用时机: 必须在 ErrorCounters_Init() 之后、LCD_ShowBootInfo() 之前;
 *   下电态唤醒 (PWR_EarlyWake 直接再次下电) 不应走到这里, 否则白耗擦写次数。
 *===========================================================================*/
uint8_t DF_SelfTest(void);

#endif /* __DF_SELFTEST_H__ */
