package com.mangalens.autotranslate.translate

import android.graphics.Bitmap
import android.util.Base64
import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.model.HonorificMode
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-dependency HTTP batch translator supporting:
 * - Gemini Flash (text + Vision AI, thinkingBudget=0 for low latency)
 * - OpenAI-Compatible APIs (OpenAI, OpenRouter, Groq, DeepSeek — text + Vision AI)
 * - Local LLM LAN servers (Ollama, LM Studio, Sugoi / Kotoba OpenAI-compat — zero API key!)
 * - DeepL API & self-hosted DeepLX LAN (zero API key on custom LAN endpoint!)
 * - Dialogue tone presets, honorific modes, rolling chapter context & pipe-alias glossaries
 */
class ApiTranslator {

    suspend fun translateBatch(
        texts: List<String>,
        settings: AppSettings,
        recentContext: List<String> = emptyList(),
        pageBitmap: Bitmap? = null
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()

        val apiKey = settings.apiKey.trim()
        val isLocalDeepLx = settings.engineType == TranslationEngineType.DEEPL_API &&
            settings.apiBaseUrl.isNotBlank() &&
            apiKey.isEmpty()

        if (settings.engineType.requiresApiKey && !isLocalDeepLx) {
            require(apiKey.isNotEmpty()) { "API key is required for ${settings.engineType.displayName}" }
        }

        val useVision = pageBitmap != null &&
            settings.visionMode &&
            settings.engineType.supportsVision &&
            shouldTriggerVision(texts, settings)

        if (useVision && pageBitmap != null) {
            try {
                val visionResult = when (settings.engineType) {
                    TranslationEngineType.GEMINI_API ->
                        translateWithGeminiVision(pageBitmap, texts, settings, apiKey, recentContext)
                    TranslationEngineType.OPENAI_COMPATIBLE,
                    TranslationEngineType.LOCAL_OLLAMA ->
                        translateWithOpenAiVision(pageBitmap, texts, settings, apiKey, recentContext)
                    else -> null
                }
                if (visionResult != null) return@withContext visionResult
            } catch (_: Exception) {
                // Fall back seamlessly to fast text-only LLM batch
            }
        }

        when (settings.engineType) {
            TranslationEngineType.GEMINI_API ->
                translateWithGemini(texts, settings, apiKey, recentContext)
            TranslationEngineType.OPENAI_COMPATIBLE,
            TranslationEngineType.LOCAL_OLLAMA ->
                translateWithOpenAi(texts, settings, apiKey, recentContext)
            TranslationEngineType.DEEPL_API ->
                translateWithDeepL(texts, settings, apiKey)
            TranslationEngineType.ON_DEVICE_MLKIT,
            TranslationEngineType.FREE_ONLINE_GOOGLE -> texts
        }
    }

    /**
     * Selective Hybrid Vision trigger: when hybridVision=true, only sends the page image
     * when OCR contains likely garble/mixed noise or ambiguous short bursts, saving ~55% quota.
     */
    fun shouldTriggerVision(texts: List<String>, settings: AppSettings): Boolean {
        if (!settings.hybridVision) return true
        return texts.any { isLikelyGarbledOcr(it, settings.sourceLanguage) }
    }

    private fun isLikelyGarbledOcr(text: String, sourceLang: SourceLanguage): Boolean {
        val compact = text.replace(Regex("\\s+"), "")
        if (compact.length <= 1) return false
        var expected = 0
        var noise = 0
        for (ch in compact) {
            val code = ch.code
            val ok = when (sourceLang) {
                SourceLanguage.JAPANESE -> code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || ch == 'ー'
                SourceLanguage.KOREAN -> code in 0xAC00..0xD7AF || code in 0x3130..0x318F
                SourceLanguage.CHINESE -> code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
                SourceLanguage.LATIN -> ch.isLetter()
            }
            when {
                ok -> expected++
                ch.isDigit() || ch in "!?！？….,、。「」『』()（）~〜ー-'" -> {}
                else -> noise++
            }
        }
        val n = compact.length
        if (expected == 0) return true
        if (noise >= 2 && noise.toFloat() / n >= 0.35f) return true
        if (n >= 4 && expected.toFloat() / n < 0.38f) return true
        return false
    }

    private fun translateWithGemini(
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val model = settings.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val prompt = buildCompactMangaPrompt(texts, settings, recentContext, visionHint = false)

        val genConfig = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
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
        val contentText = extractGeminiText(responseBody)
        return parseJsonArrayResponse(contentText, texts)
    }

