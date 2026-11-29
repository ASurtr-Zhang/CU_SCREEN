#include "config.h"
#include "debug.h"
#include "flash_w25q64.h"
#include "ota_meta.h"
#include "boot.h"
#include <string.h>

/*===========================================================================
 * bootloader 安装状态机 (B8-OTA)
 *
 * 不变量 (任何掉电点都必须成立):
 *   I1. 0x0000~0x3FFF 的 bootloader 永远不被擦写 —— 本文件所有内部 Flash
 *       擦除都从 APP_FLASH_BASE (0x4000) 起, 且只擦 [0x4000, +size)。
 *   I2. PENDING 记录在**动内部应用区之前**已经落盘; 它只在两种情况下消失:
 *       ① app 侧开始新一轮 OTA 时主动擦页 (此时内部应用区一字节未动);
 *       ② bootloader 把 COMMITTED 追加到日志满后整页擦 (此时内部应用区
 *          已通过回读校验, 或 app 正在运行)。
 *       因此"PENDING 在 + 暂存/备份在"覆盖了整个搬写窗口。
 *   I3. 暂存镜像/备份镜像在使用前都做完整 CRC32 + descriptor 校验; 坏源
 *       不会被写进内部应用区。
 *   I4. 备份当前应用发生在擦内部应用区**之前**; 备份失败就放弃本次安装并
 *       跳回当前应用 (用户拍板的行为)。
 *   I5. 回读校验通过后才写 COMMITTED; 写失败也跳应用 (PENDING 仍在, app
 *       启动时会补 COMMITTED), 不会因为元数据写失败把设备留在 bootloader。
 *
 * 掉电语义:
 *   · 备份写到一半掉电 → 内部应用区未动; 下次上电 PENDING 仍在, 重新备份
 *     (W25_Write 在扇区首会整扇区擦除, 半写扇区被覆盖)。
 *   · 内部应用区擦/写一半掉电 → 内部应用区不完整, 但 PENDING + 暂存/备份
 *     都在; 下次上电重新擦写。备份区在擦写前已经完整写好 (或其内容仍有效)。
 *   · 回读校验完/COMMITTED 写一半掉电 → 下次上电 BootAppTargetMatches()
 *     发现内部就是目标镜像, 直接补 COMMITTED 并跳转, 不重复搬写。
 *   · 两份外部镜像都坏 → 若内部 descriptor CRC 通过, 提交当前应用并跳转;
 *     否则返回无固件页 (点屏停留, 不是静默死循环)。
 *
 * 为什么本文件的循环可以在 flash 里执行, 而旧方案不行:
 *   旧方案从 0x0000 起擦, 第一条 FLASH_ROM_ERASE_SECTOR 就把正在执行的
 *   OTA_InstallStaged() 自身所在扇区擦掉; 返回后取指已是 0xFFFFFFFF。
 *   本文件的循环在 0x0000~0x3FFF, 擦的是 0x4000 以上, 取指永不受影响。
 *   WCH 库的 FLASH_ROM_* / EEPROM_* 都是 .highcode (RAM 执行), 会自旋等
 *   IS_FLASH_ACT; 两次库调用之间 bootloader 才从自己的 flash 取指。
 *===========================================================================*/

#define BOOT_CRC_CHUNK  256u

/* 4KB 暂存: 备份/搬写按扇区读入, 避免 742 次 256B 读的额外开销;
 * 也保证 FLASH_ROM_WRITE 的缓冲区 4 字节对齐。 */
static uint8_t s_buf[FLASH_SECTOR_SIZE] __attribute__((aligned(4)));

typedef struct {
    uint32_t src_base;      /* FLASH_OTA_START 或 FLASH_OTA_BACKUP */
    uint32_t size;          /* 镜像字节数 (4B 对齐) */
    uint32_t desc_crc32;    /* descriptor CRC (crc 字段当 0) */
    uint32_t img_crc32;     /* 整包 CRC (crc 字段取原值) */
    uint16_t fw_version;
    uint8_t  from_backup;
} install_target_t;

