package com.example

import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementParser
import com.example.announcements.MilestoneAnnouncementManager
import com.example.groups.GroupLogic
import com.example.ui.screens.logDateError
import com.example.ui.screens.normalizeYearsInput
import com.example.update.DriveVersionJsonUpdateSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 53 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound53Test {

    // F1 P3: a controls-only alias was non-blank
    // raw, won selection, then stripped to empty
    // and shadowed the real alias beside it.
    @Test
    fun controlsOnlyAliasDoesNotShadowRealAlias() {
        val item = AnnouncementParser
            .parseAnnouncementDocument(
                "a53",
                mapOf(
                    "title" to "\u202E",
                    "heading" to "Real",
                    "body" to "\u202E\u2066",
                    "message" to "Real body\nSecond line",
                    "buttonText" to "\u202E",
                    "button_label" to "Open",
                    "buttonUrl" to
                        "https://example.com/x",
                    "authorEmail" to "\u202E",
                    "author" to "real@example.com"
                )
            )
        assertEquals("Real", item?.title)
        assertEquals(
            "Real body\nSecond line", item?.body
        )
        // The real label, not the generic "Join".
        assertEquals("Open", item?.buttonText)
        assertEquals(
            AnnouncementAction.LINK, item?.buttonAction
        )
        assertEquals(
            "real@example.com", item?.authorEmail
        )

        // Legit twin: a real primary still wins
        // over every alias beside it.
        val legit = AnnouncementParser
            .parseAnnouncementDocument(
                "a53b",
                mapOf(
                    "title" to "Primary",
                    "heading" to "Other",
                    "body" to "Body",
                    "message" to "Other body",
                    "buttonText" to "Go",
                    "button_label" to "Open",
                    "buttonUrl" to
                        "https://example.com/x"
                )
            )
        assertEquals("Primary", legit?.title)
        assertEquals("Body", legit?.body)
        assertEquals("Go", legit?.buttonText)

        // Controls around real text in the SAME
        // alias clean to that text (52A strip).
        val wrapped = AnnouncementParser
            .parseAnnouncementDocument(
                "a53c",
                mapOf(
                    "title" to "\u202EReal",
                    "body" to "\u202EBody"
                )
            )
        assertEquals("Real", wrapped?.title)
        assertEquals("Body", wrapped?.body)

        // Every alias controls-only still rejects.
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                "a53d",
                mapOf(
                    "title" to "\u202E",
                    "heading" to "\n\t",
                    "body" to "\u2066",
                    "message" to "  "
                )
            )
        )
    }

    // F1: a present-but-unusable "button" map
    // shadowed a real "cta" map whole.
    @Test
    fun unusableButtonMapDoesNotShadowCtaMap() {
        val item = AnnouncementParser
            .parseAnnouncementDocument(
                "a53e",
                mapOf(
                    "title" to "T",
                    "body" to "B",
                    "button" to mapOf(
                        "text" to "\u202E",
                        "action" to "bogus",
                        "url" to "https://exa mple/x"
                    ),
                    "cta" to mapOf(
                        "label" to "Open",
                        "action" to "link",
                        "href" to "https://example.com/x"
                    )
                )
            )
        assertEquals("Open", item?.buttonText)
        assertEquals(
            AnnouncementAction.LINK, item?.buttonAction
        )
        assertEquals(
            "https://example.com/x", item?.buttonUrl
        )

        // Legit twin: an explicit "none" in the
        // button map is recognised and still wins
        // over a cta link (owner turned it off).
        val off = AnnouncementParser
            .parseAnnouncementDocument(
                "a53f",
                mapOf(
                    "title" to "T",
                    "body" to "B",
                    "button" to mapOf(
                        "text" to "Open",
                        "action" to "none"
                    ),
                    "cta" to mapOf(
                        "label" to "Open",
                        "action" to "link",
                        "href" to "https://example.com/x"
                    )
                )
            )
        assertEquals(
            AnnouncementAction.NONE, off?.buttonAction
        )
        assertNull(off?.buttonText)
    }

    // F1: FCM merge — controls-only data fields
    // shadowed the real alias AND the
    // notification fallback.
    @Test
    fun fcmControlsOnlyDataFallsToAliasAndTray() {
        val alias = AnnouncementParser.parseFromFcmData(
            messageId = "m53",
            notificationTitle = "Tray",
            notificationBody = "Tray body",
            data = mapOf(
                "announcementId" to "a53g",
                "title" to "\u202E",
                "heading" to "Real",
                "body" to "\u202E",
                "message" to "Real body"
            )
        )
        assertEquals("Real", alias?.title)
        assertEquals("Real body", alias?.body)

        val tray = AnnouncementParser.parseFromFcmData(
            messageId = "m53b",
            notificationTitle = "Tray",
            notificationBody = "Tray body",
            data = mapOf(
                "announcementId" to "a53h",
                "title" to "\u202E",
                "body" to "\u2066"
            )
        )
        assertEquals("Tray", tray?.title)
        assertEquals("Tray body", tray?.body)

        // Legit twin: real data still wins over
        // the notification payload (Fix 311).
        val data = AnnouncementParser.parseFromFcmData(
            messageId = "m53c",
            notificationTitle = "Tray",
            notificationBody = "Tray body",
            data = mapOf(
                "announcementId" to "a53i",
                "title" to "Data",
                "body" to "Data body"
            )
        )
        assertEquals("Data", data?.title)
        assertEquals("Data body", data?.body)
    }

    // F1 twin: milestone button text cleans
    // before the generic-label fallback.
    @Test
    fun milestoneControlsOnlyButtonTextJoins() {
        val item = MilestoneAnnouncementManager
            .buildMilestoneAnnouncement(
                threshold = 100_000L,
                linkUrl = "https://example.com/x",
                buttonText = "\u202E"
            )
        assertEquals("Join", item.buttonText)
        val legit = MilestoneAnnouncementManager
            .buildMilestoneAnnouncement(
                threshold = 100_000L,
                linkUrl = "https://example.com/x",
                buttonText = "Open"
            )
        assertEquals("Open", legit.buttonText)
    }

    // F2 P4: only Arabic/fullwidth digits folded;
    // other Nd digits survived the isDigit field
    // filter and then failed the ASCII parse.
    @Test
    fun allDecimalDigitsFoldToAscii() {
        // Devanagari, Bengali, Thai, Gurmukhi,
        // Tamil, mathematical (supplementary Nd).
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("१२३")
        )
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("১২৩")
        )
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("๑๒๓")
        )
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("੧੨੩")
        )
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("௧௨௩")
        )
        assertEquals(
            "123", GroupLogic.normalizeDigitInput("𝟏𝟐𝟑")
        )
        // Mixed scripts and the old blocks.
        assertEquals(
            123L, GroupLogic.parseDigitInput("1२٣")
        )
        assertEquals(
            "123456",
            GroupLogic.normalizeDigitInput("١٢۳４５৬")
        )
        // The field shape: fold, then the isDigit
        // filter keeps ASCII digits only.
        assertEquals(
            "123",
            GroupLogic.normalizeDigitInput("१a२b३")
                .filter { it.isDigit() }
        )
        // Non-Nd numerals are untouched by the
        // fold (and dropped by the field filter).
        assertEquals(
            "²", GroupLogic.normalizeDigitInput("²")
        )
        assertEquals(
            "",
            GroupLogic.normalizeDigitInput("²")
                .filter { it.isDigit() }
        )
        // Years field: supplementary digits are
        // survivors, capped by count not UTF-16.
        assertEquals("1.5", normalizeYearsInput("𝟏,𝟓"))
        assertEquals(
            "123456789012",
            normalizeYearsInput("𝟏𝟐𝟑𝟒𝟓𝟔𝟕𝟖𝟗𝟎𝟏𝟐𝟑")
        )
        // History date field accepts a Devanagari
        // date like the ASCII twin.
        assertNull(
            logDateError(
                "२०२६-१२-१५",
                LocalDate.of(2026, 12, 16)
            )
        )
    }

    // F3 P4: isUsableDownloadUrl judged length +
    // scheme only; a space/RLO/Cn/hostless apkUrl
    // won over a valid alias and DownloadManager
    // failed on it every retry.
    @Test
    fun downloadUrlJudgedLikeAnnouncementUrl() {
        val broken = listOf(
            "https://exa mple.com/a.apk",
            "https://example.com/\u202Ea.apk",
            "https://example.com/\u0378.apk",
            "https:///a.apk",
            "https://com/a.apk",
            "https://trusted.example@evil.example/a.apk",
            "https://192.168.1.1/a.apk",
            "https://example.com\\a.apk",
            "https://example.com:99999/a.apk",
            "http://example.com/a.apk",
            "https://example.com/" + "ا".repeat(1_000)
        )
        for (url in broken) {
            assertFalse(
                url,
                DriveVersionJsonUpdateSource
                    .isUsableDownloadUrl(url)
            )
        }
        // Legit twins: Drive-shaped, padded,
        // uppercase scheme, non-ASCII path.
        assertTrue(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(
                    "https://drive.usercontent.google.com" +
                        "/download?id=abc&export=download"
                )
        )
        assertEquals(
            "https://example.com/a.apk",
            DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    "  HTTPS://example.com/a.apk  "
                )
        )
        assertEquals(
            "https://example.com/%D8%A7.apk",
            DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    "https://example.com/ا.apk"
                )
        )
    }

    // F3: first VALID download alias wins; no
    // valid alias keeps the invalid-URL reject.
    @Test
    fun firstValidDownloadAliasWins() {
        fun parse(fields: String) =
            DriveVersionJsonUpdateSource.parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"2.0",$fields}"""
            )

        val spaceBroken = parse(
            """"apkUrl":"https://exa mple.com/a.apk",""" +
                """"downloadUrl":"https://example.com/a.apk""""
        )
        assertEquals(
            "https://example.com/a.apk",
            spaceBroken?.downloadUrl
        )

        val rloBroken = parse(
            """"apkUrl":"https://example.com/\u202Ea.apk",""" +
                """"apkDownloadUrl":"https://example.com/b.apk""""
        )
        assertEquals(
            "https://example.com/b.apk",
            rloBroken?.downloadUrl
        )

        assertNull(
            parse(
                """"apkUrl":"https://exa mple.com/a.apk",""" +
                    """"downloadUrl":"http://example.com/a.apk""""
            )
        )

        // Legit twin: a valid apkUrl still wins
        // over the aliases beside it.
        val legit = parse(
            """"apkUrl":"https://example.com/first.apk",""" +
                """"downloadUrl":"https://example.com/second.apk""""
        )
        assertEquals(
            "https://example.com/first.apk",
            legit?.downloadUrl
        )

        // Fingerprint twin: malformed sha256 no
        // longer shadows a valid apkSha256.
        val sha = "a".repeat(64)
        val fingerprinted = parse(
            """"apkUrl":"https://example.com/a.apk",""" +
                """"sha256":"bogus","apkSha256":"$sha""""
        )
        assertEquals(sha, fingerprinted?.sha256)
    }
}
