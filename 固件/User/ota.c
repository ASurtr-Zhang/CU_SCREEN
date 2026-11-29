#include "ota.h"
#include "debug.h"
#include "flash_w25q64.h"     /* OTA_Finalize 要回读暂存镜像的 descriptor/CRC */

/*===========================================================================
 * OTA 应用侧 (B8-OTA) —— 只写 PENDING, 不搬内部 Flash
 *
 * 旧实现 (V4.11.17 及以前) 在 OTA_BootloaderCheck() 里:
 *   ① 读 Data-Flash 的 16B 元数据;
 *   ② 校验外置 Flash 暂存镜像 CRC32;
 *   ③ **先擦掉元数据页** (Meta_Clear);
 *   ④ 从 0x0000 起逐扇区擦内部 CodeFlash、逐页写新镜像, 再复位。
 * 第 ④ 步擦掉的正是**正在执行的代码** (包括 OTA_InstallStaged 自己的循环),
 * 且第 ③ 步之后掉电就同时失去"待安装信息"与"完整应用"—— 没有任何恢复
 * 通道 (本板 SWD/USB/UART 全部不可用), 只能拆焊。这不是概率问题, 是设计缺陷。
 *
 * 现在:
 *   · 内部 CodeFlash 最低 16KB 是常驻 bootloader (0x0000~0x3FFF), 永不擦;
 *   · 应用从 0x4000 起, 擦写范围只有 0x4000~0x6FFFF;
 *   · 应用收完包后只写一条 **PENDING** 元数据 (见 ota_meta.h) 并复位;
 *   · 备份、擦写、回读校验、COMMITTED 全部由 bootloader 完成。
 *
 * 本文件仍然负责:
 *   · OTA_Finalize()  —— 写 PENDING (唯一会写 Data-Flash 的 OTA 路径);
 *   · OTA_AppBootCheck() —— 启动时消费 bootloader 状态 (0x2A 对账)、
 *     用 app descriptor 自采纳/修正 COMMITTED 记录。
 * 内部 CodeFlash 的擦写函数 (FLASH_ROM_ERASE_SECTOR / FLASH_ROM_WRITE) 在本文件
 * **一个都不再出现** —— 应用侧没有第二条安装路径。
 *===========================================================================*/

/*---------------------------------------------------------------------------
 * 应用镜像描述符对象 —— 由 Link.ld 放进 .init 的 +0x100 (绝对地址 0x4100)
 *
 * ⚠ 这里必须是**大端字节数组**, 不是 `ota_app_desc_t` 结构体:
 *   结构体按 CPU 端序 (小端) 落盘, 而 bootloader/tools/mk_image.py 按大端解析,
 *   会读出 magic "APD2" 的反序 (0x32445041)。记录格式跨构建, 不能依赖端序。
 * ⚠ image_size / image_crc32 初值是 0, 构建后由 tools/mk_image.py 在**发布
 *   hex** 里打补丁。运行时读取一律走 ota_app_desc_read_internal() 的绝对地址,
 *   不读这个符号 —— 否则编译器会把初值 0 常量折叠进代码。
 * ⚠ 不要把它改成 static: Link.ld 的 KEEP(*(.app_desc)) 需要它留在 .app_desc 段。
 *---------------------------------------------------------------------------*/
