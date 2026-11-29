#include "debug.h"

/*===========================================================================
 * 全局变量
 *===========================================================================*/
ErrorCounters_t g_errors;

/* R3-D R8: 最近一次断链原因 (HCI reason), 0 = 尚未断开过。
 * 写在 GAP 回调 (TMOS) 里, 读点只有 WCH-Link 调试器 —— 0x2A 无空闲字节,
 * 详见 debug.h 的字段说明与 _audit/R1_SUMMARY.md §8.10。 */
volatile uint8_t g_ble_last_term_reason = 0;

/*===========================================================================
 * 错误计数器
 *===========================================================================*/
void ErrorCounters_Init(void)
{
    memset(&g_errors, 0, sizeof(g_errors));
    g_ble_last_term_reason = 0;
}

/*===========================================================================
 * 延时
 *
 * CH58x 的 SysTick (STK) 是 **32 位自由计数器** (core_riscv.h: SysTick_Type 的
 * CNT/CNTL 是同一个 uint32_t 寄存器), 因此不能用 64 位绝对值比较 ——
 * 在 32 位无符号算术下用"目标值回绕比较"实现无符号超时等待。
 *
 * ⚠⚠ 计数方向必须与 Delay_Ticks() 的等待逻辑一致 (手册 §3.4.4 STK_CTRL):
 *   bit4 MODE  = 0 → **向上计数**  ← 必须为 0, Delay_Ticks() 就是为向上计数写的
 *   bit3 STRE  = 1 → 计到 CMP(0xFFFFFFFF) 后自动从 0 重装
 *   bit2 STCLK = 0 → 时基 = **HCLK/8** (120MHz → 15MHz)
 *   bit1 STIE  = 0 → 不产生中断
 *   bit0 STE   = 1 → 启动
 *
 * 早期实现写的是 `CTLR = (1u<<4) | (1u<<0)` 并把 bit4 当成 STRE(自动重装),
 * 实际 bit4 是 **MODE** ⇒ 计数器被配成**向下计数**。向下计数时 Delay_Ticks()
 * 要等计数器减到 0 再回绕到 target, 即每次调用要等 2^32 个计数
 * (15MHz 时基 ≈ **286 秒**) —— 表现为"开机就卡死在第一个 Delay_Ms()"。
 * 现已改为 MODE=0(向上) + STRE=1 + STCLK=0, 与下面的 p_us/p_ms 完全自洽:
 *   时基 15MHz ⇒ 15 计数/微秒、15000 计数/毫秒, 回绕周期 ≈ 286 秒。
 * Delay_Ms 单次上限设为 1000ms 以保证留有裕量。
 *
 * ⚠ 全工程凡是用 SYS_GetSysTickCnt() 做时间比较的地方, 都必须用 config.h 的
 *   SYS_TICK_PER_MS / SYS_TICKS() 宏换算 (1ms = 15000 计数, 不是 1000)。
 *===========================================================================*/
static uint32_t p_us = 0;      /* 每微秒计数 */
static uint32_t p_ms = 0;      /* 每毫秒计数 */

void Delay_Init(void)
{
    uint32_t fsys = GetSysClock();       /* 运行时读取系统时钟 (Hz) */

    p_us = fsys / 8000000u;              /* 120MHz → 15   (HCLK/8 时基) */
    p_ms = p_us * 1000u;                 /* 120MHz → 15000 */

    SysTick->CTLR = 0;
    SysTick->SR   = 0;
    SysTick->CNT  = 0;
    SysTick->CMP  = 0xFFFFFFFFu;
    /* MODE=0(向上) | STRE=1(到 CMP 自动重装) | STCLK=0(HCLK/8) | STIE=0 | STE=1 */
    SysTick->CTLR = (1u << 3) | (1u << 0);
}

/*===========================================================================
 * 独立看门狗早期救援 (根因修复; 原理见 debug.h)
 *
 * 顺序必须是: 喂狗 -> 解保护(0x5555) -> 改预分频/重装 -> 启动(0xCCCC) -> 喂狗。
 * 旧 SDK 的 IWDG_Enable() 先启动再配置, 配置受 WR_PROTECT 影响可能不生效,
 * 会把看门狗留在 0.51s 默认短超时(且跨复位保留) —— 启动链跑不完 => 黑屏。
 * 本函数幂等: 看门狗没启动时按 /256、4095 配置后启动; 已经被旧固件
 * 启动成短超时的芯片, 它会把超时重新拉长, 并重装计数。
 *===========================================================================*/
void WDT_Rescue(void)
{
    /* 1) 先喂狗(0xAAAA), 保证接下来几条指令期间不会超时 */
    R32_IWDG_KR  = 0xAAAAu;
    /* 2) 解除写保护(0x5555), 之后才能改 PR/RLR */
    R32_IWDG_KR  = 0x5555u;
    /* 3) 预分频 /256, 重装值 4095 => 超时 = 4095/(32kHz/256) 约 32.8s */
    R32_IWDG_CFG = (R32_IWDG_CFG & ~0x7000u) | (((uint32_t)IWDG_PR_256) << 12);
    R32_IWDG_CFG = (R32_IWDG_CFG & ~0x0FFFu) | ((uint32_t)IWDG_RELOAD & 0x0FFFu);
    /* 4) 启动(0xCCCC; 已在跑时无副作用), 5) 重装 */
    R32_IWDG_KR  = 0xCCCCu;
    R32_IWDG_KR  = 0xAAAAu;
}

static void Delay_Ticks(uint32_t ticks)
{
    uint32_t start     = SysTick->CNT;
    uint32_t target    = start + ticks;
    uint32_t next_feed = start + p_ms * 10u;    /* 每 10ms 喂一次看门狗 */

    while ((int32_t)(SysTick->CNT - target) < 0) {
        /* 根因修复: 长延时期间也要喂狗。芯片可能带着上一个固件留下的
         * IWDG 短超时(0.51s)启动, 若启动链里任意一段 >0.51s 不喂狗,
         * 就会在点屏前被看门狗复位(表现为背光亮一下/屏无显示)。
         * 这里 10ms 一次, 远小于任何超时配置。 */
        if ((int32_t)(SysTick->CNT - next_feed) >= 0) {
            WDT_FEED();
            next_feed += p_ms * 10u;
        }
    }
}

void Delay_Us(uint32_t n)
{
    if (n > 1000000u) n = 1000000u;      /* < 1s, 远小于 2.86s 溢出周期 */
    Delay_Ticks(n * p_us);
}

void Delay_Ms(uint32_t n)
{
    if (n > 1000u) n = 1000u;            /* 单次上限 1000ms */
    Delay_Ticks(n * p_ms);
}

/*===========================================================================
 * 关于 printf 底层 _write —— 本文件不提供, 也不需要
 *
 * StdPeriphDriver/CH58x_sys.c 在 `#ifdef DEBUG` 下已经定义了一个强符号 _write,
 * 而 .cproject 里定义了 DEBUG=0 (为了让 SDK 的 PRINT() 不是空宏), 所以那个版本
 * 会被编译进去。若这里再定义一个 _write, 链接期会报 "multiple definition"。
 *
 * 本工程不用 PRINT()/_write 输出任何东西 (没有串口), 但 .cproject **必须保留
 * DEBUG=0**: CH587SFR.h 用 `#ifdef DEBUG` 包住 PRINT() 宏定义, CH58x_sys.c 也靠
 * 它提供 _write —— 两者是同一个宏开关, 去掉会改变 SDK 的编译结果。
 * 详见 config.h 的"SDK 的 DEBUG 宏"一节。
 *===========================================================================*/
