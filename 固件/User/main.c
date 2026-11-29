#include "config.h"
extern void BLE_AdvWatchdog(void);

#include "debug.h"
#include "display.h"
#include "battery.h"
#include "flash_w25q64.h"
#include "animation.h"
#include "ble_protocol.h"
#include "ble_gatt.h"
#include "pairing.h"
#include "ota.h"
#include "df_selftest.h"
#include "signal_boost.h"
#include "CH58xBLE_LIB.h"
#include "HAL.h"

/*===========================================================================
 * BLE 协议栈内存堆
 *   HAL/MCU.c 的 CH58x_BLEInit() 把 cfg.MEMAddr 指向这里。
 *   大小由 .cproject 的 BLE_MEMHEAP_SIZE (=6144) 决定 → MEM_BUF[1536]。
 *   官方例程把它定义在各自的 <x>_main.c 里, 本工程同样放在 main.c。
 *===========================================================================*/
__attribute__((aligned(4))) uint32_t MEM_BUF[BLE_MEMHEAP_SIZE / 4];

/*===========================================================================
 * 引脚策略: **只配置 CH586M引脚表.txt 里出现的引脚, 其余一律不动**
 *
 * 引脚表里出现的 GPIO 一共 19 个 (含 SWD), 全部有明确用途:
 *
 *   PA9  背光PWM        → LCD_Panel_Init()            (TMR0/PWM0)
 *   PA0  屏幕SCK        → LCD_Panel_Init()            (SPI1 硬件)
 *   PA1  屏幕MOSI       → LCD_Panel_Init()            (SPI1 硬件)
 *   PA2  屏幕MISO       → LCD_Panel_Init()            (SPI1 硬件, 输入上拉)
 *   PA6  屏幕CS         → LCD_Panel_Init()            (软件 GPIO 片选)
 *   PA10 屏幕DCX        → LCD_Panel_Init()
 *   PA11 屏幕复位       → LCD_Panel_Init()
 *   PA4  电池温度ADC    → BAT_ADC_Init()        (AIN0, 模拟)
 *   PA5  电池电压ADC    → BAT_ADC_Init()        (AIN1, 模拟)
 *   PB4  按键           → GPIO_BTN_Init()        (GPIOB 端口中断, GPIO_B_IRQn)
 *   PB8  4056H DONE     → BAT_ADC_Init()        (输入上拉; 充电检测 100ms 轮询)
 *   PB16 4056H CHRG     → BAT_ADC_Init()        (输入上拉; PB16~PB21 无中断能力, 走轮询)
 *   PB18 W25 CS         → W25_Init()
 *   PB19 W25 SCK        → W25_Init()
 *   PB0  W25 IO0        → W25_Init()
 *   PB1  W25 IO1        → W25_Init()
 *   PB21 W25 IO2        → W25_Init()
 *   PB20 W25 IO3        → W25_Init()
 *   PB14 DEBUG(单线)    → **不做任何配置**, 芯片侧是 SWD 调试/烧录脚; ⚠ 本板未引出
 *
 * 引脚表之外的引脚 (PA3/PA7/PA8/PA12~PA15/PB2~PB5/PB7/PB9~PB16/PB22/PB23/PC*)
 * 一律保持复位默认状态, 不去配置 —— 避免引入硬件上并不存在的连接。
 * 各外设自己的引脚在对应模块的 Init 里配置, 见上表右列;
 * 因此 main() 里不需要"总引脚初始化"函数 (曾有一个空实现的
 * GPIO_PeriphPins_Init(), 已删除)。
 *===========================================================================*/

/*===========================================================================
 * 按键 (PB4) —— GPIO 中断驱动, 主循环只做去抖与动作
 *
 * 电气 (V4.28.0 按实测修正): **常态高电平、按下拉低** —— 内部上拉, 按下接地。
 *           旧版引脚表写的"按下高触发"是硬件改版前的口径; 极性统一由 config.h 的
 *           BTN_ACTIVE_HIGH 决定 (现为 0)。
 *
 * 事件通路: 端口中断 GPIOB_IRQHandler() 只置事件标志并把该引脚下一次触发的
 *           边沿换成对侧; BTN_Process() 在主循环里做去抖与判定 —— 全程不阻塞,
 *           也不再有"按住不放就把主循环卡住"的等待循环。
 *
 * 按键语义 (V4.1.0 重构, V4.27.0 增加休眠):
 *   运行态  短按 = 暂停/继续播放;  长按 ≥3s = **进入休眠 (低功耗, RAM 保留)**
 *   休眠态  长按 ≥3s = 唤醒并恢复休眠前的播放/暂停状态; 短按只"醒一下就睡回去"
 *   下电态  短按 = 只显示信息页;   长按 ≥3s = 电压够则开机, 不够显示 BAT_LOW
 * 下电态的按键不在这里处理 —— 下电模式下 MCU 不执行代码, 按键只会唤醒并触发
 *   GRWSM 复位, 由 main() 最前面的 PWR_EarlyWake() 分流 (见该函数)。
 *
 * 充电 (V4.1.0): 插电/拔电**不改变电源态**。运行态靠 CHG_POLL_MS(100ms) 轮询
 *   捕获跳变, 显示信息页 3s 后回到原播放/暂停状态; 下电态靠 RTC 2s 周期唤醒轮询。
 *
 *   ⚠ 为什么充电检测用轮询而不是 GPIO 中断 (依据: 手册 §7.2 注记 + SFR):
 *     端口 B 的中断寄存器是 **16 位** (R16_PB_INT_EN/MODE/PNEDGE/IF), 且注记写明
 *     "R16_PB_INT_EN[9:8] 由 RB_PIN_INTX 选择对应 PB[23:22] 或 PB[9:8]" ——
 *     即 **PB16~PB21 没有端口中断能力**。本板 CHRG = **PB16**, 配中断无效
 *     (GCC 也会给 -Woverflow 警告: 0x20000 写进 16 位寄存器被截成 0);
 *     DONE = PB8 虽有中断位但与 PB22 复用 8/9 位, 需先配 RB_PIN_INTX。
 *     两个充电信号因此统一走 100ms 轮询 (一次只读两个 GPIO, 开销可忽略):
 *     跳变延迟 ≤100ms, 对"插上/拔下充电器亮一下"的体验完全够用, 也不引入
 *     复用位的配置风险。
 *
 * 休眠 (V4.27.0): 长按 → PWR_SleepCore(): ANIM_Pause + 关显示/背光 + 断 BLE →
 *       LowPower_Sleep(RAM 保留) → 唤醒源 = PB4 按下沿 + RTC 16s 周期 (喂 IWDG);
 *       休眠中继续长按 ≥3s 才正式唤醒 (屏幕回到原帧, 动画从原记录继续)。
 * 关机 (下电, ≈0.6uA): 只剩**低电/过温/早启动静默回下电**这些自主路径会走
 *       PWR_ShutdownCore(); 长按不再下电。唤醒源/GRWSM 复位逻辑不变。
 *       关机标志写在 R8_GLOB_RESET_KEEP (跨软件/看门狗/唤醒复位保持), 因此
 *       即使下电模式下 IWDG 仍在计数把芯片复位, 设备也会立刻再次静默关机。
 *===========================================================================*/

/* 中断 → 主循环 的事件标志 (只有 ISR 写这两个) */
static volatile uint8_t btn_ev_press   = 0;
static volatile uint8_t btn_ev_release = 0;

/* 按键状态机 */
#define BTN_S_IDLE      0   /* 空闲 */
#define BTN_S_HELD      1   /* 已按下, 正在计时 (可能升级为长按) */
#define BTN_S_REL_WAIT  2   /* 已松开, 等去抖窗口结束再判定短按 */
#define BTN_S_LOCK      3   /* 上一次长按没执行(如传输中), 或开机时已被按住 */

static uint8_t  btn_state      = BTN_S_IDLE;
static uint32_t btn_press_us   = 0;
static uint32_t btn_release_us = 0;

/* [V7.0.0] Multi-click detection (5 rapid clicks = re-pair).
 * A single click is dispatched only after BTN_MULTI_CLICK_GAP_MS expires, so
 * 5 fast clicks do not toggle play/pause 5 times before the re-pair fires. */
static uint8_t  btn_click_cnt   = 0;
static uint32_t btn_click_last_us = 0;

/*===========================================================================
 * 充电状态机 (运行态) —— 只在**跳变**时显示信息页
 *
 * R3-D R5: 旧实现是**阻塞**的 (DEBOUNCE 分支里 Delay_Ms(200) 去抖 + 拔电再
 *   Delay_Ms(800) 等端电压 + 旧 PWR_ShowInfoPage 内 Delay_Ms(3000) 被 debug.c:77
 *   的单次上限截成 1000ms), 插拔一次最长 ≈2.0s 不跑 TMOS。传输期 APP 每 300ms
 *   判一次 ACK 超时 (FileTransferManager.kt:54), 表现为成串重传、进度短暂停住。
 *
 * 现在拆成非阻塞状态机: 所有等待都用 SYS_GetSysTickCnt() 判期, 主循环每轮只推进
 * 一步; 最重的一步是画信息页 (LCD_Clear ≈31ms + 文字) 或 ANIM_Process (~35ms),
 * 都远小于 300ms。信息页停留时间按 PWR_SHOW_* 的毫秒数**真实计时** ——
 * 不再经过 Delay_Ms, 因此不会被 1000ms 上限静默截断 (运行态 3s 真的是 3s)。
 *===========================================================================*/
#define PWR_INFO_IDLE            0   /* 无跳变 */
#define PWR_INFO_DEBOUNCE        1   /* 沿已到, 等 CHG_DEBOUNCE_MS 确认不是抖动 */
#define PWR_INFO_PLUGOUT_SAMPLE  2   /* 拔电后等端电压回落 PWR_PLUGOUT_SAMPLE_MS */
#define PWR_INFO_SHOW            3   /* 信息页显示中 (TMOS/擦除/看门狗照跑) */
#define PWR_INFO_RESTORE         4   /* 退出信息页, 恢复原画面 (暂停态最多补画 6 帧) */

#define PWR_INFO_RESTORE_FRAMES  6u  /* 暂停态临时恢复时补画的帧数 (与原实现一致) */

static ChargeStatus_t chg_last_snap = CHG_NO_BATTERY;  /* 上次的稳定状态 */
static uint8_t        pwr_info_state = PWR_INFO_IDLE;
static uint8_t        pwr_info_was_playing = 0;        /* 进信息页前是否在播放 */
static uint8_t        pwr_info_temp_resume = 0;        /* 进页前是手动暂停态 */
static uint8_t        pwr_info_restore_frames = 0;
static uint8_t        pwr_info_event = 0;              /* 0x31 事件码 */
static uint32_t       pwr_info_deadline = 0;           /* 当前状态的到期 tick */

/*===========================================================================
 * 运行态充电跳变处理 (PWR_InfoPageStart 在本文件后面定义)
 *===========================================================================*/
static void PWR_InfoPageStart(uint8_t kind, uint8_t param, uint8_t pct, uint32_t ms);

/*---------------------------------------------------------------------------
 * 按键初始化: 输入模式 + 端口中断 + PFIC 使能
 *
 * 若此刻按键已经被按住 (长按开机确认阶段正是这种情况), 绝不能再产生一次
 * "按下"事件 —— 否则开机后立刻又会被判定成长按关机。所以:
 *   · 先清掉唤醒时可能挂起的中断标志;
 *   · 当前为按下态时把下一次触发改成"松开"沿, 并直接进 LOCK 状态,
 *     必须先松手一次才允许新的短按/长按。
 *---------------------------------------------------------------------------*/
static void GPIO_BTN_Init(void)
{
#if BTN_ACTIVE_HIGH
    GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_PD);
#else
    GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_PU);
#endif

    GPIOB_ClearITFlagBit(BTN_PIN);           /* 清掉唤醒时可能遗留的挂起标志 */

    btn_ev_press   = 0;
    btn_ev_release = 0;

    if (BTN_PRESSED()) {
        btn_state = BTN_S_LOCK;
        GPIOB_ITModeCfg(BTN_PIN, BTN_IT_RELEASE_EDGE);
    } else {
        btn_state = BTN_S_IDLE;
        GPIOB_ITModeCfg(BTN_PIN, BTN_IT_PRESS_EDGE);
    }

    PFIC_EnableIRQ(GPIO_B_IRQn);             /* 只有按键用端口中断 (CHRG 走轮询) */
}

/*---------------------------------------------------------------------------
 * PB4 (按键) 端口中断
 *
 * ⚠ 端口 B 只有 PB0~PB15(其中 [9:8] 与 PB[23:22] 复用) 有中断能力,
 *   充电脚 PB16 不在其中 ⇒ 本 ISR **只服务按键** (见文件头的说明)。
 *---------------------------------------------------------------------------*/
__INTERRUPT
__HIGH_CODE
void GPIOB_IRQHandler(void)
{
    if (GPIOB_ReadITFlagBit(BTN_PIN) == 0) return;

    GPIOB_ClearITFlagBit(BTN_PIN);

    if (BTN_PRESSED()) {
        GPIOB_ITModeCfg(BTN_PIN, BTN_IT_RELEASE_EDGE);
        btn_ev_press = 1;
    } else {
        GPIOB_ITModeCfg(BTN_PIN, BTN_IT_PRESS_EDGE);
        btn_ev_release = 1;
    }
}

/*---------------------------------------------------------------------------
 * 关机核心: (可选提示) → 停播/关屏/关背光 → 断 BLE → 记魔数 → 配唤醒源 → 下电
 *
 * @param peripherals_ready  外设是否已初始化。
 *        0 = 运行在 main() 最前面 (只配了时钟/按键/ADC), 此时不能碰动画/BLE;
 *        1 = 正常运行期, 走完整收尾 + 关机前的 0x27/0x31 上报。
 * 本函数**不返回** —— 唤醒后是 GRWSM 复位, 从 main() 重新执行。
 *---------------------------------------------------------------------------*/
static void PWR_ShutdownCore(uint8_t peripherals_ready)
{
    uint8_t i;

#if DEBUG_BENCH_MODE
    /* 调试台架：禁止进入下电模式（WCH-Link 供电，下电=调试接口断电失联）。 */
    (void)peripherals_ready;
    IWDG_FEED();
    return;
#endif

    if (peripherals_ready) {

        /* 关机前把"已进入关机流程"告诉 APP (bit4), 低电路径的 0x31 事件 5
         * 由调用方在此之前发出 (见 PWR_CheckLowBattery)。 */
        PROTOCOL_SetShuttingDown(1);
        PROTOCOL_SendStatusReport();

        LCD_ShowBanner("POWER OFF", 0xFFFF);   /* 4 倍大字居中 (内部已清屏) */
        Delay_Ms(PWR_SHOW_OFF_MS);            /* 让用户看到反馈 */

        /* 1) 停播 + 关显示 + 关背光: 关显示后屏内部升压停止, 避免残影与额外漏电 */
        ANIM_Stop();
        LCD_Clear(0x0000);
        LCD_DisplayOff();
        LCD_Backlight_HardOff();

        /* 2) 主动断开 BLE (APP 立刻看到断连, 不用等监督超时);
         *    给它几十毫秒, 让 TMOS 把上面两帧与断连包真正发出去 */
        BLE_ShutdownPrep();
        for (i = 0; i < 10; i++) {
            IWDG_FEED();
            TMOS_SystemProcess();
            Delay_Ms(10);
        }

        PROTOCOL_SetShuttingDown(0);          /* 万一没下电成功, 不留脏状态 */
    }

    /* 3) 记下"已关机 + 状态快照": 高 4 位 = 魔数 0xA, 低 4 位 = 充电状态快照。
     *    该寄存器跨软件复位/看门狗复位/唤醒复位都保持 (手册 §4.3)。 */
    {
        uint8_t snap = 0;

        if (CHG_READ())  snap |= PWR_SNAP_CHG;
        if (DONE_READ()) snap |= PWR_SNAP_DONE;
        PWR_SNAP_SET(snap);
    }

    /* 4) 唤醒源: 按键"按下沿" + RTC 2s 周期 (轮询下电态的充电状态)。
     *    两者是**独立**唤醒源, 不受手册 §7.2"多 I/O 边沿唤醒"约束影响。 */
    sys_safe_access_enable();
    R8_SLP_WAKE_CTRL &= (uint8_t)~RB_GPIO_EDGE_WAKE;  /* 只要单边沿, 不要"任意沿" */
    sys_safe_access_disable();

    GPIOB_ClearITFlagBit(BTN_PIN);
    GPIOB_ITModeCfg(BTN_PIN, BTN_IT_PRESS_EDGE);
    PFIC_EnableIRQ(GPIO_B_IRQn);
    PWR_PeriphWakeUpCfg(ENABLE, RB_SLP_GPIO_WAKE, Short_Delay);  /* 含短路冲事件记忆 */
    sys_safe_access_enable();
    R8_SLP_WAKE_CTRL |= RB_GPIO_WAKE_MODE;    /* 边沿唤醒(按极性), 不是电平唤醒 */
    sys_safe_access_disable();

    /* RTC 周期唤醒: 先清残留标志再开周期, 否则可能刚进下电就被旧标志唤醒。
     * ⚠ 绝不在下电态把 CHRG 配成 GPIO 唤醒源 (会与按键抢占, 见 config.h)。 */
    RTC_ClearITFlag(RTC_TMR_EVENT);
    RTC_TMRFunCfg(PWR_RTC_WAKE_PERIOD);
    PWR_PeriphWakeUpCfg(ENABLE, RB_SLP_RTC_WAKE, Short_Delay);

    /* 5) 进下电模式: 所有电源域断电 ≈0.6uA; 唤醒后 PMU 执行 GRWSM 全局复位 */
    LowPower_Shutdown(0);

    while (1) { }                             /* 正常不会执行到这里 */
}

/*---------------------------------------------------------------------------
 * 正常开机: 清掉"已关机"魔数, 并把下电期用过的 RTC 周期唤醒关掉
 *
 * ⚠ 必须关: 否则运行期 RTC 仍每 2s 置一次 TMR 标志, 将来某次下电/睡眠会
 *   被这个残留配置立刻唤醒 (表现为"关机后马上又醒")。清标志 + 关周期 + 关
 *   唤醒源三件一起做 (顺序: 先关使能, 再清标志)。
 *---------------------------------------------------------------------------*/
static void PWR_EnterNormalMode(void)
{
    PWR_PeriphWakeUpCfg(DISABLE, RB_SLP_RTC_WAKE, Short_Delay);
    RTC_ModeFunDisable(RTC_TMR_MODE);
    RTC_ClearITFlag(RTC_TMR_EVENT);

    SYS_ResetKeepBuf(0);                      /* 清魔数 = 正式开机 */
}

/*---------------------------------------------------------------------------
 * 运行态信息页 (V4.1.0; R3-D R5 改非阻塞状态机)
 *
 * kind: 0 = 充电页, 1 = 拔电页 (param = 百分比), 2 = 低电页 (BAT_LOW)
 * 行为: 记住原播放状态 → 暂停 (冻结画面, **绝不能用 ANIM_Stop**: 它会卸载文件)
 *       → 清屏画信息页 → 停留 ms → 恢复。
 *
 * ⚠ UX 细节 (已选定方案 a): 用户**手动暂停**后插/拔充电器时, 暂停态下
 *   ANIM_Process() 直接 return, 信息页结束后屏幕会一直是黑的, 用户会以为
 *   设备坏了。所以这里对"原本暂停"的情形在页后临时恢复播放, 画 6 帧再暂停回去。
 *   过温停播 (ANIM_IDLE) 时不碰动画 —— 那条路径由过温逻辑自己管。
 *
 * ⚠ 本函数只做"进页面"这一步 (清屏 + 画字, ≈31~50ms); 停留由
 *   PWR_HandleChargeState() 的 PWR_INFO_SHOW 状态按 tick 计时, 主循环照跑。
 *   恢复也拆开: 在播 → 立即 Resume; 手动暂停 → 进 PWR_INFO_RESTORE,
 *   每轮主循环画一帧 (≤35ms), 6 帧后暂停 —— 任意一步都 ≤300ms (R3-D R5)。
 *---------------------------------------------------------------------------*/
