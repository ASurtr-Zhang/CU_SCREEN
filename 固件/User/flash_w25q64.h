#ifndef __FLASH_W25Q64_H__
#define __FLASH_W25Q64_H__

#include "config.h"
#include "debug.h"
#include <string.h>

/*===========================================================================
 * 外置 Flash 驱动 (W25Q64 8MB / W25Q256 32MB) — CH586M QSPI1 硬件模块
 *
 * 硬件引脚 (固定功能, 不可重映射):
 *   PB18 = QSCS   PB19 = QSCK
 *   PB0  = QSIOX0 PB1 = QSIOX1 PB21 = QSIOX2 PB20 = QSIOX3
 *
 * 运行时按 JEDEC ID 自动识别容量:
 *   0xEF4017 W25Q64JV  8MB  3 字节地址, 用户区 7MB  (V4.5.0 起; 旧口径 5MB)
 *   0xEF4019 W25Q256JV 32MB **4 字节地址**(B7h EN4B + SR3.ADS 校验), 用户区 31MB (V4.5.0 起; 旧口径 29MB)
 *
 * 写入路径只有一条: W25_Write() (扇区首擦除 + 1 线页编程 + 回读校验) ,
 * 由 W25_WriteWithRetry() 包装重试; 读路径见下方"读"一节。
 *===========================================================================*/

/* 外置 Flash 运行时几何 (按 JEDEC ID 检测, 由 W25_DetectSize() 写入) */
extern uint8_t  g_flash_addr_bytes;   /* 3 = 24bit 地址; 4 = 32bit 地址 (32MB 器件) */
extern uint8_t  g_flash_cap_code;     /* SN_FLASH_FLAG_8MB / _32MB, 与 SN 型号位一致 */
extern uint32_t g_flash_total_size;   /* 器件总容量 */
extern uint32_t g_flash_user_end;     /* 用户数据区末地址 (含) */
extern uint32_t g_flash_user_size;    /* 用户数据区字节数 (.cu 文件上限) */

/*---------------------------------------------------------------------------
 * QSPI 控制器 API 补充声明
 *
 * ⚠ 说明: CH58x 的 CH58x_qspi.h **只定义了类型/宏, 没有提供函数原型**
 *   (官方 QSPI 例程自带一份 QSPI_Driver.h 来声明它们)。若不自己声明,
 *   编译器会按 C89 隐式声明处理, 参数被当作 int 传递, 存在截断风险。
 *   这里按 CH58x_qspi.c 中的实际定义补齐原型。
 *---------------------------------------------------------------------------*/
extern void       QSPI_Init(QSPI_TypeDef *QUADSPIx, QSPI_InitTypeDef *QSPI_InitStruct);
extern void       QSPI_ComConfig_Init(QSPI_TypeDef *QUADSPIx,
                                      QSPI_ComConfig_InitTypeDef *QSPI_ComConfig_InitStruct);
extern void       QSPI_Cmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState);
extern void       QSPI_AutoPollingMode_Config(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_Match,
                                              uint32_t QSPI_Mask, uint32_t QSPI_Match_Mode);
extern void       QSPI_AutoPollingMode_SetInterval(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_Interval);
extern void       QSPI_AutoPollingModeStopCmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState);
extern void       QSPI_SetAddress(QSPI_TypeDef *QSPIx, uint32_t QSPI_Address);
extern void       QSPI_SetDataLength(QSPI_TypeDef *QSPIx, uint32_t QSPI_DataLength);
extern void       QSPI_SetFIFOThreshold(QSPI_TypeDef *QSPIx, uint32_t QSPI_FIFOThreshold);
extern void       QSPI_Start(QSPI_TypeDef *QSPIx);
extern void       QSPI_EnableQuad(QSPI_TypeDef *QSPIx, FunctionalState NewState);
extern void       QSPI_DMACmd(QSPI_TypeDef *QUADSPIx, FunctionalState NewState);
extern void       QSPI_SetDMAAddress(QSPI_TypeDef *QSPIx, uint32_t QSPI_DMAAddress);
extern void       QSPI_SendData8(QSPI_TypeDef *QUADSPIx, uint8_t Data);
extern uint8_t    QSPI_ReceiveData8(QSPI_TypeDef *QUADSPIx);
extern FlagStatus QSPI_GetFlagStatus(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_FLAG);
extern void       QSPI_ClearFlag(QSPI_TypeDef *QUADSPIx, uint32_t QSPI_FLAG);

/*---------------------------------------------------------------------------
 * 初始化 / 容量检测 / 地址校验
 *
 * R3-F: W25_Init() 的所有等待都有毫秒级超时, 返回 W25_ERR_TIMEOUT 时
 *   调用方**必须继续启动** (app: 点屏 + BLE + IWDG; bootloader: 保持旧固件
 *   或显示无固件原因), 不许因为它失败就黑屏/挂死。
 *   g_w25_init_ok = 1 才表示 GPIO/QSPI/复位/QE 全部正常走完 (自检页/无固件页
 *   用它显示明确原因)。
 *---------------------------------------------------------------------------*/
