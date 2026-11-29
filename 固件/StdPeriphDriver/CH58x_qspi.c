/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_qspi.c
 * Author             : WCH
 * Version            : V1.0
 * Date               : 2026/05/13
 * Description
 *******************************************************************************/

#include "CH58x_common.h"
#include "CH58x_qspi.h"

#define QSPI_CR_CLEAR_MASK               ((uint32_t)0x00FFFFCF)
#define QSPI_DCR_CLEAR_MASK              ((uint32_t)0xFFE0F7FE)
#define QSPI_CCR_CLEAR_MASK              ((uint32_t)0x90800000)
#define QSPI_PIR_CLEAR_MASK              ((uint32_t)0xFFFF0000)
#define QSPI_LPTR_CLEAR_MASK             ((uint32_t)0xFFFF0000)
#define QSPI_CR_CLEAR_FIFOTHRESHOLD_MASK ((uint32_t)0xFFFFF0FF)
#define QSPI_CR_INTERRUPT_MASK           ((uint32_t)0x001F0000)
#define QSPI_SR_INTERRUPT_MASK           ((uint32_t)0x0000001F)
#define QSPI_FSR_INTERRUPT_MASK          ((uint32_t)0x0000001B)

/*********************************************************************
 * @fn      QSPI_DeInit
 *
 * @brief   Deinitializes the QSPI peripheral registers to default
 *          reset values. CH587 has no per-peripheral reset controller,
 *          so we write defaults to all registers directly.
 *
 * @param   QUADSPIx - QSPI1
 */
void QSPI_DeInit(QSPI_TypeDef *QUADSPIx)
{
    if (QUADSPIx == QSPI1)
    {
        QSPI1->CR     = 0x00000000;
        QSPI1->DCR    = 0x00000000;
        QSPI1->CCR    = 0x00000000;
        QSPI1->FCR    = 0x00000000;
        QSPI1->DLR    = 0x00000000;
        QSPI1->AR     = 0x00000000;
        QSPI1->ABR    = 0x00000000;
        QSPI1->PSMKR  = 0x00000000;
        QSPI1->PSMAR  = 0x00000000;
        QSPI1->PIR    = 0x00000000;
        QSPI1->LPTR   = 0x00000000;
        QSPI1->DMA    = 0x00000000;

        /* Disable QSPI clock via safe-access */
        sys_safe_access_enable();
        R8_SAFE_CLK_CTRL |= RB_CLK_OFF_QSPI;
        sys_safe_access_disable();
    }
}

/*********************************************************************
 * @fn      QSPI_EnableClock
 *
 * @brief   Enable QSPI peripheral clock through safe-access.
 */
static void QSPI_EnableClock(void)
{
    sys_safe_access_enable();
    R8_SAFE_CLK_CTRL &= ~RB_CLK_OFF_QSPI;
    sys_safe_access_disable();
}

/*********************************************************************
 * @fn      QSPI_Init
 *
 * @brief   Initializes the QSPI peripheral according to the specified
 *          parameters in QSPI_InitStruct.
 *
 * @param   QUADSPIx        - QSPI1
 * @param   QSPI_InitStruct - pointer to QSPI_InitTypeDef
 */
