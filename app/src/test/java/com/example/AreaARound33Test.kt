package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.ui.DownloadObservationClaim
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.customCounterCapMessage
import com.example.ui.persistedTodayForCap
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.CustomCounterDetailScreen
import com.example.ui.screens.CustomCountersScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.SettingsScreen
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import com.example.update.UpdateDownloadCompleteReceiver
import com.example.update.UpdateSource
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

// Round 33 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound33Test {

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
        FirebaseAuth.getInstance().signOut()
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        AppUpdateManager.setUpdateSourceOverrideForTest(null)
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    private fun viewModel(userId: String): MainViewModel {
        val now = System.currentTimeMillis()
        return MainViewModel(
            repository = DuroodRepository(
                localDb = db,
                firestore = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context
            ),
            currentUserId = userId,
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
    }

    private fun awaitTrue(
        what: String,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(20L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue(
            "Timed out waiting for: $what", condition()
        )
    }

    private fun updateInfo(versionCode: Int) =
        AppUpdateInfo(
            versionCode = versionCode,
            versionName = "v$versionCode",
            downloadUrl = "https://example.com/a.apk",
            changelog = "notes"
        )

    // F1: fetch failure is not proven no-update; only
    // a remote answer at/below installed is. A failed
    // fetch keeps a cached update.
    @Test
    fun updateCheckOutcomeDistinguishesFetchFailure() =
        runBlocking {
            var remote: AppUpdateInfo? = updateInfo(100)
            AppUpdateManager.setUpdateSourceOverrideForTest(
                object : UpdateSource {
                    override suspend fun fetchLatestRelease():
                        AppUpdateInfo? = remote
                }
            )
            val noUpdate = AppUpdateManager
                .checkForUpdateWithOutcome(context, 149)
            assertEquals(
                AppUpdateManager.UpdateCheckOutcome.NO_UPDATE,
                noUpdate.outcome
            )
            assertNull(noUpdate.update)

            remote = null
            val failed = AppUpdateManager
                .checkForUpdateWithOutcome(context, 149)
            assertEquals(
                AppUpdateManager.UpdateCheckOutcome
                    .FETCH_FAILED,
                failed.outcome
            )
            assertNull(failed.update)

            remote = updateInfo(200)
            val available = AppUpdateManager
                .checkForUpdateWithOutcome(context, 149)
            assertEquals(
                AppUpdateManager.UpdateCheckOutcome
                    .UPDATE_AVAILABLE,
                available.outcome
            )
            assertEquals(200, available.update?.versionCode)

            remote = null
            val failedWithCache = AppUpdateManager
                .checkForUpdateWithOutcome(context, 149)
            assertEquals(
                AppUpdateManager.UpdateCheckOutcome
                    .FETCH_FAILED,
                failedWithCache.outcome
            )
            assertEquals(
                200, failedWithCache.update?.versionCode
            )
            Unit
        }

    // F2: one observation claim — the overlapping
    // resume/start is refused until release.
    // (Round 34 Area A F4: owner-token API.)
    @Test
    fun downloadObservationClaimSingleOwner() {
        val claim = DownloadObservationClaim()
        val token = claim.tryClaim()
        assertNotNull(token)
        assertNull(claim.tryClaim())
        assertTrue(claim.isClaimed())
        assertTrue(claim.release(token!!))
        assertFalse(claim.isClaimed())
        assertNotNull(claim.tryClaim())
    }

    // F3: pending-id clear is snapshot-fenced — a
    // fresh download's id survives a stale clear.
    @Test
    fun pendingIdClearSnapshotFenced() = runBlocking {
        assertTrue(
            AppUpdateManager.shouldClearPendingId(7L, 7L)
        )
        assertFalse(
            AppUpdateManager.shouldClearPendingId(8L, 7L)
        )
        assertFalse(
            AppUpdateManager.shouldClearPendingId(null, 7L)
        )
        AppUpdateManager.setPendingDownloadIdForTest(
            context, 4242L
        )
        AppUpdateManager.clearPendingDownloadIdIfMatches(
            context, 1111L
        )
        assertEquals(
            4242L,
            AppUpdateManager.pendingDownloadIdForTest(context)
        )
        AppUpdateManager.clearPendingDownloadIdIfMatches(
            context, 4242L
        )
        assertNull(
            AppUpdateManager.pendingDownloadIdForTest(context)
        )
        Unit
    }

    // F4: corrupt-typed prefs read as defaults, per
    // read, across the Area A stores.
    @Test
    fun corruptTypedPrefsReadAsDefaults() {
        // Shared helpers directly.
        val probe = context.getSharedPreferences(
            "r33_probe", Context.MODE_PRIVATE
        )
        probe.edit().clear()
            .putString("i", "x")
            .putInt("s", 3)
            .putString("b", "x")
            .putString("l", "x")
            .putString("f", "x")
            .putInt("set", 1)
            .commit()
        assertEquals(9, probe.safeGetInt("i", 9))
        assertEquals("d", probe.safeGetString("s", "d"))
        assertTrue(probe.safeGetBoolean("b", true))
        assertEquals(5L, probe.safeGetLong("l", 5L))
        assertEquals(1.5f, probe.safeGetFloat("f", 1.5f))
        assertTrue(probe.safeGetStringSet("set").isEmpty())

        // Global stats cache (VM init path).
        val stats = context.getSharedPreferences(
            "one_crore_global_stats_cache",
            Context.MODE_PRIVATE
        )
        stats.edit().clear()
            .putString("has_value", "yes")
            .commit()
        assertNull(GlobalStatsCache.getCached(context))
        stats.edit().clear()
            .putBoolean("has_value", true)
            .putString("total_count", "x")
            .putString("fetched_at_millis", "x")
            .commit()
        // Corrupt total/fetched read as 0 -> implausible
        // fetched-at -> null, never a crash.
        assertNull(GlobalStatsCache.getCached(context))

        // Reminder config.
        val reminder = context.getSharedPreferences(
            "one_crore_reminder_schedule_prefs",
            Context.MODE_PRIVATE
        )
        reminder.edit().clear()
            .putBoolean("has_cfg", true)
            .putInt("cfg_user_id", 7)
            .putString("cfg_enabled", "x")
            .putString("cfg_r1_hour", "x")
            .putString("due_slot_1_millis", "x")
            .commit()
        val cfg = ReminderScheduler
            .getSavedScheduleConfig(context)
        assertNotNull(cfg)
        assertNull(cfg?.userId)
        assertEquals(true, cfg?.enabled)
        assertEquals(18, cfg?.r1Hour)

        // Floating counter.
        val floating = context.getSharedPreferences(
            "one_crore_floating_counter_prefs",
            Context.MODE_PRIVATE
        )
        floating.edit().clear()
            .putString(
                "floating_pending_overlay_permission", "x"
            )
            .putString("floating_is_running", "x")
            .commit()
        assertFalse(
            FloatingCounterManager
                .isPendingStartAfterPermission(context)
        )
        assertFalse(
            FloatingCounterManager
                .isPersistedRunning(context)
        )

        // Bridge identity getters.
        val identity = context.getSharedPreferences(
            WidgetAndFloatingBridge.IDENTITY_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        identity.edit()
            .putInt("active_user_id", 3)
            .putString("signed_out", "x")
            .commit()
        assertNull(
            WidgetAndFloatingBridge
                .getStoredActiveUserId(context)
        )
        assertFalse(
            WidgetAndFloatingBridge.isSignedOut(context)
        )
    }

    // F5: date-keyed today for the cap pre-check, and
    // the create-counter cap message.
    @Test
    fun capPreCheckDateKeyed() {
        val today = LocalDate.of(2026, 12, 16)
        val yesterday = today.minusDays(1)
        // Collector still on yesterday, but today's row
        // (allDays) is at the cap: judged at cap.
        assertEquals(
            100_000_000L,
            persistedTodayForCap(
                tapDate = today,
                latestDate = yesterday,
                latestToday = 5L,
                uiDate = yesterday,
                uiToday = 5L,
                allDaysCountForTapDate = 100_000_000L
            )
        )
        // Yesterday at cap, today empty: fresh day.
        assertEquals(
            0L,
            persistedTodayForCap(
                tapDate = today,
                latestDate = yesterday,
                latestToday = 100_000_000L,
                uiDate = today,
                uiToday = 0L,
                allDaysCountForTapDate = null
            )
        )
        assertNull(customCounterCapMessage(999, 1000))
        assertTrue(
            customCounterCapMessage(1000, 1000)
                ?.contains("limit of 1000") == true
        )
    }

    // F5: VM create refuses synchronously at the cap.
    @Test
    fun createCounterCapRefusesSynchronously() {
        val uid = "r33-cap-user"
        runBlocking {
            val dao = db.customCounterDao()
            for (i in 0 until 1000) {
                dao.insertCounterIfUnderCap(
                    CustomCounterEntity(
                        id = "c$i",
                        userId = uid,
                        name = "Counter $i",
                        targetCount = 100L
                    ),
                    1000
                )
            }
        }
        val vm = viewModel(uid)
        val uiCollector = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main.immediate
        ).launch { vm.uiState.collect { } }
        awaitTrue("1000 counters in uiState") {
            vm.uiState.value.customCounters.size == 1000
        }
        assertFalse(
            vm.onCreateCustomCounter("New", 100L)
        )
        awaitTrue("cap status message") {
            vm.uiState.value.statusMessage
                ?.contains("limit of 1000") == true
        }
        uiCollector.cancel()
    }

    // F5: custom-counter amount at cap shows the cap
    // message in the dialog, not "please wait".
    @Test
    fun customCounterCapNoticeHonest() {
        val counter = CustomCounterEntity(
            id = "cap1",
            userId = "u1",
            name = "Istighfar",
            targetCount = 100_000_000L,
            currentCount = 100_000_000L
        )
        composeTestRule.setContent {
            MaterialTheme {
                CustomCounterDetailScreen(
                    counterId = "cap1",
                    uiState = MainUiState(
                        isLoading = false,
                        customCounters = listOf(counter)
                    ),
                    onBack = {},
                    onTapPlusOne = {},
                    onAddCustomAmount = { _, _ -> false },
                    onUpdateCounter =
                        { _, _, _, _ -> false }
                )
            }
        }
        composeTestRule.waitForIdle()
        // Triage C: button sits below the fold in the
        // scrolling detail column; scroll it in, and
        // use text replacement (input injection
        // failed on the dialog field).
        composeTestRule
            .onNodeWithTag("custom_counter_amount_button")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("custom_counter_amount_input")
            .performTextReplacement("10")
        composeTestRule
            .onNodeWithTag(
                "confirm_custom_counter_amount_button"
            )
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Maximum count reached (100,000,000). " +
                "Nothing was added."
        ).assertExists()
    }

    // F6: VM edit/delete refuse under the sign-out
    // fence (Boolean), accept without it.
    @Test
    fun historyAndDeleteBooleanAccepted() {
        val vm = viewModel("r33-fence-user")
        setSignOutInFlightForTest(true)
        assertFalse(
            vm.onEditDayCount("2026-12-15", 10L, 5L)
        )
        assertFalse(vm.onDeleteCustomCounter("c1"))
        setSignOutInFlightForTest(false)
        assertTrue(
            vm.onEditDayCount("2026-12-15", 10L, 5L)
        )
        assertTrue(vm.onDeleteCustomCounter("c1"))
    }

    // F6: refused History edit keeps dialog + input;
    // refused delete keeps its dialog.
    @Test
    fun historyRefusalKeepsDialogs() {
        val today = LocalDate.now()
        val day = DailyCountEntity(
            userId = "u1",
            dateKey = today.toString(),
            count = 100L
        )
        composeTestRule.setContent {
            MaterialTheme {
                HistoryScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        currentDate = today,
                        totalCount = 100L
                    ),
                    historyDays = listOf(day),
                    onEditDayCount = { _, _, _ -> false }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("history_row_${today}")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("edit_day_count_input")
            .performTextReplacement("250")
        composeTestRule
            .onNodeWithTag("save_day_count_button")
            .performClick()
        composeTestRule.waitForIdle()
        // 100 -> 250 is not a reduction; refusal keeps
        // the dialog and typed input.
        composeTestRule.onNodeWithText("250")
            .assertExists()
        composeTestRule
            .onNodeWithTag("edit_day_refused_notice")
            .assertExists()
    }

    @Test
    fun deleteCounterRefusalKeepsDialog() {
        val counter = CustomCounterEntity(
            id = "del1",
            userId = "u1",
            name = "Salawat",
            targetCount = 1000L,
            currentCount = 10L
        )
        composeTestRule.setContent {
            MaterialTheme {
                CustomCountersScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        customCounters = listOf(counter)
                    ),
                    onBack = {},
                    onOpenCounter = {},
                    onCreateCounter = { _, _ -> false },
                    onUpdateCounter =
                        { _, _, _, _, _ -> false },
                    onDeleteCounter = { false }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("custom_counter_delete_del1")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("confirm_delete_custom_counter")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag(
                "delete_custom_counter_refused_notice"
            )
            .assertExists()
        composeTestRule
            .onNodeWithTag("delete_custom_counter_dialog")
            .assertExists()
    }

    // F7: 7001 posts only for a current expected
    // release, uncancelled, same generation.
    @Test
    fun installNotificationFence() {
        fun post(
            expected: Int?,
            installed: Int = 149,
            start: Long = 5L,
            current: Long = 5L,
            cancelled: Boolean = false
        ) = UpdateDownloadCompleteReceiver
            .shouldPostInstallNotification(
                expected, installed, start, current,
                cancelled
            )
        assertTrue(post(150))
        assertFalse(post(null))
        assertFalse(post(149))
        assertFalse(post(140))
        assertFalse(post(150, cancelled = true))
        assertFalse(post(150, current = 6L))
    }

    // F8: zero-read streams fail bounded instead of
    // looping; stream decode still round-trips and
    // the decoded cap refuses during the read.
    @Test
    fun backupZeroReadAndStreamDecode() {
        val zeroStream = object : InputStream() {
            override fun read(): Int = 0
            override fun read(
                b: ByteArray,
                off: Int,
                len: Int
            ): Int = 0
        }
        try {
            BackupCodec.readBackupTextBounded(zeroStream)
            fail("zero-read stream must fail, not loop")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("Could not read") ==
                    true
            )
        }

        // Zero reads in the body, after a valid head.
        val headThenZero = object : InputStream() {
            private var sent = false
            override fun read(): Int = -1
            override fun read(
                b: ByteArray,
                off: Int,
                len: Int
            ): Int {
                if (!sent) {
                    sent = true
                    val head = "{\"app\"".toByteArray()
                    val n = minOf(len, head.size)
                    System.arraycopy(head, 0, b, off, n)
                    return n
                }
                return 0
            }
        }
        try {
            BackupCodec.readBackupTextBounded(headThenZero)
            fail("body zero-read must fail, not loop")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("Could not read") ==
                    true
            )
        }

        val json = "{\"app\":\"1 Crore\",\"version\":2}"
        assertEquals(
            json,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(json.toByteArray())
            )
        )
        // UTF-32LE still decodes through the stream.
        val le32 = byteArrayOf(
            0xFF.toByte(), 0xFE.toByte(), 0, 0
        ) + json.toByteArray(
            java.nio.charset.Charset.forName("UTF-32LE")
        )
        assertEquals(
            json,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(le32)
            )
        )
        // Over the decoded cap: refused.
        val big = "a".repeat(
            BackupCodec.MAX_BACKUP_BYTES + 1
        )
        try {
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(big.toByteArray())
            )
            fail("over-cap backup must be refused")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message?.contains("too large") == true
            )
        }
    }

    // F9 trace: the reminder retract now sits after
    // the identity recheck, gated by this predicate —
    // a switch/sign-out during sync refuses it.
    @Test
    fun syncWorkerRetractIdentityGate() {
        assertTrue(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = "u1",
                expectedUid = "u1",
                signedOut = false,
                deletionInProgress = false
            )
        )
        assertFalse(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = "u2",
                expectedUid = "u1",
                signedOut = false,
                deletionInProgress = false
            )
        )
        assertFalse(
            SyncWorker.shouldRunGroupFlushAfterSync(
                currentUid = null,
                expectedUid = "u1",
                signedOut = true,
                deletionInProgress = false
            )
        )
    }

    // Minor: Restore File disabled while restoring.
    @Test
    fun restoreFileDisabledWhileRestoring() {
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        isRestoringBackup = true,
                        profile = UserProfileEntity(
                            userId = "u1",
                            displayName = "Amina",
                            dailyTarget = 2600,
                            setupCompleted = true
                        )
                    ),
                    onUpdateDisplayName = { true },
                    onUpdatePlan = {},
                    onUpdateReminders = { _, _, _, _, _ -> },
                    onSyncNow = {},
                    onClearStatusMessage = {},
                    onExportBackupJson = { com.example.data.DuroodRepository.ExportOutcome("{}") },
                    onRestoreBackupJson = { true },
                    onDeleteAccount = {},
                    userEmail = "amina@example.com",
                    hasPasswordLinkedOverride = false,
                    backupTransferState = BackupTransferState()
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("settings_restore_backup_button")
            .assertIsNotEnabled()
    }

    // Minor: Run in background escapes the preparing
    // phase too (Later stays disabled there).
    @Test
    fun runInBackgroundWhilePreparing() {
        var minimised = false
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = updateInfo(150),
                    isPreparing = true,
                    isDownloading = false,
                    downloadProgress = null,
                    downloadStatusText = "Syncing...",
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null,
                    forcedEscapeAvailable = false,
                    onUpdateNow = {},
                    onDismiss = {},
                    onMinimiseDownload = {
                        minimised = true
                    },
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("update_later_button")
            .assertIsNotEnabled()
        composeTestRule
            .onNodeWithTag("update_minimise_download_button")
            .assertIsEnabled()
            .performClick()
        assertTrue(minimised)
    }
}
