/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_flash.c
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2021/11/17
 * Description        : source file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#include "CH58x_common.h"

/*===========================================================================
 * [!] 本工程 (CH586M, 448KB) 对 WCH SDK 副本的**有意修正** —— R1-057
 *
 * 原 SDK 在这里的 EEPROM_WRITE / EEPROM_ERASE_SECTOR / EEPROM_ERASE /
 * EEPROM_READ 四个函数里硬编码 `StartAddr |= 0xF0000` / `EraseAddr |= 0xF0000`。
 * 0xF0000 是 **CH587W / CH586W (960KB 档)** 的 DataFlash 绝对基址 (手册表 2-2);
 * 本机 CH586M 属"除 CH587W/CH586W 以外"的芯片, 按手册**表 2-3** 与
 * CH587SFR.h 的 `DATA_FLASH_ADDR`, DataFlash = **0x00070000~0x00077FFF (32KB)**。
 *
 * 若沿用 0xF0000, 本工程所有 EEPROM_* 都会落到 0xF5000~0xF7FFF —— 448KB 型号
 * 根本没有这段地址 => SN / OTA 元数据 / bootloader 状态 / 控制快照会**静默
 * 全部失效** (读写都"成功", 但下次上电读回的不是写进去的值)。
 *
 * [!] 调用点仍然只传 **DataFlash 相对地址 (0x0000~0x7FFF)**; 绝对基址只由
 *   本文件的 `DATA_FLASH_ABS_BASE` 一处决定。改基址时只改这一个宏,
 *   不要在 User/config.h 里把 SN_DATA_ADDR/OTA_META_DATA_ADDR 等
 *   改写成绝对地址 (那会破坏跨构建的页分配契约)。
 *===========================================================================*/
#define DATA_FLASH_ABS_BASE   DATA_FLASH_ADDR   /* CH586M = 0x00070000 */

/* 编译期兜底: 只有真按 CH586M 的 0x70000 基址构建才放行。换芯片/换 SDK 时
 * 必须重新核对手册表 2-2/2-3, 不能悄悄沿用旧基址。 */
#if (DATA_FLASH_ADDR != 0x00070000) || (DATA_FLASH_SIZE != 0x00008000)
#error "DataFlash base mismatch: CH586M expects DATA_FLASH_ADDR=0x70000, DATA_FLASH_SIZE=0x8000"
#endif

#pragma GCC push_options
#pragma GCC optimize ("no-jump-tables")

/* System: flash ROM control register */
#define RB_FLASH_EN			0x01						// RW, flash ROM enable
#define RB_FLASH_RD_ACT		0x04						// RW, flash ROM read for action enable
#define RB_FLASH_SHIFT		0x10						// WO, shift flash ROM data, auto clear
#define RB_FLASH_PON_DLY	0x60						// RW, flash ROM power up delay time: 00=disable, 01=2x, 10=4x, 11=6x
#define RB_FLASH_ACT		0x80						// RO, flash ROM data action status
#define RB_FLASH_SCK_HIGH	0x03						// RW, SCK high level width: 01=2 unit, 10=3 unit, 11=4 unit
#define RB_FLASH_SCK_LOW	0x04						// RW, SCK low level width: 0=same with high level, 1=longer 1 unit than high level
#define RB_FLASH_SCS_FAST	0x08						// RW, SCS inactive width: 0=3 SCK cycle, 1=2 SCK cycle
#define RB_FLASH_SEL_ADDR	0x30						// RW, select AHB address input sample point: 00=normal, 01=slow, 1x=fast
#define RB_FLASH_SEL_RDY	0xC0						// RW, select AHB ready output poing: 00=normal, 01=slow, 10=fast, 11=faster

#define IS_FLASH_ACT		( R8_FLASH_CTRL & RB_FLASH_ACT )

/* RESET_EN */
#define RESET_Enable           0x00000008
#define RESET_Disable          0xFFFFFFF7

/* LOCKUP_RST_EN */
#define UART_NO_KEY_Enable     0x00000100
#define UART_NO_KEY_Disable    0xFFFFFEFF

/* BOOT_PIN */
#define BOOT_PIN_PB22          0x00000200
#define BOOT_PIN_PB11          0xFFFFFDFF

/* FLASH_WRProt */
#define FLASH_WRProt           0xFFF003FF

