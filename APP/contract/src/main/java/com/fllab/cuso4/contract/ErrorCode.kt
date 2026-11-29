package com.fllab.cuso4.contract

/**
 * 跨进程错误码/结果码的**唯一权威定义**（E0）。
 *
 * ## 为什么是 int 而不是 AIDL enum
 * AIDL 没有 enum；跨进程只传 `int`。本枚举是两端的**命名与语义表**，AIDL 字段一律是
 * `int code`，取值必须来自 [code]。新增码只能**追加**，禁止改号/复用（wire 兼容）。
 *
 * ## 分组
 *  - `0..16`   ：命令/分发结果码（与设计 §5.3 一一对应；`0=OK`，`13=TIMEOUT`）；
 *  - `100..108`：attach/协商失败码（拒绝建立 Binder 的理由）；
 *  - `109..119`：传输层/状态机/超时补充码（watchdog、死亡、限流等）。
 *
 * 照片结果码不在本枚举：`PhotoResult.code` 用 [PhotoResultCode]（另一套 0..9 语义）。
 * Notice 码用 [NoticeCode]（1..20，ext 映射文案）。
 *
 * @see Contract 版本/能力/超时常量
 * @see IGlassesHost attach/executeCommand 的失败语义
 * @see _audit/CONTRACT_AIDL_说明.md “错误码”一节
 */
enum class ErrorCode(
    val code: Int,
    /** 是否值得原样重试（仍受速率/幂等约束）。 */
    val retryable: Boolean = false,
) {
    /** 成功。命令结果/attach 成功都用它。 */
    OK(0),

    // ── 命令/分发结果（设计 §5.3） ────────────────────────────────────────
    /** 未连接 CUSO4 设备。 */
    NOT_CONNECTED(1),
    /** 设备忙（正在生成/本地操作）。 */
    DEVICE_BUSY(2, retryable = true),
    /** 文件传输/OTA 中，命令或拍照被拒。 */
    TRANSFERRING(3, retryable = true),
    /** 组远控占用。 */
    REMOTE_BUSY(4, retryable = true),
    /** 参数非法（范围/长度/枚举/槽位）。 */
    INVALID_ARGUMENT(5),
    /** 业务上不允许（例如切换开关关闭）。 */
    NOT_ALLOWED(6),
    /** 没有可分发的最新 `.cu`。 */
    NO_LATEST_CU(7),
    /** `.cu` 校验失败/损坏。 */
    FILE_CORRUPT(8),
    /** 文件超过设备容量/单包上限。 */
    FILE_TOO_LARGE(9),
    /** 低电，拒绝执行。 */
    LOW_BATTERY(10),
    /** 擦除失败。 */
    ERASE_FAILED(11, retryable = true),
    /** 传输失败。 */
    TRANSFER_FAILED(12, retryable = true),
    /** 超时（命令执行/跨进程等待共用；具体超时见 [Contract]）。 */
    TIMEOUT(13, retryable = true),
    /** 过温保护。 */
    OVER_TEMPERATURE(14, retryable = true),
    /** 尚未就绪（会话/队列/生成器）。 */
    NOT_READY(15, retryable = true),
    /** 未分类内部错误。 */
    INTERNAL(16, retryable = true),

    // ── attach / 版本与能力协商（设计 §3.4、§6.1） ─────────────────────────
    /** 协议版本不等（V1 不做 N-1 兼容）。 */
    PROTOCOL_MISMATCH(100),
    /** ext versionCode 低于 host 下限。 */
    EXT_TOO_OLD(101),
    /** ext versionCode 高于 host 上限（上限为 0 时不会出现）。 */
    EXT_TOO_NEW(102),
    /** ext 判定 host 过旧（通常由 ext 本地策略产生）。 */
    HOST_TOO_OLD(103),
    /** 必需能力位缺失；`AttachResult.missingCaps` 给出位图。 */
    CAPABILITY_MISSING(104),
    /** 调用方 uid/包名/签名不在白名单。 */
    CALLER_REJECTED(105),
    /** host 侧签名 pin/证书校验失败。 */
    SIGNATURE_MISMATCH(106),
    /** 桩实现/构建未启用该能力。 */
    NOT_IMPLEMENTED(107),
    /** 已有一个 attach/session 在处理。 */
    BUSY(108, retryable = true),

    // ── 传输层/状态机补充 ───────────────────────────────────────────────────
    /** 命令/请求超过限流（5 次/s）。 */
    RATE_LIMITED(109, retryable = true),
    /** 对端 Binder 已死亡（DeathRecipient/DeadObjectException）。 */
    BINDER_DEAD(110, retryable = true),
    /** 远端抛了未映射的 RemoteException。 */
    REMOTE_EXCEPTION(111, retryable = true),
    /** 尚未 attach（ext 侧调用前检查 attached）。 */
    NOT_ATTACHED(112, retryable = true),
    /** facts 序号过期，接收方应丢弃。 */
    STALE_SEQ(113),
    /** requestId 重复；按幂等忽略，不再执行。 */
    DUPLICATE_REQUEST(114),
    /** host 失联（ext 15 s 无心跳）。 */
    HOST_LOST(115, retryable = true),
    /** ext 进程丢失。 */
    EXT_LOST(116, retryable = true),
    /** ext ping 连续失败（卡死）。 */
    EXT_UNRESPONSIVE(117, retryable = true),
    /** 状态机不允许当前操作。 */
    INVALID_STATE(118),
    /** 未知码（只用于解析，不应主动发送）。 */
    UNKNOWN(119);

    /** 是否 attach 阶段的拒绝码（决定 host 卡片文案/是否重试）。 */
    val isAttachError: Boolean
        get() = code in 100..108

    /** 是否协议/版本/能力类错误（不可原样重试，需升级/修复）。 */
    val isNegotiationError: Boolean
        get() = code in 100..106

    /** 是否是命令结果码（0..16）；传输层码不要放进 `CommandResult`。 */
    val isCommandResult: Boolean
        get() = code in 0..16

    companion object {
        private val BY_CODE: Map<Int, ErrorCode> = entries.associateBy { it.code }

        /**
         * 解析线上下发的 int。
         *
         * 未知码返回 [UNKNOWN]（**不是 null**）：调用方仍需记录原始 int 以便诊断，
         * 但不要显示数字（`UI_COPY` 规范）。
         */
        @JvmStatic
        fun fromCode(code: Int): ErrorCode = BY_CODE[code] ?: UNKNOWN

        /** 是否是可识别的码（用于“未知码”分支）。 */
        @JvmStatic
        fun isKnown(code: Int): Boolean = BY_CODE.containsKey(code)

        /** 把 [ErrorCode] 映射成可跨进程的 int。 */
        @JvmStatic
        fun toCode(error: ErrorCode): Int = error.code

        /** 诊断/日志用的稳定符号（不是用户文案）。 */
        @JvmStatic
        fun symbolOf(code: Int): String = fromCode(code).name
    }
}
