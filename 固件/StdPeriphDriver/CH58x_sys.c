/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_SYS.c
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
#include "config.h"          /* R3-F: HSE_READY_TIMEOUT / g_sysclk_fallback ”…œÓƒø≤‡ config.h ∂®“Â */

volatile MachineMode_Call_func gs_machine_mode_func;

extern uint32_t _vector_base[];

uint32_t chip_info;

/* R3-F: SetSysClock ªÿÕÀµΩ HSI PLL 48MHz  ±÷√ 1 (π© main/boot œ‘ æ‘≠“Ú); …œµÁ≥ı÷µ 0 */
volatile uint8_t g_sysclk_fallback = 0u;
/*********************************************************************
 * @fn      SetSysClock
 *
 * @brief   ≈‰÷√œµÕ≥‘À–– ±÷”£¨◊¢“‚»Áπ˚π©µÁµÁ—πµÕ”⁄2.3V£¨œµÕ≥÷˜∆µ∫Õfalsh∆µ¬ ≤ªƒ‹≥¨π˝48M
 *
 * @param   sc      - œµÕ≥ ±÷”‘¥—°‘Ò refer to SYS_CLKTypeDef
 *
 * @return  none
 */
__HIGH_CODE
__attribute__((optimize("no-jump-tables")))
void SetSysClock(SYS_CLKTypeDef sc)
{
    uint16_t clk_sys_cfg;
    uint8_t i;
    uint8_t x32M_c;
    uint8_t fallback = 0u;   /* R3-F: ±æ¥Œµ˜”√ «∑Ò“—≈–∂®–Ë“™ªÿÕÀ HSI */
    chip_info = ((*(uint32_t*)ROM_CFG_CHIP_ID));
    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();

    if(sc == RB_CLK_SYS_MOD)  // 32KHz
    {
        R16_CLK_SYS_CFG |= RB_CLK_SYS_MOD;
    }
    else
    {
        if(sc & RB_OSC32M_SEL)
        {
            if(!(R8_HFCK_PWR_CTRL & RB_CLK_XT32M_PON))
            {
                x32M_c = R8_XT32M_TUNE;
                R8_XT32M_TUNE |= 0x03;
                R8_HFCK_PWR_CTRL |= RB_CLK_XT32M_PON;
                clk_sys_cfg = R16_CLK_SYS_CFG;
                R16_CLK_SYS_CFG |= 0xC0;
                for(i=0; i<9; i++)
                {
                    __nop();
                }
                R16_CLK_SYS_CFG = clk_sys_cfg;
                R8_XT32M_TUNE = x32M_c;
            }
        }
        else
        {
            R8_HFCK_PWR_CTRL |= RB_CLK_RC16M_PON;
        }

        if(sc & RB_XROM_SCLK_SEL) // PLL div
        {
            R8_HFCK_PWR_CTRL |= RB_CLK_PLL_PON;
            if(sc & 0x1000 )
            {
                R8_PLL_CONFIG |= RB_PLL_MODE;
            }
            else
            {
                R8_PLL_CONFIG &= ~RB_PLL_MODE;
            }
            
            if((sc&0x1F) == 0 )
            {
                R8_FLASH_SCK = R8_FLASH_SCK|(1<<4);
                R8_FLASH_CFG = 0X07;
            }
            else if((sc&0x1F) < 10)
            {
                R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
                R8_FLASH_CFG = 0X02;
            }
            else if((sc&0x1F) < 13 && (sc & 0x1000 ))
            {
                R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
                R8_FLASH_CFG = 0X02;
            }
            else
            {
                R8_FLASH_SCK = R8_FLASH_SCK|(1<<4);
                R8_FLASH_CFG = 0X57;
            }
        }
        else
        {
            if((sc&0x1F) < 8 )
            {
                R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
                R8_FLASH_CFG = 0X51;
            }
            else
            {
                R8_FLASH_SCK = R8_FLASH_SCK|(1<<4);
                R8_FLASH_CFG = 0X57;
            }
        }

        R16_CLK_SYS_CFG = sc;

        /* R3-F: æÕ–˜µ»¥˝º”œﬁ ± (‘≠Œ™À¿µ»¥˝: HSE ≤ª∆’ÒæÕ”¿‘∂ø®‘⁄’‚¿Ô)°£
         * ≥¨ ±∫Û÷√ g_sysclk_fallback, ”…∫Ø ˝ƒ©Œ≤Õ≥“ªªÿÕÀƒ⁄≤ø HSI PLL
         * 48MHz°£≤ª‘⁄«∂Ã◊∑÷÷ß¿Ô◊ˆ SAFE  ’Œ≤/µ›πÈ: sys_safe_access_enable()
         * ¥Úø™µƒ do{...} ±ÿ–Î”…∫Ø ˝ƒ©Œ≤Œ®“ªµƒ disable ≈‰∆Ω°£ */
        {
            uint32_t to = HSE_READY_TIMEOUT;

            while(!(R16_CLK_SYS_CFG & 0x0800))
            {
                if(--to == 0u)
                {
                    break;
                }
            }

            if(!(R16_CLK_SYS_CFG & 0x0800))
            {
                g_sysclk_fallback = 1u;
                fallback = 1u;
            }
        }

        if(!fallback)
        {
            if(sc & RB_OSC32M_SEL)
            {
                if((!((R8_GLOB_CFG_INFO & RB_CFG_DEBUG_EN)|(R8_GLOB_CFG_INFO & RB_CFG_ROM_READ ))) && (R8_SAFE_DEBUG_CTRL & RB_DEBUG_DIS))
                {
                    R8_HFCK_PWR_CTRL &= ~RB_CLK_RC16M_PON;
                }
            }
            else
            {
                R8_HFCK_PWR_CTRL &= ~RB_CLK_XT32M_PON;
            }
        }

    }
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();

    /* R3-F: HSE/PLL Œ¥‘⁄œﬁ ±ƒ⁄Œ»∂® -> ªÿÕÀƒ⁄≤ø HSI PLL 48MHz (÷ªªÿÕÀ“ª¥Œ:
     * µ›πÈµ˜”√µƒ sc “— « HSI 48MHz, ‘Ÿ ß∞‹“≤≤ªª·ºÃ–¯µ›πÈ)°£ */
    if(fallback && sc != CLK_SOURCE_HSI_PLL_48MHz_624M)
    {
        SetSysClock(CLK_SOURCE_HSI_PLL_48MHz_624M);
    }
}

