package com.example

import androidx.compose.ui.text.LinkAnnotation
import com.example.qa.QaTopicRow
import com.example.ui.components.QaAnswerLang
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.components.topicRowTitle
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 26 Area C regression tests.
// P3-1: topicRowTitle's blank-title fallback was
// questionUr.ifBlank { question } in every language — it
// ignored questionEn/questionAr and leaked the Roman-Urdu
// question into English/Arabic rows. It now follows the
// questionText pattern (EN questionEn -> questionUr, AR
// questionAr -> questionUr, UR questionUr; Roman never).
// P3-2: announcement linkify swallowed trailing quote /
// backtick / Urdu punctuation (، ؟ ۔ ؛) into the match —
// quote/backtick killed the link at the strict validator,
// Urdu punctuation and a trailing colon stayed in the
// opened URL. The shared
// builder (dialog + Messages history + Scheduled) now
// stops/trims those; internal colon/apostrophe survive.
// Written, not run (per task instruction).
@RunWith(RobolectricTestRunner::class)
class AreaCRound26Test {

    // P3-1: blank titles -> the picked language's question,
    // Urdu-script fallback, Roman never.
    @Test
    fun topicRowTitleQuestionFallbackFollowsLanguage() {
        val row = QaTopicRow(
            id = "q_1",
            title = "",
            titleEn = "",
            titleAr = "",
            question = "Namaz ka hukum kya hai",
            questionUr = "نماز کا حکم کیا ہے؟",
            questionEn = "What is the ruling of prayer?",
            questionAr = "ما حكم الصلاة؟"
        )
        assertEquals(
            "What is the ruling of prayer?",
            topicRowTitle(row, QaAnswerLang.ENGLISH)
        )
        assertEquals("ما حكم الصلاة؟", topicRowTitle(row, QaAnswerLang.ARABIC))
        assertEquals("نماز کا حکم کیا ہے؟", topicRowTitle(row, QaAnswerLang.URDU))

        // Unseeded English/Arabic question -> Urdu script,
        // never the Roman question.
        val urduOnly = row.copy(questionEn = "", questionAr = "")
        assertEquals(
            "نماز کا حکم کیا ہے؟",
            topicRowTitle(urduOnly, QaAnswerLang.ENGLISH)
        )
        assertEquals(
            "نماز کا حکم کیا ہے؟",
            topicRowTitle(urduOnly, QaAnswerLang.ARABIC)
        )

        // Nothing seeded in any script language -> blank row,
        // still never Roman.
        val romanOnly = row.copy(questionUr = "", questionEn = "", questionAr = "")
        assertEquals("", topicRowTitle(romanOnly, QaAnswerLang.ENGLISH))
        assertEquals("", topicRowTitle(romanOnly, QaAnswerLang.ARABIC))
        assertEquals("", topicRowTitle(romanOnly, QaAnswerLang.URDU))
    }

    // P3-1: seeded titles still win per language, and a
    // missing English/Arabic title falls back to the Urdu
    // title (not to that language's question).
    @Test
    fun topicRowTitleSeededTitlesWin() {
        val row = QaTopicRow(
            id = "q_2",
            title = "نماز",
            titleEn = "Prayer",
            titleAr = "الصلاة",
            question = "Namaz ka hukum",
            questionUr = "نماز کا حکم",
            questionEn = "Ruling of prayer",
            questionAr = "حكم الصلاة"
        )
        assertEquals("Prayer", topicRowTitle(row, QaAnswerLang.ENGLISH))
        assertEquals("الصلاة", topicRowTitle(row, QaAnswerLang.ARABIC))
        assertEquals("نماز", topicRowTitle(row, QaAnswerLang.URDU))

        val urduTitleOnly = row.copy(titleEn = "", titleAr = "")
        assertEquals("نماز", topicRowTitle(urduTitleOnly, QaAnswerLang.ENGLISH))
        assertEquals("نماز", topicRowTitle(urduTitleOnly, QaAnswerLang.ARABIC))
    }

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // P3-2: quote/backtick-wrapped links linkify clean —
    // before, the trailing quote entered the match and the
    // strict validator killed the whole link.
    @Test
    fun announcementLinkifyQuoteAndBacktick() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho \"https://example.com/x\" abhi")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho 'https://example.com/x' abhi")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho `https://example.com/x` abhi")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho “https://example.com/x” abhi")
        )
    }

    // P3-2: Urdu punctuation after a link is sentence
    // punctuation, not part of the URL — with a following
    // word and at end of body alike.
    @Test
    fun announcementLinkifyUrduPunctuation() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x، agla jumla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x؟")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x۔ agla jumla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x؛ agla jumla")
        )
    }

    // P3-2: a trailing colon is trimmed (alone and mixed
    // with a closing quote), while internal colons (port,
    // path) and an internal apostrophe survive untouched.
    @Test
    fun announcementLinkifyTrailingColon() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("dekho https://example.com/x: phir batao")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("dekho \"https://example.com/x\": phir batao")
        )
        assertEquals(
            listOf("https://example.com:8080/a:b?x=1"),
            linkUrls("dekho https://example.com:8080/a:b?x=1 phir")
        )
        assertEquals(
            listOf("https://example.com/it's"),
            linkUrls("dekho https://example.com/it's phir")
        )
        // Pre-existing trailing trim still holds.
        assertEquals(
            listOf("https://example.com/good"),
            linkUrls("dekho https://example.com/good.")
        )
    }
}
