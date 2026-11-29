package com.asurtr.cuso4__v1.ui.adapter

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.asurtr.cuso4__v1.util.TextRenderer
import com.asurtr.cuso4__v1.util.TextSpec
import com.asurtr.cuso4__v1.viewmodel.ImageQueueViewModel

/**
 * 素材队列网格适配器。
 *
 * 队列规模很小 (受 .cu 记录数上限约束), 结构变化时用 notifyDataSetChanged 全量刷新即可;
 * 但**倍速变化**与**缩略图迟到**这两件事必须走**局部刷新**, 否则会踩两个坑:
 *
 *  1. **拖动倍速滑杆**: 一次拖动几十次事件, 每次都全量重建 ⇒ 每项都会重新绑定。
 *     视频项的缩略图以前就是在这里同步解码的（`MediaMetadataRetriever` 取一帧 + 扫一遍视频文件）,
 *     于是"拖一下滑杆卡一阵"。现在缩略图**只查缓存**（[videoThumbnailProvider]）,
 *     没命中就交给 [onVideoThumbnailMissing] 异步解码, 完成后界面调 [notifyVideoThumbnail] 局部补图;
 *  2. **输入框焦点**: 全量重建会 detach 正在编辑的输入框（历史崩溃来源, 见 [submitList]）。
 *
 * 缩略图来源: 图片/动画走 `BitmapFactory`（缓存文件）; 视频走 ViewModel 的帧缓存。
 */
