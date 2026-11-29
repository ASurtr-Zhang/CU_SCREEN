package com.asurtr.cuso4__v1.net

import org.json.JSONObject

/**
 * 发布 / 分发接口（**服务器 P32**，口径出处：`DESIGN_发布渠道_服务器分发_V1.md` §0.1 / §5）。
 *
 * 三条与旧 GitHub 通路的关键区别：
 *  1. **判别信息说不清就不发**：`class=app` 要 `product`（型号 code）；`class=fw` 要 `target`（变体 code）
 *     或 `sn`（服务器据出厂库推变体）。缺判别信息时服务器回 **`release:null`**（不是错误）；
 *     但**显式点名了一个不存在的目标** ⇒ `1004`（拼错名字不该被当成"没发布过"）。
 *  2. **manifest 是唯一形状**（握手与下载页共用）——本文件是 APP 侧唯一的解析处。
 *  3. `url` 的末段是**路由词 `file`**，真实文件名在 `file_name`（服务器实测踩过这个坑）。
 *
 * 参数名只有 `class` + `target`：**旧名 `kind` / `variant` 已被删除**
 * （P36c：带上旧名既不报错也不生效＝没点名），别照旧名实现。
 */
object ReleaseApi {

    /** 文件类（`release_file_class.code`）；只有 app/fw 进 APP 更新通道 */
    const val CLASS_APP = "app"
    const val CLASS_FW = "fw"

    /** 本 APP 对应的**型号 code**（服务器 `products.code`）——握手与"检查更新"都要带它 */
    const val PRODUCT_CUSO4 = "CUSO4"

    // ⚠ 刻意**没有** `CHANNEL_STABLE` 常量（已删除）：`channel` 的缺省值归服务器配置
    //   （见下面 `parse` 的注释），APP 侧再存一份默认值只会在服务器改口径时把问题藏起来。

    /**
     * 一条发布记录（manifest）。
     *
     * 只保留**真有人读**的字段：`kind` / `class_name` / `ver_code` / `min_ver_code` /
     * `published_at` / `target` 六个字段全仓零生产读取（`UpdateChecker` 只取下面这些），
     * 留着就是一份"服务器给什么就记什么"的影子结构 —— 已删。
     *
     * @param fileName 真实文件名（**不要**从 [url] 里 basename —— 末段是 `file`）
     * @param sha256 APP 包的摘要（`class=app` 时有）
     * @param md5 固件的摘要（`class=fw` 时有；OTA 沿用 md5 口径）
     * @param notes 变更说明**正文**（服务器直接给文本，APP 内可显示，不必打开浏览器）
     */
    data class Manifest(
        val classCode: String,
        val fileName: String,
        val ver: String,
        val channel: String,
        val url: String,
        val size: Long?,
        val sha256: String?,
        val md5: String?,
        val notes: String
    ) {
        /** 该记录声明的摘要（APP 用哪个算法取决于文件类：APP 比 sha256、固件比 md5） */
        val expectedHash: String? get() = if (classCode == CLASS_FW) md5 else sha256

        /** 用于校验的算法名（与 [expectedHash] 配对） */
        val hashAlgo: String get() = if (classCode == CLASS_FW) "MD5" else "SHA-256"

        companion object {
            /**
             * 解析 manifest。
             *
             * **必需字段缺一即视为协议违例 ⇒ 返回 null**（调用方当"没有可用版本"，不弹更新）。
             * 必需：`ver` / `url` / `class` / `channel` —— 服务器恒定下发这四个
             * （`ReleaseStore.php:264-281`，其中 `channel` 服务器自己会缺省成 `STABLE`）。
             *
             * ⚠ 这里**没有任何回退**：既不认已废弃的旧参数名（`kind` 当 class 用），
             * 也不在 APP 侧再兜一份 `channel` 默认值 —— 第二份默认值只会在服务器改口径时
             * 让客户端"看起来还能用"，把问题藏起来。
             */
            fun parse(json: JSONObject?): Manifest? {
                if (json == null) return null
                val ver = json.optString("ver")
                val url = json.optString("url")
                val classCode = json.optString("class")
                val channel = json.optString("channel")
                if (ver.isEmpty() || url.isEmpty() || classCode.isEmpty() || channel.isEmpty()) return null
                return Manifest(
                    classCode = classCode,
                    // ⚠ 绝不拿 url 末段当文件名：`.../release/app/CUSO4/4.11.5/file` 的末段
                    //   是**路由词** `file`（DESIGN_发布渠道 §5 第 1 条点名过这个坑）。
                    //   服务器没给 file_name 就留空，由调用方用 "CUSO4_<ver>" 兜底。
                    fileName = json.optString("file_name"),
                    ver = ver,
                    channel = channel,
                    url = url,
                    size = json.optLong("size", 0L).takeIf { it > 0 },
                    sha256 = json.optString("sha256").takeIf { it.isNotEmpty() },
                    md5 = json.optString("md5").takeIf { it.isNotEmpty() },
                    notes = json.optString("notes")
                )
            }
        }
    }

    /**
     * 查最新版（`GET /release/latest`，免登录）。
     *
     * @param product 型号 code（`class=app` 必带，否则服务器不下发）
     * @param target 目标 code（`class=fw` 用变体 code；也可用 [sn] 让服务器推）
     * @param sn 当前连着的设备 SN（**单数**：服务器读 `input('sn')`，`sn_list` 不认）
     * @param channel 渠道（null/空 = 用服务器默认）
     * @return 最新版；服务器说"判别信息不足"时返回 null（**不是错误**）
     */
    suspend fun latest(
        client: ServerClient,
        classCode: String,
        product: String? = null,
        target: String? = null,
        sn: Long? = null,
        channel: String? = null
    ): Manifest? {
        val json = client.getJson(
            path = "release/latest",
            query = mapOf(
                "class" to classCode,
                "product" to product?.takeIf { it.isNotBlank() },
                "target" to target?.takeIf { it.isNotBlank() },
                "sn" to sn?.takeIf { it > 0 }?.toString(),
                "channel" to channel?.takeIf { it.isNotBlank() }
            )
        )
        return Manifest.parse(json.optJSONObject("release"))
    }

    // ⚠ 刻意**没有**"按版本号取某个历史版本"的函数（`byVersion` 已删除，全工程零调用）：
    //   服务器口径是"下线 = 不再提供下载，要给人降级就重新上线那一版"
    //   （《APP缺失10-5-2120》§二-4），留着这种入口迟早有人拿来拼历史 URL —— 那样的请求一律 404。
    //   降级/回滚只能走 [latest]。
}
