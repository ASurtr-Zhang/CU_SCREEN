package com.asurtr.cuso4__v1.ui.fragment

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import com.asurtr.cuso4__v1.BuildConfig
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.databinding.FragmentControlBinding
import com.asurtr.cuso4__v1.extension.ExtAction
import com.asurtr.cuso4__v1.extension.ExtActionPolicy
import com.asurtr.cuso4__v1.extension.ExtStatus
import com.asurtr.cuso4__v1.ui.VerifyState
import com.asurtr.cuso4__v1.ui.activity.LoginActivity
import com.asurtr.cuso4__v1.ui.activity.ProfileActivity
import com.asurtr.cuso4__v1.ui.control.ControlAvailability
import com.asurtr.cuso4__v1.ui.glasses.GlassesCardBinder
import com.asurtr.cuso4__v1.util.CuEncoderThreadSettings
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.asurtr.cuso4__v1.util.IntelHex
import com.asurtr.cuso4__v1.util.LocaleHelper
import com.asurtr.cuso4__v1.util.PreferenceHelper
import com.asurtr.cuso4__v1.net.NetText
import com.asurtr.cuso4__v1.util.UpdateChecker
import com.asurtr.cuso4__v1.viewmodel.AccountViewModel
import com.asurtr.cuso4__v1.viewmodel.ControlViewModel
import com.asurtr.cuso4__v1.viewmodel.DeviceViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 控制 Tab: 亮度/背光/旋转/暂停、电量与温度、固件版本、错误计数、播放统计、日志、语言与主题、更新与缓存。
 *
 * 本类只做 UI 事件转发与状态渲染; 所有规则在 [ControlViewModel]。
 * [downloadScope] 是本类唯一自持的协程作用域, 在 [onDestroyView] 取消, 避免下载协程泄漏。
 *
 * SN↔存储的四重校验结论来自 [deviceViewModel] (与设备 Tab 共用一份), 本页只负责显示;
 * 校验不通过**只弹一次提示**, 不禁用本页任何控件、不打断 OTA 与文件传输。
 *
 * REQ §15：控制页**不提供设备选择/切换**（设备选择只归设备页），只操作当前生效设备；
 * 未连接时显示「未连接设备 + 去设备页」引导并禁用全部控制命令，不就地弹设备列表。
 */
class ControlFragment : Fragment() {

    /** OTA 门禁: 固件要求充电中且电量 ≥ 50%, 这里按同一阈值前置拦截 */
    private companion object {
        const val OTA_MIN_BATTERY_PERCENT = 50
        /** 主动查询电量后等待 0x25 应答的时间 */
        const val BATTERY_WAIT_MS = 1000L
    }

    private var _binding: FragmentControlBinding? = null
    private val binding get() = _binding!!
    private val viewModel: ControlViewModel by viewModels()

    /**
     * 设备校验状态的来源: 与设备 Tab 共用**同一个实例**的结论（[DeviceViewModel.verifyResult]）——
     * 两个页面各自再算一遍必然会出现两套互相矛盾的 SN/校验显示。
     *
     * ⚠ 必须 `activityViewModels()`: `by viewModels()` 是 **Fragment 作用域**，这里会造出第二个实例，
     * 而 [DeviceViewModel.onCleared] 会 `disconnect()` —— 于是"离开控制页"就会把连接断掉
     * （FragmentStateAdapter 滑远即销毁本页）。见 `DeviceFragment` 上同一处说明。
     */
    private val deviceViewModel: DeviceViewModel by activityViewModels()

    /**
     * 账号状态只用来判"有没有令牌"（决定点「个人中心」先去哪一页），
     * 页面自身的状态全在 [com.asurtr.cuso4__v1.ui.activity.ProfileActivity] 里。
     *
     * 同样必须 `activityViewModels()`：它要活过本 Fragment 的销毁重建（滑走再滑回来）。
     */
    private val accountViewModel: AccountViewModel by activityViewModels()

    private var errorExpanded = false
    private var ignoreSwitchChange = false
    private var ignoreEncoderSwitchChange = false

    /** 已经弹过的校验提示 token: 同一次连接里同一种结论只弹一次 */
    private var lastNoticeToken = 0L

    /** 版本号 7 连击 → 开发者模式（B2b）；计时用单调时钟，避免改系统时间影响判定 */
    private val devModeTaps = DeveloperMode.TapCounter()

    private var downloadScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var waitingBatteryJob: Job? = null

    /** P2 手机“眼镜”卡片（只读状态 + 连接入口 + 两个开关；不主动初始化会话） */
    private var glassesCardBinder: GlassesCardBinder? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentControlBinding.inflate(inflater, container, false)
        // onDestroyView 会取消上一个作用域, 因此每次重建视图都要新开一个
        downloadScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val app = requireActivity().application as CUSO4Application
        viewModel.setBleClient(app.bleClient)