    private fun translateWithGeminiVision(
        bitmap: Bitmap,
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val model = settings.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val prompt = buildCompactMangaPrompt(texts, settings, recentContext, visionHint = true)
        val jpegB64 = encodePageToJpegBase64(bitmap)

        val genConfig = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
            if (model.contains("2.5")) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }

        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", jpegB64)
                )
            )
            .put(JSONObject().put("text", prompt))

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", genConfig)
        }

        val responseBody = postJson(endpoint, payload.toString(), emptyMap(), readTimeoutMs = 20000)
        val contentText = extractGeminiText(responseBody)
        return parseJsonArrayResponse(contentText, texts)
    }

    private fun extractGeminiText(responseBody: String): String {
        val root = JSONObject(responseBody)
        return root
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }

    private fun translateWithOpenAi(
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val isLocal = settings.engineType == TranslationEngineType.LOCAL_OLLAMA
        val baseUrl = settings.apiBaseUrl.trim()
            .ifEmpty { if (isLocal) "http://192.168.1.100:11434/v1" else "https://api.openai.com/v1" }
            .trimEnd('/')
        val model = settings.apiModel.trim()
            .ifEmpty { if (isLocal) "qwen2.5:7b-instruct" else "gpt-4o-mini" }
        val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"

        val prompt = buildCompactMangaPrompt(texts, settings, recentContext, visionHint = false)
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

        val headers = if (apiKey.isNotEmpty()) mapOf("Authorization" to "Bearer $apiKey") else emptyMap()
        val responseBody = postJson(endpoint, payload.toString(), headers, readTimeoutMs = if (isLocal) 25000 else 12000)
        val contentText = JSONObject(responseBody)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")

        return parseJsonArrayResponse(contentText, texts)
    }

    private fun translateWithOpenAiVision(
        bitmap: Bitmap,
        texts: List<String>,
        settings: AppSettings,
        apiKey: String,
        recentContext: List<String>
    ): List<String> {
        val isLocal = settings.engineType == TranslationEngineType.LOCAL_OLLAMA
        val baseUrl = settings.apiBaseUrl.trim()
            .ifEmpty { if (isLocal) "http://192.168.1.100:11434/v1" else "https://api.openai.com/v1" }
            .trimEnd('/')
        val model = settings.apiModel.trim()
            .ifEmpty { if (isLocal) "qwen2.5vl:7b" else "gpt-4o-mini" }
        val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"

        val prompt = buildCompactMangaPrompt(texts, settings, recentContext, visionHint = true)
        val jpegB64 = encodePageToJpegBase64(bitmap)

        val userContent = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegB64"))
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
                            .put("content", "Expert manga translator with page vision. Output ONLY a JSON string array of exact same length.")
                    )
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
        }

        val headers = if (apiKey.isNotEmpty()) mapOf("Authorization" to "Bearer $apiKey") else emptyMap()
        val responseBody = postJson(endpoint, payload.toString(), headers, readTimeoutMs = 25000)
        val contentText = JSONObject(responseBody)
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
        val customBase = settings.apiBaseUrl.trim()
        val isDeepLx = customBase.isNotEmpty() && apiKey.isEmpty()

        if (isDeepLx) {
            // Self-hosted DeepLX LAN endpoint (e.g. http://192.168.1.100:1188/translate)
            val endpoint = if (customBase.endsWith("/translate")) customBase else "${customBase.trimEnd('/')}/translate"
            val sep = "\n§§§\n"
            val payload = JSONObject().apply {
                put("text", texts.joinToString(sep))
                put("target_lang", settings.targetLanguage.code.uppercase())
                if (settings.sourceLanguage != SourceLanguage.LATIN) {
                    put("source_lang", settings.sourceLanguage.code.uppercase())
                }
            }
            val responseBody = postJson(endpoint, payload.toString(), emptyMap(), readTimeoutMs = 15000)
            val data = JSONObject(responseBody).optString("data", "")
            val split = data.split(Regex("\\s*§§§\\s*"))
            return if (split.size == texts.size) {
                split.mapIndexed { idx, s -> s.trim().ifEmpty { texts[idx] } }
            } else {
                // Fallback per-line DeepLX call if batch separator was altered
                texts.map { line ->
                    val singlePayload = JSONObject().apply {
                        put("text", line)
                        put("target_lang", settings.targetLanguage.code.uppercase())
                        if (settings.sourceLanguage != SourceLanguage.LATIN) {
                            put("source_lang", settings.sourceLanguage.code.uppercase())
                        }
                    }
                    val resp = postJson(endpoint, singlePayload.toString(), emptyMap(), readTimeoutMs = 12000)
                    JSONObject(resp).optString("data", line).trim().ifEmpty { line }
                }
            }
        }

        val isFreeKey = apiKey.endsWith(":fx")
        val endpoint = customBase.ifEmpty {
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

    private fun buildCompactMangaPrompt(
        texts: List<String>,
        settings: AppSettings,
        recentContext: List<String>,
        visionHint: Boolean
    ): String {
        val sb = StringBuilder(384)
        sb.append("Translate manga bubbles from ").append(settings.sourceLanguage.displayName)
            .append(" to concise, natural ").append(settings.targetLanguage.displayName)
            .append(". ").append(settings.tonePreset.promptRule)
            .append(' ').append(settings.honorificMode.promptRule)
        if (visionHint) {
            sb.append(" Use the attached manga page image to fix any OCR typos or garbled characters and match character mood.")
        }
        sb.append(" Return ONLY a JSON array of ").append(texts.size).append(" strings.\n")

        val entries = GlossaryProcessor.parseEntries(
            glossaryText = settings.glossaryText,
            includeHonorificDefaults = settings.honorificMode == HonorificMode.KEEP &&
                settings.sourceLanguage == SourceLanguage.JAPANESE
        )
        val formattedGlossary = GlossaryProcessor.formatForPrompt(entries)
        if (formattedGlossary.isNotEmpty()) {
            sb.append("Glossary: ").append(formattedGlossary).append('\n')
        }
        if (recentContext.isNotEmpty()) {
            sb.append("Prev lines: ").append(recentContext.joinToString(" | ").take(360)).append('\n')
        }
        sb.append("Input: ").append(JSONArray(texts).toString())
        return sb.toString()
    }

    private fun encodePageToJpegBase64(bitmap: Bitmap): String {
        val longest = max(bitmap.width, bitmap.height)
        val scaled = if (longest > 1024) {
            val ratio = 1024f / longest
            Bitmap.createScaledBitmap(
                bitmap,
                max(1, (bitmap.width * ratio).toInt()),
                max(1, (bitmap.height * ratio).toInt()),
                true
            )
        } else {
            bitmap
        }
        val baos = ByteArrayOutputStream(32 * 1024)
        scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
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
        headers: Map<String, String>,
        readTimeoutMs: Int = 12000
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = min(8000, readTimeoutMs)
            readTimeout = readTimeoutMs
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
