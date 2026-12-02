package com.fllab.cuso4.contract

/**
 * 眼镜扩展 APK（host/ext 两个独立 APK）跨进程契约的**版本、能力、命令、状态、
 * 超时与上限**常量（E0）。
 *
 * ## 权威来源
 *  - 设计：`_audit/DESIGN_眼镜扩展APK_V1.md` §3（`:contract`）、§4（AIDL）、§5（数据模型）、
 *    §6.3（死亡/重连）、§17（测试）。
 *  - 落地说明：`_audit/CONTRACT_AIDL_说明.md`。
 *
 * ## 一致性约定（必须两端同版）
 *  1. [PROTOCOL_VERSION] 必须**相等**；V1 不做 N-1 兼容。协议不符返回
 *     [ErrorCode.PROTOCOL_MISMATCH]，不建立业务调用。
 *  2. 能力位是**各自声明自己会什么**：ext 用 `EXT_*`，host 用 `HOST_*`；不是“双方都置同一位”。
 *     必需能力见 [REQUIRED_EXT_CAPS]/[REQUIRED_HOST_CAPS]，缺失返回
 *     [ErrorCode.CAPABILITY_MISSING]；可选能力缺失只降级（如无 KWS ⇒ `listenEnabled=false`）。
 *  3. AIDL parcelable **字段顺序即 wire 顺序**：只能末尾追加；删除/改序/改类型必须提
 *     [PROTOCOL_VERSION]，并保持旧类可编译（本模块不保留 N-1，由版本门拒绝）。
 *  4. `requestId` 由 ext 分配、host 原样回传；host 保留最近 [REQUEST_ID_HISTORY] 个已处理 id，
 *     重复请求返回/记录 [ErrorCode.DUPLICATE_REQUEST]，不重复执行。
 *  5. 所有入站 Binder 方法默认在 **Binder 线程池**；实现必须 `post` 到主线程再碰 UI/SDK，
 *     同步方法只做内存操作（见文档“线程模型”）。推送类方法一律 `oneway`。
 *
 * @see IGlassesHost
 * @see IGlassesExt
 * @see IGlassesHostCallback
 * @see IGlassesExtCallback
 * @see ErrorCode
 */
object Contract {

    // ── 身份与协议 ────────────────────────────────────────────────────────────

    /** 当前协议版本；host/ext 必须相等。E2 会话上收后为 2。 */
    const val PROTOCOL_VERSION: Int = 2

    /** ext 的 applicationId（独立签名，不与 host 共用 uid）。 */
    const val EXT_PACKAGE: String = "com.fllab.cuso4_ext"

    /** host 的 applicationId。 */
    const val HOST_PACKAGE: String = "com.fllab.cuso4_linker"

    /** host 导出 ExtHostService 的自定义 normal 权限（仍需每个 Binder 入口复验 uid/包/签名）。 */
    const val HOST_PERMISSION: String = "com.fllab.cuso4_linker.permission.BIND_EXT_HOST"

    /** ExtHostService 的显式 action（ext 绑定用）。 */
    const val HOST_SERVICE_ACTION: String = "com.fllab.cuso4_linker.action.EXT_HOST"

    /** ext FGS 的显式 action（host 经 Gateway 启停 ext 用；E1 落地）。 */
    const val EXT_SERVICE_ACTION: String = "com.fllab.cuso4_ext.action.EXT_SERVICE"

    /** E2：host 拉起 ext 的授权/权限/状态引导 Activity。 */
    const val EXT_SETUP_ACTION: String = "com.fllab.cuso4_ext.action.SETUP"
    const val EXTRA_SETUP_MODE: String = "setup_mode"
    const val SETUP_MODE_AUTH: Int = 1
    const val SETUP_MODE_PERMISSIONS: Int = 2
    const val SETUP_MODE_STATUS: Int = 3

    /** E2：COMMAND_GENERATE 的 arg0 语义。 */
    const val GENERATE_SINGLE: Int = 0
    const val GENERATE_MULTI: Int = 1

    /** E2：IGlassesExtCallback.onVoiceEvent 的 kind。 */
    const val VOICE_EVENT_WAKE: Int = 0
    const val VOICE_EVENT_COMMAND: Int = 1
    const val VOICE_EVENT_FAILED: Int = 2
    const val VOICE_EVENT_STATUS: Int = 3

    /** [ProtocolInfo.role]：host 进程。 */
    const val ROLE_HOST: Int = 1

    /** [ProtocolInfo.role]：ext 进程。 */
    const val ROLE_EXT: Int = 2

