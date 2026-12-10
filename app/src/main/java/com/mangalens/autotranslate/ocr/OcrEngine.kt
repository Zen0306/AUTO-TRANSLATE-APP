package com.mangalens.autotranslate.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.mangalens.autotranslate.model.MergedBubble
import com.mangalens.autotranslate.model.OcrTextElement
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SourceLanguage
import kotlinx.coroutines.tasks.await
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-clarity on-device OCR wrapper around Google Play Services ML Kit Text Recognition v2.
 * Features:
 * - 3-tile overlapping scanning on ultra-tall phones / long webtoon strips
 * - 2-tile overlapping scanning on portrait manga pages & wide landscape tablet spreads
 * - Optional Stage-2 2x upscaled contrast-boosted crop re-recognition for tiny/narrow bubbles
 * - Dedicated 2.5x region-snip OCR for tiny footnotes & corner captions
 */
class OcrEngine {

    private var activeLanguage: SourceLanguage? = null
    private var recognizer: TextRecognizer? = null

    @Synchronized
    private fun getRecognizer(language: SourceLanguage): TextRecognizer {
        if (activeLanguage == language && recognizer != null) {
            return recognizer!!
        }
        recognizer?.close()
        val created = when (language) {
            SourceLanguage.JAPANESE ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            SourceLanguage.KOREAN ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            SourceLanguage.CHINESE ->
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            SourceLanguage.LATIN ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        activeLanguage = language
        recognizer = created
        return created
    }

    suspend fun recognize(bitmap: Bitmap, language: SourceLanguage): List<OcrTextElement> {
        val client = getRecognizer(language)
        val w = bitmap.width
        val h = bitmap.height

        // Ultra-tall phone screen or long webtoon strip -> 3 overlapping horizontal bands
        if (h > w * 1.85f && h >= 1600) {
            val bands = listOf(
                0 to (h * 0.38f).toInt(),
                (h * 0.31f).toInt() to (h * 0.69f).toInt(),
                (h * 0.62f).toInt() to h
            )
            var combined = emptyList<OcrTextElement>()
            for ((startY, endY) in bands) {
                val tileH = (endY - startY).coerceAtLeast(32)
                val tile = Bitmap.createBitmap(bitmap, 0, startY, w, tileH)
                val tileEls = try {
                    runOnTile(client, tile, offsetX = 0, offsetY = startY)
                } finally {
                    tile.recycle()
                }
                combined = if (combined.isEmpty()) tileEls else deduplicateOverlap(combined, tileEls)
            }
            return combined
        }

        // Standard portrait phone / raw manga page -> 2 overlapping horizontal bands
        if (h > w * 1.2f && h >= 1000) {
            val topEnd = (h * 0.55f).toInt()
            val bottomStart = (h * 0.45f).toInt()
            val topTile = Bitmap.createBitmap(bitmap, 0, 0, w, topEnd)
            val bottomTile = Bitmap.createBitmap(bitmap, 0, bottomStart, w, h - bottomStart)
            return try {
                val topElements = runOnTile(client, topTile, offsetX = 0, offsetY = 0)
                val bottomElements = runOnTile(client, bottomTile, offsetX = 0, offsetY = bottomStart)
                deduplicateOverlap(topElements, bottomElements)
            } finally {
                topTile.recycle()
                bottomTile.recycle()
            }
        }

        // Wide landscape tablet double-page spread -> 2 overlapping vertical halves
        if (w > h * 1.15f && w >= 1100) {
            val leftEnd = (w * 0.55f).toInt()
            val rightStart = (w * 0.45f).toInt()
            val leftTile = Bitmap.createBitmap(bitmap, 0, 0, leftEnd, h)
            val rightTile = Bitmap.createBitmap(bitmap, rightStart, 0, w - rightStart, h)
            return try {
                val leftElements = runOnTile(client, leftTile, offsetX = 0, offsetY = 0)
                val rightElements = runOnTile(client, rightTile, offsetX = rightStart, offsetY = 0)
                deduplicateOverlap(leftElements, rightElements)
            } finally {
                leftTile.recycle()
                rightTile.recycle()
            }
        }

        return runOnTile(client, bitmap, offsetX = 0, offsetY = 0)
    }

    /**
     * Stage-2 small-text boost: re-scans small/narrow bubbles (tiny manga kanji, cramped bubbles)
     * by cropping with padding, upscaling 2x with boosted ink contrast, and re-running OCR.
     * Caps to top 6 smallest bubbles per page to keep latency ultra-fast.
     */
    suspend fun refineSmallBubbles(
        bitmap: Bitmap,
        bubbles: List<MergedBubble>,
        language: SourceLanguage,
        preset: ReadingPreset,
        filterFurigana: Boolean
    ): List<MergedBubble> {
        if (bubbles.isEmpty()) return bubbles
        val client = getRecognizer(language)

        var refinedCount = 0
        return bubbles.map { bubble ->
            val minDim = min(bubble.width, bubble.height)
            val isSmall = minDim < 92 || bubble.width < 68 || bubble.height < 68
            if (!isSmall || refinedCount >= MAX_SMALL_BUBBLE_REFINES) {
                return@map bubble
            }
            refinedCount++

            val pad = max(14, (minDim * 0.28f).toInt())
            val cropRect = Rect(
                (bubble.left - pad).coerceIn(0, bitmap.width - 1),
                (bubble.top - pad).coerceIn(0, bitmap.height - 1),
                (bubble.right + pad).coerceIn(1, bitmap.width),
                (bubble.bottom + pad).coerceIn(1, bitmap.height)
            )
            if (cropRect.width() < 12 || cropRect.height() < 12) return@map bubble

            val elements = recognizeCropUpscaled(client, bitmap, cropRect, language, upscaleFactor = 2.0f)
            if (elements.isEmpty()) return@map bubble

            val remerged = MangaBubbleMerger.merge(
                rawElements = elements,
                sourceLanguage = language,
                preset = preset,
                imageWidth = cropRect.width(),
                imageHeight = cropRect.height(),
                filterFurigana = filterFurigana,
                filterSfx = false,
                applyScreenMarginFilter = false
            )
            val bestText = remerged.joinToString(
                if (language == SourceLanguage.KOREAN || language == SourceLanguage.LATIN) " " else ""
            ) { it.text }.trim()

            val cleanedBest = MangaTextCleaner.cleanForTranslation(bestText, language)
            val cleanedOrig = MangaTextCleaner.cleanForTranslation(bubble.text, language)

            // Prefer upscaled text when it recovered more characters or valid CJK glyphs
            if (cleanedBest.isNotEmpty() && cleanedBest.length >= cleanedOrig.length) {
                bubble.copy(text = cleanedBest)
            } else {
                bubble.copy(text = cleanedOrig)
            }
        }
    }

    /**
     * High-precision zoomed OCR for a user-selected screen crop region (Region-Snip tool).
     */
    suspend fun recognizeRegionSnip(
        bitmap: Bitmap,
        cropRect: Rect,
        language: SourceLanguage,
        preset: ReadingPreset,
        filterFurigana: Boolean
    ): List<MergedBubble> {
        val safeRect = Rect(
            cropRect.left.coerceIn(0, bitmap.width - 1),
            cropRect.top.coerceIn(0, bitmap.height - 1),
            cropRect.right.coerceIn(1, bitmap.width),
            cropRect.bottom.coerceIn(1, bitmap.height)
        )
        if (safeRect.width() < 16 || safeRect.height() < 16) return emptyList()

        val client = getRecognizer(language)
        val elements = recognizeCropUpscaled(client, bitmap, safeRect, language, upscaleFactor = 2.4f)
        if (elements.isEmpty()) return emptyList()

        // Offset elements back into full-bitmap coordinates
        val fullCoords = elements.map { el ->
            el.copy(
                left = el.left + safeRect.left,
                top = el.top + safeRect.top,
                right = el.right + safeRect.left,
                bottom = el.bottom + safeRect.top
            )
        }

        return MangaBubbleMerger.merge(
            rawElements = fullCoords,
            sourceLanguage = language,
            preset = preset,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            filterFurigana = filterFurigana,
            filterSfx = false,
            applyScreenMarginFilter = false
        ).map { b ->
            b.copy(text = MangaTextCleaner.cleanForTranslation(b.text, language))
        }
    }

    private suspend fun recognizeCropUpscaled(
        client: TextRecognizer,
        source: Bitmap,
        cropRect: Rect,
        language: SourceLanguage,
        upscaleFactor: Float
    ): List<OcrTextElement> {
        val cw = cropRect.width()
        val ch = cropRect.height()
        // Cap upscaled tile to 1400px so it stays super fast & low memory
        val maxDim = max(cw, ch)
        val effectiveScale = min(upscaleFactor, 1400f / maxDim.coerceAtLeast(1)).coerceAtLeast(1.25f)

        val dstW = (cw * effectiveScale).roundToInt().coerceAtLeast(32)
        val dstH = (ch * effectiveScale).roundToInt().coerceAtLeast(32)

        val boosted = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(boosted)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                // Mild ink-contrast stretch makes faint/small manga kanji much easier for ML Kit to read
                val contrast = 1.24f
                val translate = (-0.5f * contrast + 0.5f) * 255f
                colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, translate,
                            0f, contrast, 0f, 0f, translate,
                            0f, 0f, contrast, 0f, translate,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            canvas.drawBitmap(source, cropRect, Rect(0, 0, dstW, dstH), paint)

            val raw = runOnTile(client, boosted, offsetX = 0, offsetY = 0)
            // Scale coordinates back down into cropRect local coordinates
            raw.map { el ->
                OcrTextElement(
                    text = MangaTextCleaner.cleanForTranslation(el.text, language),
                    left = (el.left / effectiveScale).roundToInt().coerceIn(0, cw),
                    top = (el.top / effectiveScale).roundToInt().coerceIn(0, ch),
                    right = (el.right / effectiveScale).roundToInt().coerceIn(1, cw),
                    bottom = (el.bottom / effectiveScale).roundToInt().coerceIn(1, ch)
                )
            }
        } finally {
            boosted.recycle()
        }
    }

