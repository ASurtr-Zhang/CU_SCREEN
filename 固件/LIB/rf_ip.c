/********************************** (C) COPYRIGHT *******************************
* File Name          : rf_ip.c
* Author             : wch
* Version            : V1.0
* Date               : 2024/04/09
* Description        : 
*******************************************************************************/



/******************************************************************************/

/***************************************************
 * Includes
 */
#include "rf_ip.h"
#include "tmos.h"
#include "CH587SFR.h"
#include "core_riscv.h"

rfipRx_t *pRxParam;
rf_ip_para_t gRFIPPara;
rfRoleConfig_t gRfConfig;

uint8_t gPHYMode;

__attribute__((interrupt("WCH-Interrupt-fast")))
__HIGH_CODE
void LLE_IRQLibFunction( void )
{
    uint32_t intsta = gptrLLEReg->LLESTAT.RegVal&gptrLLEReg->LLEINTMASK.RegVal;
    if( intsta ){
        gptrLLEReg->LLESTAT.RegVal = intsta;
        if( lleProcess ) lleProcess( intsta );
    }
}

/*
 * @brief
 *
 * input parameters
 *
 * @param
 *
 * output parameters
 *
 * @param       None.
 *
 * @return      None.
 */
__HIGH_CODE
void  RFIP_SetTxPower( uint8_t val )
{
    gRFIPPara.TxPower = val;
    BB_DevSetTxPower( val );
}

__HIGH_CODE
void RFIP_SetPHYIdle( void )
{
    gptrLLEReg->LLEMODECFG.LLEEDMA_EN = 0;
    if( PHY_STATES ){
        gptrLLEReg->LLECMD.CMD_SHUT = 1;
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
bStatus_t RFIP_SetTx( rfipTx_t *pParm )
{
    uint8_t mode;
    uint8_t length;

    if( !pParm ) return 1;
    if( PHY_STATES ){
        gptrLLEReg->LLECMD.CMD_SHUT = 1;
    }
    gptrLLEReg->LLECFG.RESET_VAL = pParm->waitTime;
    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_TX );
    mode = (pParm->properties&PHY_MODE_MASK);
    if( mode == PHY_MODE_PHY_2M )
    { // 2M
        length = (((*((uint32_t *)pParm->txDMA))&0xFF00)>>8);
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_2M;
        gptrBBReg->CFO_EST_CFG.PRE_LEN = 2;
        gPHYMode = 8;
    }
    else if( mode == PHY_MODE_2G4 )
    {
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2G4;
        gptrBBReg->CFO_EST_CFG.PktFrmt = (1<<13)|pParm->properties>>16;
        if( !gptrBBReg->CFO_EST_CFG.DPL_EN ){
            length = pParm->txLen;
            gptrBBReg->TX_LEN_SET.LEN_SET_EN = 1;
            gptrBBReg->TX_LEN_SET.LEN_SET = length;
        }
        else{
            length = (*((uint32_t *)pParm->txDMA))&0xFF;
        }
        if( gptrBBReg->CFO_EST_CFG.PHY_MODE == PHY_2G4_1M ){
            gPHYMode = 16;
        }else if(gptrBBReg->CFO_EST_CFG.PHY_MODE == PHY_2G4_4M){
            gPHYMode = 4;
        }
        else{
            gPHYMode = 8;
        }
    }
    else // 1M
    {
        length = (((*((uint32_t *)pParm->txDMA))&0xFF00)>>8);
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_1M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_1M;
        gptrBBReg->CFO_EST_CFG.PRE_LEN = 1;
        gPHYMode = 16;
    }
    if(  gPHYMode == 4 ){
        gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 1;
    }
    else{
        gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 0;
    }
    if( (gRFIPPara.frequency != pParm->frequency) || (gRFIPPara.linkLayerStates != IP_STATE_RF_2G4_TX) )
    {
        uint32_t ch = pParm->frequency;
        if(  ch > 2300000 )
        {
            if( ch < 2404000 ) gptrBBReg->CONFIG.CHAN_NUM = 37;
            else if( ch < 2426000 ) gptrBBReg->CONFIG.CHAN_NUM = ((ch-2402000)/2000)-1;
            else if( ch == 2426000 ) gptrBBReg->CONFIG.CHAN_NUM = 38;
            else if( ch < 2480000 ) gptrBBReg->CONFIG.CHAN_NUM = ((ch-2402000)/2000)-2;
            else gptrBBReg->CONFIG.CHAN_NUM = 39;
            gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 1;
            gptrRFENDReg->RFEND_RFPLLCR8.EXT_N = (ch/64000);
            gptrRFENDReg->RFEND_RFPLLCR8.EXT_K = (((ch%64000)<<10)/250);
        }
        else
        {
            gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 0;
            gptrBBReg->CONFIG.CHAN_NUM = ch;
        }
        gRFIPPara.frequency = pParm->frequency;
        gRFIPPara.linkLayerStates = IP_STATE_RF_2G4_TX;
    }
    gRFIPPara.cmdMode = CMD_TX_TX;
    // set WhiteningOff
    if( pParm->properties&BB_WHITENING_OFF )
    {
        BB_SetWhiteningOff( 1 );
    }
    else
    {
        if( pParm->properties&BB_WHITENING_CH )
        {
            BB_SetWhiteningCh( pParm->whiteChannel );
        }
    }
    // set preamble
    BB_DevSetTxPreamble( pParm->preVal );
    // set access address
    BB_DevSetTxAccAddr( pParm->accessAddress,pParm->accessAddressEx );
    // set crc initialization value
    BB_DevSetTxCrcInit( pParm->crcInit );
    // set crc polynomial
    BB_DevSetTxCrcPoly( pParm->crcPoly );
    // set tx dma
    DMA_TxInitTxAddr( pParm->txDMA );
    gptrLLEReg->LLETMR5COUNTER = gptrLLEReg->LLECFG.RESET_VAL + 80*2 + (length+3)*gPHYMode; // n*0.5us
    gptrBBReg->TX_CTRL.TX_START_MODE = 0;
    LLE_DevSetCommand( CMD_TX );
    return 0;
}

__HIGH_CODE
bStatus_t RFIP_SetRxSwitchExTx( rfipTx_t *pParm )
{
    uint8_t length = (*((uint32_t *)pParm->txDMA))&0xFF;

    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_TX );
    gptrLLEReg->LLECFG.RESET_VAL = pParm->waitTime;
    // set tx dma
    DMA_TxInitTxAddr( pParm->txDMA );
    gptrLLEReg->LLETMR5COUNTER = gptrLLEReg->LLECFG.RESET_VAL + 80*2 + (length)*gPHYMode; // n*0.5us
    gptrBBReg->TX_CTRL.TX_START_MODE = 0;
    LLE_DevSetCommand( CMD_TX );
    return 0;
}

