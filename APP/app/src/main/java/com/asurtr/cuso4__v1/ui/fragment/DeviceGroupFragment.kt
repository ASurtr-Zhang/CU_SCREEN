package com.asurtr.cuso4__v1.ui.fragment

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.FragmentDeviceGroupBinding
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.net.GroupAllow
import com.asurtr.cuso4__v1.net.GroupApi
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.net.SessionGuard
import com.asurtr.cuso4__v1.service.AgentService
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.ui.activity.LoginActivity
import com.asurtr.cuso4__v1.ui.group.GroupBatchControl
import com.asurtr.cuso4__v1.ui.group.GroupRoleUi
import com.asurtr.cuso4__v1.ui.group.RemoteFailureText
import com.asurtr.cuso4__v1.util.CuRelay
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.viewmodel.GroupViewModel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 「组管理」栏（B1b）—— **组管理内容的唯一实现**。
 *
 * 历史：B1 前这里是图片页 `.CU` 按钮下方的 `ui/activity/GroupActivity`；B1 只把入口迁到设备页；
 * B1b 把**内容整体内嵌**到设备页第三栏并删除 Activity（入口不再需要跳转）。
 *
 * 六条口径（沿用原组管理页，只有第 6 条按 B1b 变化）：
 *  1. **同一栏三种主体** —— `role` 三态决定显示哪几段：未入组（搜索/请求）、
 *     控制者（成员列表 + 批量远程组管理二级菜单 + 进度）、被控方（"允许被远程控制"开关）；
 *  2. **断网也能进来** —— 缓存先渲染，联网只是刷新；握手失败只提示原因；
 *  3. **未登录不拉数据** —— 没有令牌时只显示登录入口，不渲染缓存（与个人中心同一口径）；
 *  4. **开关直接管服务** —— 打开 ⇒ 写偏好 + `AgentService.start`；关闭 ⇒ 写偏好 + `AgentService.stop`；
 *  5. **下发与看结果分开** —— `/cmd` 一发就返回，进度靠 `GroupViewModel` 轮询 `/cmd/status`；
 *  6. **批量控件只在"正在控制组"时可用**（需求 §3 / §8 D5）——判定收敛在
 *     [GroupBatchControl.isControlling]（纯函数，单测覆盖），不散落在各个按钮监听里。
 *
 * 网络与组状态**全部复用 [GroupViewModel]**：本类没有第二份 API 调用、没有第二套组状态。
 */
class DeviceGroupFragment : Fragment() {

    private var _binding: FragmentDeviceGroupBinding? = null
    private val binding get() = _binding!!

    /** 组状态中枢（Activity 作用域：与设备页宿主、S4/S5 标记共用同一份） */
    private val groupViewModel: GroupViewModel by activityViewModels()

    private lateinit var membersAdapter: MembersAdapter

    /** 同一时刻只弹一个批准弹窗（界面重建时靠 [approvalShownFor] 去重） */
    private var approvalDialog: AlertDialog? = null

    /** 已经为哪条请求弹过窗（`-1` = 还没弹过任何一条） */
    private var approvalShownFor = -1L

    /** 批量远程组管理二级菜单是否展开（只有"正在控制组"时才允许展开） */
    private var batchExpanded = false

    /** 最近一次渲染的界面态（展开/收起时不必等下一次 LiveData 回调） */
    private var lastUi: GroupViewModel.GroupUiState? = null

    /** 本地有令牌（≠ 已验证）；未登录时整栏只显示登录卡片 */
    private var loggedIn = false

    /** 本进程已经过服务器门禁校验（避免每次切页都重新校验） */
    private var sessionVerified = false

    /** 正在校验（onViewCreated 与 onResume 可能同时触发，单飞避免重复请求） */
    private var sessionVerifying = false

    private val app: CUSO4Application
        get() = requireActivity().application as CUSO4Application

    /**
     * SAF 选择 `.cu` 文件（MIME 用通配：`.cu` 没有注册 MIME 类型，写死类型会让文件选不中）。
     *
     * ⚠ 这里刻意不写那个通配符的字面量：它由「星号 + 斜杠 + 星号」组成，而 Kotlin 的块注释
     *   **可以嵌套** —— 注释里出现斜杠加星号就会把后面的代码全吞掉（本项目踩过一次）。
     */
    private val pickCuFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val file = copyPickedToCache(uri)
        if (file == null) {
            toast(getString(R.string.blob_local_space))
        } else {
            confirmAndSendCu(file)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDeviceGroupBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        loggedIn = groupViewModel.hasStoredToken()
        setupMembers()
        setupActions()
        setupObservers()
        setupSessionGate()
        render(lastUi ?: GroupViewModel.GroupUiState())
    }

    // ══════════════════════════════════════════════════════════════════
    // 初始化
    // ══════════════════════════════════════════════════════════════════

