package com.asurtr.cuso4__v1.glasses

/**
 * 自动选屏（P1 的“屏幕状态机”）。
 *
 * 会话维度（[GlassesPhase]）与屏幕维度分开：
 *  · 未 `Started` ⇒ **没有画面通道**（能力 API 不可用），屏上什么都不发；
 *  · `Started` 后：
 *    - 有 CUSO4 设备连接 ⇒ [GlassesScreen.Status]（单设备状态）；
 *    - 无 CUSO4 设备连接 ⇒ [GlassesScreen.NoDevice]（引导去手机设备页）。
 *
 * `Devices / Switch / Camera / Notice` 不是自动屏：P2 输入（或 P1 debug 入口）通过
 * [manual] 指定；`manual = null` 时回到自动选择。设备在“手动屏”期间掉线时，
 * 控制器仍保持手动屏（例如相机屏要显示“未连接/等待”），直到用户返回或会话结束。
 */
object GlassesScreenSelector {

    /** 按上下文决定自动屏。 */
    fun auto(facts: GlassesFacts): GlassesScreen =
        if (facts.connected) GlassesScreen.Status else GlassesScreen.NoDevice

    /** 实际显示的屏：手动指定优先，否则自动。 */
    fun current(manual: GlassesScreen?, facts: GlassesFacts): GlassesScreen =
        manual ?: auto(facts)
}
