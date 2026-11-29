/********************************** (C) COPYRIGHT *******************************
* File Name          : CH58x_pd.h
* Author             : WCH
* Version            : V1.0
* Date               : 2024/11/20
* Description        : LED驱动头文件
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/
#ifndef __CH58X_PD_H__
#define __CH58X_PD_H__

#ifdef __cplusplus
extern "C" {
#endif

/* --- PD Message Types (Control Messages) --- */
#define DEF_TYPE_RESERVED        0x00
#define DEF_TYPE_GOODCRC         0x01
#define DEF_TYPE_GOTOMIN         0x02
#define DEF_TYPE_ACCEPT          0x03
#define DEF_TYPE_REJECT          0x04
#define DEF_TYPE_PING            0x05
#define DEF_TYPE_PS_RDY          0x06
#define DEF_TYPE_GET_SRC_CAP     0x07
#define DEF_TYPE_GET_SNK_CAP     0x08
#define DEF_TYPE_DR_SWAP         0x09
#define DEF_TYPE_PR_SWAP         0x0A
#define DEF_TYPE_VCONN_SWAP      0x0B
#define DEF_TYPE_WAIT            0x0C
#define DEF_TYPE_SOFT_RESET      0x0D
#define DEF_TYPE_DATA_RESET      0x0E
#define DEF_TYPE_DATA_RESET_CMP  0x0F
#define DEF_TYPE_NOT_SUPPORT     0x10
#define DEF_TYPE_GET_SRC_CAP_EX  0x11
#define DEF_TYPE_GET_STATUS      0x12
#define DEF_TYPE_GET_STATUS_R    0x02
#define DEF_TYPE_FR_SWAP         0x13
#define DEF_TYPE_GET_PPS_STATUS  0x14
#define DEF_TYPE_GET_CTY_CODES   0x15
#define DEF_TYPE_GET_SNK_CAP_EX  0x16
#define DEF_TYPE_GET_SRC_INFO    0x17
#define DEF_TYPE_GET_REVISION    0x18

/* --- PD Message Types (Data Messages) --- */
#define DEF_TYPE_SRC_CAP         0x01
#define DEF_TYPE_REQUEST         0x02
#define DEF_TYPE_BIST            0x03
#define DEF_TYPE_SNK_CAP         0x04
#define DEF_TYPE_BAT_STATUS      0x05
#define DEF_TYPE_ALERT           0x06
#define DEF_TYPE_GET_CTY_INFO    0x07
#define DEF_TYPE_ENTER_USB       0x08
#define DEF_TYPE_EPR_REQUEST     0x09
#define DEF_TYPE_EPR_MODE        0x0A
#define DEF_TYPE_SRC_INFO        0x0B
#define DEF_TYPE_REVISION        0x0C
#define DEF_TYPE_VENDOR_DEFINED  0x0F

/* --- PD Revisions --- */
#define DEF_PD_REVISION_10       0x00
#define DEF_PD_REVISION_20       0x01
#define DEF_PD_REVISION_30       0x02

/* --- PD State Machine --- */
typedef enum
{
    STA_IDLE = 0,
    STA_DISCONNECT,
    STA_SRC_CONNECT,
    STA_RX_SRC_CAP_WAIT,
    STA_RX_SRC_CAP,
    STA_TX_REQ,
    STA_RX_ACCEPT_WAIT,
    STA_RX_ACCEPT,
    STA_RX_REJECT,
    STA_RX_PS_RDY_WAIT,
    STA_RX_PS_RDY,
    STA_SINK_CONNECT,
    STA_TX_SRC_CAP,
    STA_RX_REQ_WAIT,
    STA_RX_REQ,
    STA_TX_ACCEPT,
    STA_TX_REJECT,
    STA_ADJ_VOL,
    STA_TX_PS_RDY,
    STA_TX_DR_SWAP,
    STA_RX_DR_SWAP_ACCEPT,
    STA_TX_PR_SWAP,
    STA_RX_PR_SWAP_ACCEPT,
    STA_RX_PR_SWAP_PS_RDY,
    STA_TX_PR_SWAP_PS_RDY,
    STA_PR_SWAP_RECON_WAIT,
    STA_SRC_RECON_WAIT,
    STA_SINK_RECON_WAIT,
    STA_RX_APD_PS_RDY_WAIT,
    STA_RX_APD_PS_RDY,
    STA_MODE_SWITCH,
    STA_TX_SOFTRST,
    STA_TX_HRST,
    STA_PHY_RST,
    STA_APD_IDLE_WAIT,
} CC_STATUS;

