#ifndef __OTA_META_H__
#define __OTA_META_H__

#include "config.h"
#include "crc32.h"
#include <string.h>

/*===========================================================================
 * 常驻 bootloader + 外部 Flash 暂存重装 (B8-OTA) —— 共享元数据格式
 *
 * 本文件被 **两个独立的构建** 同时包含:
 *   · 应用构建 (obj/):        User/ota.c 写 PENDING / 自采纳 COMMITTED;
 *   · bootloader 构建 (obj_boot/): Boot/boot_ota.c 读 PENDING、备份、搬写、
 *                              写 COMMITTED。
 * 因此格式、地址、CRC 口径必须只有这一份定义。任何字段/地址改动都要同时
 * 重跑 tools/ota_powerloss_sim.py 与在线自检 (见 _audit/R2_ONBOARD_CHECKLIST.md
 * 的 B8 小节)。
 *
 * ⚠ 本文件所有地址都是 **Data-Flash 相对地址** (0x0000~0x7FFF); 绝对基址由
 *   StdPeriphDriver/CH58x_flash.c 的 DATA_FLASH_ABS_BASE 统一换算, CH586M =
 *   **0x70000** (手册表 2-3; 0xF0000 是 CH587W/CH586W 960KB 档, 不适用)。
 *   页分配见 User/config.h: 0x2000 自检页 / 0x4000 KEY1 / 0x5000 元数据 /
 *   0x6000 boot 状态 / 0x7000 SN02+快照。**不要**把这里的相对地址改成绝对地址。
 *
 * 为什么要有"自校验记录 + 两态 + 日志槽":
 *   旧方案在 Data-Flash 里只写 16B (magic/size/crc/version), 且安装前先把
 *   magic 清掉。搬写中途掉电 → 元数据已没了、内部应用区已被擦了一半 →
 *   **没有任何信息能让下一次上电知道该重装什么**, 只能拆焊。
 *   本格式把"待安装 (PENDING)"做成一条**先落盘、后搬写**的完整记录, 并在
 *   安装成功后追加一条 COMMITTED; 记录自带 CRC32, 半写记录会被判无效;
 *   8 个 64B 槽组成追加日志, PENDING→COMMITTED 不需要先擦页 (擦页本身也有
 *   掉电窗口)。只有 8 槽写满才整页擦一次, 且那一刻内部应用区一定是已验证的。
 *
 * ⚠ 擦除/写入本页会长时间占用 Flash 控制器。调用方必须在**关中断**的临界区里
 *   做 (bootloader 全程关中断; app 侧见 ota.c 的 PFIC_DisableAllIRQ 包装)。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * OTA 元数据页 (Data-Flash 相对地址 0x5000 = 片上 0x75000) —— 8 槽追加日志
 *
 * 记录布局 (大端, 44B):
 *   0   u32 magic          "OTA2" = 0x4F544132
 *   4   u16 rec_ver        2
 *   6   u16 state          1 = PENDING, 2 = COMMITTED
 *   8   u32 seq            单调递增; 同一页内取最大者
 *   12  u32 src_addr       新固件暂存区 = FLASH_OTA_START
 *   16  u32 prev_addr      上一版备份区 = FLASH_OTA_BACKUP
 *   20  u32 img_size       新镜像字节数 (4 字节对齐; PENDING ≤ 暂存区 256KB,
 *                          COMMITTED 可来自 768KB 备份区, 上限为应用区 432KB)
 *   24  u32 img_crc32      OTA 镜像 CRC32 (含 app descriptor 的 crc 字段原值,
 *                          与 APP 0x10 头里的整包 CRC 同口径)
 *   28  u32 desc_crc32     **新镜像** app descriptor CRC32 (计算时把 descriptor
 *                          自身的 crc 字段当 0; bootloader 用它判断"内部应用区
 *                          是否与记录指向的镜像一致")
 *   32  u16 fw_version     APP 0x10 头里的 u16 (major<<8|minor, 不含 patch)
 *   34  u16 reserved       0
 *   36  u32 prev_crc32     **写 PENDING 时当前运行镜像**的 descriptor CRC32。
 *                          bootloader 用它识别"烧录座重刷了应用区, 但 Data-Flash
 *                          里还留着上一次 OTA 的 PENDING" —— 内部应用与
 *                          prev_crc32 不符时, 该 PENDING 已过期, 不能拿旧暂存
 *                          镜像覆盖刚烧的新应用。COMMITTED 记录此字段为 0。
 *   40  u32 rec_crc32      CRC32(bytes[0..39])
 *
 * 槽地址 = OTA_META_DATA_ADDR + slot * 64, slot = 0..7。
 * 擦除后页内全 0xFF; 只有**整槽 44B 全 0xFF**的槽才允许直接写 (Data-Flash
 * 只能 1→0 编程, 写过的槽必须等整页擦除才能复用)。
 *---------------------------------------------------------------------------*/
