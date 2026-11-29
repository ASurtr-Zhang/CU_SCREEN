package com.asurtr.cuso4__v1.extension

/** 扩展卡片当前应展示/执行的动作（纯枚举，UI 与单测共用）。 */
enum class ExtAction {
    CHECKING,
    DOWNLOADING,
    WAITING_INSTALL,
    ENABLING,
    UNINSTALLING,
    UPDATE,
    INSTALL,
    ENABLE,
    OPEN,
    UNAVAILABLE,
}

/** 状态 → 动作的唯一判定（纯函数，JVM 可测；UI 只做映射）。 */
object ExtActionPolicy {

    fun actionOf(status: ExtStatus): ExtAction = when {
        status.checking -> ExtAction.CHECKING
        status.downloading -> ExtAction.DOWNLOADING
        status.waitingInstall -> ExtAction.WAITING_INSTALL
        status.pendingEnable -> ExtAction.ENABLING
        status.uninstalling -> ExtAction.UNINSTALLING
        status.updateAvailable -> ExtAction.UPDATE
        status.installable -> ExtAction.INSTALL
        status.installedNotEnabled -> ExtAction.ENABLE
        status.installed -> ExtAction.OPEN
        else -> ExtAction.UNAVAILABLE
    }

    /** 动作是否可点击（进行中的动作按钮禁用）。 */
    fun clickable(action: ExtAction): Boolean = when (action) {
        ExtAction.CHECKING,
        ExtAction.DOWNLOADING,
        ExtAction.WAITING_INSTALL,
        ExtAction.ENABLING,
        ExtAction.UNINSTALLING,
        ExtAction.UNAVAILABLE -> false
        else -> true
    }
}