static uint32_t	int32_0, int32_1;

/*********************************************************************
 * @fn      FLASH_ROM_READ
 *
 * @brief   Read Flash
 *
 * @param   StartAddr   - read address
 * @param   Buffer      - read buffer
 * @param   len         - read len
 *
 * @return  none
 */
void FLASH_ROM_READ(uint32_t StartAddr, void *Buffer, uint32_t len)
{
    uint32_t  i, Length = (len + 3) >> 2;
    uint32_t *pCode = (uint32_t *)StartAddr;
    uint32_t *pBuf = (uint32_t *)Buffer;

    for(i = 0; i < Length; i++)
    {
        *pBuf++ = *pCode++;
    }
}

/*********************************************************************
 * @fn      UserOptionByteConfig
 *
 * @brief   Configure User Option Byte.需在调用用户配置字生效函数后生效,且每次烧录后只能修改一次
 *          (使用该函数，必须使用官方提供的.S文件，同时调用该函数后，两次上电后，两线调试接口默认关闭)
 *
 * @param   RESET_EN        - 外部复位引脚使能
 * @param   BOOT_PIN        - ENABLE-使用默认boot脚-PB22,DISABLE-使用boot脚-PB11
 * @param   UART_NO_KEY_EN  - 串口免按键下载使能
 * @param   FLASHProt_Size  - 写保护大小(单位4K)
 *
 * @return  0-Success, 1-Err
 */
uint8_t UserOptionByteConfig(FunctionalState RESET_EN, FunctionalState BOOT_PIN, FunctionalState UART_NO_KEY_EN,
                           uint32_t FLASHProt_Size)
{
    uint32_t s, t;

    FLASH_ROM_READ(0x14, &s, 4);

    if(s == 0xF5F9BDA9)
    {
        s = 0;
        FLASH_ROM_INFO(0x7EFFC, &s, 4);
        s &= 0xFF;

        if(RESET_EN == ENABLE)
            s |= RESET_Enable;
        else
            s &= RESET_Disable;

        /* bit[7:0]-bit[31-24] */
        s |= ((~(s << 24)) & 0xFF000000); //高8位 配置信息取反；

        if(BOOT_PIN == ENABLE)
            s |= BOOT_PIN_PB22;
        if(UART_NO_KEY_EN == ENABLE)
            s |= UART_NO_KEY_Enable;

        /* bit[23-10] */
        s &= 0xFF0003FF;
        s |= ((FLASHProt_Size << 10) | (5 << 20)) & 0x00FFFC00;

        /*Write user option byte*/
        FLASH_ROM_WRITE(0x14, &s, 4);

        /* Verify user option byte */
        FLASH_ROM_READ(0x14, &t, 4);

        if(s == t)
            return 0;
        else
            return 1;
    }

    return 1;
}

/*********************************************************************
 * @fn      UserOptionByteClose_SWD
 *
 * @brief   关两线调试接口，其余配置值保持不变.需在调用用户配置字生效函数后生效,且每次烧录后只能修改一次
 *          (使用该函数，必须使用官方提供的.S文件，同时调用该函数后，两次上电后，两线调试接口默认关闭)
 *
 * @return  0-Success, 1-Err
 */
uint8_t UserOptionByteClose_SWD(void)
{
    uint32_t s, t;

    FLASH_ROM_READ(0x14, &s, 4);

    if(s == 0xF3F9BDA9)
    {
        FLASH_ROM_INFO(0x7EFFC, &s, 4);

        s &= ~((1 << 4) | (1 << 7)); //禁用调试功能， 禁用SPI读写FLASH

        /* bit[7:0]-bit[31-24] */
        s &= 0x00FFFFFF;
        s |= ((~(s << 24)) & 0xFF000000); //高8位 配置信息取反；

        /*Write user option byte*/
        FLASH_ROM_WRITE(0x14, &s, 4);

        /* Verify user option byte */
        FLASH_ROM_READ(0x14, &t, 4);

        if(s == t)
            return 0;
        else
            return 1;
    }

    return 1;
}

/*********************************************************************
 * @fn      UserOptionByte_Active
 *
 * @brief   用户配置字生效函数，执行后自动复位
 *
 * @return  0-Success, 1-Err
 */
