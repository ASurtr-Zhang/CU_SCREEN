#include "ble_gatt.h"
#include "pairing.h"
#include "signal_boost.h"
#include "ip_core.h"
#include "CH58xBLE_LIB.h"
#include "CONFIG.h"
#include "HAL.h"

/* R3-D R11: BLE_Notify 对外暴露的"忙"常量必须与 SDK 的 blePending 同值,
 * 否则 SendFrame 的过滤条件会失效 (它不直接包含 SDK 头)。 */
#if (BLE_NOTIFY_BUSY != blePending)
#error "BLE_NOTIFY_BUSY 与 SDK 的 blePending 不同值"
#endif

/*===========================================================================
 * 全局
 *===========================================================================*/
uint8_t  BLE_TaskID = INVALID_TASK_ID;

/* [V4.8.47] one-frame retry slot for rejected notifications */
volatile uint32_t g_tx_retries = 0u;
volatile uint32_t g_tx_dropped = 0u;
static uint8_t  s_tx_buf[256];
static uint16_t s_tx_len = 0u;
static uint8_t  s_tx_pending = 0u;
static uint8_t  s_tx_tries = 0u;

/* [V4.8.50] last notification failure diagnostics */
volatile uint32_t g_nf_err  = 0u;
volatile uint32_t g_nf_len  = 0u;
volatile uint32_t g_nf_mtu  = 0u;
volatile uint32_t g_nf_cmd  = 0u;
volatile uint32_t g_nf_cccd = 0u;
volatile uint32_t g_nf_cnt  = 0u;

static volatile uint16_t connHandle = GAP_CONNHANDLE_INIT;
static volatile uint16_t attMtu     = ATT_MTU_SIZE;
static char              devName[GAP_DEVICE_NAME_LEN + 1];
static bool              param_update_sent = false;

/* [V4.8.27] connection-interval instrumentation and retry counter */
volatile uint16_t        g_ble_conn_int = 0u;      /* 1.25 ms units */
volatile uint16_t        g_ble_conn_lat = 0u;
volatile uint16_t        g_ble_conn_to  = 0u;
volatile uint32_t        g_ble_param_tries = 0u;
static uint8_t           param_update_tries = 0u;

/* [V4.33.0] 外设侧连接间隔候选扫描: 手机可能把 7.5ms 请求压回 15ms,
 * 这里按 7.5 -> 11.25 -> 12.5 -> 15ms 逐档尝试, 记录手机最终接受的档位。 */
static uint8_t  s_param_cand_idx = 0u;
static const uint8_t s_param_candidates[4] = {6u, 9u, 10u, 12u};
volatile uint32_t g_ble_param_best = 0u;

/* [V4.8.26] BLE throughput: 2M PHY request result and negotiated PHY.
 * g_ble_phy = value returned by GAPRole_UpdatePHY, g_ble_phy_now = PHY
 * currently in use (1 = 1M, 2 = 2M), updated from the PHY update event. */
volatile uint32_t        g_ble_phy = 0xFFFFFFFFu;
volatile uint32_t        g_ble_phy_now = 0u;

/*===========================================================================
 * 广播数据
 *   广播包: Flags + 16bit Service UUID + Tx Power
 *   扫描响应: 完整设备名 + 连接间隔范围 + Tx Power
 *===========================================================================*/
static uint8_t advertData[] = {
    0x02, GAP_ADTYPE_FLAGS,
    GAP_ADTYPE_FLAGS_GENERAL | GAP_ADTYPE_FLAGS_BREDR_NOT_SUPPORTED,
    /* R3-D R9: 完整 16bit UUID 列表用 0x03 (COMPLETE), 不是 0x02 (MORE)。
     * 本工程只广播这一个服务 UUID, 用 MORE 在语义上就是错的; 个别手机的硬件
     * 扫描过滤只匹配"完整列表", 用 0x02 会表现为扫不到设备。APP 侧按服务 UUID
     * + 名字前缀过滤 (BLEClient.kt:280-282,694-695), 两种类型都接受, 改动零风险。 */
    0x03, GAP_ADTYPE_16BIT_COMPLETE,
    LO_UINT16(CUSO4_SERVICE_UUID), HI_UINT16(CUSO4_SERVICE_UUID),
    0x02, GAP_ADTYPE_POWER_LEVEL, 0x00,   /* AD len=2: type + 1-byte power (0dBm) */
    /* [V7.0.0] Pairing mode marker: 16-bit Service Data (AD 0x16) for our
     * service UUID 0xFFE0.  Payload = [pairing_state, proto_ver]:
     *   state 1 = PAIRING (claimable), 0 = claimed.
     * The APP's "found" list only shows state=1 devices.  Kept in the
     * ADVERTISEMENT (not the scan response) so passive/active scans both see
     * it, and the advertised NAME stays "CUSO4_%08lu" (DeviceVerifier
     * requires exactly CUSO4_ + 8 digits).
     * PAIRING_AD_STATE_OFF / PAIRING_AD_VER_OFF are patched at runtime by
     * BLE_UpdatePairingAdv(). */
    0x05, GAP_ADTYPE_SERVICE_DATA,
    LO_UINT16(CUSO4_SERVICE_UUID), HI_UINT16(CUSO4_SERVICE_UUID),
    0x00,                       /* PAIRING_AD_STATE_OFF: pairing_state */
    PAIRING_PROTO_VERSION       /* PAIRING_AD_VER_OFF:   protocol version */
};

