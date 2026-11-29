package com.asurtr.cuso4__v1.ui.glasses

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.FragmentControlBinding
import com.asurtr.cuso4__v1.glasses.GlassesBlocker
import com.asurtr.cuso4__v1.glasses.GlassesKeepAlivePolicy
import com.asurtr.cuso4__v1.glasses.GlassesKeepAliveStatus
import com.asurtr.cuso4__v1.glasses.GlassesListenMode
import com.asurtr.cuso4__v1.glasses.GlassesPhase
import com.asurtr.cuso4__v1.glasses.GlassesPrefs
import com.asurtr.cuso4__v1.glasses.GlassesSessionController
import com.asurtr.cuso4__v1.glasses.GlassesStatus
import com.asurtr.cuso4__v1.glasses.GlassesVoiceStatus
import com.rokid.cxr.session.PausedReason

/**
 * 手机控制页“眼镜”卡片的**纯状态文案映射**（V2 §13.2）。
 *
 * 不碰 Android：输入 [GlassesStatus]（可能为 null = 会话还没创建），输出 string 资源 id。
 * 错误码/closeReason 只进开发者模式，不在这里显示。
 */
object GlassesCardStatus {

    @StringRes
    fun stateRes(status: GlassesStatus?): Int {
        if (status == null) return R.string.glasses_state_idle
        status.blocker?.let { blocker ->
            return when (blocker) {
                GlassesBlocker.NotInstalled -> R.string.glasses_ai_missing
                GlassesBlocker.VersionTooLow -> R.string.glasses_ai_outdated
                GlassesBlocker.NeedBtPermission -> R.string.glasses_need_bluetooth
                GlassesBlocker.BluetoothOff -> R.string.glasses_bt_off
                GlassesBlocker.NeedAuthorization -> R.string.glasses_need_auth
                is GlassesBlocker.AuthDenied ->
                    if (blocker.canceled) R.string.glasses_auth_canceled else R.string.glasses_need_auth

                GlassesBlocker.AiAppNotConnected -> R.string.glasses_ai_not_connected
                GlassesBlocker.LinkNotReady -> R.string.glasses_link_lost
                is GlassesBlocker.Failed -> R.string.glasses_connect_failed
            }
        }
        return when (status.phase) {
            GlassesPhase.IDLE ->
                if (status.closeReason != null) R.string.glasses_state_closed else R.string.glasses_state_idle

            GlassesPhase.STARTING -> R.string.glasses_state_connecting
            GlassesPhase.STARTED -> R.string.glasses_state_connected
            GlassesPhase.PAUSED -> when (status.pausedReason) {
                PausedReason.AI_ASSIST -> R.string.glasses_state_paused_ai
                PausedReason.BT_DISCONNECTED -> R.string.glasses_state_paused_bt
                null -> R.string.glasses_paused
            }

            GlassesPhase.TERMINATING -> R.string.glasses_state_terminating
        }
    }

    /** P5b：常听档位文案（关 / 后台可听 / 仅前台）。 */
    @StringRes
    fun listenModeRes(mode: GlassesListenMode): Int = when (mode) {
        GlassesListenMode.OFF -> R.string.glasses_keepalive_off
        GlassesListenMode.BACKGROUND -> R.string.glasses_keepalive_bg
        GlassesListenMode.FOREGROUND_ONLY -> R.string.glasses_keepalive_fg
    }
}

/**
 * 控制页“眼镜”卡片绑定（V2 §2.2 C28）。
 *
 * 口径：
 *  · **不主动初始化眼镜会话**：绑定/刷新只读 `glassesOrNull()`；只有点“连接眼镜”才 `app.glasses`；
 *  · 开关写 [GlassesPrefs]（独立文件）；常听/自动熄屏走控制器（要立刻起停音频流/换屏）；
 *  · P5b 追加：保活/权限状态展示 + 引导入口（通知 / 电池优化 / 厂商设置）。
 */
