/********************************** (C) COPYRIGHT *******************************
* File Name          : CH58x_led.h
* Author             : WCH
* Version            : V1.0
* Date               : 2024/11/20
* Description        : LED驱动头文件
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#ifndef __CH58x_LED_H__
#define __CH58x_LED_H__

#ifdef __cplusplus
extern "C" {
#endif


/**
 * @brief  LED channel mode select
 */
typedef enum {
    LED_OUT_MODE_SINGLE = 0,  //data map to LED0
    LED_OUT_MODE_DOUBLE,      //data map to LED0,LED1
    LED_OUT_MODE_FOUR,        //data map to LED0,LED1,LED2,LED3
    LED_OUT_MODE_FOUR_EXT,    //data map to LED0,LED1, data_aux map to LED2,LED3
}LED_OutModeTypeDef;

/**
 * @brief  LED data output inverted
 */
typedef enum {
    LED_POLAR_STRAIGHT = 0,  	//直通，数据0输出0，数据1输出1
    LED_POLAR_INVERTED,  		//反相，数据0输出1，数据1输出0
}LED_OutPolarTypeDef;

/**
 * @brief  LED serial bit director select
 */
typedef enum {
    LED_BIT_ORDER_HSB = 0,  	//高位在前
    LED_BIT_ORDER_LSB,  		//低位在前
}LED_BitOrderTypeDef;

/**
 * @brief   LED输出使能
 */
#define  LED_ENABLE()   (R8_LED_CTRL_MOD |= RB_LED_OUT_EN)

/**
 * @brief   LED输出失能
 */
#define  LED_DISABLE()  (R8_LED_CTRL_MOD &= ~(RB_LED_OUT_EN))

/**
 * @brief   LED DMA使能
 */
#define  LED_DMA_ENABLE()   (R8_LED_CTRL_MOD |= RB_LED_DMA_EN)

/**
 * @brief   LED DMA失能
 */
#define  LED_DMA_DISABLE()  (R8_LED_CTRL_MOD &= ~(RB_LED_DMA_EN))

/**
 * @brief   清除LED中断标志
 *
 * @param   f       - refer to LED interrupt bit define
 */
#define LED_ClearITFlag(f)    (R16_LED_STATUS = f)

/**
 * @brief   查询LED中断标志状态
 *
 * @param   f       - refer to LED interrupt bit define
 */
#define LED_GetITFlag(f)      (R16_LED_STATUS & f)

/**
 * @brief   LED初始化
 */
void LED_Controller_Init(LED_OutModeTypeDef mode, uint8_t led_clk_div, LED_OutPolarTypeDef polar, LED_BitOrderTypeDef order);


/**
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址
 * @param   endAddr     - DMA 结束地址
 * @param   m           - 配置DMA模式
 */
void LED_DMACfg(uint8_t s, uint32_t startAddr, uint16_t len, DMAModeTypeDef m);


#ifdef __cplusplus
}
#endif

#endif  // __CH58x_LED_H__
