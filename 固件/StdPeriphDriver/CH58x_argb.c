/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_argb.c
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2026/06/01
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/
#include "CH58x_common.h"


/*********************************************************************
 * @fn      ARGB_Init
 *
 * @brief   ARGB初始化
 *
 * @return  none
 */
void ARGB_Init(ARGB_EndianTypeDef endian, ARGB_ModeTypeDef m, uint16_t T_Bit, uint16_t T_1H, uint16_t T_0H, uint16_t T_Rst)
{
    R32_ARGB_DAT_ARR = T_Bit;   // 0/1码周期配置
    R32_ARGB_CCR = (T_1H << 16) | (T_0H & 0xFFF);  // T1H和T0H宽度
    R32_ARGB_RST_ARR = T_Rst; // RESET码宽度
    R32_ARGB_CTLR = R32_ARGB_CTLR&(~(RB_ARGB_MODE|RB_ARGB_LSB))|(m<<2)|(endian<<3);
}

/*********************************************************************
 * @fn      ARGB_DMACfg
 *
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址,地址必须2字节对齐
 * @param   endAddr     - DMA 结束地址,地址必须2字节对齐
 * @param   m           - 配置DMA模式
 *
 * @return  none
 */
void ARGB_DMACfg(uint8_t s, uint32_t startAddr, uint32_t endAddr, DMAModeTypeDef m)
{
    if(s == DISABLE)
    {
        R32_ARGB_CTLR &= ~RB_ARGB_DMAEN;
    }
    else
    {
        R32_ARGB_DMA_BEG = startAddr;
        R32_ARGB_DMA_END = endAddr;
        R32_ARGB_CTLR1 = R32_ARGB_DMA_END-R32_ARGB_DMA_BEG;
        if(m)
        {
            R32_ARGB_CTLR |= RB_ARGB_DMA_LOOP | RB_ARGB_DMAEN;
        }
        else
        {
            R32_ARGB_CTLR &= ~RB_ARGB_DMA_LOOP;
            R32_ARGB_CTLR |= RB_ARGB_DMAEN;
        }
    }
}

/*********************************************************************
 * @fn      HSV_to_RGB
 *
 * @brief   标准 HSV 转 RGB 函数（H:0-360, S:0-255, V:0-255）
 *
 * @return  uint32_t - 输出 0xRRGGBB
 */
uint32_t HSV_to_RGB(uint16_t hue, uint8_t sat, uint8_t val)
{
    uint8_t r, g, b;

    if (sat == 0) {
        r = g = b = val;
        return ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
    }

    uint8_t region = hue / 60;            // 6 个扇区 (0~5)
    uint8_t remainder = (hue % 60) * 255 / 60; // 映射到 0~255
    uint8_t p = (val * (255 - sat)) / 255;
    uint8_t q = (val * (255 - (sat * remainder) / 255)) / 255;
    uint8_t t = (val * (255 - ((sat * (255 - remainder)) / 255))) / 255;

    switch (region) {
        case 0:  r = val; g = t;   b = p;   break;
        case 1:  r = q;   g = val; b = p;   break;
        case 2:  r = p;   g = val; b = t;   break;
        case 3:  r = p;   g = q;   b = val; break;
        case 4:  r = t;   g = p;   b = val; break;
        default: r = val; g = p;   b = q;   break; // case 5
    }
    return ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
}
