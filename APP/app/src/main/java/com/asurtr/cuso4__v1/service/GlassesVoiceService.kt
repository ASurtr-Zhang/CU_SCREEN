package com.asurtr.cuso4__v1.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.R

/**
 * 常听前台服务（P5b）：**保活 + 常驻通知**，不承载业务逻辑。
 *
 * 为什么需要它：
 *  · 用户要求“后台也听”（附录 E 第 1 条）：进程一旦被系统回收，CXR-L 会话与语音管线都没了；
 *    前台服务是 Android 官方允许长期驻留的唯一正当手段；
 *  · 音频流/管线本身挂在 `CUSO4Application.glasses` 上（会话 Started 才会创建），
 *    服务只负责让这个进程活着，并给用户一个**可见、可关**的入口。
 *
 * 前台服务类型 = **`connectedDevice`**，不是 `microphone`：
 *  · 本 APP **不使用手机麦克风**，也不申请 `RECORD_AUDIO`；
 *  · 音频来自 CXR-L 会话（手机 ↔ 眼镜，经蓝牙链路），属于“与外部设备保持连接”的语义；
 *  · `microphone` 类型会强制要求 `RECORD_AUDIO` 运行时权限与 `FOREGROUND_SERVICE_MICROPHONE`，
 *    对一个不录音的 APP 是多余且误导用户的声明。
 *
 * 线程：全部主线程（系统回调）；[running] 供 `GlassesKeepAliveStatus` 只读。
 */
class GlassesVoiceService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // 类型不匹配/权限被撤销时 startForeground 会抛（Android 14 起）
        // —— 这里必须自己收敛，否则进程会带着 running=true 崩掉，卡片“后台可听”就是假的。
        val started = runCatching { startAsForeground() }.isSuccess
        if (!started) {
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.glasses_voice_channel_name),
            // LOW：常驻通知不该响铃/弹窗（用户要的是“知道它在听”，不是被打扰）
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.glasses_voice_channel_desc)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, GlassesVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.glasses_voice_notify_title))
            .setContentText(getString(R.string.glasses_voice_notify_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.glasses_voice_notify_stop), stop)
            .build()
    }

    companion object {
        const val ACTION_START = "com.asurtr.cuso4__v1.glasses.voice.START"
        const val ACTION_STOP = "com.asurtr.cuso4__v1.glasses.voice.STOP"

        const val CHANNEL_ID = "glasses_voice"
        const val NOTIFICATION_ID = 0x6B21

        /**
         * 服务是否在跑（只读镜像）。
         *
         * 在 [start] 成功时就置 true（不等 `onStartCommand`），这样控制器发起后立刻查
         * `GlassesKeepAliveStatus` 不会看到“刚起还没起”的假降级；服务真被系统杀掉时
         * `onDestroy` 会复位。
         */
        @Volatile
        var running: Boolean = false
            private set

        /**
         * 启动常听前台服务。
         *
         * @return false = 系统拒绝（Android 12+ 后台启动前台服务限制 / 权限缺失）⇒ 调用方降级。
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, GlassesVoiceService::class.java).setAction(ACTION_START)
            val ok = runCatching { ContextCompat.startForegroundService(context, intent) }.isSuccess
            if (ok) running = true
            return ok
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, GlassesVoiceService::class.java)) }
            running = false
        }
    }
}
