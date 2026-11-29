package com.asurtr.cuso4__v1.util

import android.content.Context
import android.content.res.Configuration
import com.asurtr.cuso4__v1.ble.BLEConstants
import java.util.Locale

/**
 * 中英界面切换。语言只存一个键 [BLEConstants.PREF_LANGUAGE], 取值为 `zh` / `en`;
 * 缺省中文。切换后由调用方 `Activity.recreate()` 让资源重新加载。
 */
object LocaleHelper {

    const val LANG_ZH = "zh"
    const val LANG_EN = "en"

    /** 把语言写进 Configuration 并返回新的 Context (供 attachBaseContext 使用) */
    fun setLocale(context: Context, language: String): Context {
        val locale = if (language == LANG_EN) Locale("en") else Locale("zh", "CN")
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }

    /** 按已保存的语言返回配置好的 Context; 缺省中文 */
    fun applyLocale(context: Context): Context =
        setLocale(context, readLanguage(context))

    /** 中英互换并落盘; 不做 recreate, 由调用方决定刷新时机 */
    fun toggleLanguage(context: Context) {
        val next = if (readLanguage(context) == LANG_ZH) LANG_EN else LANG_ZH
        prefs(context).edit().putString(BLEConstants.PREF_LANGUAGE, next).apply()
    }

    private fun readLanguage(context: Context): String =
        prefs(context).getString(BLEConstants.PREF_LANGUAGE, LANG_ZH) ?: LANG_ZH

    private fun prefs(context: Context) =
        context.getSharedPreferences(BLEConstants.PREFS_NAME, Context.MODE_PRIVATE)
}
