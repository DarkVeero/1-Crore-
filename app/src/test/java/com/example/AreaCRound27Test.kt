package com.example

import androidx.compose.ui.text.LinkAnnotation
import com.example.ui.components.buildLinkifiedAnnouncementBody
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 27 Area C regression tests — announcement linkify
// regex (shared builder: dialog + Messages history +
// Scheduled announcements).
// P3-1: regex \s is ASCII-only but the validator's Kotlin
// isWhitespace also treats NBSP / U+2028 / U+3000 / U+202F
// as whitespace — a link followed by one swallowed that
// char + the next word into the match and the validator
// rejected the whole thing (dead plain text). ZWSP
// (U+200B) and BOM (U+FEFF) passed the validator and rode
// inside the opened URL.
// P3-2: []{}|\^ did not stop the match and java.net.URI
// rejects them, so [url]next / {url}next / url|next were
// dead links; …—–• passed the validator and became part
// of the opened URL (wrong path). None is valid unencoded
// in a URL, so the match now stops before all of them.
// Written, not run (per task instruction); the pattern
// itself was verified case-by-case against java.util.regex
// before this file was written.
@RunWith(RobolectricTestRunner::class)
class AreaCRound27Test {

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // P3-1: Unicode whitespace after a link ends the match —
    // the link annotation is exactly the URL and openable,
    // the following word stays plain text.
    @Test
    fun announcementLinkifyUnicodeWhitespace() {
        val body = "link https://example.com/x\u00A0agla jumla"
        val linkified = buildLinkifiedAnnouncementBody(body)
        val links = linkified.getLinkAnnotations(0, linkified.length)
        assertEquals(1, links.size)
        assertEquals(
            "https://example.com/x",
            (links[0].item as LinkAnnotation.Url).url
        )
        assertEquals(
            "https://example.com/x",
            body.substring(links[0].start, links[0].end)
        )

        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2028agla jumla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u3000agla jumla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u202Fagla jumla")
        )
        // Rest of the excluded whitespace set: ogham space,
        // em space (inside U+2000–U+200A), paragraph
        // separator, medium mathematical space.
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u1680agla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2003agla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2029agla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u205Fagla")
        )
    }

    // P3-1: ZWSP / BOM never ride inside the opened URL.
    @Test
    fun announcementLinkifyZeroWidthChars() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u200Bnext")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\uFEFFnext")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u200B")
        )
    }

    // P3-2: bracket/brace/pipe/caret/backslash glued to a
    // link no longer kill it — URL only, rest plain text.
    @Test
    fun announcementLinkifyBracketsAndPipe() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("[https://example.com/x]next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("{https://example.com/x}next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x|next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x^next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\\next")
        )
    }

    // P3-2: ellipsis / em dash / en dash / bullet after a
    // link are sentence punctuation, not part of the URL.
    @Test
    fun announcementLinkifyTypographicPunctuation() {
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2026")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2026next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2014next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2013next")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u2022next")
        )
    }

    // Regression (Round 26): internal port/path colon and
    // internal apostrophe survive; Urdu punctuation and
    // quotes stop the match; trailing colon/apostrophe and
    // full stop still trim.
    @Test
    fun announcementLinkifyRound26Regressions() {
        assertEquals(
            listOf("https://example.com:8080/a:b?x=1"),
            linkUrls("dekho https://example.com:8080/a:b?x=1 phir")
        )
        assertEquals(
            listOf("https://example.com/it's"),
            linkUrls("dekho https://example.com/it's phir")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u060C agla jumla")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("link https://example.com/x\u061F")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho \"https://example.com/x\" abhi")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("parho `https://example.com/x` abhi")
        )
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls("dekho https://example.com/x: phir batao")
        )
        assertEquals(
            listOf("https://example.com/good"),
            linkUrls("dekho https://example.com/good.")
        )
        // Hyphen/underscore/tilde in a path and
        // percent-encoding + query + fragment survive —
        // the U+2000–U+200A range must not eat them.
        assertEquals(
            listOf("https://example.com/a-b_c~d"),
            linkUrls("dekho https://example.com/a-b_c~d phir")
        )
        assertEquals(
            listOf("https://example.com/a%20b?x=1&y=2#frag"),
            linkUrls("dekho https://example.com/a%20b?x=1&y=2#frag phir")
        )
    }
}