/* 充电页进度: 充电中钳 99% (CV 段端电压先到 4.2V, 不能显示 100% 还在充) */
static uint8_t PWR_ChargePctForDisplay(void)
{
    uint8_t pct = BAT_GetPercentage();

    return (pct > 99u) ? 99u : pct;
}

static void PWR_InfoPageStart(uint8_t kind, uint8_t param, uint8_t pct, uint32_t ms)
{
    pwr_info_was_playing = (ANIM_IsReady() && ANIM_GetStatus() == ANIM_PLAYING) ? 1u : 0u;
    pwr_info_temp_resume = (!pwr_info_was_playing &&
                            ANIM_IsReady() &&
                            ANIM_GetStatus() == ANIM_PAUSED) ? 1u : 0u;

    if (ANIM_IsReady() && ANIM_GetStatus() != ANIM_IDLE) {
        ANIM_Pause();                         /* 冻结画面 (保住播放位置) */
    }

    switch (kind) {
        case 1:  LCD_ShowPlugOut(param);      break;
        case 2:  LCD_ShowBatLow();            break;
        default: LCD_ShowChargeInfo(param, pct); break;   /* param=是否已充满, pct=进度 */
    }

    pwr_info_deadline = SYS_GetSysTickCnt() + SYS_TICKS(ms);
    pwr_info_state    = PWR_INFO_SHOW;
}

/* 信息页结束的公共收尾: 更新快照 + 上报 0x27/0x31 (顺序与原实现一致) */
static void PWR_InfoDone(void)
{
    pwr_info_state = PWR_INFO_IDLE;
    chg_last_snap  = CHG_GetStatus();
    PROTOCOL_SendStatusReport();          /* 0x27: 状态位变了 */
    PROTOCOL_SendEvent(pwr_info_event,
                       (pwr_info_event == EVT_PLUG_OUT) ? BAT_GetPercentage() : 0u);
}

/* 信息页停留结束: 恢复原画面。暂停态转 RESTORE, 其余直接收尾。 */
static void PWR_InfoPageFinish(void)
{
    ANIM_InvalidateScreen();              /* 屏被外部清过 → 下次必须整屏重画 */

    if (pwr_info_was_playing) {
        ANIM_Resume();
    } else if (pwr_info_temp_resume) {
        /* 复现被冻结的那一帧 (方案 a): 临时恢复 → 分轮画 6 帧 → 再暂停 */
        ANIM_Resume();
        pwr_info_restore_frames = PWR_INFO_RESTORE_FRAMES;
        pwr_info_state = PWR_INFO_RESTORE;
        return;
    }
    PWR_InfoDone();
}

/* 到点判据: tick 是 32 位自由计数, 用有符号差处理回绕 (≈286s 才绕一圈,
 * 而本状态机最长一档只有 3s, 不存在跨半周期比较) */
static uint8_t PWR_InfoDue(uint32_t now, uint32_t deadline)
{
    return ((int32_t)(now - deadline) >= 0) ? 1u : 0u;
}

/*---------------------------------------------------------------------------
 * 运行态充电跳变处理 (主循环每轮调用; 非阻塞)
 *
 * 判定链:
 *   1) CHG_POLL_MS(100ms) 轮询发现快照变了 → 进 DEBOUNCE, 等 CHG_DEBOUNCE_MS 再读一次实况;
 *   2) 抖动 (读回与快照一致) → 丢弃, 不显示任何东西;
 *   3) 确认变化 → 插电显示 CHARGING 3s / 充满显示 CHRG_DONE 3s /
 *      拔电先等 PWR_PLUGOUT_SAMPLE_MS 让端电压回落, 再采样显示 PLUG_OUT xx%;
 *   4) 变化后把 chg_last_snap 更新为新状态, 所以同一次跳变只会显示一遍。
 *
 * ⚠ 触发源只有轮询: CHRG = PB16 落在"无端口中断能力"的 PB16~PB21 区间,
 *   只能靠 CHG_POLL_MS(100ms) 发现快照变化 (见文件头的说明)。
 * ⚠ 单次阻塞上限 (R3-D R5): 画信息页 ≈31~50ms / ANIM_Process ≈35ms, 均 ≤300ms;
 *   信息页停留 3s 期间 TMOS、擦除状态机、看门狗都在正常跑。
 *---------------------------------------------------------------------------*/
static void PWR_HandleChargeState(void)
{
    ChargeStatus_t seen;
    uint32_t       now = SYS_GetSysTickCnt();

    switch (pwr_info_state) {
        case PWR_INFO_IDLE:
            if (CHG_GetStatus() != chg_last_snap) {
                pwr_info_state    = PWR_INFO_DEBOUNCE;
                pwr_info_deadline = now + SYS_TICKS(CHG_DEBOUNCE_MS);
            }
            return;

        case PWR_INFO_DEBOUNCE:
            if (!PWR_InfoDue(now, pwr_info_deadline)) return;

            CHG_Poll();                       /* 去抖后重新取实况, 不用旧快照 */
            seen = CHG_GetStatus();

            if (seen == chg_last_snap) {
                pwr_info_state = PWR_INFO_IDLE;
                return;                       /* 抖动: 什么都不显示 */
            }

            if (seen == CHG_CHARGING) {
                pwr_info_event = EVT_CHARGE_START;
                PWR_InfoPageStart(0, 0, PWR_ChargePctForDisplay(), PWR_SHOW_CHG_MS);  /* CHARGING+进度 */
            } else if (seen == CHG_COMPLETE) {
                pwr_info_event = EVT_CHARGE_DONE;
                PWR_InfoPageStart(0, 1, 100u, PWR_SHOW_DONE_MS);  /* CHARGE DONE+100% */
            } else {
                /* 拔电: 端电压还挂在高位, 等它回落到真实开路电压再采样 */
                pwr_info_event    = EVT_PLUG_OUT;
                pwr_info_state    = PWR_INFO_PLUGOUT_SAMPLE;
                pwr_info_deadline = now + SYS_TICKS(PWR_PLUGOUT_SAMPLE_MS);
            }
            return;

        case PWR_INFO_PLUGOUT_SAMPLE:
            if (!PWR_InfoDue(now, pwr_info_deadline)) return;
            CHG_Poll();
            PWR_InfoPageStart(1, BAT_GetPercentage(), 0u, PWR_SHOW_PLUGOUT_MS);
            return;

        case PWR_INFO_SHOW:
            if (!PWR_InfoDue(now, pwr_info_deadline)) return;
            PWR_InfoPageFinish();
            return;

        case PWR_INFO_RESTORE:
            if (pwr_info_restore_frames > 0u) {
                ANIM_Process();               /* 每轮一帧 (≤35ms), 不整段阻塞 */
                pwr_info_restore_frames--;
                return;
            }
            ANIM_Pause();
            PWR_InfoDone();
            return;

        default:
            pwr_info_state = PWR_INFO_IDLE;
            return;
    }
}

/*===========================================================================
 * 早启动分支 PWR_EarlyWake() —— 下电态的按键/充电交互全在这里
 *
 * 调用位置: main() 里"时钟 → Delay_Init → ErrorCounters_Init → GPIO_BTN_Init
 *           → BAT_ADC_Init + CHG_Poll → **本函数** → 正常初始化"。
 * 依赖: 只有时钟/延时/按键 GPIO/ADC —— **不能**碰 LCD/W25/BLE/动画, 因为这时
 *       它们还没初始化 (唯一的例外是本函数内部按需调用 LCD_Panel_Init(),
 *       用 PWR_EarlyWakeShow() 包住, 显示完立刻关显示+关背光再回下电)。
 *
 * 判定顺序 (见DESIGN_按键_电源_充电_V4.1.md§二):
 *   0) 没有"已关机"魔数 → 冷启动/正常复位, 直接返回, 什么都不做;
 *   1) 按键正被按住 → 长按确认: ≥3s 且 V ≥ 3600mV → 开机 (清魔数, 关 RTC 唤醒);
 *                      ≥3s 但 V < 3600mV → BAT_LOW 2s → 回下电;
 *                      提前松手 → 按"下电态短按"处理 (信息页, 绝不开机);
 *   2) 按键没被按住 (RTC 周期唤醒 / 下电期被 IWDG 复位) → 比对充电快照:
 *        刚插上 → CHARGING 3s; 刚充满 → CHRG_DONE 3s;
 *        刚拔掉 → 等 800ms 采样 → PLUG_OUT xx% 3s;
 *        无变化 → **不初始化 LCD**, 直接回下电 (每轮只花几毫秒)。
 *
 * 任何非"确认开机"的分支最后都会落到 PWR_ShutdownCore(0) (不返回)。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * 下电态的信息页: 按需点屏 → 显示 → 关显示/关背光
 *
 * 与运行态的 PWR_InfoPageStart/PWR_HandleChargeState 是两套东西, 刻意不合并:
 *   · 这里**必须**自己初始化 LCD (main() 还没走到 LCD_Panel_Init), 而且显示完
 *     要把显示与背光都关掉, 否则这 3s 里屏幕与背光一直亮着 (几十 mA), 而且
 *     下电态的静态电流会从 ≈0.6uA 变成"一直亮屏"的量级 —— 一晚上就把电池放光。
 *   · 这里**绝不能**碰动画模块 (TMR1 未初始化, 文件也没加载)。
 *---------------------------------------------------------------------------*/
static void PWR_EarlyWakeShow(uint8_t kind, uint8_t param, uint8_t pct, uint32_t ms)
{
    DBG_BREAD(0, 8);          /* 即将 LCD_Panel_Init */
    LCD_Panel_Init();                     /* 含背光 PWM 初始化 + 清屏 (按快照的档位) */
    DBG_BREAD(0, 9);          /* LCD 初始化完成 */
    LCD_DisplayOn();
    /* 用 GetOn/On 这一对而不是无条件 On(): 尊重用户存的"关背光"; 这里不判忙
     * (下电态的提示页必须看得见), 因此只看开关位与档位。 */
    if (LCD_Backlight_GetOn()) {
        LCD_Backlight_On();
    } else {
        LCD_Backlight_Off();          /* 尊重用户"背光关": 下电态信息页也不点亮 */
    }

    switch (kind) {
        case 3:  LCD_ShowBatLow();            break;   /* BAT_LOW   */
        case 2:  LCD_ShowPlugOut(param);      break;   /* PLUG_OUT  */
        case 1:  LCD_ShowChargeInfo(1, 100u); break;   /* CHARGE DONE 100% */
        default: LCD_ShowChargeInfo(0, pct);  break;   /* CHARGING + 进度 */
    }
    Delay_Ms(ms);
    /* ⚠ 下电态这里仍用阻塞延时: Delay_Ms 单次上限 1000ms (debug.c:77), 因此
     *   传入 PWR_SHOW_CHG_MS(3000) 时实际只显示 1000ms —— 这是**下电态**,
     *   BLE/主循环都不存在, 与 R3-D R5 的"连接期阻塞"无关; 保留现状并在此
     *   显式说明, 不做"看起来 3s 实际 1s"的静默假设。运行态信息页已改为
     *   非阻塞状态机, 3s 是真实 3s (见 PWR_HandleChargeState 的说明)。 */

    LCD_Clear(0x0000);
    LCD_DisplayOff();                     /* 关内部升压, 避免残影与额外漏电 */
    LCD_Backlight_HardOff();
}

/*---------------------------------------------------------------------------
 * 下电态的按键处理: 长按确认 (可能开机) / 短按信息页
 *
 * 返回 1 = 已确认开机 (调用方继续正常启动); 返回 0 = 已关机 (不返回了)。
 * ⚠ 长按判定用 SYS_TICKS() (与运行态按键同一套时基, 改一处两边一起变),
 *   不用 Delay_Ms() —— 这里要的是"用户按住不放"的真实时长。
 *---------------------------------------------------------------------------*/
static uint8_t PWR_EarlyWakeKey(void)
{
    uint32_t t0 = SYS_GetSysTickCnt();

    while (BTN_PRESSED()) {
        IWDG_FEED();
        if ((SYS_GetSysTickCnt() - t0) >= SYS_TICKS(BTN_PWRON_CONFIRM_MS)) {
            /* --- 长按够 3s: 查电压决定能否开机 --- */
            if (BAT_IsOkForOn()) {
                PWR_EnterNormalMode();    /* 清魔数 + 关 RTC 周期唤醒 */
                return 1;
            }
            PWR_EarlyWakeShow(3, 0, 0u, PWR_SHOW_LOW_MS);   /* BAT_LOW 2s */
            PWR_ShutdownCore(0);                          /* 不返回 */
        }
        Delay_Ms(5);
    }

    /* --- 提前松手 = 下电态短按: 只显示信息页, **永不开关机** ---
     * 规则: 充电中 → CHARGING; 已充满 → CHRG_DONE; 否则 V < 3600mV → BAT_LOW;
     *       否则什么都不显示 (静默回下电, 让用户知道"有电但没开机")。 */
    if (CHG_READ() && !DONE_READ()) {
        PWR_EarlyWakeShow(0, 0, PWR_ChargePctForDisplay(), PWR_SHOW_CHG_MS);
    } else if (!CHG_READ() && DONE_READ()) {
        PWR_EarlyWakeShow(1, 0, 100u, PWR_SHOW_DONE_MS);
    } else if (!CHG_READ() && !DONE_READ() && !BAT_IsOkForOn()) {
        PWR_EarlyWakeShow(3, 0, 0u, PWR_SHOW_LOW_MS);
    }

    PWR_ShutdownCore(0);                  /* 不返回 */
    return 0;                             /* 不可达, 仅为消除"缺返回值"告警 */
}

/*---------------------------------------------------------------------------
 * 三个开关机分支的充电事件 (无按键参与) —— 返回事件码, 0 = 无事件 (静默回下电)
 *
 * @param chg_was_valid  上次关机时 CHRG 是否有效 (快照 bit0)
 * @param done_was_valid 上次关机时 DONE 是否有效 (快照 bit1)
 * 判定表 (DONE 与 CHRG 同时有效时优先判"已充满", 见 §八):
 *   上次插着 & 现在都没效                → 拔出 (等 800ms 采样真实电压)
 *   上次没插 & 现在 CHRG 有效            → 开始充电
 *   上次没插 & 现在 DONE 有效            → 已充满
 *   其它 (包括被 IWDG 复位)              → 无事件
 *---------------------------------------------------------------------------*/
static uint8_t PWR_EarlyWakeChgEvent(uint8_t chg_was_valid, uint8_t done_was_valid)
{
    uint8_t chg  = CHG_READ();
    uint8_t done = DONE_READ();

    if (chg && done) {
        /* 双低异常：不产生任何充电事件（也不再误报"已充满"） */
        return 0;
    }
    if (chg_was_valid || done_was_valid) {            /* 上次插着充电器 */
        if (done_was_valid) {                         /* 已提示过"充满", 不重复 */
            if (!chg && !done) return EVT_PLUG_OUT;
            return 0;
        }
        if (!chg && !done) return EVT_PLUG_OUT;
        if (!chg && done) {                           /* 充电中 → 已充满: 下电态自动提示一次 */
            Delay_Ms(50);                             /* 二次确认, 防无电池高频振荡误触发 */
            return (!CHG_READ() && DONE_READ()) ? EVT_CHARGE_DONE : 0;
        }
        return 0;
    }
    if (done) return EVT_CHARGE_DONE;                 /* 优先判已充满 */
    if (chg)  return EVT_CHARGE_START;
    return 0;
}

/*---------------------------------------------------------------------------
 * 早启动总入口 (在 main() 的任何外设初始化之前调用)
 *---------------------------------------------------------------------------*/
static void PWR_EarlyWake(void)
{
    uint8_t chg_was, done_was, event;

#if DEBUG_BENCH_MODE
    /* 调试台架：不做下电态分流；清掉下电态魔数 + 关 RTC 周期唤醒后正常启动。 */
    PWR_PeriphWakeUpCfg(DISABLE, RB_SLP_RTC_WAKE, Short_Delay);
    RTC_ModeFunDisable(RTC_TMR_MODE);
    RTC_ClearITFlag(RTC_TMR_EVENT);
    SYS_ResetKeepBuf(0);
    return;
#endif

    /* 0) 不是关机态 ⇒ 冷启动/普通复位, 什么都不做。
     *    这里同时把 RTC 周期唤醒显式关掉: 万一是"上电时就带着关机配置"的
     *    异常上电 (或调试器复位), 也不会让运行期被 RTC 反复唤醒。 */
    if (!PWR_IS_OFF_STATE()) {

        PWR_PeriphWakeUpCfg(DISABLE, RB_SLP_RTC_WAKE, Short_Delay);
        RTC_ModeFunDisable(RTC_TMR_MODE);
        RTC_ClearITFlag(RTC_TMR_EVENT);
        return;
    }

    /* 下电态遗留的 RTC 周期标志先清掉, 避免它干扰本次判定 */
    RTC_ClearITFlag(RTC_TMR_EVENT);

    /* 1) 按键按住 → 走长按确认 / 短按信息页 (不返回 or 返回 1) */
    if (BTN_PRESSED()) {
        if (PWR_EarlyWakeKey()) {
            return;                       /* 已确认开机, 继续正常启动 */
        }
    }

    /* 2) 无按键: RTC 周期唤醒 或 下电期被 IWDG 复位 —— 只比对充电跳变 */
    chg_was  = (PWR_SNAP_GET() & PWR_SNAP_CHG)  ? 1u : 0u;
    done_was = (PWR_SNAP_GET() & PWR_SNAP_DONE) ? 1u : 0u;

    event = PWR_EarlyWakeChgEvent(chg_was, done_was);

    if (event == EVT_CHARGE_START) {
        PWR_EarlyWakeShow(0, 0, PWR_ChargePctForDisplay(), PWR_SHOW_CHG_MS);  /* CHARGING+进度 */
    } else if (event == EVT_CHARGE_DONE) {
        PWR_EarlyWakeShow(1, 0, 100u, PWR_SHOW_DONE_MS);    /* CHARGE DONE 100% */
    } else if (event == EVT_PLUG_OUT) {
        Delay_Ms(PWR_PLUGOUT_SAMPLE_MS);                   /* 等端电压回落 */
        PWR_EarlyWakeShow(2, BAT_GetPercentage(), 0u, PWR_SHOW_PLUGOUT_MS);
    }
    /* else: 无变化 (含被 IWDG 复位) → 不初始化 LCD, 直接回下电 */

    PWR_ShutdownCore(0);                  /* 不返回 */
}

/*---------------------------------------------------------------------------
 * 短按动作 (运行态): 暂停 / 继续播放 —— **不再开关机, 不再白屏自检**
 *
 * V4.1.0 之前这里是"过温提示页 + 白屏 0.3s 快速自检"; 现在短按只做播放控制:
 *   · 播放中 → 暂停 (0x27 带 bit0 + 0x31 事件 1);
 *   · 已暂停 → 继续 (0x27 + 0x31 事件 2);
 *   · ANIM_IDLE (没加载文件, 或**过温已停播**) → 什么都不做: 过温路径已经把
 *     画面清掉并关了背光, 这里再去点屏/恢复播放会破坏过温保护 ("等它凉下来"
 *     才是那时唯一该做的事, 见 config.h 的过温说明)。
 *
 * ⚠ V4.11.17 起"暂停"与"有没有文件"正交 (远控在无文件时也能把设备置成暂停态,
 *   见 animation.c 的 ANIM_Pause): 那种"空转的暂停"在短按时走的是**继续**这一支
 *   (ANIM_Resume 内部按有没有文件决定回到 PLAYING 还是 IDLE), 报出的状态与设备
 *   事实一致。过温停播仍然是 ANIM_Stop() → ANIM_IDLE, 短按照旧不做事。
 *
 * 无论哪种情况都主动上报 —— 按键是"用户在设备上操作", APP 必须立刻同步,
 * 不能等 APP 下次查询 (设计文档 §6.1: 按键暂停/继续要主动发 0x27)。
 *---------------------------------------------------------------------------*/
