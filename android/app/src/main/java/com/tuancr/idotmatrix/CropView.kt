package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Interactive crop rectangle over a picture or GIF first frame.
 * Drag a corner or edge handle to resize; drag inside the box to move it.
 * [crop] is always normalized (0..1) relative to the source image.
 */
class CropView(context: Context) : View(context) {

    private var source: Bitmap? = null
    private val imageRect = RectF()

    var crop: ImageConverter.CropRect = ImageConverter.CropRect.FULL
        set(value) {
            field = value.normalized()
            invalidate()
        }

    /** Fixed aspect ratio while dragging corners; [ImageConverter.CropAspect.FREE] enables edges and free resize. */
    var aspect: ImageConverter.CropAspect = ImageConverter.CropAspect.SQUARE
        set(value) {
            field = value
            updateContentDescription()
            invalidate()
        }

    var onCropChanged: ((ImageConverter.CropRect) -> Unit)? = null

    private enum class Mode {
        MOVE, LEFT, TOP, RIGHT, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT,
    }

    private var dragMode: Mode? = null
    private var downCrop = ImageConverter.CropRect.FULL
    private var downX = 0f
    private var downY = 0f

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint().apply {
        color = Color.argb(155, 6, 12, 24)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PixelTheme.ACCENT
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }

    init {
        isClickable = true
        isFocusable = true
        updateContentDescription()
    }

    private fun updateContentDescription() {
        contentDescription = if (aspect.ratio == null) {
            "Crop area, free ratio. Drag corners or edges to resize, drag inside to move."
        } else {
            "Crop area, ${aspect.label}. Drag corners to resize, drag inside to move."
        }
    }

