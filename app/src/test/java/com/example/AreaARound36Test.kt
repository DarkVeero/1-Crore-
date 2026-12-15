package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.example.ui.screens.DeleteAccountConfirmDialog
import com.example.ui.screens.MAX_LOG_DATE_INPUT_CHARS
import com.example.ui.screens.MAX_PASSWORD_INPUT_CHARS
import com.example.ui.screens.acceptCappedInput
import com.example.ui.screens.logDateError
import com.example.update.AppUpdateManager
import com.example.update.DriveVersionJsonUpdateSource
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 36 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound36Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1: Log-a-Date growth is capped at 32 raw
    // chars, refused whole (never truncated into
    // a different date); shortening always works
    // and a longer-but-under-cap attempt still
    // reaches the named date error.
    @Test
    fun logDateInputGrowthCapped() {
        val current = "2026-12-15"
        // Normal typing / replacement accepted.
        assertTrue(
            acceptCappedInput(
                "2026-12-16", current,
                MAX_LOG_DATE_INPUT_CHARS
            )
        )
        // Exactly at the cap accepted; one past it
        // refused, as is a mega-paste.
        assertTrue(
            acceptCappedInput(
                "x".repeat(MAX_LOG_DATE_INPUT_CHARS),
                current, MAX_LOG_DATE_INPUT_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "x".repeat(MAX_LOG_DATE_INPUT_CHARS + 1),
                current, MAX_LOG_DATE_INPUT_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "9".repeat(1_000_000), current,
                MAX_LOG_DATE_INPUT_CHARS
            )
        )
        // Shortening / same-length edit from an
        // at-cap (or over-cap) value always works.
        val atCap = "x".repeat(MAX_LOG_DATE_INPUT_CHARS)
        assertTrue(
            acceptCappedInput(
                atCap.dropLast(1), atCap,
                MAX_LOG_DATE_INPUT_CHARS
            )
        )
        val overCap =
            "x".repeat(MAX_LOG_DATE_INPUT_CHARS + 50)
        assertTrue(
            acceptCappedInput(
                overCap.dropLast(1), overCap,
                MAX_LOG_DATE_INPUT_CHARS
            )
        )
        assertTrue(
            acceptCappedInput(
                "y".repeat(overCap.length), overCap,
                MAX_LOG_DATE_INPUT_CHARS
            )
        )
        // Urdu-digit date (raw judged pre-normalize,
        // same length) accepted.
        assertTrue(
            acceptCappedInput(
                "\u06F2\u06F0\u06F2\u06F6-" +
                    "\u06F1\u06F2-\u06F1\u06F5",
                current, MAX_LOG_DATE_INPUT_CHARS
            )
        )
        // The named error still fires for an
        // under-cap invalid attempt, and a valid
        // date stays valid.
        val today = LocalDate.of(2026, 12, 16)
        assertEquals(
            "Enter a valid date as YYYY-MM-DD.",
            logDateError("2026-13-45", today)
        )
        assertNull(logDateError("2026-12-15", today))
    }

    // F2: Settings password fields share a
    // generous 4096 growth cap — no legitimate
    // passphrase (or existing long password being
    // re-entered) is blocked, a mega-paste is
    // refused whole, shortening always works.
    @Test
    fun passwordInputGrowthCapped() {
        assertEquals(4_096, MAX_PASSWORD_INPUT_CHARS)
        assertTrue(
            acceptCappedInput(
                "correct horse battery staple", "",
                MAX_PASSWORD_INPUT_CHARS
            )
        )
        // A very long existing password re-entered
        // for re-auth / delete still fits.
        assertTrue(
            acceptCappedInput(
                "p".repeat(1_000), "",
                MAX_PASSWORD_INPUT_CHARS
            )
        )
        assertTrue(
            acceptCappedInput(
                "p".repeat(MAX_PASSWORD_INPUT_CHARS), "",
                MAX_PASSWORD_INPUT_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "p".repeat(MAX_PASSWORD_INPUT_CHARS + 1),
                "", MAX_PASSWORD_INPUT_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "p".repeat(1_000_000), "",
                MAX_PASSWORD_INPUT_CHARS
            )
        )
        val overCap =
            "p".repeat(MAX_PASSWORD_INPUT_CHARS + 10)
        assertTrue(
            acceptCappedInput(
                overCap.dropLast(1), overCap,
                MAX_PASSWORD_INPUT_CHARS
            )
        )
    }

    // F2 (UI): a mega-paste into the
    // delete-account password field is refused
    // whole (field stays empty, Delete names the
    // missing password); a long legitimate
    // password is then accepted and verified.
    @Test
    fun deletePasswordMegaPasteRefused() {
        val verifiedLengths = mutableListOf<Int>()
        composeTestRule.setContent {
            MaterialTheme {
                DeleteAccountConfirmDialog(
                    onDismiss = {},
                    onConfirmDelete = {},
                    onVerifyPassword = { candidate ->
                        verifiedLengths += candidate.length
                        Result.success(Unit)
                    },
                    isGoogleOnly = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("p".repeat(20_000))
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Enter your password to confirm " +
                "account deletion"
        ).assertExists()
        assertTrue(verifiedLengths.isEmpty())

        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("p".repeat(500))
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf(500), verifiedLengths)
    }

    // F3: an over-2048 downloadUrl is rejected at
    // parse (never truncated into a different
    // link) on the existing invalid-URL path —
    // parse null, so the fetch classifies as
    // FETCH_FAILED, never proven NO_UPDATE; a
    // legacy cached copy re-parses to the same
    // null and is cleared by the caller.
    @Test
    fun downloadUrlCappedAtParse() {
        fun jsonWithUrl(url: String, forced: Boolean = false) =
            """{"versionCode":200,""" +
                """"versionName":"2.0",""" +
                """"apkUrl":"$url",""" +
                """"changelog":"Bug fixes.",""" +
                """"isForced":$forced}"""

        val prefix = "https://example.com/"
        val atCap = prefix + "a".repeat(
            DriveVersionJsonUpdateSource
                .MAX_DOWNLOAD_URL_CHARS - prefix.length
        )
        assertEquals(
            DriveVersionJsonUpdateSource
                .MAX_DOWNLOAD_URL_CHARS,
            atCap.length
        )
        val parsedAtCap = DriveVersionJsonUpdateSource
            .parseVersionJson(jsonWithUrl(atCap))
        assertNotNull(parsedAtCap)
        assertEquals(atCap, parsedAtCap?.downloadUrl)

        // One past the cap, a ~250KB URL inside the
        // body cap, and a forced variant: all null.
        assertNull(
            DriveVersionJsonUpdateSource.parseVersionJson(
                jsonWithUrl(atCap + "a")
            )
        )
        assertNull(
            DriveVersionJsonUpdateSource.parseVersionJson(
                jsonWithUrl(
                    prefix + "a".repeat(250_000),
                    forced = true
                )
            )
        )
        // The alternate downloadUrl field is bound
        // by the same cap.
        assertNull(
            DriveVersionJsonUpdateSource.parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"2.0",""" +
                    """"downloadUrl":"$prefix""" +
                    "a".repeat(3_000) + "\"}"
            )
        )
        // Normal and http behaviour unchanged.
        assertNotNull(
            DriveVersionJsonUpdateSource.parseVersionJson(
                jsonWithUrl(
                    "https://example.com/a.apk"
                )
            )
        )
        assertNull(
            DriveVersionJsonUpdateSource.parseVersionJson(
                jsonWithUrl("http://example.com/a.apk")
            )
        )

        // Bounded-https helper (legacy persisted /
        // memory reads): cap, scheme, trimming.
        assertTrue(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(atCap)
        )
        assertFalse(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(atCap + "a")
        )
        assertFalse(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(
                    "http://example.com/a.apk"
                )
        )
        assertFalse(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl("")
        )
        assertTrue(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(
                    "  https://example.com/a.apk  "
                )
        )

        // Rejection semantics: remote null is a
        // fetch failure, not proven no-update.
        val classified = AppUpdateManager
            .classifyUpdateCheck(
                remote = null,
                installedVersionCode = 149,
                resolvedUpdate = null
            )
        assertEquals(
            AppUpdateManager.UpdateCheckOutcome
                .FETCH_FAILED,
            classified.outcome
        )
    }
}