static void BTN_ShortPressAction(void)
{
    uint8_t st = ANIM_IsReady() ? ANIM_GetStatus() : (uint8_t)ANIM_IDLE;

    if (st == ANIM_PLAYING) {
        ANIM_Pause();
        PROTOCOL_SendStatusReport();
        PROTOCOL_SendEvent(EVT_PAUSED, BAT_GetPercentage());
    } else if (st == ANIM_PAUSED) {
        ANIM_Resume();
        PROTOCOL_SendStatusReport();
        PROTOCOL_SendEvent(EVT_RESUMED, BAT_GetPercentage());
    }
    /* ANIM_IDLE: 过温停播 / 无文件 → 不做事 (刻意留空, 不要"顺手恢复播放") */
}

/*---------------------------------------------------------------------------
 * 长按休眠 / 唤醒核心 (V4.27.0)
 *
 * 用户口径: "长按按键 → 芯片休眠; 再长按 → 唤醒"。与旧版"长按关机(下电)"的
 * 区别是**保状态**: SRAM/动画记录位置/屏幕 GRAM 都保留, 唤醒后不复位、不重画
 * 整屏, 画面就停在休眠前那一帧, 动画从原记录继续。
 *
 * 流程:
 *   1) 收尾: 暂停动画(保留 current_rec/帧缓冲) → 关显示+背光(GRAM 不动) →
 *      断 BLE(停广播) 并让 TMOS 跑几轮把断连包真正发出去;
 *   2) 武装唤醒源: PB4 按下沿 (GPIO 唤醒) + RTC 16s 周期 (只为喂 IWDG ——
 *      IWDG_EN 只读、不能软件关闭, 32.8s 必复位);
 *   3) LowPower_Sleep(RAM 全保留), 醒来后:
 *        · 若按键仍按住, 继续等 ≥3s → 长按确认唤醒;
 *        · 否则 (RTC 周期醒 / 短按后已松手) 重新武装后立刻睡回去;
 *   4) 唤醒: 关 RTC 周期唤醒 → 重配 QSPI(Flash)/SPI(LCD)/背光 PWM/ADC →
 *      重开 BLE 广播 → 让按钮状态机等松手 → 若休眠前在播放则 ANIM_Resume()。
 *
 * ⚠ 本函数**阻塞在休眠循环里**, 与 PWR_ShutdownCore 一样只在主循环上下文调用。
 * ⚠ 休眠不套 DEBUG_BENCH_MODE 短路: 台架(OTA)也要能验证长按休眠/唤醒。
 *---------------------------------------------------------------------------*/
static uint8_t g_sleep_was_playing = 0;

static void PWR_SleepCore(void)
{
    uint32_t held_ms;
    uint8_t  i;
    uint8_t  released_seen;

    /* 1) 收尾: 先停播 + 关显示/背光 + 断 BLE ------------------------------- */
    g_sleep_was_playing = (ANIM_GetStatus() == ANIM_PLAYING) ? 1u : 0u;
    if (ANIM_GetStatus() == ANIM_PLAYING) {
        ANIM_Pause();                        /* 只改状态: 记录位置/帧缓冲保留 */
    }
    LCD_SleepEnter();                        /* 0x28 + 背光灭, GRAM 保留 */
    BLE_ShutdownPrep();                      /* 断连 + 停广播 */
    for (i = 0; i < 10u; i++) {              /* 让 TMOS 把断连/停广播发出去 */
        IWDG_FEED();
        TMOS_SystemProcess();
        Delay_Ms(5);
    }
    Delay_Ms(2);                             /* 等 Flash 收尾 (W25 写后需空闲) */

    /* 2) 武装唤醒源: PB4 按下沿 + RTC 周期喂狗 ------------------------------ */
    sys_safe_access_enable();
    R8_SLP_WAKE_CTRL &= (uint8_t)~RB_GPIO_EDGE_WAKE;   /* 只要单边沿 */
    sys_safe_access_disable();

    GPIOB_ClearITFlagBit(BTN_PIN);
    GPIOB_ITModeCfg(BTN_PIN, BTN_IT_PRESS_EDGE);
    PFIC_EnableIRQ(GPIO_B_IRQn);
    PWR_PeriphWakeUpCfg(ENABLE, RB_SLP_GPIO_WAKE, Short_Delay);
    sys_safe_access_enable();
    R8_SLP_WAKE_CTRL |= RB_GPIO_WAKE_MODE;             /* 边沿唤醒(按极性) */
    sys_safe_access_disable();

    RTC_ClearITFlag(RTC_TMR_EVENT);
    RTC_TMRFunCfg(PWR_SLEEP_RTC_WAKE_PERIOD);
    PWR_PeriphWakeUpCfg(ENABLE, RB_SLP_RTC_WAKE, Short_Delay);

    /* 3) 睡到"长按 ≥3s"确认为止 --------------------------------------------
     * ⚠ 进入休眠的这次长按**本身还按着** (在 3s 处触发); 必须要求"先看到松开"
     *   再看到按下, 否则 RTC 周期醒来时读到的仍是那一次按键 ⇒ 用户松手后
     *   16s 内会莫名其妙自己唤醒。released_seen 就是为这个边界准备的。 */
    released_seen = BTN_PRESSED() ? 0u : 1u;
    for (;;) {
        LowPower_Sleep(PWR_SLEEP_RM);        /* ← 唤醒后时钟/Flash 配置由 SDK 恢复 */
        IWDG_FEED();

        if (!BTN_PRESSED()) {
            released_seen = 1u;
        } else if (released_seen) {
            /* 按下沿只是"醒来"; 与休眠对称: 必须继续按住 3s 才算唤醒 */
            held_ms = 0;
            while (BTN_PRESSED() && held_ms < PWR_SLEEP_WAKE_CONFIRM_MS) {
                Delay_Ms(10);
                held_ms += 10;
                if ((held_ms % 100u) == 0u) IWDG_FEED();
            }
            if (BTN_PRESSED() && held_ms >= PWR_SLEEP_WAKE_CONFIRM_MS) {
                break;                       /* 长按确认 → 唤醒 */
            }
            /* 短按/提前松手: 落回休眠 (下一次长按再唤醒) */
        }

        /* 重新武装 (RTC 标志/GPIO 边沿都可能已被这次唤醒消耗) */
        GPIOB_ClearITFlagBit(BTN_PIN);
        GPIOB_ITModeCfg(BTN_PIN, BTN_IT_PRESS_EDGE);
        RTC_ClearITFlag(RTC_TMR_EVENT);
        RTC_TMRFunCfg(PWR_SLEEP_RTC_WAKE_PERIOD);
        PWR_PeriphWakeUpCfg(ENABLE, RB_SLP_RTC_WAKE, Short_Delay);
    }

    /* 4) 唤醒: 关周期唤醒 → 重配外设 → 恢复画面/BLE ------------------------- */
    PWR_PeriphWakeUpCfg(DISABLE, RB_SLP_RTC_WAKE, Short_Delay);
    RTC_ModeFunDisable(RTC_TMR_MODE);
    RTC_ClearITFlag(RTC_TMR_EVENT);

    (void)W25_Init();                        /* QSPI/Flash 控制器重初始化(数据不动) */
    LCD_SleepExit();                         /* 0x29 + 背光恢复: 屏幕还是那一帧 */
    BAT_ADC_Init();                          /* ADC 配置可能丢失, 重配 */
    CHG_Poll();
    BLE_RegInit();                           /* 唤醒后 RF 寄存器/32K 校准丢失, 先恢复 */
    Calibration_LSI(Level_64);
    BLE_ApplyTxPower();                      /* 校准后重新应用 0/+7dBm */
    BLE_ResumeAfterSleep();                  /* 重开广播, APP 可重新连接 */
    GPIO_BTN_Init();                         /* 手仍按着 → LOCK, 松手后才接受下次操作 */

    if (g_sleep_was_playing && ANIM_IsReady() && ANIM_GetStatus() != ANIM_IDLE) {
        ANIM_Resume();                       /* 从原记录继续, 不重置到第 0 帧 */
    }
}

/*---------------------------------------------------------------------------
 * 长按动作 (运行态): 休眠。两种情况会先"拒绝"并给出屏上反馈:
 *   1) 传输/擦除进行中 —— 中途休眠虽然不会写坏用户区, 但会让传输失败、APP 卡在
 *      等待 ACK, 所以显示 BUSY WAIT 后放弃本次长按;
 *   2) 过温保护中 —— 此时屏幕本来就是黑的 (ANIM_Stop 已清屏 + 关背光), 长按
 *      应当明确告诉用户"设备处于过温保护": 显示过温页 2s 后**照常进入休眠**
 *      (与旧版"过温后关机"信息量等价, 只是动作从关机换成休眠)。
 *---------------------------------------------------------------------------*/
static void BTN_LongPressAction(void)
{
    if (PROTOCOL_IsBusy()) {
        LCD_ShowBanner("BUSY  WAIT", 0xFFFF);  /* 4 倍大字居中 (内部已清屏) */
        Delay_Ms(PWR_SHOW_BUSY_MS);
        LCD_Clear(0x0000);
        /* 传输结束后屏上内容已不可信, 让动画重画 */
        ANIM_InvalidateScreen();
        btn_state = BTN_S_LOCK;               /* 松手前不再重复触发 */
        return;
    }

    if (TEMP_IsOverTemp()) {
        /* R3-F: 过温是**自主行为**, 只临时点亮让用户看见提示, 不改写
         * lcd_bl_on (LCD_Backlight_On 会无条件置 1 并在 2s 后落盘, 等于
         * 抹掉用户持久化的"关背光"设定)。 */
        LCD_Backlight_TempOn();
        LCD_ShowOverTemp(TEMP_GetCelsius());
        Delay_Ms(2000);
    }

    PWR_SleepCore();                          /* 休眠; 长按 3s 唤醒 */
}

/*---------------------------------------------------------------------------
 * 按键任务: 由主循环每轮调用 (非阻塞)
 *   去抖在"松开"侧做: 收到松开事件后还要等 BTN_DEBOUNCE_MS 仍是松开态,
 *   才算一次真正的短按 —— 机械抖动产生的假松开会在窗口内被吸收。
 *---------------------------------------------------------------------------*/
static void BTN_Process(void)
{
    uint32_t now = SYS_GetSysTickCnt();

    /* ⚠ 两个事件必须**独立**处理, 且绝不能在按下分支里丢掉松开标志:
     * 主循环可能被长操作阻塞 (上电自检页 1.5s、过温提示页 2s、一次 64KB 块擦除
     * 100~400ms), 用户在这段时间里"点一下"会让按下沿与松开沿落在同一轮 ——
     * 若把松开标志丢掉, 状态机会卡在 HELD, 3 秒后设备自己关机。 */
    if (btn_ev_press) {
        btn_ev_press = 0;
        btn_press_us = now;
        if (btn_state != BTN_S_LOCK) {
            btn_state = BTN_S_HELD;
        }
    }

    if (btn_ev_release) {
        btn_ev_release = 0;
        if (btn_state == BTN_S_LOCK) {
            btn_state = BTN_S_IDLE;           /* 松手, 解除互锁 */
        } else if (btn_state == BTN_S_HELD) {
            btn_release_us = now;
            btn_state = BTN_S_REL_WAIT;
        }
    }

    if (btn_state == BTN_S_REL_WAIT &&
        (now - btn_release_us) >= SYS_TICKS(BTN_DEBOUNCE_MS)) {
        if (BTN_PRESSED()) {
            btn_state = BTN_S_HELD;           /* 抖动或连击: 当作还在按 */
        } else {
            btn_state = BTN_S_IDLE;

            /* [V7.0.0] Count this short press; dispatch is deferred (below). */
            btn_click_cnt++;
            btn_click_last_us = now;
            if (btn_click_cnt >= BTN_MULTI_CLICK_N) {
                btn_click_cnt = 0;
                PAIR_RequestRepair();         /* 5 rapid clicks: erase bonds + reset (never returns) */
            }
        }
    }

    if (btn_state == BTN_S_HELD &&
        (now - btn_press_us) >= SYS_TICKS(BTN_LONG_PRESS_MS)) {
        btn_click_cnt = 0;                    /* long press cancels pending multi-click */
        BTN_LongPressAction();                /* 关机时不返回 */
    }

    /* Deferred single-click action: only after the multi-click window expired
     * without reaching BTN_MULTI_CLICK_N.  2~4 clicks intentionally do nothing. */
    if ((btn_click_cnt > 0u) && (btn_state == BTN_S_IDLE) &&
        ((now - btn_click_last_us) >= SYS_TICKS(BTN_MULTI_CLICK_GAP_MS))) {
        if (btn_click_cnt == 1u) {
            BTN_ShortPressAction();
        }
        btn_click_cnt = 0;
    }
}

/*---------------------------------------------------------------------------
 * 闪屏三下 (白/黑各 PWR_FLASH_MS) —— 低电关机前的最后提示
 *
 * 调用前必须先把背光打开 (过温保护期间背光是关的), 否则"闪"的是全黑, 用户看不到。
 * 结束后留一块黑屏, 紧接着 PWR_ShutdownCore(1) 会在上面画 POWER OFF。
 *---------------------------------------------------------------------------*/
static void PWR_FlashScreen(void)
{
    uint8_t i;

    /* R3-F: 低电关机是自主行为, 闪屏必须可见但**不得改写**用户背光开关
     * (临时点亮, 不标脏不落盘); 闪完 PWR_ShutdownCore(1) 会关背光。 */
    LCD_Backlight_TempOn();
    for (i = 0; i < PWR_FLASH_TIMES; i++) {
        LCD_Clear(0xFFFF);
        Delay_Ms(PWR_FLASH_MS);
        LCD_Clear(0x0000);
        Delay_Ms(PWR_FLASH_MS);
    }
}

/*---------------------------------------------------------------------------
 * 低电流程 (运行态, 每秒一次) —— 参数与状态机见 config.h / battery.c
 *
 *   连续 3 次 (每次 1s) < PWR_OFF_MV → **确认低电**:
 *     · 传输/擦除中: 先 NACK(0x04) 终止
 *     · 上报 0x27(bit3) + 0x31(事件 5)
 *     · 闪屏三下 (白/黑各 200ms)
 *     · 统一关机序列 PWR_ShutdownCore(1)
 *   3.3~3.6V 之间: 只做低电预警 (0x27 bit3 + 0x25 电量), 不关机。
 *
 * ⚠ 充电中整体豁免 (battery.c 里按引脚实况判断, 不是快照):
 *   插着充电器时既不该关机, 读到的电压也没有参考价值。
 * ⚠ V4.1.1 起**取消了"暂停负载后复测"**: 复测的两次测量负载条件不同
 *   (卸负载→电压回升→复测通过→恢复播放→负载上升→再次低电), 会形成
 *   死循环永远关不了机; 3.3V 附近几十毫伏的带载压降对判定也没有意义。
 *   代价是带载压降计入判定(等效关机点抬高几十毫伏), 方向更保守。
 * ⚠ 用一个静态标志防止"同一次低电"重复上报预警; 确认后立刻
 *   PWR_ShutdownCore() (不返回), 所以它只在 3.3~3.6V 预警窗口里有意义。
 *---------------------------------------------------------------------------*/
static uint8_t bat_low_warned = 0;

static void PWR_CheckLowBattery(void)
{
    uint8_t st;

#if DEBUG_BENCH_MODE
    /* 调试台架：禁用电量门禁（无电池/WCH-Link 供电，真实检测必然误判低电）。 */
    return;
#endif

    if (CHG_IsCharging() || CHG_IsDone()) {
   /* 插着充电器 (充电中或已充满) */
        BAT_LowReset();
        bat_low_warned = 0;
        return;
    }

    st = BAT_LowPoll();

    if (st == BAT_LOW_OK) {               /* 正常 / 刚回升 */
        /* 3.3~3.6V 低电预警: 只上报一次, 直到电压回到 PWR_ON_MV 以上 */
        if (BAT_GetVoltage_mV() < PWR_ON_MV) {
            if (!bat_low_warned) {
                bat_low_warned = 1;
                PROTOCOL_SendBatteryReply();     /* 0x25: 让 APP 刷新电量显示 */
                PROTOCOL_SendStatusReport();     /* 0x27: bit3 低电预警 */
            }
        } else {
            bat_low_warned = 0;
        }
        return;
    }

    /* st == BAT_LOW_CONFIRMED: 终止传输 → 上报 → 闪屏三下 → 统一关机序列 */
    /* 传输/擦除中: 发 NACK(0x04) 并作废状态; 随后按序补 0x27 (bit3 低电) 与
     * 0x31 事件 5 "电量低, 即将关机"。三帧一起放在 PROTOCOL_AbortTransfer()
     * 里, 任何调用方都能拿到同一条与事实一致的证据链, 不必各自记得补。 */
    PROTOCOL_AbortTransfer();

    PWR_FlashScreen();                              /* 闪屏三下 (白/黑各 200ms) */
    PWR_ShutdownCore(1);                            /* 不返回 */
}

/*---------------------------------------------------------------------------
 * 电源/充电总检 —— 主循环每轮调用 (非阻塞)
 *
 *   1) 每 CHG_POLL_MS(100ms) 刷新充电快照 (低电采样仍按 PWR_LOW_* 的 1s 节拍);
 *   2) 处理运行态的充电跳变 (插电/充满/拔电 → 信息页 3s → 回原状态);
 *   3) 低电流程 (仅正常运行态, 过温保护期间跳过 —— 那时设备正等着降温)。
 *
 * ⚠ 这里的 CHG_Poll() 只刷新"实况"; chg_last_snap 由 PWR_HandleChargeState()
 *   在确认跳变后才更新, 所以 100ms 轮询不会把真实变化冲掉。
 *---------------------------------------------------------------------------*/
static void PWR_CheckPower(void)
{
    static uint32_t last_poll = 0;
    static uint32_t last_low  = 0;
    uint32_t now = SYS_GetSysTickCnt();

    /* 充电跳变: 100ms 轮询 (两个 GPIO 读, 开销可忽略) */
    if ((now - last_poll) > SYS_TICKS(CHG_POLL_MS)) {
        CHG_Poll();
        last_poll = now;
    }

    /* 低电采样: 独立 1s 节拍 —— BAT_LowPoll() 的"连续 3 次"去抖依赖这个周期,
     * 若跟着 100ms 轮询走, 去抖窗口会从 3s 缩到 300ms, 容易把瞬时压降误判成低电 */
    if ((now - last_low) > SYS_TICKS(PWR_LOW_POLL_MS)) {
        last_low = now;
        if (!TEMP_IsOverTemp()) {
            PWR_CheckLowBattery();
        }
    }

    PWR_HandleChargeState();
}

/*---------------------------------------------------------------------------
 * 上电时让充电快照跟上实况
 *
 * 若开机的瞬间就已经插着充电器, 不能让 PWR_HandleChargeState() 把它当成
 * "刚插上"再弹一次 CHARGING —— 那次插入要么发生在设备关机期间(已由早启动
 * 分支显示过), 要么用户就在旁边看着自检页, 再弹一次纯属打扰。
 *---------------------------------------------------------------------------*/
static void PWR_SyncChargeSnapshot(void)
{
    CHG_Poll();
    chg_last_snap = CHG_GetStatus();
}

/*===========================================================================
 * 主循环
 *===========================================================================*/
__HIGH_CODE
__attribute__((noinline))
/* [BRING-UP] Flash 等待周期在线调参 (RAM 参数, 复位不清) */
volatile uint32_t g_flash_cfg_dbg;
volatile uint32_t g_flash_sck_dbg;

/* [BRING-UP] 时钟在线覆盖结果 */

/* [BRING-UP] Flash 配置测试结果 */

/* [BRING-UP] CORECFGR 读回值 */
volatile uint32_t g_corecfg_after;

/* [BRING-UP] debugger-tunable RAM params (stable symbol address) */

/* [BRING-UP] W25 读写基准 */

