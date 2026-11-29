#include "config.h"
#include "debug.h"
#include "flash_w25q64.h"
#include "display.h"
#include "ota_meta.h"
#include "boot.h"
#include "boot_version.h"

/* bootloader 现场执行轨迹 (调试器可直接从 RAM 读, 用于定位"启动到哪一步/为什么
 * 不跳 app"): 0x10 入口 / 0x20 时钟 / 0x3x 元数据+app_ok / 0x4x COMMITTED 分支 /
 * 0x5x 无元数据分支 / 0x6x W25 / 0x7x 安装恢复入口 / 0x8x 回退 / 0x90 无固件页。 */
volatile uint32_t g_boot_trace;

/*===========================================================================
 * 常驻 bootloader 入口 (0x0000~0x3FFF)
 *
 * 上电顺序:
 *   1. 时钟/延时 (与 app 相同: HSE 32MHz → PLL 120MHz);
 *   2. 关中断 (整个 bootloader 不使用任何中断);
 *   3. 读 Data-Flash 元数据 + 内部 app descriptor, 走最短路径:
 *        · PENDING 且内部已是目标镜像 → 补 COMMITTED, 直接跳应用 (不碰 W25);
 *        · COMMITTED 且 descriptor CRC 通过 → 直接跳应用;
 *        · 无元数据且 descriptor CRC 通过 → 直接跳应用 (产线首烧);
 *   4. 需要安装/恢复时才初始化 QSPI, 进入 OTA_BootInstall / Recover;
 *   5. 都失败 → BootNoFirmware() 点屏停留。
 *
 * ⚠ 正常启动路径**不初始化 QSPI/屏幕**, 因此 bootloader 只增加 ~15ms
 *   (主要是 descriptor CRC) —— 这是"只在 OTA 时才重"的设计。
 * ⚠ 跳转前必须关中断/停 SysTick/清 PFIC 使能: 应用 startup 会重设 mtvec,
 *   但在它完成之前若旧中断挂起并触发, 会跳到已被应用覆盖的 RAM 向量表。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * 跳转应用 (0x4000)
 *
 * 为什么可以裸跳: Startup/startup_CH587.S 的 `_start` 就是 0x4000 处的
 * `j handle_reset` (相对跳转, 不依赖绝对入口); handle_reset 会:
 *   · 设 gp/sp;
 *   · 把 .highcode_init (含 .vector) 从 flash 搬到 RAM 0x20000000;
 *   · 把 .highcode/.data 搬好、清 bss;
 *   · `la t0, _vector_base; ori t0,t0,3; csrw mtvec,t0` —— 向量基址来自
 *     **链接符号**的 RAM 地址, 不是硬编码 0 (证据: startup_CH587.S:236-240);
 *   · `la t0, main; csrw mepc; mret`。
 * 所以 bootloader 不需要替应用设向量基址, 只要保证跳过去时中断全关即可。
 *---------------------------------------------------------------------------*/
void BootJumpApp(void)
{
    DBG_BREAD(2, 1);          /* ������ app */
    /* 1. 关全局中断 (mstatus.MIE=0) + 清 PFIC 使能/挂起来源。
     *    软件复位不一定清 PFIC; 应用 startup 打开 MIE 后若旧 IRQ 还使能,
     *    会在 main 之前跑进应用的弱 ISR。这里先全部关掉。 */
    PFIC_DisableAllIRQ();
    PFIC->IRER[0] = 0xFFFFFFFFu;
    PFIC->IRER[1] = 0xFFFFFFFFu;

    /* 2. 停 SysTick (Delay_Init 只开了计数, STIE=0; 这里连计数也停)。 */
    SysTick->CTLR = 0;
    SysTick->SR   = 0;

    /* 3. 取指屏障: 刚写完内部 Flash 的应用区, 确保后续 jr 取到新指令。 */
        /* 3.5 关全局中断 + 清 PFIC 挂起: 避免 app 启动早期被残留中断打断 */
    __asm__ volatile("csrw mstatus, zero");
    PFIC->IPRR[0] = 0xFFFFFFFFu;
    PFIC->IPRR[1] = 0xFFFFFFFFu;

__asm__ volatile("fence.i");

    /* 4. 跳到 0x4000 的 `j handle_reset`。 */
    ((void (*)(void))(uintptr_t)APP_FLASH_BASE)();

    while (1) { }        /* 不会到这里 */
}

