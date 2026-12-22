package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupFileWriter
import com.example.ui.screens.MAX_NAME_INPUT_CHARS
import com.example.ui.screens.MAX_YEARS_INPUT_CHARS
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.acceptNameInput
import com.example.ui.screens.normalizeYearsInput
import com.example.update.AppUpdateManager
import com.example.update.DriveVersionJsonUpdateSource
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 35 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound35Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() = runBlocking {
        AppUpdateManager.setPendingDownloadIdForTest(
            context, null
        )
        Unit
    }

    /** Stream that returns 0 for every read. */
    private fun zeroStream(): InputStream =
        object : InputStream() {
            override fun read(): Int = 0
            override fun read(
                b: ByteArray,
                off: Int,
                len: Int
            ): Int = 0
        }

    /** Zero-reads [zeros] times, then serves [data]. */
    private fun zeroThenDataStream(
        zeros: Int,
        data: ByteArray
    ): InputStream = object : InputStream() {
        private var remainingZeros = zeros
        private val delegate = ByteArrayInputStream(data)
        override fun read(): Int = delegate.read()
        override fun read(
            b: ByteArray,
            off: Int,
            len: Int
        ): Int {
            if (remainingZeros > 0) {
                remainingZeros--
                return 0
            }
            return delegate.read(b, off, len)
        }
    }

    // F1: a huge versionName/changelog inside the
    // 256KB body cap is truncated at parse, so the
    // dialog's Later / Update now (and the forced
    // escape) are never buried under it. Normal
    // values pass through untouched; forced stays.
    @Test
    fun updateTextCappedAtParse() {
        val hugeName = "v" + "9".repeat(50_000)
        val hugeLog = "x".repeat(200_000) // Round 39 input bound: whole JSON must fit MAX_VERSION_JSON_BYTES
        val json = """{"versionCode":200,""" +
            """"versionName":"$hugeName",""" +
            """"apkUrl":"https://example.com/a.apk",""" +
            """"changelog":"$hugeLog","isForced":true}"""
        val parsed = DriveVersionJsonUpdateSource
            .parseVersionJson(json)
        assertNotNull(parsed)
        assertEquals(
            DriveVersionJsonUpdateSource
                .MAX_VERSION_NAME_CHARS,
            parsed!!.versionName.length
        )
        assertTrue(parsed.versionName.endsWith("\u2026"))
        assertEquals(
            DriveVersionJsonUpdateSource
                .MAX_CHANGELOG_CHARS,
            parsed.changelog.length
        )
        assertTrue(parsed.changelog.endsWith("\u2026"))
        assertTrue(parsed.isForced)

        val normal = DriveVersionJsonUpdateSource
            .parseVersionJson(
                """{"versionCode":200,""" +
                    """"versionName":"2.0",""" +
                    """"apkUrl":"https://example.com/a.apk",""" +
                    """"changelog":"Bug fixes."}"""
            )
        assertEquals("2.0", normal?.versionName)
        assertEquals("Bug fixes.", normal?.changelog)

        // Exactly at the cap: untouched, no ellipsis.
        val atCap = "a".repeat(
            DriveVersionJsonUpdateSource
                .MAX_CHANGELOG_CHARS
        )
        assertEquals(
            atCap,
            DriveVersionJsonUpdateSource.capUpdateText(
                atCap,
                DriveVersionJsonUpdateSource
                    .MAX_CHANGELOG_CHARS
            )
        )
        // A cut landing inside a surrogate pair does
        // not leave a dangling half.
        val emoji = "a".repeat(98) + "\uD83D\uDE00" +
            "b".repeat(50)
        val cut = DriveVersionJsonUpdateSource
            .capUpdateText(emoji, 100)
        assertEquals(99, cut.length)
        assertFalse(
            cut.dropLast(1).last().isHighSurrogate()
        )
    }

    // F2: Setup years shares the Settings
    // normalization — comma / Arabic decimal
    // separator means 1.5 years, not 15.
    @Test
    fun setupYearsCommaDecimal() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "ZainabTest",
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("setup_years_input")
            .performTextReplacement("1,5")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("1.5").assertExists()
        composeTestRule.onNodeWithText("15")
            .assertDoesNotExist()

        composeTestRule.onNodeWithTag("setup_years_input")
            .performTextReplacement("2\u066B5")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("2.5").assertExists()
    }

    // F3: zero-read streams terminate in both
    // bounded readers (fetch failure / honest
    // throw), and a few zero reads before real
    // data still succeed.
    @Test
    fun zeroReadStreamsTerminate() {
        assertNull(
            DriveVersionJsonUpdateSource.readBoundedUtf8(
                zeroStream()
            )
        )
        val body = """{"versionCode":200}"""
        assertEquals(
            body,
            DriveVersionJsonUpdateSource.readBoundedUtf8(
                zeroThenDataStream(
                    5, body.toByteArray(Charsets.UTF_8)
                )
            )
        )

        val thrown = runCatching {
            BackupFileWriter.readBounded(zeroStream(), 1024)
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)

        val data = byteArrayOf(1, 2, 3, 4)
        assertTrue(
            BackupFileWriter.readBounded(
                zeroThenDataStream(5, data), 1024
            ).contentEquals(data)
        )
    }

    // F4: the vanished-row and STATUS_FAILED paths
    // clear the persisted id through the same
    // snapshot fence as the invalid-APK path — a
    // newer download's id is never cleared by an
    // older generation finishing late.
    @Test
    fun pendingIdClearIsSnapshotFenced() = runBlocking {
        AppUpdateManager.setPendingDownloadIdForTest(
            context, 222L
        )
        // Older generation (111) fails late: the
        // newer id stands.
        AppUpdateManager.clearPendingDownloadIdIfMatches(
            context, 111L
        )
        assertEquals(
            222L,
            AppUpdateManager.pendingDownloadIdForTest(
                context
            )
        )
        // The owning generation clears its own id.
        AppUpdateManager.clearPendingDownloadIdIfMatches(
            context, 222L
        )
        assertNull(
            AppUpdateManager.pendingDownloadIdForTest(
                context
            )
        )
        Unit
    }

    // F5: a widget/announcement intent (no code)
    // keeps an unconsumed verification code; a new
    // code replaces it.
    @Test
    fun verificationCodeSurvivesCodelessIntent() {
        assertEquals(
            "CODE_1",
            nextPendingVerificationCode("CODE_1", null)
        )
        assertEquals(
            "CODE_2",
            nextPendingVerificationCode("CODE_1", "CODE_2")
        )
        assertNull(nextPendingVerificationCode(null, null))
        assertEquals(
            "CODE_1",
            nextPendingVerificationCode(null, "CODE_1")
        )
    }

    // F6: years input is length-capped (a huge
    // paste stays finite and bounded) and name
    // fields reject unbounded whitespace growth
    // while shortening / normal typing still work.
    @Test
    fun inputLengthCaps() {
        val hugeYears = normalizeYearsInput(
            "9".repeat(100_000)
        )
        assertEquals(MAX_YEARS_INPUT_CHARS, hugeYears.length)
        assertTrue(hugeYears.toDouble().isFinite())
        assertEquals("1.5", normalizeYearsInput("1,5"))
        assertEquals("10.54", normalizeYearsInput("10.54"))

        // Whitespace paste into an empty name field:
        // trimmed length is tiny, raw is not — refused.
        assertFalse(
            acceptNameInput(
                " ".repeat(100_000) + "Ali", "", 60
            )
        )
        // Normal name, and a name with reasonable
        // surrounding whitespace: accepted.
        assertTrue(acceptNameInput("Ali Raza", "", 60))
        assertTrue(
            acceptNameInput("  Ali Raza  ", "", 60)
        )
        // Growth past the raw cap refused; at the
        // cap accepted.
        assertTrue(
            acceptNameInput(
                " ".repeat(MAX_NAME_INPUT_CHARS - 3) + "Ali",
                "",
                60
            )
        )
        assertFalse(
            acceptNameInput(
                " ".repeat(MAX_NAME_INPUT_CHARS - 2) + "Ali",
                "",
                60
            )
        )
        // Over-trimmed-limit growth still refused.
        assertFalse(
            acceptNameInput("a".repeat(61), "", 60)
        )
        // Shortening an over-limit stored name is
        // always allowed (anti-freeze), even above
        // the raw cap.
        val stored = " ".repeat(300) + "a".repeat(70)
        assertTrue(
            acceptNameInput(stored.dropLast(1), stored, 60)
        )
        // Counter-name limit (80) honoured.
        assertTrue(
            acceptNameInput("a".repeat(80), "", 80)
        )
        assertFalse(
            acceptNameInput("a".repeat(81), "", 80)
        )
    }

    // F6 (UI): a whitespace mega-paste into the
    // Setup name field is refused whole — the
    // field keeps its previous value.
    @Test
    fun setupNameWhitespacePasteRefused() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "ZainabTest",
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("setup_name_input")
            .performTextReplacement(
                " ".repeat(5_000) + "Ali"
            )
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("ZainabTest")
            .assertExists()
    }
}
