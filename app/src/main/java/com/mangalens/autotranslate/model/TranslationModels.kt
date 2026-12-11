package com.mangalens.autotranslate.model

import android.graphics.Rect

enum class SourceLanguage(
    val code: String,
    val displayName: String,
    val shortBadge: String,
    val defaultVerticalManga: Boolean
) {
    JAPANESE("ja", "Japanese (Manga)", "JP", true),
    KOREAN("ko", "Korean (Manhwa)", "KR", false),
    CHINESE("zh", "Chinese (Manhua)", "ZH", true),
    LATIN("en", "Latin / Other", "EN", false);

    companion object {
        fun fromCode(code: String?): SourceLanguage =
            entries.firstOrNull { it.code == code } ?: JAPANESE
    }
}

enum class TargetLanguage(
    val code: String,
    val displayName: String,
    val shortBadge: String
) {
    ENGLISH("en", "English", "EN"),
    SPANISH("es", "Spanish", "ES"),
    FRENCH("fr", "French", "FR"),
    GERMAN("de", "German", "DE"),
    PORTUGUESE("pt", "Portuguese", "PT"),
    INDONESIAN("id", "Indonesian", "ID"),
    VIETNAMESE("vi", "Vietnamese", "VI"),
    THAI("th", "Thai", "TH"),
    ARABIC("ar", "Arabic", "AR"),
    RUSSIAN("ru", "Russian", "RU");

    companion object {
        fun fromCode(code: String?): TargetLanguage =
            entries.firstOrNull { it.code == code } ?: ENGLISH
    }
}

enum class ReadingPreset(
    val id: String,
    val displayName: String,
    val description: String,
    val verticalTextPriority: Boolean,
    val rightToLeftOrder: Boolean
) {
    MANGA_CLASSIC(
        id = "manga_classic",
        displayName = "Manga (Vertical / RTL)",
        description = "Optimized for Japanese & Chinese vertical speech bubbles",
        verticalTextPriority = true,
        rightToLeftOrder = true
    ),
    WEBTOON_MANHWA(
        id = "webtoon_manhwa",
        displayName = "Webtoon / Manhwa (Scroll)",
        description = "Optimized for horizontal bubbles & fast vertical scrolling",
        verticalTextPriority = false,
        rightToLeftOrder = false
    ),
    GENERAL_SCREEN(
        id = "general_screen",
        displayName = "General Apps & Games",
        description = "Balanced grouping for menus, novels, and UI text",
        verticalTextPriority = false,
        rightToLeftOrder = false
    );

    companion object {
        fun fromId(id: String?): ReadingPreset =
            entries.firstOrNull { it.id == id } ?: MANGA_CLASSIC
    }
}

enum class TranslationEngineType(
    val id: String,
    val displayName: String,
    val summary: String,
    val requiresApiKey: Boolean = false,
    val supportsVision: Boolean = false
) {
    FREE_ONLINE_GOOGLE(
        id = "google_free",
        displayName = "Fast Online (Free, Best Default)",
        summary = "Accurate & natural manga translation, free with no API key (auto offline fallback)"
    ),
    ON_DEVICE_MLKIT(
        id = "mlkit",
        displayName = "On-Device Offline (ML Kit)",
        summary = "Works 100% offline with ~30 MB pack (faster, simpler translations)"
    ),
    GEMINI_API(
        id = "gemini",
        displayName = "Gemini Flash (Context-Aware Manga)",
        summary = "Best manga nuance, slang & tone using your Gemini API key (with offline fallback)",
        requiresApiKey = true,
        supportsVision = true
    ),
    OPENAI_COMPATIBLE(
        id = "openai",
        displayName = "OpenAI-Compatible API (OpenRouter / Groq / DeepSeek)",
        summary = "Works with OpenAI, OpenRouter, Groq, or DeepSeek using your API key",
        requiresApiKey = true,
        supportsVision = true
    ),
    LOCAL_OLLAMA(
        id = "ollama_local",
        displayName = "Local LLM LAN (Ollama / LM Studio / Sugoi)",
        summary = "100% private & free on your PC/LAN server — no API key needed",
        requiresApiKey = false,
        supportsVision = true
    ),
    DEEPL_API(
        id = "deepl",
        displayName = "DeepL / DeepLX LAN",
        summary = "High-precision literary translation (DeepL key or free local DeepLX LAN server)",
        requiresApiKey = true,
        supportsVision = false
    );

    companion object {
        fun fromId(id: String?): TranslationEngineType =
            entries.firstOrNull { it.id == id } ?: FREE_ONLINE_GOOGLE
    }
}

