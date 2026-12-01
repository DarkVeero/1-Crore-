package com.example.ui.auth

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Fix 193 (DIAGNOSTIC, temporary — remove once the sign-in freeze is
 * fixed): shows the exact sign-in step on screen, so the owner only has
 * to READ one line and tell us where it stops. The sign-in hangs AFTER
 * the Google account is picked (sheet works, Firebase sign-in has a
 * 30 s timeout that never fires, no error, no browser fallback), so the
 * freeze is somewhere between "account picked" and "Home draws" — and
 * reading the code cannot find it. Each milestone sets the step; the
 * overlay in AppNavigation shows it. If a step stays on screen forever,
 * the freeze is IN that step.
 */
object SignInDiag {
    private val _step = MutableStateFlow("")
    val step: StateFlow<String> = _step

    fun set(text: String) {
        _step.value = text
    }

    fun clear() {
        _step.value = ""
    }
}
