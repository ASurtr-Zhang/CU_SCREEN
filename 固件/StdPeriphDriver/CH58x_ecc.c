/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_ecc.c
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2026/05/27
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2026 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#include "CH58x_common.h"

/* 
 * 输入参数必须要在各个公式中的合法范围内：
 * Curve_P192:      256'h00000000_00000000_ffffffff_ffffffff_ffffffff_fffffffe_ffffffff_ffffffff;
 * Curve_P224:      256'h00000000_ffffffff_ffffffff_ffffffff_ffffffff_00000000_00000000_00000001;
 * Curve_P256R1:    256'hffffffff_00000001_00000000_00000000_00000000_ffffffff_ffffffff_ffffffff;
 * Curve_P256K1:    256'hFFFFFFFF_FFFFFFFF_FFFFFFFF_FFFFFFFF_FFFFFFFF_FFFFFFFF_FFFFFFFE_FFFFFC2F;
 */

static uint8_t *gs_p_2_select; /* 当前选中的公式下的p2数据 */

static uint8_t gs_curve_p192_p_2[256] = {
    // bits 0-31: word[0] = 0xFFFFFFFD
    1,0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 32-63: word[1] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 64-95: word[2] = 0xFFFFFFFE
    0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 96-191: word[3-5] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 192-255: word[6-7] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0
};

static uint8_t gs_curve_p224_p_2[256] = {
    // bits 0-95: word[0-2] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 96-127: word[3] = 0xFFFFFFFE
    0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 128-223: word[4-6] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 224-255: word[7] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0
};

static uint8_t gs_curve_p256r1_p_2[256] = {
    // bits 0-31: word[0] = 0xFFFFFFFD
    1,0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 32-95: word[1-2] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 96-191: word[3-5] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    // bits 192-223: word[6] = 0x00000001
    1,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    // bits 224-255: word[7] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1
};
static uint8_t gs_curve_p256k1_p_2[256] = {
    // bits 0-31: word[0] = 0xFFFFFC2D
    1,0,1,1,0,1,0,0,0,0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 32-63: word[1] = 0xFFFFFFFE
    0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 64-255: word[2-7] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1
};

static uint8_t gs_curve_p192_p_2_n[256] = {
    // bits 0-31: word[0] = 0xB4D2282F
    1,1,1,1,0,1,0,0,0,0,0,1,0,1,0,0,0,1,0,0,1,0,1,1,0,0,1,0,1,1,0,1,
    // bits 32-63: word[1] = 0x146BC9B1
    1,0,0,0,1,1,0,1,1,0,0,1,0,0,1,1,1,1,0,1,0,1,1,0,0,0,1,0,1,0,0,0,
    // bits 64-95: word[2] = 0x99DEF836
    0,1,1,0,1,1,0,0,0,0,0,1,1,1,1,1,0,1,1,1,1,0,1,1,1,0,0,1,1,0,0,1,
    // bits 96-127: word[3] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 128-159: word[4] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 160-191: word[5] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 192-223: word[6] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    // bits 224-255: word[7] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0
};

static uint8_t gs_curve_p224_p_2_n[256] = {
    // bits 0-31: word[0] = 0x5C5C2A3B
    1,1,0,1,1,1,0,0,0,1,0,1,0,1,0,0,0,0,1,1,1,0,1,0,0,0,1,1,1,0,1,0,
    // bits 32-63: word[1] = 0x13DD2945
    1,0,1,0,0,0,1,0,1,0,0,1,0,1,0,0,1,0,1,1,1,0,1,1,1,1,0,0,1,0,0,0,
    // bits 64-95: word[2] = 0xE0B8F03E
    0,1,1,1,1,1,0,0,0,0,0,0,1,1,1,1,0,0,0,1,1,1,0,1,0,0,0,0,0,1,1,1,
    // bits 96-127: word[3] = 0xFFFF16A2
    0,1,0,0,0,1,0,1,0,1,1,0,1,0,0,0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 128-159: word[4] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 160-191: word[5] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 192-223: word[6] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 224-255: word[7] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0
};

