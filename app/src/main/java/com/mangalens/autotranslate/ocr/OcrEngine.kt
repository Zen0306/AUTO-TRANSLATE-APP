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

/**
 * Lightweight on-device OCR wrapper around ML Kit Text Recognition v2.
 * Keeps only ONE active recognizer in memory at a time to minimize RAM usage.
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
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val result = client.process(inputImage).await()

        val elements = ArrayList<OcrTextElement>()
        for (block in result.textBlocks) {
            if (block.lines.isEmpty()) {
                val box = block.boundingBox ?: continue
                elements.add(OcrTextElement(block.text, box.left, box.top, box.right, box.bottom))
            } else {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val text = line.text.trim()
                    if (text.isNotEmpty()) {
                        elements.add(OcrTextElement(text, box.left, box.top, box.right, box.bottom))
                    }
                }
            }
        }
        return elements
    }

    @Synchronized
    fun close() {
        recognizer?.close()
        recognizer = null
        activeLanguage = null
    }
}