        setupRealtimeControls()
        setupMiscControls()
        setupEncoderThreads()
        setupDeveloperMode()
        setupObservers()
        setupVerifyObservers()
        setupCurrentDevice()
        glassesCardBinder = GlassesCardBinder(
            requireActivity(),
            binding,
            viewLifecycleOwner,
        ).also { it.bind() }
        // 首帧渲染: 状态文本与全部控制命令的初始可用性 (未连接时全部禁用)
        renderPlaybackState()
    }

    /**
     * "已连接设备" 的 SN + 存储 + 校验状态: 结论由 [DeviceViewModel] 算好后下发, 本页只渲染。
     *
     * 不匹配时 SN 显示 `0`, 存储一律按实测值显示; **校验结论不 disable 本页任何控件**:
     * 亮度/背光/旋转/暂停/OTA/传输全部照常可用。
     */
    private fun setupVerifyObservers() {
        deviceViewModel.verifyResult.observe(viewLifecycleOwner, Observer {
            renderDeviceVerify()
        })
        deviceViewModel.connectedMac.observe(viewLifecycleOwner, Observer { renderDeviceVerify() })
        deviceViewModel.connectedDeviceName.observe(viewLifecycleOwner, Observer { renderDeviceVerify() })
        // 提示只弹一次 (token 去重); 结论未变时不会收到新事件
        deviceViewModel.verifyNotice.observe(viewLifecycleOwner, Observer { notice ->
            if (notice != null && notice.token != lastNoticeToken) {
                lastNoticeToken = notice.token
                Toast.makeText(requireContext(), getString(notice.messageRes), Toast.LENGTH_LONG).show()
            }
        })
        // 旋转屏幕/切回本页时把已算好的结论重投一次, 避免 TextView 停在设计期占位
        deviceViewModel.refreshVerifyState()
        renderDeviceVerify()
    }

    /**
     * 渲染"已连接设备"卡片: 设备名 / 实测 SN / 实测存储 / 校验状态。
     * 未连接时设备名退回 [R.string.device_none], SN 显示 0、存储显示占位 ——
     * 绝不把上一台设备的信息留在界面上。
     */
    private fun renderDeviceVerify() {
        // B2b：普通模式整卡不可见；这里同时不写任何 SM/容量/校验文本（清空而非置 0）
        if (!DeveloperMode.isEnabled()) {
            binding.tvVerifyDevice.text = getString(R.string.device_none)
            binding.tvVerifySn.text = ""
            binding.tvVerifyFlash.text = ""
            binding.tvVerifyState.text = ""
            return
        }
        val name = deviceViewModel.connectedDeviceName.value
        val result = deviceViewModel.verifyResult.value
        binding.tvVerifyDevice.text = if (name == null) {
            getString(R.string.device_none)
        } else {
            getString(R.string.device_name_format, name)
        }
        binding.tvVerifySn.text = getString(R.string.device_sn_fmt, if (name == null) 0L else result?.displaySn ?: 0L)
        binding.tvVerifyFlash.text =
            VerifyState.flashText(requireContext(), if (name == null) 0L else result?.displayFlashTotalBytes ?: 0L)
        binding.tvVerifyState.text = getString(
            R.string.verify_state_fmt,
            getString(VerifyState.textRes(if (name == null) null else result))
        )
    }

    // ── 实时控制 ──

    private fun setupRealtimeControls() {
        binding.seekbarBrightness.value = (viewModel.brightness.value ?: 50).toFloat()
        binding.tvBrightnessValue.text = "${viewModel.brightness.value ?: 50}%"

        binding.seekbarBrightness.addOnChangeListener { _, value, _ ->
            binding.tvBrightnessValue.text = "${value.toInt()}%"
        }
        binding.seekbarBrightness.addOnSliderTouchListener(
            object : com.google.android.material.slider.Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {}

                override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                    if (!isDeviceConnected()) {
                        showNotConnected()
                        return
                    }
                    viewModel.setBrightness(slider.value.toInt())
                }
            }
        )

        binding.switchBacklight.isChecked = viewModel.backlightOn.value ?: true
        binding.switchBacklight.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreSwitchChange) return@setOnCheckedChangeListener
            if (!isDeviceConnected()) {
                showNotConnected()
                ignoreSwitchChange = true
                binding.switchBacklight.isChecked = !isChecked
                ignoreSwitchChange = false
                return@setOnCheckedChangeListener
            }
            viewModel.toggleBacklight()
        }

        binding.switchSignalBoost.isChecked = viewModel.signalBoost.value == true
        binding.switchSignalBoost.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreSwitchChange) return@setOnCheckedChangeListener
            if (!isDeviceConnected()) {
                showNotConnected()
                ignoreSwitchChange = true
                binding.switchSignalBoost.isChecked = !isChecked
                ignoreSwitchChange = false
                return@setOnCheckedChangeListener
            }
            if (!isChecked) {
                viewModel.setSignalBoost(false)
                Toast.makeText(requireContext(), getString(R.string.signal_boost_restarting), Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            // 开启前必须确认；先把开关复原，确认后再点亮，避免取消时界面与实际不一致
            ignoreSwitchChange = true
            binding.switchSignalBoost.isChecked = false
            ignoreSwitchChange = false
            AlertDialog.Builder(requireContext())
                .setTitle(getString(R.string.signal_boost_title))
                .setMessage(getString(R.string.signal_boost_confirm_message))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.signal_boost_confirm_ok)) { _, _ ->
                    ignoreSwitchChange = true
                    binding.switchSignalBoost.isChecked = true
                    ignoreSwitchChange = false
                    viewModel.setSignalBoost(true)
                    Toast.makeText(requireContext(), getString(R.string.signal_boost_restarting), Toast.LENGTH_LONG).show()
                }
                .show()
        }

        setupRotationSpinner()

        // V4.1.0: 暂停 / 继续 是两个独立按钮, 各发各的单向命令 (不再是 toggle 猜状态)
        binding.btnPause.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            viewModel.pausePlayback()
        }

        binding.btnResume.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            viewModel.resumePlayback()
        }

        binding.btnGetBattery.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            viewModel.requestBattery()
        }

        binding.btnRefreshStatus.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            viewModel.refreshStatus()
        }
    }

    private fun setupRotationSpinner() {
        val items = arrayOf("0°", "90°", "180°", "270°")
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerRotation.adapter = adapter
        binding.spinnerRotation.setSelection(viewModel.rotation.value ?: 0)

        binding.spinnerRotation.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                private var isFirstCall = true

                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    // 初次绑定会回调一次, 跳过以免把刚恢复的旋转角又发一遍
                    if (isFirstCall) {
                        isFirstCall = false
                        return
                    }
                    // E14: 设备 0x27 回报方向后由观察者程序化 setSelection —— 此时
                    // ViewModel 已经是设备值, 同值回调不是用户操作, 不许再发 0x2B。
                    // 用"值相等"判定而不是一次性布尔开关: Spinner 的回调可能在本帧
                    // layout 之后才到, 开关会在回调前就被复位。
                    if (position == viewModel.rotation.value) return
                    if (!isDeviceConnected()) {
                        showNotConnected()
                        return
                    }
                    viewModel.setRotation(position)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
    }

    // ── 其它按钮 ──

    private fun setupMiscControls() {
        setupProfileEntry()

        binding.btnErrorToggle.setOnClickListener {
            errorExpanded = !errorExpanded
            binding.layoutErrorDetail.visibility = if (errorExpanded) View.VISIBLE else View.GONE
            binding.btnErrorToggle.text =
                if (errorExpanded) getString(R.string.collapse) else getString(R.string.expand)
        }

        binding.btnQueryStats.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            viewModel.queryStats()
        }

        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"

        binding.tvAppVersion.setOnClickListener { onVersionTapped() }

        binding.btnLanguageToggle.setOnClickListener {
            LocaleHelper.toggleLanguage(requireContext())
            Toast.makeText(requireContext(), getString(R.string.language_switched), Toast.LENGTH_SHORT).show()
            requireActivity().recreate()
        }

        binding.btnThemeToggle.setOnClickListener { cycleTheme() }
        updateThemeButtonLabel()

        binding.btnCheckAppUpdate.setOnClickListener { checkSoftwareUpdate() }
        binding.btnCheckFwUpdate.setOnClickListener { checkFirmwareUpdate() }
        binding.btnClearCache.setOnClickListener { clearCache() }
        binding.btnDeviceReset.setOnClickListener { confirmDeviceReset() }
    }

    // ── 开发者模式（B2b） ──

    /**
     * 版本号 7 连击 → 切换开发者模式。
     *
     * 使用 [DeveloperMode.TapCounter]（3 秒窗口内累计 7 次），命中后：
     *  1. 翻转并持久化 [DeveloperMode]（关闭时同样要保存）；
     *  2. Toast 明确告知"已开启/已关闭"；
     *  3. 可见性由 [setupDeveloperMode] 的 LiveData 观察者统一刷新 —— 本页四张技术卡即时
     *     出现/消失，不需要重建页面。
     */
    private fun onVersionTapped() {
        if (!devModeTaps.tap(SystemClock.elapsedRealtime())) return
        val enabled = DeveloperMode.toggle()
        Toast.makeText(
            requireContext(),
            getString(if (enabled) R.string.dev_mode_on else R.string.dev_mode_off),
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * 开发者设置：编码单/多线程切换。普通模式不显示该卡，且
     * [CuEncoderThreadSettings] 会把实际编码强制为多线程。
     */
    private fun setupEncoderThreads() {
        binding.switchEncoderMultiThread.setOnCheckedChangeListener { _, checked ->
            if (ignoreEncoderSwitchChange) return@setOnCheckedChangeListener
            if (!DeveloperMode.isEnabled()) {
                ignoreEncoderSwitchChange = true
                binding.switchEncoderMultiThread.isChecked = true
                ignoreEncoderSwitchChange = false
                return@setOnCheckedChangeListener
            }
            CuEncoderThreadSettings.setRequestedMultiThread(checked)
            PreferenceHelper(requireContext()).setEncoderMultiThread(checked)
        }
    }

    /**
     * 技术信息隔离（P0-A）：四张卡（SN/存储/校验、错误统计、播放统计、日志）只在开发者模式显示。
     *
     * 关闭时把卡片 `GONE` 并**清空技术文本**，不是把 SN 置 0 或留下占位符；重新打开时用
     * 当前已收到的 LiveData 立即回填，避免"开关打开了却是空的"。
     */
    private fun setupDeveloperMode() {
        DeveloperMode.enabled.observe(viewLifecycleOwner, Observer { enabled ->
            binding.cardDeviceVerify.isVisible = enabled
            binding.cardErrorStats.isVisible = enabled
            binding.cardStats.isVisible = enabled
            binding.cardLog.isVisible = enabled
            binding.cardEncoderThreads.isVisible = enabled
            ignoreEncoderSwitchChange = true
            binding.switchEncoderMultiThread.isChecked =
                if (enabled) CuEncoderThreadSettings.isRequestedMultiThread() else true
            ignoreEncoderSwitchChange = false
            // B2c：电量 mV / 温度原始值 / 固件版本号属于技术信息，只在开发者模式可见
            renderBattery()
            renderTemperature()
            renderFwVersion()
            if (enabled) {
                renderDeviceVerify()
                renderErrorReport(viewModel.errorReport.value)
                renderStats(viewModel.stats.value)
                binding.tvLog.text = viewModel.logMessages.value.orEmpty()
            } else {
                binding.tvVerifySn.text = ""
                binding.tvVerifyFlash.text = ""
                binding.tvVerifyState.text = ""
                binding.tvLog.text = ""
                viewModel.errorReport.value?.let { err ->
                    // 卡片不可见，但也不把技术计数留在 View 树里
                    binding.tvErrCrc16.text = ""
                    binding.tvErrFlashWrite.text = ""
                    binding.tvErrFlashVerify.text = ""
                    binding.tvErrBleNotify.text = ""
                    binding.tvErrOtaCrc32.text = ""
                    binding.tvErrAnimLoad.text = ""
                    binding.tvErrFileSize.text = ""
                    binding.tvErrSeqGaps.text = ""
                    binding.tvErrHardFaults.text = ""
                    binding.layoutErrorDetail.visibility = View.GONE
                    errorExpanded = false
                    binding.btnErrorToggle.text = getString(R.string.expand)
                }
                binding.tvStats.text = ""
            }
        })
    }

    /**
     * 「个人中心」入口（`DESIGN_账号与组管理_V1.md` §8）。
     *
     * 未登录（没有本地令牌）时**先进登录页**而不是进个人中心再被弹出来：
     * 个人中心里全是账号内容，进去只能看到一片空白 + 一次跳转，等于让用户白点一下。
     * 登录成功后返回本页，用户再点一次就进得去了（入口文案不变，不做"登录后自动跳"，
     * 免得用户在登录页按返回时被莫名其妙地送到个人中心）。
     */
    private fun setupProfileEntry() {
        binding.btnProfile.setOnClickListener {
            val target = if (accountViewModel.hasStoredToken()) {
                ProfileActivity::class.java
            } else {
                LoginActivity::class.java
            }
            startActivity(Intent(requireContext(), target))
        }
    }

    /**
     * 眼镜扩展「增量包」行（E1b-1）：状态文案 + 安装/更新/启用按钮；长按卸载。
     * 状态来自 [com.asurtr.cuso4__v1.extension.ExtManager]（进程级单例，IO 线程刷新）。
     */
    private fun setupExtRow() {
        val manager = (requireActivity().application as CUSO4Application).extManager
        binding.tvExtState.setOnClickListener { manager.refresh() }
        binding.btnExtAction.setOnLongClickListener {
            manager.requestUninstall()
            true
        }
        binding.btnExtAction.setOnClickListener {
            val st = manager.status.value ?: return@setOnClickListener
            when (ExtActionPolicy.actionOf(st)) {
                ExtAction.INSTALL, ExtAction.UPDATE -> manager.installOrUpdate()
                ExtAction.ENABLE -> manager.enable()
                ExtAction.OPEN -> manager.open()
                else -> Unit
            }
        }
        manager.status.observe(viewLifecycleOwner, Observer { renderExt(it) })
        manager.refresh()
    }

    /** 扩展包状态 → 文案/按钮（完整状态机；普通模式只给结论）。 */
    private fun renderExt(st: ExtStatus) {
        val action = ExtActionPolicy.actionOf(st)
        binding.tvExtState.text = when {
            st.errorRes != 0 -> getString(st.errorRes)
            action == ExtAction.DOWNLOADING ->
                getString(R.string.ext_state_downloading_fmt, st.downloadPercent.coerceAtLeast(0))
            else -> when (action) {
                ExtAction.CHECKING -> getString(R.string.ext_state_checking)
                ExtAction.WAITING_INSTALL -> getString(R.string.ext_state_wait_install)
                ExtAction.ENABLING -> getString(R.string.ext_state_enabling)
                ExtAction.UNINSTALLING -> getString(R.string.ext_state_uninstalling)
                ExtAction.UPDATE ->
                    getString(R.string.ext_state_update, st.latestVersionName.orEmpty())
                ExtAction.OPEN ->
                    if (st.connected) getString(R.string.ext_state_connected)
                    else getString(R.string.ext_state_installed)
                ExtAction.ENABLE -> getString(R.string.ext_state_installed)
                ExtAction.INSTALL -> getString(R.string.ext_state_not_installed)
                ExtAction.UNAVAILABLE -> getString(R.string.ext_state_not_ready)
                ExtAction.DOWNLOADING -> getString(R.string.ext_state_installing)
            }
        }
        binding.btnExtAction.text = when (action) {
            ExtAction.DOWNLOADING -> getString(R.string.ext_btn_downloading)
            ExtAction.WAITING_INSTALL -> getString(R.string.ext_btn_wait_install)
            ExtAction.ENABLING -> getString(R.string.ext_btn_enabling)
            ExtAction.UNINSTALLING -> getString(R.string.ext_btn_uninstalling)
            ExtAction.UPDATE -> getString(R.string.ext_btn_update)
            ExtAction.INSTALL -> getString(R.string.ext_btn_install)
            ExtAction.ENABLE -> getString(R.string.ext_btn_enable)
            ExtAction.OPEN -> getString(R.string.ext_btn_open)
            else -> getString(R.string.ext_btn_install)
        }
        binding.btnExtAction.isEnabled = ExtActionPolicy.clickable(action)
    }

    // ── 状态渲染 ──

    private fun setupObservers() {
        setupExtRow()
        viewModel.batteryVoltage.observe(viewLifecycleOwner, Observer { renderBattery() })
        viewModel.batteryPercentage.observe(viewLifecycleOwner, Observer { renderBattery() })
        viewModel.chargeStatus.observe(viewLifecycleOwner, Observer { status ->
            binding.tvChargeStatus.text = when (status) {
                1 -> getString(R.string.charging)
                2 -> getString(R.string.charge_done)
                0 -> getString(R.string.no_battery)
                else -> ""
            }
        })
        // E14: 0x27 bit5 / bit6-7 回报的设备实际背光与方向 ⇒ 回灌两个控件。
        //      回灌时抑制监听器, 否则会被当成用户操作再发一遍 0x24/0x2B。
        viewModel.backlightOn.observe(viewLifecycleOwner, Observer { on ->
            if (binding.switchBacklight.isChecked == on) return@Observer
            ignoreSwitchChange = true
            binding.switchBacklight.isChecked = on
            ignoreSwitchChange = false
        })
        viewModel.signalBoost.observe(viewLifecycleOwner, Observer { on ->
            if (binding.switchSignalBoost.isChecked == on) return@Observer
            ignoreSwitchChange = true
            binding.switchSignalBoost.isChecked = on
            ignoreSwitchChange = false
        })
        viewModel.rotation.observe(viewLifecycleOwner, Observer { direction ->
            if (binding.spinnerRotation.selectedItemPosition != direction) {
                binding.spinnerRotation.setSelection(direction)
            }
        })
        // E17: null / NaN = 传感器无效或尚未读到 ⇒ 明确显示"不可用", 绝不显示 -3276.8°C
        viewModel.temperature.observe(viewLifecycleOwner, Observer { renderTemperature() })
        // 暂停 / 继续 两个按钮 + 状态文本都由"已暂停 / 充电中 / 已充满 / 低电"四个状态位驱动
        viewModel.isPaused.observe(viewLifecycleOwner, Observer { renderPlaybackState() })
        viewModel.isCharging.observe(viewLifecycleOwner, Observer { renderPlaybackState() })
        viewModel.isChargeDone.observe(viewLifecycleOwner, Observer { renderPlaybackState() })
        viewModel.isLowBattery.observe(viewLifecycleOwner, Observer { renderPlaybackState() })
        viewModel.deviceEvent.observe(viewLifecycleOwner, Observer { message ->
            if (!message.isNullOrEmpty()) {
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
                // 复位, 避免返回本页时同一条提示被再次投递
                viewModel.consumeDeviceEvent()
            }
        })
        viewModel.fwVersion.observe(viewLifecycleOwner, Observer { renderFwVersion() })
        viewModel.errorReport.observe(viewLifecycleOwner, Observer { err -> renderErrorReport(err) })
        viewModel.logMessages.observe(viewLifecycleOwner, Observer { log ->
            // 普通模式不把日志写进界面（日志卡也不可见）；开发者模式才同步
            if (DeveloperMode.isEnabled()) binding.tvLog.text = log
        })
        viewModel.stats.observe(viewLifecycleOwner, Observer { stats -> renderStats(stats) })
        // 设备复位应答 (0x38): 设备马上重启, 这里给一次明确提示, 断开是预期行为
        viewModel.deviceResetAck.observe(viewLifecycleOwner, Observer { ack ->
            if (ack != null) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.device_reset_ack),
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        viewModel.isRefreshing.observe(viewLifecycleOwner, Observer {
            renderAvailability()
        })
    }

    /** 错误统计卡渲染（B2b：只在开发者模式；普通模式清空并收起明细） */
    private fun renderErrorReport(err: ControlViewModel.ErrorReport?) {
        if (!DeveloperMode.isEnabled() || err == null) {
            binding.tvErrCrc16.text = ""
            binding.tvErrFlashWrite.text = ""
            binding.tvErrFlashVerify.text = ""
            binding.tvErrBleNotify.text = ""
            binding.tvErrOtaCrc32.text = ""
            binding.tvErrAnimLoad.text = ""
            binding.tvErrFileSize.text = ""
            binding.tvErrSeqGaps.text = ""
            binding.tvErrHardFaults.text = ""
            binding.layoutErrorDetail.visibility = View.GONE
            errorExpanded = false
            binding.btnErrorToggle.text = getString(R.string.expand)
            return
        }
        binding.tvErrCrc16.text = getString(R.string.err_crc16, err.crc16)
        binding.tvErrFlashWrite.text = getString(R.string.err_flash_write, err.flashWrite)
        binding.tvErrFlashVerify.text = getString(R.string.err_flash_verify, err.flashVerify)
        binding.tvErrBleNotify.text = getString(R.string.err_ble_notify, err.bleNotify)
        binding.tvErrOtaCrc32.text = getString(R.string.err_ota_crc32, err.otaCrc32)
        binding.tvErrAnimLoad.text = getString(R.string.err_anim_load, err.animLoad)
        binding.tvErrFileSize.text = getString(R.string.err_file_size, err.fileSize)
        binding.tvErrSeqGaps.text = getString(R.string.err_seq_gaps, err.seqGaps)
        binding.tvErrHardFaults.text = getString(R.string.err_hard_faults, err.hardFaults)

        val hasErrors = err.crc16 > 0 || err.flashWrite > 0 || err.flashVerify > 0 ||
                err.bleNotify > 0 || err.otaCrc32 > 0 || err.animLoad > 0 ||
                err.fileSize > 0 || err.seqGaps > 0 || err.hardFaults > 0
        if (hasErrors && !errorExpanded) {
            errorExpanded = true
            binding.layoutErrorDetail.visibility = View.VISIBLE
            binding.btnErrorToggle.text = getString(R.string.collapse)
        }
    }

    /** 播放统计卡渲染（B2b：只在开发者模式） */
    private fun renderStats(stats: com.asurtr.cuso4__v1.ble.ProtocolHelper.StatsReply?) {
        if (!DeveloperMode.isEnabled()) {
            binding.tvStats.text = ""
            return
        }
        binding.tvStats.text = if (stats == null) {
            getString(R.string.stats_placeholder)
        } else {
            getString(R.string.stats_period_fmt, stats.lastPeriodMs, stats.avgPeriodMs) + "\n" +
                    getString(R.string.stats_records_fmt, stats.recordsPlayed, stats.skippedRows) + "\n" +
                    getString(R.string.stats_io_fmt, stats.readKb, stats.writeKb)
        }
    }

    // ── 当前生效设备（只读） ──

    /**
     * 控制页只操作**当前生效设备**（REQ §15）：设备选择/切换只在设备页完成。
     *
     * 这里只观察连接状态与设备名做只读展示；未连接时显示「未连接设备 + 去设备页」，
     * 点击跳设备 Tab，**不就地弹设备列表**。
     */
    private fun setupCurrentDevice() {
        deviceViewModel.connectionState.observe(viewLifecycleOwner, Observer { state ->
            renderCurrentDevice()
            // [D7] 连接就绪后把本机保存的控制项同步给设备：亮度在 0x27 里没有回报位，
            // 不同步就会出现"APP 显示 0% / 设备满亮"；方向/背光一并下发避免旧档位覆盖。
            if (state is BLEClient.ConnectionState.Connected) {
                viewLifecycleOwner.lifecycleScope.launch {
                    kotlinx.coroutines.delay(400)
                    viewModel.syncControlItemsToDevice()
                }
            }
        })
        deviceViewModel.connectedDeviceName.observe(viewLifecycleOwner, Observer {
            renderCurrentDevice()
        })
        binding.btnGoDevice.setOnClickListener {
            (requireActivity() as MainActivity).showPage(DeviceFragment::class.java)
        }
        renderCurrentDevice()
    }

    /** 渲染"当前设备"只读卡与未连接引导；所有控制命令的可用性一并刷新。 */
    private fun renderCurrentDevice() {
        val connected = isDeviceConnected()
        binding.tvCurrentDeviceName.isVisible = connected
        binding.tvCurrentDeviceStatus.isVisible = connected
        binding.layoutNoDevice.isVisible = !connected
        binding.tvCurrentDeviceName.text =
            deviceViewModel.connectedDeviceName.value ?: getString(R.string.budget_placeholder)
        binding.tvCurrentDeviceStatus.text = getString(R.string.connected)
        renderPlaybackState()
    }

    /**
     * 渲染播放状态文本与全部控制命令的可用性。
     *
     * 文案优先级 = 用户最需要先知道的事: 未连接 > 电量低 > 已充满 > 充电中 > 已暂停 > 播放中;
     * 命令可用性由纯函数 [ControlAvailability.resolve] 决定：**未连接时全部禁用**（亮度/背光/
     * 旋转/电量/刷新/统计/固件升级），已连接时暂停/继续按状态互斥。
     */
    private fun renderPlaybackState() {
        val connected = isDeviceConnected()
        val paused = viewModel.isPaused.value == true
        val charging = viewModel.isCharging.value == true
        val chargeDone = viewModel.isChargeDone.value == true
        val lowBattery = viewModel.isLowBattery.value == true

        binding.tvPlayState.text = when {
            !connected -> getString(R.string.not_connected)
            lowBattery -> getString(R.string.state_low_battery)
            chargeDone -> getString(R.string.state_charge_done)
            charging -> getString(R.string.state_charging)
            paused -> getString(R.string.state_paused)
            else -> getString(R.string.state_playing)
        }
        renderAvailability()
    }

    /** 把 [ControlAvailability.State] 逐项落到控件（界面不做"连接/未连接"的二次判断）。 */
    private fun renderAvailability() {
        val state = ControlAvailability.resolve(
            connected = isDeviceConnected(),
            paused = viewModel.isPaused.value == true,
            refreshing = viewModel.isRefreshing.value == true
        )
        binding.seekbarBrightness.isEnabled = state.brightnessEnabled
        binding.switchBacklight.isEnabled = state.backlightEnabled
        binding.spinnerRotation.isEnabled = state.rotationEnabled
        binding.switchSignalBoost.isEnabled = state.backlightEnabled
        binding.btnPause.isEnabled = state.pauseEnabled
        binding.btnResume.isEnabled = state.resumeEnabled
        binding.btnGetBattery.isEnabled = state.getBatteryEnabled
        binding.btnRefreshStatus.isEnabled = state.refreshStatusEnabled
        binding.btnQueryStats.isEnabled = state.queryStatsEnabled
        binding.btnCheckFwUpdate.isEnabled = state.firmwareUpdateEnabled
    }

    /**
     * 电量：普通模式只给百分比；`mV` 是原始读数，只在开发者模式显示（B2c / P0-B）。
     * 百分比未知时显示占位文案，避免出现"0% (0mV)"这种假读数。
     */
    private fun renderBattery() {
        val pct = viewModel.batteryPercentage.value
        val mv = viewModel.batteryVoltage.value
        val dev = DeveloperMode.isEnabled()
        binding.tvBattery.text = if (pct == null || (dev && mv == null)) {
            getString(R.string.battery_unknown)
        } else if (dev) {
            getString(R.string.battery_format, pct, mv)
        } else {
            getString(R.string.battery_format_short, pct)
        }
    }

    /**
     * 温度：普通模式只给状态（正常/暂不可用）；原始 °C 与"传感器异常"原因只在开发者模式。
     */
    private fun renderTemperature() {
        val temp = viewModel.temperature.value
        val invalid = temp == null || temp.isNaN()
        binding.tvTemperature.text = when {
            invalid && DeveloperMode.isEnabled() -> getString(R.string.temp_unavailable)
            invalid -> getString(R.string.temp_unavailable_short)
            DeveloperMode.isEnabled() -> getString(R.string.temp_format, temp!!)
            else -> getString(R.string.temp_normal)
        }
    }

    /**
     * 固件版本号：只在开发者模式显示（B2c / P0-B）。普通模式整行隐藏并清空文本 ——
     * 不是显示 `--` 或"未知"，避免把"版本号"这个技术字段留在界面上。
     */
    private fun renderFwVersion() {
        val dev = DeveloperMode.isEnabled()
        binding.tvFwVersion.isVisible = dev
        if (!dev) {
            binding.tvFwVersion.text = ""
            return
        }
        val version = viewModel.fwVersion.value
        if (!version.isNullOrEmpty()) {
            binding.tvFwVersion.text = getString(R.string.fw_version_format, version)
        }
    }

    // ── 主题 / 缓存 ──

    private fun updateThemeButtonLabel() {
        binding.btnThemeToggle.text =
            getString(R.string.theme_label, getString(themeLabelRes(PreferenceHelper(requireContext()).getThemeMode())))
    }

    private fun themeLabelRes(mode: Int): Int = when (mode) {
        AppCompatDelegate.MODE_NIGHT_YES -> R.string.theme_dark
        AppCompatDelegate.MODE_NIGHT_NO -> R.string.theme_light
        else -> R.string.theme_system
    }

    /** 跟随系统 → 暗色 → 浅色 循环, 立即重建 Activity 生效 */
    private fun cycleTheme() {
        val prefs = PreferenceHelper(requireContext())
        val next = when (prefs.getThemeMode()) {
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> AppCompatDelegate.MODE_NIGHT_YES
            AppCompatDelegate.MODE_NIGHT_YES -> AppCompatDelegate.MODE_NIGHT_NO
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        prefs.setThemeMode(next)
        Toast.makeText(
            requireContext(),
            getString(R.string.theme_changed, getString(themeLabelRes(next))),
            Toast.LENGTH_SHORT
        ).show()
        (requireActivity() as MainActivity).recreate()
    }

    private fun clearCache() {
        val app = requireActivity().application as CUSO4Application
        // 先量一次当前占用, 提示里同时给出"清理前共多少", 用户才知道这次清掉了什么量级
        val before = app.cacheSizeBytes()
        val freed = app.clearAllCache()
        // 磁盘清了, 内存里那份缩略图缓存也没必要留着
        ImageProcessor.clearThumbnailCache()
        Toast.makeText(
            requireContext(),
            getString(R.string.cache_cleared_detail, formatBytes(freed), formatBytes(before)),
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * 设备复位 (V4.29.0): 语义 = 按一下设备上的复位键。
     *
     * 先二次确认 —— 这是会把设备重启的破坏性操作; 确认后才发 CMD=0x37。
     * 设备回 0x38 后约 150ms 重启 ⇒ BLE 会断开 (由 DeviceViewModel 的连接状态
     * 自然反映); APP 不做自动重连, 用户可回设备页重连。
     */
    private fun confirmDeviceReset() {
        if (!isDeviceConnected()) {
            showNotConnected()
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.device_reset_confirm_title))
            .setMessage(getString(R.string.device_reset_confirm_message))
            .setNegativeButton(getString(R.string.cancel), null)
            .setPositiveButton(getString(R.string.device_reset_confirm_ok)) { _, _ ->
                viewModel.resetDevice()
                Toast.makeText(
                    requireContext(),
                    getString(R.string.device_reset_sent),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    /** 字节 → 可读文本 */
    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "%d KB".format(bytes / 1024)
        else -> "%d B".format(bytes)
    }

    // ── 更新 ──

    private fun checkSoftwareUpdate() {
        binding.progressDownload.visibility = View.GONE
        binding.tvDownloadProgress.visibility = View.GONE
        viewModel.checkSoftwareUpdate { result ->
            activity?.runOnUiThread {
                if (result.hasUpdate && result.asset != null) {
                    AlertDialog.Builder(requireContext())
                        .setTitle(getString(R.string.update_available))
                        .setMessage(updateMessage(result.asset!!, result.latestVersion, BuildConfig.VERSION_NAME))
                        .setPositiveButton(getString(R.string.cancel)) { _, _ -> }
                        .setNegativeButton(getString(R.string.update_download_btn)) { _, _ ->
                            downloadAndInstall(result.asset!!)
                        }
                        .show()
                } else if (result.failure != null || result.error != null) {
                    // 失败必须与"已是最新"分开提示，否则断网会被误读成没有新版本。
                    // B2b：普通模式只给固定结论；原始异常/HTTP 状态只在开发者模式追加。
                    // B2c：失败码/服务器原文只由 NetText.devDetailOf 提供（普通模式它不参与）
                    val detail = result.failure?.let { NetText.devDetailOf(it) } ?: result.error
                    Toast.makeText(
                        requireContext(),
                        updateFailureText(detail),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(requireContext(), getString(R.string.already_latest), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun checkFirmwareUpdate() {
        if (!isDeviceConnected()) {
            showNotConnected()
            return
        }
        val currentFw = viewModel.fwVersion.value ?: ""
        if (currentFw.isEmpty()) {
            Toast.makeText(requireContext(), getString(R.string.fw_version_unknown), Toast.LENGTH_SHORT).show()
            return
        }
        binding.progressDownload.visibility = View.GONE
        binding.tvDownloadProgress.visibility = View.GONE
        viewModel.checkFirmwareUpdate(currentFw) { result ->
            activity?.runOnUiThread {
                if (result.hasUpdate && result.asset != null) {
                    val base = getString(
                        R.string.update_fw_confirm, result.latestVersion, currentFw
                    )
                    AlertDialog.Builder(requireContext())
                        .setTitle(getString(R.string.update_available))
                        .setMessage(appendNotes(base, result.asset!!))
                        .setPositiveButton(getString(R.string.cancel)) { _, _ -> }
                        .setNegativeButton(getString(R.string.update_upgrade_btn)) { _, _ ->
                            confirmOtaGate(result.asset!!)
                        }
                        .show()
                } else if (result.failure != null || result.error != null) {
                    // 同上: 固件检查失败也要说清原因, 不能混进"已是最新"；
                    // B2b：原始原因只进开发者模式；B2c：原始信息只由 NetText.devDetailOf 提供
                    val detail = result.failure?.let { NetText.devDetailOf(it) } ?: result.error
                    Toast.makeText(
                        requireContext(),
                        updateFailureText(detail),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(requireContext(), getString(R.string.already_latest), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * OTA 前置门禁 (与固件的 `pct >= 50` 对齐):
     *   未连接 → 提示连接; 未收到过 0x25 → 先发 0x22 等 1s 再判定; 电量 < 50% → 拒绝。
     * 通过后再进入下载与传输。
     */
    private fun confirmOtaGate(asset: UpdateChecker.AssetInfo) {
        if (!isDeviceConnected()) {
            Toast.makeText(requireContext(), getString(R.string.update_need_connect_fw), Toast.LENGTH_LONG).show()
            return
        }
        val known = viewModel.batteryPercentage.value
        if (known == null) {
            Toast.makeText(requireContext(), getString(R.string.battery_querying), Toast.LENGTH_SHORT).show()
            viewModel.requestBattery()
            waitingBatteryJob?.cancel()
            waitingBatteryJob = downloadScope.launch {
                kotlinx.coroutines.delay(BATTERY_WAIT_MS)
                if (!isAdded) return@launch
                val pct = viewModel.batteryPercentage.value
                if (pct == null || pct < OTA_MIN_BATTERY_PERCENT) {
                    Toast.makeText(
                        requireContext(), getString(R.string.update_need_battery_fw, OTA_MIN_BATTERY_PERCENT), Toast.LENGTH_LONG
                    ).show()
                } else {
                    downloadAndOta(asset)
                }
            }
            return
        }
        if (known < OTA_MIN_BATTERY_PERCENT) {
            Toast.makeText(requireContext(), getString(R.string.update_need_battery_fw, OTA_MIN_BATTERY_PERCENT), Toast.LENGTH_LONG).show()
            return
        }
        downloadAndOta(asset)
    }

    /** 更新对话框正文：服务器给的**变更说明正文**（`notes`）直接显示，不必让人去开浏览器 */
    private fun updateMessage(asset: UpdateChecker.AssetInfo, latest: String, current: String): String =
        appendNotes(getString(R.string.update_confirm, latest, current), asset)

    /**
     * 更新对话框正文。
     *
     * B2b：服务器 `notes` 是不可控原文（可能含内部工单/技术说明），普通模式**不展示**；
     * 开发者模式才追加，便于核对"这次更新到底改了什么"。
     */
    private fun appendNotes(base: String, asset: UpdateChecker.AssetInfo): String =
        if (!DeveloperMode.isEnabled() || asset.notes.isBlank()) {
            base
        } else {
            getString(R.string.update_notes_fmt, base, asset.notes.trim())
        }

    /**
     * 更新失败提示：普通模式固定结论；开发者模式把原始异常/HTTP 状态放在方括号里。
     * 原有 `%1$s` 占位符已从资源里删掉，调用方统一走这里，避免再漏出技术文本。
     */
    private fun updateFailureText(detail: String?): String {
        val base = getString(R.string.update_check_failed)
        return if (DeveloperMode.isEnabled() && !detail.isNullOrBlank()) "$base [$detail]" else base
    }

    private fun downloadAndInstall(asset: UpdateChecker.AssetInfo) {
        binding.progressDownload.visibility = View.VISIBLE
        binding.tvDownloadProgress.visibility = View.VISIBLE
        downloadScope.launch {
            val result = UpdateChecker.downloadAsset(requireContext(), asset) { progress ->
                activity?.runOnUiThread {
                    binding.progressDownload.progress = progress
                    binding.tvDownloadProgress.text = getString(R.string.update_downloading, progress)
                }
            }
            binding.progressDownload.visibility = View.GONE
            binding.tvDownloadProgress.visibility = View.GONE
            val file = result.file
            if (file != null) {
                UpdateChecker.installApk(requireContext(), file)
            } else if (result.hashMismatch) {
                // 校验不过 = 包在传输/存储途中被改过：文件已删，必须给一句专门的话（不能混进"下载失败"）
                Toast.makeText(requireContext(), getString(R.string.update_hash_failed), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(
                    requireContext(),
                    downloadFailureText(result.error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadAndOta(asset: UpdateChecker.AssetInfo) {
        binding.progressDownload.visibility = View.VISIBLE
        binding.tvDownloadProgress.visibility = View.VISIBLE
        downloadScope.launch {
            val result = UpdateChecker.downloadAsset(requireContext(), asset) { progress ->
                activity?.runOnUiThread {
                    binding.progressDownload.progress = progress
                    binding.tvDownloadProgress.text = getString(R.string.update_downloading, progress)
                }
            }
            binding.progressDownload.visibility = View.GONE
            binding.tvDownloadProgress.visibility = View.GONE
            val file = result.file
            if (file == null && result.hashMismatch) {
                // 下载后校验不过：文件已删，必须给一句专门的话（不能落进通用失败里）
                Toast.makeText(requireContext(), getString(R.string.update_hash_failed_fw), Toast.LENGTH_LONG).show()
                return@launch
            }
            if (file != null) {
                val app = requireActivity().application as CUSO4Application

                /* OTA 必须传**镜像**, 不能传 .hex 文本:
                 * 固件 OTA_InstallStaged() 是把收到的字节原样写进内部 CodeFlash 的,
                 * 传 523KB 的 ASCII HEX 会装出一个无法启动的镜像。这里先解析成镜像再传,
                 * 顺带把传输量降到约 1/2.8, 也让固件侧 fw_size 上限判据真正成立。 */
                val image = when (val parsed = IntelHex.parseFile(file)) {
                    is IntelHex.Result.Fail -> {
                        Toast.makeText(
                            requireContext(),
                            if (DeveloperMode.isEnabled()) {
                                getString(R.string.ota_hex_parse_failed) + " [${parsed.reason}]"
                            } else {
                                getString(R.string.ota_hex_parse_failed)
                            },
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }

                    is IntelHex.Result.Ok -> parsed
                }
                val binFile = java.io.File(file.parentFile, file.nameWithoutExtension + ".bin")
                binFile.writeBytes(image.image.bytes)
                app.bleClient.log(
                    "OTA: HEX ${file.length() / 1024}KB → 镜像 ${image.image.size / 1024}KB" +
                            " (基址 0x%08X, %d 条数据记录)".format(image.image.baseAddress, image.recordCount)
                )

                val version = asset.version.split(".").map { it.toIntOrNull() ?: 0 }
                val verShort = if (version.size >= 2) {
                    ((version[0] shl 8) or version[1]).toShort()
                } else {
                    0x0100.toShort()
                }
                app.fileTransferManager.startOtaTransfer(binFile.absolutePath, verShort)
                Toast.makeText(requireContext(), getString(R.string.fw_update_starting), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    requireContext(),
                    downloadFailureText(result.error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** 下载失败：普通模式固定结论；开发者模式追加原始错误 */
    private fun downloadFailureText(detail: String?): String {
        val base = getString(R.string.update_download_failed)
        return if (DeveloperMode.isEnabled() && !detail.isNullOrBlank()) "$base [$detail]" else base
    }

    private fun isDeviceConnected(): Boolean {
        val app = requireActivity().application as CUSO4Application
        return app.bleClient.isConnected()
    }

    private fun showNotConnected() {
        Toast.makeText(requireContext(), getString(R.string.not_connected_msg), Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        glassesCardBinder = null
        super.onDestroyView()
        downloadScope.cancel()
        _binding = null
    }
}