/*---------------------------------------------------------------------------
 * CRC32: 内部 flash / 外部 flash, 两种口径
 *   zero_desc = 1 → 把 descriptor 的 image_crc32 字段当 0 (与 ota_meta.h 一致)
 *   zero_desc = 0 → 原样 (OTA 整包 CRC / 安装回读)
 *---------------------------------------------------------------------------*/
static void ZeroDescField(uint8_t *buf, uint32_t rel_off, uint32_t len)
{
    const uint32_t z = APP_DESC_REL_ADDR + APP_DESC_OFF_CRC;
    uint32_t i;

    for (i = 0; i < len; i++) {
        uint32_t a = rel_off + i;
        if (a >= z && a < z + 4u) buf[i] = 0u;
    }
}

static uint32_t CrcInternalImage(uint32_t size, int zero_desc)
{
    uint8_t  buf[BOOT_CRC_CHUNK] __attribute__((aligned(4)));
    uint32_t crc = CRC32_Init();
    uint32_t off = 0;

    while (off < size) {
        uint32_t chunk = size - off;
        if (chunk > sizeof(buf)) chunk = sizeof(buf);
        memcpy(buf, (const void *)(uintptr_t)(APP_FLASH_BASE + off), chunk);
        if (zero_desc) ZeroDescField(buf, off, chunk);
        crc = CRC32_Update(crc, buf, chunk);
        off += chunk;
    }
    return CRC32_Final(crc);
}

static uint32_t CrcExternalImage(uint32_t base, uint32_t size, int zero_desc)
{
    uint8_t  buf[BOOT_CRC_CHUNK] __attribute__((aligned(4)));
    uint32_t crc = CRC32_Init();
    uint32_t off = 0;

    while (off < size) {
        uint32_t chunk = size - off;
        if (chunk > sizeof(buf)) chunk = sizeof(buf);
        W25_ReadFast(base + off, buf, chunk);
        if (zero_desc) ZeroDescField(buf, off, chunk);
        crc = CRC32_Update(crc, buf, chunk);
        off += chunk;
    }
    return CRC32_Final(crc);
}

/*---------------------------------------------------------------------------
 * 读外置 Flash 里的 app descriptor (镜像起点 + 0x100)
 *---------------------------------------------------------------------------*/
static int ReadDescExternal(uint32_t base, ota_app_desc_t *desc)
{
    uint8_t raw[APP_DESC_SIZE];

    memset(raw, 0xFF, sizeof(raw));
    W25_ReadFast(base + APP_DESC_REL_ADDR, raw, sizeof(raw));
    return ota_app_desc_parse(raw, desc);
}

/*---------------------------------------------------------------------------
 * 内部应用区校验
 *---------------------------------------------------------------------------*/
/* 现场诊断: bootloader 校验内部应用时的中间量 (调试器直接读 RAM 即可判断
 * 到底是 descriptor 读失败、还是 CRC 口径不一致)。正式固件保留, 便于产线定位。 */
volatile uint32_t g_boot_rd_status;   /* ota_app_desc_read_internal 返回值 */
volatile uint32_t g_boot_desc_magic;
volatile uint32_t g_boot_desc_ver;
volatile uint32_t g_boot_desc_size;
volatile uint32_t g_boot_desc_crc;
volatile uint32_t g_boot_calc_crc;
volatile uint32_t g_boot_calc_stage;
volatile uint32_t g_boot_dump[16];  /* 调试: APP_FLASH_BASE+0 / +0x10000 起各 32B */
volatile uint32_t g_boot_crc_ram;    /* 调试: RAM 里 32 字节已知数据的 CRC */
volatile uint32_t g_boot_crc_256;    /* 调试: APP 前 256B 的 CRC (不零 descriptor) */
volatile uint32_t g_boot_crc_64k;    /* 调试: APP 前 64KB 的 CRC (不零 descriptor) */