/* [BRING-UP] RTC 独立时基标定 */

/* [BRING-UP] RAM 微基准 */

/* [BRING-UP] CPU 微基准 */

/* [BRING-UP] 时钟/播放诊断 (调试器可读) */
volatile uint32_t g_clk_cfg_boot;
volatile uint32_t g_hse_ok;        /* 1 = running on HSE PLL 120 MHz */
volatile uint32_t g_hse_tune;      /* winning XT32M tune byte, 0xFF = none */
volatile uint32_t g_hse_mode;      /* 0 = HSI fallback, 1 = 12 pF, 2 = scan */
volatile uint32_t g_ble_enabled;   /* 1 = BLE_GATT_Init() ran */
volatile uint32_t g_ble_connected; /* mirror of BLE_IsConnected() */
volatile uint32_t g_clk_after_ble;  /* CLK_SYS_CFG right after BLE init */
/* [V4.8.28] flash write cost probe results (bench) */
volatile uint32_t g_fb_ok = 0u;
volatile uint32_t g_map_probe = 0u;
volatile uint32_t g_fb_erase64_us = 0u;
volatile uint32_t g_fb_erase2_us = 0u;
volatile uint32_t g_fb_write16_us = 0u;
volatile uint32_t g_fb_write1_us = 0u;
volatile uint32_t g_fb_verify_us = 0u;
/* [V4.8.35] flash-content CRC32 probes (bench) */
volatile uint32_t g_fc_len  = 0u;
volatile uint32_t g_fc[4]   = {0u, 0u, 0u, 0u};
volatile uint32_t g_fc_full = 0u;
volatile uint32_t g_fc_ok   = 0u;
/* [V4.8.35] MD5 known-answer self test */
volatile uint8_t  g_md5_abc[16]   = {0};
volatile uint8_t  g_md5_empty[16] = {0};
volatile uint32_t g_md5_st_ok     = 0u;
/* [V4.8.43] times the progress page had to stop a running animation */
volatile uint32_t g_ui_anim_kills  = 0u;
/* [V4.8.32] last hard-fault scene (bench freezes so it can be read) */
volatile uint32_t g_hf_mcause = 0u;
volatile uint32_t g_hf_mepc   = 0u;
volatile uint32_t g_hf_mtval  = 0u;
volatile uint32_t g_hf_count  = 0u;
volatile uint32_t g_hse_scan_mask;   /* bit i = cap candidate i started */
volatile uint32_t g_hse_stable_mask; /* bit i = cap candidate i stayed */
volatile uint32_t g_clk_now;         /* live R16_CLK_SYS_CFG */
volatile uint32_t g_clk_lost;        /* HSE->RC fallback events at runtime */
volatile uint32_t g_clk_premain;     /* CLK_SYS_CFG before Main_Circulation */
volatile uint32_t g_clk_evt[8];      /* (loop_cnt, cfg) at clock changes */
volatile uint32_t g_clk_evt_n;       /* number of clock changes seen */
volatile uint32_t g_hfck_at_evt0;    /* HFCK_PWR_CTRL at first change */
volatile uint32_t g_clk_evt_ctx[8];  /* context around the first fallback */
volatile uint32_t g_clk_restores;    /* restore attempts (max 4) */
volatile uint32_t g_clk_restore_ok;  /* bit i = restore attempt i ok */
extern volatile uint32_t g_t_decode;
extern volatile uint32_t g_t_push;
volatile uint32_t g_fsys_boot;
volatile uint32_t g_clk_cfg_loop;
volatile uint32_t g_fsys_loop;
volatile uint32_t g_loop_cnt;
volatile uint8_t  g_anim_state_dbg;
volatile uint32_t g_skip_ble;

/*===========================================================================
 * [BLE] transfer progress page driver (OTA / .cu download)
 *
 * BLE usage model this serves:
 *   1. playback: BLE only carries control commands/parameters
 *   2. OTA / .cu download: playback is stopped by the protocol
 *      (StopPlaybackForTransfer -> ANIM_Stop + clear), the screen shows the
 *      progress page, and after the transfer finished AND verified the
 *      protocol loads the file and resumes playback; this driver then only
 *      has to invalidate the screen so the animation repaints over the page.
 *
 * Failure signalling: the protocol records failures in g_errors
 * (flash_verify_errors / ota_crc32_fails / file_size_rejects /
 * flash_write_errors).  We snapshot that sum when the page goes up and, if it
 * moved while playback did NOT resume, show a FAIL banner for 2 s instead of
 * leaving the user with a black screen.
 *===========================================================================*/
#define TRANS_UI_REDRAW_MS  80u      /* min interval between percent redraws */

static uint32_t transfer_err_sum(void)
{
    return (uint32_t)g_errors.flash_verify_errors
         + (uint32_t)g_errors.flash_write_errors
         + (uint32_t)g_errors.ota_crc32_fails
         + (uint32_t)g_errors.file_size_rejects
         + (uint32_t)g_errors.anim_load_fails;
}

static void TransferUI_Process(void)
{
    static uint8_t  ui_active = 0u;
    static uint8_t  ui_state  = 0xFFu;
    static uint8_t  ui_ota    = 0xFFu;
    static uint8_t  ui_pct    = 0xFFu;
    static uint32_t ui_last   = 0u;
    static uint32_t ui_err0   = 0u;
    PROTOCOL_Progress_t pg;
    uint32_t now;

    if (PROTOCOL_GetProgress(&pg) != 0u) {
        /* [V4.8.43] the progress page owns the screen: no animation frames
         * may run behind it (defence in depth for OTA/.cu transfers). */
        if (ANIM_GetStatus() == ANIM_PLAYING || ANIM_GetStatus() == ANIM_PAUSED) {
            ANIM_Stop();
            g_ui_anim_kills++;
        }
        if (ui_active == 0u) {
            ui_active = 1u;
            ui_state  = 0xFFu;
            ui_ota    = 0xFFu;
            ui_pct    = 0xFFu;
            ui_err0   = transfer_err_sum();
        }
        now = SYS_GetSysTickCnt();
        if (ui_state != pg.state || ui_ota != pg.is_ota) {
            const char *label;

            if (pg.state == PROTO_TX_VERIFY) {
                label = (pg.is_ota != 0u) ? "OTA VERIFY" : "CU VERIFY";
            } else if (pg.is_ota != 0u) {
                label = (pg.state == PROTO_TX_ERASE) ? "OTA ERASE" : "OTA TRANS";
            } else {
                label = (pg.state == PROTO_TX_ERASE) ? "CU ERASE"
                                                     : "CU FILE TRANS";
            }
            LCD_TransferBegin(label);
            ui_state = pg.state;
            ui_ota   = pg.is_ota;
            ui_pct   = 0xFFu;
            ui_last  = now;
        }
        if (pg.percent != ui_pct &&
            (ui_pct == 0xFFu ||
             (uint32_t)(now - ui_last) >= SYS_TICKS(TRANS_UI_REDRAW_MS))) {
            LCD_TransferPercent(pg.percent);
            ui_pct  = pg.percent;
            ui_last = now;
        }
        return;
    }

    if (ui_active == 0u) { return; }
    ui_active = 0u;
    LCD_TransferEnd();

    if (ANIM_GetStatus() == ANIM_PLAYING) {
        /* transfer OK: the protocol loaded the file and resumed playback;
         * a full redraw covers the progress page */
        ANIM_InvalidateScreen();
    } else if (transfer_err_sum() != ui_err0) {
        LCD_ShowBanner((ui_ota != 0u) ? "OTA FAIL" : "CU FAIL", 0xF800);
        Delay_Ms(2000u);
        LCD_Clear(0x0000);
    } else {
        LCD_Clear(0x0000);       /* aborted by the APP: leave a clean screen */
    }
}


void Main_Circulation(void)
{
    static uint32_t last_heartbeat = 0;
    static uint32_t last_temp_poll = 0;
    static uint32_t uptime_sec     = 0;
    static uint8_t  anim_was_playing = 0;   /* 过温关机前是否在播放 (供恢复用) */
    uint32_t now;

    DBG_BREAD(0, 12);         /* 进入主循环 */
    while (1) {
        g_loop_cnt++;
        if ((g_loop_cnt & 0x3FFu) == 0u) {
            g_clk_cfg_loop = (uint32_t)R16_CLK_SYS_CFG;
            g_fsys_loop    = GetSysClock();
            g_anim_state_dbg = (uint8_t)ANIM_GetStatus();
        }
        IWDG_FEED();
#if DEBUG_BENCH_MODE
        /* [BRING-UP] W25 写路径周期测试 (调试中, 暂关闭以保持系统稳定) */
        /* W25_Prog_Once(); */
#endif
        DBG_BREAD(1, DBG_BREAD_GET(1) + 1u);   /* 主循环计数 */
        TMOS_SystemProcess();
        BLE_AdvWatchdog();      /* [V4.37.2] 主循环广播看门狗 */
        ANIM_Process();
        PROTOCOL_EraseProcess();
#if IMMERSIVE_MODE
        PROTOCOL_ImmersiveTick();   /* 沉浸会话异常/遗弃 => 自动回收 1MB */
#endif
        (void)PROTOCOL_FlashProcess();   /* [V4.8.27] async flash-write FIFO */
        TransferUI_Process();

        /* clock health: record every clock-source transition (loop count +
         * config value) so a silent HSE->RC fallback can be dated */
        g_ble_connected = BLE_IsConnected() ? 1u : 0u;

        {
            uint32_t clk_cfg = (uint32_t)R16_CLK_SYS_CFG;

            if (clk_cfg != g_clk_now) {
                if (g_clk_evt_n < 4u) {
                    g_clk_evt[2u * g_clk_evt_n]     = g_loop_cnt;
                    g_clk_evt[2u * g_clk_evt_n + 1u] = clk_cfg;
                    if (g_clk_evt_n == 0u) {
                        g_hfck_at_evt0 = (uint32_t)R8_HFCK_PWR_CTRL;
                    }
                }
                g_clk_evt_n++;
                g_clk_now = clk_cfg;
                if ((g_hse_ok != 0u) && ((clk_cfg & 0x0A00u) != 0x0A00u)) {
                    g_clk_lost++;
                    g_clk_evt_ctx[0] = g_loop_cnt;
                    g_clk_evt_ctx[1] = clk_cfg;
                    g_clk_evt_ctx[2] = (uint32_t)R8_HFCK_PWR_CTRL;
                    g_clk_evt_ctx[3] = (uint32_t)ANIM_GetStatus();
                    g_clk_evt_ctx[4] = g_anim_stats.records_played;
                    g_clk_evt_ctx[5] = g_t_decode;
                    g_clk_evt_ctx[6] = g_t_push;
                    /* try to go back to the crystal once the cfg changed; a
                     * failing restore means the oscillator really stopped */
                    if (g_clk_restores < 4u) {
                        g_sysclk_fallback = 0u;
                        SetSysClock(SYSCLK_FREQ);
                        Delay_Init();
                        if (g_sysclk_fallback == 0u) {
                            g_clk_restore_ok |= (uint32_t)(1u << g_clk_restores);
                        }
                        g_clk_evt_ctx[7 - (g_clk_restores & 1u)] = 0u;
                        g_clk_restores++;
                        g_clk_now = (uint32_t)R16_CLK_SYS_CFG;
                    }
                }
            }
        }

        now = SYS_GetSysTickCnt();

        /*---------------------------------------------------------------
         * 过温保护 (每 TEMP_POLL_MS 采样一次, 阈值/迟滞见 config.h)
         *
         * 过温关机: 停播 + 清屏 + 关背光 (背光是本机最大的自发热源),
         *           写入/OTA 由 ble_protocol.c 的门禁拒绝;
         * 降温恢复: 低于 TEMP_OVER_RECOVER_C 后恢复背光, 若关机前在播放
         *           则自动续播 (TEMP_OVER_AUTO_RESUME)。
         * 全过程 BLE 保持在线, APP 仍可查询温度 (CMD 0x25) 与状态 (CMD 0x26)。
         *---------------------------------------------------------------*/
        if ((now - last_temp_poll) > SYS_TICKS(TEMP_POLL_MS)) {
            uint8_t was_over = TEMP_IsOverTemp();
            uint8_t is_over  = TEMP_Poll();

            last_temp_poll = now;

            if (is_over && !was_over) {
                anim_was_playing = (ANIM_IsReady() &&
                                    ANIM_GetStatus() == ANIM_PLAYING) ? 1u : 0u;
                ANIM_Stop();                   /* 停播并清屏, 屏幕不再刷新 */
                LCD_Backlight_Off();           /* 关掉最大的自发热负载 */
                PROTOCOL_SendStatusReport();   /* 0x27: 状态变了 (IDLE) */
                PROTOCOL_SendEvent(EVT_PLAY_STOPPED, 0);   /* 0x31 事件 6 */
            } else if (!is_over && was_over) {
                uint8_t resumed = 0;

                /*-----------------------------------------------------------
                 * 恢复背光: **按用户存的开关**, 不自作主张点亮 (V4.11.17 产品口径)
                 *
                 * 过温那一支用的是 LCD_Backlight_Off() —— 那只是"临时灭"
                 * (它刻意不改 lcd_bl_duty / lcd_bl_on, 见 display.c)。恢复时若直接调
                 * LCD_Backlight_On(), 它会**无条件把 lcd_bl_on 置 1**, 等于: 用户把背光
                 * 关掉之后, 只要经历过一次过温保护, 档位就被固件自己改回"开"并在 2s 后
                 * 落盘 —— 症状与 R1-016/047 要修的问题正好相反 (用户设定被覆盖)。
                 *
                 * 同一个道理适用于"有文件时上电自动播放": 播放路径 (ANIM_LoadFile /
                 * ANIM_Play / ANIM_Process) **一个字都不碰背光**, 上电时背光只由
                 * LCD_ControlSnapshotLoad() 读回的开关决定 (见 main() 里那一段注释) ——
                 * 因此"自动播放"永远覆盖不了用户持久化的背光开关。
                 * 三处自主行为 (上电自动播放 / 传输收尾自动播放 / 过温恢复续播) 口径一致:
                 * **只负责把新内容放出来, 不负责开屏**; 用户要的"亮"由他自己的档位决定。
                 *----------------------------------------------------------*/
                if (LCD_Backlight_GetOn()) {
                    LCD_Backlight_On();        /* 用户开关是"开" ⇒ 恢复到他存的亮度档 */
                }
#if TEMP_OVER_AUTO_RESUME
                if (anim_was_playing && ANIM_LoadFile(FLASH_USER_START) == 0) {
                    ANIM_Play();
                    resumed = 1;
                }
#endif
                anim_was_playing = 0;
                PROTOCOL_SendStatusReport();   /* 0x27: 状态变了 (回到播放) */

                /*-----------------------------------------------------------
                 * 补一帧 0x31 事件 2 "已继续" (V4.11.17 修; R1-013)
                 *
                 * 过温停播那一支是 0x27 + 事件 6 成对发的 (见上面 :808),
                 * 恢复这一支原来只发 0x27 —— 而 APP 的事件表把"过温恢复自动
                 * 续播"明确算进事件 2 (BLEConstants.kt:96-97 的注释原文:
                 * "已继续 (含过温恢复自动续播)"; ProtocolHelper.kt:58-59、
                 * ControlViewModel.kt:277 同表述)。少这一帧的后果是**用户看不见
                 * 恢复**: 设备自己续播了, APP 那边只有一行日志、没有"设备已继续
                 * （事件）"提示 (ControlFragment.kt:345-351 的 Toast 由 0x31 驱动)。
                 * 与按键/远控的继续路径同构 (BTN_ShortPressAction 的 0x27 + 事件 2,
                 * 见上方 :556-561; HandlePauseResume 同)。
                 * ⚠ 只在**真的续播成功**时补: anim_was_playing=0 (过温前没在播 /
                 *   当时是暂停态) 或 ANIM_LoadFile 失败时状态并没有"继续", 补这一帧
                 *   就是假事件 —— 那种情况下只发 0x27 (IDLE 是事实)。
                 *----------------------------------------------------------*/
                if (resumed) {
                    PROTOCOL_SendEvent(EVT_RESUMED, BAT_GetPercentage());
                }
            }
        }

        /*---------------------------------------------------------------
         * 电源 / 充电 (1s 采样; 插拔跳变 → 信息页 3s → 回原状态; 低电关机)
         * 详情见 PWR_CheckPower / PWR_CheckLowBattery 的注释。
         *---------------------------------------------------------------*/
        PWR_CheckPower();

        /*---------------------------------------------------------------
         * 控制项快照落盘 (亮度/背光/方向; 未变更时零开销) —— R1-016
         *
         * 放在主循环而不是指令处理里: 亮度滑杆拖动会连发几十帧 0x21, 每帧都写
         * Data-Flash 等于拿擦写寿命换; 这里合并成"静默 2s 后写一次"。
         * 该函数内部会整页擦写 (阻塞数毫秒), 因此放在 PWR_CheckPower() 之后、
         * 心跳之前 —— 不挤进任何有时间窗的交互 (擦屏/信息页都在 PWR_* 内部)。
         *---------------------------------------------------------------*/
        LCD_ControlPersistProcess();

        /*---------------------------------------------------------------
         * 心跳 (每 5 秒): 只要有任一错误计数非零就经 CMD=0x2A 上报 APP。
         * 上报用的是**累计值**而非增量, APP 不必自己累加;
         * 设备端不清零, 上电由 ErrorCounters_Init() 归零。
         * 详细的故障呈现方式见 config.h 的"调试输出"一节。
         *---------------------------------------------------------------*/
        if ((now - last_heartbeat) > SYS_TICKS(5000u)) {
            uptime_sec += 5;

            if (g_errors.crc16_errors || g_errors.flash_write_errors ||
                g_errors.flash_verify_errors || g_errors.ble_notify_fails ||
                g_errors.ota_crc32_fails || g_errors.anim_load_fails ||
                g_errors.file_size_rejects || g_errors.seq_gaps ||
                g_errors.hard_faults) {
                if (BLE_IsConnected()) {
                    PROTOCOL_SendErrorReport();
                }
            }
            last_heartbeat = now;
        }

        /* 按键: 事件由 GPIOB 端口中断给出, 这里只做去抖与短按/长按判定。
         * 短按 → 暂停/继续播放; 长按 ≥3s → 关机 (见文件头的按键说明)。
         * 全程非阻塞, 所以按键卡死也不会再拖住过温采样与擦除状态机。 */
        BTN_Process();

        /* [V7.0.0] Pairing model maintenance: PAIRING page / claim resume /
         * drop links that never became encrypted. */
        PAIR_Maintain();
    }
}

/*===========================================================================
 * main
 *===========================================================================*/

/*===========================================================================
 * [DEBUG/台架] HSE 起振档位扫描
 *
 * 背景: 晶振不起振时, 需要知道是"C_LOAD/I_BIAS 档位"问题还是硬件问题。
 * 本函数对 [6:4]=C_LOAD(0..7 → 10p~24pF) × [1:0]=I_BIAS(3=150%,1=额定) 共 16 档
 * 逐一尝试: 写 tune → 给 XT32M 断电再上电 → SetSysClock 看是否回退。
 * 选中第一个能起振的档位写回 tune, 返回该值 (0xFF=全部失败 → 硬件问题)。
 * 结果同时写面包屑 slot3, 调试器可读。
 * 仅 DEBUG_BENCH_MODE 使用; 量产路径仍走 HSECFG_Capacitance。
 *===========================================================================*/
/*---------------------------------------------------------------------------
 * [BRING-UP] Try one XT32M tune byte (C_LOAD field in [6:4], I_BIAS in [1:0])
 *
 * Writes the tune, power-cycles the 32 MHz oscillator and re-runs
 * SetSysClock(HSE PLL 120 MHz).  Returns the tune byte on success, 0xFF on
 * failure (SetSysClock already fell back to the internal RC PLL then, so the
 * following attempts stay safe: the CPU never runs off the crystal when the
 * oscillator is being power-cycled).
 *---------------------------------------------------------------------------*/
