#include "display.h"
#include "battery.h"        /* 自检页显示温度 / 电池电压 (battery.h 不反向依赖本模块) */

/* SN_Read() 在 ble_protocol.c 中实现。这里只做前向声明, 不 include
 * ble_protocol.h —— 那会经 animation.h/display.h 形成循环包含。
 * LCD_ShowBootInfo() 只读取 SN 用于显示, 不参与协议。 */
extern uint32_t SN_Read(void);

/*===========================================================================
 * ST7789V 命令
 *===========================================================================*/
#define ST7789_SWRESET  0x01
#define ST7789_SLPOUT   0x11
#define ST7789_NORON    0x13
#define ST7789_INVON    0x21
#define ST7789_DISPON   0x29
#define ST7789_CASET    0x2A
#define ST7789_RASET    0x2B
#define ST7789_RAMWR    0x2C
#define ST7789_MADCTL   0x36
#define ST7789_COLMOD   0x3A

/*===========================================================================
 * 控制项状态 (亮度 / 背光 / 屏幕方向) —— V4.11.17 起**掉电保持** (R1-016)
 *
 * 三项分开记:
 *   lcd_dir    屏幕方向 0..3  (= 0x2B 入参域 / LCD_Direction_t)
 *   lcd_bl_duty 亮度档 0..100 (0x21 的入参域; 也是"背光开"时恢复的那个值)
 *   lcd_bl_on  背光**用户开关** (0x24 的入参, 只由 0x24 / 上电快照改写)
 *     ⚠ 与"背光此刻是否亮着"不是一回事: 过温保护会直接 LCD_Backlight_Off()
 *       把背光灭掉 (自发热最大的一路), 那不是用户的开关意图, 不能写进快照 ——
 *       否则一次过温关机之后, 用户下次开机得到的是一台"背光默认关"的机器。
 *
 * 落盘策略见 config.h 的 CTRL_SNAP_* 一节: 变更后静默 CTRL_PERSIST_SETTLE_MS
 *   才写一次 (亮度滑杆拖动会连发几十帧, 逐帧落盘等于拿 Data-Flash 寿命换)。
 *===========================================================================*/
static LCD_Direction_t lcd_dir      = LCD_DIR_0;
static uint8_t         lcd_bl_duty  = BLK_DEFAULT_DUTY;
static uint8_t         lcd_bl_on    = 1;

/* 快照脏标记 + 最后一次变更的时刻 (STK 计数, 见 SYS_TICKS) */
static volatile uint8_t ctrl_dirty      = 0;
static volatile uint32_t ctrl_dirty_tick = 0;

/* "本次上电是否已经收到过真正的控制项命令" —— 落盘的闸门。
 *
 * 为什么需要这道闸门 (R1-016 实施中发现): 固件自己也会改这三项 ——
 * 早启动分支的充电/低电信息页与运行期的过温保护都会 LCD_Backlight_Off/On()。
 *   那**不是**用户的开关意图, 但会让"当前值 != 上次落盘值"成立。若不加闸门,
 *   一次"插着充电器关机 → 下电态插拔唤醒 → 只显示信息页 → 再次下电"的循环,
 *   就会把用户在 APP 上设好的档位**覆写成默认值** —— 症状与要修的问题正好相反。
 * 因此: 只有真的收到过 0x21 / 0x24 / 0x2B (或以后新增的控制项命令) 之后,
 *   LCD_ControlPersistProcess() 才允许写 Data-Flash。上电只读不写。 */
static uint8_t ctrl_user_dirty = 0;

static void CtrlSnapshotMarkDirty(void)
{
    ctrl_dirty      = 1;
    ctrl_dirty_tick = SYS_GetSysTickCnt();
    ctrl_user_dirty = 1;                    /* 闸门: 这是用户命令引起的变更 */
}

/*===========================================================================
 * SPI1 + GPIO 初始化
 *
 * CH58x 的 SPI1 默认引脚组就是 PA0(SCK1)/PA1(MOSI1)/PA2(MISO1)/
 * PA3(SCS1)。本板把 SCS 用 GPIO PA6 软件控制, 因此不启用硬件片选。
 * SCK/MOSI 由 SPI1 外设驱动 (只需设置方向为输出, 无需"AF"配置);
 * MISO 保持输入上拉。
 *===========================================================================*/
/*===========================================================================
 * 软件 bit-bang SPI (bring-up 用): 当硬件 SPI1 不出时钟时兜底点屏
 * 引脚: SCK=PA0, MOSI=PA1 (与硬件 SPI1 默认脚一致), 模式0
 *===========================================================================*/
static uint8_t g_lcd_bb = 0u;

static void BB_Byte(uint8_t d)
{
    uint8_t i;
    for (i = 0; i < 8u; i++) {
        R32_PA_CLR = LCD_SCK_PIN;                     /* SCK 低: 摆数据 */
        if (d & 0x80u) { R32_PA_SET = LCD_MOSI_PIN; }
        else           { R32_PA_CLR = LCD_MOSI_PIN; }
        d = (uint8_t)(d << 1);
        R32_PA_SET = LCD_SCK_PIN;                     /* SCK 上升沿采样 */
    }
    R32_PA_CLR = LCD_SCK_PIN;
}

volatile uint8_t g_spi_div_override;   /* 0 = use LCD_SPI_CLK_DIV */

static void SPI1_Init(void)
{
    /* MISO 输入上拉 (未使用, 但不悬空) */
    GPIOA_ModeCfg(LCD_MISO_PIN, GPIO_ModeIN_PU);

    /* SCK / MOSI / CS / DCX / RST 推挽输出 */
    GPIOA_ModeCfg(LCD_SCK_PIN,  GPIO_ModeOut_PP_20mA);
    GPIOA_ModeCfg(LCD_MOSI_PIN, GPIO_ModeOut_PP_20mA);
    GPIOA_ModeCfg(LCD_CS_PIN,   GPIO_ModeOut_PP_5mA);
    GPIOA_ModeCfg(LCD_DCX_PIN,  GPIO_ModeOut_PP_5mA);
    GPIOA_ModeCfg(LCD_RST_PIN,  GPIO_ModeOut_PP_5mA);

    LCD_CS_HIGH();
    LCD_DCX_DATA();
    LCD_RST_HIGH();

    /* SPI1 主机模式, 模式0, 高位在前 */
    SPI1_MasterDefInit();
    SPI1_CLKCfg(g_spi_div_override ? g_spi_div_override : LCD_SPI_CLK_DIV);
    SPI1_DataMode(Mode3_HighBitINFront);   /* 屏要求 Mode3 (bring-up 实测) */
}

/*===========================================================================
 * 单字节 / 块 发送
 *===========================================================================*/
__HIGH_CODE
static void SPI1_WriteByte(uint8_t data)
{
    SPI1_MasterSendByte(data);
}

__HIGH_CODE
void LCD_WriteCmd(uint8_t cmd)
{
    LCD_CS_LOW();
    LCD_DCX_CMD();
    if (g_lcd_bb) { BB_Byte(cmd); } else { SPI1_WriteByte(cmd); }
    LCD_CS_HIGH();
}

__HIGH_CODE
void LCD_WriteData8(uint8_t data)
{
    LCD_CS_LOW();
    LCD_DCX_DATA();
    if (g_lcd_bb) { BB_Byte(data); } else { SPI1_WriteByte(data); }
    LCD_CS_HIGH();
}

/*---------------------------------------------------------------------------
 * 像素搬运 —— SPI1 硬件 DMA
 *
 * 寄存器依据 (数据手册 SPI 章节 + SDK CH58x_spi1.c):
 *   R32_SPI1_DMA_BEG / R32_SPI1_DMA_END  DMA 缓冲区起止地址 (RAM)
 *   R16_SPI1_TOTAL_CNT                   本次收发总长度 (16 位)
 *   R8_SPI1_CTRL_CFG 的 RB_SPI_DMA_ENABLE  使能 DMA
 *   R8_SPI1_INT_FLAG 的 RB_SPI_IF_CNT_END  传输完成标志
 * SDK 的 SPI1_MasterDMATrans() 就是"写这套寄存器 + 自旋等 CNT_END"; 这里把它
 * 拆成 Start/Wait 两半, 让调用方能在 DMA 搬运期间去启动下一批 QSPI 读
 * (animation.c 的 PushRows 靠它把两级传输并行起来)。
 *
 * 约束: buf 必须 4 字节对齐 (硬件要求); **单次 ≤ 4095 字节** —— 手册
 *       "SPI 收发数据总长度寄存器 (R16_SPIx_TOTAL_CNT)" 明写 `[11:0]
 *       RB_SPIx_TOTAL_CNT` 位有效、"在使用 DMA 时一次最多可以收发 4095 个字节"
 *       (旧注释写 65535 / 按 0xFFFC 分块**与手册冲突**: 高 4 位保留, 写进去
 *       会被截断, 表现为静默少推)。这里取 4 的倍数 4092, 分块时地址与长度
 *       同时保持 4 字节对齐。
 *       片选 (PA6) 由调用方按"一次连续写入"的粒度控制 —— 动画整帧/整段
 *       变化行共用一次 CS, 这样 ST7789V 才把它当成一次 GRAM 写入。
 *---------------------------------------------------------------------------*/
/* SPI1 hardware DMA pixel push (split into Start/Wait so caller can overlap).
 * Registers: R32_SPI1_DMA_BEG/END = RAM buffer, R16_SPI1_TOTAL_CNT (12-bit),
 * R8_SPI1_CTRL_CFG.RB_SPI_DMA_ENABLE, R8_SPI1_INT_FLAG.RB_SPI_IF_CNT_END.
 * Buffer must be 4-byte aligned; single transfer <= 4092 bytes. */
