package com.mangalens.autotranslate.prefs

import android.content.Context
import android.content.SharedPreferences
import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.model.DialogueTonePreset
import com.mangalens.autotranslate.model.HonorificMode
import com.mangalens.autotranslate.model.MangaFontStyle
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SfxMode
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = loadSettings()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun current(): AppSettings = _settings.value

    fun update(transform: (AppSettings) -> AppSettings) {
        val updated = transform(_settings.value)
        saveSettings(updated)
        _settings.value = updated
    }

    private fun loadSettings(): AppSettings = AppSettings(
        sourceLanguage = SourceLanguage.fromCode(prefs.getString(KEY_SOURCE_LANG, SourceLanguage.JAPANESE.code)),
        targetLanguage = TargetLanguage.fromCode(prefs.getString(KEY_TARGET_LANG, TargetLanguage.ENGLISH.code)),
        readingPreset = ReadingPreset.fromId(prefs.getString(KEY_PRESET, ReadingPreset.MANGA_CLASSIC.id)),
        engineType = TranslationEngineType.fromId(prefs.getString(KEY_ENGINE, TranslationEngineType.FREE_ONLINE_GOOGLE.id)),
        mangaFontStyle = MangaFontStyle.fromId(prefs.getString(KEY_FONT_STYLE, MangaFontStyle.COMIC_BALSAMIQ.id)),
        sfxMode = SfxMode.fromId(prefs.getString(KEY_SFX_MODE, SfxMode.DICTIONARY.id)),
        tonePreset = DialogueTonePreset.fromId(prefs.getString(KEY_TONE_PRESET, DialogueTonePreset.NATURAL.id)),
        honorificMode = HonorificMode.fromId(prefs.getString(KEY_HONORIFIC_MODE, HonorificMode.KEEP.id)),
        autoTranslateEnabled = prefs.getBoolean(KEY_AUTO_ENABLED, true),
        scanIntervalMs = prefs.getLong(KEY_SCAN_INTERVAL, 350L),
        settleDelayMs = prefs.getLong(KEY_SETTLE_DELAY, 260L),
        adaptiveBubbleColors = prefs.getBoolean(KEY_ADAPTIVE_COLORS, true),
        filterFurigana = prefs.getBoolean(KEY_FILTER_FURIGANA, true),
        filterSfx = prefs.getBoolean(KEY_FILTER_SFX, true),
        smallTextBoost = prefs.getBoolean(KEY_SMALL_TEXT_BOOST, true),
        allCapsMangaText = prefs.getBoolean(KEY_ALL_CAPS, false),
        outlinedTextMode = prefs.getBoolean(KEY_OUTLINED_MODE, false),
        visionMode = prefs.getBoolean(KEY_VISION_MODE, false),
        hybridVision = prefs.getBoolean(KEY_HYBRID_VISION, true),
        webpExport = prefs.getBoolean(KEY_WEBP_EXPORT, true),
        overlayOpacityPercent = prefs.getInt(KEY_OPACITY, 94),
        fontScalePercent = prefs.getInt(KEY_FONT_SCALE, 100),
        glossaryText = prefs.getString(KEY_GLOSSARY, "") ?: "",
        mihonTreeUri = prefs.getString(KEY_MIHON_TREE_URI, "") ?: "",
        apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
        apiBaseUrl = prefs.getString(KEY_API_BASE_URL, "") ?: "",
        apiModel = prefs.getString(KEY_API_MODEL, "") ?: ""
    )

    private fun saveSettings(s: AppSettings) {
        prefs.edit()
            .putString(KEY_SOURCE_LANG, s.sourceLanguage.code)
            .putString(KEY_TARGET_LANG, s.targetLanguage.code)
            .putString(KEY_PRESET, s.readingPreset.id)
            .putString(KEY_ENGINE, s.engineType.id)
            .putString(KEY_FONT_STYLE, s.mangaFontStyle.id)
            .putString(KEY_SFX_MODE, s.sfxMode.id)
            .putString(KEY_TONE_PRESET, s.tonePreset.id)
            .putString(KEY_HONORIFIC_MODE, s.honorificMode.id)
            .putBoolean(KEY_AUTO_ENABLED, s.autoTranslateEnabled)
            .putLong(KEY_SCAN_INTERVAL, s.scanIntervalMs)
            .putLong(KEY_SETTLE_DELAY, s.settleDelayMs)
            .putBoolean(KEY_ADAPTIVE_COLORS, s.adaptiveBubbleColors)
            .putBoolean(KEY_FILTER_FURIGANA, s.filterFurigana)
            .putBoolean(KEY_FILTER_SFX, s.filterSfx)
            .putBoolean(KEY_SMALL_TEXT_BOOST, s.smallTextBoost)
            .putBoolean(KEY_ALL_CAPS, s.allCapsMangaText)
            .putBoolean(KEY_OUTLINED_MODE, s.outlinedTextMode)
            .putBoolean(KEY_VISION_MODE, s.visionMode)
            .putBoolean(KEY_HYBRID_VISION, s.hybridVision)
            .putBoolean(KEY_WEBP_EXPORT, s.webpExport)
            .putInt(KEY_OPACITY, s.overlayOpacityPercent)
            .putInt(KEY_FONT_SCALE, s.fontScalePercent)
            .putString(KEY_GLOSSARY, s.glossaryText)
            .putString(KEY_MIHON_TREE_URI, s.mihonTreeUri)
            .putString(KEY_API_KEY, s.apiKey)
            .putString(KEY_API_BASE_URL, s.apiBaseUrl)
            .putString(KEY_API_MODEL, s.apiModel)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "mangalens_prefs"
        private const val KEY_SOURCE_LANG = "source_lang"
        private const val KEY_TARGET_LANG = "target_lang"
        private const val KEY_PRESET = "reading_preset"
        private const val KEY_ENGINE = "translation_engine"
        private const val KEY_FONT_STYLE = "manga_font_style"
        private const val KEY_SFX_MODE = "sfx_mode"
        private const val KEY_TONE_PRESET = "tone_preset"
        private const val KEY_HONORIFIC_MODE = "honorific_mode"
        private const val KEY_AUTO_ENABLED = "auto_translate_enabled"
        private const val KEY_SCAN_INTERVAL = "scan_interval_ms"
        private const val KEY_SETTLE_DELAY = "settle_delay_ms"
        private const val KEY_ADAPTIVE_COLORS = "adaptive_bubble_colors"
        private const val KEY_FILTER_FURIGANA = "filter_furigana"
        private const val KEY_FILTER_SFX = "filter_sfx"
        private const val KEY_SMALL_TEXT_BOOST = "small_text_boost"
        private const val KEY_ALL_CAPS = "all_caps_manga"
        private const val KEY_OUTLINED_MODE = "outlined_text_mode"
        private const val KEY_VISION_MODE = "vision_mode"
        private const val KEY_HYBRID_VISION = "hybrid_vision"
        private const val KEY_WEBP_EXPORT = "webp_export"
        private const val KEY_OPACITY = "overlay_opacity"
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_GLOSSARY = "glossary_text"
        private const val KEY_MIHON_TREE_URI = "mihon_tree_uri"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_API_BASE_URL = "api_base_url"
        private const val KEY_API_MODEL = "api_model"
    }
}
