package com.asurtr.cuso4__v1

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.asurtr.cuso4__v1.databinding.ActivityMainBinding
import com.asurtr.cuso4__v1.glasses.GlassesCaptureMode
import com.asurtr.cuso4__v1.glasses.GlassesDebugNotice
import com.asurtr.cuso4__v1.glasses.GlassesFileStatus
import com.asurtr.cuso4__v1.glasses.GlassesPrefs
import com.asurtr.cuso4__v1.glasses.GlassesScreen
import com.asurtr.cuso4__v1.glasses.GlassesSessionController
import com.asurtr.cuso4__v1.glasses.GlassesText
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.GroupApi
import com.asurtr.cuso4__v1.net.HandshakeOutcome
import com.asurtr.cuso4__v1.net.HandshakeReq
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.net.OwnerAction
import com.asurtr.cuso4__v1.net.ReqLedger
import com.asurtr.cuso4__v1.ui.fragment.ControlFragment
import com.asurtr.cuso4__v1.ui.fragment.DeviceFragment
import com.asurtr.cuso4__v1.ui.fragment.ImageQueueFragment
import com.asurtr.cuso4__v1.ui.fragment.PreviewFragment
import com.asurtr.cuso4__v1.ui.fragment.TextViewFragment
import com.asurtr.cuso4__v1.ui.glasses.GlassesQueueBridge
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.LocaleHelper
import com.asurtr.cuso4__v1.util.PreferenceHelper
import com.asurtr.cuso4__v1.viewmodel.ImageQueueViewModel
import com.google.android.material.tabs.TabLayoutMediator

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    /** 标签页清单（[showPage] 用它把 Fragment 类型翻成页码） */
    private var pageItems: List<PageItem> = emptyList()

    /** 上一次的输入法高度, 用于只在"键盘刚弹出"时滚一次, 避免动画期间反复滚动 */
    private var lastImeBottom = 0

    /** 眼镜 P0：只有确实发起过眼镜流程才 observe notice（普通启动不创建 Controller）。 */
    private var glassesObserved = false

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // P2：眼镜 → 现有图片页队列端口（只构造桥，不初始化 ViewModel/Controller）。
        // Activity 销毁时在 onDestroy 置空；眼镜拍照会提示“请打开 APP 后再拍照”。
        (application as CUSO4Application).glassesQueuePort = GlassesQueueBridge(this)

        observeHandshake()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val statusBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            // edge-to-edge 下窗口不再为输入法让位: 必须自己把 ime() 内边距让出来,
            // 否则键盘会直接盖住队列缩略图与"停留 ms"输入框 (真机反馈)。
            // 底部取"导航栏 / 输入法"的较大者, 避免同时叠加两条内边距。
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(
                view.paddingLeft,
                statusBars.top,
                view.paddingRight,
                maxOf(imeBottom, navBottom)
            )
            // 键盘刚弹出: 主动把正在编辑的控件滚进可视区。
            // 各厂商/各版本对 adjustResize 的处理不一致, 不主动滚一次的话
            // 输入框可能仍被键盘挡住, 或被挤出列表可视区连焦点一起丢。
            if (imeBottom > lastImeBottom) keepFocusedEditorVisible(view)
            lastImeBottom = imeBottom
            insets
        }

        // 标题走字符串资源 (zh/en 各一份), 否则英文界面下标签页仍是中文
        //
        // ⚠ **每页给一个"造 Fragment 的工厂", 不是预先造好的实例**（V4.9.19 修闪退）:
        // FragmentStateAdapter 会在页面滑出保留窗口时把 Fragment 移除、滑回来时再调
        // [PagerAdapter.createFragment] 要一个**新的**。以前这里返回的是同一个实例 ——
        // 快速来回滑标签页时, 旧实例的移除事务还没跑完就又收到"加同一个实例"的请求 ⇒
        // `IllegalStateException: Fragment already added`（用户报障的"不停滑来滑去就闪退"）
        val pages = listOf(
            PageItem(getString(R.string.tab_device), DeviceFragment::class.java) { DeviceFragment() },
            PageItem(getString(R.string.tab_queue), ImageQueueFragment::class.java) { ImageQueueFragment() },
            // 文字页挨着"图片": 编辑完点"加入队列", 往左滑一页就是生成/发送
            PageItem(getString(R.string.tab_text), TextViewFragment::class.java) { TextViewFragment() },
            // 预览页夹在"文字"与"控制"之间: 生成完顺手就能看将要发给设备的内容
            PageItem(getString(R.string.tab_preview), PreviewFragment::class.java) { PreviewFragment() },
            PageItem(getString(R.string.tab_control), ControlFragment::class.java) { ControlFragment() }
        )
        pageItems = pages

        binding.viewPager.adapter = PagerAdapter(this, pages)
        binding.viewPager.offscreenPageLimit = 2

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = pages[position].title
        }.attach()

        // 眼镜 P0：只有带 debug 入口 extra 的启动才触发授权/连接（不改变正式 UI 路径）。
        handleGlassesIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(GLASSES_DEV_TAG, "onNewIntent extras=${intent.extras}")
        handleGlassesIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // 不触发懒初始化：只有已经装配过眼镜会话才记前后台
        (application as CUSO4Application).glassesOrNull()?.onAppForeground()
    }

    override fun onPause() {
        (application as CUSO4Application).glassesOrNull()?.onAppBackground()
        super.onPause()
    }

    override fun onDestroy() {
        // P2：端口只在 Activity 存活期有效（ViewModel 是 Activity 作用域）
        (application as CUSO4Application).glassesQueuePort = null
        super.onDestroy()
    }

    /**
     * 眼镜开发者入口（仅 debug 构建）：
     *
     * ```bat
     * adb shell am start -n com.fllab.cuso4_linker/com.asurtr.cuso4__v1.MainActivity \
     *     --ez glasses_dev_connect true
     * ```
     *
     * P1 追加逐屏验收（都只在 debug 构建生效）：
     *  · `--ez glasses_dev_fixture true`     无 CUSO4 设备时注入 3 台样例（仅渲染入参）；
     *  · `--es glasses_dev_screen devices`   status/devices/switch/camera/notice/nodevice；
     *  · `--es glasses_dev_notice generated` low_battery/generated/error/photo → 提示屏正文；
     *  · `--es glasses_dev_mode multi`       single/multi（拍照屏模式）；
     *  · `--ez glasses_dev_dump true`        读回 `getCurrentCustomViewData()` 写
     *                                        `files/glasses/p1_screens.txt`。
     *
     * P2 追加（同样只在 debug 生效）：
     *  · `--ei glasses_dev_wake 1|2`          注入一次/两次 AI 键（走与真机相同的 350 ms 判定）；
     *  · `--ez glasses_dev_back true`         注入打断/返回；
     *  · `--ez glasses_dev_allow_switch true` 临时允许眼镜切换设备（不写 prefs）；
     *  · `--ez glasses_dev_generate true`     用现有队列启动一次生成（验证“生成中不拍照”）。
     *
     * Home 追加（同样只在 debug 生效）：
     *  · `--es glasses_dev_file_status sent`  覆盖状态屏“文件状态”四态（none/generating/
     *    generated/sent；auto=回到真实事实），用于逐态读回。
     *
     * 语音 P5b 追加（同样只在 debug 生效）：
     *  · `--ez glasses_dev_sleep true`        立即进熄屏页（走生产的 SleepMachine）；
     *  · `--ez glasses_dev_wake_sleep true`   从熄屏页唤醒回熄灭前页面；
     *  · `--ez glasses_dev_listen false`      切换常听总开关（起/停音频流）；
     *  · `--ez glasses_dev_auto_sleep false`  切换自动熄屏开关；
     *  · `--ez glasses_dev_auto_send false`   切换“生成后自动发送”开关（P3b 验收用）；
     *  · `--ez glasses_dev_auto_send_probe true` 不依赖眼镜会话，把最近 `.cu` 送进自动发送链（P3b）；
     *  · `--ez glasses_dev_notice_interrupt true` 注入一条关键提示（验证“通知打断熄屏”）；
     *  · `--es glasses_dev_voice_status recognizing|success|pending|failed`
     *    注入语音三态提示页（正在识别中 / 识别成功已生效 / 已识别待执行 / 识别失败）；
     *  · `--ez glasses_dev_voice_report true` 写一次 P5b 诊断（只有计数，无音频）。
     *
     * 正式入口是后续批次的“眼镜”卡片；这些 extra 不改变正式 UI 路径。
     */
    private fun handleGlassesIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent == null) {
            Log.i(GLASSES_DEV_TAG, "handleGlassesIntent skipped debug=${BuildConfig.DEBUG} intent=${intent != null}")
            return
        }
        val connect = intent.getBooleanExtra(EXTRA_GLASSES_DEV_CONNECT, false)
        val photo = intent.getBooleanExtra(EXTRA_GLASSES_DEV_PHOTO, false)
        val probe = intent.getBooleanExtra(EXTRA_GLASSES_DEV_PROBE, false)
        val disconnect = intent.getBooleanExtra(EXTRA_GLASSES_DEV_DISCONNECT, false)
        val screen = intent.getStringExtra(EXTRA_GLASSES_DEV_SCREEN)
        val dump = intent.getBooleanExtra(EXTRA_GLASSES_DEV_DUMP, false)
        val fixture = intent.getBooleanExtra(EXTRA_GLASSES_DEV_FIXTURE, false)
        val notice = intent.getStringExtra(EXTRA_GLASSES_DEV_NOTICE)
        val mode = intent.getStringExtra(EXTRA_GLASSES_DEV_MODE)
        val switchIndex = intent.getIntExtra(EXTRA_GLASSES_DEV_SWITCH, -1)
        val wake = intent.getIntExtra(EXTRA_GLASSES_DEV_WAKE, 0)
        val back = intent.getBooleanExtra(EXTRA_GLASSES_DEV_BACK, false)
        val generate = intent.getBooleanExtra(EXTRA_GLASSES_DEV_GENERATE, false)
        val allowSwitchExtra = intent.hasExtra(EXTRA_GLASSES_DEV_ALLOW_SWITCH)
        val allowSwitch = intent.getBooleanExtra(EXTRA_GLASSES_DEV_ALLOW_SWITCH, false)
        val fileStatusExtra = intent.hasExtra(EXTRA_GLASSES_DEV_FILE_STATUS)
        val fileStatus = intent.getStringExtra(EXTRA_GLASSES_DEV_FILE_STATUS)
        val sleep = intent.getBooleanExtra(EXTRA_GLASSES_DEV_SLEEP, false)
        val wakeSleep = intent.getBooleanExtra(EXTRA_GLASSES_DEV_WAKE_SLEEP, false)
        val listenExtra = intent.hasExtra(EXTRA_GLASSES_DEV_LISTEN)
        val listen = intent.getBooleanExtra(EXTRA_GLASSES_DEV_LISTEN, true)
        val autoSleepExtra = intent.hasExtra(EXTRA_GLASSES_DEV_AUTO_SLEEP)
        val autoSleep = intent.getBooleanExtra(EXTRA_GLASSES_DEV_AUTO_SLEEP, true)
        val autoSendExtra = intent.hasExtra(EXTRA_GLASSES_DEV_AUTO_SEND)
        val autoSend = intent.getBooleanExtra(EXTRA_GLASSES_DEV_AUTO_SEND, true)
        val autoGenExtra = intent.hasExtra(EXTRA_GLASSES_DEV_AUTO_GEN)
        val autoGen = intent.getBooleanExtra(EXTRA_GLASSES_DEV_AUTO_GEN, true)
        val autoSendProbe = intent.getBooleanExtra(EXTRA_GLASSES_DEV_AUTO_SEND_PROBE, false)
        val noticeInterrupt = intent.getBooleanExtra(EXTRA_GLASSES_DEV_NOTICE_INTERRUPT, false)
        val voiceReport = intent.getBooleanExtra(EXTRA_GLASSES_DEV_VOICE_REPORT, false)
        val voiceStatus = intent.getStringExtra(EXTRA_GLASSES_DEV_VOICE_STATUS)
        val voiceCommand = intent.getStringExtra(EXTRA_GLASSES_DEV_VOICE_COMMAND)
        Log.i(
            GLASSES_DEV_TAG,
            "handleGlassesIntent connect=$connect photo=$photo probe=$probe disconnect=$disconnect " +
                "screen=$screen dump=$dump fixture=$fixture notice=$notice mode=$mode switch=$switchIndex " +
                "wake=$wake back=$back generate=$generate allowSwitch=$allowSwitch " +
                "fileStatus=$fileStatus sleep=$sleep wakeSleep=$wakeSleep listen=$listen " +
                "autoSleep=$autoSleep autoSend=${if (autoSendExtra) autoSend else "-"} " +
                "autoGen=${if (autoGenExtra) autoGen else "-"} " +
                "autoSendProbe=$autoSendProbe " +
                "noticeInterrupt=$noticeInterrupt voiceReport=$voiceReport " +
                "voiceStatus=$voiceStatus voiceCommandLen=${voiceCommand?.length ?: 0}"
        )
        if (!connect && !photo && !probe && !disconnect && screen == null && !dump &&
            !fixture && notice == null && mode == null && wake <= 0 && !back && !generate &&
            !allowSwitchExtra && !fileStatusExtra && !sleep && !wakeSleep && !listenExtra &&
            !autoSleepExtra && !autoSendExtra && !autoGenExtra && !autoSendProbe &&
            !noticeInterrupt &&
            !voiceReport && voiceStatus == null &&
            voiceCommand == null
        ) {
            return
        }

        val app = application as CUSO4Application
        observeGlassesNotices()

        // P2：临时放开/关闭眼镜切换（不落 prefs；会话结束自然失效）
        if (allowSwitchExtra) app.glasses.setSwitchAllowedForDebug(allowSwitch)

        // P1 屏验收：顺序固定 fixture → 文件状态 → 提示 → 模式 → 屏 → dump；全部只是入参，不写业务状态。
        if (fixture) app.glasses.applyDebugScene()
        if (fileStatusExtra) app.glasses.setDebugFileStatus(GlassesFileStatus.fromId(fileStatus))
        // P5b：常听/自动熄屏开关（仍只写眼镜自己的 prefs，不动手机主设置）
        if (listenExtra) app.glasses.setListenEnabled(listen)
        if (autoSleepExtra) app.glasses.setAutoSleepEnabled(autoSleep)
        if (autoSendExtra) {
            // P3b 验收：只改眼镜自己的偏好；不初始化会话、不影响语音发送确认
            GlassesPrefs(this).autoSend = autoSend
            Log.i(GLASSES_DEV_TAG, "autoSend prefs=$autoSend")
        }
        if (autoGenExtra) {
            // P3c 验收：只改眼镜自己的偏好；开关 UI/持久化用同一份 prefs
            GlassesPrefs(this).autoGen = autoGen
            Log.i(GLASSES_DEV_TAG, "autoGen prefs=$autoGen")
        }
        GlassesDebugNotice.fromId(notice)?.let { app.glasses.showDebugNotice(it) }
        GlassesCaptureMode.fromId(mode)?.let { app.glasses.setCaptureModeForDebug(it) }
        val forced = GlassesScreen.fromId(screen, GlassesText(0))
        when {
            // 切换屏高亮下标（P2 输入到位前用于验收“当前 2/3”）
            forced is GlassesScreen.Switch && switchIndex >= 0 ->
                app.glasses.showScreen(GlassesScreen.Switch(switchIndex))
            else -> forced?.let { app.glasses.showScreen(it) }
        }
        // P5b：熄屏/唤醒/通知打断/语音状态先执行，再 dump —— 否则 dump 读到的是上一屏
        if (sleep) app.glasses.requestSleep()
        if (wakeSleep) app.glasses.wakeFromSleep()
        if (noticeInterrupt) app.glasses.debugInjectScreenWorthyNotice()
        if (voiceStatus != null) app.glasses.debugInjectVoiceStatus(voiceStatus)
        // P3b：无眼镜硬件时验证自动发送链（只跳过“生成成功”触发点，分发仍是生产实现）
        if (autoSendProbe) app.glasses.debugInjectAutoSend()
        // P5c：把一句话送进**生产 NLU/执行路径**（与真人识别同一个 handleVoiceCommand）
        if (voiceCommand != null) app.glasses.debugInjectVoiceCommand(voiceCommand)
        if (dump) app.glasses.requestScreenDump()

        // P2：先启动生成再拍照 —— 同一次 intent 里可确定地验证“生成中拒绝拍照”
        if (generate) ViewModelProvider(this)[ImageQueueViewModel::class.java].generateCuFile()
        when {
            connect -> app.glasses.startDevFlow(this)
            photo -> app.glasses.capturePhoto()
            probe -> app.glasses.probeNow()
            disconnect -> app.glasses.disconnect()
        }
        // P2 输入验证：只走正式输入路径
        if (wake > 0) app.glasses.debugInjectWake(wake)
        if (back) app.glasses.debugInjectBack()
        // P5b：诊断（只有计数，无音频）
        if (voiceReport) app.glasses.debugWriteP5bReport()
    }

    /** 用户可见短提示（≤20 字）；开发者模式才追加技术明细。 */
    internal fun observeGlassesNotices() {
        if (glassesObserved) return
        glassesObserved = true
        val app = application as CUSO4Application
        app.glasses.notice.observe(this) { n ->
            if (n == null) return@observe
            val base = if (n.textArgs.isEmpty()) {
                getString(n.textRes)
            } else {
                getString(n.textRes, *n.textArgs.toTypedArray())
            }
            val text = if (DeveloperMode.isEnabled() && !n.devDetail.isNullOrBlank()) {
                "$base [${n.devDetail}]"
            } else {
                base
            }
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            app.glasses.onNoticeShown()
        }
    }

    @Deprecated("CXR-L 授权结果仍经 onActivityResult 回传；必须保留 override。")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 只有“已在等待授权”的会话才消费该结果（返回 false 表示与本功能无关）
        (application as CUSO4Application).glassesOrNull()?.onActivityResult(resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == GlassesSessionController.REQUEST_BT_PERMISSIONS) {
            (application as CUSO4Application).glassesOrNull()
                ?.onPermissionsResult(this, requestCode, grantResults)
        }
    }

    /**
     * 切到某一页（按 **Fragment 类型**找，不写死序号 —— 页序调整时这里不会静默切错页）。
     *
     * 用途：文字页点"加入队列"后直接跳到「图片」页（用户口径 V4.10.2）——
     * 入队成功的反馈（缩略图 + 生成按钮）全在那一页，不该让用户自己找。
     */
    fun showPage(page: Class<out Fragment>) {
        val index = pageItems.indexOfFirst { it.pageClass == page }
        if (index >= 0 && binding.viewPager.currentItem != index) {
            binding.viewPager.setCurrentItem(index, true)
        }
    }

    fun applyTheme() {
        val prefs = PreferenceHelper(this)
        AppCompatDelegate.setDefaultNightMode(prefs.getThemeMode())
    }

    /**
     * 把正在编辑的控件滚进可视区。
     *
     * 从该控件往上找可滚动的祖先 (ScrollView / RecyclerView), 由它们完成滚动;
     * 只对文本编辑控件生效, 避免误滚普通焦点视图。
     */
    /**
     * 启动握手的结果提示（**只弹一次**，且**不影响任何本地功能**）。
     *
     * 口径（`DESIGN_账号与组管理_V1.md` §12）：
     *  · "服务器未接入" 与 "连不上/超时" 是**两条不同的话**，不能糊成一句；
     *  · 失败只提示一次（消费掉事件），不重复打扰；
     *  · 版本过低只提示"建议升级"，**不挡**本地任何操作。
     *
     * 同一次握手里还可能带回**设备归属变动**（`sn_owner_changed`）：那是**只读通知**
     * —— 只弹一条消息告知，既不弹窗要用户决策，也不在这里刷新任何缓存
     * （"我的设备"列表由个人中心自己按 `onResume` 重拉，见 `ProfileActivity`）。
     */
    private fun observeHandshake() {
        val app = application as CUSO4Application
        app.handshakeEvent.observe(this) { outcome ->
            if (outcome == null) return@observe
            val text = when (outcome) {
                is HandshakeOutcome.Failed -> buildString {
                    // B2c：普通模式一句固定结论，不再把 reasonOf 二次包进括号（原双重包裹）
                    append(getString(R.string.net_unavailable))
                    if (DeveloperMode.isEnabled()) {
                        NetText.devDetailOf(outcome.failure)?.takeIf { it.isNotBlank() }
                            ?.let { append(" [$it]") }
                    }
                }
                is HandshakeOutcome.ClientTooOld ->
                    getString(R.string.net_client_too_old)
                else -> null
            }
            app.onHandshakeShown()
            if (text != null) {
                android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
            }
            // 归属变动只跟 Ok / ClientTooOld 一起来（Failed 的 fresh 是空表；
            // `1001` 也照样带 req，见 HandshakeOutcome 的说明）
            notifyOwnerChanges(outcome)
            // 另两类"要用户决策"的 req：入组请求（批准/拒绝）与更新提示（去升级/稍后）。
            // 它们都只在**首次**收到时弹（`fresh` 语义），重复收到的不打扰用户。
            notifyJoinRequests(outcome)
            notifyUpdateRequests(outcome)
        }
    }

    /**
     * 入组请求（`group_join_req`）：**批准 / 拒绝**。
     *
     * 为什么在主页弹而不是只放在组管理页：用户可能根本不进那个页面，而这条请求
     * 需要对方**在线时**尽早答复；组管理页里的列表入口照旧保留（两条路都调
     * `POST /group/requests/answer`，答复逻辑只此一处）。
     *
     * 记账口径：答复成功 ⇒ `markActed`（服务器不再重发）；**答复失败不记账** ——
     * 下次握手还会再问一次，绝不能假装处理过。
     */
    private fun notifyJoinRequests(outcome: HandshakeOutcome) {
        outcome.freshOrEmpty.filterIsInstance<HandshakeReq.GroupJoinReq>().forEach { req ->
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.req_group_join_title)
                .setMessage(joinRequestMessage(req.sn))
                .setCancelable(false)
                .setPositiveButton(R.string.req_approve) { _, _ -> answerJoinRequest(req, allow = true) }
                .setNegativeButton(R.string.req_deny) { _, _ -> answerJoinRequest(req, allow = false) }
                .show()
        }
    }

    /**
     * 入组请求正文（B2c）：普通模式只说"有设备请求加入"，完整 SN 只在开发者模式出现
     * （审计 §2.2 #16：对话框里的完整 SN 用"设备"替代）。
     */
    private fun joinRequestMessage(sn: Long): String =
        if (DeveloperMode.isEnabled()) {
            getString(R.string.req_group_join_msg_dev_fmt, sn)
        } else {
            getString(R.string.req_group_join_msg_short)
        }

    private fun answerJoinRequest(req: HandshakeReq.GroupJoinReq, allow: Boolean) {
        val app = application as CUSO4Application
        lifecycleScope.launch {
            val res = runCatching { GroupApi.answerRequest(app.serverClient, req.id, allow) }
            val text = if (res.isSuccess) {
                app.handshakeGate.markActed(
                    req.id,
                    if (allow) ReqLedger.ACTED_DONE else ReqLedger.ACTED_REJECTED
                )
                getString(R.string.req_answer_ok)
            } else {
                val e = res.exceptionOrNull()
                if (e is ApiException) NetText.reasonWithDetail(this@MainActivity, e.failure)
                else getString(R.string.net_network_unavailable)
            }
            android.widget.Toast.makeText(this@MainActivity, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 更新提示（`fw_update` / `app_update`）：提示 + 跳控制页。
     *
     * **不在主页下载**：检查/下载/校验只有控制页那一处实现（`UpdateChecker` + OTA 流程），
     * 两处实现一定会分叉；这里只负责"告诉用户 + 把人带过去"。
     * 「稍后」= 不记账 ⇒ 下次握手还会提示（用户的"稍后"不是"拒绝"）。
     */
    private fun notifyUpdateRequests(outcome: HandshakeOutcome) {
        outcome.freshOrEmpty.filterIsInstance<HandshakeReq.FwUpdate>().forEach { req ->
            showUpdateRequest(req.id, getString(R.string.req_fw_update_title), req.ver)
        }
        outcome.freshOrEmpty.filterIsInstance<HandshakeReq.AppUpdate>().forEach { req ->
            showUpdateRequest(req.id, getString(R.string.req_app_update_title), req.ver)
        }
    }

    private fun showUpdateRequest(reqId: Long, title: String, ver: String) {
        val app = application as CUSO4Application
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(getString(R.string.req_update_msg_fmt, ver))
            .setPositiveButton(R.string.req_update_go) { _, _ ->
                app.handshakeGate.markActed(reqId, ReqLedger.ACTED_DONE)
                showPage(ControlFragment::class.java)
            }
            .setNegativeButton(R.string.req_update_later, null)
            // 「不再提示」= 明确拒绝：要记账（`acted=0`），否则服务器每次都重发这条 req。
            // 与「稍后」的区别正在这里：稍后是"下次再说"，不记账。
            .setNeutralButton(R.string.req_update_never) { _, _ ->
                app.handshakeGate.markActed(reqId, ReqLedger.ACTED_REJECTED)
            }
            .show()
    }

    /** 把本次**真正要弹**的归属变动逐条提示（`fresh` 之外的是服务器重发，不打扰用户） */
    private fun notifyOwnerChanges(outcome: HandshakeOutcome) {
        outcome.freshOrEmpty
            .filterIsInstance<HandshakeReq.SnOwnerChanged>()
            .forEach { req -> showOwnerChange(req.action, req.sn) }
    }

    /**
     * 一条归属变动通知（**6 种 action 全有文案**，`UNKNOWN` 用标题兜底）。
     *
     * 为什么 `UNKNOWN` 不能把 wire 值显示出来：那是服务器的英文枚举（`bound` / `member_joined`
     * ……），将来服务器新增一种 action 时，用户看到的会是一串看不懂的英文；
     * 宁可只说"设备归属变动"（`devices_owner_changed_title`），也不把协议内部值丢给用户。
     *
     * 全部走 `%1$d` 的 SN 文案（`devices_owner_*_fmt`）：只说"哪台设备发生了什么"，
     * 不涉及对方账号（`by` 字段），也不给任何操作按钮 —— 变动已经发生，用户无需决策。
     */
    private fun showOwnerChange(action: OwnerAction, sn: Long) {
        val text = when (action) {
            OwnerAction.BOUND -> getString(R.string.devices_owner_bound_fmt, sn)
            OwnerAction.RELEASED -> getString(R.string.devices_owner_released_fmt, sn)
            OwnerAction.MOVED -> getString(R.string.devices_owner_moved_fmt, sn)
            OwnerAction.MEMBER_JOINED -> getString(R.string.devices_owner_member_joined_fmt, sn)
            OwnerAction.MEMBER_LEFT -> getString(R.string.devices_owner_member_left_fmt, sn)
            OwnerAction.GROUP_DISSOLVED -> getString(R.string.devices_owner_group_dissolved_fmt, sn)
            OwnerAction.UNKNOWN -> getString(R.string.devices_owner_changed_title)
        }
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun keepFocusedEditorVisible(root: android.view.View) {
        val focused = root.findFocus() ?: return
        if (!focused.onCheckIsTextEditor()) return
        focused.requestRectangleOnScreen(
            Rect(0, 0, focused.width, focused.height),
            false
        )
    }

    override fun recreate() {
        applyTheme()
        super.recreate()
    }

    /**
     * 一个标签页: 标题 + **造 Fragment 的工厂**。
     *
     * 工厂而不是预造好的实例: `FragmentStateAdapter` 的约定是"每次要就给个新的"
     * （见 [PagerAdapter.createFragment]）。状态不靠 Fragment 实例存活 ——
     * 队列/生成状态在 ViewModel 与应用级 `GenerationController` 里, 预览页位置由
     * `onSaveInstanceState` 恢复。
     */
    data class PageItem(
        val title: String,
        /** 页面对应的 Fragment 类型 —— [showPage] 按它找页码（不写死序号） */
        val pageClass: Class<out Fragment>,
        val create: () -> Fragment
    )

    private class PagerAdapter(
        activity: AppCompatActivity,
        private val pages: List<PageItem>
    ) : FragmentStateAdapter(activity) {

        override fun getItemCount(): Int = pages.size

        /**
         * ⚠ **必须返回新实例**（V4.9.19 修闪退）。
         *
         * 以前这里返回列表里那个**同一个实例**: 页面滑出保留窗口时适配器会移除它, 滑回来时
         * 又调这里要一个 —— 快速来回滑标签页时, "移除"的事务还没跑完就又收到"加同一个实例",
         * 直接抛 `IllegalStateException: Fragment already added`
         * （用户报障: "不停滑来滑去地跳转标签页会闪退"）。
         */
        override fun createFragment(position: Int): Fragment = pages[position].create()
    }

    companion object {
        /** P0 debug 入口：连接眼镜（可组合 `--ez glasses_dev_photo true` 再拍一张）。 */
        const val EXTRA_GLASSES_DEV_CONNECT = "glasses_dev_connect"
        const val EXTRA_GLASSES_DEV_PHOTO = "glasses_dev_photo"
        const val EXTRA_GLASSES_DEV_PROBE = "glasses_dev_probe"
        const val EXTRA_GLASSES_DEV_DISCONNECT = "glasses_dev_disconnect"

        /** P1 debug 入口：逐屏验收（全部只在 debug 构建生效）。 */
        const val EXTRA_GLASSES_DEV_SCREEN = "glasses_dev_screen"
        const val EXTRA_GLASSES_DEV_DUMP = "glasses_dev_dump"
        const val EXTRA_GLASSES_DEV_FIXTURE = "glasses_dev_fixture"
        const val EXTRA_GLASSES_DEV_NOTICE = "glasses_dev_notice"
        const val EXTRA_GLASSES_DEV_MODE = "glasses_dev_mode"
        const val EXTRA_GLASSES_DEV_SWITCH = "glasses_dev_switch"

        /** P2 debug 入口：输入/拍照策略验证（仍只在 debug 构建生效）。 */
        const val EXTRA_GLASSES_DEV_WAKE = "glasses_dev_wake"
        const val EXTRA_GLASSES_DEV_BACK = "glasses_dev_back"
        const val EXTRA_GLASSES_DEV_ALLOW_SWITCH = "glasses_dev_allow_switch"
        const val EXTRA_GLASSES_DEV_GENERATE = "glasses_dev_generate"

        /**
         * Home debug 入口：覆盖状态屏“文件状态”四态（`none/generating/generated/sent`；
         * `auto` = 回到真实事实）。只进渲染入参，不写任何事实源。
         */
        const val EXTRA_GLASSES_DEV_FILE_STATUS = "glasses_dev_file_status"

        /** 语音 P5b debug 入口：熄屏/唤醒/常听开关/通知打断/诊断（只在 debug 构建生效）。 */
        const val EXTRA_GLASSES_DEV_SLEEP = "glasses_dev_sleep"
        const val EXTRA_GLASSES_DEV_WAKE_SLEEP = "glasses_dev_wake_sleep"
        const val EXTRA_GLASSES_DEV_LISTEN = "glasses_dev_listen"
        const val EXTRA_GLASSES_DEV_AUTO_SLEEP = "glasses_dev_auto_sleep"
        const val EXTRA_GLASSES_DEV_AUTO_SEND = "glasses_dev_auto_send"
        const val EXTRA_GLASSES_DEV_AUTO_GEN = "glasses_dev_auto_gen"
        const val EXTRA_GLASSES_DEV_AUTO_SEND_PROBE = "glasses_dev_auto_send_probe"
        const val EXTRA_GLASSES_DEV_NOTICE_INTERRUPT = "glasses_dev_notice_interrupt"
        const val EXTRA_GLASSES_DEV_VOICE_REPORT = "glasses_dev_voice_report"

        /**
         * P5b：注入语音状态提示页（`recognizing|success|pending|failed`），走生产
         * `showVoiceStatus` 路径；用于真机验收“正在识别中/识别成功/识别失败”三态。
         */
        const val EXTRA_GLASSES_DEV_VOICE_STATUS = "glasses_dev_voice_status"

    /**
     * P5c：debug 注入一句话，走**生产** `handleVoiceCommand`（NLU → 执行 → 提示页），
     * 用于无真人说话时验证整条执行链；不写日志、不落盘识别原文。
     */
    const val EXTRA_GLASSES_DEV_VOICE_COMMAND = "glasses_dev_voice_command"

        private const val GLASSES_DEV_TAG = "CUSO4_GLASSES_DEV"
    }
}
