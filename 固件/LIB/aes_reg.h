/********************************** (C) COPYRIGHT *******************************
* File Name          : aes_reg.h
* Author             : tech12
* Version            : V1.10
* Date               : 2018/11/12
* Description        : 
*******************************************************************************/



/******************************************************************************/
#ifndef _AES_REG_H_
#define _AES_REG_H_


#define DEVICE_BASE_AES          (0x4000C300) // (AES) Base Address
#ifndef DEVICE_REG
typedef volatile unsigned int DEVICE_REG;// Hardware register definition
#define DEVICE_CAST(a) (a)
#endif

#pragma anon_unions

// -------- AES_CCMMODE : (Offset: 0x00) Mode Control Register--------
typedef union {
    struct {
        DEVICE_REG KICK_START            : 1; //0   wr
        DEVICE_REG ENC_DEC_MODE          : 2; //1-2 wr
        DEVICE_REG CCM_MODE              : 2; //3-4 wr
        DEVICE_REG PACKET_DIR            : 1; //5   ro
        DEVICE_REG SK_CHANGE             : 1; //6   ro
        DEVICE_REG CCM_SFT_RST_EN        : 1; //7 
        DEVICE_REG CCM_FSM_SFT_RST       : 1; //8  
        DEVICE_REG Reserved0             :23; //9-31
    };
    DEVICE_REG RegVal;
} TAES_CCMMODE;

// -------- AES_CCMINT : (Offset: 0x04) Interrupt Control Register--------
typedef union {
    struct {
        DEVICE_REG AES_FINISH_EN          : 1; //0    wr
        DEVICE_REG AES_FINISH             : 1; //1    wr
        DEVICE_REG Reserved0              :30; //2-31
    };
    DEVICE_REG RegVal;
} TAES_CCMINT;

typedef union {
    struct {
        DEVICE_REG SKCHGE_ENABLE            : 1; //0        wr
        DEVICE_REG BO_FLAG_SEL              : 1; //1        wr
        DEVICE_REG ADD_SEL                  : 2; //2-3      wr
        DEVICE_REG LENGTH_SEL               : 1; //4        wr
        DEVICE_REG Reserved0                : 3; //5-7
        DEVICE_REG B0_FLAG                  : 8; //8-15     wr
        DEVICE_REG ADD_VALUE                : 8; //16-23    wr
        DEVICE_REG LENGTH                   : 8; //24-31    wr
    };
    DEVICE_REG RegVal;
} TAES_CCMCTRL;

typedef struct _DEVICE_AES {
	TAES_CCMMODE	 CCMMODE; 	//0x00 Mode Control Register
	TAES_CCMINT   	 CCMINT; 	//0x04 Interrupt Control Register
	DEVICE_REG       CCMIV0; 	//0x08 CCM IV Register
	DEVICE_REG       CCMIV1; 	//0x0c CCM IV Register
	DEVICE_REG       PKTCNT0; 	//0x10 Packet Counter Register
	DEVICE_REG       PKTCNT1; 	//0x14 Packet Counter Register
	DEVICE_REG    	 AESDATA0; 	//0x18 AES Data Buffer Register
	DEVICE_REG    	 AESDATA1; 	//0x1C AES Data Buffer Register
	DEVICE_REG    	 AESDATA2; 	//0x20 AES Data Buffer Register
	DEVICE_REG    	 AESDATA3; 	//0x24 AES Data Buffer Register
	DEVICE_REG    	 AESKEY0; 	//0x28 AES Key Buffer Register
	DEVICE_REG    	 AESKEY1; 	//0x2c AES Key Buffer Register
	DEVICE_REG    	 AESKEY2; 	//0x30 AES Key Buffer Register
	DEVICE_REG    	 AESKEY3; 	//0x34 AES Key Buffer Register
	DEVICE_REG    	 AESKEY4; 	//0x38 AES Key Buffer Register
	DEVICE_REG    	 AESKEY5; 	//0x3c AES Key Buffer Register
	DEVICE_REG    	 AESKEY6; 	//0x40 AES Key Buffer Register
	DEVICE_REG    	 AESKEY7; 	//0x44 AES Key Buffer Register
	DEVICE_REG       AESRAND0; 	//0x48 AES Random number buffer Register
	DEVICE_REG       AESRAND1; 	//0x4c AES Random number buffer Register
	DEVICE_REG       AESRAND2; 	//0x50 AES Random number buffer Register
	DEVICE_REG       AESRAND3; 	//0x54 AES Random number buffer Register
    DEVICE_REG       MIC_CHECK_RESULT;  //0x58 MIC 
    TAES_CCMCTRL   	 CCM_BLOCK01_CTRL;  //0x5C CCMblcok01£¨RW£©
} DEVICE_AES, *PDEVICE_AES;
extern PDEVICE_AES gptrAESReg; 


#define DEVICE_BASE_AES0          (0x4000C000) // (AES0) Base Address

// -------- CCM_CTRL : (Offset: 0x08)--------
typedef union {
    struct {
        DEVICE_REG DMA_ENC_SET      : 1; //0 
        DEVICE_REG DMA_ENC_EN       : 1; //1 
        DEVICE_REG Reserved0        : 2; //2-3
        DEVICE_REG AESCCM_DIR       : 1; //4 
        DEVICE_REG Reserved1        : 3; //5-7
        DEVICE_REG WRRD_GAP         : 4; //8-11 
        DEVICE_REG Reserved2        : 4; //12-15
        DEVICE_REG LENGTH           : 8; //16-23 
        DEVICE_REG TYPE             : 8; //24-31 
    };
    DEVICE_REG RegVal;
} TAES0_CCM_CTRL;

// -------- CCM_STATUS : (Offset: 0x0C)--------
typedef union {
    struct {
        DEVICE_REG FINISH_FLAG      : 1; //0 
        DEVICE_REG MIC_FINISH_FLAG  : 1; //1 
        DEVICE_REG Reserved0        : 6; //2-7
        DEVICE_REG INT_MASK         : 2; //8-9 
        DEVICE_REG Reserved1        : 6; //10-15
        DEVICE_REG DMA_ENC_BEGIN    : 1; //16 
        DEVICE_REG Reserved2        : 7; //17-23
        DEVICE_REG MIC_VLD          : 1; //24 
        DEVICE_REG Reserved3        : 7; //25-31
    };
    DEVICE_REG RegVal;
} TAES0_CCM_STATUS;

typedef struct _DEVICE_AES0 {
	DEVICE_REG	   		DMA_ADDR0; 		//0x00
	DEVICE_REG   		DMA_ADDR1; 	  	//0x04
	TAES0_CCM_CTRL    	CCM_CTRL; 	  	//0x08
	TAES0_CCM_STATUS   	CCM_STATUS; 	//0x0c
	DEVICE_REG   		CCM_ENMIC; 		//0x10
	DEVICE_REG    		CCM_DEMIC; 		//0x14
} DEVICE_AES0, *PDEVICE_AES0;

#endif //_AES_REG_H_
