/********************************** (C) COPYRIGHT *******************************
* File Name          : bb_reg.h
* Author             : tech12
* Version            : V1.00
* Date               : 2021/02/02
* Description        : QH305
*******************************************************************************/



/******************************************************************************/
#ifndef _BB_REG_H_
#define _BB_REG_H_


#define DEVICE_BASE_BB           (0x4000C100) // (BB) Base Address
#ifndef DEVICE_REG
typedef volatile unsigned int DEVICE_REG;// Hardware register definition
#define DEVICE_CAST(a) (a)
#endif

#pragma anon_unions

typedef union {
    struct {
        DEVICE_REG CHAN_NUM                 : 7; //0-6 
        DEVICE_REG DEBUG_TX_SIGNAL          : 1; //7 
        DEVICE_REG TX_MODE                  : 2; //8-9 
#define  TX_MODE_1M   1
#define  TX_MODE_2M   0
#define  TX_MODE_2G4  3
        DEVICE_REG IDLE_EN                  : 1; //10 
        DEVICE_REG RESV1                    : 5; //11-15
        DEVICE_REG REG_16M_MODE             : 2; //16-17
        DEVICE_REG LPF_MODE                 : 1; //18
        DEVICE_REG DELAY_TIME_EN            : 1; //19
        DEVICE_REG Bb_clock_polar           : 1; //20 
        DEVICE_REG RESV3                    : 3; //21-23
        DEVICE_REG BB_RESET                 : 1; //24
        DEVICE_REG RESV4                    : 4; //25-28
        DEVICE_REG BB_STA_MODE              : 1; //29 
        DEVICE_REG RX_STATIS_EN             : 1; //30 
        DEVICE_REG BB_STATIS_CLR            : 1; //31
    };
    DEVICE_REG RegVal;
} TBB_CONFIG;

typedef union {
    struct {
        DEVICE_REG CRC_INIT             : 24; //0-23 
		DEVICE_REG WHITE_INT            : 7;  //24-30 
        DEVICE_REG WHITE_INT_SEL        : 1;  //31 

    };
    DEVICE_REG RegVal;
} TBB_CRC_INIT;

typedef union {
    struct {
        DEVICE_REG CRC_POLY              : 24; //0-23 
        DEVICE_REG Reserved0             : 8;  //24-31
    };
    DEVICE_REG RegVal;
} TBB_CRC_POLY;

typedef union {
    struct { 
        DEVICE_REG PARM4_AGC           		: 7;  //0-6    		
        DEVICE_REG PARM7_AGC           		: 1;  //7          	
        DEVICE_REG RESV0           			: 3;  //8-10     	
        DEVICE_REG PARM6_AGC        		: 5;  //11-15     	
        DEVICE_REG RESV1        			: 2;  //16-17    	
        DEVICE_REG PARM8_AGC           		: 6;  //18-23       
        DEVICE_REG RESV2          			: 1;  //24      	
        DEVICE_REG PARM9_AGC           		: 7;  //25-31      	
    };
    DEVICE_REG RegVal;
} TBB_AGC_PARM;

typedef union {
    struct {
        DEVICE_REG PARM1_TIMACQ              : 10;  //0-9       d125  
        DEVICE_REG PARM2_TIMACQ              : 10;  //10-19     d32    
        DEVICE_REG ADC_SATUR_SAMPNUM1        : 4;   //20-23     4'b0011   
        DEVICE_REG ADC_SATUR_SAMPNUM2        : 4;   //24-27     4'b0001 
        DEVICE_REG ADC_SATUR_SAMPNUM3        : 4;   //28-31     4'b0010 
    };
    DEVICE_REG RegVal;
} TBB_PKT_DET_CFG2;

typedef union {
    struct {
        DEVICE_REG PARM0_TIMACQ              : 9;  // 0-8       d156 
        DEVICE_REG Reserved0                 : 1;  // 9
        DEVICE_REG PKT_DET_TH_ST0            : 6;  //10-15       6'b001011  
        DEVICE_REG ADC_SATUR_TH0             : 8;  //16-23       d120 
        DEVICE_REG ADC_SATUR_TH1             : 8;  //24-31       d100  
    };
    DEVICE_REG RegVal;
} TBB_PKT_DET_CFG3;

typedef union {
    struct {
        DEVICE_REG PARM0_DMD                : 7;   //0-6        d35
        DEVICE_REG Reserved0                : 1;   //7
        DEVICE_REG PARM1_DMD                : 7;   //8-14       d53 
        DEVICE_REG Reserved1                : 1;   //15       
        DEVICE_REG PARM2_DMD                : 2;   //16-17      b11 
        DEVICE_REG Reserved2                : 6;   //18-23
        DEVICE_REG ADC_SATUR_TH2          	: 8;   //24-31		d90
    };
    DEVICE_REG RegVal;
} TBB_PKT_DET_CFG4;

