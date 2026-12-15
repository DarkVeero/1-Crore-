package com.example

import com.example.ui.screens.editPlanSaveEnabled
import com.example.ui.screens.editPlanYearsInputInvalid
import com.example.ui.screens.editPlanYearsOutOfRange
import com.example.ui.screens.showFieldError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale

// Round 22 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound22Test {

    // P3-1: computed formatted years must not block Save.
    // Remaining 10 at 1/day formats to "0.03" years, which
    // reads back as 0.91/day (out of range) — the old raw
    // !yearsOutOfRange gate disabled Save on open with no
    // error shown. The computed value was never typed, so
    // yearsEditInvalid is false and Save stays enabled.
    @Test
    fun editPlanComputedYearsDoNotBlockSave() {
        val remaining = 10L
        val daily = 1
        val formattedYears = String.format(
            Locale.US, "%.2f",
            remaining.toDouble() / (daily * 365.0)
        )
        assertEquals("0.03", formattedYears)
        // The trap: the formatted text IS out of range.
        assertTrue(editPlanYearsOutOfRange(formattedYears, remaining))
        assertTrue(
            editPlanYearsInputInvalid(formattedYears, remaining)
        )
        // But as a computed (not typed) value it never set
        // yearsEditInvalid, so Save is enabled for 1/day.
        assertTrue(
            editPlanSaveEnabled(
                parsedDaily = daily,
                dailyOverMax = false,
                yearsEditInvalid = false,
                targetComplete = false
            )
        )
        // The same value TYPED sets yearsEditInvalid in
        // onValueChange, and that still blocks Save.
        assertFalse(
            editPlanSaveEnabled(
                parsedDaily = daily,
                dailyOverMax = false,
                yearsEditInvalid = true,
                targetComplete = false
            )
        )
        // Other gates unchanged.
        assertFalse(
            editPlanSaveEnabled(0, false, false, false)
        )
        assertFalse(
            editPlanSaveEnabled(1, true, false, false)
        )
        // Target complete: years inert, daily still saves.
        assertTrue(
            editPlanSaveEnabled(1, false, true, true)
        )
    }

    // P3-2: blank/invalid fields do not open red — the
    // error explaining the disabled Save/Start shows only
    // after the field was edited or a submit attempted.
    @Test
    fun fieldErrorsAreTouchedOnly() {
        // Invalid but untouched, no attempt: hidden
        // (Custom create / Log a Date / Setup on open).
        assertFalse(showFieldError(true, false, false))
        // Edited into invalid (e.g. cleared): shown.
        assertTrue(showFieldError(true, true, false))
        // Untouched but Save/Start attempted: shown.
        assertTrue(showFieldError(true, false, true))
        // Valid never shows, touched or not.
        assertFalse(showFieldError(false, true, true))
        assertFalse(showFieldError(false, false, false))
    }
}
