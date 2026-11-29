package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.glasses.voice.VoicePrompt
import com.asurtr.cuso4__v1.util.CmdExecutor
import com.asurtr.cuso4__v1.util.CuPlayResult
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 眼镜发起分发失败的结构化原因（用户文案见 [GlassesDispatchFeedback]）。 */
enum class GlassesDispatchFailure {
    /** 仲裁器判定没有已连接设备（IDLE/CONNECTING）。 */
    NOT_CONNECTED,

    /** 本地传输中（仲裁器 TRANSFERRING）。 */
    TRANSFER_BUSY,

    /** 组远控执行/排队（仲裁器 REMOTE_EXECUTING/BLOCKED_WAITING）。 */
    REMOTE_BUSY,

    /** 最近没有生成好的 `.cu`。 */
    NO_FILE,

    /** `.cu` 结构校验失败。 */
    INVALID_FILE,

    /** 文件超过设备用户区。 */
    OVER_CAPACITY,

    /** 设备电量低于 [CmdExecutor.DEFAULT_LOW_BATTERY_PERCENT]。 */
    LOW_BATTERY,

    /** 复制稳定快照失败。 */
    COPY_FAILED,

    /** `playCu` 擦除失败。 */
    ERASE_FAILED,

    /** `playCu` 传输失败。 */
    TRANSFER_FAILED,

    /** `playCu` 发现设备被占用。 */
    DEVICE_BUSY,

    /** 本进程已有一份分发在跑（单飞）。 */
    ALREADY_SENDING,
}

/** 分发最终结果（回调在主线程）。 */
sealed interface GlassesDispatchOutcome {
    data class Sent(val mac: String) : GlassesDispatchOutcome
    data class Rejected(val failure: GlassesDispatchFailure) : GlassesDispatchOutcome
}

/** 分发前置判定的输入快照（全部是实时读到的只读值）。 */
data class GlassesDispatchGate(
    val dispatch: ConnectionArbiter.LocalDispatch,
    val file: File?,
    val valid: Boolean,
    val sizeBytes: Long,
    val capacityBytes: Long?,
    val batteryPercent: Int?,
)

/** 分发前置结论：允许（带目标 MAC）或拒绝（带结构化原因）。 */
sealed interface GlassesDispatchDecision {
    data class Allow(val mac: String, val file: File) : GlassesDispatchDecision
    data class Deny(val failure: GlassesDispatchFailure) : GlassesDispatchDecision
}

/**
 * 眼镜分发策略（P3 §8.2 / §8.3）。
 *
 * 判定顺序固定：
 *  1. **先问仲裁器槽位**（绝不由眼镜发起连接/切换）：未连接、传输中、远控占用各自拒绝；
 *  2. 没有最新 `.cu`；
 *  3. `.cu` 结构不自洽；
 *  4. 文件大于设备用户区（容量未知时不拦）；
 *  5. 电量 < 10%（电量未知时不拦；与 `CmdExecutor` 同源常量）；
 *  6. 允许并返回**当前连接 MAC**。
 *
 * 纯函数：仲裁器/文件/网关都由调用方读好后传入，单测可穷举。
 */
object GlassesDispatchPolicy {