typedef union {
    struct {
        DEVICE_REG PARM3_TIMACQ           : 8;   //0-7       d18  
        DEVICE_REG SCAL_FACT_CFO_TCK      : 3;   //8-10      3'd4  
        DEVICE_REG Reserved0              : 1;   //11
        DEVICE_REG CFO_TRACK_EN           : 1;   //12
        DEVICE_REG Reserved1              : 3;   //13-15

        DEVICE_REG CRC_LEN                : 2;   //16-17
        DEVICE_REG CTL_FILED              : 2;   //18-19     00:NoTrl 01:9bits 10:10bits 11:11bits
        DEVICE_REG AA_LEN                 : 2;   //20-21     Access_code, 00:3 bytes, 01:4 bytes, 10:5 bytes
        DEVICE_REG PRE_LEN                : 2;   //22-23     Preamble, 01:1 byte,10:2 byte,11:3 bytes,00:4 byte
        DEVICE_REG DPL_EN                 : 1;   //24        0:nondpl, 1: dpl
        DEVICE_REG PHY_MODE               : 2;   //25-26     00: 2M   01: 1M  10:4M
#define  PHY_2G4_1M   1
#define  PHY_2G4_2M   0
#define  PHY_2G4_4M   2
        DEVICE_REG DATA_BIT_ORDER         : 1;   //27        0: MSB first      1: LSB first
        DEVICE_REG Reserved2              : 1;   //28
        DEVICE_REG AA_CRC                 : 1;   //29 
        DEVICE_REG CRC_XOR                : 1;   //30 
        DEVICE_REG Reserved3              : 1;   //31
    };
    struct {
        DEVICE_REG Reserved10             :16;  //0-15
        // 2.4G≈‰÷√
        DEVICE_REG PktFrmt                :16;   //16-31
    };
    DEVICE_REG RegVal;
} TBB_CFO_EST_CFG;

typedef union {
    DEVICE_REG RegVal;
} TBB_PKT_DEFRAM_CFG;

typedef union {
    struct {
        DEVICE_REG LNA_DELAY                : 4;   //0-3     4'b0010
        DEVICE_REG PGA_DELAY                : 4;   //4-7     4'b0011
        DEVICE_REG FILTER_DELAY             : 6;   //8-13    6'b011000
        DEVICE_REG AGC_MODE                 : 1;   //14      1'b1       
        DEVICE_REG CHAN_SCAN_MODE           : 1;   //15      1'b0      
        DEVICE_REG AGC_MODE0                : 1;   //16		 
        DEVICE_REG PARM5_AGC                : 5;   //17-21
        DEVICE_REG TEST_FILT_FLAG       	: 1;   //22		 
        DEVICE_REG Reserved0                : 1;   //23
        DEVICE_REG TEST_FILT_OUT            : 8;   //24-31	 
    };
    DEVICE_REG RegVal;
} TBB_AGC_CFG;

typedef union {
    struct {
        DEVICE_REG LNA_GAIN                 : 3;   //0-2     3'b110
        DEVICE_REG FILTER_GAIN              : 2;   //3-4     2'b11
        DEVICE_REG PGA_GAIN                 : 3;   //5-7     3'b100
        DEVICE_REG LNA_OVERFLOW_THR1        : 4;   //8-11    4'b1000 
        DEVICE_REG LNA_OVERFLOW_THR2        : 4;   //12-15   4'b0010
        DEVICE_REG LNA_GAINERR_COMPEN       : 3;   //16-18   3'b000
        DEVICE_REG FILTER_GAINERR_COMPEN    : 3;   //19-21   3'b000
        DEVICE_REG Reserved0                : 2;   //22-23
        DEVICE_REG PGA_GAINERR_COMPEN       : 3;   //24-26   3'b000
        DEVICE_REG Reserved1                : 5;   //27-31
    };
    DEVICE_REG RegVal;
} TBB_GAIN_CTRL;

typedef union {
    struct {
        DEVICE_REG PARM0_AGC                : 8;   //0-7      d32
        DEVICE_REG PARM1_AGC                : 5;   //8-12     d15
        DEVICE_REG Reserved0                : 3;   //13-15
        DEVICE_REG PARM2_AGC                : 7;   //16-22    d16
        DEVICE_REG Reserved1                : 1;   //23
        DEVICE_REG PARM3_AGC                : 6;   //24-29    d2
        DEVICE_REG Reserved2                : 2;   //30-31
    };
    DEVICE_REG RegVal;
} TBB_GAIN_CTRL2;

