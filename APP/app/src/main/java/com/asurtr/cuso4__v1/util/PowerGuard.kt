package com.asurtr.cuso4__v1.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * **后台生成的省电门禁**（V4.9.17）。
 *
 * ## 为什么需要它
 * 生成一份 `.cu` 是几十秒到几分钟的长活。V4.9.15 起它跑在**前台服务**里（进程优先级够高），
 * 但只要系统把本应用放进**电池优化**名单，锁屏或切后台后仍可能被**冻结**（Doze / 各 ROM 的
 * 省电策略）——用户的报障原话就是"容易后台生成一半后停下来"。
 *
 * 两道防线（这一版都补上）:
 *  1. **CPU 不停**：生成期间持 `PARTIAL_WAKE_LOCK`（见 `service/GenerationService`）——
 *     屏幕熄灭后 CPU 仍要跑，否则进度会停在同一格不动;
 *  2. **进程不被冻结**：引导用户**关闭电池优化**（本文件），并在系统设置里允许自启动/后台运行。
 *
 * ## 边界
 *  · 这里**只做判断与"给一个 Intent"**，不弹窗、不决定文案 —— 界面自己决定怎么问;
 *  · 关不关是**用户的决定**：拒绝/不理会也照常生成（只是后台可能被掐），绝不因此拦生成;
 *  · `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 属于受限权限（Google Play 对它有政策要求），
 *    本应用是随硬件分发的工具，不上架商店 —— 这道门禁的用户可见行为（点"生成"时弹一次对话框、
 *    两个按钮都开始生成、ROM 不认这个 action 就退到电池优化列表页）记在 README
 *    「三、功能概览 → 图片队列与 `.cu` 生成」的「后台生成防中断（V4.9.17）」一行里。
 */
object PowerGuard {

    /** 当前是否已被系统"忽略电池优化"（= 不会被省电策略冻结）。查不到 ⇒ 当作没忽略。 */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    /**
     * 请求忽略电池优化的 Intent（系统弹窗"是否允许应用在后台运行"）。
     *
     * 个别 ROM 不认这个 action ⇒ 调用方用 [settingsIntent] 兜底（见 [firstResolvable]）。
     */
    @SuppressLint("BatteryLife")
    fun requestIgnoreIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.fromParts("package", context.packageName, null))

    /** 电池优化**列表页**（用户自己找到本应用再选"不优化"）—— 最通用的兜底入口。 */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * 开设置页: 优先直接请求忽略（一步到位）, ROM 不支持就退到列表页。
     *
     * @return true = 至少发出去了一个 Intent; false = 都不可用（调用方只提示, 不报错）
     */
    // minSdk=31 ⇒ 恒有"忽略电池优化"那条（V4.11.16 去掉无谓的 M 判定）
    fun openBatterySettings(context: Context): Boolean = firstResolvable(
        context,
        listOf(requestIgnoreIntent(context), settingsIntent())
    )

    /** 依次尝试若干个 Intent, 发出第一个能解析的; 全都不可解析 ⇒ false（不抛异常）。 */
    private fun firstResolvable(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            val ok = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