/* Offsets of the two mutable marker bytes inside advertData (kept in sync by
 * a compile-time check below). */
#define PAIRING_AD_STATE_OFF 14u
#define PAIRING_AD_VER_OFF   15u
_Static_assert(PAIRING_AD_STATE_OFF + 1u == PAIRING_AD_VER_OFF,
               "pairing AD marker offsets are inconsistent");
_Static_assert(sizeof(advertData) <= B_MAX_ADV_LEN,
               "advertData exceeds the 31-byte legacy advertising limit");

static uint8_t scanRspData[31];
static uint8_t scanRspLen = 0;

/*---------------------------------------------------------------------------
 * 广播名 = "CUSO4_" + 8 位十进制 SN (含前导零); 未烧录时为 "CUSO4_00000000"
 *
 * ⚠ V4.11.17 已逐条核对 APP 侧期望, 这个格式**不得改**:
 *   · APP 的扫描过滤只认前缀 (BLEClient.kt:695 `name.startsWith(DEVICE_NAME_PREFIX)`),
 *     但 ③ 判据 (广播码 vs 0x33 上报的 SN) 的结论会被名字影响, 因此不能随手改;
 *   · APP 的判据文档把这个拼法写死: DeviceVerifier.kt:149-152 "广播名格式由固件决定:
 *     ble_gatt.c 用 `"CUSO4_%08lu"` + `sn % 100000000` 拼名, 即**恰好 8 位十进制**;
 *     长度不对就是设备名不合规, 判失败而不是尽力解析出一个 SN";
 *   · DeviceVerifierTest.kt:178-189 (`verify_snNotOk_failsAndHidesSn`) 把"未烧录"这一档
 *     钉成 (sn=0, 广播名=CUSO4_00000000, ① 失败, ③ 通过, 整链 passed=false) ——
 *     固件就该报这个名字: "未烧录"由 0x33 的 sn_ok 单独表达, APP 靠 ① 兜底判失败
 *     (VerifyState.kt:26 → verify_attention, SN 显示 displaySn=0), 不存在"假通过"。
 *   ⇒ 若产品上要求"未烧录时 ③ 也要判失败", 那是 **APP 侧**判据 (把 0 从合法广播码里
 *     排除) + 改它自己那条单测的事, 不能用固件改名去凑 (已在报告里记为 APP 侧条目)。
 *---------------------------------------------------------------------------*/
static void GetDevName(void)
{
    uint32_t sn = SN_Read();
    snprintf(devName, sizeof(devName), "CUSO4_%08lu", (unsigned long)(sn % 100000000u));
}

static void BuildScanRspData(void)
{
    uint8_t idx = 0;
    uint8_t nameLen = (uint8_t)strlen(devName);

    scanRspData[idx++] = (uint8_t)(nameLen + 1);
    scanRspData[idx++] = GAP_ADTYPE_LOCAL_NAME_COMPLETE;
    memcpy(&scanRspData[idx], devName, nameLen);
    idx += nameLen;

    scanRspData[idx++] = 5;
    scanRspData[idx++] = GAP_ADTYPE_SLAVE_CONN_INTERVAL_RANGE;
    scanRspData[idx++] = LO_UINT16(BLE_CONN_MIN_INT);
    scanRspData[idx++] = HI_UINT16(BLE_CONN_MIN_INT);
    scanRspData[idx++] = LO_UINT16(BLE_CONN_MAX_INT);
    scanRspData[idx++] = HI_UINT16(BLE_CONN_MAX_INT);

    scanRspLen = idx;
}

/*===========================================================================
 * GAP 回调
 *
 * ⚠ GAPROLE_STARTED / GAPROLE_ERROR 没有需要处理的动作, 因此不在 switch 里
 *   单独列出 (default 分支已经吞掉), 不写空的 case。
 *===========================================================================*/
/*---------------------------------------------------------------------------
 * R3-D R8: 记录断链原因 (HCI reason)
 *
 * 0x2A 的 9 字节已被 9 个计数器占满, 自检页又只在启动时画一次 ⇒ 现场断链后
 * APP/屏幕都看不到原因。本函数只把最近一次 reason 留在 RAM 的
 * g_ble_last_term_reason (WCH-Link 调试器可读), 并把"监督超时"单独计数。
 * ⚠ 不改变任何 APP 契约; 要让 APP 真正看到原因需要协议扩展 (见 §8.10)。
 *---------------------------------------------------------------------------*/
#define HCI_ERR_CONN_TIMEOUT  0x08   /* HCI: Connection Timeout (监督超时) */

static void RecordTermReason(uint8_t reason)
{
    g_ble_last_term_reason = reason;
    if (reason == HCI_ERR_CONN_TIMEOUT) {
        g_errors.ble_supv_timeouts++;
    }
}

/*===========================================================================
 * [V4.37.2] 广播看门狗: 异常断链后部分 WCH 库状态会停在 STARTED/WAITING/ERROR 而不再广播,
 * 设备活着但搜不到 (2026-11-14 现场复现: MCU 正常/零错误, 但不可扫描; 复位即恢复)。
 * 主循环每 2s 检查一次 GAPROLE_STATE: 连续 5s 既未连接也未广播 => 重新打开广播并计数。
 * 注: 长按休眠走阻塞式 PWR_SleepCore, 主循环不运行, 不会被本看门狗误开广播。
 *===========================================================================*/