typedef union {
    struct {
        DEVICE_REG TX_START_MODE            : 2;   //0-1
        DEVICE_REG TX_START                 : 1;   //2
        DEVICE_REG TX_PA_RAMP_EN            : 1;   //3       1'b1 
        DEVICE_REG TX_PAD_EN                : 1;   //4       b0 Tx front pad
        DEVICE_REG Reserved0                : 2;   //5-6
        DEVICE_REG TX_PA_DELAY              : 1;   //7	
        DEVICE_REG REG_TX_PA_MODE           : 2;   //8-9   
        DEVICE_REG Reserved1                :15;   //10-24
        DEVICE_REG BB_TX_PWR                : 6;   //25-30
        DEVICE_REG BB_PWR_SEL               : 1;   //31    
    };
    DEVICE_REG RegVal;
} TBB_TX_CTRL1;

typedef union {
    struct {
        DEVICE_REG TX_PA_STABLE_TIME        : 5;   //0-4     5b'00111
        DEVICE_REG Reserved0                : 3;   //5-7
        DEVICE_REG TX_DATA_DELAY_TIME       : 5;   //8-12    5b'00111 
        DEVICE_REG Reserved1                : 3;   //13-15
        DEVICE_REG TX_GAUSS_DLY_TIME        : 5;   //16-20   5b'00010 
        DEVICE_REG Reserved2                : 3;   //21-23
        DEVICE_REG TX_PLL_WAIT_TIME         : 5;   //24-28   5b'00000
        DEVICE_REG Reserved3                : 3;   //29-31
    };
    DEVICE_REG RegVal;
} TBB_TX_CTRL2;

typedef union {
    struct {
        DEVICE_REG CFO_EST                  :15;   //0-14
        DEVICE_REG BLE_RSSI                 : 9;   //15-23	RSSI÷µ
        DEVICE_REG RCV_PKT_LEN              : 8;   //24-31
    };
    DEVICE_REG RegVal;
} TBB_STATE;

typedef union {
    struct {
        DEVICE_REG TX_FINISHED_EN           : 1;   //0
        DEVICE_REG RX_FINISHED_EN           : 1;   //1
        DEVICE_REG RX_LEN_VLD_EN            : 1;   //2
        DEVICE_REG ACCESS_ADDR_ERR_EN       : 1;   //3
        DEVICE_REG PAYLOAD_LEN_ERR_EN       : 1;   //4
        DEVICE_REG RX_CRC_ERR_EN            : 1;   //5 
        DEVICE_REG RX_ADDR_VLD_EN           : 1;   //6
        DEVICE_REG FLAG_LASTBIT_EN          : 1;   //7 
        DEVICE_REG RX_SYMTIM_SUCC_VLD_EN    : 1;   //8
        DEVICE_REG RX_DEFRAME_FINISH_VLD_EN : 1;   //9
        DEVICE_REG Reserved1                : 22;  //10-31
    };
    DEVICE_REG RegVal;
} TBB_INT_MASK;

typedef union {
    struct {
        DEVICE_REG INT_STATUS               : 8;   //0-7    b3 Interrupt register enable
        DEVICE_REG INT_STATUS1              : 2;   //8-9    b3 Interrupt register enable1
        DEVICE_REG Reserved0                : 6;   //10-15
        DEVICE_REG BB_STATE                 : 7;   //16-22    [2020-05-28]
        DEVICE_REG Reserved1                : 1;   //23
        DEVICE_REG AGC_RFE_GAIN             : 3;   //24-26
        DEVICE_REG AGC_FILTER_GAIN          : 2;   //27-28
        DEVICE_REG AGC_PGA_GAIN             : 3;   //29-31
    };
    struct {
        DEVICE_REG TX_FINISHED              : 1;   //0
        DEVICE_REG RX_FINISHED              : 1;   //1
        DEVICE_REG RX_LEN_VLD               : 1;   //2
        DEVICE_REG ACCESS_ADDR_ERR          : 1;   //3
        DEVICE_REG PAYLOAD_LEN_ERR          : 1;   //4 
        DEVICE_REG RX_CRC_ERR               : 1;   //5 
        DEVICE_REG RX_ADDR_VLD              : 1;   //6
        DEVICE_REG FLAG_LASTBIT             : 1;   //7
        DEVICE_REG RX_SYMTIM_SUCC_VLD       : 1;   //8 
        DEVICE_REG RX_DEFRAME_FINISH_VLD    : 1;   //9 
        DEVICE_REG Reserved2                : 22;  //10-31
    };
    DEVICE_REG RegVal;
} TBB_INT_STAT;

