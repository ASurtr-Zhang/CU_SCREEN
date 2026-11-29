/********************************** (C) COPYRIGHT *******************************
* File Name          : rfend.c
* Author             : wch
* Version            : V1.10
* Date               : 2018/12/10
* Description        : 
*******************************************************************************/

/******************************************************************************/

/***************************************************
 * Includes
 */
#include "ip_core.h"

/***************************************************
 * Global variables
 */
PDEVICE_RFEND gptrRFENDReg; 

uint8_t nCO2401=0, nGA2401=0;
uint8_t nCO2440, nGA2440;
uint8_t nCO2480, nGA2480;

uint32_t ftuneFlag;


#define  FTUNE_FLAG_VALID  0x12345678

#define FRE_OFFSET        0


// 2402- 2480
#define  PLL_CTUNE_F1     (2401-FRE_OFFSET)
#define  PLL_CTUNE_F2     (2442-FRE_OFFSET)
#define  PLL_CTUNE_F3     (2483-FRE_OFFSET)


/*
 * @fn		RFEND_DevInit
 *
 * @brief	RFEND initialize
 * 
 * @param	none
 *
 * @return 	none
 */
void RFEND_DevInit(void)
{
    // RF transceiver initial setting
    gptrRFENDReg->RFEND_RFPLLCR1.RegVal = 0x00000480;
    // TX
    gptrRFENDReg->RFEND_RFPLLCR6.DELAY_CON = 2; // REG-3ch'[26:24]
    gptrRFENDReg->RFEND_RFPLLCR6.DELAY_SEL = 2; // REG-3ch'[31:29]

    gptrRFENDReg->RFEND_RFPLLCR5.DACREF_TUNE = 2;
//    gptrRFENDReg->RFEND_RFPLLCR6.IBVCO = 8;

    gptrRFENDReg->RFEND_RFFECR1.SC_CGS_LNA = 0; // REG-48h'[18:16]
    gptrRFENDReg->RFEND_RFFECR2.SC_PI1_LNA = 0; // REG-4ch'[2:0]

    gptrRFENDReg->RFEND_MODTCR.SC_CGS_PA = 0;  // REG-5ch'[18:16]
    gptrRFENDReg->RFEND_MODTCR.SC_PI1_PA = 0;  // REG-5ch'[22:20]
    gptrRFENDReg->RFEND_MODTCR.SC_PI2_PA = 7;  // REG-5ch'[26:24]
}

void RFEND_RXFilter(void)
{
	uint8_t tune;

    // RX filter
	gptrRFENDReg->RFEND_RXFCR.TUNE_SELECT_FILTER = 0;
	gptrRFENDReg->RFEND_PDCR.EN_CLK8M_FILTER = 1;
	gptrRFENDReg->RFEND_RSTCR.RSTB_FILTER = 1;
	gptrRFENDReg->RFEND_RSTCR.RSTB_FILTER = 0;
	__nop();__nop();__nop();__nop();
	gptrRFENDReg->RFEND_RSTCR.RSTB_FILTER = 1;
	gptrRFENDReg->RFEND_CALICR.CAL_EN_FILTER = 1;
	gptrLLEReg->LLETMR9COUNTER = 100;
	while( gptrLLEReg->LLETMR9COUNTER && gptrRFENDReg->RFEND_RXFSR.DONE_FILTER == 0 );
	__nop();__nop();__nop();__nop();__nop();__nop();__nop();__nop();
	tune = gptrRFENDReg->RFEND_RXFSR.TUNE_FILTER;
	gptrRFENDReg->RFEND_RXFCR.TUNE_SELECT_FILTER = 1;
	gptrRFENDReg->RFEND_RXFCR.EXTUNE = tune;
	gptrRFENDReg->RFEND_PDCR.EN_CLK8M_FILTER = 0;
}

