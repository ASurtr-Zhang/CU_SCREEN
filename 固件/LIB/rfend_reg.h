/********************************** (C) COPYRIGHT *******************************
* File Name          : rfend_reg.h
* Author             : WCH
* Version            : V1.10
* Date               : 2018/12/10
* Description        : 
*******************************************************************************/



/******************************************************************************/

#ifndef _RFEND_REG_H_
#define _RFEND_REG_H_


#define DEVICE_BASE_RFEND        (0x4000D000) // (RFEND) Base Address
#ifndef DEVICE_REG
typedef volatile unsigned int DEVICE_REG;// Hardware register definition
#define DEVICE_CAST(a) (a)
#endif

#pragma anon_unions

// -------- Calibration control register : (Offset: 0x04) --------
typedef union {
    struct {
        DEVICE_REG CTUNE_EN_RFPLL        : 1; //0
        DEVICE_REG Reserved0             : 3; //1-3
        DEVICE_REG GAINCAL_EN_RFPLL      : 1; //4
        DEVICE_REG Reserved1             : 3; //5-7
        DEVICE_REG FTUNE_EN_RFPLL        : 1; //8
        DEVICE_REG Reserved2             : 3; //9-11
        DEVICE_REG CAL_EN_FILTER         : 1; //12
        DEVICE_REG Reserved3             : 3; //13-15
        DEVICE_REG CAL_EN_RXADC          : 1; //16
        DEVICE_REG Reserved4             :15; //17-31
    };
    DEVICE_REG RegVal;
} TRFEND_CALICR;

// -------- power down control register : (Offset: 0x08) --------
typedef union {
    struct {
        DEVICE_REG Reserved0             : 3; //0-2
        DEVICE_REG PD_RFDETECTOR         : 1; //3
        DEVICE_REG PD_LNAMIXER           : 1; //4
        DEVICE_REG PD_FILTER             : 1; //5
        DEVICE_REG PD_PGA                : 1; //6
        DEVICE_REG PD_RXADC              : 1; //7
        DEVICE_REG PD_RFPLL              : 1; //8
        DEVICE_REG EX_RXBUF_RFPLL        : 1; //9
        DEVICE_REG EX_TXBUF_RFPLL        : 1; //10
        DEVICE_REG PD_PA                 : 1; //11
        DEVICE_REG PD_TXADC              : 1; //12
        DEVICE_REG Reserved1             : 3; //13-15
        DEVICE_REG EN_CLK32M_RXADC       : 1; //16
        DEVICE_REG EN_CLK32M_RFPLL       : 1; //17
        DEVICE_REG Reserved2             : 3; //18-20
        DEVICE_REG EN_CLK8M_FILTER       : 1; //21
        DEVICE_REG START_RX_ADC_SPI      : 1; //22
        DEVICE_REG Reserved3             : 9; //23-31
    };
    DEVICE_REG RegVal;
} TRFEND_PDCR;

// -------- reset function control register : (Offset: 0x0C) --------
typedef union {
    struct {
        DEVICE_REG RSTB_CLKGEN            : 1; //0
        DEVICE_REG Reserved0                    : 3; //1-3
        DEVICE_REG RSTB_FILTER              : 1; //4
        DEVICE_REG Reserved1                    : 3; //5-7
        DEVICE_REG RSTB_RXADC               : 1; //8
        DEVICE_REG Reserved2                  : 3; //9-11
        DEVICE_REG RSTB_RFPLL             : 1; //12
        DEVICE_REG Reserved3             : 19; //13-31
    };
    DEVICE_REG RegVal;
} TRFEND_RSTCR;

// -------- debug mode xcvr control register : (Offset: 0x10) --------
typedef union {
    struct {
        DEVICE_REG LNA_GAIN_SPI           : 3; //0-2
        DEVICE_REG FILTER_GAIN_SPI        : 2; //3-4
        DEVICE_REG PGA_GAIN_SPI             : 3; //5-7
        DEVICE_REG PA_GAIN_SPI              : 6; //8-13
        DEVICE_REG Reserved0                : 1; //14
        DEVICE_REG EXT_GAIN_MODE            : 1; //15
        DEVICE_REG XCVR_MODE_SPI          : 3; //16-18
        DEVICE_REG RXBTX_SPI              : 1; //19
        DEVICE_REG ZIGBEE_SPI             : 1; //20
        DEVICE_REG Reserved1              : 3; //21-23
        DEVICE_REG CHANNEL_NUMBER_SPI       : 6; //24-29
        DEVICE_REG Reserved2                : 2; //30-31
    };
    DEVICE_REG RegVal;
} TRFEND_DMCR;