#define OTA_META_MAGIC        0x4F544132u   /* "OTA2" */
#define OTA_META_REC_VER      2u
#define OTA_META_SLOTS        8u
#define OTA_META_SLOT_SIZE    64u
#define OTA_META_REC_SIZE     44u
#define OTA_META_PAGE_SIZE    EEPROM_BLOCK_SIZE   /* 4096 */

#define OTA_META_OFF_MAGIC    0u
#define OTA_META_OFF_VER      4u
#define OTA_META_OFF_STATE    6u
#define OTA_META_OFF_SEQ      8u
#define OTA_META_OFF_SRC      12u
#define OTA_META_OFF_PREV     16u
#define OTA_META_OFF_SIZE     20u
#define OTA_META_OFF_IMG_CRC  24u
#define OTA_META_OFF_DESC_CRC 28u
#define OTA_META_OFF_FW_VER   32u
#define OTA_META_OFF_RESERVED 34u
#define OTA_META_OFF_PREV_CRC 36u
#define OTA_META_OFF_REC_CRC  40u

#define OTA_STATE_PENDING     1u
#define OTA_STATE_COMMITTED   2u

typedef struct {
    uint16_t state;
    uint32_t seq;
    uint32_t src_addr;
    uint32_t prev_addr;
    uint32_t img_size;
    uint32_t img_crc32;
    uint32_t desc_crc32;
    uint32_t prev_crc32;
    uint16_t fw_version;
} ota_meta_t;

/*---------------------------------------------------------------------------
 * 应用镜像描述符 (app descriptor) —— 固定在应用区 +0x100 (绝对地址 0x4100)
 *
 * 为什么需要它: bootloader 在**没有任何 Data-Flash 元数据**时 (产线首烧 /
 * 元数据页损坏 / 元数据被 app 擦掉后掉电) 也必须能判断内部应用区是否完整。
 * 描述符随镜像一起走: 烧录座烧合并 hex、OTA 搬写, 都会把它写到 0x4100。
 * 它由 tools/mk_image.py 在构建后打补丁 (镜像尺寸 + CRC), 源码里两个字段是 0。
 *
 * 布局 (32B, 大端):
 *   0   u32 magic        "APD2" = 0x41504432
 *   4   u16 desc_ver     1
 *   6   u16 fw_version   FW_VERSION_ENCODED (major<<8|minor)
 *   8   u32 image_size   应用镜像字节数 = 从 0x4000 到镜像末尾的连续跨度
 *   12  u32 image_crc32  CRC32(整个镜像, **计算时把本字段 4 字节当 0**)
 *   16  u32 flags        保留 (0)
 *   20  u8  reserved[12]
 *
 * ⚠ CRC 一定要"把本字段当 0"再算: 否则自指。bootloader 的
 *   CrcInternal(..., zero_desc_crc=1) 与 tools/mk_image.py 用同一口径。
 *   而 OTA 整包 CRC (img_crc32) 用 descriptor 打完补丁后的原值, 两者不同。
 *---------------------------------------------------------------------------*/