/*---------------------------------------------------------------------------
 * 无可用固件提示页 (R3-F 改写)
 *
 * 用户拍板: "两份外部镜像都坏 + 内部应用 CRC 不过 ⇒ 点亮屏幕显示明确的
 * '无可用固件'提示并停留 (**不许静默死循环**)"。
 *
 * 该状态是**终端状态**: bootloader 里没有 BLE 栈、没有 OTA 通道
 * (obj_boot/makefile 的 SRCS 不含 HAL/CH58xBLE/ble_protocol); 本板 PB14
 * (芯片 SWD 调试脚) 未引出、USB/UART 全 NC ⇒ 不能在线恢复, 唯一方式是
 * 烧录座重烧 obj_boot/CUSO4_CH586M_merged.hex。bootloader 区 (0x0000~0x3FFF)
 * 本身是完好的 —— 页面能显示就是证据。
 *
 * 因此文案明确写 "NO BLE / NO OTA" 和可操作指引, 不再使用会误导的
 * "OTA AGAIN" (R3-A #12/#24)。每 0.5s 喂一次独立看门狗 (软件复位前 app
 * 可能已开 IWDG, 它会跨复位继续计数)。
 *---------------------------------------------------------------------------*/
void BootNoFirmware(uint8_t reason)
{
    DBG_BREAD(2, 0x90);       /* �޹̼�ҳ */
    uint16_t y = 14u;

    if (!g_w25_init_ok)                 reason |= BOOT_NF_REASON_W25;
    if (g_sysclk_fallback)              reason |= BOOT_NF_REASON_CLK;

    LCD_Panel_Init();                      /* 含背光 PWM 初始化 + 清屏 */
    LCD_Clear(0x0000);

    LCD_ShowString(37, y, "NO FIRMWARE", 0xF800, 0x0000, 3);   /* 红 */
    y = (uint16_t)(y + 30u);
    LCD_ShowString(45, y, "NO BLE / NO OTA", 0xFFFF, 0x0000, 2);
    y = (uint16_t)(y + 20u);
    LCD_ShowString(30, y, "REPROGRAM ONLY", 0xFFE0, 0x0000, 2); /* 黄 */
    y = (uint16_t)(y + 20u);
    LCD_ShowString(20, y, "USE BURN FIXTURE", 0xFFE0, 0x0000, 2);
    y = (uint16_t)(y + 20u);
    LCD_ShowString(60, y, "MERGED HEX", 0xFFE0, 0x0000, 2);
    y = (uint16_t)(y + 20u);
    LCD_ShowString(55, y, "SWD PB14 NC", 0x8410, 0x0000, 2);
    y = (uint16_t)(y + 24u);

    /* 实际原因 (只有真的发生过才显示) —— 现场排故的直接依据 */
    if (reason & BOOT_NF_REASON_W25) {
        LCD_ShowString(30, y, "EXT FLASH FAIL", 0xF800, 0x0000, 2);
        y = (uint16_t)(y + 20u);
    }
    if (reason & BOOT_NF_REASON_CLK) {
        LCD_ShowString(25, y, "CLK FALLBACK 48M", 0xF800, 0x0000, 2);
        y = (uint16_t)(y + 20u);
    }

    LCD_ShowString(45, y, BOOT_VERSION_STR, 0x8410, 0x0000, 2);
    y = (uint16_t)(y + 20u);
    LCD_ShowString(20, y, BOOT_BUILD_ID,    0x8410, 0x0000, 2);

    while (1) {
        IWDG_FEED();
        Delay_Ms(500);
    }
}