void RFEND_RXAdc(void)
{
    gptrRFENDReg->RFEND_RXADCCR.DUTY_SEL_RXADC  = 0;
    gptrRFENDReg->RFEND_PDCR.EN_CLK32M_RXADC = 1;
    gptrRFENDReg->RFEND_RSTCR.RSTB_RXADC = 0;
    gptrRFENDReg->RFEND_CALICR.CAL_EN_RXADC = 0;
    gptrRFENDReg->RFEND_RSTCR.RSTB_RXADC = 1;
    gptrRFENDReg->RFEND_CALICR.CAL_EN_RXADC = 1;
}

uint8_t RFEND_TXCtuneSet( uint8_t *pParm )
{
    if( !pParm ) return 1;
    if( pParm[0] != 6 ) return 1;
    nCO2401 = pParm[1];
    nGA2401 = pParm[2];
    nCO2440 = pParm[3];
    nGA2440 = pParm[4];
    nCO2480 = pParm[5];
    nGA2480 = pParm[6];
    if( nCO2401 !=0 && nGA2401 != 0 ){
        ftuneFlag = FTUNE_FLAG_VALID;
    }
    else{
        ftuneFlag = 0;
    }
    return 0;
}

uint8_t RFEND_TXCtuneGet( uint8_t *pParm )
{
    if( !pParm ) return 1;
    pParm[0] = 6;
    pParm[1] = nCO2401;
    pParm[2] = nGA2401;
    pParm[3] = nCO2440;
    pParm[4] = nGA2440;
    pParm[5] = nCO2480;
    pParm[6] = nGA2480;
    return 0;
}

__HIGH_CODE
void RFEND_WaitTune( void )
{
    gptrLLEReg->LLETMR9COUNTER = 4*1000*2;
    do{
        if( gptrRFENDReg->RFEND_RFPLLSR1.GAINCAL_DONE && gptrRFENDReg->RFEND_RFPLLSR1.CTUNE_DONE ){
          break;
        }
    }while(gptrLLEReg->LLETMR9COUNTER);
}

