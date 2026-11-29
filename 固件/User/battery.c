#include "battery.h"
#include <math.h>

/*===========================================================================
 * ADC 电压换算 —— 依据 CH587/CH586 数据手册 §15 (PGA 增益与输入范围)
 *
 * 手册给出的换算公式 (单端模式, 见数据手册 PGA 增益说明):
 *      ΔV * A + Vref = 2 * Vref * ADC / 4096
 *      单端: ΔV = (VIN – Vref)
 *   ⇒  VIN = (ADC/2048) * Vref          (A=1, 0dB 时)
 *
 *   表 15-2  PGA 增益选择与输入电压范围 (单端, Vref=1.2V):
 *     -6dB (1/2倍):  理论可测上限 3*Vref = 3.6V, 测量范围 -0.2V~3.6V,
 *                    高精度区 2V~3.4V
 *     0dB  (1倍):    理论可测上限 2*Vref = 2.4V, 测量范围 0V~2.4V,
 *                    高精度区 0V~2.2V
 *   表 26-2: Vref = VINTA = 1.185 / 1.2 / 1.215 V (min/typ/max)
 *
 * 本工程采用 0dB (ADC_PGA_0)。SDK 已提供与手册一致的定点换算函数:
 *     ADC_VoltConverSignalPGA_0dB(adc) = (adc * 1200 + 1024) / 2048   [mV]
 * 直接用它, 不再自己定义满量程常量 (避免与手册脱节)。
 *
 * ⚠ 硬件量程结论 (按 Vref=1.2V / 0dB / 测量上限 2.4V 计算):
 *   · 电池 PA5: 分压 1:2 → 单节锂电 3.0~4.2V 对应 1.5~2.1V, 在 2.4V 之内,
 *     可用; 但 2.2V 以上(≈4.4V 电池)已进入非线性区, 4.25V(≈2.125V) 尚可接受。
 *   · 温度 PA4: NTC 在下臂 + 147K 上臂 (硬件实测接法) → **冷端**才饱和:
 *     0°C 时 Vadc=2.359V 已贴近 2.4V 上限, 约 -0.5°C 以下饱和。
 *     本通道用于**高温监测/过温保护**, 工作区 0~+100°C, 详见 TEMP_GetCelsius。
 *===========================================================================*/

static ChargeStatus_t chg_status = CHG_NO_BATTERY;

/*===========================================================================
 * AIN 通道 → GPIO
 *
 * 引脚表只用到两个模拟通道:
 *     PA5 = AIN1  电池电压
 *     PA4 = AIN0  电池温度
 * 两者都在 GPIOA 的 AIN0~AIN13 组里, 所以只需 A 组映射表。
 *
 * (SDK 例程还有 AIN14~AIN19 在 GPIOC, AIN20/AIN21 在 GPIOB 的分支, 本板
 *  没有这些连接, 故不实现 —— 避免出现硬件上并不存在的引脚。)
 *===========================================================================*/
static const uint32_t ain_pin_a[14] = {
    GPIO_Pin_4,  GPIO_Pin_5,  GPIO_Pin_12, GPIO_Pin_13,
    GPIO_Pin_14, GPIO_Pin_15, GPIO_Pin_3,  GPIO_Pin_2,
    GPIO_Pin_1,  GPIO_Pin_0,  GPIO_Pin_6,  GPIO_Pin_7,
    GPIO_Pin_8,  GPIO_Pin_9,
};

static void ADC_AinGpioCfg(uint8_t ch)
{
    if (ch > CH_EXTIN_13) {
        return;                     /* 本板未使用 AIN14~AIN21 */
    }
    /* 模拟输入: 浮空输入 + 关闭数字输入, 降低功耗与噪声 */
    GPIOA_ModeCfg(ain_pin_a[ch], GPIO_ModeIN_Floating);
    GPIOADigitalCfg(DISABLE, (uint16_t)ain_pin_a[ch]);
}

/* ADC 粗调偏差 */
static signed short adc_calib = 0;

/*===========================================================================
 * 初始化
 *===========================================================================*/
