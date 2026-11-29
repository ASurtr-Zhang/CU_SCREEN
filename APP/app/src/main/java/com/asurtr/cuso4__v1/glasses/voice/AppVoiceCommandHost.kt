package com.asurtr.cuso4__v1.glasses.voice

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Observer
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.ble.PairedDevice
import com.asurtr.cuso4__v1.glasses.GlassesAutoSender
import com.asurtr.cuso4__v1.glasses.GlassesCaptureMode
import com.asurtr.cuso4__v1.glasses.GlassesDispatchEnv
import com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure
import com.asurtr.cuso4__v1.glasses.GlassesDispatchFeedback
import com.asurtr.cuso4__v1.glasses.GlassesDispatchOutcome
import com.asurtr.cuso4__v1.glasses.GlassesDistributor
import com.asurtr.cuso4__v1.glasses.GlassesPhase
import com.asurtr.cuso4__v1.glasses.GlassesSessionController
import com.asurtr.cuso4__v1.glasses.GlassesSingleStart
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.util.CuFileValidator
import com.asurtr.cuso4__v1.util.CuPlayResult
import kotlinx.coroutines.launch
import java.io.File

/**
 * [VoiceCommandHost] 的**生产实现**（P5c）：只调用既有通道，不新增任何 BLE 帧/协议。
 *
 * | 意图 | 既有通道 |
 * |---|---|
 * | 切换设备 | `ConnectionArbiter.requestUserConnect`（唯一设备切换入口） |
 * | 亮度/背光/旋转/暂停 | `util.DeviceGateway`（`BleDeviceGateway`：0x21/0x24/0x2B/0x23，含过温/0x27 确认） |
 * | 拍照 | `GlassesSessionController.captureForVoice`（一次只拍 1 张；落点由当前模式决定） |
 * | 切换拍照模式 | `GlassesSessionController.setCaptureModeForVoice`（只切模式，**不拍照**） |
 * | 生成 | `GlassesQueuePort.generate` → 既有 `ImageQueueViewModel.generateCuFile` → `GenerationController` |
 * | 分发 | 最新 `.cu`（`GlassesLatestCuTracker` → `newestGenerated`）→ `DeviceGateway.playCu`（0x20→0x2C→传输） |
 * | 熄屏/亮屏 | `GlassesSessionController.requestSleep/wakeFromSleep`（P5b 熄屏页） |
 * | 查询状态 | `DeviceGateway.batteryPercent/deviceState`（0x25/0x27 的只读快照） |
 *
 * 两条硬口径：
 *  1. **不谎报成功**：写指令要等 `BleDeviceGateway` 的确认窗口（过温 NACK/0x27 回读），
 *     失败就回失败；没有 CUSO4 设备时一律 `FAIL_NOT_CONNECTED`，绝不显示“已生效”；
 *  2. **发送必须经仲裁器**：分发前要求仲裁器有当前设备（`currentMac`），传输会话由
 *     `FileTransferManager` 回调仲裁器进入 `TRANSFERRING`，不另造一条链路。
 *
 * 线程：`execute` 主线程调用；BLE/生成/传输在应用级协程里跑，结果 `post` 回主线程。
 */
