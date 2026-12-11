package com.mangalens.autotranslate.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import com.mangalens.autotranslate.model.MangaFontStyle
import com.mangalens.autotranslate.model.TranslatedOverlayItem
import com.mangalens.autotranslate.redraw.MangaFontProvider
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen pass-through canvas that draws translated manga speech bubbles directly over
 * the original text with:
 * - Exact getLocationOnScreen() alignment + SpeechBubbleLocator contour bounds
 * - Balanced comic typography (Balsamiq Sans, Comic Neue, or Clean Sans) + optional ALL-CAPS
 * - Lightweight collision avoidance so adjacent tiny bubbles never overlap
 * - Inspect Mode (tap bubble to view/copy original) & Region-Snip Mode (drag box to 2.4x zoom OCR)
 */
class TranslationOverlayView(context: Context) : View(context) {

    private var items: List<TranslatedOverlayItem> = emptyList()
    private var renderedEntries: List<Pair<RectF, TranslatedOverlayItem>> = emptyList()
    private val windowOrigin = IntArray(2)

    private var fontScale: Float = 1.0f
    private var outlinedMode: Boolean = false
    private var allCapsMode: Boolean = false
    private var activeFontStyle: MangaFontStyle = MangaFontStyle.COMIC_BALSAMIQ
    private var activeTypeface: Typeface = MangaFontProvider.getTypeface(context, activeFontStyle)

    private var bubblesVisible: Boolean = true
    private var inspectMode: Boolean = false
    private var onBubbleTapped: ((TranslatedOverlayItem) -> Unit)? = null

    private var snipMode: Boolean = false
    private var snipStartX = 0f
    private var snipStartY = 0f
    private var snipRect = RectF()
    private var isDraggingSnip = false
    private var onSnipCompleted: ((Rect) -> Unit)? = null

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

    private val snipDimPaint = Paint().apply {
        color = Color.argb(95, 10, 12, 20)
        style = Paint.Style.FILL
    }

