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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.boundedNameForDisplay
import com.example.parseDateKeyOrNull
import com.example.data.local.DailyCountEntity
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.MemberHistoryDoc
import com.example.groups.freshPeriodHistories
import com.example.groups.isoWeekRange
import com.example.groups.mergedDays
import com.example.groups.periodDeferredNote
import com.example.ui.components.BlackPillButton
import com.example.ui.components.WhiteBorderPillButton
import com.example.ui.components.FaintGridBackground
import com.example.ui.components.formatNumber
import com.example.ui.theme.AppThemeColors
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

// Fix 323 Item A (9 Dec 2026, owner order): the GROUP's history is
// TOTALS ONLY, in the main History screen's style — daily rows inside
// finished weekly blocks (Year → Month → Week-of-month → Day), no
// summary card, NO members section. Member history stays ONLY behind a
// member-row tap (openMemberHistory / MemberHistoryScreen, untouched).
// The all-zeros bug (9 Dec phone verdict: every total 0 even though
// members[] had Rza 9 + Sana 3) is fixed at the root: the day rows come
// from mergedDays(histories) and are floored at the members[] totals
// (see buildCombinedGroupDays), so counts that live only in members[]
// (stale/empty history docs) still show. While loading with empty
// histories the screen spins; after load with genuinely no data it
// says so — never a row of 0s.

// Fix 316 (smoothness): shared month-title formatter, same as
// MemberHistoryScreen.
private val MONTH_YEAR_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

/**
 * Combined group days from all members' histories: one entry per date,
 * count = the combined total. Future-dated days (wrong phone clock)
 * are dropped. Today's row is floored at [todayFloor] — the sum of
 * members' effectiveTodayCount — so a today that exists only in
 * members[] (stale/empty history docs, seed not yet run) still shows
 * instead of vanishing from the list.
 */
fun buildCombinedGroupDays(
    histories: Map<String, MemberHistoryDoc>,
    currentDate: LocalDate,
    todayFloor: Long,
    // Round 24 Area B P3: when given, only docs whose
    // key AND doc userId are in this FRESH member-id set
    // merge — a removed member's retained doc no longer
    // contributes to the group totals. Null keeps the
    // legacy merge for callers with no roster.
    memberIds: Set<String>? = null
): List<DailyCountEntity> {
    val merged = mergedDays(
        if (memberIds == null) {
            histories
        } else {
            histories.filter { (userId, doc) ->
                userId in memberIds && doc.userId == userId
            }
        }
    )
    val todayKey = currentDate.toString()
    val days = merged.toMutableMap()
    if (todayFloor > 0) {
        days[todayKey] = maxOf(days[todayKey] ?: 0L, todayFloor)
    }
    return days.entries
        .mapNotNull { (dateKey, count) ->
            val date = parseDateKeyOrNull(dateKey) ?: return@mapNotNull null
            if (date.isAfter(currentDate)) return@mapNotNull null
            DailyCountEntity(
                userId = "",
                dateKey = dateKey,
                count = count,
                pendingSync = false,
                dailyTarget = 0
            )
        }
        .sortedByDescending { it.dateKey }
}

/**
 * Round 9 Area B P2-3: how much of the members[] ISO-week
 * floor is MISSING from the day rows. Only this excess may
 * lift a header, and only the header containing today: the
 * grouping partitions by calendar month / week-of-month
 * chunks, so lifting the current month (or chunk) header to
 * the FULL ISO-week total double-counted the part of the
 * week that falls in the neighbouring partition — headers
 * summed to more than the days under them.
 */
fun groupHistoryWeekFloorExcess(weekFloor: Long, isoWeekDaySum: Long): Long =
    (weekFloor - isoWeekDaySum).coerceAtLeast(0L)

/**
 * Round 15 Area B P2-5: apply the week-floor [excess] to
 * the built list, CREATING today's month / week-of-month
 * headers when the day rows do not contain them. The old
 * lift-only map had nothing to lift when every weekly
 * count lived only in members[] (empty/stale history docs,
 * todayFloor 0): the screen read "No counts yet" under a
 * weekly total that was plainly non-zero. A created header
 * carries dayCount 0 (no day rows are invented) and the
 * excess as its total. A present-but-collapsed month only
 * lifts — no week header is inserted under a collapsed
 * month. Pure for tests.
 */
