/********************************** (C) COPYRIGHT *******************************
 * File Name          : CH58x_flash.h
 * Author             : WCH
 * Version            : V1.2
 * Date               : 2021/11/17
 * Description        : head file(ch587/ch586)
 *********************************************************************************
 * Copyright (c) 2021 Nanjing Qinheng Microelectronics Co., Ltd.
 * Attention: This software (modified or not) and binary are used for 
 * microcontroller manufactured by Nanjing Qinheng Microelectronics.
 *******************************************************************************/

#ifndef __CH58x_FLASH_H__
#define __CH58x_FLASH_H__

#ifdef __cplusplus
extern "C" {
#endif


#ifndef EEPROM_BLOCK_SIZE
#define EEPROM_BLOCK_SIZE   4096                      // Flash-ROM & Data-Flash block size for erasing
#define EEPROM_MIN_ER_SIZE  EEPROM_BLOCK_SIZE         // Flash-ROM & Data-Flash minimal size for erasing
#define EEPROM_MIN_WR_SIZE  1                         // Data-Flash minimal size for writing
#define EEPROM_MAX_SIZE     0x8000                    // Data-Flash maximum size, 32KB
#endif
#ifndef FLASH_MIN_WR_SIZE
#define FLASH_MIN_WR_SIZE   4                         // Flash-ROM minimal size for writing
#endif
#ifndef FLASH_ROM_MAX_SIZE
/* CH586M = 448KB (0x70000); 0x0F0000(960KB) 是 CH587W/CH586W 档。
 * 原 SDK 的数值与注释 "448KB" 自相矛盾, 本工程按手册表 2-3 修正 (R1-057)。
 * 当前只有 BLE_SNV 路径引用它 (BLE_SNV=FALSE), 不影响应用构建。 */
#define FLASH_ROM_MAX_SIZE  0x070000                  // Flash-ROM maximum program size, 448KB (CH586M)
#endif

#ifndef CMD_FLASH_ROM_SW_RESET
// CMD_* for caller from FlashROM or RAM, auto execute CMD_FLASH_ROM_SW_RESET before command

#define CMD_FLASH_ROM_START_IO	0x00		// start FlashROM I/O, without parameter
#define CMD_FLASH_ROM_SW_RESET	0x04		// software reset FlashROM, without parameter
#define CMD_GET_ROM_INFO		0x06		// get information from FlashROM, parameter @Address,Buffer
#define CMD_GET_UNIQUE_ID		0x07		// get 64 bit unique ID, parameter @Buffer
#define CMD_FLASH_ROM_PWR_DOWN	0x0D		// power-down FlashROM, without parameter
#define CMD_FLASH_ROM_PWR_UP	0x0C		// power-up FlashROM, without parameter
#define CMD_EEPROM_ERASE		0x09		// erase Data-Flash block, return 0 if success, parameter @StartAddr,Length
#define CMD_EEPROM_WRITE		0x0A		// write Data-Flash data block, return 0 if success, parameter @uint32_t StartAddr, void *Buffer, uint32_t Length
#define CMD_EEPROM_READ			0x0B		// read Data-Flash data block, parameter @uint32_t StartAddr, void *Buffer, uint32_t Length
#define CMD_FLASH_ROM_ERASE		0x01		// erase FlashROM block, return 0 if success, parameter @StartAddr,Length
#define CMD_FLASH_ROM_WRITE		0x02		// write FlashROM data block, minimal block is dword, return 0 if success, parameter @uint32_t StartAddr, void *Buffer, uint32_t Length
#define CMD_FLASH_ROM_VERIFY	0x03		// read FlashROM data block, minimal block is dword, return 0 if success, parameter @uint32_t StartAddr, void *Buffer, uint32_t Length
#endif

#define ROM_CFG_MAC_ADDR	0xFF018			// address for MAC address information
#define ROM_CFG_CHIP_ID     0xFF024
#define ROM_CFG_BOOT_INFO	0xFDFF8			// address for BOOT information

/**
 * @brief   execute Flash/EEPROM command, caller from FlashROM or RAM
 *
 * @param   cmd         - CMD_* for caller from FlashROM or RAM.
 * @param   StartAddr   - Address of the data to be process.
 * @param   Buffer      - Pointer to the buffer where data should be process, Must in RAM and be aligned to 4 bytes.
 * @param   Length      - Size of data to be process, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
extern uint32_t FLASH_EEPROM_CMD( uint8_t cmd, uint32_t StartAddr, void *Buffer, uint32_t Length );

/**
 * @brief   software reset FlashROM
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
void FLASH_ROM_SW_RESET( );

/**
 * @brief   get 6 bytes MAC address
 *
 * @param   Buffer      - Pointer to the buffer where data should be stored, Must in RAM and be aligned to 4 bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
#define GetMACAddress(Buffer)                       FLASH_ROM_INFO( ROM_CFG_MAC_ADDR, Buffer, 0 )

/**
 * @brief   get 8 bytes BOOT information
 *
 * @param   Buffer      - Pointer to the buffer where data should be stored, Must in RAM and be aligned to 4 bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
#define GET_BOOT_INFO(Buffer)                       FLASH_ROM_INFO( ROM_CFG_BOOT_INFO, Buffer, 0 )

/**
 * @brief   power-down FlashROM
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
void FLASH_ROM_PWR_DOWN( );

/**
 * @brief   power-up FlashROM
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
void FLASH_ROM_PWR_UP( );

/**
 * @brief   read Data-Flash data block
 *
 * @param   StartAddr   - Address of the data to be read.
 * @param   Buffer      - Pointer to the buffer where data should be stored, Must in RAM and be aligned to 4 bytes.
 * @param   Length      - Size of data to be read, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t EEPROM_READ(uint32_t StartAddr, void *Buffer, uint32_t Length);

/**
 * @brief   erase EEPROM sector
 *
 * @param   StartAddr   - Address of the data to be erased, must be 4096-byte aligned
 * @param   Length      - Size of data to be erased, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t EEPROM_ERASE_SECTOR( uint32_t EraseAddr );

/**
 * @brief   erase EEPROM
 *
 * @param   StartAddr   - Address of the data to be erased.
 * @param   Length      - Size of data to be erased, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t EEPROM_ERASE(uint32_t StartAddr, uint32_t Length);

/**
 * @brief   write FlashROM data page
 *
 * @param   StartAddr   - Address of the data to be written, must be 256-byte aligned
 * @param   Buffer      - Pointer to the source buffer, Must in RAM and be aligned to 4 bytes and at least 256 bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_WRITE_PAGE(uint32_t StartAddr, void *Buffer);

/**
 * @brief   write Data-Flash data
 *
 * @param   StartAddr   - Address of the data to be written.
 * @param   Buffer      - Pointer to the source buffer, Must in RAM and be aligned to 4 bytes.
 * @param   Length      - Size of data to be written, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t EEPROM_WRITE(uint32_t StartAddr, void *Buffer, uint32_t Length);

/**
 * @brief   erase FlashROM block
 *
 * @param   EraseAddr   - erase address, Must be 64KB aligned
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_ERASE_BLOCK(uint32_t EraseAddr);

/**
 * @brief   erase FlashROM sector
 *
 * @param   EraseAddr   - Erase address, must be 4096-byte aligned
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_ERASE_SECTOR(uint32_t EraseAddr);

/**
 * @brief   erase FlashROM
 *
 * @param   StartAddr   - Address of the data to be erased.
 * @param   Length      - Size of data to be erased, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_ERASE(uint32_t StartAddr, uint32_t Length);

/**
 * @brief   write FlashROM data block, minimal block is dword.
 *
 * @param   StartAddr   - Address of the data to be written.
 * @param   Buffer      - Pointer to the source buffer, Must in RAM and be aligned to 4 bytes.
 * @param   Length      - Size of data to be written, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_WRITE(uint32_t StartAddr, void *Buffer, uint32_t Length);

/**
 * @brief   verify FlashROM data block, minimal block is dword.
 *
 * @param   StartAddr   - Address of the data to verify.
 * @param   Buffer      - Pointer to the source buffer, Must in RAM and be aligned to 4 bytes.
 * @param   Length      - Size of data to verify, in bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
uint32_t FLASH_ROM_VERIFY(uint32_t StartAddr, void *Buffer, uint32_t Length);


/**
 * @brief   读取Flash-ROM
 *
 * @param   StartAddr   - read address
 * @param   Buffer      - read buffer, must be 4-byte aligned
 * @param   len         - read len
 */
void FLASH_ROM_READ(uint32_t StartAddr, void *Buffer, uint32_t len);

/**
 * @brief   read FlashROM info
 *
 * @param   StartAddr   - read address
 * @param   Buffer      - read buffer, must be 4-byte aligned
 * @param   Length      - read len
 */
void FLASH_ROM_INFO( uint32_t StartAddr, void *Buffer, uint32_t Length);

/**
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
        uint32_t FLASHProt_Size);

/**
 * @brief   关两线调试接口，其余配置值保持不变.需在调用用户配置字生效函数后生效,且每次烧录后只能修改一次
 *          (使用该函数，必须使用官方提供的.S文件，同时调用该函数后，两次上电后，两线调试接口默认关闭)
 *
 * @return  0-Success, 1-Err
 */
uint8_t UserOptionByteClose_SWD(void);

/**
 * @brief   用户配置字生效函数，执行后自动复位
 *
 * @return  0-Success, 1-Err
 */
void UserOptionByte_Active(void);

/**
 * @brief   get 64 bit unique ID
 *
 * @param   Buffer      - Pointer to the buffer where data should be stored, Must be aligned to 4 bytes.
 *
 * @return  0-SUCCESS  (!0)-FAILURE
 */
void GET_UNIQUE_ID(uint8_t *Buffer);
#ifdef __cplusplus
}
#endif

#endif // __CH58x_FLASH_H__
