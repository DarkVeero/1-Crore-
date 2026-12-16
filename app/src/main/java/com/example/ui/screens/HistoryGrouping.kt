package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.boundedDisplayCount
import com.example.boundedDisplayDailyTarget
import com.example.boundedDisplayTotal
import com.example.parseDateKeyOrNull
import com.example.saturatingAddLong
import com.example.data.BackupCodec
import com.example.data.local.DailyCountEntity
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

// Fix 313 (6 Dec 2026): shared history hierarchy — Year → Month → Week →
// Day — used by HistoryScreen (own Durood) and MemberHistoryScreen
// (group member's Durood) so both render exactly the same blocks.
// Owner order (10:02 PKT): yearly blocks on top, month blocks inside
// each year, week blocks inside each month — Week 1 = days 1–7,
// Week 2 = 8–14, Week 3 = 15–21, Week 4 = 22–28, Week 5 = leftover
// days 29–31 (any extra days land in week 5, never a 6th).

data class HistoryWeekKey(val yearMonth: YearMonth, val week: Int)

/** Week of the month for a date: 1–7 → 1, 8–14 → 2, 15–21 → 3, 22–28 → 4, 29–31 → 5. */
fun weekOfMonth(date: LocalDate): Int =
    ((date.dayOfMonth - 1) / 7 + 1).coerceIn(1, 5)

/** Short range label for a week block, e.g. "1–7 Dec", "29–31 Dec". */
fun weekRangeLabel(yearMonth: YearMonth, week: Int): String {
    // Round 63 Area A F10: week label guard
    // — a corrupt week 0 / 6 / negative
    // labelled "-6–0 Dec" / "36–31 Dec".
    // The label clamps to the real 1..5
    // week blocks, like weekOfMonth.
    val safeWeek = week.coerceIn(1, 5)
    val startDay = (safeWeek - 1) * 7 + 1
    val endDay = minOf(
        safeWeek * 7, yearMonth.lengthOfMonth()
    )
    val monthShort = yearMonth.format(DateTimeFormatter.ofPattern("MMM", Locale.US))
    return "$startDay–$endDay $monthShort"
}

// Fix 243: one flat list item per day grows without end; months and years
// collapse into a single tappable row each. Fix 313 adds the week level.
sealed interface HistoryListItem {
    data class YearHeader(val year: Int, val total: Long, val monthCount: Int, val expanded: Boolean) : HistoryListItem
    data class MonthHeader(val yearMonth: YearMonth, val total: Long, val dayCount: Int, val expanded: Boolean) : HistoryListItem
    data class WeekHeader(val yearMonth: YearMonth, val week: Int, val total: Long, val dayCount: Int, val expanded: Boolean) : HistoryListItem
    data class Day(val day: DailyCountEntity) : HistoryListItem
}

/**
 * Groups days (already sorted newest-first) by YearMonth. Days whose
 * dateKey does not parse fall through to the trailing flat rows.
 * Same grouping HistoryScreen has used since Fix 243.
 */
/**
 * Round 64 Area A F13: duplicate
 * (userId, dateKey) rows dedup to ONE
 * day — the copy with the highest
 * clamped count wins, ties keep the
 * latest updatedAtMillis. A duplicated
 * row (merged / re-synced list) fed
 * header totals, day counts and the
 * Stats active/average twice. Order
 * of first appearance is preserved.
 * Pure.
 */
internal fun dedupHistoryDays(
    days: List<DailyCountEntity>
): List<DailyCountEntity> {
    val best = linkedMapOf<Pair<String, String>,
        DailyCountEntity>()
    for (day in days) {
        val key = day.userId to day.dateKey
        val previous = best[key]
        if (previous == null ||
            boundedDisplayCount(day.count) >
            boundedDisplayCount(previous.count) ||
            (boundedDisplayCount(day.count) ==
                boundedDisplayCount(previous.count) &&
                day.updatedAtMillis >
                previous.updatedAtMillis)
        ) {
            best[key] = day
        }
    }
    return best.values.toList()
}