    fun decide(gate: GlassesDispatchGate): GlassesDispatchDecision {
        val ready = when (val dispatch = gate.dispatch) {
            is ConnectionArbiter.LocalDispatch.Rejected -> {
                val failure = when (dispatch.reason) {
                    ConnectionArbiter.RejectReason.NOT_CONNECTED ->
                        GlassesDispatchFailure.NOT_CONNECTED

                    ConnectionArbiter.RejectReason.TRANSFER_IN_PROGRESS ->
                        GlassesDispatchFailure.TRANSFER_BUSY

                    ConnectionArbiter.RejectReason.REMOTE_OCCUPIED ->
                        GlassesDispatchFailure.REMOTE_BUSY

                    // 分发入口不会产生这些原因；真收到就按“未连接”诚实失败
                    else -> GlassesDispatchFailure.NOT_CONNECTED
                }
                return GlassesDispatchDecision.Deny(failure)
            }

            is ConnectionArbiter.LocalDispatch.Ready -> dispatch.mac
        }

        val file = gate.file
        return when {
            file == null || gate.sizeBytes <= 0L ->
                GlassesDispatchDecision.Deny(GlassesDispatchFailure.NO_FILE)

            !gate.valid ->
                GlassesDispatchDecision.Deny(GlassesDispatchFailure.INVALID_FILE)

            gate.capacityBytes != null && gate.capacityBytes > 0L &&
                gate.sizeBytes > gate.capacityBytes ->
                GlassesDispatchDecision.Deny(GlassesDispatchFailure.OVER_CAPACITY)

            gate.batteryPercent != null &&
                gate.batteryPercent < CmdExecutor.DEFAULT_LOW_BATTERY_PERCENT ->
                GlassesDispatchDecision.Deny(GlassesDispatchFailure.LOW_BATTERY)

            else -> GlassesDispatchDecision.Allow(ready, file)
        }
    }

    /** `playCu` 结果 → 失败原因；`Ok` 返回 null。 */
    fun playFailure(result: CuPlayResult): GlassesDispatchFailure? = when (result) {
        CuPlayResult.Ok -> null
        CuPlayResult.DeviceBusy -> GlassesDispatchFailure.DEVICE_BUSY
        CuPlayResult.EraseFailed -> GlassesDispatchFailure.ERASE_FAILED
        CuPlayResult.TransferFailed -> GlassesDispatchFailure.TRANSFER_FAILED
    }
}

/** 分发失败 → 语音回显（复用 P5c 的 prompt；文案在 `GlassesVoiceFeedback`）。 */
object GlassesDispatchFeedback {

    fun prompt(failure: GlassesDispatchFailure): VoicePrompt = when (failure) {
        GlassesDispatchFailure.NOT_CONNECTED -> VoicePrompt.FAIL_NOT_CONNECTED
        GlassesDispatchFailure.TRANSFER_BUSY -> VoicePrompt.FAIL_TRANSFER_BUSY
        GlassesDispatchFailure.REMOTE_BUSY -> VoicePrompt.FAIL_REMOTE_BUSY
        GlassesDispatchFailure.ALREADY_SENDING -> VoicePrompt.FAIL_SENDING
        GlassesDispatchFailure.DEVICE_BUSY -> VoicePrompt.FAIL_BUSY

        GlassesDispatchFailure.NO_FILE -> VoicePrompt.FAIL_NO_FILE
        GlassesDispatchFailure.INVALID_FILE -> VoicePrompt.FAIL_FILE
        GlassesDispatchFailure.OVER_CAPACITY -> VoicePrompt.FAIL_SIZE
        GlassesDispatchFailure.LOW_BATTERY -> VoicePrompt.FAIL_LOW_BATTERY
        GlassesDispatchFailure.ERASE_FAILED -> VoicePrompt.FAIL_ERASE
        GlassesDispatchFailure.COPY_FAILED,
        GlassesDispatchFailure.TRANSFER_FAILED,
        -> VoicePrompt.FAIL_SEND
    }
}

/**
 * 分发的平台接缝（生产实现只在 `AppVoiceCommandHost` 里包既有通道）。
 *
 * 抽出来是为了让“六态门控 / 低电 / 容量 / 快照必删 / 结果映射”能在 JVM 单测里穷举，
 * 不需要 BLE、也不需要 Android 运行时。
 */
interface GlassesDispatchEnv {

    /** 只看仲裁器槽位，**不**连接/切换设备。 */
    fun requestLocalDispatch(): ConnectionArbiter.LocalDispatch

    /** 最近一份可用 `.cu`（tracker → `newestGenerated` 回退）。 */
    fun latestFile(): File?

    /** `.cu` 结构校验（生产 = `CuFileValidator`）。 */
    fun validate(file: File): Boolean

