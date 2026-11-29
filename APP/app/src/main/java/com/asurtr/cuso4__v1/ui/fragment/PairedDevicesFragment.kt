package com.asurtr.cuso4__v1.ui.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.PairedDeleteResult
import com.asurtr.cuso4__v1.databinding.FragmentPairedDevicesBinding
import com.asurtr.cuso4__v1.net.GroupApi
import com.asurtr.cuso4__v1.ui.adapter.PairedDeviceAdapter
import com.asurtr.cuso4__v1.ui.device.DeviceNotices
import com.asurtr.cuso4__v1.ui.device.DeviceStates
import com.asurtr.cuso4__v1.ui.device.PairedAction
import com.asurtr.cuso4__v1.ui.device.PairedDeviceRow
import com.asurtr.cuso4__v1.ui.device.PairedState
import com.asurtr.cuso4__v1.ui.device.UserNotice
import com.asurtr.cuso4__v1.ui.group.GroupRoleUi
import com.asurtr.cuso4__v1.viewmodel.DeviceViewModel
import com.asurtr.cuso4__v1.viewmodel.GroupViewModel

/**
 * 「已配对」栏（B1，需求 §2.1 / §14）。
 *
 * 六状态由 [DeviceStates] 决定；本类只做三件事：
 *  1. 渲染 [DeviceViewModel.pairedRows]；
 *  2. 把按钮动作翻译成**经仲裁器**的调用（连接/切换、断开、删除、退出组）；
 *  3. 仲裁器拒绝时弹 `UI_COPY` 的对话框（传输中 / 远控占用 / 第二方接管）。
 *
 * 删除 = 耳机式"忘记此设备"：已连接时先发固件忘记命令（0x12/0x13）再断开/清记录，
 * 结果（成功/失败/仅本机）由 `DeviceViewModel.deleteNotice` 区分提示；
 * 而「断开连接」**不动**配对记录（§12 耳机范式：断开 ≠ 忘记）。
 */
class PairedDevicesFragment : Fragment() {

    private var _binding: FragmentPairedDevicesBinding? = null
    private val binding get() = _binding!!

    private val viewModel: DeviceViewModel by activityViewModels()

    /** 退组复用既有组页面逻辑（`GroupViewModel.leaveGroup`），不复制网络/权限校验 */
    private val groupViewModel: GroupViewModel by activityViewModels()

    private lateinit var adapter: PairedDeviceAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPairedDevicesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = PairedDeviceAdapter(
            onClick = { row -> onRowClick(row) },
            onPrimary = { row -> onPrimaryAction(row) },
            onDelete = { row -> confirmDelete(row) }
        )
        binding.rvPairedDevices.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPairedDevices.adapter = adapter

        viewModel.pairedRows.observe(viewLifecycleOwner) { rows ->
            adapter.submitList(rows)
            binding.tvPairedEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        }

