package com.fllab.cuso4.contract

/**
 * 契约对象的**安全默认值/空快照**工厂（E0）。
 *
 * 用途：
 *  - 桩实现返回“空但字段完整”的对象（不返回 null，不崩溃）；
 *  - 测试构造最小合法输入；
 *  - E1 两端先按本文件对齐默认值，避免“谁少写一个字段”导致显示错误。
 *
 * 注意：AIDL structured parcelable 由 AGP 生成 Java 类，**没有 Kotlin 伴生对象**，
 * 所以默认值/工厂集中在这里，而不是挂在数据类上。
 *
 * @see Validators 对应的范围校验
 */
object ContractDefaults {

    /** 构造 [ProtocolInfo] 并填好协议版本。 */
    @JvmStatic
    fun protocolInfo(
        role: Int,
        versionCode: Int,
        versionName: String?,
        caps: Int,
        packageName: String?,
        minPeerVersionCode: Int = 0,
        maxPeerVersionCode: Int = 0,
    ): ProtocolInfo = ProtocolInfo().apply {
        protocolVersion = Contract.PROTOCOL_VERSION
        this.role = role
        this.versionCode = versionCode
        this.versionName = versionName
        this.caps = caps
        this.packageName = packageName
        this.minPeerVersionCode = minPeerVersionCode
        this.maxPeerVersionCode = maxPeerVersionCode
    }

    /** host 侧声明：host 能力 + 接受 ext 的版本区间。 */
    @JvmStatic
    fun hostProtocolInfo(
        versionCode: Int = 0,
        versionName: String? = "host",
        caps: Int = Contract.REQUIRED_HOST_CAPS,
        minExtVersionCode: Int = Contract.MIN_EXT_VERSION_CODE,
        maxExtVersionCode: Int = Contract.MAX_EXT_VERSION_CODE,
    ): ProtocolInfo = protocolInfo(
        role = Contract.ROLE_HOST,
        versionCode = versionCode,
        versionName = versionName,
        caps = caps,
        packageName = Contract.HOST_PACKAGE,
        minPeerVersionCode = minExtVersionCode,
        maxPeerVersionCode = maxExtVersionCode,
    )

    /** ext 侧声明：ext 能力。 */
    @JvmStatic
    fun extProtocolInfo(
        versionCode: Int = Contract.MIN_EXT_VERSION_CODE,
        versionName: String? = "ext",
        caps: Int = Contract.REQUIRED_EXT_CAPS,
    ): ProtocolInfo = protocolInfo(
        role = Contract.ROLE_EXT,
        versionCode = versionCode,
        versionName = versionName,
        caps = caps,
        packageName = Contract.EXT_PACKAGE,
    )

    /** 设置默认值（与设计 §4.5 一致：autoGen/autoSend/autoSleep/listenEnabled=true）。 */
    @JvmStatic
    fun settings(): GlassesSettings = GlassesSettings().apply {
        settingsVersion = 0
        autoGen = true
        autoSend = true
        autoSleep = true
        listenEnabled = true
        allowGlassesSwitch = false
        captureMode = Contract.CAPTURE_MODE_SINGLE
        glassesBrightness = 50
        devMode = false
        minBatteryPercent = 10
        sleepIdleMs = 10_000
        noticeDisplayMs = 10_000
    }

    /** 空设备行（index=0 表示占位，校验会拒绝；测试按需改）。 */
    @JvmStatic
    fun deviceRow(index: Int = 1): DeviceRow = DeviceRow().apply {
        this.index = index
        mac = null
        name = null
        sn = null
        state = Contract.DEVICE_STATE_MIN
        connected = false
        batteryPercent = Contract.UNKNOWN_VALUE
        groupManaged = false
        remoteExecuting = false
    }

    /** 空 `CuMeta`：present=false、path=""（跨进程安全约定）。 */
    @JvmStatic
    fun emptyCuMeta(): CuMeta = CuMeta().apply {
        present = false
        displayName = null
        path = ""
        sizeBytes = 0L
        updatedAtMs = 0L
        records = 0
        durationMs = 0L
        valid = false
        source = Contract.CU_SOURCE_GLASSES_SINGLE
        generator = null
        errorCode = ErrorCode.OK.code
    }

    /** 空 facts：未知值 -1 / 温度 NaN / 空数组；可直接展示“未连接”。 */
    @JvmStatic
    fun emptyDeviceFacts(): DeviceFacts = DeviceFacts().apply {
        seq = 0L
        generatedAtMs = 0L
        connected = false
        currentName = null
        currentMac = null
        batteryPercent = Contract.UNKNOWN_VALUE
        charging = Contract.CHARGING_UNKNOWN
        lowBattery = 0
        temperatureC = Float.NaN
        playState = Contract.PLAY_UNKNOWN
        brightnessPercent = Contract.UNKNOWN_VALUE
        generating = false
        generatePercent = 0
        generated = false
        transferring = false
        transferPercent = 0
        sent = false
        latestFileAgeSec = Contract.UNKNOWN_VALUE
        latestCu = emptyCuMeta()
        queueSize = 0
        queueCapacity = 0
        queueBlocked = false
        queuePortAvailable = false
        groupManagedCount = 0
        devices = emptyArray()
    }

    /** 空槽位：全部 -1/false。 */
    @JvmStatic
    fun emptyVoiceSlots(): VoiceSlots = VoiceSlots().apply {
        number = Contract.UNKNOWN_VALUE
        deviceKind = Contract.UNKNOWN_VALUE
        deviceIndex = Contract.UNKNOWN_VALUE
        deviceName = null
        targetKind = Contract.UNKNOWN_VALUE
        angle = Contract.UNKNOWN_VALUE
        count = Contract.UNKNOWN_VALUE
        explicitDevice = false
        explicitTarget = false
    }

