package com.asurtr.cuso4__v1.viewmodel

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.net.AccountApi
import com.asurtr.cuso4__v1.net.AccountRules
import com.asurtr.cuso4__v1.net.isSessionInvalid
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.ApiResult
import com.asurtr.cuso4__v1.net.apiCallSuspend
import com.asurtr.cuso4__v1.net.DeviceApi
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号页（登录/注册/找回）与个人中心的状态中枢。
 *
 * P2 起还管个人中心的「我的设备」（`/device/mine` + 认领 + 解绑，`DESIGN_账号与组管理_V1.md` §7）；
 * 它与资料区同一套缓存口径：**初值即缓存**、联网成功后再覆盖，断网照样显示上次的列表。
 *
 * 为什么所有网络调用都挂 [CUSO4Application.appScope] 而不是 viewModelScope：
 * 登录/注册/改密码都是**一次性、不能被取消**的动作 —— 用户在旋转屏幕或点返回的瞬间，
 * viewModelScope 会随 ViewModel 一起被取消，于是"令牌已经签发、本地却没存下来"
 * 这种最恶心的状态就会出现（用户以为登录失败，服务器上却多了一个会话）。
 *
 * 线程模型：本类里没有任何阻塞调用；网络在 [com.asurtr.cuso4__v1.net.ServerClient] 内部切 IO，
 * 结果一律用 `postValue` 投递（可从任意线程调用）。**绝不阻塞主线程。**
 *
 * 一次性事件的消费口径与本项目既有做法一致（见 `ControlViewModel.consumeDeviceEvent`）：
 * 取出后立刻置空，避免界面重建时重复弹同一个 Toast。
 */
class AccountViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CUSO4Application
    private val client = app.serverClient

    /** 主线程 Handler：ViewModel 里所有"要碰界面"的回调都必须从这里回到主线程 */
    private val main = Handler(Looper.getMainLooper())

    /**
     * 把一个界面回调送回主线程执行。
     *
     * 为什么必须有它：本类的方法都在 `app.appScope`（Dispatchers.Default）里跑网络，
     * 直接在协程里回调界面会出事 —— 真机上表现为**点"获取验证码"直接退出**：
     * 界面回调里 `CountDownTimer(...).start()` 会在没有 Looper 的后台线程上创建 Handler，
     * 抛 `RuntimeException: Can't create handler inside thread ... Looper.prepare()`。
     */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /**
     * 令牌仓：**用 Application 里那一份**（不要在这里 new）。
     * 两边各建一份 vault 时，"发出去的令牌"与"存下来的令牌"会各说各话 —— 这是真机踩过的坑。
     */
    private val vault = app.tokenVault

    /** 最近一次操作的失败原因（UI 用 [com.asurtr.cuso4__v1.net.NetText.reasonOf] 转文案后提示） */
    private val _failure = MutableLiveData<ApiFailure?>()
    val failure: LiveData<ApiFailure?> = _failure

    /** 最近一次操作成功的提示文案资源（Toast = 轻量结果，见 §12 通知样式口径） */
    private val _success = MutableLiveData<Int?>()
    val success: LiveData<Int?> = _success

    /** 令牌失效（`2001`）：各页面据此清本地令牌并跳登录页 */
    private val _sessionExpired = MutableLiveData(false)
    val sessionExpired: LiveData<Boolean> = _sessionExpired

    /** 请求进行中：界面据此禁用按钮 + 显示进度 */
    private val _busy = MutableLiveData(false)
    val busy: LiveData<Boolean> = _busy

    /** 本地校验失败：值是 strings.xml 的资源 id（不联网、不发请求） */
    private val _formError = MutableLiveData<Int?>()
    val formError: LiveData<Int?> = _formError

    /**
     * 当前资料快照：**先给缓存**（`preferenceHelper.getProfileJson()`），联网成功后再覆盖。
     * 断网也必须能显示上次的资料（§0.3-1：本地功能零网络依赖）。
     */
    private val _profile = MutableLiveData(loadCachedProfile())
    val profile: LiveData<AccountApi.Profile?> = _profile

    /** 本机是否已有令牌（决定"进个人中心"还是"先进登录页"） */
    private val _loggedIn = MutableLiveData(hasStoredToken())
    val loggedIn: LiveData<Boolean> = _loggedIn

    /** 服务器维护公告（来自握手回包，放个人中心顶部，**不弹窗**） */
    fun serverNotice(): String = app.preferenceHelper.getServerNotice()

    /** 令牌到期时刻（epoch 秒；0 = 未知） */
    fun tokenExpiresAtSec(): Long = vault.expiresAtSec()

    /**
     * 是否处于"已登录"状态。
     *
     * 判据是 **vault 能解出令牌**（顺带会清掉坏档/过期档），而不是"存档里有没有那串密文" ——
     * 后者在换机、Keystore 被清、令牌过期时会给出"看起来登录着、一发请求就 2001"的假象。
     */
    fun hasStoredToken(): Boolean = vault.load() != null

    // ══════════════════════════════════════════════════════════════════
    // 一次性事件的消费
    // ══════════════════════════════════════════════════════════════════

    /**
     * 消费掉一次性事件。
     *
     * 为什么**按事件各清各的**（而不是一个 `onEventShown()` 全清）：三种提示可能在同一帧里都有值
     * （例如令牌失效 ⇒ 既有 failure 又有 sessionExpired），"全清"会把还没被界面看到的另一条一起抹掉。
     *
     * 为什么要清：`MutableLiveData` 在界面重建（转屏/返回本页）时会把最后一个值再投递一遍，
     * 不消费就会反复弹同一条提示（与 `CUSO4Application.autoTierEvent` 同因同治）。
     */
    fun consumeFailure() {
        if (_failure.value != null) _failure.value = null
    }

    fun consumeSuccess() {
        if (_success.value != null) _success.value = null
    }

    fun consumeFormError() {
        if (_formError.value != null) _formError.value = null
    }

    /** 令牌失效提示已处理（跳转已发生），复位标志避免返回本页时又跳一次 */
    fun onSessionExpiredHandled() {
        if (_sessionExpired.value == true) _sessionExpired.value = false
    }

    // ══════════════════════════════════════════════════════════════════
    // 本地校验（两条硬规矩：两次密码不一致**不发请求**；格式错**不发请求**）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 校验登录表单（一个输入框收用户名或邮箱 ⇒ 只判空，是用户名还是邮箱交给服务器，
     * 免得我们"猜"错把合法邮箱拦下来）。
     */
    fun validateLogin(id: String, password: String): Int? = when {
        AccountRules.loginIdError(id) != null -> R.string.account_err_login_id
        password.isEmpty() -> R.string.account_err_password
        else -> null
    }

    /** 校验注册表单（五字段） */
    fun validateRegister(
        username: String,
        password: String,
        password2: String,
        email: String,
        code: String
    ): Int? = when {
        AccountRules.usernameError(username) != null -> R.string.account_err_username
        AccountRules.passwordError(password) != null -> R.string.account_err_password
        AccountRules.passwordConfirmMismatch(password, password2) -> R.string.account_err_password2
        AccountRules.emailError(email) != null -> R.string.account_err_email
        AccountRules.codeError(code) != null -> R.string.account_err_code
        else -> null
    }

    /** 校验"找回密码"表单（邮箱 + 验证码 + 新密码两次） */
    fun validateReset(email: String, code: String, newPassword: String, newPassword2: String): Int? = when {
        AccountRules.emailError(email) != null -> R.string.account_err_email
        AccountRules.codeError(code) != null -> R.string.account_err_code
        AccountRules.passwordError(newPassword) != null -> R.string.account_err_password
        AccountRules.passwordConfirmMismatch(newPassword, newPassword2) -> R.string.account_err_password2
        else -> null
    }

    // ══════════════════════════════════════════════════════════════════
    // 验证码（注册 purpose=1 / 改密码 2 / 改邮箱 3 / 找回 4）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 发验证码；成功时回调服务器给的冷却秒数（界面据此做"xx 秒后可重发"倒计时）。
     *
     * 故意**不在发码前做用户名/密码校验**：`/auth/email_code` 只认邮箱，
     * 提前拦下来会让"邮箱已占用"（`2004`）这类服务器才知道的结论永远拿不到。
     */
    fun sendEmailCode(
        email: String,
        purpose: Int,
        onCooldown: (Int) -> Unit
    ) {
        val emailErr = AccountRules.emailError(email)
        if (emailErr != null) {
            _formError.postValue(R.string.account_err_email)
            return
        }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            // §6.1：点任何联网功能前先重新握手（失败不自己报错 —— 让真正的请求给出准确原因）
            runCatching { app.ensureHandshake(force = true) }
            val result = call { AccountApi.emailCode(client, email, purpose) }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> {
                    _success.postValue(R.string.account_code_sent)
                    // 倒计时是界面动作（CountDownTimer 必须在有 Looper 的线程上创建）
                    onMain { onCooldown(result.value.coerceAtLeast(1)) }
                }

                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 登录 / 注册 / 找回
    // ══════════════════════════════════════════════════════════════════

    fun login(id: String, password: String) {
        validateLogin(id, password)?.let { return _formError.postValue(it) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { AccountApi.login(client, id, password, clientId()) }
            finishAuth(result, R.string.account_login_ok)
        }
    }

    fun register(username: String, password: String, password2: String, email: String, code: String) {
        validateRegister(username, password, password2, email, code)?.let { return _formError.postValue(it) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            // 注册成功服务器**直接发令牌**（省一次登录，见服务器文档 §3.1）
            val result = call { AccountApi.register(client, username, password, email, code, clientId()) }
            finishAuth(result, R.string.account_register_ok)
        }
    }

    fun resetPassword(email: String, code: String, newPassword: String, newPassword2: String) {
        validateReset(email, code, newPassword, newPassword2)?.let { return _formError.postValue(it) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call {
                AccountApi.changePassword(
                    client = client,
                    mode = MODE_RESET,
                    newPassword = newPassword,
                    code = code,
                    email = email,
                    loggedIn = false
                )
            }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> {
                    // 服务器已作废该账号全部会话，本地令牌留着只会误导 ⇒ 清掉，让用户去登录
                    vault.clear()
                    app.preferenceHelper.setProfileJson(null)
                    _profile.postValue(null)
                    clearDevices()
                    _loggedIn.postValue(false)
                    _success.postValue(R.string.account_reset_done)
                }

                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 个人中心
    // ══════════════════════════════════════════════════════════════════

    /** 拉一次资料（联网）；失败不影响缓存显示，只提示原因 */
    fun refreshProfile() {
        if (!hasStoredToken()) return
        app.appScope.launch {
            val result = call { AccountApi.profile(client) }
            when (result) {
                is ApiResult.Ok -> {
                    val fresh = result.value
                    if (fresh != null) {
                        cacheProfile(fresh)
                        _profile.postValue(fresh)
                    }
                }
                // 断网时**不提示**：缓存的资料照样显示，弹一条网络错误只会打扰用户
                is ApiResult.Err -> if (result.failure.isSessionInvalid()) postFailure(result.failure)
            }
        }
    }

    /** 改昵称（空串 = 清掉昵称，界面回落到用户名） */
    fun setNickname(nickname: String) {
        AccountRules.nicknameError(nickname)?.let { return _formError.postValue(R.string.account_err_nickname) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { AccountApi.setNickname(client, nickname) }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> {
                    // 服务器只回 {code}，本地把新昵称合进缓存（免得再跑一次 GET）
                    val merged = AccountApi.withNickname(_profile.value, nickname)
                    cacheProfile(merged)
                    _profile.postValue(merged)
                    _success.postValue(R.string.account_nickname_saved)
                }

                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    /**
     * 改密码（`mode=change`，验证码发到**当前邮箱**，`purpose=2`）。
     *
     * @param currentEmail 用户填的当前邮箱。**只用来做本地校验与"发码给谁"**，
     *   不随请求发给服务器 —— `mode=change` 的当前邮箱由服务器从会话里取（服务器文档 §3.4），
     *   多发一个字段只会让"客户端说的邮箱"和"令牌主人的邮箱"出现两份事实。
     * @param currentEmailCode 当前邮箱收到的验证码（服务器要它来证明"是本人"）
     */
    fun changePassword(
        currentEmail: String,
        currentEmailCode: String,
        newPassword: String,
        newPassword2: String
    ) {
        val err = when {
            AccountRules.emailError(currentEmail) != null -> R.string.account_err_email
            AccountRules.codeError(currentEmailCode) != null -> R.string.account_err_code
            AccountRules.passwordError(newPassword) != null -> R.string.account_err_password
            AccountRules.passwordConfirmMismatch(newPassword, newPassword2) -> R.string.account_err_password2
            else -> null
        }
        err?.let { return _formError.postValue(it) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call {
                AccountApi.changePassword(
                    client = client,
                    mode = MODE_CHANGE,
                    newPassword = newPassword,
                    code = currentEmailCode
                )
            }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> _success.postValue(R.string.account_password_changed)
                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    /** 改邮箱（验证码发到**新**邮箱，`purpose=3`） */
    fun changeEmail(newEmail: String, code: String) {
        val err = when {
            AccountRules.emailError(newEmail) != null -> R.string.account_err_email
            AccountRules.codeError(code) != null -> R.string.account_err_code
            else -> null
        }
        err?.let { return _formError.postValue(it) }
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { AccountApi.changeEmail(client, newEmail, code) }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> {
                    _success.postValue(R.string.account_email_changed)
                    // 打码邮箱变了，界面上的旧值必须刷新掉（服务器只回 {code}，只能再拉一次）
                    refreshProfileAfterChange()
                }

                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    /**
     * 退出登录。
     *
     * **只清令牌与联网缓存**（§4.2）：本地队列 / 用户预设 / 文本规格一律不动 ——
     * 所以这里既不调用任何清缓存的方法，也不碰 `PreferenceHelper` 里除令牌与资料缓存以外的键。
     *
     * 服务器作废令牌失败（断网）也必须把本地令牌清掉：用户点的是"退出"，
     * 留着本地令牌等于"退不出去"，下一次联网请求还会带着它。
     */
    fun logout() {
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { AccountApi.logout(client) } // 失败照常本地退出
            vault.clear()
            app.preferenceHelper.setProfileJson(null)
            _profile.postValue(null)
            clearDevices()
            _loggedIn.postValue(false)
            _busy.postValue(false)
            _success.postValue(R.string.account_logout_ok)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 我的设备（P2 设备归属；DESIGN_账号与组管理_V1.md §7）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 我的设备快照：**初值即缓存**（`preferenceHelper.getDevicesCacheJson()`），
     * 联网成功后再覆盖 —— 与 [profile] 同一口径（§0.3-1：本地显示零网络依赖）。
     */
    private val _devices = MutableLiveData(loadCachedDevices())
    val devices: LiveData<List<DeviceApi.BoundDevice>> = _devices

    /**
     * 设备区块的一次性提示（值是 strings.xml 的资源 id）。
     *
     * 为什么单开一条通道而不是复用 [failure]：`3001`（该设备已被他人绑定）**必须**说
     * "请联系原账号解绑"这句**可操作**的话，而 [failure] 经
     * [com.asurtr.cuso4__v1.net.NetText] 只会回服务器给的人话或"错误码 3001"，
     * 用户看完不知道该干什么。
     */
    private val _deviceNotice = MutableLiveData<Int?>()
    val deviceNotice: LiveData<Int?> = _deviceNotice

    fun consumeDeviceNotice() {
        if (_deviceNotice.value != null) _deviceNotice.value = null
    }

    /** 本机 BLE **当次连着的**设备（认领的唯一前提：SN 与容量都得是实测值） */
    data class HeldDevice(val sn: Long, val flashTotal: Long)

    /**
     * 取"当前连着的设备"（SN + 实测 Flash 总容量）；没连上或还没测到 ⇒ null
     * （界面据此提示"请先连上设备"，**一个请求都不发**）。
     *
     * 为什么容量取 **Flash 总容量**（`0x33` 的 `flash_total`，8MB/32MB）而**不是**用户区
     * （`0x2E` 的 `user_area_bytes`，7MB/31MB）：服务器拿 `flash_total` 跟出厂库的
     * `device.flash_bytes`（总容量）逐字节比对，差一点就回 `3004`
     * （`DESIGN_服务器端需求_V1.md` §6.1 ②：用户区是由 `flash_bytes` **推出**的）。
     * 同一份实测值也用在联网四重校验里（`DeviceVerifier` 传给 `WarrantyApi.verify`），
     * 两处口径一致。
     *
     * SN 与容量尽量取自**同一条** `0x33` 应答（同一台设备的同一帧）；`0x33` 没带容量时
     * 退回 `0x2E`，仍拿不到就不认领 —— 宁可让用户重连一次，也不发一个必定被 `3004` 拒掉的容量。
     */
    fun heldDevice(): HeldDevice? {
        val ble = app.bleClient
        if (!ble.isConnected()) return null
        val sn = app.deviceGateway.heldSn() ?: return null
        val info = ble.deviceInfo.value
        val flashTotal = info?.flashTotalBytes?.takeIf { it > 0L }
            ?: ble.lastStorageReply?.flashTotalBytes?.takeIf { it > 0L }
            ?: return null
        return HeldDevice(sn, flashTotal)
    }

    /** 拉一次"我的设备"（联网）；失败**不提示**（缓存的列表照样显示），只有令牌失效要跳登录 */
    fun refreshDevices() {
        if (!hasStoredToken()) return
        app.appScope.launch { loadDevices() }
    }

    /**
     * 认领设备（`POST /device/claim`，弱证明：当次 BLE 连接 + 出厂库记录一致）。
     *
     * [sn] / [flashTotal] 由界面从 [heldDevice] 取（都是**实测值**），本方法不再自己读 BLE ——
     * "谁在什么时候读的设备状态"只有一处，也不会在请求飞出去的那一刻又变一次。
     */
    fun claimDevice(sn: Long, flashTotal: Long) {
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { DeviceApi.claim(client, sn, flashTotal) }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> {
                    _success.postValue(R.string.devices_claim_ok)
                    // 立刻重拉列表（不等用户退出重进）；拉失败也还有刚认领成功这条提示
                    loadDevices()
                }

                is ApiResult.Err -> {
                    val failure = result.failure
                    if (failure is ApiFailure.Business && failure.code == ApiCode.DEVICE_TAKEN) {
                        _deviceNotice.postValue(R.string.devices_claimed_elsewhere)
                    } else {
                        postFailure(failure)
                    }
                }
            }
        }
    }

    /**
     * 解绑（`POST /device/unbind`，仅归属本人；非本人服务器回 `3002`）。
     *
     * 成功**不弹提示**：设备从列表里消失本身就是最清楚的反馈（也没有为它准备文案）；
     * 失败按 [com.asurtr.cuso4__v1.net.NetText] 的口径如实报（非本人 / 断网）。
     * 二次确认由界面负责（`devices_unbind_confirm`）—— 本方法被调到就已经是"用户确认过了"。
     */
    fun unbindDevice(sn: Long) {
        if (_busy.value == true) return
        _busy.postValue(true)
        app.appScope.launch {
            runCatching { app.ensureHandshake(force = true) }
            val result = call { DeviceApi.unbind(client, sn) }
            _busy.postValue(false)
            when (result) {
                is ApiResult.Ok -> loadDevices()
                is ApiResult.Err -> postFailure(result.failure)
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 内部
    // ══════════════════════════════════════════════════════════════════

    /** 登录/注册共用的收尾：存令牌 → 缓存资料 → 置登录态；成功事件由调用方给 */
    private fun finishAuth(result: ApiResult<AccountApi.AuthSession>, okRes: Int) {
        _busy.postValue(false)
        when (result) {
            is ApiResult.Ok -> {
                val session = result.value
                if (session.token.isBlank()) {
                    // 服务器说成功却没给令牌 ⇒ 当成协议错误，绝不当"已登录"
                    postFailure(ApiFailure.Malformed("login ok without token"))
                    return@finishAuth
                }
                vault.save(session.token, session.expiresInSec)
                // ★ 登录/注册成功 = 服务器已接受这个令牌 ⇒ 门禁置"已验证"（进个人中心不再重复校验）
                app.sessionGate.markVerified()
                // 换账号登录时上一任的设备列表必须清掉（缓存是按账号的，见 clearDevices）
                clearDevices()
                session.profile?.let { cacheProfile(it) }
                _profile.postValue(session.profile ?: _profile.value)
                _loggedIn.postValue(true)
                _success.postValue(okRes)
            }

            is ApiResult.Err -> postFailure(result.failure)
        }
    }

    /** 改邮箱成功后重新拉一次资料（只在已经登录时才有意义） */
    private suspend fun refreshProfileAfterChange() {
        val result = call { AccountApi.profile(client) }
        if (result is ApiResult.Ok) {
            result.value?.let {
                cacheProfile(it)
                _profile.postValue(it)
            }
        }
    }

    private fun postFailure(failure: ApiFailure) {
        if (failure.isSessionInvalid()) {
            // 会话失效（2001 令牌无效 / 2008 账号被停用）：令牌与联网缓存由门禁统一清
            //（**不动**本地队列/预设/规格）⇒ 界面必须回到"未登录"形态
            app.sessionGate.onSessionInvalid()
            _profile.postValue(null)
            clearDevices()
            _loggedIn.postValue(false)
            _sessionExpired.postValue(true)
        }
        _failure.postValue(failure)
    }

    /** 把资料写进缓存（断网时个人中心就靠它） */
    private fun cacheProfile(profile: AccountApi.Profile?) {
        if (profile == null) return
        app.preferenceHelper.setProfileJson(encodeProfile(profile))
    }

    /**
     * 资料 → 缓存 JSON。
     *
     * 字段名与服务器**逐字一致**（`username / nickname / email_masked / created_at`），
     * 这样缓存与服务器回包在 [AccountApi.Profile.parse] 面前形状完全相同 ——
     * 断网启动时读缓存与联网时读回包走的是同一条解析路径，不会出现"存得进、读不对"。
     */
    private fun encodeProfile(profile: AccountApi.Profile): String = JSONObject()
        .put("username", profile.username)
        .put("nickname", profile.nickname)
        .put("email_masked", profile.emailMasked)
        .put("created_at", profile.createdAtSec)
        .toString()

    private fun loadCachedProfile(): AccountApi.Profile? =
        runCatching {
            val raw = app.preferenceHelper.getProfileJson() ?: return null
            AccountApi.Profile.parse(JSONObject(raw))
        }.getOrNull()

    /** 拉设备列表 → 写缓存 → 投递（认领/解绑成功后也走它，页面不必自己再拉一次） */
    private suspend fun loadDevices() {
        val result = call { DeviceApi.mine(client) }
        when (result) {
            is ApiResult.Ok -> {
                cacheDevices(result.value)
                _devices.postValue(result.value)
            }
            // 断网时**不提示**：上次的列表照样显示（与 refreshProfile 同一口径）
            is ApiResult.Err -> if (result.failure.isSessionInvalid()) postFailure(result.failure)
        }
    }

    /**
     * 设备列表 → 缓存 JSON（**只有一个数组**：服务器 `devices` 数组里的那些对象）。
     *
     * 与 [encodeProfile] 同一套理由：字段名与服务器**逐字一致**，断网读缓存与联网读回包
     * 走的是**同一条**解析路径（[DeviceApi.BoundDevice.parse]），不会"存得进、读不对"。
     * 这份缓存里**没有令牌、没有账号、没有邮箱**，只有设备本身（SN/容量/固件/时间/证明档位）。
     *
     * ⚠ 值为 null 的字段一律**不写键**：写 `"fw_ver":null` 的话，[DeviceApi.BoundDevice.parse]
     * 里的 `optString("fw_ver")` 会把它读成字符串 `"null"`（org.json 对 NULL 的 toString 行为），
     * 于是列表上出现一个"固件: null"。
     */
    private fun encodeDevices(devices: List<DeviceApi.BoundDevice>): String {
        val arr = JSONArray()
        devices.forEach { device ->
            val obj = JSONObject()
                .put("sn", device.sn)
                .put("bound_at", device.boundAtSec)
                .put("proof_level", device.proofLevel)
            device.modelCode?.let { obj.put("model_code", it) }
            device.flashBytes?.let { obj.put("flash_bytes", it) }
            device.fwVer?.let { obj.put("fw_ver", it) }
            device.groupId?.let { obj.put("group_id", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun cacheDevices(devices: List<DeviceApi.BoundDevice>) {
        app.preferenceHelper.setDevicesCacheJson(encodeDevices(devices))
    }

    /** 读设备缓存；没有缓存或 JSON 读不动就当"空列表"（一个字段都不猜） */
    private fun loadCachedDevices(): List<DeviceApi.BoundDevice> = runCatching {
        val raw = app.preferenceHelper.getDevicesCacheJson() ?: return emptyList()
        val arr = JSONArray(raw)
        val out = ArrayList<DeviceApi.BoundDevice>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(DeviceApi.BoundDevice.parse(it)) }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * 清掉设备列表（缓存 + 界面）。
     *
     * 设备归属是**账号**的属性：退出登录、令牌失效、换账号登录都必须清，
     * 否则下一个人在同一台手机上打开个人中心会看到上一任账号的设备 SN
     * （与 [cacheProfile] 在同样几处被清是同一个理由，见 §4.2 与 §10 隐私口径）。
     */
    private fun clearDevices() {
        app.preferenceHelper.setDevicesCacheJson(null)
        _devices.postValue(emptyList())
    }

    private fun clientId(): String = app.handshakeGate.clientId()

    /**
     * 调一次可能抛 [com.asurtr.cuso4__v1.net.ApiException] 的挂起函数，折成"值或失败原因"。
     *
     * **只有一处实现**：`net/ApiFailure.kt` 的 [apiCallSuspend]（本类与 `GroupViewModel`
     * 曾经各写一份一模一样的 8 行等价物 ⇒ 已合并）。这里只留一个本地别名，
     * 让下面几十处 `call { ... }` 调用点保持原样。
     */
    private suspend fun <T> call(block: suspend () -> T): ApiResult<T> = apiCallSuspend(block)

    private companion object {
        const val MODE_CHANGE = "change"
        const val MODE_RESET = "reset"
    }
}
