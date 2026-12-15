package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.ui.MainViewModel
import com.example.ui.restoreSuccessMessage
import com.example.ui.screens.DeleteAccountConfirmDialog
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.changePasswordErrorMessage
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 38 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound38Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun viewModel(): MainViewModel = MainViewModel(
        repository = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance(),
            appContext = context
        ),
        currentUserId = "r38_user",
        fallbackDisplayName = "Amina",
        accountCreatedAtMillis =
            System.currentTimeMillis() - 86_400_000L,
        appContext = context
    )

    // F1: change-password wording is capped at the
    // Area A choke point — the mapper's raw-message
    // fallback no longer renders whole in the dialog.
    // Short messages and both timeout wordings are
    // unchanged.
    @Test
    fun changePasswordErrorMessageCapped() {
        assertEquals(
            "disk full",
            changePasswordErrorMessage(
                IOException("disk full"), updateStarted = false
            )
        )
        val capped = changePasswordErrorMessage(
            IOException("x".repeat(100_000)),
            updateStarted = false
        )
        assertEquals(MAX_ERROR_DETAIL_CHARS, capped.length)
        assertTrue(capped.endsWith("\u2026"))
        val timeout = try {
            runBlocking {
                withTimeout(1L) { delay(10_000L) }
            }
            throw IllegalStateException("expected timeout")
        } catch (e: TimeoutCancellationException) {
            e
        }
        assertEquals(
            "This is taking longer than usual. Your " +
                "password may already have changed — try " +
                "signing in with the new password.",
            changePasswordErrorMessage(
                timeout, updateStarted = true
            )
        )
        assertEquals(
            "Request timed out. Please check your " +
                "internet connection and try again.",
            changePasswordErrorMessage(
                timeout, updateStarted = false
            )
        )
    }

    // F1 (UI): a mega verify failure (the Google
    // re-auth raw-message path) renders capped in the
    // delete dialog, never whole.
    @Test
    fun deletePasswordErrorCapped() {
        composeTestRule.setContent {
            MaterialTheme {
                DeleteAccountConfirmDialog(
                    onDismiss = {},
                    onConfirmDelete = {},
                    onVerifyPassword = {
                        Result.failure(
                            IllegalStateException(
                                "x".repeat(100_000)
                            )
                        )
                    },
                    isGoogleOnly = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("secret123")
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "x".repeat(MAX_ERROR_DETAIL_CHARS - 1) + "\u2026"
        ).assertExists()
    }

    // F1 (UI): a blank verify failure reads as the
    // named fallback, not an empty error box.
    @Test
    fun deletePasswordBlankErrorFallsBack() {
        composeTestRule.setContent {
            MaterialTheme {
                DeleteAccountConfirmDialog(
                    onDismiss = {},
                    onConfirmDelete = {},
                    onVerifyPassword = {
                        Result.failure(
                            IllegalStateException("   ")
                        )
                    },
                    isGoogleOnly = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_password_input")
            .performTextReplacement("secret123")
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Incorrect password. Please try again."
        ).assertExists()
    }

    // F2: suffix-aware composition — short detail is
    // verbatim; a mega detail absorbs the cut and
    // the safety suffix survives whole within cap.
    @Test
    fun composeCappedWithSuffixPreservesSuffix() {
        assertEquals(
            "Backup export failed: disk full Your " +
                "previous backup in that file was kept.",
            composeCappedWithSuffix(
                prefix = "Backup export failed: ",
                detail = "disk full",
                suffix = " Your previous backup in " +
                    "that file was kept."
            )
        )
        val suffixes = listOf(
            " Your previous backup in that file was kept.",
            " The file you chose may be damaged — " +
                "please export again to a new file.",
            " Your previous backup in that file could " +
                "not be checked and may not have been " +
                "kept — please export again to a new file."
        )
        for (suffix in suffixes) {
            val composed = composeCappedWithSuffix(
                prefix = "Backup export failed: ",
                detail = "x".repeat(100_000),
                suffix = suffix
            )
            assertTrue(composed.length <= MAX_ERROR_DETAIL_CHARS)
            assertTrue(composed.endsWith(suffix))
            assertTrue(
                composed.startsWith("Backup export failed: xxx")
            )
            assertTrue(composed.contains("+1 more warning(s)"))
        }
    }

    // F2: sync warnings join whole-or-summarized —
    // seven composed warnings (~990 chars) keep the
    // first ones entire and summarize the rest,
    // never truncating mid-warning at the cap.
    @Test
    fun joinWarningsCappedSummarizes() {
        assertNull(joinWarningsCapped(emptyList()))
        assertNull(joinWarningsCapped(listOf("", "   ")))
        assertEquals(
            "one warning",
            joinWarningsCapped(listOf("one warning"))
        )
        assertEquals(
            "first second",
            joinWarningsCapped(listOf("first", "second"))
        )
        val warnings = listOf(
            "Your profile record in the cloud is damaged " +
                "and could not be repaired from this " +
                "phone — please contact support.",
            "3 day record(s) in the cloud are damaged " +
                "(2026-01-01, 2026-01-02, 2026-01-03) and " +
                "could not be repaired safely — those " +
                "days stay pending on this phone. " +
                "Please contact support.",
            "2 day record(s) in the cloud have an " +
                "invalid id and were skipped — they " +
                "cannot be repaired safely. " +
                "Please contact support.",
            "1 counter record(s) in the cloud are " +
                "damaged and could not be repaired " +
                "safely — those counters stay pending " +
                "on this phone. Please contact support.",
            "1 counter record(s) in the cloud have an " +
                "invalid id and were skipped — they " +
                "cannot be repaired safely. " +
                "Please contact support.",
            "4 counter(s) from the cloud were not " +
                "downloaded — the limit is 50 custom " +
                "counters. Delete a counter on this " +
                "phone and sync again to bring them down.",
            "2 counter(s) from the cloud were not " +
                "downloaded — a counter with the same " +
                "id on this phone belongs to another " +
                "account. Please contact support."
        )
        val joined = joinWarningsCapped(warnings)!!
        assertTrue(joined.length <= MAX_ERROR_DETAIL_CHARS)
        assertTrue(joined.startsWith(warnings.first()))
        assertTrue(
            joined.endsWith(
                "more warning(s) — please contact support."
            )
        )
        // No partial warning: each is whole or absent,
        // kept ones form a prefix of the list, and the
        // summarized count matches the absent ones.
        val kept = warnings.takeWhile { joined.contains(it) }
        val dropped = warnings.drop(kept.size)
        assertTrue(kept.isNotEmpty())
        assertTrue(dropped.isNotEmpty())
        for (warning in dropped) {
            assertFalse(joined.contains(warning.take(40)))
        }
        assertTrue(
            joined.contains(
                "+${dropped.size} more warning(s)"
            )
        )
        // A single mega warning is capped detail-style;
        // a mega first warning keeps its summary whole.
        val single = joinWarningsCapped(
            listOf("x".repeat(100_000))
        )!!
        assertEquals(MAX_ERROR_DETAIL_CHARS, single.length)
        assertTrue(single.endsWith("\u2026"))
        val megaFirst = joinWarningsCapped(
            listOf("x".repeat(100_000), "second warning")
        )!!
        assertTrue(megaFirst.length <= MAX_ERROR_DETAIL_CHARS)
        assertTrue(
            megaFirst.endsWith(
                "+1 more warning(s) — please contact support."
            )
        )
    }

    // F2: restore success keeps the group-failure
    // suffix whole even when base + includes +
    // skipped + warning pass the banner cap; the
    // warning segment absorbs the cut. A message
    // that fits is verbatim.
    @Test
    fun restoreSuccessMessagePreservesSuffix() {
        // Round 39 Area A F5 supersedes the joined
        // string: warnings arrive as a list and
        // join whole-or-summarized.
        val warnings = listOf(
            "123 counter(s) were not restored — the " +
                "limit is 50 custom counters. Delete a " +
                "counter and restore again to bring " +
                "them back.",
            "This backup was older than " +
                "your current data — newer name/plan/" +
                "reminders and 12345 corrected count(s) " +
                "were kept."
        )
        val tail = " Part of the group backup was not " +
            "restored because the account changed — " +
            "sign in to the original account and try " +
            "restoring again."
        val composed = restoreSuccessMessage(
            restoredItems = 123_456,
            restoredGroups = 5,
            restoredLedgerDays = 12_345,
            skippedEntries = 12_345,
            warnings = warnings,
            groupRestoreFailed = false,
            groupRestoreAccountChanged = true
        )
        assertTrue(composed.length <= MAX_ERROR_DETAIL_CHARS)
        assertTrue(composed.endsWith(tail))
        assertTrue(
            composed.startsWith("Restored 123456 records safely")
        )
        assertTrue(composed.contains("+1 more warning(s)"))
        // Fits: byte-identical to the old composition.
        assertEquals(
            "Restored 2 records safely (higher local " +
                "counts preserved). Includes 1 group. " +
                "Old backup warning. Groups could not " +
                "be restored — try restoring again.",
            restoreSuccessMessage(
                restoredItems = 2,
                restoredGroups = 1,
                restoredLedgerDays = 0,
                skippedEntries = 0,
                warnings = listOf("Old backup warning."),
                groupRestoreFailed = true
            )
        )
        // No warning: unchanged.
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

    // F3 (UI): a refused blank mega-paste into the
    // Setup name does not flip touched — the blank
    // name stays un-red until an accepted edit.
    // (Custom counter name and History log-date use
    // the same moved-inside-the-accept-branch shape;
    // their dialogs are private composables.)
    @Test
    fun setupNameRefusedPasteDoesNotTouch() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "",
                    initialDailyTarget = 2600,
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Enter your name.")
            .assertDoesNotExist()
        composeTestRule.onNodeWithTag("setup_name_input")
            .performTextReplacement(" ".repeat(5_000))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Enter your name.")
            .assertDoesNotExist()
        // An accepted edit then clearing it: touched,
        // so the blank-name error now shows.
        composeTestRule.onNodeWithTag("setup_name_input")
            .performTextReplacement("Ali")
        composeTestRule.onNodeWithTag("setup_name_input")
            .performTextReplacement("")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Enter your name.")
            .assertExists()
    }

    // F4: sync error mapping bounds the raw message
    // first — contains scans and the 80-char fallback
    // never see a mega-string, and the fallback cut
    // is surrogate-safe and ellipsis-marked. Known
    // mappings are unchanged.
    @Test
    fun mapSyncErrorMessageBounded() {
        val vm = viewModel()
        assertEquals(
            "Sync failed — will retry automatically",
            vm.mapSyncErrorMessage(null)
        )
        assertEquals(
            "Sync failed — will retry automatically",
            vm.mapSyncErrorMessage(
                IOException(" ".repeat(100_000))
            )
        )
        assertEquals(
            DuroodRepository
                .ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE,
            vm.mapSyncErrorMessage(
                IOException(
                    DuroodRepository
                        .ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                )
            )
        )
        assertEquals(
            "Sync failed: server refused the write " +
                "(permissions)",
            vm.mapSyncErrorMessage(
                IOException(
                    "PERMISSION_DENIED: " + "x".repeat(100_000)
                )
            )
        )
        assertEquals(
            "Sync failed: timed out",
            vm.mapSyncErrorMessage(
                IOException("request timed out")
            )
        )
        assertEquals(
            "Sync failed: server unavailable",
            vm.mapSyncErrorMessage(
                IOException("UNAVAILABLE: backend down")
            )
        )
        // Mega unknown message: 80-char detail cap.
        assertEquals(
            "Sync failed: " + "x".repeat(79) + "\u2026",
            vm.mapSyncErrorMessage(
                IOException("x".repeat(100_000))
            )
        )
        // Short unknown message verbatim, no ellipsis.
        assertEquals(
            "Sync failed: disk full",
            vm.mapSyncErrorMessage(IOException("disk full"))
        )
        // Surrogate pair straddling the 80-char cut is
        // dropped whole, never left lone.
        assertEquals(
            "Sync failed: " + "a".repeat(78) + "\u2026",
            vm.mapSyncErrorMessage(
                IOException(
                    "a".repeat(78) + "\uD83D\uDE00" +
                        "b".repeat(100)
                )
            )
        )
    }
}
