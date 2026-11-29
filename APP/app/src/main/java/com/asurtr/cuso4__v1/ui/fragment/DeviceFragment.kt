package com.asurtr.cuso4__v1.ui.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.databinding.FragmentDeviceBinding
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.service.AgentService
import com.asurtr.cuso4__v1.ui.VerifyState
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.viewmodel.DeviceViewModel
import com.asurtr.cuso4__v1.viewmodel.GroupViewModel
import com.google.android.material.tabs.TabLayoutMediator

/**
 * 设备 Tab：**三栏（已配对 / 已发现 / 组管理）** 的宿主（B1，需求 §1/§2）。
 *
 * 职责刻意拆开：
 *  · 本页只保留"当前生效设备 + 连接状态"卡片、三栏 Tab 与**组页面事件**（退组成功/失败、
 *    被控服务停止）—— 组状态由 `GroupViewModel.ui` 提供，S4/S5/S6 的判定在
 *    `DeviceStates.resolve` 纯函数里；
 *  · 「已配对」= `PairedDevicesFragment`（S1~S6 渲染 + 连接/断开/删除/退出组）；
 *  · 「已发现」= `DiscoveredDevicesFragment`（复用既有扫描；点击 → 确认 → 经仲裁器连接）；
 *  · 「组管理」= `DeviceGroupFragment`（B1b 起**内容整体内嵌**：身份/搜索/成员/批量远程组管理
 *    二级菜单/被控开关/退组都在这一栏；原 `GroupActivity` 已删除，逻辑复用 `GroupViewModel`）；
 *
 * ⚠ 所有连接/断开都经 `ConnectionArbiter`（§5 禁止旁路）：本页与子栏都不直接调
 * `BLEClient.connect/disconnect`。
 */
class DeviceFragment : Fragment() {

    private var _binding: FragmentDeviceBinding? = null
    private val binding get() = _binding!!

    /**
     * ⚠ **必须 Activity 作用域**（与「控制」页共用同一个实例）。
     *
     * [DeviceViewModel.onCleared] 里会 `stopScan()` + 经仲裁器断开 —— 那是"整个界面退出"该做的事。
     * 若这里是 Fragment 作用域，`FragmentStateAdapter`（`offscreenPageLimit = 2`）在滑远页时会销毁本页
     * ⇒ ViewModel 被清 ⇒ **已经在用的连接被悄悄断开**；而「控制」页自己又造了第二个实例。
     * 统一成 Activity 作用域后: 一个实例、一次订阅、只在 Activity 真正销毁时释放。
     */
    private val viewModel: DeviceViewModel by activityViewModels()

    /**
     * 组管理状态（Activity 作用域）：设备页三个子栏共用同一份。
     *
     * 只用来提供"我的设备是否在组里"（S4/S5）与退组事件；组页面内容在 `DeviceGroupFragment`。
     */
    private val groupViewModel: GroupViewModel by activityViewModels()

    /** 已经弹过的校验提示 token: 同一次连接里同一种结论只弹一次 */
    private var lastNoticeToken = 0L

