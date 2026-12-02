package com.asurtr.cuso4__v1.extension

import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.DeviceFacts
import com.fllab.cuso4.contract.DeviceRow
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.CuMeta
import com.fllab.cuso4.contract.ErrorCode

/**
 * E2-B facts 组装（纯函数，JVM 可测）：把宿主进程内的只读事实
 * （设备摘要/电量/温度/播放/亮度/队列/最新 `.cu`）映射成 AIDL `DeviceFacts`。
 * 快照语义：`seq` 单调递增、`generatedAtMs` 取当前时间；未知数值保持 -1/NaN。
 */
data class FactsDeviceRow(
    val index: Int,
    val mac: String?,
    val name: String?,
    val sn: Long,
    val state: Int,
    val connected: Boolean,
)

data class FactsCu(
    val displayName: String?,
    val sizeBytes: Long,
    val updatedAtMs: Long,
    val source: Int,
)

data class FactsInput(
    val connected: Boolean = false,
    val currentName: String? = null,
    val currentMac: String? = null,
    val batteryPercent: Int = Contract.UNKNOWN_VALUE,
    val charging: Int = Contract.CHARGING_UNKNOWN,
    val lowBattery: Boolean = false,
    val temperatureC: Float = Float.NaN,
    val playState: Int = Contract.PLAY_UNKNOWN,
    val brightnessPercent: Int = Contract.UNKNOWN_VALUE,
    val queueSize: Int = 0,
    val queueCapacity: Int = 0,
    val queueBlocked: Boolean = false,
    val queuePortAvailable: Boolean = false,
    val latestCu: FactsCu? = null,
    val rows: List<FactsDeviceRow> = emptyList(),
    val groupManagedCount: Int = 0,
    val generating: Boolean = false,
    val generatePercent: Int = 0,
    val transferring: Boolean = false,
    val transferPercent: Int = 0,
    val sent: Boolean = false,
)

object HostFactsBuilder {

    /** @param seq 调用方维护的单调序号；@param nowMs epoch ms。 */
    fun build(input: FactsInput, seq: Long, nowMs: Long): DeviceFacts {
        val facts = DeviceFacts().apply {
            this.seq = seq
            generatedAtMs = nowMs
            connected = input.connected
            currentName = input.currentName
            currentMac = input.currentMac
            batteryPercent = input.batteryPercent
            charging = input.charging
            lowBattery = if (input.lowBattery) 1 else 0
            temperatureC = input.temperatureC
            playState = input.playState
            brightnessPercent = input.brightnessPercent
            generating = input.generating
            generatePercent = input.generatePercent.coerceIn(0, 100)
            generated = input.latestCu != null
            transferring = input.transferring
            transferPercent = input.transferPercent.coerceIn(0, 100)
            sent = input.sent
            latestFileAgeSec = if (input.latestCu == null || nowMs <= input.latestCu.updatedAtMs) {
                Contract.UNKNOWN_VALUE
            } else {
                ((nowMs - input.latestCu.updatedAtMs) / 1000L).toInt().coerceAtLeast(0)
            }
            latestCu = toCuMeta(input.latestCu)
            queueSize = input.queueSize
            queueCapacity = input.queueCapacity
            queueBlocked = input.queueBlocked
            queuePortAvailable = input.queuePortAvailable
            groupManagedCount = input.groupManagedCount
            devices = input.rows.take(Contract.MAX_DEVICES).map { r ->
                DeviceRow().apply {
                    index = r.index
                    mac = r.mac
                    name = r.name
                    sn = r.sn.takeIf { it > 0L }?.toString()
                    state = r.state.coerceIn(Contract.DEVICE_STATE_MIN, Contract.DEVICE_STATE_MAX)
                    connected = r.connected
                    batteryPercent = Contract.UNKNOWN_VALUE
                    groupManaged = false
                    remoteExecuting = false
                }
            }.toTypedArray()
        }
        return facts
    }

    /** 最新 `.cu` 的跨进程只读元数据：**path 恒空**（跨进程安全约定）。 */
    fun toCuMeta(cu: FactsCu?): CuMeta {
        if (cu == null) return ContractDefaults.emptyCuMeta()
        return CuMeta().apply {
            present = true
            displayName = cu.displayName
            path = ""
            sizeBytes = cu.sizeBytes
            updatedAtMs = cu.updatedAtMs
            records = 0
            durationMs = 0L
            valid = cu.sizeBytes > 0L
            source = cu.source
            generator = null
            errorCode = ErrorCode.OK.code
        }
    }
}