static volatile uint8_t s_lcd_dma_mode = 0u;   /* 1 = current transfer is DMA */
volatile uint32_t g_lcd_dma_chunks;    /* DMA transfers started */
volatile uint32_t g_lcd_dma_loops;     /* total wait-loop iterations */
volatile uint32_t g_lcd_dma_timeouts;  /* guard timeouts */
volatile uint32_t g_lcd_cpu_chunks;    /* CPU fallback chunks */
volatile uint32_t g_lcd_bytes;       /* bytes queued for DMA */
volatile uint32_t g_lcd_wait_ticks;  /* ticks spent in DMA wait */
volatile uint32_t g_lcd_starts;      /* DMA starts */

__HIGH_CODE
void LCD_SendPixels_DMA_Start(uint8_t *buf, uint32_t len)
{
    if (len == 0u) { return; }
    if (len > LCD_DMA_MAX_BYTES) { len = LCD_DMA_MAX_BYTES; }

    if ((((uint32_t)buf) & 3u) != 0u || len < 4u) {
        /* unaligned / tiny: CPU FIFO path, no DMA pending */
        s_lcd_dma_mode = 0u;
        g_lcd_cpu_chunks++;
        SPI1_MasterTrans(buf, (uint16_t)len);
        return;
    }
    g_lcd_dma_chunks++;
    g_lcd_bytes += len;
    g_lcd_starts++;

    R8_SPI1_CTRL_MOD &= (uint8_t)~RB_SPI_FIFO_DIR;      /* FIFO direction = TX */
    R32_SPI1_DMA_BEG = (uint32_t)buf;
    R32_SPI1_DMA_END = (uint32_t)(buf + len);
    R16_SPI1_TOTAL_CNT = (uint16_t)len;
    R8_SPI1_INT_FLAG = RB_SPI_IF_CNT_END | RB_SPI_IF_DMA_END;
    R8_SPI1_CTRL_CFG |= RB_SPI_DMA_ENABLE;
    s_lcd_dma_mode = 1u;
}

__HIGH_CODE
void LCD_SendPixels_DMA_Wait(void)
{
    uint32_t guard = 0;
    uint32_t tw_;

    if (s_lcd_dma_mode == 0u) { return; }
    tw_ = SYS_GetSysTickCnt();
    while (!(R8_SPI1_INT_FLAG & RB_SPI_IF_CNT_END)) {
        WDT_FEED();
        g_lcd_dma_loops++;
        if (++guard > 200000u) { g_lcd_dma_timeouts++; break; }     /* fail-safe */
    }
    R8_SPI1_CTRL_CFG &= (uint8_t)~RB_SPI_DMA_ENABLE;
    R8_SPI1_INT_FLAG = RB_SPI_IF_CNT_END | RB_SPI_IF_DMA_END;
    g_lcd_wait_ticks += (SYS_GetSysTickCnt() - tw_);
    s_lcd_dma_mode = 0u;
}

/* block push; caller controls CS/DCX; splits into <=4092-byte chunks */
void LCD_SendPixels_DMA_NoCS(uint8_t *buf, uint32_t len)
{
    while (len > 0u) {
        uint32_t chunk = (len > LCD_DMA_MAX_BYTES) ? LCD_DMA_MAX_BYTES : len;

        LCD_SendPixels_DMA_Start(buf, chunk);
        LCD_SendPixels_DMA_Wait();
        buf += chunk;
        len -= chunk;
    }
}

/*===========================================================================
 * 显示窗口 / 方向
 *===========================================================================*/
__HIGH_CODE
void LCD_SetWindow(uint16_t xs, uint16_t ys, uint16_t xe, uint16_t ye)
{
    /* [V4.44.0] TB154 1.54" 240x240 面板的可见区在 240x320 GRAM 中不是原点对齐:
     *   0°/90°: offset (0,0); 180°: (0,80); 270°: (80,0)。
     * 不加偏移时 180°/270° 的画面会整体偏移、只显示一部分(用户报告"播放到屏幕外")。 */
    if (lcd_dir == LCD_DIR_180) { ys = (uint16_t)(ys + 80u); ye = (uint16_t)(ye + 80u); }
    else if (lcd_dir == LCD_DIR_270) { xs = (uint16_t)(xs + 80u); xe = (uint16_t)(xe + 80u); }
    LCD_WriteCmd(ST7789_CASET);
    LCD_CS_LOW();
    LCD_DCX_DATA();
    SPI1_WriteByte((uint8_t)(xs >> 8));
    SPI1_WriteByte((uint8_t)(xs & 0xFF));
    SPI1_WriteByte((uint8_t)(xe >> 8));
    SPI1_WriteByte((uint8_t)(xe & 0xFF));
    LCD_CS_HIGH();

    LCD_WriteCmd(ST7789_RASET);
    LCD_CS_LOW();
    LCD_DCX_DATA();
    SPI1_WriteByte((uint8_t)(ys >> 8));
    SPI1_WriteByte((uint8_t)(ys & 0xFF));
    SPI1_WriteByte((uint8_t)(ye >> 8));
    SPI1_WriteByte((uint8_t)(ye & 0xFF));
    LCD_CS_HIGH();

    LCD_WriteCmd(ST7789_RAMWR);
}

void LCD_SetDirection(LCD_Direction_t dir)
{
    uint8_t madctl = 0;

    if (dir > LCD_DIR_270) dir = LCD_DIR_0;      /* 非法值一律当 0 (0x2B 已钳过, 这里是第二道) */
    if (dir != lcd_dir) {
        CtrlSnapshotMarkDirty();                 /* 真的变了才落盘 (拖动/重复命令不算) */
    }
    lcd_dir = dir;
    switch (dir) {
        case LCD_DIR_0:   madctl = 0x00; break;
        case LCD_DIR_90:  madctl = 0x60; break;
        case LCD_DIR_180: madctl = 0xC0; break;
        case LCD_DIR_270: madctl = 0xA0; break;
        default:          madctl = 0x00; break;
    }
    LCD_WriteCmd(ST7789_MADCTL);
    LCD_WriteData8(madctl);
}

LCD_Direction_t LCD_GetDirection(void)
{
    return lcd_dir;
}

/*===========================================================================
 * 整屏填充
 *===========================================================================*/
void LCD_Clear(uint16_t color)
{
    static uint8_t line[LCD_LINE_SIZE] __attribute__((aligned(4)));
    uint16_t x;

    for (x = 0; x < LCD_WIDTH; x++) {
        line[x * 2]     = (uint8_t)(color >> 8);
        line[x * 2 + 1] = (uint8_t)(color & 0xFF);
    }

    LCD_SetWindow(0, 0, LCD_WIDTH - 1, LCD_HEIGHT - 1);
    LCD_CS_LOW();
    LCD_DCX_DATA();
    for (x = 0; x < LCD_HEIGHT; x++) {
        LCD_SendPixels_DMA_NoCS(line, LCD_LINE_SIZE);
    }
    LCD_CS_HIGH();
}

/*===========================================================================
 * 背光 — PA9 = TMR0 / PWM0
 *
 * CH587SFR.h: RB_PIN_TMR0 = 0 → TMR0/PWM0/CAP0 on PA[9] (默认即此引脚)
 *   周期 = TMR0_PWMCycleCfg(BLK_PWM_CYCLE)           → R32_TMR0_CNT_END
 *   脉宽 = TMR0_PWMActDataWidth(duty*BLK_PWM_CYCLE/100) → R32_TMR0_FIFO
 * 载波 = 120MHz / 6000 = 20kHz
 *===========================================================================*/
static uint32_t blk_pulse(uint8_t duty)
{
    if (duty > BLK_PWM_DUTY_MAX) duty = BLK_PWM_DUTY_MAX;
    return ((uint32_t)duty * BLK_PWM_CYCLE) / 100u;
}

/*---------------------------------------------------------------------------
 * 显示开/关 (ST7789V: 0x28 = Display OFF, 0x29 = Display ON)
 *
 * 关机前调用: 关显示后屏内部升压/振荡器停止, 避免关机后仍有残影与额外漏电
 * (GRAM 内容保留, 重新开显示不会丢画面)。
 *---------------------------------------------------------------------------*/
void LCD_DisplayOff(void)
{
    LCD_WriteCmd(0x28);
}

void LCD_DisplayOn(void)
{
    LCD_WriteCmd(0x29);
}

void LCD_Backlight_PWM_Init(void)
{
    /* PA9 作为 TMR0 输出: 配置为推挽输出 */
    GPIOA_ModeCfg(GPIO_Pin_9, GPIO_ModeOut_PP_5mA);

    /* PWM0 输出初始化: LED 高电平点亮 → 高电平有效极性
     * (PWMX_PolarTypeDef: High_Level = 默认低电平, 高电平有效) */
    TMR0_PWMInit(High_Level, PWM_Times_1);
    TMR0_PWMCycleCfg(BLK_PWM_CYCLE);

    /* R3-F (R3-A #17): 初始脉宽必须同时看"用户开关"与"亮度档"。
     * 旧代码无条件按 lcd_bl_duty 起 PWM ⇒ 用户把 0x24 背光关掉
     * (lcd_bl_on=0、档位仍>0) 后每次上电都先亮, 而 main 只在 GetOn() 为真时
     * 调 On()、从不补 Off() ⇒ 屏幕一直亮着, 与用户设定相反。
     * 这里 off 时直接给 0 脉宽; main 的两处 if 另外补 else Off() 兜底。 */
    TMR0_PWMActDataWidth(lcd_bl_on ? blk_pulse(lcd_bl_duty) : 0u);
    TMR0_PWMEnable();
    TMR0_Enable();
}