/*---------------------------------------------------------------------------
 * R3-F: 安装电量门禁
 *
 * app 在写 PENDING 前有 50% 门禁; 但 PENDING 落盘后复位进入 bootloader,
 * 安装动作发生在任何电量下。低电 brownout 会留下"每次上电都重试备份/擦写"
 * 的循环 (R3-A #13 / B6)。这里在**任何破坏性步骤之前**用同一颗 ADC 复测:
 *   · ≥ PWR_OTA_MIN_MV(3750mV) → 正常安装;
 *   · 不足 → OTA_BootInstall/RecoverNoMeta 调 BootBatteryLow() 放弃本次安装。
 *
 * 为什么要复制一小段 ADC 代码而不链接 battery.c: bootloader 只有 16KB, 且
 *   battery.c 会带进 TEMP/CHG 等 app 侧依赖; 这里只保留与 BAT_ADC_Init/
 *   BAT_GetVoltage_mV 完全相同的通道 (PA5=AIN1)、分压比 (1:2)、PGA (0dB)、
 *   粗调 (ADC_DataCalib_Rough) 与 SDK 定点换算, 口径一致。
 *---------------------------------------------------------------------------*/
#define BOOT_BAT_ADC_N      8u

int BootBatteryOk(void)
{
    uint32_t sum = 0u;

#if DEBUG_BENCH_MODE
    return 1;   /* 调试台架：bootloader 不做电量门禁 */
#endif
    int32_t  v;
    signed short cal;
    uint16_t adc;
    uint8_t  i;

    GPIOA_ModeCfg(GPIO_Pin_5, GPIO_ModeIN_Floating);   /* PA5 = AIN1 */
    GPIOADigitalCfg(DISABLE, GPIO_Pin_5);

    ADC_RegDeinit();
    Touch_RegDeinit();
    ADC_ExtSingleChSampInit(SAMPLE_CLK_80_OR_104, ADC_PGA_0);
    cal = ADC_DataCalib_Rough();

    ADC_ChannelCfg(BAT_ADC_CH);
    (void)ADC_ExcutSingleConver();                    /* 丢弃首次 */
    for (i = 0; i < BOOT_BAT_ADC_N; i++) {

        sum += ADC_ExcutSingleConver();
    }
    adc = (uint16_t)(sum / BOOT_BAT_ADC_N);

    v = (int32_t)adc + cal;
    if (v < 0)    v = 0;
    if (v > 4095) v = 4095;

    v = (int32_t)ADC_VoltConverSignalPGA_0dB((uint16_t)v) * BAT_ADC_DIV_RATIO;
    return (v >= (int32_t)PWR_OTA_MIN_MV) ? 1 : 0;
}


/*---------------------------------------------------------------------------
 * [V4.8.40] OTA-BOOT install progress page (user requirement: the screen must
 * show live progress during the upgrade).
 *
 * The bootloader owns the screen from the app's reset until the new app draws
 * its boot page.  Backup of the current app (~200 KB to the W25) and the
 * erase/write/verify of the internal app area take tens of seconds, so paint:
 *
 *      UPDATING
 *       BACKUP / INSTALL
 *          xx %
 *      DO NOT POWER OFF
 *---------------------------------------------------------------------------*/
static uint8_t      s_ui_ready;
static uint8_t      s_ui_pct;
static const char  *s_ui_label;

/* centre x for a 5x8-font string scaled by `scale` on the 240 px panel */
static uint8_t boot_text_x(const char *s, uint8_t scale)
{
    uint16_t n = 0u;
    uint16_t w;

    while (s[n] != '\0') { n++; }
    w = (uint16_t)(n * 5u * (uint16_t)scale);
    if (w >= 240u) { return 0u; }
    return (uint8_t)((240u - w) / 2u);
}

void BootInstallProgress(const char *label, uint8_t pct)
{
    char num[5];
    int  n = 0;

    if (s_ui_ready == 0u) {
        s_ui_ready = 1u;
        LCD_Panel_Init();
        LCD_Backlight_On();
        LCD_Clear(0x0000);
        LCD_ShowString(boot_text_x("UPDATING", 3u), 36, "UPDATING",
                       0xFFFF, 0x0000, 3);
        LCD_ShowString(boot_text_x("DO NOT POWER OFF", 1u), 196, "DO NOT POWER OFF",
                       0x7BEF, 0x0000, 1);
    }
    if (label != s_ui_label) {
        s_ui_label = label;
        LCD_ShowString(boot_text_x(label, 2u), 96, label, 0xFFE0, 0x0000, 2);
        s_ui_pct = 0xFFu;
    }
    if (pct == s_ui_pct) {
        return;
    }
    s_ui_pct = pct;
    if (pct >= 100u) {
        num[n++] = '1'; num[n++] = '0'; num[n++] = '0';
    } else if (pct >= 10u) {
        num[n++] = ' ';
        num[n++] = (char)('0' + (pct / 10u));
        num[n++] = (char)('0' + (pct % 10u));
    } else {
        num[n++] = ' '; num[n++] = ' ';
        num[n++] = (char)('0' + pct);
    }
    num[n++] = '%';
    num[n]   = '\0';
    LCD_ShowString(boot_text_x(num, 4u), 136, num, 0x07E0, 0x0000, 4);
}

