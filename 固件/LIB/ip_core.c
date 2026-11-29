/********************************** (C) COPYRIGHT *******************************
* File Name          : ip_core.c
* Author             : wch
* Version            : V1.0
* Date               : 2026/03/04
* Description        : CH587
*******************************************************************************/



/******************************************************************************/
/* 头文件包含 */
/***************************************************
 * Includes
 */
#include "tmos.h"
#include "ip_core.h"
#include "CH587SFR.h"
#include "core_riscv.h"

__attribute__((__aligned__(4))) uint8_t rfipRxBuf[272];
__attribute__((__aligned__(4))) uint8_t rfipTxBuf[264];
/***************************************************
 * Global variables
 */
pfnProcessIrq  lleProcess=0;
pfnLenValid  pfnLenValidHandle;

#define  T0       140
#define  T0_P2    118

PDEVICE_BB gptrBBReg;
PDEVICE_LLE gptrLLEReg;
static blePaControlConfig_t *gPaControl;
uint32_t gFrameSpaceTx; // 0.5us*n
uint32_t gFrameSpaceRx; // 0.5us*n

int8_t gPowerTab[15][2] =
{
        {7, LL_TX_PWR_7_DBM},
        {6, LL_TX_PWR_6_DBM},
        {5, LL_TX_PWR_5_DBM},
        {4, LL_TX_PWR_4_DBM},
        {3, LL_TX_PWR_3_DBM},
        {2, LL_TX_PWR_2_DBM},
        {1, LL_TX_PWR_1_DBM},
        {0, LL_TX_PWR_0_DBM},
        {-1, LL_TX_PWR_MINUS_1_DBM},
        {-3, LL_TX_PWR_MINUS_3_DBM},
        {-5, LL_TX_PWR_MINUS_10_DBM},
        {-8, LL_TX_PWR_MINUS_8_DBM},
        {-10, LL_TX_PWR_MINUS_10_DBM},
        {-15, LL_TX_PWR_MINUS_15_DBM},
        {-20, LL_TX_PWR_MINUS_20_DBM}
};


/*
 * @fn      LLE_IRQSubHandler
 *
 * @brief   LLE_interrupt service routine
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void LLE_IRQSubHandler( void )
{
    uint32_t intsta = gptrLLEReg->LLESTAT.RegVal&gptrLLEReg->LLEINTMASK.RegVal;
    if( intsta ){
        gptrLLEReg->LLESTAT.RegVal = intsta;
        if( lleProcess ) lleProcess( intsta );
    }
}

/*
 * @fn      BB_IRQLibFunction
 *
 * @brief   BB_interrupt service routine
 *
 * @param   none
 *
 * @return  none
 */
__attribute__((interrupt("WCH-Interrupt-fast")))
__HIGH_CODE
void BB_IRQLibFunction( void )
{
    BB_IRQLibHandler();
    if( gptrBBReg->INT_STATUS.RX_LEN_VLD ){
        gptrBBReg->INT_STATUS.RX_LEN_VLD = 1;
        if( pfnLenValidHandle ) {
            pfnLenValidHandle( gptrBBReg->BB_STATE.RCV_PKT_LEN );
        }
    }
}

/*
 * @fn    BB_DevSetTxPower
 *
 * @brief
 *
 * @param [in]
 *
 * @return  none
 */
__HIGH_CODE
void BB_DevSetTxPower( int8_t pwr )
{
    gptrBBReg->TX_CTRL.BB_TX_PWR = pwr;
}

__HIGH_CODE
int8_t BLE_ReadRssi( void )
{
    return gptrBBReg->BB_STATE.BLE_RSSI;
}

__HIGH_CODE
int8_t RFIP_ReadRssi( void )
{
    return gptrBBReg->BB_STATE.BLE_RSSI;
}

__HIGH_CODE
int16_t BLE_ReadCfo( void )
{
    uint16_t tmp;

    tmp = gptrBBReg->BB_STATE.CFO_EST;
    tmp >>= 4;
    if( tmp&0x200 ){
        tmp |= 0xFC00;
    }
    return tmp;
}

