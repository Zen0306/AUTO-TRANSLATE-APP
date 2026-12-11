package com.mangalens.autotranslate.translate

/**
 * Pure-Kotlin glossary parser, pipe-alias expander, sentinel token locker (for Free Online &
 * ML Kit engines), and JSON backup exporter/importer.
 */
object GlossaryProcessor {

    data class Entry(
        val source: String,
        val target: String
    )

    data class LockedBatch(
        val texts: List<String>,
        val tokens: Map<Int, String>
    )

    private val JAPANESE_HONORIFIC_DEFAULTS = listOf(
        Entry("お兄ちゃん", "Onii-chan"),
        Entry("お姉ちゃん", "Onee-chan"),
        Entry("お兄さん", "Onii-san"),
        Entry("お姉さん", "Onee-san"),
        Entry("先輩", "Senpai"),
        Entry("後輩", "Kouhai"),
        Entry("先生", "Sensei"),
        Entry("師匠", "Shishou"),
        Entry("様", "-sama"),
    )

    private val TOKEN_RESTORE_REGEX = Regex("(?i)\\b?z\\s*x\\s*q\\s*(\\d+)\\s*k\\b?")
    private val PUNCT_SPACE_FIX = Regex("\\s+([,.!?;:'\"])")
    private val JSON_STRING_FIELD_REGEX = Regex("\"([^\"]+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /**
     * Parses glossary text supporting newline/comma/semicolon separators, `=` / `:` / `->`
     * delimiters, and pipe-separated aliases (`五条悟|五条先生|悟=Gojo`).
     * Sorted longest-source-first to avoid partial substring collisions.
     */
    fun parseEntries(
        glossaryText: String,
        includeHonorificDefaults: Boolean = false
    ): List<Entry> {
        val map = LinkedHashMap<String, String>()

        if (includeHonorificDefaults) {
            for (h in JAPANESE_HONORIFIC_DEFAULTS) {
                map[h.source] = h.target
            }
        }

        val items = glossaryText.split('\n', ',', ';')
        for (raw in items) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val sep = when {
                line.contains("->") -> "->"
                line.contains("=") -> "="
                line.contains(":") -> ":"
                else -> continue
            }
            val idx = line.indexOf(sep)
            if (idx <= 0) continue
            val lhs = line.substring(0, idx).trim()
            val target = line.substring(idx + sep.length).trim()
            if (lhs.isEmpty() || target.isEmpty()) continue

            for (alias in lhs.split('|')) {
                val src = alias.trim()
                if (src.isNotEmpty()) {
                    map[src] = target
                }
            }
        }

        return map.entries
            .map { Entry(it.key, it.value) }
            .sortedByDescending { it.source.length }
    }

    /**
     * Replaces glossary terms with MT-safe ASCII sentinel tokens (`ZXQ0K`, `ZXQ1K`, ...)
     * before sending text to Free Online or Offline ML Kit engines.
     */
    fun lockTerms(texts: List<String>, entries: List<Entry>): LockedBatch {
        if (entries.isEmpty() || texts.isEmpty()) {
            return LockedBatch(texts, emptyMap())
        }
        val tokens = LinkedHashMap<Int, String>()
        val targetToId = HashMap<String, Int>()
        var nextId = 0

        val locked = texts.map { orig ->
            var cur = orig
            for (e in entries) {
                if (cur.contains(e.source)) {
                    val id = targetToId.getOrPut(e.target) {
                        val assigned = nextId++
                        tokens[assigned] = e.target
                        assigned
                    }
                    cur = cur.replace(e.source, " ZXQ${id}K ")
                }
            }
            cur.replace(Regex("\\s{2,}"), " ").trim()
        }
        return LockedBatch(locked, tokens)
    }

    /**
     * Restores locked sentinel tokens back to target glossary terms, tolerating lowercasing,
     * injected spaces, or stray untranslated source terms.
     */
    fun restoreTerms(
        translated: List<String>,
        locked: LockedBatch,
        entries: List<Entry>
    ): List<String> {
        if (locked.tokens.isEmpty() && entries.isEmpty()) return translated
        return translated.map { line ->
            var cur = if (locked.tokens.isNotEmpty()) {
                TOKEN_RESTORE_REGEX.replace(line) { m ->
                    val id = m.groupValues[1].toIntOrNull()
                    locked.tokens[id] ?: m.value
                }
            } else {
                line
            }
            // Fallback replacement in case raw source leaked untouched
            for (e in entries) {
                if (cur.contains(e.source)) {
                    cur = cur.replace(e.source, e.target)
                }
            }
            cur = PUNCT_SPACE_FIX.replace(cur, "$1")
            cur.replace(Regex("\\s{2,}"), " ").trim()
        }
    }

    fun formatForPrompt(entries: List<Entry>, maxChars: Int = 520): String {
        if (entries.isEmpty()) return ""
        val sb = StringBuilder()
        for (e in entries) {
            val pair = "${e.source}=${e.target}"
            if (sb.length + pair.length + 2 > maxChars) break
            if (sb.isNotEmpty()) sb.append(", ")
            sb.append(pair)
        }
        return sb.toString()
    }

    fun exportBackupJson(glossaryText: String): String {
        val escaped = escapeJsonString(glossaryText.trim())
        return "{\n  \"version\": 1,\n  \"glossary\": \"$escaped\"\n}"
    }

    fun importBackupJson(rawJson: String): String? {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null

        val fields = LinkedHashMap<String, String>()
        for (match in JSON_STRING_FIELD_REGEX.findAll(trimmed)) {
            val key = unescapeJsonString(match.groupValues[1])
            val value = unescapeJsonString(match.groupValues[2])
            fields[key] = value
        }

        fields["glossary"]?.let { return it }

        // Also accept Mihon Lens glossary backup JSON (globalGlossary + mangaGlossaries entries)
        if (fields.containsKey("globalGlossary") || trimmed.contains("\"mangaGlossaries\"")) {
            val lines = ArrayList<String>()
            fields["globalGlossary"]?.trim()?.takeIf { it.isNotEmpty() }?.let { lines.add(it) }
            for ((k, v) in fields) {
                if (k != "globalGlossary" && k != "version" && v.isNotBlank()) {
                    lines.add(v.trim())
                }
            }
            return lines.joinToString("\n")
        }
        return null
    }

    private fun escapeJsonString(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun unescapeJsonString(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    '\\' -> { append('\\'); i += 2 }
                    '"' -> { append('"'); i += 2 }
                    'n' -> { append('\n'); i += 2 }
                    'r' -> { append('\r'); i += 2 }
                    't' -> { append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                append(code.toChar())
                                i += 6
                            } else {
                                append(ch); i++
                            }
                        } else {
                            append(ch); i++
                        }
                    }
                    else -> { append(next); i += 2 }
                }
            } else {
                append(ch)
                i++
            }
        }
    }
}
