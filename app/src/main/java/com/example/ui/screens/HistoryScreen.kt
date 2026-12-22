package com.example.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.capErrorDetailText
import com.example.boundedDisplayCount
import com.example.parseDateKeyOrNull
import com.example.data.local.DailyCountEntity
import com.example.groups.GroupLogic
import com.example.ui.MainUiState
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import com.example.ui.theme.appOutlinedTextFieldColors
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

// Fix 316 (smoothness): these formatters were allocated on every row
// during scroll — formatDateLabel runs per day row and the month title
// per month header, on every recomposition. One shared instance each;
// DateTimeFormatter is immutable and thread-safe.
private val DATE_LABEL_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)
private val MONTH_YEAR_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

/**
 * Round 16 Area A P3-4: Log Past Date bound aligned to
 * 2000-01-01 — the bound BackupCodec and the cloud
 * date-key validator already use. The dialog's 2020
 * bound refused logging 2000–2019 days that backup
 * restore / cloud sync happily carry.
 */
internal fun isValidLogPastDate(
    date: LocalDate,
    today: LocalDate
): Boolean = !date.isAfter(today) &&
    !date.isBefore(LocalDate.of(2000, 1, 1))

/**
 * Round 36 Area A F1: raw growth cap for the
 * Log-a-Date field. YYYY-MM-DD is 10 chars; 32
 * leaves generous room for stray spaces / a
 * longer typed attempt to still reach the named
 * date error, while a mega-paste is refused
 * whole instead of being held in state and
 * re-normalized/re-parsed by [logDateError] on
 * every recomposition. Refuse, never truncate
 * (the P3-9 no-silent-take(10) rule below).
 */
internal const val MAX_LOG_DATE_INPUT_CHARS = 32

/** Round 20 Area A P3-9: why a typed log date cannot
 *  save, in words — the dialog used to just disable Save
 *  silently. Today IS allowed (the dialog is "Log a
 *  Date" now, not "Log Past Date"); future and
 *  pre-2000 dates say so. Null = valid. */
internal fun logDateError(
    dateInput: String,
    today: LocalDate
): String? {
    val trimmed = GroupLogic.normalizeDigitInput(dateInput)
        .trim()
    if (trimmed.isEmpty()) return "Enter a date as YYYY-MM-DD."
    // Round 42 Area A F3: length-10 judge before
    // parse (shared parseDateKeyOrNull).
    val date = parseDateKeyOrNull(trimmed)
        ?: return "Enter a valid date as YYYY-MM-DD."
    return when {
        date.isAfter(today) ->
            "Date cannot be in the future."
        date.isBefore(LocalDate.of(2000, 1, 1)) ->
            "Earliest date is 2000-01-01."
        else -> null
    }
}

private data class PendingReduction(
    val dateKey: String,
    val newCount: Long,
        val oldCount: Long,
    val oldTotal: Long,
    val newTotal: Long
)

