/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_adc.c
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2021/11/17
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#include "CH58x_common.h"

/*********************************************************************
 * @fn      ADC_DataCalib_Rough
 *
 * @brief   采样数据粗调,获取偏差值,必须先配置ADC后调用此函数获取校准值
 *
 * @param   none
 *
 * @return  偏差
 */
signed short ADC_DataCalib_Rough(void) // 采样数据粗调,获取偏差值
{
    uint16_t i;
    uint32_t sum = 0;
    uint8_t  ch = 0;   // 备份通道
    uint8_t  cfg = 0;   // 备份

    ch = R8_ADC_CHANNEL;
    cfg = R8_ADC_CFG;

    R8_ADC_CFG |= RB_ADC_OFS_TEST; // 进入测试模式
    R8_ADC_CFG &= ~RB_ADC_DIFF_EN; // 关闭差分

    R8_ADC_CONVERT |= RB_ADC_START;
    while(R8_ADC_CONVERT & RB_ADC_START);
    for(i = 0; i < 16; i++)
    {
        R8_ADC_CONVERT |= RB_ADC_START;
        while(R8_ADC_CONVERT & RB_ADC_START);
        sum += (~R16_ADC_DATA) & RB_ADC_DATA;
    }
    sum = (sum + 8) >> 4;

    R8_ADC_CFG = cfg;  // 恢复配置值
    R8_ADC_CHANNEL = ch;
    R8_ADC_CONVERT = R8_ADC_CONVERT;
    return (2048 - sum);
}

/*********************************************************************
 * @fn      ADC_RegDeinit
 *
 * @brief   ADC寄存器复位
 *
 * @return  none
 */
void ADC_RegDeinit(void)
{
    R8_ADC_CTRL_DMA = 0;
    R8_ADC_DMA_IF |= RB_ADC_IF_DMA_END | RB_ADC_IF_END_ADC;
    R32_ADC_DMA_CTRL = 0;
    R32_ADC_DMA_BEG = 0;
    R32_ADC_DMA_END = 0;
    R32_ADC_SCAN_CFG2 &= ~RB_ADC_SCAN_EN;
    R32_ADC_SCAN_CFG1 = 0;
    R32_ADC_SCAN_CFG2 &= ~(RB_ADC_SCAN_CH9 | RB_ADC_SCAN_CH10 | RB_ADC_SCAN_CH11 |
                           RB_ADC_SCAN_CH12 | RB_ADC_SCAN_CH13 | RB_ADC_SCAN_NUM_H |
                           RB_ADC_SCAN_EN | RB_ADC_SCAN_SEL | RB_ADC_IE_SCAN_END |
                           RB_ADC_SCAN_MASK_DIS | RB_ADC_IF_SCAN_END | RB_ADC_SCAN_NUM);
    R32_ADC_SCAN_CFG3 = 0;
    R32_ADC_SCAN_CFG4 = 0;
    R8_ADC_CFG = 0;
    R8_ADC_CHANNEL = 0;
    R8_ADC_CONVERT = 0;
    R8_TEM_SENSOR = 0;
}
/*********************************************************************
 * @fn      ADC_ExtSingleChSampInit
 *
 * @brief   外部信号单通道采样配置
 *
 * @param   sp  - refer to ADC_SampClkTypeDef
 * @param   ga  - refer to ADC_SignalPGATypeDef
 * @param   st  - refer to ADC_SampTimeTypeDef 
 *
 * @return  none
 */
void ADC_ExtSingleChSampInit(ADC_SampClkTypeDef sp, ADC_SignalPGATypeDef ga)
{
    R32_TKEY_CFG2 &= ~RB_TKEY_EN;
    R8_ADC_CFG = RB_ADC_POWER_ON | RB_ADC_BUF_EN | ((sp&0x03) << 6) | (ga << 4);
    R8_ADC_CONVERT &= ~ RB_ADC_SAMPLE_TIME;
    R8_ADC_CONVERT |= ADC_SAMPLE_TIME_128Cycles5<<4;
}

/*********************************************************************
 * @fn      ADC_ExtDiffChSampInit
 *
 * @brief   外部信号差分通道采样初始化
 *
 * @param   sp  - refer to ADC_SampClkTypeDef
 * @param   ga  - refer to ADC_SignalPGATypeDef
 *
 * @return  none
 */
void ADC_ExtDiffChSampInit(ADC_SampClkTypeDef sp, ADC_SignalPGATypeDef ga)
{
    R32_TKEY_CFG2 &= ~RB_TKEY_EN;
    R8_ADC_CFG = RB_ADC_POWER_ON | RB_ADC_BUF_EN | RB_ADC_DIFF_EN | (sp << 6) | (ga << 4);
    R8_ADC_CONVERT &= ~ RB_ADC_SAMPLE_TIME;
    R8_ADC_CONVERT |= ADC_SAMPLE_TIME_128Cycles5<<4;
}

