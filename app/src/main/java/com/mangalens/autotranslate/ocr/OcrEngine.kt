package com.mangalens.autotranslate.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-clarity on-device OCR wrapper around Google Play Services ML Kit Text Recognition v2.
 * Features:
 * - Fast (<0.5ms) blank/spacer strip skip
 * - Parallel tiled overlapping scanning on ultra-tall phones, webtoon strips & tablet spreads
 * - Stage-2 2x upscaled local-contrast + screentone smoothing + automatic dark-bubble inversion
 * - Dedicated 2.4x region-snip OCR for tiny footnotes & corner captions
 */
class OcrEngine {

    private var activeLanguage: SourceLanguage? = null
    private var recognizer: TextRecognizer? = null
    private val tileSemaphore = Semaphore(2)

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
        if (isBlankOrSpacerPage(bitmap)) return emptyList()
        val client = getRecognizer(language)
        val w = bitmap.width
        val h = bitmap.height

        val tileSpecs: List<Rect> = when {
            h > w * 1.85f && h >= 1600 -> listOf(
                Rect(0, 0, w, (h * 0.38f).toInt().coerceAtLeast(32)),
                Rect(0, (h * 0.31f).toInt(), w, (h * 0.69f).toInt()),
                Rect(0, (h * 0.62f).toInt(), w, h)
            )
            h > w * 1.2f && h >= 1000 -> listOf(
                Rect(0, 0, w, (h * 0.55f).toInt()),
                Rect(0, (h * 0.45f).toInt(), w, h)
            )
            w > h * 1.15f && w >= 1100 -> listOf(
                Rect(0, 0, (w * 0.55f).toInt(), h),
                Rect((w * 0.45f).toInt(), 0, w, h)
            )
            else -> return runOnTile(client, bitmap, offsetX = 0, offsetY = 0)
        }

        val perTile = coroutineScope {
            tileSpecs.map { spec ->
                async(Dispatchers.Default) {
                    tileSemaphore.withPermit {
                        val tw = spec.width().coerceAtLeast(32)
                        val th = spec.height().coerceAtLeast(32)
                        val tile = Bitmap.createBitmap(bitmap, spec.left, spec.top, tw, th)
                        try {
                            runOnTile(client, tile, offsetX = spec.left, offsetY = spec.top)
                        } finally {
                            tile.recycle()
                        }
                    }
                }
            }.awaitAll()
        }

