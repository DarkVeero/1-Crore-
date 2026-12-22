package com.example

import android.content.Context
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.viewinterop.AndroidView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingBubbleUiState
import com.example.floating.FloatingTargetMode
import com.example.floating.OneCroreFloatingBubbleView
import com.example.ui.BackupTransferState
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.auth.clearActiveUserAndPushClearedWidget
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.capFeedbackMessage
import com.example.ui.components.RollingNumberText
import com.example.ui.screens.ARABIC_GREETING
import com.example.ui.screens.CustomCountersScreen
import com.example.ui.screens.FloatingButtonHomeToggleRow
import com.example.ui.screens.HistoryDayRow
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StatsScreen
import com.example.ui.screens.last14DaysChartDescription
import com.example.ui.screens.settingsRowClickLabel
import com.example.ui.theme.OneCroreTheme
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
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
import org.robolectric.shadows.ShadowLooper

// Round 28 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound28Test {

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

    // F1: the REAL overlay bubble view — spoken name per
    // state, performClick (accessibility) fires once, a
    // touch tap fires once (no double), and the custom
    // close action exists and fires.
    @Test
    fun overlayBubbleAccessibility() {
        val bubble = OneCroreFloatingBubbleView(context)
        // Triage C (round-2): attach the view — an
        // unattached View.post() queues the click
        // runnable until attach, so idleMainLooper
        // alone never fired the touch tap.
        composeTestRule.setContent {
            AndroidView(factory = { bubble })
        }
        composeTestRule.waitForIdle()
        assertTrue(bubble.isClickable)

        bubble.updateFromState(
            FloatingBubbleUiState(
                isRunning = true,
                mode = FloatingTargetMode.MAIN
            )
        )
        assertEquals(
            "1 Crore floating button. Tap to add 1 Durood Pak",
            bubble.contentDescription
        )

        bubble.updateFromState(
            FloatingBubbleUiState(
                isRunning = true,
                mode = FloatingTargetMode.GROUP,
                activeGroupName = "Sixth Year",
                activeGroupTotal = 12_345L
            )
        )
        assertEquals(
            "Sixth Year floating button, total 12,345. " +
                "Tap to add 1 to Sixth Year",
            bubble.contentDescription
        )

        var taps = 0
        bubble.setOnClickListener { taps++ }

        // Accessibility activation: exactly once.
        assertTrue(bubble.performClick())
        assertEquals(1, taps)

        // Touch tap: exactly once more.
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        val up = MotionEvent.obtain(0L, 50L, MotionEvent.ACTION_UP, 50f, 50f, 0)
        bubble.dispatchTouchEvent(down)
        bubble.dispatchTouchEvent(up)
        // Triage C: View posts the click runnable.
        ShadowLooper.idleMainLooper()
        down.recycle()
        up.recycle()
        assertEquals(2, taps)

        // Custom close action (drag-to-close alternative).
        val info = AccessibilityNodeInfo.obtain()
        bubble.onInitializeAccessibilityNodeInfo(info)
        assertTrue(
            info.actionList.any {
                it.id == R.id.accessibility_close_floating_button &&
                    it.label == "Close floating button"
            }
        )
        var closes = 0
        bubble.onCloseRequested = { closes++ }
        assertTrue(
            bubble.performAccessibilityAction(
                R.id.accessibility_close_floating_button, null
            )
        )
        assertEquals(1, closes)
    }

    // F2: sign-out sequence ends with cleared 0/0 pushed
    // to the launcher (owner null), not the old counts.
    @Test
    fun signOutPushesClearedWidgetState() {
        val userId = "r28_widget_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        WidgetAndFloatingBridge.cacheLatestCounts(
            context, 5L, 50L, userId = userId
        )
        OneCroreWidgetProvider.updateAllWidgetsWithCounts(
            context, 5L, 50L, userId = userId
        )
        assertEquals(
            Triple(5L, 50L, userId),
            OneCroreWidgetProvider.lastPushedWidgetStateForTest()
        )

        clearActiveUserAndPushClearedWidget(context)

        assertEquals(
            0L to 0L,
            WidgetAndFloatingBridge.getCachedCounts(context)
        )
        assertEquals(
            Triple(0L, 0L, null),
            OneCroreWidgetProvider.lastPushedWidgetStateForTest()
        )
    }

    // F3: RollingNumberText is ONE spoken node with the
    // full formatted number, no per-digit text nodes.
    @Test
    fun rollingNumberIsOneSpokenNode() {
        composeTestRule.setContent {
            MaterialTheme {
                RollingNumberText(
                    value = 1_234_567L,
                    style = MaterialTheme.typography.displayMedium,
                    reduceMotion = false
                )
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(
            1,
            composeTestRule
                .onAllNodesWithContentDescription("1,234,567")
                .fetchSemanticsNodes().size
        )
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText("1")
                .fetchSemanticsNodes().size
        )
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText(",")
                .fetchSemanticsNodes().size
        )
    }

    // F4: Ask button name is pinned to the full label,
    // the greeting is a single full-text node, and the
    // AK slogan speaks in full — no typewriter partials,
    // no duplicate invisible sizer.
    @Test
    fun homeAnimatedTextSemanticsPinned() {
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

        val ask = composeTestRule.onNodeWithTag("home_ask_button")
            .fetchSemanticsNode()
        assertEquals(
            listOf("Ask"),
            ask.config[SemanticsProperties.ContentDescription]
        )

        assertEquals(
            1,
            composeTestRule
                .onAllNodesWithContentDescription(ARABIC_GREETING)
                .fetchSemanticsNodes().size
        )
        assertEquals(
            1,
            composeTestRule
                .onAllNodesWithContentDescription("First Try Then Fly")
                .fetchSemanticsNodes().size
        )
    }

    // F5: the LAST 14 DAYS chart speaks all 14 values.
    @Test
    fun statsChartHasSpokenSummary() {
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
        // Unit: the summary itself carries every value.
        val summary = last14DaysChartDescription(
            days.map {
                LocalDate.parse(it.dateKey) to it.count
            },
            dailyTarget = 2600L
        )
        assertTrue(summary.startsWith("Last 14 days chart."))
        assertTrue(summary.contains("Daily target 2,600"))
        assertTrue(summary.contains("100"))
        assertTrue(summary.contains("1,400"))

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
        val chart = composeTestRule.onNodeWithTag("stats_last14_chart")
            .fetchSemanticsNode()
        val description =
            chart.config[SemanticsProperties.ContentDescription]
                .single()
        assertTrue(description.contains("Last 14 days"))
        assertTrue(description.contains("1,400"))
    }

    private fun settingsContent(
        uiState: MainUiState,
        transfer: BackupTransferState? = null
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
                    hasPasswordLinkedOverride = false,
                    backupTransferState = transfer
                )
            }
        }
        composeTestRule.waitForIdle()
    }

    private fun settingsUiState(
        statusMessage: String? = null,
        isSigningOut: Boolean = false,
        isDeletingAccount: Boolean = false
    ) = MainUiState(
        isLoading = false,
        statusMessage = statusMessage,
        isSigningOut = isSigningOut,
        isDeletingAccount = isDeletingAccount,
        profile = UserProfileEntity(
            userId = "u1",
            displayName = "Amina",
            dailyTarget = 2600,
            setupCompleted = true
        )
    )

    // F6 + F7(a) + F8 (unblocked): banner is a polite
    // live region, logout announces just "Sign out", and
    // the account/data actions are enabled normally.
    @Test
    fun settingsBannerLiveRegionAndLabels() {
        assertEquals(
            "Sign out",
            settingsRowClickLabel("Logout", "Sign out")
        )
        assertEquals(
            "Delete Account",
            settingsRowClickLabel("Delete Account", "Delete")
        )
        assertEquals(
            "Edit Display Name",
            settingsRowClickLabel("Display Name", "Edit")
        )

        settingsContent(settingsUiState(statusMessage = "Saved."))

        val bannerText = composeTestRule.onNodeWithText("Saved.")
            .fetchSemanticsNode()
        assertEquals(
            LiveRegionMode.Polite,
            bannerText.config[SemanticsProperties.LiveRegion]
        )

        val logout = composeTestRule.onNodeWithTag("settings_logout_row")
        assertEquals(
            "Sign out",
            logout.fetchSemanticsNode()
                .config[SemanticsActions.OnClick].label
        )
        logout.assertIsEnabled()
        composeTestRule.onNodeWithTag("settings_delete_account_row")
            .assertIsEnabled()
        composeTestRule.onNodeWithTag("settings_export_backup_button")
            .assertIsEnabled()
        composeTestRule.onNodeWithTag("settings_restore_backup_button")
            .assertIsEnabled()
    }

    // F8 (blocked): while signing out, logout/delete/
    // export/restore present as DISABLED, not enabled
    // silent no-ops.
    @Test
    fun settingsBlockedActionsAreDisabled() {
        settingsContent(settingsUiState(isSigningOut = true))
        composeTestRule.onNodeWithTag("settings_logout_row")
            .assertIsNotEnabled()
        composeTestRule.onNodeWithTag("settings_delete_account_row")
            .assertIsNotEnabled()
        composeTestRule.onNodeWithTag("settings_export_backup_button")
            .assertIsNotEnabled()
        composeTestRule.onNodeWithTag("settings_restore_backup_button")
            .assertIsNotEnabled()
    }

    // F8: restore confirm is disabled during delete.
    @Test
    fun restoreConfirmDisabledDuringDelete() {
        val transfer = BackupTransferState()
        transfer.pendingRestoreJson.value = "{}"
        settingsContent(
            settingsUiState(isDeletingAccount = true),
            transfer = transfer
        )
        composeTestRule.onNodeWithText("Restore")
            .assertIsNotEnabled()
    }

    // F7(b)(c)(d): history label uses the displayed
    // date, the custom pencil says Edit (full dialog),
    // and the floating-toggle logo glyph is decorative.
    @Test
    fun labelFlawsFixed() {
        composeTestRule.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    HistoryDayRow(
                        day = DailyCountEntity(
                            userId = "u1",
                            dateKey = "2026-12-14",
                            count = 100L,
                            dailyTarget = 2600
                        ),
                        today = LocalDate.of(2026, 12, 15),
                        dailyTarget = 2600,
                        onEdit = {}
                    )
                    FloatingButtonHomeToggleRow(
                        isEnabled = false,
                        onToggle = {}
                    )
                }
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(
            "Edit count for Yesterday · 14 Dec 2026",
            composeTestRule.onNodeWithTag("history_row_2026-12-14")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick].label
        )
        assertEquals(
            0,
            composeTestRule
                .onAllNodesWithContentDescription("1 Crore v11 logo")
                .fetchSemanticsNodes().size
        )
    }

    @Test
    fun customCounterPencilSaysEdit() {
        composeTestRule.setContent {
            MaterialTheme {
                CustomCountersScreen(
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
                    onOpenCounter = {},
                    onCreateCounter = { _, _ -> true },
                    onUpdateCounter = { _, _, _, _, _ -> true },
                    onDeleteCounter = { true }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithContentDescription("Edit Istighfar")
            .assertExists()
        assertEquals(
            0,
            composeTestRule
                .onAllNodesWithContentDescription("Rename Istighfar")
                .fetchSemanticsNodes().size
        )
    }

    // F9: vibration callback fires only on acceptance —
    // refused (sign-out fence) taps/adds never buzz, an
    // accepted tap buzzes exactly once.
    @Test
    fun vibrationOnlyOnAcceptedTap() = runBlocking {
        val userId = "r28_vibration_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId,
                displayName = "Amina",
                setupCompleted = true,
                startedAtMillis =
                    System.currentTimeMillis() - 86_400_000L
            )
        )
        val vm = viewModel(userId)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r28_vm", vm)
        try {
            ShadowLooper.idleMainLooper()
            var vibrations = 0

            setSignOutInFlightForTest(true)
            vm.onTapPlusOne { vibrations++ }
            vm.onAddCustomAmount(10L) { vibrations++ }
            vm.onTapCustomCounterPlusOne("missing") { vibrations++ }
            ShadowLooper.idleMainLooper()
            Thread.sleep(100L)
            ShadowLooper.idleMainLooper()
            assertEquals(
                "refused taps must not vibrate", 0, vibrations
            )
            assertNull(
                db.dailyCountDao()
                    .getDay(userId, LocalDate.now().toString())
            )

            setSignOutInFlightForTest(false)
            vm.onTapPlusOne { vibrations++ }
            awaitTrue("accepted tap vibrates once") {
                vibrations == 1
            }
            assertEquals(
                1L,
                db.dailyCountDao()
                    .getDay(userId, LocalDate.now().toString())?.count
            )
        } finally {
            setSignOutInFlightForTest(false)
            store.clear()
        }
    }

    // F10 (DAO): at-cap increment is a zero-move that
    // writes nothing (pendingSync/updatedAt untouched);
    // near-cap adds only the part that fits.
    @Test
    fun capIncrementZeroMoveWritesNothing() = runBlocking {
        val userId = "r28_cap_user"
        val todayKey = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId,
                dateKey = todayKey,
                count = 100_000_000L,
                pendingSync = false,
                // Round 45 F3: a legit stamp (111 is
                // encode-refused and now heals).
                updatedAtMillis = 1_700_000_000_000L,
                dailyTarget = 2600,
                lastSyncedCount = 100_000_000L
            )
        )
        val addedAtCap = db.dailyCountDao().incrementDay(
            userId, todayKey, 1L,
            nowMillis = 1_700_000_001_000L, target = 2600
        )
        assertEquals(0L, addedAtCap)
        val atCap = db.dailyCountDao().getDay(userId, todayKey)!!
        assertEquals(100_000_000L, atCap.count)
        assertFalse(
            "zero-move must not set pendingSync",
            atCap.pendingSync
        )
        assertEquals(
            "zero-move must not bump updatedAtMillis",
            1_700_000_000_000L, atCap.updatedAtMillis
        )

        // Near cap: partial add reports the part that fit.
        db.dailyCountDao().upsertDay(
            atCap.copy(
                count = 99_999_999L,
                lastSyncedCount = 99_999_999L
            )
        )
        val addedPartial = db.dailyCountDao().incrementDay(
            userId, todayKey, 5L, nowMillis = 1_000L, target = 2600
        )
        assertEquals(1L, addedPartial)
        assertEquals(
            100_000_000L,
            db.dailyCountDao().getDay(userId, todayKey)?.count
        )

        // Custom counter twin.
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "cap1",
                userId = userId,
                name = "Cap",
                targetCount = 100_000_000L,
                currentCount = 100_000_000L,
                pendingSync = false,
                updatedAtMillis = 1_700_000_000_000L
            )
        )
        assertEquals(
            0L,
            db.customCounterDao().incrementCounter(
                userId, "cap1", 1L,
                nowMillis = 1_700_000_001_000L
            )
        )
        val counter = db.customCounterDao().getCounter("cap1")!!
        assertFalse(counter.pendingSync)
        assertEquals(1_700_000_000_000L, counter.updatedAtMillis)
        // Missing counter is -1, not the cap's 0.
        assertEquals(
            -1L,
            db.customCounterDao().incrementCounter(
                userId, "gone", 1L, nowMillis = 999L
            )
        )

        // Feedback wording.
        assertNull(capFeedbackMessage(requested = 5L, added = 5L))
        assertTrue(
            capFeedbackMessage(requested = 1L, added = 0L)!!
                .contains("Maximum count reached")
        )
        assertTrue(
            capFeedbackMessage(requested = 5L, added = 1L)!!
                .contains("Added 1 of 5")
        )
    }

    // F10 (VM): near-cap custom add reports the partial
    // honestly and vibrates once; at-cap tap reports the
    // maximum, does not vibrate, and leaves the row
    // untouched.
    @Test
    fun capPartialAddReportsAndAtCapTapRefuses() = runBlocking {
        val userId = "r28_cap_vm_user"
        val todayKey = LocalDate.now().toString()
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
                dateKey = todayKey,
                count = 99_999_999L,
                pendingSync = false,
                updatedAtMillis = 111L,
                dailyTarget = 2600,
                lastSyncedCount = 99_999_999L
            )
        )
        val vm = viewModel(userId)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r28_cap_vm", vm)
        val uiCollector = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main.immediate
        ).launch { vm.uiState.collect { } }
        try {
            var vibrations = 0
            vm.onAddCustomAmount(5L) { vibrations++ }
            awaitTrue("partial add reported") {
                vm.uiState.value.statusMessage
                    ?.contains("Added 1 of 5") == true
            }
            assertEquals(1, vibrations)
            assertEquals(
                100_000_000L,
                db.dailyCountDao().getDay(userId, todayKey)?.count
            )

            // Now at the cap: tap refuses with the maximum
            // message, no vibration, no phantom pending.
            val before = db.dailyCountDao().getDay(userId, todayKey)!!
            awaitTrue("uiState sees the cap") {
                vm.uiState.value.todayCount == 100_000_000L
            }
            vm.onTapPlusOne { vibrations++ }
            ShadowLooper.idleMainLooper()
            assertEquals(
                "at-cap tap must not vibrate", 1, vibrations
            )
            assertTrue(
                vm.uiState.value.statusMessage
                    ?.contains("Maximum count reached") == true
            )
            val after = db.dailyCountDao().getDay(userId, todayKey)!!
            assertEquals(before.updatedAtMillis, after.updatedAtMillis)
            assertEquals(before.pendingSync, after.pendingSync)
        } finally {
            uiCollector.cancel()
            store.clear()
        }
    }
}
