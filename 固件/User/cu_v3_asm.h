#ifndef __CU_V3_ASM_H__
#define __CU_V3_ASM_H__

/*===========================================================================
 * V3 pass2 (inverse column IDCT + rounding + clamp + plane store)
 *                                             -- hand written RV32 assembly
 *
 * Bit-exact replacement for the C reference CuV3_Pass2Rows_C():
 *     s = sum of 8 int32 products  (64-bit, Kotlin Long semantics)
 *     out[x] = clamp(((s + 2^30) >> 31) + 128, 0, 255)
 *
 * ABI:  void CuV3_Pass2Rows_Asm(const uint32_t *a, uint8_t *d, uint32_t stride)
 *   a      : 64 int32 coefficients, column-major   A[y][v] = a[y*8 + v]
 *   d      : top-left byte of the 8x8 destination block
 *   stride : destination row stride in bytes (240 luma / 120 chroma)
 *
 * Split of the 8-point IDCT (identical algebra to the C reference):
 *   even columns v = 0,2,4,6  ->  E[x]  (4-point even DCT, 6 multiplies)
 *   odd  columns v = 1,3,5,7  ->  O[x]  (16 multiplies)
 *   X[x] = E[x] + O[x],  X[7-x] = E[x] - O[x]
 *   e0 = p+q+u2+v6 = A+G,  e3 = A-G     p = t0*5793, q = t4*5793
 *   e1 = p-q+v2-u6 = B+H,  e2 = B-H     G = u2+v6,   H = v2-u6
 *                                       u* = 7568*t, v* = 3135*t
 *   o0 = 8035t1 + 6811t3 + 4551t5 + 1598t7
 *   o1 = 6811t1 - 1598t3 - 8035t5 - 4551t7
 *   o2 = 4551t1 - 8035t3 + 1598t5 + 6811t7
 *   o3 = 1598t1 - 4551t3 + 6811t5 - 8035t7
 *
 * The "+128" and the low clamp are folded into the even part: p is biased by
 * 2^30 (low word) and 2^38 = 64*2^32 (high word) up front, so
 *   A +- O  >>  31   already equals the final pixel value:
 *     ((s + 2^30 + 2^38) >> 31) == ((s + 2^30) >> 31) + 128
 * which removes one add per output and keeps the clamp a plain max/min pair.
 *
 * Register plan (s0-s11 + ra saved into a 64-byte frame, no other side effects):
 *   a0 = a[] cursor (+4 per row)     a1 = d cursor (+stride per row)
 *   a3 = rows left                   [sp+52] = stride
 *   s0=5793 s1=7568 s2=3135 s3=8035 s4=6811 s5=4551 s6=1598 s8=255
 *   temps: a2 a4 a5 a6 a7 t0..t6 s7 s9 s10 s11 ra
 *   E0=(s9,s10) E3=(s11,a2) E1=(a4,a5) E2=(a6,a7), o=(t0,t5)
 *
 * Cost: 224 instructions per 8-pixel row (the -Os C body needs ~307).
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * C reference implementation (used by the host cross-check build and by the
 * on-device assembly self test).  This is the exact code the firmware used
 * before the assembly kernel existed, moved into its own function.
 *---------------------------------------------------------------------------*/
