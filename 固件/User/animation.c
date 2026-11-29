/* [PERF] hot code compiled with -O3; MUST be before all includes so that
 * cu_v3.h (decoder) gets the same optimization level. */
#pragma GCC optimize ("O3")

#include "animation.h"
#include "cu_v3.h"

/* [DIAG] V3 block stage timing (bench build): pass1 = dequant+row transform,
 * pass2 = column transform + pixel output. */
volatile uint32_t g_t_pass1;
volatile uint32_t g_t_pass2;

/* [PERF] async DFM prefetch (implemented in flash_w25q64.c) */
extern int W25_DFM_PrefetchStart(uint32_t addr, uint32_t n);
extern int W25_DFM_PrefetchWait(uint8_t *out, uint32_t skip, uint32_t want);

static void YCbCr_ConvTableInit(void);      /* V3 (kind=4) 解码核心: 表/量化/反变换/逐块解码 */

/*===========================================================================
 * 播放器状态
 *
 * volatile 说明: tick_counter 被 TMR1 中断递减, 主循环读取; anim_state /
 * cur_rec_addr / cu_base_addr / current_rec 由主循环与 BLE 回调 (TMOS 任务)
 * 共同读写, 加 volatile 防止编译器把它们缓存到寄存器里。
 *===========================================================================*/
static CuHeader_t        cu_header;
static volatile uint32_t cu_base_addr  = 0;   /* 第一条记录的绝对地址 (头之后) */
static volatile uint8_t  anim_state    = ANIM_IDLE;
static volatile uint16_t current_rec   = 0;
static volatile uint32_t cur_rec_addr  = 0;   /* 当前记录头地址 */
static volatile uint32_t tick_counter  = 0;   /* 1ms 节拍倒计数 (ISR 递减) */

/* 上一条已真正画到屏上的记录负载地址: 与当前记录相同则跳过重绘 (见 ANIM_Process) */
static uint32_t last_drawn_addr = 0;

/* ANIM_Init() 是否已执行 (早启动分支/信息页在初始化之前读状态的护栏) */
static uint8_t anim_ready = 0;

/* 当前文件是不是 kind=4 (V3 块压缩) —— "一个文件只允许一种帧格式"的播放期门禁:
 * kind=4 不得与 1/2/3 混用, 反之亦然 (与 APP CuFileValidator.kt:180-195 /
 * CuDecoder.kt:479-489 同判据; APP 的编码器保证产物不混用, 这里只可能拦住
 * 手改/云端中转坏文件)。kind=1/2 (FULL/DELTA) 仍算同一族。 */
static uint8_t cu_is_v3 = 0;

AnimStats_t g_anim_stats;

/* [PERF] instrumentation counters (32-bit SysTick ticks) */
volatile uint32_t g_t_read;
volatile uint32_t g_t_decode;
volatile uint32_t g_t_push;
volatile uint32_t g_t_conv;
volatile uint32_t g_t_bfill;   /* declared extern in cu_v3.h */
volatile uint32_t g_t_bidct;
volatile uint32_t g_t_bplane;
volatile uint32_t g_n_block;
volatile uint32_t g_n_dc_blocks;
volatile uint32_t g_n_ac_sum;

/*===========================================================================
 * 帧缓冲 (乒乓双缓冲)
 *
 * 每批 8 行 = 3840B, 便于:
 *   · 摊薄 QSPI 每条命令的固定开销 (60MHz 4 线读 3840B ≈ 128us);
 *   · 与 SPI1 推屏 (30MHz, 3840B ≈ 1024us) 并行: 读下一块挂在写本块期间。
 * ⚠ 两个缓冲区都必须 4 字节对齐 (QSPI DMA 与 SPI DMA 的硬件要求)。
 *===========================================================================*/
#define ANIM_LINES_PER_BATCH  8
#define ANIM_BATCH_BYTES      (ANIM_LINES_PER_BATCH * CU_LINE_BYTES)     /* 3840 */

/* SPI1 DMA 单次上限来自手册 (RB_SPIx_TOTAL_CNT [11:0] ⇒ 4095B, 见 config.h):
 * 本模块所有推屏都按这个粒度走, 一旦有人调大批数, 必须在这里就炸出来 ——
 * LCD_SendPixels_DMA_Start() 对超限只是**静默不启动**, 事后查很难查。
 * (用展开式而不是 ANIM_BATCH_BYTES: 后者含 (uint32_t) 强制转换, #if 不认。) */
#if (ANIM_LINES_PER_BATCH * LCD_WIDTH * LCD_PIXEL_BYTES > LCD_DMA_MAX_BYTES)
#error "ANIM_BATCH_BYTES 超过 SPI1 DMA 单次上限 (LCD_DMA_MAX_BYTES)"
#endif

static uint8_t line_buf[2][ANIM_BATCH_BYTES] __attribute__((aligned(4)));
static uint8_t row_mask[CU_MASK_BYTES];

/*===========================================================================
 * 1ms 节拍 — TMR1 定时模式
 *
 * CH58x 的 TMRn_TimerInit(t) 参数单位是**系统时钟计数**(无预分频),
 * 见 CH58x_timer.h 注释 "定时时间，基于当前系统时钟Tsys" 与
 * CH58x_timer1.c (直接写 R32_TMR1_CNT_END, 无分频)。官方例程也印证:
 *   EXAM/TMR/src/Main.c:  TMR0_TimerInit(FREQ_SYS / 10);  // 100ms
 * 因此 1ms 应传 GetSysClock()/1000 (120MHz → 120000)。
 * 注意不可写成 1000 —— 那会变成 8.33us 中断, 帧延迟全部失效。
 *===========================================================================*/
#define ANIM_TICK_1MS   (GetSysClock() / 1000u)

/* 前置声明: ANIM_Init() 在其定义之前调用它 (本模块内部使用) */
static void ANIM_ResetStats(void);

void ANIM_Init(void)
{
    TMR1_TimerInit(ANIM_TICK_1MS);              /* 1ms @ Fsys */
    TMR1_ITCfg(ENABLE, TMR0_3_IT_CYC_END);      /* 周期结束中断 */
    PFIC_EnableIRQ(TMR1_IRQn);

    anim_state      = ANIM_IDLE;
    cu_base_addr    = 0;
    tick_counter    = 0;
    last_drawn_addr = 0;
    CuV3_TablesInit();          /* V3 tables -> RAM */
#if CU_V3_ASM_SELFTEST
    /* one-shot: assembly pass2 vs C reference, bit-exactness gate */
    CuV3_AsmSelfTest();
#endif
    YCbCr_ConvTableInit();      /* YCbCr tables -> RAM */
    anim_ready      = 1;                        /* 之后 ANIM_IsReady() 才为真 */
    ANIM_ResetStats();
}

uint8_t ANIM_IsReady(void)
{
    return anim_ready;
}

/* 清零播放统计 (仅 CMD 0x2F 上报用; 本模块内部调用) */
static void ANIM_ResetStats(void)
{
    memset(&g_anim_stats, 0, sizeof(g_anim_stats));
}

__INTERRUPT
__HIGH_CODE
void TMR1_IRQHandler(void)
{
    if (TMR1_GetITFlag(TMR0_3_IT_CYC_END)) {
        TMR1_ClearITFlag(TMR0_3_IT_CYC_END);
        if (tick_counter > 0) {
            tick_counter--;
        }
    }
}

/*===========================================================================
 * 记录头 / 行掩码
 *===========================================================================*/
static uint32_t Be32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}

static void RecHeaderRead(uint32_t addr, CuRecord_t *rec)
{
    uint8_t raw[CU_REC_HEADER_SIZE];

    W25_Read(addr, raw, CU_REC_HEADER_SIZE);
    rec->delay_ms = Be32(&raw[0]);
    rec->kind     = raw[4];
    rec->reserved = raw[5];
    rec->data_len = Be32(&raw[6]);      /* u32: 整帧 115200B 装不进 u16 */
}

static uint8_t RowChanged(uint16_t row)
{
    return (uint8_t)((row_mask[row >> 3] >> (row & 7u)) & 1u);
}

/*===========================================================================
 * 读 rows 行并推屏 (调用方负责开窗与 CS)
 *
 * 文件里的行数据是"连续、行优先、每行 480B"的原始 RGB565, 与面板 GRAM 的写入
 * 格式逐字节一致 ⇒ 全程 DMA 搬运, CPU 不碰任何一个像素。
 * 块间乒乓: 读下一块期间推当前块 (读 128us ≪ 写 1024us)。
 *===========================================================================*/
