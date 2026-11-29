/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_lcd.c
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2018/12/15
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#include "CH58x_common.h"
#include "CH58x_lcd.h"

/*******************************************************************************
* Function Name  : LCD_DefInit
* Description    : LCD段式屏驱动初始化配置
* Input          : duty 占空比
*                  bias 偏压比
* Return         : None
*******************************************************************************/
void LCD_Init(LCDDutyTypeDef duty, LCDBiasTypeDef bias)
{
    R32_PIN_IN_DIS = 0x0f|7<<7|1<<13|0xffff<<16;
    R32_PC_IN_DIS |= 0xf<<14;
    R16_PIN_CONFIG |= 0xff<<8;

    sys_safe_access_enable();
    R8_SAFE_DEBUG_CTRL |= RB_DEBUG_DIS;
    sys_safe_access_disable();
    R32_LCD_SEG_EN =0xffffffff;
    R8_LCD_CMD  |= RB_LCD_SYS_EN | RB_LCD_ON |
                   (LCD_CLK_128 << 5)  |
                   (duty << 3) |
                   (bias << 2);
}
