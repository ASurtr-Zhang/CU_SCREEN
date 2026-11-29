#ifndef __BOOT_VERSION_H__
#define __BOOT_VERSION_H__

/*===========================================================================
 * 常驻 bootloader 版本 / 构建指纹 (B8-OTA)
 *
 * ⚠ 这个版本号**独立于 APP/FW 版本**:
 *   · 应用版本 = config.h 的 FW_VERSION_* = 4.11.17 (与 APP 同一 TAG);
 *   · bootloader 只在产线首烧/合并 hex 时写入一次, 之后 OTA 只更新 0x4000
 *     起的应用区, **不会**更新 bootloader。因此 bootloader 的版本/构建指纹
 *     必须能单独上报 (无固件页) 与单独核对 (上板清单 B8)。
 *
 * 指纹保持为**静态常量**而不是 __DATE__/__TIME__: 保证同一份源码重复构建
 * 得到同一个 hex/md5 (发布资产可复现)。改动 bootloader 时必须手动递增
 * BOOT_VERSION_* 并更新 BOOT_BUILD_ID。
 *===========================================================================*/
#define BOOT_VERSION_MAJOR   1
#define BOOT_VERSION_MINOR   0
#define BOOT_VERSION_PATCH   0

#define BOOT_VERSION_STR     "BOOT V1.0.0"
#define BOOT_BUILD_ID        "B8-OTA-20261018"

#endif /* __BOOT_VERSION_H__ */
