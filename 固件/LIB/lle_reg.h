/********************************** (C) COPYRIGHT *******************************
* File Name          : lle_reg.h
* Author             : wch
* Version            : V1.00
* Date               : 2021/02/02
* Description        : ch587
*******************************************************************************/



/******************************************************************************/
#ifndef _LLE_REG_H_
#define _LLE_REG_H_

#define DEVICE_BASE_LLE          (0x4000C200) // (LLE) Base Address

#ifndef DEVICE_REG
typedef volatile unsigned int DEVICE_REG;// Hardware register definition
#define DEVICE_CAST(a) (a)
#endif

#define R32_LLE_STATE            (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0x08)))

#pragma anon_unions

// -------- TLLE_CMD : (Offset: 0x00) LLE Command Register --------
typedef union {
    struct {
        DEVICE_REG CMD_RX                   : 1; //0
        DEVICE_REG CMD_TX                   : 1; //1
        DEVICE_REG CMD_STOP                 : 1; //2
        DEVICE_REG CMD_SHUT                 : 1; //3
        DEVICE_REG Reserved0                : 28; //4-31
    };
    DEVICE_REG RegVal;
} TLLE_CMD;

// -------- TLLE_CFG : (Offset: 0x04) LLE Task Config Register --------
typedef union {
    struct {
        DEVICE_REG AUTO_REPEAT              : 1; //0
        DEVICE_REG RX_IFS_RF0FF             : 1; //1 bypass rfoff rx ifs 0
        DEVICE_REG RX_TRANS_RF0FF           : 1; //2 bypass rfoff rx ci
        DEVICE_REG TX_IFS_RF0FF             : 1; //3 bypass rfoff tx ifs
        DEVICE_REG TX_TRANS_RF0FF           : 1; //4 bypass rfoff tx ci
        DEVICE_REG Reserved0                : 3; //5-7
        DEVICE_REG RESET_US_EN              : 1; //8
        DEVICE_REG DMA_PAR_SEL              : 1; //9
        DEVICE_REG DMA_FINISH_EN            : 1; //10
        DEVICE_REG Reserved1                : 5; //11-15
        DEVICE_REG RESET_VAL                : 16; //16-31
    };
    DEVICE_REG RegVal;
} TLLE_CFG;

// -------- TLLE_STAT : (Offset: 0x08) LLE State Register --------
typedef union {
    struct {
        DEVICE_REG RX_DONE                  : 1; //0
        DEVICE_REG TX_DONE                  : 1; //1
        DEVICE_REG RX_HALF_DONE             : 1; //2  RX_BB_RX
        DEVICE_REG TX_HALF_DONE             : 1; //3  TX_BB_TX

        DEVICE_REG TIM0_P2_UP               : 1; //4  
        DEVICE_REG TIM1_P2_UP               : 1; //5 
        DEVICE_REG TIM2_P2_UP               : 1; //6  
        DEVICE_REG TIM3_P2_UP               : 1; //7 

        DEVICE_REG TIM0_UP                  : 1; //8  
        DEVICE_REG TIM1_UP                  : 1; //9  
        DEVICE_REG TIM2_UP                  : 1; //10 
        DEVICE_REG TIM3_UP                  : 1; //11 

        DEVICE_REG RF_OFF2ON_RX0            : 1; //12 tim0_up
        DEVICE_REG RF_OFF2ON_RX1            : 1; //13 tim1_up
        DEVICE_REG RF_OFF2ON_TX0            : 1; //14 tim2_up
        DEVICE_REG RF_OFF2ON_TX1            : 1; //15 tim3_up

        DEVICE_REG WRITE_TIM4_INT           : 1; //16
        DEVICE_REG WRITE_TIM5_INT           : 1; //17
        DEVICE_REG WRITE_TIM6_INT           : 1; //18
        DEVICE_REG WRITE_TIM7_INT           : 1; //19

        DEVICE_REG WRITE_TIM8_INT           : 1; //20
        DEVICE_REG WRITE_TIM9_INT           : 1; //21
        DEVICE_REG RX_STOP_DONE             : 1; //22
        DEVICE_REG TX_STOP_DONE             : 1; //23

        DEVICE_REG SHUT_DONE                : 1; //24
        DEVICE_REG WRITE_TXTIMEOUT          : 1; //25 
        DEVICE_REG LLE_STATE                : 6; //26-31 L
    };
    DEVICE_REG RegVal;
} TLLE_STAT;

