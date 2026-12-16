package com.example.ui.screens

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.boundedNameForDisplay
import com.example.data.local.DailyCountEntity
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.theme.AppThemeColors
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

// Fix 316 (smoothness): the month-title formatter was allocated on every
// month-header row during scroll, on every recomposition. One shared
// instance; DateTimeFormatter is immutable and thread-safe.
private val MONTH_YEAR_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

// Fix 313 (6 Dec 2026): a group member's Durood history — opened by
// tapping a member inside a group. Renders the EXACT same Year → Month →
// Week → Day blocks as the own History screen (same shared grouping in
// HistoryGrouping.kt), but READ-ONLY: no edit, no add, no "Pending sync".
// The data comes from groups/{groupId}/member_history/{userId}, which the
// rules let only group members read — nothing here is visible outside
// the group.

@Composable
fun MemberHistoryScreen(
    memberDisplayName: String,
    days: List<DailyCountEntity>,
    dailyTarget: Int,
    currentDate: LocalDate,
    isLoading: Boolean,
    errorMessage: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = AppThemeColors.palette
    BackHandler(onBack = onBack)

    val currentYearMonth = remember(currentDate) { YearMonth.from(currentDate) }
    val sortedDays = remember(days) { days.sortedByDescending { it.dateKey } }
    // Round 64 Area A F13: same-date
    // grouping as the year level.
    val (monthsMap, ungroupedDays) = remember(sortedDays, currentDate) {
        groupHistoryDays(sortedDays, currentDate)
    }

    var expandedMonths by remember { mutableStateOf(setOf(currentYearMonth)) }
    var expandedYears by remember { mutableStateOf(setOf<Int>()) }
    var expandedWeeks by remember {
        mutableStateOf(setOf(HistoryWeekKey(currentYearMonth, weekOfMonth(currentDate))))
    }

    val listItems = remember(monthsMap, ungroupedDays, expandedMonths, expandedYears, expandedWeeks, currentDate) {
        buildHistoryListItems(
            monthsMap = monthsMap,
            ungroupedDays = ungroupedDays,
            expandedYears = expandedYears,
            expandedMonths = expandedMonths,
            expandedWeeks = expandedWeeks,
            currentYear = currentDate.year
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("member_history_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        // Round 41 Area B F1: bounded
                        // display/semantics member name
                        // (80 + ellipsis, blank mega =
                        // Friend) — the raw mega title
                        // rendered / spoke whole. Trim
                        // AFTER the bound (bounded text
                        // only) keeps a padded legit
                        // name's old title shape.
                        text = "${boundedNameForDisplay(memberDisplayName, "Friend").trim()}'s History",
                        style = MaterialTheme.typography.headlineLarge,
                        color = palette.onCanvas
                    )
                    Text(
                        text = "Daily Durood record",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCanvasSubtext
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = palette.onCanvas,
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("member_history_loading")
                    )
                }
            } else if (errorMessage != null) {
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
                            text = "Could not load history",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard
                        )
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCardSubtext
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        BlackPillButton(
                            text = "Retry",
                            onClick = onRetry,
                            modifier = Modifier.testTag("member_history_retry_button")
                        )
                    }
                }
            } else if (sortedDays.isEmpty()) {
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
                            text = "No counts yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard
                        )
                        Text(
                            text = "No Durood recorded yet.",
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
                                // Read-only: no edit handler — no tap, no edit icon.
                                is HistoryListItem.Day -> HistoryDayRow(
                                    day = item.day,
                                    today = currentDate,
                                    dailyTarget = dailyTarget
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
}
