package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ui.device.DeviceStates

/**
 * 6 屏内容的**纯构建器**（V2 §5.3–§5.8）。
 *
 * 只做“事实 → 12 个文本槽”的映射，不解析资源、不碰 Android：
 *  · 所有用户可见文案一律引用 `R.string.*`（zh/en 成对，≤20 字，无技术词）；
 *  · 设备状态文案复用 `DeviceStates.subtitleRes`（S1~S6 的唯一判定源）；
 *  · 行数恒为 8；缺省态输出空串（不隐藏节点）。
 *
 * Home 改造（本批）：
 *  · 状态屏按**元素分区**排版（`【设备】/【文件状态】/【队列】` 三个分区标题，
 *    每块内容贴在标题之下，视觉上成块而不是连续行）；
 *  · 删掉静态“已生成 / 已发送 / 最近文件 N 秒”三行，改为**单一文件状态行**
 *    （[GlassesFileStatus] 四态之一，同一时间只渲染一条）。
 *
 * 数据只读：入参都是 `GlassesFacts` / `GlassesDeviceSummary` / `GlassesPrefsSnapshot` 快照，
 * 本对象不持有任何状态，也不写任何 LiveData。
 *
 * AI 键已被 Rokid AI App 占用（单击拍照 / 双击退出），眼镜输入只有语音：
 * **不再渲染任何“按一下/两下”提示**。footer 节点仍保留在 13 节点树里，但一律发空串；
 * 提示页标题下的 subtitle 也留空，作为标题与正文之间的视觉分割。
 */
object GlassesScreenContent {

    fun build(
        screen: GlassesScreen,
        facts: GlassesFacts,
        summary: GlassesDeviceSummary,
        prefs: GlassesPrefsSnapshot,
        notice: GlassesText? = null,
        devMode: Boolean = false,
        shotCount: Int = 0,
        lastShotIndex: Int = 0,
        directory: GlassesDeviceDirectory = GlassesDeviceDirectory(),
    ): GlassesUiState {
        val rows = directory.rows(summary, devMode)
        return when (screen) {
            GlassesScreen.Status -> status(facts, summary, rows, prefs, notice, devMode)
            is GlassesScreen.Devices -> devices(screen, facts, rows, notice)
            is GlassesScreen.Switch -> switchScreen(screen, rows, notice)
            GlassesScreen.Camera -> camera(facts, prefs, notice, shotCount, lastShotIndex)
            is GlassesScreen.Notice -> noticeScreen(screen.text, notice)
            GlassesScreen.NoDevice -> noDevice(summary, rows, devMode)
            // 屏 7：熄屏页（附录 F）——纯黑：12 个文本节点**全部为空串**
            GlassesScreen.Sleep -> sleep()
        }
    }

    // ── 屏 7：熄屏 ─────────────────────────────────────────────────────────

    /**
     * 熄屏页：不留任何文字（纯黑）。
     *
     * 节点数仍是 13（根 + 12 文本），只是文本为空：`customViewUpdate` 会把旧内容清空，
     * 微 OLED 上黑像素不发光 ⇒ 视觉上是“关屏”。
     */
    private fun sleep(): GlassesUiState = GlassesUiState(
        screen = GlassesScreen.Sleep,
        title = GlassesText(0),
        subtitle = null,
        banner = null,
        lines = List(GlassesUiState.LINE_COUNT) { null },
        footer = GlassesText(0),
    )

    // ── 屏 1：状态（Home：分区标题 + 单一文件状态行）────────────────────────

