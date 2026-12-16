package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.example.data.local.UserProfileEntity
import com.example.ui.MainUiState
import com.example.ui.screens.AppUpdateDialog
import com.example.ui.screens.GroupStatusBanner
import com.example.ui.screens.SettingsScreen
import com.example.update.AppUpdateInfo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 26 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound26Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1: the group status banner dismiss tap is a
    // labeled button — TalkBack hears the message plus
    // the "Dismiss message" action, and the tap still
    // clears only the shown generation.
    @Test
    fun groupStatusBannerDismissIsLabeledButton() {
        var clearedGeneration: Long? = null
        composeTestRule.setContent {
            MaterialTheme {
                GroupStatusBanner(
                    statusMessage = "Joined Group 12",
                    statusMessageGeneration = 5L,
                    testTag = "groups_status_banner",
                    onClearStatusMessage = { clearedGeneration = it }
                )
            }
        }

        composeTestRule.onNodeWithText("Joined Group 12")
            .assertIsDisplayed()
        val banner = composeTestRule.onNodeWithTag("groups_status_banner")
        banner.assertHasClickAction()
        assertEquals(
            Role.Button,
            banner.fetchSemanticsNode().config[SemanticsProperties.Role]
        )
        assertEquals(
            "Dismiss message",
            banner.fetchSemanticsNode().config[SemanticsActions.OnClick].label
        )
        banner.performClick()
        assertEquals(5L, clearedGeneration)
    }

    // F2: the reminders switch carries its accessible
    // name — TalkBack announces "Incomplete Target
    // Alerts" with the switch role/state instead of a
    // bare unlabeled switch.
    @Test
    fun reminderSwitchHasAccessibleName() {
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

        val toggle = composeTestRule
            .onNodeWithContentDescription("Incomplete Target Alerts")
        toggle.assertIsToggleable()
        assertEquals(
            Role.Switch,
            toggle.fetchSemanticsNode().config[SemanticsProperties.Role]
        )
    }

    // F3: the update-dialog scrim has NO semantics click
    // node (no nameless full-screen control for
    // TalkBack), the dialog card's own semantics stay
    // intact, and the pointer dismiss still works —
    // including after the forced-update escape hatch
    // flips canDismiss mid-dialog.
    @Test
    fun updateDialogScrimHasNoClickSemanticsButKeepsPointerDismiss() {
        var escapeAvailable by mutableStateOf(false)
        var dismissals = 0
        composeTestRule.setContent {
            MaterialTheme {
                AppUpdateDialog(
                    update = AppUpdateInfo(
                        versionCode = 150,
                        versionName = "1.3",
                        downloadUrl = "https://example.com/update.apk",
                        changelog = "Bug fixes",
                        isForced = true
                    ),
                    isPreparing = false,
                    isDownloading = false,
                    downloadProgress = null,
                    downloadStatusText = null,
                    needsInstallPermission = false,
                    pendingInstallReady = false,
                    errorMessage = null,
                    forcedEscapeAvailable = escapeAvailable,
                    onUpdateNow = {},
                    onDismiss = { dismissals++ },
                    onCancelDownload = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        // Card content semantics intact.
        composeTestRule.onNodeWithTag("update_dialog_title")
            .assertIsDisplayed()
        val scrim = composeTestRule.onNodeWithTag("app_update_dialog_scrim")
        scrim.assertHasNoClickAction()

        // Forced, no escape yet: scrim tap does nothing.
        scrim.performTouchInput { click(Offset(10f, 10f)) }
        composeTestRule.waitForIdle()
        assertEquals(0, dismissals)

        // Escape hatch opens: the same scrim tap dismisses.
        escapeAvailable = true
        composeTestRule.waitForIdle()
        scrim.performTouchInput { click(Offset(10f, 10f)) }
        composeTestRule.waitForIdle()
        assertEquals(1, dismissals)
    }
}