@Composable
fun HistoryScreen(
    uiState: MainUiState,
    historyDays: List<DailyCountEntity>,
    // Round 33 Area A F6: Boolean accepted — fence
    // refusal keeps the dialog + typed input.
    onEditDayCount: (dateKey: String, newCount: Long, oldCount: Long) -> Boolean,
    onOpenMessagesHistory: () -> Unit = {}
) {
    val palette = AppThemeColors.palette
    var editingDateKey by remember { mutableStateOf<String?>(null) }
    var editingInitialCount by remember { mutableStateOf(0L) }
    var showAddDateDialog by remember { mutableStateOf(false) }
    var pendingReduction by remember { mutableStateOf<PendingReduction?>(null) }

    // S-P2-4 (SM-C2): remember the sort — the full unbounded list used to be
    // re-sorted on every recomposition, including each keystroke in the edit
    // dialogs. Now it re-sorts only when the list itself changes.
    val sortedDays = remember(historyDays) { historyDays.sortedByDescending { it.dateKey } }

    // Fix 243: month/year grouping — a flat list grows into endless scrolling
    // once months pile up. Days group under their month; the current month
    // stays open, past months collapse into one row each, and past years
    // collapse into one row per year (tap a year -> its months, tap a month
    // -> its weeks, tap a week -> its days). Fix 313 adds the week level
    // (Week 1 = days 1–7 ... Week 5 = days 29–31) to this screen and the
    // group member history. Grouping is computed from the sorted list, so
    // no stored data changes shape.
    val currentYearMonth = remember(uiState.currentDate) { YearMonth.from(uiState.currentDate) }
    // Fix 313: grouping lives in HistoryGrouping.kt now (shared with the
    // group member history screen) — Year → Month → Week → Day.
    // Round 64 Area A F13: grouping
    // judges the SAME currentDate the
    // year level below uses — the
    // LocalDate.now() default could
    // disagree at a midnight / clock
    // boundary and group a day the
    // current-year level then hid.
    val (monthsMap, ungroupedDays) = remember(sortedDays, uiState.currentDate) {
        groupHistoryDays(sortedDays, uiState.currentDate)
    }

    // Fix 243: only the current month stays open; past months collapse to
    // one row each. Fix 313 adds the year level (past years collapse to
    // one row each) and the week level (only the current week stays open).
    // Round 1 Area A: keyed on the current month/week — unkeyed, a
    // month rollover while this screen stayed composed left the OLD
    // month expanded and the new current month collapsed.
    var expandedMonths by remember(currentYearMonth) { mutableStateOf(setOf(currentYearMonth)) }
    var expandedYears by remember(currentYearMonth.year) { mutableStateOf(setOf<Int>()) }
    var expandedWeeks by remember(currentYearMonth, weekOfMonth(uiState.currentDate)) {
        mutableStateOf(setOf(HistoryWeekKey(currentYearMonth, weekOfMonth(uiState.currentDate))))
    }

    val listItems = remember(monthsMap, ungroupedDays, expandedMonths, expandedYears, expandedWeeks, uiState.currentDate) {
        buildHistoryListItems(
            monthsMap = monthsMap,
            ungroupedDays = ungroupedDays,
            expandedYears = expandedYears,
            expandedMonths = expandedMonths,
            expandedWeeks = expandedWeeks,
            currentYear = uiState.currentDate.year
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .widthIn(max = 600.dp)
                .padding(top = 20.dp)
                .align(Alignment.TopCenter)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "History",
                    style = MaterialTheme.typography.headlineLarge,
                    color = palette.onCanvas
                )
                Text(
                    text = "Daily record · Edit anytime",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCanvasSubtext
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                WhiteBorderPillButton(
                    text = "Messages History",
                    onClick = onOpenMessagesHistory,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("history_messages_history_button")
                )
                WhiteBorderPillButton(
                    text = "+ Log Date",
                    onClick = { showAddDateDialog = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("history_log_date_button")
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (sortedDays.isEmpty()) {
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "No counts saved yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard
                        )
                        Text(
                            text = "Tap on the Counter or use 'Log Date' to record earlier days.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCardSubtext
                        )
                    }
                }
            } else {
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    LazyColumn(
                        contentPadding = PaddingValues(vertical = 8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(
                            listItems,
                            key = { item ->
                                when (item) {
                                    is HistoryListItem.YearHeader -> "year_${item.year}"
                                    is HistoryListItem.MonthHeader -> "month_${item.yearMonth}"
                                    is HistoryListItem.WeekHeader -> "week_${item.yearMonth}_w${item.week}"
                                    is HistoryListItem.Day -> item.day.dateKey
                                }
                            }
                        ) { item ->
                            when (item) {
                                is HistoryListItem.YearHeader -> HistoryGroupHeader(
                                    title = item.year.toString(),
                                    subtitle = if (item.monthCount == 1) "1 month" else "${item.monthCount} months",
                                    total = item.total,
                                    expanded = item.expanded,
                                    onClick = {
                                        expandedYears =
                                            if (item.year in expandedYears) expandedYears - item.year
                                            else expandedYears + item.year
                                    }
                                )
                                is HistoryListItem.MonthHeader -> HistoryGroupHeader(
                                    title = item.yearMonth.format(MONTH_YEAR_FORMATTER),
                                    subtitle = if (item.dayCount == 1) "1 day" else "${item.dayCount} days",
                                    total = item.total,
                                    expanded = item.expanded,
                                    onClick = {
                                        expandedMonths =
                                            if (item.yearMonth in expandedMonths) expandedMonths - item.yearMonth
                                            else expandedMonths + item.yearMonth
                                    }
                                )
                                is HistoryListItem.WeekHeader -> HistoryGroupHeader(
                                    title = "Week ${item.week}",
                                    subtitle = "${weekRangeLabel(item.yearMonth, item.week)} · ${if (item.dayCount == 1) "1 day" else "${item.dayCount} days"}",
                                    total = item.total,
                                    expanded = item.expanded,
                                    onClick = {
                                        val weekKey = HistoryWeekKey(item.yearMonth, item.week)
                                        expandedWeeks =
                                            if (weekKey in expandedWeeks) expandedWeeks - weekKey
                                            else expandedWeeks + weekKey
                                    }
                                )
                                is HistoryListItem.Day -> HistoryDayRow(
                                    day = item.day,
                                    today = uiState.currentDate,
                                    dailyTarget = uiState.dailyTarget,
                                    onEdit = {
                                        editingDateKey = item.day.dateKey
                                        // Round 41 Area A F4: edit seed
                                        // clamped, never raw corrupt.
                                        editingInitialCount =
                                            boundedDisplayCount(
                                                item.day.count
                                            )
                                    }
                                )
                            }
                            HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Round 7 Area A P2 (history reduction confirm live):
    // reduction detection/quoting must use the LIVE day count,
    // not the dialog-open snapshot — a tap/sync moving the day
    // while the dialog was open made a typed value a reduction
    // with no confirmation (or quoted the wrong total).
    fun liveDayCount(dateKey: String): Long =
        sortedDays.firstOrNull { it.dateKey == dateKey }?.count ?: 0L

    val activeEditKey = editingDateKey
    // Fix 246 (2 Dec 2026): after a date is added or edited, reveal it —
    // expand its month, its week and (when it belongs to a past year) its
    // year so the row is visible instead of landing silently inside a
    // collapsed group. A no-op when the groups are already open.
    fun revealDate(dateKey: String) {
        // Round 42 Area A F3: a mega key is judged by
        // length, never parsed whole; unparseable
        // still renders in the trailing flat rows.
        val date = parseDateKeyOrNull(dateKey) ?: return
        val month = YearMonth.from(date)
        expandedMonths = expandedMonths + month
        expandedWeeks = expandedWeeks + HistoryWeekKey(month, weekOfMonth(date))
        if (month.year != uiState.currentDate.year) expandedYears = expandedYears + month.year
    }
    if (activeEditKey != null) {
        EditDayCountDialog(
            dateKey = activeEditKey,
            today = uiState.currentDate,
            currentCount = editingInitialCount,
            onDismiss = { editingDateKey = null },
            onSave = { newCount ->
                val safeNew = newCount.coerceAtLeast(0L)
                val liveOld = liveDayCount(activeEditKey)
                if (safeNew < liveOld) {
                    val oldTotal = uiState.totalCount
                    val newTotal = (oldTotal - liveOld + safeNew).coerceAtLeast(0L)
                    pendingReduction = PendingReduction(
                        dateKey = activeEditKey,
                        oldCount = liveOld,
                        newCount = safeNew,
                        oldTotal = oldTotal,
                        newTotal = newTotal
                    )
                    // Reduction confirm is the next
                    // stage, not a refusal.
                    true
                } else {
                    val accepted = onEditDayCount(
                        activeEditKey, safeNew, liveOld
                    )
                    if (accepted) {
                        revealDate(activeEditKey)
                        editingDateKey = null
                    }
                    accepted
                }
            }
        )
    }

    if (showAddDateDialog) {
        val existingByDate = sortedDays.associate { it.dateKey to it.count }
        AddPastDateDialog(
            today = uiState.currentDate,
            existingByDate = existingByDate,
            onDismiss = { showAddDateDialog = false },
            onSave = { dateKey, count ->
                val safeNew = count.coerceAtLeast(0L)
                val oldDayCount = liveDayCount(dateKey)
                if (safeNew < oldDayCount) {
                    val oldTotal = uiState.totalCount
                    val newTotal = (oldTotal - oldDayCount + safeNew).coerceAtLeast(0L)
                    pendingReduction = PendingReduction(
                        dateKey = dateKey,
                        oldCount = oldDayCount,
                        newCount = safeNew,
                        oldTotal = oldTotal,
                        newTotal = newTotal
                    )
                    true
                } else {
                    val accepted = onEditDayCount(
                        dateKey, safeNew, oldDayCount
                    )
                    if (accepted) {
                        revealDate(dateKey)
                        showAddDateDialog = false
                    }
                    accepted
                }
            }
        )
    }

    val reduction = pendingReduction
    if (reduction != null) {
        var reductionRefused by remember(
            reduction.dateKey, reduction.newCount
        ) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pendingReduction = null },
            containerColor = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            title = {
                Text(
                    text = "Confirm Reduction",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                val liveOld = liveDayCount(reduction.dateKey)
                Column(
                    verticalArrangement =
                        Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Are you sure? This will reduce your total from ${formatNumber(uiState.totalCount)} to ${formatNumber((uiState.totalCount - liveOld + reduction.newCount).coerceAtLeast(0L))}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCard
                    )
                    // Round 33 Area A F6: fence refusal
                    // keeps the confirm (and the edit
                    // dialog behind it) open.
                    if (reductionRefused) {
                        Text(
                            text = "Could not save right now — please wait and try again.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.error,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag(
                                "reduction_refused_notice"
                            )
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { pendingReduction = null },
                        modifier = Modifier.testTag("cancel_reduce_day_button")
                    ) {
                        Text("Cancel", color = palette.onCardSubtext)
                    }
                    BlackPillButton(
                        text = "Yes, reduce",
                        onClick = {
                            // The day moved while this dialog was
                            // open: re-quote with live numbers and
                            // require a fresh confirmation instead
                            // of applying a different reduction
                            // than the one confirmed. If it is no
                            // longer a reduction, apply directly.
                            val liveOld = liveDayCount(reduction.dateKey)
                            if (liveOld != reduction.oldCount &&
                                reduction.newCount < liveOld
                            ) {
                                pendingReduction = reduction.copy(
                                    oldCount = liveOld,
                                    oldTotal = uiState.totalCount,
                                    newTotal = (uiState.totalCount - liveOld +
                                        reduction.newCount).coerceAtLeast(0L)
                                )
                                return@BlackPillButton
                            }
                            val accepted = onEditDayCount(
                                reduction.dateKey,
                                reduction.newCount,
                                liveOld
                            )
                            if (accepted) {
                                revealDate(reduction.dateKey)
                                pendingReduction = null
                                editingDateKey = null
                                showAddDateDialog = false
                            } else {
                                reductionRefused = true
                            }
                        },
                        modifier = Modifier.testTag("confirm_reduce_day_button")
                    )
                }
            }
        )
    }
}

// Fix 313: HistoryListItem (now with the WeekHeader level), HistoryGroupHeader
// and HistoryDayRow live in HistoryGrouping.kt, shared with the group member
// history screen so both render exactly the same blocks.

@Composable
private fun EditDayCountDialog(
    dateKey: String,
    today: LocalDate,
    currentCount: Long,
    onDismiss: () -> Unit,
    onSave: (Long) -> Boolean
) {
    val palette = AppThemeColors.palette
    var input by remember(dateKey) { mutableStateOf(currentCount.toString()) }
    var saveRefused by remember(dateKey) {
        mutableStateOf(false)
    }
    val parsed = input.toLongOrNull()?.takeIf { it in 0L..100_000_000L }
    // P3-5: over-max typed value warns, never truncates.
    val overMax = (input.toLongOrNull() ?: 0L) > 100_000_000L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = "Edit ${formatDateLabel(dateKey, today)}",
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { raw ->
                        // Round 37 Area A F2: raw cap
                        // before normalization.
                        if (acceptCappedInput(
                                raw, input,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            GroupLogic.integerInputOrNull(
                                raw, 12
                            )?.let {
                                saveRefused = false
                                input = it
                            }
                        }
                    },
                    label = { Text("Durood Count") },
                    isError = overMax || input.isBlank(),
                    supportingText = when {
                        overMax -> {
                            { Text("Maximum is 100,000,000.") }
                        }
                        // P3-7: cleared count explains
                        // the disabled Save.
                        input.isBlank() -> {
                            { Text("Enter a count.") }
                        }
                        else -> null
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("edit_day_count_input")
                )
                if (saveRefused) {
                    Text(
                        text = "Could not save right now — please wait and try again.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag(
                            "edit_day_refused_notice"
                        )
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                BlackPillButton(
                    text = "Save",
                    enabled = parsed != null,
                    onClick = {
                        val value = parsed ?: return@BlackPillButton
                        saveRefused = !onSave(value)
                    },
                    modifier = Modifier.testTag("save_day_count_button")
                )
            }
        }
    )
}

@Composable
private fun AddPastDateDialog(
    today: LocalDate,
    existingByDate: Map<String, Long>,
    onDismiss: () -> Unit,
    onSave: (String, Long) -> Boolean
) {
    val palette = AppThemeColors.palette
    var dateInput by remember(today) { mutableStateOf(today.minusDays(1).toString()) }
    var countInput by remember { mutableStateOf("") }
    // P3-9: named error instead of a silently disabled
    // Save; today allowed (dialog renamed "Log a Date").
    val dateError = logDateError(dateInput, today)
    val validDate = dateError == null
    val parsedCount = countInput.toLongOrNull()?.takeIf { it in 0L..100_000_000L }
    val countOverMax =
        (countInput.toLongOrNull() ?: 0L) > 100_000_000L
    // Round 3 Area A P3: logging a NEW date as 0 creates no row —
    // Save stays disabled instead of closing as if it saved. Zero
    // is only meaningful as a reduction of an existing day.
    val existingCount = existingByDate[dateInput.trim()] ?: 0L
    val isMeaningfulSave = parsedCount != null &&
        (parsedCount > 0L || existingCount > 0L)
    // Round 22 Area A P3-2: touched-only errors — the
    // dialog used to open with the blank count already
    // red. An error shows once its field was edited or
    // Save was attempted while invalid.
    var dateTouched by remember(today) { mutableStateOf(false) }
    var countTouched by remember { mutableStateOf(false) }
    var submitAttempted by remember { mutableStateOf(false) }
    var saveRefused by remember { mutableStateOf(false) }
    val showDateError = showFieldError(
        dateError != null, dateTouched, submitAttempted
    )
    val showCountError = showFieldError(
        countOverMax || countInput.isBlank(),
        countTouched, submitAttempted
    )
    val saveEnabled = validDate && isMeaningfulSave

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Text(
                text = "Log a Date",
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = dateInput,
                    // P3-9: no silent take(10) truncation —
                    // a longer paste shows the date error
                    // instead of quietly becoming a
                    // different valid date. Urdu digits
                    // normalize (P3-4).
                    // Round 36 Area A F1: growth past
                    // MAX_LOG_DATE_INPUT_CHARS raw chars
                    // is refused whole (judged BEFORE
                    // normalization, so a mega-paste is
                    // never copied into state or
                    // re-parsed per recomposition);
                    // shortening always allowed. A
                    // refused paste keeps the previous
                    // value and its named error state.
                    // Round 38 Area A F3: touched flips
                    // only on an ACCEPTED edit (like
                    // the count field below) — it used
                    // to flip before the cap, so a
                    // refused paste was not the
                    // side-effect-free no-op claimed
                    // above: it revealed the date
                    // error on an unchanged value.
                    onValueChange = {
                        if (acceptCappedInput(
                                it, dateInput,
                                MAX_LOG_DATE_INPUT_CHARS
                            )
                        ) {
                            dateTouched = true
                            dateInput = GroupLogic
                                .normalizeDigitInput(it)
                        }
                    },
                    label = { Text("Date (YYYY-MM-DD)") },
                    isError = showDateError,
                    supportingText = if (showDateError) {
                        dateError?.let { error ->
                            { Text(error) }
                        }
                    } else {
                        null
                    },
                    singleLine = true,
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = countInput,
                    onValueChange = { raw ->
                        if (acceptCappedInput(
                                raw, countInput,
                                MAX_NUMERIC_INPUT_RAW_CHARS
                            )
                        ) {
                            GroupLogic.integerInputOrNull(
                                raw, 12
                            )?.let {
                                countTouched = true
                                countInput = it
                            }
                        }
                    },
                    isError = showCountError,
                    supportingText = when {
                        !showCountError -> null
                        countOverMax -> {
                            { Text("Maximum is 100,000,000.") }
                        }
                        countInput.isBlank() -> {
                            { Text("Enter a count.") }
                        }
                        else -> null
                    },
                    label = {
                        val existing = existingByDate[dateInput.trim()]
                        Text(
                            if (existing != null) {
                                "Count (current: ${formatNumber(
                                    boundedDisplayCount(existing)
                                )})"
                            } else {
                                "Count"
                            }
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (saveRefused) {
                    Text(
                        text = "Could not save right now — please wait and try again.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.error,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag(
                            "log_date_refused_notice"
                        )
                    )
                }
                if (parsedCount == 0L && existingCount == 0L &&
                    (countTouched || submitAttempted)
                ) {
                    Text(
                        text = "Enter a count above 0 to log this date.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onCardSubtext
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = palette.onCardSubtext)
                }
                // P3-2: disabled Save still takes the tap
                // as a submit attempt via the wrapper, so
                // the untouched blank count reveals why.
                // Round 23 Area A P3: labeled Role.Button
                // wrapper, one semantics node (see
                // SubmitAttemptWrapper).
                SubmitAttemptWrapper(
                    actionLabel = "Save",
                    attemptEnabled = !saveEnabled,
                    onAttempt = { submitAttempted = true }
                ) {
                    // Round 24 Area A F1: enabled pill
                    // with disabled styling while invalid
                    // (tap = submit attempt, no Disabled
                    // semantics merging into the wrapper).
                    BlackPillButton(
                        text = "Save",
                        visualDisabled = !saveEnabled,
                        onClick = {
                            if (saveEnabled && validDate &&
                                isMeaningfulSave &&
                                parsedCount != null
                            ) {
                                saveRefused = !onSave(
                                    dateInput.trim(),
                                    parsedCount
                                )
                            } else if (!saveEnabled) {
                                submitAttempted = true
                            }
                        }
                    )
                }
            }
        }
    )
}

