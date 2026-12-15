package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.ui.StatusMessageHolder
import com.example.ui.StatusPresentation
import com.example.ui.components.BlackPillButton
import com.example.ui.screens.FloatingButtonHomeToggleRow
import com.example.ui.screens.SubmitAttemptWrapper
import com.example.ui.statusPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 24 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound24Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1: the submit-attempt wrapper must announce as an
    // ENABLED button. The inner pill is enabled with
    // disabled styling; a truly disabled Button merged
    // its Disabled semantics into the wrapper
    // (clearAndSetSemantics clears descendants only).
    @Test
    fun submitAttemptWrapperIsEnabledNotDisabled() {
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

        val wrapper = composeTestRule.onNodeWithContentDescription(
            "Start Journey, show what's missing"
        )
        wrapper.assertHasClickAction()
        wrapper.assertIsEnabled()
        assertFalse(
            wrapper.fetchSemanticsNode().config
                .contains(SemanticsProperties.Disabled)
        )
        assertEquals(
            Role.Button,
            wrapper.fetchSemanticsNode()
                .config[SemanticsProperties.Role]
        )
        composeTestRule.onNodeWithTag("setup_start_button")
            .assertIsEnabled()
            .performClick()
        assertEquals(1, attempts)
    }

    // F2: every status set bumps the generation, same
    // text included, and the clear is guarded to the
    // shown generation — a timer/snackbar for the first
    // "Name updated" can never wipe the second.
    @Test
    fun statusGenerationSameTextAndGuardedClear() {
        val holder = StatusMessageHolder()
        holder.value = "Name updated"
        val first = holder.state.value
        holder.value = "Name updated"
        val second = holder.state.value
        assertEquals("Name updated", second.text)
        assertEquals(first.generation + 1L, second.generation)

        // Stale generation clear: no wipe.
        holder.clearIfCurrent(first.generation)
        assertEquals("Name updated", holder.state.value.text)
        assertEquals(
            second.generation, holder.state.value.generation
        )

        // Shown generation clear: clears, generation moves.
        holder.clearIfCurrent(second.generation)
        assertNull(holder.state.value.text)
        assertEquals(
            second.generation + 1L,
            holder.state.value.generation
        )
    }

    // F2: a status covered by the Settings local notice
    // is NOT consumed; it presents when revealed or on
    // leaving Settings. Consumed tracking is by
    // generation, so a same-text replacement presents
    // again even after the first was consumed.
    @Test
    fun statusConsumedOnlyWhenShown() {
        // Settings, local notice covering the status: wait,
        // do not consume.
        assertEquals(
            StatusPresentation.WAIT,
            statusPresentation(
                statusHasBanner = true,
                statusShownInBanner = false,
                canPresentPopups = true,
                generation = 5L,
                consumedGeneration = null
            )
        )
        // Notice cleared, status now the banner: consume.
        assertEquals(
            StatusPresentation.CONSUME_BANNER,
            statusPresentation(
                statusHasBanner = true,
                statusShownInBanner = true,
                canPresentPopups = true,
                generation = 5L,
                consumedGeneration = null
            )
        )
        // Left Settings while still covered (never
        // consumed): snackbar on the new route.
        assertEquals(
            StatusPresentation.SNACKBAR,
            statusPresentation(
                statusHasBanner = false,
                statusShownInBanner = false,
                canPresentPopups = true,
                generation = 5L,
                consumedGeneration = null
            )
        )
        // Already consumed generation: no stale snackbar.
        assertEquals(
            StatusPresentation.WAIT,
            statusPresentation(
                statusHasBanner = false,
                statusShownInBanner = false,
                canPresentPopups = true,
                generation = 5L,
                consumedGeneration = 5L
            )
        )
        // Same text, new generation: presents again.
        assertEquals(
            StatusPresentation.SNACKBAR,
            statusPresentation(
                statusHasBanner = false,
                statusShownInBanner = false,
                canPresentPopups = true,
                generation = 6L,
                consumedGeneration = 5L
            )
        )
        // Popups blocked: wait without consuming.
        assertEquals(
            StatusPresentation.WAIT,
            statusPresentation(
                statusHasBanner = false,
                statusShownInBanner = false,
                canPresentPopups = false,
                generation = 6L,
                consumedGeneration = 5L
            )
        )
    }

    // F3: the floating-button row is the ONE labeled
    // switch; the inner ON/OFF pill is visual only — no
    // duplicate unlabeled clickable, no inner testTag.
    @Test
    fun floatingToggleRowIsSoleSwitchNode() {
        var enabled by mutableStateOf(false)
        composeTestRule.setContent {
            MaterialTheme {
                FloatingButtonHomeToggleRow(
                    isEnabled = enabled,
                    onToggle = { enabled = !enabled }
                )
            }
        }

        composeTestRule
            .onNodeWithTag("home_floating_button_toggle")
            .assertDoesNotExist()
        assertEquals(
            1,
            composeTestRule.onAllNodes(hasClickAction())
                .fetchSemanticsNodes().size
        )
        val row = composeTestRule
            .onNodeWithContentDescription("Floating button")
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
        composeTestRule.onNodeWithTag("home_floating_button_row")
            .performClick()
        assertEquals(
            "On",
            composeTestRule
                .onNodeWithContentDescription("Floating button")
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
        )
    }
}
