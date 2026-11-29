/********************************** (C) COPYRIGHT ******************************
 * File Name         : wchrf.h
 * Author            : WCH
 * Version           : V1.00
 * Date              : 2025/11/25
 * Description       : head file(CH587/CH586)
 *
 * Copyright (c) 2023 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics. 
*******************************************************************************/



/******************************************************************************/
#ifndef __WCH_RF_H
#define __WCH_RF_H

#include "stdint.h"
#ifdef __cplusplus
extern "C"
{
#endif
#include "CH58xBLE_LIB.h"

#define RF_VER_FILE  "RF_LIB_V1.0"

extern const uint8_t WCHRF_VER_LIB[];  // RF LIB version

typedef uint32_t rfRole_States_t;
// Define function type that rfRole process callback
typedef void (*pfnRfRoleProcess)( rfRole_States_t status, uint8_t id );

#define  RFIP_MODE_BLE                0
#define  RFIP_MODE_RF_BASIC           1
#define  RFIP_MODE_RF_FAST            2

/* RF DMA structure definition */
typedef struct
{
    uint32_t Status;         /* Status */
#define   STA_DMA_ENABLE         0x80000000
#define   STA_LEN_MASK           0x00000FFF

    uint32_t BufferSize;     /* Buffer lengths */
    uint32_t BufferAddr;     /* address pointer */
    uint32_t NextDescAddr;   /* next descriptor address pointer */
} RF_DMADESCTypeDef;

/* rfRole config structure definition */
typedef struct
{
    int8_t TxPower;
    RF_DMADESCTypeDef *pTx;
    RF_DMADESCTypeDef *pRx;
    pfnRfRoleProcess rfProcessCB;
    uint32_t processMask;
#define    RF_STATE_RX             (1<<0)
#define    RF_STATE_RBU            (1<<1)
#define    RF_STATE_TIMEOUT        (1<<2)
#define    RF_STATE_RX_CRCERR      (1<<3)
#define    RF_STATE_TX_FINISH      (1<<4)
#define    RF_STATE_RX_RETRY       (1<<6)
#define    RF_STATE_MAP_UPDATE     (1<<7) //!< map update enable
} rfRoleConfig_t;

/*********************************************************************
 * GLOBAL MACROS
 */
#define  RF_MAX_DATA_LEN              251

// defined for properties
// whitening off enable
#define  BB_WHITENING_OFF             (1<<0)
#define  BB_WHITENING_CH              (1<<2)


/* package type */
#define  PKT_HEAD_LEN           4
#define  PKT_ACK_LEN           (PKT_HEAD_LEN-2)
#define  PKT_RESV_LEN           PKT_ACK_LEN

/* device id type */
#define  RF_ROLE_ID_INVALD       (0x07)
#define  RF_ROLE_ID_MASK         (0x07)
#define  RF_ROLE_BOUND_MAX       (0x07)
#define  RF_ROLE_BOUND_ID        RF_ROLE_ID_INVALD
#define  RF_ROLE_DISCARDED_EN    (1<<3)

#define  RF_BOUND_MUTI_MAX        2
#define  RF_BOUND_4K_MAX          7

/* bound status */
#define BOUND_STA_SUCCESS        0x00   //!< Success
#define BOUND_STA_FAILURE        0x01   //!< Failure
#define BOUND_STA_INVALIDPARM    0x02   //!< Invalid request field
#define BOUND_STA_TIMEOUT        0x17   //!< timeout

/* bound request */
#define  BOUND_REQ_TYPE          0x01  //!< 4k mode
#define  BOUND_FAST_REQ_TYPE     0x02  //!< 8k mode
#define  BOUND_MUTI_REQ_TYPE     0x04  //!< muti fast mode
#define  BOUND_LP_REQ_TYPE       0x10  //!< lower power mode

// PHY_MODE_TYPE  @PHY AUX TYPE(2b)
#define PHY_MODE_MASK                 (0x30)
#define  PHY_MODE_PHY_1M              (0<<4)
#define  PHY_MODE_PHY_2M              (1<<4)
#define  PHY_MODE_2G4                 (3<<4)

/* package type */
typedef struct
{
    uint8_t type;                 //!< bit0-2:device id
                                  //!< bit3-7:reserved
    uint8_t length;               //!< data length
    uint8_t seq;                  //!< reserved
    uint8_t resv;                 //!< reserved
} rfPackage_t;

/* rfRole parameter */
typedef struct
{
    uint32_t accessAddress;       //!< access address,32bit PHY address
    uint32_t crcInit;             //!< crc initial value
    uint32_t frequency;           //!< rf frequency (2400000kHz-2483500kHz)
    uint32_t properties;          //!< bit0: 0-whitening on 1-whitening off
                                  //!< bit[5:4] 2b'00-1M  01-2M
    uint16_t rxMaxLen;            //!< The maximum length of data received
    uint8_t mapCheckCount;        //!< Set the threshold of continuous packet loss to determine the quality of the channel.(default 2)
} rfRoleParam_t;

typedef union {
    struct {
        uint32_t whitOff               : 1;   //0       whitening off enable
        uint32_t resv0                 : 1;   //1
        uint32_t whitChannel           : 1;   //2       set the channel index of Data whitening enable
        uint32_t resv1                 : 1;   //3
        uint32_t modePHY               : 2;   //4-5     00-1M  01-2M  11-2.4G
        uint32_t resv2                 :10;   //6-15
        // 2.4G CONFIG
        uint32_t lengthCrc             : 2;   //16-17   00:0 bytes, 01:1 bytes, 10:2 bytes
        uint32_t ctlFiled              : 2;   //18-19   00:no control field,  01:9 bits field, 10:10 bits field,11:11 bits field
        uint32_t lengthAA              : 2;   //20-21   Access length, 00:resv, 01:4 bytes, 10:5 bytes
        uint32_t lengthPreamble        : 2;   //22-23   Preamble length, 01:1 byte, 10:2 byte, 11:3 bytes
        uint32_t dplEnable             : 1;   //24      0:nondpl, 1: dpl
        uint32_t mode2G4               : 2;   //25-26   00: 2M, 01: 1M, 02: 4M
#define  PHY_2G4_1M   1
#define  PHY_2G4_2M   0
#define  PHY_2G4_4M   2
        uint32_t bitOrderData          : 1;   //27  0: MSB first, 1: LSB first
        uint32_t resv3                 : 1;
        uint32_t aaCrc                 : 1;
        uint32_t crcXOREnable          : 1;   //30  the CRC result inverted enable
        uint32_t resv5                 : 1;
    };
    uint32_t cfgVal;
} TPROPERTIES_CFG;

/* rfip tx parameter */
typedef struct
{
    uint32_t accessAddress;       //!< access address,32bit PHY address
    uint8_t accessAddressEx;      //!< access address,The high 8 bits in the 40-bit address mode.
    uint32_t crcInit;             //!< crc initialization value
    uint32_t frequency;           //!< rf frequency (2400000kHz-2483500kHz)
    uint32_t properties;          //!< bit0: 0-whitening on 1-whitening off
                                  //!< bit2: 1-set the channel index of Data whitening
                                  //!< BIT[5:4]    MODE_PHY        2b'00-1M  01-2M 10-2M 11-2.4G
                                  //!< BIT[10:8]   MODE_INDEX      2b'00:0.5  01:0.375  10:0.3125  11:0.25
                                  //!< BIT[17:16]  CRC_LEN         2b'00:0 bytes, 01:1 bytes, 10:2 bytes
                                  //!< BIT[19:18]  CTL_FILED       2b'00:no control field,  01:9 bits field, 10:10 bits field, 11:11 bits field
                                  //!< BIT[21:20]  AA_LEN          2b'00:resv, 01:4 bytes, 10:5 bytes
                                  //!< BIT[23:22]  PRE_LEN         2b'01:1 byte, 10:2 byte, 11:3 byte, 00:4 bytes
                                  //!< BIT24       DPL_EN          1b'0:nondpl, 1: dpl
                                  //!< BIT[26:25]  MODE_2G4        2b'00:2M, 01: 1M, 10: 4M
                                  //!< BIT27       DATA_BIT_ORDER  1b'0: MSB first, 1: LSB first
                                  //!< BIT29       AA_CRC_EN       1b'1:access address included in the CRC
                                  //!< BIT30       CRC_XOR_EN      1b'1:the CRC result inverted
    uint32_t txDMA;               //!< Tx DMA begin address
    uint8_t whiteChannel;         //!< whitening channel
    uint8_t txLen;                //!< 2.4G nondpl mode: The length of Tx data  other mode: resv
    uint16_t waitTime;             //!< wait tx PLL lock time
    uint32_t crcPoly;             //!< crc polynomial value
    uint32_t preVal;              //!< preamble value
} rfipTx_t;

/* rfip rx  parameter */
typedef struct
{
    uint32_t accessAddress;       //!< access address,32bit PHY address
    uint8_t accessAddressEx;      //!< access address,The high 8 bits in the 40-bit address mode.
    uint32_t crcInit;             //!< crc initial value
    uint32_t frequency;           //!< rf frequency (2400000kHz-2483500kHz)
    uint32_t properties;          //!< bit0: 0-whitening on 1-whitening off
                                  //!< bit2: 1-set the channel index of Data whitening
                                  //!< BIT[5:4]    PHY_MODE        2b'00-1M  01-2M  11-2.4G
                                  //!< BIT[17:16]  CRC length      2b'00:0 bytes, 01:1 bytes, 10:2 bytes
                                  //!< BIT[19:18]  Control filed   2b'00:no control field,  01:9 bits field, 10:10 bits field, 11:11 bits field
                                  //!< BIT[21:20]  Access_code     2b'00:resv, 01:4 bytes, 10:5 bytes
                                  //!< BIT[23:22]  Preamble length 2b'01:1 byte, 11:3 bytes
                                  //!< BIT24       DPL enable      1b'0:nondpl, 1: dpl
                                  //!< BIT[26:25]  2G4_MODE        2b'00:2M, 01: 1M
                                  //!< BIT27       DATA_BIT_ORDER  0: MSB first      1: LSB first
                                  //!< BIT28       HEAD_BIT_ORDER  0: MSB first      1: LSB first
                                  //!< BIT29       AA_CRC_EN       1b'1:access address included in the CRC
                                  //!< BIT30       CRC_XOR_EN      1b'1:the CRC result inverted
    uint32_t rxDMA;               //!< Rx DMA address
    uint8_t whiteChannel;         //!< white channel(properties bit2 = 1)
    uint8_t rxMaxLen;             //!< 2.4G nondpl mode: The length of Rx data  other mode: The maximum length of Rx data
    uint32_t timeOut;             //!< Rx wait timeout,0:No timeout others: N*0.5us
    uint32_t crcPoly;             //!< crc poly value
} rfipRx_t;

typedef struct
{
    bStatus_t status; //!< Status for the connection
    /* SUCCESS
     * BOUND_STA_FAILURE: If the device binding fails on the device side, the application layer needs to restart the binding
     * BOUND_STA_INVALIDPARM: When the host receives a mismatched connection request, devType indicates the bound request type of the peer side
     * BOUND_STA_TIMEOUT: When the connection times out, it automatically switches to the bind state */
    uint8_t role;     //!< the role of the binding
    uint8_t devId;    //!< The ID number of the binding
    uint8_t devType;  //!< The device type of the binding
    uint8_t periTime; //!< reserved
    uint8_t hop;      //!< Frequency hopping mode
    uint8_t PeerInfo[6]; //!< Information about the peer device
} staBound_t;

extern int32_t FREQUENCY_OFFSET;

// Define function type that rfRole bound  process callback
typedef void (*pfnRfRoleBoundCB)( staBound_t * );

/* Definition of roles */
#define  RF_ROLE_RX_MOD0      0 //!< host
#define  RF_ROLE_TX_MOD0      1 //!< device

/* Definition of frequency hopping mode type */
#define  RF_HOP_OFF           0  //!< Fixed frequency
#define  RF_HOP_BLECS2_MODE   1  //!< Frequency Hopping Mode 1 (same as BLE-CS#2)
#define  RF_HOP_MANUF_MODE    2  //!< Frequency Hopping Mode 2 (Manufacturer-Defined)

/* DEVICE configuration information */
typedef struct
{
    uint8_t devType;  //!< the device type, 0:Not specified
    uint8_t deviceId; //!< the device ID, 7:the ID number is assigned by the host
    uint8_t calVal;  //!< Calibration values
    uint8_t speed;  //!< communication speed(kHz)
    uint8_t connPhy;   //!< PHY Types for Connection Communication:0: Consistent with bound PHY configuration,1: 1M,2: 2M,4: 4M (Supported only in LP and 8k modes)
    uint16_t timeout;  //!< Connection communication timeout period (in about 1 ms)
    uint8_t OwnInfo[6]; //!< Local Information
    uint8_t PeerInfo[6]; //!< Peer information
    pfnRfRoleBoundCB rfBoundCB;
} rfBoundDevice_t;

/* HOST configuration information */
typedef struct
{
    uint8_t hop; //!< Frequency hopping mode
    int8_t rssi;  //!< reserved
    uint8_t periTime; //!< Fixed value 8
    uint8_t devType;   //!< reserved
    uint16_t timeout; //!< Connection communication timeout period (in about 1 ms)
    uint8_t OwnInfo[6]; //!< Local Information
    uint8_t PeerInfo[6];   //!< resv
    pfnRfRoleBoundCB rfBoundCB;
    uint32_t ChannelMap;  //!< indicating  Used and Unused data channels.Every channel is represented with a
                          //!< bit positioned as per the data channel index,The LSB represents data channel index 0
} rfBoundHost_t;

/* listing information */
typedef struct
{
    uint8_t deviceId;  //!< The ID number of the list 0-6:Connection   7:binding
    int8_t rssi;       //!< Minimum RSSI threshold for binding, 0 means unlimited (deviceId=7 valid)
    uint8_t devType;   //!< Specify the bound device type, 0 means unlimited (deviceId=7 valid)
    uint8_t peerInfo[6]; //!< Specify the peer information of the binding, 0 means unlimited (deviceId=7 valid)
} rfRoleList_t;

/* Connection or binding management lists */
typedef struct
{
    uint8_t number;  //!< Number of lists
    rfRoleList_t *pList; //!< listing information
} rfRoleSpeed_t;

/* The timing of communication for devices */
typedef struct __attribute__((packed))
{
    uint8_t sub1Number;
    uint8_t sub2Number;
    uint16_t subInterval[16]; //!< 0.5us
} rfDevsTimeing_t;

/* bound frequency lists */
typedef struct
{
    uint8_t number;  //!< Number of lists
    uint32_t *pFrequency; //!< listing information
} rfHostBoundFre_t;

/*******************************************************************************
 * PUBLIC FUNCTIONS
 */

/**
 * @brief   read rssi
 *
 * @param   None.
 *
 * @return  the value of rssi.
 */
int8_t RFIP_ReadRssi( void );

/**
 * @brief   set output power level@ TxPower
 *
 * @param   None.
 *
 * @return  the value of crc state.
 */
void RFIP_SetTxPower( uint8_t val );

/**
 * @brief   rf calibration
 *
 * @param   None 
 *
 * @return  None
 */
void RFIP_Calibration( void );

/**
 * @brief   reinitialize the rfip register after sleep wake-up
 *
 * @param   None
 *
 * @return  None
 */
void RFIP_WakeUpRegInit( void );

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
 * @brief   library-fast initial
 *
 * @param   pConf - rfRole config
 *
 * @return  0-success.
 */
bStatus_t RFRole_FastInit( rfRoleConfig_t *pConf );

/**
 * @brief   used to stop TX/RX
 *
 * @param   None
 *
 * @return  0-success.
 */
bStatus_t RFRole_Stop( void );

/**
 * @brief   used to power off rf
 *
 * @param   None
 *
 * @return  0-success.
 */
bStatus_t RFRole_Shut(void );

/**
 * @brief   used to set rf-role parameter
 *
 * @param   pParam- rfRole parameter
 *
 * @return  0-success.
 */
bStatus_t RFRole_SetParam( rfRoleParam_t *pParam );

/**
 * @brief   set Connection or binding management lists
 *
 * @param   pList_t - management lists(global variable)
 *
 * @return  0-success.
 */
bStatus_t RFBound_SetSpeedType( rfRoleSpeed_t *pList_t );

/**
 * @brief   the list of communication frequencies for binding purposes
 *
 * @param   pList_t - the list of binding frequencies lists(global)
 *
 * @return  0-success.
 *
 * note:    The host mode polls the configured frequency at a 1ms cycle.
 *          The device mode polls the configured frequency at an 8ms cycle.
 *
 */
bStatus_t RFBound_SetFrequencyList( rfHostBoundFre_t *pList_t );

/**
 * @brief   set speed of devices(muti fast mode)
 *
 * @param   pList -
 *
 * @return  0-success.
 */
bStatus_t RFRole_SetDevTimeing( rfDevsTimeing_t *pList );

/**
 * @brief  Start sending
 *
 * note:  If sending is currently in progress, wait until the previous data packets have been sent before sending.
 *
 * @param   void
 *
 * @return  0-success.
 */
void RFRole_StartLpTx( void );

/**
 * @brief   Stop binding, disconnect the connection, and clear the sending and receiving data status.
 *
 * @param   None
 *
 * @return  0-success.
 */
bStatus_t RFBound_Stop( void );

/**
 * @brief   start host mode(lower power)
 *
 * @param   pConfig - host configuration information
 *
 * @return  0-success.
 */
bStatus_t RFBound_StartLpHost( rfBoundHost_t *pConfig );

/**
 * @brief   start host mode(muti fast)
 *
 * @param   pConfig - host configuration information
 *
 * @return  0-success.
 */
bStatus_t RFBound_StartMutiHost( rfBoundHost_t *pConfig );

/**
 * @brief   start host mode(8k)
 *
 * @param   pConfig - host configuration information
 *
 * @return  0-success.
 */
bStatus_t RFBound_Start8kHost( rfBoundHost_t *pConfig );

/**
 * @brief   start device mode(lower power)
 *
 * @param   None.
 *
 * @return  0-success.
 */
bStatus_t RFBound_StartLpDevice( rfBoundDevice_t *pConfig );

/**
 * @brief   start device mode(muti fast)
 *
 * @param   None.
 *
 * @return  0-success.
 */
bStatus_t RFBound_StartMutiDevice( rfBoundDevice_t *pConfig );

/**
 * @brief   start device mode(8k)
 *
 * @param   pConfig - device configuration information
 *
 * @return  0-success.
 */
bStatus_t RFBound_Start8kDevice( rfBoundDevice_t *pConfig );

/**
 * @brief   clear data list
 *
 * @param   dev_id
 *
 * @return  0-success.
 */
bStatus_t RFRole_ClearTxData( uint8_t dev_id );

/**
 * @brief   switch rf mode,must idle status.
 *
 * @param   mode - 0:BLE   1:RF basic  2:RF fast
 *
 * @return  0-success.
 */
bStatus_t RFRole_SwitchMode( uint8_t mode );

/**
 * @brief   channel map detection and start map update
 *
 * note: only the host role can be called
 *       lower power mode and 8k mode support
 *
 * @param   rssi -
 * @param   id -
 *
 * @return  0-success.
 */
bStatus_t RFRole_MapCheck( int8_t rssi,uint8_t id );

/**
 * @brief  Set the frequency hopping spectrum for the device's communication.
 *
 * note:   If the settings on both ends are inconsistent, communication will be disconnected.
 *
 * @param   map
 *
 * @return  0-success.
 */
bStatus_t RFRole_MapSet( uint32_t map );

/**
 * @brief   The channel set for this device will only take effect if the frequency hopping function is disabled.
 *
 * note:    If the settings on both ends are inconsistent, communication will be disconnected.
 *
 * @param   ch - data channel
 *
 * @return  0-success.
 */
bStatus_t RFRole_ChannelSet( uint8_t ch );

/**
 * @brief   Set a lower power consumption mode.
 *
 * note: only the device role can be called(4k&8k)
  *
 * @param   level - 0:disable(Slightly improve the transmission efficiency.) others: lower power level
 *
 * @return  None.
 */
void RFRole_LowPower( uint8_t level );

/**
 * @brief   start phy update.
 *
 * note:  supported in version 1.3 and above.
 *        4k mode and 8k mode support
 *
 * @param   phy - 0:1M  1:2M
 *
 * @return  0-success.
 */
bStatus_t RFRole_PHYUpdate( uint8_t dev_id, uint8_t phy );

/**
 * @brief   get status.
 *
 * note:  supported in version 1.4 and above.
 *
 * @param   id -
 *
 * @return  0-idle others-busy.
 */
uint32_t RFRole_GetStatus( uint8_t id );

/**
 * @brief   Called after wake-up from low-power sleep during sustained connection communication
 *
 * @param   none
 *
 * @return  none
 */
void RFRole_FastWakeUpRegInit( void );


/*
 * END @ API
 */
/******************************************************************************/
#ifdef __cplusplus
}
#endif

#endif