void LCD_Backlight_PWM_Set(uint8_t duty)
{
    if (duty > BLK_PWM_DUTY_MAX) duty = BLK_PWM_DUTY_MAX;
    if (duty != lcd_bl_duty) {
        CtrlSnapshotMarkDirty();
    }
    lcd_bl_duty = duty;
    TMR0_PWMActDataWidth(blk_pulse(duty));
}

uint8_t LCD_Backlight_Get(void)
{
    return lcd_bl_duty;
}

/* "背光此刻是亮的吗" —— 判据是**硬件实况**: 亮度档非 0 且用户开关为开。
 * ⚠ 不能只看 lcd_bl_duty: LCD_Backlight_PWM_Set(0) 会把档位也写成 0, 此后
 *   LCD_Backlight_On() 会用 BLK_DEFAULT_DUTY 兜底 —— 那是刻意的 (0 档位没法
 *   恢复), 但也意味着"档位 0"与"用户关了背光"两种情形在档位上不可区分,
 *   只能靠 lcd_bl_on 区分。 */
uint8_t LCD_Backlight_GetOn(void)
{
    return (uint8_t)((lcd_bl_on && lcd_bl_duty != 0u) ? 1u : 0u);
}

/* 0x24 背光开关: 只改"用户开关"这一位, 不动亮度档 (0x21 的域), 并落盘。
 * 开的时候若档位是 0 (用户把亮度拉到过 0), 用默认档恢复 —— 与 LCD_Backlight_On()
 * 同一条兜底规则 (0 档位没法"开")。 */
void LCD_Backlight_SetOn(uint8_t on)
{
    on = on ? 1u : 0u;
    if (on != lcd_bl_on) {
        CtrlSnapshotMarkDirty();
    }
    lcd_bl_on = on;

    if (on) {
        if (lcd_bl_duty == 0) lcd_bl_duty = BLK_DEFAULT_DUTY;
        TMR0_PWMActDataWidth(blk_pulse(lcd_bl_duty));
    } else {
        TMR0_PWMActDataWidth(0);
    }
}

void LCD_Backlight_On(void)
{
    if (lcd_bl_duty == 0) lcd_bl_duty = BLK_DEFAULT_DUTY;
    lcd_bl_on = 1;                          /* 用户/流程显式开 ⇒ 记进快照 */
    LCD_Backlight_PWM_Set(lcd_bl_duty);
}

void LCD_Backlight_Off(void)
{
    /* ⚠ 只关 PWM, **不改** lcd_bl_duty / lcd_bl_on:
     *   · 过温保护与信息页收尾都走这里 (main.c), 那是"临时灭", 不是用户意图;
     *   · 0x24 的"关背光"由 HandleBacklight() 单独清 lcd_bl_on (见 ble_protocol.c)。*/
    TMR0_PWMActDataWidth(0);
}

/* 告警页用的"临时点亮": 不改 lcd_bl_on / lcd_bl_duty, 也不标脏 (不会落盘)。
 * 过温关机提示、低电闪屏这些**自主行为**必须让用户看见, 但不能覆盖用户
 * 持久化的"背光开关" (R1-016 / R3-A #17 口径)。调用方显示完自行 Off()。 */
void LCD_Backlight_HardOff(void)
{
    /* 休眠/关机专用硬关断: PWM=0 之外再把 TMR0 输出/时钟关掉、PA9 拉低;
     * 新板只关 FIFO 可能因 TMR0 停走/引脚保持而仍有余光。 */
    TMR0_PWMActDataWidth(0);
    TMR0_PWMDisable();
    TMR0_Disable();
    GPIOA_ModeCfg(GPIO_Pin_9, GPIO_ModeOut_PP_5mA);
    GPIOA_ResetBits(GPIO_Pin_9);
}

void LCD_Backlight_TempOn(void)
{
    uint8_t duty = (lcd_bl_duty == 0u) ? BLK_DEFAULT_DUTY : lcd_bl_duty;

    TMR0_PWMActDataWidth(blk_pulse(duty));
}

/*===========================================================================
 * 长按休眠 (V4.27.0): 关显示 + 关背光, 但**保留 GRAM 与面板状态**
 *
 * 与关机/上电流程的区别:
 *   · 不调用 LCD_Panel_Init(): 那会复位面板并 LCD_Clear(0x0000) ⇒ 唤醒后整屏
 *     黑、必须等动画重画, 做不到"回到休眠前那一帧";
 *   · 只发 0x28 (Display OFF) + 背光 PWM 归 0: 面板仍然供电, GRAM 内容保留;
 *   · lcd_bl_on / lcd_bl_duty 都不改 —— 唤醒后按"用户原来的开关与档位"恢复。
 *
 * ⚠ SPI1/TMR0 的寄存器在 LowPower_Sleep 后可能丢失, 因此唤醒端
 *   LCD_SleepExit() 必须重配总线与背光 PWM; 这里不做额外清理 (睡眠时外设已停)。
 *===========================================================================*/
void LCD_SleepEnter(void)
{
    LCD_DisplayOff();            /* 0x28: 显示关, GRAM 保留 */
    LCD_Backlight_HardOff();     /* 硬关断: TMR0 停 + PA9 拉低 */
}

/*---------------------------------------------------------------------------
 * 唤醒: 只重配"会丢失的配置", 不动面板/不清屏
 *
 *   SPI1_Init()                  —— 睡眠后 SPI 控制器/引脚配置可能回到默认值;
 *   LCD_Backlight_PWM_Init()     —— TMR0/PWM 重配, 并按 lcd_bl_on/duty 恢复占空比
 *                                    (用户"关背光"时它会写 0, 不会被强行点亮);
 *   LCD_DisplayOn()              —— 0x29, 屏幕立刻显示休眠前那一帧 (GRAM 未动)。
 *
 * 不调用 LCD_SetWindow / LCD_Panel_Init: 动画下一帧自己会设窗口
 * (ANIM_Process → LCD_SetWindow), 这里重配反而多一次 SPI 事务。
 *---------------------------------------------------------------------------*/
void LCD_SleepExit(void)
{
    SPI1_Init();
    LCD_Backlight_PWM_Init();
    LCD_DisplayOn();
}

/*===========================================================================
 * LCD 初始化
 *===========================================================================*/
/*===========================================================================
 * ST7789V 初始化序列 —— 逐条对齐屏厂参考代码
 *   (CH32_PROJ\ST7789+HSD1.54_4SPI\HARDWARE\LCD\lcd.c 的 LCD_Init)
 *
 * 与旧版"最小初始化"的差异(全部按屏厂代码):
 *   1) 复位时序: RST 高 1ms -> 低 80ms -> 高 10ms (屏厂明确 80ms 复位低电平);
 *   2) 不发 SWRESET(0x01): 屏厂只做硬件复位, 避免上电时序叠加;
 *   3) COLMOD(0x3A) = 0x05 (屏厂值; 旧版写 0x55);
 *   4) 补齐屏厂电源/时序/伽马表 B2/B7/BB/C2/C3/C4/C6/D0/E0/E1/E7;
 *      其中 0xE7 = 0x10 (2 data lane) 是这颗屏必需项, 缺了可能整屏不亮;
 *   5) 0x21 INVON -> 0x29 DISPON; 之后由 LCD_SetDirection() 覆盖 MADCTL。
 *===========================================================================*/
static void LCD_InitSeq_PanelVendor(void)
{
    LCD_WriteCmd(0x36); LCD_WriteData8(0x00);           /* MADCTL: 先置默认方向 */

    LCD_WriteCmd(0x3A); LCD_WriteData8(0x05);           /* COLMOD: 屏厂写 0x05 (16bit) */

    LCD_WriteCmd(0xB2);                                 /* Porch setting */
    LCD_WriteData8(0x0C); LCD_WriteData8(0x0C);
    LCD_WriteData8(0x00); LCD_WriteData8(0x33); LCD_WriteData8(0x33);

    LCD_WriteCmd(0xB7); LCD_WriteData8(0x35);           /* Gate control */

    LCD_WriteCmd(0xBB); LCD_WriteData8(0x32);           /* VCOM = 1.35V */
    LCD_WriteCmd(0xC2); LCD_WriteData8(0x01);
    LCD_WriteCmd(0xC3); LCD_WriteData8(0x19);           /* GVDD = 4.8V */
    LCD_WriteCmd(0xC4); LCD_WriteData8(0x20);           /* VDV  = 0V */
    LCD_WriteCmd(0xC6); LCD_WriteData8(0x17);           /* [V4.38.0] 48Hz: 一屏 20.83ms > 整帧写入 19.2ms, 撕裂从游移乱带收敛为单条 */

    LCD_WriteCmd(0xD0); LCD_WriteData8(0xA4); LCD_WriteData8(0xA1);  /* Power control */

    LCD_WriteCmd(0xE0);                                 /* 正伽马 */
    LCD_WriteData8(0xD0); LCD_WriteData8(0x08); LCD_WriteData8(0x0E); LCD_WriteData8(0x09);
    LCD_WriteData8(0x09); LCD_WriteData8(0x05); LCD_WriteData8(0x31); LCD_WriteData8(0x33);
    LCD_WriteData8(0x48); LCD_WriteData8(0x17); LCD_WriteData8(0x14); LCD_WriteData8(0x15);
    LCD_WriteData8(0x31); LCD_WriteData8(0x34);

    LCD_WriteCmd(0xE1);                                 /* 负伽马 */
    LCD_WriteData8(0xD0); LCD_WriteData8(0x08); LCD_WriteData8(0x0E); LCD_WriteData8(0x09);
    LCD_WriteData8(0x09); LCD_WriteData8(0x15); LCD_WriteData8(0x31); LCD_WriteData8(0x33);
    LCD_WriteData8(0x48); LCD_WriteData8(0x17); LCD_WriteData8(0x14); LCD_WriteData8(0x15);
    LCD_WriteData8(0x31); LCD_WriteData8(0x34);

    LCD_WriteCmd(0xE7); LCD_WriteData8(0x10);           /* 2 data lane (屏厂必需) */

    LCD_WriteCmd(ST7789_INVON);                         /* 0x21 */
    LCD_WriteCmd(ST7789_DISPON);                        /* 0x29 */
}