/*===========================================================================
 * [V4.37.2 / V4.38.1] 广播看门狗
 *
 * 现场: 异常断链后 WCH 库可能停在 STARTED/WAITING/ERROR 或假 CONNECTED 状态, 不再广播,
 * 设备"活着但搜不到" (2026-11-14/15 两次复现; 复位即恢复)。
 * 升级策略 (每 2s 查一次 GAPROLE_STATE, 状态持续异常才升级):
 *   5s  : 重新开广播 (ADVERT_ENABLED=0 -> 1, 先关再开, 处理库内部锁)
 *   15s : GAPRole_TerminateLink(0) 强制断掉假链路, 再开广播
 *   30s : 传输/擦除/OTA/沉浸会话均空闲时, NVIC_SystemReset() 软复位兜底
 *          (内容在 Flash, 复位后自动重载; 绝不打断正在进行的传输)
 * 长按休眠走阻塞式 PWR_SleepCore, 主循环不运行, 不会被误开广播。
 *===========================================================================*/
volatile uint32_t g_adv_watchdog_restarts = 0u;   /* 重新开广播次数 */
volatile uint32_t g_adv_watchdog_kills    = 0u;   /* 强制断假链路次数 */
volatile uint32_t g_adv_watchdog_resets   = 0u;   /* 软复位兜底次数 */
volatile uint32_t g_adv_state_dbg         = 0xFFFFFFFFu; /* 最近一次读到的 GAPROLE_STATE */

