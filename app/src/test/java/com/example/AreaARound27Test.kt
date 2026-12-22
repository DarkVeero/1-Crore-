package com.example

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterBubbleComposable
import com.example.floating.FloatingCounterManager
import com.example.ui.MainUiState
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.CustomCountersScreen
import com.example.ui.screens.HistoryDayRow
import com.example.ui.screens.HistoryGroupHeader
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.OneCroreTheme
import com.example.update.AppUpdateInfo
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 27 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound27Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    // Walks up from a text node to the clickable ancestor
    // that carries the Role (rows are not merged, so the
    // text itself is a child of the actionable node).
    private fun actionableAncestorOf(text: String): SemanticsNode {
        var node: SemanticsNode? =
            composeTestRule.onNodeWithText(text).fetchSemanticsNode()
        while (node != null &&
            !node.config.contains(SemanticsProperties.Role)
        ) {
            node = node.parent
        }
        assertNotNull("No Role ancestor for text '$text'", node)
        return node!!
    }

    // F1: the floating bubble is a real TalkBack button —
    // Role.Button + a labeled OnClick action. Activating it
    // via accessibility (performClick) adds exactly 1, and
    // a plain touch tap also adds exactly 1 (the semantics
    // action must not double-fire with the tap gesture).
    @Test
    fun floatingBubbleIsTalkBackActivatableExactlyOnce() {
        val db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            FloatingCounterManager.resetForTest(context)
            // Triage C: an earlier class may have left
            // FirebaseApp initialized with no signed-in
            // user; hasRealUserId then refuses the pill.
            // This class never initializes Firebase.
            FirebaseApp.getApps(context).forEach { it.delete() }
            WidgetAndFloatingBridge.setActiveUserId(
                context, "u_r27_bubble"
            )
            FloatingCounterManager
                .setOverlayPermissionOverrideForTest(true)
            assertTrue(
                FloatingCounterManager
                    .requestEnableFloatingButton(context)
            )

            composeTestRule.setContent {
                OneCroreTheme {
                    FloatingCounterBubbleComposable(
                        db = db,
                        userIdOverride = "u_r27_bubble",
                        flashDurationMillis = 60_000L
                    )
                }
            }
            composeTestRule.waitForIdle()

            val bubble =
                composeTestRule.onNodeWithTag("floating_counter_button")
            bubble.assertHasClickAction()
            val config = bubble.fetchSemanticsNode().config
            assertEquals(Role.Button, config[SemanticsProperties.Role])
            assertEquals(
                "Tap to add 1 Durood Pak",
                config[SemanticsActions.OnClick].label
            )
            assertEquals(
                listOf("1 Crore floating button"),
                config[SemanticsProperties.ContentDescription]
            )

            fun total(): Long = runBlocking {
                db.dailyCountDao().getTotalCountOnce("u_r27_bubble")
            }
            fun awaitTotal(expected: Long) {
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline &&
                    total() < expected
                ) {
                    Thread.sleep(20L)
                }
                composeTestRule.waitForIdle()
                assertEquals(expected, total())
            }

            // Accessibility activation: exactly +1.
            bubble.performClick()
            awaitTotal(1L)

            // Touch tap: exactly one more, no double-fire
            // from the semantics action.
            bubble.performTouchInput { click(center) }
            awaitTotal(2L)
        } finally {
            FloatingCounterManager.resetForTest(context)
            db.close()
        }
    }

    // F2: tapping the update-dialog card (its empty area /
    // changelog) must NOT dismiss — only the scrim outside
    // the card dismisses.
    @Test
    fun updateDialogCardTapDoesNotDismissScrimTapDoes() {
        var dismissals = 0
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
                    isDownloading = false,
                    downloadProgress = null,
                    downloadStatusText = null,
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null,
                    onUpdateNow = {},
                    onDismiss = { dismissals++ },
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("update_dialog_title")
            .assertIsDisplayed()

        // Card corner (padding area) and changelog text:
        // both inside the card, neither dismisses.
        composeTestRule.onNodeWithTag("app_update_dialog")
            .performTouchInput { click(Offset(10f, 10f)) }
        composeTestRule.onNodeWithTag("update_dialog_changelog")
            .performTouchInput { click(center) }
        composeTestRule.waitForIdle()
        assertEquals(0, dismissals)

        // Scrim outside the card still dismisses once.
        composeTestRule.onNodeWithTag("app_update_dialog_scrim")
            .performTouchInput { click(Offset(10f, 10f)) }
        composeTestRule.waitForIdle()
        assertEquals(1, dismissals)
    }

    // F3 (Settings): action rows and support half-buttons
    // announce as buttons with a named action.
    @Test
    fun settingsRowsAreLabeledButtons() {
        composeTestRule.setContent {
            MaterialTheme {
                SettingsScreen(
                    uiState = MainUiState(
                        isLoading = false,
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
                    hasPasswordLinkedOverride = false
                )
            }
        }
        composeTestRule.waitForIdle()

        val displayNameRow = actionableAncestorOf("Display Name")
        assertEquals(
            Role.Button,
            displayNameRow.config[SemanticsProperties.Role]
        )
        assertEquals(
            "Edit Display Name",
            displayNameRow.config[SemanticsActions.OnClick].label
        )

        val emailSupport = actionableAncestorOf("Email Support")
        assertEquals(
            Role.Button,
            emailSupport.config[SemanticsProperties.Role]
        )
        assertEquals(
            "Open Email Support",
            emailSupport.config[SemanticsActions.OnClick].label
        )
    }

    // F3 (History): the group header is a button labeled
    // Expand/Collapse per state (chevron no longer repeats
    // it as its own node), and the day row is the ONE
    // actionable edit node — the pencil is visual only.
    @Test
    fun historyHeaderAndDayRowAreSingleLabeledButtons() {
        var headerClicks = 0
        var edits = 0
        composeTestRule.setContent {
            MaterialTheme {
                Column {
                    HistoryGroupHeader(
                        title = "December 2026",
                        subtitle = "15 days",
                        total = 12_345L,
                        expanded = false,
                        onClick = { headerClicks++ }
                    )
                    HistoryDayRow(
                        day = DailyCountEntity(
                            userId = "u1",
                            dateKey = "2026-12-14",
                            count = 100L,
                            dailyTarget = 2600
                        ),
                        today = LocalDate.of(2026, 12, 15),
                        dailyTarget = 2600,
                        onEdit = { edits++ }
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        val header = actionableAncestorOf("December 2026")
        assertEquals(
            Role.Button, header.config[SemanticsProperties.Role]
        )
        assertEquals(
            "Expand December 2026",
            header.config[SemanticsActions.OnClick].label
        )
        // No second node repeats the label as a
        // contentDescription (the old chevron CD).
        assertEquals(
            0,
            composeTestRule.onAllNodesWithContentDescription(
                "Expand December 2026"
            ).fetchSemanticsNodes().size
        )
        // Triage C: touch injection failed on this
        // node in Robolectric; invoke the same
        // OnClick semantics action TalkBack uses.
        // Round-2: the header Row is not merged, so
        // the clickable node only exists in the
        // unmerged tree (CI finder error said so).
        composeTestRule.onNode(
            hasClickAction() and
                hasAnyDescendant(hasText("December 2026")),
            useUnmergedTree = true
        ).performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.OnClick
        )
        assertEquals(1, headerClicks)

        val dayRow =
            composeTestRule.onNodeWithTag("history_row_2026-12-14")
        dayRow.assertHasClickAction()
        assertEquals(
            Role.Button,
            dayRow.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        assertEquals(
            "Edit count for Yesterday · 14 Dec 2026",
            dayRow.fetchSemanticsNode()
                .config[SemanticsActions.OnClick].label
        )
        // Pencil icon: visual only, no click action, and no
        // duplicate contentDescription node. The pencil sits
        // inside the merged clickable row, so its tag only
        // exists in the unmerged tree (CI finder error,
        // round 3 — same shape as the header above).
        composeTestRule.onNodeWithTag(
            "edit_day_2026-12-14", useUnmergedTree = true
        ).assertHasNoClickAction()
        assertEquals(
            0,
            composeTestRule.onAllNodesWithContentDescription(
                "Edit count for Yesterday · 14 Dec 2026"
            ).fetchSemanticsNodes().size
        )
        // Same Robolectric touch-injection limit as the
        // header above: activate via the OnClick semantics
        // action TalkBack uses.
        dayRow.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, edits)
    }

    // F3 (Custom counters): the counter card announces as
    // a button that opens the counter; edit/delete stay
    // their own separate actions.
    @Test
    fun customCounterCardIsLabeledButton() {
        var openedId: String? = null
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
                    onOpenCounter = { openedId = it },
                    onCreateCounter = { _, _ -> true },
                    onUpdateCounter = { _, _, _, _, _ -> true },
                    onDeleteCounter = { true }
                )
            }
        }
        composeTestRule.waitForIdle()

        val card =
            composeTestRule.onNodeWithTag("custom_counter_card_c1")
        card.assertHasClickAction()
        assertEquals(
            Role.Button,
            card.fetchSemanticsNode().config[SemanticsProperties.Role]
        )
        assertEquals(
            "Open Istighfar",
            card.fetchSemanticsNode()
                .config[SemanticsActions.OnClick].label
        )
        composeTestRule.onNodeWithTag("custom_counter_rename_c1")
            .assertHasClickAction()
        composeTestRule.onNodeWithTag("custom_counter_delete_c1")
            .assertHasClickAction()
        card.performClick()
        assertEquals("c1", openedId)
    }

    // F3 (Home): the home counter row and the "View all
    // counters" text announce as buttons.
    @Test
    fun homeCounterRowAndViewAllAreButtons() {
        // Triage C (round-2, previously unrun):
        // HomeScreen eagerly builds QaRepository,
        // whose Firestore instance requires an
        // initialized FirebaseApp (the real app
        // initializes it at startup; this class
        // deletes leftover apps in another test).
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        var viewAllClicks = 0
        val counters = (1..11).map { i ->
            CustomCounterEntity(
                id = "hc$i",
                userId = "u1",
                name = "Counter $i",
                targetCount = 1000L,
                currentCount = 10L
            )
        }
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
                        ),
                        customCounters = counters
                    ),
                    onOpenCounter = {},
                    onOpenCustomCounter = {},
                    onCheckForUpdate = {},
                    onOpenUpdateDialog = {},
                    onDismissUpdateDialog = {},
                    onCancelUpdateDownload = {},
                    onUpdateNow = {},
                    onOpenCustomCounters = { viewAllClicks++ }
                )
            }
        }
        composeTestRule.waitForIdle()

        val row =
            composeTestRule.onNodeWithTag("home_custom_counter_hc1")
        row.assertHasClickAction()
        assertEquals(
            Role.Button,
            row.fetchSemanticsNode().config[SemanticsProperties.Role]
        )
        assertEquals(
            "Open Counter 1",
            row.fetchSemanticsNode()
                .config[SemanticsActions.OnClick].label
        )

        val viewAll = composeTestRule
            .onNodeWithTag("home_custom_counters_view_all")
        viewAll.assertHasClickAction()
        assertEquals(
            Role.Button,
            viewAll.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        viewAll.performScrollTo().performClick()
        assertEquals(1, viewAllClicks)
    }
}
