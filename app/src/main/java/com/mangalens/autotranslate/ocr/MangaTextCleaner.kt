package com.mangalens.autotranslate.ocr

import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage

/**
 * Post-OCR cleanup and comic dialogue polisher tailored for manga typography
 * (vertical Japanese/Chinese, Korean manhwa, and English/Latin typesetting).
 */
object MangaTextCleaner {

    // Vertical katakana elongated vowel mark "ー" is often misread by OCR as |, ｜, I, l, 1, or 丨
    private val KATAKANA_PROLONGED_MISREAD =
        Regex("([\\u30A1-\\u30FA])[|｜丨Il1]([\\u30A1-\\u30FAーっッ!?！？。、…]|$)")

    private val HIRAGANA_PROLONGED_MISREAD =
        Regex("([\\u3041-\\u3096])[|｜丨Il1]([\\u3041-\\u3096ーっッ!?！？。、…])")

    private val LEADING_BORDER_BARS = Regex("^[|｜丨]+")
    private val TRAILING_BORDER_BARS = Regex("[|｜丨]+$")

    private val CJK_SPACE_BETWEEN =
        Regex("([\\u3040-\\u30FF\\u4E00-\\u9FFF])\\s+([\\u3040-\\u30FF\\u4E00-\\u9FFF])")

    private val MULTI_DOT = Regex("[・。\\.]{3,}")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+([,.!?;:…])")
    private val MULTI_ELLIPSIS = Regex("\\.{3,}")
    private val SPACE_BETWEEN_BANG_QUEST = Regex("([!?])\\s+([!?])")
    private val MULTI_SPACE = Regex("\\s{2,}")

    fun cleanForTranslation(raw: String, sourceLanguage: SourceLanguage): String {
        var text = raw
            .replace('\u3000', ' ')
            .replace('\uFF5C', '|')
            .replace('\uFE19', '…')
            .replace('\u22EE', '…')
            .trim()

        if (text.isEmpty()) return text

        if (sourceLanguage == SourceLanguage.JAPANESE) {
            text = LEADING_BORDER_BARS.replace(text, "").trim()
            repeat(2) {
                text = KATAKANA_PROLONGED_MISREAD.replace(text) { m ->
                    "${m.groupValues[1]}ー${m.groupValues[2]}"
                }
                text = HIRAGANA_PROLONGED_MISREAD.replace(text) { m ->
                    "${m.groupValues[1]}ー${m.groupValues[2]}"
                }
            }
            text = TRAILING_BORDER_BARS.replace(text, "").trim()
            // Strip spurious whitespace inserted between Japanese glyphs by vertical column joins
            repeat(2) {
                text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
            }
            text = MULTI_DOT.replace(text, "…")
        } else if (sourceLanguage == SourceLanguage.CHINESE) {
            text = LEADING_BORDER_BARS.replace(text, "")
            text = TRAILING_BORDER_BARS.replace(text, "").trim()
            repeat(2) {
                text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
            }
        } else {
            text = text.replace(Regex("\\s+"), " ")
        }

        return text.trim()
    }

    /**
     * Polishes machine-translated manga dialogue into crisp comic-book text.
     */
    fun polishTranslatedDialogue(raw: String, targetLanguage: TargetLanguage): String {
        var s = raw
            .replace("「", "\"")
            .replace("」", "\"")
            .replace("『", "\"")
            .replace("』", "\"")
            .replace("！", "!")
            .replace("？", "?")
            .replace("，", ", ")
            .replace("。", ".")
            .trim()
        if (s.isEmpty()) return s

        // Strip wrapping outer quotes added by MT on standalone speech bubbles
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"') && s.count { it == '"' } == 2) {
            s = s.substring(1, s.length - 1).trim()
        }

        s = MULTI_ELLIPSIS.replace(s, "…")
        s = SPACE_BEFORE_PUNCT.replace(s, "$1")
        repeat(2) {
            s = SPACE_BETWEEN_BANG_QUEST.replace(s, "$1$2")
        }
        s = MULTI_SPACE.replace(s, " ").trim()

        if (targetLanguage == TargetLanguage.ENGLISH && s.isNotEmpty() && s[0].isLowerCase()) {
            s = s[0].uppercaseChar() + s.substring(1)
        }
        return s
    }
}