fun groupHistoryDays(
    days: List<DailyCountEntity>,
    today: LocalDate = LocalDate.now()
): Pair<LinkedHashMap<YearMonth, MutableList<DailyCountEntity>>, List<DailyCountEntity>> {
    val months = linkedMapOf<YearMonth, MutableList<DailyCountEntity>>()
    val ungrouped = mutableListOf<DailyCountEntity>()
    for (day in dedupHistoryDays(days)) {
        // Round 42 Area A F3: length-10 judge before
        // parse; mega keys fall to the flat rows.
        // Round 63 Area A F10: the stats
        // window (2000-01-01..today+2, the
        // BackupCodec / validStatsDays
        // window) judges grouping too — a
        // future (2999) or ancient (0001)
        // day grouped into its own year /
        // month / week headers and fed
        // their totals, while Stats excluded
        // it. Out-of-window days trail as
        // flat rows (never lost, never in a
        // header total), like unparseable
        // keys.
        val yearMonth = day.dateKey
            .takeIf {
                BackupCodec.isValidDateKey(it, today)
            }
            ?.let { parseDateKeyOrNull(it) }
            ?.let { YearMonth.from(it) }
        if (yearMonth == null) ungrouped.add(day)
        else months.getOrPut(yearMonth) { mutableListOf() }.add(day)
    }
    return months to ungrouped
}

/** Round 63 Area A F10: header totals
 *  saturate — sumOf wrapped past
 *  Long.MAX on a corrupt duplicate-heavy
 *  list and the header total went
 *  negative. Each day still clamps via
 *  [boundedDisplayCount]. Pure. */
internal fun historyHeaderTotal(
    days: List<DailyCountEntity>
): Long = days.fold(0L) { acc, day ->
    saturatingAddLong(
        acc, boundedDisplayCount(day.count)
    )
}

/**
 * Builds the flat list for the LazyColumn: years newest-first; the
 * current year shows its months directly, past years collapse to one row
 * each; an open month shows its weeks (newest first), an open week shows
 * its days. Ungroupable days trail at the end, as before.
 */
fun buildHistoryListItems(
    monthsMap: Map<YearMonth, List<DailyCountEntity>>,
    ungroupedDays: List<DailyCountEntity>,
    expandedYears: Set<Int>,
    expandedMonths: Set<YearMonth>,
    expandedWeeks: Set<HistoryWeekKey>,
    currentYear: Int
): List<HistoryListItem> {
    // Round 64 Area A F13: dedup here
    // too — a caller handing a raw
    // (ungrouped-by-groupHistoryDays)
    // map must not double-count a
    // duplicate dateKey in headers.
    val dedupedMonths = monthsMap.mapValues {
        (_, monthDays) -> dedupHistoryDays(monthDays)
    }
    val dedupedUngrouped =
        dedupHistoryDays(ungroupedDays)
    return buildList {
        val yearsDesc = dedupedMonths.keys.map { it.year }.distinct().sortedDescending()
        for (year in yearsDesc) {
            val monthsInYear = dedupedMonths.keys.filter { it.year == year }.sortedDescending()
            if (year == currentYear) {
                for (yearMonth in monthsInYear) {
                    addMonth(yearMonth, dedupedMonths.getValue(yearMonth), expandedMonths, expandedWeeks)
                }
            } else {
                // Round 41 Area A F4: header sums use
                // clamped days (corrupt negative /
                // Long.MAX day poisoned totals raw).
                val yearTotal = monthsInYear.fold(0L) {
                    acc, yearMonth ->
                    saturatingAddLong(
                        acc,
                        historyHeaderTotal(
                            dedupedMonths.getValue(yearMonth)
                        )
                    )
                }
                val expanded = year in expandedYears
                add(HistoryListItem.YearHeader(year, yearTotal, monthsInYear.size, expanded))
                if (expanded) {
                    for (yearMonth in monthsInYear) {
                        addMonth(yearMonth, dedupedMonths.getValue(yearMonth), expandedMonths, expandedWeeks)
                    }
                }
            }
        }
        dedupedUngrouped.forEach { add(HistoryListItem.Day(it)) }
    }
}

