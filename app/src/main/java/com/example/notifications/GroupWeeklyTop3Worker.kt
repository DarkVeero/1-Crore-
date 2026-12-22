package com.example.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.R
import com.example.CORRUPT_RAW_SUFFIX
import com.example.boundedNameForDisplay
import com.example.boundedTrimmedOrNull
import com.example.preserveCorruptRaw
import com.example.rawPrefValue
import com.example.safeGetBooleanPreserving
import com.example.safeGetIntPreserving
import com.example.toLongLosslessOrNull
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.cachedSanitizeGroupMemberDays
import com.example.groups.filterDaysFromGroupAndJoin
import com.example.groups.groupDateKeyOfMillis
import com.example.groups.mergeSelfGroupDays
import com.example.groups.isoWeekRangeForKey
import com.example.groups.sumDaysInRange
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

// Fix 323 Item E (9 Dec 2026, owner order): at the end of each week, a
// LOCAL notification lists the week's Top 3 readers — ONLY that, no
// congrats notification (the code-134 on-open congrats already covers
// completing the target). Each member's phone fires it locally from the
// same data as the group history (own ledger + others' member_history
// docs), so every member sees the same Top 3. WorkManager cannot
// promise an exact Monday 00:00 (Doze/battery) — the worker runs every
// 6 hours and fires once per group for the most recently finished ISO
// week (Monday morning-ish, accepted by the owner, Q7).
//
// Ranking data is MAIN_DUROOD only. A member with 0 in the closed week
// never appears; fewer than 3 readers with counts > 0 → only those are
// listed; nobody read → skip silently (and do NOT mark fired, so a late
// sync can still fire it later in the week). A Firestore failure
// retries the whole run (Result.retry) — never notify on partial data.
// Tap opens the app (no group deep-link plumbing exists).

/**
 * Groups this user may be notified about: Durood groups they are
 * actually a member of. The local registry can hold groups from
 * another account on the same phone (or a group they left/were
 * removed from whose local copy lingers) — notifying for those
 * leaks another group's readers and reads member_history docs the
 * rules will deny.
 */
fun top3EligibleGroups(groups: List<GroupItem>, currentUserId: String): List<GroupItem> =
    groups.filter { group ->
        group.type == GroupType.MAIN_DUROOD &&
            group.members.any { it.userId == currentUserId }
    }
        // Round 3 Area C: a duplicated registry entry for the
        // same group must not notify twice.
        .distinctBy { it.id }

/**
 * Round 25 Area B P3: the Top 3 group as judged at
 * MARK/POST time from a FRESH getGroupsForUser read —
 * never the raw getGroupById registry copy. That copy
 * carries groups deleted for this user / left /
 * removed-from (it lingers for other accounts), and
 * the old pre-mark check never judged the TYPE, so a
 * group that stopped being MAIN_DUROOD still posted.
 * Null on any doubt: absent from the fresh list (not a
 * member / deleted for this user), non-MAIN_DUROOD,
 * viewer off the roster, deleted flag set, or a
 * pending create/join/delete/leave/removal exclusion.
 * The caller leaves the week unmarked (pre-mark) or
 * unmarks it (inside post) so a later run can retry.
 * Pure for tests.
 */
fun top3FreshPostGroup(
    groupsForUser: List<GroupItem>,
    groupId: String,
    currentUserId: String,
    pendingExcludedIds: Set<String>,
    deletedForUser: Boolean = false
): GroupItem? {
    if (deletedForUser || groupId in pendingExcludedIds ||
        currentUserId.isBlank()
    ) {
        return null
    }
    val fresh = groupsForUser.firstOrNull { it.id == groupId }
        ?: return null
    return fresh.takeIf {
        it.type == GroupType.MAIN_DUROOD &&
            it.members.any { member -> member.userId == currentUserId }
    }
}

/**
 * Top 3 by closed-week total, count > 0 only, most-read first.
 * Round 3 Area C: ties break deterministically by name (the old
 * count-only sort kept member-list order, which differs per
 * phone, so tied readers ranked differently for each member),
 * and a blank display name falls back instead of printing
 * "1.  (500)".
 */
fun rankClosedWeekTopThree(totals: List<Pair<String, Long>>): List<Pair<String, Long>> =
    rankClosedWeekTopThreeByMember(
        totals.map { (name, count) -> Triple(name, name, count) }
    ).map { (_, name, count) -> name to count }

/**
 * Round 7 Area B P2 (tie uid): (userId, displayName, count)
 * ranking — name ties (two members sharing a display name
 * and count) break by uid, so every phone ranks the same
 * Top 3 instead of member-list order.
 */
fun rankClosedWeekTopThreeByMember(
    totals: List<Triple<String, String, Long>>
): List<Triple<String, String, Long>> {
    // Round 42 Area B N6: sanitize + lowercase key
    // precomputed ONCE per member — the selector
    // form lowercased on every comparison.
    data class Ranked(
        val uid: String,
        val name: String,
        val nameKey: String,
        val count: Long
    )
    return totals
        .map { (uid, name, count) ->
            // Round 17 Area B P3-5: member names are
            // user-controlled text in a structured ranked
            // list — a newline/bidi name could inject a
            // fake "2. Evil (9999)" line or reorder the
            // message. One line, always.
            val clean =
                GroupLogic.sanitizeNameForMessage(name, "Member")
            Ranked(uid, clean, clean.lowercase(Locale.US), count)
        }
        .filter { it.count > 0 }
        .sortedWith(
            // Name-key ties break by uid, exactly as
            // rankedMembers / weeklyTopThree rank them
            // — a raw case-sensitive name step here
            // ordered "Ibrahim" before "ibrahim" while
            // the in-app list ordered by uid.
            compareByDescending<Ranked> { it.count }
                .thenBy { it.nameKey }
                .thenBy { it.uid }
        )
        .take(3)
        .map { Triple(it.uid, it.name, it.count) }
}

/**
 * Round 42 Area B N6: sanitize-once week totals
 * per fetched doc. The batch proof re-sanitized
 * EVERY fetched doc after EVERY batch (cumulative
 * 64+128+...+512 docs x 4,000 days), then the
 * fresh ranking and the final fence each
 * re-sanitized all of them again. Totals are
 * cached by the raw days map's identity + the
 * member-aggregate signature that determines the
 * sanitize caps: a batch only sanitizes its NEW
 * docs, and fresh/final hit whenever the fresh
 * row's aggregates are unchanged (the normal
 * case); a moved aggregate re-sanitizes exactly
 * that member. Bounded by a clear past 1,024 docs.
 */
class Top3WeekTotalCache {
    private val byDays =
        java.util.IdentityHashMap<
            Map<String, Long>,
            MutableMap<String, Long>
            >()

