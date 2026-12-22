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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.testTag as semanticsTestTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.boundedStrippedNameCore
import com.example.data.DuroodRepository
import com.example.groups.GroupLogic
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.formatEstimatedDuration
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.util.Locale
import kotlin.math.ceil

/**
 * Round 19 Area A P3-7: Setup twins of the Settings
 * EditPlanDialog guards (Round 2 P3-15 / Round 4 P3).
 * Setup silently clamped a tiny years value to
 * 10,000,000/day and take(8)-truncated a typed
 * 100000000 daily target to 10000000, with Start left
 * enabled on the clamped plan.
 */
internal fun setupDailyOverMax(dailyInput: String): Boolean =
    (GroupLogic.normalizeDigitInput(dailyInput)
        .toLongOrNull() ?: 0L) >
        DuroodRepository.ONE_CRORE

internal fun setupYearsOutOfRange(yearsInput: String): Boolean {
    val parsedYears = GroupLogic.normalizeDigitInput(yearsInput)
        .toDoubleOrNull()
    if (parsedYears == null || parsedYears <= 0.0) return false
    val impliedDaily = DuroodRepository.ONE_CRORE.toDouble() /
        (parsedYears * 365.0)
    return impliedDaily >
        DuroodRepository.ONE_CRORE.toDouble() ||
        impliedDaily < 1.0
}

/** Round 20 Area A P3-4: a years value the user typed
 *  that cannot stand as a plan — blank (cleared), not a
 *  number, zero/negative, or implying a daily target
 *  outside 1..10,000,000. While the years field holds
 *  such a value, Start is disabled and the summary shows
 *  invalid instead of the old clamped/stale plan. (A
 *  daily-driven plan whose formatted years read "0.00"
 *  at the 10,000,000/day max is NOT this: that value was
 *  computed, not typed — see yearsEditInvalid.) */
internal fun setupYearsInputInvalid(yearsInput: String): Boolean {
    val parsed = GroupLogic.normalizeDigitInput(yearsInput)
        .trim().toDoubleOrNull()
    return parsed == null || parsed <= 0.0 ||
        setupYearsOutOfRange(yearsInput)
}

/**
 * Round 22 Area A P3-2: touched-only field errors. A
 * blank/invalid field must not open red with an error
 * message before the user has done anything (Custom
 * create, Log a Date and Setup all did). The error —
 * which explains why Save/Start is disabled — shows
 * only once the field itself was edited (touched) or a
 * submit was attempted with it still invalid. The
 * disabled confirm button stays tappable through a
 * wrapper so that attempt can reveal the errors.
 */
internal fun showFieldError(
    invalid: Boolean,
    touched: Boolean,
    submitAttempted: Boolean
): Boolean = invalid && (touched || submitAttempted)

/**
 * Round 23 Area A P3: label for the disabled-confirm
 * submit-attempt wrapper — it names the action the
 * user sees ("Save" / "Create" / "Start Journey")
 * and what tapping it actually does while the confirm
 * is disabled: reveal the missing/invalid fields.
 */
internal fun submitAttemptContentDescription(
    actionLabel: String
): String = "$actionLabel, show what's missing"