#define APP_DESC_BYTE(v, sh) ((uint8_t)(((uint32_t)(v) >> (sh)) & 0xFFu))
__attribute__((section(".app_desc"), used, aligned(4)))
const uint8_t g_app_desc[APP_DESC_SIZE] = {
    /* 0  magic = "APD2" (大端) */
    APP_DESC_BYTE(APP_DESC_MAGIC, 24), APP_DESC_BYTE(APP_DESC_MAGIC, 16),
    APP_DESC_BYTE(APP_DESC_MAGIC, 8),  APP_DESC_BYTE(APP_DESC_MAGIC, 0),
    /* 4  desc_ver = 1 (大端) */
    APP_DESC_BYTE(APP_DESC_VER, 8), APP_DESC_BYTE(APP_DESC_VER, 0),
    /* 6  fw_version = FW_VERSION_ENCODED (大端) */
    APP_DESC_BYTE(FW_VERSION_ENCODED, 8), APP_DESC_BYTE(FW_VERSION_ENCODED, 0),
    /* 8  image_size (patched) */
    0, 0, 0, 0,
    /* 12 image_crc32 (patched) */
    0, 0, 0, 0,
    /* 16 flags = 0 */
    0, 0, 0, 0,
    /* 20 reserved[12] */
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
};
#undef APP_DESC_BYTE

/*---------------------------------------------------------------------------
 * 计算内部应用区 [0x4000, 0x4000+size) 的 CRC32
 *
 * zero_desc_crc = 1 时把 descriptor 的 image_crc32 字段 (0x410C..0x410F) 当 0,
 * 与 app descriptor / tools/mk_image.py 的口径一致。
 * zero_desc_crc = 0 时按 flash 原样算, 与 OTA 整包 CRC / 安装回读校验一致。
 *
 * 逐 256B 读取: 兼容 4 字节对齐/长度约束, 也避免在栈上放 190KB。
 *---------------------------------------------------------------------------*/
static uint32_t AppImageCrc(uint32_t size, int zero_desc_crc)
{
    uint8_t  buf[256] __attribute__((aligned(4)));
    uint32_t crc = CRC32_Init();
    uint32_t off = 0;
    const uint32_t zoff = APP_DESC_REL_ADDR + APP_DESC_OFF_CRC;

    while (off < size) {
        uint32_t chunk = size - off;
        uint32_t i;

        if (chunk > sizeof(buf)) chunk = sizeof(buf);
        memcpy(buf, (const void *)(uintptr_t)(APP_FLASH_BASE + off), chunk);

        if (zero_desc_crc) {
            for (i = 0; i < chunk; i++) {
                uint32_t a = off + i;
                if (a >= zoff && a < zoff + 4u) buf[i] = 0u;
            }
        }
        crc = CRC32_Update(crc, buf, chunk);
        off += chunk;
    }
    return CRC32_Final(crc);
}

static int MetaRecordMatches(const ota_meta_t *m, uint16_t state, uint32_t seq,
                             uint32_t img_size, uint32_t img_crc,
                             uint32_t desc_crc, uint32_t prev_crc)
{
    return (m->state == state &&
            m->seq == seq &&
            m->img_size == img_size &&
            m->img_crc32 == img_crc &&
            m->desc_crc32 == desc_crc &&
            m->prev_crc32 == prev_crc) ? 0 : -1;
}

/* 在**已关中断**的临界区里, 把当前 app descriptor 写成一条 COMMITTED。
 * 用于: 首次上电自采纳 / PENDING 指向的就是当前运行镜像 / 过期 COMMITTED 修正。
 * 返回 0 = 写入并回读校验通过。 */
static int MetaCommitFromDescLocked(const ota_app_desc_t *desc)
{
    uint8_t  rec[OTA_META_REC_SIZE] __attribute__((aligned(4)));
    ota_meta_t best;
    uint32_t seq = ota_meta_next_seq();
    uint32_t img_crc = AppImageCrc(desc->image_size, 0);

    ota_meta_build(rec, OTA_STATE_COMMITTED, seq,
                   desc->image_size, img_crc, desc->image_crc32, 0u,
                   desc->fw_version);

    if (ota_meta_append(rec, NULL) != 0) return -1;
    if (ota_meta_read_best(&best) != 0) return -1;
    return MetaRecordMatches(&best, OTA_STATE_COMMITTED, seq,
                             desc->image_size, img_crc, desc->image_crc32, 0u);
}

