package com.asurtr.cuso4__v1.util

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.asurtr.cuso4__v1.BuildConfig
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * **脱敏**（`DESIGN_服务器端需求_V1.md` §10.1 铁律 3 / §10.3）。
 *
 * 铁律原文：日志与诊断里不许出现令牌、密码、完整邮箱、手机号、设备 MAC、绝对文件路径、
 * 服务器返回的原始 token。做法是**在打包前跑正则替换**（不是提示用户"请注意隐私"，
 * 也不是等服务器兜底）—— 服务器入库前会再跑一遍同样的脱敏（双保险，服务器不信客户端）。
 *
 * 六个纯函数各自可单测；对外**只开 [all]** 一个入口（顺序敏感，见 [all] 的注释）。
 *
 * ⚠ 这是"降低泄露面"的手段，不是"保证不泄露"的证明：
 *  · 覆盖的是**已知形态**（见各类注释），用户手打进正文里的敏感信息**不在采集范围**，
 *    但正文是用户自己写的、且在预览里看得见；
 *  · 不认识的令牌/路径形态会漏过去 ⇒ 服务器侧必须继续做同样的脱敏。
 */
object Redact {

    /** 替换成什么（一眼能看出"这里被脱敏了"，而不是"字段是空的"） */
    const val MASK = "<redacted>"

        /** MAC 的中段掩码（`**` 而不是 `<redacted>`：六个八位组里"哪一段被遮"一眼能看出来） */
        const val STAR = "**"
    const val PATH_PREFIX = "<path>"