void QSPI_Init(QSPI_TypeDef *QUADSPIx, QSPI_InitTypeDef *QSPI_InitStruct)
{
    uint32_t tmpreg = 0;

    /* Enable QSPI clock first */
    QSPI_EnableClock();

    /* Configure CR */
    tmpreg = QUADSPIx->CR;
    tmpreg &= QSPI_CR_CLEAR_MASK;
    tmpreg |= (uint32_t)(
        ((QSPI_InitStruct->QSPI_Prescaler) << 24) |
        (QSPI_InitStruct->QSPI_FSelect) |
        (QSPI_InitStruct->QSPI_DFlash));
    QUADSPIx->CR = tmpreg;

    /* Configure DCR */
    tmpreg = QUADSPIx->DCR;
    tmpreg &= QSPI_DCR_CLEAR_MASK;
    tmpreg |= (uint32_t)(
        ((QSPI_InitStruct->QSPI_FSize) << 16) |
        (QSPI_InitStruct->QSPI_CSHTime) |
        (QSPI_InitStruct->QSPI_CKMode));
    QUADSPIx->DCR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_StructInit
 *
 * @brief   Fills each QSPI_InitStruct member with its default value.
 */
void QSPI_StructInit(QSPI_InitTypeDef *QSPI_InitStruct)
{
    QSPI_InitStruct->QSPI_Prescaler = 0;
    QSPI_InitStruct->QSPI_CKMode    = QSPI_CKMode_Mode0;
    QSPI_InitStruct->QSPI_CSHTime   = QSPI_CSHTime_1Cycle;
    QSPI_InitStruct->QSPI_FSize     = 0;
    QSPI_InitStruct->QSPI_FSelect   = QSPI_FSelect_1;
    QSPI_InitStruct->QSPI_DFlash    = QSPI_DFlash_Disable;
}

/*********************************************************************
 * @fn      QSPI_ComConfig_StructInit
 */
void QSPI_ComConfig_StructInit(QSPI_ComConfig_InitTypeDef *QSPI_ComConfig_InitStruct)
{
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_SIOOMode    = QSPI_ComConfig_SIOOMode_Disable;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_FMode       = QSPI_ComConfig_FMode_Indirect_Write;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_DMode       = QSPI_ComConfig_DMode_NoData;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_DummyCycles = 0;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_ABSize      = QSPI_ComConfig_ABSize_8bit;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_ABMode      = QSPI_ComConfig_ABMode_NoAlternateByte;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_ADSize      = QSPI_ComConfig_ADSize_8bit;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_ADMode      = QSPI_ComConfig_ADMode_NoAddress;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_IMode       = QSPI_ComConfig_IMode_NoInstruction;
    QSPI_ComConfig_InitStruct->QSPI_ComConfig_Ins         = 0;
}

/*********************************************************************
 * @fn      QSPI_ComConfig_Init
 */
void QSPI_ComConfig_Init(QSPI_TypeDef *QUADSPIx, QSPI_ComConfig_InitTypeDef *QSPI_ComConfig_InitStruct)
{
    uint32_t tmpreg = 0;
    tmpreg = QUADSPIx->CCR;
    tmpreg = 0;
    tmpreg |= (uint32_t)(
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_FMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_SIOOMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_DMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_ABSize) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_ABMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_ADSize) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_ADMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_IMode) |
        (QSPI_ComConfig_InitStruct->QSPI_ComConfig_Ins) |
        ((QSPI_ComConfig_InitStruct->QSPI_ComConfig_DummyCycles) << 18));
    QUADSPIx->CCR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_Cmd
 */
void QSPI_Cmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QUADSPIx->CR |= QSPI_CR_EN;
    }
    else
    {
        QUADSPIx->CR &= ~QSPI_CR_EN;
    }
}

/*********************************************************************
 * @fn      QSPI_AutoPollingMode_Config
 */
void QSPI_AutoPollingMode_Config(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_Match,
                                  uint32_t QSPI_Mask, uint32_t QSPI_Match_Mode)
{
    QUADSPIx->PSMAR = QSPI_Match;
    QUADSPIx->PSMKR = QSPI_Mask;
    if (QSPI_Match_Mode)
    {
        QUADSPIx->CR |= QSPI_CR_PMM;
    }
    else
    {
        QUADSPIx->CR &= ~QSPI_CR_PMM;
    }
}

/*********************************************************************
 * @fn      QSPI_AutoPollingMode_SetInterval
 */
