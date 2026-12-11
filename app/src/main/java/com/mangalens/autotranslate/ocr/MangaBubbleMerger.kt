package com.mangalens.autotranslate.ocr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.mangalens.autotranslate.model.MergedBubble
import com.mangalens.autotranslate.model.OcrTextElement
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SfxMode
import com.mangalens.autotranslate.model.SourceLanguage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Groups raw OCR lines/blocks into clean speech bubbles for manga, manhwa, and general screens.
 * Includes:
 * - Vertical Japanese/Chinese right-to-left column merging
 * - Furigana stripping (thin ruby columns adjacent to kanji columns)
 * - Stylized SFX (onomatopoeia) dictionary tagging or filtering
 * - Status/navigation bar safe-margin filtering
 * - Tablet landscape double-page spread spine awareness
 */
object MangaBubbleMerger {

    private val NOISE_ONLY_REGEX = Regex("^[\\s\\p{Punct}・ー〜～…！？。、「」『』（）()\\[\\]{}|/\\\\_\\-=+*~`'\"]+$")
    private val PURE_NUMBER_REGEX = Regex("^\\d{1,3}$")
    private val KANA_ONLY_REGEX = Regex("^[\\u3040-\\u309F\\u30A0-\\u30FFー・]+$")
    private val KATAKANA_SFX_REGEX = Regex("^[\\u30A0-\\u30FFーッっ!?！？・]{2,8}$")
    private val REPEATED_CHAR_SFX_REGEX = Regex("^(.)\\1{2,}[!?！？ー]*$")
    private val REPEATED_PAIR_SFX_REGEX = Regex("^(.{2})\\1+[!?！？ー]*$")
    private val ARTWORK_HALLUCINATION_REGEX = Regex("^[Il1|0OoTtXxVv+\\-=_/\\\\一二三丨口十人]$")

    fun merge(
        rawElements: List<OcrTextElement>,
        sourceLanguage: SourceLanguage,
        preset: ReadingPreset,
        imageWidth: Int,
        imageHeight: Int,
        filterFurigana: Boolean = true,
        filterSfx: Boolean = true,
        applyScreenMarginFilter: Boolean = true,
        sfxMode: SfxMode? = null
    ): List<MergedBubble> {
        val effectiveSfxMode = sfxMode ?: if (filterSfx) SfxMode.SKIP else SfxMode.TRANSLATE

        var cleaned = rawElements
            .map { it.copy(text = it.text.trim()) }
            .filter { el -> isValidTextElement(el, imageHeight, applyScreenMarginFilter) }

        if (cleaned.isEmpty()) return emptyList()

        // Strip tiny Japanese furigana (ruby) columns before clustering so kanji aren't garbled
        if (filterFurigana && sourceLanguage == SourceLanguage.JAPANESE) {
            cleaned = stripFurigana(cleaned)
        }

        if (cleaned.isEmpty()) return emptyList()

        val isDoublePageSpread = preset.rightToLeftOrder && imageWidth > imageHeight * 1.15f
        val spineX = imageWidth / 2

        val n = cleaned.size
        val parent = IntArray(n) { it }
        val clusterLeft = IntArray(n) { cleaned[it].left }
        val clusterTop = IntArray(n) { cleaned[it].top }
        val clusterRight = IntArray(n) { cleaned[it].right }
        val clusterBottom = IntArray(n) { cleaned[it].bottom }

        val maxClusterWidth = (imageWidth * (if (isDoublePageSpread) 0.28f else 0.40f)).toInt()
        val maxClusterHeight = (imageHeight * 0.34f).toInt()

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun tryUnion(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) return
            val newL = min(clusterLeft[ra], clusterLeft[rb])
            val newT = min(clusterTop[ra], clusterTop[rb])
            val newR = max(clusterRight[ra], clusterRight[rb])
            val newB = max(clusterBottom[ra], clusterBottom[rb])
            // Strictly prevent transitive chaining from forming oversized drifted boxes
            if ((newR - newL) > maxClusterWidth || (newB - newT) > maxClusterHeight) return
            parent[ra] = rb
            clusterLeft[rb] = newL
            clusterTop[rb] = newT
            clusterRight[rb] = newR
            clusterBottom[rb] = newB
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldMerge(cleaned[i], cleaned[j], preset, isDoublePageSpread, spineX)) {
                    tryUnion(i, j)
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<OcrTextElement>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { mutableListOf() }.add(cleaned[i])
        }

