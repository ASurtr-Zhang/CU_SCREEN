package com.asurtr.cuso4__v1.extension

/**
 * 眼镜扩展增量包的状态快照（UI 只读）。
 *
 * 纯数据 + 派生判断，不碰 Android API ⇒ 可直接 JVM 单测。
 * 状态机覆盖：检查 → 下载（带进度）→ 等待系统安装 → 已安装未启用 → 启用中 → 已连接；
 * 另有更新、卸载中、失败重试。用户文案用资源 id，管理器不带字面量（文案门禁口径）。
 */
data class ExtStatus(
    val installedVersionCode: Int = -1,
    val installedVersionName: String? = null,
    val latestVersionName: String? = null,
    val latestSizeBytes: Long = 0L,
    val enabled: Boolean = false,
    val connected: Boolean = false,
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val downloadPercent: Int = -1,
    val waitingInstall: Boolean = false,
    val pendingEnable: Boolean = false,
    val uninstalling: Boolean = false,
    val errorRes: Int = 0,
) {
    /** 已安装（versionCode > 0；-1 = 未安装）。 */
    val installed: Boolean get() = installedVersionCode > 0

    /** 服务器上有可用新版本（按 semver 比较；解析失败一律不提示更新）。 */
    val updateAvailable: Boolean
        get() = installed && ExtVersion.isNewer(latestVersionName, installedVersionName)

    /** 未安装且服务器上有可分发版本。 */
    val installable: Boolean get() = !installed && remoteAvailable

    /** 服务器是否有可分发版本（与本地是否安装无关）。 */
    val remoteAvailable: Boolean get() = !latestVersionName.isNullOrBlank()

    /** 已安装但用户尚未「启用」。 */
    val installedNotEnabled: Boolean get() = installed && !enabled

    /** 任一进行中状态。 */
    val busy: Boolean
        get() = checking || downloading || waitingInstall || pendingEnable || uninstalling

    /** UI 主按钮是否应可点（安装/更新/启用/打开）。 */
    val actionEnabled: Boolean get() = !busy && (remoteAvailable || installed)
}