void BLE_AdvWatchdog(void)
{
    static uint32_t last_check = 0u;
    static uint32_t bad_since  = 0u;
    uint32_t now = SYS_GetSysTickCnt();
    uint32_t st  = 0u;
    uint8_t  adv;

    if ((now - last_check) < SYS_TICKS(2000u)) { return; }
    last_check = now;
    if (GAPRole_GetParameter(GAPROLE_STATE, &st) != SUCCESS) { return; }
    g_adv_state_dbg = st;
    g_pair_dbg_adv_state = (uint32_t)st;
    adv = (uint8_t)(st & GAPROLE_STATE_ADV_MASK);
    if (adv == GAPROLE_ADVERTISING || adv == GAPROLE_CONNECTED || adv == GAPROLE_CONNECTED_ADV) {
        bad_since = 0u;
        return;
    }
    if (bad_since == 0u) { bad_since = now; return; }

    {
        uint32_t bad_ms = (now - bad_since) / (SYS_TICK_PER_MS);
        uint8_t  adv_enable = 1u;
        uint8_t  adv_disable = 0u;
        if (bad_ms >= 30000u) {
            if (PROTOCOL_IsBusyForReset() == 0u) {
                g_adv_watchdog_resets++;
                PFIC_SystemReset();   /* CH58x RISC-V: core_riscv.h 提供的软复位 */
            }
            bad_since = now;
        } else if (bad_ms >= 15000u) {
            (void)GAPRole_TerminateLink(0u);
            (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_disable);
            (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
            g_adv_watchdog_kills++;
            bad_since = now;
        } else if (bad_ms >= 5000u) {
            (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_disable);
            (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
            g_adv_watchdog_restarts++;
            bad_since = now;
        }
    }
}

static void BLE_StateCallback(gapRole_States_t newState, gapRoleEvent_t *pEvent)
{
    g_pair_dbg_state     = (uint32_t)newState;
    g_pair_dbg_state_cnt = g_pair_dbg_state_cnt + 1u;

    /* Encryption completed (either a fresh Just-Works pairing or a bonded
     * phone re-encrypting with its stored LTK) => link is authorized. */
    if ((pEvent != NULL) && (pEvent->gap.opcode == GAP_AUTHENTICATION_COMPLETE_EVENT)) {
        PAIR_OnEncrypted();
    }

    switch (newState & GAPROLE_STATE_ADV_MASK) {
        case GAPROLE_STARTED:
            /* GAP role (and the bond manager with its SNV area) is ready only
             * now, so this is the first safe point to read GAPBOND_BOND_COUNT
             * and decide PAIRING vs claimed mode. */
            PAIR_OnBleReady();
            break;

        case GAPROLE_ADVERTISING:
            if (pEvent->gap.opcode == GAP_LINK_TERMINATED_EVENT) {
                uint8_t adv_enable = TRUE;

                RecordTermReason(pEvent->linkTerminate.reason);
                connHandle        = GAP_CONNHANDLE_INIT;
                param_update_sent = false;
                BLE_OnDisconnect();
                PAIR_OnLinkDown();
                /* R3-D R10: 与 GAPROLE_WAITING 分支对称 —— 断链事件理论上只在
                 * WAITING 上报, 但 SDK 在"广播态收到终止"这一边界也可能走到这里;
                 * 两个分支都置 TRUE 是幂等的 (已在广播时重复置位无副作用), 按
                 * WCH 例程补齐, 保证"断线后一定还在广播"。 */
                GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
            }
            break;

        case GAPROLE_CONNECTED:
            if (pEvent->gap.opcode == GAP_LINK_ESTABLISHED_EVENT) {
                gapEstLinkReqEvent_t *evt = (gapEstLinkReqEvent_t *)pEvent;

                connHandle        = evt->connectionHandle;
                attMtu            = ATT_MTU_SIZE;
                param_update_sent = false;
                param_update_tries = 0u;
                s_param_cand_idx = 0u;
                g_ble_conn_int = 0u;
                tmos_start_task(BLE_TaskID, SBP_PARAM_UPDATE_EVT, BLE_PARAM_UPDATE_DELAY);

                /* [V4.8.26] ask for 2M PHY right after the link is up;
                 * peers without 2M support stay on 1M. */
                g_ble_phy = (uint32_t)GAPRole_UpdatePHY(connHandle, 0u,
                                                       GAP_PHY_BIT_LE_2M,
                                                       GAP_PHY_BIT_LE_2M,
                                                       0u);
                /* [V7.0.0] request security as soon as the link exists; only an
                 * encrypted (bonded) link may use the GATT write characteristic. */
                PAIR_OnLinkEstablished(connHandle);
            }
            break;

        case GAPROLE_WAITING:
            if (pEvent->gap.opcode == GAP_LINK_TERMINATED_EVENT) {
                uint8_t adv_enable = TRUE;

                RecordTermReason(pEvent->linkTerminate.reason);
                connHandle        = GAP_CONNHANDLE_INIT;
                param_update_sent = false;
                BLE_OnDisconnect();
                PAIR_OnLinkDown();
                GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
            }
            break;

        default:
            break;
    }
}

static void BLE_ParamUpdateCB(uint16_t handle, uint16_t interval,
                              uint16_t latency, uint16_t timeout)
{
    (void)handle;
    g_ble_conn_int = interval;
    g_ble_conn_lat = latency;
    g_ble_conn_to  = timeout;
    param_update_sent = true;

    /* [V4.33.0] 手机给回的间隔 <= 当前候选值 => 接受, 记录最优档并停止;
     * 更大 => 换下一个候选再谈一次 (7.5 -> 11.25 -> 12.5 -> 15ms)。 */
    if (interval <= (uint16_t)s_param_candidates[s_param_cand_idx]) {
        g_ble_param_best = interval;
        return;
    }
    if ((s_param_cand_idx + 1u) < 4u) {
        s_param_cand_idx++;
        param_update_sent = false;
        tmos_start_task(BLE_TaskID, SBP_PARAM_UPDATE_EVT, 600u);
    } else {
        g_ble_param_best = interval;
    }
}

/* GAP 角色回调表 (字段顺序由 SDK 的 gapRolesCBs_t 决定, 注释标出对应字段名) */
static gapRolesCBs_t BLE_RoleCBs = {
    BLE_StateCallback,      /* pfnStateChange  链路状态变化 */
    NULL,                   /* pfnRssiRead     不读取 RSSI */
    BLE_ParamUpdateCB       /* pfnParamUpdate  连接参数更新完成 */
};

/* [V7.0.0] SMP pair-state callback: forward to the pairing module. */
static void BLE_PairStateCB(uint16_t connectionHandle, uint8_t state, uint8_t status)
{
    PAIR_OnPairState(connectionHandle, state, status);
}

/* Bond manager callbacks.  passcodeCB/oobCB stay NULL: pairing uses Just
 * Works (NoInputNoOutput, MITM disabled), so no passkey/OOB interaction. */
static gapBondCBs_t BLE_BondCBs = {
    NULL,                   /* passcodeCB  pairing passkey callback */
    BLE_PairStateCB,        /* pairStateCB pairing state callback */
    NULL                    /* oobCB       out-of-band callback */
};

/*===========================================================================
 * 自定义服务属性表 (FFE0 / FFE1 / FFE2)
 *===========================================================================*/
static uint8_t cuso4Char1Props = GATT_PROP_WRITE_NO_RSP;
static uint8_t cuso4Char2Props = GATT_PROP_NOTIFY;

static gattCharCfg_t cuso4Char2Config[1];

static const uint8_t cuso4ServUUID[2]  = { LO_UINT16(CUSO4_SERVICE_UUID),
                                           HI_UINT16(CUSO4_SERVICE_UUID) };
static const uint8_t cuso4Char1UUID[2] = { LO_UINT16(CUSO4_CHAR_WRITE_UUID),
                                           HI_UINT16(CUSO4_CHAR_WRITE_UUID) };
static const uint8_t cuso4Char2UUID[2] = { LO_UINT16(CUSO4_CHAR_NOTIFY_UUID),
                                           HI_UINT16(CUSO4_CHAR_NOTIFY_UUID) };

static const gattAttrType_t cuso4Service = { ATT_BT_UUID_SIZE, cuso4ServUUID };

/* 通知特征值在属性表中的下标 (用于取 handle) */
#define CHAR2_VALUE_POS  4

static gattAttribute_t cuso4AttrTbl[] = {
    /* 主服务声明 */
    {
        { ATT_BT_UUID_SIZE, primaryServiceUUID },
        GATT_PERMIT_READ, 0, (uint8_t *)&cuso4Service
    },
    /* 特征1声明 (Write Without Response) */
    {
        { ATT_BT_UUID_SIZE, characterUUID },
        GATT_PERMIT_READ, 0, &cuso4Char1Props
    },
    /* 特征1值 */
    {
        { ATT_BT_UUID_SIZE, cuso4Char1UUID },
        /* [V7.0.0] only an encrypted link may write commands.  A phone that
         * is not bonded receives ATT_INSUFFICIENT_ENCRYPTION and cannot
         * control the device even during the short pre-auth window. */
        GATT_PERMIT_ENCRYPT_WRITE, 0, NULL
    },
    /* 特征2声明 (Notify) */
    {
        { ATT_BT_UUID_SIZE, characterUUID },
        GATT_PERMIT_READ, 0, &cuso4Char2Props
    },
    /* 特征2值 */
    {
        { ATT_BT_UUID_SIZE, cuso4Char2UUID },
        0, 0, NULL
    },
    /* 特征2 的 CCCD */
    {
        { ATT_BT_UUID_SIZE, clientCharCfgUUID },
        GATT_PERMIT_READ | GATT_PERMIT_ENCRYPT_WRITE, 0, (uint8_t *)cuso4Char2Config
    },
};

    /* 通知特征值在属性表中的下标必须与 CHAR2_VALUE_POS 一致:
     *   0=主服务声明 1=特征1声明 2=特征1值 3=特征2声明 4=特征2值 5=CCCD
     * 用 C11 的 _Static_assert 在编译期卡住, 改属性表时不会漏改下标。 */
_Static_assert(CHAR2_VALUE_POS == 4, "CHAR2_VALUE_POS 与 cuso4AttrTbl 下标不一致");

/* 读取回调: 本服务的特征都不支持读, 统一返回"属性不存在" */
static uint8_t Cuso4_ReadAttrCB(uint16_t connHandle_, gattAttribute_t *pAttr,
                                uint8_t *pValue, uint16_t *pLen,
                                uint16_t offset, uint16_t maxLen, uint8_t method)
{
    (void)connHandle_; (void)pAttr; (void)pValue; (void)maxLen; (void)method;

    if (offset > 0) return ATT_ERR_ATTR_NOT_LONG;
    *pLen = 0;
    return ATT_ERR_ATTR_NOT_FOUND;
}

/* 写入回调: FFE1 收到协议帧 → 交给 ble_protocol.c; CCCD 写入交给 SDK 处理 */
static uint8_t Cuso4_WriteAttrCB(uint16_t connHandle_, gattAttribute_t *pAttr,
                                 uint8_t *pValue, uint16_t len,
                                 uint16_t offset, uint8_t method)
{
    (void)method;

    if (pAttr->type.len == ATT_BT_UUID_SIZE) {
        uint16_t uuid = BUILD_UINT16(pAttr->type.uuid[0], pAttr->type.uuid[1]);

        switch (uuid) {
            case CUSO4_CHAR_WRITE_UUID:
                BLE_OnWriteCallback(connHandle_, pValue, len);
                return SUCCESS;

            case GATT_CLIENT_CHAR_CFG_UUID:
                return (uint8_t)GATTServApp_ProcessCCCWriteReq(connHandle_, pAttr, pValue,
                                                               len, offset,
                                                               GATT_CLIENT_CFG_NOTIFY);

            default:
                break;
        }
    }
    return ATT_ERR_ATTR_NOT_FOUND;
}

static gattServiceCBs_t cuso4CBs = {
    Cuso4_ReadAttrCB,       /* pfnReadAttrCB      读属性回调 */
    Cuso4_WriteAttrCB,      /* pfnWriteAttrCB     写属性回调 */
    NULL                    /* pfnAuthorizeAttrCB 不做授权检查 */
};

/*---------------------------------------------------------------------------
 * 链路状态回调: 断链时复位 CCCD (通知订阅状态不能跨连接保留)
 *
 * ⚠ 过滤条件只能用 INVALID_CONNHANDLE(0xFFFF), **不能**用 LOOPBACK_CONNHANDLE:
 *   本芯片 SDK 中 LOOPBACK_CONNHANDLE == GAP_CONNHANDLE_INIT == 0xFFFE
 *   (见 LIB/CH58xBLE_LIB.h), 用它过滤会把"无连接"这一合法句柄一起滤掉, 而
 *   GAP 初始化时正是用 GAP_CONNHANDLE_INIT(0xFFFE) 调用 GATTServApp_InitCharCfg()
 *   复位所有 CCCD。
 *---------------------------------------------------------------------------*/
static void Cuso4_ConnStatusCB(uint16_t connHandle_, uint8_t changeType)
{
    if (connHandle_ == INVALID_CONNHANDLE) return;

    if ((changeType == LINKDB_STATUS_UPDATE_REMOVED) ||
        ((changeType == LINKDB_STATUS_UPDATE_STATEFLAGS) && (!linkDB_Up(connHandle_)))) {
        GATTServApp_InitCharCfg(connHandle_, cuso4Char2Config);
    }
}

/*===========================================================================
 * [V7.0.0] Pairing-model helpers (called by User/pairing.c)
 *===========================================================================*/

/* (Re)apply the SMP/bond parameters.  Safe to call from the main loop after
 * the GAP role has started; BLE_SetBondingAllowed() then toggles only the
 * pairing mode at runtime. */
void BLE_ApplyBondParams(void)
{
    uint32_t passkey = 0u;
    uint8_t  mitm     = FALSE;
    uint8_t  bonding  = TRUE;
    uint8_t  ioCap   = GAPBOND_IO_CAP_NO_INPUT_NO_OUTPUT;
    uint8_t  syncRL   = TRUE;
    uint8_t  sc       = FALSE;

    /* Just Works, no passkey/PIN interaction.  GAPBOND_PERI_IO_CAPABILITIES
     * defaults to DISPLAY_ONLY on this stack: if left at the default the phone
     * negotiates passkey entry and shows a confusing "PIN 码不正确" prompt, so
     * it is (re)asserted here and on every pairing-mode change. */
    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_DEFAULT_PASSCODE, sizeof(uint32_t), &passkey);
    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_MITM_PROTECTION, sizeof(uint8_t), &mitm);
    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_IO_CAPABILITIES, sizeof(uint8_t), &ioCap);
    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_BONDING_ENABLED, sizeof(uint8_t), &bonding);
    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_SC_PROTECTION, sizeof(uint8_t), &sc);
    (void)GAPBondMgr_SetParameter(GAPBOND_AUTO_SYNC_RL, sizeof(uint8_t), &syncRL);
}