fun applyGroupHistoryWeekFloor(
    built: List<HistoryListItem>,
    excess: Long,
    currentYearMonth: YearMonth,
    currentWeek: Int,
    monthExpanded: Boolean,
    weekExpanded: Boolean
): List<HistoryListItem> {
    if (excess <= 0L) return built
    val monthIndex = built.indexOfFirst {
        it is HistoryListItem.MonthHeader &&
            it.yearMonth == currentYearMonth
    }
    val weekIndex = built.indexOfFirst {
        it is HistoryListItem.WeekHeader &&
            it.yearMonth == currentYearMonth &&
            it.week == currentWeek
    }
    val lifted = built.map { item ->
        when (item) {
            is HistoryListItem.MonthHeader ->
                if (item.yearMonth == currentYearMonth) {
                    item.copy(total = item.total + excess)
                } else {
                    item
                }
            is HistoryListItem.WeekHeader ->
                if (item.yearMonth == currentYearMonth &&
                    item.week == currentWeek
                ) {
                    item.copy(total = item.total + excess)
                } else {
                    item
                }
            else -> item
        }
    }
    if (monthIndex >= 0 && weekIndex >= 0) return lifted
    val result = lifted.toMutableList()
    if (monthIndex < 0) {
        // Current month is the newest partition: it leads.
        result.add(
            0,
            HistoryListItem.MonthHeader(
                yearMonth = currentYearMonth,
                total = excess,
                dayCount = 0,
                expanded = monthExpanded
            )
        )
        if (monthExpanded) {
            result.add(
                1,
                HistoryListItem.WeekHeader(
                    yearMonth = currentYearMonth,
                    week = currentWeek,
                    total = excess,
                    dayCount = 0,
                    expanded = weekExpanded
                )
            )
        }
    } else {
        val month = lifted[monthIndex] as HistoryListItem.MonthHeader
        if (month.expanded) {
            // Today's week chunk is the newest chunk of the
            // month, directly under its header.
            result.add(
                monthIndex + 1,
                HistoryListItem.WeekHeader(
                    yearMonth = currentYearMonth,
                    week = currentWeek,
                    total = excess,
                    dayCount = 0,
                    expanded = weekExpanded
                )
            )
        }
    }
    return result
}

/**
 * Round 16 Area B P3-3: split the week-floor [excess]
 * across the month / week-of-month partitions the ISO
 * week actually spans, in proportion to each partition's
 * day-row sum inside the week (largest-remainder, so the
 * shares sum to the excess exactly). The old code
 * attributed the WHOLE excess to today's partition: an
 * ISO week crossing a month boundary inflated today's
 * month/week header with counts that belonged to the
 * neighbouring month (and, on the This-month tab, with
 * counts from outside the month entirely), while the
 * neighbouring partition understated. No day rows at all
 * (weekly counts only in members[]) keeps the Round 15
 * behaviour: everything attributes to today's partition,
 * whose headers are then created. Pure for tests.
 */
fun splitGroupHistoryWeekFloorExcess(
    excess: Long,
    partitionDaySums: Map<HistoryWeekKey, Long>,
    todayPartition: HistoryWeekKey
): Map<HistoryWeekKey, Long> {
    if (excess <= 0L) return emptyMap()
    val weights = partitionDaySums
        .mapValues { it.value.coerceAtLeast(0L) }
        .filterValues { it > 0L }
    val totalWeight = weights.values.sum()
    if (totalWeight <= 0L) return mapOf(todayPartition to excess)
    // Largest-remainder apportionment in exact integer
    // arithmetic (excess * weight can overflow Long for
    // adversarial counts — BigInteger keeps it exact).
    val excessBig = java.math.BigInteger.valueOf(excess)
    val totalBig = java.math.BigInteger.valueOf(totalWeight)
    data class Share(
        val key: HistoryWeekKey,
        val floor: Long,
        val remainder: java.math.BigInteger
    )
    val shares = weights.map { (key, weight) ->
        val numerator = excessBig *
            java.math.BigInteger.valueOf(weight)
        Share(
            key = key,
            floor = (numerator / totalBig).toLong(),
            remainder = numerator % totalBig
        )
    }
    var leftover = excess - shares.sumOf { it.floor }
    val result = shares.associate { it.key to it.floor }
        .toMutableMap()
    // Deterministic: largest remainder first, then the
    // newest partition, so every render splits the same.
    val byRemainder = shares.sortedWith(
        compareByDescending<Share> { it.remainder }
            .thenByDescending { it.key.yearMonth }
            .thenByDescending { it.key.week }
    )
    for (share in byRemainder) {
        if (leftover <= 0L) break
        result[share.key] = (result[share.key] ?: 0L) + 1L
        leftover--
    }
    return result.filterValues { it > 0L }
}