void BAT_ADC_Init(void)
{
    /* 模拟输入引脚 */
    ADC_AinGpioCfg(BAT_ADC_CH);
    ADC_AinGpioCfg(TEMP_ADC_CH);

    /* 充电状态输入: **浮空输入，不配置内部上下拉**。
     * 板上这两个网络已有外部 20K 下拉电阻（LGS4056 开漏输出侧另有上拉/二极管网络）；
     * 若再开内部上拉（CH58x 约 30~50K），与 20K 下拉形成分压 ⇒ 悬空时实测约 1.2V，
     * 落在 CMOS 不确定区（0.3VDD~0.7VDD），读数会随温度和个体漂移，不能作为判据。
     * 只靠外部下拉：LGS4056 不在位/未充电时为确定的低电平，配合低有效读取。 */
    GPIOB_ModeCfg(CHRG_PORT_PIN, GPIO_ModeIN_Floating);
    GPIOB_ModeCfg(DONE_PORT_PIN, GPIO_ModeIN_Floating);

    ADC_RegDeinit();
    Touch_RegDeinit();
    ADC_ExtSingleChSampInit(SAMPLE_CLK_80_OR_104, ADC_PGA_0);
    adc_calib = ADC_DataCalib_Rough();

    /* 丢弃首次转换结果 */
    ADC_ChannelCfg(BAT_ADC_CH);
    ADC_ExcutSingleConver();

    (void)adc_calib;
}

/*===========================================================================
 * 单通道多次采样求平均 (仅本文件使用: 电池电压 / NTC 温度各调一次)
 *===========================================================================*/
static uint16_t ADC_ReadChannel(uint8_t ch)
{
    uint32_t sum = 0;
    uint8_t  i;
    int32_t  v;

    ADC_ChannelCfg(ch);
    ADC_ExcutSingleConver();            /* 丢弃首次 */

    for (i = 0; i < ADC_OVERSAMPLE; i++) {
        sum += ADC_ExcutSingleConver();
    }
    sum /= ADC_OVERSAMPLE;

    /* 叠加粗调偏差 (可为负) */
    v = (int32_t)sum + adc_calib;
    if (v < 0)    v = 0;
    if (v > 4095) v = 4095;

    return (uint16_t)v;
}

/*===========================================================================
 * 电池电压 / 百分比
 *
 * 节点电压用 SDK 的定点换算 (与手册公式一致, 无浮点):
 *     Vadc_mV = ADC_VoltConverSignalPGA_0dB(adc)
 * 电池实际电压 = 节点电压 × 分压比 (100K+100K → 2)
 *===========================================================================*/
uint16_t BAT_GetVoltage_mV(void)
{
    uint16_t adc = ADC_ReadChannel(BAT_ADC_CH);
    uint32_t mv;

    mv = (uint32_t)ADC_VoltConverSignalPGA_0dB(adc) * BAT_ADC_DIV_RATIO;
    if (mv > 65535u) mv = 65535u;
    return (uint16_t)mv;
}

/*---------------------------------------------------------------------------
 * 电池百分比 —— V4.1.0 起改为**纯线性**式 (旧版是 6 点映射表插值)
 *
 *   pct = (V - PWR_OFF_MV) * 100 / (BAT_FULL_MV - PWR_OFF_MV)
 *       = (V - 3300) * 100 / 900
 *   3.30V = 0%   3.60V = 33%   3.95V = 72%   4.20V = 100%
 *
 * 为什么换成线性式: 单节锂电在 3.3~4.2V 区间的开路电压曲线接近直线, 而旧表
 *   在 3.6V 处给 10% 会让"下电态短按看到 BAT_LOW 的 3.6V"与 APP 的 33% 对不上;
 *   统一成一条公式后, 固件所有页面与 APP 显示必然一致 (上板按 §九.7 核对)。
 *
 * 溢出/越界保护:
 *   · mv 是 uint16_t, 先转 uint32_t 再减 → 不会因为 3300 以下出现负数回绕;
 *   · 低于关机点直接 0%, 高于满电点直接 100% (ADC 饱和时不出现 >100);
 *   · 乘 100 用 uint32_t 中间量 (最大 65535*100 = 6553500, 不会溢出);
 *   · ADC 异常/拔电池读 0mV → 走 mv <= PWR_OFF_MV 分支返回 0% (见 §八)。
 *
 * ⚠ OTA 的"电量 ≥50% 才允许重启"门禁 (ble_protocol.c) 沿用本函数 ⇒
 *   50% ≈ 3750mV。与 V4.0.x 的映射表 (50% ≈ 3.84V) 相比略微放宽约 90mV,
 *   方向上只会让原本能升级的场景更宽松, 不会新增误拒。
 *---------------------------------------------------------------------------*/