class ImageQueueAdapter(
    private val context: Context,
    private val onDeleteClick: (Int) -> Unit,
    /** (position, 图片停留时长 ms) */
    private val onDelayChanged: (Int, Long) -> Unit,
    /** (position, 裁剪起点 ms, 裁剪终点 ms)；只有 MP4 项会用到，0 = 整段 */
    private val onTrimChanged: (Int, Long, Long) -> Unit,
    private val onItemClick: (Int) -> Unit,
    /** 视频时长（ms）的提供者：裁剪输入框据此钳位；未知时返回 0（只做下限校验） */
    private val videoDurationMsProvider: (() -> Long)? = null,
    /**
     * 视频缩略图**缓存查表**（`(uri, size) -> Bitmap?`）。**绑定路径上绝不解码**：
     * 缓存为空时返回 null，由 [onVideoThumbnailMissing] 去异步解码。
     */
    private val videoThumbnailProvider: ((Uri, Int) -> Bitmap?)? = null,
    /** 缓存没命中 ⇒ 请求异步解码一帧（解码完成后 ViewModel 会发信号, 界面再调 [notifyVideoThumbnail]） */
    private val onVideoThumbnailMissing: ((Uri, Int) -> Unit)? = null
) : RecyclerView.Adapter<ImageQueueViewHolder>() {

    private var items: List<ImageQueueViewModel.QueueItem> = emptyList()

    /** 由 RecyclerView 在 attach 时回填, 用于"布局中不可刷新"与刷新前收焦点 */
    private var recyclerView: RecyclerView? = null

    /** 缩略图长边像素: 360 保证 2 列大卡片下文字/图片不糊 ([V4.11.35] 由 120 提升) */
    private val thumbnailSize = 360

    /**
     * 文字项缩略图缓存（键 = 规格本身）。
     *
     * 文字项**独占队列**（一个 .cu 只有一种表示法），所以这里最多一项；用 `TextSpec` 当键是为了
     * "规格变了但列表没重建"时不会显示旧图（`data class` 的相等语义正好是这个意思）。
     */
    private val textThumbnails = HashMap<TextSpec, Bitmap>(2)

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        this.recyclerView = null
    }

    /**
     * 更新队列。三种情况分开处理（**能局部就不全量**）：
     *
     *  · **只有停留时长变** ⇒ 什么都不做（输入框本身就是最新值）;
     *  · **只有倍速变** ⇒ 逐项 `notifyItemChanged(pos, PAYLOAD_SPEED)`，只改那个文本：
     *    不重建视图、不动焦点、不解码缩略图（拖动滑杆走的就是这条路）;
     *  · 其它（增删项 / 换素材 / 裁剪改了 / 类型变了） ⇒ 全量重建，重建前先收焦点,
     *    若正处在布局或滚动中则延到下一帧（否则"参数必须是被滚动视图的后代"直接闪退）。
     */
    fun submitList(newItems: List<ImageQueueViewModel.QueueItem>) {
        val old = items
        val sameVisible = isSameVisibleContent(newItems)
        val speedOnly = !sameVisible && isSpeedOnlyChange(old, newItems)
        items = newItems
        if (sameVisible) return

        if (speedOnly) {
            for (i in newItems.indices) {
                if (old[i].speedPct != newItems[i].speedPct) {
                    notifyItemChanged(i, PAYLOAD_SPEED)
                }
            }
            return
        }

        val rv = recyclerView
        // 结构变化前先收焦点: 焦点若落在即将被回收的子视图上, 恢复焦点时会崩
        rv?.findFocus()?.clearFocus()
        if (rv != null && rv.isComputingLayout) {
            rv.post { notifyDataSetChanged() }
        } else {
            notifyDataSetChanged()
        }
    }

    /** 除 delayMs 与 speedPct 之外的可见内容是否完全一致（两者各有局部刷新通路） */
    private fun isSameVisibleContent(other: List<ImageQueueViewModel.QueueItem>): Boolean {
        if (other.size != items.size) return false
        for (i in items.indices) {
            val a = items[i]
            val b = other[i]
            if (a.uri != b.uri || a.type != b.type ||
                a.displayName != b.displayName ||
                a.trimStartMs != b.trimStartMs || a.trimEndMs != b.trimEndMs
            ) {
                return false
            }
        }
        return true
    }

    /** 除 speedPct 外**逐项一致**（含 delayMs） ⇒ 可以只刷倍速文本 */
    private fun isSpeedOnlyChange(
        old: List<ImageQueueViewModel.QueueItem>,
        other: List<ImageQueueViewModel.QueueItem>
    ): Boolean {
        if (old.size != other.size) return false
        for (i in old.indices) {
            val a = old[i]
            val b = other[i]
            if (a.uri != b.uri || a.type != b.type || a.displayName != b.displayName ||
                a.delayMs != b.delayMs ||
                a.trimStartMs != b.trimStartMs || a.trimEndMs != b.trimEndMs
            ) {
                return false
            }
        }
        return true
    }

    fun getItemAt(position: Int): ImageQueueViewModel.QueueItem? = items.getOrNull(position)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ImageQueueViewHolder {
        val binding = com.asurtr.cuso4__v1.databinding.ItemImageThumbnailBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ImageQueueViewHolder(binding)
    }

    /**
     * 局部刷新分发。载荷为空 = 框架要整项重绑（结构变化、`notifyItemChanged(pos)` 无载荷）。
     * 默认实现会忽略载荷直接调两参版本，所以这里必须显式覆盖。
     */
    override fun onBindViewHolder(
        holder: ImageQueueViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val item = items[position]
        for (payload in payloads) {
            when (payload) {
                PAYLOAD_SPEED -> holder.bindSpeed(item.speedPct)
                PAYLOAD_THUMBNAIL -> holder.bindThumbnail(thumbnailFor(item))
                else -> onBindViewHolder(holder, position)
            }
        }
    }

    override fun onBindViewHolder(holder: ImageQueueViewHolder, position: Int) {
        val item = items[position]
        holder.bind(
            orderNumber = position + 1,
            type = item.type,
            typeLabel = if (item.type == TYPE_TEXT) context.getString(R.string.tab_text) else item.type,
            delayMs = item.delayMs,
            speedPct = item.speedPct,
            trimStartMs = item.trimStartMs,
            trimEndMs = item.trimEndMs,
            videoDurationMs = videoDurationMsProvider?.invoke() ?: 0L,
            thumbnail = thumbnailFor(item),
            onDelayChanged = { newDelay -> onDelayChanged(position, newDelay) },
            onTrimChanged = { s, e -> onTrimChanged(position, s, e) },
            onDeleteClick = { onDeleteClick(position) },
            onItemClick = { onItemClick(position) }
        )
    }

    override fun getItemCount(): Int = items.size

    /**
     * 异步解码完成 ⇒ 只给视频项补一次缩略图（不动别的项、不动焦点）。
     * 由界面在 ViewModel 的"视频帧就绪"信号里调用。
     */
    fun notifyVideoThumbnail() {
        for (i in items.indices) {
            if (items[i].type == "video") {
                notifyItemChanged(i, PAYLOAD_THUMBNAIL)
                return
            }
        }
    }

    /**
     * 拖动倍速时直接改**已附着**项的"×N.N"文本。
     *
     * 拖动期间不写队列（那是松手时 [ImageQueueViewModel.commitSpeed] 的事）, 所以
     * 队列本身没有变化; 但界面上的文本必须跟着手指走 ⇒ 这里只改文本, 零副作用。
     */
    fun previewSpeedText(pct: Int) {
        val rv = recyclerView ?: return
        for (i in 0 until rv.childCount) {
            val holder = rv.getChildViewHolder(rv.getChildAt(i)) as? ImageQueueViewHolder ?: continue
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            val item = items.getOrNull(position) ?: continue
            if (item.type == "gif" || item.type == "video") holder.bindSpeed(pct)
        }
    }

    /**
     * 缩略图：图片/动画走 `BitmapFactory`（缓存文件）；**视频只查缓存** —— 解码是异步的，
     * 由 ViewModel 负责（`ensureVideoFrame`），否则绑定路径会把主线程钉死在解码上。
     * 导入项没有图片 (Uri.EMPTY), 直接返回 null 让 ViewHolder 显示占位图标。
     */
    private fun thumbnailFor(item: ImageQueueViewModel.QueueItem): Bitmap? {
        // 文字项（V4.10.0）: 用同一个渲染器画第 0 帧（**量化后的像素**）当缩略图, 按规格缓存
        if (item.type == TYPE_TEXT) {
            val spec = item.text ?: return null
            textThumbnails[spec]?.let { return it }
            val bmp = runCatching {
                TextRenderer(spec).use { it.thumbnailBitmap(thumbnailSize) }
            }.getOrNull() ?: return null
            textThumbnails[spec] = bmp
            return bmp
        }
        if (item.uri == Uri.EMPTY) return null
        if (item.type != "video") {
            return ImageProcessor.loadThumbnail(context, item.uri, thumbnailSize)
        }
        val cached = videoThumbnailProvider?.invoke(item.uri, thumbnailSize)
        if (cached == null) onVideoThumbnailMissing?.invoke(item.uri, thumbnailSize)
        return cached
    }

    companion object {
        /** 只刷倍速文本 */
        const val PAYLOAD_SPEED = "speed"

        /** 只刷缩略图（异步解码完成） */
        const val PAYLOAD_THUMBNAIL = "thumbnail"

        /** 文字项类型（与 `ImageQueueViewModel.TYPE_TEXT` 同一个字面量） */
        const val TYPE_TEXT = "text"
    }
}
