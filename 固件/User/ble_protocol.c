#include "ble_protocol.h"
#include "pairing.h"
#include "signal_boost.h"
#include "ble_gatt.h"

/*===========================================================================
 * 设备序列号 (硬件号) — SN02 记录 + 控制项快照 (同页 0x7000)
 *
 * Data-Flash 相对地址 0x00000000~0x00007FFF 由 EEPROM_* 内部映射到片上
 * **0x70000~0x77FFF** (CH586M; 手册表 2-3)。SN 相对地址 0x7000 =
 * 片上绝对 0x77000。0xF0000 是 CH587W/CH586W 960KB 档的基址, 本机不适用。
 * Data-Flash 与代码区完全分离, OTA 不会覆盖。
 *
 * 记录布局 (16B, 大端; 详见 config.h 的 SN02 一节):
 *   [0..3] magic "SN02" / [4..7] SN u32 BE / [8..9] CRC16(MODBUS) / [10..15] 0
 *
 * 有效性口径 (P7 §5.1-5.3, 与服务器 SnRule 一致):
 *   magic ∧ CRC16 ∧ Luhn(8 位补零) ∧ 型号位已定义(0/1)
 *   任一不满足 ⇒ SN_Read() 返回哨兵 0; 0x33/0x36 的 sn_record_ok 也随之 0。
 *===========================================================================*/
static uint32_t SN_GetU32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}

static uint16_t SN_GetU16(const uint8_t *p)
{
    return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}

/* Luhn mod-10: 对整个 8 位串, 从最右位起、double=false 起步、每步翻转。
 * 与服务器 SnRule::luhnValid / tools/sn_tool.py 的 luhn_ok 逐位等价。 */
static uint8_t SN_LuhnOk(uint32_t sn)
{
    uint8_t i, d, sum = 0u, dbl = 0u;

    for (i = 0u; i < 8u; i++) {
        d = (uint8_t)(sn % 10u);
        sn /= 10u;
        if (dbl) {
            d = (uint8_t)(d * 2u);
            if (d > 9u) d = (uint8_t)(d - 9u);
        }
        sum = (uint8_t)(sum + d);
        dbl = (uint8_t)!dbl;
    }
    return (uint8_t)((sum % 10u) == 0u);
}

/* 型号位 (8 位补零后的第 1 位) 必须是**已定义**的 0/1; 0 也合法。
 * 注意: 型号位 0 + 流水号 000000 ⇒ 00000000, 由"整值 0 是哨兵"单独挡住,
 * 不在本函数里判 (见 SN_Read)。 */
static uint8_t SN_ModelDefined(uint32_t sn)
{
    uint32_t model = sn / 10000000u;
    return (uint8_t)((model == (uint32_t)SN_FLASH_FLAG_8MB) ||
                     (model == (uint32_t)SN_FLASH_FLAG_32MB));
}

/* 读记录并校验 magic + CRC16; 0 = 记录结构有效 (SN/Luhn 由调用方继续判) */
static int SN_ReadRec(uint8_t *rec)
{
    if (EEPROM_READ(SN_DATA_ADDR, rec, SN_REC_SIZE) != 0) return -1;
    if (SN_GetU32(rec) != SN_MAGIC) return -1;
    if (SN_GetU16(rec + SN_REC_CRC_OFF) != CRC16(rec, SN_REC_CRC_OFF)) return -1;
    return 0;
}

/* 有效性 = magic ∧ CRC16 ∧ Luhn ∧ 型号位已定义 ∧ 整值非 0 */
uint32_t SN_Read(void)
{
    uint8_t  rec[SN_REC_SIZE] __attribute__((aligned(4)));
    uint32_t sn;

    if (SN_ReadRec(rec) != 0) {
        return 0;                       /* 未烧录 / MAGIC 或 CRC 不符 ⇒ 哨兵 0 */
    }
    sn = SN_GetU32(rec + 4);
    if (sn == 0u)                  return 0;   /* 整值 0 = 哨兵 (非"首位 0") */
    if (!SN_ModelDefined(sn))      return 0;   /* 型号位未定义 */
    if (!SN_LuhnOk(sn))            return 0;   /* Luhn mod-10 失败 */
    return sn;
}

uint8_t SN_GetFlashFlag(void)
{
    return (uint8_t)(SN_Read() / 10000000u);   /* 型号位 = 8 位补零后的第 1 位 */
}

int SN_Write(uint32_t sn)
{
    uint8_t rec[SN_REC_SIZE] __attribute__((aligned(4)));
    uint8_t snap[CTRL_SNAP_SIZE] __attribute__((aligned(4)));
    uint8_t have_snap;
    uint16_t crc;

    /* 固件不写"自己都判无效"的记录: 越界 / 哨兵 / Luhn 错 / 型号位未定义都拒绝 */
    if (sn == 0u || sn > 99999999u) return -1;
    if (!SN_ModelDefined(sn) || !SN_LuhnOk(sn)) return -1;

    memset(rec, 0, sizeof(rec));
    rec[0] = (uint8_t)(SN_MAGIC >> 24);
    rec[1] = (uint8_t)(SN_MAGIC >> 16);
    rec[2] = (uint8_t)(SN_MAGIC >> 8);
    rec[3] = (uint8_t)(SN_MAGIC);
    rec[4] = (uint8_t)(sn >> 24);
    rec[5] = (uint8_t)(sn >> 16);
    rec[6] = (uint8_t)(sn >> 8);
    rec[7] = (uint8_t)(sn);
    crc = CRC16(rec, SN_REC_CRC_OFF);
    rec[SN_REC_CRC_OFF]     = (uint8_t)(crc >> 8);
    rec[SN_REC_CRC_OFF + 1] = (uint8_t)(crc);
    /* [SN_REC_RESERVED_OFF..15] 已由 memset 清 0 */

    /* R3-A #18 / R3-C L-11: 控制项快照与 SN **同页** (0x7000 / 0x7010),
     * 本函数整页擦除会把快照一起清掉。调用点只有产线 SN_PROVISION 路径,
     * 但"重烧 SN 丢用户档位"是真实的产线事故, 这里先读出快照、写回 SN 后
     * 再写回 (与 display.c 的 LCD_ControlPersistProcess 同一互保顺序)。
     * 快照 magic 不合法 (空白/半写) 时只写 SN, 不把垃圾写回去。 */
    have_snap = (uint8_t)((EEPROM_READ(CTRL_SNAP_ADDR, snap, sizeof(snap)) == 0 &&
        SN_GetU32(snap) == CTRL_SNAP_MAGIC) ? 1u : 0u);

    if (EEPROM_ERASE(SN_DATA_ADDR, EEPROM_BLOCK_SIZE) != 0) return -1;
    if (EEPROM_WRITE(SN_DATA_ADDR, rec, sizeof(rec)) != 0) return -1;
    if (have_snap) {
        if (EEPROM_WRITE(CTRL_SNAP_ADDR, snap, sizeof(snap)) != 0) return -1;
    }
    return 0;
}

/*===========================================================================
 * KEY1 设备密钥记录 (相对地址 0x4000; 26B 大端)
 *
 * 布局详见 config.h 的 KEY1 一节:
 *   magic("KEY1") + ver + alg + key_len + flags + key(16B) + CRC16(MODBUS)
 * 有效性 = magic ∧ CRC16 (P7 §5.1)。
 * ⚠ key 只在本文件内部使用; 本文件**没有任何**把 key 放进 BLE 帧的路径。
 *===========================================================================*/
static int KEY_ReadRec(uint8_t *rec)
{
    if (EEPROM_READ(KEY1_DATA_ADDR, rec, KEY1_REC_SIZE) != 0) return -1;
    if (SN_GetU32(rec) != KEY1_MAGIC) return -1;
    if (SN_GetU16(rec + KEY1_REC_CRC_OFF) != CRC16(rec, KEY1_REC_CRC_OFF)) return -1;
    return 0;
}

uint8_t KEY_Valid(void)
{
    uint8_t rec[KEY1_REC_SIZE] __attribute__((aligned(4)));
    return (uint8_t)((KEY_ReadRec(rec) == 0) ? 1u : 0u);
}

int KEY_Read(uint8_t *ver, uint8_t *alg, uint8_t *flags, uint8_t key[KEY1_KEY_LEN])
{
    uint8_t rec[KEY1_REC_SIZE] __attribute__((aligned(4)));

    if (KEY_ReadRec(rec) != 0) return -1;
    if (ver   != NULL) *ver   = rec[4];
    if (alg   != NULL) *alg   = rec[5];
    if (flags != NULL) *flags = rec[7];
    if (key   != NULL) memcpy(key, &rec[8], KEY1_KEY_LEN);
    return 0;
}

int KEY_Write(uint8_t ver, uint8_t alg, uint8_t flags,
              const uint8_t key[KEY1_KEY_LEN])
{
    uint8_t rec[KEY1_REC_SIZE] __attribute__((aligned(4)));
    uint8_t old[KEY1_REC_SIZE] __attribute__((aligned(4)));
    uint16_t crc;

    if (key == NULL) return -1;

    /* 写保护: 已有**有效**记录且 flags.bit0=1 ⇒ 拒绝覆盖。
     * 改密钥必须先整页擦除 (产线烧录器/工装), 固件不提供绕过路径。 */
    if (KEY_ReadRec(old) == 0 && (old[7] & KEY1_FLAG_WRITE_PROTECT)) {
        return -1;
    }

    memset(rec, 0, sizeof(rec));
    rec[0] = (uint8_t)(KEY1_MAGIC >> 24);
    rec[1] = (uint8_t)(KEY1_MAGIC >> 16);
    rec[2] = (uint8_t)(KEY1_MAGIC >> 8);
    rec[3] = (uint8_t)(KEY1_MAGIC);
    rec[4] = ver;
    rec[5] = alg;
    rec[6] = (uint8_t)KEY1_KEY_LEN;      /* 将来加长时改这里 + KEY1_REC_SIZE */
    rec[7] = flags;
    memcpy(&rec[8], key, KEY1_KEY_LEN);

    crc = CRC16(rec, KEY1_REC_CRC_OFF);
    rec[KEY1_REC_CRC_OFF]     = (uint8_t)(crc >> 8);
    rec[KEY1_REC_CRC_OFF + 1] = (uint8_t)(crc);

    if (EEPROM_ERASE(KEY1_DATA_ADDR, EEPROM_BLOCK_SIZE) != 0) return -1;
    if (EEPROM_WRITE(KEY1_DATA_ADDR, rec, sizeof(rec)) != 0) return -1;

    /* 回读逐字节校验: 密钥只有一次写入机会, 不能只看"写成功" */
    if (KEY_ReadRec(old) != 0) return -1;
    if (memcmp(old, rec, KEY1_REC_SIZE) != 0) return -1;
    return 0;
}

/*===========================================================================
 * 文件传输状态机
 *===========================================================================*/
static struct {
    uint32_t total_size;
    uint32_t current_offset;
    uint16_t last_ack_cnt;
    uint16_t highest_seq;
    uint16_t expected_seq;
    uint8_t  md5_expected[16];
    MD5_CTX  md5_ctx;
    bool     receiving;
    bool     is_ota;
    uint32_t fw_size;
    uint16_t fw_version;
    uint32_t fw_crc32_expected;
    uint32_t fw_crc32_running;
    bool     ota_header_received;
    /* 最近一次"确实写进去了数据"的时刻 (STK 计数)。
     * 用途只有一个: 区分"真的在传"与"僵尸会话" —— APP 侧那轮传输已经失败/放弃
     * (致命 NACK 三次、取消没发 RST 等) 时 receiving 会留在 true 上, 若拿它当
     * "设备忙"的判据, 用户重新发送时的 0x20 就会被永远拒掉 (见 HandleEraseUserData)。 */
    uint32_t last_rx_tick;
} file_rx;

/*===========================================================================
 * "会话在途"的唯一判据 —— 全模块共用这一处 (V4.11.17 统一; R1-042)
 *
 * 为什么需要"新鲜度"而不是只看 receiving:
 *   receiving 只在 ResetTransferState() / 收尾时清 0, 而 APP 有一类失败**不发
 *   RST** (可重试 NACK 累计 3 次后的 failTransfer, FileTransferManager.kt:294-307;
 *   取消时若那一帧丢了同理)。那之后设备停在"僵尸会话": receiving=true, 但链路上
 *   早已没有任何数据。把 receiving 直接当"设备忙"有两条错判:
 *     · 用户重新发送时第一步的 0x20 被**永远**拒掉 (设备从此收不了新文件,
 *       只能断连或重启才恢复);
 *     · 长按关机被**永远**挡下 —— 用户看到的是一台再也关不掉的机器。
 *   ⇒ 只有"最近 FRESH 窗口内确实收到过数据"的会话才算在途; 过期的 receiving
 *     按僵尸处理, 由调用方顺手 ResetTransferState() 作废。
 *
 * 窗口取值依据: 正常传输中 APP 每 5ms 发一块、ACK 重传超时 300ms
 *   (FileTransferManager.kt:54,482), 连续 3s 没有任何数据块 = APP 侧那一轮已结束。
 *   反过来说, "真在途"的会话不可能静默超过 300ms —— 3s 是它的 10 倍余量。
 *
 * 为什么把它提到文件前部: 0x20 的并发互锁、低电中止与长按关机互锁
 *   (PROTOCOL_IsBusy) 必须用**同一份**判据, 不许各写一遍 (R1-042 的根因就是
 *   两处判据不一致)。erase_in_progress 在下方定义, 这里用前置声明引用。
 *===========================================================================*/
#define RX_FRESH_MS   3000u

/*===========================================================================
 * 后台擦除状态机 —— 0x20 用户区 / 0x10 OTA 暂存区共用一套"每轮擦一块"推进
 *
 * R3-D R2: 旧实现的 0x10 头在 GATT 回调里**同步**擦 256KB (typ 0.6s / 单块手册
 *   最坏 2s×4 = 8s; 带重试最多 24s), 期间 TMOS 全停。APP 发完 0x10 后 300ms 就
 *   开始灌数据块 (FileTransferManager.kt:398-406), 那几秒内所有 0x11 只能在控制器
 *   缓冲里排队/被丢, APP 每 300ms 回退重传 ⇒ OTA 开头必然空转、seq_gaps 暴涨。
 * R3-D R4: 旧实现断线不清 erase_in_progress ⇒ 重连后 0x20 连吃 NACK(0x02),
 *   APP 3 次即判"设备擦除失败"; 现在 BLE_OnDisconnect 一并作废擦除状态。
 *
 * 状态机由主循环每轮调一次 PROTOCOL_EraseProcess(), 一次只擦**一个单元**
 * (整 64KB 块优先, 尾块/非对齐退化为 4KB 扇区), 擦完 IWDG_FEED() 后立刻返回;
 * 下一轮主循环先跑 TMOS_SystemProcess(), 所以 BLE 上层、看门狗、按键都不会被
 * 整段擦除饿死 (链路层仍在中断里, 从不断链 —— 见 R3-D 文件头证据链)。
 *
 * erase_in_progress 由 TMOS 写、主循环与长按关机读 ⇒ volatile。
 *===========================================================================*/
#define ERASE_TARGET_NONE   0u
#define ERASE_TARGET_USER   1u
#define ERASE_TARGET_OTA    2u

volatile bool erase_in_progress = false;
/* [V4.8.40] 1 = FIN received, still draining flash writes / verifying */
volatile uint8_t  g_tx_finishing = 0u;

/* [V4.8.31] reset-reason forensics: which call site silently dropped the
 * transfer session (the APP then gets NACK(0x06) from the next data block). */
volatile uint32_t g_rsn_tag    = 0u;
volatile uint32_t g_rsn_off    = 0u;
volatile uint32_t g_rsn_gap_ms = 0u;
volatile uint32_t g_rsn_cnt    = 0u;
/* [V4.8.33] frame that hit the FIN/MD5 branch */
volatile uint32_t g_fin_flags = 0u;
volatile uint32_t g_fin_seq   = 0u;
volatile uint32_t g_fin_len   = 0u;
volatile uint32_t g_fin_cmd   = 0u;
volatile uint32_t g_fin_off   = 0u;
volatile uint32_t g_fin_exp   = 0u;
volatile uint32_t g_fin_cnt   = 0u;
/* [V4.8.39] OTA FIN CRC32 mismatch forensics */
volatile uint32_t g_ota_calc_crc   = 0u;
volatile uint32_t g_ota_expect_crc = 0u;
volatile uint32_t g_ota_flash_crc  = 0u;
volatile uint32_t g_ota_seg[8]     = {0u};
volatile uint8_t  g_ota_head[16]   = {0};
volatile uint8_t  g_ota_desc[16]   = {0};
volatile uint8_t  g_ota_tail[16]   = {0};
volatile uint32_t g_ota_cnt        = 0u;
/* [V4.8.45] 0x32/0x33 diagnostics for the APP SN binding path */
volatile uint32_t g_dev32_rx    = 0u;
volatile uint32_t g_dev33_tx    = 0u;
volatile uint32_t g_dev33_after = 0u;

/* [V4.8.34] FIN MD5 forensics */
volatile uint8_t  g_md5_live[16]  = {0};
volatile uint8_t  g_md5_expect[16] = {0};
volatile uint8_t  g_md5_flash[16] = {0};
volatile uint32_t g_md5_diff      = 0u;
volatile uint32_t g_md5_live_diff = 0u;
volatile uint32_t g_md5_off       = 0u;
static volatile uint8_t  erase_target = ERASE_TARGET_NONE;
static volatile uint32_t erase_addr   = 0;
static volatile uint32_t erase_end    = 0;
/* 0x10 到达时若有用户区擦除在跑: 不能打断 (0x2C 还没发), 等它结束后再擦暂存区 */
static volatile uint8_t  ota_erase_pending = 0;
/* 本次擦除窗口是否已经给过"还没擦好"的 NACK (见 HandleDataBlock 的说明)。
 * 只回一帧 ⇒ APP 的连续可重试 NACK 计数最多到 1, 到不了 failTransfer 的 3。 */
