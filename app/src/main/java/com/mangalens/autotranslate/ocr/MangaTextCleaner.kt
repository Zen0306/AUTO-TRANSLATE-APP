package com.mangalens.autotranslate.ocr

import com.mangalens.autotranslate.model.SourceLanguage

/**
 * Lightweight post-OCR cleanup tailored for manga typography (especially vertical Japanese).
 * Fixes common OCR misreads before translation so translations read smoothly and accurately.
 */
object MangaTextCleaner {

    // Vertical katakana elongated vowel mark "ー" is often misread by OCR as |, ｜, I, l, 1, or 丨
    private val KATAKANA_PROLONGED_MISREAD =
        Regex("([\\u30A1-\\u30FA])[|｜丨Il1]([\\u30A1-\\u30FAーっッ!?！？。、]|$)")

    private val CJK_SPACE_BETWEEN =
        Regex("([\\u3040-\\u30FF\\u4E00-\\u9FFF])\\s+([\\u3040-\\u30FF\\u4E00-\\u9FFF])")

    private val MULTI_DOT = Regex("[・。\\.]{3,}")

    fun cleanForTranslation(raw: String, sourceLanguage: SourceLanguage): String {
        var text = raw
            .replace('\u3000', ' ')
            .replace('\uFF5C', '|')
            .trim()

        if (text.isEmpty()) return text

        if (sourceLanguage == SourceLanguage.JAPANESE) {
            // Run twice to catch consecutive elongated vowels like ゴーゴー
            repeat(2) {
                text = KATAKANA_PROLONGED_MISREAD.replace(text) { m ->
                    "${m.groupValues[1]}ー${m.groupValues[2]}"
                }
            }
            // Strip spurious whitespace inserted between Japanese glyphs by vertical column joins
            repeat(2) {
                text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
            }
            text = MULTI_DOT.replace(text, "…")
        } else if (sourceLanguage == SourceLanguage.CHINESE) {
            repeat(2) {
                text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
            }
        } else {
            text = text.replace(Regex("\\s+"), " ")
        }

        return text.trim()
    }
}
