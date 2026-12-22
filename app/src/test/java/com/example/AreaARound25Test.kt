package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupType
import com.example.ui.MainUiState
import com.example.ui.StatusPresentation
import com.example.ui.components.BlackPillButton
import com.example.ui.screens.AkQurbatWebsitePill
import com.example.ui.screens.GroupDetailScreen
import com.example.ui.screens.GroupFloatingButtonToggleRow
import com.example.ui.screens.GroupsHubScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SubmitAttemptWrapper
import com.example.ui.statusPresentation
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 25 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound25Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1: the group floating row is the ONE labeled
    // switch (like Home); the inner ON/OFF pill is
    // visual only — no duplicate unlabeled clickable,
    // no inner testTag, one click node even unmerged.
    @Test
    fun groupFloatingToggleRowIsSoleSwitchNode() {
        var enabled by mutableStateOf(false)
        composeTestRule.setContent {
            MaterialTheme {
                GroupFloatingButtonToggleRow(
                    groupName = "Sixth Year",
                    isEnabled = enabled,
                    onToggle = { enabled = !enabled }
                )
            }
        }

        composeTestRule
            .onNodeWithTag("group_floating_button_toggle")
            .assertDoesNotExist()
        assertEquals(
            1,
            composeTestRule
                .onAllNodes(hasClickAction(), useUnmergedTree = true)
                .fetchSemanticsNodes().size
        )
        val row = composeTestRule.onNodeWithContentDescription(
            "Floating button for Sixth Year"
        )
        row.assertHasClickAction()
        assertEquals(
            Role.Switch,
            row.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        assertEquals(
            "Off",
            row.fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
        )
        composeTestRule.onNodeWithTag("group_floating_button_row")
            .assertTextContains("OFF")
            .performClick()
        assertEquals(
            "On",
            composeTestRule
                .onNodeWithContentDescription(
                    "Floating button for Sixth Year"
                )
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
        )
        composeTestRule.onNodeWithTag("group_floating_button_row")
            .assertTextContains("ON")
    }

    // F3: consumption waits while popups cannot present
    // (splash/intro covering the banner route) — the
    // status is consumed only when actually shown.
    @Test
    fun statusNotConsumedWhileCovered() {
        assertEquals(
            StatusPresentation.WAIT,
            statusPresentation(
                statusHasBanner = true,
                statusShownInBanner = true,
                canPresentPopups = false,
                generation = 7L,
                consumedGeneration = null
            )
        )
        assertEquals(
            StatusPresentation.CONSUME_BANNER,
            statusPresentation(
                statusHasBanner = true,
                statusShownInBanner = true,
                canPresentPopups = true,
                generation = 7L,
                consumedGeneration = null
            )
        )
    }

    // F3: the detail spinner branch renders the status
    // banner (it used to render only the spinner while
    // the route consumed the status unseen).
    @Test
    fun groupDetailSpinnerStillShowsStatusBanner() {
        var clearedGeneration: Long? = null
        composeTestRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    GroupDetailScreen(
                        group = null,
                        currentUserId = "u1",
                        currentDate = LocalDate.now(),
                        statusMessage = "Could not load group.",
                        statusMessageGeneration = 42L,
                        onClearStatusMessage = {
                            clearedGeneration = it
                        },
                        onBack = {},
                        onLeaveGroup = {},
                        onIncrementCustomZikr = { _, _ -> }
                    )
                }
            }
        }

        composeTestRule
            .onNodeWithTag("group_detail_status_banner")
            .assertIsDisplayed()
            .assertTextContains("Could not load group.")
            .performClick()
        assertEquals(42L, clearedGeneration)
    }

    // F3: hub banner is sticky — after scrolling the
    // list to a group far below, the banner is still
    // displayed (not consumed offscreen at the top).
    @Test
    fun groupsHubBannerStaysVisibleAfterScroll() {
        val today = LocalDate.now().toString()
        val groups = (1..12).map { i ->
            GroupItem(
                id = "g$i",
                name = "Group $i",
                inviteCode = "CODE$i",
                type = GroupType.MAIN_DUROOD,
                creatorUserId = "u1",
                ownerUserIds = listOf("u1"),
                members = listOf(
                    GroupMemberProgress(
                        userId = "u1",
                        displayName = "Amina",
                        todayCount = 0L,
                        todayDateKey = today,
                        lifetimeTotalCount = 0L
                    )
                )
            )
        }
        composeTestRule.setContent {
            MaterialTheme {
                GroupsHubScreen(
                    groups = groups,
                    groupsLoaded = true,
                    statusMessage = "Joined Group 12",
                    statusMessageGeneration = 3L,
                    onClearStatusMessage = {},
                    onBack = {},
                    onOpenGroup = {},
                    onCreateGroup = { _, _, _, _, _, _, _, _ -> },
                    onJoinByCode = {}
                )
            }
        }

        // Triage C: g12 is not composed yet in the
        // LazyColumn; scroll the list to it.
        composeTestRule.onNodeWithTag("groups_list")
            .performScrollToNode(hasTestTag("group_card_g12"))
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("groups_status_banner")
            .assertIsDisplayed()
            .assertTextContains("Joined Group 12")
    }

    // F4: Settings banner is sticky — scrolling to an
    // action far below keeps the banner (and its 4s
    // timer) in view instead of expiring offscreen.
    @Test
    fun settingsBannerStaysVisibleAfterScroll() {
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
                        ),
                        statusMessage = "Backup saved.",
                        statusMessageGeneration = 9L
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

        composeTestRule
            .onNodeWithTag("settings_export_backup_button")
            .performScrollTo()
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_status_banner")
            .assertIsDisplayed()
        composeTestRule.onNodeWithText("Backup saved.")
            .assertIsDisplayed()
    }

    // F5: wrapper is semantics only — exactly one
    // clickable/focusable node (the inner enabled
    // pill), merged under the attempt label.
    @Test
    fun submitAttemptWrapperHasSingleClickableNode() {
        var attempts = 0
        composeTestRule.setContent {
            MaterialTheme {
                SubmitAttemptWrapper(
                    actionLabel = "Start Journey",
                    attemptEnabled = true,
                    testTag = "setup_start_button",
                    onAttempt = { attempts++ }
                ) {
                    BlackPillButton(
                        text = "Start Journey",
                        visualDisabled = true,
                        onClick = { attempts++ }
                    )
                }
            }
        }

        assertEquals(
            1,
            composeTestRule
                .onAllNodes(hasClickAction(), useUnmergedTree = true)
                .fetchSemanticsNodes().size
        )
        val node = composeTestRule.onNodeWithContentDescription(
            "Start Journey, show what's missing"
        )
        node.assertHasClickAction()
        node.assertIsEnabled()
        assertFalse(
            node.fetchSemanticsNode().config
                .contains(SemanticsProperties.Disabled)
        )
        assertEquals(
            Role.Button,
            node.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        composeTestRule.onNodeWithTag("setup_start_button")
            .performClick()
        assertEquals(1, attempts)
    }

    // F6: valid website pill is a Role.Button with a
    // 48dp target; invalid "Coming Soon" is plain
    // non-actionable text (no click, no role, no
    // Disabled semantics).
    @Test
    fun akWebsitePillRoleTargetAndInvalidState() {
        var clicks = 0
        var valid by mutableStateOf(true)
        composeTestRule.setContent {
            MaterialTheme {
                AkQurbatWebsitePill(
                    text = if (valid) "Visit" else "Coming Soon",
                    websiteUrlValid = valid,
                    onClick = { clicks++ }
                )
            }
        }

        val pill = composeTestRule
            .onNodeWithTag("home_ak_qurbat_website_button")
        pill.assertHasClickAction()
        pill.assertHeightIsAtLeast(48.dp)
        assertEquals(
            Role.Button,
            pill.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        pill.performClick()
        assertEquals(1, clicks)

        valid = false
        composeTestRule.waitForIdle()
        assertEquals(
            0,
            composeTestRule
                .onAllNodes(hasClickAction(), useUnmergedTree = true)
                .fetchSemanticsNodes().size
        )
        val comingSoon = composeTestRule
            .onNodeWithTag("home_ak_qurbat_website_button")
        comingSoon.assertIsDisplayed()
        assertFalse(
            comingSoon.fetchSemanticsNode().config
                .contains(SemanticsProperties.Role)
        )
        assertFalse(
            comingSoon.fetchSemanticsNode().config
                .contains(SemanticsProperties.Disabled)
        )
        composeTestRule.onNodeWithText("Coming Soon")
            .assertIsDisplayed()
        assertEquals(1, clicks)
    }
}
