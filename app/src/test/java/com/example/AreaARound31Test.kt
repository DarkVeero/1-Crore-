package com.example

import android.app.DownloadManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupType
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.notifications.pruneTop3FiredKeys
import com.example.ui.BackupTransferState
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.screens.ChangePasswordSubmitOutcome
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.runChangePasswordSequence
import com.example.ui.updateInstallTapSettled
import com.example.update.AppUpdateManager
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper

// Round 31 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound31Test {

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

    private fun post(id: Int, text: String, channel: String = "test") {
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

    // F1: both settled arms of an update-tray tap
    // (ready, and stale-settled) navigate Home; an
    // unsettled check waits.
    @Test
    fun updateInstallTapSettledArms() {
        assertTrue(
            updateInstallTapSettled(
                ready = true, checkSettled = false
            )
        )
        assertTrue(
            updateInstallTapSettled(
                ready = false, checkSettled = true
            )
        )
        assertTrue(
            updateInstallTapSettled(
                ready = true, checkSettled = true
            )
        )
        assertFalse(
            updateInstallTapSettled(
                ready = false, checkSettled = false
            )
        )
    }

    // F2: the update download shows progress only —
    // no DownloadManager completed item duplicating
    // the app's own 7001 install tray item.
    @Test
    fun updateDownloadVisibilityHasNoCompletedDuplicate() {
        assertEquals(
            DownloadManager.Request.VISIBILITY_VISIBLE,
            AppUpdateManager.UPDATE_DOWNLOAD_VISIBILITY
        )
        assertFalse(
            AppUpdateManager.UPDATE_DOWNLOAD_VISIBILITY ==
                DownloadManager.Request
                    .VISIBILITY_VISIBLE_NOTIFY_COMPLETED
        )
    }

    // F2: the cancel/damaged funnel removes the
    // DownloadManager row itself (cancelDownload for
    // a known id, clearPendingDownload via
    // removeDownloadManagerRow for the persisted
    // row) — a second removal finds nothing.
    @Test
    fun downloadManagerRowRemovedOnCancel() {
        val dm = context.getSystemService(
            Context.DOWNLOAD_SERVICE
        ) as DownloadManager
        // Triage C: ShadowDownloadManager.enqueue
        // returns no usable id; seed a row through
        // the shadow's completed-download API.
        val shadow = org.robolectric.Shadows.shadowOf(dm)
        val seed = shadow.javaClass.getDeclaredMethod(
            "addCompletedDownload",
            String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType, String::class.java,
            String::class.java, Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val id = seed.invoke(
            shadow, "update", "update", false,
            "application/vnd.android.package-archive",
            "/tmp/update.apk", 1L, false
        ) as Long
        assertTrue(id > 0L)

        AppUpdateManager.cancelDownload(context, id, 150)
        assertEquals(
            0,
            AppUpdateManager
                .removeDownloadManagerRow(context, id)
        )
        // Null / invalid ids are a safe no-op.
        assertEquals(
            0,
            AppUpdateManager
                .removeDownloadManagerRow(context, null)
        )
    }

    // F3: pruning fired keys keeps old notification-id
    // mappings, so a 4+ week old allocated-id Top 3
    // item is still cancellable per group.
    @Test
    fun top3PruneKeepsIdMappingsAndCancelFindsOldItem() {
        val prefs = context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putBoolean(
                "group_top3_notified_u1_g1_2026-W40", true
            )
            .putInt(
                "group_top3_notification_id_u1_g1_2026-W40",
                0x60000077
            )
            .commit()

        pruneTop3FiredKeys(
            context, "one_crore_group_top3_prefs", "2026-W49"
        )

        assertFalse(
            prefs.contains("group_top3_notified_u1_g1_2026-W40")
        )
        assertTrue(
            prefs.contains(
                "group_top3_notification_id_u1_g1_2026-W40"
            )
        )

        post(0x60000077, "Old Top 3")
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Reminder"
        )
        GroupWeeklyTop3Worker.cancelTrayNotificationsForGroup(
            context, "g1", "u1"
        )
        assertEquals(listOf("Reminder"), remainingTexts())
    }

    // F4: cancelPostedReminders retracts both slot
    // items and nothing else.
    @Test
    fun cancelPostedRemindersRetractsSlotsOnly() {
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Slot 1"
        )
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_2,
            "Slot 2"
        )
        post(4000, "Announcement")

        ReminderScheduler.cancelPostedReminders(context)

        assertEquals(listOf("Announcement"), remainingTexts())
    }

    // F4: a posted reminder times out at local
    // midnight — yesterday's counts never greet the
    // next morning.
    @Test
    fun reminderTimesOutAtMidnight() {
        val zone = ZoneId.of("Asia/Karachi")
        val evening = ZonedDateTime.of(
            2026, 12, 15, 21, 30, 0, 0, zone
        )
        assertEquals(
            2L * 60 * 60 * 1000 + 30L * 60 * 1000,
            ReminderScheduler.millisUntilMidnight(evening)
        )
        val intent = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val notification = ReminderScheduler
            .buildReminderNotification(
                context,
                "Today's target of 2,600 is not complete yet " +
                    "(100 / 2,600, 2,500 remaining).",
                intent,
                evening
            )
        assertEquals(
            ReminderScheduler.millisUntilMidnight(evening),
            notification.timeoutAfter
        )
    }

    // F4: reaching today's target (here an edit/sync
    // landing in Room) retracts the posted reminder
    // through the VM's central count hook; while
    // incomplete it stays.
    @Test
    fun reachingTargetRetractsPostedReminder() {
        val userId = "r31_reminder_user"
        val todayKey = LocalDate.now().toString()
        runBlocking {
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
        }
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Today's target of 100 is not complete yet"
        )
        val now = System.currentTimeMillis()
        val vm = MainViewModel(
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
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r31_reminder_vm", vm)
        try {
            // Incomplete: the reminder survives.
            ShadowLooper.idleMainLooper()
            Thread.sleep(300L)
            ShadowLooper.idleMainLooper()
            assertEquals(1, remainingTexts().size)

            runBlocking {
                db.dailyCountDao().upsertDay(
                    DailyCountEntity(
                        userId = userId,
                        dateKey = todayKey,
                        count = 100L,
                        dailyTarget = 100
                    )
                )
            }
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline &&
                remainingTexts().isNotEmpty()
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20L)
            }
            assertEquals(emptyList<String>(), remainingTexts())
        } finally {
            store.clear()
        }
    }

    // F5: a fence rising DURING updatePassword does
    // not turn a landed password change into
    // "please wait"; a fence before either write
    // still blocks, and the write never runs.
    @Test
    fun changePasswordSuccessSurvivesLateFence() =
        runBlocking {
            var enabled = true
            var updated = false
            val outcome = runChangePasswordSequence(
                isSubmitEnabled = { enabled },
                reauthenticate = { },
                updatePassword = {
                    updated = true
                    // Delete/sign-out starts mid-write.
                    enabled = false
                }
            )
            assertTrue(updated)
            assertEquals(
                ChangePasswordSubmitOutcome.SUCCESS, outcome
            )

            // Fence up before re-auth: nothing runs.
            var reauthed = false
            assertEquals(
                ChangePasswordSubmitOutcome.BLOCKED,
                runChangePasswordSequence(
                    isSubmitEnabled = { false },
                    reauthenticate = { reauthed = true },
                    updatePassword = { updated = false }
                )
            )
            assertFalse(reauthed)

            // Fence up after re-auth: no write.
            var fence = true
            var wrote = false
            assertEquals(
                ChangePasswordSubmitOutcome.BLOCKED,
                runChangePasswordSequence(
                    isSubmitEnabled = { fence },
                    reauthenticate = { fence = false },
                    updatePassword = { wrote = true }
                )
            )
            assertFalse(wrote)
        }

    // F6: a known non-member is refused the group
    // pill; a member and an unknown user id (defer)
    // are not.
    @Test
    fun groupPillRefusesKnownNonMember() {
        fun member(id: String) = GroupMemberProgress(
            userId = id,
            displayName = id,
            todayCount = 0L,
            todayDateKey = "2026-12-15",
            lifetimeTotalCount = 0L
        )
        val group = GroupItem(
            id = "grp_r31",
            name = "Halqa",
            inviteCode = "ABC234",
            type = GroupType.MAIN_DUROOD,
            creatorUserId = "owner1",
            members = listOf(member("owner1"), member("member2"))
        )
        assertTrue(
            FloatingCounterManager
                .isKnownNonMemberForGroupPill("outsider", group)
        )
        assertFalse(
            FloatingCounterManager
                .isKnownNonMemberForGroupPill("member2", group)
        )
        assertFalse(
            FloatingCounterManager
                .isKnownNonMemberForGroupPill(null, group)
        )
        assertFalse(
            FloatingCounterManager
                .isKnownNonMemberForGroupPill("", group)
        )
    }

    // F7: the clickable widget root carries the
    // spoken name "Open counter".
    @Test
    fun widgetRootHasContentDescription() {
        val views = OneCroreWidgetProvider.buildRemoteViews(
            context = context,
            todayCount = 100L,
            totalCount = 5_000L,
            isFloatingRunning = false
        )
        val root: View = views.apply(context, null)
        val widgetRoot = root.findViewById<View>(R.id.widget_root)
            ?: root
        assertEquals(
            "Open counter",
            widgetRoot.contentDescription?.toString()
        )
    }

    // F8: a v2 backup re-saved as UTF-16LE / UTF-16BE
    // (with BOM) restores through the bounded read.
    @Test
    fun utf16BackupRestores() {
        val json = """{"app":"1 Crore","version":2,""" +
            """"dailyCounts":[{"dateKey":"2026-12-01",""" +
            """"count":100}]}"""

        val leBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            json.toByteArray(Charsets.UTF_16LE)
        val leRead = BackupCodec.readBackupTextBounded(
            ByteArrayInputStream(leBytes)
        )
        assertEquals(json, leRead)
        assertEquals(
            100L,
            BackupCodec.decode(leRead).days.single().second
        )

        val beBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            json.toByteArray(Charsets.UTF_16BE)
        val beRead = BackupCodec.readBackupTextBounded(
            ByteArrayInputStream(beBytes)
        )
        assertEquals(json, beRead)
        assertEquals(
            100L,
            BackupCodec.decode(beRead).days.single().second
        )

        // Plain UTF-8 still reads exactly as before.
        assertEquals(
            json,
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(
                    json.toByteArray(Charsets.UTF_8)
                )
            )
        )
    }

    private fun settingsUiState(
        isSigningOut: Boolean = false
    ) = MainUiState(
        isLoading = false,
        isSigningOut = isSigningOut,
        profile = UserProfileEntity(
            userId = "u1",
            displayName = "Amina",
            dailyTarget = 2600,
            setupCompleted = true
        )
    )

    private fun restoreConfirmContent(
        uiState: MainUiState,
        transfer: BackupTransferState,
        onRestore: (String) -> Boolean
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

    // F9: restore confirm is disabled while signing
    // out (was enabled; the tap lost the picked file).
    @Test
    fun restoreConfirmDisabledWhileSigningOut() {
        val transfer = BackupTransferState()
        transfer.pendingRestoreJson.value = "{}"
        restoreConfirmContent(
            settingsUiState(isSigningOut = true),
            transfer
        ) { true }
        composeTestRule.onNodeWithText("Restore")
            .assertIsNotEnabled()
        assertEquals("{}", transfer.pendingRestoreJson.value)
    }

    // F9: a VM refusal keeps the picked file and the
    // dialog; acceptance clears the pick.
    @Test
    fun restoreRefusalKeepsPickedFile() {
        val transfer = BackupTransferState()
        transfer.pendingRestoreJson.value = "{}"
        var accept = false
        restoreConfirmContent(
            settingsUiState(),
            transfer
        ) { accept }

        composeTestRule.onNodeWithText("Restore")
            .assertIsEnabled()
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals("{}", transfer.pendingRestoreJson.value)
        composeTestRule.onNodeWithText("Restore")
            .assertExists()

        accept = true
        composeTestRule.onNodeWithText("Restore")
            .performClick()
        composeTestRule.waitForIdle()
        assertNull(transfer.pendingRestoreJson.value)
    }
}