/*******************************************************************************
 * @fn          BB_DevSetLenValidCb
 *
 * @brief       only used in 4M PHY
 *
 * input parameters
 *
 * @param       processCB.
 *
 * output parameters
 *
 * @param
 *
 * @return      register val.
 */
 void BB_DevSetLenValidCb( pfnLenValid processCB )
{
    pfnLenValidHandle = processCB;
    gptrBBReg->INT_MASK.RegVal |= (1<<2);
    gptrRFENDReg->RFEND_RFPLLCR6.FTUNE_DIVIDER = 416; // 13us ftune sample
    gptrRFENDReg->RFEND_RFPLLCR3.CP_BIAS = 7;
    gptrRFENDReg->RFEND_RFPLLCR3.C1_LOOP = 0;
    gptrRFENDReg->RFEND_RFPLLCR3.C2_LOOP = 2;
    gptrRFENDReg->RFEND_RFPLLCR3.C3_LOOP = 0;
    gptrRFENDReg->RFEND_RFPLLCR3.R2_LOOP_FILTER = 0;
    gptrRFENDReg->RFEND_RFPLLCR3.R3_LOOP_FILTER = 0;
}

/*******************************************************************************
 * @fn          GetTxPower
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param
 *
 * @return      dBm.
 */
int8_t GetTxPower( uint8_t power_val )
{
    for( int i=0;i<15;i++ ){
        if( power_val >= gPowerTab[i][1] ){
            return gPowerTab[i][0];
        }
    }
    return gPowerTab[14][0];
}

/*******************************************************************************
 * @fn          SetTxPower
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param
 *
 * @return      register val.
 */
uint8_t SetTxPower( int8_t power_dbm )
{
    for( int i=14;i>=0;i-- ){
        if( power_dbm <= gPowerTab[i][0] ){
            return gPowerTab[i][1];
        }
    }
    return gPowerTab[0][1];
}

/*
 * @fn      AES_DevAESEnc
 *
 * @brief   AES encrypt plain text
 *
 * @param [in] uint8_t* key - a pointer to Key
 * @param [in] uint8_t* rnd - a pointer to random
 * @param [in] uint8_t* dat - a pointer to data
 * @param [out] uint8_t* enc - a pointer to encrypted data
 *
 * @return  s8 - status 1: succeed
 */
uint8_t AES_DevAESEnc( uint8_t* key, uint8_t* dat, uint8_t* enc )
{
    gptrAESReg->CCMMODE.RegVal = (1<<8);
    __nop(); __nop();
    gptrAESReg->CCMMODE.RegVal = AES_ENC;
    gptrAESReg->AESKEY0 = BUILD_UINT32( key[0],key[1],key[2],key[3] );
    gptrAESReg->AESKEY1 = BUILD_UINT32( key[4],key[5],key[6],key[7] );
    gptrAESReg->AESKEY2 = BUILD_UINT32( key[8],key[9],key[10],key[11] );
    gptrAESReg->AESKEY3 = BUILD_UINT32( key[12],key[13],key[14],key[15] );
    gptrAESReg->AESDATA0 = BUILD_UINT32( dat[0],dat[1],dat[2],dat[3] );
    gptrAESReg->AESDATA1 = BUILD_UINT32( dat[4],dat[5],dat[6],dat[7] );
    gptrAESReg->AESDATA2 = BUILD_UINT32( dat[8],dat[9],dat[10],dat[11] );
    gptrAESReg->AESDATA3 = BUILD_UINT32( dat[12],dat[13],dat[14],dat[15] );
    gptrAESReg->CCMINT.AES_FINISH = 0;
    gptrAESReg->CCMMODE.KICK_START = AES_KICK_START;
    while( gptrAESReg->CCMINT.AES_FINISH == 0 );
    enc[0] = gptrAESReg->AESDATA0;
    enc[1] = gptrAESReg->AESDATA0>>8;
    enc[2] = gptrAESReg->AESDATA0>>16;
    enc[3] = gptrAESReg->AESDATA0>>24;
    enc[4] = gptrAESReg->AESDATA1;
    enc[5] = gptrAESReg->AESDATA1>>8;
    enc[6] = gptrAESReg->AESDATA1>>16;
    enc[7] = gptrAESReg->AESDATA1>>24;
    enc[8] = gptrAESReg->AESDATA2;
    enc[9] = gptrAESReg->AESDATA2>>8;
    enc[10] = gptrAESReg->AESDATA2>>16;
    enc[11] = gptrAESReg->AESDATA2>>24;
    enc[12] = gptrAESReg->AESDATA3;
    enc[13] = gptrAESReg->AESDATA3>>8;
    enc[14] = gptrAESReg->AESDATA3>>16;
    enc[15] = gptrAESReg->AESDATA3>>24;
    return 0;
}