class AppVoiceCommandHost(
    private val app: CUSO4Application,
    private val controller: GlassesSessionController,
) : VoiceCommandHost, GlassesAutoSender {

    private val main = Handler(Looper.getMainLooper())

    /** 正在等待的拍照回调（单飞；重复指令直接回忙）。 */
    private var photoPending: ((Boolean) -> Unit)? = null

    /**
     * P3 分发平台接缝：**只包既有通道**（仲裁器槽位 + CuFileValidator + 容量/电量 + playCu）。
     * 快照落在 `cacheDir/glasses/dispatch_<ts>.cu` 并登记为临时文件，传输结束即删。
     */
    private val dispatchEnv = object : GlassesDispatchEnv {
        override fun requestLocalDispatch() = app.connectionArbiter.requestLocalDispatch()

        override fun latestFile(): File? = latestCuFile()

        override fun validate(file: File): Boolean =
            runCatching { CuFileValidator.validate(file).valid }.getOrDefault(false)

        override fun copySnapshot(source: File): File? = runCatching {
            val dir = File(app.cacheDir, "glasses").apply { if (!exists()) mkdirs() }
            val snapshot = File(dir, "dispatch_${System.currentTimeMillis()}.cu")
            source.copyTo(snapshot, overwrite = true)
            app.registerTempFile(snapshot.absolutePath)
            snapshot
        }.getOrNull()

        override fun deleteSnapshot(snapshot: File) {
            runCatching { snapshot.delete() }
        }

        override fun capacityBytes(): Long? =
            runCatching { app.deviceGateway.userAreaBytes() }.getOrNull()

        override fun batteryPercent(): Int? =
            runCatching { app.deviceGateway.batteryPercent() }.getOrNull()

        override suspend fun play(file: File): CuPlayResult =
            app.deviceGateway.playCu(file.absolutePath)
    }

    /** P3 分发器（单飞 + 快照必删 + 结果映射）；生产协程投递结果回主线程。 */
    private val distributor = GlassesDistributor(
        env = dispatchEnv,
        launch = { block -> app.appScope.launch { block() } },
        main = { block -> main.post(block) },
    )

    override fun execute(step: VoiceStep, onDone: (VoiceActionResult) -> Unit) {
        when (step.intent) {
            VoiceIntent.SWITCH_CURRENT,
            VoiceIntent.SWITCH_INDEX,
            VoiceIntent.SWITCH_PREV,
            VoiceIntent.SWITCH_NEXT -> switchDevice(step, onDone)

            VoiceIntent.PAUSE -> {
                if (!connected()) {
                    fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
                } else {
                    hardware({ app.deviceGateway.pauseResume(true) }) { ok ->
                        if (ok) done(onDone, VoicePrompt.DONE_PAUSE, effective = true)
                        else fail(onDone, VoicePrompt.FAIL_GENERIC)
                    }
                }
            }

            VoiceIntent.RESUME -> {
                if (!connected()) {
                    fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
                } else {
                    hardware({ app.deviceGateway.pauseResume(false) }) { ok ->
                        if (ok) done(onDone, VoicePrompt.DONE_RESUME, effective = true)
                        else fail(onDone, VoicePrompt.FAIL_GENERIC)
                    }
                }
            }

            VoiceIntent.BRIGHTNESS_SET -> setBrightness(step.number ?: 0, onDone)
            VoiceIntent.BRIGHTNESS_UP -> adjustBrightness(up = true, onDone)
            VoiceIntent.BRIGHTNESS_DOWN -> adjustBrightness(up = false, onDone)

            VoiceIntent.BACKLIGHT_ON -> setBacklight(true, onDone)
            VoiceIntent.BACKLIGHT_OFF -> setBacklight(false, onDone)

            VoiceIntent.ROTATE -> setRotation(step.angle ?: 90, onDone)

            VoiceIntent.PHOTO -> capture(onDone)

            VoiceIntent.CAPTURE_MODE -> {
                // P3e：只切模式、不触发拍照（槽位是纯枚举，与拍照张数无关）
                val mode = when (step.captureMode) {
                    CaptureModeSlot.MULTI -> GlassesCaptureMode.MULTI
                    CaptureModeSlot.SINGLE, null -> GlassesCaptureMode.SINGLE
                }
                controller.setCaptureModeForVoice(mode)
                done(
                    onDone,
                    if (mode == GlassesCaptureMode.MULTI) {
                        VoicePrompt.DONE_MODE_MULTI
                    } else {
                        VoicePrompt.DONE_MODE_SINGLE
                    },
                    effective = true,
                )
            }

            VoiceIntent.GENERATE -> generate(onDone)

            VoiceIntent.SEND -> sendLatest(step.target ?: TargetRef.Cuso4Device, onDone)

            VoiceIntent.SLEEP -> {
                if (controller.phase() != GlassesPhase.STARTED) {
                    fail(onDone, VoicePrompt.FAIL_NOT_READY)
                } else {
                    controller.requestSleep()
                    // 熄屏后不能再发提示（否则刚黑掉的屏又被点亮）；静默成功
                    onDone(
                        VoiceActionResult(
                            success = true,
                            prompt = VoicePrompt.DONE_SLEEP,
                            effective = true,
                            silent = true,
                        )
                    )
                }
            }

            VoiceIntent.WAKE -> {
                if (controller.phase() != GlassesPhase.STARTED) {
                    fail(onDone, VoicePrompt.FAIL_NOT_READY)
                } else {
                    controller.wakeFromSleep()
                    done(onDone, VoicePrompt.DONE_WAKE, effective = true)
                }
            }

            VoiceIntent.STATUS -> status(onDone)

            else -> fail(onDone, VoicePrompt.FAIL_GENERIC)
        }
    }

    // ── 设备切换 ────────────────────────────────────────────────────────────

    private fun switchDevice(step: VoiceStep, onDone: (VoiceActionResult) -> Unit) {
        // P3：上一台/下一台/第 N 台同时驱动切换屏高亮（屏上“当前 i/n”可见反馈）
        when (step.device) {
            is DeviceRef.Index, DeviceRef.Prev, DeviceRef.Next ->
                controller.onVoiceSwitchTarget(step.device)

            DeviceRef.Current, DeviceRef.Product -> Unit
        }
        val paired = runCatching { app.preferenceHelper.loadPairedDevices() }
            .getOrDefault(emptyList())
        val currentMac = app.connectionArbiter.currentMac()
        val currentIndex = paired.indexOfFirst {
            currentMac != null && it.normalizedMac() == currentMac.trim().uppercase()
        }

        val target: PairedDevice? = when (val ref = step.device) {
            DeviceRef.Current, DeviceRef.Product -> {
                if (currentMac == null) {
                    fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
                    return
                }
                paired.firstOrNull {
                    it.normalizedMac() == currentMac.trim().uppercase()
                } ?: PairedDevice(mac = currentMac)
            }

            is DeviceRef.Index -> paired.getOrNull(ref.oneBased - 1)

            DeviceRef.Prev -> when {
                paired.isEmpty() -> null
                currentIndex > 0 -> paired[currentIndex - 1]
                else -> paired.last()
            }

            DeviceRef.Next -> when {
                paired.isEmpty() -> null
                currentIndex >= 0 && currentIndex < paired.lastIndex -> paired[currentIndex + 1]
                currentIndex == paired.lastIndex -> paired.first()
                else -> paired.first()
            }
        }

        if (target == null) {
            fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
            return
        }
        if (currentMac != null && target.normalizedMac() == currentMac.trim().uppercase()) {
            done(onDone, VoicePrompt.DONE_ALREADY_CURRENT, effective = true)
            return
        }
        val accepted = runCatching {
            app.connectionArbiter.requestUserConnect(target.mac).accepted
        }.getOrDefault(false)
        if (accepted) {
            done(onDone, VoicePrompt.DONE_SWITCHING, effective = false)
        } else {
            fail(onDone, VoicePrompt.FAIL_BUSY)
        }
    }

    // ── 亮度 / 背光 / 旋转（DeviceGateway：含过温/回读确认） ─────────────────

    private fun setBrightness(level: Int, onDone: (VoiceActionResult) -> Unit) {
        if (!connected()) {
            fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
            return
        }
        val value = level.coerceIn(0, 100)
        hardware({ app.deviceGateway.setBrightness(value) }) { ok ->
            if (ok) {
                app.preferenceHelper.setBrightness(value)
                done(onDone, VoicePrompt.DONE_BRIGHTNESS, listOf(value), effective = true)
            } else {
                fail(onDone, VoicePrompt.FAIL_GENERIC)
            }
        }
    }

    private fun adjustBrightness(up: Boolean, onDone: (VoiceActionResult) -> Unit) {
        val current = app.preferenceHelper.getBrightness()
        val target = if (up) {
            (current + STEP_BRIGHTNESS).coerceAtMost(100)
        } else {
            (current - STEP_BRIGHTNESS).coerceAtLeast(0)
        }
        if (target == current) {
            done(
                onDone,
                if (up) VoicePrompt.DONE_BRIGHTNESS_UP else VoicePrompt.DONE_BRIGHTNESS_DOWN,
                listOf(target),
                effective = true,
            )
            return
        }
        if (!connected()) {
            fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
            return
        }
        hardware({ app.deviceGateway.setBrightness(target) }) { ok ->
            if (ok) {
                app.preferenceHelper.setBrightness(target)
                done(
                    onDone,
                    if (up) VoicePrompt.DONE_BRIGHTNESS_UP else VoicePrompt.DONE_BRIGHTNESS_DOWN,
                    listOf(target),
                    effective = true,
                )
            } else {
                fail(onDone, VoicePrompt.FAIL_GENERIC)
            }
        }
    }

    private fun setBacklight(on: Boolean, onDone: (VoiceActionResult) -> Unit) {
        if (!connected()) {
            fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
            return
        }
        hardware({ app.deviceGateway.setBacklight(on) }) { ok ->
            if (ok) {
                app.preferenceHelper.setBacklight(on)
                done(
                    onDone,
                    if (on) VoicePrompt.DONE_BACKLIGHT_ON else VoicePrompt.DONE_BACKLIGHT_OFF,
                    effective = true,
                )
            } else {
                fail(onDone, VoicePrompt.FAIL_GENERIC)
            }
        }
    }

    private fun setRotation(angle: Int, onDone: (VoiceActionResult) -> Unit) {
        if (angle !in setOf(0, 90, 180, 270)) {
            fail(onDone, VoicePrompt.FAIL_GENERIC)
            return
        }
        if (!connected()) {
            fail(onDone, VoicePrompt.FAIL_NOT_CONNECTED)
            return
        }
        hardware({ app.deviceGateway.setRotation(angle / 90) }) { ok ->
            if (ok) {
                app.preferenceHelper.setRotation(angle / 90)
                done(onDone, VoicePrompt.DONE_ROTATION, listOf(angle), effective = true)
            } else {
                fail(onDone, VoicePrompt.FAIL_GENERIC)
            }
        }
    }

    // ── 拍照 ────────────────────────────────────────────────────────────────

    private fun capture(onDone: (VoiceActionResult) -> Unit) {
        if (photoPending != null) {
            fail(onDone, VoicePrompt.FAIL_BUSY)
            return
        }
        photoPending = { ok ->
            photoPending = null
            if (ok) {
                // P3e：一次只拍一张；单张/多张只影响落点（替换槽/追加队列），回显同一句。
                done(onDone, VoicePrompt.DONE_PHOTO, effective = true)
            } else {
                fail(onDone, controller.lastVoiceCapturePrompt)
            }
        }
        controller.captureForVoice { ok ->
            // 控制器保证回调在主线程且只回调一次（成功=照片已入队；失败=门控/超时/入队被拒）
            photoPending?.invoke(ok)
        }
    }

    // ── 生成 ────────────────────────────────────────────────────────────────

    private fun generate(onDone: (VoiceActionResult) -> Unit) {
        // P3 单张直生：单张模式且槽里有一张 → owner=GLASSES_SINGLE，不碰手机队列
        if (controller.captureMode() == GlassesCaptureMode.SINGLE && controller.hasSinglePhoto()) {
            when (val start = controller.startSingleGeneration()) {
                is GlassesSingleStart.Started -> awaitGeneration(
                    owner = GenerationController.Owner.GLASSES_SINGLE,
                    expectedRunId = start.runId,
                    failPrompt = { controller.lastVoiceGeneratePrompt },
                    onDone = onDone,
                )

                is GlassesSingleStart.Denied -> fail(onDone, start.prompt)
            }
            return
        }

        // 多张模式（或单张槽为空）→ 既有图片队列生成（P5c 原路径，行为不变）
        val port = app.glassesQueuePort
        if (port == null) {
            fail(onDone, VoicePrompt.FAIL_NOT_READY)
            return
        }
        if (runCatching { port.queueSize() }.getOrDefault(0) <= 0) {
            fail(onDone, VoicePrompt.FAIL_NO_QUEUE)
            return
        }
        val before = GenerationController.currentRunId()
        if (!runCatching { port.generate() }.getOrDefault(false)) {
            fail(onDone, VoicePrompt.FAIL_GENERIC)
            return
        }
        val expectedRunId = GenerationController.currentRunId()
        if (expectedRunId == before && !GenerationController.isRunning()) {
            fail(onDone, VoicePrompt.FAIL_GENERIC)
            return
        }
        // P3b：这次生成是眼镜语音触发的 ⇒ 成功后允许 autoSend（手机图片页生成不武装）
        controller.armAutoSendForCurrentGeneration()
        awaitGeneration(
            owner = GenerationController.Owner.PHONE_QUEUE,
            expectedRunId = expectedRunId,
            failPrompt = { VoicePrompt.FAIL_GENERIC },
            onDone = onDone,
        )
    }

    /**
     * 等一次生成的真实结局（成功/失败都要等，不把“已开始”当成功）。
     *
     * 只接受 [owner] 且 [expectedRunId] 匹配的结局；超时（10 min）按失败回。
     */
    private fun awaitGeneration(
        owner: GenerationController.Owner,
        expectedRunId: Int,
        failPrompt: () -> VoicePrompt,
        onDone: (VoiceActionResult) -> Unit,
    ) {
        var generationTimeout: Runnable? = null
        val observer = object : Observer<GenerationController.Outcome?> {
            override fun onChanged(value: GenerationController.Outcome?) {
                val outcome = value ?: return
                if (outcome.runId != expectedRunId) return
                if (!GenerationController.Ownership.accepts(outcome.owner, owner)) return
                GenerationController.result.removeObserver(this)
                generationTimeout?.let { main.removeCallbacks(it) }
                val ok = outcome.result?.success == true
                if (ok) done(onDone, VoicePrompt.DONE_GENERATE, effective = true)
                else fail(onDone, failPrompt())
            }
        }
        generationTimeout = Runnable {
            runCatching { GenerationController.result.removeObserver(observer) }
            fail(onDone, failPrompt())
        }
        GenerationController.result.observeForever(observer)
        main.postDelayed(generationTimeout!!, GENERATE_TIMEOUT_MS)
    }

    // ── 分发（最新 .cu → 仲裁器 → DeviceGateway.playCu） ───────────────────

    /**
     * P3：语音“发送/分发”走 [GlassesDistributor]：
     * 取 `LatestCuTracker` 最新 `.cu` → `ConnectionArbiter.requestLocalDispatch()` →
     * 快照/校验/容量/低电 → 既有 `playCu`（擦除 → 0x2C → 传输）。
     *
     * 无连接设备由仲裁器如实拒绝（屏显“未连接设备，请先在手机连接”），绝不发起连接；
     * 传输中/远控占用同样拒绝（不排队多个文件）。
     */
    private fun sendLatest(target: TargetRef, onDone: (VoiceActionResult) -> Unit) {
        if (target == TargetRef.Phone) {
            fail(onDone, VoicePrompt.FAIL_GENERIC)
            return
        }
        dispatchLatest { outcome ->
            when (outcome) {
                is GlassesDispatchOutcome.Sent ->
                    done(onDone, VoicePrompt.DONE_SENT, effective = true)

                is GlassesDispatchOutcome.Rejected ->
                    fail(onDone, GlassesDispatchFeedback.prompt(outcome.failure))
            }
        }
    }

    /**
     * P3b：`autoSend` 的入口 —— 与语音“发送”**共用同一个** [distributor]。
     *
     * 语音的二次确认在 `VoiceCommandCenter`（P5c）里，本方法不经过确认态；
     * 自动发送也绝不发起连接/重试，结果（成功/跳过原因）原样回控制器。
     */
    override fun send(onDone: (GlassesDispatchOutcome) -> Unit) {
        dispatchLatest(onDone)
    }

    /**
     * 分发单飞入口：先看已有分发在飞就**同步**回 `ALREADY_SENDING`，避免把
     * `voiceDispatchActive` 从另一份正在跑的分发手里误清掉。
     */
    private fun dispatchLatest(onDone: (GlassesDispatchOutcome) -> Unit) {
        if (distributor.isSending()) {
            onDone(GlassesDispatchOutcome.Rejected(GlassesDispatchFailure.ALREADY_SENDING))
            return
        }
        app.voiceDispatchActive = true
        distributor.sendLatest { outcome ->
            app.voiceDispatchActive = false
            onDone(outcome)
        }
    }

    private fun latestCuFile(): File? {
        app.glassesLatestCu.snapshot()?.file?.let { if (it.isFile && it.length() > 0) return it }
        return app.newestGenerated()?.takeIf { it.isFile && it.length() > 0L }
    }

    // ── 状态 ────────────────────────────────────────────────────────────────

    private fun status(onDone: (VoiceActionResult) -> Unit) {
        if (!connected()) {
            done(onDone, VoicePrompt.STATUS_OFFLINE, effective = true)
            return
        }
        val battery = runCatching { app.deviceGateway.batteryPercent() }.getOrNull()
        val state = runCatching { app.deviceGateway.deviceState() }.getOrNull()
        when {
            battery != null && state == 1 ->
                done(onDone, VoicePrompt.STATUS_ONLINE_PAUSED, listOf(battery), effective = true)

            battery != null ->
                done(onDone, VoicePrompt.STATUS_ONLINE_PLAYING, listOf(battery), effective = true)

            else -> done(onDone, VoicePrompt.STATUS_CONNECTED, effective = true)
        }
    }

    // ── 工具 ────────────────────────────────────────────────────────────────

    private fun connected(): Boolean =
        runCatching { app.bleClient.isConnected() }.getOrDefault(false) &&
            app.connectionArbiter.currentMac() != null

    private fun hardware(
        block: suspend () -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        if (!connected()) {
            onResult(false)
            return
        }
        app.appScope.launch {
            val ok = runCatching { block() }.getOrDefault(false)
            main.post { onResult(ok) }
        }
    }

    private fun done(
        onDone: (VoiceActionResult) -> Unit,
        prompt: VoicePrompt,
        args: List<Any> = emptyList(),
        effective: Boolean,
    ) {
        onDone(VoiceActionResult(true, prompt, args, effective = effective))
    }

    private fun fail(onDone: (VoiceActionResult) -> Unit, prompt: VoicePrompt) {
        onDone(VoiceActionResult(false, prompt))
    }

    companion object {
        private const val STEP_BRIGHTNESS = 10
        private const val GENERATE_TIMEOUT_MS = 10 * 60_000L
    }
}
