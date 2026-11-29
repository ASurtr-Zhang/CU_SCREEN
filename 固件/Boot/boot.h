#ifndef __BOOT_H__
#define __BOOT_H__

#include "config.h"
#include "ota_meta.h"

/*===========================================================================
 * 常驻 bootloader (0x0000~0x3FFF) 内部接口
 *
 * 约束: 本目录只允许链接"不依赖 BLE/动画/文件系统"的最小源集合
 * (见 obj_boot/makefile)。bootloader 的任何代码都不得调用应用侧
 * OTA_* / ANIM_* / PROTOCOL_* —— 那些符号不在 boot 构建里。
 *===========================================================================*/

/* 跳转到应用入口 0x4000。关中断、停 SysTick、清 PFIC 使能后直接 jr,
 * 不返回。应用 startup 自己会设 sp/gp/向量基址并 mret 到 main。 */
void BootJumpApp(void) __attribute__((noreturn));

/* 无可用固件页: 点屏显示 "NO FIRMWARE / NO BLE / NO OTA / REPROGRAM ONLY /
 * USE BURN FIXTURE / MERGED HEX / SWD PB14 NC" + 实际故障原因 (外部 Flash 初始化
 * 超时 / 时钟回退) + BOOT 版本/build id, 然后停留 (每 0.5s 喂狗, 不静默死循环)。
 * 该状态**没有 BLE、没有 OTA 通道**: PB14 SWD 本板未引出, 唯一恢复方式是
 * 烧录座重烧 obj_boot/CUSO4_CH586M_merged.hex (bootloader 区本身是好的)。
 * reason: BOOT_NF_REASON_* 位或; 0 = 由函数自己读取运行时原因。不返回。 */
#define BOOT_NF_REASON_W25   0x01u    /* 外部 Flash 初始化超时 (装不了) */
#define BOOT_NF_REASON_CLK   0x02u    /* HSE 失败, 已回退 HSI 48MHz */
void BootNoFirmware(uint8_t reason) __attribute__((noreturn));

/* 校验内部应用区 [0x4000, 0x4000+desc->image_size) 的 descriptor CRC。 */
int BootAppValidInternal(ota_app_desc_t *desc);

/* 内部应用区是否已经是 PENDING 记录指向的新镜像 (整包 CRC + descriptor
 * CRC 两项都对上)。用于"回读校验完成但 COMMITTED 写失败/掉电"的收尾。 */
int BootAppTargetMatches(const ota_meta_t *meta);

/* 用 meta 记录本身写一条 COMMITTED (不再动应用区)。返回 0 成功。 */
int BootCommitFromMeta(const ota_meta_t *meta);

/* 用**当前内部应用**的 descriptor 写一条 COMMITTED (整包 CRC 现算)。
 * 用于: 内部应用有效但 PENDING 过期/源镜像不可用/CopyImage 失败回退/低电
 * 放弃安装。返回 0 = 写入并回读校验通过。R3-C U-04: 补上本原型。 */
int BootCommitFromDesc(const ota_app_desc_t *desc);

/* 内部已是 PENDING 目标镜像时的快速收尾: 记一次状态 (attempts+1) 后写
 * COMMITTED 并跳转。用于"回读校验完成但 COMMITTED 未落盘"的掉电窗口,
 * 让 app 的 0x2A 仍能对账到这次自愈。不初始化 QSPI、不搬写。 */
void OTA_BootSelfHeal(const ota_meta_t *meta) __attribute__((noreturn));

/* PENDING 安装流程: 选源 (暂存/备份) → 备份当前应用 → 擦/写/回读校验 →
 * 写 COMMITTED → 跳应用。返回仅表示"无可用固件", 由 main 显示提示页。 */
void OTA_BootInstall(const ota_meta_t *meta);

/* 无元数据时的恢复: 内部应用有效则自采纳并跳转; 否则尝试从暂存/备份的
 * descriptor 安装; 都不行则返回 (main 显示无固件页)。 */
void OTA_BootRecoverNoMeta(void);

/*---------------------------------------------------------------------------
 * R3-F 安装电量门禁 (R3-A #13)
 *
 * BootBatteryOk(): 用与 app 相同的 ADC 通道/换算 (PA5=AIN1, 1:2 分压, 0dB PGA)
 *   读电池电压, 返回 1 = ≥ PWR_OTA_MIN_MV(3750mV, 即 app 的 50% 口径)。
 *   不链接 battery.c (bootloader 保持最小源集合), 只复制"读电压"这一小段。
 * BootBatteryLow(): 低电时点屏提示 → 放弃本次安装 → 内部应用有效则提交当前
 *   应用并跳转 (保持旧固件, 用户需重新 OTA); 内部应用无效则停在提示页
 *   (每 0.5s 喂狗), PENDING 保留, 充电后重新上电再装。不返回。
 *---------------------------------------------------------------------------*/
int  BootBatteryOk(void);

/* [V4.8.40] OTA-BOOT install progress page: "UPDATING / label / xx% /
 * DO NOT POWER OFF".  First call initialises the panel and backlight. */
void BootInstallProgress(const char *label, uint8_t pct);
void BootBatteryLow(void) __attribute__((noreturn));

#endif /* __BOOT_H__ */