static uint8_t gs_curve_p256r1_p_2_n[256] = {
    // bits 0-31: word[0] = 0xFC63254F
    1,1,1,1,0,0,1,0,1,0,1,0,0,1,0,0,1,1,0,0,0,1,1,0,0,0,1,1,1,1,1,1,
    // bits 32-63: word[1] = 0xF3B9CAC2
    0,1,0,0,0,0,1,1,0,1,0,1,0,0,1,1,1,0,0,1,1,1,0,1,1,1,0,0,1,1,1,1,
    // bits 64-95: word[2] = 0xA7179E84
    0,0,1,0,0,0,0,1,0,1,1,1,1,0,0,1,1,1,1,0,1,0,0,0,1,1,1,0,0,1,0,1,
    // bits 96-127: word[3] = 0xBCE6FAAD
    1,0,1,1,0,1,0,1,0,1,0,1,1,1,1,1,0,1,1,0,0,1,1,1,0,0,1,1,1,1,0,1,
    // bits 128-159: word[4] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 160-191: word[5] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 192-223: word[6] = 0x00000000
    0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,
    // bits 224-255: word[7] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1
};

static uint8_t gs_curve_p256k1_p_2_n[256] = {
    // bits 0-31: word[0] = 0xD036413F
    1,1,1,1,1,1,0,0,1,0,0,0,0,0,1,0,0,1,1,0,1,1,0,0,0,0,0,0,1,0,1,1,
    // bits 32-63: word[1] = 0xBFD25E8C
    0,0,1,1,0,0,0,1,0,1,1,1,1,0,1,0,0,1,0,0,1,0,1,1,1,1,1,1,1,1,0,1,
    // bits 64-95: word[2] = 0xAF48A03B
    1,1,0,1,1,1,0,0,0,0,0,0,0,1,0,1,0,0,0,1,0,0,1,0,1,1,1,1,0,1,0,1,
    // bits 96-127: word[3] = 0xBAAEDCE6
    0,1,1,0,0,1,1,1,0,0,1,1,1,0,1,1,0,1,1,1,0,1,0,1,0,1,0,1,1,1,0,1,
    // bits 128-159: word[4] = 0xFFFFFFFE
    0,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 160-191: word[5] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 192-223: word[6] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    // bits 224-255: word[7] = 0xFFFFFFFF
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1
};

__HIGH_CODE
void ECC_Mod_Add(uint32_t *data_x, uint32_t *data_y, uint32_t *res)
{
    uint32_t overtime = 0;
    R8_ECC_CTRL_B3 = 1;
    R32_ECC_DATA0 = data_y[0];
    R32_ECC_DATA1 = data_y[1];
    R32_ECC_DATA2 = data_y[2];
    R32_ECC_DATA3 = data_y[3];
    R32_ECC_DATA4 = data_y[4];
    R32_ECC_DATA5 = data_y[5];
    R32_ECC_DATA6 = data_y[6];
    R32_ECC_DATA7 = data_y[7];

    R8_ECC_CTRL_B3 = 0;
    R32_ECC_DATA0 = data_x[0];
    R32_ECC_DATA1 = data_x[1];
    R32_ECC_DATA2 = data_x[2];
    R32_ECC_DATA3 = data_x[3];
    R32_ECC_DATA4 = data_x[4];
    R32_ECC_DATA5 = data_x[5];
    R32_ECC_DATA6 = data_x[6];
    R32_ECC_DATA7 = data_x[7];

    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MODADD;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MODADD | RB_ECC_START_CAL;
    while ((R8_ECC_CTRL_B2 & RB_ECC_CAL_DONE) == 0)
    {
        overtime++;
        if (overtime > 32)
        {
            R8_ECC_CTRL_B1 = 0;
            break;
        }
    }

    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;

    res[0] = R32_ECC_DATA0;
    res[1] = R32_ECC_DATA1;
    res[2] = R32_ECC_DATA2;
    res[3] = R32_ECC_DATA3;
    res[4] = R32_ECC_DATA4;
    res[5] = R32_ECC_DATA5;
    res[6] = R32_ECC_DATA6;
    res[7] = R32_ECC_DATA7;
}

