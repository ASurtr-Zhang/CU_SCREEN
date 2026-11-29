#ifndef __OTA_H__
#define __OTA_H__

#include "config.h"
#include "ota_meta.h"

/*===========================================================================
 * OTA (B8-OTA): 应用只负责"收包 + 写 PENDING 元数据 + 复位", 安装交给
 * 常驻 bootloader。
 *
 *   应用侧 (本文件):
 *     1. APP 把**应用镜像**传到外置 Flash 暂存区 (FLASH_OTA_START);
 *     2. 收尾 CRC32 通过、电量 >=50% 后, 写一条 PENDING 元数据 (含镜像
 *        size/CRC、app descriptor CRC、版本) 并复位;
 *     3. **不再擦写内部 CodeFlash** —— 搬写期间掉电不会伤到当前应用。
 *
 *   bootloader 侧 (Boot/boot_ota.c):
 *     校验暂存镜像 → 备份当前内部应用到 FLASH_OTA_BACKUP → 擦 0x4000 起
 *     的应用区 → 逐页搬入 → 回读校验 → 写 COMMITTED → 跳 0x4000。
 *     任一步失败/掉电, PENDING 仍在, 下次上电重来。
 *
 * 旧单 bank 路径 (OTA_BootloaderCheck / OTA_InstallStaged) **已删除**:
 * 它们从 0x0000 起擦写, 会擦掉正在执行的代码, 且先清 Magic 再搬写 ——
 * 掉电即无元数据、无完整应用、无 bootloader, 只能拆焊。不要保留"兼容开关"。
 *===========================================================================*/

/* 上电自检 (在 main 里、BLE/LCD 初始化之前调用):
 *   · 读取 bootloader 留下的启动状态并折算进 g_errors (0x2A 可对账), 然后擦除;
 *   · 元数据缺失/过期时, 用 app descriptor 自采纳一条 COMMITTED, 让下一次
 *     bootloader 有据可查; 若 PENDING 指向的正是当前运行镜像, 补写 COMMITTED
 *     (覆盖"镜像已验证但 COMMITTED 写失败/掉电"的窗口)。 */
void OTA_AppBootCheck(void);

/* 写 PENDING 元数据 (不含复位)。返回 0 成功; 非 0 时调用方应回 NACK 且**不要**
 * 复位 —— 旧应用保持完整, 本次升级作废。
 * ⚠ 本函数只写 Data-Flash, 不碰内部应用区。 */
int OTA_Finalize(uint32_t fw_size, uint32_t fw_crc32, uint16_t fw_version);

#endif /* __OTA_H__ */
