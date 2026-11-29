package com.asurtr.cuso4__v1.ui.activity

import android.os.Bundle
import android.os.CountDownTimer
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.activity.viewModels
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.ActivityLoginBinding
import com.asurtr.cuso4__v1.net.AccountRules
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.viewmodel.AccountViewModel

/**
 * 登录 / 注册 / 找回密码（三态同页）。
 *
 * 三条口径（`DESIGN_账号与组管理_V1.md` §4 / §12）：
 *  1. **可跳过** —— 右上角"以后再说"直接 finish；不登录也能用全部本地功能；
 *  2. **返回箭头与系统返回手势同一行为** —— 两者都走 [OnBackPressedCallback]；
 *     在注册/找回态按返回先退回登录态，在登录态才退出页面（尊重用户刚走过的路）；
 *  3. **本地校验不发请求** —— 两次密码不一致、格式不合法一律就地提示（规则在
 *     [AccountRules]，与服务器逐字一致）。
 *
 * 所有网络动作都在 [AccountViewModel]（挂应用级 appScope，转屏不丢）；本类只做
 * "读输入框 → 调 ViewModel → 按事件提示"。
 */
class LoginActivity : AppCompatActivity() {

    /** 三种形态：登录 / 注册 / 找回密码 */
    private enum class Page { LOGIN, REGISTER, RESET }

    private lateinit var binding: ActivityLoginBinding
    private val viewModel: AccountViewModel by viewModels()
    private var page = Page.LOGIN

