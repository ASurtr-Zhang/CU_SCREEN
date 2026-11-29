package com.asurtr.cuso4__v1.net

/**
 * **被控端本地复核**（`DESIGN_账号与组管理_V1.md` §9.6①）：服务器每次 `/cmd` 都会校验
 * "请求者是本组控制者 + SN 在组内 + `allow_mask` 允许"，这里做**第二道**——
 * 指令真的落到这台手机上、准备动手之前，再看一眼本地那份"我在组里的状态"。
 *
 * 为什么还要本地一份：`allow_mask` 是机主随时可以收窄的（§7.2）。收窄之后，
 * 服务器**下一次**下发就会拒；但如果本机自己不复核，收窄与生效之间那条在途指令
 * 仍会被执行 —— 用户按下的"禁止"应该立刻算数。
 *
 * ## 数据源（唯一）
 *
 * `/group/mine` **成功**时由 [com.asurtr.cuso4__v1.viewmodel.GroupViewModel.applyState]
 * 落盘的一份快照：`"sn:mask,sn:mask"`，只含 `mine == true`（本机自己的设备）。
 * 执行器只读这份，不去解析完整的组缓存 JSON（那是界面的事）。
 *
 * ## 快照缺失时怎么办：**放行**
 *
 * 没这份快照（刚装、刚换账号、`/group/mine` 从没成功过）时**不拦**：
 * 服务器已经按同一份规则校验过了，本地这份只是二次确认；拿"不知道"当"禁止"
 * 会把正常流程挡死（模糊逻辑）。这条口径写在这里，免得以后有人"顺手"改成拦。
 */
object GroupAllow {

    /** 执行前复核的三种结论 */
    enum class Verdict {
        /** 允许执行 */
        ALLOW,

        /** 本机已不在组里（该 SN 不在快照中） */
        NOT_IN_GROUP,

        /** 在组里，但机主收窄了权限、不允许这个 kind */
        MASK_DENIED
    }

    /** `.cu` 云中转的全局上限（服务器口径 32MB；超过直接本地拒，省一次上传） */
    const val CU_MAX_BYTES: Long = 32L * 1024 * 1024

    /** 把 `/group/mine` 的成员表压成 `"sn:mask,…"`（只取本机自己的设备） */
    fun encode(members: List<GroupApi.Member>): String =
        members.filter { it.mine }
            .joinToString(",") { "${it.sn}:${it.allowMask}" }

    /** 快照里这台 SN 的掩码；没有 ⇒ null（= 本机不在该组） */
    fun maskOf(raw: String?, sn: Long): Int? {
        if (raw.isNullOrBlank()) return null
        for (part in raw.split(',')) {
            val kv = part.split(':')
            if (kv.size != 2) continue
            val key = kv[0].trim().toLongOrNull() ?: continue
            if (key == sn) return kv[1].trim().toIntOrNull()
        }
        return null
    }

    /**
     * 执行前复核。
     *
     * @param raw 快照（[encode] 的产物）；null/空 = 没有快照 ⇒ [Verdict.ALLOW]（见类注释）
     */
    fun decide(raw: String?, sn: Long, kind: Int): Verdict {
        if (raw.isNullOrBlank()) return Verdict.ALLOW
        val mask = maskOf(raw, sn) ?: return Verdict.NOT_IN_GROUP
        val bit = GroupApi.Permission.bitOf(kind)
        return if (mask and bit != 0) Verdict.ALLOW else Verdict.MASK_DENIED
    }

    /** `.cu` 体积预判结论 */
    sealed class CuSize {
        /** 可以发 */
        object Ok : CuSize()

        /** 超过 `.cu` 全局上限（32MB） */
        data class OverGlobalCap(val capBytes: Long) : CuSize()

        /** 超过目标设备用户区（7MB / 31MB） */
        data class OverDeviceCap(val capBytes: Long) : CuSize()
    }

    /**
     * `.cu` 体积预判（上传**之前**判，判完才决定要不要花流量）。
     *
     * @param deviceCaps 目标设备的用户区字节数；服务器没给（未知）时传 null —— 未知就**不拦**，
     *   由服务器在 `/cmd` 时按真实容量回 `4010`（[ApiCode.EXEC_BLOB_TOO_BIG]），
     *   本地的判据只在"确实知道容量"时才成立。
     */
    fun cuSizeCheck(fileBytes: Long, deviceCaps: List<Long?>, globalCapBytes: Long = CU_MAX_BYTES): CuSize {
        if (fileBytes <= 0L) return CuSize.Ok
        if (fileBytes > globalCapBytes) return CuSize.OverGlobalCap(globalCapBytes)
        val smallest = deviceCaps.filterNotNull().minOrNull() ?: return CuSize.Ok
        return if (fileBytes > smallest) CuSize.OverDeviceCap(smallest) else CuSize.Ok
    }
}