/**
 * @brief   set tx parameter(2.4G 4M)
 *
 * @param   pParm - rfip tx parameter
 *
 * @return  0-success.
 */
bStatus_t RFIP_SetParmExTx( rfipTx_t *pParm )
{
    // set preamble
    BB_DevSetTxPreamble( pParm->preVal );
    // set access address
    BB_DevSetTxAccAddr( pParm->accessAddress,pParm->accessAddressEx );
    // set crc initialization value
    BB_DevSetTxCrcInit( pParm->crcInit );
    // set crc polynomial
    BB_DevSetTxCrcPoly( pParm->crcPoly );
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
bStatus_t RFIP_SetRx( rfipRx_t *pParm )
{
    uint8_t mode;

    if( !pParm ) return 1;
    pRxParam = pParm;
    if( PHY_STATES )
    {
        gptrLLEReg->LLECMD.CMD_SHUT = 1;
    }
    LLE_DevSetMode( (RB_LLE_POWER_ON|XCVR_RX) );
    gptrLLEReg->LLECFG.RESET_VAL = 2;
    mode = (pParm->properties&PHY_MODE_MASK);
    if( mode == PHY_MODE_PHY_2M )
    {
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_2M;
        gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
        gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 127;
        gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 160;
        gptrBBReg->PKT_DET_CFG4.RegVal = 63; 
        gptrBBReg->PKT_DET_CFG4.PARM2_DMD = 2;
        gPHYMode = 8;
    }
    else if( mode == PHY_MODE_2G4 )
    {
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_2G4;
        gptrBBReg->CFO_EST_CFG.PktFrmt = (1<<13)|pParm->properties>>16;
        if( !gptrBBReg->CFO_EST_CFG.DPL_EN )
        {
            gptrBBReg->TX_LEN_SET.LEN_SET_EN = 1;
            gptrBBReg->TX_LEN_SET.LEN_SET = pParm->rxMaxLen;
        }
        if( gptrBBReg->CFO_EST_CFG.PHY_MODE == PHY_2G4_1M ){
            gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
            gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 120;
            gptrBBReg->PKT_DET_CFG4.RegVal = (35<<0)|(53<<8)|(3<<16);
            if( !gptrBBReg->CFO_EST_CFG.AA_LEN )
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 124;
            }
            else
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 156;
            }
            gPHYMode = 16;
        }
        else if(gptrBBReg->CFO_EST_CFG.PHY_MODE == PHY_2G4_4M){
            gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 9;
            gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 120; 
            gptrBBReg->PKT_DET_CFG4.RegVal = 63;
            gptrBBReg->PKT_DET_CFG4.PARM2_DMD = 2;
            gptrBBReg->PKT_DET_CFG4.ADC_SATUR_TH2 = 90;
            if( !gptrBBReg->CFO_EST_CFG.AA_LEN ) 
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 136;
            }
            else
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 168;
            }
            gPHYMode = 4;
        }
        else{
            gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
            gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 127;
            gptrBBReg->PKT_DET_CFG4.RegVal = (35<<0)|(53<<8)|(3<<16);
            if( !gptrBBReg->CFO_EST_CFG.AA_LEN )
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 128;
            }
            else
            {
                gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 160;
            }
            gPHYMode = 8;
         }
    }
    else
    {
        gptrBBReg->CONFIG.TX_MODE = TX_MODE_1M;
        gptrBBReg->CFO_EST_CFG.PHY_MODE = PHY_2G4_1M;
        gptrBBReg->PKT_DET_CFG3.PKT_DET_TH_ST0 = 11;
        gptrBBReg->PKT_DET_CFG3.ADC_SATUR_TH0 = 120;
        gptrBBReg->PKT_DET_CFG3.PARM0_TIMACQ = 156;
        gptrBBReg->PKT_DET_CFG4.RegVal = 63; 
        gptrBBReg->PKT_DET_CFG4.PARM2_DMD = 2;
        gPHYMode = 16;
    }
    if(  gPHYMode == 4 ){
        gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 1;
        gptrRFENDReg->RFEND_PGACR.SWCAP = 4;
        gptrBBReg->CONFIG.LPF_MODE = 0;  
        gptrBBReg->AGC_CFG.AGC_MODE0 = 0; 
        gptrBBReg->PKT_DET_CFG2.PARM1_TIMACQ = 129; 

        gptrBBReg->LNA_LOCK_CTRL.Reg_lan_gain_lock_en = 0;
    }
    else{
        gptrRFENDReg->RFEND_RFPLLCR1.BW_4M = 0;
        gptrRFENDReg->RFEND_PGACR.SWCAP = 1;
        gptrBBReg->CONFIG.LPF_MODE = 1; 
        gptrBBReg->AGC_CFG.AGC_MODE0 = 1; 
        gptrBBReg->PKT_DET_CFG2.PARM1_TIMACQ = 125;

        gptrBBReg->LNA_LOCK_CTRL.Reg_lan_gain_lock_en = 1;
        gptrBBReg->LNA_LOCK_CTRL.Reg_set_ovfsig_sel = 3;
        gptrBBReg->LNA_LOCK_CTRL.Reg_clr_lan_lock_en = 1;
        gptrBBReg->LNA_LOCK_CTRL.Reg_lockdis_timth |= (3<<14);
        gptrBBReg->LNA_LOCK_CTRL2.Reg_lan_gain_lock_th = 100;
        gptrBBReg->LNA_LOCK_CTRL2.Reg_lan_gain_lock_dly = 16;
    }
    //set channel
    if( (gRFIPPara.frequency != pParm->frequency) || (gRFIPPara.linkLayerStates != IP_STATE_RF_2G4_RX) )
    {
        uint32_t ch = pParm->frequency;
        if(  ch > 2300000 )
        {
            if( ch < 2404000 ) gptrBBReg->CONFIG.CHAN_NUM = 37;
            else if( ch < 2426000 ) gptrBBReg->CONFIG.CHAN_NUM = ((ch-2402000)/2000)-1;
            else if( ch == 2426000 ) gptrBBReg->CONFIG.CHAN_NUM = 38;
            else if( ch < 2480000 ) gptrBBReg->CONFIG.CHAN_NUM = ((ch-2402000)/2000)-2;
            else gptrBBReg->CONFIG.CHAN_NUM = 39;
            if( gPHYMode == 8 ){
                ch -= 2000;
            }
            else if( gPHYMode == 4 ){
                ch -= 4000;
            }
            else{
                ch -= 1000;
            }
            gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 1;
            gptrRFENDReg->RFEND_RFPLLCR8.EXT_N = (ch/64000);
            gptrRFENDReg->RFEND_RFPLLCR8.EXT_K = (((ch%64000)<<10)/250);
        }
        else
        {
            gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 0;
            gptrBBReg->CONFIG.CHAN_NUM = ch;
        }
        gRFIPPara.frequency = pParm->frequency;
        gRFIPPara.linkLayerStates = IP_STATE_RF_2G4_RX;
    }
    gRFIPPara.cmdMode = CMD_RX_RX;
    // set WhiteningOff
    if( pParm->properties&BB_WHITENING_OFF ){
        BB_SetWhiteningOff( 1 );
    }
    else{
        if( pParm->properties&BB_WHITENING_CH ){
            BB_SetWhiteningCh( pParm->whiteChannel );
        }
    }
    // set AA
    BB_DevSetRxAccAddr( pParm->accessAddress,pParm->accessAddressEx );
    // set crc init
    BB_DevSetRxCrcInit( pParm->crcInit );
    // set crc poly
    BB_DevSetRxCrcPoly( pParm->crcPoly );
    // set DMA
    DMA_RxInitRxAddr( pParm->rxDMA );
    gBleIPPara.waitRecvTime = 50*2+(pParm->rxMaxLen+3)*gPHYMode;
    LLE_DevSetCommand( CMD_RX );
    // set timeout
    if( pParm->timeOut )  rfip_set_wait_ack_timeout( pParm->timeOut );
    return 0;
}