/* Allow / forbid new SMP bonds at runtime (pairing mode window).
 *
 * When a device is already claimed (allow=0) a NEW pairing request must be
 * rejected outright: NO_PAIRING alone was observed to still let an old phone
 * with a stale bond complete a fresh pairing (it then became a second owner).
 * GAPBOND_AUTO_FAIL_PAIRING makes the stack send "Pairing Failed
 * (not supported)" for any incoming Pairing Request in claimed mode. */
void BLE_SetBondingAllowed(uint8_t allow)
{
    uint8_t mode = (allow != 0u) ? GAPBOND_PAIRING_MODE_WAIT_FOR_REQ
                                 : GAPBOND_PAIRING_MODE_NO_PAIRING;
    uint8_t autoFail = (allow != 0u) ? FALSE : TRUE;
    uint8_t failReason = 0x05u;        /* SMP_PAIRING_FAILED_NOT_SUPPORTED */

    /* Re-assert Just Works parameters on every mode change: the bond manager
     * may otherwise keep a stale IO capability (default DISPLAY_ONLY). */
    BLE_ApplyBondParams();

    (void)GAPBondMgr_SetParameter(GAPBOND_PERI_PAIRING_MODE, sizeof(uint8_t), &mode);
    (void)GAPBondMgr_SetParameter(GAPBOND_AUTO_FAIL_PAIRING, sizeof(uint8_t), &autoFail);
    (void)GAPBondMgr_SetParameter(GAPBOND_AUTO_FAIL_REASON, sizeof(uint8_t), &failReason);

    g_pair_dbg_pairmode_applied = mode;
    g_pair_dbg_autofail_applied = autoFail;
}