/**
 * Round 23 Area A P3: the Round 22 touched-only
 * wrappers (Custom counter, Log a Date, Setup) were
 * unlabeled clickables — TalkBack landed on a
 * nameless node next to the disabled "Save" button.
 * While the confirm is not yet valid the merged
 * node is labeled "<action>, show what's missing"
 * and carries the confirm testTag, so the tag always
 * sits on the node that takes the tap. Once the
 * confirm is valid the wrapper adds no semantics at
 * all and the inner button is the sole node, tag
 * included.
 *
 * Round 24 Area A F1: the inner pill must NOT be a
 * truly disabled Button in the attempt state. The
 * Round 23 clearAndSetSemantics on it cleared only
 * its descendants — Button's own Role/Disabled
 * semantics live on the same layout node as that
 * modifier, so Disabled merged straight into this
 * wrapper and TalkBack announced the attempt control
 * as disabled. Callers now render the pill enabled
 * with disabled styling (BlackPillButton
 * visualDisabled) and route its tap to the attempt;
 * no Disabled property exists to merge, and the
 * merged node is an enabled button.
 *
 * Round 25 Area A F5: the wrapper itself must NOT be
 * clickable either. Round 23/24 had BOTH this
 * wrapper's clickable and the enabled inner pill —
 * two focusable/clickable nodes for one control
 * (keyboard/D-pad landed twice; merged TalkBack
 * semantics hid it).
 *
 * Cluster A fix (22 Dec 2026): the Round 25 shape
 * (semantics-only mergeDescendants wrapper) never
 * worked — the inner pill is a Material Button, a
 * merging-semantics boundary, so its Role/OnClick
 * do NOT merge up into the wrapper. TalkBack heard
 * "<action>, show what's missing" as a non-actionable
 * label, then a separate "<action>" button. The
 * wrapper now clearAndSetSemantics into ONE node
 * carrying label + text + Role.Button + OnClick
 * delegating to [onAttempt] (the same attempt the
 * pill's touch tap routes to). Round 2: clearing
 * alone left the inner Button's OnClick in the
 * UNMERGED tree (a merging boundary survives
 * clearing there), so the attempt-state pill
 * (BlackPillButton visualDisabled) is now a
 * semantics-free tap surface — exactly one
 * clickable node exists in either tree. Touch
 * still lands on the pill.
 */
@Composable
internal fun SubmitAttemptWrapper(
    actionLabel: String,
    attemptEnabled: Boolean,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    onAttempt: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier.then(
            if (attemptEnabled) {
                Modifier.clearAndSetSemantics {
                    contentDescription =
                        submitAttemptContentDescription(actionLabel)
                    text = AnnotatedString(actionLabel)
                    role = Role.Button
                    onClick {
                        onAttempt?.invoke()
                        true
                    }
                    if (testTag != null) {
                        this.semanticsTestTag = testTag
                    }
                }
            } else {
                Modifier
            }
        )
    ) {
        content()
    }
}

/** P3-4 summary daily line: the TYPED daily value, never
 *  the clamped one; invalid years edit shows invalid. */