/*---------------------------------------------------------------------------
 * 消费 bootloader 状态页 (0x2A 对账)
 *
 * 记录只是"发生过什么"的证据, 不参与安装决策。映射到 g_errors 的既有九项:
 *   · attempts >= 2        → flash_verify_errors++  ("掉电后第二次才装成")
 *   · STAGING_BAD          → ota_crc32_fails++      ("暂存镜像 CRC 失败")
 *   · BACKUP_USED          → flash_verify_errors++  ("回滚到上一版")
 *   · BACKUP_FAIL/COPY_FAIL/COMMIT_FAIL → flash_verify_errors++
 *   · NO_FIRMWARE          → flash_verify_errors++  ("无可用固件")
 * 读完立即擦除, 避免下次上电重复计数。
 *---------------------------------------------------------------------------*/
static void BootStatusConsumeLocked(void)
{
    ota_boot_status_t st;

    if (ota_status_read(&st) != 0) return;

    /* 烧录座重刷应用区后旧 PENDING 被判过期: 这是生产线动作, 不是故障,
     * 不能把上一次 OTA 留下的 attempts 算进 0x2A。 */
    if (st.flags & OTA_BOOT_FLAG_STALE_PENDING) {
        (void)ota_status_clear();
        return;
    }

    if (st.attempts >= 2u) g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_STAGING_BAD) g_errors.ota_crc32_fails++;
    if (st.flags & OTA_BOOT_FLAG_BACKUP_USED) g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_BACKUP_FAIL) g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_COPY_FAIL)   g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_COMMIT_FAIL) g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_SOURCE_BAD)  g_errors.flash_verify_errors++;
    if (st.flags & OTA_BOOT_FLAG_NO_FIRMWARE) g_errors.flash_verify_errors++;
    /* OTA_BOOT_FLAG_BAT_LOW: R3-F 新增, **良性事件** —— 低电时 bootloader
     * 主动放弃安装并保持旧固件, 不是故障; 0x2A 不加计数, 这里也不处理。
     * 记录只是一个"这次为什么没升级"的证据 (调试器可读 0x6000 页)。 */

    (void)ota_status_clear();
}

/*---------------------------------------------------------------------------
 * 上电自检 (见 ota.h 的契约)
 *---------------------------------------------------------------------------*/
void OTA_AppBootCheck(void)
{
    ota_app_desc_t desc;
    ota_meta_t     meta;
    int            desc_ok;
    int            has_meta;

    /* 本函数会读/擦 Data-Flash; EEPROM_* 是 .highcode (RAM 执行) 的库函数,
     * 但中断 ISR 仍会从 Flash 取指。启动阶段先整体关中断, 结束再恢复。 */
    PFIC_DisableAllIRQ();

    desc_ok  = (ota_app_desc_read_internal(&desc) == 0);
    has_meta = (ota_meta_read_best(&meta) == 0);

    /* R3-C L-08: "无元数据 + 内部 descriptor 有效"是烧录座重烧 merged hex 后的
     * 典型首启状态。此时 0x6000 里残留的 NO_FIRMWARE/attempts 是**修复前**的
     * 痕迹 (CodeFlash 重烧不会擦 Data-Flash), 不能凭空给这台机器记一次故障。
     * 先清掉状态页, 其余情况才走正常折算 (0x2A 可对账)。 */
    if (!has_meta && desc_ok) {
        (void)ota_status_clear();
    } else {
        BootStatusConsumeLocked();
    }

    if (!desc_ok) {
        /* 正常不可能: bootloader 只在 descriptor 校验通过后才跳转。
         * 计入错误, 不做任何写操作 (没有可信尺寸/CRC 可以写)。 */
        g_errors.flash_verify_errors++;
        PFIC_EnableAllIRQ();
        return;
    }

    if (!has_meta) {
        /* 产线首烧 (合并 hex) 或元数据页被擦后掉电: 当前镜像显然可运行,
         * 用 descriptor 自采纳一条 COMMITTED, 供后续 bootloader 校验。 */
        (void)MetaCommitFromDescLocked(&desc);
    } else if (meta.state == OTA_STATE_PENDING) {
        /* bootloader 只在两种情况下会跳到一个仍带 PENDING 的应用:
         *   · 镜像已验证但 COMMITTED 记录写失败/掉电;
         *   · 两份外部镜像都坏, bootloader 回滚到当前应用 (它应先提交 COMMITTED,
         *     这里再兜一次)。
         * 只有 PENDING 指向的确实是**当前运行的镜像**才补 COMMITTED; 否则保留
         * PENDING 让下一次上电继续尝试安装。 */
        if (meta.img_size == desc.image_size &&
            meta.desc_crc32 == desc.image_crc32 &&
            AppImageCrc(desc.image_size, 0) == meta.img_crc32) {
            (void)MetaCommitFromDescLocked(&desc);
        }
    } else {
        /* COMMITTED 与当前镜像不一致 (典型: 用烧录座重刷了应用区, 但
         * Data-Flash 里还留着上一台的旧记录): 以正在运行的镜像为准重写。 */
        if (meta.img_size != desc.image_size ||
            meta.desc_crc32 != desc.image_crc32) {
            (void)MetaCommitFromDescLocked(&desc);
        }
    }

    PFIC_EnableAllIRQ();
}