    /** 复制稳定快照（生产 = `cacheDir/glasses/dispatch_<ts>.cu` + `registerTempFile`）。 */
    fun copySnapshot(source: File): File?

    /** 传输结束/失败后删快照（无论成败都调）。 */
    fun deleteSnapshot(snapshot: File)

    /** 设备用户区字节数；未知返回 null（不拦）。 */
    fun capacityBytes(): Long?

    /** 设备电量百分比；未知返回 null（不拦）。 */
    fun batteryPercent(): Int?

    /** 既有 `DeviceGateway.playCu`（擦除 → 0x2C → 传输）。 */
    suspend fun play(file: File): CuPlayResult
}

/**
 * 眼镜分发器（P3 §8.1）：取最新 `.cu` → 仲裁器判定 → 快照 → 校验/容量/低电 → `playCu` → 结果映射。
 *
 * 三条硬口径：
 *  1. **单飞**：同一时刻只允许一份分发；重复请求立即回 `ALREADY_SENDING`（不排队多个文件）；
 *  2. **快照必删**：`playCu` 成功/失败/异常都在 `finally` 删除本次快照；
 *  3. **不谎报**：只有 `playCu` 回 `Ok` 才是 `Sent`；`DeviceBusy`/擦除/传输失败各自映射。
 *
 * 线程：`sendLatest` 主线程调用；`launch` 把重活放到应用级协程；`main` 把结果投回主线程。
 * 传输中不自动重试（任务书允许“等待/拒绝”，这里选**拒绝并提示**，避免用户不知情地晚点再发）。
 */
class GlassesDistributor(
    private val env: GlassesDispatchEnv,
    private val launch: (suspend () -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
) {

    private val sending = AtomicBoolean(false)

    fun sendLatest(onDone: (GlassesDispatchOutcome) -> Unit) {
        if (!sending.compareAndSet(false, true)) {
            onDone(GlassesDispatchOutcome.Rejected(GlassesDispatchFailure.ALREADY_SENDING))
            return
        }
        launch {
            val outcome = try {
                dispatchOnce()
            } catch (t: Throwable) {
                GlassesDispatchOutcome.Rejected(GlassesDispatchFailure.TRANSFER_FAILED)
            }
            main {
                sending.set(false)
                onDone(outcome)
            }
        }
    }

    /** 诊断/测试：是否有一份分发在飞。 */
    fun isSending(): Boolean = sending.get()

    private suspend fun dispatchOnce(): GlassesDispatchOutcome {
        // 1) 槽位先判：眼镜永不 requestUserConnect
        val dispatch = env.requestLocalDispatch()
        val source = env.latestFile()
        val size = source?.length() ?: 0L
        val valid = source != null && runCatching { env.validate(source) }.getOrDefault(false)
        val decision = GlassesDispatchPolicy.decide(
            GlassesDispatchGate(
                dispatch = dispatch,
                file = source,
                valid = valid,
                sizeBytes = size,
                capacityBytes = runCatching { env.capacityBytes() }.getOrNull(),
                batteryPercent = runCatching { env.batteryPercent() }.getOrNull(),
            )
        )
        val allow = decision as? GlassesDispatchDecision.Allow
            ?: return GlassesDispatchOutcome.Rejected(
                (decision as GlassesDispatchDecision.Deny).failure
            )

        // 2) 稳定快照：避免传输期间新生成/清理把源文件删掉
        val snapshot = env.copySnapshot(allow.file)
            ?: return GlassesDispatchOutcome.Rejected(GlassesDispatchFailure.COPY_FAILED)

        // 3) 执行既有 playCu；快照无论成败都删
        return try {
            val failure = GlassesDispatchPolicy.playFailure(env.play(snapshot))
            if (failure == null) {
                GlassesDispatchOutcome.Sent(allow.mac)
            } else {
                GlassesDispatchOutcome.Rejected(failure)
            }
        } finally {
            runCatching { env.deleteSnapshot(snapshot) }
        }
    }
}
