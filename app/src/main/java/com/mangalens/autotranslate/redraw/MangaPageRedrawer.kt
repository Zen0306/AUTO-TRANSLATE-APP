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
    var deleted: Boolean = false
)

/**
 * Full on-device manga page cleaner, inpainting redrawer, and comic typesetter.
 * - Enclosed speech bubbles: wipes original text cleanly inside the exact bubble interior
 *   while preserving crisp black/white comic outlines & tails.
 * - Floating text over artwork/screentones: runs fast multi-pass inward edge-propagating
 *   inpainting from surrounding pixels, then embeds outlined comic lettering.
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
        val pixels = IntArray(w * h)
        output.getPixels(pixels, 0, w, 0, 0, w, h)

        val activeBubbles = bubbles.filter { !it.deleted && it.translatedText.isNotBlank() }

        // Pass 1: Clean & redraw original text out of the raw page
        for (bubble in activeBubbles) {
            if (bubble.isEnclosedBubble) {
                cleanEnclosedBubble(pixels, w, h, bubble)
            } else {
                inpaintArtworkText(pixels, w, h, bubble)
            }
        }
        output.setPixels(pixels, 0, w, 0, 0, w, h)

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
     * Pixel-accurate speech-bubble cleaning:
     * Flood-fills the interior of the bubble around the OCR text, erodes 1px from comic ink walls
     * so the bubble outline & tail stay untouched, and also clears interior character holes inside ocrRect.
     */
    private fun cleanEnclosedBubble(
        pixels: IntArray,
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
        if (rw < 4 || rh < 4) return

        val bgR = Color.red(bubble.fillColor)
        val bgG = Color.green(bubble.fillColor)
        val bgB = Color.blue(bubble.fillColor)
        val tol = 46

        fun isBgPixel(rx: Int, ry: Int): Boolean {
            val c = pixels[(roi.top + ry) * imgW + (roi.left + rx)]
            return abs(Color.red(c) - bgR) <= tol &&
                abs(Color.green(c) - bgG) <= tol &&
                abs(Color.blue(c) - bgB) <= tol
        }

        // Flood-fill interior background to find exact bubble silhouette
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
        }
        for (ry in ocrT..ocrB) {
            enqueue(ocrL, ry)
            enqueue(ocrR, ry)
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

        // Mark pixels inside the OCR rect (with slight 3px margin, staying strictly inside bgMask's
        // outer contour so we erase all text strokes & enclosed kanji holes without touching bubble walls)
        val cleanL = max(1, ocrL - 3)
        val cleanT = max(1, ocrT - 3)
        val cleanR = min(rw - 2, ocrR + 3)
        val cleanB = min(rh - 2, ocrB + 3)

        // Find horizontal/vertical bubble wall bounds per row/col from bgMask
        val rowMinX = IntArray(rh) { rw }
        val rowMaxX = IntArray(rh) { -1 }
        for (ry in 0 until rh) {
            val rowBase = ry * rw
            for (rx in 0 until rw) {
                if (bgMask[rowBase + rx]) {
                    if (rx < rowMinX[ry]) rowMinX[ry] = rx
                    if (rx > rowMaxX[ry]) rowMaxX[ry] = rx
                }
            }
        }

        val fill = bubble.fillColor
        for (ry in cleanT..cleanB) {
            // Keep 2px safety margin from the bubble's black ink border!
            val safeLeft = rowMinX[ry] + 2
            val safeRight = rowMaxX[ry] - 2
            if (safeRight <= safeLeft) continue

            val startX = max(cleanL, safeLeft)
            val endX = min(cleanR, safeRight)
            val imgRow = (roi.top + ry) * imgW
            for (rx in startX..endX) {
                pixels[imgRow + roi.left + rx] = fill
            }
        }
    }

    /**
     * Fast on-device edge-propagating inpainting for text sitting directly over artwork,
     * gradients, or manga screentones (no enclosed bubble).
     */
    private fun inpaintArtworkText(
        pixels: IntArray,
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
        for (ry in 0 until rh) {
            System.arraycopy(pixels, (roi.top + ry) * imgW + roi.left, work, ry * rw, rw)
        }

        // Estimate surrounding background luminance from the 2px outer ring of the ROI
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

        // Detect ink pixels inside the inner OCR zone (differing meaningfully from local perimeter)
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

        // Fallback if contrast detection found almost nothing: gently mask the tight inner OCR area
        if (maskedCount < 10) {
            for (ry in innerT..innerB) {
                for (rx in innerL..innerR) {
                    rawMask[ry * rw + rx] = true
                }
            }
        }

        // Dilate mask by 2px so anti-aliased ink fringes are cleanly removed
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

        // Multi-pass inward edge-diffusion inpainting from known surrounding artwork pixels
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

        // 1-pass soft smoothing strictly inside the inpainted strokes so edges blend naturally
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

        for (ry in 0 until rh) {
            System.arraycopy(smoothed, ry * rw, pixels, (roi.top + ry) * imgW + roi.left, rw)
        }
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

        // Use safe interior rect for enclosed bubbles; slightly expand very narrow floating captions
        val targetRect = Rect(bubble.safeTextRect)
        if (!bubble.isEnclosedBubble && targetRect.width() < 90 && text.length > 4) {
            val extra = min(imgW / 6, (90 - targetRect.width()) / 2)
            targetRect.left = (targetRect.left - extra).coerceAtLeast(8)
            targetRect.right = (targetRect.right + extra).coerceAtMost(imgW - 8)
        }

        val padH = max(4, (targetRect.width() * 0.05f).toInt())
        val padV = max(4, (targetRect.height() * 0.05f).toInt())
        val availW = max(20, targetRect.width() - padH * 2)
        val availH = max(20, targetRect.height() - padV * 2)

        val scale = (globalScale * bubble.fontScaleMultiplier).coerceIn(0.6f, 2.0f)
        val baseUnit = max(14f, min(imgW, imgH) / 56f)
        val minPx = max(11f, baseUnit * 0.65f * scale)
        val maxPx = max(minPx + 4f, baseUnit * 2.2f * scale)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            color = if (!bubble.isEnclosedBubble) {
                if (bubble.isDarkBubble) Color.WHITE else Color.rgb(18, 18, 22)
            } else {
                bubble.textColor
            }
        }

        var low = minPx
        var high = maxPx
        var best = low
        repeat(8) {
            val mid = (low + high) / 2f
            textPaint.textSize = mid
            val candidate = createBalancedLayout(text, availW, textPaint)
            if (candidate.height <= availH) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }

        textPaint.textSize = best
        val fillLayout = createBalancedLayout(text, availW, textPaint)

        val offsetX = targetRect.left + padH.toFloat()
        val offsetY = targetRect.top + padV + max(0f, (availH - fillLayout.height) / 2f)

        canvas.save()
        canvas.translate(offsetX, offsetY)

        // Add crisp contrasting outline stroke for floating text directly over artwork
        if (!bubble.isEnclosedBubble) {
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