    private fun setupMembers() {
        membersAdapter = MembersAdapter(
            context = requireContext(),
            onToggle = { sn, checked -> groupViewModel.toggleSelection(sn, checked) },
            onEditPerm = { sn -> showPermDialog(sn) }
        )
        binding.recyclerMembers.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerMembers.adapter = membersAdapter
    }

    private fun setupActions() {
        // 未登录卡片：只跳登录页，不在组栏里空转
        binding.btnLogin.setOnClickListener {
            startActivity(Intent(requireContext(), LoginActivity::class.java))
        }

        binding.btnSearch.setOnClickListener {
            groupViewModel.searchSn(text(binding.inputSn))
        }
        binding.btnRequestJoin.setOnClickListener {
            groupViewModel.requestJoin(text(binding.inputSn))
        }

        binding.switchAgent.setOnCheckedChangeListener { _, checked ->
            // 只有被控方能看到这个开关；打开时把**组名**作为遮罩名交给通知
            groupViewModel.setAgentEnabled(checked)
            if (checked) {
                AgentService.start(requireContext(), groupViewModel.agentControllerName())
            } else {
                AgentService.stop(requireContext())
            }
        }

        // ── 批量远程组管理（二级菜单入口） ──
        binding.btnBatchMenu.setOnClickListener { toggleBatchMenu() }

        binding.seekBrightness.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    binding.tvBrightnessValue.text = progress.toString()
                }

                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) = Unit

                // 拖动过程中**不发指令**：一路拖过去会变成几十条 kind=1，被控端会排队执行
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) = Unit
            }
        )
        binding.tvBrightnessValue.text = binding.seekBrightness.progress.toString()

        binding.btnBrightness.setOnClickListener {
            sendCmd(CmdApi.Kind.BRIGHTNESS, JSONObject().put("level", binding.seekBrightness.progress))
        }
        // 背光：开/关各一条 kind=6（level > 0 即开）
        binding.switchBatchBacklight.setOnCheckedChangeListener { _, checked ->
            sendCmd(CmdApi.Kind.BACKLIGHT, JSONObject().put("level", if (checked) 1 else 0))
        }
        // 旋转：四个角度是四个按钮，各自发一条；`angle` 用 0/1/2/3（0x2B 的 0/90/180/270）
        binding.btnRotate0.setOnClickListener { sendCmd(CmdApi.Kind.ROTATION, angleParams(0)) }
        binding.btnRotate90.setOnClickListener { sendCmd(CmdApi.Kind.ROTATION, angleParams(1)) }
        binding.btnRotate180.setOnClickListener { sendCmd(CmdApi.Kind.ROTATION, angleParams(2)) }
        binding.btnRotate270.setOnClickListener { sendCmd(CmdApi.Kind.ROTATION, angleParams(3)) }

        binding.btnPause.setOnClickListener { sendCmd(CmdApi.Kind.PAUSE, JSONObject()) }
        binding.btnResume.setOnClickListener { sendCmd(CmdApi.Kind.RESUME, JSONObject()) }

        // .cu：本地文件（SAF 选择）与"已生成的 .cu"两条路都走**同一条**上传流程：
        // 上传（分块/续传/秒传）→ 拿到 blob_id → 才发 kind=5 下发。
        binding.btnSendCuLocal.setOnClickListener { pickCuFile.launch(arrayOf("*/*")) }
        binding.btnSendCuGenerated.setOnClickListener {
            val file = GenerationController.result.value?.result?.file
            if (file == null || !file.isFile) {
                toast(getString(R.string.blob_no_generated))
            } else {
                confirmAndSendCu(file)
            }
        }

        // B2a：重命名组 与「允许被控用户自行解除组管理」的服务器接口/字段尚不存在
        // （见 REQ §2.3 的服务器待办），所以这里**不多摆按钮**——不灰显一个永远点不了的入口。
        // 删除组复用同一个按钮，按角色切换文案/确认/成功提示（GroupRoleUi 唯一分派）。
        binding.btnLeave.setOnClickListener { confirmLeave() }
    }

    /**
     * 登录门禁：本地有令牌 ≠ 登录有效（令牌可能过期/被吊销，账号也可能被停用/拉黑）。
     *
     * 验过之前**不拉数据**（缓存也不渲染）：组关系是账号数据，未验证就展示等于把上次的
     * 结果当成这次的事实。校验期间界面停在"正在校验"的进度条上。
     */
    private fun setupSessionGate() {
        if (!loggedIn) {
            render(lastUi ?: GroupViewModel.GroupUiState())
            return
        }
        verifySession(refresh = true)
    }

    private fun verifySession(refresh: Boolean) {
        if (sessionVerified) {
            if (refresh) groupViewModel.refresh()
            return
        }
        // 单飞：onViewCreated 与 onResume 都会走到这里，重复校验没有意义（还会重复拉 /group/mine）
        if (sessionVerifying) return
        sessionVerifying = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val verdict = runCatching { app.sessionGate.ensureVerified() }
                    .getOrElse { SessionGuard.Verdict.OFFLINE }
                if (!isAdded || _binding == null) return@launch
                when (verdict) {
                    SessionGuard.Verdict.VERIFIED -> {
                        sessionVerified = true
                        loggedIn = true
                        if (refresh) groupViewModel.refresh()
                    }

                    SessionGuard.Verdict.NO_SESSION -> {
                        loggedIn = false
                        toast(getString(R.string.group_need_login))
                    }

                    SessionGuard.Verdict.OFFLINE ->
                        toast(getString(R.string.session_verify_offline))
                }
                render(lastUi ?: GroupViewModel.GroupUiState())
            } finally {
                sessionVerifying = false
            }
        }
    }

    private fun setupObservers() {
        groupViewModel.ui.observe(viewLifecycleOwner) { ui ->
            lastUi = ui
            render(ui)
        }

        // 刚被批准入组 ⇒ 自动打开被控开关（写偏好在这里、起服务在开关监听里，
        // 与手动打开走**同一条**路径，避免"两套起服务逻辑"）
        groupViewModel.agentAutoStarted.observe(viewLifecycleOwner) { started ->
            if (started == true) {
                groupViewModel.consumeAgentAutoStarted()
                toast(getString(R.string.agent_auto_started))
                if (!binding.switchAgent.isChecked) binding.switchAgent.isChecked = true
            }
        }

        groupViewModel.approvalDue.observe(viewLifecycleOwner) { due ->
            if (due == true) {
                groupViewModel.consumeApprovalDue()
                showApprovalDialog()
            }
        }

        // B2c：切换开发者模式后，成员行的 SN 显示与入组请求正文立即在"设备 …后4位"与完整 SN 间切换
        DeveloperMode.enabled.observe(viewLifecycleOwner) {
            render(lastUi ?: GroupViewModel.GroupUiState())
        }
    }

    override fun onResume() {
        super.onResume()
        // 从登录页回来：重新判一次令牌，有则校验 + 刷新；已经验证过就只重渲染
        if (groupViewModel.hasStoredToken()) {
            loggedIn = true
            if (sessionVerified) {
                render(lastUi ?: GroupViewModel.GroupUiState())
            } else {
                verifySession(refresh = true)
            }
        } else {
            loggedIn = false
            render(lastUi ?: GroupViewModel.GroupUiState())
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 状态渲染
    // ══════════════════════════════════════════════════════════════════

    private fun render(ui: GroupViewModel.GroupUiState) {
        binding.progressBusy.isVisible = ui.busy

        // 未登录：只留登录卡片（不展示任何组/成员缓存）
        binding.cardLogin.isVisible = !loggedIn
        binding.cardIdentity.isVisible = loggedIn
        binding.cardBatch.isVisible = loggedIn
        binding.btnLeave.isVisible = loggedIn && ui.inGroup
        if (!loggedIn) {
            binding.cardSearch.isVisible = false
            binding.cardAgent.isVisible = false
            binding.cardRequests.isVisible = false
            binding.cardController.isVisible = false
            return
        }

        val role = ui.role
        // 删除组（控制者）/ 退出组（被控用户）共用 btnLeave，文案只由 GroupRoleUi 决定
        binding.btnLeave.setText(GroupRoleUi.leaveAction(role).labelRes)
        binding.tvRole.setText(
            when (role) {
                GroupApi.Role.CONTROLLER -> R.string.group_role_controller
                GroupApi.Role.MEMBER -> R.string.group_role_member
                GroupApi.Role.NONE -> R.string.group_role_none
            }
        )

        // 组名 + 成员数（没组就不显示这两行，而不是显示"—（0 台）"）
        val group = ui.group
        binding.tvGroupName.isVisible = group != null
        binding.tvGroupHint.isVisible = group != null
        if (group != null) {
            binding.tvGroupName.text = group.name
            binding.tvGroupHint.text =
                if (role == GroupApi.Role.CONTROLLER) {
                    // D5：正在控制组 = 有生效组配置（控制者视角）
                    getString(R.string.group_control_active_fmt, group.name) + " · " +
                        getString(R.string.group_selected_fmt, group.memberCount)
                } else {
                    getString(R.string.group_selected_fmt, group.memberCount)
                }
        }

        val showSearch = role == GroupApi.Role.NONE
        binding.cardSearch.isVisible = showSearch
        if (showSearch) renderSearchResult(ui.searchResult)

        binding.cardAgent.isVisible = ui.showsAgentSwitch
        renderAgentSwitch()

        binding.cardRequests.isVisible = ui.requests.isNotEmpty()
        if (ui.requests.isNotEmpty()) renderRequests(ui.requests)

        val showController = GroupRoleUi.canManage(role)
        binding.cardController.isVisible = showController
        if (showController) {
            binding.tvSelected.text = getString(R.string.group_selected_fmt, ui.selectedCount)
            membersAdapter.submit(ui.memberRows, ui.selected)
        }

        // 旋转按钮文案带角度，只能在这里拼（占位符是 %1$d）
        binding.btnRotate0.text = getString(R.string.group_rotation_fmt, 0)
        binding.btnRotate90.text = getString(R.string.group_rotation_fmt, 90)
        binding.btnRotate180.text = getString(R.string.group_rotation_fmt, 180)
        binding.btnRotate270.text = getString(R.string.group_rotation_fmt, 270)

        renderBatch(ui)
    }

    /**
     * 批量远程组管理二级菜单（B1b，需求 §3）。
     *
     * **可用性判定只有一条**：[GroupBatchControl.isControlling]（role=controller 且组存在）。
     *  · 可用 ⇒ 入口高亮、可展开；展开后控件才出现；
     *  · 不可用 ⇒ 入口灰显（`isEnabled=false` + alpha）、显示 `batch_remote_group_disabled_hint`，
     *    即使之前展开过也立即收起（避免"组没了但按钮还能点"）。
     */
    private fun renderBatch(ui: GroupViewModel.GroupUiState) {
        val controlling = GroupBatchControl.isControlling(ui)
        if (!controlling) batchExpanded = false

        binding.btnBatchMenu.isEnabled = controlling
        binding.btnBatchMenu.alpha = if (controlling) 1f else 0.5f
        binding.tvBatchHint.isVisible = !controlling
        // 二级菜单标题随展开状态给出方向提示（不新增字符串）
        binding.btnBatchMenu.text =
            getString(R.string.batch_remote_group_title) + if (batchExpanded) " \u25BE" else " \u25B8"
        binding.layoutBatchControls.isVisible = controlling && batchExpanded

        binding.seekBrightness.isEnabled = controlling
        binding.switchBatchBacklight.isEnabled = controlling
        binding.btnBrightness.isEnabled = controlling
        binding.btnRotate0.isEnabled = controlling
        binding.btnRotate90.isEnabled = controlling
        binding.btnRotate180.isEnabled = controlling
        binding.btnRotate270.isEnabled = controlling
        binding.btnPause.isEnabled = controlling
        binding.btnResume.isEnabled = controlling
        binding.btnSendCuLocal.isEnabled = controlling
        binding.btnSendCuGenerated.isEnabled = controlling

        renderProgress(ui.progress)
        if (controlling) renderControlPerm(ui)
        if (!controlling) binding.tvPermHint.isVisible = false
    }

    /**
     * 控制者侧权限收窄（P6"只读查看"）：**选中的设备里只要有一台不允许某类操作，按钮就置灰**。
     *
     * 为什么取交集而不是并集：批量下发是"一次发给所有勾选的设备"，允许一半会让用户以为
     * 点了就都发了 —— 结果一半成功一半 3013，用户还得自己去猜是哪台。取交集时按钮的含义
     * 与服务器判定完全一致（服务器对每台单独按 `allow_mask` 判，被拒的那台回 3013）。
     *
     * 没勾任何设备时不禁用（那时按钮本来就该给出"请先勾选设备"的提示，见 [sendCmd]）。
     */
    private fun renderControlPerm(ui: GroupViewModel.GroupUiState) {
        val chosen = ui.members.filter { it.sn in ui.selected }
        val allowed = chosen.fold(GroupApi.Permission.ALL) { acc, m -> acc and m.allowMask }
        val p = GroupApi.Permission

        binding.btnBrightness.isEnabled = (allowed and p.BRIGHTNESS) != 0
        binding.switchBatchBacklight.isEnabled = (allowed and p.BRIGHTNESS) != 0
        binding.btnRotate0.isEnabled = (allowed and p.ROTATION) != 0
        binding.btnRotate90.isEnabled = (allowed and p.ROTATION) != 0
        binding.btnRotate180.isEnabled = (allowed and p.ROTATION) != 0
        binding.btnRotate270.isEnabled = (allowed and p.ROTATION) != 0
        binding.btnPause.isEnabled = (allowed and p.PAUSE) != 0
        binding.btnResume.isEnabled = (allowed and p.PAUSE) != 0
        binding.btnSendCuLocal.isEnabled = (allowed and p.CU) != 0
        binding.btnSendCuGenerated.isEnabled = (allowed and p.CU) != 0

        val narrowed = chosen.isNotEmpty() && allowed != p.ALL
        binding.tvPermHint.isVisible = narrowed
        if (narrowed) binding.tvPermHint.text = getString(R.string.group_perm_hint_none)
    }

    private fun renderProgress(progress: GroupViewModel.CmdProgress?) {
        val visible = progress != null
        binding.tvProgress.isVisible = visible
        binding.tvCmdResult.isVisible = visible && progress!!.outcomes.isNotEmpty()
        if (progress == null) {
            binding.tvProgress.text = ""
            binding.tvCmdResult.text = ""
            return
        }
        binding.tvProgress.text = getString(R.string.group_progress_fmt, progress.finished, progress.total)
        binding.tvCmdResult.text = progress.outcomes.values.joinToString("\n") { outcome ->
            if (outcome.state == CmdApi.TargetState.OK) {
                RemoteFailureText.devicePrefix(outcome.sn) + getString(R.string.group_result_ok)
            } else {
                RemoteFailureText.devicePrefix(outcome.sn) +
                    getString(R.string.group_result_fail_fmt, outcome.failReason(requireContext()))
            }
        }
    }

    /**
     * 开关状态。
     *
     * 只在**当前值不同**时写 `isChecked`：`setChecked` 会触发 `OnCheckedChangeListener`，
     * 无条件写就会把"用户刚点的那一下"再回调一次（服务被重复起停，日志里看着像点了两下）。
     */
    private fun renderAgentSwitch() {
        val enabled = groupViewModel.agentEnabled()
        if (binding.switchAgent.isChecked != enabled) binding.switchAgent.isChecked = enabled
    }

    private fun renderSearchResult(result: GroupApi.SearchResult?) {
        // 设备已在别的组 ⇒ 不能再发起（服务器会回 3011），本地先拦省一次往返；
        // **自己的设备不在组里 ⇒ 允许发起**：服务器对"控制者添加自己的设备"是直接入组
        // （`Group.php:233-276` 回 auto_joined=true），这正是管理用户加自己设备的主路径，
        // 不能因为 mine=true 就把按钮置灰（B2a 修正）。
        val blocked = result != null && result.inGroup
        binding.btnRequestJoin.isEnabled = !blocked
        binding.tvSearchResult.text = when {
            result == null -> ""
            blocked -> getString(R.string.group_search_result_fmt, result.ownerMasked) +
                " · " + getString(R.string.common_confirm)
            else -> getString(R.string.group_search_result_fmt, result.ownerMasked)
        }
    }

    /**
     * 入组请求正文（B2c）：普通模式不出现完整 SN（审计 §2.2 #16），开发者模式保留原文。
     */
    private fun approveMessage(req: GroupApi.JoinRequest): String =
        if (DeveloperMode.isEnabled()) {
            getString(R.string.group_approve_message_dev_fmt, req.fromMasked, req.sn)
        } else {
            getString(R.string.group_approve_message_short_fmt, req.fromMasked)
        }

    /** 待批准请求：文字列表 + 每条一行"允许 / 拒绝"（弹窗被误关后还能从这里补一次） */
    private fun renderRequests(requests: List<GroupApi.JoinRequest>) {
        binding.tvRequests.text = requests.joinToString("\n") { req ->
            approveMessage(req)
        }
        val host = binding.layoutRequestActions
        host.removeAllViews()
        val secondary = resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        for (req in requests) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(
                TextView(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    text = getString(R.string.group_perm_prefix) +
                        GroupApi.Permission.describe(GroupApi.Permission.ALL).joinToString(" · ")
                    textSize = 11f
                    setTextColor(secondary)
                }
            )
            row.addView(
                com.google.android.material.button.MaterialButton(
                    requireContext(),
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = getString(R.string.group_approve_deny)
                    textSize = 12f
                    minimumWidth = 0
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setOnClickListener { groupViewModel.answerRequest(req.requestId, false) }
                }
            )
            row.addView(
                com.google.android.material.button.MaterialButton(
                    requireContext(),
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = getString(R.string.group_approve_allow)
                    textSize = 12f
                    minimumWidth = 0
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = 8 }
                    setOnClickListener { groupViewModel.answerRequest(req.requestId, true) }
                }
            )
            host.addView(row)
        }
    }

    /** 主题属性 → 颜色（代码搭出来的视图拿不到 XML 里的 `?attr/colorOnSurfaceVariant`） */
    private fun resolveThemeColor(attr: Int): Int {
        val typed = android.util.TypedValue()
        requireContext().theme.resolveAttribute(attr, typed, true)
        return if (typed.resourceId != 0) {
            ContextCompat.getColor(requireContext(), typed.resourceId)
        } else {
            typed.data
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 交互
    // ══════════════════════════════════════════════════════════════════

    /** 二级菜单展开/收起：只有"正在控制组"时才受理（按钮本身在不可用时已禁用） */
    private fun toggleBatchMenu() {
        val ui = lastUi ?: return
        if (!GroupBatchControl.isControlling(ui)) return
        batchExpanded = !batchExpanded
        renderBatch(ui)
    }

    /** 批量下发：一台都没勾就在本地拦下（不发请求，也不弹网络错误） */
    private fun sendCmd(kind: CmdApi.Kind, params: JSONObject) {
        groupViewModel.sendCommand(kind, params) {
            toast(getString(R.string.group_pick_device_first))
        }
    }

    /** 旋转参数：`angle` 0/1/2/3 对应 0°/90°/180°/270° */
    private fun angleParams(angle: Int): JSONObject = JSONObject().put("angle", angle)

    /**
     * 批准弹窗：一次只弹一条（多条请求时答完一条会重新拉 `/group/mine`，
     * 剩下那条会在下一次 [renderRequests] 里继续挂着，用户随时能再点）。
     */
    private fun showApprovalDialog() {
        val ui = groupViewModel.ui.value ?: return
        val request = ui.requests.firstOrNull() ?: return
        if (approvalShownFor == request.requestId) return
        approvalShownFor = request.requestId
        approvalDialog?.dismiss()
        approvalDialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.group_approve_title)
            .setMessage(approveMessage(request))
            .setPositiveButton(R.string.group_approve_allow) { _, _ ->
                groupViewModel.answerRequest(request.requestId, true)
            }
            .setNegativeButton(R.string.group_approve_deny) { _, _ ->
                groupViewModel.answerRequest(request.requestId, false)
            }
            .setOnDismissListener { approvalDialog = null }
            .show()
    }

    /**
     * 删除组（控制者）/ 退出组（被控用户）：**二次确认**。
     *
     * 服务器只有一个 `/group/leave`：控制者调用会**解散整个组**，被控用户调用只退出自己。
     * 所以按钮、确认正文、成功提示都必须成组取自 [GroupRoleUi]，不能在这里各写一句。
     */
    private fun confirmLeave() {
        val action = GroupRoleUi.leaveAction(
            lastUi?.role ?: groupViewModel.ui.value?.role ?: GroupApi.Role.NONE
        )
        AlertDialog.Builder(requireContext())
            .setTitle(action.labelRes)
            .setMessage(action.confirmRes)
            .setPositiveButton(action.labelRes) { _, _ -> groupViewModel.leaveGroup() }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════════
    // .cu 云中转发送（分块上传 → 下发）
    // ══════════════════════════════════════════════════════════════════

    /** 把选中的 Uri 复制到缓存目录；失败（空间不足 / 读不到）返回 null */
    private fun copyPickedToCache(uri: android.net.Uri): java.io.File? = runCatching {
        val name = (uri.lastPathSegment ?: "picked.cu").substringAfterLast('/').takeLast(24)
        val out = java.io.File(requireContext().cacheDir, "upload_${System.currentTimeMillis()}_$name")
        requireNotNull(requireContext().contentResolver.openInputStream(uri)).use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        app.registerTempFile(out.absolutePath)
        out
    }.getOrNull()

    /**
     * 发送前确认：告诉用户**发哪个文件给哪几台**（上传不可撤销，先说清楚）。
     *
     * 没勾设备就直接说"先选设备"——没有目标就不该产生一次上传（那会白白占用服务器空间）。
     */
    private fun confirmAndSendCu(file: java.io.File) {
        val sns = groupViewModel.selectedSns()
        if (sns.isEmpty()) {
            toast(getString(R.string.group_pick_device_first))
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.blob_send_title)
            .setMessage(getString(R.string.blob_send_confirm_fmt, file.name, sns.size))
            .setPositiveButton(R.string.blob_send_go) { _, _ -> uploadAndSendCu(file, sns) }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    /** 上传（带进度）→ 成功才下发 `kind=5`；失败按档位如实提示 */
    private fun uploadAndSendCu(file: java.io.File, sns: List<Long>) {
        if (!app.sessionGate.hasToken()) {
            toast(getString(R.string.blob_need_login))
            return
        }
        // 体积预判：**上传之前**判（判完才决定要不要花流量传上去再被服务器拒）。
        when (val size = groupViewModel.checkCuSize(file.length(), sns)) {
            is GroupAllow.CuSize.OverGlobalCap -> {
                toast(getString(R.string.blob_over_cap_fmt, mbText(size.capBytes)))
                return
            }

            is GroupAllow.CuSize.OverDeviceCap -> {
                toast(getString(R.string.blob_too_big_fmt, mbText(size.capBytes)))
                return
            }

            GroupAllow.CuSize.Ok -> Unit
        }
        binding.tvProgress.isVisible = true
        binding.tvProgress.text = getString(R.string.blob_uploading_short, 0)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val session = CuRelay.upload(
                    client = app.serverClient,
                    file = file,
                    onProgress = { sent, total ->
                        val percent = if (total <= 0L) 0 else ((sent * 100) / total).toInt()
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                // B2c：普通模式只报百分比；已传/总量 KB 只在开发者模式
                                binding.tvProgress.text = if (DeveloperMode.isEnabled()) {
                                    getString(
                                        R.string.blob_uploading_fmt,
                                        percent,
                                        "${sent / 1024}/${total / 1024} KB"
                                    )
                                } else {
                                    getString(R.string.blob_uploading_short, percent)
                                }
                            }
                        }
                    }
                )
                binding.tvProgress.text = getString(R.string.blob_upload_done)
                // E06：把文件字节数一起下发，被控端才能在下载前判 4010
                groupViewModel.sendCu(sns, file.length()) { session.blobId }
            } catch (e: CuRelay.Cancelled) {
                toast(getString(R.string.blob_upload_cancelled))
            } catch (e: CuRelay.Expired) {
                toast(getString(R.string.blob_download_expired))
            } catch (e: ApiException) {
                val f = e.failure
                // 服务器口径：云存档配额满 ⇒ **1004 + field=size**、HTTP 200、刻意不带退避
                if (f is ApiFailure.Business && f.code == ApiCode.BAD_PARAM && f.field == "size") {
                    toast(getString(R.string.blob_quota_full))
                } else {
                    toast(NetText.reasonWithDetail(requireContext(), f))
                }
            } catch (e: Throwable) {
                // B2b：普通模式固定结论；原始异常只在开发者模式追加
                val detail = e.message ?: e.javaClass.simpleName
                val message = getString(R.string.blob_upload_failed)
                toast(
                    if (DeveloperMode.isEnabled() && detail.isNotBlank()) "$message [$detail]" else message
                )
            } finally {
                if (_binding != null) binding.tvProgress.isVisible = false
            }
        }
    }

    /** 字节数 → 人话容量（提示语里只用 MB 口径，够用且不会出现 7.0MB 与 7MB 两种写法） */
    private fun mbText(bytes: Long): String =
        getString(R.string.group_mb_fmt, (bytes / (1024 * 1024)).toInt())

    /**
     * 「权限」对话框：勾选**我这台设备**允许被控制的操作 → `POST /group/member_perm`。
     *
     * 位与文案一一对应（服务器 `KIND_BIT` = 对外契约，见 [GroupApi.Permission]）；
     * 服务器只接受 0~15，这里由位图天然保证。
     */
    private fun showPermDialog(sn: Long) {
        val bits = intArrayOf(
            GroupApi.Permission.BRIGHTNESS,
            GroupApi.Permission.CU,
            GroupApi.Permission.ROTATION,
            GroupApi.Permission.PAUSE
        )
        val labels = arrayOf(
            getString(R.string.group_perm_brightness),
            getString(R.string.group_perm_cu),
            getString(R.string.group_perm_rotation),
            getString(R.string.group_perm_pause)
        )
        val current = groupViewModel.allowMaskOf(sn)
        val checked = BooleanArray(bits.size) { (current and bits[it]) != 0 }

        AlertDialog.Builder(requireContext())
            .setTitle(
                if (DeveloperMode.isEnabled()) {
                    getString(R.string.group_perm_title_dev_fmt, sn)
                } else {
                    getString(R.string.group_perm_title_short)
                }
            )
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(R.string.group_perm_save) { _, _ ->
                var mask = 0
                bits.forEachIndexed { i, b -> if (checked[i]) mask = mask or b }
                groupViewModel.setMemberPerm(sn, mask)
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════════
    // 成员列表
    // ══════════════════════════════════════════════════════════════════

    /**
     * 成员列表适配器（**行视图在代码里搭**：行内没有可复用的布局文件，也不需要新 id 资源）。
     *
     * 勾选状态由外部（`GroupUiState.selected`）持有，所以每次提交都是"文本 + 勾选"一起重写 ——
     * 不做局部 diff：行数 ≤16，整体重写比"猜哪一行变了"更不容易出错。
     */
    private class MembersAdapter(
        private val context: Context,
        private val onToggle: (Long, Boolean) -> Unit,
        /** 点「权限」：只有"我的设备"那一行有这个按钮（服务器只让归属者改自己的） */
        private val onEditPerm: (Long) -> Unit
    ) : RecyclerView.Adapter<MembersAdapter.Holder>() {

        private var rows: List<GroupViewModel.MemberRow> = emptyList()
        private var selected: Set<Long> = emptySet()

        fun submit(rows: List<GroupViewModel.MemberRow>, selected: Set<Long>) {
            this.rows = rows
            this.selected = selected
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(parent.context)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            val member = row.member

            holder.check.setOnCheckedChangeListener(null)
            holder.check.isChecked = member.sn in selected
            holder.check.setOnCheckedChangeListener { _, checked -> onToggle(member.sn, checked) }

            // 第一行 = 设备标识 + 归属者名（服务器给的是打码名 `a***n`）
            // B2c：普通模式只显示"设备 …后4位"；完整 SN 只在开发者模式
            holder.line1.text = if (DeveloperMode.isEnabled()) {
                context.getString(R.string.device_sn_fmt, member.sn)
            } else {
                context.getString(R.string.group_member_device_fmt, (member.sn % 10000L).toInt())
            }
            val owner = member.ownerName.takeIf { it.isNotBlank() } ?: member.ownerMasked
            if (owner.isNotBlank()) {
                holder.line1.append("  " + context.getString(R.string.group_search_result_fmt, owner))
            }

            // 第二行 = 在线/离线 + 播放状态 + 权限摘要
            val online = context.getString(
                if (member.online) R.string.group_member_online else R.string.group_member_offline
            )
            val playing = context.getString(
                if (member.deviceState == DEVICE_STATE_PLAYING) {
                    R.string.group_member_playing
                } else {
                    R.string.group_member_paused
                }
            )
            val perm = context.getString(R.string.group_perm_prefix) +
                GroupApi.Permission.describe(member.allowMask).joinToString(" · ")
            holder.line2.text = "$online · $playing · $perm"

            // 「权限」按钮：只在我自己的设备上出现（收窄的是"我允许被控制什么"）
            holder.perm.isVisible = member.mine
            holder.perm.setOnClickListener(null)
            if (member.mine) {
                holder.perm.text = context.getString(R.string.group_perm_edit)
                holder.perm.setOnClickListener { onEditPerm(member.sn) }
            }

            // 第三行 = 这台设备上一次指令的结果（服务器只给状态，人话在这里拼）
            val outcome = row.outcome
            holder.line3.isVisible = outcome != null
            if (outcome != null) {
                holder.line3.text = if (outcome.state == CmdApi.TargetState.OK) {
                    context.getString(R.string.group_result_ok)
                } else {
                    RemoteFailureText.devicePrefix(outcome.sn) +
                        context.getString(R.string.group_result_fail_fmt, outcome.failReason(context))
                }
            }
        }

        /**
         * 行视图：CheckBox + 三行文字。
         *
         * 全部在代码里搭（**不新增 item 布局文件**）：行内容每次绑定整体重写，
         * 行内控件 id 由 `View.generateViewId()` 分配，不与既有 `item_*.xml` 抢 id 资源。
         */
        class Holder(context: Context) : RecyclerView.ViewHolder(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 6f), 0, dp(context, 6f))
            }
        ) {
            val check = CheckBox(context).apply {
                id = View.generateViewId()
                // 深色主题下 CheckBox 默认取系统配色，这里显式用主题主色
                buttonTintList = android.content.res.ColorStateList.valueOf(
                    resolveColor(context, com.google.android.material.R.attr.colorPrimary)
                )
            }

            val line1 = TextView(context).apply {
                id = View.generateViewId()
                textSize = 14f
                setTextColor(resolveColor(context, com.google.android.material.R.attr.colorOnSurface))
            }

            val line2 = TextView(context).apply {
                id = View.generateViewId()
                textSize = 11f
                setTextColor(resolveColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant))
            }

            val line3 = TextView(context).apply {
                id = View.generateViewId()
                textSize = 11f
                setTextColor(resolveColor(context, com.google.android.material.R.attr.colorPrimary))
            }

            /** 「权限」小按钮（只有 my 行可见；样式与行内其它控件一致，纯代码搭） */
            val perm = TextView(context).apply {
                id = View.generateViewId()
                textSize = 12f
                setPadding(dp(context, 10f), dp(context, 4f), dp(context, 10f), dp(context, 4f))
                setTextColor(resolveColor(context, com.google.android.material.R.attr.colorPrimary))
                visibility = View.GONE
            }

            init {
                val row = itemView as LinearLayout
                row.addView(check, LinearLayout.LayoutParams(dp(context, 40f), dp(context, 40f)))
                row.addView(perm, LinearLayout.LayoutParams(dp(context, 56f), dp(context, 40f)))
                val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                column.addView(line1)
                column.addView(line2)
                column.addView(line3)
                row.addView(
                    column,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
        }

        private companion object {
            /**
             * 设备状态 `0x27` 上报里的"播放中"。
             *
             * 口径由我们自己的上报端定义（`BleDeviceGateway.deviceState()`）：0 = 播放中、
             * 1 = 已暂停；其余（含未知/null）一律显示"已暂停"——宁可显示"已暂停"
             * （用户点一下继续就能纠正），也不显示一个乐观的"播放中"。
             */
            const val DEVICE_STATE_PLAYING = 0

            fun dp(context: Context, value: Float): Int =
                (value * context.resources.displayMetrics.density).toInt()

            /** 主题属性 → 颜色（代码搭视图时拿不到 XML 里的 `?attr/colorOnSurface`） */
            fun resolveColor(context: Context, attr: Int): Int {
                val typed = android.util.TypedValue()
                context.theme.resolveAttribute(attr, typed, true)
                return if (typed.resourceId != 0) {
                    ContextCompat.getColor(context, typed.resourceId)
                } else {
                    typed.data
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 小工具
    // ══════════════════════════════════════════════════════════════════

    private fun text(field: android.widget.EditText): String = field.text?.toString().orEmpty().trim()

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        approvalDialog?.dismiss()
        approvalDialog = null
        super.onDestroyView()
        _binding = null
    }
}