    /**
     * 状态屏（Home 改造）。
     *
     * 布局口径：13 节点不变，8 行正文**按元素分区**（不再是“一行行换行”的列表）：
     *
     * ```
     * 【设备】       ← 分区标题（line1）
     * 已连接 · 电量 87%
     * 播放中
     * 亮度 60% · 温度 41.2°C
     * 【文件状态】   ← 分区标题（line5）
     * 已发送至CUSO4设备   ← 四态之一，**同一时间只有这一条**
     * 【队列】       ← 分区标题（line7）
     * 队列 2 项 · 模式 单张
     * ```
     *
     * 已删（Home 改造）：静态“已生成”“已发送”“最近文件 N 秒”三行。
     * 文件状态只由 [GlassesFileStatus]（[GlassesFacts.fileStatus]）派生，来源仍是既有事实源。
     */
    private fun status(
        facts: GlassesFacts,
        summary: GlassesDeviceSummary,
        rows: List<GlassesDeviceRow>,
        prefs: GlassesPrefsSnapshot,
        notice: GlassesText?,
        devMode: Boolean,
    ): GlassesUiState {
        val current = summary.currentRow()
        val currentRow = current?.let { mirrored -> rows.firstOrNull { it.mac == mirrored.mac } }
        val label = currentRow?.label
            ?: GlassesViewCodec.deviceLabel(summary.currentName ?: facts.deviceName, devMode)

        val subtitle = when {
            !facts.connected -> null
            currentRow != null -> GlassesText.of(
                R.string.glasses_subtitle_status,
                currentRow.label,
                currentRow.index,
            )
            else -> GlassesText.of(R.string.glasses_subtitle_current_device, label)
        }

        val battery = facts.batteryPercent
        val connectedLine = when {
            !facts.connected -> GlassesText.of(R.string.glasses_line_not_connected)
            battery != null -> GlassesText.of(R.string.glasses_line_conn_battery, battery)
            else -> GlassesText.of(R.string.device_state_s3_connected)
        }

        val playLine = when (facts.playState) {
            GlassesPlayState.PLAYING -> GlassesText.of(R.string.glasses_state_playing)
            GlassesPlayState.PAUSED -> GlassesText.of(R.string.glasses_state_paused)
            GlassesPlayState.IDLE -> GlassesText.of(R.string.glasses_state_standby)
            GlassesPlayState.UNKNOWN -> GlassesText.of(R.string.glasses_state_unknown)
        }

        // 环境行：有温度 ⇒ “亮度 · 温度”合一行；无温度 ⇒ 只显示亮度（不再单独占一条）。
        val temperature = facts.temperatureC
        val environmentLine = if (temperature == null) {
            GlassesText.of(R.string.glasses_line_brightness, facts.brightnessPercent)
        } else {
            GlassesText.of(
                R.string.glasses_line_brightness_temp,
                facts.brightnessPercent,
                temperature,
            )
        }

        // P3c：删除“间隔 N 秒”行；队列行只保留张数与模式（两种模式同一口径）。
        val modeText = GlassesText.of(
            if (prefs.mode == GlassesCaptureMode.SINGLE) R.string.glasses_mode_single
            else R.string.glasses_mode_multi
        )
        val queueLine = GlassesText.of(
            R.string.glasses_line_queue_mode,
            facts.queueSize,
            modeText,
        )

        return GlassesUiState(
            screen = GlassesScreen.Status,
            title = GlassesText.of(R.string.glasses_title_status),
            subtitle = subtitle,
            banner = notice,
            lines = listOf(
                GlassesText.of(R.string.glasses_section_device),
                connectedLine,
                playLine,
                environmentLine,
                GlassesText.of(R.string.glasses_section_file),
                GlassesText.of(facts.fileStatus.textRes),
                GlassesText.of(R.string.glasses_section_queue),
                queueLine,
            ),
            footer = GlassesText(0),
        )
    }

    // ── 屏 2：全览列表 ─────────────────────────────────────────────────────

