/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_qspi.h
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2021/11/17
 * Description        : head file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#ifndef __CH58x_QSPI_H__
#define __CH58x_QSPI_H__

#ifdef __cplusplus
extern "C" {
#endif

/* ========================================================================== */
/* QSPI Register Structure (maps to QSPI base 0x4000E400)                    */
/* ========================================================================== */

typedef struct
{
    volatile uint32_t CR;       /* 0x00: Control Register                        */
    volatile uint32_t DCR;      /* 0x04: Device Configuration Register           */
    volatile uint32_t SR;       /* 0x08: Status Register                         */
    volatile uint32_t FCR;      /* 0x0C: Flag Clear Register                     */
    volatile uint32_t DLR;      /* 0x10: Data Length Register                    */
    volatile uint32_t CCR;      /* 0x14: Communication Configuration Register    */
    volatile uint32_t AR;       /* 0x18: Address Register                        */
    volatile uint32_t ABR;      /* 0x1C: Alternate Bytes Register                */
    volatile uint32_t DR;       /* 0x20: Data Register                           */
    volatile uint32_t PSMKR;    /* 0x24: Polling Status Mask Register            */
    volatile uint32_t PSMAR;    /* 0x28: Polling Status Match Register           */
    volatile uint32_t PIR;      /* 0x2C: Polling Interval Register               */
    volatile uint32_t LPTR;     /* 0x30: Low-Power Timeout Register              */
    volatile uint32_t DMA;      /* 0x34: DMA Address Register                    */
    volatile uint32_t FIFOSR;   /* 0x38: FIFO Status Register                    */
} QSPI_TypeDef;

/* ========================================================================== */
/* Peripheral Base Address                                                    */
/* ========================================================================== */

#define QSPI1_BASE              ((uint32_t)0x4000E400)
#define QSPI1                   ((QSPI_TypeDef *)QSPI1_BASE)

/* ========================================================================== */
/* CR - Control Register bits (offset 0x00)                                   */
/* ========================================================================== */

#define QSPI_CR_EN              ((uint32_t)0x00000001)
#define QSPI_CR_ABORT           ((uint32_t)0x00000002)
#define QSPI_CR_DMAEN           ((uint32_t)0x00000004)
#define QSPI_CR_TCEN            ((uint32_t)0x00000008)
#define QSPI_CR_START           ((uint32_t)0x00000020)
#define QSPI_CR_DFM             ((uint32_t)0x00000040)
#define QSPI_CR_FSEL            ((uint32_t)0x00000080)

#define QSPI_CR_FTHRES          ((uint32_t)0x00001F00)
#define QSPI_CR_FTHRES_0        ((uint32_t)0x00000100)
#define QSPI_CR_FTHRES_1        ((uint32_t)0x00000200)
#define QSPI_CR_FTHRES_2        ((uint32_t)0x00000400)
#define QSPI_CR_FTHRES_3        ((uint32_t)0x00000800)
#define QSPI_CR_FTHRES_4        ((uint32_t)0x00001000)

#define QSPI_CR_SIOXEN          ((uint32_t)0x00002000)

#define QSPI_CR_TEIE            ((uint32_t)0x00010000)
#define QSPI_CR_TCIE            ((uint32_t)0x00020000)
#define QSPI_CR_FTIE            ((uint32_t)0x00040000)
#define QSPI_CR_SMIE            ((uint32_t)0x00080000)
#define QSPI_CR_TOIE            ((uint32_t)0x00100000)
#define QSPI_CR_APMS            ((uint32_t)0x00400000)
#define QSPI_CR_PMM             ((uint32_t)0x00800000)

#define QSPI_CR_PRESCALER       ((uint32_t)0xFF000000)
#define QSPI_CR_PRESCALER_0     ((uint32_t)0x01000000)
#define QSPI_CR_PRESCALER_1     ((uint32_t)0x02000000)
#define QSPI_CR_PRESCALER_2     ((uint32_t)0x04000000)
#define QSPI_CR_PRESCALER_3     ((uint32_t)0x08000000)
#define QSPI_CR_PRESCALER_4     ((uint32_t)0x10000000)
#define QSPI_CR_PRESCALER_5     ((uint32_t)0x20000000)
#define QSPI_CR_PRESCALER_6     ((uint32_t)0x40000000)
#define QSPI_CR_PRESCALER_7     ((uint32_t)0x80000000)

/* ========================================================================== */
/* DCR - Device Configuration Register bits (offset 0x04)                     */
/* ========================================================================== */

#define QSPI_DCR_CKMODE         ((uint32_t)0x00000001)

#define QSPI_DCR_CSHT           ((uint32_t)0x00000700)
#define QSPI_DCR_CSHT_0         ((uint32_t)0x00000100)
#define QSPI_DCR_CSHT_1         ((uint32_t)0x00000200)
#define QSPI_DCR_CSHT_2         ((uint32_t)0x00000400)

#define QSPI_DCR_FSIZE          ((uint32_t)0x001F0000)
#define QSPI_DCR_FSIZE_0        ((uint32_t)0x00010000)
#define QSPI_DCR_FSIZE_1        ((uint32_t)0x00020000)
#define QSPI_DCR_FSIZE_2        ((uint32_t)0x00040000)
#define QSPI_DCR_FSIZE_3        ((uint32_t)0x00080000)
#define QSPI_DCR_FSIZE_4        ((uint32_t)0x00100000)

/* ========================================================================== */
/* SR - Status Register bits (offset 0x08)                                    */
/* ========================================================================== */

#define QSPI_SR_TEF             ((uint32_t)0x00000001)
#define QSPI_SR_TCF             ((uint32_t)0x00000002)
#define QSPI_SR_FTF             ((uint32_t)0x00000004)
#define QSPI_SR_SMF             ((uint32_t)0x00000008)
#define QSPI_SR_TOF             ((uint32_t)0x00000010)
#define QSPI_SR_BUSY            ((uint32_t)0x00000020)

#define QSPI_SR_FLEVEL          ((uint32_t)0x00003F00)
#define QSPI_SR_FLEVEL_0        ((uint32_t)0x00000100)
#define QSPI_SR_FLEVEL_1        ((uint32_t)0x00000200)
#define QSPI_SR_FLEVEL_2        ((uint32_t)0x00000400)
#define QSPI_SR_FLEVEL_3        ((uint32_t)0x00000800)
#define QSPI_SR_FLEVEL_4        ((uint32_t)0x00001000)
#define QSPI_SR_FLEVEL_5        ((uint32_t)0x00002000)

#define QSPI_SR_IDLEF           ((uint32_t)0x00010000)

/* ========================================================================== */
/* FCR - Flag Clear Register bits (offset 0x0C)                               */
/* ========================================================================== */

#define QSPI_FCR_CTEF           ((uint32_t)0x00000001)
#define QSPI_FCR_CTCF           ((uint32_t)0x00000002)
#define QSPI_FCR_CSMF           ((uint32_t)0x00000008)
#define QSPI_FCR_CTOF           ((uint32_t)0x00000010)

/* ========================================================================== */
/* CCR - Communication Configuration Register bits (offset 0x14)              */
/* ========================================================================== */

#define QSPI_CCR_INSTRUCTION        ((uint32_t)0x000000FF)
#define QSPI_CCR_INSTRUCTION_0      ((uint32_t)0x00000001)
#define QSPI_CCR_INSTRUCTION_1      ((uint32_t)0x00000002)
#define QSPI_CCR_INSTRUCTION_2      ((uint32_t)0x00000004)
#define QSPI_CCR_INSTRUCTION_3      ((uint32_t)0x00000008)
#define QSPI_CCR_INSTRUCTION_4      ((uint32_t)0x00000010)
#define QSPI_CCR_INSTRUCTION_5      ((uint32_t)0x00000020)
#define QSPI_CCR_INSTRUCTION_6      ((uint32_t)0x00000040)
#define QSPI_CCR_INSTRUCTION_7      ((uint32_t)0x00000080)

#define QSPI_CCR_IMODE              ((uint32_t)0x00000300)
#define QSPI_CCR_IMODE_0            ((uint32_t)0x00000100)
#define QSPI_CCR_IMODE_1            ((uint32_t)0x00000200)

#define QSPI_CCR_ADMODE             ((uint32_t)0x00000C00)
#define QSPI_CCR_ADMODE_0           ((uint32_t)0x00000400)
#define QSPI_CCR_ADMODE_1           ((uint32_t)0x00000800)

#define QSPI_CCR_ADSIZE             ((uint32_t)0x00003000)
#define QSPI_CCR_ADSIZE_0           ((uint32_t)0x00001000)
#define QSPI_CCR_ADSIZE_1           ((uint32_t)0x00002000)

#define QSPI_CCR_ABMODE             ((uint32_t)0x0000C000)
#define QSPI_CCR_ABMODE_0           ((uint32_t)0x00004000)
#define QSPI_CCR_ABMODE_1           ((uint32_t)0x00008000)

#define QSPI_CCR_ABSIZE             ((uint32_t)0x00030000)
#define QSPI_CCR_ABSIZE_0           ((uint32_t)0x00010000)
#define QSPI_CCR_ABSIZE_1           ((uint32_t)0x00020000)

#define QSPI_CCR_DCYC               ((uint32_t)0x007C0000)
#define QSPI_CCR_DCYC_0             ((uint32_t)0x00040000)
#define QSPI_CCR_DCYC_1             ((uint32_t)0x00080000)
#define QSPI_CCR_DCYC_2             ((uint32_t)0x00100000)
#define QSPI_CCR_DCYC_3             ((uint32_t)0x00200000)
#define QSPI_CCR_DCYC_4             ((uint32_t)0x00400000)

#define QSPI_CCR_DMODE              ((uint32_t)0x03000000)
#define QSPI_CCR_DMODE_0            ((uint32_t)0x01000000)
#define QSPI_CCR_DMODE_1            ((uint32_t)0x02000000)

#define QSPI_CCR_FMODE              ((uint32_t)0x0C000000)
#define QSPI_CCR_FMODE_0            ((uint32_t)0x04000000)
#define QSPI_CCR_FMODE_1            ((uint32_t)0x08000000)

#define QSPI_CCR_SIOO               ((uint32_t)0x10000000)

#define QSPI_CCR_MEMMAP             ((uint32_t)0x80000000)

/* ========================================================================== */
/* FIFOSR - FIFO Status Register bits (offset 0x38)                           */
/* ========================================================================== */

#define QSPI_FSR_FIFO_CNT           ((uint32_t)0x0000003F)
#define QSPI_FSR_FIFO_FULL          ((uint32_t)0x00000040)
#define QSPI_FSR_FIFO_EMPTY         ((uint32_t)0x00000080)
#define QSPI_FSR_FIFO_OV            ((uint32_t)0x00000100)
#define QSPI_FSR_FIFO_UD            ((uint32_t)0x00000200)

/* ========================================================================== */
/* Init Structure Types                                                       */
/* ========================================================================== */

typedef struct
{
    uint32_t QSPI_Prescaler;
    uint32_t QSPI_CKMode;
    uint32_t QSPI_CSHTime;
    uint32_t QSPI_FSize;
    uint32_t QSPI_FSelect;
    uint32_t QSPI_DFlash;
} QSPI_InitTypeDef;

typedef struct
{
    uint32_t QSPI_ComConfig_MemMap;
    uint32_t QSPI_ComConfig_FMode;
    uint32_t QSPI_ComConfig_SIOOMode;
    uint32_t QSPI_ComConfig_DMode;
    uint32_t QSPI_ComConfig_DummyCycles;
    uint32_t QSPI_ComConfig_ABSize;
    uint32_t QSPI_ComConfig_ABMode;
    uint32_t QSPI_ComConfig_ADSize;
    uint32_t QSPI_ComConfig_ADMode;
    uint32_t QSPI_ComConfig_IMode;
    uint32_t QSPI_ComConfig_Ins;
} QSPI_ComConfig_InitTypeDef;

/* ========================================================================== */
/* Clock Mode                                                                 */
/* ========================================================================== */

#define QSPI_CKMode_Mode0           ((uint32_t)0x00000000)
#define QSPI_CKMode_Mode3           ((uint32_t)QSPI_DCR_CKMODE)

/* ========================================================================== */
/* Chip Select High Time                                                      */
/* ========================================================================== */

#define QSPI_CSHTime_1Cycle         ((uint32_t)0x00000000)
#define QSPI_CSHTime_2Cycle         ((uint32_t)QSPI_DCR_CSHT_0)
#define QSPI_CSHTime_3Cycle         ((uint32_t)QSPI_DCR_CSHT_1)
#define QSPI_CSHTime_4Cycle         ((uint32_t)(QSPI_DCR_CSHT_0 | QSPI_DCR_CSHT_1))
#define QSPI_CSHTime_5Cycle         ((uint32_t)QSPI_DCR_CSHT_2)
#define QSPI_CSHTime_6Cycle         ((uint32_t)(QSPI_DCR_CSHT_2 | QSPI_DCR_CSHT_0))
#define QSPI_CSHTime_7Cycle         ((uint32_t)(QSPI_DCR_CSHT_2 | QSPI_DCR_CSHT_1))
#define QSPI_CSHTime_8Cycle         ((uint32_t)QSPI_DCR_CSHT)

/* ========================================================================== */
/* Flash Select / Dual Flash                                                  */
/* ========================================================================== */

#define QSPI_FSelect_1              ((uint32_t)0x00000000)
#define QSPI_FSelect_2              ((uint32_t)QSPI_CR_FSEL)
#define QSPI_DFlash_Disable         ((uint32_t)0x00000000)
#define QSPI_DFlash_Enable          ((uint32_t)QSPI_CR_DFM)

/* ========================================================================== */
/* Functional Mode                                                            */
/* ========================================================================== */

#define QSPI_ComConfig_FMode_Indirect_Write   ((uint32_t)0x00000000)
#define QSPI_ComConfig_FMode_Indirect_Read    ((uint32_t)QSPI_CCR_FMODE_0)
#define QSPI_ComConfig_FMode_Auto_Polling     ((uint32_t)QSPI_CCR_FMODE_1)
#define QSPI_ComConfig_FMode_Memory_Mapped    ((uint32_t)QSPI_CCR_FMODE)

/* ========================================================================== */
/* Memory Mapping Mode                                                */
/* ========================================================================== */

#define QSPI_ComConfig_MemMap_Disable       ((uint32_t)0x00000000)
#define QSPI_ComConfig_MemMap_Enable        ((uint32_t)QSPI_CCR_MEMMAP)

/* ========================================================================== */
/* Send Instruction Only Once                                                 */
/* ========================================================================== */

#define QSPI_ComConfig_SIOOMode_Disable       ((uint32_t)0x00000000)
#define QSPI_ComConfig_SIOOMode_Enable        ((uint32_t)QSPI_CCR_SIOO)

/* ========================================================================== */
/* Data Mode                                                                  */
/* ========================================================================== */

#define QSPI_ComConfig_DMode_NoData           ((uint32_t)0x00000000)
#define QSPI_ComConfig_DMode_1Line            ((uint32_t)QSPI_CCR_DMODE_0)
#define QSPI_ComConfig_DMode_2Line            ((uint32_t)QSPI_CCR_DMODE_1)
#define QSPI_ComConfig_DMode_4Line            ((uint32_t)QSPI_CCR_DMODE)

/* ========================================================================== */
/* Alternate Bytes Size                                                       */
/* ========================================================================== */

#define QSPI_ComConfig_ABSize_8bit            ((uint32_t)0x00000000)
#define QSPI_ComConfig_ABSize_16bit           ((uint32_t)QSPI_CCR_ABSIZE_0)
#define QSPI_ComConfig_ABSize_24bit           ((uint32_t)QSPI_CCR_ABSIZE_1)
#define QSPI_ComConfig_ABSize_32bit           ((uint32_t)QSPI_CCR_ABSIZE)

/* ========================================================================== */
/* Alternate Bytes Mode                                                       */
/* ========================================================================== */

#define QSPI_ComConfig_ABMode_NoAlternateByte ((uint32_t)0x00000000)
#define QSPI_ComConfig_ABMode_1Line           ((uint32_t)QSPI_CCR_ABMODE_0)
#define QSPI_ComConfig_ABMode_2Line           ((uint32_t)QSPI_CCR_ABMODE_1)
#define QSPI_ComConfig_ABMode_4Line           ((uint32_t)QSPI_CCR_ABMODE)

/* ========================================================================== */
/* Address Size                                                               */
/* ========================================================================== */

#define QSPI_ComConfig_ADSize_8bit            ((uint32_t)0x00000000)
#define QSPI_ComConfig_ADSize_16bit           ((uint32_t)QSPI_CCR_ADSIZE_0)
#define QSPI_ComConfig_ADSize_24bit           ((uint32_t)QSPI_CCR_ADSIZE_1)
#define QSPI_ComConfig_ADSize_32bit           ((uint32_t)QSPI_CCR_ADSIZE)

/* ========================================================================== */
/* Address Mode                                                               */
/* ========================================================================== */

#define QSPI_ComConfig_ADMode_NoAddress       ((uint32_t)0x00000000)
#define QSPI_ComConfig_ADMode_1Line           ((uint32_t)QSPI_CCR_ADMODE_0)
#define QSPI_ComConfig_ADMode_2Line           ((uint32_t)QSPI_CCR_ADMODE_1)
#define QSPI_ComConfig_ADMode_4Line           ((uint32_t)QSPI_CCR_ADMODE)

/* ========================================================================== */
/* Instruction Mode                                                           */
/* ========================================================================== */

#define QSPI_ComConfig_IMode_NoInstruction    ((uint32_t)0x00000000)
#define QSPI_ComConfig_IMode_1Line            ((uint32_t)QSPI_CCR_IMODE_0)
#define QSPI_ComConfig_IMode_2Line            ((uint32_t)QSPI_CCR_IMODE_1)
#define QSPI_ComConfig_IMode_4Line            ((uint32_t)QSPI_CCR_IMODE)

/* ========================================================================== */
/* Interrupt Definitions                                                      */
/* ========================================================================== */

#define QSPI_IT_TO              (uint32_t)(QSPI_CR_TOIE | QSPI_SR_TOF)
#define QSPI_IT_SM              (uint32_t)(QSPI_CR_SMIE | QSPI_SR_SMF)
#define QSPI_IT_FT              (uint32_t)(QSPI_CR_FTIE | QSPI_SR_FTF)
#define QSPI_IT_TC              (uint32_t)(QSPI_CR_TCIE | QSPI_SR_TCF)
#define QSPI_IT_TE              (uint32_t)(QSPI_CR_TEIE | QSPI_SR_TEF)

/* ========================================================================== */
/* Flag Definitions                                                           */
/* ========================================================================== */

#define QSPI_FLAG_TO            QSPI_SR_TOF
#define QSPI_FLAG_SM            QSPI_SR_SMF
#define QSPI_FLAG_FT            QSPI_SR_FTF
#define QSPI_FLAG_TC            QSPI_SR_TCF
#define QSPI_FLAG_TE            QSPI_SR_TEF
#define QSPI_FLAG_BUSY          QSPI_SR_BUSY
#define QSPI_FLAG_IDLE          QSPI_SR_IDLEF

/* ========================================================================== */
/* Polling Match Mode                                                         */
/* ========================================================================== */

#define QSPI_PMM_AND            ((uint32_t)0x00000000)
#define QSPI_PMM_OR             ((uint32_t)QSPI_CR_PMM)

/* ========================================================================== */
/* SIOXEN (Quad Enable helper)                                               */
/* ========================================================================== */

#define QSPI_SIOXEN             ((uint32_t)0x00002000)

#ifdef __cplusplus
}
#endif


#endif // __CH58x_QSPI_H__