/*
 * @fn      AES_DevAESDec
 *
 * @brief   AES decrypt encrypted packet
 *
 * @param [in] uint8_t* key - a pointer to Key
 * @param [in] uint8_t* dat - a pointer to encrpyted dat
 * @param [out] uint8_t* dec - a pointer to decrypted data
 *
 * @return  s8 - status
 */
uint8_t AES_DevAESDec( uint8_t* key, uint8_t* dat, uint8_t* dec )
{
    gptrAESReg->CCMMODE.RegVal = (1<<8);
    __nop(); __nop();
    gptrAESReg->CCMMODE.RegVal = AES_DEC<<1;
    gptrAESReg->AESKEY0 = BUILD_UINT32( key[0],key[1],key[2],key[3] );
    gptrAESReg->AESKEY1 = BUILD_UINT32( key[4],key[5],key[6],key[7] );
    gptrAESReg->AESKEY2 = BUILD_UINT32( key[8],key[9],key[10],key[11] );
    gptrAESReg->AESKEY3 = BUILD_UINT32( key[12],key[13],key[14],key[15] );
    gptrAESReg->AESDATA0 = BUILD_UINT32( dat[0],dat[1],dat[2],dat[3] );
    gptrAESReg->AESDATA1 = BUILD_UINT32( dat[4],dat[5],dat[6],dat[7] );
    gptrAESReg->AESDATA2 = BUILD_UINT32( dat[8],dat[9],dat[10],dat[11] );
    gptrAESReg->AESDATA3 = BUILD_UINT32( dat[12],dat[13],dat[14],dat[15] );
    gptrAESReg->CCMINT.AES_FINISH = 0;
    gptrAESReg->CCMMODE.KICK_START = AES_KICK_START;
    while( gptrAESReg->CCMINT.AES_FINISH ) ;
    gptrAESReg->CCMMODE.RegVal = 0;
    dec[0] = gptrAESReg->AESDATA0;
    dec[1] = gptrAESReg->AESDATA0>>8;
    dec[2] = gptrAESReg->AESDATA0>>16;
    dec[3] = gptrAESReg->AESDATA0>>24;
    dec[4] = gptrAESReg->AESDATA1;
    dec[5] = gptrAESReg->AESDATA1>>8;
    dec[6] = gptrAESReg->AESDATA1>>16;
    dec[7] = gptrAESReg->AESDATA1>>24;
    dec[8] = gptrAESReg->AESDATA2;
    dec[9] = gptrAESReg->AESDATA2>>8;
    dec[10] = gptrAESReg->AESDATA2>>16;
    dec[11] = gptrAESReg->AESDATA2>>24;
    dec[12] = gptrAESReg->AESDATA3;
    dec[13] = gptrAESReg->AESDATA3>>8;
    dec[14] = gptrAESReg->AESDATA3>>16;
    dec[15] = gptrAESReg->AESDATA3>>24;
    return 0;
}