// -------- TLLE_INTMASK : (Offset: 0x0c) LLE State Register --------
typedef union {
    struct {
        DEVICE_REG RX_DONE                  : 1; //0
        DEVICE_REG TX_DONE                  : 1; //1
        DEVICE_REG RX_HALF_DONE             : 1; //2  RX_BB_RX
        DEVICE_REG TX_HALF_DONE             : 1; //3  TX_BB_TX

        DEVICE_REG TIM0_P2_UP               : 1; //4  
        DEVICE_REG TIM1_P2_UP               : 1; //5 
        DEVICE_REG TIM2_P2_UP               : 1; //6  
        DEVICE_REG TIM3_P2_UP               : 1; //7 
        DEVICE_REG TIM0_UP                  : 1; //8  
        DEVICE_REG TIM1_UP                  : 1; //9
        DEVICE_REG TIM2_UP                  : 1; //10 
        DEVICE_REG TIM3_UP                  : 1; //11

        DEVICE_REG RF_OFF2ON_RX0            : 1; //12  tim0_up
        DEVICE_REG RF_OFF2ON_RX1            : 1; //13  tim1_up
        DEVICE_REG RF_OFF2ON_TX0            : 1; //14 tim2_up
        DEVICE_REG RF_OFF2ON_TX1            : 1; //15 tim3_up

        DEVICE_REG WRITE_TIM4_INT           : 1; //16
        DEVICE_REG WRITE_TIM5_INT           : 1; //17
        DEVICE_REG WRITE_TIM6_INT           : 1; //18
        DEVICE_REG WRITE_TIM7_INT           : 1; //19

        DEVICE_REG WRITE_TIM8_INT           : 1; //20
        DEVICE_REG WRITE_TIM9_INT           : 1; //21
        DEVICE_REG RX_STOP_DONE             : 1; //22
        DEVICE_REG TX_STOP_DONE             : 1; //23

        DEVICE_REG SHUT_DONE                : 1; //24
        DEVICE_REG WRITE_TXTIMEOUT          : 1; //25

        DEVICE_REG Reserved1                : 6; //26-31
   };
    DEVICE_REG RegVal;
} TLLE_INTMASK;

// -------- TLLE_TIME_CTRL : (Offset: 0x10) LLE Time Control Register --------
typedef union {
    struct {
        DEVICE_REG TIM0_CLEAR               : 1; //0   write 1 to clear timer
        DEVICE_REG TIM0_P2_CLEAR            : 1; //1   write 1 to clear timer
        DEVICE_REG TIM1_CLEAR               : 1; //2   write 1 to clear timer
        DEVICE_REG TIM1_P2_CLEAR            : 1; //3   write 1 to clear timer
        DEVICE_REG TIM2_CLEAR               : 1; //4   write 1 to clear timer
        DEVICE_REG TIM2_P2_CLEAR            : 1; //5   write 1 to clear timer
        DEVICE_REG TIM3_CLEAR               : 1; //6   write 1 to clear timer
        DEVICE_REG TIM3_P2_CLEAR            : 1; //7   write 1 to clear timer
        DEVICE_REG Reserved1                : 24; //8-31
    };
    DEVICE_REG RegVal;
} TLLE_TIME_CTRL;