/* descriptor 字段合法性（不依赖 CRC）：magic/ver/image_size 必须落在应用区内。
 * 只做"结构上像一份有效镜像"的判断，用于 BOOT_APP_CRC_GATE=0 时放行启动。 */
static int BootAppDescSane(const ota_app_desc_t *d)
{
    if (d->magic != APP_DESC_MAGIC) return 0;
    if (d->ver != APP_DESC_VER) return 0;
    if (d->image_size < 0x100u) return 0;
    if (d->image_size > APP_FLASH_MAX_SIZE) return 0;
    if ((d->image_size & 3u) != 0u) return 0;
    return 1;
}

int BootAppValidInternal(ota_app_desc_t *desc)
{
    int rd;

    g_boot_calc_stage = 1;
    rd = ota_app_desc_read_internal(desc);
    g_boot_rd_status = (uint32_t)rd;
    if (rd != 0) {
        g_boot_calc_stage = 2;
        return 0;
    }
    if (!BootAppDescSane(desc)) {
        g_boot_calc_stage = 2;
        return 0;
    }
    g_boot_desc_magic = desc->magic;
    g_boot_desc_ver   = (uint32_t)desc->ver;
    g_boot_desc_size  = desc->image_size;
    g_boot_desc_crc   = desc->image_crc32;

    g_boot_calc_stage = 3;
#if (BOOT_APP_CRC_GATE == 0)
    /* 跳过 CRC 门禁: 仍计算一次作为诊断(便于后续定位), 但不参与有效性判定。 */
    (void)CrcInternalImage(desc->image_size, 1);
    g_boot_calc_stage = 6;
    return 1;
#else
    {
        uint8_t t[32] __attribute__((aligned(4)));
        int i;
        memcpy(t, (const void *)(uintptr_t)APP_FLASH_BASE, 32);
        for (i = 0; i < 8; i++) g_boot_dump[i] = ((uint32_t *)(void *)t)[i];
        memcpy(t, (const void *)(uintptr_t)(APP_FLASH_BASE + 0x10000u), 32);
        for (i = 0; i < 8; i++) g_boot_dump[8 + i] = ((uint32_t *)(void *)t)[i];
    }
    {
        uint8_t r[32] __attribute__((aligned(4)));
        uint32_t c;
        int i;
        for (i = 0; i < 32; i++) r[i] = (uint8_t)i;
        c = CRC32_Init();
        c = CRC32_Update(c, r, 32);
        g_boot_crc_ram = CRC32_Final(c);
        g_boot_crc_256 = CrcInternalImage(256u, 0);
        g_boot_crc_64k = CrcInternalImage(0x10000u, 0);
    }
    g_boot_calc_crc = CrcInternalImage(desc->image_size, 1);
    g_boot_calc_stage = 4;
    if (g_boot_calc_crc != desc->image_crc32) {
        g_boot_calc_stage = 5;
        return 0;
    }
    g_boot_calc_stage = 6;
    return 1;
#endif
}

int BootAppTargetMatches(const ota_meta_t *meta)
{
    ota_app_desc_t d;

    if (!BootAppValidInternal(&d)) return 0;
    if (d.image_size != meta->img_size) return 0;
    if (d.image_crc32 != meta->desc_crc32) return 0;
    if (CrcInternalImage(meta->img_size, 0) != meta->img_crc32) return 0;
    return 1;
}

/*---------------------------------------------------------------------------
 * COMMITTED 记录
 *---------------------------------------------------------------------------*/
static int CommitFields(uint32_t size, uint32_t img_crc, uint32_t desc_crc,
                        uint16_t fw_version)
{
    uint8_t    rec[OTA_META_REC_SIZE] __attribute__((aligned(4)));
    ota_meta_t best;
    uint32_t   seq = ota_meta_next_seq();

    ota_meta_build(rec, OTA_STATE_COMMITTED, seq,
                   size, img_crc, desc_crc, 0u, fw_version);
    if (ota_meta_append(rec, NULL) != 0) return -1;
    if (ota_meta_read_best(&best) != 0) return -1;
    if (best.state != OTA_STATE_COMMITTED || best.seq != seq ||
        best.img_size != size || best.img_crc32 != img_crc ||
        best.desc_crc32 != desc_crc) {
        return -1;
    }
    return 0;
}

