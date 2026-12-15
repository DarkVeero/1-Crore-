package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.ui.components.BlackPillButton
import com.example.ui.screens.SubmitAttemptWrapper
import com.example.ui.screens.dismissSettingsBanner
import com.example.ui.screens.submitAttemptContentDescription
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 23 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound23Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // P3-1: Settings banner X (and timer) clear only the
    // shown source. A local notice shown over an unseen
    // status message must not wipe the status; a shown
    // status must not clear a local notice.
    @Test
    fun settingsBannerDismissClearsShownSourceOnly() {
        val clearedNotices = mutableListOf<Pair<String, Long>>()
        val statusClears = mutableListOf<Long>()

        // Local notice shown, status unseen underneath:
        // only the notice (with its generation) clears.
        dismissSettingsBanner(
            shownLocalNotice = "Backup exported",
            shownGeneration = 7L,
            shownStatusGeneration = 3L,
            clearNoticeIfCurrent = { text, generation ->
                clearedNotices += text to generation
            },
            clearStatusMessageIfCurrent = { statusClears += it }
        )
        assertEquals(
            listOf("Backup exported" to 7L), clearedNotices
        )
        assertEquals(emptyList<Long>(), statusClears)

        // Status shown (no local notice): only status clears.
        dismissSettingsBanner(
            shownLocalNotice = null,
            shownGeneration = 7L,
            shownStatusGeneration = 3L,
            clearNoticeIfCurrent = { text, generation ->
                clearedNotices += text to generation
            },
            clearStatusMessageIfCurrent = { statusClears += it }
        )
        assertEquals(
            listOf("Backup exported" to 7L), clearedNotices
        )
        // Round 24 F2: only the shown status generation.
        assertEquals(listOf(3L), statusClears)
    }

    // P3-2: wrapper label names the visible action and
    // what the tap does while disabled, for all three
    // sites (Custom Create/Save, Log a Date Save, Setup
    // Start Journey).
    @Test
    fun submitAttemptLabelNamesActionAndMissing() {
        assertEquals(
            "Save, show what's missing",
            submitAttemptContentDescription("Save")
        )
        assertEquals(
            "Create, show what's missing",
            submitAttemptContentDescription("Create")
        )
        assertEquals(
            "Start Journey, show what's missing",
            submitAttemptContentDescription("Start Journey")
        )
    }

    // P3-2: while the confirm is invalid the wrapper is
    // the one labeled Role.Button node (merged, carries
    // the testTag, tap = attempt, inner pill enabled
    // with disabled styling); once valid the
    // wrapper vanishes from semantics and the inner
    // button alone takes the tap.
    @Test
    fun submitAttemptWrapperSemantics() {
        var attempts = 0
        var saves = 0
        val saveEnabled = false
        composeTestRule.setContent {
            MaterialTheme {
                SubmitAttemptWrapper(
                    actionLabel = "Save",
                    attemptEnabled = !saveEnabled,
                    testTag = "save_custom_counter_button",
                    onAttempt = { attempts++ }
                ) {
                    // Round 24 F1: enabled pill with
                    // disabled styling, tap = attempt.
                    BlackPillButton(
                        text = "Save",
                        visualDisabled = !saveEnabled,
                        onClick = { attempts++ }
                    )
                }
            }
        }

        // Disabled: one labeled button node, no bare
        // unlabeled clickable and no disabled duplicate.
        val wrapper = composeTestRule.onNodeWithContentDescription(
            "Save, show what's missing"
        )
        wrapper.assertHasClickAction()
        // Round 24 F1: NOT disabled — no Disabled
        // semantics merge into the wrapper.
        wrapper.assertIsEnabled()
        assertEquals(
            Role.Button,
            wrapper.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        // The pill text merges into the wrapper: exactly
        // one node carries "Save", no duplicate button.
        assertEquals(
            1,
            composeTestRule.onAllNodesWithText("Save")
                .fetchSemanticsNodes().size
        )
        composeTestRule
            .onNodeWithTag("save_custom_counter_button")
            .performClick()
        assertEquals(1, attempts)
        assertEquals(0, saves)
    }

    @Test
    fun submitAttemptWrapperGoneWhenEnabled() {
        var attempts = 0
        var saves = 0
        composeTestRule.setContent {
            MaterialTheme {
                SubmitAttemptWrapper(
                    actionLabel = "Save",
                    attemptEnabled = false,
                    testTag = "save_custom_counter_button",
                    onAttempt = { attempts++ }
                ) {
                    BlackPillButton(
                        text = "Save",
                        enabled = true,
                        onClick = { saves++ },
                        modifier = Modifier.testTag(
                            "save_custom_counter_button"
                        )
                    )
                }
            }
        }

        composeTestRule
            .onNodeWithContentDescription("Save, show what's missing")
            .assertDoesNotExist()
        composeTestRule
            .onNodeWithTag("save_custom_counter_button")
            .assertHasClickAction()
            .performClick()
        assertEquals(0, attempts)
        assertEquals(1, saves)
    }
}