void QSPI_AutoPollingMode_SetInterval(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_Interval)
{
    uint32_t tmpreg = QUADSPIx->PIR;
    tmpreg &= QSPI_PIR_CLEAR_MASK;
    tmpreg |= QSPI_Interval;
    QUADSPIx->PIR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_MemoryMappedMode_SetTimeout
 */
void QSPI_MemoryMappedMode_SetTimeout(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_Timeout)
{
    uint32_t tmpreg = QUADSPIx->LPTR;
    tmpreg &= QSPI_LPTR_CLEAR_MASK;
    tmpreg |= QSPI_Timeout;
    QUADSPIx->LPTR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_SetAddress
 */
void QSPI_SetAddress(QSPI_TypeDef *QSPIx, uint32_t QSPI_Address)
{
    QSPIx->AR = QSPI_Address;
}

/*********************************************************************
 * @fn      QSPI_SetAlternateByte
 */
void QSPI_SetAlternateByte(QSPI_TypeDef *QSPIx, uint32_t QSPI_AlternateByte)
{
    QSPIx->ABR = QSPI_AlternateByte;
}

/*********************************************************************
 * @fn      QSPI_SetFIFOThreshold
 */
void QSPI_SetFIFOThreshold(QSPI_TypeDef *QSPIx, uint32_t QSPI_FIFOThreshold)
{
    uint32_t tmpreg = QSPIx->CR;
    tmpreg &= QSPI_CR_CLEAR_FIFOTHRESHOLD_MASK;
    tmpreg |= (QSPI_FIFOThreshold << 8);
    QSPIx->CR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_SetDataLength
 */
void QSPI_SetDataLength(QSPI_TypeDef *QSPIx, uint32_t QSPI_DataLength)
{
    QSPIx->DLR = QSPI_DataLength - 1;
}

/*********************************************************************
 * @fn      QSPI_TimeoutCounterCmd
 */
void QSPI_TimeoutCounterCmd(QSPI_TypeDef *QSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QSPIx->CR |= QSPI_CR_TCEN;
    }
    else
    {
        QSPIx->CR &= ~QSPI_CR_TCEN;
    }
}

/*********************************************************************
 * @fn      QSPI_AutoPollingModeStopCmd
 */
void QSPI_AutoPollingModeStopCmd(QSPI_TypeDef *QSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QSPIx->CR |= QSPI_CR_APMS;
    }
    else
    {
        QSPIx->CR &= ~QSPI_CR_APMS;
    }
}

/*********************************************************************
 * @fn      QSPI_AbortRequest
 */
void QSPI_AbortRequest(QSPI_TypeDef *QSPIx)
{
    QSPIx->CR |= QSPI_CR_ABORT;
}

/*********************************************************************
 * @fn      QSPI_DualFlashMode_Cmd
 */
void QSPI_DualFlashMode_Cmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QUADSPIx->CR |= QSPI_CR_DFM;
    }
    else
    {
        QUADSPIx->CR &= ~QSPI_CR_DFM;
    }
}

/*********************************************************************
 * @fn      QSPI_SendData8
 *
 * @brief   Sends 8-bit data through QSPI. Accesses DR at byte offset +0x20
 *          from the QSPI base (same technique as CH32V205).
 */
void QSPI_SendData8(QSPI_TypeDef *QUADSPIx, uint8_t Data)
{
    uint32_t qspibase = (uint32_t)QUADSPIx;
    qspibase += 0x20;
    *(__IO uint8_t *)qspibase = Data;
}

/*********************************************************************
 * @fn      QSPI_SendData16
 */
void QSPI_SendData16(QSPI_TypeDef *QUADSPIx, uint16_t Data)
{
    uint32_t qspibase = (uint32_t)QUADSPIx;
    qspibase += 0x20;
    *(__IO uint16_t *)qspibase = Data;
}

/*********************************************************************
 * @fn      QSPI_SendData32
 */
void QSPI_SendData32(QSPI_TypeDef *QUADSPIx, uint32_t Data)
{
    QUADSPIx->DR = Data;
}

/*********************************************************************
 * @fn      QSPI_ReceiveData8
 */
uint8_t QSPI_ReceiveData8(QSPI_TypeDef *QUADSPIx)
{
    uint32_t qspibase = (uint32_t)QUADSPIx;
    qspibase += 0x20;
    return *(__IO uint8_t *)qspibase;
}

/*********************************************************************
 * @fn      QSPI_ReceiveData16
 */
uint16_t QSPI_ReceiveData16(QSPI_TypeDef *QUADSPIx)
{
    uint32_t qspibase = (uint32_t)QUADSPIx;
    qspibase += 0x20;
    return *(__IO uint16_t *)qspibase;
}

/*********************************************************************
 * @fn      QSPI_ReceiveData32
 */
uint32_t QSPI_ReceiveData32(QSPI_TypeDef *QUADSPIx)
{
    return QUADSPIx->DR;
}

/*********************************************************************
 * @fn      QSPI_DMACmd
 */