#define APP_DESC_ADDR         0x00004100u
#define APP_DESC_REL_ADDR     (APP_DESC_ADDR - APP_FLASH_BASE)   /* 0x100 */
#define APP_DESC_MAGIC        0x41504432u   /* "APD2" */
#define APP_DESC_VER          1u
#define APP_DESC_SIZE         32u

#define APP_DESC_OFF_MAGIC    0u
#define APP_DESC_OFF_VER      4u
#define APP_DESC_OFF_FW_VER   6u
#define APP_DESC_OFF_SIZE     8u
#define APP_DESC_OFF_CRC      12u
#define APP_DESC_OFF_FLAGS    16u
#define APP_DESC_OFF_RSVD     20u

typedef struct {
    uint32_t magic;
    uint16_t ver;
    uint16_t fw_version;
    uint32_t image_size;
    uint32_t image_crc32;
    uint32_t flags;
    uint8_t  reserved[12];
} ota_app_desc_t;

/*---------------------------------------------------------------------------
 * bootloader 启动状态页 (Data-Flash 相对地址 0x6000 = 片上 0x76000) —— 0x2A 对账用
 *
 * bootloader 每次"安装尝试 / 安装成功 / 无可用固件"写一条 32B 记录; app 在
 * main 里读取、折算进 g_errors (0x2A 上报) 后擦掉。记录只是**证据**, 不参与
 * 安装决策, 所以它写失败/掉电都不影响自愈。
 *
 * 布局 (32B, 大端):
 *   0   u32 magic      "BST2" = 0x42535432
 *   4   u16 rec_ver    1
 *   6   u16 flags      OTA_BOOT_FLAG_*
 *   8   u16 attempts   本次 OTA 会话的安装尝试次数 (app 写 PENDING 时清 0)
 *   10  u16 fw_version 目标/当前固件版本
 *   12  u32 seq
 *   16  u8  reserved[12]
 *   28  u32 rec_crc32  CRC32(bytes[0..27])
 *---------------------------------------------------------------------------*/
#define OTA_STATUS_ADDR       OTA_BOOT_STATUS_ADDR
#define OTA_STATUS_MAGIC      0x42535432u   /* "BST2" */
#define OTA_STATUS_REC_VER    1u
#define OTA_STATUS_SIZE       32u
#define OTA_STATUS_OFF_MAGIC  0u
#define OTA_STATUS_OFF_VER    4u
#define OTA_STATUS_OFF_FLAGS  6u
#define OTA_STATUS_OFF_ATTEMP 8u
#define OTA_STATUS_OFF_FWVER  10u
#define OTA_STATUS_OFF_SEQ    12u
#define OTA_STATUS_OFF_RSVD   16u
#define OTA_STATUS_OFF_RECCRC 28u

#define OTA_BOOT_FLAG_STAGING_BAD  0x0001u  /* 暂存镜像 CRC/描述符校验失败 */
#define OTA_BOOT_FLAG_BACKUP_USED  0x0002u  /* 本次从上一版备份区安装 (回滚) */
/* ⚠ INSTALL_OK / BACKUP_SKIP 是**证据位**, 不参与安装决策, 也没有 0x2A 映射
 * (R3-C U-03): app 的 BootStatusConsumeLocked() 只把"负向/回滚/重试"事件折算
 * 进 g_errors, 正向的"安装成功"与"内部应用无效时跳过备份"不计故障。保留写入
 * 是为了 WCH-Link 读 0x6000 状态页时能区分"正常安装/跳过备份"; 不要误以为
 * 它们会在 APP 上被对账。 */