#if DEBUG_BENCH_MODE
/* [BRING-UP] 最小 ST7789 初始化测试: 不跑厂家完整表, 只发最基础命令,
 * 然后全屏交替红/绿, 用于判断"屏是否能被正确寻址/显示"。 */
#ifndef BOOT_BUILD   /* app-only page (bootloader links display.c too) */
void LCD_BB_Test(void)
{
    static const uint16_t bb_cols[2] = { 0xF800u, 0x07E0u };   /* 红 / 绿 */
    uint8_t ci = 0u;

    SPI1_Init();                        /* 台架模式内部会置 g_lcd_bb 并配好引脚 */
    LCD_Backlight_PWM_Init();
    LCD_Backlight_On();

    LCD_RST_HIGH(); Delay_Ms(1);
    LCD_RST_LOW();  Delay_Ms(80);
    LCD_RST_HIGH(); Delay_Ms(120);

    LCD_WriteCmd(0x01); Delay_Ms(150);   /* SWRESET */
    LCD_WriteCmd(0x11); Delay_Ms(120);   /* SLPOUT  */
    LCD_WriteCmd(0x3A); LCD_WriteData8(0x05);  /* COLMOD 16bit */
    LCD_WriteCmd(0x36); LCD_WriteData8(0x00);  /* MADCTL */
    LCD_WriteCmd(0x21);                        /* INVON  */
    LCD_WriteCmd(0x29); Delay_Ms(20);          /* DISPON */

    for (;;) {
        LCD_SetWindow(0, 0, LCD_WIDTH - 1, LCD_HEIGHT - 1);
        LCD_Clear(bb_cols[ci]);
        ci = (uint8_t)((ci + 1u) & 1u);
        Delay_Ms(800);
        R32_IWDG_KR = 0xAAAAu;
    }
}
#endif /* BOOT_BUILD */
#endif

void LCD_Panel_Init(void)

{
    SPI1_Init();
    LCD_Backlight_PWM_Init();

    /* 屏厂复位时序: 高 1ms -> 低 80ms -> 高 10ms
     * (旧版是 10ms/10ms/120ms; 屏厂明确要求 80ms 复位低电平, 按屏厂来) */
    LCD_RST_HIGH();
    Delay_Ms(1);
    LCD_RST_LOW();
    Delay_Ms(80);
    LCD_RST_HIGH();
    Delay_Ms(10);

    /* 屏厂不发 SWRESET; 直接 SLPOUT + 120ms */
    LCD_WriteCmd(ST7789_SLPOUT);
    Delay_Ms(120);

    /* 屏厂完整初始化表 (电源/时序/伽马/2 data lane) */
    LCD_InitSeq_PanelVendor();

    Delay_Ms(10);

    /* 应用用户保存的旋转方向 (覆盖前面 0x36 的默认值) */
    LCD_SetDirection(lcd_dir);

    LCD_SetWindow(0, 0, LCD_WIDTH - 1, LCD_HEIGHT - 1);
    LCD_Clear(0x0000);
}

/*===========================================================================
 * 屏上自检 / 诊断输出
 *
 * 本版硬件没有 UART, 屏幕是唯一能看到启动状态的地方。这里内置一套 5x8 点阵
 * 字库 (每个字符 5 字节, 每字节低 8 位表示一列 8 行, bit0 在最上),
 * 显示时按 scale 倍放大 —— **scale 由调用方指定**:
 *
 *   scale=1 → 5x8    一行 48 字符
 *   scale=2 → 10x16  一行 24 字符  (FONT_SCALE_DEFAULT)
 *   scale=3 → 15x24  一行 16 字符  (自检页正文)
 *   scale=4 → 20x32  一行 12 字符  (消息页大字, 上限)
 *
 * 屏幕是 1.54 英寸 240x240 方形屏 (≈220PPI, 单个像素很小), 原来的 10x16
 * 字在实物上偏小: 自检页正文改用 3 倍 (15x24), 消息页 (CHARGING / PLUG_OUT /
 * BAT_LOW / POWER OFF ...) 用 4 倍 (20x32) 大字, 隔半米也能看清。
 *
 * 字符集: 完整 ASCII 0x20~0x7E (含小写字母, 所以 "ASr" 能正常显示);
 * 未收录字符按空格处理。
 *===========================================================================*/
#define FONT_W 5
#define FONT_H 8
#define FONT_SCALE_DEFAULT 2      /* 2 倍 = 10x16 (自检页署名页脚用) */
#define FONT_SCALE_BOOT    3      /* 自检页正文 (15x24) */
#define FONT_SCALE_BANNER  4      /* 消息页大字 (20x32, 上限) */
#define FONT_SCALE_MAX     4

/* 按字符宽度居中绘制 (scale 由调用方指定); 定义在文件后部 */
static void show_centered_scaled(uint16_t y, const char *s, uint16_t fg, uint16_t bg, uint8_t scale);