    /** host 接受的 ext 最低 versionCode（E2 起 10 = ext 2.0.0）。 */
    const val MIN_EXT_VERSION_CODE: Int = 10

    /** host 接受的 ext 最高 versionCode；0 = 不设上限。 */
    const val MAX_EXT_VERSION_CODE: Int = 0

    // ── 能力位：ext 侧（bits 0..7） ──────────────────────────────────────────

    /** ext 能渲染 6+1 屏。 */
    const val EXT_SCREEN: Int = 1 shl 0

    /** ext 能拍照并交回照片。 */
    const val EXT_PHOTO: Int = 1 shl 1

    /** ext 有 KWS 唤醒。 */
    const val EXT_KWS: Int = 1 shl 2

    /** ext 有 ASR。 */
    const val EXT_ASR: Int = 1 shl 3

    /** ext 有 NLU（意图解析）。 */
    const val EXT_NLU: Int = 1 shl 4

    /** ext 支持熄屏/自动熄屏。 */
    const val EXT_SLEEP: Int = 1 shl 5

    /** ext 支持常听/保活引导。 */
    const val EXT_KEEPALIVE: Int = 1 shl 6

    /** ext 能力全集。 */
    const val EXT_ALL: Int = EXT_SCREEN or EXT_PHOTO or EXT_KWS or EXT_ASR or EXT_NLU or
        EXT_SLEEP or EXT_KEEPALIVE

    /** ext 必须能力：没有这三项就无法提供最低可用的眼镜体验。 */
    const val REQUIRED_EXT_CAPS: Int = EXT_SCREEN or EXT_PHOTO or EXT_NLU

    // ── 能力位：host 侧（bits 8..15） ────────────────────────────────────────

    /** host 能执行设备命令。 */
    const val HOST_COMMANDS: Int = 1 shl 8

    /** host 能分发最新 `.cu`。 */
    const val HOST_DISPATCH: Int = 1 shl 9

    /** host 能提供最新 `.cu` 元数据。 */
    const val HOST_LATEST_CU: Int = 1 shl 10

    /** host 有组管理事实。 */
    const val HOST_GROUP: Int = 1 shl 11

    /** host 支持多张队列生成。 */
    const val HOST_MULTI_QUEUE: Int = 1 shl 12

    /** host 支持单张直生。 */
    const val HOST_SINGLE_GEN: Int = 1 shl 13

    /** host 能力全集。 */
    const val HOST_ALL: Int = HOST_COMMANDS or HOST_DISPATCH or HOST_LATEST_CU or HOST_GROUP or
        HOST_MULTI_QUEUE or HOST_SINGLE_GEN

    /** host 必须能力：命令 + 最新 `.cu` 元数据。 */
    const val REQUIRED_HOST_CAPS: Int = HOST_COMMANDS or HOST_LATEST_CU

    /** 已知能力位并集（校验/日志用）。 */
    const val KNOWN_CAPS: Int = EXT_ALL or HOST_ALL

    // ── 命令码：[CommandRequest.kind] ────────────────────────────────────────

    const val COMMAND_SET_BRIGHTNESS: Int = 1
    const val COMMAND_BRIGHTNESS_UP: Int = 2
    const val COMMAND_BRIGHTNESS_DOWN: Int = 3
    const val COMMAND_SET_BACKLIGHT: Int = 4
    const val COMMAND_SET_ROTATION: Int = 5
    const val COMMAND_PAUSE: Int = 6
    const val COMMAND_RESUME: Int = 7
    const val COMMAND_SWITCH_DEVICE: Int = 8
    const val COMMAND_GENERATE: Int = 9
    const val COMMAND_SEND_LATEST: Int = 10

    // ── 意图码：[VoiceIntent.intent]（ext 本地解析，host 只做槽位校验/执行） ──

    const val INTENT_BRIGHTNESS_SET: Int = 1
    const val INTENT_BRIGHTNESS_UP: Int = 2
    const val INTENT_BRIGHTNESS_DOWN: Int = 3
    const val INTENT_BACKLIGHT_ON: Int = 4
    const val INTENT_BACKLIGHT_OFF: Int = 5
    const val INTENT_ROTATION_SET: Int = 6
    const val INTENT_PAUSE: Int = 7
    const val INTENT_RESUME: Int = 8
    const val INTENT_SWITCH_DEVICE: Int = 9
    const val INTENT_TAKE_PHOTO: Int = 10
    const val INTENT_GENERATE: Int = 11
    const val INTENT_SEND_LATEST: Int = 12
    const val INTENT_SLEEP: Int = 13
    const val INTENT_WAKE: Int = 14
    const val INTENT_STATUS: Int = 15
    const val INTENT_UNKNOWN: Int = 16