__HIGH_CODE
static void CuV3_Pass2Rows_C(const uint32_t *a, uint8_t *d, uint32_t stride)
{
    uint8_t yy;

    for (yy = 0u; yy < 8u; yy++) {
        const uint32_t *arow = &a[yy];
        uint8_t *drow = &d[(uint32_t)yy * stride];
        int64_t t0 = (int64_t)(int32_t)arow[0];
        int64_t t1 = (int64_t)(int32_t)arow[8];
        int64_t t2 = (int64_t)(int32_t)arow[16];
        int64_t t3 = (int64_t)(int32_t)arow[24];
        int64_t t4 = (int64_t)(int32_t)arow[32];
        int64_t t5 = (int64_t)(int32_t)arow[40];
        int64_t t6 = (int64_t)(int32_t)arow[48];
        int64_t t7 = (int64_t)(int32_t)arow[56];
        int64_t p_ = t0 * 5793;
        int64_t q_ = t4 * 5793;
        int64_t u2_ = t2 * 7568;
        int64_t v2_ = t2 * 3135;
        int64_t u6_ = t6 * 7568;
        int64_t v6_ = t6 * 3135;
        int64_t e0 = p_ + q_ + u2_ + v6_;
        int64_t e1 = p_ - q_ + v2_ - u6_;
        int64_t e2 = p_ - q_ - v2_ + u6_;
        int64_t e3 = p_ + q_ - u2_ - v6_;
        int64_t o0 = t1 * 8035 + t3 * 6811 + t5 * 4551 + t7 * 1598;
        int64_t o1 = t1 * 6811 - t3 * 1598 - t5 * 8035 - t7 * 4551;
        int64_t o2 = t1 * 4551 - t3 * 8035 + t5 * 1598 + t7 * 6811;
        int64_t o3 = t1 * 1598 - t3 * 4551 + t5 * 6811 - t7 * 8035;
        int64_t s_;

        s_ = e0 + o0;
        drow[0] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e0 - o0;
        drow[7] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e1 + o1;
        drow[1] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e1 - o1;
        drow[6] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e2 + o2;
        drow[2] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e2 - o2;
        drow[5] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e3 + o3;
        drow[3] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
        s_ = e3 - o3;
        drow[4] = cu_v3_clamp_i32((int32_t)((s_ + ((int64_t)1 << 30)) >> CU_V3_INVERSE_SHIFT) + 128);
    }
}

/* The assembly kernel hard-codes the DCT constants (5793/7568/3135/8035/
 * 6811/4551/1598).  CuV3_AsmSelfTest() re-checks them against the RAM DCT
 * table at run time so a future table edit cannot silently desync. */

/*---------------------------------------------------------------------------
 * Assembly kernel (device build only)
 *---------------------------------------------------------------------------*/
#if defined(__riscv) && !defined(CU_V3_HOST_TEST)

#define CU_V3_HAVE_ASM_PASS2 1