#define OTA_BOOT_FLAG_INSTALL_OK   0x0004u  /* 本次安装并提交成功 (证据位) */
#define OTA_BOOT_FLAG_NO_FIRMWARE  0x0008u  /* 暂存/备份/内部都不可用 */
#define OTA_BOOT_FLAG_BACKUP_FAIL  0x0010u  /* 备份当前应用失败, 已放弃本次安装 */
#define OTA_BOOT_FLAG_COPY_FAIL    0x0020u  /* 擦写/回读校验失败 (PENDING 保留) */
#define OTA_BOOT_FLAG_COMMIT_FAIL  0x0040u  /* 镜像已验证, 但 COMMITTED 记录写失败 */
#define OTA_BOOT_FLAG_BACKUP_SKIP  0x0080u  /* 内部应用不可用, 跳过备份 (证据位) */
#define OTA_BOOT_FLAG_SOURCE_BAD   0x0200u  /* 暂存与备份都不可用 (内部应用有效, 已放弃升级) */
#define OTA_BOOT_FLAG_STALE_PENDING 0x0400u /* 内部应用已被重刷, Data-Flash 里的旧 PENDING 已过期 */
#define OTA_BOOT_FLAG_BAT_LOW       0x0800u /* R3-F: bootloader 安装前电量 <50%, 已放弃本次安装
                                             * (保持旧固件; 良性事件, app 消费时**不**计入 0x2A) */

typedef struct {
    uint16_t flags;
    uint16_t attempts;
    uint16_t fw_version;
    uint32_t seq;
} ota_boot_status_t;

/*---------------------------------------------------------------------------
 * 大端读写小工具 (与工程其它记录同风格: 逐字节拼, 不依赖 CPU 端序)
 *---------------------------------------------------------------------------*/
static inline uint16_t ota_rd16(const uint8_t *p)
{
    return (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
}

static inline uint32_t ota_rd32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}

static inline void ota_wr16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static inline void ota_wr32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static inline uint32_t ota_crc32_mem(const uint8_t *p, uint32_t len)
{
    return CRC32_Final(CRC32_Update(CRC32_Init(), p, len));
}

/*---------------------------------------------------------------------------
 * 元数据记录: 构造 / 解析 / 读最佳 / 追加
 *---------------------------------------------------------------------------*/

/* 构造一条 44B 记录 (含自身 CRC)。state = OTA_STATE_PENDING / COMMITTED。
 * prev_crc32: PENDING 填"当前运行镜像"的 descriptor CRC; COMMITTED 填 0。 */
static inline void ota_meta_build(uint8_t *rec, uint16_t state, uint32_t seq,
                                  uint32_t img_size, uint32_t img_crc32,
                                  uint32_t desc_crc32, uint32_t prev_crc32,
                                  uint16_t fw_version)
{
    memset(rec, 0, OTA_META_REC_SIZE);
    ota_wr32(rec + OTA_META_OFF_MAGIC,    OTA_META_MAGIC);
    ota_wr16(rec + OTA_META_OFF_VER,      OTA_META_REC_VER);
    ota_wr16(rec + OTA_META_OFF_STATE,    state);
    ota_wr32(rec + OTA_META_OFF_SEQ,      seq);
    ota_wr32(rec + OTA_META_OFF_SRC,      FLASH_OTA_START);
    ota_wr32(rec + OTA_META_OFF_PREV,     FLASH_OTA_BACKUP);
    ota_wr32(rec + OTA_META_OFF_SIZE,     img_size);
    ota_wr32(rec + OTA_META_OFF_IMG_CRC,  img_crc32);
    ota_wr32(rec + OTA_META_OFF_DESC_CRC, desc_crc32);
    ota_wr16(rec + OTA_META_OFF_FW_VER,   fw_version);
    ota_wr16(rec + OTA_META_OFF_RESERVED, 0);
    ota_wr32(rec + OTA_META_OFF_PREV_CRC, prev_crc32);
    ota_wr32(rec + OTA_META_OFF_REC_CRC,
             ota_crc32_mem(rec, OTA_META_OFF_REC_CRC));
}

