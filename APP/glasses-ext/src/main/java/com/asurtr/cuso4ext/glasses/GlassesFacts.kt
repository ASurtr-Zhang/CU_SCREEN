package com.asurtr.cuso4ext.glasses

/** 播放状态（迁移自宿主 `GlassesStatusAggregator`）。 */
enum class GlassesPlayState { UNKNOWN, IDLE, PLAYING, PAUSED }

/**
 * 眼镜屏数据快照（E2-D3-b 迁移；宿主 `GlassesStatusAggregator` 的只读投影）。
 *
 * `fileStatus` 派生依赖宿主字符串资源，本轮不迁；由 ext 的屏渲染层后续自行映射。
 */
data class GlassesFacts(
    val connected: Boolean = false,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    val lowBattery: Boolean = false,
    val playState: GlassesPlayState = GlassesPlayState.UNKNOWN,
    val brightnessPercent: Int = 50,
    val temperatureC: Float? = null,
    val generating: Boolean = false,
    val generatePercent: Int = 0,
    val generated: Boolean = false,
    val transferring: Boolean = false,
    val transferPercent: Int = 0,
    val sent: Boolean = false,
    val latestFileAgeSec: Long? = null,
    val queueSize: Int = 0,
    val queueCapacity: Int = 0,
    val queueBlocked: Boolean = false,
    val queuePortAvailable: Boolean = false,
) {
    /** 状态屏“文件状态”四态（既有 facts 的只读派生，规则在 [GlassesFileStatus.resolve]）。 */
    val fileStatus: GlassesFileStatus
        get() = GlassesFileStatus.resolve(generating, generated, sent)
}