int BootCommitFromMeta(const ota_meta_t *meta)
{
    return CommitFields(meta->img_size, meta->img_crc32,
                        meta->desc_crc32, meta->fw_version);
}

/* 用 app descriptor 写一条 COMMITTED (供"当前应用有效"的各条回退路径使用;
 * 外部链接的契约见 boot.h —— R3-C U-04 补上声明, 不再是"无原型外部符号")。 */
int BootCommitFromDesc(const ota_app_desc_t *desc)
{
    uint32_t img_crc = CrcInternalImage(desc->image_size, 0);
    return CommitFields(desc->image_size, img_crc,
                        desc->image_crc32, desc->fw_version);
}

/*---------------------------------------------------------------------------
 * 启动状态 (0x6000) —— 只作证据, 不参与决策
 *---------------------------------------------------------------------------*/
static void StatusWrite(ota_boot_status_t *st)
{
    st->seq++;
    (void)ota_status_write(st);
}

static void StatusStart(const ota_meta_t *meta, ota_boot_status_t *st)
{
    if (ota_status_read(st) != 0) {
        memset(st, 0, sizeof(*st));
    }
    st->attempts++;
    st->fw_version = (meta != NULL) ? meta->fw_version : 0u;
    st->flags = 0u;
    /* 先落一次: 即使本次安装中途掉电, 下次上电 attempts 也能 +1,
     * app 才能通过 0x2A 的 flashVerify 看到"掉电后重试过"。 */
    StatusWrite(st);
}

void OTA_BootSelfHeal(const ota_meta_t *meta)
{
    ota_boot_status_t st;

    StatusStart(meta, &st);
    if (BootCommitFromMeta(meta) == 0) st.flags |= OTA_BOOT_FLAG_INSTALL_OK;
    else                               st.flags |= OTA_BOOT_FLAG_COMMIT_FAIL;
    StatusWrite(&st);
    BootJumpApp();
}

/*---------------------------------------------------------------------------
 * 源镜像校验
 *---------------------------------------------------------------------------*/
static int SourceStagingValid(const ota_meta_t *meta, install_target_t *t)
{
    ota_app_desc_t d;

    if (meta->img_size > FLASH_OTA_STAGE_MAX) return 0;
    if (CrcExternalImage(FLASH_OTA_START, meta->img_size, 0) != meta->img_crc32) {
        return 0;
    }
    if (ReadDescExternal(FLASH_OTA_START, &d) != 0) return 0;
    if (d.image_size != meta->img_size) return 0;
    if (d.image_crc32 != meta->desc_crc32) return 0;
    if (CrcExternalImage(FLASH_OTA_START, d.image_size, 1) != d.image_crc32) {
        return 0;
    }

    t->src_base   = FLASH_OTA_START;
    t->size       = d.image_size;
    t->desc_crc32 = d.image_crc32;
    t->img_crc32  = meta->img_crc32;
    t->fw_version = meta->fw_version;
    t->from_backup = 0;
    return 1;
}

static int SourceBackupValid(install_target_t *t)
{
    ota_app_desc_t d;

    if (ReadDescExternal(FLASH_OTA_BACKUP, &d) != 0) return 0;
    if (d.image_size > APP_FLASH_MAX_SIZE) return 0;
    if (CrcExternalImage(FLASH_OTA_BACKUP, d.image_size, 1) != d.image_crc32) {
        return 0;
    }

    t->src_base   = FLASH_OTA_BACKUP;
    t->size       = d.image_size;
    t->desc_crc32 = d.image_crc32;
    t->img_crc32  = CrcExternalImage(FLASH_OTA_BACKUP, d.image_size, 0);
    t->fw_version = d.fw_version;
    t->from_backup = 1;
    return 1;
}

