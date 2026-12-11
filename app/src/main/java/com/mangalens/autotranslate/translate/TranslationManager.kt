package com.mangalens.autotranslate.translate

import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque

/**
 * Coordinates disk-backed LRU caching, per-page deduplication, progressive partial rendering,
 * rolling chapter context for LLM accuracy, and automatic offline fallback.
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
     * If some bubbles are already cached (e.g. while scrolling a webtoon), invokes [onCachedPartial]
     * immediately so cached bubbles render in 0ms while cache misses translate.
     */
    suspend fun translateAll(
        texts: List<String>,
        settings: AppSettings,
        onCachedPartial: (suspend (List<String?>) -> Unit)? = null
    ): List<String> {
        if (texts.isEmpty()) return emptyList()

        val src = settings.sourceLanguage.code
        val dst = settings.targetLanguage.code
        val engineId = settings.engineType.id

        // Reset rolling chapter context if user switched language pair
        synchronized(chapterContext) {
            val pair = src to dst
            if (contextLangPair != pair) {
                chapterContext.clear()
                contextLangPair = pair
            }
        }

        val results = arrayOfNulls<String>(texts.size)
        // Deduplicate identical cache-miss texts on the same page
        val uniqueMisses = LinkedHashMap<String, MutableList<Int>>()
        var cacheHits = 0

        for (i in texts.indices) {
            val cached = cache.get(src, dst, engineId, texts[i])
            if (cached != null) {
                results[i] = cached
                cacheHits++
            } else {
                val normalized = TranslationCache.normalize(texts[i])
                uniqueMisses.getOrPut(normalized) { mutableListOf() }.add(i)
            }
        }

        // Progressive render: show cached bubbles instantly while translating new ones
        if (cacheHits > 0 && uniqueMisses.isNotEmpty() && onCachedPartial != null) {
            onCachedPartial(results.toList())
        }

        if (uniqueMisses.isNotEmpty()) {
            val missTexts = uniqueMisses.values.map { indices -> texts[indices.first()] }
            val recentContext = synchronized(chapterContext) { chapterContext.toList() }

            val translatedMisses = when (settings.engineType) {
                TranslationEngineType.FREE_ONLINE_GOOGLE -> {
                    try {
                        freeOnlineTranslator.translateBatch(missTexts, settings.sourceLanguage, settings.targetLanguage)
                    } catch (_: Exception) {
                        mlKitTranslator.translateBatch(missTexts, settings.sourceLanguage, settings.targetLanguage)
                    }
                }
                TranslationEngineType.ON_DEVICE_MLKIT -> {
                    mlKitTranslator.translateBatch(missTexts, settings.sourceLanguage, settings.targetLanguage)
                }
                else -> {
                    try {
                        apiTranslator.translateBatch(missTexts, settings, recentContext)
                    } catch (_: Exception) {
                        try {
                            freeOnlineTranslator.translateBatch(missTexts, settings.sourceLanguage, settings.targetLanguage)
                        } catch (_: Exception) {
                            mlKitTranslator.translateBatch(missTexts, settings.sourceLanguage, settings.targetLanguage)
                        }
                    }
                }
            }

            var k = 0
            for (indices in uniqueMisses.values) {
                val origSample = texts[indices.first()]
                val rawTranslated = translatedMisses.getOrElse(k) { origSample }
                val translated = com.mangalens.autotranslate.ocr.MangaTextCleaner
                    .polishTranslatedDialogue(rawTranslated, settings.targetLanguage)
                for (idx in indices) {
                    results[idx] = translated
                }
                cache.put(src, dst, engineId, origSample, translated)
                k++
            }

            // Persist newly learned translations to disk asynchronously
            withContext(Dispatchers.IO) {
                cache.flushToDiskIfDirty()
            }
        }

        val finalResults = results.mapIndexed { idx, value -> value ?: texts[idx] }

        // Update rolling chapter context with the latest page's dialogue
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
