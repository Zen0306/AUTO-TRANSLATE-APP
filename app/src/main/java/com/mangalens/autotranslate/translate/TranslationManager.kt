package com.mangalens.autotranslate.translate

import android.graphics.Bitmap
import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.model.HonorificMode
import com.mangalens.autotranslate.model.SfxMode
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import com.mangalens.autotranslate.ocr.MangaTextCleaner
import com.mangalens.autotranslate.ocr.SfxDictionary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque

/**
 * Coordinates disk-backed LRU caching, 0ms SFX Dictionary resolution, sentinel-locked Glossaries
 * for Free Online & ML Kit, Selective Hybrid Vision AI, rolling chapter context, and offline fallback.
 */
class TranslationManager(
    cacheFile: File? = null,
    private val cache: TranslationCache = TranslationCache(maxEntries = 1500, diskFile = cacheFile),
    private val freeOnlineTranslator: FreeOnlineTranslator = FreeOnlineTranslator(),
    private val mlKitTranslator: MlKitOnDeviceTranslator = MlKitOnDeviceTranslator(),
    private val apiTranslator: ApiTranslator = ApiTranslator()
) {

    private val chapterContext = ArrayDeque<String>(MAX_CONTEXT_LINES)
    private var contextLangPair: Pair<String, String>? = null

    suspend fun warmUpOfflineModel(source: SourceLanguage, target: TargetLanguage) {
        mlKitTranslator.ensureModelReady(source, target)
    }

    /**
     * Translates all bubbles on the current page.
     * - Resolves known JP/KR SFX instantaneously via SfxDictionary when enabled
     * - Locks glossary terms with sentinel tokens for Free Online & Offline ML Kit
     * - Invokes [onCachedPartial] immediately on partial cache hits so scrolling stays crisp
     */
    suspend fun translateAll(
        texts: List<String>,
        settings: AppSettings,
        onCachedPartial: (suspend (List<String?>) -> Unit)? = null,
        pageBitmap: Bitmap? = null
    ): List<String> {
        if (texts.isEmpty()) return emptyList()

        val src = settings.sourceLanguage.code
        val dst = settings.targetLanguage.code
        val engineId = buildEngineCacheTag(settings)

        // Reset rolling chapter context if user switched language pair
        synchronized(chapterContext) {
            val pair = src to dst
            if (contextLangPair != pair) {
                chapterContext.clear()
                contextLangPair = pair
            }
        }

        val glossaryEntries = GlossaryProcessor.parseEntries(
            glossaryText = settings.glossaryText,
            includeHonorificDefaults = settings.honorificMode == HonorificMode.KEEP &&
                settings.sourceLanguage == SourceLanguage.JAPANESE
        )

        val results = arrayOfNulls<String>(texts.size)
        val uniqueMisses = LinkedHashMap<String, MutableList<Int>>()
        var instantHits = 0

        for (i in texts.indices) {
            // 0ms SFX dictionary resolution in DICTIONARY mode (for English target)
            if (settings.sfxMode == SfxMode.DICTIONARY && settings.targetLanguage == TargetLanguage.ENGLISH) {
                val sfxHit = SfxDictionary.lookup(texts[i])
                if (sfxHit != null) {
                    results[i] = sfxHit
                    instantHits++
                    continue
                }
            }

            val cached = cache.get(src, dst, engineId, texts[i])
            if (cached != null) {
                results[i] = cached
                instantHits++
            } else {
                val normalized = TranslationCache.normalize(texts[i])
                uniqueMisses.getOrPut(normalized) { mutableListOf() }.add(i)
            }
        }

        // Progressive render: show cached/SFX bubbles instantly while translating misses
        if (instantHits > 0 && uniqueMisses.isNotEmpty() && onCachedPartial != null) {
            onCachedPartial(results.toList())
        }

        if (uniqueMisses.isNotEmpty()) {
            val missTexts = uniqueMisses.values.map { indices -> texts[indices.first()] }
            val recentContext = synchronized(chapterContext) { chapterContext.toList() }

            val translatedMisses = when (settings.engineType) {
                TranslationEngineType.FREE_ONLINE_GOOGLE -> {
                    translateWithGlossaryLock(missTexts, glossaryEntries) { lockedTexts ->
                        try {
                            freeOnlineTranslator.translateBatch(lockedTexts, settings.sourceLanguage, settings.targetLanguage)
                        } catch (_: Exception) {
                            mlKitTranslator.translateBatch(lockedTexts, settings.sourceLanguage, settings.targetLanguage)
                        }
                    }
                }
                TranslationEngineType.ON_DEVICE_MLKIT -> {
                    translateWithGlossaryLock(missTexts, glossaryEntries) { lockedTexts ->
                        mlKitTranslator.translateBatch(lockedTexts, settings.sourceLanguage, settings.targetLanguage)
                    }
                }
                else -> {
                    try {
                        apiTranslator.translateBatch(
                            texts = missTexts,
                            settings = settings,
                            recentContext = recentContext,
                            pageBitmap = pageBitmap
                        )
                    } catch (_: Exception) {
                        translateWithGlossaryLock(missTexts, glossaryEntries) { lockedTexts ->
                            try {
                                freeOnlineTranslator.translateBatch(lockedTexts, settings.sourceLanguage, settings.targetLanguage)
                            } catch (_: Exception) {
                                mlKitTranslator.translateBatch(lockedTexts, settings.sourceLanguage, settings.targetLanguage)
                            }
                        }
                    }
                }
            }

            var k = 0
            for (indices in uniqueMisses.values) {
                val origSample = texts[indices.first()]
                val rawTranslated = translatedMisses.getOrElse(k) { origSample }
                val translated = MangaTextCleaner.polishTranslatedDialogue(rawTranslated, settings.targetLanguage)
                for (idx in indices) {
                    results[idx] = translated
                }
                cache.put(src, dst, engineId, origSample, translated)
                k++
            }

            withContext(Dispatchers.IO) {
                cache.flushToDiskIfDirty()
            }
        }

        val finalResults = results.mapIndexed { idx, value -> value ?: texts[idx] }

        synchronized(chapterContext) {
            for (line in finalResults) {
                if (line.length >= 2) {
                    if (chapterContext.size >= MAX_CONTEXT_LINES) {
                        chapterContext.removeFirst()
                    }
                    chapterContext.addLast(line.take(80))
                }
            }
        }

        return finalResults
    }

    private suspend fun translateWithGlossaryLock(
        texts: List<String>,
        entries: List<GlossaryProcessor.Entry>,
        translator: suspend (List<String>) -> List<String>
    ): List<String> {
        if (entries.isEmpty()) return translator(texts)
        val locked = GlossaryProcessor.lockTerms(texts, entries)
        val raw = translator(locked.texts)
        return GlossaryProcessor.restoreTerms(raw, locked, entries)
    }

    private fun buildEngineCacheTag(settings: AppSettings): String {
        val gHash = settings.glossaryText.trim().hashCode()
        val mHash = settings.apiModel.trim().hashCode()
        return "${settings.engineType.id}_${settings.tonePreset.id}_${settings.honorificMode.id}_${gHash}_$mHash"
    }

    fun clearContext() {
        synchronized(chapterContext) { chapterContext.clear() }
    }

    fun clearCache() {
        cache.clear()
        clearContext()
    }

    fun close() {
        cache.flushToDiskIfDirty()
        mlKitTranslator.close()
    }

    companion object {
        private const val MAX_CONTEXT_LINES = 8
    }
}