    private suspend fun runOnTile(
        client: TextRecognizer,
        tile: Bitmap,
        offsetX: Int,
        offsetY: Int
    ): List<OcrTextElement> {
        val inputImage = InputImage.fromBitmap(tile, 0)
        val result = client.process(inputImage).await()

        val elements = ArrayList<OcrTextElement>()
        for (block in result.textBlocks) {
            if (block.lines.isEmpty()) {
                val box = block.boundingBox ?: continue
                val text = block.text.trim()
                if (text.isNotEmpty()) {
                    elements.add(
                        OcrTextElement(
                            text = text,
                            left = box.left + offsetX,
                            top = box.top + offsetY,
                            right = box.right + offsetX,
                            bottom = box.bottom + offsetY
                        )
                    )
                }
            } else {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val text = line.text.trim()
                    if (text.isNotEmpty()) {
                        elements.add(
                            OcrTextElement(
                                text = text,
                                left = box.left + offsetX,
                                top = box.top + offsetY,
                                right = box.right + offsetX,
                                bottom = box.bottom + offsetY
                            )
                        )
                    }
                }
            }
        }
        return elements
    }

    private fun deduplicateOverlap(
        first: List<OcrTextElement>,
        second: List<OcrTextElement>
    ): List<OcrTextElement> {
        val merged = ArrayList<OcrTextElement>(first.size + second.size)
        merged.addAll(first)

        for (candidate in second) {
            var replaced = false
            var duplicate = false
            for (i in merged.indices) {
                val existing = merged[i]
                if (overlapRatio(existing, candidate) >= 0.45f) {
                    duplicate = true
                    if (candidate.text.length > existing.text.length) {
                        merged[i] = candidate
                        replaced = true
                    }
                    break
                }
            }
            if (!duplicate && !replaced) {
                merged.add(candidate)
            }
        }
        return merged
    }

    private fun overlapRatio(a: OcrTextElement, b: OcrTextElement): Float {
        val interW = max(0, min(a.right, b.right) - max(a.left, b.left))
        val interH = max(0, min(a.bottom, b.bottom) - max(a.top, b.top))
        if (interW == 0 || interH == 0) return 0f
        val interArea = interW.toFloat() * interH.toFloat()
        val minArea = min(a.width.toFloat() * a.height, b.width.toFloat() * b.height).coerceAtLeast(1f)
        return interArea / minArea
    }

    @Synchronized
    fun close() {
        recognizer?.close()
        recognizer = null
        activeLanguage = null
    }

    companion object {
        private const val MAX_SMALL_BUBBLE_REFINES = 6
    }
}
