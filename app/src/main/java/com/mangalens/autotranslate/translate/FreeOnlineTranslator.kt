package com.mangalens.autotranslate.translate

import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Fast, free, zero-API-key online translator using the public Google Translate GTX endpoint.
 * Produces significantly more natural Japanese/Korean/Chinese manga translations than
 * tiny offline NMT models, while batching an entire page into ONE ~180ms HTTP request.
 */
class FreeOnlineTranslator {

    suspend fun translateBatch(
        texts: List<String>,
        source: SourceLanguage,
        target: TargetLanguage
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val sl = if (source == SourceLanguage.LATIN) "auto" else source.code
        val tl = target.code
        if (sl == tl) return@withContext texts

        if (texts.size == 1) {
            return@withContext listOf(translateSingle(texts[0], sl, tl))
        }

        // Batch all bubbles into ONE request separated by a rare delimiter
        val joined = texts.joinToString(BATCH_DELIMITER)
        val rawTranslated = translateSingle(joined, sl, tl)
        val parts = rawTranslated.split(SPLIT_REGEX).map { it.trim() }

        if (parts.size == texts.size && parts.none { it.isEmpty() }) {
            return@withContext parts
        }

        // Safe parallel fallback if a delimiter was altered by translation
        coroutineScope {
            texts.map { item ->
                async(Dispatchers.IO) {
                    translateSingle(item, sl, tl)
                }
            }.awaitAll()
        }
    }

    private fun translateSingle(text: String, sl: String, tl: String): String {
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t")
        val body = "q=" + URLEncoder.encode(text, "UTF-8")

        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Connection", "keep-alive")
        }

        val response = try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val root = JSONArray(response)
        val sentences = root.getJSONArray(0)
        val sb = StringBuilder(text.length * 2)
        for (i in 0 until sentences.length()) {
            val segment = sentences.optJSONArray(i) ?: continue
            val piece = segment.optString(0, "")
            if (piece.isNotEmpty() && piece != "null") {
                sb.append(piece)
            }
        }
        return sb.toString().trim().ifEmpty { text }
    }

    companion object {
        private const val BATCH_DELIMITER = "\n@@99@@\n"
        private val SPLIT_REGEX = Regex("\\s*@@\\s*99\\s*@@\\s*")
    }
}
