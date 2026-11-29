package com.fllab.cuso4.contract

/**
 * 跨进程数据的**纯校验**（宿主/ext 共用同一口径；不碰 Android API）。
 *
 * 设计原则：
 *  - 入站在 Binder 线程先 [validateXxx]，非法就拒绝/丢弃，不把脏数据带进主线程；
 *  - 校验只做**范围/形状**，不做业务判断（设备是否存在、是否连接由 host 执行器做）；
 *  - 返回 [ErrorCode]：`OK` 或具体的 `INVALID_ARGUMENT`；调用方把它转成 int 回包。
 *
 * @see ContractDefaults 对应的默认值
 */
object Validators {

    /** 一次 facts 里设备行上限（与 Contract.MAX_DEVICES 一致）。 */
    const val MAX_DEVICES: Int = Contract.MAX_DEVICES

    /** 文本参数上限（MAC/设备名）。 */
    const val MAX_TEXT_ARG: Int = Contract.MAX_TEXT_ARG

    // ── 设置 ─────────────────────────────────────────────────────────────────

    /** 校验设置范围/枚举；`settingsVersion` 允许 0。 */
    @JvmStatic
    fun validateSettings(settings: GlassesSettings?): ErrorCode {
        if (settings == null) return ErrorCode.INVALID_ARGUMENT
        if (settings.settingsVersion < 0) return ErrorCode.INVALID_ARGUMENT
        if (settings.glassesBrightness !in 0..100) return ErrorCode.INVALID_ARGUMENT
        if (!Contract.isValidCaptureMode(settings.captureMode)) return ErrorCode.INVALID_ARGUMENT
        if (settings.minBatteryPercent !in 0..100) return ErrorCode.INVALID_ARGUMENT
        if (settings.sleepIdleMs !in 1_000..600_000) return ErrorCode.INVALID_ARGUMENT
        if (settings.noticeDisplayMs !in 0..60_000) return ErrorCode.INVALID_ARGUMENT
        return ErrorCode.OK
    }

    /** 设置版本是否应覆盖当前版本（同版幂等，小版本丢弃）。 */
    @JvmStatic
    fun isNewerSettings(incomingVersion: Int, currentVersion: Int): Boolean =
        incomingVersion > currentVersion

    // ── 命令 ─────────────────────────────────────────────────────────────────

    /** 校验命令形状/参数范围；`SWITCH_DEVICE` 允许 index 或 textArg 二选一。 */
    @JvmStatic
    fun validateCommand(command: CommandRequest?): ErrorCode {
        if (command == null || command.requestId <= 0) return ErrorCode.INVALID_ARGUMENT
        if (!Contract.isValidCommand(command.kind)) return ErrorCode.INVALID_ARGUMENT
        if (command.textArg != null && command.textArg.length > MAX_TEXT_ARG) {
            return ErrorCode.INVALID_ARGUMENT
        }
        return when (command.kind) {
            Contract.COMMAND_SET_BRIGHTNESS ->
                if (command.arg0 in 0..100) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.COMMAND_BRIGHTNESS_UP,
            Contract.COMMAND_BRIGHTNESS_DOWN,
            -> if (command.arg0 in 1..50) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.COMMAND_SET_BACKLIGHT ->
                if (command.arg0 == 0 || command.arg0 == 1) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.COMMAND_SET_ROTATION ->
                if (command.arg0 == 0 || command.arg0 == 90 || command.arg0 == 180 || command.arg0 == 270) {
                    ErrorCode.OK
                } else {
                    ErrorCode.INVALID_ARGUMENT
                }

            Contract.COMMAND_SWITCH_DEVICE ->
                if (command.arg0 >= 1 || !command.textArg.isNullOrBlank()) ErrorCode.OK
                else ErrorCode.INVALID_ARGUMENT

            Contract.COMMAND_GENERATE ->
                if (command.arg0 == 0 || command.arg0 == 1) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.COMMAND_PAUSE,
            Contract.COMMAND_RESUME,
            Contract.COMMAND_SEND_LATEST,
            -> ErrorCode.OK

            else -> ErrorCode.INVALID_ARGUMENT
        }
    }

    // ── 语音意图 ──────────────────────────────────────────────────────────────

