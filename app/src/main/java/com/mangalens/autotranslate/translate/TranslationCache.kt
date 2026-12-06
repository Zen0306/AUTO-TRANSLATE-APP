package com.mangalens.autotranslate.translate

import java.io.File
import java.util.LinkedHashMap

/**
 * Lightweight thread-safe LRU cache with optional persistent disk backing.
 * Prevents redundant translation when flipping back a page, scrolling slightly,
 * or re-reading a chapter across sessions (0 ms lookup).
 */
class TranslationCache(
    private val maxEntries: Int = 1500,
    private val diskFile: File? = null
) {

    private val map = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > maxEntries
        }
    }

    @Volatile
    private var dirty = false

    init {
        loadFromDisk()
    }

    @Synchronized
    fun get(sourceCode: String, targetCode: String, engineId: String, text: String): String? {
        return map[cacheKey(sourceCode, targetCode, engineId, text)]
    }

    @Synchronized
    fun put(sourceCode: String, targetCode: String, engineId: String, text: String, translated: String) {
        map[cacheKey(sourceCode, targetCode, engineId, text)] = translated
        dirty = true
    }

    @Synchronized
    fun clear() {
        map.clear()
        dirty = true
        try {
            diskFile?.delete()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun size(): Int = map.size

    fun flushToDiskIfDirty() {
        val file = diskFile ?: return
        if (!dirty) return

        val snapshot: List<Pair<String, String>> = synchronized(this) {
            if (!dirty) return
            dirty = false
            map.entries.map { it.key to it.value }
        }

        try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                for ((k, v) in snapshot) {
                    writer.write(escape(k))
                    writer.write('\t'.code)
                    writer.write(escape(v))
                    writer.newLine()
                }
            }
            tmp.renameTo(file)
        } catch (_: Exception) {
        }
    }

    private fun loadFromDisk() {
        val file = diskFile ?: return
        if (!file.exists()) return
        try {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                synchronized(this) {
                    for (line in lines) {
                        val tab = line.indexOf('\t')
                        if (tab > 0 && tab < line.length - 1) {
                            val key = unescape(line.substring(0, tab))
                            val value = unescape(line.substring(tab + 1))
                            map[key] = value
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        fun normalize(text: String): String =
            text.trim().replace(Regex("\\s+"), " ")

        private fun cacheKey(sourceCode: String, targetCode: String, engineId: String, text: String): String =
            "$engineId|$sourceCode->$targetCode|${normalize(text)}"

        private fun escape(s: String): String =
            s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")

        private fun unescape(s: String): String =
            s.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
    }
}
