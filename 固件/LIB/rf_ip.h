/********************************** (C) COPYRIGHT *******************************
* File Name          : rf_ip.h
* Author             : wch
* Version            : V1.00
* Date               : 2024/04/09
* Description        : 
*******************************************************************************/



/******************************************************************************/
#ifndef __RF_IP_H__
#define __RF_IP_H__

 /***************************************************
 * Includes
 */
#include "ip_core.h"

/***************************************************
 * Global variables
 */
// rf ip cmd mode
#define   CMD_TX_WAIT             1
#define   CMD_TX_TX               2
#define   CMD_TX_RX               3
#define   CMD_RX_RX               4
#define   CMD_RX_TX               5

// 2.4G mode
#define BB_DevSetTxCrcInit(crc)         { gptrBBReg->TX_CRC_INIT.CRC_INIT = crc; }
#define BB_DevSetTxCrcPoly(y)           { gptrBBReg->TX_CRC_POLY.CRC_POLY = y; }
#define BB_DevSetTxAccAddr(addr1,addr2) { gptrBBReg->TX_ACCS_ADDR = addr1; gptrBBReg->TX_ACCS_ADDR1 = addr2; }
#define BB_DevSetRxCrcInit(crc)         { gptrBBReg->RX_CRC_INIT.CRC_INIT = crc; }
#define BB_DevSetRxCrcPoly(y)           { gptrBBReg->RX_CRC_POLY.CRC_POLY = y; }
#define BB_DevSetRxAccAddr(addr1,addr2) { gptrBBReg->RX_ACCS_ADDR = addr1; gptrBBReg->RX_ACCS_ADDR1=addr2;}
#define BB_DevSetTxPreamble(pre)        { gptrBBReg->TX_PREAMBLE_ADDR = pre; }


typedef struct tag_rf_ip_para {
    uint32_t frequency;
    uint8_t linkLayerStates;
    uint8_t cmdMode;
    int8_t TxPower;
}rf_ip_para_t;
extern rf_ip_para_t gRFIPPara;

extern rfipRx_t *pRxParam;
extern uint8_t gPHYMode;

/**
 * @brief       
 *
 * input parameters
 *
 * @param       time - us(unit)
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__inline __attribute__((__always_inline__))
void  rfip_set_wait_ack_timeout( uint32_t us )
{
    uint32_t int_sta;

    int_sta = gptrLLEReg->LLEINTMASK.RegVal;
    gptrLLEReg->LLEINTMASK.RegVal = (int_sta&(~RB_WRITE_TIM5_INT));
    asm("fence.i");
    gptrLLEReg->LLESTAT.RegVal = RB_WRITE_TIM5_INT;
    gptrLLEReg->LLETMR5COUNTER = 2*(us);
    gptrLLEReg->LLEINTMASK.RegVal = int_sta;
}
#define  RB_RFIP_TIMEOUT        RB_WRITE_TIM5_INT
#define TIM_RFIP_TIMEOUT        R32_LLE_LLETMR5
#define TIM_RFIP_CLEAR          {R32_LLE_LLETMR5=0;gptrLLEReg->LLESTAT.RegVal = RB_WRITE_TIM5_INT;}

/**
 * @brief   rf mode single channel mode.
 *
 * @param   ch - rf channel,f=2402+ch*2 MHz, ch=0,...,39
 *
 * @return  0 - success, 1- phy busy
 */
bStatus_t RFIP_SingleChannel( uint8_t ch );

/**
 * @brief   used to stop single channel mode.
 *
 * @param   None.
 *
 * @return  None.
 */
void RFIP_TestEnd( void );

/**
 * @brief
 *
 * @param   None.
 *
 * @return  None.
 */
bStatus_t RFIP_RegInit( pfnProcessIrq pfn );

/**
 * @brief
 *
 * @param   None.
 *
 * @return  None.
 */
void RFIP_SetPHYIdle( void  );

/**
 * @brief   library-basic initial
 *
 * @param   pConf - rfRole config
 *
 * @return  0-success.
 */
bStatus_t RFRole_BasicInit( rfRoleConfig_t *pConf );

/**
 * @brief   set tx parameter and start tx
 *
 * @param   pParm - rfip tx parameter
 *
 * @return  0-success.
 */
bStatus_t RFIP_SetTx( rfipTx_t *pParm );

/**
 * @brief   set tx parameter
 *
 * @param   pParm - rfip tx parameter
 *
 * @return  0-success.
 */
bStatus_t RFIP_SetParmExTx( rfipTx_t *pParm );

/**
 * @brief   start tx
 *
 * @param   pParm - rfip tx parameter
 *
 * @return  0-success.
 */
bStatus_t RFIP_SetRxSwitchExTx( rfipTx_t *pParm );

/**
 * @brief   set rx parameter and start rx
 *
 * @param   pParm - rfip rx parameter
 *
 * @return  0-success.
 */
bStatus_t RFIP_SetRx( rfipRx_t *pParm );

#endif //__IP_H__
