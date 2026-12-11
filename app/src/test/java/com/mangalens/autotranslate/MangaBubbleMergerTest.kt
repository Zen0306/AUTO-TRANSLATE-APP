package com.mangalens.autotranslate

import com.mangalens.autotranslate.model.OcrTextElement
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.ocr.MangaBubbleMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaBubbleMergerTest {

    @Test
    fun mergesVerticalJapaneseColumnsRightToLeft() {
        // Two adjacent vertical columns inside one manga speech bubble
        val rightColumn = OcrTextElement("俺は", left = 720, top = 200, right = 760, bottom = 340)
        val leftColumn = OcrTextElement("負けない", left = 670, top = 210, right = 710, bottom = 360)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(leftColumn, rightColumn),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920
        )

        assertEquals(1, bubbles.size)
        assertEquals("俺は負けない", bubbles[0].text)
        assertTrue(bubbles[0].isVerticalOrigin)
        assertEquals(670, bubbles[0].left)
        assertEquals(760, bubbles[0].right)
    }

    @Test
    fun keepsDistantSpeechBubblesSeparateAndOrderedRtl() {
        val rightBubble = OcrTextElement("行くぞ", left = 800, top = 200, right = 845, bottom = 340)
        val leftBubble = OcrTextElement("待って", left = 180, top = 210, right = 225, bottom = 350)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(leftBubble, rightBubble),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920
        )

        assertEquals(2, bubbles.size)
        // Right-to-left manga reading order puts rightBubble first
        assertEquals("行くぞ", bubbles[0].text)
        assertEquals("待って", bubbles[1].text)
    }

    @Test
    fun mergesHorizontalKoreanWebtoonLinesWithSpaces() {
        val line1 = OcrTextElement("오늘 밤", left = 200, top = 400, right = 420, bottom = 440)
        val line2 = OcrTextElement("끝내자", left = 210, top = 452, right = 410, bottom = 492)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(line2, line1),
            sourceLanguage = SourceLanguage.KOREAN,
            preset = ReadingPreset.WEBTOON_MANHWA,
            imageWidth = 1080,
            imageHeight = 1920
        )

        assertEquals(1, bubbles.size)
        assertEquals("오늘 밤 끝내자", bubbles[0].text)
    }

    @Test
    fun filtersOutStrayPunctuationAndEdgePageNumbers() {
        val noise = OcrTextElement("…!", left = 300, top = 300, right = 330, bottom = 340)
        val pageNum = OcrTextElement("14", left = 520, top = 1860, right = 560, bottom = 1900)
        val realText = OcrTextElement("なんだと", left = 400, top = 500, right = 445, bottom = 680)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(noise, pageNum, realText),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920
        )

        assertEquals(1, bubbles.size)
        assertEquals("なんだと", bubbles[0].text)
    }

    @Test
    fun stripsNarrowJapaneseFuriganaColumnNextToKanji() {
        val kanjiCol = OcrTextElement("剣術", left = 600, top = 300, right = 650, bottom = 520)
        val furiganaCol = OcrTextElement("けんじゅつ", left = 656, top = 310, right = 676, bottom = 510)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(kanjiCol, furiganaCol),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920,
            filterFurigana = true
        )

        assertEquals(1, bubbles.size)
        assertEquals("剣術", bubbles[0].text)
    }

    @Test
    fun filtersStylizedRepeatedSfxWhenEnabled() {
        val sfx = OcrTextElement("ゴゴゴゴ", left = 120, top = 400, right = 220, bottom = 700)
        val speech = OcrTextElement("逃げろ", left = 700, top = 300, right = 745, bottom = 480)

        val filtered = MangaBubbleMerger.merge(
            rawElements = listOf(sfx, speech),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920,
            filterSfx = true
        )
        assertEquals(1, filtered.size)
        assertEquals("逃げろ", filtered[0].text)

        val unfiltered = MangaBubbleMerger.merge(
            rawElements = listOf(sfx, speech),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920,
            filterSfx = false
        )
        assertEquals(2, unfiltered.size)
    }

    @Test
    fun tabletLandscapeDoublePageSpreadNeverMergesAcrossCenterSpine() {
        // Landscape 2000x1200 tablet spread: center spine at x = 1000
        val rightPageNearSpine = OcrTextElement("右ページ", left = 1010, top = 300, right = 1055, bottom = 500)
        val leftPageNearSpine = OcrTextElement("左ページ", left = 945, top = 300, right = 990, bottom = 500)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(leftPageNearSpine, rightPageNearSpine),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 2000,
            imageHeight = 1200
        )

        assertEquals(2, bubbles.size)
        assertEquals("右ページ", bubbles[0].text)
        assertEquals("左ページ", bubbles[1].text)
    }

    @Test
    fun dropsIsolatedSingleCharArtworkHallucinations() {
        val glitch1 = OcrTextElement("一", left = 120, top = 220, right = 148, bottom = 240)
        val glitch2 = OcrTextElement("0", left = 250, top = 500, right = 272, bottom = 524)
        val real = OcrTextElement("大丈夫か", left = 600, top = 300, right = 640, bottom = 460)

        val bubbles = MangaBubbleMerger.merge(
            rawElements = listOf(glitch1, glitch2, real),
            sourceLanguage = SourceLanguage.JAPANESE,
            preset = ReadingPreset.MANGA_CLASSIC,
            imageWidth = 1080,
            imageHeight = 1920
        )

        assertEquals(1, bubbles.size)
        assertEquals("大丈夫か", bubbles[0].text)
    }
}