// -------- RF PLL control register 1 : (Offset: 0x28) --------
typedef union {
    struct {
        DEVICE_REG PD_CP                            : 1; //0
        DEVICE_REG PD_VCO                           : 1; //1
        DEVICE_REG PD_DIG                           : 1; //2
        DEVICE_REG PD_DIV                           : 1; //3
        DEVICE_REG PD_PFD                           : 1; //4
        DEVICE_REG PD_REF                           : 1; //5
        DEVICE_REG PD_SIGMA                         : 1; //6
        DEVICE_REG CURVE_DELTA_SIGN_CON             : 1; //7
        DEVICE_REG BW_4M                            : 1; //8
        DEVICE_REG Reserved0                        : 2; //9-10
        DEVICE_REG DISEN_VCOFILTER                  : 1; //11
        DEVICE_REG GAINCAL_EXTERNAL_SEL             : 1; //12
        DEVICE_REG Reserved1                        : 19; //13-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR1;

// -------- RF PLL control register2  : (Offset: 0x2C) --------
typedef union {
    struct {
        DEVICE_REG CHANNEL_SIGN                     : 1; //0
        DEVICE_REG EXT_NK_SEL                       : 1; //1
        DEVICE_REG EXT_GFILTER_SEL                  : 1; //2
        DEVICE_REG AUTO_GAINCAL_EN                  : 1; //3
        DEVICE_REG BCURVE_EXTERNAL_SEL              : 1; //4
        DEVICE_REG Reserved0                        : 7; //5-11
        DEVICE_REG COMP_VH_CTRL                     : 2; //12-13
        DEVICE_REG Reserved1                        : 2; //14-15
        DEVICE_REG COMP_VL_CTRL                     : 2; //16-17
        DEVICE_REG TX_STATE_CON                     : 2; //18-19
        DEVICE_REG VCOIN_HIGH_RANGE                 : 3; //20-22
        DEVICE_REG Reserved3                        : 1; //23
        DEVICE_REG VCOIN_LOW_RANGE                  : 3; //24-26
        DEVICE_REG Reserved4                        : 5; //27-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR2;

// -------- RF PLL control register 3 : (Offset: 0x30) --------
typedef union {
    struct {
        DEVICE_REG Reserved0                    : 4; //0-3
        DEVICE_REG DT_UP                        : 2; //4-5
        DEVICE_REG Reserved1                    : 3; //6-8
        DEVICE_REG C1_LOOP                      : 2; //9-10
        DEVICE_REG Reserved2                    : 2; //11-12
        DEVICE_REG C2_LOOP                      : 2; //13-14
        DEVICE_REG Reserved3                    : 2; //15-16
        DEVICE_REG C3_LOOP                      : 2; //17-18
        DEVICE_REG Reserved4                    : 2; //19-20
        DEVICE_REG R2_LOOP_FILTER               : 2; //21-22
        DEVICE_REG Reserved5                    : 2; //23-24
        DEVICE_REG R3_LOOP_FILTER               : 2; //25-26
        DEVICE_REG Reserved6                    : 1; //27
        DEVICE_REG CP_BIAS                      : 3; //28-30
        DEVICE_REG Reserved7                    : 1; //31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR3;

// -------- RF PLL control register 4 : (Offset: 0x34) --------
typedef union {
    struct {
        DEVICE_REG BUF_VCO                      : 3; //0-2
        DEVICE_REG Reserved0                    : 1; //3
        DEVICE_REG DAC_BW                       : 1; //4
        DEVICE_REG VCO_KMOD                     : 2; //5-6
        DEVICE_REG MOD_CHOICE                   : 1; //7
        DEVICE_REG INDEX_SEL                    : 2; //8-9
        DEVICE_REG BT_TYPE                      : 2; //10-11
        DEVICE_REG Reserved1                    : 20; //12-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR4;

// -------- RF PLL control register 5 : (Offset: 0x38) --------
typedef union {
    struct {
        DEVICE_REG BCURVE_EXT                 : 6; //0-5
        DEVICE_REG Reserved0                    : 2; //6-7
        DEVICE_REG BCURVE_TUNE              : 9; //8-16
        DEVICE_REG Reserved1                    : 2; //17-18
        DEVICE_REG DACREF_TUNE              : 5; //19-23
        DEVICE_REG EXT_DACREF                   : 7; //24-30
        DEVICE_REG GFILTER_MODE             : 1; //31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR5;

// -------- RF PLL control register 6 : (Offset: 0x3C) --------
typedef union {
    struct {
        DEVICE_REG FTUNE_DIVIDER          : 10; //0-9
        DEVICE_REG Reserved0                    : 2; //10-11
        DEVICE_REG IBVCO                            : 4; //12-15
        DEVICE_REG DACB_SDM                     : 1; //16
        DEVICE_REG Reserved1                    : 7; //17-23
        DEVICE_REG DELAY_CON                    : 3; //24-26
        DEVICE_REG CURVE_LOCK                   : 1; //27
        DEVICE_REG DACREF_MODE              : 1; //28
        DEVICE_REG DELAY_SEL                    : 3; //29-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR6;

// -------- RF PLL control register 8 : (Offset: 0x44) --------
typedef union {
    struct {
        DEVICE_REG EXT_K                          : 18; //0-17
        DEVICE_REG Reserved0                  : 2; //18-19
        DEVICE_REG EXT_N                          : 5; //20-24
        DEVICE_REG Reserved1                    : 7; //25-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLCR8;

// -------- RF FE control register1  : (Offset: 0x48) --------
typedef union {
    struct {
        DEVICE_REG BIAS_LNA                     : 4; //0-3
        DEVICE_REG Reserved0                    : 4; //4-7
        DEVICE_REG BIAS_LODC                    : 1; //8
        DEVICE_REG Reserved1                    : 7; //9-15
        DEVICE_REG SC_CGS_LNA                   : 3; //16-18
        DEVICE_REG Reserved2                    : 1; //19
        DEVICE_REG SEL_COS                      : 1; //20
        DEVICE_REG Reserved3                    : 3; //21-23
        DEVICE_REG BIAS_GM_RFE                  : 3; //24-26
        DEVICE_REG Reserved4                    : 1; //27
        DEVICE_REG BIAS_TIA_RFE                 : 3; //28-30
        DEVICE_REG PA_DUTYCY                    : 1; //31
    };
    DEVICE_REG RegVal;
} TRFEND_RFFECR1;

// -------- RF FE control register2  : (Offset: 0x4C) --------
typedef union {
    struct {
            DEVICE_REG SC_PI1_LNA                   : 3; //0-2
            DEVICE_REG Reserved0                    : 1; //3
            DEVICE_REG SC_PI2_LNA                   : 3; //4-6
            DEVICE_REG Reserved3                    : 9; //7-15
            DEVICE_REG OVF_LEVEL                    : 2; //16-17
            DEVICE_REG Reserved5                    : 14; //18-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFFECR2;

// -------- RX filter control register  : (Offset: 0x50) --------
typedef union {
    struct {
            DEVICE_REG EXTUNE                         : 5; //0-4
            DEVICE_REG Reserved0                    : 3; //5-7
            DEVICE_REG TUNE_OFFSET                  : 3; //8-10
            DEVICE_REG Reserved1                    : 1; //11
            DEVICE_REG IBCTRL_FILTER            : 4; //12-15
            DEVICE_REG TUNE_SELECT_FILTER     : 1; //16
            DEVICE_REG Reserved2                    : 3; //17-19
            DEVICE_REG SW_PHASE_Q_FILTER      : 1; //20
            DEVICE_REG SW_PHASE_I_FILTER      : 1; //21
            // DEVICE_REG EN_GMI_FILTER         : 1; //22
            DEVICE_REG Reserved3                    : 6; //22-27
            DEVICE_REG SIGN_FILTER              : 1; //28
            DEVICE_REG Reserved4                            : 3; //29-31
    };
    DEVICE_REG RegVal;
} TRFEND_RXFCR;

// -------- PGA control register  : (Offset: 0x54) --------
typedef union {
    struct {
            DEVICE_REG IBCTRL_PGA                   : 4; //0-3
            // DEVICE_REG DC_REF                            : 3; //4-6
            // DEVICE_REG PD_QCH                        : 1; //7
            DEVICE_REG Reserved0                    : 4; //4-7
            DEVICE_REG SWCAP                        : 3; //8-10
            // DEVICE_REG Reserved1                 : 1; //11
            // DEVICE_REG EN_GMI_PGA                    : 1; //12
            DEVICE_REG Reserved2                    : 5; //11-15
            DEVICE_REG EN_BW                        : 1; //16
            DEVICE_REG Reserved3                    : 15; //17-31
    };
    DEVICE_REG RegVal;
} TRFEND_PGACR;

// -------- RX ADC control register  : (Offset: 0x58) --------
typedef union {
    struct {
            // DEVICE_REG CTRL_RXADC                  : 4; //0-3
            // DEVICE_REG AD_DLY_RXADC              : 3; //4-6
            DEVICE_REG Reserved0                    : 7; //0-6
            DEVICE_REG DA_DLY_RXADC                 : 4; //7-10
            DEVICE_REG Reserved1                    : 5; //11-15
            DEVICE_REG DUTY_SEL_RXADC               : 1; //16
            DEVICE_REG Reserved2                    : 4; //17-20
            // DEVICE_REG IB_SEL_RXADC                  : 1; //20
            DEVICE_REG ALWAYSON                     : 1; //21
            DEVICE_REG Reserved3                    : 10; //22-31
            // DEVICE_REG PS_REG_ABB                    : 4; //28-31
    };
    DEVICE_REG RegVal;
} TRFEND_RXADCCR;

// -------- module test control register  : (Offset: 0x5C) --------
typedef union {
    struct {
            // DEVICE_REG TEST_EN_RXADC             : 1; //0
            DEVICE_REG Reserved0                : 1; //0
            DEVICE_REG TEST_EN_PGA              : 1; //1
            DEVICE_REG TEST_EN_FILTER           : 1; //2
            // DEVICE_REG TEST_EN_MIXER         : 1; //3
            // DEVICE_REG EN_TEST_OUT               : 1; //4
            // DEVICE_REG Reserved1             : 5; //5-7
            // DEVICE_REG TEST_SEL_ABB              : 2; //8-9
            // DEVICE_REG ANALOG_TEST_SEL           : 1; //10
            // DEVICE_REG VC_PLL_TEST_SEL           : 1; //11
            // DEVICE_REG CLK_SEL_RFE               : 1; //12
            DEVICE_REG Reserved1                : 13; //3-15
            DEVICE_REG SC_CGS_PA                : 3; //16-18
            DEVICE_REG Reserved2                : 1; //19
            DEVICE_REG SC_PI1_PA                : 3; //20-22
            DEVICE_REG Reserved3                : 1; //23
            DEVICE_REG SC_PI2_PA                : 3; //24-26
            DEVICE_REG Reserved4                : 5; //27-31
            // DEVICE_REG SC_XFMR_PA                : 3; //28-30
            // DEVICE_REG Reserved5             : 1; //31
    };
    DEVICE_REG RegVal;
} TRFEND_MODTCR;

// -------- RX ADC status register      : (Offset: 0x8C) --------
typedef union {
    struct {
            DEVICE_REG CAL_ICH                      : 4; //0-3
            // DEVICE_REG CAL_QCH                       : 4; //4-7
            DEVICE_REG Reserved0                    : 4; //4-7
            DEVICE_REG FLAG_ICH                     : 1; //8
            // DEVICE_REG FLAG_QCH                      : 1; //9
            DEVICE_REG Reserved1                    : 23; //9-31
    };
    DEVICE_REG RegVal;
} TRFEND_RXADCSR;

// -------- RF PLL status register1      : (Offset: 0x90) --------
typedef union {
    struct {
            DEVICE_REG BDATA_SPI                        : 6; //0-5
            DEVICE_REG Reserved0                      : 2; //6-7
            DEVICE_REG CURVE_SPI                          : 6; //8-13
            DEVICE_REG Reserved1                          : 2; //14-15
            DEVICE_REG DACREF_SPI                         : 7; //16-22
            DEVICE_REG Reserved2                          : 1; //23
            DEVICE_REG LOCK_DETECT                : 1; //24
            DEVICE_REG CTUNE_DONE                     : 1; //25
            DEVICE_REG GAINCAL_DONE               : 1; //26
            DEVICE_REG Reserved3                    : 5; //27-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLSR1;

// -------- RF PLL status register2      : (Offset: 0x94) --------
typedef union {
    struct {
            DEVICE_REG CURVE_NO                         : 5; //0-4
            DEVICE_REG FINAL_DELTA                : 5; //5-9
            DEVICE_REG DACREF_CENTER                  : 7; //10-16
            DEVICE_REG Reserved0                          : 15; //17-31
    };
    DEVICE_REG RegVal;
} TRFEND_RFPLLSR2;

// -------- RX filter status register   : (Offset: 0x9C) --------
typedef union {
    struct {
            DEVICE_REG TUNE_FILTER                  : 5; //0-4
            DEVICE_REG Reserved0                      : 3; //5-7
            DEVICE_REG DONE_FILTER                : 1; //8
            DEVICE_REG Reserved1                          : 23; //9-31
    };
    DEVICE_REG RegVal;
} TRFEND_RXFSR;



typedef struct _DEVICE_RFEND {
    DEVICE_REG          Reserved0;              // 0x00 Reserved
    TRFEND_CALICR       RFEND_CALICR;           // 0x04 Counter Match Register
    TRFEND_PDCR         RFEND_PDCR;             // 0x08 Counter Load Register
    TRFEND_RSTCR        RFEND_RSTCR;            // 0x0c reset function control register
    TRFEND_DMCR         RFEND_DMCR;             // 0x10 debug mode xcvr control register
    DEVICE_REG          Reserved1[5];           // 0x14-0x24 Reserved
    TRFEND_RFPLLCR1     RFEND_RFPLLCR1;         // 0x28 RF PLL control register 1
    TRFEND_RFPLLCR2     RFEND_RFPLLCR2;         // 0x2C RF PLL control register2
    TRFEND_RFPLLCR3     RFEND_RFPLLCR3;         // 0x30 RF PLL control register3
    TRFEND_RFPLLCR4     RFEND_RFPLLCR4;         // 0x34 RF PLL control register4
    TRFEND_RFPLLCR5     RFEND_RFPLLCR5;         // 0x38 RF PLL control register5
    TRFEND_RFPLLCR6     RFEND_RFPLLCR6;         // 0x3C RF PLL control register6
    DEVICE_REG          Reserved2;              // 0x40 Reserved
    TRFEND_RFPLLCR8     RFEND_RFPLLCR8;         // 0x44 RF PLL control register8
    TRFEND_RFFECR1      RFEND_RFFECR1;          // 0x48 RF FE control register1
    TRFEND_RFFECR2      RFEND_RFFECR2;          // 0x4c RF FE control register2
    TRFEND_RXFCR        RFEND_RXFCR;            // 0x50 RX filter control register
    TRFEND_PGACR        RFEND_PGACR;            // 0x54 PGA control register
    TRFEND_RXADCCR      RFEND_RXADCCR;          // 0x58 RX ADC control register
    TRFEND_MODTCR       RFEND_MODTCR;           // 0x5c module test control register
    DEVICE_REG          Reserved3[11];          // 0x60-0x80 Reserved
    TRFEND_RXADCSR      RFEND_RXADCSR;          // 0x8C RX ADC status register
    TRFEND_RFPLLSR1     RFEND_RFPLLSR1;         // 0x90 RF PLL status register1
    TRFEND_RFPLLSR2     RFEND_RFPLLSR2;         // 0x94 RF PLL status register2
    DEVICE_REG          Reserved4;              // 0x98 Reserved
    TRFEND_RXFSR        RFEND_RXFSR;            // 0x9C RX filter status register
    DEVICE_REG          CURVEDELTA[13];   // 0xA0 -0xC4  curve , 0xC8-0xD0 dacref, delta register

} DEVICE_RFEND, *PDEVICE_RFEND;
#endif //_RFEND_REG_H_

