package com.mangalens.autotranslate.translate

import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Resilient 3-tier zero-API-key online translator:
 * 1. translate.googleapis.com (GTX batch)
 * 2. clients5.google.com (Chrome dictionary endpoint)
 * 3. lingva.ml (public open-source mirror fallback)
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
            return@withContext listOf(translateSingleResilient(texts[0], sl, tl))
        }

        // Batch all bubbles into ONE request separated by a rare delimiter
        val joined = texts.joinToString(BATCH_DELIMITER)
        val rawTranslated = runCatching { translateSingleResilient(joined, sl, tl) }.getOrNull()
        val parts = rawTranslated?.split(SPLIT_REGEX)?.map { it.trim() }

        if (parts != null && parts.size == texts.size && parts.none { it.isEmpty() }) {
            return@withContext parts
        }

        // Safe parallel fallback if a delimiter was altered by translation
        coroutineScope {
            texts.map { item ->
                async(Dispatchers.IO) {
                    translateSingleResilient(item, sl, tl)
                }
            }.awaitAll()
        }
    }

    private fun translateSingleResilient(text: String, sl: String, tl: String): String {
        runCatching { return translateGoogleGtx(text, sl, tl) }
        runCatching { return translateGoogleClients5(text, sl, tl) }
        return translateLingva(text, sl, tl)
    }

    private fun translateGoogleGtx(text: String, sl: String, tl: String): String {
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

    private fun translateGoogleClients5(text: String, sl: String, tl: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl&q=$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val response = try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val root = JSONArray(response)
        val first = root.opt(0)
        val result = when (first) {
            is JSONArray -> first.optString(0, "")
            is String -> first
            else -> ""
        }
        return result.trim().ifEmpty { throw IllegalStateException("Empty clients5 response") }
    }

    private fun translateLingva(text: String, sl: String, tl: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val url = URL("https://lingva.ml/api/v1/$sl/$tl/$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val response = try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val translated = JSONObject(response).optString("translation", "").trim()
        return translated.ifEmpty { throw IllegalStateException("Empty lingva response") }
    }

    companion object {
        private const val BATCH_DELIMITER = "\n@@99@@\n"
        private val SPLIT_REGEX = Regex("\\s*@@\\s*99\\s*@@\\s*")
    }
}
