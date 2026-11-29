/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_argb.h
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2026/06/01
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/
#ifndef INC_CH58X_ARGB_H_
#define INC_CH58X_ARGB_H_

/**
 * @brief  argb endian define
 */
typedef enum
{
    ENDIAN_HSB = 0,     // 高位数据先发送
    ENDIAN_LSB,         // 低位数据先发送
} ARGB_EndianTypeDef;

/**
 * @brief  argb mode define
 */
typedef enum
{
    MODE_RESET = 0,     // 先发reset码再发数据
    MODE_DATA,          // 先发数据再发reset码
} ARGB_ModeTypeDef;

/**
 * @brief  ARGB初始化
 */
void ARGB_Init(ARGB_EndianTypeDef endian, ARGB_ModeTypeDef m, uint16_t T_Bit, uint16_t T_1H, uint16_t T_0H, uint16_t T_Rst);

/**
 * @brief   中断配置
 *
 * @param   s       - 使能/关闭
 * @param   f       - refer to ARGB interrupt bit define
 */
#define ARGB_ITCfg(s, f)         ((s) ? (R32_ARGB_CTLR |= f) : (R32_ARGB_CTLR &= ~f))

/**
 * @brief   清除中断标志
 *
 * @param   f       - refer to ARGB interrupt bit define
 */
#define ARGB_ClearITFlag(f)      (R32_ARGB_STAT = f)

/**
 * @brief   查询中断标志状态
 *
 * @param   f       - refer to ARGB interrupt bit define
 */
#define ARGB_GetITFlag(f)        (R32_ARGB_STAT & f)

/**
 * @brief   关闭 ARGB
 */
#define ARGB_Disable()           (R32_ARGB_CTLR &= ~RB_ARGB_TE)

/**
 * @brief   开启 ARGB
 */
#define ARGB_Enable()            (R32_ARGB_CTLR |= RB_ARGB_TE)

/**
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址,地址必须2字节对齐
 * @param   endAddr     - DMA 结束地址,地址必须2字节对齐
 * @param   m           - 配置DMA模式
 */
void ARGB_DMACfg(uint8_t s, uint32_t startAddr, uint32_t endAddr, DMAModeTypeDef m);

/**
 * @brief   设置发送数据字节数
 *
 * @param   d       - 有效数据字节数
 */
#define ARGB_SetLen(d)          (R32_ARGB_CTLR1 = d)

/**
 * @brief  标准 HSV 转 RGB 函数（H:0-360, S:0-255, V:0-255）
 */
uint32_t HSV_to_RGB(uint16_t hue, uint8_t sat, uint8_t val);

#endif /* INC_CH58X_ARGB_H_ */
