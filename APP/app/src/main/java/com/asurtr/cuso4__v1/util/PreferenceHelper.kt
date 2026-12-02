package com.asurtr.cuso4__v1.util

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.BLEConstants.PREFS_NAME
import com.asurtr.cuso4__v1.ble.PairedDevice
import org.json.JSONArray
import org.json.JSONObject

/**
 * SharedPreferences 的唯一读写入口: 设备/亮度/背光/旋转/主题/生成档位/播放倍速/队列。
 * 所有键名都定义在 [BLEConstants], 这里不出现字面量键名。
 */
class PreferenceHelper(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ── 设备 ──
    //
    // ⚠ 这里曾经有 `getLastMac()` / `setLastMac()`（键 `BLEConstants.PREF_LAST_MAC`）。
    //   写入点在 `DeviceViewModel.connect` 成功之后，而**全仓没有任何一处读它** ——
    //   "记住上次设备、下次自动重连"这件事从来没实现，那份存档只是白占一个键。
    //   已删除（键常量也一起删，见 `BLEConstants` 的 SharedPreferences 键区）。
    //   若将来要做自动重连，**从这里重新引入**：写入点仍在 `DeviceViewModel.connect`，
    //   读取点应该放在设备页初始化（决定要不要先扫一次/直接连），键名沿用 "last_mac"。

    // ── 已配对设备记录（B1；设备页「已配对」） ──

    /**
     * 读回本地配对记录（最近使用在前）。
     *
     * 存档损坏 ⇒ 空列表：**不猜、不伪造**（宁可让用户重新配对，也不显示一台来历不明的设备）。
     */
    fun loadPairedDevices(): List<PairedDevice> =
        PairedDevice.decode(prefs.getString(BLEConstants.PREF_PAIRED_DEVICES, null))

    /** 覆盖写入配对记录；编码规则见 [PairedDevice.encode]（一行一台、最多 16 台） */
    fun savePairedDevices(records: List<PairedDevice>) {
        prefs.edit()
            .putString(BLEConstants.PREF_PAIRED_DEVICES, PairedDevice.encode(records))
            .apply()
    }

    // ── 实时控制 ──

    fun getBrightness(): Int = prefs.getInt(BLEConstants.PREF_BRIGHTNESS, 50)

    fun setBrightness(value: Int) {
        prefs.edit().putInt(BLEConstants.PREF_BRIGHTNESS, value.coerceIn(0, 100)).apply()
    }

    fun getBacklight(): Boolean = prefs.getBoolean(BLEConstants.PREF_BACKLIGHT, true)

    fun setBacklight(on: Boolean) {
        prefs.edit().putBoolean(BLEConstants.PREF_BACKLIGHT, on).apply()
    }

    fun getRotation(): Int = prefs.getInt(BLEConstants.PREF_ROTATION, 0)

    fun setRotation(direction: Int) {
        prefs.edit().putInt(BLEConstants.PREF_ROTATION, direction.coerceIn(0, 3)).apply()
    }

    // ── 生成档位 (8M / 32M) —— .cu 生成预算 ──

    /** 已保存的档位; 值非法时回落到 [BLEConstants.GenTier.DEFAULT] */
    fun getGenTier(): BLEConstants.GenTier =
        // 存档里存的就是 `GenTier.code`（tier_code 域）
        BLEConstants.GenTier.fromTierCode(
            prefs.getInt(BLEConstants.PREF_GEN_TIER, BLEConstants.GenTier.DEFAULT.code)
        )
            ?: BLEConstants.GenTier.DEFAULT

    fun setGenTier(tier: BLEConstants.GenTier) {
        prefs.edit().putInt(BLEConstants.PREF_GEN_TIER, tier.code).apply()
    }

    // ── 图片模式: 是否允许压缩档 (kind=4) ──

    /**
     * **图片模式是否允许压缩档（`kind=4`）**; 默认 `false`（只走 `kind=1 → 2 → 3`,
     * 装不下就如实报"超出容量"）。
     *
     * ⚠ **只对图片通路生效** —— 定时素材/文字通路的压缩各有自己的口径（见 [PREF_IMAGE_COMPRESS]）。
     */
    fun getImageCompress(): Boolean = prefs.getBoolean(BLEConstants.PREF_IMAGE_COMPRESS, false)

    fun setImageCompress(on: Boolean) {
        prefs.edit().putBoolean(BLEConstants.PREF_IMAGE_COMPRESS, on).apply()
    }

    // ── 自动切档标记: "每台设备只自动切一次" ──

    fun getLastAutoTierMac(): String? = prefs.getString(BLEConstants.PREF_LAST_AUTO_TIER_MAC, null)

    fun setLastAutoTierMac(mac: String?) {
        prefs.edit().putString(BLEConstants.PREF_LAST_AUTO_TIER_MAC, mac).apply()
    }

    /** 用户手动改档时调用: 清掉标记, 使自动切档不再覆盖本次选择 */
    fun clearLastAutoTierMac() {
        prefs.edit().remove(BLEConstants.PREF_LAST_AUTO_TIER_MAC).apply()
    }

    // ── GIF 播放倍速 (0.10X ~ 2.00X, 存 ×100) ──

    fun getGifSpeedPct(): Int =
        BLEConstants.clampSpeedPct(prefs.getInt(BLEConstants.PREF_GIF_SPEED_PCT, BLEConstants.SPEED_DEFAULT_PCT))

    fun setGifSpeedPct(pct: Int) {
        prefs.edit().putInt(BLEConstants.PREF_GIF_SPEED_PCT, BLEConstants.clampSpeedPct(pct)).apply()
    }

    // ── 主题 ──

    fun getThemeMode(): Int = prefs.getInt(BLEConstants.PREF_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setThemeMode(mode: Int) {
        prefs.edit().putInt(BLEConstants.PREF_THEME_MODE, mode).apply()
    }

    // ── 开发者模式（B2b；默认关闭） ──
    //
    // 读写只在这里；运行期状态由 `DeveloperMode`（进程级 LiveData）持有，
    // 后者在 `CUSO4Application.onCreate` 里用本类做持久化接缝。

    fun isDeveloperMode(): Boolean = prefs.getBoolean(BLEConstants.PREF_DEVELOPER_MODE, false)

    fun setDeveloperMode(enabled: Boolean) {
        prefs.edit().putBoolean(BLEConstants.PREF_DEVELOPER_MODE, enabled).apply()
    }

    /** 开发者设置：编码多线程；默认 true。非开发者模式运行时会被强制为多线程。 */
    fun isEncoderMultiThread(): Boolean =
        prefs.getBoolean(BLEConstants.PREF_ENCODER_MULTI_THREAD, true)

    fun setEncoderMultiThread(enabled: Boolean) {
        prefs.edit().putBoolean(BLEConstants.PREF_ENCODER_MULTI_THREAD, enabled).apply()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 文字页 (V4.10.1): 规格与"用户自定义预设"
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 存最近一次的**文字规格**（模式/字号/颜色/方向/速度/文本…）。
     *
     * 为什么必须存：退出软件再进来时，框架只会恢复输入框里的文字（View 状态），
     * 而"模式/方向/字号/颜色"这些**由代码状态决定**（不是 View 属性）⇒ 不存就会出现
     * "文字还在、模式按钮却是空的"（真机报障）。
     */
    fun saveTextSpec(spec: TextSpec) {
        prefs.edit().putString(BLEConstants.PREF_TEXT_SPEC, TextSpec.encode(spec)).apply()
    }

    /** 读回规格；没存过或存档损坏 ⇒ null（界面用默认规格，不抛异常） */
    fun loadTextSpec(): TextSpec? = TextSpec.decode(prefs.getString(BLEConstants.PREF_TEXT_SPEC, null))

    /**
     * **用户自定义预设**的原文列表（用户口径：预设不是内置的，由用户自己攒）。
     *
     * 用一个换行分隔的字符串存（预设都是短句；写入前由 [sanitizePresets] 去掉空串与换行），
     * 于是这条路径**不需要 org.json** —— 单测环境里 `org.json` 是 android.jar 的桩，
     * 走得越少越好。
     */
    fun saveTextPresets(presets: List<String>) {
        prefs.edit()
            .putString(BLEConstants.PREF_TEXT_PRESETS, TextSpec.sanitizePresets(presets).joinToString("\n"))
            .apply()
    }

    fun loadTextPresets(): List<String> {
        val raw = prefs.getString(BLEConstants.PREF_TEXT_PRESETS, null) ?: return emptyList()
        return TextSpec.sanitizePresets(raw.split("\n"))
    }

    /**
     * 预设的清洗与上限都在 [TextSpec.sanitizePresets]（**纯函数, 放在纯数据类里才好脱离
     * Android 单测**）；这里只负责存取。见该函数的 KDoc。
     */

    // ══════════════════════════════════════════════════════════════════════
    // 素材队列 (delayMs 只对图片有意义; 定时素材用 speedPct; MP4 另有裁剪窗口)
    // ══════════════════════════════════════════════════════════════════════

    /** 把队列序列化成 JSON 存盘 */
    fun saveImageQueue(queue: List<UriWrapper>) {
        val arr = JSONArray()
        for (item in queue) {
            val obj = JSONObject()
            obj.put("uri", item.uri.toString())
            obj.put("name", item.displayName)
            obj.put("type", item.type)
            obj.put("delayMs", item.delayMs)
            obj.put("speedPct", item.speedPct)
            // 裁剪只对 MP4 有意义; 0/0 = 整段（老存档没有这两个键 ⇒ optInt 缺省 0 = 同一语义）
            obj.put("trimStartMs", item.trimStartMs)
            obj.put("trimEndMs", item.trimEndMs)
            arr.put(obj)
        }
        prefs.edit().putString(BLEConstants.PREF_IMAGE_QUEUE, arr.toString()).apply()
    }

    /**
     * 读回队列; JSON 损坏时返回空列表 (不抛异常)。
     *
     * 存档缺少 `speedPct` 时按 1.00X 处理, 并且永远钳到 30..300 —— 这段逻辑单独抽成
     * [speedPctOrDefault], 因为本地单测环境的 `org.json` 是 android.jar 的 stub,
     * 完整 JSON 路径只能在仪器测试里覆盖。
     */
    fun loadImageQueue(): List<UriWrapper> {
        val json = prefs.getString(BLEConstants.PREF_IMAGE_QUEUE, null) ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            val list = mutableListOf<UriWrapper>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    UriWrapper(
                        uri = Uri.parse(obj.getString("uri")),
                        displayName = obj.optString("name", ""),
                        type = obj.optString("type", "image"),
                        delayMs = obj.optInt("delayMs", 1000),
                        speedPct = speedPctOrDefault(
                            if (obj.has("speedPct")) obj.optInt("speedPct") else null
                        ),
                        trimStartMs = obj.optLong("trimStartMs", 0L).coerceAtLeast(0L),
                        trimEndMs = obj.optLong("trimEndMs", 0L).coerceAtLeast(0L)
                    )
                )
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 队列项播放倍速的缺省与钳位 (纯函数, 便于单测)。
     *
     * @param raw 存档里的原始值; null 表示老存档没有该字段
     * @return 1.00X (缺省) 或钳到 0.10X~2.00X 后的值
     */
    internal fun speedPctOrDefault(raw: Int?): Int =
        BLEConstants.clampSpeedPct(raw ?: BLEConstants.SPEED_DEFAULT_PCT)

    // ══════════════════════════════════════════════════════════════════════
    // 账号 / 服务器接入 (V4.11.0)
    //
    // 这里只做**存取**; 解析与校验一律放在纯 Kotlin 的 net/ 包里 (JVM 可测):
    //   · client_id 的合法性判定 -> net/ClientId.isValid
    //   · seen_ids / req_acted 的编解码 -> net/ReqLedger
    // ══════════════════════════════════════════════════════════════════════

    /** 本机 client_id; 没生成过返回 null (由 net/ClientId.getOrCreate 决定何时生成) */
    fun getClientId(): String? = prefs.getString(BLEConstants.PREF_CLIENT_ID, null)

    fun setClientId(value: String) {
        prefs.edit().putString(BLEConstants.PREF_CLIENT_ID, value).apply()
    }

    /** 账号令牌的**密文**（P1 起由 net/TokenVault 负责加解密；这里只当字符串存） */
    fun getAccountToken(): String? = prefs.getString(BLEConstants.PREF_ACCOUNT_TOKEN, null)

    fun setAccountToken(sealed: String?) {
        prefs.edit().apply {
            if (sealed == null) remove(BLEConstants.PREF_ACCOUNT_TOKEN)
            else putString(BLEConstants.PREF_ACCOUNT_TOKEN, sealed)
        }.apply()
    }

    /** 令牌到期时间 (epoch 秒); 0 = 未知 */
    fun getAccountTokenExpires(): Long = prefs.getLong(BLEConstants.PREF_ACCOUNT_TOKEN_EXPIRES, 0L)

    fun setAccountTokenExpires(epochSec: Long) {
        prefs.edit().putLong(BLEConstants.PREF_ACCOUNT_TOKEN_EXPIRES, epochSec).apply()
    }

    /** 个人资料缓存 (服务器 profile 回包的原文); 断网时用于显示 */
    fun getProfileJson(): String? = prefs.getString(BLEConstants.PREF_ACCOUNT_PROFILE, null)

    fun setProfileJson(json: String?) {
        prefs.edit().apply {
            if (json == null) remove(BLEConstants.PREF_ACCOUNT_PROFILE)
            else putString(BLEConstants.PREF_ACCOUNT_PROFILE, json)
        }.apply()
    }

    /** 已看过的握手 req.id 原文 (逗号分隔; 解析见 net/ReqLedger.decodeIds) */
    fun getSeenReqIdsRaw(): String? = prefs.getString(BLEConstants.PREF_SEEN_REQ_IDS, null)

    fun setSeenReqIdsRaw(raw: String) {
        prefs.edit().putString(BLEConstants.PREF_SEEN_REQ_IDS, raw).apply()
    }

    /** 已处置的握手 req.id 原文 (逗号分隔的 `id:value`; 解析见 net/ReqLedger.decodeActed) */
    fun getReqActedRaw(): String? = prefs.getString(BLEConstants.PREF_REQ_ACTED, null)

    fun setReqActedRaw(raw: String) {
        prefs.edit().putString(BLEConstants.PREF_REQ_ACTED, raw).apply()
    }

    /** 服务器维护公告 (空串 = 没有) */
    fun getServerNotice(): String = prefs.getString(BLEConstants.PREF_SERVER_NOTICE, "") ?: ""

    fun setServerNotice(text: String) {
        prefs.edit().putString(BLEConstants.PREF_SERVER_NOTICE, text).apply()
    }

    /** 上次握手成功的时刻 (毫秒); 0 = 从未成功过 */
    fun getLastHandshakeMs(): Long = prefs.getLong(BLEConstants.PREF_LAST_HANDSHAKE_MS, 0L)

    fun setLastHandshakeMs(ms: Long) {
        prefs.edit().putLong(BLEConstants.PREF_LAST_HANDSHAKE_MS, ms).apply()
    }

    // ── 被控端 / 组 (P3~P4) ──

    /**
     * "允许被远程控制"开关。
     *
     * 默认 **false**（没入组就不该接受任何远程指令）；加入组时由组流程置 true、退出组置 false
     * （用户口径：加入时自动开启、退出时自动关闭），用户随时可手动关。
     */
    fun isAgentEnabled(): Boolean = prefs.getBoolean(BLEConstants.PREF_AGENT_ENABLED, false)

    fun setAgentEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(BLEConstants.PREF_AGENT_ENABLED, enabled).apply()
    }

    /** 已执行指令 id 原文 (逗号分隔; 解析见 net/ReqLedger.decodeExecutedIds) */
    fun getExecutedCmdIdsRaw(): String? = prefs.getString(BLEConstants.PREF_EXECUTED_CMD_IDS, null)

    fun setExecutedCmdIdsRaw(raw: String) {
        prefs.edit().putString(BLEConstants.PREF_EXECUTED_CMD_IDS, raw).apply()
    }

    /** 组信息缓存 (`/group/mine` 的原文 JSON) */
    fun getGroupCacheJson(): String? = prefs.getString(BLEConstants.PREF_GROUP_CACHE, null)

    fun setGroupCacheJson(json: String?) {
        prefs.edit().apply {
            if (json == null) remove(BLEConstants.PREF_GROUP_CACHE)
            else putString(BLEConstants.PREF_GROUP_CACHE, json)
        }.apply()
    }

    /** 本地头像（表情字符；空 = 没选）。只在本机，见 [BLEConstants.PREF_AVATAR] */
    fun getAvatar(): String = prefs.getString(BLEConstants.PREF_AVATAR, "").orEmpty()

    fun setAvatar(value: String) {
        prefs.edit().apply {
            if (value.isBlank()) remove(BLEConstants.PREF_AVATAR)
            else putString(BLEConstants.PREF_AVATAR, value.take(8))
        }.apply()
    }

    /**
     * "我的设备 → allow_mask"快照（`sn:mask,…`；见 [com.asurtr.cuso4__v1.net.GroupAllow]）。
     *
     * 写入点只有一处：`/group/mine` 成功之后的 `GroupViewModel.applyState`。
     */
    fun getGroupAllowRaw(): String? = prefs.getString(BLEConstants.PREF_GROUP_ALLOW, null)

    fun setGroupAllowRaw(raw: String?) {
        prefs.edit().apply {
            if (raw.isNullOrBlank()) remove(BLEConstants.PREF_GROUP_ALLOW)
            else putString(BLEConstants.PREF_GROUP_ALLOW, raw)
        }.apply()
    }

    /** 我的设备缓存 (`/device/mine` 的原文 JSON) */
    fun getDevicesCacheJson(): String? = prefs.getString(BLEConstants.PREF_DEVICES_CACHE, null)

    fun setDevicesCacheJson(json: String?) {
        prefs.edit().apply {
            if (json == null) remove(BLEConstants.PREF_DEVICES_CACHE)
            else putString(BLEConstants.PREF_DEVICES_CACHE, json)
        }.apply()
    }

    /** 轮询游标 (已取到的最大 cmd_id; 重连后接着取, 避免重复执行) */
    fun getCmdSince(): Long = prefs.getLong(BLEConstants.PREF_CMD_SINCE, 0L)

    fun setCmdSince(value: Long) {
        prefs.edit().putLong(BLEConstants.PREF_CMD_SINCE, value).apply()
    }

    /** 队列项持久化结构 */
    data class UriWrapper(
        val uri: Uri,
        val displayName: String,
        val type: String,
        /** 图片停留时长 (ms); 定时素材项忽略此字段 */
        val delayMs: Int = 1000,
        /** 播放倍速 ×100 (30..300)；GIF 与 MP4 共用 */
        val speedPct: Int = BLEConstants.SPEED_DEFAULT_PCT,
        /** 视频裁剪窗口起点 (ms)；只有 MP4 用, 0 = 从片头开始 */
        val trimStartMs: Long = 0L,
        /** 视频裁剪窗口终点 (ms)；0 = 到片尾 */
        val trimEndMs: Long = 0L
    )
}