__attribute__((naked, noinline, used))
__HIGH_CODE
static void CuV3_Pass2Rows_Asm(const uint32_t *a, uint8_t *d, uint32_t stride)
{
    __asm__ volatile (
        "addi   sp, sp, -64\n\t"
        "sw     ra, 0(sp)\n\t"
        "sw     s0, 4(sp)\n\t"
        "sw     s1, 8(sp)\n\t"
        "sw     s2, 12(sp)\n\t"
        "sw     s3, 16(sp)\n\t"
        "sw     s4, 20(sp)\n\t"
        "sw     s5, 24(sp)\n\t"
        "sw     s6, 28(sp)\n\t"
        "sw     s7, 32(sp)\n\t"
        "sw     s8, 36(sp)\n\t"
        "sw     s9, 40(sp)\n\t"
        "sw     s10, 44(sp)\n\t"
        "sw     s11, 48(sp)\n\t"
        "sw     a2, 52(sp)\n\t"
        "li     s0, 5793\n\t"
        "li     s1, 7568\n\t"
        "li     s2, 3135\n\t"
        "li     s3, 8035\n\t"
        "li     s4, 6811\n\t"
        "li     s5, 4551\n\t"
        "li     s6, 1598\n\t"
        "li     a3, 8\n\t"
        "1:\n\t"
        /* ---- even part: p' = 5793*a[y][0] + 2^30 + 2^38, q = 5793*a[y][4] -- */
        "lw     t0, 0(a0)\n\t"
        "lw     t1, 128(a0)\n\t"
        "mul    t2, s0, t0\n\t"
        "mulh   t3, s0, t0\n\t"
        "mul    t4, s0, t1\n\t"
        "mulh   t5, s0, t1\n\t"
        "li     t6, 0x40000000\n\t"
        "add    t2, t2, t6\n\t"
        "sltu   t6, t2, t6\n\t"
        "add    t3, t3, t6\n\t"
        "addi   t3, t3, 64\n\t"
        /* A = p' + q */
        "add    a4, t2, t4\n\t"
        "sltu   t6, a4, t4\n\t"
        "add    a5, t3, t5\n\t"
        "add    a5, a5, t6\n\t"
        /* B = p' - q */
        "sltu   t6, t2, t4\n\t"
        "sub    a6, t2, t4\n\t"
        "sub    a7, t3, t5\n\t"
        "sub    a7, a7, t6\n\t"
        /* ---- u2/v2 from a[y][2], u6/v6 from a[y][6] ------------------------ */
        "lw     t0, 64(a0)\n\t"
        "lw     t1, 192(a0)\n\t"
        "mul    t2, s1, t0\n\t"
        "mulh   t3, s1, t0\n\t"
        "mul    t4, s2, t0\n\t"
        "mulh   t5, s2, t0\n\t"
        "mul    s7, s1, t1\n\t"
        "mulh   s8, s1, t1\n\t"
        "mul    s9, s2, t1\n\t"
        "mulh   s10, s2, t1\n\t"
        /* G = u2 + v6 */
        "add    t2, t2, s9\n\t"
        "sltu   t6, t2, s9\n\t"
        "add    t3, t3, s10\n\t"
        "add    t3, t3, t6\n\t"
        /* H = v2 - u6 */
        "sltu   t6, t4, s7\n\t"
        "sub    t4, t4, s7\n\t"
        "sub    t5, t5, s8\n\t"
        "sub    t5, t5, t6\n\t"
        /* ---- E0 = A+G, E3 = A-G, E1 = B+H, E2 = B-H ----------------------- */
        "add    s9, a4, t2\n\t"
        "sltu   t6, s9, t2\n\t"
        "add    s10, a5, t3\n\t"
        "add    s10, s10, t6\n\t"
        "sltu   t6, a4, t2\n\t"
        "sub    s11, a4, t2\n\t"
        "sub    a2, a5, t3\n\t"
        "sub    a2, a2, t6\n\t"
        "add    a4, a6, t4\n\t"
        "sltu   t6, a4, t4\n\t"
        "add    a5, a7, t5\n\t"
        "add    a5, a5, t6\n\t"
        "sltu   t6, a6, t4\n\t"
        "sub    a6, a6, t4\n\t"
        "sub    a7, a7, t5\n\t"
        "sub    a7, a7, t6\n\t"
        /* ---- odd part: inputs t1=a[y][1] t2=a[y][3] t3=a[y][5] t4=a[y][7] - */
        "lw     t1, 32(a0)\n\t"
        "lw     t2, 96(a0)\n\t"
        "lw     t3, 160(a0)\n\t"
        "lw     t4, 224(a0)\n\t"
        "li     s8, 255\n\t"
        /* o0 = 8035t1 + 6811t2 + 4551t3 + 1598t4 -> (t0,t5) */
        "mul    t0, s3, t1\n\t"
        "mulh   t5, s3, t1\n\t"
        "mul    t6, s4, t2\n\t"
        "mulh   s7, s4, t2\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        "mul    t6, s5, t3\n\t"
        "mulh   s7, s5, t3\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        "mul    t6, s6, t4\n\t"
        "mulh   s7, s6, t4\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        /* out[0] = (E0+o0), out[7] = (E0-o0) */
        "add    t6, s9, t0\n\t"
        "sltu   s7, t6, t0\n\t"
        "add    ra, s10, t5\n\t"
        "add    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 0(a1)\n\t"
        "sltu   s7, s9, t0\n\t"
        "sub    t6, s9, t0\n\t"
        "sub    ra, s10, t5\n\t"
        "sub    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 7(a1)\n\t"
        /* o3 = 1598t1 - 4551t2 + 6811t3 - 8035t4 -> (t0,t5) */
        "mul    t0, s6, t1\n\t"
        "mulh   t5, s6, t1\n\t"
        "mul    t6, s5, t2\n\t"
        "mulh   s7, s5, t2\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        "mul    t6, s4, t3\n\t"
        "mulh   s7, s4, t3\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        "mul    t6, s3, t4\n\t"
        "mulh   s7, s3, t4\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        /* out[3] = (E3+o3), out[4] = (E3-o3) */
        "add    t6, s11, t0\n\t"
        "sltu   s7, t6, t0\n\t"
        "add    ra, a2, t5\n\t"
        "add    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 3(a1)\n\t"
        "sltu   s7, s11, t0\n\t"
        "sub    t6, s11, t0\n\t"
        "sub    ra, a2, t5\n\t"
        "sub    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 4(a1)\n\t"
        /* o1 = 6811t1 - 1598t2 - 8035t3 - 4551t4 -> (t0,t5) */
        "mul    t0, s4, t1\n\t"
        "mulh   t5, s4, t1\n\t"
        "mul    t6, s6, t2\n\t"
        "mulh   s7, s6, t2\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        "mul    t6, s3, t3\n\t"
        "mulh   s7, s3, t3\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        "mul    t6, s5, t4\n\t"
        "mulh   s7, s5, t4\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        /* out[1] = (E1+o1), out[6] = (E1-o1) */
        "add    t6, a4, t0\n\t"
        "sltu   s7, t6, t0\n\t"
        "add    ra, a5, t5\n\t"
        "add    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 1(a1)\n\t"
        "sltu   s7, a4, t0\n\t"
        "sub    t6, a4, t0\n\t"
        "sub    ra, a5, t5\n\t"
        "sub    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 6(a1)\n\t"
        /* o2 = 4551t1 - 8035t2 + 1598t3 + 6811t4 -> (t0,t5) */
        "mul    t0, s5, t1\n\t"
        "mulh   t5, s5, t1\n\t"
        "mul    t6, s3, t2\n\t"
        "mulh   s7, s3, t2\n\t"
        "sltu   s9, t0, t6\n\t"
        "sub    t0, t0, t6\n\t"
        "sub    t5, t5, s7\n\t"
        "sub    t5, t5, s9\n\t"
        "mul    t6, s6, t3\n\t"
        "mulh   s7, s6, t3\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        "mul    t6, s4, t4\n\t"
        "mulh   s7, s4, t4\n\t"
        "add    t0, t0, t6\n\t"
        "sltu   t6, t0, t6\n\t"
        "add    t5, t5, s7\n\t"
        "add    t5, t5, t6\n\t"
        /* out[2] = (E2+o2), out[5] = (E2-o2) */
        "add    t6, a6, t0\n\t"
        "sltu   s7, t6, t0\n\t"
        "add    ra, a7, t5\n\t"
        "add    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 2(a1)\n\t"
        "sltu   s7, a6, t0\n\t"
        "sub    t6, a6, t0\n\t"
        "sub    ra, a7, t5\n\t"
        "sub    ra, ra, s7\n\t"
        "srli   t6, t6, 31\n\t"
        "slli   ra, ra, 1\n\t"
        "or     t6, t6, ra\n\t"
        "max    t6, t6, zero\n\t"
        "min    t6, t6, s8\n\t"
        "sb     t6, 5(a1)\n\t"
        /* ---- next row ------------------------------------------------------ */
        "lw     t6, 52(sp)\n\t"
        "add    a1, a1, t6\n\t"
        "addi   a0, a0, 4\n\t"
        "addi   a3, a3, -1\n\t"
        "bnez   a3, 1b\n\t"
        "lw     ra, 0(sp)\n\t"
        "lw     s0, 4(sp)\n\t"
        "lw     s1, 8(sp)\n\t"
        "lw     s2, 12(sp)\n\t"
        "lw     s3, 16(sp)\n\t"
        "lw     s4, 20(sp)\n\t"
        "lw     s5, 24(sp)\n\t"
        "lw     s6, 28(sp)\n\t"
        "lw     s7, 32(sp)\n\t"
        "lw     s8, 36(sp)\n\t"
        "lw     s9, 40(sp)\n\t"
        "lw     s10, 44(sp)\n\t"
        "lw     s11, 48(sp)\n\t"
        "addi   sp, sp, 64\n\t"
        "ret\n\t"
        ::: "memory");
}