static uint8_t           erase_not_ready_nacked = 0;
/* 单块擦除失败的重试次数 (只有主循环访问) */
static uint8_t           erase_retry = 0;
/* R3-F (R3-C L-02/L-06): 本次擦除窗口是否出现过"重试用尽仍失败"的块。
 * 0x10 暂存区: 完成时不置 ota_header_received, 回 NACK(0x02) 并复位会话;
 * 0x20 用户区 : 完成时不发 0x2C (ERASE_DONE), 回 NACK(0x02) 让 APP 判失败,
 *               并计入 flash_write_errors (0x2A 可对账)。
 * 旧实现 `(void)st` 后照样"跳过该块"并声称擦完, APP 会在未擦净的区域上
 * 按位与写数据 —— 只能等到 CRC 失败才暴露。 */
static uint8_t           erase_failed = 0;

/*===========================================================================
 * [V4.37.0] 沉浸对话模式 —— 设备侧状态
 *
 * 目标: 用户连续发送"单页、非逐字"的文字时, 屏幕不再黑屏/进度条:
 *   进入会话后, 每帧写尾部乒乓槽 (A/B 各 512KB), 写完校验通过才切换显示;
 *   擦/写期间只 ANIM_StopNoClear(), 屏幕靠 GRAM 保持, 进度页驱动被抑制。
 *
 * 槽位布局 (由 config.h 给出):
 *   8MB 档 : A=0x700000, B=0x780000 (各 512KB)
 *   32MB档 : A=0x1F00000, B=0x1F80000
 * 会话期间 0x2E 用户区容量上报 = 7MB-1MB = 6MB; 退出即恢复。
 *===========================================================================*/
#if IMMERSIVE_MODE
#define ERASE_TARGET_IMM    3u
volatile uint8_t imm_active = 0u;      /* 1 = 沉浸会话开启 */
static volatile uint8_t imm_target_slot = 0u;   /* 下一帧写哪个槽: 0=A 1=B */
static volatile uint8_t imm_active_slot = 0u;   /* 当前显示的槽: 0=A 1=B */
static volatile uint8_t imm_first_entry = 0u;   /* 首帧: 允许一次进度页 */
static uint32_t imm_write_base = 0u;            /* 本帧写入基址 */
static volatile uint32_t imm_last_tick = 0u;    /* 最近一次沉浸活动 (防遗弃会话占用 1MB) */
static void ImmersiveExit(uint8_t reload);           /* 保留 */

static uint32_t imm_slot_base(uint8_t slot)
{
    uint8_t is32 = (g_flash_total_size == FLASH_TOTAL_SIZE_32MB) ? 1u : 0u;
    if (slot == 0u) {
        return is32 ? IMM_SLOT_A_32MB : IMM_SLOT_A_8MB;
    }
    return is32 ? IMM_SLOT_B_32MB : IMM_SLOT_B_8MB;
}

static uint32_t imm_user_size(void)
{
    uint32_t u = g_flash_user_size;
    if (imm_active && u > (2u * IMM_SLOT_BYTES)) {
        u -= (2u * IMM_SLOT_BYTES);
    }
    return u;
}

uint8_t PROTOCOL_ImmersiveActive(void) { return imm_active; }
static void SendImmersiveReply(uint8_t status);   /* 前置声明: FIN 分支要先回帧 */
#endif

/* 是否存在"真的在途"的写类操作 (擦除 / 正在收数据)。僵尸会话不算在途。 */
static bool TransferInFlight(void)
{
    if (erase_in_progress) return true;
    if (!file_rx.receiving) return false;
    return ((uint32_t)(SYS_GetSysTickCnt() - file_rx.last_rx_tick) < SYS_TICKS(RX_FRESH_MS));
}

/*===========================================================================
 * CRC16 (MODBUS, poly 0xA001, init 0xFFFF)
 *===========================================================================*/
uint16_t CRC16(const uint8_t *data, uint16_t len)
{
    uint16_t crc = CRC16_INIT;
    uint16_t i;
    uint8_t  j;

    for (i = 0; i < len; i++) {
        crc ^= data[i];
        for (j = 0; j < 8; j++) {
            if (crc & 0x0001)
                crc = (uint16_t)((crc >> 1) ^ CRC16_POLY);
            else
                crc >>= 1;
        }
    }
    return crc;
}

/*===========================================================================
 * 帧发送
 *
 * ⚠ 缓冲余量: SendFrame() 内的 frame[256] 必须装得下 帧头 + 最大载荷。
 *   MAX_PAYLOAD_SIZE(240) + FRAME_HEADER_SIZE(6) = 246, 相对 256 留 10B 余量。
 *   下面用 #if 做编译期断言 (不依赖 C11 的 _Static_assert); 若日后调大
 *   MAX_PAYLOAD_SIZE 或 FRAME_HEADER_SIZE, 这里会先报错而不是静默越界。
 *   常量 246 就是"帧缓冲 256 - 10 余量"的允许上限, 改缓冲时要同步改这里。
 *===========================================================================*/
#if (FRAME_HEADER_SIZE + MAX_PAYLOAD_SIZE > 246)
#error "SendFrame 的 frame[256] 装不下 FRAME_HEADER_SIZE + MAX_PAYLOAD_SIZE"
#endif

static void ParseHeader(const uint8_t *data, FrameHeader_t *hdr)
{
    hdr->cmd   = data[0];
    hdr->seq   = ((uint16_t)data[1] << 8) | data[2];
    hdr->len   = ((uint16_t)data[3] << 8) | data[4];
    hdr->flags = data[5];
}

static void SendFrame(uint8_t cmd, uint16_t seq, uint8_t flags,
                      const uint8_t *payload, uint16_t len)
{
    uint8_t  frame[256];
    uint16_t i;

    /* 未连接 = 没有收件人, 不算故障: 直接丢弃且**不**计 ble_notify_fails。
     * (BLE_Notify 在未连接时返回 bleNotConnected, 若在这里计数, 那么所有
     *  "无连接也要发的状态帧" —— 充电跳变 0x27/0x31、过温停播事件 6、
     *  低电预警、按键暂停/继续 —— 都会把错误计数刷成假故障,
     *  上电自检页与 CMD=0x2A 就再也反映不出真实问题。) */
    if (!BLE_IsConnected()) return;

    if (len > MAX_PAYLOAD_SIZE) len = MAX_PAYLOAD_SIZE;

    frame[0] = cmd;
    frame[1] = (uint8_t)(seq >> 8);
    frame[2] = (uint8_t)(seq & 0xFF);
    frame[3] = (uint8_t)(len >> 8);
    frame[4] = (uint8_t)(len & 0xFF);
    frame[5] = flags;

    for (i = 0; i < len; i++) {
        frame[6 + i] = payload[i];
    }

    /*------------------------------------------------------------------------
     * R3-D R11: 区分"忙"与"真失败"
     *
     * BLE_Notify 的返回码里, blePending(BLE_NOTIFY_BUSY) 表示通知**没排上队**
     * (上一笔确认未回 / 协议栈暂时没缓冲), 连接还在, 帧并没有发出去 —— 但它
     * **不是固件故障**: APP 的 300ms ACK 超时会从 lastAckedOffset 重传同一块
     * (FileTransferManager.kt:54,373-385), 重传时会再发一帧新通知。
     * 旧写法把所有非 0 返回都计进 ble_notify_fails, 结果 0x2A 第 4 项与自检页
     * 的 ERR 行会被"忙"刷成假故障, 真正的 bleMemAllocError/未订阅反而被淹没。
     * ⇒ 只有真正的错误才计数; 忙既不重试也不计数 (重试会与 APP 的重传叠加)。
     *----------------------------------------------------------------------*/
    {
        /* [V4.8.47] park-and-retry lives in ble_gatt.c (TMOS context) */
        uint8_t st = BLE_NotifyRetry(frame, (uint16_t)(FRAME_HEADER_SIZE + len));

        if (st != BLE_NOTIFY_BUSY && st != 0u) {
            g_errors.ble_notify_fails++;
        }
    }
}


static void SendACK(uint16_t seq, uint32_t offset)
{
    uint8_t payload[6];

    payload[0] = (uint8_t)(seq >> 8);
    payload[1] = (uint8_t)(seq & 0xFF);
    payload[2] = (uint8_t)(offset >> 24);
    payload[3] = (uint8_t)(offset >> 16);
    payload[4] = (uint8_t)(offset >> 8);
    payload[5] = (uint8_t)(offset & 0xFF);
    SendFrame(CMD_ACK, 0, 0, payload, 6);
}

static void SendNACK(uint8_t error, uint16_t ref_seq)
{
    uint8_t payload[3];

    payload[0] = error;
    payload[1] = (uint8_t)(ref_seq >> 8);
    payload[2] = (uint8_t)(ref_seq & 0xFF);
    SendFrame(CMD_NACK, 0, 0, payload, 3);
}

/*---------------------------------------------------------------------------
 * CMD=0x25 电量应答 (6B)
 *   [0-1] 电压 mV (u16 大端)  [2] 百分比  [3] 充电状态  [4-5] 温度 (0.1°C 有符号大端)
 *
 * ⚠ 温度无效时发 **0x8000** (V4.11.17 改): battery.c 用 ±999.0°C 表示
 *   "短路/未接" (-999.0) 与"过冷饱和" (+999.0) (battery.c:206-208), 即 ±9990。
 *   旧实现把这两个哨兵值原样放进载荷, 而 APP 现行解析 (ProtocolHelper.kt:453-466)
 *   会把它们当成**合法**温度显示出来 ("温度 -999.0°C" 看着像真数据), NaN 兜底只在
 *   载荷缺字节时生效 (ControlViewModel.kt:267-269)。改成 0x8000 后 APP 现行解析得
 *   -3276.8°C —— 明显越界, 可判无效 (协议里没有"温度有效位", 需两端同改,
 *   已记入 R1 报告 §4-A17)。
 *   过温判定不受影响: TEMP_Poll() 本来就把 |c| ≥ 900 的读数当哨兵忽略
 *   (battery.c:253-256), 本函数只改"报给 APP 的字节"。
 *---------------------------------------------------------------------------*/
#define TEMP_SENTINEL_DC   9000        /* ±999.0°C = ±9990 (0.1°C 定点) 的无效阈值 */

static void SendBatteryReply(void)
{
    uint16_t mv   = BAT_GetVoltage_mV();
    uint8_t  pct  = BAT_GetPercentage();
    uint8_t  chg  = (uint8_t)CHG_GetStatus();
    int16_t  temp = TEMP_GetCelsius_dC();
    uint8_t  payload[6];

    if (temp >= TEMP_SENTINEL_DC || temp <= -TEMP_SENTINEL_DC) {
        temp = (int16_t)0x8000;                   /* 传感器无效: 发约定的无效值 */
    }

    payload[0] = (uint8_t)(mv >> 8);
    payload[1] = (uint8_t)(mv & 0xFF);
    payload[2] = pct;
    payload[3] = chg;
    payload[4] = (uint8_t)((temp >> 8) & 0xFF);   /* 大端序高字节 */
    payload[5] = (uint8_t)(temp & 0xFF);          /* 大端序低字节 */
    SendFrame(CMD_BATTERY_REPLY, 0, FLAG_ACK_REQ, payload, 6);
}

void PROTOCOL_SendBatteryReply(void)
{
    SendBatteryReply();
}

void PROTOCOL_SendErrorReport(void)
{
    uint8_t payload[9];

    /* 每项只取低 8 位 (布局与 APP 约定固定, 不改) */
    payload[0] = (uint8_t)(g_errors.crc16_errors & 0xFF);
    payload[1] = (uint8_t)(g_errors.flash_write_errors & 0xFF);
    payload[2] = (uint8_t)(g_errors.flash_verify_errors & 0xFF);   /* 校验失败: 回读校验 + MD5/CRC32 */
    payload[3] = (uint8_t)(g_errors.ble_notify_fails & 0xFF);
    payload[4] = (uint8_t)(g_errors.ota_crc32_fails & 0xFF);
    payload[5] = (uint8_t)(g_errors.anim_load_fails & 0xFF);
    payload[6] = (uint8_t)(g_errors.file_size_rejects & 0xFF);
    payload[7] = (uint8_t)(g_errors.seq_gaps & 0xFF);
    payload[8] = (uint8_t)(g_errors.hard_faults & 0xFF);

    SendFrame(CMD_ERROR_REPORT, 0, 0, payload, 9);
}

/*---------------------------------------------------------------------------
 * CMD=0x27 状态应答 (V4.1.0)
 *
 *   payload[0] = ANIM 状态 (0 IDLE / 1 PLAYING / 2 PAUSED) —— 与 V4.0.x 相同
 *   payload[1] = 状态位 (V4.0.x 该字节恒 0), 位定义见 config.h 的 STA_*
 *
 * ⚠ payload[0] 是**三态枚举** (0 IDLE / 1 PLAYING / 2 PAUSED), 不再扩展:
 *   IDLE 既是"没在播"也是"过温停播", APP 端结合 payload[1] 的状态位与温度查询区分。
 *   (过温不进这一字节是协议语义本身, 不是为迁就旧版本而做的妥协。)
 * ⚠ V4.11.17 起"暂停"与"是否有文件"正交 (见 animation.c 的 ANIM_Pause):
 *   无文件时被远控暂停 ⇒ payload[0]=2 (PAUSED) 且 bit0=1, 继续后回到 IDLE。
 *   这样 BleDeviceGateway.kt:94-98 等的那一帧在任何状态下都拿得到, 不会 3s 假超时。
 *---------------------------------------------------------------------------*/
static uint8_t shutting_down = 0;

void PROTOCOL_SetShuttingDown(uint8_t on)
{
    shutting_down = on ? 1u : 0u;
}

uint8_t PROTOCOL_GetStatusBits(void)
{
    uint8_t bits = 0;

    /* bit0 已暂停: 只认 ANIM_PAUSED (ANIM_IDLE 是"没在播/过温停播", 不是暂停)。
     * V4.11.17 起 IDLE 也能被远控暂停 —— 那时状态本身就是 ANIM_PAUSED, 本位置 1
     * 表示"设备处于暂停态", 不代表"有一帧画面被冻住"。 */
    if (ANIM_IsReady() && ANIM_GetStatus() == ANIM_PAUSED) {
        bits |= STA_PAUSED;
    }
    /* bit1/bit2 充电中 / 已充满: 读引脚实况（刚检测到跳变时快照未更新），
     * 但必须与 CHG_Poll() 同一判据：**双低 = 充电检测异常，两位都不置**。
     * 旧实现只判 CHRG 低就置"充电中"，LGS4056 与 MCU 断线(双低)时 APP 会误报充电。 */
    {
        uint8_t chrg = CHG_READ();
        uint8_t done = DONE_READ();

        if (chrg && !done) {
            bits |= STA_CHARGING;
        } else if (!chrg && done) {
            bits |= STA_CHARGE_DONE;
        }
    }
    /* bit3 低电预警: 未插充电器且电压 < 3600mV */
    if (!CHG_READ() && !DONE_READ() && BAT_GetVoltage_mV() < PWR_ON_MV) {
        bits |= STA_LOW_BATTERY;
    }
    /* bit4 已进入关机流程 (只在 PWR_ShutdownCore 发最后一帧前置位) */
    if (shutting_down) {
        bits |= STA_SHUTTING_DOWN;
    }
    /* bit5-7 控制项实际档位 (V4.11.17 新增; R1-016 的回报侧)
     *   编码: bit5 背光开关 / bit6-7 屏幕方向 (0..3) —— 见 config.h 的 STA_*。
     * 为什么能塞进"保留位": APP 的 ProtocolHelper.parseStatusFlags() 只读
     *   bit0~bit4, 不做"未知位即拒收"(整条只校验长度 == 2B), 因此置起这三位的
     *   0x27 在 APP 侧**不会**被丢弃, 只是暂时不解析 (回灌 UI 属 APP 轮 §4-A16)。
     * 为什么必须是 0x27 而不是新指令: 0x27 是 APP 侧各页面共用的状态快照, 每次
     *   状态变化都会主动上报, 是最省的一条通路 (APP 现行命令表里没有"读控制项")。 */
    bits |= STA_CTRL_BITS(LCD_GetDirection(), LCD_Backlight_GetOn());
    return bits;
}

static void SendStatusReply(void)
{
    uint8_t payload[2];

    payload[0] = ANIM_IsReady() ? ANIM_GetStatus() : (uint8_t)ANIM_IDLE;
    payload[1] = PROTOCOL_GetStatusBits();
    SendFrame(CMD_STATUS_REPLY, 0, FLAG_ACK_REQ, payload, 2);
}

void PROTOCOL_SendStatusReport(void)
{
    SendStatusReply();
}

/*---------------------------------------------------------------------------
 * CMD=0x31 事件上报 (V4.1.0 新增, 见 config.h 的 EVT_* )
 *   帧: CMD=0x31, SEQ=0, FLAGS=0, payload = [event_code][param]
 *   param = 设备当前百分比 (0~100), 无意义时由调用方传 0。
 *   未连接时由 SendFrame 统一丢弃 (不计故障), 因此这里不再单独判连接。
 *---------------------------------------------------------------------------*/
void PROTOCOL_SendEvent(uint8_t code, uint8_t param)
{
    uint8_t payload[2];

    payload[0] = code;
    payload[1] = param;
    SendFrame(CMD_EVENT_REPORT, 0, 0, payload, 2);
}

