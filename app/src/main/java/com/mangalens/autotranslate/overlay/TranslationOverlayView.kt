package com.mangalens.autotranslate.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.res.ResourcesCompat
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.model.TranslatedOverlayItem
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen pass-through canvas that draws translated manga speech bubbles directly over
 * the original text with exact getLocationOnScreen() coordinate alignment and a friendly
 * hand-lettered comic font (Balsamiq Sans Bold).
 */
class TranslationOverlayView(context: Context) : View(context) {

    private var items: List<TranslatedOverlayItem> = emptyList()
    private var renderedEntries: List<Pair<RectF, TranslatedOverlayItem>> = emptyList()
    private val windowOrigin = IntArray(2)
    private var fontScale: Float = 1.0f
    private var outlinedMode: Boolean = false
    private var bubblesVisible: Boolean = true
    private var inspectMode: Boolean = false
    private var onBubbleTapped: ((TranslatedOverlayItem) -> Unit)? = null

    private val isTablet: Boolean =
        context.resources.configuration.smallestScreenWidthDp >= 600

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(1.2f)
    }

    private val inspectHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(2.2f)
        color = Color.rgb(91, 76, 245)
    }

    private val comicTypeface: Typeface =
        ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = comicTypeface
        letterSpacing = 0.01f
    }

    private val strokeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = comicTypeface
        letterSpacing = 0.01f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dpToPx(3.6f)
        color = Color.argb(235, 14, 14, 18)
    }

    private val cornerRadius = dpToPx(13f)
    private val bubblePaddingH = dpToPx(6f)
    private val bubblePaddingV = dpToPx(4f)

    fun updateTranslations(
        newItems: List<TranslatedOverlayItem>,
        fontScalePercent: Int,
        outlinedTextMode: Boolean
    ) {
        val wasEmpty = items.isEmpty()
        items = newItems
        fontScale = (fontScalePercent.coerceIn(70, 150)) / 100f
        outlinedMode = outlinedTextMode
        renderedEntries = emptyList()
        animate().cancel()
        if (wasEmpty && newItems.isNotEmpty()) {
            alpha = 0f
            invalidate()
            animate().alpha(1f).setDuration(140L).start()
        } else {
            alpha = 1f
            invalidate()
        }
    }

    fun setBubblesVisible(visible: Boolean) {
        if (bubblesVisible != visible) {
            bubblesVisible = visible
            invalidate()
        }
    }

    fun isBubblesVisible(): Boolean = bubblesVisible

    fun setInspectMode(enabled: Boolean, listener: ((TranslatedOverlayItem) -> Unit)? = null) {
        inspectMode = enabled
        if (listener != null) onBubbleTapped = listener
        invalidate()
    }

    fun isInspectMode(): Boolean = inspectMode

    fun clearOverlays(animated: Boolean = true) {
        if (items.isEmpty()) return
        animate().cancel()
        if (animated && alpha > 0.05f) {
            animate()
                .alpha(0f)
                .setDuration(90L)
                .withEndAction {
                    items = emptyList()
                    renderedEntries = emptyList()
                    alpha = 1f
                    invalidate()
                }
                .start()
        } else {
            items = emptyList()
            renderedEntries = emptyList()
            alpha = 1f
            invalidate()
        }
    }

    fun getNormalizedOverlayRects(): List<RectF> {
        if (!bubblesVisible || renderedEntries.isEmpty() || width <= 0 || height <= 0) {
            return emptyList()
        }
        getLocationOnScreen(windowOrigin)
        val totalW = (width + windowOrigin[0]).toFloat().coerceAtLeast(1f)
        val totalH = (height + windowOrigin[1]).toFloat().coerceAtLeast(1f)
        return renderedEntries.map { (r, _) ->
            RectF(
                ((r.left + windowOrigin[0]) / totalW).coerceIn(0f, 1f),
                ((r.top + windowOrigin[1]) / totalH).coerceIn(0f, 1f),
                ((r.right + windowOrigin[0]) / totalW).coerceIn(0f, 1f),
                ((r.bottom + windowOrigin[1]) / totalH).coerceIn(0f, 1f)
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!inspectMode || !bubblesVisible) return false
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val x = event.x
            val y = event.y
            val hit = renderedEntries.firstOrNull { (rect, _) -> rect.contains(x, y) }
            if (hit != null) {
                onBubbleTapped?.invoke(hit.second)
                return true
            }
        }
        return inspectMode
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!bubblesVisible || items.isEmpty() || width <= 0 || height <= 0) return

        // Convert physical MediaProjection screen coordinates into this View's exact local canvas space
        // (eliminates status-bar / camera-cutout / OEM overlay Y-offset drift!)
        getLocationOnScreen(windowOrigin)
        val offsetX = windowOrigin[0].toFloat()
        val offsetY = windowOrigin[1].toFloat()

        val entries = ArrayList<Pair<RectF, TranslatedOverlayItem>>(items.size)
        val margin = dpToPx(4f)

        for (item in items) {
            val bubbleRect = computeAdaptedBubbleRect(item, offsetX, offsetY, margin)
            entries.add(bubbleRect to item)

            if (!outlinedMode) {
                bgPaint.color = item.backgroundColor
                borderPaint.color = if (item.isDarkBubble) {
                    Color.argb(105, 255, 255, 255)
                } else {
                    Color.argb(55, 0, 0, 0)
                }
                canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, bgPaint)
                canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, borderPaint)
            }

            if (inspectMode) {
                canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, inspectHighlightPaint)
            }

            val availW = max(16, (bubbleRect.width() - bubblePaddingH * 2).toInt())
            val availH = max(16, (bubbleRect.height() - bubblePaddingV * 2).toInt())

            textPaint.color = if (outlinedMode) Color.WHITE else item.textColor
            val fittedSize = findBestTextSize(item.translatedText, availW, availH)
            textPaint.textSize = fittedSize
            val fillLayout = createStaticLayout(item.translatedText, availW, textPaint)

            val textOffsetY = bubbleRect.top + bubblePaddingV + max(0f, (availH - fillLayout.height) / 2f)
            val textOffsetX = bubbleRect.left + bubblePaddingH

            canvas.save()
            canvas.clipRect(
                bubbleRect.left + 2f,
                bubbleRect.top + 2f,
                bubbleRect.right - 2f,
                bubbleRect.bottom - 2f
            )
            canvas.translate(textOffsetX, textOffsetY)

            if (outlinedMode) {
                strokeTextPaint.textSize = fittedSize
                val strokeLayout = createStaticLayout(item.translatedText, availW, strokeTextPaint)
                strokeLayout.draw(canvas)
            }
            fillLayout.draw(canvas)
            canvas.restore()
        }

        renderedEntries = entries
    }

    private fun computeAdaptedBubbleRect(
        item: TranslatedOverlayItem,
        viewOffsetX: Float,
        viewOffsetY: Float,
        screenMargin: Float
    ): RectF {
        val raw = item.bounds
        val pad = dpToPx(3f)
        var left = raw.left - viewOffsetX - pad
        var top = raw.top - viewOffsetY - pad
        var right = raw.right - viewOffsetX + pad
        var bottom = raw.bottom - viewOffsetY + pad

        val minReadableWidth = dpToPx(if (isTablet) 96f else 72f)
        val currentW = right - left
        val currentH = bottom - top

        // Gently widen ultra-narrow vertical bubbles while keeping them tightly centered on the original text
        if (currentW < minReadableWidth && item.translatedText.length > 4) {
            val targetW = min(
                width * 0.34f,
                max(minReadableWidth, min(currentH * 0.75f, currentW * 1.45f))
            )
            val extra = (targetW - currentW) / 2f
            left -= extra
            right += extra
        }

        val minReadableHeight = dpToPx(if (isTablet) 32f else 24f)
        if ((bottom - top) < minReadableHeight) {
            val extra = (minReadableHeight - (bottom - top)) / 2f
            top -= extra
            bottom += extra
        }

        if (left < screenMargin) {
            right = min(width - screenMargin, right + (screenMargin - left))
            left = screenMargin
        }
        if (right > width - screenMargin) {
            left = max(screenMargin, left - (right - (width - screenMargin)))
            right = width - screenMargin
        }
        top = top.coerceIn(screenMargin, height - screenMargin - 16f)
        bottom = bottom.coerceIn(top + 16f, height - screenMargin)

        return RectF(left, top, right, bottom)
    }

    private fun findBestTextSize(text: String, availW: Int, availH: Int): Float {
        val minSp = (if (isTablet) 11f else 9.5f) * fontScale
        val maxSp = (if (isTablet) 21f else 17f) * fontScale

        var low = spToPx(minSp)
        var high = spToPx(maxSp)
        var best = low

        repeat(7) {
            val mid = (low + high) / 2f
            textPaint.textSize = mid
            val candidate = createStaticLayout(text, availW, textPaint)
            if (candidate.height <= availH) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }
        return best
    }

    private fun createStaticLayout(text: String, widthPx: Int, paint: TextPaint): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, max(1, widthPx))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.04f)
            .setIncludePad(false)
            .build()
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
}
