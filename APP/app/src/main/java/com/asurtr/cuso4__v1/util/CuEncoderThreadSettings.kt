package com.asurtr.cuso4__v1.util

/**
 * 编码线程模式（只影响并行度，不改变任何位流分支）。
 *
 * 口径：
 *  - 开发者模式关闭 ⇒ **强制多线程**（用户不可见该开关）；
 *  - 开发者模式打开 ⇒ 使用用户在开发者设置里的选择；默认多线程；
 *  - 单线程/多线程只并行“逐块 DCT + AC 能量”，输出必须逐字节一致。
 */
object CuEncoderThreadSettings {

    @Volatile
    private var requestedMultiThread = true

    /** 进程启动时从 [PreferenceHelper] 载入；默认 true。 */
    fun init(persistedMultiThread: Boolean) {
        requestedMultiThread = persistedMultiThread
    }

    /** 开发者设置里的原始选择（默认多线程）。 */
    fun isRequestedMultiThread(): Boolean = requestedMultiThread

    fun setRequestedMultiThread(enabled: Boolean) {
        requestedMultiThread = enabled
    }

    /**
     * 实际生效模式：非开发者模式永远多线程；开发者模式下才允许切到单线程。
     */
    fun isMultiThreadEnabled(): Boolean =
        !DeveloperMode.isEnabled() || requestedMultiThread
}
