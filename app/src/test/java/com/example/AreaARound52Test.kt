package com.example

import com.example.announcements.AnnouncementParser
import com.example.announcements.singleLineDisplayText
import com.example.qa.boundedConfigString
import com.example.qa.boundedShareLabel
import com.example.qa.boundedWebsiteButtonText
import com.example.update.DriveVersionJsonUpdateSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 52 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound52Test {

    // F1 P4: versionName/changelog were length-
    // capped only; a bidi/format control spoofed
    // the update dialog title / reordered the
    // changelog and reached TalkBack. Both parse
    // through the ONE strip now; changelog keeps
    // legit newlines, versionName is one line.
    @Test
    fun updateDisplayTextStripsBidiControls() {
        val parsed = DriveVersionJsonUpdateSource
            .parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"150\u202Egnittes",""" +
                    """"apkUrl":"https://example.com/a.apk",""" +
                    """"changelog":"Fixes\u202E\nSecond line"}"""
            )
        assertEquals("150gnittes", parsed?.versionName)
        assertEquals(
            "Fixes\nSecond line", parsed?.changelog
        )

        // ISO control in the one-line version name
        // collapses to a space, never glues words.
        val newlineName = DriveVersionJsonUpdateSource
            .parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"150\nSettings",""" +
                    """"apkUrl":"https://example.com/a.apk"}"""
            )
        assertEquals("150 Settings", newlineName?.versionName)

        // Legit twin: plain + Urdu text untouched.
        val legit = DriveVersionJsonUpdateSource
            .parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"2.0",""" +
                    """"apkUrl":"https://example.com/a.apk",""" +
                    """"changelog":"نئی اپڈیٹ\nBug fixes."}"""
            )
        assertEquals("2.0", legit?.versionName)
        assertEquals(
            "نئی اپڈیٹ\nBug fixes.", legit?.changelog
        )
    }

    // F1: a legacy cached version name saved before
    // the parse strip must not re-spoof on read-back.
    @Test
    fun persistedVersionNameStripsBidiControls() {
        assertEquals(
            "150gnittes",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName(
                    "150\u202Egnittes"
                )
        )
        assertEquals(
            "150 Settings",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("150\nSettings")
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("\u202E\u202C")
        )
        assertEquals(
            "1.2",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName(" 1.2 ")
        )
    }

    // F1 audit: announcement title/body/button were
    // the same cloud-display bypass class.
    @Test
    fun announcementDisplayTextStripsBidiControls() {
        val item = AnnouncementParser
            .parseAnnouncementDocument(
                id = "a52",
                data = mapOf(
                    "title" to "Update\u202E\nNow",
                    "body" to "Line one\u202E\nLine two",
                    "buttonText" to "Join\u200ENow",
                    "buttonUrl" to "https://example.com/join"
                ),
                allowInactiveOrExpired = true
            )
        assertEquals("Update Now", item?.title)
        assertEquals("Line one\nLine two", item?.body)
        assertEquals("JoinNow", item?.buttonText)

        // Controls-only button text falls back to
        // the default Join label, never an empty pill.
        val emptyButton = AnnouncementParser
            .parseAnnouncementDocument(
                id = "a52b",
                data = mapOf(
                    "title" to "T",
                    "body" to "B",
                    "buttonText" to "\u202E\u0007",
                    "buttonUrl" to "https://example.com/join"
                ),
                allowInactiveOrExpired = true
            )
        assertEquals("Join", emptyButton?.buttonText)

        // Controls-only title+body reads absent.
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                id = "a52c",
                data = mapOf(
                    "title" to "\u202E",
                    "body" to "\u2066\u2069"
                ),
                allowInactiveOrExpired = true
            )
        )

        // Legit twin: Urdu title/body byte-identical.
        val legit = AnnouncementParser
            .parseAnnouncementDocument(
                id = "a52d",
                data = mapOf(
                    "title" to "نئی خبر",
                    "body" to "پہلی سطر\nدوسری سطر"
                ),
                allowInactiveOrExpired = true
            )
        assertEquals("نئی خبر", legit?.title)
        assertEquals("پہلی سطر\nدوسری سطر", legit?.body)
    }

    // F2 P4: single-line config labels carried ISO
    // controls / line separators past the Cf strip.
    @Test
    fun singleLineLabelsReplaceIsoControls() {
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("Visit\nNow")
        )
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("Visit\tNow")
        )
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("Visit\u0007Now")
        )
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("Visit\u0085Now")
        )
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("Visit\u2028Now")
        )
        // Runs collapse, ends trim, words never glue.
        assertEquals(
            "Visit Now",
            boundedWebsiteButtonText("  Visit \n\t  Now  ")
        )
        // Speakable fallback still fires.
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("\n\t\u0007")
        )
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("...")
        )
        // Legit twins: no-control text byte-identical
        // (double space kept), Urdu label preserved.
        assertEquals(
            "Visit  Now",
            boundedWebsiteButtonText("Visit  Now")
        )
        assertEquals(
            "ابھی دیکھیں",
            boundedWebsiteButtonText("ابھی دیکھیں")
        )
    }

    @Test
    fun shareLabelSingleLineAndSpeakableFallback() {
        assertEquals(
            "Share Now", boundedShareLabel("Share\nNow")
        )
        assertEquals(
            "Share Now",
            boundedShareLabel("Share\u2029Now")
        )
        assertEquals(
            "Share to your bro",
            boundedShareLabel("\n\u0007\t")
        )
        assertEquals(
            "Share to your bro", boundedShareLabel("...")
        )
        assertEquals(
            "Share to your bro", boundedShareLabel(null)
        )
        // Legit twins.
        assertEquals(
            "Share to your bro",
            boundedShareLabel("Share to your bro")
        )
        assertEquals(
            "شیئر کریں", boundedShareLabel("شیئر کریں")
        )
    }

    // Multiline config text is untouched by F2.
    @Test
    fun multilineConfigTextKeepsNewlines() {
        assertEquals(
            "Line one\nLine two",
            boundedConfigString(
                "Line one\nLine two", "default", 500
            )
        )
        // Helper direct: surrogate pairs survive,
        // control-free text is byte-identical.
        assertEquals(
            "a 😀 b", singleLineDisplayText("a\n😀\tb")
        )
        assertEquals(
            "plain  text",
            singleLineDisplayText("plain  text")
        )
    }
}