typedef union {
    struct {
        DEVICE_REG RX_BIT_TYPE              : 8;   //0-7
        DEVICE_REG Reserved0                : 24;  //8-31
    };
    DEVICE_REG RegVal;
} TBB_STA_RX_ERR_BITCTRL;

typedef union {
    struct {
        DEVICE_REG CHECK_TH                 : 9;   //0-8
        DEVICE_REG Reserved0                : 23;  //9-31
    };
    DEVICE_REG RegVal;
} TBB_RSSI_TH;

typedef union {
    struct {
        DEVICE_REG LEN_SET                  : 8;  //0-7
        DEVICE_REG LEN_SET_EN               : 1;  //8  
        DEVICE_REG Reserved0                : 7;  //9-15
        DEVICE_REG CCM_TX_ZERO              : 1;  //16  
        DEVICE_REG Reserved1                : 15; //17-31
    };
    DEVICE_REG RegVal;
} TBB_TX_LEN_SET;


typedef union {
    struct {
        DEVICE_REG Reg_lan_gain_lock_en     : 1;  //0
        DEVICE_REG Reg_set_ovfsig_sel       : 2;  //1-2
        DEVICE_REG Reg_clr_lan_lock_en      : 3;  //3-5
        DEVICE_REG Reserved0                : 1;  //6
        DEVICE_REG lna_lock_state           : 1;  //7
        DEVICE_REG Reserved1                : 8;  //8-15
        DEVICE_REG Reg_lockdis_timth        :16;  //16-31
    };
    DEVICE_REG RegVal;
} TBB_LNA_CTRL;


typedef union {
    struct {
        DEVICE_REG Reg_lan_gain_lock_th     : 8;  //0-7      d120
        DEVICE_REG Reg_lan_gain_lock_dly    : 8;  //8-15     d120
        DEVICE_REG Reg_adc_gain_dislock_th  : 8;  //16-23    d20
        DEVICE_REG Reg_adc_gain_dislock_dly : 8;  //17-31    d120
    };
    DEVICE_REG RegVal;
} TBB_LNA_CTRL2;

typedef struct _DEVICE_BB {
	TBB_CONFIG             CONFIG;        // 0x00
	TBB_CRC_INIT           TX_CRC_INIT;   // 0x04
	TBB_CRC_POLY           TX_CRC_POLY;   // 0x08
	DEVICE_REG    	       TX_ACCS_ADDR;  // 0x0c
    DEVICE_REG             TX_ACCS_ADDR1; // 0x10
	TBB_AGC_PARM       	   AGC_PARM;  	  // 0x14
	TBB_PKT_DET_CFG2       PKT_DET_CFG2;  // 0x18
	TBB_PKT_DET_CFG3       PKT_DET_CFG3;  // 0x1c
	TBB_PKT_DET_CFG4       PKT_DET_CFG4;  // 0x20
	TBB_CFO_EST_CFG        CFO_EST_CFG;   // 0x24
	TBB_AGC_CFG            AGC_CFG;         // 0x28
    TBB_GAIN_CTRL          GAIN_CTRL;       // 0x2C
    TBB_GAIN_CTRL2         GAIN_CTRL2;      // 0x30  
    TBB_TX_CTRL1           TX_CTRL;         // 0x34
    TBB_TX_CTRL2           TX_CTRL2;        // 0x38
	TBB_INT_MASK           INT_MASK;        // 0x3C
	TBB_INT_STAT           INT_STATUS;      // 0x40
    DEVICE_REG             STA_RSSI_NUM;    // 0x44
    TBB_RSSI_TH            STA_RSSI_TH;     // 0x48
    DEVICE_REG             STA_RSSI_OTH_NUM;// 0x4C
    TBB_STATE              BB_STATE;        // 0x50
    TBB_TX_LEN_SET         TX_LEN_SET;      // 0x54
    TBB_CRC_INIT           RX_CRC_INIT;     // 0x58
    TBB_CRC_POLY           RX_CRC_POLY;     // 0x5C 
    DEVICE_REG             RX_ACCS_ADDR;    // 0x60
    DEVICE_REG             RX_ACCS_ADDR1;   // 0x64 
	DEVICE_REG             STA_RX_FRAME;    // 0x68
	DEVICE_REG             STA_RX_ERR_FRAME;// 0x6C
	DEVICE_REG             STA_RX_ERR_BIT0; // 0x70
	TBB_LNA_CTRL           LNA_LOCK_CTRL;   // 0x74
	TBB_LNA_CTRL2          LNA_LOCK_CTRL2;  // 0x78
    DEVICE_REG             TX_PREAMBLE_ADDR;// 0x7C
} DEVICE_BB, *PDEVICE_BB;

#endif //_BB_REG_H_