void BootBatteryLow(void)
{
    ota_app_desc_t cur;

    LCD_Panel_Init();
    LCD_Clear(0x0000);
    LCD_ShowString(52, 30, "BAT LOW", 0xF800, 0x0000, 3);          /* 红 */
    LCD_ShowString(25, 84, "UPDATE PAUSED", 0xFFFF, 0x0000, 2);
    LCD_ShowString(25, 108, "CHARGE THEN", 0xFFE0, 0x0000, 2);
    LCD_ShowString(55, 130, "POWER CYCLE", 0xFFE0, 0x0000, 2);
    LCD_ShowString(15, 162, "NEED >= 50% BATTERY", 0x8410, 0x0000, 2);
    LCD_ShowString(45, 190, BOOT_VERSION_STR, 0x8410, 0x0000, 2);

    /* Delay_Ms 单次上限 1000ms (debug.c), 显式拆三次让 3s 真实成立 */
    Delay_Ms(1000);
    Delay_Ms(1000);
    Delay_Ms(1000);
    LCD_DisplayOff();
    LCD_Backlight_Off();

    /* 内部应用仍有效 → 放弃本次安装, 提交当前应用并启动 (保持旧固件)。
     * PENDING 被这条 COMMITTED 取代, 用户需要重新走一次 OTA。 */
    if (BootAppValidInternal(&cur)) {
        (void)BootCommitFromDesc(&cur);
        BootJumpApp();
    }

    /* 内部应用无效: 只能停在这里等充电后重新上电 (PENDING 保留)。
     * 背光已关, 屏幕内容保留; 每 0.5s 喂狗。 */
    while (1) {
        IWDG_FEED();
        Delay_Ms(500);
    }
}

/*---------------------------------------------------------------------------
 * main
 *---------------------------------------------------------------------------*/
