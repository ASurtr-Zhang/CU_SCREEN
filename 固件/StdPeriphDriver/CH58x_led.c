/********************************** (C) COPYRIGHT *******************************
* File Name          : ch58x_drv_ledc.c
* Author             : WCH
* Version            : V1.0
* Date               : 2024/11/20
* Description        : LED驱动相关
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#include "CH58x_common.h"

/*********************************************************************
 * @fn      LED_Controller_Init
 *
 * @brief   LED初始化
 *
 * @return  none
 */
void LED_Controller_Init(LED_OutModeTypeDef mode, uint8_t led_clk_div, LED_OutPolarTypeDef polar, LED_BitOrderTypeDef order)
{
    R8_LED_CLOCK_DIV  = led_clk_div;
    R8_LED_CTRL_MOD = RB_LED_ALL_CLEAR;
    R8_LED_CTRL_MOD = 0;
    R8_LED_CTRL_MOD |= (mode<<6)|(polar<<2)|(order);
}

/*********************************************************************
 * @fn      LED_DMACfg
 *
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址
 * @param   len         - DMA 发送长度
 * @param   m           - 配置DMA模式
 *
 * @return  none
 */
void LED_DMACfg(uint8_t s, uint32_t startAddr, uint16_t len, DMAModeTypeDef m)
{
    if(s == DISABLE)
    {
        R8_LED_CTRL_MOD &= ~RB_LED_DMA_EN;
    }
    else
    {
        R32_LED_DMA_BEG = ((uint32_t)(startAddr)& RB_LED_DMA_BEG);
        R16_LED_DMA_CNT = len;
        if(m)
        {
            R8_LED_CTRL_MOD1 = RB_LED_DMA_LOOP;
            R8_LED_CTRL_MOD |= RB_LED_DMA_EN;
        }
        else
        {
            R8_LED_CTRL_MOD1 = RB_IE_SEND_END;
            R8_LED_CTRL_MOD |= RB_LED_DMA_EN;
        }
    }
}