        val joinWithSpace = sourceLanguage == SourceLanguage.KOREAN || sourceLanguage == SourceLanguage.LATIN

        val merged = groups.values
            .mapNotNull { group -> buildMergedBubble(group, preset, joinWithSpace, sourceLanguage) }
            .filter { bubble -> !(bubble.text.length == 1 && ARTWORK_HALLUCINATION_REGEX.matches(bubble.text)) }
            .mapNotNull { bubble ->
                val dictHit = SfxDictionary.isKnownSfx(bubble.text)
                val looksLikeSfx = dictHit || isLikelySfx(bubble, sourceLanguage)
                when (effectiveSfxMode) {
                    SfxMode.SKIP -> if (looksLikeSfx) null else bubble
                    SfxMode.DICTIONARY -> when {
                        dictHit -> bubble.copy(isSfx = true)
                        looksLikeSfx -> null
                        else -> bubble
                    }
                    SfxMode.TRANSLATE -> if (looksLikeSfx) bubble.copy(isSfx = true) else bubble
                }
            }

        return merged.sortedWith(
            when {
                isDoublePageSpread -> {
                    compareByDescending<MergedBubble> { ((it.left + it.right) / 2) >= spineX }
                        .thenBy { it.top / max(1, imageHeight / 6) }
                        .thenByDescending { it.right }
                }
                preset.rightToLeftOrder -> {
                    compareBy<MergedBubble> { it.top / max(1, imageHeight / 6) }.thenByDescending { it.right }
                }
                else -> {
                    compareBy<MergedBubble> { it.top }.thenBy { it.left }
                }
            }
        )
    }

    /**
     * Removes narrow vertical kana-only columns sitting immediately to the RIGHT of a wider
     * vertical kanji column with overlapping Y span (Japanese manga furigana).
     */
    private fun stripFurigana(elements: List<OcrTextElement>): List<OcrTextElement> {
        if (elements.size < 2) return elements
        return elements.filterIndexed { idx, candidate ->
            if (!candidate.isVertical || !KANA_ONLY_REGEX.matches(candidate.text)) {
                return@filterIndexed true
            }
            val isRubyOfNeighbor = elements.indices.any { otherIdx ->
                if (otherIdx == idx) return@any false
                val main = elements[otherIdx]
                if (!main.isVertical) return@any false

                val significantlyNarrower = candidate.width <= main.width * 0.45f
                val isToTheRightOfMain = candidate.left >= main.right - main.width * 0.25f
                val hGap = horizontalGap(candidate, main)
                val closeHorizontally = hGap <= max(main.width * 0.55f, 10f)
                val yOverlap = overlapLength(candidate.top, candidate.bottom, main.top, main.bottom)
                val overlapsVertically = yOverlap >= candidate.height * 0.55f

                significantlyNarrower && isToTheRightOfMain && closeHorizontally && overlapsVertically
            }
            !isRubyOfNeighbor
        }
    }

    private fun isLikelySfx(bubble: MergedBubble, sourceLanguage: SourceLanguage): Boolean {
        val t = bubble.text.replace(" ", "")
        if (t.length <= 1) return false
        if (REPEATED_CHAR_SFX_REGEX.matches(t) || REPEATED_PAIR_SFX_REGEX.matches(t)) {
            return true
        }
        if (sourceLanguage == SourceLanguage.JAPANESE && KATAKANA_SFX_REGEX.matches(t) && t.length <= 5) {
            val approxCharSize = max(bubble.width, bubble.height).toFloat() / max(1, t.length)
            if (approxCharSize >= 48f) return true
        }
        return false
    }

    private fun isValidTextElement(
        el: OcrTextElement,
        imageHeight: Int,
        applyScreenMarginFilter: Boolean
    ): Boolean {
        if (el.text.isEmpty()) return false
        if (el.width < 5 || el.height < 5) return false
        if (applyScreenMarginFilter) {
            if (el.bottom <= imageHeight * 0.032f || el.top >= imageHeight * 0.968f) return false
            val inEdgeMargin = el.top < imageHeight * 0.05f || el.bottom > imageHeight * 0.95f
            if (inEdgeMargin && PURE_NUMBER_REGEX.matches(el.text)) return false
        }
        if (el.text.length <= 2 && NOISE_ONLY_REGEX.matches(el.text)) return false
        return true
    }

    private fun shouldMerge(
        a: OcrTextElement,
        b: OcrTextElement,
        preset: ReadingPreset,
        isDoublePageSpread: Boolean,
        spineX: Int
    ): Boolean {
        if (isDoublePageSpread) {
            val aOnRight = a.centerX >= spineX
            val bOnRight = b.centerX >= spineX
            if (aOnRight != bOnRight) return false
        }

        val hGap = horizontalGap(a, b)
        val vGap = verticalGap(a, b)

        val clearlyHorizontal = (a.width > a.height * 1.6f) && (b.width > b.height * 1.6f)
        val verticalMode = (a.isVertical && b.isVertical) ||
            (preset.verticalTextPriority && !clearlyHorizontal)

        return if (verticalMode) {
            // Prevent big titles/SFX from merging into small dialogue bubbles
            val sizeRatio = max(a.width, b.width).toFloat() / min(a.width, b.width).coerceAtLeast(1)
            if (sizeRatio > 2.2f) return false

            val avgColWidth = (a.width + b.width) / 2f
            val yOverlap = overlapLength(a.top, a.bottom, b.top, b.bottom)
            val minHeight = min(a.height, b.height).toFloat()
            val closeHorizontally = hGap <= max(avgColWidth * 1.18f, 14f)
            val alignedVertically = yOverlap >= minHeight * 0.25f

            val xOverlap = overlapLength(a.left, a.right, b.left, b.right)
            val sameColumnStacked = xOverlap >= min(a.width, b.width) * 0.45f && vGap <= max(avgColWidth * 1.15f, 14f)

            (closeHorizontally && alignedVertically) || sameColumnStacked
        } else {
            val sizeRatio = max(a.height, b.height).toFloat() / min(a.height, b.height).coerceAtLeast(1)
            if (sizeRatio > 2.2f) return false

            val avgLineHeight = (a.height + b.height) / 2f
            val xOverlap = overlapLength(a.left, a.right, b.left, b.right)
            val minWidth = min(a.width, b.width).toFloat()
            val closeVertically = vGap <= max(avgLineHeight * 0.95f, 12f)
            val alignedHorizontally = xOverlap >= minWidth * 0.3f || abs(a.centerX - b.centerX) <= max(a.width, b.width) * 0.45f

            val yOverlap = overlapLength(a.top, a.bottom, b.top, b.bottom)
            val sameLineAdjacent = yOverlap >= min(a.height, b.height) * 0.5f && hGap <= max(avgLineHeight * 1.15f, 14f)

            (closeVertically && alignedHorizontally) || sameLineAdjacent
        }
    }

    private fun buildMergedBubble(
        group: List<OcrTextElement>,
        preset: ReadingPreset,
        joinWithSpace: Boolean,
        sourceLanguage: SourceLanguage
    ): MergedBubble? {
        if (group.isEmpty()) return null

        val left = group.minOf { it.left }
        val top = group.minOf { it.top }
        val right = group.maxOf { it.right }
        val bottom = group.maxOf { it.bottom }

        val clearlyHorizontalCount = group.count { it.width > it.height * 1.6f }
        val verticalVotes = group.count { it.isVertical }
        val isVerticalBubble = when {
            preset.verticalTextPriority -> clearlyHorizontalCount * 2 < group.size
            else -> verticalVotes * 2 >= group.size && verticalVotes > 0
        }

        val ordered = if (isVerticalBubble) {
            val avgColWidth = group.map { it.width }.average().toFloat().coerceAtLeast(10f)
            val colTolerance = max(avgColWidth * 0.58f, 12f)
            val byRight = group.sortedByDescending { it.centerX }
            val columns = mutableListOf<MutableList<OcrTextElement>>()

            for (el in byRight) {
                val targetCol = columns.firstOrNull { col ->
                    val colAvgX = col.map { it.centerX }.average().toFloat()
                    abs(el.centerX - colAvgX) <= colTolerance
                }
                if (targetCol != null) {
                    targetCol.add(el)
                } else {
                    columns.add(mutableListOf(el))
                }
            }

            columns
                .sortedByDescending { col -> col.map { it.centerX }.average() }
                .flatMap { col -> col.sortedBy { it.top } }
        } else {
            val avgLineHeight = group.map { it.height }.average().toFloat().coerceAtLeast(10f)
            val rowTolerance = max(avgLineHeight * 0.58f, 10f)
            val byTop = group.sortedBy { it.centerY }
            val rows = mutableListOf<MutableList<OcrTextElement>>()

            for (el in byTop) {
                val targetRow = rows.firstOrNull { row ->
                    val rowAvgY = row.map { it.centerY }.average().toFloat()
                    abs(el.centerY - rowAvgY) <= rowTolerance
                }
                if (targetRow != null) {
                    targetRow.add(el)
                } else {
                    rows.add(mutableListOf(el))
                }
            }

            rows
                .sortedBy { row -> row.map { it.centerY }.average() }
                .flatMap { row -> row.sortedBy { it.left } }
        }

        val separator = if (joinWithSpace) " " else ""
        val joined = ordered.joinToString(separator) { it.text }
        val mergedText = MangaTextCleaner.cleanForTranslation(joined, sourceLanguage)

        if (mergedText.isEmpty()) return null

        return MergedBubble(
            text = mergedText,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            isVerticalOrigin = isVerticalBubble
        )
    }

    private fun horizontalGap(a: OcrTextElement, b: OcrTextElement): Int =
        max(0, max(a.left - b.right, b.left - a.right))

    private fun verticalGap(a: OcrTextElement, b: OcrTextElement): Int =
        max(0, max(a.top - b.bottom, b.top - a.bottom))

    private fun overlapLength(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): Int =
        max(0, min(aEnd, bEnd) - max(aStart, bStart))
}

