package com.example

import android.content.Context
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.containsUrlBidiControl
import com.example.announcements.isInvisibleFormatCodePoint
import com.example.announcements.stripUrlFormatControls
import com.example.qa.GeminiBookSuggest
import com.example.qa.boundedConfigString
import com.example.qa.boundedShareLabel
import com.example.qa.boundedWebsiteButtonText
import com.example.ui.screens.DeleteAccountConfirmDialog
import com.example.update.AppUpdateManager
import com.example.update.DriveVersionJsonUpdateSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 54 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound54Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1 P3: the URL judge refused Cn generally,
    // but the label strip kept it — a Cn-only
    // alias (U+0378) survived firstClean as
    // "non-empty" and shadowed the real alias.
    // ONE predicate now strips and judges.
    @Test
    fun cnStripsFromLabelsAssignedStays() {
        assertTrue(isInvisibleFormatCodePoint(0x0378))
        assertTrue(containsUrlBidiControl("\u0378"))
        assertEquals("", stripUrlFormatControls("\u0378"))
        assertEquals(
            "Real", stripUrlFormatControls("Re\u0378al")
        )
        // Supplementary Cn (U+10FFFE) and tag-plane
        // Cn strip like the BMP twin.
        assertEquals(
            "", stripUrlFormatControls("\uDBFF\uDFFE")
        )
        assertEquals(
            "ab",
            stripUrlFormatControls("a\uDB40\uDC80b")
        )
        // Legit twins: assigned supplementary
        // letter (Deseret), emoji, private-use and
        // Urdu are byte-identical — only Cn goes.
        assertEquals(
            "\uD801\uDC00",
            stripUrlFormatControls("\uD801\uDC00")
        )
        assertEquals(
            "Go 😀", stripUrlFormatControls("Go 😀")
        )
        assertEquals(
            "\uE000", stripUrlFormatControls("\uE000")
        )
        assertEquals(
            "نئی خبر", stripUrlFormatControls("نئی خبر")
        )
        assertFalse(containsUrlBidiControl("Go 😀"))
    }

    // F1: title/heading, body/message, button
    // label (not the generic Join) and author
    // aliases all judge after the Cn strip.
    @Test
    fun cnOnlyAliasDoesNotShadowRealAlias() {
        val item = AnnouncementParser
            .parseAnnouncementDocument(
                "a54",
                mapOf(
                    "title" to "\u0378",
                    "heading" to "Real",
                    "body" to "\u0378\u0379",
                    "message" to "Real body",
                    "buttonText" to "\u0378",
                    "button_label" to "Open",
                    "buttonUrl" to
                        "https://example.com/x",
                    "authorEmail" to "\u0378",
                    "author" to "real@example.com"
                )
            )
        assertEquals("Real", item?.title)
        assertEquals("Real body", item?.body)
        assertEquals("Open", item?.buttonText)
        assertEquals(
            AnnouncementAction.LINK, item?.buttonAction
        )
        assertEquals(
            "real@example.com", item?.authorEmail
        )

        // Every button alias Cn-only still takes
        // the generic Join fallback, never an
        // invisible pill.
        val join = AnnouncementParser
            .parseAnnouncementDocument(
                "a54b",
                mapOf(
                    "title" to "T",
                    "body" to "B",
                    "buttonText" to "\u0378",
                    "buttonUrl" to
                        "https://example.com/x"
                )
            )
        assertEquals("Join", join?.buttonText)

        // Cn-only title+body reads absent whole.
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                "a54c",
                mapOf(
                    "title" to "\u0378",
                    "heading" to "\u0379",
                    "body" to "\u0378",
                    "message" to "  "
                )
            )
        )

        // Legit twins: a real primary still wins;
        // emoji in a real title stays.
        val legit = AnnouncementParser
            .parseAnnouncementDocument(
                "a54d",
                mapOf(
                    "title" to "Primary 😀",
                    "heading" to "Other",
                    "body" to "Body",
                    "message" to "Other body"
                )
            )
        assertEquals("Primary 😀", legit?.title)
        assertEquals("Body", legit?.body)
    }

    // F1: FCM data Cn-only falls to the real
    // alias, then to the notification (tray)
    // fallback; milestone button Cn-only joins.
    @Test
    fun cnOnlyFcmAndMilestoneFallBack() {
        val alias = AnnouncementParser.parseFromFcmData(
            messageId = "m54",
            notificationTitle = "Tray",
            notificationBody = "Tray body",
            data = mapOf(
                "announcementId" to "a54e",
                "title" to "\u0378",
                "heading" to "Real",
                "body" to "\u0378",
                "message" to "Real body"
            )
        )
        assertEquals("Real", alias?.title)
        assertEquals("Real body", alias?.body)

        val tray = AnnouncementParser.parseFromFcmData(
            messageId = "m54b",
            notificationTitle = "Tray",
            notificationBody = "Tray body",
            data = mapOf(
                "announcementId" to "a54f",
                "title" to "\u0378",
                "body" to "\u0379"
            )
        )
        assertEquals("Tray", tray?.title)
        assertEquals("Tray body", tray?.body)

        val milestone = MilestoneAnnouncementManager
            .buildMilestoneAnnouncement(
                threshold = 100_000L,
                linkUrl = "https://example.com/x",
                buttonText = "\u0378"
            )
        assertEquals("Join", milestone.buttonText)
        val legit = MilestoneAnnouncementManager
            .buildMilestoneAnnouncement(
                threshold = 100_000L,
                linkUrl = "https://example.com/x",
                buttonText = "Open"
            )
        assertEquals("Open", legit.buttonText)
    }

    // F1: tray post and launch extras judge Cn
    // like the parser — Cn-only tray text posts
    // nothing, a Cn extra never shadows the
    // real fallback alias.
    @Test
    fun cnOnlyTrayAndLaunchExtras() {
        val context =
            ApplicationProvider
                .getApplicationContext<Context>()
        assertFalse(
            AnnouncementNotificationHelper
                .showAnnouncementPushNotification(
                    context = context,
                    title = "\u0378",
                    body = "\u0379",
                    announcementId = "a54g"
                )
        )

        val intent = Intent(
            context, MainActivity::class.java
        ).apply {
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION,
                true
            )
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_ID,
                "a54g"
            )
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_TITLE,
                "\u0378"
            )
            putExtra("title", "Real")
        }
        assertEquals(
            "Real",
            AnnouncementNotificationHelper
                .extractLaunchRequestFromIntent(intent)
                ?.fallbackTitle
        )

        // Legit twin: a real extra is untouched.
        val legit = Intent(
            context, MainActivity::class.java
        ).apply {
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION,
                true
            )
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_ID,
                "a54h"
            )
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_TITLE,
                "Real 😀"
            )
        }
        assertEquals(
            "Real 😀",
            AnnouncementNotificationHelper
                .extractLaunchRequestFromIntent(legit)
                ?.fallbackTitle
        )
    }

    // F1: update versionName/changelog and the
    // persisted-name read-back strip Cn; a
    // Cn-only versionName rejects the parse
    // like a controls-only one.
    @Test
    fun cnOnlyVersionNameAndChangelog() {
        fun parse(fields: String) =
            DriveVersionJsonUpdateSource.parseVersionJson(
                """{"versionCode":200,$fields,""" +
                    """"apkUrl":"https://example.com/a.apk"}"""
            )

        assertNull(parse(""""versionName":"\u0378""""))
        val embedded = parse(
            """"versionName":"2\u0378.0",""" +
                """"changelog":"Fix\u0378es\nSecond""""
        )
        assertEquals("2.0", embedded?.versionName)
        assertEquals("Fixes\nSecond", embedded?.changelog)
        val cnChangelog = parse(
            """"versionName":"2.0","changelog":"\u0378""""
        )
        assertEquals("", cnChangelog?.changelog)

        assertNull(
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("\u0378")
        )
        assertEquals(
            "2.0",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("2\u0378.0")
        )
        // Legit twin: emoji version name stays.
        assertEquals(
            "2.0 😀",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("2.0 😀")
        )
    }

    // F1: QaConfig emptyState/share/website and
    // Gemini terms/titles — every remaining
    // cloud-label surface routes through the
    // same strip, so Cn-only takes the default
    // or drops, never renders invisible.
    @Test
    fun cnOnlyConfigAndGeminiLabels() {
        assertEquals(
            "default",
            boundedConfigString("\u0378", "default", 500)
        )
        assertEquals(
            "Soon",
            boundedConfigString("So\u0378on", "default", 500)
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText("\u0378")
        )
        assertEquals(
            "VisitNow",
            boundedWebsiteButtonText("Visit\u0378Now")
        )
        assertEquals(
            "Share to your bro", boundedShareLabel("\u0378")
        )
        // Legit twins.
        assertEquals(
            "ابھی دیکھیں",
            boundedWebsiteButtonText("ابھی دیکھیں")
        )
        assertEquals(
            "Share 😀", boundedShareLabel("Share 😀")
        )

        assertEquals(
            listOf("Hidaya"),
            GeminiBookSuggest.parseTitles(
                """["\u0378", "Hidaya"]"""
            )
        )
        assertEquals(
            listOf("hidaya"),
            GeminiBookSuggest.parseUnderstood(
                """{"terms":["\u0378","hidaya"],"ids":[]}""",
                emptySet()
            ).terms
        )
        assertEquals(
            "abc",
            GeminiBookSuggest.sanitizePromptData("a\u0378bc")
        )
    }

    // F2 P3: a present-but-malformed sizeBytes
    // shadowed a good apkSizeBytes (the fallback
    // key was read only when sizeBytes was
    // absent/null), silently dropping size
    // validation. First VALID alias wins, like
    // apkUrl/sha256.
    @Test
    fun malformedSizeBytesDoesNotShadowApkSize() {
        fun parse(fields: String) =
            DriveVersionJsonUpdateSource.parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"2.0",""" +
                    """"apkUrl":"https://example.com/a.apk",""" +
                    "$fields}"
            )

        for (bad in listOf(
            "1.9", "0", "-5", "\"bogus\"", "1e20",
            "true", "null"
        )) {
            assertEquals(
                bad,
                12_345L,
                parse(
                    """"sizeBytes":$bad,""" +
                        """"apkSizeBytes":12345"""
                )?.sizeBytes
            )
        }

        // No valid alias: size drops to null and
        // the parse still succeeds, as before.
        val none = parse(
            """"sizeBytes":"bogus","apkSizeBytes":0"""
        )
        assertEquals("2.0", none?.versionName)
        assertNull(none?.sizeBytes)

        // Legit twins: a valid sizeBytes still
        // wins over the alias beside it (numeric
        // and numeric-string forms), and an
        // apkSizeBytes-only file still reads.
        assertEquals(
            111L,
            parse(
                """"sizeBytes":111,"apkSizeBytes":222"""
            )?.sizeBytes
        )
        assertEquals(
            111L,
            parse(
                """"sizeBytes":"111","apkSizeBytes":222"""
            )?.sizeBytes
        )
        assertEquals(
            222L,
            parse(""""apkSizeBytes":222""")?.sizeBytes
        )
    }

    // F3 P3: delete judged the password with
    // isBlank while signup accepts any >=6-char
    // password (spaces included) and Change
    // Password judges isEmpty — a spaces-only
    // password could never confirm deletion.
    @Test
    fun spacesOnlyPasswordCanConfirmDelete() {
        var verified: String? = null
        var confirmed = false
        composeTestRule.setContent {
            MaterialTheme {
                DeleteAccountConfirmDialog(
                    onDismiss = {},
                    onConfirmDelete = { confirmed = true },
                    onVerifyPassword = { entered ->
                        verified = entered
                        Result.success(Unit)
                    },
                    isGoogleOnly = false
                )
            }
        }
        composeTestRule.waitForIdle()

        // Empty still asks for the password and
        // never reaches verify.
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Enter your password to confirm " +
                "account deletion"
        ).assertIsDisplayed()
        assertNull(verified)
        assertFalse(confirmed)

        // Six spaces is a real signup password:
        // it reaches verify byte-identical.
        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("      ")
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals("      ", verified)
        assertTrue(confirmed)

        // Legit twin: a normal password is
        // untouched.
        verified = null
        confirmed = false
        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("secret123")
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals("secret123", verified)
        assertTrue(confirmed)
    }

    // F4 P4: negative downloaded bytes read
    // "-1.0 MB" / "-0.0 MB" while the percent
    // already clamped to 0.
    @Test
    fun negativeBytesProgressClampsToZero() {
        assertEquals(
            "Downloading 0.0 MB / 10.0 MB (0%)",
            AppUpdateManager.formatDownloadProgressText(
                -1_048_576L, 10_485_760L
            )
        )
        assertEquals(
            "Downloading update (0.0 MB)...",
            AppUpdateManager.formatDownloadProgressText(
                -1L, -1L
            )
        )
        assertEquals(
            "Downloading update (0.0 MB)...",
            AppUpdateManager.formatDownloadProgressText(
                0L, -1L
            )
        )
        // Legit twins: real progress byte-identical,
        // over-total percent still clamps at 100.
        assertEquals(
            "Downloading 5.0 MB / 10.0 MB (50%)",
            AppUpdateManager.formatDownloadProgressText(
                5_242_880L, 10_485_760L
            )
        )
        assertEquals(
            "Downloading 20.0 MB / 10.0 MB (100%)",
            AppUpdateManager.formatDownloadProgressText(
                20_971_520L, 10_485_760L
            )
        )
    }
}
