package com.asurtr.cuso4__v1.glasses

import android.content.Context
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import com.asurtr.cuso4__v1.service.GlassesVoiceService

/**
 * 保活的控制器侧接缝（P5b）。
 *
 * 抽接口的理由与 [GlassesSessionIo] 相同：控制器要在 JVM 单测里断言“Started 起服务 /
 * 隐私关停服务 / 启动失败降级”，而 `NotificationManager`/`PowerManager`/`Service` 在
 * 单测里都是桩。
 */
interface GlassesKeepAlivePort {

    /** 实读当前权限/服务状态（不缓存、不猜）。 */
    fun status(): GlassesKeepAliveStatus

    /** 尝试启动常听前台服务；`false` = 系统拒绝 ⇒ 降级为仅前台可用。 */
    fun startService(): Boolean

    fun stopService()
}

/** 生产实现：系统 API 实读 + 启动 [GlassesVoiceService]。 */
class AndroidGlassesKeepAlive(private val context: Context) : GlassesKeepAlivePort {

    override fun status(): GlassesKeepAliveStatus = GlassesKeepAliveStatus(
        notificationsGranted = runCatching {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }.getOrDefault(false),
        batteryUnrestricted = runCatching {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false),
        serviceRunning = GlassesVoiceService.running,
    )

    override fun startService(): Boolean = GlassesVoiceService.start(context)

    override fun stopService() {
        GlassesVoiceService.stop(context)
    }
}