    /** 验证码倒计时（服务器给 `cooldown_sec`，通常 60s） */
    private var countdown: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // edge-to-edge 下窗口不再为状态栏/导航栏让位，必须自己补内边距
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupActions()
        setupBack()
        setupObservers()
        showPage(Page.LOGIN)
    }

    // ── 交互 ──

    private fun setupActions() {
        binding.btnLater.setOnClickListener { finish() }
        binding.btnBack.setOnClickListener { handleBack() }

        binding.btnToRegister.setOnClickListener { showPage(Page.REGISTER) }
        binding.btnRegToLogin.setOnClickListener { showPage(Page.LOGIN) }
        binding.btnToReset.setOnClickListener { showPage(Page.RESET) }
        binding.btnResetToLogin.setOnClickListener { showPage(Page.LOGIN) }

        binding.btnLogin.setOnClickListener {
            viewModel.login(text(binding.inputId), text(binding.inputPassword))
        }

        binding.btnRegister.setOnClickListener {
            viewModel.register(
                username = text(binding.inputUsername),
                password = text(binding.inputPasswordReg),
                password2 = text(binding.inputPassword2),
                email = text(binding.inputEmail),
                code = text(binding.inputCode)
            )
        }

        binding.btnResetSubmit.setOnClickListener {
            viewModel.resetPassword(
                email = text(binding.inputResetEmail),
                code = text(binding.inputResetCode),
                newPassword = text(binding.inputNewPassword),
                newPassword2 = text(binding.inputNewPassword2)
            )
        }

        // 两个发码按钮各自对应一种用途（注册 1 / 找回 4），冷却倒计时共用一套按钮文案
        binding.btnSendCode.setOnClickListener {
            viewModel.sendEmailCode(text(binding.inputEmail), AccountRules.Purpose.REGISTER) { sec ->
                startCountdown(binding.btnSendCode, sec)
            }
        }
        binding.btnSendResetCode.setOnClickListener {
            viewModel.sendEmailCode(text(binding.inputResetEmail), AccountRules.Purpose.RESET_PASSWORD) { sec ->
                startCountdown(binding.btnSendResetCode, sec)
            }
        }
    }

    /**
     * 返回：与系统返回手势完全同一行为。
     *
     * 注册/找回态先退回登录态而不是直接关页面 —— 用户多半是点错了链接，
     * 直接退出会连刚填的登录框也一起丢掉。
     */
    private fun setupBack() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBack()
                }
            }
        )
    }

    private fun handleBack() {
        if (page == Page.LOGIN) finish() else showPage(Page.LOGIN)
    }

    private fun showPage(target: Page) {
        page = target
        binding.pageLogin.isVisible = target == Page.LOGIN
        binding.pageRegister.isVisible = target == Page.REGISTER
        binding.pageReset.isVisible = target == Page.RESET
        binding.tvTitle.setText(
            when (target) {
                Page.LOGIN -> R.string.account_title_login
                Page.REGISTER -> R.string.account_tab_register
                Page.RESET -> R.string.account_btn_forgot
            }
        )
    }

    // ── 状态渲染 ──

    private fun setupObservers() {
        viewModel.busy.observe(this) { busy -> renderBusy(busy == true) }

        // 令牌失效只在这条路径上会看到（登录页自己发起的调用不会回 2001）：提示后留在本页
        viewModel.sessionExpired.observe(this) { expired ->
            if (expired == true) {
                toast(getString(R.string.net_login_expired))
                viewModel.onSessionExpiredHandled()
            }
        }

        viewModel.failure.observe(this) { failure ->
            if (failure != null) {
                toast(NetText.reasonWithDetail(this, failure))
                viewModel.consumeFailure()
            }
        }

        viewModel.success.observe(this) { resId ->
            if (resId != null) {
                when (resId) {
                    // 登录/注册成功：提示 + 回上一页（个人中心的刷新交给 onResume 再拉一次）
                    R.string.account_login_ok, R.string.account_register_ok -> {
                        toast(getString(resId))
                        viewModel.consumeSuccess()
                        finish()
                        return@observe
                    }
                    // 找回密码成功：服务器已作废全部会话 ⇒ 退回登录态让用户重新登录
                    R.string.account_reset_done -> {
                        toast(getString(resId))
                        viewModel.consumeSuccess()
                        showPage(Page.LOGIN)
                        return@observe
                    }
                }
                toast(getString(resId))
                viewModel.consumeSuccess()
            }
        }

        viewModel.formError.observe(this) { resId ->
            if (resId != null) {
                toast(getString(resId))
                viewModel.consumeFormError()
            }
        }
    }

    /** 请求期间：进度条可见 + 所有会发起请求的按钮禁用（防连点重复发码/重复注册） */
    private fun renderBusy(busy: Boolean) {
        binding.progressBusy.isVisible = busy
        binding.btnLogin.isEnabled = !busy
        binding.btnRegister.isEnabled = !busy
        binding.btnResetSubmit.isEnabled = !busy
        binding.btnSendCode.isEnabled = !busy && countdown == null
        binding.btnSendResetCode.isEnabled = !busy && countdown == null
        if (busy) {
            binding.btnLogin.setText(R.string.account_busy)
            binding.btnRegister.setText(R.string.account_busy)
            binding.btnResetSubmit.setText(R.string.account_busy)
        } else {
            binding.btnLogin.setText(R.string.account_btn_login)
            binding.btnRegister.setText(R.string.account_btn_register)
            binding.btnResetSubmit.setText(R.string.account_btn_save)
        }
    }

    // ── 发码倒计时 ──

    /**
     * "xx 秒后可重发"（秒数用服务器给的 `cooldown_sec`，不写死 60）。
     *
     * 倒计时期间按钮**禁用**：光改文案不禁用的话，用户照样能在冷却期连点，
     * 然后收到一条服务器限流错误（`2007`），体验上等于"按钮骗人"。
     */
    private fun startCountdown(button: com.google.android.material.button.MaterialButton, seconds: Int) {
        // 双保险：CountDownTimer 必须在有 Looper 的线程上创建，否则直接崩（真机踩过）。
        // ViewModel 已经会把回调 post 回主线程，这里再兜一道，保证"界面永远不因为线程问题崩"。
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { startCountdown(button, seconds) }
            return
        }
        countdown?.cancel()
        button.isEnabled = false
        countdown = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val left = ((millisUntilFinished + 999) / 1000).toInt()
                button.setText(getString(R.string.account_btn_resend_fmt, left))
            }

            override fun onFinish() {
                countdown = null
                button.isEnabled = true
                button.setText(R.string.account_btn_send_code)
            }
        }.start()
    }

    // ── 小工具 ──

    private fun text(field: android.widget.EditText): String = field.text?.toString().orEmpty().trim()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        countdown?.cancel()
        countdown = null
        super.onDestroy()
    }
}