__HIGH_CODE
void ECC_Mod_Sub(uint32_t *data_x, uint32_t *data_y, uint32_t *res)
{
    uint32_t overtime = 0;
    R8_ECC_CTRL_B3 = 1;
    R32_ECC_DATA0 = data_y[0];
    R32_ECC_DATA1 = data_y[1];
    R32_ECC_DATA2 = data_y[2];
    R32_ECC_DATA3 = data_y[3];
    R32_ECC_DATA4 = data_y[4];
    R32_ECC_DATA5 = data_y[5];
    R32_ECC_DATA6 = data_y[6];
    R32_ECC_DATA7 = data_y[7];

    R8_ECC_CTRL_B3 = 0;
    R32_ECC_DATA0 = data_x[0];
    R32_ECC_DATA1 = data_x[1];
    R32_ECC_DATA2 = data_x[2];
    R32_ECC_DATA3 = data_x[3];
    R32_ECC_DATA4 = data_x[4];
    R32_ECC_DATA5 = data_x[5];
    R32_ECC_DATA6 = data_x[6];
    R32_ECC_DATA7 = data_x[7];

    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MODSUB;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MODSUB | RB_ECC_START_CAL;
    while ((R8_ECC_CTRL_B2 & RB_ECC_CAL_DONE) == 0)
    {
        overtime++;
        if (overtime > 32)
        {
            R8_ECC_CTRL_B1 = 0;
            break;
        }
    }
    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;

    res[0] = R32_ECC_DATA0;
    res[1] = R32_ECC_DATA1;
    res[2] = R32_ECC_DATA2;
    res[3] = R32_ECC_DATA3;
    res[4] = R32_ECC_DATA4;
    res[5] = R32_ECC_DATA5;
    res[6] = R32_ECC_DATA6;
    res[7] = R32_ECC_DATA7;
}

__HIGH_CODE
void ECC_Montgomery_Mod_Mul(uint32_t *data_x, uint32_t *data_y, uint32_t *res)
{
    uint32_t overtime = 0;
    R8_ECC_CTRL_B3 = 1;
    R32_ECC_DATA0 = data_y[0];
    R32_ECC_DATA1 = data_y[1];
    R32_ECC_DATA2 = data_y[2];
    R32_ECC_DATA3 = data_y[3];
    R32_ECC_DATA4 = data_y[4];
    R32_ECC_DATA5 = data_y[5];
    R32_ECC_DATA6 = data_y[6];
    R32_ECC_DATA7 = data_y[7];

    R8_ECC_CTRL_B3 = 0;
    R32_ECC_DATA0 = data_x[0];
    R32_ECC_DATA1 = data_x[1];
    R32_ECC_DATA2 = data_x[2];
    R32_ECC_DATA3 = data_x[3];
    R32_ECC_DATA4 = data_x[4];
    R32_ECC_DATA5 = data_x[5];
    R32_ECC_DATA6 = data_x[6];
    R32_ECC_DATA7 = data_x[7];

    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MONTGOMERY;
    R8_ECC_CTRL_B1 = RB_ECC_MODE_MONTGOMERY | RB_ECC_START_CAL;
    while ((R8_ECC_CTRL_B2 & RB_ECC_CAL_DONE) == 0)
    {
        overtime++;
        if (overtime > 64)
        {
            R8_ECC_CTRL_B1 = 0;
            break;
        }
    }
    R8_ECC_CTRL_B2 = RB_ECC_CAL_DONE;

    res[0] = R32_ECC_DATA0;
    res[1] = R32_ECC_DATA1;
    res[2] = R32_ECC_DATA2;
    res[3] = R32_ECC_DATA3;
    res[4] = R32_ECC_DATA4;
    res[5] = R32_ECC_DATA5;
    res[6] = R32_ECC_DATA6;
    res[7] = R32_ECC_DATA7;
}

