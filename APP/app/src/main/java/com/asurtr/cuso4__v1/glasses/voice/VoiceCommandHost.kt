package com.asurtr.cuso4__v1.glasses.voice

/**
 * 执行层接缝（P5c）：把**语义动作**落到现有通道。
 *
 * 生产实现 = `AppVoiceCommandHost`（ConnectionArbiter / BLEClient / GenerationController /
 * FileTransferManager / GlassesSessionController）；单测注入同步假实现，因此
 * “顺序执行、任一步失败即停、二次确认门控”都能在 JVM 里穷举。
 *
 * 线程：主线程调用；实现必须在**动作真正完成/如实失败后**才回调 [onDone]，不能“写完就报成功”。
 */
interface VoiceCommandHost {
    fun execute(step: VoiceStep, onDone: (VoiceActionResult) -> Unit)
}