/* Font5x8[ch][col], 低 8 位 = 8 行, bit0 在最上 */
static const uint8_t Font5x8[][FONT_W] = {
    /* 0x20 ' ' */ {0x00,0x00,0x00,0x00,0x00},
    /* 0x21 '!' */ {0x00,0x00,0x5F,0x00,0x00},
    /* 0x22 '"' */ {0x00,0x07,0x00,0x07,0x00},
    /* 0x23 '#' */ {0x14,0x7F,0x14,0x7F,0x14},
    /* 0x24 '$' */ {0x24,0x2A,0x7F,0x2A,0x12},
    /* 0x25 '%' */ {0x23,0x13,0x08,0x64,0x62},
    /* 0x26 '&' */ {0x36,0x49,0x55,0x22,0x50},
    /* 0x27 ''' */ {0x00,0x05,0x03,0x00,0x00},
    /* 0x28 '(' */ {0x00,0x1C,0x22,0x41,0x00},
    /* 0x29 ')' */ {0x00,0x41,0x22,0x1C,0x00},
    /* 0x2A '*' */ {0x14,0x08,0x3E,0x08,0x14},
    /* 0x2B '+' */ {0x08,0x08,0x3E,0x08,0x08},
    /* 0x2C ',' */ {0x00,0x50,0x30,0x00,0x00},
    /* 0x2D '-' */ {0x08,0x08,0x08,0x08,0x08},
    /* 0x2E '.' */ {0x00,0x60,0x60,0x00,0x00},
    /* 0x2F '/' */ {0x20,0x10,0x08,0x04,0x02},
    /* 0x30 '0' */ {0x3E,0x51,0x49,0x45,0x3E},
    /* 0x31 '1' */ {0x00,0x42,0x7F,0x40,0x00},
    /* 0x32 '2' */ {0x42,0x61,0x51,0x49,0x46},
    /* 0x33 '3' */ {0x21,0x41,0x45,0x4B,0x31},
    /* 0x34 '4' */ {0x18,0x14,0x12,0x7F,0x10},
    /* 0x35 '5' */ {0x27,0x45,0x45,0x45,0x39},
    /* 0x36 '6' */ {0x3C,0x4A,0x49,0x49,0x30},
    /* 0x37 '7' */ {0x01,0x71,0x09,0x05,0x03},
    /* 0x38 '8' */ {0x36,0x49,0x49,0x49,0x36},
    /* 0x39 '9' */ {0x06,0x49,0x49,0x29,0x1E},
    /* 0x3A ':' */ {0x00,0x36,0x36,0x00,0x00},
    /* 0x3B ';' */ {0x00,0x56,0x36,0x00,0x00},
    /* 0x3C '<' */ {0x08,0x14,0x22,0x41,0x00},
    /* 0x3D '=' */ {0x14,0x14,0x14,0x14,0x14},
    /* 0x3E '>' */ {0x00,0x41,0x22,0x14,0x08},
    /* 0x3F '?' */ {0x02,0x01,0x51,0x09,0x06},
    /* 0x40 '@' */ {0x32,0x49,0x79,0x41,0x3E},
    /* 0x41 'A' */ {0x7E,0x11,0x11,0x11,0x7E},
    /* 0x42 'B' */ {0x7F,0x49,0x49,0x49,0x36},
    /* 0x43 'C' */ {0x3E,0x41,0x41,0x41,0x22},
    /* 0x44 'D' */ {0x7F,0x41,0x41,0x22,0x1C},
    /* 0x45 'E' */ {0x7F,0x49,0x49,0x49,0x41},
    /* 0x46 'F' */ {0x7F,0x09,0x09,0x09,0x01},
    /* 0x47 'G' */ {0x3E,0x41,0x49,0x49,0x7A},
    /* 0x48 'H' */ {0x7F,0x08,0x08,0x08,0x7F},
    /* 0x49 'I' */ {0x00,0x41,0x7F,0x41,0x00},
    /* 0x4A 'J' */ {0x20,0x40,0x41,0x3F,0x01},
    /* 0x4B 'K' */ {0x7F,0x08,0x14,0x22,0x41},
    /* 0x4C 'L' */ {0x7F,0x40,0x40,0x40,0x40},
    /* 0x4D 'M' */ {0x7F,0x02,0x0C,0x02,0x7F},
    /* 0x4E 'N' */ {0x7F,0x04,0x08,0x10,0x7F},
    /* 0x4F 'O' */ {0x3E,0x41,0x41,0x41,0x3E},
    /* 0x50 'P' */ {0x7F,0x09,0x09,0x09,0x06},
    /* 0x51 'Q' */ {0x3E,0x41,0x51,0x21,0x5E},
    /* 0x52 'R' */ {0x7F,0x09,0x19,0x29,0x46},
    /* 0x53 'S' */ {0x46,0x49,0x49,0x49,0x31},
    /* 0x54 'T' */ {0x01,0x01,0x7F,0x01,0x01},
    /* 0x55 'U' */ {0x3F,0x40,0x40,0x40,0x3F},
    /* 0x56 'V' */ {0x1F,0x20,0x40,0x20,0x1F},
    /* 0x57 'W' */ {0x3F,0x40,0x38,0x40,0x3F},
    /* 0x58 'X' */ {0x63,0x14,0x08,0x14,0x63},
    /* 0x59 'Y' */ {0x07,0x08,0x70,0x08,0x07},
    /* 0x5A 'Z' */ {0x61,0x51,0x49,0x45,0x43},
    /* 0x5B '[' */ {0x00,0x7F,0x41,0x41,0x00},
    /* 0x5C '\' */ {0x02,0x04,0x08,0x10,0x20},
    /* 0x5D ']' */ {0x00,0x41,0x41,0x7F,0x00},
    /* 0x5E '^' */ {0x04,0x02,0x01,0x02,0x04},
    /* 0x5F '_' */ {0x40,0x40,0x40,0x40,0x40},
    /* 0x60 '`' */ {0x00,0x01,0x02,0x04,0x00},
    /* 0x61 'a' */ {0x20,0x54,0x54,0x54,0x78},
    /* 0x62 'b' */ {0x7F,0x48,0x44,0x44,0x38},
    /* 0x63 'c' */ {0x38,0x44,0x44,0x44,0x20},
    /* 0x64 'd' */ {0x38,0x44,0x44,0x48,0x7F},
    /* 0x65 'e' */ {0x38,0x54,0x54,0x54,0x18},
    /* 0x66 'f' */ {0x08,0x7E,0x09,0x01,0x02},
    /* 0x67 'g' */ {0x0C,0x52,0x52,0x52,0x3E},
    /* 0x68 'h' */ {0x7F,0x08,0x04,0x04,0x78},
    /* 0x69 'i' */ {0x00,0x44,0x7D,0x40,0x00},
    /* 0x6A 'j' */ {0x20,0x40,0x44,0x3D,0x00},
    /* 0x6B 'k' */ {0x7F,0x10,0x28,0x44,0x00},
    /* 0x6C 'l' */ {0x00,0x41,0x7F,0x40,0x00},
    /* 0x6D 'm' */ {0x7C,0x04,0x18,0x04,0x78},
    /* 0x6E 'n' */ {0x7C,0x08,0x04,0x04,0x78},
    /* 0x6F 'o' */ {0x38,0x44,0x44,0x44,0x38},
    /* 0x70 'p' */ {0x7C,0x14,0x14,0x14,0x08},
    /* 0x71 'q' */ {0x08,0x14,0x14,0x18,0x7C},
    /* 0x72 'r' */ {0x7C,0x08,0x04,0x04,0x08},
    /* 0x73 's' */ {0x48,0x54,0x54,0x54,0x20},
    /* 0x74 't' */ {0x04,0x3F,0x44,0x40,0x20},
    /* 0x75 'u' */ {0x3C,0x40,0x40,0x20,0x7C},
    /* 0x76 'v' */ {0x1C,0x20,0x40,0x20,0x1C},
    /* 0x77 'w' */ {0x3C,0x40,0x30,0x40,0x3C},
    /* 0x78 'x' */ {0x44,0x28,0x10,0x28,0x44},
    /* 0x79 'y' */ {0x0C,0x50,0x50,0x50,0x3C},
    /* 0x7A 'z' */ {0x44,0x64,0x54,0x4C,0x44},
    /* 0x7B '{' */ {0x00,0x08,0x36,0x41,0x00},
    /* 0x7C '|' */ {0x00,0x00,0x7F,0x00,0x00},
    /* 0x7D '}' */ {0x00,0x41,0x36,0x08,0x00},
    /* 0x7E '~' */ {0x08,0x08,0x2A,0x1C,0x08},
};
#define FONT_FIRST  0x20
#define FONT_LAST   0x7E

/*---------------------------------------------------------------------------
 * 画一个字符 (scale 倍放大)
 *
 * 字符尺寸 = (FONT_W*scale) x (FONT_H*scale); 逐逻辑行把 5 列按位展开成
 * FONT_W*scale 个 RGB565 像素 (大端 2 字节/像素), 再把该逻辑行重复 scale 次
 * 推屏。行缓冲最大 4 倍 = 5*4 像素 = 40 字节。
 *---------------------------------------------------------------------------*/
static void font_draw_char(uint16_t x, uint16_t y, char c,
                           uint16_t fg, uint16_t bg, uint8_t scale)
{
    const uint8_t *glyph;
    uint8_t col, row;
    uint16_t char_w;
    uint8_t  hi_fg = (uint8_t)(fg >> 8), lo_fg = (uint8_t)(fg & 0xFF);
    uint8_t  hi_bg = (uint8_t)(bg >> 8), lo_bg = (uint8_t)(bg & 0xFF);

    if (scale == 0u) return;
    if (scale > FONT_SCALE_MAX) scale = FONT_SCALE_MAX;
    char_w = (uint16_t)(FONT_W * scale);

    if ((uint8_t)c < FONT_FIRST || (uint8_t)c > FONT_LAST) c = ' ';
    glyph = Font5x8[(uint8_t)c - FONT_FIRST];

    for (row = 0; row < FONT_H; row++) {
        uint8_t line[FONT_W * FONT_SCALE_MAX * 2];   /* 最大 4 倍: 20 像素 = 40B */
        uint8_t px = 0;

        for (col = 0; col < FONT_W; col++) {
            uint8_t on = (glyph[col] >> row) & 0x01;
            uint8_t k;
            for (k = 0; k < scale; k++) {
                if (on) { line[px++] = hi_fg; line[px++] = lo_fg; }
                else    { line[px++] = hi_bg; line[px++] = lo_bg; }
            }
        }
        /* 该逻辑行重复 scale 次物理行 */
        {
            uint8_t rep;
            for (rep = 0; rep < scale; rep++) {
                uint16_t yy = (uint16_t)(y + row * scale + rep);
                if (yy >= LCD_HEIGHT) return;
                LCD_SetWindow(x, yy, (uint16_t)(x + char_w - 1u), yy);
                LCD_CS_LOW();
                LCD_DCX_DATA();
                LCD_SendPixels_DMA_NoCS(line, (uint32_t)char_w * 2u);
                LCD_CS_HIGH();
            }
        }
    }
}

/*---------------------------------------------------------------------------
 * 按指定字号画字符串 / 十六进制 (x 超出右边界自动截断, 不换行)
 *---------------------------------------------------------------------------*/
void LCD_ShowString(uint16_t x, uint16_t y, const char *s,
                          uint16_t fg, uint16_t bg, uint8_t scale)
{
    uint16_t char_w;

    if (s == NULL || scale == 0u) return;
    if (scale > FONT_SCALE_MAX) scale = FONT_SCALE_MAX;
    char_w = (uint16_t)(FONT_W * scale);

    while (*s && x <= (LCD_WIDTH - char_w)) {
        font_draw_char(x, y, *s, fg, bg, scale);
        x = (uint16_t)(x + char_w);
        s++;
    }
}



/*---------------------------------------------------------------------------
 * 上电自检页
 *
 * 关键信息 (版本 / 主频 / 外置 Flash JEDEC / DataFlash 自检 / 错误计数 /
 * 启动结果) 直接画屏。
 * 本函数用**静态缓冲**分两次重画, 避免和动画的 line_buf 抢 RAM。
 *
 * df_ok = DataFlash 上电读写自检结果 (1=OK, 0=FAIL; 由 main 调 DF_SelfTest()
 * 得到后传入, 本模块不做擦写)。显示在第 8 行 "DF OK/DF FAIL ERR n"。
 *---------------------------------------------------------------------------*/
