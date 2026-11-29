package com.asurtr.cuso4__v1.ui.activity

import android.content.Intent
import android.os.Bundle
import android.os.CountDownTimer
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.launch
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.ActivityProfileBinding
import com.asurtr.cuso4__v1.net.AccountApi
import com.asurtr.cuso4__v1.net.AccountRules
import com.asurtr.cuso4__v1.net.DeviceApi
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.net.SessionGuard
import com.asurtr.cuso4__v1.ui.adapter.BoundDeviceAdapter
import com.asurtr.cuso4__v1.viewmodel.AccountViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 个人中心（`DESIGN_账号与组管理_V1.md` §8）。
 *
 * 三条口径：
 *  1. **断网也要能用** —— 资料与"我的设备"都来自本地缓存（[AccountViewModel.profile] /
 *     [AccountViewModel.devices] 初值即缓存），联网只是刷新；刷新失败**不弹提示**，
 *     免得每次进页面都被"网络不可用"打扰；
 *  2. **服务器维护公告只在顶部**（非空才显示），**绝不弹窗**（§12"不打扰"）；
 *  3. **退出登录只清令牌与网络缓存** —— 本地队列/预设/文本规格一律不动（§4.2），
 *     所以本类与 ViewModel 都不调用任何清缓存方法。
 *
 * 「我的设备」（§7 设备归属）里本类只做三件事：把列表画出来、拦下"没连设备"的认领、
 * 解绑前弹二次确认。**认领/解绑的判定与请求都在 [AccountViewModel]**
 * （认领前提"当次 BLE 连接在场"由 [AccountViewModel.heldDevice] 给出实测 SN 与容量）。
 */
class ProfileActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProfileBinding
    private val viewModel: AccountViewModel by viewModels()

    /** 头像候选（写死：零图片资源、不依赖系统 emoji 版本） */
    private val AVATAR_CHOICES = listOf("😀", "🐱", "🐶", "🦊", "🐼", "🚀", "⚡", "🎧")

    /** 进程级容器（登录门禁在它上面） */
    private val app: CUSO4Application
        get() = application as CUSO4Application

    /**
     * 门禁是否已放行（`ensureVerified()` 通过后才 true）。
     *
     * 用途有两个：① `onResume` 早于校验返回时**不要**发请求（否则失败一次弹一次提示）；
     * ② 校验没通过时本页**不搭界面**（`binding` 未初始化），所有渲染路径都必须先看这个标志。
     */
    private var sessionReady = false

    /** 「我的设备」列表（适配器在这里留一份，刷新时 submitList） */
    private lateinit var deviceAdapter: BoundDeviceAdapter

    /** 令牌失效提示只弹一次（多个请求可能同时回 2001） */
    private var expiryHandled = false

    private var pwdCountdown: CountDownTimer? = null
    private var emailCountdown: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // ★ 进本页的门禁：**只有"正常登录"才放行**（用户口径 V4.11.5）。
        //   本地有令牌 ≠ 登录有效：令牌可能过期/被吊销（2001），账号也可能被停用/拉黑（2008）。
        //   所以这里必须先让**服务器**验一次，验过才搭界面 —— 校验没通过时**一个观察者都不挂**，
        //   于是缓存里的资料/设备列表不会被渲染出来（这正是本次要修的行为）。
        if (!app.sessionGate.hasToken()) {
            toast(getString(R.string.net_login_expired))
            goToLogin()
            return
        }
        lifecycleScope.launch {
            toast(getString(R.string.session_verifying))
            when (app.sessionGate.ensureVerified()) {
                SessionGuard.Verdict.VERIFIED -> {
                    if (isFinishing || isDestroyed) return@launch
                    sessionReady = true
                    setupDevices()
                    renderAvatar()
                    setupNotice()
                    setupActions()
                    setupBack()
                    setupObservers()
                    // 首次拉取交给 onResume（它紧跟 onCreate 触发）—— 这里再拉一次就是
                    // 同一个页面对同一份资料，连发两个 GET（`HandshakeGate` 只合并握手，不合并业务请求）
                    // 注意：onResume 早于校验返回时会跳过拉取，所以这里补一次
                    viewModel.refreshProfile()
                    viewModel.refreshDevices()
                }

                SessionGuard.Verdict.NO_SESSION -> {
                    toast(getString(R.string.net_login_expired))
                    goToLogin()
                }

                // 网络/服务器不可用：**不放行也不清会话** —— 说不清就不当已登录，但别把人踢下线
                SessionGuard.Verdict.OFFLINE ->
                    toast(getString(R.string.session_verify_offline))
            }
        }
    }

    /** 去登录页并结束本页（未登录 / 会话失效两条路都走它） */
    private fun goToLogin() {
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    // ── 初始化 ──

    /**
     * 「我的设备」：建适配器 + 摆好空列表文案；**填数据交给 [renderDevices]**。
     *
     * 时间格式用本类的 [formatTime] 注入给列表 —— 个人中心的时间口径只有一处实现
     * （同一页不会出现两种时间写法）；解绑点击只把"哪一台"转给 [confirmUnbind]，
     * 列表本身不发请求（`BoundDeviceAdapter` 里写明了这条分工）。
     */
    private fun setupDevices() {
        binding.recyclerDevices.layoutManager = LinearLayoutManager(this)
        deviceAdapter = BoundDeviceAdapter(
            onUnbind = { device -> confirmUnbind(device) },
            formatTime = { sec -> formatTime(sec) }
        )
        binding.recyclerDevices.adapter = deviceAdapter
        // 空列表文案摆好即可：断网、未登录、真的一台都没有，看到的都是这句（口径见 strings.xml）
        binding.textDevicesEmpty.setText(R.string.devices_empty)
        binding.recyclerDevices.isVisible = false
        binding.textDevicesEmpty.isVisible = true
    }

    /** 服务器维护公告：**非空才显示**（握手回包里的 notice 会被存进 preference） */
    private fun setupNotice() {
        val notice = viewModel.serverNotice()
        binding.cardNotice.isVisible = notice.isNotBlank()
        binding.tvNotice.text = notice
    }

    private fun setupActions() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnSaveNickname.setOnClickListener {
            // 空串 = 清掉昵称（界面回落到用户名），这是**合法输入**，只有超长才拦
            viewModel.setNickname(text(binding.inputNickname))
        }

        binding.btnSendPwdCode.setOnClickListener {
            sendCodeToCurrentEmail()
        }
        binding.btnChangePassword.setOnClickListener {
            viewModel.changePassword(
                currentEmail = text(binding.inputPwdEmail),
                currentEmailCode = text(binding.inputPwdCode),
                newPassword = text(binding.inputNewPwd),
                newPassword2 = text(binding.inputNewPwd2)
            )
        }

        binding.btnSendEmailCode.setOnClickListener {
            viewModel.sendEmailCode(
                email = text(binding.inputNewEmail),
                purpose = AccountRules.Purpose.CHANGE_EMAIL
            ) { sec -> startCountdown(binding.btnSendEmailCode, sec, isPassword = false) }
        }
        binding.btnChangeEmail.setOnClickListener {
            viewModel.changeEmail(text(binding.inputNewEmail), text(binding.inputEmailCode))
        }

        binding.btnFeedback.setOnClickListener {
            // 帮助与反馈（P5）：子页面已注册在 Manifest，这里只负责打开它
            // （此前"即将提供"的占位 Toast 与其文案键已彻底删除：反馈入口是真的能用的）
            startActivity(Intent(this, FeedbackActivity::class.java))
        }

        binding.btnClaimDevice.setOnClickListener { claimCurrentDevice() }

        binding.btnLogout.setOnClickListener { confirmLogout() }

        // 本地头像：点一下挑一个（候选写死在代码里，换头像不需要联网）
        binding.tvAvatar.setOnClickListener { showAvatarDialog() }
    }

    /**
     * 认领**本机当前连着的**那台设备（弱证明，§7.1）。
     *
     * 为什么"没连设备"这一档必须在**发请求之前**拦下：认领的证据就是"当次 BLE 连接在场"
     * ＋实测 SN/容量，拿不到实测值就无从认领（客户端编不出来，服务器也必然拒）。
     * 所以这里只提示 [R.string.devices_need_connect]，**一个请求都不发**。
     */
    private fun claimCurrentDevice() {
        val held = viewModel.heldDevice()
        if (held == null) {
            toast(getString(R.string.devices_need_connect))
            return
        }
        viewModel.claimDevice(held.sn, held.flashTotal)
    }

    /**
     * 解绑前二次确认（§7.1 解绑＝不可逆的归属变更，必须问一次）。
     *
     * 文案只说"会发生什么"（`devices_unbind_confirm`：不再属于你的账号、组内使用也会停），
     * 不提"是否确定"这类空话；默认动作是取消（返回键/点外面＝什么都不做）。
     */
    private fun confirmUnbind(device: DeviceApi.BoundDevice) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.devices_unbind_confirm))
            .setPositiveButton(getString(R.string.common_confirm)) { _, _ ->
                viewModel.unbindDevice(device.sn)
            }
            .setNegativeButton(getString(R.string.common_cancel), null)
            .show()
    }

    /**
     * 改密码的验证码发到**当前邮箱**（`purpose=2`）。
     *
     * 为什么让用户自己填当前邮箱：服务器只回**打码**邮箱（`a***@example.com`），
     * 打码地址不是真地址，拿它去换码必然被拒；而"当前邮箱"是本人一定知道的信息。
     */
    private fun sendCodeToCurrentEmail() {
        val email = text(binding.inputPwdEmail)
        if (AccountRules.emailError(email) != null) {
            toast(getString(R.string.account_err_email))
            return
        }
        viewModel.sendEmailCode(email, AccountRules.Purpose.CHANGE_PASSWORD) { sec ->
            startCountdown(binding.btnSendPwdCode, sec, isPassword = true)
        }
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.profile_logout_confirm))
            .setPositiveButton(getString(R.string.common_confirm)) { _, _ -> viewModel.logout() }
            .setNegativeButton(getString(R.string.common_cancel), null)
            .show()
    }

    /** 返回箭头与系统返回手势同一行为（都是关掉本页，回控制页） */
    private fun setupBack() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                }
            }
        )
    }

    // ── 状态渲染 ──

    private fun setupObservers() {
        viewModel.profile.observe(this) { profile -> renderProfile(profile) }
        viewModel.busy.observe(this) { busy -> renderBusy(busy == true) }

        // 设备列表：观察者一挂上就会拿到"缓存或上次拉到的"那份（ViewModel 初值即缓存），
        // 所以断网进页面也能立刻看到设备，不用等任何请求回来
        viewModel.devices.observe(this) { devices -> renderDevices(devices.orEmpty()) }

        // 3001（已被他人绑定）这类"必须换一句话说"的结果单开一条通道（见 AccountViewModel）
        viewModel.deviceNotice.observe(this) { resId ->
            if (resId != null) {
                toast(getString(resId))
                viewModel.consumeDeviceNotice()
            }
        }

        viewModel.formError.observe(this) { resId ->
            if (resId != null) {
                toast(getString(resId))
                viewModel.consumeFormError()
            }
        }

        viewModel.failure.observe(this) { failure ->
            if (failure != null) {
                toast(NetText.reasonWithDetail(this, failure))
                viewModel.consumeFailure()
            }
        }

        viewModel.sessionExpired.observe(this) { expired ->
            if (expired == true) {
                viewModel.onSessionExpiredHandled()
                if (!expiryHandled) {
                    expiryHandled = true
                    // 令牌没了 ⇒ 本页没有任何可做的事，直接跳登录（缓存的本地数据一件不动）
                    startActivity(Intent(this, LoginActivity::class.java))
                    finish()
                }
            }
        }

        viewModel.success.observe(this) { resId ->
            if (resId == null) return@observe
            when (resId) {
                // 退出登录成功：本页已无账号内容可看，关掉回控制页
                R.string.account_logout_ok -> {
                    toast(getString(resId))
                    viewModel.consumeSuccess()
                    finish()
                    return@observe
                }
            }
            toast(getString(resId))
            viewModel.consumeSuccess()
        }
    }

    /**
     * 渲染资料区。
     *
     * [profile] 为 null = 既没缓存也没拉到（第一次登录后从未联网成功）：显式显示占位符，
     * 而不是把设计期文案留在界面上（那会被当成"用户名就是 —"）。
     */
    /**
     * 挑头像（**本地功能**）：写 prefs 后立刻重画，不等网络。
     *
     * 8 个候选写死在代码里：本项目刻意零图片资源，而且这些都是常见字符，
     * 不会因为系统 emoji 字体版本不同画出方框。
     */
    private fun showAvatarDialog() {
        val choices = AVATAR_CHOICES
        val current = app.preferenceHelper.getAvatar()
        val labels = choices.map { if (it == current) "$it ✓" else it }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.avatar_pick_title)
            .setItems(labels) { _, which ->
                app.preferenceHelper.setAvatar(choices[which])
                renderAvatar()
            }
            .setNeutralButton(R.string.avatar_clear) { _, _ ->
                app.preferenceHelper.setAvatar("")
                renderAvatar()
            }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    /** 画头像（没选 = 占位表情） */
    private fun renderAvatar() {
        val avatar = app.preferenceHelper.getAvatar()
        binding.tvAvatar.text = avatar.ifBlank { getString(R.string.avatar_placeholder) }
    }

    private fun renderProfile(profile: AccountApi.Profile?) {
        if (profile == null) {
            binding.tvDisplayName.setText(R.string.budget_placeholder)
            binding.tvUsername.setText(R.string.budget_placeholder)
            binding.tvEmail.setText(R.string.budget_placeholder)
            binding.tvCreatedAt.setText(R.string.budget_placeholder)
            binding.tvTokenExpires.text = ""
            binding.inputNickname.setText("")
            return
        }
        binding.tvDisplayName.text = profile.displayName
        binding.tvUsername.text = profile.username
        binding.tvEmail.text = profile.emailMasked
        binding.tvCreatedAt.text =
            getString(R.string.profile_created_fmt, formatTime(profile.createdAtSec))

        // 令牌到期时刻只在知道时显示；未知（0）就不显示，免得出现 1970 年
        val expiresAt = viewModel.tokenExpiresAtSec()
        binding.tvTokenExpires.text = if (expiresAt > 0) {
            getString(R.string.profile_expires_fmt, formatTime(expiresAt))
        } else {
            ""
        }

        // 输入框里显示"当前昵称"，用户改完直接点保存；空昵称时留空。
        // 只在输入框**没有焦点**时写：本页每次 onResume 都会刷新一次资料，
        // 正好在用户打字时回来的那次响应会把已经敲进去的字覆盖掉（光标也会跳回开头）。
        if (!binding.inputNickname.hasFocus()) {
            binding.inputNickname.setText(profile.nickname)
        }
    }

    /**
     * 渲染「我的设备」。
     *
     * 空列表与"有设备"是**互斥**的两种界面：空 ⇒ 只显示 `devices_empty` 那句说明，
     * 有设备 ⇒ 只显示列表（第一行为空时不会同时冒出两段话）。
     */
    private fun renderDevices(devices: List<DeviceApi.BoundDevice>) {
        binding.recyclerDevices.isVisible = devices.isNotEmpty()
        binding.textDevicesEmpty.isVisible = devices.isEmpty()
        deviceAdapter.submitList(devices)
    }

    /** 请求进行中：进度条 + 全部联网按钮禁用（防连点；离线时也靠它提示"正忙"） */
    private fun renderBusy(busy: Boolean) {
        binding.progressBusy.isVisible = busy
        binding.btnSaveNickname.isEnabled = !busy
        binding.btnChangePassword.isEnabled = !busy
        binding.btnChangeEmail.isEnabled = !busy
        binding.btnSendPwdCode.isEnabled = !busy && pwdCountdown == null
        binding.btnSendEmailCode.isEnabled = !busy && emailCountdown == null
        // 认领/解绑也是联网动作：busy 期间一并禁用（ViewModel 里另有一道 busy 守卫防连点）
        binding.btnClaimDevice.isEnabled = !busy
        binding.btnLogout.isEnabled = !busy
    }

    // ── 发码倒计时 ──

    /** "xx 秒后可重发"（秒数来自服务器的 `cooldown_sec`，不写死 60） */
    private fun startCountdown(
        button: com.google.android.material.button.MaterialButton,
        seconds: Int,
        isPassword: Boolean
    ) {
        if (isPassword) pwdCountdown?.cancel() else emailCountdown?.cancel()
        button.isEnabled = false
        val timer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val left = ((millisUntilFinished + 999) / 1000).toInt()
                button.setText(getString(R.string.account_btn_resend_fmt, left))
            }

            override fun onFinish() {
                if (isPassword) pwdCountdown = null else emailCountdown = null
                button.isEnabled = true
                button.setText(R.string.account_btn_send_code)
            }
        }
        if (isPassword) pwdCountdown = timer else emailCountdown = timer
        timer.start()
    }

    // ── 小工具 ──

    private fun text(field: android.widget.EditText): String = field.text?.toString().orEmpty().trim()

    /** 服务器给的是 Unix 秒；未知（0）显示占位符而不是 1970 */
    private fun formatTime(epochSec: Long): String {
        if (epochSec <= 0L) return getString(R.string.budget_placeholder)
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochSec * 1000))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        refreshIfLoggedIn()
    }

    /**
     * 进页面 / 从登录页回来时刷新一次资料**和设备列表**。
     *
     * 两处都要判令牌：本页可能因为"没有令牌"而**没搭界面**就 finish 了，
     * 这种情况下 onResume 还会被调一次（生命周期会走完），不判就会：无令牌 → 又跳一次登录页。
     * 同理，`binding` 在那种路径上是未初始化的，绝不能在守卫之前碰它。
     *
     * 顺带把 [expiryHandled] 复位：这次重新登录过之后，下次再过期还得跳登录页
     * （不复位就会"第一次过期跳转正常，后面再也不跳"）。
     * 两个 GET 各自独立：设备列表拉失败不影响资料显示（反之亦然），且两者失败都不弹提示。
     */
    private fun refreshIfLoggedIn() {
        // ⚠ 必须同时看"门禁已放行"：本页可能因为"没有令牌/校验没过"而**没搭界面**就结束了，
        //   那种路径上 onResume 仍会被调一次，不判就会重复发请求、重复弹提示。
        if (sessionReady && viewModel.hasStoredToken()) {
            expiryHandled = false
            viewModel.refreshProfile()
            viewModel.refreshDevices()
        }
    }

    override fun onDestroy() {
        pwdCountdown?.cancel()
        emailCountdown?.cancel()
        pwdCountdown = null
        emailCountdown = null
        super.onDestroy()
    }
}
