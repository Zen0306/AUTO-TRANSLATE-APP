package com.mangalens.autotranslate.redraw

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Fast, lightweight speech-bubble interior detector using bounded BFS flood-fill.
 * Locates the exact interior contour of white or dark manga speech bubbles around an OCR rect
 * so live overlays and raw-page redraws stay centered inside the real bubble without covering
 * borders, tails, or artwork.
 */
object SpeechBubbleLocator {

    data class BubbleLocation(
        val isEnclosedBubble: Boolean,
        val bubbleBounds: Rect,
        val safeTextRect: Rect,
        val fillColor: Int,
        val textColor: Int,
        val isDarkBubble: Boolean,
        val isOpenBubble: Boolean = false
    )

    fun locate(bitmap: Bitmap, ocrRect: Rect, highPrecision: Boolean = false): BubbleLocation {
        val bw = bitmap.width
        val bh = bitmap.height
        if (bw <= 4 || bh <= 4 || bitmap.isRecycled) {
            return fallbackLocation(ocrRect)
        }

        val clampedOcr = Rect(
            ocrRect.left.coerceIn(0, bw - 1),
            ocrRect.top.coerceIn(0, bh - 1),
            ocrRect.right.coerceIn(1, bw),
            ocrRect.bottom.coerceIn(1, bh)
        )
        if (clampedOcr.width() < 4 || clampedOcr.height() < 4) {
            return fallbackLocation(clampedOcr)
        }

        // 1. Sample background tone around and inside the OCR rect (ignoring dark/light ink strokes)
        val bgSample = sampleDominantBackground(bitmap, clampedOcr)
        val isLightBg = bgSample.luma >= 188
        val isDarkBg = bgSample.luma <= 68
        val isUniformBg = bgSample.spread <= 34

        if (!isUniformBg || (!isLightBg && !isDarkBg)) {
            return BubbleLocation(
                isEnclosedBubble = false,
                bubbleBounds = clampedOcr,
                safeTextRect = clampedOcr,
                fillColor = if (bgSample.luma < 120) Color.rgb(22, 23, 28) else Color.rgb(252, 252, 250),
                textColor = if (bgSample.luma < 120) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
                isDarkBubble = bgSample.luma < 120,
                isOpenBubble = false
            )
        }

        // 2. Define bounded ROI around ocrRect so flood-fill stays fast (< 1.5ms)
        val expandX = min((bw * 0.24f).toInt(), max(clampedOcr.width(), 120))
        val expandY = min((bh * 0.20f).toInt(), max(clampedOcr.height(), 120))
        val roi = Rect(
            (clampedOcr.left - expandX).coerceAtLeast(0),
            (clampedOcr.top - expandY).coerceAtLeast(0),
            (clampedOcr.right + expandX).coerceAtMost(bw),
            (clampedOcr.bottom + expandY).coerceAtMost(bh)
        )

        val step = if (highPrecision) {
            if (max(roi.width(), roi.height()) > 420) 2 else 1
        } else {
            max(2, max(roi.width(), roi.height()) / 96)
        }

        val gw = max(1, roi.width() / step)
        val gh = max(1, roi.height() / step)
        val totalCells = gw * gh

        // Bulk-copy ROI pixels once (10x faster than repeated bitmap.getPixel calls)
        val roiW = roi.width()
        val roiH = roi.height()
        val roiPixels = IntArray(roiW * roiH)
        bitmap.getPixels(roiPixels, 0, roiW, roi.left, roi.top, roiW, roiH)

        val bgR = Color.red(bgSample.color)
        val bgG = Color.green(bgSample.color)
        val bgB = Color.blue(bgSample.color)
        val colorTol = 44

        // Precompute bg grid + 1-cell border closing to bridge tiny JPEG outline cracks without leaking
        val isBgGrid = BooleanArray(totalCells)
        for (gy in 0 until gh) {
            val py = min(roiH - 1, gy * step)
            val rowOff = py * roiW
            val gOff = gy * gw
            for (gx in 0 until gw) {
                val px = min(roiW - 1, gx * step)
                val c = roiPixels[rowOff + px]
                isBgGrid[gOff + gx] = abs(Color.red(c) - bgR) <= colorTol &&
                    abs(Color.green(c) - bgG) <= colorTol &&
                    abs(Color.blue(c) - bgB) <= colorTol
            }
        }
        val seedLeft = ((clampedOcr.left - roi.left) / step).coerceIn(0, gw - 1)
        val seedTop = ((clampedOcr.top - roi.top) / step).coerceIn(0, gh - 1)
        val seedRight = ((clampedOcr.right - roi.left) / step).coerceIn(seedLeft, gw - 1)
        val seedBottom = ((clampedOcr.bottom - roi.top) / step).coerceIn(seedTop, gh - 1)

        val traversable = isBgGrid.copyOf()
        for (gy in 1 until gh - 1) {
            val gOff = gy * gw
            for (gx in 1 until gw - 1) {
                val idx = gOff + gx
                if (!isBgGrid[idx]) continue
                if (gx in seedLeft..seedRight && gy in seedTop..seedBottom) continue
                val horizWall = !isBgGrid[idx - 1] && !isBgGrid[idx + 1]
                val vertWall = !isBgGrid[idx - gw] && !isBgGrid[idx + gw]
                if (horizWall || vertWall) traversable[idx] = false
            }
        }

        val visited = BooleanArray(totalCells)
        val queue = IntArray(totalCells)
        var head = 0
        var tail = 0

        fun tryEnqueue(gx: Int, gy: Int) {
            val idx = gy * gw + gx
            if (!visited[idx] && traversable[idx]) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

        for (gx in seedLeft..seedRight) {
            tryEnqueue(gx, seedTop)
            tryEnqueue(gx, seedBottom)
            tryEnqueue(gx, (seedTop + seedBottom) / 2)
        }
        for (gy in seedTop..seedBottom) {
            tryEnqueue(seedLeft, gy)
            tryEnqueue(seedRight, gy)
            tryEnqueue((seedLeft + seedRight) / 2, gy)
        }

        if (tail == 0) {
            return fallbackLocation(clampedOcr, bgSample.color, isDarkBg)
        }

        var minGx = gw
        var minGy = gh
        var maxGx = 0
        var maxGy = 0
        var touchedEdges = 0
        var touchTop = false
        var touchBottom = false
        var touchLeft = false
        var touchRight = false

        while (head < tail) {
            val idx = queue[head++]
            val gx = idx % gw
            val gy = idx / gw

            if (gx < minGx) minGx = gx
            if (gx > maxGx) maxGx = gx
            if (gy < minGy) minGy = gy
            if (gy > maxGy) maxGy = gy

            if (gx == 0) touchLeft = true
            if (gx == gw - 1) touchRight = true
            if (gy == 0) touchTop = true
            if (gy == gh - 1) touchBottom = true

            if (gx > 0) tryEnqueue(gx - 1, gy)
            if (gx + 1 < gw) tryEnqueue(gx + 1, gy)
            if (gy > 0) tryEnqueue(gx, gy - 1)
            if (gy + 1 < gh) tryEnqueue(gx, gy + 1)
        }

        if (touchTop) touchedEdges++
        if (touchBottom) touchedEdges++
        if (touchLeft) touchedEdges++
        if (touchRight) touchedEdges++

        val fillRatio = tail.toFloat() / totalCells.coerceAtLeast(1)

        // If flood-fill escaped onto a broken-outline bubble or open paper margin, flag as open bubble
        val escaped = touchedEdges >= 3 || fillRatio > 0.72f
        if (escaped || maxGx <= minGx || maxGy <= minGy) {
            val padX = max(10, (clampedOcr.width() * 0.14f).toInt())
            val padY = max(8, (clampedOcr.height() * 0.10f).toInt())
            val expanded = Rect(
                (clampedOcr.left - padX).coerceAtLeast(0),
                (clampedOcr.top - padY).coerceAtLeast(0),
                (clampedOcr.right + padX).coerceAtMost(bw),
                (clampedOcr.bottom + padY).coerceAtMost(bh)
            )
            return BubbleLocation(
                isEnclosedBubble = false,
                bubbleBounds = expanded,
                safeTextRect = expanded,
                fillColor = bgSample.color,
                textColor = if (isDarkBg) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
                isDarkBubble = isDarkBg,
                isOpenBubble = true
            )
        }

        val bubbleBounds = Rect(
            (roi.left + minGx * step).coerceIn(0, bw - 1),
            (roi.top + minGy * step).coerceIn(0, bh - 1),
            (roi.left + (maxGx + 1) * step).coerceIn(1, bw),
            (roi.top + (maxGy + 1) * step).coerceIn(1, bh)
        )

        // Compute inscribed safe text rectangle by measuring chord spans near center of the bubble
        val safeRect = computeSafeInscribedRect(
            visited = visited,
            gw = gw,
            gh = gh,
            minGx = minGx,
            minGy = minGy,
            maxGx = maxGx,
            maxGy = maxGy,
            roi = roi,
            step = step,
            fallbackOcr = clampedOcr
        )

        return BubbleLocation(
            isEnclosedBubble = true,
            bubbleBounds = bubbleBounds,
            safeTextRect = safeRect,
            fillColor = bgSample.color,
            textColor = if (isDarkBg) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
            isDarkBubble = isDarkBg,
            isOpenBubble = false
        )
    }

    /**
     * Pure-JVM helper to find an inscribed safe text rect inside a bubble mask, keeping
     * text centered inside curved/oval bubbles without colliding with bubble borders.
     */
    internal fun computeSafeInscribedRect(
        visited: BooleanArray,
        gw: Int,
        gh: Int,
        minGx: Int,
        minGy: Int,
        maxGx: Int,
        maxGy: Int,
        roi: Rect,
        step: Int,
        fallbackOcr: Rect
    ): Rect {
        val spanW = maxGx - minGx + 1
        val spanH = maxGy - minGy + 1
        if (spanW < 4 || spanH < 4) return fallbackOcr

        // Measure horizontal span across the central 50% vertical band
        val yLow = minGy + (spanH * 0.25f).toInt()
        val yHigh = maxGy - (spanH * 0.25f).toInt()
        var innerLeft = minGx
        var innerRight = maxGx
        for (gy in yLow..yHigh) {
            var rowL = -1
            var rowR = -1
            for (gx in minGx..maxGx) {
                if (visited[gy * gw + gx]) {
                    if (rowL == -1) rowL = gx
                    rowR = gx
                }
            }
            if (rowL != -1 && rowR > rowL) {
                innerLeft = max(innerLeft, rowL)
                innerRight = min(innerRight, rowR)
            }
        }

        // Measure vertical span across the central 50% horizontal band
        val xLow = minGx + (spanW * 0.25f).toInt()
        val xHigh = maxGx - (spanW * 0.25f).toInt()
        var innerTop = minGy
        var innerBottom = maxGy
        for (gx in xLow..xHigh) {
            var colT = -1
            var colB = -1
            for (gy in minGy..maxGy) {
                if (visited[gy * gw + gx]) {
                    if (colT == -1) colT = gy
                    colB = gy
                }
            }
            if (colT != -1 && colB > colT) {
                innerTop = max(innerTop, colT)
                innerBottom = min(innerBottom, colB)
            }
        }

        // Ensure safe rect doesn't collapse on weird shapes
        if (innerRight - innerLeft < spanW * 0.35f) {
            innerLeft = minGx + (spanW * 0.14f).toInt()
            innerRight = maxGx - (spanW * 0.14f).toInt()
        }
        if (innerBottom - innerTop < spanH * 0.35f) {
            innerTop = minGy + (spanH * 0.14f).toInt()
            innerBottom = maxGy - (spanH * 0.14f).toInt()
        }

        val padX = max(2, ((innerRight - innerLeft) * step * 0.06f).toInt())
        val padY = max(2, ((innerBottom - innerTop) * step * 0.06f).toInt())

        val candidate = Rect(
            roi.left + innerLeft * step + padX,
            roi.top + innerTop * step + padY,
            roi.left + (innerRight + 1) * step - padX,
            roi.top + (innerBottom + 1) * step - padY
        )

        return if (candidate.width() >= max(24, (fallbackOcr.width() * 0.65f).toInt()) &&
            candidate.height() >= max(20, (fallbackOcr.height() * 0.55f).toInt())
        ) {
            candidate
        } else {
            fallbackOcr
        }
    }

    private data class BgSample(val color: Int, val luma: Int, val spread: Int)

    private fun sampleDominantBackground(bitmap: Bitmap, rect: Rect): BgSample {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val lumas = ArrayList<Int>(32)
        val reds = ArrayList<Int>(32)
        val greens = ArrayList<Int>(32)
        val blues = ArrayList<Int>(32)

        val stepX = max(1, rect.width() / 6)
        val stepY = max(1, rect.height() / 6)
        val inset = 2

        fun add(x: Int, y: Int) {
            val px = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val l = (77 * r + 150 * g + 29 * b) shr 8
            lumas.add(l)
            reds.add(r)
            greens.add(g)
            blues.add(b)
        }

        for (i in 0..6) {
            val x = rect.left + i * stepX
            val y = rect.top + i * stepY
            add(x, rect.top - inset)
            add(x, rect.bottom + inset)
            add(rect.left - inset, y)
            add(rect.right + inset, y)
        }

        if (lumas.isEmpty()) {
            return BgSample(Color.rgb(252, 252, 250), 251, 0)
        }

        val sortedLumas = lumas.sorted()
        val medianLuma = sortedLumas[sortedLumas.size / 2]
        val q1 = sortedLumas[sortedLumas.size / 4]
        val q3 = sortedLumas[(sortedLumas.size * 3) / 4]
        val spread = q3 - q1

        // Use pixels near the median luminance to compute exact paper/bubble RGB
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0
        for (i in lumas.indices) {
            if (abs(lumas[i] - medianLuma) <= 24) {
                rSum += reds[i]
                gSum += greens[i]
                bSum += blues[i]
                count++
            }
        }
        val color = if (count > 0) {
            Color.rgb((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
        } else {
            if (medianLuma < 120) Color.rgb(22, 23, 28) else Color.rgb(252, 252, 250)
        }
        return BgSample(color, medianLuma, spread)
    }

    private fun fallbackLocation(
        rect: Rect,
        fillColor: Int = Color.rgb(252, 252, 250),
        isDark: Boolean = false
    ) = BubbleLocation(
        isEnclosedBubble = false,
        bubbleBounds = rect,
        safeTextRect = rect,
        fillColor = fillColor,
        textColor = if (isDark) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
        isDarkBubble = isDark
    )
}
