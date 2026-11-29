#include "df_selftest.h"
#include "crc32.h"
#include "debug.h"

/*===========================================================================
 * DataFlash 上电读写自检 (R1-057)
 *
 * 背景 (已确认事实):
 *   · CH586M 的 DataFlash = 绝对 0x00070000~0x00077FFF (手册表 2-3);
 *   · WCH SDK 副本 CH58x_flash.c 原先把 `StartAddr |= 0xF0000` 写死在
 *     EEPROM_* 四个函数里 (那是 CH587W/CH586W 960KB 档的基址, 手册表 2-2);
 *   · 若沿用旧基址, SN / OTA 元数据 / boot 状态 / 控制快照全都会落到
 *     448KB 型号不存在的 0xF5xxx~0xF7xxx, 而且**读写都返回成功**:
 *     不专门做一次真实回读, 上板时根本看不出写丢了。
 *   ⇒ 这里在上电时做一次 "写魔数+CRC → 回读 → 逐字节/CRC 校验"。
 *
 * 页分配 (见 User/config.h):
 *   · 相对地址 0x2000 (V4.12.0 从 0x4000 挪来, 0x4000 让给 KEY1),
 *     整页 4KB 专供自检, 与 0x4000/0x5000/0x6000/0x7000 各页不重叠;
 *   · 每页只用 256 条 16B 记录, 不进 KEY1/SN/元数据页, 擦页不会破坏已有内容。
 *
 * 耐久:
 *   · 本页切成 256 条 16B 记录顺序追加, 每次上电写一条;
 *   · 只有 256 条都写完才 EEPROM_ERASE 一次 ⇒ 擦除次数 = 上电次数 / 256;
 *   · 即使按 10 万次擦除寿命、每天 10 次上电计, 也远超产品寿命。
 *
 * 失败处理:
 *   · 只计 g_errors.flash_verify_errors (0x2A 的 flashVerify 项), 不阻断启动:
 *     DataFlash 坏了也要让用户能进 BLE 看到故障, 而不是黑屏;
 *   · 自检页由 LCD_ShowBootInfo(df_ok) 显示 DF OK/DF FAIL。
 *===========================================================================*/

/* 记录布局 (大端, 16B):
 *   [0..3]   magic "DFT1"
 *   [4..7]   seq      (随槽位变化: 0x5A5A0000 | slot)
 *   [8..11]  ~seq     (取反; 防止"回读全 0xFF"被当成通过)
 *   [12..15] CRC32(bytes[0..11]) */
#define DF_ST_OFF_MAGIC   0u
#define DF_ST_OFF_SEQ     4u
#define DF_ST_OFF_SEQ_INV 8u
#define DF_ST_OFF_CRC     12u

/* 布局契约的编译期校验 (尺寸/偏移是掉电兼容契约, 不能只写在注释里) */
typedef char df_st_rec_size_check[(DF_SELFTEST_REC_SIZE == 16) ? 1 : -1];
typedef char df_st_fit_page_check[((DF_SELFTEST_SLOTS * DF_SELFTEST_SLOT_SIZE) <=
                                   EEPROM_BLOCK_SIZE) ? 1 : -1];
typedef char df_st_slot_fit_check[(DF_SELFTEST_SLOT_SIZE >= DF_SELFTEST_REC_SIZE) ? 1 : -1];
typedef char df_st_crc_off_check[(DF_ST_OFF_CRC + 4u == DF_SELFTEST_REC_SIZE) ? 1 : -1];

/* 大端读写 (与 SN / OTA 记录同风格; 不依赖 CPU 端序) */
static void df_st_wr32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static uint32_t df_st_rd32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}

static uint32_t df_st_crc(const uint8_t *p, uint32_t len)
{
    return CRC32_Final(CRC32_Update(CRC32_Init(), p, len));
}

static void df_st_build(uint8_t *rec, uint32_t seq)
{
    df_st_wr32(rec + DF_ST_OFF_MAGIC,   DF_SELFTEST_MAGIC);
    df_st_wr32(rec + DF_ST_OFF_SEQ,     seq);
    df_st_wr32(rec + DF_ST_OFF_SEQ_INV, ~seq);
    df_st_wr32(rec + DF_ST_OFF_CRC,     df_st_crc(rec, DF_ST_OFF_CRC));
}

static int df_st_verify(const uint8_t *rec, uint32_t seq)
{
    if (df_st_rd32(rec + DF_ST_OFF_MAGIC)   != DF_SELFTEST_MAGIC) return 0;
    if (df_st_rd32(rec + DF_ST_OFF_SEQ)     != seq)               return 0;
    if (df_st_rd32(rec + DF_ST_OFF_SEQ_INV) != ~seq)              return 0;
    if (df_st_rd32(rec + DF_ST_OFF_CRC)     !=
        df_st_crc(rec, DF_ST_OFF_CRC))                            return 0;
    return 1;
}

uint8_t DF_SelfTest(void)
{
    uint8_t  rec[DF_SELFTEST_REC_SIZE]  __attribute__((aligned(4)));
    uint8_t  back[DF_SELFTEST_REC_SIZE] __attribute__((aligned(4)));
    uint32_t slot, addr, seq, i;
    int      erased;
    uint8_t  ok = 0;

    /* 1. 找第一条全 0xFF 的记录槽 (半写记录不是全 0xFF, 会被跳过)。 */
    for (slot = 0u; slot < DF_SELFTEST_SLOTS; slot++) {
        addr = DF_SELFTEST_ADDR + slot * DF_SELFTEST_SLOT_SIZE;
        if (EEPROM_READ(addr, back, DF_SELFTEST_REC_SIZE) != 0u) {
            goto done;                       /* 读失败: 不当成"空槽" */
        }
        erased = 1;
        for (i = 0u; i < DF_SELFTEST_REC_SIZE; i++) {
            if (back[i] != 0xFFu) {
                erased = 0;
                break;
            }
        }
        if (erased) break;
    }

    /* 2. 256 条都写过 → 整页擦一次, 从槽 0 重新开始。
     *    擦除长度固定 4KB, 页对齐 (0x2000), 不会跨到 0x3000/0x4000。 */
    if (slot >= DF_SELFTEST_SLOTS) {
        if (EEPROM_ERASE(DF_SELFTEST_ADDR, EEPROM_BLOCK_SIZE) != 0u) {
            goto done;
        }
        slot = 0u;
    }

    /* 3. 写 → 回读 → 校验。seq 带槽位编号, 每条记录都不同。 */
    seq  = 0x5A5A0000u | slot;
    addr = DF_SELFTEST_ADDR + slot * DF_SELFTEST_SLOT_SIZE;
    df_st_build(rec, seq);

    if (EEPROM_WRITE(addr, rec, DF_SELFTEST_REC_SIZE) != 0u) {
        goto done;
    }
    memset(back, 0, sizeof(back));
    if (EEPROM_READ(addr, back, DF_SELFTEST_REC_SIZE) != 0u) {
        goto done;
    }
    if (memcmp(rec, back, DF_SELFTEST_REC_SIZE) != 0) {
        goto done;                           /* 逐字节比对: 比只看 CRC 更严 */
    }
    if (!df_st_verify(back, seq)) {
        goto done;
    }

    ok = 1u;

done:
    if (!ok) {
        /* 与"外置 Flash 校验失败"共用 flashVerify 计数: 0x2A 能看见;
         * 不阻断启动, 让 APP 仍能连上来读故障。 */
        g_errors.flash_verify_errors++;
    }
    return ok;
}
