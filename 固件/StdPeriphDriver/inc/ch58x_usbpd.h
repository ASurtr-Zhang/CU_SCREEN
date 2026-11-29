#ifndef CH58X_USBPD_H
#define CH58X_USBPD_H

#ifdef __cplusplus
extern "C" {
#endif

/* --- USBPD Register Structure ---
 * BMC_CLK_CNT, BMC_TX_SZ, DATA_BUF are #defined in CH587SFR.h as
 * value masks, so struct members use R16_/R8_ prefix to avoid collision.
 */
typedef struct
{
    union {
        volatile uint32_t USBPD_CONFIG;
        struct {
            volatile uint16_t CONFIG;
            volatile uint16_t R16_BMC_CLK_CNT;
        };
    };
    union {
        volatile uint32_t USBPD_CONTROL;
        struct {
            union {
                volatile uint16_t R16_CONTROL;
                struct {
                    volatile uint8_t  CONTROL;
                    volatile uint8_t  TX_SEL;
                };
            };
            volatile uint16_t R16_BMC_TX_SZ;
        };
    };
    union {
        volatile uint32_t USBPD_STATUS;
        struct {
            union {
                volatile uint16_t R16_STATUS;
                struct {
                    volatile uint8_t  R8_DATA_BUF;
                    volatile uint8_t  STATUS;
                };
            };
            volatile uint16_t BMC_BYTE_CNT;
        };
    };
    union {
        volatile uint32_t USBPD_PORT;
        struct {
            volatile uint16_t PORT_CC1;
            volatile uint16_t PORT_CC2;
        };
    };
    union {
        volatile uint32_t USBPD_DMA;
        struct {
            volatile uint16_t DMA;
            volatile uint16_t RESERVED;
        };
    };
} USBPD_TypeDef;

#define USBPD_BASE              0x4000F800
#define USBPD                   ((USBPD_TypeDef volatile *)USBPD_BASE)

/* --- CONFIG bit definitions --- */
#define PD_FILT_ED              (1<<0)
#ifndef PD_ALL_CLR
#define PD_ALL_CLR              (1<<1)
#endif
#ifndef CC_SEL
#define CC_SEL                  (1<<2)
#endif
#ifndef PD_DMA_EN
#define PD_DMA_EN               (1<<3)
#endif
#ifndef PD_RST_EN
#define PD_RST_EN               (1<<4)
#endif
#ifndef WAKE_POLAR
#define WAKE_POLAR              (1<<5)
#endif

#ifndef IE_PD_IO
#define IE_PD_IO                (1<<10)
#endif
#ifndef IE_RX_BIT
#define IE_RX_BIT               (1<<11)
#endif
#ifndef IE_RX_BYTE
#define IE_RX_BYTE              (1<<12)
#endif
#ifndef IE_RX_ACT
#define IE_RX_ACT               (1<<13)
#endif
#ifndef IE_RX_RESET
#define IE_RX_RESET             (1<<14)
#endif
#ifndef IE_TX_END
#define IE_TX_END               (1<<15)
#endif

/* --- CONTROL bit definitions --- */
#ifndef PD_TX_EN
#define PD_TX_EN                (1<<0)
#endif
#ifndef BMC_START
#define BMC_START               (1<<1)
#endif

/* --- TX_SEL bit definitions --- */
#define TX_SEL1_SYNC1           (0<<0)
#define TX_SEL1_RST1            (1<<0)
#define TX_SEL2_SYNC1           (0<<2)
#define TX_SEL2_SYNC3           (1<<2)
#define TX_SEL2_RST1            (2<<2)
#define TX_SEL3_SYNC1           (0<<4)
#define TX_SEL3_SYNC3           (1<<4)
#define TX_SEL3_RST1            (2<<4)
#define TX_SEL4_SYNC2           (0<<6)
#define TX_SEL4_SYNC3           (1<<6)
#define TX_SEL4_RST2            (2<<6)

#ifndef TX_SEL2_Mask
#define TX_SEL2_Mask            (3<<2)
#endif
#ifndef TX_SEL3_Mask
#define TX_SEL3_Mask            (3<<4)
#endif
#ifndef TX_SEL4_Mask
#define TX_SEL4_Mask            (3<<6)
#endif

/* --- STATUS bit definitions --- */
#define BMC_AUX_INVALID         (0<<0)
#define BMC_AUX_SOP0            (1<<0)
#define BMC_AUX_SOP1_HRST       (2<<0)
#define BMC_AUX_SOP2_CRST       (3<<0)
#ifndef BUF_ERR
#define BUF_ERR                 (1<<2)
#endif
#ifndef IF_RX_BIT
#define IF_RX_BIT               (1<<3)
#endif
#ifndef IF_RX_BYTE
#define IF_RX_BYTE              (1<<4)
#endif
#ifndef IF_RX_ACT
#define IF_RX_ACT               (1<<5)
#endif
#ifndef IF_RX_RESET
#define IF_RX_RESET             (1<<6)
#endif
#ifndef IF_TX_END
#define IF_TX_END               (1<<7)
#endif

/* --- CC port bit definitions (L103 compatible macros) --- */
#define PA_CC_AI                0x01
#define CC_PD                   0x02
#define CC_PU_330               0x08
#define CC_PU_180               0x04
#define CC_PU_80                0x0C
#define CC_LVE                  0x10
#define CC_NO_CMP               0x00
#ifndef CC_CE
#define CC_CE                   0xE0
#endif
#define CC_CMP_22               0x40
#define CC_CMP_45               0x60
#define CC_CMP_55               0x80
#define CC_CMP_66               0xA0
#define CC_CMP_95               0xC0
#define CC_CMP_123              0xE0

#define bCC_CMP_22              0x01
#define bCC_CMP_45              0x02
#define bCC_CMP_55              0x04
#define bCC_CMP_66              0x08
#define bCC_CMP_95              0x10
#define bCC_CMP_123             0x20
#define bCC_CMP_220             0x40

/* --- SOP sequences --- */
#define UPD_SOP0                (TX_SEL1_SYNC1 | TX_SEL2_SYNC1 | TX_SEL3_SYNC1 | TX_SEL4_SYNC2)
#define UPD_SOP1                (TX_SEL1_SYNC1 | TX_SEL2_SYNC1 | TX_SEL3_SYNC3 | TX_SEL4_SYNC3)
#define UPD_SOP2                (TX_SEL1_SYNC1 | TX_SEL2_SYNC3 | TX_SEL3_SYNC1 | TX_SEL4_SYNC3)
#define UPD_HARD_RESET          (TX_SEL1_RST1  | TX_SEL2_RST1  | TX_SEL3_RST1  | TX_SEL4_RST2)
#define UPD_CABLE_RESET         (TX_SEL1_RST1  | TX_SEL2_SYNC1 | TX_SEL3_RST1  | TX_SEL4_SYNC3)

#define MASK_PD_STAT            0x03
#define PD_RX_SOP0              0x01
#define PD_RX_SOP1_HRST         0x02
#define PD_RX_SOP2_CRST         0x03

/* --- BMC timer values @ 120MHz --- */
#define UPD_TMR_TX              (200-1)
#define UPD_TMR_RX              (300-1)

/* --- PD Channel --- */
#define DEF_PD_CC1              0x00
#define DEF_PD_CC2              0x01
#define PIN_CC1                 ((uint32_t)(1<<7))   /* PC7 on CH587 */
#define PIN_CC2                 ((uint32_t)(1<<8))   /* PC8 on CH587 */

/* --- TX Status --- */
#define DEF_PD_TX_OK            0x00
#define DEF_PD_TX_FAIL          0x01

/* PDO INDEX */
#define PDO_INDEX_1             1
#define PDO_INDEX_2             2
#define PDO_INDEX_3             3
#define PDO_INDEX_4             4
#define PDO_INDEX_5             5

#ifdef __cplusplus
}
#endif

#endif /* CH58X_USBPD_H */
