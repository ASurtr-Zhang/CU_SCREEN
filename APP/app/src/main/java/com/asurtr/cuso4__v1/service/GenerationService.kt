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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.R

/**
 * **生成期间的前台服务**（P4）—— 只做三件事：保住进程、显示进度、允许从通知栏取消。
 *
 * ## 为什么需要它
 * 生成是长任务。没有前台服务时，用户切走/锁屏后系统随时可能把进程收掉，
 * 生成会**在中途消失**（磁盘上留半成品，还得靠启动清理兜）。挂上前台通知后：
 *  · 进程在生成期间不会被当作"可回收的后台进程"；
 *  · 用户能在通知栏看到进度（也顺便知道 App 在忙什么）；
 *  · 通知上有"取消"按钮 ⇒ 不用切回 App 也能停（走 [GenerationController.cancel]）。
 *
 * ## 它**不**做什么
 * 不持有生成逻辑、不做 IPC、不重启任务 —— 生成跑在 [GenerationController] 的应用级作用域里，
 * 这个服务只是"把这次的忙活告诉系统"。因此即使服务被系统短暂重启，也不会重复生成。
 */
class GenerationService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                GenerationController.cancel("通知栏取消")
                stopNow()
                return START_NOT_STICKY
            }

            else -> {
                val label = intent?.getStringExtra(EXTRA_LABEL).orEmpty()
                startForegroundSafely(label, percent = 0)
                // V4.9.17: 屏幕熄灭后 CPU 会被停 ⇒ 生成"跑一半就不动了"。前台服务只保进程优先级,
                // 保不住 CPU ⇒ 必须自己持一把 PARTIAL_WAKE_LOCK（结束/销毁即释放）。
                acquireWakeLock()
                // FGS 竞态兜底：生成可能在"服务已创建、本方法还没跑完"的窗口内就结束并调用了 stop()。
                // 那种情况下 stop() 不能直接 stopSelf（startForeground 尚未完成，Android 12+ 会抛
                // ForegroundServiceDidNotStartInTimeException 崩溃），只能挂起停服务请求，由这里在
                // **startForeground() 之后** 完成收尾 —— 既满足系统要求，也不残留通知/服务。
                if (consumePendingStop()) stopNow()
                return START_NOT_STICKY
            }
        }
    }

    /** 进度更新（由 [GenerationController] 调用；通知没挂起来时静默跳过） */
    private fun notify(percent: Int, label: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(label, percent)) }
    }

    private fun startForegroundSafely(label: String, percent: Int) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)
        val notification = buildNotification(label, percent)
        runCatching {
            // minSdk=31 ⇒ 恒走带 type 的三参版本（V4.11.16 去掉无谓的 Q 判定）
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }.onFailure {
            // 通知权限被拒 / 系统拒绝前台服务: **不能让生成失败** —— 退化成"没有通知的普通服务"
            android.util.Log.w(TAG, "前台服务启动失败（生成继续, 只是没有通知）: ${it.javaClass.simpleName}")
        }
        // 标记"startForeground 已尝试过"：即使在 onFailure 分支也要置位，否则 stop() 会永远
        // 把请求挂起（等于服务停不掉）；这种情况下系统本来就会因 FGS 超时收走服务。
        foregroundStarted = true
    }

    /**
     * 真正收尾：释放唤醒锁 + 撤通知 + 停服务（幂等；[stop] 与 onStartCommand 的挂起停请求共用）。
     */
    internal fun stopNow() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    /**
     * 生成期间持有 **PARTIAL_WAKE_LOCK**（屏幕可以灭，CPU 必须跑）。
     *
     * 没它的时候: 用户锁屏或切后台后，系统很快进入 Doze/挂起 ⇒ 生成停在某一格不再前进
     * （用户报障"后台生成一半后停下来"）。前台服务只保证**进程优先级**，不保证 CPU 有得跑。
     *
     * - [WAKE_LOCK_TIMEOUT_MS] 是**兜底**: 万一收尾路径没走到，锁也会自己过期，不至于一直耗电;
     * - 拿不到锁（个别 ROM 限制）只记日志 —— **绝不让生成因此失败**;
     * - 非引用计数（`setReferenceCounted(false)`）⇒ acquire/release 成对调用不会互相抵消出错。
     */
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (pm == null) {
                android.util.Log.w(TAG, "拿不到 PowerManager（生成继续, 但锁屏后可能被挂起）")
                return
            }
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
            android.util.Log.i(TAG, "已持有唤醒锁 ${WAKE_LOCK_TAG}（最长 ${WAKE_LOCK_TIMEOUT_MS / 60_000} 分钟）")
        }.onFailure {
            android.util.Log.w(TAG, "唤醒锁获取失败（生成继续, 但锁屏后可能被挂起）: ${it.javaClass.simpleName}")
        }
    }

    /** 释放唤醒锁（幂等） */
    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
        android.util.Log.i(TAG, "已释放唤醒锁")
    }

    private fun buildNotification(label: String, percent: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, GenerationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.gen_notification_title))
            .setContentText(if (label.isEmpty()) getString(R.string.gen_notification_text) else label)
            .setProgress(100, percent.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.cancel), cancel)
            .build()
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.gen_notification_channel),
                NotificationManager.IMPORTANCE_LOW          // 生成不是"要紧事", 别响铃
            ).apply { description = getString(R.string.gen_notification_text) }
        )
    }

    companion object {
        private const val TAG = "GenerationService"
        private const val CHANNEL_ID = "cu_generation"
        private const val NOTIFICATION_ID = 0x6375      // "cu"
        private const val ACTION_CANCEL = "com.asurtr.cuso4__v1.action.CANCEL_GENERATION"
        private const val EXTRA_LABEL = "label"

        /** 唤醒锁名（`adb shell dumpsys power` 里能看到） */
        private const val WAKE_LOCK_TAG = "CUSO4:generation"

        /** 唤醒锁兜底超时: 30 分钟（正常生成远短于它; 收尾漏了也不至于一直耗电） */
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60_000L

        @Volatile
        private var started = false

        /**
         * **挂起的停服务请求**（FGS 竞态兜底）。
         *
         * 背景（2026-11-11 真机复现的崩溃）：生成任务可能极快（单图 20~55ms）结束，`stop()` 在
         * 服务还没走完 `onStartCommand` → `startForeground()` 时就被调用。旧实现直接
         * `stopForeground + stopSelf` ⇒ 服务在 `startForeground()` 之前被销毁，Android 12+ 抛
         * `ForegroundServiceDidNotStartInTimeException` 崩溃。
         *
         * 现在的口径：服务没就绪（尚未创建 / `startForeground` 未完成）时**只挂起请求**，
         * 由 `onStartCommand` 在 `startForeground()` 之后调用 [consumePendingStop] 收尾。
         */
        @Volatile
        private var pendingStop = false

        /** 生成开始：挂前台服务（失败不影响生成） */
        fun start(context: Context, label: String) {
            started = true
            pendingStop = false
            val intent = Intent(context, GenerationService::class.java).putExtra(EXTRA_LABEL, label)
            // minSdk=31 ⇒ 恒走 startForegroundService（V4.11.16 去掉无谓的 O 判定）
            runCatching { context.startForegroundService(intent) }.onFailure { android.util.Log.w(TAG, "启动前台服务失败: ${it.javaClass.simpleName}") }
        }

        /** 进度更新：通过服务实例刷新通知（服务没起来就什么也不做） */
        fun update(context: Context, percent: Int) {
            if (!started) return
            val svc = instance ?: return
            svc.notify(percent, "")
        }

        /**
         * 生成结束（成功/失败/取消都调）。
         *
         * **不能无条件 [GenerationService.stopNow]**：见 [pendingStop] 的竞态说明。
         */
        fun stop() {
            started = false
            val svc = instance
            if (svc == null || !svc.foregroundStarted) {
                // 服务还没创建 / 还没完成 startForeground ⇒ 挂起，等 onStartCommand 收尾
                pendingStop = true
                return
            }
            svc.stopNow()
        }

        /** 取走挂起的停服务请求（onStartCommand 在 startForeground 之后调用） */
        internal fun consumePendingStop(): Boolean {
            val pending = pendingStop
            if (pending) pendingStop = false
            return pending
        }

        /** 当前存活的实例（由服务自己在 onCreate/onDestroy 维护） */
        @Volatile
        private var instance: GenerationService? = null

        internal fun attach(service: GenerationService) {
            instance = service
        }

        internal fun detach(service: GenerationService) {
            if (instance === service) instance = null
        }
    }

    /** 存活的唤醒锁（服务自己持有; 释放点唯一 = [onDestroy]/[releaseWakeLock]） */
    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * `startForeground()` 是否已走完 —— [stop] 据此判断能否安全收尾（见伴生对象的 pendingStop 说明）。
     */
    @Volatile
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        foregroundStarted = false
        attach(this)
    }

    override fun onDestroy() {
        foregroundStarted = false
        pendingStop = false
        releaseWakeLock()
        detach(this)
        super.onDestroy()
    }
}
