package com.mangalens.autotranslate.redraw

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.model.MangaFontStyle
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Shared manga font provider used by both Live Overlay and Raw Redraw Studio,
 * supporting bundled comic fonts plus user-imported custom `.ttf` / `.otf` files.
 */
object MangaFontProvider {
    @Volatile
    private var cachedCustomTypeface: Typeface? = null
    @Volatile
    private var cachedCustomMtime: Long = -1L

    fun customFontFile(context: Context): File =
        File(context.applicationContext.filesDir, "mangalens_custom_font.ttf")

    fun hasCustomFont(context: Context): Boolean {
        val f = customFontFile(context)
        return f.exists() && f.length() > 1024L
    }

    fun importCustomFont(context: Context, uri: Uri): Boolean {
        val target = customFontFile(context)
        val tmp = File(target.parentFile, "mangalens_custom_font.tmp")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            } ?: return false
            if (tmp.length() < 1024L) {
                tmp.delete()
                return false
            }
            // Validate font parses cleanly before swapping in
            val parsed = Typeface.createFromFile(tmp)
            if (parsed == null) {
                tmp.delete()
                return false
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            cachedCustomTypeface = parsed
            cachedCustomMtime = target.lastModified()
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    fun getTypeface(context: Context, style: MangaFontStyle): Typeface = when (style) {
        MangaFontStyle.COMIC_BALSAMIQ ->
            ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
        MangaFontStyle.COMIC_NEUE ->
            ResourcesCompat.getFont(context, R.font.manga_comic_neue) ?: Typeface.DEFAULT_BOLD
        MangaFontStyle.CLEAN_SANS ->
            Typeface.create("sans-serif-medium", Typeface.BOLD)
        MangaFontStyle.CUSTOM -> {
            val file = customFontFile(context)
            if (file.exists() && file.length() > 1024L) {
                val mtime = file.lastModified()
                if (cachedCustomTypeface != null && cachedCustomMtime == mtime) {
                    cachedCustomTypeface!!
                } else {
                    try {
                        Typeface.createFromFile(file).also {
                            cachedCustomTypeface = it
                            cachedCustomMtime = mtime
                        }
                    } catch (_: Exception) {
                        ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
                    }
                }
            } else {
                ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
            }
        }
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
    val isOpenBubble: Boolean = false,
    val isSfx: Boolean = false
)

/**
 * High-performance dirty-rect manga page cleaner, ink-only halo open-bubble eraser,
 * 5x5 screentone/texture exemplar patch-copy inpainter, diamond anti-widow comic typesetter,
 * and tilted SFX renderer.
 */
object MangaPageRedrawer {

    fun renderRedrawnPage(
        context: Context,
        rawBitmap: Bitmap,
        bubbles: List<EditableRedrawBubble>,
        fontStyle: MangaFontStyle,
        allCaps: Boolean,
        globalFontScalePercent: Int,
        inPlace: Boolean = false
    ): Bitmap {
        val output = if (inPlace && rawBitmap.isMutable && rawBitmap.config == Bitmap.Config.ARGB_8888) {
            rawBitmap
        } else {
            rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
        }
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
     * Ink-only halo cleaner for open / spiky / starburst speech bubbles:
     * Inside the core text area, erases ink strokes cleanly; in the outer halo band,
     * preserves spiky outlines & starburst lines instead of punching a flat rectangle.
     */
    private fun cleanOpenBubbleDirtyRect(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble
    ) {
        val feather = 8
        val extraRight = max(12, (bubble.ocrRect.width() * 0.12f).toInt())
        val extraOther = max(6, (min(bubble.ocrRect.width(), bubble.ocrRect.height()) * 0.06f).toInt())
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
        val fillLuma = luma(bubble.fillColor)
        val fill = bubble.fillColor

        val inL = inner.left - roi.left
        val inT = inner.top - roi.top
        val inR = inner.right - roi.left
        val inB = inner.bottom - roi.top

        // Detect perimeter-connected dark/spiky strokes touching the ROI boundary so we never erase bubble spikes
        val borderConnected = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        var head = 0
        var tail = 0
        fun isOutlineStroke(c: Int): Boolean = abs(luma(c) - fillLuma) >= 52
        fun seedBorder(rx: Int, ry: Int) {
            val idx = ry * rw + rx
            if (!borderConnected[idx] && isOutlineStroke(roiPixels[idx])) {
                borderConnected[idx] = true
                queue[tail++] = idx
            }
        }
        for (rx in 0 until rw) {
            seedBorder(rx, 0)
            seedBorder(rx, rh - 1)
        }
        for (ry in 1 until rh - 1) {
            seedBorder(0, ry)
            seedBorder(rw - 1, ry)
        }
        while (head < tail) {
            val idx = queue[head++]
            val rx = idx % rw
            val ry = idx / rw
            if (rx > 0) seedBorder(rx - 1, ry)
            if (rx + 1 < rw) seedBorder(rx + 1, ry)
            if (ry > 0) seedBorder(rx, ry - 1)
            if (ry + 1 < rh) seedBorder(rx, ry + 1)
        }

        for (ry in 0 until rh) {
            val dy = when {
                ry < inT -> inT - ry
                ry >= inB -> ry - inB + 1
                else -> 0
            }
            val rowBase = ry * rw
            for (rx in 0 until rw) {
                val idx = rowBase + rx
                if (borderConnected[idx]) continue
                val dx = when {
                    rx < inL -> inL - rx
                    rx >= inR -> rx - inR + 1
                    else -> 0
                }
                val dist = max(dx, dy)
                if (dist == 0) {
                    roiPixels[idx] = fill
                } else if (dist < feather) {
                    val alpha = 1f - (dist.toFloat() / feather.toFloat())
                    val orig = roiPixels[idx]
                    val r = (Color.red(orig) + (fillR - Color.red(orig)) * alpha).toInt().coerceIn(0, 255)
                    val g = (Color.green(orig) + (fillG - Color.green(orig)) * alpha).toInt().coerceIn(0, 255)
                    val b = (Color.blue(orig) + (fillB - Color.blue(orig)) * alpha).toInt().coerceIn(0, 255)
                    roiPixels[idx] = Color.rgb(r, g, b)
                }
            }
        }
        bitmap.setPixels(roiPixels, 0, rw, roi.left, roi.top, rw, rh)
    }

    /**
     * Fast on-device artwork text cleaner on a dirty-rect ROI:
     * - Detects whether surrounding background is screentoned/textured (high local variance)
     * - If textured, uses 5x5 exemplar patch-copy synthesis from unmasked border ring so manga
     *   halftone dots & speedlines stay crisp instead of smudging gray
     * - Otherwise runs fast multi-pass diffusion inpainting
     */
    private fun inpaintArtworkTextDirtyRect(
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int,
        bubble: EditableRedrawBubble
    ) {
        val pad = 10
        val roi = Rect(
            (bubble.ocrRect.left - pad).coerceAtLeast(0),
            (bubble.ocrRect.top - pad).coerceAtLeast(0),
            (bubble.ocrRect.right + pad).coerceAtMost(imgW),
            (bubble.ocrRect.bottom + pad).coerceAtMost(imgH)
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 8 || rh < 8) return

        val work = IntArray(rw * rh)
        bitmap.getPixels(work, 0, rw, roi.left, roi.top, rw, rh)

        var bgLumaSum = 0L
        var bgLumaSqSum = 0L
        var bgCount = 0
        fun accumBorder(c: Int) {
            val l = luma(c).toLong()
            bgLumaSum += l
            bgLumaSqSum += l * l
            bgCount++
        }
        for (rx in 0 until rw) {
            accumBorder(work[rx])
            accumBorder(work[(rh - 1) * rw + rx])
        }
        for (ry in 1 until rh - 1) {
            accumBorder(work[ry * rw])
            accumBorder(work[ry * rw + rw - 1])
        }
        val avgBgLuma = (bgLumaSum / max(1, bgCount)).toInt()
        val variance = (bgLumaSqSum / max(1, bgCount)) - avgBgLuma.toLong() * avgBgLuma.toLong()
        val isTexturedScreentone = variance >= 380L && rw >= 18 && rh >= 18

        val innerL = (bubble.ocrRect.left - roi.left).coerceIn(2, rw - 3)
        val innerT = (bubble.ocrRect.top - roi.top).coerceIn(2, rh - 3)
        val innerR = (bubble.ocrRect.right - roi.left).coerceIn(innerL, rw - 3)
        val innerB = (bubble.ocrRect.bottom - roi.top).coerceIn(innerT, rh - 3)

        val rawMask = BooleanArray(rw * rh)
        var maskedCount = 0
        for (ry in innerT..innerB) {
            for (rx in innerL..innerR) {
                val l = luma(work[ry * rw + rx])
                val isInk = if (avgBgLuma >= 128) l < avgBgLuma - 36 else l > avgBgLuma + 36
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

        // 5x5 exemplar patch-copy synthesis for screentone / halftone / speedline backgrounds
        if (isTexturedScreentone) {
            val exemplars = ArrayList<Int>(48)
            val step = max(3, min(rw, rh) / 14)
            for (ry in 2 until rh - 2 step step) {
                for (rx in 2 until rw - 2 step step) {
                    var clean = true
                    for (dy in -2..2) {
                        val rowBase = (ry + dy) * rw
                        for (dx in -2..2) {
                            if (mask[rowBase + rx + dx]) {
                                clean = false
                                break
                            }
                        }
                        if (!clean) break
                    }
                    if (clean) exemplars.add(ry * rw + rx)
                }
            }

            if (exemplars.size >= 4) {
                var passes = 0
                while (passes < 12) {
                    var filledAny = false
                    for (ry in 2 until rh - 2 step 3) {
                        for (rx in 2 until rw - 2 step 3) {
                            if (known[ry * rw + rx]) continue
                            // Require at least 4 known neighbors in the 5x5 patch to match texture phase
                            var knownInPatch = 0
                            for (dy in -2..2) {
                                val rowBase = (ry + dy) * rw
                                for (dx in -2..2) {
                                    if (known[rowBase + rx + dx]) knownInPatch++
                                }
                            }
                            if (knownInPatch < 4) continue

                            var bestEx = exemplars[0]
                            var bestErr = Int.MAX_VALUE
                            for (ex in exemplars) {
                                val exX = ex % rw
                                val exY = ex / rw
                                var err = 0
                                for (dy in -2..2) {
                                    val tRow = (ry + dy) * rw
                                    val sRow = (exY + dy) * rw
                                    for (dx in -2..2) {
                                        val tIdx = tRow + rx + dx
                                        if (known[tIdx]) {
                                            val dl = abs(luma(work[tIdx]) - luma(work[sRow + exX + dx]))
                                            err += dl
                                            if (err >= bestErr) break
                                        }
                                    }
                                    if (err >= bestErr) break
                                }
                                if (err < bestErr) {
                                    bestErr = err
                                    bestEx = ex
                                }
                            }

                            val bx = bestEx % rw
                            val by = bestEx / rw
                            for (dy in -2..2) {
                                val tRow = (ry + dy) * rw
                                val sRow = (by + dy) * rw
                                for (dx in -2..2) {
                                    val tIdx = tRow + rx + dx
                                    if (!known[tIdx]) {
                                        work[tIdx] = work[sRow + bx + dx]
                                        known[tIdx] = true
                                        filledAny = true
                                    }
                                }
                            }
                        }
                    }
                    passes++
                    if (!filledAny) break
                }
            }
        }

        // Diffusion pass finishes any remaining unmasked pixels cleanly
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

        if (isTexturedScreentone) {
            // Skip blur on screentone patches so crisp halftone dots stay intact!
            bitmap.setPixels(work, 0, rw, roi.left, roi.top, rw, rh)
            return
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
        val text = MangaFontProvider.formatMangaText(bubble.translatedText, allCaps || bubble.isSfx)
        if (text.isEmpty()) return

        val usesCleanPaper = (bubble.isEnclosedBubble || bubble.isOpenBubble) && !bubble.isSfx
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

        val scale = (globalScale * bubble.fontScaleMultiplier * (if (bubble.isSfx) 1.15f else 1f)).coerceIn(0.6f, 2.2f)
        val baseUnit = max(14f, min(imgW, imgH) / 56f)
        val minPx = max(10f, baseUnit * 0.55f * scale)
        val maxPx = max(minPx + 4f, baseUnit * 2.3f * scale)

        val isShout = !bubble.isSfx && (text.endsWith("!") || text.contains("!?") || text.contains("!!"))
        val isThought = !bubble.isSfx && (text.startsWith("(") && text.endsWith(")"))

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = when {
                isThought -> Typeface.create(typeface, Typeface.ITALIC)
                isShout || bubble.isSfx -> Typeface.create(typeface, Typeface.BOLD)
                else -> typeface
            }
            isFakeBoldText = isShout || bubble.isSfx
            letterSpacing = if (bubble.isSfx) 0.04f else -0.015f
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
        var layoutW = availW
        var fillLayout = createBalancedLayout(text, layoutW, textPaint)

        // Diamond anti-widow comic shaping: if the last line is a tiny orphan word and we have
        // vertical room, gently tighten wrap width by 12% so dialogue forms an oval/diamond block.
        if (fillLayout.lineCount >= 2 && text.contains(' ')) {
            val lastIdx = fillLayout.lineCount - 1
            val lastW = fillLayout.getLineWidth(lastIdx)
            val prevW = fillLayout.getLineWidth(lastIdx - 1)
            if (prevW > 0f && lastW / prevW < 0.42f) {
                val narrower = max(24, (availW * 0.86f).toInt())
                val shaped = createBalancedLayout(text, narrower, textPaint)
                if (shaped.height <= availH && !hasMidWordBreak(text, shaped)) {
                    layoutW = narrower
                    fillLayout = shaped
                }
            }
        }

        val offsetX = targetRect.left + padH + max(0f, (availW - layoutW) / 2f)
        var offsetY = targetRect.top + padV + max(0f, (availH - fillLayout.height) / 2f)
        if (fillLayout.lineCount == 1) {
            val tightBounds = Rect()
            textPaint.getTextBounds(text, 0, text.length, tightBounds)
            val glyphMid = fillLayout.getLineBaseline(0) + (tightBounds.top + tightBounds.bottom) / 2f
            val boxMid = fillLayout.height / 2f
            offsetY += (boxMid - glyphMid).coerceIn(-best * 0.18f, best * 0.18f)
        }

        canvas.save()
        if (bubble.isSfx) {
            val cx = targetRect.exactCenterX()
            val cy = targetRect.exactCenterY()
            val tilt = if ((bubble.id.hashCode() and 1) == 0) -7f else 7f
            canvas.rotate(tilt, cx, cy)
        }
        canvas.translate(offsetX, offsetY)

        if (!usesCleanPaper) {
            val strokePaint = TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = max(3f, best * (if (bubble.isSfx) 0.24f else 0.18f))
                color = if (bubble.isDarkBubble) Color.rgb(16, 16, 20) else Color.rgb(252, 252, 250)
            }
            val strokeLayout = createBalancedLayout(text, layoutW, strokePaint)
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