static uint8_t HSE_TryTune(uint8_t v)
{
    sys_safe_access_enable();
    R8_XT32M_TUNE = v;
    sys_safe_access_disable();

    R8_HFCK_PWR_CTRL &= (uint8_t)~RB_CLK_XT32M_PON;
    {
        volatile uint32_t d;
        for (d = 0; d < 2000u; d++) {
            __nop();
        }
    }
    R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_PON;
    {
        volatile uint32_t d;
        for (d = 0; d < 2000u; d++) {
            __nop();
        }
    }

    g_sysclk_fallback = 0u;
    SetSysClock(SYSCLK_FREQ);
    return (g_sysclk_fallback == 0u) ? v : 0xFFu;
}

static uint8_t HSE_ScanTune(void)
{
    static const uint8_t cap_tab[8]  = { 7, 6, 5, 4, 3, 2, 1, 0 };   /* 24p → 10p */
    static const uint8_t bias_tab[2] = { 3, 1 };                       /* 150% / 额定 */
    uint8_t best = 0xFFu;
    uint8_t v;
    int i, j;

    for (i = 0; i < 2; i++) {
        for (j = 0; j < 8; j++) {
            v = (uint8_t)((cap_tab[j] << 4) | bias_tab[i]);

            /* 写调校值 (安全访问区) */
            sys_safe_access_enable();
            R8_XT32M_TUNE = v;
            sys_safe_access_disable();

            /* 给 XT32M 断电再上电, 让新档位真正生效 */
            R8_HFCK_PWR_CTRL &= (uint8_t)~RB_CLK_XT32M_PON;
            {
                volatile uint32_t d;
                for (d = 0; d < 2000u; d++) {
                    __nop();
                }
            }
            R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_PON;
            {
                volatile uint32_t d;
                for (d = 0; d < 2000u; d++) {
                    __nop();
                }
            }

            g_sysclk_fallback = 0u;
            SetSysClock(SYSCLK_FREQ);

            if (!g_sysclk_fallback) {
                best = v;
                break;
            }
        }
        if (best != 0xFFu) {
            break;
        }
    }

    if (best != 0xFFu) {
        sys_safe_access_enable();
        R8_XT32M_TUNE = best;
        sys_safe_access_disable();
    }

    DBG_BREAD(3, best);
    return best;
}


#if DEBUG_BENCH_MODE
/*===========================================================================
 * [BRING-UP] W25Q DFM 诊断/标定
 *
 * 硬件事实: 板载 W25Q64 的数据线接在 QSIOX0~3 (PB0/PB1/PB21/PB20),
 *   即 QSPI 双闪存模式 (DFM) 下 FLASH2 的数据线; CS=QSCS(PB18) 共用,
 *   SCK=QSCK(PB19)。因此必须 QSPI_DFlash_Enable 才能访问 W25。
 *
 * 本诊断在真实产品固件里跑 (bootloader+app 链路稳定), 结果存 RAM 供调试器读取:
 *   g_w25d_step : 执行阶段
 *   g_w25d_id   : JEDEC ID 三字节 (期望 EF 40 17)
 *   g_w25d_srraw: 读 0x05 的原始两字节
 *   g_w25d_er   : 擦除命令返回 (低8位=结果, 高24位=QSPI SR)
 *   g_w25d_wr   : 编程命令返回
 *   g_w25d_even : 从 QSPI addr 2A   读 32 字节原始数据
 *   g_w25d_odd  : 从 QSPI addr 2A+1 读 32 字节原始数据
 *
 * 标定目标地址 A = 0x7E0000 (8MB 末尾扇区, 远离固件/OTA 区)
 *===========================================================================*/
volatile uint32_t g_w25d_step;
volatile uint32_t g_w25d_sr;
volatile uint8_t  g_w25d_id[4];
volatile uint8_t  g_w25d_srraw[4];
volatile uint32_t g_w25d_er;
volatile uint32_t g_w25d_wr;
volatile uint8_t  g_w25d_even[32];
volatile uint8_t  g_w25d_odd[32];
volatile uint32_t g_w25d_qcr;
volatile uint32_t g_w25d_qdcr;
volatile uint32_t g_w25d_er2;
volatile uint32_t g_w25d_wr2;
volatile uint32_t g_w25d_wr_bytes;
volatile uint8_t  g_w25d_even2[32];
volatile uint8_t  g_w25d_odd2[32];

#define W25D_A       0x7E0000u
#define W25D_QADDR   (W25D_A * 2u)

static void w25d_delay_us(uint32_t n)
{
    volatile uint32_t i;
    while (n--) { for (i = 0; i < 8u; i++) { __nop(); } }
}

static void w25d_recover(void)
{
    QSPI1->CR |= QSPI_CR_ABORT;
    w25d_delay_us(5);
    QSPI1->CR &= ~QSPI_CR_ABORT;
    QSPI1->SR = 0x1Fu;
    g_w25d_sr = QSPI1->SR;
}

/* 等待 TCF; 1=成功 0=超时 -1=错误 */
static int w25d_wait_tc(uint32_t ms)
{
    uint32_t i;
    for (i = 0; i < ms * 100u; i++) {
        uint32_t sr = QSPI1->SR;
        if (sr & QSPI_SR_TEF) { w25d_recover(); return -1; }
        if (sr & QSPI_SR_TCF) { QSPI1->SR = 0x1Fu; return 1; }
        if ((i & 0x3Fu) == 0u) { WDT_FEED(); }   /* 防 IWDG(约0.5s)复位 */
        w25d_delay_us(10);
    }
    return 0;
}

/* ins + 可选地址 + 可选数据; read=1 读, 0 写; 无数据时 DLR=0xFFFFFFFF */
static int w25d_xfer(uint8_t ins, uint32_t addr, int has_addr,
                     uint8_t *buf, uint32_t len, int read)
{
    uint32_t ccr, k, guard;

    QSPI1->SR = 0x1Fu;
    {
        uint32_t w;
        for (w = 0; w < 200u && (QSPI1->SR & QSPI_SR_BUSY); w++) {
            WDT_FEED();
            w25d_delay_us(5);
        }
    }
    QSPI1->SR = 0x1Fu;

    ccr = (uint32_t)ins | QSPI_CCR_IMODE_0;
    if (has_addr) {
        ccr |= QSPI_CCR_ADMODE_0 | QSPI_CCR_ADSIZE_1;
    }
    if (buf && len) {
        ccr |= QSPI_CCR_DMODE_0;
        if (read) { ccr |= QSPI_CCR_FMODE_0; }
    }
    QSPI1->CR &= ~QSPI_CR_START;                       /* 清上一次残留 START */
    QSPI1->CCR = ccr;
    QSPI1->DLR = (buf && len) ? (len - 1u) : 1u;   /* 无数据命令用 DLR=1, 避免 TEF */
    if (has_addr) { QSPI1->AR = addr; }

    if (buf && len && !read) {
        /* 先填 FIFO (8 位字节访问), 再 START */
        k = 0; guard = 0;
        while (k < len) {
            if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
                QSPI_SendData8(QSPI1, buf[k++]);
                guard = 0;
            } else if (++guard > 2000u) {
                break;
            } else {
                WDT_FEED();
                w25d_delay_us(2);
            }
        }
        g_w25d_wr_bytes = k;
    }

    QSPI1->CR |= QSPI_CR_START;

    if (buf && len && read) {
        k = 0; guard = 0;
        while (k < len) {
            if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
                buf[k++] = (uint8_t)QSPI_ReceiveData8(QSPI1);
                guard = 0;
            } else if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_TE)) {
                w25d_recover(); return -2;
            } else if (++guard > 2000u) {          /* 约4ms 超时 */
                w25d_recover(); return -3;
            } else {
                WDT_FEED();
                w25d_delay_us(2);
            }
        }
    }
    return w25d_wait_tc(100);
}

static int w25d_busy_done(uint32_t ms)
{
    uint32_t i;
    uint8_t sr[2];
    for (i = 0; i < ms; i++) {
        WDT_FEED();
        sr[0] = 0xFF; sr[1] = 0xFF;
        if (w25d_xfer(0x05, 0, 0, sr, 2, 1) != 1) { return -1; }
        if (!(sr[0] & 0x01u) && !(sr[1] & 0x01u)) { return 1; }
        w25d_delay_us(1000);
    }
    return 0;
}


/* [BRING-UP] 单次 W25 写诊断: 记录 0x06 / 0x02 前后 QSPI 状态机快照
 *  g_wd[0]  复位后 SR
 *  g_wd[1]  0x06 返回码
 *  g_wd[2]  0x06 后 SR
 *  g_wd[3]  等待空闲后 SR
 *  g_wd[4]  0x02 返回码
 *  g_wd[5]  0x02 后 SR
 *  g_wd[6]  实际写入字节数
 *  g_wd[7]  QSPI CR
 *  g_wd[8]  QSPI DCR
 *  g_wd[9]  QSPI CCR
 *  g_wd[10] 读回返回码
 *  g_wd[11] 读回后 SR
 */
volatile uint32_t g_wd[16];
volatile uint32_t g_wd_ver;
volatile uint8_t  g_wd_rd0[32];
volatile uint8_t  g_wd_rd1[32];
volatile uint32_t g_wd_done;

static void w25d_wait_idle_loop(uint32_t ms)
{
    uint32_t i;
    for (i = 0; i < ms * 100u; i++) {
        if (!(QSPI1->SR & QSPI_SR_BUSY)) { return; }
        if ((i & 0x3Fu) == 0u) { WDT_FEED(); }
        w25d_delay_us(10);
    }
}

void W25_Write_Diag(void)
{
    uint8_t tmp[32];
    uint8_t pat8[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
    int i;

    if (g_wd_done) { return; }
    g_wd_done = 1;
    g_wd_ver = 0x5A5A0009u;    /* 版本标记: prefill-FIFO(8bit)+START */

    /* 重新初始化 QSPI (DFM), 清掉历史错误状态 */
    QSPI_Cmd(QSPI1, DISABLE);
    w25d_delay_us(200);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_SetFIFOThreshold(QSPI1, 1);
    /* GPIO: SCK/CS 输出; QSIOX0~3 输入上拉 (数据读入必需, 推挽输出会读不到) */
    GPIOB_ModeCfg(GPIO_Pin_19, GPIO_ModeOut_PP_5mA);
    GPIOB_ModeCfg(GPIO_Pin_18, GPIO_ModeOut_PP_5mA);
    GPIOB_SetBits(GPIO_Pin_18);
    GPIOB_ModeCfg(GPIO_Pin_0,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_1,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_21, GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_20, GPIO_ModeIN_PU);

    QSPI_Cmd(QSPI1, ENABLE);
    QSPI_EnableQuad(QSPI1, ENABLE);          /* SIOXEN=1 + QSIOX 输入上拉 组合测试 */
    w25d_delay_us(200);
    QSPI1->SR = 0x1Fu;

    g_wd[0] = QSPI1->SR;

    /* --- 写使能 0x06 --- */
    g_wd[1] = (uint32_t)w25d_xfer(0x06, 0, 0, 0, 0, 0);
    g_wd[2] = QSPI1->SR;
    w25d_wait_idle_loop(20);
    g_wd[3] = QSPI1->SR;

    /* --- 页编程 0x02 @ QSPI 0x400000, 8 字节 --- */
    g_wd[4] = (uint32_t)w25d_xfer(0x02, 0x400000u, 1, pat8, 8u, 0);
    g_wd[5] = QSPI1->SR;
    g_wd[6] = g_w25d_wr_bytes;
    g_wd[7] = QSPI1->CR;
    g_wd[8] = QSPI1->DCR;
    g_wd[9] = QSPI1->CCR;
    w25d_delay_us(5000);

    /* --- 原始读回 0x400000 / 0x400001 --- */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    g_wd[10] = (uint32_t)w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
    g_wd[11] = QSPI1->SR;
    for (i = 0; i < 32; i++) { g_wd_rd0[i] = tmp[i]; }
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_rd1[i] = tmp[i]; }
}

/* [BRING-UP] 写路径诊断 v2: 擦除 -> 读(擦除态) -> 编程 -> 读(编程后)
 *  g_wd_er0[32]: 擦除后从 QSPI 0x400000 读 32B
 *  g_wd_er1[32]: 擦除后从 QSPI 0x400001 读 32B
 *  g_wd_pg0[32]: 编程后从 QSPI 0x400000 读 32B
 *  g_wd_pg1[32]: 编程后从 QSPI 0x400001 读 32B
 *  g_wd2[...]: 各步骤返回码/状态
 */
volatile uint8_t  g_wd_er0[32];
volatile uint8_t  g_wd_er1[32];
volatile uint8_t  g_wd_pg0[32];
volatile uint8_t  g_wd_pg1[32];
volatile uint32_t g_wd2[12];
volatile uint32_t g_wd2_done;
volatile uint8_t  g_wd_a0[32];      /* SIOXEN=1 后读 QSPI 0x000000 */
volatile uint8_t  g_wd_a1[32];      /* SIOXEN=1 后读 QSPI 0x000001 */

void W25_Write_Diag2(void)
{
    uint8_t tmp[32];
    uint8_t pat[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
    int i;

    if (g_wd2_done) { return; }
    g_wd2_done = 1;
    g_wd2[0] = 0x5A5A0013u;                 /* 版本标记: QSIOX输入PU + SIOXEN=1 */

    /* 重新初始化 QSPI (DFM) */
    QSPI_Cmd(QSPI1, DISABLE);
    w25d_delay_us(200);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_SetFIFOThreshold(QSPI1, 1);
    QSPI_Cmd(QSPI1, ENABLE);
    w25d_delay_us(200);
    QSPI1->SR = 0x1Fu;

    /* --- 1) 擦除扇区: QSPI addr 0x400000 --- */
    w25d_xfer(0x06, 0, 0, 0, 0, 0);
    g_wd2[1] = (uint32_t)w25d_xfer(0x20, 0x400000u, 1, 0, 0, 0);
    w25d_delay_us(100000u);                 /* 等擦除完成 */
    w25d_busy_done(500);

    /* --- 1b) 先读 QSPI 0x000000 附近 (W25 起始区, 应有固件/数据) --- */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x000000u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_a0[i] = tmp[i]; }
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x000001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_a1[i] = tmp[i]; }

    /* --- 2) 读擦除态 --- */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    g_wd2[2] = (uint32_t)w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_er0[i] = tmp[i]; }
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_er1[i] = tmp[i]; }

    /* --- 3) 页编程 8 字节 (先填 FIFO 再 START) --- */
    w25d_xfer(0x06, 0, 0, 0, 0, 0);
    g_wd2[3] = (uint32_t)w25d_xfer(0x02, 0x400000u, 1, pat, 8u, 0);
    g_wd2[4] = g_w25d_wr_bytes;
    g_wd2[5] = QSPI1->SR;
    w25d_delay_us(5000);

    /* --- 4) 读编程后 --- */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    g_wd2[6] = (uint32_t)w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_pg0[i] = tmp[i]; }
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_wd_pg1[i] = tmp[i]; }

    g_wd2[7] = QSPI1->SR;
    g_wd2[8] = QSPI1->CR;
    g_wd2[9] = QSPI1->CCR;
}

/* [BRING-UP] 读命令矩阵测试: 0x9F/0x05/0x03/0x0B/0x6B */
volatile uint8_t  g_m_id[8];
volatile uint8_t  g_m_sr[8];
volatile uint8_t  g_m_r03[32];
volatile uint8_t  g_m_r0b[32];
volatile uint8_t  g_m_r6b[32];
volatile uint32_t g_m_st[12];
volatile uint32_t g_m_ver;
volatile uint32_t g_m_done;

static int w25d_read_ex(uint8_t ins, uint32_t addr, int has_addr,
                        uint32_t dmode, uint32_t dummy,
                        uint8_t *buf, uint32_t len)
{
    uint32_t ccr, k, guard;

    QSPI1->CR &= ~QSPI_CR_START;
    QSPI1->SR = 0x1Fu;
    {
        uint32_t w;
        for (w = 0; w < 200u && (QSPI1->SR & QSPI_SR_BUSY); w++) {
            WDT_FEED();
            w25d_delay_us(5);
        }
    }
    QSPI1->SR = 0x1Fu;

    ccr = (uint32_t)ins | QSPI_CCR_IMODE_0 | dmode | QSPI_CCR_FMODE_0;
    if (has_addr) { ccr |= QSPI_CCR_ADMODE_0 | QSPI_CCR_ADSIZE_1; }
    if (dummy)   { ccr |= (dummy << 18); }
    QSPI1->CCR = ccr;
    QSPI1->DLR = len - 1u;
    if (has_addr) { QSPI1->AR = addr; }
    QSPI1->CR |= QSPI_CR_START;

    k = 0; guard = 0;
    while (k < len) {
        if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_FT)) {
            buf[k++] = (uint8_t)QSPI_ReceiveData8(QSPI1);
            guard = 0;
        } else if (QSPI_GetFlagStatus(QSPI1, QSPI_FLAG_TE)) {
            w25d_recover(); return -2;
        } else if (++guard > 2000u) {
            w25d_recover(); return -3;
        } else {
            WDT_FEED();
            w25d_delay_us(2);
        }
    }
    return w25d_wait_tc(100);
}


/* [BRING-UP] W25 完整标定: 显式 DFM 初始化 -> ID -> 擦除 -> 读 -> 编程 -> 读 */
volatile uint8_t  g_z_id[8];
volatile uint8_t  g_z_sr[8];
volatile uint8_t  g_z_er[32];       /* 擦除后,QSPI 0x400000 起读 32B */
volatile uint8_t  g_z_er1[32];      /* 擦除后,QSPI 0x400001 起读 32B */
volatile uint8_t  g_z_pg[32];       /* 编程后,QSPI 0x400000 起读 32B */
volatile uint8_t  g_z_pg1[32];      /* 编程后,QSPI 0x400001 起读 32B */
volatile uint32_t g_z_st[10];
volatile uint32_t g_z_ver;
volatile uint32_t g_z_done;


/* [BRING-UP] 产品 W25 DFM 驱动 API 自测: 擦写读校验
 *  g_wz[0]=W25_Write 返回, g_wz[1]=W25_Read 比较结果(0=一致), g_wz[2]=magic
 *  g_wz_rd[16]: 读回数据
 */
volatile uint32_t g_wz[12];
volatile uint8_t  g_wz_rd[16];
volatile uint8_t  g_wz_rd2[16];
volatile uint8_t  g_wz_rd3[16];
volatile uint32_t g_wz_magic;
volatile uint32_t g_wz_done;

void W25_ApiTest(void)
{
    extern volatile uint32_t g_wsc[8];
    extern volatile uint8_t  g_wsc_rd[16];
    extern volatile uint8_t  g_wsc_id[4];
    extern void W25_SelfCheck(void);
    extern volatile uint32_t g_wsp[8];
    static const uint8_t pat[16] = {
        0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88,
        0x99, 0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0x5A, 0xA5
    };
    W25_Status_t st;
    int i;

    if (g_wz_done) { return; }
    g_wz_done = 1;
    g_wz_magic = 0x5A5A0031u;

    /* 1) driver internal self-check (calibrated sequence) */
    W25_SelfCheck();
    for (i = 0; i < 8; i++) { g_wz[i] = g_wsc[i]; }
    for (i = 0; i < 16; i++) { g_wz_rd[i] = g_wsc_rd[i]; }
    g_wz_rd2[0] = g_wsc_id[0];
    g_wz_rd2[1] = g_wsc_id[1];
    g_wz_rd2[2] = g_wsc_id[2];

    /* 2) W25_Write wrapper test */
    st = W25_Write(0x200100u, pat, 16u);
    g_wz[8] = (uint32_t)st;
    g_wz[9] = g_wsp[1];
    g_wz[10] = g_wsp[2];
    g_wz[11] = g_wsp[4];
    for (i = 0; i < 16; i++) { g_wz_rd3[i] = 0; }
    W25_Read(0x200100u, (uint8_t *)g_wz_rd3, 16u);
}