    fun setSource(bitmap: Bitmap?) {
        source = bitmap
        invalidate()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun updateImageRect() {
        val bmp = source ?: return
        val pad = dp(12f)
        val availW = (width - pad * 2f).coerceAtLeast(1f)
        val availH = (height - pad * 2f).coerceAtLeast(1f)
        val scale = min(availW / bmp.width, availH / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f
        imageRect.set(left, top, left + drawW, top + drawH)
    }

    private fun screenRect(c: ImageConverter.CropRect): RectF {
        val r = imageRect
        return RectF(
            r.left + c.left * r.width(),
            r.top + c.top * r.height(),
            r.left + c.right * r.width(),
            r.top + c.bottom * r.height(),
        )
    }

    private fun hitMode(x: Float, y: Float): Mode? {
        val cs = screenRect(crop)
        val cornerReach = dp(22f)
        val edgeReach = dp(14f)

        val corners = listOf(
            Triple(Mode.TOP_LEFT, cs.left, cs.top),
            Triple(Mode.TOP_RIGHT, cs.right, cs.top),
            Triple(Mode.BOTTOM_LEFT, cs.left, cs.bottom),
            Triple(Mode.BOTTOM_RIGHT, cs.right, cs.bottom),
        )
        val nearest = corners.minByOrNull { (_, cx, cy) -> hypot(x - cx, y - cy) }
        if (nearest != null && hypot(x - nearest.second, y - nearest.third) <= cornerReach) {
            return nearest.first
        }
        if (aspect.ratio == null) {
            val withinY = y in cs.top..cs.bottom
            val withinX = x in cs.left..cs.right
            if (withinY && abs(x - cs.left) <= edgeReach) return Mode.LEFT
            if (withinY && abs(x - cs.right) <= edgeReach) return Mode.RIGHT
            if (withinX && abs(y - cs.top) <= edgeReach) return Mode.TOP
            if (withinX && abs(y - cs.bottom) <= edgeReach) return Mode.BOTTOM
        }
        if (cs.contains(x, y)) return Mode.MOVE
        return null
    }

    private fun cornerOf(mode: Mode): ImageConverter.CropCorner? = when (mode) {
        Mode.TOP_LEFT -> ImageConverter.CropCorner.TOP_LEFT
        Mode.TOP_RIGHT -> ImageConverter.CropCorner.TOP_RIGHT
        Mode.BOTTOM_LEFT -> ImageConverter.CropCorner.BOTTOM_LEFT
        Mode.BOTTOM_RIGHT -> ImageConverter.CropCorner.BOTTOM_RIGHT
        else -> null
    }

    private fun dragCrop(mode: Mode, start: ImageConverter.CropRect, dx: Float, dy: Float): ImageConverter.CropRect {
        val minSize = 0.05f
        var l = start.left
        var t = start.top
        var r = start.right
        var b = start.bottom
        when (mode) {
            Mode.MOVE -> {
                val w = r - l
                val h = b - t
                val nl = (l + dx).coerceIn(0f, 1f - w)
                val nt = (t + dy).coerceIn(0f, 1f - h)
                return ImageConverter.CropRect(nl, nt, nl + w, nt + h)
            }
            Mode.LEFT, Mode.TOP_LEFT, Mode.BOTTOM_LEFT ->
                l = (l + dx).coerceIn(0f, r - minSize)
            Mode.RIGHT, Mode.TOP_RIGHT, Mode.BOTTOM_RIGHT ->
                r = (r + dx).coerceIn(l + minSize, 1f)
            else -> Unit
        }
        when (mode) {
            Mode.TOP, Mode.TOP_LEFT, Mode.TOP_RIGHT ->
                t = (t + dy).coerceIn(0f, b - minSize)
            Mode.BOTTOM, Mode.BOTTOM_LEFT, Mode.BOTTOM_RIGHT ->
                b = (b + dy).coerceIn(t + minSize, 1f)
            else -> Unit
        }
        return ImageConverter.CropRect(l, t, r, b)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (source == null || imageRect.width() <= 0f || imageRect.height() <= 0f) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val mode = hitMode(event.x, event.y) ?: return false
                dragMode = mode
                downCrop = crop
                downX = event.x
                downY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val mode = dragMode ?: return false
                val dx = (event.x - downX) / imageRect.width()
                val dy = (event.y - downY) / imageRect.height()
                val corner = cornerOf(mode)
                val bmp = source
                val next = if (corner != null && aspect.ratio != null && bmp != null) {
                    downCrop.resizedWithAspect(
                        corner,
                        dx * bmp.width,
                        dy * bmp.height,
                        bmp.width,
                        bmp.height,
                        aspect,
                    )
                } else {
                    dragCrop(mode, downCrop, dx, dy)
                }
                if (next != crop) {
                    crop = next
                    onCropChanged?.invoke(next)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode != null) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    dragMode = null
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(14, 22, 38))
        val bmp = source ?: return
        updateImageRect()
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) return
        canvas.drawBitmap(bmp, null, imageRect, imagePaint)

        val cs = screenRect(crop)
        // Dim everything outside the crop inside the image bounds.
        if (cs.top > imageRect.top) {
            canvas.drawRect(imageRect.left, imageRect.top, imageRect.right, cs.top, dimPaint)
        }
        if (cs.bottom < imageRect.bottom) {
            canvas.drawRect(imageRect.left, cs.bottom, imageRect.right, imageRect.bottom, dimPaint)
        }
        if (cs.left > imageRect.left) {
            canvas.drawRect(imageRect.left, cs.top, cs.left, cs.bottom, dimPaint)
        }
        if (cs.right < imageRect.right) {
            canvas.drawRect(cs.right, cs.top, imageRect.right, cs.bottom, dimPaint)
        }

        canvas.drawRect(cs, borderPaint)
        // Rule-of-thirds guides.
        for (i in 1..2) {
            val x = cs.left + cs.width() * i / 3f
            val y = cs.top + cs.height() * i / 3f
            canvas.drawLine(x, cs.top, x, cs.bottom, gridPaint)
            canvas.drawLine(cs.left, y, cs.right, y, gridPaint)
        }

        val cornerR = dp(7f)
        val edgeR = dp(5f)
        val corners = listOf(cs.left to cs.top, cs.right to cs.top, cs.left to cs.bottom, cs.right to cs.bottom)
        for ((x, y) in corners) {
            canvas.drawCircle(x, y, cornerR, handlePaint)
            canvas.drawCircle(x, y, cornerR, handleRingPaint)
        }
        if (aspect.ratio == null) {
            val midPoints = listOf(
                (cs.left + cs.right) / 2f to cs.top,
                (cs.left + cs.right) / 2f to cs.bottom,
                cs.left to (cs.top + cs.bottom) / 2f,
                cs.right to (cs.top + cs.bottom) / 2f,
            )
            for ((x, y) in midPoints) {
                canvas.drawCircle(x, y, edgeR, handlePaint)
                canvas.drawCircle(x, y, edgeR, handleRingPaint)
            }
        }
    }
}
