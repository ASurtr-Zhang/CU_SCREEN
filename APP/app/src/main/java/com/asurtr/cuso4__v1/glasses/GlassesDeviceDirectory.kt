package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.ui.device.PairedState

/** 眼镜列表上的一台设备（编号 + 短名 + S1~S6）。 */
data class GlassesDeviceRow(
    val index: Int,
    val mac: String,
    val name: String,
    val label: String,
    val state: PairedState,
    val connected: Boolean,
)

/** 一页设备（`pageIndex` 从 0 开始；显示文案由构建器 +1）。 */
data class GlassesDevicePage(
    val pageIndex: Int,
    val pageCount: Int,
    val total: Int,
    val rows: List<GlassesDeviceRow>,
)

/**
 * 设备编号/分页（V2 §2.2 C11 / §5.4–§5.5）。
 *
 * **输入只来自 [GlassesDeviceSummary]**（由 `DeviceViewModel` 写入的只读镜像）：
 *  · 编号 = 最近使用序（与手机设备页一致）；
 *  · 状态 = `DeviceStates.resolve` 的 S1~S6，不在这里重算；
 *  · 短名 = [GlassesViewCodec.deviceLabel]（普通模式 `CUSO4_0042`，开发者模式完整名）。
 *
 * 本类不做蓝牙/配对/连接动作；眼镜永不发起连接（REQ §15）。
 */
class GlassesDeviceDirectory {

    fun rows(summary: GlassesDeviceSummary, devMode: Boolean = false): List<GlassesDeviceRow> =
        summary.rows.map { row ->
            GlassesDeviceRow(
                index = row.index,
                mac = row.mac,
                name = row.name,
                label = GlassesViewCodec.deviceLabel(row.name, devMode),
                state = row.state,
                connected = row.connected,
            )
        }

    /** 全览页：每台 2 行（名字 + 状态/电量），因此 [PAGE_SIZE] 台/页。 */
    fun page(
        rows: List<GlassesDeviceRow>,
        page: Int,
        pageSize: Int = PAGE_SIZE,
    ): GlassesDevicePage {
        require(pageSize > 0) { "pageSize 必须 > 0" }
        val pageCount = maxOf(1, (rows.size + pageSize - 1) / pageSize)
        val pageIndex = page.coerceIn(0, pageCount - 1)
        val from = pageIndex * pageSize
        val to = minOf(from + pageSize, rows.size)
        return GlassesDevicePage(
            pageIndex = pageIndex,
            pageCount = pageCount,
            total = rows.size,
            rows = if (from >= to) emptyList() else rows.subList(from, to),
        )
    }

    /** 当前连接设备在列表里的 0 基下标；不在列表返回 -1。 */
    fun currentIndex(rows: List<GlassesDeviceRow>): Int =
        rows.indexOfFirst { it.connected }

    /** 高亮下标钳位（空列表 = 0；P1 只用于显示）。 */
    fun clampHighlight(rows: List<GlassesDeviceRow>, highlight: Int): Int =
        if (rows.isEmpty()) 0 else highlight.coerceIn(0, rows.size - 1)

    companion object {
        /** 全览每页台数（8 行 / 每台 2 行）。 */
        const val PAGE_SIZE = 4

        /** 切换屏单页最多显示台数（每台 1 行）。 */
        const val SWITCH_ROWS = 8
    }
}