__HIGH_CODE
void rfBasicProcess( uint32_t sta )
{
    if( sta&RB_TX_DONE )
    {
        TIM_RFIP_CLEAR
        sta &= ~RB_RFIP_TIMEOUT;
        if( gRfConfig.processMask&RF_STATE_TX_FINISH ){
            gRfConfig.rfProcessCB( RF_STATE_TX_FINISH,0 );
        }
    }
    if( sta&RB_RX_DONE )
    {
        TIM_RFIP_CLEAR
        sta &= ~RB_RFIP_TIMEOUT;
        if( gptrBBReg->INT_STATUS.RX_CRC_ERR == 0 )
        {
            if( gRfConfig.processMask&RF_STATE_RX ){
                gRfConfig.rfProcessCB( RF_STATE_RX,0 );
            }
        }
        else{
            if( gRfConfig.processMask&RF_STATE_RX_CRCERR ){
                gRfConfig.rfProcessCB( RF_STATE_RX_CRCERR,0 );
            }
        }
    }
    if( sta&RB_RFIP_TIMEOUT )
    {
        if( gRFIPPara.cmdMode == CMD_TX_TX )
        {
        }
        else if( gRFIPPara.cmdMode == CMD_RX_RX )
        {
            RFIP_SetPHYIdle();
        }
        if( gRfConfig.processMask&RF_STATE_TIMEOUT ){
            gRfConfig.rfProcessCB( RF_STATE_TIMEOUT, 0 );
        }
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
bStatus_t RFRole_BasicInit( rfRoleConfig_t *pConf )
{
    if( !pConf->rfProcessCB ) return 1;
    tmos_memcpy( &gRfConfig, pConf, sizeof(rfRoleConfig_t) );
    gRFIPPara.TxPower = gRfConfig.TxPower;
    gBleIPPara.rfipMode = RFIP_MODE_RF_BASIC;
    RFIP_RegInit( rfBasicProcess );
    return 0;
}

/**
 * @brief   rf mode single channel mode.
 *
 * @param   ch - rf channel,f=2402+ch*2 MHz, ch=0,...,39
 *
 * @return  0 - success, 1- phy busy
 */
__HIGH_CODE
bStatus_t RFIP_SingleChannel( uint8_t ch )
{
    if( PHY_STATES ){
        return FAILURE;
    }
    if( ch == 0 ) ch = 37; // 2402
    else if( ch <= 11 ) ch -= 1;
    else if( ch == 12 ) ch = 38; // 2426
    else if( ch <= 38 ) ch -= 2;
    else if( ch  == 39 ) ch = 39; // 2480
    else return 2;
    gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 0;
    gptrRFENDReg->RFEND_DMCR.CHANNEL_NUMBER_SPI = ch;
    gptrRFENDReg->RFEND_DMCR.PA_GAIN_SPI = gptrBBReg->TX_CTRL.BB_TX_PWR;
    gptrRFENDReg->RFEND_MODTCR.TEST_EN_FILTER = 1;
    gptrRFENDReg->RFEND_DMCR.XCVR_MODE_SPI = 2;
    gptrRFENDReg->RFEND_PDCR.RegVal = 0x000204F8;
    gBleIPPara.linkLayerStates = IP_STATE_SINGLE_CHANNEL;
    return 0;
}

/**
 * @brief   used to stop single channel mode.
 *
 * @param   None.
 *
 * @return  None.
 */
__HIGH_CODE
void RFIP_TestEnd( void )
{
    if( gptrRFENDReg->RFEND_DMCR.XCVR_MODE_SPI&2 ){
        gptrRFENDReg->RFEND_DMCR.RegVal = 0x140108ff;
        gptrRFENDReg->RFEND_MODTCR.TEST_EN_FILTER = 0;
        gptrRFENDReg->RFEND_PDCR.RegVal = 0x000019f8;
        gBleIPPara.linkLayerStates = IP_PHY_IDLE;
    }
}

/*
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
void RFIP_Calibration( void )
{
    uint32_t int_sta;

    GET_SYS_INTERRUPT(int_sta);
    DISABLE_SYS_INTERRUPT();
    gptrLLEReg->LLEMODECFG.XCVR_MODE = XCVR_OFF;
    gptrLLEReg->LLECMD.CMD_SHUT = 1;
    gptrBBReg->CONFIG.TX_MODE = TX_MODE_2M;
    LLE_DevSetMode( RB_LLE_POWER_ON|XCVR_PLLON );
    RFEND_TXCtune( );
    RFEND_TXFtune( );
    RFEND_RXFilter( );
    RFEND_RXAdc( );
    gptrLLEReg->LLESTAT.RegVal = RB_WRITE_TIM5_INT;
    LLE_DevSetMode( 0 );
    ENABLE_SYS_INTERRUPT(int_sta);
}

/*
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
void RFIP_WakeUpRegInit( void )
{
    DMA_RxInitRxAddr( (uint32_t)rfipRxBuf );
    gptrLLEReg->LLECFG.AUTO_REPEAT = 0;
    gptrLLEReg->LLECFG.RegVal |= 0x1E;
    gptrLLEReg->RF_RX_ON.RegVal = 0;
    // LLe interrupt
    gptrLLEReg->LLESTAT.RegVal = 0xFFFFFFFF;
    gptrLLEReg->LLEINTMASK.RegVal = (RB_RX_DONE|RB_TX_DONE|RB_WRITE_TIM4_INT|RB_WRITE_TIM5_INT|RB_WRITE_TIM9_INT);
    // BB
    gptrBBReg->CONFIG.BB_RESET = 1;
    gptrBBReg->INT_STATUS.RegVal = 0x3FF;
    gptrBBReg->INT_MASK.RegVal = (1<<4)|(1<<6);
    gptrBBReg->TX_CTRL.BB_PWR_SEL = 1;
    gptrBBReg->TX_CTRL2.RegVal = 8|(2<<8)|(2<<16);
    gptrBBReg->GAIN_CTRL.PGA_GAINERR_COMPEN = 3;
    RFIP_SetTxPower( gRFIPPara.TxPower );
    SetVTFIRQ( (uint32_t)BB_IRQLibFunction,BLEB_IRQn,3,ENABLE);
    SetVTFIRQ( (uint32_t)LLE_IRQLibFunction,BLEL_IRQn,2,ENABLE);
}

/*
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
bStatus_t RFIP_RegInit( pfnProcessIrq pfn )
{
    lleProcess = pfn;
    gRFIPPara.linkLayerStates = IP_PHY_INIT;
    gptrAESReg = DEVICE_CAST(PDEVICE_AES)(DEVICE_BASE_AES);
    gptrLLEReg = DEVICE_CAST(PDEVICE_LLE)(DEVICE_BASE_LLE);
    gptrRFENDReg = DEVICE_CAST(PDEVICE_RFEND)(DEVICE_BASE_RFEND);
    gptrBBReg = DEVICE_CAST(PDEVICE_BB)(DEVICE_BASE_BB);
    RFEND_DevInit( );
    RFIP_WakeUpRegInit( );
    RFIP_Calibration( );
    gRFIPPara.linkLayerStates = IP_PHY_IDLE;

    PFIC_EnableIRQ(BLEB_IRQn);
    PFIC_EnableIRQ(BLEL_IRQn);
    return 0;
}