private fun MutableList<HistoryListItem>.addMonth(
    yearMonth: YearMonth,
    days: List<DailyCountEntity>,
    expandedMonths: Set<YearMonth>,
    expandedWeeks: Set<HistoryWeekKey>
) {
    val expanded = yearMonth in expandedMonths
    add(
        HistoryListItem.MonthHeader(
            yearMonth,
            historyHeaderTotal(days),
            days.size, expanded
        )
    )
    if (!expanded) return
    // Weeks newest-first, like months and days: week 5 (29–31) on top.
    val weeksDesc = days.groupBy { day ->
        // F3: same length-judged parse; week 0 keeps
        // the existing flat-row fallback.
        parseDateKeyOrNull(day.dateKey)
            ?.let { weekOfMonth(it) } ?: 0
    }.toSortedMap(compareByDescending { it })
    for ((week, weekDays) in weeksDesc) {
        if (week == 0) {
            weekDays.forEach { add(HistoryListItem.Day(it)) }
            continue
        }
        val weekKey = HistoryWeekKey(yearMonth, week)
        val weekExpanded = weekKey in expandedWeeks
        add(
            HistoryListItem.WeekHeader(
                yearMonth = yearMonth,
                week = week,
                total = historyHeaderTotal(weekDays),
                dayCount = weekDays.size,
                expanded = weekExpanded
            )
        )
        if (weekExpanded) weekDays.forEach { add(HistoryListItem.Day(it)) }
    }
}

@Composable
fun HistoryGroupHeader(
    title: String,
    subtitle: String,
    total: Long,
    expanded: Boolean,
    onClick: () -> Unit
) {
    val palette = AppThemeColors.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Round 27 Area A F3: button role + state-aware
            // action label; the chevron below is visual
            // only now (its old contentDescription repeated
            // this label as a second TalkBack node).
            .clickable(
                role = Role.Button,
                onClickLabel = if (expanded) {
                    "Collapse $title"
                } else {
                    "Expand $title"
                },
                onClick = onClick
            )
            .minimumInteractiveComponentSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatNumber(boundedDisplayTotal(total)),
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard,
                fontWeight = FontWeight.Bold
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                // Visual only — the row's onClickLabel
                // already says Expand/Collapse $title.
                contentDescription = null,
                tint = palette.onCard
            )
        }
    }
}

/**
 * One day row: date label + count, with the target subtitle.
 * [onEdit] null = read-only (no tap, no edit icon) — used by the group
 * member history; the own History screen passes its edit handler.
 */
@Composable
fun HistoryDayRow(
    day: DailyCountEntity,
    today: LocalDate,
    dailyTarget: Int,
    onEdit: (() -> Unit)? = null
) {
    val palette = AppThemeColors.palette
    val dateLabel = formatDateLabel(day.dateKey, today)
    // R4-C9: judge this day by the target in force on THAT day; only fall back
    // to today's target for old rows that never recorded one.
    // Round 41 Area A F4: row count/target clamped
    // for display + judgement; raw row untouched.
    val dayTarget = boundedDisplayDailyTarget(
        day.dailyTarget.takeIf { it > 0 } ?: dailyTarget
    )
    val displayCount = boundedDisplayCount(day.count)
    val targetMet = displayCount >= dayTarget.toLong()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Round 27 Area A F3: the row is the ONE
            // actionable node (button role + named edit
            // action); the pencil below is visual only.
            .then(
                if (onEdit != null) {
                    Modifier.clickable(
                        role = Role.Button,
                        // Round 28 Area A F7(b): speak the
                        // displayed date label, not the raw
                        // ISO key ("2026-12-15").
                        onClickLabel = "Edit count for $dateLabel",
                        onClick = onEdit
                    )
                } else {
                    Modifier
                }
            )
            .minimumInteractiveComponentSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("history_row_${boundedDateKeyTag(day.dateKey)}"),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = dateLabel,
                style = MaterialTheme.typography.titleMedium,
                color = palette.onCard,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = buildString {
                    append(if (targetMet) "Target complete" else "${formatNumber((dayTarget - displayCount).coerceAtLeast(0L))} short of target")
                    if (day.pendingSync) append(" · Pending sync")
                },
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatNumber(displayCount),
                style = MaterialTheme.typography.titleLarge,
                color = palette.onCard,
                fontWeight = FontWeight.Bold
            )
            if (onEdit != null) {
                // Round 27 Area A F3: visual only — this was
                // a second actionable node doing the exact
                // same edit as the row tap, so TalkBack
                // landed on two controls for one action.
                // Same 40dp slot inside the 48dp minimum, so
                // the row looks identical; taps here still
                // reach the row's clickable.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(40.dp)
                        .testTag("edit_day_${boundedDateKeyTag(day.dateKey)}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = null,
                        tint = palette.onCard
                    )
                }
            }
        }
    }
}

// Fix 313: formatDateLabel lives in HistoryScreen.kt (same package) and
// is shared by both history screens.