__HIGH_CODE
void ECC_Montgomery_Point_Add(uint32_t *x1, uint32_t *y1, uint32_t *z1, uint32_t *x2, uint32_t *y2,
                              uint32_t *z2, uint32_t *x3, uint32_t *y3, uint32_t *z3)
{
    uint32_t z1_dou[8];
    uint32_t z2_dou[8];
    uint32_t t1[8];
    uint32_t t2[8];
    uint32_t t3[8];
    uint32_t t4[8];
    uint32_t t5[8];
    uint32_t t6[8];

    ECC_Montgomery_Mod_Mul(z2, z2, z2_dou);
    ECC_Montgomery_Mod_Mul(z2_dou, x1, t1);
    ECC_Montgomery_Mod_Mul(z1, z1, z1_dou);
    ECC_Montgomery_Mod_Mul(z1_dou, x2, t2);
    ECC_Montgomery_Mod_Mul(y1, z2, t3);
    ECC_Montgomery_Mod_Mul(t3, z2_dou, t3);
    ECC_Montgomery_Mod_Mul(y2, z1, t4);
    ECC_Montgomery_Mod_Mul(t4, z1_dou, t4);

    ECC_Mod_Sub(t2, t1, t5);
    ECC_Mod_Sub(t4, t3, t6);
    ECC_Montgomery_Mod_Mul(z1, z2, z3);
    ECC_Montgomery_Mod_Mul(z3, t5, z3);
    ECC_Montgomery_Mod_Mul(t5, t5, t2);
    ECC_Montgomery_Mod_Mul(t2, t5, t5);
    ECC_Montgomery_Mod_Mul(t1, t2, t1);
    ECC_Montgomery_Mod_Mul(t3, t5, t3);
    ECC_Montgomery_Mod_Mul(t6, t6, t4);
    ECC_Mod_Sub(t4, t5, x3);
    ECC_Mod_Sub(x3, t1, x3);
    ECC_Mod_Sub(x3, t1, x3);
    ECC_Mod_Sub(t1, x3, y3);
    ECC_Montgomery_Mod_Mul(t6, y3, y3);
    ECC_Mod_Sub(y3, t3, y3);
}

__HIGH_CODE
void ECC_Montgomery_Point_Double(uint32_t *x1, uint32_t *y1, uint32_t *z1, uint32_t *x3,
                                 uint32_t *y3, uint32_t *z3, uint32_t *a, uint32_t *R2)
{
    uint32_t t1[8];
    uint32_t t2[8];
    uint32_t t3[8];
    uint32_t t4[8];
    uint32_t a_mont[8];

    ECC_Montgomery_Mod_Mul(a, R2, a_mont);

    ECC_Montgomery_Mod_Mul(x1, x1, t1);
    ECC_Mod_Add(t1, t1, t2);
    ECC_Mod_Add(t1, t2, t1);
    ECC_Montgomery_Mod_Mul(z1, z1, t2);
    ECC_Montgomery_Mod_Mul(t2, t2, t2);

    ECC_Montgomery_Mod_Mul(y1, z1, z3);
    ECC_Mod_Add(z3, z3, z3);

    ECC_Montgomery_Mod_Mul(a_mont, t2, t2);

    ECC_Montgomery_Mod_Mul(y1, y1, t3);
    ECC_Montgomery_Mod_Mul(x1, t3, t4);
    ECC_Mod_Add(t1, t2, t2);
    ECC_Montgomery_Mod_Mul(t2, t2, x3);
    ECC_Mod_Add(t4, t4, t1);
    ECC_Mod_Add(t1, t1, t1);
    ECC_Mod_Add(t1, t1, t4);
    ECC_Montgomery_Mod_Mul(t3, t3, t3);
    ECC_Mod_Add(t3, t3, t3);
    ECC_Mod_Add(t3, t3, t3);
    ECC_Mod_Add(t3, t3, t3);
    ECC_Mod_Sub(x3, t4, x3);
    ECC_Mod_Sub(t1, x3, t1);
    ECC_Montgomery_Mod_Mul(t1, t2, t1);
    ECC_Mod_Sub(t1, t3, y3);
}

__HIGH_CODE
void ECC_Montgomery_ModReverse_Fermat(uint32_t *din, uint32_t *mul)
{
    uint32_t squ[8];
    uint16_t i;
    for (i = 0; i < 8; i++)
    {
        squ[i] = din[i];
        mul[i] = din[i];
    }

    for (i = 1; i < 256; i++)
    {
        ECC_Montgomery_Mod_Mul(squ, squ, squ);
        if (gs_p_2_select[i] == 1)
        {
            ECC_Montgomery_Mod_Mul(mul, squ, mul);
        }
    }
}