/*---------------------------------------------------------------------------
 * CMD=0x29 固件版本应答 —— **4 字节: MAJOR / MINOR / PATCH / 保留(0)**
 *
 * ⚠ 上报的是**三段完整版本**, 与 APP tag、服务器固件行 (ver = "4.11.17") 同形:
 *   APP 侧 ProtocolHelper.parseFwVersionReply(payload) 把三段都解出来
 *   (patch 在 APP 拼串/握手里被丢掉是 APP 缺陷 §4-A1 —— 固件**不**为它改格式)。
 * ⚠ 与 OTA 降级判据的口径关系: 比较用的是 FW_VERSION_ENCODED, 它按 APP 现行
 *   0x10 头的 u16 语义只编码 (MAJOR<<8)|MINOR —— 即"上报口径"与"比较口径"取自
 *   同一对字节, 只有 PATCH 不参与比较 (原因见 config.h 文件头说明)。
 *---------------------------------------------------------------------------*/
static void SendFWVersionReply(void)
{
    uint8_t payload[4];

    payload[0] = FW_VERSION_MAJOR;
    payload[1] = FW_VERSION_MINOR;
    payload[2] = FW_VERSION_PATCH;
    payload[3] = 0;
    SendFrame(CMD_FW_VERSION_REPLY, 0, FLAG_ACK_REQ, payload, 4);
}

/*---------------------------------------------------------------------------
 * CMD=0x2E 存储容量应答 (10 字节, 大端)
 *   [0-3] user_area_bytes      用户数据区可用字节 (.cu 文件上限)
 *   [4-7] external_flash_size  外置 Flash 总容量 (8MB / 32MB)
 *   [8]   tier_code            1 = 8M 档, 2 = 32M 档
 *   [9]   reserved             保留, 恒 0
 * 数值全部取自运行时 JEDEC 检测结果 (g_flash_user_size / g_flash_total_size),
 * 因此换 Flash 容量后 APP 自动跟随。
 *
 * ⚠ V4.7.0 起本应答**只有 10 字节**: caps 位域 / max_frames / ext_version 已删除
 *   (详见 config.h 的 V4.7.00 说明)。容量上限不再由固件估算 —— 两个档位 × 两种
 *   帧格式各有一个真值, 单个 u8 字段表达不了, 改由 APP 按档位与帧格式计算。
 *---------------------------------------------------------------------------*/
static void SendStorageReply(void)
{
    uint8_t  payload[10];
    uint32_t user  = g_flash_user_size;
    uint32_t total = g_flash_total_size;

#if IMMERSIVE_MODE
    user = imm_user_size();              /* 沉浸会话期间 7MB->6MB */
#endif

    payload[0]  = (uint8_t)(user >> 24);
    payload[1]  = (uint8_t)(user >> 16);
    payload[2]  = (uint8_t)(user >> 8);
    payload[3]  = (uint8_t)(user);
    payload[4]  = (uint8_t)(total >> 24);
    payload[5]  = (uint8_t)(total >> 16);
    payload[6]  = (uint8_t)(total >> 8);
    payload[7]  = (uint8_t)(total);
    payload[8]  = (g_flash_cap_code == SN_FLASH_FLAG_32MB) ? 2 : 1;
    payload[9]  = 0;                       /* 保留 (caps 位域已在 V4.7.0 删除) */

    SendFrame(CMD_STORAGE_REPLY, 0, FLAG_ACK_REQ, payload, 10);
}

/*---------------------------------------------------------------------------
 * CMD=0x30 播放统计应答 (12 字节, 大端)
 * 用途: 上板量化"动态刷新省了多少" —— 跳过行数越多、写 KB 越少越省。
 *   [0-1]  最近帧周期 ms
 *   [2-3]  平均帧周期 ms (1/8 指数平均)
 *   [4-5]  已播放记录数 (低 16 位)
 *   [6-7]  被跳过的行数 (低 16 位; DELTA 中未变化的行)
 *   [8-9]  从外置 Flash 读出的 KB (低 16 位)
 *   [10-11] 实际推给屏幕的 KB (低 16 位)
 *---------------------------------------------------------------------------*/
static void SendStatsReply(void)
{
    uint8_t  payload[12];
    uint32_t v;

    v = g_anim_stats.last_period_ms;  payload[0]  = (uint8_t)(v >> 8);  payload[1]  = (uint8_t)v;
    v = g_anim_stats.avg_period_ms;   payload[2]  = (uint8_t)(v >> 8);  payload[3]  = (uint8_t)v;
    v = g_anim_stats.records_played;  payload[4]  = (uint8_t)(v >> 8);  payload[5]  = (uint8_t)v;
    v = g_anim_stats.skipped_rows;    payload[6]  = (uint8_t)(v >> 8);  payload[7]  = (uint8_t)v;
    v = g_anim_stats.read_kb;         payload[8]  = (uint8_t)(v >> 8);  payload[9]  = (uint8_t)v;
    v = g_anim_stats.write_kb;        payload[10] = (uint8_t)(v >> 8);  payload[11] = (uint8_t)v;

    SendFrame(CMD_STATS_REPLY, 0, FLAG_ACK_REQ, payload, 12);
}

/*---------------------------------------------------------------------------
 * CMD=0x33 设备信息应答 (16 字节, 大端) —— V4.2.00 新增
 * 用途: APP 目前只能从 BLE 广播名里拿 SN, 也无法判断"SN 型号位的存储语义"与
 *   "设备实测的存储档位"是否一致; 本帧把两者与设备侧的比对结论一起报上去,
 *   供 APP 做四重校验 (SN 合法性 / SN 型号位 vs 实测存储 / 广播码 vs 上报 SN /
 *   联网数据库校验)。
 *   [0-3]   sn            SN 值（十进制整数, 无前导零）; 未烧录或非法时为 0
 *   [4]     sn_flag       SN 型号位（8 位补零后的第 1 位; 0 = 8MB, 1 = 32MB）;
 *                         未烧录时为 0
 *   [5]     tier_code     实测存储档位: 1 = 8MB(W25Q64), 2 = 32MB(W25Q256)
 *   [6]     sn_ok         0 = 未烧录/非法, 1 = 合法
 *                         判据 = SN02 记录有效 (magic ∧ CRC16 ∧ Luhn ∧ 型号位
 *                         0/1), 与 SN_Read() != 0 完全同源 (P7 §5.1)
 *   [7]     sn_store_ok   0 = SN 型号位 != 实测档位 (不匹配), 1 = 一致
 *   [8-11]  flash_total   外置 Flash 总容量字节 (g_flash_total_size)
 *   [12]    reserved      保留, 恒 0
 *   [13-15] reserved      保留, 恒 0
 *
 * ⚠ sn_store_ok 只在"已烧录"时才可能为 0: 未烧录 (sn_ok = 0) 时固定回 1 ——
 *   否则一台还没烧 SN 的新机器会同时报"未烧录"与"SN 与存储不匹配"两个问题,
 *   APP 会弹出误导性的硬件告警。"未烧录"由 sn_ok 单独表达。
 *   V4.11.17 已向 APP 侧逐条核对过, 这是 **APP 期望的口径, 不得改**:
 *     · DeviceVerifier.kt:116 `passed = snOk && storeOk && broadcastOk` —— 未烧录时
 *       sn_ok=0 就足以让整条校验链判**不通过** (UI: VerifyState.kt:26 →
 *       verify_attention, 显示 SN 取 displaySn = 0), 不存在"未烧录却报通过";
 *     · DeviceVerifierTest.kt:178-189 `verify_snNotOk_failsAndHidesSn` 把未烧录这一档
 *       钉死为 snOk=false / storeOk=**true** / broadcastOk=**true** / passed=false ——
 *       即本帧必须"sn=0, sn_flag=0, sn_ok=0, sn_store_ok=1", 少一样就与 APP 单测冲突;
 *     · ② 判据回答的是"SN 型号位与实测档位是否一致", 未烧录时这个比较无意义, 由 ①
 *       单独表达"没有合法 SN"; ③ 判据是"广播码 == 上报 SN"的**相等**判断 (DeviceVerifier.kt:100),
 *       0 == 0 因此为真 —— 这属于 APP 侧的判据设计, 记在报告里, 固件不迁就也不越权。
 *   ⚠ sn_flag 在未烧录时恒 0 与 tier_code=2 并存**不是**矛盾: sn_ok=0 已经声明"这一位
 *     没有含义", APP 侧 snFlag 只用于失败原因文案 (DeviceVerifier.kt:171), 不参与任何
 *     档位判定 (档位的唯一权威是 0x2E[8], 见 BLEConstants.GenTier 的类注释)。
 * ⚠ 与 0x2E 的关系: 两者互不干扰 —— 0x2E 报容量与档位 (10B), 本帧报 SN 与
 *   "SN 型号位 vs 实测档位"的一致性结论 (16B)。字段有效性判据就是长度恰好 16B。
 *---------------------------------------------------------------------------*/
static void SendDeviceInfoReply(void)
{
    uint8_t  payload[16];
    uint32_t sn      = SN_Read();
    uint8_t  sn_ok   = (sn != 0u) ? 1u : 0u;      /* 未烧录/非法 (>99999999) 都为 0 */
    uint8_t  sn_flag = sn_ok ? SN_GetFlashFlag() : 0u;
    uint32_t total   = g_flash_total_size;

    payload[0] = (uint8_t)(sn >> 24);
    payload[1] = (uint8_t)(sn >> 16);
    payload[2] = (uint8_t)(sn >> 8);
    payload[3] = (uint8_t)(sn);

    payload[4] = sn_flag;                         /* SN 型号位 (0=8MB, 1=32MB) */
    payload[5] = (g_flash_cap_code == SN_FLASH_FLAG_32MB) ? 2 : 1;   /* 实测档位 */
    payload[6] = sn_ok;
    /* 已烧录才比对"SN 型号位 vs 实测档位"; 未烧录时回 1 (由 sn_ok 表达未烧录) */
    payload[7] = sn_ok ? ((sn_flag == g_flash_cap_code) ? 1u : 0u) : 1u;

    payload[8]  = (uint8_t)(total >> 24);
    payload[9]  = (uint8_t)(total >> 16);
    payload[10] = (uint8_t)(total >> 8);
    payload[11] = (uint8_t)(total);

    payload[12] = 0;                              /* 保留 (info_version 已在 V4.7.0 删除) */
    payload[13] = 0;
    payload[14] = 0;
    payload[15] = 0;

    g_dev33_tx++;
    SendFrame(CMD_DEVICE_INFO_REPLY, 0, FLAG_ACK_REQ, payload, 16);
    g_dev33_after++;
}

/*---------------------------------------------------------------------------
 * CMD=0x36 产线 QC 读回 (14 字节, 大端) —— V4.12.0 新增 (服务器 P7 §5.1)
 *
 * 请求: LEN=0; 应答: CMD=0x36, SEQ = 请求 SEQ, FLAGS=0, LEN=14。
 *   [0..3]  sn             SN_Read(); 记录无效/未烧录 ⇒ 0 (整个数值为 0 的哨兵)
 *   [4..11] uid            GET_UNIQUE_ID() 的 8B, **按 Buffer 原始顺序原样上报**
 *                          (不转换字节序 —— 服务器 bind 收到的就是这 8B)
 *   [12]    sn_record_ok   1 = SN02 有效 (magic ∧ CRC16 ∧ Luhn ∧ 型号位已定义)
 *   [13]    key_record_ok  1 = KEY1 有效 (magic ∧ CRC16)
 *
 * ⚠ 这是产线工装命令, APP 源码里没有 0x36 (见服务器 P53 记录), 不影响常规查询。
 * ⚠ **密钥值绝不出现在本帧**; 本帧只回 key_record_ok 这一位结论。
 *
 * UID 来源 (已核实源码): StdPeriphDriver/inc/CH58x_flash.h:260-266 声明
 *   `void GET_UNIQUE_ID(uint8_t *Buffer)`, 实现见 CH58x_flash.c:215-240:
 *   读 ROM_CFG_MAC_ADDR (0xFF018) 起 6B, 再加 2B 派生值填满 8B。Buffer 必须
 *   4 字节对齐。这就是服务器收到的 8B, 本函数不做任何字节序转换。
 *   ⚠ 头文件注释称 "64 bit unique ID", 但本 SDK 副本的实现不是直接读一个 8B
 *     寄存器, 而是 6B ROM 信息 + 2B 派生值 —— 以实际 API 为准, 只保证 8B 原样上报。
 *---------------------------------------------------------------------------*/
static void SendQcReadback(uint16_t seq)
{
    uint8_t  payload[14];
    uint8_t  uid[8] __attribute__((aligned(4)));
    uint32_t sn     = SN_Read();                      /* 无效记录 ⇒ 0 */
    uint8_t  sn_ok  = (uint8_t)((sn != 0u) ? 1u : 0u);
    uint8_t  key_ok = KEY_Valid();

    memset(uid, 0, sizeof(uid));
    GET_UNIQUE_ID(uid);                               /* 8B, 原始顺序 */

    payload[0] = (uint8_t)(sn >> 24);
    payload[1] = (uint8_t)(sn >> 16);
    payload[2] = (uint8_t)(sn >> 8);
    payload[3] = (uint8_t)(sn);
    memcpy(&payload[4], uid, sizeof(uid));
    payload[12] = sn_ok;
    payload[13] = key_ok;

    SendFrame(CMD_QC_READBACK, seq, 0, payload, sizeof(payload));
}

/*===========================================================================
 * 文件头 / 数据块
 *
 * 正常传输时序 (与 APP 的 FileTransferManager 一致):
 *   1. CMD=0x20 擦除用户区 → ACK → 后台逐块擦除 → CMD=0x2C 擦除完成;
 *   2. CMD=0x01 文件头 (总长 + 整文件 MD5);
 *   3. CMD=0x02 数据块, 每块 238B 数据 + 2B CRC16, 每 10 块回 ACK;
 *   4. 最后一包 (FLAG_FIN) 先比对 MD5/CRC32: 不匹配 → 只发 NACK(0x06);
 *      匹配 (OTA 还要过 50% 电量门禁) → **才**发收尾 ACK ⇒ APP 进 COMPLETED。
 *   5. 无会话 / 会话类型不符的数据块 → 只发 NACK(0x06), 绝不静默丢。
 * OTA 走同一套时序, 只是把 0x01/0x02 换成 0x10/0x11 且校验用 CRC32。
 *===========================================================================*/
/*---------------------------------------------------------------------------
 * 作废全部传输状态 —— 上电 / 断线 / RST 标志 / **任何一条拒绝分支**都走这里
 *
 * memset 会把 ota_header_received 一起清 0, 这是**必须**的:
 *   该标志表示"本次连接已经擦过 OTA 暂存区"。若跨连接保留, 第二次升级就会跳过擦除,
 *   而 W25_Write() 只在扇区首才擦除、数据块又是 238B 步进(永远不落在扇区首),
 *   于是新固件会按位 AND 写进旧固件残留的数据里 —— 必须每次传输都重新擦。
 *
 * ⚠ V4.11.17: 拒绝分支**只清 receiving 是不够的** —— is_ota 会留在 true 上, 而下面
 *   BLE_OnWriteCallback 的分派里有一条 `receiving && is_ota` 的门禁。留下这种
 *   "半个会话"会让随后的同类数据块进到错误的分支里; 更糟的是 receiving=false 时
 *   数据块原本是**静默丢弃**的, APP 拿不到任何回帧, 只能每 300ms 重传同一批块,
 *   一路空转到 BleDeviceGateway 的 4 分钟整体超时, 两端都不报错 (见
 *   HandleDataBlock 里的 NACK 分支)。⇒ 拒绝分支必须整块复位。
 *---------------------------------------------------------------------------*/
static void ResetTransferState(void)
{
    g_rsn_cnt++;
    g_tx_finishing = 0u;
    memset(&file_rx, 0, sizeof(file_rx));
}

/*---------------------------------------------------------------------------
 * 传输期停播 —— 把播放引擎从用户区上摘下来 (V4.11.17 加)
 *
 * 为什么必须停: 动画引擎逐条从**用户区**读记录 (animation.c 的 cu_base_addr 就落在
 *   FLASH_USER_START, 见 ANIM_LoadFile 末尾的提交段 :386)。擦除/写入期间继续播 =
 *   一边擦一边读, 读到的是半擦除(0xFF)或半写入的数据 ⇒ 花屏/整屏乱码; 更糟的是坏
 *   记录头/坏掩码会让 ANIM_Process 走 ANIM_Stop 并 anim_load_fails++
 *   (animation.c:497-501, 527-531, 548-552) —— 本机在"什么都没坏"的情况下自己刷出
 *   一串假故障。
 *
 * 为什么只能由设备自己停: APP 的传输流程是 **校验 → 容量 → 0x20 擦除 → 等 0x2C
 *   → 0x01 文件头 → 0x02 数据块** (ImageQueueViewModel.kt:1287-1329 sendCuFile;
 *   FileTransferManager.kt:172-193 startEraseSequence), 全程**不发**暂停命令 ——
 *   makePauseResume 只有控制页/远控的暂停按钮会发 (ControlViewModel.kt:214,220 /
 *   DeviceViewModel.kt:264,276 / BleDeviceGateway.kt:94-98)。0x27 是 APP 侧播放
 *   状态的唯一权威来源 (ControlViewModel.kt:273-298), 所以"停播"只能由固件发起
 *   并主动上报; 等 APP 先暂停是等不到的。
 *
 * ⚠ 只发 0x27, **不发** 0x31 事件: 事件 1/6 的语义分别是"已暂停"与"已停止播放
 *   (过温等异常)" (BLEConstants.kt:94-105), 传输期停播既不是用户暂停也不是异常 ——
 *   弹一条"设备已停止播放"是假告警。收尾自动播放同理**不**发事件 2 ("已继续",
 *   其语义含过温恢复续播, 不含换文件), APP 有自己的"传输完成!"提示
 *   (ImageQueueFragment.kt:414)。
 *
 * ⚠ 与 0x23 暂停/继续的关系: 传输期若收到远控"暂停", 仍按 HandlePauseResume 走
 *   (进入 PAUSED 并回帧); 但收尾成功后**一律**进入 PLAYING —— 新文件必须显示,
 *   暂停状态不跨传输保留 (见 HandleDataBlock 的 FIN 分支)。
 *---------------------------------------------------------------------------*/