uint8_t BAT_GetPercentage(void)
{
#if DEBUG_BENCH_MODE && BENCH_BATTERY_FAKE
    /* [bench] no battery populated: report a healthy pack so the OTA
     * gates (APP >=50%, firmware FIN >=50%) can be exercised. */
    return (uint8_t)BENCH_BATTERY_FAKE_PCT;
#endif
    uint16_t mv = BAT_GetVoltage_mV();
    uint32_t pct;

    if (mv <= PWR_OFF_MV) return 0;
    if (mv >= BAT_FULL_MV) return 100;

    pct = (uint32_t)(mv - PWR_OFF_MV) * 100u / BAT_PCT_SPAN_MV;

    if (pct > 100u) pct = 100u;      /* 防御: 公式不变时不可能触发 */
    return (uint8_t)pct;
}

/*===========================================================================
 * NTC 温度 —— 硬件实测接法 (2026-09 用户确认)
 *
 * 电路 (config.h 的 TEMP_NTC_* 与之对应):
 *
 *      3.3V ──[ R_UPPER = 100K + 47K = 147K ]──┬── PA4 (AIN0)
 *                                              └──[ NTC 100K@25°C, B=4250K ]── GND
 *
 *   Vadc = 3.3 * Rntc / (R_UPPER + Rntc)
 *
 * 反解 (由 Vadc 求 Rntc, 一元一次, 无需开方):
 *   Rntc = Vadc * (R_PULLUP + R_SERIES) / (V_RAIL - Vadc)
 *         其中 R_PULLUP + R_SERIES = 100K + 47K = 147K = 上臂总阻值
 *
 * 为什么是 147K 上臂: ADC 0dB 的测量上限 = 2*Vref = 2.4V (数据手册表 15-2,
 * Vref=VINTA=1.2V)。NTC 在下臂时**越冷节点电压越高**, 所以饱和端在低温侧:
 *   原 100K 上臂 → 低于 +6.4°C 就饱和;
 *   147K 上臂    → 低于约 -0.5°C 才饱和, 0~+100°C 全程可用 (本接法)。
 * 本通道的用途是**电池高温监测 → 过温关机**(见 TEMP_Poll), 低温只是附带信息。
 *
 * 工作点 (B=4250, R0=100K): 0°C→2.359V, 25°C→1.336V, 45°C→0.717V,
 *   60°C→0.436V, 85°C→0.194V。R0 用标称 100000 (TEMP_NTC_R0_EFF), 不再做
 *   人为补偿; 若实测与温度计有固定偏差, 再用两点 (25°C / 60°C) 标定 R0 与 B。
 *
 * 饱和/异常判定:
 *   Vadc ≥ 2.38V (留 20mV 余量) → 约 -0.5°C 以下的过冷, 返回 999.0f "饱和"
 *   Vadc ≤ 0.01V                 → 短路/未接, 返回 -999.0f
 *   ⇒ 这两种哨兵值都不会触发过温关机 (见 TEMP_Poll)。
 *   ⚠ V4.11.17 起哨兵值只在本模块内部使用: CMD=0x25 上报时由 ble_protocol.c 的
 *     SendBatteryReply() 换成一个约定的无效值 0x8000 (APP 现行解析得 -3276.8°C,
 *     明显越界), 不再把 ±999.0 当成一个"看起来合法的温度"发出去。
 *     (早期文档写的 "99.9 / -99.9" 是笔误。)
 *===========================================================================*/
float TEMP_GetCelsius(void)
{
    uint16_t adc    = ADC_ReadChannel(TEMP_ADC_CH);
    float    v_adc  = (float)ADC_VoltConverSignalPGA_0dB(adc) / 1000.0f;  /* mV→V */
    const float v_rail = 3.3f;                    /* 分压上拉到 3.3V */
    const float v_sat  = (2.0f * 1.2f) - 0.02f;   /* 2*Vref 上限, 留 20mV 余量 */
    float    r_ntc;
    float    t_k;

    if (v_adc <= 0.01f)  return -999.0f;    /* 短路 / 未接 */
    if (v_adc >= v_sat)  return 999.0f;     /* ADC 饱和: 过冷 */
    if (v_adc >= v_rail) return -999.0f;    /* 异常 (不可能) */

    /* 上拉 + 串联都在 NTC 之外: Rntc = Vadc*(Rpull+Rser)/(Vrail-Vadc) */
    r_ntc = v_adc * (TEMP_NTC_PULLUP + TEMP_NTC_SERIES) / (v_rail - v_adc);
    if (r_ntc <= 0.0f) return -999.0f;

    /* B 参数方程; R0 用按 25°C 工作点反解的等效值 (见 config.h 说明) */
    t_k = 1.0f / (1.0f / TEMP_NTC_T0 + logf(r_ntc / TEMP_NTC_R0_EFF) / TEMP_NTC_B);
    return t_k - 273.15f;
}