    /** 空意图：intent=UNKNOWN；rawText=null（隐私约定）。 */
    @JvmStatic
    fun voiceIntent(
        requestId: Int = 1,
        intent: Int = Contract.INTENT_UNKNOWN,
        slots: VoiceSlots = emptyVoiceSlots(),
        confidencePercent: Int = 100,
        createdAtMs: Long = 0L,
    ): VoiceIntent = VoiceIntent().apply {
        this.requestId = requestId
        this.intent = intent
        this.slots = slots
        this.confidencePercent = confidencePercent
        textLen = 0
        rawText = null
        this.createdAtMs = createdAtMs
    }

    /** 空照片交接（fd=null；host 应拒绝并释放）。 */
    @JvmStatic
    fun photoHandoff(
        captureId: Int = 1,
        mode: Int = Contract.CAPTURE_MODE_SINGLE,
        sizeBytes: Long = 0L,
        mime: String? = "image/jpeg",
    ): PhotoHandoff = PhotoHandoff().apply {
        this.captureId = captureId
        this.mode = mode
        capturedAtMs = 0L
        this.sizeBytes = sizeBytes
        width = 0
        height = 0
        this.mime = mime
        fd = null
    }

    /** 空会话状态：phase=IDLE、blocker=NONE。 */
    @JvmStatic
    fun emptySessionState(): SessionState = SessionState().apply {
        phase = Contract.SESSION_IDLE
        blocker = Contract.BLOCKER_NONE
        closeReason = 0
        sinceMs = 0L
        lastErrorCode = ErrorCode.OK.code
        modelReady = false
        voiceReady = false
        kwsHits = 0
        commands = 0
        listenState = Contract.LISTEN_OFF
        notificationsGranted = false
        batteryUnrestricted = false
        serviceRunning = false
        captureMode = Contract.CAPTURE_MODE_SINGLE
        intervalSec = 0
        extVersionCode = 0
        pausedReason = Contract.PAUSED_REASON_NONE
    }

    /** 空传输状态。 */
    @JvmStatic
    fun emptyTransferState(): TransferState = TransferState().apply {
        phase = Contract.TRANSFER_IDLE
        percent = 0
        sent = false
        errorCode = ErrorCode.OK.code
        updatedAtMs = 0L
    }

    /** 按码构造 Notice；[level] 默认按 [NoticeCode.fullScreen] 推断（0 信息/2 错误）。 */
    @JvmStatic
    fun notice(
        code: NoticeCode,
        arg0: Int = 0,
        arg1: Int = 0,
        textArg: String? = null,
        ttlMs: Int = 0,
        level: Int = if (code.fullScreen) 2 else 0,
    ): Notice = Notice().apply {
        this.code = code.code
        this.level = level
        this.arg0 = arg0
        this.arg1 = arg1
        this.textArg = textArg
        this.ttlMs = ttlMs
    }

    /** 空照片结果（code=-1 unknown，仅占位；真实结果必须给 [PhotoResultCode]）。 */
    @JvmStatic
    fun emptyPhotoResult(captureId: Int = 0): PhotoResult = PhotoResult().apply {
        this.captureId = captureId
        code = Contract.UNKNOWN_VALUE
        queueIndex = Contract.UNKNOWN_VALUE
        queueTotal = Contract.UNKNOWN_VALUE
        extraArg = Contract.UNKNOWN_VALUE
    }

    /** 命令结果工厂（code 默认 OK，便于测试）。 */
    @JvmStatic
    fun commandResult(
        requestId: Int,
        code: ErrorCode = ErrorCode.OK,
        value: Int = Contract.UNKNOWN_VALUE,
        effective: Boolean = code == ErrorCode.OK,
        extraArg: Int = Contract.UNKNOWN_VALUE,
    ): CommandResult = CommandResult().apply {
        this.requestId = requestId
        this.code = code.code
        this.value = value
        this.effective = effective
        this.extraArg = extraArg
    }

    /** 受理/拒绝工厂。 */
    @JvmStatic
    fun commandAccept(code: ErrorCode = ErrorCode.OK): CommandAccept = CommandAccept().apply {
        accepted = code == ErrorCode.OK
        rejectCode = if (code == ErrorCode.OK) 0 else code.code
    }

    /** attach 结果工厂。 */
    @JvmStatic
    fun attachResult(
        code: ErrorCode,
        hostInfo: ProtocolInfo,
        negotiatedCaps: Int = 0,
        missingCaps: Int = 0,
        minExtVersionCode: Int = Contract.MIN_EXT_VERSION_CODE,
        maxExtVersionCode: Int = Contract.MAX_EXT_VERSION_CODE,
        attachedAtMs: Long = 0L,
    ): AttachResult = AttachResult().apply {
        this.code = code.code
        this.hostInfo = hostInfo
        this.negotiatedCaps = negotiatedCaps
        this.missingCaps = missingCaps
        this.minExtVersionCode = minExtVersionCode
        this.maxExtVersionCode = maxExtVersionCode
        this.attachedAtMs = attachedAtMs
    }

    /** 会话配置工厂。 */
    @JvmStatic
    fun sessionConfig(
        sessionId: String? = null,
        settings: GlassesSettings = settings(),
        hostVersionCode: Int = 0,
        hostVersionName: String? = null,
        createdAtMs: Long = 0L,
    ): SessionConfig = SessionConfig().apply {
        this.sessionId = sessionId
        this.settings = settings
        this.hostVersionCode = hostVersionCode
        this.hostVersionName = hostVersionName
        this.createdAtMs = createdAtMs
    }
}