    // ── 设备行/播放/来源/设置枚举 ─────────────────────────────────────────────

    /** [DeviceRow.state] 合法范围 S1..S6（具体含义由 host `DeviceStates.resolve` 决定）。 */
    const val DEVICE_STATE_MIN: Int = 1
    const val DEVICE_STATE_MAX: Int = 6

    /** [DeviceFacts.playState]：0 未知 / 1 待机 / 2 播放 / 3 暂停。 */
    const val PLAY_UNKNOWN: Int = 0
    const val PLAY_IDLE: Int = 1
    const val PLAY_PLAYING: Int = 2
    const val PLAY_PAUSED: Int = 3

    /** [DeviceFacts.charging]：-1 未知 / 0 未充电 / 1 充电中。 */
    const val CHARGING_UNKNOWN: Int = -1
    const val CHARGING_OFF: Int = 0
    const val CHARGING_ON: Int = 1

    /** 未知的数值字段统一用 -1（温度未知用 NaN）。 */
    const val UNKNOWN_VALUE: Int = -1

    /** [CuMeta.source]。 */
    const val CU_SOURCE_GLASSES_SINGLE: Int = 0
    const val CU_SOURCE_PHONE_QUEUE: Int = 1
    const val CU_SOURCE_FALLBACK_SCAN: Int = 2

    /** [GlassesSettings.captureMode]：0 单张 / 1 多张。 */
    const val CAPTURE_MODE_SINGLE: Int = 0
    const val CAPTURE_MODE_MULTI: Int = 1

    /** [TransferState.phase]。 */
    const val TRANSFER_IDLE: Int = 0
    const val TRANSFER_PREPARING: Int = 1
    const val TRANSFER_TRANSFERRING: Int = 2
    const val TRANSFER_DONE: Int = 3
    const val TRANSFER_FAILED: Int = 4

    /** [SessionState.phase]。 */
    const val SESSION_IDLE: Int = 1
    const val SESSION_AUTH_REQUIRED: Int = 2
    const val SESSION_CONNECTING: Int = 3
    const val SESSION_STARTED: Int = 4
    const val SESSION_PAUSED: Int = 5
    const val SESSION_TERMINATING: Int = 6
    const val SESSION_FAILED: Int = 7

    /** [SessionState.pausedReason]：0 无 / 1 AI 占用 / 2 蓝牙断开。 */
    const val PAUSED_REASON_NONE: Int = 0
    const val PAUSED_REASON_AI_ASSIST: Int = 1
    const val PAUSED_REASON_BT_DISCONNECTED: Int = 2

    /** [SessionState.blocker]：0 = 无阻塞。 */
    const val BLOCKER_NONE: Int = 0
    const val BLOCKER_AI_APP_MISSING: Int = 1
    const val BLOCKER_AI_APP_OUTDATED: Int = 2
    const val BLOCKER_BT_PERMISSION: Int = 3
    const val BLOCKER_BT_OFF: Int = 4
    const val BLOCKER_AUTH_DENIED: Int = 5
    const val BLOCKER_AI_APP_NOT_CONNECTED: Int = 6
    const val BLOCKER_LINK_LOST: Int = 7
    const val BLOCKER_MODEL_NOT_READY: Int = 8
    const val BLOCKER_MODEL_FAILED: Int = 9
    const val BLOCKER_PERMISSION_NOTIFICATION: Int = 10
    const val BLOCKER_PERMISSION_BATTERY: Int = 11
    const val BLOCKER_HOST_LOST: Int = 12
    const val BLOCKER_PROTOCOL: Int = 13
    const val BLOCKER_INTERNAL: Int = 14

    /** [SessionState.listenState]：0 关闭 / 1 KWS 监听 / 2 ASR 采音 / 3 执行中。 */
    const val LISTEN_OFF: Int = 0
    const val LISTEN_KWS: Int = 1
    const val LISTEN_ASR: Int = 2
    const val LISTEN_EXECUTING: Int = 3

    /** [SessionState.closeReason]。 */
    const val CLOSE_USER_DISABLE: Int = 1
    const val CLOSE_HOST_EXIT: Int = 2
    const val CLOSE_PROTOCOL: Int = 3
    const val CLOSE_LOW_STORAGE: Int = 4
    const val CLOSE_UPDATE: Int = 5