#endif /* __riscv && !CU_V3_HOST_TEST */

/*---------------------------------------------------------------------------
 * Dispatch: device build uses the assembly kernel, host cross-check build
 * keeps the C reference (so the offline bit-exactness harness exercises the
 * same arithmetic the device produces).
 *---------------------------------------------------------------------------*/
#if defined(CU_V3_HAVE_ASM_PASS2)
#define CU_V3_PASS2_ROWS(a, d, stride) CuV3_Pass2Rows_Asm((a), (d), (stride))

/* Zero the 64-word coefficient scratch buffer.
 *
 * ⚠ Do NOT let the compiler turn this into `memset()`: the C library memset in
 * this toolchain is a byte-wise loop (256 iterations here, measured ~1280
 * cycles per block = ~10 ms per frame!).  64 unrolled word stores cost ~64
 * cycles. Keep the store count literal -- a loop or a memset call defeats the
 * purpose of this whole block. */
#define CU_V3_ZERO_A(p)                                                     \
    do {                                                                    \
        __asm__ volatile (                                                  \
            "sw zero, 0(%0)\n\t"    "sw zero, 4(%0)\n\t"                    \
            "sw zero, 8(%0)\n\t"    "sw zero, 12(%0)\n\t"                   \
            "sw zero, 16(%0)\n\t"   "sw zero, 20(%0)\n\t"                   \
            "sw zero, 24(%0)\n\t"   "sw zero, 28(%0)\n\t"                   \
            "sw zero, 32(%0)\n\t"   "sw zero, 36(%0)\n\t"                   \
            "sw zero, 40(%0)\n\t"   "sw zero, 44(%0)\n\t"                   \
            "sw zero, 48(%0)\n\t"   "sw zero, 52(%0)\n\t"                   \
            "sw zero, 56(%0)\n\t"   "sw zero, 60(%0)\n\t"                   \
            "sw zero, 64(%0)\n\t"   "sw zero, 68(%0)\n\t"                   \
            "sw zero, 72(%0)\n\t"   "sw zero, 76(%0)\n\t"                   \
            "sw zero, 80(%0)\n\t"   "sw zero, 84(%0)\n\t"                   \
            "sw zero, 88(%0)\n\t"   "sw zero, 92(%0)\n\t"                   \
            "sw zero, 96(%0)\n\t"   "sw zero, 100(%0)\n\t"                  \
            "sw zero, 104(%0)\n\t"  "sw zero, 108(%0)\n\t"                  \
            "sw zero, 112(%0)\n\t"  "sw zero, 116(%0)\n\t"                  \
            "sw zero, 120(%0)\n\t"  "sw zero, 124(%0)\n\t"                  \
            "sw zero, 128(%0)\n\t"  "sw zero, 132(%0)\n\t"                  \
            "sw zero, 136(%0)\n\t"  "sw zero, 140(%0)\n\t"                  \
            "sw zero, 144(%0)\n\t"  "sw zero, 148(%0)\n\t"                  \
            "sw zero, 152(%0)\n\t"  "sw zero, 156(%0)\n\t"                  \
            "sw zero, 160(%0)\n\t"  "sw zero, 164(%0)\n\t"                  \
            "sw zero, 168(%0)\n\t"  "sw zero, 172(%0)\n\t"                  \
            "sw zero, 176(%0)\n\t"  "sw zero, 180(%0)\n\t"                  \
            "sw zero, 184(%0)\n\t"  "sw zero, 188(%0)\n\t"                  \
            "sw zero, 192(%0)\n\t"  "sw zero, 196(%0)\n\t"                  \
            "sw zero, 200(%0)\n\t"  "sw zero, 204(%0)\n\t"                  \
            "sw zero, 208(%0)\n\t"  "sw zero, 212(%0)\n\t"                  \
            "sw zero, 216(%0)\n\t"  "sw zero, 220(%0)\n\t"                  \
            "sw zero, 224(%0)\n\t"  "sw zero, 228(%0)\n\t"                  \
            "sw zero, 232(%0)\n\t"  "sw zero, 236(%0)\n\t"                  \
            "sw zero, 240(%0)\n\t"  "sw zero, 244(%0)\n\t"                  \
            "sw zero, 248(%0)\n\t"  "sw zero, 252(%0)\n\t"                  \
            : : "r"(p) : "memory");                                         \
    } while (0)