/* 解析并做**完整自校验**; 返回 0 = 记录有效。半写/擦除中的记录一律 -1。 */
static inline int ota_meta_parse(const uint8_t *rec, ota_meta_t *m)
{
    uint32_t crc;

    if (ota_rd32(rec + OTA_META_OFF_MAGIC) != OTA_META_MAGIC) return -1;
    if (ota_rd16(rec + OTA_META_OFF_VER) != OTA_META_REC_VER) return -1;

    m->state = ota_rd16(rec + OTA_META_OFF_STATE);
    if (m->state != OTA_STATE_PENDING && m->state != OTA_STATE_COMMITTED) {
        return -1;
    }

    m->seq        = ota_rd32(rec + OTA_META_OFF_SEQ);
    m->src_addr   = ota_rd32(rec + OTA_META_OFF_SRC);
    m->prev_addr  = ota_rd32(rec + OTA_META_OFF_PREV);
    m->img_size   = ota_rd32(rec + OTA_META_OFF_SIZE);
    m->img_crc32  = ota_rd32(rec + OTA_META_OFF_IMG_CRC);
    m->desc_crc32 = ota_rd32(rec + OTA_META_OFF_DESC_CRC);
    m->prev_crc32 = ota_rd32(rec + OTA_META_OFF_PREV_CRC);
    m->fw_version = ota_rd16(rec + OTA_META_OFF_FW_VER);

    /* 记录自校验放在字段检查之前/之后都行 —— 先看 CRC 能把随机数据挡掉,
     * 但 CRC 本身也要先读出来, 所以这里先做字段范围检查再做 CRC, 报错更具体。 */
    if (m->src_addr  != FLASH_OTA_START)                 return -1;
    if (m->prev_addr != FLASH_OTA_BACKUP)                return -1;
    if (m->img_size == 0u)                               return -1;
    if ((m->img_size & 3u) != 0u)                        return -1;
    if (m->img_size > APP_FLASH_MAX_SIZE)                return -1;
    /* PENDING 的镜像一定来自暂存区, 受 256KB 暂存上限约束; COMMITTED 可能是
     * 从 768KB 备份区装回来的 (或产线首烧), 允许到应用区 432KB 上限。 */
    if (m->state == OTA_STATE_PENDING &&
        m->img_size > FLASH_OTA_STAGE_MAX)               return -1;

    crc = ota_rd32(rec + OTA_META_OFF_REC_CRC);
    if (crc != ota_crc32_mem(rec, OTA_META_OFF_REC_CRC)) return -1;

    return 0;
}

static inline uint32_t ota_meta_slot_addr(uint32_t slot)
{
    return OTA_META_DATA_ADDR + slot * OTA_META_SLOT_SIZE;
}

/* 读 8 个槽, 取 seq 最大的有效记录。返回 0 = 找到。 */
static inline int ota_meta_read_best(ota_meta_t *best)
{
    uint8_t rec[OTA_META_REC_SIZE] __attribute__((aligned(4)));
    int found = 0;
    uint32_t s;

    for (s = 0; s < OTA_META_SLOTS; s++) {
        ota_meta_t m;
        if (EEPROM_READ(ota_meta_slot_addr(s), rec, OTA_META_REC_SIZE) != 0) {
            continue;
        }
        if (ota_meta_parse(rec, &m) != 0) continue;
        if (!found || m.seq > best->seq) {
            *best = m;
            found = 1;
        }
    }
    return found ? 0 : -1;
}

static inline uint32_t ota_meta_next_seq(void)
{
    ota_meta_t m;
    uint32_t s;

    if (ota_meta_read_best(&m) != 0) return 1u;
    s = m.seq + 1u;
    return (s == 0u) ? 1u : s;      /* 理论上不会回绕, 防御 */
}