/**
 * Round 16 P3-3: apply per-partition week-floor [shares]
 * (see splitGroupHistoryWeekFloorExcess). Existing
 * month/week headers lift by their partition's share;
 * a past-year header lifts by the shares inside it
 * (collapsed years show no month headers). Missing
 * headers are created only for today's partition (the
 * Round 15 case) and for a week chunk inside a present,
 * expanded month; a share whose month is not in the
 * built list (This-month tab: the neighbouring month is
 * filtered out) is simply not shown, never folded into
 * today's month. Pure for tests.
 */
fun applyGroupHistoryWeekFloorShares(
    built: List<HistoryListItem>,
    shares: Map<HistoryWeekKey, Long>,
    currentYearMonth: YearMonth,
    currentWeek: Int,
    monthExpanded: Boolean,
    weekExpanded: Boolean
): List<HistoryListItem> {
    val cleanShares = shares.filterValues { it > 0L }
    if (cleanShares.isEmpty()) return built
    val todayPartition = HistoryWeekKey(currentYearMonth, currentWeek)
    val monthShares = cleanShares.entries
        .groupBy { it.key.yearMonth }
        .mapValues { (_, entries) -> entries.sumOf { it.value } }
    val yearShares = cleanShares.entries
        .groupBy { it.key.yearMonth.year }
        .mapValues { (_, entries) -> entries.sumOf { it.value } }
    val presentMonths = built.filterIsInstance<HistoryListItem.MonthHeader>()
        .map { it.yearMonth }.toSet()
    val result = built.map { item ->
        when (item) {
            is HistoryListItem.YearHeader ->
                item.copy(total = item.total + (yearShares[item.year] ?: 0L))
            is HistoryListItem.MonthHeader ->
                item.copy(
                    total = item.total + (monthShares[item.yearMonth] ?: 0L)
                )
            is HistoryListItem.WeekHeader ->
                item.copy(
                    total = item.total + (cleanShares[
                        HistoryWeekKey(item.yearMonth, item.week)
                    ] ?: 0L)
                )
            else -> item
        }
    }.toMutableList()
    // Create today's headers when absent (Round 15 P2-5),
    // carrying only today's share.
    val todayShare = cleanShares[todayPartition] ?: 0L
    if (todayShare > 0L && currentYearMonth !in presentMonths) {
        result.add(
            0,
            HistoryListItem.MonthHeader(
                yearMonth = currentYearMonth,
                total = todayShare,
                dayCount = 0,
                expanded = monthExpanded
            )
        )
        if (monthExpanded) {
            result.add(
                1,
                HistoryListItem.WeekHeader(
                    yearMonth = currentYearMonth,
                    week = currentWeek,
                    total = todayShare,
                    dayCount = 0,
                    expanded = weekExpanded
                )
            )
        }
        // Round 17 Area B P3-4: NO early return here —
        // the old return skipped creating missing week
        // chunks for the OTHER partitions (the ISO week
        // spans two months; the neighbouring month was
        // present + expanded but its week header absent,
        // so its share lifted the month total with no
        // week row under it). Fall through: today's
        // just-created headers make the loop skip today.
    }
    // Create missing week chunks inside present, expanded
    // months (newest week first within the month block).
    for ((partition, share) in cleanShares.entries
        .sortedWith(
            compareByDescending<Map.Entry<HistoryWeekKey, Long>> {
                it.key.yearMonth
            }.thenByDescending { it.key.week }
        )
    ) {
        val monthIndex = result.indexOfFirst {
            it is HistoryListItem.MonthHeader &&
                it.yearMonth == partition.yearMonth
        }
        if (monthIndex < 0) continue
        val month = result[monthIndex] as HistoryListItem.MonthHeader
        if (!month.expanded) continue
        val weekExists = result.any {
            it is HistoryListItem.WeekHeader &&
                it.yearMonth == partition.yearMonth &&
                it.week == partition.week
        }
        if (weekExists) continue
        // Insert before the first older week chunk of this
        // month, else at the end of the month block.
        var insertAt = monthIndex + 1
        var i = monthIndex + 1
        while (i < result.size) {
            val item = result[i]
            if (item is HistoryListItem.MonthHeader ||
                item is HistoryListItem.YearHeader
            ) {
                break
            }
            if (item is HistoryListItem.WeekHeader &&
                item.yearMonth == partition.yearMonth &&
                item.week < partition.week
            ) {
                break
            }
            i++
            insertAt = i
        }
        result.add(
            insertAt,
            HistoryListItem.WeekHeader(
                yearMonth = partition.yearMonth,
                week = partition.week,
                total = share,
                dayCount = 0,
                expanded = partition == todayPartition && weekExpanded
            )
        )
    }
    return result
}