// -------- TLLE_MODE_CFG : (Offset: 0x50) LLE Mode Configure Register --------
typedef union {
    struct {
        DEVICE_REG LLEMode                  : 16; //0-2
        DEVICE_REG Reserved3                : 16; //20-31
    };
    struct {
        DEVICE_REG Reserved0                : 3; //0-2
        DEVICE_REG ENABLE_BB                : 1;  //3
        DEVICE_REG LLEEDMA_EN               : 1;  //4
        DEVICE_REG AES_EN                   : 1;  //5
        DEVICE_REG PWRM_ON                  : 1;  //6
        DEVICE_REG CCM_SFT_RSTN             : 1;  //7
        DEVICE_REG XCVR_MODE                : 3;  //8-10
        DEVICE_REG Reserved1                : 5; //11-15
        DEVICE_REG SET_RX_MODE_EN           : 1;  //16
        DEVICE_REG SET_TX_MODE_EN           : 1;  //17
        DEVICE_REG SET_RX_MODE_EN1          : 1;  //18
        DEVICE_REG SET_TX_MODE_EN1          : 1;  //19
        DEVICE_REG Reserved2                : 12; //20-31
    };
    DEVICE_REG RegVal;
} TLLE_MODE_CFG;

// -------- TLLE_RF_RX_ON : (Offset: 0x54)  --------
typedef union {
    struct {
        DEVICE_REG RF_ON_VAL                : 16; //0-15 
        DEVICE_REG Reserved0                : 10; //16-25
        DEVICE_REG RF_SET                   : 2;  //26-27
        DEVICE_REG RF_ON_MODE_SET           : 3;  //28-30 
        DEVICE_REG RF_ON_SET                : 1;  //31
    };
    DEVICE_REG RegVal;
} TLLE_RF_RX_ON;

#define R32_LLE_INTMASK          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0x0C)))
#define R32_LLE_LLETMR4          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X60)))
#define R32_LLE_LLETMR5          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X64)))
#define R32_LLE_LLETMR6          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X68)))
#define R32_LLE_LLETMR7          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X6C)))
#define R32_LLE_LLETMR8          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X70)))
#define R32_LLE_LLETMR9          (*((volatile unsigned long  *)(DEVICE_BASE_LLE+0X74)))

typedef struct _DEVICE_LLE {
	TLLE_CMD       	     LLECMD; 	          //0x00 LLE Command Register
	TLLE_CFG      	     LLECFG; 	          //0x04 LLE Task config Register
	TLLE_STAT    	     LLESTAT; 	          //0x08 LLE State Register
	TLLE_INTMASK    	 LLEINTMASK; 	      //0x0c LLE Interrupt MAsk register
	TLLE_TIME_CTRL    	 LLETMRMOD; 	      //0x10 LLE Time Control Register
	DEVICE_REG    	     LLETMR0COUNTER; 	  //0x14
	DEVICE_REG           Reserved0;
	DEVICE_REG    	     LLETMR0P2COUNTER; 	  //0x1c
	DEVICE_REG           Reserved1;
	DEVICE_REG    	     LLETMR1COUNTER; 	  //0x24
	DEVICE_REG           Reserved2;
	DEVICE_REG    	     LLETMR1P2COUNTER;    //0x2C
	DEVICE_REG           Reserved3;
	DEVICE_REG    	     LLETMR2COUNTER; 	  //0x34
	DEVICE_REG           Reserved4;
	DEVICE_REG    	     LLETMR2P2COUNTER;	  //0x3C
	DEVICE_REG           Reserved5;
	DEVICE_REG    	     LLETMR3COUNTER; 	  //0x44
	DEVICE_REG           Reserved6;
	DEVICE_REG    	     LLETMR3P2COUNTER;    //0x4C
	TLLE_MODE_CFG  	     LLEMODECFG;          //0x50
	TLLE_RF_RX_ON        RF_RX_ON;            //0x54
    DEVICE_REG           Reserved8;
    DEVICE_REG           Reserved9;
    DEVICE_REG           LLETMR4COUNTER;      //0x60
    DEVICE_REG           LLETMR5COUNTER;
    DEVICE_REG           LLETMR6COUNTER;
    DEVICE_REG           LLETMR7COUNTER;
    DEVICE_REG           LLETMR8COUNTER;      //0x70
    DEVICE_REG           LLETMR9COUNTER;      //0x74
    DEVICE_REG           LLE_TX_DMA;
    DEVICE_REG           LLE_RX_DMA;
} DEVICE_LLE, *PDEVICE_LLE;
extern PDEVICE_LLE gptrLLEReg;

#endif //_LLE_REG_H_