/**
 * Samples the dominant background color around a speech bubble in a captured frame
 * so overlays blend cleanly into white manga bubbles or black narration boxes.
 */
object BubbleColorSampler {

    data class BubblePalette(
        val backgroundColor: Int,
        val textColor: Int,
        val isDark: Boolean
    )

    fun sample(bitmap: Bitmap, rect: Rect, opacityPercent: Int, adaptive: Boolean): BubblePalette {
        val alpha = ((opacityPercent.coerceIn(40, 100) / 100f) * 255).toInt()

        if (!adaptive || bitmap.isRecycled) {
            return BubblePalette(
                backgroundColor = Color.argb(alpha, 250, 250, 252),
                textColor = Color.rgb(18, 18, 22),
                isDark = false
            )
        }

        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) {
            return BubblePalette(Color.argb(alpha, 250, 250, 252), Color.rgb(18, 18, 22), false)
        }

        val sampleRect = Rect(
            rect.left.coerceIn(0, maxX),
            rect.top.coerceIn(0, maxY),
            rect.right.coerceIn(0, maxX),
            rect.bottom.coerceIn(0, maxY)
        )

        val lumaList = ArrayList<Int>(16)
        val stepX = max(1, sampleRect.width() / 4)
        val stepY = max(1, sampleRect.height() / 4)