    private fun devices(
        screen: GlassesScreen.Devices,
        facts: GlassesFacts,
        rows: List<GlassesDeviceRow>,
        notice: GlassesText?,
    ): GlassesUiState {
        val page = GlassesDeviceDirectory().page(rows, screen.normalizedPage())
        val lines = MutableList<GlassesText?>(GlassesUiState.LINE_COUNT) { null }
        var slot = 0
        for (row in page.rows) {
            if (slot >= lines.size) break
            lines[slot++] = GlassesText.of(R.string.glasses_line_device, row.index, row.label)
            if (slot >= lines.size) break
            lines[slot++] = deviceStateLine(row, facts)
        }
        if (rows.isEmpty()) {
            lines[0] = GlassesText.of(R.string.glasses_line_no_paired)
        }
        return GlassesUiState(
            screen = screen,
            title = GlassesText.of(R.string.glasses_title_devices),
            subtitle = GlassesText.of(
                R.string.glasses_line_page,
                page.pageIndex + 1,
                page.pageCount,
                page.total,
            ),
            banner = notice,
            lines = lines,
            footer = GlassesText(0),
        )
    }

    /** 一行状态：连接中的那台才带电量（非连接设备不显示电量，V2 §5.4）。 */
    private fun deviceStateLine(row: GlassesDeviceRow, facts: GlassesFacts): GlassesText {
        val state = GlassesText.of(DeviceStates.subtitleRes(row.state))
        return if (row.connected && facts.connected && facts.batteryPercent != null) {
            GlassesText.of(R.string.glasses_line_device_battery, state, facts.batteryPercent)
        } else {
            state
        }
    }

    // ── 屏 3：切换设备 ─────────────────────────────────────────────────────

    private fun switchScreen(
        screen: GlassesScreen.Switch,
        rows: List<GlassesDeviceRow>,
        notice: GlassesText?,
    ): GlassesUiState {
        val shown = rows.take(GlassesDeviceDirectory.SWITCH_ROWS)
        val highlight = if (shown.isEmpty()) {
            0
        } else {
            screen.normalizedHighlight().coerceIn(0, shown.size - 1)
        }
        val lines = MutableList<GlassesText?>(GlassesUiState.LINE_COUNT) { null }
        shown.forEachIndexed { index, row ->
            lines[index] = if (index == highlight) {
                GlassesText.of(R.string.glasses_line_device_selected, row.index, row.label)
            } else {
                GlassesText.of(R.string.glasses_line_device, row.index, row.label)
            }
        }
        if (rows.isEmpty()) lines[0] = GlassesText.of(R.string.glasses_line_no_paired)

        val subtitle = if (shown.isEmpty()) {
            null
        } else {
            GlassesText.of(
                R.string.glasses_subtitle_current_pos,
                highlight + 1,
                shown.size,
                shown[highlight].label,
            )
        }
        return GlassesUiState(
            screen = screen,
            title = GlassesText.of(R.string.glasses_title_switch),
            subtitle = subtitle,
            banner = notice,
            lines = lines,
            footer = GlassesText(0),
        )
    }

    // ── 屏 4：拍照 ─────────────────────────────────────────────────────────