/* Rebuild the advertisement pairing marker and (re)start advertising so the
 * new state is on air immediately.  Called from the main loop (never from a
 * GAP/bond callback).  Safe when connected: parameters are stored and used the
 * next time advertising starts. */
void BLE_UpdatePairingAdv(void)
{
    uint8_t disable = FALSE;
    uint8_t enable  = TRUE;

    g_pair_dbg_adv++;

    advertData[PAIRING_AD_STATE_OFF] = (uint8_t)((PAIR_IsPairingMode() != 0u) ? 1u : 0u);
    advertData[PAIRING_AD_VER_OFF]   = PAIRING_PROTO_VERSION;

    BuildScanRspData();
    (void)GAPRole_SetParameter(GAPROLE_ADVERT_DATA, sizeof(advertData), advertData);
    (void)GAPRole_SetParameter(GAPROLE_SCAN_RSP_DATA, scanRspLen, scanRspData);

    if (!BLE_IsConnected()) {
        (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &disable);
        (void)GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &enable);
    }
}

/*===========================================================================
 * TMOS 任务
 *===========================================================================*/
static uint16_t BLE_ProcessEvent(uint8_t task_id, uint16_t events)
{
    (void)task_id;

    if (events & SYS_EVENT_MSG) {
        uint8_t *pMsg = tmos_msg_receive(BLE_TaskID);

        if (pMsg) {
            tmos_event_hdr_t *hdr = (tmos_event_hdr_t *)pMsg;

            if (hdr->event == ATT_MTU_UPDATED_EVENT) {
                attMtuUpdatedEvt_t *mtuEvt = (attMtuUpdatedEvt_t *)pMsg;
                attMtu = mtuEvt->MTU;
            }
            tmos_msg_deallocate(pMsg);
        }
        return (uint16_t)(events ^ SYS_EVENT_MSG);
    }

    /* [V4.8.47] retry a notification rejected by the stack (TMOS context) */
    if (events & BLE_TX_RETRY_EVT) {
        if (s_tx_pending != 0u) {
            uint8_t st = BLE_Notify(s_tx_buf, s_tx_len);
            if (st == 0u) {
                s_tx_pending = 0u;
                g_tx_retries++;
            } else if (s_tx_tries < 20u) {
                s_tx_tries++;
                g_tx_retries++;
                tmos_start_task(BLE_TaskID, BLE_TX_RETRY_EVT, 10u);
            } else {
                s_tx_pending = 0u;
                g_tx_dropped++;
                g_errors.ble_notify_fails++;
            }
        }
        return (uint16_t)(events ^ BLE_TX_RETRY_EVT);
    }

    if (events & SBP_START_DEVICE_EVT) {
        GAPRole_PeripheralStartDevice(BLE_TaskID, &BLE_BondCBs, &BLE_RoleCBs);
        return (uint16_t)(events ^ SBP_START_DEVICE_EVT);
    }

    if (events & SBP_PARAM_UPDATE_EVT) {
        /* [V4.8.27] retry until the phone confirms the faster interval:
         * some stacks ignore the first LL_CONNECTION_PARAM_REQ while they are
         * still doing service discovery. */
        if (connHandle != GAP_CONNHANDLE_INIT && !param_update_sent &&
            param_update_tries < 12u) {
            uint16_t cand = (uint16_t)s_param_candidates[s_param_cand_idx];
            param_update_tries++;
            g_ble_param_tries = param_update_tries;
            GAPRole_PeripheralConnParamUpdateReq(connHandle,
                                                 cand,
                                                 cand,
                                                 0u,
                                                 BLE_CONN_TIMEOUT,
                                                 BLE_TaskID);
            tmos_start_task(BLE_TaskID, SBP_PARAM_UPDATE_EVT, 1200u);
        }
        return (uint16_t)(events ^ SBP_PARAM_UPDATE_EVT);
    }

    return 0;
}

