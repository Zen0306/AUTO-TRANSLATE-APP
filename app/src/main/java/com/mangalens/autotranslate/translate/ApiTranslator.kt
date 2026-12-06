package com.mangalens.autotranslate.translate

import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.model.TranslationEngineType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Zero-dependency HTTP batch translator for optional high-accuracy manga translation
 * (Gemini Flash, OpenAI-compatible endpoints, or DeepL).
 * - Batches all bubbles on a page into ONE keep-alive request
 * - Includes rolling chapter context & optional glossary for consistent names & pronouns
 * - Disables reasoning overhead on Gemini 2.5 Flash (thinkingBudget=0) for ultra-low latency
 */
class ApiTranslator {

    suspend fun translateBatch(
        texts: List<String>,
        settings: AppSettings,
        recentContext: List<String> = emptyList()
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val apiKey = settings.apiKey.trim()
        require(apiKey.isNotEmpty()) { "API key is required for ${settings.engineType.displayName}" }

        when (settings.engineType) {
            TranslationEngineType.GEMINI_API -> translateWithGemini(texts, settings, apiKey, recentContext)
            TranslationEngineType.OPENAI_COMPATIBLE -> translateWithOpenAi(texts, settings, apiKey, recentContext)
            TranslationEngineType.DEEPL_API -> translateWithDeepL(texts, settings, apiKey)
            TranslationEngineType.ON_DEVICE_MLKIT,
            TranslationEngineType.FREE_ONLINE_GOOGLE -> texts
        }
    }

    private fun translateWithGemini(
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val model = settings.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

        val prompt = buildCompactMangaPrompt(
            texts = texts,
            sourceLang = settings.sourceLanguage.displayName,
            targetLang = settings.targetLanguage.displayName,
            recentContext = recentContext,
            glossary = settings.glossaryText
        )

        val genConfig = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
            // Keep Gemini 2.5 Flash blazingly fast for live manga reading by disabling thinking tokens
            if (model.contains("2.5")) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            put("generationConfig", genConfig)
        }

        val responseBody = postJson(endpoint, payload.toString(), emptyMap())
        val root = JSONObject(responseBody)
        val contentText = root
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        return parseJsonArrayResponse(contentText, texts)
    }

    private fun translateWithOpenAi(
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val baseUrl = settings.apiBaseUrl.trim()
            .ifEmpty { "https://api.openai.com/v1" }
            .trimEnd('/')
        val model = settings.apiModel.trim().ifEmpty { "gpt-4o-mini" }
        val endpoint = "$baseUrl/chat/completions"

        val prompt = buildCompactMangaPrompt(
            texts = texts,
            sourceLang = settings.sourceLanguage.displayName,
            targetLang = settings.targetLanguage.displayName,
            recentContext = recentContext,
            glossary = settings.glossaryText
        )

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.15)
            put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", "Expert manga translator. Output ONLY a JSON string array of exact same length.")
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", prompt)
                    )
            )
        }

        val responseBody = postJson(
            urlString = endpoint,
            jsonBody = payload.toString(),
            headers = mapOf("Authorization" to "Bearer $apiKey")
        )
        val root = JSONObject(responseBody)
        val contentText = root
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")

        return parseJsonArrayResponse(contentText, texts)
    }

    private fun translateWithDeepL(
        texts: List<String>,
        settings: AppSettings,
        apiKey: String
    ): List<String> {
        val isFreeKey = apiKey.endsWith(":fx")
        val endpoint = settings.apiBaseUrl.trim().ifEmpty {
            if (isFreeKey) "https://api-free.deepl.com/v2/translate"
            else "https://api.deepl.com/v2/translate"
        }

        val payload = JSONObject().apply {
            put("text", JSONArray(texts))
            put("target_lang", settings.targetLanguage.code.uppercase())
            if (settings.sourceLanguage.code != "en") {
                put("source_lang", settings.sourceLanguage.code.uppercase())
            }
        }

        val responseBody = postJson(
            urlString = endpoint,
            jsonBody = payload.toString(),
            headers = mapOf("Authorization" to "DeepL-Auth-Key $apiKey")
        )
        val root = JSONObject(responseBody)
        val translations = root.getJSONArray("translations")
        return List(texts.size) { i ->
            if (i < translations.length()) {
                translations.getJSONObject(i).optString("text", texts[i])
            } else {
                texts[i]
            }
        }
    }

    /**
     * Compact prompt keeps token count minimal (faster response) while giving the model
     * recent chapter dialogue and user glossary for accurate character names & pronouns.
     */
    private fun buildCompactMangaPrompt(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
        recentContext: List<String>,
        glossary: String
    ): String {
        val sb = StringBuilder(256)
        sb.append("Translate manga bubbles from ").append(sourceLang)
            .append(" to concise, natural ").append(targetLang)
            .append(". Return ONLY a JSON array of ").append(texts.size).append(" strings.\n")

        val cleanGlossary = glossary.trim()
        if (cleanGlossary.isNotEmpty()) {
            sb.append("Glossary: ").append(cleanGlossary.take(300)).append('\n')
        }
        if (recentContext.isNotEmpty()) {
            sb.append("Prev lines: ").append(recentContext.joinToString(" | ").take(360)).append('\n')
        }
        sb.append("Input: ").append(JSONArray(texts).toString())
        return sb.toString()
    }

    private fun parseJsonArrayResponse(raw: String, fallback: List<String>): List<String> {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('[')
        val end = trimmed.lastIndexOf(']')
        if (start == -1 || end <= start) return fallback

        val arr = JSONArray(trimmed.substring(start, end + 1))
        return List(fallback.size) { i ->
            if (i < arr.length()) arr.optString(i, fallback[i]).ifBlank { fallback[i] }
            else fallback[i]
        }
    }

    private fun postJson(
        urlString: String,
        jsonBody: String,
        headers: Map<String, String>
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = 10000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Connection", "keep-alive")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: ${body.take(240)}")
            }
            body
        } finally {
            conn.disconnect()
        }
    }
}
