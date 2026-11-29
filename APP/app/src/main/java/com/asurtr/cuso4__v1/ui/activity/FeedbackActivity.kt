package com.asurtr.cuso4__v1.ui.activity

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.asurtr.cuso4__v1.BuildConfig
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.ActivityFeedbackBinding
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.FeedbackApi
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.net.ServerClient
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.DeviceSnapshot
import com.asurtr.cuso4__v1.util.Diagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 帮助与反馈页（P5；入口在个人中心 → 帮助与反馈）。
 *
 * ## 隐私三铁律在本页的落点（`DESIGN_服务器端需求_V1.md` §10.1）
 *
 *  1. **只有用户点「提交」才发送** —— 页面创建、输入、滚动、转屏**都不采集任何东西**；
 *     日志/诊断只在 [showPreview] 里被采集一次（那就是用户点「预览要发送的内容」那一刻），
 *     而且采集发生在 IO 线程上（读电量/存储/BLE 快照不该卡首帧）。
 *     真正的 `POST /feedback` **只**在预览对话框里点「发送」时发生（见 [send]）。
 *  2. **发送前给用户看完整内容** —— [showPreview] 弹的就是**将要发出的那个 JSON**
 *     （同一个 payload 对象的 `toString(2)`，不重新采集、不二次加工），两个按钮
 *     「发送 / 取消」，默认什么都不做（取消/返回键 = 一个字节都不发）。
 *  3. **脱敏在打包前做** —— 载荷里的 `device` / `diag` / `log` 全部来自
 *     [Diagnostics]（内部一律过 `Redact.all`）；本页**不自己拼**任何要发出去的字符串。
 *
 * ## 与项目其它子页面一致的外壳
 *
 * 返回箭头 + [OnBackPressedCallback] + edge-to-edge + insets 内边距
 * （与 `MainActivity` 同一套 insets 处理；`enableOnBackInvokedCallback` 在 manifest 的
 * `<application>` 上，全面屏手势返回与箭头行为一致）。
 */
class FeedbackActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFeedbackBinding

    private val client: ServerClient
        get() = (application as CUSO4Application).serverClient

    /** 防连点：一次只能有一个提交在飞（重复点会变成两条工单，还会撞服务器 5 次/日的限流） */
    private var sending = false

    /** 防连点：预览的采集是异步的，重复点会开出好几个对话框 */
    private var previewing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityFeedbackBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.btnBack.setOnClickListener { finish() }
        // 全面屏手势返回与返回箭头**同一行为**（§12 导航口径）
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // 与"取消"同义：什么都不发，直接退出（铁律 1）
                    finish()
                }
            }
        )

        binding.etText.doAfterTextChanged {
            // 计数器是"用户看得见的配额"，不在这里截断输入 —— 超了就在提交前明确告诉他
            // （V4.10.7 的教训：静默截断会让用户以为"我写了"，实际发出去的少一截）
            val len = binding.etText.text?.length ?: 0
            binding.tvCounter.text =
                getString(R.string.feedback_text_counter_fmt, len, FeedbackApi.MAX_TEXT_CHARS)
        }

        binding.btnPreview.setOnClickListener { showPreview() }
    }

    /**
     * edge-to-edge：状态栏/导航栏内边距必须自己让出来，否则返回箭头会被状态栏盖住。
     *
     * 与 `ProfileActivity` 同一口径（`Type.systemBars()` 一把梭）：键盘由 manifest 的
     * `windowSoftInputMode="adjustResize"` 处理，这里**不再**叠一次 `ime()` 内边距
     * ——叠了会得到"键盘高度 + 导航栏"的双份空白。
     */
    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 预览（铁律 2）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 采集 → 拼载荷 → 弹预览。**采集只在这里发生**（用户主动点按钮那一刻）。
     *
     * 采集放在 IO 线程：`Diagnostics` 会读电量/存储/网络与 BLE 快照，虽然都很轻，
     * 但没有理由占着主线程（卡一下输入法的动画就会被用户读成"卡住了"）。
     * 采集完的 payload 就是**唯一副本**：预览显示它、发送也发它（不重新采集，
     * 否则"看到的"和"发出去的"可能不是同一份 —— 那是铁律 2 最危险的漏洞）。
     */
    private fun showPreview() {
        if (previewing || sending) return
        val text = binding.etText.text?.toString().orEmpty()
        if (text.isBlank()) {
            toast(getString(R.string.feedback_err_text_empty))
            return
        }
        if (text.length > FeedbackApi.MAX_TEXT_CHARS) {
            toast(getString(R.string.feedback_err_text_long))
            return
        }

        val category = when (binding.groupCategory.checkedRadioButtonId) {
            R.id.radioSuggestion -> FeedbackApi.Category.SUGGESTION
            R.id.radioOther -> FeedbackApi.Category.OTHER
            else -> FeedbackApi.Category.BUG
        }
        val withLog = binding.checkLog.isChecked
        val withDiag = binding.checkDiag.isChecked
        val withDevice = binding.checkDevice.isChecked
        val contact = binding.etContact.text?.toString().orEmpty()

        previewing = true
        binding.btnPreview.isEnabled = false
        // ⚠ 这里**不能**用 `feedback_busy`（"正在提交…"）：预览阶段还没提交，
        //   用户读到"正在提交"会以为已经在发，从而不去点对话框里那个真正的「发送」
        //   （真机上就是这个表现：服务器什么都没收到，用户说"没有让我确认"）。
        toast(getString(R.string.feedback_preparing))
        lifecycleScope.launch {
            // ★ 采集**必须**自己兜住异常：这里要读电量/网络/存储与 BLE 快照，
            //   任何一处抛出来都会顺着会话协程把应用带崩（用户看到的是"点预览就闪退"，
            //   而反馈页是"出问题时唯一的求助入口"，它自己崩掉最不该发生）。
            //   `finally` 里恢复按钮：否则一次失败之后 `previewing` 永远为 true、按钮永远点不动。
            var payload: FeedbackApi.FeedbackPayload? = null
            var failure: String? = null
            try {
                payload = withContext(Dispatchers.IO) {
                    val snapshot = snapshotOf()
                    FeedbackApi.FeedbackPayload(
                        category = category,
                        text = text,
                        contact = contact,
                        withLog = withLog,
                        withDiag = withDiag,
                        withDevice = withDevice,
                        // 未勾选的块**不采集**（不只是不发）：少读一次就少一次泄露的机会
                        diagJson = if (withDiag) Diagnostics.diagJson(this@FeedbackActivity, snapshot) else null,
                        log = if (withLog) Diagnostics.logText(logLines(), Diagnostics.MAX_LOG_BYTES) else null,
                        // 设备身份走顶层 `sns`（服务器口径）；界面上的快照本来就有 SN
                        sns = if (withDevice) listOfNotNull(snapshot.sn?.takeIf { it > 0L }) else emptyList(),
                        appVer = BuildConfig.APP_VERSION,
                        locale = java.util.Locale.getDefault().toString()
                    )
                }
            } catch (e: Throwable) {
                // 采集失败也要**如实说**（不能静默把勾选的内容丢掉就当"已附带"）
                failure = e.message ?: e.javaClass.simpleName
            } finally {
                previewing = false
                binding.btnPreview.isEnabled = true
            }
            val p = payload
            if (p != null) {
                showPreviewDialog(p)
            } else {
                // B2b：普通模式只给结论；异常原文只在开发者模式追加
                toast(errorText(R.string.feedback_err_collect_failed, failure))
            }
        }
    }

    /**
     * 预览对话框：中间是**将要发出的内容**，只有两个按钮。
     *
     * B2d（P2）：普通模式只看**用户能读懂的四项**（分类 / 描述 / 附带内容 / 无）；
     * 原始 JSON 与字节数属于技术细节 ⇒ **只在开发者模式**显示（规范 §2"文件/内部信息"）。
     * 两种模式都走同一个 [payload]，所以预览与实发仍然一致。
     *
     * 用代码搭视图而不是再开一个 layout 文件：本页只需要一个可滚动的等宽文本区，
     * 多一个布局文件就多一处"预览与实发不一致"的风险。
     *
     * 字节数**拼在正文末尾**而不是塞进对话框的 message 文案里：`feedback_preview_hint`
     * 没有占位符，硬塞一个参数进去只会被 `String.format` 丢掉（而且 `StringsFormatTest`
     * 是按资源自身的占位符校验的，代码侧传错参数它拦不住）。
     */
    private fun showPreviewDialog(payload: FeedbackApi.FeedbackPayload) {
        val dev = DeveloperMode.isEnabled()
        val body = if (dev) {
            val pretty = payload.toJson().toString(2)
            "$pretty\n\n----------\n${pretty.toByteArray(Charsets.UTF_8).size} B"
        } else {
            previewSummary(payload)
        }

        val content = TextView(this).apply {
            text = body
            // 开发者模式是 JSON dump ⇒ 等宽；普通模式是四行摘要 ⇒ 跟随系统字体
            typeface = if (dev) android.graphics.Typeface.MONOSPACE else null
            textSize = 12f
            setTextIsSelectable(true) // 允许用户自己复制走（他在看自己的数据）
        }
        val scroll = ScrollView(this).apply {
            addView(
                content,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }

        // ★ 弹框前把滚动体的高度**夹住**（V4.11.15，真机走查查出）：
        //   载荷是个很长的 JSON，`setView(scroll)` 会按内容量高 ⇒ 弹框被撑到屏幕外，
        //   「发送 / 取消」两个按钮被挤出去，用户只能用返回键关 —— 反馈根本发不出去。
        //   而反馈页恰恰是"出问题时唯一的求助入口"，它发不出去等于没有出路。
        //   夹到屏高 55%：内容短时保持原高（弹框不虚高），内容长时滚动、按钮始终在屏内。
        run {
            val body = scroll.getChildAt(0)
            if (body != null) {
                val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                body.measure(spec, spec)
                val cap = (resources.displayMetrics.heightPixels * 0.55f).toInt()
                if (body.measuredHeight > cap) {
                    scroll.layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, cap
                    )
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.feedback_preview_title)
            .setMessage(R.string.feedback_preview_hint)
            .setView(scroll)
            .setPositiveButton(R.string.feedback_btn_send) { _, _ -> send(payload) }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    /**
     * 普通模式的预览正文：只列"用户自己填的 / 自己勾的"几项。
     *
     * 不含 JSON、不含字节数、不含 SN —— 这些是技术细节（规范 §2），只有开发者模式才给。
     */
    private fun previewSummary(p: FeedbackApi.FeedbackPayload): String {
        val category = when (p.category) {
            FeedbackApi.Category.BUG -> getString(R.string.feedback_cat_bug)
            FeedbackApi.Category.SUGGESTION -> getString(R.string.feedback_cat_suggestion)
            FeedbackApi.Category.OTHER -> getString(R.string.feedback_cat_other)
        }
        val attached = ArrayList<String>(3)
        if (p.withLog) attached.add(getString(R.string.feedback_attach_log))
        if (p.withDiag) attached.add(getString(R.string.feedback_attach_diag))
        if (p.withDevice) attached.add(getString(R.string.feedback_attach_device))
        val attachText = if (attached.isEmpty()) {
            getString(R.string.feedback_attach_none)
        } else {
            attached.joinToString(" / ")
        }
        val sb = StringBuilder()
        sb.append(getString(R.string.feedback_preview_category_fmt, category)).append('\n')
        sb.append(getString(R.string.feedback_preview_text_fmt, p.text)).append('\n')
        if (p.contact.isNotBlank()) {
            sb.append(getString(R.string.feedback_preview_contact_fmt, p.contact)).append('\n')
        }
        sb.append(getString(R.string.feedback_preview_attach_fmt, attachText))
        return sb.toString()
    }

    // ══════════════════════════════════════════════════════════════════
    // 发送（铁律 1：只有这个函数会发出请求，且只由"发送"按钮调用）
    // ══════════════════════════════════════════════════════════════════

    private fun send(payload: FeedbackApi.FeedbackPayload) {
        if (sending) return
        sending = true
        binding.btnPreview.isEnabled = false
        binding.btnPreview.text = getString(R.string.feedback_busy)
        lifecycleScope.launch {
            try {
                val ticket = FeedbackApi.submit(client, payload)
                toast(
                    getString(R.string.feedback_sent_fmt, ticket.ticket) + "\n" +
                        getString(R.string.feedback_retain_fmt, ticket.retainDays)
                )
                // 工单已受理 ⇒ 关掉页面（用户拿到的凭据是工单号，页面上已经没有可做的事）
                finish()
            } catch (e: ApiException) {
                // 失败文案严格走 NetText 的唯一映射（未接入/网络/超时/限流/参数不合法…）
                // 失败**不清空**用户写的内容：他可能只是想改一下再发一次
                toast(NetText.reasonWithDetail(this@FeedbackActivity, e.failure))
            } catch (e: Throwable) {
                // 非 ApiException（JSON/IO/…）也必须变成一句人话，绝不让协程把应用带崩 ——
                // 反馈页崩了，用户就失去了报告问题的唯一入口。B2b：异常原文只进开发者模式。
                toast(errorText(R.string.feedback_err_send_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                // 成功路径会 finish()，这里的复位对它无影响；失败路径保证还能再点
                sending = false
                binding.btnPreview.isEnabled = true
                binding.btnPreview.text = getString(R.string.feedback_btn_preview)
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 采集输入（全部只读、只接受调用方传进来的数据）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 设备快照。**只读 BLE 客户端已有的公开状态**，不去读别的模块的内部字段
     * （那些随时会被 P2/P3 的改动挪走），也绝不在这里发起查询 —— 反馈页不该改变设备状态。
     *
     * 读不到就是 null（SN=0 会被读成"真有一台 SN=0 的设备"，比 null 更糟）。
     */
    private fun snapshotOf(): DeviceSnapshot {
        val app = application as CUSO4Application
        val connected = app.bleClient.isConnected()
        val deviceInfo = app.bleClient.deviceInfo.value
        val storage = app.bleClient.lastStorageReply
        val sn = deviceInfo?.sn?.takeIf { it > 0L }
        return DeviceSnapshot(
            sn = sn,
            fwVer = app.lastFwVersionOrNull,
            tier = storage?.tier?.label,
            connected = connected
        )
    }

    /**
     * 日志行。默认空 —— 现有 `BLEClient` 只留了"最后一条"（`logMessages` 是
     * `LiveData<String>`，不是缓冲区），所以这里**不猜**、也**不去改** BLE 模块。
     *
     * 父 agent 接线（可选，一行）：`FeedbackActivity.logLinesProvider = { app.logBuffer }`
     * —— 等日志环形缓冲区就位后再接；在那之前日志勾选框会明确显示"没有可附带的日志"
     * （发出去的是空串，不是别人的数据）。
     */
    private fun logLines(): List<String> =
        runCatching { logLinesProvider() }.getOrDefault(emptyList())

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /**
     * 失败提示：`base` 是普通模式结论；开发者模式把原始异常放在方括号里。
     * 资源本身已不含 `%1$s`，调用方不再能把 `e.message` 直接拼进用户文案。
     */
    private fun errorText(baseRes: Int, detail: String?): String {
        val base = getString(baseRes)
        return if (DeveloperMode.isEnabled() && !detail.isNullOrBlank()) "$base [$detail]" else base
    }

    companion object {

        /**
         * 日志来源（**可注入**，便于父 agent 接线，也便于在没有日志缓冲区时保持诚实）。
         *
         * 每行会被 `Diagnostics.logText` 脱敏并按字节掐头留尾；本页只负责"把行给它"。
         */
        @Volatile
        var logLinesProvider: () -> List<String> = { emptyList() }
    }
}