__HIGH_CODE
void ECC_Point_Mul(uint32_t *x1, uint32_t *y1, uint32_t *a, uint32_t *R2, uint8_t *k_buf)
{
    uint32_t x1m[8];
    uint32_t y1m[8];
    uint32_t z1m[8];
    uint32_t x2m[8];
    uint32_t y2m[8];
    uint32_t z2m[8];
    uint32_t z1m_2[8];
    uint32_t one[8];
    uint16_t j;
    uint8_t i;
    uint8_t flag = 0;

    one[0] = 0x1;
    one[1] = 0x0;
    one[2] = 0x0;
    one[3] = 0x0;
    one[4] = 0x0;
    one[5] = 0x0;
    one[6] = 0x0;
    one[7] = 0x0;

    ECC_Montgomery_Mod_Mul(x1, R2, x1m);
    ECC_Montgomery_Mod_Mul(y1, R2, y1m);
    ECC_Montgomery_Mod_Mul(one, R2, z1m);

    for (i = 0; i < 8; i++)
    {
        x2m[i] = x1m[i];
        y2m[i] = y1m[i];
        z2m[i] = z1m[i];
    }

    for (j = 0; j < 256; j++)
    {
        if (((k_buf[j / 8] >> (j % 8)) & 1) == 1)
        {
            if (flag == 1)
            {
                ECC_Montgomery_Point_Add(x1m, y1m, z1m, x2m, y2m, z2m, x1m, y1m, z1m);
            }
            else
            {
                for (i = 0; i < 8; i++)
                {
                    x1m[i] = x2m[i];
                    y1m[i] = y2m[i];
                    z1m[i] = z2m[i];
                }
                flag = 1;
            }
        }
        ECC_Montgomery_Point_Double(x2m, y2m, z2m, x2m, y2m, z2m, a, R2);
    }

    ECC_Montgomery_ModReverse_Fermat(z1m, z1m);

    ECC_Montgomery_Mod_Mul(z1m, z1m, z1m_2);
    ECC_Montgomery_Mod_Mul(z1m_2, z1m, z1m);
    ECC_Montgomery_Mod_Mul(x1m, z1m_2, x1m);
    ECC_Montgomery_Mod_Mul(y1m, z1m, y1m);
    ECC_Montgomery_Mod_Mul(x1m, one, x1);
    ECC_Montgomery_Mod_Mul(y1m, one, y1);
}

void ECC_Init(ECC_CURVE_SEL_t curve, uint8_t is_mod_n)
{
    uint8_t curve_select;

    R8_ECC_CTRL_B0 = RB_ECC_ALL_CLEAR;

    curve_select = curve & RB_ECC_CURVE_SEL;



    if (is_mod_n)
    {
        if(curve_select == ECC_CURVE_P192)
        {
            gs_p_2_select = gs_curve_p192_p_2_n;
        }
        else if(curve_select == ECC_CURVE_P224)
        {
            gs_p_2_select = gs_curve_p224_p_2_n;
        }
        else if(curve_select == ECC_CURVE_SECP256R1)
        {
            gs_p_2_select = gs_curve_p256r1_p_2_n;
        }
        else if(curve_select == ECC_CURVE_SECP256K1)
        {
            gs_p_2_select = gs_curve_p256k1_p_2_n;
        }
        R8_ECC_CTRL_B0 = (curve_select) | RB_ECC_N_SEL;
    }
    else
    {
        if(curve_select == ECC_CURVE_P192)
        {
            gs_p_2_select = gs_curve_p192_p_2;
        }
        else if(curve_select == ECC_CURVE_P224)
        {
            gs_p_2_select = gs_curve_p224_p_2;
        }
        else if(curve_select == ECC_CURVE_SECP256R1)
        {
            gs_p_2_select = gs_curve_p256r1_p_2;
        }
        else if(curve_select == ECC_CURVE_SECP256K1)
        {
            gs_p_2_select = gs_curve_p256k1_p_2;
        }
        R8_ECC_CTRL_B0 = (curve_select);
    }
}
