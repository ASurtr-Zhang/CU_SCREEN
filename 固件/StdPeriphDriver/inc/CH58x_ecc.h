/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_ecc.h
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2026/05/22
 * Description        : head file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2026 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#ifndef __CH58x_ECC_H__
#define __CH58x_ECC_H__

#ifdef __cplusplus
extern "C" {
#endif

#include "CH58x_common.h"

/* ECC */
#define R32_ECC_CTRL			(*((PUINT32V)0x4000FC00)) // RW

#define R8_ECC_CTRL_B0			(*((PUINT8V)0x4000FC00)) // RW

#define RB_ECC_N_SEL            (1 << 7)
#define RB_ECC_CURVE_SEL        (3 << 2)
#define RB_ECC_ALL_CLEAR        (1 << 0)

#define R8_ECC_CTRL_B1			(*((PUINT8V)0x4000FC01)) // RW

#define RB_ECC_INT_EN           (1 << 4)
#define RB_ECC_MODE_SEL         (3 << 1)
#define RB_ECC_START_CAL        (1 << 0)

#define RB_ECC_MODE_MODADD      (0 << 1)
#define RB_ECC_MODE_MODSUB      (1 << 1)
#define RB_ECC_MODE_MONTGOMERY  (2 << 1)
#define RB_ECC_MODE_ILLEGAL     (3 << 1)

#define R8_ECC_CTRL_B2			(*((PUINT8V)0x4000FC02)) // RW

#define RB_ECC_CAL_DONE         (1 << 0)

#define R8_ECC_CTRL_B3			(*((PUINT8V)0x4000FC03)) // RW

#define RB_ECC_DATA_SEL         (1 << 0)

#define R32_ECC_DATA0			(*((PUINT32V)0x4000FC10)) // RW
#define R32_ECC_DATA1			(*((PUINT32V)0x4000FC14)) // RW
#define R32_ECC_DATA2			(*((PUINT32V)0x4000FC18)) // RW
#define R32_ECC_DATA3			(*((PUINT32V)0x4000FC1C)) // RW
#define R32_ECC_DATA4			(*((PUINT32V)0x4000FC20)) // RW
#define R32_ECC_DATA5			(*((PUINT32V)0x4000FC24)) // RW
#define R32_ECC_DATA6			(*((PUINT32V)0x4000FC28)) // RW
#define R32_ECC_DATA7			(*((PUINT32V)0x4000FC2C)) // RW

typedef enum
{
    ECC_CURVE_P192 = (0 << 2),
    ECC_CURVE_P224 = (1 << 2),
    ECC_CURVE_SECP256R1 = (2 << 2),
    ECC_CURVE_SECP256K1 = (3 << 2),
} ECC_CURVE_SEL_t;

extern void ECC_Init(ECC_CURVE_SEL_t curve, uint8_t is_mod_n);

extern void ECC_Mod_Add(uint32_t *data_x, uint32_t *data_y, uint32_t *res);

extern void ECC_Mod_Sub(uint32_t *data_x, uint32_t *data_y, uint32_t *res);

extern void ECC_Montgomery_Mod_Mul(uint32_t *data_x, uint32_t *data_y, uint32_t *res);

extern void ECC_Montgomery_Point_Add(uint32_t *x1, uint32_t *y1, uint32_t *z1, uint32_t *x2, uint32_t *y2,
                              uint32_t *z2, uint32_t *x3, uint32_t *y3, uint32_t *z3);

extern void ECC_Montgomery_ModReverse_Fermat(uint32_t *din, uint32_t *mul);

extern void ECC_Montgomery_Point_Double(uint32_t *x1, uint32_t *y1, uint32_t *z1, uint32_t *x3,
                                 uint32_t *y3, uint32_t *z3, uint32_t *a, uint32_t *R2);

extern void ECC_Point_Mul(uint32_t *x1, uint32_t *y1, uint32_t *a, uint32_t *R2, uint8_t *k_buf);

#ifdef __cplusplus
}
#endif

#endif // __CH58x_ECC_H__
