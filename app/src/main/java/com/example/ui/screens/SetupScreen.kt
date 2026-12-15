package com.example.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.DuroodRepository
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Round 19 Area A P3-7: Setup twins of the Settings
 * EditPlanDialog guards (Round 2 P3-15 / Round 4 P3).
 * Setup silently clamped a tiny years value to
 * 10,000,000/day and take(8)-truncated a typed
 * 100000000 daily target to 10000000, with Start left
 * enabled on the clamped plan.
 */
internal fun setupDailyOverMax(dailyInput: String): Boolean =
    (dailyInput.toLongOrNull() ?: 0L) >
        DuroodRepository.ONE_CRORE

internal fun setupYearsOutOfRange(yearsInput: String): Boolean {
    val parsedYears = yearsInput.toDoubleOrNull()
    if (parsedYears == null || parsedYears <= 0.0) return false
    val impliedDaily = DuroodRepository.ONE_CRORE.toDouble() /
        (parsedYears * 365.0)
    return impliedDaily >
        DuroodRepository.ONE_CRORE.toDouble() ||
        impliedDaily < 1.0
}

@Composable
fun SetupScreen(
    initialName: String,
    initialDailyTarget: Int = DuroodRepository.DEFAULT_DAILY_TARGET,
    onCompleteSetup: (displayName: String, dailyTarget: Int) -> Unit
) {
    val palette = AppThemeColors.palette
    var nameInput by remember(initialName) { mutableStateOf(initialName) }
    var dailyInput by remember(initialDailyTarget) { mutableStateOf(initialDailyTarget.toString()) }
    var yearsInput by remember(initialDailyTarget) {
        val yrs = DuroodRepository.ONE_CRORE.toDouble() / (initialDailyTarget.coerceAtLeast(1) * 365.0)
        // C-P3-2: 2 decimals so the years -> daily round-trip is exact
        // (2600/day shows 10.54, typing 10.54 back gives 2600 again).
        mutableStateOf(String.format(Locale.US, "%.2f", yrs))
    }

    // C-P3-2: typed 0 must stay 0 (Start disabled) — the old coerceIn
    // turned 0 into 1 and enabled Start with a 1/day plan.
    val parsedDaily = dailyInput.toIntOrNull()?.takeIf { it > 0 }?.coerceIn(1, DuroodRepository.ONE_CRORE.toInt()) ?: 0
    // P3-7: warn + block Start, like Settings — never
    // silently clamp/truncate into a different plan.
    val dailyOverMax = setupDailyOverMax(dailyInput)
    val yearsOutOfRange = setupYearsOutOfRange(yearsInput)
    val yearsValue = if (parsedDaily > 0) {
        DuroodRepository.ONE_CRORE.toDouble() / (parsedDaily * 365.0)
    } else {
        0.0
    }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 28.dp)
                .widthIn(max = 520.dp)
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Column {
                Text(
                    text = "FIRST STEP · SETUP",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCanvasSubtext
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Plan your 1 Crore",
                    style = MaterialTheme.typography.headlineLarge,
                    color = palette.onCanvas
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Choose how many years you want to finish in, or enter your daily count — both calculate automatically. You can change this anytime in Settings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCanvasSubtext
                )
            }

            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    OutlinedTextField(
                        value = nameInput,
                        // Round 6 Area A (setup): an initial name
                        // over 60 chars (cloud/Google allow more)
                        // froze this field — even deleting a
                        // character stayed over 60 and was
                        // rejected, exactly like the Settings
                        // edit-name field Round 5 fixed.
                        // Shortening is always allowed, and the
                        // warning below says it must come down to
                        // 60 before Start (no silent truncation).
                        onValueChange = {
                            if (it.trim().length <= 60 || it.length < nameInput.length) {
                                nameInput = it
                            }
                        },
                        label = { Text("Your Name (Display Name)") },
                        singleLine = true,
                        isError = nameInput.trim().length > 60,
                        supportingText = if (nameInput.trim().length > 60) {
                            {
                                Text(
                                    "Name is ${nameInput.trim().length} characters — " +
                                        "please shorten it to 60 or less."
                                )
                            }
                        } else {
                            null
                        },
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setup_name_input")
                    )

                    OutlinedTextField(
                        value = yearsInput,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it.isDigit() || it == '.' }
                            if (filtered.count { it == '.' } <= 1) {
                                yearsInput = filtered
                                val yrs = filtered.toDoubleOrNull()
                                if (yrs != null && yrs > 0.0) {
                                    val computedDaily = ceil(
                                        DuroodRepository.ONE_CRORE.toDouble() / (yrs * 365.0)
                                    ).toLong().coerceIn(1L, DuroodRepository.ONE_CRORE)
                                    dailyInput = computedDaily.toString()
                                }
                            }
                        },
                        label = { Text("Years to complete 1 Crore") },
                        supportingText = if (yearsOutOfRange) {
                            {
                                Text(
                                    "That needs a daily target outside 1 to 10,000,000.",
                                    color = palette.onCardSubtext
                                )
                            }
                        } else {
                            null
                        },
                        isError = yearsOutOfRange,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setup_years_input")
                    )

                    OutlinedTextField(
                        value = dailyInput,
                        onValueChange = { raw ->
                            // P3-7: no silent truncation —
                            // take(8) turned a typed
                            // 100000000 into 10000000 (the
                            // max) with no warning. Keep
                            // enough digits for the over-max
                            // warning to show and block Start.
                            val filtered = raw.filter { it.isDigit() }.take(12)
                            dailyInput = filtered
                            val daily = filtered.toLongOrNull()
                            if (daily != null && daily > 0L) {
                                val computedYears = DuroodRepository.ONE_CRORE.toDouble() / (daily * 365.0)
                                yearsInput = String.format(Locale.US, "%.2f", computedYears)
                            }
                        },
                        label = { Text("Daily Target") },
                        supportingText = if (dailyOverMax) {
                            {
                                Text(
                                    "Maximum is 10,000,000 per day.",
                                    color = palette.onCardSubtext
                                )
                            }
                        } else {
                            null
                        },
                        isError = dailyOverMax,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setup_daily_input")
                    )

                    Surface(
                        color = palette.subtleSurface,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, palette.hairline, RoundedCornerShape(10.dp))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "DAILY TARGET",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.onCardSubtext
                                )
                                Text(
                                    text = if (parsedDaily > 0) "${formatNumber(parsedDaily.toLong())} / day" else "—",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = "ESTIMATED DURATION",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.onCardSubtext
                                )
                                Text(
                                    text = if (yearsValue > 0.0) {
                                        val rounded = (yearsValue * 10.0).roundToInt() / 10.0
                                        "≈ $rounded years"
                                    } else {
                                        "—"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard
                                )
                            }
                        }
                    }
                }
            }

            BlackPillButton(
                text = "Start Journey",
                enabled = parsedDaily > 0 && !dailyOverMax &&
                    !yearsOutOfRange && nameInput.isNotBlank() &&
                    nameInput.trim().length <= 60,
                onClick = {
                    onCompleteSetup(nameInput.trim(), parsedDaily)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("setup_start_button")
            )
        }
    }
}