        // 「删除设备」结果（配对契约 §3.3/§3.4）：成功/失败的提示必须区分，不能一律说成功。
        // 删除本身在 ViewModel 的 IO 线程执行（已连接时要等设备的 0x13 或 300ms）。
        viewModel.deleteNotice.observe(viewLifecycleOwner) { result ->
            if (result == null) return@observe
            viewModel.consumeDeleteNotice()
            when (result) {
                is PairedDeleteResult.Rejected ->
                    showNotice(DeviceNotices.forReject(result.reason))

                PairedDeleteResult.Forgotten ->
                    toast(R.string.pairing_forget_ok)

                PairedDeleteResult.FirmwareRejected ->
                    toast(R.string.pairing_forget_failed)

                PairedDeleteResult.LocalOnly ->
                    toast(R.string.pairing_forget_local_only)
            }
        }
    }

    private fun onRowClick(row: PairedDeviceRow) {
        when (row.state) {
            PairedState.S1 -> scan()
            PairedState.S2 -> connect(row)
            PairedState.S6 -> showNotice(
                UserNotice(titleRes = null, messageRes = R.string.dialog_remote_occupied_msg)
            )
            // S3 已连接、S4/S5 只读：行点击不做任何事（操作只有下方按钮）
            else -> Unit
        }
    }

    private fun onPrimaryAction(row: PairedDeviceRow) {
        when (DeviceStates.primaryAction(row.state)) {
            PairedAction.CONNECT -> connect(row)
            PairedAction.DISCONNECT -> disconnect()
            PairedAction.LEAVE_GROUP -> confirmLeaveGroup()
            PairedAction.SCAN -> scan()
            PairedAction.NONE -> showNotice(
                UserNotice(titleRes = null, messageRes = R.string.dialog_remote_occupied_msg)
            )
        }
    }

    /** 连接/切换：**一律经仲裁器**；传输中 ⇒ `dialog_switch_blocked_*` */
    private fun connect(row: PairedDeviceRow) {
        val result = viewModel.requestConnect(row.record.mac)
        if (!result.accepted) showNotice(DeviceNotices.forReject(result.rejectReason()))
    }

    /** 断开连接：保留配对记录 */
    private fun disconnect() {
        val result = viewModel.requestDisconnect()
        if (!result.accepted) showNotice(DeviceNotices.forReject(result.rejectReason()))
    }

    /** S1 的"扫描/重连"：切到「已发现」栏并发起扫描（扫描逻辑只有那一份） */
    private fun scan() {
        (parentFragment as? DeviceFragment)?.showDiscoveredTab(startScan = true)
    }

    /**
     * 删除设备（= 耳机「忘记此设备」，配对契约 §3.3）：二次确认后交给 ViewModel。
     *
     * 确认文案按**当前是否连接**取：
     *  · 已连接 ⇒ [R.string.dialog_delete_device_msg]（先发忘记命令，设备会回配对模式）；
     *  · 未连接 ⇒ [R.string.pairing_repair_hint]（只能清本机记录，设备要靠连按 5 次回配对模式）。
     *
     * 删除结果（成功/失败/仅本机）由 [DeviceViewModel.deleteNotice] 异步回来后再提示。
     * S4/S5/S6 不显示删除按钮（需先退出组，§14.1）。
     */
    private fun confirmDelete(row: PairedDeviceRow) {
        val connected = row.state == PairedState.S3
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dialog_delete_device_title)
            .setMessage(
                if (connected) R.string.dialog_delete_device_msg else R.string.pairing_repair_hint
            )
            .setPositiveButton(R.string.common_confirm) { _, _ ->
                viewModel.deletePairedDevice(row.record)
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun toast(messageRes: Int) {
        Toast.makeText(requireContext(), getString(messageRes), Toast.LENGTH_LONG).show()
    }

    /**
     * S4/S5 的「退出组」：复用 `GroupViewModel.leaveGroup()`。
     *
     * 结果（成功/失败提示、退组后停止被控服务）由 `DeviceFragment` 统一观察 GroupViewModel 事件，
     * 这里只负责二次确认 —— 不复制一条"另一套退组流程"。
     *
     * B2a：服务器只有一个 `/group/leave`，**控制者调用会解散整个组**。所以确认文案按角色
     * 取自 [GroupRoleUi]：控制者看到「删除组」，被控用户看到「退出组」。
     * 服务器是否允许被控用户自行解除，由 `/group/leave` 的返回决定
     * （`dialog_leave_group_denied` 供服务器明确拒绝时使用，`DeviceFragment` 统一弹）。
     */
    private fun confirmLeaveGroup() {
        val action = GroupRoleUi.leaveAction(
            groupViewModel.ui.value?.role ?: GroupApi.Role.NONE
        )
        AlertDialog.Builder(requireContext())
            .setTitle(action.labelRes)
            .setMessage(action.confirmRes)
            .setPositiveButton(action.labelRes) { _, _ -> groupViewModel.leaveGroup() }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    private fun showNotice(notice: UserNotice) {
        val builder = AlertDialog.Builder(requireContext())
            .setMessage(notice.messageRes)
            .setPositiveButton(R.string.common_confirm, null)
        notice.titleRes?.let { builder.setTitle(it) }
        builder.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
