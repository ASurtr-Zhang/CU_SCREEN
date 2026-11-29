package com.asurtr.cuso4__v1.glasses

import android.content.Context
import androidx.annotation.StringRes

/**
 * 眼镜屏上的一段**待解析文案**（V2 §5 / §13）。
 *
 * 为什么不是 `String`：眼镜屏的每一行都必须来自 `strings.xml`（zh/en 成对、≤20 字、无技术词），
 * 而眼镜层是应用级单例、拿不到 Activity 的 `getString` 时机也在变化。所以：
 *  · 构建屏内容时只产出 `@StringRes + 参数`（纯 Kotlin，可 JVM 单测）；
 *  · 真正发屏前（[GlassesScreenRenderer]）才用 `Context.getString` 解析；
 *  · 参数里允许嵌套 [GlassesText]（例如“状态文案 + 电量”），解析时递归。
 *
 * `res = 0` 表示空文案（发屏时写成空串清空该行，不隐藏节点，V2 §5.9）。
 */
data class GlassesText(
    @StringRes val res: Int,
    val args: List<Any> = emptyList(),
) {

    fun resolve(context: Context): String {
        if (res == 0) return ""
        val values = args.map { arg ->
            if (arg is GlassesText) arg.resolve(context) else arg
        }.toTypedArray()
        return if (values.isEmpty()) {
            context.getString(res)
        } else {
            context.getString(res, *values)
        }
    }

    companion object {
        fun of(@StringRes res: Int, vararg args: Any): GlassesText =
            GlassesText(res, args.toList())
    }
}