void W25_Calib(void)
{
    uint8_t pat[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
    int i;

    if (g_z_done) { return; }
    g_z_done = 1;

    /* GPIO: SCK/CS 输出, QSIOX 输入上拉 */
    GPIOB_ModeCfg(GPIO_Pin_19, GPIO_ModeOut_PP_5mA);
    GPIOB_ModeCfg(GPIO_Pin_18, GPIO_ModeOut_PP_5mA);
    GPIOB_SetBits(GPIO_Pin_18);
    GPIOB_ModeCfg(GPIO_Pin_0,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_1,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_21, GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_20, GPIO_ModeIN_PU);

    /* 显式 DFM 初始化 */
    QSPI_Cmd(QSPI1, DISABLE);
    w25d_delay_us(200);
    {
        QSPI_InitTypeDef init;
        init.QSPI_Prescaler = 1;
        init.QSPI_CKMode    = QSPI_CKMode_Mode0;
        init.QSPI_CSHTime   = QSPI_CSHTime_8Cycle;
        init.QSPI_FSize     = 23;
        init.QSPI_FSelect   = QSPI_FSelect_1;
        init.QSPI_DFlash    = QSPI_DFlash_Enable;
        QSPI_Init(QSPI1, &init);
    }
    QSPI_SetFIFOThreshold(QSPI1, 1);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_Cmd(QSPI1, ENABLE);
    w25d_delay_us(200);
    g_z_st[7] = QSPI1->CR;
    g_z_st[8] = QSPI1->DCR;

    /* ID / SR */
    for (i = 0; i < 8; i++) { g_z_id[i] = 0; }
    g_z_st[0] = (uint32_t)w25d_read_ex(0x9F, 0, 0, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_id, 6u);
    for (i = 0; i < 8; i++) { g_z_sr[i] = 0; }
    w25d_read_ex(0x05, 0, 0, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_sr, 2u);

    /* 擦除扇区 @ QSPI 0x400000 */
    w25d_xfer(0x06, 0, 0, 0, 0, 0);
    g_z_st[1] = (uint32_t)w25d_xfer(0x20, 0x400000u, 1, 0, 0, 0);
    w25d_delay_us(100000u);
    w25d_busy_done(500);

    /* 读擦除态 */
    for (i = 0; i < 32; i++) { g_z_er[i] = 0; }
    w25d_read_ex(0x03, 0x400000u, 1, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_er, 32u);
    for (i = 0; i < 32; i++) { g_z_er1[i] = 0; }
    w25d_read_ex(0x03, 0x400001u, 1, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_er1, 32u);

    /* 编程 8 字节: 先做 DFM 交错 (偶数位 dummy, 奇数位真实数据) */
    {
        uint8_t pat16[16];
        for (i = 0; i < 8; i++) {
            pat16[i * 2 + 0] = 0x00u;        /* FLASH1 (无器件) */
            pat16[i * 2 + 1] = pat[i];       /* FLASH2 (W25) */
        }
        w25d_xfer(0x06, 0, 0, 0, 0, 0);
        g_z_st[2] = (uint32_t)w25d_xfer(0x02, 0x400000u, 1, pat16, 16u, 0);
    }
    g_z_st[3] = g_w25d_wr_bytes;
    w25d_delay_us(5000);

    /* 读编程后 */
    for (i = 0; i < 32; i++) { g_z_pg[i] = 0; }
    w25d_read_ex(0x03, 0x400000u, 1, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_pg, 32u);
    for (i = 0; i < 32; i++) { g_z_pg1[i] = 0; }
    w25d_read_ex(0x03, 0x400001u, 1, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_z_pg1, 32u);

    g_z_st[4] = QSPI1->SR;
    g_z_ver = 0x5A5A0017u;   /* 交错写验证 */
}

void W25_Read_Diag(void)
{
    int i;

    if (g_m_done) { return; }
    g_m_done = 1;
    g_m_ver = 0x5A5A0015u;

    /* GPIO: SCK/CS 输出, QSIOX 输入上拉 */
    GPIOB_ModeCfg(GPIO_Pin_19, GPIO_ModeOut_PP_5mA);
    GPIOB_ModeCfg(GPIO_Pin_18, GPIO_ModeOut_PP_5mA);
    GPIOB_SetBits(GPIO_Pin_18);
    GPIOB_ModeCfg(GPIO_Pin_0,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_1,  GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_21, GPIO_ModeIN_PU);
    GPIOB_ModeCfg(GPIO_Pin_20, GPIO_ModeIN_PU);

    QSPI_Cmd(QSPI1, DISABLE);
    w25d_delay_us(200);
    {
        QSPI_InitTypeDef init;
        init.QSPI_Prescaler = 1;
        init.QSPI_CKMode    = QSPI_CKMode_Mode0;
        init.QSPI_CSHTime   = QSPI_CSHTime_8Cycle;
        init.QSPI_FSize     = 23;                 /* DFM 总容量 16MB */
        init.QSPI_FSelect   = QSPI_FSelect_1;
        init.QSPI_DFlash    = QSPI_DFlash_Enable; /* 双闪存模式 */
        QSPI_Init(QSPI1, &init);
    }
    QSPI_SetFIFOThreshold(QSPI1, 1);
    QSPI_EnableQuad(QSPI1, DISABLE);
    QSPI_Cmd(QSPI1, ENABLE);
    w25d_delay_us(200);
    g_m_st[7] = QSPI1->CR;      /* 初始化后 CR 快照 */
    g_m_st[8] = QSPI1->DCR;

    /* A: JEDEC ID 6 字节 (奇数位) */
    for (i = 0; i < 8; i++) { g_m_id[i] = 0; }
    g_m_st[0] = (uint32_t)w25d_read_ex(0x9F, 0, 0, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_m_id, 6u);

    /* B: 状态寄存器 2 字节 */
    for (i = 0; i < 8; i++) { g_m_sr[i] = 0; }
    g_m_st[1] = (uint32_t)w25d_read_ex(0x05, 0, 0, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_m_sr, 2u);

    /* C: 0x03 普通读 32B @ QSPI 0x400000 */
    for (i = 0; i < 32; i++) { g_m_r03[i] = 0; }
    g_m_st[2] = (uint32_t)w25d_read_ex(0x03, 0x400000u, 1, QSPI_CCR_DMODE_0, 0, (uint8_t *)g_m_r03, 32u);

    /* D: 0x0B 快速读 (8 dummy) 32B @ QSPI 0x400000 */
    for (i = 0; i < 32; i++) { g_m_r0b[i] = 0; }
    g_m_st[3] = (uint32_t)w25d_read_ex(0x0B, 0x400000u, 1, QSPI_CCR_DMODE_0, 8, (uint8_t *)g_m_r0b, 32u);

    /* E: 0x6B 四线读 (8 dummy, SIOXEN=1) 32B @ QSPI 0x400000 */
    QSPI_EnableQuad(QSPI1, ENABLE);
    for (i = 0; i < 32; i++) { g_m_r6b[i] = 0; }
    g_m_st[4] = (uint32_t)w25d_read_ex(0x6B, 0x400000u, 1, QSPI_CCR_DMODE, 8, (uint8_t *)g_m_r6b, 32u);
    QSPI_EnableQuad(QSPI1, DISABLE);

    g_m_st[5] = QSPI1->SR;
    g_m_st[6] = QSPI1->CCR;
}



void W25_DFM_Diag(void)
{
    uint8_t tmp[32], pat[32];
    int i, st;

    g_w25d_step = 0;
    g_w25d_sr = 0x5A5A0007u;      /* 版本标记: v7 (Mode3) */

    /* 重新初始化 QSPI (DFM) —— 清掉产品 W25_Init 可能留下的错误状态 */
    QSPI_Cmd(QSPI1, DISABLE);
    w25d_delay_us(50);
    {
        QSPI_InitTypeDef init;
        init.QSPI_Prescaler = 7;
        init.QSPI_CKMode    = QSPI_CKMode_Mode3;   /* Mode3 验证写数据位对齐 */
        init.QSPI_CSHTime   = QSPI_CSHTime_8Cycle;
        init.QSPI_FSize     = 23;
        init.QSPI_FSelect   = QSPI_FSelect_1;
        init.QSPI_DFlash    = QSPI_DFlash_Enable;
        QSPI_Init(QSPI1, &init);
        QSPI_SetFIFOThreshold(QSPI1, 10);
    }
    QSPI_Cmd(QSPI1, ENABLE);
    w25d_delay_us(1000);
    g_w25d_step = 1;

    /* JEDEC ID */
    for (i = 0; i < 6; i++) { tmp[i] = 0; }
    w25d_xfer(0x9F, 0, 0, tmp, 6, 1);
    for (i = 0; i < 3; i++) { g_w25d_id[i] = tmp[i * 2 + 1]; }
    g_w25d_step = 2;

    /* 状态寄存器原始值 */
    for (i = 0; i < 2; i++) { tmp[i] = 0xFF; }
    w25d_xfer(0x05, 0, 0, tmp, 2, 1);
    g_w25d_srraw[0] = tmp[0];
    g_w25d_srraw[1] = tmp[1];
    g_w25d_step = 3;

    /* 记录 QSPI 配置, 确认 DFM/FSIZE 是否生效 */
    g_w25d_qcr  = QSPI1->CR;
    g_w25d_qdcr = QSPI1->DCR;
    g_w25d_step = 4;

    /* 擦除尝试 1: 目标地址 A=0x7E0000 -> QSPI 0xFC0000 (需要 FSIZE>=23) */
    w25d_xfer(0x06, 0, 0, 0, 0, 0);
    st = w25d_xfer(0x20, W25D_QADDR, 1, 0, 0, 0);
    g_w25d_er = (uint32_t)((st & 0xFF) | ((uint32_t)QSPI1->SR << 8));
    g_w25d_step = 5;
    w25d_delay_us(80000u);
    w25d_busy_done(300);
    g_w25d_step = 6;

    /* 擦除尝试 2: 若上面失败, 试 0x400000 (4MB, 肯定在 8MB 内) */
    if (!(g_w25d_er & 0x01u) == 0 || (g_w25d_er & 0xFFu) != 1u) {
        w25d_xfer(0x06, 0, 0, 0, 0, 0);
        st = w25d_xfer(0x20, 0x400000u, 1, 0, 0, 0);
        g_w25d_er2 = (uint32_t)((st & 0xFF) | ((uint32_t)QSPI1->SR << 8));
        g_w25d_step = 7;
        w25d_delay_us(80000u);
        w25d_busy_done(300);
        g_w25d_step = 8;
    } else {
        g_w25d_er2 = 0xDEADBEEFu;
        g_w25d_step = 8;
    }

    /* 页编程: 32 字节, 奇数位置=真实数据, 偶数位置=dummy (DFM 交错) */
    for (i = 0; i < 8; i++) {
        pat[i] = (uint8_t)(0x11u * (uint32_t)(i + 1));   /* 11 22 33 44 55 66 77 88 */
    }
    w25d_xfer(0x06, 0, 0, 0, 0, 0);
    g_w25d_step = 9;
    st = w25d_xfer(0x02, 0x400000u, 1, pat, 8u, 0);
    g_w25d_wr = (uint32_t)((st & 0xFF) | ((uint32_t)QSPI1->SR << 8));
    g_w25d_step = 10;
    w25d_delay_us(50000u);
    w25d_busy_done(300);
    g_w25d_step = 11;

    /* 原始读回: QSPI 0x400000 与 0x400001 (刚编程区) */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_w25d_even[i] = tmp[i]; }
    g_w25d_step = 12;

    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_w25d_odd[i] = tmp[i]; }
    g_w25d_step = 13;

    /* 原始读回: QSPI 0x400000 与 0x400001 */
    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_w25d_even2[i] = tmp[i]; }
    g_w25d_step = 14;

    for (i = 0; i < 32; i++) { tmp[i] = 0; }
    w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
    for (i = 0; i < 32; i++) { g_w25d_odd2[i] = tmp[i]; }
    g_w25d_step = 15;

}
#endif /* DEBUG_BENCH_MODE */


#if DEBUG_BENCH_MODE
/* [BRING-UP] W25 写路径测试: 主循环里周期执行一次 [写使能+页编程],
 * 交替 SIOXEN=0/1 (RB_QSPI_SIOXEN 决定 QSIOX/FLASH2 数据输出驱动)。
 * 结果存 g_pg_* 供调试器读取; 不用死循环, 保证系统稳定可连接。 */
volatile uint32_t g_pg_cnt;
volatile uint32_t g_pg_mode;        /* 本次使用的 SIOXEN 值 */
volatile uint32_t g_pg_sr;
volatile uint32_t g_pg_wrbytes;
volatile uint8_t  g_pg_pat[8] = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};
volatile uint8_t  g_pg_rd0[32];     /* 从 QSPI 0x400000 读 32B 原始 */
volatile uint8_t  g_pg_rd1[32];     /* 从 QSPI 0x400001 读 32B 原始 */
volatile uint32_t g_pg_rdstamp;     /* 读回时的计数 */

void W25_Prog_Once(void)
{
    static uint32_t n;
    uint8_t tmp[32];
    int i;

    n++;
    g_pg_mode = (n & 1u);                       /* 交替 SIOXEN 0/1 */
    QSPI_EnableQuad(QSPI1, g_pg_mode ? ENABLE : DISABLE);
    QSPI_SetFIFOThreshold(QSPI1, 1);

    w25d_xfer(0x06, 0, 0, 0, 0, 0);                              /* 写使能 */
    w25d_delay_us(500);                                          /* 等 QSPI/Flash 完全空闲 */
    w25d_xfer(0x02, 0x400000u, 1, (uint8_t *)g_pg_pat, 8u, 0);  /* 页编程 */
    w25d_delay_us(500);                                          /* 等编程完成再循环 */
    g_pg_wrbytes = g_w25d_wr_bytes;
    g_pg_sr = QSPI1->SR;
    QSPI1->SR = 0x1Fu;
    g_pg_cnt++;

    if ((n & 7u) == 0u) {
        for (i = 0; i < 32; i++) { tmp[i] = 0; }
        w25d_xfer(0x03, 0x400000u, 1, tmp, 32u, 1);
        for (i = 0; i < 32; i++) { g_pg_rd0[i] = tmp[i]; }
        for (i = 0; i < 32; i++) { tmp[i] = 0; }
        w25d_xfer(0x03, 0x400001u, 1, tmp, 32u, 1);
        for (i = 0; i < 32; i++) { g_pg_rd1[i] = tmp[i]; }
        g_pg_rdstamp = n;
    }
}
#endif /* DEBUG_BENCH_MODE */

/* [BRING-UP] CU 加载诊断 (调试器可读) */
volatile uint8_t  g_cu_dbg[32];
volatile uint32_t g_cu_magic;
volatile uint32_t g_cu_rc;
volatile uint32_t g_cu_ok;
volatile uint8_t  g_cu_dbg2[24];

#if PROBE_PB4_BLINK || PROBE_PB4_OD
/* PB4 探针心跳 / 自检结果 (调试器读取):
 *   g_probe_cnt: 每次翻转 +1
 *   g_btn_dbg[0]: 浮空输入 200 次采样中读到高的次数 (开漏高相位 = 外部 10k 是否在)
 *   g_btn_dbg[3]: 推挽输出低读回 (0 正常)
 *   g_btn_dbg[5]: 自检完成标记 0xA5 */
volatile uint32_t g_probe_cnt = 0;
volatile uint8_t g_btn_dbg[8];
#endif

#if DFM_QUAD_BENCH
/* DFM 四线读台架基准结果 (ticks @ 15MHz SysTick):
 *   [0]=4KB 读耗时 ticks, [1]=4096, [2]=首 4B (期望 0x035F5543 "CU_\x03"),
 *   [3]=64B 读耗时 ticks, [4]=本次编译 DFM_QUAD_READ 值 */
volatile uint32_t g_bq[8];
#endif

/* [PERF] CORECFGR (CSR 0xBC0): 打开 ROM 区循环体/跳转加速。
 * 数据手册: bit3 ROM_LOOP_ACC (<=128B 循环全加速, <=256B 部分),
 *           bit2 ROM_JUMP_ACC (跳转加速), bit[1:0] FETCH_MODE (复位 01=预取开)。
 * 复位值均为 0, SDK 从不设置 -> 从 Flash 取指的循环/跳转一直未加速。 */
__HIGH_CODE
static void CoreCfg_EnableAccel(void)
{
    uint32_t v;
    __asm__ volatile ("csrr %0, 0xbc0" : "=r"(v));
    v |= (uint32_t)((1u << 3) | (1u << 2));
    v &= ~(uint32_t)3u;                      /* FETCH_MODE = 01: prefetch on */
    v |= (uint32_t)1u;
    __asm__ volatile ("csrw 0xbc0, %0" :: "r"(v));
    __asm__ volatile ("csrr %0, 0xbc0" : "=r"(v));
    g_corecfg_after = v;
}

