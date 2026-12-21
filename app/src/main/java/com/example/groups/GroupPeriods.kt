package com.example.groups

import com.example.MAX_PADDED_WIRE_CHARS
import com.example.boundedNameForDisplay
import com.example.boundedTrimmedOrNull
import com.example.parseDateKeyOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale

// Fix 320 (9 Dec 2026, replaces Fix 314's data source): group period
// totals — pure functions over the per-member GROUP-ONLY daily records
// (groups/{groupId}/member_history/{userId}, mirrored from each
// member's own per-group ledger — never the personal Durood history).
// The group screen sums the SAME daily records for every period, so
// Week / Month / Custom are just different lenses on one source of
// truth — nothing is ever deleted, and a new period always starts at 0
// while finished periods stay as history blocks. A new group therefore
// starts at 0 even when its members have long personal histories.
// Week = ISO Mon–Sun (the codebase convention: WeekFields.ISO, same as
// members[].weeklyCount). Month = calendar month. Custom = an inclusive
// start..end range the user picks.

enum class GroupPeriodKind(val wireValue: String) {
    WEEK("weekly"),
    MONTH("monthly"),
    CUSTOM("custom");

    companion object {
        // Fix 324 Item 5: unknown / missing wire values default to WEEK
        // (old groups predate the field entirely).
        fun fromWire(raw: String?): GroupPeriodKind {
            // Round 42 Area B N1: raw length before
            // trim/lowercase (see GroupType.fromWire).
            val clean = boundedTrimmedOrNull(
                raw, MAX_PADDED_WIRE_CHARS
            )?.lowercase()
            return entries.firstOrNull {
                it.wireValue == clean
            } ?: WEEK
        }
    }
}

/**
 * Round 32 Area B F3: the ONE period-kind label
 * source. The no-target line and the set/remove
 * status messages always said "weekly" even for a
 * Monthly/Custom group (the create dialog labels
 * were fixed in Round 31; these were not).
 */
fun periodTargetKindLabel(kind: GroupPeriodKind): String =
    when (kind) {
        GroupPeriodKind.WEEK -> "Weekly"
        GroupPeriodKind.MONTH -> "Monthly"
        GroupPeriodKind.CUSTOM -> "Custom"
    }

/** No-target line: owner call-to-action / member note. */
fun noPeriodTargetLabel(
    kind: GroupPeriodKind,
    isOwner: Boolean
): String {
    val label = periodTargetKindLabel(kind).lowercase()
    return if (isOwner) {
        "Set $label target"
    } else {
        "No $label target set yet."
    }
}

/** Set/remove status message for [kind]. */
fun periodTargetStatusMessage(
    kind: GroupPeriodKind,
    removed: Boolean
): String =
    if (removed) {
        "${periodTargetKindLabel(kind)} target removed"
    } else {
        "${periodTargetKindLabel(kind)} target set"
    }

/** Failure fallback for a target write of [kind]. */
fun periodTargetFailureMessage(kind: GroupPeriodKind): String =
    "Could not set " +
        "${periodTargetKindLabel(kind).lowercase()} target."

/** One finished period (a week or a month that has closed). */
data class FinishedPeriod(
    /** e.g. "8 Dec – 14 Dec" or "December 2026". */
    val label: String,
    /** e.g. "Week 49 · 2026 · 5 days" or "31 days". */
    val sublabel: String,
    val total: Long,
    /** Merged per-day totals, newest first. */
    val days: List<Pair<LocalDate, Long>>
)

/** Monday..Sunday of the ISO week containing [today]. */
fun isoWeekRange(today: LocalDate = LocalDate.now()): Pair<LocalDate, LocalDate> {
    val monday = today.with(WeekFields.ISO.dayOfWeek(), 1L)
    return monday to monday.plusDays(6)
}

/**
 * Fix 324 Item 6 (G2): the date range + short label for a group's
 * TARGET period. WEEK = the ISO week containing [today]; MONTH = the
 * calendar month containing [today]; CUSTOM = the group's stored
 * start..end range (an invalid or missing range falls back to the
 * last 7 days incl. today, the same default as the history Custom
 * tab). One helper so the detail section, the ranking rows and the
 * history tabs all resolve the same range.
 */
fun targetPeriodRange(group: GroupItem, today: LocalDate = LocalDate.now()): Triple<LocalDate, LocalDate, String> {
    return when (group.targetPeriodKind) {
        GroupPeriodKind.WEEK -> {
            val (start, end) = isoWeekRange(today)
            Triple(start, end, "This week")
        }
        GroupPeriodKind.MONTH -> {
            val yearMonth = YearMonth.from(today)
            Triple(yearMonth.atDay(1), yearMonth.atEndOfMonth(), "This month")
        }
        GroupPeriodKind.CUSTOM -> {
            val start = parseDateKeyOrNull(group.targetPeriodStartDateKey)
            val end = parseDateKeyOrNull(group.targetPeriodEndDateKey)
            if (start != null && end != null && !start.isAfter(end)) {
                Triple(start, end, "Custom")
            } else {
                Triple(today.minusDays(6), today, "Custom")
            }
        }
    }
}

/**
 * Monday..Sunday of an ISO week key ("2026-W49"). Jan 4 is always in
 * ISO week 1, so it is the safe anchor for setting the week-based year.
 * Returns null for a malformed key.
 */
fun isoWeekRangeForKey(weekKey: String): Pair<LocalDate, LocalDate>? {
    return try {
        // Round 17 Area B P3-8: canonical "yyyy-Www" only,
        // and the resolved Monday must round-trip to the
        // SAME key. Setting week 53 on a 52-week ISO year
        // silently rolled into next year's W01, so a
        // nonexistent "2025-W53" resolved to a real range
        // belonging to a different week (Top 3 / period
        // sums judged the wrong days instead of refusing
        // the key). Signed/padded year and unpadded week
        // forms refuse the same way.
        if (weekKey.length != 8 || weekKey[4] != '-' ||
            weekKey[5] != 'W'
        ) {
            return null
        }
        val yearPart = weekKey.substring(0, 4)
        val weekPart = weekKey.substring(6, 8)
        if (!yearPart.all { it in '0'..'9' } ||
            !weekPart.all { it in '0'..'9' }
        ) {
            return null
        }
        val year = yearPart.toInt()
        val week = weekPart.toInt()
        if (year !in 1970..9999 || week < 1 || week > 53) {
            return null
        }
        val monday = LocalDate.of(year, 1, 4)
            .with(WeekFields.ISO.dayOfWeek(), 1L)
            .plusWeeks((week - 1).toLong())
        if (GroupLogic.currentIsoWeekKey(monday) != weekKey) {
            return null
        }
        monday to monday.plusDays(6)
    } catch (_: Exception) {
        null
    }
}