__HIGH_CODE
static void PushRows(uint32_t src_addr, uint16_t rows)
{
    uint16_t nchunk, i;
    uint8_t  cur;

    if (rows == 0) return;

    nchunk = (uint16_t)((rows + ANIM_LINES_PER_BATCH - 1) / ANIM_LINES_PER_BATCH);

    /* 预取第 0 块 */
    {
        uint16_t r0 = (rows > ANIM_LINES_PER_BATCH) ? ANIM_LINES_PER_BATCH : rows;
        W25_ReadDMA_Start(src_addr, line_buf[0], (uint32_t)r0 * CU_LINE_BYTES);
        W25_ReadDMA_Wait();
        g_anim_stats.read_kb += ((uint32_t)r0 * CU_LINE_BYTES) >> 10;
    }

    for (i = 0; i < nchunk; i++) {
        uint16_t start = (uint16_t)(i * ANIM_LINES_PER_BATCH);
        uint16_t cnt   = (uint16_t)(rows - start);
        uint32_t bytes;

        if (cnt > ANIM_LINES_PER_BATCH) cnt = ANIM_LINES_PER_BATCH;
        bytes = (uint32_t)cnt * CU_LINE_BYTES;
        cur   = (uint8_t)(i & 1u);

        /* 先把下一块读挂上去, 它在本块推屏期间完成 */
        if ((uint32_t)(i + 1u) < nchunk) {
            uint16_t nstart = (uint16_t)((i + 1u) * ANIM_LINES_PER_BATCH);
            uint16_t ncnt   = (uint16_t)(rows - nstart);
            uint32_t nbytes;

            if (ncnt > ANIM_LINES_PER_BATCH) ncnt = ANIM_LINES_PER_BATCH;
            nbytes = (uint32_t)ncnt * CU_LINE_BYTES;

            W25_ReadDMA_Start(src_addr + (uint32_t)nstart * CU_LINE_BYTES,
                              line_buf[1u - cur], nbytes);
            g_anim_stats.read_kb += nbytes >> 10;
        }

        LCD_SendPixels_DMA_Start(line_buf[cur], bytes);
        LCD_SendPixels_DMA_Wait();
        g_anim_stats.write_kb += bytes >> 10;

        if ((uint32_t)(i + 1u) < nchunk) {
            W25_ReadDMA_Wait();
        }
    }
}

/*===========================================================================
 * 整帧 (FULL) / 增量 (DELTA) 绘制
 *===========================================================================*/
__HIGH_CODE
static void DrawFullFrame(uint32_t payload_addr)
{
    LCD_SetWindow(0, 0, LCD_WIDTH - 1, LCD_HEIGHT - 1);
    LCD_CS_LOW();
    LCD_DCX_DATA();
    PushRows(payload_addr, LCD_HEIGHT);
    LCD_CS_HIGH();
}

/* 绘制一条 DELTA 记录 (行掩码 + 变化行数据)
 * 返回 0 = 已按掩码推屏; 非 0 = data_len 与掩码不符 (坏文件), 未推屏 */
__HIGH_CODE
static uint8_t DrawDeltaFrame(uint32_t payload_addr, uint32_t data_len)
{
    uint32_t src = payload_addr + CU_MASK_BYTES;
    uint16_t changed = 0;
    uint16_t r, rows, start;

    W25_Read(payload_addr, row_mask, CU_MASK_BYTES);
    g_anim_stats.read_kb += CU_MASK_BYTES >> 10;

    /* 一致性校验: data_len 必须等于 掩码 + 变化行×480 (拦住坏文件) */
    for (r = 0; r < LCD_HEIGHT; r++) {
        if (RowChanged(r)) changed++;
    }
    if (data_len != (uint32_t)CU_MASK_BYTES + (uint32_t)changed * CU_LINE_BYTES) {
        g_errors.anim_load_fails++;
        return 1;
    }
    g_anim_stats.skipped_rows += (uint32_t)(LCD_HEIGHT - changed);

    /* 按"连续变化行段"开窗推屏; 未变化的行一个字节都不读不写 */
    r = 0;
    while (r < LCD_HEIGHT) {
        while (r < LCD_HEIGHT && !RowChanged(r)) r++;
        if (r >= LCD_HEIGHT) break;

        start = r;
        while (r < LCD_HEIGHT && RowChanged(r)) r++;
        rows = (uint16_t)(r - start);

        LCD_SetWindow(0, start, LCD_WIDTH - 1, (uint16_t)(r - 1));
        LCD_CS_LOW();
        LCD_DCX_DATA();
        PushRows(src, rows);
        LCD_CS_HIGH();

        src += (uint32_t)rows * CU_LINE_BYTES;
    }
    return 0;
}

/*===========================================================================
 * YCbCr 4:2:0 全帧 (kind=3, V4.5.0)
 *
 * 转换必须是**整数定点**且与 APP 侧预览解码逐位一致 —— 否则"手机预览所见"
 * 与"设备所播"会有色差, 而这一页的全部价值就在于"所见即所播"。
 * 系数按 ×65536 定点: 1.40200→91881, 0.34414→22554, 0.71414→46802, 1.77200→116130
 * (BT.601, full range)。
 *===========================================================================*/
__HIGH_CODE
static uint16_t YCbCr_ToRgb565(uint8_t y, int32_t cb, int32_t cr)
{
    int32_t d = cb - 128;
    int32_t e = cr - 128;
    int32_t r = (int32_t)y + ((91881 * e) >> 16);
    int32_t g = (int32_t)y - ((22554 * d + 46802 * e) >> 16);
    int32_t b = (int32_t)y + ((116130 * d) >> 16);

    if (r < 0) r = 0; else if (r > 255) r = 255;
    if (g < 0) g = 0; else if (g > 255) g = 255;
    if (b < 0) b = 0; else if (b > 255) b = 255;

    return (uint16_t)(((uint16_t)(r >> 3) << 11) | ((uint16_t)(g >> 2) << 5) | (uint16_t)(b >> 3));
}

/* 一行 Y + 对应色度行 → 480B 大端 RGB565 行缓冲 (色度横向最近邻 2 倍重复) */
/* [PERF] precomputed RGB565 big-endian contribution tables.
 * Table index = (Y + delta) + 256, delta = fixed-point chroma offset (>>16).
 *   r5 = clamp(i-256) >> 3, g6 = clamp(i-256) >> 2, b5 = clamp(i-256) >> 3
 *   s_cR[i] = r5 << 3
 *   s_cG[i] = ((g6 & 7) << 13) | (g6 >> 3)
 *   s_cB[i] = b5 << 8
 * be565 = s_cR[iR] | s_cG[iG] | s_cB[iB]   (already byte-swapped for ST7789)
 * This removes per-pixel clamp + shift + byte-swap instructions. */
static uint16_t s_cR[1024];
static uint16_t s_cG[1024];
static uint16_t s_cB[1024];
static int16_t  s_dR[256];      /* (91881 * (cr-128)) >> 16 */
static int16_t  s_dB[256];      /* (116130 * (cb-128)) >> 16 */
static int32_t  s_tblGD[256];   /* 22554 * (cb-128) */
static int32_t  s_tblGE[256];   /* 46802 * (cr-128) */
static uint8_t  s_conv_ready;

static inline int32_t ycbcr_clamp255(int32_t v)
{
    if (v < 0) { return 0; }
    if (v > 255) { return 255; }
    return v;
}


__HIGH_CODE
static void YCbCr_ConvTableInit(void)
{
    uint16_t i;

    if (s_conv_ready != 0u) { return; }

    for (i = 0u; i < 256u; i++) {
        int32_t v = (int32_t)i - 128;
        s_dR[i]  = (int16_t)((91881 * v) >> 16);
        s_dB[i]  = (int16_t)((116130 * v) >> 16);
        s_tblGD[i] = 22554 * v;
        s_tblGE[i] = 46802 * v;
    }

    for (i = 0u; i < 1024u; i++) {
        int32_t c = ycbcr_clamp255((int32_t)i - 256);
        uint16_t r5 = (uint16_t)((uint32_t)c >> 3);
        uint16_t g6 = (uint16_t)((uint32_t)c >> 2);
        uint16_t b5 = (uint16_t)((uint32_t)c >> 3);

        s_cR[i] = (uint16_t)(r5 << 3);
        s_cG[i] = (uint16_t)((uint16_t)((g6 & 7u) << 13) | (uint16_t)(g6 >> 3));
        s_cB[i] = (uint16_t)(b5 << 8);
    }
    s_conv_ready = 1u;
}