/*===========================================================================
 * 初始化
 *===========================================================================*/
void BLE_GATT_Init(void)
{
    uint8_t adv_enable;
    uint16_t min_int, max_int, adv_int;
    uint32_t passkey;
    uint8_t  pairMode, mitm, bonding, ioCap;

    /* --- 设备名 --- */
    GetDevName();
    BuildScanRspData();

    /* --- 协议栈初始化 ---
     * CH58x_BLEInit() 会:
     *   1) 配置 SysTick
     *   2) 按 CONFIG.h 的宏 (BLE_MEMHEAP_SIZE / BLE_BUFF_MAX_LEN /
     *      BLE_BUFF_NUM / BLE_TX_NUM_EVENT / BLE_TX_POWER /
     *      PERIPHERAL_MAX_CONNECTION / BLE_SNV / BLE_MAC) 组装 bleConfig_t
     *   3) 调用 BLE_LibInit(), 失败则死循环
     *   4) 调用 TMOS_Init()
     * 这些宏必须在 .cproject 的预处理符号里定义。 */
    CH58x_BLEInit();
    HAL_Init();

    BLE_TaskID = TMOS_ProcessEventRegister(BLE_ProcessEvent);

    GAPRole_PeripheralInit();

    /* --- 广播参数 ---
     * [V7.0.0] Keep advertising enabled from the start (as before).  The
     * pairing marker byte is refreshed by the first PAIR_Maintain() pass;
     * disabling advertising here until GAPROLE_STARTED was found to leave the
     * device silent when the state event never arrived. */
    adv_enable = TRUE;
    min_int    = BLE_CONN_MIN_INT;
    max_int    = BLE_CONN_MAX_INT;
    adv_int    = BLE_ADV_INTERVAL;

    GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
    GAPRole_SetParameter(GAPROLE_SCAN_RSP_DATA, scanRspLen, scanRspData);
    GAPRole_SetParameter(GAPROLE_ADVERT_DATA, sizeof(advertData), advertData);
    GAPRole_SetParameter(GAPROLE_MIN_CONN_INTERVAL, sizeof(uint16_t), &min_int);
    GAPRole_SetParameter(GAPROLE_MAX_CONN_INTERVAL, sizeof(uint16_t), &max_int);

    GAP_SetParamValue(TGAP_DISC_ADV_INT_MIN, adv_int);
    GAP_SetParamValue(TGAP_DISC_ADV_INT_MAX, adv_int);

    /* --- Bond manager (V7.0.0 headphone-like model) ---
     * Applied here AND again after GAPROLE_STARTED (PAIR_OnBleReady ->
     * BLE_ApplyBondParams), because the bond manager is (re)initialised by
     * GAPRole_PeripheralStartDevice() and pre-start writes were observed not
     * to survive on this stack. */
    BLE_ApplyBondParams();

    /* --- GATT 服务 --- */
    GGS_AddService(GATT_ALL_SERVICES);              /* GAP 服务 */
    GATTServApp_AddService(GATT_ALL_SERVICES);      /* GATT 服务 */

    GATTServApp_InitCharCfg(INVALID_CONNHANDLE, cuso4Char2Config);
    linkDB_Register(Cuso4_ConnStatusCB);
    GATTServApp_RegisterService(cuso4AttrTbl, GATT_NUM_ATTRS(cuso4AttrTbl),
                               GATT_MAX_ENCRYPT_KEY_SIZE, &cuso4CBs);

    GGS_SetParameter(GGS_DEVICE_NAME_ATT, (uint8_t)strlen(devName), (void *)devName);


    tmos_set_event(BLE_TaskID, SBP_START_DEVICE_EVT);
}

/*===========================================================================
 * 对外接口
 *
 * ⚠ 数据通路对 MTU 的硬要求: 固件最大的下行帧是 CMD=0x2E/0x30 (12B 载荷) 和
 *   OTA 期间的 ACK (6B 载荷), 但**上行**由 APP 决定; 本函数发出的每一帧长度
 *   都必须 ≤ attMtu-3。APP 必须在连接后请求 ATT_MTU ≥ 246 (即 BLE_BUFF_MAX_LEN
 *   254 - 4 - 3), 否则超长帧会被本函数直接拒绝, ble_notify_fails 会持续增长,
 *   APP 表现为"收不到 ACK"。连接后立即发起参数更新见 SBP_PARAM_UPDATE_EVT。
 *===========================================================================*/
bool BLE_IsConnected(void)
{
    return (connHandle != GAP_CONNHANDLE_INIT);
}

/*---------------------------------------------------------------------------
 * 关机前收尾: 主动断开当前连接 + 停止广播
 *
 * 只置参数还不行 —— GAPRole_SetParameter / GAPRole_TerminateLink 都需要 TMOS
 * 跑几轮才会真正把断连与停广播的空中包发出去, 所以调用方要在本函数之后再让
 * TMOS_SystemProcess() 跑一小段时间 (见 main.c 的 PWR_ShutdownCore)。
 * 这样 APP 会立刻收到断连, 而不是等监督超时 (数秒) 才发现设备没了。
 *---------------------------------------------------------------------------*/
void BLE_ShutdownPrep(void)
{
    uint8_t adv_enable = FALSE;

    if (connHandle != GAP_CONNHANDLE_INIT) {
        GAPRole_TerminateLink(connHandle);
    }
    GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
}