/*******************************************************************************
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void BLE_SetPHYTxMode( uint8_t mode, uint16_t length  )
{
    uint32_t int_sta,us;

   if(gPaControl){   // wait tx
        SRG_CAST(gPaControl->rxDisableGPIO) |= gPaControl->rx_pin;
        SRG_CAST(gPaControl->txEnableGPIO)  |= gPaControl->tx_pin;
    }
    if( mode == PHY_MODE_LE_2M ){ // 2M
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_2M;
        gptrBBReg->CFO_EST_CFG.PRE_LEN = 2;
        us = (((gFrameSpaceTx+gptrLLEReg->LLECFG.RESET_VAL)/2) + 8 + TIM_OF_US_2M(length) );
    }
    else{
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_1M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_1M;
        gptrBBReg->CFO_EST_CFG.PRE_LEN = 1;
        us = (((gFrameSpaceTx+gptrLLEReg->LLECFG.RESET_VAL)/2) + 8 + TIM_OF_US_1M(length) );
    }
    gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 0;
    gptrRFENDReg->RFEND_PGACR.SWCAP = 1;
    if( gFrameSpaceRx >= 150*2 )
    {
        gptrLLEReg->LLETMR1COUNTER = gFrameSpaceRx-(80*2);
        gptrLLEReg->LLETMR1P2COUNTER = T0_P2-10;
        gptrLLEReg->LLETMR2COUNTER = gFrameSpaceRx-(80*2);
        gptrLLEReg->LLETMR2P2COUNTER = T0_P2-10;
        gptrLLEReg->LLECFG.RegVal &= ~0x1E;
    }
    else
    {
        gptrLLEReg->LLETMR1COUNTER = gFrameSpaceRx-43;
        gptrLLEReg->LLETMR1P2COUNTER = 1;
        gptrLLEReg->LLETMR2COUNTER = gFrameSpaceRx-43;
        gptrLLEReg->LLETMR2P2COUNTER = 1;
        gptrLLEReg->LLECFG.RegVal |= 0x1E;
    }
    int_sta = gptrLLEReg->LLEINTMASK.RegVal;
    gptrLLEReg->LLEINTMASK.RegVal = (int_sta&(~RB_WRITE_TIM5_INT));
    asm("fence.i");
    gptrLLEReg->LLESTAT.RegVal = RB_WRITE_TIM5_INT;
    gptrLLEReg->LLETMR5COUNTER = 2*(us);
    gptrLLEReg->LLEINTMASK.RegVal = int_sta;
}

/*******************************************************************************
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void BLE_SetPHYRxMode( uint8_t mode, uint16_t length, uint16_t time  )
{
    if( gPaControl ){ // wait rx
        SRG_CAST(gPaControl->txDisableGPIO) |= gPaControl->tx_pin;
        SRG_CAST(gPaControl->rxEnableGPIO)  |= gPaControl->rx_pin;
    }
    if( mode == PHY_MODE_LE_2M ){
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_2M;
        gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
        gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 127;

        gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 160;
        gBleIPPara.waitRecvTime = 60+(16+(length*8)+24);
    }
    else{
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_1M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_1M;

        gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
        gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 120;
        gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 156;
        gBleIPPara.waitRecvTime = 60+((16+(length*8)+24)*2);
    }
    gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 0;
    gptrRFENDReg->RFEND_PGACR.SWCAP = 1;

//    gptrBBReg->PKT_DET_CFG4.PARM2_DMD = 2;
//    gptrBBReg->LNA_LOCK_CTRL.Reg_lan_gain_lock_en = 1;
//    gptrBBReg->LNA_LOCK_CTRL.Reg_set_ovfsig_sel = 3;
//    gptrBBReg->LNA_LOCK_CTRL.Reg_clr_lan_lock_en = 1;
//    gptrBBReg->LNA_LOCK_CTRL.Reg_lockdis_timth |= (3<<14);
//    gptrBBReg->LNA_LOCK_CTRL2.Reg_lan_gain_lock_th = 100;
//    gptrBBReg->LNA_LOCK_CTRL2.Reg_lan_gain_lock_dly = 16;

    if( gFrameSpaceTx >= 150*2 )
    {
        gptrLLEReg->LLETMR0COUNTER = gFrameSpaceTx-(80*2);
        gptrLLEReg->LLETMR0P2COUNTER = T0_P2;
        gptrLLEReg->LLETMR3COUNTER = gFrameSpaceTx-(80*2);
        gptrLLEReg->LLETMR3P2COUNTER = T0_P2;
        gptrLLEReg->LLECFG.RegVal &= ~0x1E;
    }
    else
    {
        gptrLLEReg->LLETMR0COUNTER = gFrameSpaceTx-43;
        gptrLLEReg->LLETMR0P2COUNTER = 1;
        gptrLLEReg->LLETMR3COUNTER = gFrameSpaceTx-43;
        gptrLLEReg->LLETMR3P2COUNTER = 1;
        gptrLLEReg->LLECFG.RegVal |= 0x1E;
    }
    if( time ){
        gBleIPPara.waitRecvTime = time*2;
    }
    gRxAddrValid = 0;
}

/**
 * @brief
 *
 * input parameters
 *
 * @param          -
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void BLE_SetPHYIdle( void )
{
    gptrLLEReg->LLEMODECFG.LLEEDMA_EN = 0;
    if( PHY_STATES ){
        gptrLLEReg->LLECMD.CMD_SHUT = 1;
    }
    if( gPaControl ){ // idle
        SRG_CAST(gPaControl->txDisableGPIO) |= gPaControl->tx_pin;
        SRG_CAST(gPaControl->rxDisableGPIO) |= gPaControl->rx_pin;
    }
}

/**
 * @brief
 *
 * input parameters
 *
 * @param          -
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void BLE_SetPHYShut( void )
{
    gptrLLEReg->LLEMODECFG.LLEEDMA_EN = 0;
    gptrLLEReg->LLEMODECFG.XCVR_MODE = XCVR_OFF;
    gptrLLEReg->LLECMD.CMD_SHUT = 1;
    if(gPaControl){ // idle
        SRG_CAST(gPaControl->txDisableGPIO) |= gPaControl->tx_pin;
        SRG_CAST(gPaControl->rxDisableGPIO) |= gPaControl->rx_pin;
    }
    LLE_DevSetMode( 0x00 );
    gBleIPPara.linkLayerStates = IP_PHY_IDLE;
}

/*******************************************************************************
 * @fn          BLE_CheckHoppingMap
 *
 * @brief
 *
 * input parameters
 *
 * @param       None.
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
int8_t  BLE_CheckHoppingMap( int8_t rssi, uint8_t map[] )
{
    uint8_t i;
    uint8_t st0_reg;
    uint32_t int_sta;

    GET_SYS_INTERRUPT(int_sta);
    DISABLE_SYS_INTERRUPT();
    LLE_DevSetMode(0);

    st0_reg = gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0;
    gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 0x3F;
//    gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M; //2M

    gptrBBReg->STA_RSSI_TH.CHECK_TH = rssi;
    LLE_DevSetCommand( CMD_RX );
    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_RX );
    // channel_scan_mode_delay=32us（1M） or 16us(2M)
    for( i=0;i<8;i++)
    {
        for( int j=0;j<5;j++)
        {
            if( map[j]&(1<<(i&7)) )
            {
                gptrBBReg->STA_RSSI_NUM = 0;
                gptrBBReg->STA_RSSI_OTH_NUM = 0;
                gptrBBReg->CONFIG.CHAN_NUM = ((j*8)+i);
                gptrBBReg->AGC_CFG.CHAN_SCAN_MODE = 1;
                do{
                    if( gptrBBReg->STA_RSSI_OTH_NUM )
                    {
                        map[j] &= ~(1<<i);
                        break;
                    }
                }
                while( gptrBBReg->STA_RSSI_NUM<(RSSI_CHEACK_TOATAL_NUM));
                gptrBBReg->AGC_CFG.CHAN_SCAN_MODE = 0;
            }
        }
    }
    LLE_DevSetMode( 0 );
    gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = st0_reg;
    ENABLE_SYS_INTERRUPT(int_sta);
    return 0;
}

/*******************************************************************************
 * @fn          rx_direct_test
 *
 * @brief       direct rx test mode
 *
 * input parameters
 *
 * @param          -
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void rx_direct_test( uint8_t rx_channel, uint8_t phy_type )
{
    LLE_DevSetMode(RB_LLE_POWER_ON|XCVR_RX);
    BB_DevWhiteningOff( rx_channel );
    BB_DevSetAccAddr( DTM_ACCESS_ADDRESS );
    // crc initialization value
    BB_DevSetCrcInit( DTM_CRC_INIT );
    gBleIPPara.rxHalfFinished = 0;
    LLE_DevSetBasicMode();
    gBleIPPara.linkLayerStates = IP_STATE_RF_TEST_RX;
    BLE_SetPHYRxMode( phy_type, 255, 0 );
    LLE_DevSetCommand( CMD_RX );
}

/*******************************************************************************
 * @fn          tx_direct_test
 *
 * @brief       direct tx test mode
 *
 * input parameters
 *
 * @param          -
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
__HIGH_CODE
void tx_direct_test( uint8_t ch, uint8_t len, uint8_t phy_type )
{
    gptrLLEReg->LLECFG.RESET_VAL = 60*2;
    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_TX );
    //set WhiteningOff
    BB_DevWhiteningOff( ch );
    BB_DevSetAccAddr( DTM_ACCESS_ADDRESS );
    // crc initialization value
    BB_DevSetCrcInit( DTM_CRC_INIT );
    DMA_TxInitTxAddr((uint32_t)gBleIPPara.txAddr);
      //cmd_rx
    gBleIPPara.txHalfFinished=0;gBleIPPara.txFinished = 0;
    LLE_DevSetBasicMode();
    gptrBBReg->TX_CTRL.TX_START_MODE = 0;
    gBleIPPara.linkLayerStates = IP_STATE_RF_TEST_TX;
    BLE_SetPHYTxMode( phy_type , len );
    LLE_DevSetCommand( CMD_TX );
}

/*******************************************************************************
 * @fn          BLE_PAControlInit
 *
 * @brief       pa control init
 *
 *
 * input parameters
 *
 * @param       paControl
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      Command Status.
 */