static void StopPlaybackForTransfer(void)
{
#if IMMERSIVE_MODE
    if (imm_active) {
        ANIM_StopNoClear();          /* 沉浸模式: 只停播, 屏上旧帧由 GRAM 保持 */
        return;
    }
#endif
    ANIM_Stop();                     /* 状态置 IDLE + 清屏: 屏上内容已不可信 */
    PROTOCOL_SendStatusReport();     /* 0x27: 让 APP 立刻看到 IDLE (bit0=0) */
}

static void HandleFileHeader(const uint8_t *payload, uint16_t len, uint16_t seq)
{
    if (len < 22) {
        /* 负载不足 22B (4B total_size + 16B MD5 + 2B reserved): 旧写法直接 return ——
         * 一句话都不回, APP 只能等到 300ms 超时再从窗口头重传, 表现是"传输迟迟不动"
         * 而没有任何原因码 (R1-019)。V4.11.17 起回一帧 NACK(0x03) 让它立刻失败并说明
         * 原因 (尺寸/格式类错误用 0x03 是现行码表里最贴切的)。 */
        SendNACK(NACK_ERR_SIZE, seq);
        return;
    }

    file_rx.total_size = ((uint32_t)payload[0] << 24) | ((uint32_t)payload[1] << 16)
                       | ((uint32_t)payload[2] << 8)  | payload[3];

#if IMMERSIVE_MODE
    /* 普通 0x01 到达 => 自动退出沉浸会话 (1MB 归还), 防止写进乒乓槽 */
    if (imm_active) { ImmersiveExit(0u); }
#endif

    if (file_rx.total_size > g_flash_user_size) {
        g_errors.file_size_rejects++;
        SendNACK(NACK_ERR_SIZE, 0);
        g_rsn_tag = 1u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
        ResetTransferState();          /* 拒绝即整块复位: 见上方说明 */
        return;
    }

    memcpy(file_rx.md5_expected, &payload[4], 16);

    file_rx.current_offset = 0;
    file_rx.last_ack_cnt   = 0;
    file_rx.highest_seq    = 0;
    file_rx.expected_seq   = 0;
    file_rx.receiving      = true;
    file_rx.is_ota         = false;
    file_rx.last_rx_tick   = SYS_GetSysTickCnt();   /* 会话从此算"活着" */

    MD5_Init(&file_rx.md5_ctx);

    /* 从这一刻起用户区会被 0x02 数据块改写 ⇒ 停播清屏 (见 StopPlaybackForTransfer)。
     * ⚠ 放在**尺寸门禁之后**: 一个被 0x03 拒掉的文件头不该把屏清黑。
     * ⚠ 当前 APP 的时序里 0x20 擦除已经停过一次 (HandleEraseUserData), 这里是
     *   第二道: 数据的写入发生在文件头之后, 只要"要写用户区"就保证引擎没在跑
     *   (不依赖"上一条 0x20 一定到过"这个前提)。重复调用代价 = 一次 31ms 的
     *   LCD_Clear + 一帧 0x27, 相对整轮传输可忽略。 */
    StopPlaybackForTransfer();
}


/*===========================================================================
 * [V4.8.27] async flash-write FIFO (throughput measure #1)
 *
 * The BLE GATT write callback used to program + verify the flash synchronously
 * (2..5 ms per 238-byte block).  Accepted blocks are queued here (one memcpy)
 * and the main loop writes them in order via PROTOCOL_FlashProcess().
 *===========================================================================*/
#define FLASH_FIFO_SIZE      8u

typedef struct {
    uint32_t addr;
    uint16_t seq;
    uint16_t len;
    uint8_t  data[MAX_PAYLOAD_SIZE];
} flash_fifo_item_t;

static flash_fifo_item_t  s_ff[FLASH_FIFO_SIZE];
static volatile uint32_t  s_ff_head = 0u;
static volatile uint32_t  s_ff_tail = 0u;

volatile uint32_t g_ff_max    = 0u;   /* FIFO high-water mark */
volatile uint32_t g_ff_writes = 0u;   /* blocks programmed by the consumer */
volatile uint32_t g_ff_us_sum = 0u;   /* [V4.8.28] sum of per-block write us */
volatile uint32_t g_ff_us_max = 0u;   /* [V4.8.28] worst per-block write us */
volatile uint32_t g_ff_us_n   = 0u;   /* [V4.8.28] timed blocks */
volatile uint32_t g_ff_sync   = 0u;   /* [V4.8.28] FIFO-full refusals */
volatile uint32_t g_ff_fail_addr   = 0u;   /* [V4.8.30] last failing block addr */
volatile uint32_t g_ff_fail_status = 0u;   /* [V4.8.30] last failing W25 status */
volatile uint32_t g_ff_fail_cnt    = 0u;   /* [V4.8.30] retries of that block */

static uint8_t FlashFifoPending(void)
{
    return (s_ff_head != s_ff_tail) ? 1u : 0u;
}

static uint8_t FlashFifoPush(uint32_t addr, uint16_t seq,
                             const uint8_t *data, uint16_t len)
{
    uint32_t h = s_ff_head;
    flash_fifo_item_t *it;

    if (len > MAX_PAYLOAD_SIZE) { return 0u; }
    if (((h + 1u) & (FLASH_FIFO_SIZE - 1u)) == (s_ff_tail & (FLASH_FIFO_SIZE - 1u))) {
        return 0u;                                  /* full */
    }
    it = &s_ff[h & (FLASH_FIFO_SIZE - 1u)];
    it->addr = addr;
    it->seq  = seq;
    it->len  = len;
    memcpy(it->data, data, len);
    s_ff_head = h + 1u;
    if ((s_ff_head - s_ff_tail) > g_ff_max) {
        g_ff_max = s_ff_head - s_ff_tail;
    }
    return 1u;
}

static void FlashFifoPop(void)
{
    s_ff_tail++;
}

/* Program + verify all queued blocks in order.
 * Returns 0 when a write failed and the transfer state was reset. */
uint8_t PROTOCOL_FlashProcess(void)
{
    if (erase_in_progress) {
        return 1u;
    }
    while (FlashFifoPending() != 0u) {
        flash_fifo_item_t *it = &s_ff[s_ff_tail & (FLASH_FIFO_SIZE - 1u)];
        uint32_t t0 = SYS_GetSysTickCnt();
        W25_Status_t st = W25_WriteStream(it->addr, it->data, it->len, 20u);
        {
            /* 15 MHz SysTick (HCLK/8) -> ticks/15 = us */
            uint32_t us = (SYS_GetSysTickCnt() - t0) / 15u;
            g_ff_us_sum += us;
            g_ff_us_n++;
            if (us > g_ff_us_max) { g_ff_us_max = us; }
        }

        if (st != W25_OK) {
            /* [V4.8.30] a rare page write failure must not kill the whole
             * transfer: keep the block and retry on the next main-loop turn
             * (the offset was already ACKed, FIFO order is preserved). */
            g_ff_fail_addr   = it->addr;
            g_ff_fail_status = (uint32_t)st;
            g_ff_fail_cnt++;
            if (g_ff_fail_cnt < 200u) {
                return 1u;
            }
            if (st == W25_ERR_VERIFY_FAIL) {
                g_errors.flash_verify_errors++;
            } else {
                g_errors.flash_write_errors++;
            }
            SendNACK(NACK_ERR_FLASH_WRITE, it->seq);
            FlashFifoPop();
            g_rsn_tag = 2u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
            ResetTransferState();
            return 0u;
        }
        g_ff_fail_cnt = 0u;
        g_ff_writes++;
        FlashFifoPop();
    }
    return 1u;
}

