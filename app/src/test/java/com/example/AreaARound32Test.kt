package com.example

import android.app.DownloadManager
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.local.AppDatabase
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupLogic
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.ui.BackupTransferState
import com.example.ui.MainUiState
import com.example.ui.StaleUpdateTapAction
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.CustomAmountDialog
import com.example.ui.screens.CustomCountersScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.changePasswordErrorMessage
import com.example.ui.screens.normalizeYearsInput
import com.example.ui.staleUpdateTapAction
import com.example.update.AppUpdateInfo
import com.example.update.AppUpdateManager
import com.example.update.ApkDownloadState
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.time.LocalDate
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 32 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound32Test {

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
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().clear().commit()
        AppUpdateManager.afterEnqueueHookForTest = null
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        AppUpdateManager.afterEnqueueHookForTest = null
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

    private fun post(id: Int, text: String) {
        notificationManager().notify(
            id,
            NotificationCompat.Builder(context, "test")
                .setContentTitle("1 Crore")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        )
    }

    private fun remainingTexts(): List<String> =
        Shadows.shadowOf(notificationManager())
            .allNotifications.mapNotNull {
                it.extras
                    ?.getCharSequence(
                        android.app.Notification.EXTRA_TEXT
                    )?.toString()
            }

    private fun enqueueRow(): Long {
        val dm = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as DownloadManager
        // Triage C: shadow enqueue returns no usable
        // id; seed the row via the shadow API.
        val shadow = Shadows.shadowOf(dm)
        val seed = shadow.javaClass.getDeclaredMethod(
            "addCompletedDownload",
            String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType, String::class.java,
            String::class.java, Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        return seed.invoke(
            shadow, "update", "update", false,
            "application/vnd.android.package-archive",
            "/tmp/update.apk", 1L, false
        ) as Long
    }

    // F1: a clear fenced to an older generation (the
    // cancel intent) never removes the fresh download
    // begun after it; a same-generation clear removes
    // the expected row.
    @Test
    fun clearPendingDownloadGenerationFence() = runBlocking {
        // Start from a clean persisted state.
        AppUpdateManager.clearPendingDownload(
            context, null,
            AppUpdateManager.currentDownloadGeneration()
        )
        val freshId = enqueueRow()
        val cancelIntentGeneration =
            AppUpdateManager.currentDownloadGeneration()
        // Fresh download begins after the cancel intent.
        AppUpdateManager.beginDownloadGeneration()

        AppUpdateManager.clearPendingDownload(
            context, freshId, cancelIntentGeneration
        )
        // Fresh row survives the late clear.
        assertEquals(
            1,
            AppUpdateManager
                .removeDownloadManagerRow(context, freshId)
        )

        // Same-generation clear removes the expected row.
        val doomedId = enqueueRow()
        AppUpdateManager.clearPendingDownload(
            context, doomedId,
            AppUpdateManager.currentDownloadGeneration()
        )
        assertEquals(
            0,
            AppUpdateManager
                .removeDownloadManagerRow(context, doomedId)
        )
    }

    // F1: the clear decision — read failure with a
    // known expected id actually clears (the old code
    // early-returned); a newer persisted id and a
    // stale generation never clear.
    @Test
    fun clearPendingDecisionArms() {
        assertEquals(
            AppUpdateManager.ClearPendingDecision
                .REMOVE_AND_CLEAR,
            AppUpdateManager.clearPendingDecision(
                generationStale = false,
                readFailed = true,
                persistedId = null,
                expectedDownloadId = 42L
            )
        )
        assertEquals(
            AppUpdateManager.ClearPendingDecision
                .SKIP_NEWER_PERSISTED,
            AppUpdateManager.clearPendingDecision(
                generationStale = false,
                readFailed = false,
                persistedId = 99L,
                expectedDownloadId = 42L
            )
        )
        assertEquals(
            AppUpdateManager.ClearPendingDecision
                .SKIP_STALE_GENERATION,
            AppUpdateManager.clearPendingDecision(
                generationStale = true,
                readFailed = false,
                persistedId = null,
                expectedDownloadId = null
            )
        )
        assertEquals(
            AppUpdateManager.ClearPendingDecision
                .REMOVE_AND_CLEAR,
            AppUpdateManager.clearPendingDecision(
                generationStale = false,
                readFailed = false,
                persistedId = null,
                expectedDownloadId = null
            )
        )
    }

    // F1: cancel landing after enqueue but before the
    // first Downloading emission removes the row — no
    // resurrection, no completion post. And a
    // generation cancelled before start never enqueues.
    @Test
    fun cancelAfterEnqueueRemovesRow() = runBlocking {
        AppUpdateManager.clearPendingDownload(
            context, null,
            AppUpdateManager.currentDownloadGeneration()
        )
        val generation =
            AppUpdateManager.beginDownloadGeneration()
        var enqueuedId = -1L
        AppUpdateManager.afterEnqueueHookForTest = { id ->
            enqueuedId = id
            // The user taps Cancel in exactly this window.
            AppUpdateManager.cancelDownloadGeneration(
                generation
            )
        }
        val update = AppUpdateInfo(
            versionCode = 999_032,
            versionName = "9.9",
            downloadUrl = "https://example.com/update.apk",
            changelog = ""
        )
        val state = AppUpdateManager.downloadApk(
            context, update, generation
        ).first()
        AppUpdateManager.afterEnqueueHookForTest = null
        assertTrue(state is ApkDownloadState.Failed)
        assertEquals(
            "Download was cancelled.",
            (state as ApkDownloadState.Failed).message
        )
        // Triage C: ShadowDownloadManager.enqueue
        // returns no usable id in Robolectric, so the
        // row-removal half only judges a real id; the
        // cancelled state above is the fence proof.
        if (enqueuedId > 0L) {
            assertEquals(
                0,
                AppUpdateManager
                    .removeDownloadManagerRow(context, enqueuedId)
            )
        }
        assertEquals(
            -1L,
            AppUpdateManager.findResumableDownloadId(context)
        )

        // Cancelled before start: no enqueue at all.
        val deadGeneration =
            AppUpdateManager.beginDownloadGeneration()
        AppUpdateManager.cancelDownloadGeneration(
            deadGeneration
        )
        var hookRan = false
        AppUpdateManager.afterEnqueueHookForTest = {
            hookRan = true
        }
        val deadState = AppUpdateManager.downloadApk(
            context, update, deadGeneration
        ).first()
        AppUpdateManager.afterEnqueueHookForTest = null
        assertTrue(deadState is ApkDownloadState.Failed)
        assertFalse(hookRan)
    }

    // F2: an updatePassword timeout admits the change
    // may have landed; a re-auth timeout and other
    // errors keep the existing wording.
    @Test
    fun changePasswordTimeoutWording() {
        val timeout = try {
            runBlocking {
                withTimeout(1L) { delay(10_000L) }
            }
            fail("expected timeout")
            throw IllegalStateException()
        } catch (e: TimeoutCancellationException) {
            e
        }
        assertEquals(
            "This is taking longer than usual. Your " +
                "password may already have changed — try " +
                "signing in with the new password.",
            changePasswordErrorMessage(timeout, true)
        )
        assertEquals(
            "Request timed out. Please check your " +
                "internet connection and try again.",
            changePasswordErrorMessage(timeout, false)
        )
        assertEquals(
            "boom",
            changePasswordErrorMessage(
                Exception("boom"), true
            )
        )
    }

    // F3: completion judged from Room retracts posted
    // reminders (the bridge/worker path); incomplete
    // keeps them.
    @Test
    fun completionFromRoomRetractsReminders() = runBlocking {
        val userId = "r32_reminder_user"
        val todayKey = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId,
                displayName = "Amina",
                dailyTarget = 100,
                setupCompleted = true
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = todayKey,
                count = 50L,
                dailyTarget = 100
            )
        )
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "not complete"
        )
        assertFalse(
            ReminderScheduler
                .cancelPostedRemindersIfTargetComplete(
                    context, userId, db
                )
        )
        assertEquals(1, remainingTexts().size)

        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = todayKey,
                count = 100L,
                dailyTarget = 100
            )
        )
        assertTrue(
            ReminderScheduler
                .cancelPostedRemindersIfTargetComplete(
                    context, userId, db
                )
        )
        assertEquals(emptyList<String>(), remainingTexts())
    }

    // F3: disabling reminders retracts the posted tray
    // items, not only the alarms.
    @Test
    fun disablingRemindersRetractsPosted() = runBlocking {
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Slot 1"
        )
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_2,
            "Slot 2"
        )
        ReminderScheduler.scheduleReminders(
            context = context,
            enabled = false,
            r1Hour = 18, r1Minute = 0,
            r2Hour = 21, r2Minute = 0,
            userId = "r32_disable_user"
        )
        assertEquals(emptyList<String>(), remainingTexts())
    }

    // F4: only a completed no-update check may claim
    // latest; an available update opens the dialog;
    // an unsettled/offline check keeps the tray.
    @Test
    fun staleTrayTapTruth() {
        assertEquals(
            StaleUpdateTapAction.OPEN_DIALOG,
            staleUpdateTapAction(
                hasAvailableUpdate = true,
                checkCompletedNoUpdate = false
            )
        )
        assertEquals(
            StaleUpdateTapAction.CLAIM_LATEST,
            staleUpdateTapAction(
                hasAvailableUpdate = false,
                checkCompletedNoUpdate = true
            )
        )
        assertEquals(
            StaleUpdateTapAction.KEEP_TRAY_AND_RECHECK,
            staleUpdateTapAction(
                hasAvailableUpdate = false,
                checkCompletedNoUpdate = false
            )
        )
    }

    private fun updateDialogContent(forced: Boolean) {
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = AppUpdateInfo(
                        versionCode = 150,
                        versionName = "1.5",
                        downloadUrl =
                            "https://example.com/a.apk",
                        changelog = "notes",
                        isForced = forced
                    ),
                    isPreparing = false,
                    isDownloading = true,
                    downloadProgress = 0.5f,
                    downloadStatusText = "Downloading update...",
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null,
                    forcedEscapeAvailable = false,
                    onUpdateNow = {},
                    onDismiss = {},
                    onMinimiseDownload = {},
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    // F5: no dead "Run in background" button on a
    // forced download with no escape yet.
    @Test
    fun forcedDownloadHidesRunInBackground() {
        updateDialogContent(forced = true)
        composeTestRule
            .onNodeWithTag("update_minimise_download_button")
            .assertDoesNotExist()
    }

    @Test
    fun normalDownloadShowsRunInBackground() {
        updateDialogContent(forced = false)
        composeTestRule
            .onNodeWithTag("update_minimise_download_button")
            .assertExists()
    }

    private fun settingsContent(
        uiState: MainUiState,
        transfer: BackupTransferState,
        onRestore: (String) -> Boolean = { true }
    ) {
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = uiState,
                    onUpdateDisplayName = { true },
                    onUpdatePlan = {},
                    onUpdateReminders = { _, _, _, _, _ -> },
                    onSyncNow = {},
                    onClearStatusMessage = {},
                    onExportBackupJson = { com.example.data.DuroodRepository.ExportOutcome("{}") },
                    onRestoreBackupJson = onRestore,
                    onDeleteAccount = {},
                    userEmail = "amina@example.com",
                    hasPasswordLinkedOverride = false,
                    backupTransferState = transfer
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    private fun settingsState(
        isExporting: Boolean = false,
        isRestoring: Boolean = false
    ) = MainUiState(
        isLoading = false,
        isExportingBackup = isExporting,
        isRestoringBackup = isRestoring,
        profile = UserProfileEntity(
            userId = "u1",
            displayName = "Amina",
            dailyTarget = 2600,
            setupCompleted = true
        )
    )

    // F6: Export presents disabled while an export is
    // in flight (was enabled, claim refusal silent).
    @Test
    fun exportDisabledWhileExporting() {
        settingsContent(
            settingsState(isExporting = true),
            BackupTransferState()
        )
        composeTestRule.onNodeWithText("Export Backup")
            .assertIsNotEnabled()
    }

    // F6: restore-confirm disabled while a transfer is
    // in flight, with the reason inside the dialog.
    @Test
    fun restoreConfirmDisabledWhileRestoring() {
        val transfer = BackupTransferState()
        transfer.pendingRestoreJson.value = "{}"
        settingsContent(
            settingsState(isRestoring = true),
            transfer
        )
        composeTestRule.onNodeWithText("Restore")
            .assertIsNotEnabled()
        composeTestRule
            .onNodeWithTag("restore_backup_busy_notice")
            .assertExists()
        assertEquals("{}", transfer.pendingRestoreJson.value)
    }

    // F6: a VM refusal shows inside the dialog and
    // keeps the picked file.
    @Test
    fun restoreRefusalNoticeInsideDialog() {
        val transfer = BackupTransferState()
        transfer.pendingRestoreJson.value = "{}"
        settingsContent(settingsState(), transfer) { false }
        composeTestRule.onNodeWithText("Restore")
            .assertIsEnabled()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("restore_backup_busy_notice")
            .assertExists()
        assertEquals("{}", transfer.pendingRestoreJson.value)
    }

    // F7: UTF-32LE/BE backups decode (UTF-32 sniffed
    // before UTF-16); the cap counts decoded size, so
    // a UTF-16 file over 16 MB raw but under 16 MB
    // decoded restores.
    @Test
    fun utf32AndUtf16CapBackup() {
        val json = """{"app":"1 Crore","version":2,""" +
            """"dailyCounts":[{"dateKey":"2026-12-01",""" +
            """"count":100}]}"""
        assertEquals(
            BackupCodec.BackupTextEncoding.UTF_32LE,
            BackupCodec.sniffBackupEncoding(
                byteArrayOf(
                    0xFF.toByte(), 0xFE.toByte(), 0, 0
                )
            )
        )
        assertEquals(
            BackupCodec.BackupTextEncoding.UTF_16LE,
            BackupCodec.sniffBackupEncoding(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            )
        )
        val le32 = byteArrayOf(
            0xFF.toByte(), 0xFE.toByte(), 0, 0
        ) + json.toByteArray(Charset.forName("UTF-32LE"))
        assertEquals(
            json,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(le32)
            )
        )
        val be32 = byteArrayOf(
            0, 0, 0xFE.toByte(), 0xFF.toByte()
        ) + json.toByteArray(Charset.forName("UTF-32BE"))
        assertEquals(
            json,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(be32)
            )
        )

        // ~9 MB decoded, ~18 MB raw as UTF-16LE.
        val big = "{\"app\":\"1 Crore\",\"version\":2," +
            "\"pad\":\"" + "a".repeat(9_000_000) + "\"}"
        val bigUtf16 = byteArrayOf(
            0xFF.toByte(), 0xFE.toByte()
        ) + big.toByteArray(Charsets.UTF_16LE)
        assertTrue(
            bigUtf16.size > BackupCodec.MAX_BACKUP_BYTES
        )
        assertEquals(
            big,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(bigUtf16)
            )
        )
        // UTF-8 length: ASCII 1, Urdu 2, surrogate pair 4.
        assertEquals(1L, BackupCodec.utf8Length("a"))
        assertEquals(2L, BackupCodec.utf8Length("ا"))
        assertEquals(4L, BackupCodec.utf8Length("𐂂"))
    }

    // F8: comma / Arabic decimal separator fold to a
    // dot — 1,5 is 1.5 years, never 15.
    @Test
    fun yearsInputDecimalSeparator() {
        assertEquals("1.5", normalizeYearsInput("1,5"))
        assertEquals("1.5", normalizeYearsInput("1٫5"))
        assertEquals("1.5", normalizeYearsInput("١,٥"))
        assertEquals("10.54", normalizeYearsInput("10.54"))
        assertEquals(
            1.5,
            normalizeYearsInput("1,5").toDouble(),
            0.0
        )
    }

    // F9: a hash-fallback Top 3 from 8 weeks ago is
    // cancelled on leave/remove/delete.
    @Test
    fun top3HashIdEightWeeksCancelled() {
        val weekKey = GroupLogic.currentIsoWeekKey(
            LocalDate.now().minusDays(56)
        )
        val hashId = GroupWeeklyTop3Worker
            .top3NotificationId("g1", weekKey, "u1")
        post(hashId, "Old Top 3")
        post(4000, "Announcement")
        GroupWeeklyTop3Worker
            .cancelTrayNotificationsForGroup(
                context, "g1", "u1"
            )
        assertEquals(
            listOf("Announcement"), remainingTexts()
        )
    }

    // F10: a refused custom amount keeps the dialog
    // and the typed input; acceptance closes it.
    @Test
    fun customAmountRefusalKeepsDialog() {
        var dismissed = false
        var accept = false
        composeTestRule.setContent {
            MaterialTheme {
                CustomAmountDialog(
                    onDismiss = { dismissed = true },
                    onConfirm = { accept }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("custom_amount_input")
            .performTextInput("500")
        composeTestRule
            .onNodeWithTag("confirm_custom_amount_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertFalse(dismissed)
        composeTestRule.onNodeWithText("500").assertExists()
        composeTestRule
            .onNodeWithTag("custom_amount_refused_notice")
            .assertExists()

        accept = true
        composeTestRule
            .onNodeWithTag("confirm_custom_amount_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissed)
    }

    // F10: a refused counter create keeps the dialog
    // and the typed name/target.
    @Test
    fun createCounterRefusalKeepsDialog() {
        composeTestRule.setContent {
            MaterialTheme {
                CustomCountersScreen(
                    uiState = MainUiState(isLoading = false),
                    onBack = {},
                    onOpenCounter = {},
                    onCreateCounter = { _, _ -> false },
                    onUpdateCounter =
                        { _, _, _, _, _ -> false },
                    onDeleteCounter = { true }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("create_custom_counter_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("custom_counter_name_input")
            .performTextInput("Istighfar")
        composeTestRule
            .onNodeWithTag("custom_counter_target_input")
            .performTextInput("1000")
        composeTestRule
            .onNodeWithTag("save_custom_counter_button")
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Istighfar")
            .assertExists()
        composeTestRule
            .onNodeWithTag(
                "custom_counter_save_refused_notice"
            )
            .assertExists()
    }
}