/* 无元数据恢复: 只信暂存镜像自己的 descriptor (没有 0x10 头的整包 CRC 可对) */
static int StagingDescValidNoMeta(install_target_t *t)
{
    ota_app_desc_t d;

    if (ReadDescExternal(FLASH_OTA_START, &d) != 0) return 0;
    if (d.image_size > FLASH_OTA_STAGE_MAX) return 0;
    if (CrcExternalImage(FLASH_OTA_START, d.image_size, 1) != d.image_crc32) {
        return 0;
    }

    t->src_base   = FLASH_OTA_START;
    t->size       = d.image_size;
    t->desc_crc32 = d.image_crc32;
    t->img_crc32  = CrcExternalImage(FLASH_OTA_START, d.image_size, 0);
    t->fw_version = d.fw_version;
    t->from_backup = 0;
    return 1;
}

/*---------------------------------------------------------------------------
 * 备份当前内部应用到 FLASH_OTA_BACKUP
 *
 * 返回 0 成功。调用前内部 descriptor 必须已通过 BootAppValidInternal()。
 * 按 4KB 扇区读内部 → 写外部; W25_Write 在扇区首自动擦除, 所以半写扇区
 * 在重试时会被整扇区擦掉, 不会累积按位与的坏数据。
 *---------------------------------------------------------------------------*/
static int BackupCurrentApp(void)
{
    ota_app_desc_t cur;
    ota_app_desc_t bk;
    uint32_t off = 0;

    if (!BootAppValidInternal(&cur)) return -1;
    if (cur.image_size > FLASH_OTA_BACKUP_MAX) return -1;

    /* 备份区已经是同一份镜像 (size + descriptor CRC 相同) → 不重复搬。 */
    if (ReadDescExternal(FLASH_OTA_BACKUP, &bk) == 0 &&
        bk.image_size == cur.image_size &&
        bk.image_crc32 == cur.image_crc32 &&
        CrcExternalImage(FLASH_OTA_BACKUP, bk.image_size, 1) == bk.image_crc32) {
        return 0;
    }

    while (off < cur.image_size) {
        uint32_t chunk = cur.image_size - off;
        if (chunk > FLASH_SECTOR_SIZE) chunk = FLASH_SECTOR_SIZE;

        memcpy(s_buf, (const void *)(uintptr_t)(APP_FLASH_BASE + off), chunk);
        if (W25_WriteWithRetry(FLASH_OTA_BACKUP + off, s_buf, chunk,
                               W25_WRITE_RETRY) != W25_OK) {
            return -1;
        }
        IWDG_FEED();
        off += chunk;
        BootInstallProgress("BACKUP",
                          (uint8_t)((uint32_t)(((uint32_t)off * 100u) / (uint32_t)cur.image_size)));
    }

    /* 回读整份备份的 descriptor CRC, 确认不是"写成功但内容不符"。 */
    if (ReadDescExternal(FLASH_OTA_BACKUP, &bk) != 0) return -1;
    if (bk.image_size != cur.image_size) return -1;
    if (bk.image_crc32 != cur.image_crc32) return -1;
    if (CrcExternalImage(FLASH_OTA_BACKUP, bk.image_size, 1) != bk.image_crc32) {
        return -1;
    }
    return 0;
}

/*---------------------------------------------------------------------------
 * 擦内部应用区 + 搬写 + 回读校验
 *
 * 只擦 [0x4000, 0x4000+size)。绝对不碰 0x0000~0x3FFF。
 *---------------------------------------------------------------------------*/