#else
#define CU_V3_PASS2_ROWS(a, d, stride) CuV3_Pass2Rows_C((a), (d), (stride))
#define CU_V3_ZERO_A(p)                                                     \
    do { uint8_t cu_v3_zi_; for (cu_v3_zi_ = 0u; cu_v3_zi_ < 64u; cu_v3_zi_++) { \
        (p)[cu_v3_zi_] = 0u; } } while (0)
#endif

/*---------------------------------------------------------------------------
 * On-device assembly self test (bench builds only, runs once at ANIM_Init).
 *
 * Compares the assembly kernel against the C reference on pseudo-random
 * coefficient blocks, including full-range int32 values, +/-2^31 extremes,
 * DC-only blocks and sparse blocks.  Results are kept in globals so the
 * debugger can read them:
 *   g_v3_asm_test_runs     : blocks compared
 *   g_v3_asm_test_fails    : mismatching bytes (0 = bit exact)
 *   g_v3_asm_test_info[0]  : first failing block index
 *   g_v3_asm_test_info[1]  : first failing byte index
 *   g_v3_asm_test_info[2]  : C reference byte
 *   g_v3_asm_test_info[3]  : assembly byte
 *---------------------------------------------------------------------------*/
#ifndef CU_V3_ASM_SELFTEST
#if defined(CU_V3_HAVE_ASM_PASS2) && defined(DEBUG_BENCH_MODE) && (DEBUG_BENCH_MODE != 0)
#define CU_V3_ASM_SELFTEST 1
#else
#define CU_V3_ASM_SELFTEST 0
#endif
#endif