int main(void)
{
#if PROBE_BOOT_BLINK
    /* ��С̽��: ����ʼ��ʱ��/�������κ�����, ֻι�� + PA9 ��ת (����ɼ���˸).
     * Ŀ��: �ж�оƬ�Ƿ���ִ���û� flash ��Ĵ���. */
    {
        /* һ�� NC ����ͬʱ��� 2Hz ����: ֻҪ������ų����� => оƬ�����û�����.
         * ѡ�Ķ���ԭ��ͼ NC �� (�ܿ� PB14/PB15 ���Խ��� PA4/PA5 ģ���). */
        const uint16_t pa_pins = (uint16_t)((1u<<3)|(1u<<7)|(1u<<8)|(1u<<9)|(1u<<10)|
                                            (1u<<11)|(1u<<12)|(1u<<13)|(1u<<14)|(1u<<15));
        const uint16_t pb_pins = (uint16_t)((1u<<2)|(1u<<3)|(1u<<4)|(1u<<5)|(1u<<7)|
                                            (1u<<9)|(1u<<10)|(1u<<11)|(1u<<13)|(1u<<16));
        /* �ȼ��ȿ��Ź�: ι�� -> �Ᵽ�� -> PR=/256 + RLR=4095 (32.8s) -> ���� -> ι�� */
        R32_IWDG_KR = 0xAAAAu;
        R32_IWDG_KR = 0x5555u;
        R32_IWDG_CFG = (R32_IWDG_CFG & ~0x7000u) | (6u << 12);
        R32_IWDG_CFG = (R32_IWDG_CFG & ~0x0FFFu) | 0x0FFFu;
        R32_IWDG_KR = 0xCCCCu;
        R32_IWDG_KR = 0xAAAAu;

        GPIOA_ModeCfg(pa_pins, GPIO_ModeOut_PP_5mA);
        GPIOB_ModeCfg(pb_pins, GPIO_ModeOut_PP_5mA);
        R32_PA_PU &= ~(uint32_t)pa_pins;
        R32_PB_PU &= ~(uint32_t)pb_pins;
        for (;;) {
            volatile uint32_t pi;
            R32_PA_OUT |= (uint32_t)pa_pins;
            R32_PB_OUT |= (uint32_t)pb_pins;
            for (pi = 0; pi < 300000u; pi++) {
                if ((pi & 0x3FFu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
                __nop();
            }
            R32_PA_OUT &= ~(uint32_t)pa_pins;
            R32_PB_OUT &= ~(uint32_t)pb_pins;
            for (pi = 0; pi < 300000u; pi++) {
                if ((pi & 0x3FFu) == 0u) { R32_IWDG_KR = 0xAAAAu; }
                __nop();
            }
            R32_IWDG_KR = 0xAAAAu;
        }
    }
#endif
    ota_meta_t     meta;
    ota_app_desc_t desc;
    int            has_meta;
    int            app_ok;
    uint8_t        nf_reason = 0u;

    /* bring-up: 一进 boot 就点亮背光 */
    GPIOA_ModeCfg(GPIO_Pin_9, GPIO_ModeOut_PP_5mA);
    GPIOA_SetBits(GPIO_Pin_9);

    g_boot_trace = 0x10;

    /* --- 根因修复: 看门狗急救 (必须最先执行) ---
     * 旧固件可能把 IWDG 留在 0.51s 短超时(跨复位保留): 不先急救的话,
     * bootloader 的 CRC/初始化随时会被看门狗复位, app 永远起不来。 */
    WDT_Rescue();
    DBG_BREAD(2, 2);          /* boot main ��� */

    /* 晶振 X1 = 32MHz / 负载电容 8pF -> 内部匹配 HSECap_24p */
    SetSysClock(CLK_SOURCE_HSI_PLL_48MHz_480M);   /* bring-up: HSI 48MHz */
    Delay_Init();
    WDT_FEED();
    DBG_BREAD(2, 3);          /* boot ʱ����� */
    g_boot_trace = 0x20u | ((uint32_t)g_sysclk_fallback << 8);

    if (g_sysclk_fallback) {
        /* R3-F: HSE 起振失败, 已回退 HSI PLL 48MHz。bootloader 仍能点屏/
         * 读 Data-Flash/驱动 QSPI, 所以继续走正常流程; 原因记下来, 万一下面
         * 走到无固件页会显示 "CLK FALLBACK 48M"。 */
        nf_reason |= BOOT_NF_REASON_CLK;
    }

    /* bootloader 全程不用中断; 既避免 Flash 擦写期间 ISR 取指, 也让跳转
     * 前的状态干净。 */
    PFIC_DisableAllIRQ();
#if DEBUG_BENCH_MODE && BENCH_BOOT_SKIP_OTA
    /* [DEBUG] 台架: 完全跳过元数据/CRC, 直接跳 app */
    has_meta = 0;
    app_ok = 1;
    BootJumpApp();
#endif


    has_meta = (ota_meta_read_best(&meta) == 0);
#if DEBUG_BENCH_MODE && BENCH_BOOT_SKIP_OTA
    has_meta = 0;   /* [DEBUG] 台架探针: 忽略 DataFlash 旧元数据, 直接启动 app */
#endif
    app_ok   = BootAppValidInternal(&desc);
    DBG_BREAD(2, 0x100u | ((uint32_t)(has_meta ? 1 : 0) << 4) | (uint32_t)(app_ok ? 1 : 0));
    g_boot_trace = 0x3000u | ((uint32_t)(has_meta ? 1 : 0) << 8) |
                   ((uint32_t)(has_meta ? meta.state : 0u) << 4) | (uint32_t)(app_ok ? 1 : 0);

    if (has_meta && meta.state == OTA_STATE_PENDING) {
        /* 最省事的收尾: 上一次安装其实已经写完并校验通过, 只是 COMMITTED
         * 记录没写下去 (掉电窗口)。直接在 RAM 里比对整包 CRC + descriptor,
         * 对上就补 COMMITTED、跳应用, 不再碰外置 Flash。 */
        g_boot_trace = 0x3100u | ((uint32_t)meta.prev_crc32 & 0xFFu);
        if (BootAppTargetMatches(&meta)) {
            /* 走 OTA_BootSelfHeal 而不是裸 CommitFromMeta: 它会先记一次
             * attempts+1 的状态, app 的 0x2A 才能对账到"掉电后第二次才装成"。 */
            g_boot_trace = 0x31;
            OTA_BootSelfHeal(&meta);
        } else if (app_ok &&
                   (meta.prev_crc32 == 0u || desc.image_crc32 != meta.prev_crc32)) {
            /* 根因修复(2026-11-04): 内部应用区已被烧录座重烧(descriptor CRC 与
             * PENDING 记录的 prev_crc32 不符) ⇒ 这条 PENDING 已过期。
             * 旧代码仍会去 W25 走完整安装: 暂存坏 / 电量门禁(台架无电池) / 读失败
             * 都会让安装中止, 然后直接进 NO FIRMWARE 页 —— 即使内部应用 CRC
             * 完全有效也不启动 ⇒ 整机变砖(无 BLE、屏不亮、只能拆焊重烧)。
             * 这里直接放弃过期 PENDING: 补一条 COMMITTED 并启动现有应用。 */
            g_boot_trace = 0x32;
            (void)BootCommitFromDesc(&desc);
            g_boot_trace = 0x33;
            BootJumpApp();
        }
        /* 否则必须走完整安装 (需要 W25)。 */
    } else if (has_meta && meta.state == OTA_STATE_COMMITTED) {
        /* 正常启动: 只信 descriptor CRC, 不依赖外部 Flash 是否还在。 */
        if (app_ok) { g_boot_trace = 0x41; BootJumpApp(); }
        g_boot_trace = 0x42;
        /* COMMITTED 但内部应用损坏: 尝试用暂存/备份重装。 */
    } else if (!has_meta && app_ok) {
        /* 产线首烧 (合并 hex) / 元数据页被擦后掉电: 内部应用完整就启动。
         * app 的 OTA_AppBootCheck() 会补一条 COMMITTED。 */
        g_boot_trace = 0x51;
        BootJumpApp();
    }

    /* 走到这里说明: PENDING 未完成 / COMMITTED 但内部应用坏 / 无元数据且
     * 内部应用坏。安装/恢复需要读外置 Flash。 */
    g_boot_trace = 0x60;
    if (W25_Init() != W25_OK) {
        /* R3-F (R3-A #9): 外部 Flash 初始化超时**不再挂死**。
         * 无法安装/恢复, 但内部应用若仍有效就保持旧固件启动 (PENDING 保留,
         * 下次上电若 Flash 恢复还能继续装); 否则显示明确原因的无固件页。 */
        nf_reason |= BOOT_NF_REASON_W25;
        if (BootAppValidInternal(&desc)) {
            g_boot_trace = 0x61;
            BootJumpApp();
        }
        g_boot_trace = 0x62;
        BootNoFirmware(nf_reason);
    }
    W25_DetectSize();

    g_boot_trace = 0x70;
    if (has_meta) {
        g_boot_trace = 0x71;
        OTA_BootInstall(&meta);
    } else {
        g_boot_trace = 0x72;
        OTA_BootRecoverNoMeta();
    }
    g_boot_trace = 0x80;

    /* 安装/恢复都返回: 不能直接判死。以下情况以前会直接进 NO FIRMWARE 页:
     *   ① 旧 PENDING 过期(应用被重烧)但过期识别没走到;
     *   ② 台架/无电池: 电量门禁让安装直接返回;
     *   ③ 暂存/备份都坏。
     * 只要**内部应用仍然有效**, 就补一条 COMMITTED 并启动它 —— 旧固件(带 BLE/
     * 显示/OTA)至少还能用, 远好于整机变砖。 */
    {
        ota_app_desc_t cur;
        if (BootAppValidInternal(&cur)) {
            g_boot_trace = 0x81;
            (void)BootCommitFromDesc(&cur);   /* 失败也无妨: 下次上电还会走到这里 */
            g_boot_trace = 0x82;
            BootJumpApp();
        }
    }

    /* 真·无可用固件 (OTA_BootInstall 成功会直接跳走)。 */
    g_boot_trace = 0x90;
    BootNoFirmware(nf_reason);
    while (1) { }
}
