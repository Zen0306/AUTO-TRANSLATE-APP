package com.mangalens.autotranslate

import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.ocr.MangaTextCleaner
import com.mangalens.autotranslate.raw.RawChapterProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTextCleanerAndRawTest {

    @Test
    fun fixesVerticalKatakanaElongatedVowelMisreads() {
        assertEquals("スーパーパワー", MangaTextCleaner.cleanForTranslation("ス|パ|パワ|", SourceLanguage.JAPANESE))
        assertEquals("オーバー！", MangaTextCleaner.cleanForTranslation("オIバ1！", SourceLanguage.JAPANESE))
    }

    @Test
    fun stripsBubbleBorderBarsAndNormalizesVerticalEllipsis() {
        assertEquals("えーっ…", MangaTextCleaner.cleanForTranslation("え|っ︙", SourceLanguage.JAPANESE))
        assertEquals("お前は誰だ", MangaTextCleaner.cleanForTranslation("|お前 は 誰だ｜", SourceLanguage.JAPANESE))
    }

    @Test
    fun polishesTranslatedComicDialogue() {
        assertEquals(
            "Wait… what?!",
            MangaTextCleaner.polishTranslatedDialogue("\"wait ... what ? !\"", TargetLanguage.ENGLISH)
        )
    }

    @Test
    fun removesSpuriousSpacesBetweenJapaneseCharacters() {
        assertEquals("俺は負けない", MangaTextCleaner.cleanForTranslation("俺は 負け ない", SourceLanguage.JAPANESE))
    }

    @Test
    fun preservesSpacesInKoreanManhwa() {
        assertEquals("오늘 밤 끝내자", MangaTextCleaner.cleanForTranslation("오늘  밤   끝내자", SourceLanguage.KOREAN))
    }

    @Test
    fun naturalSortOrdersMangaPagesCorrectly() {
        val pages = listOf("page_10.png", "page_2.png", "page_1.png", "page_12.png", "page_3.png")
        val sorted = pages.sortedWith { a, b -> RawChapterProcessor.naturalCompare(a, b) }
        assertEquals(listOf("page_1.png", "page_2.png", "page_3.png", "page_10.png", "page_12.png"), sorted)
        assertTrue(RawChapterProcessor.naturalCompare("ch1_p2.jpg", "ch1_p10.jpg") < 0)
    }
}
