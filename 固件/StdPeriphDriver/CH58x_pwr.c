/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_pwr.c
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
 * @fn      PWR_DCDCCfg
 *
 * @brief   启用内部DC/DC电源，用于节约系统功耗
 *
 * @param   s       - 是否打开DCDC电源
 *
 * @return  none
 */
__HIGH_CODE
void PWR_DCDCCfg(FunctionalState s)
{
    uint16_t adj = R16_AUX_POWER_ADJ;
    uint16_t plan = R16_POWER_PLAN;

    if(s == DISABLE)
    {
        
        adj &= ~RB_DCDC_CHARGE;
        plan &= ~(RB_PWR_DCDC_EN | RB_PWR_DCDC_PRE); // 旁路 DC/DC
        sys_safe_access_enable();
        R16_AUX_POWER_ADJ = adj;
        R16_POWER_PLAN = plan;
        sys_safe_access_disable();
    }
    else
    {
        adj |= RB_DCDC_CHARGE;
        plan |= RB_PWR_DCDC_PRE;
        sys_safe_access_enable();
        R16_AUX_POWER_ADJ = adj;
        R16_POWER_PLAN = plan;
        sys_safe_access_disable();
        DelayUs(10);
        sys_safe_access_enable();
        R16_POWER_PLAN |= RB_PWR_DCDC_EN;
        sys_safe_access_disable();
    }
}

/*********************************************************************
 * @fn      PWR_UnitModCfg
 *
 * @brief   可控单元模块的电源控制
 *
 * @param   s       - 是否打开电源
 * @param   unit    - please refer to unit of controllable power supply
 *
 * @return  none
 */