__HIGH_CODE
static void YCbCr420_ToRgb565Line(const uint8_t *y_line, const uint8_t *cb_line,
                                  const uint8_t *cr_line, uint8_t *out)
{
    uint16_t x;

    for (x = 0u; x < LCD_WIDTH; x = (uint16_t)(x + 2u)) {
        uint8_t d = cb_line[x >> 1];
        uint8_t e = cr_line[x >> 1];
        int32_t dr = (int32_t)s_dR[e];
        int32_t dg = (s_tblGD[d] + s_tblGE[e]) >> 16;
        int32_t db = (int32_t)s_dB[d];
        int32_t yv0 = (int32_t)y_line[x];
        int32_t yv1 = (int32_t)y_line[x + 1u];
        uint16_t be0 = (uint16_t)(s_cR[(uint16_t)(yv0 + dr + 256)] |
                                  s_cG[(uint16_t)(yv0 - dg + 256)] |
                                  s_cB[(uint16_t)(yv0 + db + 256)]);
        uint16_t be1 = (uint16_t)(s_cR[(uint16_t)(yv1 + dr + 256)] |
                                  s_cG[(uint16_t)(yv1 - dg + 256)] |
                                  s_cB[(uint16_t)(yv1 + db + 256)]);

        *(volatile uint16_t *)(void *)(out + x * 2)        = be0;
        *(volatile uint16_t *)(void *)(out + (x + 1u) * 2) = be1;
    }
}

/* 绘制一条 4:2:0 全帧记录。返回 0 = 已推屏; 非 0 = 坏记录 (调用方停播)。
 * 自包含: 不依赖前一帧内容。色度两行共用一行, 读到即缓存复用。 */
__HIGH_CODE
static uint8_t DrawYCbCr420Frame(uint32_t payload_addr, uint32_t data_len)
{
    uint32_t y_addr, cb_addr, cr_addr;
    static uint8_t cb_line[CU_CHROMA_WIDTH];
    static uint8_t cr_line[CU_CHROMA_WIDTH];
    uint8_t  sub = 0;
    uint16_t y;
    uint16_t cb_row = 0xFFFFu, cr_row = 0xFFFFu;

    if (data_len != CU_YCBCR420_SIZE) {
        g_errors.anim_load_fails++;
        return 1;
    }
    W25_Read(payload_addr, &sub, 1);
    if (sub != CU_YCBCR_SUB_420) {
        /* 子格式不认识 (例如规划中的 WHT 压缩帧): 明确拒绝, 而不是画出花屏 */
        g_errors.anim_load_fails++;
        return 2;
    }

    y_addr  = payload_addr + 1u;
    cb_addr = y_addr + CU_Y_BYTES;
    cr_addr = cb_addr + CU_CHROMA_BYTES;

    LCD_SetWindow(0, 0, LCD_WIDTH - 1, LCD_HEIGHT - 1);
    LCD_CS_LOW();
    LCD_DCX_DATA();

    for (y = 0; y < LCD_HEIGHT; y++) {
        uint16_t cy = (uint16_t)(y >> 1);

        W25_Read(y_addr + (uint32_t)y * LCD_WIDTH, line_buf[0], LCD_WIDTH);
        if (cy != cb_row) {
            W25_Read(cb_addr + (uint32_t)cy * CU_CHROMA_WIDTH, cb_line, CU_CHROMA_WIDTH);
            cb_row = cy;
        }
        if (cy != cr_row) {
            W25_Read(cr_addr + (uint32_t)cy * CU_CHROMA_WIDTH, cr_line, CU_CHROMA_WIDTH);
            cr_row = cy;
        }
        YCbCr420_ToRgb565Line(line_buf[0], cb_line, cr_line, line_buf[1]);

        LCD_SendPixels_DMA_Start(line_buf[1], CU_LINE_BYTES);
        LCD_SendPixels_DMA_Wait();

        g_anim_stats.read_kb  += (uint32_t)(LCD_WIDTH + 2u * CU_CHROMA_WIDTH) >> 10;
        g_anim_stats.write_kb += CU_LINE_BYTES >> 10;
    }

    LCD_CS_HIGH();
    return 0;
}

/*===========================================================================
 * V3 块压缩全帧 (kind=4, V4.11.17)
 *
 * 位流契约、几何、电平量程与逐块解码在 cu_v3.h (唯一依据 = 当前 APP 的
 * util/CuBlockCodec.kt / CuDct.kt / CuV3Quant.kt; 规范文档 §2.6 示例已过时)。
 * 本段只负责三件事:
 *   ① 从外置 Flash **顺序流式**取位流 (payload 可达数十 KB, 不能整份进 RAM);
 *   ② 把块解码结果落进跨帧保留的 Y/Cb/Cr 三平面;
 *   ③ 按"脏行连续段"开窗推屏 —— 未置位块对应的行**一个字节都不推** (同 DELTA)。
 *
 * ⚠ 为什么必须保留三平面 (86.4KB RAM):
 *   P 帧的语义是"只更新掩码置位的块, 未置位块**沿用上一帧**"
 *   (CuBlockCodec.kt:757-794 的 decodeInto 就是这么写的: 未置位块 continue,
 *    平面里留着上一帧的值)。固件要复现同一画面, 就必须和 APP 一样持有这份参考
 *   状态 (APP 侧是 planeY/planeCb/planeCr, CuDecoder.kt:219-227)。
 *   任何"省掉这份缓冲"的做法都要重放自上一个 I 帧起的全部 P 帧 (GOP=60, 代价 ×60),
 *   在 50ms 的帧预算里不可能 —— 因此这是**最小**的精确表示 (8bit 平面无法再压)。
 *   它不参与 DMA (只有 line_buf 走 DMA), 所以没有对齐/地址范围约束。
 *===========================================================================*/

/* P 帧的参考状态 (与 APP 的三平面一一对应) */
static uint8_t v3_y[CU_Y_BYTES];
static uint8_t v3_cb[CU_CHROMA_BYTES];
static uint8_t v3_cr[CU_CHROMA_BYTES];
static uint8_t v3_ref_valid = 0;         /* 上面三平面是否已有可用参考帧 */

static uint8_t v3_mask[CU_V3_MASK_BYTES];   /* 本帧块掩码 (从 payload 拷出) */
static uint8_t v3_dirty[CU_MASK_BYTES];     /* 本帧"哪些像素行被改过" (240 bit) */

/* 块记录最多 3 + 2×63 = 129B: 先在流缓冲里定位, 再拷到这块对齐的暂存区解码 */
#define V3_BLOCK_REC_MAX  (3u + 2u * CU_V3_MAX_AC)
static uint8_t v3_blk[V3_BLOCK_REC_MAX];

/* 顺序流读取缓冲 (一次 W25_Read 的粒度; 逐块读 1B/2B 的 QSPI 命令开销太大) */
#define V3_RD_BUF_SIZE    2048
static uint8_t v3_rd_buf[V3_RD_BUF_SIZE] __attribute__((aligned(4)));

typedef struct {
    uint32_t next;      /* 下一个未读的 Flash 地址 */
    uint32_t end;       /* payload 末地址 (不含) */
    uint16_t len;       /* 缓冲内有效字节数 */
    uint16_t pos;       /* 已消费字节数 */
} V3Reader_t;

/* 保证缓冲内至少 need 字节可读 (need <= V3_RD_BUF_SIZE)。
 * 返回 0 = payload 提前结束 (坏记录), 1 = 可读。 */
__HIGH_CODE
#define V3_PF_CHUNK 1024u
static volatile uint8_t s_v3_pf_active = 0u;
static uint16_t s_v3_pf_skip = 0u;      /* 0/1: odd payload address alignment */
static uint16_t s_v3_pf_want = 0u;

/* [PERF] pipeline: start a prefetch for the next stream bytes (never beyond
 * payload end). The QSPI DMA then runs in the background while the CPU decodes
 * the data already in v3_rd_buf. */
__HIGH_CODE
static uint8_t V3_PrefetchNext(V3Reader_t *rd)
{
    uint32_t n;
    uint32_t skip;
    uint32_t addr;

    if (s_v3_pf_active != 0u) { return 1; }
    if (rd->next >= rd->end) { return 1; }

    /* DFM read pairing is aligned to even flash addresses; at an odd start the
     * interleaved stream is shifted by one byte, so read one pair earlier and
     * skip its first byte (same rule as W25_Read). */
    skip = rd->next & 1u;
    addr = rd->next - skip;
    n = rd->end - rd->next;
    if (n > (uint32_t)(V3_PF_CHUNK - skip)) { n = V3_PF_CHUNK - skip; }
    if (W25_DFM_PrefetchStart(addr, n + skip) != 1) { return 0; }
    s_v3_pf_skip = (uint16_t)skip;
    s_v3_pf_want = (uint16_t)n;
    s_v3_pf_active = 1u;
    return 1;
}