    fun total(
        member: com.example.groups.GroupMemberProgress,
        rawDays: Map<String, Long>,
        groupCreatedAtMillis: Long,
        weekStart: LocalDate,
        weekEnd: LocalDate
    ): Long {
        val today = LocalDate.now()
        val signature = listOf(
            member.userId, member.joinedAtMillis,
            member.todayCount, member.todayDateKey.take(16),
            member.weeklyCount, member.weeklyDateKey.take(16),
            member.lifetimeTotalCount,
            groupCreatedAtMillis, weekStart, weekEnd, today
        ).joinToString("|")
        synchronized(byDays) {
            byDays[rawDays]?.get(signature)?.let { return it }
        }
        val total = sumDaysInRange(
            cachedSanitizeGroupMemberDays(
                rawDays,
                member,
                today,
                minDateKey = groupDateKeyOfMillis(
                    maxOf(
                        groupCreatedAtMillis,
                        member.joinedAtMillis
                    )
                )
            ),
            weekStart, weekEnd
        )
        synchronized(byDays) {
            if (byDays.size >= 1_024) byDays.clear()
            byDays.getOrPut(rawDays) { mutableMapOf() }[signature] =
                total
        }
        return total
    }
}

/**
 * Round 15 Area B P3-4: re-rank a closed week against the
 * FRESH member rows at post time. The fetch above is slow;
 * ranking the stale snapshot posted removed members, stale
 * names and sanitize caps from superseded aggregates.
 * Removed members drop out, names/caps come from the fresh
 * rows, and the raw (unsanitized) days are re-sanitized
 * against them. Returns null when the fresh roster holds
 * a member whose days were never fetched (joined mid-run)
 * or a join date moved (the fetch-time join filter may
 * have cut days the fresh date allows) — the caller
 * retries for a fresh fetch instead of posting a ranking
 * it cannot prove. Pure for tests.
 */
fun top3FreshRanking(
    freshMembers: List<com.example.groups.GroupMemberProgress>,
    fetchedDays: Map<String, Pair<Long, Map<String, Long>>>,
    groupCreatedAtMillis: Long,
    weekStart: LocalDate,
    weekEnd: LocalDate,
    // Round 16 Area B P3-2: the createdAt the fetched days
    // were FILTERED by. The fresh value alone cannot
    // revalidate: days cut by an older (later) createdAt
    // are already gone from the fetch, so a createdAt that
    // moved earlier mid-run silently undercounted instead
    // of retrying. Any move = unprovable = null (retry).
    fetchedGroupCreatedAtMillis: Long = groupCreatedAtMillis,
    // Round 42 Area B N6: shared sanitize-once cache.
    totalCache: Top3WeekTotalCache? = null
): List<Triple<String, String, Long>>? {
    if (fetchedGroupCreatedAtMillis != groupCreatedAtMillis) {
        return null
    }
    val totals = mutableListOf<Triple<String, String, Long>>()
    // Round 38 Area B F5: members whose history was
    // never fetched (bounded fetch in a huge group)
    // are not automatically unprovable — sanitize
    // caps any closed-week total at the member's
    // lifetime aggregate, so an unfetched member
    // whose fresh lifetime bound cannot reach the
    // ranked list cannot change it. Anything else
    // stays null (retry with a fresh fetch).
    val unfetchedBounds = mutableListOf<Long>()
    for (member in freshMembers.distinctBy { it.userId }) {
        val fetched = fetchedDays[member.userId]
        if (fetched == null) {
            unfetchedBounds += top3MemberWeekUpperBound(
                member, weekEnd
            )
            continue
        }
        val (fetchedJoinedAt, rawDays) = fetched
        if (fetchedJoinedAt != member.joinedAtMillis) return null
        val weekTotal = totalCache?.total(
            member, rawDays, groupCreatedAtMillis,
            weekStart, weekEnd
        ) ?: sumDaysInRange(
            cachedSanitizeGroupMemberDays(
                rawDays,
                member,
                minDateKey = groupDateKeyOfMillis(
                    maxOf(
                        groupCreatedAtMillis,
                        member.joinedAtMillis
                    )
                )
            ),
            weekStart, weekEnd
        )
        totals += Triple(
            member.userId,
            member.displayName,
            weekTotal
        )
    }
    val ranked = rankClosedWeekTopThreeByMember(totals)
    val proven = unfetchedBounds.all { bound ->
        bound <= 0L ||
            (ranked.size == 3 && bound < ranked[2].third)
    }
    return if (proven) ranked else null
}

/**
 * Round 38 Area B F5: a member's closed-week total
 * can never exceed their lifetime aggregate
 * (sanitizeGroupMemberDays trims to it), and is 0
 * when they joined after the week ended. That bound
 * is what makes a bounded Top 3 fetch provable.
 */
fun top3MemberWeekUpperBound(
    member: com.example.groups.GroupMemberProgress,
    weekEnd: LocalDate
): Long {
    val joinedDate = member.joinedAtMillis.takeIf { it > 0L }
        ?.let {
            java.time.Instant.ofEpochMilli(it)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate()
        }
    if (joinedDate != null && joinedDate.isAfter(weekEnd)) {
        return 0L
    }
    return member.lifetimeTotalCount.coerceAtLeast(0L)
}

/** Round 38 Area B F5: hard bound on Top 3 history fetches. */
const val MAX_TOP3_MEMBER_FETCHES = 512
const val TOP3_FETCH_BATCH_SIZE = 64

/**
 * Round 38 Area B F5: fetch order for a bounded Top
 * 3 — self first (own ledger/doc merge), then the
 * highest lifetime bounds. Members with a zero
 * bound are proven zero for the week and never
 * fetched. The worker fetches in batches and stops
 * as soon as every unfired week is proven (see
 * [top3WeekRankingProven]); past
 * [MAX_TOP3_MEMBER_FETCHES] without proof it defers
 * unmarked instead of fetching a 10,000-member
 * roster or posting an unproven ranking.
 */
fun top3FetchOrder(
    members: List<com.example.groups.GroupMemberProgress>,
    currentUserId: String,
    latestWeekEnd: LocalDate
): List<com.example.groups.GroupMemberProgress> {
    // Round 42 Area B N6: bound + name keys
    // precomputed once per member (the upper-bound
    // selector recomputed the join date per
    // comparison).
    data class Ranked(
        val member: com.example.groups.GroupMemberProgress,
        val isSelf: Boolean,
        val bound: Long,
        val nameKey: String
    )
    return members.distinctBy { it.userId }
        .map { member ->
            Ranked(
                member,
                member.userId == currentUserId,
                top3MemberWeekUpperBound(member, latestWeekEnd),
                boundedNameForDisplay(member.displayName, "")
                    .lowercase(Locale.US)
            )
        }
        .filter { it.isSelf || it.bound > 0L }
        .sortedWith(
            compareByDescending<Ranked> { it.isSelf }
                .thenByDescending { it.bound }
                .thenBy { it.nameKey }
                .thenBy { it.member.userId }
        )
        .map { it.member }
}

/**
 * Round 38 Area B F5: is one week's ranking proven
 * from the fetched totals alone? Every unfetched
 * candidate's week total is at most
 * [nextUnfetchedBound]; proof needs that bound to
 * be zero, or strictly below the fetched third
 * place (an equal bound could tie-break in).
 */