static inline int ota_meta_slot_is_erased(uint32_t slot)
{
    uint8_t rec[OTA_META_REC_SIZE] __attribute__((aligned(4)));
    uint32_t i;

    if (EEPROM_READ(ota_meta_slot_addr(slot), rec, OTA_META_REC_SIZE) != 0) {
        return 0;
    }
    for (i = 0; i < OTA_META_REC_SIZE; i++) {
        if (rec[i] != 0xFFu) return 0;
    }
    return 1;
}

/* 追加一条记录: 优先用全 0xFF 的空槽; 8 槽都写过时整页擦除后写槽 0。
 * ⚠ 整页擦除只能在"内部应用区已被验证/当前 app 正在运行"时调用
 *   (bootloader 的 COMMITTED、app 的自采纳), 不能用于 PENDING 的首次落盘
 *   —— 首次 PENDING 用 ota_meta_write_pending() 的"先擦后写"。 */
static inline int ota_meta_append(const uint8_t *rec, uint32_t *out_slot)
{
    uint32_t s;

    for (s = 0; s < OTA_META_SLOTS; s++) {
        if (!ota_meta_slot_is_erased(s)) continue;
        if (EEPROM_WRITE(ota_meta_slot_addr(s), (void *)rec, OTA_META_REC_SIZE) != 0) {
            return -1;
        }
        if (out_slot != NULL) *out_slot = s;
        return 0;
    }

    /* 日志满: 擦整页再写槽 0。调用点保证此刻内部应用区是已知可用的。 */
    if (EEPROM_ERASE(OTA_META_DATA_ADDR, OTA_META_PAGE_SIZE) != 0) return -1;
    if (EEPROM_WRITE(ota_meta_slot_addr(0), (void *)rec, OTA_META_REC_SIZE) != 0) {
        return -1;
    }
    if (out_slot != NULL) *out_slot = 0;
    return 0;
}

/* 首次写 PENDING: 先擦整页 (旧 COMMITTED 作废), 再写槽 0。 */
static inline int ota_meta_write_pending(const uint8_t *rec)
{
    if (EEPROM_ERASE(OTA_META_DATA_ADDR, OTA_META_PAGE_SIZE) != 0) return -1;
    if (EEPROM_WRITE(ota_meta_slot_addr(0), (void *)rec, OTA_META_REC_SIZE) != 0) {
        return -1;
    }
    return 0;
}

/*---------------------------------------------------------------------------
 * app descriptor: 解析 / 读内部 (0x4100) / 读任意 RAM 缓冲
 *---------------------------------------------------------------------------*/
static inline int ota_app_desc_parse(const uint8_t *d, ota_app_desc_t *out)
{
    out->magic       = ota_rd32(d + APP_DESC_OFF_MAGIC);
    out->ver         = ota_rd16(d + APP_DESC_OFF_VER);
    out->fw_version  = ota_rd16(d + APP_DESC_OFF_FW_VER);
    out->image_size  = ota_rd32(d + APP_DESC_OFF_SIZE);
    out->image_crc32 = ota_rd32(d + APP_DESC_OFF_CRC);
    out->flags       = ota_rd32(d + APP_DESC_OFF_FLAGS);
    memcpy(out->reserved, d + APP_DESC_OFF_RSVD, sizeof(out->reserved));

    if (out->magic != APP_DESC_MAGIC) return -1;
    if (out->ver != APP_DESC_VER) return -1;
    /* 镜像至少要覆盖到 descriptor 末尾 (0x120), 否则 descriptor 不会被
     * 搬进内部应用区, bootloader 后面一定判无效。 */
    if (out->image_size < APP_DESC_REL_ADDR + APP_DESC_SIZE) return -1;
    if ((out->image_size & 3u) != 0u) return -1;
    if (out->image_size > APP_FLASH_MAX_SIZE) return -1;
    if (APP_FLASH_BASE + out->image_size > APP_FLASH_LIMIT) return -1;

    return 0;
}

/* 直接从内部 Flash 的固定地址 0x4100 读 (不经过 g_app_desc 符号, 防止编译器
 * 把 patched 前的 0 常量折进来)。 */