#ifndef BOOT_BUILD   /* app-only page (bootloader links display.c too) */
void LCD_ShowBootInfo(uint8_t df_ok)
{
    char     line[26];
    uint32_t jedec = W25_ReadJEDEC_ID();
    uint32_t sn    = SN_Read();
    int      n;
    uint16_t y;

    LCD_Clear(0x0000);

    /* 1.54 英寸 240x240 方形屏, 单像素很小 —— 正文用 3 倍字 (15x24), 行距 25,
     * 末尾两行署名用 2 倍字 (10x16), 行距 18:
     *     8*25 + 2*18 = 236 <= 240  (整页刚好铺满, 不留大片黑边)
     * 所有行都按字符宽度居中, 视觉上是"一页自检卡"而不是左上角一堆小字。 */
    y = 1;

    /* 第 1 行: 版本 —— MAJOR.MINOR.PATCH, **三段都按"≥10 先写十位"拼, 不补前导零**:
     *   MAJOR=4 MINOR=11 PATCH=17 → "CUSO4 V4.11.17" (与发布 tag 一致)
     *
     * ⚠ 三个字段都必须两位安全: 单字符写法 (char)('0' + X) 在 X >= 10 时会拼出
     *   '0'+11 = ';' 这类**可打印字符** —— MINOR=11 时旧写法会显示 "V4.;.17"
     *   (R1-003 的阻断项)。三段各自独立判"是否 >= 10", 与 PATCH 原有的写法同构。
     * ⚠ 取值范围: 三段式版本号每个字段 ∈ 0~99 (各占 1~2 字符, 不补前导零);
     *   最长一行 = 7("CUSO4 V") + 2 + 1 + 2 + 1 + 2 = 15 字符, 加 '\0' 共 16 B,
     *   远小于 line[26] —— 即使将来 MAJOR/MINOR/PATCH 都变成两位数也不会溢出。 */
    n = 0;
    line[n++] = 'C'; line[n++] = 'U'; line[n++] = 'S'; line[n++] = 'O';
    line[n++] = '4'; line[n++] = ' '; line[n++] = 'V';
    if (FW_VERSION_MAJOR >= 10) {
        line[n++] = (char)('0' + ((FW_VERSION_MAJOR / 10) % 10));
    }
    line[n++] = (char)('0' + (FW_VERSION_MAJOR % 10));
    line[n++] = '.';
    if (FW_VERSION_MINOR >= 10) {
        line[n++] = (char)('0' + ((FW_VERSION_MINOR / 10) % 10));
    }
    line[n++] = (char)('0' + (FW_VERSION_MINOR % 10));
    line[n++] = '.';
    if (FW_VERSION_PATCH >= 10) {
        line[n++] = (char)('0' + ((FW_VERSION_PATCH / 10) % 10));
    }
    line[n++] = (char)('0' + (FW_VERSION_PATCH % 10));
    line[n]   = '\0';
    show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
    y = (uint16_t)(y + 25u);

    /* 第 2 行: 主频 (MHz) */
    {
        uint32_t mhz = GetSysClock() / 1000000u;
        n = 0;
        line[n++] = 'C'; line[n++] = 'L'; line[n++] = 'K'; line[n++] = ' ';
        if (mhz >= 100) line[n++] = (char)('0' + (mhz / 100));
        if (mhz >= 10)  line[n++] = (char)('0' + ((mhz / 10) % 10));
        line[n++] = (char)('0' + (mhz % 10));
        line[n++] = 'M'; line[n++] = 'H'; line[n++] = 'Z';
        /* R3-F: HSE 起振失败回退到内部 HSI PLL 48MHz 时, 显示 "FB"。
         * 这一行是现场判断"主频为什么不是 120MHz"的唯一读点。 */
        if (g_sysclk_fallback) {
            line[n++] = ' '; line[n++] = 'F'; line[n++] = 'B';
        }
        line[n]   = '\0';
        show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
        y = (uint16_t)(y + 25u);
    }

    /* 第 3 行: 外置 Flash JEDEC —— 判断 QSPI 接线是否正确就看这一行 */
    n = 0;
    line[n++] = 'F'; line[n++] = 'L'; line[n++] = 'A'; line[n++] = 'S';
    line[n++] = 'H'; line[n++] = ' '; line[n++] = '0'; line[n++] = 'x';
    {
        const char hexd[] = "0123456789ABCDEF";
        int i;
        for (i = 0; i < 8; i++) {
            line[n++] = hexd[(jedec >> ((7 - i) * 4)) & 0x0F];
        }
    }
    line[n] = '\0';
    show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
    y = (uint16_t)(y + 25u);

    /* 第 4 行: 容量 / 故障结论 (单行给出可执行结论, 不再单独占一行提示) */
    if (!g_w25_init_ok) {
        /* R3-F: W25_Init() 的复位/QE 等待超时 —— 外部 Flash 不可用, 但启动
         * 已按"非致命"继续 (屏幕/BLE/IWDG 都在跑)。这行是原因读点,
         * 与 0x2A 的 flash_write_errors 一起构成证据链。 */
        show_centered_scaled(y, "FLASH INIT FAIL", 0xF800, 0x0000, FONT_SCALE_BOOT); /* 红 */
    } else if (jedec == W25_JEDEC_ID_8MB) {
        show_centered_scaled(y, "8MB OK", 0x07E0, 0x0000, FONT_SCALE_BOOT);   /* 绿 */
    } else if (jedec == W25_JEDEC_ID_32MB) {
        /* 32MB = W25Q256JV: 必须已进入 4 字节地址模式 (B7h) 才敢用 >16MB 空间,
         * 这一行同时告诉你 EN4B 是否成功 (失败会退回 8MB 几何) */
        show_centered_scaled(y, (g_flash_cap_code == SN_FLASH_FLAG_32MB) ? "32MB OK"
                                                                        : "32MB EN4B BAD",
                             0x07E0, 0x0000, FONT_SCALE_BOOT);
    } else if (jedec == 0x00000000u || jedec == 0x00FFFFFFu) {
        /* IO 线配错/未接 —— 上一行已经显示 0x00000000, 这里直接给出该查什么 */
        show_centered_scaled(y, "CHECK QSPI IO", 0xF800, 0x0000, FONT_SCALE_BOOT);  /* 红 */
    } else {
        show_centered_scaled(y, "UNKNOWN ID", 0xFFE0, 0x0000, FONT_SCALE_BOOT);     /* 黄 */
    }
    y = (uint16_t)(y + 25u);

    /* 第 5 行: 设备序列号 (固定 8 位十进制, 含前导零 —— 与 BLE 广播名一致) */
    {
        char     sb[9];
        int      k;
        uint32_t d = 10000000u;

        for (k = 0; k < 8; k++) {
            sb[k] = (char)('0' + (uint8_t)((sn / d) % 10u));
            d /= 10u;
        }
        sb[8] = '\0';

        n = 0;
        line[n++] = 'S'; line[n++] = 'N'; line[n++] = ' ';
        for (k = 0; k < 8; k++) {
            line[n++] = sb[k];
        }
        line[n] = '\0';
        show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
        y = (uint16_t)(y + 25u);
    }

    /* 第 6 行: 温度 —— 上板核对 NTC 分压 (147K 上臂) 就看这一行
     * ⚠ 需要调用方先执行 BAT_ADC_Init() (main.c 已把 ADC 初始化提到本页之前) */
    {
        int c = (int)(TEMP_GetCelsius() + 0.5f);

        n = 0;
        line[n++] = 'T'; line[n++] = 'E'; line[n++] = 'M'; line[n++] = 'P';
        line[n++] = '=';
        if (c < 0) { line[n++] = '-'; c = -c; }
        if (c >= 100) line[n++] = (char)('0' + ((c / 100) % 10));
        if (c >= 10)  line[n++] = (char)('0' + ((c / 10) % 10));
        line[n++] = (char)('0' + (c % 10));
        line[n++] = 'C';
        line[n]   = '\0';
        show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
        y = (uint16_t)(y + 25u);
    }

    /* 第 7 行: 电池电压 (两位小数, 10mV 分辨率) */
    {
        uint32_t mv    = BAT_GetVoltage_mV();
        uint32_t whole = mv / 1000u;
        uint32_t frac  = (mv % 1000u) / 10u;

        n = 0;
        line[n++] = 'B'; line[n++] = 'A'; line[n++] = 'T';
        line[n++] = '=';
        line[n++] = (char)('0' + (whole % 10));
        line[n++] = '.';
        line[n++] = (char)('0' + ((frac / 10u) % 10u));
        line[n++] = (char)('0' + (frac % 10u));
        line[n++] = 'V';
        line[n]   = '\0';
        show_centered_scaled(y, line, 0xFFFF, 0x0000, FONT_SCALE_BOOT);
        y = (uint16_t)(y + 25u);
    }

    /* 第 8 行: DataFlash 自检结果 + 错误计数
     *
     * ⚠ 页面 8 行正文已经铺满 (8*25 + 2*18 = 236 <= 240), 再加第 9 行会挤压
     *   页脚/越界, 所以把 DF OK|DF FAIL 与 ERR 合并到同一行。最长串是
     *   "DF FAIL ERR 999" = 15 字符, 仍在 3 倍字的 16 字符行宽内。
     *   DF FAIL 时 errs 必然非零 (df_selftest.c 已计入 flash_verify_errors),
     *   颜色规则仍保持"有任何故障就显红"。 */
    {
        uint32_t errs = g_errors.crc16_errors + g_errors.flash_write_errors +
                        g_errors.flash_verify_errors + g_errors.ble_notify_fails +
                        g_errors.ota_crc32_fails + g_errors.anim_load_fails +
                        g_errors.file_size_rejects + g_errors.seq_gaps +
                        g_errors.hard_faults;
        n = 0;
        line[n++] = 'D'; line[n++] = 'F'; line[n++] = ' ';
        if (df_ok) {
            line[n++] = 'O'; line[n++] = 'K';
        } else {
            line[n++] = 'F'; line[n++] = 'A'; line[n++] = 'I'; line[n++] = 'L';
        }
        line[n++] = ' ';
        line[n++] = 'E'; line[n++] = 'R'; line[n++] = 'R'; line[n++] = ' ';
        if (errs >= 100) line[n++] = (char)('0' + ((errs / 100) % 10));
        if (errs >= 10)  line[n++] = (char)('0' + ((errs / 10) % 10));
        line[n++] = (char)('0' + (errs % 10));
        line[n]   = '\0';
        show_centered_scaled(y, line, (df_ok && errs == 0u) ? 0x07E0 : 0xF800,
                             0x0000, FONT_SCALE_BOOT);
    }

    /* 页脚: 署名与品牌 (2 倍字居中, 固定在页面末尾) */
    show_centered_scaled(203, "MADE BY ASr", 0x8410, 0x0000, FONT_SCALE_DEFAULT);
    show_centered_scaled(221, "FORMLESSLAB PRODUCT", 0x8410, 0x0000, FONT_SCALE_DEFAULT);
}
/*===========================================================================
 * 过温提示页 (大字)
 *
 * 过温关机后背光与画面都是关的 (为了降温), 现场"什么都看不见"。长按 PB4
 * 关机路径会先显示本页 2s 再关机, 告诉用户设备为什么停了。
 * 文案统一用大写 (与消息页风格一致)。
 *===========================================================================*/
