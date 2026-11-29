#ifndef __CU_V3_H__
#define __CU_V3_H__

#ifndef __HIGH_CODE
#define __HIGH_CODE
#endif


#include "config.h"
#include <string.h>

/*===========================================================================
 * V3 块压缩 (kind=4) 解码核心 —— 表 / 量化 / 反变换 / 逐块解码
 *
 * ⚠ **唯一依据 = 当前 APP 的具体实现** (决策 _audit/R1_SUMMARY.md §8.4):
 *     util/CuBlockCodec.kt (CuBlockDecoder.parse / decodeInto / 几何 / 电平量程)
 *     util/CuDct.kt        (整数 DCT 核与标度)
 *     util/CuV3Quant.kt    (JPEG 量化基表 / zigzag / 步长公式)
 *   规范文档《压缩算法实现_kind4_V3.md》§2 只作交叉校验 —— 其 §2.6 示例
 *   (delay=41 / flags=0) 已过时, 现行 APP 校验器会拒收, 不得照抄。
 *
 * 分文件的原因: 本文件**不碰任何硬件** (只依赖 config.h 的常量与 string.h),
 *   因此可以用 PC 编译器 + `-DCU_V3_HOST_TEST` 直接编译, 与"按 Kotlin 参考实现
 *   逐行转写的 Python"对拍 (见 obj/cu_v3_crosscheck.py)。字节来源 (外置 Flash
 *   的顺序流) 留在 animation.c, 本文件只管"给定块记录字节 → 64 个像素"。
 *
 * 位流与几何的逐字节契约见 config.h 的 "V3 块压缩 (kind = 4)" 专节。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * 表 —— 与 APP 逐值一致 (改动必须两边同改)
 *---------------------------------------------------------------------------*/

/* 整数 DCT 核: T[u][x] = round(2^13 · c(u) · cos((2x+1)uπ/16)), c(0)=1/√2, c(u>0)=1
 * (CuDct.kt:41-50)。u>=1 的行和恰为 0 ⇒ 常量块只产生 DC。 */
static const int16_t CU_V3_DCT_T[8][8] = {
    {  5793,  5793,  5793,  5793,  5793,  5793,  5793,  5793 },
    {  8035,  6811,  4551,  1598, -1598, -4551, -6811, -8035 },
    {  7568,  3135, -3135, -7568, -7568, -3135,  3135,  7568 },
    {  6811, -1598, -8035, -4551,  4551,  8035,  1598, -6811 },
    {  5793, -5793, -5793,  5793,  5793, -5793, -5793,  5793 },
    {  4551, -8035,  1598,  6811, -6811, -1598,  8035, -4551 },
    {  3135, -7568,  7568, -3135, -3135,  7568, -7568,  3135 },
    {  1598, -4551,  6811, -8035,  8035, -6811,  4551, -1598 }
};

/* 标准 JPEG zigzag: ZIGZAG[i] = 第 i 个被扫描的**自然序**系数下标 (CuV3Quant.kt:38-47) */
static const uint8_t CU_V3_ZIGZAG[64] = {
     0,  1,  8, 16,  9,  2,  3, 10,
    17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63
};

/* JPEG 亮度量化基表 (自然序, CuV3Quant.kt:20) */
static const uint8_t CU_V3_BASE_L[64] = {
    16, 11, 10, 16, 24, 40, 51, 61,
    12, 12, 14, 19, 26, 58, 60, 55,
    14, 13, 16, 24, 40, 57, 69, 56,
    14, 17, 22, 29, 51, 87, 80, 62,
    18, 22, 37, 56, 68, 109, 103, 77,
    24, 35, 55, 64, 81, 104, 113, 92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103, 99
};

/* JPEG 色度量化基表 (自然序, CuV3Quant.kt:23-32) */
static const uint8_t CU_V3_BASE_C[64] = {
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99
};

/* RAM mirror of const tables (flash const reads slow per access). */
static int32_t CuV3_DctT[8][8];
static uint8_t CuV3Zigzag[64];
static uint8_t CuV3BaseL[64];
static uint8_t CuV3BaseC[64];
static uint16_t CuV3StepTab[2][4][64];   /* [plane][tier idx][zigzag idx] */
static uint8_t CuV3_TablesReady;