__HIGH_CODE
static uint8_t V3_StreamFill(V3Reader_t *rd, uint16_t need)
{
    uint16_t rem = (uint16_t)(rd->len - rd->pos);

    if (rem >= need) {
        return 1;
    }
    if (rem > 0u && rd->pos > 0u) {
        memmove(v3_rd_buf, &v3_rd_buf[rd->pos], rem);   /* remaining bytes to buffer head */
    }
    rd->len = rem;
    rd->pos = 0;

    if (s_v3_pf_active == 0u) {
        if (!V3_PrefetchNext(rd)) { return 0; }
        if (s_v3_pf_active == 0u) { return 0; }         /* no bytes left */
    }

    while (rd->len < need) {
        int k;
        uint32_t tr_ = SYS_GetSysTickCnt();

        k = W25_DFM_PrefetchWait(&v3_rd_buf[rd->len], (uint32_t)s_v3_pf_skip,
                                 (uint32_t)s_v3_pf_want);
        g_t_read += (SYS_GetSysTickCnt() - tr_);
        if (k <= 0) { return 0; }

        rd->next += (uint32_t)k;
        rd->len   = (uint16_t)(rd->len + (uint16_t)k);
        s_v3_pf_active = 0u;
        g_anim_stats.read_kb += (uint32_t)k >> 10;

        /* immediately start the next transfer to keep DMA busy during decode */
        if (V3_PrefetchNext(rd) == 0u) { return 0; }
    }
    return 1;
}

__HIGH_CODE
static uint8_t V3_RowDirty(uint16_t row)
{
    return (uint8_t)((v3_dirty[row >> 3] >> (row & 7u)) & 1u);
}

/* 一条 kind=4 记录的完整解码 (校验 + 逐块落平面 + 置脏行)。
 * 返回 0 = 成功; 非 0 = 位流不合法 ⇒ 调用方停播 (与其它 kind 的坏记录同一处理)。 */
__HIGH_CODE

static uint8_t V3_DecodeRecord(uint32_t payload_addr, uint32_t data_len)
{
    V3Reader_t   rd;
    CuV3Header_t hdr;
    uint16_t     k;
    uint8_t      i;

    if (data_len < CU_V3_MIN_PAYLOAD) {
        return 1;
    }
    rd.next = payload_addr;
    rd.end  = payload_addr + data_len;
    rd.len  = 0;
    rd.pos  = 0;
    if (!V3_StreamFill(&rd, CU_V3_MIN_PAYLOAD)) {
        return 1;
    }

    /* 帧头 + 块掩码 (179B): 校验后把掩码拷出来 (后续填充会覆盖流缓冲) */
    if (CuV3_ParseHeader(v3_rd_buf, &hdr) != 0) {
        return 1;
    }
    memcpy(v3_mask, &v3_rd_buf[CU_V3_HEADER_SIZE], CU_V3_MASK_BYTES);
    rd.pos = CU_V3_MIN_PAYLOAD;

    /* P 帧必须有参考帧: 没有就是坏文件 (合法文件的首条一定是 I 帧, 见 ANIM_LoadFile) */
    if (hdr.is_i == 0u && v3_ref_valid == 0u) {
        return 1;
    }
    /* I 帧掩码必须 1350 位全置位 (与 APP parse 同判据); 末字节只用低 6 位 */
    if (hdr.is_i != 0u) {
        for (i = 0u; i < CU_V3_MASK_BYTES; i++) {
            uint8_t want = (i == (CU_V3_MASK_BYTES - 1u)) ? (uint8_t)CU_V3_MASK_LAST_KEEP : 0xFFu;
            if (v3_mask[i] != want) {
                return 1;
            }
        }
    }

    CuV3_BuildStepTab(&hdr);

#if defined(V3_STAGE_TIMING) && (V3_STAGE_TIMING != 0)
    { uint32_t v3_tk0 = SYS_GetSysTickCnt();
#endif
    /* [PERF] block geometry without hardware division: k runs 0..1349 in
     * order, so the luma 30x30 and chroma (15+15)x30 block cursors can be
     * advanced incrementally instead of computing k/30, k%30 and (k-900)%30
     * and calling the geometry helpers for every block (~220 cycles/block).
     * Dirty rows are stored as whole bytes: a luma block covers pixel rows
     * 8r..8r+7 (= dirty byte r) and a chroma block covers 16r..16r+15
     * (= dirty bytes 2r and 2r+1) - exactly the same bits as before. */
    {
        uint16_t bx = 0u, by = 0u;          /* luma block col / row   */
        uint16_t cx = 0u, cy = 0u;          /* chroma block col / row */

        for (k = 0u; k < CU_V3_BLOCK_COUNT; k++) {
            uint8_t  tag, n_ac;
            uint8_t  plane;
            uint8_t  ndirty;
            uint16_t need;
            uint16_t dbyte;
            uint32_t boff;

            if (((v3_mask[k >> 3] >> (k & 7u)) & 1u) == 0u) {
                if (k < CU_V3_LUMA_BLOCKS) {
                    if (++bx == CU_V3_BLOCKS_PER_SIDE) { bx = 0u; by++; }
                } else {
                    if (++cx == CU_V3_BLOCKS_PER_SIDE) { cx = 0u; cy++; }
                }
                continue;
            }
            if (k < CU_V3_LUMA_BLOCKS) {
                plane  = 0u;
                ndirty = 1u;
                dbyte  = by;
                boff   = (uint32_t)by * (uint32_t)(8u * LCD_WIDTH) +
                         (uint32_t)bx * 8u;
                if (++bx == CU_V3_BLOCKS_PER_SIDE) { bx = 0u; by++; }
            } else {
                uint16_t ci = (cx < 15u) ? cx : (uint16_t)(cx - 15u);

                plane  = (cx < 15u) ? 1u : 2u;
                ndirty = 2u;
                dbyte  = (uint16_t)(2u * cy);
                boff   = (uint32_t)cy * (uint32_t)(8u * CU_CHROMA_WIDTH) +
                         (uint32_t)ci * 8u;
                if (++cx == CU_V3_BLOCKS_PER_SIDE) { cx = 0u; cy++; }
            }
            if (!V3_StreamFill(&rd, 3u)) {
                return 1;
            }
            tag  = v3_rd_buf[rd.pos];
            n_ac = (uint8_t)(tag & CU_V3_MAX_AC);
            need = (uint16_t)(3u + 2u * n_ac);
            if (!V3_StreamFill(&rd, need)) {
                return 1;
            }
            /* [PERF] DECODE IN PLACE: the record bytes are stable in the
             * stream buffer until the next V3_StreamFill(), so hand the
             * decoder a pointer instead of copying (the byte-wise libc
             * memcpy cost ~= 115 cycles per block). rd.pos is advanced
             * only after the block has been decoded. */
            if (CuV3_DecodeBlockInto(&v3_rd_buf[rd.pos],
                                     (uint8_t)(tag >> 6), plane, boff,
                                     v3_y, v3_cb, v3_cr) != 0) {
                return 1;
            }
            rd.pos = (uint16_t)(rd.pos + need);
            v3_dirty[dbyte] = (uint8_t)0xFFu;
            if (ndirty == 2u) {
                v3_dirty[(uint16_t)(dbyte + 1u)] = (uint8_t)0xFFu;
            }
            g_n_block++;
        }
    }
#if defined(V3_STAGE_TIMING) && (V3_STAGE_TIMING != 0)
    g_t_bplane += (SYS_GetSysTickCnt() - v3_tk0); }
#endif

    /* 必须**恰好**用完 payload (多一字节残料也是畸形, 与 APP parse 同判据) */
    if (rd.next != rd.end || rd.pos != rd.len) {
        return 1;
    }
    if (hdr.is_i != 0u) {
        v3_ref_valid = 1;
    }
    return 0;
}

/* 把 [y0, y0+rows) 这些行从三平面转成 RGB565 写进 out。
 * ⚠ 复用 kind=3 的那一份定点转换 (YCbCr420_ToRgb565Line) —— 不得另写第二份,
 *   否则手机预览 (CuDecoder.planesToRgb565) 与设备屏会色差。 */
/* [PERF] 4:2:0: two consecutive luma rows share the same chroma samples,
 * so compute the three deltas once and convert 4 pixels per chroma sample. */
