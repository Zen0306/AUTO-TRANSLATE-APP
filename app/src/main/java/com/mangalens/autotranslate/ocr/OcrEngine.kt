package com.mangalens.autotranslate.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.mangalens.autotranslate.model.OcrTextElement
import com.mangalens.autotranslate.model.SourceLanguage
import kotlinx.coroutines.tasks.await
import kotlin.math.max
import kotlin.math.min

/**
 * High-clarity on-device OCR wrapper around Google Play Services ML Kit Text Recognition v2.
 * Uses 2-tile overlapping scanning on tall phone pages & wide tablet spreads so ML Kit's
 * internal detector sees ~2x higher pixel density on small Japanese/Korean manga text.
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

        // Tall portrait phone/webtoon page -> split into 2 overlapping horizontal bands (top & bottom)
        if (h > w * 1.25f && h >= 1200) {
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

        // Wide landscape tablet double-page spread -> split into 2 overlapping vertical halves (left & right)
        if (w > h * 1.15f && w >= 1200) {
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

    /**
     * Merges elements from two overlapping tiles, keeping the longer/cleaner detection
     * when two boxes significantly overlap in the shared 10% seam.
     */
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
}