static void HandleDataBlock(uint16_t seq, uint8_t flags,
                            const uint8_t *payload, uint16_t len)
{
    uint16_t data_len;
    const uint8_t *data;
    uint16_t rcvd_crc, calc_crc;
    uint32_t base_addr, write_addr;
    W25_Status_t status;
    bool should_ack;

    if (flags & FLAG_RST) {
        g_rsn_tag = 3u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
        ResetTransferState();
        return;
    }

    /*------------------------------------------------------------------------
     * 无会话的数据块 → **回 NACK**, 不许静默丢 (V4.11.17 修)
     *
     * 触发场景: 文件头 (0x01/0x10) 那一帧丢了或被拒了, 而随后的数据块照样到达。
     *   APP 的 FileTransferManager 只在 startTransferInternal() 里发一次文件头,
     *   重传路径 (ACK 超时 / 可重试 NACK) 只重发**数据块**、永不补发文件头 ⇒
     *   这一轮传输已不可救。若继续静默丢弃, APP 每 300ms 重传一批、固件每批都丢,
     *   一直空转到 BleDeviceGateway.TRANSFER_TIMEOUT_MS = 4 分钟才判失败
     *   (util/BleDeviceGateway.kt:106-130 的 playCu), 两端都不报错。
     *
     * ⚠ 选 NACK_ERR_INTEGRITY(0x06) 而不是别码, 依据 APP 的 handleNack():
     *   · 0x06 是**致命码**里唯一文案为通用重试的 ("请重试发送" / "请重试升级"),
     *     用户照着重试会走完整流程 (含重发文件头) —— 唯一真正能恢复的动作;
     *   · 0x01/0x02 是"可重试"码: APP 退回 lastAckedOffset 重发**数据块**,
     *     文件头依然不发, 累计 3 次后以"数据校验反复出错"收场, 更慢且文案是假的;
     *   · 未定义的新码只会走 handleNack 的 else 分支记一条日志然后继续空转, 等于没修;
     *   · 0x03/0x04/0x05/0x07 的文案分别指向容量/电量/版本/过温, 全是假故障。
     * ⚠ 这里**不计数**: CMD=0x2A 错误报告的 9 个字段各有确定含义, 没有"无会话数据块"
     *   这一项, 硬塞进 seq_gaps 会污染"序号跳变"的语义; 回帧本身就是信号。
     *------------------------------------------------------------------------*/
    if (!file_rx.receiving) {
        SendNACK(NACK_ERR_INTEGRITY, seq);
        return;
    }

    /*------------------------------------------------------------------------
     * R3-D R2: 0x10 头已回 ACK, 但暂存区**还没擦好** —— "还没擦好"语义
     *
     * 为什么回 NACK(0x02) 而不是审计建议的 ACK(highest=0, offset=0):
     *   · APP 的 handleNack() 对 0x01/0x02 这一支会显式执行
     *     `currentOffset = lastAckedOffset` + `currentSeq = windowBase`
     *     (FileTransferManager.kt:311-313) —— **偏移和序号一起回退到 0**;
     *   · 而 handleAck() 只改 lastAckedOffset/windowBase/currentSeq, **不重置
     *     currentOffset** (:224-228)。若在 APP 已把 currentOffset 推到 2380 时
     *     收到 ACK(0,0), 它会保留 2380 却把 SEQ 归零, 从 2380 处继续发"seq=0..9"
     *     的块; 擦除恰好在此时结束的话, 固件会把这几块写到偏移 0 —— 数据错位,
     *     CRC32 必然失败, 重试还可能再踩一次。⇒ ACK(0,0) 在这里不安全。
     *   · 0x02 = NACK_ERR_FLASH_WRITE 是 APP 明确认的**可重试**码 (写类错误,
     *     文案"设备写入异常"但只有连续 3 次才 failTransfer); 回一帧它就把
     *     偏移/序号都归零, 随后 300ms ACK 超时也会继续从 0 重传。
     * 为什么只回一帧: 擦除窗口 typ 0.6s / 最坏 2s 一块 × 4 块, 若每块都回 NACK,
     *   APP 的 consecutiveRetryNacks 几次就撞上 MAX=3 → 把一次正常的"后台擦除"
     *   误报成"设备擦除失败"(正是 R4 描述的体验)。只回一次 ⇒ 计数最多 1。
     * 回完之后的块保持**静默**: APP 的 300ms ACK 超时 (lastAckedOffset 仍是 0)
     *   会以 10 块窗口为单位继续从偏移 0 重发, 对齐不会错; 擦完以后的第一批块
     *   就能正常写入并按 10 块窗口回真正的 ACK。
     * ⚠ FLAG_RST 在上面已经处理 (取消/复位), 这里只处理数据块。
     *----------------------------------------------------------------------*/
    if (file_rx.is_ota && !file_rx.ota_header_received) {
        if (!erase_not_ready_nacked) {
            erase_not_ready_nacked = 1;
            SendNACK(NACK_ERR_FLASH_WRITE, seq);
        }
        return;
    }

    /* 畸形帧 (短到装不下 2B CRC): APP 的 ProtocolHelper.makeDataBlock 恒为
     * "数据 + CRC16(大端)", len 最小 3, 发不出这种帧; 此处既无数据可写也无锚点可给,
     * 保持静默。 */
    if (len < 3) return;

    /*------------------------------------------------------------------------
     * 序号判定 —— **必须按 16 位模运算**, 不能直接比大小。
     *
     * SEQ 是 u16, 每块 238B ⇒ 65536 块后回绕 (65536×238B ≈ 14.88MB)。
     * 32MB 档的用户区有 31MB (V4.5.0 起; 旧口径 29MB), 传大文件时**必然**回绕; 若写成
     * `if (seq > expected) 跳号; if (seq < expected) 丢弃重复包;`,
     * 回绕之后 seq 恒小于 expected, 于是之后每一个数据块都被当成重复包丢掉,
     * 传输会永久停在 15MB 附近。
     *
     * 模运算语义 (半窗口 0x8000):
     *   (uint16_t)(seq - expected) <  0x8000 → 这是"未来的包"(即发生跳号);
     *   (uint16_t)(seq - expected) >= 0x8000 → 这是"过期包"(即重复包)。
     * 两者都不写入 Flash。
     *------------------------------------------------------------------------*/
    if (seq != file_rx.expected_seq) {
        if ((uint16_t)(seq - file_rx.expected_seq) < 0x8000u) {
            g_errors.seq_gaps++;            /* 跳号: 该块丢在链路上, 不写 Flash */
        }
        /* 跳号包与重复包**都回 ACK**, 且回同一对权威值: 最后一个已写入的序号
         * (highest_seq) 与它对应的字节偏移 (current_offset) —— 语义就是
         * "我期望的下一个序号 = highest_seq + 1, 期望的下一个偏移 = current_offset"。
         *
         * ⚠ 为什么回 ACK 而不是 NACK (V4.11.17 定稿):
         *   · APP 的 handleNack() 写的是 `val (errorCode, _) = parseNack(payload)` ——
         *     **NACK 里的 ref_seq 被整个丢掉**, 因此 NACK 根本表达不了"我期望哪个
         *     序号/偏移"; 唯一带偏移锚点的设备回帧就是 ACK 的 offset 字段。
         *   · APP 的 handleAck() 把 offset 当权威值: lastAckedOffset = max(旧, offset),
         *     windowBase = offset / chunkSize, currentSeq = windowBase, 重开 300ms
         *     ACK 超时并清零连续重试计数 —— 正是跳号后需要的"退回锚点、重传后面的块"。
         *   · 若回可重试 NACK(0x01/0x02): APP 只退到**上一次 ACK 的偏移** (每 10 块才
         *     ACK 一次 ⇒ 最多白退 10 块), 且每次累加 consecutiveRetryNacks, 连丢 3 个块
         *     就把整次传输判死 (MAX_CONSECUTIVE_RETRY_NACKS) —— 一次正常的 BLE 丢包
         *     不该升级成致命错误。
         *   · 跳号块压根没做 CRC16 校验 (整块丢弃在前), 回 NACK_ERR_CRC 是假话。
         * ⚠ 重复包那一支的语义不变, 仍然是"丢一个 ACK 就永久卡死"的唯一出口:
         *   丢弃重复包却不回 ACK, APP 会一直重传同一批块, 双方都不再前进。 */
        SendACK(file_rx.highest_seq, file_rx.current_offset);
        return;
    }

    data_len = (uint16_t)(len - 2);
    data     = payload;
    rcvd_crc = ((uint16_t)payload[data_len] << 8) | payload[data_len + 1];
    calc_crc = CRC16(data, data_len);

    if (calc_crc != rcvd_crc) {
        g_errors.crc16_errors++;
        SendNACK(NACK_ERR_CRC, seq);
        return;
    }

    /*------------------------------------------------------------------------
     * R3-F (R3-B-02 / R3-C L-01): 写前边界 —— 严格以会话声明的大小为上限。
     *
     * 旧实现只把 `FLASH_OTA_START + current_offset` 交给 W25_Write, 总 Flash
     * 边界之内就能写 ⇒ 异常/伪造发送方多发几块即可越过 0x10 头声明的 fw_size,
     * 写进 0x040000 起的**备份区** (或 0x100000 起的用户区)。虽然 Finalize
     * 只校验前 fw_size 字节、越界内容不会被装进内部, 但备份/用户数据已被破坏。
     *
     * 判据:
     *   ① current_offset 不得超过 total_size (OTA 时 total_size = fw_size);
     *   ② data_len 不得超过 total_size - current_offset;
     *   ③ OTA 时还必须 <= FLASH_OTA_STAGE_MAX (头阶段已判, 这里再兜一层,
     *      防止头校验通过后字段被别的路径改写)。
     * 违反 = 显式拒绝: NACK_ERR_SIZE + 计数 + 整块复位 (APP 收到 0x03 直接
     * failTransfer, 不会继续发)。
     *----------------------------------------------------------------------*/
    if (file_rx.current_offset > file_rx.total_size ||
        (uint32_t)data_len > (file_rx.total_size - file_rx.current_offset) ||
        (file_rx.is_ota &&
         ((uint32_t)file_rx.current_offset + (uint32_t)data_len > FLASH_OTA_STAGE_MAX))) {
        g_errors.file_size_rejects++;
        SendNACK(NACK_ERR_SIZE, seq);
        g_rsn_tag = 4u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
        ResetTransferState();
        return;
    }

    base_addr  = file_rx.is_ota ? FLASH_OTA_START : FLASH_USER_START;
#if IMMERSIVE_MODE
    if (imm_active) { base_addr = imm_write_base; }
#endif
    write_addr = base_addr + file_rx.current_offset;

    /* [V4.8.27] queue it: the main loop programs + verifies it so the
     * GATT callback returns immediately (W25_WriteStream = page program
     * + verify, no sector erase -- the range was erased by 0x20). */
    if (FlashFifoPush(write_addr, seq, data, data_len) == 0u) {
        /* [V4.8.28] FIFO full: do NOT block the BLE task with a synchronous
         * write.  Refuse the block (offset unchanged) and ACK the current
         * offset so the APP's stall-escape resends from windowBase. */
        g_ff_sync++;
        SendACK(file_rx.highest_seq, file_rx.current_offset);
        return;
    }
    status = W25_OK;
    if (status != W25_OK) {
        /* 回读校验失败与写入/擦除失败分开计数, 便于定位 (NACK 码不变) */
        if (status == W25_ERR_VERIFY_FAIL) {
            g_errors.flash_verify_errors++;
        } else {
            g_errors.flash_write_errors++;
        }
        SendNACK(NACK_ERR_FLASH_WRITE, seq);
        return;
    }

    if (file_rx.is_ota) {
        file_rx.fw_crc32_running = CRC32_Update(file_rx.fw_crc32_running, data, data_len);
    } else {
        MD5_Update(&file_rx.md5_ctx, data, data_len);
    }

    file_rx.current_offset += data_len;
    file_rx.last_ack_cnt++;
    file_rx.last_rx_tick    = SYS_GetSysTickCnt();   /* 会话仍然活着 (见 file_rx 说明) */
    file_rx.expected_seq = (uint16_t)(seq + 1);
    /* 走到这里必然是 seq == expected_seq(旧值), 天然单调递增, 直接赋值;
     * 不能用 `if (seq > highest_seq)` —— 16 位回绕后那会让 highest_seq
     * 永远停在 0xFFFF, ACK 里回带的序号从此全错 (APP 以 offset 为准, 但序号
     * 不对会干扰它对窗口的估算)。 */
    file_rx.highest_seq = seq;

    /*------------------------------------------------------------------------
     * 收尾 (FLAG_FIN): **先校验、后发 ACK** (V4.11.17 修)
     *
     * 旧实现把 `(flags & FLAG_FIN)` 混进 should_ack, 于是收尾 ACK 先发出去,
     * MD5/CRC32 校验失败才补一个 NACK。而 APP 的 handleAck() 只看偏移:
     * `if (offset >= totalSize) finishTransfer()` ⇒ 状态机进 COMPLETED("传输完成!")。
     * 对 BleDeviceGateway.playCu() 更直接: 它每 50ms 轮询 transferState, 一旦看到
     * COMPLETED 就返回 CuPlayResult.Ok —— **被固件拒收的文件被上报成成功**,
     * 随后才到的 NACK 已经没人看。OTA 同理。
     *
     * 现在把收尾 ACK 挪到校验之后: 校验不过只发 NACK、绝不发 ACK。改完的不变量是
     * "APP 进 COMPLETED ⟺ 固件已校验通过并接受整包", 全链路 (UI 文案、进度 100%、
     * 远程指令回执) 都能依赖它。
     * ⚠ 校验不通过的分支还要**整块复位** (同拒绝分支的理由): offset/seq/CRC
     *   累加器必须回到初始态, 否则用户在同一连接里点"重试升级"时, 新 0x10 虽会
     *   重新排队擦暂存区 (R3-D R2: 每个 0x10 都重擦), 新会话仍会带着旧字段起跑。
     *   ota_header_received 一并清 0: 它的语义已改为"**本次会话**的暂存区已擦好"
     *   (不再是旧实现里"跳过擦除"的开关), 新会话必须重新等擦除完成。
     * ⚠ B8-OTA 起 OTA_Finalize() 只写 PENDING 元数据、**不再复位**:
     *   "写元数据成功"是一个可能失败的动作 (Data-Flash 擦写), 必须在发收尾
     *   ACK 之前完成 —— 失败就回 NACK, 旧应用与旧元数据保持可启动; 成功才
     *   发 ACK, 再 Delay_Ms(100) 复位, 让 BLE 栈把通知推出去。
     *   旧写法先 ACK 后写元数据, 一旦写失败 APP 仍会显示"传输完成", 是同一类
     *   "假成功"缺陷。
     *------------------------------------------------------------------------*/
    if (flags & FLAG_FIN) {
        g_tx_finishing = 1u;            /* [V4.8.40] keep UI page up */
        g_fin_flags = (uint32_t)flags;
        g_fin_seq   = (uint32_t)seq;
        g_fin_len   = (uint32_t)len;
        g_fin_cmd   = 0x02u;
        g_fin_off   = file_rx.current_offset;
        g_fin_exp   = file_rx.expected_seq;
        g_fin_cnt++;
        file_rx.receiving = false;      /* 先退出接收态: 任何一条 return 都不再收块 */
        /* [V4.8.27] drain the async write queue before MD5/CRC32 check */
        if (PROTOCOL_FlashProcess() == 0u) {
            return;
        }
        if (FlashFifoPending() != 0u) {
            SendNACK(NACK_ERR_FLASH_WRITE, seq);
            g_rsn_tag = 5u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
            ResetTransferState();
            return;
        }

        if (file_rx.is_ota) {
            uint32_t final_crc32 = CRC32_Final(file_rx.fw_crc32_running);
            uint8_t  pct;

            /* R3-F (R3-B-02): FIN 必须恰好收满 0x10 头声明的 fw_size。
             * 少收一块时整包 CRC 通常也会失败, 但这里给出**明确原因**
             * (0x03 尺寸), 不把它混进"完整性校验失败"(0x06)。 */
            if (file_rx.current_offset != file_rx.fw_size) {
                g_errors.file_size_rejects++;
                SendNACK(NACK_ERR_SIZE, 0);
                g_rsn_tag = 6u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                ResetTransferState();
                return;
            }

            /* 固件包完整性校验: APP 在 OTA 头里带了整包 CRC32, 不匹配则整包作废 */
            if (final_crc32 != file_rx.fw_crc32_expected) {
                g_errors.ota_crc32_fails++;
                /* [V4.8.39] forensics: which bytes and where */
                {
                    uint8_t  buf[256];
                    uint32_t off, n, k, crc;

                    g_ota_calc_crc   = final_crc32;
                    g_ota_expect_crc = file_rx.fw_crc32_expected;
                    g_ota_cnt++;
                    crc = CRC32_Init();
                    for (off = 0u; off < file_rx.fw_size; off += n) {
                        n = file_rx.fw_size - off;
                        if (n > sizeof(buf)) { n = sizeof(buf); }
                        W25_Read(FLASH_OTA_START + off, buf, n);
                        crc = CRC32_Update(crc, buf, n);
                        WDT_FEED();
                    }
                    g_ota_flash_crc = CRC32_Final(crc);
                    for (k = 0u; k < 8u; k++) {
                        uint32_t s0 = (file_rx.fw_size * k) / 8u;
                        uint32_t s1 = (file_rx.fw_size * (k + 1u)) / 8u;
                        crc = CRC32_Init();
                        for (off = s0; off < s1; off += n) {
                            n = s1 - off;
                            if (n > sizeof(buf)) { n = sizeof(buf); }
                            W25_Read(FLASH_OTA_START + off, buf, n);
                            crc = CRC32_Update(crc, buf, n);
                            WDT_FEED();
                        }
                        g_ota_seg[k] = CRC32_Final(crc);
                    }
                    W25_Read(FLASH_OTA_START, buf, 16u);
                    for (k = 0u; k < 16u; k++) { g_ota_head[k] = buf[k]; }
                    W25_Read(FLASH_OTA_START + 0x100u, buf, 16u);
                    for (k = 0u; k < 16u; k++) { g_ota_desc[k] = buf[k]; }
                    W25_Read(FLASH_OTA_START + file_rx.fw_size - 16u, buf, 16u);
                    for (k = 0u; k < 16u; k++) { g_ota_tail[k] = buf[k]; }
                }
                g_errors.flash_verify_errors++;
                SendNACK(NACK_ERR_INTEGRITY, 0);        /* 校验不过: 不发 ACK */
                g_rsn_tag = 7u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                ResetTransferState();                   /* 重试必须重新擦 OTA 区 */
                return;
            }

            /* 电量门禁: >=50% 才写元数据并重启
             * ⚠ V4.1.0 换了百分比公式 (线性 3300→0% / 4200→100%), 本门禁
             *   **保持不变**, 只是它对应的电压从 3.84V 变成 50% ≈ 3750mV。
             *   门槛略微放宽约 90mV, 不会新增误拒; APP 侧文案无需跟着改。 */
            pct = BAT_GetPercentage();
            if (pct < 50) {
                SendNACK(NACK_ERR_BATTERY, 0);          /* 不收尾 ACK: 整包未被接受 */
                g_rsn_tag = 8u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                ResetTransferState();                   /* 同上: 别让重试跳过擦除 */
                return;
            }

            if (OTA_Finalize(file_rx.fw_size, final_crc32,
                             file_rx.fw_version) != 0) {
                /* 元数据没写下去: 本次升级作废, 绝不复位去"赌"它能装。
                 * 内部应用区一字节未动, 旧应用照常启动。 */
                g_errors.flash_write_errors++;
                SendNACK(NACK_ERR_FLASH_WRITE, 0);
                g_rsn_tag = 9u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                ResetTransferState();
                return;
            }

            /* 元数据已落盘 (PENDING), 现在才可以向 APP 确认"整包已接受"。
             * 随后复位交给 bootloader 安装; 搬写期间掉电由 PENDING + 备份兜底。 */
            SendACK(file_rx.highest_seq, file_rx.current_offset);
            file_rx.last_ack_cnt = 0;
            Delay_Ms(100);
            SYS_ResetExecute();
            while (1) { }
        } else {
            uint8_t md5_calc[16];

            /* 文件完整性校验: APP 在文件头里带了整文件 MD5 (见 FileHeader 的 16B) */
            MD5_Final(&md5_calc[0], &file_rx.md5_ctx);
            if (memcmp(md5_calc, file_rx.md5_expected, 16) != 0) {
                g_errors.flash_verify_errors++;
                SendNACK(NACK_ERR_INTEGRITY, 0);        /* 校验不过: 不发 ACK */
                /* [V4.8.34] forensics: live context vs flash content */
                {
                    uint8_t  k, chunk[256];
                    uint32_t off = 0u;
                    MD5_CTX  mctx;
                    uint8_t  fcalc[16];
                    for (k = 0u; k < 16u; k++) {
                        g_md5_live[k]  = md5_calc[k];
                        g_md5_flash[k] = 0u;
                    }
                    g_md5_off = file_rx.total_size;
                    { uint8_t kk; for (kk = 0u; kk < 16u; kk++) { g_md5_expect[kk] = file_rx.md5_expected[kk]; } }
                    MD5_Init(&mctx);
                    {
                    uint32_t vbase = FLASH_USER_START;
#if IMMERSIVE_MODE
                    if (imm_active) { vbase = imm_write_base; }
#endif
                    while (off < file_rx.total_size) {
                        uint32_t n = file_rx.total_size - off;
                        if (n > sizeof(chunk)) { n = sizeof(chunk); }
                        W25_Read(vbase + off, chunk, n);
                        MD5_Update(&mctx, chunk, n);
                        off += n;
                        WDT_FEED();
                    }
                    }
                    MD5_Final(fcalc, &mctx);
                    for (k = 0u; k < 16u; k++) {
                        g_md5_flash[k] = fcalc[k];
                        if (fcalc[k]   != file_rx.md5_expected[k]) { g_md5_diff++; }
                        if (md5_calc[k] != file_rx.md5_expected[k]) { g_md5_live_diff++; }
                    }
                }
                g_rsn_tag = 10u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                ResetTransferState();                   /* 会话已作废: 整块复位 */
                return;
            }

            SendACK(file_rx.highest_seq, file_rx.current_offset);
            file_rx.last_ack_cnt = 0;
            g_tx_finishing = 0u;            /* [V4.8.40] verification done */

            /*----------------------------------------------------------------
             * 传完即播: 新文件已经在 Flash 里, 立刻重载并播放 (V4.11.17 加)
             *
             * 旧实现到此为止: 本轮传输刚开始时已经停播 (StopPlaybackForTransfer),
             * 收尾又只发一帧 ACK ⇒ 新内容要等**下一次上电**才显示 —— ANIM_LoadFile
             * 全工程只有两个调用点: 上电 (main.c:989) 与过温恢复 (main.c:814)。
             * 而 APP 侧**没有任何**"重新加载/播放"指令 (BLEConstants.kt:35-91 的命令表;
             * 唯一能启动播放的 0x23 action=1 → ANIM_Resume 只在 PAUSED 生效), 传输
             * 流程也只走到 COMPLETED (FileTransferManager.kt:342-347 finishTransfer)
             * 并显示"传输完成!" (ImageQueueFragment.kt:414) —— 用户看到的现象就是
             * "发完了设备还是黑的 (或还是旧内容), 必须重新上电"。
             *
             * 顺序: ① 收尾 ACK —— 它是 APP 进 COMPLETED 的**唯一**依据 (见上方"先校验、
             *   后发 ACK"), 必须先发出去, 让传输这一侧立刻收尾;
             * ② 重载 + 播放; ③ 0x27 上报 PLAYING (APP 侧播放状态唯一权威来源)。
             *
             * ⚠ 加载失败 (magic/尺寸/记录数为 0/首条非自包含) 时 ANIM_LoadFile 内部
             *   已经 anim_load_fails++, 这里**不**播、也不谎报: 0x27 如实回 IDLE,
             *   5s 心跳的 0x2A 会把 anim_load_fails 带给 APP 的自检页。
             *   (MD5 不符的分支在上面已经 return: 那种情况下 Flash 里是被拒的半包,
             *   既不重载也不播放; 证据是 flash_verify_errors —— 它统计"校验失败",
             *   与 anim_load_fails 的"加载/解码失败"是两个域, 不去污染后者。)
             * ⚠ OTA 分支不在这里: FIN 的 OTA 支只写 PENDING 元数据、回 ACK、复位,
             *   安装由 bootloader 完成, 没有"播放"可言。
             * ⚠ **这里不碰背光** (产品口径, 与 main.c 上电自动播放那一段同一条):
             *   播放路径 (ANIM_LoadFile / ANIM_Play / ANIM_Process) 全文没有
             *   LCD_Backlight_* 调用 ⇒ 用户把背光关成 0 时, 传完文件设备照样播,
             *   只是屏幕不可见; **禁止**在这里补 LCD_Backlight_On() "让用户看见" ——
             *   它会无条件把 lcd_bl_on 置 1 并在 2s 后落盘, 等于抹掉用户设定
             *   (与 R1-047 的"临时操作覆写用户档位"是同一类错误)。
             *----------------------------------------------------------------*/
#if IMMERSIVE_MODE
            if (imm_active) {
                if (ANIM_LoadFile(imm_write_base) == 0) {
                    ANIM_Play();
                    imm_active_slot = imm_target_slot;
                    imm_target_slot ^= 1u;
                    imm_first_entry = 0u;      /* 首帧结束: 之后隐藏进度 */
                    imm_last_tick   = SYS_GetSysTickCnt();
                    SendImmersiveReply(0u);
                } else {
                    SendImmersiveReply(2u);    /* 加载失败: 保留旧帧 */
                }
            } else
#endif
            {
                if (ANIM_LoadFile(FLASH_USER_START) == 0) {
                    ANIM_Play();
                }
            }
            PROTOCOL_SendStatusReport();
        }
        return;
    }

    should_ack = (file_rx.last_ack_cnt >= ACK_WINDOW_SIZE);

    if (should_ack) {
        SendACK(file_rx.highest_seq, file_rx.current_offset);
        file_rx.last_ack_cnt = 0;
    }
}

/*---------------------------------------------------------------------------
 * 0x10 头触发/排队 OTA 暂存区后台擦除 (R3-D R2)
 *
 * 只改状态标志, 不做任何 Flash 操作 —— 真正的擦除由主循环的
 * PROTOCOL_EraseProcess() 一块一块推进, 因此本函数在 GATT 回调里是"零阻塞"的。
 * 幂等: 已在擦暂存区 (或已排队) 时重复调用不重复排队, 也不清"已回过忙 NACK"
 * 标志 (否则重发的 0x10 会让 APP 多收一帧 0x02, 平白累加可重试计数)。
 *---------------------------------------------------------------------------*/
static void OTA_RequestStageErase(void)
{
    if (erase_in_progress) {
        if (erase_target != ERASE_TARGET_OTA) {
            /* 用户区擦除正在跑 (0x2C 还没发, 不能打断): 等它收尾后由主循环接上 */
            ota_erase_pending = 1;
        }
        return;
    }

    ota_erase_pending      = 0;
    erase_not_ready_nacked = 0;
    erase_target           = ERASE_TARGET_OTA;
    erase_addr             = FLASH_OTA_START;
    erase_end              = FLASH_OTA_BACKUP - 1u;   /* 只擦暂存区 256KB, 保留备份区 */
    erase_retry            = 0;
    erase_failed           = 0;
    erase_in_progress      = true;
}