static void CuV3_TablesInit(void)
{
    uint8_t a, b;
    if (CuV3_TablesReady != 0u) { return; }
    for (a = 0u; a < 8u; a++) {
        for (b = 0u; b < 8u; b++) { CuV3_DctT[a][b] = (int32_t)CU_V3_DCT_T[a][b]; }
    }
    for (a = 0u; a < 64u; a++) {
        CuV3Zigzag[a] = CU_V3_ZIGZAG[a];
        CuV3BaseL[a]  = CU_V3_BASE_L[a];
        CuV3BaseC[a]  = CU_V3_BASE_C[a];
    }
    CuV3_TablesReady = 1u;
}


/* 反变换右移位数 (CuDct.kt:33 INVERSE_SHIFT) */
#define CU_V3_INVERSE_SHIFT  31

/* [DIAG] per-stage timing in bench builds only (host test excludes it) */
#if !defined(CU_V3_HOST_TEST) && defined(V3_STAGE_TIMING) && (V3_STAGE_TIMING != 0)
#define CU_V3_BENCH_TIMING 1
/* mapped onto the per-block breakdown counters that the perf bench
 * already reads: bfill = pass1, bidct = pass2 */
extern volatile uint32_t g_t_bfill;
extern volatile uint32_t g_t_bidct;
#else
#define CU_V3_BENCH_TIMING 0
#endif

#if CU_V3_BENCH_TIMING
#define CU_V3_T_START() uint32_t v3_t0_ = SYS_GetSysTickCnt()
#define CU_V3_T_MARK1() do { uint32_t v3_t1_ = SYS_GetSysTickCnt(); \
    g_t_bfill += (v3_t1_ - v3_t0_); v3_t0_ = v3_t1_; } while (0)
#define CU_V3_T_MARK2() do { g_t_bidct += (SYS_GetSysTickCnt() - v3_t0_); } while (0)
#else
#define CU_V3_T_START() do { } while (0)
#define CU_V3_T_MARK1() do { } while (0)
#define CU_V3_T_MARK2() do { } while (0)
#endif

/* [FIX] Kotlin CuDct.inverse() accumulates in Long and rounds once:
 *   p = ((s_long + (1 << 30)) >> 31) + 128 ; clamp 0..255
 * 32-bit accumulation wraps for large DC/AC products (5793*5793*coeff),
 * which turned real frames into flat gray. Pass1 stays int32-wrapped to match
 * Kotlin's IntArray a[]. */
static inline uint8_t cu_v3_clamp_i32(int32_t p)
{
#if defined(__riscv_zbb)
    int32_t r_;
    __asm__ volatile ("max %0, %1, x0\n\tmin %0, %0, %2"
                      : "=&r"(r_) : "r"(p), "r"(255));
    return (uint8_t)r_;
#else
    if (p < 0) { return 0u; }
    if (p > 255) { return 255u; }
    return (uint8_t)p;
#endif
}

/* pass2 (column IDCT) assembly kernel + C reference --> cu_v3_asm.h */
#include "cu_v3_asm.h"

/*---------------------------------------------------------------------------
 * 量化步长 / 反量化 (CuV3Quant.kt:64-81)
 *   step(u, q, luma) = max(1, (BASE[u] * q + 8) >> 4)      u = 自然序下标
 *   coeff            = level * step
 * 表值上限 121、q 上限 255 ⇒ BASE*q+8 <= 30863, u16 足够。
 *---------------------------------------------------------------------------*/
__HIGH_CODE
static uint16_t CuV3_StepOf(uint8_t u, uint8_t q, uint8_t is_luma)
{
    uint16_t base = (uint16_t)(is_luma ? CuV3BaseL[u] : CuV3BaseC[u]);
    uint16_t s    = (uint16_t)((base * (uint16_t)q + 8u) >> 4);

    return (s < 1u) ? 1u : s;
}

