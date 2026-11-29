#ifndef __BLE_GATT_H__
#define __BLE_GATT_H__

#include "config.h"
#include "debug.h"
#include "ble_protocol.h"

/*===========================================================================
 * BLE GATT 服务 — CUSO4 (配套 CH586M 固件 V4.0.x 与 APP V4.0.x)
 *
 *   Service UUID : 0000FFE0-0000-1000-8000-00805F9B34FB
 *   Write  Char  : 0000FFE1  (Write Without Response)
 *   Notify Char  : 0000FFE2  (Notify)
 *   广播名称     : "CUSO4_" + 8 位序列号
 *   ATT_MTU      : 254-4 = 250 (由 BLE_BUFF_MAX_LEN 决定)
 *===========================================================================*/
#define CUSO4_SERVICE_UUID      0xFFE0
#define CUSO4_CHAR_WRITE_UUID   0xFFE1
#define CUSO4_CHAR_NOTIFY_UUID  0xFFE2

/* TMOS 事件 */
#define SBP_START_DEVICE_EVT    0x0001
#define SBP_PARAM_UPDATE_EVT    0x0002
#define BLE_TX_RETRY_EVT        0x0004   /* [V4.8.47] retry a rejected notify */

void     BLE_GATT_Init(void);
bool     BLE_IsConnected(void);

/* [V7.0.0] Pairing model (see User/pairing.c).
 * BLE_SetBondingAllowed(1) allows new SMP bonds (PAIRING mode);
 * (0) rejects new bonds (claimed device).  BLE_UpdatePairingAdv() rebuilds
 * the scan-response pairing marker and restarts advertising. */
void     BLE_ApplyBondParams(void);
void     BLE_SetBondingAllowed(uint8_t allow);
void     BLE_UpdatePairingAdv(void);

/* 关机前调用: 主动断开当前连接并停止广播 (让 APP 立刻看到断连, 不等监督超时) */
void     BLE_ShutdownPrep(void);

/* 长按休眠 (V4.27.0): 休眠前用 BLE_ShutdownPrep() 断连+停广播; 唤醒后调用
 * BLE_ResumeAfterSleep() 重新开广播 (协议栈内存保留, 不做完整 BLE 重初始化)。 */
void     BLE_ResumeAfterSleep(void);

uint8_t  BLE_SetTxPowerBoost(uint8_t on);
void     BLE_ApplyTxPower(void);

/* 发送通知; 成功返回 SUCCESS(0), 失败返回 bStatus_t 错误码 */
uint8_t  BLE_Notify(uint8_t *data, uint16_t len);

/* BLE_Notify 的"忙"返回值 = SDK 的 blePending(0x16)。
 *
 * 语义: 通知**没有排上队** (上一笔确认未回 / 协议栈暂时没有可用缓冲), 但连接还在,
 * 不是故障。ble_protocol.c 的 SendFrame 据此把它排除在 ble_notify_fails 之外
 * (R3-D R11), 由 APP 的 300ms ACK 超时重传兜底 (FileTransferManager.kt:54,373-385)。
 * ble_gatt.c 里有编译期断言保证本值与 SDK 的 blePending 同值。 */
#define BLE_NOTIFY_BUSY  0x16

/* [V4.8.47] notify a reply frame that the stack may temporarily reject;
 * if rejected it is parked and retried in the TMOS task context
 * (max 20 x 10 ms).  Returns the first attempt's bStatus_t. */
uint8_t BLE_NotifyRetry(uint8_t *data, uint16_t len);
extern volatile uint32_t g_tx_retries;   /* retries that eventually succeeded */
extern volatile uint32_t g_tx_dropped;   /* frames dropped after 20 tries */

#endif /* __BLE_GATT_H__ */
