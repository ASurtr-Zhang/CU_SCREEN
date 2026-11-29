#ifndef __DISPLAY_H__
#define __DISPLAY_H__

#include "config.h"
#include "debug.h"
#include "flash_w25q64.h"     /* LCD_ShowBootInfo() 读 JEDEC ID */

/*===========================================================================
 * ST7789V 240x240 SPI 驱动 — CH586M (SPI1)
 *   PA0=SCK  PA1=MOSI  PA2=MISO(未用)  PA6=CS  PA10=DCX  PA11=RST
 *===========================================================================*/

void LCD_Panel_Init(void);
void LCD_BB_Test(void);
void LCD_SetWindow(uint16_t xs, uint16_t ys, uint16_t xe, uint16_t ye);
void LCD_SetDirection(LCD_Direction_t dir);
LCD_Direction_t LCD_GetDirection(void);

void LCD_WriteCmd(uint8_t cmd);
void LCD_WriteData8(uint8_t data);
void LCD_Clear(uint16_t color);
void LCD_DisplayOff(void);                  /* 关机前关显示 (0x28) */
void LCD_DisplayOn(void);                   /* 开显示 (0x29) */

/* 整块像素推进 —— 走 SPI1 硬件 DMA (buf 需 4 字节对齐, len = 字节数)
 *   LCD_SendPixels_DMA_NoCS()  调用方控制 CS/DCX, 阻塞到发完 (自动按 0xFFFC 分块)
 *   LCD_SendPixels_DMA_Start() 非阻塞两段式: 启动后可去做别的事,
 *   LCD_SendPixels_DMA_Wait()  再配对收尾
 *                              (animation.c 用它把 QSPI 读与 SPI 推屏并行)
 * ⚠ Start/Wait 必须配对; 一次连续 GRAM 写入期间 CS 必须保持低电平,
 *   所以 CS 由调用方控制, 本模块不提供自带 CS 的包装函数。 */
void LCD_SendPixels_DMA_NoCS(uint8_t *buf, uint32_t len);
void LCD_SendPixels_DMA_Start(uint8_t *buf, uint32_t len);
void LCD_SendPixels_DMA_Wait(void);

/* 背光 (PA9 = TMR0/PWM0) */
void LCD_Backlight_On(void);
void LCD_Backlight_Off(void);
void LCD_Backlight_HardOff(void);   /* 休眠/关机硬关断: TMR0 关 + PA9 拉低 */
void LCD_Backlight_PWM_Init(void);
void LCD_Backlight_PWM_Set(uint8_t duty);   /* 0~100 (= 0x21 的入参域, 会自动落盘) */
uint8_t LCD_Backlight_Get(void);            /* 亮度档 (0~100) */
uint8_t LCD_Backlight_GetOn(void);          /* 背光此刻是否亮着 (开关 && 档位≠0) */
void LCD_Backlight_SetOn(uint8_t on);       /* 0x24 的开关域: 只改用户开关并落盘 */
void LCD_Backlight_TempOn(void);            /* 告警页临时点亮: 不改用户开关/档位, 不落盘 */

/* 长按休眠 (V4.27.0):
 *   LCD_SleepEnter() 只关显示(0x28)+背光, **不动 GRAM / 不清屏 / 不关面板**;
 *   LCD_SleepExit()  只重配 SPI1 总线 + 背光 PWM + 显示开(0x29) —— 屏幕上仍是
 *                    休眠前那一帧, 动画从原记录继续。 */
void LCD_SleepEnter(void);
void LCD_SleepExit(void);

/*===========================================================================
 * 控制项掉电持久化 (V4.11.17 新增; R1-016)
 *
 * 三项 (方向 / 亮度 / 背光开关) 落进 Data-Flash 的 CTRL_SNAP_ADDR, 上电恢复。
 * 用法固定为三步 (顺序不可换):
 *   ① 上电: LCD_ControlSnapshotLoad() —— 必须在 LCD_Panel_Init() **之前**,
 *      这样方向与亮度由 Panel_Init 一次性下发, 不会先亮成默认档再跳一下;
 *   ② 上电: LCD_Panel_Init() 之后按 LCD_Backlight_GetOn() 决定要不要背光;
 *   ③ 运行: 主循环每轮 LCD_ControlPersistProcess() —— 内部按
 *      CTRL_PERSIST_SETTLE_MS 合并连发变更, 未变更时零开销。
 * 关机前若想保证最后一次变更已落盘, 直接调 LCD_ControlPersistProcess() 之后
 * 再延时即可 (本工程未采用: 2s 静默窗口已经覆盖正常关机路径)。
 *===========================================================================*/