enum class SfxMode(
    val id: String,
    val displayName: String
) {
    DICTIONARY("dict", "SFX Dictionary (90+ JP/KR)"),
    SKIP("skip", "Skip SFX"),
    TRANSLATE("translate", "Translate All SFX");

    companion object {
        fun fromId(id: String?): SfxMode =
            entries.firstOrNull { it.id == id } ?: DICTIONARY
    }
}

enum class DialogueTonePreset(
    val id: String,
    val displayName: String,
    val promptRule: String
) {
    NATURAL("natural", "Natural Comic", "Use crisp, natural comic-book speech matching each character's mood."),
    SHONEN("shonen", "Shonen / Punchy", "Keep action dialogue energetic, punchy, and dramatic like battle shonen."),
    SLICE_OF_LIFE("slice", "Slice-of-Life", "Keep dialogue warm, casual, and conversational."),
    FORMAL("formal", "Historical / Formal", "Use elevated, period-appropriate formal phrasing when fitting."),
    WUXIA("wuxia", "Wuxia / Fantasy", "Use martial-arts / cultivation terminology cleanly (sects, qi, seniors).");

    companion object {
        fun fromId(id: String?): DialogueTonePreset =
            entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

enum class HonorificMode(
    val id: String,
    val displayName: String,
    val promptRule: String
) {
    KEEP("keep", "Keep (-san / -kun)", "Preserve Japanese honorifics (-san, -kun, -chan, -sama, -sensei, senpai)."),
    NATURALIZE("naturalize", "Drop / Natural", "Adapt or omit honorifics naturally for fluent target-language dialogue."),
    LITERAL("literal", "Literal", "Stay close to the original wording and nuance with minimal localization.");

    companion object {
        fun fromId(id: String?): HonorificMode =
            entries.firstOrNull { it.id == id } ?: KEEP
    }
}

enum class MangaFontStyle(
    val id: String,
    val displayName: String
) {
    COMIC_BALSAMIQ("balsamiq", "Balsamiq Comic (Manga Default)"),
    COMIC_NEUE("comic_neue", "Comic Neue (Classic Hand-Lettered)"),
    CLEAN_SANS("sans", "Clean Rounded Sans"),
    CUSTOM("custom", "Custom Imported Font (.ttf / .otf)");

    companion object {
        fun fromId(id: String?): MangaFontStyle =
            entries.firstOrNull { it.id == id } ?: COMIC_BALSAMIQ
    }
}

data class AppSettings(
    val sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE,
    val targetLanguage: TargetLanguage = TargetLanguage.ENGLISH,
    val readingPreset: ReadingPreset = ReadingPreset.MANGA_CLASSIC,
    val engineType: TranslationEngineType = TranslationEngineType.FREE_ONLINE_GOOGLE,
    val mangaFontStyle: MangaFontStyle = MangaFontStyle.COMIC_BALSAMIQ,
    val sfxMode: SfxMode = SfxMode.DICTIONARY,
    val tonePreset: DialogueTonePreset = DialogueTonePreset.NATURAL,
    val honorificMode: HonorificMode = HonorificMode.KEEP,
    val autoTranslateEnabled: Boolean = true,
    val scanIntervalMs: Long = 350L,
    val settleDelayMs: Long = 260L,
    val adaptiveBubbleColors: Boolean = true,
    val filterFurigana: Boolean = true,
    val filterSfx: Boolean = true,
    val smallTextBoost: Boolean = true,
    val allCapsMangaText: Boolean = false,
    val outlinedTextMode: Boolean = false,
    val visionMode: Boolean = false,
    val hybridVision: Boolean = true,
    val webpExport: Boolean = true,
    val overlayOpacityPercent: Int = 94,
    val fontScalePercent: Int = 100,
    val glossaryText: String = "",
    val mihonTreeUri: String = "",
    val apiKey: String = "",
    val apiBaseUrl: String = "",
    val apiModel: String = ""
)

/**
 * Pure geometry representation of an OCR text element (line or block) so clustering logic
 * can be unit-tested cleanly on the JVM without Android dependencies.
 */
data class OcrTextElement(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val isVertical: Boolean get() = height > width * 1.25f
}

/**
 * A merged speech bubble ready for translation and overlay rendering.
 */
data class MergedBubble(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isVerticalOrigin: Boolean,
    val isSfx: Boolean = false
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

/**
 * Final translated bubble item rendered by TranslationOverlayView or embedded in raw redraws.
 */
data class TranslatedOverlayItem(
    val id: String,
    val bounds: Rect,
    val originalText: String,
    val translatedText: String,
    val backgroundColor: Int,
    val textColor: Int,
    val isDarkBubble: Boolean,
    val isEnclosedBubble: Boolean = true,
    val isSfx: Boolean = false
)
