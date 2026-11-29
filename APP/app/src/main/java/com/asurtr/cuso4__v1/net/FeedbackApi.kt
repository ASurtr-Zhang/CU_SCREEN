package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 帮助与反馈（P5）的接口薄壳 —— `POST /feedback`。
 *
 * ## 隐私三铁律（`DESIGN_服务器端需求_V1.md` §10.1，**写死在实现里**）
 *
 *  1. **只有用户点「提交」才发送** —— 本文件里没有任何自动/定时/后台调用点。
 *     [submit] 只在 `FeedbackActivity` 的预览对话框里"发送"按钮被点下时调用一次；
 *     没有埋点、没有崩溃自动上报、没有"顺手带上日志"的默认值。
 *  2. **发送前必须把"将要发送的完整内容"摊给用户看** —— 页面用
 *     [FeedbackPayload.toJson]`.toString(2)` 原样展示**同一份**载荷（同一个 payload 对象
 *     既用于预览也用于提交，不重新采集），用户可取消。
 *  3. **脱敏在打包前做** —— [FeedbackPayload] 里的 `deviceJson` / `diagJson` / `log` 必须
 *     由 `util/Diagnostics`（内部一律走 `Redact.all`）产出；本类不再做二次加工，
 *     也**不做**去敏化的兜底（在薄壳里静默改写 = 用户看到的预览与真正发出去的不一致）。
 *
 * ## 字段名严格对齐服务器实现（逐行核对过服务器 PHP）
 *
 * ```jsonc
 * {
 *   "category": "bug" | "suggestion" | "other",   // 只允许这三个字符串
 *   "text": "…",                                   // 必填，≤ 8000 字符
 *   "contact": "…",                                // 可选
 *   "app_ver": "4.11.5", "locale": "zh_CN",        // 服务器会存（各 ≤16 字符）
 *   "include_device": 0|1, "include_logs": 0|1, "include_diagnostics": 0|1,
 *   "sns": [12345678],                             // include_device=1 时的设备 SN（≤16 个）
 *   "diag": { … },                                 // include_diagnostics=1 时的诊断
 *   "log_text": "…"                                // include_logs=1 时的日志文本（≤ 1MB）
 * }
 * → { "code": 0, "ticket": "FB20260926-000123", "retain_days": 180 }
 * ```
 *
 * ⚠ **字段名以服务器实现为准**（`app/lib/AppApi/Feedback.php` 逐行核对）：
 *   勾选框是 `include_*`（不是 `with_*`）、日志是 `log_text`（不是 `log`）、
 *   设备身份是顶层 `sns` 数组（**不是** `device` 对象）。
 *   曾经这里的三个键名全写错 ⇒ 用户勾了"附带日志/诊断/设备信息"，服务器**一个都不认**，
 *   静默丢弃（界面照样显示"已提交"）。改字段名时务必同时看服务器那份代码。
 * 服务端上限：`text` ≤ 8000 / `diag` ≤ 256KB / `log_text` ≤ 1MB / 总量 ≤ 1.5MB，超限回 `1004`。
 *
 * ## 为什么不需要的块**整个键都不发**（而不是发 `null`）
 *
 *  1. 服务器把"未勾选的块"当"用户没同意上传"看：键存在但为 `null` 与键不存在在
 *     审计/客服后台里读起来是一样的，但**少一个键就少一次"这个字段到底是什么"的追问**；
 *  2. 铁律 3 的字面要求是"用户取消勾选的内容**一个字节都不发**" —— 不写键是这句话
 *     最直白的实现（也顺手省掉每块约 20 字节的信封开销）；
 *  3. 唯一的例外是 `log_text`：勾了"附带运行日志"却恰好没有日志时，发 `"log_text": ""`
 *     而不是省略 —— 让服务器能区分"用户没勾"和"用户勾了但这次没内容"。
 */
object FeedbackApi {

    /** 反馈分类（服务器**只认**这三个字符串，发别的回 `1004`） */
    enum class Category(val wire: String) {
        BUG("bug"),
        SUGGESTION("suggestion"),
        OTHER("other")
    }

    /** 正文上限（服务器同值：8000 **字符**，不是字节） */
    const val MAX_TEXT_CHARS = 8000