    /**
     * 校验意图形状。槽位值允许 -1（未给），业务层再决定是否可执行；
     * 这里只拒绝越界的显式值（例如亮度 200、角度 45）。
     */
    @JvmStatic
    fun validateVoiceIntent(intent: VoiceIntent?): ErrorCode {
        if (intent == null || intent.requestId <= 0) return ErrorCode.INVALID_ARGUMENT
        if (!Contract.isValidIntent(intent.intent)) return ErrorCode.INVALID_ARGUMENT
        if (intent.slots == null) return ErrorCode.INVALID_ARGUMENT
        if (intent.confidencePercent !in 0..100) return ErrorCode.INVALID_ARGUMENT
        if (intent.textLen < 0) return ErrorCode.INVALID_ARGUMENT
        if (intent.rawText != null && intent.rawText.length > Contract.MAX_RAW_TEXT) {
            return ErrorCode.INVALID_ARGUMENT
        }
        val slots = intent.slots
        return when (intent.intent) {
            Contract.INTENT_BRIGHTNESS_SET ->
                if (slots.number == -1 || slots.number in 0..100) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.INTENT_BRIGHTNESS_UP,
            Contract.INTENT_BRIGHTNESS_DOWN,
            -> if (slots.number == -1 || slots.number in 1..50) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            Contract.INTENT_ROTATION_SET ->
                if (slots.angle == -1 || slots.angle == 0 || slots.angle == 90 ||
                    slots.angle == 180 || slots.angle == 270
                ) {
                    ErrorCode.OK
                } else {
                    ErrorCode.INVALID_ARGUMENT
                }

            Contract.INTENT_SWITCH_DEVICE ->
                if (slots.deviceIndex == -1 || slots.deviceIndex >= 1) ErrorCode.OK
                else ErrorCode.INVALID_ARGUMENT

            Contract.INTENT_GENERATE ->
                if (slots.count == -1 || slots.count in 0..100) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT

            else -> ErrorCode.OK
        }
    }

    // ── 设备事实 ──────────────────────────────────────────────────────────────

    /** 校验单行设备事实。 */
    @JvmStatic
    fun validateDeviceRow(row: DeviceRow?): ErrorCode {
        if (row == null) return ErrorCode.INVALID_ARGUMENT
        if (row.index !in 1..MAX_DEVICES) return ErrorCode.INVALID_ARGUMENT
        if (!Contract.isValidDeviceState(row.state)) return ErrorCode.INVALID_ARGUMENT
        if (row.batteryPercent !in -1..100) return ErrorCode.INVALID_ARGUMENT
        return ErrorCode.OK
    }

    /** 校验整份设备事实：未知值、范围、数组上限、队列一致性。 */
    @JvmStatic
    fun validateDeviceFacts(facts: DeviceFacts?): ErrorCode {
        if (facts == null) return ErrorCode.INVALID_ARGUMENT
        if (facts.seq < 0 || facts.generatedAtMs < 0) return ErrorCode.INVALID_ARGUMENT
        if (facts.batteryPercent !in -1..100) return ErrorCode.INVALID_ARGUMENT
        if (facts.charging !in -1..1) return ErrorCode.INVALID_ARGUMENT
        if (facts.lowBattery != 0 && facts.lowBattery != 1) return ErrorCode.INVALID_ARGUMENT
        if (!facts.temperatureC.isNaN() && (facts.temperatureC < -40f || facts.temperatureC > 125f)) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (facts.playState !in 0..3) return ErrorCode.INVALID_ARGUMENT
        if (facts.brightnessPercent !in -1..100) return ErrorCode.INVALID_ARGUMENT
        if (facts.generatePercent !in 0..100) return ErrorCode.INVALID_ARGUMENT
        if (facts.transferPercent !in 0..100) return ErrorCode.INVALID_ARGUMENT
        if (facts.latestFileAgeSec < -1) return ErrorCode.INVALID_ARGUMENT
        if (facts.latestCu == null) return ErrorCode.INVALID_ARGUMENT
        if (facts.queueSize !in 0..Contract.MAX_QUEUE_ITEMS) return ErrorCode.INVALID_ARGUMENT
        if (facts.queueCapacity !in 0..Contract.MAX_QUEUE_ITEMS) return ErrorCode.INVALID_ARGUMENT
        if (facts.queueCapacity > 0 && facts.queueSize > facts.queueCapacity) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (facts.groupManagedCount < 0) return ErrorCode.INVALID_ARGUMENT
        val rows = facts.devices ?: return ErrorCode.INVALID_ARGUMENT
        if (rows.size > MAX_DEVICES) return ErrorCode.INVALID_ARGUMENT
        for (row in rows) {
            val code = validateDeviceRow(row)
            if (code != ErrorCode.OK) return code
        }
        return ErrorCode.OK
    }

