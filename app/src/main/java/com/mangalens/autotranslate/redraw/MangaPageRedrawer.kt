package com.mangalens.autotranslate.redraw

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.model.MangaFontStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Shared manga font provider used by both Live Overlay and Raw Redraw Studio.
 */
object MangaFontProvider {
    fun getTypeface(context: Context, style: MangaFontStyle): Typeface = when (style) {
        MangaFontStyle.COMIC_BALSAMIQ ->
            ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
        MangaFontStyle.COMIC_NEUE ->
            ResourcesCompat.getFont(context, R.font.manga_comic_neue) ?: Typeface.DEFAULT_BOLD
        MangaFontStyle.CLEAN_SANS ->
            Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    fun formatMangaText(text: String, allCaps: Boolean): String {
        val trimmed = text.trim()
        return if (allCaps) trimmed.uppercase(Locale.getDefault()) else trimmed
    }
}

/**
 * Editable speech-bubble entry on a raw manga page for cleaning, redrawing, and permanent embedding.
 */
data class EditableRedrawBubble(
    val id: String,
    val ocrRect: Rect,
    val bubbleBounds: Rect,
    val safeTextRect: Rect,
    val isEnclosedBubble: Boolean,
    val fillColor: Int,
    val textColor: Int,
    val isDarkBubble: Boolean,
    val originalText: String,
    var translatedText: String,
    var fontScaleMultiplier: Float = 1.0f,
    var deleted: Boolean = false,
    val isOpenBubble: Boolean = false
)

/**
 * High-performance dirty-rect manga page cleaner, feathered open-bubble eraser, artwork inpainter,
 * and comic typesetter:
 * - Dirty-rect ROI pixel access (5-10x less RAM on tall webtoons than full-page IntArray copies)
 * - Full eroded interior wipe for enclosed bubbles (zero leftover furigana, intact borders & tails)
 * - Soft-feathered cleaner for broken-outline / open speech bubbles
 * - No-mid-word-break typesetting guard + optical vertical centering
 */
object MangaPageRedrawer {

    fun renderRedrawnPage(
        context: Context,
        rawBitmap: Bitmap,
        bubbles: List<EditableRedrawBubble>,
        fontStyle: MangaFontStyle,
        allCaps: Boolean,
        globalFontScalePercent: Int
    ): Bitmap {
        val output = rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val w = output.width
        val h = output.height
        val activeBubbles = bubbles.filter { !it.deleted && it.translatedText.isNotBlank() }

        // Pass 1: Dirty-rect ROI clean & redraw per bubble (zero full-page pixel buffer allocation!)
        for (bubble in activeBubbles) {
            when {
                bubble.isEnclosedBubble -> cleanEnclosedBubbleDirtyRect(output, w, h, bubble)
                bubble.isOpenBubble -> cleanOpenBubbleDirtyRect(output, w, h, bubble)
                else -> inpaintArtworkTextDirtyRect(output, w, h, bubble)
            }
        }

        // Pass 2: Permanently typeset & embed comic translations
        val canvas = Canvas(output)
        val typeface = MangaFontProvider.getTypeface(context, fontStyle)
        val globalScale = (globalFontScalePercent.coerceIn(70, 150)) / 100f

        for (bubble in activeBubbles) {
            typesetBubble(canvas, w, h, bubble, typeface, allCaps, globalScale)
        }

        return output
    }