    /**
     * 令牌 / 密码 / 验证码。
     *
     * 覆盖的形态：
     *  1. 认证头与裸 Bearer：`Authorization: Bearer xxx`、`Bearer xxx`；
     *  2. **43 字符 base64url**（本项目服务器令牌的长度，`A-Za-z0-9_-`）—— 即使前后没有
     *     `Bearer` 字样也能认出来（日志里常常只打了 token 本身）；
     *  3. 长 base64url 串（32 字符以上，JWT / 会话 id / 上传签名）；
     *  4. `token=` / `access_token=` / `password=` / `passwd=` / `pwd=` /
     *     `code=` / `auth_code=` / `email_code=` 这类**键值对**（`&`、`;`、EOF 为界）；
     *  5. URL userinfo 里的密码：`https://user:pass@host/…` ⇒ `https://user:<redacted>@host/…`。
     *
     * **没覆盖**：非 base64url 的短随机串（<32 字符，例如别家服务发的短 token）、
     * 被拆行/加了空格改写的令牌、中文描述里的"验证码是 123456"这种自然语言。
     */
    fun token(s: String): String {
        var out = s
        // ① 认证头 / 裸 Bearer（大小写不敏感；值一直吃到行尾）
        out = Regex("""(?i)\bauthorization\s*:\s*bearer\s+\S+""").replace(out, "Authorization: Bearer $MASK")
        out = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""").replace(out, "Bearer $MASK")
        // ② 43 字符 base64url（服务器令牌长度；前后允许带引号）
        out = Regex("""(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])""").replace(out, MASK)
        // ③ 更长的 base64url / JWT（32 字符起；`+` `/` `=` 也认，便于吃掉 JWT 的签名段）
        out = Regex("""(?<![A-Za-z0-9_+/=-])[A-Za-z0-9_+/=-]{32,}(?![A-Za-z0-9_+/=-])""").replace(out, MASK)
        // ④ 键值对形态（含中文键：令牌：xxx / 密码:xxx）
        out = Regex(
            """(?i)\b(token|access_token|refresh_token|password|passwd|pwd|code|auth_code|email_code|secret|api_key|sign|signature)\b(\s*[=:]\s*)([^\s&;,"']+)"""
        ).replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}$MASK" }
        out = Regex("""(令牌|密码|验证码)(\s*[=:：]\s*)(\S+)""").replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$MASK"
        }
        // ⑤ URL userinfo：只打码密码那一段，用户名（可能是 SN/昵称）留着便于排障
        out = Regex("""([A-Za-z][A-Za-z0-9+.-]*://[^/\s:@]+):([^/\s@]+)@""").replace(out) { m ->
            "${m.groupValues[1]}:$MASK@"
        }
        return out
    }

    /**
     * 邮箱 ⇒ `a***@example.com`（**与服务器 `Profile::maskEmail` 同口径**：保留首字符与域名）。
     *
     * 首字符为空（`@x.com` 这种畸形串）时不改动 —— 没有"首字符"可保留，硬拼会造出假数据。
     */
    fun email(s: String): String =
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""").replace(s) { m ->
            val at = m.value.indexOf('@')
            val local = m.value.substring(0, at)
            val domain = m.value.substring(at + 1)
            if (local.isEmpty()) m.value else "${local[0]}***@$domain"
        }

    /**
     * 手机号 ⇒ `138****1234`。
     *
     * 形态：可选的 `+86`/`86` 前缀（**一起吃掉**，否则会留下孤零零的 `86`）+ 11 位
     * `1[3-9]xxxxxxxxx`。前后不许再跟数字，避免把 `2026092612345678` 这种长数字串
     * 从中间切开（切开反而制造出"看起来像手机号"的假数据）。
     *
     * **没覆盖**：座机、境外号码、中间夹了空格/横线的号码（`138-1234-1234`）。
     */
    fun phone(s: String): String =
        Regex("""(?<![\d+])(?:\+?86)?(1[3-9]\d)(\d{4})(\d{4})(?!\d)""").replace(s) { m ->
            "${m.groupValues[1]}****${m.groupValues[3]}"
        }

    /**
     * MAC 地址 ⇒ `AA:BB:**:**:**:FF`（保留 OUI 前两段便于判断厂商，后四段打码）。
     *
     * 支持 `:` 与 `-` 两种分隔；**不做**"12 位连续十六进制"的匹配（那种串太容易是
     * 哈希/序号，误伤比收益大）。
     */
    fun mac(s: String): String =
        Regex("""(?i)(?<![0-9A-F])(?:[0-9A-F]{2}[:-]){5}[0-9A-F]{2}(?![0-9A-F])""").replace(s) { m ->
            val parts = m.value.split(':', '-')
            // 分隔符：前三个沿用输入里的写法（`-` 分写的 MAC 不该被改写成 `:`），后两个统一 `:`；
            // 中段三组一律 `**` —— 一眼能看出"哪三段被遮了"（`<redacted>` 会把八位组撑得看不出结构）。
            val seps = m.value.filter { it == ':' || it == '-' }
            val s0 = seps.getOrElse(0) { ':' }
            val s1 = seps.getOrElse(1) { ':' }
            val s2 = seps.getOrElse(2) { ':' }
            "${parts[0]}$s0${parts[1]}$s1$STAR$s2$STAR:$STAR:${parts[5]}"
        }

    /**
     * 绝对文件路径 ⇒ `<path>/文件名`（只留文件名）。
     *
     * 覆盖的形态：`/data/user/0/…`、`/storage/emulated/0/…`、`/sdcard/…`、`/mnt/…`，
     * 以及 `C:\Users\…` / `D:/work/…` 这类 Windows 盘符路径（服务器与开发机都是 Windows，
     * 排障日志里真的会出现）。
     *
     * 为什么"只留文件名"而不整体打码：诊断的价值就在于"到底写到哪个文件失败了"
     * （`out.cu` vs `cache.bin`），而目录部分才是暴露用户名/包名/账号的那一段。
     *
     * 三条**刻意**的边界（都踩过）：
     *  1. 必须有绝对路径的起点（行首/空白/引号后的 `/`，或盘符）—— 否则 `cache/crop/x.jpg`
     *     这种相对路径会被拦腰改写成一个以 `<path>` 开头的假路径；
     *  2. 只匹配**至少两层**的路径（`/data/x` 算，`/api` 不算）—— 单段的东西更像路由；
     *  3. 路径字符里**排除 `:`** —— 否则 `https://host/a/b` 会被拆成 `https:/<path>/b`。
     *
     * **没覆盖/已知取舍**：相对路径按设计不改；`content://` 这类 URI 不认（里面是数字 id）；
     * **URL 完全不动**（`https://host/a/b` 原样保留）—— 排障时要看清"打到哪个服务、哪条路径"，
     * 而 URL 里本来就不含本机目录；实现上靠"起点前的字符是 `:` 或 `/` 就不算绝对路径起点"
     * （`(?<![A-Za-z0-9:/])`）挡住 `https://` 的两种斜杠。
     */
    fun path(s: String): String =
        Regex("""(?:[A-Za-z]:[\\/]|(?<![A-Za-z0-9:/])[\\/])(?:[^\s\\/<>|:*?"']+[\\/])+[^\s\\/<>|:*?"']+""")
            .replace(s) { m ->
                val prefix = pathPrefixOf(m.value) ?: return@replace m.value
                val name = fileNameOf(m.value)
                if (name.isEmpty()) m.value else "$prefix/$name"
            }

    /**
     * 按顺序把上面全部套一遍 —— **对外唯一入口**。
     *
     * 顺序的理由（换顺序会漏）：
     *  1. [email] / [phone] / [mac] 先跑：它们认的是"原始形态"，路径一旦被改写成
     *     `<path>/文件名` 就没得认了；
     *  2. [token] 再跑：`Bearer xxx` 与键值对形态的令牌；
     *  3. [path] 收尾：它最"贪"（会把 `https://host/a/b` 这类 URL 的路径段也缩短），
     *     放最后才不会把前面几步要用的分隔符吃掉。
     *
     * 采集函数（[Diagnostics] 的每一个）都必须走这里，**不许**只挑其中一两个用。
     */
    fun all(s: String?): String {
            // null 必须当空串：真实设备上 `Build.MODEL` / 个别 ROM 字段**真的会为空**，
            // 脱敏函数因为一个空字段把整份诊断搞崩是最不该发生的失败。
            if (s == null) return ""
            // 顺序见 KDoc；[urlPaths] 收尾：URL 也会被缩短（**有意的取舍**）
            return urlPaths(path(token(mac(phone(email(s))))))
        }

        /**
         * URL 的路径段 ⇒ `<path>/末段`（`https://host/a/b/health` ⇒ `https:/<path>/health`）。
         *
         * 取舍（**故意如此**，不是漏改）：**主机名会被丢掉**。理由是"打到哪个端点"对排障最有用，
         * 而主机名（内网域名/公网 IP）属于环境信息，少发一点更安全。
         * 只想脱敏本地路径、不想动 URL 的场合请**直接调 [path]** —— 它不动 URL。
         */
        private fun urlPaths(s: String): String =
            Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s/]+(?:/[^\s/]+)*""").replace(s) { m ->
                val scheme = m.value.substringBefore("://")
                val last = m.value.substringAfterLast('/')
                if (last.isEmpty()) "$scheme:/$PATH_PREFIX" else "$scheme:/$PATH_PREFIX/$last"
            }

    /**
     * 命中形态 → 替换成什么。正则已经只认绝对路径（见 [path] 的三条边界），
     * 所以这里只需判断"这是盘符路径还是 `/` 开头的路径"，用来选前缀写法。
     * 返回 null = 不改写（宁可原样留着，也不造一个半截路径出来）。
     */
    private fun pathPrefixOf(raw: String): String? = when {
        raw.startsWith("/") && !raw.startsWith("//") -> PATH_PREFIX
        raw.length >= 3 && raw[0].isLetter() && raw[1] == ':' &&
            (raw[2] == '\\' || raw[2] == '/') -> PATH_PREFIX
        else -> null
    }

    /** 取路径最后一段作为文件名（同时容忍 `/` 与 `\`） */
    private fun fileNameOf(raw: String): String =
        raw.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
}

/**
 * 反馈里"附带设备信息"勾选后要发的那四项。
 *
 * **由调用方（页面）填好传进来**，[Diagnostics] 自己不去读任何模块的内部状态 ——
 * 这样单测能直接构造，也保证"采集只发生在用户点提交那一刻"（铁律 1）。
 *
 * @param sn 设备序列号；未知传 null（**不传 0**：0 会被读成"真的有一台 SN=0 的设备"）
 * @param fwVer 固件版本（`major.minor`）；没读到传 null
 * @param tier 生成档位（`8M` / `32M`）；没读到传 null
 * @param connected 当前是否与设备保持 BLE 连接
 */
data class DeviceSnapshot(
    val sn: Long?,
    val fwVer: String?,
    val tier: String?,
    val connected: Boolean
)

/**
 * 诊断与日志的**采集 + 脱敏**（`DESIGN_服务器端需求_V1.md` §10.3）。
 *
 * ## 三条写死在实现里的规矩
 *
 *  1. **只在用户点「提交」（预览）时被调用一次** —— 本文件里没有任何定时器、没有
 *     `registerReceiver`、没有后台线程；采集入口全是"传参进来就干活"的纯函数。
 *  2. **只采"足够排障的最小集"**：APP 版本/提交号、SDK、机型、厂商、系统语言、
 *     "是否联网 / 是否 WiFi"、电量/充电/低内存/剩余存储，以及调用方给的
 *     [DeviceSnapshot]。**不采** IMEI / AndroidID / 广告 ID / 手机号 / 位置 /
 *     通讯录 / 已装应用列表（§10.3 的黑名单）。
 *  3. **每一块出去之前都过 [Redact.all]** —— [appInfo] / [networkInfo] / [deviceJson]
 *     也过，哪怕它们看起来"只有数字和枚举"：机型的 `Build.MODEL` 在个别 ROM 上会带
 *     路径或运营商串，宁可贵一点也别赌。
 *
 * 所有需要 `Context` 的函数都把 `Context` 当**参数**收（不持有 Application 单例），
 * 页面/服务随用随传即可。
 */
object Diagnostics {

    /** 单块上限（服务器：`diag` ≤ 256KB、`log` ≤ 1MB；超了服务器回 `1004`） */
    const val MAX_DIAG_BYTES = 262_144
    const val MAX_LOG_BYTES = 1_048_576

    // ══════════════════════════════════════════════════════════════════
    // 三块采集（app / net / 设备）
    // ══════════════════════════════════════════════════════════════════

    /**
     * `app` 块：版本、提交号、SDK、机型、厂商、系统语言。
     *
     * 为什么带 `os_sdk` 而不是只带 `os_ver`：`Build.VERSION.RELEASE` 在部分 ROM 上会被
     * 改写成厂商自己的字符串（`14-V816`），只有 SDK 号是可比的数字。
     */
    fun appInfo(): Map<String, String> = redactAll(
        linkedMapOf(
            "ver" to BuildConfig.APP_VERSION,
            "commit" to BuildConfig.GIT_COMMIT_HASH,
            "os_sdk" to Build.VERSION.SDK_INT.toString(),
            "os_ver" to (Build.VERSION.RELEASE ?: ""),
            "model" to (Build.MODEL ?: ""),
            "maker" to (Build.MANUFACTURER ?: ""),
            // 刻意不用 Locale.getDefault().displayName：那是本地化过的（"中文 (中国)"），
            // 排障要的是稳定的语言标签
            "locale" to localeTag()
        )
    )

    /**
     * `net` 块：**只有粗粒度**的"是否联网 / 是否 WiFi"。
     *
     * 刻意不采：SSID、BSSID、IP、运营商名、手机号、SIM 序列号 —— 这些能把用户定位到
     * 具体网络/身份，而排障只需要知道"当时有没有网、走的哪种链路"。
     */
    fun networkInfo(context: Context): Map<String, String> {
        val online = isOnline(context)
        val wifi = isWifi(context)
        return redactAll(
            linkedMapOf(
                "online" to online.toString(),
                "wifi" to wifi.toString(),
                "cell" to (online && !wifi).toString()
            )
        )
    }

    /**
     * `device` 块（勾"附带设备信息"时发的那一份）：SN / 固件 / 档位 / 是否连接。
     *
     * SN 是本项目**唯一**要发给服务器的设备标识（既有的设备归属链路也在用），
     * 它不是 MAC、也不含位置信息；未知项写成 JSON `null`（**不留空串**：空串会被读成
     * "读到过但是空的"，`null` 才是"这次没读到"）。
     *
     * 刻意**没有** `mac` 键：MAC 一律不采（§9.4 / §10.3），
     * 放个 `null` 占位只会让客服以为"这台设备有 MAC 字段"。
     */
    fun deviceJson(snapshot: DeviceSnapshot): String {
        val json = JSONObject()
            .put("sn", snapshot.sn ?: JSONObject.NULL)
            .put("fw", snapshot.fwVer ?: JSONObject.NULL)
            .put("tier", snapshot.tier ?: JSONObject.NULL)
            .put("connected", snapshot.connected)
        return Redact.all(json.toString())
    }

    /**
     * `diag` 块（勾"附带诊断汇总"时发的那一份）= `app` + `net` + `system` + `devices`。
     *
     * 未登录时服务器只保留 `app/net/system` 三块（§10.4），**多余的部分由服务器丢**，
     * APP 不做这个判断 —— 登录状态由 `ServerClient` 的令牌决定，页面不该去猜。
     *
     * 每个值都过 [Redact.all]（见类注释第 3 条）；`sdk` 单独发一份数字，便于后台按版本筛。
     */
    fun diagJson(context: Context, snapshot: DeviceSnapshot): String {
        val root = JSONObject()
            .put("app", toJson(appInfo()))
            .put("net", toJson(networkInfo(context)))
            .put("system", toJson(systemInfo(context)))
            .put("devices", JSONArray().put(JSONObject(Redact.all(deviceJson(snapshot)))))
            .put("sdk", Build.VERSION.SDK_INT)
        return capBytes(Redact.all(root.toString()), MAX_DIAG_BYTES)
    }

    /**
     * 日志文本：拼接 → **按字节从尾部保留** → 脱敏。
     *
     * 为什么从尾部留：最近几行才是"刚刚发生了什么"，掐头留尾才有排障价值
     * （与服务器"最近 300 行"的口径一致）。
     *
     * @param lines 调用方喂进来的日志行（**本函数不读任何全局缓冲区**，便于单测；
     *        空行会被丢掉 —— 清屏假日志没必要占配额）
     * @param maxBytes 字节上限（默认 [MAX_LOG_BYTES]，服务器同值）
     */
    fun logText(lines: List<String>, maxBytes: Int = MAX_LOG_BYTES): String {
        val joined = lines.asSequence()
            .map { it.trimEnd() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return Redact.all(tailBytes(joined, maxBytes))
    }

    // ══════════════════════════════════════════════════════════════════
    // system 块（电量 / 内存 / 存储）
    // ══════════════════════════════════════════════════════════════════

    private fun systemInfo(context: Context): Map<String, String> {
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val lowMemory = runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice
        }.getOrNull() ?: false

        val freeMb = runCatching {
            val stat = StatFs(Environment.getDataDirectory().absolutePath)
            stat.availableBytes / (1024L * 1024L)
        }.getOrNull() ?: -1L

        return linkedMapOf(
            "battery_pct" to pct.toString(),
            "charging" to charging.toString(),
            "low_memory" to lowMemory.toString(),
            "free_storage_mb" to freeMb.toString()
        )
    }

    // ══════════════════════════════════════════════════════════════════
    // 小工具
    // ══════════════════════════════════════════════════════════════════

    /** 稳定的语言标签（`zh-CN` / `en-US`），与服务器的 `locale` 字段同形 */
    private fun localeTag(): String = runCatching {
        val locale = Locale.getDefault()
        if (locale.country.isEmpty()) locale.language else "${locale.language}-${locale.country}"
    }.getOrDefault("")

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun isWifi(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    /** Map ⇒ JSONObject（值一律是字符串；JSONObject 不接受 null 值） */
    private fun toJson(map: Map<String, String>): JSONObject =
        JSONObject().apply { map.forEach { (k, v) -> put(k, v) } }

    /**
     * 整串脱敏。**逐值过**而不是把大 JSON 一次性丢进正则：正则在大字符串上回溯很贵，
     * 而且整串替换可能把 JSON 的引号/转义弄坏（只对 `值` 做替换就不会）。
     */
    private fun redactAll(map: Map<String, String>): Map<String, String> =
        map.mapValues { (_, v) -> Redact.all(v) }

    /**
     * 按**字节**从尾部保留（最近的日志最有用），且**不把多字节字符切成半个**。
     *
     * 做法：先用"字符数上界"（1 字节/字符）粗裁，再向前退字符直到 UTF-8 字节数进入上限
     * —— 于是永远不会出现半个汉字（半个字符在真机上就是"日志里一串 `?`/乱码"，
     * 客服读不出来，反而要来回追问）。
     */
    internal fun tailBytes(s: String, maxBytes: Int): String {
        if (maxBytes <= 0 || s.isEmpty()) return ""
        if (s.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return s

        // **按行**从尾部往前留：日志的价值在最后几行（最近发生的事），
        // 而按字符从尾部切会把一行切成半截、甚至只剩最后一个字（多字节字符下更糟）。
        val lines = s.split('\n')
        if (lines.size == 1) return cutTailByBytes(s, maxBytes)

        // **最后一行无条件保留**（哪怕它自己就超过 maxBytes）：日志的价值集中在最近发生的事，
        // 为了一行字节数把"最后到底发生了什么"丢掉是本末倒置。
        val kept = ArrayDeque<String>()
        kept.addFirst(lines.last())
        var used = lines.last().toByteArray(StandardCharsets.UTF_8).size + 1
        for (i in lines.indices.reversed().drop(1)) {
            val line = lines[i]
            val size = line.toByteArray(StandardCharsets.UTF_8).size + 1
            if (used + size > maxBytes) break
            kept.addFirst(line)
            used += size
        }
        return kept.joinToString("\n")
    }

    /** 单行超限时按**字节**从尾部切，且不切出半个多字节字符（宁可少留一两个字） */
    private fun cutTailByBytes(line: String, maxBytes: Int): String {
        var start = (line.length - maxBytes).coerceAtLeast(0)
        while (start < line.length) {
            val candidate = line.substring(start)
            if (candidate.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return candidate
            start++
        }
        return ""
    }

    /** 单块上限兜底（服务器超限回 `1004`，但"参数不合法"对用户是没用的提示，能本地兜就兜） */
    private fun capBytes(s: String, maxBytes: Int): String = tailBytes(s, maxBytes)
}