void UserOptionByte_Active(void)
{
    FLASH_ROM_SW_RESET();
    sys_safe_access_enable();
    R16_INT32K_TUNE = 0xFFFF;
    sys_safe_access_disable();
    sys_safe_access_enable();
    R8_RST_WDOG_CTRL |= RB_SOFTWARE_RESET;
    sys_safe_access_disable();
    while(1);
}

/*********************************************************************
 * @fn      GET_UNIQUE_ID
 *
 * @brief   get 64 bit unique ID
 *
 * @param   Buffer      - Pointer to the buffer where data should be stored, Must be aligned to 4 bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
void GET_UNIQUE_ID(uint8_t *Buffer)
{
    uint16_t temp;
    FLASH_ROM_INFO( ROM_CFG_MAC_ADDR, Buffer, 0 );
    temp = (Buffer[0]|(Buffer[1]<<8)) + (Buffer[2]|(Buffer[3]<<8)) + (Buffer[4]|(Buffer[5]<<8));
    Buffer[6] = temp&0xFF;
    Buffer[7] = (temp>>8)&0xFF;
}


/*********************************************************************
 * @fn      FLASH_ROM_BEG
 *
 * @brief   FLASH_ROM_BEG
 */
__attribute__((section(".highcode")))
VOID FLASH_ROM_BEG( uint8_t Dout )
{
	R8_FLASH_CTRL = 0;
	R8_FLASH_CTRL = RB_FLASH_EN | RB_FLASH_RD_ACT;
    // 高主频需要等待CS拉低
	asm ( "c.nop" );
	asm ( "c.nop" );
	asm ( "c.nop" );
	asm ( "c.nop" );
	R8_FLASH_DATA = Dout;
}

/*********************************************************************
 * @fn      FLASH_ROM_END
 *
 * @brief   FLASH_ROM_END
 */