__HIGH_CODE
static void YCbCr420_ToRgb565Rows2(uint16_t y, uint8_t *out0, uint8_t *out1)
{
    const uint8_t *y0 = &v3_y[(uint32_t)y * LCD_WIDTH];
    const uint8_t *y1 = y0 + LCD_WIDTH;
    const uint8_t *cb = &v3_cb[(uint32_t)(y >> 1) * CU_CHROMA_WIDTH];
    const uint8_t *cr = &v3_cr[(uint32_t)(y >> 1) * CU_CHROMA_WIDTH];
    uint16_t x;

    for (x = 0u; x < LCD_WIDTH; x = (uint16_t)(x + 2u)) {
        uint8_t d = cb[x >> 1];
        uint8_t e = cr[x >> 1];
        int32_t dr = (int32_t)s_dR[e];
        int32_t dg = (s_tblGD[d] + s_tblGE[e]) >> 16;
        int32_t db = (int32_t)s_dB[d];
        int32_t yv;
        uint16_t be0, be1, be2, be3;

        yv = (int32_t)y0[x];
        be0 = (uint16_t)(s_cR[(uint16_t)(yv + dr + 256)] |
                         s_cG[(uint16_t)(yv - dg + 256)] |
                         s_cB[(uint16_t)(yv + db + 256)]);
        yv = (int32_t)y0[x + 1u];
        be1 = (uint16_t)(s_cR[(uint16_t)(yv + dr + 256)] |
                         s_cG[(uint16_t)(yv - dg + 256)] |
                         s_cB[(uint16_t)(yv + db + 256)]);
        yv = (int32_t)y1[x];
        be2 = (uint16_t)(s_cR[(uint16_t)(yv + dr + 256)] |
                         s_cG[(uint16_t)(yv - dg + 256)] |
                         s_cB[(uint16_t)(yv + db + 256)]);
        yv = (int32_t)y1[x + 1u];
        be3 = (uint16_t)(s_cR[(uint16_t)(yv + dr + 256)] |
                         s_cG[(uint16_t)(yv - dg + 256)] |
                         s_cB[(uint16_t)(yv + db + 256)]);

        *(volatile uint32_t *)(void *)(out0 + x * 2) =
            (uint32_t)be0 | ((uint32_t)be1 << 16);
        *(volatile uint32_t *)(void *)(out1 + x * 2) =
            (uint32_t)be2 | ((uint32_t)be3 << 16);
    }
}

__HIGH_CODE
static void V3_ConvertRows(uint16_t y0, uint16_t rows, uint8_t *out)
{
    uint16_t r;

    r = 0u;
    while (r < rows) {
        uint16_t y = (uint16_t)(y0 + r);

        if (((y & 1u) == 0u) && ((uint16_t)(rows - r) >= 2u)) {
            YCbCr420_ToRgb565Rows2(y, out + (uint32_t)r * CU_LINE_BYTES,
                                   out + (uint32_t)(r + 1u) * CU_LINE_BYTES);
            r = (uint16_t)(r + 2u);
        } else {
            YCbCr420_ToRgb565Line(&v3_y[(uint32_t)y * LCD_WIDTH],
                                  &v3_cb[(uint32_t)(y >> 1) * CU_CHROMA_WIDTH],
                                  &v3_cr[(uint32_t)(y >> 1) * CU_CHROMA_WIDTH],
                                  out + (uint32_t)r * CU_LINE_BYTES);
            r++;
        }
    }
}

/* 推 [y0, y0+rows) 行 (调用方已开窗 + 拉低 CS + DCX=DATA)。
 * 与 PushRows 同一套乒乓思路: 推本批期间把下一批**转**出来 (转换 ~10ms/整帧,
 * 与 SPI 推屏 34.5ms/整帧 重叠, 否则 20FPS 的 50ms 槽位会被串行耗时吃掉)。 */
__HIGH_CODE
static void V3_PushRows(uint16_t y0, uint16_t rows)
{
    uint16_t nchunk, i, first;
    uint32_t tp_ = SYS_GetSysTickCnt();

    if (rows == 0u) {
        return;
    }
    nchunk = (uint16_t)((rows + ANIM_LINES_PER_BATCH - 1u) / ANIM_LINES_PER_BATCH);

    first = (rows > ANIM_LINES_PER_BATCH) ? (uint16_t)ANIM_LINES_PER_BATCH : rows;
    {
        uint32_t tc_ = SYS_GetSysTickCnt();
        V3_ConvertRows(y0, first, line_buf[0]);
        g_t_conv += (SYS_GetSysTickCnt() - tc_);
    }

    for (i = 0u; i < nchunk; i++) {
        uint16_t start = (uint16_t)(i * ANIM_LINES_PER_BATCH);
        uint16_t cnt   = (uint16_t)(rows - start);
        uint32_t bytes;
        uint8_t  cur;

        if (cnt > ANIM_LINES_PER_BATCH) {
            cnt = (uint16_t)ANIM_LINES_PER_BATCH;
        }
        bytes = (uint32_t)cnt * CU_LINE_BYTES;
        cur   = (uint8_t)(i & 1u);

        LCD_SendPixels_DMA_Start(line_buf[cur], bytes);
        if ((uint32_t)(i + 1u) < nchunk) {
            uint16_t nstart = (uint16_t)((i + 1u) * ANIM_LINES_PER_BATCH);
            uint16_t ncnt   = (uint16_t)(rows - nstart);

            if (ncnt > ANIM_LINES_PER_BATCH) {
                ncnt = (uint16_t)ANIM_LINES_PER_BATCH;
            }
            {
                uint32_t tc2_ = SYS_GetSysTickCnt();
                V3_ConvertRows((uint16_t)(y0 + nstart), ncnt, line_buf[1u - cur]);
                g_t_conv += (SYS_GetSysTickCnt() - tc2_);
            }
        }
        LCD_SendPixels_DMA_Wait();
        g_anim_stats.write_kb += bytes >> 10;
    }
    g_t_push += (SYS_GetSysTickCnt() - tp_);
}

/* 解码 + 推屏一条 kind=4 记录。返回 0 = 已按脏行推屏; 非 0 = 坏记录 (调用方停播)。 */
__HIGH_CODE
static uint8_t V3_DrawFrame(uint32_t payload_addr, uint32_t data_len)
{
    uint16_t y = 0u;
    uint32_t pushed = 0u;

    memset(v3_dirty, 0, sizeof(v3_dirty));
    {
        uint32_t td_ = SYS_GetSysTickCnt();
        uint8_t  drc_ = V3_DecodeRecord(payload_addr, data_len);
        g_t_decode += (SYS_GetSysTickCnt() - td_);
        if (drc_ != 0u) {
            g_errors.anim_load_fails++;
            return 1;
        }
    }

    /* 按"连续脏行段"开窗推屏 (与 DrawDeltaFrame 同一套做法):
     * 未置位块对应的行在屏上还是上一帧的内容 —— 正是 P 帧要的语义 ⇒ 不推。 */
    while (y < LCD_HEIGHT) {
        uint16_t start;

        while (y < LCD_HEIGHT && !V3_RowDirty(y)) {
            y++;
        }
        if (y >= LCD_HEIGHT) {
            break;
        }
        start = y;
        while (y < LCD_HEIGHT && V3_RowDirty(y)) {
            y++;
        }

        LCD_SetWindow(0, start, LCD_WIDTH - 1, (uint16_t)(y - 1u));
        LCD_CS_LOW();
        LCD_DCX_DATA();
        V3_PushRows(start, (uint16_t)(y - start));
        LCD_CS_HIGH();

        pushed += (uint32_t)(y - start);
    }
    g_anim_stats.skipped_rows += (uint32_t)LCD_HEIGHT - pushed;
    return 0;
}

