#ifndef __BLE_PROTOCOL_H__
#define __BLE_PROTOCOL_H__

#include "config.h"
#include "debug.h"
#include "flash_w25q64.h"
#include "display.h"
#include "battery.h"
#include "animation.h"
#include "ota.h"
#include "md5.h"
#include "crc32.h"

/*===========================================================================
 * BLE 帧协议 (大端序)
 *   CMD(1B) + SEQ(2B BE) + LEN(2B BE) + FLAGS(1B) + Payload(0~240B)
 *===========================================================================*/

void PROTOCOL_Init(void);
void PROTOCOL_EraseProcess(void);
void PROTOCOL_ImmersiveTick(void);
uint8_t PROTOCOL_IsBusyForReset(void);   /* [V4.38.1] */   /* [V4.37.0] 沉浸会话遗弃保护 */
/* [V4.8.27] program + verify the async flash-write FIFO (main loop) */
uint8_t PROTOCOL_FlashProcess(void);

/* 是否正在写 Flash 的长操作中 (传输/后台擦除); 长按关机前用它做互锁 */
uint8_t PROTOCOL_IsBusy(void);

/* 低电关机前主动终止正在进行的传输/擦除 (不回 NACK, 由调用方发 0x04 帧) */
void PROTOCOL_AbortTransfer(void);

/* 由 ble_gatt.c 调用 */
void BLE_OnWriteCallback(uint16_t connHandle, uint8_t *data, uint16_t len);
void BLE_OnDisconnect(void);

/* 主动上报 */
void PROTOCOL_SendBatteryReply(void);
void PROTOCOL_SendErrorReport(void);
void PROTOCOL_SendStatusReport(void);                            /* 0x27 状态快照 */
void PROTOCOL_SendEvent(uint8_t code, uint8_t param);            /* 0x31 事件上报 */

/*===========================================================================
 * CMD=0x27 的 payload[1] 状态位 (位定义见 config.h 的 STA_*)
 *
 * 每次发送时**现算**: ANIM 状态 + 充电引脚实况 + 电量 + 关机流程标志。
 * 按键暂停/继续、APP 命令、充电跳变、低电预警、关机前都会各发一帧。
 * ===========================================================================*/
uint8_t PROTOCOL_GetStatusBits(void);

/* 关机序列专用: 置/清 bit4 (已进入关机流程), 见 main.c 的 PWR_ShutdownCore */
void PROTOCOL_SetShuttingDown(uint8_t on);

uint16_t CRC16(const uint8_t *data, uint16_t len);

/*===========================================================================
 * 设备序列号 (硬件号) — 存于片上 Data-Flash 最后一页 (相对地址 0x7000)
 *
 * 记录格式 (**SN02**, 16B 大端):
 *   [0..3]   magic "SN02" = 0x534E3032
 *   [4..7]   SN (uint32, 大端; 1..99999999)
 *   [8..9]   CRC16(MODBUS) over [0..7], 大端
 *   [10..15] reserved, 恒 0
 * SN = 8 位十进制: 型号位(1)+流水号(6)+Luhn mod-10 校验位(1), 取值 1..99999999
 *      0 是非法哨兵值; 型号位 0 合法（8MB）
 * 型号位语义 (8 位补零后的第 1 位):
 *       0 = 8MB  外置 Flash (W25Q64,  用户区 **7MB**  V4.5.0 起; 旧口径 5MB)
 *       1 = 32MB 外置 Flash (W25Q256, 用户区 **31MB** V4.5.0 起; 旧口径 29MB)
 *
 * 有效性 = magic ∧ CRC16 ∧ Luhn ∧ 型号位已定义 (0/1); 任一不满足 ⇒
 * SN_Read() 返回 0, 设备名退化为 CUSO4_00000000。固件**不会**自动写入 ——
 * 烧录走 tools/sn_tool.py 或 main.c 的 SN_PROVISION 分支。
 *===========================================================================*/

/* 把 SN 写入 Data-Flash (供产线烧录调用; 正式固件不会主动写)。
 * 输入必须 1..99999999 且过 Luhn、型号位 0/1, 否则返回 -1 不写。 */
int SN_Write(uint32_t sn);

/* 读取 SN / 取首位容量档 (同时被 display.c 的自检页与 ble_gatt.c 的设备名使用) */
uint32_t SN_Read(void);
uint8_t  SN_GetFlashFlag(void);

/*===========================================================================
 * KEY1 设备密钥记录 (相对地址 0x4000; 26B 大端, 布局见 config.h)
 *
 * 记录布局: magic("KEY1") + ver + alg + key_len + flags + key(16B) + CRC16
 * 有效性 = magic ∧ CRC16 (P7 §5.1; key_len 仅留作将来加长)。
 * ⚠ key 只在本模块内部使用, **绝不经任何 BLE 帧返回**; 0x36 只回 key_record_ok。
 *===========================================================================*/

/* 读记录: 成功返回 0 并填 ver/alg/flags/key; 记录无效返回 -1。
 * 任何指针可为 NULL (不关心该字段时)。 */
int KEY_Read(uint8_t *ver, uint8_t *alg, uint8_t *flags, uint8_t key[KEY1_KEY_LEN]);

/* 记录是否有效 (magic ∧ CRC16), 1 = 有效 */
uint8_t KEY_Valid(void);

/* 写一条记录 (整页擦除后写; key 缓冲区由调用方保证在 RAM)。
 * 已有**有效且置写保护**的 KEY1 时返回 -1 (改密钥必须先整页擦除)。
 * 调用点只有产线 provisioning (main.c), 正式固件不会主动写。 */
int KEY_Write(uint8_t ver, uint8_t alg, uint8_t flags,
              const uint8_t key[KEY1_KEY_LEN]);


/*---------------------------------------------------------------------------
 * [UI] transfer / erase progress snapshot (read only, for the LCD page)
 *
 * The display side polls this from the main loop only; it never changes the
 * transfer state machine and never blocks it.  is_ota tells the caller which
 * label to draw (OTA vs .cu file), state which phase (ERASE / RECEIVE).
 *---------------------------------------------------------------------------*/
#define PROTO_TX_NONE     0u
#define PROTO_TX_ERASE    1u
#define PROTO_TX_RECEIVE  2u
#define PROTO_TX_VERIFY   3u   /* [V4.8.40] FIN received, verifying/draining */

typedef struct {
    uint8_t  state;      /* PROTO_TX_*                              */
    uint8_t  is_ota;     /* 1 = OTA image, 0 = .cu animation file   */
    uint8_t  percent;    /* 0..100 (clamped)                        */
    uint32_t done;       /* bytes erased / received                 */
    uint32_t total;      /* bytes to erase / transfer               */
} PROTOCOL_Progress_t;

uint8_t PROTOCOL_GetProgress(PROTOCOL_Progress_t *out);   /* 1 = active */

/* [V4.8.46] retry a BLE notification rejected by a full notify queue (main loop) */
void PROTOCOL_TxRetryProcess(void);

#endif /* __BLE_PROTOCOL_H__ */