/*********************************************************************
 * @fn      ADC_InterTSSampInit
 *
 * @brief   内置温度传感器采样初始化
 *
 * @param   none
 *
 * @return  none
 */
void ADC_InterTSSampInit(void)
{
    R32_TKEY_CFG2 &= ~RB_TKEY_EN;
    R8_TEM_SENSOR = RB_TEM_SEN_PWR_ON;
    R8_ADC_CHANNEL = CH_INTE_VTEMP;
    R8_ADC_CFG = RB_ADC_POWER_ON | RB_ADC_DIFF_EN |(SAMPLE_CLK_80_OR_104<<6) | (ADC_PGA_0 << 4);
    R8_ADC_CONVERT &= ~ RB_ADC_SAMPLE_TIME;
    R8_ADC_CONVERT |= ADC_SAMPLE_TIME_128Cycles5<<4;
}

/*********************************************************************
 * @fn      ADC_InterBATSampInit
 *
 * @brief   内置电池电压采样初始化
 *
 * @param   none
 *
 * @return  none
 */
void ADC_InterBATSampInit(void)
{
    R32_TKEY_CFG2 &= ~RB_TKEY_EN;
    R8_ADC_CHANNEL = CH_INTE_VBAT;
    R8_ADC_CFG = RB_ADC_POWER_ON | RB_ADC_BUF_EN|(SAMPLE_CLK_80_OR_104<<6) | (ADC_PGA_1_2 << 4); // 使用-6dB模式
    R8_ADC_CONVERT &= ~ RB_ADC_SAMPLE_TIME;
    R8_ADC_CONVERT |= ADC_SAMPLE_TIME_128Cycles5<<4;
}

/*********************************************************************
 * @fn      Touch_RegCfg
 *
 * @brief   触摸寄存器复位
 *
 * @param   none
 *
 * @return  none
 */
void Touch_RegDeinit(void)
{
    R32_TKEY_CFG2 &= ~RB_TKEY_EN;
    R32_TKEY_CFG2 &= ~(RB_TKEY_TRANS | RB_TKEY_CC | RB_TKEY_DISCHARGE | RB_TRANSFER_N | RB_TKEY_CTRANS_ACT);
    R32_TKEY_SEL &= ~RB_SEL_CS;
    R32_TKEY_SEL2 &= ~RB_TKEY_DRV_OUTEN;
    R8_TKEY_CFG &= ~(RB_TKEY_DRV_EN | RB_TKEY_AUTO_EN | RB_TKEY_RAND_EN);
}
/*********************************************************************
 * @fn      Touch_RegCfg
 *
 * @brief   触摸寄存器配置
 *
 * @param   cc              - 触摸按键电容充电时间
 * @param   trans           - 触摸按键电容电荷搬移时间
 * @param   transfer_n      - 搬移周期次数
 * @param   dischargetime   - 触摸按键外接电容放电时间
 * @param   sc              - 屏蔽通道选择
 * @param   s               - 驱动屏蔽使能
 *
 * @return  none
 */
void Touch_RegCfg( uint8_t cc, uint8_t trans, uint16_t transfer_n, uint8_t dischargetime, uint32_t sc, uint8_t s)
{
    R32_TKEY_CFG2 &=~ RB_TKEY_CC;
    R32_TKEY_CFG2 |= ( cc << 3 ) & RB_TKEY_CC;              //设置触摸按键电容充电时间
    R32_TKEY_CFG2 &=~ RB_TKEY_TRANS;
    R32_TKEY_CFG2 |= trans & RB_TKEY_TRANS;                 //设置搬移时间
    R32_TKEY_CFG2 &=~ RB_TRANSFER_N;
    R32_TKEY_CFG2 |= (transfer_n << 16) & RB_TRANSFER_N;    //设置单通道搬移次数
    R32_TKEY_CFG2 &=~ RB_TKEY_DISCHARGE;                   //ADC使能信号提前打开的时间
    R32_TKEY_CFG2 |= (dischargetime << 5) & RB_TKEY_DISCHARGE;
    R8_TKEY_CFG &=~ RB_TKEY_DRV_EN;
    if(s == DISABLE){
        R8_TKEY_CFG &=~ RB_TKEY_DRV_EN;
        R32_TKEY_SEL2 &= ~RB_TKEY_DRV_OUTEN;
    }else{
        R32_TKEY_SEL2 &= ~RB_TKEY_DRV_OUTEN;
        R32_TKEY_SEL2 |= sc & RB_TKEY_DRV_OUTEN;           //选择驱动屏蔽通道
        R8_TKEY_CFG |= RB_TKEY_DRV_EN;                          //使能驱动屏蔽
    }
    R32_TKEY_CFG2 |= RB_TKEY_EN;                                //使能TouchKey
}

/*********************************************************************
 * @fn      ADC_ExcutSingleConver
 *
 * @brief   ADC执行单次转换
 *
 * @param   none
 *
 * @return  ADC转换后的数据
 */