/* --- Message Header --- */
typedef union
{
    struct _Message_Header
    {
        uint8_t  MsgType:5;
        uint8_t  PDRole:1;
        uint8_t  SpecRev:2;
        uint8_t  PRRole:1;
        uint8_t  MsgID:3;
        uint8_t  NumDO:3;
        uint8_t  Ext:1;
    } Message_Header;
    uint16_t Data;
} _Message_Header;

/* --- Flag Bits --- */
typedef union
{
    struct _BITS_
    {
        uint8_t  Msg_Recvd:1;
        uint8_t  Connected:1;
        uint8_t  Stop_Det_Chk:1;
        uint8_t  PD_Role:1;
        uint8_t  PR_Role:1;
        uint8_t  Auto_Ack_PRRole:1;
        uint8_t  PD_Version:1;
        uint8_t  VDM_Version:1;
        uint8_t  HPD_Connected:1;
        uint8_t  HPD_Det_Chk:1;
        uint8_t  CC_Sel_En:1;
        uint8_t  CC_Sel_State:1;
        uint8_t  PD_Comm_Succ:1;
        uint8_t  Recv:3;
    } Bit;
    uint16_t Bit_Flag;
} _BIT_FLAG;

/* --- PD Control Structure --- */
typedef struct _PD_CONTROL
{
    CC_STATUS PD_State;
    CC_STATUS PD_State_Last;
    uint8_t  Msg_ID;
    uint8_t  Det_Timer;
    uint8_t  Det_Cnt;
    uint8_t  Det_Sel_Cnt;
    uint8_t  HPD_Det_Timer;
    uint8_t  HPD_Det_Cnt;
    uint16_t PD_Comm_Timer;
    uint8_t  ReqPDO_Idx;
    uint16_t PD_BusIdle_Timer;
    uint8_t  Mode_Try_Cnt;
    uint8_t  Err_Op_Cnt;
    uint8_t  Adapter_Idle_Cnt;
    _BIT_FLAG Flag;
} PD_CONTROL, *pPD_CONTROL;

/* --- External Variable Declarations --- */
extern uint8_t  Tmr_Ms_Cnt_Last;
extern uint8_t  Tmr_Ms_Dlt;
extern volatile uint8_t  Tim_Ms_Cnt;

extern uint8_t  PDO_Len;
extern PD_CONTROL PD_Ctl;

extern uint8_t PD_Ack_Buf[];
extern uint8_t PD_Rx_Buf[34];
extern uint8_t PD_Tx_Buf[34];

/* --- API Declarations --- */
void PD_Rx_Mode(void);
void PD_SRC_Init(void);
void PD_SINK_Init(void);
void PD_PHY_Reset(void);
void PD_Init(void);
uint8_t PD_Detect(void);
void PD_Det_Proc(void);
void PD_Load_Header(uint8_t ex, uint8_t msg_type);
uint8_t PD_Send_Handle(uint8_t *pbuf, uint8_t len);
void PD_Phy_SendPack(uint8_t mode, uint8_t *pbuf, uint8_t len, uint8_t sop);
void PD_Main_Proc(void);
void PD_PDO_Analyse(uint8_t pdo_idx, uint8_t *srccap, uint16_t *current, uint16_t *voltage);

#ifdef __cplusplus
}
#endif

#endif /* PD_PROCESS_H */