#if CU_V3_ASM_SELFTEST
volatile uint32_t g_v3_asm_test_runs;
volatile uint32_t g_v3_asm_test_fails;
volatile uint32_t g_v3_asm_test_info[4];

__HIGH_CODE
static void CuV3_AsmSelfTest(void)
{
    static uint32_t ta[64];
    static uint8_t  tb_c[64];
    static uint8_t  tb_a[64];
    uint32_t it, i;
    uint32_t rnd = 0x9E3779B9u;
    uint32_t fails = 0u;

    g_v3_asm_test_runs   = 0u;
    g_v3_asm_test_fails  = 0u;
    g_v3_asm_test_info[0] = 0u;
    g_v3_asm_test_info[1] = 0u;
    g_v3_asm_test_info[2] = 0u;
    g_v3_asm_test_info[3] = 0u;

    /* the kernel's hard-coded constants must equal the RAM DCT table row
     * starts that the C reference is derived from */
    if ((CuV3_DctT[0][0] != 5793) || (CuV3_DctT[1][0] != 8035) ||
        (CuV3_DctT[2][0] != 7568) || (CuV3_DctT[3][0] != 6811) ||
        (CuV3_DctT[4][0] != 5793) || (CuV3_DctT[5][0] != 4551) ||
        (CuV3_DctT[6][0] != 3135) || (CuV3_DctT[7][0] != 1598)) {
        g_v3_asm_test_fails = 0xFFFFFFFFu;
        return;
    }

    for (it = 0u; it < 1000u; it++) {
        uint32_t mode = it & 7u;

        for (i = 0u; i < 64u; i++) {
            rnd ^= rnd << 13;
            rnd ^= rnd >> 17;
            rnd ^= rnd << 5;
            switch (mode) {
            case 0u:                                    /* any int32 */
                ta[i] = rnd;
                break;
            case 1u:                                    /* +-32k */
                ta[i] = (uint32_t)(int32_t)((int32_t)(rnd >> 16) - 32768);
                break;
            case 2u:                                    /* small */
                ta[i] = (uint32_t)(int32_t)((int32_t)(rnd >> 20) - 2048);
                break;
            case 3u:                                    /* all zero */
                ta[i] = 0u;
                break;
            case 4u:                                    /* extremes */
                ta[i] = ((rnd & 1u) != 0u) ? 0x7FFFFFFFu : 0x80000000u;
                break;
            case 5u:                                    /* DC-ish: one slot */
                ta[i] = (i == 0u) ? rnd : 0u;
                break;
            case 6u:                                    /* sparse column */
                ta[i] = ((i & 7u) == 0u) ? rnd : (rnd >> 24);
                break;
            default:                                    /* small +-1 */
                ta[i] = (uint32_t)(int32_t)((int32_t)(rnd & 3u) - 1);
                break;
            }
        }

        CuV3_Pass2Rows_C(ta, tb_c, 8u);
        CuV3_Pass2Rows_Asm(ta, tb_a, 8u);

        for (i = 0u; i < 64u; i++) {
            if (tb_c[i] != tb_a[i]) {
                if (fails == 0u) {
                    g_v3_asm_test_info[0] = it;
                    g_v3_asm_test_info[1] = i;
                    g_v3_asm_test_info[2] = (uint32_t)tb_c[i];
                    g_v3_asm_test_info[3] = (uint32_t)tb_a[i];
                }
                fails++;
            }
        }
        g_v3_asm_test_runs = it + 1u;
    }
    g_v3_asm_test_fails = fails;
}
#endif /* CU_V3_ASM_SELFTEST */

#endif /* __CU_V3_ASM_H__ */