int main(void)
{
    uint8_t df_selftest_ok;

    DBG_BREAD(0, 1);          /* app main 入口 */

#if PROBE_PA9_BLINK
    /* 最小探针: 不初始化时钟, 直接用复位默认时钟; PA9 推挽输出翻转 + 喂狗.
     * 目的: 判断芯片是否在执行我们的代码 (PA9 有方波 = 执行正常). */
    WDT_Rescue();
    GPIOA_ModeCfg(GPIO_Pin_9, GPIO_ModeOut_PP_5mA);
    for (;;) {
        volatile uint32_t i;
        GPIOA_SetBits(GPIO_Pin_9);
        for (i = 0; i < 300000u; i++) { __nop(); }
        GPIOA_ResetBits(GPIO_Pin_9);
        for (i = 0; i < 300000u; i++) { __nop(); }
        R32_IWDG_KR = 0xAAAAu;
    }
#endif

#if PROBE_PB4_OD
    /* 最小开漏探针: 只做主循环 GPIO 开漏翻转 (输出低 ↔ 浮空输入)。
     * 不初始化时钟/屏幕/BLE/ADC —— 用来把"引脚是否真的能驱动/是否连到外部网络"
     * 与所有固件逻辑彻底隔离。 */
    WDT_Rescue();
    {
        /* 一次性自检: 浮空输入(无内部上下拉)采样 200 次 —— 只有外部 10k 上拉存在时
         * 才会读到高; 全 0 ⇒ PB4 与外部 10k/按键网络断开。 */
        uint32_t n;
        volatile uint32_t d;
        uint32_t hi = 0u;

        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_Floating);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        for (n = 0u; n < 200u; n++) {
            if (GPIOB_ReadPortPin(BTN_PIN) != 0u) { hi++; }
            for (d = 0u; d < 2000u; d++) { __nop(); }
            if ((n & 0x1Fu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
        }
        g_btn_dbg[0] = (uint8_t)hi;

        /* 低相位读回 (推挽输出低, 应读回 0) */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeOut_PP_5mA);
        GPIOB_ResetBits(BTN_PIN);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        g_btn_dbg[3] = (GPIOB_ReadPortPin(BTN_PIN) != 0u) ? 1u : 0u;
        g_btn_dbg[5] = 0xA5u;
    }

    for (;;) {
        uint32_t n;
        volatile uint32_t i;

        /* 开漏低: 推挽输出 0 (主动灌电流) ~1 秒 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeOut_PP_5mA);
        GPIOB_ResetBits(BTN_PIN);
        for (n = 0u; n < 8u; n++) {
            for (i = 0u; i < 200000u; i++) { __nop(); }
            R32_IWDG_KR = 0xAAAAu;
        }
        g_probe_cnt++;

        /* 开漏高: 浮空输入(完全高阻), 只靠外部 10k 上拉到 3.3V ~1 秒 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_Floating);
        for (n = 0u; n < 8u; n++) {
            for (i = 0u; i < 200000u; i++) { __nop(); }
            R32_IWDG_KR = 0xAAAAu;
        }
        g_probe_cnt++;
    }
#endif

#if PROBE_PB4_BLINK
    /* 按键网络连通性探针 (V4.29.x 诊断): 不初始化时钟/屏幕/BLE, 只让 PB4 出方波。
     *
     * 波形: 低 250ms (推挽拉 0) → 高 250ms (切回上拉输入, 靠外部 10k 上拉到 3.3V)。
     * 高压相是高阻态 ⇒ 台架上哪怕误按按键也不会与推挽输出打架。
     * 量测点: SW1 的 2 脚 / R22 的 1 脚 / BTN 网络 (任一点对 GND)。
     * 判定:
     *   · 0V↔3.3V、约 2Hz 方波         ⇒ MCU 引脚 ↔ 按键网络连通;
     *   · 按住按键时仍持续跳变          ⇒ SW1 没闭合 (开关/焊接问题);
     *   · 完全没有跳变                  ⇒ 引脚或走线断。 */
    WDT_Rescue();
    GPIOB_ModeCfg(BTN_PIN, GPIO_ModeOut_PP_5mA);

    /* ---- 内部自检: 不需要外部仪表, 用引脚自身验证"外部网络到底接没接" ----
     * 思路: 内部下拉(~30-50k) 与外部 10k 上拉会分压出 ~2.0V ⇒ 输入读到高;
     *       若 PB4 与外部网络断开, 内部下拉读到稳定的低。 */
    {
        uint32_t n;
        volatile uint32_t d;
        uint32_t hi;

        /* [0] 浮空输入 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_Floating);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        hi = 0u;
        for (n = 0u; n < 200u; n++) {
            if (GPIOB_ReadPortPin(BTN_PIN) != 0u) { hi++; }
            for (d = 0u; d < 2000u; d++) { __nop(); }
            if ((n & 0x1Fu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
        }
        g_btn_dbg[0] = (uint8_t)hi;

        /* [1] 内部上拉输入 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_PU);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        hi = 0u;
        for (n = 0u; n < 200u; n++) {
            if (GPIOB_ReadPortPin(BTN_PIN) != 0u) { hi++; }
            for (d = 0u; d < 2000u; d++) { __nop(); }
            if ((n & 0x1Fu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
        }
        g_btn_dbg[1] = (uint8_t)hi;

        /* [2] 内部下拉输入 ← 关键项 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_PD);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        hi = 0u;
        for (n = 0u; n < 200u; n++) {
            if (GPIOB_ReadPortPin(BTN_PIN) != 0u) { hi++; }
            for (d = 0u; d < 2000u; d++) { __nop(); }
            if ((n & 0x1Fu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
        }
        g_btn_dbg[2] = (uint8_t)hi;

        /* [3] 推挽输出低读回 */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeOut_PP_5mA);
        GPIOB_ResetBits(BTN_PIN);
        for (d = 0u; d < 20000u; d++) { __nop(); }
        g_btn_dbg[3] = (GPIOB_ReadPortPin(BTN_PIN) != 0u) ? 1u : 0u;

        /* [4] 推挽输出高读回 (短暂, 台架误按也不会长时间短路) */
        GPIOB_SetBits(BTN_PIN);
        for (d = 0u; d < 2000u; d++) { __nop(); }
        g_btn_dbg[4] = (GPIOB_ReadPortPin(BTN_PIN) != 0u) ? 1u : 0u;
        GPIOB_ResetBits(BTN_PIN);

        g_btn_dbg[5] = 0xA5u;    /* 自检完成标记 */
    }

    for (;;) {
        uint32_t n;
        volatile uint32_t i;

        /* 约 3 秒: 推挽输出低 (DMM 能稳定读到 0V) */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeOut_PP_5mA);
        GPIOB_ResetBits(BTN_PIN);
        for (n = 0u; n < 24u; n++) {
            for (i = 0u; i < 200000u; i++) { __nop(); }
            R32_IWDG_KR = 0xAAAAu;
        }
        g_probe_cnt++;

        /* 约 1 秒: 释放成上拉输入 (外部 10k 拉高到 3.3V, 高阻态) */
        GPIOB_ModeCfg(BTN_PIN, GPIO_ModeIN_PU);
        for (n = 0u; n < 8u; n++) {
            for (i = 0u; i < 200000u; i++) { __nop(); }
            R32_IWDG_KR = 0xAAAAu;
        }
        g_probe_cnt++;
    }
#endif

    /* --- 根因修复: 看门狗急救 (必须最先执行) ---
     * 芯片可能被上一次固件的 IWDG 留在 "0.51s 短超时 + 写保护" 状态,
     * 且该状态跨复位保留。启动链 (bootloader/时钟/自检页/1.5s 停留)
     * 远长于 0.51s, 若不先急救就会被看门狗反复复位 => 背光亮一下、
     * 屏无显示、BLE 不广播。WDT_Rescue() 把超时重配成约 32.8s 并重装计数,
     * 之后 Delay_Ms 每 10ms 再喂一次狗, 启动链全程安全。 */
    WDT_Rescue();
    DBG_BREAD(0, 2);          /* WDT 急救完成 */
    CoreCfg_EnableAccel();    /* [PERF] ROM 循环/跳转加速 */

    /* --- 系统时钟 ---
     * 晶振 X1 = 32MHz / 负载电容 8pF (见硬件规格), 因此内部匹配电容
     * 必须选 HSECap_24p。旧值 HSECap_20p 与硬件不符, 会降低 HSE 起振裕量。
     * 供电低于 2.3V 时主频不能超过 48MHz。
     * R3-F: SetSysClock() 内部的 HSE/PLL 就绪等待已加超时; 起振失败会回退
     *   内部 HSI PLL 48MHz 并置 g_sysclk_fallback —— 屏幕自检页的 CLK 行会显示
     *   "FB", 但启动继续 (不黑屏、不挂死), BLE 仍可用。 */
#if DEBUG_BENCH_MODE
    /* [BRING-UP] 量产工况时钟: 120MHz = HSI RC16M -> PLL 480MHz / 4
     *   - 不依赖外部晶振 (晶振仍未起振), 与量产 HSE_PLL_120MHz 主频一致
     *   - SetSysClock() 内部自动配 Flash 等待周期 (div<10 -> FLASH_CFG=0x02)
     *   - 启动自检: 读回 CLK_SYS_CFG 与 GetSysClock(), 不符则自动回退 80MHz,
     *     保证任何异常都不会把芯片留在不可用状态 */
#if BENCH_HSE_CLOCK
    /* [BRING-UP] 32 MHz / 12 pF crystal populated -> run on HSE -> PLL 120 MHz.
     * Try the spec capacitance (12 pF) with both bias settings first, then a
     * full capacitance scan; fall back to the previous HSI RC 120 MHz clock if
     * the crystal does not start.  Outcome is left in g_hse_ok/g_hse_tune/
     * g_hse_mode for the debugger. */
    /* [BRING-UP] 32 MHz / 12 pF crystal bring-up with STABILITY check.
     *
     * The ready bit alone is not enough: the 32 MHz oscillator can start and
     * then stop again, in which case the chip's safe mode silently switches
     * back to the internal RC -> peripheral timing (QSPI/LCD) breaks.  So the
     * load-capacitance/bias candidates are each kept running for 200 ms and
     * only a candidate that stays on the crystal (OSC32M_SEL + ready still
     * set) is accepted.  Order starts at the 12 pF spec value and then walks
     * the usual per-pin load values (a 12 pF crystal usually wants ~18-20 pF
     * per pin once the PCB stray capacitance is included). */
    {
        /* 24 pF first (datasheet: commonly used value for the internal
         * load capacitance), then 18, 20, 22, 16, 14, 12 pF */
        static const uint8_t caps[7] = { 7u, 4u, 5u, 6u, 3u, 2u, 1u };
        uint32_t mask_ok = 0u;
        uint32_t mask_stable = 0u;
        uint8_t  best = 0xFFu;
        uint8_t  i;

        Delay_Init();          /* Delay_Ms(1) is the stability window */

        for (i = 0u; i < 7u; i++) {
            uint8_t t = (uint8_t)((caps[i] << 4) | 3u);   /* bias 150 % */
            uint16_t n;
            uint8_t  stable = 1u;

            if (HSE_TryTune(t) == 0xFFu) {
                continue;                                 /* did not start */
            }
            mask_ok |= (uint32_t)(1u << i);
            for (n = 0u; n < 1000u; n++) {
                Delay_Ms(1u);
                if ((R16_CLK_SYS_CFG & 0x0A00u) != 0x0A00u) {
                    stable = 0u;                          /* fell back */
                    break;
                }
            }
            if (stable != 0u) {
                mask_stable |= (uint32_t)(1u << i);
                if (best == 0xFFu) { best = t; }
            }
        }
        g_hse_scan_mask   = mask_ok;
        g_hse_stable_mask = mask_stable;
        g_hse_tune        = (uint32_t)best;
        if (best != 0xFFu) {
            g_hse_mode = 1u;
            (void)HSE_TryTune(best);      /* re-apply the winner */
            sys_safe_access_enable();
            R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_KEEP;   /* halt must not stop HSE/PLL */
            sys_safe_access_disable();
            g_sysclk_fallback = 0u;
            SetSysClock(SYSCLK_FREQ);
            g_hse_ok = (g_sysclk_fallback == 0u) ? 1u : 0u;
        }
        if (g_hse_ok == 0u) {
            g_hse_mode = 0u;
            g_sysclk_fallback = 1u;
            SetSysClock(CLK_SOURCE_HSI_PLL_120MHz);
            if (GetSysClock() != 120000000u) {
                SetSysClock(CLK_SOURCE_HSI_PLL_80MHz);
            }
        }
        g_clk_cfg_boot = (uint32_t)R16_CLK_SYS_CFG;
        g_fsys_boot    = GetSysClock();
        g_clk_now      = g_clk_cfg_boot;
    }
#else
    SetSysClock(CLK_SOURCE_HSI_PLL_120MHz);
    {
        uint16_t cfg = R16_CLK_SYS_CFG;
        uint32_t fsys = GetSysClock();
        if (((cfg & 0x1Fu) != 4u) || ((cfg & 0x0800u) == 0u) || (fsys != 120000000u)) {
            g_sysclk_fallback = 1u;
            SetSysClock(CLK_SOURCE_HSI_PLL_80MHz);
        }
        g_clk_cfg_boot = (uint32_t)R16_CLK_SYS_CFG;
        g_fsys_boot    = GetSysClock();
    }

    sys_safe_access_enable();
    R8_XT32M_TUNE = 0xB3u;
    R8_HFCK_PWR_CTRL |= (RB_CLK_XT32M_PON | RB_CLK_XT32M_KEEP);
    sys_safe_access_disable();
#endif
#else
    /* 量产: HSE 32MHz + PLL 120MHz (8pF 晶振匹配) */
    HSECFG_Capacitance(HSECap_20p);   /* 与 CH587M 同步: 2026-11-20 电容扫描择优 20p */
    SetSysClock(SYSCLK_FREQ);
    sys_safe_access_enable();
    R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_KEEP;   /* halt must not stop HSE/PLL */
    sys_safe_access_disable();
#endif

    Delay_Init();
    WDT_FEED();
    /* [BRING-UP] Flash 等待周期在线调参: 调试器在 reset halt 后写
     *   0x2003FFF0 = magic 0x464C5348 ("FLSH"), 0x2003FFF4 = new FLASH_CFG,
     *   0x2003FFF8 = new FLASH_SCK (bit 8 = valid), 然后 resume 即生效。 */
    g_flash_cfg_dbg = (uint32_t)R8_FLASH_CFG;
    g_flash_sck_dbg = (uint32_t)R8_FLASH_SCK;
        ErrorCounters_Init();
    DBG_BREAD(0, 3);          /* 时钟+Delay 完成 */

    /* --- GPIO ---
     * 屏幕 / QSPI / ADC / 充电状态的引脚都在各自模块的 Init 里配置 (见文件头
     * 的引脚策略说明), 这里只需要配按键 (GPIOB 端口中断)。 */
    GPIO_BTN_Init();
    DBG_BREAD(0, 4);          /* GPIO 初始化完成 */

    /* --- 电池 / 温度 / 充电 (V4.1.0 起提前到这里) ---
     * ⚠ 早启动分支 PWR_EarlyWake() 要用 ADC 读电压、要读 CHRG/DONE 引脚,
     *   所以 ADC 必须先于它初始化。这几个都是"只碰 GPIO/ADC"的轻量操作,
     *   提到这里不会点亮屏幕、不会广播、不会碰外置 Flash。
     * ⚠ BAT_ADC_Init() 同时把 PB16(CHRG)/PB8(DONE) 配成上拉输入; 充电跳变
     *   由主循环的 100ms 轮询检测 (PB16 无端口中断能力, 见文件头说明)。
     *   LCD_ShowBootInfo() 也要显示 TEMP=/BAT= 两行, 因此顺序上仍在其之前。 */
    BAT_ADC_Init();
    CHG_Poll();
    DBG_BREAD(0, 5);          /* 电池/充电初始化完成 */

    /* --- 控制项快照 (亮度 / 背光 / 方向) 读进 RAM ---
     * ⚠ 必须在 PWR_EarlyWake() **之前**、更要在任何 LCD_Panel_Init() 之前:
     *   · 早启动分支的充电/低电信息页也会点屏, 它应当按用户存的档位与方向显示
     *     (否则每次插拔充电器都先在默认档亮一下, 而且下电态的"再点屏"会按
     *     默认值把面板重配一遍);
     *   · 快照只读 Data-Flash, 不碰外置 Flash、不碰屏幕、不驻留资源, 放在这里
     *     不影响早启动分支"每轮只花几毫秒"的前提。
     * 落盘侧的说明见 config.h 的 CTRL_SNAP_* 与 display.c 的落盘函数。 */
    LCD_ControlSnapshotLoad();
    (void)SIGBOOST_Init();          /* V4.46.4: BLE 初始化前读回信号增强设置 */
    DBG_BREAD(0, 6);          /* 控制项快照读完 */

    /* --- 早启动分支: 下电态的按键 / 充电交互全在这里 ---
     * 必须在任何"重"外设 (W25/LCD/BLE/动画) 之前:
     *   · 本次是"误触唤醒"或"RTC 轮询无变化" → 这里直接再次静默下电, 全程
     *     不点屏、不广播、不读外置 Flash (每轮只花几毫秒);
     *   · 有充电跳变 → 只按需点一下 LCD 显示信息页, 显示完关显示+关背光再下电;
     *   · 长按 ≥3s 且电量够 → 清魔数, 函数返回, 继续下面的正常启动。 */
    PWR_EarlyWake();
    DBG_BREAD(0, 7);          /* 早启动分支返回 */

    /* 上电时让充电快照跟上实况: 已插着充电器不应被当成"刚插上"再弹一次 */
    PWR_SyncChargeSnapshot();

    /* --- DataFlash 读写自检 (R1-057) ---
     * 必须在 PWR_EarlyWake() 之后: 下电态的 RTC 轮询/误触唤醒会直接再次下电,
     *   那条路径不该为了自检白耗一次 DataFlash 擦写。
     * 自检页固定用相对地址 0x2000 (专用页; V4.12.0 从 0x4000 挪来, 0x4000 让给
     *   KEY1; 与 KEY1 0x4000 / OTA 元数据 0x5000 / boot 状态 0x6000 / SN 0x7000
     *   均不同页); 写入 16B (魔数+seq+~seq+CRC32) 后回读逐字节
     *   校验, 结果由 LCD_ShowBootInfo(df_selftest_ok) 显示为 DF OK/DF FAIL。
     * 失败只把 g_errors.flash_verify_errors 加一 (0x2A 可见), 不阻断启动 ——
     *   DataFlash 真坏时仍要让 APP 连上来读到故障, 而不是黑屏。
     * ⚠ 这一项是上板第一次确认"EEPROM_* 真的落在 0x70000"的唯一直接证据:
     *   旧 SDK 副本写死 0xF0000 时, 所有 DataFlash 读写都会静默写到不存在的地址。 */
    df_selftest_ok = DF_SelfTest();
    WDT_FEED();

    /* --- 调试输出 ---
     * 本版硬件没有 UART (PB14 的芯片功能是 SWD 调试脚、不是串口, 且本板未引出), 因此不初始化
     * 任何串口, 也不输出日志 —— 本工程根本没有日志层 (见 debug.h / config.h)。
     * 启动状态由 LCD 自检页呈现, 故障计数经 CMD=0x2A 上报 APP。 */

    /* --- QSPI 外置 Flash (W25Q64 8MB / W25Q256 32MB) ---
     * R3-F (R3-A #9): 初始化失败**严格非致命**。W25_Init() 内部的 BUSY/标志
     *   等待都有毫秒级超时, 返回错误时这里只计数 (0x2A 可见) 并跳过容量检测,
     *   继续点屏/初始化 BLE/IWDG —— 用户至少能连上 APP 看到 "FLASH INIT FAIL"
     *   和 0x2A, 而不是冷启动黑屏、热启动看门狗复位循环。
     *   运行期文件传输/播放会因读不到 Flash 而失败, 走各自的 NACK/计数路径。 */
    {
    #if DEBUG_BENCH_MODE
    /* [BRING-UP] W25Q DFM 诊断已关闭: 每次开机擦写 W25 会破坏数据。
     * 需要重新标定时把 W25_DFM_Diag(); 打开即可 (结果存 g_w25d_*)。 */
    /* W25_DFM_Diag(); */
    WDT_FEED();
#endif

    W25_Status_t w25_st = W25_Init();

        if (w25_st != W25_OK) {
            g_errors.flash_write_errors++;   /* 外部 Flash I/O 初始化超时 */
        } else {
            W25_DetectSize();      /* 32MB 器件会在这里进 4 字节地址模式 (B7h) */
#if W25_WR_BENCH
            W25_WrFeasBench();      /* 台架: DFM 写命令长度可行性探针 */
#endif
#if DFM_QUAD_PROBE
            /* 台架标定: 单比特 DFM 参考读 + DFM+Quad(0x6B) 原始读, 结果供 dump */
            W25_DFM_QuadProbe(FLASH_USER_START, 64u);
#endif
#if DFM_QUAD_BENCH
            /* 台架基准: 同一段 Flash 的 4KB / 64B 读计时 (ticks @15MHz) */
            {
                static uint8_t s_bq_buf[4096] __attribute__((aligned(4)));
                uint32_t t0 = SYS_GetSysTickCnt();
                W25_Read(FLASH_USER_START, s_bq_buf, 4096u);
                g_bq[0] = SYS_GetSysTickCnt() - t0;      /* 4KB 有用字节耗时 */
                g_bq[1] = 4096u;
                g_bq[2] = (uint32_t)s_bq_buf[0] | ((uint32_t)s_bq_buf[1] << 8) |
                          ((uint32_t)s_bq_buf[2] << 16) | ((uint32_t)s_bq_buf[3] << 24);
                t0 = SYS_GetSysTickCnt();
                W25_Read(FLASH_USER_START, s_bq_buf, 64u);
                g_bq[3] = SYS_GetSysTickCnt() - t0;      /* 64B 读耗时 */
                g_bq[4] = (uint32_t)DFM_QUAD_READ;
            }
#endif
        }
    }

#if DEBUG_BENCH_MODE
    /* [BRING-UP] W25 DFM 驱动 API 自测 (已完成, 关闭) */
    /* W25_ApiTest(); */
    WDT_FEED();
#endif


    /* --- 一次性 SN 烧录 (可选, 产线兜底路径) ---
     * 用 `python tools/sn_tool.py make-hdr <SN>` 生成 sn_provision.h 放到 User/ 下,
     * 重新编译烧录; 固件只在"当前 SN 与目标值不一致"时写一次, 写完删掉该头文件
     * 再出正式固件。目的是兜底: 若 WCH-LinkUtility 不能直接编程 DataFlash 区,
     * 就走这条路 (另一条路是 sn_tool.py make-hex 直接烧片上绝对地址 0x77000,
     * 即 DataFlash 相对地址 0x7000)。
     * ⚠ SN 必须是 8 位 "型号位(1)+流水号(6)+Luhn(1)" 且 1..99999999, 型号位 0/1;
     *   sn_tool.py 已在生成时强制校验, SN_Write() 写入前还会再判一次
     *   (Luhn/型号位/范围, 不合法就不写)。8MB 首台 <SN>, 32MB 首台 <SN>。 */