int16_t TEMP_GetCelsius_dC(void)
{
    float c = TEMP_GetCelsius();

    if (c < -3276.8f) return -32768;
    if (c >  3276.7f) return  32767;
    return (int16_t)(c * 10.0f);
}

/*===========================================================================
 * 过温状态机 (阈值与说明见 config.h 的"过温关机")
 *
 *   TEMP_Poll()      周期调用 (main.c 每 TEMP_POLL_MS), 带 10°C 迟滞
 *   TEMP_IsOverTemp()查询当前状态, 供协议层拒绝写入/OTA 使用
 *
 * 设计要点:
 *   1) **只有可信读数才参与判断**。TEMP_GetCelsius() 在过冷饱和时返回 +999、
 *      在短路/未接时返回 -999, 这两个哨兵值一律忽略 (维持原状态), 否则
 *      "NTC 没插"会被误判成过温而把设备锁死。
 *   2) 迟滞: ≥60°C 进入, ≤50°C 退出, 避免在阈值附近反复开关背光。
 *   3) 本模块只负责"状态", 关机动作 (停播/关背光/拒写) 由 main.c 与
 *      ble_protocol.c 执行 —— 保持 battery.c 无副作用, 便于单独测试。
 *===========================================================================*/
static uint8_t over_temp = 0;

/* [debug] NTC bring-up diagnostics, readable with the debugger:
 *   g_ntc_adc_raw = raw ADC code of the NTC channel (AIN0 / PA4)
 *   g_ntc_mv      = that code in mV (0 dB PGA, 2*Vref full scale)
 *   g_temp_dc     = decoded temperature in 0.1 C (saturation: +-32767)
 *   g_temp_over   = raw over-temp latch (before the bench bypass) */
volatile uint32_t g_ntc_adc_raw;
volatile int32_t  g_ntc_mv;
volatile int32_t  g_temp_dc;
volatile uint32_t g_temp_over;

uint8_t TEMP_IsOverTemp(void)
{
#if DEBUG_BENCH_MODE && (BENCH_TEMP_ENFORCE == 0)
    /* bench: WCH-Link powered, no battery, thermal path not final ->
     * keep sampling/recording but never stop playback (see config.h) */
    return 0u;
#else
    return over_temp;
#endif
}

uint8_t TEMP_Poll(void)
{
    float c = TEMP_GetCelsius();

    /* diagnostics (one extra ADC read, TEMP_POLL_MS = 2 s) */
    {
        uint16_t adc = ADC_ReadChannel(TEMP_ADC_CH);

        g_ntc_adc_raw = (uint32_t)adc;
        g_ntc_mv      = (int32_t)ADC_VoltConverSignalPGA_0dB(adc);
        g_temp_dc     = (c >= 900.0f) ? 32767
                      : (c <= -900.0f) ? -32768
                      : (int32_t)(c * 10.0f);
        g_temp_over   = (uint32_t)over_temp;
    }

    /* 哨兵值 (饱和/故障) 不参与状态切换 */
    if (c >= 900.0f || c <= -900.0f) {
        return over_temp;
    }

    if (!over_temp) {
        if (c >= TEMP_OVER_SHUTDOWN_C) {
            over_temp = 1;
        }
    } else {
        if (c <= TEMP_OVER_RECOVER_C) {
            over_temp = 0;
        }
    }
    return over_temp;
}

/*===========================================================================
 * 充电状态
 *   chrg 有效(低) & done 无效  → 充电中
 *   chrg 无效      & done 有效 → 已充满
 *   其他                        → 无电池 / 未充电
 *===========================================================================*/
ChargeStatus_t CHG_GetStatus(void)
{
    return chg_status;
}

uint8_t CHG_IsCharging(void)
{
    return (chg_status == CHG_CHARGING) ? 1u : 0u;
}

uint8_t CHG_IsDone(void)
{
    return (chg_status == CHG_COMPLETE) ? 1u : 0u;
}

/* [debug] raw charger pin levels (active-low normalised), readable via debugger */
volatile uint8_t g_chg_raw_chrg;
volatile uint8_t g_chg_raw_done;
volatile uint8_t g_chg_status_dbg;

