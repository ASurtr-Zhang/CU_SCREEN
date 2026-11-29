/********************************** (C) COPYRIGHT *******************************
* File Name          : ip_core.h
* Author             : wch
* Version            : V1.10
* Date               : 2019/07/30
* Description        : ch587
*******************************************************************************/



/******************************************************************************/
#ifndef __IP_CORE_H__
#define __IP_CORE_H__

#include "aes_reg.h"
#include "lle_reg.h"
#include "bb_reg.h"
#include "rfend_reg.h"
#include "wchrf.h"
#include "CH58xBLE_LIB.h"

/***************************************************
* Definitions
*/
typedef enum ELLECMD{
    CMD_RX = 1,
    CMD_TX = 2,
    CMD_STOP = 4,
    CMD_SHUT = 8
}ELLECMD;

typedef enum ELLETMR{
    TMR_0 = 0,
    TMR_1 = 1,
    TMR_2 = 2,
    TMR_3 = 3,
    TMR_4 = 4
}ELLETMR;

typedef enum ELLEMODE{
    MODE_BASIC = 0,
    MODE_AUTO = 1
}ELLEMODE;

typedef enum ELLEDELAY{
    DELAY_IMMEDIATE = 0,
    DELAY_TIMER = 1
}ELLEDELAY;

typedef enum ELLEENC{
    ENC_DISABLE = 0,
    ENC_ENABLE = 1
}ELLEENC;

typedef enum ELLEXCVRMODE{
    XCVR_OFF   = 0<<8,
    XCVR_RX    = 1<<8,
    XCVR_TX    = 2<<8,
    XCVR_PLLON = 5<<8,
}ELLEXCVRMODE;

typedef enum EAESKICKSTART{
    AES_NO_OPERATE = 0,
    AES_KICK_START = 1
}EAESKICKSTART;

typedef enum EAESENCDEC{
    AES_ENC = 0,
    AES_DEC = 1,
}EAESENCDEC;


// define for interrupt
#define  RB_RX_DONE           (1<<0)
#define  RB_TX_DONE           (1<<1)
#define  RB_RX_HALF_DONE      (1<<2)
#define  RB_TX_HALF_DONE      (1<<3)
#define  RB_WRITE_TIM4_INT    (1<<16)
#define  RB_WRITE_TIM5_INT    (1<<17)
#define  RB_WRITE_TIM6_INT    (1<<18)
#define  RB_WRITE_TIM7_INT    (1<<19)
#define  RB_WRITE_TIM8_INT    (1<<20)
#define  RB_WRITE_TIM9_INT    (1<<21)

// PHY_MODE_TYPE  @PHY AUX TYPE(3b)
#define  PHY_MODE_NUM                            2
#define  PHY_MODE_LE_1M                          0
#define  PHY_MODE_LE_2M                          1

#define LLE_INIT_MASK         (RB_RX_DONE|RB_TX_DONE|RB_RX_HALF_DONE|RB_TX_HALF_DONE|\
    RB_WRITE_TIM4_INT|RB_WRITE_TIM5_INT|RB_WRITE_TIM6_INT|RB_WRITE_TIM7_INT|RB_WRITE_TIM8_INT)

// link status
#define IP_PHY_IDLE                       (0x00)
#define IP_PHY_INIT                       (0x01)
#define IP_STATE_ADVERTISING              (0x02)
#define IP_STATE_RF_2G4_TX                (0x03)
#define IP_STATE_RF_TEST_TX               (0x04)
#define IP_STATE_CONNECTION               (0x05)
#define IP_STATE_SCANNING                 (0x06)
#define IP_STATE_INITIATING               (0x07)
#define IP_STATE_RF_2G4_RX                (0x08)
#define IP_STATE_RF_TEST_RX               (0x09)
#define IP_STATE_SYNC_RX                  (0x0A)
#define IP_STATE_SYNC_TX                  (0x0B)
#define IP_STATE_SINGLE_CHANNEL           (0x0C)
#define IP_STATE_CONNECTION_START         (0x0D)
#define IP_STATE_OTHERS                   (0xF0)

#define DTM_ACCESS_ADDRESS                0x71764129
#define DTM_CRC_INIT                      0x555555

typedef struct tag_ble_ip_para {
    uint8_t volatile rxHalfFinished;   //
    uint8_t volatile rxPkt;            //
    uint8_t volatile txHalfFinished;   //
    uint8_t volatile txFinished;       //

    uint8_t volatile linkLayerStates;
    uint8_t volatile linkLayerSubStates;
    uint8_t volatile ResetState;

    uint8_t rxErr;
#define  RXERR_AES_SET         (1<<7)
#define  RXERR_AES_SK_CHANGE   (1<<6)
#define  RXERR_MIC_ERR         (1<<1)
#define  RXERR_CRC_ERR         (1<<0)
    uint8_t rfipMode;

    uint32_t  waitRecvTime;
    uint32_t  waitTxTime;
    uint32_t  recvTime;
    uint32_t  *txAddr; // DMA ·¢ËÍ»º´æ
    uint32_t  *rxAddr; // DMA ½ÓÊÕ»º´æ
}ble_ip_para_t;
extern ble_ip_para_t gBleIPPara;

extern uint32_t gFrameSpaceTx; // 0.5us*n
extern uint32_t gFrameSpaceRx; // 0.5us*n
extern uint8_t rfipRxBuf[ ];
extern volatile uint8_t gRxAddrValid;
extern volatile uint8_t bleTaskSign;