#ifdef __has_include
#  if __has_include("sn_provision.h")
#    include "sn_provision.h"
#  endif
#endif
#ifdef SN_PROVISION_VALUE
    if (SN_Read() != (uint32_t)SN_PROVISION_VALUE) {
        if (SN_Write((uint32_t)SN_PROVISION_VALUE) != 0) {
            g_errors.flash_write_errors++;
        }
    }
#endif

    /* --- 一次性 KEY1 密钥烧录 (可选, 产线兜底路径; V4.12.0) ---
     * 用 `python tools/sn_tool.py make-key-hdr --key-file <文件> -o User/key_provision.h`
     * 生成头文件 (密钥来自文件或环境变量, **不经过命令行**, 避免进 shell history),
     * 重新编译烧录。固件只在 KEY_Valid()==0 时写一次, 且强制置写保护位
     * flags.bit0 —— 正常产线每台只写一次; 改密钥必须先整页擦除 (产线工装)。
     *
     * ⚠ 安全: 头文件按台生成、**.gitignore 已忽略 key_provision.h**; 本固件
     *   不打印/不落盘/不回传密钥, 0x36 只回 key_record_ok。
     * ⚠ 若未放该头文件 (正式发布固件), 这段整体不编译, 设备的 key_record_ok=0,
     *   产线会把它判为漏烧 —— 这是刻意的, 避免"发布固件里藏密钥"。 */
#ifdef __has_include
#  if __has_include("key_provision.h")
#    include "key_provision.h"
#  endif
#endif
#ifdef KEY_PROVISION_KEY_HEX
#ifdef KEY_PROVISION_FORCE_ERASE
    /* Factory re-provisioning only: erase the whole KEY1 page first.
     * KEY_Write() refuses to overwrite a write-protected valid record,
     * so a per-unit build that must REPLACE an existing key enables this
     * macro in its generated key_provision.h (never in release builds). */
    (void)EEPROM_ERASE(KEY1_DATA_ADDR, EEPROM_BLOCK_SIZE);
#endif
    if (!KEY_Valid()) {
        /* SDK 的 EEPROM_WRITE 要求 Buffer 在 RAM (且 4B 对齐): 头文件里的
         * 字节串会落到 .rodata, 必须拷到栈上再写, 不能直接传常量地址。 */
        static const uint8_t key_src[KEY1_KEY_LEN] = KEY_PROVISION_KEY_HEX;
        uint8_t key_prov[KEY1_KEY_LEN] __attribute__((aligned(4)));
        uint8_t kflags = (uint8_t)(KEY_PROVISION_FLAGS | KEY1_FLAG_WRITE_PROTECT);

        memcpy(key_prov, key_src, sizeof(key_prov));
        if (KEY_Write((uint8_t)KEY_PROVISION_VER, (uint8_t)KEY_PROVISION_ALG,
                      kflags, key_prov) != 0) {
            g_errors.flash_write_errors++;
        }
        memset(key_prov, 0, sizeof(key_prov));   /* 用完清栈上明文 */
    }
#endif

    /* 序列号与 JEDEC 容量交叉校验: SN 型号位 (8 位补零后的第 1 位;
     * 0=8MB, 1=32MB) 应与实际 Flash 一致。结论通过 LCD 自检页 (SN / FLASH 两行)
     * 目视比对; 不一致时计入错误计数, 心跳经 CMD=0x2A 上报 APP, 便于产线批量
     * 筛查。⚠ SN_Read() 已做完整有效性判定 (magic/CRC16/Luhn/型号位 0/1),
     * 这里只比型号位与实测容量。 */
    {
        uint32_t sn      = SN_Read();
        uint8_t  sn_flag = SN_GetFlashFlag();

        if (sn != 0 && sn_flag != g_flash_cap_code) {
            g_errors.file_size_rejects++;   /* SN 与实测容量不符 */
        }
    }

    /* --- OTA 启动自检 (B8-OTA) ---
     * ⚠ 这里**不再安装固件** —— 安装已由常驻 bootloader 在 0x0000 完成。
     * 本函数只做两件事: ① 读取 bootloader 留下的状态并折算进 g_errors
     * (0x2A 可对账), 读完擦除; ② 用 app descriptor 自采纳/修正 COMMITTED
     * 元数据 (产线首烧、旧元数据、COMMITTED 写失败等窗口)。
     * 必须放在 ErrorCounters_Init 之后、LCD 自检页之前 (ERR 行要能看到折算值)。 */
    OTA_AppBootCheck();
    WDT_FEED();

    /* --- 显示 ---
     * 屏幕是本版唯一的输出设备: LCD_Panel_Init() 之后立刻画一页自检信息
     * (版本 / 主频 / 外置 Flash JEDEC / DataFlash 自检 / 错误计数 / SN / 温度 / 电池),
     * 停留 1.5 秒。
     * 这一页是产线与现场排故的主要依据 —— 尤其是 JEDEC 一行,
     * 它直接告诉你 QSPI 的 IO 接线是否正确 (0xEF4017 = W25Q64 正常)。 */
    /* 控制项快照 (亮度 / 背光 / 方向) 已在 main 开头读进 RAM (见那里的说明):
     * 方向与亮度由 Panel_Init 内部一次性下发 (不会先亮成默认档再跳一下)。 */
    WDT_FEED();
    LCD_Panel_Init();
    WDT_FEED();

    /* --- 应用层 ---
     * ⚠ ANIM_Init() 必须在 LCD 之后: 它启动 TMR1 的 1ms 节拍, 而 PWR_CheckPower
     *   与信息页流程都会先问 ANIM_IsReady() 再碰动画模块。 */
    PROTOCOL_Init();
    ANIM_Init();

    /* 背光: 快照里"用户把背光关了"就保持关 (设备以自己为准); 否则按存的档位亮。
     * ⚠ 这里不用 LCD_Backlight_On(): 它会无条件把 lcd_bl_on 置 1, 等于每次上电
     *   都把用户的"关背光"抹掉 —— 那正是 R1-016 要修的"重启后档位不一致"。 */
    if (LCD_Backlight_GetOn()) {
        LCD_Backlight_On();
    } else {
        /* R3-F (R3-A #17): 用户存的是"背光关" ⇒ 必须显式灭掉。
         * LCD_Backlight_PWM_Init() 现在也按 lcd_bl_on 决定初始脉宽, 这里是第二道
         * 保险 (防止以后有人在 Init 与这段之间补 On())。 */
        LCD_Backlight_Off();
    }
    LCD_ShowBootInfo(df_selftest_ok);

    WDT_FEED();
    /*------------------------------------------------------------------------
     * R3-D R13: 自检页停留 **1.5s** (与 README / 上面注释的口径一致)
     *
     * ⚠ 不能写成 Delay_Ms(1500): debug.c:77 的单次上限是 1000ms, 会被**静默**
     *   截成 1s —— 旧代码正是如此 (注释写 1.5s, 实测只有 1s)。这里显式拆成
     *   1000 + 500 两次, 让"1.5s"这个口径真实成立。
     *
     * 这一段的真实行为 (OTA 重启后的重连窗口):
     *   · 本函数返回后才加载用户区动画、初始化 BLE 栈 (BLE_GATT_Init) 并开始广播;
     *   · 因此"复位 → 可连接"的最短时间 = bootloader 安装时间 + 本页 1.5s +
     *     BLE 初始化 (百 ms 级)。APP 侧的重连是 3 次 × (2s 间隔、单次 10s 超时)
     *     ≈ 30s 窗口 (BLEClient.kt:58,647-667、BLEConstants.kt:119-120),
     *     余量远大于这 0.5s 的变化; 本处刻意不缩短自检页 (产线要看清 8 行信息)。
     *   · 看门狗 ≈32.8s (config.h 的 IWDG_RELOAD), 两次 Delay 共 1.5s, 安全。
     *----------------------------------------------------------------------*/
    Delay_Ms(1000);
    Delay_Ms(500);
#if DEBUG_BENCH_MODE && BENCH_FLASH_PROBE
    /* [V4.8.28] flash write cost probe: uses the last unused 64 KB block of the
     * user area (the largest .cu is ~4 MB of the 7 MB area). */
    {
        uint32_t base  = g_flash_user_end & ~0xFFFFu;
        static uint8_t probe[238];
        uint32_t t0, t1, t2, t3, t4, t5;
        uint16_t i, j;

        for (j = 0u; j < 238u; j++) {
            probe[j] = (uint8_t)((j * 7u) + 11u);
        }
        g_fb_ok = 0u;
        t0 = SYS_GetSysTickCnt();
        (void)W25_BlockErase64K(base);
        t1 = SYS_GetSysTickCnt();
        (void)W25_BlockErase64K(base);        /* second erase: clean state */

        t2 = SYS_GetSysTickCnt();
        for (i = 0u; i < 16u; i++) {
            (void)W25_WriteStream(base + ((uint32_t)i * 238u), probe, 238u, 5u);
        }
        t3 = SYS_GetSysTickCnt();
        t4 = SYS_GetSysTickCnt();
        (void)W25_Verify(base, probe, 238u);
        t5 = SYS_GetSysTickCnt();

        g_fb_erase64_us = (t1 - t0) / 15u;
        g_fb_write16_us = (t3 - t2) / 15u;
        g_fb_erase2_us  = (t3 - t2) / 15u;    /* placeholder, overwritten below */
        g_fb_verify_us  = (t5 - t4) / 15u;
        g_fb_write1_us  = g_fb_write16_us / 16u;
        g_fb_ok         = 0x464C5348u;

        /* [V4.31.0] DFM 地址映射探针: 逻辑地址 0 写 marker, 再擦逻辑 0x1000 扇区,
         * 若逻辑 0 被擦掉 => 物理地址 = AR/2 (映射 1); 否则 = 恒等 (映射 0)。 */
        {
            static uint8_t mk[16];
            uint8_t rb[16];
            uint32_t k;
            for (k = 0u; k < 16u; k++) { mk[k] = (uint8_t)(0xA0u + k); }
            (void)W25_SectorErase(0x0000u);
            (void)W25_WriteStream(0x0000u, mk, 16u, 3u);
            (void)W25_SectorErase(0x1000u);
            W25_Read(0x0000u, rb, 16u);
            g_map_probe = ((rb[0] == 0xA0u) && (rb[15] == 0xAFu))
                          ? 0x4D415030u   /* "MAP0": 地址恒等 */
                          : 0x4D415031u;  /* "MAP1": 物理=AR/2 */
        }
    }
#endif

#if DEBUG_BENCH_MODE && BENCH_FLASH_PROBE
    /* [V4.8.35] flash-content CRC32 probes (bench only) */
    {
        static uint8_t fc_buf[512];
        static const uint32_t sec_start[4] = { 0u, 0x100000u, 0x200000u, 0x300000u };
        uint32_t s, off, n, crc;

        g_fc_len = 3738794u;
        for (s = 0u; s < 4u; s++) {
            uint32_t end = sec_start[s] + 0x100000u;
            if (end > g_fc_len) { end = g_fc_len; }
            crc = CRC32_Init();
            for (off = sec_start[s]; off < end; off += n) {
                n = end - off;
                if (n > sizeof(fc_buf)) { n = sizeof(fc_buf); }
                W25_Read((uint32_t)FLASH_USER_START + off, fc_buf, n);
                crc = CRC32_Update(crc, fc_buf, n);
                WDT_FEED();
            }
            g_fc[s] = CRC32_Final(crc);
        }
        crc = CRC32_Init();
        for (off = 0u; off < g_fc_len; off += n) {
            n = g_fc_len - off;
            if (n > sizeof(fc_buf)) { n = sizeof(fc_buf); }
            W25_Read((uint32_t)FLASH_USER_START + off, fc_buf, n);
            crc = CRC32_Update(crc, fc_buf, n);
            WDT_FEED();
        }
        g_fc_full = CRC32_Final(crc);
        g_fc_ok = 0x46433243u;   /* "FC2C" */
    }
#endif

#if DEBUG_BENCH_MODE
    /* [V4.8.35] MD5 known-answer test: abc -> 900150983cd24fb0d6963f7d28e17f72,
     * empty -> d41d8cd98f00b204e9800998ecf8427e */
    {
        static const uint8_t abc[3] = { (uint8_t)'a', (uint8_t)'b', (uint8_t)'c' };
        MD5_CTX mc;
        uint8_t dg[16];
        uint8_t k;

        MD5_Init(&mc);
        MD5_Update(&mc, abc, 3u);
        MD5_Final(dg, &mc);
        for (k = 0u; k < 16u; k++) { g_md5_abc[k] = dg[k]; }

        MD5_Init(&mc);
        MD5_Final(dg, &mc);
        for (k = 0u; k < 16u; k++) { g_md5_empty[k] = dg[k]; }

        g_md5_st_ok = 0x4D443553u;
    }
#endif

/* 上电自动播放用户区首地址处的 .cu
     * ⚠ 头部是大端序: 必须逐字节拼, 不能把 4 字节直接读进 uint32 再比较
     *   (小端芯片上会得到 0x035F5543, 永远匹配不上, 自动播放不会生效)
     *
     * ⚠ **自动播放不得覆盖用户持久化的背光开关** (产品口径, 与 B6 的控制项快照配套):
     *   · 顺序已经是对的 —— LCD_ControlSnapshotLoad() 在 main() 开头就把用户档位读进 RAM,
     *     上面那段 if (LCD_Backlight_GetOn()) 已经按用户开关决定过背光, 本段在它之后;
     *   · 本段只做 ANIM_LoadFile() + ANIM_Play(): **播放路径一个字都不碰背光**
     *     (animation.c 全文没有 LCD_Backlight_* 调用), 因此"有文件时上电自动播放"
     *     不会把用户关掉的背光点亮 —— 用户把背光关成 0 时, 设备照旧在新文件上播放,
     *     只是屏幕不可见 (这是"设备以自己为准"的必然结果, 不是缺陷);
     *   · 反向约束: 本段**禁止**为了"让用户看见"而补一次 LCD_Backlight_On() ——
     *     它会无条件把 lcd_bl_on 置 1 并在 2s 后落盘, 等于抹掉用户设定 (R1-047 的同类问题)。
     *   同一口径适用于另两处自主行为: 传输收尾自动播放 (ble_protocol.c 的 FIN 分支)
     *   与过温恢复续播 (Main_Circulation 的降温支, 那里用 LCD_Backlight_GetOn() 兜住)。*/
    {
        uint8_t  magic_raw[4];
        uint32_t cu_magic;

        W25_Read(FLASH_USER_START, magic_raw, 4);
        cu_magic = ((uint32_t)magic_raw[0] << 24) | ((uint32_t)magic_raw[1] << 16) |
                   ((uint32_t)magic_raw[2] << 8)  | (uint32_t)magic_raw[3];
        g_cu_magic = cu_magic;
        g_cu_ok    = 0x12345678u;
        W25_Read(FLASH_USER_START, (uint8_t *)g_cu_dbg, 32u);
        {
            uint32_t b0 = FLASH_USER_START + 16u;
            uint8_t  r1[12];
            uint8_t  r2[12];
            uint32_t dl1;
            W25_Read(b0, r1, 12u);
            dl1 = ((uint32_t)r1[6] << 24) | ((uint32_t)r1[7] << 16) |
                  ((uint32_t)r1[8] << 8) | (uint32_t)r1[9];
            W25_Read(b0 + 10u + dl1, r2, 12u);
            memcpy((void *)g_cu_dbg2, r1, 12u);
            memcpy((void *)((uint8_t *)g_cu_dbg2 + 12), r2, 12u);
        }

        if (cu_magic == CU_MAGIC) {
            g_cu_rc = (uint32_t)ANIM_LoadFile(FLASH_USER_START);
            if (g_cu_rc == 0u) {
                ANIM_Play();
                g_cu_ok = 0xCAFEBABEu;
            }
        }
        if (g_cu_ok != 0xCAFEBABEu) {
            /* [V4.8.31] no valid .cu: show NO FILES instead of a black screen */
            LCD_Backlight_On();
            LCD_ShowNoFiles();
        }
    }

    /* --- BLE 协议栈 (CH58x_BLEInit 内部按 CONFIG.h 宏自行组装 bleConfig_t) --- */
    WDT_FEED();
    DBG_BREAD(0, 10);         /* 即将 BLE_GATT_Init */
#if DEBUG_BENCH_MODE
    if (BENCH_BLE_ENABLE != 0u) {
        BLE_GATT_Init();
        /* CH58x_BLEInit() reprograms SysTick (STCLK=1 -> HCLK based),
         * restore the project HCLK/8 free-running time base */
        Delay_Init();
        /* BLE init touches the high frequency clock power register:
         * keep HSE/PLL running while the core is halted */
        sys_safe_access_enable();
        R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_KEEP;
        sys_safe_access_disable();
        g_ble_enabled   = 1u;
        g_clk_after_ble = (uint32_t)R16_CLK_SYS_CFG;
        g_clk_now       = g_clk_after_ble;
    } else {
        g_skip_ble = 1u;   /* bench: radio disabled by config */
    }
#else
    BLE_GATT_Init();
    /* same SysTick + HSE keep fix as the bench path */
    Delay_Init();
    sys_safe_access_enable();
    R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_KEEP;
    sys_safe_access_disable();
    g_ble_enabled   = 1u;
    g_clk_after_ble = (uint32_t)R16_CLK_SYS_CFG;
    g_clk_now       = g_clk_after_ble;
#endif
    DBG_BREAD(0, 11);         /* BLE 初始化完成 */
    WDT_FEED();

    /* --- 独立看门狗: 32kHz / 256 分频 / 重载 4095 → 约 32.8 秒 (见 config.h) ---
     * 根因修复: SDK 的 IWDG_Enable() 已改为
     *   "喂狗 -> 解保护 -> 配 PR/RLR -> 启动 -> 喂狗" 的正确顺序;
     * 即使配置因写保护未生效, 前面的 WDT_Rescue() 也已把超时拉长。 */
    WDT_FEED();
#if !DEBUG_BENCH_MODE
    (void)IWDG_Enable(IWDG_PRESCALER, IWDG_RELOAD);
#endif

    
    g_clk_premain = (uint32_t)R16_CLK_SYS_CFG;
    g_clk_now     = g_clk_premain;
    Main_Circulation();
}

/*===========================================================================
 * 硬件异常处理
 *
 * 本工程没有串口、也没有保留任何 fault 上下文缓冲, 所以这里只做两件事:
 *   · g_errors.hard_faults++  (注意: 紧接着就软复位, RAM 被清, 因此这个计数
 *     **不能作为事后依据** —— 它只在"复位前那一瞬间"有意义);
 *   · SYS_ResetExecute() 软复位, 让设备自行恢复。
 * 读 mcause/mepc/mtval 只是把异常现场留在局部变量里: 用 WCH-Link 在本函数下
 * 断点时, 可以直接从这几个变量 / 寄存器读出出错原因与出错地址。
 * (因此本函数刻意保持 noinline 且放在 .highcode, 确保断点一定能命中。)
 *===========================================================================*/
__attribute__((section(".highcode")))
__attribute__((noinline))
void HardFault_Handler(void)
{
    uint32_t mcause, mepc, mtval;

    __asm__ volatile("csrr %0, mcause" : "=r"(mcause));
    __asm__ volatile("csrr %0, mepc"   : "=r"(mepc));
    __asm__ volatile("csrr %0, mtval"  : "=r"(mtval));

    /* [V4.8.32] keep the fault scene for the debugger */
    g_hf_mcause = mcause;
    g_hf_mepc   = mepc;
    g_hf_mtval  = mtval;
    g_hf_count++;

#if DEBUG_BENCH_MODE
    /* bench bring-up: freeze so the WCH-Link can read g_hf_* instead of
     * rebooting and clearing the evidence. */
    while (1) { }
#else
    g_errors.hard_faults++;
    Delay_Ms(50);
    SYS_ResetExecute();
    while (1) { }
#endif
}
