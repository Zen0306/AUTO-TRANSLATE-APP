package com.mangalens.autotranslate

import com.mangalens.autotranslate.model.OcrTextElement
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SfxMode
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.ocr.MangaBubbleMerger
import com.mangalens.autotranslate.ocr.SfxDictionary
import com.mangalens.autotranslate.translate.GlossaryProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SfxAndGlossaryTest {

    @Test
    fun `sfx dictionary resolves normalized Japanese and Korean manga SFX`() {
        assertEquals("RUMBLE", SfxDictionary.lookup("ゴゴゴゴ"))
        assertEquals("BOOM", SfxDictionary.lookup("ドォォォン！"))
        assertEquals("THUMP", SfxDictionary.lookup("ドキッ"))
        assertEquals("BA-DUMP", SfxDictionary.lookup("두근두근"))
        assertEquals("SLIP", SfxDictionary.lookup("스윽"))
        assertNull(SfxDictionary.lookup("お前は誰だ"))
    }

    @Test
    fun `bubble merger tags curated SFX in DICTIONARY mode and drops unknown oversized katakana`() {
        val elements = listOf(
            OcrTextElement("ゴゴゴ", left = 100, top = 120, right = 180, bottom = 320),
            OcrTextElement("ゾビャ", left = 100, top = 720, right = 180, bottom = 920),
            OcrTextElement("逃げるぞ", left = 600, top = 220, right = 636, bottom = 340)
        )

        val merged = MangaBubbleMerger.merge(
            rawElements = elements,
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1000,
            imageHeight = 1500,
            filterFurigana = true,
            filterSfx = false,
            applyScreenMarginFilter = false,
            sfxMode = SfxMode.DICTIONARY
        )

        assertEquals(2, merged.size)
        assertTrue(merged.first { it.text == "ゴゴゴ" }.isSfx)
        assertFalse(merged.first { it.text == "逃げるぞ" }.isSfx)
    }

    @Test
    fun `glossary expands pipe aliases and locks-restores sentinel tokens cleanly`() {
        val entries = GlossaryProcessor.parseEntries(
            glossaryText = "五条悟|五条先生|悟=Gojo\n領域展開=Domain Expansion",
            includeHonorificDefaults = true
        )

        assertTrue(entries.any { it.source == "五条悟" && it.target == "Gojo" })
        assertTrue(entries.any { it.source == "五条先生" && it.target == "Gojo" })
        assertTrue(entries.any { it.source == "お兄ちゃん" && it.target == "Onii-chan" })

        val locked = GlossaryProcessor.lockTerms(listOf("五条先生の領域展開だ！"), entries)
        assertFalse(locked.texts.single().contains("五条先生"))
        assertFalse(locked.texts.single().contains("領域展開"))

        val gojoId = locked.tokens.entries.first { it.value == "Gojo" }.key
        val domainId = locked.tokens.entries.first { it.value == "Domain Expansion" }.key

        val restored = GlossaryProcessor.restoreTerms(
            listOf("It's zxq $gojoId k's Zxq${domainId}k !"),
            locked,
            entries
        )
        assertEquals(listOf("It's Gojo's Domain Expansion!"), restored)
    }

    @Test
    fun `glossary JSON backup round-trips cleanly`() {
        val src = "五条悟|五条先生=Gojo\n先輩=Senpai"
        val json = GlossaryProcessor.exportBackupJson(src)
        assertEquals(src, GlossaryProcessor.importBackupJson(json))
    }
}