extern PDEVICE_BB gptrBBReg;
extern PDEVICE_LLE gptrLLEReg;
extern PDEVICE_RFEND gptrRFENDReg;

/***************************************************
 * Global variables
 */

typedef void (*pfnProcessIrq)( uint32_t );

typedef void (*pfnLenValid)( uint8_t len );

#ifndef __HIGH_CODE
#define __HIGH_CODE   __attribute__((section(".highcode")))
#endif
#ifndef __nop
#define __nop()                 __asm__ volatile("nop")
#endif
/***************************************************
 * External variables & functions
 */
extern pfnProcessIrq  lleProcess;

#define RSSI_CHEACK_TOATAL_NUM             10

#define TIM_OF_US_1M(len)             ((8+32 + ((16+(len*8)+24))))
#define TIM_OF_US_2M(len)             ((16+32 + ((16+(len*8)+24)))/2)
#define SRG_CAST(a) ( (*((volatile unsigned long *)(a))) )
#define PHY_STATES  (gptrLLEReg->LLECMD.RegVal&(CMD_RX|CMD_TX))
#define RB_LLE_POWER_ON      (0x58)
#define LLE_PowerOn              (gptrLLEReg->LLEMODECFG.PWRM_ON)
#define LLE_DevSetCommand( cmd ) { gBleIPPara.rxPkt = 0;gptrLLEReg->LLECMD.RegVal = cmd; }
#define LLE_DevSetAutoMode(  )   { gptrLLEReg->LLECFG.AUTO_REPEAT = MODE_AUTO; }
#define LLE_DevSetBasicMode(  )  { gptrLLEReg->LLECFG.AUTO_REPEAT = MODE_BASIC; }
void LLE_DevSetMode( uint16_t mode );

#define DMA_RxInitRxAddr( addr )     { gptrLLEReg->LLE_RX_DMA = addr; }
#define DMA_TxInitTxAddr( addr )     { gptrLLEReg->LLE_TX_DMA = addr; }

// ble mode
#define   BLE_CRC_POLY     0x80032d

__inline __attribute__((__always_inline__))
void BB_DevSetAccAddr( uint32_t addr )
{\
    gptrBBReg->TX_ACCS_ADDR = addr;\
    gptrBBReg->TX_ACCS_ADDR1 = 0;\
    gptrBBReg->RX_ACCS_ADDR = addr;\
    gptrBBReg->RX_ACCS_ADDR1=0;\
    if(addr&1) gptrBBReg->TX_PREAMBLE_ADDR = 0x5555;\
    else  gptrBBReg->TX_PREAMBLE_ADDR = 0xAAAA;\
}

__inline __attribute__((__always_inline__))
void BB_DevSetCrcInit( uint32_t crc )
{\
    gptrBBReg->TX_CRC_INIT.CRC_INIT = crc;\
    gptrBBReg->TX_CRC_POLY.CRC_POLY = BLE_CRC_POLY;\
    gptrBBReg->RX_CRC_INIT.CRC_INIT = crc;\
    gptrBBReg->RX_CRC_POLY.CRC_POLY = BLE_CRC_POLY;\
}
extern void LLE_IRQLibFunction( void );
extern void BB_IRQLibFunction( void );

#define BB_DevSetChannel(ch)   { gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 0;gptrBBReg->CONFIG.CHAN_NUM = ch; }
#define BB_DevWhiteningOff(ch) { gptrRFENDReg->RFEND_RFPLLCR2.EXT_NK_SEL = 0;gptrBBReg->CONFIG.CHAN_NUM = 0x40|ch; }
#define BB_SetWhiteningOff(off) { gptrBBReg->CONFIG.CHAN_NUM = (gptrBBReg->CONFIG.CHAN_NUM&0x3F)|(off<<6); }
#define BB_SetWhiteningCh(ch)   { gptrBBReg->CONFIG.CHAN_NUM = (gptrBBReg->CONFIG.CHAN_NUM&0x40)|(ch); }

void BB_DevSetTxPower( int8_t pwr );

// aes
uint8_t AES_DevAESEnc( uint8_t* key, uint8_t* dat, uint8_t* enc );
uint8_t AES_DevAESDec( uint8_t* key, uint8_t* dat, uint8_t* dec );

// rf
void RFEND_DevInit(void);
void RFEND_RXFilter(void);
void RFEND_RXAdc(void);
void RFEND_TXCtune(void);
void RFEND_TXFtune(void);
void RFEND_SignTest(void);
void RFEND_Reset(void);

void IP_WakeUpRegInit(void);
void IP_CoreInit( pfnProcessIrq lleHandler );
int8_t GetTxPower( uint8_t reg_val );
uint8_t SetTxPower( int8_t power_dbm );
uint8_t ble_ll_chkcrc( uint8_t* pBuf, int8_t *rssi, int16_t *cfo );
int8_t  BLE_CheckHoppingMap( int8_t rssi, uint8_t map[] );
//
void BLE_SetPHYTxMode( uint8_t mode, uint16_t length );
void BLE_SetPHYRxMode( uint8_t mode, uint16_t length, uint16_t time );
void BLE_SetPHYIdle( void );
void BLE_SetPHYShut( void );
void BB_DevSetLenValidCb( pfnLenValid processCB );


#endif //__IP_CORE_H__
