package com.mangalens.autotranslate.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight pinch-to-zoom & pan manga viewer that maps tap points back into exact
 * raw image coordinates so users can tap any bubble to edit its translation before exporting.
 */
class ZoomableMangaView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onImageTapped: ((bmpX: Float, bmpY: Float) -> Unit)? = null

    private var bitmap: Bitmap? = null
    private val drawMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val matrixValues = FloatArray(9)

    private var baseScale = 1f
    private var currentScale = 1f
    private val minZoom = 1f
    private val maxZoom = 4.5f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgColor = Color.rgb(16, 17, 22)

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val targetScale = (currentScale * factor).coerceIn(minZoom, maxZoom)
                val appliedFactor = targetScale / currentScale
                currentScale = targetScale
                drawMatrix.postScale(appliedFactor, appliedFactor, detector.focusX, detector.focusY)
                clampTranslation()
                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentScale > 1.25f) {
                    resetTransform()
                } else {
                    val target = 2.2f
                    val applied = target / currentScale
                    currentScale = target
                    drawMatrix.postScale(applied, applied, e.x, e.y)
                    clampTranslation()
                    invalidate()
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val bmp = bitmap ?: return false
                if (drawMatrix.invert(inverseMatrix)) {
                    val pts = floatArrayOf(e.x, e.y)
                    inverseMatrix.mapPoints(pts)
                    if (pts[0] >= 0f && pts[0] <= bmp.width && pts[1] >= 0f && pts[1] <= bmp.height) {
                        onImageTapped?.invoke(pts[0], pts[1])
                        return true
                    }
                }
                return false
            }
        }
    )

    fun setImageBitmap(newBitmap: Bitmap?, preserveZoom: Boolean = false) {
        val old = bitmap
        bitmap = newBitmap
        if (!preserveZoom || old == null || newBitmap == null ||
            old.width != newBitmap.width || old.height != newBitmap.height
        ) {
            resetTransform()
        } else {
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetTransform()
    }

    fun resetTransform() {
        val bmp = bitmap
        if (bmp == null || width <= 0 || height <= 0) {
            invalidate()
            return
        }
        val scaleX = width.toFloat() / bmp.width.toFloat()
        val scaleY = height.toFloat() / bmp.height.toFloat()
        baseScale = min(scaleX, scaleY)
        currentScale = 1f

        val dx = (width - bmp.width * baseScale) / 2f
        val dy = (height - bmp.height * baseScale) / 2f

        drawMatrix.reset()
        drawMatrix.postScale(baseScale, baseScale)
        drawMatrix.postTranslate(dx, dy)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        val bmp = bitmap ?: return
        if (!bmp.isRecycled) {
            canvas.drawBitmap(bmp, drawMatrix, bitmapPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && currentScale > 1.01f) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    drawMatrix.postTranslate(dx, dy)
                    clampTranslation()
                    invalidate()
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_UP -> {
                isDragging = false
            }
        }
        return true
    }

    private fun clampTranslation() {
        val bmp = bitmap ?: return
        val rect = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        drawMatrix.mapRect(rect)

        var dx = 0f
        var dy = 0f

        if (rect.width() <= width) {
            dx = (width - rect.width()) / 2f - rect.left
        } else {
            if (rect.left > 0f) dx = -rect.left
            else if (rect.right < width) dx = width - rect.right
        }

        if (rect.height() <= height) {
            dy = (height - rect.height()) / 2f - rect.top
        } else {
            if (rect.top > 0f) dy = -rect.top
            else if (rect.bottom < height) dy = height - rect.bottom
        }

        if (dx != 0f || dy != 0f) {
            drawMatrix.postTranslate(dx, dy)
        }
        drawMatrix.getValues(matrixValues)
        currentScale = max(minZoom, matrixValues[Matrix.MSCALE_X] / baseScale.coerceAtLeast(0.0001f))
    }
}
