package com.mangalens.autotranslate.translate

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/**
 * Fast, offline, on-device translator powered by Google ML Kit.
 * Keeps only one active language pair in memory to stay lightweight.
 */
class MlKitOnDeviceTranslator {

    private val mutex = Mutex()
    private var activePair: Pair<String, String>? = null
    private var translator: Translator? = null
    private var modelReadyForPair: Pair<String, String>? = null

    suspend fun ensureModelReady(
        source: SourceLanguage,
        target: TargetLanguage,
        requireWifi: Boolean = false
    ) {
        val srcCode = toMlKitCode(source.code)
        val dstCode = toMlKitCode(target.code)
        if (srcCode == dstCode) return

        mutex.withLock {
            val pair = srcCode to dstCode
            val client = getOrCreateClientLocked(srcCode, dstCode)
            if (modelReadyForPair != pair) {
                val conditions = DownloadConditions.Builder().apply {
                    if (requireWifi) requireWifi()
                }.build()
                client.downloadModelIfNeeded(conditions).await()
                modelReadyForPair = pair
            }
        }
    }

    suspend fun translateBatch(
        texts: List<String>,
        source: SourceLanguage,
        target: TargetLanguage
    ): List<String> {
        if (texts.isEmpty()) return emptyList()
        val srcCode = toMlKitCode(source.code)
        val dstCode = toMlKitCode(target.code)
        if (srcCode == dstCode) return texts

        ensureModelReady(source, target)
        val client = mutex.withLock { getOrCreateClientLocked(srcCode, dstCode) }

        return coroutineScope {
            texts.map { item ->
                async {
                    try {
                        client.translate(item).await()
                    } catch (_: Exception) {
                        item
                    }
                }
            }.awaitAll()
        }
    }

    fun close() {
        translator?.close()
        translator = null
        activePair = null
        modelReadyForPair = null
    }

    private fun getOrCreateClientLocked(srcCode: String, dstCode: String): Translator {
        val pair = srcCode to dstCode
        if (activePair == pair && translator != null) {
            return translator!!
        }
        translator?.close()
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(srcCode)
            .setTargetLanguage(dstCode)
            .build()
        val client = Translation.getClient(options)
        activePair = pair
        translator = client
        return client
    }

    private fun toMlKitCode(code: String): String = when (code) {
        "ja" -> TranslateLanguage.JAPANESE
        "ko" -> TranslateLanguage.KOREAN
        "zh" -> TranslateLanguage.CHINESE
        "en" -> TranslateLanguage.ENGLISH
        "es" -> TranslateLanguage.SPANISH
        "fr" -> TranslateLanguage.FRENCH
        "de" -> TranslateLanguage.GERMAN
        "pt" -> TranslateLanguage.PORTUGUESE
        "id" -> TranslateLanguage.INDONESIAN
        "vi" -> TranslateLanguage.VIETNAMESE
        "th" -> TranslateLanguage.THAI
        "ar" -> TranslateLanguage.ARABIC
        "ru" -> TranslateLanguage.RUSSIAN
        else -> TranslateLanguage.ENGLISH
    }
}
