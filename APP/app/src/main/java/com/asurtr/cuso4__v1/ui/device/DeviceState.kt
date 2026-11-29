package com.asurtr.cuso4__v1.ui.device

import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.ble.PairedDevice

/**
 * 「已配对」条目的六种状态（需求 `REQ_设备页重构_配对模型_组远控_V1.md` **§14**，现行口径；
 * §13 的五状态版已作废）。
 *
 * | 状态 | 已配对 | 已发现(BLE) | 已连接 | 有组管理 | 界面 |
 * |---|---|---|---|---|---|
 * | S1 | ✓ | ✗ | ✗ | ✗ | 灰 "未在范围内" |
 * | S2 | ✓ | ✓ | ✗ | ✗ | "可连接" |
 * | S3 | ✓ | ✓ | ✓ | ✗ | 高亮 "已连接" |
 * | S4 | ✓ | ✓ | ✗ | ✓ | 黄 "组管理中 · 被远控" |
 * | S5 | ✓ | ✗ | ✗ | ✓ | 黄+灰 "离线 · 组管理中" |
 * | S6 | ✓ | ✓ | ✓ | ✓ | 红 "正在被远控占用" |
 *
 * 判定顺序刻意写成"先组管理、后普通"：组管理期间本地控制被禁用（§2.3/§14.1），
 * 不能因为"恰好还连着"就退化成 S3 允许用户操作。
 */
enum class PairedState { S1, S2, S3, S4, S5, S6 }

object DeviceStates {

    /**
     * 六状态判定（纯函数，单测直接覆盖）。
     *
     * @param discovered BLE 可达（扫描到；不是服务器在线状态）
     * @param connected 当前连接的就是这台
     * @param groupManaged 这台设备在"我的组"里（按实测 SN 匹配）
     * @param remoteExecuting 仲裁器正在执行组远控指令，且目标就是这台
     */
    fun resolve(
        discovered: Boolean,
        connected: Boolean,
        groupManaged: Boolean,
        remoteExecuting: Boolean
    ): PairedState {
        if (groupManaged) {
            // S6 是远控执行期瞬态：必须真的占着链路；只"有组管理"是 S4/S5
            if (connected && remoteExecuting) return PairedState.S6
            if (!discovered) return PairedState.S5
            return PairedState.S4
        }
        return when {
            connected -> PairedState.S3
            discovered -> PairedState.S2
            else -> PairedState.S1
        }
    }

    /** 条目副标题（UI_COPY §2） */
    fun subtitleRes(state: PairedState): Int = when (state) {
        PairedState.S1 -> R.string.device_state_s1_not_found
        PairedState.S2 -> R.string.device_state_s2_available
        PairedState.S3 -> R.string.device_state_s3_connected
        PairedState.S4 -> R.string.device_state_s4_group_managed
        PairedState.S5 -> R.string.device_state_s5_group_offline
        PairedState.S6 -> R.string.device_state_s6_remote_executing
    }

    /** 主操作（§14「允许操作」列）；S1 = 扫描/重连，S4/S5 = 退出组，S6 = 无本地操作 */
    fun primaryAction(state: PairedState): PairedAction = when (state) {
        PairedState.S1 -> PairedAction.SCAN
        PairedState.S2 -> PairedAction.CONNECT
        PairedState.S3 -> PairedAction.DISCONNECT
        PairedState.S4, PairedState.S5 -> PairedAction.LEAVE_GROUP
        PairedState.S6 -> PairedAction.NONE
    }

    /** §14：S4/S5/S6 只读；S6 连"删除设备"都禁止（需先退出组，§14.1） */
    fun isReadOnly(state: PairedState): Boolean =
        state == PairedState.S4 || state == PairedState.S5 || state == PairedState.S6

    /** 只有 S1/S2/S3 允许删除（S4/S5/S6 必须先退组；§14.1） */
    fun canDelete(state: PairedState): Boolean =
        state == PairedState.S1 || state == PairedState.S2 || state == PairedState.S3

    /** 单选/连接语义是否可用（S2 连接；S3 已连接；其余不可本地连接） */
    fun localControlAllowed(state: PairedState): Boolean =
        state == PairedState.S2 || state == PairedState.S3
}

/** 「已配对」一行：记录 + S1~S6 状态 */
data class PairedDeviceRow(val record: PairedDevice, val state: PairedState)

/** 「已配对」条目的主按钮动作 */
enum class PairedAction { CONNECT, DISCONNECT, LEAVE_GROUP, SCAN, NONE }

/**
 * 一次用户操作的界面提示（标题可空 = 只显示正文）。
 *
 * 文案一律取 `UI_COPY_设备页重构_V1.md`，**不拼日志/异常文本**（错误提示不带日志）。
 */
data class UserNotice(val titleRes: Int?, val messageRes: Int)

object DeviceNotices {

    /** 仲裁器拒绝原因 → 弹窗/提示文案（需求 §2.1「传输中不可切换」、§14 S6） */
    fun forReject(reason: ConnectionArbiter.RejectReason?): UserNotice = when (reason) {
        ConnectionArbiter.RejectReason.TRANSFER_IN_PROGRESS -> UserNotice(
            titleRes = R.string.dialog_switch_blocked_title,
            messageRes = R.string.dialog_switch_blocked_msg
        )

        ConnectionArbiter.RejectReason.REMOTE_OCCUPIED -> UserNotice(
            titleRes = null,
            messageRes = R.string.dialog_remote_occupied_msg
        )

        ConnectionArbiter.RejectReason.NOT_TAKEN_OVER -> UserNotice(
            titleRes = null,
            messageRes = R.string.reason_not_taken_over
        )

        ConnectionArbiter.RejectReason.REMOTE_BUSY -> UserNotice(
            titleRes = null,
            messageRes = R.string.reason_remote_executing
        )

        // INVALID_TARGET / null：没有更具体的产品文案，如实说"蓝牙连接异常"
        else -> UserNotice(titleRes = null, messageRes = R.string.reason_ble_error)
    }
}