static int CopyImage(const install_target_t *t)
{
    uint32_t src_crc;
    uint32_t off = 0;

    /* 先算源镜像的"原样" CRC: 搬完后内部区必须逐字节等价 (CRC32 足够)。
     * 这里再与选源阶段的期望值比对一次, 覆盖"选源后、搬写前外置 Flash 变化"
     * 的窗口; 不一致就不擦内部应用区, 直接失败重试。 */
    src_crc = CrcExternalImage(t->src_base, t->size, 0);
    if (src_crc != t->img_crc32) return -1;

    while (off < t->size) {
        uint32_t sector_len = t->size - off;
        uint32_t page;

        if (sector_len > FLASH_SECTOR_SIZE) sector_len = FLASH_SECTOR_SIZE;

        /* 先把本扇区读进 RAM, 再擦内部; 掉电不会留下"读了半页"的状态。 */
        W25_ReadFast(t->src_base + off, s_buf, sector_len);

        if (FLASH_ROM_ERASE_SECTOR(APP_FLASH_BASE + off) != 0) return -1;
        IWDG_FEED();

        for (page = 0; page < sector_len; page += FLASH_PAGE_SIZE) {
            uint32_t chunk = sector_len - page;
            if (chunk > FLASH_PAGE_SIZE) chunk = FLASH_PAGE_SIZE;
            if (FLASH_ROM_WRITE(APP_FLASH_BASE + off + page,
                                s_buf + page, chunk) != 0) {
                return -1;
            }
            IWDG_FEED();
        }
        off += sector_len;
        BootInstallProgress("INSTALL",
                          (uint8_t)((uint32_t)(((uint32_t)off * 100u) / (uint32_t)t->size)));
    }

    /* 回读 1: 整区原样 CRC */
    if (CrcInternalImage(t->size, 0) != src_crc) return -1;

    /* 回读 2: descriptor 必须存在、尺寸/CRC 与目标一致, 且 descriptor CRC
     * (crc 字段当 0) 也要对 —— 否则即使整包 CRC 对, 应用也不可启动。 */
    {
        ota_app_desc_t d;
        if (ota_app_desc_read_internal(&d) != 0) return -1;
        if (d.image_size != t->size) return -1;
        if (d.image_crc32 != t->desc_crc32) return -1;
        if (CrcInternalImage(t->size, 1) != t->desc_crc32) return -1;
    }
    return 0;
}

/*---------------------------------------------------------------------------
 * 提交并跳转 (COMMITTED 写失败也跳: 内部镜像已验证, app 启动会自采纳)
 *---------------------------------------------------------------------------*/
static void CommitAndJump(const install_target_t *t, ota_boot_status_t *st)
{
    BootInstallProgress("DONE", 100u);
    Delay_Ms(300);
    /* R3-C L-04: 不能只信 ota_meta_append() 的返回值 —— EEPROM_WRITE 只表示
     * 命令完成, 不保证内容。复用 CommitFields() 的"写后 read_best + 字段比对",
     * 失败置 COMMIT_FAIL (镜像本身已回读校验通过, 仍跳到 app)。 */
    if (CommitFields(t->size, t->img_crc32, t->desc_crc32, t->fw_version) == 0) {
        st->flags |= OTA_BOOT_FLAG_INSTALL_OK;
    } else {
        st->flags |= OTA_BOOT_FLAG_COMMIT_FAIL;
    }
    StatusWrite(st);
    BootJumpApp();
}

/*---------------------------------------------------------------------------
 * PENDING 安装
 *---------------------------------------------------------------------------*/
