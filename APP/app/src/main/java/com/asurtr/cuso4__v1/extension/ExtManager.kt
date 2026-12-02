package com.asurtr.cuso4__v1.extension

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.net.ReleaseApi
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 眼镜扩展**增量包**管理器（宿主侧，E2-C3 完整状态机）：
 * 检查 → 下载（带进度）→ 等待系统安装 → 已安装未启用 → 启用中 → 已连接；
 * 另有更新、卸载中、失败重试。下载走服务器 manifest 的 sha256 校验，安装交给系统安装器。
 *
 * 线程：PM/IO/网络在 IO 线程；状态 postValue；超时用主线程 Handler（安装/启用/卸载兜底）。
 */
class ExtManager(private val app: CUSO4Application) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())

    private val _status = MutableLiveData(ExtStatus())
    val status: LiveData<ExtStatus> = _status

    @Volatile private var latest: ReleaseApi.Manifest? = null
    @Volatile private var busy = false

    private var current = ExtStatus()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val changed = intent?.data?.schemeSpecificPart
            if (changed == null || changed == ExtPackage.PACKAGE) refresh()
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(app, packageReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    // ── 对外动作 ─────────────────────────────────────────────────────────

    fun refresh() {
        if (busy) return
        busy = true
        publish(checking = true, errorRes = 0)
        scope.launch {
            var error = 0
            try {
                detectInstalled()
                queryLatest()
            } catch (_: Throwable) {
                error = R.string.ext_state_failed
            } finally {
                busy = false
                publish(checking = false, errorRes = error)
            }
        }
    }

    fun installOrUpdate() {
        if (busy) return
        val manifest = latest ?: run {
            publish(errorRes = R.string.ext_state_not_ready)
            return
        }
        val path = ExtPackage.relativePath(app.serverClient.baseUrl, manifest.url) ?: run {
            publish(errorRes = R.string.ext_state_failed)
            return
        }
        busy = true
        publish(downloading = true, downloadPercent = 0, errorRes = 0)
        scope.launch {
            var error = 0
            try {
                val dir = File(app.cacheDir, ExtPackage.CACHE_DIR)
                if (!dir.exists() && !dir.mkdirs()) {
                    error = R.string.ext_state_failed
                } else {
                    val apk = File(dir, ExtPackage.CACHE_FILE)
                    val expected = manifest.sha256
                    val downloaded = downloadTo(path, manifest.size, apk)
                    if (!downloaded) {
                        error = R.string.ext_state_failed
                    } else if (expected != null && !sha256File(apk).equals(expected, ignoreCase = true)) {
                        error = R.string.ext_state_failed
                    } else if (!ExtInstaller.install(app, apk)) {
                        error = R.string.ext_state_failed
                    }
                }
            } catch (_: Throwable) {
                error = R.string.ext_state_failed
            } finally {
                busy = false
                if (error == 0) {
                    publish(downloading = false, waitingInstall = true)
                    scheduleInstallTimeout()
                } else {
                    publish(downloading = false, downloadPercent = -1, errorRes = error)
                }
            }
        }
    }

    /**
     * 流式下载到文件：**每块 512KB 的闭区间 Range 请求**，边收边写盘。
     *
     * 为什么必须流式：ext 包已达 100MB+，整包 `getBytes()` 会一次分配 115MB
     * ⇒ 真机 OOM（2026-11-22 实测；MIUI 上报 `Failed to allocate a 115489983 byte allocation`）。
     */
    private suspend fun downloadTo(path: String, totalBytes: Long?, dest: File): Boolean {
        val total = totalBytes ?: return false
        if (total <= 0L) return false
        runCatching { if (dest.exists()) dest.delete() }
        var offset = 0L
        var ok = true
        dest.outputStream().use { out ->
            while (offset < total) {
                val end = (offset + CHUNK_BYTES - 1).coerceAtMost(total - 1)
                val chunk = try {
                    app.serverClient.getBytes(path, auth = false, rangeFrom = offset, rangeTo = end)
                } catch (_: Throwable) {
                    ok = false
                    break
                }
                if (chunk.isEmpty()) {
                    ok = false
                    break
                }
                out.write(chunk)
                offset += chunk.size
                val pct = ((offset * 100L) / total).toInt().coerceIn(0, 100)
                publish(downloadPercent = pct)
            }
        }
        return ok && offset >= total && dest.length() == total
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 启用扩展：拉起 ext Gateway → 等待 attach 回灌（超时给失败提示）。 */
    /** 启用扩展：拉起 ext Gateway → 等待 attach 回执（超时给失败提示）。 */
    fun enable() {
        // 已经 attach 时再点“打开扩展”不能再挂 pending：否则永远等不到第二次 attach。
        if (current.connected) {
            open()
            return
        }
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        publish(enabled = true, pendingEnable = true, errorRes = 0)
        val intent = Intent(ExtPackage.ENABLE_ACTION).apply {
            setPackage(ExtPackage.PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            publish(pendingEnable = false, errorRes = R.string.ext_state_failed)
        }
        handler.removeCallbacks(enableTimeout)
        handler.postDelayed(enableTimeout, ENABLE_TIMEOUT_MS)
    }

    /** 已启用/已连接时只打开扩展入口，不重新走 pendingEnable。 */
    fun open() {
        handler.removeCallbacks(enableTimeout)
        publish(pendingEnable = false, errorRes = 0)
        val intent = Intent(ExtPackage.ENABLE_ACTION).apply {
            setPackage(ExtPackage.PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            publish(errorRes = R.string.ext_state_failed)
        }
    }

    fun disable() {
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        publish(connected = false, pendingEnable = false)
    }

    fun requestUninstall() {
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        publish(uninstalling = true, errorRes = 0)
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:${ExtPackage.PACKAGE}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            publish(uninstalling = false, errorRes = R.string.ext_state_failed)
        }
        handler.removeCallbacks(uninstallTimeout)
        handler.postDelayed(uninstallTimeout, UNINSTALL_TIMEOUT_MS)
    }

    fun onExtAttached(info: com.fllab.cuso4.contract.ProtocolInfo?) {
        handler.removeCallbacks(enableTimeout)
        current = current.copy(connected = true, enabled = true, pendingEnable = false, errorRes = 0)
        _status.postValue(current)
    }

    fun onExtDetached() {
        current = current.copy(connected = false)
        _status.postValue(current)
    }

    // ── 内部 ─────────────────────────────────────────────────────────────

    private fun detectInstalled() {
        val info = runCatching {
            app.packageManager.getPackageInfo(ExtPackage.PACKAGE, 0)
        }.getOrNull()
        val versionCode = info?.longVersionCode?.toInt() ?: -1
        val enabled = versionCode > 0 &&
            prefs.getBoolean(KEY_ENABLED, false) &&
            info?.applicationInfo?.enabled == true
        current = current.copy(
            installedVersionCode = versionCode,
            installedVersionName = info?.versionName,
            enabled = enabled,
            waitingInstall = if (versionCode > 0) false else current.waitingInstall,
            uninstalling = if (versionCode <= 0) false else current.uninstalling,
        )
    }

    private suspend fun queryLatest() {
        val manifest = runCatching {
            ReleaseApi.latest(
                client = app.serverClient,
                classCode = ReleaseApi.CLASS_APP,
                product = ExtPackage.PRODUCT,
                channel = ExtPackage.CHANNEL,
            )
        }.getOrNull()
        latest = manifest
        current = current.copy(
            latestVersionName = manifest?.ver,
            latestSizeBytes = manifest?.size ?: 0L,
        )
    }

    private fun publish(
        checking: Boolean = current.checking,
        downloading: Boolean = current.downloading,
        downloadPercent: Int = current.downloadPercent,
        waitingInstall: Boolean = current.waitingInstall,
        pendingEnable: Boolean = current.pendingEnable,
        uninstalling: Boolean = current.uninstalling,
        enabled: Boolean = current.enabled,
        connected: Boolean = current.connected,
        errorRes: Int = current.errorRes,
    ) {
        current = current.copy(
            checking = checking,
            downloading = downloading,
            downloadPercent = downloadPercent,
            waitingInstall = waitingInstall,
            pendingEnable = pendingEnable,
            uninstalling = uninstalling,
            enabled = enabled,
            connected = connected,
            errorRes = errorRes,
        )
        _status.postValue(current)
    }

    private val enableTimeout = Runnable {
        if (current.pendingEnable && !current.connected) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            publish(pendingEnable = false, errorRes = R.string.ext_state_failed)
        }
    }
    private val uninstallTimeout = Runnable {
        if (current.uninstalling) publish(uninstalling = false)
    }
    private val installTimeout = Runnable {
        if (current.waitingInstall) publish(waitingInstall = false)
    }

    private fun scheduleInstallTimeout() {
        handler.removeCallbacks(installTimeout)
        handler.postDelayed(installTimeout, INSTALL_TIMEOUT_MS)
    }


    private companion object {
        const val PREFS = "glasses_ext"
        const val KEY_ENABLED = "enabled"
        const val CHUNK_BYTES = 512 * 1024
        const val ENABLE_TIMEOUT_MS = 10_000L
        const val UNINSTALL_TIMEOUT_MS = 60_000L
        const val INSTALL_TIMEOUT_MS = 120_000L
    }
}