fun formatDateLabel(dateKey: String, today: LocalDate = LocalDate.now()): String {
    // Round 42 Area A F3: length-10 judge before
    // parse — a mega key never reaches the parser.
    val date = parseDateKeyOrNull(dateKey)
    return if (date != null) {
        val formatted = date.format(DATE_LABEL_FORMATTER)
        when (date) {
            today -> "Today · $formatted"
            today.minusDays(1) -> "Yesterday · $formatted"
            else -> formatted
        }
    } else {
        // Round 39 Area A F1: a corrupt (legacy /
        // salvaged) dateKey rendered WHOLE here —
        // the day row, its TalkBack edit label, the
        // edit-dialog title and the Stats best-day
        // line all spoke a mega-string. The label
        // is display only (edit identity keeps the
        // raw key), so cap the fallback like the
        // sync warning's malformed day keys (40).
        capErrorDetailText(dateKey, 40)
    }
}

/**
 * Round 39 Area A F1: testTag suffix for a day
 * row. A corrupt mega dateKey rode whole into
 * "history_row_<key>" / "edit_day_<key>" tags;
 * bound it the same 40 chars as the label.
 * Real ISO keys (10 chars) are unchanged.
 * Pure for tests.
 */
internal fun boundedDateKeyTag(dateKey: String): String =
    capErrorDetailText(dateKey, 40)
