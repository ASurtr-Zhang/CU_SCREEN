/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_adc.h
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2021/11/17
 * Description        : head file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#ifndef __CH58x_ADC_H__
#define __CH58x_ADC_H__

#ifdef __cplusplus
extern "C" {
#endif

#define ROM_CFG_TMP_25C    0x7F014

/**
 * @brief  adc single channel define
 */
typedef enum
{
    CH_EXTIN_0 = 0,   // ADC 外部模拟通道 0
    CH_EXTIN_1,       // ADC 外部模拟通道 1
    CH_EXTIN_2,       // ADC 外部模拟通道 2
    CH_EXTIN_3,       // ADC 外部模拟通道 3
    CH_EXTIN_4,       // ADC 外部模拟通道 4
    CH_EXTIN_5,       // ADC 外部模拟通道 5
    CH_EXTIN_6,       // ADC 外部模拟通道 6
    CH_EXTIN_7,       // ADC 外部模拟通道 7
    CH_EXTIN_8,       // ADC 外部模拟通道 8
    CH_EXTIN_9,       // ADC 外部模拟通道 9
    CH_EXTIN_10,      // ADC 外部模拟通道 10
    CH_EXTIN_11,      // ADC 外部模拟通道 11
    CH_EXTIN_12,      // ADC 外部模拟通道 12
    CH_EXTIN_13,      // ADC 外部模拟通道 13
    CH_EXTIN_14,      // ADC 外部模拟通道 14
    CH_EXTIN_15,      // ADC 外部模拟通道 15
    CH_EXTIN_16,      // ADC 外部模拟通道 16
    CH_EXTIN_17,      // ADC 外部模拟通道 17
    CH_EXTIN_18,      // ADC 外部模拟通道 18
    CH_EXTIN_19,      // ADC 外部模拟通道 19
    CH_EXTIN_20,      // ADC 外部模拟通道 20
    CH_EXTIN_21,      // ADC 外部模拟通道 21


    CH_INTE_VBAT = 0x16,  // ADC 内部电池检测通道 22
    CH_INTE_VTEMP = 0x17, // ADC 内部温度传感器检测通道 23
    CH_INTE_NFC = 0x18,   // NFC 内部信号检测通道 24

} ADC_SingleChannelTypeDef;

/**
 * @brief  adc differential channel define
 */
typedef enum
{
    CH_DIFF_0_2 = 0, // ADC 差分通道 #0-#2
    CH_DIFF_1_3,     // ADC 差分通道 #1-#3

} ADC_DiffChannelTypeDef;

/**
 * @brief  adc sampling clock, depends on R16_CLK_SYS_CFG[9] = 1/0
 */
typedef enum
{
    SAMPLE_CLK_96_OR_124_8=0,  // 96/124.8M 采样频率 R8_PLL_CONFIG[7]=0(即PLL=480M)时为96M，反之为124.8M，下同
    SAMPLE_CLK_80_OR_104,     // 80/104M 采样频率
    SAMPLE_CLK_160,      // 160M 采样频率   R8_PLL_CONFIG[7]=1(即PLL=624M)时不可用
    SAMPLE_CLK_120_OR_156   // 120/156M 采样频率  
} ADC_SampClkTypeDef;

/**
 * @brief  adc sampling time
 */
typedef enum
{
    ADC_SAMPLE_TIME_14Cycles5 = 0,  // 14.5*Tadc
    ADC_SAMPLE_TIME_19Cycles5,      // 19.5*Tadc
    ADC_SAMPLE_TIME_22Cycles5,      // 22.5*Tadc
    ADC_SAMPLE_TIME_27Cycles5,      // 27.5*Tadc
    ADC_SAMPLE_TIME_32Cycles5,      // 32.5*Tadc
    ADC_SAMPLE_TIME_40Cycles5,      // 40.5*Tadc
    ADC_SAMPLE_TIME_67Cycles5,      // 67.5*Tadc
    ADC_SAMPLE_TIME_128Cycles5      // 128.5*Tadc
} ADC_SampTimeTypeDef;
/**
 * @brief  adc signal PGA
 */
typedef enum
{
    ADC_PGA_1_2,        // -6dB, 1/2倍
    ADC_PGA_0,          // 0dB, 1倍，无增益
} ADC_SignalPGATypeDef;

/**
 * @brief  Configuration DMA mode
 */
typedef enum
{
    ADC_Mode_Single = 0, // 单次模式
    ADC_Mode_LOOP,       // 循环模式
} ADC_DMAModeTypeDef;


#define TOUCH_CX_ChannelCfg(d)      (R8_ADC_CHANNEL = d)
#define TOUCH_CH_0                  (1 << CH_EXTIN_0)
#define TOUCH_CH_1                  (1 << CH_EXTIN_1)
#define TOUCH_CH_2                  (1 << CH_EXTIN_2)
#define TOUCH_CH_3                  (1 << CH_EXTIN_3)
#define TOUCH_CH_4                  (1 << CH_EXTIN_4)
#define TOUCH_CH_5                  (1 << CH_EXTIN_5)
#define TOUCH_CH_6                  (1 << CH_EXTIN_6)
#define TOUCH_CH_7                  (1 << CH_EXTIN_7)
#define TOUCH_CH_8                  (1 << CH_EXTIN_8)
#define TOUCH_CH_9                  (1 << CH_EXTIN_9)
#define TOUCH_CH_10                 (1 << CH_EXTIN_10)
#define TOUCH_CH_11                 (1 << CH_EXTIN_11)
#define TOUCH_CH_12                 (1 << CH_EXTIN_12)
#define TOUCH_CH_13                 (1 << CH_EXTIN_13)
#define TOUCH_CH_14                 (1 << CH_EXTIN_14)
#define TOUCH_CH_15                 (1 << CH_EXTIN_15)
#define TOUCH_CH_16                 (1 << CH_EXTIN_16)
#define TOUCH_CH_17                 (1 << CH_EXTIN_17)
#define TOUCH_CH_18                 (1 << CH_EXTIN_18)
#define TOUCH_CH_19                 (1 << CH_EXTIN_19)
#define TOUCH_CH_20                 (1 << CH_EXTIN_20)
#define TOUCH_CH_21                 (1 << CH_EXTIN_21)
/**
 * @brief  Touch capacitor charging cycle
 */
typedef enum
{
    TKEY_CC_1Tsys = 0,   // 1Tsys
    TKEY_CC_3Tsys,       // 3Tsys
    TKEY_CC_5Tsys,       // 5Tsys
    TKEY_CC_7Tsys,       // 7Tsys
} TKEY_CCTypeDef;

/**
 * @brief  TouchKey capacitor charge transfer time
 */
typedef enum
{
    TKEY_TRANS_1Tsys = 0,   // 1Tsys
    TKEY_TRANS_4Tsys,       // 4Tsys
    TKEY_TRANS_8Tsys,       // 8Tsys
    TKEY_TRANS_12Tsys,      // 12Tsys
    TKEY_TRANS_16Tsys,      // 16Tsys
    TKEY_TRANS_20Tsys,      // 20Tsys
    TKEY_TRANS_24Tsys,      // 24Tsys
    TKEY_TRANS_28Tsys,      // 28C
} TKEY_TRANSTypeDef;

/**
 * @brief  TouchKey start ADC time select in advance
 */
typedef enum
{
    TKEY_DISCHARGE_TIME_16 = 0,   // 16Tsys
    TKEY_DISCHARGE_TIME_32,       // 32Tsys
    TKEY_DISCHARGE_TIME_64,       // 64Tsys
    TKEY_DISCHARGE_TIME_128,      // 128Tsys
} TKEY_DischargeTimeTypeDef;
/**
 * @brief   设置 ADC 采样通道
 *
 * @param   d   - refer to ADC_SingleChannelTypeDef
 */
#define ADC_ChannelCfg(d)      (R8_ADC_CHANNEL = d)

/**
 * @brief   设置 ADC 采样时钟
 *
 * @param   d   - refer to ADC_SampClkTypeDef
 */
#define ADC_SampClkCfg(d)      (R8_ADC_CFG = R8_ADC_CFG & (~RB_ADC_CLK_DIV) | (d << 6))

/**
 * @brief   设置 ADC 采样时间
 *
 * @param   d   - refer to ADC_SampTimeTypeDef
 */
#define ADC_SampTimeCfg(d)      (R8_ADC_CONVERT = R8_ADC_CONVERT & (~RB_ADC_SAMPLE_TIME) | (d << 4))

/**
 * @brief   设置 ADC 信号增益
 *
 * @param   d   - refer to ADC_SignalPGATypeDef
 */
#define ADC_PGACfg(d)          (R8_ADC_CFG = R8_ADC_CFG & (~RB_ADC_PGA_GAIN) | (d << 4))

/**
 * @brief   设置内部温度传感器校准值
 *
 * @param   d   - 校准值
 */
#define ADC_TempCalibCfg(d)    (R8_TEM_SENSOR = R8_TEM_SENSOR & (~RB_TEM_SEN_CALIB) | d)

/*********************************************************************
 * @fn      ADC_RegDeinit
 *
 * @brief   ADC寄存器初始化
 *
 * @return  none
 */
void ADC_RegDeinit(void);

/**
 * @brief   外部信号单通道采样初始化
 *
 * @param   sp  - refer to ADC_SampClkTypeDef
 * @param   ga  - refer to ADC_SignalPGATypeDef
 */
void ADC_ExtSingleChSampInit(ADC_SampClkTypeDef sp, ADC_SignalPGATypeDef ga);

/**
 * @brief   外部信号差分通道采样初始化
 *
 * @param   sp  - refer to ADC_SampClkTypeDef
 * @param   ga  - refer to ADC_SignalPGATypeDef
 */
void ADC_ExtDiffChSampInit(ADC_SampClkTypeDef sp, ADC_SignalPGATypeDef ga);

/*********************************************************************
 * @fn      Touch_RegCfg
 *
 * @brief   触摸寄存器初始化
 *
 * @param   none
 *
 * @return  none
 */
void Touch_RegDeinit(void);

/**
 * @brief   触摸寄存器初始化
 *
 * @param   cc              - 触摸按键电容充电时间
 * @param   trans           - 触摸按键电容电荷搬移时间
 * @param   transfer_n      - 搬移周期次数
 * @param   dischargetime   - 触摸按键外接电容放电时间
 * @param   sc              - 屏蔽通道选择
 * @param   s               - 驱动屏蔽使能
 */
void Touch_RegCfg( uint8_t cc, uint8_t trans, uint16_t transfer_n, uint8_t dischargetime, uint32_t sc, uint8_t s);



/**
 * @brief   内置温度传感器采样初始化
 */
void ADC_InterTSSampInit(void);

/**
 * @brief   关闭温度传感器电源
 */
#define ADC_DisableTSPower()    (R8_TEM_SENSOR = 0)

/**
 * @brief   内置电池电压采样初始化
 */
void ADC_InterBATSampInit(void);

/**
 * @brief   ADC执行单次转换
 *
 * @return  ADC转换后的数据
 */
uint16_t ADC_ExcutSingleConver(void);

/**
 * @brief   采样数据粗调,获取偏差值,必须先配置ADC后调用此函数获取校准值
 *
 * @return  偏差
 */
signed short ADC_DataCalib_Rough(void);

/**
 * @brief   TouchKey执行单次转换
 *
 * @param   channel      - 触摸通道选择
 *
 * @return  TouchKey转换后的数据
 */
uint16_t TouchKey_ExcutSingleConver(uint16_t channel);

/**
 * @brief   设置连续 ADC的周期
 *
 * @param   cycle   - 单位为 16个系统时钟
 */
void ADC_AutoConverCycle(uint8_t cycle);

/**
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址
 * @param   endAddr     - DMA 结束地址
 * @param   m           - 配置DMA模式
 */
void ADC_DMACfg(uint8_t s, uint32_t startAddr, uint32_t endAddr, ADC_DMAModeTypeDef m);

/**
 * @brief   Convert ADC value to temperature(Celsius)
 *
 * @param   adc_val - adc value
 *
 * @return  temperature (Celsius)
 */
int adc_to_temperature_celsius(uint16_t adc_val);

/**
 * @brief   -6dB增益时ADC单端采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverSignalPGA_MINUS_6dB(uint16_t adc_data);

/**
 * @brief   0dB增益时ADC单端采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverSignalPGA_0dB(uint16_t adc_data);

/**
 * @brief   -6dB增益时ADC差分采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverDiffPGA_MINUS_6dB(uint16_t adc_data);

/**
 * @brief   0dB增益时ADC差分采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverDiffPGA_0dB(uint16_t adc_data);


/**
 * @brief   获取ADC转换值
 *
 * @return  ADC转换值
 */
#define ADC_ReadConverValue()     (R16_ADC_DATA)

/**
 * @brief   ADC执行单次转换
 */
#define ADC_StartUp()             (R8_ADC_CONVERT |= RB_ADC_START)

/**
 * @brief   获取ADC中断状态
 */
#define ADC_GetITStatus()         (R8_ADC_INT_FLAG & RB_ADC_IF_EOC)

/**
 * @brief   清除ADC中断标志
 */
#define ADC_ClearITFlag()         (R8_ADC_CONVERT = R8_ADC_CONVERT)

/**
 * @brief   获取ADC DMA完成状态
 */
#define ADC_GetDMAStatus()        (R8_ADC_DMA_IF & RB_ADC_IF_DMA_END)

/**
 * @brief   清除ADC DMA完成标志
 */
#define ADC_ClearDMAFlag()        (R8_ADC_DMA_IF |= RB_ADC_IF_DMA_END)

/**
 * @brief   使能定时间隔自动连续 ADC,自动开始转换
 */
#define ADC_StartAutoDMA()        (R8_ADC_CTRL_DMA |= RB_ADC_AUTO_EN)

/**
 * @brief   关闭定时间隔自动连续 ADC
 */
#define ADC_StopAutoDMA()         (R8_ADC_CTRL_DMA &= ~RB_ADC_AUTO_EN)

/**
 * @brief   使能连续转换 ADC,再执行ADC_StartUp后开始转换
 */
#define ADC_StartContDMA()        (R8_ADC_CTRL_DMA |= RB_ADC_CONT_EN)

/**
 * @brief   关闭连续转换 ADC
 */
#define ADC_StopContDMA()         (R8_ADC_CTRL_DMA &= ~RB_ADC_CONT_EN)

/**
 * @brief   关闭ADC电源
 */
#define ADC_DisablePower()        (R8_ADC_CFG &= ~RB_ADC_POWER_ON)

/* Charge-transfer TouchKey helper macros (CH587/CH595 architecture) */
#define TKEY_CTRANS_START()       ( R32_TKEY_CFG2 |= RB_TKEY_CTRANS_ACT )
#define TKEY_Enable()             ( R32_TKEY_CFG2 |= RB_TKEY_EN )
#define TKEY_Disable()            ( R32_TKEY_CFG2 &= ~RB_TKEY_EN )

#ifdef __cplusplus
}
#endif

#endif // __CH58x_ADC_H__