uint16_t ADC_ExcutSingleConver(void)
{
    R8_ADC_CONVERT |= RB_ADC_START;
    while(R8_ADC_CONVERT & RB_ADC_START);
    while(R8_ADC_CONVERT & RB_ADC_EOC_X);
    R8_ADC_DMA_IF |= RB_ADC_IF_END_ADC;
    return (R16_ADC_DATA & RB_ADC_DATA);
}

/*********************************************************************
 * @fn      TouchKey_ExcutSingleConver
 *
 * @brief   TouchKey转换后数据
 *
 * @param   channel      - 触摸通道选择
 *
 * @return  当前TouchKey等效数据
 */
uint16_t TouchKey_ExcutSingleConver(uint16_t channel)
{
    R32_TKEY_SEL &=~ RB_SEL_CS;
    R32_TKEY_SEL |= ( channel ) & RB_SEL_CS;                 //设置搬移通道

    R8_ADC_CONVERT |= RB_ADC_START;                         //ADC转换启动控制及状态
    R32_TKEY_CFG2 |= RB_TKEY_CTRANS_ACT;                    //触摸启动检测
    while(R8_ADC_CONVERT & RB_ADC_START);
    while(R8_ADC_CONVERT & RB_ADC_EOC_X);
    R8_ADC_DMA_IF |= RB_ADC_IF_END_ADC;
    return R16_ADC_DATA & RB_ADC_DATA;
}

/*********************************************************************
 * @fn      ADC_AutoConverCycle
 *
 * @brief   设置连续 ADC的周期
 *
 * @param   cycle   - 采样周期计算方法为(256-cycle)*16*Tsys
 *
 * @return  none
 */
void ADC_AutoConverCycle(uint8_t cycle)
{
    R8_ADC_AUTO_CYCLE = cycle;
}

/*********************************************************************
 * @fn      ADC_DMACfg
 *
 * @brief   配置DMA功能
 *
 * @param   s           - 是否打开DMA功能
 * @param   startAddr   - DMA 起始地址
 * @param   endAddr     - DMA 结束地址
 * @param   m           - 配置DMA模式
 *
 * @return  none
 */
void ADC_DMACfg(uint8_t s, uint32_t startAddr, uint32_t endAddr, ADC_DMAModeTypeDef m)
{
    if(s == DISABLE)
    {
        R8_ADC_CTRL_DMA &= ~(RB_ADC_DMA_ENABLE | RB_ADC_IE_DMA_END);
    }
    else
    {
        R32_ADC_DMA_BEG = startAddr&0x3FFFF;
        R32_ADC_DMA_END = endAddr&0x3FFFF;
        R8_ADC_CTRL_DMA |= RB_ADC_IE_DMA_END | RB_ADC_DMA_ENABLE;
        if(m)
        {
            R8_ADC_CTRL_DMA |= RB_ADC_DMA_LOOP;
        }
        else
        {
            R8_ADC_CTRL_DMA &= ~RB_ADC_DMA_LOOP;
            
        }
    }
}

/*********************************************************************
 * @fn      adc_to_temperature_celsius
 *
 * @brief   Convert ADC value to temperature(Celsius)
 *
 * @param   adc_val - adc value
 *
 * @return  temperature (Celsius)
 */

int adc_to_temperature_celsius(uint16_t adc_val)
{
    uint32_t C25 = 0;
    int      temp;

    C25 = (*((uint32_t*)ROM_CFG_TMP_25C));

    /* current temperature = standard temperature + (adc deviation * adc linearity coefficient) */ 
    temp = (((C25 >> 16) & 0xFFFF) ? ((C25 >> 16) & 0xFFFF) : 25) + \
        (adc_val - ((int)(C25 & 0xFFFF))) * 100 / 126;

    return (temp);
}

/*********************************************************************
 * @fn      ADC_VoltConverSignalPGA_MINUS_6dB
 *
 * @brief   -6dB增益时ADC单端采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverSignalPGA_MINUS_6dB(uint16_t adc_data)
{
    return (((int)adc_data*1200+512)/1024 - 1*1200);
}

/*********************************************************************
 * @fn      ADC_VoltConverSignalPGA_0dB
 *
 * @brief   0dB增益时ADC单端采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverSignalPGA_0dB(uint16_t adc_data)
{
    return (((int)adc_data*1200+1024)/2048);
}

/*********************************************************************
 * @fn      ADC_VoltConverDiffPGA_MINUS_6dB
 *
 * @brief   -6dB增益时ADC差分采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverDiffPGA_MINUS_6dB(uint16_t adc_data)
{
    return (((int)adc_data*1200+512)/1024 - 2*1200);
}

/*********************************************************************
 * @fn      ADC_VoltConverDiffPGA_0dB
 *
 * @brief   0dB增益时ADC差分采样值转换成电压(mV)
 *
 * @param   adc_data - ADC采样值
 *
 * @return  电压(mV)
 */
int ADC_VoltConverDiffPGA_0dB(uint16_t adc_data)
{
    return (((int)adc_data*1200+1024)/2048 - 1*1200);
}