void LCD_ShowOverTemp(float celsius)
{
    char line[26];
    int  n = 0;
    int  c = (int)(celsius + 0.5f);

    if (c < 0)   c = 0;          /* 过温时不可能为负, 仅防御 */
    if (c > 999) c = 999;

    LCD_Clear(0x0000);

    show_centered_scaled(40, "OVER TEMP", 0xF800, 0x0000, FONT_SCALE_BANNER);   /* 红 */

    line[n++] = 'T'; line[n++] = 'E'; line[n++] = 'M'; line[n++] = 'P';
    line[n++] = '=';
    if (c >= 100) line[n++] = (char)('0' + ((c / 100) % 10));
    if (c >= 10)  line[n++] = (char)('0' + ((c / 10) % 10));
    line[n++] = (char)('0' + (c % 10));
    line[n++] = 'C';
    line[n]   = '\0';
    show_centered_scaled(96, line, 0xFFFF, 0x0000, FONT_SCALE_BANNER);

    show_centered_scaled(152, "BACKLIGHT OFF", 0xFFE0, 0x0000, FONT_SCALE_BOOT);  /* 黄 */
    show_centered_scaled(184, "COOL DOWN",     0xFFE0, 0x0000, FONT_SCALE_BOOT);
}

/*===========================================================================
 * 充电 / 电源信息页 (V4.1.0; V4.1.2 起改为 4 倍大字)
 *
 * 使用场景 (详见 main.c 的 PWR_EarlyWake / PWR_InfoPageStart):
 *   · 运行态插电/充满/拔电 → 显示 3s 后回到原播放状态;
 *   · 下电态短按           → 显示 2~3s 后回下电;
 *   · 下电态长按但电压不足  → BAT_LOW 2s 后回下电。
 *
 * 字号: 这些是"一眼要看清"的提示, 用 4 倍字 (20x32, 一行 12 字符)。
 *   文案长度都在 12 字符内: CHARGING 8 / CHRG_DONE 9 / PLUG_OUT 8 /
 *   BAT_LOW 7 / POWER OFF 9 / BUSY  WAIT 10 / "100%" 4 ⇒ 不会越界被截断。
 *===========================================================================*/
#define INFO_TITLE_Y   60                      /* 双行页的标题 (4 倍字) */
#define INFO_LINE2_Y   132                     /* 双行页的第二行 (4 倍字) */

/* 把 0~100 写成 "NN%" (含结尾 '\0', 最多 4 字节) —— 只被 LCD_ShowPlugOut 调用 */
static void fmt_percent(char *buf, uint8_t pct)
{
    int n = 0;

    if (pct > 100u) pct = 100u;          /* 防御: 越界值钳到 100% */
    if (pct >= 100u) {
        buf[n++] = '1'; buf[n++] = '0'; buf[n++] = '0';
    } else {
        if (pct >= 10u) buf[n++] = (char)('0' + (pct / 10u));
        buf[n++] = (char)('0' + (pct % 10u));
    }
    buf[n++] = '%';
    buf[n]   = '\0';
}

/* 按字符宽度把字符串居中画在 (y) 行上 (scale 由调用方指定) */
static void show_centered_scaled(uint16_t y, const char *s,
                                 uint16_t fg, uint16_t bg, uint8_t scale)
{
    uint16_t len = 0;
    uint16_t w;
    const char *p = s;

    if (s == NULL || scale == 0u) return;
    if (scale > FONT_SCALE_MAX) scale = FONT_SCALE_MAX;

    while (*p++ != '\0') {
        len++;
    }
    w = (uint16_t)(len * FONT_W * scale);
    LCD_ShowString((w >= LCD_WIDTH) ? 0u : (uint16_t)((LCD_WIDTH - w) / 2u),
                         y, s, fg, bg, scale);
}

/* 充电中 / 已充满: 标题 + 电量进度 (V7.0.5)
 *   充电中 pct 是**电压估算**的电池百分比, 调用方钳在 99% (CV 段端电压先到 4.2V);
 *   充满页固定 100%。标题用 "CHARGE DONE" (11 字符, 4 倍字不越界)。 */
void LCD_ShowChargeInfo(uint8_t done, uint8_t pct)
{
    char line[5];

    LCD_Clear(0x0000);
    show_centered_scaled(INFO_TITLE_Y, done ? "CHARGE DONE" : "CHARGING",
                         done ? 0x07E0 : 0xFFFF, 0x0000, FONT_SCALE_BANNER);
    fmt_percent(line, pct);
    show_centered_scaled(INFO_LINE2_Y, line, 0xFFFF, 0x0000, FONT_SCALE_BANNER);
}

/* 拔出充电器 —— 唯一带百分比的信息页 (此时读到的是真实开路电压) */
void LCD_ShowPlugOut(uint8_t pct)
{
    char line[5];

    LCD_Clear(0x0000);
    show_centered_scaled(INFO_TITLE_Y, "PLUG_OUT", 0xFFE0, 0x0000, FONT_SCALE_BANNER);  /* 黄 */

    fmt_percent(line, pct);
    show_centered_scaled(INFO_LINE2_Y, line, 0xFFFF, 0x0000, FONT_SCALE_BANNER);
}

/* 电量低 —— 下电态短按 / 长按开机但电压不足时显示 */
void LCD_ShowBatLow(void)
{
    LCD_Clear(0x0000);
    show_centered_scaled((uint16_t)((LCD_HEIGHT - FONT_H * FONT_SCALE_BANNER) / 2u),
                         "BAT_LOW", 0xF800, 0x0000, FONT_SCALE_BANNER);   /* 红 */
}

/*---------------------------------------------------------------------------
 * 单行大字提示 (清屏 + 4 倍字居中): POWER OFF / BUSY WAIT 等
 *
 * 与 LCD_ShowChargeInfo 一样, 这里只"画一页"; 停留时间与后续的清屏/关显示
 * 由调用方负责 (关机流程 / 按键长按拒绝流程)。
 *---------------------------------------------------------------------------*/
void LCD_ShowBanner(const char *s, uint16_t fg)
{
    LCD_Clear(0x0000);
    show_centered_scaled((uint16_t)((LCD_HEIGHT - FONT_H * FONT_SCALE_BANNER) / 2u),
                         s, fg, 0x0000, FONT_SCALE_BANNER);
}

/*---------------------------------------------------------------------------
 * [V4.8.31] "NO FILES" page: shown at boot when the external flash has
 * no valid .cu, so an empty device does not sit on a black screen.
 *---------------------------------------------------------------------------*/
void LCD_ShowNoFiles(void)
{
    LCD_Clear(0x0000);
    show_centered_scaled(84u,  "NO FILES", 0xFFFFu, 0x0000u, 4u);
    show_centered_scaled(150u, "SEND .CU", 0x7BEFu, 0x0000u, 2u);
}

/*---------------------------------------------------------------------------
 * [V7.0.0] PAIRING page: shown while the device has no bond and may be
 * claimed by the first phone (headphone-like first-connection claim).
 *---------------------------------------------------------------------------*/
void LCD_ShowPairing(void)
{
    LCD_Clear(0x0000);
    show_centered_scaled(84u,  "PAIRING", 0xFFFFu, 0x0000u, 4u);
    show_centered_scaled(150u, "CONNECT IN APP", 0x7BEFu, 0x0000u, 2u);
}
#endif /* BOOT_BUILD */

/*===========================================================================
 * [BLE] transfer progress page (OTA / .cu download)
 *
 *  +--------------------------------------+
 *  |             CU FILE / OTA            |  label  2x (10x16)  y=32
 *  |                67%                   |  pct    4x (20x32)  y=68
 *  |   [##################........]       |  bar 200x16 (2px frame) y=176
 *  |           DO NOT POWER OFF           |  footer 1x (5x8)    y=214
 *
 * Only Begin() repaints the whole page; Percent() touches the 4-character
 * percentage field plus the bar interior (no LCD_Clear), which keeps the
 * redraw at a few ms while a flash erase / BLE transfer is in flight.
 * The 4-character field is right aligned (' 42%', '100%') so no separate
 * rectangle clear is needed - the glyph background paints over the old
 * digits.
 *===========================================================================*/
#define TR_LABEL_Y      32u
#define TR_PCT_Y        68u
#define TR_FOOT_Y       214u
#define TR_BAR_X        20u
#define TR_BAR_Y        176u
#define TR_BAR_W        200u
#define TR_BAR_H        16u
#define TR_BAR_IX       (TR_BAR_X + 2u)
#define TR_BAR_IY       (TR_BAR_Y + 2u)
#define TR_BAR_IW       (TR_BAR_W - 4u)
#define TR_BAR_IH       (TR_BAR_H - 4u)
#define TR_BG           0x0000u
#define TR_FG           0xFFFFu
#define TR_BAR_ON       0x07E0u
#define TR_FOOT_FG      0xFFE0u

static uint8_t s_tr_page_on = 0u;     /* 1 while the progress page is up */

/* One-colour rectangle through the blocking LCD DMA path (row by row inside
 * a single window, exactly like font_draw_char does per glyph row). */
