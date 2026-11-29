package com.asurtr.cuso4__v1.extension

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * 用系统安装器安装增量包（APK 已在宿主 cache 下，经 FileProvider 授临时读权限）。
 *
 * 为什么不用 PackageInstaller 会话：本增量包是"用户主动点安装"的普通侧载包，
 * 系统安装器确认框是产品预期；FileProvider + ACTION_VIEW 的路径最短、失败面最小。
 * 宿主已声明 REQUEST_INSTALL_PACKAGES（Manifest），未授予时系统会引导用户去设置。
 */
object ExtInstaller {

    private const val MIME_APK = "application/vnd.android.package-archive"

    /** 拉起系统安装器；返回 false 表示没有可处理该 Intent 的安装器。 */
    fun install(app: Application, apk: File): Boolean {
        if (!apk.exists() || apk.length() <= 0L) return false
        val authority = "${app.packageName}.fileprovider"
        val uri: Uri = runCatching {
            FileProvider.getUriForFile(app, authority, apk)
        }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME_APK)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            app.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