    private val app: CUSO4Application
        get() = requireActivity().application as CUSO4Application

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDeviceBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupPager()
        setupStatusCard()
        setupGroupState()
        setupGroupEvents()
    }

    /**
     * 三栏容器。
     *
     * 子 ViewPager2 **禁用用户横滑**：外层主页也是横向 ViewPager2，两层都吃横向手势时
     * 设备页上根本翻不到下一页；三栏切换只由 TabLayout 驱动（等价实现，布局仍用 ViewPager2 管生命周期）。
     */
    private fun setupPager() {
        val titles = intArrayOf(
            R.string.device_tab_paired,
            R.string.device_tab_discovered,
            R.string.device_tab_group
        )
        binding.devicePager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = titles.size

            override fun createFragment(position: Int): Fragment = when (position) {
                0 -> PairedDevicesFragment()
                1 -> DiscoveredDevicesFragment()
                else -> DeviceGroupFragment()
            }
        }
        binding.devicePager.isUserInputEnabled = false
        binding.devicePager.offscreenPageLimit = 2
        TabLayoutMediator(binding.deviceTabLayout, binding.devicePager) { tab, position ->
            tab.text = getString(titles[position])
        }.attach()
    }

    /** 顶部状态卡片：当前生效设备 + 连接状态（沿用原设备页口径）。 */
    private fun setupStatusCard() {
        viewModel.connectionState.observe(viewLifecycleOwner) { state ->
            when (state) {
                is BLEClient.ConnectionState.Connected -> {
                    binding.tvConnectionState.text = getString(R.string.connected)
                    binding.tvConnectionState.setTextColor(
                        ContextCompat.getColor(requireContext(), android.R.color.holo_green_dark)
                    )
                    binding.dotConnectionState.setBackgroundResource(R.drawable.indicator_connected)
                }
                is BLEClient.ConnectionState.Connecting -> {
                    binding.tvConnectionState.text = getString(R.string.connecting)
                    binding.tvConnectionState.setTextColor(
                        ContextCompat.getColor(requireContext(), android.R.color.holo_orange_dark)
                    )
                    binding.dotConnectionState.setBackgroundResource(R.drawable.indicator_connecting)
                }
                else -> {
                    binding.tvConnectionState.text = getString(R.string.not_connected)
                    binding.tvConnectionState.setTextColor(
                        ContextCompat.getColor(requireContext(), android.R.color.darker_gray)
                    )
                    binding.dotConnectionState.setBackgroundResource(R.drawable.indicator_disconnected)
                }
            }
        }

        viewModel.connectedDeviceName.observe(viewLifecycleOwner) { renderConnectedDevice() }
        viewModel.verifyResult.observe(viewLifecycleOwner) { renderConnectedDevice() }

        // B2b：开发者模式切换 ⇒ 顶部"当前设备"行的技术信息（SN/容量/校验）即时出现/消失
        DeveloperMode.enabled.observe(viewLifecycleOwner) { renderConnectedDevice() }

        // 连接在就绪前失败 ⇒ 按原因给一次人话提示（消费后清掉）：
        //  · MTU 协商失败/过小（E01）⇒ 现有文案；
        //  · 连接前 BLE 绑定失败/超时（配对 V2 §3.2 第 2 条）⇒ pairing_bond_failed；
        //  · 已绑定设备重连被对端 3s 内拒绝（§3.2 第 4 条）⇒ device_rejected_pairing。
        viewModel.connectFailure.observe(viewLifecycleOwner) { failure ->
            if (failure != null) {
                val textRes = when (failure) {
                    BLEClient.ConnectFailure.BOND_FAILED -> R.string.pairing_bond_failed
                    BLEClient.ConnectFailure.DEVICE_REJECTED_PAIRING -> R.string.device_rejected_pairing
                    else -> R.string.connect_failed_mtu
                }
                Toast.makeText(requireContext(), getString(textRes), Toast.LENGTH_LONG).show()
                viewModel.consumeConnectFailure()
            }
        }

        // 四重校验结论: 提示只弹一次 (token 去重)
        viewModel.verifyNotice.observe(viewLifecycleOwner) { notice ->
            if (notice != null && notice.token != lastNoticeToken) {
                lastNoticeToken = notice.token
                Toast.makeText(requireContext(), getString(notice.messageRes), Toast.LENGTH_LONG).show()
            }
        }

        // B1b：远控执行期横幅（S6 的全局说明；被控端在远控执行时显示）
        app.connectionArbiter.observe().observe(viewLifecycleOwner) { state ->
            val textRes = when (state) {
                ConnectionArbiter.State.REMOTE_EXECUTING -> R.string.remote_executing_banner
                ConnectionArbiter.State.BLOCKED_WAITING -> R.string.remote_waiting_banner
                else -> null
            }
            binding.tvRemoteExecuting.isVisible = textRes != null
            if (textRes != null) binding.tvRemoteExecuting.setText(textRes)
        }
    }

    /**
     * 组管理状态 → 已配对栏的 S4/S5 标记。
     *
     * 只取成员 SN：SN 是设备身份（`0x33` 实测），MAC 是链路地址，两者不能混。
     */
    private fun setupGroupState() {
        groupViewModel.ui.observe(viewLifecycleOwner) { ui ->
            viewModel.setGroupManagedSns(ui.members.map { it.sn }.toSet())
        }
    }

    /**
     * 组页面的一次性事件（退组成功/失败、退组后停被控服务）。
     *
     * 设备页的「退出组」（S4/S5）复用 `GroupViewModel.leaveGroup()`（不复制组逻辑），
     * 因此事件必须在这里也接一份 —— 否则退组后 `AgentService` 会一直留着。
     */
    private fun setupGroupEvents() {
        groupViewModel.success.observe(viewLifecycleOwner) { resId ->
            if (resId != null) {
                toast(getString(resId))
                groupViewModel.consumeSuccess()
            }
        }
        groupViewModel.failure.observe(viewLifecycleOwner) { failure ->
            if (failure != null) {
                // 服务器明确回"没有权限解除组管理"⇒ 用专用文案（UI_COPY §4）；
                // 其余失败按通用网络原因如实提示。错误提示不带日志。
                val denied = failure is ApiFailure.Business && failure.code == ApiCode.NO_PERMISSION
                if (denied) {
                    AlertDialog.Builder(requireContext())
                        .setMessage(R.string.dialog_leave_group_denied)
                        .setPositiveButton(R.string.common_confirm, null)
                        .show()
                } else {
                    toast(NetText.reasonWithDetail(requireContext(), failure))
                }
                groupViewModel.consumeFailure()
            }
        }
        groupViewModel.agentStopDue.observe(viewLifecycleOwner) { due ->
            if (due == true) {
                groupViewModel.consumeAgentStopDue()
                AgentService.stop(requireContext())
            }
        }
        groupViewModel.sessionExpired.observe(viewLifecycleOwner) { expired ->
            if (expired == true) {
                groupViewModel.onSessionExpiredHandled()
                toast(getString(R.string.net_login_expired))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从组管理页回来 / 切回设备页时重读本地缓存：组关系变了，S4/S5 必须跟着变
        groupViewModel.reloadCachedState()
    }

    /**
     * 供「已配对」栏的 S1 条目跳转（"扫描/重连"）：切到「已发现」并按需开扫描。
     * 不复制扫描逻辑 —— 扫描控件与权限请求都在 [DiscoveredDevicesFragment]。
     */
    fun showDiscoveredTab(startScan: Boolean) {
        if (_binding == null) return
        binding.devicePager.setCurrentItem(1, true)
        if (startScan) viewModel.startScan()
    }

    /**
     * "已连接设备" 那一行（B2b：普通/开发者两种口径）。
     *
     *  · **普通模式**：只显示设备名（连接状态已由上方圆点/文字单独表达）；
     *    SN/实测存储/四重校验结论一律不展示 —— 不是显示 0 或占位符；
     *  · **开发者模式**：设备名 + 实测 SN + 实测存储 + 校验状态（排障用）。
     *
     * SN 一律取校验结论里的 `displaySn` (不匹配时恒为 0), 存储一律取实测 `displayFlashTotalBytes`。
     * 未连接时退回 [R.string.device_none], 不留上一台设备的信息。
     */
    private fun renderConnectedDevice() {
        val name = viewModel.connectedDeviceName.value
        val result = viewModel.verifyResult.value
        if (name == null) {
            binding.tvConnectedDevice.text = getString(R.string.device_none)
            return
        }
        if (!DeveloperMode.isEnabled()) {
            binding.tvConnectedDevice.text = getString(R.string.device_name_format, name)
            return
        }
        val flashText = VerifyState.flashText(requireContext(), result?.displayFlashTotalBytes ?: 0L)
        binding.tvConnectedDevice.text =
            getString(R.string.device_name_format, name) + " " +
                    getString(R.string.device_sn_fmt, result?.displaySn ?: 0L) + "  " + flashText + "  " +
                    getString(R.string.verify_state_fmt, getString(VerifyState.textRes(result)))
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