/*---------------------------------------------------------------------------
 * 几何 (CuBlockCodec.kt:42-153) —— 块号 k 0..1349
 *   0..899   : 亮度, row = k/30, col = k%30, 基址 row*8*240 + col*8
 *   900..1349: 色度, j = k-900, row = j/30, col = j%30;
 *              col<15 ⇒ Cb (平面内列 col), 否则 ⇒ Cr (平面内列 col-15),
 *              基址 row*8*120 + (col%15)*8
 *---------------------------------------------------------------------------*/
__HIGH_CODE
static uint8_t CuV3_PlaneOf(uint16_t k)
{
    if (k < CU_V3_LUMA_BLOCKS) {
        return 0u;                                  /* Y  */
    }
    return (uint8_t)(((uint16_t)((k - CU_V3_LUMA_BLOCKS) % CU_V3_BLOCKS_PER_SIDE) < (uint16_t)15)
                     ? 1u : 2u);
}

__HIGH_CODE
static uint16_t CuV3_BlockStride(uint8_t plane)
{
    return (uint16_t)((plane == 0u) ? LCD_WIDTH : CU_CHROMA_WIDTH);
}

/* 块左上角在**所属平面**里的线性下标 */
__HIGH_CODE
static uint32_t CuV3_BlockOffset(uint16_t k)
{
    if (k < CU_V3_LUMA_BLOCKS) {
        uint16_t row = (uint16_t)(k / CU_V3_BLOCKS_PER_SIDE);
        uint16_t col = (uint16_t)(k % CU_V3_BLOCKS_PER_SIDE);
        return (uint32_t)row * 8u * LCD_WIDTH + (uint32_t)col * 8u;
    }
    {
        uint16_t j   = (uint16_t)(k - CU_V3_LUMA_BLOCKS);
        uint16_t row = (uint16_t)(j / CU_V3_BLOCKS_PER_SIDE);
        uint16_t col = (uint16_t)(j % CU_V3_BLOCKS_PER_SIDE);
        return (uint32_t)row * 8u * CU_CHROMA_WIDTH + (uint32_t)(col % 15u) * 8u;
    }
}

/* 该块覆盖的第一条**像素行** (色度块行 r 覆盖色度行 8r..8r+7 ⇒ 像素行 16r..16r+15) */
__HIGH_CODE
static uint16_t CuV3_BlockFirstRow(uint16_t k)
{
    if (k < CU_V3_LUMA_BLOCKS) {
        return (uint16_t)((k / CU_V3_BLOCKS_PER_SIDE) * 8u);
    }
    return (uint16_t)(((k - CU_V3_LUMA_BLOCKS) / CU_V3_BLOCKS_PER_SIDE) * 16u);
}

/* 该块覆盖的像素行数: 亮度 8 行, 色度 16 行 (色度行被两条像素行共用) */
__HIGH_CODE
static uint16_t CuV3_BlockRows(uint16_t k)
{
    return (uint16_t)((k < CU_V3_LUMA_BLOCKS) ? 8u : 16u);
}

/*---------------------------------------------------------------------------
 * 帧头 (payload[0..9]) + 块掩码 (payload[10..178]) 的合法性判据
 *
 * 与 APP 的**并集**一致 —— 发送闸门 CuFileValidator.kt:341-441 与
 * 解码器 CuBlockCodec.kt:685-737 的判据逐条对应 (设备只会收到通过闸门的文件,
 * 这里把两侧的判据都实现, 坏文件一律拒播而不是画花屏):
 *   1 sub_format != 1                  2 flags8 保留位非 0
 *   3 tier_q 越界 / 非单调不减          4 qscale_base 越界 (1..255)
 *   5 ref_delta 与帧型不符              6 块掩码未使用位 1350/1351 非 0
 * 返回 0 = 通过, 非 0 = 判据编号。
 *---------------------------------------------------------------------------*/
typedef struct {
    uint8_t  is_i;                              /* payload[1] bit0 (1 = I 帧) */
    uint8_t  tier_q[CU_V3_TIER_COUNT];          /* payload[2..5] */
    uint16_t qscale_base;                       /* payload[6..7] (仅显示/调试) */
    uint16_t ref_delta;                         /* payload[8..9] */
} CuV3Header_t;