/*********************************************************************
 * @fn      highcode_init
 *
 * @brief   ∞·‘Àhighcode¥˙¬Î
 *
 * @param   none
 *
 * @return  none
 */
__attribute__((section(".highcode_init")))
void highcode_init(void)
{
    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    sys_safe_access_enable();

    R8_BAT_DET_CTRL = RB_BAT_MON_EN;
    R8_BAT_DET_CFG = Lv_2V3 & 0x03;
    __nop();__nop();__nop();__nop();__nop();__nop();
    R8_BAT_DET_CTRL |= RB_BAT_LOW_IE;

    R8_PLL_CONFIG &= ~(1 << 5); //
    R8_HFCK_PWR_CTRL |= RB_CLK_RC16M_PON | RB_CLK_PLL_PON;
    R16_CLK_SYS_CFG = CLK_SOURCE_HSI_PLL_48MHz_480M;
    R8_FLASH_SCK = R8_FLASH_SCK & (~(1<<4));
    R8_FLASH_CFG = 0x07;
    R8_FLASH_SCK |= (1<<6);
    R8_XT32M_TUNE = (R8_XT32M_TUNE&(~0x03))|0x01;
    R8_CK32K_CONFIG |= RB_CLK_INT32K_PON;
    R8_XT32K_TUNE = (R8_XT32K_TUNE&(~0x0C))|(0x02<<2);
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      GetSysClock
 *
 * @brief   ªÒ»°µ±«∞œµÕ≥ ±÷”
 *
 * @param   none
 *
 * @return  Hz
 */
uint32_t GetSysClock(void)
{
    if((R16_CLK_SYS_CFG & RB_CLK_SYS_MOD) == RB_CLK_SYS_MOD)
    { // 32K◊ˆ÷˜∆µ
        return (CAB_LSIFQ);
    }
    else if(R16_CLK_SYS_CFG & RB_XROM_SCLK_SEL)
    {
        if(!(R16_CLK_SYS_CFG & 0x1f))
        {
            return ((R16_CLK_SYS_CFG & RB_OSC32M_SEL)?32000000:16000000);
        }
        else
        {   // PLLΩ¯––∑÷∆µ
            return (((R8_PLL_CONFIG & RB_PLL_MODE)?624000000:480000000) / (R16_CLK_SYS_CFG & 0x1f));
        }
    }
    else if(R16_CLK_SYS_CFG & RB_OSC32M_SEL)
    { // 32MΩ¯––∑÷∆µ
        return (32000000 / (R16_CLK_SYS_CFG & 0x1f));
    }
    else
    { // 16MΩ¯––∑÷∆µ
        return (16000000 / (R16_CLK_SYS_CFG & 0x1f));
    }
}

/*********************************************************************
 * @fn      SYS_GetInfoSta
 *
 * @brief   ªÒ»°µ±«∞œµÕ≥–≈œ¢◊¥Ã¨
 *
 * @param   i       - refer to SYS_InfoStaTypeDef
 *
 * @return   «∑Òø™∆Ù
 */
uint8_t SYS_GetInfoSta(SYS_InfoStaTypeDef i)
{
    if(i == STA_SAFEACC_ACT)
    {
        return (R8_SAFE_ACCESS_SIG & RB_SAFE_ACC_ACT);
    }
    else
    {
        return (R8_GLOB_CFG_INFO & (1 << i));
    }
}

/*********************************************************************
 * @fn      SYS_ResetExecute
 *
 * @brief   ÷¥––œµÕ≥»Ìº˛∏¥Œª
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void SYS_ResetExecute(void)
{
    FLASH_ROM_SW_RESET();
    sys_safe_access_enable();
    R8_RST_WDOG_CTRL |= RB_SOFTWARE_RESET;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      SYS_DisableAllIrq
 *
 * @brief   πÿ±’À˘”–÷–∂œ£¨≤¢±£¡Ùµ±«∞÷–∂œ÷µ
 *
 * @param   pirqv   - µ±«∞±£¡Ù÷–∂œ÷µ
 *
 * @return  none
 */
__HIGH_CODE
void SYS_DisableAllIrq(uint32_t *pirqv)
{
    *pirqv = (PFIC->ISR[0] >> 8) | (PFIC->ISR[1] << 24);
    PFIC->IRER[0] = 0xffffffff;
    PFIC->IRER[1] = 0xffffffff;
}

/*********************************************************************
 * @fn      SYS_RecoverIrq
 *
 * @brief   ª÷∏¥÷Æ«∞πÿ±’µƒ÷–∂œ÷µ
 *
 * @param   irq_status  - µ±«∞±£¡Ù÷–∂œ÷µ
 *
 * @return  none
 */
__HIGH_CODE
void SYS_RecoverIrq(uint32_t irq_status)
{
    PFIC->IENR[0] = (irq_status << 8);
    PFIC->IENR[1] = (irq_status >> 24);
}

/*********************************************************************
 * @fn      SYS_GetSysTickCnt
 *
 * @brief   ªÒ»°µ±«∞œµÕ≥(SYSTICK)º∆ ˝÷µ
 *
 * @param   none
 *
 * @return  µ±«∞º∆ ˝÷µ
 */
uint32_t SYS_GetSysTickCnt(void)
{
    return SysTick->CNTL;
}

/*********************************************************************
 * @fn      WWDG_ITCfg
 *
 * @brief   ø¥√≈π∑∂® ±∆˜“Á≥ˆ÷–∂œ πƒ‹
 *
 * @param   s       - “Á≥ˆ «∑Ò÷–∂œ
 *
 * @return  none
 */
void WWDG_ITCfg(FunctionalState s)
{
    uint8_t ctrl = R8_RST_WDOG_CTRL;

    if(s == DISABLE)
    {
        ctrl &= ~RB_WDOG_INT_EN;
    }
    else
    {
        ctrl |= RB_WDOG_INT_EN;
    }

    sys_safe_access_enable();
    R8_RST_WDOG_CTRL = ctrl;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      WWDG_ResetCfg
 *
 * @brief   ø¥√≈π∑∂® ±∆˜∏¥Œªπ¶ƒ‹
 *
 * @param   s       - “Á≥ˆ «∑Ò∏¥Œª
 *
 * @return  none
 */
void WWDG_ResetCfg(FunctionalState s)
{
    uint8_t ctrl = R8_RST_WDOG_CTRL;

    if(s == DISABLE)
    {
        ctrl &= ~RB_WDOG_RST_EN;
    }
    else
    {
        ctrl |= RB_WDOG_RST_EN;
    }

    sys_safe_access_enable();
    R8_RST_WDOG_CTRL = ctrl;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      WWDG_ClearFlag
 *
 * @brief   «Â≥˝ø¥√≈π∑÷–∂œ±Í÷æ£¨÷ÿ–¬º”‘ÿº∆ ˝÷µ“≤ø…«Â≥˝
 *
 * @param   none
 *
 * @return  none
 */
void WWDG_ClearFlag(void)
{
    sys_safe_access_enable();
    R8_RST_WDOG_CTRL |= RB_WDOG_INT_FLAG;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      HardFault_Handler
 *
 * @brief   ”≤º˛¥ÌŒÛ÷–∂œ£¨Ω¯»Î∫Û÷¥––∏¥Œª£¨∏¥Œª¿‡–ÕŒ™…œµÁ∏¥Œª
 *
 * @param   none
 *
 * @return  none
 */
__INTERRUPT
__HIGH_CODE
__attribute__((weak))
void HardFault_Handler(void)
{
    FLASH_ROM_SW_RESET();
    sys_safe_access_enable();
    R16_INT32K_TUNE = 0xFFFF;
    sys_safe_access_disable();
    sys_safe_access_enable();
    R8_RST_WDOG_CTRL |= RB_SOFTWARE_RESET;
    sys_safe_access_disable();
    while(1);
}

/*********************************************************************
 * @fn      mDelayuS
 *
 * @brief   uS —” ±
 *
 * @param   t       -  ±º‰≤Œ ˝
 *
 * @return  none
 */
__HIGH_CODE
void mDelayuS(uint16_t t)
{
    uint32_t i;
#if(FREQ_SYS == 120000000)
    i = t * 30;
#elif(FREQ_SYS == 80000000)
    i = t * 20;
#elif(FREQ_SYS == 60000000)
    i = t * 15;
#elif(FREQ_SYS == 48000000)
    i = t * 12;
#elif(FREQ_SYS == 40000000)
    i = t * 10;
#elif(FREQ_SYS == 32000000)
    i = t << 3;
#elif(FREQ_SYS == 24000000)
    i = t * 6;
#elif(FREQ_SYS == 16000000)
    i = t << 2;
#elif(FREQ_SYS == 8000000)
    i = t << 1;
#elif(FREQ_SYS == 4000000)
    i = t;
#elif(FREQ_SYS == 2000000)
    i = t >> 1;
#elif(FREQ_SYS == 1000000)
    i = t >> 2;

#elif(FREQ_SYS == 124800000)
    i = ((uint32_t)t * 156) / 5;
#elif(FREQ_SYS == 104000000)
    i = t * 26;
#elif(FREQ_SYS == 78000000)
    i = ((uint32_t)t * 39) / 2;
#elif(FREQ_SYS == 62400000)
    i = ((uint32_t)t * 78) / 5;
#elif(FREQ_SYS == 39000000)
    i = ((uint32_t)t * 39) / 4;
#elif(FREQ_SYS == 26000000)
    i = ((uint32_t)t * 13) / 2;
#elif(FREQ_SYS == 16000000)
    i = t * 4;
#elif(FREQ_SYS == 8000000)
    i = t * 2;
#elif(FREQ_SYS == 5300000)
    i = ((uint32_t)t * 53) / 40;
#elif(FREQ_SYS == 6400000)
    i = ((uint32_t)t * 8) / 5;
#endif
    do
    {
        __nop();
    } while(--i);
}

/*********************************************************************
 * @fn      mDelaymS
 *
 * @brief   mS —” ±
 *
 * @param   t       -  ±º‰≤Œ ˝
 *
 * @return  none
 */
__HIGH_CODE
void mDelaymS(uint16_t t)
{
    uint16_t i;

    for(i = 0; i < t; i++)
    {
        mDelayuS(1000);
    }
}

#ifdef DEBUG
__attribute__((used))
int _write(int fd, char *buf, int size)
{
    int i;
    for(i = 0; i < size; i++)
    {
#if DEBUG == Debug_UART0
        while(R8_UART0_TFC == UART_FIFO_SIZE);                  /* µ»¥˝ ˝æ›∑¢ÀÕ */
        R8_UART0_THR = *buf++; /* ∑¢ÀÕ ˝æ› */
#elif DEBUG == Debug_UART1
        while(R8_UART1_TFC == UART_FIFO_SIZE);                  /* µ»¥˝ ˝æ›∑¢ÀÕ */
        R8_UART1_THR = *buf++; /* ∑¢ÀÕ ˝æ› */
#elif DEBUG == Debug_UART2
        while(R8_UART2_TFC == UART_FIFO_SIZE);                  /* µ»¥˝ ˝æ›∑¢ÀÕ */
        R8_UART2_THR = *buf++; /* ∑¢ÀÕ ˝æ› */
#elif DEBUG == Debug_UART3       
        while(R8_UART3_TFC == UART_FIFO_SIZE);                  /* µ»¥˝ ˝æ›∑¢ÀÕ */
        R8_UART3_THR = *buf++; /* ∑¢ÀÕ ˝æ› */
#endif
    }
    return size;
}

#endif


/*********************************************************************
 * @fn      _sbrk
 *
 * @brief   Change the spatial position of data segment.
 *
 * @return  size: Data length
 */
__attribute__((used))
__HIGH_CODE
void *_sbrk(ptrdiff_t incr)
{
    extern char _end[];
    static char *curbrk = _end;

    if ((curbrk + incr < _end) || ((uint32_t)curbrk + incr > (__get_SP() - 64)))
    return NULL - 1;

    curbrk += incr;
    return curbrk - incr;
}

 /*********************************************************************
  * @fn      __wrap_memcpy
  *
  * @brief   wrap memcpy
  *
  * @return  dst
  */
 __HIGH_CODE
 #ifndef BOOT_NO_MCPY
void *__wrap_memcpy(void *dst, void *src, size_t size)
 {
     __MCPY(dst, src, (void *)((uint32_t)src+size));
     return dst;
 }
#endif /* BOOT_NO_MCPY */
/*********************************************************************
 * @fn      IWDG_KR_Set
 *
 * @brief   ∆Ù∂Øø¥√≈π∑/Ω‚≥˝∂¡±£ª§/Œππ∑/÷ÿ◊∞‘ÿº∆ ˝÷µ
 *
 * @param   kr     - IWDG_PR
 *
 * @return  none
 */
void IWDG_KR_Set(IWDG_KR_Key kr)
{
    R32_IWDG_KR = kr;
}

/*********************************************************************
 * @fn      IWDG_PR_Set
 *
 * @brief   ≈‰÷√‘§∑÷∆µ£¨πÿ±’–¥±£ª§Œª…˙–ß
 *
 * @param   pr
 *
 * @return  none
 */
uint8_t IWDG_PR_Set(IWDG_32K_PR pr)
{
    if(IWDG_WR_Protect())   return 1;
    else
    {
        /* ÂÖàÊ∏Ö PR ÂüüÂÜçÂÜô: Êóß‰ª£Á†ÅÁî® |=, Ëã•ÂØÑÂ≠òÂô®ÈáåÂ∑≤ÊúâÈùû 0 È¢ÑÂàÜÈ¢ë(ÊØîÂ¶Ç
         * ‰∏ä‰∏ÄÊ¨°ÂêØÂä®ÈÅóÁïôÁöÑÂÄº)‰ºö OR Âá∫ÈîôËØØÂàÜÈ¢ë„ÄÇ */
        R32_IWDG_CFG = (R32_IWDG_CFG & ~(0x07u << 12)) | (((uint32_t)pr & 0x07u) << 12);
    }
    return 0;
}

/*********************************************************************
 * @fn      IWDG_RLR_Set
 *
 * @brief   ≈‰÷√º∆ ˝∆˜÷ÿ◊∞‘ÿ÷µ£¨πÿ±’–¥±£ª§Œª…˙–ß
 *
 * @param   rlr
 *
 * @return  none
 */
uint8_t IWDG_RLR_Set(uint16_t rlr)
{
    uint32_t cfg;

    if(IWDG_WR_Protect())   return 1;
    else
    {
        cfg = R32_IWDG_CFG;
        cfg = (R32_IWDG_CFG & ~0xFFF) | (rlr & 0xFFF);
        R32_IWDG_CFG = cfg;
    }
    return 0;
}

/*********************************************************************
 * @fn      IWDG_FollowCoreStop
 *
 * @brief   ∂¿¡¢ø¥√≈π∑º∆ ˝∏˙ÀÊƒ⁄∫ÀÕ£÷π πƒ‹£¨Ωˆ‘⁄µ˜ ‘ƒ£ Ωœ¬…˙–ß
 *
 * @param   s       -  «∑Ò πƒ‹
 *
 * @return  none
 */
uint8_t IWDG_FollowCoreStop(FunctionalState s)
{
    if(IWDG_WR_Protect())   return 1;
    else
    {
        if(s == DISABLE)
        {
            R32_IWDG_CFG &= ~(1<<29);
        }
        else
        {
            R32_IWDG_CFG |= (1<<29);
        }
    }
    return 0;
}

/*********************************************************************
 * @fn      IWDG_Enable
 *
 * @brief   ∂¿¡¢ø¥√≈π∑ πƒ‹
 *
 * @param   pr     - ‘§∑÷∆µ
 *          rlr    - º∆ ˝∆˜÷ÿ◊∞‘ÿ÷µ£¨◊Ó¥Û÷µŒ™0xFFF
 *
 * @return  none
 */
uint8_t IWDG_Enable(IWDG_32K_PR pr, uint16_t rlr)
{
    uint8_t state;

    /* Ê†πÂõ†‰øÆÂ§ç: È°∫Â∫èÂøÖÈ°ªÊòØ "ÂñÇÁãó -> Ëß£‰øùÊä§ -> ÈÖç PR/RLR -> ÂêØÂä® -> ÂñÇÁãó"„ÄÇ
     * Êóß‰ª£Á†ÅÂÖàÂÜô 0xCCCC ÂêØÂä®ÁúãÈó®Áãó„ÄÅÂÜçÂéªËß£‰øùÊä§ÈÖçÁΩÆ: ‰∏ÄÊó¶ÈÖçÁΩÆÂõ†ÂÜô‰øùÊä§/
     * Êó∂Â∫èÊ≤°ÁîüÊïà, ÁúãÈó®ÁãóÂ∞±Ê∞∏‰πÖÂÅúÂú®Â§ç‰ΩçÈªòËÆ§ÁöÑ /4 ÂàÜÈ¢ë(Á∫¶ 0.51s Ë∂ÖÊó∂),
     * ‰∏î IWDG_EN ÊòØÂè™ËØª‰ΩçÊó†Ê≥ïÂÖ≥Èó≠„ÄÅË∑®Â§ç‰Ωç‰øùÁïô => ÂêØÂä®ÈìæË∂ÖÊó∂Âç≥Ë¢´Â§ç‰Ωç
     * (Áé∞Âú∫Ë°®Áé∞‰∏∫ ËÉåÂÖâ‰∫Æ‰∏Ä‰∏ã/Â±èÊó†ÊòæÁ§∫/BLE ‰∏çÂπøÊí≠)„ÄÇ */
    IWDG_KR_Set(KEY_RELOADING_COUNT);   /* 0xAAAA ÂÖàÂñÇ‰∏ÄÂè£ */
    IWDG_KR_Set(KEY_UNPROTECT);         /* 0x5555 Ëß£Èô§ÂÜô‰øùÊä§ */
    state = IWDG_PR_Set(pr);
    if(state)  return 1;
    state = IWDG_RLR_Set(rlr);
    if(state)  return 1;
    IWDG_KR_Set(KEY_START_IWDG);        /* 0xCCCC ÂêØÂä® */
    IWDG_KR_Set(KEY_RELOADING_COUNT);   /* 0xAAAA ÈáçË£Ö */

    return 0;
}

/*********************************************************************
 * @fn      IWDG_Feed
 *
 * @brief   œµÕ≥±ÿ–Î∂®∆⁄÷ÿ◊∞‘ÿø¥√≈π∑º∆ ˝÷µ“‘∑¿÷π∏¥Œª
 *
 * @param   none
 *
 * @return  none
 */
void IWDG_Feed(void)
{
    IWDG_KR_Set(KEY_RELOADING_COUNT);
}