    private fun camera(
        facts: GlassesFacts,
        prefs: GlassesPrefsSnapshot,
        notice: GlassesText?,
        shotCount: Int,
        lastShotIndex: Int,
    ): GlassesUiState {
        // P3e：拍照屏必须明确显示当前模式（“单张模式/多张模式”）。
        val subtitle = when (prefs.mode) {
            GlassesCaptureMode.SINGLE -> GlassesText.of(R.string.glasses_mode_label_single)
            GlassesCaptureMode.MULTI -> GlassesText.of(R.string.glasses_mode_label_multi)
        }
        val lastShotLine = if (lastShotIndex > 0) {
            GlassesText.of(R.string.glasses_line_shot, lastShotIndex)
        } else {
            GlassesText.of(R.string.glasses_line_no_shot)
        }
        // Home 改造：拍照屏也只保留一条文件状态行（与状态屏同一四态、同一文案），
        // 原“生成中 %/发送中 %/未发送”两行合并；line3 留空做分区间距。
        val fileLine = GlassesText.of(facts.fileStatus.textRes)
        // P3c：多张不再显示“拍照间隔 N 秒”，改为显示 autoGen 结论（拍完自动生成/只入队）；
        // 单张保留“单张常亮”（这是播放停留，不是间隔）。
        val modeLine = when (prefs.mode) {
            GlassesCaptureMode.SINGLE -> GlassesText.of(R.string.glasses_line_single_hold)
            GlassesCaptureMode.MULTI -> GlassesText.of(
                if (prefs.autoGen) R.string.glasses_line_auto_gen_on
                else R.string.glasses_line_auto_gen_off
            )
        }
        // P3e：多张模式保留“队列 N 项/还可拍 M 张/已满”；单张模式不碰图片队列，
        // 改显示“最近照片”信息（队列行在单张模式下没有意义）。
        val statusLine = when (prefs.mode) {
            GlassesCaptureMode.SINGLE -> GlassesText.of(
                if (lastShotIndex > 0) R.string.glasses_line_recent_photo
                else R.string.glasses_line_recent_photo_none
            )

            GlassesCaptureMode.MULTI -> queueLine(facts)
        }
        return GlassesUiState(
            screen = GlassesScreen.Camera,
            title = GlassesText.of(R.string.glasses_title_camera),
            subtitle = subtitle,
            banner = notice,
            lines = listOf(
                lastShotLine,
                fileLine,
                null,
                GlassesText.of(R.string.glasses_line_shot_count, shotCount),
                modeLine,
                null,
                null,
                statusLine,
            ),
            footer = GlassesText(0),
        )
    }

    /**
     * 队列行（P2）：非空时显示“队列 N 项 · 还可拍 M 张”；满/有其它素材时给结论。
     *
     * 只读 [GlassesFacts] 快照；真正的入队校验仍在 `ImageQueueViewModel.appendGlassesPhoto`。
     */
    private fun queueLine(facts: GlassesFacts): GlassesText = when {
        facts.queueBlocked -> GlassesText.of(R.string.glasses_line_queue_blocked)
        facts.queueCapacity <= 0 -> GlassesText.of(R.string.glasses_line_queue, facts.queueSize)
        facts.queueSize >= facts.queueCapacity -> GlassesText.of(R.string.glasses_line_queue_full)
        else -> GlassesText.of(
            R.string.glasses_line_queue_can_shoot,
            facts.queueSize,
            (facts.queueCapacity - facts.queueSize).coerceAtLeast(0),
        )
    }

    // ── 屏 5：提示 ─────────────────────────────────────────────────────────

    private fun noticeScreen(
        text: GlassesText,
        lastNotice: GlassesText?,
    ): GlassesUiState {
        val body = if (text.res != 0) text else lastNotice ?: GlassesText.of(R.string.glasses_line_no_notice)
        return GlassesUiState(
            screen = GlassesScreen.Notice(body),
            title = GlassesText.of(R.string.glasses_title_notice),
            // “请留意”已删；subtitle 节点保留为空行，在“提示”标题与正文之间做视觉分割。
            subtitle = null,
            banner = body,
            lines = List(GlassesUiState.LINE_COUNT) { null },
            footer = GlassesText(0),
        )
    }

    // ── 屏 6：未连接 ───────────────────────────────────────────────────────

    private fun noDevice(
        summary: GlassesDeviceSummary,
        rows: List<GlassesDeviceRow>,
        devMode: Boolean,
    ): GlassesUiState {
        val recent = summary.mostRecentRow()?.let { record ->
            rows.firstOrNull { it.mac == record.mac }?.label
                ?: GlassesViewCodec.deviceLabel(record.name, devMode)
        }
        return GlassesUiState(
            screen = GlassesScreen.NoDevice,
            title = GlassesText.of(R.string.glasses_title_no_device),
            subtitle = GlassesText.of(R.string.glasses_subtitle_no_device),
            banner = null,
            lines = listOf(
                GlassesText.of(R.string.glasses_line_pair_count, summary.total),
                recent?.let { GlassesText.of(R.string.glasses_line_last_device, it) },
                GlassesText.of(R.string.glasses_line_go_device),
                null, null, null, null, null,
            ),
            footer = GlassesText(0),
        )
    }
}
