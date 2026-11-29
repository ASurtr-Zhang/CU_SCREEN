package com.asurtr.cuso4__v1.extension

import android.os.Handler
import android.os.Looper
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.glasses.GlassesDispatchEnv
import com.asurtr.cuso4__v1.glasses.GlassesDispatchOutcome
import com.asurtr.cuso4__v1.glasses.GlassesDistributor
import com.asurtr.cuso4__v1.util.CuFileValidator
import com.asurtr.cuso4__v1.util.CuPlayResult
import com.fllab.cuso4.contract.ErrorCode
import java.io.File
import kotlinx.coroutines.launch

/**
 * `GlassesDistributor` 的生产环境接线（E2-C2）：只包既有通道。
 *
 * 口径与语音/命令页一致：仲裁器判定槽位、最新 `.cu` 由 tracker→newestGenerated 回退、
 * 校验用 `CuFileValidator`、传输走 `DeviceGateway.playCu`；
 * 容量未知不拦（与既有策略一致），电量取 [ExtHostState] 的实时值。
 */
class HostDispatchEnv(private val app: CUSO4Application) : GlassesDispatchEnv {

    override fun requestLocalDispatch() = app.connectionArbiter.requestLocalDispatch()

    override fun latestFile(): File? =
        runCatching { app.glassesLatestCu.snapshot()?.file }.getOrNull() ?: app.newestGenerated()

    override fun validate(file: File): Boolean = runCatching {
        CuFileValidator.validate(file).valid
    }.getOrDefault(false)

    override fun copySnapshot(source: File): File? = runCatching {
        val dir = File(app.cacheDir, "glasses").apply { if (!exists()) mkdirs() }
        val dst = File(dir, "dispatch_${System.currentTimeMillis()}.cu")
        source.copyTo(dst, overwrite = true)
        app.tempFiles.add(dst.absolutePath)
        dst
    }.getOrNull()

    override fun deleteSnapshot(snapshot: File) {
        runCatching { snapshot.delete() }
        app.tempFiles.remove(snapshot.absolutePath)
    }

    override fun capacityBytes(): Long? = null

    override fun batteryPercent(): Int? = ExtHostState.batteryPercent.takeIf { it in 0..100 }

    override suspend fun play(file: File): CuPlayResult = app.deviceGateway.playCu(file.absolutePath)
}

/** 分发结果 → 协议错误码（纯函数，JVM 可测）。 */
object HostDispatchMapping {

    fun codeOf(outcome: GlassesDispatchOutcome): ErrorCode = when (outcome) {
        is GlassesDispatchOutcome.Sent -> ErrorCode.OK
        is GlassesDispatchOutcome.Rejected -> when (outcome.failure) {
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.NOT_CONNECTED -> ErrorCode.NOT_CONNECTED
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.TRANSFER_BUSY,
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.ALREADY_SENDING -> ErrorCode.TRANSFERRING
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.REMOTE_BUSY -> ErrorCode.REMOTE_BUSY
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.NO_FILE -> ErrorCode.NO_LATEST_CU
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.INVALID_FILE -> ErrorCode.FILE_CORRUPT
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.OVER_CAPACITY -> ErrorCode.FILE_TOO_LARGE
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.LOW_BATTERY -> ErrorCode.LOW_BATTERY
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.ERASE_FAILED -> ErrorCode.ERASE_FAILED
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.DEVICE_BUSY -> ErrorCode.DEVICE_BUSY
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.COPY_FAILED,
            com.asurtr.cuso4__v1.glasses.GlassesDispatchFailure.TRANSFER_FAILED -> ErrorCode.TRANSFER_FAILED
        }
    }
}

/** 分发的应用级调度（launch 到 appScope、回主线程），单飞由 distributor 内部保证。 */
class HostDistributor(app: CUSO4Application) {

    private val distributor = GlassesDistributor(
        env = HostDispatchEnv(app),
        launch = { block -> app.appScope.launch { block() } },
        main = { block -> Handler(Looper.getMainLooper()).post { block() } },
    )

    fun sendLatest(onDone: (GlassesDispatchOutcome) -> Unit) = distributor.sendLatest(onDone)
}
