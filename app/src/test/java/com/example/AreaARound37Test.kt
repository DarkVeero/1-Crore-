package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.groups.GroupLogic
import com.example.ui.BackupTransferState
import com.example.ui.StatusMessageHolder
import com.example.ui.screens.MAX_NAME_INPUT_CHARS
import com.example.ui.screens.MAX_NUMERIC_INPUT_RAW_CHARS
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.acceptCappedInput
import com.example.ui.screens.acceptNameInput
import com.example.ui.screens.normalizeYearsInput
import com.example.ui.screens.settingsErrorDetail
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.IOException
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

// Round 37 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound37Test {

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
        context.getSharedPreferences(
            "one_crore_sync_warnings", Context.MODE_PRIVATE
        ).edit().clear().apply()
        db.close()
    }

    // F1: the shared cap keeps short text verbatim,
    // caps long text at 500 with an ellipsis-marked
    // prefix, and never splits a surrogate pair.
    @Test
    fun errorDetailCap() {
        assertEquals(500, MAX_ERROR_DETAIL_CHARS)
        assertEquals("disk full", capErrorDetailText("disk full"))
        val atCap = "x".repeat(MAX_ERROR_DETAIL_CHARS)
        assertEquals(atCap, capErrorDetailText(atCap))
        val capped = capErrorDetailText("x".repeat(100_000))
        assertEquals(MAX_ERROR_DETAIL_CHARS, capped.length)
        assertTrue(capped.endsWith("\u2026"))
        assertTrue(
            capped.startsWith("x".repeat(MAX_ERROR_DETAIL_CHARS - 1))
        )
        // Surrogate pair straddling the cut is dropped
        // whole, never left as a lone high surrogate.
        val emojiAtCut = "a".repeat(MAX_ERROR_DETAIL_CHARS - 2) +
            "\uD83D\uDE00" + "b".repeat(100)
        assertEquals(
            "a".repeat(MAX_ERROR_DETAIL_CHARS - 2) + "\u2026",
            capErrorDetailText(emojiAtCut)
        )
        // Blank / absent reads as no message, bounded:
        // a whitespace mega-string is not scanned whole
        // hunting for text past the cap.
        assertNull(capErrorDetailTextOrNull(null))
        assertNull(capErrorDetailTextOrNull("   "))
        assertNull(
            capErrorDetailTextOrNull(" ".repeat(100_000) + "late")
        )
        assertEquals(
            "real", capErrorDetailTextOrNull("real")
        )
    }

    // F1: settingsErrorDetail caps raw provider /
    // BackupCodec-style messages (corrupt row value
    // embedded whole) and keeps the fallback wording.
    @Test
    fun settingsErrorDetailCapped() {
        assertEquals("unknown error", settingsErrorDetail(null))
        assertEquals(
            "unknown error", settingsErrorDetail(IOException())
        )
        assertEquals(
            "disk full", settingsErrorDetail(IOException("disk full"))
        )
        val codecStyle = IllegalArgumentException(
            "Cannot export backup: duplicate counter " +
                "x".repeat(100_000)
        )
        val detail = settingsErrorDetail(codecStyle)
        assertEquals(MAX_ERROR_DETAIL_CHARS, detail.length)
        assertTrue(
            detail.startsWith(
                "Cannot export backup: duplicate counter "
            )
        )
        assertTrue(detail.endsWith("\u2026"))
    }

    // F1: StatusMessageHolder caps at the setter
    // (raw e.message feed), blank is no message, and
    // generation / guarded-clear semantics are intact.
    @Test
    fun statusMessageHolderCaps() {
        val holder = StatusMessageHolder()
        holder.value = "Name updated"
        val first = holder.state.value
        assertEquals("Name updated", first.text)
        holder.value = "e".repeat(100_000)
        val capped = holder.state.value
        assertEquals(
            MAX_ERROR_DETAIL_CHARS, capped.text!!.length
        )
        assertTrue(capped.text!!.endsWith("\u2026"))
        assertEquals(first.generation + 1L, capped.generation)
        // Stale clear does not wipe the capped message.
        holder.clearIfCurrent(first.generation)
        assertEquals(capped.text, holder.state.value.text)
        holder.clearIfCurrent(capped.generation)
        assertNull(holder.state.value.text)
        // Blank set: no message, generation still moves.
        val beforeBlank = holder.state.value.generation
        holder.value = "   "
        assertNull(holder.state.value.text)
        assertEquals(
            beforeBlank + 1L, holder.state.value.generation
        )
    }

    // F1: the Settings local notice (same banner)
    // caps at setNotice; the generation-guarded clear
    // still matches the shown (capped) text.
    @Test
    fun backupNoticeCaps() {
        val transfer = BackupTransferState()
        transfer.setNotice("n".repeat(100_000))
        val shown = transfer.notice.value
        assertEquals(MAX_ERROR_DETAIL_CHARS, shown!!.length)
        assertTrue(shown.endsWith("\u2026"))
        transfer.clearNoticeIfCurrent(
            shown, transfer.noticeGeneration.value
        )
        assertNull(transfer.notice.value)
        transfer.setNotice("Backup saved successfully.")
        assertEquals(
            "Backup saved successfully.", transfer.notice.value
        )
    }

    // F1: a legacy/corrupt persisted sync warning is
    // capped on read; blank reads as no warning.
    @Test
    fun peekSyncWarningCapsLegacyValue() {
        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance(),
            appContext = context
        )
        val prefs = context.getSharedPreferences(
            "one_crore_sync_warnings", Context.MODE_PRIVATE
        )
        prefs.edit().putString(
            "r37_user", "w".repeat(100_000)
        ).apply()
        val warning = repo.peekSyncWarning("r37_user")
        assertEquals(MAX_ERROR_DETAIL_CHARS, warning!!.length)
        assertTrue(warning.endsWith("\u2026"))
        prefs.edit().putString(
            "r37_user", " ".repeat(100_000)
        ).apply()
        assertNull(repo.peekSyncWarning("r37_user"))
        prefs.edit().putString(
            "r37_user", "1 day record(s) are damaged"
        ).apply()
        assertEquals(
            "1 day record(s) are damaged",
            repo.peekSyncWarning("r37_user")
        )
    }

    // F2: numeric raw-growth cap — at-cap and in-cap
    // pastes accepted (existing take-truncation and
    // over-max wording then apply), growth past 32
    // refused whole, shortening always allowed.
    @Test
    fun numericRawGrowthCap() {
        assertEquals(32, MAX_NUMERIC_INPUT_RAW_CHARS)
        val current = "2600"
        assertTrue(
            acceptCappedInput(
                "9".repeat(MAX_NUMERIC_INPUT_RAW_CHARS),
                current, MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        // In-cap 20-digit paste still reaches the
        // field, where take(12) + over-max error apply.
        assertTrue(
            acceptCappedInput(
                "9".repeat(20), current,
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "9".repeat(MAX_NUMERIC_INPUT_RAW_CHARS + 1),
                current, MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        assertFalse(
            acceptCappedInput(
                "9".repeat(1_000_000), current,
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        // Urdu-digit entry judged on raw length,
        // same length as ASCII: accepted.
        assertTrue(
            acceptCappedInput(
                "\u06F2\u06F6\u06F0\u06F0", current,
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        // Shortening / same-length from an over-cap
        // held value always works (anti-freeze).
        val overCap = "9".repeat(50)
        assertTrue(
            acceptCappedInput(
                overCap.dropLast(1), overCap,
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
        assertTrue(
            acceptCappedInput(
                "8".repeat(overCap.length), overCap,
                MAX_NUMERIC_INPUT_RAW_CHARS
            )
        )
    }

    // F2: normalizeYearsInput output is byte-identical
    // to the old map/filter/join/take pipeline for
    // every shape, including huge pastes (collect-
    // then-stop only skips work past the 12th survivor).
    @Test
    fun normalizeYearsInputUnchanged() {
        fun oldPipeline(raw: String): String =
            GroupLogic.normalizeDigitInput(raw)
                .map { ch ->
                    if (ch == ',' || ch == '\u066B') '.' else ch
                }
                .filter { it.isDigit() || it == '.' }
                .joinToString("")
                .take(12)
        val samples = listOf(
            "", "1,5", "1\u066B5", "\u0661,\u0665", "10.54",
            "\uFF11\uFF12.\uFF15", "abc", " 2 . 5 ", "..5",
            "1,2,3", "\u06F1\u06F0.\u06F5\u06F4",
            "\u0967.\u096B", "9".repeat(100_000),
            // Round 61 refuse-whole: letter paste no
            // longer yields the old pipeline's 1.5
            // (asserted separately below).
            " ".repeat(100_000),
            "1" + " ".repeat(100_000) + "5"
        )
        for (sample in samples) {
            assertEquals(
                oldPipeline(sample), normalizeYearsInput(sample)
            )
        }
        assertEquals(
            "", normalizeYearsInput("x".repeat(100_000) + "1,5")
        )
    }

    // F2: acceptNameInput outcomes are unchanged for
    // every shape; only the judgement order moved
    // (raw cap before trim, so a whitespace mega-paste
    // is refused on length without being trimmed).
    @Test
    fun acceptNameInputUnchanged() {
        fun oldRule(
            candidate: String,
            current: String,
            maxTrimmedLength: Int
        ): Boolean =
            candidate.length < current.length ||
                (candidate.trim().length <= maxTrimmedLength &&
                    (candidate.length <= MAX_NAME_INPUT_CHARS ||
                        candidate.length <= current.length))
        val stored = " ".repeat(300) + "a".repeat(70)
        val cases = listOf(
            Triple("Ali Raza", "", 60),
            Triple("  Ali Raza  ", "", 60),
            Triple(" ".repeat(100_000) + "Ali", "", 60),
            Triple(
                " ".repeat(MAX_NAME_INPUT_CHARS - 3) + "Ali",
                "", 60
            ),
            Triple(
                " ".repeat(MAX_NAME_INPUT_CHARS - 2) + "Ali",
                "", 60
            ),
            Triple("a".repeat(61), "", 60),
            Triple("a".repeat(80), "", 80),
            Triple("a".repeat(81), "", 80),
            Triple(stored.dropLast(1), stored, 60),
            Triple(stored, stored, 60),
            Triple(
                " ".repeat(300) + "b".repeat(60), stored, 60
            ),
            Triple(
                " ".repeat(300) + "b".repeat(61), stored, 60
            ),
            Triple("", "Ali", 60),
            Triple("Ali", "Ali", 60)
        )
        for ((candidate, current, max) in cases) {
            assertEquals(
                oldRule(candidate, current, max),
                acceptNameInput(candidate, current, max)
            )
        }
    }

    // F2 (UI): mega-pastes into Setup years/daily are
    // refused whole — previous values stay, no error
    // state is manufactured by the refused paste.
    @Test
    fun setupNumericMegaPasteRefused() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "Ali",
                    initialDailyTarget = 2600,
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("setup_years_input")
            .performTextReplacement("9".repeat(5_000))
        composeTestRule.onNodeWithTag("setup_daily_input")
            .performTextReplacement("9".repeat(5_000))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("10.54").assertExists()
        composeTestRule.onNodeWithText("2600").assertExists()
        composeTestRule
            .onNodeWithText("Maximum is 10,000,000 per day.")
            .assertDoesNotExist()
        composeTestRule
            .onNodeWithText("999999999999")
            .assertDoesNotExist()
    }

    // F2 (UI): an in-cap over-long daily paste keeps
    // the existing behaviour exactly — take(12)
    // truncation plus the named over-max error.
    @Test
    fun setupDailyInCapPasteKeepsOverMaxError() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "Ali",
                    initialDailyTarget = 2600,
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("setup_daily_input")
            .performTextReplacement("9".repeat(20))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("999999999999")
            .assertExists()
        composeTestRule
            .onNodeWithText("Maximum is 10,000,000 per day.")
            .assertExists()
    }
}