internal fun setupSummaryDailyText(
    dailyInput: String,
    yearsEditInvalid: Boolean
): String {
    if (yearsEditInvalid) return "—"
    val typed = GroupLogic.normalizeDigitInput(dailyInput)
        .toLongOrNull()
    return if (typed != null && typed > 0L) {
        "${formatNumber(typed)} / day"
    } else {
        "—"
    }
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

    // P3-4: true while the YEARS field holds a typed
    // value that is not a valid plan (cleared / zero /
    // out of range). Editing daily clears it (the daily
    // value drives, years reformats); a computed "0.00"
    // years at max daily never sets it.
    var yearsEditInvalid by remember { mutableStateOf(false) }
    // P3-2: touched-only errors — a blank name must not
    // open red; its error shows after the field is
    // edited or Start is attempted while invalid.
    var nameTouched by remember { mutableStateOf(false) }
    var dailyTouched by remember { mutableStateOf(false) }
    var submitAttempted by remember { mutableStateOf(false) }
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
    // P3-2: which errors are visible yet (touched-only).
    // Years already is: yearsEditInvalid only ever sets
    // from a typed years edit.
    // Round 56 Area A F2: judge the CLEANED name —
    // invisible-only is blank (error shown, Start
    // disabled, input kept, no false setup).
    val cleanName = boundedStrippedNameCore(nameInput)
        .orEmpty()
    val showNameError = showFieldError(
        cleanName.isEmpty() || cleanName.length > 60,
        nameTouched, submitAttempted
    )
    val showDailyError = showFieldError(
        dailyOverMax || dailyInput.isBlank() ||
            dailyInput.toLongOrNull() == 0L,
        dailyTouched, submitAttempted
    )
    // P3-1 twin: no raw !yearsOutOfRange gate — a typed
    // out-of-range years already sets yearsEditInvalid,
    // and a computed formatted years must never block.
    val startEnabled = parsedDaily > 0 && !dailyOverMax &&
        !yearsEditInvalid &&
        cleanName.isNotEmpty() &&
        cleanName.length <= 60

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
                            // Round 35 Area A F6: raw-
                            // length cap too (whitespace
                            // paste); shortening always
                            // allowed.
                            // Round 38 Area A F3: touched
                            // flips only on an ACCEPTED
                            // edit (like the numeric
                            // fields) — a refused blank
                            // mega-paste left the value
                            // unchanged but turned the
                            // untouched blank name red.
                            if (acceptNameInput(
                                    it, nameInput, 60
                                )
                            ) {
                                nameTouched = true
                                nameInput = it
                            }
                        },
                        label = { Text("Your Name (Display Name)") },
                        singleLine = true,
                        // P3-2: red + explanation only once
                        // touched or Start attempted — a
                        // blank name does not open red.
                        isError = showNameError,
                        supportingText = when {
                            !showNameError -> null
                            // P3-7: blank name explains
                            // the disabled Start.
                            cleanName.isEmpty() -> {
                                { Text("Enter your name.") }
                            }
                            cleanName.length > 60 -> {
                                {
                                    Text(
                                        "Name is ${cleanName.length} characters — " +
                                            "please shorten it to 60 or less."
                                    )
                                }
                            }
                            else -> null
                        },
                        colors = appOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("setup_name_input")
                    )

                    OutlinedTextField(
                        value = yearsInput,
                        onValueChange = { raw ->
                            // P3-4: Urdu/Arabic-Indic digits
                            // normalize to ASCII first — the
                            // isDigit filter kept them and
                            // toDoubleOrNull then failed.
                            // Round 35 Area A F2/F6: the
                            // shared Settings normalization
                            // — a comma / Arabic decimal
                            // separator folds to a dot
                            // ("1,5" is 1.5 years, not 15)
                            // and the input is length-capped.
                            // Round 37 Area A F2: raw cap
                            // before normalization; a
                            // refused mega-paste changes
                            // nothing shown.
                            if (!acceptCappedInput(
                                    raw, yearsInput,
                                    MAX_NUMERIC_INPUT_RAW_CHARS
                                )
                            ) {
                                return@OutlinedTextField
                            }
                            // Round 61 Area A F3: sign /
                            // letter / slash paste refuses
                            // whole, like Edit Plan.
                            val filtered =
                                normalizeYearsInputOrNull(raw)
                                    ?: return@OutlinedTextField
                            if (filtered.count { it == '.' } <= 1) {
                                yearsInput = filtered
                                val yrs = filtered.toDoubleOrNull()
                                if (yrs != null && yrs > 0.0 &&
                                    !setupYearsOutOfRange(filtered)
                                ) {
                                    // In-range: implied daily is
                                    // within 1..ONE_CRORE, no
                                    // clamp needed or shown.
                                    val computedDaily = ceil(
                                        DuroodRepository.ONE_CRORE.toDouble() / (yrs * 365.0)
                                    ).toLong()
                                    dailyInput = computedDaily.toString()
                                    yearsEditInvalid = false
                                } else {
                                    // Cleared / zero / out of
                                    // range: do NOT write a
                                    // clamped daily — summary
                                    // shows invalid, Start off.
                                    yearsEditInvalid = true
                                }
                            }
                        },
                        label = { Text("Years to complete 1 Crore") },
                        supportingText = if (yearsEditInvalid) {
                            {
                                Text(
                                    when {
                                        yearsInput.isBlank() ->
                                            "Enter the years, or edit the daily target below."
                                        yearsOutOfRange ->
                                            "That needs a daily target outside 1 to 10,000,000."
                                        else ->
                                            "Enter a valid number of years."
                                    },
                                    color = palette.onCardSubtext
                                )
                            }
                        } else {
                            null
                        },
                        isError = yearsEditInvalid,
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
                            // Round 37 Area A F2: raw cap
                            // before normalization; a
                            // refused mega-paste must not
                            // clear a standing invalid-
                            // years block or mark touched.
                            if (!acceptCappedInput(
                                    raw, dailyInput,
                                    MAX_NUMERIC_INPUT_RAW_CHARS
                                )
                            ) {
                                return@OutlinedTextField
                            }
                            // P3-7: no silent truncation —
                            // take(8) turned a typed
                            // 100000000 into 10000000 (the
                            // max) with no warning. Keep
                            // enough digits for the over-max
                            // warning to show and block Start.
                            // Round 60 Area A F4:
                            // sign/decimal paste
                            // refuses whole (no
                            // touched / years side
                            // effects).
                            val filtered = GroupLogic
                                .integerInputOrNull(raw, 12)
                                ?: return@OutlinedTextField
                            dailyTouched = true
                            dailyInput = filtered
                            yearsEditInvalid = false
                            val daily = filtered.toLongOrNull()
                            if (daily != null && daily > 0L) {
                                val computedYears = DuroodRepository.ONE_CRORE.toDouble() / (daily * 365.0)
                                yearsInput = String.format(Locale.US, "%.2f", computedYears)
                            }
                        },
                        label = { Text("Daily Target") },
                        supportingText = when {
                            // P3-2: touched-only error.
                            !showDailyError -> null
                            dailyOverMax -> {
                                {
                                    Text(
                                        "Maximum is 10,000,000 per day.",
                                        color = palette.onCardSubtext
                                    )
                                }
                            }
                            // P3-7: blank/zero daily
                            // explains the disabled Start.
                            dailyInput.isBlank() -> {
                                {
                                    Text(
                                        "Enter a daily target, or edit the years above.",
                                        color = palette.onCardSubtext
                                    )
                                }
                            }
                            dailyInput.toLongOrNull() == 0L -> {
                                {
                                    Text(
                                        "Daily target must be at least 1.",
                                        color = palette.onCardSubtext
                                    )
                                }
                            }
                            else -> null
                        },
                        isError = showDailyError,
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
                                    // P3-4: typed value, not
                                    // the clamped parsedDaily.
                                    text = setupSummaryDailyText(
                                        dailyInput, yearsEditInvalid
                                    ),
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
                                    text = when {
                                        // Typed years, honestly,
                                        // even when invalid as a
                                        // plan; blank shows —.
                                        yearsEditInvalid -> {
                                            val typedYears = yearsInput
                                                .toDoubleOrNull()
                                            if (typedYears != null &&
                                                typedYears > 0.0
                                            ) {
                                                // P3-3: days
                                                // under a year,
                                                // singular year.
                                                formatEstimatedDuration(
                                                    typedYears
                                                )
                                            } else {
                                                "—"
                                            }
                                        }
                                        dailyOverMax -> "—"
                                        yearsValue > 0.0 ->
                                            formatEstimatedDuration(
                                                yearsValue
                                            )
                                        else -> "—"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard
                                )
                            }
                        }
                    }
                }
            }

            // P3-2: while Start is disabled the wrapper
            // still takes the tap as a submit attempt, so
            // the untouched invalid fields reveal why.
            // Round 23 Area A P3: labeled Role.Button
            // wrapper, one semantics node (see
            // SubmitAttemptWrapper).
            SubmitAttemptWrapper(
                actionLabel = "Start Journey",
                attemptEnabled = !startEnabled,
                modifier = Modifier.fillMaxWidth(),
                testTag = "setup_start_button",
                onAttempt = { submitAttempted = true }
            ) {
                // Round 24 Area A F1: enabled pill with
                // disabled styling while invalid — its
                // tap is the submit attempt, and no
                // Disabled semantics merge into the
                // wrapper. The testTag sits on the
                // wrapper in that state, here once valid.
                BlackPillButton(
                    text = "Start Journey",
                    visualDisabled = !startEnabled,
                    onClick = {
                        if (startEnabled) {
                            onCompleteSetup(cleanName, parsedDaily)
                        } else {
                            submitAttempted = true
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (startEnabled) {
                                Modifier.testTag("setup_start_button")
                            } else {
                                Modifier
                            }
                        )
                )
            }
        }
    }
}