void LCD_ControlSnapshotLoad(void);
void LCD_ControlPersistProcess(void);

/*===========================================================================
 * 屏上自检 / 诊断输出
 *
 * 本版硬件没有 UART, 屏幕是唯一的输出通道 —— 启动失败、JEDEC 识别结果等
 * 关键信息直接画在屏上, 便于产线与现场排故。
 *
 * 内置 5x8 点阵字库 (完整 ASCII 0x20~0x7E, 含小写字母), 绘制时按 scale 放大:
 *   scale=1 → 5x8(48 字符/行)   scale=2 → 10x16(24)
 *   scale=3 → 15x24(16 字符/行) scale=4 → 20x32(12)   ← 消息页大字 (上限)
 * 本板是 1.54 英寸 240x240 方形屏 (≈220PPI), 单像素很小, 因此自检页正文用
 * 3 倍、消息页 (CHARGING / PLUG_OUT / BAT_LOW / POWER OFF ...) 用 4 倍。
 *===========================================================================*/
void LCD_ShowBootInfo(uint8_t df_ok);       /* 上电自检页: 版本/时钟/JEDEC/SN/温度/电量/
                                             * DF OK|FAIL + 错误 + 署名页脚 (df_ok = DataFlash
                                             * 上电读写自检结果, 见 User/df_selftest.h) */
void LCD_ShowOverTemp(float celsius);       /* 过温关机提示页 (4 倍大字) */
/* 画字符串: scale = 1~4 (字符尺寸 5*scale x 8*scale), 超出右边界自动截断 */
void LCD_ShowString(uint16_t x, uint16_t y, const char *s,
                    uint16_t fg, uint16_t bg, uint8_t scale);
void LCD_ShowBanner(const char *s, uint16_t fg);   /* 单行 4 倍大字居中 (清屏) */
void LCD_ShowNoFiles(void);   /* [V4.8.31] no valid .cu at boot */
void LCD_ShowPairing(void);   /* [V7.0.0] PAIRING page while unclaimed */

/*---------------------------------------------------------------------------
 * [BLE] transfer progress page (OTA / .cu download)
 *
 *   LCD_TransferBegin()   full page: clears the screen (LCD_Clear ~31 ms) and
 *                         draws label + bar frame + footer, then 0%.
 *   LCD_TransferPercent() redraws only the 4-char percentage field and the
 *                         bar fill (a few ms), so it is safe to call on every
 *                         percent change from the main loop.
 *   LCD_TransferEnd()     leaves the page state (screen is cleared by caller).
 *---------------------------------------------------------------------------*/
void LCD_TransferBegin(const char *label);
void LCD_TransferPercent(uint8_t pct);
void LCD_TransferEnd(void);

/*---------------------------------------------------------------------------
 * 充电 / 电源信息页 (V4.1.0)
 *
 * 排版沿用现有风格: 标题 y=96, 第二行 y=132 居中 (与 LCD_ShowOverTemp 同源)。
 * 三个函数都自带 LCD_Clear(), 调用方只需在显示结束后处理"恢复原画面"。
 *
 *   LCD_ShowChargeInfo(done,pct)  done=0 → "CHARGING"+进度  done=1 → "CHARGE DONE"+100%"
 *                             ⚠ 两页都**不显示百分比**: 插着电时测到的是
 *                               充电端电压 (≈4.2V), 显示了反而误导用户。
 *   LCD_ShowPlugOut(pct)      "PLUG_OUT" + "xx%" —— 拔电 800ms 后采样到的
 *                             真实开路电压对应的百分比, 只有这一页该带数字。
 *   LCD_ShowBatLow()          "BAT_LOW" (下电态短按 / 长按开机电压不足)
 *---------------------------------------------------------------------------*/
void LCD_ShowChargeInfo(uint8_t done, uint8_t pct);
void LCD_ShowPlugOut(uint8_t pct);
void LCD_ShowBatLow(void);

#endif /* __DISPLAY_H__ */