// Fix 324 Item 6 (G2): history tabs — This week / This month /
// Custom filter the already-loaded days (no new reads). Tab state is
// local remember and resets to This week on re-entry.
private enum class GroupHistoryTab { WEEK, MONTH, CUSTOM }

/**
 * Round 40 Area B F1: the honest-partial note for
 * members deferred past the bounded period-history
 * fetch cap — same wording as the group detail
 * screen's note (periodDeferredNote; Round 43
 * Area B F2 dropped the false "top members"
 * claim). The history route never received
 * the deferred count, so past-cap members' days were
 * silently missing from these totals and the screen
 * read as complete (errorMessage stays null for a
 * deferred-only partial load). Null = nothing
 * deferred, no note. Pure for tests.
 */
internal fun groupHistoryDeferredNote(
    deferredMemberCount: Int
): String? = periodDeferredNote(deferredMemberCount)

@Composable
fun GroupHistoryScreen(
    group: GroupItem?,
    currentDate: LocalDate,
    histories: Map<String, MemberHistoryDoc>,
    isLoading: Boolean,
    errorMessage: String?,
    // Round 40 Area B F1: members deferred past the
    // bounded fetch cap (see groupHistoryDeferredNote)
    // — the totals below are partial while this is
    // non-zero, and the screen must say so.
    deferredMemberCount: Int = 0,
    // Fix 325 (10 Dec 2026, owner order): the history tabs are
    // owner-only — a non-owner must not see the option at all.
    // Same isOwner source as the detail screen
    // (group.isOwner(currentUserId)); the call site passes it from
    // the live userGroups flow, so a rollback that corrects the
    // owner list recomposes this screen and the tabs vanish at once
    // (Fix 324 Item 4 behaviour).
    isOwner: Boolean = false,
    // Round 24 Area B P3: the viewer, judged against the
    // group's FRESH roster at render — histories merged
    // unfiltered, so a removed member (retained doc) and
    // a removed/switched viewer (group still composed
    // from a stale list) both kept seeing group days.
    // Blank/unknown viewer shows nothing (fail closed).
    currentUserId: String = "",
    onBack: () -> Unit,
    onRetry: () -> Unit
) {
    val palette = AppThemeColors.palette
    BackHandler(onBack = onBack)

    val currentYearMonth = remember(currentDate) { YearMonth.from(currentDate) }
    val todayKey = remember(currentDate) { currentDate.toString() }
    val weekKey = remember(currentDate) { GroupLogic.currentIsoWeekKey(currentDate) }
    // members[] floor (defense in depth): counts that live only in the
    // synced member list — e.g. a history doc that is empty or stale —
    // still show. The week floor also lifts the current month/week
    // header totals below, so the week total can never read less than
    // the sum of members' effectiveWeeklyCount.
    // Round 24: fresh-roster judge at render. Null
    // (no group / viewer not on the roster) = show
    // nothing and auto-back below; otherwise only
    // fresh members' docs, re-sanitized, ever merge.
    val visibleHistories = remember(histories, group, currentUserId) {
        freshPeriodHistories(histories, group, currentUserId)
    }
    val viewerIsMember = visibleHistories != null
    val freshMemberIds = remember(group, viewerIsMember) {
        if (viewerIsMember) {
            group?.members?.map { it.userId }?.toSet().orEmpty()
        } else {
            emptySet()
        }
    }
    val todayFloor = remember(group, todayKey, viewerIsMember) {
        if (viewerIsMember) {
            group?.members?.sumOf { it.effectiveTodayCount(todayKey) } ?: 0L
        } else {
            0L
        }
    }
    val weekFloor = remember(group, weekKey, viewerIsMember) {
        if (viewerIsMember) {
            group?.members?.sumOf { it.effectiveWeeklyCount(weekKey) } ?: 0L
        } else {
            0L
        }
    }
    val sortedDays = remember(visibleHistories, freshMemberIds, currentDate, todayFloor) {
        buildCombinedGroupDays(
            visibleHistories.orEmpty(), currentDate, todayFloor,
            memberIds = freshMemberIds
        )
    }
    // Fix 324 Item 6 (G2): the tab filters the already-loaded days.
    // This week = the ISO week containing today (the default view,
    // unchanged from before); This month = the current calendar month;
    // Custom = the picked range (default last 7 days incl. today).
    var selectedTab by remember { mutableStateOf(GroupHistoryTab.WEEK) }
    // Fix 325: if ownership is lost while this screen is open (a
    // demotion + rollback corrects the group in userGroupsFlow),
    // force the view back to This week at once — the tabs are gone,
    // so a stale Custom range must not linger with no way back.
    LaunchedEffect(isOwner) {
        if (!isOwner) selectedTab = GroupHistoryTab.WEEK
    }
    var customStart by remember(currentDate) { mutableStateOf(currentDate.minusDays(6)) }
    var customEnd by remember(currentDate) { mutableStateOf(currentDate) }
    var showCustomStartPicker by remember { mutableStateOf(false) }
    var showCustomEndPicker by remember { mutableStateOf(false) }
    val (tabStart, tabEnd) = remember(selectedTab, customStart, customEnd, currentDate) {
        when (selectedTab) {
            GroupHistoryTab.WEEK -> isoWeekRange(currentDate)
            GroupHistoryTab.MONTH -> {
                val yearMonth = YearMonth.from(currentDate)
                yearMonth.atDay(1) to yearMonth.atEndOfMonth()
            }
            GroupHistoryTab.CUSTOM -> customStart to customEnd
        }
    }
    val visibleDays = remember(sortedDays, tabStart, tabEnd) {
        sortedDays.filter { day ->
            val date = parseDateKeyOrNull(day.dateKey) ?: return@filter false
            !date.isBefore(tabStart) && !date.isAfter(tabEnd)
        }
    }
    // Round 64 Area A F13: same-date
    // grouping as the year level.
    val (monthsMap, ungroupedDays) = remember(visibleDays, currentDate) {
        groupHistoryDays(visibleDays, currentDate)
    }

    var expandedMonths by remember { mutableStateOf(setOf(currentYearMonth)) }
    var expandedYears by remember { mutableStateOf(setOf<Int>()) }
    var expandedWeeks by remember {
        mutableStateOf(setOf(HistoryWeekKey(currentYearMonth, weekOfMonth(currentDate))))
    }

    val listItems = remember(monthsMap, ungroupedDays, expandedMonths, expandedYears, expandedWeeks, currentDate, weekFloor, sortedDays, selectedTab) {
        val built = buildHistoryListItems(
            monthsMap = monthsMap,
            ungroupedDays = ungroupedDays,
            expandedYears = expandedYears,
            expandedMonths = expandedMonths,
            expandedWeeks = expandedWeeks,
            currentYear = currentDate.year
        )
        // members[] floor at render time (Round 9 Area B P2-3):
        // only the excess missing from the ISO week's day rows
        // lifts a header, and only today's month / week-of-month
        // chunk — the partition the missing counts are
        // attributed to. Skipped for Custom — a partial range
        // must not be lifted by the full week's floor.
        if (weekFloor <= 0L || selectedTab == GroupHistoryTab.CUSTOM) return@remember built
        val (isoWeekStart, isoWeekEnd) = isoWeekRange(currentDate)
        val isoWeekDaySum = sortedDays.sumOf { day ->
            val date = parseDateKeyOrNull(day.dateKey)
            if (date != null && !date.isBefore(isoWeekStart) && !date.isAfter(isoWeekEnd)) {
                day.count.coerceAtLeast(0L)
            } else {
                0L
            }
        }
        val excess = groupHistoryWeekFloorExcess(weekFloor, isoWeekDaySum)
        // Round 16 P3-3: split the excess across the
        // month/week partitions the ISO week spans (by
        // each partition's day-row sum in the week), then
        // apply per partition — never the whole excess to
        // today's month. Round 15 P2-5 header creation for
        // today's partition lives in the shares apply.
        val partitionDaySums = sortedDays.mapNotNull { day ->
            val date = parseDateKeyOrNull(day.dateKey)
                ?: return@mapNotNull null
            if (date.isBefore(isoWeekStart) || date.isAfter(isoWeekEnd)) {
                return@mapNotNull null
            }
            HistoryWeekKey(YearMonth.from(date), weekOfMonth(date)) to
                day.count.coerceAtLeast(0L)
        }.groupBy({ it.first }, { it.second })
            .mapValues { (_, counts) -> counts.sum() }
        applyGroupHistoryWeekFloorShares(
            built = built,
            shares = splitGroupHistoryWeekFloorExcess(
                excess = excess,
                partitionDaySums = partitionDaySums,
                todayPartition = HistoryWeekKey(
                    currentYearMonth, weekOfMonth(currentDate)
                )
            ),
            currentYearMonth = currentYearMonth,
            currentWeek = weekOfMonth(currentDate),
            monthExpanded = currentYearMonth in expandedMonths,
            weekExpanded = HistoryWeekKey(
                currentYearMonth, weekOfMonth(currentDate)
            ) in expandedWeeks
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
                        // Round 24: no group name for a
                        // viewer off the fresh roster.
                        // Round 40 Area B: bounded display
                        // (80 + ellipsis) — a corrupt mega
                        // name never renders/speaks whole;
                        // the raw name is untouched.
                        text = if (viewerIsMember) {
                            boundedNameForDisplay(group?.name, "")
                        } else {
                            ""
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCanvasSubtext
                    )
                }
                // Fix 322 Step 5: cached histories render at once — a
                // small spinner while the background reload runs.
                if (isLoading && !visibleHistories.isNullOrEmpty()) {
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

            // Fix 325 (10 Dec 2026, owner order): the This week /
            // This month / Custom tabs are OWNER-ONLY — a non-owner
            // must not see the option at all. Non-owners get the
            // default This week view: selectedTab starts WEEK and can
            // never change without the tabs. The tabs filter the
            // already-loaded days above (Fix 324 Item 6, G2).
            if (isOwner && viewerIsMember) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GroupHistoryTab.entries.forEach { tab ->
                        val tabLabel = when (tab) {
                            GroupHistoryTab.WEEK -> "This week"
                            GroupHistoryTab.MONTH -> "This month"
                            GroupHistoryTab.CUSTOM -> "Custom"
                        }
                        FilterChip(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            label = { Text(tabLabel) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.cardSurface,
                                labelColor = palette.onCard,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = palette.onAccent
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selectedTab == tab,
                                borderColor = palette.hairline,
                                selectedBorderColor = palette.accent
                            ),
                            modifier = Modifier.testTag("group_history_tab_${tab.name.lowercase(Locale.US)}")
                        )
                    }
                }
                if (selectedTab == GroupHistoryTab.CUSTOM) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        WhiteBorderPillButton(
                            text = "Start: ${customStart.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                            onClick = { showCustomStartPicker = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("group_history_custom_start_button")
                        )
                        WhiteBorderPillButton(
                            text = "End: ${customEnd.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))}",
                            onClick = { showCustomEndPicker = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("group_history_custom_end_button")
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
            }

            // Round 40 Area B F1: partial totals say so
            // in EVERY branch below (days shown, "No
            // counts yet", error) — a deferred-only load
            // has no error, so this note is the only
            // signal the totals are understated. Never
            // for a viewer off the fresh roster.
            val deferredNote = if (viewerIsMember) {
                groupHistoryDeferredNote(deferredMemberCount)
            } else {
                null
            }
            if (deferredNote != null) {
                Text(
                    text = deferredNote,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCanvasSubtext,
                    modifier = Modifier.testTag(
                        "group_history_deferred_note"
                    )
                )
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (!viewerIsMember) {
                // Round 9 Area B P3: same grace as the detail
                // screen — a transient null (refresh rewrite)
                // must not kick the user out, but a group
                // deleted while its history is open must not
                // spin forever either. Round 24: absence is
                // judged on the fresh roster, not just a null
                // group — a removed viewer / auth switch with
                // the group still composed auto-backs too,
                // with histories already cleared above. The
                // effect is keyed so a roster that re-lists
                // the viewer within the grace cancels it.
                var didAutoReturn by remember(group?.id, currentUserId) {
                    mutableStateOf(false)
                }
                LaunchedEffect(group?.id, currentUserId) {
                    delay(1500L)
                    if (!didAutoReturn) {
                        didAutoReturn = true
                        onBack()
                    }
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = palette.onCard)
                }
            } else if (isLoading && visibleHistories.isNullOrEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = palette.onCard)
                }
            } else if (errorMessage != null && visibleHistories.isNullOrEmpty()) {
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
            } else if (listItems.isEmpty()) {
                // Round 15 P2-5: judged on the rendered list,
                // not the day rows — a week-floor header with
                // no day rows is still counts to show.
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
                // Round 9 Area B P3: histories loaded but no
                // visible days (e.g. this week empty) with a
                // load error — the error + Retry used to be
                // hidden behind "No counts yet".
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
                                // Plain day row (date + count, no subtitle):
                                // HistoryDayRow judges each day against a
                                // daily target, and a group total has none —
                                // with dailyTarget 0 every row would falsely
                                // say "Target complete".
                                is HistoryListItem.Day -> GroupHistoryDayRow(
                                    day = item.day,
                                    today = currentDate
                                )
                            }
                            HorizontalDivider(color = palette.hairline, thickness = 1.dp)
                        }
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
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        // Fix 324 Item 6 (G2): the custom history range is past-only
        // (history, not a target).
        if (showCustomStartPicker) {
            GroupPeriodDatePicker(
                initialDate = customStart,
                onDateSelected = { picked ->
                    customStart = picked
                    if (customEnd.isBefore(picked)) customEnd = picked
                    showCustomStartPicker = false
                },
                onDismiss = { showCustomStartPicker = false }
            )
        }
        if (showCustomEndPicker) {
            GroupPeriodDatePicker(
                initialDate = customEnd,
                onDateSelected = { picked ->
                    customEnd = picked
                    if (customStart.isAfter(picked)) customStart = picked
                    showCustomEndPicker = false
                },
                onDismiss = { showCustomEndPicker = false }
            )
        }
    }
}

/**
 * One group day row: date label + combined count. No target subtitle —
 * a group total has no daily target to judge it against.
 */
@Composable
private fun GroupHistoryDayRow(
    day: DailyCountEntity,
    today: LocalDate
) {
    val palette = AppThemeColors.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("history_row_${boundedDateKeyTag(day.dateKey)}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = formatDateLabel(day.dateKey, today),
            style = MaterialTheme.typography.titleMedium,
            color = palette.onCard,
            fontWeight = FontWeight.Medium
        )
        Text(
            // Round 41 Area A F4: combined group
            // day never renders negative.
            text = formatNumber(day.count.coerceAtLeast(0L)),
            style = MaterialTheme.typography.titleLarge,
            color = palette.onCard,
            fontWeight = FontWeight.Bold
        )
    }
}