fun top3WeekRankingProven(
    fetchedWeekTotals: List<Long>,
    nextUnfetchedBound: Long
): Boolean {
    if (nextUnfetchedBound <= 0L) return true
    val positives = fetchedWeekTotals
        .filter { it > 0L }
        .sortedDescending()
    return positives.size >= 3 &&
        positives[2] > nextUnfetchedBound
}

/**
 * Round 26 Area B (Top 3 final fence): is the ranking
 * computed before the fired-mark still EXACTLY what a
 * fresh roster proves at notify time? The Round 25
 * final fence re-judged only the VIEWER (membership /
 * type / deleted / pending) — a ranked member removed
 * or renamed, or a count moved by fresh aggregates
 * (sanitize caps), between ranking and notify still
 * posted the stale names/counts, and the week was
 * already marked fired so the correct Top 3 never
 * went out. Re-ranking from the fresh rows against
 * the fetched days must reproduce the ranked list
 * member-for-member (uid, sanitized name, count);
 * any difference — including an unfetched new member
 * or a moved join/createdAt (null re-rank) — is
 * doubt: the caller unmarks and a later run retries
 * with a fresh fetch. Pure for tests.
 */
fun top3FinalRankingStillCurrent(
    ranked: List<Triple<String, String, Long>>,
    freshMembers: List<com.example.groups.GroupMemberProgress>,
    fetchedDays: Map<String, Pair<Long, Map<String, Long>>>,
    groupCreatedAtMillis: Long,
    weekStart: LocalDate,
    weekEnd: LocalDate,
    fetchedGroupCreatedAtMillis: Long = groupCreatedAtMillis,
    totalCache: Top3WeekTotalCache? = null
): Boolean =
    top3FreshRanking(
        freshMembers = freshMembers,
        fetchedDays = fetchedDays,
        groupCreatedAtMillis = groupCreatedAtMillis,
        weekStart = weekStart,
        weekEnd = weekEnd,
        fetchedGroupCreatedAtMillis = fetchedGroupCreatedAtMillis,
        totalCache = totalCache
    ) == ranked

/**
 * Round 16 Area B P3-2: did the SELF ledger / explicit-
 * reduce snapshot move between the history fetch and the
 * post? The self days were merged from the fetch-time
 * ledger + reduce markers; a backfill or reduction of a
 * closed-week day landing mid-fetch made the ranking
 * stale while every other member revalidated fresh.
 * Only entries on/before [throughDateKey] (the last
 * closed week being ranked) count — today's taps move
 * the ledger constantly and must not retry-loop the
 * worker. Pure for tests.
 */
fun top3SelfSnapshotMoved(
    fetchedLedgerDays: Map<String, Long>,
    fetchedReduceDays: Map<String, Long>,
    freshLedgerDays: Map<String, Long>,
    freshReduceDays: Map<String, Long>,
    throughDateKey: String
): Boolean {
    fun relevant(days: Map<String, Long>): Map<String, Long> =
        days.filterKeys { it <= throughDateKey }
    return relevant(fetchedLedgerDays) != relevant(freshLedgerDays) ||
        relevant(fetchedReduceDays) != relevant(freshReduceDays)
}

/**
 * Exact owner-approved wording (proper English; only non-English is
 * مَاشَاءَ اللّٰهُ with airaab). Ranked entries are "1. Name (count)"
 * joined by spaces; counts are raw (no comma formatting).
 */
fun formatTopThreeMessage(topThree: List<Pair<String, Long>>): String {
    // P3-5 defense in depth: sanitize at format time too,
    // whatever path built the list.
    val ranked = topThree.mapIndexed { index, (name, count) ->
        "${index + 1}. ${GroupLogic.sanitizeNameForMessage(name, "Member")} ($count)"
    }.joinToString(" ")
    return "Top 3 readers of the week: $ranked — مَاشَاءَ اللّٰهُ, they read the most Durood Pak!"
}

// Round 3 Area C: fired keys are pruned — one key per
// user+group+week accumulated forever. Week keys are
// zero-padded ("2026-W50"), so a lexicographic compare drops
// everything older than the oldest week still checked.
// Round 31 Area A F3: the notification-id MAPPINGS are
// NOT pruned. An allocated id (0x60000000+counter) is
// not derivable from the hash fallback, so pruning a
// mapping older than the checked weeks orphaned a
// still-posted tray item: leave/remove/delete and
// pre-API-26 sign-out could no longer cancel a 4+
// week old item. A mapping is one small int per
// user+group+week (~52/year/group) — keeping them is
// the least-risk bound; the fired keys still prune.
// Round 42 Area B N4: prefs-scan bounds. A real
// fired/mapping key is prefix + uid(<=128) +
// groupId(<=128) + week(8) — well inside 512.
// Corrupt mega keys are length-judged before any
// substring/suffix scan, and every prefs.all walk
// is examined-bounded: entries past the bound are
// preserved untouched (prune/cancel defer), never
// erased by a whole-write. (prefs.all itself
// materializes the map — that copy is the API's;
// our scan/allocation after it is bounded.)
internal const val MAX_TOP3_PREF_KEY_CHARS = 512
internal const val MAX_TOP3_PREF_EXAMINED = 262_144

internal fun pruneTop3FiredKeys(context: Context, prefsName: String, keepFromWeekKey: String) {
    val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    val editor = prefs.edit()
    var changed = false
    var examined = 0
    for (key in prefs.all.keys) {
        if (++examined > MAX_TOP3_PREF_EXAMINED) break
        if (key.length > MAX_TOP3_PREF_KEY_CHARS ||
            !key.startsWith("group_top3_notified_")
        ) {
            continue
        }
        val weekKey = key.substringAfterLast('_')
        if (weekKey.length == 8 && weekKey < keepFromWeekKey) {
            editor.remove(key)
            changed = true
        }
    }
    if (changed) editor.commit()
}