void BLE_PAControlInit( blePaControlConfig_t *paControl )
{
    gPaControl = paControl;
    if(gPaControl){ // idle
        SRG_CAST(gPaControl->txDisableGPIO) |= gPaControl->rx_pin;
        SRG_CAST(gPaControl->rxDisableGPIO) |= gPaControl->tx_pin;
    }
}

/**
 *
 * @brief
 *
 * @param [in]
 *
 * @return  none
 */
__HIGH_CODE
void LLE_DevSetMode( uint16_t mode )
{
    if(mode){
        gptrBBReg->CONFIG.REG_16M_MODE = 0;
        gptrBBReg->CONFIG.REG_16M_MODE = 2;
        gptrRFENDReg->RFEND_PDCR.RegVal |= ((1<<16)|(1<<17)|(1<<20));
    }
    else{
        gptrBBReg->CONFIG.REG_16M_MODE=1;
        gptrRFENDReg->RFEND_PDCR.RegVal &= ~((1<<17)|(1<<20));
    }
    gptrLLEReg->LLEMODECFG.RegVal = 0x30000|mode;
}

/*
 * @fn      IP_WakeUpRegInit
 *
 * @brief   ip core initialize
 *
 * @param   none
 *
 * @return  none
 */
__HIGH_CODE
void IP_WakeUpRegInit(void)
{
    // LLE
    gptrLLEReg->RF_RX_ON.RegVal = 0;
    DMA_RxInitRxAddr((uint32_t)gBleIPPara.rxAddr);
    //LLe interrupt
    gptrLLEReg->LLESTAT.RegVal = 0xFFFFFFFF;
    gptrLLEReg->LLEINTMASK.RegVal = LLE_INIT_MASK;

    // BB
    gptrBBReg->CONFIG.BB_RESET = 1;
    gptrBBReg->TX_CTRL.BB_PWR_SEL = 1;
    BB_DevSetTxPower(ble.TxPower);
    gptrBBReg->TX_CTRL2.RegVal = 12|(2<<8)|(2<<16);
    //BB interrupt
    gptrBBReg->INT_STATUS.RegVal = 0x3FF;
    gptrBBReg->INT_MASK.RegVal = (1<<4)|(1<<6);
    SetVTFIRQ( (uint32_t)BB_IRQLibFunction,BLEB_IRQn,3,ENABLE);
    SetVTFIRQ( (uint32_t)LLE_IRQLibFunction,BLEL_IRQn,2,DISABLE);
}

