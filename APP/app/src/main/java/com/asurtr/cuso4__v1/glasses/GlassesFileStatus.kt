package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R

/**
 * 状态屏“文件状态”**四态**（Home 改造：单一动态状态行）。
 *
 * 只做“既有事实 → 四态”的**纯映射**，不新造事实源：
 *  · [GENERATING]    ← `GenerationController.state.running`（任意 owner，经 [GlassesStatusAggregator] 只读观察）；
 *  · [GENERATED]     ← `CUSO4Application.newestGenerated()` / `GenerationController.result.success`
 *                     （经 [GlassesLatestCuTracker] 收口：成功且文件存在、大小 > 0）；
 *  · [SENT]          ← `FileTransferManager.transferState == COMPLETED` 且 `dataMode == NORMAL`
 *                     （既有 `.cu` 发送路径；固件 OTA 完成不算“已发送”）；
 *  · [NOT_GENERATED] ← 以上都没有文件。
 *
 * 优先级固定：**生成中 > 已发送（有文件）> 已生成 > 未生成**。
 * 状态屏同一时间只渲染其中一条（`GlassesScreenContent.status`），不发多条。
 */
enum class GlassesFileStatus(val id: String, @StringRes val textRes: Int) {

    /** 没有任何可用的最新 `.cu`。 */
    NOT_GENERATED("not_generated", R.string.glasses_file_status_none),

    /** `GenerationController` 正在跑（手机队列或眼镜单张，任意 owner）。 */
    GENERATING("generating", R.string.glasses_file_status_generating),

    /** 有最新 `.cu`（成功生成、文件有效），但还没有成功发送过。 */
    GENERATED("generated", R.string.glasses_file_status_generated),

    /** 最近一次 `.cu` 分发成功（既有发送路径 COMPLETED），且之后没有新的生成。 */
    SENT("sent", R.string.glasses_file_status_sent);

    companion object {

        /**
         * 四态判定（纯函数，单测直接断言）。
         *
         * @param generating `GenerationController` 正在跑（任意 owner）
         * @param generated 有最新 `.cu`（成功生成且文件有效）
         * @param sent 最近一次 `.cu` 分发成功（既有发送路径 COMPLETED，非 OTA）
         *
         * 口径：
         *  · 生成中**优先于**已生成/已发送（新文件正在生成，旧结论不再代表现状）；
         *  · 没有文件 ⇒ 未生成：即使进程内曾发送成功，文件被清掉后也不再冒充“已发送”；
         *  · 有文件且最近一次发送成功 ⇒ 已发送；否则 ⇒ 已生成。
         */
        fun resolve(generating: Boolean, generated: Boolean, sent: Boolean): GlassesFileStatus = when {
            generating -> GENERATING
            !generated -> NOT_GENERATED
            sent -> SENT
            else -> GENERATED
        }

        /** 从聚合快照取四态（只读派生，不改变 facts）。 */
        fun of(facts: GlassesFacts): GlassesFileStatus =
            resolve(facts.generating, facts.generated, facts.sent)

        /**
         * debug 验收用 id → 四态；`auto`/`real`/未识别返回 null（= 清除覆盖，回到真实事实）。
         *
         * 只被 `MainActivity` 的 debug extra 使用（正式路径不会调用）。
         */
        fun fromId(raw: String?): GlassesFileStatus? = when (raw?.trim()?.lowercase()) {
            "none", "not_generated" -> NOT_GENERATED
            "generating" -> GENERATING
            "generated" -> GENERATED
            "sent" -> SENT
            else -> null
        }
    }
}
