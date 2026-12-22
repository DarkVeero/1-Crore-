package com.example

import android.app.NotificationManager
import android.content.Context
import android.widget.Button
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingBubbleUiState
import com.example.floating.FloatingTargetMode
import com.example.floating.GROUP_PILL_HEIGHT_DP
import com.example.floating.OneCroreFloatingBubbleView
import com.example.notifications.ReminderScheduler
import com.example.ui.AppTab
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.TabIcon
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.CustomAmountDialog
import com.example.ui.screens.CustomCounterDetailScreen
import com.example.ui.screens.DeleteAccountConfirmDialog
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StatsScreen
import com.example.ui.theme.OneCroreTheme
import com.example.update.AppUpdateInfo
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper

// Round 29 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound29Test {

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

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(20L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for: $what", condition())
    }

    // F1: cancelAll retracts the two posted reminder
    // tray items (2001/2002) and leaves the announcement
    // tray item (4000, another owner's) alone.
    @Test
    fun cancelAllRetractsPostedRemindersOnly() = runBlocking {
        val nm = context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager
        fun post(id: Int, text: String) {
            nm.notify(
                id,
                NotificationCompat.Builder(context, "test")
                    .setContentTitle("1 Crore")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .build()
            )
        }
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_1,
            "Today's target of 2,600 is not complete yet"
        )
        post(
            ReminderScheduler.NOTIFICATION_ID_SLOT_2,
            "Today's target of 2,600 is not complete yet"
        )
        post(4000, "Announcement")
        val shadowNm = Shadows.shadowOf(nm)
        assertEquals(3, shadowNm.allNotifications.size)

        ReminderScheduler.cancelAll(context)

        val remainingTexts = shadowNm.allNotifications.mapNotNull {
            it.extras
                ?.getCharSequence(android.app.Notification.EXTRA_TEXT)
                ?.toString()
        }
        assertEquals(listOf("Announcement"), remainingTexts)
    }

    private fun settingsUiState(
        isSigningOut: Boolean = false,
        isDeletingAccount: Boolean = false,
        isSyncing: Boolean = false
    ) = MainUiState(
        isLoading = false,
        isSigningOut = isSigningOut,
        isDeletingAccount = isDeletingAccount,
        isSyncing = isSyncing,
        profile = UserProfileEntity(
            userId = "u1",
            displayName = "Amina",
            dailyTarget = 2600,
            setupCompleted = true
        )
    )

    private fun settingsContent(
        uiState: MainUiState,
        hasPasswordLinked: Boolean = false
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

    // F2: while deleting, Sync Now / Display Name /
    // Daily Plan / Reminder rows present DISABLED, not
    // enabled silent no-ops.
    @Test
    fun settingsSaveAndSyncDisabledWhileDeleting() {
        settingsContent(settingsUiState(isDeletingAccount = true))
        composeTestRule.onNodeWithTag("settings_sync_now_button")
            .assertIsNotEnabled()
        // Triage C: merged tree matched an enabled
        // ancestor; judge the row itself unmerged.
        composeTestRule.onNode(
            hasClickAction() and
                hasAnyDescendant(hasText("Display Name")),
            useUnmergedTree = true
        ).assertIsNotEnabled()
        composeTestRule.onNodeWithTag("settings_change_plan")
            .assertIsNotEnabled()
        composeTestRule.onNode(
            hasClickAction() and
                hasAnyDescendant(hasText("Reminder 1")),
            useUnmergedTree = true
        ).assertIsNotEnabled()
    }

    // F2: a dialog already open when deletion starts
    // does not close as if saved — Save disables, the
    // dialog stays, nothing is written.
    @Test
    fun openDialogDoesNotFakeSaveWhenDeleteStarts() {
        val deleting = mutableStateOf(false)
        var savedNames = 0
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = settingsUiState(
                        isDeletingAccount = deleting.value
                    ),
                    onUpdateDisplayName = { savedNames++; true },
                    onUpdatePlan = {},
                    onUpdateReminders = { _, _, _, _, _ -> },
                    onSyncNow = {},
                    onClearStatusMessage = {},
                    onExportBackupJson = { com.example.data.DuroodRepository.ExportOutcome("{}") },
                    onRestoreBackupJson = { true },
                    onDeleteAccount = {},
                    userEmail = "amina@example.com",
                    hasPasswordLinkedOverride = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNode(
            hasClickAction() and
                hasAnyDescendant(hasText("Display Name")),
            useUnmergedTree = true
        ).performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Update Name").assertExists()

        deleting.value = true
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Save").assertIsNotEnabled()
        composeTestRule.onNodeWithText("Update Name").assertExists()
        assertEquals(0, savedNames)
    }

    // F2: the logout dialog's "Sync now" disables while
    // a sync is already running (was an enabled no-op
    // that also closed the dialog).
    @Test
    fun logoutDialogSyncNowDisabledWhileSyncing() {
        val syncing = mutableStateOf(false)
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = settingsUiState(
                        isSyncing = syncing.value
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
                    hasPasswordLinkedOverride = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_logout_row")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Sync now").assertExists()

        syncing.value = true
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Sync now")
            .assertIsNotEnabled()
    }

    // F2 (VM): a manual sync refused by the sign-out
    // fence says so; a silent one stays silent.
    @Test
    fun manualSyncRefusalIsHonest() {
        val vm = viewModel("r29_sync_user")
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r29_sync_vm", vm)
        val uiCollector = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main.immediate
        ).launch { vm.uiState.collect { } }
        try {
            // Triage C (round-2): let VM init jobs
            // settle BEFORE the sign-out fence —
            // queued init launchTracked jobs hitting
            // blockedByDelete() re-set the status
            // after clearStatusMessage(), so the
            // cleared state never appeared.
            awaitTrue("VM initialized") {
                !vm.uiState.value.isLoading
            }
            repeat(10) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(50L)
                vm.clearStatusMessage()
            }
            awaitTrue("status settled clear") {
                vm.uiState.value.statusMessage == null
            }
            setSignOutInFlightForTest(true)
            vm.triggerSync(silent = false)
            awaitTrue("manual sync refusal is shown") {
                vm.uiState.value.statusMessage ==
                    "Signing out — please wait."
            }
            vm.clearStatusMessage()
            awaitTrue("status cleared") {
                vm.uiState.value.statusMessage == null
            }
            vm.triggerSync(silent = true)
            ShadowLooper.idleMainLooper()
            assertEquals(null, vm.uiState.value.statusMessage)
        } finally {
            uiCollector.cancel()
            setSignOutInFlightForTest(false)
            store.clear()
        }
    }

    // F3: fail closed on version/app — v3 and foreign
    // app refused with honest messages; v2, v1 and
    // no-version legacy backups still decode.
    @Test
    fun backupVersionAndAppChecked() {
        val day = """"dailyCounts":[{"dateKey":"2026-12-01","count":100}]"""

        val v3 = """{"app":"1 Crore","version":3,$day}"""
        try {
            BackupCodec.decode(v3)
            fail("v3 backup must be refused")
        } catch (e: IllegalArgumentException) {
            assertEquals(
                BackupCodec.NEWER_BACKUP_MESSAGE, e.message
            )
        }
        val gate = BackupCodec.verifyBackupRoundTrip(v3)
        assertTrue(gate.isFailure)
        assertEquals(
            BackupCodec.NEWER_BACKUP_MESSAGE,
            gate.exceptionOrNull()?.message
        )

        val foreign = """{"app":"Other App","version":2,$day}"""
        try {
            BackupCodec.decode(foreign)
            fail("foreign backup must be refused")
        } catch (e: IllegalArgumentException) {
            assertEquals(
                BackupCodec.FOREIGN_BACKUP_MESSAGE, e.message
            )
        }

        assertEquals(
            100L,
            BackupCodec.decode(
                """{"app":"1 Crore","version":2,$day}"""
            ).days.single().second
        )
        assertEquals(
            100L,
            BackupCodec.decode(
                """{"app":"1 Crore","version":1,$day}"""
            ).days.single().second
        )
        // Legacy: no version, no app — structure decides.
        assertEquals(
            100L,
            BackupCodec.decode("""{$day}""").days.single().second
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                """{"app":"1 Crore","version":2,$day}"""
            ).isSuccess
        )
    }

    // F4: widget buttons are real Buttons with spoken
    // names; the floating toggle's name carries state;
    // min resize is usable.
    @Test
    fun widgetButtonsHaveButtonSemantics() {
        val host = FrameLayout(context)
        val off = OneCroreWidgetProvider.buildRemoteViews(
            context, 10L, 100L, isFloatingRunning = false
        ).apply(context, host)
        val addCustom = off.findViewById<Button>(
            R.id.widget_btn_add_custom
        )
        val openCounter = off.findViewById<Button>(
            R.id.widget_btn_open_counter
        )
        val floatingOff = off.findViewById<Button>(
            R.id.widget_btn_floating
        )
        assertEquals("Add custom amount", addCustom.contentDescription)
        assertEquals("Open counter", openCounter.contentDescription)
        assertEquals(
            "Floating button off. Tap to turn on",
            floatingOff.contentDescription
        )

        val on = OneCroreWidgetProvider.buildRemoteViews(
            context, 10L, 100L, isFloatingRunning = true
        ).apply(context, host)
        assertEquals(
            "Floating button on. Tap to turn off",
            on.findViewById<Button>(R.id.widget_btn_floating)
                .contentDescription
        )

        val parser = context.resources.getXml(
            R.xml.one_crore_widget_info
        )
        val attrs = mutableMapOf<String, String>()
        var eventType = parser.eventType
        while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (eventType ==
                org.xmlpull.v1.XmlPullParser.START_TAG &&
                parser.name == "appwidget-provider"
            ) {
                for (i in 0 until parser.attributeCount) {
                    attrs[parser.getAttributeName(i)] =
                        parser.getAttributeValue(i)
                }
            }
            eventType = parser.next()
        }
        assertEquals("110.0dip", attrs["minResizeWidth"])
        assertEquals("80.0dip", attrs["minResizeHeight"])
    }

    // F5: group pill is 48dp on the overlay view (the
    // Compose twin reads the same constant).
    @Test
    fun groupPillHeightIs48dp() {
        assertEquals(48f, GROUP_PILL_HEIGHT_DP)
        val bubble = OneCroreFloatingBubbleView(context)
        val (_, heightPx) = bubble.desiredWindowSizePx(
            FloatingBubbleUiState(
                isRunning = true,
                mode = FloatingTargetMode.GROUP,
                activeGroupName = "Sixth Year",
                activeGroupTotal = 12_345L
            )
        )
        val density = context.resources.displayMetrics.density
        assertEquals((48f * density).roundToInt(), heightPx)
    }

    // F6: nav icon is decorative beside its label; the
    // AK logo no longer duplicates the title; Stats day
    // letters are not separate spoken stops.
    @Test
    fun duplicateSpokenNodesRemoved() {
        composeTestRule.setContent {
            MaterialTheme {
                Column {
                    TabIcon(tab = AppTab.HOME, selected = true)
                    Text("Home")
                }
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(
            0,
            composeTestRule
                .onAllNodesWithContentDescription("Home")
                .fetchSemanticsNodes().size
        )
        assertEquals(
            1,
            composeTestRule.onAllNodesWithText("Home")
                .fetchSemanticsNodes().size
        )
    }

    @Test
    fun akLogoDoesNotDuplicateTitle() {
        composeTestRule.setContent {
            OneCroreTheme {
                HomeScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        profile = UserProfileEntity(
                            userId = "u1",
                            displayName = "Amina",
                            dailyTarget = 2600,
                            setupCompleted = true
                        )
                    ),
                    onOpenCounter = {},
                    onOpenCustomCounter = {},
                    onCheckForUpdate = {},
                    onOpenUpdateDialog = {},
                    onDismissUpdateDialog = {},
                    onCancelUpdateDownload = {},
                    onUpdateNow = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(
            0,
            composeTestRule
                .onAllNodesWithContentDescription("AK Qurbat")
                .fetchSemanticsNodes().size
        )
        assertEquals(
            1,
            composeTestRule.onAllNodesWithText("AK Qurbat")
                .fetchSemanticsNodes().size
        )
    }

    @Test
    fun statsDayLettersNotSpokenStops() {
        // 2026-12-15 is a Tuesday; the letter row shows
        // W (2 Dec) / T (8 Dec) / T (15 Dec).
        val today = LocalDate.of(2026, 12, 15)
        val days = (13 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            DailyCountEntity(
                userId = "u1",
                dateKey = date.toString(),
                count = (14 - offset) * 100L,
                dailyTarget = 2600
            )
        }
        composeTestRule.setContent {
            MaterialTheme {
                StatsScreen(
                    uiState = MainUiState(
                        isLoading = false,
                        allDays = days,
                        currentDate = today,
                        profile = UserProfileEntity(
                            userId = "u1",
                            displayName = "Amina",
                            dailyTarget = 2600,
                            setupCompleted = true
                        )
                    )
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("stats_last14_chart")
            .assertExists()
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText("T")
                .fetchSemanticsNodes().size
        )
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText("W")
                .fetchSemanticsNodes().size
        )
    }

    // F7: update-dialog status is a polite live region,
    // its error assertive.
    @Test
    fun updateDialogStatusAndErrorAnnounced() {
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = AppUpdateInfo(
                        versionCode = 150,
                        versionName = "1.3",
                        downloadUrl = "https://example.com/update.apk",
                        changelog = "Bug fixes",
                        isForced = false
                    ),
                    isPreparing = false,
                    isDownloading = true,
                    downloadProgress = 0.5f,
                    downloadStatusText = "Downloading update...",
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = "Download failed.",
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
        assertEquals(
            LiveRegionMode.Assertive,
            composeTestRule.onNodeWithTag("update_error_banner")
                .fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion]
        )
    }

    // F7: Change Password + Delete password errors are
    // assertive live regions.
    @Test
    fun passwordErrorsAnnounced() {
        settingsContent(
            settingsUiState(),
            hasPasswordLinked = true
        )
        composeTestRule
            .onNodeWithTag("settings_change_password_row")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("change_password_submit_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals(
            LiveRegionMode.Assertive,
            composeTestRule
                .onNodeWithText(
                    "Please enter your current password."
                )
                .fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion]
        )
    }

    @Test
    fun deletePasswordErrorAnnounced() {
        composeTestRule.setContent {
            MaterialTheme {
                DeleteAccountConfirmDialog(
                    onDismiss = {},
                    onConfirmDelete = {},
                    isGoogleOnly = false
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("delete_account_confirm_button")
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals(
            LiveRegionMode.Assertive,
            composeTestRule
                .onNodeWithTag("delete_account_password_error")
                .fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion]
        )
    }

    // F7: custom-amount range hint is the field's
    // supporting text with isError out of range (both
    // dialogs).
    @Test
    fun customAmountHintIsSupportingText() {
        composeTestRule.setContent {
            MaterialTheme {
                CustomAmountDialog(
                    onDismiss = {},
                    onConfirm = { true }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Maximum 1,000,000.")
            .assertExists()
        composeTestRule.onNodeWithTag("custom_amount_input")
            .performTextInput("0")
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText("Enter an amount from 1 to 1,000,000.")
            .assertExists()
        assertTrue(
            composeTestRule.onNodeWithTag("custom_amount_input")
                .fetchSemanticsNode()
                .config.contains(SemanticsProperties.Error)
        )
    }

    @Test
    fun customCounterAmountHintIsSupportingText() {
        composeTestRule.setContent {
            MaterialTheme {
                CustomCounterDetailScreen(
                    counterId = "c1",
                    uiState = MainUiState(
                        isLoading = false,
                        customCounters = listOf(
                            CustomCounterEntity(
                                id = "c1",
                                userId = "u1",
                                name = "Istighfar",
                                targetCount = 1000L,
                                currentCount = 250L
                            )
                        )
                    ),
                    onBack = {},
                    onTapPlusOne = {},
                    onAddCustomAmount = { _, _ -> true },
                    onUpdateCounter = { _, _, _, _ -> true }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("custom_counter_amount_button")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Maximum 1,000,000.")
            .assertExists()
        composeTestRule
            .onNodeWithTag("custom_counter_amount_input")
            .performTextInput("0")
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithText("Enter an amount from 1 to 1,000,000.")
            .assertExists()
        assertTrue(
            composeTestRule
                .onNodeWithTag("custom_counter_amount_input")
                .fetchSemanticsNode()
                .config.contains(SemanticsProperties.Error)
        )
    }

    // F8: yesterday at the 100M cap + midnight rollover
    // — the first tap of the new day counts (1), it is
    // not refused by yesterday's stale cap.
    @Test
    fun firstTapAfterRolloverFromCapDayCounts() = runBlocking {
        val userId = "r29_rollover_user"
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId,
                displayName = "Amina",
                setupCompleted = true,
                startedAtMillis =
                    System.currentTimeMillis() - 86_400_000L
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = yesterday.toString(),
                count = 100_000_000L,
                pendingSync = false,
                dailyTarget = 2600,
                lastSyncedCount = 100_000_000L
            )
        )
        val vm = viewModel(userId)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r29_rollover_vm", vm)
        val uiCollector = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main.immediate
        ).launch { vm.uiState.collect { } }
        try {
            // Park the VM on yesterday so its persisted
            // "today" is the capped day, like the phone
            // at 23:59.
            vm.setCurrentDateForTest(yesterday)
            awaitTrue("VM sees yesterday at the cap") {
                vm.uiState.value.todayCount == 100_000_000L
            }
            var vibrations = 0
            vm.onTapPlusOne { vibrations++ }
            awaitTrue("first tap of the new day counts") {
                runBlocking {
                    db.dailyCountDao()
                        .getDay(userId, today.toString())?.count == 1L
                }
            }
            // Triage C (round-2): the DB row lands
            // before onAccepted fires in the tap
            // coroutine — poll the callback too.
            awaitTrue("accepted callback fired") {
                vibrations == 1
            }
            assertTrue(
                vm.uiState.value.statusMessage
                    ?.contains("Maximum count reached") != true
            )
            // Yesterday is untouched.
            assertEquals(
                100_000_000L,
                db.dailyCountDao()
                    .getDay(userId, yesterday.toString())?.count
            )
        } finally {
            uiCollector.cancel()
            store.clear()
        }
    }
}