    // ── 照片 ─────────────────────────────────────────────────────────────────

    /** 校验照片交接：fd 必须有；大小/尺寸/mime 在限制内。 */
    @JvmStatic
    fun validatePhotoHandoff(handoff: PhotoHandoff?): ErrorCode {
        if (handoff == null || handoff.fd == null) return ErrorCode.INVALID_ARGUMENT
        if (handoff.captureId <= 0) return ErrorCode.INVALID_ARGUMENT
        if (!Contract.isValidCaptureMode(handoff.mode)) return ErrorCode.INVALID_ARGUMENT
        if (handoff.sizeBytes < 0 || handoff.sizeBytes > Contract.MAX_PHOTO_BYTES) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (handoff.width < 0 || handoff.width > Contract.MAX_PHOTO_DIMENSION) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (handoff.height < 0 || handoff.height > Contract.MAX_PHOTO_DIMENSION) {
            return ErrorCode.INVALID_ARGUMENT
        }
        val mime = handoff.mime
        if (mime != null && mime.isNotEmpty() && !mime.startsWith("image/")) {
            return ErrorCode.INVALID_ARGUMENT
        }
        return ErrorCode.OK
    }

    // ── 协议/会话/传输/提示 ───────────────────────────────────────────────────

    /** 校验对端协议声明（不判断版本是否相等，交给 Contract.negotiate）。 */
    @JvmStatic
    fun validateProtocolInfo(info: ProtocolInfo?): ErrorCode {
        if (info == null) return ErrorCode.INVALID_ARGUMENT
        if (info.protocolVersion <= 0) return ErrorCode.INVALID_ARGUMENT
        if (info.role != Contract.ROLE_HOST && info.role != Contract.ROLE_EXT) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (info.versionCode < 0) return ErrorCode.INVALID_ARGUMENT
        if (info.minPeerVersionCode < 0 || info.maxPeerVersionCode < 0) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (info.maxPeerVersionCode > 0 && info.maxPeerVersionCode < info.minPeerVersionCode) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (info.packageName.isNullOrBlank()) return ErrorCode.INVALID_ARGUMENT
        return ErrorCode.OK
    }

    /** 校验会话状态枚举/范围。 */
    @JvmStatic
    fun validateSessionState(state: SessionState?): ErrorCode {
        if (state == null) return ErrorCode.INVALID_ARGUMENT
        if (state.phase !in Contract.SESSION_IDLE..Contract.SESSION_FAILED) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (state.blocker !in Contract.BLOCKER_NONE..Contract.BLOCKER_INTERNAL) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (state.listenState !in Contract.LISTEN_OFF..Contract.LISTEN_EXECUTING) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (state.captureMode != Contract.CAPTURE_MODE_SINGLE &&
            state.captureMode != Contract.CAPTURE_MODE_MULTI
        ) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (state.kwsHits < 0 || state.commands < 0 || state.intervalSec < 0) {
            return ErrorCode.INVALID_ARGUMENT
        }
        return ErrorCode.OK
    }

    /** 校验传输状态。 */
    @JvmStatic
    fun validateTransferState(state: TransferState?): ErrorCode {
        if (state == null) return ErrorCode.INVALID_ARGUMENT
        if (state.phase !in Contract.TRANSFER_IDLE..Contract.TRANSFER_FAILED) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (state.percent !in 0..100) return ErrorCode.INVALID_ARGUMENT
        return ErrorCode.OK
    }

    /** 校验 Notice：码已知、文本参数不超长、时长合理。 */
    @JvmStatic
    fun validateNotice(notice: Notice?): ErrorCode {
        if (notice == null) return ErrorCode.INVALID_ARGUMENT
        if (NoticeCode.fromCode(notice.code) == null) return ErrorCode.INVALID_ARGUMENT
        if (notice.textArg != null && notice.textArg.length > MAX_TEXT_ARG) {
            return ErrorCode.INVALID_ARGUMENT
        }
        if (notice.ttlMs !in 0..60_000) return ErrorCode.INVALID_ARGUMENT
        return ErrorCode.OK
    }

    /** 是否受理成功（便捷方法）。 */
    @JvmStatic
    fun isAccepted(accept: CommandAccept?): Boolean = accept != null && accept.accepted

    /** 把亮度夹到 0..100（host/ext 共用的纯函数；不做业务判断）。 */
    @JvmStatic
    fun clampBrightness(value: Int): Int = value.coerceIn(0, 100)
}
