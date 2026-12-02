package com.asurtr.cuso4__v1.ui.glasses

import android.net.Uri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.asurtr.cuso4__v1.glasses.GlassesAppendReject
import com.asurtr.cuso4__v1.glasses.GlassesAppendResult
import com.asurtr.cuso4__v1.glasses.GlassesQueuePort
import com.asurtr.cuso4__v1.viewmodel.ImageQueueViewModel
import java.io.File

/**
 * [GlassesQueuePort] 的 Activity 侧实现（V2 §3.3）。
 *
 * 必须用**与图片页同一个** ViewModel 实例：`ImageQueueFragment` 用 `activityViewModels()`，
 * 这里用 `ViewModelProvider(activity)`（同 store/默认 key）。不复制队列、不重复裁切。
 *
 * 生命周期：`MainActivity.onCreate` 装入、`onDestroy` 置空；Activity 销毁后端口为 null，
 * 眼镜拍照会提示“请打开 APP 后再拍照”（不把照片丢到一个没人看的队列里）。
 */
class GlassesQueueBridge(
    private val activity: FragmentActivity,
) : GlassesQueuePort {

    private val vm: ImageQueueViewModel
        get() = ViewModelProvider(activity)[ImageQueueViewModel::class.java]

    override fun queueSize(): Int = runCatching { vm.glassesQueueSize() }.getOrDefault(0)

    override fun capacity(): Int = runCatching { vm.glassesCapacity() }.getOrDefault(0)

    override fun hasBlockingMaterial(): Boolean =
        runCatching { vm.glassesHasBlockingMaterial() }.getOrDefault(true)

    override fun appendPhoto(
        file: File,
        delayMs: Long,
        clearQueue: Boolean,
        onResult: (GlassesAppendResult) -> Unit,
    ) {
        runCatching {
            vm.appendGlassesPhoto(Uri.fromFile(file), delayMs, clearQueue, onResult)
        }.onFailure {
            onResult(GlassesAppendResult.Rejected(GlassesAppendReject.IMAGE_FAILED))
        }
    }

    /** P5c：语音“生成”复用图片页同一个 `generateCuFile()`。 */
    override fun generate(): Boolean = runCatching { vm.glassesGenerate() }.getOrDefault(false)
}