/**
 * Fix 321 (9 Dec 2026): drops every day before the group was created.
 * A member_history doc written by an OLD app (Fix 313 mirror) carries
 * the member's PERSONAL history — days from before the group existed
 * (e.g. a 7 Dec day in a group created 9 Dec). Those days are never
 * group history, so they never reach any consumer (period totals,
 * finished periods, member detail). Groups without a creation date
 * (legacy, createdAtMillis == 0) keep all days. Unparseable keys are
 * dropped too — the sums skip them anyway.
 */
/**
 * Round 42 Area B N6: canonical yyyy-MM-dd judge
 * without LocalDate.parse. The period paths ran
 * parse (exception machinery included) on every
 * day entry of every doc, repeatedly — 512 fetched
 * docs x 4,000 days = 2M entries re-parsed at
 * fetch, fresh-judge, render and judgement. Real
 * keys are canonical (boundedHistoryDays enforces
 * exactly this shape at fetch; every writer emits
 * LocalDate.toString()), and canonical keys compare
 * chronologically as strings, so range checks need
 * no date objects at all. A non-canonical corrupt
 * key (signed year, unpadded) now drops here just
 * as it already dropped at the fetch bound.
 * Pure for tests.
 */
internal fun isCanonicalGroupDateKey(key: String): Boolean {
    if (key.length != 10 || key[4] != '-' || key[7] != '-') {
        return false
    }
    for (i in key.indices) {
        if (i != 4 && i != 7 && key[i] !in '0'..'9') {
            return false
        }
    }
    val year = (key[0] - '0') * 1000 + (key[1] - '0') * 100 +
        (key[2] - '0') * 10 + (key[3] - '0')
    val month = (key[5] - '0') * 10 + (key[6] - '0')
    val day = (key[8] - '0') * 10 + (key[9] - '0')
    if (month !in 1..12 || day < 1) return false
    val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    val daysInMonth = when (month) {
        2 -> if (leap) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
    return day <= daysInMonth
}

/** Date key (yyyy-MM-dd) of a millis stamp, or null. */
internal fun groupDateKeyOfMillis(millis: Long): String? =
    if (millis <= 0L) {
        null
    } else {
        Instant.ofEpochMilli(millis)
            .atZone(ZoneId.systemDefault())
            .toLocalDate().toString()
    }

fun filterDaysFromGroupCreation(
    days: Map<String, Long>,
    createdAtMillis: Long
): Map<String, Long> {
    if (createdAtMillis <= 0L) return days
    val creationKey = groupDateKeyOfMillis(createdAtMillis)
        ?: return days
    // Round 42 Area B N6: canonical + string compare,
    // no per-entry parse (see isCanonicalGroupDateKey).
    return days.filterKeys { dateKey ->
        isCanonicalGroupDateKey(dateKey) && dateKey >= creationKey
    }
}

/**
 * Round 2 Area B P2-10: displays filter on the member's JOIN date
 * too, not only the group creation date. A member who joined later
 * can carry doc/ledger days from before they joined (leaked
 * personal days, or a previous membership's days) — those are
 * never this membership's group history and must not reach period
 * totals, member history, or the Top-3 ranking. Unknown join date
 * (0, legacy rows) falls back to the creation filter alone.
 */
fun filterDaysFromGroupAndJoin(
    days: Map<String, Long>,
    groupCreatedAtMillis: Long,
    memberJoinedAtMillis: Long
): Map<String, Long> =
    filterDaysFromGroupCreation(days, maxOf(groupCreatedAtMillis, memberJoinedAtMillis))

/**
 * Round 10 Area B P3-15: future (and unparseable) days
 * never display or sum — one bound for the ledger read,
 * sanitize, the self view and group history, matching
 * the history push (boundedHistoryDays).
 */
fun dropFutureGroupDays(
    days: Map<String, Long>,
    today: LocalDate = LocalDate.now()
): Map<String, Long> {
    val todayKey = today.toString()
    return days.filter { (dateKey, count) ->
        count > 0L && dateKey <= todayKey &&
            isCanonicalGroupDateKey(dateKey)
    }
}

/**
 * Owner bug 15 Dec 2026 (group JNDDR6): a member on an OLD build
 * mirrors PERSONAL days into member_history (pre-Fix-320 mirror).
 * filterDaysFromGroupCreation cannot catch same-day personal counts
 * in a group created today, so the ranking showed Today: 0 / total 0
 * while This week and the member history showed 106 personal.
 * members[] (today / weekly / lifetime) is the group-only source of
 * truth — it only moves on taps INSIDE the group. Display days are
 * therefore capped to those aggregates: today <= effective today,
 * current ISO week <= effective weekly, all days <= lifetime.
 * Excess (leaked personal) is trimmed oldest-first, so today's and this week's real group counts survive. Clean data is
 * untouched: on clean data the doc never exceeds the aggregates
 * (Fix 324 Item 3 invariant). Every group consumer (ranking period,
 * member history, group history, weekly top-3) sanitizes through
 * here so all numbers inside a group agree.
 */
fun sanitizeGroupMemberDays(
    days: Map<String, Long>,
    member: GroupMemberProgress,
    today: LocalDate = LocalDate.now()
): Map<String, Long> = sanitizeGroupMemberDaysFrom(
    days, member, today, minDateKey = null
)

/**
 * Round 42 Area B N6: [sanitizeGroupMemberDays] with
 * the creation/join floor folded into the SAME
 * single pass — callers used to filterDaysFromGroup-
 * AndJoin (one full pass + parse per entry) and then
 * sanitize (several more passes, a parse per entry
 * per pass, and a sort selector re-parsing per
 * comparison). Here each entry is judged once with
 * canonical string compares, week/total sums
 * accumulate in that pass, and the trim order is
 * sorted once from precomputed tier keys. Caps and
 * trim semantics are unchanged (today, then current
 * week, then lifetime; excess oldest-first by
 * join tier). [minDateKey] is the creation/join
 * floor the old filter applied before sanitize.
 */
internal fun sanitizeGroupMemberDaysFrom(
    days: Map<String, Long>,
    member: GroupMemberProgress,
    today: LocalDate = LocalDate.now(),
    minDateKey: String? = null
): Map<String, Long> {
    // Round 21 Area B F6: a SYNTHESIZED row caps to
    // its KNOWN aggregates and drops pre-join days
    // (see the history in git blame / Round 21) —
    // unconfirmed history stays excluded until a
    // real row confirms it; the doc itself is never
    // wiped by display sanitize.
    val todayKey = today.toString()
    val joinedKey = groupDateKeyOfMillis(member.joinedAtMillis)
    val floorKey = when {
        minDateKey == null -> joinedKey
        joinedKey == null -> minDateKey
        else -> maxOf(minDateKey, joinedKey)
    }
    val (weekStart, weekEnd) = isoWeekRange(today)
    val weekStartKey = weekStart.toString()
    val weekEndKey = weekEnd.toString()
    val result = LinkedHashMap<String, Long>()
    var weekSum = 0L
    var totalSum = 0L
    for ((dateKey, count) in days) {
        if (count <= 0L || dateKey > todayKey ||
            !isCanonicalGroupDateKey(dateKey)
        ) {
            continue
        }
        if (floorKey != null && dateKey < floorKey) continue
        result[dateKey] = count
        totalSum += count
        if (dateKey in weekStartKey..weekEndKey) {
            weekSum += count
        }
    }
    if (result.isEmpty()) return result
    // Today cap first (the week sum below is judged
    // after it, as before).
    val todayCap = member.effectiveTodayCount(todayKey)
    val todayValue = result[todayKey] ?: 0L
    if (todayValue > todayCap) {
        val cut = todayValue - todayCap
        if (todayCap <= 0L) {
            result.remove(todayKey)
        } else {
            result[todayKey] = todayCap
        }
        totalSum -= cut
        weekSum -= cut
    }
    // Round 18 Area B P3-5: the week cap never sits
    // below today's own cap (stale weeklyDateKey).
    val weekCap = maxOf(
        member.effectiveWeeklyCount(
            GroupLogic.currentIsoWeekKey(today)
        ),
        todayCap
    )
    val lifetimeCap = member.lifetimeTotalCount.coerceAtLeast(0L)
    if (weekSum <= weekCap && totalSum <= lifetimeCap) {
        return result
    }
    // Trim order precomputed once: join tier
    // (pre-join 0 — already floored out when known —
    // join day 1, later 2), then oldest first.
    fun trimTier(key: String): Int = when {
        joinedKey == null -> 2
        key < joinedKey -> 0
        key == joinedKey -> 1
        else -> 2
    }
    val trimOrder = result.keys
        .map { key -> trimTier(key) to key }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .map { it.second }
    fun trimOldestFirst(
        excess: Long,
        onlyWeek: Boolean
    ): Long {
        var remaining = excess
        var trimmed = 0L
        for (key in trimOrder) {
            if (remaining <= 0L) break
            if (onlyWeek && key !in weekStartKey..weekEndKey) {
                continue
            }
            val current = result[key] ?: continue
            val cut = minOf(current, remaining)
            if (cut >= current) {
                result.remove(key)
            } else {
                result[key] = current - cut
            }
            remaining -= cut
            trimmed += cut
        }
        return trimmed
    }
    if (weekSum > weekCap) {
        val trimmed = trimOldestFirst(weekSum - weekCap, true)
        weekSum -= trimmed
        totalSum -= trimmed
    }
    if (totalSum > lifetimeCap) {
        trimOldestFirst(totalSum - lifetimeCap, false)
    }
    return result
}

/**
 * Round 42 Area B N6: sanitize-once cache per doc.
 * The same fetched doc was re-sanitized at fetch,
 * at the fresh-roster judge, at render and at
 * settle — each a full pass over up to 4,000 days,
 * x512 docs.
 *
 * Round 43 Area B F1: retention is bounded by
 * TOTAL retained day entries with LRU eviction,
 * not by a doc count cleared only at 1,024. The
 * old strong IdentityHashMap registered THREE
 * instances per doc (raw, sanitized, returned
 * copy), so ~341 max-size docs pinned ~4M day
 * entries for the process life, surviving group
 * close. Now only ONE instance is registered:
 * the immutable result handed to callers. The
 * raw input is never a key (a mutated raw map
 * therefore can never stale-hit; re-calling with
 * it re-sanitizes), no copy is made or registered
 * (the result is unmodifiable, so no caller can
 * poison the cached form), and every repeat path
 * holds exactly this instance (fetch stores it in
 * the doc, the fresh judge / render re-judge it,
 * member history retains it). Top3 totals cache
 * by raw identity above this layer, so raw
 * registration bought nothing there either.
 * Identity + signature is the content guard: the
 * key instance cannot change content, and the
 * signature carries every aggregate/floor/today
 * input the sanitize caps read. Eviction is
 * least-recently-used past
 * [MAX_CACHED_SANITIZED_TOTAL_ENTRIES] retained
 * entries (each registration also counts a small
 * overhead so empty docs cannot pile up) or
 * [MAX_CACHED_SANITIZED_DOCS] registrations,
 * whichever binds first; a single result larger
 * than the whole budget is returned unregistered.
 * Normal groups (a few hundred days per member)
 * stay fully cached. Synchronized: fetch/judge/
 * render run on different threads.
 */
internal const val MAX_CACHED_SANITIZED_DOCS = 1_024
internal const val MAX_CACHED_SANITIZED_TOTAL_ENTRIES =
    262_144
private const val CACHED_SANITIZED_ENTRY_OVERHEAD = 8

private class SanitizedDaysCacheKey(
    val days: Map<String, Long>,
    val signature: String
) {
    override fun hashCode(): Int =
        System.identityHashCode(days) * 31 +
            signature.hashCode()

    override fun equals(other: Any?): Boolean =
        other is SanitizedDaysCacheKey &&
            other.days === days &&
            other.signature == signature
}

private class SanitizedDaysCacheEntry(
    val result: Map<String, Long>,
    val retainedEntries: Int
)

// Access-order LinkedHashMap = LRU order.
private val sanitizedDaysCache =
    LinkedHashMap<
        SanitizedDaysCacheKey,
        SanitizedDaysCacheEntry
    >(16, 0.75f, true)

private var sanitizedDaysCacheRetainedEntries = 0

/** Retained-entry total, for tests/diagnostics. */
internal fun sanitizedDaysCacheRetainedEntries(): Int =
    synchronized(sanitizedDaysCache) {
        sanitizedDaysCacheRetainedEntries
    }

/** Registration count, for tests/diagnostics. */
internal fun sanitizedDaysCacheSize(): Int =
    synchronized(sanitizedDaysCache) {
        sanitizedDaysCache.size
    }

/** Drop every registration (tests). */
internal fun clearSanitizedDaysCache() {
    synchronized(sanitizedDaysCache) {
        sanitizedDaysCache.clear()
        sanitizedDaysCacheRetainedEntries = 0
    }
}

internal fun cachedSanitizeGroupMemberDays(
    days: Map<String, Long>,
    member: GroupMemberProgress,
    today: LocalDate = LocalDate.now(),
    minDateKey: String? = null
): Map<String, Long> {
    // Round 43 Area B F1: userId is not a sanitize
    // input (caps read aggregates/joined/floor/
    // today only) and a corrupt mega uid must not
    // be retained whole in every cache key.
    val signature = listOf(
        member.joinedAtMillis,
        member.todayCount, member.todayDateKey.take(16),
        member.weeklyCount, member.weeklyDateKey.take(16),
        member.lifetimeTotalCount, today.toString(),
        minDateKey ?: ""
    ).joinToString("|")
    synchronized(sanitizedDaysCache) {
        sanitizedDaysCache[
            SanitizedDaysCacheKey(days, signature)
        ]?.let { return it.result }
    }
    val sanitized = sanitizeGroupMemberDaysFrom(
        days, member, today, minDateKey
    )
    // Immutable result: callers share the cached
    // instance safely; nobody can mutate it into a
    // poisoned cache entry or a stale content hit.
    val result: Map<String, Long> =
        java.util.Collections.unmodifiableMap(sanitized)
    val retained = result.size +
        CACHED_SANITIZED_ENTRY_OVERHEAD
    if (retained > MAX_CACHED_SANITIZED_TOTAL_ENTRIES) {
        return result
    }
    synchronized(sanitizedDaysCache) {
        val key = SanitizedDaysCacheKey(result, signature)
        val replaced = sanitizedDaysCache.put(
            key,
            SanitizedDaysCacheEntry(result, retained)
        )
        if (replaced != null) {
            sanitizedDaysCacheRetainedEntries -=
                replaced.retainedEntries
        }
        sanitizedDaysCacheRetainedEntries += retained
        // LRU eviction: eldest (least recently used)
        // first, until both bounds hold. The entry
        // just registered is most-recent, so it is
        // evicted last and only if it alone busts a
        // bound (already excluded above).
        val iterator = sanitizedDaysCache.entries.iterator()
        while (iterator.hasNext() &&
            (sanitizedDaysCacheRetainedEntries >
                MAX_CACHED_SANITIZED_TOTAL_ENTRIES ||
                sanitizedDaysCache.size >
                MAX_CACHED_SANITIZED_DOCS)
        ) {
            val eldest = iterator.next()
            iterator.remove()
            sanitizedDaysCacheRetainedEntries -=
                eldest.value.retainedEntries
        }
    }
    return result
}

/**
 * Fix 326 F1: merge the viewer's own per-group days from the two
 * sources that can hold them. The 144 migration dropped the legacy
 * (shared) ledger, so pre-cutover days live ONLY in the
 * member_history doc; the per-user ledger holds the fresh days.
 * Union of both, max per day (Round 15 P2-4: a stale
 * ledger must not undercount a newer doc day). Never pick
 * one source over the other — the all-or-nothing fallback hid the
 * viewer's legit pre-cutover days from Group history (Yesterday
 * read 12 instead of 21) the moment the ledger went non-empty.
 */
fun mergeSelfGroupDays(
    ledgerDays: Map<String, Long>,
    docDays: Map<String, Long>,
    // Round 15 Area B P2-4: dateKey -> the exact value an
    // EXPLICIT reduction on this phone set that day to.
    // Only these days may go below the max (see below).
    explicitReduceDays: Map<String, Long> = emptyMap()
): Map<String, Long> {
    // Round 15 Area B P2-4: MAX per day, never ledger-wins.
    // The ledger can be STALE for a day the cloud doc holds
    // newer (same account tapped on another device, or this
    // phone's ledger predates a restore) — ledger-wins
    // undercounted the self history and the Top 3 ranking
    // (ledger 100 vs doc 150 showed 100). The one exception
    // is an explicit-reduce day: its recorded target wins
    // exactly (0 removes the day), so a deliberate reduction
    // still shows at once instead of being maxed back up by
    // the not-yet-mirrored doc. Same contract as
    // mergeMemberHistoryDaysForPush (Round 13).
    val merged = (ledgerDays.keys + docDays.keys)
        .associateWith { dateKey ->
            maxOf(ledgerDays[dateKey] ?: 0L, docDays[dateKey] ?: 0L)
        }
        .toMutableMap()
    for ((dateKey, target) in explicitReduceDays) {
        if (target > 0L) merged[dateKey] = target else merged.remove(dateKey)
    }
    merged.entries.removeIf { it.value <= 0L }
    return merged
}

/**
 * Round 22 Area B P3: the self-history DISPLAY merge —
 * fresh ledger + doc days, capped to the member row.
 * The caller MUST pass the FRESH member row re-read
 * after the doc fetch, never the row captured when the
 * screen opened: taps landed during the fetch raise
 * the aggregates, and sanitizing against the captured
 * (stale) row capped the merged days to the pre-tap
 * today/lifetime, cutting those taps out of the
 * displayed history until the screen was reopened.
 */
fun sanitizedSelfGroupDaysMerge(
    freshLedgerDays: Map<String, Long>,
    docDays: Map<String, Long>,
    explicitReduceDays: Map<String, Long> = emptyMap(),
    freshMember: GroupMemberProgress,
    today: LocalDate = LocalDate.now()
): Map<String, Long> = sanitizeGroupMemberDays(
    mergeSelfGroupDays(freshLedgerDays, docDays, explicitReduceDays),
    freshMember,
    today
)

/**
 * Round 23 Area B F2: another member's fetched history
 * days, judged against the FRESH group re-read AFTER
 * the fetch — never the group/member captured when the
 * screen opened. The captured copy predates a removal
 * landed during the fetch (the removed member's days
 * still displayed, sanitized against their stale
 * aggregates) and predates aggregate moves (the stale
 * caps cut or admitted days the fresh row would not).
 * Null = display nothing: no fresh group, the viewer
 * is no longer on its roster, or the member is no
 * longer on it. Otherwise the doc days are filtered
 * to the fresh creation/join dates and sanitized
 * against the fresh member row.
 */
/**
 * Round 25 Area B P3: the member-history ROSTER gate,
 * judged on the fresh group alone — a MAIN_DUROOD
 * group whose fresh roster still lists BOTH the viewer
 * and the member. The retained member-history state
 * rendered with no such gate: a member (or the viewer)
 * removed while the screen was open, a deleted group,
 * or an auth switch kept the retained days and the
 * stale display name on screen until a reload happened
 * to land. Blank viewer/member fails closed.
 */
fun memberHistoryRosterValid(
    freshGroup: GroupItem?,
    viewerUserId: String,
    memberId: String
): Boolean {
    val group = freshGroup ?: return false
    return group.type == GroupType.MAIN_DUROOD &&
        viewerUserId.isNotBlank() && memberId.isNotBlank() &&
        group.members.any { it.userId == viewerUserId } &&
        group.members.any { it.userId == memberId }
}

fun freshOtherMemberHistoryDays(
    freshGroup: GroupItem?,
    viewerUserId: String,
    memberId: String,
    docDays: Map<String, Long>,
    today: LocalDate = LocalDate.now()
): Map<String, Long>? {
    val group = freshGroup ?: return null
    // Round 25: type + blank ids fail closed too (a
    // custom-zikr group has no member history at all).
    if (!memberHistoryRosterValid(group, viewerUserId, memberId)) {
        return null
    }
    val freshMember = group.members
        .firstOrNull { it.userId == memberId } ?: return null
    // Round 42 Area B N6: floor folded into the
    // cached single-pass sanitize.
    return cachedSanitizeGroupMemberDays(
        docDays,
        freshMember,
        today,
        minDateKey = groupDateKeyOfMillis(
            maxOf(group.createdAtMillis, freshMember.joinedAtMillis)
        )
    )
}

/**
 * Round 25 Area B P3: RETAINED member-history days
 * (self or other) re-judged at RENDER against the
 * fresh roster — the navigation twin of
 * [freshPeriodHistories]. Null = display nothing (and
 * auto-back): no fresh group, a non-MAIN_DUROOD group,
 * or the viewer/member off the fresh roster.
 * Otherwise the retained days are re-filtered to the
 * fresh creation/join dates and re-sanitized against
 * the fresh member row, so aggregates that shrank
 * since the load are the caps now.
 */
fun freshMemberHistoryDays(
    freshGroup: GroupItem?,
    viewerUserId: String,
    memberId: String,
    retainedDays: Map<String, Long>,
    today: LocalDate = LocalDate.now()
): Map<String, Long>? = freshOtherMemberHistoryDays(
    freshGroup, viewerUserId, memberId, retainedDays, today
)

/**
 * Round 24 Area B P3: period/group histories judged
 * against the FRESH roster — never the roster captured
 * when the load started or the histories retained from
 * an earlier load. Retained/fetched docs were merged
 * unfiltered, so a member removed since (or a viewer
 * removed / an auth switch under the live VM) kept
 * contributing days to the group totals until a clean
 * reload happened to land. Null = display nothing and
 * clear: no fresh group, a non-MAIN_DUROOD group, or
 * the viewer is not on the fresh roster. Otherwise
 * only docs whose key AND doc userId are a fresh
 * member survive, re-filtered to the fresh creation/
 * join dates and re-sanitized against the fresh
 * member row (aggregates that moved since the doc was
 * loaded are the caps now).
 */
fun freshPeriodHistories(
    histories: Map<String, MemberHistoryDoc>,
    freshGroup: GroupItem?,
    viewerUserId: String,
    today: LocalDate = LocalDate.now()
): Map<String, MemberHistoryDoc>? {
    val group = freshGroup ?: return null
    if (group.type != GroupType.MAIN_DUROOD ||
        viewerUserId.isBlank() ||
        group.members.none { it.userId == viewerUserId }
    ) {
        return null
    }
    val freshMembers = group.members.distinctBy { it.userId }
    // Round 42 Area B N6: total day-entry budget.
    // 512 fetched docs x 4,000 days = 2M entries
    // re-sanitized at every judge/render. Docs past
    // the budget are DEFERRED (omitted) — the load
    // path counts a fetched-but-omitted doc as
    // deferred, so totals say partial honestly
    // instead of silently truncating days inside a
    // doc. Normal groups (a few hundred days per
    // member) never reach it.
    // Round 43 Area B F2: the budget is allocated in
    // fetch-plan rank order (lifetime desc, then
    // name, then uid — periodHistoryFetchPlan), with
    // the viewer first, never in roster join order:
    // join order could spend the whole budget on
    // early joiners and defer the highest-lifetime
    // member and the viewer themselves. Only doc
    // holders are ranked (the fetched set), and the
    // result below is still built in roster order,
    // so a fully-funded judge is byte-stable.
    val candidates = freshMembers.filter { member ->
        val doc = histories[member.userId]
        // mergedDays sums doc VALUES, so a doc parked
        // under a current member's key but naming a
        // removed/other user must not ride in either.
        doc != null && doc.userId == member.userId
    }
    val ranked = candidates
        .map { member ->
            Triple(
                member,
                member.lifetimeTotalCount.coerceAtLeast(0L),
                boundedNameForDisplay(member.displayName, "")
                    .lowercase(Locale.US)
            )
        }
        .sortedWith(
            compareByDescending<Triple<GroupMemberProgress, Long, String>> {
                it.first.userId == viewerUserId
            }.thenByDescending { it.second }
                .thenBy { it.third }
                .thenBy { it.first.userId }
        )
        .map { it.first }
    var entryBudget = MAX_PERIOD_TOTAL_DAY_ENTRIES
    val fundedIds = HashSet<String>()
    for (member in ranked) {
        val doc = histories.getValue(member.userId)
        if (doc.days.size > entryBudget) continue
        entryBudget -= doc.days.size
        fundedIds += member.userId
    }
    val result = LinkedHashMap<String, MemberHistoryDoc>()
    for (member in freshMembers) {
        if (member.userId !in fundedIds) continue
        val doc = histories.getValue(member.userId)
        result[member.userId] = doc.copy(
            days = cachedSanitizeGroupMemberDays(
                doc.days,
                member,
                today,
                // Fix 157: viewer ke join se pehle ki group history
                // naye member ko nahi dikhti (post-join only).
                minDateKey = groupDateKeyOfMillis(
                    maxOf(
                        group.createdAtMillis,
                        member.joinedAtMillis,
                        group.members.first { it.userId == viewerUserId }
                            .joinedAtMillis
                    )
                )
            )
        )
    }
    return result
}

/**
 * Round 1 Area B P1-1 + P2-9: the days a member_history mirror push
 * may write. The old push preserved only doc days BEFORE this phone's
 * ledger cutover date and took everything on/after it from the local
 * ledger alone — after sign-out (ledger cleared) or on a second
 * device (empty ledger, old cutover) that full-set() wiped the
 * member's real group days from the cloud doc. Now the existing doc
 * days are ALWAYS preserved (max per day, explicit-reduce
 * markers excepted, so reductions made on this phone still land), and both sources are filtered to the
 * group-creation / member-join date and capped to the members[]
 * aggregates — so a polluted doc (leaked personal days) still cleans
 * itself on the next push, without ever wiping legit days just
 * because this phone's ledger is empty.
 */
fun mergeMemberHistoryDaysForPush(
    existingDocDays: Map<String, Long>,
    ledgerDays: Map<String, Long>,
    groupCreatedAtMillis: Long,
    member: GroupMemberProgress?,
    today: LocalDate = LocalDate.now(),
    // Round 13 Area B P2: dateKey -> the exact value an
    // EXPLICIT reduction on this phone set that day to. Only
    // these days may decrease the cloud day; every other day
    // merges max(ledger, doc), so a stale ledger (100) can
    // never overwrite a newer same-account cloud day (150).
    explicitReduceDays: Map<String, Long> = emptyMap(),
    // Round 3 Area B P2-6: true only when the caller refreshed the
    // member aggregates from the SERVER (not cache) and the doc
    // still exceeds them — the excess is then proven leak, so the
    // caps are the refreshed aggregates exactly (lifetime included)
    // and the push self-cleans the doc. Without confirmation the
    // Round 2 max(local, doc-implied) cap stands, so stale local
    // aggregates can never trim legit doc days.
    aggregatesConfirmed: Boolean = false
): Map<String, Long> {
    val startMillis = maxOf(groupCreatedAtMillis, member?.joinedAtMillis ?: 0L)
    val cleanDocDays = filterDaysFromGroupCreation(existingDocDays, startMillis)
        .filterValues { it > 0L }
    val cleanLedgerDays = filterDaysFromGroupCreation(ledgerDays, startMillis)
        .filterValues { it > 0L }
    val cleanReduceDays = filterDaysFromGroupCreation(
        explicitReduceDays.filterValues { it >= 0L }, startMillis
    )
    // Round 13 Area B P2: max per day, never ledger-wins. The
    // old mergeSelfGroupDays (ledger wins) let a stale ledger
    // on this phone (100, from before another device pushed
    // 150 for the same account) overwrite the newer cloud
    // day on the next mirror. An explicit-reduce day is the
    // one exception: its recorded target wins exactly (0
    // removes the day), so a deliberate reduction still lands.
    val merged = (cleanDocDays.keys + cleanLedgerDays.keys)
        .associateWith { dateKey ->
            maxOf(cleanDocDays[dateKey] ?: 0L, cleanLedgerDays[dateKey] ?: 0L)
        }
        .toMutableMap()
    for ((dateKey, target) in cleanReduceDays) {
        if (target > 0L) merged[dateKey] = target else merged.remove(dateKey)
    }
    merged.entries.removeIf { it.value <= 0L }
    if (member == null) return merged
    // Round 2 Area B P1-1: the sanitize cap is max(local aggregates,
    // doc-implied aggregates). The local members[] row can be STALE
    // (taps landed from another device / before a sign-out; this
    // phone has not refreshed since) while the doc holds the legit
    // days those taps produced — capping to the stale local row
    // trimmed real group days out of the cloud doc on the next
    // mirror push. The caller also refreshes aggregates first when
    // the doc exceeds them; this cap is the belt to that brace.
    // Display sanitizing is unchanged (still capped to members[]),
    // so leaked personal days stay hidden on screen even while the
    // push refuses to destroy days it cannot prove are leaks.
    val (weekStart, weekEnd) = isoWeekRange(today)
    // Round 42 Area B N6: doc-implied aggregates in
    // ONE pass (was today lookup + range sum + total
    // sum, each re-walking/re-parsing the doc).
    val weekStartKey = weekStart.toString()
    val weekEndKey = weekEnd.toString()
    var docImpliedWeekly = 0L
    var docImpliedLifetime = 0L
    for ((dateKey, count) in cleanDocDays) {
        docImpliedLifetime += count
        if (dateKey in weekStartKey..weekEndKey &&
            isCanonicalGroupDateKey(dateKey)
        ) {
            docImpliedWeekly += count.coerceAtLeast(0L)
        }
    }
    val docImpliedToday = cleanDocDays[today.toString()] ?: 0L
    // Round 5 Area B P1: a synthesized zero row (memberIds
    // without a members[] row) proves nothing about the
    // member's real aggregates — confirming against it capped
    // the push to zero and wiped the history doc. It can
    // never confirm; the max(local, doc-implied) cap stands.
    val capMember = if (aggregatesConfirmed && !member.statsRowSynthesized) {
        member.copy(
            todayCount = member.effectiveTodayCount(today.toString()),
            todayDateKey = today.toString(),
            weeklyCount = member.effectiveWeeklyCount(GroupLogic.currentIsoWeekKey(today)),
            weeklyDateKey = GroupLogic.currentIsoWeekKey(today),
            lifetimeTotalCount = member.lifetimeTotalCount.coerceAtLeast(0L)
        )
    } else {
        member.copy(
            todayCount = maxOf(member.effectiveTodayCount(today.toString()), docImpliedToday),
            todayDateKey = today.toString(),
            weeklyCount = maxOf(
                member.effectiveWeeklyCount(GroupLogic.currentIsoWeekKey(today)),
                docImpliedWeekly
            ),
            weeklyDateKey = GroupLogic.currentIsoWeekKey(today),
            lifetimeTotalCount = maxOf(member.lifetimeTotalCount, docImpliedLifetime)
        )
    }
    return sanitizeGroupMemberDays(merged, capMember, today)
}

/**
 * Round 1 Area B P2-6: one ranking row's period count.
 * - CUSTOM_ZIKR groups have no member_history docs at all, so their
 *   rows always show the synced members[] weekly count (the old code
 *   summed the empty histories and showed "This week: 0" forever).
 * - A failed history load (member missing from [periodHistories])
 *   falls back to the instant weekly count for a WEEK period instead
 *   of a false 0; MONTH/CUSTOM have no instant source, so they show
 *   no line (null) rather than a wrong number.
 * - While loading, WEEK shows the instant count; MONTH/CUSTOM keep
 *   the previous load's count when there is one.
 */
fun memberPeriodCountForDisplay(
    groupType: GroupType,
    periodKind: GroupPeriodKind,
    historiesLoading: Boolean,
    hasHistory: Boolean,
    periodCount: Long?,
    instantWeeklyCount: Long
): Long? = when {
    groupType == GroupType.CUSTOM_ZIKR -> instantWeeklyCount
    periodKind == GroupPeriodKind.WEEK && !hasHistory -> instantWeeklyCount
    historiesLoading && periodKind == GroupPeriodKind.WEEK -> instantWeeklyCount
    hasHistory -> periodCount
    else -> null
}

/** Sum of the days map inside [start, endInclusive]; unparseable keys are skipped. */
fun sumDaysInRange(
    days: Map<String, Long>,
    start: LocalDate,
    endInclusive: LocalDate
): Long {
    // Round 42 Area B N6: canonical string range,
    // no per-entry LocalDate.parse.
    val startKey = start.toString()
    val endKey = endInclusive.toString()
    var total = 0L
    for ((dateKey, count) in days) {
        if (dateKey in startKey..endKey &&
            isCanonicalGroupDateKey(dateKey)
        ) {
            total += count.coerceAtLeast(0L)
        }
    }
    return total
}

/**
 * Group total + per-member totals for a date range, summed over every
 * member's history doc. Members with no doc (or no days in range)
 * contribute 0 and are still listed, so the leaderboard never drops a
 * member for having no history yet.
 */
fun periodTotals(
    histories: Map<String, MemberHistoryDoc>,
    memberIds: List<String>,
    start: LocalDate,
    endInclusive: LocalDate
): Pair<Long, Map<String, Long>> {
    // Round 42 Area B N6: each distinct doc summed
    // ONCE in a single pass (the old form re-walked
    // and re-parsed a doc per memberIds occurrence);
    // a duplicated memberId still adds its total to
    // the group sum per occurrence, as before.
    val startKey = start.toString()
    val endKey = endInclusive.toString()
    val perMember = LinkedHashMap<String, Long>()
    for (userId in memberIds) {
        if (userId in perMember) continue
        var total = 0L
        val days = histories[userId]?.days
        if (days != null) {
            for ((dateKey, count) in days) {
                if (dateKey in startKey..endKey &&
                    isCanonicalGroupDateKey(dateKey)
                ) {
                    total += count.coerceAtLeast(0L)
                }
            }
        }
        perMember[userId] = total
    }
    var groupTotal = 0L
    for (userId in memberIds) {
        groupTotal += perMember[userId] ?: 0L
    }
    return groupTotal to perMember
}

/**
 * Round 39 Area B N3: bounded group-detail period
 * history fetch. The detail load fetched one
 * member_history doc per member with no count bound
 * (rules allow 10,000 members; a signature change
 * retried the whole roster up to 3x). Fetch order is
 * the ranking order (lifetime desc — the visible
 * rows first), self excluded (local ledger), members
 * whose lifetime bound proves a zero period total
 * never fetched. Past [MAX_PERIOD_HISTORY_FETCHES]
 * the rest are DEFERRED: their rows show the honest
 * partial state (WEEK instant count / MONTH-CUSTOM
 * no line), never a guessed zero, and the period
 * target judgement defers unless proven (see
 * [periodTargetProof]).
 */
const val MAX_PERIOD_HISTORY_FETCHES = 512

/**
 * Round 42 Area B N6: total day entries one period
 * judge/render pass will sanitize (see
 * freshPeriodHistories). 512 members x 512 days.
 */
const val MAX_PERIOD_TOTAL_DAY_ENTRIES = 262_144

/**
 * Round 43 Area B F2: the honest-partial note for
 * members deferred past a bounded period-history
 * load (fetch cap or day-entry budget). The old
 * wording claimed counts were "shown for the top
 * members" — false when allocation followed join
 * order, and still not guaranteed for every
 * deferral shape (a bound-zero member can hold a
 * top lifetime), so the note now claims only what
 * is true: some members are not loaded yet and
 * the counts are partial. Null = nothing deferred.
 * One wording for the detail and history screens.
 * Pure for tests.
 */
fun periodDeferredNote(deferredMemberCount: Int): String? =
    when {
        deferredMemberCount <= 0 -> null
        deferredMemberCount == 1 ->
            "Period counts may be incomplete: " +
                "1 member is not loaded yet."
        else ->
            "Period counts may be incomplete: " +
                "$deferredMemberCount members are not " +
                "loaded yet."
    }

/** Upper bound on a member's period total (sanitize caps days at lifetime). */
fun memberPeriodUpperBound(
    member: GroupMemberProgress,
    periodEnd: LocalDate
): Long {
    val joinedDate = member.joinedAtMillis.takeIf { it > 0L }
        ?.let {
            Instant.ofEpochMilli(it)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
        }
    if (joinedDate != null && joinedDate.isAfter(periodEnd)) {
        return 0L
    }
    return member.lifetimeTotalCount.coerceAtLeast(0L)
}

data class PeriodHistoryFetchPlan(
    /** Members to fetch, ranking order, at most the cap. */
    val fetchMembers: List<GroupMemberProgress>,
    /** Members proven zero for the period — no fetch owed. */
    val provenZeroMembers: List<GroupMemberProgress>,
    /** Members deferred past the cap (honest partial). */
    val deferredMembers: List<GroupMemberProgress>
) {
    /** Sum of deferred members' period upper bounds. */
    fun deferredUpperBound(periodEnd: LocalDate): Long =
        deferredMembers.sumOf {
            memberPeriodUpperBound(it, periodEnd)
        }
}

fun periodHistoryFetchPlan(
    members: List<GroupMemberProgress>,
    currentUserId: String,
    periodEnd: LocalDate,
    cap: Int = MAX_PERIOD_HISTORY_FETCHES
): PeriodHistoryFetchPlan {
    // Round 42 Area B N6: sort keys precomputed once
    // per member, not per comparison.
    data class Ranked(
        val member: GroupMemberProgress,
        val lifetime: Long,
        val nameKey: String
    )
    val ranked = members.distinctBy { it.userId }
        .filter { it.userId != currentUserId }
        .map { member ->
            Ranked(
                member,
                member.lifetimeTotalCount.coerceAtLeast(0L),
                boundedNameForDisplay(member.displayName, "")
                    .lowercase(Locale.US)
            )
        }
        .sortedWith(
            compareByDescending<Ranked> { it.lifetime }
                .thenBy { it.nameKey }
                .thenBy { it.member.userId }
        )
        .map { it.member }
    // Proven zero = lifetime zero only. A member who
    // joined after a past CUSTOM period end also has
    // a zero period bound, but their history doc may
    // hold real days outside the period — they defer
    // (bound 0 in the proof) instead of being
    // synthesized empty in the group history.
    val provenZero = ranked.filter {
        it.lifetimeTotalCount.coerceAtLeast(0L) <= 0L
    }
    val candidates = ranked.filter {
        memberPeriodUpperBound(it, periodEnd) > 0L
    }
    val boundZeroDeferred = ranked.filter {
        it.lifetimeTotalCount.coerceAtLeast(0L) > 0L &&
            memberPeriodUpperBound(it, periodEnd) <= 0L
    }
    return PeriodHistoryFetchPlan(
        fetchMembers = candidates.take(cap.coerceAtLeast(0)),
        provenZeroMembers = provenZero,
        deferredMembers = candidates.drop(cap.coerceAtLeast(0)) +
            boundZeroDeferred
    )
}

enum class PeriodTargetProof { COMPLETE, NOT_COMPLETE, DEFERRED }

/**
 * Is the period target proven from fetched totals?
 * Fetched sum at/above target proves COMPLETE;
 * fetched sum plus every deferred member's upper
 * bound below target proves NOT_COMPLETE; anything
 * between defers — never a guessed judgement.
 */
fun periodTargetProof(
    fetchedPeriodTotal: Long,
    deferredUpperBound: Long,
    target: Long
): PeriodTargetProof = when {
    target <= 0L -> PeriodTargetProof.NOT_COMPLETE
    fetchedPeriodTotal >= target -> PeriodTargetProof.COMPLETE
    fetchedPeriodTotal + deferredUpperBound.coerceAtLeast(0L) <
        target -> PeriodTargetProof.NOT_COMPLETE
    else -> PeriodTargetProof.DEFERRED
}

/** Merged per-day totals across all members (dateKey -> group total). */
fun mergedDays(histories: Map<String, MemberHistoryDoc>): Map<String, Long> {
    val merged = LinkedHashMap<String, Long>()
    for (doc in histories.values) {
        for ((dateKey, count) in doc.days) {
            merged[dateKey] = (merged[dateKey] ?: 0L) + count.coerceAtLeast(0L)
        }
    }
    return merged
}

/**
 * Fix 324 Item 3: on clean data the history docs can never hold more
 * than the members' lifetime totals — the docs mirror the same group
 * taps members[] accumulates. A violation is a leak signal (a doc
 * holding another account's, pre-group, or pre-join days), never a
 * crash: callers log it and keep displaying the docs.
 */
fun historyLifetimeInvariantViolated(
    histories: Map<String, MemberHistoryDoc>,
    members: List<GroupMemberProgress>
): Boolean {
    val docSum = histories.values.sumOf { doc -> doc.days.values.sumOf { it.coerceAtLeast(0L) } }
    val lifetimeSum = members.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
    return docSum > lifetimeSum
}

private val shortMonthFormatter = DateTimeFormatter.ofPattern("MMM", Locale.US)
private val longMonthFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

/** "8 Dec – 14 Dec" for an ISO week range. */
fun weekRangeLabel(start: LocalDate, endInclusive: LocalDate): String {
    return "${start.dayOfMonth} ${start.format(shortMonthFormatter)} – ${endInclusive.dayOfMonth} ${endInclusive.format(shortMonthFormatter)}"
}

/**
 * Finished ISO weeks (all weeks present in the data strictly before the
 * current one — future-dated days never count as finished), newest first,
 * capped at [maxPeriods]. A week that straddles a year boundary is keyed
 * by its ISO week-based year, so late-December days never land in the
 * wrong year's block.
 */
fun finishedIsoWeeks(
    histories: Map<String, MemberHistoryDoc>,
    today: LocalDate = LocalDate.now(),
    maxPeriods: Int = 12
): List<FinishedPeriod> {
    val currentWeekKey = GroupLogic.currentIsoWeekKey(today)
    val byWeek = LinkedHashMap<String, MutableList<Pair<LocalDate, Long>>>()
    for ((dateKey, total) in mergedDays(histories)) {
        val date = parseDateKeyOrNull(dateKey) ?: continue
        val weekKey = GroupLogic.currentIsoWeekKey(date)
        // Finished means strictly before the current week: a future-dated
        // day (wrong phone clock / corrupt record) must never show as a
        // finished week.
        if (weekKey >= currentWeekKey) continue
        byWeek.getOrPut(weekKey) { mutableListOf() }.add(date to total)
    }
    return byWeek.entries
        .sortedByDescending { it.key }
        .take(maxPeriods)
        .mapNotNull { (weekKey, days) ->
            val (start, end) = isoWeekRangeForKey(weekKey) ?: return@mapNotNull null
            val sortedDays = days.sortedByDescending { it.first }
            val weekNumber = weekKey.substringAfter("-W").toIntOrNull() ?: 0
            // Round 9 Area B P3: the year is the ISO week-based
            // year from the key — 2025-W01 starts 30 Dec 2024,
            // and start.year labelled it 2024.
            FinishedPeriod(
                label = weekRangeLabel(start, end),
                sublabel = "Week $weekNumber · ${weekKey.substringBefore("-W")} · ${if (sortedDays.size == 1) "1 day" else "${sortedDays.size} days"}",
                total = sortedDays.sumOf { it.second },
                days = sortedDays
            )
        }
}

/**
 * Finished calendar months (all months present in the data strictly
 * before the current one), newest first, capped at [maxPeriods].
 */
fun finishedMonths(
    histories: Map<String, MemberHistoryDoc>,
    today: LocalDate = LocalDate.now(),
    maxPeriods: Int = 12
): List<FinishedPeriod> {
    val currentMonth = YearMonth.from(today)
    val byMonth = LinkedHashMap<YearMonth, MutableList<Pair<LocalDate, Long>>>()
    for ((dateKey, total) in mergedDays(histories)) {
        val date = parseDateKeyOrNull(dateKey) ?: continue
        val yearMonth = YearMonth.from(date)
        // Finished means strictly before the current month: a future-dated
        // day must never show as a finished month.
        if (yearMonth >= currentMonth) continue
        byMonth.getOrPut(yearMonth) { mutableListOf() }.add(date to total)
    }
    return byMonth.entries
        .sortedByDescending { it.key }
        .take(maxPeriods)
        .map { (yearMonth, days) ->
            val sortedDays = days.sortedByDescending { it.first }
            FinishedPeriod(
                label = yearMonth.format(longMonthFormatter),
                sublabel = if (sortedDays.size == 1) "1 day" else "${sortedDays.size} days",
                total = sortedDays.sumOf { it.second },
                days = sortedDays
            )
        }
}