void QSPI_DMACmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QUADSPIx->CR |= QSPI_CR_DMAEN;
    }
    else
    {
        QUADSPIx->CR &= ~QSPI_CR_DMAEN;
    }
}

/*********************************************************************
 * @fn      QSPI_SetDMAAddress
 *
 * @brief   Sets the DMA buffer address for QSPI indirect transfers.
 *          When DMA is enabled (QSPI_DMACmd), the QSPI peripheral
 *          reads/writes data directly from/to this RAM address instead
 *          of requiring CPU to read/write the data register.
 *
 *          CH587 has a built-in simple DMA engine in the QSPI peripheral.
 *          No external DMA controller configuration is needed.
 *
 * @param   QSPIx            - QSPI1
 * @param   QSPI_DMAAddress  - RAM buffer address, must be 4-byte aligned
 *                             and within the lower 256KB of RAM
 *                             (0x20000000 ~ 0x2003FFFF).
 */
void QSPI_SetDMAAddress(QSPI_TypeDef *QSPIx, uint32_t QSPI_DMAAddress)
{
    QSPIx->DMA = (QSPI_DMAAddress & 0x3FFFF);
}

/*********************************************************************
 * @fn      QSPI_Start
 */
void QSPI_Start(QSPI_TypeDef *QSPIx)
{
    QSPIx->CR |= QSPI_CR_START;
}

/*********************************************************************
 * @fn      QSPI_ITConfig
 */
void QSPI_ITConfig(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_IT, FunctionalState NewState)
{
    uint32_t tmpreg = QUADSPIx->CR;
    if (NewState != DISABLE)
    {
        tmpreg |= (uint32_t)(QSPI_IT & QSPI_CR_INTERRUPT_MASK);
    }
    else
    {
        tmpreg &= ~(uint32_t)(QSPI_IT & QSPI_CR_INTERRUPT_MASK);
    }
    QUADSPIx->CR = tmpreg;
}

/*********************************************************************
 * @fn      QSPI_GetFIFOLevel
 */
uint32_t QSPI_GetFIFOLevel(QSPI_TypeDef *QUADSPIx)
{
    return ((QUADSPIx->SR & QSPI_SR_FLEVEL) >> 8);
}

/*********************************************************************
 * @fn      QSPI_GetFMode
 */
uint32_t QSPI_GetFMode(QSPI_TypeDef *QUADSPIx)
{
    return (QUADSPIx->CCR & QSPI_CCR_FMODE);
}

/*********************************************************************
 * @fn      QSPI_GetFlagStatus
 */
FlagStatus QSPI_GetFlagStatus(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_FLAG)
{
    if ((QUADSPIx->SR & QSPI_FLAG) != RESET)
    {
        return SET;
    }
    return RESET;
}

/*********************************************************************
 * @fn      QSPI_ClearFlag
 */
void QSPI_ClearFlag(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_FLAG)
{
    QUADSPIx->FCR = QSPI_FLAG;
}

/*********************************************************************
 * @fn      QSPI_GetITStatus
 */
ITStatus QSPI_GetITStatus(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_IT)
{
    uint32_t tmpcreg = QUADSPIx->CR;
    tmpcreg &= (uint32_t)(QSPI_IT & QSPI_CR_INTERRUPT_MASK);

    uint32_t tmpsreg = QUADSPIx->SR;
    tmpsreg &= (uint32_t)(QSPI_IT & QSPI_SR_INTERRUPT_MASK);

    if ((tmpcreg != RESET) && (tmpsreg != RESET))
    {
        return SET;
    }
    return RESET;
}

/*********************************************************************
 * @fn      QSPI_ClearITPendingBit
 */
void QSPI_ClearITPendingBit(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_IT)
{
    QUADSPIx->FCR = (uint32_t)(QSPI_IT & QSPI_FSR_INTERRUPT_MASK);
}

/*********************************************************************
 * @fn      QSPI_EnableQuad
 */
void QSPI_EnableQuad(QSPI_TypeDef *QSPIx, FunctionalState NewState)
{
    if (NewState != DISABLE)
    {
        QSPIx->CR |= QSPI_SIOXEN;
    }
    else
    {
        QSPIx->CR &= ~QSPI_SIOXEN;
    }
}