class GroupWeeklyTop3Worker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        // Round 1 Area C: gate on Top 3's OWN channel (created
        // first), not the reminder channel — and return without
        // marking fired, so re-enabling the channel lets a later
        // run still post this week's Top 3.
        ensureNotificationChannel(context)
        if (!ReminderScheduler.areNotificationsAllowed(context, CHANNEL_ID)) {
            return Result.success()
        }
        val currentUser = Firebase.auth.currentUser ?: return Result.success()
        val actorUserId = currentUser.uid
        // Round 14 Area B P2-3: the captured account must
        // still be signed in (and not deleting) at every
        // judging step. The refresh + history fetches are
        // slow; an account switch mid-run used to post the
        // PREVIOUS account's Top 3 (and mark it fired)
        // under the new account's session.
        fun actorStillCurrent(): Boolean =
            Firebase.auth.currentUser?.uid == actorUserId &&
                !GroupRepository.deletionBlocked(context, actorUserId)
        if (!actorStillCurrent()) return Result.success()
        val today = LocalDate.now()
        // Round 3 Area C: check the last TWO closed weeks, older
        // first. Only the most recent was checked, so a phone off
        // (or notifications off) for a full week lost that week's
        // Top 3 forever once the next week closed.
        val closedWeeks = listOf(today.minusDays(14), today.minusDays(7))
            .map { GroupLogic.currentIsoWeekKey(it) }
            .distinct()
            .mapNotNull { key -> isoWeekRangeForKey(key)?.let { key to it } }
        if (closedWeeks.isEmpty()) return Result.success()
        pruneTop3FiredKeys(context, PREFS_NAME, closedWeeks.first().first)
        // Round 3 Area B P2-10: refresh BEFORE ranking. The local
        // registry can be stale (members removed elsewhere, stale
        // aggregates capping the history sums, unmirrored own days)
        // — ranking on it posted wrong Top 3s and read history docs
        // the rules deny. Only when some (group, week) is unfired.
        // Round 6 Area B P2 (Top3 discovery): ALWAYS refresh,
        // not only when a locally-known group is unfired. A
        // group joined on another device (or whose local copy
        // was dropped) was never discovered when every local
        // group had already fired, so its Top 3 never posted.
        // The worker runs every 6 hours; a failed/cache
        // refresh retries as before.
        run {
            val refreshOutcome = runCatching {
                GroupRepository.refreshGroupsFromServer(context, currentUser.uid)
            }
            refreshOutcome.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                Log.w(TAG, "Top 3 pre-rank refresh failed (${err.message})")
            }
            // Round 4 Area C (P2): a failed refresh must RETRY, not
            // rank on the stale registry. Ranking stale data posted
            // a wrong Top 3 and marked the week fired, so the
            // correct one never went out.
            // Round 4 Area B (P2): refreshGroupsFromServer returns
            // false for a failed OR cache-only query (no exception)
            // — that is not server-confirmed either, same retry.
            if (refreshOutcome.isFailure || refreshOutcome.getOrDefault(false) != true) {
                return Result.retry()
            }
        }
        if (!actorStillCurrent()) return Result.success()
        // Round 5 Area B P2: exclude groups with a pending
        // create/join/delete/leave/removal for this user —
        // ranking them read history docs the rules deny (join
        // not landed) or notified for a group on its way out,
        // and the permanent-denial path marked the week fired
        // so the real Top 3 never went out after the join
        // landed. Excluded groups are NOT marked fired; the
        // run retries so a landed join ranks promptly.
        val pendingExcludedIds = GroupRepository
            .top3ExcludedPendingGroupIds(context, currentUser.uid)
        // Round 8 Area B B3: dirty-only exclusion waits for
        // the periodic run (see top3ImmediateRetryExcludedGroupIds).
        val immediateRetryExcludedIds = GroupRepository
            .top3ImmediateRetryExcludedGroupIds(context, currentUser.uid)
        // Round 25: fresh per-user read, not the raw
        // registry (getAllGroups) — deleted-for-user /
        // other-account copies never enter ranking.
        val eligibleGroups = top3EligibleGroups(
            GroupRepository.getGroupsForUser(context, currentUser.uid),
            currentUser.uid
        ).filterNot { group ->
            // Round 6 P2: a group deleted for THIS user (the
            // registry copy may linger for another account)
            // never notifies them.
            GroupRepository.isGroupDeletedForUser(context, group.id, currentUser.uid)
        }
        val groups = eligibleGroups.filterNot { it.id in pendingExcludedIds }
        var anyRetry = eligibleGroups.any { group ->
            group.id in immediateRetryExcludedIds &&
                closedWeeks.any { (closedWeekKey, _) ->
                    !isFired(
                        context,
                        "group_top3_notified_${currentUser.uid}_${group.id}_$closedWeekKey"
                    )
                }
        }
        for (group in groups) {
            if (!actorStillCurrent()) return Result.success()
            // Round 7 Area B P2 (quota): both closed weeks
            // rank from ONE history fetch per member — the
            // old per-week loop re-read every member_history
            // doc twice per run.
            val unfiredWeeks = closedWeeks.filter { (closedWeekKey, _) ->
                !isFired(
                    context,
                    "group_top3_notified_${currentUser.uid}_${group.id}_$closedWeekKey"
                )
            }
            if (unfiredWeeks.isEmpty()) continue
            val outcome = runCatching {
                notifyTopThreeForGroup(
                    context, group, unfiredWeeks, currentUser.uid
                )
            }
            outcome.onFailure { err ->
                // P2-9: worker cancellation is not a retryable
                // partial failure — let it cancel the run.
                if (err is kotlinx.coroutines.CancellationException) throw err
                // Round 6 P2 + Round 7 P2 (denial/quota): a
                // permanent denial never marks fired, and
                // does NOT request an immediate WorkManager
                // retry either — exponential retry against a
                // denial burned quota every run; the 6-hour
                // periodic run is the bounded retry, inside
                // the two-closed-week window. Transient
                // failures still retry promptly.
                val permanent = (err as?
                    GroupRepository.MemberHistoryFetchException)?.permanent == true
                if (permanent) {
                    Log.w(TAG, "Group ${group.id} Top 3 denied — next periodic run retries")
                } else {
                    Log.w(TAG, "Group ${group.id} Top 3 deferred (${err.message})")
                    anyRetry = true
                }
            }
        }
        return if (anyRetry) Result.retry() else Result.success()
    }

    /**
     * Ranks every unfired closed week for [group] from ONE
     * history fetch per member (Round 7 quota). Throws on a
     * Firestore failure so the caller retries instead of
     * ranking on partial data.
     *
     * Round 7 Area B P2 (nobody): a nobody-read week is NOT
     * marked fired — another member's mirror may simply not
     * have landed yet, and marking it lost that week's
     * Top 3 forever. It stays unfired for the periodic runs
     * inside the two-week window (no immediate retry: the
     * re-read cost is bounded by the periodic cadence).
     */
    private suspend fun notifyTopThreeForGroup(
        context: Context,
        group: GroupItem,
        unfiredWeeks: List<Pair<String, Pair<LocalDate, LocalDate>>>,
        currentUserId: String
    ) {
        // userId -> (joinedAtMillis, raw filtered days).
        // Round 14 Area B P3-5: dedupe + bound parallelism
        // (was one sequential read per member; unbounded
        // parallel would burst quota on a large group).
        // Failure semantics unchanged: any fetch failure
        // throws and the caller retries / waits periodic.
        val fetchGate = Semaphore(8)
        // Round 16 P3-2: fetch-time self snapshot, re-read
        // and compared at post time (see top3SelfSnapshotMoved).
        val selfSnapshot =
            java.util.concurrent.atomic.AtomicReference<
                Pair<Map<String, Long>, Map<String, Long>>?
            >(null)
        // Round 38 Area B F5: bounded fetch. The old
        // loop fetched one history doc per member with
        // no member-count bound (rules allow 10,000).
        // Candidates fetch in lifetime-bound order in
        // batches; fetching stops once every unfired
        // week's ranking is PROVEN from the fetched
        // totals (unfetched bounds cannot reach third
        // place), and never exceeds
        // MAX_TOP3_MEMBER_FETCHES. Unproven at the cap
        // defers unmarked — the periodic run retries
        // inside the window — instead of posting an
        // unproven ranking. Normal groups fetch every
        // candidate exactly as before.
        val latestWeekEnd = unfiredWeeks.maxOf { it.second.second }
        val candidates = top3FetchOrder(
            group.members, currentUserId, latestWeekEnd
        )
        val memberById = group.members.distinctBy { it.userId }
            .associateBy { it.userId }
        val fetchedDays =
            LinkedHashMap<String, Pair<Long, Map<String, Long>>>()
        suspend fun fetchOne(
            member: com.example.groups.GroupMemberProgress
        ): Pair<String, Pair<Long, Map<String, Long>>> =
            fetchGate.withPermit {
                val days = if (member.userId == currentUserId) {
                    // P3 doc fallback: after sign-out / on a
                    // second device the local ledger is empty
                    // and the member's own days live only in
                    // their member_history doc — merge both
                    // (max per day) like the group screens do.
                    // P2-16: a failed self-doc fetch RETRIES
                    // the whole run (getOrThrow, like other
                    // members) — ranking on the ledger alone
                    // posts a partial Top 3 and marks the
                    // week fired.
                    val ledgerDays = GroupRepository
                        .readGroupDailyLedgerForGroup(
                            context, group.id, currentUserId
                        )
                    val reduceDays = GroupRepository
                        .readPendingHistoryReduceDays(
                            context, group.id, currentUserId
                        )
                    selfSnapshot.set(ledgerDays to reduceDays)
                    // Round 5 Area B P2: server-confirmed
                    // only — a cache hit ranked stale days
                    // and marked the week fired.
                    val docDays = GroupRepository
                        .fetchMemberHistory(
                            context, group.id, currentUserId,
                            requireServerConfirmed = true
                        )
                        .getOrThrow().days
                    filterDaysFromGroupAndJoin(
                        // Round 15 P2-4: max per day
                        // (stale ledger undercounted
                        // the ranking); explicit-reduce
                        // markers excepted.
                        mergeSelfGroupDays(
                            ledgerDays, docDays, reduceDays
                        ),
                        group.createdAtMillis,
                        member.joinedAtMillis
                    )
                } else {
                    // A missing doc is SUCCESS with empty
                    // days (the empty-success contract), so
                    // that member is 0. A real failure
                    // throws (getOrThrow) and the caller
                    // retries.
                    val doc = GroupRepository.fetchMemberHistory(
                        context, group.id, member.userId,
                        requireServerConfirmed = true
                    ).getOrThrow()
                    filterDaysFromGroupAndJoin(
                        doc.days, group.createdAtMillis,
                        member.joinedAtMillis
                    )
                }
                // Round 15 P3-4: RAW days + the join
                // date they were filtered by; the
                // ranking re-sanitizes against the
                // fresh rows at post time.
                member.userId to (member.joinedAtMillis to days)
            }
        // Round 42 Area B N6: one totals cache for
        // batch proof + fresh ranking + final fence.
        val totalCache = Top3WeekTotalCache()
        var candidateIndex = 0
        var proven = candidates.isEmpty()
        while (!proven && candidateIndex < candidates.size &&
            fetchedDays.size < MAX_TOP3_MEMBER_FETCHES
        ) {
            val batchEnd = minOf(
                candidateIndex + TOP3_FETCH_BATCH_SIZE,
                candidates.size,
                candidateIndex +
                    (MAX_TOP3_MEMBER_FETCHES - fetchedDays.size)
            )
            val batch = candidates.subList(candidateIndex, batchEnd)
            val results = coroutineScope {
                batch.map { member -> async { fetchOne(member) } }
                    .awaitAll()
            }
            for ((uid, fetched) in results) {
                fetchedDays[uid] = fetched
            }
            candidateIndex = batchEnd
            val nextBound = candidates
                .getOrNull(candidateIndex)
                ?.let {
                    top3MemberWeekUpperBound(it, latestWeekEnd)
                } ?: 0L
            proven = unfiredWeeks.all { (_, weekRange) ->
                // Round 42 Area B N6: cached totals —
                // only this batch's new docs sanitize;
                // earlier batches are not re-walked.
                val totals = fetchedDays.entries.map { (uid, fetched) ->
                    val member = memberById[uid]
                    if (member == null) {
                        0L
                    } else {
                        totalCache.total(
                            member, fetched.second,
                            group.createdAtMillis,
                            weekRange.first, weekRange.second
                        )
                    }
                }
                top3WeekRankingProven(totals, nextBound)
            }
        }
        if (!proven) {
            Log.w(
                TAG,
                "Group ${group.id} Top 3 deferred: ranking " +
                    "unproven within $MAX_TOP3_MEMBER_FETCHES fetches"
            )
            return
        }
        val memberDays = fetchedDays.entries
            .map { it.key to it.value }
        for ((closedWeekKey, weekRange) in unfiredWeeks) {
            val (weekStart, weekEnd) = weekRange
            // P3: fired key is PER USER — two accounts on one phone
            // each get their own Top 3 (the old key let the first
            // account's notification suppress the second's).
            val firedKey =
                "group_top3_notified_${currentUserId}_${group.id}_$closedWeekKey"
            if (isFired(context, firedKey)) continue
            // Round 3 Area C: mark fired BEFORE posting, idempotently
            // (same key, same notification id per group). Marking
            // after left a crash window — post landed, process died
            // before the mark, next run posted the same Top 3 again.
            // A KNOWN post failure (channel off / permission revoked)
            // unmarks, so a later run can still post it; only an
            // actual crash between mark and post can lose the week,
            // which is the accepted trade against duplicates.
            // Round 14 P2-3: recheck uid + deletion + fresh
            // membership right before mark/post — the fetches
            // above are slow and the account/group may have
            // changed underneath them. Unmarked on any doubt.
            if (Firebase.auth.currentUser?.uid != currentUserId ||
                GroupRepository.deletionBlocked(context, currentUserId)
            ) {
                return
            }
            // Round 25: fresh getGroupsForUser judge
            // (membership + MAIN_DUROOD type + deleted +
            // pending), not raw getGroupById with no type
            // check. Doubt returns unmarked.
            val freshGroup = top3FreshPostGroup(
                groupsForUser = GroupRepository
                    .getGroupsForUser(context, currentUserId),
                groupId = group.id,
                currentUserId = currentUserId,
                pendingExcludedIds = GroupRepository
                    .top3ExcludedPendingGroupIds(context, currentUserId),
                deletedForUser = GroupRepository
                    .isGroupDeletedForUser(context, group.id, currentUserId)
            ) ?: return
            // Round 15 P3-4: ranking revalidated against the
            // fresh roster/rows (see top3FreshRanking). A
            // roster the fetch cannot prove throws for a
            // retry with fresh data; nobody-read stays
            // unmarked, as before.
            // Round 16 P3-2: self ledger/reduce re-read at
            // post time — a moved snapshot retries with a
            // fresh fetch instead of posting a ranking the
            // fetch-time merge no longer proves.
            val fetchedSelf = selfSnapshot.get()
            if (fetchedSelf != null && top3SelfSnapshotMoved(
                    fetchedLedgerDays = fetchedSelf.first,
                    fetchedReduceDays = fetchedSelf.second,
                    freshLedgerDays = GroupRepository
                        .readGroupDailyLedgerForGroup(
                            context, group.id, currentUserId
                        ),
                    freshReduceDays = GroupRepository
                        .readPendingHistoryReduceDays(
                            context, group.id, currentUserId
                        ),
                    throughDateKey = unfiredWeeks.maxOf { it.second.second }
                        .toString()
                )
            ) {
                throw IllegalStateException(
                    "Top 3 self ledger changed during fetch for ${group.id}"
                )
            }
            val topThree = top3FreshRanking(
                freshMembers = freshGroup.members,
                fetchedDays = memberDays.toMap(),
                groupCreatedAtMillis = freshGroup.createdAtMillis,
                weekStart = weekStart,
                weekEnd = weekEnd,
                fetchedGroupCreatedAtMillis = group.createdAtMillis,
                totalCache = totalCache
            ) ?: throw IllegalStateException(
                "Top 3 roster changed during fetch for ${group.id}"
            )
            if (topThree.isEmpty()) {
                continue
            }
            // Round 14 P3-9: a failed mark commit must not
            // post — the next run would post the same Top 3
            // again. Throwing retries the run transiently.
            if (!markFired(context, firedKey)) {
                throw IllegalStateException(
                    "Top 3 fired-mark commit failed for ${group.id}"
                )
            }
            // Round 15 P3-4: ANY exception between mark and
            // post unmarks and rethrows for retry. The old
            // code caught only SecurityException inside
            // postNotification — a builder/PendingIntent/id
            // failure propagated with the week already marked
            // fired, so the Top 3 was lost forever despite
            // the retry.
            val posted = try {
                postNotification(
                    context, freshGroup, closedWeekKey, currentUserId,
                    formatTopThreeMessage(
                        topThree.map { (_, name, count) -> name to count }
                    )
                ) { finalGroup ->
                    // Round 26 Area B: judged on the
                    // freshest group at the notify
                    // moment — ranked members removed /
                    // renamed, counts moved by fresh
                    // aggregates, or the self ledger
                    // moved since ranking all unmark
                    // for a fresh-fetch retry instead of
                    // posting stale names/counts.
                    val selfMoved = fetchedSelf != null &&
                        top3SelfSnapshotMoved(
                            fetchedLedgerDays = fetchedSelf.first,
                            fetchedReduceDays = fetchedSelf.second,
                            freshLedgerDays = GroupRepository
                                .readGroupDailyLedgerForGroup(
                                    context, group.id, currentUserId
                                ),
                            freshReduceDays = GroupRepository
                                .readPendingHistoryReduceDays(
                                    context, group.id, currentUserId
                                ),
                            throughDateKey = weekEnd.toString()
                        )
                    !selfMoved && top3FinalRankingStillCurrent(
                        ranked = topThree,
                        freshMembers = finalGroup.members,
                        fetchedDays = memberDays.toMap(),
                        groupCreatedAtMillis =
                            finalGroup.createdAtMillis,
                        weekStart = weekStart,
                        weekEnd = weekEnd,
                        fetchedGroupCreatedAtMillis =
                            group.createdAtMillis,
                        totalCache = totalCache
                    )
                }
            } catch (err: Exception) {
                unmarkFired(context, firedKey)
                throw err
            }
            if (!posted) unmarkFired(context, firedKey)
        }
    }

    private fun postNotification(
        context: Context,
        group: GroupItem,
        closedWeekKey: String,
        currentUserId: String,
        message: String,
        // Round 26 Area B: revalidates the ranked list
        // against the freshest group at the notify
        // moment (see top3FinalRankingStillCurrent).
        finalRankingStillCurrent: (GroupItem) -> Boolean
    ): Boolean {
        val appContext = context.applicationContext
        // Round 2 Area C: recheck the channel AT POST TIME. The
        // doWork gate ran before the (slow) member-history fetches;
        // disabling the channel / revoking permission in between
        // still posted — and marked the week fired. Returning false
        // leaves it unfired for a later run.
        if (!canPostTop3(appContext)) return false
        // Round 14 P2-3: last-moment uid/deletion recheck.
        if (Firebase.auth.currentUser?.uid != currentUserId ||
            GroupRepository.deletionBlocked(appContext, currentUserId)
        ) {
            return false
        }
        // Round 25 Area B P3: mark/post removal gap —
        // the week is already marked fired when this
        // runs, and the old post rechecked only uid/
        // deletion/channel, so a removal / leave /
        // delete / pending-out / type change landing
        // between mark and post still notified (with the
        // captured group name). Re-judge from a fresh
        // getGroupsForUser read here, and again as the
        // last step before notify below; any doubt
        // returns false and the caller UNMARKS, so a
        // later run retries instead of the week being
        // lost or wrongly posted.
        fun freshPostGroup(): GroupItem? =
            if (Firebase.auth.currentUser?.uid != currentUserId ||
                GroupRepository.deletionBlocked(appContext, currentUserId)
            ) {
                null
            } else {
                top3FreshPostGroup(
                    groupsForUser = GroupRepository
                        .getGroupsForUser(appContext, currentUserId),
                    groupId = group.id,
                    currentUserId = currentUserId,
                    pendingExcludedIds = GroupRepository
                        .top3ExcludedPendingGroupIds(
                            appContext, currentUserId
                        ),
                    deletedForUser = GroupRepository
                        .isGroupDeletedForUser(
                            appContext, group.id, currentUserId
                        )
                )
            }
        val freshGroup = freshPostGroup() ?: return false
        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_REQUEST_CODE,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_one_crore)
            // P3-5: the group name is owner-controlled —
            // same one-line sanitize for the title.
            .setContentTitle(
                GroupLogic.sanitizeNameForMessage(
                    // Fresh name, never the captured copy.
                    freshGroup.name, "1 Crore Group"
                )
            )
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        // Round 25: final fence immediately before
        // notify — doubt unmarks via the false return.
        // Round 26 Area B: the fence also revalidates
        // the RANKED members (fresh roster names /
        // counts) and the group title name — viewer-only
        // revalidation posted removed/renamed ranked
        // members under a stale title. Any doubt returns
        // false and the caller unmarks for retry.
        val finalGroup = freshPostGroup() ?: return false
        if (GroupLogic.sanitizeNameForMessage(
                finalGroup.name, "1 Crore Group"
            ) != GroupLogic.sanitizeNameForMessage(
                freshGroup.name, "1 Crore Group"
            )
        ) {
            return false
        }
        if (!finalRankingStillCurrent(finalGroup)) return false
        if (!canPostTop3(appContext)) return false
        return try {
            NotificationManagerCompat.from(appContext).notify(
                top3NotificationIdFor(context, group.id, closedWeekKey, currentUserId), notification
            )
            true
        } catch (_: SecurityException) {
            // Permission revoked between the check and the post — not
            // fired; a later run can still post it.
            false
        }
    }

    // Round 34 Area B F1: a corrupt-typed fired flag
    // reads recovered-or-not-fired (raw preserved
    // aside), never crashes the worker; not-fired
    // re-posts once, the existing doubt direction.
    private fun isFired(context: Context, key: String): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetBooleanPreserving(key, false)

    private fun markFired(context: Context, key: String): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(key, true).commit()

    private fun unmarkFired(context: Context, key: String) {
        val committed = context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(key).commit()
        if (!committed) {
            Log.w(TAG, "Top 3 unmark commit failed for $key")
        }
    }


    companion object {
        private const val TAG = "GroupWeeklyTop3Worker"
        const val CHANNEL_ID = "one_crore_group_weekly_top3"
        private const val UNIQUE_PERIODIC_TOP3_WORK = "one_crore_group_weekly_top3"
        private const val PREFS_NAME = "one_crore_group_top3_prefs"
        private const val NOTIFICATION_REQUEST_CODE = 0

        // Round 4 Area C (P2): one notification per group PER WEEK
        // (and per account). The old per-group id meant the two
        // closed weeks checked in one run replaced each other in
        // the tray — the older week's Top 3 was marked fired but
        // never actually seen.
        internal fun top3NotificationId(
            groupId: String,
            closedWeekKey: String,
            userId: String
        ): Int {
            // Round 14 P3-9: widened derivation (SHA-256
            // first word) instead of the 32-bit String
            // hashCode, whose collisions replaced another
            // group/week/account's tray notification.
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(
                    "group_top3_${userId}_${groupId}_$closedWeekKey"
                        .toByteArray(Charsets.UTF_8)
                )
            return ((digest[0].toInt() and 0xFF) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)
        }

        private val notificationIdLock = Any()

        // Round 35 Area B F5: allocated ids live in
        // (TOP3_ID_BASE, Int.MAX_VALUE]; the offset is
        // bounded so a corrupt counter at Int.MAX_VALUE
        // can never overflow the next id negative.
        internal const val TOP3_ID_BASE = 0x60000000
        internal const val TOP3_MAX_OFFSET =
            Int.MAX_VALUE - TOP3_ID_BASE

        /**
         * A mapping value recovered from its raw form.
         * Round 36 Area B F4: recover through the SAME
         * lossless path safeGetIntPreserving uses —
         * integral Float/Double included. The old
         * Int/Long/String-only recovery left a
         * Float-mapped live id invisible to the
         * collision scan (re-allocatable to another
         * group/week) and to both cancel paths, while
         * safeGetIntPreserving honoured it as live.
         * Non-integral Float/Double (1.9) recovers as
         * null, never truncated into an invented id.
         */
        internal fun recoveredTop3MappingId(raw: Any?): Int? =
            when (raw) {
                is Number -> raw.toLongLosslessOrNull()
                    ?.takeIf {
                        it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
                    }?.toInt()
                // Round 42 Area B N4: length before
                // trim/parse — a mega string mapping
                // recovers as null, never scanned.
                is String -> boundedTrimmedOrNull(raw, 32)
                    ?.toIntOrNull()
                else -> null
            }

        /**
         * Round 35 Area B F5: an existing mapping is
         * only honoured inside the allocated range and
         * not colliding with another live mapping — a
         * corrupt-but-recovered negative/duplicate id
         * returned as-is replaced another tray item.
         */
        internal fun isValidTop3AllocatedId(
            id: Int,
            otherIds: Collection<Int>
        ): Boolean =
            id > TOP3_ID_BASE && id !in otherIds

        /**
         * Round 37 Area B F3: may a recovered mapping id
         * be cancelled? Allocated ids always live above
         * TOP3_ID_BASE, so anything at or below it is a
         * corrupt mapping — cancelling it retracted
         * OTHER notifications (2001/2002 reminders, the
         * 7001 update item) on sign-out / leave. A
         * hash-fallback post is still covered: the
         * sign-out sweep cancels by Top 3 channel
         * (API 26+) and the per-group cancel derives the
         * exact hash ids. Pure for tests.
         */
        internal fun isCancellableTop3MappingId(
            id: Int?
        ): Boolean = id != null && id > TOP3_ID_BASE

        /**
         * Round 35 Area B F5: next offset, bounded.
         * Normally max(counter, highest live) + 1; a
         * corrupt counter at/over the ceiling wraps to
         * the smallest unused positive offset instead
         * of overflowing negative. Never returns an
         * offset a live mapping holds. Pure for tests.
         */
        internal fun nextTop3NotificationOffset(
            counter: Int,
            liveOffsets: Set<Int>
        ): Int {
            val candidate = maxOf(
                counter.toLong(),
                (liveOffsets.maxOrNull() ?: 0).toLong()
            ) + 1L
            if (candidate in 1L..TOP3_MAX_OFFSET.toLong()) {
                return candidate.toInt()
            }
            var offset = 1
            while (offset in liveOffsets) offset++
            return offset
        }

        /**
         * Round 14 P3-9: STABLE persisted id mapping per
         * user+group+week — allocated once from a counter
         * (never reused for a different notification;
         * Round 31 Area A F3: mappings are NOT pruned
         * with the fired keys — an allocated id is not
         * hash-derivable, so pruning orphaned old tray
         * items), so no hash collision can replace
         * another Top 3 in the tray. Falls back to the
         * widened hash when the mapping commit fails.
         */
        internal fun top3NotificationIdFor(
            context: Context,
            groupId: String,
            closedWeekKey: String,
            userId: String
        ): Int = synchronized(notificationIdLock) {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val key =
                "group_top3_notification_id_${userId}_${groupId}_$closedWeekKey"
            // Round 34 Area B F1: corrupt-typed mapping /
            // counter read recovered-or-absent (raw
            // preserved aside), never crash. A counter
            // that read as 0 would re-allocate ids other
            // mappings already hold and replace their
            // tray items, so allocation floors at the
            // highest offset any live mapping holds.
            // Round 35 Area B F5: the existing mapping
            // is validated (allocated range, no collision
            // with another live mapping — corrupt-typed
            // mappings count via their recovered form)
            // and the counter is bounded/wrapped, so a
            // corrupt counter at Int.MAX_VALUE or a
            // negative/duplicate mapping can never hand
            // out a negative or another item's id.
            // Round 42 Area B N4: examined-bounded,
            // key-prefix + length judged before the
            // corrupt-suffix scan / id recovery. If
            // the scan cannot complete, allocation
            // could collide with an unseen mapping —
            // fall back to the hash id (the existing
            // commit-failure fallback) instead of
            // allocating or honouring blind.
            val otherIds = mutableListOf<Int>()
            var examined = 0
            var scanComplete = true
            for ((k, v) in prefs.all.entries) {
                if (++examined > MAX_TOP3_PREF_EXAMINED) {
                    scanComplete = false
                    break
                }
                if (k.length > MAX_TOP3_PREF_KEY_CHARS ||
                    !k.startsWith("group_top3_notification_id_") ||
                    k == key ||
                    // Preserved corrupt copies of a
                    // mapping are not live mappings.
                    CORRUPT_RAW_SUFFIX in k
                ) {
                    continue
                }
                recoveredTop3MappingId(v)?.let { otherIds += it }
            }
            if (!scanComplete) {
                return@synchronized top3NotificationId(
                    groupId, closedWeekKey, userId
                )
            }
            val existingRaw = prefs.rawPrefValue(key)
            val existing = prefs.safeGetIntPreserving(key, 0)
            if (isValidTop3AllocatedId(existing, otherIds)) {
                if (existingRaw !is Int) {
                    // Heal a recovered mapping to the Int
                    // form the cancel paths read.
                    prefs.edit().putInt(key, existing).commit()
                }
                return@synchronized existing
            }
            if (existingRaw != null) {
                prefs.preserveCorruptRaw(key, existingRaw)
            }
            val counterKey = "group_top3_notification_counter"
            val counter = prefs.safeGetIntPreserving(counterKey, 0)
            val liveOffsets = otherIds
                .filter { it > TOP3_ID_BASE }
                .map { it - TOP3_ID_BASE }
                .toSet()
            val next = nextTop3NotificationOffset(
                counter, liveOffsets
            )
            val allocated = TOP3_ID_BASE + next
            val committed = prefs.edit()
                .putInt(key, allocated)
                .putInt(counterKey, next)
                .commit()
            if (committed) {
                allocated
            } else {
                top3NotificationId(groupId, closedWeekKey, userId)
            }
        }

        // Round 2 Area C: the post-time channel check (see
        // postNotification) — own channel, rechecked right before
        // posting, not only at the start of the run.
        internal fun canPostTop3(context: Context): Boolean {
            ensureNotificationChannel(context)
            return ReminderScheduler.areNotificationsAllowed(context, CHANNEL_ID)
        }

        /**
         * Round 30 Area A F1 (P2): retract posted Top 3
         * tray items. The title is the group name and
         * the body the ranked names + counts, but
         * nothing ever cancelled them — sign-out /
         * account deletion left the previous account's
         * group readers in the tray for whoever used
         * the phone next (the announcement tray's old
         * hole, Round 29 Area C). Identity is the Top 3
         * channel (API 26+, which also catches a
         * hash-fallback id whose persisted mapping
         * commit failed) plus every persisted
         * per-uid/group/week id mapping — the mappings
         * are the only identity pre-API-26, where
         * notifications carry no channel. Fired keys
         * and mappings stay: a re-sign-in must not
         * repost the week, and the mappings are what a
         * later per-group cancel reads. Other
         * notifications (reminders, announcements) are
         * untouched.
         */
        fun cancelAllTrayNotifications(context: Context) {
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext
                    .getSystemService(Context.NOTIFICATION_SERVICE)
                    as? NotificationManager ?: return
                for (active in nm.activeNotifications) {
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.O &&
                        active.notification.channelId == CHANNEL_ID
                    ) {
                        nm.cancel(active.tag, active.id)
                    }
                }
                val prefs = appContext.getSharedPreferences(
                    PREFS_NAME, Context.MODE_PRIVATE
                )
                var examined = 0
                for ((key, value) in prefs.all) {
                    // Round 42 Area B N4: examined cap +
                    // key length before prefix/suffix
                    // scans; past the bound the channel
                    // sweep above already covered API
                    // 26+, and mappings stay preserved.
                    if (++examined > MAX_TOP3_PREF_EXAMINED) break
                    // Round 36 Area B F4: cancel the
                    // RECOVERED id (String/Long/Float
                    // mappings included) — value-is-Int
                    // only left a corrupt-typed mapping's
                    // tray item up after sign-out.
                    // Preserved corrupt copies are not
                    // live mappings (their id may have
                    // been reallocated), so they never
                    // cancel here.
                    if (key.length > MAX_TOP3_PREF_KEY_CHARS ||
                        !key.startsWith(
                            "group_top3_notification_id_"
                        ) || CORRUPT_RAW_SUFFIX in key
                    ) {
                        continue
                    }
                    val id = recoveredTop3MappingId(value)
                    // Round 37 Area B F3: allocated range
                    // only — a corrupt out-of-range mapping
                    // must never cancel another tray item.
                    if (isCancellableTop3MappingId(id)) {
                        nm.cancel(id!!)
                    }
                }
            }
        }

        /**
         * Round 30 Area A F1 (P2): retract one group's
         * posted Top 3 items when this user leaves /
         * is removed from / deletes it — the ranked
         * names of a group they are no longer in must
         * not stay in the tray. Cancels the persisted
         * id mappings for this user+group (every week
         * still mapped) and, for a hash-fallback post
         * whose mapping commit failed, the derived ids
         * for the recent closed weeks. Another
         * account's items for the same group and this
         * user's other groups are untouched.
         */
        fun cancelTrayNotificationsForGroup(
            context: Context,
            groupId: String,
            userId: String
        ) {
            // Round 42 Area B N4: length before blank.
            if (groupId.length > 128 || userId.length > 128 ||
                groupId.isBlank() || userId.isBlank()
            ) {
                return
            }
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext
                    .getSystemService(Context.NOTIFICATION_SERVICE)
                    as? NotificationManager ?: return
                val prefix =
                    "group_top3_notification_id_${userId}_${groupId}_"
                val prefs = appContext.getSharedPreferences(
                    PREFS_NAME, Context.MODE_PRIVATE
                )
                var examined = 0
                for ((key, value) in prefs.all) {
                    if (++examined > MAX_TOP3_PREF_EXAMINED) break
                    // Round 36 Area B F4: recovered id,
                    // preserved copies excluded — see
                    // cancelAllTrayNotifications.
                    // Round 42 Area B N4: key length
                    // judged before prefix/suffix scans.
                    if (key.length > MAX_TOP3_PREF_KEY_CHARS ||
                        !key.startsWith(prefix) ||
                        CORRUPT_RAW_SUFFIX in key
                    ) {
                        continue
                    }
                    val id = recoveredTop3MappingId(value)
                    // Round 37 Area B F3: allocated range
                    // only (see cancelAllTrayNotifications).
                    if (isCancellableTop3MappingId(id)) {
                        nm.cancel(id!!)
                    }
                }
                // Round 32 Area A F9: derive hash ids
                // for a full year of weeks, not just the
                // last four — a hash-fallback post older
                // than four weeks survived leave / remove
                // / delete. 52 SHA-256 derivations are
                // cheap; cancelling an id that was never
                // posted is a no-op.
                val today = LocalDate.now()
                for (weeksAgo in 0L..51L) {
                    val weekKey = GroupLogic.currentIsoWeekKey(
                        today.minusDays(weeksAgo * 7L)
                    )
                    nm.cancel(
                        top3NotificationId(groupId, weekKey, userId)
                    )
                }
            }
        }

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.group_top3_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = context.getString(R.string.group_top3_channel_desc)
                }
                manager.createNotificationChannel(channel)
            }
        }

        // 6-hour periodic check (same pattern as SyncWorker.enqueuePeriodicSync).
        // KEEP makes repeat calls a no-op; called once at app start.
        fun enqueuePeriodic(context: Context) {
            val appContext = context.applicationContext
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<GroupWeeklyTop3Worker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniquePeriodicWork(
                        UNIQUE_PERIODIC_TOP3_WORK,
                        ExistingPeriodicWorkPolicy.KEEP,
                        request
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