void CHG_Poll(void)
{
    uint8_t chrg  = CHG_READ();
    uint8_t done  = DONE_READ();

    g_chg_raw_chrg = chrg;
    g_chg_raw_done = done;

    if (chrg && !done) {
        chg_status = CHG_CHARGING;
    } else if (!chrg && done) {
        chg_status = CHG_COMPLETE;
    } else {
        /* 双高 = 未插充电器; 双低 = LGS4056 未装/连线断开(台架正常工况)。
         * 后者绝不能被当成"充电中"或"已充满" —— 旧实现 0x27 只判 CHRG 低就会误报。 */
        chg_status = CHG_NO_BATTERY;
    }
    g_chg_status_dbg = (uint8_t)chg_status;
}

/*===========================================================================
 * 低电流程 (运行态) —— 判定与去抖都在本模块, 关机动作在 main.c
 *
 * 两态返回值见 battery.h 的 BAT_LOW_OK / BAT_LOW_CONFIRMED。
 *
 * ⚠ 本模块只做"判定", 不做关机动作 —— 闪屏、上报、进下电全部在 main.c 的
 *   PWR_CheckLowBattery() 里。
 * ⚠ V4.1.1 起没有"带载复测"了 (原因见 battery.h 与 config.h 的说明):
 *   复测会形成"确认→恢复播放→负载上升→再次低电"的死循环。
 *===========================================================================*/
static uint8_t low_count = 0;      /* 连续低于关机点的次数 */

void BAT_LowReset(void)
{
    low_count = 0;
}

/*---------------------------------------------------------------------------
 * 判定能否从下电态开机: V ≥ PWR_ON_MV (3600mV)
 *
 * ⚠ 与关机点 3300mV 之间刻意留 300mV 迟滞 (见 config.h 的说明):
 *   开机点更高, 保证"刚因为低电关机"的设备按不亮, 也不会在 3.3~3.6V 之间
 *   反复开机→关机。ADC 读 0 (拔电池) 自然落在 < 3600 一侧, 拒绝开机。
 *---------------------------------------------------------------------------*/
uint8_t BAT_IsOkForOn(void)
{

#if DEBUG_BENCH_MODE
    return 1;   /* 调试台架：无电池，禁止因电量判死 */
#endif
    return (BAT_GetVoltage_mV() >= PWR_ON_MV) ? 1u : 0u;
}

/*---------------------------------------------------------------------------
 * 低电轮询: 由 main.c 每 PWR_LOW_POLL_MS (1s) 调用一次
 *
 *   1) 充电中/已充满 → 直接豁免并清零计数 —— 充电时读到的 ≈4.2V 是充电端
 *      电压, 不代表电池真实电量; 而且插着充电器本来就不该关机;
 *   2) 连续 PWR_LOW_DEBOUNCE(3) 次低于 PWR_OFF_MV 才确认, 滤掉单次异常采样;
 *   3) 电压回升 (哪怕只回到 3300mV 以上一次) 就把计数清零 —— 计数只统计
 *      **连续**的低压, 不做跨样本累积;
 *   4) 不做"暂停负载后复测": 见 battery.h 的说明 (会死循环)。
 *
 * 充电豁免判据 = CHG_IsCharging() || CHG_IsDone() (两者都表示"插着充电器"),
 * 它们读的是 CHG_Poll() 刚维护好的快照; main.c 在调用本函数之前刚跑过
 * CHG_Poll(), 所以这里的快照就是本次采样时刻的实况。
 *---------------------------------------------------------------------------*/
uint8_t BAT_LowPoll(void)
{
#if DEBUG_BENCH_MODE
    return 1;   /* 调试台架：无电池，禁止因电量判死 */
#endif

    if (CHG_IsCharging() || CHG_IsDone()) {   /* 插着充电器: 豁免 */
        low_count = 0;
        return BAT_LOW_OK;
    }

    if (BAT_GetVoltage_mV() < PWR_OFF_MV) {
        if (low_count < PWR_LOW_DEBOUNCE) {
            low_count++;
        }
    } else {
        low_count = 0;
        return BAT_LOW_OK;
    }

    if (low_count >= PWR_LOW_DEBOUNCE) {
        low_count = 0;                        /* 交棒给调用方关机, 计数复位 */
        return BAT_LOW_CONFIRMED;
    }
    return BAT_LOW_OK;
}
