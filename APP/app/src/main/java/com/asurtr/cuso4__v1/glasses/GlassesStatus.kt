package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.ui.device.PairedState
import com.rokid.cxr.session.CloseReason
import com.rokid.cxr.session.PausedReason
import com.rokid.cxr.session.SessionErrorCode

/**
 * 眼镜会话的五态（DESIGN_眼镜集成_V2 §4.1）。
 *
 * 与 SDK 的 `SessionState` 同名同义，但**不直接把 SDK 枚举暴露给界面**：
 *  · `Terminating` 是 SDK 回调与 `close()` 之间的过渡态；
 *  · 所有迁移都必须经过 [GlassesPhaseMachine]（纯函数，可 JVM 单测）。
 */
enum class GlassesPhase { IDLE, STARTING, STARTED, PAUSED, TERMINATING }

/**
 * “还没到 Idle 的下一步”统一用阻断原因表达（V2 §4.1），不把五态污染成十几个状态。
 *
 * 这些值只用于手机端诊断/卡片；眼镜屏上永远不显示错误码。
 */
sealed interface GlassesBlocker {
    data object NotInstalled : GlassesBlocker
    data object VersionTooLow : GlassesBlocker
    data object NeedBtPermission : GlassesBlocker
    data object BluetoothOff : GlassesBlocker
    data object NeedAuthorization : GlassesBlocker
    data class AuthDenied(val canceled: Boolean) : GlassesBlocker
    data object AiAppNotConnected : GlassesBlocker
    data object LinkNotReady : GlassesBlocker
    data class Failed(val code: SessionErrorCode?) : GlassesBlocker
}

/** `connect()` 的同步返回：调用方据此决定显示“授权中/连接中/被拦下”。 */
sealed interface GlassesStart {
    data object Authorizing : GlassesStart
    data object Connecting : GlassesStart
    data class Blocked(val blocker: GlassesBlocker) : GlassesStart
    data class Failed(val code: SessionErrorCode?) : GlassesStart
}

/**
 * 手机端可观察的会话快照（P0 只给开发者入口/诊断使用；P1 的“眼镜”卡片 observe 同一对象）。
 *
 * **不含 token、不含 SDK message、不含文件路径**（V2 §9.3）。
 * [devDetail] 只有 `DeveloperMode.isEnabled()` 时才允许被界面拼进提示。
 */
data class GlassesStatus(
    val phase: GlassesPhase = GlassesPhase.IDLE,
    val blocker: GlassesBlocker? = null,
    val closeReason: CloseReason? = null,
    val sinceMs: Long = 0L,
    val deviceName: String? = null,
    val lastError: SessionErrorCode? = null,
    /** P2 手机卡片：`Paused` 的原因（AI 占用 / 蓝牙断开）；其他相位为 null。 */
    val pausedReason: PausedReason? = null,
    val devDetail: String? = null,
)

/** 用户可见短提示（≤20 字、无技术词）。[devDetail] 只进开发者模式。 */
data class GlassesNotice(
    @StringRes val textRes: Int,
    val devDetail: String? = null,
    /** 文案占位符实参（例如“已加入队列（第 3 项）”；默认空 = 无占位符）。 */
    val textArgs: List<Any> = emptyList(),
)

/**
 * 「已配对」一行在眼镜侧的**只读快照**（不含 Activity 作用域的 ViewModel 引用）。
 *
 * [state] 直接复用 `DeviceStates.resolve` 的结论（S1~S6），眼镜层不重算判定。
 * [index] 是**最近使用序**的 1 基编号（与手机设备页一致）。
 */
data class GlassesPairedDevice(
    val index: Int,
    val mac: String,
    val name: String,
    val sn: Long = 0L,
    val state: PairedState = PairedState.S1,
    val connected: Boolean = false,
)

/**
 * 眼镜屏“设备 N 台 / 当前设备 / 已配对列表”的数据快照。
 *
 * **唯一写入者 = `DeviceViewModel.recomputePairedRows()`**（V2 §3.1：设备次序/状态一律来自
 * 手机端既有事实源）。眼镜层只读它，不直接读 `BLEClient`/`PreferenceHelper`，也不自己做设备判定。
 */
data class GlassesDeviceSummary(
    val total: Int = 0,
    val currentName: String? = null,
    val currentMac: String? = null,
    val connected: Boolean = false,
    /** 已配对列表（最近使用序；只读镜像） */
    val rows: List<GlassesPairedDevice> = emptyList(),
) {
    /** 当前连接设备在列表中的行（不在列表时为 null）。 */
    fun currentRow(): GlassesPairedDevice? =
        rows.firstOrNull { it.connected } ?: rows.firstOrNull {
            currentMac != null && it.mac.equals(currentMac, ignoreCase = true)
        }

    /** 最近使用的一台（列表首项；用于未连接屏的“最近 …”）。 */
    fun mostRecentRow(): GlassesPairedDevice? = rows.firstOrNull()
}

/**
 * 进程级只读镜像：`DeviceViewModel.recomputePairedRows()` 每次重算后写入。
 *
 * 用普通 object 而不是把 Activity 作用域的 ViewModel 传进眼镜层：
 *  · 眼镜会话是 Application 级单例，不能持有 ViewModel（会泄漏 Activity）；
 *  · 写入者仍然只有 `DeviceViewModel`（Read-only mirror，符合 V2 §3.2 R6 的同类做法）。
 */
object GlassesDeviceFacts {

    @Volatile
    var summary: GlassesDeviceSummary = GlassesDeviceSummary()
        private set

    /** 数据变化监听（单会话；主线程调用）。P0 只用于“设备数/当前设备”重渲染。 */
    @Volatile
    var listener: (() -> Unit)? = null

    fun update(value: GlassesDeviceSummary) {
        if (summary == value) return
        summary = value
        listener?.invoke()
    }

    /** 测试/会话释放用：清回空快照。 */
    fun reset() {
        update(GlassesDeviceSummary())
    }
}