    /**
     * Full eroded bubble-interior cleaning on a tight dirty-rect ROI:
     * Wipes the entire interior of the enclosed bubble (including adjacent Japanese furigana!)
     * while stopping 2px before comic ink outlines and speech tails.
     */
    private fun cleanEnclosedBubbleDirtyRect(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble
    ) {
        val roi = Rect(
            (bubble.bubbleBounds.left - 4).coerceAtLeast(0),
            (bubble.bubbleBounds.top - 4).coerceAtLeast(0),
            (bubble.bubbleBounds.right + 4).coerceAtMost(imgW),
            (bubble.bubbleBounds.bottom + 4).coerceAtMost(imgH)
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 6 || rh < 6) return

        val roiPixels = IntArray(rw * rh)
        bitmap.getPixels(roiPixels, 0, rw, roi.left, roi.top, rw, rh)

        val bgR = Color.red(bubble.fillColor)
        val bgG = Color.green(bubble.fillColor)
        val bgB = Color.blue(bubble.fillColor)
        val tol = 48

        fun isBgPixel(rx: Int, ry: Int): Boolean {
            val c = roiPixels[ry * rw + rx]
            return abs(Color.red(c) - bgR) <= tol &&
                abs(Color.green(c) - bgG) <= tol &&
                abs(Color.blue(c) - bgB) <= tol
        }

        val bgMask = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        var head = 0
        var tail = 0

        val ocrL = (bubble.ocrRect.left - roi.left).coerceIn(0, rw - 1)
        val ocrT = (bubble.ocrRect.top - roi.top).coerceIn(0, rh - 1)
        val ocrR = (bubble.ocrRect.right - roi.left).coerceIn(ocrL, rw - 1)
        val ocrB = (bubble.ocrRect.bottom - roi.top).coerceIn(ocrT, rh - 1)

        fun enqueue(rx: Int, ry: Int) {
            val idx = ry * rw + rx
            if (!bgMask[idx] && isBgPixel(rx, ry)) {
                bgMask[idx] = true
                queue[tail++] = idx
            }
        }

        for (rx in ocrL..ocrR) {
            enqueue(rx, ocrT)
            enqueue(rx, ocrB)
            enqueue(rx, (ocrT + ocrB) / 2)
        }
        for (ry in ocrT..ocrB) {
            enqueue(ocrL, ry)
            enqueue(ocrR, ry)
            enqueue((ocrL + ocrR) / 2, ry)
        }

        while (head < tail) {
            val idx = queue[head++]
            val rx = idx % rw
            val ry = idx / rw
            if (rx > 0) enqueue(rx - 1, ry)
            if (rx + 1 < rw) enqueue(rx + 1, ry)
            if (ry > 0) enqueue(rx, ry - 1)
            if (ry + 1 < rh) enqueue(rx, ry + 1)
        }

        val rowMinX = IntArray(rh) { rw }
        val rowMaxX = IntArray(rh) { -1 }
        val colMinY = IntArray(rw) { rh }
        val colMaxY = IntArray(rw) { -1 }
        for (ry in 0 until rh) {
            val rowBase = ry * rw
            for (rx in 0 until rw) {
                if (bgMask[rowBase + rx]) {
                    if (rx < rowMinX[ry]) rowMinX[ry] = rx
                    if (rx > rowMaxX[ry]) rowMaxX[ry] = rx
                    if (ry < colMinY[rx]) colMinY[rx] = ry
                    if (ry > colMaxY[rx]) colMaxY[rx] = ry
                }
            }
        }

        // Fill the entire eroded bubble interior (wipes main kanji + furigana cleanly while keeping borders crisp)
        val fill = bubble.fillColor
        for (ry in 2 until rh - 2) {
            val safeL = rowMinX[ry] + 2
            val safeR = rowMaxX[ry] - 2
            if (safeR <= safeL) continue
            val rowBase = ry * rw
            for (rx in safeL..safeR) {
                if (ry >= colMinY[rx] + 2 && ry <= colMaxY[rx] - 2) {
                    roiPixels[rowBase + rx] = fill
                }
            }
        }
        bitmap.setPixels(roiPixels, 0, rw, roi.left, roi.top, rw, rh)
    }

    /**
     * Soft-feathered paper cleaner for open / broken-outline speech bubbles:
     * Erases original text + nearby furigana cleanly and feathers smoothly over 8px into surrounding paper.
     */
    private fun cleanOpenBubbleDirtyRect(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble
    ) {
        val feather = 8
        val extraRight = max(14, (bubble.ocrRect.width() * 0.14f).toInt())
        val extraOther = max(8, (min(bubble.ocrRect.width(), bubble.ocrRect.height()) * 0.08f).toInt())
        val inner = Rect(
            (bubble.ocrRect.left - extraOther).coerceAtLeast(0),
            (bubble.ocrRect.top - extraOther).coerceAtLeast(0),
            (bubble.ocrRect.right + extraRight).coerceAtMost(imgW),
            (bubble.ocrRect.bottom + extraOther).coerceAtMost(imgH)
        )
        val roi = Rect(
            (inner.left - feather).coerceAtLeast(0),
            (inner.top - feather).coerceAtLeast(0),
            (inner.right + feather).coerceAtMost(imgW),
            (inner.bottom + feather).coerceAtMost(imgH)
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 4 || rh < 4) return

        val roiPixels = IntArray(rw * rh)
        bitmap.getPixels(roiPixels, 0, rw, roi.left, roi.top, rw, rh)

        val fillR = Color.red(bubble.fillColor)
        val fillG = Color.green(bubble.fillColor)
        val fillB = Color.blue(bubble.fillColor)
        val fill = bubble.fillColor

        val inL = inner.left - roi.left
        val inT = inner.top - roi.top
        val inR = inner.right - roi.left
        val inB = inner.bottom - roi.top

        for (ry in 0 until rh) {
            val dy = when {
                ry < inT -> inT - ry
                ry >= inB -> ry - inB + 1
                else -> 0
            }
            val rowBase = ry * rw
            for (rx in 0 until rw) {
                val dx = when {
                    rx < inL -> inL - rx
                    rx >= inR -> rx - inR + 1
                    else -> 0
                }
                val dist = max(dx, dy)
                if (dist == 0) {
                    roiPixels[rowBase + rx] = fill
                } else if (dist < feather) {
                    val alpha = 1f - (dist.toFloat() / feather.toFloat())
                    val orig = roiPixels[rowBase + rx]
                    val r = (Color.red(orig) + (fillR - Color.red(orig)) * alpha).toInt().coerceIn(0, 255)
                    val g = (Color.green(orig) + (fillG - Color.green(orig)) * alpha).toInt().coerceIn(0, 255)
                    val b = (Color.blue(orig) + (fillB - Color.blue(orig)) * alpha).toInt().coerceIn(0, 255)
                    roiPixels[rowBase + rx] = Color.rgb(r, g, b)
                }
            }
        }
        bitmap.setPixels(roiPixels, 0, rw, roi.left, roi.top, rw, rh)
    }

