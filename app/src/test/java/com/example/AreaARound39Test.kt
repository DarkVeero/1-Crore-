package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ui.restoreSuccessMessage
import com.example.ui.screens.boundedDateKeyTag
import com.example.ui.screens.changePasswordErrorMessage
import com.example.ui.screens.formatDateLabel
import com.example.ui.verificationFailureMessage
import com.example.update.DriveVersionJsonUpdateSource
import com.example.widget.OneCroreWidgetProvider
import java.io.IOException
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 39 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound39Test {

    private val context: Context =
        ApplicationProvider.getApplicationContext()

    // F1: a corrupt mega dateKey is capped at 40
    // in the label (row / TalkBack / edit title /
    // Stats best-day all read this) and in the
    // row testTag suffix. Real and short corrupt
    // keys are unchanged.
    @Test
    fun corruptDateKeyLabelAndTagBounded() {
        val today = LocalDate.of(2026, 12, 16)
        assertEquals(
            "16 Dec 2026",
            formatDateLabel("2026-12-16", today)
                .removePrefix("Today · ")
        )
        assertEquals(
            "not-a-date",
            formatDateLabel("not-a-date", today)
        )
        val mega = "x".repeat(100_000)
        val label = formatDateLabel(mega, today)
        assertEquals(40, label.length)
        assertTrue(label.endsWith("\u2026"))
        assertEquals(40, boundedDateKeyTag(mega).length)
        assertEquals(
            "2026-12-16", boundedDateKeyTag("2026-12-16")
        )
    }

    // F2: only a canonical 36-char UUID token is
    // trusted/embedded; a corrupt stored token
    // regenerates and persists over itself.
    @Test
    fun widgetTokenShapeValidatedAndRegenerated() {
        val uuid = java.util.UUID.randomUUID().toString()
        assertTrue(
            OneCroreWidgetProvider.isValidWidgetToken(uuid)
        )
        assertTrue(
            OneCroreWidgetProvider.shouldEmbedWidgetToken(uuid)
        )
        for (bad in listOf(
            null, "", "token", "x".repeat(100_000),
            uuid.dropLast(1), uuid + "a",
            uuid.replace('-', 'g'),
            "g".repeat(36),
            uuid.substring(0, 8) + "a" + uuid.substring(9)
        )) {
            assertFalse(
                OneCroreWidgetProvider.isValidWidgetToken(bad)
            )
            assertFalse(
                OneCroreWidgetProvider
                    .shouldEmbedWidgetToken(bad ?: "")
            )
        }
        // Seed a corrupt mega token over the real
        // entry, then read: a fresh valid token
        // comes back and is what prefs now hold.
        val prefs = context.getSharedPreferences(
            "one_crore_widget_token_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit().clear().commit()
        val first =
            OneCroreWidgetProvider.widgetActionToken(context)
        assertTrue(
            OneCroreWidgetProvider.isValidWidgetToken(first)
        )
        val key = prefs.all.entries
            .first { it.value == first }.key
        val mega = "y".repeat(100_000)
        prefs.edit().putString(key, mega).commit()
        val regenerated =
            OneCroreWidgetProvider.widgetActionToken(context)
        assertTrue(
            OneCroreWidgetProvider
                .isValidWidgetToken(regenerated)
        )
        assertFalse(regenerated == mega)
        assertEquals(regenerated, prefs.all[key])
        // Stable on the next read (no re-mint loop).
        assertEquals(
            regenerated,
            OneCroreWidgetProvider.widgetActionToken(context)
        )
    }

    // F3: parse input is length-bounded before
    // JSONObject; saved URL/version raw length is
    // judged before trim.
    @Test
    fun cachedUpdateParseAndTrimBounded() {
        val valid = """{"versionCode":200,""" +
            """"versionName":"2.0",""" +
            """"apkUrl":"https://example.com/a.apk"}"""
        assertEquals(
            200,
            DriveVersionJsonUpdateSource
                .parseVersionJson(valid)?.versionCode
        )
        // A valid document padded past the fetch
        // cap (trailing spaces JSONObject would
        // otherwise accept) is rejected whole.
        val padded = valid + " ".repeat(
            DriveVersionJsonUpdateSource
                .MAX_VERSION_JSON_BYTES
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .parseVersionJson(padded)
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .parseVersionJson("x".repeat(1_000_000))
        )
        // Raw length before trim: whitespace-padded
        // mega values never trim into usable ones.
        assertFalse(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(
                    " ".repeat(100_000) +
                        "https://example.com/a.apk"
                )
        )
        assertTrue(
            DriveVersionJsonUpdateSource
                .isUsableDownloadUrl(
                    "  https://example.com/a.apk  "
                )
        )
        assertEquals(
            "https://example.com/a.apk",
            DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    "  https://example.com/a.apk  "
                )
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .boundedTrimmedDownloadUrl(
                    " ".repeat(100_000) +
                        "https://example.com/a.apk"
                )
        )
        assertEquals(
            "2.0",
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("  2.0  ")
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName(
                    " ".repeat(100_000) + "2.0"
                )
        )
        assertNull(
            DriveVersionJsonUpdateSource
                .boundedTrimmedVersionName("   ")
        )
    }

    // F4: whitespace up to the cap no longer
    // renders as a bare ellipsis at either auth
    // site; real messages pass through capped.
    @Test
    fun authErrorBareEllipsisFallsBack() {
        val whitespaceFirst =
            " ".repeat(MAX_ERROR_DETAIL_CHARS - 1) +
                "real instruction past the cut"
        assertNull(capErrorDetailTextOrNull(whitespaceFirst))
        assertNull(
            capErrorDetailTextOrNull(
                " ".repeat(100_000)
            )
        )
        assertEquals(
            "Could not change your password. " +
                "Please try again.",
            changePasswordErrorMessage(
                IOException(whitespaceFirst),
                updateStarted = false
            )
        )
        assertEquals(
            "Could not verify your email. " +
                "Please try requesting a new " +
                "verification email.",
            verificationFailureMessage(
                IOException(whitespaceFirst)
            )
        )
        assertEquals(
            "disk full",
            changePasswordErrorMessage(
                IOException("disk full"),
                updateStarted = false
            )
        )
        assertEquals(
            "disk full",
            verificationFailureMessage(
                IOException("disk full")
            )
        )
        val capped = verificationFailureMessage(
            IOException("x".repeat(100_000))
        )
        assertEquals(MAX_ERROR_DETAIL_CHARS, capped.length)
        assertTrue(capped.endsWith("\u2026"))
    }

    // F5: two restore warnings join whole-or-
    // summarized within the compose budget; the
    // stale-backup sentence is never cut
    // mid-word and the tail survives whole.
    @Test
    fun restoreWarningsWholeOrSummarized() {
        val counterWarning =
            "123 counter(s) were not restored — the " +
                "limit is 50 custom counters. Delete a " +
                "counter and restore again to bring " +
                "them back."
        val staleWarning =
            "This backup was older than your current " +
                "data — newer name/plan/reminders and " +
                "12345 corrected count(s) were kept."
        val tail = " Part of the group backup was not " +
            "restored because the account changed — " +
            "sign in to the original account and try " +
            "restoring again."
        val composed = restoreSuccessMessage(
            restoredItems = 123_456,
            restoredGroups = 5,
            restoredLedgerDays = 12_345,
            skippedEntries = 12_345,
            warnings = listOf(counterWarning, staleWarning),
            groupRestoreFailed = false,
            groupRestoreAccountChanged = true
        )
        assertTrue(composed.length <= MAX_ERROR_DETAIL_CHARS)
        assertTrue(composed.endsWith(tail))
        // First warning whole, second summarized —
        // no partial stale sentence, no ellipsis cut.
        assertTrue(composed.contains(counterWarning))
        assertTrue(composed.contains("+1 more warning(s)"))
        assertFalse(composed.contains("This backup was older"))
        assertFalse(composed.contains("\u2026"))
        // Both fit with a small head: both whole.
        val both = restoreSuccessMessage(
            restoredItems = 2,
            restoredGroups = 0,
            restoredLedgerDays = 0,
            skippedEntries = 0,
            warnings = listOf(counterWarning, staleWarning),
            groupRestoreFailed = false
        )
        assertTrue(both.contains(counterWarning))
        assertTrue(both.contains(staleWarning))
        assertTrue(both.length <= MAX_ERROR_DETAIL_CHARS)
        // No warnings: unchanged wording.
        assertEquals(
            "Restored your profile safely (higher " +
                "local counts preserved).",
            restoreSuccessMessage(
                restoredItems = 0,
                restoredGroups = 0,
                restoredLedgerDays = 0,
                skippedEntries = 0,
                warnings = emptyList(),
                groupRestoreFailed = false
            )
        )
    }
}