__HIGH_CODE
static uint8_t CuV3_ParseHeader(const uint8_t *head, CuV3Header_t *hdr)
{
    uint8_t t;
    uint8_t prev = 0;

    if (head[0] != CU_V3_SUB_FORMAT) {
        return 1;
    }
    if ((head[1] & 0xFEu) != 0u) {
        return 2;
    }
    hdr->is_i = (uint8_t)(head[1] & 0x01u);

    for (t = 0; t < CU_V3_TIER_COUNT; t++) {
        uint8_t q = head[2 + t];
        if (q < 1 || (t > 0 && q < prev)) {
            return 3;
        }
        prev = q;
        hdr->tier_q[t] = q;
    }

    hdr->qscale_base = (uint16_t)(((uint16_t)head[6] << 8) | head[7]);
    if (hdr->qscale_base < 1 || hdr->qscale_base > 255) {
        return 4;
    }

    hdr->ref_delta = (uint16_t)(((uint16_t)head[8] << 8) | head[9]);
    if (hdr->ref_delta != (hdr->is_i ? 0u : 1u)) {
        return 5;
    }

    if ((head[CU_V3_MIN_PAYLOAD - 1u] & (uint8_t)(~CU_V3_MASK_LAST_KEEP)) != 0u) {
        return 6;                               /* 未使用位必须 0 */
    }
    return 0;
}

/* Per-frame: (re)build the 4 tier quantizer step tables. Exact same math as
 * CuV3_StepOf; tier index = tag >> 6, so q values stay 1..255 (not masked). */
__HIGH_CODE
static void CuV3_BuildStepTab(const CuV3Header_t *hdr)
{
    uint8_t pl, ti, z;

    for (pl = 0u; pl < 2u; pl++) {
        for (ti = 0u; ti < CU_V3_TIER_COUNT; ti++) {
            for (z = 0u; z < 64u; z++) {
                CuV3StepTab[pl][ti][z] = CuV3_StepOf(z, hdr->tier_q[ti], pl == 0u);
            }
        }
    }
}

/*---------------------------------------------------------------------------
 * 反量化 + 稀疏反变换 + 落平面 —— 一块的解码 (逐位对齐 APP)
 *
 * rec   : 块记录字节 = tag(1B) + DC(i16 大端) + n_ac × AC(i16 大端),
 *         共 3 + 2·n_ac 字节, 必须**已经**在 RAM 里 (调用方负责从 Flash 取)。
 * q     : tier_q[tag >> 6] (该块的档位量化基准)
 * k     : 块号 (决定亮度/色度与落平面位置)
 * dirty : 30B 行脏标记 (可为 NULL)。置位的块覆盖的行会被标记 ⇒ 调用方据此
 *         只推这些行 (与 DELTA 的"未变化行一个字节都不读不写"同一套逻辑)。
 * 返回  : 0 = 成功; 1 = AC 电平超出 ±4095 (与 APP parse 同判据, 拒播)
 *
 * ⚠ 数值语义**必须**与 Kotlin 一致, 包括 32 位回绕:
 *   Kotlin 的 `a` 是 IntArray (`a[i] += T*c` 是 Int 乘加, 溢出回绕),
 *   `s` 是 Long。这里用 **uint32 的模运算**复刻回绕语义 (C 里 int32 溢出是 UB),
 *   第二趟再按"Int → Long 符号扩展"取值。这样对**任何**输入都与 APP 逐位相同,
 *   而不是"只在合法输入上相同"。
 *---------------------------------------------------------------------------*/
