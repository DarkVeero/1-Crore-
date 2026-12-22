package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementNotificationHelper
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.UserProfileEntity
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.isUpdateProgressText
import com.example.update.AppUpdateInfo
import com.example.update.UpdateDownloadCompleteReceiver
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.ByteArrayInputStream
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper

// Round 30 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound30Test {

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
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

    private fun post(id: Int, text: String, channel: String) {
        notificationManager().notify(
            id,
            NotificationCompat.Builder(context, channel)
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

    // F1: sign-out teardown sweep retracts Top 3 tray
    // items by channel (hash-fallback id, no mapping)
    // AND by persisted id mapping (the pre-API-26
    // identity, posted here on a foreign channel),
    // leaving reminder + announcement items intact.
    @Test
    fun top3TeardownSweepRetractsTop3Only() {
        post(
            0x60000099,
            "Top 3 readers of the week: 1. Amina (500)",
            GroupWeeklyTop3Worker.CHANNEL_ID
        )
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().putInt(
            "group_top3_notification_id_u1_g1_2026-W50",
            0x60000042
        ).commit()
        post(0x60000042, "Persisted Top 3", "test")
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Reminder",
            "test"
        )
        post(
            4000,
            "Announcement",
            AnnouncementNotificationHelper.CHANNEL_ID
        )
        assertEquals(4, remainingTexts().size)

        GroupWeeklyTop3Worker
            .cancelAllTrayNotifications(context)

        assertEquals(
            setOf("Reminder", "Announcement"),
            remainingTexts().toSet()
        )
    }

    // F1: leaving / being removed retracts only this
    // user+group's Top 3 items — another group of the
    // same user and another account's item for the
    // same group stay.
    @Test
    fun top3PerGroupCancelIsScoped() {
        val prefs = context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putInt(
                "group_top3_notification_id_u1_g1_2026-W50",
                0x60000001
            )
            .putInt(
                "group_top3_notification_id_u1_g2_2026-W50",
                0x60000002
            )
            .putInt(
                "group_top3_notification_id_u2_g1_2026-W50",
                0x60000003
            )
            .commit()
        post(0x60000001, "u1 g1", "test")
        post(0x60000002, "u1 g2", "test")
        post(0x60000003, "u2 g1", "test")

        GroupWeeklyTop3Worker.cancelTrayNotificationsForGroup(
            context, "g1", "u1"
        )

        assertEquals(
            setOf("u1 g2", "u2 g1"),
            remainingTexts().toSet()
        )
    }

    private fun settingsUiState(
        isDeletingAccount: Boolean = false
    ) = MainUiState(
        isLoading = false,
        isDeletingAccount = isDeletingAccount,
        profile = UserProfileEntity(
            userId = "u1",
            displayName = "Amina",
            dailyTarget = 2600,
            setupCompleted = true
        )
    )

    private fun settingsContent(
        uiState: MainUiState,
        hasPasswordLinked: Boolean = true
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
                    onRestoreBackupJson = { true },
                    onDeleteAccount = {},
                    userEmail = "amina@example.com",
                    hasPasswordLinkedOverride = hasPasswordLinked
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    // F2: the Change Password row presents DISABLED
    // while deleting, like name/plan/reminder.
    @Test
    fun changePasswordRowDisabledWhileDeleting() {
        settingsContent(settingsUiState(isDeletingAccount = true))
        composeTestRule
            .onNodeWithTag("settings_change_password_row")
            .performScrollTo()
            .assertIsNotEnabled()
    }

    // F2: a dialog already open when deletion starts
    // fences its Update — disabled, honest notice,
    // dialog stays open (no success, no close).
    @Test
    fun openChangePasswordDialogFencedWhenDeleteStarts() {
        val deleting = mutableStateOf(false)
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = settingsUiState(
                        isDeletingAccount = deleting.value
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
                    hasPasswordLinkedOverride = true
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("settings_change_password_row")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("change_password_submit_button")
            .assertExists()

        deleting.value = true
        composeTestRule.waitForIdle()

        composeTestRule
            .onNodeWithTag("change_password_submit_button")
            .assertIsNotEnabled()
        composeTestRule
            .onNodeWithTag("change_password_blocked_notice")
            .assertExists()
        composeTestRule.onNodeWithText(
            "Account deletion in progress — please wait."
        ).assertExists()
        // Still open — not closed as if it succeeded.
        composeTestRule
            .onNodeWithTag("change_password_submit_button")
            .assertExists()
    }

    // F3: per-percent progress text is recognised;
    // state texts are not progress.
    @Test
    fun updateProgressTextClassification() {
        assertTrue(
            isUpdateProgressText(
                "Downloading 12.3 MB / 27.0 MB (45%)"
            )
        )
        assertTrue(
            isUpdateProgressText(
                "Downloading update (12.3 MB)..."
            )
        )
        assertFalse(isUpdateProgressText("Downloading update..."))
        assertFalse(isUpdateProgressText("Starting download..."))
        assertFalse(isUpdateProgressText("Resuming download..."))
        assertFalse(
            isUpdateProgressText(
                "Syncing your counts to cloud..."
            )
        )
        assertFalse(
            isUpdateProgressText(
                "Download complete. Opening installer..."
            )
        )
    }

    // F3: during download the state node is the polite
    // live region and the per-percent node is not live.
    @Test
    fun updateDialogProgressTextNotLiveRegion() {
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = AppUpdateInfo(
                        versionCode = 150,
                        versionName = "1.3",
                        downloadUrl =
                            "https://example.com/update.apk",
                        changelog = "Bug fixes",
                        isForced = false
                    ),
                    isPreparing = false,
                    isDownloading = true,
                    downloadProgress = 0.45f,
                    downloadStatusText =
                        "Downloading 12.3 MB / 27.0 MB (45%)",
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null,
                    onUpdateNow = {},
                    onDismiss = {},
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        val status = composeTestRule
            .onNodeWithTag("update_download_status_text")
            .fetchSemanticsNode()
        assertEquals(
            LiveRegionMode.Polite,
            status.config[SemanticsProperties.LiveRegion]
        )
        composeTestRule.onNodeWithText("Downloading update...")
            .assertExists()
        val progress = composeTestRule
            .onNodeWithTag("update_download_progress_text")
            .fetchSemanticsNode()
        assertFalse(
            progress.config.contains(
                SemanticsProperties.LiveRegion
            )
        )
        composeTestRule.onNodeWithText(
            "Downloading 12.3 MB / 27.0 MB (45%)"
        ).assertExists()
        // Progress bar semantics remain.
        composeTestRule
            .onNodeWithTag("update_download_progress_bar")
            .assertExists()
    }

    // F3: the complete state announces on the status
    // node too.
    @Test
    fun updateDialogCompleteStateAnnounced() {
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = AppUpdateInfo(
                        versionCode = 150,
                        versionName = "1.3",
                        downloadUrl =
                            "https://example.com/update.apk",
                        changelog = "Bug fixes",
                        isForced = false
                    ),
                    isPreparing = false,
                    isDownloading = false,
                    downloadProgress = 1f,
                    downloadStatusText = "Download complete",
                    needsInstallPermission = false,
                    pendingInstallReady = true,
                    errorMessage = null,
                    onUpdateNow = {},
                    onDismiss = {},
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(
            LiveRegionMode.Polite,
            composeTestRule
                .onNodeWithTag("update_download_status_text")
                .fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion]
        )
        composeTestRule.onNodeWithText("Download complete")
            .assertExists()
    }

    // F4: cancelling the install tray item retracts
    // 7001 and nothing else (the settle / install
    // paths in the VM all funnel through this).
    @Test
    fun cancelInstallNotificationRetracts7001Only() {
        post(7001, "Tap to install", "one_crore_updates")
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Reminder",
            "test"
        )

        UpdateDownloadCompleteReceiver
            .cancelInstallNotification(context)

        assertEquals(listOf("Reminder"), remainingTexts())
    }

    // F4 + Round 32 F4: a stale tray tap with NO
    // completed check must not claim latest — it
    // keeps the tray item and says it could not
    // check (only a proven no-update may claim
    // latest / retract).
    @Test
    fun staleUpdateInstallTapMessagesAndRetracts() {
        val now = System.currentTimeMillis()
        val vm = MainViewModel(
            repository = DuroodRepository(
                localDb = db,
                firestore = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context
            ),
            currentUserId = "r30_stale_tap_user",
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r30_stale_tap_vm", vm)
        val uiCollector = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main.immediate
        ).launch { vm.uiState.collect { } }
        try {
            // Triage C (round-2): post the tray item
            // only after the VM init restore job
            // settles — with no cached update it
            // retracts 7001 as stale, which ate the
            // item posted before VM creation. Re-post
            // until it survives an idle cycle.
            val postDeadline =
                System.currentTimeMillis() + 3_000L
            while (true) {
                post(7001, "Tap to install", "one_crore_updates")
                ShadowLooper.idleMainLooper()
                Thread.sleep(100L)
                ShadowLooper.idleMainLooper()
                if (remainingTexts() ==
                    listOf("Tap to install") ||
                    System.currentTimeMillis() > postDeadline
                ) {
                    break
                }
            }
            assertEquals(
                listOf("Tap to install"), remainingTexts()
            )
            vm.onStaleUpdateInstallTap()
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline &&
                vm.uiState.value.statusMessage !=
                "Could not check for updates right now. " +
                "Please check your connection and try again."
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20L)
            }
            ShadowLooper.idleMainLooper()
            assertEquals(
                "Could not check for updates right now. " +
                    "Please check your connection and try again.",
                vm.uiState.value.statusMessage
            )
            assertEquals(
                listOf("Tap to install"), remainingTexts()
            )
        } finally {
            uiCollector.cancel()
            store.clear()
        }
    }

    // F5: a BOM-prefixed v2 backup restores through
    // decode, the round-trip gate and the bounded
    // read (editor re-save), BOM after whitespace too.
    @Test
    fun bomPrefixedBackupRestores() {
        val json = """{"app":"1 Crore","version":2,""" +
            """"dailyCounts":[{"dateKey":"2026-12-01",""" +
            """"count":100}]}"""
        val bom = "\uFEFF"

        assertEquals(
            100L,
            BackupCodec.decode(bom + json).days.single().second
        )
        assertEquals(
            100L,
            BackupCodec.decode("  $bom$json")
                .days.single().second
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(bom + json)
                .isSuccess
        )
        val read = BackupCodec.readBackupTextBounded(
            ByteArrayInputStream(
                (bom + json).toByteArray(Charsets.UTF_8)
            )
        )
        assertEquals(json, read)
        assertEquals(
            100L,
            BackupCodec.decode(read).days.single().second
        )
        // No BOM: untouched.
        assertEquals(json, BackupCodec.stripLeadingBom(json))
    }
}
