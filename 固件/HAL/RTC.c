/********************************** (C) COPYRIGHT *******************************
 * File Name          : RTC.c
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2022/01/18
 * Description        : RTC配置及其初始化
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

/******************************************************************************/
/* 头文件包含 */
#include "HAL.h"

/*********************************************************************
 * CONSTANTS
 */
#define RTC_INIT_TIME_HOUR      0
#define RTC_INIT_TIME_MINUTE    0
#define RTC_INIT_TIME_SECEND    0

/***************************************************
 * Global variables
 */
volatile uint32_t RTCTigFlag;

#if RF_8K

/*********************************************************************
 * @fn      TMR3_IRQHandler
 *
 * @brief   TMR0中断函数
 *
 * @return  none
 */
__INTERRUPT
__HIGH_CODE
void TMR3_IRQHandler(void) // TMR3
{
    uint32_t trig_time;

    TMR3_ClearITFlag(TMR0_3_IT_CYC_END); // 清除中断标志
    if( !TMOS_TimerIRQHandler( &trig_time )  )
    {
        if( trig_time )
        {
            R32_TMR3_CNT_END = trig_time;
            R8_TMR3_CTRL_MOD = RB_TMR_ALL_CLEAR;
            R8_TMR3_CTRL_MOD = RB_TMR_COUNT_EN;
        }
        else
        {
            PRINT("!!!!!!!!!!!!!!!!!! warn \n");
        }
    }
}

/*
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
static uint32_t SYS_GetClock1Value(void)
{
    return SysTick->CNT;
}
__HIGH_CODE
static void SYS_SetClock1PendingIRQ(void)
{
    PFIC_SetPendingIRQ( TMR3_IRQn );
}
__HIGH_CODE
static void SYS_SetTignOffest( int32_t val )
{
    R32_TMR3_CNT_END += (val);
}

#endif

/*******************************************************************************
 * @fn      RTC_SetTignTime
 *
 * @brief   配置RTC触发时间
 *
 * @param   time    - 触发时间.
 *
 * @return  None.
 */
__HIGH_CODE
void RTC_SetTignTime(uint32_t time)
{
    sys_safe_access_enable();
    R32_RTC_TRIG = time;
    sys_safe_access_disable();
    RTCTigFlag = 0;
}

/*******************************************************************************
 * @fn      RTC_IRQHandler
 *
 * @brief   RTC中断处理
 *
 * @param   None.
 *
 * @return  None.
 */
__INTERRUPT
__HIGH_CODE
void RTC_IRQHandler(void)
{
    uint32_t trig_time;

    if( R8_RTC_FLAG_CTRL&(RB_RTC_TRIG_FLAG|RB_RTC_TMR_FLAG) )
    {
        RTCTigFlag = 1;
        R8_RTC_FLAG_CTRL =(RB_RTC_TMR_CLR|RB_RTC_TRIG_CLR);
    }
    else
    {
        if( !TMOS_TimerIRQHandler( &trig_time ) )
        {
            if( trig_time >= 0xA8C00000 )
            {
                trig_time -= 0xA8C00000;
            }
            R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG1;
            R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG2;
            __nop();__nop();
            R32_RTC_TRIG1 = trig_time;
    //        PRINT("@%x\n",trig_time-R32_RTC_CNT_32K);
    //        per_trig = trig_time;
        }
        R8_RTC_FLAG_CTRL1 = RB_RTC_TRIG_CLR1;
    }
}

/*******************************************************************************
 * @fn      SYS_GetClockValue
 *
 * @brief   获取RTC当前计数值
 *
 * @param   None.
 *
 * @return  None.
 */
__HIGH_CODE
static uint32_t SYS_GetClockValue(void)
{
    volatile uint32_t i;

    do
    {
        i = R32_RTC_CNT_32K;
    } while(i != R32_RTC_CNT_32K);

    return (i);
}
__HIGH_CODE
static void SYS_SetPendingIRQ(void)
{
    PFIC_SetPendingIRQ( RTC_IRQn );
}

/*******************************************************************************
 * @fn      HAL_Time0Init
 *
 * @brief   系统定时器初始化
 *
 * @param   None.
 *
 * @return  None.
 */
void HAL_TimeInit(void)
{
    bleClockConfig_t conf={0};
#if(CLK_OSC32K)
    sys_safe_access_enable();
    R8_CK32K_CONFIG &= ~(RB_CLK_OSC32K_XT | RB_CLK_XT32K_PON);
    sys_safe_access_disable();
    sys_safe_access_enable();
    R8_CK32K_CONFIG |= RB_CLK_INT32K_PON;
    sys_safe_access_disable();
    LSECFG_Current(LSE_RCur_100);
    Lib_Calibration_LSI();
    Lib_Calibration_LSI();
#else
    sys_safe_access_enable();
    R8_CK32K_CONFIG &= ~RB_CLK_INT32K_PON;
    sys_safe_access_disable();
    sys_safe_access_enable();
    R8_CK32K_CONFIG |= RB_CLK_OSC32K_XT | RB_CLK_XT32K_PON;
    sys_safe_access_disable();
#endif
    RTC_InitTime(2020, 1, 1, 0, 0, 0); //RTC时钟初始化当前时间

    tmos_memset( &conf, 0, sizeof(bleClockConfig_t) );
    conf.ClockAccuracy = CLK_OSC32K ? 1000 : 50;
    conf.ClockFrequency = CAB_LSIFQ;
    conf.ClockMaxCount = RTC_MAX_COUNT;
    conf.getClockValue = SYS_GetClockValue;
    conf.SetPendingIRQ = SYS_SetPendingIRQ;

#if RF_8K
    // rf-8k 通信时间相关配置
    conf.Clock1Frequency = GetSysClock( )/1000;
    conf.getClock1Value = SYS_GetClock1Value;
    conf.SetClock1PendingIRQ = SYS_SetClock1PendingIRQ;
    conf.SetTign = SYS_SetTignOffest;
    TMR3_ITCfg(ENABLE, TMR0_3_IT_CYC_END); // 开启中断
    PFIC_EnableIRQ(TMR3_IRQn);
#endif

    R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG1;
    R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG2;
    __nop();__nop();
    R8_RTC_MODE_CTRL1  |= RB_RTC_TRIG_EN1;  // 触发模式
    R8_SAFE_ACCESS_SIG = 0;
    R8_RTC_FLAG_CTRL = RB_RTC_TMR_CLR|RB_RTC_TRIG_CLR;
    R8_RTC_FLAG_CTRL1 = RB_RTC_TRIG_CLR1;
    PFIC_EnableIRQ(RTC_IRQn);

    TMOS_TimerInit( &conf );

}

/******************************** endfile @ time ******************************/