/*===========================================================================
 * 文件头 flags 编码画像校验 (V4.11.17, 对应 R1-009)
 *
 * 背景:  [10..11] flags 在固件侧原本"只写不读" —— 赋值给 cu_header.flags 之后
 *   全工程没有第二个读取点; 而 APP 从 V4.9.0 起把它当**强制字段**:
 *   CuFileValidator.kt:326-327 (发送闸门) 与 CuDecoder.kt:593-603 (预览解码)
 *   共用 CuHeaderProfileCheck.mismatchReason() 的五条判据, 不符即**拒收/拒播**。
 *   于是同一份文件会出现"APP 拒收、固件照播"的分歧。这里按同一份判据实现一次,
 *   使"APP 拒收的文件设备也拒播"。
 *
 * 五条判据 (顺序与 APP 一致, 见 CuHeaderProfileCheck.kt:39-71):
 *   1. flags == 0                ⇒ 画像缺失 (本版是强制字段, 没有宽容分支)
 *   2. 含本版未定义的位          ⇒ 不合规 (KNOWN_MASK = 0x0187)
 *   3. [2:0] codec 必须等于"第 1 条记录自描述推出的画像"
 *      (CuCodecProfile.expectedCodecFor: kind=1/2→565, kind=3 sub=1→420,
 *       kind=4 sub=1→V3; 其余推不出 ⇒ 视为必错)
 *   4. IFRAME 位必须置起         ⇒ 每个合法文件都至少含一个自包含帧
 *   5. INTER 位必须与"记录里到底有没有依赖前帧的记录"一致
 *      (kind=2 行增量 + kind=4 的 P 帧)
 *
 * 判据 5 需要看记录表, 因此这里会扫一遍记录头 —— 但**找到第一条依赖前帧的记录
 * 就立刻返回**, 所以常态 (kind=2/kind=4 文件) 只读 2 条记录; 只有"声明不含
 * 帧间记录却要证明它"时才必须走完整个表 (kind=1/3 文件本来就没有帧间记录,
 * 条数也被容量限制在 63/84/... 量级)。扫描纯粹是只读的, 不改任何状态。
 *
 * ⚠ V4.11.17 给这条扫描加了两道界 (R1-044, 常量与量化依据见 config.h 的
 *   CU_INTER_SCAN_MAX_REC):
 *     ① **窗口化读**: 旧写法每条记录一次 W25_Read(10~12B), 而 W25_Read 每次都要
 *        重配 QSPI ComConfig + 等总线空闲, 单次固定开销 3~6µs。现在一次读
 *        SCAN_WIN 字节装进滑动窗口, 在 RAM 里切; 只有当**下一条记录头落在窗口外**
 *        时才续读。对"记录头挨在一起"的表 (data_len 很小) 一次读能覆盖几十条,
 *        对"整帧记录"的表则每条恰好续读一次 —— 两种情形都不比旧写法差;
 *     ② **条数上限** CU_INTER_SCAN_MAX_REC: 超过就停止扫描, 由 CuFlagsProfileMismatch
 *        按"校验不通过"拒播 (该文件已不可能是 APP 的产物: APP 的条数上限是
 *        1790/7900, 见 config.h)。
 *   量化 (obj/_b6_check.py 离线复算, 单次读按 3~6µs):
 *     · kind=1 ×84 / kind=3 ×376 (APP 的容量上限): 84/376 次读 ⇒ 0.3~2.3ms;
 *     · kind=2 ×7900: 第 1 条就命中 ⇒ 1 次读;
 *     · **kind=4 ×7900 (全 I 帧, 最坏的正规文件)**: 7900 条 × 189B 步进, 512B 窗口
 *       恰好只装得下一条记录头 ⇒ 每条约 1 次读 (≈4200 次) ⇒ 13~25ms;
 *     · 畸形文件声明 65535 条: 触上限即停 (≈1370 次读) ⇒ 4~8ms —— 旧写法是
 *       65535 次读 ≈ 0.2~0.4s。
 *   这个函数运行在 **BLE/TMOS 回调**上下文里 (收尾 FIN 分支会直接调
 *   ANIM_LoadFile), 13~25ms 的最坏值仍在连接间隔的量级内, 可以接受;
 *   若将来 APP 把条数上限提到几万, 这里要改成"分段推进"而不是加窗口。
 *===========================================================================*/
#define CU_INTER_SCAN_WIN      512u         /* 滑动窗口字节数 (4 的倍数, 便于对齐) */
#define CU_INTER_SCAN_WIN_MAX  (CU_INTER_SCAN_WIN + CU_REC_HEADER_SIZE)   /* 缓冲尺寸 */

static uint8_t CuRecordTableHasInter(uint32_t base_addr, uint16_t record_count)
{
    static uint8_t win[CU_INTER_SCAN_WIN_MAX];  /* BSS, 不占栈 (本函数可能在回调里跑) */
    uint32_t addr    = base_addr;
    uint32_t limit   = g_flash_user_end + 1u;
    uint32_t win_ad  = 0;                       /* 窗口对应的 Flash 地址 */
    uint32_t win_end = 0;                       /* 窗口末地址 (不含) */
    uint32_t n;
    uint32_t n_max;

    /* 条数上限: 取声明值与硬上限的较小者 (硬上限的理由见 config.h) */
    n_max = (record_count > CU_INTER_SCAN_MAX_REC)
          ? (uint32_t)CU_INTER_SCAN_MAX_REC : (uint32_t)record_count;

    for (n = 0; n < n_max; n++) {
        uint32_t off;
        uint32_t next;

        if (addr + CU_REC_HEADER_SIZE > limit) {
            break;                              /* 记录头越界: 停止扫描 (播放期会再报一次) */
        }

        /* 本条记录头不在窗口里 (首次 / 走远了) ⇒ 续读窗口。
         * want = "本条起还剩多少条" × 10B, 再截到窗口大小与用户区剩余 (u32 不溢出)。
         * ⚠ want 不许小于一个记录头: 否则窗口装不下当前这条记录头, 下一轮会以同一
         *   地址、同样长度再读一次 ⇒ 死循环 (只有 limit 就在紧前时才会触发)。 */
        if (addr < win_ad || (addr + CU_REC_HEADER_SIZE) > win_end) {
            uint32_t want = (uint32_t)(n_max - n) * (uint32_t)CU_REC_HEADER_SIZE;

            if (want > (uint32_t)CU_INTER_SCAN_WIN) want = (uint32_t)CU_INTER_SCAN_WIN;
            if ((addr + want) > limit) want = limit - addr;
            if (want < (uint32_t)CU_REC_HEADER_SIZE) {
                break;                          /* 连一个记录头都读不到: 停止扫描 */
            }

            win_ad  = addr;
            win_end = addr + want;
            W25_Read(win_ad, win, want);
        }

        off = addr - win_ad;

        /* 切记录头: 只用到 [4] kind 与 [6..9] data_len (delay_ms 与判据无关) */
        if (win[off + 4u] == CU_KIND_DELTA) {
            return 1;                           /* 行增量依赖前一帧 */
        }
        if (win[off + 4u] == CU_KIND_COMPRESSED) {
            uint32_t dlen = ((uint32_t)win[off + 6u] << 24) | ((uint32_t)win[off + 7u] << 16)
                          | ((uint32_t)win[off + 8u] << 8)  | (uint32_t)win[off + 9u];

            /* kind=4 的帧头 (sub_format + flags8) 一定在 payload 最前面 2B;
             * 它在窗口里的概率很高 (记录头之后紧跟着 payload), 也可能跨窗口 ——
             * 那就退回一次 2B 单读, 代价可忽略 (每个文件至多几次)。 */
            if (dlen >= CU_V3_MIN_PAYLOAD) {
                uint32_t f8_ad = addr + CU_REC_HEADER_SIZE;

                if ((f8_ad + 2u) <= win_end) {
                    if ((win[f8_ad - win_ad + 1u] & 0x01u) == 0u) {
                        return 1;               /* kind=4 的 P 帧 (flags8 缺 IS_I) */
                    }
                } else if ((f8_ad + 2u) <= limit) {
                    uint8_t f8[2];

                    W25_Read(f8_ad, f8, 2);
                    if ((f8[1] & 0x01u) == 0u) {
                        return 1;
                    }
                }
            }
        }

        /* 下一条记录地址 = 本条 + 10 + data_len (与播放期 O(1) 步进同一式) */
        next = addr + CU_REC_HEADER_SIZE + ((uint32_t)win[off + 6u] << 24)
             + ((uint32_t)win[off + 7u] << 16) + ((uint32_t)win[off + 8u] << 8)
             + (uint32_t)win[off + 9u];
        if (next <= addr || next > limit) {
            break;                              /* 坏长度: 停止扫描, 不做无界读 */
        }
        addr = next;
    }
    /* 1 = 找到依赖前帧的记录; 0 = 扫完 (或越界/坏长度提前收尾) 都没有;
     * 2 = **没扫完** —— 条数触到 CU_INTER_SCAN_MAX_REC (调用方按不通过处理) */
    return (n >= n_max && n_max != 0u && n_max == (uint32_t)CU_INTER_SCAN_MAX_REC) ? 2u : 0u;
}

