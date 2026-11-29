package com.asurtr.cuso4__v1.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.ApiResult
import com.asurtr.cuso4__v1.net.apiCallSuspend
import com.asurtr.cuso4__v1.net.GroupAllow
import com.asurtr.cuso4__v1.net.isSessionInvalid
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.net.GroupApi
import com.asurtr.cuso4__v1.net.HandshakeOutcome
import com.asurtr.cuso4__v1.ui.group.GroupRoleUi
import com.asurtr.cuso4__v1.ui.group.RemoteFailureText
import com.asurtr.cuso4__v1.util.DeveloperMode
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 组管理页（图片页 → 子页面）的状态中枢（`DESIGN_账号与组管理_V1.md` §9）。
 *
 * 四条口径：
 *  1. **断网也要能用** —— 进页面先渲染 `group_cache`（§0.3-1），联网只是刷新；
 *     握手失败只提示原因，**不清缓存也不清界面**；
 *  2. **同一页面按角色显示不同内容** —— [GroupUiState.state] 的 `role` 三态是唯一分派依据，
 *     不另立"我是不是被控方"的第二份判断；
 *  3. **下发与看结果是两件事** —— `/cmd` 一发就返回，结果靠 [GroupViewModel.startPolling] 轮询
 *     `/cmd/status`（最多 20 次 × 每次 1 秒）；轮询只管控制者看结果，
 *     与 `next_in_sec`（被控端取件节奏）**毫无关系**；
 *  4. **网络全在 [CUSO4Application.appScope]** —— 与 `AccountViewModel` 同因同治：
 *     下发指令/批准入组不能被"转屏或点返回"取消掉，否则会出现"服务器已收到、界面以为没发生"。
 *
 * 线程模型：本类没有任何阻塞调用（`ServerClient` 内部切 IO）；结果一律 `postValue`。
 */
class GroupViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CUSO4Application
    private val client = app.serverClient
    private val prefs = app.preferenceHelper

    /** 组页面全部界面态（值不可变，改一次就 postValue 一份新的） */
    private val _ui = MutableLiveData(GroupUiState(state = loadCachedState()))
    val ui: LiveData<GroupUiState> = _ui

    /** 最近一次操作的失败原因（UI 用 `NetText.reasonOf` 转文案后 Toast） */
    private val _failure = MutableLiveData<ApiFailure?>()
    val failure: LiveData<ApiFailure?> = _failure

    /** 最近一次成功的提示文案资源（Toast = 轻量结果，§12 通知样式口径） */
    private val _success = MutableLiveData<Int?>()
    val success: LiveData<Int?> = _success

    /** 待批准请求需要弹一次窗（**一次性事件**，用完 [consumeApprovalDue] 消费） */
    private val _approvalDue = MutableLiveData(false)
    val approvalDue: LiveData<Boolean> = _approvalDue

    /**
     * 退出组成功 ⇒ 要求界面停掉被控前台服务（**一次性事件**）。
     *
     * 为什么不直接在 ViewModel 里停：`stopService` 要 Context（本类只有 Application），
     * 而"服务起停"这件事必须和开关点击在同一处，否则以后谁改了一处就会两家不一致。
     */
    private val _agentStopDue = MutableLiveData(false)
    val agentStopDue: LiveData<Boolean> = _agentStopDue

    /**
     * "刚被批准入组、已自动打开被控开关"（**一次性事件**，界面据此起前台服务 + 弹一次说明）。
     *
     * 口径（`DESIGN_账号与组管理_V1.md` §4 "加入组时自动开启、退出组时自动关闭"）：
     * 用户批准入组那一刻就等于同意了"允许被远程控制"，所以这里写偏好；
     * 起 `AgentService` 必须由界面时机做（前台服务不能在 ViewModel 里起）。
     */
    private val _agentAutoStarted = MutableLiveData(false)
    val agentAutoStarted: LiveData<Boolean> = _agentAutoStarted

    fun consumeAgentAutoStarted() {
        if (_agentAutoStarted.value == true) _agentAutoStarted.value = false
    }

    /** 令牌失效（`2001`）：本页据此跳登录页，并**保留**本地缓存 */
    private val _sessionExpired = MutableLiveData(false)
    val sessionExpired: LiveData<Boolean> = _sessionExpired

    private var pollJob: kotlinx.coroutines.Job? = null

    // ══════════════════════════════════════════════════════════════════
    // 公开状态（UI 只读）
    // ══════════════════════════════════════════════════════════════════

    /** 本机是否已有令牌（图片页与本页共用同一个判据） */
    fun hasStoredToken(): Boolean = app.tokenVault.load() != null   // 同一类坑：判登录态必须看能不能**解出**令牌（密文在≠令牌可用，见 AccountWiringTest）

    /** "允许被远程控制"开关的初值（不复用界面控件状态，免得转屏后自说自话） */
    fun agentEnabled(): Boolean = prefs.isAgentEnabled()

    /**
     * 被控端遮罩名（通知里"正在允许「谁」控制我"要显示的那个）。
     *
     * 为什么用**组名**：`/group/mine` 里被控方看不到控制者的账号名（服务器不回），
     * 只有组名是双方都拿得到的字段；宁可用一个真实的组名，也不编一个假名字。
     */
    fun agentControllerName(): String = stateOrNull()?.group?.name.orEmpty()

    // ══════════════════════════════════════════════════════════════════
    // 一次性事件的消费（与 AccountViewModel 同一套口径）
    // ══════════════════════════════════════════════════════════════════

    fun consumeFailure() {
        if (_failure.value != null) _failure.value = null
    }

    fun consumeSuccess() {
        if (_success.value != null) _success.value = null
    }

    fun consumeApprovalDue() {
        if (_approvalDue.value == true) _approvalDue.value = false
    }

    fun consumeAgentStopDue() {
        if (_agentStopDue.value == true) _agentStopDue.value = false
    }

    fun onSessionExpiredHandled() {
        if (_sessionExpired.value == true) _sessionExpired.value = false
    }

    /**
     * 从**本地缓存**重读一次组状态（设备页的 S4/S5 标记用；不发网络请求）。
     *
     * 为什么需要它：B1 以前组管理页用自己的一份 ViewModel，入组/退组后写的是 `group_cache`；
     * 设备页这份实例不会自动看到。B1b 起组管理栏与设备页宿主**共用 Activity 作用域实例**，
     * 但退组/入组仍可能发生在别处（S4/S5 的「退出组」、登录页返回），回到设备页时重读缓存即可，
     * 组页面逻辑仍然只有 `GroupViewModel` 一份。
     * 缓存不存在（刚退组）⇒ `state = null`，S4/S5 立即消失。
     */
    fun reloadCachedState() {
        val cached = loadCachedState()
        val previous = currentUi()
        _ui.postValue(
            previous.copy(
                state = cached,
                selected = previous.selected.filterTo(linkedSetOf()) { sn ->
                    cached?.role == GroupApi.Role.CONTROLLER &&
                        cached.members.any { it.sn == sn }
                }
            )
        )
    }

    // ══════════════════════════════════════════════════════════════════
    // 进页面：握手 → /group/mine
    // ══════════════════════════════════════════════════════════════════

    /**
     * 进页面 / 从登录页回来时刷新一次。
     *
     * 握手**失败不拦界面**：`NetText.reasonOf` 提示一句，然后照样显示缓存（§0.3 离线可用性优先）。
     * 未登录（没有本地令牌）时直接不发请求 —— 发了也只会拿回 `2001`，白费一次往返。
     */
    fun refresh() {
        if (!hasStoredToken()) return
        postBusy(true)
        app.appScope.launch {
            val outcome = runCatching { app.ensureHandshake(force = true) }.getOrNull()
            if (outcome is HandshakeOutcome.Failed) {
                // 缓存已经渲染在界面上，这里只补一句"为什么没刷新"
                _failure.postValue(outcome.failure)
            }
            loadMine()
            postBusy(false)
        }
    }

    /** 重新拉 `/group/mine` 并落缓存（批准/退出/入组成功后都走它） */
    private suspend fun loadMine() {
        val result = call { GroupApi.mine(client) }
        when (result) {
            is ApiResult.Ok -> applyState(result.value)
            is ApiResult.Err -> postFailure(result.failure)
        }
    }

    /** 把服务器结果落盘 + 投给界面；待批准请求顺带触发一次弹窗 */
    private fun applyState(state: GroupApi.MineState) {
        prefs.setGroupCacheJson(encodeCache(state.role, state.group, state.members, state.requests))
        // 执行器要用的那份"我允许被控制什么"快照（唯一写入点，见 GroupAllow 的类注释）
        prefs.setGroupAllowRaw(GroupAllow.encode(state.members))
        _ui.postValue(
            GroupUiState(
                state = state,
                selected = currentUi().selected.filterTo(linkedSetOf()) { sn ->
                    state.role == GroupApi.Role.CONTROLLER && state.members.any { it.sn == sn }
                }
            )
        )
        if (state.requests.isNotEmpty()) _approvalDue.postValue(true)
    }

    // ══════════════════════════════════════════════════════════════════
    // 未入组：搜索 / 请求加入
    // ══════════════════════════════════════════════════════════════════

    /**
     * 搜 SN（`/group/search_sn`）。
     *
     * `in_group` / `mine` 的两种"不该发起"在这里只是**提示**：真正拦下发的是服务器
     * （`3010` 已在组、`3011` 设备已在别的组），本地拦是为了省一次往返。
     *
     * @param raw 用户输入原文（这里负责 trim 与合法性判定）
     */
    fun searchSn(raw: String) {
        val sn = raw.trim().toLongOrNull()
        if (sn == null || sn <= 0L) {
            // 本地输入校验：这**不是**服务器码能表达的事（服务器 3005 是"SN 不属于你"），
            // 所以用 BAD_PARAM + 一句人话，别借 SN_NOT_OWNED 的壳
            _ui.postValue(currentUi().copy(searchResult = null))
            _failure.postValue(ApiFailure.Business(ApiCode.BAD_PARAM, "请输入数字设备 SN"))
            return
        }
        postBusy(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { GroupApi.searchSn(client, sn) }
            postBusy(false)
            when (result) {
                is ApiResult.Ok -> _ui.postValue(currentUi().copy(searchResult = result.value))
                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    /**
     * 请求加入（`/group/join_request`）。
     *
     * 服务器有两种成功形态：
     *  · 普通情况：写一条待批请求 ⇒ 提示"已发送，等对方批准"，再拉 `/group/mine`
     *    （服务器会在这一步自动创建"我的组"，界面要从"未入组"翻到"等待批准"）；
     *  · **控制者添加自己的设备**：服务器**直接入组**（`auto_joined=true`）⇒ 必须提示
     *    "已加入组"，并同样重拉 `/group/mine` 把 `group_id`/成员/角色落到缓存与界面。
     *    旧实现无条件提示"申请已发送"，用户会一直等一个不会来的批准（E13）。
     */
    fun requestJoin(raw: String) {
        val sn = raw.trim().toLongOrNull()
        if (sn == null || sn <= 0L) {
            _failure.postValue(ApiFailure.Business(ApiCode.BAD_PARAM, "请输入数字设备 SN"))
            return
        }
        if (isBusy()) return
        postBusy(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { GroupApi.joinRequest(client, sn) }
            if (result is ApiResult.Ok) {
                _success.postValue(
                    if (result.value.autoJoined) R.string.group_joined   // "已加入组"
                    else R.string.group_join_sent                        // "已发送请求…"
                )
                loadMine()
            } else if (result is ApiResult.Err) {
                postFailure(result.failure)
            }
            postBusy(false)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 批准 / 拒绝入组请求
    // ══════════════════════════════════════════════════════════════════

    /**
     * 批准或拒绝一条待批请求；**批准后重新拉 `/group/mine`**（我会从"未入组"变成"被控方"，
     * 页面主体要换一套内容，本地猜测没有任何意义）。
     */
    fun answerRequest(requestId: Long, allow: Boolean) {
        if (isBusy()) return
        postBusy(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { GroupApi.answerRequest(client, requestId, allow) }
            if (result is ApiResult.Ok) {
                if (allow) {
                    _success.postValue(R.string.group_joined)
                    // 入组 = 同意被远程控制（文档 §4）：写偏好，并让界面起前台服务 + 弹一次说明
                    prefs.setAgentEnabled(true)
                    _agentAutoStarted.postValue(true)
                    loadMine()
                } else {
                    // 拒绝也要重拉：这条请求已从列表里消失，留着它下次进来还会再弹一次
                    loadMine()
                }
            } else if (result is ApiResult.Err) {
                postFailure(result.failure)
            }
            postBusy(false)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 被控端开关
    // ══════════════════════════════════════════════════════════════════

    /**
     * 收窄/放开**我这台设备**允许被控制的操作（`POST /group/member_perm`，`allow_mask` 0~15）。
     *
     * 只有归属账号本人能改自己的设备（服务器 `Group.php` 的 `memberPerm` 会核对 `member_id`），
     * 所以这个入口只出现在"我自己的设备"那一行上。改完必须重拉 `/group/mine`：
     * 权限是服务器的事实，本地猜一个掩码只会让界面与服务器说法不一致。
     */
    fun setMemberPerm(sn: Long, allowMask: Int) {
        if (isBusy()) return
        postBusy(true)
        app.appScope.launch {
            val result = call { GroupApi.setMemberPerm(client, sn, allowMask) }
            if (result is ApiResult.Ok) {
                _success.postValue(R.string.group_perm_saved)
                loadMine()
            } else if (result is ApiResult.Err) {
                postFailure(result.failure)
            }
            postBusy(false)
        }
    }

    /** 这台设备当前的掩码（只读；界面用它初始化权限对话框） */
    fun allowMaskOf(sn: Long): Int =
        stateOrNull()?.members?.firstOrNull { it.sn == sn }?.allowMask ?: GroupApi.Permission.ALL

    /**
     * `.cu` 体积预判（上传**之前**判；判据在 [GroupAllow.cuSizeCheck]，这里只负责喂数据）。
     *
     * 目标容量来自 `/group/mine` 的 `user_area_bytes`（服务器没给就是 null ⇒ 不拦，
     * 由服务器在 `/cmd` 时按真实容量回 `4010`）。
     */
    fun checkCuSize(fileBytes: Long, sns: List<Long>): GroupAllow.CuSize {
        val members = stateOrNull()?.members.orEmpty()
        val caps = sns.map { sn -> members.firstOrNull { it.sn == sn }?.userAreaBytes }
        return GroupAllow.cuSizeCheck(fileBytes, caps)
    }

    /**
     * "允许被远程控制"开关（**只记偏好**）。
     *
     * 前台服务 `AgentService` 的起停留在界面层做：`startForegroundService` 必须由界面时机触发，
     * ViewModel 里没有 Context 也不该有；这样"开关与服务"的对应关系在 Activity 里一眼能看全。
     *
     * 关掉之后服务器不下发（§9.5 已裁决），所以这里不做"先上报再停服务"的顺序讲究。
     */
    fun setAgentEnabled(enabled: Boolean) {
        prefs.setAgentEnabled(enabled)
    }

    // ══════════════════════════════════════════════════════════════════
    // 控制者：勾选 / 下发 / 看结果
    // ══════════════════════════════════════════════════════════════════

    /** 勾选/取消一台（**只允许勾选当前批次里真实存在的 SN**，避免列表刷新后残留幽灵选中） */
    fun toggleSelection(sn: Long, checked: Boolean) {
        val ui = currentUi()
        val next = ui.selected.toMutableSet()
        if (checked) next.add(sn) else next.remove(sn)
        _ui.postValue(ui.copy(selected = next))
    }

    fun selectedSns(): List<Long> = currentUi().selected.toList()

    /**
     * 下发一条指令（`/cmd`）。
     *
     * `clientCmdId` 由 APP 生成（幂等键：同一键 10 分钟内服务器只建一条），
     * 所以"用户连点两下"不会变成两条指令，但**重试同一件事必须换新键**（这里每次都换）。
     *
     * @param onNoSelection 一台都没勾时的提示（本地拦下，不发请求）
     */
    fun sendCommand(kind: CmdApi.Kind, params: JSONObject, onNoSelection: () -> Unit) {
        val sns = selectedSns()
        if (sns.isEmpty()) {
            onNoSelection()
            return
        }
        dispatch(kind, sns, params)
    }

    /**
     * `.cu` 下发（`kind=5`）。
     *
     * [blobIdProvider] 为 null（本地/已生成两条路都没接上真实 blob）时**如实提示"即将提供"**，
     * 绝不发一条 `params` 里没有 `blob_id` 的指令去骗服务器。
     *
     * **E06**：[sizeBytes]（文件字节数，来自上传前的本地文件）会随 `params` 一起下发。
     * 被控端据此在**下载之前**就能用设备用户区判 `4010`；服务器只原样中转 `params`，
     * 不带这个键的旧控制者仍然可用（被控端退化为下载后按真实长度复核）。
     */
    fun sendCu(sns: List<Long>, sizeBytes: Long? = null, blobIdProvider: () -> String?) {
        if (sns.isEmpty()) return
        val blobId = blobIdProvider()
        if (blobId.isNullOrBlank()) {
            // 调用方只在**上传成功拿到 blob_id** 之后才该走到这里 ⇒ 走到这条说明是内部错误，
            // 该如实说"没有可发送的文件"，绝不发一条没有 blob_id 的假指令去骗服务器
            _success.postValue(R.string.blob_no_source)
            return
        }
        val params = JSONObject().put("blob_id", blobId)
        if (sizeBytes != null && sizeBytes > 0L) params.put("size", sizeBytes)
        dispatch(CmdApi.Kind.SEND_CU, sns, params)
    }

    /** 下发 + 起轮询（两条控制路径唯一的共同实现，免得"哪个按钮忘了轮询"） */
    private fun dispatch(kind: CmdApi.Kind, sns: List<Long>, params: JSONObject) {
        if (isBusy()) return
        postBusy(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val clientCmdId = UUID.randomUUID().toString()
            val result = call { CmdApi.create(client, kind, sns, params, clientCmdId) }
            postBusy(false)
            when (result) {
                is ApiResult.Ok -> {
                    val cmdId = result.value.cmdId
                    if (cmdId <= 0L) {
                        // 服务器说成功却没给 cmd_id ⇒ 没法看结果，如实当协议错误
                        postFailure(ApiFailure.Malformed("cmd ok without cmd_id"))
                        return@launch
                    }
                    startPolling(cmdId, sns)
                }

                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    /**
     * 轮询 `/cmd/status` 看结果（最多 [POLL_MAX] 次、每 [POLL_INTERVAL_MS] 一次）。
     *
     * 三条边界：
     *  1. **只管控制者看进度**，与被控端的 `next_in_sec` 取件节奏无关；
     *  2. **所有目标都到终态就立刻停**（省流量，也免得进度行一直转）；
     *  3. 轮询失败**不弹错**：整条指令的下发结果已经在界面上了，网络抖动再弹一次只会重复打扰。
     */
    private fun startPolling(cmdId: Long, sns: List<Long>) {
        pollJob?.cancel()
        // 进度行的总台数**用下发时的台数**，不跟着 `/cmd/status` 回包走：
        // 万一服务器少回一台，进度会变成"2/2 已完成"却只看见 1 台结果，那才是真的骗人。
        val total = sns.size
        val dispatched = sns.toHashSet()
        _ui.postValue(
            currentUi().copy(
                selected = emptySet(),
                progress = CmdProgress(cmdId = cmdId, total = total, finished = 0)
            )
        )
        pollJob = app.appScope.launch {
            for (round in 0 until POLL_MAX) {
                delay(POLL_INTERVAL_MS)
                val result = call { CmdApi.status(client, cmdId) }
                if (result is ApiResult.Err) break
                val status = (result as ApiResult.Ok).value
                val outcomes = LinkedHashMap<Long, TargetOutcome>()
                for (t in status.targets) {
                    if (t.sn !in dispatched) continue
                    outcomes[t.sn] = TargetOutcome(
                        sn = t.sn,
                        state = t.state,
                        errorCode = t.errorCode,
                        errorText = t.errorText
                    )
                }
                val finished = outcomes.values.count { it.state.terminal }
                val done = status.done || finished == total
                _ui.postValue(
                    currentUi().copy(
                        progress = CmdProgress(
                            cmdId = cmdId,
                            total = total,
                            finished = finished,
                            done = done,
                            outcomes = outcomes
                        )
                    )
                )
                if (done) return@launch
            }
            // 轮询次数用完仍未终态：进度行留在最后一次的样子（不显示"已完成"，免得骗人）
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 退出组
    // ══════════════════════════════════════════════════════════════════

    /**
     * 离开组（B2a 按角色分派，文案/语义唯一来源是 [GroupRoleUi]）：
     *  · **控制者** ⇒ 删除（解散）组，走 [GroupApi.deleteGroup]（服务器 `/group/leave` 的解散分支）；
     *  · **被控用户** ⇒ 退出组，走 [GroupApi.leave]。
     *
     * 与 §9.5 的裁决对齐：**离开组自动关掉"允许被远程控制"** —— 这里只写偏好，
     * 真正的 `stopService` 由界面观察 [agentStopDue] 执行（ViewModel 没有 Context）。
     * 缓存一并清掉：组已经不存在了，留着旧组名只会在断网时显示一个已解散的组。
     * **本地队列/预设/规格一件不动** —— 离开组只影响组，不是"清数据"。
     */
    fun leaveGroup() {
        if (isBusy()) return
        // 角色在发起请求前捕获：成功回调时界面态可能已被别的刷新改掉，成功文案必须与这次动作一致
        val action = GroupRoleUi.leaveAction(stateOrNull()?.role ?: GroupApi.Role.NONE)
        postBusy(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call {
                if (action == GroupRoleUi.LeaveAction.DELETE) {
                    GroupApi.deleteGroup(client)
                } else {
                    GroupApi.leave(client)
                }
            }
            if (result is ApiResult.Ok) {
                prefs.setAgentEnabled(false)
                // 离开组 ⇒ 快照作废（留着会让执行器以为"我还在组里"）
                prefs.setGroupAllowRaw(null)
                prefs.setGroupCacheJson(null)
                _agentStopDue.postValue(true)
                _success.postValue(action.successRes)
                loadMine()
            } else if (result is ApiResult.Err) {
                postFailure(result.failure)
            }
            postBusy(false)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 内部：状态读写
    // ══════════════════════════════════════════════════════════════════

    /** 当前界面态（主线程读；`LiveData.value` 只在主线程有意义） */
    private fun currentUi(): GroupUiState = _ui.value ?: GroupUiState()

    private fun stateOrNull(): GroupApi.MineState? = _ui.value?.state

    private fun isBusy(): Boolean = _ui.value?.busy == true

    private fun postBusy(busy: Boolean) {
        _ui.postValue(currentUi().copy(busy = busy))
    }

    private fun postFailure(failure: ApiFailure) {
        // 会话失效（2001 令牌无效 / 2008 账号被停用）⇒ 清会话并跳登录页；
        // 本地缓存一件不动（那是"这台手机上次看到的组长什么样"，不是会话）
        if (failure.isSessionInvalid()) {
            app.sessionGate.onSessionInvalid()
            _sessionExpired.postValue(true)
        }
        _failure.postValue(failure)
    }

    // ══════════════════════════════════════════════════════════════════
    // 内部：缓存
    // ══════════════════════════════════════════════════════════════════

    /**
     * 缓存编码（字段名与服务器逐字一致，`group` 用 `group_name` 平铺）。
     *
     * **绝不写令牌**：这里是"这台手机上次看到的组长什么样"，不是会话存档；
     * 令牌只在 `net/TokenVault` 里加密存一份。
     */
    private fun encodeCache(
        role: GroupApi.Role,
        group: GroupApi.GroupInfo?,
        members: List<GroupApi.Member>,
        requests: List<GroupApi.JoinRequest>
    ): String {
        val memberArr = JSONArray()
        for (m in members) {
            memberArr.put(
                JSONObject()
                    .put("sn", m.sn)
                    .put("owner_name", m.ownerName)
                    .put("owner_masked", m.ownerMasked)
                    .put("allow_mask", m.allowMask)
                    .put("online", m.online)
                    .put("agent_enabled", m.agentEnabled)
                    .put("device_state", m.deviceState ?: JSONObject.NULL)
                    .put("mine", m.mine)
            )
        }
        val reqArr = JSONArray()
        for (r in requests) {
            reqArr.put(
                JSONObject()
                    .put("request_id", r.requestId)
                    .put("sn", r.sn)
                    .put("from_masked", r.fromMasked)
                    .put("expires_at", r.expiresAtSec)
            )
        }
        return JSONObject()
            .put("role", role.wire)
            .put("member_count", group?.memberCount ?: 0)
            .put("members", memberArr)
            .put("requests", reqArr)
            .apply {
                // 没组就**不写这些键**：写 `JSONObject.NULL` 再读回来会得到字符串 "null"
                // （`optString` 对 NULL 的处理在各版本上不一致），于是断网时界面会出现一个叫"null"的组。
                // E13 起连 `group_id` 一起缓存：自动入组返回的 group_id 是服务器事实，
                // 断网重开时也要能还原（以前只存名字，id 恒 0）。
                if (group != null) {
                    put("group_id", group.id)
                    put("group_name", group.name)
                }
            }
            .toString()
    }

    /** 缓存解码（解析不出来一律当"没有缓存"，绝不把半截 JSON 显示成组信息） */
    private fun loadCachedState(): GroupApi.MineState? = runCatching {
        val raw = prefs.getGroupCacheJson() ?: return@runCatching null
        val json = JSONObject(raw)
        val name = json.optString("group_name").takeIf { it.isNotEmpty() && it != "null" }
        val group = name?.let {
            GroupApi.GroupInfo(
                id = json.optLong("group_id", 0L),   // E13 起缓存里带 id；旧存档没有则退回 0
                name = it,
                createdAtSec = 0L,
                memberCount = json.optInt("member_count", 0),
                maxDevices = 0
            )
        }
        GroupApi.MineState(
            role = GroupApi.Role.fromWire(json.optString("role")),
            group = group,
            members = GroupApi.parseMembers(json.optJSONArray("members")),
            requests = GroupApi.parseRequests(json.optJSONArray("requests"))
        )
    }.getOrNull()

    // ══════════════════════════════════════════════════════════════════
    // 内部：网络
    // ══════════════════════════════════════════════════════════════════

    /**
     * 调一次可能抛 [ApiException] 的挂起函数，折成"值或失败原因"。
     *
     * **只有一处实现**：`net/ApiFailure.kt` 的 [apiCallSuspend]（本类与 `AccountViewModel`
     * 曾经各写一份一模一样的 8 行等价物 ⇒ 已合并）。这里只留一个本地别名，
     * 让下面几十处 `call { ... }` 调用点保持原样。
     */
    private suspend fun <T> call(block: suspend () -> T): ApiResult<T> = apiCallSuspend(block)

    // ══════════════════════════════════════════════════════════════════
    // 数据结构（全部不可变；UI 只读）
    // ══════════════════════════════════════════════════════════════════

    /** 组页面界面态 */
    data class GroupUiState(
        /** `/group/mine` 的结果；null = 既没缓存也没拉到 */
        val state: GroupApi.MineState? = null,
        /** 控制者勾选的设备（**跨列表刷新保留**，只在设备真的消失时丢弃） */
        val selected: Set<Long> = emptySet(),
        /** 请求进行中（按钮置灰 + 顶部进度条） */
        val busy: Boolean = false,
        /** 未入组时最近一次搜索的结果 */
        val searchResult: GroupApi.SearchResult? = null,
        /** 控制者最近一批指令的进度；null = 本页还没下发过 */
        val progress: CmdProgress? = null
    ) {
        val role: GroupApi.Role get() = state?.role ?: GroupApi.Role.NONE

        val group: GroupApi.GroupInfo? get() = state?.group

        val members: List<GroupApi.Member> get() = state?.members.orEmpty()

        val requests: List<GroupApi.JoinRequest> get() = state?.requests.orEmpty()

        /** 已入组（不看角色，只看"我确实在一个组里"） */
        val inGroup: Boolean get() = state?.inGroup == true

        /** 我的设备在这个组里（被控方视角的关键判据） */
        val myDeviceInGroup: Boolean get() = members.any { it.mine }

        /**
         * 是否显示"允许被远程控制"开关。
         *
         * 判据 = `role == member` **或** 我的设备在组里（§9.1：我是被控设备方）。
         * 控制者自己的设备也在组里（`mine = true`）时**同样显示**：那台手机确实会被
         * 自己的另一个账号控制，不给开关就等于用户没法掐断。
         */
        val showsAgentSwitch: Boolean
            get() = if (!inGroup) false else role == GroupApi.Role.MEMBER || myDeviceInGroup

        /** 列表行 = 成员 + 我这批指令给它结果（有就带上） */
        val memberRows: List<MemberRow>
            get() = members.map { member ->
                MemberRow(member = member, outcome = progress?.outcomes?.get(member.sn))
            }

        /** 已勾选的台数（底部"已选 N 台"与按钮可用性都用它） */
        val selectedCount: Int get() = selected.size
    }

    /** 列表一行：成员本身 + （可选）最近一批指令发给它的结果 */
    data class MemberRow(val member: GroupApi.Member, val outcome: TargetOutcome?)

    /** 单台设备的指令结果（终态由 [CmdApi.TargetState.terminal] 判定，UI 不自己数状态码） */
    data class TargetOutcome(
        val sn: Long,
        val state: CmdApi.TargetState,
        val errorCode: Int?,
        val errorText: String?
    ) {
        /**
         * 失败原因文案（B2b：普通模式与技术信息隔离）。
         *
         *  · **普通模式**：只按 [RemoteFailureText.normalRes] 给固定结论（未知码 = 通用失败），
         *    **不显示**服务器 `error_text`（可能是 BLE 枚举/异常 message/完整 SN）；
         *  · **开发者模式**：保留原始 `error_text` + 错误码 + 语义名，便于排障。
         *
         * 绝不出现空白原因：原始文本与码都缺时退到通用结论。
         */
        fun failReason(context: android.content.Context): String {
            if (DeveloperMode.isEnabled()) {
                val detail = RemoteFailureText.devDetail(errorCode, errorText)
                if (detail.isNotBlank()) return detail
            }
            return context.getString(RemoteFailureText.normalRes(errorCode))
        }
    }

    /** 一批指令的进度（控制者侧的进度行） */
    data class CmdProgress(
        val cmdId: Long,
        /** 参与本次下发的总台数 */
        val total: Int,
        /** 已到终态的台数 */
        val finished: Int,
        /** 全部到终态 */
        val done: Boolean = false,
        val outcomes: Map<Long, TargetOutcome> = emptyMap()
    )

    private companion object {
        /** 轮询次数（口径写死：最多 20 次） */
        const val POLL_MAX = 20

        /** 轮询间隔（口径写死：每次 1 秒） */
        const val POLL_INTERVAL_MS = 1_000L
    }
}