    /**
     * Fast on-device edge-propagating inpainting on a dirty-rect ROI for text sitting directly over artwork.
     */
    private fun inpaintArtworkTextDirtyRect(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble
    ) {
        val pad = 6
        val roi = Rect(
            (bubble.ocrRect.left - pad).coerceAtLeast(0),
            (bubble.ocrRect.top - pad).coerceAtLeast(0),
            (bubble.ocrRect.right + pad).coerceAtMost(imgW),
            (bubble.ocrRect.bottom + pad).coerceAtMost(imgH)
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 6 || rh < 6) return

        val work = IntArray(rw * rh)
        bitmap.getPixels(work, 0, rw, roi.left, roi.top, rw, rh)

        var bgLumaSum = 0L
        var bgCount = 0
        for (rx in 0 until rw) {
            bgLumaSum += luma(work[rx]) + luma(work[(rh - 1) * rw + rx])
            bgCount += 2
        }
        for (ry in 1 until rh - 1) {
            bgLumaSum += luma(work[ry * rw]) + luma(work[ry * rw + rw - 1])
            bgCount += 2
        }
        val avgBgLuma = (bgLumaSum / max(1, bgCount)).toInt()

        val innerL = (bubble.ocrRect.left - roi.left).coerceIn(2, rw - 3)
        val innerT = (bubble.ocrRect.top - roi.top).coerceIn(2, rh - 3)
        val innerR = (bubble.ocrRect.right - roi.left).coerceIn(innerL, rw - 3)
        val innerB = (bubble.ocrRect.bottom - roi.top).coerceIn(innerT, rh - 3)

        val rawMask = BooleanArray(rw * rh)
        var maskedCount = 0
        for (ry in innerT..innerB) {
            for (rx in innerL..innerR) {
                val l = luma(work[ry * rw + rx])
                val isInk = if (avgBgLuma >= 128) {
                    l < avgBgLuma - 36
                } else {
                    l > avgBgLuma + 36
                }
                if (isInk) {
                    rawMask[ry * rw + rx] = true
                    maskedCount++
                }
            }
        }

        if (maskedCount < 10) {
            for (ry in innerT..innerB) {
                for (rx in innerL..innerR) {
                    rawMask[ry * rw + rx] = true
                }
            }
        }

        val mask = BooleanArray(rw * rh)
        for (ry in 2 until rh - 2) {
            for (rx in 2 until rw - 2) {
                if (rawMask[ry * rw + rx]) {
                    for (dy in -2..2) {
                        val rowIdx = (ry + dy) * rw
                        for (dx in -2..2) {
                            mask[rowIdx + rx + dx] = true
                        }
                    }
                }
            }
        }

        val known = BooleanArray(rw * rh) { i -> !mask[i] }
        val nextKnown = BooleanArray(rw * rh)
        val nextWork = work.clone()

        for (pass in 0 until 24) {
            var remaining = 0
            System.arraycopy(known, 0, nextKnown, 0, known.size)
            System.arraycopy(work, 0, nextWork, 0, work.size)

            for (ry in 1 until rh - 1) {
                val rowBase = ry * rw
                for (rx in 1 until rw - 1) {
                    val idx = rowBase + rx
                    if (known[idx]) continue
                    remaining++

                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    var cnt = 0
                    for (dy in -1..1) {
                        val nRow = (ry + dy) * rw
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nIdx = nRow + rx + dx
                            if (known[nIdx]) {
                                val c = work[nIdx]
                                rSum += Color.red(c)
                                gSum += Color.green(c)
                                bSum += Color.blue(c)
                                cnt++
                            }
                        }
                    }
                    if (cnt > 0) {
                        nextWork[idx] = Color.rgb(rSum / cnt, gSum / cnt, bSum / cnt)
                        nextKnown[idx] = true
                    }
                }
            }
            System.arraycopy(nextWork, 0, work, 0, work.size)
            System.arraycopy(nextKnown, 0, known, 0, known.size)
            if (remaining == 0) break
        }