static uint8_t CuFlagsProfileMismatch(uint16_t flags, uint8_t first_kind, uint8_t first_sub,
                                      uint32_t base_addr, uint16_t record_count)
{
    uint16_t expected;
    uint8_t  has_inter;

    /* 1) 画像缺失 */
    if (flags == 0u) {
        return 1;
    }
    /* 2) 含本版未定义的位 */
    if ((flags & (uint16_t)(~CU_FLAG_KNOWN_MASK)) != 0u) {
        return 2;
    }
    /* 3) 画像 codec 必须与第 1 条记录的自描述一致 */
    if (first_kind == CU_KIND_FULL || first_kind == CU_KIND_DELTA) {
        expected = CU_FLAG_CODEC_565;
    } else if (first_kind == CU_KIND_YCBCR && first_sub == CU_YCBCR_SUB_420) {
        expected = CU_FLAG_CODEC_420;
    } else if (first_kind == CU_KIND_COMPRESSED && first_sub == CU_V3_SUB_FORMAT) {
        expected = CU_FLAG_CODEC_V3;
    } else {
        return 3;                               /* 推不出画像 = 与 APP expectedCodecFor 返回 null 同义 */
    }
    if ((flags & CU_FLAG_CODEC_MASK) != expected) {
        return 3;
    }
    /* 4) IFRAME 位必须置起 */
    if ((flags & CU_FLAG_IFRAME) == 0u) {
        return 4;
    }
    /* 5) INTER 位必须与记录表一致。
     * ⚠ 判据把"扫不完"也算成**不通过** (has_inter = 2): 记录条数超过
     *   CU_INTER_SCAN_MAX_REC 的文件不可能是 APP 的产物 (APP 上限 1790/7900),
     *   与其在 BLE 回调里烧掉半秒去证明它, 不如按"画像校验不通过"拒播 ——
     *   处置口径与"flags 缺失/含未定义位"一致 (见 config.h 的常量说明)。 */
    has_inter = CuRecordTableHasInter(base_addr, record_count);
    if (has_inter > 1u) {
        return 5;
    }
    if (((flags & CU_FLAG_INTER) != 0u) != (has_inter != 0u)) {
        return 5;
    }
    return 0;
}

/*===========================================================================
 * 加载 .cu 文件头
 *===========================================================================*/
uint8_t ANIM_LoadFile(uint32_t flash_addr)
{
    uint8_t    raw[CU_HEADER_SIZE];
    CuHeader_t hdr;
    CuRecord_t rec;
    uint32_t   base;
    uint8_t    first_kind, first_sub = 0;

    W25_Read(flash_addr, raw, CU_HEADER_SIZE);

    memset(&hdr, 0, sizeof(hdr));
    hdr.magic        = Be32(&raw[0]);
    hdr.record_count = (uint16_t)(((uint16_t)raw[4] << 8) | raw[5]);
    hdr.width        = (uint16_t)(((uint16_t)raw[6] << 8) | raw[7]);
    hdr.height       = (uint16_t)(((uint16_t)raw[8] << 8) | raw[9]);
    hdr.flags        = (uint16_t)(((uint16_t)raw[10] << 8) | raw[11]);
    hdr.total_ms     = Be32(&raw[12]);

    if (hdr.magic != CU_MAGIC) {
        g_errors.anim_load_fails++;
        return 1;
    }
    if (hdr.width != LCD_WIDTH || hdr.height != LCD_HEIGHT) {
        g_errors.anim_load_fails++;
        return 2;
    }
    if (hdr.record_count == 0) {
        g_errors.anim_load_fails++;
        return 3;
    }

    base = flash_addr + CU_HEADER_SIZE;

    /* 第一条记录必须**自包含**: FULL (RGB565 整帧) / YCBCR (4:2:0 整帧) /
     * kind=4 的 I 帧 (V3 块掩码全置位 = 整帧重建)。
     * DELTA 与 kind=4 的 P 帧不行 —— ST7789V 的 GRAM 上电内容随机, 增量记录
     * 无从知道哪些行是"正确的旧内容" (见 config.h 的格式说明)。
     * kind=4 的三条附加判据与 APP CuDecoder.kt:542-570 逐条同源。 */
    RecHeaderRead(base, &rec);
    first_kind = rec.kind;
    if (rec.kind == CU_KIND_FULL) {
        if (rec.data_len != CU_FRAME_SIZE) {
            g_errors.anim_load_fails++;
            return 4;
        }
    } else if (rec.kind == CU_KIND_YCBCR) {
        if (rec.data_len != CU_YCBCR420_SIZE) {
            g_errors.anim_load_fails++;
            return 5;
        }
        /* sub_format 供"画像 codec 一致性"判据用 (读 1B, 顺带拒绝不认识的子格式) */
        W25_Read(base + CU_REC_HEADER_SIZE, &first_sub, 1);
        if (first_sub != CU_YCBCR_SUB_420) {
            g_errors.anim_load_fails++;
            return 5;
        }
    } else if (rec.kind == CU_KIND_COMPRESSED) {
        uint8_t v3head[2];

        if (rec.data_len < CU_V3_MIN_PAYLOAD) {
            g_errors.anim_load_fails++;
            return 4;
        }
        W25_Read(base + CU_REC_HEADER_SIZE, v3head, 2);
        first_sub = v3head[0];
        if (first_sub != CU_V3_SUB_FORMAT) {
            g_errors.anim_load_fails++;
            return 4;
        }
        if ((v3head[1] & 0x01u) == 0u) {
            g_errors.anim_load_fails++;          /* 首条必须是 I 帧 */
            return 4;
        }
    } else {
        g_errors.anim_load_fails++;
        return 4;
    }

    /* 文件头 flags 编码画像 (五条判据, 与 APP CuHeaderProfileCheck 同一份) */
    if (CuFlagsProfileMismatch(hdr.flags, first_kind, first_sub, base, hdr.record_count) != 0) {
        g_errors.anim_load_fails++;
        return 6;
    }

    /*------------------------------------------------------------------------
     * 全部判据都过了才"提交"这个文件 (V4.11.17 修)
     *
     * 旧写法在"首条记录自包含"检查**之前**就写了 cu_base_addr / cu_header, 于是
     * 1~6 六条失败路径都会留下半套状态 —— 模块口头上说"没加载成", 状态上却已经
     * 认为有文件: 此后 ANIM_Resume() 会把设备拉进 PLAYING (它只看 cu_base_addr),
     * ANIM_Process 再去读那条坏记录并走 ANIM_Stop + anim_load_fails++,
     * ANIM_InvalidateScreen() 也不再是空操作。
     * 而调用方本来就有两条"加载失败就保持停播"的路径 —— 传输收尾自动播放
     * (ble_protocol.c 的 FIN 分支) 与过温恢复续播 (main.c:814) —— 这种残留状态
     * 会让"保持停播"退化成"被远控继续一下就去读坏文件"。
     * 现在改成"先全部校验, 通过后一次性提交": 失败 = 模块状态**一个字节都不动**
     * (cu_header / cu_base_addr / 游标 / 统计全不变), 播不播由调用方按返回值决定。
     *------------------------------------------------------------------------*/
    cu_header        = hdr;
    cu_base_addr     = base;
    current_rec      = 0;
    cur_rec_addr     = base;
    tick_counter     = 0;
    anim_state       = ANIM_IDLE;
    last_drawn_addr  = 0;      /* 换了文件, 屏上内容不再可信 */
    v3_ref_valid     = 0;      /* V3 的三平面参考也一并作废 (首条必是 I 帧, 会整帧重建) */
    cu_is_v3         = (uint8_t)((first_kind == CU_KIND_COMPRESSED) ? 1u : 0u);
    ANIM_ResetStats();

    return 0;
}

/*===========================================================================
 * 播放控制
 *===========================================================================*/
void ANIM_Play(void)
{
    if (cu_base_addr == 0) return;

    anim_state   = ANIM_PLAYING;
    current_rec  = 0;
    cur_rec_addr = cu_base_addr;
    tick_counter = 0;
}

/*---------------------------------------------------------------------------
 * 暂停 / 继续 —— 暂停是**与"是否有文件、是否在播"正交的状态** (V4.11.17 改)
 *
 * 旧写法只在 ANIM_PLAYING 时改状态, 于是 IDLE (无文件 / 刚上电) 下收到远控
 * "暂停"等于什么都没发生: 状态没变 ⇒ 协议层不回帧 ⇒ APP 的
 * BleDeviceGateway.kt:94-98 `awaitCondition { snapPaused == pause }` 只能靠
 * 3s 超时收场 (CONFIRM_TIMEOUT_MS), CmdExecutor.kt:188-192 把它变成
 * EXEC_TRANSFER_FAILED(4005) "设备未确认执行" —— 一条**稳定复现的假失败**。
 * 现在 IDLE 也进入 ANIM_PAUSED (0x27 的 bit0=1), 继续时再回到"该在的状态":
 * 有文件 → 继续播放 (保住播放位置), 没有文件 → 空闲。
 * ⚠ 过温停播走的是 ANIM_Stop() (显式回 IDLE), 不受这里影响 ——
 *   "过温时短按不恢复播放"这条保护仍然成立 (见 main.c 的 BTN_ShortPressAction)。
 *---------------------------------------------------------------------------*/