void PWR_UnitModCfg(FunctionalState s, uint8_t unit)
{
    uint8_t ck32k_cfg = R8_CK32K_CONFIG;

    if(s == DISABLE) //关闭
    {
        ck32k_cfg &= ~(unit & 0x03);
    }
    else //打开
    {
        ck32k_cfg |= (unit & 0x03);
    }

    sys_safe_access_enable();
    R8_CK32K_CONFIG = ck32k_cfg;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      PWR_SafeClkCfg
 *
 * @brief   安全访问时钟控制位
 *
 * @param   s       - 是否打开对应外设时钟
 * @param   perph   - please refer to SAFE CLK control bit define
 *
 * @return  none
 */
void PWR_SafeClkCfg(FunctionalState s, uint16_t perph)
{
    uint32_t sleep_ctrl = R8_SAFE_CLK_CTRL;

    if(s == DISABLE)
    {
        sleep_ctrl |= perph;
    }
    else
    {
        sleep_ctrl &= ~perph;
    }

    sys_safe_access_enable();
    R8_SAFE_CLK_CTRL = sleep_ctrl;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      PWR_PeriphClkCfg
 *
 * @brief   外设时钟控制位，注意：如果要关闭外设时钟，必须要先关闭对应外设的中断
 *
 * @param   s       - 是否打开对应外设时钟
 * @param   perph   - please refer to Peripher CLK control bit define
 *
 * @return  none
 */
void PWR_PeriphClkCfg(FunctionalState s, uint16_t perph)
{
    uint32_t sleep_ctrl = R32_SLEEP_CONTROL;

    if(s == DISABLE)
    {
        sleep_ctrl |= perph;
    }
    else
    {
        sleep_ctrl &= ~perph;
    }

    sys_safe_access_enable();
    R32_SLEEP_CONTROL = sleep_ctrl;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      PWR_PeriphWakeUpCfg
 *
 * @brief   睡眠唤醒源配置
 *
 * @param   s       - 是否打开此外设睡眠唤醒功能
 * @param   perph   - 需要设置的唤醒源
 *                    RB_SLP_USB_WAKE   -  USBFS 为唤醒源
 *                    RB_SLP_USB2_WAKE  -  USBHS 为唤醒源
 *                    RB_SLP_RTC_WAKE   -  RTC 为唤醒源
 *                    RB_SLP_GPIO_WAKE  -  GPIO 为唤醒源
 *                    RB_SLP_BAT_WAKE   -  BAT 为唤醒源
 *                    RB_GPIO_EDGE_WAKE -  GPIO不论上沿还是下沿都能唤醒
 * @param   mode    - refer to WakeUP_ModeypeDef
 *
 * @return  none
 */
void PWR_PeriphWakeUpCfg(FunctionalState s, uint8_t perph, WakeUP_ModeypeDef mode)
{
    uint8_t m;

    if(s == DISABLE)
    {
        sys_safe_access_enable();
        R8_SLP_WAKE_CTRL &= ~perph;
        sys_safe_access_disable();
    }
    else
    {
        switch(mode)
        {
            case Short_Delay:
                m = 0x01;
                break;

            case Long_Delay:
                m = 0x00;
                break;

            default:
                m = 0x01;
                break;
        }

        sys_safe_access_enable();
        R8_SLP_WAKE_CTRL |= RB_WAKE_EV_MODE | perph;
        sys_safe_access_disable();
        sys_safe_access_enable();
        R8_SLP_POWER_CTRL &= ~(RB_WAKE_DLY_MOD);
        sys_safe_access_disable();
        sys_safe_access_enable();
        R8_SLP_POWER_CTRL |= m;
        sys_safe_access_disable();
    }
}

/*********************************************************************
 * @fn      PowerMonitor
 *
 * @brief   电源监控
 *
 * @param   s       - 是否打开此功能
 * @param   vl      - refer to V_Power_LevelypeDef
 *
 * @return  none
 */
void PowerMonitor(FunctionalState s, V_Power_LeveltypeDef vl)
{
    uint8_t ctrl = R8_BAT_DET_CTRL;
    uint8_t cfg = R8_BAT_DET_CFG;

    if(s == DISABLE)
    {
        sys_safe_access_enable();
        R8_BAT_DET_CTRL = 0;
        sys_safe_access_disable();
    }
    else
    {
        cfg = vl & 0x03;
        ctrl = RB_BAT_MON_EN;
        sys_safe_access_enable();
        R8_BAT_DET_CTRL = ctrl;
        R8_BAT_DET_CFG = cfg;
        sys_safe_access_disable();

        mDelayuS(1);
        sys_safe_access_enable();
        R8_BAT_DET_CTRL |= RB_BAT_LOW_IE;
        sys_safe_access_disable();
    }
}

/*********************************************************************
 * @fn      LowPower_Idle
 *
 * @brief   低功耗-Idle模式
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void LowPower_Idle(void)
{
    // FLASH_ROM_SW_RESET();    //复位flash可以降低idle功耗，但需要等待30us确保复位完成，期间不可访问flash，参考halt睡眠

    PFIC->SCTLR &= ~(1 << 2); // sleep
    __WFI();
    __nop();
    __nop();
}

/*********************************************************************
 * @fn      LowPower_Halt
 *
 * @brief   低功耗-Halt模式，此低功耗切到HSI/5时钟运行，唤醒后需要用户自己重新选择系统时钟源
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void LowPower_Halt(void)
{
    uint8_t x32Mpw;
    x32Mpw = R8_XT32M_TUNE;
    if(!(R8_HFCK_PWR_CTRL&RB_CLK_XT32M_KEEP))
    {
        x32Mpw = (x32Mpw & 0xfc) | 0x03; // 150%额定电流
    }
    PFIC_DisableAllIRQ();
    FLASH_ROM_SW_RESET();
    DelayUs(30);
    PFIC_EnableAllIRQ();

    sys_safe_access_enable();
    R8_BAT_DET_CTRL = 0; // 关闭电压监控
    sys_safe_access_disable();

    sys_safe_access_enable();
    R8_XT32M_TUNE = x32Mpw;
    sys_safe_access_disable();

    sys_safe_access_enable();
    R8_SLP_LDO_TRIM |= RB_IDLEHALT_EN;
    R8_SLP_LDO_TRIM &= ~RB_DIG_LDO_TRIM;//降低数字部分电压，可降低一些睡眠电流，唤醒硬件会自动恢复
    sys_safe_access_disable();

    PFIC->SCTLR |= (1 << 2); //deep sleep
    __WFI();
    __nop();
    __nop();
}

/*******************************************************************************
* Function Name  : LowPower_Sleep
* Description    : 低功耗-Sleep模式，注意唤醒后到flash稳定还需要300us
* Input          : rm:
                    RB_PWR_RAM32K	-	32K retention SRAM 供电
                    RB_PWR_RAM224K	-	224K main SRAM 供电
                    RB_PWR_EXTEND	-	USB 和 BLE 单元保留区域供电
                    RB_PWR_XROM   - FlashROM 供电
                   NULL	-	以上单元都断电
* Return         : None
*******************************************************************************/
__HIGH_CODE
void LowPower_Sleep(uint16_t rm)
{
    __attribute__((aligned(4))) uint8_t MacAddr[6] = {0};
    __attribute__((aligned(4))) uint8_t mac[6] = {0};
    uint8_t x32Mpw;
    uint16_t power_plan;
    uint16_t clk_sys_cfg;
    uint16_t hfck_pwr_ctrl;
    uint16_t slp_power_ctrl;
    uint8_t flash_cfg,flash_sck;
    uint16_t xrom_ldo_trim;

    GetMACAddress(MacAddr);

    xrom_ldo_trim = R16_XROM_LDO_TRIM;
    clk_sys_cfg = R16_CLK_SYS_CFG;
    hfck_pwr_ctrl = R8_HFCK_PWR_CTRL;
    slp_power_ctrl = R8_SLP_POWER_CTRL;
    flash_cfg = R8_FLASH_CFG;
    flash_sck = R8_FLASH_SCK;

    x32Mpw = R8_XT32M_TUNE;
    x32Mpw = (x32Mpw & 0xfc) | 0x03; // 150%额定电流

    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();
    
    R8_BAT_DET_CTRL = 0; // 关闭电压监控
    R8_XT32M_TUNE = x32Mpw;
    R16_XROM_LDO_TRIM |= RB_XROM_PWR_MOD; 

    PFIC->SCTLR |= (1 << 2); //deep sleep

    power_plan = R16_POWER_PLAN & (RB_PWR_DCDC_EN | RB_PWR_DCDC_PRE);
    power_plan |= RB_PWR_PLAN_EN | RB_PWR_CORE | rm;

    R8_SLP_POWER_CTRL = (R8_SLP_POWER_CTRL &= ~0xC0) | (1<<6);//SRAM模式一

    R16_POWER_PLAN = power_plan;

	//睡眠需要降频
    R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
    R8_FLASH_CFG = 0X57;
    if(R16_CLK_SYS_CFG & RB_OSC32M_SEL) //使用外部32M
    {
        if(rm & RB_XT_PRE_EN)
        {
            R8_SLP_POWER_CTRL |= (3<<0);
            R16_POWER_PLAN = (R16_POWER_PLAN &= ~ RB_XT_PRE_CFG) | (1<<11);
            R16_CLK_SYS_CFG = CLK_SOURCE_HSE_PLL_48MHz_480M;
        }
        else
        {
            R16_CLK_SYS_CFG = CLK_SOURCE_HSE_4MHz;
        }
    }
    else//使用内部16M
    {
      R16_CLK_SYS_CFG = CLK_SOURCE_HSI_4MHz;
    }
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();

    __WFI();
    __nop();
    __nop();

    GetMACAddress(mac);

    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();
    if(*((uint32_t *)mac) != *((uint32_t *)MacAddr))
    {
        uint8_t slp_ctrl,rtc_ctrl;
        uint32_t rtc_time;
        uint32_t irqv;

        SYS_DisableAllIrq( &irqv );
        slp_ctrl = R8_SLP_WAKE_CTRL;
        rtc_ctrl = R8_RTC_MODE_CTRL;
        rtc_time = RTC_GetCycle32k();
        rtc_time += 10;
        if (rtc_time > RTC_MAX_COUNT) {
            rtc_time = rtc_time - RTC_MAX_COUNT;
        }
        R8_SLP_WAKE_CTRL = RB_SLP_RTC_WAKE; // RTC唤醒
        R8_RTC_MODE_CTRL = RB_RTC_TRIG_EN;  // 触发模式
        R32_RTC_TRIG = rtc_time;
        __WFE();
        R8_SLP_WAKE_CTRL = slp_ctrl;
        R8_RTC_MODE_CTRL = rtc_ctrl;
        SYS_RecoverIrq(irqv);
    }

    R8_FLASH_CFG = flash_cfg;
    R8_FLASH_SCK = flash_sck;
    R16_CLK_SYS_CFG = clk_sys_cfg;
    R8_HFCK_PWR_CTRL = hfck_pwr_ctrl;
    R8_SLP_POWER_CTRL = slp_power_ctrl;
    R16_XROM_LDO_TRIM = xrom_ldo_trim;

    R16_POWER_PLAN &= ~RB_XT_PRE_EN;
    R16_POWER_PLAN &= ~RB_PWR_PLAN_EN;
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();

}

/*********************************************************************
 * @fn      LowPower_Shutdown
 *
 * @brief   低功耗-Shutdown模式，此低功耗切到HSI/5时钟运行，唤醒后需要用户自己重新选择系统时钟源
 *          @note 注意调用此函数，DCDC功能强制关闭，唤醒后可以手动再次打开
 *
 * @param   rm      - 供电模块选择
 *                    RB_PWR_RAM32K   -   32K retention SRAM 供电
 *                    RB_PWR_RAM96K   -   96K main SRAM 供电
 *                    RB_PWR_EXTEND   -   USB 和 BLE 单元保留区域供电
 *                    NULL          -   以上单元都断电
 *
 * @return  none
 */
__HIGH_CODE
void LowPower_Shutdown(uint16_t rm)
{
    sys_safe_access_enable();
    R8_BAT_DET_CTRL = 0; // 关闭电压监控
    R16_XROM_LDO_TRIM |= RB_XROM_PWR_MOD; 
    sys_safe_access_disable();

    SetSysClock(CLK_SOURCE_HSI_4MHz);

    PFIC->SCTLR |= (1 << 2); //deep sleep

    sys_safe_access_enable();
    R8_SLP_POWER_CTRL = (R8_SLP_POWER_CTRL &= ~0xC0) | (1<<6);//SRAM模式一
    sys_safe_access_disable();

    sys_safe_access_enable();
    R16_POWER_PLAN = RB_PWR_PLAN_EN | rm;
    sys_safe_access_disable();

    __WFI();
    __nop();
    __nop();
    sys_safe_access_enable();
    R16_INT32K_TUNE = 0xFFFF;
    R8_RST_WDOG_CTRL |= RB_SOFTWARE_RESET;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      LowPower_Halt_WFE
 *
 * @brief   使用WFE唤醒的低功耗-Halt模式，切换到内部4M
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void LowPower_Halt_WFE(void)
{
    uint8_t x32Mpw;
    x32Mpw = R8_XT32M_TUNE;
    if(!(R8_HFCK_PWR_CTRL&RB_CLK_XT32M_KEEP))
    {
        x32Mpw = (x32Mpw & 0xfc) | 0x03; // 150%额定电流
    }
    PFIC_DisableAllIRQ();
    FLASH_ROM_SW_RESET();
    DelayUs(30);
    PFIC_EnableAllIRQ();

    sys_safe_access_enable();
    R8_BAT_DET_CTRL = 0; // 关闭电压监控
    sys_safe_access_disable();

    sys_safe_access_enable();
    R8_XT32M_TUNE = x32Mpw;
    sys_safe_access_disable();

    sys_safe_access_enable();
    R8_SLP_LDO_TRIM |= RB_IDLEHALT_EN;
    R8_SLP_LDO_TRIM &= ~RB_DIG_LDO_TRIM;//降低数字部分电压，可降低一些睡眠电流，唤醒硬件会自动恢复
    sys_safe_access_disable();

    PFIC->SCTLR |= (1 << 2); //deep sleep
    __WFE();
    __nop();
    __nop();
}

/*******************************************************************************
* Function Name  : LowPower_Sleep_WFE
* Description    : 使用WFE唤醒的低功耗-Sleep模式，切换到内部4M
* Input          : rm:
                    RB_PWR_RAM32K   -   32K retention SRAM 供电
                    RB_PWR_RAM96K   -   96K main SRAM 供电
                    RB_PWR_EXTEND   -   USB 和 BLE 单元保留区域供电
                    RB_PWR_XROM   - FlashROM 供电
                   NULL -   以上单元都断电
* Return         : None
*******************************************************************************/
__HIGH_CODE
void LowPower_Sleep_WFE(uint16_t rm)
{
    __attribute__((aligned(4))) uint8_t MacAddr[6] = {0};
    __attribute__((aligned(4))) uint8_t mac[6] = {0};
    uint8_t x32Mpw;
    uint16_t power_plan;
    uint16_t clk_sys_cfg;
    uint16_t hfck_pwr_ctrl;
    uint16_t slp_power_ctrl;
    uint8_t flash_cfg,flash_sck;
    uint16_t xrom_ldo_trim;

    GetMACAddress(MacAddr);

    xrom_ldo_trim = R16_XROM_LDO_TRIM;
    clk_sys_cfg = R16_CLK_SYS_CFG;
    hfck_pwr_ctrl = R8_HFCK_PWR_CTRL;
    slp_power_ctrl = R8_SLP_POWER_CTRL;
    flash_cfg = R8_FLASH_CFG;
    flash_sck = R8_FLASH_SCK;

    x32Mpw = R8_XT32M_TUNE;
    x32Mpw = (x32Mpw & 0xfc) | 0x03; // 150%额定电流

    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();

    R8_BAT_DET_CTRL = 0; // 关闭电压监控
    R8_XT32M_TUNE = x32Mpw;
    R16_XROM_LDO_TRIM |= RB_XROM_PWR_MOD; 

    PFIC->SCTLR |= (1 << 2); //deep sleep

    power_plan = R16_POWER_PLAN & (RB_PWR_DCDC_EN | RB_PWR_DCDC_PRE);
    power_plan |= RB_PWR_PLAN_EN | RB_PWR_CORE | rm ;

    R8_SLP_POWER_CTRL= (R8_SLP_POWER_CTRL &= ~0xC0) | (1<<6);//SRAM模式一

    R16_POWER_PLAN = power_plan;

	//睡眠需要降频
    R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
    R8_FLASH_CFG = 0X57;
    if(R16_CLK_SYS_CFG & RB_OSC32M_SEL) //使用外部32M
    {
        if(rm & RB_XT_PRE_EN)
        {
            R8_SLP_POWER_CTRL |= (3<<0);
            R16_POWER_PLAN = (R16_POWER_PLAN &= ~ RB_XT_PRE_CFG) | (1<<11);
            R16_CLK_SYS_CFG = CLK_SOURCE_HSE_PLL_48MHz_480M;
        }
        else
        {
            R16_CLK_SYS_CFG = CLK_SOURCE_HSE_4MHz;
        }
    }
    else//使用内部16M
    {
        R16_CLK_SYS_CFG = CLK_SOURCE_HSI_4MHz;
    }
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();

    __WFE();
    __nop();
    __nop();

    GetMACAddress(mac);

    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();
    if(*((uint32_t *)mac) != *((uint32_t *)MacAddr))
    {
        uint8_t slp_ctrl,rtc_ctrl;
        uint32_t rtc_time;
        uint32_t irqv;

        SYS_DisableAllIrq( &irqv );
        slp_ctrl = R8_SLP_WAKE_CTRL;
        rtc_ctrl = R8_RTC_MODE_CTRL;
        rtc_time = RTC_GetCycle32k();
        rtc_time += 10;
        if (rtc_time > RTC_MAX_COUNT) {
            rtc_time = rtc_time - RTC_MAX_COUNT;
        }
        R8_SLP_WAKE_CTRL = RB_SLP_RTC_WAKE; // RTC唤醒
        R8_RTC_MODE_CTRL = RB_RTC_TRIG_EN;  // 触发模式
        R32_RTC_TRIG = rtc_time;
        __WFE();
        R8_SLP_WAKE_CTRL = slp_ctrl;
        R8_RTC_MODE_CTRL = rtc_ctrl;
        SYS_RecoverIrq(irqv);
    }

    R8_FLASH_CFG = flash_cfg;
    R8_FLASH_SCK = flash_sck;
    R16_CLK_SYS_CFG = clk_sys_cfg;
    R8_HFCK_PWR_CTRL = hfck_pwr_ctrl;
    R8_SLP_POWER_CTRL = slp_power_ctrl;
    R16_XROM_LDO_TRIM = xrom_ldo_trim;

    R16_POWER_PLAN &= ~RB_XT_PRE_EN;
    R16_POWER_PLAN &= ~RB_PWR_PLAN_EN;
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();
}