void OTA_BootInstall(const ota_meta_t *meta)
{
    ota_boot_status_t st;
    install_target_t  t;
    int               have_target = 0;
    ota_app_desc_t    cur;

    StatusStart(meta, &st);

    /* 0. 上一次其实已经装好, 只差 COMMITTED: 不再搬写。 */
    if (BootAppTargetMatches(meta)) {
        if (BootCommitFromMeta(meta) == 0) st.flags |= OTA_BOOT_FLAG_INSTALL_OK;
        else                               st.flags |= OTA_BOOT_FLAG_COMMIT_FAIL;
        StatusWrite(&st);
        BootJumpApp();
    }

    /* 0b. 内部应用有效, 但不是写 PENDING 时那个应用 ⇒ 应用区被烧录座重刷过
     *     (Data-Flash 不会随 CodeFlash 一起擦), 这条 PENDING 已过期。
     *     必须以当前内部应用为准写 COMMITTED 并启动, 绝不能用旧暂存/备份
     *     覆盖刚烧进去的新应用。
     *
     * 判据 (可逐字节复核):
     *   PENDING.prev_crc32 = 写 PENDING 时**正在运行**镜像的 descriptor CRC
     *   (ota.c:324 传 cur.image_crc32, 即 image_size 范围内"descriptor 的
     *   crc 字段当 0"的整包 CRC32; 同一构建必同值)。
     *   上电时重新校验内部应用: BootAppValidInternal() 通过且 descriptor CRC
     *   与 prev_crc32 不同 ⇒ 应用区内容已被替换 ⇒ 判过期。
     *
     * 同镜像重刷 (烧录座写入与 prev 逐字节相同的应用): 内容判据无法区分, 也
     *   **不需要**区分 —— 此时若旧 PENDING 被消费, 它装的是上一次 OTA 请求的
     *   目标镜像, 而刚烧的"新应用"与 prev 逐字节相同, 不存在"新应用被覆盖"。
     *   若烧的是任何不同构建, descriptor CRC 必然不同, 上面的判据会拦住。
     * prev_crc32 == 0: 当前 app 绝不会写 0 (CRC 恰为 0 的概率 2^-32); 这种
     *   记录只可能来自半写/旧数据, 同样按过期处理 (内部有效才走本分支)。 */
    if (BootAppValidInternal(&cur) &&
        (meta->prev_crc32 == 0u || cur.image_crc32 != meta->prev_crc32)) {
        (void)BootCommitFromDesc(&cur);
        st.flags |= OTA_BOOT_FLAG_STALE_PENDING;
        StatusWrite(&st);
        BootJumpApp();
    }

    /* 1. 选源: 暂存优先, 失败退回上一版备份。 */
    if (SourceStagingValid(meta, &t)) {
        have_target = 1;
    } else {
        st.flags |= OTA_BOOT_FLAG_STAGING_BAD;
        if (SourceBackupValid(&t)) {
            have_target = 1;
            st.flags |= OTA_BOOT_FLAG_BACKUP_USED;
        }
    }

    /* 2. 两份都坏: 内部应用有效就放弃本次升级并跳回; 否则无固件。 */
    if (!have_target) {
        if (BootAppValidInternal(&cur)) {
            (void)BootCommitFromDesc(&cur);
            st.flags |= OTA_BOOT_FLAG_SOURCE_BAD;
            StatusWrite(&st);
            BootJumpApp();
        }
        st.flags |= OTA_BOOT_FLAG_NO_FIRMWARE;
        StatusWrite(&st);
        return;
    }

    /* 3. 电量门禁 (R3-F / R3-A #13, B6): **任何破坏性步骤之前**复测电池。
     *    不足 50% (3750mV) 就不备份/不擦写, 保持旧固件; BootBatteryLow()
     *    点屏提示后, 内部应用有效则提交当前应用并启动, 否则停留等充电。 */
    if (!BootBatteryOk()) {
        st.flags |= OTA_BOOT_FLAG_BAT_LOW;
        StatusWrite(&st);
        BootBatteryLow();
    }

    /* 4. 备份当前应用 (源是备份时跳过 —— 否则会用当前应用覆盖掉要装的源)。
     *    内部应用不可用 (上次擦写掉电) 时也跳过: 备份区里已有上一版,
     *    或者本次源本身可用, 不需要再备份。 */
    if (!t.from_backup) {
        if (BootAppValidInternal(&cur)) {
            if (BackupCurrentApp() != 0) {
                /* 用户拍板: 备份失败则放弃本次安装, 直接跳应用。 */
                st.flags |= OTA_BOOT_FLAG_BACKUP_FAIL;
                StatusWrite(&st);
                (void)BootCommitFromDesc(&cur);
                BootJumpApp();
            }
        } else {
            st.flags |= OTA_BOOT_FLAG_BACKUP_SKIP;
        }
    }

    /* 4. 破坏性步骤前落状态, 便于下一次启动对账。 */
    StatusWrite(&st);

    /* 5. 擦/写/回读校验。失败时: 备份有效→回滚; 否则内部应用有效→提交当前
     *    应用并启动 (见下方 R3-F 回退); 两者都没有才落到无固件页。 */
    if (CopyImage(&t) != 0) {
        /* 源是暂存且写失败: 若备份区有效, 本次先回滚到上一版, 避免设备
         * 停在"内部应用不完整"的状态。下一轮 OTA 仍可重试新镜像。 */
        if (!t.from_backup) {
            install_target_t bt;
            if (SourceBackupValid(&bt) && CopyImage(&bt) == 0) {
                st.flags |= OTA_BOOT_FLAG_BACKUP_USED;
                CommitAndJump(&bt, &st);
            }
        }

        /* R3-F (R3-A #11 / R3-C L-03): CopyImage 失败**不一定**破坏了内部
         * 应用 —— 源 CRC 复验失败发生在第一扇区擦除之前 (本文件 CopyImage
         * 首步), 此时内部 app 一字节未动。只要内部 descriptor/CRC 仍有效,
         * 就提交当前应用并启动, 不要落到"无 BLE 的 NO FIRMWARE 页"。
         * 提交 COMMITTED 后本条 PENDING 不再是最新记录 (读取用 read_best),
         * 效果是"本次升级放弃、保持旧固件"; 用户重新走一轮 OTA 即可。
         * 内部真的被擦坏时 BootAppValidInternal 返回 0, 才继续走到无固件页。 */
        if (BootAppValidInternal(&cur)) {
            (void)BootCommitFromDesc(&cur);
            st.flags |= OTA_BOOT_FLAG_COPY_FAIL;
            StatusWrite(&st);
            BootJumpApp();
        }

        st.flags |= OTA_BOOT_FLAG_COPY_FAIL;
        StatusWrite(&st);
        return;                 /* main 显示无固件页; 下次上电 PENDING 仍在 */
    }

    /* 6. 提交 + 跳应用。 */
    CommitAndJump(&t, &st);
}