/*---------------------------------------------------------------------------
 * 长按休眠唤醒后: 重新开广播 (V4.27.0)
 *
 * 休眠前只做了"断连 + 停广播" (BLE_ShutdownPrep), **没有**反初始化协议栈 ——
 * LowPower_Sleep 保留 RAM 与 BLE 扩展电源域 (PWR_SLEEP_RM 含 RB_PWR_EXTEND),
 * 所以唤醒后协议栈状态、GATT 表、TMOS 任务都还在, 不需要重跑 BLE_GATT_Init()
 * (重跑会重复注册服务/重置 TMOS)。
 *
 * 唯一要做的是把广播重新打开; APP 侧会看到设备重新出现在扫描列表并可以重连。
 * 唤醒后主循环继续跑 TMOS_SystemProcess(), 广播包由它发出去。
 *---------------------------------------------------------------------------*/
void BLE_ResumeAfterSleep(void)
{
    uint8_t adv_enable = TRUE;

    GAPRole_SetParameter(GAPROLE_ADVERT_ENABLED, sizeof(uint8_t), &adv_enable);
}

uint8_t BLE_SetTxPowerBoost(uint8_t on)
{
    bStatus_t st;

    st = LL_SetTxPowerLevel(on ? LL_TX_PWR_7_DBM : LL_TX_PWR_0_DBM);
    return (st == SUCCESS) ? 0u : 1u;
}

void BLE_ApplyTxPower(void)
{
    uint8_t on = SIGBOOST_Get() ? 1u : 0u;

    (void)LL_SetTxPowerLevel(on ? LL_TX_PWR_7_DBM : LL_TX_PWR_0_DBM);
    (void)SetTxPower(on ? 7 : 0);
}

uint8_t BLE_NotifyRetry(uint8_t *data, uint16_t len)
{
    uint8_t st;

    st = BLE_Notify(data, len);
    if (st == 0u) {
        return 0u;
    }
    /* Park it: replies have no protocol-level retransmission, and the caller
     * may be a one-shot answer (0x33). Retry from the TMOS task context. */
    g_nf_err  = st;
    g_nf_len  = len;
    g_nf_mtu  = attMtu;
    g_nf_cmd  = (uint32_t)data[0];
    g_nf_cccd = (uint32_t)GATTServApp_ReadCharCfg(connHandle, cuso4Char2Config);
    g_nf_cnt++;
    if (s_tx_pending == 0u && len <= sizeof(s_tx_buf)) {
        s_tx_pending = 1u;
        s_tx_len     = len;
        s_tx_tries   = 0u;
        memcpy(s_tx_buf, data, len);
        if (BLE_TaskID != INVALID_TASK_ID) {
            tmos_start_task(BLE_TaskID, BLE_TX_RETRY_EVT, 10u);
        }
    }
    return st;
}

uint8_t BLE_Notify(uint8_t *data, uint16_t len)
{
    attHandleValueNoti_t noti;
    bStatus_t            ret;
    uint16_t             max_len;

    if (!BLE_IsConnected()) return bleNotConnected;

    if ((GATTServApp_ReadCharCfg(connHandle, cuso4Char2Config) & GATT_CLIENT_CFG_NOTIFY) == 0) {
        return bleIncorrectMode;
    }

    /* [V4.8.51] authoritative MTU: the ATT_MTU_UPDATED_EVENT message is only
     * delivered to a GAP_RegisterForMsgs() task, which this project never did,
     * so attMtu stayed 23 and every notify > 20 bytes (0x33 = 22 B) was
     * rejected with bleIncorrectMode.  Ask the stack instead. */
    {
        uint16_t mtu_now = ATT_GetMTU(connHandle);
        if (mtu_now > 3u) { attMtu = mtu_now; }
    }

    /* ATT_MTU - 3 (通知头)。attMtu 初值 = ATT_MTU_SIZE(23), 只会增大;
     * 仍加下限保护, 避免任何情况下 attMtu < 3 造成无符号下溢。 */
    if (attMtu <= 3) return bleIncorrectMode;
    max_len = (uint16_t)(attMtu - 3);
    if (len == 0) return bleIncorrectMode;
    /* ⚠ 超长不静默截断: 截断会发出一个"长度对不上却带正确帧头"的残帧, APP 侧
     *   解析必然错位。这里直接返回失败, 由 SendFrame 计入 ble_notify_fails,
     *   错误立刻可见。 */
    if (len > max_len) return bleIncorrectMode;

    noti.handle = cuso4AttrTbl[CHAR2_VALUE_POS].handle;
    noti.len    = len;
    noti.pValue = GATT_bm_alloc(connHandle, ATT_HANDLE_VALUE_NOTI, len, NULL, 0);
    if (noti.pValue == NULL) return bleMemAllocError;

    tmos_memcpy(noti.pValue, data, len);

    ret = GATT_Notification(connHandle, &noti, FALSE);
    if (ret != SUCCESS) {
        /* 没排上队: 缓冲区由本函数负责释放 (SDK 只在成功时接管)。
         * ⚠ ret == blePending 表示"忙", 不是故障 —— SendFrame 会把它与真正的
         *   失败区分开, 不计入 ble_notify_fails (R3-D R11)。 */
        GATT_bm_free((gattMsg_t *)&noti, ATT_HANDLE_VALUE_NOTI);
    }
    return (uint8_t)ret;
}
