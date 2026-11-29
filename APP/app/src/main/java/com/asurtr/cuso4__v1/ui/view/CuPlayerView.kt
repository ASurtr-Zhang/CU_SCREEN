package com.asurtr.cuso4__v1.ui.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.util.CuDecoder

/**
 * `.cu` 帧显示视图: 1:1 画幅居中显示, 支持旋转与亮度模拟。
 *
 * 只负责"把当前帧画出来": 帧数据由 [com.asurtr.cuso4__v1.ui.fragment.PreviewFragment]
 * 通过 [showFrame] 推入, 播放时钟也在那边 —— 视图自身不持有定时器,
 * 页面不可见时不会留下任何后台工作。
 */
class CuPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 复用同一份缓冲与 Bitmap: 30FPS 播放期间零分配 */
    private val frame565 = ByteArray(BLEConstants.CU_FRAME_BYTES)
    private val argb = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
    private val bitmap = Bitmap.createBitmap(
        BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
    )
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    /** 旋转档位: 0/1/2/3 → 0°/90°/180°/270° (对应固件 CMD 0x2B) */
    var rotationQuarter: Int = 0
        set(value) {
            val v = ((value % 4) + 4) % 4
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** 亮度模拟 0..1 (对应固件背光 PWM); 0% 保留 [MIN_VISIBLE] 底亮, 见该常量注释 */
    var brightness: Float = 1f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v == field) return
            field = v
            applyBrightnessFilter()
            invalidate()
        }

    init {
        setBackgroundColor(Color.BLACK)
        applyBrightnessFilter()
    }

    /** 推入一帧 (长度必须为 [BLEConstants.CU_FRAME_BYTES]) 并请求重绘 */
    fun showFrame(src565: ByteArray) {
        require(src565.size == BLEConstants.CU_FRAME_BYTES) {
            "帧长度必须是 ${BLEConstants.CU_FRAME_BYTES}, 实际 ${src565.size}"
        }
        System.arraycopy(src565, 0, frame565, 0, frame565.size)
        CuDecoder.rgb565ToArgb(frame565, argb)
        bitmap.setPixels(
            argb, 0, BLEConstants.CU_FRAME_WIDTH, 0, 0,
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
        )
        invalidate()
    }

    /** 黑屏 (未载入 / 载入失败时) */
    fun showBlank() {
        java.util.Arrays.fill(argb, Color.BLACK)
        bitmap.setPixels(
            argb, 0, BLEConstants.CU_FRAME_WIDTH, 0, 0,
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
        )
        invalidate()
    }

    private fun applyBrightnessFilter() {
        val scale = MIN_VISIBLE + (1f - MIN_VISIBLE) * brightness
        // setScale 是 4 参数 (r,g,b,a): alpha 恒为 1, 只压 RGB
        val matrix = ColorMatrix().apply { setScale(scale, scale, scale, 1f) }
        paint.colorFilter = ColorMatrixColorFilter(matrix)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width, height).toFloat()
        if (side <= 0f) return

        val left = (width - side) / 2f
        val top = (height - side) / 2f
        dst.set(left, top, left + side, top + side)

        if (rotationQuarter == 0) {
            canvas.drawBitmap(bitmap, null, dst, paint)
        } else {
            // 画幅是正方形, 绕中心旋转后仍落在同一方块内, 不会被裁掉
            val save = canvas.save()
            canvas.rotate(rotationQuarter * 90f, width / 2f, height / 2f)
            canvas.drawBitmap(bitmap, null, dst, paint)
            canvas.restoreToCount(save)
        }
    }

    private companion object {
        /**
         * 亮度 0% 时的底亮。设备上背光 0% 就是全黑, 但预览全黑会让人误判成"渲染坏了",
         * 所以只留一点点可见度; 100% 时与设备全亮一致。
         */
        const val MIN_VISIBLE = 0.05f
    }
}