/*******************************************************************************
 *
 * @brief
 *
 * input parameters
 *
 * @param          -
 *
 * output parameters
 *
 * @param
 *
 * @return      None.
 */
void IP_CoreInit( pfnProcessIrq lleHandler )
{

    gptrAESReg = DEVICE_CAST(PDEVICE_AES)(DEVICE_BASE_AES);
    gptrLLEReg = DEVICE_CAST(PDEVICE_LLE)(DEVICE_BASE_LLE);
    gptrRFENDReg = DEVICE_CAST(PDEVICE_RFEND)(DEVICE_BASE_RFEND);
    gptrBBReg = DEVICE_CAST(PDEVICE_BB)(DEVICE_BASE_BB);
    gBleIPPara.rxAddr = (uint32_t*)rfipRxBuf;
    gBleIPPara.txAddr = (uint32_t*)rfipTxBuf;
    lleProcess = lleHandler;
    IP_WakeUpRegInit( );
    RFEND_DevInit();
    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_PLLON );
    gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
    RFEND_TXCtune( );
    RFEND_TXFtune( );
    RFEND_RXFilter( );
    RFEND_RXAdc( );
    LLE_DevSetMode( 0 );
    PFIC_EnableIRQ(BLEB_IRQn);
    PFIC_EnableIRQ(BLEL_IRQn);
}