        for (i in 0..4) {
            val x = (sampleRect.left + i * stepX).coerceIn(0, maxX)
            val y = (sampleRect.top + i * stepY).coerceIn(0, maxY)
            collectLuma(bitmap, x, sampleRect.top, lumaList)
            collectLuma(bitmap, x, sampleRect.bottom, lumaList)
            collectLuma(bitmap, sampleRect.left, y, lumaList)
            collectLuma(bitmap, sampleRect.right, y, lumaList)
        }

        if (lumaList.isEmpty()) {
            return BubblePalette(Color.argb(alpha, 250, 250, 252), Color.rgb(18, 18, 22), false)
        }

        lumaList.sort()
        val medianLuma = lumaList[lumaList.size / 2]
        val isDark = medianLuma < 115

        return if (isDark) {
            BubblePalette(
                backgroundColor = Color.argb(alpha, 22, 23, 28),
                textColor = Color.rgb(245, 246, 250),
                isDark = true
            )
        } else {
            BubblePalette(
                backgroundColor = Color.argb(alpha, 252, 252, 250),
                textColor = Color.rgb(18, 18, 22),
                isDark = false
            )
        }
    }

    private fun collectLuma(bitmap: Bitmap, x: Int, y: Int, lumas: MutableList<Int>) {
        val px = bitmap.getPixel(x, y)
        val luma = (0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)).toInt()
        lumas.add(luma)
    }
}