void ANIM_Pause(void)
{
    anim_state = ANIM_PAUSED;
}

void ANIM_Resume(void)
{
    if (anim_state == ANIM_PAUSED) {
        anim_state = (cu_base_addr != 0) ? ANIM_PLAYING : ANIM_IDLE;
    }
}

/*---------------------------------------------------------------------------
 * [V4.37.0] 停播但**不清屏**: 沉浸对话模式用 —— 屏幕靠 ST7789 GRAM 保持旧帧,
 * 后台擦写另一乒乓槽期间用户看不到任何黑屏/进度。
 * 除 LCD_Clear 之外与 ANIM_Stop 完全一致 (last_drawn_addr 清零, 新文件播放时整帧重画)。
 *---------------------------------------------------------------------------*/
void ANIM_StopNoClear(void)
{
    anim_state      = ANIM_IDLE;
    cu_base_addr    = 0;
    current_rec     = 0;
    tick_counter    = 0;
    last_drawn_addr = 0;
    v3_ref_valid    = 0;
    cu_is_v3        = 0;
}

void ANIM_Stop(void)
{
    ANIM_StopNoClear();
    LCD_Clear(0x0000);
}

/*---------------------------------------------------------------------------
 * 通知动画模块"屏上内容已被外部擦掉, 不再可信"
 *
 * 使用场景: 按键自检 (白屏/黑屏) 与过温提示页都会直接调 LCD_Clear(),
 * 绕过动画模块。若不通知, 单条记录的静态图会因为"记录负载地址与上次相同"
 * 而永远跳过重绘 → 屏一直黑着 (见 ANIM_Process 的静态图优化)。
 * 这里同时把记录游标拉回首条, 保证下一次绘制的是首条 FULL 记录, 整屏恢复;
 * 只清 last_drawn_addr 的话, 若正好轮到 DELTA 记录, 只会补变化行, 其余区域
 * 仍是黑的 (花屏)。
 *---------------------------------------------------------------------------*/
void ANIM_InvalidateScreen(void)
{
    if (cu_base_addr == 0) return;      /* 当前没有加载文件, 无需处理 */

    current_rec     = 0;
    cur_rec_addr    = cu_base_addr;
    last_drawn_addr = 0;
    tick_counter    = 0;                /* 立刻重画, 不等当前 delay 走完 */
}

uint8_t ANIM_GetStatus(void)
{
    return anim_state;
}

/*===========================================================================
 * 播放一条记录 —— 记录 = "一张画面 + 它显示多久"
 *
 * 帧率规则: 下限 50ms (20FPS) 钉死 ⇒ delay 最小 50ms; **变慢不设上限**
 *           (delay_ms 是 u32, 最长约 49 天)。
 *           50 = 20FPS 上限 (解码操作数按 20FPS 计), 与 APP BLEConstants.kt 同源;
 *           旧 42/40/33 三档在 APP 侧已删除, 且整帧推屏实测 34.5ms —— 50ms 留 ≈15.5ms 余量。
 *           (参数集 2026-10-21: 旧下限（42）文件由 APP 侧判非法、不再生成; 本端仍 max(delay,50) 兜底)
 * 计时在绘制之前启动 ⇒ 周期 = max(绘制耗时, delay), 20FPS 档不会被绘制拉长;
 * 而 DELTA/HOLD 场景绘制耗时≈0, 周期精确等于 delay。
 *
 * 静态图优化: 单条记录的文件循环时, 每一次回到的都是同一条记录, 屏上内容与
 *   记录内容完全相同 ⇒ 直接跳过 "QSPI 读 + SPI 推屏", 只保持显示。
 *   多记录文件循环回首条时, 上一条已绘地址与首条地址不同, 因此照常重绘。
 *===========================================================================*/
__HIGH_CODE
void ANIM_Process(void)
{
    static uint32_t last_draw_tick = 0;

    CuRecord_t rec;
    uint32_t   now_tick, next_addr, rec_addr;

    if (anim_state != ANIM_PLAYING) return;
    if (cu_base_addr == 0 || cu_header.record_count == 0) return;
    if (tick_counter > 0) return;

    RecHeaderRead(cur_rec_addr, &rec);

    /* 下一条记录地址 (先算好并做边界校验) */
    next_addr = cur_rec_addr + CU_REC_HEADER_SIZE + rec.data_len;
    if (next_addr > (g_flash_user_end + 1u)) {
        g_errors.anim_load_fails++;
        ANIM_Stop();
        return;
    }

    /* 一个文件只允许一种帧格式: kind=4 与 1/2/3 不得混用 (与 APP CuFileValidator/
     * CuDecoder 同判据)。APP 产物恒不混用 ⇒ 这条只拦手改/中转坏文件;
     * 不拦的话, 中间夹一条 1/2/3 记录会让 V3 的"未置位块沿用上一帧"与屏上内容错位。 */
    if ((uint8_t)((rec.kind == CU_KIND_COMPRESSED) ? 1u : 0u) != cu_is_v3) {
        g_errors.anim_load_fails++;
        ANIM_Stop();
        return;
    }

    tick_counter = (rec.delay_ms < CU_MIN_DELAY_MS) ? CU_MIN_DELAY_MS : rec.delay_ms;

    /* 帧周期统计 (供 CMD 0x2F) */
    now_tick = SYS_GetSysTickCnt();
    if (last_draw_tick != 0) {
        uint32_t d_ms = (now_tick - last_draw_tick) / SYS_TICK_PER_MS;   /* STK 计数 → ms */
        if (d_ms < 60000u) {
            g_anim_stats.last_period_ms = d_ms;
            g_anim_stats.avg_period_ms  = (g_anim_stats.avg_period_ms == 0)
                                        ? d_ms
                                        : ((g_anim_stats.avg_period_ms * 7u + d_ms) / 8u);
        }
    }
    last_draw_tick = now_tick;

    rec_addr = cur_rec_addr + CU_REC_HEADER_SIZE;

    /* 只有"真的重绘了"才更新 last_drawn_addr, 错误路径不更新 */
    if (rec_addr == last_drawn_addr) {
        /* 同一条记录 (单条记录文件循环回到自身): 内容已在屏上, 不重绘 */
    } else if (rec.kind == CU_KIND_FULL) {
        if (rec.data_len == CU_FRAME_SIZE) {
            DrawFullFrame(rec_addr);
            last_drawn_addr = rec_addr;
        } else {
            g_errors.anim_load_fails++;
            ANIM_Stop();
            return;
        }
    } else if (rec.kind == CU_KIND_DELTA) {
        if (DrawDeltaFrame(rec_addr, rec.data_len) != 0) {
            /* 掩码与 data_len 不一致 (坏文件)。这是**必须停播**的错误:
             * 停在同一条坏记录上会每 delay 重试一次, 永远画不出东西 ——
             * 与上面 kind/data_len 非法的处理保持一致。 */
            ANIM_Stop();
            return;
        }
        last_drawn_addr = rec_addr;
    } else if (rec.kind == CU_KIND_YCBCR) {
        /* 自包含的 4:2:0 整帧: 与 FULL 一样不依赖前一帧 */
        if (DrawYCbCr420Frame(rec_addr, rec.data_len) != 0) {
            ANIM_Stop();
            return;
        }
        last_drawn_addr = rec_addr;
    } else if (rec.kind == CU_KIND_COMPRESSED) {
        /* V3 块压缩 (V4.11.17): I 帧自包含 (掩码全置位 ⇒ 整帧重画), P 帧只更新
         * 掩码置位的块 (未置位块沿用上一帧, 对应的屏上各行不推) */
        if (V3_DrawFrame(rec_addr, rec.data_len) != 0) {
            ANIM_Stop();
            return;
        }
        last_drawn_addr = rec_addr;
    } else {
        g_errors.anim_load_fails++;
        ANIM_Stop();
        return;
    }

    g_anim_stats.records_played++;

    current_rec++;
    if (current_rec >= cu_header.record_count) {
        current_rec  = 0;
        cur_rec_addr = cu_base_addr;
    } else {
        cur_rec_addr = next_addr;
    }
}
