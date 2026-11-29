package com.asurtr.cuso4__v1.util

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **开发者模式**（UI_COPY 规范 §3，B2b）。
 *
 * 定位：全 APP 唯一的开关 + 唯一的可观察状态源。
 *  · **默认关闭**，持久化在 [BLEConstants.PREF_DEVELOPER_MODE]；
 *  · 入口 = 版本号连续点按 [TAP_COUNT] 次（时间窗 [TAP_WINDOW_MS]），由
 *    [TapCounter] 判定（纯 Kotlin，可脱离 Android 单测）；
 *  · 界面统一观察 [enabled] 决定技术信息（SN/容量/校验/错误码/日志/文件信息…）的
 *    **整块可见性**；关闭时相关控件 `GONE`，且不再往里写技术文本 ——
 *    不是"显示 0 / 占位符"。
 *
 * 为什么不做成 `PreferenceHelper` 的一个 getter：这个状态要被多个页面同时观察并**即时**
 * 响应（7 连击后当场隐藏/显示），所以需要一条进程级 LiveData；持久化仍走
 * [PreferenceHelper]（SharedPreferences 的唯一入口）。
 *
 * 单测：[bind] 允许注入内存假 store，默认值/持久化/切换全部可测。
 */
object DeveloperMode {

    /** 连续点按次数（规范 §3：7 次） */
    const val TAP_COUNT = 7

    /** 7 次点按必须落在同一个时间窗内（毫秒）；超过则重新计数 */
    const val TAP_WINDOW_MS = 3_000L

    /** 持久化接缝：生产 = PreferenceHelper，单测 = 内存假实现 */
    interface Store {
        fun read(): Boolean
        fun write(enabled: Boolean)
    }

    private val _enabled = MutableLiveData(false)

    /** 供界面观察的开关状态（只读） */
    val enabled: LiveData<Boolean> = _enabled

    @Volatile
    private var current = false

    @Volatile
    private var store: Store? = null

    /** 进程启动时调用一次（`CUSO4Application.onCreate`）；之后 [isEnabled] 可全局读取 */
    fun init(context: Context) {
        val prefs = PreferenceHelper(context.applicationContext)
        bind(object : Store {
            override fun read(): Boolean = prefs.isDeveloperMode()

            override fun write(enabled: Boolean) = prefs.setDeveloperMode(enabled)
        })
    }

    /** 注入存储并载入持久化值（单测用；`null` = 清空内存状态并回到默认关闭） */
    internal fun bind(newStore: Store?) {
        store = newStore
        current = newStore?.read() ?: false
        _enabled.postValue(current)
    }

    /** 当前是否开启；未初始化 ⇒ `false`（安全默认） */
    fun isEnabled(): Boolean = current

    /** 显式设置（入口只有 7 连击，但设置页/测试可直接调用） */
    fun setEnabled(enabled: Boolean) {
        current = enabled
        store?.write(enabled)
        _enabled.postValue(enabled)
    }

    /** 翻转并返回新状态（7 连击命中时调用） */
    fun toggle(): Boolean {
        setEnabled(!current)
        return current
    }

    /**
     * 版本号"连续点按"计数器（纯 Kotlin，时间由调用方传入，便于单测虚拟时钟）。
     *
     * 判定口径：从**第一次**点按起 [windowMs] 内累计到 [required] 次即命中；
     * 超窗或命中后归零。6 次不触发，命中后不会因为第 8 次再翻一次。
     */
    class TapCounter(
        private val required: Int = TAP_COUNT,
        private val windowMs: Long = TAP_WINDOW_MS
    ) {
        private var count = 0
        private var firstAtMs = 0L

        /** @return true = 本次点按凑满 [required] 次（调用方应翻转开关并归零提示） */
        fun tap(nowMs: Long): Boolean {
            if (count == 0 || nowMs - firstAtMs > windowMs) {
                count = 1
                firstAtMs = nowMs
            } else {
                count++
            }
            if (count >= required) {
                reset()
                return true
            }
            return false
        }

        fun reset() {
            count = 0
            firstAtMs = 0L
        }

        /** 当前已累计次数（诊断/单测用） */
        val tapCount: Int get() = count
    }
}
