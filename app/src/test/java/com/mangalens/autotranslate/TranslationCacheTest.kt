package com.mangalens.autotranslate

import com.mangalens.autotranslate.translate.TranslationCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranslationCacheTest {

    @Test
    fun normalizesWhitespaceAndIsolatesLanguagePairs() {
        val cache = TranslationCache(maxEntries = 10)
        cache.put("ja", "en", "mlkit", "  行くぞ  ", "Let's go")

        assertEquals("Let's go", cache.get("ja", "en", "mlkit", "行くぞ"))
        assertNull(cache.get("ja", "es", "mlkit", "行くぞ"))
        assertNull(cache.get("ja", "en", "gemini", "行くぞ"))
    }

    @Test
    fun evictsLeastRecentlyUsedEntries() {
        val cache = TranslationCache(maxEntries = 2)
        cache.put("ja", "en", "mlkit", "one", "1")
        cache.put("ja", "en", "mlkit", "two", "2")
        // Touch "one" so "two" becomes LRU
        assertEquals("1", cache.get("ja", "en", "mlkit", "one"))
        cache.put("ja", "en", "mlkit", "three", "3")

        assertEquals("1", cache.get("ja", "en", "mlkit", "one"))
        assertNull(cache.get("ja", "en", "mlkit", "two"))
        assertEquals("3", cache.get("ja", "en", "mlkit", "three"))
    }

    @Test
    fun persistsAndReloadsCacheFromDisk() {
        val tmpFile = java.io.File.createTempFile("mangalens_cache_test", ".tsv")
        try {
            val writerCache = TranslationCache(maxEntries = 50, diskFile = tmpFile)
            writerCache.put("ja", "en", "gemini", "行くぞ！", "Let's go!")
            writerCache.flushToDiskIfDirty()

            val readerCache = TranslationCache(maxEntries = 50, diskFile = tmpFile)
            assertEquals("Let's go!", readerCache.get("ja", "en", "gemini", "行くぞ！"))
        } finally {
            tmpFile.delete()
        }
    }
}