static void tr_fill_rect(uint16_t x, uint16_t y, uint16_t w, uint16_t h,
                         uint16_t color)
{
    static uint8_t buf[TR_BAR_W * 2u] __attribute__((aligned(4)));
    uint8_t  hi = (uint8_t)(color >> 8);
    uint8_t  lo = (uint8_t)(color & 0xFFu);
    uint16_t i;

    if (w == 0u || h == 0u || w > (uint16_t)TR_BAR_W) { return; }
    if (((uint32_t)x + w) > LCD_WIDTH || ((uint32_t)y + h) > LCD_HEIGHT) {
        return;
    }
    for (i = 0u; i < w; i++) {
        buf[2u * i]      = hi;
        buf[2u * i + 1u] = lo;
    }
    LCD_SetWindow(x, y, (uint16_t)(x + w - 1u), (uint16_t)(y + h - 1u));
    LCD_CS_LOW();
    LCD_DCX_DATA();
    for (i = 0u; i < h; i++) {
        LCD_SendPixels_DMA_NoCS(buf, (uint32_t)w * 2u);
    }
    LCD_CS_HIGH();
}

/* 'NN%' right aligned into a fixed 4-character field */
static void tr_pct_field(char *buf, uint8_t pct)
{
    char    tmp[5];
    uint8_t len = 0u;
    uint8_t pad;
    uint8_t i;

    fmt_percent(tmp, pct);
    while (tmp[len] != '\0') { len++; }
    pad = (uint8_t)(4u - len);
    for (i = 0u; i < pad; i++) { buf[i] = ' '; }
    for (i = 0u; i < len; i++) { buf[pad + i] = tmp[i]; }
    buf[4] = '\0';
}

#ifndef BOOT_BUILD   /* app-only page (bootloader links display.c too) */
void LCD_TransferBegin(const char *label)
{
    LCD_Clear(TR_BG);
    show_centered_scaled(TR_LABEL_Y, (label != NULL) ? label : "TRANS",
                         TR_FG, TR_BG, FONT_SCALE_DEFAULT);
    /* bar frame then empty interior */
    tr_fill_rect(TR_BAR_X, TR_BAR_Y, TR_BAR_W, TR_BAR_H, TR_FG);
    tr_fill_rect(TR_BAR_IX, TR_BAR_IY, TR_BAR_IW, TR_BAR_IH, TR_BG);
    show_centered_scaled(TR_FOOT_Y, "DO NOT POWER OFF", TR_FOOT_FG, TR_BG, 1u);
    s_tr_page_on = 1u;
    LCD_TransferPercent(0u);
}

void LCD_TransferPercent(uint8_t pct)
{
    char     field[5];
    uint16_t w;

    if (s_tr_page_on == 0u) { return; }
    if (pct > 100u) { pct = 100u; }

    tr_pct_field(field, pct);
    show_centered_scaled(TR_PCT_Y, field, TR_FG, TR_BG, FONT_SCALE_BANNER);

    tr_fill_rect(TR_BAR_IX, TR_BAR_IY, TR_BAR_IW, TR_BAR_IH, TR_BG);
    w = (uint16_t)(((uint32_t)TR_BAR_IW * (uint32_t)pct) / 100u);
    if (w != 0u) {
        tr_fill_rect(TR_BAR_IX, TR_BAR_IY, w, TR_BAR_IH, TR_BAR_ON);
    }
}

void LCD_TransferEnd(void)
{
    s_tr_page_on = 0u;
}
#endif /* BOOT_BUILD */

/*===========================================================================
 * 控制项快照的落盘 / 恢复 (V4.11.17 新增; R1-016 的持久化侧)
 *
 * 记录布局、地址与"为什么与 SN 同页"见 config.h 的 CTRL_SNAP_* 说明。
 *
 * ⚠ 写一次快照要**整页擦除** (EEPROM_BLOCK_SIZE = 4096), 而 SN02 记录就住在
 *   同一页的 0x7000 (16B, 到 0x700F 为止) —— 所以顺序必须是
 *   "读出 SN → 擦页 → 写快照 → 写回 SN": 直接擦页会把 SN 抹掉, 那台机器
 *   从此 sn_ok=0 (APP 的设备校验页会报未烧录, 且 SN 只能靠产线重新烧录)。
 *   SN 记录只有 16B, 用栈上缓冲带着走, 代价可忽略。
 *   ⚠ 掉电窗口: 擦页与写回 SN 之间若断电, SN 会丢 (快照保住)。这是"必须擦页"
 *     的固有代价; 把它缩到最小 (两次 EEPROM 调用之间没有延时/等待), 不做
 *     "先备份到另一页再搬" —— 那要多占一页, 而 Data-Flash 只有 32KB。
 *===========================================================================*/
#ifndef BOOT_BUILD   /* app-only: control snapshot persistence */
void LCD_ControlSnapshotLoad(void)
{
    uint8_t rec[CTRL_SNAP_SIZE] __attribute__((aligned(4)));
    uint32_t magic;
    uint8_t  dir, duty, on;

    if (EEPROM_READ(CTRL_SNAP_ADDR, rec, CTRL_SNAP_SIZE) != 0) {
        return;                             /* 读失败: 保持上电默认 (全亮/方向 0) */
    }
    magic = ((uint32_t)rec[0] << 24) | ((uint32_t)rec[1] << 16) |
            ((uint32_t)rec[2] << 8)  | (uint32_t)rec[3];
    if (magic != CTRL_SNAP_MAGIC) {
        return;                             /* 首次上电/未写过: 用默认值, 不报错 */
    }

    /* 三项都做范围校验: Data-Flash 里可能是半写(0xFF)/被工具改过的数据,
     * 越界值直接回默认, 绝不把非法值喂给 MADCTL 或 PWM。 */
    dir  = rec[4];
    duty = rec[5];
    on   = rec[6];

    if (dir > (uint8_t)LCD_DIR_270) dir = (uint8_t)LCD_DIR_0;
    if (duty > BLK_PWM_DUTY_MAX)    duty = BLK_DEFAULT_DUTY;
    on = on ? 1u : 0u;

    lcd_dir     = (LCD_Direction_t)dir;
    lcd_bl_duty = duty;
    lcd_bl_on   = on;

    /* ⚠ 不在这里碰硬件: 本函数在 LCD_Panel_Init() **之前**调用 (main.c), 由
     *   LCD_Panel_Init() 内部按 lcd_dir 下发 MADCTL、按 lcd_bl_duty 配 PWM,
     *   随后调用方再按 LCD_Backlight_GetOn() 决定要不要把背光灭掉。 */
}

/* 变更后静默满 CTRL_PERSIST_SETTLE_MS 才落盘 (合并滑杆拖动产生的连发变更) */
void LCD_ControlPersistProcess(void)
{
    uint8_t rec[CTRL_SNAP_SIZE] __attribute__((aligned(4)));
    uint8_t sn[SN_REC_SIZE] __attribute__((aligned(4)));
    uint32_t magic = CTRL_SNAP_MAGIC;

    if (!ctrl_dirty) return;
    /* 本次上电还没有任何控制项命令 ⇒ 当前值可能只是固件自己的临时改动
     * (过温关背光/信息页点屏), 不许落盘 (见 ctrl_user_dirty 的说明)。 */
    if (!ctrl_user_dirty) return;
    if ((uint32_t)(SYS_GetSysTickCnt() - ctrl_dirty_tick) < SYS_TICKS(CTRL_PERSIST_SETTLE_MS)) {
        return;
    }

    /* 先把 SN02 记录读出来 (16B; 读失败就当"未烧录", 不写回) */
    if (EEPROM_READ(SN_DATA_ADDR, sn, sizeof(sn)) != 0) {
        memset(sn, 0, sizeof(sn));          /* 读不到: 不把它当合法记录写回 */
    }

    memset(rec, 0, sizeof(rec));
    rec[0] = (uint8_t)(magic >> 24);
    rec[1] = (uint8_t)(magic >> 16);
    rec[2] = (uint8_t)(magic >> 8);
    rec[3] = (uint8_t)(magic);
    rec[4] = (uint8_t)lcd_dir;
    rec[5] = lcd_bl_duty;
    rec[6] = lcd_bl_on;

    if (EEPROM_ERASE(CTRL_SNAP_ADDR & ~(uint32_t)(EEPROM_BLOCK_SIZE - 1u),
                     EEPROM_BLOCK_SIZE) != 0) {
        return;                             /* 擦除失败: 保留脏标记, 下轮再试 */
    }
    if (EEPROM_WRITE(CTRL_SNAP_ADDR, rec, CTRL_SNAP_SIZE) != 0) {
        return;
    }
    /* 把 SN02 记录写回原处 (与擦除前的字节完全一致 ⇒ SN 值不变) */
    if ((((uint32_t)sn[0] << 24) | ((uint32_t)sn[1] << 16) |
         ((uint32_t)sn[2] << 8)  | (uint32_t)sn[3]) == SN_MAGIC) {
        (void)EEPROM_WRITE(SN_DATA_ADDR, sn, sizeof(sn));
    }

    /* ⚠ 只清脏标记, **不回退**三项的值: 期间可能又改过 (那时 tick 已刷新,
     *   会再落一次盘), 把"当前值"当成"已落盘值"会让这次修改丢失。 */
    ctrl_dirty = 0;
    /* 落盘成功 ⇒ 当前值已是"用户确认过的档位"; 闸门保持打开, 后续固件自己的
     * 临时改动仍不会置脏 (只有 CtrlSnapshotMarkDirty 会), 所以不会误写。 */
}
#endif /* BOOT_BUILD */