__HIGH_CODE
static uint8_t CuV3_DecodeBlockInto(const uint8_t *rec, uint8_t qidx,
                                    uint8_t plane, uint32_t off,
                                    uint8_t *y, uint8_t *cb, uint8_t *cr)
{
    uint32_t a[64];                 /* A[y*8+v] = Σ_u T[u][y]·coeff[u][v] (Int 语义) */
    uint8_t  col_mask = 0u;
    uint8_t  is_luma  = (uint8_t)(plane == 0u);
    uint8_t  n_ac     = (uint8_t)(rec[0] & CU_V3_MAX_AC);
    uint8_t  i, x, yy, v;
    uint8_t  nz = 0u;    /* any non-zero dequantized coefficient */
    uint8_t *dst;
    uint16_t stride;

    CU_V3_T_START();

    /* [PERF] 64 unrolled word stores: a plain loop compiled to the
     * byte-wise libc memset (256 iterations ~= 1280 cycles/block). */
    CU_V3_ZERO_A(a);

    /* ── 第一趟: 只扫 zigzag 前 n_ac+1 个位置 (DC 恒在 i=0) ── */
    /* DC coefficient (zigzag[0] == (u=0, v=0); no AC range check) */
    {
        int32_t level0 = (int32_t)(int16_t)(((uint16_t)rec[1] << 8) | rec[2]);
        int32_t c0 = level0 * (int32_t)CuV3StepTab[is_luma ? 0u : 1u][(uint8_t)(qidx & 3u)][0];

        col_mask = 1u;
        if (c0 != 0) {
            nz = 1u;
            const int32_t *tr0_ = &CuV3_DctT[0][0];
            uint32_t c32_0 = (uint32_t)c0;
            a[0]       += (uint32_t)((int32_t)tr0_[0]) * c32_0;
            a[1]       += (uint32_t)((int32_t)tr0_[1]) * c32_0;
            a[2]       += (uint32_t)((int32_t)tr0_[2]) * c32_0;
            a[3]       += (uint32_t)((int32_t)tr0_[3]) * c32_0;
            a[4]       += (uint32_t)((int32_t)tr0_[4]) * c32_0;
            a[5]       += (uint32_t)((int32_t)tr0_[5]) * c32_0;
            a[6]       += (uint32_t)((int32_t)tr0_[6]) * c32_0;
            a[7]       += (uint32_t)((int32_t)tr0_[7]) * c32_0;
        }
    }

    for (i = 1u; i <= n_ac; i++) {
        uint8_t  z     = CuV3Zigzag[i];
        int32_t  level = (int32_t)(int16_t)(((uint16_t)rec[1 + 2 * i] << 8) | rec[2 + 2 * i]);
        int32_t  c;
        uint8_t  u, vv;

        col_mask = (uint8_t)(col_mask | (uint8_t)(1u << (z & 7u)));

        if (level > CU_V3_MAX_AC_LEVEL || level < -CU_V3_MAX_AC_LEVEL) {
            return 1;
        }
        if (level == 0) {
            continue;
        }
        c = level * (int32_t)CuV3StepTab[is_luma ? 0u : 1u][(uint8_t)(qidx & 3u)][z];
        if (c == 0) {
            continue;
        }
        nz = 1u;
        u  = (uint8_t)(z >> 3);
        vv = (uint8_t)(z & 7u);
        {
            const int32_t *tr_ = &CuV3_DctT[u][0];
            uint32_t c32_ = (uint32_t)c;
            {
                uint32_t *av_ = &a[(uint32_t)vv * 8u];
                av_[0] += (uint32_t)((int32_t)tr_[0]) * c32_;
                av_[1] += (uint32_t)((int32_t)tr_[1]) * c32_;
                av_[2] += (uint32_t)((int32_t)tr_[2]) * c32_;
                av_[3] += (uint32_t)((int32_t)tr_[3]) * c32_;
                av_[4] += (uint32_t)((int32_t)tr_[4]) * c32_;
                av_[5] += (uint32_t)((int32_t)tr_[5]) * c32_;
                av_[6] += (uint32_t)((int32_t)tr_[6]) * c32_;
                av_[7] += (uint32_t)((int32_t)tr_[7]) * c32_;
            }
        }
    }

    CU_V3_T_MARK1();

    dst    = is_luma ? y : ((plane == 1u) ? cb : cr);
    stride = (uint16_t)(is_luma ? LCD_WIDTH : CU_CHROMA_WIDTH);

    if (nz == 0u) {
        /* All coefficients dequantized to zero: the block is exactly 128. */
        for (yy = 0u; yy < 8u; yy++) {
            uint8_t *drow = &dst[off + (uint32_t)yy * stride];
            for (x = 0u; x < 8u; x++) { drow[x] = 128u; }
        }
        return 0;
    }

    /* Column transform + rounding + clamp + plane store.
     * Bit-exact hand written RV32 assembly kernel; it computes the
     * same 64-bit accumulation and the same rounding as the C
     * reference CuV3_Pass2Rows_C() (see cu_v3_asm.h). */
    CU_V3_PASS2_ROWS(a, &dst[off], stride);

    CU_V3_T_MARK2();

    return 0;
}