extern uint8_t g_w25_init_ok;
W25_Status_t W25_Init(void);  /* 配 GPIO + QSPI1 + 复位 Flash + 打开 QE */
void  W25_DetectSize(void);   /* 读 JEDEC ID, 填 g_flash_* 几何 (32MB 进 4 字节地址模式) */
bool  W25_AddrValid(uint32_t addr, uint32_t len);
W25_Status_t W25_WaitForBsy(void); /* 自动轮询等 WIP(BUSY) 清零, 超时返回错误 */
uint32_t W25_ReadJEDEC_ID(void);   /* 0xEF4017=W25Q64 / 0xEF4019=W25Q256; 自检页显示用 */

/* 维护接口 (正常运行时无调用者, 仅备"4 线读疑似有问题"时的上板对照实验):
 * 打开 QE (SR2 bit1) —— 4 线读回全 0/全 1 时可调用它重试 */
void  W25_EnableQuadMode(void);

#if !defined(BOOT_BUILD) && W25_WR_BENCH
void W25_WrFeasBench(void);
extern volatile uint32_t g_wr_bench[84];
#endif

#if DFM_QUAD_PROBE
/* 台架标定探针: 单比特 DFM 参考读 + DFM+Quad(0x6B) 原始读, 结果留全局供 dump */
void  W25_DFM_QuadProbe(uint32_t dfm_addr, uint32_t n);
extern volatile uint8_t  g_qp_ref[64];
extern volatile uint8_t  g_qp_raw[256];
extern volatile uint32_t g_qp_st[8];
#endif

/*---------------------------------------------------------------------------
 * 读
 *
 *   W25_Read()          1 线 0x03, 阻塞。用于小数据 (文件头 / 记录头 / 行掩码 /
 *                       写入回读校验), 无需 dummy cycle, 最省事。
 *   W25_ReadFast()      1 线 0x0B, 8 dummy, 阻塞。OTA 搬写时读外置 Flash 用。
 *   W25_ReadQuad()      4 线 0x6B, 走 QSPI 内置 DMA 引擎, 阻塞版
 *                       (= W25_ReadDMA_Start + Wait), 供小数据使用。
 *   W25_ReadDMA_Start() 非阻塞启动, 返回后即可去做别的事 (例如 SPI 推屏),
 *   W25_ReadDMA_Wait()  再配对调用收尾。animation.c 靠它把"下一批 QSPI 读"
 *                       与"本批 SPI 推屏"重叠起来。
 * ⚠ Start 与 Wait 必须配对; Start~Wait 之间 CPU 不得访问该缓冲区;
 *   buf 必须 4 字节对齐 (不满足时自动退回 CPU FIFO 搬运, 仍是阻塞实现)。
 *---------------------------------------------------------------------------*/
void  W25_Read(uint32_t addr, uint8_t *buf, uint32_t len);
void  W25_ReadFast(uint32_t addr, uint8_t *buf, uint32_t len);
void  W25_ReadQuad(uint32_t addr, uint8_t *buf, uint32_t len);
void  W25_ReadDMA_Start(uint32_t addr, uint8_t *buf, uint32_t len);
void  W25_ReadDMA_Wait(void);

/*---------------------------------------------------------------------------
 * 写 (唯一路径: 扇区首擦除 + 1 线页编程; 无 4 线页编程分支)
 *---------------------------------------------------------------------------*/
W25_Status_t W25_Write(uint32_t addr, const uint8_t *buf, uint32_t len);
W25_Status_t W25_WriteWithRetry(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry);
/* Streaming write for the pre-erased transfer area: page program +
 * read-back verify + retries, NO sector erase.  Only valid after the
 * destination range has been erased (CMD 0x20 / OTA staging erase). */
W25_Status_t W25_WriteStream(uint32_t addr, const uint8_t *buf, uint32_t len, uint8_t retry);

/*---------------------------------------------------------------------------
 * 擦除 (写入路径内部用扇区擦除; 区域擦除用 64KB 块加速)
 *---------------------------------------------------------------------------*/
W25_Status_t W25_SectorErase(uint32_t addr);      /* 4KB  */
W25_Status_t W25_BlockErase64K(uint32_t addr);    /* 64KB */
W25_Status_t W25_EraseArea(uint32_t start_addr, uint32_t end_addr);
W25_Status_t W25_EraseAreaWithRetry(uint32_t start_addr, uint32_t end_addr, uint8_t retry);

#endif /* __FLASH_W25Q64_H__ */