        val smoothed = work.clone()
        for (ry in 1 until rh - 1) {
            val rowBase = ry * rw
            for (rx in 1 until rw - 1) {
                val idx = rowBase + rx
                if (!mask[idx]) continue
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (dy in -1..1) {
                    val nRow = (ry + dy) * rw
                    for (dx in -1..1) {
                        val c = work[nRow + rx + dx]
                        rSum += Color.red(c)
                        gSum += Color.green(c)
                        bSum += Color.blue(c)
                    }
                }
                smoothed[idx] = Color.rgb(rSum / 9, gSum / 9, bSum / 9)
            }
        }
        bitmap.setPixels(smoothed, 0, rw, roi.left, roi.top, rw, rh)
    }

    private fun typesetBubble(
        canvas: Canvas,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble,
        typeface: Typeface,
        allCaps: Boolean,
        globalScale: Float
    ) {
        val text = MangaFontProvider.formatMangaText(bubble.translatedText, allCaps)
        if (text.isEmpty()) return

        val usesCleanPaper = bubble.isEnclosedBubble || bubble.isOpenBubble
        val targetRect = Rect(bubble.safeTextRect)
        if (!bubble.isEnclosedBubble && targetRect.width() < 96 && text.length > 4) {
            val extra = min(imgW / 6, (96 - targetRect.width()) / 2)
            targetRect.left = (targetRect.left - extra).coerceAtLeast(8)
            targetRect.right = (targetRect.right + extra).coerceAtMost(imgW - 8)
        }

        val padH = max(4, (targetRect.width() * 0.05f).toInt())
        val padV = max(4, (targetRect.height() * 0.05f).toInt())
        val availW = max(20, targetRect.width() - padH * 2)
        val availH = max(20, targetRect.height() - padV * 2)

        val scale = (globalScale * bubble.fontScaleMultiplier).coerceIn(0.6f, 2.0f)
        val baseUnit = max(14f, min(imgW, imgH) / 56f)
        val minPx = max(10f, baseUnit * 0.55f * scale)
        val maxPx = max(minPx + 4f, baseUnit * 2.2f * scale)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            letterSpacing = -0.015f
            color = if (!usesCleanPaper) {
                if (bubble.isDarkBubble) Color.WHITE else Color.rgb(18, 18, 22)
            } else {
                bubble.textColor
            }
        }

        var low = minPx
        var high = maxPx
        var best = low
        repeat(9) {
            val mid = (low + high) / 2f
            textPaint.textSize = mid
            val candidate = createBalancedLayout(text, availW, textPaint)
            if (candidate.height <= availH && !hasMidWordBreak(text, candidate)) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }

        textPaint.textSize = best
        val fillLayout = createBalancedLayout(text, availW, textPaint)

        val offsetX = targetRect.left + padH.toFloat()
        var offsetY = targetRect.top + padV + max(0f, (availH - fillLayout.height) / 2f)
        if (fillLayout.lineCount == 1) {
            val tightBounds = Rect()
            textPaint.getTextBounds(text, 0, text.length, tightBounds)
            val glyphMid = fillLayout.getLineBaseline(0) + (tightBounds.top + tightBounds.bottom) / 2f
            val boxMid = fillLayout.height / 2f
            offsetY += (boxMid - glyphMid).coerceIn(-best * 0.18f, best * 0.18f)
        }

        canvas.save()
        canvas.translate(offsetX, offsetY)

        if (!usesCleanPaper) {
            val strokePaint = TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = max(3f, best * 0.18f)
                color = if (bubble.isDarkBubble) Color.rgb(16, 16, 20) else Color.rgb(252, 252, 250)
            }
            val strokeLayout = createBalancedLayout(text, availW, strokePaint)
            strokeLayout.draw(canvas)
        }

        fillLayout.draw(canvas)
        canvas.restore()
    }

    private fun hasMidWordBreak(text: String, layout: StaticLayout): Boolean {
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            if (end in 1 until text.length) {
                val prev = text[end - 1]
                val next = text[end]
                if (prev.isLetterOrDigit() && next.isLetterOrDigit()) return true
            }
        }
        return false
    }

    private fun createBalancedLayout(text: String, widthPx: Int, paint: TextPaint): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, max(1, widthPx))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setLineSpacing(0f, 1.04f)
            .setIncludePad(false)
            .build()
    }

    private fun luma(color: Int): Int =
        (77 * Color.red(color) + 150 * Color.green(color) + 29 * Color.blue(color)) shr 8
}