__attribute__((section(".highcode")))
VOID FLASH_ROM_END( VOID )
{
	while ( IS_FLASH_ACT );
	R8_FLASH_CTRL = 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_IN
 *
 * @brief   FLASH_ROM_IN
 */
__attribute__((section(".highcode")))
uint8_t FLASH_ROM_IN( VOID )
{
	while ( IS_FLASH_ACT );
	return( R8_FLASH_DATA );
}

/*********************************************************************
 * @fn      FLASH_ROM_OUT
 *
 * @brief   FLASH_ROM_OUT
 */
__attribute__((section(".highcode")))
VOID FLASH_ROM_OUT( uint8_t Dout )
{
	while ( IS_FLASH_ACT );
	R8_FLASH_DATA = Dout;
}

/*********************************************************************
 * @fn      FLASH_ROM_ADDR
 *
 * @brief   FLASH_ROM_ADDR
 */
__attribute__((section(".highcode")))
VOID FLASH_ROM_ADDR( uint8_t Cmd, uint32_t Addr )
{
	uint32_t	i;
	i = 3;
	if ( Cmd == 0x0B || Cmd == 0x4B ) i = 5;
	else {
		FLASH_ROM_BEG( 0x06 );	// WR_EN
		FLASH_ROM_END( );
	}
	FLASH_ROM_BEG( Cmd );
	while ( i -- ) {
		FLASH_ROM_OUT( Addr >> 16 );
		Addr <<= 8;
	}
}

/*********************************************************************
 * @fn      FLASH_ROM_WAIT
 *
 * @brief   FLASH_ROM_WAIT
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_WAIT( VOID )
{
	uint32_t	s;
	uint32_t	i;
	FLASH_ROM_END( );
	for ( i = 0; i < 0x80000; i ++ ) {
		FLASH_ROM_BEG( 0x05 );
		FLASH_ROM_IN( );
		s = FLASH_ROM_IN( );
		FLASH_ROM_END( );
		if ( ( s & 0x01 ) == 0x00 ) return( s | 1 );
	}
	return( 0 );
}

/*********************************************************************
 * @fn      FLASH_Unlock
 *
 * @brief   FLASH_Unlock
 */
__attribute__((section(".highcode")))
void FLASH_Unlock()
{
	int32_0 = PFIC->ISR[0];
	int32_1 = PFIC->ISR[1];
	PFIC->IRER[0] = 0xFFFFFFFF;	// disable interrupt
	PFIC->IRER[1] = 0xFFFFFFFF;
    
    R8_SAFE_MODE_CTRL &= ~RB_SAFE_AUTO_EN;
    R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG1;
    R8_SAFE_ACCESS_SIG = SAFE_ACCESS_SIG2;
    SAFEOPERATE;
    R8_GLOB_ROM_CFG |= RB_ROM_DATA_WE | RB_ROM_CODE_WE | RB_ROM_CTRL_EN;
	R8_FLASH_CTRL = RB_FLASH_RD_ACT;	// clear
	FLASH_ROM_BEG( 0xFF );	// start FlashROM I/O before command from FlashROM
	FLASH_ROM_END( );
}

/*********************************************************************
 * @fn      FLASH_lock
 *
 * @brief   FLASH_lock
 */
__attribute__((section(".highcode")))
void FLASH_lock()
{
	R8_GLOB_ROM_CFG &= RB_ROM_CODE_OFS;
    R8_SAFE_MODE_CTRL |= RB_SAFE_AUTO_EN;
    R8_SAFE_ACCESS_SIG = 0;
    SAFEOPERATE;
	PFIC->IENR[0] = int32_0;	// enable interrupt
	PFIC->IENR[1] = int32_1;
}

/*********************************************************************
 * @fn      EEPROM_WRITE
 *
 * @brief   write EEPROM data
 *
 * @param   StartAddr   - write address
 * @param   Buffer      - write buffer, must be 4-byte aligned
 * @param   Length      - write length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t EEPROM_WRITE( uint32_t StartAddr, void *Buffer, uint32_t Length )
{
	uint32_t	s;
	uint8_t	*pBuf1;
    pBuf1 = Buffer;
    StartAddr |= DATA_FLASH_ABS_BASE;   /* CH586M: 0x70000 (原 SDK 0xF0000 只适用 W 系列) */
    FLASH_Unlock();
    while ( Length ) {
        FLASH_ROM_ADDR( 0x02, StartAddr );
        do {
            FLASH_ROM_OUT( *pBuf1 ++ );
            StartAddr ++;
            if ( ( -- Length ) == 0 ) break;
        } while ( (uint8_t)StartAddr );
        s = FLASH_ROM_WAIT( );
        if ( s == 0 ) 
        {
            FLASH_lock();
            return -1;
        }
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      EEPROM_ERASE_SECTOR
 *
 * @brief   erase EEPROM sector
 *
 * @param   EraseAddr   - Erase address, must be 4096-byte aligned
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t EEPROM_ERASE_SECTOR( uint32_t EraseAddr )
{
	uint32_t	s;
	uint32_t	msk;
    msk = 0xFFF;	// sector erase
    EraseAddr &= ~ msk;
    EraseAddr |= DATA_FLASH_ABS_BASE;   /* CH586M: 0x70000 (原 SDK 0xF0000 只适用 W 系列) */
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x20, EraseAddr );
    s = FLASH_ROM_WAIT( );
    if ( s == 0 ) {
        s = -1;
        FLASH_lock();
        return s;
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      EEPROM_ERASE
 *
 * @brief   erase EEPROM
 *
 * @param   EraseAddr   - Erase address, must be 4096-byte aligned
 * @param   Length      - Erase length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t EEPROM_ERASE( uint32_t StartAddr, uint32_t Length )
{
	uint32_t	s;
	uint32_t	msk, sz;
    msk = 0xFFF;	// sector erase
    sz = 0x1000;	// 4K for EEPROM
    Length += StartAddr & msk;
    Length += msk;
    Length &= ~ msk;
    StartAddr &= ~ msk;
    StartAddr |= DATA_FLASH_ABS_BASE;   /* CH586M: 0x70000 (原 SDK 0xF0000 只适用 W 系列) */
    FLASH_Unlock();
    do {	// 4K
        if ( ( StartAddr & ( sz - 1 ) ) == 0 ) {
            while ( Length >= sz ) {
                FLASH_ROM_END( );
                FLASH_ROM_ADDR( 0x20, StartAddr );
                s = FLASH_ROM_WAIT( );
                if ( s == 0 ) {
                    s = -1;
                    FLASH_lock();
                    return s;
                }
                StartAddr += sz;
                Length -= sz;
            }
        }
        sz >>= 4;
    } while ( sz > 0x100 );
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      EEPROM_READ
 *
 * @brief   read EEPROM
 *
 * @param   EraseAddr   - read address
 * @param   Buffer      - read buffer
 * @param   Length      - read length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t EEPROM_READ( uint32_t StartAddr, void *Buffer, uint32_t Length )	// read EEPROM data block
{
	uint8_t	*pBuf2;
    pBuf2 = Buffer;
    StartAddr |= DATA_FLASH_ABS_BASE;   /* CH586M: 0x70000 (原 SDK 0xF0000 只适用 W 系列) */
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x0B, StartAddr );
    while ( Length -- ) *pBuf2 ++ = FLASH_ROM_IN( );
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_WRITE_PAGE
 *
 * @brief   write FlashROM data page
 *
 * @param   EraseAddr   - write address, must be 256-byte aligned
 * @param   Buffer      - write buffer, must be 4-byte aligned and at least 256 bytes
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_WRITE_PAGE( uint32_t StartAddr, void *Buffer)
{
	uint32_t	s;
	int		j1;
	uint32_t	*pBufx2;
	uint8_t	length = 64;
    pBufx2 = Buffer;
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x02, StartAddr );
    do {
        R32_FLASH_DATA = *pBufx2 ++;
        for ( j1 = 4; j1 != 0; j1 -- ) {
            while ( IS_FLASH_ACT );
            R8_FLASH_CTRL = RB_FLASH_EN | RB_FLASH_RD_ACT | RB_FLASH_SHIFT;
        }
        if ( ( -- length ) == 0 ) break;
    } while ( (uint8_t)StartAddr );
    s = FLASH_ROM_WAIT( );
    if ( s == 0 )
    {
        FLASH_lock();
        return -1;
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_WRITE
 *
 * @brief    write FlashROM data, minimal is dword
 *
 * @param   StartAddr   - write address
 * @param   Buffer      - write buffer, must be 4-byte aligned
 * @param   Length      - write length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_WRITE( uint32_t StartAddr, void *Buffer, uint32_t Length )
{
	uint32_t	s;
	int		j1;
	uint32_t	*pBufx2;
    pBufx2 = Buffer;
    Length >>= 2;
    FLASH_Unlock();
    while ( Length ) {
        FLASH_ROM_ADDR( 0x02, StartAddr );
        do {
            R32_FLASH_DATA = *pBufx2 ++;
            for ( j1 = 4; j1 != 0; j1 -- ) {
				while ( IS_FLASH_ACT ){};
                R8_FLASH_CTRL = RB_FLASH_EN | RB_FLASH_RD_ACT | RB_FLASH_SHIFT;
            }
            StartAddr += 4;
            if ( ( -- Length ) == 0 ) break;
        } while ( (uint8_t)StartAddr );
        s = FLASH_ROM_WAIT( );
        if ( s == 0 )
        {
            FLASH_lock();
            return -1;
        }
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_ERASE_BLOCK
 *
 * @brief   erase FlashROM block
 *
 * @param   EraseAddr   - erase address, Must be 64KB aligned
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_ERASE_BLOCK( uint32_t EraseAddr)	
{
	uint32_t	s;
	uint32_t	msk;
    msk = 0xFFFF;	// sector erase
    EraseAddr &= ~ msk;
    FLASH_Unlock();
    FLASH_ROM_END( );
    FLASH_ROM_ADDR( 0xD8, EraseAddr );
    s = FLASH_ROM_WAIT( );
    if ( s == 0 ) {
        s = -1;
        FLASH_lock();
        return s;
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_ERASE_SECTOR
 *
 * @brief   erase FlashROM sector
 *
 * @param   EraseAddr   - Erase address, must be 4096-byte aligned
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_ERASE_SECTOR( uint32_t EraseAddr )
{
	uint32_t	s;
	uint32_t	msk;
    msk = 0xFFF;	// sector erase
    EraseAddr &= ~ msk;
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x20, EraseAddr );
    s = FLASH_ROM_WAIT( );
    if ( s == 0 ) {
        s = -1;
        FLASH_lock();
        return s;
    }
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_ERASE
 *
 * @brief   erase FlashROM
 *
 * @param   StartAddr   - erase address, Must be 4096-byte aligned
 * @param   Length      - erase length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
uint32_t FLASH_ROM_ERASE( uint32_t StartAddr, uint32_t Length )	
{
	uint32_t	s;
	uint32_t	msk, sz;
    msk = 0x0FFF;	// sector erase
    sz = 0x10000;
    Length += StartAddr & msk;
    Length += msk;
    Length &= ~ msk;
    StartAddr &= ~ msk;
    FLASH_Unlock();
    do {	// 64K,4K
        if ( ( StartAddr & ( sz - 1 ) ) == 0 ) {
            while ( Length >= sz ) {
                FLASH_ROM_END( );
                FLASH_ROM_ADDR( sz == 0x10000 ? 0xD8 : 0x20, StartAddr );
                s = FLASH_ROM_WAIT( );
                if ( s == 0 ) {
                    s = -1;
                    FLASH_lock();
                    return s;
                }
                StartAddr += sz;
                Length -= sz;
            }
        }
        sz >>= 4;
    } while ( sz > 0x100 );
    FLASH_ROM_END( );
    FLASH_lock();
    return 0;
}

/*********************************************************************
 * @fn      FLASH_ROM_VERIFY
 *
 * @brief   verify FlashROM data , minimal is dword
 *
 * @param   StartAddr   - verify address
 * @param   Buffer      - verify buffer, must be 4-byte aligned
 * @param   Length      - verify length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
__attribute__((optimize("no-jump-tables")))
uint32_t FLASH_ROM_VERIFY( uint32_t StartAddr, void *Buffer, uint32_t Length )
{
	uint32_t	*pBufx3;
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x0B, StartAddr );
    pBufx3 = Buffer;
    while ( Length -- ) {
        FLASH_ROM_IN( );
        if ( ( Length & 3 ) == 0 ) {
            if ( R32_FLASH_DATA != *pBufx3 ++ ) break;
        }
    }
	FLASH_ROM_END( );
    FLASH_lock();
    return Length + 1;
}

/*********************************************************************
 * @fn      FLASH_ROM_INFO
 *
 * @brief   read FlashROM info
 *
 * @param   StartAddr   - read address
 * @param   Buffer      - read buffer, must be 4-byte aligned
 * @param   Length      - read length
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
__attribute__((section(".highcode")))
__attribute__((optimize("no-jump-tables")))
void FLASH_ROM_INFO( uint32_t StartAddr, void *Buffer, uint32_t Length)
{
	int		j2;
	uint32_t	d0;
	uint32_t	*pBufx1;
    StartAddr |= 0x80000;
    FLASH_Unlock();
    FLASH_ROM_ADDR( 0x0B, StartAddr);
    pBufx1 = Buffer;
    for ( j2 = 0; j2 != 8; j2 ++ ) {
        FLASH_ROM_IN( );
        if ( j2 == 3 ) *pBufx1 = R32_FLASH_DATA;
    }
    d0 = R32_FLASH_DATA;
    if ( StartAddr & 0x2000 ) *(PUINT16)(pBufx1+1) = (UINT16)d0;	// MAC: 6 bytes
    else *(pBufx1+1) = d0;	// BOOT: 8 bytes
	FLASH_ROM_END( );
    FLASH_lock();
}

/*********************************************************************
 * @fn      FLASH_ROM_PWR_UP
 *
 * @brief   FLASH_ROM_PWR_UP
 */
__attribute__((section(".highcode")))
void FLASH_ROM_PWR_UP( ) 
{
    FLASH_Unlock();
    FLASH_ROM_BEG( 0xAB );
	FLASH_ROM_END( );
    FLASH_lock();
}

/*********************************************************************
 * @fn      FLASH_ROM_PWR_DOWN
 *
 * @brief   FLASH_ROM_PWR_DOWN
 */
__attribute__((section(".highcode")))
void FLASH_ROM_PWR_DOWN( ) 
{
    FLASH_Unlock();
    FLASH_ROM_BEG( 0xB9 );
	FLASH_ROM_END( );
    FLASH_lock();
}

/*********************************************************************
 * @fn      FLASH_ROM_SW_RESET
 *
 * @brief   FLASH_ROM_SW_RESET
 */
__attribute__((section(".highcode")))
void FLASH_ROM_SW_RESET( ) 
{
    FLASH_Unlock();
    FLASH_ROM_BEG( 0x66 );	// enable software reset
    FLASH_ROM_END( );
    FLASH_ROM_BEG( 0x99 );	// software reset
	FLASH_ROM_END( );
    FLASH_lock();
}

#pragma GCC pop_options 