    private val snipBoxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(45, 91, 76, 245)
        style = Paint.Style.FILL
    }

    private val snipBoxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(139, 126, 255)
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(2.5f)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = activeTypeface
        letterSpacing = 0.01f
    }

    private val strokeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = activeTypeface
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
        outlinedTextMode: Boolean,
        fontStyle: MangaFontStyle,
        allCaps: Boolean
    ) {
        val wasEmpty = items.isEmpty()
        items = newItems
        fontScale = (fontScalePercent.coerceIn(70, 150)) / 100f
        outlinedMode = outlinedTextMode
        allCapsMode = allCaps

        if (activeFontStyle != fontStyle || fontStyle == MangaFontStyle.CUSTOM) {
            activeFontStyle = fontStyle
            activeTypeface = MangaFontProvider.getTypeface(context, fontStyle)
            textPaint.typeface = activeTypeface
            strokeTextPaint.typeface = activeTypeface
        }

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
        if (enabled) snipMode = false
        if (listener != null) onBubbleTapped = listener
        invalidate()
    }

    fun isInspectMode(): Boolean = inspectMode

    fun setSnipMode(enabled: Boolean, listener: ((Rect) -> Unit)? = null) {
        snipMode = enabled
        isDraggingSnip = false
        snipRect.setEmpty()
        if (enabled) inspectMode = false
        if (listener != null) onSnipCompleted = listener
        invalidate()
    }

    fun isSnipMode(): Boolean = snipMode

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
        if (snipMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snipStartX = event.x
                    snipStartY = event.y
                    snipRect.set(event.x, event.y, event.x, event.y)
                    isDraggingSnip = true
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingSnip) {
                        snipRect.set(
                            min(snipStartX, event.x),
                            min(snipStartY, event.y),
                            max(snipStartX, event.x),
                            max(snipStartY, event.y)
                        )
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDraggingSnip) {
                        isDraggingSnip = false
                        getLocationOnScreen(windowOrigin)
                        val ox = windowOrigin[0]
                        val oy = windowOrigin[1]
                        val physicalRect = Rect(
                            (snipRect.left + ox).toInt(),
                            (snipRect.top + oy).toInt(),
                            (snipRect.right + ox).toInt(),
                            (snipRect.bottom + oy).toInt()
                        )
                        snipMode = false
                        snipRect.setEmpty()
                        invalidate()
                        if (physicalRect.width() >= 24 && physicalRect.height() >= 24) {
                            onSnipCompleted?.invoke(physicalRect)
                        } else {
                            onSnipCompleted?.invoke(Rect())
                        }
                    }
                    return true
                }
            }
            return true
        }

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
        if (width <= 0 || height <= 0) return

        if (bubblesVisible && items.isNotEmpty()) {
            getLocationOnScreen(windowOrigin)
            val offsetX = windowOrigin[0].toFloat()
            val offsetY = windowOrigin[1].toFloat()
            val margin = dpToPx(4f)

            val computedRects = items.map { item ->
                computeAdaptedBubbleRect(item, offsetX, offsetY, margin)
            }.toMutableList()

            // Lightweight collision avoidance so two neighboring small bubbles never overlap
            resolveBubbleOverlaps(computedRects, margin)

            val entries = ArrayList<Pair<RectF, TranslatedOverlayItem>>(items.size)

            for (idx in items.indices) {
                val item = items[idx]
                val bubbleRect = computedRects[idx]
                entries.add(bubbleRect to item)

                val drawOutlinedOnly = outlinedMode || !item.isEnclosedBubble

                if (!drawOutlinedOnly) {
                    bgPaint.color = item.backgroundColor
                    borderPaint.color = if (item.isDarkBubble) {
                        Color.argb(105, 255, 255, 255)
                    } else {
                        Color.argb(50, 0, 0, 0)
                    }
                    canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, bgPaint)
                    canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, borderPaint)
                }

                if (inspectMode) {
                    canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, inspectHighlightPaint)
                }

                val availW = max(16, (bubbleRect.width() - bubblePaddingH * 2).toInt())
                val availH = max(16, (bubbleRect.height() - bubblePaddingV * 2).toInt())

                val displayText = MangaFontProvider.formatMangaText(item.translatedText, allCapsMode)
                if (displayText.isEmpty()) continue

                textPaint.color = if (drawOutlinedOnly) {
                    if (item.isDarkBubble) Color.WHITE else Color.rgb(18, 18, 22)
                } else {
                    item.textColor
                }

                val fittedSize = findBestTextSize(displayText, availW, availH)
                textPaint.textSize = fittedSize
                val fillLayout = createStaticLayout(displayText, availW, textPaint)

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

                if (drawOutlinedOnly) {
                    strokeTextPaint.textSize = fittedSize
                    strokeTextPaint.color = if (item.isDarkBubble) {
                        Color.argb(235, 14, 14, 18)
                    } else {
                        Color.argb(245, 252, 252, 250)
                    }
                    val strokeLayout = createStaticLayout(displayText, availW, strokeTextPaint)
                    strokeLayout.draw(canvas)
                }
                fillLayout.draw(canvas)
                canvas.restore()
            }

            renderedEntries = entries
        }

        // Draw Region-Snip selection overlay when active
        if (snipMode) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), snipDimPaint)
            if (isDraggingSnip && snipRect.width() > 4f && snipRect.height() > 4f) {
                canvas.drawRoundRect(snipRect, dpToPx(8f), dpToPx(8f), snipBoxFillPaint)
                canvas.drawRoundRect(snipRect, dpToPx(8f), dpToPx(8f), snipBoxStrokePaint)
            }
        }
    }

    /**
     * Nudges overlapping speech bubbles apart cleanly along their shallowest penetration axis.
     */
    private fun resolveBubbleOverlaps(rects: MutableList<RectF>, margin: Float) {
        val gap = dpToPx(3f)
        repeat(2) {
            for (i in 0 until rects.size) {
                for (j in i + 1 until rects.size) {
                    val a = rects[i]
                    val b = rects[j]
                    val overlapX = min(a.right, b.right) - max(a.left, b.left)
                    val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
                    if (overlapX > 0f && overlapY > 0f) {
                        if (overlapY <= overlapX) {
                            val shift = (overlapY + gap) / 2f
                            if (a.centerY() <= b.centerY()) {
                                a.offset(0f, -shift)
                                b.offset(0f, shift)
                            } else {
                                a.offset(0f, shift)
                                b.offset(0f, -shift)
                            }
                        } else {
                            val shift = (overlapX + gap) / 2f
                            if (a.centerX() <= b.centerX()) {
                                a.offset(-shift, 0f)
                                b.offset(shift, 0f)
                            } else {
                                a.offset(shift, 0f)
                                b.offset(-shift, 0f)
                            }
                        }
                        clampRect(a, margin)
                        clampRect(b, margin)
                    }
                }
            }
        }
    }

    private fun clampRect(r: RectF, margin: Float) {
        if (r.left < margin) r.offset(margin - r.left, 0f)
        if (r.right > width - margin) r.offset((width - margin) - r.right, 0f)
        if (r.top < margin) r.offset(0f, margin - r.top)
        if (r.bottom > height - margin) r.offset(0f, (height - margin) - r.bottom)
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
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setLineSpacing(0f, 1.04f)
            .setIncludePad(false)
            .build()
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
}
