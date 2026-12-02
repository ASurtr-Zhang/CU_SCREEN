package com.asurtr.cuso4__v1.extension

import android.os.IBinder
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.glasses.CuSource
import com.asurtr.cuso4__v1.glasses.GlassesDeviceFacts
import com.asurtr.cuso4__v1.service.GenerationController
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.CuMeta
import com.fllab.cuso4.contract.DeviceFacts

/**
 * 宿主进程内的"扩展可见事实"镜像（E2-B）。
 *
 * `ControlViewModel` 在收到 0x25/0x27 时写入这里；ExtensionHostService 在 Binder 线程
 * 同步读取（只读内存快照，不碰 BLE/io）。这样 ext 不需要、也不允许持有 ViewModel。
 */
object ExtHostState {

    @Volatile var batteryPercent: Int = Contract.UNKNOWN_VALUE
    @Volatile var charging: Int = Contract.CHARGING_UNKNOWN
    @Volatile var lowBattery: Boolean = false
    @Volatile var temperatureC: Float = Float.NaN
    @Volatile var playState: Int = Contract.PLAY_UNKNOWN
    @Volatile var brightnessPercent: Int = Contract.UNKNOWN_VALUE

    fun updateBattery(percent: Int, chargeStatus: Int, tempC: Float) {
        batteryPercent = percent.coerceIn(0, 100)
        charging = when (chargeStatus) {
            1 -> Contract.CHARGING_ON
            0, 2 -> Contract.CHARGING_OFF
            else -> Contract.CHARGING_UNKNOWN
        }
        temperatureC = tempC
    }

    fun updateStatus(paused: Boolean, chargingNow: Boolean, lowNow: Boolean, animStatus: Int) {
        lowBattery = lowNow
        charging = when {
            chargingNow -> Contract.CHARGING_ON
            else -> Contract.CHARGING_OFF
        }
        playState = when (animStatus) {
            0 -> Contract.PLAY_IDLE
            1 -> Contract.PLAY_PLAYING
            2 -> Contract.PLAY_PAUSED
            else -> if (paused) Contract.PLAY_PAUSED else Contract.PLAY_UNKNOWN
        }
    }

    fun updateBrightness(level: Int) {
        brightnessPercent = level.coerceIn(0, 100)
    }

    fun reset() {
        batteryPercent = Contract.UNKNOWN_VALUE
        charging = Contract.CHARGING_UNKNOWN
        lowBattery = false
        temperatureC = Float.NaN
        playState = Contract.PLAY_UNKNOWN
        brightnessPercent = Contract.UNKNOWN_VALUE
    }
}

/**
 * 宿主事实提供者（E2-B）：把 [ExtHostState] + `GlassesDeviceFacts` + 最新 `.cu` 跟踪 +
 * 队列端口组装成 `DeviceFacts`；`seq` 每次读取递增，供 ext 丢弃旧包。
 */
class HostFactsProvider(private val app: CUSO4Application) {

    private var seq = 0L

    fun build(): DeviceFacts {
        val summary = GlassesDeviceFacts.summary
        val ble = app.bleClient
        val connected = ble.isConnected()
        val genState = GenerationController.state.value
        val txState = app.fileTransferManager.transferState.value
        val txPercent = ((app.fileTransferManager.transferProgress.value ?: 0f) * 100f)
            .toInt().coerceIn(0, 100)
        val transferring = txState == com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.SENDING_HEADER ||
            txState == com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.SENDING_DATA ||
            txState == com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.WAITING_ERASE_ACK ||
            txState == com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.WAITING_ERASE_DONE
        val sent = txState == com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.COMPLETED &&
            app.fileTransferManager.dataMode == com.asurtr.cuso4__v1.ble.FileTransferManager.DataMode.NORMAL
        val port = app.glassesQueuePort
        val latestRef = runCatching { app.glassesLatestCu.snapshot() }.getOrNull()
        val latest = latestRef?.let {
            FactsCu(
                displayName = it.file.name,
                sizeBytes = it.sizeBytes,
                updatedAtMs = it.updatedAtMs,
                source = when (it.source) {
                    CuSource.GLASSES_SINGLE -> Contract.CU_SOURCE_GLASSES_SINGLE
                    CuSource.PHONE_QUEUE -> Contract.CU_SOURCE_PHONE_QUEUE
                    CuSource.FALLBACK_SCAN -> Contract.CU_SOURCE_FALLBACK_SCAN
                },
            )
        }
        val input = FactsInput(
            connected = connected,
            currentName = if (connected) ble.connectedDeviceName.value else null,
            currentMac = if (connected) ble.getLastConnectedMac() else null,
            batteryPercent = ExtHostState.batteryPercent,
            charging = ExtHostState.charging,
            lowBattery = ExtHostState.lowBattery,
            temperatureC = ExtHostState.temperatureC,
            playState = ExtHostState.playState,
            brightnessPercent = ExtHostState.brightnessPercent.takeIf { it >= 0 }
                ?: app.preferenceHelper.getBrightness(),
            queueSize = runCatching { port?.queueSize() ?: 0 }.getOrDefault(0),
            queueCapacity = runCatching { port?.capacity() ?: 0 }.getOrDefault(0),
            queueBlocked = runCatching { port?.hasBlockingMaterial() ?: false }.getOrDefault(false),
            queuePortAvailable = port != null,
            latestCu = latest,
            rows = summary.rows.map {
                FactsDeviceRow(
                    index = it.index,
                    mac = it.mac,
                    name = it.name,
                    sn = it.sn,
                    state = it.state.ordinal + 1,
                    connected = it.connected,
                )
            },
            groupManagedCount = 0,
            generating = genState?.running == true,
            generatePercent = genState?.percent ?: 0,
            transferring = transferring,
            transferPercent = txPercent,
            sent = sent,
        )
        seq++
        return HostFactsBuilder.build(input, seq, System.currentTimeMillis())
    }

    fun latestCu(): CuMeta {
        val ref = runCatching { app.glassesLatestCu.snapshot() }.getOrNull() ?: return HostFactsBuilder.toCuMeta(null)
        val source = when (ref.source) {
            CuSource.GLASSES_SINGLE -> Contract.CU_SOURCE_GLASSES_SINGLE
            CuSource.PHONE_QUEUE -> Contract.CU_SOURCE_PHONE_QUEUE
            CuSource.FALLBACK_SCAN -> Contract.CU_SOURCE_FALLBACK_SCAN
        }
        return HostFactsBuilder.toCuMeta(
            FactsCu(ref.file.name, ref.sizeBytes, ref.updatedAtMs, source)
        )
    }
}
