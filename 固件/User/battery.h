#ifndef __BATTERY_H__
#define __BATTERY_H__

#include "config.h"
#include "debug.h"

/*===========================================================================
 * 电池电压 / 温度 / 充电状态
 *   BAT_ADC  : PA5 = ADC AIN1  (电池 100K+100K 分压 = MCU 端 Vbat/2)
 *   TEMP_ADC : PA4 = ADC AIN0  (NTC 100K 下臂 + 147K 上臂到 3.3V)
 *   CHRG     : PB17 (LGS4056H CHRG, 开漏低有效, 内部上拉)
 *   DONE     : PB8  (LGS4056H DONE, 开漏低有效, 内部上拉)
 *
 *   4056H 的 TEMP 脚未接 MCU → 电池温度保护由本模块 + main.c 的过温关机实现。
 *
 * V4.1.0 阈值与流程 (参数宏见 config.h 的"电池参数"):
 *   百分比 = (V - 3300) * 100 / 900, 钳位 0~100 (纯线性, 无映射表)
 *   低电关机: 每 1s 采样, 连续 3 次 < 3300mV 即确认 → 闪屏三下后关机
 *             → 仍低则确认 (main.c 闪屏三下后关机); 充电中整体豁免。
 *===========================================================================*/

void           BAT_ADC_Init(void);
uint16_t       BAT_GetVoltage_mV(void);
uint8_t        BAT_GetPercentage(void);
float          TEMP_GetCelsius(void);
int16_t        TEMP_GetCelsius_dC(void);
uint8_t        TEMP_Poll(void);          /* 周期调用: 采样+迟滞, 返回 1=过温中 */
uint8_t        TEMP_IsOverTemp(void);    /* 只读当前过温状态 */

/*===========================================================================
 * 充电状态
 *   CHG_Poll()        重新读 PB17/PB8 并更新内部状态 (由 main.c 周期调用)
 *   CHG_GetStatus()   只读当前状态 (0 无电池/未充电, 1 充电中, 2 已充满)
 *   CHG_IsCharging()  CHRG 有效 (插着充电器)
 *   CHG_IsDone()      DONE 有效 (已充满)
 * ⚠ CHG_IsCharging() 是"充电器在不在"的判据 (低电豁免、上电开机提示都用它);
 *   CHG_GetStatus()==CHG_COMPLETE 只在"插着且已充满"时为真。
 *===========================================================================*/
void           CHG_Poll(void);
ChargeStatus_t CHG_GetStatus(void);
uint8_t        CHG_IsCharging(void);
uint8_t        CHG_IsDone(void);

/*===========================================================================
 * 低电开机判定 / 低电轮询
 *
 * BAT_IsOkForOn()   电压 ≥ PWR_ON_MV(3600mV) 才允许从下电态开机
 * BAT_LowPoll()     由 main.c 每 PWR_LOW_POLL_MS(1s) 调用一次, 返回 BAT_LOW_*:
 *                     BAT_LOW_OK        正常 (含充电中豁免 / 电压已回升)
 *                     BAT_LOW_CONFIRMED 已连续 PWR_LOW_DEBOUNCE(3) 次 < PWR_OFF_MV,
 *                                       调用方应立即闪屏三下并关机
 * BAT_LowReset()    手动清零去抖计数 (进入充电等场景)
 *
 * ⚠ V4.1.1 起取消了"暂停负载后复测"(原 BAT_LowConfirm): 两次测量的负载条件
 *   不同会形成"确认→恢复播放→负载上升→再次低电→再复测"的死循环, 设备永远
 *   关不了机; 3.3V 附近几十毫伏的带载压降对判定也没有意义。代价是带载压降
 *   计入判定(等效关机点抬高几十毫伏), 更保守; 迟滞窗口 3.3V↔3.6V 保证不会
 *   反复开关机。
 *===========================================================================*/
#define BAT_LOW_OK           0u
#define BAT_LOW_CONFIRMED    1u

uint8_t        BAT_IsOkForOn(void);
uint8_t        BAT_LowPoll(void);
void           BAT_LowReset(void);

#endif /* __BATTERY_H__ */