class GlassesCardBinder(
    private val activity: FragmentActivity,
    private val binding: FragmentControlBinding,
    private val owner: LifecycleOwner,
) {

    private val app: CUSO4Application get() = activity.application as CUSO4Application
    private val prefs by lazy { GlassesPrefs(activity) }
    private var observing = false

    /**
     * 程序化设置开关时会**回调** `OnCheckedChangeListener`；这里用同一把“正在渲染”闸门挡住，
     * 避免“render → setChecked → listener → 再 render”的回环（真机上表现为开关闪烁/重复提示）。
     */
    private var rendering = false

    fun bind() {
        (activity as? MainActivity)?.observeGlassesNotices()

        rendering = true
        binding.switchGlassesAutoGen.isChecked = prefs.autoGen
        binding.switchGlassesAutoSend.isChecked = prefs.autoSend
        binding.switchGlassesAllowSwitch.isChecked = prefs.allowGlassesSwitch
        binding.switchGlassesListen.isChecked = prefs.listenEnabled
        binding.switchGlassesAutoSleep.isChecked = prefs.autoSleep
        rendering = false

        // P3c：拍完自动生成，与 autoSend 独立组合；关掉只表示“不自动生成”，已受理的生成不取消。
        binding.switchGlassesAutoGen.setOnCheckedChangeListener { _, checked ->
            val controller = app.glassesOrNull()
            if (controller != null) controller.setAutoGenEnabled(checked) else prefs.autoGen = checked
        }
        binding.switchGlassesAutoSend.setOnCheckedChangeListener { _, checked ->
            prefs.autoSend = checked
        }
        binding.switchGlassesAllowSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.allowGlassesSwitch = checked
        }
        // 常听总开关 = 隐私开关：走控制器（关闭要立刻停音频流并释放引擎）
        binding.switchGlassesListen.setOnCheckedChangeListener { _, checked ->
            if (rendering) return@setOnCheckedChangeListener
            val controller = app.glassesOrNull()
            if (controller != null) controller.setListenEnabled(checked) else prefs.listenEnabled = checked
            render()
        }
        binding.switchGlassesAutoSleep.setOnCheckedChangeListener { _, checked ->
            if (rendering) return@setOnCheckedChangeListener
            val controller = app.glassesOrNull()
            if (controller != null) controller.setAutoSleepEnabled(checked) else prefs.autoSleep = checked
            render()
        }

        binding.btnGlassesConnect.setOnClickListener {
            // 入口点击才懒初始化控制器（普通启动不碰 CXR-L）
            app.glasses.connect(activity)
            observeController()
            render()
        }
        binding.btnGlassesDisconnect.setOnClickListener {
            app.glassesOrNull()?.disconnect()
            render()
        }
        binding.btnGlassesSleep.setOnClickListener {
            app.glassesOrNull()?.requestSleep()
            render()
        }

        binding.btnGlassesNotify.setOnClickListener { requestNotificationPermission() }
        binding.btnGlassesBattery.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.btnGlassesOem.setOnClickListener { openVendorSettingsHelp() }

        observeController()
        render()
        maybeShowKeepAliveGuide()
    }

    /**
     * 首启保活引导（只在“有眼镜会话 + 缺硬性条件 + 没弹过”时弹一次）。
     *
     * 不替用户改系统设置：点“去允许”只跳系统页；点“稍后”什么都不做（卡片上的按钮常在）。
     */
    private fun maybeShowKeepAliveGuide() {
        val controller = app.glassesOrNull() ?: return
        if (prefs.keepAliveGuideShown) return
        runCatching {
            val status = controller.keepAliveSnapshot()
            prefs.keepAliveGuideShown = true
            if (!com.asurtr.cuso4__v1.glasses.GlassesKeepAlivePolicy.needsGuide(status)) return
            androidx.appcompat.app.AlertDialog.Builder(activity)
                .setTitle(R.string.glasses_guide_title)
                .setMessage(R.string.glasses_guide_msg)
                .setPositiveButton(R.string.glasses_guide_ok) { _, _ ->
                    requestNotificationPermission()
                    requestIgnoreBatteryOptimizations()
                }
                .setNegativeButton(R.string.glasses_guide_later, null)
                .show()
        }
    }

    /** 会话一旦创建就观察状态；幂等（Fragment 重建时只保留新 owner 的观察者）。 */
    private fun observeController() {
        val controller = app.glassesOrNull() ?: return
        if (observing) return
        observing = true
        controller.status.observe(owner) { render() }
        // 拍照成功只发 notice、不改变会话状态 ⇒ 最近照片行也要跟着刷新
        controller.notice.observe(owner) { render() }
        // P5b：常听计数 / 保活状态（由控制器的 1 Hz 推进，不额外起定时器）
        controller.voiceStatus.observe(owner) { render() }
        controller.keepAliveStatus.observe(owner) { render() }
    }

    private fun render() {
        val controller = app.glassesOrNull()
        val status = controller?.status?.value
        binding.tvGlassesState.setText(GlassesCardStatus.stateRes(status))

        val connected = status != null && status.phase != GlassesPhase.IDLE
        binding.btnGlassesConnect.isVisible = !connected
        binding.btnGlassesDisconnect.isVisible = connected
        binding.btnGlassesSleep.isVisible = connected

        rendering = true
        binding.switchGlassesAutoGen.isChecked = controller?.isAutoGenEnabled() ?: prefs.autoGen
        binding.switchGlassesListen.isChecked = controller?.isListenEnabled() ?: prefs.listenEnabled
        binding.switchGlassesAutoSleep.isChecked = controller?.isAutoSleepEnabled() ?: prefs.autoSleep
        rendering = false

        renderKeepAlive(controller)
        renderVoice(controller)

        val photo = controller?.lastPhoto()
        if (photo == null || !photo.isFile) {
            binding.tvGlassesLatestPhoto.setText(R.string.glasses_label_photo_none)
        } else {
            val ageSec = ((System.currentTimeMillis() - photo.lastModified()).coerceAtLeast(0L) / 1000L)
            binding.tvGlassesLatestPhoto.text =
                activity.getString(R.string.glasses_label_photo, ageSec)
        }
    }

    /** “后台可常听 / 仅前台 / 常听已关闭” + 电池优化状态；缺什么就露哪个按钮。 */
    private fun renderKeepAlive(controller: GlassesSessionController?) {
        val listenEnabled = controller?.isListenEnabled() ?: prefs.listenEnabled
        val status: GlassesKeepAliveStatus = controller?.keepAliveSnapshot() ?: GlassesKeepAliveStatus(
            notificationsGranted = notificationsGranted(),
            batteryUnrestricted = batteryUnrestricted(),
        )
        val mode = GlassesKeepAlivePolicy.listenMode(listenEnabled, status.serviceRunning)
        val batteryText = activity.getString(
            if (status.batteryUnrestricted) R.string.glasses_perm_battery_on
            else R.string.glasses_perm_battery_off,
        )
        binding.tvGlassesKeepAlive.text = activity.getString(
            R.string.glasses_perm_line_fmt,
            activity.getString(GlassesCardStatus.listenModeRes(mode)),
            batteryText,
        )
        binding.btnGlassesNotify.isVisible = !status.notificationsGranted
        binding.btnGlassesBattery.isVisible = !status.batteryUnrestricted
        binding.btnGlassesOem.isVisible = !prefs.keepAliveOemAck
    }

    /** “唤醒 N 次 · 识别 M 条”（只计数，不含音频/文本）。 */
    private fun renderVoice(controller: GlassesSessionController?) {
        val status: GlassesVoiceStatus = controller?.voiceSnapshot() ?: GlassesVoiceStatus(
            enabled = prefs.listenEnabled,
        )
        binding.tvGlassesVoiceStat.text = activity.getString(
            R.string.glasses_voice_stat_fmt,
            status.kwsHits,
            status.commands,
        )
    }

    private fun notificationsGranted(): Boolean = if (Build.VERSION.SDK_INT >= 33) {
        ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    private fun batteryUnrestricted(): Boolean = runCatching {
        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        power.isIgnoringBatteryOptimizations(activity.packageName)
    }.getOrDefault(false)

    // ── 权限引导（全部直达系统页，不替用户改设置）──────────────────────────

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS,
            )
            return
        }
        openAppNotificationSettings()
    }

    private fun requestIgnoreBatteryOptimizations() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${activity.packageName}"))
        val sent = runCatching { activity.startActivity(direct) }.isSuccess
        if (!sent) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure { toast(R.string.glasses_notice_bg_hint) }
        }
    }

    /** 厂商（MIUI/ColorOS…）额外设置：只能把用户送到应用详情页 + 一句说明。 */
    private fun openVendorSettingsHelp() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${activity.packageName}"))
        val ok = runCatching { activity.startActivity(intent) }.isSuccess
        if (ok) {
            prefs.keepAliveOemAck = true
            app.glassesOrNull()?.acknowledgeOemReminder()
            toast(R.string.glasses_hint_oem)
        } else {
            toast(R.string.glasses_btn_oem)
        }
    }

    private fun openAppNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        runCatching { activity.startActivity(intent) }
            .onFailure { toast(R.string.glasses_perm_notify_off) }
    }

    private fun toast(@StringRes res: Int) {
        Toast.makeText(activity, res, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** 通知权限请求码（系统自己弹；`MainActivity` 只转发蓝牙权限码）。 */
        const val REQUEST_NOTIFICATIONS = 0x6C11
    }
}