    /**
     * 一次反馈的**完整**载荷（预览与提交用的是同一个对象，不重新采集）。
     *
     * @param text 正文（原样发送；只在判空时 `trim`，绝不替用户裁剪正文）
     * @param contact 可选联系方式（邮箱/其它；原样发送，服务器负责保存）
     * @param withLog / @param withDiag / @param withDevice 三个勾选框（不勾 = 对应块一个字节都不发）
     * @param appVer 本机 `versionName`（服务器存进工单，便于按版本筛问题）
     * @param locale 本机语言标签（如 `zh_CN`；服务器各截 16 字符）
     * @param sns `withDevice=true` 时上报的设备 SN（**服务器读顶层 `sns` 数组**，最多 16 个）
     * @param diagJson [Diagnostics.diagJson] 的产物；`withDiag=false` 时应为 null
     * @param log [Diagnostics.logText] 的产物；`withLog=false` 时应为 null
     */
    data class FeedbackPayload(
        val category: Category,
        val text: String,
        val contact: String,
        val withLog: Boolean,
        val withDiag: Boolean,
        val withDevice: Boolean,
        val diagJson: String?,
        val log: String?,
        /** 勾了"附带设备信息"时要发的 SN；没勾或没连设备时为空列表（**空列表不发这个键**） */
        val sns: List<Long> = emptyList(),
        val appVer: String = "",
        val locale: String = ""
    ) {
        /**
         * 拼出**真正要发出去的那个 JSON**（同一份对象也拿去给用户预览）。
         *
         * 结构化块（`device` / `diag`）由字符串解析成 JSON 对象，这样预览里的缩进是
         * 真实的嵌套结构（而不是一个被转义的巨大字符串）；解析失败时按"这一块没有"处理，
         * 绝不把半截字符串塞进字段里让服务器去猜。
         *
         * 注意：**这里不脱敏**。脱敏的唯一入口是 `util/Diagnostics` 的采集函数（在用户点
         * 预览时就跑完），薄壳里再脱一次会让预览与实发内容产生偏差（见类注释铁律 3）。
         */
        fun toJson(): JSONObject {
            val json = JSONObject()
                .put("category", category.wire)
                .put("text", text)
                .put("contact", contact.trim())
                .put("include_logs", if (withLog) 1 else 0)
                .put("include_diagnostics", if (withDiag) 1 else 0)
                .put("include_device", if (withDevice) 1 else 0)
            if (appVer.isNotBlank()) json.put("app_ver", appVer.take(16))
            if (locale.isNotBlank()) json.put("locale", locale.take(16))

            // 勾了才写内容（铁律：取消勾选的内容一个字节都不发）；没勾时键**不存在**
            val diag = parseBlock(diagJson)
            if (withDiag && diag != null) json.put("diag", diag)
            // 勾了"附带设备信息"就必须带 sns：服务器靠它把工单与设备对上；
            // 勾了但没连设备 ⇒ 空数组（键在、内容为空），由服务器决定怎么处理
            if (withDevice) json.put("sns", JSONArray(sns.filter { it > 0L }))
            // 日志同理：勾了就必须**带这个键**（服务器读 `log_text` 字符串；
            // 勾了但这次没日志 ⇒ 空串，而不是把键省掉）
            if (withLog) json.put("log_text", log ?: "")
            return json
        }

        private fun parseBlock(raw: String?): JSONObject? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            return runCatching { JSONObject(text) }.getOrNull()
        }
    }

    /**
     * 提交回执。
     *
     * @param ticket 工单号（`FB<yyyymmdd>-<6 位序号>`），**给用户看**的那一个
     * @param retainDays 服务器给的保留天数（当前是 180）；缺失时兜底 [DEFAULT_RETAIN_DAYS]
     */
    data class FeedbackTicket(val ticket: String, val retainDays: Int) {
        companion object {
            /** 服务器明确说了 180 天（§10.4）；回包缺这个字段时按它显示，不显示"0 天" */
            const val DEFAULT_RETAIN_DAYS = 180

            /** 从回包解析（只认 `ticket` / `retain_days`，其余字段服务器随时可加） */
            fun parse(json: JSONObject): FeedbackTicket = FeedbackTicket(
                ticket = json.optString("ticket"),
                retainDays = json.optInt("retain_days", DEFAULT_RETAIN_DAYS)
                    .takeIf { it > 0 } ?: DEFAULT_RETAIN_DAYS
            )
        }
    }

    /**
     * 提交一次反馈（**纯转发**：不吞 [ApiException]，也不做重试）。
     *
     * 不重试是刻意的：反馈是"用户主动的动作"，失败就让用户自己决定要不要再点一次 ——
     * 自动重试等于在用户不知情的时候多传一次日志/诊断，与铁律 1 相冲。
     * 上限（`1004`）/ 限流（`1003`，5 次/日）由 [NetText] 翻成人话给用户看。
     */
    suspend fun submit(client: ServerClient, payload: FeedbackPayload): FeedbackTicket =
        FeedbackTicket.parse(client.postJson(path = PATH, body = payload.toJson()))

    /** 接口路径（与服务器路由表一致，末尾不带斜杠） */
    const val PATH = "feedback"
}
