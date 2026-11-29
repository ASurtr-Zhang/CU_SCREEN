package com.asurtr.cuso4__v1.ui.group

import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.net.GroupApi

/**
 * 组管理栏「离开组」的角色分派（B2a，需求 §2.3）。
 *
 * 服务器只有一个 `POST /group/leave`：
 *  · **控制者**调用 ⇒ 解散组（服务器 `Group.php:379-399`）—— 产品语义是「删除组」；
 *  · **被控用户**调用 ⇒ 自己退出组（服务器 `Group.php:401-418`）。
 *
 * 如果按钮/确认/成功文案散落在两个 Fragment 里，很容易出现"控制者看到的是退出组、
 * 实际执行的却是解散"这种不可逆误操作。这里收敛成唯一一份判定（纯逻辑，JVM 可测）：
 * 文案三件套（按钮 / 确认正文 / 成功提示）成组返回，调用点不允许拆开各取一个。
 */
object GroupRoleUi {

    /** 「离开组」的两种产品语义 */
    enum class LeaveAction(
        /** 按钮文字（UI_COPY：按钮 ≤6 字） */
        val labelRes: Int,
        /** 二次确认正文（UI_COPY：≤20 字/句） */
        val confirmRes: Int,
        /** 成功提示 */
        val successRes: Int
    ) {
        /** 控制者：删除（解散）组 —— 组内所有设备一起退出 */
        DELETE(R.string.action_delete_group, R.string.group_delete_confirm, R.string.group_deleted),

        /** 被控用户：退出组 —— 只退出这个账号在组里的设备 */
        LEAVE(R.string.group_leave_btn, R.string.group_leave_confirm, R.string.group_left)
    }

    /**
     * 当前角色对应的「离开组」语义。
     *
     * `NONE` 时按钮本来就不显示（`inGroup = false`），这里回 [LeaveAction.LEAVE] 只是让
     * 调用点不必处理 null；真正的可见性判据仍是 `GroupUiState.inGroup`。
     */
    fun leaveAction(role: GroupApi.Role): LeaveAction =
        if (role == GroupApi.Role.CONTROLLER) LeaveAction.DELETE else LeaveAction.LEAVE

    /** 组管理（成员/批量远控/删除组）只属于控制者；被控用户只能看自己的设备并退出 */
    fun canManage(role: GroupApi.Role): Boolean = role == GroupApi.Role.CONTROLLER
}