    // ── 超时（毫秒，设计 §4.4） ──────────────────────────────────────────────

    const val TIMEOUT_DETACH_MS: Long = 1_000
    const val TIMEOUT_PING_MS: Long = 2_000
    const val TIMEOUT_FACTS_MS: Long = 2_000
    const val TIMEOUT_ACCEPT_MS: Long = 2_000
    const val TIMEOUT_ATTACH_MS: Long = 3_000
    const val TIMEOUT_COMMAND_HW_MS: Long = 5_000
    const val TIMEOUT_COMMAND_SWITCH_MS: Long = 15_000
    const val TIMEOUT_COMMAND_GENERATE_MS: Long = 600_000
    const val TIMEOUT_COMMAND_SEND_MS: Long = 1_500_000

    /** host ping ext 的间隔（设计 §6.3）。 */
    const val WATCHDOG_INTERVAL_MS: Long = 15_000

    /** ext 15 s 无 host 心跳视为失联。 */
    const val HEARTBEAT_TIMEOUT_MS: Long = 15_000

    // ── 频率/容量/尺寸上限（设计 §5.5、§4.4） ───────────────────────────────

    /** 设备行上限；超出截断并记 host 日志。 */
    const val MAX_DEVICES: Int = 32

    /** `textArg`/设备名/MAC 的最大字符数。 */
    const val MAX_TEXT_ARG: Int = 64

    /** [VoiceIntent.rawText] 最大字符数；正式链路必须为 null/空（见类注释）。 */
    const val MAX_RAW_TEXT: Int = 64

    /** 单张照片 fd 上限 4 MiB。 */
    const val MAX_PHOTO_BYTES: Long = 4L * 1024 * 1024

    /** 照片最大边。 */
    const val MAX_PHOTO_DIMENSION: Int = 4000

    /** 队列条目的合理上限（事实/校验用，不是设备容量）。 */
    const val MAX_QUEUE_ITEMS: Int = 4096

    /** 命令频率上限（host 限流）。 */
    const val MAX_COMMANDS_PER_SECOND: Int = 5

    /** 照片最小间隔（1 张 / 1.2 s）。 */
    const val MIN_PHOTO_INTERVAL_MS: Long = 1_200

    /** 单个 facts 事务的建议上限（设计 R7）。 */
    const val MAX_FACTS_BYTES: Int = 4 * 1024

    /** host 保留的已处理 requestId 数量。 */
    const val REQUEST_ID_HISTORY: Int = 64

    /** 同时在途的 requestId 上限。 */
    const val MAX_PENDING_REQUESTS: Int = 64

    // ── 纯函数 ───────────────────────────────────────────────────────────────

    /** 判断位图 [caps] 是否包含 [cap]（[cap] 只允许单 bit）。 */
    @JvmStatic
    fun hasCap(caps: Int, cap: Int): Boolean = (caps and cap) == cap

    /** 返回 [required] 中 [available] 缺失的位（只保留 known 位）。 */
    @JvmStatic
    fun missingCaps(available: Int, required: Int): Int = required and available.inv()

    /** 角色对应的必需能力位；非法角色返回 0。 */
    @JvmStatic
    fun requiredCapsFor(role: Int): Int = when (role) {
        ROLE_HOST -> REQUIRED_HOST_CAPS
        ROLE_EXT -> REQUIRED_EXT_CAPS
        else -> 0
    }

    /** [CommandRequest.kind] 是否已定义。 */
    @JvmStatic
    fun isValidCommand(kind: Int): Boolean = kind in COMMAND_SET_BRIGHTNESS..COMMAND_SEND_LATEST

    /** [VoiceIntent.intent] 是否已定义。 */
    @JvmStatic
    fun isValidIntent(intent: Int): Boolean = intent in INTENT_BRIGHTNESS_SET..INTENT_UNKNOWN

    /** 是否 ext 本地执行的意图（拍照/熄屏/亮屏不跨进程执行）。 */
    @JvmStatic
    fun isLocalIntent(intent: Int): Boolean =
        intent == INTENT_TAKE_PHOTO || intent == INTENT_SLEEP || intent == INTENT_WAKE

    /** [DeviceRow.state] 是否在 S1..S6。 */
    @JvmStatic
    fun isValidDeviceState(state: Int): Boolean = state in DEVICE_STATE_MIN..DEVICE_STATE_MAX