static inline int ota_app_desc_read_internal(ota_app_desc_t *out)
{
    uint8_t d[APP_DESC_SIZE];
    memcpy(d, (const void *)APP_DESC_ADDR, APP_DESC_SIZE);
    return ota_app_desc_parse(d, out);
}

/*---------------------------------------------------------------------------
 * bootloader 启动状态记录: 读 / 写 / 擦
 *---------------------------------------------------------------------------*/
static inline int ota_status_parse(const uint8_t *rec, ota_boot_status_t *st)
{
    if (ota_rd32(rec + OTA_STATUS_OFF_MAGIC) != OTA_STATUS_MAGIC) return -1;
    if (ota_rd16(rec + OTA_STATUS_OFF_VER) != OTA_STATUS_REC_VER) return -1;
    if (ota_rd32(rec + OTA_STATUS_OFF_RECCRC) !=
        ota_crc32_mem(rec, OTA_STATUS_OFF_RECCRC)) {
        return -1;
    }
    st->flags      = ota_rd16(rec + OTA_STATUS_OFF_FLAGS);
    st->attempts   = ota_rd16(rec + OTA_STATUS_OFF_ATTEMP);
    st->fw_version = ota_rd16(rec + OTA_STATUS_OFF_FWVER);
    st->seq        = ota_rd32(rec + OTA_STATUS_OFF_SEQ);
    return 0;
}

static inline int ota_status_read(ota_boot_status_t *st)
{
    uint8_t rec[OTA_STATUS_SIZE] __attribute__((aligned(4)));
    if (EEPROM_READ(OTA_STATUS_ADDR, rec, OTA_STATUS_SIZE) != 0) return -1;
    return ota_status_parse(rec, st);
}

static inline int ota_status_write(const ota_boot_status_t *st)
{
    uint8_t rec[OTA_STATUS_SIZE] __attribute__((aligned(4)));

    memset(rec, 0, sizeof(rec));
    ota_wr32(rec + OTA_STATUS_OFF_MAGIC, OTA_STATUS_MAGIC);
    ota_wr16(rec + OTA_STATUS_OFF_VER,   OTA_STATUS_REC_VER);
    ota_wr16(rec + OTA_STATUS_OFF_FLAGS, st->flags);
    ota_wr16(rec + OTA_STATUS_OFF_ATTEMP, st->attempts);
    ota_wr16(rec + OTA_STATUS_OFF_FWVER, st->fw_version);
    ota_wr32(rec + OTA_STATUS_OFF_SEQ,   st->seq);
    ota_wr32(rec + OTA_STATUS_OFF_RECCRC,
             ota_crc32_mem(rec, OTA_STATUS_OFF_RECCRC));

    if (EEPROM_ERASE(OTA_STATUS_ADDR, EEPROM_BLOCK_SIZE) != 0) return -1;
    if (EEPROM_WRITE(OTA_STATUS_ADDR, rec, OTA_STATUS_SIZE) != 0) return -1;
    return 0;
}

static inline int ota_status_clear(void)
{
    return (EEPROM_ERASE(OTA_STATUS_ADDR, EEPROM_BLOCK_SIZE) == 0) ? 0 : -1;
}

/* 结构体尺寸/偏移的编译期校验 (布局是跨构建契约, 不能靠注释) */
typedef char ota_meta_desc_size_check[(sizeof(ota_app_desc_t) == APP_DESC_SIZE) ? 1 : -1];
typedef char ota_meta_desc_crc_off_check[(APP_DESC_OFF_CRC == 12u) ? 1 : -1];
typedef char ota_meta_rec_crc_off_check[(OTA_META_OFF_REC_CRC == 40u) ? 1 : -1];
typedef char ota_meta_rec_size_check[(OTA_META_OFF_REC_CRC + 4u == OTA_META_REC_SIZE) ? 1 : -1];

#endif /* __OTA_META_H__ */