static void HandleOTAHeader(const uint8_t *payload, uint16_t len, uint16_t seq)
{
    /* R3-F (R3-C L-07): 旧写法 `if (len < 10) return;` 静默丢弃 —— APP 只能
     * 等到 300ms/整体超时, 拿不到任何原因码。与 0x01 文件头短帧的处理保持一致
     * (V4.11.17 起回 NACK_ERR_SIZE), 这里同样显式拒绝。
     * 不 ResetTransferState: 一个畸形短帧不应该把"上一条仍在进行的合法会话"
     * 也作废 (合法 0x10 本来就会重建会话); 拒绝只针对这一帧。 */
    if (len < 10) {
        SendNACK(NACK_ERR_SIZE, seq);
        return;
    }

    file_rx.fw_size = ((uint32_t)payload[0] << 24) | ((uint32_t)payload[1] << 16)
                    | ((uint32_t)payload[2] << 8)  | payload[3];
    file_rx.fw_version = ((uint16_t)payload[4] << 8) | payload[5];
    file_rx.fw_crc32_expected = ((uint32_t)payload[6] << 24) | ((uint32_t)payload[7] << 16)
                              | ((uint32_t)payload[8] << 8)  | payload[9];

    /*------------------------------------------------------------------------
     * 三条拒绝分支统一走 ResetTransferState() (V4.11.17 修)
     *
     * 旧写法只 `file_rx.receiving = false;` —— receiving 清了, **is_ota 还留在 true
     * 上**, 于是设备进入一种"半个 OTA 会话"的状态: 分派里的 `receiving && is_ota`
     * 门禁、以及 HandleDataBlock 里的接收态判断从此对不上号, 后续任何数据块都进不了
     * 本该走的路径, 而旧代码又是静默丢弃 ⇒ APP 每 300ms 重传、固件每批都丢, 一路
     * 空转到 4 分钟整体超时, 两端无报错 (正是本批第一条要修的"静默失败")。
     * is_ota / total_size / offset / seq / fw_* 全是同一个会话的字段, 没有哪个可以
     * 单独保留: 拒绝即整块作废, 想继续就得让 APP 重新发文件头。
     * ⚠ ota_header_received 一并清 0 是**必须**的 (理由见 ResetTransferState 上方):
     *   拒绝后再来一个合法头, 必须重新擦 OTA 暂存区, 否则新固件按位 AND 写进旧数据。
     *------------------------------------------------------------------------*/
    /* B8-OTA: 镜像上限由"整个 1MB OTA 区"收紧为**暂存区 256KB**
     * (0x000000~0x03FFFF; 0x040000 起是上一版备份区)。当前镜像 ~190KB,
     * 余量 ~66KB; 若将来超过 256KB, 必须先按 config.h 的说明把
     * FLASH_OTA_BACKUP 后移到 0x080000, 不能只改这一处。
     * 4 字节对齐是内部 FLASH_ROM_WRITE 的硬要求, 发布 hex 由
     * tools/mk_image.py 统一补齐; 不对齐的包在这里就拒掉。 */
    if (file_rx.fw_size == 0u ||
        (file_rx.fw_size & 3u) != 0u ||
        file_rx.fw_size > FLASH_OTA_STAGE_MAX) {
        g_errors.file_size_rejects++;
        SendNACK(NACK_ERR_SIZE, 0);
        g_rsn_tag = 11u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
        ResetTransferState();
        return;
    }

    /* 降级保护 —— 比较口径**只到 minor 级**: FW_VERSION_ENCODED = (MAJOR<<8)|MINOR。
     * 依据是 APP 现行 0x10 头: ControlFragment.kt 取服务器 ver("4.11.17") 的**前两段**
     * ⇒ (4<<8)|11 = 0x040B, 与 config.h 的 FW_VERSION_ENCODED 同式同值。
     *   · 同版重刷 (0x040B < 0x040B 为假) ⇒ 放行;
     *   · minor 级降级 (如 4.7.x = 0x0407) ⇒ 拒收 (NACK 0x05);
     *   · **补丁级降级 (4.11.17 → 4.11.5) 拦不住** —— 线上字段里根本没有 PATCH
     *     (APP 缺陷 §4-A2)。修法是 APP 与固件**同批**把该字段扩成 u32, 固件侧
     *     单方面加宽线上字段没用 (APP 不认, 见 §0.2 第 3 条口径)。 */
    if (file_rx.fw_version < FW_VERSION_ENCODED) {
        SendNACK(NACK_ERR_VERSION, 0);
        g_rsn_tag = 12u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
        ResetTransferState();
        return;
    }

    /*------------------------------------------------------------------------
     * R3-D R2: 参数校验通过 ⇒ **立即回 ACK**, 暂存区擦除排到后台
     *
     * 旧实现从这里开始同步擦 256KB: typ 0.6s / 单块手册最坏 2s×4 = 8s /
     * 带重试 24s, 期间 TMOS 完全停跑; 而 APP 发完 0x10 后只 delay(300) 就开始
     * 灌 0x11 (FileTransferManager.kt:398-406), 300ms ACK 超时, 于是 OTA 开头
     * 必然空转。现在本函数只做字段初始化 + 排队 + 回帧, 立即返回。
     *
     * 为什么这里回 ACK(highest=0, offset=0):
     *   · APP 并不"等" 0x10 的 ACK, 但 handleAck 对 offset=0 的处理是幂等的
     *     (`lastAckedOffset = maxOf(旧,0)` / `windowBase=currentSeq=0` /
     *     重启 300ms ACK 超时, FileTransferManager.kt:209-242), 正好把
     *     "还没写任何东西, 从 0 重发"这一语义交给 APP;
     *   · 它在 APP 开始发数据**之前**到达 (头之后还有 delay(300)), 因此不会
     *     触发"ACK 不重置 currentOffset"的错位问题 (见 HandleDataBlock 里
     *     为什么擦除期间改用 NACK 而不是 ACK 的完整说明);
     *   · 收尾 ACK 的语义一个字没改: FIN 只在 CRC32 通过后才 SendACK
     *     (见 HandleDataBlock 的 FIN 分支), 绝不提前让 APP 进 COMPLETED。
     *
     * ⚠ 每个 0x10 都重新擦暂存区 (不再用 ota_header_received 跳过):
     *   旧逻辑在"同一次连接里用户重试 OTA"时会复用上次写入的前半段 ——
     *   W25_Write() 只在 4KB 扇区首自动擦, 238B 步进的新数据会按位与进旧数据,
     *   重试永远过不了 CRC32。OTA 低频, 多花 typ 0.6s (后台、不阻塞) 换
     *   "每次从干净暂存区开始"的不变量是值得的。
     *----------------------------------------------------------------------*/
    file_rx.fw_crc32_running    = CRC32_Init();
    file_rx.total_size          = file_rx.fw_size;
    file_rx.current_offset      = 0;
    file_rx.last_ack_cnt        = 0;
    file_rx.highest_seq         = 0;
    file_rx.expected_seq        = 0;
    file_rx.receiving           = true;
    file_rx.is_ota              = true;
    file_rx.last_rx_tick        = SYS_GetSysTickCnt();   /* 会话从此算"活着" */
    file_rx.ota_header_received = false;   /* 擦除完成时由主循环置回 true */

    /* [V4.8.41] OTA: stop the animation, same behaviour as the .cu transfer
     * (ANIM_Stop + clear screen + 0x27 IDLE report).  Only after the header
     * passed the size/version gates, so a rejected header leaves playback
     * untouched. */
    StopPlaybackForTransfer();

    OTA_RequestStageErase();
    SendACK(0, 0);
}

/*---------------------------------------------------------------------------
 * CMD=0x20 擦除用户区 —— 带**并发互锁** (V4.11.17 加)
 *
 * 场景 (R1-018): 远控 playCu() 无条件 startEraseSequence()
 *   (BleDeviceGateway.kt:106-116), 而远控与本地发送之间没有共享互锁 ——
 *   CmdExecutor.kt:158-161 的 transferBusy() 只判**本机**那一条传输, 从另一台
 *   手机派下来的指令它看不见。于是设备侧的任何一次"正在写"都会被整区擦掉:
 *   本地那一轮必然失败, 而且会在用户区留下半包数据 (W25_Write 只在 4KB 扇区首
 *   自动擦除, 半擦除区无法自愈, 只能整区重擦)。
 *
 * 判据 = TransferInFlight() (擦除状态机还在跑, 或者"确实还在收数据")
 *   ⇒ 立即回 NACK_ERR_FLASH_WRITE(0x02) 且**不**回 ACK、不启动擦除。
 *
 * ⚠ 判据本体在**文件前部** (TransferInFlight, 紧接 file_rx 定义之后):
 *   长按关机互锁 (PROTOCOL_IsBusy) 用的是同一份, 不许在这里再写一遍
 *   (两处判据不一致正是 R1-042 的根因)。这里只保留本命令特有的说明。
 *
 *   为什么是 0x02: APP 现行 handleNack 里它是"可重试的写类错误"
 *   (FileTransferManager.kt:294-307, 累计 3 次才 failTransfer), 而且
 *   playCu() 只盯 transferState (BleDeviceGateway.kt:110-120) —— 一旦进 ERROR
 *   就立刻返回 CuPlayResult.EraseFailed, CmdExecutor 报
 *   EXEC_ERASE_FAILED(4004) "设备擦除失败" (CmdExecutor.kt:239-240)。换别的码
 *   只会给出与实际原因不符的文案, 或者让 APP 白等到擦除超时
 *   (FileTransferManager.kt:60-73 的 120s+ 兜底)。
 * ⚠ 已知代价 (记在报告里): 若那一帧 ACK 在链路上丢了, APP 5s 后
 *   (ERASE_ACK_RETRY_MS) 重发 0x20 会撞上仍在进行的擦除, 拿到 0x02 ——
 *   该轮最迟在 3 次 (每次间隔 5s) 后报 4004, 用户重试一次即可成功。
 *   相比"放行并擦掉正在写的用户区", 这个代价可接受 (APP 若能在 WAITING_ERASE_ACK
 *   状态对 0x02 立即判失败并提示"设备忙", 可再改善, 属 APP 侧, 见报告)。
 *---------------------------------------------------------------------------*/
/* [V4.8.26] Optional payload of CMD 0x20: 4-byte big-endian file size.
 * With it only the 64 KB blocks the file occupies are erased (flash
 * wear + shorter erase wait); without it the whole user area is
 * erased (old APP behaviour, backward compatible). */
static uint32_t erase_span_from_payload(uint16_t len, const uint8_t *payload)
{
    uint32_t span = g_flash_user_size;

    if (len >= 4u && payload != 0) {
        uint32_t sz = ((uint32_t)payload[0] << 24) |
                      ((uint32_t)payload[1] << 16) |
                      ((uint32_t)payload[2] << 8)  |
                       (uint32_t)payload[3];
        if (sz > 0u && sz <= g_flash_user_size) {
            span = sz;
        }
    }
    return span;
}

static void HandleEraseUserData(uint16_t len, const uint8_t *payload)
{
#if IMMERSIVE_MODE
    /* 安全: 普通 0x20 一律先回收沉浸会话, 之后按普通用户区流程走
     * (绝不在此路径擦乒乓槽 —— 防 APP 崩溃/遗弃会话后把普通文件写错区) */
    if (imm_active) { ImmersiveExit(0u); }
#endif
    if (TransferInFlight()) {
        SendNACK(NACK_ERR_FLASH_WRITE, 0);
        return;
    }

    g_rsn_tag = 13u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
    ResetTransferState();           /* 顺手清掉可能残存的僵尸会话 (见上) */

    SendACK(0, 0);                  /* 先确认, 再慢慢擦 (每轮主循环一块) */
    erase_target      = ERASE_TARGET_USER;
    erase_addr        = FLASH_USER_START;
    erase_end         = FLASH_USER_START + erase_span_from_payload(len, payload) - 1u;
    erase_retry       = 0;
    erase_failed      = 0;          /* R3-F: 新窗口重新计失败 */
    erase_in_progress = true;

    /*------------------------------------------------------------------------
     * 擦除一开始就停播 (V4.11.17 加; 依据与选帧理由见 StopPlaybackForTransfer)
     *
     * 这里才是"传输期停播"的**唯一必需点**: 0x20 是整轮传输里第一处真正动用户区
     * 的操作, 而 0x02 数据块的写入 (HandleDataBlock) 完全在它之后 —— APP 的四条
     * `.cu` 通路没有一条会跳过 0x20 (ImageQueueViewModel.kt:1328 sendCuFile 与
     * eraseObserver→startNormalTransfer at :1450-1455; BleDeviceGateway.kt:106-116
     * playCu 的 擦除→等 0x2C→传输)。
     * ⚠ 放在 ACK 之后: APP 的擦除 ACK 重发窗口是 5s (FileTransferManager.kt:183-192),
     *   而 ANIM_Stop() 要清一整屏 (≈31ms) —— 先回帧再清屏, 不让清屏挤进这个窗口。
     * ⚠ 与下方"擦除失败/僵尸会话"的既有代价无关: 那一帧 ACK 若丢了, APP 5s 后重发
     *   0x20 会撞上仍在进行的擦除并拿到 0x02 (见上), 与停播无关。
     *----------------------------------------------------------------------*/
    StopPlaybackForTransfer();
}

/*---------------------------------------------------------------------------
 * 后台擦除状态机 —— 每调用一次只擦一个单元 (R3-D R2/R4)
 *
 * 调用点: main.c 的 Main_Circulation, 每轮一次、在 TMOS_SystemProcess() 之后。
 *   · 一次一个单元: 整 64KB 块优先, 尾块不足 64KB 时退化为 4KB 扇区;
 *   · 擦完一块就 IWDG_FEED() 并返回, 下一轮先去跑 TMOS —— 因此一次 256KB
 *     擦除不再把 BLE 上层/看门狗/按键整段饿死;
 *   · 区分目标: 用户区擦完发 CMD_ERASE_DONE(0x2C) (APP 在等);
 *     OTA 暂存区擦完不发帧 (APP 不等它, 而是靠数据块 ACK 推进), 只把
 *     ota_header_received 置真, 放行随后的 0x11 写入。
 *   · 0x10 头把擦除排成"待办"时若用户区擦除正在跑, 这里会在它收尾后接上。
 *---------------------------------------------------------------------------*/
void PROTOCOL_EraseProcess(void)
{
    W25_Status_t st;
    uint32_t     end;

    /* 空闲时把 0x10 排下的暂存区擦除接上 (见 OTA_RequestStageErase) */
    if (!erase_in_progress) {
        if (!ota_erase_pending) return;

        ota_erase_pending = 0;
        erase_target      = ERASE_TARGET_OTA;
        erase_addr        = FLASH_OTA_START;
        erase_end         = FLASH_OTA_BACKUP - 1u;
        erase_retry       = 0;
        erase_failed      = 0;
        erase_in_progress = true;
    }

    if (erase_addr <= erase_end) {
        end = erase_addr + W25_BLOCK64K_SIZE - 1u;
        if (end > erase_end) end = erase_end;

        /* 64KB 对齐且剩余空间够一整块 → 块擦除; 否则退化为 4KB 扇区擦除
         * (用户区/暂存区尾段不足 64KB 时走这条) */
        if (((erase_addr & 0xFFFFu) == 0u) &&
            (end == erase_addr + W25_BLOCK64K_SIZE - 1u)) {
            st = W25_BlockErase64K(erase_addr);
            if (st == W25_OK) {
                erase_addr += W25_BLOCK64K_SIZE;
                erase_retry = 0;
            }
        } else {
            st = W25_SectorErase(erase_addr);
            if (st == W25_OK) {
                erase_addr += FLASH_SECTOR_SIZE;
                erase_retry = 0;
            }
        }

        if (st != W25_OK) {
            /* 单块失败: 原地址重试 W25_ERASE_RETRY 次; 仍失败则跳过该块继续推进,
             * 状态机**不许卡死**, 但必须记录失败并在收尾时给出**显式失败路径**
             * (R3-F / R3-C L-02/L-06): 不能让 APP 以为"擦干净了"。
             * 计数在这里做一次/块, 0x2A 的 flash_write_errors 可对账。 */
            if (++erase_retry >= W25_ERASE_RETRY) {
                erase_retry  = 0;
                erase_addr   = end + 1u;
                erase_failed = 1u;
                g_errors.flash_write_errors++;
            }
        }
        IWDG_FEED();
        return;
    }

    erase_in_progress = false;

    if (erase_target == ERASE_TARGET_OTA) {
        if (erase_failed) {
            /* 暂存区没能擦净: **不能**置 ota_header_received, 否则后续 0x11
             * 会按位与写进旧镜像。显式回 NACK(0x02, APP 认作可重试写错误)
             * 并把会话整块复位; APP 重试时重新发 0x10 → 重新排队擦除。 */
            file_rx.ota_header_received = false;
            SendNACK(NACK_ERR_FLASH_WRITE, 0);
            g_rsn_tag = 14u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
            ResetTransferState();
        } else {
            /* 暂存区已整片擦净: 放行 0x11 写入 (擦除期间回过的忙 NACK 已把 APP
             * 拉回偏移 0, 下一批块会从 0 正常写入并按窗口回 ACK)。 */
            file_rx.ota_header_received = true;
        }
    } else if (erase_target == ERASE_TARGET_IMM) {
#if IMMERSIVE_MODE
        /* 沉浸乒乓槽擦完: 与 0x20 用户区同语义 —— 成功发 0x2C, 失败 NACK */
        if (erase_failed) {
            SendNACK(NACK_ERR_FLASH_WRITE, 0);
        } else {
            SendFrame(CMD_ERASE_DONE, 0, 0, NULL, 0);
        }
#endif
    } else {
        /* 0x20: APP 在 WAITING_ERASE_DONE 等 0x2C。擦除失败时**不发** 0x2C,
         * 回 NACK(0x02) —— APP 的 WAITING_ERASE_ACK 重试/超时路径会把它判成
         * "设备擦除失败" (见 FileTransferManager.kt 的 handleNack/eraseRetry),
         * 不会在未擦净的用户区上继续写。旧实现失败也发 0x2C, 是假成功。 */
        if (erase_failed) {
            SendNACK(NACK_ERR_FLASH_WRITE, 0);
        } else {
            SendFrame(CMD_ERASE_DONE, 0, 0, NULL, 0);
        }
    }

    erase_target = ERASE_TARGET_NONE;
}


