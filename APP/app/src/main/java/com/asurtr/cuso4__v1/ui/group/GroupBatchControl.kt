package com.asurtr.cuso4__v1.ui.group

import com.asurtr.cuso4__v1.net.GroupApi
import com.asurtr.cuso4__v1.viewmodel.GroupViewModel

/**
 * "**正在控制组**"的唯一判定（需求 §8 D5 / §3；B1b）。
 *
 * D5 原文：正在控制组 = 该用户**当前具有正在生效的组配置**。落地成两条事实同时成立：
 *  1. `/group/mine`（或断网缓存）里的角色是 [GroupApi.Role.CONTROLLER]；
 *  2. 确实拿到了一个组对象（[GroupUiState.group] 不为 null）。
 *
 * 为什么还要第 2 条：角色与组来自同一份缓存，正常情况下不会分离；但缓存被手工改坏/旧版本
 * 存档缺 `group_name` 时，会出现"role=controller 却没有组"的半截状态。此时批量下发没有任何
 * 合法目标（`/cmd` 要组内成员 SN），必须按"未在控制"灰显，而不是显示一个能点但必然失败的菜单。
 */
object GroupBatchControl {

    fun isControlling(role: GroupApi.Role, group: GroupApi.GroupInfo?): Boolean =
        role == GroupApi.Role.CONTROLLER && group != null

    /** 界面态版本（`GroupUiState.role/group` 已经是解析后的事实） */
    fun isControlling(ui: GroupViewModel.GroupUiState): Boolean =
        isControlling(ui.role, ui.group)
}
