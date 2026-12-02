package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R

/** 拒绝拍照的原因（每一条都有固定用户文案；技术细节只进诊断）。 */
enum class GlassesPhotoDeny(@StringRes val textRes: Int) {
    /** CUSO4 设备未连接：拍照后没有可播放的设备。 */
    NOT_CONNECTED(R.string.glasses_notice_not_connected),

    /**
     * **眼镜自己的单张直生**正在生成：此时再拍会替换/删除它正在裁切的源图，
     * 所以拒绝拍照（P3c 起只拦这一种；手机队列生成**不**拦，见 [GlassesPhotoGate.singleGenerating]）。
     */
    SINGLE_GENERATING(R.string.glasses_notice_generating_wait),

    /** 正在向设备传输：空口优先给传输，不拍照。 */
    TRANSFERRING(R.string.glasses_notice_transferring_wait),

    /** 图片页队列端口未安装（APP 界面未打开）：拍完无处入队。 */
    NO_QUEUE(R.string.glasses_notice_need_app),

    /** 队列里已有文字/GIF/视频/导入素材：入队会清空它们，所以不拍。 */
    OTHER_MATERIAL(R.string.glasses_notice_queue_other),

    /** 队列图片张数已到容量上限。 */
    QUEUE_FULL(R.string.glasses_notice_queue_full),

    /** 上一次 `takePhoto` 还没回来（单飞）。 */
    BUSY(R.string.glasses_busy),

    /** 队列端口存在但读不到容量（极少见；按忙处理，不拍）。 */
    NO_CAPACITY(R.string.glasses_notice_need_app),
    ;
}

/** 拍照前置门控的输入快照（全部是读到的实时值，纯数据）。 */
data class GlassesPhotoGate(
    val connected: Boolean,
    /**
     * **眼镜单张直生**是否在跑（`owner=GLASSES_SINGLE`）。
     *
     * P3c：手机图片队列的生成**不算**——多张照片可以继续入队，autoGen 用 pending
     * 事件串行化；只有单张直生会替换正在使用的源图，必须等它结束。
     */
    val singleGenerating: Boolean,
    val transferring: Boolean,
    val portAvailable: Boolean,
    val queueSize: Int,
    val capacity: Int,
    val otherMaterial: Boolean,
    val capturing: Boolean = false,
    /** 本次拍照前是否会先清空队列（单张恒清；多张遇非图片素材也清）。 */
    val replaceQueue: Boolean = false,
)

/** 门控结论。 */
sealed interface GlassesPhotoDecision {
    data object Allow : GlassesPhotoDecision
    data class Deny(val reason: GlassesPhotoDeny) : GlassesPhotoDecision
}

/**
 * 拍照入队策略（修 P0 遗留：`addImages` 会取消生成并清掉文字/GIF/视频）。
 *
 * 判定顺序**固定**，每个原因都有独立文案：
 * 1. 设备未连接；
 * 2. **眼镜单张直生**正在生成 ⇒ “正在生成，稍后拍”（保护它正在裁切的源图）；
 *    P3c：手机队列生成不拦——照片继续入队，autoGen 只记一条 pending，等生成结束再跑；
 * 3. 正在传输（`FileTransferManager`）⇒ “正在传输，稍后拍”，**不拍照**；
 * 4. 队列端口/容量不可用；
 * 5. 队列里有非图片素材 ⇒ 拒绝（**绝不走会清素材的 addImages 分支**）；
 * 6. 队列已满；
 * 7. 已有拍照在飞（单飞）。
 *
 * 纯函数：不读 Android、不写队列，单测可穷举。
 */
object GlassesPhotoPolicy {

    fun decide(gate: GlassesPhotoGate): GlassesPhotoDecision = when {
        !gate.connected -> deny(GlassesPhotoDeny.NOT_CONNECTED)
        gate.singleGenerating -> deny(GlassesPhotoDeny.SINGLE_GENERATING)
        gate.transferring -> deny(GlassesPhotoDeny.TRANSFERRING)
        !gate.portAvailable -> deny(GlassesPhotoDeny.NO_QUEUE)
        gate.otherMaterial && !gate.replaceQueue -> deny(GlassesPhotoDeny.OTHER_MATERIAL)
        gate.capacity <= 0 -> deny(GlassesPhotoDeny.NO_CAPACITY)
        gate.queueSize >= gate.capacity && !gate.replaceQueue -> deny(GlassesPhotoDeny.QUEUE_FULL)
        gate.capturing -> deny(GlassesPhotoDeny.BUSY)
        else -> GlassesPhotoDecision.Allow
    }

    /** 还能拍几张（屏上“还可拍 N 张”用；容量未知时返回 0）。 */
    fun remainingSlots(gate: GlassesPhotoGate): Int =
        if (gate.capacity <= 0) 0 else (gate.capacity - gate.queueSize).coerceAtLeast(0)

    private fun deny(reason: GlassesPhotoDeny): GlassesPhotoDecision =
        GlassesPhotoDecision.Deny(reason)
}