#ifdef CU_V3_HOST_TEST
/*---------------------------------------------------------------------------
 * PC 对拍专用: 整份 payload 已在 RAM 时的整帧解码 (固件**不编译**这段)。
 *
 * 与 animation.c 的流式走法共用 CuV3_ParseHeader / CuV3_DecodeBlockInto /
 * CuV3_BlockOffset, 只有"字节从哪来"不同 ⇒ 用它验证的就是固件真正跑的代码。
 * 掩码/走法与 CuBlockDecoder.parse + decodeInto (CuBlockCodec.kt:685-794) 一致。
 * 返回 0 = 成功; 非 0 = 第几条判据失败。
 *---------------------------------------------------------------------------*/
/* Host-test shim: the firmware caller resolves (plane, off) and the
 * dirty row bytes itself (k / 30 divisions removed from the hot path),
 * so the offline harness keeps using the k-based entry point with the
 * very same geometry helpers and the very same dirty-bit pattern. */
static uint8_t CuV3_DecodeBlockIntoK(const uint8_t *rec, uint8_t qidx,
                                    uint16_t k, uint8_t *y, uint8_t *cb,
                                    uint8_t *cr, uint8_t *dirty)
{
    uint8_t rc = CuV3_DecodeBlockInto(rec, qidx, CuV3_PlaneOf(k),
                                     CuV3_BlockOffset(k), y, cb, cr);

    if (rc != 0) { return rc; }
    if (dirty != NULL) {
        uint16_t row0  = CuV3_BlockFirstRow(k);
        uint16_t nrows = CuV3_BlockRows(k);
        uint16_t r;
        for (r = row0; r < (uint16_t)(row0 + nrows); r++) {
            dirty[r >> 3] = (uint8_t)(dirty[r >> 3] | (uint8_t)(1u << (r & 7u)));
        }
    }
    return 0;
}

static int CuV3_DecodeFrameBuffer(const uint8_t *payload, uint32_t len,
                                  uint8_t *y, uint8_t *cb, uint8_t *cr,
                                  uint8_t *dirty, uint16_t *coded_blocks)
{
    CuV3Header_t hdr;
    uint32_t pos = CU_V3_MIN_PAYLOAD;
    uint16_t k;
    uint16_t coded = 0;

    if (len < CU_V3_MIN_PAYLOAD) {
        return 10;
    }
    if (CuV3_ParseHeader(payload, &hdr) != 0) {
        return 11;
    }
    CuV3_BuildStepTab(&hdr);
    for (k = 0u; k < CU_V3_BLOCK_COUNT; k++) {
        uint8_t tag, n_ac;
        uint16_t need;

        if (((payload[10u + (k >> 3)] >> (k & 7u)) & 1u) == 0u) {
            if (hdr.is_i) {
                return 12;                      /* I 帧掩码必须 1350 位全置位 */
            }
            continue;                           /* P 帧: 未置位块不写, 沿用旧平面 */
        }
        if (pos + 3u > len) {
            return 13;
        }
        tag  = payload[pos];
        n_ac = (uint8_t)(tag & CU_V3_MAX_AC);
        need = (uint16_t)(3u + 2u * n_ac);
        if (pos + need > len) {
            return 13;
        }
        if (CuV3_DecodeBlockIntoK(payload + pos, (uint8_t)(tag >> 6), k, y, cb, cr, dirty) != 0) {
            return 14;
        }
        pos += need;
        coded++;
    }
    if (pos != len) {
        return 15;                              /* 必须恰好用完 payload */
    }
    if (coded_blocks != NULL) {
        *coded_blocks = coded;
    }
    return 0;
}
#endif /* CU_V3_HOST_TEST */

#endif /* __CU_V3_H__ */