void RFEND_TXCtune(void)
{
	gptrRFENDReg->RFEND_CALICR.FTUNE_EN_RFPLL = 0;
	gptrRFENDReg->RFEND_RFPLLCR1.GAINCAL_EXTERNAL_SEL = 0;
	gptrRFENDReg->RFEND_RFPLLCR2.BCURVE_EXTERNAL_SEL = 0;
	gptrRFENDReg->RFEND_PDCR.EN_CLK32M_RFPLL = 1;
	gptrRFENDReg->RFEND_CALICR.GAINCAL_EN_RFPLL = 1;			// Enable Gain calibration
    if( ftuneFlag != FTUNE_FLAG_VALID )
    {
        for( int i=0;i<40;i++) ;
        ///////////////////////////////////////////////////////////////////
        // 1. Coarse tune and gain calibration for 2401MHz
        ///////////////////////////////////////////////////////////////////
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 0;        // Turn off coarse tune Reg01h<0>=0
        gptrRFENDReg->RFEND_RFPLLCR5.BCURVE_TUNE = (PLL_CTUNE_F1/2)-(PLL_CTUNE_F1/256)-1000;      // Set Reg0E<16:8> bcurve_tune=0 1100 0000
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 1;        // Turn on coarse tune Reg01h<0>=1
        // Check reg24h<26:25> = 11
        RFEND_WaitTune();
        nCO2401 = gptrRFENDReg->RFEND_RFPLLSR1.BDATA_SPI;     // Read Reg24h bdata_spi<5:0>
        nGA2401 = gptrRFENDReg->RFEND_RFPLLSR2.DACREF_CENTER; // Read 24h dacref_center<14:8>

        ///////////////////////////////////////////////////////////////////
        // 2. Coarse tune and gain calibration for 2480MHz
        ///////////////////////////////////////////////////////////////////
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 0;        // Turn off coarse tune Reg01h<0>=0
        gptrRFENDReg->RFEND_RFPLLCR5.BCURVE_TUNE = (PLL_CTUNE_F3/2)-(PLL_CTUNE_F3/256)-1000;      // Set Reg0E<16:8> bcurve_tune=0 1110 0111
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 1;        // Turn on coarse tune Reg01h<0>=1
        // Check reg24h<26:25> = 11
        RFEND_WaitTune();
        nCO2480 = gptrRFENDReg->RFEND_RFPLLSR1.BDATA_SPI;     // Read Reg24h bdata_spi<5:0>
        nGA2480 = gptrRFENDReg->RFEND_RFPLLSR2.DACREF_CENTER; // Read 24h dacref_center<14:8>

        ///////////////////////////////////////////////////////////////////
        // 3. Coarse tune and gain calibration for 2440MHz
        ///////////////////////////////////////////////////////////////////
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 0;        // Turn off coarse tune Reg01h<0>=0
        gptrRFENDReg->RFEND_RFPLLCR5.BCURVE_TUNE = (PLL_CTUNE_F2/2)-(PLL_CTUNE_F2/256)-1000;      // Set Reg0E<16:8> bcurve_tune=0 1101 0011
        gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL = 1;        // Turn on coarse tune Reg01h<0>=1
        // Check reg24h<26:25> = 11
        RFEND_WaitTune();
        nCO2440 = gptrRFENDReg->RFEND_RFPLLSR1.BDATA_SPI;     // Read Reg24h bdata_spi<5:0> curve_center
        nGA2440 = gptrRFENDReg->RFEND_RFPLLSR2.DACREF_CENTER; // Read 24h dacref_center<14:8> dacref_center
    }
    else
    {
        ftuneFlag = 0;
    }

	/* 4. Calculate the curve delta */
	gptrRFENDReg->CURVEDELTA[0] = (((nCO2401-nCO2440)*(39-0))/39)|
	        (((nCO2401-nCO2440)*(39-1))/39)<<4 |
	        (((nCO2401-nCO2440)*(39-2))/39)<<8 |
	        (((nCO2401-nCO2440)*(39-3))/39)<<12 |
	        (((nCO2401-nCO2440)*(39-4))/39)<<16 |
	        (((nCO2401-nCO2440)*(39-5))/39)<<20 |
	        (((nCO2401-nCO2440)*(39-6))/39)<<24 |
	        (((nCO2401-nCO2440)*(39-7))/39)<<28;

	gptrRFENDReg->CURVEDELTA[1] = (((nCO2401-nCO2440)*(39-8))/39)|
            (((nCO2401-nCO2440)*(39-9))/39)<<4 |
            (((nCO2401-nCO2440)*(39-10))/39)<<8 |
            (((nCO2401-nCO2440)*(39-11))/39)<<12 |
            (((nCO2401-nCO2440)*(39-12))/39)<<16 |
            (((nCO2401-nCO2440)*(39-13))/39)<<20 |
            (((nCO2401-nCO2440)*(39-14))/39)<<24 |
            (((nCO2401-nCO2440)*(39-15))/39)<<28;

	gptrRFENDReg->CURVEDELTA[2] = (((nCO2401-nCO2440)*(39-16))/39)|
            (((nCO2401-nCO2440)*(39-17))/39)<<4 |
            (((nCO2401-nCO2440)*(39-18))/39)<<8 |
            (((nCO2401-nCO2440)*(39-19))/39)<<12 |
            (((nCO2401-nCO2440)*(39-20))/39)<<16 |
            (((nCO2401-nCO2440)*(39-21))/39)<<20 |
            (((nCO2401-nCO2440)*(39-22))/39)<<24 |
            (((nCO2401-nCO2440)*(39-23))/39)<<28;

	gptrRFENDReg->CURVEDELTA[3] = (((nCO2401-nCO2440)*(39-24))/39)|
            (((nCO2401-nCO2440)*(39-25))/39)<<4 |
            (((nCO2401-nCO2440)*(39-26))/39)<<8 |
            (((nCO2401-nCO2440)*(39-27))/39)<<12 |
            (((nCO2401-nCO2440)*(39-28))/39)<<16 |
            (((nCO2401-nCO2440)*(39-29))/39)<<20 |
            (((nCO2401-nCO2440)*(39-30))/39)<<24 |
            (((nCO2401-nCO2440)*(39-31))/39)<<28;

	gptrRFENDReg->CURVEDELTA[4] = (((nCO2401-nCO2440)*(39-32))/39)|
            (((nCO2401-nCO2440)*(39-33))/39)<<4 |
            (((nCO2401-nCO2440)*(39-34))/39)<<8 |
            (((nCO2401-nCO2440)*(39-35))/39)<<12 |
            (((nCO2401-nCO2440)*(39-36))/39)<<16 |
            (((nCO2401-nCO2440)*(39-37))/39)<<20 |
            (((nCO2401-nCO2440)*(39-38))/39)<<24 |
            (((nCO2401-nCO2440)*(39-39))/39)<<28;


	gptrRFENDReg->CURVEDELTA[5] = (((nCO2440-nCO2480)*(40-39))/40)|
	        (((nCO2440-nCO2480)*(41-39))/40)<<4 |
	        (((nCO2440-nCO2480)*(42-39))/40)<<8 |
            (((nCO2440-nCO2480)*(43-39))/40)<<12 |
            (((nCO2440-nCO2480)*(44-39))/40)<<16 |
            (((nCO2440-nCO2480)*(45-39))/40)<<20 |
            (((nCO2440-nCO2480)*(46-39))/40)<<24 |
            (((nCO2440-nCO2480)*(47-39))/40)<<28 ;

	gptrRFENDReg->CURVEDELTA[6] = (((nCO2440-nCO2480)*(48-39))/40)|
            (((nCO2440-nCO2480)*(49-39))/40)<<4 |
            (((nCO2440-nCO2480)*(50-39))/40)<<8 |
            (((nCO2440-nCO2480)*(51-39))/40)<<12 |
            (((nCO2440-nCO2480)*(52-39))/40)<<16 |
            (((nCO2440-nCO2480)*(53-39))/40)<<20 |
            (((nCO2440-nCO2480)*(54-39))/40)<<24 |
            (((nCO2440-nCO2480)*(55-39))/40)<<28 ;

	gptrRFENDReg->CURVEDELTA[7] = (((nCO2440-nCO2480)*(56-39))/40)|
            (((nCO2440-nCO2480)*(57-39))/40)<<4 |
            (((nCO2440-nCO2480)*(58-39))/40)<<8 |
            (((nCO2440-nCO2480)*(59-39))/40)<<12 |
            (((nCO2440-nCO2480)*(60-39))/40)<<16 |
            (((nCO2440-nCO2480)*(61-39))/40)<<20 |
            (((nCO2440-nCO2480)*(62-39))/40)<<24 |
            (((nCO2440-nCO2480)*(63-39))/40)<<28 ;

	gptrRFENDReg->CURVEDELTA[8] = (((nCO2440-nCO2480)*(64-39))/40)|
            (((nCO2440-nCO2480)*(65-39))/40)<<4 |
            (((nCO2440-nCO2480)*(66-39))/40)<<8 |
            (((nCO2440-nCO2480)*(67-39))/40)<<12 |
            (((nCO2440-nCO2480)*(68-39))/40)<<16 |
            (((nCO2440-nCO2480)*(69-39))/40)<<20 |
            (((nCO2440-nCO2480)*(70-39))/40)<<24 |
            (((nCO2440-nCO2480)*(71-39))/40)<<28 ;


	gptrRFENDReg->CURVEDELTA[9] = (((nCO2440-nCO2480)*(72-39))/40)|
            (((nCO2440-nCO2480)*(73-39))/40)<<4 |
            (((nCO2440-nCO2480)*(74-39))/40)<<8 |
            (((nCO2440-nCO2480)*(75-39))/40)<<12 |
            (((nCO2440-nCO2480)*(76-39))/40)<<16 |
            (((nCO2440-nCO2480)*(77-39))/40)<<20 |
            (((nCO2440-nCO2480)*(78-39))/40)<<24 |
            (((nCO2440-nCO2480)*(79-39))/40)<<28 ;

	gptrRFENDReg->CURVEDELTA[10] = (((nCO2440-nCO2480)*(80-39))/40) |
	        (((nCO2440-nCO2480)*(81-39))/40)<<4;
  
	/* 5. Calculate the gain delta */
	gptrRFENDReg->CURVEDELTA[10] |=
	        (((nGA2440-nGA2480)*(10-0)/(nCO2440-nCO2480))|0x08)<<8 |
	        (((nGA2440-nGA2480)*(10-1)/(nCO2440-nCO2480))|0x08)<<12 |
	        (((nGA2440-nGA2480)*(10-2)/(nCO2440-nCO2480))|0x08)<<16 |
	        (((nGA2440-nGA2480)*(10-3)/(nCO2440-nCO2480))|0x08)<<20 |
	        (((nGA2440-nGA2480)*(10-4)/(nCO2440-nCO2480))|0x08)<<24 |
	        (((nGA2440-nGA2480)*(10-5)/(nCO2440-nCO2480))|0x08)<<28;

	gptrRFENDReg->CURVEDELTA[11] = (((nGA2440-nGA2480)*(10-6)/(nCO2440-nCO2480))|0x08) |
	        (((nGA2440-nGA2480)*(10-7)/(nCO2440-nCO2480))|0x08)<<4 |
	        (((nGA2440-nGA2480)*(10-8)/(nCO2440-nCO2480))|0x08)<<8 |
	        (((nGA2440-nGA2480)*(10-9)/(nCO2440-nCO2480))|0x08)<<12 |
	        ((nGA2401-nGA2440)*(10-10)/(nCO2401-nCO2440))<<16 |
	        ((nGA2401-nGA2440)*(11-10)/(nCO2401-nCO2440))<<20 |
	        ((nGA2401-nGA2440)*(12-10)/(nCO2401-nCO2440))<<24 |
	        (nGA2401-nGA2440)*(13-10)/(nCO2401-nCO2440)<<28;

	gptrRFENDReg->CURVEDELTA[12] = ((nGA2401-nGA2440)*(14-10)/(nCO2401-nCO2440)) |
	        ((nGA2401-nGA2440)*(15-10)/(nCO2401-nCO2440))<<4 |
	        ((nGA2401-nGA2440)*(16-10)/(nCO2401-nCO2440))<<8 |
	        ((nGA2401-nGA2440)*(17-10)/(nCO2401-nCO2440))<<12 |
	        ((nGA2401-nGA2440)*(18-10)/(nCO2401-nCO2440))<<16 |
	        ((nGA2401-nGA2440)*(19-10)/(nCO2401-nCO2440))<<20 |
	        ((nGA2401-nGA2440)*(20-10)/(nCO2401-nCO2440))<<24;
	
	gptrRFENDReg->RFEND_CALICR.GAINCAL_EN_RFPLL = 0;	// Turn off Gain calibration
	gptrRFENDReg->RFEND_CALICR.CTUNE_EN_RFPLL   = 0;	   // Turn off coarse tune
	gptrRFENDReg->RFEND_RFPLLCR1.GAINCAL_EXTERNAL_SEL = 1;
	gptrRFENDReg->RFEND_RFPLLCR2.BCURVE_EXTERNAL_SEL = 1;

	gptrRFENDReg->RFEND_RFPLLCR5.BCURVE_EXT = nCO2440;     // 
	gptrRFENDReg->RFEND_RFPLLCR5.EXT_DACREF = nGA2440;     // 
}

void RFEND_TXFtune(void)
{
	gptrRFENDReg->RFEND_CALICR.FTUNE_EN_RFPLL = 1;			// Enable ftune calibration
}
