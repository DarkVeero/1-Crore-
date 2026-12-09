package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.groups.GroupItem
import com.example.groups.MemberHistoryDoc
import com.example.groups.finishedIsoWeeks
import com.example.groups.finishedMonths
import com.example.groups.isoWeekRange
import com.example.groups.mergedDays
import com.example.groups.sumDaysInRange
import com.example.ui.components.BlackPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import java.time.LocalDate

// Fix 321 (9 Dec 2026, owner order): the GROUP's history — NOT a
// "Members' history" list (that button was never asked for). FIRST the
// combined totals — ALL members together (total, this week, last week,
// yesterday, day-before-yesterday) — then each member separately
// (total since joining THIS group, this week, last week). Both sections
// use the main History screen's block style: finished weeks/months keep
// forming as time passes. All data is group-only (the Step 1
// creation-date guard already filtered the histories at load time), so
// a member's personal Durood can never appear here.

@Composable
fun GroupHistoryScreen(
    group: GroupItem?,
    currentDate: LocalDate,
    histories: Map<String, MemberHistoryDoc>,
    isLoading: Boolean,
    errorMessage: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = AppThemeColors.palette
    BackHandler(onBack = onBack)

    var expandedPeriods by remember { mutableStateOf(setOf<String>()) }
    var expandedMembers by remember { mutableStateOf(setOf<String>()) }

    Box(modifier = Modifier.fillMaxSize()) {
        FaintGridBackground()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .widthIn(max = 600.dp)
                .padding(top = 20.dp)
                .verticalScroll(rememberScrollState())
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
                        .testTag("group_history_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = palette.onCanvas
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Group history",
                        style = MaterialTheme.typography.headlineLarge,
                        color = palette.onCanvas,
                        modifier = Modifier.testTag("group_history_title")
                    )
                    Text(
                        text = group?.name.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCanvasSubtext
                    )
                }
                // Fix 322 Step 5: the cached histories render at once
                // now (closeGroupDetail no longer clears them) — show a
                // small spinner while the background reload runs, instead
                // of the old full-screen spinner.
                if (isLoading && histories.isNotEmpty()) {
                    CircularProgressIndicator(
                        color = palette.onCanvas,
                        strokeWidth = 2.dp,
                        modifier = Modifier
                            .size(16.dp)
                            .testTag("group_history_loading")
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (group == null) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = palette.onCard)
                }
                return@Column
            }

            if (isLoading && histories.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = palette.onCard)
                }
                return@Column
            }

            if (errorMessage != null && histories.isEmpty()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
                Spacer(modifier = Modifier.height(12.dp))
                BlackPillButton(
                    text = "Retry",
                    onClick = onRetry,
                    modifier = Modifier.testTag("group_history_retry_button")
                )
                return@Column
            }

            // Combined totals — all members together.
            val merged = remember(histories) { mergedDays(histories) }
            val (weekStart, weekEnd) = remember(currentDate) { isoWeekRange(currentDate) }
            val lastWeekStart = remember(weekStart) { weekStart.minusDays(7) }
            val lastWeekEnd = remember(weekEnd) { weekEnd.minusDays(7) }
            val totalAll = remember(merged) { merged.values.sum() }
            val thisWeekTotal = remember(merged, weekStart, weekEnd) {
                sumDaysInRange(merged, weekStart, weekEnd)
            }
            val lastWeekTotal = remember(merged, lastWeekStart, lastWeekEnd) {
                sumDaysInRange(merged, lastWeekStart, lastWeekEnd)
            }
            val yesterdayTotal = remember(merged, currentDate) {
                merged[currentDate.minusDays(1).toString()] ?: 0L
            }
            val dayBeforeTotal = remember(merged, currentDate) {
                merged[currentDate.minusDays(2).toString()] ?: 0L
            }

            Text(
                text = "ALL MEMBERS TOGETHER",
                style = MaterialTheme.typography.labelSmall,
                color = palette.onCanvasSubtext
            )
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    GroupHistoryTotalRow(
                        label = "Total",
                        total = totalAll,
                        testTag = "group_history_combined_total"
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    GroupHistoryTotalRow(
                        label = "This week",
                        total = thisWeekTotal,
                        testTag = "group_history_combined_this_week"
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    GroupHistoryTotalRow(
                        label = "Last week",
                        total = lastWeekTotal,
                        testTag = "group_history_combined_last_week"
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    GroupHistoryTotalRow(
                        label = "Yesterday",
                        total = yesterdayTotal,
                        testTag = "group_history_combined_yesterday"
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                    GroupHistoryTotalRow(
                        label = "Day before yesterday",
                        total = dayBeforeTotal,
                        testTag = "group_history_combined_day_before"
                    )
                }
            }

            if (errorMessage != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
                Spacer(modifier = Modifier.height(8.dp))
                BlackPillButton(
                    text = "Retry",
                    onClick = onRetry,
                    modifier = Modifier.testTag("group_history_retry_button")
                )
            }

            // Finished weeks / months — blocks keep forming over time,
            // exactly like the main History screen.
            val finishedWeeks = remember(histories, currentDate) {
                finishedIsoWeeks(histories, currentDate)
            }
            if (finishedWeeks.isNotEmpty()) {
                Spacer(modifier = Modifier.height(20.dp))
                Text(
                    text = "PREVIOUS WEEKS",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCanvasSubtext
                )
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        finishedWeeks.forEach { period ->
                            val key = "W:${period.label}"
                            val expanded = key in expandedPeriods
                            HistoryGroupHeader(
                                title = period.label,
                                subtitle = period.sublabel,
                                total = period.total,
                                expanded = expanded,
                                onClick = {
                                    expandedPeriods =
                                        if (expanded) expandedPeriods - key
                                        else expandedPeriods + key
                                }
                            )
                            if (expanded) {
                                period.days.forEach { (date, count) ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = formatDateLabel(date.toString(), currentDate),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = formatNumber(count),
                                            style = MaterialTheme.typography.titleLarge,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val finishedMonths = remember(histories, currentDate) {
                finishedMonths(histories, currentDate)
            }
            if (finishedMonths.isNotEmpty()) {
                Spacer(modifier = Modifier.height(20.dp))
                Text(
                    text = "PREVIOUS MONTHS",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCanvasSubtext
                )
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        finishedMonths.forEach { period ->
                            val key = "M:${period.label}"
                            val expanded = key in expandedPeriods
                            HistoryGroupHeader(
                                title = period.label,
                                subtitle = period.sublabel,
                                total = period.total,
                                expanded = expanded,
                                onClick = {
                                    expandedPeriods =
                                        if (expanded) expandedPeriods - key
                                        else expandedPeriods + key
                                }
                            )
                            if (expanded) {
                                period.days.forEach { (date, count) ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = formatDateLabel(date.toString(), currentDate),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = formatNumber(count),
                                            style = MaterialTheme.typography.titleLarge,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Per-member blocks — each member separately, same numbers
            // as the combined section, since joining THIS group.
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "MEMBERS",
                style = MaterialTheme.typography.labelSmall,
                color = palette.onCanvasSubtext
            )
            Spacer(modifier = Modifier.height(8.dp))
            val memberRows = remember(group, histories, weekStart, weekEnd, lastWeekStart, lastWeekEnd) {
                group.members.map { member ->
                    val days = histories[member.userId]?.days ?: emptyMap()
                    GroupHistoryMemberRow(
                        userId = member.userId,
                        displayName = member.displayName,
                        totalSinceJoining = days.values.sum(),
                        thisWeek = sumDaysInRange(days, weekStart, weekEnd),
                        lastWeek = sumDaysInRange(days, lastWeekStart, lastWeekEnd),
                        days = days
                    )
                }.sortedByDescending { it.totalSinceJoining }
            }
            memberRows.forEach { row ->
                val expanded = row.userId in expandedMembers
                Surface(
                    color = palette.cardSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                        .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    expandedMembers =
                                        if (expanded) expandedMembers - row.userId
                                        else expandedMembers + row.userId
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = row.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.onCard,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = formatNumber(row.totalSinceJoining),
                                style = MaterialTheme.typography.titleLarge,
                                color = palette.onCard,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.testTag("group_history_member_total_${row.userId}")
                            )
                        }
                        HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                        GroupHistoryTotalRow(label = "This week", total = row.thisWeek)
                        HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                        GroupHistoryTotalRow(label = "Last week", total = row.lastWeek)
                        if (expanded) {
                            // No remember here: this runs inside a
                            // member loop, and remember calls must not
                            // appear/disappear with list size or toggles.
                            // The computation is one member's days only.
                            val memberWeeks = finishedIsoWeeks(
                                mapOf(row.userId to MemberHistoryDoc(userId = row.userId, days = row.days)),
                                currentDate
                            )
                            memberWeeks.forEach { period ->
                                val key = "${row.userId}:W:${period.label}"
                                val periodExpanded = key in expandedPeriods
                                HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                                HistoryGroupHeader(
                                    title = period.label,
                                    subtitle = period.sublabel,
                                    total = period.total,
                                    expanded = periodExpanded,
                                    onClick = {
                                        expandedPeriods =
                                            if (periodExpanded) expandedPeriods - key
                                            else expandedPeriods + key
                                    }
                                )
                                if (periodExpanded) {
                                    period.days.forEach { (date, count) ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = formatDateLabel(date.toString(), currentDate),
                                                style = MaterialTheme.typography.titleMedium,
                                                color = palette.onCard,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Text(
                                                text = formatNumber(count),
                                                style = MaterialTheme.typography.titleLarge,
                                                color = palette.onCard,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

private data class GroupHistoryMemberRow(
    val userId: String,
    val displayName: String,
    val totalSinceJoining: Long,
    val thisWeek: Long,
    val lastWeek: Long,
    val days: Map<String, Long>
)

@Composable
private fun GroupHistoryTotalRow(
    label: String,
    total: Long,
    testTag: String? = null
) {
    val palette = AppThemeColors.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = palette.onCard,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = formatNumber(total),
            style = MaterialTheme.typography.titleLarge,
            color = palette.onCard,
            fontWeight = FontWeight.Bold
        )
    }
}