    /** 拍照模式是否合法。 */
    @JvmStatic
    fun isValidCaptureMode(mode: Int): Boolean = mode == CAPTURE_MODE_SINGLE || mode == CAPTURE_MODE_MULTI

    /** 命令的完成等待上限（`CommandAccept` 之后的结果）；未知命令用硬件超时。 */
    @JvmStatic
    fun commandTimeoutMs(kind: Int): Long = when (kind) {
        COMMAND_GENERATE -> TIMEOUT_COMMAND_GENERATE_MS
        COMMAND_SEND_LATEST -> TIMEOUT_COMMAND_SEND_MS
        COMMAND_SWITCH_DEVICE -> TIMEOUT_COMMAND_SWITCH_MS
        else -> TIMEOUT_COMMAND_HW_MS
    }

    /**
     * 版本/能力协商（host 侧 attach 或 ext 侧预检共用）。
     *
     * 规则（设计 §3.3/§3.4）：
     *  1. 角色必须匹配：host 传 [ROLE_HOST]、ext 传 [ROLE_EXT]，否则 [ErrorCode.INVALID_ARGUMENT]；
     *  2. 双方 [ProtocolInfo.protocolVersion] 必须都等于 [PROTOCOL_VERSION]，否则
     *     [ErrorCode.PROTOCOL_MISMATCH]；
     *  3. ext 版本号必须在 `[minExtVersionCode, maxExtVersionCode]`（max=0 无上限）；
     *     调用方未显式给区间时，使用 host 自己声明的 `minPeerVersionCode`/`maxPeerVersionCode`（attach 时 host 权威）；
     *  4. 必需能力缺失返回 [ErrorCode.CAPABILITY_MISSING] 并在 `missingCaps` 给位图；
     *  5. 成功时 `negotiatedCaps` = 双方声明的已知能力并集（可选能力由此判断降级）。
     *
     * 注意：调用方只应把 **对方声明的能力** 放进它的 `ProtocolInfo.caps`；本方法不会
     * 因为 ext 冒充 host 位而放行（必需位按角色分别检查，未知位被忽略）。
     */
    @JvmStatic
    fun negotiate(
        host: ProtocolInfo?,
        ext: ProtocolInfo?,
        minExtVersionCode: Int? = null,
        maxExtVersionCode: Int? = null,
    ): Negotiation {
        if (host == null || ext == null) {
            return Negotiation(ErrorCode.INVALID_ARGUMENT, 0, 0)
        }
        if (host.role != ROLE_HOST || ext.role != ROLE_EXT) {
            return Negotiation(ErrorCode.INVALID_ARGUMENT, 0, 0)
        }
        if (host.protocolVersion != PROTOCOL_VERSION || ext.protocolVersion != PROTOCOL_VERSION) {
            return Negotiation(ErrorCode.PROTOCOL_MISMATCH, 0, 0)
        }
        // 未显式给区间时，用 host 自己声明的 min/max（attach 时 host 权威）。
        val minExt = minExtVersionCode ?: host.minPeerVersionCode
        val maxExt = maxExtVersionCode ?: host.maxPeerVersionCode
        if (ext.versionCode < minExt) {
            return Negotiation(ErrorCode.EXT_TOO_OLD, 0, 0)
        }
        if (maxExt > 0 && ext.versionCode > maxExt) {
            return Negotiation(ErrorCode.EXT_TOO_NEW, 0, 0)
        }

        val negotiated = (host.caps and HOST_ALL) or (ext.caps and EXT_ALL)
        val missing = missingCaps(ext.caps, REQUIRED_EXT_CAPS) or
            missingCaps(host.caps, REQUIRED_HOST_CAPS)
        if (missing != 0) {
            return Negotiation(ErrorCode.CAPABILITY_MISSING, negotiated, missing)
        }
        return Negotiation(ErrorCode.OK, negotiated, 0)
    }
}

/**
 * [Contract.negotiate] 的返回值。
 *
 * @property code 协商结果；[ErrorCode.OK] 才可进入业务调用
 * @property negotiatedCaps 双方声明的已知能力并集（可选能力据此降级）
 * @property missingCaps [ErrorCode.CAPABILITY_MISSING] 时缺失的必需位
 */
data class Negotiation(
    val code: ErrorCode,
    val negotiatedCaps: Int,
    val missingCaps: Int,
) {
    val ok: Boolean
        get() = code == ErrorCode.OK

    /** 可选能力（ext 侧）是否可用，例如 KWS。 */
    fun supports(cap: Int): Boolean = Contract.hasCap(negotiatedCaps, cap)
}