#if IMMERSIVE_MODE
/*---------------------------------------------------------------------------
 * [V4.37.0] 0x39 沉浸会话控制 / 0x3A 应答
 *   payload[0] = action: 1=进入, 0=退出, 2=查询
 *---------------------------------------------------------------------------*/
static void PutU32BE(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static void SendImmersiveReply(uint8_t status)
{
    uint8_t  p[18];
    uint32_t user = imm_user_size();

    p[0] = status;
    PutU32BE(&p[1], IMM_SLOT_BYTES);
    PutU32BE(&p[5], imm_slot_base(0u));
    PutU32BE(&p[9], imm_slot_base(1u));
    p[13] = imm_active_slot;
    PutU32BE(&p[14], user);
    SendFrame(CMD_IMMERSIVE_REPLY, 0, FLAG_ACK_REQ, p, 18);
}

static void HandleImmersive(const uint8_t *payload, uint16_t len, uint16_t seq)
{
    uint8_t action = (len >= 1u) ? payload[0] : 2u;

    (void)seq;
    if (action == 1u) {
        if (imm_active) { SendImmersiveReply(0u); return; }
        if (TransferInFlight() || file_rx.is_ota) { SendImmersiveReply(1u); return; }
        imm_active      = 1u;
        imm_target_slot = 0u;
        imm_active_slot = 0u;
        /* [V4.37.1] progress 由 APP 指定: payload[1] bit0=1 才允许首帧进度页。
         * 修复: 会话因 idle/断链/普通发送被回收后, 下一次 0x39 若仍无条件置 1,
         * 用户隔一段时间再发就会看到本不该出现的进度页。 */
        imm_first_entry = (len >= 2u && (payload[1] & 1u)) ? 1u : 0u;
        imm_last_tick   = SYS_GetSysTickCnt();
        ANIM_StopNoClear();
        SendImmersiveReply(0u);
    } else if (action == 0u) {
        ImmersiveExit(1u);
        PROTOCOL_SendStatusReport();
        SendImmersiveReply(0u);
    } else {
        SendImmersiveReply(0u);
    }
}

/*---------------------------------------------------------------------------
 * [V4.37.0] 0x3B 沉浸帧文件头: total_size(4) + MD5(16)
 * 与普通 0x01 分离, 防止旧 APP/误操作把普通文件写进乒乓槽。
 *---------------------------------------------------------------------------*/
static void HandleImmersiveHeader(const uint8_t *payload, uint16_t len, uint16_t seq)
{
    if (!imm_active) {
        SendNACK(NACK_ERR_SIZE, seq);
        return;
    }
    if (len < 20u) {
        SendNACK(NACK_ERR_SIZE, seq);
        return;
    }

    file_rx.total_size = ((uint32_t)payload[0] << 24) | ((uint32_t)payload[1] << 16) |
                         ((uint32_t)payload[2] << 8)  | (uint32_t)payload[3];
    if (file_rx.total_size == 0u || file_rx.total_size > IMM_SLOT_BYTES) {
        g_errors.file_size_rejects++;
        SendNACK(NACK_ERR_SIZE, 0);
        return;
    }
    memcpy(file_rx.md5_expected, &payload[4], 16u);

    imm_write_base = imm_slot_base(imm_target_slot);
    file_rx.current_offset = 0;
    file_rx.last_ack_cnt   = 0;
    file_rx.highest_seq    = 0;
    file_rx.expected_seq   = 0;
    file_rx.receiving      = true;
    file_rx.is_ota         = false;
    file_rx.last_rx_tick   = SYS_GetSysTickCnt();
    MD5_Init(&file_rx.md5_ctx);
    imm_last_tick = SYS_GetSysTickCnt();
    ANIM_StopNoClear();
    SendACK(0, 0);
}
/*---------------------------------------------------------------------------
 * [V4.37.0] 0x3C 沉浸擦除: 只擦"非活动槽", 与普通 0x20 彻底分离
 * 前提: 0x39 已进入会话; 否则 NACK(0x02)。全程不清屏/不进进度页 (首帧除外)。
 *---------------------------------------------------------------------------*/
static void HandleImmersiveErase(void)
{
    if (!imm_active) {
        SendNACK(NACK_ERR_FLASH_WRITE, 0);
        return;
    }
    if (file_rx.receiving && TransferInFlight()) {
        SendNACK(NACK_ERR_FLASH_WRITE, 0);
        return;
    }
    ResetTransferState();
    ANIM_StopNoClear();
    imm_last_tick = SYS_GetSysTickCnt();
    SendACK(0, 0);
    erase_target      = ERASE_TARGET_IMM;
    erase_addr        = imm_slot_base(imm_target_slot);
    erase_end         = erase_addr + IMM_SLOT_BYTES - 1u;
    erase_retry       = 0;
    erase_failed      = 0;
    erase_in_progress = true;
}

static void ImmersiveExit(uint8_t reload)
{
    imm_active      = 0u;
    imm_first_entry = 0u;
    imm_target_slot = 0u;
    imm_active_slot = 0u;
    imm_write_base  = 0u;
    if (reload) {
        if (ANIM_LoadFile(FLASH_USER_START) == 0) {
            ANIM_Play();
        }
    }
}

void ImmersiveDisconnectCleanup(void)
{
    imm_active      = 0u;
    imm_first_entry = 0u;
    imm_target_slot = 0u;
    imm_active_slot = 0u;
    imm_write_base  = 0u;
}

/* [V4.38.1] 广播看门狗软复位护栏: 传输/擦除/OTA/沉浸会话期间禁止软复位。 */
uint8_t PROTOCOL_IsBusyForReset(void)
{
    if (erase_in_progress) return 1u;
    if (file_rx.receiving) return 1u;
    if (file_rx.is_ota) return 1u;
#if IMMERSIVE_MODE
    if (imm_active) return 1u;
#endif
    return 0u;
}

void PROTOCOL_ImmersiveTick(void)
{
    /* 异常/遗弃保护: 会话 120s 无任何沉浸活动 => 自动退出并回收 1MB */
    if (imm_active && (SYS_GetSysTickCnt() - imm_last_tick) > SYS_TICKS(120000u)) {
        /* [V4.40.0] 超时只回收 1MB 容量, 不重载普通区内容。
         * 用户报障: 沉浸文字隔一段时间消失, 变成最后的正常模式素材。
         * 根因就是这里调 ImmersiveExit(1) -> ANIM_LoadFile(FLASH_USER_START) 并开始播放普通动画。
         * 现在只停播 (GRAM 保留当前帧), 容量照常释放。 */
        ImmersiveExit(0u);
        PROTOCOL_SendStatusReport();
    }
}

#endif /* IMMERSIVE_MODE */

/*===========================================================================
 * 其余命令
 *===========================================================================*/
static void HandleSetBrightness(const uint8_t *payload, uint16_t len)
{
    uint8_t level;

    if (len < 1) return;
    level = payload[0];
    if (level > 100) level = 100;

    /* 亮度档 = 0x21 的域; LCD_Backlight_PWM_Set() 内部会标脏, 由主循环的
     * LCD_ControlPersistProcess() 在静默 CTRL_PERSIST_SETTLE_MS 后落盘一次
     * (滑杆拖动会连发几十帧, 逐帧落盘会烧 Data-Flash 寿命, 见 config.h)。 */
    LCD_Backlight_PWM_Set(level);
}

static void HandleGetBattery(void)
{
    SendBatteryReply();
}

/*---------------------------------------------------------------------------
 * CMD=0x23 暂停/继续 (APP → 设备)
 *
 * **命令必回结果帧** (V4.11.17 改): 只要收到了合法的 0x23, 就回一帧 0x27
 *   (payload[0]=ANIM 状态, payload[1] 含 bit0 暂停位), 与状态是否变化无关。
 *   依据 APP 现行契约: BleDeviceGateway.kt:94-98 的 pauseResume() 写帧之后
 *   `awaitCondition { snapPaused != null && snapPaused == pause }` —— 它只看
 *   0x27 里解析出来的暂停位 (BleDeviceGateway.kt:48-51), 3s 内没等到就返回
 *   false, CmdExecutor.kt:188-192 随即上报 EXEC_TRANSFER_FAILED(4005)。
 *   旧写法"状态没变就不回帧"因此有两条假失败路径:
 *     · 设备 IDLE (无文件/刚上电) 收到"暂停": ANIM_Pause 当年对 IDLE 无副作用
 *       ⇒ 状态位一直是 0 ⇒ 远控稳定报 4005 (已在 animation.c 修: IDLE 也进 PAUSED);
 *     · 设备已在目标状态 (例如已暂停时再收到"暂停", 或在播时收到"继续"):
 *       快照恰好已被别的帧刷新过才算过 —— 那属于碰巧, 不构成契约。
 * 0x31 事件仍**只在状态真的变化**时补发 (与按键路径 main.c:554-563 同构):
 *   重复命令不该在 APP 上重复弹提示。
 *---------------------------------------------------------------------------*/
static void HandlePauseResume(const uint8_t *payload, uint16_t len)
{
    uint8_t before;

    if (len < 1) return;

    before = ANIM_GetStatus();
    if (payload[0] == 0) {
        ANIM_Pause();
    } else {
        ANIM_Resume();
    }

    SendStatusReply();                      /* 无条件回帧: 见上方说明 */

    if (ANIM_GetStatus() != before) {
        PROTOCOL_SendEvent((payload[0] == 0) ? EVT_PAUSED : EVT_RESUMED,
                           BAT_GetPercentage());
    }
}

static void HandleBacklight(const uint8_t *payload, uint16_t len)
{
    if (len < 1) return;

    /* 0x24 是**用户开关域**, 与 0x21 的亮度档分开: 关背光不把亮度档清 0
     * (否则再开就只能回默认档, 用户设的亮度白设了), 并且这一位会随控制项
     * 快照落盘 (R1-016) —— 过温保护走的是 LCD_Backlight_Off(), 不动这一位。 */
    LCD_Backlight_SetOn((uint8_t)((payload[0] == 0) ? 0u : 1u));
}

static void HandleSetRotation(const uint8_t *payload, uint16_t len)
{
    uint8_t dir;
    uint8_t cur;

    if (len < 1) return;
    dir = payload[0];
    if (dir > 3) dir = 0;
    cur = (uint8_t)LCD_GetDirection();

    /* 重复下发同一方向不应打断播放 (APP 恢复控制项时会重发) */
    if (dir == cur) return;

    LCD_SetDirection((LCD_Direction_t)dir);
    LCD_Clear(0x0000);          /* [V4.44.0] 清掉旧方向残留的 GRAM 内容 */

    /* [V4.43.0] 旋转后 ST7789 MADCTL 改变 GRAM 的映射方向:
     * 屏上旧像素按新方向被重新扫描, 而 P 帧只刷新置位块 ⇒ 未变化块行
     * 保留旋转前的旧内容, 与新方向内容重叠(残影/花屏)。
     * 语义: 方向真正变化时从文件头重新播放 —— 每条文件首记录必为
     * 自包含帧(I 帧/FULL), 会整屏重画, 覆盖旋转前的 GRAM 残留。
     * ANIM_Play() 把游标拉回首条并进入播放(无文件时为空操作);
     * ANIM_InvalidateScreen() 再清 last_drawn_addr, 保证下一次必整帧重画。 */
    ANIM_Play();
    ANIM_InvalidateScreen();
}

static void SendSignalBoostReply(void)
{
    uint8_t payload[1];

    payload[0] = SIGBOOST_Get();
    SendFrame(CMD_SIGNAL_BOOST_REPLY, 0, FLAG_ACK_REQ, payload, 1);
}

static void HandleSetSignalBoost(const uint8_t *payload, uint16_t len)
{
    uint8_t on;

    if (len < 1u) return;
    if (PROTOCOL_IsBusy()) {
        SendNACK(NACK_ERR_FLASH_WRITE, 0);
        return;
    }
    on = (payload[0] != 0u) ? 1u : 0u;
    if (SIGBOOST_Set(on) != 0u) {
        SendNACK(NACK_ERR_FLASH_WRITE, 0);
        return;
    }
    SendSignalBoostReply();
    Delay_Ms(150);
    SYS_ResetExecute();
}

static void HandleQuerySignalBoost(void)
{
    SendSignalBoostReply();
}

static void HandleQueryStatus(void)
{
    SendStatusReply();
}

static void HandleQueryFWVersion(void)
{
    SendFWVersionReply();
}

/*===========================================================================
 * 生命周期
 *===========================================================================*/
void PROTOCOL_Init(void)
{
    g_rsn_tag = 15u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
    ResetTransferState();
}

/*---------------------------------------------------------------------------
 * 是否正在"写 Flash"类的长操作中 (文件/固件传输、后台擦除)
 *
 * 用途: 长按关机前的互锁 —— 传输中途关机就会在用户区留下半包/半擦除的区域,
 * 而 W25_Write() 只在 4KB 扇区首自动擦除, 半擦除区域无法自愈 (只能整区重擦)。
 *
 * ⚠ 判据**必须**与写路径共用 TransferInFlight() (V4.11.17 修; R1-042):
 *   旧写法是本函数直接读 `file_rx.receiving` + `erase_in_progress` 两个裸标志,
 *   于是"僵尸会话下永远关不掉机" —— APP 失败但没发 RST 的那一轮留下
 *   receiving=true, 用户长按 3s 得到的只是 BUSY  WAIT, 按几次都一样, 只能等
 *   断连或掉电。而同一个文件里 0x20 的并发互锁 (HandleEraseUserData) 与低电
 *   中止 (PROTOCOL_AbortTransfer) 早已改用"新鲜度"判据 ⇒ 两处判据不一致,
 *   同一台机器对"在途"给出两个答案。
 *   现在三处 (0x20 互锁 / 低电中止 / 长按关机) 都走 TransferInFlight()。
 *
 * ⚠ 安全边界 (改判据**不能**把"真在途"误判成空闲, 否则半擦区): TransferInFlight()
 *   只在"两个标志都为假"或"receiving 但已静默 ≥3s"时返回 false。真在途的两种
 *   形态都覆盖到了:
 *     · 擦除中 → erase_in_progress 为真 (0x20 与 OTA 头都在启动擦除前置位);
 *     · 写数据中 → 每写成功一块就刷新 last_rx_tick, 而 APP 的 ACK 重传窗口只有
 *       300ms (FileTransferManager.kt:54,482) ⇒ 真在传的会话不可能静默 3s
 *       (3s = 重传窗口的 10 倍)。反过来说, 真有哪个环节能静默 3s, APP 那一轮
 *       也已经判失败并停止写入了 —— 那时关机不会撕开任何"正在写"的扇区。
 *   file_rx 由 TMOS 上下文写、主循环读, 单核顺序执行, 这里取一次快照判断即可。
 *
 * 调用点 (全工程 grep `PROTOCOL_IsBusy` 只有两处: 本定义 + main.c 的长按关机):
 *   唯一调用点 main.c 的 BTN_LongPressAction() 只做**更保守**的取舍 —— 判忙就
 *   不关机。换成新判据后它只会**少挡**僵尸会话 (要修的正是这个), 不会多放行
 *   任何"真在途"的会话; 它不参与任何"放行写入/擦除"的决策, 因此不存在
 *   "因为本函数返回 0 而启动了擦写"的通路。
 *---------------------------------------------------------------------------*/
uint8_t PROTOCOL_IsBusy(void)
{
    return TransferInFlight() ? 1u : 0u;
}

/*---------------------------------------------------------------------------
 * 低电关机前终止传输 (V4.1.0; V4.11.17 补齐证据链)
 *
 * 时序 (见DESIGN_按键_电源_充电_V4.1.md§四.4):
 *   1) 有在途会话就发 NACK(0x04) 让 APP **立刻**停止重传 —— 用的是文件传输的
 *      NACK, 不是过温用的 0x07: APP 收到 0x04 直接 failTransfer 并中止本次传输
 *      (FileTransferManager.kt:265-269), 这正是我们要的语义 (0x07 会让它以为
 *      只是热保护, 可能继续重试)。
 *      判据是 TransferInFlight() (擦除状态机在跑, 或最近 3s 内还在收数据):
 *      擦除阶段 (APP 正等 0x2C) 也必须收到这一帧, 否则它只能等到 ERASE_DONE
 *      兜底超时 (120s + 每 64KB 1s, FileTransferManager.kt:60-73) 才判失败 ——
 *      那时设备早就关机了。僵尸会话 (APP 侧早就放弃的那一轮) 不发: 那会在一个
 *      根本没在传输的 APP 上弹一条假的传输失败。
 *   2) 作废传输状态并停掉后台擦除, 使这一轮擦写马上收尾 —— 否则紧接着的
 *      LowPower_Shutdown() 会把半个扇区留在"已擦除但无数据"的状态,
 *      下次开机 ANIM_LoadFile 读到的头就是 0xFF。
 *   3) 补一帧 0x27 (bit3 低电预警) + 一帧 0x31 事件 5 "电量低, 即将关机":
 *      0x04 在 APP 里的文案被硬编码成"OTA 被拒：设备电量低于 50%"
 *      (FileTransferManager.kt:265-269), 普通 `.cu` 传输中途低电中止时文案与
 *      事实不符 (APP 侧缺陷 §4-A7); 这两帧是**与事实一致的原因证据**,
 *      也是 APP 判断"设备即将关机"的唯一来源。
 *   ⚠ NACK 的 ref_seq 传 0: APP 侧 parseNack 把 ref_seq 丢掉, 只看 error 码
 *     (FileTransferManager.kt:262)。
 *   ⚠ 这三帧必须在关机序列**之前**发 (调用方 main.c 紧接着就是闪屏与
 *     PWR_ShutdownCore), 顺序: NACK → 0x27 → 事件。
 *---------------------------------------------------------------------------*/
void PROTOCOL_AbortTransfer(void)
{
    if (TransferInFlight()) {
        SendNACK(NACK_ERR_BATTERY, 0);
    }
    g_rsn_tag = 16u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
    ResetTransferState();
    erase_in_progress = false;
    erase_target      = ERASE_TARGET_NONE;
    ota_erase_pending = 0;

    PROTOCOL_SendStatusReport();                                /* 0x27 */
    PROTOCOL_SendEvent(EVT_BAT_LOW_OFF, BAT_GetPercentage());   /* 0x31 事件 5 */
}

void BLE_OnDisconnect(void)
{
    /* 断线即作废整个传输状态: 保留半包没有任何收益, 重连后 APP 一定会重新
     * 发文件头; 若只清 receiving 而留下 total_size/offset/seq, 下一个文件头
     * 之前若有乱序数据块到达, 会按旧偏移写进 Flash。 */
    g_rsn_tag = 17u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
    ResetTransferState();

    /*------------------------------------------------------------------------
     * R3-D R4: 断线一并作废后台擦除状态
     *
     * 旧实现只清 file_rx, erase_in_progress 会一直跑到整区擦完 (最长可达数分钟,
     * 32MB 档); 期间 TransferInFlight() 恒真 ⇒ 用户重连后立刻重发 0x20 会连吃
     * NACK(0x02), APP 的 0x02 连续 3 次即 failTransfer, 界面报"设备擦除失败",
     * 必须再点一次才能开始 —— 而那一轮旧擦除其实已经没有意义 (重连后一定会
     * 重新发 0x20 全量重擦)。
     * 这里直接停掉状态机: 最多损失"当前正在擦的那一块" (主循环是一次调用擦一块,
     * GAP 回调只能插在两块之间), 重连后的 0x20 会从 FLASH_USER_START 重新整区擦,
     * 半擦除区不会留下任何"看起来已写"的数据。
     * OTA 暂存区擦除同理: 重连后新的 0x10 会重新排队擦。
     *----------------------------------------------------------------------*/
    erase_in_progress = false;
#if IMMERSIVE_MODE
    /* 异常回收: 断链即释放乒乓租用 (恢复 7MB), 绝不遗留 1MB 占用 */
    { extern void ImmersiveDisconnectCleanup(void); ImmersiveDisconnectCleanup(); }
#endif
    erase_target      = ERASE_TARGET_NONE;
    ota_erase_pending = 0;
}

/* 本轮过温周期里是否已经补发过"已停止播放"事件 6 (见 BLE_OnWriteCallback 的门禁)。
 * 只在门禁里读写: 拒绝时置 1, 温度回到阈值以下时清 0。 */
static uint8_t over_temp_event_sent = 0;

/*===========================================================================
 * [V7.0.0] Pairing command (0x34) handler — see config.h comment.
 *
 *   Only reachable when the link is encrypted (the FFE1 attribute and the
 *   CCCD are GATT_PERMIT_ENCRYPT_WRITE), so no extra auth check is needed.
 *   sub=0x01 replies first, then erases bonds + resets the chip.
 *===========================================================================*/
static void HandlePairingCommand(const uint8_t *payload, uint16_t len, uint16_t seq)
{
    uint8_t reply[3];

    if (len != 1u) {
        return;                                  /* malformed: ignore */
    }

    reply[0] = 0u;                               /* status: OK */
    reply[1] = (uint8_t)((PAIR_IsPairingMode() != 0u) ? 1u : 0u);
    reply[2] = PAIR_GetBondCount();

    switch (payload[0]) {
        case PAIR_SUB_QUERY:
            SendFrame(CMD_PAIRING_REPLY, seq, 0, reply, 3u);
            break;

        case PAIR_SUB_FORGET:
            /* Reply before the reset so the APP sees "OK" rather than a
             * connection loss.  The device then erases all bonds and
             * reboots into PAIRING mode (bond_count == 0). */
            SendFrame(CMD_PAIRING_REPLY, seq, 0, reply, 3u);
            PAIR_ForgetAndReset();               /* never returns */
            break;

        default:
            break;
    }
}

/*===========================================================================
 * 命令分发
 *===========================================================================*/
static void BLE_HandleOneFrame(uint16_t connHandle, uint8_t *data, uint16_t len)
{
    FrameHeader_t  hdr;
    uint16_t       payload_len;
    const uint8_t *payload;

    (void)connHandle;

    if (len < FRAME_HEADER_SIZE) return;

    ParseHeader(data, &hdr);

    payload_len = hdr.len;
    payload     = &data[FRAME_HEADER_SIZE];

    if ((uint32_t)FRAME_HEADER_SIZE + payload_len > len) return;

    /*------------------------------------------------------------------------
     * 过温关机期间的门禁 (见 config.h 的"过温关机" / battery.c 的 TEMP_Poll)
     *
     * 只放行"查询类"命令, 其余一律 NACK(NACK_ERR_OVERHEAT):
     *   · 写入/OTA/擦除会长时间擦写 Flash 并持续耗电发热;
     *   · 播放/恢复播放、改亮度、开背光都会让本机重新发热 ——
     *     过温保护的目的是等它凉下来, 不能靠 APP 一条命令就绕过去。
     * 放行 CMD_GET_BATTERY 是刻意为之: APP 需要能读到当前温度才知道何时能恢复。
     *
     * ⚠ 过温用 0x07 而**不是** NACK_ERR_BATTERY(0x04): 0x04 指"电量不足",
     *   APP 收到 0x04 会提示"电量低于 50%"; 两者混用会让传图片时弹出错误的
     *   电量告警。
     *
     * ⚠ V4.11.17: **每一个**被拒的写类命令都要有回帧, 不许"首帧拒了、其后静默"。
     *   回帧判据只看 APP 现行行为: ProtocolHelper.kt:171 起所有下行帧默认带
     *   FLAG_ACK_REQ (数据块每帧显式带, FileTransferManager.kt:460-464), 因此
     *   这里对每一个被拒命令都回 0x07 (ref_seq = 该帧自己的 seq)。旧行为里
     *   "拒了第一块就把 receiving 清掉, 后续块既不回 ACK 也不回 NACK"会让 APP
     *   每 300ms 重传、一路空转到 4 分钟整体超时 (FileTransferManager.kt:54 的
     *   ACK_TIMEOUT_MS 与 BleDeviceGateway.kt:169 的 TRANSFER_TIMEOUT_MS)。
     *   同时补发一帧 0x31 事件 6 "已停止播放" —— 这是**独立于 NACK 的证据链**:
     *   APP 的 setBrightness/setBacklight/setRotation (BleDeviceGateway.kt:75-92)
     *   只判 write + isConnected(), 根本不读 0x07, 会把这几个命令报成成功
     *   (APP 侧缺陷已记入 R1 报告 §4-A4); 事件 6 会在 APP 上弹出"设备已停止播放"。
     *   事件每个过温周期只补发**一次** (首个被拒命令): 它是给用户的提示, 每帧
     *   重发会在 APP 上刷成一串重复 Toast (ControlFragment.kt:345-349),
     *   而"这一帧被拒了"这件事 NACK 已经逐帧表达。
     *----------------------------------------------------------------------*/
    if (TEMP_IsOverTemp()) {
        switch (hdr.cmd) {
            case CMD_GET_BATTERY:
            case CMD_QUERY_STATUS:
            case CMD_QUERY_FW_VERSION:
            case CMD_QUERY_STORAGE:
            case CMD_QUERY_STATS:
            case CMD_QUERY_DEVICE_INFO:
            case CMD_QC_READBACK:
            case CMD_QUERY_SIGNAL_BOOST:
            case CMD_PAIRING:               /* [V7.0.0] pairing query/forget: low heat, allow */
                break;                          /* 查询类: 放行 */
            default:
                if (file_rx.receiving) {
                    g_rsn_tag = 18u; g_rsn_off = file_rx.current_offset; g_rsn_gap_ms = (uint32_t)((SYS_GetSysTickCnt() - file_rx.last_rx_tick) / 15000u);
                    ResetTransferState();       /* 正在传的文件作废, 避免半包 */
                }
                if (hdr.flags & FLAG_ACK_REQ) {
                    SendNACK(NACK_ERR_OVERHEAT, hdr.seq);
                }
                if (!over_temp_event_sent) {
                    over_temp_event_sent = 1;
                    PROTOCOL_SendEvent(EVT_PLAY_STOPPED, 0);   /* 0x31 事件 6 */
                }
                return;
        }
    } else {
        /* 降温后重新武装"本周期还没发过事件 6" (只需在门禁旁边维护一个标志) */
        over_temp_event_sent = 0;
    }

    switch (hdr.cmd) {
        case CMD_FILE_HEADER:
            HandleFileHeader(payload, payload_len, hdr.seq);
            break;

        case CMD_DATA_BLOCK:
            /* 正在收 OTA 时收到普通数据块 → **不能写 Flash** (写普通用户区会破坏正在
             * 升级的镜像), 但也**不能静默丢** (V4.11.17 修): 两端会话类型不一致是硬失步,
             * APP 只会一直重传同一批块直到 4 分钟整体超时, 两端无报错。回 NACK 的依据
             * 与选码理由同 HandleDataBlock 的"无会话数据块"分支 (NACK_ERR_INTEGRITY =
             * APP 侧文案为通用重试的致命码, 用户重试会重走完整流程)。
             * ⚠ 例外: FLAG_RST 与数据块类型无关 —— APP 的 cancelTransfer() 不分模式
             *   都发 `CMD_DATA_BLOCK + FLAG_RST` (FileTransferManager.kt:156-166),
             *   OTA 中途取消也走这一帧, 因此必须放它进 HandleDataBlock 的 RST 分支去复位;
             *   若在这里一并 NACK, 取消之后会弹一个假的"完整性校验失败"。 */
            if (file_rx.receiving && file_rx.is_ota && !(hdr.flags & FLAG_RST)) {
                SendNACK(NACK_ERR_INTEGRITY, hdr.seq);
                break;
            }
            HandleDataBlock(hdr.seq, hdr.flags, payload, payload_len);
            break;

        case CMD_OTA_HEADER:
            HandleOTAHeader(payload, payload_len, hdr.seq);
            break;

        case CMD_OTA_DATA:
            /* 对称: 正在收普通文件时收到 OTA 数据块 → 不写 Flash, 但回 NACK (同上) */
            if (file_rx.receiving && !file_rx.is_ota && !(hdr.flags & FLAG_RST)) {
                SendNACK(NACK_ERR_INTEGRITY, hdr.seq);
                break;
            }
            HandleDataBlock(hdr.seq, hdr.flags, payload, payload_len);
            break;

        case CMD_ERASE_USER_DATA:
            HandleEraseUserData(payload_len, payload);
            break;

        case CMD_SET_BRIGHTNESS:
            HandleSetBrightness(payload, payload_len);
            break;

        case CMD_GET_BATTERY:
            HandleGetBattery();
            break;

        case CMD_PAUSE_RESUME:
            HandlePauseResume(payload, payload_len);
            break;

        case CMD_BACKLIGHT:
            HandleBacklight(payload, payload_len);
            break;

        case CMD_SET_ROTATION:
            HandleSetRotation(payload, payload_len);
            break;

        case CMD_SET_SIGNAL_BOOST:
            HandleSetSignalBoost(payload, payload_len);
            break;

        case CMD_QUERY_SIGNAL_BOOST:
            HandleQuerySignalBoost();
            break;

        case CMD_QUERY_STATUS:
            HandleQueryStatus();
            break;

        case CMD_QUERY_FW_VERSION:
            HandleQueryFWVersion();
            break;

        case CMD_QUERY_STORAGE:
            SendStorageReply();
            break;

        case CMD_QUERY_STATS:
            SendStatsReply();
            break;

        case CMD_QUERY_DEVICE_INFO:
            g_dev32_rx++;
            SendDeviceInfoReply();
            break;

        case CMD_QC_READBACK:
            /* 请求 LEN 必须为 0 (P7 §5.1); 带载荷的帧整条忽略, 不猜格式 */
            if (payload_len == 0u) {
                SendQcReadback(hdr.seq);
            }
            break;

#if IMMERSIVE_MODE
        case CMD_IMMERSIVE:
            HandleImmersive(payload, payload_len, hdr.seq);
            break;

        case CMD_IMMERSIVE_HEADER:
            HandleImmersiveHeader(payload, payload_len, hdr.seq);
            break;

        case CMD_IMMERSIVE_ERASE:
            HandleImmersiveErase();
            break;
#endif

        case CMD_DEVICE_RESET:
            /* 设备复位 (V4.29.0, APP 控制页「设备复位」按钮):
             *   · 无载荷命令, 带载荷整条忽略;
             *   · 传输/擦除进行中**拒绝** (NACK 0x02) —— 中途复位会把正在写的数据
             *     留在半包状态, 与"长按关机"遇到 BUSY 的取舍一致;
             *   · 非忙: 先回 0x38 (让 APP 显示"正在重启"), 留 150ms 给 BLE 通知
             *     真正发出去, 再 SYS_ResetExecute() 软复位。
             * 复位后 RAM 丢失、从 main() 重新启动, 与按复位键完全等价。 */
            if (payload_len != 0u) {
                break;
            }
            if (PROTOCOL_IsBusy()) {
                SendNACK(NACK_ERR_FLASH_WRITE, hdr.seq);
                break;
            }
            SendFrame(CMD_DEVICE_RESET_REPLY, 0, 0, NULL, 0);
            Delay_Ms(150);
            SYS_ResetExecute();
            break;

        case CMD_PAIRING:
            /* [V7.0.0] pairing model: query status / forget (erase bonds+reset) */
            HandlePairingCommand(payload, payload_len, hdr.seq);
            break;

        default:
            /* 未知命令: 静默忽略 (本工程支持的命令已在 config.h 里列全,
             * 没有"保留/未实现"的命令码; 无串口, 也无法打印告警) */
            break;
    }
}

/*---------------------------------------------------------------------------
 * [V4.34.0] GATT 写入口: 一次 ATT 写可能携带**多帧** (APP 每次写打包 2 帧,
 * MTU 512 时 2×244B 刚好一个 L2CAP 分片组), 这里循环解析逐个分发;
 * 尾部不完整帧直接丢弃 (不猜格式), 与旧的单帧行为兼容。
 *---------------------------------------------------------------------------*/
void BLE_OnWriteCallback(uint16_t connHandle, uint8_t *data, uint16_t len)
{
    uint16_t off = 0u;
    while ((uint16_t)(off + FRAME_HEADER_SIZE) <= len) {
        FrameHeader_t hdr;
        uint16_t flen;
        ParseHeader(&data[off], &hdr);
        flen = (uint16_t)(FRAME_HEADER_SIZE + hdr.len);
        if (flen > (uint16_t)(len - off)) { break; }
        BLE_HandleOneFrame(connHandle, &data[off], flen);
        off = (uint16_t)(off + flen);
    }
}

/*===========================================================================
 * [UI] transfer / erase progress snapshot
 *
 * Pure read-only view of the two state machines that already exist:
 *   - background erase: erase_in_progress / erase_target / erase_addr /
 *     erase_end (one unit per main-loop turn, see PROTOCOL_EraseProcess)
 *   - file receive: file_rx.current_offset / total_size (only while the
 *     session is really alive, i.e. TransferInFlight())
 *
 * Returning 1 keeps the LCD progress page up; 0 means idle.  Never call it
 * from an interrupt; the main loop is the only consumer.
 *===========================================================================*/
uint8_t PROTOCOL_GetProgress(PROTOCOL_Progress_t *out)
{
    if (out == NULL) { return 0u; }

    out->state   = PROTO_TX_NONE;
    out->is_ota  = 0u;
    out->percent = 0u;
    out->done    = 0u;
    out->total   = 0u;

#if IMMERSIVE_MODE
    /* 沉浸会话: 除首帧外不显示擦除/下载进度页 (屏幕由 GRAM 保持) */
    if (imm_active && !imm_first_entry) { return 0u; }
#endif

    if (erase_in_progress) {
        uint32_t start = (erase_target == ERASE_TARGET_OTA)
                         ? (uint32_t)FLASH_OTA_START : (uint32_t)FLASH_USER_START;
        uint32_t span  = (erase_end >= start) ? (erase_end - start + 1u) : 0u;
        uint32_t done  = (erase_addr > start) ? (erase_addr - start) : 0u;

        out->state  = PROTO_TX_ERASE;
        out->is_ota = (erase_target == ERASE_TARGET_OTA) ? 1u : 0u;
        out->done   = done;
        out->total  = span;
        out->percent = (span == 0u) ? 100u
                     : ((done >= span) ? 100u
                                       : (uint8_t)((done * 100u) / span));
        return 1u;
    }

    /* [V4.8.40] FIN received but still draining writes / verifying: keep the
     * progress page up (the APP sees 100 % and the device still works). */
    if (g_tx_finishing != 0u) {
        out->state  = PROTO_TX_VERIFY;
        out->is_ota = file_rx.is_ota ? 1u : 0u;
        out->done   = file_rx.current_offset;
        out->total  = file_rx.total_size;
        out->percent = 100u;
        return 1u;
    }

    if (file_rx.receiving && TransferInFlight()) {
        uint32_t total = file_rx.total_size;
        uint32_t done  = file_rx.current_offset;

        out->state  = PROTO_TX_RECEIVE;
        out->is_ota = file_rx.is_ota ? 1u : 0u;
        out->done   = done;
        out->total  = total;
        out->percent = (total == 0u) ? 0u
                     : ((done >= total) ? 100u
                                        : (uint8_t)((done * 100u) / total));
        return 1u;
    }
    return 0u;
}