/*---------------------------------------------------------------------------
 * 校验外置 Flash 暂存镜像, 并读出**新镜像自己的** descriptor
 *
 * 为什么 PENDING 里的 desc_crc32 不能取"当前运行镜像"的 descriptor CRC:
 *   bootloader 在擦内部应用区之前, 要先用 meta->desc_crc32 判断暂存镜像
 *   是否就是"记录指向的那个可启动镜像"; 如果这里填的是旧应用的 CRC, 新镜像
 *   的 descriptor 永远对不上, 每次安装都会在选源阶段被判坏。
 *   所以必须从暂存区 0x100 处读新 descriptor, 并用它的 image_crc32 入记录。
 *
 * 一次读完整暂存镜像, 同时算两个 CRC:
 *   · as_is  = 与 APP 0x10 头的整包 CRC 同口径 (descriptor 字段取原值);
 *   · zeroed = 与 app descriptor 的 image_crc32 同口径 (字段当 0)。
 * 两个都对上才允许写 PENDING。这样"暂存镜像在 BLE 收完后损坏"也会在
 * 复位前被拦住, 不会等到 bootloader 才发现。
 *---------------------------------------------------------------------------*/
static void ZeroDescBytes(uint8_t *buf, uint32_t rel_off, uint32_t len)
{
    const uint32_t z = APP_DESC_REL_ADDR + APP_DESC_OFF_CRC;
    uint32_t i;

    for (i = 0; i < len; i++) {
        uint32_t a = rel_off + i;
        if (a >= z && a < z + 4u) buf[i] = 0u;
    }
}

static int ValidateStagedImage(uint32_t fw_size, uint32_t fw_crc32,
                               ota_app_desc_t *out)
{
    uint8_t  raw[APP_DESC_SIZE];
    uint8_t  buf[256] __attribute__((aligned(4)));
    uint8_t  zbuf[256] __attribute__((aligned(4)));
    uint32_t c_as = CRC32_Init();
    uint32_t c_z  = CRC32_Init();
    uint32_t off  = 0;

    memset(raw, 0xFF, sizeof(raw));
    W25_ReadFast(FLASH_OTA_START + APP_DESC_REL_ADDR, raw, sizeof(raw));
    if (ota_app_desc_parse(raw, out) != 0) return -1;

    /* 发布的规范化 hex 里 descriptor 的 image_size 就是镜像跨度;
     * 0x10 头里的 fw_size 必须与它逐字节一致。 */
    if (out->image_size != fw_size) return -1;

    while (off < fw_size) {
        uint32_t chunk = fw_size - off;
        if (chunk > sizeof(buf)) chunk = sizeof(buf);

        W25_ReadFast(FLASH_OTA_START + off, buf, chunk);
        memcpy(zbuf, buf, chunk);
        ZeroDescBytes(zbuf, off, chunk);

        c_as = CRC32_Update(c_as, buf, chunk);
        c_z  = CRC32_Update(c_z, zbuf, chunk);
        off += chunk;
    }

    if (CRC32_Final(c_as) != fw_crc32) return -1;
    if (CRC32_Final(c_z)  != out->image_crc32) return -1;
    return 0;
}

