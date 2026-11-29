#ifndef __ANIMATION_H__
#define __ANIMATION_H__

#include "config.h"
#include "debug.h"
#include "flash_w25q64.h"
#include "display.h"

/*===========================================================================
 * .cu 播放器 (本工程唯一格式, 详见 config.h 的格式说明)
 *
 * 头部 16B (大端):
 *   [0..3]  magic = 0x43555F03
 *   [4..5]  record_count
 *   [6..7]  width  (必须 240)
 *   [8..9]  height (必须 240)
 *   [10..11] flags 编码画像 (强制字段; 位定义 = [2:0] codec / [7] INTER / [8] IFRAME,
 *            见 config.h 的 CU_FLAG_*; 缺失/含未定义位/与记录不符 ⇒ ANIM_LoadFile 拒播)
 *   [12..15] total_duration_ms (仅信息)
 *
 * 记录 10B 头 + payload:
 *   [0..3] delay_ms(u32) [4] kind(1=FULL 2=DELTA 3=YCBCR420 4=V3 块压缩)
 *   [5] rsvd [6..9] data_len(u32)
 *   (data_len 必须 u32: 整帧 115200B 装不进 u16)
 *   FULL  payload = 115200B (240 行 × 480B)
 *   DELTA payload = 30B 行掩码 + 变化行各 480B (按行号升序)
 *   YCBCR payload = 1B sub_format(=1) + Y(57600) + Cb(14400) + Cr(14400)
 *   V3    payload = 帧头 10B + 块掩码 169B + 块记录 (见 config.h 的 V3 专节;
 *                   I 帧自包含, P 帧依赖前一帧)
 *   下一条记录地址 = 本条地址 + 10 + data_len
 *===========================================================================*/
typedef struct {
    uint32_t magic;
    uint16_t record_count;
    uint16_t width;
    uint16_t height;
    uint16_t flags;
    uint32_t total_ms;
} CuHeader_t;

typedef struct {
    uint32_t delay_ms;
    uint8_t  kind;
    uint8_t  reserved;
    uint32_t data_len;
} CuRecord_t;

/* 播放统计 (CMD 0x2F 上报; 见 ble_protocol.c) */
typedef struct {
    uint32_t last_period_ms;   /* 最近一次帧周期 */
    uint32_t avg_period_ms;    /* 滑动平均帧周期 (1/8 指数平均) */
    uint32_t records_played;   /* 自播放开始已播放记录数 */
    uint32_t skipped_rows;     /* DELTA 记录里被跳过的行数 (动态刷新省下的) */
    uint32_t read_kb;          /* 自播放开始从外置 Flash 读出的 KB */
    uint32_t write_kb;         /* 实际推给屏幕的 KB */
} AnimStats_t;

extern AnimStats_t g_anim_stats;

void    ANIM_Init(void);
uint8_t ANIM_LoadFile(uint32_t flash_addr);   /* 0=成功, 非 0=错误码 */
void    ANIM_Play(void);
void    ANIM_Pause(void);
void    ANIM_Resume(void);
void    ANIM_Stop(void);
/* [V4.37.0] 停播但保留屏幕内容 (沉浸对话模式) */
void    ANIM_StopNoClear(void);
void    ANIM_InvalidateScreen(void);          /* 外部清了屏 → 下次必须整屏重画 */
uint8_t ANIM_GetStatus(void);
void    ANIM_Process(void);

/*---------------------------------------------------------------------------
 * 模块是否已初始化 (ANIM_Init() 已跑过)
 *
 * 用途: 早启动分支 PWR_EarlyWake() 与信息页流程都在**可能还没初始化**的时刻
 *   读播放状态。ANIM_GetStatus() 在没有 TMR1/文件的情况下会返回无意义的
 *   anim_state (复位初值恰好是 ANIM_IDLE, 看着像"没在播", 但那是巧合)。
 *   有了本函数, 调用方写 `if (!ANIM_IsReady()) 跳过一切动画操作` 即可,
 *   不必依赖"寄存器初值恰好是 0"这种隐含前提。
 * 实现: ANIM_Init() 之后才置位, 见 animation.c。
 *---------------------------------------------------------------------------*/
uint8_t ANIM_IsReady(void);

#endif /* __ANIMATION_H__ */