        var combined = emptyList<OcrTextElement>()
        for (els in perTile) {
            combined = if (combined.isEmpty()) els else deduplicateOverlap(combined, els)
        }
        return combined
    }

    /**
     * Stage-2 small-text & dark-bubble boost:
     * Re-scans tiny/narrow bubbles AND dark-background bubbles at any size with 2x upscaling,
     * local contrast stretching, screentone smoothing, and luminance inversion for white-on-black ink.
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

        val candidates = ArrayList<Int>()
        for (i in bubbles.indices) {
            val bubble = bubbles[i]
            val minDim = min(bubble.width, bubble.height)
            val isSmall = minDim < 96 || bubble.width < 72 || bubble.height < 72
            val isDark = sampleBubbleBgLuma(bitmap, bubble) < 115
            if (isSmall || isDark) {
                candidates.add(i)
                if (candidates.size >= MAX_SMALL_BUBBLE_REFINES) break
            }
        }
        if (candidates.isEmpty()) return bubbles

        val refinedMap = coroutineScope {
            candidates.map { idx ->
                async(Dispatchers.Default) {
                    tileSemaphore.withPermit {
                        idx to refineSingleBubble(client, bitmap, bubbles[idx], language, preset, filterFurigana)
                    }
                }
            }.awaitAll().toMap()
        }

        return bubbles.mapIndexed { idx, bubble -> refinedMap[idx] ?: bubble }
    }

    private suspend fun refineSingleBubble(
        client: TextRecognizer,
        bitmap: Bitmap,
        bubble: MergedBubble,
        language: SourceLanguage,
        preset: ReadingPreset,
        filterFurigana: Boolean
    ): MergedBubble {
        val minDim = min(bubble.width, bubble.height)
        val pad = max(14, (minDim * 0.28f).toInt())
        val cropRect = Rect(
            (bubble.left - pad).coerceIn(0, bitmap.width - 1),
            (bubble.top - pad).coerceIn(0, bitmap.height - 1),
            (bubble.right + pad).coerceIn(1, bitmap.width),
            (bubble.bottom + pad).coerceIn(1, bitmap.height)
        )
        if (cropRect.width() < 12 || cropRect.height() < 12) return bubble

        val elements = recognizeCropUpscaled(client, bitmap, cropRect, language, upscaleFactor = 2.0f)
        if (elements.isEmpty()) return bubble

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

        return if (cleanedBest.isNotEmpty() && cleanedBest.length >= cleanedOrig.length) {
            bubble.copy(text = cleanedBest)
        } else {
            bubble.copy(text = cleanedOrig)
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
        val maxDim = max(cw, ch)
        val effectiveScale = min(upscaleFactor, 1400f / maxDim.coerceAtLeast(1)).coerceAtLeast(1.25f)

        val dstW = (cw * effectiveScale).roundToInt().coerceAtLeast(32)
        val dstH = (ch * effectiveScale).roundToInt().coerceAtLeast(32)

        val boosted = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(boosted)
            canvas.drawBitmap(source, cropRect, Rect(0, 0, dstW, dstH), Paint(Paint.FILTER_BITMAP_FLAG))
            enhanceCropForOcr(boosted)

            val raw = runOnTile(client, boosted, offsetX = 0, offsetY = 0)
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

    private fun isBlankOrSpacerPage(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 24 || h < 24) return true
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        var minL = 255
        var maxL = 0
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val c = bitmap.getPixel(x, y)
                val lum = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
                if (lum < minL) minL = lum
                if (lum > maxL) maxL = lum
                if (maxL - minL >= 32) return false
                x += stepX
            }
            y += stepY
        }
        return (maxL - minL) < 24
    }

    private fun sampleBubbleBgLuma(bitmap: Bitmap, b: MergedBubble): Int {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val stepX = max(1, b.width / 4)
        val stepY = max(1, b.height / 4)
        var sum = 0
        var cnt = 0
        fun sample(x: Int, y: Int) {
            val c = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            sum += (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            cnt++
        }
        for (i in 0..4) {
            sample(b.left + i * stepX, b.top - 2)
            sample(b.left + i * stepX, b.bottom + 2)
            sample(b.left - 2, b.top + i * stepY)
            sample(b.right + 2, b.top + i * stepY)
        }
        return if (cnt > 0) sum / cnt else 255
    }

    /**
     * Stretches local luminance (4th..94th percentile), flattens noisy halftone screentones,
     * and automatically inverts white-on-black dark manga bubbles to black-on-white for crisp ML Kit OCR.
     */
    private fun enhanceCropForOcr(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (total < 64 || total > 2_000_000) return

        val pixels = IntArray(total)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val hist = IntArray(256)
        val lumas = IntArray(total)
        var highFreqTransitions = 0
        for (i in 0 until total) {
            val c = pixels[i]
            val y = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            lumas[i] = y
            hist[y]++
            if (i > 0 && abs(y - lumas[i - 1]) in 26..130) {
                highFreqTransitions++
            }
        }

        val lowTarget = (total * 0.04f).toInt()
        val medianTarget = total / 2
        val highTarget = (total * 0.94f).toInt()
        var acc = 0
        var pLow = 0
        var pMedian = 128
        var pHigh = 255
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= lowTarget) {
                pLow = v
                break
            }
        }
        acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= medianTarget) {
                pMedian = v
                break
            }
        }
        acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= highTarget) {
                pHigh = v
                break
            }
        }

        val span = (pHigh - pLow).coerceAtLeast(36)
        val shouldInvert = pMedian < 108
        val isNoisyScreentone = highFreqTransitions > total * 0.16f

        if (isNoisyScreentone && w >= 5 && h >= 5) {
            val smoothed = IntArray(total)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    smoothed[idx] = (
                        lumas[idx] * 4 +
                            lumas[idx - 1] + lumas[idx + 1] +
                            lumas[idx - w] + lumas[idx + w]
                        ) shr 3
                }
            }
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    lumas[row + x] = smoothed[row + x]
                }
            }
        }

        val invSpan = 255f / span
        for (i in 0 until total) {
            var v = ((lumas[i] - pLow) * invSpan).toInt().coerceIn(0, 255)
            if (shouldInvert) v = 255 - v
            if (v > 218) v = 255
            else if (v < 46) v = 0
            pixels[i] = Color.rgb(v, v, v)
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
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
        private const val MAX_SMALL_BUBBLE_REFINES = 10
    }
}