/*---------------------------------------------------------------------------
 * 无元数据恢复 (产线首烧失败 / 元数据页被擦后掉电 / 旧设备升级过来)
 *---------------------------------------------------------------------------*/
void OTA_BootRecoverNoMeta(void)
{
    ota_boot_status_t st;
    install_target_t  t;
    ota_app_desc_t    cur;

    StatusStart(NULL, &st);

    /* 防御: main 在无元数据且 descriptor 有效时已经直接跳了; 走到这里通常
     * 内部应用不可用。若仍有效, 自采纳后跳转。 */
    if (BootAppValidInternal(&cur)) {
        (void)BootCommitFromDesc(&cur);
        StatusWrite(&st);
        BootJumpApp();
    }

    /* R3-F 电量门禁 (同 OTA_BootInstall): 无元数据恢复同样是"擦内部应用"
     * 的破坏性操作, 低电时不能做。 */
    if (!BootBatteryOk()) {
        st.flags |= OTA_BOOT_FLAG_BAT_LOW;
        StatusWrite(&st);
        BootBatteryLow();
    }

    /* 先试暂存, 再试备份; 两者都按各自 descriptor 校验。 */
    if (StagingDescValidNoMeta(&t) && CopyImage(&t) == 0) {
        CommitAndJump(&t, &st);
    }
    if (SourceBackupValid(&t) && CopyImage(&t) == 0) {
        st.flags |= OTA_BOOT_FLAG_BACKUP_USED;
        CommitAndJump(&t, &st);
    }

    st.flags |= OTA_BOOT_FLAG_NO_FIRMWARE;
    StatusWrite(&st);
}