/*---------------------------------------------------------------------------
 * 写 PENDING 元数据 (不复位)
 *
 * 调用前提: BLE 收尾 CRC32 已通过、电量门禁已过、暂存镜像完整。
 * 这里只写 Data-Flash; 即使写一半掉电, 内部应用区也一字节未动, 旧应用照常启动。
 * 返回 0 后调用方先回 ACK, 再 Delay_Ms(100) + SYS_ResetExecute()。
 *---------------------------------------------------------------------------*/
int OTA_Finalize(uint32_t fw_size, uint32_t fw_crc32, uint16_t fw_version)
{
    uint8_t        rec[OTA_META_REC_SIZE] __attribute__((aligned(4)));
    ota_app_desc_t staged;
    ota_app_desc_t cur;
    ota_meta_t     best;
    int            rc;

    if (fw_size == 0u) return -1;
    if ((fw_size & 3u) != 0u) return -1;                 /* 内部写要求 4B 对齐 */
    if (fw_size > FLASH_OTA_STAGE_MAX) return -1;        /* 暂存区 256KB 硬上限 */

    /* 当前运行镜像的 descriptor CRC 要带进 PENDING: bootloader 用它在安装
     * 前确认"内部应用确实是发起本次 OTA 的那个应用"; 若烧录座重刷过应用区,
     * 旧 PENDING 会被判过期, 不会用旧暂存镜像覆盖刚烧的新应用。 */
    if (ota_app_desc_read_internal(&cur) != 0) return -1;

    /* 关键: PENDING 里的 desc_crc32 必须是**新镜像**的 descriptor CRC,
     * 不是当前运行应用的。从暂存区 0x100 读新 descriptor, 并把整包 CRC 与
     * descriptor CRC 都复验一遍 (BLE 收尾已算过整包 CRC, 这里防"收完后外部
     * Flash 出错"与"发来的不是发布 hex")。 */
    if (ValidateStagedImage(fw_size, fw_crc32, &staged) != 0) return -1;
    if (staged.fw_version != fw_version) return -1;      /* 头里的版本与镜像不符 */

    /* seq 取"当前页内最大 +1", 而不是固定 1:
     *   ota_meta_write_pending() 会先整页擦除, 理论上擦完就是空页; 但擦除
     *   中途掉电可能留下**部分旧记录** (带更大的 seq)。若新 PENDING 写死
     *   seq=1, bootloader 的 read_best 会选中旧 COMMITTED, 新升级被静默忽略。
     *   先读旧 seq 再加一, 即使旧记录残留也压不过新 PENDING。 */
    PFIC_DisableAllIRQ();

    {
        uint32_t pseq = ota_meta_next_seq();
        ota_meta_build(rec, OTA_STATE_PENDING, pseq,
                       fw_size, fw_crc32, staged.image_crc32, cur.image_crc32,
                       fw_version);

        rc = ota_meta_write_pending(rec);
        if (rc == 0) {
            if (ota_meta_read_best(&best) != 0 ||
                MetaRecordMatches(&best, OTA_STATE_PENDING, pseq,
                                  fw_size, fw_crc32, staged.image_crc32,
                                  cur.image_crc32) != 0) {
                rc = -1;
            }
        }
    }

    /* 新一轮 OTA 从 attempts=0 开始 (状态页只是证据, 清失败不影响升级)。 */
    if (rc == 0) (void)ota_status_clear();

    PFIC_EnableAllIRQ();
    return rc;
}
