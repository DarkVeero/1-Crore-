package com.example.groups

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.MAX_PADDED_ID_CHARS
import com.example.MAX_PADDED_NAME_CHARS
import com.example.R
import com.example.boundedCleanedNameOrNull
import com.example.boundedIsBlank
import com.example.boundedNameForDisplay
import com.example.boundedNonBlankOrNull
import com.example.boundedTrimmedOrNull
import com.example.removeCorruptRaw
import com.example.preserveCorruptRaw
import com.example.rawPrefValue
import com.example.safeGetLongPreserving
import com.example.safeGetStringPreserving
import com.example.safeGetStringSetPreserving
import com.example.data.DuroodRepository
import com.example.qa.truncateSurrogateSafe
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.UUID

object GroupCelebrationStore {
    private const val PREFS_NAME = "one_crore_group_celebration_prefs"

    private fun seenKey(userId: String): String {
        val safe = userId.trim().ifBlank { "default" }
        return "seen_celebrations_$safe"
    }

    fun getSeenIds(context: Context, userId: String): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 7 Area B P2: entries are "id|seenAtMillis"
        // (legacy plain ids parse as themselves, stamp 0).
        // Round 39 Area B N5: prune on READ too — a
        // corrupt oversized set was mapped whole on
        // every evaluation (and markSeen early-returned
        // without pruning when the id was already in
        // it), so it never shrank. Oversized reads
        // prune to the cap and write back once.
        val stored = prefs.safeGetStringSetPreserving(seenKey(userId))
        val bounded = if (stored.size > MAX_SEEN_CELEBRATION_IDS) {
            pruneSeenIds(stored, keepId = "").also { pruned ->
                prefs.edit()
                    .putStringSet(seenKey(userId), pruned)
                    .commit()
            }
        } else {
            stored
        }
        return bounded
            .filter { it.length <= MAX_SEEN_ENTRY_CHARS }
            .mapTo(mutableSetOf()) { seenIdOf(it) }
    }

    // Round 39 Area B N5: a real celebration id is
    // short; a mega entry is corrupt bulk.
    internal const val MAX_SEEN_ENTRY_CHARS = 512

    internal fun seenIdOf(entry: String): String =
        entry.substringBeforeLast('|').ifBlank { entry }

    internal fun seenStampOf(entry: String): Long =
        entry.substringAfterLast('|', "").toLongOrNull() ?: 0L

    // Round 6 Area B P3: seen ids are capped — one id per
    // group per week accumulated forever in prefs. The cap is
    // far above any real backlog (5 groups x ~2 notices/week
    // x years); pruning drops arbitrary old ids, whose notices
    // are long past and will not recompute as unseen (their
    // week snapshot has advanced).
    internal const val MAX_SEEN_CELEBRATION_IDS = 500

    internal fun pruneSeenIds(
        ids: Set<String>,
        keepId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Set<String> {
        // Round 39 Area B N5: mega/corrupt entries drop
        // in the prune; a blank/absent keepId (read-path
        // prune) keeps nothing extra.
        val sane = ids.filterTo(mutableSetOf()) {
            it.length <= MAX_SEEN_ENTRY_CHARS &&
                seenIdOf(it).isNotBlank()
        }
        if (sane.size <= MAX_SEEN_CELEBRATION_IDS) return sane
        // Round 7 Area B P2: prune the OLDEST by seen stamp —
        // the old arbitrary set-order take could drop last
        // week's id (re-firing its notice) and keep ancient
        // ones. Legacy unstamped entries are oldest.
        // Round 38 Area B F4: a FUTURE stamp (clock skew /
        // tampered prefs) sorted newest forever, crowding
        // the cap and evicting genuinely recent ids (their
        // notices re-fired). Future stamps clamp to now —
        // in the ordering AND in the entry written back,
        // so the next prune judges the clamped stamp.
        // Duplicate ids collapse to their newest entry.
        fun clampedEntry(entry: String): Pair<String, Long> {
            val id = seenIdOf(entry)
            val stamp = seenStampOf(entry)
            return if (stamp > nowMillis) {
                "$id|$nowMillis" to nowMillis
            } else {
                entry to stamp
            }
        }
        val newestById = LinkedHashMap<String, Pair<String, Long>>()
        for (entry in sane) {
            val id = seenIdOf(entry)
            val clamped = clampedEntry(entry)
            val existing = newestById[id]
            if (existing == null || clamped.second > existing.second) {
                newestById[id] = clamped
            }
        }
        val keepEntry = newestById[keepId]?.first
        val kept = newestById.entries
            .filter { it.key != keepId }
            .sortedByDescending { it.value.second }
            .take(
                if (keepEntry != null) {
                    MAX_SEEN_CELEBRATION_IDS - 1
                } else {
                    MAX_SEEN_CELEBRATION_IDS
                }
            )
            .mapTo(mutableSetOf()) { it.value.first }
        if (keepEntry != null) kept.add(keepEntry)
        return kept
    }

    fun markSeen(context: Context, userId: String, celebrationId: String) {
        if (celebrationId.isBlank() ||
            celebrationId.length > MAX_SEEN_ENTRY_CHARS
        ) {
            return
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.safeGetStringSetPreserving(seenKey(userId))
        // Round 20 Area B P3: already seen — no commit. The
        // old path re-stamped and commit()ed on every call.
        // Round 39 Area B N5: unless the set is oversized
        // — the early return left a corrupt mega-set
        // unpruned forever; prune it on this touch.
        if (existing.any {
                it.length <= MAX_SEEN_ENTRY_CHARS &&
                    seenIdOf(it) == celebrationId
            }
        ) {
            if (existing.size > MAX_SEEN_CELEBRATION_IDS) {
                prefs.edit().putStringSet(
                    seenKey(userId),
                    pruneSeenIds(existing, celebrationId)
                ).commit()
            }
            return
        }
        val updated = existing
            .filterNot { seenIdOf(it) == celebrationId }.toMutableSet()
        updated.add("$celebrationId|${System.currentTimeMillis()}")
        // Round 19 Area B P3-4: commit(), not apply() — a
        // process death in the apply window re-fired the
        // celebration the user had already seen.
        prefs.edit().putStringSet(
            seenKey(userId), pruneSeenIds(updated, celebrationId)
        ).commit()
    }

    fun getNextUnseenCelebration(
        context: Context,
        userId: String,
        groups: List<GroupItem>,
        today: LocalDate = LocalDate.now(),
        nowMillis: Long = System.currentTimeMillis(),
        // Round 3 Area B P3-15: only a SERVER-CONFIRMED look may
        // stamp the snapshot fresh. This runs on every registry
        // write (taps, optimistic ops, offline reloads) — stamping
        // lastSeen=now on those made a stale total look weekend-
        // fresh and fired a false MISSED.
        // Round 4 Area B P2: freshness is PER GROUP and stamped at
        // the CONFIRMATION time, not evaluation time. The old
        // single Boolean (derived from a global lastGroupReadError)
        // stamped EVERY group fresh when one group refreshed, and
        // stamped it "now" even when the confirmation was days old.
        // [serverConfirmedAtByGroup] carries groupId -> millis of
        // the last server-confirmed read of THAT group for this
        // user; groups absent from it are unconfirmed. [dataFresh]
        // remains only as a legacy all-groups fallback for tests.
        dataFresh: Boolean = false,
        serverConfirmedAtByGroup: Map<String, GroupServerConfirmation> = emptyMap()
    ): GroupCelebrationNotice? {
        val seen = getSeenIds(context, userId)
        val allNotices = groups.flatMap { group ->
            // Fix 314: a just-closed week's notice (complete or missed)
            // comes first — it is older than this week's live notices.
            // Round 7 Area B P2 (stamp expiry/version): a
            // confirmation stamp expires after a week and is
            // bound to the group version it confirmed — an old
            // stamp, a future stamp, or a stamp for a version
            // the local copy has since moved past (offline
            // taps/ops never server-confirmed) must not stamp
            // the current total fresh.
            val confirmedAt = serverConfirmedAtByGroup[group.id]
                ?.takeIf { stamp ->
                    stamp.atMillis > 0L &&
                        stamp.atMillis <= nowMillis + 5 * 60_000L &&
                        nowMillis - stamp.atMillis <= SERVER_CONFIRMATION_TTL_MILLIS &&
                        group.updatedAtMillis <= stamp.groupUpdatedAtMillis
                }?.atMillis?.coerceAtMost(nowMillis)
            val freshStampMillis = confirmedAt ?: if (dataFresh) nowMillis else 0L
            val rollover = evaluateWeeklyTargetRollover(
                context, userId, group, today, nowMillis, freshStampMillis
            )
            val live = GroupLogic.computeCelebrations(
                group = group,
                currentUserId = userId,
                today = today,
                nowMillis = nowMillis
            )
            listOfNotNull(rollover) + live
        }
        return allNotices.firstOrNull { notice ->
            notice.id !in seen && (notice.targetUserId == null || notice.targetUserId == userId)
        }
    }

    // Fix 314: the last-known (week key, week total, last-seen time)
    // per (user, group), so a week that closes can be judged once it
    // is over. The total is the highest week total this phone has seen
    // for that week — the members[] weekly totals are updated by every
    // member's own sync, so a phone that opens the app during the week
    // sees a fresh figure; a phone that never opened the app that week
    // has no snapshot and gets no closed-week notice (never a guessed
    // one). The snapshot advances past a closed week ONLY after that
    // week's notice has been seen — otherwise a notice queued behind
    // another celebration would be lost when the snapshot moved on.
    // Fix 322 Step 9: lastSeenMillis records every look at the group
    // (not only a higher total), so a MISSED judgement can tell a
    // fresh snapshot from a stale one — see evaluateWeeklyTargetRollover.
    internal const val SERVER_CONFIRMATION_TTL_MILLIS = 7L * 24L * 60L * 60L * 1_000L

    private const val KEY_WEEK_SNAPSHOT_PREFIX = "week_snapshot_"

    private fun weekSnapshotKey(userId: String, groupId: String): String {
        val safeUser = userId.trim().ifBlank { "default" }
        return "$KEY_WEEK_SNAPSHOT_PREFIX${safeUser}_$groupId"
    }

    // Fix 322 Step 9: Triple now — (week key, week total, last-seen
    // millis). Old 2-part snapshots ("week|total", pre-142) still parse
    // with lastSeen 0, i.e. stale: their week can still yield a COMPLETE
    // (a snapshot at/above target proves completion) but never a MISSED.
    // Round 38 Area B F4: the largest week total a real
    // group can hold — the rules' member cap (10,000)
    // times the per-member weekly cap (100,000,000).
    internal const val MAX_WEEK_SNAPSHOT_TOTAL = 1_000_000_000_000L

    internal fun readWeekSnapshot(context: Context, userId: String, groupId: String): Triple<String, Long, Long>? {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetStringPreserving(weekSnapshotKey(userId, groupId), null) ?: return null
        // Round 38 Area B F4: strict shape. The old read
        // accepted any week string ("2020-W99" judged as a
        // closed week), extra parts, non-canonical numbers
        // ("05" / "+5" / "-5") and an unbounded total — a
        // corrupt snapshot fired a false COMPLETE. Only
        // the exact shapes writeWeekSnapshot writes (and
        // the legacy 2-part form) parse; anything else is
        // no snapshot, never an invented one.
        if (raw.length > 64) return null
        val parts = raw.split("|")
        if (parts.size !in 2..3) return null
        if (!GroupRepository.isValidIsoWeekKey(parts[0])) return null
        val total = parts[1].toLongOrNull() ?: return null
        if (parts[1] != total.toString() ||
            total !in 0L..MAX_WEEK_SNAPSHOT_TOTAL
        ) {
            return null
        }
        val lastSeenMillis = if (parts.size == 3) {
            val parsed = parts[2].toLongOrNull() ?: return null
            if (parts[2] != parsed.toString() || parsed < 0L) {
                return null
            }
            parsed
        } else {
            0L
        }
        return Triple(parts[0], total, lastSeenMillis)
    }

    internal fun writeWeekSnapshot(
        context: Context,
        userId: String,
        groupId: String,
        weekKey: String,
        weekTotal: Long,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = weekSnapshotKey(userId, groupId)
        val value = "$weekKey|${weekTotal.coerceAtLeast(0L)}|$nowMillis"
        // Round 20 Area B P3: evaluation runs on every
        // registry write (every tap); commit() only when the
        // snapshot actually changed — the old path paid a
        // synchronous prefs commit per evaluation even when
        // week/total/stamp were identical.
        if (prefs.safeGetStringPreserving(key, null) == value) return
        prefs.edit()
            .putString(key, value)
            // Round 19 Area B P3-4: commit(), not apply() —
            // losing the snapshot advance re-judged (or lost)
            // the closed week's notice after process death.
            .commit()
    }

    // Fix 322 Step 9: a snapshot is fresh for a MISSED judgement only
    // if this phone last looked at the group on the last weekend
    // (Saturday/Sunday) of the closed week — earlier than that, counts
    // added after the last look could have flipped the outcome. A
    // missing timestamp (pre-142 snapshot) or an unparseable week key
    // is stale.
    internal fun isWeekSnapshotFresh(lastSeenMillis: Long, closedWeekKey: String): Boolean {
        if (lastSeenMillis <= 0L) return false
        val weekEnd = isoWeekRangeForKey(closedWeekKey)?.second ?: return false
        val zone = java.time.ZoneId.systemDefault()
        val freshFromMillis = weekEnd.minusDays(1)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli()
        // Round 39 Area B N7: upper bound too — a stamp
        // in the FOLLOWING week (corrupt / skewed prefs)
        // read as weekend-fresh forever and fired a
        // false MISSED on a below-target snapshot. The
        // stamp must sit inside the closed week's last
        // weekend, with the same 5-minute clock-skew
        // grace other stamps get.
        val freshUntilMillis = weekEnd.plusDays(1)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli() + 5 * 60_000L
        return lastSeenMillis >= freshFromMillis &&
            lastSeenMillis < freshUntilMillis
    }

    private fun evaluateWeeklyTargetRollover(
        context: Context,
        userId: String,
        group: GroupItem,
        today: LocalDate,
        nowMillis: Long,
        // Round 4 P2: millis of this group's last server-confirmed
        // read (0 = unconfirmed). The snapshot stamp is that time,
        // never the evaluation time.
        freshStampMillis: Long = 0L
    ): GroupCelebrationNotice? {
        val currentWeekKey = GroupLogic.currentIsoWeekKey(today)
        val currentTotal = group.members.sumOf { it.effectiveWeeklyCount(currentWeekKey) }
        val snapshot = readWeekSnapshot(context, userId, group.id)
        val target = group.weeklyTargetCount
        // P2-11: only a WEEK target is judged by closed weeks.
        // Round 10 Area B P3-16: while no WEEK target is in
        // force, advance the snapshot to the current week —
        // the old early return left a closed week's snapshot
        // standing, so removing the target and re-adding it
        // weeks later judged that old week against the new
        // target. Advancing here expires every week that
        // closes with no target; a same-week re-add still
        // judges that week normally.
        if (target == null || target <= 0L ||
            group.type != GroupType.MAIN_DUROOD ||
            group.targetPeriodKind != GroupPeriodKind.WEEK
        ) {
            if (snapshot != null) {
                val sameWeekStamp = if (snapshot.first == currentWeekKey) {
                    snapshot.third.coerceIn(0L, nowMillis)
                } else {
                    0L
                }
                writeWeekSnapshot(
                    context, userId, group.id, currentWeekKey, currentTotal,
                    maxOf(freshStampMillis, sameWeekStamp)
                )
            }
            return null
        }
        if (snapshot == null) {
            // P3-15: an unconfirmed first look records the total
            // with NO freshness stamp (0 = stale, never a MISSED).
            writeWeekSnapshot(
                context, userId, group.id, currentWeekKey, currentTotal,
                freshStampMillis
            )
            return null
        }
        val (snapWeekKey, snapTotalRaw, snapLastSeenMillisRaw) = snapshot
        // Round 6 Area B P3 (future): a snapshot stamped in a
        // FUTURE week (clock skew, restored prefs) was judged
        // as a closed week and fired a notice for a week that
        // has not happened; a future lastSeen stamp also read
        // as weekend-fresh forever. Future week = reset to the
        // current week; future stamp = stale, never fresh.
        if (snapWeekKey > currentWeekKey) {
            writeWeekSnapshot(
                context, userId, group.id, currentWeekKey, currentTotal,
                freshStampMillis
            )
            return null
        }
        val snapTotal = snapTotalRaw.coerceAtLeast(0L)
        val snapLastSeenMillis =
            if (snapLastSeenMillisRaw > nowMillis) 0L else snapLastSeenMillisRaw
        if (snapWeekKey == currentWeekKey) {
            // Fix 322 Step 9: record every look, not only a higher total —
            // lastSeen must mean "the phone last looked at this group",
            // or a quiet week (no taps after Wednesday) would look stale
            // and lose its MISSED notice even though the snapshot is the
            // true final total. P3-15: only a server-confirmed look
            // advances lastSeen; an unconfirmed look keeps the old
            // stamp (the total still rises to the highest seen).
            // Round 6 Area B P3 (max): a SERVER-CONFIRMED look
            // replaces the snapshot total exactly — keeping the
            // max forever meant a deliberate reduction (or a
            // healed inflated row) still fired a false COMPLETE
            // at rollover. Only an unconfirmed look keeps the
            // highest-seen lower bound.
            writeWeekSnapshot(
                context, userId, group.id, currentWeekKey,
                if (freshStampMillis > 0L) currentTotal
                else maxOf(currentTotal, snapTotal),
                maxOf(freshStampMillis, snapLastSeenMillis)
            )
            return null
        }
        // The week rolled over: judge the closed week by its last-known
        // total and the target in force now (the app stores one target).
        val notice = GroupLogic.weeklyTargetRolloverNotice(group, snapWeekKey, snapTotal, nowMillis)
            ?: return null
        // Fix 322 Step 9: a MISSED notice states a fact ("your group read
        // X of Y") — but the snapshot is only a lower bound (the highest
        // total this phone SAW). A phone that was closed most of the week
        // judges the closed week on an old total and can fire a false
        // MISSED even though the group completed after the phone last
        // looked. COMPLETE is always safe (a snapshot at/above target
        // proves the group completed); MISSED needs a fresh snapshot —
        // the phone must have looked at the group on the last weekend of
        // the closed week. A stale snapshot's week is closed without a
        // notice (the snapshot advances, so it is judged once, never
        // re-tried).
        if (notice.type == GroupCelebrationType.WEEKLY_TARGET_MISSED &&
            !isWeekSnapshotFresh(snapLastSeenMillis, snapWeekKey)
        ) {
            writeWeekSnapshot(
                context, userId, group.id, currentWeekKey, currentTotal,
                freshStampMillis
            )
            return null
        }
        if (notice.id in getSeenIds(context, userId)) {
            writeWeekSnapshot(
                context, userId, group.id, currentWeekKey, currentTotal,
                freshStampMillis
            )
            return null
        }
        return notice
    }

    fun clearUser(context: Context, userId: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().remove(seenKey(userId))
            // Round 34 Area B F1: the preserved corrupt
            // copy of the seen set goes with it.
            .removeCorruptRaw(seenKey(userId))
        val snapshotPrefix = "$KEY_WEEK_SNAPSHOT_PREFIX${userId.trim().ifBlank { "default" }}_"
        prefs.all.keys.filter { it.startsWith(snapshotPrefix) }
            .forEach { editor.remove(it) }
        // Round 20 Area B P3: commit(), not apply() — a
        // process death in the apply window resurrected the
        // cleared user's seen ids / snapshots.
        editor.commit()
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}

/**
 * Round 9 Area B Share P2: what a Share-invite tap may do.
 * [Published] — the link/code resolves. [Unpublished] — the
 * publish did not land (offline / not creator / timeout) but
 * the code is this group's own: share with a warning, the
 * pending retry heals it. [BlockedCollision] — the code is
 * KNOWN to belong to another group (or a regeneration may
 * have committed a fresh code this phone has not adopted):
 * sharing would send people into the wrong group, so the
 * share is blocked. [AlreadySharing] — a publish for this
 * group is already in flight.
 */
enum class ShareInviteOutcome {
    Published, Unpublished, BlockedCollision, AlreadySharing,
    // Round 13 P3: legacy local code is not exactly 6
    // valid chars — sharing it sends a dead/wrong link.
    BlockedInvalidCode,
    // Round 14 P3-3: the sharer is no longer a member (left /
    // removed / group deleted locally / account switched) —
    // a stale detail snapshot must never share the code.
    BlockedNotMember,
    // Round 25 Area B P3: neither WhatsApp nor the
    // chooser actually launched. The old code swallowed
    // the chooser failure and still returned
    // Published/Unpublished — silent nothing (Published
    // shows no toast) or a warning implying a share
    // that never happened. The UI now toasts honestly.
    LaunchFailed
}

/**
 * Owner order (Round 21): what a copy-invite-link tap may
 * do. [Ready] — the publish transaction proved the full
 * link resolves, copy it. [NotReady] — publication could not be proven
 * (offline / unpublished): copy NOTHING, a dead link must
 * never reach the clipboard; the UI says so honestly.
 * Blocked* mirror the share blocks. [AlreadyBusy] — a
 * share/copy publish for this group is in flight.
 */
enum class CopyInviteLinkOutcome {
    Ready, NotReady, BlockedCollision, BlockedInvalidCode,
    BlockedNotMember, AlreadyBusy
}

data class PreparedInviteLinkCopy(
    val outcome: CopyInviteLinkOutcome,
    /** The exact code whose link may be copied (Ready only). */
    val inviteCode: String = ""
)

/**
 * Round 23 Area B F1: an invite-publish verdict is bound
 * to ONE code. [boundCode] is the code the publish
 * transaction proved resolves ([ShareInviteOutcome.Published]),
 * or — for the warn-and-share [ShareInviteOutcome.Unpublished]
 * arm — the code that publish attempt actually carried
 * (including a code the attempt itself minted/adopted
 * while healing). A verdict for code X must never hand
 * out whatever code Y the local registry holds when the
 * publish lands: Y is unproven and may be dead or
 * another group's colliding code. Callers compare the
 * CURRENT local code against [boundCode] and republish
 * (or block) on a mismatch.
 */
internal data class InvitePublishVerdict(
    val outcome: ShareInviteOutcome,
    val boundCode: String = ""
)

/** Round 23 Area B F1: republish the current code, or use the verdict. */
internal enum class InvitePublishBoundStep {
    UseVerdict, RepublishCurrent
}

object GroupRepository {

    // Round 7 Area A P1: account-deletion guard for the group
    // layer. The persisted guard blocked repository/widget/
    // reminder paths, but GroupManager mutations (create/join/
    // rename/target/owner/remove/adjust/flush/refresh/push/
    // restore) never checked it — a group write landing during
    // the delete could resurrect a left group in the registry
    // or re-push the deleting member. The delete's own
    // discovery refresh and leave loop are the only exempt
    // paths (allowDuringDeletion / requireCloudLeave).
    internal fun deletionBlocked(context: Context, userId: String?): Boolean =
        WidgetAndFloatingBridge.isDeletionInProgress(
            context, userId?.trim()?.takeIf { it.isNotBlank() }
        )

    private fun deletionFailure(): IllegalStateException =
        IllegalStateException("Account deletion in progress — please wait.")

    // Round 28 Area B F1: queued group ops (rename, target/
    // period, leave, remove-member, delete, add/remove
    // owner) checked the actor only in the ViewModel BEFORE
    // queueing on groupWriteMutex. A refresh holds that
    // mutex across network calls; a sign-out / account
    // switch meanwhile (the queued job is not cancelled)
    // then ran the op signed-out or under the other
    // session — local registry write + pending flag +
    // masked success, leave/delete wiping the actor's
    // ledger/baseline/dirty. Every Locked entry now
    // re-judges the strict actorStillSignedIn fence at
    // mutex acquisition and fails honestly with NO local
    // residue. The one exemption is the delete-account
    // leave (allowOwnerLeave + requireCloudLeave): it
    // runs signed-in during the delete flow, and its
    // cloud-first requirement still guards local state.
    // Adjust-counts are deliberately NOT fenced: the tap
    // was already made by the actor, the count is the
    // actor's own dirty-flagged local row, and fencing a
    // queued tap would silently lose a legitimately-made
    // count; the cloud push keeps its own actor fence.
    private fun accountChangedFailure(): IllegalStateException =
        IllegalStateException("Account changed — please try again.")

    private val groupWriteMutex = Mutex()

    // Round 18 Area A P2-1: bounded group-write lock wait
    // for the floating group pill. The pill tap holds
    // deletionWriteMutex across its adjust (Round 17), and
    // the adjust queues on groupWriteMutex — which slow
    // group ops hold across network calls (e.g. remove-
    // owner refresh). A >5s group op plus a pill tap plus
    // a delete confirm froze the UI in beginAccountDeletion's
    // 5s runBlocking wait and failed the delete. The pill
    // now waits at most this long for the group lock and
    // REFUSES the tap (accepted=false, no pulse) instead
    // of queueing unboundedly under the deletion mutex:
    // the tap either commits wholly before the deletion
    // guard or is refused, never counts into the deleted
    // account/group (the Round 17 guarantee stands).
    internal const val FLOATING_TAP_GROUP_LOCK_WAIT_MILLIS = 750L

    /**
     * Run [block] under [mutex], waiting at most
     * [waitMillis] to ACQUIRE it. Null = not acquired in
     * time (block never ran). The bound covers acquisition
     * only — once acquired, [block] runs to completion,
     * so a local write is never cancelled half-way.
     */
    internal suspend fun <T> withMutexBoundedWait(
        mutex: Mutex,
        waitMillis: Long,
        block: suspend () -> T
    ): T? {
        withTimeoutOrNull(waitMillis.coerceAtLeast(0L)) {
            mutex.lock()
        } ?: return null
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }

    // Adversarial trace fix (15 Dec 2026): taps hold groupWriteMutex,
    // but the refresh merge, the single-group listener upsert and the
    // ledger seed did their registry/ledger read-modify-write WITHOUT
    // it — a tap landing mid-merge was clobbered by the merge's stale
    // registry snapshot (and vice versa). groupWriteMutex itself cannot
    // guard those paths: it is non-reentrant, yet owner add/remove call
    // refreshSingleGroupFromServer (which upserts) WHILE holding it,
    // the stats push upserts while an adjust holds it, and the
    // Firestore listener callback cannot suspend. So synchronous
    // registry/ledger RMW segments run under this REENTRANT lock
    // instead; taps take it around their read->write segment too.
    // RULE: never hold registryLock across a suspension point or a
    // network call — segments under it are pure prefs JSON work.
    private val registryLock = Any()
    private const val LOG_TAG = "Groups"
    // Round 14 Area B P3-5: bounded cloud-groups reads. The
    // legit max is 5 groups/user; 51 is a sentinel — a full
    // page means legacy/abuse memberships beyond the cap and
    // the read is TRUNCATED (absence proves nothing).
    internal const val CLOUD_GROUPS_READ_LIMIT = 51
    internal fun cloudGroupsReadTruncated(docCount: Int): Boolean =
        docCount >= CLOUD_GROUPS_READ_LIMIT
    // Round 14 Area B P3-9: another account's pending op
    // excludes a group from Top 3 (any-account form), but
    // that account may never sign in on this phone again —
    // the exclusion then blocked the closed-week ranking
    // until the week aged out, every week. First-seen stamps
    // expire OTHER-account exclusions after 7 days (inside
    // the two-closed-week window); own/legacy exclusions
    // never expire here.
    private const val KEY_TOP3_OTHER_PENDING_SEEN_PREFIX =
        "top3_other_pending_seen_"
    internal const val TOP3_OTHER_PENDING_EXPIRY_MS =
        7L * 24L * 60L * 60L * 1000L
    internal fun top3OtherPendingExpired(
        firstSeenMillis: Long,
        nowMillis: Long
    ): Boolean = firstSeenMillis > 0L &&
        // Round 37 Area B F4: a FUTURE first-seen stamp
        // (written while the clock ran ahead, or corrupt)
        // never expired — now - firstSeen stayed negative
        // for years and the group was excluded from Top 3
        // indefinitely. A future stamp is expired here;
        // the caller re-stamps it to now on sight (see
        // top3ExcludedPendingGroupIds) so the exclusion still
        // runs its bounded 7 days from the correction.
        (firstSeenMillis > nowMillis ||
            nowMillis - firstSeenMillis >
            TOP3_OTHER_PENDING_EXPIRY_MS)
    private const val PREFS_NAME = "one_crore_groups_store_prefs"
    private const val KEY_GROUPS_JSON = "groups_registry_json"
    // Fix 320 (9 Dec 2026): the per-group daily ledger — the ONLY source
    // for a member's history inside a group. One JSON object:
    // { groupId: { dateKey: count } }. Only days with group activity are
    // stored, so the mirror map stays small and the group screen stays
    // fast. The personal (main) Durood history NEVER enters it.
    // R3-P2-20: raw JSON of registry entries the reader could not decode,
    // kept verbatim so a later write never deletes them.
    private const val KEY_GROUPS_JSON_PRESERVED_RAW = "groups_registry_preserved_raw"
    private const val KEY_DELETED_GROUP_IDS = "deleted_group_ids"
    private const val KEY_PENDING_CREATE_SYNC_IDS = "pending_create_sync_ids"
    private const val KEY_PENDING_JOIN_SYNC_IDS = "pending_join_sync_ids"
    private const val KEY_PENDING_LEAVE_SYNC_IDS = "pending_leave_sync_ids"
    // R12-A-P2-1 (Round 13): owner-removals of OTHER members have their
    // own set — see markPendingOwnerRemoveSync below. They must NOT
    // share the pending-leave set: its consumer only retries entries
    // whose uid == the signed-in user (Fix 179), so an owner-removal
    // entry (target != remover) sat there forever.
    private const val KEY_PENDING_OWNER_REMOVE_SYNC_IDS = "pending_owner_remove_sync_ids"
    private const val KEY_PENDING_DELETE_SYNC_IDS = "pending_delete_sync_ids"
    // Fix 322 Step 11: the member list a pending group delete must clean
    // up — stored per group alongside the pending-delete flag (same shape
    // as the pending-rename name).
    private const val KEY_PENDING_DELETE_MEMBERS_PREFIX = "pending_delete_members_"
    // Round 6 Area B P1: why a pending delete is owed —
    // "delete" (explicit owner delete: the whole group goes)
    // or "leave" (last-member leave: only the actor goes,
    // and the group dies only if the cloud confirms they
    // were truly last). Without the kind, the retry could
    // not tell them apart and a stale sole-member copy
    // deleted a group other members had since joined.
    private const val KEY_PENDING_DELETE_KIND_PREFIX = "pending_delete_kind_"
    private const val KEY_PENDING_RENAME_SYNC_IDS = "pending_rename_sync_ids"
    // Fix 314: owner-set weekly targets whose cloud write hasn't landed
    // yet — same pattern as the pending renames below.
    private const val KEY_PENDING_WEEKLY_TARGET_SYNC_IDS = "pending_weekly_target_sync_ids"
    private const val KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX = "pending_weekly_target_value_"
    // Fix 324 Item 5: pending target-period sync — mirrors the
    // pending-weekly-target pair. Value is "kind|startKey|endKey".
    private const val KEY_PENDING_TARGET_PERIOD_SYNC_IDS = "pending_target_period_sync_ids"
    private const val KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX = "pending_target_period_value_"
    private const val KEY_PENDING_OWNER_SYNC_IDS = "pending_owner_sync_ids"
    // Round 4 Area B P3: pending owner-change INTENT — the owner
    // list before the change and the proposed list, "baseCsv>propCsv"
    // user-keyed like the other pending values. The retry merges
    // the DELTA onto the fresh cloud base instead of writing the
    // stale absolute list over a concurrent owner's change.
    private const val KEY_PENDING_OWNER_VALUE_PREFIX = "pending_owner_value_"
    private const val KEY_PENDING_RENAME_NAME_PREFIX = "pending_rename_name_"
    private const val KEY_DIRTY_GROUP_SYNC_IDS = "dirty_group_sync_ids"
    // Round 2 Area B P2-5: invite-code publication that has not
    // landed yet (group pushed, group_invites doc write failed) —
    // without this flag the code never resolved and nobody could
    // join. Retried on refresh; Share publishes first.
    private const val KEY_PENDING_INVITE_PUBLISH_IDS = "pending_invite_publish_ids"
    // Round 2 Area B P2-7: the invite code a pending group delete
    // must delete AFTER the cloud group delete lands (same shape as
    // the pending-delete member list).
    private const val KEY_PENDING_DELETE_INVITE_PREFIX = "pending_delete_invite_"
    // Round 3 Area B P2-5: member_history mirror still owed (stats
    // landed, mirror fetch/push failed). User-keyed like dirty;
    // without it nothing retried the mirror until the next tap and
    // hasPendingGroupOps never woke SyncWorker for it.
    private const val KEY_PENDING_MIRROR_SYNC_IDS = "pending_mirror_sync_ids"
    // Round 13 Area B P3: mirror owed ONLY for future ledger
    // days (the past days already mirrored; the flag above is
    // kept so the future day mirrors when its date arrives).
    // Entries "groupId|userId", subset of the mirror set.
    // Future-only owed must not exclude Top 3 or wake
    // SyncWorker — a far-future clock-skew day blocked the
    // closed-week ranking indefinitely.
    private const val KEY_PENDING_MIRROR_FUTURE_ONLY_IDS =
        "pending_mirror_future_only_ids"
    // Round 13 Area B P2: explicit history reductions owed to
    // the mirror, entries "groupId|userId|dateKey|target".
    // Only these days may decrease the cloud history day;
    // every other day merges max(ledger, doc).
    private const val KEY_PENDING_HISTORY_REDUCE_IDS =
        "pending_history_reduce_ids"
    // Round 3 Area B P2-7: invite-doc deletes still owed, entries
    // "code|groupId|userId". The group delete landing used to clear
    // the pending-delete invite and fire one best-effort delete —
    // a failure (offline, stale-creator denial pre-deploy) stranded
    // a live invite pointing at a dead group forever.
    private const val KEY_PENDING_INVITE_DELETE_IDS = "pending_invite_delete_ids"
    // Round 2 Area B P3-20: next-attempt time for a pending op the
    // server definitively denied (e.g. a target-period write before
    // the rules deploy) — retrying it on every refresh / SyncWorker
    // run burned reads/writes forever. Denied ops back off; a
    // transient failure never does.
    private const val KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX = "pending_op_next_attempt_"
    private const val PENDING_OP_DENIED_BACKOFF_MILLIS = 60L * 60L * 1000L
    // Fix 187 (Lane C audit, 1 Dec 2026): the stats push used to report
    // a plain Boolean, and every caller cleared the dirty flag on
    // `true` — but the push reads the member snapshot, spends up to 8 s
    // on the network, and only then clears. A tap landing in between
    // bumps the local member, yet the flag was cleared anyway, stranding
    // the new contribution with no flag, no retry and no error until the
    // next tap in that group (or forever, on clear data). The push now
    // reports whether the pushed snapshot is still current; callers
    // keep the flag (silently — the push itself landed) when it is not.
    enum class GroupStatsPushOutcome { SYNCED, PUSHED_STALE, FAILED,
        // Fix 315 (6 Dec 2026): the member is gone from the cloud group
        // (removed, no join pending) — clear the dirty flag, push
        // nothing, mirror no history.
        MEMBER_GONE }
    private const val KEY_GROUP_FLOATING_UNSYNCED_TAPS = "group_floating_unsynced_taps"
    private const val GROUP_FLOATING_BATCH_SYNC_THRESHOLD = 100L
    // Fix 156: 8s was too tight for a transaction (read + commit,
    // cold gRPC channel + auth token) on a slow mobile connection —
    // the await timed out, the create/join was reported failed and
    // the invite never published, even though the server was fine.
    // 15s matches the sync write timeout in DuroodRepository.
    private const val FIRESTORE_OP_TIMEOUT_MS = 15_000L

    /**
     * Fix 156: honest server-error wording. Every failure used to
     * read "Couldn't reach the server" — including PERMISSION_DENIED
     * (rules refused) and RESOURCE_EXHAUSTED (daily quota), which
     * sent debugging in the wrong direction on 21 Dec. The banner
     * now names the actual refusal; only a genuine reachability
     * failure (UNAVAILABLE / timeout / cache-only) keeps the old line.
     */
    internal fun groupServerErrorMessage(
        code: FirebaseFirestoreException.Code?
    ): String = when (code) {
        FirebaseFirestoreException.Code.PERMISSION_DENIED ->
            "Server refused this group update (permissions) — showing the saved copy."
        FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED ->
            "Server daily limit reached — showing the saved copy. It will sync after the limit resets."
        FirebaseFirestoreException.Code.UNAUTHENTICATED ->
            "Sign-in expired — showing the saved copy. Sign in again to sync."
        FirebaseFirestoreException.Code.INVALID_ARGUMENT,
        FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
            "Server rejected this group data — showing the saved copy."
        FirebaseFirestoreException.Code.ABORTED ->
            "Group changed on the server — showing the saved copy. Try again."
        FirebaseFirestoreException.Code.NOT_FOUND ->
            "This group was not found on the server — showing the saved copy."
        else -> "Couldn't reach the server — showing the saved copy."
    }
    // Groups cloud sync — LIVE 30 Nov 2026 (owner order: "Durood jaisa
    // system"). firestore.rules now carries the groups + group_invites
    // blocks (ruleset 7d34b2dd, byte-identical to repo). The stale-deletion
    // in refreshGroupsFromServer is guarded by the migration check below:
    // a local group absent from the server snapshot is uploaded first
    // (never synced) — only a group whose cloud copy exists WITHOUT this
    // user is dropped locally (left on another device).
    private const val GROUPS_CLOUD_SYNC_ENABLED = true

    private val _groupUpdates = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    val groupUpdates: SharedFlow<Unit> = _groupUpdates.asSharedFlow()

    @Volatile
    private var lastSharedInviteMessageForTest: String? = null

    // Round 9 Area B Share P3: share busy state lives in the
    // repository, not in a remember(group.id) on the detail
    // screen — leaving and re-entering reset it and allowed a
    // second publish, and leaving cancelled the publish
    // possibly before its pending flag was marked. The
    // publish runs in this scope (survives the screen), the
    // pending flag is marked before it starts, and the busy
    // set clears only when it settles.
    private val sharePublishScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _shareInviteBusyGroupIds =
        MutableStateFlow<Set<String>>(emptySet())
    val shareInviteBusyGroupIds: StateFlow<Set<String>> =
        _shareInviteBusyGroupIds.asStateFlow()

    private val activeGroupListenersForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private val cloudGroupWritesForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private val singleGroupRefreshesForTest = java.util.concurrent.atomic.AtomicInteger(0)

    fun getLastSharedInviteMessageForTest(): String? = lastSharedInviteMessageForTest
    fun getActiveGroupListenerCountForTest(): Int = activeGroupListenersForTest.get()
    fun getCloudGroupWriteCountForTest(): Int = cloudGroupWritesForTest.get()
    fun getSingleGroupRefreshCountForTest(): Int = singleGroupRefreshesForTest.get()

    private fun readStringSet(context: Context, key: String): MutableSet<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: these sets ARE the pending-op
        // ledger. A corrupt-typed set read as empty let the
        // next mark/clear rewrite silently drop every owed
        // op in it. Recover the raw form when possible,
        // preserve it aside when not (see
        // safeGetStringSetPreserving).
        return prefs.safeGetStringSetPreserving(key).toMutableSet()
    }

    private fun writeStringSet(context: Context, key: String, values: Set<String>): Boolean {
        // Round 16 Area B P3-10: COMMIT, never apply. These
        // sets are the pending-op ledger — a mark written
        // with apply() lived only in memory until the async
        // disk flush, so a process death right after marking
        // (the exact crash window the mark exists for) lost
        // the owed op forever. A failed commit is logged;
        // the in-memory prefs value still stands for this
        // process, and the next mark retries the write.
        val committed = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(key, values)
            .commit()
        if (!committed) {
            Log.w(LOG_TAG, "Pending set commit failed for $key")
        }
        return committed
    }

    // Round 1 Area B P2-10: pending-flag sets are read-modify-write —
    // two concurrent marks (e.g. a tap flush clearing dirty while a
    // leave marks pending) used to clobber each other from stale
    // snapshots. Every set RMW runs under registryLock (reentrant, so
    // callers already holding it are fine; never held across network).
    private fun updateStringSet(
        context: Context,
        key: String,
        transform: (MutableSet<String>) -> Boolean
    ) {
        synchronized(registryLock) {
            val set = readStringSet(context, key)
            if (transform(set)) writeStringSet(context, key, set)
        }
    }

    // Round 2 Area B P1-3: pending/dirty entries are USER-KEYED
    // ("groupId|userId"). The sets used to hold bare group ids, so a
    // different account signing in on the same phone retried — and
    // cleared — the previous account's pending create/join/rename/
    // target/owner/delete and dirty stats: a pending join was
    // dropped because the new user had no member row, dirty taps
    // were cleared because the new user was not a member, a pending
    // delete could be executed by the wrong account. Legacy bare
    // entries (written before this fix) carry no owner: refresh
    // touches them only under the old member/owner guards, and the
    // first mark under the new code writes the keyed form.
    internal fun pendingEntry(groupId: String, userId: String): String =
        if (userId.isBlank()) groupId else "$groupId|$userId"

    /**
     * Round 46 Area B F2: write judge for every
     * separator-joined pending encoding
     * ("groupId|userId", "code|groupId|userId",
     * "groupId|target|actor", value keys
     * "prefix+groupId|userId", backoff op keys).
     * The mark* writers judged blank only, so a
     * segment carrying '|' (or any non-id shape)
     * stored an extra-segment entry the malformed
     * prune then DELETED — the owed op vanished —
     * and value keys collided ("a|b"+"c" ==
     * "a"+"b|c"), one account's value overwriting
     * another's. A segment that is not a possible
     * Firestore id stores NOTHING (prior owed
     * entries untouched); a blank userId stays the
     * legacy bare form. Pure for tests.
     */
    internal fun pendingSegmentsValid(
        groupId: String,
        userId: String
    ): Boolean =
        isValidFirestoreId(groupId) &&
            (userId.isBlank() || isValidFirestoreId(userId))

    /** (groupId, ownerUserId-or-null-for-legacy-bare) for one entry. */
    internal fun parsePendingEntry(entry: String): Pair<String, String?> {
        val parts = entry.split("|", limit = 2)
        return if (parts.size < 2 || parts[1].isBlank()) {
            parts[0] to null
        } else {
            parts[0] to parts[1]
        }
    }

    /**
     * Round 31 Area B F4: an entry no refresh arm can
     * ever process or clear — a blank/invalid group id
     * (every mark* clear refuses a blank id, a fetch
     * of "" fails forever), an unparseable shape
     * (extra segments the keyed clears never match, a
     * non-canonical invite code the invite-delete
     * clear normalizes away from, a blank/invalid
     * removal target, an impossible owner uid no
     * account can ever sign in as, a history-reduce
     * day/target its reader rejects). Such entries
     * woke SyncWorker forever (the invite-delete gate
     * counted parts.size < 3, invite-publish counted
     * "" / "|userId", join/leave "" counted as bare)
     * while refresh skipped or failed them without
     * clearing. Legacy BARE forms are NOT malformed:
     * "groupId" and "groupId|" (owner unknown),
     * invite-delete "code|groupId" / "code|groupId|"
     * (adopted), owner-remove "groupId" /
     * "groupId|targetUid" / "groupId|targetUid|"
     * (refresh drops / owner-gates them) all stay
     * owed exactly as before — EXCEPT pending-leave
     * "groupId|" / "groupId| " (Round 32 Area B F2,
     * see the leave branch below). A malformed entry
     * is owed to nobody — a blank id names no group —
     * so pruning it under any session is safe.
     */
    internal fun isMalformedPendingEntry(
        key: String,
        entry: String
    ): Boolean {
        val parts = entry.split("|")
        // A blank uid segment is a legacy bare/adopted
        // form; a present one must be a possible uid.
        fun uidSegmentOk(segment: String?): Boolean =
            segment.isNullOrBlank() || isValidFirestoreId(segment)
        return when (key) {
            // "code|groupId|userId", code canonical
            // (the clear normalizes before removing, so
            // a lowercase/padded code never matches).
            KEY_PENDING_INVITE_DELETE_IDS ->
                parts.size !in 2..3 ||
                    parts[0] !=
                        GroupLogic.normalizeInviteCode(parts[0]) ||
                    parts[0].length != 6 ||
                    !isValidFirestoreId(parts[1]) ||
                    !uidSegmentOk(parts.getOrNull(2))
            // "groupId|targetUid|actorUid" (+ legacy
            // actor-less / bare forms). A present
            // target must be a possible uid.
            KEY_PENDING_OWNER_REMOVE_SYNC_IDS ->
                parts.size > 3 ||
                    !isValidFirestoreId(parts[0]) ||
                    (parts.size >= 2 &&
                        !isValidFirestoreId(parts[1])) ||
                    !uidSegmentOk(parts.getOrNull(2))
            // "groupId|userId|dateKey|target", exactly
            // as its reader/clear reconstruct it.
            // Round 38 Area B F2: parsed-valid is VALID,
            // canonical or not. The reader accepts
            // "05" / "+5" / "-5" (coerced >= 0) and the
            // clear matches by parsed value, but this
            // prune judged the same marker malformed and
            // DELETED it before the mirror ran — the
            // cloud day then max-merged back up,
            // resurrecting the explicit reduction. A
            // non-canonical marker is canonicalized by
            // the prune (see
            // canonicalizePendingHistoryReduceEntries),
            // never deleted.
            KEY_PENDING_HISTORY_REDUCE_IDS -> {
                val target = parts.getOrNull(3)?.toLongOrNull()
                parts.size != 4 ||
                    !isValidFirestoreId(parts[0]) ||
                    !isValidFirestoreId(parts[1]) ||
                    !isValidGroupDateKey(parts[2]) ||
                    target == null
            }
            // Round 32 Area B F2: pending LEAVE is the
            // exception — "groupId|" / "groupId| "
            // (separator, blank uid) is malformed
            // here, not legacy bare. Every other set's
            // arm reads it via parsePendingEntry as
            // owner-null and resolves it under its
            // guards; the leave arm keyed on the uid
            // segment, so a blank uid matched no
            // account ever, never resolved, and its
            // owner-null Top 3 exclusion (no expiry)
            // blocked ranking forever. A pure bare
            // "groupId" leave stays legacy (the arm
            // drops it; Top 3 excludes until then).
            KEY_PENDING_LEAVE_SYNC_IDS ->
                parts.size > 2 ||
                    !isValidFirestoreId(parts[0]) ||
                    (parts.size == 2 && parts[1].isBlank()) ||
                    !uidSegmentOk(parts.getOrNull(1))
            // Every other set: "groupId" /
            // "groupId|userId" (create, join,
            // delete, rename, target, period, owner,
            // invite-publish, mirror, mirror
            // future-only, dirty).
            else ->
                parts.size > 2 ||
                    !isValidFirestoreId(parts[0]) ||
                    !uidSegmentOk(parts.getOrNull(1))
        }
    }

    /**
     * Round 31 Area B F4: drop malformed entries from
     * every pending set (see isMalformedPendingEntry)
     * — refresh runs this before its retry arms, so
     * an entry it can never process does not survive
     * the refresh either. Valid entries, another
     * account's included, are untouched.
     */
    internal fun pruneMalformedPendingEntries(context: Context) {
        val keys = listOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_LEAVE_SYNC_IDS,
            KEY_PENDING_OWNER_REMOVE_SYNC_IDS,
            KEY_PENDING_DELETE_SYNC_IDS, KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS,
            KEY_PENDING_OWNER_SYNC_IDS,
            KEY_PENDING_INVITE_PUBLISH_IDS,
            KEY_PENDING_MIRROR_SYNC_IDS,
            KEY_PENDING_MIRROR_FUTURE_ONLY_IDS,
            KEY_PENDING_HISTORY_REDUCE_IDS,
            KEY_PENDING_INVITE_DELETE_IDS,
            KEY_DIRTY_GROUP_SYNC_IDS
        )
        for (key in keys) {
            if (key == KEY_PENDING_HISTORY_REDUCE_IDS) {
                // Round 38 Area B F2: reduce markers are
                // canonicalized + deduped, not just
                // pruned — an explicit reduction must
                // survive this pass in exactly one
                // canonical entry per (group, user, day).
                updateStringSet(context, key) { set ->
                    val canonical =
                        canonicalizePendingHistoryReduceEntries(set)
                    if (canonical == set) {
                        false
                    } else {
                        set.clear()
                        set.addAll(canonical)
                        true
                    }
                }
            } else {
                updateStringSet(context, key) { set ->
                    set.removeAll { entry ->
                        isMalformedPendingEntry(key, entry)
                    }
                }
            }
        }
    }

    /**
     * Round 38 Area B F2: one canonical reduce marker
     * per (groupId, userId, dateKey). Parsed-valid
     * non-canonical targets ("05" / "+5" / "-5")
     * rewrite to the coerced canonical form instead
     * of being deleted. Duplicates for the same day
     * (only corruption writes them — a legit re-adjust
     * replaces the marker) resolve to the MINIMUM
     * target: a reduction is a deliberate lowering,
     * and the minimum is the one resolution that can
     * never resurrect the day above either explicit
     * target. Truly malformed entries drop, as in
     * [isMalformedPendingEntry]. Pure for tests.
     */
    internal fun canonicalizePendingHistoryReduceEntries(
        entries: Set<String>
    ): Set<String> {
        val targetByPrefix = LinkedHashMap<String, Long>()
        for (entry in entries) {
            if (isMalformedPendingEntry(
                    KEY_PENDING_HISTORY_REDUCE_IDS, entry
                )
            ) {
                continue
            }
            val parts = entry.split("|")
            val target = parts[3].toLongOrNull()
                ?.coerceAtLeast(0L) ?: continue
            val prefix = "${parts[0]}|${parts[1]}|${parts[2]}"
            val existing = targetByPrefix[prefix]
            if (existing == null || target < existing) {
                targetByPrefix[prefix] = target
            }
        }
        return targetByPrefix.entries
            .mapTo(mutableSetOf()) { (prefix, target) ->
                "$prefix|$target"
            }
    }

    /**
     * Round 29 Area B F2: a legacy BARE pending entry
     * (owner unknown, written before user-keying) may
     * only be replayed or cleared by an account that
     * could plausibly own it — the same gates the
     * create/join/delete/owner-remove/invite arms
     * already apply. Owner-write intents (rename /
     * weekly target / target period / owner change)
     * could only have been written by a group owner,
     * so a bare entry is untouched (not rolled back,
     * not cleared, value not reconstructed) while a
     * member-not-owner or non-member is signed in; it
     * stays owed for the owner's return. A keyed entry
     * reaching the retry is the signed-in user's own
     * (entriesForUser filtered it) and always may
     * replay, demoted-owner rollback included. No
     * local copy proves nothing about ownership, so a
     * bare entry for a locally-gone group also stays
     * owed instead of being cleared as dead by
     * whoever happens to be signed in.
     */
    internal fun pendingOwnerWriteMayReplay(
        entryOwner: String?,
        localGroup: GroupItem?,
        userId: String
    ): Boolean =
        entryOwner != null ||
            (localGroup != null && localGroup.isOwner(userId))

    /**
     * Round 29 Area B F2 (mirror twin): a bare mirror
     * entry could only have been owed by a member
     * (the mirror pushes that member's own history),
     * so a non-member's refresh must not run its own
     * mirror and clear the bare entry on the way —
     * that killed the owner's owed mirror. A member
     * (the single-account upgraded install included)
     * replays and clears it as before.
     */
    internal fun pendingMirrorMayReplay(
        entryOwner: String?,
        localGroup: GroupItem?,
        userId: String
    ): Boolean =
        entryOwner != null ||
            (localGroup != null &&
                localGroup.members.any { it.userId == userId })

    /** True when [set] holds any entry (any user, or legacy) for [groupId]. */
    private fun hasPendingForGroup(set: Set<String>, groupId: String): Boolean =
        // Round 46 Area B F2: a separator group id
        // prefix-matched another group's entries.
        isValidFirestoreId(groupId) &&
            set.any { it == groupId || it.startsWith("$groupId|") }

    /** Group ids in [set] owned by [userId] or legacy-bare. */
    private fun pendingGroupIdsForUser(set: Set<String>, userId: String): Set<String> =
        set.mapNotNull { entry ->
            val (groupId, owner) = parsePendingEntry(entry)
            if (owner == null || owner == userId) groupId else null
        }.toSet()

    /** Every group id in [set], whoever owns the entry. */
    private fun pendingGroupIdsAnyUser(set: Set<String>): Set<String> =
        set.mapTo(mutableSetOf()) { parsePendingEntry(it).first }

    /**
     * Round 12 Area B P2-3: runCatching that never swallows
     * cancellation. Plain runCatching around the invite
     * lookup / join transaction turned a cancelled join
     * (screen closed, account switch) into a soft Error and
     * the caller kept running in a dead scope — local-join
     * fallback, ledger clear, pending-invite handling all
     * executed for a join nobody was waiting for anymore.
     */
    internal suspend fun <T> runCatchingCancellable(
        block: suspend () -> T
    ): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Round 12 Area B P2-3: true when a DIFFERENT account is
     * signed in than [userId] — the operation was started
     * for one account and the phone switched mid-flight (or
     * a pending op for account A is being retried while B
     * is signed in). Signed-out (no auth user) is NOT a
     * mismatch: the offline/local paths own that case. A
     * mismatch must classify TRANSIENT, never permanent —
     * the rules' PERMISSION_DENIED for writing A's row as B
     * used to kill A's pending invite / clear A's ledger.
     */
    internal fun authUidMismatch(userId: String): Boolean {
        if (userId.isBlank()) return false
        val uid = runCatching { Firebase.auth.currentUser?.uid }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        return uid != userId
    }

    /** Pure form of [authUidMismatch] for tests. */
    internal fun authUidMismatch(authUid: String?, userId: String): Boolean =
        userId.isNotBlank() && !authUid.isNullOrBlank() && authUid != userId

    /**
     * Round 13 Area B P2 (actor fence): true only while the
     * SAME account that started an operation is still signed
     * in. Unlike [authUidMismatch], signed-out does NOT pass:
     * a group transaction / refresh retry / denial
     * classification may only proceed for its captured actor.
     * Rechecked on every transaction retry attempt and after
     * every await before local state is applied.
     */
    internal fun actorStillSignedIn(actorUserId: String): Boolean =
        actorFenceAllows(
            runCatching { Firebase.auth.currentUser?.uid }.getOrNull(),
            actorUserId
        )

    /** Pure form of [actorStillSignedIn] for tests. */
    internal fun actorFenceAllows(
        currentUid: String?,
        actorUserId: String
    ): Boolean =
        actorUserId.isNotBlank() && currentUid == actorUserId

    /**
     * Round 12 Area B P3-6: the rules' isValidId shape —
     * 1..128 chars of [A-Za-z0-9_-]. A malformed id (slash,
     * dot, over-long) can never name a real doc; passing it
     * to document() throws or addresses a nested path and
     * strands the delete retry forever.
     */
    internal fun isValidFirestoreId(id: String): Boolean =
        id.length in 1..128 &&
            id.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' }

    /**
     * Round 21 Area B F4: integral scalars only. A float
     * stored value (createdAtMillis 123.5, targetCount
     * 123.5, weeklyTargetCount 123.5) used to parse via
     * Number.toLong() truncation (123) while the rules
     * heal arms canonicalize a non-int to exactly 0 /
     * the default target — every write then carried a
     * value the heal arm denies, bricking the group.
     * Non-integral numbers now parse as absent, so the
     * client canonical and the rules heal agree.
     */
    internal fun integralLongOrNull(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        else -> null
    }

    /**
     * Round 12 Area B P3-7: a legacy BARE dirty entry whose
     * group is gone from the registry (or has no members
     * left to push for) can never resolve — flush clears
     * only keyed entries, so it excluded the group from
     * Top 3 forever. Prune exactly those; a bare entry for
     * a live group with members stays (it may be another
     * account's unpushed taps).
     */
    internal fun pruneLegacyBareDirty(context: Context) {
        val bareIds = readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
            .filter { parsePendingEntry(it).second == null }
            .map { parsePendingEntry(it).first }
        if (bareIds.isEmpty()) return
        val registry = readAllGroups(context)
        val dead = bareIds.filter { groupId ->
            val group = registry[groupId]
            group == null || group.members.isEmpty()
        }
        if (dead.isEmpty()) return
        updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { set ->
            set.removeAll(dead.toSet())
        }
    }

    /**
     * Round 32 Area B F2: a blank-owner pending-leave
     * entry ("groupId|" / "groupId| ") names no
     * account that could ever land it — the refresh
     * leave arm drops it as legacy bare and the
     * malformed prune removes it, but Top 3 read it
     * as an owner-null exclusion with NO expiry, so
     * ranking blocked forever whenever Top 3 ran
     * before a refresh resolved it. Resolve it here
     * the same way (drop the entry); a pure bare
     * "groupId" leave keeps its legacy exclusion
     * until refresh, and keyed leaves are untouched.
     */
    internal fun pruneBlankOwnerPendingLeaves(context: Context) {
        val dead = readStringSet(
            context, KEY_PENDING_LEAVE_SYNC_IDS
        ).filter { entry ->
            '|' in entry &&
                parsePendingEntry(entry).second == null
        }
        if (dead.isEmpty()) return
        updateStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS) { set ->
            set.removeAll(dead.toSet())
        }
    }

    /**
     * Round 3 Area B P2-4: pending-join checks are USER-KEYED
     * everywhere. The old any-user check let one account's pending
     * join preserve/block/append for another account signing in on
     * the same phone. Legacy bare entries carry no user and no
     * longer count at these checks (the refresh retry still owns
     * them under its member-row guard).
     */
    private fun hasPendingJoinForUser(context: Context, groupId: String, userId: String): Boolean =
        userId.isNotBlank() &&
            pendingEntry(groupId, userId) in readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS)

    private fun hasPendingCreateForUser(context: Context, groupId: String, userId: String): Boolean =
        userId.isNotBlank() &&
            pendingEntry(groupId, userId) in readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)

    /**
     * Fix 156: true while [groupId]'s cloud create is still owed for
     * [userId] (the group exists on this phone only; the invite code
     * cannot resolve for anyone else yet). The create UI must say so
     * instead of announcing "Group created" for a local-only group —
     * that mask is what the owner reported on 21 Dec.
     */
    fun isGroupCreatePendingSync(
        context: Context,
        groupId: String,
        userId: String
    ): Boolean = hasPendingCreateForUser(context, groupId, userId)

    /**
     * Round 5 Area B P2: ANY pending create for [groupId],
     * whoever owns it (keyed or legacy bare). A pending-join
     * GroupNotFound / stale-drop must never delete the local
     * group while another account's create is still owed —
     * the cloud absence is exactly what pending-create means
     * and this local copy may be the creator's only copy.
     */
    private fun hasAnyPendingCreate(context: Context, groupId: String): Boolean =
        hasPendingForGroup(readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), groupId)

    /**
     * Round 5 Area B P2 (actor scope): [userId]'s own pending
     * entry for [groupId] in [key]'s set, plus legacy bare
     * entries (owner unknown — the refresh retry owns them
     * under its guards). Another account's keyed entry never
     * counts as this actor's intent.
     */
    private fun hasPendingForUser(
        context: Context,
        key: String,
        groupId: String,
        userId: String
    ): Boolean = readStringSet(context, key).any { entry ->
        val (entryGroupId, owner) = parsePendingEntry(entry)
        entryGroupId == groupId && (owner == null || owner == userId)
    }

    /**
     * Round 5 Area B P2: groups the weekly Top 3 must not
     * rank yet for [userId] — a create/join still owed (not a
     * cloud member yet: history reads deny and a permanent
     * mark would lose the week), a delete/leave on its way
     * out, or an owner-removal involving this user (target
     * or actor: the member list is about to change). The
     * worker excludes them WITHOUT marking fired.
     */
    internal fun top3ExcludedPendingGroupIds(context: Context, userId: String): Set<String> =
        top3ExcludedPendingGroupIds(
            context, userId, includeDirty = true, anyAccount = true
        )

    /**
     * Round 8 Area B B3: the excluded groups whose exclusion
     * warrants an IMMEDIATE WorkManager retry — every pending
     * op EXCEPT dirty. Unpushed taps (possibly another
     * account's, which this user can never flush) excluded
     * the group correctly, but anyRetry then re-ran the whole
     * refresh + history fetch on exponential backoff from
     * 30s, burning quota against a flag only the periodic
     * run / the tap owner's next flush can clear. Dirty-only
     * exclusion waits for the 6-hour periodic run, unmarked.
     * Round 12 Area B P2-4: immediate retry only for ops the
     * CURRENT account can resolve (its own, or legacy bare
     * under the refresh guards) — another account's pending
     * op excludes the group (below) but retrying now cannot
     * land it, so it waits for the periodic run.
     */
    internal fun top3ImmediateRetryExcludedGroupIds(
        context: Context,
        userId: String
    ): Set<String> =
        top3ExcludedPendingGroupIds(
            context, userId, includeDirty = false, anyAccount = false
        )

    /**
     * Round 13 Area B P3: this mirror entry is owed ONLY
     * for future ledger days — the past days already
     * mirrored (the mirror marked it future-only on
     * completion) and a future day still exists. Such an
     * entry cannot change a CLOSED week's ranking, so it
     * must not exclude Top 3, warrant an immediate retry,
     * or wake SyncWorker; the refresh promotes it back to
     * a real mirror attempt when the date arrives. A
     * future-only marker whose future days are gone (date
     * arrived / ledger cleared) is a real owed mirror.
     */
    internal fun isFutureOnlyMirrorOwed(
        context: Context,
        entry: String
    ): Boolean {
        if (entry !in readStringSet(
                context, KEY_PENDING_MIRROR_FUTURE_ONLY_IDS
            )
        ) {
            return false
        }
        val (groupId, owner) = parsePendingEntry(entry)
        if (owner.isNullOrBlank()) return false
        return hasFutureLedgerDays(context, groupId, owner)
    }

    internal fun top3ExcludedPendingGroupIds(
        context: Context,
        userId: String,
        nowMillis: Long
    ): Set<String> = top3ExcludedPendingGroupIds(
        context, userId, includeDirty = true, anyAccount = true,
        nowMillis = nowMillis
    )

    private fun top3ExcludedPendingGroupIds(
        context: Context,
        userId: String,
        includeDirty: Boolean,
        anyAccount: Boolean,
        nowMillis: Long = System.currentTimeMillis()
    ): Set<String> {
        if (userId.isBlank()) return emptySet()
        // Round 12 Area B P3-7: dead legacy bare dirty first,
        // or it excludes its group forever (see prune).
        pruneLegacyBareDirty(context)
        // Round 32 Area B F2: blank-owner pending leaves
        // resolve instead of excluding forever (see prune).
        pruneBlankOwnerPendingLeaves(context)
        val excluded = mutableSetOf<String>()
        // Round 14 P3-9: other-account entries (groupId to
        // stamp id) — excluded only until their first-seen
        // stamp expires.
        val otherEntries = mutableListOf<Pair<String, String>>()
        fun consider(groupId: String, owner: String?, stampId: String) {
            if (groupId.isBlank()) return
            if (!anyAccount) {
                // Immediate-retry form: own/legacy only.
                if (owner == null || owner == userId) {
                    excluded += groupId
                }
                return
            }
            if (owner == null || owner == userId) {
                excluded += groupId
            } else {
                otherEntries += groupId to stampId
            }
        }
        for (key in listOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_DELETE_SYNC_IDS
        )) {
            // Round 12 Area B P2-4: exclusion is ANY-account —
            // another account's pending create/join/delete/
            // mirror means the member list / history docs this
            // ranking reads are about to change (or are stale),
            // whoever ranks. The old current-account-only set
            // ranked through them and marked the week fired.
            readStringSet(context, key).forEach { entry ->
                val (groupId, owner) = parsePendingEntry(entry)
                consider(groupId, owner, "$key|$entry")
            }
        }
        // Round 6 Area B P2: a still-owed mirror means this
        // member's history doc is stale — ranking now (and
        // marking the week fired) posts a Top 3 the landed
        // mirror would have changed. Round 13 P3: except a
        // FUTURE-only owed mirror — its day is after every
        // closed week, so it can never change the ranking
        // and must not block it until the date arrives.
        readStringSet(context, KEY_PENDING_MIRROR_SYNC_IDS)
            .forEach { entry ->
                if (isFutureOnlyMirrorOwed(context, entry)) {
                    return@forEach
                }
                val (groupId, owner) = parsePendingEntry(entry)
                consider(
                    groupId, owner,
                    "$KEY_PENDING_MIRROR_SYNC_IDS|$entry"
                )
            }
        // Pending self-leave entries are "groupId|uid"; a
        // legacy bare entry (no uid) excludes too (Round 6 P2
        // legacy) — its owner is unknown, so no account may
        // rank the group until the entry resolves. P2-4:
        // any account's leave excludes; only own/legacy
        // leaves warrant immediate retry.
        readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS).forEach { entry ->
            val parts = entry.split("|", limit = 2)
            consider(
                parts[0],
                parts.getOrNull(1)?.takeIf { it.isNotBlank() },
                "$KEY_PENDING_LEAVE_SYNC_IDS|$entry"
            )
        }
        // Round 7 Area B P2 (Top3 dirty flush): unpushed
        // taps (any account on this phone) mean the stats
        // row / history doc ranking would read is stale —
        // the pre-rank refresh flushes, but a failed flush
        // left the dirty flag and ranking proceeded anyway,
        // marking the week fired on partial counts. Dirty
        // groups exclude unmarked until the flush lands.
        if (includeDirty) {
            readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
                .forEach { entry ->
                    val (groupId, owner) = parsePendingEntry(entry)
                    consider(
                        groupId, owner,
                        "$KEY_DIRTY_GROUP_SYNC_IDS|$entry"
                    )
                }
        }
        // Owner-removals are "groupId|targetUid[|actorUid]".
        // P2-4: ANY pending removal excludes (the member
        // list is about to change); immediate retry only
        // when this user is target or actor (resolvable by
        // this account's refresh). Round 14 P3-9: expiry
        // only when BOTH target and actor are other accounts
        // (a removal OF this user never expires here).
        readStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS).forEach { entry ->
            val parts = entry.split("|", limit = 3)
            val groupId = parts[0]
            val target = parts.getOrNull(1).orEmpty()
            val actor = parts.getOrNull(2)
            if (!anyAccount) {
                if (target == userId || actor == userId) {
                    excluded += groupId
                }
            } else if (target == userId || actor == null ||
                actor == userId
            ) {
                excluded += groupId
            } else {
                otherEntries += groupId to
                    "$KEY_PENDING_OWNER_REMOVE_SYNC_IDS|$entry"
            }
        }
        if (anyAccount) {
            // Stamp first sightings, prune stamps whose entry
            // resolved, expire stale other-account exclusions.
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val liveStampKeys = otherEntries
                .map { KEY_TOP3_OTHER_PENDING_SEEN_PREFIX + it.second }
                .toSet()
            val editor = prefs.edit()
            var editorChanged = false
            prefs.all.keys.forEach { key ->
                if (key.startsWith(KEY_TOP3_OTHER_PENDING_SEEN_PREFIX) &&
                    key !in liveStampKeys
                ) {
                    editor.remove(key)
                    editorChanged = true
                }
            }
            otherEntries.forEach { (groupId, stampId) ->
                val key = KEY_TOP3_OTHER_PENDING_SEEN_PREFIX + stampId
                val firstSeen = prefs.safeGetLongPreserving(key, 0L)
                // Round 37 Area B F4: a future first-seen
                // stamp re-stamps to now (and excludes this
                // run) instead of excluding forever — see
                // top3OtherPendingExpired.
                if (firstSeen <= 0L || firstSeen > nowMillis) {
                    editor.putLong(key, nowMillis)
                    editorChanged = true
                    excluded += groupId
                } else if (!top3OtherPendingExpired(firstSeen, nowMillis)) {
                    excluded += groupId
                }
                // Expired: no longer excludes. The stamp stays
                // while the entry lives, so it stays expired.
            }
            if (editorChanged) editor.apply()
        }
        return excluded
    }

    /** Uids with a keyed pending join for [groupId] (merge preservation). */
    private fun pendingJoinUserIdsForGroup(context: Context, groupId: String): Set<String> =
        readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS).mapNotNull { entry ->
            val (entryGroupId, owner) = parsePendingEntry(entry)
            if (entryGroupId == groupId) owner else null
        }.toSet()

    /**
     * Round 6 Area B P2 (remote merge any dirty): every
     * account with unpushed taps in [groupId] on this phone.
     * Merges used to preserve only the signed-in user's dirty
     * row — another account's dirty row, older than the
     * remote row, was adopted over and their taps vanished.
     */
    private fun dirtyUserIdsForGroup(context: Context, groupId: String): Set<String> =
        readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS).mapNotNull { entry ->
            val (entryGroupId, owner) = parsePendingEntry(entry)
            if (entryGroupId == groupId) owner else null
        }.toSet()

    /**
     * Round 6 Area B P1/P2: pick the surviving row when a
     * local and a remote/outcome row meet. A synthesized
     * ZERO row never beats a real row (its zeros are absence
     * of data); a synthesized row carrying counts is real
     * data and loses the flag. Otherwise [preserveLocal]
     * (dirty / newer / tie) decides, as before.
     */
    internal fun resolveMergedMemberRow(
        local: GroupMemberProgress,
        remote: GroupMemberProgress,
        preserveLocal: Boolean
    ): GroupMemberProgress {
        fun isSynthesizedZero(m: GroupMemberProgress) =
            m.statsRowSynthesized && m.lifetimeTotalCount <= 0L &&
                m.todayCount <= 0L && m.weeklyCount <= 0L
        val winner = when {
            isSynthesizedZero(local) && !isSynthesizedZero(remote) -> remote
            isSynthesizedZero(remote) && !isSynthesizedZero(local) -> local
            preserveLocal -> local
            else -> remote
        }
        // Round 20 Area B P3: a synthesized "Friend" winner
        // inherits the known name / joinedAt from the other
        // side — materializing it later must not erase the
        // member's identity or join date.
        val loser = if (winner === local) remote else local
        val identified = winner.copy(
            displayName = if (
                (winner.displayName.isBlank() ||
                    winner.displayName == "Friend") &&
                loser.displayName.isNotBlank() &&
                loser.displayName != "Friend"
            ) {
                loser.displayName
            } else {
                winner.displayName
            },
            joinedAtMillis = winner.joinedAtMillis.takeIf { it > 0L }
                ?: loser.joinedAtMillis
        )
        return if (identified.statsRowSynthesized &&
            (identified.lifetimeTotalCount > 0L ||
                identified.todayCount > 0L ||
                identified.weeklyCount > 0L)
        ) {
            identified.copy(statsRowSynthesized = false)
        } else {
            identified
        }
    }

    /**
     * Round 10 Area B P1-1: counted-field equality for the
     * stats push verdict. The transaction stamps the pushed
     * row max+1, so full-row equality against the pre-push
     * local row could never hold — PUSHED_STALE forever, the
     * dirty flag never cleared, every flush re-ran the
     * transaction and Top 3 kept excluding the group.
     * Timestamps / join date / synthesized flag are not
     * counted data and must not decide SYNCED.
     */
    internal fun memberStatsEqual(
        a: GroupMemberProgress,
        b: GroupMemberProgress
    ): Boolean =
        a.userId == b.userId &&
            a.displayName == b.displayName &&
            a.todayCount == b.todayCount &&
            a.todayDateKey == b.todayDateKey &&
            a.lifetimeTotalCount == b.lifetimeTotalCount &&
            a.weeklyCount == b.weeklyCount &&
            a.weeklyDateKey == b.weeklyDateKey

    /**
     * Round 10 Area B P1-1: the local row after a stats push
     * lands. [snapshot] is the row the push read, [pushed]
     * the row the transaction wrote (cloud base + the
     * snapshot's delta, stamped max+1). The merge-back used
     * to preserve the dirty local row over [pushed], so the
     * registry kept the pre-push row and the SYNCED check
     * failed on updatedAtMillis alone. Now: an unmoved local
     * row adopts [pushed] exactly (dirty clears); a row that
     * moved mid-push keeps only its movement on top of
     * [pushed] (date-aware, like the transaction delta), so
     * the next push sends exactly that remainder against the
     * advanced baseline — never the whole tap again.
     */
    internal fun reconcilePushedMemberRow(
        local: GroupMemberProgress,
        snapshot: GroupMemberProgress,
        pushed: GroupMemberProgress
    ): GroupMemberProgress {
        if (memberStatsEqual(local, snapshot)) return pushed
        fun moved(localValue: Long, snapshotValue: Long, samePeriod: Boolean): Long =
            if (samePeriod) localValue - snapshotValue else localValue
        val dLifetime = local.lifetimeTotalCount - snapshot.lifetimeTotalCount
        val dToday = moved(
            local.todayCount, snapshot.todayCount,
            local.todayDateKey == snapshot.todayDateKey
        )
        val dWeekly = moved(
            local.weeklyCount, snapshot.weeklyCount,
            local.weeklyDateKey == snapshot.weeklyDateKey
        )
        return pushed.copy(
            displayName = local.displayName,
            lifetimeTotalCount = (pushed.lifetimeTotalCount + dLifetime)
                .coerceIn(0L, 1_000_000_000_000L),
            todayCount = if (local.todayDateKey == pushed.todayDateKey) {
                (pushed.todayCount + dToday).coerceIn(0L, MAX_GROUP_DAY_COUNT)
            } else {
                local.todayCount.coerceIn(0L, MAX_GROUP_DAY_COUNT)
            },
            todayDateKey = local.todayDateKey,
            weeklyCount = if (local.weeklyDateKey == pushed.weeklyDateKey) {
                (pushed.weeklyCount + dWeekly).coerceIn(0L, MAX_GROUP_DAY_COUNT)
            } else {
                local.weeklyCount.coerceIn(0L, MAX_GROUP_DAY_COUNT)
            },
            weeklyDateKey = local.weeklyDateKey,
            updatedAtMillis = maxOf(local.updatedAtMillis, pushed.updatedAtMillis),
            statsRowSynthesized = false
        )
    }

    /** P2-5: mark/clear a still-owed member_history mirror. */
    private fun markPendingMirrorSync(
        context: Context,
        groupId: String,
        userId: String,
        pending: Boolean
    ) {
        markPendingEntry(context, KEY_PENDING_MIRROR_SYNC_IDS, groupId, userId, pending)
        if (!pending) {
            // Round 13 P3: no mirror owed = not future-only.
            markPendingEntry(
                context, KEY_PENDING_MIRROR_FUTURE_ONLY_IDS,
                groupId, userId, pending = false
            )
        }
    }

    /**
     * Round 13 Area B P3: the mirror landed for every
     * arrived day; only future ledger days remain owed.
     * Keeps the mirror flag (the future day mirrors when
     * its date arrives, via the periodic refresh) and
     * marks it future-only so Top 3 / SyncWorker ignore it
     * until then.
     */
    private fun markPendingMirrorFutureOnly(
        context: Context,
        groupId: String,
        userId: String
    ) {
        markPendingEntry(
            context, KEY_PENDING_MIRROR_SYNC_IDS, groupId, userId,
            pending = true
        )
        markPendingEntry(
            context, KEY_PENDING_MIRROR_FUTURE_ONLY_IDS,
            groupId, userId, pending = true
        )
    }

    /** Round 13 P3: a real (arrived-day) mirror is owed again. */
    private fun clearPendingMirrorFutureOnly(
        context: Context,
        groupId: String,
        userId: String
    ) {
        markPendingEntry(
            context, KEY_PENDING_MIRROR_FUTURE_ONLY_IDS,
            groupId, userId, pending = false
        )
    }

    internal fun getPendingMirrorFutureOnlyIdsForTest(
        context: Context
    ): Set<String> =
        readStringSet(context, KEY_PENDING_MIRROR_FUTURE_ONLY_IDS)

    /**
     * Round 13 Area B P2: record an explicit history
     * reduction — [dateKey]'s ledger day was deliberately
     * set to [target] on this phone, so the mirror may
     * decrease the cloud day to exactly that (every other
     * day merges max). A later adjust of the same day
     * updates the target while the reduction is still
     * owed; the mirror clears it once the push lands.
     */
    internal fun markPendingHistoryReduce(
        context: Context,
        groupId: String,
        userId: String,
        dateKey: String,
        target: Long
    ) {
        // Round 46 Area B F2: both segments must be
        // possible ids — a '|' segment stored a
        // 5-part marker the prune deleted as
        // malformed, losing the owed reduction.
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(userId) ||
            !isValidGroupDateKey(dateKey)
        ) {
            return
        }
        val prefix = "$groupId|$userId|$dateKey|"
        updateStringSet(context, KEY_PENDING_HISTORY_REDUCE_IDS) { set ->
            set.removeAll { it.startsWith(prefix) }
            set.add(prefix + target.coerceAtLeast(0L))
        }
        // A reduction is an arrived-day change: the mirror
        // is really owed, never future-only.
        clearPendingMirrorFutureOnly(context, groupId, userId)
    }

    /** dateKey -> explicit-reduce target owed for this member. */
    internal fun readPendingHistoryReduceDays(
        context: Context,
        groupId: String,
        userId: String
    ): Map<String, Long> {
        val prefix = "$groupId|$userId|"
        // Round 38 Area B F2: duplicate markers for one
        // day resolve deterministically to the MINIMUM
        // target (see
        // canonicalizePendingHistoryReduceEntries) —
        // the old toMap() left whichever duplicate set
        // iteration happened to visit last, so the same
        // stored markers could reduce to different
        // targets on different runs.
        val targetByDate = LinkedHashMap<String, Long>()
        for (entry in readStringSet(
            context, KEY_PENDING_HISTORY_REDUCE_IDS
        )) {
            if (!entry.startsWith(prefix)) continue
            val rest = entry.removePrefix(prefix).split("|")
            if (rest.size != 2) continue
            val target = rest[1].toLongOrNull()
                ?.coerceAtLeast(0L) ?: continue
            if (!isValidGroupDateKey(rest[0])) continue
            val existing = targetByDate[rest[0]]
            if (existing == null || target < existing) {
                targetByDate[rest[0]] = target
            }
        }
        return targetByDate
    }

    /**
     * Round 37 Area B F1 (sibling of the weekly-target
     * non-canonical loop): does a stored reduce marker
     * name the reduction that just landed? Parsed-value
     * compare, never raw-string — a non-canonical
     * "…|05" / "…|+5" / "…|-5" marker parses (and
     * coerces) to the applied target in
     * readPendingHistoryReduceDays, but the old exact
     * raw remove never matched it, so the marker
     * re-applied its reduction on every mirror forever,
     * fighting later taps on that day. A marker
     * retargeted mid-push parses to a different target
     * and stays owed. Pure for tests.
     */
    internal fun pendingHistoryReduceEntryMatches(
        entry: String,
        groupId: String,
        userId: String,
        dateKey: String,
        target: Long
    ): Boolean {
        val prefix = "$groupId|$userId|$dateKey|"
        if (!entry.startsWith(prefix)) return false
        val stored = entry.removePrefix(prefix)
            .toLongOrNull() ?: return false
        return stored.coerceAtLeast(0L) == target
    }

    /** Clear reduce markers that still match [applied]. */
    private fun clearPendingHistoryReduceDays(
        context: Context,
        groupId: String,
        userId: String,
        applied: Map<String, Long>
    ) {
        if (applied.isEmpty()) return
        updateStringSet(context, KEY_PENDING_HISTORY_REDUCE_IDS) { set ->
            set.removeAll { entry ->
                applied.any { (dateKey, target) ->
                    pendingHistoryReduceEntryMatches(
                        entry, groupId, userId, dateKey, target
                    )
                }
            }
        }
    }

    /** Drop every reduce marker for this member of this group. */
    private fun clearAllPendingHistoryReduceDays(
        context: Context,
        groupId: String,
        userId: String
    ) {
        val prefix = "$groupId|$userId|"
        updateStringSet(context, KEY_PENDING_HISTORY_REDUCE_IDS) { set ->
            set.removeAll { it.startsWith(prefix) }
        }
    }

    internal fun readLastSyncedMemberForTest(
        context: Context,
        groupId: String,
        userId: String
    ): GroupMemberProgress? = readLastSyncedMember(context, groupId, userId)

    internal fun getPendingMirrorSyncIdsForTest(context: Context): Set<String> =
        readStringSet(context, KEY_PENDING_MIRROR_SYNC_IDS)

    /** P2-7: mark/clear a still-owed invite-doc delete. */
    private fun markPendingInviteDelete(
        context: Context,
        inviteCode: String,
        groupId: String,
        userId: String,
        pending: Boolean
    ) {
        val code = GroupLogic.normalizeInviteCode(inviteCode)
        // Round 46 Area B F2: segment judge (see
        // pendingSegmentsValid) — store nothing.
        if (code.length != 6 ||
            !pendingSegmentsValid(groupId, userId)
        ) {
            return
        }
        val entry = "$code|$groupId|$userId"
        updateStringSet(context, KEY_PENDING_INVITE_DELETE_IDS) { set ->
            if (pending) {
                set.add(entry)
            } else {
                // Round 16 Area B P3-9: clearing for a named
                // actor also drops the blank-actor and legacy
                // two-part forms for this (code, group) — the
                // retry adopts those under the signed-in user,
                // and leaving them behind woke SyncWorker for
                // a delete that had already landed/voided.
                var removed = set.remove(entry)
                if (userId.isNotBlank()) {
                    removed = set.remove("$code|$groupId|") || removed
                    removed = set.remove("$code|$groupId") || removed
                }
                removed
            }
        }
    }

    internal fun getPendingInviteDeleteIdsForTest(context: Context): Set<String> =
        readStringSet(context, KEY_PENDING_INVITE_DELETE_IDS)

    /**
     * Marks/clears one user-keyed pending entry. Clearing also drops
     * the legacy bare entry (it can only be this user's pre-fix
     * leftover once they act on the group) but never another
     * user's keyed entry.
     */
    private fun markPendingEntry(
        context: Context,
        key: String,
        groupId: String,
        userId: String,
        pending: Boolean
    ) {
        // Round 46 Area B F2: segment judge (see
        // pendingSegmentsValid) — store nothing,
        // delete nothing, for a non-id segment.
        if (!pendingSegmentsValid(groupId, userId)) return
        updateStringSet(context, key) { set ->
            if (pending) {
                set.add(pendingEntry(groupId, userId))
            } else {
                var removed = set.remove(pendingEntry(groupId, userId))
                if (userId.isNotBlank()) removed = set.remove(groupId) || removed
                removed
            }
        }
    }

    // Round 2 Area B P3-20: denied-op backoff (see the key above).
    internal fun pendingOpBackoffMillis(denied: Boolean): Long =
        if (denied) PENDING_OP_DENIED_BACKOFF_MILLIS else 0L

    /**
     * Round 37 Area B F4: a next-attempt stamp further
     * out than one denied-backoff window can never be a
     * stamp this code wrote (stampPendingOpBackoff adds
     * at most PENDING_OP_DENIED_BACKOFF_MILLIS) — it was
     * written while the clock ran ahead or is corrupt,
     * and honouring it kept rename/target/period/owner/
     * create/leave/delete/invite retries not-due for
     * years. Such a stamp is DUE now; the retry itself
     * re-stamps a sane backoff if it is denied again.
     * A stamp inside the window still backs off exactly
     * as before. Pure for tests.
     */
    internal fun pendingOpDueAt(
        nextAttemptMillis: Long,
        nowMillis: Long
    ): Boolean =
        nextAttemptMillis <= nowMillis ||
            nextAttemptMillis - nowMillis >
            PENDING_OP_DENIED_BACKOFF_MILLIS

    /**
     * Round 46 Area B F2 audit: backoff op keys are
     * the same joined encoding ("op|groupId|userId")
     * — a separator segment collided two ops' stamps
     * and the actor parse read the wrong tail. Only
     * an exact 3-segment key with id segments is
     * ever stamped, cleared, or honoured. Pure.
     */
    internal fun pendingOpKeySegmentsValid(
        opKey: String
    ): Boolean {
        val parts = opKey.split("|")
        return parts.size == 3 && parts[0].isNotBlank() &&
            pendingSegmentsValid(parts[1], parts[2])
    }

    // Internal for the Round 32 Area B F4 due-gate test.
    internal fun isPendingOpDue(context: Context, opKey: String): Boolean {
        // Round 46 Area B F2: a colliding key's stamp
        // is another op's — never honoured as backoff.
        if (!pendingOpKeySegmentsValid(opKey)) return true
        val nextAttempt = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetLongPreserving(KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX + opKey, 0L)
        return pendingOpDueAt(
            nextAttempt, System.currentTimeMillis()
        )
    }

    private fun recordPendingOpDenied(context: Context, opKey: String) {
        // Round 13 Area B P2: denial backoff is recorded
        // only for the actor who is STILL signed in. A
        // denial gathered after an account switch (the new
        // session lacks the old actor's rights) must not
        // back off the old actor's pending op. opKey shape:
        // "op|groupId|userId".
        if (!pendingOpKeySegmentsValid(opKey)) return
        val actorUserId = opKey.substringAfterLast('|')
        if (actorUserId.isNotBlank() && '|' in opKey &&
            !actorStillSignedIn(actorUserId)
        ) {
            return
        }
        stampPendingOpBackoff(
            context, opKey, pendingOpBackoffMillis(denied = true)
        )
    }

    /** Backoff stamp, committed (Round 17 P2-1/P3-1). */
    private fun stampPendingOpBackoff(
        context: Context,
        opKey: String,
        delayMillis: Long
    ) {
        if (!pendingOpKeySegmentsValid(opKey)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(
                KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX + opKey,
                System.currentTimeMillis() + delayMillis
            )
            .commit()
    }

    private fun clearPendingOpBackoff(context: Context, opKey: String) {
        if (!pendingOpKeySegmentsValid(opKey)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX + opKey)
            .apply()
    }

    /** Registry RMW segment under registryLock (P2-10). Pure prefs work only. */
    private fun putGroupInRegistry(context: Context, group: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            all[group.id] = group
            writeAllGroups(context, all)
        }
    }

    private fun removeGroupFromRegistry(context: Context, groupId: String) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            if (all.remove(groupId) != null) writeAllGroups(context, all)
        }
    }

    /**
     * P2-7: any pending group op (create/join/leave/remove/delete/
     * rename/target/period/owner) or dirty stats waiting to sync.
     * SyncWorker's gate and the reconnect path use this so pending ops
     * retry when connectivity returns, not only on hub open.
     */
    fun hasPendingGroupOps(context: Context, userId: String? = null): Boolean {
        // P2-5: a still-owed mirror counts as pending work.
        // P3-13: with [userId], ONLY that user's entries count —
        // SyncWorker runs as the signed-in user and must not wake
        // (and full-refresh) for another account's pending ops on
        // the same phone. Legacy bare entries (owner unknown)
        // count only for an account that could plausibly own
        // them (pendingEntryBelongsToUser — Round 17 join,
        // Round 29 owner-write/mirror, Round 30 create/delete/
        // owner-remove/dirty): refresh rightly leaves another
        // account's bare entry untouched, so counting it for
        // everyone woke the 15-minute worker into a full
        // cloud-read refresh forever under the wrong account.
        val keys = listOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_LEAVE_SYNC_IDS, KEY_PENDING_OWNER_REMOVE_SYNC_IDS,
            KEY_PENDING_DELETE_SYNC_IDS, KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS, KEY_PENDING_OWNER_SYNC_IDS,
            KEY_PENDING_INVITE_PUBLISH_IDS, KEY_PENDING_MIRROR_SYNC_IDS,
            KEY_PENDING_INVITE_DELETE_IDS
        )
        // Round 13 P3: a FUTURE-only mirror is not pending
        // work — waking SyncWorker for it full-refreshed
        // every 15 minutes until the future date arrived.
        // The periodic worker re-checks this gate, so the
        // entry counts again the run after its date arrives.
        fun entryCounts(key: String, entry: String): Boolean =
            !(key == KEY_PENDING_MIRROR_SYNC_IDS &&
                isFutureOnlyMirrorOwed(context, entry))
        if (userId.isNullOrBlank()) {
            // No account to judge plausibility against: any
            // pending work counts (the old gate).
            // Round 31 Area B F4: malformed entries do
            // not count here either (dirty included).
            if (readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
                    .any { entry ->
                        !isMalformedPendingEntry(
                            KEY_DIRTY_GROUP_SYNC_IDS, entry
                        )
                    }
            ) {
                return true
            }
            return keys.any { key ->
                readStringSet(context, key).any { entry ->
                    entryCounts(key, entry) &&
                        !isMalformedPendingEntry(key, entry)
                }
            }
        }
        // Read once: the plausibility checks below may
        // consult the local registry (creator/owner/member).
        val registry by lazy { readAllGroups(context) }
        // Round 30 Area B F1: dirty stats go through the
        // same wake gate as every other pending set. The
        // old getDirtyGroupSyncIds(userId) shortcut counted
        // a legacy BARE dirty entry for every account, and
        // a non-member's flush clears only their keyed
        // entry — the bare entry stayed and woke every
        // account forever (pruneLegacyBareDirty only drops
        // dead groups). A bare dirty entry now wakes only
        // a local member (its plausible tapper; a member's
        // flush can land/clear it), a keyed entry only its
        // owner. getDirtyGroupSyncIds itself is unchanged
        // for the flush/Top-3 callers.
        if (readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
                .any { entry ->
                    pendingEntryBelongsToUser(
                        KEY_DIRTY_GROUP_SYNC_IDS, entry, userId
                    ) { groupId -> registry[groupId] }
                }
        ) {
            return true
        }
        return keys.any { key ->
            readStringSet(context, key).any { entry ->
                entryCounts(key, entry) &&
                    pendingEntryBelongsToUser(key, entry, userId) { groupId ->
                        registry[groupId]
                    }
            }
        }
    }

    /**
     * Entry ownership per set shape (see the mark*
     * functions) — the SyncWorker/reconnect wake gate.
     * Keyed entries wake only their owner (even demoted:
     * refresh classifies and clears them). Legacy bare /
     * actor-less entries wake only an account that could
     * plausibly own them, mirroring the refresh retry
     * gates; under anyone else refresh leaves the entry
     * untouched, so counting it there woke every account
     * forever. Nothing here clears another account's
     * entry — it stays owed for its owner's return (and
     * the unconditional app-start/hub refresh still
     * retries the cloud-gated forms when no local copy
     * remains to judge plausibility from).
     */
    internal fun pendingEntryBelongsToUser(
        key: String,
        entry: String,
        userId: String,
        localGroup: (String) -> GroupItem? = { null }
    ): Boolean {
        // Round 31 Area B F4: malformed entries wake
        // nobody (refresh prunes them; see
        // isMalformedPendingEntry).
        if (isMalformedPendingEntry(key, entry)) return false
        val parts = entry.split("|")
        return when (key) {
            // "groupId|targetUid|actorUid". Round 30 Area B
            // F1: the legacy actor-less forms ("groupId|
            // targetUid", or a bare "groupId" with no
            // target) counted for every account while
            // refresh skips a non-local-owner without
            // clearing — forever wake under the wrong
            // account. They now wake only a local owner,
            // the refresh gate; an actor-keyed entry wakes
            // only its actor.
            KEY_PENDING_OWNER_REMOVE_SYNC_IDS -> {
                val actorUid = parts.getOrNull(2)
                    ?.takeIf { it.isNotBlank() }
                if (actorUid != null) {
                    actorUid == userId
                } else {
                    localGroup(parts[0])?.isOwner(userId) == true
                }
            }
            // Round 30 Area B F1: a legacy BARE pending
            // create fell into the else-branch and counted
            // for everyone, while refresh skips a
            // non-creator without clearing. It wakes only
            // the local creator (the refresh gate); no
            // local copy proves no creator, so it wakes
            // nobody in the background and stays owed.
            KEY_PENDING_CREATE_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    userId.isNotBlank() &&
                        localGroup(parts[0])?.creatorUserId == userId
                }
            }
            // Round 30 Area B F1: a legacy BARE pending
            // delete likewise counted for everyone, while
            // refresh skips a non-owner/non-sole-member
            // (cloud gate) without clearing. It wakes only
            // a local owner or sole member — the local
            // mirror of that gate.
            KEY_PENDING_DELETE_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    val group = localGroup(parts[0])
                    group != null && (
                        group.isOwner(userId) ||
                            (group.members.size == 1 &&
                                group.members.first().userId == userId)
                        )
                }
            }
            // Round 30 Area B F1: dirty stats — a legacy
            // BARE entry wakes only a local member (the
            // mirror gate); a non-member's flush clears
            // only their keyed entry, so counting the bare
            // entry for them woke them forever.
            KEY_DIRTY_GROUP_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    pendingMirrorMayReplay(
                        null, localGroup(parts[0]), userId
                    )
                }
            }
            // "code|groupId|userId".
            KEY_PENDING_INVITE_DELETE_IDS ->
                parts.size < 3 || parts[2] == userId || parts[2].isBlank()
            // Round 16 Area B P2-3: an invite-publish entry
            // keyed to a blank or SUPERSEDED creator (departed
            // / transferred) belongs to nobody by the plain
            // key check, so SyncWorker never woke for the one
            // account that can land it. It counts for the
            // local copy's healed creator and earliest owner
            // (both can heal the creator slot / publish; the
            // refresh retry re-keys the obligation from the
            // proven cloud creator either way).
            KEY_PENDING_INVITE_PUBLISH_IDS -> {
                if (parts.size < 2 || parts[1].isBlank() ||
                    parts[1] == userId
                ) {
                    true
                } else {
                    // Round 17 Area B P3-6: ANY effective
                    // owner can publish/heal/regenerate
                    // (owner arm), not only the earliest —
                    // keying the wake to the earliest owner
                    // stranded the publish when only another
                    // owner used this phone.
                    val group = localGroup(parts[0])
                    group != null && (
                        userId == healedCreatorUserId(group) ||
                            userId in group.effectiveOwnerUserIds()
                        )
                }
            }
            // Round 17 Area B P3-7: a legacy BARE pending
            // join counts as this user's wake only when it
            // can be theirs to land — the local group is
            // gone (refresh clears the dead entry) or this
            // user holds a member row in it. A bare entry
            // for a live group this user is not a member
            // of belongs to another account; counting it
            // woke SyncWorker for every account on the
            // phone forever, and refresh (rightly) never
            // cleared another account's join.
            KEY_PENDING_JOIN_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    val group = localGroup(parts[0])
                    group == null ||
                        group.members.any { it.userId == userId }
                }
            }
            // Round 29 Area B F2: bare owner-write entries
            // (rename / target / period / owner) wake only
            // a local owner and a bare mirror only a
            // member — the same plausibility gates the
            // refresh retry applies. Counting them for
            // every account woke SyncWorker forever for
            // an entry refresh (rightly) leaves untouched
            // under anyone else (join twin, Round 17
            // P3-7). The owner's/member's return wakes
            // and replays as before.
            KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS,
            KEY_PENDING_OWNER_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    pendingOwnerWriteMayReplay(
                        null, localGroup(parts[0]), userId
                    )
                }
            }
            KEY_PENDING_MIRROR_SYNC_IDS -> {
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    parts[1] == userId
                } else {
                    pendingMirrorMayReplay(
                        null, localGroup(parts[0]), userId
                    )
                }
            }
            // Pending leave "groupId|userId": another
            // user's keyed entry never counts. A bare
            // legacy leave carries no owner and refresh
            // drops it outright whoever is signed in, so
            // counting it terminates instead of waking
            // forever.
            else -> parts.size < 2 || parts[1] == userId
        }
    }

    /**
     * P1-2: drop every pending-op flag for a group that no longer
     * exists locally (deleted / stale-dropped) so stale flags cannot
     * retry against a dead id forever or keep SyncWorker awake.
     * [keepPendingDelete] preserves the delete retry itself.
     */
    private fun clearPendingGroupOps(
        context: Context,
        groupId: String,
        keepPendingDelete: Boolean = false
    ) {
        // Round 46 Area B F2: every sweep below is a
        // "$groupId|" prefix — a separator id wiped
        // another group's owed ops and values.
        if (!isValidFirestoreId(groupId)) return
        val keys = mutableListOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_LEAVE_SYNC_IDS, KEY_PENDING_OWNER_REMOVE_SYNC_IDS,
            KEY_PENDING_RENAME_SYNC_IDS, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS, KEY_PENDING_OWNER_SYNC_IDS,
            KEY_PENDING_INVITE_PUBLISH_IDS, KEY_PENDING_MIRROR_SYNC_IDS,
            KEY_PENDING_MIRROR_FUTURE_ONLY_IDS,
            KEY_PENDING_HISTORY_REDUCE_IDS
        )
        if (!keepPendingDelete) keys += KEY_PENDING_DELETE_SYNC_IDS
        for (key in keys) {
            updateStringSet(context, key) { set ->
                set.removeAll { it == groupId || it.startsWith("$groupId|") }
            }
        }
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        // Value prefs are user-keyed too (prefix + groupId + "|" +
        // userId) with a legacy bare form — drop every form for the
        // group, plus denied-op backoff stamps for it.
        val valuePrefixes = listOf(
            KEY_PENDING_RENAME_NAME_PREFIX,
            KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX,
            KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX,
            KEY_PENDING_OWNER_VALUE_PREFIX,
            KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX
        )
        prefs.all.keys.forEach { prefKey ->
            // Round 4 Area B P3: when the pending DELETE is kept,
            // its denied-op backoff stamp is kept too. deleteGroup
            // records the backoff and then calls this cleanup —
            // which used to wipe the stamp it had just written, so
            // a denied delete retried on every refresh/SyncWorker
            // run instead of backing off.
            val isKeptDeleteBackoff = keepPendingDelete &&
                prefKey.startsWith("${KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX}delete|$groupId|")
            if (!isKeptDeleteBackoff && valuePrefixes.any { prefix ->
                    prefKey == prefix + groupId ||
                        prefKey.startsWith("$prefix$groupId|") ||
                        prefKey.startsWith("${prefix}period|$groupId|") ||
                        prefKey.startsWith("${prefix}target|$groupId|") ||
                        prefKey.startsWith("${prefix}rename|$groupId|") ||
                        prefKey.startsWith("${prefix}owner|$groupId|") ||
                        prefKey.startsWith("${prefix}create|$groupId|") ||
                        prefKey.startsWith("${prefix}invite|$groupId|") ||
                        prefKey.startsWith("${prefix}invitedelete|$groupId|") ||
                        prefKey.startsWith("${prefix}delete|$groupId|") ||
                        prefKey.startsWith("${prefix}leave|$groupId|") ||
                        prefKey.startsWith("${prefix}remove|$groupId|")
                }
            ) {
                editor.remove(prefKey)
            }
        }
        if (!keepPendingDelete) {
            // Round 9 Area B P2-2: aux values are user-keyed —
            // drop the legacy bare form AND every user's keyed
            // form, or a stale kind/invite/members set outlives
            // the group and a recreated id inherits it.
            val auxPrefixes = listOf(
                KEY_PENDING_DELETE_MEMBERS_PREFIX,
                KEY_PENDING_DELETE_INVITE_PREFIX,
                KEY_PENDING_DELETE_KIND_PREFIX
            )
            prefs.all.keys.forEach { prefKey ->
                if (auxPrefixes.any { prefix ->
                        prefKey == prefix + groupId ||
                            prefKey.startsWith("$prefix$groupId|")
                    }
                ) {
                    editor.remove(prefKey)
                }
            }
        }
        editor.apply()
    }

    /**
     * Round 2 Area B P2-13: drop only [userId]'s pending ops for a
     * group (stale-drop: this user was removed elsewhere, but
     * another account on the same phone may still be a member with
     * its own pending ops, ledger and baselines — the old cleanup
     * wiped all of it). Legacy bare entries stay (owner unknown);
     * pending removals OF this user are moot and go too.
     */
    private fun clearPendingGroupOpsForUser(
        context: Context,
        groupId: String,
        userId: String,
        // Round 14 P2-6/P2-7: a pending DELETE / LEAVE retry
        // survives local removal IN THE SAME batch — the old
        // clear-then-remark had a crash window that lost the
        // only retry.
        keepPendingDelete: Boolean = false,
        keepPendingLeave: Boolean = false
    ) {
        // Round 46 Area B F2: segment judge — the
        // value-key removes below collide otherwise.
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(userId)
        ) {
            return
        }
        val keys = listOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_DELETE_SYNC_IDS, KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS, KEY_PENDING_OWNER_SYNC_IDS,
            KEY_PENDING_INVITE_PUBLISH_IDS, KEY_PENDING_MIRROR_SYNC_IDS,
            KEY_PENDING_MIRROR_FUTURE_ONLY_IDS
        )
        // Round 14 P2-7: every set + value in ONE editor commit.
        synchronized(registryLock) {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            for (key in keys) {
                if (keepPendingDelete &&
                    key == KEY_PENDING_DELETE_SYNC_IDS
                ) {
                    continue
                }
                val set = readStringSet(context, key)
                if (set.remove(pendingEntry(groupId, userId))) {
                    editor.putStringSet(key, set)
                }
            }
            // Self-leave of this user and owner-removals of
            // this user (entry "groupId|targetUid" or
            // "groupId|targetUid|actorUid").
            if (!keepPendingLeave) {
                val leaveSet = readStringSet(
                    context, KEY_PENDING_LEAVE_SYNC_IDS
                )
                if (leaveSet.remove(pendingEntry(groupId, userId))) {
                    editor.putStringSet(
                        KEY_PENDING_LEAVE_SYNC_IDS, leaveSet
                    )
                }
            }
            val removeSet = readStringSet(
                context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS
            )
            if (removeSet.removeAll {
                    it == "$groupId|$userId" ||
                        it.startsWith("$groupId|$userId|")
                }
            ) {
                editor.putStringSet(
                    KEY_PENDING_OWNER_REMOVE_SYNC_IDS, removeSet
                )
            }
            val reducePrefix = "$groupId|$userId|"
            val reduceSet = readStringSet(
                context, KEY_PENDING_HISTORY_REDUCE_IDS
            )
            if (reduceSet.removeAll { it.startsWith(reducePrefix) }) {
                editor.putStringSet(
                    KEY_PENDING_HISTORY_REDUCE_IDS, reduceSet
                )
            }
            editor
                .remove(KEY_PENDING_RENAME_NAME_PREFIX + groupId + "|" + userId)
                .remove(KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX + groupId + "|" + userId)
                .remove(KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX + groupId + "|" + userId)
                .remove(KEY_PENDING_OWNER_VALUE_PREFIX + groupId + "|" + userId)
            if (!editor.commit()) {
                Log.w(
                    LOG_TAG,
                    "Pending ops clear commit failed for $groupId"
                )
            }
        }
    }

    /**
     * Round 6 Area B P2 (local delete per-user, reversible):
     * the deleted marker is USER-KEYED ("groupId|userId"; a
     * bare legacy entry is global). The old global marker +
     * registry removal meant account A's delete (or a stale
     * missing-doc read) destroyed account B's copy, ledger
     * and pending ops for the same group on this phone, and
     * blocked every later restore/merge for B. Now a delete
     * hides the group for its actor only; the registry copy
     * and other accounts' state survive, and clearing the
     * actor's marker (delete void, rejoin) reverses it.
     * Marking also no longer wipes pending creates — a
     * creator's owed upload is exactly what a later refresh
     * must still be able to land.
     */
    private fun markGroupDeletedLocally(
        context: Context,
        groupId: String,
        userId: String = ""
    ) {
        // Round 46 Area B F2 audit: same joined
        // encoding — a separator segment hid the
        // wrong group / never matched its clear.
        if (!pendingSegmentsValid(groupId, userId.trim())) {
            return
        }
        updateStringSet(context, KEY_DELETED_GROUP_IDS) {
            it.add(pendingEntry(groupId, userId.trim()))
        }
    }

    private fun clearGroupDeletedLocally(
        context: Context,
        groupId: String,
        userId: String = ""
    ) {
        if (!pendingSegmentsValid(groupId, userId.trim())) {
            return
        }
        updateStringSet(context, KEY_DELETED_GROUP_IDS) { set ->
            if (userId.isBlank()) {
                set.removeAll { it == groupId || it.startsWith("$groupId|") }
            } else {
                // The actor's own marker and a legacy bare
                // marker (owner unknown; this account just
                // proved membership by rejoining/restoring).
                set.remove(pendingEntry(groupId, userId.trim()))
                set.remove(groupId)
            }
        }
    }

    /** Deleted for [userId] (their marker or a legacy bare one). */
    internal fun isGroupDeletedForUser(
        context: Context,
        groupId: String,
        userId: String
    ): Boolean {
        val deleted = readStringSet(context, KEY_DELETED_GROUP_IDS)
        return groupId in deleted ||
            (userId.isNotBlank() && pendingEntry(groupId, userId.trim()) in deleted)
    }

    /** Any deleted marker at all for [groupId]. */
    private fun hasAnyDeletedMarker(context: Context, groupId: String): Boolean =
        hasPendingForGroup(readStringSet(context, KEY_DELETED_GROUP_IDS), groupId)

    private fun markPendingCreateSync(context: Context, groupId: String, pending: Boolean, userId: String = "") {
        markPendingEntry(context, KEY_PENDING_CREATE_SYNC_IDS, groupId, userId, pending)
    }

    private fun markPendingInvitePublishSync(context: Context, groupId: String, pending: Boolean, userId: String = "") {
        markPendingEntry(context, KEY_PENDING_INVITE_PUBLISH_IDS, groupId, userId, pending)
    }

    /**
     * Round 8 Area B B2: entries left after an invite publish
     * lands (or the group proves gone). Publication is a
     * property of the GROUP, not of one creator: clearing
     * only the current creator's entry stranded entries keyed
     * to a previous creator (creator transfer) or legacy bare
     * forms — hasPendingGroupOps woke SyncWorker forever and
     * the old creator's refresh retried a publish that had
     * already landed, clearing the new creator's entry each
     * time and never their own. Every entry for the group
     * goes; other groups' entries stay.
     */
    internal fun remainingPendingInvitePublishEntries(
        entries: Set<String>,
        groupId: String
    ): Set<String> =
        // Round 46 Area B F2: as hasPendingForGroup.
        if (!isValidFirestoreId(groupId)) {
            entries
        } else {
            entries.filterNot { entry ->
                entry == groupId || entry.startsWith("$groupId|")
            }.toSet()
        }

    private fun clearAllPendingInvitePublish(context: Context, groupId: String) {
        // Round 46 Area B F2: prefix sweep judge.
        if (!isValidFirestoreId(groupId)) return
        updateStringSet(context, KEY_PENDING_INVITE_PUBLISH_IDS) { set ->
            val remaining = remainingPendingInvitePublishEntries(set, groupId)
            if (remaining.size == set.size) {
                false
            } else {
                set.clear()
                set.addAll(remaining)
                true
            }
        }
        // Denied-op backoff stamps are keyed per creator too
        // ("invite|groupId|creatorUid") — a stale creator's
        // stamp must not outlive the publish it backed off.
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val backoffPrefix = "${KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX}invite|$groupId|"
        val staleKeys = prefs.all.keys.filter { it.startsWith(backoffPrefix) }
        if (staleKeys.isNotEmpty()) {
            val editor = prefs.edit()
            staleKeys.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    /**
     * Round 15 Area B P2-3: pending invite-publish entries
     * for [groupId] keyed to anyone but the CURRENT creator
     * (a previous creator after a transfer, or a legacy bare
     * entry). Publication is owed by the current creator
     * alone; a superseded entry stranded forever — the new
     * creator's refresh filtered it out (entriesForUser) so
     * the publish never retried, and hasPendingGroupOps
     * woke SyncWorker for an entry nobody would ever land.
     */
    internal fun supersededPendingInvitePublishEntries(
        entries: Set<String>,
        groupId: String,
        keepUserId: String
    ): Set<String> = entries.filter { entry ->
        val (entryGroupId, owner) = parsePendingEntry(entry)
        entryGroupId == groupId && owner != keepUserId
    }.toSet()

    /** Drop superseded entries (+ their denied backoffs). */
    private fun clearSupersededPendingInvitePublish(
        context: Context,
        groupId: String,
        keepUserId: String
    ) {
        // Round 46 Area B F2: segment judge — the
        // backoff prefix sweep below must never run
        // on a separator-carrying group id.
        if (keepUserId.isBlank() ||
            !pendingSegmentsValid(groupId, keepUserId)
        ) {
            return
        }
        updateStringSet(context, KEY_PENDING_INVITE_PUBLISH_IDS) { set ->
            val superseded = supersededPendingInvitePublishEntries(
                set, groupId, keepUserId
            )
            if (superseded.isEmpty()) {
                false
            } else {
                set.removeAll(superseded)
                true
            }
        }
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val backoffPrefix =
            "${KEY_PENDING_OP_NEXT_ATTEMPT_PREFIX}invite|$groupId|"
        val keepKey = backoffPrefix + keepUserId
        val staleKeys = prefs.all.keys.filter {
            it.startsWith(backoffPrefix) && it != keepKey
        }
        if (staleKeys.isNotEmpty()) {
            val editor = prefs.edit()
            staleKeys.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    /**
     * Round 15 P2-3: mark the publish owed by the proven
     * current [creatorUserId], clearing every superseded
     * owner's entry in the same step — the obligation
     * transfers with the creator slot instead of stranding
     * under the previous creator.
     */
    private fun markPendingInvitePublishForCreator(
        context: Context,
        groupId: String,
        creatorUserId: String
    ) {
        clearSupersededPendingInvitePublish(
            context, groupId, creatorUserId
        )
        markPendingInvitePublishSync(
            context, groupId, pending = true, userId = creatorUserId
        )
    }

    private fun markPendingOwnerSync(
        context: Context,
        groupId: String,
        pending: Boolean,
        userId: String = "",
        intentBase: List<String>? = null,
        intentProposed: List<String>? = null,
        clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2: an intent uid carrying
        // ',' or '>' (any non-id shape) encoded into
        // a value the parse read back as DIFFERENT
        // owners ("a,b" one uid became two) or as
        // corrupt (intent lost, cleared no-op).
        // Refuse the whole mark — store nothing, a
        // prior owed intent stays untouched.
        val intentValue = if (pending &&
            intentBase != null && intentProposed != null
        ) {
            encodePendingOwnerIntentOrNull(
                intentBase, intentProposed
            ) ?: return
        } else {
            null
        }
        // Round 14 P2-7: entry + value in ONE editor batch.
        markPendingEntryAndValue(
            context, KEY_PENDING_OWNER_SYNC_IDS,
            KEY_PENDING_OWNER_VALUE_PREFIX, groupId, userId, pending,
            value = intentValue,
            clearLegacy = clearLegacy
        )
    }

    /**
     * Round 47 Area B F4: the one raw-length cap
     * both sides of the owner-intent encoding
     * judge by — encode refuses past it, parse
     * reads past it as corrupt. Shared so the two
     * can never drift apart again.
     */
    internal const val MAX_PENDING_OWNER_INTENT_CHARS =
        4_096

    /**
     * Round 46 Area B F2: owner-intent encode judge
     * — the exact inverse of [parsePendingOwnerIntent]:
     * every uid a possible id, each list inside the
     * parse caps, or no encoding at all. A valid
     * intent encodes byte-identically to before.
     * Pure for tests.
     * Round 47 Area B F4: the per-list caps alone
     * were NOT the inverse — 20 entries of 128-char
     * uids in EACH list (distinct inside its cap)
     * encoded to ~5.1k chars, past the parse raw
     * cap, so the stored intent read back Corrupt
     * and the retry cleared it: the owed owner
     * change was lost. The encoded length is now
     * judged against the same cap; past it the
     * whole encode refuses (null), and the caller
     * stores nothing, a prior owed intent staying
     * untouched.
     */
    internal fun encodePendingOwnerIntentOrNull(
        intentBase: List<String>,
        intentProposed: List<String>
    ): String? {
        fun encodable(ids: List<String>): Boolean =
            ids.size <= MAX_GROUP_OWNERS * 4 &&
                ids.all { isValidFirestoreId(it) } &&
                ids.distinct().size <= MAX_GROUP_OWNERS * 2
        if (!encodable(intentBase) ||
            !encodable(intentProposed)
        ) {
            return null
        }
        val encoded = intentBase.joinToString(",") +
            ">" + intentProposed.joinToString(",")
        return encoded.takeIf {
            it.length <= MAX_PENDING_OWNER_INTENT_CHARS
        }
    }

    /**
     * Round 38 Area B F5: bounded owner-intent parse.
     * The stored form is two CSV uid lists of at most
     * [MAX_GROUP_OWNERS] ids each; the old parse split
     * an unbounded raw value into unbounded entries
     * (duplicates, impossible id shapes) and fed them
     * to the merge. Raw/entry caps and id-shape checks
     * run BEFORE the split/merge; duplicates collapse.
     * A value that cannot be a stored intent reads as
     * no intent (the legacy absolute-list path), never
     * a partially-invented one. Pure for tests.
     */
    internal fun parsePendingOwnerIntent(
        raw: String
    ): Pair<List<String>, List<String>>? {
        // 2 lists x 5 uids x 128 chars + separators,
        // with generous headroom for legacy forms.
        // Round 47 Area B F4: the same cap the
        // encode judges by (one shared constant).
        if (raw.length > MAX_PENDING_OWNER_INTENT_CHARS) {
            return null
        }
        val parts = raw.split(">", limit = 2)
        if (parts.size != 2) return null
        fun parse(csv: String): List<String>? {
            if (csv.isBlank()) return emptyList()
            val entries = csv.split(",")
            if (entries.size > MAX_GROUP_OWNERS * 4) return null
            val ids = entries.map { it.trim() }
                .filter { it.isNotEmpty() }
            if (ids.any { !isValidFirestoreId(it) }) return null
            val distinct = ids.distinct()
            if (distinct.size > MAX_GROUP_OWNERS * 2) return null
            return distinct
        }
        val base = parse(parts[0]) ?: return null
        val proposed = parse(parts[1]) ?: return null
        return base to proposed
    }

    /**
     * Round 39 Area B N4: pending owner intent state.
     * [Absent] is the legacy flag with no stored value
     * (absolute-list replay, old behavior). [Corrupt]
     * is a PRESENT value that does not parse — the old
     * read collapsed it to absent, so the retry
     * replayed the stale absolute local list and
     * clobbered a concurrent owner's change. Corrupt
     * intent is cleared/no-op, never replayed.
     */
    internal sealed interface PendingOwnerIntentState {
        data object Absent : PendingOwnerIntentState
        data object Corrupt : PendingOwnerIntentState
        data class Valid(
            val intent: Pair<List<String>, List<String>>
        ) : PendingOwnerIntentState
    }

    /** Pure classification for tests. */
    internal fun classifyPendingOwnerIntent(
        raw: String?,
        present: Boolean
    ): PendingOwnerIntentState {
        if (!present) return PendingOwnerIntentState.Absent
        val parsed = raw?.let { parsePendingOwnerIntent(it) }
        return if (parsed != null) {
            PendingOwnerIntentState.Valid(parsed)
        } else {
            PendingOwnerIntentState.Corrupt
        }
    }

    private fun readPendingOwnerIntentState(
        context: Context,
        groupId: String,
        userId: String,
        allowLegacy: Boolean = false
    ): PendingOwnerIntentState {
        // Round 46 Area B F2: a non-id segment's
        // value key can alias another account's
        // intent — read as absent, never theirs.
        if (!pendingSegmentsValid(groupId, userId)) {
            return PendingOwnerIntentState.Absent
        }
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val keyedKey = pendingValueKey(
            KEY_PENDING_OWNER_VALUE_PREFIX, groupId, userId
        )
        val keyedRaw = prefs.rawPrefValue(keyedKey)
        val present: Boolean
        val valueKey: String
        when {
            keyedRaw != null -> {
                present = true
                valueKey = keyedKey
            }
            allowLegacy && userId.isNotBlank() -> {
                valueKey =
                    KEY_PENDING_OWNER_VALUE_PREFIX + groupId
                present = prefs.rawPrefValue(valueKey) != null
            }
            else -> {
                present = false
                valueKey = keyedKey
            }
        }
        val raw = if (present) {
            // Corrupt-typed raw preserves aside inside.
            prefs.safeGetStringPreserving(valueKey, null)
        } else {
            null
        }
        val state = classifyPendingOwnerIntent(raw, present)
        if (state == PendingOwnerIntentState.Corrupt &&
            raw != null
        ) {
            // Present-but-invalid string: keep a bounded
            // copy aside before the caller clears it.
            prefs.preserveCorruptRaw(
                valueKey, raw.truncateSurrogateSafe(4_096)
            )
        }
        return state
    }

    /** (intentBase, intentProposed) for a pending owner change. */
    private fun readPendingOwnerIntent(
        context: Context,
        groupId: String,
        userId: String,
        allowLegacy: Boolean = false
    ): Pair<List<String>, List<String>>? =
        (readPendingOwnerIntentState(
            context, groupId, userId, allowLegacy
        ) as? PendingOwnerIntentState.Valid)?.intent

    /**
     * Round 4 Area B P3: merge an owner-change intent onto the
     * fresh cloud base. Additions/removals are relative to the
     * list the actor saw ([intentBase]); owners another owner
     * added meanwhile survive, owners they removed stay removed
     * unless this intent re-adds them. No intent base (legacy
     * pending flag) = the proposed absolute list, old behavior.
     * Order: cloud order first, then intent additions in intent
     * order.
     */
    internal fun mergeOwnerIntent(
        cloudOwners: List<String>,
        intentBase: List<String>?,
        intentProposed: List<String>
    ): List<String> {
        val proposed = intentProposed.filter { it.isNotBlank() }.distinct()
        if (intentBase == null) return proposed
        val base = intentBase.filter { it.isNotBlank() }.distinct()
        val additions = proposed.filter { it !in base }
        val removals = base.filter { it !in proposed }.toSet()
        return (cloudOwners.filter { it.isNotBlank() }.distinct()
            .filterNot { it in removals } + additions).distinct()
    }

    /**
     * Round 5 Area B P2: compose a NEW owner change onto a
     * still-pending earlier one. Sequential offline changes
     * used to overwrite the stored intent with only the
     * latest delta (base = local list already carrying the
     * first change), so the retry merged just that delta
     * onto the cloud and silently dropped the first change
     * (add b offline, add c offline, retry wrote [a, c]).
     * The composed intent keeps the ORIGINAL base and applies
     * the new delta on top of the pending proposed list.
     */
    internal fun composeOwnerIntent(
        existingIntent: Pair<List<String>, List<String>>?,
        newBase: List<String>,
        newProposed: List<String>
    ): Pair<List<String>, List<String>> {
        if (existingIntent == null) return newBase to newProposed
        val (existingBase, existingProposed) = existingIntent
        return existingBase to mergeOwnerIntent(
            cloudOwners = existingProposed,
            intentBase = newBase,
            intentProposed = newProposed
        )
    }

    // Fix 154 (Round 10 L2-P2-2): the detail screen needs to know an
    // owner change is still unsynced, so the optimistic owner count is
    // labelled pending instead of presented as the cloud truth.
    fun isOwnerSyncPending(context: Context, groupId: String): Boolean {
        if (groupId.isBlank()) return false
        return hasPendingForGroup(readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS), groupId)
    }

    private fun markPendingJoinSync(context: Context, groupId: String, pending: Boolean, userId: String = "") {
        markPendingEntry(context, KEY_PENDING_JOIN_SYNC_IDS, groupId, userId, pending)
    }

    // Fix 179 (Round 10 L5-P3-7 follow-up): a pending leave is keyed by
    // "groupId|uid". The old bare-groupId entries could be retried by a
    // DIFFERENT account signing in later on the same phone — the retry
    // removes the CURRENT user, so a new member of the same group would
    // be kicked out by someone else's stale flag. The consumer only
    // retries entries whose uid matches the signed-in user.
    private fun pendingLeaveEntry(groupId: String, userId: String): String =
        if (userId.isBlank()) groupId else "$groupId|$userId"

    private fun markPendingLeaveSync(context: Context, groupId: String, userId: String, pending: Boolean) {
        // Round 46 Area B F2: segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return
        val entry = pendingLeaveEntry(groupId, userId)
        updateStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS) { set ->
            if (pending) {
                set.add(entry)
            } else {
                // Clear both the keyed entry and any legacy bare-groupId entry.
                var removed = set.remove(entry)
                removed = set.remove(groupId) || removed
                removed
            }
        }
    }

    // R12-A-P2-1 (Round 13): owner-removals of OTHER members live in
    // their own set, keyed "groupId|targetUid" like the pending-leave
    // set. A separate set — not a marker on the leave entry — keeps
    // the Fix 179 self-leave consumer untouched: it still only retries
    // entries whose uid == the signed-in user, and an owner-removal
    // entry can never be mistaken for a self-leave.
    // Round 2 Area B P1-3/P2-7: the entry also carries the ACTOR
    // ("groupId|targetUid|actorUid") so refresh retries only the
    // signed-in user's own removals and a demoted actor's entry can
    // be classified and cleared. Legacy "groupId|targetUid" entries
    // keep the old local-owner gate.
    private fun pendingOwnerRemoveEntry(groupId: String, targetUserId: String, actorUserId: String = ""): String = when {
        targetUserId.isBlank() -> groupId
        actorUserId.isBlank() -> "$groupId|$targetUserId"
        else -> "$groupId|$targetUserId|$actorUserId"
    }

    private fun markPendingOwnerRemoveSync(
        context: Context,
        groupId: String,
        targetUserId: String,
        pending: Boolean,
        actorUserId: String = ""
    ) {
        // Round 46 Area B F2: every segment judged —
        // a '|' target/actor stored a 4-part entry
        // the prune deleted, losing the removal.
        if (!pendingSegmentsValid(groupId, targetUserId) ||
            !(actorUserId.isBlank() ||
                isValidFirestoreId(actorUserId))
        ) {
            return
        }
        updateStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS) { set ->
            if (pending) {
                set.add(pendingOwnerRemoveEntry(groupId, targetUserId, actorUserId))
            } else {
                // Clear every form for this (group, target): keyed,
                // actor-keyed and any legacy bare-groupId entry.
                val before = set.size
                set.removeAll {
                    it == groupId || it == "$groupId|$targetUserId" ||
                        it.startsWith("$groupId|$targetUserId|")
                }
                set.size != before
            }
        }
    }

    // R12-A-P2-1 (Round 13): uids with a pending removal for each
    // group, from BOTH pending sets — the self-leave set
    // (pending_leave_sync_ids, entries "groupId|uid" created by
    // leaveGroupLocked) and the owner-remove set
    // (pending_owner_remove_sync_ids, entries "groupId|targetUid"
    // created by removeGroupMemberLocked). The merge must not re-add
    // such a member from the cloud copy while the removal has not
    // landed yet, or the member resurrects locally on the next
    // refresh / listener update / stats-push merge-back. Legacy bare
    // groupId entries carry no uid and are ignored here (the refresh
    // consumer drops them).
    private fun readPendingRemovedUserIdsByGroup(context: Context): Map<String, Set<String>> {
        val byGroup = mutableMapOf<String, MutableSet<String>>()
        val leaveEntries = readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS)
        val ownerRemoveEntries = readStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS)
        (leaveEntries + ownerRemoveEntries).forEach { entry ->
            // Owner-remove entries may carry a third actor segment.
            val parts = entry.split("|", limit = 3)
            if (parts.size < 2) return@forEach
            val groupId = parts[0]
            val uid = parts[1]
            if (groupId.isBlank() || uid.isBlank()) return@forEach
            byGroup.getOrPut(groupId) { mutableSetOf() }.add(uid)
        }
        return byGroup
    }

    // R12-A-P3-1 (Round 13): a (re)join supersedes any stale pending
    // removal for the same (group, user) — self-leave or owner-removal.
    // Without this, a leave whose cloud write failed, followed by a
    // rejoin, was undone by the next refresh retrying the stale entry.
    // Called only once the join has actually landed (cloud success) or
    // been recorded locally with a pending-join retry (offline join) —
    // never on a failed join.
    private fun clearPendingRemovalSync(context: Context, groupId: String, userId: String) {
        markPendingLeaveSync(context, groupId, userId, pending = false)
        markPendingOwnerRemoveSync(context, groupId, userId, pending = false)
    }

    private fun markPendingDeleteSync(context: Context, groupId: String, pending: Boolean, userId: String = "") {
        markPendingEntry(context, KEY_PENDING_DELETE_SYNC_IDS, groupId, userId, pending)
    }

    // Round 9 Area B P2-2: pending-delete AUX values (kind /
    // invite / members) are USER-KEYED like every other pending
    // value (pendingValueKey). Keyed by groupId only, account
    // B's delete overwrote account A's aux on the same phone —
    // A's "leave" retry then read B's kind and deleted the
    // group for everyone (or B's delete read A's "leave" and
    // only removed B). Legacy bare keys are read/cleared ONLY
    // when resolving a legacy bare pending-delete entry
    // ([allowLegacy] — its actor is unknown and the retry's
    // owner/sole-member guard has already run); a known user's
    // write/clear never touches the legacy key, which may be
    // another account's still-owed aux.
    // Round 17 Area B P3-1: aux writes COMMIT (like the
    // pending entry sets, Round 16 P3-10) — an apply()
    // aux lost to process death left the delete retry
    // without its kind/invite/members, so a "leave" could
    // retry as a full delete (or the invite never died).
    internal fun markPendingDeleteInvite(
        context: Context, groupId: String, inviteCode: String,
        userId: String = "", clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (inviteCode.isBlank()) {
            editor.remove(pendingValueKey(KEY_PENDING_DELETE_INVITE_PREFIX, groupId, userId))
            if (clearLegacy) editor.remove(KEY_PENDING_DELETE_INVITE_PREFIX + groupId)
        } else {
            editor.putString(pendingValueKey(KEY_PENDING_DELETE_INVITE_PREFIX, groupId, userId), inviteCode)
        }
        editor.commit()
    }

    internal fun readPendingDeleteInvite(
        context: Context, groupId: String,
        userId: String = "", allowLegacy: Boolean = false
    ): String {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return ""
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: corrupt-typed aux reads as
        // absent for THIS key only (raw preserved aside);
        // a present-but-corrupt keyed value must not fall
        // back to the legacy bare value, which may be
        // another account's owed aux (P2-7).
        val keyedKey = pendingValueKey(KEY_PENDING_DELETE_INVITE_PREFIX, groupId, userId)
        if (prefs.rawPrefValue(keyedKey) != null) {
            return prefs.safeGetStringPreserving(keyedKey, null).orEmpty()
        }
        return if (allowLegacy) {
            prefs.safeGetStringPreserving(KEY_PENDING_DELETE_INVITE_PREFIX + groupId, null).orEmpty()
        } else {
            ""
        }
    }

    // Fix 322 Step 11: the member list a pending group delete must clean
    // up — the group is gone locally by retry time, so the retry cannot
    // re-read its members. Persisted with the flag, cleared when the
    // retry lands. Groups deleted before 142 persisted no list, so
    // their retry reads empty and deletes the group doc only.
    // Round 39 Area B N5: pending-delete member bound.
    // A real group holds at most 10,000 members; the
    // persisted cleanup list is capped well above
    // that, distinct valid ids only — a corrupt
    // mega-set previously exhausted the delete
    // chunk rounds and the group doc never died.
    internal const val MAX_PENDING_DELETE_MEMBERS = 100_000

    /** Distinct valid ids, capped. Pure for tests. */
    internal fun boundedPendingDeleteMembers(
        memberUserIds: Collection<String>
    ): List<String> {
        val seen = LinkedHashSet<String>()
        for (uid in memberUserIds) {
            if (seen.size >= MAX_PENDING_DELETE_MEMBERS) break
            val trimmed = uid.trim()
            if (isValidFirestoreId(trimmed)) seen += trimmed
        }
        return seen.toList()
    }

    internal fun markPendingDeleteMembers(
        context: Context, groupId: String, memberUserIds: List<String>,
        userId: String = "", clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val bounded = boundedPendingDeleteMembers(memberUserIds)
        if (bounded.isEmpty()) {
            editor.remove(pendingValueKey(KEY_PENDING_DELETE_MEMBERS_PREFIX, groupId, userId))
            if (clearLegacy) editor.remove(KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId)
        } else {
            editor.putStringSet(pendingValueKey(KEY_PENDING_DELETE_MEMBERS_PREFIX, groupId, userId), bounded.toSet())
        }
        editor.commit()
    }

    internal fun readPendingDeleteMembers(
        context: Context, groupId: String,
        userId: String = "", allowLegacy: Boolean = false
    ): List<String> {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) {
            return emptyList()
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: as readPendingDeleteInvite —
        // a present-but-corrupt keyed set (raw preserved
        // aside, recovered when possible) never falls
        // back to another account's legacy member list.
        val keyedKey = pendingValueKey(KEY_PENDING_DELETE_MEMBERS_PREFIX, groupId, userId)
        if (prefs.rawPrefValue(keyedKey) != null) {
            return boundedPendingDeleteMembers(
                prefs.safeGetStringSetPreserving(keyedKey)
            )
        }
        return if (allowLegacy) {
            boundedPendingDeleteMembers(
                prefs.safeGetStringSetPreserving(
                    KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId
                )
            )
        } else {
            emptyList()
        }
    }

    internal fun markPendingDeleteKind(
        context: Context, groupId: String, kind: String,
        userId: String = "", clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (kind.isBlank()) {
            editor.remove(pendingValueKey(KEY_PENDING_DELETE_KIND_PREFIX, groupId, userId))
            if (clearLegacy) editor.remove(KEY_PENDING_DELETE_KIND_PREFIX + groupId)
        } else {
            // Round 35 Area B F1: only an explicit valid
            // "delete" is ever stored as delete; anything
            // else stores as the non-destructive "leave".
            editor.putString(
                pendingValueKey(KEY_PENDING_DELETE_KIND_PREFIX, groupId, userId),
                normalizedPendingDeleteKind(kind)
            )
        }
        editor.commit()
    }

    internal fun readPendingDeleteKind(
        context: Context, groupId: String,
        userId: String = "", allowLegacy: Boolean = false
    ): String {
        // Round 46 Area B F2: value-key segment judge.
        if (!pendingSegmentsValid(groupId, userId)) return ""
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: as readPendingDeleteInvite —
        // present-but-corrupt keyed kind never falls back
        // to a legacy kind (a wrong "leave"/delete kind
        // executes the wrong removal).
        val keyedKey = pendingValueKey(KEY_PENDING_DELETE_KIND_PREFIX, groupId, userId)
        if (prefs.rawPrefValue(keyedKey) != null) {
            return prefs.safeGetStringPreserving(keyedKey, null).orEmpty()
        }
        return if (allowLegacy) {
            prefs.safeGetStringPreserving(KEY_PENDING_DELETE_KIND_PREFIX + groupId, null).orEmpty()
        } else {
            ""
        }
    }

    /**
     * Round 35 Area B F1: a pending-delete kind judges
     * as LEAVE unless it is the explicit valid
     * "delete". A present-but-corrupt kind read as ""
     * (or invented "true" before the strict string
     * recovery) used to fall into the owner-delete
     * arm — a last-member leave whose kind corrupted,
     * with others joined meanwhile and the actor an
     * owner, deleted the whole group for everyone.
     * Unknown intent must never destroy: only an
     * explicit "delete" may delete. Pure for tests.
     */
    internal fun pendingDeleteIsLeaveKind(kind: String): Boolean =
        kind.trim() != "delete"

    internal fun normalizedPendingDeleteKind(kind: String): String =
        if (pendingDeleteIsLeaveKind(kind)) "leave" else "delete"

    internal fun getPendingDeleteSyncIdsForTest(context: Context): Set<String> =
        readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS)

    internal fun getPendingDeleteMembersForTest(
        context: Context, groupId: String, userId: String = ""
    ): List<String> =
        readPendingDeleteMembers(context, groupId, userId, allowLegacy = userId.isBlank())

    // P1-3: pending VALUE prefs are user-keyed like the entry
    // sets (prefix + groupId + "|" + userId).
    // Round 14 Area B P2-7: the legacy BARE value is another
    // account's until proven otherwise — it is read/cleared
    // ONLY when resolving a legacy bare ENTRY ([allowLegacy] /
    // [clearLegacy], the pending-delete-aux rule), never as a
    // fallback for a known user's keyed entry. The old
    // fallback let account B's retry execute (and clear)
    // account A's legacy rename/target/period/owner intent.
    private fun pendingValueKey(prefix: String, groupId: String, userId: String): String =
        if (userId.isBlank()) prefix + groupId else "$prefix$groupId|$userId"

    private fun readPendingValue(
        context: Context,
        prefix: String,
        groupId: String,
        userId: String,
        allowLegacy: Boolean = false
    ): String? {
        // Round 46 Area B F2: value-key segment judge
        // — a colliding key reads another's value.
        if (!pendingSegmentsValid(groupId, userId)) {
            return null
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: as the pending-delete aux
        // readers — a present-but-corrupt keyed value
        // (raw preserved aside) reads absent and never
        // falls back to another account's legacy value.
        val keyedKey = pendingValueKey(prefix, groupId, userId)
        if (prefs.rawPrefValue(keyedKey) != null) {
            return prefs.safeGetStringPreserving(keyedKey, null)
        }
        return if (allowLegacy && userId.isNotBlank()) {
            prefs.safeGetStringPreserving(prefix + groupId, null)
        } else {
            null
        }
    }

    /**
     * Round 14 Area B P2-7: pending ENTRY + VALUE in a single
     * editor commit under registryLock. The old pair (entry
     * apply, then value apply — and the reverse on clear) had
     * a crash window leaving an entry with no value (the
     * weekly-target retry read that as a REMOVAL) or a value
     * with no entry. [value] null while pending leaves any
     * stored value untouched (owner intent / rename name are
     * optional at mark time); clearing removes the value, and
     * the legacy bare entry+value only under [clearLegacy]
     * (or a blank [userId], which IS the legacy form).
     */
    private fun markPendingEntryAndValue(
        context: Context,
        setKey: String,
        valuePrefix: String,
        groupId: String,
        userId: String,
        pending: Boolean,
        value: String?,
        clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2: segment judge — the
        // entry AND its value key ("prefix+group|user")
        // are separator-joined; a non-id segment
        // stored a prune-doomed entry and a colliding
        // value key.
        if (!pendingSegmentsValid(groupId, userId)) return
        synchronized(registryLock) {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val set = readStringSet(context, setKey)
            if (pending) {
                set.add(pendingEntry(groupId, userId))
            } else {
                set.remove(pendingEntry(groupId, userId))
                if (clearLegacy || userId.isBlank()) set.remove(groupId)
            }
            val editor = prefs.edit().putStringSet(setKey, set)
            if (pending) {
                if (value != null) {
                    editor.putString(
                        pendingValueKey(valuePrefix, groupId, userId), value
                    )
                }
            } else {
                editor.remove(
                    pendingValueKey(valuePrefix, groupId, userId)
                )
                if (clearLegacy || userId.isBlank()) {
                    editor.remove(valuePrefix + groupId)
                }
            }
            if (!editor.commit()) {
                Log.w(
                    LOG_TAG,
                    "Pending entry+value commit failed for $groupId"
                )
            }
        }
    }

    private fun markPendingRenameSync(
        context: Context,
        groupId: String,
        newName: String?,
        pending: Boolean,
        userId: String = "",
        clearLegacy: Boolean = false
    ) {
        markPendingEntryAndValue(
            context, KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_RENAME_NAME_PREFIX, groupId, userId, pending,
            value = newName?.takeIf { it.isNotBlank() },
            clearLegacy = clearLegacy
        )
    }

    private fun readPendingRenameName(
        context: Context,
        groupId: String,
        userId: String = "",
        allowLegacy: Boolean = false
    ): String? {
        if (groupId.isBlank()) return null
        // Round 35 Area B F4: a non-String stored value
        // reads absent here (strict recovery, raw
        // preserved aside) — a Boolean/Number pending
        // rename no longer replays as the group name
        // "true"/"123" over the cloud name. The retry
        // reconstructs from the optimistic local name.
        return readPendingValue(
            context, KEY_PENDING_RENAME_NAME_PREFIX, groupId, userId,
            allowLegacy
        )
    }

    /**
     * Round 35 Area B F4: sane-name validation for a
     * stored pending rename before it replays. A
     * stored value that is blank, over the cap, or
     * carries ISO control characters was never a
     * legitimate rename — it is corrupt and must not
     * overwrite the cloud name. Null = corrupt/absent;
     * the retry reconstructs from the optimistic
     * local name instead. Pure for tests.
     * Round 36 Area B F1: the cap is 80, not 60 —
     * renameGroup truncates at 60, but canonicalGroupName
     * and the rules both accept 80, so a local/cloud
     * name of 61..80 chars is a VALID group name. The
     * old 60 cap made the reconstruct loop below
     * re-mark that same valid name, write it to the
     * cloud every refresh (bumping updatedAtMillis),
     * and never clear (the replay-validated stored
     * read was null, never equal to the landed name).
     */
    internal fun pendingRenameReplayName(
        storedName: String?
    ): String? {
        // Round 42 Area B N1: length before trim — a
        // mega stored rename is corrupt, never
        // trim-scanned whole. Padded-short preserved.
        val clean = boundedTrimmedOrNull(
            storedName, MAX_PADDED_NAME_CHARS
        ).orEmpty()
        if (clean.isEmpty() || clean.length > 80) return null
        if (clean.any { it.isISOControl() }) return null
        // Round 56 Area A F1: an invisible-only stored
        // rename is corrupt, never replayed over the
        // cloud name; embedded invisibles strip.
        return boundedCleanedNameOrNull(clean, 80)
    }

    /**
     * Round 36 Area B F1: the optimistic local name
     * sanitized INTO replay shape for reconstruction
     * — ISO controls stripped (renameGroup/decode
     * preserve them, replay rejects them, so the raw
     * local name re-marked verbatim looped forever),
     * then the canonical trim/truncate(80)/trim. A
     * valid 61..80 char name survives unmangled.
     * Null when nothing sane remains (blank / all
     * controls): the retry then clears the owed flag
     * instead of re-marking an unreplayable name.
     * Pure for tests.
     */
    internal fun reconstructedPendingRenameName(
        localName: String
    ): String? = pendingRenameReplayName(
        canonicalGroupName(
            // Round 42 Area B N1: bounded prefix
            // before the control-char filter scan.
            localName.take(MAX_PADDED_NAME_CHARS)
                .filterNot { it.isISOControl() },
            ""
        )
    )

    // P1-2: clear a pending rename only when its value is still the
    // one that just landed — a newer rename queued meanwhile keeps
    // its flag (and value) for the next retry.
    private fun clearPendingRenameIfUnchanged(
        context: Context,
        groupId: String,
        userId: String,
        landedName: String,
        allowLegacy: Boolean = false
    ) {
        if (pendingRenameReplayName(
                readPendingRenameName(context, groupId, userId, allowLegacy)
            ) == landedName
        ) {
            markPendingRenameSync(
                context, groupId, null, pending = false, userId = userId,
                clearLegacy = allowLegacy
            )
        }
    }

    // Fix 314: pending weekly-target sync — mirrors the pending-rename
    // pair above. The value is the target (null = remove); stored as a
    // string so "remove" survives (0 = remove, > 0 = the target).
    private fun markPendingWeeklyTargetSync(
        context: Context,
        groupId: String,
        target: Long?,
        pending: Boolean,
        userId: String = "",
        clearLegacy: Boolean = false
    ) {
        markPendingEntryAndValue(
            context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX, groupId, userId,
            pending,
            value = if (pending) (target ?: 0L).toString() else null,
            clearLegacy = clearLegacy
        )
    }

    /**
     * Round 14 P2-7: a MISSING/unparseable weekly-target value
     * is not a removal. "0" is the stored removal; anything
     * else unreadable means the entry outlived its value
     * (pre-fix crash window) and the intent is reconstructed
     * from the local group's optimistic target instead of
     * deleting the cloud target. Returns (target, missing).
     */
    internal fun pendingWeeklyTargetIntent(
        raw: String?,
        localTarget: Long?
    ): Pair<Long?, Boolean> {
        val value = raw?.toLongOrNull()
        // Round 36 Area B F2: shape-validate the stored
        // intent — setWeeklyTarget and the rules accept
        // only 0 (remove) or 1..100,000,000. A corrupt
        // "200000000" used to replay as intent, get
        // rules-denied, and back off forever without
        // ever reconstructing. Out-of-shape now
        // reconstructs from the optimistic local target
        // (clamped the way decode clamps it), same
        // class as the rename reconstruction.
        return if (value == null || value !in 0L..100_000_000L) {
            localTarget?.takeIf { it > 0L }
                ?.coerceAtMost(100_000_000L) to true
        } else if (raw != value.toString()) {
            // Round 37 Area B F1: a NON-CANONICAL stored
            // value ("05" / "+5" / "000") parses in-shape,
            // so missing stayed false and nothing
            // re-marked it — but the value-checked clear
            // raw-compared against "5" / "0", never
            // matched, and the target re-landed on every
            // refresh forever (updatedAt bumping, fighting
            // another owner's newer target indefinitely).
            // The parsed value IS the owed intent; report
            // it missing so the caller re-marks it in
            // canonical form, after which the clear fires.
            value.takeIf { it > 0L } to true
        } else {
            value.takeIf { it > 0L } to false
        }
    }

    private fun readPendingWeeklyTarget(
        context: Context,
        groupId: String,
        userId: String = "",
        allowLegacy: Boolean = false
    ): Long? {
        if (groupId.isBlank()) return null
        val raw = readPendingValue(
            context, KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX, groupId,
            userId, allowLegacy
        ) ?: return null
        val value = raw.toLongOrNull() ?: return null
        // Round 36 Area B F2: same shape as the intent
        // validator — an out-of-range stored target is
        // corrupt, not a newer intent to preserve.
        return value.takeIf { it in 1L..100_000_000L }
    }

    /**
     * Round 37 Area B F1: does the stored pending target
     * name the target that just landed? Parsed-value
     * compare (remove = 0), never raw-string — a
     * non-canonical "05" / "+5" / "000" queued while the
     * write was in flight is the SAME intent that
     * landed and must clear, while a different value
     * (a newer intent) stays owed. Pure for tests.
     */
    internal fun pendingWeeklyTargetClearMatches(
        raw: String?,
        landedTarget: Long?
    ): Boolean =
        raw?.toLongOrNull() == (landedTarget ?: 0L)

    // P1-2: value-checked clear (parsed compare, so
    // remove=0 is exact and non-canonical forms clear).
    private fun clearPendingWeeklyTargetIfUnchanged(
        context: Context,
        groupId: String,
        userId: String,
        landedTarget: Long?,
        allowLegacy: Boolean = false
    ) {
        val raw = readPendingValue(
            context, KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX, groupId,
            userId, allowLegacy
        )
        if (pendingWeeklyTargetClearMatches(raw, landedTarget)) {
            markPendingWeeklyTargetSync(
                context, groupId, null, pending = false, userId = userId,
                clearLegacy = allowLegacy
            )
        }
    }

    // Fix 324 Item 5: pending target-period sync — mirrors the
    // pending-weekly-target pair above. The create path omits the
    // period fields from the cloud payload (the current rules do not
    // whitelist them), so a new group's period lives locally until
    // the rules deploy; this flag carries it to the cloud then. The
    // value survives in prefs (not the registry) so a server merge
    // adopting a newer remote copy cannot lose it — the retry
    // re-applies it on top of the fresh cloud base.
    private fun markPendingTargetPeriodSync(
        context: Context,
        groupId: String,
        kind: GroupPeriodKind?,
        startDateKey: String,
        endDateKey: String,
        pending: Boolean,
        userId: String = "",
        clearLegacy: Boolean = false
    ) {
        // Round 46 Area B F2 audit: the period value
        // is joined "kind|start|end" — a separator
        // date key encoded a value its reader judges
        // corrupt. Refuse a shape the reader would
        // reject; store nothing.
        if (pending && kind != null &&
            pendingTargetPeriodIntent(
                "${kind.wireValue}|$startDateKey|$endDateKey"
            ) == null
        ) {
            return
        }
        markPendingEntryAndValue(
            context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX, groupId, userId,
            pending,
            value = if (pending && kind != null) {
                "${kind.wireValue}|$startDateKey|$endDateKey"
            } else {
                null
            },
            clearLegacy = clearLegacy
        )
    }

    /**
     * Round 36 Area B F2: shape-validate a stored
     * pending period before it replays. The writer
     * only ever stores an exact wire kind, CUSTOM
     * with a valid start<=end date range, or a
     * non-CUSTOM kind with blank keys. The old read
     * ran any garbage kind through fromWire (which
     * defaults to WEEK) and carried invalid/reversed
     * dates verbatim — a corrupt value pushed
     * WEEK+stale dates over the cloud period or was
     * rules-denied forever. Null = corrupt/absent;
     * the retry reconstructs from the optimistic
     * local period. Pure for tests.
     */
    internal fun pendingTargetPeriodIntent(
        raw: String?
    ): Triple<GroupPeriodKind, String, String>? {
        val parts = raw?.split("|") ?: return null
        if (parts.size != 3) return null
        val kind = GroupPeriodKind.entries
            .firstOrNull { it.wireValue == parts[0] }
            ?: return null
        val startKey = parts[1]
        val endKey = parts[2]
        return when (kind) {
            GroupPeriodKind.CUSTOM ->
                if (isValidGroupDateKey(startKey) &&
                    isValidGroupDateKey(endKey) &&
                    startKey <= endKey
                ) {
                    Triple(kind, startKey, endKey)
                } else {
                    null
                }
            else ->
                if (startKey.isEmpty() && endKey.isEmpty()) {
                    Triple(kind, "", "")
                } else {
                    null
                }
        }
    }

    /**
     * Round 36 Area B F2: the optimistic local period
     * sanitized INTO replay shape for reconstruction
     * — decode keeps valid stale keys on a WEEK/MONTH
     * group and blank/reversed keys on a CUSTOM one,
     * so the raw local triple re-marked verbatim
     * would fail validation again next refresh and
     * loop. Non-CUSTOM drops its keys; a CUSTOM
     * range that is not valid start<=end has no sane
     * reconstruction (null — the retry clears the
     * owed flag rather than inventing WEEK over the
     * cloud period). Pure for tests.
     */
    internal fun reconstructedPendingTargetPeriod(
        kind: GroupPeriodKind,
        startKey: String,
        endKey: String
    ): Triple<GroupPeriodKind, String, String>? =
        pendingTargetPeriodIntent(
            "${kind.wireValue}|$startKey|$endKey"
        ) ?: if (kind == GroupPeriodKind.CUSTOM) {
            null
        } else {
            Triple(kind, "", "")
        }

    private fun readPendingTargetPeriod(
        context: Context,
        groupId: String,
        userId: String = "",
        allowLegacy: Boolean = false
    ): Triple<GroupPeriodKind, String, String>? {
        if (groupId.isBlank()) return null
        val raw = readPendingValue(
            context, KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX, groupId,
            userId, allowLegacy
        ) ?: return null
        return pendingTargetPeriodIntent(raw)
    }

    // P1-2: value-checked clear for the period triple.
    private fun clearPendingTargetPeriodIfUnchanged(
        context: Context,
        groupId: String,
        userId: String,
        landed: Triple<GroupPeriodKind, String, String>,
        allowLegacy: Boolean = false
    ) {
        if (readPendingTargetPeriod(context, groupId, userId, allowLegacy) ==
            landed
        ) {
            markPendingTargetPeriodSync(
                context, groupId, null, "", "", pending = false,
                userId = userId, clearLegacy = allowLegacy
            )
        }
    }

    // P1-3: dirty entries are user-keyed like pending ops — one
    // account's unpushed taps must never be flushed/cleared by
    // another account signing in on the same phone.
    fun markGroupDirtyForSync(context: Context, groupId: String, userId: String = "") {
        if (deletionBlocked(context, userId)) return
        markPendingEntry(context, KEY_DIRTY_GROUP_SYNC_IDS, groupId, userId, pending = true)
    }

    // Fix 188 (Lane C audit, 1 Dec 2026): delta-sync baseline for group
    // member stats — mirrors Fix 144 (main counts) and Fix 186 (custom
    // counters). The stats transaction used to write the local member
    // snapshot absolutely, so two phones counting one account silently
    // dropped taps (cloud 100; A +50 → 150; B +30 offline → local 130,
    // syncs 130, B's 30 vanish — the same class Round 9 L3-P1-1 fixed
    // for main counts, which groups never got). The baseline is what
    // this phone last agreed with the server for (groupId, uid); a push
    // sends only (local − baseline) on top of the fresh cloud base the
    // transaction reads.
    private const val KEY_LAST_SYNCED_MEMBER_PREFIX = "last_synced_member_"

    // Fix 188: serialises group stats pushes for one member. Two
    // flushes (debounced + SyncWorker + close) reading the same
    // baseline and applying the same delta would double-count; taps
    // never take this lock, so counting is never blocked by a push.
    private val statsPushMutex = Mutex()

    // Round 10 Area B P2-5: serialises member_history
    // mirrors. Two concurrent mirrors (foreground flush +
    // SyncWorker/refresh retry) each fetched the doc, merged
    // their own ledger snapshot and full-set() it — the
    // slower one overwrote newer days with its stale merge
    // and cleared the owed flag the newer push still needed.
    private val mirrorMutex = Mutex()

    private fun lastSyncedMemberKey(groupId: String, userId: String): String =
        KEY_LAST_SYNCED_MEMBER_PREFIX + groupId + "|" + userId

    // Stored as "lifetime|todayCount|todayDateKey|weeklyCount|
    // weeklyDateKey|updatedAtMillis|joinedAtMillis|stampsCsv|
    // displayName" (Round 20 Area B P2: joinedAt/stamps/name
    // ride the baseline so a forged backdated joinedAt,
    // forged stamp list or Friend-name materialization is
    // detectable/restorable; the name is the remainder and
    // may itself contain '|'). Legacy 6-part rows still read
    // (joinedAt 0, no stamps, blank name).
    private fun readLastSyncedMember(context: Context, groupId: String, userId: String): GroupMemberProgress? {
        // Round 46 Area B F2 audit: the baseline key
        // is "prefix+groupId|userId" — a separator
        // segment read another member's baseline.
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(userId)
        ) {
            return null
        }
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetStringPreserving(lastSyncedMemberKey(groupId, userId), null) ?: return null
        val parts = raw.split("|")
        if (parts.size != 6 && parts.size < 9) return null
        val lifetime = parts[0].toLongOrNull() ?: return null
        val today = parts[1].toLongOrNull() ?: return null
        val weekly = parts[3].toLongOrNull() ?: return null
        val updatedAt = parts[5].toLongOrNull() ?: return null
        // Round 7 P2 (history/baseline bounds): a tampered
        // baseline must not carry overflow counts, garbage
        // date/week keys or a future stamp into delta math.
        return GroupMemberProgress(
            userId = userId,
            displayName = if (parts.size >= 9) {
                canonicalGroupName(
                    parts.drop(8).joinToString("|"), ""
                )
            } else {
                ""
            },
            todayCount = today.coerceIn(0L, 100_000_000L),
            todayDateKey = boundedDateKey(parts[2]),
            lifetimeTotalCount = lifetime.coerceIn(0L, 1_000_000_000_000L),
            weeklyCount = weekly.coerceIn(0L, 100_000_000L),
            weeklyDateKey = boundedWeeklyKey(parts[4]),
            updatedAtMillis = boundedTimestamp(updatedAt),
            joinedAtMillis = if (parts.size >= 9) {
                boundedTimestamp(parts[6].toLongOrNull() ?: 0L)
            } else {
                0L
            },
            statsPushStamps = if (parts.size >= 9) {
                boundedStatsPushStamps(
                    parts[7].split(",").filter { it.isNotEmpty() }
                )
            } else {
                emptyList()
            }
        )
    }

    /**
     * Round 20 Area B P2: encode a baseline row, preserving
     * the known joinedAt / stamps / name when [member]'s
     * stamp has not advanced past [existing] — a baseline
     * advance must never persist a forged backdated
     * joinedAt, a forged stamp list, or a synthesized
     * "Friend" name over the known truth. A stamp-advanced
     * row (this account's own later push, another device
     * included) carries its own values.
     */
    internal fun encodeLastSyncedMember(
        member: GroupMemberProgress,
        stamp: Long,
        existing: GroupMemberProgress?
    ): String {
        val advanced = existing == null ||
            member.updatedAtMillis > existing.updatedAtMillis
        // Round 21 Area B F5: identity (joinedAt / stamps /
        // name) is recorded from [member] ONLY on a stamp
        // advance (or with no existing baseline). The old
        // name rule took any non-Friend member name even
        // unadvanced, and the joinedAt fallback took the
        // member's when a LEGACY baseline (6-part, identity
        // unknown) existed — a forged name/backdated
        // joinedAt at-or-below the baseline stamp was
        // recorded as the truth later forge checks key on.
        // Unknown identity stays unknown (blank/0/empty)
        // until a stamp-advanced row proves it.
        val joinedAt = when {
            advanced && member.joinedAtMillis > 0L ->
                member.joinedAtMillis
            existing != null -> existing.joinedAtMillis
            else -> member.joinedAtMillis
        }
        val stamps = if (advanced) {
            // A synthesized zero row carries no stamps of
            // its own — never let it drop the known list.
            if (member.statsRowSynthesized &&
                existing != null &&
                existing.statsPushStamps.isNotEmpty()
            ) {
                existing.statsPushStamps
            } else {
                member.statsPushStamps
            }
        } else {
            existing?.statsPushStamps ?: member.statsPushStamps
        }.filter { stampValue ->
            stampValue.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }
        val name = when {
            !advanced && existing != null -> existing.displayName
            member.displayName.isNotBlank() &&
                member.displayName != "Friend" -> member.displayName
            existing != null && existing.displayName.isNotBlank() ->
                existing.displayName
            else -> member.displayName
        }
        return listOf(
            member.lifetimeTotalCount.toString(),
            member.todayCount.toString(),
            member.todayDateKey,
            member.weeklyCount.toString(),
            member.weeklyDateKey,
            stamp.toString(),
            joinedAt.toString(),
            stamps.joinToString(","),
            name
        ).joinToString("|")
    }

    // Only ever moves forward in updatedAtMillis: a merge adopting an
    // older server snapshot (late listener) must never drag the baseline
    // back — that would re-send an already-pushed delta and
    // double-count. Callers that advance the baseline from a merge use
    // this same guard.
    private fun writeLastSyncedMemberIfNewer(context: Context, groupId: String, member: GroupMemberProgress) {
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(member.userId)
        ) {
            return
        }
        // Round 21 F5: a synthesized zero row is absence
        // of data, never a baseline (counts/stamps wipe).
        if (member.statsRowSynthesized) return
        val existing = readLastSyncedMember(context, groupId, member.userId)
        if (existing != null && member.updatedAtMillis < existing.updatedAtMillis) return
        val raw = encodeLastSyncedMember(
            member, member.updatedAtMillis, existing
        )
        // Round 18 Area B P3-8: commit(), not apply() — a
        // process death in the apply window lost the
        // baseline advance and the next push re-sent the
        // delta (double-count). Same for Verified/clear
        // below and the daily ledger write.
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(lastSyncedMemberKey(groupId, member.userId), raw)
            .commit()
    }

    /**
     * Round 12 Area B P2-1: baseline advance to a VERIFIED
     * server row, bypassing the updatedAt guard — the
     * server row may carry an older stamp than the local
     * baseline (another device's clock) while its counted
     * fields are at-or-beyond the attempted push. Refusing
     * the advance there re-sent the delta (double-count).
     * Stamp is raised past the existing baseline so later
     * merge-advances keep their ordering guard.
     */
    private fun writeLastSyncedMemberVerified(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ) {
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(member.userId)
        ) {
            return
        }
        if (member.statsRowSynthesized) return
        val existing = readLastSyncedMember(context, groupId, member.userId)
        val stamp = maxOf(
            member.updatedAtMillis,
            (existing?.updatedAtMillis ?: 0L) + 1L
        )
        val raw = encodeLastSyncedMember(member, stamp, existing)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(lastSyncedMemberKey(groupId, member.userId), raw)
            .commit()
    }

    private fun clearLastSyncedMember(context: Context, groupId: String, userId: String) {
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(userId)
        ) {
            return
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(lastSyncedMemberKey(groupId, userId))
            .commit()
    }

    private fun clearLastSyncedMembersForGroup(context: Context, groupId: String) {
        if (!isValidFirestoreId(groupId)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prefix = KEY_LAST_SYNCED_MEMBER_PREFIX + groupId + "|"
        val editor = prefs.edit()
        var changed = false
        prefs.all.keys.forEach { key ->
            // Keyed forms AND the legacy bare form.
            if (key.startsWith(prefix) ||
                key == KEY_LAST_SYNCED_MEMBER_PREFIX + groupId
            ) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.commit()
    }

    // Fix 188: when a merge adopts the remote member for a user, the
    // baseline must advance to the adopted values — they are already on
    // the server, so the next delta must not re-send them. (Without
    // this, adopting another device's push and then tapping would
    // double-count the other device's contribution.) The timestamp
    // guard in writeLastSyncedMemberIfNewer keeps a late stale snapshot
    // from dragging the baseline back. Members the merge kept from
    // local (newer, or preserved while dirty) never advance it.
    private fun advanceBaselinesForAdoptedMembers(
        context: Context,
        groupId: String,
        local: GroupItem?,
        remote: GroupItem,
        merged: GroupItem
    ) {
        // Round 10 Area B P2-4: EVERY adoption path advances,
        // for every member — the bulk refresh used to pass
        // onlyUserId (other accounts' adopted rows kept a
        // stale baseline and double-counted on their next
        // push), a first adoption (local == null) advanced
        // nothing, and local == remote never repaired a stale
        // baseline because the row had not "changed". The
        // test is counted-field equality with the remote row:
        // the cloud already holds those values, so the
        // baseline must say so. A dirty/newer local row
        // differs in counted fields and never advances; the
        // timestamp guard keeps a late stale snapshot from
        // dragging a newer baseline back.
        merged.members.forEach { mergedMember ->
            val remoteMember = remote.members.firstOrNull { it.userId == mergedMember.userId } ?: return@forEach
            if (memberStatsEqual(mergedMember, remoteMember)) {
                // Round 19 Area B P2-1: never advance the
                // baseline onto a regressed (forged) row —
                // that would erase the evidence the stats
                // transaction's absolute restore keys on.
                val baseline = readLastSyncedMember(
                    context, groupId, mergedMember.userId
                )
                // Round 20 Area B P2/P3: never advance onto
                // a forged row (inflation / joinedAt /
                // stamps / name included) or a synthesized
                // zero row (absence of data is not a
                // baseline; it manufactured proven-zero
                // aggregates for the history mirror).
                if (!remoteMember.statsRowSynthesized &&
                    !cloudRowForgedVsBaseline(remoteMember, baseline)
                ) {
                    writeLastSyncedMemberIfNewer(context, groupId, remoteMember)
                }
            }
        }
    }

    /**
     * Dirty group ids. With [userId]: that user's entries plus
     * legacy bare ones. Without: every dirty group, whoever tapped
     * (the has-pending-work gate).
     */
    fun getDirtyGroupSyncIds(context: Context, userId: String? = null): Set<String> {
        val set = readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
        return if (userId == null) pendingGroupIdsAnyUser(set)
        else pendingGroupIdsForUser(set, userId)
    }

    fun clearGroupDirtyForSync(context: Context, groupId: String, userId: String = "") {
        // Round 46 Area B F2: the clear-all prefix
        // sweep must never run on a separator id.
        if (!isValidFirestoreId(groupId)) return
        if (userId.isBlank()) {
            // No actor known (group deleted for everyone): clear all.
            updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { set ->
                val before = set.size
                set.removeAll { it == groupId || it.startsWith("$groupId|") }
                set.size != before
            }
        } else {
            markPendingEntry(context, KEY_DIRTY_GROUP_SYNC_IDS, groupId, userId, pending = false)
        }
    }

    /**
     * Round 44 Area A F7: next group floating-tap
     * batch state, overflow-safe (bridge
     * nextUnsyncedTapState twin). A corrupt
     * Long.MAX counter + 1 wrapped negative, stored
     * it, and the threshold flush receded by a full
     * batch. Over-threshold reaches the threshold
     * on this tap; negative coerces to 0 first.
     * Returns (newCount, thresholdReached). Pure.
     */
    internal fun nextGroupFloatingTapState(
        current: Long
    ): Pair<Long, Boolean> {
        val next = current.coerceIn(
            0L, GROUP_FLOATING_BATCH_SYNC_THRESHOLD - 1L
        ) + 1L
        return if (next >= GROUP_FLOATING_BATCH_SYNC_THRESHOLD) {
            0L to true
        } else {
            next to false
        }
    }

    fun recordFloatingTapForGroupBatchSync(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val (next, reached) = nextGroupFloatingTapState(
            prefs.safeGetLongPreserving(
                KEY_GROUP_FLOATING_UNSYNCED_TAPS, 0L
            )
        )
        prefs.edit()
            .putLong(KEY_GROUP_FLOATING_UNSYNCED_TAPS, next)
            .apply()
        return reached
    }

    fun resetFloatingTapBatchCounter(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_GROUP_FLOATING_UNSYNCED_TAPS, 0L)
            .apply()
    }

    suspend fun flushDirtyGroupsToCloud(context: Context, userId: String) {
        if (userId.isBlank()) return
        if (deletionBlocked(context, userId)) return
        // Round 12 Area B P3-7: dead legacy bare dirty (no
        // registry group / no members) can never flush.
        pruneLegacyBareDirty(context)
        // P1-3: only THIS user's dirty entries (plus legacy bare).
        val dirtyIds = getDirtyGroupSyncIds(context, userId).toList()
        // R3-P2-23: only reset the floating batch counter when every dirty
        // id was actually cleared. Resetting on a failed flush meant the next
        // batch-triggered flush needed another 100 taps.
        var allFlushed = true
        dirtyIds.forEach { groupId ->
            val group = getGroupById(context, groupId)
            val isMember = group?.members?.any { it.userId == userId } == true
            if (group == null) {
                // Round 3 Area B P3-17: clear ONLY this user's dirty
                // entry. The registry copy being gone on this phone
                // does not prove another account's unpushed taps for
                // the same group are moot — the old all-users clear
                // stranded them with no flag and no retry.
                updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { set ->
                    set.remove(pendingEntry(groupId, userId))
                }
            } else if (!isMember) {
                // P1-3: not this user's group (another account's taps,
                // or this user was removed). Clear only this user's
                // keyed entry; a legacy bare entry may be another
                // account's and stays for its owner. The old code
                // cleared it here and stranded those taps.
                updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { set ->
                    set.remove(pendingEntry(groupId, userId))
                }
            } else {
                val member = group.members.firstOrNull { it.userId == userId }
                if (member != null) {
                    // Fix 187: route through pushGroupMemberSnapshotToCloud
                    // so the flag clears only when the pushed snapshot is
                    // still current — a tap landing mid-push keeps the
                    // flag (and the batch counter) instead of stranding.
                    when (pushGroupMemberSnapshotToCloud(context, userId, groupId)) {
                        GroupStatsPushOutcome.SYNCED -> {
                            clearGroupDirtyForSync(context, groupId, userId)
                            // Round 2 Area B P2-11: the background
                            // flush mirrors member_history too — the
                            // old flush pushed stats only, so other
                            // members' period/history views stayed
                            // stale until the owner opened the app
                            // and a foreground flush mirrored.
                            runCatching { mirrorMemberHistoryForGroup(context, userId, groupId) }
                                .onFailure { err ->
                                    if (err is CancellationException && err !is TimeoutCancellationException) throw err
                                }
                        }
                        // Fix 315: removed from the cloud group — the
                        // dirty flag clears (nothing left to push), the
                        // floating batch counter may reset with it.
                        GroupStatsPushOutcome.MEMBER_GONE ->
                            clearGroupDirtyForSync(context, groupId, userId)
                        GroupStatsPushOutcome.PUSHED_STALE,
                        GroupStatsPushOutcome.FAILED -> allFlushed = false
                    }
                }
            }
        }
        if (allFlushed) {
            resetFloatingTapBatchCounter(context)
        }
    }

    fun snapshotLocalGroups(context: Context): Map<String, GroupItem> {
        return readAllGroups(context).toMap()
    }

    fun restoreLocalGroupsSnapshot(context: Context, snapshot: Map<String, GroupItem>) {
        synchronized(registryLock) { writeAllGroups(context, snapshot) }
    }

    /**
     * Round 2 Area B P3-22: FULL group-store snapshot for
     * delete-account — the whole prefs file (registry, ledger,
     * baselines, dirty + pending sets/values, deleted markers),
     * not just the registry map. The old restore brought the groups
     * back with their ledgers/baselines/pending flags already
     * destroyed by the leave loop.
     */
    fun snapshotGroupStore(context: Context): Map<String, Any?> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.all.mapValues { (_, value) ->
            if (value is Set<*>) value.map { it.toString() }.toSet() else value
        }
    }

    fun restoreGroupStoreSnapshot(context: Context, snapshot: Map<String, Any?>) {
        synchronized(registryLock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit().clear()
            for ((key, value) in snapshot) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Set<*> -> editor.putStringSet(key, value.map { it.toString() }.toSet())
                    is Long -> editor.putLong(key, value)
                    is Int -> editor.putInt(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Float -> editor.putFloat(key, value)
                }
            }
            editor.commit()
        }
    }

    // Round 39 Area B N5: parsed-registry cache. The
    // registry JSON + preserved store were re-parsed
    // (and preserved entries re-deduped, each entry
    // JSONObject-parsed twice) on EVERY read — every
    // tap, every refresh arm. The cache keys on the
    // exact raw registry value, raw preserved value
    // and bare deleted set, so any write (ours or a
    // restore) misses and re-parses once; callers get
    // a copy, never the cached map itself.
    private var registryCacheKey: Triple<Any?, Any?, Set<String>>? = null
    private var registryCacheValue: Map<String, GroupItem>? = null

    private fun readAllGroups(context: Context): MutableMap<String, GroupItem> =
        synchronized(registryLock) { readAllGroupsLocked(context) }

    private fun readAllGroupsLocked(context: Context): MutableMap<String, GroupItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: a corrupt-TYPED registry
        // (not a String) used to crash here; reading it
        // as empty would let the next writeAllGroups
        // silently overwrite every group. The raw value
        // instead feeds the same preserved-entries
        // mechanism corrupt JSON already uses below —
        // set elements verbatim, anything else as its
        // string form — so no write can drop it, and a
        // later decodable entry reconciles live-wins.
        val rawValue = prefs.rawPrefValue(KEY_GROUPS_JSON)
        // Round 6 P2: only a BARE (legacy/global) deleted
        // marker hides the registry copy from every reader;
        // a per-user marker hides it in getGroupsForUser for
        // that user only — internal readers (merges, pending
        // retries, another account) still see the copy.
        val deleted = readStringSet(context, KEY_DELETED_GROUP_IDS)
            .filterTo(mutableSetOf()) { "|" !in it }
        val cacheKey = Triple(
            rawValue,
            prefs.rawPrefValue(KEY_GROUPS_JSON_PRESERVED_RAW),
            deleted.toSet()
        )
        if (registryCacheKey == cacheKey) {
            registryCacheValue?.let { return LinkedHashMap(it) }
        }
        val corruptTypedEntries: List<String> = when (rawValue) {
            null, is String -> emptyList()
            is Set<*> -> rawValue.map { it.toString() }
                .filter { it.isNotBlank() }
            else -> listOf(rawValue.toString())
        }
        val raw = (rawValue as? String).orEmpty()
        // Round 35 Area B F3: a blank registry must not
        // skip preserved-store reconciliation — the old
        // early return left decodable preserved groups
        // invisible until some unrelated write re-emitted
        // them, and never deduped/expanded the store.
        val existingPreserved = readPreservedRawEntries(context)
        if (raw.isBlank() && corruptTypedEntries.isEmpty() &&
            existingPreserved.isEmpty()
        ) {
            registryCacheKey = cacheKey
            registryCacheValue = emptyMap()
            return linkedMapOf()
        }
        val result = linkedMapOf<String, GroupItem>()
        // R3-P2-20: entries that fail to decode are preserved verbatim (see
        // KEY_GROUPS_JSON_PRESERVED_RAW) instead of being silently dropped —
        // otherwise the next writeAllGroups rewrote the registry from this
        // partial map and permanently deleted those groups.
        val unparseable = corruptTypedEntries.toMutableList()
        runCatching {
            val array = JSONArray(raw)
            // Round 39 Area B N5: examined/live/
            // unparseable bounds — a corrupt mega-
            // registry was decoded entry by entry on
            // every read. Duplicate/deleted ids skip
            // the decode; distinct live groups cap at
            // MAX_REGISTRY_GROUPS and further decodable
            // entries ride the preserved store instead
            // of being dropped; entries past the
            // examined bound preserve a bounded sample
            // aside before any write can erase them.
            val examinedCap = MAX_REGISTRY_GROUPS * 16
            for (i in 0 until minOf(array.length(), examinedCap)) {
                val obj = array.optJSONObject(i)
                if (obj == null) {
                    if (unparseable.size <
                        MAX_PRESERVED_REGISTRY_ENTRIES
                    ) {
                        array.optString(i)
                            ?.takeIf { it.isNotBlank() }
                            ?.let { unparseable.add(it) }
                    }
                    continue
                }
                val rawId = (obj.opt("id") as? String)?.trim()
                if (rawId != null &&
                    (rawId in result || rawId in deleted)
                ) {
                    continue
                }
                val group = decodeGroupJson(obj)
                if (group == null) {
                    if (unparseable.size <
                        MAX_PRESERVED_REGISTRY_ENTRIES
                    ) {
                        unparseable.add(obj.toString())
                    }
                    continue
                }
                if (group.id !in deleted && group.id !in result) {
                    // Round 14 P2-5: first occurrence wins —
                    // writeAllGroups emits live groups first
                    // and preserved entries after, so a
                    // preserved duplicate that decodes again
                    // must never overwrite the live copy.
                    if (result.size < MAX_REGISTRY_GROUPS) {
                        result[group.id] = group
                    } else if (unparseable.size <
                        MAX_PRESERVED_REGISTRY_ENTRIES
                    ) {
                        unparseable.add(obj.toString())
                    }
                }
            }
            if (array.length() > examinedCap) {
                prefs.preserveCorruptRaw(
                    KEY_GROUPS_JSON,
                    "beyond-scan registry entries=" +
                        array.length()
                )
            }
        }.onFailure { err ->
            // The whole array is corrupt: preserve the entire raw string.
            if (raw.isNotBlank()) unparseable.add(raw)
            Log.w(LOG_TAG, "Groups registry JSON is corrupt; preserving it verbatim instead of dropping all groups.", err)
        }
        // Round 35 Area B F3: a preserved entry that NOW
        // decodes (written by a version that could not, or
        // stranded by a blank/corrupt registry) is a real
        // group — surface it on this read instead of
        // waiting for a write to re-emit it into the
        // registry array. Live registry copies and bare
        // deleted markers still win; the reconciliation
        // below then drops it from the preserved store.
        // Whole-array preserved strings expand first so
        // their decodable groups surface on this read too.
        val expandedPreserved = dedupePreservedRegistryEntries(
            existingPreserved, result.keys
        )
        for (entry in expandedPreserved) {
            if (result.size >= MAX_REGISTRY_GROUPS) break
            val obj = runCatching { JSONObject(entry) }
                .getOrNull() ?: continue
            val group = decodeGroupJson(obj) ?: continue
            if (group.id !in deleted && group.id !in result) {
                result[group.id] = group
            }
        }
        // Round 14 Area B P2-5: reconcile the preserved store
        // on every read — dedupe by group id (live copy wins,
        // so a preserved duplicate can neither overwrite nor
        // resurrect a live group after it is removed), and
        // expand a whole-array preserved string into its
        // entries (the old write path JSONObject()-parsed it,
        // failed, and silently dropped every group in it).
        if (existingPreserved.isNotEmpty() || unparseable.isNotEmpty()) {
            val merged = dedupePreservedRegistryEntries(
                existingPreserved + unparseable, result.keys
            )
            if (merged != existingPreserved) {
                val editor = prefs.edit()
                if (merged.isEmpty()) {
                    editor.remove(KEY_GROUPS_JSON_PRESERVED_RAW)
                } else {
                    val arr = JSONArray()
                    merged.forEach { arr.put(it) }
                    editor.putString(
                        KEY_GROUPS_JSON_PRESERVED_RAW, arr.toString()
                    )
                }
                editor.apply()
            }
            if (unparseable.isNotEmpty()) {
                Log.w(LOG_TAG, "Groups registry has ${unparseable.size} unparseable entries; preserved verbatim, not deleted.")
            }
        }
        // Round 39 N5: cache under the CURRENT raw
        // values (the reconcile above may have just
        // rewritten the preserved store).
        registryCacheKey = Triple(
            prefs.rawPrefValue(KEY_GROUPS_JSON),
            prefs.rawPrefValue(KEY_GROUPS_JSON_PRESERVED_RAW),
            deleted.toSet()
        )
        registryCacheValue = LinkedHashMap(result)
        return result
    }

    /** Group id inside a preserved raw entry, or null. */
    internal fun preservedEntryGroupId(rawEntry: String): String? =
        runCatching {
            // Round 38 Area B F1: string-only id — a
            // numeric id coerced to "123" could dedupe
            // this preserved entry away against a live
            // group it never named.
            (JSONObject(rawEntry).opt("id") as? String)?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 128 }
        }.getOrNull()

    /**
     * Round 14 P2-5: preserved-entry reconciliation. A
     * whole-array entry (the corrupt-registry preserve)
     * expands to its elements; exact duplicates collapse;
     * entries whose id is LIVE drop (live wins — never
     * overwrite/resurrect); duplicate ids keep the LAST
     * observation; id-less entries keep verbatim.
     */
    // Round 39 Area B N5: registry bounds. A user
    // holds at most 5 groups; even many accounts on
    // one phone stay far below these caps. They bound
    // a corrupt mega-registry/preserved store that
    // was re-parsed whole on every read/write.
    internal const val MAX_REGISTRY_GROUPS = 512
    internal const val MAX_PRESERVED_REGISTRY_ENTRIES = 512
    internal const val MAX_PRESERVED_REGISTRY_CHARS = 2_000_000

    internal fun dedupePreservedRegistryEntries(
        entries: List<String>,
        liveGroupIds: Set<String>
    ): List<String> {
        // Round 39 N5: expansion is scan-bounded and
        // each entry's id is parsed ONCE (the old code
        // JSONObject-parsed every entry twice per
        // dedupe, and readAllGroups deduped twice).
        val expanded = mutableListOf<String>()
        for (entry in entries) {
            if (expanded.size >=
                MAX_PRESERVED_REGISTRY_ENTRIES * 4
            ) {
                break
            }
            val trimmed = entry.trim()
            if (trimmed.startsWith("[")) {
                val elements = runCatching {
                    val array = JSONArray(trimmed)
                    buildList {
                        for (i in 0 until minOf(
                            array.length(),
                            MAX_PRESERVED_REGISTRY_ENTRIES * 4
                        )) {
                            val obj = array.optJSONObject(i)
                            if (obj != null) {
                                add(obj.toString())
                            } else {
                                array.optString(i)
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { add(it) }
                            }
                        }
                    }
                }.getOrDefault(listOf(entry))
                expanded += elements
            } else {
                expanded += entry
            }
        }
        val idsByIndex = expanded.map { preservedEntryGroupId(it) }
        val lastIndexById = HashMap<String, Int>()
        idsByIndex.forEachIndexed { index, id ->
            if (id != null) lastIndexById[id] = index
        }
        val seenExact = HashSet<String>()
        val deduped = expanded.filterIndexed { index, entry ->
            val id = idsByIndex[index]
            when {
                id != null && id in liveGroupIds -> false
                id != null && lastIndexById[id] != index -> false
                else -> seenExact.add(entry)
            }
        }
        // Cap keeping the LAST observations (newest
        // preserved state), total chars bounded too.
        val keptReversed = mutableListOf<String>()
        var keptChars = 0
        for (entry in deduped.asReversed()) {
            if (keptReversed.size >=
                MAX_PRESERVED_REGISTRY_ENTRIES
            ) {
                break
            }
            if (keptChars + entry.length >
                MAX_PRESERVED_REGISTRY_CHARS &&
                keptReversed.isNotEmpty()
            ) {
                continue
            }
            keptReversed += entry
            keptChars += entry.length
        }
        return keptReversed.asReversed()
    }

    private fun readPreservedRawEntries(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: a corrupt-TYPED preserved
        // store read as empty let writeAllGroups REMOVE
        // the key, destroying the preserved groups it
        // exists to keep. Its raw form returns as
        // preserved entries instead, so every write
        // re-emits it verbatim.
        val rawValue = prefs.rawPrefValue(KEY_GROUPS_JSON_PRESERVED_RAW)
            ?: return emptyList()
        if (rawValue !is String) {
            return when (rawValue) {
                is Set<*> -> rawValue.map { it.toString() }
                    .filter { it.isNotBlank() }
                else -> listOf(rawValue.toString())
                    .filter { it.isNotBlank() }
            }
        }
        val raw = rawValue
        if (raw.isBlank()) return emptyList()
        // Round 35 Area B F3: a preserved store holding
        // invalid JSON (a String, so the corrupt-typed
        // arm above missed it) read as EMPTY, and the
        // next writeAllGroups removed the key —
        // destroying the preserved groups it exists to
        // keep. The whole raw string returns as one
        // preserved entry instead: dedupe keeps it
        // verbatim (or expands it if it is a decodable
        // array/object), and every write re-emits it
        // under the preserved key, never silently drops.
        return runCatching {
            val arr = JSONArray(raw)
            // Round 39 N5: bounded preserved scan; the
            // dedupe keep bound is far below this.
            if (arr.length() >
                MAX_PRESERVED_REGISTRY_ENTRIES * 4
            ) {
                prefs.preserveCorruptRaw(
                    KEY_GROUPS_JSON_PRESERVED_RAW,
                    "beyond-scan preserved entries=" +
                        arr.length()
                )
            }
            buildList {
                for (i in 0 until minOf(
                    arr.length(),
                    MAX_PRESERVED_REGISTRY_ENTRIES * 4
                )) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }.getOrDefault(listOf(raw))
    }

    private fun writeAllGroups(context: Context, groups: Map<String, GroupItem>) {
        val array = JSONArray()
        // Round 39 N5: live registry cap, newest first
        // (read cap mirrors this).
        val writtenGroups = groups.values
            .sortedByDescending { it.updatedAtMillis }
            .take(MAX_REGISTRY_GROUPS)
        writtenGroups.forEach { group ->
            array.put(encodeGroupJson(group))
        }
        // R3-P2-20: re-emit preserved unparseable entries so a write never
        // deletes groups the reader could not decode.
        // Round 14 P2-5: deduped against the LIVE ids (live
        // wins), whole-array entries expanded, id-less entries
        // re-emitted as string elements the reader preserves
        // again — never silently dropped by a failed
        // JSONObject() parse. Registry + pruned preserved
        // store land in ONE editor batch.
        val preserved = dedupePreservedRegistryEntries(
            readPreservedRawEntries(context),
            writtenGroups.mapTo(mutableSetOf()) { it.id }
        )
        preserved.forEach { rawEntry ->
            val obj = runCatching { JSONObject(rawEntry) }.getOrNull()
            if (obj != null) array.put(obj) else array.put(rawEntry)
        }
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROUPS_JSON, array.toString())
        if (preserved.isEmpty()) {
            editor.remove(KEY_GROUPS_JSON_PRESERVED_RAW)
        } else {
            val preservedArr = JSONArray()
            preserved.forEach { preservedArr.put(it) }
            editor.putString(
                KEY_GROUPS_JSON_PRESERVED_RAW, preservedArr.toString()
            )
        }
        // Round 17 Area B P3-1: the registry COMMITs —
        // apply() left the only local copy of every group
        // (incl. an offline-created sole-creator group)
        // in the async flush window; process death there
        // lost the group the pending-create flag pointed
        // at. A failed commit is logged; the in-memory
        // prefs value still stands for this process.
        if (!editor.commit()) {
            Log.w(LOG_TAG, "Group registry commit failed")
        }
        _groupUpdates.tryEmit(Unit)
    }

    fun getGroupsForUser(context: Context, userId: String): List<GroupItem> {
        if (userId.isBlank()) return emptyList()
        return readAllGroups(context).values
            .filter { group ->
                group.members.any { it.userId == userId } &&
                    !isGroupDeletedForUser(context, group.id, userId)
            }
            .sortedByDescending { it.createdAtMillis }
    }

    /**
     * Round 6 Area B P3 (hub counting): slots this user
     * actually occupies on the local counting set (pending
     * deletes/leaves excluded) — the hub/home cards counted
     * raw list size, so a group on its way out still showed
     * the slot used and blocked create/join in the UI.
     */
    fun groupSlotCountForUser(context: Context, userId: String): Int =
        if (userId.isBlank()) 0
        else groupIdsCountingTowardLimit(context, userId, "", null).size

    // Fix 320 (9 Dec 2026): the per-group daily ledger. Every count
    // added or reduced INSIDE a group lands here under (userId,
    // groupId, dateKey); the personal (main) Durood history never
    // does, so a group can never show a member's main Durood. Same
    // SharedPreferences file as the groups registry (no third storage
    // system); corrupt ledger JSON is ignored, never the groups
    // registry.
    // Fix 324 Item 1 (10 Dec 2026): the ledger is scoped PER USER.
    // Before this fix it keyed by groupId only, so two accounts on
    // one phone shared ONE ledger — a second account joining a group
    // mirrored the first account's days as its own (the 9 Dec "21"
    // leak, R1). Stored shape is now
    // {userId: {groupId: {dateKey: count}}}. A stored ledger in the
    // OLD shape ({groupId: {dateKey: count}}) is dropped on first
    // read — its days cannot be attributed to any user. Older days
    // survive in the member_history docs and return to the self view
    // via the Item 2 fallback; the mirror preserves pre-cutover doc
    // days (see pushMemberHistoryForGroup) so the drop never wipes
    // the cloud doc before the Item 2 cleanup.
    private const val KEY_GROUP_DAILY_LEDGER_JSON = "group_daily_ledger_json"
    // Fix 324 Item 1: first date (yyyy-MM-dd) the per-user ledger ran
    // on this phone. Doc days BEFORE this date are preserved by the
    // mirror (they predate per-user scoping); doc days on/after it
    // come from the ledger only.
    private const val KEY_GROUP_LEDGER_SCOPED_SINCE = "group_ledger_scoped_since"

    /**
     * This user's group-only days for one group (dateKey -> count).
     * Round 11 Area B P3-7: future days are excluded HERE
     * (display / mirror / sanitize consumers), not at storage
     * read — the old read-drop meant the next whole-ledger
     * rewrite erased a future day (clock skew / restored
     * ledger) for good, even after that day arrived.
     */
    fun readGroupDailyLedgerForGroup(context: Context, groupId: String, userId: String): Map<String, Long> {
        if (groupId.isBlank() || userId.isBlank()) return emptyMap()
        val todayKey = LocalDate.now().toString()
        return readGroupDailyLedger(context)[userId]?.get(groupId)
            ?.filterKeys { it <= todayKey }
            ?: emptyMap()
    }

    /**
     * Round 12 Area B P3-4: the ledger day cap, newest-first.
     * The old caps took the first 4,000 JSON keys / map
     * entries in arbitrary order — a restored or clock-skewed
     * ledger could keep ancient (or far-future) days and
     * drop the newest real ones. Non-future days keep the
     * newest 4,000 (the rules' history cap); future days
     * (clock skew, preserved in storage per Round 11 P3-7)
     * keep the SOONEST 4,000 separately, so a pile of future
     * days can never crowd out real history, and the days
     * that arrive first are the ones that survive.
     */
    internal fun capLedgerDays(
        days: Map<String, Long>,
        todayKey: String = LocalDate.now().toString()
    ): Map<String, Long> {
        val valid = days.filter { (dateKey, count) ->
            isValidGroupDateKey(dateKey) && count in 1L..100_000_000L
        }
        if (valid.size <= 4_000) return valid
        val past = valid.filterKeys { it <= todayKey }
            .entries.sortedByDescending { it.key }.take(4_000)
        val future = valid.filterKeys { it > todayKey }
            .entries.sortedBy { it.key }.take(4_000)
        return (past + future).associate { it.key to it.value }
    }

    /** True when storage holds future (not-yet-arrived) ledger days. */
    internal fun hasFutureLedgerDays(
        context: Context,
        groupId: String,
        userId: String,
        todayKey: String = LocalDate.now().toString()
    ): Boolean =
        readGroupDailyLedger(context)[userId]?.get(groupId)
            ?.keys?.any { it > todayKey } == true

    // Fix 322 Step 7: whole-ledger snapshot for backup export (a safe
    // copy — callers must not mutate the stored ledger through it).
    // Fix 324 Item 1: scoped to the exporting user — an old backup
    // (written unscoped) restores into the restoring user's scope.
    fun getGroupDailyLedgerSnapshot(context: Context, userId: String): Map<String, Map<String, Long>> {
        if (userId.isBlank()) return emptyMap()
        return readGroupDailyLedger(context)[userId]?.mapValues { it.value.toMap() } ?: emptyMap()
    }

    /**
     * First date (yyyy-MM-dd) the per-user ledger ran on this phone.
     * Recorded once, on first read under the scoped code (upgrade day
     * for existing installs, install day for fresh ones).
     */
    fun getLedgerScopedSinceDate(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 34 Area B F1: corrupt-typed reads absent
        // (raw preserved aside); a recovered non-date
        // must not pose as the cutover date either.
        val existing = prefs.safeGetStringPreserving(
            KEY_GROUP_LEDGER_SCOPED_SINCE, null
        )
        if (!existing.isNullOrBlank() &&
            isValidGroupDateKey(existing)
        ) {
            return existing
        }
        val today = LocalDate.now().toString()
        prefs.edit().putString(KEY_GROUP_LEDGER_SCOPED_SINCE, today).apply()
        return today
    }

    // Fix 321 (9 Dec 2026): one-time seeding — counts added on the old
    // build (before the ledger existed) live only in members[].todayCount
    // (e.g. the owner's 9 group counts added on code 139, which show as
    // This week 0 because the ledger starts empty). On the first mirror
    // push of the new build, seed today's ledger entry from it.
    // Fix 322 Step 5: seed the MISSING DELTA, not only when the entry
    // is absent — a mixed day (old-build counts + new-build taps) used
    // to skip seeding entirely, so the old-build counts never entered
    // the ledger/history and the This-week total visibly dropped after
    // load. todayCount is group-only (group taps only — see
    // adjustMainGroupCountLocked), so taking the max can never launder
    // personal counts — BUT only now that the ledger is scoped per
    // user (Fix 324 Item 1): on the shared ledger the seed's
    // "group-only" claim was false, because the entry it raised
    // belonged to whichever account mirrored next. Idempotent: only
    // raises the entry to todayCount, never lowers it, so nothing
    // double-counts.
    fun seedGroupDailyLedgerTodayIfMissing(
        context: Context,
        groupId: String,
        group: GroupItem,
        userId: String,
        todayDateKey: String = LocalDate.now().toString()
    ) {
        if (groupId.isBlank() || userId.isBlank()) return
        val member = group.members.firstOrNull { it.userId == userId } ?: return
        if (member.todayDateKey != todayDateKey) return
        // Round 13 Area B P2 (seed guard): an explicit
        // reduction owed for today caps the seed — the member
        // row may still carry the pre-reduction todayCount
        // (stale merge), and seeding from it raised the
        // ledger back over the reduced value, undoing the
        // reduction before the mirror ever saw it.
        val reduceTarget = readPendingHistoryReduceDays(
            context, groupId, userId
        )[todayDateKey]
        val todayCount = if (reduceTarget != null) {
            minOf(member.todayCount, reduceTarget)
        } else {
            member.todayCount
        }
        if (todayCount <= 0L) return
        // Registry-lock fix: the ledger RMW must not race a tap's
        // ledger adjust (same prefs JSON) — see registryLock.
        synchronized(registryLock) {
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        val days = userLedger.getOrPut(groupId) { linkedMapOf() }
        val existing = days[todayDateKey] ?: 0L
        if (todayCount <= existing) return
        days[todayDateKey] = todayCount.coerceAtMost(MAX_GROUP_DAY_COUNT)
        writeGroupDailyLedger(context, ledger)
        }
    }

    /**
     * Round 37 Area B F5: the legacy (pre-scoping) ledger
     * child shape — {groupId: {dateKey: count}}, a numeric
     * value under a date key. Those days are intentionally
     * unattributable to any user and stay dropped (Fix 324
     * Item 1); every OTHER non-object bucket entry is
     * corrupt scoped data and is preserved aside instead
     * of being silently erased by the next whole-ledger
     * write. Pure for tests.
     */
    internal fun isLegacyLedgerNumericDayChild(
        childKey: String,
        rawValue: Any?
    ): Boolean =
        rawValue is Number && isValidGroupDateKey(childKey)

    /**
     * Round 38 Area B F5: bounded repr of a corrupt
     * ledger value for the preserved-aside copy. A
     * huge string / nested object was stringified
     * verbatim into up to 1,000 preserved entries and
     * joined per read. Scalars keep a truncated form
     * with their true length; containers keep only
     * their shape — the preserved copy is a bounded
     * record, never a second mega-ledger. Pure.
     */
    internal fun boundedLedgerCorruptRepr(raw: Any?): String =
        when (raw) {
            null -> "null"
            is String ->
                if (raw.length <= 256) {
                    raw
                } else {
                    raw.truncateSurrogateSafe(256) +
                        "<truncated len=${raw.length}>"
                }
            is Number, is Boolean -> raw.toString()
            is JSONObject -> "<object keys=${raw.length()}>"
            is JSONArray -> "<array length=${raw.length()}>"
            else -> raw.toString().truncateSurrogateSafe(256)
        }

    // Shape: userId -> groupId -> dateKey -> count.
    private fun readGroupDailyLedger(context: Context): MutableMap<String, MutableMap<String, MutableMap<String, Long>>> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Fix 324 Item 1: record the cutover date on first read under
        // the scoped code (see getLedgerScopedSinceDate).
        getLedgerScopedSinceDate(context)
        val raw = prefs.safeGetStringPreserving(KEY_GROUP_DAILY_LEDGER_JSON, null).orEmpty()
        if (raw.isBlank()) return linkedMapOf()
        val result = linkedMapOf<String, MutableMap<String, MutableMap<String, Long>>>()
        // Round 36 Area B F5: day entries that cannot
        // be recovered (corrupt-typed / out-of-range
        // values, invalid date keys) are collected and
        // preserved aside below — every ledger write
        // rewrites the whole JSON, so dropping them
        // here erased them silently on the next tap.
        val unrecoverableDays = mutableListOf<String>()
        var unrecoverableChars = 0
        // Round 39 Area B N1: beyond-scan valid buckets
        // get a priority preserved note — corrupt-entry
        // notes must not crowd it out of the bounded
        // preserved copy.
        var beyondScanNote: String? = null
        fun noteBeyondScan(where: String, sampleKey: String) {
            if (beyondScanNote == null) {
                beyondScanNote =
                    "beyond-scan $where sample=" +
                    sampleKey.truncateSurrogateSafe(256)
            }
        }
        fun noteUnrecoverableDay(entry: () -> String) {
            // Bounded: a corrupt mega-ledger must not
            // build an unbounded preserved copy per read
            // (the entry string is built only under cap).
            // Round 38 Area B F5: per-entry AND total
            // size caps, not just a count cap — 1,000
            // huge-string entries joined to megabytes.
            if (unrecoverableDays.size < 1_000 &&
                unrecoverableChars < 65_536
            ) {
                val bounded = entry()
                    .truncateSurrogateSafe(512)
                unrecoverableDays += bounded
                unrecoverableChars += bounded.length + 1
            }
        }
        runCatching {
            val root = JSONObject(raw)
            val topKeys = root.keys()
            var userBuckets = 0
            // Round 38 Area B F5: the scan cap counts
            // EVERY bucket examined — the old loop only
            // counted non-empty object buckets, so an
            // unbounded run of non-object / empty
            // buckets was scanned on every read.
            // Round 39 Area B N1: but the scan bound is
            // far above the keep bound (100 distinct
            // valid user buckets) — 1,000 empty/non-object
            // buckets used to crowd the real user's
            // bucket past the scan, invisible and then
            // erased by the next whole-ledger write.
            // Empty/non-object buckets never count
            // toward the keep bound; beyond-scan buckets
            // are preserved aside (noteBeyondScan).
            var topScanned = 0
            while (topKeys.hasNext() && userBuckets < 100 &&
                topScanned < 262_144
            ) {
                val topKey = topKeys.next()
                topScanned++
                val topObj = root.optJSONObject(topKey)
                if (topObj == null) {
                    // Round 37 Area B F5: a non-object user
                    // bucket ({"uid":5}) was continue-dropped
                    // with no preserve — the next whole-
                    // ledger write erased it silently. It
                    // is never a legacy shape (legacy tops
                    // are objects), so preserve it aside
                    // like an unrecoverable day.
                    noteUnrecoverableDay {
                        "$topKey=" +
                            boundedLedgerCorruptRepr(root.opt(topKey))
                    }
                    continue
                }
                // Round 6 Area B P3 (ledger mixed decode):
                // decide PER CHILD, not by the first child.
                // Scoped shape {userId:{groupId:{date:count}}}
                // has JSONObject children; a legacy bucket
                // {groupId:{date:count}} has numeric children.
                // The old first-child test let one legacy /
                // malformed numeric child nuke EVERY valid
                // scoped bucket in the file. Now numeric
                // children are skipped alone (legacy days stay
                // unattributable) and valid scoped groups
                // survive beside them.
                val groups = linkedMapOf<String, MutableMap<String, Long>>()
                val groupIds = topObj.keys()
                var groupCount = 0
                // Round 38 F5: scan cap counts non-object
                // and empty group buckets too.
                // Round 39 N1: scan far above the keep
                // bound; only groups with real days count
                // toward it (empty buckets crowded the
                // real group out before).
                var groupScanned = 0
                while (groupIds.hasNext() && groupCount < 1_000 &&
                    groupScanned < 262_144
                ) {
                    val gid = groupIds.next()
                    groupScanned++
                    val daysObj = topObj.optJSONObject(gid)
                    if (daysObj == null) {
                        // Round 37 Area B F5: a non-object
                        // group bucket ({"uid":{"gid":
                        // "corrupt"}}) was continue-dropped
                        // and erased by the next write.
                        // Preserve it aside — EXCLUDING the
                        // legacy numeric-day child
                        // ({groupId:{dateKey:count}}), whose
                        // days are intentionally
                        // unattributable and stay dropped.
                        val rawChild = topObj.opt(gid)
                        if (!isLegacyLedgerNumericDayChild(
                                gid, rawChild
                            )
                        ) {
                            noteUnrecoverableDay {
                                "$topKey|$gid=" +
                                    boundedLedgerCorruptRepr(rawChild)
                            }
                        }
                        continue
                    }
                    val days = linkedMapOf<String, Long>()
                    val dateKeys = daysObj.keys()
                    // Round 12 Area B P3-4: collect, then cap
                    // newest-first (capLedgerDays) — the old
                    // first-4,000-keys cap kept arbitrary days
                    // and could drop the newest real ones.
                    // The generous scan bound only stops a
                    // corrupt mega-JSON from looping forever.
                    var dayCount = 0
                    // Round 39 N1: invalid date keys must
                    // not crowd valid days past the scan
                    // (keep bound is capLedgerDays' 4,000
                    // past + 4,000 future).
                    while (dateKeys.hasNext() && dayCount < 262_144) {
                        val dateKey = dateKeys.next()
                        dayCount++
                        if (!isValidGroupDateKey(dateKey)) {
                            noteUnrecoverableDay {
                                "$topKey|$gid|$dateKey=" +
                                    boundedLedgerCorruptRepr(
                                        daysObj.opt(dateKey)
                                    )
                            }
                            continue
                        }
                        // Round 11 Area B P3-7 (supersedes the
                        // Round 10 P3-15 read-drop): future days
                        // (clock skew / restored ledger) are
                        // PRESERVED in storage — every ledger
                        // write rewrites the whole JSON, so
                        // dropping here erased them permanently
                        // on the next tap. They stay out of the
                        // self view / mirror via
                        // readGroupDailyLedgerForGroup's filter
                        // and sanitizeGroupMemberDays, and join
                        // the visible days when their date
                        // arrives.
                        val rawCount = daysObj.opt(dateKey)
                        // Round 36 Area B F5: integral
                        // scalars only — Number.toLong()
                        // truncated a corrupt Float 1.9 to
                        // an invented 1, and a String count
                        // dropped the day entirely. A
                        // non-integral / non-numeric value
                        // is unrecoverable: preserved aside
                        // below, never invented, never
                        // silently erased. A stored 0 is
                        // legitimate absence (the writer
                        // drops zero days), not corruption.
                        val count = integralLongOrNull(rawCount)
                        when {
                            count == null ->
                                noteUnrecoverableDay {
                                    "$topKey|$gid|$dateKey=" +
                                        boundedLedgerCorruptRepr(rawCount)
                                }
                            count in 1L..100_000_000L ->
                                days[dateKey] = count
                            count != 0L ->
                                noteUnrecoverableDay {
                                    "$topKey|$gid|$dateKey=" +
                                        boundedLedgerCorruptRepr(rawCount)
                                }
                        }
                    }
                    if (dateKeys.hasNext()) {
                        noteBeyondScan(
                            "ledger-days $topKey|$gid",
                            dateKeys.next()
                        )
                    }
                    if (days.isNotEmpty()) {
                        groups[gid] = capLedgerDays(days)
                            .toMutableMap()
                        groupCount++
                    }
                }
                if (groupIds.hasNext()) {
                    noteBeyondScan(
                        "ledger-groups $topKey", groupIds.next()
                    )
                }
                if (groups.isNotEmpty()) {
                    result[topKey] = groups
                    userBuckets++
                }
            }
            if (topKeys.hasNext()) {
                noteBeyondScan("ledger-users", topKeys.next())
            }
        }.onFailure { err ->
            // Round 34 Area B F1: preserve the corrupt
            // ledger verbatim aside — the next whole-ledger
            // write would otherwise silently overwrite the
            // only copy of the owed history.
            prefs.preserveCorruptRaw(KEY_GROUP_DAILY_LEDGER_JSON, raw)
            Log.w(LOG_TAG, "Group daily ledger JSON is corrupt; preserving it aside (groups registry untouched).", err)
        }
        if (unrecoverableDays.isNotEmpty() ||
            beyondScanNote != null
        ) {
            // Deduped inside preserveCorruptRaw, so a
            // repeat read of the same corrupt days does
            // not grow the preserved copy.
            prefs.preserveCorruptRaw(
                KEY_GROUP_DAILY_LEDGER_JSON,
                (listOfNotNull(beyondScanNote) +
                    unrecoverableDays).joinToString("\n")
            )
        }
        return result
    }

    private fun writeGroupDailyLedger(context: Context, ledger: Map<String, Map<String, Map<String, Long>>>) {
        val root = JSONObject()
        for ((userId, groups) in ledger) {
            if (groups.isEmpty()) continue
            val userObj = JSONObject()
            for ((groupId, days) in groups) {
                if (days.isEmpty()) continue
                val daysObj = JSONObject()
                for ((dateKey, count) in days) {
                    if (count > 0L) daysObj.put(dateKey, count)
                }
                if (daysObj.length() > 0) userObj.put(groupId, daysObj)
            }
            if (userObj.length() > 0) root.put(userId, userObj)
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROUP_DAILY_LEDGER_JSON, root.toString())
            // P3-8: commit — death in the apply window lost
            // the day's ledger entry (history loss).
            .commit()
    }

    /**
     * Applies [delta] to one day of one user's group ledger (clamped
     * >= 0; a day that reaches 0 drops out so the map stays small).
     * Returns the group's days map after the update. Only call while
     * holding groupWriteMutex (the adjust paths do).
     */
    private fun adjustGroupDailyLedgerLocked(
        context: Context,
        groupId: String,
        dateKey: String,
        delta: Long,
        userId: String
    ): Map<String, Long> {
        if (userId.isBlank()) return emptyMap()
        // Round 11 Area B P3-7: a future day (clock skew) is
        // written and preserved in storage; display/mirror
        // exclude it until its date arrives (see
        // readGroupDailyLedgerForGroup).
        if (!isValidGroupDateKey(dateKey)) {
            return readGroupDailyLedgerForGroup(context, groupId, userId)
        }
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        val days = userLedger.getOrPut(groupId) { linkedMapOf() }
        // Round 9 Area B P3: never store a day the ledger read
        // would drop (> MAX_GROUP_DAY_COUNT).
        val updated = ((days[dateKey] ?: 0L) + delta)
            .coerceIn(0L, MAX_GROUP_DAY_COUNT)
        if (updated > 0L) days[dateKey] = updated else days.remove(dateKey)
        // Round 12 Area B P3-4: storage cap newest-first, so
        // a tap never rewrites an over-cap ledger that the
        // next read would trim arbitrarily.
        val capped = capLedgerDays(days)
        if (capped.size != days.size) {
            days.clear()
            days.putAll(capped)
        }
        if (days.isEmpty()) userLedger.remove(groupId)
        if (userLedger.isEmpty()) ledger.remove(userId)
        writeGroupDailyLedger(context, ledger)
        return days.toMap()
    }

    /** Drops one user's ledger for one group (leave / local removal) so a later rejoin starts clean. */
    private fun clearGroupDailyLedger(context: Context, groupId: String, userId: String) {
        if (groupId.isBlank() || userId.isBlank()) return
        // Round 13 P2/P3: the reduce/future-only markers die
        // with the ledger they described.
        clearAllPendingHistoryReduceDays(context, groupId, userId)
        clearPendingMirrorFutureOnly(context, groupId, userId)
        synchronized(registryLock) {
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger[userId]
        if (userLedger != null && userLedger.remove(groupId) != null) {
            if (userLedger.isEmpty()) ledger.remove(userId)
            writeGroupDailyLedger(context, ledger)
        }
        }
    }

    /** Drops EVERY user's ledger for one group (group deleted / removed locally). */
    private fun clearGroupDailyLedgerForAllUsers(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        synchronized(registryLock) {
        val ledger = readGroupDailyLedger(context)
        var changed = false
        for (userLedger in ledger.values) {
            if (userLedger.remove(groupId) != null) changed = true
        }
        val emptiedUsers = ledger.filter { it.value.isEmpty() }.keys.toList()
        for (userId in emptiedUsers) {
            ledger.remove(userId)
            changed = true
        }
        if (changed) writeGroupDailyLedger(context, ledger)
        }
    }

    /**
     * Drops all ledger entries for one user (sign-out defence in
     * depth — Fix 324 Item 1: the next sign-in starts with a clean
     * per-user ledger; the self view falls back to the member_history
     * doc while the ledger is empty, per Item 2).
     */
    fun clearAllGroupDailyLedgersForUser(context: Context, userId: String) {
        if (userId.isBlank()) return
        synchronized(registryLock) {
            val ledger = readGroupDailyLedger(context)
            if (ledger.remove(userId) != null) writeGroupDailyLedger(context, ledger)
        }
    }

    fun getGroupById(context: Context, groupId: String): GroupItem? {
        if (groupId.isBlank()) return null
        return readAllGroups(context)[groupId]
    }

    // Fix 323 Item E: the weekly Top-3 worker needs the user's groups
    // (readAllGroups is private; this is the read-only list accessor).
    fun getAllGroups(context: Context): List<GroupItem> =
        readAllGroups(context).values.toList()

    fun upsertGroupLocally(context: Context, group: GroupItem) {
        synchronized(registryLock) {
            if (group.id in readStringSet(context, KEY_DELETED_GROUP_IDS)
                    .filter { "|" !in it }
            ) return
            val all = readAllGroups(context)
            all[group.id] = group
            writeAllGroups(context, all)
        }
    }

    /**
     * Round 6 Area B P2 (local delete per-user, reversible):
     * removing a group locally for [userId] hides it for that
     * user and drops only their member row/state — other
     * accounts on this phone keep their copy, ledger,
     * baselines and pending ops, and a later rejoin/merge
     * reverses the removal. With no [userId] (the group is
     * proven gone on the server) the registry copy goes, but
     * ledgers/baselines/pending ops are still NOT wiped for
     * every account: if the group reappears (recreated id,
     * void delete), their state is still there. A pending
     * DELETE retry always survives (P2-7).
     */
    fun removeGroupLocally(context: Context, groupId: String, userId: String = "") {
        if (groupId.isBlank()) return
        synchronized(registryLock) {
        markGroupDeletedLocally(context, groupId, userId)
        val all = readAllGroups(context)
        val local = all[groupId]
        // Round 14 Area B P2-6: the user's stale state clears
        // ALWAYS when a user is named — with no local copy the
        // old branch removed nothing, so ledger/baseline/
        // dirty/pending ops from a previous membership
        // survived and resurrected on a later rejoin (stale
        // baseline delta, ledger days, pending intent).
        if (userId.isNotBlank()) {
            clearLastSyncedMember(context, groupId, userId)
            clearGroupDailyLedger(context, groupId, userId)
            clearGroupDirtyForSync(context, groupId, userId)
            // A pending DELETE retry survives local removal
            // (P2-7), and a pending LEAVE the same way (Round 7
            // Area B P1: the unverifiable-last-member leave and
            // the NotSoleMember paths mark the leave and then
            // remove locally — clearing it silently dropped the
            // only retry that would ever remove the actor from
            // the cloud group). Round 14: kept inside the same
            // atomic clear batch, no clear-then-remark window.
            clearPendingGroupOpsForUser(
                context, groupId, userId,
                keepPendingDelete = true,
                keepPendingLeave = true
            )
            if (local == null) {
                // No registry copy to rewrite; the deleted
                // marker above + the cleared state are the
                // removal. Other accounts' copy/state stand.
                return@synchronized
            }
            val remaining = local.members.filterNot { it.userId == userId }
            if (remaining.isEmpty()) {
                all.remove(groupId)
            } else {
                val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
                    remainingMembers = remaining,
                    currentOwners = local.effectiveOwnerUserIds(),
                    currentCreatorUserId = local.creatorUserId,
                    removedUserId = userId
                )
                all[groupId] = local.copy(
                    members = remaining,
                    ownerUserIds = owners,
                    creatorUserId = creator,
                    serverTotalCount = remaining.sumOf {
                        it.lifetimeTotalCount.coerceAtLeast(0L)
                    }
                )
            }
            writeAllGroups(context, all)
        } else {
            if (all.remove(groupId) != null) {
                writeAllGroups(context, all)
            }
        }
        }
        // Round 31 Area B F1: EVERY local-removal path
        // retracts this user+group's posted Top 3 tray
        // items here, at the one choke point — the
        // discovered-removal / deletion callers (join
        // Missing / GroupNotFound, single refresh /
        // listener doc-gone, pending-join GroupNotFound,
        // pending-delete leave arms) never cancelled, so
        // the ranked names of a group the user is out of
        // stayed in the tray. Cancel is idempotent, so
        // the leave/delete callers that already cancel
        // explicitly are unharmed. A blank userId (group
        // proven gone for everyone) names no tray owner.
        if (userId.isNotBlank()) {
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, groupId, userId
                )
        }
    }

    fun upsertRemoteGroupLocally(
        context: Context,
        remote: GroupItem,
        preserveLocalMemberUserId: String? = null,
        // Round 10 Area B P1-1: stats-push merge-back only
        // (see mergeRemoteAndLocalGroup).
        pushedSnapshotMember: GroupMemberProgress? = null
    ): GroupItem {
        // Registry-lock fix: listener / single-refresh merges must not
        // clobber a tap's registry write (or be clobbered by it).
        val (mergedGroup, droppedMemberIds) =
            synchronized(registryLock) {
        val deleted = readStringSet(context, KEY_DELETED_GROUP_IDS)
        // Round 6 P2: only a bare/global marker blocks the
        // merge; a per-user marker hides the group for that
        // user (getGroupsForUser) without freezing the copy
        // for everyone else.
        if (remote.id in deleted.filter { "|" !in it }) {
            return@synchronized remote to emptyList<String>()
        }
        val all = readAllGroups(context)
        // R4-B1 residual: the single-group listener path (unlike the bulk
        // refresh, which skips pending-join groups) merged a newer server
        // copy over the local joiner before their join had synced, dropping
        // them from the group. Preserve local-only members while the join
        // is still pending.
        // P2-4: preserve ONLY the local-only members whose own
        // pending join is still owed — another account's pending
        // join must not keep a removed member alive in the merge.
        val preserveLocalOnly = pendingJoinUserIdsForGroup(context, remote.id)
        // Fix 143 (Round 9 L2-P1-3): same preservation for a pending
        // owner change — the listener/refresh merge must not revert the
        // new owner list before its cloud write lands.
        val preserveLocalOwners = hasPendingForGroup(readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS), remote.id)
        val localBefore = all[remote.id]
        // R12-A-P2-1 (Round 13): a member with a pending removal must
        // not be re-adopted from the cloud copy (see
        // mergeRemoteAndLocalGroup).
        val pendingRemovedUserIds = readPendingRemovedUserIdsByGroup(context)[remote.id].orEmpty()
        val merged = mergeRemoteAndLocalGroup(
            localBefore, remote,
            preserveLocalOnlyMemberIds = preserveLocalOnly,
            preserveLocalOwners = preserveLocalOwners,
            preserveLocalMemberUserId = preserveLocalMemberUserId,
            dirtyUserIds = dirtyUserIdsForGroup(context, remote.id),
            pendingRemovedUserIds = pendingRemovedUserIds,
            preserveLocalWeeklyTarget = hasPendingForGroup(readStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS), remote.id),
            preserveLocalTargetPeriod = hasPendingForGroup(readStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS), remote.id),
            preserveLocalName = hasPendingForGroup(readStringSet(context, KEY_PENDING_RENAME_SYNC_IDS), remote.id),
            pushedSnapshotMember = pushedSnapshotMember
        )
        if (merged != localBefore) {
            all[remote.id] = merged
            writeAllGroups(context, all)
        }
        // Fix 188: advance baselines for members adopted from the server
        // (see advanceBaselinesForAdoptedMembers) — even when the merged
        // group equals the local one, an adopted member can hide inside
        // it. Skipped when the remote is a locally-deleted group (early
        // return above).
        advanceBaselinesForAdoptedMembers(context, remote.id, localBefore, remote, merged)
        // Round 31 Area B F1: local members the merge
        // dropped (removed in the cloud, discovered by
        // the single-group listener / refresh merge —
        // no removeGroupLocally runs on this path) lose
        // their posted Top 3 tray items for this group.
        // Pending-join members are preserved by the
        // merge, so they never appear here.
        val mergedMemberIds = merged.members.mapTo(mutableSetOf()) {
            it.userId
        }
        val dropped = localBefore?.members
            ?.map { it.userId }
            ?.filter { it !in mergedMemberIds }
            .orEmpty()
        merged to dropped
        }
        droppedMemberIds.forEach { droppedUserId ->
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, remote.id, droppedUserId
                )
        }
        return mergedGroup
    }

    suspend fun createGroup(
        context: Context,
        creatorUserId: String,
        creatorDisplayName: String,
        name: String,
        type: GroupType,
        zikrName: String? = null,
        targetCount: Long = GroupLogic.DEFAULT_UNIFIED_GROUP_TARGET,
        creatorTodayCount: Long = 0L,
        creatorLifetimeTotal: Long = 0L,
        creatorWeeklyCount: Long = 0L,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        // Fix 324 Item 5 (G1): the mandatory weekly target + period.
        weeklyTargetCount: Long? = null,
        targetPeriodKind: GroupPeriodKind = GroupPeriodKind.WEEK,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            createGroupLocked(
                context = context,
                creatorUserId = creatorUserId,
                creatorDisplayName = creatorDisplayName,
                name = name,
                type = type,
                zikrName = zikrName,
                targetCount = targetCount,
                creatorTodayCount = creatorTodayCount,
                creatorLifetimeTotal = creatorLifetimeTotal,
                creatorWeeklyCount = creatorWeeklyCount,
                todayDateKey = todayDateKey,
                nowMillis = nowMillis,
                weeklyTargetCount = weeklyTargetCount,
                targetPeriodKind = targetPeriodKind,
                targetPeriodStartDateKey = targetPeriodStartDateKey,
                targetPeriodEndDateKey = targetPeriodEndDateKey
            )
        }
    }

    suspend fun createGroupLocked(
        context: Context,
        creatorUserId: String,
        creatorDisplayName: String,
        name: String,
        type: GroupType,
        zikrName: String? = null,
        targetCount: Long = GroupLogic.DEFAULT_UNIFIED_GROUP_TARGET,
        creatorTodayCount: Long = 0L,
        creatorLifetimeTotal: Long = 0L,
        creatorWeeklyCount: Long = 0L,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        weeklyTargetCount: Long? = null,
        targetPeriodKind: GroupPeriodKind = GroupPeriodKind.WEEK,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): Result<GroupItem> {
        if (deletionBlocked(context, creatorUserId)) {
            return Result.failure(deletionFailure())
        }
        // Round 14 Area B P3-2: actor fence at entry, after
        // the cloud checks, and after the push. A create
        // started for account A must not register/publish/
        // report success under account B after a switch
        // during the (slow) cloud id/code checks.
        // Round 27 Area B F2: the fence is STRICT
        // (!actorStillSignedIn). authUidMismatch let a
        // sign-out during the cloud code-check register
        // the group + pending-create signed-out (the push
        // then failed and the VM masked the success).
        // Offline signed-in is unaffected: the cached auth
        // uid still passes, so the offline local create
        // stands exactly as before.
        fun createSwitched(): Boolean =
            !actorStillSignedIn(creatorUserId)
        fun createSwitchedFailure(): Result<GroupItem> =
            Result.failure(
                IllegalStateException(
                    "Account changed — please try creating the group again."
                )
            )
        if (createSwitched()) return createSwitchedFailure()
        // Round 17 P3-3: surrogate-safe name truncation
        // at every group/zikr/member name site (plain
        // take() split emoji pairs into lone surrogates).
        // Round 56 Area A F1: judge the CLEANED name —
        // an invisible-only group/zikr name rejects
        // honestly instead of creating a nameless
        // group; embedded invisibles strip, then cap.
        val cleanName = boundedCleanedNameOrNull(name, 60)
            .orEmpty()
        if (cleanName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a group name."))
        }
        val cleanZikr = if (type == GroupType.CUSTOM_ZIKR) {
            boundedCleanedNameOrNull(zikrName, 60).orEmpty()
        } else {
            null
        }
        if (type == GroupType.CUSTOM_ZIKR && cleanZikr.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException("Enter the zikr name for this group."))
        }
        val resolvedTarget = targetCount.coerceIn(1L, 100_000_000L)
        // Fix 324 Item 5 (G1): the weekly target is MANDATORY at
        // creation for MAIN_DUROOD. Adversarial trace fix (15 Dec
        // 2026): enforce it HERE, not only in the dialog's canSubmit —
        // any other caller could create a target-less Durood group.
        // Scoped to this create entry only: old groups and backup
        // restores legitimately carry a null weekly target and never
        // pass through here. CUSTOM_ZIKR keeps the lifetime target
        // only — the weekly params are ignored for it. A custom
        // period needs a valid start..end range (start <= end, both
        // real dates).
        val resolvedWeeklyTarget: Long?
        val resolvedPeriodKind: GroupPeriodKind
        val resolvedStartKey: String
        val resolvedEndKey: String
        if (type == GroupType.MAIN_DUROOD) {
            if (weeklyTargetCount == null || weeklyTargetCount < 1L || weeklyTargetCount > 100_000_000L) {
                // Round 32 Area B F3: label follows the
                // selected period kind.
                return Result.failure(IllegalArgumentException(
                    "Enter a ${periodTargetKindLabel(targetPeriodKind).lowercase()} " +
                        "target between 1 and 100,000,000."
                ))
            }
            resolvedWeeklyTarget = weeklyTargetCount
            resolvedPeriodKind = targetPeriodKind
            if (targetPeriodKind == GroupPeriodKind.CUSTOM) {
                // Round 16 P3-7: canonical keys only — a
                // signed-year key parses but can never be
                // written to the cloud (rules regex).
                val start = if (isValidGroupDateKey(targetPeriodStartDateKey)) {
                    LocalDate.parse(targetPeriodStartDateKey)
                } else {
                    null
                }
                val end = if (isValidGroupDateKey(targetPeriodEndDateKey)) {
                    LocalDate.parse(targetPeriodEndDateKey)
                } else {
                    null
                }
                if (start == null || end == null || start.isAfter(end)) {
                    return Result.failure(IllegalArgumentException("Pick a valid start and end date for the custom target."))
                }
                resolvedStartKey = targetPeriodStartDateKey
                resolvedEndKey = targetPeriodEndDateKey
            } else {
                resolvedStartKey = ""
                resolvedEndKey = ""
            }
        } else {
            resolvedWeeklyTarget = null
            resolvedPeriodKind = GroupPeriodKind.WEEK
            resolvedStartKey = ""
            resolvedEndKey = ""
        }

        // P2-13 + Round 2 P2-14: the local registry can under-count
        // (groups joined on another device) and over-count (stale
        // copies, pending deletes/leaves) — judge the max-5 on the
        // counting set, cloud-checked where feasible. Unavailable
        // cloud = the local counting set stands.
        val cloudGroupIds = fetchCloudGroupIdsForUser(context, creatorUserId)
        if (groupIdsCountingTowardLimit(context, creatorUserId, "", cloudGroupIds).size >=
            GroupLogic.MAX_GROUPS_PER_USER
        ) {
            return Result.failure(
                IllegalStateException("You can be in at most ${GroupLogic.MAX_GROUPS_PER_USER} groups. Leave a group first.")
            )
        }

        val allGroups = readAllGroups(context)
        val existingCodes = allGroups.values.map { GroupLogic.normalizeInviteCode(it.inviteCode) }.toSet()
        var inviteCode = GroupLogic.generateInviteCode()
        while (inviteCode in existingCodes) {
            inviteCode = GroupLogic.generateInviteCode()
        }
        // R3-P2-19: local-only uniqueness is not enough — the same 6-char code
        // could already exist in Firestore (created on another device), and a
        // joiner would then land in an arbitrary one of the colliding groups.
        // Check the cloud and regenerate on a hit (bounded attempts; an
        // offline/error result proceeds with the locally-unique code).
        var cloudVerified = false
        var cloudAttempts = 0
        while (!cloudVerified && cloudAttempts < 10) {
            cloudAttempts++
            when (fetchGroupByCodeFromFirestore(context, inviteCode)) {
                is InviteLookupOutcome.NotFound -> cloudVerified = true
                is InviteLookupOutcome.Found -> {
                    // Round 15 Area B P3-6: on the LAST attempt
                    // do not mint a replacement nobody checks —
                    // the old loop exited with that unchecked
                    // code and created the group on it, exactly
                    // the collision this check exists to stop.
                    if (cloudAttempts < 10) {
                        inviteCode = GroupLogic.generateInviteCode()
                        while (inviteCode in existingCodes) {
                            inviteCode = GroupLogic.generateInviteCode()
                        }
                    }
                }
                is InviteLookupOutcome.Error -> cloudVerified = true
            }
        }
        if (!cloudVerified) {
            // Ten proven collisions in a row: fail honestly
            // instead of creating on an unchecked code. No
            // group was registered yet, nothing to roll back.
            return Result.failure(
                IllegalStateException(
                    "Could not find a free invite code — please try creating the group again."
                )
            )
        }

        val cleanMemberName = canonicalGroupName(creatorDisplayName, "Friend")
        val initialMember = GroupMemberProgress(
            userId = creatorUserId,
            displayName = cleanMemberName,
            todayCount = 0L,
            todayDateKey = todayDateKey,
            lifetimeTotalCount = 0L,
            weeklyCount = 0L,
            updatedAtMillis = nowMillis,
            joinedAtMillis = nowMillis
        )

        val group = GroupItem(
            id = "grp_${UUID.randomUUID().toString().replace("-", "").take(12)}",
            name = cleanName,
            inviteCode = inviteCode,
            type = type,
            zikrName = cleanZikr,
            targetCount = resolvedTarget,
            creatorUserId = creatorUserId,
            ownerUserIds = listOf(creatorUserId),
            members = listOf(initialMember),
            serverTotalCount = initialMember.lifetimeTotalCount,
            createdAtMillis = nowMillis,
            updatedAtMillis = nowMillis,
            // Fix 324 Item 5 (G1): the weekly target + period are set
            // on the initial GroupItem ATOMICALLY — no second
            // setWeeklyTarget call.
            weeklyTargetCount = resolvedWeeklyTarget,
            targetPeriodKind = resolvedPeriodKind,
            targetPeriodStartDateKey = resolvedStartKey,
            targetPeriodEndDateKey = resolvedEndKey,
            fieldUpdatedAtMillis = GroupFieldStamps.ALL
                .associateWith { nowMillis }
        )

        if (createSwitched()) return createSwitchedFailure()
        // P2-10: registry segment under registryLock on a fresh read —
        // the allGroups snapshot above predates the cloud code check.
        putGroupInRegistry(context, group)
        markPendingCreateSync(context, group.id, pending = true, userId = creatorUserId)
        val pushed = pushGroupToFirestoreBestEffort(context, group)
        if (createSwitched()) {
            // The group + pending-create flag are A's and stay
            // owed; B's (or no) session clears/publishes
            // nothing and hears no success. A's next refresh
            // lands it (AlreadyInCloud merge if the push
            // committed). Deleting the registry copy here
            // would destroy A's only copy when the push did
            // not land. (A sign-out BEFORE this point — e.g.
            // during the cloud code-check — never reaches
            // registration at all: the pre-registry recheck
            // above aborts with no residue.)
            return createSwitchedFailure()
        }
        if (pushed) {
            markPendingCreateSync(context, group.id, pending = false, userId = creatorUserId)
            // Groups sync: publish the invite lookup so the code
            // resolves. P2-5: a failed publish marks itself pending
            // inside writeGroupInviteBestEffort and retries on
            // refresh — the code must never stay unresolvable.
            writeGroupInviteBestEffort(context, group)
        }
        // Fix 324 Item 5: the create payload omits the period fields
        // (the current rules do not whitelist them), so the cloud doc
        // never has the period at creation — the pending-period retry
        // carries it after the rules deploy. The group itself syncs
        // normally meanwhile; only the period field lags. Only when a
        // weekly target was actually set (the dialog always sets one).
        // Round 2 Area B P3-20: a WEEK period is the cloud default
        // (missing keys = WEEK) — marking it pending made every new
        // group retry a period write the pre-deploy rules deny,
        // forever. Only a non-default period needs the retry.
        if (type == GroupType.MAIN_DUROOD && resolvedWeeklyTarget != null &&
            (resolvedPeriodKind != GroupPeriodKind.WEEK ||
                resolvedStartKey.isNotBlank() || resolvedEndKey.isNotBlank())
        ) {
            markPendingTargetPeriodSync(
                context, group.id, resolvedPeriodKind, resolvedStartKey, resolvedEndKey,
                pending = true, userId = creatorUserId
            )
        }
        if (createSwitched()) return createSwitchedFailure()
        return Result.success(group)
    }

    /**
     * Round 2 Area B P2-12: a (re)join starts clean — ledger,
     * delta baseline AND dirty flag from any previous membership
     * die here. The old join cleared only the ledger: a stale
     * baseline made the first stats push send a wrong delta
     * (reduction/double-count against the fresh member row), and a
     * stale dirty flag flushed the rejoined row against it.
     */
    private fun clearRejoinState(context: Context, groupId: String, userId: String) {
        clearGroupDailyLedger(context, groupId, userId)
        clearLastSyncedMember(context, groupId, userId)
        clearGroupDirtyForSync(context, groupId, userId)
    }

    suspend fun joinGroupByCode(
        context: Context,
        userId: String,
        displayName: String,
        rawInviteCode: String,
        userTodayCount: Long = 0L,
        userLifetimeTotal: Long = 0L,
        userWeeklyCount: Long = 0L,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            joinGroupByCodeLocked(
                context = context,
                userId = userId,
                displayName = displayName,
                rawInviteCode = rawInviteCode,
                userTodayCount = userTodayCount,
                userLifetimeTotal = userLifetimeTotal,
                userWeeklyCount = userWeeklyCount,
                todayDateKey = todayDateKey,
                nowMillis = nowMillis
            )
        }
    }

    suspend fun joinGroupByCodeLocked(
        context: Context,
        userId: String,
        displayName: String,
        rawInviteCode: String,
        userTodayCount: Long = 0L,
        userLifetimeTotal: Long = 0L,
        userWeeklyCount: Long = 0L,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 12 Area B P2-3: account switch — a join
        // started for account A must not run (lookup, tx,
        // local fallback, ledger clear) while B is signed
        // in. Transient, so the pending invite survives for
        // A's return; never permanent, never a local join.
        // Round 27 Area B F1: the fence is STRICT
        // (!actorStillSignedIn) at entry and at every
        // recheck below. authUidMismatch let a sign-out
        // during the lookup / max-5 fetch run the join
        // signed-out: the tx returned null (auth gone),
        // the local fallback appended the member, parked
        // a pending-join and clearRejoinState wiped the
        // ledger/baseline/dirty — and the already-member
        // arm cleared the pending join signed-out.
        // Offline signed-in is unaffected: the cached auth
        // uid still passes, so the offline local-join
        // fallback stands exactly as before.
        fun joinAccountSwitched(): Boolean =
            !actorStillSignedIn(userId)
        fun joinSwitchedFailure(): Result<GroupItem> = Result.failure(
            GroupJoinException(
                GroupJoinFailureKind.TRANSIENT,
                "Couldn't join group right now. Check internet and try again."
            )
        )
        if (joinAccountSwitched()) return joinSwitchedFailure()
        val code = GroupLogic.extractInviteCodeInput(rawInviteCode)
        // Round 6 Area B P2 (invalid code pending): codes are
        // exactly six alphanumeric characters (rules shape).
        // A 4/5/7+ char or punctuated code used to reach the
        // lookup, miss, and — via the local fallback — could
        // park a pending join that could never land; a
        // persisted invite with such a code never cleared.
        if (!InviteLink.isValidInviteCode(code)) {
            return Result.failure(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
            )
        }

        val allGroups = readAllGroups(context)
        val localGroup = allGroups.values.firstOrNull {
            GroupLogic.normalizeInviteCode(it.inviteCode) == code
        }
        var targetGroup: GroupItem? = null
        var foundViaCloud = false

        // Round 4 Area B P2: cloud FIRST on collision. The old
        // local-first lookup let a stale / another account's local
        // group carrying the same code win over the real cloud
        // group the invite points at — the joiner landed in the
        // wrong group (or a dead local copy) while the code was
        // valid. A cloud Found always wins. Local fallback stands
        // only where the cloud cannot prove the code.
        // Round 5 Area B P2: the NotFound fallback is restricted
        // the same way as the Error fallback. A server-confirmed
        // NotFound proves the code resolves nowhere in the
        // cloud; the only legit local target is a copy this
        // user already belongs to or has a pending create/join
        // for (own group created offline, invite unpublished).
        // An unrestricted fallback let a stale / another
        // account's local group with a colliding code absorb
        // the joiner into a dead group with a pending join
        // retrying forever, instead of the definitive
        // invalid-code answer.
        val localUsable = localGroup != null && (
            localGroup.members.any { it.userId == userId } ||
                hasPendingCreateForUser(context, localGroup.id, userId) ||
                hasPendingJoinForUser(context, localGroup.id, userId)
            )
        when (val lookup = fetchGroupByCodeFromFirestore(context, code, expectedUserId = userId)) {
            is InviteLookupOutcome.Found -> {
                foundViaCloud = true
                targetGroup = lookup.group
            }
            is InviteLookupOutcome.Error -> {
                if (localUsable) {
                    targetGroup = localGroup
                } else if (joinAccountSwitched()) {
                    // Round 27 Area B F1: signed out / switched
                    // during the lookup — never classify the
                    // denial permanent for this account.
                    return joinSwitchedFailure()
                } else {
                    return Result.failure(
                        GroupJoinException(
                            if (lookup.permanent) GroupJoinFailureKind.PERMANENT
                            else GroupJoinFailureKind.TRANSIENT,
                            lookup.message
                        )
                    )
                }
            }
            InviteLookupOutcome.NotFound -> {
                if (localUsable) {
                    targetGroup = localGroup
                } else if (joinAccountSwitched()) {
                    // Round 27 Area B F1: a definitive answer
                    // gathered across a sign-out/switch must
                    // not kill this account's pending invite;
                    // the retry as this account re-judges it.
                    return joinSwitchedFailure()
                } else {
                    return Result.failure(
                        GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
                    )
                }
            }
        }

        if (targetGroup == null) {
            return Result.failure(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
            )
        }

        // Round 13 Area B P3: recheck auth after the lookup,
        // before ANY already-member local merge/clear/success
        // below. An account switch (or, Round 27 Area B F1,
        // a sign-out) during the lookup must not merge the
        // group, clear pending join/removal/baseline/dirty,
        // or report success under the new/no session.
        // Transient: the pending invite survives.
        if (joinAccountSwitched()) return joinSwitchedFailure()
        val alreadyMember = targetGroup.members.any { it.userId == userId }
        if (alreadyMember) {
            // Fix 134 (30 Nov 2026): re-joining after clear data — the
            // user is already a member in the cloud, so there is
            // nothing to add. The join transaction used to run anyway
            // and the rules denied it (self-join requires a
            // non-member), surfacing as "couldn't join / check
            // internet". Just restore the local copy.
            // Adversarial trace fix (15 Dec 2026): the guard used to
            // require foundViaCloud, so re-entering your OWN group's
            // code (found in the local registry) fell through to the
            // denied transaction, then "succeeded" locally with a
            // pending-join flag and a CLEARED daily ledger — wiping
            // the member's group history. Already a member, local OR
            // cloud: refresh + success, NO transaction, NO ledger
            // clear, and never touch a pending-join flag that still
            // has to land the original join in the cloud.
            if (foundViaCloud) {
                // Round 4 P2: cloud-first means this branch also
                // runs for a CONTINUOUS local membership — merge
                // (preserving unpushed taps) instead of blindly
                // overwriting the registry with the cloud copy, and
                // only clear baseline/dirty for a truly restored
                // membership (no local copy), never mid-membership.
                if (joinAccountSwitched()) return joinSwitchedFailure()
                val hadLocalCopy = readAllGroups(context)[targetGroup.id] != null
                val merged = if (hadLocalCopy) {
                    upsertRemoteGroupLocally(
                        context, targetGroup,
                        preserveLocalMemberUserId =
                            if (targetGroup.id in getDirtyGroupSyncIds(context, userId)) {
                                userId
                            } else {
                                null
                            }
                    )
                } else {
                    putGroupInRegistry(context, targetGroup)
                    targetGroup
                }
                clearGroupDeletedLocally(context, targetGroup.id, userId)
                markPendingJoinSync(context, targetGroup.id, pending = false, userId = userId)
                // R12-A-P3-1 (Round 13): already a member in the
                // cloud — any stale pending removal for this user is
                // superseded.
                clearPendingRemovalSync(context, targetGroup.id, userId)
                if (!hadLocalCopy) {
                    // P2-12: restored membership (clear data / new
                    // phone) — a baseline/dirty flag left from a
                    // previous membership on this phone must not
                    // drive the next stats push. The ledger is NOT
                    // cleared here: this membership may be
                    // continuous and its days legit.
                    clearLastSyncedMember(context, targetGroup.id, userId)
                    clearGroupDirtyForSync(context, targetGroup.id, userId)
                }
                return Result.success(merged)
            }
            // Local member: refresh from the cloud copy when it
            // resolves and still lists this user (merge, so unpushed
            // local taps survive).
            // Round 1 Area B P1-4: when the cloud copy resolves and
            // does NOT list this user, they were REMOVED (or left on
            // another device) — the old code returned a false local
            // "joined" success and the member stayed out of the cloud
            // group forever. Fall through to a REAL join against the
            // cloud copy instead. Only when no join/create is still
            // pending locally (that legitimately explains the cloud
            // absence — the pending retry lands it, and a fresh join
            // here would clear the ledger). NotFound / Error keep the
            // local copy: absence cannot be proven.
            // P2-4: THIS user's pending join/create only — another
            // account's pending entry must not mask a real removal
            // (or block a real rejoin) for the signed-in user.
            val joinStillPending =
                hasPendingJoinForUser(context, targetGroup.id, userId) ||
                    hasPendingCreateForUser(context, targetGroup.id, userId)
            when (val lookup = fetchGroupByCodeFromFirestore(context, code, expectedUserId = userId)) {
                is InviteLookupOutcome.Found -> {
                    if (lookup.group.members.any { it.userId == userId }) {
                        if (joinAccountSwitched()) {
                            return joinSwitchedFailure()
                        }
                        val preserveMember =
                            if (targetGroup.id in getDirtyGroupSyncIds(context, userId)) userId else null
                        val refreshed = upsertRemoteGroupLocally(
                            context, lookup.group,
                            preserveLocalMemberUserId = preserveMember
                        )
                        clearGroupDeletedLocally(context, targetGroup.id, userId)
                        markPendingJoinSync(context, targetGroup.id, pending = false, userId = userId)
                        clearPendingRemovalSync(context, targetGroup.id, userId)
                        return Result.success(refreshed)
                    }
                    if (joinStillPending) {
                        if (joinAccountSwitched()) {
                            return joinSwitchedFailure()
                        }
                        return Result.success(targetGroup)
                    }
                    // Removed in the cloud: real rejoin below, against
                    // the cloud copy (its member list is the truth).
                    targetGroup = lookup.group
                    foundViaCloud = true
                }
                else -> {
                    // Round 2 Area B P3-17: NotFound/Error from the
                    // INVITE lookup is not proof about the GROUP —
                    // the invite doc may be deleted/unpublished while
                    // the group lives, or the group may be deleted
                    // while the local copy lingers. The old code
                    // returned a false local "joined" success for
                    // both. Verify by group id: member = refresh +
                    // success; not a member = real rejoin below;
                    // group gone + nothing pending = definitive
                    // invalid (drop the stale copy); unreadable =
                    // transient, keep the local copy.
                    if (joinStillPending) {
                        if (joinAccountSwitched()) {
                            return joinSwitchedFailure()
                        }
                        return Result.success(targetGroup)
                    }
                    when (val fetch = fetchCloudGroup(context, targetGroup.id)) {
                        is CloudGroupFetch.Found -> {
                            if (fetch.group.members.any { it.userId == userId }) {
                                if (joinAccountSwitched()) {
                                    return joinSwitchedFailure()
                                }
                                val preserveMember =
                                    if (targetGroup.id in getDirtyGroupSyncIds(context, userId)) userId else null
                                val refreshed = upsertRemoteGroupLocally(
                                    context, fetch.group,
                                    preserveLocalMemberUserId = preserveMember
                                )
                                // Round 7 P2: per-user marker
                                // clear — this join must not
                                // unhide the group for another
                                // account that deleted it.
                                clearGroupDeletedLocally(context, targetGroup.id, userId)
                                markPendingJoinSync(context, targetGroup.id, pending = false, userId = userId)
                                clearPendingRemovalSync(context, targetGroup.id, userId)
                                return Result.success(refreshed)
                            }
                            targetGroup = fetch.group
                            foundViaCloud = true
                        }
                        CloudGroupFetch.Missing -> {
                            // Round 6 Area B P2: ANY account's
                            // pending create explains the cloud
                            // absence — deleting the local copy
                            // here destroyed the creator's only
                            // copy (the Round 5 guard covered the
                            // join-not-found path, not this
                            // already-member Missing path).
                            if (joinAccountSwitched()) {
                                return joinSwitchedFailure()
                            }
                            if (hasAnyPendingCreate(context, targetGroup.id)) {
                                return Result.success(targetGroup)
                            }
                            markGroupDeletedLocally(context, targetGroup.id, userId)
                            removeGroupLocally(context, targetGroup.id, userId)
                            return Result.failure(
                                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
                            )
                        }
                        CloudGroupFetch.Failed -> {
                            if (joinAccountSwitched()) {
                                return joinSwitchedFailure()
                            }
                            // Round 16 Area B P2-1: UNVERIFIABLE
                            // is not joined. The old success
                            // cleared the pending invite and
                            // navigated as "Joined" while the
                            // user may have been removed (or
                            // the group deleted) in the cloud,
                            // with nothing owed to ever check.
                            // Keep the local copy, owe a
                            // pending join (its retry proves
                            // membership / lands the rejoin /
                            // drops the stale copy), and fail
                            // TRANSIENT so the pending invite
                            // survives too.
                            markPendingJoinSync(
                                context, targetGroup.id,
                                pending = true, userId = userId
                            )
                            return Result.failure(
                                GroupJoinException(
                                    GroupJoinFailureKind.TRANSIENT,
                                    "Couldn't join group right now. Check internet and try again."
                                )
                            )
                        }
                    }
                }
            }
        }
        // Max-5 excludes THIS group (P1-4) and, per Round 2 P2-14,
        // pending deletes/leaves and stale local copies; cloud
        // memberships (other devices) count where feasible.
        val cloudGroupIds = fetchCloudGroupIdsForUser(context, userId)
        // Round 27 Area B F1: re-judge the actor before the
        // max-5 verdict too — a sign-out/switch during the
        // fetch is TRANSIENT (pending invite survives),
        // never a GROUP_LIMIT classification for an account
        // that is no longer signed in.
        if (joinAccountSwitched()) return joinSwitchedFailure()
        if (groupIdsCountingTowardLimit(context, userId, targetGroup.id, cloudGroupIds).size >=
            GroupLogic.MAX_GROUPS_PER_USER
        ) {
            return Result.failure(
                GroupJoinException(
                    GroupJoinFailureKind.GROUP_LIMIT,
                    "You can be in at most ${GroupLogic.MAX_GROUPS_PER_USER} groups. Leave a group first."
                )
            )
        }

        // Round 14 P3-2: recheck after the max-5 cloud fetch,
        // before the join transaction writes this account's row.
        if (joinAccountSwitched()) return joinSwitchedFailure()
        val cleanName = canonicalGroupName(displayName, "Friend")
        val existingMember = targetGroup.members.firstOrNull { it.userId == userId }
        val memberPayload = joinMemberPayload(
            existingMember = existingMember,
            userId = userId,
            displayName = cleanName,
            todayDateKey = todayDateKey,
            currentWeekKey = currentWeekKey(),
            nowMillis = nowMillis
        )

        val cloudResult = joinMemberInFirestoreTransaction(
            context = context,
            groupId = targetGroup.id,
            member = memberPayload,
            nowMillis = nowMillis
        )
        // Round 12 Area B P2-3: account switched while the
        // join was in flight — apply NOTHING locally (no
        // ledger clear, no pending-invite kill, no local
        // fallback). Transient: the pending invite survives
        // and a retry as this account takes the
        // already-member path if the cloud join landed.
        // Round 27 Area B F1: strict — a sign-out mid-tx
        // (tx auth-null -> null outcome) used to fall
        // through to the local fallback + clearRejoinState
        // ledger/baseline/dirty wipe below.
        if (joinAccountSwitched()) return joinSwitchedFailure()
        if (cloudResult != null) {
            when (cloudResult) {
                is CloudJoinOutcome.Success -> {
                    // Round 6 Area B P2 (join success merge
                    // preserve): the cloud-base outcome used to
                    // overwrite the registry blindly — another
                    // account's pending-join member, dirty rows
                    // and pending rename/target/owner intent
                    // vanished on a successful join.
                    clearGroupDeletedLocally(context, cloudResult.group.id, userId)
                    markPendingJoinSync(context, cloudResult.group.id, pending = false, userId = userId)
                    // R12-A-P3-1 (Round 13): the cloud join landed — a
                    // stale pending removal for this user is superseded.
                    clearPendingRemovalSync(context, cloudResult.group.id, userId)
                    // Fix 324 Item 2 + P2-12: join starts clean
                    // (ledger, baseline, dirty).
                    clearRejoinState(context, cloudResult.group.id, userId)
                    val merged = mergeOutcomePreservingLocalIntent(
                        context, cloudResult.group, userId
                    )
                    return Result.success(merged)
                }
                CloudJoinOutcome.GroupNotFound -> {
                    if (foundViaCloud) {
                        // The invite resolved but the group doc is gone
                        // (deleted by its owner): drop the stale local
                        // copy — unless ANY account's create for this
                        // id is still pending (Round 5 P2: that local
                        // copy may be the creator's only copy).
                        if (!hasAnyPendingCreate(context, targetGroup.id)) {
                            markGroupDeletedLocally(context, targetGroup.id, userId)
                            removeGroupLocally(context, targetGroup.id, userId)
                        }
                    } else {
                        // Fix 133 (30 Nov 2026): the group was found in the
                        // phone's local registry but is NOT in the cloud —
                        // it was never uploaded (create push failed or is
                        // still pending). NEVER delete it: that wiped the
                        // creator's only copy. Try once to upload it, then
                        // retry the join; if it still isn't there, fail
                        // cleanly and keep the local copy for next time.
                        // Round 14 P3-2: actor rechecks around
                        // the upload + invite publish + join
                        // RETRY — a switch mid-retry must not
                        // publish or apply the join under the
                        // new account. Transient: the pending
                        // invite survives for this account.
                        if (joinAccountSwitched()) {
                            return joinSwitchedFailure()
                        }
                        if (pushGroupToFirestoreBestEffort(context, targetGroup)) {
                            if (joinAccountSwitched()) {
                                return joinSwitchedFailure()
                            }
                            writeGroupInviteBestEffort(context, targetGroup)
                            if (joinAccountSwitched()) {
                                return joinSwitchedFailure()
                            }
                            val retry = joinMemberInFirestoreTransaction(
                                context = context,
                                groupId = targetGroup.id,
                                member = memberPayload,
                                nowMillis = nowMillis
                            )
                            if (joinAccountSwitched()) {
                                return joinSwitchedFailure()
                            }
                            if (retry is CloudJoinOutcome.Success) {
                                clearGroupDeletedLocally(context, retry.group.id, userId)
                                markPendingJoinSync(context, retry.group.id, pending = false, userId = userId)
                                // R12-A-P3-1 (Round 13): the retried
                                // cloud join landed — stale pending
                                // removal for this user is superseded.
                                clearPendingRemovalSync(context, retry.group.id, userId)
                                // Fix 324 Item 2 + P2-12: join starts clean.
                                clearRejoinState(context, retry.group.id, userId)
                                val merged = mergeOutcomePreservingLocalIntent(
                                    context, retry.group, userId
                                )
                                return Result.success(merged)
                            }
                        }
                    }
                    // P3-17: only a cloud-resolved invite whose group
                    // doc is gone is a definitive invalid code. A
                    // local-only group that could not be uploaded
                    // (offline, or another account's group this user
                    // cannot push) is transient — the code may work
                    // once the creator's phone syncs; calling it
                    // invalid also destroyed persisted invites.
                    return Result.failure(
                        if (foundViaCloud) {
                            GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
                        } else {
                            GroupJoinException(
                                GroupJoinFailureKind.TRANSIENT,
                                "Couldn't join group right now. Check internet and try again."
                            )
                        }
                    )
                }
                is CloudJoinOutcome.Error -> {
                    // P3-17: a definitive denial never falls through
                    // to a false local "joined" success, wherever the
                    // group was found. A transient error on a
                    // local-only group keeps the offline-join
                    // fallback below (pending-join retry lands it).
                    if (foundViaCloud || cloudResult.permanent) {
                        return Result.failure(
                            GroupJoinException(
                                if (cloudResult.permanent) GroupJoinFailureKind.PERMANENT
                                else GroupJoinFailureKind.TRANSIENT,
                                cloudResult.message
                            )
                        )
                    }
                }
            }
        }

        // alreadyMember returned above — this local fallback only
        // ever appends a genuinely new member.
        val updatedMembers = targetGroup.members + memberPayload

        val updatedGroup = targetGroup.copy(
            members = updatedMembers,
            removedUserIds = cappedRemovedUserIds(
                targetGroup.removedUserIds
                    .filterNot { it == userId }
            ),
            serverTotalCount = updatedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            // Round 32 Area B F1: a future-clock local
            // copy's stamp does not ride into the
            // pending-join state (see clamp helper).
            updatedAtMillis = clampStampToRulesWindow(
                maxOf(targetGroup.updatedAtMillis, nowMillis),
                nowMillis
            )
        )
        // Round 6 P2: merge, don't overwrite — local intent
        // (dirty rows, pending rename/owners, another pending
        // joiner) survives the offline-join fallback too.
        markPendingJoinSync(context, updatedGroup.id, pending = true, userId = userId)
        // R12-A-P3-1 (Round 13): joined locally (cloud add pending —
        // the pending-join retry will land it). A stale pending
        // removal for this user is superseded by the rejoin; clearing
        // it now stops the next refresh removing the user again
        // before the join retry runs — and stops the merge below
        // dropping the joiner as "pending removed".
        clearPendingRemovalSync(context, updatedGroup.id, userId)
        clearGroupDeletedLocally(context, updatedGroup.id, userId)
        // Round 11 Area B P3-6: local outcome — never advance
        // other members' baselines to these non-cloud rows.
        val mergedLocalJoin = mergeOutcomePreservingLocalIntent(
            context, updatedGroup, userId, outcomeFromCloud = false
        )
        // Fix 324 Item 2 + P2-12: join starts clean (ledger,
        // baseline, dirty). The pending-join retry does NOT
        // re-enter this function, so taps made between the local join
        // and the cloud retry are safe.
        clearRejoinState(context, updatedGroup.id, userId)
        return Result.success(mergedLocalJoin)
    }

    /**
     * Round 20 Area B P1: owner re-invite — clear the
     * removed-member revocation list in one owner-arm
     * transaction so removed members may join again with
     * the invite code/link. Returns true when the cloud
     * list is clear (or already was).
     */
    suspend fun clearRemovedMembers(
        context: Context,
        ownerUserId: String,
        groupId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean = groupWriteMutex.withLock {
        clearRemovedMembersLocked(context, ownerUserId, groupId, nowMillis)
    }

    private suspend fun clearRemovedMembersLocked(
        context: Context,
        ownerUserId: String,
        groupId: String,
        nowMillis: Long
    ): Boolean {
        if (deletionBlocked(context, ownerUserId)) return false
        if (!isValidFirestoreId(groupId) || ownerUserId.isBlank()) {
            return false
        }
        val db = firestoreOrNull(context) ?: return false
        if (!actorStillSignedIn(ownerUserId)) return false
        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val cleared = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    if (!actorStillSignedIn(ownerUserId)) {
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    if (!snap.exists()) return@runTransaction null
                    val base = parseFirestoreGroupDoc(snap.id, snap.data)
                        ?: return@runTransaction null
                    if (ownerUserId !in base.effectiveOwnerUserIds()) {
                        return@runTransaction null
                    }
                    if (base.removedUserIds.isEmpty()) {
                        return@runTransaction base
                    }
                    // Round 34 Area B F2: bounded stamp
                    // (see healedGroupForRemovalWrite) —
                    // a future base stamp no longer
                    // stamps future + 1 into a rules
                    // denial, and a bogus future
                    // requested now bounds to real now.
                    val updated = healedGroupForRemovalWrite(
                        base,
                        boundedGroupWriteNowMillis(
                            nowMillis,
                            System.currentTimeMillis()
                        )
                    ).copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        removedUserIds = emptyList()
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        }.onFailure { err ->
            Log.i(
                LOG_TAG,
                "Group $groupId clear-removed deferred (${err.message})"
            )
        }.getOrNull() ?: return false
        // Reflect locally at once (merge keeps cloud fields;
        // the cleared list is the cloud truth now).
        getGroupById(context, groupId)?.let { local ->
            // Round 34 Area B F2: reflect on the healed
            // local copy — maxOf against a future local
            // stamp kept the bogus stamp in the registry
            // even after the cloud write landed bounded.
            val healedLocal = healedFutureGroupStamps(
                local, nowMillis
            )
            putGroupInRegistry(
                context,
                healedLocal.copy(
                    removedUserIds = cleared.removedUserIds,
                    // The already-empty early return hands
                    // back the cloud base unwritten — its
                    // stamp can still be future, so heal
                    // it before the max too.
                    updatedAtMillis = maxOf(
                        healedLocal.updatedAtMillis,
                        healedFutureGroupStamps(
                            cleared, nowMillis
                        ).updatedAtMillis
                    )
                )
            )
        }
        return true
    }

    suspend fun renameGroup(
        context: Context,
        userId: String,
        groupId: String,
        newName: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            renameGroupLocked(
                context = context,
                userId = userId,
                groupId = groupId,
                newName = newName,
                nowMillis = nowMillis
            )
        }
    }

    suspend fun renameGroupLocked(
        context: Context,
        userId: String,
        groupId: String,
        newName: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: strict actor fence at mutex entry.
        if (!actorStillSignedIn(userId)) {
            return Result.failure(accountChangedFailure())
        }
        val cleanName = boundedCleanedNameOrNull(newName, 60)
            .orEmpty()
        if (cleanName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a group name."))
        }
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        // Multi-owner: any owner can rename (was creator-only).
        if (!group.isOwner(userId)) {
            return Result.failure(IllegalStateException("Only a group owner can rename this group."))
        }

        // Round 33 Area B F1: bounded owner-write stamp
        // (see healedFutureGroupStamps) — a future local
        // stamp stamps now, never future + 1.
        val nextUpdatedAt = tapResolvedNowMillis(
            group.updatedAtMillis, nowMillis
        )
        val renamedLocal = healedFutureGroupStamps(
            group, nowMillis
        ).copy(
            name = cleanName,
            updatedAtMillis = nextUpdatedAt
        ).withFieldStamps(nextUpdatedAt, GroupFieldStamps.NAME)
        putGroupInRegistry(context, renamedLocal)

        // Round 2 Area B P2-7: classified outcome — a demoted
        // owner's rename is void (rollback + clear pending + honest
        // failure), never a pending flag retrying forever behind a
        // local name the cloud will never accept.
        return when (val outcome = renameGroupInFirestoreTransactionBestEffort(
            context = context,
            groupId = groupId,
            ownerUserId = userId,
            newName = cleanName,
            fallbackGroup = renamedLocal,
            nowMillis = nextUpdatedAt
        )) {
            is OwnerWriteOutcome.Written -> {
                // P1-3 + Round 4 P3: keep local dirty rows and
                // other pending intent over the cloud-base outcome;
                // the name just landed, so it is not preserved.
                val merged = mergeOutcomePreservingLocalIntent(
                    context, outcome.group, userId, preserveName = false
                )
                // P1-2: a landed rename supersedes stale pending.
                markPendingRenameSync(context, groupId, null, pending = false, userId = userId)
                Result.success(merged)
            }
            is OwnerWriteOutcome.NotOwnerInCloud -> {
                rollbackLocalName(context, groupId, outcome.cloudGroup)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                markPendingRenameSync(context, groupId, null, pending = false, userId = userId)
                Result.failure(IllegalStateException("Only a group owner can rename this group."))
            }
            is OwnerWriteOutcome.InvalidOwners -> {
                rollbackLocalName(context, groupId, outcome.cloudGroup)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                markPendingRenameSync(context, groupId, null, pending = false, userId = userId)
                Result.failure(IllegalStateException(outcome.reason))
            }
            OwnerWriteOutcome.Failed, OwnerWriteOutcome.Denied -> {
                if (outcome == OwnerWriteOutcome.Denied) {
                    recordPendingOpDenied(context, "rename|$groupId|$userId")
                }
                markPendingRenameSync(context, groupId, cleanName, pending = true, userId = userId)
                Result.success(renamedLocal)
            }
        }
    }

    // Fix 314 (6 Dec 2026): an owner sets (or removes) the group's
    // WEEKLY target — one target that repeats every week automatically.
    // Mirrors renameGroup: owner-only, local copy first (updatedAt +1),
    // cloud transaction best-effort, pending-retry flag when the cloud
    // write cannot land yet. targetCount null = remove the target.
    suspend fun setWeeklyTarget(
        context: Context,
        userId: String,
        groupId: String,
        targetCount: Long?,
        nowMillis: Long = System.currentTimeMillis(),
        // Fix 324 Item 6 (G2): the target's period. null = don't change
        // the period (an amount-only change, or a removal).
        targetPeriodKind: GroupPeriodKind? = null,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            setWeeklyTargetLocked(
                context = context,
                userId = userId,
                groupId = groupId,
                targetCount = targetCount,
                nowMillis = nowMillis,
                targetPeriodKind = targetPeriodKind,
                targetPeriodStartDateKey = targetPeriodStartDateKey,
                targetPeriodEndDateKey = targetPeriodEndDateKey
            )
        }
    }

    suspend fun setWeeklyTargetLocked(
        context: Context,
        userId: String,
        groupId: String,
        targetCount: Long?,
        nowMillis: Long = System.currentTimeMillis(),
        targetPeriodKind: GroupPeriodKind? = null,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): Result<GroupItem> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: strict actor fence at mutex entry.
        if (!actorStillSignedIn(userId)) {
            return Result.failure(accountChangedFailure())
        }
        if (targetCount != null && (targetCount < 1L || targetCount > 100_000_000L)) {
            return Result.failure(IllegalArgumentException("Enter a target between 1 and 100,000,000."))
        }
        if (targetPeriodKind == GroupPeriodKind.CUSTOM) {
            // Round 16 P3-7: canonical keys only (see create).
            val start = if (isValidGroupDateKey(targetPeriodStartDateKey)) {
                LocalDate.parse(targetPeriodStartDateKey)
            } else {
                null
            }
            val end = if (isValidGroupDateKey(targetPeriodEndDateKey)) {
                LocalDate.parse(targetPeriodEndDateKey)
            } else {
                null
            }
            if (start == null || end == null || start.isAfter(end)) {
                return Result.failure(IllegalArgumentException("Pick a valid start and end date for the custom target."))
            }
        }
        // Round 16 P3-7: a WEEK/MONTH period carries no date
        // keys — stray (possibly signed-year) keys passed
        // alongside were stored and cloud-written verbatim.
        val resolvedStartKey = if (targetPeriodKind == null ||
            targetPeriodKind == GroupPeriodKind.CUSTOM
        ) {
            targetPeriodStartDateKey
        } else {
            ""
        }
        val resolvedEndKey = if (targetPeriodKind == null ||
            targetPeriodKind == GroupPeriodKind.CUSTOM
        ) {
            targetPeriodEndDateKey
        } else {
            ""
        }
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        // Round 32 Area B F3: messages name the
        // effective period kind, not always "weekly".
        val targetKindLabel = periodTargetKindLabel(
            targetPeriodKind ?: group.targetPeriodKind
        ).lowercase()
        if (!group.isOwner(userId)) {
            return Result.failure(IllegalStateException(
                "Only a group owner can set the $targetKindLabel target."
            ))
        }
        // Fix 324 Item 6 (G2): custom-zikr groups have no weekly target
        // (G1 ignores the weekly params at creation) — setting one is
        // rejected. Removing one (null) is always allowed, so a stale
        // target on such a group can still be cleared.
        if (group.type != GroupType.MAIN_DUROOD && targetCount != null) {
            return Result.failure(IllegalStateException(
                "Only Durood groups have a $targetKindLabel target."
            ))
        }
        val periodUnchanged = targetPeriodKind == null ||
            (group.targetPeriodKind == targetPeriodKind &&
                group.targetPeriodStartDateKey == resolvedStartKey &&
                group.targetPeriodEndDateKey == resolvedEndKey)
        if (group.weeklyTargetCount == targetCount && periodUnchanged) return Result.success(group)

        // Round 33 Area B F1: bounded owner-write stamp
        // (see renameGroupLocked).
        val nextUpdatedAt = tapResolvedNowMillis(
            group.updatedAtMillis, nowMillis
        )
        val updatedLocal = healedFutureGroupStamps(
            group, nowMillis
        ).copy(
            weeklyTargetCount = targetCount,
            targetPeriodKind = targetPeriodKind ?: group.targetPeriodKind,
            targetPeriodStartDateKey = if (targetPeriodKind != null) resolvedStartKey else group.targetPeriodStartDateKey,
            targetPeriodEndDateKey = if (targetPeriodKind != null) resolvedEndKey else group.targetPeriodEndDateKey,
            updatedAtMillis = nextUpdatedAt
        ).withFieldStamps(
            nextUpdatedAt,
            GroupFieldStamps.WEEKLY_TARGET,
            // Period stamp only when this write carried it.
            *if (targetPeriodKind != null) {
                arrayOf(GroupFieldStamps.TARGET_PERIOD)
            } else {
                emptyArray()
            }
        )
        putGroupInRegistry(context, updatedLocal)

        // Fix 323 Item D: the cloud check is the authority — the local
        // owner list can be stale (owner demoted in the cloud). A cloud
        // rejection rolls the local write back (target + owners); only a
        // transient failure keeps the optimistic local change pending.
        return when (val outcome = setWeeklyTargetInFirestoreTransactionBestEffort(
            context = context,
            groupId = groupId,
            actorUserId = userId,
            targetCount = targetCount,
            fallbackGroup = updatedLocal,
            nowMillis = nextUpdatedAt,
            targetPeriodKind = targetPeriodKind,
            targetPeriodStartDateKey = resolvedStartKey,
            targetPeriodEndDateKey = resolvedEndKey
        )) {
            is OwnerWriteOutcome.Written -> {
                // P1-3 + Round 4 P3: keep local dirty rows and
                // other pending intent; the target (and period,
                // when this write carried it) just landed.
                val mergedOutcome = mergeOutcomePreservingLocalIntent(
                    context, outcome.group, userId,
                    preserveWeeklyTarget = false,
                    preserveTargetPeriod = targetPeriodKind == null
                )
                // P1-2: a landed target supersedes stale pending flags.
                // The period flag clears only when this write carried
                // the period (kind != null — it is now in the cloud,
                // changed or already equal).
                markPendingWeeklyTargetSync(context, groupId, null, pending = false, userId = userId)
                if (targetPeriodKind != null) {
                    markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false, userId = userId)
                }
                Result.success(mergedOutcome)
            }
            is OwnerWriteOutcome.NotOwnerInCloud -> {
                // Roll back: restore the cloud copy's target AND period,
                // and correct the stale local owner list. Never mark
                // pending — no retry of this write can ever land.
                rollbackLocalWeeklyTarget(context, groupId, outcome.cloudGroup)
                rollbackLocalTargetPeriod(context, groupId, outcome.cloudGroup)
                markPendingWeeklyTargetSync(context, groupId, null, pending = false, userId = userId)
                markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false, userId = userId)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                Result.failure(IllegalStateException(
                    "Only a group owner can set the $targetKindLabel target."
                ))
            }
            is OwnerWriteOutcome.InvalidOwners -> {
                // Never produced by the target transaction; same
                // rollback if it ever is.
                rollbackLocalWeeklyTarget(context, groupId, outcome.cloudGroup)
                rollbackLocalTargetPeriod(context, groupId, outcome.cloudGroup)
                markPendingWeeklyTargetSync(context, groupId, null, pending = false, userId = userId)
                markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false, userId = userId)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                Result.failure(IllegalStateException(outcome.reason))
            }
            OwnerWriteOutcome.Failed, OwnerWriteOutcome.Denied -> {
                if (outcome == OwnerWriteOutcome.Denied) {
                    recordPendingOpDenied(context, "target|$groupId|$userId")
                }
                markPendingWeeklyTargetSync(context, groupId, targetCount, pending = true, userId = userId)
                // Fix 324 Item 6: a period change that could not land
                // rides its own pending flag (Item 5 retry) — the local
                // value survives and syncs once the rules deploy.
                if (targetPeriodKind != null) {
                    markPendingTargetPeriodSync(context, groupId, targetPeriodKind, resolvedStartKey, resolvedEndKey, pending = true, userId = userId)
                }
                Result.success(updatedLocal)
            }
        }
    }

    // Fix 323 Item D: tri-state outcome (mirrors the Fix 153 owner-write
    // pattern) — a cloud rejection (caller is no longer an owner in the
    // cloud copy) must be distinguishable from a transient failure
    // (offline/timeout). The old GroupItem?-null collapsed both, so a
    // rejected write stayed applied locally forever behind "will sync".
    private suspend fun setWeeklyTargetInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        // Round 13 P2: the actor whose intent this write
        // carries — rechecked on every transaction retry.
        actorUserId: String,
        targetCount: Long?,
        fallbackGroup: GroupItem,
        nowMillis: Long,
        // Fix 324 Item 6 (G2): the period change, if any. null = the
        // period is not part of this write (amount-only / removal).
        targetPeriodKind: GroupPeriodKind? = null,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): OwnerWriteOutcome {
        if (!isValidFirestoreId(groupId) || actorUserId.isBlank()) {
            return OwnerWriteOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return OwnerWriteOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val actorSwitched = java.util.concurrent.atomic.AtomicBoolean(false)
        val written = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 8 Area B B1: Firestore may re-run
                    // this lambda on contention — classification
                    // from an aborted attempt must not survive
                    // into the attempt that commits.
                    notOwnerInCloud.set(false)
                    cloudBase.set(null)
                    // Round 13 P2: account-switch fence per retry.
                    if (!actorStillSignedIn(actorUserId)) {
                        actorSwitched.set(true)
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // Owner-only: the requester must be an owner of the
                    // cloud copy (multi-owner, same as the rename guard
                    // but against the owner list, not just the creator).
                    // Fix 323 Item D: record the rejection distinctly —
                    // no retry of this write can ever land.
                    if (actorUserId !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    // Fix 324 Item 6: the period rides only when it
                    // actually changes from the cloud base — an
                    // amount-only change on an old group (whose doc has
                    // no period field) must not ADD the keys, or the
                    // current rules would deny the whole write.
                    val periodChanged = targetPeriodKind != null &&
                        (base.targetPeriodKind != targetPeriodKind ||
                            base.targetPeriodStartDateKey != targetPeriodStartDateKey ||
                            base.targetPeriodEndDateKey != targetPeriodEndDateKey)
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        weeklyTargetCount = targetCount,
                        targetPeriodKind = targetPeriodKind ?: base.targetPeriodKind,
                        targetPeriodStartDateKey = if (targetPeriodKind != null) targetPeriodStartDateKey else base.targetPeriodStartDateKey,
                        targetPeriodEndDateKey = if (targetPeriodKind != null) targetPeriodEndDateKey else base.targetPeriodEndDateKey,
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    // Amount-only: auto-preserve a period already in
                    // the cloud base instead of wiping it (P2-11).
                    tx.set(
                        docRef,
                        toFirestoreMap(
                            updated,
                            includeTargetPeriodKind = if (periodChanged) true else null
                        )
                    )
                    updated
                }.await()
            }
        }.onFailure { err ->
            if ((err as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                deniedByServer.set(true)
            }
            Log.i(LOG_TAG, "Group $groupId weekly target deferred (${err.message})")
        }.getOrNull()
        // Round 13 P2: a denial/not-owner verdict gathered
        // under a switched account proves nothing about the
        // actor — Failed keeps the pending intent for the
        // actor's return. A landed write stands.
        if (written == null &&
            (actorSwitched.get() || !actorStillSignedIn(actorUserId))
        ) {
            return OwnerWriteOutcome.Failed
        }
        return classifyOwnerWriteOutcome(
            written = written,
            notOwnerInCloud = notOwnerInCloud.get(),
            cloudBase = cloudBase.get(),
            deniedByServer = deniedByServer.get()
        )
    }

    // Fix 324 Item 5: push a pending target period to the cloud (used
    // by the refresh retry). Same tri-state as the weekly-target
    // transaction: a cloud rejection (no longer an owner) is distinct
    // from a transient failure. Until the rules deploy, the write is
    // denied (the new keys are not whitelisted) and the outcome is
    // Failed — the flag stays and the retry lands after the deploy.
    private suspend fun pushTargetPeriodInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        actorUserId: String,
        kind: GroupPeriodKind,
        startDateKey: String,
        endDateKey: String,
        nowMillis: Long = System.currentTimeMillis()
    ): OwnerWriteOutcome {
        if (!isValidFirestoreId(groupId) || actorUserId.isBlank()) {
            return OwnerWriteOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return OwnerWriteOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val actorSwitched = java.util.concurrent.atomic.AtomicBoolean(false)
        val written = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 8 B1: reset per-attempt classification.
                    notOwnerInCloud.set(false)
                    cloudBase.set(null)
                    if (!actorStillSignedIn(actorUserId)) {
                        actorSwitched.set(true)
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    if (actorUserId !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        targetPeriodKind = kind,
                        targetPeriodStartDateKey = startDateKey,
                        targetPeriodEndDateKey = endDateKey,
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    tx.set(docRef, toFirestoreMap(updated, includeTargetPeriodKind = true))
                    updated
                }.await()
            }
        }.onFailure { err ->
            if ((err as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                deniedByServer.set(true)
            }
            Log.i(LOG_TAG, "Group $groupId target period deferred (${err.message})")
        }.getOrNull()
        if (written == null &&
            (actorSwitched.get() || !actorStillSignedIn(actorUserId))
        ) {
            return OwnerWriteOutcome.Failed
        }
        return classifyOwnerWriteOutcome(
            written = written,
            notOwnerInCloud = notOwnerInCloud.get(),
            cloudBase = cloudBase.get(),
            deniedByServer = deniedByServer.get()
        )
    }

    suspend fun deleteGroup(
        context: Context,
        userId: String,
        groupId: String
    ): Result<Unit> {
        return groupWriteMutex.withLock {
            deleteGroupLocked(
                context = context,
                userId = userId,
                groupId = groupId
            )
        }
    }

    suspend fun deleteGroupLocked(
        context: Context,
        userId: String,
        groupId: String
    ): Result<Unit> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: strict actor fence at mutex entry.
        if (!actorStillSignedIn(userId)) {
            return Result.failure(accountChangedFailure())
        }
        val allGroups = readAllGroups(context)
        val existing = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found"))
        // Multi-owner: any owner can delete (was creator-only).
        if (!existing.isOwner(userId)) {
            return Result.failure(IllegalStateException("Only a group owner can delete this group."))
        }
        val deleted = deleteGroupNowLocked(
            context, groupId, actorUserId = userId, explicitOwnerDelete = true
        )
        return if (deleted) {
            Result.success(Unit)
        } else {
            // P2-7: demoted in the cloud — the local group was kept
            // and its owner list corrected; say so honestly.
            Result.failure(IllegalStateException("Only a group owner can delete this group."))
        }
    }

    /**
     * Deletes the group locally without a permission check. Used by
     * deleteGroupLocked (which checks first) and by leaveGroupLocked when
     * the last member leaves, so a group never strands with no members.
     */
    private suspend fun deleteGroupNowLocked(
        context: Context,
        groupId: String,
        actorUserId: String = "",
        // Fix 322 Step 2: delete-account only — the cloud delete is
        // attempted FIRST and local state is untouched on failure, so
        // an aborted account delete loses nothing. Returns whether
        // the group was deleted (locally, and in the cloud when
        // required).
        requireCloudDelete: Boolean = false,
        // P2-7: an explicit owner Delete Group action. When the
        // cloud proves the actor is no longer an owner, the delete
        // is VOID: keep the local group, correct its owners, clear
        // pending, report failure. The last-member leave passes
        // false — the group ends locally either way and the pending
        // delete keeps retrying the cloud side.
        explicitOwnerDelete: Boolean = false,
        // Round 6 P1: "leave" when this delete is really a
        // last-member leave (see KEY_PENDING_DELETE_KIND_PREFIX).
        pendingDeleteKind: String = "delete"
    ): Boolean {
        // Round 35 Area B F1: unknown kind = leave (see
        // pendingDeleteIsLeaveKind); the explicit
        // owner-delete caller passes the default
        // "delete" and is unaffected.
        val effectiveDeleteKind =
            normalizedPendingDeleteKind(pendingDeleteKind)
        val allGroups = readAllGroups(context)
        val inviteCode = allGroups[groupId]?.inviteCode.orEmpty()
        // Fix 315: capture the member list BEFORE the local removal.
        val memberUserIds = allGroups[groupId]?.members?.map { it.userId } ?: emptyList()
        // P2-7: cloud first, classified. The invite is deleted ONLY
        // after the cloud group delete lands — deleting it first
        // (the old order) killed the code while the group lived on
        // whenever the cloud delete failed or was void.
        val outcome = deleteGroupInFirestoreBestEffort(
            context, groupId, actorUserId, memberUserIds,
            requireSoleMember = pendingDeleteIsLeaveKind(effectiveDeleteKind)
        )
        val cloudDeleted = outcome == GroupDeleteOutcome.Deleted
        if (outcome is GroupDeleteOutcome.NotOwnerInCloud &&
            pendingDeleteIsLeaveKind(effectiveDeleteKind) &&
            !explicitOwnerDelete
        ) {
            // Round 7 P2: last-member leave, cloud says the
            // actor is a plain member among others (or already
            // gone) — finish as a self-leave, never park a
            // pending delete that restores the group later.
            markPendingDeleteSync(context, groupId, pending = false, userId = actorUserId)
            markPendingDeleteMembers(context, groupId, emptyList(), actorUserId)
            markPendingDeleteInvite(context, groupId, "", actorUserId)
            markPendingDeleteKind(context, groupId, "", actorUserId)
            if (outcome.cloudGroup.members.any { it.userId == actorUserId }) {
                if (requireCloudDelete) {
                    val removed = removeMemberInFirestoreTransactionBestEffort(
                        context, groupId, actorUserId, System.currentTimeMillis()
                    )
                    if (removed != MemberRemoveOutcome.Removed) return false
                } else {
                    markPendingLeaveSync(context, groupId, actorUserId, pending = true)
                    if (removeMemberInFirestoreTransactionBestEffort(
                            context, groupId, actorUserId, System.currentTimeMillis()
                        ) == MemberRemoveOutcome.Removed
                    ) {
                        markPendingLeaveSync(context, groupId, actorUserId, pending = false)
                    }
                }
                upsertRemoteGroupLocally(context, outcome.cloudGroup)
            }
            removeGroupLocally(context, groupId, actorUserId)
            com.example.floating.FloatingCounterManager
                .onGroupRemovedOrLeft(context, groupId)
            // Round 30 Area A F1: retract this group's
            // posted Top 3 tray items for the actor.
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, groupId, actorUserId
                )
            return true
        }
        if (outcome is GroupDeleteOutcome.NotOwnerInCloud && explicitOwnerDelete) {
            correctLocalOwnersFromCloud(
                context, groupId, outcome.cloudGroup.effectiveOwnerUserIds()
            )
            markPendingDeleteSync(context, groupId, pending = false, userId = actorUserId)
            markPendingDeleteMembers(context, groupId, emptyList(), actorUserId)
            markPendingDeleteInvite(context, groupId, "", actorUserId)
            markPendingDeleteKind(context, groupId, "", actorUserId)
            return false
        }
        if (outcome is GroupDeleteOutcome.NotSoleMember) {
            // Others are in the cloud group: this was a leave,
            // not a delete. Remove only the actor (pending
            // leave if that fails), keep the group copy with
            // the remaining members, clear any pending delete.
            markPendingDeleteSync(context, groupId, pending = false, userId = actorUserId)
            markPendingDeleteMembers(context, groupId, emptyList(), actorUserId)
            markPendingDeleteInvite(context, groupId, "", actorUserId)
            markPendingDeleteKind(context, groupId, "", actorUserId)
            if (requireCloudDelete) {
                val removed = removeMemberInFirestoreTransactionBestEffort(
                    context, groupId, actorUserId, System.currentTimeMillis()
                )
                if (removed != MemberRemoveOutcome.Removed) return false
            } else {
                markPendingLeaveSync(context, groupId, actorUserId, pending = true)
                if (removeMemberInFirestoreTransactionBestEffort(
                        context, groupId, actorUserId, System.currentTimeMillis()
                    ) == MemberRemoveOutcome.Removed
                ) {
                    markPendingLeaveSync(context, groupId, actorUserId, pending = false)
                }
            }
            upsertRemoteGroupLocally(context, outcome.cloudGroup)
            removeGroupLocally(context, groupId, actorUserId)
            com.example.floating.FloatingCounterManager
                .onGroupRemovedOrLeft(context, groupId)
            // Round 30 Area A F1: retract this group's
            // posted Top 3 tray items for the actor.
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, groupId, actorUserId
                )
            return true
        }
        if (requireCloudDelete && !cloudDeleted) return false
        markGroupDeletedLocally(context, groupId, actorUserId)
        markPendingDeleteSync(context, groupId, pending = !cloudDeleted, userId = actorUserId)
        markPendingDeleteKind(context, groupId, if (cloudDeleted) "" else effectiveDeleteKind, actorUserId)
        // Fix 322 Step 11: persist the member list (and now the
        // invite code, P2-7) with the pending flag — the retry
        // cannot re-read them once the group is gone locally.
        markPendingDeleteMembers(context, groupId, if (cloudDeleted) emptyList() else memberUserIds, actorUserId)
        markPendingDeleteInvite(context, groupId, if (cloudDeleted) "" else inviteCode, actorUserId)
        if (outcome == GroupDeleteOutcome.Denied) {
            recordPendingOpDenied(context, "delete|$groupId|$actorUserId")
        }
        // Round 6 P2: only the actor's local state dies with
        // their delete — other accounts keep ledger/baselines
        // (reversible if the delete proves void). The registry
        // copy goes only when the cloud delete landed or the
        // actor was its last local member; otherwise the
        // remaining members keep their copy.
        if (actorUserId.isNotBlank()) {
            clearGroupDirtyForSync(context, groupId, actorUserId)
            clearLastSyncedMember(context, groupId, actorUserId)
            clearGroupDailyLedger(context, groupId, actorUserId)
        }
        val remainingLocal = allGroups[groupId]?.members
            ?.filterNot { it.userId == actorUserId }.orEmpty()
        if (cloudDeleted || remainingLocal.isEmpty()) {
            removeGroupFromRegistry(context, groupId)
            // P1-2: the group is gone — its other pending ops are moot.
            clearPendingGroupOps(context, groupId, keepPendingDelete = true)
        } else {
            removeGroupLocally(context, groupId, actorUserId)
            // removeGroupLocally preserves the pending delete;
            // re-assert kind/members/invite it may have pruned.
            markPendingDeleteSync(context, groupId, pending = true, userId = actorUserId)
            markPendingDeleteKind(context, groupId, effectiveDeleteKind, actorUserId)
            markPendingDeleteMembers(context, groupId, memberUserIds, actorUserId)
            markPendingDeleteInvite(context, groupId, inviteCode, actorUserId)
        }
        com.example.floating.FloatingCounterManager.onGroupRemovedOrLeft(context, groupId)
        com.example.notifications.GroupWeeklyTop3Worker
            .cancelTrayNotificationsForGroup(
                context, groupId, actorUserId
            )
        if (cloudDeleted && inviteCode.isNotBlank()) {
            deleteGroupInviteBestEffort(context, inviteCode, groupId, actorUserId)
        }
        return true
    }

    // C-P3-6: returns the group as it stands after the leave, or null when
    // the group was deleted because its last member left. The caller uses
    // this to tell the leaver who the new owner is when ownership moved.
    suspend fun leaveGroup(
        context: Context,
        userId: String,
        groupId: String,
        nowMillis: Long = System.currentTimeMillis(),
        // Fix 320: account deletion is the one path allowed to remove
        // an owner (deleteAccount must still strip the user from every
        // group). The Leave Group UI never passes true.
        allowOwnerLeave: Boolean = false,
        // Fix 322 Step 2: delete-account only — the cloud removal is
        // attempted FIRST and a failure aborts the leave, so a failed
        // leave can never orphan the deleted user in the cloud.
        requireCloudLeave: Boolean = false
    ): Result<GroupItem?> {
        return groupWriteMutex.withLock {
            leaveGroupLocked(
                context = context,
                userId = userId,
                groupId = groupId,
                nowMillis = nowMillis,
                allowOwnerLeave = allowOwnerLeave,
                requireCloudLeave = requireCloudLeave
            )
        }
    }

    suspend fun leaveGroupLocked(
        context: Context,
        userId: String,
        groupId: String,
        nowMillis: Long = System.currentTimeMillis(),
        allowOwnerLeave: Boolean = false,
        requireCloudLeave: Boolean = false
    ): Result<GroupItem?> {
        // Exempt only for the account-delete leave loop
        // (allowOwnerLeave + requireCloudLeave together).
        if (!(allowOwnerLeave && requireCloudLeave) &&
            deletionBlocked(context, userId)
        ) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: strict actor fence at mutex entry.
        // Exempt only the delete-account leave loop
        // (allowOwnerLeave + requireCloudLeave together):
        // it runs signed-in during the delete flow, and
        // requireCloudLeave still attempts the cloud
        // removal first, so local state is untouched on
        // failure even if the session died meanwhile.
        if (!(allowOwnerLeave && requireCloudLeave) &&
            !actorStillSignedIn(userId)
        ) {
            return Result.failure(accountChangedFailure())
        }
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId] ?: return Result.failure(IllegalStateException("Group not found"))
        // Fix 320 (9 Dec 2026, owner order): an owner can never
        // leave/remove himself — ownership must never silently pass to
        // another member. Step down first (another owner demotes him via
        // "Remove owner", or he makes someone else owner then steps down)
        // or delete the group. The sole-owner case is blocked too: use
        // Delete Group instead.
        if (!allowOwnerLeave && group.isOwner(userId)) {
            return Result.failure(
                IllegalStateException("A group owner cannot leave the group. Make another member an owner and ask them to remove you as owner, or delete the group.")
            )
        }
        var effectiveGroup = group
        var remainingMembers = group.members.filterNot { it.userId == userId }
        if (remainingMembers.isEmpty()) {
            // Round 6 Area B P1 (last-member leave cloud
            // verify): "last member" was judged on the LOCAL
            // copy alone — a stale sole-member copy deleted
            // the whole cloud group even though others had
            // joined from other devices. Verify on the server
            // first: others present = a normal leave; truly
            // sole (or already gone) = the group ends;
            // unverifiable = pending LEAVE (never pending
            // delete), whose retry removes only the actor
            // and deletes the group only if the transaction
            // confirms they were last.
            when (val fetch = fetchCloudGroup(context, groupId)) {
                is CloudGroupFetch.Found -> {
                    val cloudRemaining = fetch.group.members
                        .filterNot { it.userId == userId }
                    if (cloudRemaining.isNotEmpty()) {
                        effectiveGroup = fetch.group
                        remainingMembers = cloudRemaining
                    }
                }
                CloudGroupFetch.Missing -> Unit // already gone: ends below
                CloudGroupFetch.Failed -> {
                    // Round 21 F1: a sole-member LOCAL copy
                    // whose cloud get denies proves the
                    // actor was removed from a group that
                    // lives on with others — already out,
                    // so account delete must not abort and
                    // no pending leave is owed. Drop only
                    // this user's local state.
                    if (provenRemovedFromGroup(
                            context, groupId, userId
                        )
                    ) {
                        markPendingLeaveSync(
                            context, groupId, userId,
                            pending = false
                        )
                        clearPendingGroupOpsForUser(
                            context, groupId, userId
                        )
                        removeGroupLocally(context, groupId, userId)
                        com.example.floating.FloatingCounterManager
                            .onGroupRemovedOrLeft(context, groupId)
                        com.example.notifications
                            .GroupWeeklyTop3Worker
                            .cancelTrayNotificationsForGroup(
                                context, groupId, userId
                            )
                        return Result.success(null)
                    }
                    if (requireCloudLeave) {
                        return Result.failure(
                            IllegalStateException("Could not remove you from group ${boundedNameForDisplay(group.name, "1 Crore Group")} — the server did not confirm. Please check your connection and retry delete.")
                        )
                    }
                    // Round 28 F1: the fetch awaited — a
                    // sign-out/switch during it must not
                    // park a pending leave + local removal
                    // under no/other session.
                    if (!actorStillSignedIn(userId)) {
                        return Result.failure(accountChangedFailure())
                    }
                    markPendingLeaveSync(context, groupId, userId, pending = true)
                    removeGroupLocally(context, groupId, userId)
                    com.example.floating.FloatingCounterManager
                        .onGroupRemovedOrLeft(context, groupId)
                    com.example.notifications.GroupWeeklyTop3Worker
                        .cancelTrayNotificationsForGroup(
                            context, groupId, userId
                        )
                    return Result.success(null)
                }
            }
        }
        // Round 28 F1: re-judge the actor after the
        // sole-member cloud fetch await (same exemption
        // as the entry fence) before any local removal,
        // ledger/baseline/dirty wipe or pending flag.
        if (!(allowOwnerLeave && requireCloudLeave) &&
            !actorStillSignedIn(userId)
        ) {
            return Result.failure(accountChangedFailure())
        }
        if (remainingMembers.isEmpty()) {
            // Last member out — the group ends instead of stranding empty.
            // Fix 322 Step 2: the delete-account path passes
            // requireCloudLeave — the cloud delete is attempted FIRST
            // inside deleteGroupNowLocked and local state is untouched
            // on failure, so an aborted account delete loses nothing.
            val cloudDeleted = deleteGroupNowLocked(
                context, groupId, actorUserId = userId,
                requireCloudDelete = requireCloudLeave,
                pendingDeleteKind = "leave"
            )
            if (requireCloudLeave && !cloudDeleted) {
                return Result.failure(
                    IllegalStateException("Could not remove you from group ${boundedNameForDisplay(group.name, "1 Crore Group")} — the server did not confirm. Please check your connection and retry delete.")
                )
            }
            return Result.success(null)
        }
        // P1-3: creator slot transfers whenever the creator leaves —
        // even demoted, even with other owners remaining (rules
        // require the incoming creator to be a member).
        val (nextOwners, nextCreator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remainingMembers,
            currentOwners = effectiveGroup.effectiveOwnerUserIds(),
            currentCreatorUserId = effectiveGroup.creatorUserId,
            removedUserId = userId
        )
        // Round 34 Area B F2: healed + bounded stamp —
        // this stamp is also the removal transaction's
        // nowMillis below (requireCloudLeave included),
        // so a future local stamp no longer denies the
        // first cloud removal or loop-blocks account
        // deletion, which has no pending fallback.
        val updatedGroup = healedGroupForRemovalWrite(
            effectiveGroup, nowMillis
        ).copy(
            members = remainingMembers,
            creatorUserId = nextCreator,
            ownerUserIds = nextOwners,
            serverTotalCount = remainingMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        )
        // Fix 322 Step 2: the delete-account path passes
        // requireCloudLeave — the cloud removal is attempted FIRST
        // (from the cloud base, not local state) and local state is
        // untouched on failure, so an aborted account delete loses
        // nothing: the ledger, baselines and membership all stay.
        if (requireCloudLeave) {
            val cloudRemoved = removeMemberInFirestoreTransactionBestEffort(context, groupId, userId, updatedGroup.updatedAtMillis)
            if (cloudRemoved != MemberRemoveOutcome.Removed) {
                return Result.failure(
                    IllegalStateException("Could not remove you from group ${boundedNameForDisplay(group.name, "1 Crore Group")} — the server did not confirm. Please check your connection and retry delete.")
                )
            }
        }
        putGroupInRegistry(context, updatedGroup)
        clearGroupDirtyForSync(context, groupId, userId)
        // Fix 188: the member is gone from the cloud copy after this
        // leave — drop its delta baseline so a later rejoin starts clean
        // instead of pushing a stale delta.
        clearLastSyncedMember(context, groupId, userId)
        // Fix 320: the leaver's group ledger dies with the leave — a
        // later rejoin starts clean instead of resurrecting old days.
        clearGroupDailyLedger(context, groupId, userId)
        com.example.floating.FloatingCounterManager.onGroupRemovedOrLeft(context, groupId)
        com.example.notifications.GroupWeeklyTop3Worker
            .cancelTrayNotificationsForGroup(
                context, groupId, userId
            )
        if (requireCloudLeave) {
            // Cloud removal already landed above — clear any stale
            // pending leave for this (group, user) (P1-2).
            markPendingLeaveSync(context, groupId, userId, pending = false)
        } else {
            // Mark pending BEFORE the attempt (crash safety), then
            // P1-2: clear it at once when the cloud removal lands
            // instead of leaving a stale flag for the refresh retry.
            markPendingLeaveSync(context, groupId, userId, pending = true)
            if (removeMemberInFirestoreTransactionBestEffort(context, groupId, userId, updatedGroup.updatedAtMillis) ==
                MemberRemoveOutcome.Removed
            ) {
                markPendingLeaveSync(context, groupId, userId, pending = false)
            }
        }
        return Result.success(updatedGroup)
    }

    // Fix 244 (2 Dec 2026, owner order): an owner removes ANOTHER member.
    // The old "nobody can be kicked" rule is lifted by the owner for this
    // case only: the member leaves the group AND their group data is
    // deleted from the cloud (same transaction + pending-owner-remove
    // retry (R12-A-P2-1), so a failed cloud write keeps retrying instead
    // of silently resurrecting the member). Only owners can do it, only from
    // their own group, never themselves (self-removal is Leave Group).
    suspend fun removeGroupMember(
        context: Context,
        ownerUserId: String,
        groupId: String,
        targetUserId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            removeGroupMemberLocked(
                context = context,
                ownerUserId = ownerUserId,
                groupId = groupId,
                targetUserId = targetUserId,
                nowMillis = nowMillis
            )
        }
    }

    suspend fun removeGroupMemberLocked(
        context: Context,
        ownerUserId: String,
        groupId: String,
        targetUserId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        if (deletionBlocked(context, ownerUserId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: strict actor fence at mutex entry.
        if (!actorStillSignedIn(ownerUserId)) {
            return Result.failure(accountChangedFailure())
        }
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId] ?: return Result.failure(IllegalStateException("Group not found"))
        if (!group.isOwner(ownerUserId)) {
            return Result.failure(IllegalStateException("Only a group owner can remove members."))
        }
        if (targetUserId == ownerUserId) {
            // Fix 320: an owner cannot remove himself either — Leave
            // Group is blocked for owners too.
            return Result.failure(IllegalStateException("An owner cannot remove themself from the group."))
        }
        if (group.members.none { it.userId == targetUserId }) {
            return Result.failure(IllegalStateException("Member not found in this group."))
        }
        val remainingMembers = group.members.filterNot { it.userId == targetUserId }
        if (remainingMembers.isEmpty()) {
            // Cannot happen (the owner stays), but never strand an empty group.
            return Result.failure(IllegalStateException("Cannot remove the last member."))
        }
        // The caller is an owner and stays, so at least one owner always
        // remains. Same handover shape as leaveGroupLocked and the cloud
        // transaction: drop the target from owners, and if they held the
        // creator slot it passes to the earliest remaining member.
        // P1-3: same creator transfer as leave (demoted creator
        // included) — see resolveOwnersAndCreatorAfterRemoval.
        val (nextOwners, nextCreator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remainingMembers,
            currentOwners = group.effectiveOwnerUserIds(),
            currentCreatorUserId = group.creatorUserId,
            removedUserId = targetUserId
        )
        // Round 34 Area B F2: healed + bounded stamp,
        // as leave — this stamp is also the removal
        // transaction's nowMillis below.
        val updatedGroup = healedGroupForRemovalWrite(
            group, nowMillis
        ).copy(
            members = remainingMembers,
            creatorUserId = nextCreator,
            ownerUserIds = nextOwners,
            // Round 20 Area B P1: owner-removal revokes
            // rejoin until an owner clears the list.
            removedUserIds = appendedRemovedUserIds(
                group.removedUserIds, targetUserId
            ),
            rawExtraMemberRows = group.rawExtraMemberRows.filterNot {
                (it as? Map<*, *>)?.get("userId") == targetUserId
            },
            serverTotalCount = remainingMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        )
        putGroupInRegistry(context, updatedGroup)
        // A-NEW-1 (Round 11): do NOT clear the dirty flag here. Unlike
        // a self-leave, the remover stays in the group — if they had
        // unpushed taps, clearing would strand them (every flush path
        // reads only the persistent dirty set). The removal itself is
        // covered by the pending-owner-remove retry below (R12-A-P2-1:
        // its own set, retried with the target uid while this user is
        // still an owner) and by the merge guard that keeps a
        // pending-removed member out of merges, and the flag clears
        // on the next SYNCED flush of the remover's own member snapshot.
        // Fix 188 + Round 15 Area B P3-5: their delta baseline
        // drops only once the removal LANDS (Removed arm
        // below / the refresh retry), so a later rejoin starts
        // clean. Clearing it here destroyed the baseline a
        // NotOwnerInCloud rollback needed — the restored
        // member's next push diffed against nothing and
        // re-sent their whole lifetime as a delta.
        markPendingOwnerRemoveSync(context, groupId, targetUserId, pending = true, actorUserId = ownerUserId)
        // R12-A-P2-1 (Round 13): surface a failed cloud removal
        // instead of reporting success (Fix 141's honest-failure
        // rule, as in addGroupOwner). The local removal stays
        // (optimistic) and the pending flag retries it, but the UI
        // must not announce "removed" while the cloud still has
        // them — the merge guard keeps them out locally until the
        // retry lands.
        return when (val outcome = removeMemberInFirestoreTransactionBestEffort(
            context, groupId, targetUserId, updatedGroup.updatedAtMillis,
            actorUserId = ownerUserId
        )) {
            MemberRemoveOutcome.Removed -> {
                // P1-2: landed — clear the pending flag at once.
                // Round 15 P3-5: and only now the baseline.
                clearLastSyncedMember(context, groupId, targetUserId)
                markPendingOwnerRemoveSync(context, groupId, targetUserId, pending = false)
                Result.success(updatedGroup)
            }
            is MemberRemoveOutcome.NotOwnerInCloud -> {
                // P2-7: demoted in the cloud — the removal is void.
                // Roll the member back, correct owners, clear the
                // pending flag instead of retrying forever.
                rollbackLocalRemoval(context, groupId, outcome.cloudGroup)
                markPendingOwnerRemoveSync(context, groupId, targetUserId, pending = false)
                Result.failure(
                    IllegalStateException("Only a group owner can remove members.")
                )
            }
            MemberRemoveOutcome.Denied, MemberRemoveOutcome.Failed -> {
                if (outcome == MemberRemoveOutcome.Denied) {
                    recordPendingOpDenied(context, "remove|$groupId|$ownerUserId")
                }
                Log.i(LOG_TAG, "Group $groupId owner-removal of $targetUserId deferred — will retry on refresh")
                Result.failure(
                    IllegalStateException("Removed on this phone — will sync when the connection allows.")
                )
            }
        }
    }

    // Fix 153 (Round 10 L2-P2-1): replace the local owner list with the
    // cloud's. The normal merge cannot do this — it keeps the newer
    // side's owners, and the optimistic local copy carries a newer
    // updatedAtMillis than the cloud base, so the stale list would win.
    // Only the owner list is corrected; members, counts and name stay
    // local. No-op when the lists already agree.
    private fun correctLocalOwnersFromCloud(context: Context, groupId: String, cloudOwners: List<String>) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            // P1-4: never store a departed owner locally either —
            // the corrected list is healed against local members,
            // falling back to the local effective list when the
            // cloud list has no current member left.
            val memberIds = local.members.mapTo(mutableSetOf()) { it.userId }
            val healed = cloudOwners.filter { it in memberIds }.distinct()
                .ifEmpty { local.effectiveOwnerUserIds() }
            if (local.effectiveOwnerUserIds().toSet() == healed.toSet() &&
                local.ownerUserIds.toSet() == healed.toSet()
            ) return
            all[groupId] = local.copy(
                ownerUserIds = healed,
                creatorUserId = healedCreatorUserId(local)
            )
            writeAllGroups(context, all)
        }
    }

    /**
     * Round 2 Area B P2-7: roll a locally-removed member back when
     * the cloud proves the removal was void (actor demoted). The
     * member list/owners/creator come from the cloud copy; local
     * member rows that are newer (unpushed taps) survive.
     */
    private fun rollbackLocalRemoval(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            all[groupId] = rolledBackRemovalGroup(local, cloudGroup)
            writeAllGroups(context, all)
        }
    }

    /**
     * Pure form of [rollbackLocalRemoval] for tests (the
     * NotOwnerInCloud arm that calls it needs a live
     * cloud transaction, and rawExtraMemberRows does not
     * ride the local registry JSON, so it is only
     * observable on the object itself).
     */
    internal fun rolledBackRemovalGroup(
        local: GroupItem,
        cloudGroup: GroupItem
    ): GroupItem {
        val localByUid = local.members.associateBy { it.userId }
        val members = cloudGroup.members.map { cloudMember ->
            val localMember = localByUid[cloudMember.userId]
            if (localMember != null && localMember.updatedAtMillis > cloudMember.updatedAtMillis) {
                localMember
            } else {
                cloudMember
            }
        }
        return local.copy(
            members = members,
            ownerUserIds = cloudGroup.effectiveOwnerUserIds(),
            creatorUserId = healedCreatorUserId(cloudGroup),
            // Round 28 Area B F2: the optimistic removal
            // also added the target to removedUserIds
            // and filtered their rawExtraMemberRows.
            // Restoring members alone left a CURRENT
            // member on the revocation list (owner saw
            // "Allow removed members to rejoin" for
            // them) and dropped the extra rows a
            // full-set write must re-emit. Both come
            // back from the cloud snapshot.
            removedUserIds = cappedRemovedUserIds(
                cloudGroup.removedUserIds
            ),
            rawExtraMemberRows = cloudGroup.rawExtraMemberRows,
            serverTotalCount = members.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        )
    }

    // Adversarial trace fix (15 Dec 2026): a pending target/period
    // retry whose LOCAL owner list was already corrected (the caller
    // is no longer an owner locally) used to just clear the flag,
    // leaving the optimistic target/period on screen forever — the
    // merge cannot roll it back (the optimistic write carries the
    // newer updatedAtMillis). Fetch the cloud copy and roll the
    // local value back BEFORE clearing; a transient fetch failure
    // keeps the flag for the next refresh.
    private sealed interface CloudGroupFetch {
        data class Found(val group: GroupItem) : CloudGroupFetch
        data object Missing : CloudGroupFetch
        data object Failed : CloudGroupFetch
    }

    /**
     * P2-13: group ids the cloud lists this user in (the member-only
     * list query the rules allow), or null when the cloud cannot be
     * checked (offline / signed out / timeout) — callers then fall
     * back to the local max-5 check alone. One query per create/join.
     */
    /**
     * Round 2 Area B P2-14: groups counting toward [userId]'s max-5
     * (see GroupLogic.groupIdsCountingTowardLimit) — pending
     * deletes/leaves and stale local copies never block a slot.
     */
    private fun groupIdsCountingTowardLimit(
        context: Context,
        userId: String,
        excludeGroupId: String,
        cloudGroupIds: Set<String>?
    ): Set<String> {
        val localMemberIds = readAllGroups(context).values
            .filter { group -> group.members.any { it.userId == userId } }
            .mapTo(mutableSetOf()) { it.id }
        val pendingCreateOrJoin = pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), userId
        ) + pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS), userId
        )
        val pendingDeletes = pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS), userId
        ) + readStringSet(context, KEY_DELETED_GROUP_IDS)
            .mapNotNull { entry ->
                val (groupId, owner) = parsePendingEntry(entry)
                if (owner == null || owner == userId) groupId else null
            }
        val pendingLeaves = readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS)
            .mapNotNull { entry ->
                val parts = entry.split("|", limit = 2)
                if (parts.size == 2 && parts[1] == userId) parts[0] else null
            }.toSet()
        return GroupLogic.groupIdsCountingTowardLimit(
            localMemberGroupIds = localMemberIds,
            cloudGroupIds = cloudGroupIds,
            pendingCreateOrJoinGroupIds = pendingCreateOrJoin,
            pendingDeleteGroupIds = pendingDeletes,
            pendingLeaveGroupIds = pendingLeaves,
            excludeGroupId = excludeGroupId
        )
    }

    private suspend fun fetchCloudGroupIdsForUser(context: Context, userId: String): Set<String>? {
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid != userId) return null
        val snap = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups")
                    .whereArrayContains("memberIds", userId)
                    .limit(CLOUD_GROUPS_READ_LIMIT.toLong())
                    .get()
                    .await()
            }
        }.getOrNull() ?: return null
        if (!actorStillSignedIn(userId)) return null
        // Round 5 Area B P2: a cache snapshot proves nothing
        // about current cloud memberships (groups joined/left
        // on another device) — unproven, so callers fall back
        // to the local max-5 counting set.
        if (snap.metadata.isFromCache) return null
        return snap.documents.mapTo(mutableSetOf()) { it.id }
    }

    /**
     * Round 21 Area B F1: proven removal from a group.
     * The rules' group get arm denies ONLY a uid on
     * removedUserIds (every other signed-in uid may get
     * by the unguessable id), so a server PERMISSION_DENIED
     * on the get — valid id, actor still signed in — proves
     * the actor was owner-removed. Any other outcome
     * (success, missing, cache, transient) proves nothing.
     * Pure verdict for tests; the fetch below supplies it.
     */
    internal fun groupGetDenialProvesRemoved(
        permissionDenied: Boolean,
        actorSignedIn: Boolean,
        validGroupId: Boolean
    ): Boolean = permissionDenied && actorSignedIn && validGroupId

    /** Share verdict when the publish transaction denied. */
    internal fun shareOutcomeForPublishDenial(
        provenRemoved: Boolean
    ): ShareInviteOutcome =
        if (provenRemoved) {
            ShareInviteOutcome.BlockedNotMember
        } else {
            ShareInviteOutcome.Unpublished
        }

    private suspend fun provenRemovedFromGroup(
        context: Context,
        groupId: String,
        actorUserId: String
    ): Boolean {
        if (!isValidFirestoreId(groupId) ||
            !actorStillSignedIn(actorUserId)
        ) {
            return false
        }
        val db = firestoreOrNull(context) ?: return false
        val result = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId)
                    .get(Source.SERVER).await()
            }
        }
        return groupGetDenialProvesRemoved(
            permissionDenied =
                (result.exceptionOrNull()
                    as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED,
            actorSignedIn = actorStillSignedIn(actorUserId),
            validGroupId = isValidFirestoreId(groupId)
        )
    }

    private suspend fun fetchCloudGroup(context: Context, groupId: String): CloudGroupFetch {
        // Round 13 P3: malformed id never reaches document().
        if (!isValidFirestoreId(groupId)) return CloudGroupFetch.Failed
        val db = firestoreOrNull(context) ?: return CloudGroupFetch.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull()
            ?: return CloudGroupFetch.Failed
        if (authUser.uid.isBlank()) return CloudGroupFetch.Failed
        val doc = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId).get().await()
            }
        }.getOrNull() ?: return CloudGroupFetch.Failed
        // Round 13 P2: the fetch is judged under the account
        // that started it — a switch mid-fetch voids it.
        if (!actorStillSignedIn(authUser.uid)) {
            return CloudGroupFetch.Failed
        }
        // P3-17: a cache-only miss proves nothing (offline, doc
        // never cached) — Missing is only a server-confirmed absence.
        // Round 5 Area B P2: a cache HIT proves nothing either —
        // the doc may have been deleted / the user removed /
        // ownership changed since it was cached, and pending-op
        // retries were clearing flags (or rolling back) on that
        // stale proof. Found is server-confirmed only.
        if (doc.metadata.isFromCache) return CloudGroupFetch.Failed
        if (!doc.exists()) return CloudGroupFetch.Missing
        val parsed = parseFirestoreGroupDoc(doc.id, doc.data)
            ?: return CloudGroupFetch.Failed
        return CloudGroupFetch.Found(parsed)
    }

    /**
     * Round 3 Area B P1-3: a rename/target transaction writes from
     * the CLOUD base, so its result carries the cloud member rows.
     * Putting that straight into the registry clobbered the actor's
     * local row — unpushed taps (dirty, or simply newer than the
     * cloud row) vanished from the phone and the next delta diffed
     * against the reverted row. Merge the local row back over the
     * outcome when it is newer or still dirty.
     */
    internal fun withLocalMemberRow(
        outcome: GroupItem,
        local: GroupItem?,
        userId: String,
        preserveLocalRow: Boolean
    ): GroupItem {
        val localMember = local?.members?.firstOrNull { it.userId == userId }
            ?: return outcome
        val outcomeMember = outcome.members.firstOrNull { it.userId == userId }
            ?: return outcome
        if (!preserveLocalRow && localMember.updatedAtMillis <= outcomeMember.updatedAtMillis) {
            return outcome
        }
        val members = outcome.members.map {
            if (it.userId == userId) localMember else it
        }
        return outcome.copy(
            members = members,
            serverTotalCount = members.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            updatedAtMillis = maxOf(outcome.updatedAtMillis, local?.updatedAtMillis ?: 0L)
        )
    }

    /**
     * Round 4 Area B P3 + Round 5 Area B P2: merge a cloud-base
     * outcome into the registry without clobbering local intent
     * the outcome does not know about:
     * - dirty member rows of ANY account on this phone (the old
     *   merge preserved only the actor's row — another account's
     *   unpushed taps reverted and their delta diffed wrong), and
     *   any local row simply newer than the outcome row;
     * - local-only members whose own join is still pending
     *   (the outcome, written from the cloud base, does not
     *   list them yet — dropping them lost the joiner's local
     *   membership and the pending-join retry's member row);
     * - members with a pending removal stay OUT (the outcome
     *   still lists them until the removal lands — re-adding
     *   them resurrected a removed member on screen);
     * - pending rename / weekly-target / target-period / owner
     *   intent OF THE ACTOR still owed to the cloud. Round 5
     *   actor scope: another account's pending rename/target/
     *   owner intent no longer reverts the actor's just-landed
     *   write on screen (their stored pending value still
     *   retries on their own refresh).
     * The caller disables preservation for the field its own
     * write just landed (that pending value is superseded).
     * The whole read-merge-write runs under registryLock: the
     * old unlocked merge read the local copy, merged, and only
     * locked for the final put — a tap landing in between was
     * overwritten by the stale merged snapshot.
     */
    // Round 11 Area B P3-6: [outcomeFromCloud] = false for a
    // purely local outcome (offline local join) — its rows are
    // NOT on the server, so advancing other members' baselines
    // to them would make their next stats push diff to zero
    // and their counts would never reach the cloud.
    internal fun mergeOutcomePreservingLocalIntent(
        context: Context,
        outcome: GroupItem,
        actorUserId: String,
        preserveName: Boolean = true,
        preserveWeeklyTarget: Boolean = true,
        preserveTargetPeriod: Boolean = true,
        preserveOwners: Boolean = true,
        outcomeFromCloud: Boolean = true
    ): GroupItem {
        val (mergedGroup, droppedMemberIds) =
            synchronized(registryLock) {
        val local = getGroupById(context, outcome.id)
        val dirtyUserIds = readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
            .mapNotNull { entry ->
                val (entryGroupId, owner) = parsePendingEntry(entry)
                if (entryGroupId == outcome.id) owner else null
            }.toSet()
        fun actorHasPending(key: String) =
            hasPendingForUser(context, key, outcome.id, actorUserId)
        // Round 7 Area B P2 (intent scope): the registry copy
        // is SHARED between accounts on this phone — another
        // account's still-owed rename/target/period/owner
        // intent lives in that same local copy. The actor-only
        // scope reverted their intent on screen whenever the
        // actor's own write landed (their stored value still
        // retried later, but the screen lied meanwhile and a
        // later local write could compose over the reverted
        // copy). Preserve when ANY keyed account still owes
        // the field; the caller's just-landed flag only
        // supersedes the ACTOR's own intent.
        fun otherAccountHasPending(key: String) =
            readStringSet(context, key).any { entry ->
                val (entryGroupId, owner) = parsePendingEntry(entry)
                entryGroupId == outcome.id &&
                    owner != null && owner != actorUserId
            }
        fun preserveIntent(callerFlag: Boolean, key: String) =
            (callerFlag && actorHasPending(key)) ||
                otherAccountHasPending(key)
        val merged = mergeOutcomeGroup(
            local = local,
            outcome = outcome,
            dirtyUserIds = dirtyUserIds,
            pendingJoinUserIds = pendingJoinUserIdsForGroup(context, outcome.id),
            pendingRemovedUserIds =
                readPendingRemovedUserIdsByGroup(context)[outcome.id].orEmpty(),
            preserveName = preserveIntent(
                preserveName, KEY_PENDING_RENAME_SYNC_IDS
            ),
            preserveWeeklyTarget = preserveIntent(
                preserveWeeklyTarget, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS
            ),
            preserveTargetPeriod = preserveIntent(
                preserveTargetPeriod, KEY_PENDING_TARGET_PERIOD_SYNC_IDS
            ),
            preserveOwners = preserveIntent(
                preserveOwners, KEY_PENDING_OWNER_SYNC_IDS
            )
        )
        putGroupInRegistry(context, merged)
        // Round 10 Area B P2-4: an outcome merge adopts the
        // cloud-base rows it did not preserve — their
        // baselines advance too, or the next stats push
        // re-sends the adopted values as a fresh delta.
        // Round 11 Area B P3-6: only for a cloud outcome —
        // a local outcome's rows are not server truth.
        if (outcomeFromCloud) {
            advanceBaselinesForAdoptedMembers(
                context, outcome.id, local, outcome, merged
            )
        }
        // Round 31 Area B F1: same dropped-member tray
        // cancel as the remote merge — a cloud outcome
        // that no longer lists a local member (removed
        // in the cloud, discovered by this write)
        // retracts their Top 3 tray items. A purely
        // local outcome is not cloud truth and never
        // cancels.
        val mergedMemberIds = merged.members.mapTo(mutableSetOf()) {
            it.userId
        }
        val dropped = if (outcomeFromCloud) {
            local?.members
                ?.map { it.userId }
                ?.filter { it !in mergedMemberIds }
                .orEmpty()
        } else {
            emptyList()
        }
        merged to dropped
        }
        droppedMemberIds.forEach { droppedUserId ->
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, outcome.id, droppedUserId
                )
        }
        return mergedGroup
    }

    /** Pure merge behind [mergeOutcomePreservingLocalIntent]. */
    internal fun mergeOutcomeGroup(
        local: GroupItem?,
        outcome: GroupItem,
        dirtyUserIds: Set<String> = emptySet(),
        pendingJoinUserIds: Set<String> = emptySet(),
        pendingRemovedUserIds: Set<String> = emptySet(),
        preserveName: Boolean = false,
        preserveWeeklyTarget: Boolean = false,
        preserveTargetPeriod: Boolean = false,
        preserveOwners: Boolean = false,
        // Round 33 Area B F1: merge-time clock for the
        // future-stamp heal below.
        nowMillis: Long = System.currentTimeMillis()
    ): GroupItem {
        // Round 33 Area B F1: a beyond-window local
        // group/field stamp clamps to the outcome's
        // (cloud) stamp before the max below — keeping
        // it perpetuated the future stamp through every
        // merge and blocked celebration freshness
        // against the server confirmation forever.
        // Preserved intent still wins by its flag; only
        // the bogus stamp moves.
        val local = local?.let {
            healedFutureGroupStamps(
                it, nowMillis,
                ceilingMillis = outcome.updatedAtMillis
            )
        }
        val localByUid = local?.members.orEmpty().associateBy { it.userId }
        val outcomeMembers = outcome.members
            .filterNot { it.userId in pendingRemovedUserIds }
            .map { outcomeMember ->
                val localMember = localByUid[outcomeMember.userId]
                if (localMember != null) {
                    resolveMergedMemberRow(
                        local = localMember,
                        remote = outcomeMember,
                        preserveLocal = outcomeMember.userId in dirtyUserIds ||
                            localMember.updatedAtMillis > outcomeMember.updatedAtMillis
                    )
                } else {
                    outcomeMember
                }
            }
        val outcomeUids = outcomeMembers.mapTo(mutableSetOf()) { it.userId }
        // Round 7 Area B P2 (local-only real member): a
        // local-only member with unpushed (dirty) taps is a
        // real member whose join flag may already have
        // cleared (permanent-denial clear, another account's
        // outcome) — dropping them here erased their row and
        // stranded the dirty taps with no member to flush.
        // Pending-removed still wins over both.
        val pendingJoinMembers = local?.members.orEmpty().filter {
            it.userId !in outcomeUids &&
                it.userId !in pendingRemovedUserIds &&
                (it.userId in pendingJoinUserIds ||
                    it.userId in dirtyUserIds)
        }
        val members = outcomeMembers + pendingJoinMembers
        // Round 6 Area B P3 (outcome empty guard): an outcome
        // with no surviving members (empty cloud parse, every
        // member pending-removed) must never replace the local
        // copy with an ownerless empty group — keep local.
        if (members.isEmpty()) return local ?: outcome
        val memberIds = members.mapTo(mutableSetOf()) { it.userId }
        val owners = if (preserveOwners && local != null) {
            local.effectiveOwnerUserIds().filter { it in memberIds }
        } else {
            outcome.effectiveOwnerUserIds().filter { it in memberIds }
        }.ifEmpty { listOfNotNull(members.firstOrNull()?.userId) }
        val creator = outcome.creatorUserId
            .takeIf { it in memberIds }
            ?: members.firstOrNull()?.userId
            ?: outcome.creatorUserId
        return outcome.copy(
            name = if (preserveName && local != null) local.name else outcome.name,
            weeklyTargetCount =
                if (preserveWeeklyTarget && local != null) {
                    local.weeklyTargetCount
                } else {
                    outcome.weeklyTargetCount
                },
            targetPeriodKind =
                if (preserveTargetPeriod && local != null) {
                    local.targetPeriodKind
                } else {
                    outcome.targetPeriodKind
                },
            targetPeriodStartDateKey =
                if (preserveTargetPeriod && local != null) {
                    local.targetPeriodStartDateKey
                } else {
                    outcome.targetPeriodStartDateKey
                },
            targetPeriodEndDateKey =
                if (preserveTargetPeriod && local != null) {
                    local.targetPeriodEndDateKey
                } else {
                    outcome.targetPeriodEndDateKey
                },
            ownerUserIds = owners,
            creatorUserId = creator,
            members = members,
            serverTotalCount = members.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            updatedAtMillis = maxOf(
                outcome.updatedAtMillis, local?.updatedAtMillis ?: 0L
            ),
            // Round 14 P3-6 + Round 15 Area B P3-7: a stamp
            // describes the value actually kept. Preserved
            // local fields keep their own stamp; adopted
            // outcome fields stamp at the outcome's stamp /
            // version ONLY — the old max() let an adopted
            // cloud value inherit a FUTURE local stamp (an
            // optimistic edit this outcome superseded), so a
            // later legit cloud edit stamped earlier than
            // that future mark lost the field merge forever.
            fieldUpdatedAtMillis = GroupFieldStamps.ALL.associateWith { field ->
                val preserved = when (field) {
                    GroupFieldStamps.NAME -> preserveName
                    GroupFieldStamps.WEEKLY_TARGET -> preserveWeeklyTarget
                    GroupFieldStamps.TARGET_PERIOD -> preserveTargetPeriod
                    GroupFieldStamps.OWNERS -> preserveOwners
                    else -> false
                }
                val localStamp = local?.fieldStamp(field) ?: 0L
                if (preserved && local != null) {
                    if (localStamp > 0L) localStamp
                    else outcome.updatedAtMillis
                } else {
                    maxOf(
                        outcome.fieldStamp(field),
                        outcome.updatedAtMillis
                    )
                }
            }.filterValues { it > 0L }
        )
    }

    private fun rollbackLocalName(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            if (local.name == cloudGroup.name) return
            all[groupId] = local.copy(name = cloudGroup.name)
                .withFieldStamps(
                    cloudGroup.updatedAtMillis, GroupFieldStamps.NAME
                )
            writeAllGroups(context, all)
        }
    }

    private fun rollbackLocalWeeklyTarget(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            if (local.weeklyTargetCount == cloudGroup.weeklyTargetCount) return
            all[groupId] = local.copy(weeklyTargetCount = cloudGroup.weeklyTargetCount)
                .withFieldStamps(
                    cloudGroup.updatedAtMillis,
                    GroupFieldStamps.WEEKLY_TARGET
                )
            writeAllGroups(context, all)
        }
    }

    private fun rollbackLocalTargetPeriod(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            if (local.targetPeriodKind == cloudGroup.targetPeriodKind &&
                local.targetPeriodStartDateKey == cloudGroup.targetPeriodStartDateKey &&
                local.targetPeriodEndDateKey == cloudGroup.targetPeriodEndDateKey
            ) return
            all[groupId] = local.copy(
                targetPeriodKind = cloudGroup.targetPeriodKind,
                targetPeriodStartDateKey = cloudGroup.targetPeriodStartDateKey,
                targetPeriodEndDateKey = cloudGroup.targetPeriodEndDateKey
            ).withFieldStamps(
                cloudGroup.updatedAtMillis,
                GroupFieldStamps.TARGET_PERIOD
            )
            writeAllGroups(context, all)
        }
    }

    /**
     * Makes a member an owner. Only an existing owner can do this, and a
     * group can have at most MAX_GROUP_OWNERS owners.
     */
    suspend fun addGroupOwner(
        context: Context,
        userId: String,
        groupId: String,
        memberUserId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            if (deletionBlocked(context, userId)) {
                return@withLock Result.failure(deletionFailure())
            }
            // Round 28 F1: strict actor fence at mutex entry.
            if (!actorStillSignedIn(userId)) {
                return@withLock Result.failure(accountChangedFailure())
            }
            val allGroups = readAllGroups(context)
            val group = allGroups[groupId]
                ?: return@withLock Result.failure(IllegalStateException("Group not found."))
            if (!group.isOwner(userId)) {
                return@withLock Result.failure(IllegalStateException("Only a group owner can add owners."))
            }
            val owners = group.effectiveOwnerUserIds()
            if (memberUserId in owners) {
                return@withLock Result.failure(IllegalStateException("Already an owner."))
            }
            if (owners.size >= MAX_GROUP_OWNERS) {
                return@withLock Result.failure(IllegalStateException("A group can have at most $MAX_GROUP_OWNERS owners."))
            }
            if (group.members.none { it.userId == memberUserId }) {
                return@withLock Result.failure(IllegalStateException("Only a group member can become an owner."))
            }
            // Round 33 Area B F1: bounded owner-write
            // stamp (see renameGroupLocked).
            val nextUpdatedAt = tapResolvedNowMillis(
                group.updatedAtMillis, nowMillis
            )
            val updatedGroup = healedFutureGroupStamps(
                group, nowMillis
            ).copy(
                ownerUserIds = owners + memberUserId,
                updatedAtMillis = nextUpdatedAt
            ).withFieldStamps(
                nextUpdatedAt,
                GroupFieldStamps.OWNERS
            )
            putGroupInRegistry(context, updatedGroup)
            markGroupDirtyForSync(context, groupId, userId)
            // Groups sync: targeted owner transaction (a blind full-doc
            // set would be denied by the rules when the local copy is
            // stale on members). A failed write stays pending for the
            // refresh retry.
            // Fix 141 (Round 9 L2-P1-1): a failed cloud write must never
            // report success — the old code marked it pending and fell
            // through to Result.success, so the UI announced "is now a
            // group owner" while the cloud still said otherwise. The
            // local change stays (optimistic) and the pending flag retries
            // it, but the caller is told honestly that it is only saved
            // on this phone for now.
            // Fix 153 (Round 10 L2-P2-1): a permanent failure is not a
            // retry — when the caller is no longer an owner in the cloud
            // copy, no retry can ever land. Do NOT mark it pending (the
            // old code retried it forever behind the "will sync" lie);
            // correct the stale local list from the cloud copy instead.
            // Round 5 Area B P2: compose onto any still-pending
            // earlier owner change (sequential offline changes)
            // BEFORE the direct write — writing only this delta
            // onto the cloud (or storing only this intent on
            // failure) dropped the earlier change.
            val composedIntent = composeOwnerIntent(
                existingIntent = readPendingOwnerIntent(context, groupId, userId),
                newBase = owners,
                newProposed = updatedGroup.ownerUserIds
            )
            when (val outcome = updateGroupOwnersTransactionBestEffort(context, groupId, userId, composedIntent.second, nowMillis, intentBaseUserIds = composedIntent.first)) {
                is OwnerWriteOutcome.Written -> {
                    // P1-2: landed — clear any stale pending owner flag.
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    // Round 4 P3: adopt the merged cloud outcome
                    // (concurrent owner/rename/target changes)
                    // without clobbering local dirty rows or other
                    // pending intent.
                    val merged = mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId, preserveOwners = false
                    )
                    return@withLock Result.success(merged)
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(
                        IllegalStateException("You are no longer an owner of this group on the server — refresh to see the latest owners.")
                    )
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    // Round 7 P1: invalid ONLY because a proposed
                    // owner's join is still owed — keep the
                    // intent pending instead of clearing it and
                    // correcting the owed owner away.
                    if (ownerIntentWaitsForOwedJoin(
                            composedIntent.second,
                            outcome.cloudGroup.members.map { it.userId },
                            pendingJoinUserIdsForGroup(context, groupId)
                        )
                    ) {
                        markPendingOwnerSync(
                            context, groupId, pending = true, userId = userId,
                            intentBase = composedIntent.first,
                            intentProposed = composedIntent.second
                        )
                        return@withLock Result.failure(
                            IllegalStateException("Saved on this phone — will sync when the connection allows.")
                        )
                    }
                    // The proposed list is invalid against the cloud
                    // base — void, never pending; local owners are
                    // corrected from the cloud copy.
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(IllegalStateException(outcome.reason))
                }
                OwnerWriteOutcome.Failed, OwnerWriteOutcome.Denied -> {
                    if (outcome == OwnerWriteOutcome.Denied) {
                        recordPendingOpDenied(context, "owner|$groupId|$userId")
                    }
                    markPendingOwnerSync(
                        context, groupId, pending = true, userId = userId,
                        intentBase = composedIntent.first,
                        intentProposed = composedIntent.second
                    )
                    return@withLock Result.failure(
                        IllegalStateException("Saved on this phone — will sync when the connection allows.")
                    )
                }
            }
            Result.success(updatedGroup)
        }
    }

    /**
     * Removes an owner (demotes to plain member). Only an existing owner can
     * do this, and at least one owner must remain — the last owner can leave
     * the group instead, which passes ownership on.
     */
    suspend fun removeGroupOwner(
        context: Context,
        userId: String,
        groupId: String,
        memberUserId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<GroupItem> {
        return groupWriteMutex.withLock {
            if (deletionBlocked(context, userId)) {
                return@withLock Result.failure(deletionFailure())
            }
            // Round 28 F1: strict actor fence at mutex entry.
            if (!actorStillSignedIn(userId)) {
                return@withLock Result.failure(accountChangedFailure())
            }
            var allGroups = readAllGroups(context)
            var group = allGroups[groupId]
                ?: return@withLock Result.failure(IllegalStateException("Group not found."))
            // Fix 153 (Round 10 L2-P2-1 — the "Not an owner." trap): the
            // local owner list may be stale after a merge wipe reverted it
            // to the cloud copy while the detail screen still showed the
            // old list — Remove then failed "Not an owner." with no
            // explanation and no correction, and the stale button stayed.
            // When the local list says the action is impossible, re-read
            // the group from the server once and judge the FRESH list: if
            // the member IS an owner there, the local copy was stale the
            // other way and the removal proceeds; if not, fail saying
            // plainly that the list changed. Offline the refresh just
            // returns the local copy, so the same failure comes back.
            if (!group.isOwner(userId) || memberUserId !in group.effectiveOwnerUserIds()) {
                refreshSingleGroupFromServer(context, groupId)
                // Round 28 F1: the refresh awaited — a
                // sign-out/switch during it must not run
                // the local owner removal + pending flag
                // under no/other session.
                if (!actorStillSignedIn(userId)) {
                    return@withLock Result.failure(accountChangedFailure())
                }
                allGroups = readAllGroups(context)
                group = allGroups[groupId]
                    ?: return@withLock Result.failure(IllegalStateException("Group not found."))
            }
            if (!group.isOwner(userId)) {
                return@withLock Result.failure(IllegalStateException("You are no longer an owner of this group — the group list was updated."))
            }
            val owners = group.effectiveOwnerUserIds()
            if (memberUserId !in owners) {
                return@withLock Result.failure(IllegalStateException("That member is no longer an owner — the group list was updated."))
            }
            if (owners.size <= 1) {
                return@withLock Result.failure(IllegalStateException("At least one owner must remain."))
            }
            // Round 33 Area B F1: bounded owner-write
            // stamp (see renameGroupLocked).
            val nextUpdatedAt = tapResolvedNowMillis(
                group.updatedAtMillis, nowMillis
            )
            val updatedGroup = healedFutureGroupStamps(
                group, nowMillis
            ).copy(
                ownerUserIds = owners.filterNot { it == memberUserId },
                updatedAtMillis = nextUpdatedAt
            ).withFieldStamps(
                nextUpdatedAt,
                GroupFieldStamps.OWNERS
            )
            putGroupInRegistry(context, updatedGroup)
            markGroupDirtyForSync(context, groupId, userId)
            // Groups sync: targeted owner transaction (see addGroupOwner).
            // Fix 141 (Round 9 L2-P1-1): same honest-failure rule as
            // addGroupOwner — a failed cloud write is not a success.
            // Fix 153 (Round 10 L2-P2-1): same permanent-vs-transient
            // split as addGroupOwner — a caller who lost ownership in
            // the cloud must not retry forever behind "will sync".
            // Round 5 Area B P2: compose onto any still-pending
            // earlier owner change (sequential offline changes)
            // BEFORE the direct write — writing only this delta
            // onto the cloud (or storing only this intent on
            // failure) dropped the earlier change.
            val composedIntent = composeOwnerIntent(
                existingIntent = readPendingOwnerIntent(context, groupId, userId),
                newBase = owners,
                newProposed = updatedGroup.ownerUserIds
            )
            when (val outcome = updateGroupOwnersTransactionBestEffort(context, groupId, userId, composedIntent.second, nowMillis, intentBaseUserIds = composedIntent.first)) {
                is OwnerWriteOutcome.Written -> {
                    // P1-2: landed — clear any stale pending owner flag.
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    // Round 4 P3: adopt the merged cloud outcome
                    // (concurrent owner/rename/target changes)
                    // without clobbering local dirty rows or other
                    // pending intent.
                    val merged = mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId, preserveOwners = false
                    )
                    return@withLock Result.success(merged)
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(
                        IllegalStateException("You are no longer an owner of this group on the server — refresh to see the latest owners.")
                    )
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    // Round 7 P1: same owed-join guard as
                    // addGroupOwner — the surviving owner list
                    // may name a member whose join is owed.
                    if (ownerIntentWaitsForOwedJoin(
                            composedIntent.second,
                            outcome.cloudGroup.members.map { it.userId },
                            pendingJoinUserIdsForGroup(context, groupId)
                        )
                    ) {
                        markPendingOwnerSync(
                            context, groupId, pending = true, userId = userId,
                            intentBase = composedIntent.first,
                            intentProposed = composedIntent.second
                        )
                        return@withLock Result.failure(
                            IllegalStateException("Saved on this phone — will sync when the connection allows.")
                        )
                    }
                    markPendingOwnerSync(context, groupId, pending = false, userId = userId)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(IllegalStateException(outcome.reason))
                }
                OwnerWriteOutcome.Failed, OwnerWriteOutcome.Denied -> {
                    if (outcome == OwnerWriteOutcome.Denied) {
                        recordPendingOpDenied(context, "owner|$groupId|$userId")
                    }
                    markPendingOwnerSync(
                        context, groupId, pending = true, userId = userId,
                        intentBase = composedIntent.first,
                        intentProposed = composedIntent.second
                    )
                    return@withLock Result.failure(
                        IllegalStateException("Saved on this phone — will sync when the connection allows.")
                    )
                }
            }
            Result.success(updatedGroup)
        }
    }

    /**
     * Superseded in Run 4: Main Durood counts are strictly isolated from all groups and never flow into them.
     */
    @Suppress("UNUSED_PARAMETER")
    fun syncMainDuroodMemberStatsLocally(
        context: Context,
        userId: String,
        displayName: String,
        todayCount: Long,
        lifetimeTotalCount: Long,
        weeklyCount: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis()
    ): List<GroupItem> = emptyList()

    /**
     * Superseded in Run 4: Main Durood counts are strictly isolated from all groups and never push to them.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun pushMainDuroodMemberStatsToCloud(
        context: Context,
        userId: String,
        displayName: String,
        todayCount: Long,
        lifetimeTotalCount: Long,
        weeklyCount: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        targetGroupId: String? = null
    ) {
        return
    }

    /**
     * Pushes a single group's current member stats for [userId] via atomic Firestore transaction.
     */
    /**
     * Pushes one member's group stats to the cloud. SYNCED when the stats
     * are pushed — or when there is nothing to push (missing group/member,
     * which the caller treats as done, same as flushDirtyGroupsToCloud).
     * PUSHED_STALE when the push landed but the local member moved under
     * it (a tap during the up-to-8 s network window) — the caller must
     * keep the dirty flag so the remainder is pushed, not strand it.
     * FAILED on failure so the caller keeps the dirty flag and retries
     * later. (Fix 187: the old Boolean return cleared the flag on any
     * success, stranding mid-push taps.)
     * Round 1 P2-1: the old Unit return discarded the upsert result, so the
     * batch sync cleared the dirty flag before pushing and a failed push was
     * never retried.
     * Fix 188: the whole read → push → re-read runs under statsPushMutex
     * so two concurrent flushes cannot apply the same delta twice.
     */
    suspend fun pushGroupMemberSnapshotToCloud(
        context: Context,
        userId: String,
        groupId: String
    ): GroupStatsPushOutcome {
        if (userId.isBlank() || groupId.isBlank()) return GroupStatsPushOutcome.SYNCED
        // FAILED (not SYNCED) so the dirty flag survives for a
        // post-delete-failure retry instead of being cleared.
        if (deletionBlocked(context, userId)) return GroupStatsPushOutcome.FAILED
        return statsPushMutex.withLock {
            val group = getGroupById(context, groupId) ?: return@withLock GroupStatsPushOutcome.SYNCED
            val storedMember = group.members.firstOrNull { it.userId == userId } ?: return@withLock GroupStatsPushOutcome.SYNCED
            // Round 20 Area B P3: a synthesized "Friend" row
            // materializes with the profile's known name,
            // never the placeholder.
            val member = if (
                storedMember.displayName.isBlank() ||
                storedMember.displayName == "Friend"
            ) {
                val profileName = runCatchingCancellable {
                    DuroodRepository(context.applicationContext)
                        .getProfileOnce(userId)
                }.getOrNull()?.displayName
                    ?.let { boundedNonBlankOrNull(it) }
                    ?.takeIf { it != "Friend" }
                if (profileName != null) {
                    storedMember.copy(displayName = profileName)
                } else {
                    storedMember
                }
            } else {
                storedMember
            }
            // Fix 75 (21 Dec 2026): a group whose CREATE is still
            // pending has no cloud doc — the stats transaction
            // could only fail (the rules denied its existence
            // check, PERMISSION_DENIED banner on the owner's
            // phone) and the create retry sat behind a 1-hour
            // denial backoff. Land the pending create FIRST
            // (its upload carries the creator's current row,
            // counts included), publish the invite, then push
            // stats against the now-existing doc.
            if (hasPendingCreateForUser(context, groupId, userId)) {
                when (val createOutcome =
                    pushGroupToFirestoreOutcome(context, group)) {
                    PushGroupOutcome.Pushed -> {
                        markPendingCreateSync(
                            context, groupId,
                            pending = false, userId = userId
                        )
                        clearPendingOpBackoff(
                            context, "create|$groupId|$userId"
                        )
                        writeGroupInviteBestEffort(
                            context,
                            getGroupById(context, groupId) ?: group
                        )
                    }
                    is PushGroupOutcome.AlreadyInCloud -> {
                        markPendingCreateSync(
                            context, groupId,
                            pending = false, userId = userId
                        )
                        clearPendingOpBackoff(
                            context, "create|$groupId|$userId"
                        )
                        if (createOutcome.cloudGroup.members
                                .any { it.userId == userId }
                        ) {
                            writeGroupInviteBestEffort(
                                context, createOutcome.cloudGroup
                            )
                        }
                    }
                    PushGroupOutcome.Denied -> {
                        lastMemberStatsError =
                            "Group sync was rejected by the server " +
                                "(PERMISSION_DENIED) — will retry automatically."
                        return@withLock GroupStatsPushOutcome.FAILED
                    }
                    PushGroupOutcome.Failed ->
                        return@withLock GroupStatsPushOutcome.FAILED
                }
            }
            when (val result = upsertMemberStatsTransactionBestEffort(context, group.id, member)) {
                is MemberStatsTxResult.Pushed -> {
                    // Fix 187: only SYNCED when the registry still holds
                    // exactly what the push wrote (or the member/group is
                    // gone, leaving nothing to push). Fix 188: the
                    // comparison is against the merged member the push
                    // wrote (delta-applied), not the pre-push snapshot.
                    val current = getGroupById(context, groupId)?.members?.firstOrNull { it.userId == userId }
                        ?: return@withLock GroupStatsPushOutcome.SYNCED
                    // Round 10 Area B P1-1: counted fields decide,
                    // never the transaction's max+1 stamp.
                    if (memberStatsEqual(current, result.member)) {
                        GroupStatsPushOutcome.SYNCED
                    } else {
                        GroupStatsPushOutcome.PUSHED_STALE
                    }
                }
                MemberStatsTxResult.GroupMissing -> GroupStatsPushOutcome.SYNCED
                MemberStatsTxResult.MemberGone -> GroupStatsPushOutcome.MEMBER_GONE
                MemberStatsTxResult.Failed -> GroupStatsPushOutcome.FAILED
            }
        }
    }

    // Fix 320 (9 Dec 2026, owner order — replaces the Fix 313 mirror):
    // a member's GROUP-ONLY daily record for one group
    // (groups/{groupId}/member_history/{userId}), so any other member can
    // open it from the group. [days] is the group's own daily ledger —
    // only days with counts added INSIDE this group, never the personal
    // (main) Durood history. One small doc per member per group. The
    // write is a full set() (NOT merge): stale keys from the old
    // personal-history mirror must die instead of lingering under a
    // merge. Best-effort (returns false on any failure) — a failed
    // mirror never blocks counting or the group stats push; the next
    // sync retries it. Only the member themself may write their doc
    // (rules).
    suspend fun pushMemberHistoryToCloud(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        days: Map<String, Long>,
        dailyTarget: Int
    ): Boolean {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return false
        // Round 13 P3: malformed ids never reach document().
        if (!isValidFirestoreId(userId) ||
            !isValidFirestoreId(groupId)
        ) {
            return false
        }
        if (deletionBlocked(context, userId)) return false
        // Round 12 Area B P2-3: never write another account's
        // history doc (account switch mid-mirror) — the rules
        // deny it and the mirror would classify wrongly.
        if (authUidMismatch(userId)) return false
        val db = firestoreOrNull(context) ?: return false
        return try {
            val cleanName = canonicalGroupName(displayName, "Friend")
            // Round 7 Area B P2 (history push bounds): only
            // valid, non-future date keys with bounded counts,
            // capped at the rules' 4000-day limit (newest
            // kept) — an unbounded/invalid map was denied by
            // the rules forever and the mirror stayed owed.
            val daysMap = boundedHistoryDays(days)
            val data = mapOf(
                "userId" to userId,
                "displayName" to cleanName,
                "dailyTarget" to dailyTarget.coerceIn(1, 10_000_000),
                "days" to daysMap,
                "updatedAtMillis" to System.currentTimeMillis()
            )
            withTimeout(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId)
                    .collection("member_history").document(userId)
                    .set(data).await()
            }
            true
        } catch (_: TimeoutCancellationException) {
            // Round 9 Area B P2-1: the 8s op timeout is a
            // TRANSIENT failure, not caller cancellation —
            // TimeoutCancellationException IS a
            // CancellationException, so the old catch order
            // rethrew it and wedged every caller (history
            // loading forever, mirror never marked pending).
            false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Round 37 Area B F2: existing member_history day
     * entries whose value cannot be recovered as an
     * integral count (1.9, "5", true, a nested map — the
     * rules validate only that days is a map of at most
     * 4,000 entries, never the values). The fetch used to
     * truncate 1.9 into an invented 1 for display, and
     * the push merge truncated-and-rewrote it permanently
     * while a String day was dropped and erased by the
     * full-set write. Unrecoverable days are now carried
     * verbatim into the merge write — never invented,
     * never silently erased — unless the computed days
     * already carry that date (a real local count
     * supersedes the corrupt value) or the date is
     * explicitly excluded (an arrived history reduction
     * landing on that day). Only valid date keys count
     * as days; the result is newest-first and capped so
     * computed + preserved never exceeds the rules'
     * 4,000-entry map bound. Pure for tests.
     */
    // Round 38 Area B F3: preserved-corrupt size
    // bounds. The count cap alone let one huge string /
    // nested value ride verbatim into the full-set
    // write and exceed the Firestore 1 MiB doc limit,
    // bricking every mirror retry. A value over the
    // per-value bound, or past the total bound, is NOT
    // carried to the cloud; the caller preserves it
    // aside locally instead (see
    // corruptHistoryDaysNotCarried).
    internal const val MAX_PRESERVED_CORRUPT_VALUE_BYTES = 4_096
    internal const val MAX_PRESERVED_CORRUPT_TOTAL_BYTES = 65_536

    /**
     * Estimated Firestore size of an untrusted value,
     * bounded traversal: returns > [limit] as soon as
     * the estimate passes it, and treats excessive
     * depth / node count as oversized. Never walks an
     * unbounded nested structure to completion.
     */
    internal fun corruptValueSizeEstimate(
        value: Any?,
        limit: Int = MAX_PRESERVED_CORRUPT_VALUE_BYTES
    ): Int {
        var total = 0
        var nodes = 0
        // (value, depth) stack — iterative, depth-capped.
        val stack = ArrayDeque<Pair<Any?, Int>>()
        stack.addLast(value to 0)
        while (stack.isNotEmpty()) {
            val (current, depth) = stack.removeLast()
            nodes++
            if (nodes > 4_096 || depth > 20) return limit + 1
            total += when (current) {
                null -> 1
                is Boolean -> 1
                is Number -> 8
                // UTF-8 worst case per char is 3 bytes
                // for BMP text; length alone already
                // bounds the common huge-string case.
                is String -> current.length + 1
                is Map<*, *> -> {
                    for ((k, v) in current) {
                        stack.addLast(k to depth + 1)
                        stack.addLast(v to depth + 1)
                    }
                    1
                }
                is Collection<*> -> {
                    for (item in current) {
                        stack.addLast(item to depth + 1)
                    }
                    1
                }
                is Array<*> -> {
                    for (item in current) {
                        stack.addLast(item to depth + 1)
                    }
                    1
                }
                else -> current.toString().length + 1
            }
            if (total > limit) return total
        }
        return total
    }

    /**
     * Corrupt existing days split into (carried into
     * the merge write, not carried). A day is corrupt
     * when its value is not an integral count in the
     * valid range — Round 38 F3: an out-of-range
     * integral (-5, 200,000,000) is corrupt too; the
     * old integral check excluded it from preservation
     * while boundedHistoryDays dropped/coerced it, so
     * the full-set write erased or rewrote it silently.
     * Future corrupt days are excluded like future
     * integral days (never carried; they are not this
     * membership's arrived history). Oversized values
     * and values past the total size bound are not
     * carried — [notCarried] names them so the caller
     * preserves them aside locally; the write itself
     * can never brick on doc size. Newest first, so
     * the bounds keep the most recent corrupt days.
     */
    internal fun corruptHistoryDaysSplit(
        existingRawDays: Map<*, *>?,
        computedDateKeys: Set<String>,
        excludedDateKeys: Set<String>,
        maxPreserved: Int,
        today: LocalDate = LocalDate.now()
    ): Pair<Map<String, Any>, Map<String, Any>> {
        if (existingRawDays == null) {
            return emptyMap<String, Any>() to emptyMap()
        }
        val todayKey = today.toString()
        val corrupt = existingRawDays.entries
            .mapNotNull { (key, value) ->
                val dateKey = key as? String
                    ?: return@mapNotNull null
                if (!isValidGroupDateKey(dateKey) ||
                    dateKey > todayKey ||
                    dateKey in computedDateKeys ||
                    dateKey in excludedDateKeys ||
                    value == null
                ) {
                    return@mapNotNull null
                }
                val integral = integralLongOrNull(value)
                if (integral != null &&
                    integral in 0L..MAX_GROUP_DAY_COUNT
                ) {
                    return@mapNotNull null
                }
                dateKey to value
            }
            .sortedByDescending { it.first }
        val carried = LinkedHashMap<String, Any>()
        val notCarried = LinkedHashMap<String, Any>()
        var carriedBytes = 0
        for ((dateKey, value) in corrupt) {
            val size = corruptValueSizeEstimate(value)
            if (carried.size < maxPreserved &&
                size <= MAX_PRESERVED_CORRUPT_VALUE_BYTES &&
                carriedBytes + size <=
                MAX_PRESERVED_CORRUPT_TOTAL_BYTES
            ) {
                carried[dateKey] = value
                carriedBytes += size
            } else {
                notCarried[dateKey] = value
            }
        }
        return carried to notCarried
    }

    internal fun preservedCorruptHistoryDays(
        existingRawDays: Map<*, *>?,
        computedDateKeys: Set<String>,
        excludedDateKeys: Set<String>,
        maxPreserved: Int,
        today: LocalDate = LocalDate.now()
    ): Map<String, Any> = corruptHistoryDaysSplit(
        existingRawDays, computedDateKeys, excludedDateKeys,
        maxPreserved, today
    ).first

    /** Corrupt days the size/count bounds keep out of the write. */
    internal fun corruptHistoryDaysNotCarried(
        existingRawDays: Map<*, *>?,
        computedDateKeys: Set<String>,
        excludedDateKeys: Set<String>,
        maxPreserved: Int,
        today: LocalDate = LocalDate.now()
    ): Map<String, Any> = corruptHistoryDaysSplit(
        existingRawDays, computedDateKeys, excludedDateKeys,
        maxPreserved, today
    ).second

    /**
     * Round 12 Area B P2-2: mirror push as a TRANSACTION
     * merge. The old fetch-merge-full-set ran under only the
     * local mirrorMutex: another device's mirror landing
     * between this phone's fetch and its set() was silently
     * overwritten with the stale merge (newer days lost).
     * Here the existing doc is re-read INSIDE the
     * transaction and [computeDays] merges against that
     * fresh copy on every attempt, so a concurrent mirror
     * either lands first (and is merged) or retries against
     * this write. Returns the days written, or null on
     * failure/timeout (mirror stays owed; the merge is
     * idempotent, so a commit-after-timeout retry is safe).
     */
    private suspend fun pushMemberHistoryMergedToCloud(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        dailyTarget: Int,
        // Round 37 Area B F2: dates whose corrupt doc
        // value must NOT be preserved (arrived explicit
        // reductions landing on them).
        preserveExcludedDateKeys: Set<String> = emptySet(),
        computeDays: (existingDocDays: Map<String, Long>) -> Map<String, Long>
    ): Map<String, Long>? {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return null
        if (userId.isBlank() || groupId.isBlank()) return null
        if (!isValidFirestoreId(groupId) || !isValidFirestoreId(userId)) {
            return null
        }
        if (deletionBlocked(context, userId)) return null
        if (authUidMismatch(userId)) return null
        val db = firestoreOrNull(context) ?: return null
        val docRef = db.collection("groups").document(groupId)
            .collection("member_history").document(userId)
        // Round 38 Area B F3: corrupt days the size
        // bounds keep out of the write, captured from
        // the transaction's final attempt and preserved
        // aside locally after it lands (never inside the
        // transaction lambda, which may retry).
        var notCarriedCorruptDays: Map<String, Any> = emptyMap()
        val result = try {
            withTimeout(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val existingRawDays = if (snap.exists()) {
                        snap.data?.get("days") as? Map<*, *>
                    } else {
                        null
                    }
                    val existingDays = boundedHistoryDays(
                        existingRawDays
                            ?.entries?.mapNotNull { (key, value) ->
                                val dateKey = key as? String
                                    ?: return@mapNotNull null
                                // Round 37 Area B F2:
                                // integral only — 1.9 never
                                // truncates into an invented
                                // 1 the merge then rewrites
                                // permanently (see
                                // preservedCorruptHistoryDays).
                                val count = integralLongOrNull(value)
                                    ?: return@mapNotNull null
                                dateKey to count
                            }?.toMap().orEmpty(),
                        keepZeroDays = true
                    )
                    val daysMap = boundedHistoryDays(computeDays(existingDays))
                    // Round 37 Area B F2: carry unrecoverable
                    // existing days verbatim (bounded so the
                    // written map stays inside the rules'
                    // 4,000-entry cap) instead of erasing
                    // them with this full-set write.
                    // Round 38 Area B F3: size-bounded too;
                    // oversized corrupt days are not carried
                    // (preserved aside locally below) so the
                    // write can never brick on doc size.
                    val (preservedDays, notCarried) =
                        corruptHistoryDaysSplit(
                            existingRawDays = existingRawDays,
                            computedDateKeys = daysMap.keys,
                            excludedDateKeys = preserveExcludedDateKeys,
                            maxPreserved = 4_000 - daysMap.size
                        )
                    notCarriedCorruptDays = notCarried
                    if (daysMap.isEmpty() && existingDays.isEmpty()) {
                        // Round 38 Area B F3: no write only
                        // when the doc needs none. An
                        // excluded (explicitly reduced)
                        // corrupt day still sitting in the
                        // doc must be WRITTEN out — the old
                        // early return let the caller clear
                        // the reduce marker, and a later
                        // push preserved the reduced corrupt
                        // day back with the marker gone.
                        val excludedStillInDoc =
                            existingRawDays?.keys?.any { key ->
                                key is String &&
                                    key in preserveExcludedDateKeys
                            } == true
                        if (!excludedStillInDoc &&
                            notCarried.isEmpty()
                        ) {
                            return@runTransaction daysMap
                        }
                    }
                    tx.set(
                        docRef,
                        mapOf(
                            "userId" to userId,
                            "displayName" to canonicalGroupName(
                                displayName, "Friend"
                            ),
                            "dailyTarget" to
                                dailyTarget.coerceIn(1, 10_000_000),
                            "days" to (daysMap + preservedDays),
                            "updatedAtMillis" to System.currentTimeMillis()
                        )
                    )
                    daysMap
                }.await()
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (result != null && notCarriedCorruptDays.isNotEmpty()) {
            // Oversized / over-budget corrupt days were
            // dropped from the cloud doc by this write;
            // keep a bounded local copy aside instead of
            // erasing them without a trace.
            val repr = notCarriedCorruptDays.entries
                .joinToString("\n") { (dateKey, value) ->
                    "$groupId|$userId|$dateKey=" +
                        boundedLedgerCorruptRepr(value)
                }
            context.applicationContext
                .getSharedPreferences(
                    PREFS_NAME, Context.MODE_PRIVATE
                )
                .preserveCorruptRaw(
                    KEY_GROUP_DAILY_LEDGER_JSON, repr
                )
        }
        return result
    }

    // Fix 313: reads one member's history doc (one doc read). The caller
    // (MainViewModel) checks group membership locally first; the rules
    // enforce it again server-side. Returns failure on any error so the
    // screen can show Retry instead of an empty list.
    suspend fun fetchMemberHistory(
        context: Context,
        groupId: String,
        memberId: String,
        // Round 5 Area B P2: judging/writing callers (Top 3
        // ranking, the history mirror push) must not act on a
        // CACHE hit — stale days ranked a wrong Top 3 and
        // marked the week fired, and a mirror push merged over
        // (and could trim) a newer server doc it never read.
        // Display callers keep the cached copy.
        requireServerConfirmed: Boolean = false
    ): Result<MemberHistoryDoc> {
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(memberId)
        ) {
            return Result.failure(IllegalArgumentException("Group or member missing."))
        }
        val db = firestoreOrNull(context)
            ?: return Result.failure(IllegalStateException("Cloud is not available right now."))
        return try {
            val snapshot = withTimeout(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId)
                    .collection("member_history").document(memberId)
                    .get().await()
            }
            // Round 4 Area B P2: a CACHE miss proves nothing
            // (offline, doc never cached) — it is a transient
            // failure, never an empty history. The old empty
            // success made Top 3 rank the member 0 and mark the
            // week fired, and let the mirror push over a doc it
            // had never actually read. Only a server-confirmed
            // absence is an empty history.
            // Round 5 Area B P2: with [requireServerConfirmed] a
            // cache HIT is transient too (see the parameter).
            if (snapshot.metadata.isFromCache &&
                (!snapshot.exists() || requireServerConfirmed)
            ) {
                return Result.failure(
                    MemberHistoryFetchException(
                        permanent = false,
                        message = "Could not load history. Check your connection and try again."
                    )
                )
            }
            if (!snapshot.exists()) {
                return Result.success(MemberHistoryDoc(userId = memberId))
            }
            val data = snapshot.data.orEmpty()
            // Round 7 Area B P2 (history parse bounds): a
            // tampered doc must not carry invalid/future date
            // keys, overflow counts (sumOf wraps), an
            // unbounded day map, or unbounded name/target/
            // timestamp into ranking, sanitize or display.
            val days = boundedHistoryDays(
                (data["days"] as? Map<*, *>)?.entries?.mapNotNull { (key, value) ->
                    val dateKey = key as? String ?: return@mapNotNull null
                    // Round 37 Area B F2: integral only —
                    // a corrupt 1.9 / "5" day displays as
                    // absent, never as an invented 1 / 5.
                    val count = integralLongOrNull(value)
                        ?: return@mapNotNull null
                    dateKey to count
                }?.toMap().orEmpty(),
                keepZeroDays = true
            )
            Result.success(
                MemberHistoryDoc(
                    userId = memberId,
                    // Round 42 Area B N1: canonical
                    // bounded-prefix judge, never a
                    // whole-mega trim.
                    displayName = canonicalGroupName(
                        data["displayName"] as? String, ""
                    ),
                    // Round 37 Area B F2: integral only,
                    // as the days above — a float/string
                    // target or stamp reads absent (0),
                    // never truncated into an invented one.
                    dailyTarget = (integralLongOrNull(
                        data["dailyTarget"]
                    ) ?: 0L)
                        .coerceIn(0L, 10_000_000L).toInt(),
                    days = days,
                    updatedAtMillis = boundedTimestamp(
                        integralLongOrNull(
                            data["updatedAtMillis"]
                        ) ?: 0L
                    )
                )
            )
        } catch (_: TimeoutCancellationException) {
            // Round 9 Area B P2-1: slow network = transient
            // failure (Retry), never an escaping cancellation
            // (see pushMemberHistoryToCloud).
            Result.failure(
                MemberHistoryFetchException(
                    permanent = false,
                    message = "Could not load history. Check your connection and try again."
                )
            )
        } catch (e: CancellationException) {
            // P2-9: cancellation is not a load failure — swallowing
            // it let a cancelled period load write stale state.
            throw e
        } catch (e: Exception) {
            // Round 3 Area B P2-10: PERMISSION_DENIED is permanent
            // (removed from the group / dead group) — callers that
            // retry (Top 3 worker) must be able to tell it from a
            // transient failure instead of retrying forever.
            val permanent = (e as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            Result.failure(
                MemberHistoryFetchException(
                    permanent = permanent,
                    message = "Could not load history. Check your connection and try again."
                )
            )
        }
    }

    /**
     * Round 7 Area B P2: the one history-days bound, shared
     * by parse and push — valid date keys only, never future
     * days, counts in the rules' range, at most 4000 days
     * (the newest survive; older days are beyond every
     * period view and the rules cap).
     */
    internal fun boundedHistoryDays(
        days: Map<String, Long>,
        today: LocalDate = LocalDate.now(),
        keepZeroDays: Boolean = false
    ): Map<String, Long> {
        val todayKey = today.toString()
        return days.entries
            .filter { (dateKey, count) ->
                (count > 0L || (keepZeroDays && count == 0L)) &&
                    dateKey <= todayKey && isValidGroupDateKey(dateKey)
            }
            .sortedByDescending { it.key }
            .take(4_000)
            .associate { it.key to it.value.coerceIn(0L, 100_000_000L) }
    }

    /** P2-10: [permanent] = PERMISSION_DENIED (denied/dead group). */
    class MemberHistoryFetchException(
        val permanent: Boolean,
        message: String
    ) : IllegalStateException(message)

    /**
     * Mirrors [userId]'s group-only daily ledger into the group's
     * member_history doc. Shared by the foreground flush
     * (MainViewModel) and the background flush (P2-11:
     * flushDirtyGroupsToCloud / SyncWorker / floating batch) — the
     * background path used to push stats only, leaving other
     * members' period views stale until a foreground flush.
     *
     * P1-1: when the existing doc's days exceed the local
     * members[] aggregates, the aggregates are refreshed from the
     * server FIRST — a stale local row (other-device taps, sign-out)
     * must never trim legit doc days. mergeMemberHistoryDaysForPush
     * additionally caps at max(local, doc-implied).
     */
    suspend fun mirrorMemberHistoryForGroup(
        context: Context,
        userId: String,
        groupId: String,
        fallbackDisplayName: String = ""
    ) {
        // P2-5: one mirror at a time; the ledger and doc are
        // re-read inside the lock, so a queued mirror always
        // merges the newest days, never its call-time copy.
        mirrorMutex.withLock {
            mirrorMemberHistoryForGroupLocked(
                context, userId, groupId, fallbackDisplayName
            )
        }
    }

    private suspend fun mirrorMemberHistoryForGroupLocked(
        context: Context,
        userId: String,
        groupId: String,
        fallbackDisplayName: String = ""
    ) {
        if (deletionBlocked(context, userId)) return
        var group = getGroupById(context, groupId) ?: run {
            markPendingMirrorSync(context, groupId, userId, pending = false)
            return
        }
        if (group.type != GroupType.MAIN_DUROOD) {
            markPendingMirrorSync(context, groupId, userId, pending = false)
            return
        }
        // Fix 315: mirror ONLY while still a member.
        if (group.members.none { it.userId == userId }) {
            markPendingMirrorSync(context, groupId, userId, pending = false)
            return
        }
        // Round 12 Area B P2-2/P3-4: owed from the first
        // instant — a cancellation anywhere below (fetch,
        // refresh, push) leaves the flag set for the retry
        // paths instead of silently dropping the mirror.
        // Only a landed push with an unmoved ledger and no
        // future days clears it (below).
        markPendingMirrorSync(context, groupId, userId, pending = true)
        seedGroupDailyLedgerTodayIfMissing(context, groupId, group, userId)
        // P2-5: a failed doc fetch leaves the mirror OWED — mark it
        // so hasPendingGroupOps wakes SyncWorker and refresh retries
        // it, instead of waiting for the next tap.
        val existingDoc = fetchMemberHistory(
            context, groupId, userId, requireServerConfirmed = true
        ).getOrNull() ?: run {
            markPendingMirrorSync(context, groupId, userId, pending = true)
            return
        }
        val selfMember = group.members.firstOrNull { it.userId == userId }
        val docTotal = existingDoc.days.values.sumOf { it.coerceAtLeast(0L) }
        val today = LocalDate.now()
        val (weekStart, weekEnd) = isoWeekRange(today)
        val docExceedsAggregates = selfMember != null && (
            docTotal > selfMember.lifetimeTotalCount ||
                (existingDoc.days[today.toString()] ?: 0L) >
                    selfMember.effectiveTodayCount(today.toString()) ||
                sumDaysInRange(existingDoc.days, weekStart, weekEnd) >
                    selfMember.effectiveWeeklyCount(GroupLogic.currentIsoWeekKey(today))
            )
        var aggregatesConfirmed = false
        if (docExceedsAggregates) {
            // Aggregates may be stale — refresh them before judging
            // the doc days against them. P2-6: only a SERVER-
            // confirmed refresh (not cache, not a failed read
            // serving local) proves the excess is leak; then the
            // push caps to the refreshed aggregates exactly and
            // self-cleans the doc. A failed refresh keeps the
            // max-cap, which still protects legit doc days.
            val (_, serverConfirmed) =
                refreshSingleGroupFromServerOutcome(context, groupId)
            group = getGroupById(context, groupId) ?: run {
                markPendingMirrorSync(context, groupId, userId, pending = false)
                return
            }
            if (group.members.none { it.userId == userId }) {
                markPendingMirrorSync(context, groupId, userId, pending = false)
                return
            }
            seedGroupDailyLedgerTodayIfMissing(context, groupId, group, userId)
            val refreshedMember = group.members.firstOrNull { it.userId == userId }
            // Round 4 Area B P2: ANY excess (lifetime OR today OR
            // week) against the server-confirmed aggregates proves
            // leak. The old check required lifetime excess, so a
            // leak that only inflated today/this week (total still
            // under lifetime) never self-cleaned — the max-cap
            // preserved it on every push forever.
            // Round 5 Area B P1: a synthesized zero row (no
            // members[] row in the cloud doc) can never confirm
            // the aggregates — confirming against its zeros
            // capped the push to empty and wiped the doc.
            // Round 20 Area B P3: a zero materialized row
            // with history days but no baseline on this
            // phone never confirms (see
            // historyAggregatesConfirmable).
            aggregatesConfirmed = serverConfirmed &&
                historyAggregatesConfirmable(
                    refreshedMember, docTotal,
                    readLastSyncedMember(context, groupId, userId) != null
                ) && refreshedMember != null && (
                docTotal > refreshedMember.lifetimeTotalCount ||
                    (existingDoc.days[today.toString()] ?: 0L) >
                        refreshedMember.effectiveTodayCount(today.toString()) ||
                    sumDaysInRange(existingDoc.days, weekStart, weekEnd) >
                        refreshedMember.effectiveWeeklyCount(
                            GroupLogic.currentIsoWeekKey(today)
                        )
                )
        }
        val profile = runCatchingCancellable {
            DuroodRepository(context.applicationContext).getProfileOnce(userId)
        }.getOrNull()
        // Round 42 Area B N5: length before blank —
        // a mega profile/fallback/doc name falls
        // through instead of being scanned whole
        // (and composed into the mirror write).
        val displayName = boundedNonBlankOrNull(profile?.displayName)
            ?: boundedNonBlankOrNull(fallbackDisplayName)
            // Round 20 Area B P3: a synthesized "Friend" row
            // must not overwrite the history doc's known name.
            ?: boundedNonBlankOrNull(existingDoc.displayName)
                ?.takeIf { it != "Friend" }
            ?: group.members.firstOrNull { it.userId == userId }?.displayName
            ?: "Friend"
        val ledgerDays = readGroupDailyLedgerForGroup(context, groupId, userId)
        // Round 12 Area B P3-4: storage snapshot INCLUDING
        // future days — the display-filtered read hid a
        // future tap landing during the push.
        val ledgerStorageBefore =
            getGroupDailyLedgerSnapshot(context, userId)[groupId].orEmpty()
        val memberRow = group.members.firstOrNull { it.userId == userId }
        // Round 13 P2: explicit reductions owed (see
        // markPendingHistoryReduce) — only arrived days can
        // land now; a future reduce stays owed with its day.
        val reduceDays = readPendingHistoryReduceDays(
            context, groupId, userId
        )
        val arrivedReduceDays = reduceDays.filterKeys {
            it <= today.toString()
        }
        val cleanDaysToPush = mergeMemberHistoryDaysForPush(
            existingDocDays = existingDoc.days,
            ledgerDays = ledgerDays,
            groupCreatedAtMillis = group.createdAtMillis,
            member = memberRow,
            explicitReduceDays = arrivedReduceDays,
            aggregatesConfirmed = aggregatesConfirmed
        )
        if (cleanDaysToPush.isEmpty() && existingDoc.days.isEmpty() &&
            arrivedReduceDays.isEmpty()
        ) {
            // Nothing on either side and no reduction
            // owed. Round 38 Area B F3: with an arrived
            // reduction owed this early return cleared
            // the marker WITHOUT writing the exclusion —
            // existingDoc.days is integral-only, so a
            // corrupt raw day on the reduced date was
            // invisible here, stayed in the doc, and a
            // later push preserved it back with the
            // marker gone. A reduction owed falls
            // through to the transaction push, which
            // writes the exclusion (or proves the doc
            // holds no such day) before the marker
            // clears below.
            // P3-4: future days alone keep the mirror owed
            // until their date arrives (future-only, P3).
            if (hasFutureLedgerDays(context, groupId, userId)) {
                markPendingMirrorFutureOnly(context, groupId, userId)
            } else {
                markPendingMirrorSync(
                    context, groupId, userId, pending = false
                )
            }
            return
        }
        // Round 12 Area B P2-2: transaction merge against the
        // FRESH doc (see pushMemberHistoryMergedToCloud) —
        // another device's mirror landing after our fetch is
        // merged, never overwritten. The confirmed-aggregates
        // cap applies only when the fresh doc is the one we
        // judged; a changed doc reverts to the max-cap so
        // legit other-device days are never trimmed as leak.
        val pushedDays = pushMemberHistoryMergedToCloud(
            context = context,
            userId = userId,
            displayName = displayName,
            groupId = groupId,
            dailyTarget = profile?.dailyTarget?.takeIf { it > 0 }
                ?: existingDoc.dailyTarget.takeIf { it > 0 }
                ?: 1,
            // Round 37 Area B F2: an arrived reduction
            // landing on a day supersedes any corrupt doc
            // value there — never preserve it back over
            // the reduction.
            preserveExcludedDateKeys = arrivedReduceDays.keys
        ) { freshDocDays ->
            mergeMemberHistoryDaysForPush(
                existingDocDays = freshDocDays,
                ledgerDays = ledgerDays,
                groupCreatedAtMillis = group.createdAtMillis,
                member = memberRow,
                explicitReduceDays = arrivedReduceDays,
                aggregatesConfirmed = aggregatesConfirmed &&
                    freshDocDays == existingDoc.days
            )
        }
        // P2-5: owed until the push lands — and still owed
        // when the ledger moved during the push (a tap added
        // days this doc does not carry yet). Clearing then
        // stranded those days until some later tap/flush.
        // P3-4: future days keep it owed until they arrive.
        val ledgerMovedDuringPush =
            getGroupDailyLedgerSnapshot(context, userId)[groupId]
                .orEmpty() != ledgerStorageBefore
        if (pushedDays != null) {
            // Round 13 P2: the reduction landed in the doc —
            // clear exactly the markers this push applied
            // (a marker retargeted mid-push does not match
            // and stays owed).
            clearPendingHistoryReduceDays(
                context, groupId, userId, arrivedReduceDays
            )
        }
        when {
            pushedDays == null || ledgerMovedDuringPush ->
                markPendingMirrorSync(
                    context, groupId, userId, pending = true
                )
            hasFutureLedgerDays(context, groupId, userId) ->
                // Round 13 P3: arrived days mirrored; only
                // future days remain owed.
                markPendingMirrorFutureOnly(context, groupId, userId)
            else -> markPendingMirrorSync(
                context, groupId, userId, pending = false
            )
        }
    }

    /**
     * Round 32 Area B F1: future-clock stamps beyond
     * the create path. Round 31 re-stamped a denied
     * pending CREATE, but a join carrying a future
     * joinedAt (local row written while the clock ran
     * ahead, corrected since), a tap resolved against
     * a future group stamp, and the stats transaction
     * max+1 all kept stamping past the rules window
     * (server time + 600s, isValidGroup /
     * isValidMemberRow) — denied until real time
     * caught up, and the join denial classified
     * PERMANENT, killing the pending join. The rules
     * judge a stamp only against request.time, never
     * against the stored stamp (no monotonic arm in
     * groupMemberStatsUpdate / groupSelfJoin /
     * groupMemberRowsGuard), so re-stamping a
     * beyond-window stamp back to [nowMillis] lands.
     * Stamps inside the window stand (a small clock
     * skew keeps its monotonic +1).
     */
    internal fun clampStampToRulesWindow(
        stamp: Long,
        nowMillis: Long
    ): Long =
        if (stamp > nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS) {
            nowMillis
        } else {
            stamp
        }

    /** True when [member] carries a beyond-window stamp. */
    internal fun memberHasFutureStamp(
        member: GroupMemberProgress,
        nowMillis: Long
    ): Boolean {
        val limit = nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
        return member.updatedAtMillis > limit ||
            member.joinedAtMillis > limit
    }

    /** [member] with beyond-window stamps re-stamped to now. */
    internal fun restampedFutureMember(
        member: GroupMemberProgress,
        nowMillis: Long
    ): GroupMemberProgress = member.copy(
        updatedAtMillis = clampStampToRulesWindow(
            member.updatedAtMillis, nowMillis
        ),
        joinedAtMillis = clampStampToRulesWindow(
            member.joinedAtMillis, nowMillis
        )
    )

    /**
     * Round 33 Area B F1: heal a group's beyond-window
     * GROUP / FIELD stamps (an owner write made while
     * the clock ran ahead, corrected since). The
     * optimistic local stamp never healed without a
     * tap/flush: the pending write landed in the cloud
     * at a real stamp, but every merge kept the future
     * local stamp (max), the next owner write stamped
     * future + 1 again, and celebration freshness
     * (group.updatedAtMillis <= the server
     * confirmation's group version) failed week after
     * week on an untapped group, suppressing the
     * weekly MISSED notice. A beyond-window stamp is
     * proven bogus — the rules would deny it — so it
     * clamps to [ceilingMillis] (the cloud stamp on a
     * merge, so the healed copy is exactly the
     * confirmed version; [nowMillis] for a purely
     * local owner write), never above [nowMillis].
     * Stamps inside the window stand untouched, so
     * within-window monotonicity (a small skew's +1,
     * an unconfirmed local version blocking freshness)
     * is preserved. Member rows heal on their own
     * paths (tap / stats / join).
     */
    internal fun healedFutureGroupStamps(
        group: GroupItem,
        nowMillis: Long,
        ceilingMillis: Long = nowMillis
    ): GroupItem {
        val limit = nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
        val healedStamp = minOf(ceilingMillis, nowMillis)
        fun heal(stamp: Long): Long =
            if (stamp > limit) healedStamp else stamp
        val updatedAt = heal(group.updatedAtMillis)
        val fieldStamps = group.fieldUpdatedAtMillis
            .mapValues { (_, stamp) -> heal(stamp) }
        if (updatedAt == group.updatedAtMillis &&
            fieldStamps == group.fieldUpdatedAtMillis
        ) {
            return group
        }
        return group.copy(
            updatedAtMillis = updatedAt,
            fieldUpdatedAtMillis = fieldStamps
        )
    }

    /**
     * Round 32 Area B F1: the stamp a tap / stats push
     * resolves against an existing stamp. Normal case
     * keeps the monotonic max(existing + 1, now),
     * capped at the rules window; a beyond-window
     * existing stamp (future clock, corrected since)
     * stamps [nowMillis] instead of perpetuating
     * future + 1 forever.
     */
    internal fun tapResolvedNowMillis(
        existingStampMillis: Long,
        nowMillis: Long
    ): Long =
        if (existingStampMillis >
            nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
        ) {
            nowMillis
        } else {
            minOf(
                maxOf(existingStampMillis + 1L, nowMillis),
                nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
            )
        }

    /**
     * Round 34 Area B F2: a removal write's requested
     * "now" bounded against the real clock. Leave /
     * owner-remove passed their local updatedAtMillis
     * as the transaction nowMillis, so a future local
     * stamp (clock ahead, corrected since) made the
     * transaction stamp future + 1 and the rules
     * denied the first attempt; pending retries pass
     * a fresh now and self-healed, but the
     * account-delete requireCloudLeave path has no
     * pending fallback and loop-blocked until a merge
     * healed the stamp. A requested now beyond the
     * rules window ahead of the real now is proven
     * bogus and resolves to the real now; a past or
     * within-window request stands (monotonic +1
     * against the base is tapResolvedNowMillis' job).
     */
    internal fun boundedGroupWriteNowMillis(
        requestedNowMillis: Long,
        realNowMillis: Long
    ): Long =
        if (requestedNowMillis >
            realNowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
        ) {
            realNowMillis
        } else {
            requestedNowMillis
        }

    /**
     * Round 34 Area B F2: the group a leave /
     * owner-remove / clear-removed write stamps —
     * beyond-window group/field stamps healed first
     * (Round 33 treatment), then the bounded
     * tapResolvedNowMillis stamp instead of the old
     * unbounded max(now, stamp + 1) that perpetuated
     * a future stamp into the cloud write and the
     * local registry. Within-window stamps keep
     * monotonic +1, capped at the rules window.
     */
    internal fun healedGroupForRemovalWrite(
        group: GroupItem,
        nowMillis: Long
    ): GroupItem =
        healedFutureGroupStamps(group, nowMillis).copy(
            updatedAtMillis = tapResolvedNowMillis(
                group.updatedAtMillis, nowMillis
            )
        )

    /**
     * Round 32 Area B F1: a join denial is PERMANENT
     * only when it cannot be a future-stamp denial.
     * A member row carrying beyond-window stamps is
     * re-stampable, so its denial is transient — the
     * pending join stays owed and the retry re-stamps
     * (joinMemberInFirestoreTransaction) instead of
     * the intent dying as "invite code cannot be
     * used".
     */
    internal fun joinDenialIsPermanent(
        member: GroupMemberProgress,
        nowMillis: Long,
        permissionDenied: Boolean,
        stillSignedIn: Boolean
    ): Boolean =
        permissionDenied && stillSignedIn &&
            !memberHasFutureStamp(member, nowMillis)

    /**
     * The member row a join writes. An existing row's counts AND its
     * weeklyDateKey carry over — dropping the week key (the old
     * payload) zeroed the member's effective weekly count. A new
     * member starts at 0 in the current week.
     */
    internal fun joinMemberPayload(
        existingMember: GroupMemberProgress?,
        userId: String,
        displayName: String,
        todayDateKey: String,
        currentWeekKey: String,
        nowMillis: Long
    ): GroupMemberProgress = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = existingMember?.todayCount ?: 0L,
        todayDateKey = existingMember?.todayDateKey ?: todayDateKey,
        lifetimeTotalCount = existingMember?.lifetimeTotalCount ?: 0L,
        weeklyCount = existingMember?.weeklyCount ?: 0L,
        weeklyDateKey = existingMember?.weeklyDateKey
            ?.takeIf { isValidIsoWeekKey(it) }
            ?: currentWeekKey,
        updatedAtMillis = nowMillis,
        // Round 32 Area B F1: a preserved joinedAt from
        // a future-clock local row re-stamps to now —
        // beyond the rules window it denied the join
        // permanently. Inside the window it stands.
        joinedAtMillis = clampStampToRulesWindow(
            existingMember?.joinedAtMillis?.takeIf { it > 0L }
                ?: nowMillis,
            nowMillis
        )
    )

    private fun currentWeekKey(today: LocalDate = LocalDate.now()): String {
        val weekFields = WeekFields.ISO
        val week = today.get(weekFields.weekOfWeekBasedYear())
        val year = today.get(weekFields.weekBasedYear())
        return String.format(Locale.US, "%04d-W%02d", year, week)
    }

    // Round 9 Area B P3 (day cap at add time): one day / one
    // week can never exceed 100,000,000 — the bound the ledger
    // read (drops the day), the registry parse (caps the row)
    // and the history push (coerces) already enforce. Repeated
    // + Custom adds used to push past it, so the day vanished
    // from the ledger while members[] kept a capped row and
    // the three stores disagreed. A positive delta is clamped
    // to the smallest headroom across today / week / ledger
    // day (same clamp the personal counter applies).
    // Round 10 Area B P2-6: a REDUCE is clamped the same
    // way — to the smallest current value across today /
    // week / ledger day / lifetime. The old per-field floor
    // let reduce > today zero today+ledger while lifetime
    // fell by the full amount, so history sum and lifetime
    // disagreed forever. One consistent amount moves every
    // store, or none of them.
    internal const val MAX_GROUP_DAY_COUNT = 100_000_000L

    // Round 12 Area B P3-5: the lifetime invariant — a
    // member row's lifetime never exceeds this (registry
    // parse / rules bound). The delta clamp must respect
    // it too: an add near the cap used to move today/week/
    // ledger by the full amount while lifetime clamped
    // short, so history sum and lifetime disagreed forever.
    internal const val MAX_GROUP_LIFETIME_COUNT = 1_000_000_000_000L

    /**
     * Round 12 Area B P3-5: a partially-applied adjust —
     * [appliedDelta] of [requestedDelta] landed (cap
     * headroom ran out). Returned as Result.failure so the
     * caller REPORTS it instead of a silent full success;
     * the applied part is already persisted + dirty-flagged,
     * and [group] is the updated copy.
     */
    class PartialGroupCountException(
        val appliedDelta: Long,
        val requestedDelta: Long,
        val group: GroupItem
    ) : IllegalStateException(
        if (requestedDelta > 0L) {
            "Only $appliedDelta of $requestedDelta was added — " +
                "the count is at its maximum."
        } else {
            "Only ${-appliedDelta} of ${-requestedDelta} was " +
                "reduced — nothing more can be reduced today."
        }
    )

    internal fun cappedGroupCountDelta(
        delta: Long,
        currentValues: List<Long>,
        // Lifetime bounds a reduce (floor) and, since Round
        // 12 P3-5, an add too (MAX_GROUP_LIFETIME_COUNT
        // headroom). Long.MAX_VALUE = lifetime unknown, no
        // lifetime bound either way beyond the floor list.
        lifetimeTotalCount: Long = Long.MAX_VALUE
    ): Long {
        if (delta < 0L) {
            val floor = (currentValues + lifetimeTotalCount)
                .minOfOrNull { it.coerceAtLeast(0L) }
                ?: return delta
            return maxOf(delta, -floor)
        }
        if (delta == 0L) return delta
        var headroom = currentValues.minOfOrNull {
            (MAX_GROUP_DAY_COUNT - it.coerceAtLeast(0L)).coerceAtLeast(0L)
        } ?: MAX_GROUP_DAY_COUNT
        if (lifetimeTotalCount != Long.MAX_VALUE) {
            headroom = minOf(
                headroom,
                (MAX_GROUP_LIFETIME_COUNT -
                    lifetimeTotalCount.coerceAtLeast(0L)).coerceAtLeast(0L)
            )
        }
        return minOf(delta, headroom)
    }

    // Round 10 Area B P3-14: the week an adjust belongs to
    // is the week of the CALLER's date, never repo-now —
    // mixing them stamped a caller-dated todayCount into a
    // different week's weeklyCount around midnight/week
    // rollover (and in every dated test/backfill).
    internal fun weekKeyForDateKey(dateKey: String): String {
        val date = runCatching { LocalDate.parse(dateKey) }.getOrNull()
            ?: LocalDate.now()
        return currentWeekKey(date)
    }

    /**
     * Adds or reduces a count strictly inside the specified MAIN_DUROOD group for [userId].
     * Positive [delta] adds to this group's today + weekly + lifetime counts; negative [delta]
     * reduces them (clamped >= 0L). Completely isolated from Room main counter, global stats, and 50k badges.
     */
    suspend fun adjustMainGroupCount(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        delta: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        pushToCloud: Boolean = false,
        // Round 18 Area A P2-1: bounded group-lock wait
        // (floating pill, see FLOATING_TAP_GROUP_LOCK_WAIT_MILLIS).
        // Null = wait unboundedly (in-app callers).
        lockWaitMillis: Long? = null
    ): Result<GroupItem> {
        // Fix 322 Step 6: group taps used to do the full-registry JSON
        // parse + serialize, the ledger read/write and the dirty-flag
        // write on the CALLER's thread — the tap handlers run on Main,
        // so every tap did disk I/O on the UI thread. Move all of it to
        // IO; the mutex still serialises taps.
        return withContext(Dispatchers.IO) {
            val locked: suspend () -> Result<GroupItem> = {
                adjustMainGroupCountLocked(
                    context = context,
                    userId = userId,
                    displayName = displayName,
                    groupId = groupId,
                    delta = delta,
                    todayDateKey = todayDateKey,
                    nowMillis = nowMillis,
                    pushToCloud = pushToCloud
                )
            }
            if (lockWaitMillis == null) {
                groupWriteMutex.withLock { locked() }
            } else {
                withMutexBoundedWait(
                    groupWriteMutex, lockWaitMillis, locked
                ) ?: Result.failure(
                    IllegalStateException(
                        "Group is busy — please tap again."
                    )
                )
            }
        }
    }

    suspend fun adjustMainGroupCountLocked(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        delta: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        pushToCloud: Boolean = false
    ): Result<GroupItem> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: deliberately NO actorStillSignedIn
        // entry fence here (unlike rename/leave/delete):
        // the tap was already made by the actor and this
        // writes only the actor's own dirty-flagged local
        // row — fencing a queued tap behind a refresh
        // would silently lose a legitimately-made count
        // on sign-out. The cloud push fences itself.
        if (delta == 0L) {
            return Result.failure(IllegalArgumentException("Enter an amount greater than 0."))
        }
        // Round 12 Area B P3-5: applied amount, for the
        // partial-applied report after the lock.
        var appliedDeltaOuter = delta
        // Registry-lock fix: the read->write segment (registry + ledger
        // + dirty flag) is synchronous prefs work — hold registryLock
        // so a refresh/listener merge cannot interleave and clobber
        // this tap. Released before the cloud push below.
        val updatedGroup = synchronized(registryLock) {
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        // Type-check parity with incrementCustomZikrGroupLocked: a
        // CUSTOM_ZIKR group must never take the Main-Durood adjust path
        // (it would also write the group daily ledger, which is a
        // Durood-only history).
        if (group.type != GroupType.MAIN_DUROOD) {
            return Result.failure(IllegalStateException("Use the zikr counter for Other Zikr groups."))
        }
        val cleanName = canonicalGroupName(displayName, "Friend")
        val hasMember = group.members.any { it.userId == userId }
        // Round 11 Area B P2-2: seed today's ledger from the
        // member row BEFORE the delta, inside the lock. The
        // seed used to run only on mirror/history paths, so
        // after a reinstall (todayCount 500 restored from the
        // cloud, ledger empty) the first floating tap read
        // ledgerToday = 0, wrote ledger 1, and the mirror then
        // overwrote member_history 500 -> 1; a reduce clamped
        // to 0 the same way. Seeding here (max-only,
        // idempotent) makes ledgerToday agree with the row
        // before cappedGroupCountDelta judges the delta.
        if (hasMember) {
            seedGroupDailyLedgerTodayIfMissing(
                context, groupId, group, userId, todayDateKey
            )
        }
        // Round 32 Area B F1: a beyond-window future
        // group stamp stamps now, never future + 1.
        val resolvedNow = tapResolvedNowMillis(
            group.updatedAtMillis, nowMillis
        )
        // Round 9 Area B P3: the delta actually applied, capped
        // at add time (see cappedGroupCountDelta) — the ledger
        // day joins today/week so all three stores agree.
        var appliedDelta = delta
        val newMembers = if (hasMember) {
            group.members.map { member ->
                if (member.userId == userId) {
                    val existingToday = if (member.todayDateKey == todayDateKey) member.todayCount else 0L
                    val currentWeekKey = weekKeyForDateKey(todayDateKey)
                    val baseWeekly = if (member.weeklyDateKey == currentWeekKey) member.weeklyCount else 0L
                    val ledgerToday = readGroupDailyLedgerForGroup(context, groupId, userId)[todayDateKey] ?: 0L
                    // P2-6: lifetime joins the clamp set, so a
                    // reduce moves today/week/ledger/lifetime
                    // by one consistent amount.
                    appliedDelta = cappedGroupCountDelta(
                        delta,
                        listOf(existingToday, baseWeekly, ledgerToday),
                        member.lifetimeTotalCount
                    )
                    val newToday = (existingToday + appliedDelta)
                        .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    val newWeekly = (baseWeekly + appliedDelta)
                        .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    val newLifetime = (member.lifetimeTotalCount + appliedDelta)
                        .coerceIn(0L, 1_000_000_000_000L)
                    member.copy(
                        displayName = cleanName,
                        todayCount = newToday,
                        todayDateKey = todayDateKey,
                        lifetimeTotalCount = newLifetime,
                        weeklyCount = newWeekly,
                        weeklyDateKey = currentWeekKey,
                        updatedAtMillis = resolvedNow,
                        // Round 32 Area B F1: heal a
                        // beyond-window future joinedAt on
                        // the local row too (it hid group
                        // history and denied the push).
                        joinedAtMillis = clampStampToRulesWindow(
                            member.joinedAtMillis, nowMillis
                        ),
                        // Round 6 P1: a counted row is real data,
                        // never a synthesized zero row.
                        statsRowSynthesized = false
                    )
                } else {
                    member
                }
            }
        } else {
            return Result.failure(IllegalStateException("You are not a member of this group."))
        }
        // P2-6: a reduce with nothing reducible today is a
        // clear failure, not a silent dirty-flag write.
        if (delta < 0L && appliedDelta == 0L) {
            return Result.failure(
                IllegalStateException("Nothing to reduce today.")
            )
        }
        // Round 11 Area B P3-8: same for an add at the 100M
        // day cap — zero applied used to report success,
        // mark dirty and pulse as if the count landed.
        if (delta > 0L && appliedDelta == 0L) {
            return Result.failure(
                IllegalStateException(
                    "Today's count is already at the maximum."
                )
            )
        }

        val newSum = newMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        val nextGroup = group.copy(
            members = newMembers,
            serverTotalCount = newSum,
            updatedAtMillis = resolvedNow
        )
        allGroups[groupId] = nextGroup
        writeAllGroups(context, allGroups)
        // Fix 320: the group's own daily ledger — only counts added or
        // reduced inside THIS group land here. Personal Durood never does.
        val ledgerAfter = adjustGroupDailyLedgerLocked(
            context, groupId, todayDateKey, appliedDelta, userId
        )
        // Round 13 Area B P2: an explicit reduction records
        // the exact day target the mirror may decrease the
        // cloud day to (max-merge would otherwise resurrect
        // the pre-reduction cloud value). While a reduction
        // is still owed, a later adjust of the same day
        // moves the target with the ledger.
        if (appliedDelta < 0L ||
            todayDateKey in readPendingHistoryReduceDays(
                context, groupId, userId
            )
        ) {
            markPendingHistoryReduce(
                context, groupId, userId, todayDateKey,
                ledgerAfter[todayDateKey] ?: 0L
            )
            markPendingMirrorSync(context, groupId, userId, pending = true)
        }
        // Fix 137 (Round 9 L1-P1-1): a group contribution is durably
        // dirty the moment it lands locally — the old code only added it
        // to the ViewModel's in-memory set, which died with the process,
        // so the contribution could never reach the cloud afterwards.
        // The persistent flag is what SyncWorker / the flush paths read.
        markGroupDirtyForSync(context, groupId, userId)
        // Round 12 Area B P3-4: a future-dated tap (clock
        // skew) sets the mirror OWED — the mirror excludes
        // future days until their date arrives and keeps
        // the flag while any exist, so the day mirrors on
        // arrival instead of waiting for a later tap.
        if (todayDateKey > LocalDate.now().toString()) {
            markPendingMirrorSync(context, groupId, userId, pending = true)
        } else {
            // Round 13 P3: an arrived-day tap is a real
            // mirror owed — no longer future-only.
            clearPendingMirrorFutureOnly(context, groupId, userId)
        }
        appliedDeltaOuter = appliedDelta
        nextGroup
        }
        com.example.sync.SyncWorker.enqueueWhenOnline(context)
        if (pushToCloud) {
            // Fix 187: clear only when the pushed snapshot is still
            // current — a listener merge landing mid-push keeps the flag.
            if (pushGroupMemberSnapshotToCloud(context, userId, groupId) == GroupStatsPushOutcome.SYNCED) {
                clearGroupDirtyForSync(context, groupId, userId)
                // P2-11: mirror history alongside the stats.
                runCatching { mirrorMemberHistoryForGroup(context, userId, groupId) }
                    .onFailure { err -> if (err is CancellationException && err !is TimeoutCancellationException) throw err }
            }
        }
        // Round 12 Area B P3-5: partial application is
        // REPORTED, never a silent full success.
        if (appliedDeltaOuter != delta) {
            return Result.failure(
                PartialGroupCountException(
                    appliedDeltaOuter, delta, updatedGroup
                )
            )
        }
        return Result.success(updatedGroup)
    }

    /**
     * Increments ONLY the specified CUSTOM_ZIKR group for this user and its group total.
     * Completely isolated from Main Durood Room counts, global stats, and 50k badges.
     * Defaults to local-only update ([pushToCloud] = false) so rapid +1 taps stay batched.
     */
    suspend fun incrementCustomZikrGroup(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        delta: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        pushToCloud: Boolean = false,
        // Round 18 Area A P2-1: bounded group-lock wait
        // (floating pill twin of adjustMainGroupCount).
        lockWaitMillis: Long? = null
    ): Result<GroupItem> {
        // Fix 322 Step 6: same Main-thread I/O as adjustMainGroupCount
        // — the custom-zikr tap handler also runs on Main. Move it to IO.
        return withContext(Dispatchers.IO) {
            val locked: suspend () -> Result<GroupItem> = {
                incrementCustomZikrGroupLocked(
                    context = context,
                    userId = userId,
                    displayName = displayName,
                    groupId = groupId,
                    delta = delta,
                    todayDateKey = todayDateKey,
                    nowMillis = nowMillis,
                    pushToCloud = pushToCloud
                )
            }
            if (lockWaitMillis == null) {
                groupWriteMutex.withLock { locked() }
            } else {
                withMutexBoundedWait(
                    groupWriteMutex, lockWaitMillis, locked
                ) ?: Result.failure(
                    IllegalStateException(
                        "Group is busy — please tap again."
                    )
                )
            }
        }
    }

    suspend fun incrementCustomZikrGroupLocked(
        context: Context,
        userId: String,
        displayName: String,
        groupId: String,
        delta: Long,
        todayDateKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis(),
        pushToCloud: Boolean = false
    ): Result<GroupItem> {
        if (deletionBlocked(context, userId)) {
            return Result.failure(deletionFailure())
        }
        // Round 28 F1: no actor entry fence — same
        // made-tap reasoning as adjustMainGroupCountLocked.
        if (delta == 0L) {
            return Result.failure(IllegalArgumentException("Enter an amount greater than 0."))
        }
        var appliedDeltaOuter = delta
        // Registry-lock fix: same synchronous segment as
        // adjustMainGroupCountLocked — see registryLock.
        val updatedGroup = synchronized(registryLock) {
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        if (group.type != GroupType.CUSTOM_ZIKR) {
            return Result.failure(IllegalStateException("Use in-group + Custom for Main Durood groups."))
        }
        val cleanName = canonicalGroupName(displayName, "Friend")
        // R3-P2-21: a non-member must not be silently auto-added as a member
        // — that bypasses the 5-group cap and the code-only join, unlike
        // adjustMainGroupCount which fails for non-members. Fail the same way.
        if (group.members.none { it.userId == userId }) {
            return Result.failure(IllegalStateException("You are not a member of this group."))
        }
        var appliedDelta = delta
        // Round 32 Area B F1: same future-stamp clamp
        // as the Main Durood tap (see tapResolvedNowMillis).
        val resolvedNow = tapResolvedNowMillis(
            group.updatedAtMillis, nowMillis
        )
        val newMembers = group.members.map { member ->
            if (member.userId == userId) {
                val existingToday = if (member.todayDateKey == todayDateKey) member.todayCount else 0L
                val currentWeekKey = weekKeyForDateKey(todayDateKey)
                val baseWeekly = if (member.weeklyDateKey == currentWeekKey) member.weeklyCount else 0L
                // Round 9 Area B P3: same add-time cap as the
                // Main Durood path (see cappedGroupCountDelta).
                // P2-6: lifetime joins the clamp set here too.
                appliedDelta = cappedGroupCountDelta(
                    delta,
                    listOf(existingToday, baseWeekly),
                    member.lifetimeTotalCount
                )
                member.copy(
                    displayName = cleanName,
                    todayCount = (existingToday + appliedDelta)
                        .coerceIn(0L, MAX_GROUP_DAY_COUNT),
                    todayDateKey = todayDateKey,
                    lifetimeTotalCount = (member.lifetimeTotalCount + appliedDelta)
                        .coerceIn(0L, 1_000_000_000_000L),
                    weeklyCount = (baseWeekly + appliedDelta)
                        .coerceIn(0L, MAX_GROUP_DAY_COUNT),
                    updatedAtMillis = resolvedNow,
                    // Round 32 Area B F1: joinedAt heal,
                    // Main Durood twin.
                    joinedAtMillis = clampStampToRulesWindow(
                        member.joinedAtMillis, nowMillis
                    ),
                    weeklyDateKey = currentWeekKey,
                    statsRowSynthesized = false
                )
            } else {
                member
            }
        }

        if (delta < 0L && appliedDelta == 0L) {
            return Result.failure(
                IllegalStateException("Nothing to reduce today.")
            )
        }
        // Round 11 Area B P3-8: zero-applied add at the cap
        // is a clear failure here too (see Main Durood path).
        if (delta > 0L && appliedDelta == 0L) {
            return Result.failure(
                IllegalStateException(
                    "Today's count is already at the maximum."
                )
            )
        }
        val newSum = newMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        val nextGroup = group.copy(
            members = newMembers,
            serverTotalCount = newSum,
            updatedAtMillis = resolvedNow
        )
        allGroups[groupId] = nextGroup
        writeAllGroups(context, allGroups)
        // Fix 137 (Round 9 L1-P1-1): same durable-dirty marking as
        // adjustMainGroupCountLocked — a custom-zikr contribution must
        // survive process death, not just the ViewModel's memory.
        markGroupDirtyForSync(context, groupId, userId)
        appliedDeltaOuter = appliedDelta
        nextGroup
        }
        com.example.sync.SyncWorker.enqueueWhenOnline(context)
        if (pushToCloud) {
            // Fix 187: clear only when the pushed snapshot is still
            // current — a listener merge landing mid-push keeps the flag.
            if (pushGroupMemberSnapshotToCloud(context, userId, groupId) == GroupStatsPushOutcome.SYNCED) {
                clearGroupDirtyForSync(context, groupId, userId)
            }
        }
        // Round 12 Area B P3-5: partial reported (see Main path).
        if (appliedDeltaOuter != delta) {
            return Result.failure(
                PartialGroupCountException(
                    appliedDeltaOuter, delta, updatedGroup
                )
            )
        }
        return Result.success(updatedGroup)
    }

    /**
     * One-shot fetch of a single group document (`groups/{groupId}`) on Group Detail open or manual refresh.
     */
    suspend fun refreshSingleGroupFromServer(context: Context, groupId: String): GroupItem? =
        refreshSingleGroupFromServerOutcome(context, groupId).first

    /**
     * P2-6: same refresh, plus whether the result is SERVER-
     * confirmed (a parsed doc read from the server, or a server-
     * confirmed absence). Cache reads and failed reads serving the
     * local copy are NOT confirmed — callers judging excess/leak
     * against the aggregates must know the difference.
     */
    private suspend fun refreshSingleGroupFromServerOutcome(
        context: Context,
        groupId: String
    ): Pair<GroupItem?, Boolean> {
        if (!isValidFirestoreId(groupId)) {
            return getGroupById(context, groupId) to false
        }
        if (deletionBlocked(context, null)) {
            return getGroupById(context, groupId) to false
        }
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off (no groups
        // rule, 0 group docs) — skip the doomed Firestore read and serve
        // the local copy, as every failure path below already does.
        if (!GROUPS_CLOUD_SYNC_ENABLED) return getGroupById(context, groupId) to false
        singleGroupRefreshesForTest.incrementAndGet()
        val db = firestoreOrNull(context) ?: return getGroupById(context, groupId) to false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return getGroupById(context, groupId) to false
        if (authUser.uid.isBlank()) return getGroupById(context, groupId) to false

        var readFailed = false
        var readErrorCode: FirebaseFirestoreException.Code? = null
        val doc = try {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId).get().await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fix 150 (Round 10 L1-P2-2): a failed server get() used to
            // silently serve the local copy — log WHY (with the
            // Firestore code) and remember it so the detail screen can
            // say so instead of presenting stale data as fresh.
            readFailed = true
            val code = (e as? FirebaseFirestoreException)?.code
            readErrorCode = code
            Log.w(LOG_TAG, "Group $groupId server read failed (${code ?: e::class.simpleName})", e)
            null
        }
        if (doc == null) {
            if (!readFailed) {
                Log.w(LOG_TAG, "Group $groupId server read timed out after ${FIRESTORE_OP_TIMEOUT_MS}ms")
            }
            lastGroupReadError = groupServerErrorMessage(readErrorCode)
            return getGroupById(context, groupId) to false
        }
        // Round 13 P2: account switch during the read voids
        // the merge/removal below.
        if (!actorStillSignedIn(authUser.uid)) {
            return getGroupById(context, groupId) to false
        }

        if (!doc.exists()) {
            if (!doc.metadata.isFromCache && !hasPendingForGroup(readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), groupId)) {
                removeGroupLocally(context, groupId, authUser.uid)
                return null to true
            }
            return getGroupById(context, groupId) to false
        }
        // Round 6 Area B P2 (cache hit unproven): a cache HIT
        // proves nothing about the current cloud doc — merging
        // it adopted stale members/owners and cleared the read
        // error as if server-fresh. Serve the local copy,
        // unconfirmed, with the honest error standing.
        if (doc.metadata.isFromCache) {
            lastGroupReadError = "Couldn't reach the server — showing the saved copy."
            return getGroupById(context, groupId) to false
        }
        val remote = parseFirestoreGroupDoc(doc.id, doc.data) ?: run {
            // Fix 150 (Round 10 L1-P2-2): an unreadable server doc is a
            // failed read too — say so instead of silently serving local.
            lastGroupReadError = "Could not read the group from the server — showing the saved copy."
            Log.w(LOG_TAG, "Group $groupId server doc could not be parsed; serving local copy.")
            return getGroupById(context, groupId) to false
        }
        lastGroupReadError = null
        recordServerConfirmedGroup(authUser.uid, groupId, remote.updatedAtMillis)
        // Fix 188: while this group has unpushed local taps, the merge
        // must not adopt the remote member over them (see
        // mergeRemoteAndLocalGroup). The flush in performOpenGroupRefresh
        // runs before this read, so a group whose push just landed is no
        // longer dirty here and merges normally.
        val preserveMember = if (groupId in getDirtyGroupSyncIds(context, authUser.uid)) authUser.uid else null
        return upsertRemoteGroupLocally(
            context, remote, preserveLocalMemberUserId = preserveMember
        ) to true
    }

    /**
     * Attaches ONE screen-scoped snapshot listener strictly on `groups/{groupId}` while Group Detail is open.
     * Detach immediately on screen close/dispose to remain Firebase Spark free-tier safe.
     */
    fun attachSingleGroupListener(
        context: Context,
        groupId: String,
        onUpdated: (GroupItem) -> Unit,
        onDeleted: (() -> Unit)? = null,
        // Fix 150 (Round 10 L1-P2-2): listener errors used to return
        // silently — the detail screen kept showing stale data as if it
        // were live. The reason is delivered here (and in
        // lastGroupReadError) so it can reach the status banner.
        onError: ((String) -> Unit)? = null
    ): (() -> Unit)? {
        if (!isValidFirestoreId(groupId)) return null
        if (deletionBlocked(context, null)) return null
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off — there is no
        // groups rule, so attaching a listener only fails
        // PERMISSION_DENIED. No listener, nothing to detach.
        if (!GROUPS_CLOUD_SYNC_ENABLED) return null
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid.isBlank()) return null

        val registration: ListenerRegistration = runCatching {
            db.collection("groups")
                .document(groupId)
                .addSnapshotListener { snapshot, error ->
                    // Round 13 P2: snapshots after an account
                    // switch are ignored — the listener was
                    // attached for the captured account.
                    if (!actorStillSignedIn(authUser.uid)) {
                        return@addSnapshotListener
                    }
                    if (error != null || snapshot == null) {
                        // Fix 150 (Round 10 L1-P2-2): log the listener
                        // error with its Firestore code and surface it —
                        // the old silent return left stale data on screen
                        // with no hint the live feed had died.
                        val message = groupServerErrorMessage(error?.code)
                        Log.w(
                            LOG_TAG,
                            "Group $groupId listener error (${error?.code ?: "no snapshot"})",
                            error
                        )
                        lastGroupReadError = message
                        onError?.invoke(message)
                        return@addSnapshotListener
                    }
                    // Round 6 P2: cache snapshots (hit or miss)
                    // are unproven — merging one adopted stale
                    // membership and cleared the read error.
                    // The server snapshot follows; wait for it.
                    if (snapshot.metadata.isFromCache) {
                        return@addSnapshotListener
                    }
                    if (!snapshot.exists()) {
                        if (!hasPendingForGroup(readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), groupId)
                        ) {
                            removeGroupLocally(context, groupId, authUser.uid)
                            onDeleted?.invoke()
                        }
                        return@addSnapshotListener
                    }
                    // Round 7 P3: a malformed server doc is a
                    // failed read, not silence — surface it like
                    // a listener error instead of presenting the
                    // stale copy as live.
                    val remote = parseFirestoreGroupDoc(snapshot.id, snapshot.data) ?: run {
                        val message =
                            "Could not read the group from the server — showing the saved copy."
                        lastGroupReadError = message
                        onError?.invoke(message)
                        return@addSnapshotListener
                    }
                    lastGroupReadError = null
                    recordServerConfirmedGroup(authUser.uid, groupId, remote.updatedAtMillis)
                    // Fix 188: while this group has unpushed local taps,
                    // the listener merge must not adopt the remote member
                    // over them (see mergeRemoteAndLocalGroup).
                    val preserveMember = if (groupId in getDirtyGroupSyncIds(context, authUser.uid)) authUser.uid else null
                    val merged = upsertRemoteGroupLocally(context, remote, preserveLocalMemberUserId = preserveMember)
                    onUpdated(merged)
                }
        }.onFailure { err ->
            // Fix 150 (Round 10 L1-P2-2): an attach that throws (e.g.
            // PERMISSION_DENIED) is a failed live feed too — log it with
            // the Firestore code instead of silently having no listener.
            val code = (err as? FirebaseFirestoreException)?.code
            lastGroupReadError = groupServerErrorMessage(code)
            Log.w(LOG_TAG, "Group $groupId listener attach failed (${code ?: err.message})", err)
        }.getOrNull() ?: return null

        activeGroupListenersForTest.incrementAndGet()
        val detached = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            if (detached.compareAndSet(false, true)) {
                activeGroupListenersForTest.updateAndGet { current -> maxOf(0, current - 1) }
                runCatching { registration.remove() }
            }
        }
    }

    /**
     * Round 33 Area B F2: [member]'s registry row with
     * beyond-window stamps healed to [nowMillis],
     * persisted back to the registry (see
     * retryPendingJoin). Heals the CURRENT row —
     * counts may have moved since [member] was read —
     * and returns the row the join transaction (and
     * its denial classification) must judge.
     */
    internal fun healPendingJoinMemberRow(
        context: Context,
        groupId: String,
        member: GroupMemberProgress,
        nowMillis: Long
    ): GroupMemberProgress = synchronized(registryLock) {
        val all = readAllGroups(context)
        val local = all[groupId]
        val currentRow = local?.members
            ?.firstOrNull { it.userId == member.userId }
        if (local == null || currentRow == null) {
            restampedFutureMember(member, nowMillis)
        } else {
            val healedRow = restampedFutureMember(
                currentRow, nowMillis
            )
            if (healedRow != currentRow) {
                all[groupId] = local.copy(
                    members = local.members.map {
                        if (it.userId == member.userId) {
                            healedRow
                        } else {
                            it
                        }
                    }
                )
                writeAllGroups(context, all)
            }
            healedRow
        }
    }

    // Retries a pending group join; true means the pending flag can be cleared
    // (Success, or GroupNotFound after removing the local group); false keeps the
    // flag so a transient failure is retried on the next refresh.
    // Returns (clearPendingFlag, landedInCloud). Round 10
    // Area B P2-3: the refresh max-5 recount must know a
    // join actually LANDED — a cleared flag alone also
    // covers group-gone and permanent denial, which take
    // no slot.
    private suspend fun retryPendingJoin(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ): Pair<Boolean, Boolean> {
        // Round 33 Area B F2: heal the local row's
        // beyond-window stamps BEFORE the transaction
        // and persist the healed row. The transaction
        // already re-stamps its payload (Round 32), so
        // a post-correction denial cannot be
        // stamp-caused — but joinDenialIsPermanent
        // judged the never-healed local row, so a
        // PERMANENT denial (memberIds cap, poisoned
        // base) classified transient forever behind a
        // future local row: retry on every refresh,
        // worker wake, Top 3 exclusion, no expiry.
        // Healing first makes the classification judge
        // the row actually written; a denial of the
        // healed row is permanent and the pending flag
        // clears. Manual join is untouched (its payload
        // is already stamped at the join now).
        val nowMillis = System.currentTimeMillis()
        val healedMember = healPendingJoinMemberRow(
            context, groupId, member, nowMillis
        )
        val outcome = joinMemberInFirestoreTransaction(
            context = context,
            groupId = groupId,
            member = healedMember,
            nowMillis = nowMillis
        )
        return when (outcome) {
            is CloudJoinOutcome.Success -> {
                // Round 6 P2: adopt the cloud-base outcome
                // (merge-preserved) — the old retry ignored it
                // and left the stale local copy until a later
                // bulk merge that might never confirm.
                clearGroupDeletedLocally(context, groupId, member.userId)
                // R12-A-P3-1 (Round 13): the pending join landed in
                // the cloud — a stale pending removal for this user
                // (failed leave, then rejoin) is superseded; without
                // this the next refresh would re-remove them.
                // Cleared BEFORE the merge so it cannot drop the
                // joiner as "pending removed".
                clearPendingRemovalSync(context, groupId, member.userId)
                mergeOutcomePreservingLocalIntent(
                    context, outcome.group, member.userId
                )
                // P2-12: the rejoin landed — drop the pre-leave
                // baseline so the next stats push does not diff
                // against the old membership. Dirty taps stay: they
                // are this membership's counts awaiting push.
                clearLastSyncedMember(context, groupId, member.userId)
                true to true
            }
            CloudJoinOutcome.GroupNotFound -> {
                // Round 4 Area B P2 + Round 5 P2: never delete a
                // local group while ANY account's CREATE is still
                // pending — the cloud absence is exactly what
                // pending-create means, and this local copy may
                // be the creator's only copy (the old guard only
                // checked the joiner's own pending create, so
                // account B's pending join deleted account A's
                // not-yet-uploaded group and its pending flags).
                if (hasAnyPendingCreate(context, groupId)) {
                    // The join flag clears only when the pending
                    // create is the joiner's own (the create
                    // upload carries their membership); another
                    // account's create does not land this join,
                    // so the flag stays for the retry after the
                    // group reaches the cloud.
                    hasPendingCreateForUser(context, groupId, member.userId) to false
                } else {
                    removeGroupLocally(context, groupId, member.userId)
                    true to false
                }
            }
            // P2-12: a definitively denied join never lands — clear
            // the flag instead of retrying it on every refresh. The
            // local copy stays; the stale-drop in refresh removes it
            // once the cloud copy proves the user is not a member.
            is CloudJoinOutcome.Error -> outcome.permanent to false
            else -> false to false
        }
    }

    /**
     * Round 4 Area B P2: returns true only when the membership
     * query was SERVER-confirmed (non-cache). Callers that judge
     * on the result (Top 3 ranking) must retry instead of ranking
     * when this is false; other callers may ignore it.
     */
    suspend fun refreshGroupsFromServer(
        context: Context,
        userId: String,
        // Round 7 Area A P1: only the account-delete discovery
        // refresh passes true; every other refresh refuses
        // while that account's deletion runs.
        allowDuringDeletion: Boolean = false
    ): Boolean {
        if (userId.isBlank()) return false
        if (!allowDuringDeletion && deletionBlocked(context, userId)) return false
        // Round 2 Area B P1-2: refresh retries are serialized with
        // group ops on the SAME mutex. The old refresh ran unlocked:
        // a rename/target/owner change landing mid-retry could be
        // overwritten by the retry's stale value, and the retry then
        // cleared the pending flag for the newer value too. Pending
        // clears below are additionally value-checked.
        return groupWriteMutex.withLock {
            refreshGroupsFromServerLocked(context, userId)
        }
    }

    private suspend fun refreshGroupsFromServerLocked(context: Context, userId: String): Boolean {
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off — every
        // Firestore call below only fails PERMISSION_DENIED, and the
        // pending-create/join flags can never clear while the rule is
        // absent. Skip the whole cloud attempt until groups sync is built.
        // Fix 115 (Round 6 S6-P3-6): drop the stale create/join ids instead
        // of letting them pile up for the day groups sync is built — a
        // months-old pending id would fire on first refresh.
        if (!GROUPS_CLOUD_SYNC_ENABLED) {
            writeStringSet(context, KEY_PENDING_CREATE_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_JOIN_SYNC_IDS, emptySet())
            // Fix 120 (Round 7 S-P3-3): Fix 115 cleared only create/join —
            // leave/delete/rename flags still piled up while sync is off
            // and would fire on the first refresh when groups sync ships.
            writeStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS, emptySet())
            // R12-A-P2-1 (Round 13): same wipe for the owner-remove set.
            writeStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_DELETE_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_RENAME_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_OWNER_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_INVITE_PUBLISH_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_MIRROR_SYNC_IDS, emptySet())
            writeStringSet(context, KEY_PENDING_INVITE_DELETE_IDS, emptySet())
            return false
        }
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid != userId) return false
        // Round 13 Area B P2: actor fence. The entry check
        // alone let an account switch mid-refresh keep
        // applying clears/rollbacks/merges/denial backoff
        // for the old actor under the new session. Every
        // retry loop and post-await application rechecks;
        // pending flags stay owed for the actor's return.
        fun actorGone(): Boolean = !actorStillSignedIn(userId)

        // Round 31 Area B F4: entries no arm below can
        // ever process or clear (blank group id,
        // unparseable shape) are pruned up front —
        // they woke SyncWorker forever while every
        // refresh skipped/failed them. Valid entries
        // (another account's included) are untouched.
        pruneMalformedPendingEntries(context)

        // P1-3: only THIS user's pending entries (plus legacy bare
        // entries under their member/owner guards) are retried or
        // cleared here. Another account's entries on the same phone
        // are never touched.
        fun entriesForUser(key: String): List<Pair<String, String?>> =
            readStringSet(context, key).mapNotNull { entry ->
                val (groupId, owner) = parsePendingEntry(entry)
                if (owner == null || owner == userId) groupId to owner else null
            }

        // P2-14: cloud membership for the pending create/join
        // max-5 recheck, fetched once when either is pending.
        // Round 10 Area B P2-3: the set is MUTABLE and every
        // landing joins it at once — the fetched-once set plus
        // pending flags clearing as each create/join landed
        // meant a batch of pending groups each saw the same
        // free slot and the sixth group landed. A failed
        // fetch (null) falls back to local counting, which
        // still counts landed groups by local membership.
        val hasPendingCreateOrJoin =
            entriesForUser(KEY_PENDING_CREATE_SYNC_IDS).isNotEmpty() ||
                entriesForUser(KEY_PENDING_JOIN_SYNC_IDS).isNotEmpty()
        val cloudGroupIdsForLimit: MutableSet<String>? = if (hasPendingCreateOrJoin) {
            fetchCloudGroupIdsForUser(context, userId)?.toMutableSet()
        } else {
            null
        }
        if (actorGone()) return false
        fun overGroupLimitForRetry(groupId: String): Boolean {
            val cloudIds = cloudGroupIdsForLimit
            if (cloudIds != null && groupId in cloudIds) return false
            return groupIdsCountingTowardLimit(context, userId, groupId, cloudIds).size >=
                GroupLogic.MAX_GROUPS_PER_USER
        }

        // Flush locally created groups whose cloud upload has not landed.
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_CREATE_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            if (pendingGroup == null) {
                markPendingCreateSync(context, pendingId, pending = false, userId = userId)
                continue
            }
            // Legacy bare entry for another account's group: never
            // push or clear it as this user.
            if (entryOwner == null && pendingGroup.creatorUserId != userId) continue
            if (!isPendingOpDue(context, "create|$pendingId|$userId")) continue
            // P2-14: recheck max-5 before landing a 6th group.
            if (overGroupLimitForRetry(pendingId)) {
                Log.i(LOG_TAG, "Pending create $pendingId held: group limit reached")
                continue
            }
            when (val outcome = pushGroupToFirestoreOutcome(context, pendingGroup)) {
                PushGroupOutcome.Pushed -> {
                    // P2-3: landed — counts toward max-5 for
                    // every later pending create/join in
                    // this batch.
                    cloudGroupIdsForLimit?.add(pendingId)
                    markPendingCreateSync(context, pendingId, pending = false, userId = userId)
                    clearPendingOpBackoff(context, "create|$pendingId|$userId")
                    // P3-7: re-read — a legacy-code heal inside
                    // the push minted the valid code into the
                    // registry; pendingGroup still carries the
                    // legacy one.
                    writeGroupInviteBestEffort(
                        context,
                        getGroupById(context, pendingId) ?: pendingGroup
                    )
                }
                is PushGroupOutcome.AlreadyInCloud -> {
                    // P3-21: the doc already exists (first push
                    // landed, flag survived) — never blind-overwrite
                    // it with the stale local copy.
                    markPendingCreateSync(context, pendingId, pending = false, userId = userId)
                    clearPendingOpBackoff(context, "create|$pendingId|$userId")
                    if (outcome.cloudGroup.members.any { it.userId == userId }) {
                        cloudGroupIdsForLimit?.add(pendingId)
                        // Round 6 P1: local members the cloud
                        // doc does not list yet are owed joins
                        // (creator-only create shape) — mark
                        // them before the merge so they survive
                        // it as pending joiners.
                        markOwedJoinsAndOwnersAfterCreate(context, pendingGroup)
                        upsertRemoteGroupLocally(context, outcome.cloudGroup)
                        writeGroupInviteBestEffort(context, outcome.cloudGroup)
                    }
                }
                PushGroupOutcome.Denied -> recordPendingOpDenied(context, "create|$pendingId|$userId")
                PushGroupOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Round 6 Area B P2 (refresh order): pending CREATE,
        // then pending JOIN, then dirty flush, then every
        // other op/mirror. The old order flushed dirty stats
        // and retried rename/target/owner/mirror BEFORE the
        // join landed — stats hit MemberGone and cleared the
        // dirty flag + baseline, owner writes classified
        // NotOwner and cleared, mirrors denied — all for a
        // membership that was simply still owed.
        // Retry pending joins (max-5 rechecked, P2-14).
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_JOIN_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            if (pendingGroup == null) {
                markPendingJoinSync(context, pendingId, pending = false, userId = userId)
                continue
            }
            val pendingMember = pendingGroup.members.firstOrNull { it.userId == userId }
            if (pendingMember == null) {
                // Legacy entry with no member row for this user may
                // be another account's join — never clear it. A
                // keyed entry whose member row is gone was superseded
                // by a leave/removal.
                // Round 17 Area B P3-7: a group with NO
                // members at all can never land anyone's
                // join (no row payload exists) — that bare
                // entry is provably dead and clears safely,
                // whoever wrote it. A live group with other
                // members keeps its bare entry for its owner.
                if (entryOwner == userId ||
                    pendingGroup.members.isEmpty()
                ) {
                    markPendingJoinSync(context, pendingId, pending = false, userId = userId)
                }
                continue
            }
            if (overGroupLimitForRetry(pendingId)) {
                Log.i(LOG_TAG, "Pending join $pendingId held: group limit reached")
                continue
            }
            val (clearJoinFlag, joinLanded) =
                retryPendingJoin(context, pendingId, pendingMember)
            if (joinLanded) cloudGroupIdsForLimit?.add(pendingId)
            if (clearJoinFlag) {
                markPendingJoinSync(context, pendingId, pending = false, userId = userId)
            }
        }

        // Fix 149: flush persistently-dirty groups before the
        // cloud snapshot below merges over the local copy (and
        // after create/join land, above). P2-11: also mirrors.
        if (actorGone()) return false
        flushDirtyGroupsToCloud(context, userId)
        if (actorGone()) return false

        // Retry pending self-leaves (Fix 179: keyed by uid, only the
        // signed-in user's own entries ever retry).
        for (entry in readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS).toList()) {
            if (actorGone()) return false
            // Round 32 Area B F2: parsePendingEntry like
            // every other arm — a blank uid ("gid|" /
            // "gid| ") is legacy bare (owner null) and
            // takes the legacy-drop path. The old split
            // saw parts[1] == "" != userId and skipped
            // it forever (the malformed prune above
            // normally removes it first; this arm stays
            // correct on its own).
            val (pendingGroupId, entryOwner) =
                parsePendingEntry(entry)
            if (entryOwner == null) {
                Log.i(LOG_TAG, "Dropping legacy pending leave without owner: $entry")
                markPendingLeaveSync(context, entry, "", pending = false)
                continue
            }
            if (entryOwner != userId) continue
            if (!isPendingOpDue(context, "leave|$pendingGroupId|$userId")) continue
            when (removeMemberInFirestoreTransactionBestEffort(
                context, pendingGroupId, userId, System.currentTimeMillis()
            )) {
                MemberRemoveOutcome.Removed ->
                    markPendingLeaveSync(context, pendingGroupId, userId, pending = false)
                MemberRemoveOutcome.Denied ->
                    recordPendingOpDenied(context, "leave|$pendingGroupId|$userId")
                else -> { /* keep the flag */ }
            }
        }

        // Retry OWNER-removals of OTHER members (R12-A-P2-1), now
        // actor-keyed (P1-3): only this user's own removals retry;
        // legacy entries keep the local-owner gate. P2-7: a demoted
        // actor's entry classifies NotOwnerInCloud and clears with
        // a rollback instead of retrying forever.
        for (entry in readStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS).toList()) {
            if (actorGone()) return false
            val parts = entry.split("|", limit = 3)
            if (parts.size < 2) {
                Log.i(LOG_TAG, "Dropping legacy pending owner-removal without target: $entry")
                markPendingOwnerRemoveSync(context, entry, "", pending = false)
                continue
            }
            val pendingGroupId = parts[0]
            val pendingTargetUid = parts[1]
            val actorUid = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
            if (actorUid != null && actorUid != userId) continue
            val localGroup = readAllGroups(context)[pendingGroupId]
            // Round 16 Area B P3-6: local copy gone is NOT
            // proof the removal landed — clear-data / a
            // stale-drop / another account's cleanup can
            // remove the registry copy while the target is
            // still a cloud member. The old code cleared
            // the pending entry here and the removal was
            // lost forever. Fall through and LAND it: the
            // transaction classifies from the cloud base
            // (Removed clears entry + baseline below;
            // NotOwnerInCloud clears the entry with no
            // local copy to roll back; Denied backs off;
            // Failed keeps the flag). A legacy entry is
            // gated by the cloud ownership check inside
            // the transaction when no local copy remains
            // to gate on.
            if (actorUid == null && localGroup != null &&
                !localGroup.isOwner(userId)
            ) {
                Log.i(LOG_TAG, "Skipping legacy pending owner-removal for $pendingGroupId: signed-in user is not a local owner")
                continue
            }
            // Round 32 Area B F4: backoff before the
            // legacy cloud-ownership fetch below — a
            // backed-off removal cost a cloud read on
            // every refresh. Classification unchanged
            // when due.
            if (!isPendingOpDue(context, "remove|$pendingGroupId|$userId")) continue
            if (actorUid == null && localGroup == null) {
                // Legacy entry, no local copy to gate on:
                // prove ownership from the cloud before
                // landing (or clearing) another account's
                // possible intent. Target already gone /
                // group gone = landed, clear entry +
                // baseline; not an owner = leave the entry
                // for its owner; unreadable = keep.
                when (val fetch = fetchCloudGroup(context, pendingGroupId)) {
                    is CloudGroupFetch.Found -> {
                        if (fetch.group.members.none {
                                it.userId == pendingTargetUid
                            }
                        ) {
                            clearLastSyncedMember(
                                context, pendingGroupId, pendingTargetUid
                            )
                            markPendingOwnerRemoveSync(
                                context, pendingGroupId,
                                pendingTargetUid, pending = false
                            )
                            continue
                        }
                        if (!fetch.group.isOwner(userId)) continue
                    }
                    CloudGroupFetch.Missing -> {
                        clearLastSyncedMember(
                            context, pendingGroupId, pendingTargetUid
                        )
                        markPendingOwnerRemoveSync(
                            context, pendingGroupId,
                            pendingTargetUid, pending = false
                        )
                        continue
                    }
                    CloudGroupFetch.Failed -> continue
                }
            }
            when (val outcome = removeMemberInFirestoreTransactionBestEffort(
                context, pendingGroupId, pendingTargetUid,
                System.currentTimeMillis(), actorUserId = userId
            )) {
                MemberRemoveOutcome.Removed -> {
                    // Round 15 P3-5: baseline drops on landing,
                    // never before (rollback keeps it intact).
                    clearLastSyncedMember(
                        context, pendingGroupId, pendingTargetUid
                    )
                    markPendingOwnerRemoveSync(context, pendingGroupId, pendingTargetUid, pending = false)
                }
                is MemberRemoveOutcome.NotOwnerInCloud -> {
                    rollbackLocalRemoval(context, pendingGroupId, outcome.cloudGroup)
                    markPendingOwnerRemoveSync(context, pendingGroupId, pendingTargetUid, pending = false)
                }
                MemberRemoveOutcome.Denied ->
                    recordPendingOpDenied(context, "remove|$pendingGroupId|$userId")
                MemberRemoveOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Retry pending group deletes. P2-7: the invite is deleted
        // only after the cloud delete lands; a demoted actor's
        // delete is void — clear pending and restore the local copy
        // from the cloud instead of retrying forever.
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_DELETE_SYNC_IDS)) {
            if (actorGone()) return false
            if (!isPendingOpDue(context, "delete|$pendingId|$userId")) continue
            if (entryOwner == null) {
                // Legacy bare entry, actor unknown: if the cloud
                // group lives and this user is not its owner, the
                // delete may belong to another account — leave it.
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        val soleMember = fetch.group.members.size == 1 &&
                            fetch.group.members.first().userId == userId
                        if (!fetch.group.isOwner(userId) && !soleMember) continue
                    }
                    CloudGroupFetch.Failed -> continue
                    CloudGroupFetch.Missing -> { /* already gone: fall through */ }
                }
            }
            // Round 6 P1: a "leave"-kind pending delete only
            // removes the actor; the group dies only if the
            // transaction confirms they were truly last.
            // Round 35 Area B F1: a corrupt/unknown kind
            // judges as leave too — only an explicit
            // valid "delete" may delete for everyone.
            val deleteKind = readPendingDeleteKind(context, pendingId, userId, allowLegacy = entryOwner == null)
            when (val outcome = deleteGroupInFirestoreBestEffort(
                context, pendingId, userId,
                readPendingDeleteMembers(context, pendingId, userId, allowLegacy = entryOwner == null),
                requireSoleMember = pendingDeleteIsLeaveKind(deleteKind)
            )) {
                GroupDeleteOutcome.Deleted -> {
                    val inviteCode = readPendingDeleteInvite(context, pendingId, userId, allowLegacy = entryOwner == null)
                    markPendingDeleteSync(context, pendingId, pending = false, userId = userId)
                    markPendingDeleteMembers(context, pendingId, emptyList(), userId, clearLegacy = entryOwner == null)
                    markPendingDeleteInvite(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    markPendingDeleteKind(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    clearPendingOpBackoff(context, "delete|$pendingId|$userId")
                    if (inviteCode.isNotBlank()) {
                        deleteGroupInviteBestEffort(context, inviteCode, pendingId, userId)
                    }
                }
                is GroupDeleteOutcome.NotOwnerInCloud -> {
                    markPendingDeleteSync(context, pendingId, pending = false, userId = userId)
                    markPendingDeleteMembers(context, pendingId, emptyList(), userId, clearLegacy = entryOwner == null)
                    markPendingDeleteInvite(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    markPendingDeleteKind(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    if (pendingDeleteIsLeaveKind(deleteKind)) {
                        // Round 7 P2: this was a last-member
                        // LEAVE, not an owner delete — NotOwner
                        // (plain member, others present, or
                        // already removed) must finish the
                        // leave, never resurrect the group
                        // locally. Remove only the actor; the
                        // invite stays live.
                        if (outcome.cloudGroup.members.any { it.userId == userId }) {
                            markPendingLeaveSync(context, pendingId, userId, pending = true)
                            if (removeMemberInFirestoreTransactionBestEffort(
                                    context, pendingId, userId,
                                    System.currentTimeMillis()
                                ) == MemberRemoveOutcome.Removed
                            ) {
                                markPendingLeaveSync(
                                    context, pendingId, userId, pending = false
                                )
                            }
                            upsertRemoteGroupLocally(context, outcome.cloudGroup)
                        }
                        removeGroupLocally(context, pendingId, userId)
                    } else {
                        // The group lives on — bring the local copy back.
                        clearGroupDeletedLocally(context, pendingId, userId)
                        upsertRemoteGroupLocally(context, outcome.cloudGroup)
                    }
                }
                is GroupDeleteOutcome.NotSoleMember -> {
                    // Leave-kind delete, others present: remove
                    // only the actor; the invite stays live.
                    markPendingDeleteSync(context, pendingId, pending = false, userId = userId)
                    markPendingDeleteMembers(context, pendingId, emptyList(), userId, clearLegacy = entryOwner == null)
                    markPendingDeleteInvite(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    markPendingDeleteKind(context, pendingId, "", userId, clearLegacy = entryOwner == null)
                    markPendingLeaveSync(context, pendingId, userId, pending = true)
                    if (removeMemberInFirestoreTransactionBestEffort(
                            context, pendingId, userId, System.currentTimeMillis()
                        ) == MemberRemoveOutcome.Removed
                    ) {
                        markPendingLeaveSync(context, pendingId, userId, pending = false)
                    }
                    upsertRemoteGroupLocally(context, outcome.cloudGroup)
                    removeGroupLocally(context, pendingId, userId)
                }
                GroupDeleteOutcome.Denied ->
                    recordPendingOpDenied(context, "delete|$pendingId|$userId")
                GroupDeleteOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Retry pending renames (classified, value-checked clear).
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_RENAME_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            // Round 29 Area B F2: bare entry + signed-in
            // user not a local owner = another account's
            // owed rename — leave entry and value
            // untouched (no rollback, no clear, no value
            // reconstruction below).
            if (!pendingOwnerWriteMayReplay(
                    entryOwner, pendingGroup, userId
                )
            ) {
                continue
            }
            if (pendingGroup == null) {
                markPendingRenameSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                continue
            }
            // Round 32 Area B F4: denied-backoff check
            // BEFORE the demoted-owner cloud fetch below
            // (the period WEEK-fetch pattern, Round 31
            // F5) — a backed-off rename cost a cloud
            // read on every refresh. The demoted
            // classification itself is unchanged; it
            // just runs when due.
            if (!isPendingOpDue(context, "rename|$pendingId|$userId")) continue
            // Round 35 Area B F4: validate the stored
            // name against the sane rename shape; a
            // corrupt value reconstructs from the
            // optimistic local name below, never
            // replays as invented intent.
            val storedName = pendingRenameReplayName(
                readPendingRenameName(
                    context, pendingId, userId, entryOwner == null
                )
            )
            // Round 36 Area B F1: reconstruct SANITIZED
            // into replay shape — the raw local name
            // (61..80 chars under the old cap, or ISO
            // controls renameGroup/decode preserve)
            // re-marked verbatim failed replay validation
            // again, wrote the cloud every refresh, and
            // the value-checked clear never fired.
            val pendingName = storedName
                ?: reconstructedPendingRenameName(pendingGroup.name)
            if (storedName == null && pendingName != null) {
                // Round 14 P2-7: entry outlived its value —
                // reconstruct from the optimistic local name
                // and re-mark entry+value together, or the
                // value-checked clear could never fire and
                // the rename rewrote forever.
                markPendingRenameSync(
                    context, pendingId, pendingName, pending = true,
                    userId = if (entryOwner == null) "" else userId
                )
            }
            if (!pendingGroup.isOwner(userId)) {
                // Demoted locally: roll the optimistic name back to
                // the cloud copy before clearing.
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        rollbackLocalName(context, pendingId, fetch.group)
                        correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                        markPendingRenameSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    }
                    CloudGroupFetch.Missing ->
                        markPendingRenameSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    CloudGroupFetch.Failed -> { /* keep the flag */ }
                }
                continue
            }
            if (pendingName == null) {
                // Round 36 Area B F1: no sane name to
                // replay or reconstruct (local name blank
                // / all controls) — clear the owed flag
                // instead of re-marking an unreplayable
                // name and writing the cloud forever.
                // The cloud name stands.
                markPendingRenameSync(
                    context, pendingId, null, pending = false,
                    userId = userId,
                    clearLegacy = entryOwner == null
                )
                continue
            }
            when (val outcome = renameGroupInFirestoreTransactionBestEffort(
                context = context,
                groupId = pendingId,
                ownerUserId = userId,
                newName = pendingName,
                fallbackGroup = pendingGroup,
                nowMillis = System.currentTimeMillis()
            )) {
                is OwnerWriteOutcome.Written -> {
                    // Round 4 P3: adopt the cloud-base outcome
                    // (concurrent changes) without clobbering local
                    // dirty rows / other pending intent; a NEWER
                    // queued rename keeps its name on screen.
                    mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId,
                        preserveName =
                            pendingRenameReplayName(
                                readPendingRenameName(context, pendingId, userId, entryOwner == null)
                            ) != pendingName
                    )
                    clearPendingRenameIfUnchanged(context, pendingId, userId, pendingName, entryOwner == null)
                    clearPendingOpBackoff(context, "rename|$pendingId|$userId")
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    rollbackLocalName(context, pendingId, outcome.cloudGroup)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    markPendingRenameSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    rollbackLocalName(context, pendingId, outcome.cloudGroup)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    markPendingRenameSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                }
                OwnerWriteOutcome.Denied ->
                    recordPendingOpDenied(context, "rename|$pendingId|$userId")
                OwnerWriteOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Retry pending weekly targets (Fix 314 shape, classified).
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_WEEKLY_TARGET_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            // Round 29 Area B F2: see the rename arm.
            if (!pendingOwnerWriteMayReplay(
                    entryOwner, pendingGroup, userId
                )
            ) {
                continue
            }
            if (pendingGroup == null) {
                markPendingWeeklyTargetSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                continue
            }
            // Round 32 Area B F4: backoff before the
            // demoted-owner fetch (see rename arm).
            if (!isPendingOpDue(context, "target|$pendingId|$userId")) continue
            if (!pendingGroup.isOwner(userId)) {
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        rollbackLocalWeeklyTarget(context, pendingId, fetch.group)
                        correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                        markPendingWeeklyTargetSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    }
                    CloudGroupFetch.Missing ->
                        markPendingWeeklyTargetSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    CloudGroupFetch.Failed -> { /* keep the flag */ }
                }
                continue
            }
            // Round 14 P2-7: missing value is NOT a removal —
            // reconstruct from the optimistic local target
            // and re-mark entry+value atomically (see
            // pendingWeeklyTargetIntent).
            val (pendingTarget, targetValueMissing) =
                pendingWeeklyTargetIntent(
                    readPendingValue(
                        context,
                        KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX,
                        pendingId, userId, entryOwner == null
                    ),
                    pendingGroup.weeklyTargetCount
                )
            if (targetValueMissing) {
                markPendingWeeklyTargetSync(
                    context, pendingId, pendingTarget, pending = true,
                    userId = if (entryOwner == null) "" else userId
                )
            }
            when (val outcome = setWeeklyTargetInFirestoreTransactionBestEffort(
                context = context,
                groupId = pendingId,
                actorUserId = userId,
                targetCount = pendingTarget,
                fallbackGroup = pendingGroup,
                nowMillis = System.currentTimeMillis()
            )) {
                is OwnerWriteOutcome.Written -> {
                    mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId,
                        preserveWeeklyTarget =
                            readPendingWeeklyTarget(context, pendingId, userId, entryOwner == null) != pendingTarget
                    )
                    clearPendingWeeklyTargetIfUnchanged(context, pendingId, userId, pendingTarget, entryOwner == null)
                    clearPendingOpBackoff(context, "target|$pendingId|$userId")
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingWeeklyTargetSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    rollbackLocalWeeklyTarget(context, pendingId, outcome.cloudGroup)
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    markPendingWeeklyTargetSync(context, pendingId, null, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    rollbackLocalWeeklyTarget(context, pendingId, outcome.cloudGroup)
                }
                OwnerWriteOutcome.Denied ->
                    recordPendingOpDenied(context, "target|$pendingId|$userId")
                OwnerWriteOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Retry pending target periods (Fix 324 Item 5 shape).
        // P3-20: a legacy WEEK pending period whose cloud copy is
        // already WEEK (the default) clears without a write; denied
        // period writes back off instead of retrying every refresh.
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_TARGET_PERIOD_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            // Round 29 Area B F2: see the rename arm —
            // gated BEFORE the value reconstruction
            // below, which re-marks the bare entry.
            if (!pendingOwnerWriteMayReplay(
                    entryOwner, pendingGroup, userId
                )
            ) {
                continue
            }
            if (pendingGroup == null) {
                markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                continue
            }
            // Round 32 Area B F4: backoff before BOTH
            // fetches in this arm — the demoted-owner
            // fetch below and the WEEK-default fetch
            // (Round 31 F5 moved it ahead of the
            // latter only). Demoted classification
            // unchanged when due.
            if (!isPendingOpDue(context, "period|$pendingId|$userId")) continue
            // Round 14 P2-7: a missing period value is not a
            // void intent — reconstruct from the optimistic
            // local period and re-mark entry+value atomically
            // instead of clearing the flag and losing it.
            val storedPeriod = readPendingTargetPeriod(
                context, pendingId, userId, entryOwner == null
            )
            // Round 36 Area B F2: a corrupt stored period
            // (garbage kind, invalid/reversed CUSTOM
            // range, stale non-CUSTOM keys) now reads
            // absent here and reconstructs SANITIZED
            // from the optimistic local period — the raw
            // local triple re-marked verbatim could fail
            // validation again and loop.
            val pendingPeriod = storedPeriod
                ?: reconstructedPendingTargetPeriod(
                    pendingGroup.targetPeriodKind,
                    pendingGroup.targetPeriodStartDateKey,
                    pendingGroup.targetPeriodEndDateKey
                )?.also { reconstructed ->
                    markPendingTargetPeriodSync(
                        context, pendingId, reconstructed.first,
                        reconstructed.second, reconstructed.third,
                        pending = true,
                        userId = if (entryOwner == null) "" else userId
                    )
                }
            if (!pendingGroup.isOwner(userId)) {
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        rollbackLocalTargetPeriod(context, pendingId, fetch.group)
                        correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                        markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                    }
                    CloudGroupFetch.Missing ->
                        markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                    CloudGroupFetch.Failed -> { /* keep the flag */ }
                }
                continue
            }
            if (pendingPeriod == null) {
                // Round 36 Area B F2: corrupt stored
                // period AND no sane local reconstruction
                // (CUSTOM with an invalid range) — clear
                // the owed flag instead of inventing WEEK
                // over the cloud period or denying
                // forever. The cloud period stands.
                markPendingTargetPeriodSync(
                    context, pendingId, null, "", "",
                    pending = false, userId = userId,
                    clearLegacy = entryOwner == null
                )
                continue
            }
            val (kind, startKey, endKey) = pendingPeriod
            // Round 31 Area B F5 + Round 32 Area B F4:
            // the denied-backoff check above runs
            // before this WEEK-default cloud fetch too
            // — a backed-off period entry costs no
            // cloud get. The WEEK-blank-custom-keys
            // logic itself is unchanged; it just runs
            // only when due.
            if (kind == GroupPeriodKind.WEEK && startKey.isBlank() && endKey.isBlank()) {
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        if (fetch.group.targetPeriodKind == GroupPeriodKind.WEEK) {
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                            continue
                        }
                    }
                    CloudGroupFetch.Missing -> {
                        markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                        continue
                    }
                    CloudGroupFetch.Failed -> continue
                }
            }
            when (val outcome = pushTargetPeriodInFirestoreTransactionBestEffort(
                context = context,
                groupId = pendingId,
                actorUserId = userId,
                kind = kind,
                startDateKey = startKey,
                endDateKey = endKey,
                nowMillis = System.currentTimeMillis()
            )) {
                is OwnerWriteOutcome.Written -> {
                    mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId,
                        preserveTargetPeriod =
                            readPendingTargetPeriod(context, pendingId, userId, entryOwner == null) != pendingPeriod
                    )
                    clearPendingTargetPeriodIfUnchanged(context, pendingId, userId, pendingPeriod, entryOwner == null)
                    clearPendingOpBackoff(context, "period|$pendingId|$userId")
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    rollbackLocalTargetPeriod(context, pendingId, outcome.cloudGroup)
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                    rollbackLocalTargetPeriod(context, pendingId, outcome.cloudGroup)
                }
                OwnerWriteOutcome.Denied ->
                    recordPendingOpDenied(context, "period|$pendingId|$userId")
                OwnerWriteOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // Retry pending owner changes. Round 6 P1: while the
        // create is still pending the intent is KEPT, not
        // cleared — the creator-only create upload no longer
        // carries extra owners, so clearing here lost them.
        // Create + join ran above; once both land this retry
        // writes the owners in the same refresh.
        for ((pendingId, entryOwner) in entriesForUser(KEY_PENDING_OWNER_SYNC_IDS)) {
            if (actorGone()) return false
            val pendingGroup = readAllGroups(context)[pendingId]
            // Round 29 Area B F2: see the rename arm —
            // a member-not-owner must not run the owner
            // transaction, classify NotOwnerInCloud and
            // clear another account's owed owner intent.
            if (!pendingOwnerWriteMayReplay(
                    entryOwner, pendingGroup, userId
                )
            ) {
                continue
            }
            if (pendingGroup == null) {
                markPendingOwnerSync(context, pendingId, pending = false, userId = userId, clearLegacy = entryOwner == null)
                continue
            }
            if (hasPendingForGroup(readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), pendingId)) {
                continue // kept owed until create + joins land
            }
            if (!isPendingOpDue(context, "owner|$pendingId|$userId")) continue
            // Round 4 P3: retry the stored INTENT (delta vs the
            // list the actor saw), merged onto the fresh cloud
            // base in the transaction — a concurrent owner's
            // change is preserved, not clobbered by the stale
            // absolute local list. Legacy flags without intent
            // keep the absolute-list behavior.
            // Round 39 Area B N4: present-but-corrupt
            // intent clears as a no-op — it must never
            // fall through to the legacy absolute-list
            // replay below, which clobbered a concurrent
            // owner's change with the stale local list.
            val ownerIntentState = readPendingOwnerIntentState(
                context, pendingId, userId, entryOwner == null
            )
            if (ownerIntentState ==
                PendingOwnerIntentState.Corrupt
            ) {
                markPendingOwnerSync(
                    context, pendingId, pending = false,
                    userId = userId,
                    clearLegacy = entryOwner == null
                )
                clearPendingOpBackoff(
                    context, "owner|$pendingId|$userId"
                )
                continue
            }
            val ownerIntent =
                (ownerIntentState as?
                    PendingOwnerIntentState.Valid)?.intent
            val pendingOwners = ownerIntent?.second
                ?: pendingGroup.effectiveOwnerUserIds()
            // Round 7 P1: a proposed owner whose join is
            // still owed is not a cloud member yet — writing
            // now classifies InvalidOwners and clears the
            // intent. Keep it owed; join retry runs earlier
            // in the refresh, so it lands the same pass once
            // the join does. (Cloud membership unknown here:
            // any pending-join uid in the proposal waits.)
            val owedJoinUids = pendingJoinUserIdsForGroup(context, pendingId)
            if (pendingOwners.any { it in owedJoinUids }) {
                // Prove cloud membership before waiting: a
                // stale join flag for a member who already
                // landed (joined from their own phone) must
                // not park the owner intent forever.
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        val cloudMemberIds =
                            fetch.group.members.mapTo(mutableSetOf()) { it.userId }
                        owedJoinUids.filter { it in cloudMemberIds }.forEach { uid ->
                            markPendingJoinSync(
                                context, pendingId, pending = false, userId = uid
                            )
                        }
                        if (ownerIntentWaitsForOwedJoin(
                                pendingOwners, cloudMemberIds, owedJoinUids
                            )
                        ) {
                            continue
                        }
                    }
                    // Unproven: keep the intent owed.
                    CloudGroupFetch.Missing, CloudGroupFetch.Failed -> continue
                }
            }
            when (val outcome = updateGroupOwnersTransactionBestEffort(
                context, pendingId, userId, pendingOwners,
                System.currentTimeMillis(),
                intentBaseUserIds = ownerIntent?.first
            )) {
                is OwnerWriteOutcome.Written -> {
                    // Clear only when no NEWER owner intent queued
                    // meanwhile; the merged outcome (which may
                    // carry a concurrent owner's addition) is
                    // adopted either way, preserving other intent
                    // and dirty rows.
                    // Round 39 N4: a newer CORRUPT intent
                    // also counts as newer — preserve the
                    // entry so the next retry clears it as
                    // a no-op instead of this clear
                    // silently destroying it.
                    val newerState = readPendingOwnerIntentState(
                        context, pendingId, userId, entryOwner == null
                    )
                    val newerIntent = when (newerState) {
                        is PendingOwnerIntentState.Valid ->
                            newerState.intent
                                .takeIf { it != ownerIntent }
                        PendingOwnerIntentState.Corrupt ->
                            ownerIntent ?: (emptyList<String>() to
                                emptyList<String>())
                        PendingOwnerIntentState.Absent -> null
                    }
                    mergeOutcomePreservingLocalIntent(
                        context, outcome.group, userId,
                        preserveOwners = newerIntent != null
                    )
                    if (newerIntent == null) {
                        markPendingOwnerSync(context, pendingId, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    }
                    clearPendingOpBackoff(context, "owner|$pendingId|$userId")
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingOwnerSync(context, pendingId, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    markPendingOwnerSync(context, pendingId, pending = false, userId = userId, clearLegacy = entryOwner == null)
                    correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                }
                OwnerWriteOutcome.Denied ->
                    recordPendingOpDenied(context, "owner|$pendingId|$userId")
                OwnerWriteOutcome.Failed -> { /* keep the flag */ }
            }
        }

        // P2-5: retry invite-code publication that has not landed.
        // Round 15 Area B P2-3: iterate EVERY entry, not only
        // this user's — an entry keyed to a superseded creator
        // (creator transfer) was filtered out of the new
        // creator's refresh forever, stranding the publish.
        // One attempt per group; the write itself re-keys the
        // obligation to the proven cloud creator and clears
        // superseded owners, or clears all when the group
        // proves gone.
        val invitePublishGroupIds = readStringSet(
            context, KEY_PENDING_INVITE_PUBLISH_IDS
        ).map { parsePendingEntry(it).first }.distinct()
        for (pendingId in invitePublishGroupIds) {
            if (actorGone()) return false
            if (hasPendingForGroup(readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS), pendingId)) {
                continue // the create retry publishes after pushing
            }
            // Owners incl. null for legacy bare entries
            // (mapNotNull would silently drop the bare form).
            val entryOwners: List<String?> = readStringSet(
                context, KEY_PENDING_INVITE_PUBLISH_IDS
            ).map { parsePendingEntry(it) }
                .filter { it.first == pendingId }
                .map { it.second }
            val localGroup = readAllGroups(context)[pendingId]
            // Another account's entry for a group this user
            // neither created (locally) nor owns an entry for
            // is not this refresh's to land or clear — unless
            // the local copy proves this user is the current
            // creator (the transfer case).
            // Round 16 Area B P2-3: a superseded entry
            // (departed/blank creator) is this refresh's to
            // land when the local copy proves this user is
            // the healed creator or the earliest owner —
            // both can heal the creator slot, and the
            // publish re-keys to the proven cloud creator.
            val mineToRetry = entryOwners.any {
                it == null || it == userId
            } || localGroup?.creatorUserId == userId ||
                (localGroup != null && (
                    userId == healedCreatorUserId(localGroup) ||
                        // P3-6: any owner can land it.
                        userId in localGroup.effectiveOwnerUserIds()
                    ))
            if (!mineToRetry) continue
            if (!isPendingOpDue(context, "invite|$pendingId|$userId")) continue
            // Denied backoff keys to the EFFECTIVE creator
            // (P2-3) — an earliest-owner retry must honour
            // that stamp too, not spin past it.
            val localEffectiveCreator = localGroup
                ?.let { healedCreatorUserId(it) }
                ?.takeIf { it.isNotBlank() && it != userId }
            if (localEffectiveCreator != null &&
                !isPendingOpDue(
                    context, "invite|$pendingId|$localEffectiveCreator"
                )
            ) {
                continue
            }
            val group = localGroup ?: when (val fetch = fetchCloudGroup(context, pendingId)) {
                is CloudGroupFetch.Found -> fetch.group
                CloudGroupFetch.Missing -> {
                    // Group gone: every creator's publish
                    // entry for it is moot (Round 8 B2).
                    clearAllPendingInvitePublish(context, pendingId)
                    continue
                }
                CloudGroupFetch.Failed -> continue
            }
            // A legacy bare entry for a group whose creator
            // is someone else, with no keyed entry of ours:
            // re-key it to that creator instead of attempting
            // a publish the rules will deny — their refresh
            // (or a later transfer back) lands it, and the
            // bare entry stops waking this account's worker.
            // A keyed entry of OURS still attempts: the
            // transaction reads the cloud creator and either
            // publishes, heals, or transfers the obligation.
            // Round 16 P2-3: re-key to the EFFECTIVE
            // creator (healed), never a departed/blank
            // stored creator nobody can publish as.
            val effectiveCreator = healedCreatorUserId(group)
            if (effectiveCreator.isBlank()) {
                // No members, no creator: the publish is
                // moot and would retry forever.
                clearAllPendingInvitePublish(context, pendingId)
                continue
            }
            if (entryOwners.isNotEmpty() &&
                entryOwners.all { it == null } &&
                effectiveCreator != userId &&
                // Any owner attempts instead (P3-6): their
                // heal/publish lands under the owner arm.
                userId !in group.effectiveOwnerUserIds()
            ) {
                markPendingInvitePublishForCreator(
                    context, pendingId, effectiveCreator
                )
                continue
            }
            // writeGroupInviteBestEffort marks/clears the pending
            // flag itself (creator-gated) and records denied backoff.
            writeGroupInviteBestEffort(context, group)
        }

        // P2-5: retry still-owed member_history mirrors (stats
        // landed earlier, mirror fetch/push failed). The mirror
        // marks/clears its own flag.
        for ((pendingId, mirrorOwner) in entriesForUser(KEY_PENDING_MIRROR_SYNC_IDS)) {
            if (actorGone()) return false
            // Round 29 Area B F2: a bare mirror entry is
            // another account's owed history push while
            // the signed-in user holds no member row —
            // running this user's mirror cleared the
            // bare entry (markPendingEntry drops the
            // legacy form) and killed the owner's owed
            // mirror. Leave it owed for a member.
            if (!pendingMirrorMayReplay(
                    mirrorOwner,
                    readAllGroups(context)[pendingId],
                    userId
                )
            ) {
                continue
            }
            // Round 13 P3: future-only mirror waits for its
            // date (periodic refresh promotes it then) —
            // attempting it now only re-pushes arrived days.
            val mirrorEntry = if (mirrorOwner == null) {
                pendingId
            } else {
                pendingEntry(pendingId, userId)
            }
            if (isFutureOnlyMirrorOwed(context, mirrorEntry)) continue
            // Round 9 Area B P2-1: one group's mirror failure
            // (timeout included) must not abort the whole
            // refresh — the mirror stays owed for the next run.
            try {
                mirrorMemberHistoryForGroup(context, userId, pendingId)
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    markPendingMirrorSync(context, pendingId, userId, pending = true)
                } else {
                    throw e
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Member history mirror retry failed for $pendingId", e)
                markPendingMirrorSync(context, pendingId, userId, pending = true)
            }
        }

        // P2-7: retry still-owed invite-doc deletes for this user.
        // Round 7 Area B P2: a group that LIVES again voids
        // the entry whoever its creator is — the old
        // same-creator arm deleted the invite of a live,
        // restored/recreated group, killing its join link.
        // Only a gone group lets the delete land (rules:
        // dead-group invite cleanup).
        val seenInviteDeletes = mutableSetOf<Pair<String, String>>()
        for (entry in readStringSet(context, KEY_PENDING_INVITE_DELETE_IDS).toList()) {
            if (actorGone()) return false
            val parts = entry.split("|")
            // Round 16 Area B P3-9: a blank-actor (or legacy
            // two-part) entry is ADOPTED by the signed-in
            // user — the old exact-actor check skipped it
            // forever while hasPendingGroupOps kept waking
            // SyncWorker for it. The group-lives void check
            // below and the rules (dead-group cleanup / live
            // creator only) gate the actual delete, so
            // adoption cannot kill a live group's invite.
            // Another account's KEYED entry still never runs
            // under this session.
            val entryActor = parts.getOrNull(2).orEmpty()
            if (parts.size < 2 ||
                (entryActor.isNotBlank() && entryActor != userId)
            ) {
                continue
            }
            val (code, pendingGroupId) = parts[0] to parts[1]
            // Blank-actor + adopted keyed forms of the same
            // delete attempt once per refresh.
            if (!seenInviteDeletes.add(code to pendingGroupId)) continue
            if (!isPendingOpDue(context, "invitedelete|$pendingGroupId|$userId")) continue
            when (val fetch = fetchCloudGroup(context, pendingGroupId)) {
                is CloudGroupFetch.Found -> {
                    markPendingInviteDelete(
                        context, code, pendingGroupId, userId, pending = false
                    )
                    continue
                }
                CloudGroupFetch.Missing ->
                    deleteGroupInviteBestEffort(context, code, pendingGroupId, userId)
                CloudGroupFetch.Failed -> { /* keep the flag */ }
            }
        }

        if (actorGone()) return false
        val snapResult = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups")
                    .whereArrayContains("memberIds", userId)
                    .limit(CLOUD_GROUPS_READ_LIMIT.toLong())
                    .get()
                    .await()
            }
        }
        val snap = snapResult.getOrNull() ?: run {
            // Fix 156: name the refusal (permission / quota /
            // unauthenticated) instead of masking every failure as
            // "couldn't reach the server".
            val code = (snapResult.exceptionOrNull()
                as? FirebaseFirestoreException)?.code
            lastGroupReadError = groupServerErrorMessage(code)
            Log.w(LOG_TAG, "Groups refresh query failed for $userId (${code ?: "timeout"}); serving local copy.")
            return false
        }
        // Round 6 Area B P2 (cache hit unproven): a cache
        // snapshot confirms NOTHING and no longer merges —
        // merging it adopted stale membership/owners over the
        // local copy and advanced baselines on unproven data.
        // Pending ops above already ran; serve local, retry
        // judging callers (Top 3) on the false return.
        val serverConfirmed = !snap.metadata.isFromCache
        if (!serverConfirmed) {
            lastGroupReadError = "Couldn't reach the server — showing the saved copy."
            return false
        }
        lastGroupReadError = null
        // Round 14 P3-5: a full page is a truncated read —
        // merged below, but absence from it proves nothing,
        // so the stale-drop is skipped entirely. (Returning
        // false instead would retry Top 3 / SyncWorker
        // forever against a permanent >cap membership set.)
        val bulkTruncated = cloudGroupsReadTruncated(snap.documents.size)
        if (bulkTruncated) {
            Log.w(
                LOG_TAG,
                "Cloud groups read truncated at " +
                    "$CLOUD_GROUPS_READ_LIMIT for $userId; " +
                    "skipping stale-drop"
            )
        }
        // Round 13 P2: never merge the actor's snapshot into
        // local state under a switched account.
        if (actorGone()) return false

        // Registry-lock fix (15 Dec 2026): the merge read-modify-write
        // runs under registryLock so a tap (or listener merge) cannot
        // interleave and be clobbered by this stale snapshot.
        var bulkMalformedRemote = false
        // Round 31 Area B F1: local members this bulk
        // merge drops (removed in the cloud) — their
        // Top 3 tray items retract after the lock.
        val bulkDroppedMembers = mutableListOf<Pair<String, String>>()
        val staleLocalGroups = synchronized(registryLock) {
            val all = readAllGroups(context)
            // Round 5 Area B P2: ANY account's pending create
            // protects the local copy from the stale-drop, not
            // only this user's (see hasAnyPendingCreate).
            val remainingPendingCreates = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)
            )
            val pendingJoins = pendingGroupIdsForUser(
                readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS), userId
            )
            val pendingOwnerIds = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS)
            )
            val pendingRemovedByGroup = readPendingRemovedUserIdsByGroup(context)
            val pendingDeleteIds = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS)
            )
            val pendingTargetIds = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS)
            )
            val pendingPeriodIds = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS)
            )
            val pendingRenameIds = pendingGroupIdsAnyUser(
                readStringSet(context, KEY_PENDING_RENAME_SYNC_IDS)
            )
            val remoteIds = hashSetOf<String>()
            var malformedRemote = false
            var changed = false
            val dirtyAfterFlush = getDirtyGroupSyncIds(context, userId)

            snap.documents.forEach { doc ->
                remoteIds.add(doc.id)
                // Round 7 Area B P3 (malformed remote): an
                // unparseable server doc keeps its local copy
                // (and its stale-drop protection via remoteIds)
                // but the refresh is NOT a clean confirmation —
                // judging callers (Top 3) must retry instead of
                // ranking the stale local copy as fresh.
                val remote = parseFirestoreGroupDoc(doc.id, doc.data) ?: run {
                    malformedRemote = true
                    return@forEach
                }
                // Round 6 P2: deleted markers are per-user —
                // only this user's (or a legacy bare) marker
                // gates their merge; another account's marker
                // never blocks this user's restore.
                if (isGroupDeletedForUser(context, doc.id, userId)) {
                    if (doc.id in pendingDeleteIds ||
                        remote.members.none { it.userId == userId }
                    ) {
                        return@forEach
                    }
                    clearGroupDeletedLocally(context, doc.id, userId)
                }
                if (remote.id in pendingJoins) return@forEach
                // Round 4 P2: stamp only groups actually merged
                // from a server snapshot (pending-join local copies
                // are optimistic, deleted-pending are on their way
                // out — neither is a confirmed look).
                if (serverConfirmed) {
                    recordServerConfirmedGroup(userId, remote.id, remote.updatedAtMillis)
                }
                val local = all[remote.id]
                val merged = mergeRemoteAndLocalGroup(
                    local,
                    remote,
                    // Round 7 Area B P1 (bulk owed joins): the
                    // bulk merge dropped local-only members
                    // whose join is still owed (creator-only
                    // create shape) — only the single/listener
                    // merge preserved them, so one bulk refresh
                    // erased the owed joiner and their pending
                    // retry then found no member row.
                    preserveLocalOnlyMemberIds =
                        pendingJoinUserIdsForGroup(context, remote.id),
                    preserveLocalOwners = remote.id in pendingOwnerIds,
                    preserveLocalMemberUserId = if (remote.id in dirtyAfterFlush) userId else null,
                    dirtyUserIds = dirtyUserIdsForGroup(context, remote.id),
                    pendingRemovedUserIds = pendingRemovedByGroup[remote.id].orEmpty(),
                    preserveLocalWeeklyTarget = remote.id in pendingTargetIds,
                    preserveLocalTargetPeriod = remote.id in pendingPeriodIds,
                    preserveLocalName = remote.id in pendingRenameIds
                )
                // P2-4: all members, not only the refreshing
                // user — another account's adopted row on this
                // phone must not double-count on its next push.
                advanceBaselinesForAdoptedMembers(context, remote.id, local, remote, merged)
                if (merged != local) {
                    all[remote.id] = merged
                    changed = true
                }
                val mergedMemberIds = merged.members
                    .mapTo(mutableSetOf()) { it.userId }
                local?.members?.forEach { localMember ->
                    if (localMember.userId !in mergedMemberIds) {
                        bulkDroppedMembers.add(
                            remote.id to localMember.userId
                        )
                    }
                }
            }
            bulkMalformedRemote = malformedRemote
            if (changed) {
                writeAllGroups(context, all)
            }
            if (GROUPS_CLOUD_SYNC_ENABLED && !snap.metadata.isFromCache &&
                !bulkTruncated
            ) {
                all.values
                    .filter { g ->
                        // Round 21 Area B F1: pending-join groups
                        // ARE stale candidates now — a removed
                        // uid's join can never land, and only
                        // the get-denial proof below may drop
                        // them (a merely-not-yet-joined cloud
                        // doc keeps the owed join untouched).
                        g.members.any { it.userId == userId } &&
                            g.id !in remoteIds &&
                            g.id !in remainingPendingCreates
                    }
                    .associateBy { it.id }
            } else {
                emptyMap()
            }
        }

        bulkDroppedMembers.forEach { (droppedGroupId, droppedUserId) ->
            com.example.notifications.GroupWeeklyTop3Worker
                .cancelTrayNotificationsForGroup(
                    context, droppedGroupId, droppedUserId
                )
        }

        if (staleLocalGroups.isNotEmpty()) {
            val confirmedStaleIds = mutableListOf<String>()
            staleLocalGroups.forEach { (staleId, localGroup) ->
                if (actorGone()) return@forEach
                // Round 13 P3: malformed id never reaches
                // document(); keep the local copy untouched.
                if (!isValidFirestoreId(staleId)) return@forEach
                // A local group absent from the server snapshot is
                // either never uploaded or left/removed elsewhere.
                // Distinguish by reading the cloud doc by id.
                val hasPendingJoin = hasPendingJoinForUser(
                    context, staleId, userId
                )
                val cloudResult = runCatchingCancellable {
                    withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                        db.collection("groups").document(staleId).get().await()
                    }
                }
                val cloudSnap = cloudResult.getOrNull()
                // Round 21 Area B F1: list-absent (this stale
                // set) + get PERMISSION_DENIED proves removal
                // — the get arm denies ONLY a removed uid
                // (every other signed-in uid may get by id).
                // The old cloudSnap==null -> Unit kept the
                // local copy forever: share handed out the
                // old code, pending join/leave looped, and
                // account delete aborted on the leave. The
                // drop below clears pending join/leave via
                // clearPendingGroupOpsForUser.
                val getDeniedRemoved =
                    (cloudResult.exceptionOrNull()
                        as? FirebaseFirestoreException)?.code ==
                        FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                        actorStillSignedIn(userId)
                when {
                    getDeniedRemoved ->
                        confirmedStaleIds.add(staleId)
                    cloudSnap == null -> Unit
                    // P3-17/P3-21 + Round 6 P2: a cache hit OR
                    // miss proves nothing — never upload
                    // (resurrect), drop, or adopt on it.
                    cloudSnap.metadata.isFromCache -> Unit
                    !cloudSnap.exists() -> {
                        // Round 21 F1: a pending join explains
                        // the absence (create/join not landed
                        // yet) — never drop or upload it here.
                        if (hasPendingJoin) {
                            // keep the local copy + owed join
                        } else {
                        // P3-21: a stale sole-creator copy with no
                        // pending create is a group deleted elsewhere
                        // (or never uploaded before groups sync) —
                        // uploading it resurrects a deleted group.
                        // Drop this user's copy instead. Multi-member
                        // legacy groups still upload (migration).
                        val soleCreator = localGroup.members.size == 1 &&
                            localGroup.creatorUserId == userId &&
                            localGroup.members.first().userId == userId
                        if (soleCreator) {
                            confirmedStaleIds.add(staleId)
                        } else {
                            when (val outcome = pushGroupToFirestoreOutcome(context, localGroup)) {
                                PushGroupOutcome.Pushed ->
                                    writeGroupInviteBestEffort(context, localGroup)
                                is PushGroupOutcome.AlreadyInCloud ->
                                    upsertRemoteGroupLocally(context, outcome.cloudGroup)
                                else -> { /* keep the local copy */ }
                            }
                        }
                        }
                    }
                    else -> {
                        val remote = parseFirestoreGroupDoc(cloudSnap.id, cloudSnap.data)
                        if (remote != null &&
                            remote.members.none { it.userId == userId } &&
                            // Round 21 F1: not-yet-joined is
                            // not removed — an owed join keeps
                            // its local copy until it lands or
                            // the get-denial proof drops it.
                            !hasPendingJoin
                        ) {
                            confirmedStaleIds.add(staleId)
                        } else if (remote != null &&
                            remote.members.any { it.userId == userId }
                        ) {
                            upsertRemoteGroupLocally(context, remote)
                        }
                    }
                }
            }
            // P2-13: stale-drop cleanup is PER USER. Another account
            // on this phone may still be a member of the same group
            // with its own ledger/baseline/pending ops — only this
            // user's state dies, and the registry copy keeps the
            // remaining members (this user removed, owners healed).
            // No deleted marker: rejoining merges the group back.
            if (actorGone()) return false
            confirmedStaleIds.forEach { staleId ->
                clearGroupDeletedLocally(context, staleId, userId)
                clearGroupDirtyForSync(context, staleId, userId)
                clearLastSyncedMember(context, staleId, userId)
                clearGroupDailyLedger(context, staleId, userId)
                clearPendingGroupOpsForUser(context, staleId, userId)
                synchronized(registryLock) {
                    val all = readAllGroups(context)
                    val local = all[staleId]
                    if (local != null) {
                        val remaining = local.members.filterNot { it.userId == userId }
                        if (remaining.isEmpty()) {
                            all.remove(staleId)
                        } else {
                            val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
                                remainingMembers = remaining,
                                currentOwners = local.effectiveOwnerUserIds(),
                                currentCreatorUserId = local.creatorUserId,
                                removedUserId = userId
                            )
                            all[staleId] = local.copy(
                                members = remaining,
                                ownerUserIds = owners,
                                creatorUserId = creator,
                                serverTotalCount = remaining.sumOf {
                                    it.lifetimeTotalCount.coerceAtLeast(0L)
                                }
                            )
                        }
                        writeAllGroups(context, all)
                    }
                }
                com.example.floating.FloatingCounterManager
                    .onGroupRemovedOrLeft(context, staleId)
                com.example.notifications.GroupWeeklyTop3Worker
                    .cancelTrayNotificationsForGroup(
                        context, staleId, userId
                    )
            }
        }
        if (bulkMalformedRemote) {
            lastGroupReadError =
                "Could not read a group from the server — showing the saved copy."
            return false
        }
        if (actorGone()) return false
        return serverConfirmed
    }

    /**
     * Round 14 P3-3 membership proof, shared by Share and
     * copy-link (Round 21): the snapshot may be stale — the
     * actor left, was removed, deleted the group locally,
     * has a leave/delete/removal still owed, or the account
     * switched since the detail opened. A stale snapshot
     * must never hand out the invite link/code.
     * Round 26 Area B: STRICT actor fence — signed-out
     * fails closed. authUidMismatch(null, actor) is false
     * (no DIFFERENT account), so a sign-out landing
     * between the publish verdict and the Main-thread
     * launch still handed out the live invite over the
     * login screen, and copy still wrote the full link.
     * Only the same account still signed in may hand out
     * an invite; offline signed-in is unaffected (the
     * cached auth uid is still present).
     */
    private fun inviteMembershipValid(
        context: Context,
        groupId: String,
        actorUserId: String
    ): Boolean {
        if (!actorStillSignedIn(actorUserId)) return false
        if (deletionBlocked(context, actorUserId)) return false
        if (isGroupDeletedForUser(context, groupId, actorUserId)) {
            return false
        }
        val pendingOut = pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS),
            actorUserId
        ) + pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS),
            actorUserId
        ) + readPendingRemovedUserIdsByGroup(context)
            .filterValues { actorUserId in it }.keys
        if (groupId in pendingOut) return false
        val local = getGroupById(context, groupId) ?: return false
        return local.members.any { it.userId == actorUserId }
    }

    /**
     * Round 25 Area B P3 (share final launch): judge
     * the launch moment, not the publish moment. A
     * removal / leave / delete / pending-out / account
     * switch landing between the publish verdict and
     * the Main-thread startActivity (or between a
     * failed WhatsApp attempt and the chooser) still
     * handed out the live invite. Null = launch may
     * proceed; otherwise the blocked outcome to return
     * instead. A current code that no longer matches
     * the bound code blocks as a collision (the bound
     * verdict says nothing about the new code, and the
     * old code may have been rotated away). Pure.
     */
    internal fun shareLaunchRecheckDecision(
        membershipValid: Boolean,
        currentCode: String,
        boundCode: String
    ): ShareInviteOutcome? = when {
        !membershipValid -> ShareInviteOutcome.BlockedNotMember
        GroupLogic.normalizeInviteCode(currentCode) !=
            GroupLogic.normalizeInviteCode(boundCode) ->
            ShareInviteOutcome.BlockedCollision
        else -> null
    }

    /**
     * Round 27 Area B F3 (share name at launch): the
     * share text (message to subject) for one launch
     * attempt, built from the FRESHEST local copy with
     * the verdict's BOUND code forced in. The message
     * used to be built once at publish time and the
     * launch recheck judged membership + code only, so
     * a rename landing between publish and launch
     * shared the OLD group name with the live link.
     * Rebuilding at each launch (after the recheck
     * passes) carries the current name; forcing the
     * bound code means a re-read code the verdict did
     * not cover can never ride along (a rotated code
     * still blocks in the recheck first). The full
     * invite link contract is unchanged. Pure.
     */
    internal fun shareInviteTextForLaunch(
        freshGroup: GroupItem,
        boundCode: String
    ): Pair<String, String> {
        val boundGroup = freshGroup.copy(inviteCode = boundCode)
        return GroupLogic.buildMergedWhatsAppInviteMessage(
            group = boundGroup
        ) to "Join ${
            GroupLogic.sanitizeShareGroupName(boundGroup.name)
        } on 1 Crore"
    }

    /**
     * Round 25 Area B P3: a share that never launched
     * is LaunchFailed, whatever the publish verdict
     * was — never Published (silent) or Unpublished
     * (implies shared). Pure for tests.
     */
    internal fun shareLaunchFinalOutcome(
        publishOutcome: ShareInviteOutcome,
        launched: Boolean
    ): ShareInviteOutcome =
        if (launched) publishOutcome
        else ShareInviteOutcome.LaunchFailed

    /**
     * Round 25 Area B P3 (copy prepare→clipboard gap):
     * prepareInviteLinkCopy returning Ready and the UI
     * writing the clipboard are two moments — a
     * removal/switch/code rotation in between copied a
     * link the copier may no longer hand out (or a
     * rotated-away code). Re-judged synchronously at
     * the clipboard write: membership gone =
     * BlockedNotMember, current code no longer EXACTLY
     * the prepared code = NotReady (copy nothing, the
     * full-link contract is unchanged). Pure.
     */
    internal fun copyClipboardRecheckDecision(
        membershipValid: Boolean,
        currentCode: String,
        preparedCode: String
    ): CopyInviteLinkOutcome = when {
        !membershipValid -> CopyInviteLinkOutcome.BlockedNotMember
        currentCode != preparedCode ||
            !InviteLink.isExactInviteCode(preparedCode) ->
            CopyInviteLinkOutcome.NotReady
        else -> CopyInviteLinkOutcome.Ready
    }

    /**
     * Round 25: the clipboard-moment recheck for a
     * prepared copy (see copyClipboardRecheckDecision).
     * Call immediately before writing the clipboard.
     */
    fun preparedInviteLinkCopyStillValid(
        context: Context,
        groupId: String,
        userId: String,
        preparedCode: String
    ): CopyInviteLinkOutcome {
        val appContext = context.applicationContext
        val actorUserId = userId.trim().ifBlank {
            runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull().orEmpty()
        }
        return copyClipboardRecheckDecision(
            membershipValid = inviteMembershipValid(
                appContext, groupId, actorUserId
            ),
            currentCode = getGroupById(appContext, groupId)
                ?.inviteCode.orEmpty(),
            preparedCode = preparedCode
        )
    }

    /** True while an invite publish for [groupId] is still owed. */
    internal fun hasPendingInvitePublish(
        context: Context,
        groupId: String
    ): Boolean = readStringSet(context, KEY_PENDING_INVITE_PUBLISH_IDS)
        .any { parsePendingEntry(it).first == groupId }

    /**
     * Owner order (Round 21) copy verdict, pure for tests:
     * only a publish transaction that PROVES the invite
     * doc resolves (Published) is Ready. No publish
     * attempt / Unpublished copies nothing — a possibly
     * dead link must never reach the clipboard, unlike
     * Share's warn-and-share. [publishOwed] is retained
     * for the caller's pending-flag bookkeeping.
     */
    internal fun copyInviteLinkDecision(
        exactCode: Boolean,
        publishOwed: Boolean,
        publishOutcome: ShareInviteOutcome?
    ): CopyInviteLinkOutcome = when {
        !exactCode && publishOutcome == null ->
            CopyInviteLinkOutcome.BlockedInvalidCode
        publishOutcome == null ->
            CopyInviteLinkOutcome.NotReady
        publishOutcome == ShareInviteOutcome.Published ->
            CopyInviteLinkOutcome.Ready
        publishOutcome == ShareInviteOutcome.BlockedCollision ->
            CopyInviteLinkOutcome.BlockedCollision
        publishOutcome == ShareInviteOutcome.BlockedInvalidCode ->
            CopyInviteLinkOutcome.BlockedInvalidCode
        publishOutcome == ShareInviteOutcome.BlockedNotMember ->
            CopyInviteLinkOutcome.BlockedNotMember
        publishOutcome == ShareInviteOutcome.AlreadySharing ->
            CopyInviteLinkOutcome.AlreadyBusy
        else -> CopyInviteLinkOutcome.NotReady
    }

    /**
     * Round 23 Area B F1: publish attempts one copy/share
     * tap may spend chasing a code that keeps changing
     * under it (initial publish + republishes of the
     * current code). Bounded so a churning registry
     * settles as NotReady/blocked, never a publish loop.
     */
    internal const val MAX_BOUND_INVITE_PUBLISH_ATTEMPTS = 3

    /**
     * Round 23 Area B F1 (copy): a Published verdict for
     * code X copies ONLY X, and only while the current
     * local code still IS X exactly (the Round 22
     * exact-only copy contract). Current Y (a refresh /
     * regeneration landed during the publish) is
     * unproven — republish Y to prove it, bounded; still
     * mismatched after that, copy nothing (NotReady). A
     * current code that merely normalizes to X
     * (abc234 / ABC-234) keeps the exact-only verdict
     * (BlockedInvalidCode), never a republish loop over
     * the same normalized code. Non-Published verdicts
     * copy nothing whatever the current code is.
     */
    internal fun copyInvitePublishBoundStep(
        currentCode: String,
        verdict: InvitePublishVerdict,
        publishAttempts: Int
    ): InvitePublishBoundStep =
        if (verdict.outcome == ShareInviteOutcome.Published &&
            currentCode != verdict.boundCode &&
            GroupLogic.normalizeInviteCode(currentCode) !=
            verdict.boundCode &&
            publishAttempts < MAX_BOUND_INVITE_PUBLISH_ATTEMPTS
        ) {
            InvitePublishBoundStep.RepublishCurrent
        } else {
            InvitePublishBoundStep.UseVerdict
        }

    /** Round 23 Area B F1 (copy): terminal outcome once no republish runs. */
    internal fun copyInviteLinkBoundOutcome(
        currentCode: String,
        verdict: InvitePublishVerdict
    ): CopyInviteLinkOutcome = when {
        verdict.outcome != ShareInviteOutcome.Published ->
            copyInviteLinkDecision(
                exactCode = InviteLink.isExactInviteCode(currentCode),
                publishOwed = true,
                publishOutcome = verdict.outcome
            )
        currentCode == verdict.boundCode &&
            InviteLink.isExactInviteCode(verdict.boundCode) ->
            CopyInviteLinkOutcome.Ready
        GroupLogic.normalizeInviteCode(currentCode) ==
            verdict.boundCode ->
            // Proven code, but the stored form is not the
            // exact shape copy requires (Round 22).
            CopyInviteLinkOutcome.BlockedInvalidCode
        else ->
            // Published X, current Y, republishes spent:
            // Y was never proven — copy nothing.
            CopyInviteLinkOutcome.NotReady
    }

    /**
     * Round 23 Area B F1 (share): a shareable verdict
     * (Published, or Unpublished warn-and-share) is bound
     * to its code the same way. Current Y differing from
     * the bound code is republished so Y gets its own
     * verdict — Y may be another group's colliding code,
     * and the X verdict says nothing about it. A current
     * code that normalizes to the bound code shares the
     * BOUND code (abc234 stored, ABC234 proven/attempted);
     * an invalid current code that is the very code just
     * attempted (legacy heal could not fix it) settles
     * BlockedInvalidCode instead of republishing it.
     */
    internal fun shareInvitePublishBoundStep(
        currentCode: String,
        verdict: InvitePublishVerdict,
        publishAttempts: Int
    ): InvitePublishBoundStep =
        if ((verdict.outcome == ShareInviteOutcome.Published ||
                verdict.outcome == ShareInviteOutcome.Unpublished) &&
            GroupLogic.normalizeInviteCode(currentCode) !=
            verdict.boundCode &&
            publishAttempts < MAX_BOUND_INVITE_PUBLISH_ATTEMPTS
        ) {
            InvitePublishBoundStep.RepublishCurrent
        } else {
            InvitePublishBoundStep.UseVerdict
        }

    /** Round 23 Area B F1 (share): terminal outcome once no republish runs. */
    internal fun shareInviteBoundOutcome(
        currentCode: String,
        verdict: InvitePublishVerdict
    ): ShareInviteOutcome = when {
        verdict.outcome != ShareInviteOutcome.Published &&
            verdict.outcome != ShareInviteOutcome.Unpublished ->
            verdict.outcome
        !InviteLink.isValidInviteCode(currentCode) ->
            ShareInviteOutcome.BlockedInvalidCode
        GroupLogic.normalizeInviteCode(currentCode) ==
            verdict.boundCode ->
            verdict.outcome
        else ->
            // Shareable verdict for X, current Y,
            // republishes spent: Y is unproven and may
            // belong to another group — block the share.
            ShareInviteOutcome.BlockedCollision
    }

    /**
     * Owner order (Round 21): verify the invite link may be
     * copied. Membership is proven like Share; the
     * publish runs first (same transaction as Share)
     * and only a Published verdict is Ready.
     * Round 23 Area B F1: that verdict is bound to the
     * code it proved — the old code published local X,
     * then copied whatever current Y the registry held
     * when the publish landed, and Y was never proven
     * (dead, or another group's). Current != proven
     * republishes the current code to prove IT (bounded);
     * still mismatched copies nothing (NotReady). The
     * copied code is the proven bound code itself, so
     * the full link handed to the clipboard is the one
     * publication proved. Unpublished/invalid/collision/
     * not-member copy nothing.
     */
    suspend fun prepareInviteLinkCopy(
        context: Context,
        group: GroupItem,
        userId: String = ""
    ): PreparedInviteLinkCopy {
        val appContext = context.applicationContext
        val actorUserId = userId.trim().ifBlank {
            runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull().orEmpty()
        }
        if (!inviteMembershipValid(appContext, group.id, actorUserId)) {
            return PreparedInviteLinkCopy(
                CopyInviteLinkOutcome.BlockedNotMember
            )
        }
        // Publication is proven by the publish transaction
        // on EVERY copy tap: no pending flag on this phone
        // does not prove the invite doc exists (creator
        // may never have published), and copying a dead
        // link is exactly what the owner order forbids.
        // Offline therefore copies nothing (NotReady).
        // Claim the same busy guard as Share so a copy and a
        // share never publish concurrently.
        val claimed = synchronized(registryLock) {
            if (group.id in _shareInviteBusyGroupIds.value) {
                false
            } else {
                _shareInviteBusyGroupIds.update { it + group.id }
                true
            }
        }
        if (!claimed) {
            return PreparedInviteLinkCopy(
                CopyInviteLinkOutcome.AlreadyBusy
            )
        }
        try {
            var publishAttempts = 0
            while (true) {
                // Membership + the attempt's group are
                // re-read every attempt: a republish must
                // carry the CURRENT code, and a member who
                // left/was removed mid-publish neither
                // republishes nor copies.
                if (!inviteMembershipValid(
                        appContext, group.id, actorUserId
                    )
                ) {
                    return PreparedInviteLinkCopy(
                        CopyInviteLinkOutcome.BlockedNotMember
                    )
                }
                val attemptGroup = getGroupById(appContext, group.id)
                    ?: return PreparedInviteLinkCopy(
                        CopyInviteLinkOutcome.BlockedNotMember
                    )
                markPendingInvitePublishSync(
                    appContext, group.id, pending = true,
                    userId = healedCreatorUserId(attemptGroup)
                )
                publishAttempts++
                val verdict = runCatchingCancellable {
                    writeGroupInviteOutcome(appContext, attemptGroup)
                }.getOrElse { err ->
                    Log.w(
                        LOG_TAG,
                        "Invite publish failed for ${group.id}", err
                    )
                    InvitePublishVerdict(
                        ShareInviteOutcome.Unpublished,
                        GroupLogic.normalizeInviteCode(
                            attemptGroup.inviteCode
                        )
                    )
                }
                if (!inviteMembershipValid(
                        appContext, group.id, actorUserId
                    )
                ) {
                    return PreparedInviteLinkCopy(
                        CopyInviteLinkOutcome.BlockedNotMember
                    )
                }
                val current = getGroupById(appContext, group.id)
                    ?: return PreparedInviteLinkCopy(
                        CopyInviteLinkOutcome.BlockedNotMember
                    )
                if (copyInvitePublishBoundStep(
                        current.inviteCode, verdict, publishAttempts
                    ) == InvitePublishBoundStep.RepublishCurrent
                ) {
                    continue
                }
                val decision = copyInviteLinkBoundOutcome(
                    current.inviteCode, verdict
                )
                return if (decision == CopyInviteLinkOutcome.Ready) {
                    // The PROVEN code, never a re-read
                    // current code the verdict did not cover.
                    PreparedInviteLinkCopy(decision, verdict.boundCode)
                } else {
                    PreparedInviteLinkCopy(decision)
                }
            }
        } finally {
            _shareInviteBusyGroupIds.update { it - group.id }
        }
    }

    /**
     * Publishes the invite lookup, then shares. Round 9 Area B
     * Share P2: a KNOWN collision blocks the share — the old
     * Boolean shared the current local code even when the
     * publish had just proven it belongs to another group,
     * sending invitees into that group. Unpublished (offline /
     * not creator / timeout) still shares with a warning: the
     * code is this group's own and the pending retry heals it.
     * Round 23 Area B F1: either verdict is bound to the
     * code it proved/attempted — the old code then shared
     * whatever current Y the registry held, and Y could be
     * another group's colliding code the X verdict never
     * judged. Current != bound republishes Y for its own
     * verdict (bounded); still mismatched blocks the
     * share, and the message carries the bound code.
     * P3: the publish runs in [sharePublishScope] with the
     * pending flag marked first, so leaving the screen neither
     * cancels it before the flag lands nor frees the busy
     * guard for a second publish on re-entry.
     */
    suspend fun launchMergedWhatsAppInvite(
        context: Context,
        group: GroupItem,
        // Round 14 P3-3: the account tapping Share, bound at
        // entry; blank falls back to the signed-in uid.
        userId: String = ""
    ): ShareInviteOutcome {
        val claimed = synchronized(registryLock) {
            if (group.id in _shareInviteBusyGroupIds.value) {
                false
            } else {
                _shareInviteBusyGroupIds.update { it + group.id }
                true
            }
        }
        if (!claimed) return ShareInviteOutcome.AlreadySharing
        val appContext = context.applicationContext
        // Round 10 Area B P3-8: publish AND share sheet run
        // in sharePublishScope, and the caller awaits
        // NonCancellable — leaving the detail screen used to
        // cancel the composition scope awaiting the publish,
        // so the sheet (and the warning toast) never appeared
        // even though the publish landed. The sheet launches
        // from the application context, so navigation cannot
        // strand it; the busy guard now covers the sheet too.
        val share = sharePublishScope.async {
            try {
                // Round 13 Area B P3: legacy invite codes
                // (local decode allows 4..10 chars) that are
                // not exactly 6 valid chars can never resolve.
                // Round 18 Area B P3-7: no early block here —
                // membership is verified below, then the
                // publish path heals the code (owner
                // regenerate / adopt the cloud code); the
                // post-publish check still blocks the share
                // if the code is invalid after all that.
                // Round 14 Area B P3-3: membership verify. The
                // snapshot may be stale — the sharer left, was
                // removed, deleted the group locally, has a
                // leave/delete/removal still owed, or the
                // account switched since the detail opened.
                // Sharing then hands a live join code to a
                // non-member's contacts. Verified at entry and
                // again after the publish, before the sheet.
                val actorUserId = userId.trim().ifBlank {
                    runCatching { Firebase.auth.currentUser?.uid }
                        .getOrNull().orEmpty()
                }
                fun shareMembershipValid(): Boolean =
                    inviteMembershipValid(appContext, group.id, actorUserId)
                // Round 23 Area B F1: publish from the
                // CURRENT local copy (never the detail
                // snapshot), and bind the share to the
                // verdict's code. A code that changed
                // under the publish is republished for its
                // own verdict; a verdict that still does
                // not cover the current code blocks.
                var publishAttempts = 0
                var currentGroup: GroupItem? = null
                var boundVerdict: InvitePublishVerdict? = null
                var outcome: ShareInviteOutcome? = null
                while (outcome == null) {
                    if (!shareMembershipValid()) {
                        return@async ShareInviteOutcome.BlockedNotMember
                    }
                    val attemptGroup = getGroupById(appContext, group.id)
                        ?: return@async ShareInviteOutcome.BlockedNotMember
                    // Owed from the first instant: a process death
                    // mid-publish still retries on refresh. A landed
                    // publish clears it (clearAllPendingInvitePublish).
                    markPendingInvitePublishSync(
                        appContext, group.id, pending = true,
                        userId = healedCreatorUserId(attemptGroup)
                    )
                    publishAttempts++
                    val verdict = runCatchingCancellable {
                        writeGroupInviteOutcome(appContext, attemptGroup)
                    }.getOrElse { err ->
                        Log.w(
                            LOG_TAG,
                            "Invite publish failed for ${group.id}", err
                        )
                        InvitePublishVerdict(
                            ShareInviteOutcome.Unpublished,
                            GroupLogic.normalizeInviteCode(
                                attemptGroup.inviteCode
                            )
                        )
                    }
                    // Round 15 P2-2: BlockedNotMember here means
                    // the publish transaction PROVED the sharer
                    // is no longer a cloud member, or the group
                    // is gone — the local membership recheck
                    // below cannot see either, so block now.
                    if (verdict.outcome ==
                        ShareInviteOutcome.BlockedCollision ||
                        verdict.outcome ==
                        ShareInviteOutcome.BlockedInvalidCode ||
                        verdict.outcome ==
                        ShareInviteOutcome.BlockedNotMember
                    ) {
                        return@async verdict.outcome
                    }
                    // Round 14 P3-3: no local copy = deleted/left
                    // during the publish — never fall back to the
                    // stale snapshot; membership re-verified too.
                    if (!shareMembershipValid()) {
                        return@async ShareInviteOutcome.BlockedNotMember
                    }
                    val current = getGroupById(appContext, group.id)
                        ?: return@async ShareInviteOutcome.BlockedNotMember
                    if (shareInvitePublishBoundStep(
                            current.inviteCode, verdict, publishAttempts
                        ) == InvitePublishBoundStep.RepublishCurrent
                    ) {
                        continue
                    }
                    val terminal = shareInviteBoundOutcome(
                        current.inviteCode, verdict
                    )
                    if (terminal != verdict.outcome) {
                        // Current code the verdict does not
                        // cover (mismatch with republishes
                        // spent, or invalid): block, never
                        // share it under the X verdict.
                        return@async terminal
                    }
                    currentGroup = current
                    boundVerdict = verdict
                    outcome = terminal
                }
                // The message carries the BOUND code (the
                // proven/attempted one), with the current
                // group's name — never a re-read code the
                // verdict did not cover. A collision
                // regeneration's fresh code arrives as the
                // bound code, so P3-14 still shares it.
                val shareGroup = currentGroup!!.copy(
                    inviteCode = boundVerdict!!.boundCode
                )
                var shareText = shareInviteTextForLaunch(
                    shareGroup, boundVerdict!!.boundCode
                )
                // Round 25 Area B P3: the launch is
                // re-judged on Main at each startActivity
                // (removal/switch/code rotation since the
                // publish verdict blocks), and a launch
                // that never happens returns LaunchFailed
                // instead of silently swallowing the
                // chooser failure under Published/
                // Unpublished.
                // Round 27 Area B F3: the NAME is re-judged
                // too — after each passing recheck the text
                // is rebuilt from the freshest local copy
                // (bound code forced), so a rename between
                // publish and launch shares the new name,
                // never the stale one. Synchronous on Main
                // between recheck and startActivity, the
                // same window the code recheck already
                // accepts. A missing fresh copy cannot pass
                // the membership recheck, so keeping the
                // previous text there is unreachable.
                val launchOutcome = withContext(Dispatchers.Main) {
                    fun launchRecheck(): ShareInviteOutcome? =
                        shareLaunchRecheckDecision(
                            membershipValid = shareMembershipValid(),
                            currentCode = getGroupById(
                                appContext, group.id
                            )?.inviteCode.orEmpty(),
                            boundCode = boundVerdict!!.boundCode
                        )
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText.first)
                        putExtra(Intent.EXTRA_SUBJECT, shareText.second)
                    }
                    fun refreshShareTextFromFreshState() {
                        val fresh = getGroupById(appContext, group.id)
                            ?: return
                        shareText = shareInviteTextForLaunch(
                            fresh, boundVerdict!!.boundCode
                        )
                        sendIntent.putExtra(
                            Intent.EXTRA_TEXT, shareText.first
                        )
                        sendIntent.putExtra(
                            Intent.EXTRA_SUBJECT, shareText.second
                        )
                    }
                    // P3-8: WhatsApp Business counts too —
                    // regular WhatsApp first when both exist.
                    val whatsappPackage = listOf(
                        "com.whatsapp", "com.whatsapp.w4b"
                    ).firstOrNull { pkg ->
                        runCatching {
                            appContext.packageManager.getPackageInfo(pkg, 0)
                            true
                        }.getOrDefault(false)
                    }
                    if (whatsappPackage != null) {
                        launchRecheck()?.let { return@withContext it }
                        refreshShareTextFromFreshState()
                        val waIntent = Intent(sendIntent).apply {
                            `package` = whatsappPackage
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        lastSharedInviteMessageForTest = shareText.first
                        val launchedWa = runCatching {
                            appContext.startActivity(waIntent)
                            true
                        }.getOrDefault(false)
                        if (launchedWa) {
                            return@withContext shareLaunchFinalOutcome(
                                outcome!!, launched = true
                            )
                        }
                    }
                    // Re-judge again before the chooser: a
                    // removal/switch during the WhatsApp
                    // attempt must not fall through to it.
                    launchRecheck()?.let { return@withContext it }
                    refreshShareTextFromFreshState()
                    lastSharedInviteMessageForTest = shareText.first
                    val launchedChooser = runCatching {
                        val chooser = Intent.createChooser(
                            sendIntent, "Invite via WhatsApp"
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appContext.startActivity(chooser)
                        true
                    }.getOrDefault(false)
                    shareLaunchFinalOutcome(outcome!!, launchedChooser)
                }
                launchOutcome
            } finally {
                _shareInviteBusyGroupIds.update { it - group.id }
            }
        }
        return withContext(NonCancellable) { share.await() }
    }

    private sealed interface InviteLookupOutcome {
        data class Found(val group: GroupItem) : InviteLookupOutcome
        data object NotFound : InviteLookupOutcome
        // P2-12: permanent = PERMISSION_DENIED — the same lookup/join
        // can never land, so a persisted invite clears instead of
        // retrying forever. Unavailable (offline / signed out / no
        // Firestore) is a transient Error, NEVER NotFound: NotFound
        // reads as "invalid code" and destroyed pending invites.
        data class Error(val message: String, val permanent: Boolean = false) : InviteLookupOutcome
    }

    private sealed interface CloudJoinOutcome {
        data class Success(val group: GroupItem) : CloudJoinOutcome
        data object GroupNotFound : CloudJoinOutcome
        data class Error(val message: String, val permanent: Boolean = false) : CloudJoinOutcome
    }

    private fun firestoreOrNull(context: Context): FirebaseFirestore? {
        return runCatching {
            val dbId = context.applicationContext.getString(R.string.firestore_database_id)
            FirebaseFirestore.getInstance(dbId)
        }.getOrNull()
    }

    /**
     * Round 6 Area B P2 (invite malformed): the groupId in a
     * group_invites doc, or null when missing / not a string /
     * not a valid doc id. The old getString() threw on a
     * non-string value (transient Error forever, pending
     * invite never cleared) and a malformed id made
     * document(groupId) throw the same way.
     */
    internal fun inviteGroupIdFromDoc(data: Map<String, Any?>?): String? {
        val groupId = boundedTrimmedOrNull(
            data?.get("groupId") as? String, MAX_PADDED_ID_CHARS
        ).orEmpty()
        // Round 16 P2-2: the one canonical id shape (the
        // old isLetterOrDigit check admitted unicode
        // letters the rules' isValidId rejects).
        if (!isValidFirestoreId(groupId)) return null
        return groupId
    }

    private suspend fun fetchGroupByCodeFromFirestore(
        context: Context,
        inviteCode: String,
        // Round 12 Area B P2-3: when the lookup serves a
        // join for a specific account, a different signed-in
        // account is a TRANSIENT error — never NotFound /
        // permanent, which would kill that account's
        // pending invite. Round 27 Area B F1: signed-out
        // is the same TRANSIENT (strict fence) — a denial
        // gathered with no session says nothing about
        // this account's invite.
        expectedUserId: String? = null
    ): InviteLookupOutcome {
        val unavailable = InviteLookupOutcome.Error(
            "Couldn't check invite code right now. Check internet and try again."
        )
        if (expectedUserId != null &&
            !actorStillSignedIn(expectedUserId)
        ) {
            return unavailable
        }
        val db = firestoreOrNull(context) ?: return unavailable
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return unavailable
        if (authUser.uid.isBlank()) return unavailable

        // P2-3: cancellation propagates — a cancelled lookup
        // must not soft-fail into the caller's local-join
        // fallback / ledger clear.
        val outcome = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                // Groups sync (30 Nov 2026): resolve the code through the
                // group_invites lookup — never a groups query (the groups
                // list rule is member-only, so whereEqualTo("inviteCode")
                // is denied by design). Then read the group doc by id.
                val code = GroupLogic.normalizeInviteCode(inviteCode)
                // Round 13 P3: malformed code never reaches
                // document() (a '/' would address a subpath).
                if (!InviteLink.isValidInviteCode(code)) {
                    return@withTimeoutOrNull InviteLookupOutcome.NotFound
                }
                val inviteSnap = db.collection("group_invites").document(code).get().await()
                // Round 5 Area B P2: a cache HIT is unproven too.
                // The invite may have been deleted/repointed and
                // the group deleted or the user removed since
                // caching; treating it as cloud Found cleared
                // pending joins/removals and returned a false
                // "already a member" success. Transient Error —
                // the caller's restricted local fallback covers
                // offline re-entry, and a persisted invite is
                // preserved for the next attempt.
                if (inviteSnap.metadata.isFromCache) {
                    return@withTimeoutOrNull InviteLookupOutcome.Error(
                        "Couldn't check invite code right now. Check internet and try again."
                    )
                }
                // Server-confirmed here (cache returned above):
                // a missing doc is NotFound, and a MALFORMED
                // doc (no valid groupId) is definitively not a
                // usable invite either — NotFound clears a
                // persisted invite instead of retrying forever.
                val groupId = inviteGroupIdFromDoc(inviteSnap.data)
                    ?: return@withTimeoutOrNull InviteLookupOutcome.NotFound
                val doc = db.collection("groups").document(groupId).get().await()
                if (doc.metadata.isFromCache) {
                    return@withTimeoutOrNull InviteLookupOutcome.Error(
                        "Couldn't check invite code right now. Check internet and try again."
                    )
                }
                if (!doc.exists()) {
                    return@withTimeoutOrNull InviteLookupOutcome.NotFound
                }
                val parsed = parseFirestoreGroupDoc(doc.id, doc.data)
                    // Unparseable != not found: never call a real code
                    // invalid because its doc could not be read.
                    ?: return@withTimeoutOrNull InviteLookupOutcome.Error(
                        "Couldn't check invite code right now. Check internet and try again."
                    )
                // P3 invite collision: the invite doc must point at a
                // group whose OWN inviteCode is this code. A stale /
                // collided invite doc pointing elsewhere must never
                // join the user into the wrong group. (Both reads
                // are server-confirmed here, so NotFound is
                // definitive, never a cache artifact.)
                if (GroupLogic.normalizeInviteCode(parsed.inviteCode) != code) {
                    Log.w(LOG_TAG, "Invite $code points at group ${parsed.id} with a different code — ignoring")
                    return@withTimeoutOrNull InviteLookupOutcome.NotFound
                }
                InviteLookupOutcome.Found(parsed)
            }
        }

        if (outcome.isSuccess) {
            return outcome.getOrNull()
                ?: InviteLookupOutcome.Error("Couldn't check invite code right now. Check internet and try again.")
        }

        val error = outcome.exceptionOrNull()
        Log.w(LOG_TAG, "Invite code lookup failed for $inviteCode", error)
        // P2-3: permanent only when genuine — an account
        // switch during the lookup makes any denial
        // transient for the account the invite belongs to.
        // Round 27 Area B F1: a sign-out during the lookup
        // is transient too (authUidMismatch passed
        // signed-out, so the rules' PERMISSION_DENIED for
        // a session-less read classified PERMANENT).
        if (expectedUserId != null &&
            !actorStillSignedIn(expectedUserId)
        ) {
            return unavailable
        }
        val fsCode = (error as? FirebaseFirestoreException)?.code
        return when (fsCode) {
            FirebaseFirestoreException.Code.NOT_FOUND -> InviteLookupOutcome.NotFound
            FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                InviteLookupOutcome.Error("This invite code cannot be used.", permanent = true)
            else -> InviteLookupOutcome.Error("Couldn't check invite code right now. Check internet and try again.")
        }
    }

    private suspend fun joinMemberInFirestoreTransaction(
        context: Context,
        groupId: String,
        member: GroupMemberProgress,
        nowMillis: Long
    ): CloudJoinOutcome? {
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid.isBlank()) return null
        // Round 12 Area B P2-3: the join tx writes
        // member.userId's row — only that account may run
        // it. "Some user signed in" let account B's session
        // attempt A's join, collect a PERMISSION_DENIED,
        // and classify it PERMANENT, killing A's pending
        // invite. Mismatch is a transient Error (not null:
        // null falls through to the local-join fallback and
        // its ledger clear).
        if (authUser.uid != member.userId) {
            return CloudJoinOutcome.Error(
                "Couldn't join group right now. Check internet and try again.",
                permanent = false
            )
        }
        if (!isValidFirestoreId(groupId)) {
            return CloudJoinOutcome.Error(
                "Couldn't join group right now. Check internet and try again.",
                permanent = false
            )
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        // P2-3: cancellation propagates (see lookup).
        val result = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    if (!snap.exists()) {
                        return@runTransaction CloudJoinOutcome.GroupNotFound
                    }
                    val base = parseFirestoreGroupDoc(snap.id, snap.data)
                        ?: return@runTransaction CloudJoinOutcome.Error(
                            "Couldn't join group right now. Check internet and try again."
                        )
                    // Adversarial trace fix (15 Dec 2026): already a
                    // member in the cloud base — succeed WITHOUT
                    // writing. The old filterNot+plus rewrite was
                    // denied by the rules (self-join requires a
                    // non-member), so a pending-join retry for a join
                    // that had actually landed failed forever.
                    if (base.members.any { it.userId == member.userId }) {
                        return@runTransaction CloudJoinOutcome.Success(base)
                    }
                    // Round 20 Area B P1: a removed member
                    // cannot rejoin raw with the group id /
                    // old code — an owner must clear the
                    // revocation list first (rules deny the
                    // self-join arm and the group get too).
                    if (member.userId in base.removedUserIds) {
                        return@runTransaction CloudJoinOutcome.Error(
                            "You were removed from this group. Ask an owner to allow you to rejoin.",
                            permanent = true
                        )
                    }
                    // Round 32 Area B F1: the pending-join
                    // retry hands this transaction the
                    // LOCAL row verbatim — a future-clock
                    // joinedAt/updatedAt denied the join
                    // until real time caught up (and the
                    // denial classified permanent below).
                    // Re-stamp beyond-window stamps to the
                    // retry now; the group stamp clamps
                    // the same way. Rules judge stamps
                    // against server time only, so the
                    // backwards re-stamp lands.
                    val joinMember = restampedFutureMember(
                        member, nowMillis
                    )
                    val updatedMembers = base.members.plus(joinMember)
                    val updated = base.copy(
                        // P1-4: tx writes the healed owner/creator
                        // list (departed owners dropped).
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        members = updatedMembers,
                        serverTotalCount = updatedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
                        updatedAtMillis = clampStampToRulesWindow(
                            maxOf(base.updatedAtMillis, nowMillis),
                            nowMillis
                        )
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    CloudJoinOutcome.Success(updated)
                }.await()
            }
        }
        return result.fold(
            onSuccess = { outcome ->
                outcome ?: CloudJoinOutcome.Error("Couldn't join group right now. Check internet and try again.")
            },
            onFailure = { err ->
                Log.w(LOG_TAG, "Group $groupId join transaction failed", err)
                // P2-3: permanent only when genuine — still
                // signed in as the joining member. A switch
                // mid-tx makes the denial transient.
                // Round 27 Area B F1: a sign-out mid-tx is
                // transient too — permanent requires the
                // joining member STILL signed in (strict).
                // Round 32 Area B F1: a future-stamp denial
                // is transient/re-stampable, never
                // permanent — the original (pre-re-stamp)
                // row's beyond-window stamps prove the
                // clock, not the invite, may be at fault,
                // so the pending join stays owed.
                val permanent = joinDenialIsPermanent(
                    member = member,
                    nowMillis = nowMillis,
                    permissionDenied =
                        (err as? FirebaseFirestoreException)?.code ==
                            FirebaseFirestoreException.Code.PERMISSION_DENIED,
                    stillSignedIn = actorStillSignedIn(member.userId)
                )
                CloudJoinOutcome.Error(
                    if (permanent) "This invite code cannot be used."
                    else "Couldn't join group right now. Check internet and try again.",
                    permanent = permanent
                )
            }
        )
    }

    // Groups sync (30 Nov 2026): the invite-code lookup collection.
    // A code resolves to a group id WITHOUT listing groups (the groups
    // list rule is member-only, so a whereEqualTo("inviteCode") query can
    // never work). The code IS the capability — anyone holding it may
    // resolve it, exactly like the Durood invite codes.
    //
    // P2-5: publication is pending-tracked. A failed publish marks
    // KEY_PENDING_INVITE_PUBLISH_IDS (keyed by the creator, the only
    // account the rules let create the doc) and refresh retries it;
    // Share publishes first. Before this, a create whose invite
    // write failed shared a dead link forever.
    private suspend fun writeGroupInviteBestEffort(
        context: Context,
        group: GroupItem,
        collisionAttempts: Int = 0
    ): Boolean =
        writeGroupInviteOutcome(context, group, collisionAttempts)
            .outcome == ShareInviteOutcome.Published

    // Round 9 Area B Share P2: the outcome form — a known
    // collision (including a regeneration that failed or may
    // have committed a fresh code this phone has not adopted)
    // is BlockedCollision, never a shareable false.
    private suspend fun writeGroupInviteOutcome(
        context: Context,
        group: GroupItem,
        collisionAttempts: Int = 0,
        // Round 16 Area B P2-3: one creator-heal + republish
        // per call, never a loop.
        creatorHealAttempted: Boolean = false
    ): InvitePublishVerdict {
        // Round 23 Area B F1: every verdict carries the
        // code it proved/attempted (boundCode) — callers
        // must never hand out a different current code
        // under this verdict.
        if (!GROUPS_CLOUD_SYNC_ENABLED) {
            return InvitePublishVerdict(
                ShareInviteOutcome.Unpublished,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        // Round 8 Share S4: every early return below still
        // MARKS the publish pending (keyed to the creator).
        // The old bare `return false` shared a dead link with
        // no retry owed: Firestore init failure, an expired
        // session at share time, or a malformed local code
        // (healed by a later refresh merge) never re-published
        // until someone happened to share again.
        val db = firestoreOrNull(context) ?: run {
            markPendingInvitePublishSync(
                context, group.id, pending = true,
                userId = healedCreatorUserId(group)
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.Unpublished,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull()
        if (authUser == null || authUser.uid.isBlank()) {
            markPendingInvitePublishSync(
                context, group.id, pending = true,
                userId = healedCreatorUserId(group)
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.Unpublished,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        val code = GroupLogic.normalizeInviteCode(group.inviteCode)
        if (!isValidFirestoreId(group.id)) {
            markPendingInvitePublishSync(
                context, group.id, pending = true,
                userId = healedCreatorUserId(group)
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.BlockedInvalidCode, code
            )
        }
        if (!InviteLink.isValidInviteCode(code)) {
            // Round 18 Area B P3-7: a legacy 4..10-char code
            // (local decode / backup restore) used to sit in
            // BlockedInvalidCode pending forever — cloud and
            // rules require exactly 6. Heal it instead:
            // adopt the cloud code, owner-regenerate a
            // legacy cloud code, or owner-mint locally for a
            // not-yet-created group. A non-owner never mints
            // (no squatting); their publish stays pending
            // for an owner. Exactly-6 or no share still
            // holds — the heal only returns shareable
            // outcomes with a valid code in the registry.
            return healLegacyInviteCode(
                context, group, authUser.uid, collisionAttempts
            )
        }
        // Round 13 Area B P2/P3: publish is ONE transaction.
        // The old get()-then-set() raced another group's
        // publish of the same code (both saw missing, one
        // overwrote / collided blindly) and judged cache
        // states. The transaction read is server-backed and
        // the actor is rechecked on every retry.
        val actorUserId = authUser.uid
        val docRef = db.collection("group_invites").document(code)
        val groupRef = db.collection("groups").document(group.id)
        // Round 14 P3-3: the CLOUD creator, captured in the
        // transaction — pending marks key to them, not to a
        // stale local creatorUserId.
        val cloudCreatorId =
            java.util.concurrent.atomic.AtomicReference<String?>(null)
        // Round 16 P2-3: cloud snapshot when the stored
        // creator is departed/blank and must heal before
        // the invite can publish (rules: invite create /
        // heal-update require the GROUP doc's creator to
        // be the actor).
        val creatorHealSnapshot =
            java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        // Round 17 Area B P3-6: proven cloud owners,
        // captured for the collision-regenerate decision
        // (owner arm below).
        val cloudOwnerIds =
            java.util.concurrent.atomic.AtomicReference<List<String>>(
                emptyList()
            )
        val result = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    cloudCreatorId.set(null)
                    creatorHealSnapshot.set(null)
                    cloudOwnerIds.set(emptyList())
                    if (!actorStillSignedIn(actorUserId)) {
                        return@runTransaction InvitePublishResult.Unproven
                    }
                    // Round 14 Area B P3-3: verify the GROUP
                    // doc in the same transaction. Publishing
                    // from a stale local copy resurrected an
                    // invite for a deleted group, published a
                    // superseded code after a regeneration, or
                    // healed creator rights for an actor who
                    // had already left. Missing/unparseable =
                    // Unproven (pending create may still land;
                    // never publish pointing at nothing);
                    // cloud code != this code = Collision (the
                    // regeneration path adopts the cloud code);
                    // actor not a cloud member = NotMember
                    // (Round 15 P2-2: proven removal blocks the
                    // share — the old NotCreator conflated it
                    // with a non-creator member and shared).
                    val groupSnap = tx.get(groupRef)
                    if (!groupSnap.exists()) {
                        return@runTransaction invitePublishMissingGroupResult(
                                hasPendingForGroup(
                                    readStringSet(
                                        context,
                                        KEY_PENDING_CREATE_SYNC_IDS
                                    ),
                                    group.id
                                )
                            )
                    }
                    val cloudGroup = parseFirestoreGroupDoc(
                        groupSnap.id, groupSnap.data
                    ) ?: return@runTransaction InvitePublishResult.Unproven
                    // Round 16 Area B P2-3: the EFFECTIVE
                    // creator — the stored creator while
                    // they are a member, else the earliest
                    // member (the rules' creator-heal
                    // formula; earliest owner heals via
                    // the same write). Keying the pending
                    // publish / backoff to a departed or
                    // blank stored creator stranded it:
                    // nobody's refresh owned the entry and
                    // the rules deny that account forever.
                    val effectiveCreatorId =
                        healedCreatorUserId(cloudGroup)
                    cloudCreatorId.set(effectiveCreatorId)
                    cloudOwnerIds.set(cloudGroup.effectiveOwnerUserIds())
                    if (cloudGroup.members.none {
                            it.userId == actorUserId
                        }
                    ) {
                        return@runTransaction InvitePublishResult.NotMember
                    }
                    // Round 19 Area B P2-3: the RAW stored
                    // code must be exactly this code. A
                    // normalize-valid stored code (abc234 /
                    // ABC-234) parses to ABC234 and passed
                    // the old normalized comparison, then
                    // invite create denied on the rules'
                    // exact equality forever. Collision
                    // routes an owner to regeneration and
                    // blocks a non-owner's share — the dead
                    // code is never shareable.
                    if ((groupSnap.data?.get("inviteCode")
                            as? String) != code
                    ) {
                        return@runTransaction InvitePublishResult.Collision
                    }
                    if (cloudGroup.creatorUserId != effectiveCreatorId) {
                        // Stored creator departed/blank: heal
                        // the group doc FIRST (separate
                        // transaction — the invite rules read
                        // the pre-transaction group creator,
                        // so healing and publishing in one
                        // transaction would still deny), then
                        // republish as the healed creator.
                        creatorHealSnapshot.set(cloudGroup)
                        return@runTransaction InvitePublishResult.CreatorHealNeeded
                    }
                    val existing = tx.get(docRef)
                    val existingGroupId =
                        inviteGroupIdFromDoc(existing.data).orEmpty()
                    when {
                        existing.exists() && existingGroupId.isBlank() ->
                            // Malformed invite doc squatting this
                            // code: it can never resolve — treat
                            // as collision so the creator mints a
                            // fresh code.
                            InvitePublishResult.Collision
                        existing.exists() &&
                            existingGroupId != group.id -> {
                            Log.w(LOG_TAG, "Invite $code already belongs to group $existingGroupId — not overwriting for ${group.id}")
                            InvitePublishResult.Collision
                        }
                        existing.exists() -> {
                            if ((existing.data?.get("creatorUserId")
                                    as? String) != effectiveCreatorId &&
                                (actorUserId == effectiveCreatorId ||
                                    actorUserId in
                                    cloudGroup.effectiveOwnerUserIds())
                            ) {
                                // P3-18 + Round 17 P3-6: creator
                                // transfer / demotion / a corrupt
                                // (blank, non-string, malformed)
                                // recorded creator left stale
                                // delete rights — heal inside the
                                // same transaction. The creator OR
                                // any effective owner may heal
                                // (rules owner arm); the old
                                // creator-only arm stranded the
                                // heal when only an owner used
                                // this phone, or the creator had
                                // been demoted from ownership.
                                tx.set(
                                    docRef,
                                    mapOf(
                                        "groupId" to group.id,
                                        "creatorUserId" to
                                            effectiveCreatorId
                                    ),
                                    com.google.firebase.firestore
                                        .SetOptions.merge()
                                )
                            }
                            InvitePublishResult.Published
                        }
                        actorUserId != effectiveCreatorId &&
                            actorUserId !in
                            cloudGroup.effectiveOwnerUserIds() ->
                            // Neither creator nor owner: the
                            // pending flag is keyed to the
                            // creator so their next refresh
                            // publishes it. The actor IS a
                            // member (checked above), so the
                            // share itself may proceed.
                            InvitePublishResult.NotCreatorMember
                        else -> {
                            // Creator or owner (P3-6 owner
                            // arm); the recorded creator is
                            // always the EFFECTIVE creator,
                            // never the publishing owner.
                            tx.set(
                                docRef,
                                mapOf(
                                    "groupId" to group.id,
                                    "creatorUserId" to
                                        effectiveCreatorId
                                )
                            )
                            InvitePublishResult.Published
                        }
                    }
                }.await()
            }
        }
        // Round 21 Area B F1: a PERMISSION_DENIED publish
        // transaction may be the group get denying a
        // REMOVED actor (the tx reads the group first) —
        // proven removal blocks the share instead of the
        // old Unpublished warn-and-share of the old code.
        // A denial with the get still readable (invite-doc
        // write rules) stays Unpublished.
        val publishDenialProvenRemoved =
            (result.exceptionOrNull()
                as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                provenRemovedFromGroup(context, group.id, actorUserId)
        return result.fold(
            onSuccess = { publish ->
                when (publish) {
                    InvitePublishResult.Published -> {
                        // Round 8 B2: clear EVERY creator's
                        // entry (+ backoff), not just the
                        // current creator's.
                        clearAllPendingInvitePublish(context, group.id)
                        InvitePublishVerdict(
                            ShareInviteOutcome.Published, code
                        )
                    }
                    InvitePublishResult.Collision -> {
                        // Round 3 Area B P3-14: the code belongs to
                        // another group — mint a FRESH code instead
                        // of clearing pending and sharing a dead /
                        // wrong-group link forever. Only the creator
                        // can do this (invite create + owner-arm code
                        // change); anyone else leaves it pending for
                        // the creator's next refresh.
                        val authUid = runCatching { Firebase.auth.currentUser?.uid }
                            .getOrNull().orEmpty()
                        val provenCreator = cloudCreatorId.get()
                            ?: healedCreatorUserId(group)
                        val provenOwners = cloudOwnerIds.get()
                            .ifEmpty { group.effectiveOwnerUserIds() }
                        // Round 17 Area B P3-6: regeneration
                        // needs BOTH arms — the code change is
                        // owner-only (group doc) and the fresh
                        // invite create was creator-only. A
                        // demoted creator could not change the
                        // code; an owner could not publish the
                        // fresh invite; each left the publish
                        // pending for the other forever. Now an
                        // owner regenerates + publishes (rules
                        // owner arm), and a creator who is
                        // still an owner does both as before.
                        // A demoted (non-owner) creator alone
                        // cannot regenerate: the obligation
                        // keys to the earliest owner, who can.
                        if (collisionAttempts < 3 &&
                            authUid in provenOwners) {
                            regenerateInviteCodeAfterCollision(
                                context, group, collisionAttempts,
                                creatorUserId = provenCreator
                            )
                        } else {
                            markPendingInvitePublishForCreator(
                                context, group.id,
                                provenOwners.firstOrNull()
                                    ?: provenCreator
                            )
                            // Known collision, no fresh code:
                            // the local code is another
                            // group's — never share it.
                            InvitePublishVerdict(
                                ShareInviteOutcome.BlockedCollision,
                                code
                            )
                        }
                    }
                    InvitePublishResult.NotCreatorMember,
                    InvitePublishResult.NotMember,
                    InvitePublishResult.Unproven -> {
                        // Round 15 P2-3: keyed to the proven
                        // cloud creator when the transaction
                        // read one (superseded owners cleared);
                        // Unproven without a cloud read keeps
                        // the local creator key and clears
                        // nothing it cannot prove superseded.
                        val provenCreator = cloudCreatorId.get()
                        if (provenCreator != null) {
                            markPendingInvitePublishForCreator(
                                context, group.id, provenCreator
                            )
                        } else {
                            markPendingInvitePublishSync(
                                context, group.id, pending = true,
                                userId = healedCreatorUserId(group)
                            )
                        }
                        InvitePublishVerdict(
                            shareOutcomeForInvitePublishResult(publish),
                            code
                        )
                    }
                    InvitePublishResult.CreatorHealNeeded -> {
                        // Owed by the healed creator (superseded
                        // departed/blank entries cleared), then
                        // heal + republish once. A denied heal
                        // backs off under the SAME key the
                        // refresh retry checks
                        // (invite|group|effectiveCreator), so a
                        // permanent denial cannot spin every
                        // refresh; a transient heal failure
                        // keeps the pending entry owed.
                        val effectiveCreator = cloudCreatorId.get()
                            ?: healedCreatorUserId(group)
                        markPendingInvitePublishForCreator(
                            context, group.id, effectiveCreator
                        )
                        val snapshot = creatorHealSnapshot.get()
                        if (creatorHealAttempted || snapshot == null) {
                            InvitePublishVerdict(
                                ShareInviteOutcome.Unpublished, code
                            )
                        } else {
                            when (healGroupCreatorInFirestore(
                                context, snapshot, actorUserId
                            )) {
                                CreatorHealOutcome.Landed ->
                                    writeGroupInviteOutcome(
                                        context,
                                        group.copy(
                                            creatorUserId = effectiveCreator
                                        ),
                                        collisionAttempts,
                                        creatorHealAttempted = true
                                    )
                                CreatorHealOutcome.Denied -> {
                                    recordPendingOpDenied(
                                        context,
                                        "invite|${group.id}|$effectiveCreator"
                                    )
                                    InvitePublishVerdict(
                                        ShareInviteOutcome.Unpublished,
                                        code
                                    )
                                }
                                CreatorHealOutcome.Failed ->
                                    InvitePublishVerdict(
                                        ShareInviteOutcome.Unpublished,
                                        code
                                    )
                            }
                        }
                    }
                    InvitePublishResult.GroupGone -> {
                        // Proven deleted: the publish is moot
                        // for every creator, and the share is
                        // blocked (P2-2).
                        clearAllPendingInvitePublish(context, group.id)
                        InvitePublishVerdict(
                            ShareInviteOutcome.BlockedNotMember, code
                        )
                    }
                    null -> {
                        // Timeout: unknown whether it landed.
                        val provenCreator = cloudCreatorId.get()
                        if (provenCreator != null) {
                            markPendingInvitePublishForCreator(
                                context, group.id, provenCreator
                            )
                        } else {
                            markPendingInvitePublishSync(
                                context, group.id, pending = true,
                                userId = healedCreatorUserId(group)
                            )
                        }
                        InvitePublishVerdict(
                            ShareInviteOutcome.Unpublished, code
                        )
                    }
                }
            },
            onFailure = { err ->
                Log.i(LOG_TAG, "Group ${group.id} invite lookup deferred (${err.message})")
                val provenCreator = cloudCreatorId.get()
                if (provenCreator != null) {
                    markPendingInvitePublishForCreator(
                        context, group.id, provenCreator
                    )
                } else {
                    markPendingInvitePublishSync(
                        context, group.id, pending = true,
                        userId = healedCreatorUserId(group)
                    )
                }
                if ((err as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED
                ) {
                    recordPendingOpDenied(context, "invite|${group.id}|${cloudCreatorId.get() ?: healedCreatorUserId(group)}")
                }
                InvitePublishVerdict(
                    shareOutcomeForPublishDenial(
                        publishDenialProvenRemoved
                    ),
                    code
                )
            }
        )
    }

    /**
     * P3-14: fresh invite code after a collision. The new code is
     * checked against the local registry AND the cloud lookup
     * (cache-miss is an Error now, never a false NotFound, P2-8),
     * written to the group doc on the owner arm, mirrored into the
     * local registry, then published. Any failure leaves the
     * publish pending for the refresh retry and reports
     * BlockedCollision: until a fresh code is adopted locally,
     * the local code is the colliding one (or a committed
     * fresh code this phone has not seen — the timeout arm),
     * so it must never be shared.
     */
    private suspend fun regenerateInviteCodeAfterCollision(
        context: Context,
        group: GroupItem,
        collisionAttempts: Int,
        // Round 15 P2-3: the PROVEN cloud creator. The local
        // copy's creatorUserId can be a superseded creator
        // after a transfer; keying the owed publish to them
        // stranded it (their refresh filters it out / the
        // rules deny their create).
        creatorUserId: String = group.creatorUserId
    ): InvitePublishVerdict {
        val freshCode = freshCheckedInviteCode(context) ?: run {
            markPendingInvitePublishForCreator(
                context, group.id, creatorUserId
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.BlockedCollision,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        val updated = updateGroupInviteCodeInFirestore(
            context, group.id, group.inviteCode, freshCode
        ) ?: run {
            markPendingInvitePublishForCreator(
                context, group.id, creatorUserId
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.BlockedCollision,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        mirrorInviteCodeLocally(
            context, group.id, updated.inviteCode, updated.updatedAtMillis
        )
        val localNow = getGroupById(context, group.id) ?: updated
        return writeGroupInviteOutcome(context, localNow, collisionAttempts + 1)
    }

    /**
     * A fresh invite code checked against the local
     * registry AND the cloud lookup (NotFound only — an
     * Error is never a free code, P2-8). Null when no
     * checked code could be minted; the caller marks the
     * publish pending and blocks. Shared by the collision
     * regeneration and the Round 18 legacy-code heal, so
     * a healed code can never squat another group's code.
     */
    private suspend fun freshCheckedInviteCode(context: Context): String? {
        val existingCodes = readAllGroups(context).values
            .map { GroupLogic.normalizeInviteCode(it.inviteCode) }.toSet()
        var freshCode = GroupLogic.generateInviteCode()
        var attempts = 0
        while (attempts < 10) {
            attempts++
            while (freshCode in existingCodes) {
                freshCode = GroupLogic.generateInviteCode()
            }
            when (fetchGroupByCodeFromFirestore(context, freshCode)) {
                InviteLookupOutcome.NotFound -> return freshCode
                is InviteLookupOutcome.Found ->
                    freshCode = GroupLogic.generateInviteCode()
                is InviteLookupOutcome.Error -> return null
            }
        }
        return null
    }

    /**
     * Mirror an adopted/minted invite code into the local
     * registry when present (preserve the local member
     * rows — only the code changes), stamped so a stale
     * snapshot cannot revert it.
     */
    /**
     * Round 19 Area B P3-1: a mirrored code's stamp is
     * bounded to now+5min like every parse stamp. The
     * adopt path fed the raw cloud updatedAtMillis in
     * unbounded — a future stamp poisoned the local
     * group's version (merge "newer" forever, field
     * stamps in the future) from one tampered doc.
     */
    internal fun boundedMirrorStampMillis(
        localUpdatedAtMillis: Long,
        stampAtLeastMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Long = maxOf(localUpdatedAtMillis, stampAtLeastMillis)
        .coerceIn(0L, nowMillis + 5 * 60_000L)

    private fun mirrorInviteCodeLocally(
        context: Context,
        groupId: String,
        inviteCode: String,
        stampAtLeastMillis: Long
    ) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId]
            if (local != null) {
                val stamp = boundedMirrorStampMillis(
                    local.updatedAtMillis, stampAtLeastMillis
                )
                all[groupId] = local.copy(
                    inviteCode = inviteCode,
                    updatedAtMillis = stamp
                ).withFieldStamps(stamp, GroupFieldStamps.INVITE_CODE)
                writeAllGroups(context, all)
            }
        }
    }

    /** Round 18 Area B P3-7: legacy-code heal verdict (pure). */
    internal enum class LegacyInviteCodeHealDecision {
        NotNeeded, AdoptCloudCode, RegenerateCloudCode,
        MintLocalCode, BlockedNonOwner, BlockedCloudMissing
    }

    /**
     * P3-7: what may heal a legacy (not exactly-6) local
     * invite code. Adopting the cloud doc's code is plain
     * sync truth ONLY for a proven CLOUD member (Round 19
     * P2-2: the old local-membership check let a removed
     * member — stale local copy, code since regenerated —
     * mirror the new code locally before the publish
     * transaction proved NotMember) and only when the
     * stored code is EXACTLY ^[A-Z0-9]{6}$ (Round 19
     * P2-3: abc234/ABC-234 normalize valid but publish
     * exact-equality denies forever, so the owner
     * regenerates and a non-owner never adopts the dead
     * code as shareable); regenerating a
     * legacy CLOUD code needs cloud ownership; minting a
     * local code for a group with no cloud doc needs local
     * ownership AND a create still owed (or the sole
     * creator/member, who owes one — the restore rule).
     * A multi-member group proven missing from the cloud
     * with no create owed is never minted for: that is the
     * deleted-elsewhere shape, and minting + recreating
     * would resurrect it. A non-owner never mints or
     * regenerates — no squatting on a code.
     */
    internal fun legacyInviteCodeHealDecision(
        localCodeValid: Boolean,
        actorIsCloudMember: Boolean,
        actorIsLocalOwner: Boolean,
        cloudExists: Boolean,
        cloudCodeValid: Boolean,
        actorIsCloudOwner: Boolean,
        hasPendingCreate: Boolean,
        soleCreatorMember: Boolean
    ): LegacyInviteCodeHealDecision = when {
        localCodeValid -> LegacyInviteCodeHealDecision.NotNeeded
        cloudExists && cloudCodeValid ->
            if (actorIsCloudMember) {
                LegacyInviteCodeHealDecision.AdoptCloudCode
            } else {
                LegacyInviteCodeHealDecision.BlockedNonOwner
            }
        cloudExists ->
            if (actorIsCloudOwner) {
                LegacyInviteCodeHealDecision.RegenerateCloudCode
            } else {
                LegacyInviteCodeHealDecision.BlockedNonOwner
            }
        actorIsLocalOwner && (hasPendingCreate || soleCreatorMember) ->
            LegacyInviteCodeHealDecision.MintLocalCode
        actorIsLocalOwner ->
            LegacyInviteCodeHealDecision.BlockedCloudMissing
        else -> LegacyInviteCodeHealDecision.BlockedNonOwner
    }

    /** memberIds from a raw cloud doc (legacy code = unparseable). */
    internal fun rawGroupMemberIds(data: Map<String, Any?>?): List<String> =
        // Round 42 Area B N1: examined-bounded
        // distinct-valid scan, length before trim —
        // the whole raw list was mapped/trimmed.
        distinctValidIdsFromRaw(
            data?.get("memberIds") as? List<*>, cap = 10_000
        )

    /**
     * Effective owners from a raw cloud doc — the rules'
     * isEffectiveGroupOwner formula: stored owners who are
     * still members, else the earliest member alone.
     */
    internal fun rawGroupEffectiveOwnerIds(
        data: Map<String, Any?>?
    ): List<String> {
        val memberIds = rawGroupMemberIds(data)
        val memberIdSet = memberIds.toSet()
        val stored = distinctValidIdsFromRaw(
            data?.get("ownerUserIds") as? List<*>,
            cap = MAX_GROUP_OWNERS,
            includeOnly = memberIdSet
        )
        return stored
            .ifEmpty { listOfNotNull(memberIds.firstOrNull()) }
    }

    /** Healed creator from a raw cloud doc (rules formula). */
    internal fun rawGroupHealedCreatorId(
        data: Map<String, Any?>?
    ): String {
        val memberIds = rawGroupMemberIds(data)
        val stored = boundedTrimmedOrNull(
            data?.get("creatorUserId") as? String,
            MAX_PADDED_ID_CHARS
        )?.takeIf { isValidFirestoreId(it) }.orEmpty()
        return stored.takeIf { it in memberIds }
            ?: memberIds.firstOrNull()
            ?: stored
    }

    /**
     * Round 18 Area B P3-7: heal a legacy invite code on
     * the publish path (see legacyInviteCodeHealDecision).
     * The cloud state is server-read first — minting over
     * an existing cloud code, or for a deleted group,
     * would squat/resurrect. Blocked outcomes keep the
     * publish pending keyed to an owner who can heal it;
     * shareable outcomes carry a valid code in the local
     * registry (the share post-check verifies).
     */
    private suspend fun healLegacyInviteCode(
        context: Context,
        group: GroupItem,
        actorUserId: String,
        collisionAttempts: Int
    ): InvitePublishVerdict {
        fun blocked(
            pendingKey: String = healedCreatorUserId(group)
        ): InvitePublishVerdict {
            markPendingInvitePublishForCreator(
                context, group.id, pendingKey
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.BlockedInvalidCode,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        if (collisionAttempts >= 3 ||
            deletionBlocked(context, actorUserId) ||
            !actorStillSignedIn(actorUserId)
        ) {
            return blocked()
        }
        val db = firestoreOrNull(context) ?: return blocked()
        val snapResult = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(group.id)
                    .get(Source.SERVER).await()
            }
        }
        // Round 21 F1: get-denial here proves removal —
        // block, never Unpublished-share the legacy code.
        if (groupGetDenialProvesRemoved(
                permissionDenied =
                    (snapResult.exceptionOrNull()
                        as? FirebaseFirestoreException)?.code ==
                        FirebaseFirestoreException.Code
                            .PERMISSION_DENIED,
                actorSignedIn = actorStillSignedIn(actorUserId),
                validGroupId = isValidFirestoreId(group.id)
            )
        ) {
            return InvitePublishVerdict(
                ShareInviteOutcome.BlockedNotMember,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        val snap = snapResult.getOrNull() ?: run {
            // Cloud state unknown (offline / timeout): keep
            // the publish owed and retry — never mint blind.
            markPendingInvitePublishSync(
                context, group.id, pending = true,
                userId = healedCreatorUserId(group)
            )
            return InvitePublishVerdict(
                ShareInviteOutcome.Unpublished,
                GroupLogic.normalizeInviteCode(group.inviteCode)
            )
        }
        if (!actorStillSignedIn(actorUserId)) return blocked()
        val cloudData = if (snap.exists()) snap.data else null
        // Round 19 P2-3: EXACT stored shape decides — a
        // normalize-valid stored code (abc234, ABC-234) is
        // dead for publish, so it routes to owner
        // regeneration / non-owner block, never adoption.
        val rawCloudCode = cloudData?.get("inviteCode") as? String
        val cloudCode = rawCloudCode.orEmpty()
        val cloudOwners = rawGroupEffectiveOwnerIds(cloudData)
        val soleCreatorMember =
            healedCreatorUserId(group) == actorUserId &&
                group.members.size == 1
        val decision = legacyInviteCodeHealDecision(
            localCodeValid = false,
            // Round 19 P2-2: cloud membership from the
            // server-read doc, never the stale local copy.
            actorIsCloudMember =
                actorUserId in rawGroupMemberIds(cloudData),
            actorIsLocalOwner = actorUserId in group.effectiveOwnerUserIds(),
            cloudExists = snap.exists(),
            cloudCodeValid = InviteLink.isExactInviteCode(rawCloudCode),
            actorIsCloudOwner = actorUserId in cloudOwners,
            hasPendingCreate = hasPendingForGroup(
                readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS),
                group.id
            ),
            soleCreatorMember = soleCreatorMember
        )
        var republishCode: String? = null
        when (decision) {
            LegacyInviteCodeHealDecision.NotNeeded ->
                return writeGroupInviteOutcome(
                    context, group, collisionAttempts + 1
                )
            LegacyInviteCodeHealDecision.BlockedNonOwner ->
                return blocked(
                    cloudOwners.firstOrNull()
                        ?: healedCreatorUserId(group)
                )
            LegacyInviteCodeHealDecision.BlockedCloudMissing ->
                return blocked()
            LegacyInviteCodeHealDecision.AdoptCloudCode -> {
                mirrorInviteCodeLocally(
                    context, group.id, cloudCode,
                    integralLongOrNull(
                        cloudData?.get("updatedAtMillis")
                    ) ?: 0L
                )
                republishCode = cloudCode
            }
            LegacyInviteCodeHealDecision.MintLocalCode -> {
                val freshCode = freshCheckedInviteCode(context)
                    ?: return blocked()
                mirrorInviteCodeLocally(
                    context, group.id, freshCode,
                    System.currentTimeMillis()
                )
                // The create now carries a valid code: owe it
                // (sole creator) and clear any denial backoff
                // the legacy code earned, so the next refresh
                // lands create + publish instead of waiting
                // out the backoff. The code is this group's
                // own, so a share may proceed with the usual
                // unpublished warning.
                if (soleCreatorMember) {
                    markPendingCreateSync(
                        context, group.id, pending = true,
                        userId = actorUserId
                    )
                }
                clearPendingOpBackoff(
                    context,
                    "create|${group.id}|${healedCreatorUserId(group)}"
                )
                markPendingInvitePublishSync(
                    context, group.id, pending = true,
                    userId = healedCreatorUserId(group)
                )
                // Bound to the minted code mirrored above:
                // warn-and-share may hand out THAT code,
                // never a different current one.
                return InvitePublishVerdict(
                    ShareInviteOutcome.Unpublished, freshCode
                )
            }
            LegacyInviteCodeHealDecision.RegenerateCloudCode -> {
                val freshCode = freshCheckedInviteCode(context)
                    ?: return blocked(
                        cloudOwners.firstOrNull()
                            ?: healedCreatorUserId(group)
                    )
                val landedCode = regenerateLegacyCloudInviteCode(
                    context, group.id, actorUserId, freshCode
                ) ?: return blocked(
                    cloudOwners.firstOrNull()
                        ?: healedCreatorUserId(group)
                )
                mirrorInviteCodeLocally(
                    context, group.id, landedCode,
                    System.currentTimeMillis()
                )
                republishCode = landedCode
            }
        }
        val codeNow = republishCode ?: return blocked()
        val localNow = getGroupById(context, group.id)
            ?: group.copy(inviteCode = codeNow)
        if (!InviteLink.isValidInviteCode(localNow.inviteCode)) {
            return blocked()
        }
        return writeGroupInviteOutcome(
            context, localNow, collisionAttempts + 1
        )
    }

    /**
     * P3-7: owner-arm code change on a cloud doc whose
     * stored code is legacy-invalid (the doc does not
     * parse, so updateGroupInviteCodeInFirestore cannot
     * carry it). One transaction re-reads the raw doc,
     * re-verifies cloud ownership, and partial-updates
     * only inviteCode + healed creator/owners + stamp —
     * the owner arm's affected keys. Someone else's heal
     * landing first is adopted, never overwritten.
     * Returns the code now stored, or null.
     */
    private suspend fun regenerateLegacyCloudInviteCode(
        context: Context,
        groupId: String,
        actorUserId: String,
        freshCode: String
    ): String? {
        val db = firestoreOrNull(context) ?: return null
        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        return runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    if (!actorStillSignedIn(actorUserId)) {
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    if (!snap.exists()) return@runTransaction null
                    val data = snap.data ?: return@runTransaction null
                    // Round 19 P2-2: cloud membership first —
                    // a removed member must never learn a
                    // code someone else's heal just landed.
                    if (actorUserId !in rawGroupMemberIds(data)) {
                        return@runTransaction null
                    }
                    // Round 19 P2-3: only an EXACT stored
                    // code is adoptable; abc234/ABC-234 is
                    // dead for publish and regenerates.
                    val existingCode = data["inviteCode"] as? String
                    if (InviteLink.isExactInviteCode(existingCode)) {
                        return@runTransaction existingCode
                    }
                    val owners = rawGroupEffectiveOwnerIds(data)
                    if (actorUserId !in owners) {
                        return@runTransaction null
                    }
                    // Round 19 P3-1/P3-2: bounded stamp (a raw
                    // future updatedAt poisoned the version
                    // and now breaks the rules bound), and
                    // carry the name/zikr/createdAt heals —
                    // a partial update otherwise retains the
                    // padded/future values the rules reject.
                    val updatedAt = maxOf(
                        boundedTimestamp(
                            integralLongOrNull(
                                data["updatedAtMillis"]
                            ) ?: 0L
                        ) + 1L,
                        System.currentTimeMillis()
                    )
                    val healFields = mutableMapOf<String, Any?>(
                        "inviteCode" to freshCode,
                        "creatorUserId" to
                            rawGroupHealedCreatorId(data),
                        "ownerUserIds" to owners,
                        "updatedAtMillis" to updatedAt,
                        "zikrName" to canonicalGroupName(
                            data["zikrName"] as? String, ""
                        ),
                        "createdAtMillis" to boundedTimestamp(
                            integralLongOrNull(
                                data["createdAtMillis"]
                            ) ?: 0L
                        )
                    )
                    canonicalGroupName(data["name"] as? String, "")
                        .takeIf { it.isNotEmpty() }
                        ?.let { healFields["name"] = it }
                    tx.update(docRef, healFields)
                    freshCode
                }.await()
            }
        }.onFailure { err ->
            Log.i(
                LOG_TAG,
                "Group $groupId legacy invite-code heal deferred (${err.message})"
            )
        }.getOrNull()
    }

    /** Owner-arm inviteCode change; null when it did not land. */
    private suspend fun updateGroupInviteCodeInFirestore(
        context: Context,
        groupId: String,
        oldCode: String,
        newCode: String
    ): GroupItem? {
        if (!isValidFirestoreId(groupId) ||
            !InviteLink.isValidInviteCode(newCode)
        ) {
            return null
        }
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid.isBlank()) return null
        val actorUserId = authUser.uid
        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        return runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 13 P2: fence per transaction retry.
                    if (!actorStillSignedIn(actorUserId)) {
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) {
                        parseFirestoreGroupDoc(snap.id, snap.data)
                    } else {
                        null
                    } ?: return@runTransaction null
                    if (actorUserId !in base.effectiveOwnerUserIds()) {
                        return@runTransaction null
                    }
                    // Someone already regenerated: adopt
                    // theirs — only when the RAW stored code
                    // is exact (Round 19 P2-3: a normalize-
                    // valid dead code is overwritten with the
                    // fresh one instead of adopted).
                    if (GroupLogic.normalizeInviteCode(base.inviteCode) !=
                        GroupLogic.normalizeInviteCode(oldCode) &&
                        InviteLink.isExactInviteCode(
                            snap.data?.get("inviteCode") as? String
                        )
                    ) {
                        return@runTransaction base
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        inviteCode = newCode,
                        updatedAtMillis = maxOf(
                            base.updatedAtMillis + 1L, System.currentTimeMillis()
                        )
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group $groupId invite-code regeneration deferred (${err.message})")
        }.getOrNull()
    }

    // Round 15 Area B P2-2: NotCreator split — a proven
    // NON-MEMBER (removed/left in the cloud) must not share,
    // while a non-creator MEMBER may (their code is the
    // group's own; the creator's refresh publishes it).
    // GroupGone = the cloud doc is missing with no pending
    // create to explain it: proven deleted, share blocked.
    internal enum class InvitePublishResult {
        Published, Collision, NotCreatorMember, NotMember,
        GroupGone, Unproven, CreatorHealNeeded
    }

    private enum class CreatorHealOutcome { Landed, Denied, Failed }

    /**
     * Round 16 Area B P2-3: heal a departed/blank stored
     * creator to the earliest member (the rules'
     * groupCreatorHealOnly formula), owners to the
     * effective list, in ONE transaction re-reading the
     * cloud base. Only creator/owner/updated keys change,
     * so the write rides the member stats arm (any member
     * may land it — the earliest owner included) as well
     * as the owner arm. Already-healed by a concurrent
     * write counts as Landed; a creator who is a member
     * again (rejoined) is never overwritten.
     */
    private suspend fun healGroupCreatorInFirestore(
        context: Context,
        snapshot: GroupItem,
        actorUserId: String
    ): CreatorHealOutcome {
        if (!isValidFirestoreId(snapshot.id) ||
            actorUserId.isBlank()
        ) {
            return CreatorHealOutcome.Failed
        }
        val db = firestoreOrNull(context)
            ?: return CreatorHealOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return CreatorHealOutcome.Failed
        }
        val groupRef = db.collection("groups").document(snapshot.id)
        val result = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    if (!actorStillSignedIn(actorUserId)) {
                        return@runTransaction false
                    }
                    val snap = tx.get(groupRef)
                    if (!snap.exists()) return@runTransaction false
                    val base = parseFirestoreGroupDoc(
                        snap.id, snap.data
                    ) ?: return@runTransaction false
                    if (base.members.none {
                            it.userId == actorUserId
                        }
                    ) {
                        return@runTransaction false
                    }
                    val effectiveCreator = healedCreatorUserId(base)
                    if (effectiveCreator.isBlank()) {
                        return@runTransaction false
                    }
                    if (base.creatorUserId == effectiveCreator) {
                        // Concurrent heal already landed.
                        return@runTransaction true
                    }
                    // Round 19 P3-2: carry the parsed
                    // (trimmed/clamped) name/zikr/createdAt
                    // heals — a partial update retaining a
                    // padded name or future createdAt is
                    // denied by the rules validation.
                    tx.update(
                        groupRef,
                        mapOf<String, Any?>(
                            "creatorUserId" to effectiveCreator,
                            "ownerUserIds" to
                                base.effectiveOwnerUserIds(),
                            "name" to base.name,
                            "zikrName" to (base.zikrName ?: ""),
                            "createdAtMillis" to base.createdAtMillis,
                            "updatedAtMillis" to maxOf(
                                base.updatedAtMillis + 1L,
                                System.currentTimeMillis()
                            )
                        )
                    )
                    true
                }.await()
            }
        }
        return result.fold(
            onSuccess = { landed ->
                if (landed == true) CreatorHealOutcome.Landed
                else CreatorHealOutcome.Failed
            },
            onFailure = { err ->
                Log.i(
                    LOG_TAG,
                    "Group ${snapshot.id} creator heal deferred (${err.message})"
                )
                if ((err as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                    actorStillSignedIn(actorUserId)
                ) {
                    CreatorHealOutcome.Denied
                } else {
                    CreatorHealOutcome.Failed
                }
            }
        )
    }

    /** Share verdict for a publish result (pure, for tests). */
    internal fun shareOutcomeForInvitePublishResult(
        result: InvitePublishResult
    ): ShareInviteOutcome = when (result) {
        InvitePublishResult.Published -> ShareInviteOutcome.Published
        InvitePublishResult.Collision ->
            ShareInviteOutcome.BlockedCollision
        InvitePublishResult.NotMember,
        InvitePublishResult.GroupGone ->
            ShareInviteOutcome.BlockedNotMember
        InvitePublishResult.NotCreatorMember,
        InvitePublishResult.Unproven,
        InvitePublishResult.CreatorHealNeeded ->
            ShareInviteOutcome.Unpublished
    }

    /**
     * Round 15 P2-2: a missing cloud group is only proof of
     * deletion when no pending create explains the absence
     * (an offline-created group legitimately has no cloud
     * doc yet, and its code is its own to share).
     */
    internal fun invitePublishMissingGroupResult(
        hasPendingCreate: Boolean
    ): InvitePublishResult =
        if (hasPendingCreate) {
            InvitePublishResult.Unproven
        } else {
            InvitePublishResult.GroupGone
        }

    /** Round 15 Area B P3-1: invite-delete verdict (pure). */
    internal enum class InviteDeleteDecision { Delete, DoneVoid }

    internal fun inviteDeleteDecision(
        exists: Boolean,
        existingGroupId: String,
        groupId: String
    ): InviteDeleteDecision = when {
        // Already gone: nothing owed.
        !exists -> InviteDeleteDecision.DoneVoid
        // Points at another group (recycled code): void,
        // never delete another group's working invite.
        existingGroupId.isNotBlank() && existingGroupId != groupId ->
            InviteDeleteDecision.DoneVoid
        // Points here, or malformed (points nowhere and
        // squats the code): delete as cleanup.
        else -> InviteDeleteDecision.Delete
    }

    // P3-18: delete only when the invite doc still points at THIS
    // group — a recycled/colliding code must never kill another
    // group's working invite. A stale creatorUserId (creator
    // transfer) can make the delete denied until the rules heal
    // deploys; that failure is logged, never retried blindly.
    private suspend fun deleteGroupInviteBestEffort(
        context: Context,
        inviteCode: String,
        groupId: String,
        actorUserId: String = ""
    ): Boolean {
        val code = GroupLogic.normalizeInviteCode(inviteCode)
        if (!InviteLink.isValidInviteCode(code) ||
            !isValidFirestoreId(groupId)
        ) {
            return false
        }
        // Round 16 Area B P3-9: a blank actor resolves to
        // the signed-in account BEFORE marking, so the
        // pending entry (and its denied backoff) key to a
        // real account the refresh retry will run for.
        // Signed out, the blank entry stands and the next
        // signed-in refresh adopts it (see the retry).
        val resolvedActorUserId = actorUserId.ifBlank {
            runCatching { Firebase.auth.currentUser?.uid }
                .getOrNull().orEmpty()
        }
        // Round 3 Area B P2-7: pending-tracked BEFORE the attempt
        // (crash safety), cleared only when the delete lands or is
        // proven void. Refresh retries it; hasPendingGroupOps
        // wakes SyncWorker for it.
        markPendingInviteDelete(context, code, groupId, resolvedActorUserId, pending = true)
        if (!GROUPS_CLOUD_SYNC_ENABLED) return false
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false
        // Round 13 P2: when an actor is named, only that
        // account may land/void the delete.
        if (resolvedActorUserId.isNotBlank() &&
            !actorStillSignedIn(resolvedActorUserId)
        ) {
            return false
        }
        val result = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                val docRef = db.collection("group_invites").document(code)
                // Round 15 Area B P3-1: ONE transaction. The
                // old get()-then-delete() raced a republication
                // between the two calls: the doc could be
                // re-pointed at a live (recycled-code) group
                // after the check and the blind delete then
                // killed THAT group's working invite. The
                // transaction read is server-backed (the old
                // cache-hit guard, Round 5 P2, is subsumed)
                // and the actor is re-fenced per retry.
                db.runTransaction { tx ->
                    if (resolvedActorUserId.isNotBlank() &&
                        !actorStillSignedIn(resolvedActorUserId)
                    ) {
                        return@runTransaction false
                    }
                    val existing = tx.get(docRef)
                    val existingGroupId =
                        inviteGroupIdFromDoc(existing.data).orEmpty()
                    when (
                        inviteDeleteDecision(
                            existing.exists(), existingGroupId, groupId
                        )
                    ) {
                        InviteDeleteDecision.DoneVoid -> {
                            if (existing.exists()) {
                                Log.w(LOG_TAG, "Invite $code points at group $existingGroupId, not $groupId — not deleting")
                            }
                            true
                        }
                        InviteDeleteDecision.Delete -> {
                            tx.delete(docRef)
                            true
                        }
                    }
                }.await()
            } ?: false
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group invite $code delete deferred (${err.message})")
            if ((err as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                recordPendingOpDenied(context, "invitedelete|$groupId|$resolvedActorUserId")
            }
        }.getOrDefault(false)
        if (result) {
            markPendingInviteDelete(context, code, groupId, resolvedActorUserId, pending = false)
            clearPendingOpBackoff(context, "invitedelete|$groupId|$resolvedActorUserId")
            // A blank-actor backoff from before the resolve
            // fix must not outlive the landed delete.
            clearPendingOpBackoff(context, "invitedelete|$groupId|")
        }
        return result
    }

    private sealed interface PushGroupOutcome {
        data object Pushed : PushGroupOutcome
        // The doc already exists in the cloud (a first push landed
        // but its flag survived, or the group was created elsewhere).
        // P3-21: never blind-overwrite it with a stale local copy.
        data class AlreadyInCloud(val cloudGroup: GroupItem) : PushGroupOutcome
        data object Denied : PushGroupOutcome
        data object Failed : PushGroupOutcome
    }

    /**
     * Round 6 Area B P1 (pending-create multi-member upload
     * shape): the cloud CREATE arm only accepts
     * memberIds == [creator], owners == [creator], one row.
     * A pending-create group that gained members offline
     * (other accounts joining the local copy, a backup
     * restore, extra owners) uploaded its full local shape
     * and was denied forever. The upload carries the creator
     * only; the other members land via their pending joins
     * and extra owners via the pending owner intent, both
     * retried after the create in the same refresh.
     */
    internal fun createUploadGroup(group: GroupItem): GroupItem {
        val creator = healedCreatorUserId(group)
        val creatorRow = group.members.firstOrNull { it.userId == creator }
            ?: GroupMemberProgress(
                userId = creator,
                displayName = "Friend",
                todayCount = 0L,
                todayDateKey = "",
                lifetimeTotalCount = 0L,
                statsRowSynthesized = true
            )
        // A synthesized creator row still needs its one row
        // written (create arm: members.size() == 1) — it is
        // the creator's own fresh group, zero is truth there.
        val uploadRow = creatorRow.copy(statsRowSynthesized = false)
        return group.copy(
            creatorUserId = creator,
            ownerUserIds = listOf(creator),
            members = listOf(uploadRow),
            // Round 20 P1/P2: revocation list rides the
            // create (creator excluded); verbatim extras
            // never do (create arm: exactly one row).
            removedUserIds = cappedRemovedUserIds(
                group.removedUserIds
                    .filterNot { it == creator }
            ),
            rawExtraMemberRows = emptyList(),
            serverTotalCount = uploadRow.lifetimeTotalCount.coerceAtLeast(0L)
        )
    }

    /** Rules future-stamp window (isValidGroup / member row). */
    internal const val GROUP_STAMP_FUTURE_WINDOW_MILLIS = 600_000L

    /**
     * Round 31 Area B F7: a group created while the
     * phone clock ran ahead carries createdAt /
     * updatedAt (and member / field stamps) in the
     * future. The rules reject stamps more than
     * 10 minutes past server time, so once the clock
     * is corrected every pending-create retry was
     * denied until real time caught up — invite
     * publish blocked with it. Re-stamp only the
     * stamps beyond the rules window against [nowMillis]
     * (the creator's own not-yet-landed group: the
     * create transaction proves absence before it
     * writes, and this runs only after a denial, so
     * a landed group is never re-stamped). Stamps
     * inside the window stand; an unchanged group
     * returns as-is.
     */
    internal fun restampedFutureCreateGroup(
        group: GroupItem,
        nowMillis: Long
    ): GroupItem {
        val limit = nowMillis + GROUP_STAMP_FUTURE_WINDOW_MILLIS
        fun clamp(stamp: Long): Long =
            if (stamp > limit) nowMillis else stamp
        val created = clamp(group.createdAtMillis)
        val clampedUpdated = clamp(group.updatedAtMillis)
        // Only a re-stamped group re-orders updatedAt
        // behind createdAt; a legacy updated<created
        // group with no future stamp stands as-is.
        val updated = if (created != group.createdAtMillis ||
            clampedUpdated != group.updatedAtMillis
        ) {
            maxOf(clampedUpdated, created)
        } else {
            group.updatedAtMillis
        }
        val members = group.members.map { member ->
            member.copy(
                updatedAtMillis = clamp(member.updatedAtMillis),
                joinedAtMillis = clamp(member.joinedAtMillis)
            )
        }
        val fieldStamps = group.fieldUpdatedAtMillis
            .mapValues { (_, stamp) -> clamp(stamp) }
        if (created == group.createdAtMillis &&
            updated == group.updatedAtMillis &&
            members == group.members &&
            fieldStamps == group.fieldUpdatedAtMillis
        ) {
            return group
        }
        return group.copy(
            createdAtMillis = created,
            updatedAtMillis = updated,
            members = members,
            fieldUpdatedAtMillis = fieldStamps
        )
    }

    /**
     * Round 31 Area B F7: align the registry copy's
     * stamps after a re-stamped create lands — a
     * stamp-only read-modify-write under the registry
     * lock, so a tap that landed during the upload
     * keeps its row; only future stamps move.
     */
    private fun persistRestampedCreateStamps(
        context: Context,
        groupId: String,
        nowMillis: Long
    ) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            val restamped = restampedFutureCreateGroup(local, nowMillis)
            if (restamped != local) {
                all[groupId] = restamped
                writeAllGroups(context, all)
            }
        }
    }

    private suspend fun pushGroupToFirestoreBestEffort(
        context: Context,
        group: GroupItem
    ): Boolean = pushGroupToFirestoreOutcome(context, group) == PushGroupOutcome.Pushed

    private suspend fun pushGroupToFirestoreOutcome(
        context: Context,
        group: GroupItem
    ): PushGroupOutcome {
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off — skip the
        // doomed write; callers already treat false as "saved locally,
        // cloud sync deferred".
        if (!GROUPS_CLOUD_SYNC_ENABLED) return PushGroupOutcome.Failed
        // Round 13 P3: malformed id never reaches document().
        if (!isValidFirestoreId(group.id)) return PushGroupOutcome.Failed
        val db = firestoreOrNull(context) ?: return PushGroupOutcome.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull()
            ?: return PushGroupOutcome.Failed
        if (authUser.uid.isBlank()) return PushGroupOutcome.Failed
        val actorUserId = authUser.uid

        // Round 18 Area B P3-7: a legacy-code group can
        // never create (rules require exactly 6) and the
        // invite-publish retry skips groups with a create
        // owed, so refresh alone never reached the publish
        // heal. Heal here first, then create with the
        // registry copy carrying the valid code. Blocked
        // (non-owner / deleted-elsewhere) backs off like a
        // denial; transient unknown retries next refresh.
        var effectiveGroup =
            if (InviteLink.isValidInviteCode(group.inviteCode)) {
                group
            } else {
                val healOutcome = healLegacyInviteCode(
                    context, group, actorUserId, collisionAttempts = 0
                )
                getGroupById(context, group.id)
                    ?.takeIf { InviteLink.isValidInviteCode(it.inviteCode) }
                    ?: return if (
                        healOutcome.outcome ==
                        ShareInviteOutcome.BlockedInvalidCode
                    ) {
                        PushGroupOutcome.Denied
                    } else {
                        PushGroupOutcome.Failed
                    }
            }

        // Round 6 P1: only the creator can create the doc
        // (rules). Another account's upload attempt is not a
        // denial to back off on — it simply is not theirs to
        // land; the creator's pending create stays owed. (An
        // already-existing doc is still reported below so the
        // caller merges it, whoever created it.)
        val isCreator = authUser.uid == healedCreatorUserId(effectiveGroup)
        var uploadGroup = createUploadGroup(effectiveGroup)
        cloudGroupWritesForTest.incrementAndGet()
        // Round 14 Area B P2-1: CREATE-ONLY transaction. The
        // old get()-then-set() raced a concurrent create+join
        // (second device): the get saw absence, a joiner
        // landed, then the blind set() overwrote the doc with
        // the creator-only shape and REMOVED the joiner. The
        // transaction re-reads inside the commit: existing
        // doc -> AlreadyInCloud (caller merges it, joiner and
        // all); absent -> create. Only PERMISSION_DENIED may
        // trigger the period-less retry below — a timeout is
        // unknown (the write may have committed), and the
        // retry transaction would report AlreadyInCloud
        // rather than overwrite, but the classification stays
        // conservative.
        suspend fun attempt(includePeriod: Boolean?): PushGroupOutcome {
            if (!actorStillSignedIn(actorUserId)) {
                return PushGroupOutcome.Failed
            }
            val alreadyInCloud =
                java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
            val result = runCatchingCancellable {
                withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                    val docRef = db.collection("groups").document(group.id)
                    db.runTransaction { tx ->
                        alreadyInCloud.set(null)
                        if (!actorStillSignedIn(actorUserId)) {
                            return@runTransaction false
                        }
                        val snap = tx.get(docRef)
                        if (snap.exists()) {
                            alreadyInCloud.set(
                                parseFirestoreGroupDoc(snap.id, snap.data)
                            )
                            return@runTransaction false
                        }
                        if (!isCreator) {
                            return@runTransaction false
                        }
                        tx.set(
                            docRef,
                            toFirestoreMap(
                                uploadGroup,
                                includeTargetPeriodKind = includePeriod,
                                preserveRawRows = false
                            )
                        )
                        true
                    }.await()
                }
            }
            return result.fold(
                onSuccess = { landed ->
                    when {
                        landed == true -> PushGroupOutcome.Pushed
                        alreadyInCloud.get() != null ->
                            PushGroupOutcome.AlreadyInCloud(
                                alreadyInCloud.get()!!
                            )
                        else -> PushGroupOutcome.Failed
                    }
                },
                onFailure = { err ->
                    Log.i(LOG_TAG, "Group ${group.id} saved locally (cloud sync deferred: ${err.message})")
                    if ((err as? FirebaseFirestoreException)?.code ==
                        FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                        actorStillSignedIn(actorUserId)
                    ) {
                        PushGroupOutcome.Denied
                    } else {
                        PushGroupOutcome.Failed
                    }
                }
            )
        }
        var first = attempt(null)
        // Round 31 Area B F7: denied + future-dated
        // stamps (clock was ahead at create, corrected
        // since) — re-stamp to now and retry once in
        // the same pass instead of denying until real
        // time catches up. The denial proves the doc
        // did not land (an existing doc classifies
        // AlreadyInCloud inside the transaction), so
        // a landed group is never re-stamped; the
        // registry copy aligns only after the
        // re-stamped create actually pushes.
        var restampedAtMillis: Long? = null
        if (first == PushGroupOutcome.Denied) {
            val nowMillis = System.currentTimeMillis()
            val restamped = restampedFutureCreateGroup(
                effectiveGroup, nowMillis
            )
            if (restamped != effectiveGroup) {
                effectiveGroup = restamped
                uploadGroup = createUploadGroup(restamped)
                restampedAtMillis = nowMillis
                first = attempt(null)
            }
        }
        if (first == PushGroupOutcome.Pushed) {
            restampedAtMillis?.let { stampNow ->
                persistRestampedCreateStamps(
                    context, group.id, stampNow
                )
            }
            markOwedJoinsAndOwnersAfterCreate(context, effectiveGroup)
            return first
        }
        if (first != PushGroupOutcome.Denied) return first
        // Deploy safety: until the period-whitelisting rules deploy,
        // a create carrying period keys is denied outright — retry
        // once without them so the group itself still syncs (the
        // pending-period flag carries the period after deploy).
        val hasPeriod = effectiveGroup.targetPeriodKind != GroupPeriodKind.WEEK ||
            effectiveGroup.targetPeriodStartDateKey.isNotBlank() ||
            effectiveGroup.targetPeriodEndDateKey.isNotBlank()
        val fallback = if (hasPeriod) attempt(false) else first
        if (fallback == PushGroupOutcome.Pushed) {
            restampedAtMillis?.let { stampNow ->
                persistRestampedCreateStamps(
                    context, group.id, stampNow
                )
            }
            markOwedJoinsAndOwnersAfterCreate(context, effectiveGroup)
        }
        return fallback
    }

    /**
     * Round 6 P1: after a creator-only create lands, every
     * other local member is owed a pending join (keyed to
     * them) and extra owners a pending owner intent (keyed
     * to the creator) — without these, the refresh merge
     * dropped them as local-only non-members.
     */
    private fun markOwedJoinsAndOwnersAfterCreate(context: Context, group: GroupItem) {
        val creator = healedCreatorUserId(group)
        val pendingRemoved = readPendingRemovedUserIdsByGroup(context)[group.id].orEmpty()
        group.members.forEach { member ->
            if (member.userId != creator && member.userId !in pendingRemoved) {
                markPendingJoinSync(context, group.id, pending = true, userId = member.userId)
            }
        }
        val owners = group.effectiveOwnerUserIds()
        if (owners != listOf(creator)) {
            val composed = composeOwnerIntent(
                existingIntent = readPendingOwnerIntent(context, group.id, creator),
                newBase = listOf(creator),
                newProposed = owners
            )
            markPendingOwnerSync(
                context, group.id, pending = true, userId = creator,
                intentBase = composed.first,
                intentProposed = composed.second
            )
        }
    }
    // Groups sync (30 Nov 2026): owner changes go through a targeted
    // transaction that reads the cloud base and writes ONLY ownerUserIds +
    // updatedAtMillis. A blind full-doc set() would be DENIED by the rules
    // whenever the local copy is stale on members (the diff would carry
    // fields an owner update may not touch). Returns null when the write
    // did not land (offline / group missing / no longer an owner) — the
    // caller keeps it pending for the refresh retry.
    // Fix 153 (Round 10 L2-P2-1): the owner transaction used to collapse
    // every failure to null, so callers could not tell a permanent
    // failure from a transient one. "Caller is not an owner in the
    // CLOUD copy" can never succeed on retry — marking it pending (Fix
    // 141) retried it forever behind the lying "will sync" message.
    // Distinguish it: Written / NotOwnerInCloud (carries the cloud copy
    // so the stale local list can be corrected) / Failed (transient).
    internal sealed interface OwnerWriteOutcome {
        data class Written(val group: GroupItem) : OwnerWriteOutcome
        data class NotOwnerInCloud(val cloudGroup: GroupItem) : OwnerWriteOutcome
        // Adversarial trace fix (15 Dec 2026): the proposed owner list
        // itself is invalid against the cloud base (empty, over
        // MAX_GROUP_OWNERS, duplicates, or a non-member). Distinct
        // from Failed: no retry of this list can ever land, so
        // callers clear the pending flag and correct local owners
        // from the cloud copy instead of retrying forever.
        data class InvalidOwners(val cloudGroup: GroupItem, val reason: String) : OwnerWriteOutcome
        // Round 2 Area B P3-20: the server definitively denied the
        // write (PERMISSION_DENIED — e.g. a target-period write
        // before the rules deploy). Distinct from transient Failed:
        // the pending retry backs off instead of hammering every
        // refresh. NotOwnerInCloud is checked first inside the tx,
        // so Denied here means the write shape itself is refused.
        data object Denied : OwnerWriteOutcome
        data object Failed : OwnerWriteOutcome
    }

    /**
     * Round 8 Area B B1: classify an owner-write transaction,
     * SUCCESS FIRST. The lambda resets its classification
     * flags at every attempt start, but a committed write is
     * proof on its own: the old order checked notOwner /
     * invalidOwners before the written group, so a stale flag
     * from an aborted attempt (contention retry that then
     * committed) reported a landed write as void — callers
     * rolled the local value back and cleared the pending
     * intent for a change the cloud had accepted.
     */
    internal fun classifyOwnerWriteOutcome(
        written: GroupItem?,
        notOwnerInCloud: Boolean,
        cloudBase: GroupItem?,
        invalidOwnersReason: String? = null,
        deniedByServer: Boolean = false
    ): OwnerWriteOutcome = when {
        written != null -> OwnerWriteOutcome.Written(written)
        notOwnerInCloud ->
            cloudBase?.let { OwnerWriteOutcome.NotOwnerInCloud(it) }
                ?: OwnerWriteOutcome.Failed
        invalidOwnersReason != null ->
            cloudBase?.let {
                OwnerWriteOutcome.InvalidOwners(it, invalidOwnersReason)
            } ?: OwnerWriteOutcome.Failed
        deniedByServer -> OwnerWriteOutcome.Denied
        else -> OwnerWriteOutcome.Failed
    }

    /**
     * Why [proposedOwnerUserIds] cannot be written over [base], or
     * null when it can. Checked INSIDE the owner transaction against
     * the fresh cloud base — the local checks in add/remove owner run
     * against a possibly stale local copy (a member removed in the
     * cloud, or owners added on another phone, would otherwise be
     * written straight over the cloud list).
     */
    /**
     * Round 7 Area B P1: true when a proposed owner list
     * names a member whose join is still owed (not in the
     * cloud base yet). Validating that list now classifies
     * InvalidOwners ("only a member can become an owner")
     * and the callers cleared the pending intent + corrected
     * local owners from the cloud — permanently losing an
     * owner change that would have landed right after the
     * join. While joins are owed the intent stays pending.
     */
    internal fun ownerIntentWaitsForOwedJoin(
        proposedOwnerUserIds: List<String>,
        cloudMemberUserIds: Collection<String>,
        pendingJoinUserIds: Set<String>
    ): Boolean = proposedOwnerUserIds.any { uid ->
        uid in pendingJoinUserIds && uid !in cloudMemberUserIds
    }

    internal fun validateProposedOwners(
        base: GroupItem,
        proposedOwnerUserIds: List<String>,
        callerUserId: String
    ): String? {
        if (callerUserId !in base.effectiveOwnerUserIds()) {
            return "You are no longer an owner of this group on the server — refresh to see the latest owners."
        }
        val proposed = proposedOwnerUserIds.filter { it.isNotBlank() }
        if (proposed.isEmpty()) return "At least one owner must remain."
        if (proposed.size != proposed.distinct().size) return "The owner list has duplicates."
        if (proposed.size > MAX_GROUP_OWNERS) {
            return "A group can have at most $MAX_GROUP_OWNERS owners."
        }
        val memberIds = base.members.mapTo(mutableSetOf()) { it.userId }
        if (proposed.any { it !in memberIds }) {
            return "Only a group member can become an owner."
        }
        return null
    }

    private suspend fun updateGroupOwnersTransactionBestEffort(
        context: Context,
        groupId: String,
        actorUserId: String,
        ownerUserIds: List<String>,
        nowMillis: Long,
        // Round 4 P3: the owner list the actor saw when making
        // this change — the write merges the delta onto the fresh
        // cloud base (see mergeOwnerIntent) instead of clobbering
        // a concurrent owner's change with a stale absolute list.
        intentBaseUserIds: List<String>? = null
    ): OwnerWriteOutcome {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return OwnerWriteOutcome.Failed
        if (!isValidFirestoreId(groupId) || actorUserId.isBlank()) {
            return OwnerWriteOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return OwnerWriteOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val invalidOwnersReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val actorSwitched = java.util.concurrent.atomic.AtomicBoolean(false)
        val written = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 8 B1: reset per-attempt classification.
                    notOwnerInCloud.set(false)
                    invalidOwnersReason.set(null)
                    cloudBase.set(null)
                    // Round 13 P2: account-switch fence per retry.
                    if (!actorStillSignedIn(actorUserId)) {
                        actorSwitched.set(true)
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // Fix 153 (Round 10 L2-P2-1): the caller lost
                    // ownership in the cloud (another owner demoted them,
                    // or a wipe reverted the list) — no retry of this
                    // write can ever land. Signal it distinctly instead
                    // of a bare null.
                    if (actorUserId !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    // Adversarial trace fix: re-validate the proposed
                    // list against the fresh cloud base (size cap,
                    // owners subset of members, no duplicates/empty)
                    // — local validation saw a possibly stale copy.
                    val mergedOwners = mergeOwnerIntent(
                        cloudOwners = base.effectiveOwnerUserIds(),
                        intentBase = intentBaseUserIds,
                        intentProposed = ownerUserIds
                    )
                    val invalidReason = validateProposedOwners(base, mergedOwners, actorUserId)
                    if (invalidReason != null) {
                        invalidOwnersReason.set(invalidReason)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = mergedOwners,
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        }.onFailure { err ->
            // Fix 153 (Round 10 L2-P2-1): log the Firestore error code
            // (L2-P1-4 diagnostic gap) — the old Log.i with only the
            // message hid whether this was a denial, a timeout or
            // offline.
            val code = (err as? FirebaseFirestoreException)?.code
            if (code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                deniedByServer.set(true)
            }
            Log.w(LOG_TAG, "Group $groupId owner update failed (${code ?: err.message})", err)
        }.getOrNull()
        if (written == null &&
            (actorSwitched.get() || !actorStillSignedIn(actorUserId))
        ) {
            return OwnerWriteOutcome.Failed
        }
        return classifyOwnerWriteOutcome(
            written = written,
            notOwnerInCloud = notOwnerInCloud.get(),
            cloudBase = cloudBase.get(),
            invalidOwnersReason = invalidOwnersReason.get(),
            deniedByServer = deniedByServer.get()
        )
    }

    // P2-7: classified like the other owner writes (Written /
    // NotOwnerInCloud / Denied / Failed) — the old GroupItem?-null
    // collapsed a demoted owner's void rename into a transient
    // failure that stayed pending forever.
    private suspend fun renameGroupInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        ownerUserId: String,
        newName: String,
        fallbackGroup: GroupItem,
        nowMillis: Long
    ): OwnerWriteOutcome {
        if (!isValidFirestoreId(groupId) || ownerUserId.isBlank()) {
            return OwnerWriteOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        // Round 13 P2: the rename actor must be the signed-in
        // account, rechecked on every transaction retry.
        if (!actorStillSignedIn(ownerUserId)) {
            return OwnerWriteOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val actorSwitched = java.util.concurrent.atomic.AtomicBoolean(false)
        val written = runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 8 B1: reset per-attempt classification.
                    notOwnerInCloud.set(false)
                    cloudBase.set(null)
                    if (!actorStillSignedIn(ownerUserId)) {
                        actorSwitched.set(true)
                        return@runTransaction null
                    }
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // P3: rename authority is OWNERSHIP (any owner),
                    // not creatorship — the old creator check denied
                    // every non-creator owner's rename forever.
                    if (ownerUserId !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        name = newName,
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        }.onFailure { err ->
            if ((err as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                deniedByServer.set(true)
            }
            Log.i(LOG_TAG, "Group $groupId rename deferred (${err.message})")
        }.getOrNull()
        if (written == null &&
            (actorSwitched.get() || !actorStillSignedIn(ownerUserId))
        ) {
            return OwnerWriteOutcome.Failed
        }
        return classifyOwnerWriteOutcome(
            written = written,
            notOwnerInCloud = notOwnerInCloud.get(),
            cloudBase = cloudBase.get(),
            deniedByServer = deniedByServer.get()
        )
    }

    // Round 2 Area B P2-7: classified cloud delete. A demoted
    // owner's delete used to look exactly like a transient failure:
    // the group vanished locally, the invite was deleted at once,
    // and the pending-delete flag retried a write the rules deny
    // forever. The delete now runs as ONE transaction that checks
    // ownership on the cloud base first (no history doc is touched
    // when the actor is not an owner), then deletes histories +
    // group atomically.
    internal sealed interface GroupDeleteOutcome {
        data object Deleted : GroupDeleteOutcome
        data class NotOwnerInCloud(val cloudGroup: GroupItem) : GroupDeleteOutcome
        // Round 6 P1: a last-member-leave delete found other
        // members in the cloud base — the group must live;
        // only the actor leaves.
        data class NotSoleMember(val cloudGroup: GroupItem) : GroupDeleteOutcome
        data object Denied : GroupDeleteOutcome
        data object Failed : GroupDeleteOutcome
    }

    /** Round 8 B1: success first (see classifyOwnerWriteOutcome). */
    internal fun classifyGroupDeleteOutcome(
        deleted: Boolean,
        notOwner: GroupItem?,
        notSole: GroupItem?,
        deniedByServer: Boolean = false
    ): GroupDeleteOutcome = when {
        deleted -> GroupDeleteOutcome.Deleted
        notOwner != null -> GroupDeleteOutcome.NotOwnerInCloud(notOwner)
        notSole != null -> GroupDeleteOutcome.NotSoleMember(notSole)
        deniedByServer -> GroupDeleteOutcome.Denied
        else -> GroupDeleteOutcome.Failed
    }

    /** History docs a group delete must take with it (see above). */
    internal fun deleteHistoryUserIds(
        persistedMemberUserIds: List<String>,
        cloudMemberUserIds: List<String>,
        actorUserId: String
    ): List<String> =
        (persistedMemberUserIds + cloudMemberUserIds + actorUserId)
            // Round 12 Area B P3-6: malformed ids can never
            // name a real history doc (rules isValidId) —
            // document(malformed) throws / addresses a
            // nested path and stranded the delete forever.
            .filter { isValidFirestoreId(it) }.distinct()

    // Round 12 Area B P3-6: Firestore transactions cap at
    // 500 writes. A group with ~500+ members could never
    // delete (history deletes + group delete in one tx
    // failed forever). History cleanup chunks at this size
    // per transaction; the group doc dies in the final
    // chunk's transaction.
    internal const val DELETE_HISTORY_CHUNK_SIZE = 400

    /** Next chunk of history ids still to delete. */
    internal fun nextDeleteHistoryChunk(
        allIds: List<String>,
        alreadyDeleted: Set<String>
    ): List<String> =
        allIds.filterNot { it in alreadyDeleted }
            .take(DELETE_HISTORY_CHUNK_SIZE)

    /**
     * Round 39 Area B N5: delete chunk rounds scale
     * with the persisted member count. The fixed
     * 100 rounds x 400 chunked at most 40,000 history
     * docs; a larger persisted list exhausted the
     * rounds, the group doc never died, and every
     * retry re-ran the same first chunks (progress
     * was in-memory only). Rounds now cover the
     * persisted list plus a full cloud roster
     * (10,000), bounded total. Pure for tests.
     */
    internal fun deleteHistoryMaxRounds(
        persistedMemberCount: Int
    ): Int {
        val ids = persistedMemberCount.coerceIn(
            0, MAX_PENDING_DELETE_MEMBERS
        ) + 10_000
        val needed = (ids + DELETE_HISTORY_CHUNK_SIZE - 1) /
            DELETE_HISTORY_CHUNK_SIZE + 2
        return needed.coerceIn(100, 1_000)
    }

    private suspend fun deleteGroupInFirestoreBestEffort(
        context: Context,
        groupId: String,
        // Round 13 P2: the deleting actor, rechecked on
        // every chunk and transaction retry.
        actorUserId: String,
        // Fix 315: member_history docs for these members, deleted
        // with the group doc (a parent-doc delete never deletes
        // its subcollections). Round 12 Area B P3-6: chunked
        // across transactions for large groups (500-write tx
        // cap); small groups still delete atomically in one.
        historyUserIds: List<String> = emptyList(),
        // Round 6 P1: last-member-leave deletes only land
        // when the actor is truly the sole cloud member,
        // checked inside the transaction (no verify/delete
        // race window for a join landing in between).
        requireSoleMember: Boolean = false
    ): GroupDeleteOutcome {
        // P3-6: malformed ids never reach document().
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(actorUserId)
        ) {
            return GroupDeleteOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return GroupDeleteOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return GroupDeleteOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwner = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val notSole = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        var deleted = false
        // P3-6: history ids whose delete chunk has COMMITTED.
        // Each round re-verifies ownership on the fresh cloud
        // base before deleting its chunk, so a demotion /
        // join mid-cleanup stops the delete; already-deleted
        // history docs re-mirror from members' ledgers if the
        // group survives. The group doc dies only in the
        // final chunk's transaction. Bounded rounds; the
        // pending-delete retry resumes (deletes idempotent).
        val historyDeleted = mutableSetOf<String>()
        var rounds = 0
        var actorSwitched = false
        // Round 39 N5: adaptive round bound (see
        // deleteHistoryMaxRounds) — chunk progress
        // beyond 40,000 members in one call.
        val maxRounds = deleteHistoryMaxRounds(historyUserIds.size)
        while (!deleted && rounds < maxRounds) {
            // Round 13 P2: never start another chunk under a
            // switched account.
            if (!actorStillSignedIn(actorUserId)) {
                actorSwitched = true
                break
            }
            rounds++
            val chunkAttempted =
                java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
            var roundDeleted: Boolean? = null
            // P2-3 parity: cancellation propagates, never a
            // soft Failed that callers act on in a dead scope.
            runCatchingCancellable {
                withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                    db.runTransaction { tx ->
                        // Round 8 B1: reset per-attempt classification.
                        notOwner.set(null)
                        notSole.set(null)
                        chunkAttempted.set(emptyList())
                        // Round 13 P2: fence per transaction retry.
                        if (!actorStillSignedIn(actorUserId)) {
                            return@runTransaction false
                        }
                        val snap = tx.get(docRef)
                        if (!snap.exists()) {
                            // Already gone in the cloud — the delete has
                            // effectively landed (retry after a timeout
                            // that committed, or another owner deleted).
                            // Round 3 Area B P2-9: still clean up the
                            // actor's ORPHANED history doc (subcollections
                            // never cascade; rules allow deleting your own
                            // orphan). Other members' orphans are theirs
                            // to clean — deleting them here would be
                            // denied and strand this delete.
                            tx.delete(
                                docRef.collection("member_history")
                                    .document(actorUserId)
                            )
                            return@runTransaction true
                        }
                        val base = parseFirestoreGroupDoc(snap.id, snap.data)
                            ?: return@runTransaction false
                        val soleMember = base.members.size == 1 &&
                            base.members.first().userId == actorUserId
                        // Round 7 Area B P2 (last-member NotOwner
                        // self-leave): a leave-kind delete by a
                        // plain member who is NOT actually last
                        // (stale sole local copy, others joined in
                        // the cloud) classified NotOwnerInCloud —
                        // the refresh then restored the group
                        // locally instead of letting them leave.
                        // Member-but-not-sole is NotSoleMember
                        // whatever their ownership; only a
                        // non-member or a non-owner asking for a
                        // real delete is NotOwner.
                        if (requireSoleMember && !soleMember &&
                            base.members.any { it.userId == actorUserId }
                        ) {
                            notSole.set(base)
                            return@runTransaction false
                        }
                        // P1-2: membership + ownership (effective owners
                        // are members by construction; sole member is
                        // the ownerless case). A departed owner can
                        // never delete.
                        if (base.members.none { it.userId == actorUserId } ||
                            (actorUserId !in base.effectiveOwnerUserIds() &&
                                !soleMember)
                        ) {
                            notOwner.set(base)
                            return@runTransaction false
                        }
                        // P2-9: the actor's own history doc always goes,
                        // even if the persisted member list missed it.
                        // Round 5 Area B P3: union the CLOUD base's
                        // members too — the local/persisted list can
                        // miss members who joined from another device,
                        // and their member_history docs orphaned when
                        // the group doc died (subcollections never
                        // cascade; only the owner deleting here could
                        // still reach them).
                        val allIds = deleteHistoryUserIds(
                            historyUserIds,
                            base.members.map { it.userId },
                            actorUserId
                        )
                        val chunk = nextDeleteHistoryChunk(
                            allIds, historyDeleted
                        )
                        chunkAttempted.set(chunk)
                        for (memberUserId in chunk) {
                            tx.delete(
                                docRef.collection("member_history")
                                    .document(memberUserId)
                            )
                        }
                        // Final chunk (nothing left after this
                        // one): the group doc dies atomically
                        // with it. Earlier chunks commit history
                        // deletes only and loop.
                        if (allIds.all {
                                it in historyDeleted || it in chunk
                            }
                        ) {
                            tx.delete(docRef)
                            true
                        } else {
                            false
                        }
                    }.await()?.let { roundDeleted = it }
                }
            }.onFailure { err ->
                if ((err as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED
                ) {
                    deniedByServer.set(true)
                }
                Log.i(
                    LOG_TAG,
                    "Group $groupId cloud delete deferred (${err.message})"
                )
            }
            when {
                roundDeleted == true -> deleted = true
                // Classification / failure / timeout: stop;
                // the pending retry resumes from scratch.
                notOwner.get() != null || notSole.get() != null ||
                    deniedByServer.get() || roundDeleted == null -> break
                else -> {
                    // A history chunk committed; record it and
                    // loop for the next. An empty chunk with
                    // no group delete cannot progress — stop.
                    val chunk = chunkAttempted.get()
                    if (chunk.isEmpty()) break
                    historyDeleted += chunk
                }
            }
        }
        // Round 13 P2: NotOwner/NotSole/Denied gathered
        // under a switched account downgrade to Failed
        // (pending delete stays for the actor); a landed
        // delete stands.
        if (!deleted &&
            (actorSwitched || !actorStillSignedIn(actorUserId))
        ) {
            return GroupDeleteOutcome.Failed
        }
        return classifyGroupDeleteOutcome(
            deleted = deleted,
            notOwner = notOwner.get(),
            notSole = notSole.get(),
            deniedByServer = deniedByServer.get()
        )
    }

    // Fix 138 (Round 9 L1-P1-2): the last group-stats push failure
    // reason, so the UI can say WHY the push failed instead of failing
    // silently. Set on every false return; cleared on success. The
    // ViewModel reads it after a failed push to surface the reason
    // (timeout vs permission-denied vs conflict vs offline).
    @Volatile
    var lastMemberStatsError: String? = null
        private set

    // Fix 150 (Round 10 L1-P2-2): the last group READ failure reason
    // (failed server get() or listener error), so the detail screen can
    // say the shown copy may be stale instead of presenting it as
    // fresh. Set on failure; cleared on a successful read. The
    // ViewModel reads it after a single-group refresh, and the listener
    // reports through its onError callback.
    @Volatile
    var lastGroupReadError: String? = null
        private set

    // Round 4 Area B P2: per-(user, group) server-confirmation
    // stamps. Celebration freshness used to be one global Boolean
    // derived from lastGroupReadError — refreshing ONE group (or a
    // stale null error) stamped every group's week snapshot fresh
    // at evaluation time, firing false MISSED notices for groups
    // never confirmed that weekend. Only a server (non-cache)
    // read of that group records a stamp, keyed by the reading
    // user so another account on this phone never inherits it.
    private val serverConfirmedAtByUserGroup =
        java.util.concurrent.ConcurrentHashMap<String, GroupServerConfirmation>()

    internal fun recordServerConfirmedGroup(
        userId: String,
        groupId: String,
        groupUpdatedAtMillis: Long = Long.MAX_VALUE,
        atMillis: Long = System.currentTimeMillis()
    ) {
        if (userId.isBlank() || groupId.isBlank()) return
        // Round 7 P2: prune expired stamps on write so the
        // map cannot grow with every group ever read.
        val cutoff = atMillis - GroupCelebrationStore.SERVER_CONFIRMATION_TTL_MILLIS
        serverConfirmedAtByUserGroup.entries.removeIf { it.value.atMillis < cutoff }
        serverConfirmedAtByUserGroup["$userId|$groupId"] =
            GroupServerConfirmation(atMillis, groupUpdatedAtMillis)
    }

    /** groupId -> server confirmation (time + version), for [userId]. */
    fun serverConfirmedAtByGroup(userId: String): Map<String, GroupServerConfirmation> {
        if (userId.isBlank()) return emptyMap()
        val prefix = "$userId|"
        return serverConfirmedAtByUserGroup.entries
            .filter { it.key.startsWith(prefix) }
            .associate { it.key.removePrefix(prefix) to it.value }
    }

    // Fix 188 (Lane C audit, 1 Dec 2026): delta sync for group member
    // stats — mirrors Fix 144 (main counts) / Fix 186 (custom
    // counters). The old code wrote the local member snapshot
    // absolutely, so two phones counting one account silently dropped
    // taps. The push now sends only (local − baseline) on top of the
    // fresh cloud base the transaction reads, and the baseline advances
    // to the pushed member on success. Migration: no baseline yet →
    // seed it from the cloud base, with deltas clamped ≥ 0 (a
    // pre-upgrade local reduction is dropped once instead of ever
    // overwriting another device's synced counts down). The merged
    // member's updatedAt is bumped +1 past both inputs so the pushed
    // result is strictly newest — a late listener snapshot can never
    // win the merge tie and drag the registry (and the next delta)
    // back. Returns the pushed group + member so the caller can tell a
    // push that landed from one whose local member moved under it.
    private sealed interface MemberStatsTxResult {
        data class Pushed(val group: GroupItem, val member: GroupMemberProgress) : MemberStatsTxResult
        data object GroupMissing : MemberStatsTxResult
        // Fix 315 (6 Dec 2026): the member is NOT in the cloud group
        // and no join is pending — they were removed (or left) while
        // this phone still lists them locally with dirty taps. The
        // caller must clear the dirty flag WITHOUT pushing or
        // mirroring history, or the push re-adds them to the cloud
        // and the mirror re-creates their deleted member_history doc.
        data object MemberGone : MemberStatsTxResult
        data object Failed : MemberStatsTxResult
    }

    /**
     * Round 11 Area B P2-1: exact counted-field match between
     * the server row and the row the transaction attempted to
     * write — proof the commit landed even though await()
     * never returned (timeout, or the caller cancelling
     * mid-push, e.g. closeGroupDetail).
     */
    /** Round 13 P1: bounded stamp list kept on a member row. */
    internal const val MAX_STATS_PUSH_STAMPS = 8

    /** Round 20 Area B P1: removedUserIds bound (rules mirror). */
    internal const val MAX_REMOVED_USER_IDS = 1000

    /**
     * Round 38 Area B F1: decode scan bound for
     * removedUserIds. Round 39 Area B N1: far above
     * the 1,000 keep bound, and the scan dedupes —
     * duplicates/invalid entries no longer crowd
     * distinct revocations out.
     */
    internal const val MAX_REMOVED_SCAN = 262_144

    /** Round 39 Area B N1: generic corrupt-list scan bound. */
    internal const val MAX_ID_LIST_SCAN = 262_144

    /**
     * Distinct valid ids from an untrusted list,
     * first-occurrence order, stopping at [cap]
     * DISTINCT kept ids. Invalid/duplicate/excluded
     * entries are filtered during the scan and never
     * count toward the cap. Pure for tests.
     */
    internal fun distinctValidIdsFromRaw(
        raw: List<*>?,
        cap: Int,
        includeOnly: Set<String>? = null,
        exclude: Set<String> = emptySet()
    ): List<String> {
        if (raw == null || cap <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        var scanned = 0
        for (entry in raw) {
            if (seen.size >= cap || scanned >= MAX_ID_LIST_SCAN) break
            scanned++
            // Round 42 Area B N1: length before trim.
            val uid = boundedTrimmedOrNull(
                entry as? String, MAX_PADDED_ID_CHARS
            ) ?: continue
            if (!isValidFirestoreId(uid)) continue
            if (includeOnly != null && uid !in includeOnly) continue
            if (uid in exclude) continue
            seen += uid
        }
        return seen.toList()
    }

    /**
     * Newest distinct valid ids (append order),
     * scanning from the tail and deduping during the
     * scan. Pure for tests.
     */
    internal fun newestDistinctValidIdsFromRaw(
        raw: List<*>?,
        cap: Int,
        exclude: Set<String> = emptySet()
    ): List<String> {
        if (raw == null || cap <= 0) return emptyList()
        val seenNewestFirst = LinkedHashSet<String>()
        var scanned = 0
        for (i in raw.size - 1 downTo 0) {
            if (seenNewestFirst.size >= cap ||
                scanned >= MAX_ID_LIST_SCAN
            ) {
                break
            }
            scanned++
            val uid = boundedTrimmedOrNull(
                raw[i] as? String, MAX_PADDED_ID_CHARS
            ) ?: continue
            if (!isValidFirestoreId(uid) || uid in exclude) continue
            seenNewestFirst += uid
        }
        return seenNewestFirst.toList().reversed()
    }

    /**
     * Round 31 Area B F2: cap the revocation list
     * keeping the NEWEST entries. The old
     * distinct().take(1000) kept the OLDEST 1000, so
     * at the cap a fresh owner-removal (appended last)
     * was silently dropped by every truncation point
     * and the just-removed member could rejoin via the
     * link. Order is append order (oldest first);
     * dedupe keeps each uid's LAST occurrence, then
     * the tail survives — the oldest revocations
     * evict first. Rules still see a deduped list of
     * at most 1000 (the owner-remove arm now also
     * allows the eviction at the cap).
     */
    internal fun cappedRemovedUserIds(
        ids: List<String>
    ): List<String> = ids.asReversed().distinct().asReversed()
        .takeLast(MAX_REMOVED_USER_IDS)

    /**
     * Round 31 Area B F2: append one revocation as the
     * newest entry (a re-removed uid moves to the
     * tail), evicting the oldest past the cap.
     */
    internal fun appendedRemovedUserIds(
        ids: List<String>,
        userId: String
    ): List<String> = cappedRemovedUserIds(
        ids.filterNot { it == userId } + userId
    )

    /** Stamps from an untrusted source: bounded strings, capped. */
    internal fun boundedStatsPushStamps(raw: List<*>?): List<String> {
        // Round 39 N1 sibling: scan-bounded, invalid/
        // duplicate entries filtered during the scan —
        // they never crowd valid stamps out of the cap.
        val distinct = LinkedHashSet<String>()
        var scanned = 0
        for (entry in raw.orEmpty()) {
            if (scanned >= MAX_ID_LIST_SCAN) break
            scanned++
            val stamp = boundedTrimmedOrNull(
                entry as? String, MAX_PADDED_ID_CHARS
            )?.takeIf { it.isNotEmpty() && it.length <= 64 }
                ?: continue
            distinct += stamp
        }
        return distinct.toList().takeLast(MAX_STATS_PUSH_STAMPS)
    }

    /**
     * Round 19 Area B P2-1 (client self-heal): the cloud
     * row REGRESSED below the last-synced baseline with
     * no stamp advance. A legit push by this account
     * (another device included) always stamps
     * max(base, local)+1, so counted fields below the
     * baseline at-or-below the baseline stamp cannot be
     * this account's own write — it is a forged/deflated
     * row (pre-rules-deploy) or a deleted row (the
     * synthesized zero). The delta math would apply the
     * victim's delta onto the forged base and persist
     * the deflation forever; the stats transaction
     * instead restores the row absolute (see
     * forgeHealedMemberCounts). A forge that also bumps
     * updatedAtMillis is indistinguishable from another
     * device's manual reduction — the rules guard is the
     * root fix there; this heal covers the rows already
     * forged without a stamp bump.
     */
    internal fun cloudRowRegressedVsBaseline(
        baseMember: GroupMemberProgress?,
        baseline: GroupMemberProgress?
    ): Boolean {
        if (baseMember == null || baseline == null) return false
        if (baseMember.updatedAtMillis > baseline.updatedAtMillis) {
            return false
        }
        return baseMember.lifetimeTotalCount <
                baseline.lifetimeTotalCount ||
            (baseMember.todayDateKey == baseline.todayDateKey &&
                baseMember.todayCount < baseline.todayCount) ||
            (baseMember.weeklyDateKey == baseline.weeklyDateKey &&
                baseMember.weeklyCount < baseline.weeklyCount)
    }

    /**
     * Round 19 P2-1: the absolute counts a regressed row
     * restores to. A local row NEWER than the baseline is
     * this phone's live intent (taps or a manual
     * reduction) and wins outright; otherwise the local
     * row may itself have adopted the forged values, so
     * each field restores to at least the baseline truth
     * (today/weekly only within the same period key).
     */
    /**
     * Round 20 Area B P2: the cloud row differs from the
     * last-synced baseline WITHOUT a stamp advance — in
     * EITHER direction. Round 19 healed only regression
     * (deflation); an INFLATED row at-or-below the baseline
     * stamp persisted the same way (delta applied on top,
     * baseline advanced onto the forged row), as did a
     * backdated/erased joinedAtMillis, a forged
     * statsPushStamps list and a forged display name. A
     * legit push by this account (another device included)
     * always stamps max(base, local)+1 and appends its push
     * stamp, so any counted-field / joinedAt / stamps /
     * name difference at-or-below the baseline stamp cannot
     * be this account's own write. Legacy baselines without
     * joinedAt/stamps/name skip those three checks. A
     * stamp-advanced forge stays indistinguishable from
     * another device's write — the rules changed-row guard
     * is the root fix there.
     */
    internal fun cloudRowForgedVsBaseline(
        baseMember: GroupMemberProgress?,
        baseline: GroupMemberProgress?
    ): Boolean {
        if (baseMember == null || baseline == null) return false
        if (baseMember.statsRowSynthesized) {
            // Row deleted: synthesized zero against a
            // baseline that had counts — or known identity
            // (Round 21 F5: stamps/joinedAt/name alone made
            // the materialize write drop the baseline stamp
            // list, since the un-forged path copies the
            // synthesized row's empty stamps).
            return baseline.lifetimeTotalCount > 0L ||
                baseline.todayCount > 0L ||
                baseline.weeklyCount > 0L ||
                baseline.statsPushStamps.isNotEmpty() ||
                baseline.joinedAtMillis > 0L ||
                baseline.displayName.isNotBlank()
        }
        if (baseMember.updatedAtMillis > baseline.updatedAtMillis) {
            return false
        }
        return baseMember.lifetimeTotalCount !=
                baseline.lifetimeTotalCount ||
            baseMember.todayCount != baseline.todayCount ||
            baseMember.todayDateKey != baseline.todayDateKey ||
            baseMember.weeklyCount != baseline.weeklyCount ||
            baseMember.weeklyDateKey != baseline.weeklyDateKey ||
            (baseline.joinedAtMillis > 0L &&
                baseMember.joinedAtMillis != baseline.joinedAtMillis) ||
            (baseline.statsPushStamps.isNotEmpty() &&
                baseMember.statsPushStamps != baseline.statsPushStamps) ||
            (baseline.displayName.isNotBlank() &&
                baseMember.displayName != baseline.displayName)
    }

    internal fun forgeHealedMemberCounts(
        local: GroupMemberProgress,
        baseline: GroupMemberProgress
    ): Triple<Long, Long, Long> {
        if (local.updatedAtMillis > baseline.updatedAtMillis) {
            return Triple(
                local.lifetimeTotalCount,
                local.todayCount,
                local.weeklyCount
            )
        }
        // Round 20 Area B P2: baseline EXACT, not max — the
        // local row may have adopted an INFLATED forged row,
        // and max(local, baseline) persisted the inflation.
        // Round 21 Area B F5: a newer period key than the
        // baseline's does NOT let its count stand up to the
        // lifetime — an unadvanced local row is adopted,
        // not this phone's intent (real new-day taps stamp
        // newer and win outright above), so a forged
        // today=999 against lifetime=1000 persisted 999.
        // The period count caps at the baseline PERIOD
        // truth (baseline today/weekly), never lifetime.
        return Triple(
            baseline.lifetimeTotalCount,
            when {
                local.todayDateKey == baseline.todayDateKey ->
                    baseline.todayCount
                local.todayDateKey > baseline.todayDateKey ->
                    minOf(
                        local.todayCount,
                        baseline.todayCount,
                        baseline.lifetimeTotalCount
                    )
                else -> 0L
            },
            when {
                local.weeklyDateKey == baseline.weeklyDateKey ->
                    baseline.weeklyCount
                local.weeklyDateKey > baseline.weeklyDateKey ->
                    minOf(
                        local.weeklyCount,
                        baseline.weeklyCount,
                        baseline.lifetimeTotalCount
                    )
                else -> 0L
            }
        )
    }

    /**
     * Round 20 Area B P3: may the history mirror confirm
     * aggregates against [member] and cap the history doc
     * to them? Never from a synthesized row, and never
     * from a ZERO materialized row when history days exist
     * but this phone has no baseline proving the zero —
     * that zero may be a just-materialized absence-of-row
     * (name "Friend", joinedAt lost) while the doc holds
     * the member's real days; confirming wiped them.
     */
    internal fun historyAggregatesConfirmable(
        member: GroupMemberProgress?,
        docTotal: Long,
        hasBaseline: Boolean
    ): Boolean =
        member != null && !member.statsRowSynthesized &&
            (hasBaseline || member.lifetimeTotalCount > 0L ||
                docTotal <= 0L)

    /**
     * Round 20 Area B P3: a synthesized zero base row with
     * a synthesized zero local row, no baseline, no known
     * name and no joinedAt must NOT materialize — writing
     * that "Friend"/0 row manufactures proven-zero
     * aggregates the mirror then caps history against.
     * Materialize once identity/counts/baseline exist.
     */
    internal fun synthesizedMaterializeSkipped(
        baseMember: GroupMemberProgress?,
        member: GroupMemberProgress,
        hasBaseline: Boolean
    ): Boolean =
        baseMember != null && baseMember.statsRowSynthesized &&
            member.statsRowSynthesized &&
            member.lifetimeTotalCount <= 0L &&
            member.todayCount <= 0L && member.weeklyCount <= 0L &&
            !hasBaseline && member.joinedAtMillis <= 0L &&
            (member.displayName.isBlank() ||
                member.displayName == "Friend")

    /**
     * Round 19 Area B P3-3: zero-delta verdict for the
     * stats transaction. A SYNTHESIZED base row (uid in
     * memberIds, no members[] row) is never no-delta:
     * skipping the write left the row unmaterialized
     * forever, and sanitizeGroupMemberDays leaves a
     * synthesized row's history UNCAPPED (leaked personal
     * days display in full). The member's own zero-delta
     * sync materializes the capped row. A regressed
     * (forged) base likewise always writes the restore.
     */
    internal fun statsPushNoDelta(
        baseMember: GroupMemberProgress?,
        member: GroupMemberProgress,
        newLifetime: Long,
        newToday: Long,
        newWeekly: Long,
        cloudRowRegressed: Boolean
    ): Boolean =
        baseMember != null &&
            !baseMember.statsRowSynthesized &&
            !cloudRowRegressed &&
            member.displayName == baseMember.displayName &&
            newLifetime == baseMember.lifetimeTotalCount &&
            member.todayDateKey == baseMember.todayDateKey &&
            newToday == baseMember.todayCount &&
            member.weeklyDateKey == baseMember.weeklyDateKey &&
            newWeekly == baseMember.weeklyCount

    internal fun statsPushCommittedOnServer(
        serverMember: GroupMemberProgress?,
        attempted: GroupMemberProgress?
    ): Boolean =
        serverMember != null && attempted != null &&
            serverMember.lifetimeTotalCount == attempted.lifetimeTotalCount &&
            serverMember.todayCount == attempted.todayCount &&
            serverMember.todayDateKey == attempted.todayDateKey &&
            serverMember.weeklyCount == attempted.weeklyCount &&
            serverMember.weeklyDateKey == attempted.weeklyDateKey

    /**
     * Round 13 Area B P1: proof THIS push's delta landed.
     * Round 12's at-or-beyond test was direction-blind: a
     * REDUCTION (baseline 1000, local 900, attempted 900)
     * read an unchanged server (1000 >= 900) as landed,
     * cleared dirty, and the reduction never reached the
     * cloud; a foreign push beyond a positive attempted
     * value likewise "proved" a delta that never landed,
     * and the baseline advanced past it. Beyond is never
     * proof. Only two things prove the commit:
     * - the push's unique stamp is on the server row (the
     *   transaction appends it; later foreign pushes keep
     *   the bounded stamp list, so proof survives them), or
     * - an EXACT counted-field match (pre-stamp rows /
     *   zero-delta pushes, where the server already holds
     *   exactly the attempted values).
     * Anything else keeps the dirty flag and retries; the
     * transaction recomputes the delta from the fresh cloud
     * base against the unmoved baseline.
     */
    internal fun statsPushDeltaAlreadyIncluded(
        serverMember: GroupMemberProgress?,
        attempted: GroupMemberProgress?
    ): Boolean {
        if (serverMember == null || attempted == null) return false
        val attemptedStamp = attempted.statsPushStamps.lastOrNull()
        if (!attemptedStamp.isNullOrBlank() &&
            attemptedStamp in serverMember.statsPushStamps
        ) {
            return true
        }
        return statsPushCommittedOnServer(serverMember, attempted)
    }

    /**
     * Re-read the group doc from the SERVER (a cached read
     * could only show the old values) in NonCancellable, so a
     * genuine cancellation cannot interrupt the check either.
     * Returns the verified group only when the pushed member
     * matches exactly; null when the commit did not land or
     * the check itself could not complete.
     */
    private suspend fun verifyStatsPushCommitted(
        db: FirebaseFirestore,
        groupId: String,
        member: GroupMemberProgress,
        attempted: GroupMemberProgress?
    ): GroupItem? {
        if (attempted == null || !isValidFirestoreId(groupId)) {
            return null
        }
        val verified = runCatching {
            withContext(NonCancellable) {
                withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                    db.collection("groups").document(groupId)
                        .get(Source.SERVER).await()
                }?.takeIf { it.exists() }
                    ?.let { parseFirestoreGroupDoc(it.id, it.data) }
            }
        }.getOrNull() ?: return null
        val serverMember = verified.members
            .firstOrNull { it.userId == member.userId }
        // Round 13 Area B P1: stamp-or-exact proof only —
        // at-or-beyond falsely "landed" reductions and
        // foreign deltas (see statsPushDeltaAlreadyIncluded).
        return if (statsPushDeltaAlreadyIncluded(serverMember, attempted)) {
            verified
        } else {
            null
        }
    }

    /**
     * Round 12 Area B P2-1: once a stats push has STARTED
     * it runs to completion in NonCancellable — caller
     * cancellation (closeGroupDetail, account switch)
     * before attemptedMember was set, or between commit
     * and baseline reconcile, used to abandon the push
     * with the server committed and the baseline stale:
     * the next push re-sent the same delta (double-count).
     * Cancellation while WAITING for statsPushMutex (in
     * the caller) still works — nothing has started then.
     */
    private suspend fun upsertMemberStatsTransactionBestEffort(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ): MemberStatsTxResult = withContext(NonCancellable) {
        upsertMemberStatsTransactionInner(context, groupId, member)
    }

    private suspend fun upsertMemberStatsTransactionInner(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ): MemberStatsTxResult {
        // Fix R5-S-P3-5 (Round 5): while groups cloud sync was off, this
        // only failed PERMISSION_DENIED — the flag is ON since 30 Nov 2026,
        // so the guard below is defensive only now.
        if (!GROUPS_CLOUD_SYNC_ENABLED) return MemberStatsTxResult.Failed
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(member.userId)
        ) {
            return MemberStatsTxResult.Failed
        }
        val db = firestoreOrNull(context) ?: return MemberStatsTxResult.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return MemberStatsTxResult.Failed
        // Round 12 Area B P2-3: only the member's own account
        // may push their row. "Some user signed in" let B's
        // session push A's delta, collect PERMISSION_DENIED,
        // and leave A's dirty/baseline state misjudged.
        // Failed keeps the dirty flag for A's return.
        if (authUser.uid != member.userId) return MemberStatsTxResult.Failed
        // Fix 188: the caller (pushGroupMemberSnapshotToCloud) holds
        // statsPushMutex across the snapshot read + this call, so the
        // baseline read below cannot race another push for this member.
        val baseline = readLastSyncedMember(context, groupId, member.userId)

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val groupMissing = java.util.concurrent.atomic.AtomicBoolean(false)
        val parseFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        // Fix 315 (6 Dec 2026): set inside the transaction when the
        // member is absent from the cloud base with no join pending.
        val memberGone = java.util.concurrent.atomic.AtomicBoolean(false)
        // A join that has not landed on the cloud yet is the ONLY legit
        // case for the member being absent from the cloud base — the
        // join flow marks it pending before its transaction and clears
        // it when the join lands. Read once, before the transaction,
        // so retries of the transaction lambda cannot flip it.
        // P2-4: only THIS member's pending join explains their
        // absence from the cloud base — another account's pending
        // join for the same group must not re-add a removed member.
        val hasPendingJoin = hasPendingJoinForUser(context, groupId, member.userId)
        // Round 13 P1: this push's unique stamp, appended to
        // the row inside the transaction (same stamp across
        // transaction retries — it identifies THIS push).
        val pushStamp = java.util.UUID.randomUUID().toString()
        val attemptedMember = java.util.concurrent.atomic.AtomicReference<GroupMemberProgress?>(null)
        // Round 12 Area B P2-1: NO timeout abandonment. The
        // old 8s withTimeout cancelled await() while the
        // transaction could still commit AFTER the verify
        // read — baseline stale, delta re-sent, double-count.
        // The push is NonCancellable end-to-end (wrapper
        // above) and awaits the transaction's real outcome;
        // Firestore's own retry/deadline bounds it. Failure
        // paths below still verify at-or-beyond before
        // reporting failure.
        var verifiedFromFailure = false
        val mergedGroup = try {
            db.runTransaction { tx ->
                    // Round 8 B1: reset per-attempt classification
                    // (and the timeout-verification candidate).
                    groupMissing.set(false)
                    parseFailed.set(false)
                    memberGone.set(false)
                    attemptedMember.set(null)
                    val snap = tx.get(docRef)
                    val remote = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else null
                    val base = remote ?: run {
                        if (snap.exists()) parseFailed.set(true) else groupMissing.set(true)
                        return@runTransaction null
                    }
                    val baseMember = base.members.firstOrNull { it.userId == member.userId }
                    // Fix 315 (6 Dec 2026): the member is NOT in the
                    // cloud base and no join is pending — they were
                    // removed (or left) while this phone still lists
                    // them locally with dirty taps. The old code fell
                    // through to `base.members + newMember` below and
                    // re-added them to the cloud, resurrecting the
                    // removal — and the history mirror then re-created
                    // their deleted member_history doc. Do NOT append;
                    // signal MemberGone so the caller clears the dirty
                    // flag without pushing or mirroring.
                    if (baseMember == null && !hasPendingJoin) {
                        memberGone.set(true)
                        return@runTransaction null
                    }
                    // Fix 188: delta against the baseline (seeded from
                    // the cloud base on first push, clamped ≥ 0 — see the
                    // header note). Today/weekly deltas are day/week
                    // aware: a new day/week counts the whole local value,
                    // and a stale cloud day/week is replaced, not added
                    // to. A negative delta is a genuine reduction and
                    // applies on top of the fresh base (clamped ≥ 0).
                    val seed = baseline ?: baseMember
                    val clampNonNegative = baseline == null
                    fun delta(localValue: Long, seedValue: Long): Long {
                        val d = localValue - seedValue
                        return if (clampNonNegative) d.coerceAtLeast(0L) else d
                    }
                    val dLifetime = delta(member.lifetimeTotalCount, seed?.lifetimeTotalCount ?: 0L)
                    // Round 12 Area B P3-5: lifetime invariant
                    // on the cloud row too.
                    var newLifetime = ((baseMember?.lifetimeTotalCount ?: 0L) + dLifetime)
                        .coerceIn(0L, MAX_GROUP_LIFETIME_COUNT)
                    val dToday = if (member.todayDateKey == (seed?.todayDateKey ?: "")) {
                        delta(member.todayCount, seed?.todayCount ?: 0L)
                    } else {
                        member.todayCount
                    }
                    // Round 18 Area B P3-4: cap today/weekly at
                    // MAX_GROUP_DAY_COUNT like lifetime above
                    // and every local path — a delta over a
                    // near-cap cloud base wrote >100M rows the
                    // parse/ledger bounds then dropped.
                    var newToday = if (baseMember?.todayDateKey == member.todayDateKey) {
                        ((baseMember?.todayCount ?: 0L) + dToday)
                            .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    } else {
                        member.todayCount.coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    }
                    val dWeekly = if (member.weeklyDateKey == (seed?.weeklyDateKey ?: "")) {
                        delta(member.weeklyCount, seed?.weeklyCount ?: 0L)
                    } else {
                        member.weeklyCount
                    }
                    var newWeekly = if (baseMember?.weeklyDateKey == member.weeklyDateKey) {
                        ((baseMember?.weeklyCount ?: 0L) + dWeekly)
                            .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    } else {
                        member.weeklyCount.coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    }
                    // Round 19 Area B P2-1: forged/deflated
                    // cloud row (regression vs baseline, no
                    // stamp advance) — restore absolute
                    // instead of applying the delta onto the
                    // forged base, which persisted it.
                    // Round 20 Area B P2: forged in EITHER
                    // direction (inflation included), plus
                    // joinedAt/stamps/name — restore absolute
                    // instead of applying the delta onto the
                    // forged base and advancing the baseline
                    // onto it.
                    val cloudRowRegressed =
                        cloudRowForgedVsBaseline(baseMember, baseline)
                    if (cloudRowRegressed && baseline != null) {
                        val healed = forgeHealedMemberCounts(
                            member, baseline
                        )
                        newLifetime = healed.first
                            .coerceIn(0L, MAX_GROUP_LIFETIME_COUNT)
                        newToday = healed.second
                            .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                        newWeekly = healed.third
                            .coerceIn(0L, MAX_GROUP_DAY_COUNT)
                    }
                    // Round 32 Area B F1: every stamp in
                    // this payload clamps to the rules
                    // window. The old max(base, local) + 1
                    // perpetuated a future-clock local
                    // stamp (denied until real time caught
                    // up); beyond-window stamps re-stamp
                    // to now — rules judge stamps against
                    // server time, not the stored stamp,
                    // so the backwards stamp lands and
                    // the delta (count-based) is exact.
                    val txNowMillis = System.currentTimeMillis()
                    val rawMemberStamp = maxOf(
                        baseMember?.updatedAtMillis ?: 0L,
                        member.updatedAtMillis
                    )
                    val rawJoinedAtMillis = when {
                        cloudRowRegressed && baseline != null &&
                            baseline.joinedAtMillis > 0L ->
                            baseline.joinedAtMillis
                        member.joinedAtMillis > 0L ->
                            member.joinedAtMillis
                        baseMember != null &&
                            baseMember.joinedAtMillis > 0L ->
                            baseMember.joinedAtMillis
                        else -> baseline?.joinedAtMillis ?: 0L
                    }
                    val newMember = member.copy(
                        // Round 5 P1: this write lands a REAL row
                        // in the cloud doc, whatever the local
                        // row's provenance was.
                        statsRowSynthesized = false,
                        // Round 20 Area B P2/P3: known name
                        // survives a synthesized "Friend" local
                        // row / forged name adoption — baseline
                        // name wins unless this phone's row is
                        // newer (a real rename intent).
                        displayName = when {
                            baseline != null &&
                                baseline.displayName.isNotBlank() &&
                                member.updatedAtMillis <=
                                    baseline.updatedAtMillis ->
                                baseline.displayName
                            member.displayName.isNotBlank() &&
                                member.displayName != "Friend" ->
                                member.displayName
                            baseline != null &&
                                baseline.displayName.isNotBlank() ->
                                baseline.displayName
                            baseMember != null &&
                                baseMember.displayName.isNotBlank() &&
                                baseMember.displayName != "Friend" ->
                                baseMember.displayName
                            else -> member.displayName
                        },
                        // P2-10: joinedAt survives the stats push —
                        // a local row without it (legacy) must not
                        // erase the cloud row's join date.
                        // Round 20 P2: a forged backdated/erased
                        // joinedAt restores the baseline's.
                        // Round 32 Area B F1: clamped to the
                        // rules window (rawJoinedAtMillis).
                        joinedAtMillis = clampStampToRulesWindow(
                            rawJoinedAtMillis, txNowMillis
                        ),
                        lifetimeTotalCount = newLifetime,
                        todayCount = newToday,
                        todayDateKey = member.todayDateKey,
                        weeklyCount = newWeekly,
                        weeklyDateKey = member.weeklyDateKey,
                        // Round 32 Area B F1: monotonic +1
                        // inside the window, now beyond it
                        // (see tapResolvedNowMillis).
                        updatedAtMillis = tapResolvedNowMillis(
                            rawMemberStamp, txNowMillis
                        ),
                        // Round 13 P1: append this push's stamp
                        // to the CLOUD base's list (bounded) —
                        // proof of landing that survives later
                        // foreign pushes appending their own.
                        // Round 20 P2: a forged stamp list is
                        // replaced by the baseline's, never
                        // carried forward.
                        statsPushStamps = (
                            (if (cloudRowRegressed && baseline != null) {
                                baseline.statsPushStamps
                            } else {
                                baseMember?.statsPushStamps ?: emptyList()
                            }) + pushStamp
                            ).takeLast(MAX_STATS_PUSH_STAMPS),
                        rawFirestoreRow = null
                    )
                    attemptedMember.set(newMember)
                    // Fix 322 Step 6: zero-delta — the local member
                    // already matches the cloud base on every counted
                    // field (a forced flush with nothing new, e.g. open
                    // / close / manual refresh). Skip the write: a
                    // whole-doc rewrite just to bump updatedAtMillis.
                    // Return the base so the caller still reconciles the
                    // baseline and clears the dirty flag — the server
                    // already holds exactly what we would have pushed.
                    // (Display name is compared too: a rename IS data
                    // and must still land.)
                    // Round 19 P3-3/P2-1: a synthesized base
                    // row materializes and a regressed row
                    // restores even at zero delta (see
                    // statsPushNoDelta).
                    val noDelta = synthesizedMaterializeSkipped(
                        baseMember, member, baseline != null
                    ) || statsPushNoDelta(
                        baseMember, member,
                        newLifetime, newToday, newWeekly,
                        cloudRowRegressed
                    )
                    if (noDelta) {
                        attemptedMember.set(baseMember)
                        return@runTransaction base
                    }
                    // Fix 138 (Round 9 L1-P1-2 — PROVEN live 1 Dec 01:0x
                    // PKT with a pure-reorder write as the owner: 403
                    // PERMISSION_DENIED): the old
                    // filterNot().plus(member) moved the caller to the END
                    // of the members list, so memberIds changed order and
                    // the rules' groupMemberStatsUpdate() denied EVERY
                    // push — memberIds must equal exactly, and the
                    // affected-keys whitelist has no memberIds. The owner
                    // (first in the list) could never land a count; only
                    // the last member's push ever succeeded. Replace the
                    // caller's entry IN PLACE so the order — and
                    // memberIds — never change.
                    val updatedMembers = if (base.members.any { it.userId == member.userId }) {
                        base.members.map { if (it.userId == member.userId) newMember else it }
                    } else {
                        base.members + newMember
                    }
                    val newServerSum = updatedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
                    val updated = base.copy(
                        // P1-4: healed owners/creator on every tx write.
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = base.effectiveOwnerUserIds(),
                        members = updatedMembers,
                        serverTotalCount = newServerSum,
                        // Round 32 Area B F1: group stamp
                        // clamps to the rules window too.
                        updatedAtMillis = clampStampToRulesWindow(
                            maxOf(
                                base.updatedAtMillis,
                                newMember.updatedAtMillis
                            ),
                            txNowMillis
                        )
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
        } catch (e: TimeoutCancellationException) {
            // Fix 188: the 8 s timeout can fire after the commit landed
            // but before await() returned — treating that as failure
            // would re-send the same delta and double-count (the same
            // hole Fix 185 closed for main counts). Re-read the doc once
            // from the SERVER (a cached read could only show the old
            // values), in NonCancellable so a genuine cancellation
            // cannot interrupt the check either: an exact match on the
            // pushed member means the commit landed.
            val verified = verifyStatsPushCommitted(
                db, groupId, member, attemptedMember.get()
            )
            if (verified != null) {
                verifiedFromFailure = true
                lastMemberStatsError = null
                verified
            } else {
                lastMemberStatsError = "Group sync timed out — will retry automatically."
                Log.w(LOG_TAG, "Group $groupId stats push timed out", e)
                null
            }
        } catch (e: FirebaseFirestoreException) {
            // Round 12 Area B P2-1: verify before failing —
            // DEADLINE_EXCEEDED / ABORTED can surface after
            // the commit landed (or another device pushed
            // past it). At-or-beyond on the server means the
            // delta is included; reconcile instead of
            // re-sending it next flush.
            val verified = verifyStatsPushCommitted(
                db, groupId, member, attemptedMember.get()
            )
            if (verified != null) {
                verifiedFromFailure = true
                lastMemberStatsError = null
                verified
            } else {
            // Fix 151 (Round 10 L1-P2-3a): Fix 138 already logged the
            // Firestore error code — but the surfaced message hid it.
            // Carry the code in the message too, so a PERMISSION_DENIED
            // from the rules (exactly-one-member-changes) is told apart
            // from a timeout or an offline failure at a glance.
            lastMemberStatsError = when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    "Group sync was rejected by the server (${e.code}) — will retry automatically."
                FirebaseFirestoreException.Code.UNAVAILABLE ->
                    "No connection (${e.code}) — group sync will retry when online."
                FirebaseFirestoreException.Code.ABORTED,
                FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
                    "Group sync conflict (${e.code}) — will retry automatically."
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
                    "Group sync timed out (${e.code}) — will retry automatically."
                else -> "Group sync failed (${e.code}) — will retry automatically."
            }
            Log.w(LOG_TAG, "Group $groupId stats push failed (${e.code})", e)
            null
            }
        } catch (e: CancellationException) {
            // Round 11 Area B P2-1: cancelling an in-flight
            // push (closeGroupDetail cancels the flush job)
            // used to rethrow with no commit check — the
            // transaction could still commit on the server,
            // the baseline stayed stale, and the next push
            // re-sent the same delta (double-count). Same
            // verify-reconcile as the timeout path, in
            // NonCancellable, then rethrow so the caller
            // still sees its cancellation. No attempted row
            // (cancelled before the tx wrote) = nothing could
            // have committed, plain rethrow.
            val attempted = attemptedMember.get()
            if (attempted != null) {
                val verified = verifyStatsPushCommitted(
                    db, groupId, member, attempted
                )
                val verifiedMember = verified?.members
                    ?.firstOrNull { it.userId == member.userId }
                if (verified != null && verifiedMember != null &&
                    !deletionBlocked(context, member.userId)
                ) {
                    withContext(NonCancellable) {
                        writeLastSyncedMemberVerified(
                            context, groupId, verifiedMember
                        )
                        upsertRemoteGroupLocally(
                            context, verified,
                            pushedSnapshotMember = member
                        )
                    }
                    lastMemberStatsError = null
                }
            }
            throw e
        } catch (e: Exception) {
            // Round 12 Area B P2-1: generic exceptions verify
            // too — the old path reported failure with no
            // commit check, so a landed commit double-counted
            // on the retry.
            val verified = verifyStatsPushCommitted(
                db, groupId, member, attemptedMember.get()
            )
            if (verified != null) {
                verifiedFromFailure = true
                lastMemberStatsError = null
                verified
            } else {
                lastMemberStatsError =
                    "Group sync failed — will retry automatically."
                Log.w(LOG_TAG, "Group $groupId stats push failed", e)
                null
            }
        }

        if (mergedGroup != null) {
            val mergedMember = mergedGroup.members.firstOrNull { it.userId == member.userId }
            if (mergedMember != null) {
                // Fix 188: reconcile in NonCancellable (Fix 185's
                // pattern) — once the commit has landed, the baseline
                // write and the local merge must complete, or the next
                // push re-sends the same delta and double-counts.
                withContext(NonCancellable) {
                    // Round 12 P2-1: a failure-path verified
                    // server row advances the baseline
                    // unconditionally (stamp guard bypass).
                    // Round 20 Area B P3: never advance the
                    // baseline onto a synthesized zero row
                    // (materialize-skip path returns the base).
                    if (!mergedMember.statsRowSynthesized) {
                        // Round 32 Area B F1: a baseline
                        // still carrying a beyond-window
                        // future stamp (written before a
                        // clock correction) is poison:
                        // writeLastSyncedMemberIfNewer
                        // would refuse this push's
                        // correctly re-stamped (backwards)
                        // advance and the delta would
                        // re-send (double-count), while
                        // the verified writer's raised
                        // stamp would trip the forge
                        // check on the next push. The
                        // merged row is this push's
                        // committed outcome, so drop the
                        // poisoned baseline and advance
                        // onto it fresh (a death between
                        // the two writes seeds from the
                        // cloud base, never double-counts).
                        // A baseline newer only within the
                        // window (another device's small
                        // skew) keeps the existing guard.
                        val currentBaseline =
                            readLastSyncedMember(
                                context, groupId,
                                mergedMember.userId
                            )
                        if (currentBaseline != null &&
                            currentBaseline.updatedAtMillis >
                            System.currentTimeMillis() +
                            GROUP_STAMP_FUTURE_WINDOW_MILLIS &&
                            currentBaseline.updatedAtMillis >
                            mergedMember.updatedAtMillis
                        ) {
                            clearLastSyncedMember(
                                context, groupId,
                                mergedMember.userId
                            )
                        }
                        if (verifiedFromFailure) {
                            writeLastSyncedMemberVerified(
                                context, groupId, mergedMember
                            )
                        } else {
                            writeLastSyncedMemberIfNewer(
                                context, groupId, mergedMember
                            )
                        }
                    }
                    // Round 10 Area B P1-1: this merge-back is
                    // NOT a listener merge — the pushed row must
                    // win over the still-set dirty flag, or the
                    // registry keeps the pre-push row forever.
                    upsertRemoteGroupLocally(
                        context, mergedGroup,
                        pushedSnapshotMember = member
                    )
                }
                lastMemberStatsError = null
                return MemberStatsTxResult.Pushed(mergedGroup, mergedMember)
            }
            // The member is gone from the merged doc (removed mid-push):
            // nothing left to sync for it.
            lastMemberStatsError = null
            return MemberStatsTxResult.GroupMissing
        } else if (memberGone.get()) {
            // Fix 315: removed from the cloud group with no join
            // pending — there is nothing to sync to. Drop the delta
            // baseline (same as GroupMissing) so a later rejoin starts
            // clean; the caller clears the dirty flag without pushing
            // or mirroring history.
            clearLastSyncedMember(context, groupId, member.userId)
            lastMemberStatsError = null
            return MemberStatsTxResult.MemberGone
        } else if (groupMissing.get()) {
            // Fix 127 (Round 8 S-P3-3): the group is gone on the server
            // (deleted elsewhere) — there is nothing to sync to. Report
            // done so the dirty id clears and the tap counter can reset
            // instead of retrying a dead id forever; the next refresh
            // removes the stale local copy. (Same contract as
            // pushGroupMemberSnapshotToCloud: missing group = done.)
            clearLastSyncedMember(context, groupId, member.userId)
            lastMemberStatsError = null
            return MemberStatsTxResult.GroupMissing
        } else {
            if (parseFailed.get() && lastMemberStatsError == null) {
                lastMemberStatsError = "Could not read the group from the server — will retry automatically."
            }
            return MemberStatsTxResult.Failed
        }
    }

    // Round 2 Area B P2-7: classified removal — a demoted owner's
    // removal of another member is void (NotOwnerInCloud: rollback
    // + clear pending), not a transient failure retrying forever.
    internal sealed interface MemberRemoveOutcome {
        data object Removed : MemberRemoveOutcome
        data class NotOwnerInCloud(val cloudGroup: GroupItem) : MemberRemoveOutcome
        data object Denied : MemberRemoveOutcome
        data object Failed : MemberRemoveOutcome
    }

    /** Round 8 B1: success first (see classifyOwnerWriteOutcome). */
    internal fun classifyMemberRemoveOutcome(
        succeeded: Boolean,
        notOwner: GroupItem?,
        deniedByServer: Boolean = false
    ): MemberRemoveOutcome = when {
        succeeded -> MemberRemoveOutcome.Removed
        notOwner != null -> MemberRemoveOutcome.NotOwnerInCloud(notOwner)
        deniedByServer -> MemberRemoveOutcome.Denied
        else -> MemberRemoveOutcome.Failed
    }

    private suspend fun removeMemberInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        userId: String,
        nowMillis: Long,
        // Round 13 P2: the acting account (self-leave: the
        // target; owner-removal: the owner), rechecked on
        // every transaction retry. Defaults to the target.
        actorUserId: String = userId
    ): MemberRemoveOutcome {
        // Round 13 P3: malformed ids never reach document()
        // (group doc AND the history subdoc).
        if (!isValidFirestoreId(groupId) ||
            !isValidFirestoreId(userId) ||
            actorUserId.isBlank()
        ) {
            return MemberRemoveOutcome.Failed
        }
        val db = firestoreOrNull(context) ?: return MemberRemoveOutcome.Failed
        if (!actorStillSignedIn(actorUserId)) {
            return MemberRemoveOutcome.Failed
        }

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        // Fix 315 (6 Dec 2026): the removed member's group data goes
        // with them — their member_history doc for THIS group is
        // deleted inside the same transaction (atomic: member gone +
        // history gone together, or neither). Only this doc is ever
        // deleted here — never the member's personal Durood (user doc,
        // daily_counts, lifetime counts stay untouched).
        val historyRef = docRef.collection("member_history").document(userId)
        // NEW-5: report success so the caller only clears the pending-leave
        // flag when the cloud removal actually landed. (A missing doc means
        // the member is already gone, so the transaction completing counts
        // as success.)
        // Fix 189 (Lane C audit, 1 Dec 2026): 8 s like every other group
        // op — the 3.5 s bound fired first on slow mobile data, so a
        // leave needed more futile retries than any other group write.
        // No loss (the pending-leave flag is kept on failure), just
        // slower convergence.
        var succeeded = false
        // Round 7 Area B P2 (sole removal invite): when this
        // removal deletes the whole group (last member out),
        // its invite doc must be deleted too — pending-tracked
        // — or the code squats forever pointing at a dead
        // group. Captured inside the tx, acted on after it.
        val soleDeletedInviteCode =
            java.util.concurrent.atomic.AtomicReference<String?>(null)
        // Round 14 P2-4: the local invite code, for invite
        // cleanup when the cloud group doc is already gone
        // (its code cannot be read from the missing doc).
        val localInviteCode = getGroupById(context, groupId)
            ?.inviteCode.orEmpty()
        // Round 34 Area B F2: bound the requested now
        // once for every transaction arm — a caller
        // passing a future local stamp as nowMillis
        // (the old leave/remove shape) can no longer
        // stamp the cloud write beyond the rules
        // window; retries already pass a fresh now.
        val txNowMillis = boundedGroupWriteNowMillis(
            nowMillis, System.currentTimeMillis()
        )
        val notOwner = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val deniedByServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val actorSwitched = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatchingCancellable {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    // Round 8 B1: reset per-attempt classification.
                    soleDeletedInviteCode.set(null)
                    notOwner.set(null)
                    // Round 13 P2: account-switch fence per retry.
                    if (!actorStillSignedIn(actorUserId)) {
                        actorSwitched.set(true)
                        return@runTransaction false
                    }
                    val snap = tx.get(docRef)
                    if (!snap.exists()) {
                        // Round 14 Area B P2-4: missing group —
                        // the member is gone, but their
                        // member_history subdoc and the invite
                        // doc are ORPHANS (subcollections never
                        // cascade). The old success-without-
                        // writing stranded both forever. Own
                        // history is deletable under the orphan
                        // rules arm; another member's history
                        // under a missing group cannot be
                        // proven the actor's to delete, so only
                        // the invite cleanup (any signed-in
                        // cleanup once the group is gone) runs.
                        if (actorUserId == userId) {
                            tx.delete(historyRef)
                        }
                        soleDeletedInviteCode.set(
                            localInviteCode.takeIf { it.isNotBlank() }
                        )
                        return@runTransaction true
                    }
                    val base = parseFirestoreGroupDoc(snap.id, snap.data)
                        ?: return@runTransaction false
                    // Adversarial trace fix (15 Dec 2026): the member
                    // is already absent from the cloud base (the
                    // original leave/removal landed, only the flag
                    // survived) — succeed WITHOUT rewriting the
                    // group doc (the rules denied a no-op rewrite
                    // and the pending flag retried forever).
                    // Round 14 P2-4: still delete the orphaned
                    // history doc in the same transaction (own
                    // doc, or an owner's removal) — the old
                    // bare success stranded it. The invite stays
                    // while the group lives with members.
                    if (base.members.none { it.userId == userId }) {
                        if (actorUserId == userId ||
                            actorUserId in base.effectiveOwnerUserIds()
                        ) {
                            tx.delete(historyRef)
                        }
                        // Round 20 Area B P1: an owner-remove
                        // retry whose original removal landed
                        // without recording revocation (old
                        // client) records it now — owner arm.
                        // Self-leave never adds self.
                        if (actorUserId != userId &&
                            actorUserId in base.effectiveOwnerUserIds() &&
                            base.members.isNotEmpty() &&
                            userId !in base.removedUserIds
                        ) {
                            tx.set(
                                docRef,
                                toFirestoreMap(
                                    // Round 34 Area B F2:
                                    // healed + bounded
                                    // stamp, never
                                    // future base + 1.
                                    healedGroupForRemovalWrite(
                                        base, txNowMillis
                                    ).copy(
                                        creatorUserId =
                                            healedCreatorUserId(base),
                                        ownerUserIds =
                                            base.effectiveOwnerUserIds(),
                                        removedUserIds =
                                            appendedRemovedUserIds(
                                                base.removedUserIds, userId
                                            ),
                                        rawExtraMemberRows =
                                            base.rawExtraMemberRows
                                                .filterNot {
                                                    (it as? Map<*, *>)
                                                        ?.get("userId") ==
                                                        userId
                                                }
                                    )
                                )
                            )
                        }
                        if (base.members.isEmpty() &&
                            actorUserId == base.creatorUserId
                        ) {
                            // Empty shell + its creator: the
                            // group and invite go too.
                            tx.delete(docRef)
                            soleDeletedInviteCode.set(base.inviteCode)
                        }
                        return@runTransaction true
                    }
                    // P2-7: removing ANOTHER member needs ownership
                    // in the cloud base; a demoted actor's removal
                    // is void, classified distinctly.
                    if (actorUserId != userId &&
                        actorUserId !in base.effectiveOwnerUserIds()
                    ) {
                        notOwner.set(base)
                        return@runTransaction false
                    }
                    val remaining = base.members.filterNot { it.userId == userId }
                    if (remaining.isEmpty()) {
                        // Last member out — delete the group instead of
                        // leaving an ownerless empty doc behind.
                        // Fix 315: their member_history doc goes with
                        // them, in the same transaction (a parent-doc
                        // delete never deletes its subcollections).
                        tx.delete(historyRef)
                        tx.delete(docRef)
                        soleDeletedInviteCode.set(base.inviteCode)
                        return@runTransaction true
                    }
                    // Groups sync (30 Nov 2026): the leave used to drop the
                    // member but keep the CLOUD owners stale — a last owner
                    // leaving left the cloud doc owned by a non-member, and
                    // the next merge could flip ownership back. Hand the
                    // ownership over inside the same transaction, from the
                    // cloud base (same rule as the local leave: earliest
                    // remaining member becomes owner when the last one left).
                    // P1-3: creator transfers whenever the creator
                    // goes (demoted included) — rules require the
                    // incoming creator to be in memberIds.
                    val (txOwners, txCreator) = resolveOwnersAndCreatorAfterRemoval(
                        remainingMembers = remaining,
                        currentOwners = base.effectiveOwnerUserIds(),
                        currentCreatorUserId = base.creatorUserId,
                        removedUserId = userId
                    )
                    // Round 34 Area B F2: healed + bounded
                    // stamp (see healedGroupForRemovalWrite).
                    val updated = healedGroupForRemovalWrite(
                        base, txNowMillis
                    ).copy(
                        members = remaining,
                        ownerUserIds = txOwners,
                        creatorUserId = txCreator,
                        // Round 20 Area B P1: owner-removal
                        // adds the target to the revocation
                        // list; self-leave carries it
                        // unchanged (never adds self). The
                        // departing member's verbatim extra
                        // rows go with them.
                        removedUserIds = if (actorUserId != userId) {
                            appendedRemovedUserIds(
                                base.removedUserIds, userId
                            )
                        } else {
                            cappedRemovedUserIds(base.removedUserIds)
                        },
                        rawExtraMemberRows = base.rawExtraMemberRows
                            .filterNot {
                                (it as? Map<*, *>)?.get("userId") ==
                                    userId
                            },
                        serverTotalCount = remaining.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
                    )
                    // Fix 315: the removed member's member_history doc
                    // for this group is deleted in the same transaction
                    // as the members[] drop (atomic together-or-neither).
                    tx.delete(historyRef)
                    tx.set(docRef, toFirestoreMap(updated))
                    true
                }.await()?.let { succeeded = it }
            }
        }.onFailure { err ->
            if ((err as? FirebaseFirestoreException)?.code ==
                FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                deniedByServer.set(true)
            }
            Log.i(LOG_TAG, "Group $groupId leave deferred (${err.message})")
        }
        // Round 21 Area B F1: a self-leave denied because
        // the actor was already owner-REMOVED (group get
        // denies only removed uids) is already gone from
        // the cloud membership — Removed, not a Denied
        // pending-leave loop / account-delete abort. The
        // own history doc stays deletable by its owner
        // (rules arm), so clean it up best-effort. A
        // denial while still a member (guard/write rules)
        // keeps the Denied classification.
        if (!succeeded && deniedByServer.get() &&
            actorUserId == userId &&
            !actorSwitched.get() &&
            provenRemovedFromGroup(context, groupId, actorUserId)
        ) {
            runCatchingCancellable {
                withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                    historyRef.delete().await()
                }
            }
            return MemberRemoveOutcome.Removed
        }
        // Round 13 P2: NotOwner/Denied under a switched
        // account downgrade to Failed (pending removal
        // stays for the actor); Removed stands.
        val outcome = if (!succeeded &&
            (actorSwitched.get() || !actorStillSignedIn(actorUserId))
        ) {
            MemberRemoveOutcome.Failed
        } else {
            classifyMemberRemoveOutcome(
                succeeded = succeeded,
                notOwner = notOwner.get(),
                deniedByServer = deniedByServer.get()
            )
        }
        if (outcome == MemberRemoveOutcome.Removed) {
            soleDeletedInviteCode.get()?.takeIf { it.isNotBlank() }?.let { code ->
                // Pending-tracked inside; a failed delete
                // retries from refresh (group gone = cleanup).
                deleteGroupInviteBestEffort(context, code, groupId, actorUserId)
            }
        }
        return outcome
    }

    internal fun mergeRemoteAndLocalGroup(
        local: GroupItem?,
        remote: GroupItem,
        // R4-B1 residual: when this group has a pending join, the local-only
        // members (the joiner) exist locally but not on the server yet. The
        // remote-newer branch used to drop them; keep them until the join
        // syncs. Defaults false so existing callers/tests are unaffected.
        preserveLocalOnlyMemberIds: Set<String> = emptySet(),
        // Fix 143 (Round 9 L2-P1-3): when this group has a pending owner
        // change, the LOCAL owner list is the intent — preserve it the
        // same way. Defaults false so existing callers/tests are
        // unaffected.
        preserveLocalOwners: Boolean = false,
        // Fix 188 (Lane C audit): when this group has unpushed local taps
        // (dirty flag set), the LOCAL member for this user is the intent
        // — adopting the remote member would overwrite taps the server
        // has never seen, and the next delta would be computed from the
        // adopted values, losing them (same class as L2-P1-3 for
        // owners). Callers pass the current uid only while the group is
        // dirty; the transaction-success merge passes null (the pushed
        // result wins). Defaults null so existing callers/tests are
        // unaffected.
        preserveLocalMemberUserId: String? = null,
        // R12-A-P2-1 (Round 13): uids with a pending removal for this
        // group (self-leave or owner-removal — see
        // readPendingRemovedUserIdsByGroup). Their cloud copy still
        // has them until the removal retry lands, so the merge must
        // not re-add them — that is the resurrection. Defaults empty
        // so existing callers/tests are unaffected.
        pendingRemovedUserIds: Set<String> = emptySet(),
        // P2-11: pending weekly-target / target-period intent is local
        // until its cloud write lands — a remote-newer merge (another
        // member's tap bumps the cloud time) must not revert it, and a
        // cloud doc without period keys must not reset a local period.
        preserveLocalWeeklyTarget: Boolean = false,
        preserveLocalTargetPeriod: Boolean = false,
        // Round 4 Area B P3: pending rename intent is local until
        // its cloud write lands — a remote-newer merge (another
        // member's tap bumps the cloud time) must not revert the
        // name on screen while the retry still owes the new one.
        preserveLocalName: Boolean = false,
        // Round 6 Area B P2: dirty rows of ANY account on
        // this phone survive the merge (see
        // dirtyUserIdsForGroup).
        dirtyUserIds: Set<String> = emptySet(),
        // Round 10 Area B P1-1: the pre-push snapshot row when
        // this merge is the stats transaction's merge-back.
        // That member's remote row is the PUSHED result and
        // wins over dirty preservation (see
        // reconcilePushedMemberRow); every other member
        // merges as before.
        pushedSnapshotMember: GroupMemberProgress? = null,
        // Round 33 Area B F1: merge-time clock for the
        // future-stamp heal below.
        nowMillis: Long = System.currentTimeMillis()
    ): GroupItem {
        if (local == null) {
            // Round 13 Area B P2: pending-removed members
            // stay out even with no local copy — the old
            // branch adopted the remote wholesale, so a
            // removed member resurrected whenever the local
            // group was absent (registry wipe, fresh adopt)
            // while their removal retry was still owed.
            // Owners/creator heal against the REMAINING
            // members; an all-removed remote adopts as an
            // empty shell, never a resurrection.
            val remaining = remote.members.filterNot {
                it.userId in pendingRemovedUserIds
            }
            val filtered = remote.copy(
                members = remaining,
                serverTotalCount = remaining.sumOf {
                    it.lifetimeTotalCount.coerceAtLeast(0L)
                }
            )
            // P1-4: heal departed owners/creator on adoption too.
            return filtered.copy(
                ownerUserIds = filtered.effectiveOwnerUserIds(),
                creatorUserId = healedCreatorUserId(filtered)
            )
        }
        // Round 33 Area B F1: heal beyond-window local
        // group/field stamps to the cloud stamp before
        // resolvedUpdatedAt / localFieldWins judge them
        // (see mergeOutcomeGroup) — a future field stamp
        // otherwise wins its field over every legit
        // cloud edit, and the future group stamp blocks
        // celebration freshness week after week.
        val local = healedFutureGroupStamps(
            local, nowMillis,
            ceilingMillis = remote.updatedAtMillis
        )
        val localByUid = local.members.associateBy { it.userId }
        val mergedFromRemote = remote.members.filterNot { it.userId in pendingRemovedUserIds }.map { remoteMember ->
            val localMember = localByUid[remoteMember.userId]
            if (localMember != null && pushedSnapshotMember != null &&
                remoteMember.userId == pushedSnapshotMember.userId
            ) {
                // P1-1: pushed result wins; only mid-push
                // movement rides on top of it.
                reconcilePushedMemberRow(localMember, pushedSnapshotMember, remoteMember)
            } else if (localMember != null &&
                (remoteMember.userId == preserveLocalMemberUserId ||
                    remoteMember.userId in dirtyUserIds)
            ) {
                resolveMergedMemberRow(localMember, remoteMember, preserveLocal = true)
            } else if (localMember != null && localMember.updatedAtMillis > remoteMember.updatedAtMillis) {
                resolveMergedMemberRow(localMember, remoteMember, preserveLocal = true)
            } else if (localMember != null && localMember.updatedAtMillis == remoteMember.updatedAtMillis && localMember != remoteMember) {
                // A-NEW-2 (Round 11): timestamp tie with differing
                // values — the local member was written after the
                // snapshot the remote push derived from (a push stamps
                // maxOf(base, snapshot) + 1, strictly above its own
                // snapshot, so a tie can only come from a later local
                // write, e.g. a tap landing mid-push). Adopting the
                // remote would drop that tap, and the baseline would
                // then advance past it. Keep the local member; the
                // push's SYNCED-vs-PUSHED_STALE check re-pushes the
                // remainder on the next flush.
                resolveMergedMemberRow(localMember, remoteMember, preserveLocal = true)
            } else if (localMember != null) {
                resolveMergedMemberRow(localMember, remoteMember, preserveLocal = false)
            } else {
                remoteMember
            }
        }
        val remoteUids = remote.members.mapTo(mutableSetOf()) { it.userId }
        // Round 3 Area B P3-16: a local-only member survives the
        // merge ONLY while their own join is still pending. The old
        // local-newer branch unioned every local-only member back
        // in — a member removed in the cloud resurrected locally
        // whenever a local tap/rename made the local copy newer
        // than the removal. Membership truth is the remote list
        // plus owed joins, whatever the timestamps say.
        val localOnlyMembers = local.members.filter {
            it.userId !in remoteUids &&
                it.userId !in pendingRemovedUserIds &&
                it.userId in preserveLocalOnlyMemberIds
        }
        val mergedMembers = mergedFromRemote + localOnlyMembers
        // Round 6 P3: never adopt an empty merged group over
        // a live local copy (see mergeOutcomeGroup).
        if (mergedMembers.isEmpty() && local.members.isNotEmpty()) return local
        val summed = mergedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        // Round 3 Area B P2-11: recompute always — the stored
        // serverTotalCount is never trusted (see effectiveGroupTotal).
        val resolvedServerTotal = summed
        val resolvedUpdatedAt = maxOf(remote.updatedAtMillis, local.updatedAtMillis)
        // Round 14 Area B P3-6: FIELD-WISE authority, not one
        // group timestamp. updatedAtMillis bumps on every tap,
        // so "local newer" usually means unpushed counts — the
        // old newer-side-wins scalar merge let a tap keep a
        // STALE local name/target/period/owners/invite code
        // over a cloud change, and a remote tap revert a
        // local field change whose pending flag was lost.
        // Now: cloud wins each field UNLESS its pending intent
        // is preserved by the caller, or the field's local
        // stamp is newer than the cloud doc itself (the field
        // changed on this phone after the last cloud write
        // this snapshot can know about). Owner fields are
        // cloud-wins on the same terms — a demotion in the
        // cloud is never undone by a local tap.
        fun localFieldWins(field: String, preserve: Boolean): Boolean =
            preserve || local.fieldStamp(field) > remote.updatedAtMillis
        val nameLocal = localFieldWins(GroupFieldStamps.NAME, preserveLocalName)
        val resolvedName = if (nameLocal) local.name else remote.name
        val ownersLocal = localFieldWins(
            GroupFieldStamps.OWNERS, preserveLocalOwners
        )
        val resolvedOwnersRaw = if (ownersLocal) {
            local.effectiveOwnerUserIds()
                .ifEmpty { remote.effectiveOwnerUserIds() }
        } else {
            remote.effectiveOwnerUserIds()
                .ifEmpty { local.effectiveOwnerUserIds() }
        }
        // P1-4: owners must be a subset of the MERGED members — a
        // pending-removed owner is excluded from mergedMembers, so
        // the resolved list heals against them, never carrying a
        // departed owner into the registry or the next tx write.
        val mergedMemberIds = mergedMembers.mapTo(mutableSetOf()) { it.userId }
        val resolvedOwners = resolvedOwnersRaw
            .filter { it in mergedMemberIds }
            .ifEmpty {
                // P1-1: ownerless heal installs ONLY the earliest
                // merged member (rules formula), never the creator
                // preferentially.
                listOfNotNull(mergedMembers.firstOrNull()?.userId)
            }
        // P1-3: the merged creator must be a merged member — a legacy
        // doc whose creator already left heals to the earliest member
        // instead of propagating a creator the rules will reject.
        // Round 14 P3-6: creator is a cloud owner field.
        val resolvedCreator = remote.creatorUserId
            .takeIf { creator -> mergedMembers.any { it.userId == creator } }
            ?: mergedMembers.firstOrNull()?.userId
            ?: remote.creatorUserId
        val targetLocal = localFieldWins(
            GroupFieldStamps.WEEKLY_TARGET, preserveLocalWeeklyTarget
        )
        val resolvedWeeklyTarget =
            if (targetLocal) local.weeklyTargetCount else remote.weeklyTargetCount
        val periodLocal = localFieldWins(
            GroupFieldStamps.TARGET_PERIOD, preserveLocalTargetPeriod
        )
        val periodSide = if (periodLocal) local else remote
        val inviteLocal = localFieldWins(
            GroupFieldStamps.INVITE_CODE, preserve = false
        )
        // Adopted cloud fields stamp at the cloud doc's
        // version, so a later STALE snapshot (older
        // updatedAtMillis) cannot revert them; preserved
        // local fields keep their own stamp.
        val resolvedStamps = GroupFieldStamps.ALL.associateWith { field ->
            val localWon = when (field) {
                GroupFieldStamps.NAME -> nameLocal
                GroupFieldStamps.WEEKLY_TARGET -> targetLocal
                GroupFieldStamps.TARGET_PERIOD -> periodLocal
                GroupFieldStamps.OWNERS -> ownersLocal
                else -> inviteLocal
            }
            // Round 15 P3-7: stamp = the kept value's own
            // stamp (see mergeOutcomeGroup) — an adopted
            // cloud value never inherits a future local one.
            if (localWon) {
                if (local.fieldStamp(field) > 0L) {
                    local.fieldStamp(field)
                } else {
                    remote.updatedAtMillis
                }
            } else {
                maxOf(
                    remote.fieldStamp(field),
                    remote.updatedAtMillis
                )
            }
        }.filterValues { it > 0L }
        // Immutable / cloud-owned scalars (type, zikrName,
        // targetCount, createdAtMillis) come from the cloud
        // copy via remote.copy — a local tap never rewrites
        // them over a cloud change.
        return remote.copy(
            name = resolvedName,
            inviteCode = if (inviteLocal) local.inviteCode else remote.inviteCode,
            members = mergedMembers,
            creatorUserId = resolvedCreator,
            ownerUserIds = resolvedOwners,
            serverTotalCount = resolvedServerTotal,
            updatedAtMillis = resolvedUpdatedAt,
            weeklyTargetCount = resolvedWeeklyTarget,
            targetPeriodKind = periodSide.targetPeriodKind,
            targetPeriodStartDateKey = periodSide.targetPeriodStartDateKey,
            targetPeriodEndDateKey = periodSide.targetPeriodEndDateKey,
            fieldUpdatedAtMillis = resolvedStamps
        )
    }

    // Fix 133 (30 Nov 2026): the Firestore rules require `zikrName is
    // string` — a null (every MAIN_DUROOD group) denied EVERY groups
    // create/update, so a created group could never reach the cloud
    // (verified live 30 Nov: 0 group docs after a real create on v1.5).
    // Send "" instead of null; parseFirestoreGroupDoc already treats ""
    // as absent. This one map feeds all six write paths (create, join,
    // leave, rename, owner update, stats), so the fix covers all of them.
    internal fun groupFirestoreMapForTest(group: GroupItem, includeTargetPeriodKind: Boolean? = null): Map<String, Any?> =
        toFirestoreMap(group, includeTargetPeriodKind)

    // Fix 324 Item 5 + Round 1 Area B P2-11: target-period fields.
    // [includeTargetPeriodKind] true = always write them (period
    // change / pending-period retry); false = never (pre-rules-deploy
    // create fallback); null (default) = write them whenever the
    // group carries a NON-DEFAULT period, so a full-set write derived
    // from a cloud base that already has the keys PRESERVES them —
    // the old always-omit default wiped the period from the cloud
    // doc on the next tap/join/rename after it finally landed. A
    // WEEK group with no range omits them (missing = WEEK), so old
    // docs and old rules keep working until the rules deploy.
    /**
     * Round 20 Area B P2: canonical stored name — trim,
     * truncate, trim AGAIN (truncation can leave a trailing
     * space at char 80, which the rules' trimmed check
     * denied on the actor's own row / group name).
     */
    internal fun canonicalGroupName(raw: String?, fallback: String): String {
        // Round 56 Area A F1/F4: ONE name predicate —
        // strip the bounded larger window first, then
        // cap 80. An invisible/mark/filler-only name
        // (group, member, zikr — cloud parse, backup
        // decode, every writer) reads as the fallback
        // instead of rendering/spoking as nothing and
        // shadowing it; embedded RLO/Cn/Cf/VS strip,
        // internal Urdu ZWNJ/ZWJ and legit airaab stay.
        return boundedCleanedNameOrNull(raw) ?: fallback
    }

    /** Canonical members[] row map for [member] (actor row). */
    internal fun canonicalMemberRowMap(
        member: GroupMemberProgress
    ): Map<String, Any?> {
        val memberMap = mutableMapOf<String, Any?>(
            "userId" to member.userId,
            "displayName" to canonicalGroupName(
                member.displayName, "Friend"
            ),
            "todayCount" to member.todayCount
                .coerceIn(0L, MAX_GROUP_DAY_COUNT),
            "todayDateKey" to boundedDateKey(member.todayDateKey),
            "lifetimeTotalCount" to member.lifetimeTotalCount
                .coerceIn(0L, MAX_GROUP_LIFETIME_COUNT),
            "weeklyCount" to member.weeklyCount
                .coerceIn(0L, MAX_GROUP_DAY_COUNT),
            "weeklyDateKey" to boundedWeeklyKey(member.weeklyDateKey),
            "updatedAtMillis" to member.updatedAtMillis
                .coerceAtLeast(0L)
        )
        // P2-9: joinedAtMillis rides only when known (>0).
        if (member.joinedAtMillis > 0L) {
            memberMap["joinedAtMillis"] = member.joinedAtMillis
        }
        // Round 13 P1: push stamps ride only when present.
        if (member.statsPushStamps.isNotEmpty()) {
            memberMap["statsPushStamps"] =
                boundedStatsPushStamps(member.statsPushStamps)
        }
        return memberMap
    }

    /**
     * Round 20 Area B P2 (poison row): true when [member]'s
     * parsed fields are exactly what its verbatim cloud row
     * parses to — the write then re-emits the raw row
     * byte-identical, so another member's drifted row never
     * enters the changed-row diff. Timestamp fields tolerate
     * the parse clamp (a stored stamp beyond now+5min parses
     * to the clamp ceiling, which moves with the clock; the
     * raw value is the truth either way).
     */
    internal fun memberRowUnchangedFromRaw(
        member: GroupMemberProgress
    ): Boolean {
        val raw = member.rawFirestoreRow ?: return false
        val parsed = parseMemberRow(raw) ?: return false
        fun stampMatches(memberStamp: Long, rawStamp: Long): Boolean =
            memberStamp == rawStamp ||
                (rawStamp > memberStamp &&
                    memberStamp > System.currentTimeMillis())
        return parsed.userId == member.userId &&
            parsed.displayName == member.displayName &&
            parsed.todayCount == member.todayCount &&
            parsed.todayDateKey == member.todayDateKey &&
            parsed.lifetimeTotalCount == member.lifetimeTotalCount &&
            parsed.weeklyCount == member.weeklyCount &&
            parsed.weeklyDateKey == member.weeklyDateKey &&
            stampMatches(
                member.updatedAtMillis, parsed.updatedAtMillis
            ) &&
            stampMatches(
                member.joinedAtMillis, parsed.joinedAtMillis
            ) &&
            parsed.statsPushStamps == member.statsPushStamps &&
            !member.statsRowSynthesized
    }

    private fun toFirestoreMap(
        group: GroupItem,
        includeTargetPeriodKind: Boolean? = null,
        // Round 20 P2: create writes canonical rows only —
        // there is no stored row to preserve verbatim, and
        // the create arm shape-checks the creator row.
        preserveRawRows: Boolean = true
    ): Map<String, Any?> {
        // Round 6 Area B P1 (never write zero row): a
        // synthesized ZERO row is omitted from members[]
        // (memberIds still lists the member; rules allow
        // members.size() <= memberIds.size()).
        val filteredMembers = group.members.filterNot { member ->
            member.statsRowSynthesized &&
                member.lifetimeTotalCount <= 0L &&
                member.todayCount <= 0L &&
                member.weeklyCount <= 0L
        }
        // Round 20 Area B P2 / Round 21 Area B F2: the
        // extras preservation queue (see below) — computed
        // here because the winner ordering needs to know
        // which extras this write drops.
        val memberIdSet = group.members.mapTo(mutableSetOf()) {
            it.userId
        }
        val extraCapacity = (group.members.size - filteredMembers.size)
            .coerceAtLeast(0)
        // Round 42 Area B N1/N6: extra-row uid judged
        // ONCE per row (length before trim), never
        // trim-scanned per sort comparison.
        fun duplicateExtraUid(extra: Any?): String? =
            boundedTrimmedOrNull(
                (extra as? Map<*, *>)?.get("userId") as? String,
                MAX_PADDED_ID_CHARS
            )?.takeIf { it in memberIdSet }
        val orderedExtras = group.rawExtraMemberRows
            .map { extra ->
                extra to if (duplicateExtraUid(extra) != null) 1 else 0
            }
            .sortedBy { it.second }
            .map { it.first }
        // Round 22 Area B P2: duplicate-extra WINNER rows
        // ride FIRST in members[] — winners of extras this
        // write DROPS first of all. The rules duplicate-
        // drop allowance now requires proof another row of
        // the dropped extra's uid remains incoming, via an
        // unrolled scan of the first 32 incoming rows
        // (rules cannot project rows to uids) — a winner
        // deep in a large group would fall outside the
        // scan and the synthesized member's materialize/
        // leave would deny. memberIds order is untouched
        // (join order); members[] order is not join order
        // (extras already ride at the tail) and the parse
        // reconciles rows against memberIds. Stable sort:
        // relative order inside each tier is preserved, so
        // duplicate winner selection (newest, then
        // strongest, then earliest) is unchanged.
        val droppedDuplicateUids = if (preserveRawRows) {
            orderedExtras.drop(extraCapacity)
                .mapNotNull { duplicateExtraUid(it) }.toSet()
        } else {
            emptySet()
        }
        val duplicateExtraUids = if (preserveRawRows) {
            group.rawExtraMemberRows
                .mapNotNull { duplicateExtraUid(it) }.toSet()
        } else {
            emptySet()
        }
        val writtenMembers = if (duplicateExtraUids.isEmpty()) {
            filteredMembers
        } else {
            filteredMembers.sortedBy { member ->
                when (member.userId) {
                    in droppedDuplicateUids -> 0
                    in duplicateExtraUids -> 1
                    else -> 2
                }
            }
        }
        val memberRows: List<Any?> = writtenMembers.map { member ->
            // Round 20 Area B P2: unchanged rows ride
            // verbatim; only a changed (actor) row is
            // canonicalized.
            if (preserveRawRows &&
                memberRowUnchangedFromRaw(member)
            ) {
                member.rawFirestoreRow
            } else {
                canonicalMemberRowMap(member)
            }
        }
        // Round 20 Area B P2: dropped ghost/duplicate rows
        // ride verbatim too, up to the members<=memberIds
        // capacity — dropping them all at once exceeded the
        // rules' changed-row diff cap. Only the excess over
        // capacity (at most the rows this write materializes)
        // is dropped, a small diff the guard allows.
        // Round 21 Area B F2: order the preservation queue
        // GHOST/non-map rows first, duplicate rows of a
        // remaining member LAST — the excess dropped over
        // capacity is then the duplicate extra copy (the
        // rules now allow that drop when one row remains),
        // while ghosts ride verbatim and clean up in
        // chunks as capacity shrinks (each materializing
        // member drops the next extra). The old stored
        // order could preserve the duplicate and drop a
        // ghost, then the synthesized member's own
        // materialize/leave dropped the duplicate and the
        // guard denied it forever.
        val extraRows = if (preserveRawRows) {
            orderedExtras.take(extraCapacity)
        } else {
            emptyList()
        }
        val map = mutableMapOf<String, Any?>(
            "id" to group.id,
            // Round 19 P3-2: the writer never emits a padded
            // name/zikr/displayName (rules store trimmed).
            "name" to canonicalGroupName(group.name, "1 Crore Group"),
            "inviteCode" to GroupLogic.normalizeInviteCode(group.inviteCode),
            "type" to group.type.wireValue,
            "zikrName" to canonicalGroupName(group.zikrName, ""),
            "targetCount" to group.targetCount,
            // Fix 314: 0 = no weekly target (rules validate int 0..100M).
            "weeklyTargetCount" to (group.weeklyTargetCount ?: 0L),
            // P1-4: every full-set write carries the healed
            // creator + owners (subset of members).
            "creatorUserId" to healedCreatorUserId(group),
            "ownerUserIds" to group.effectiveOwnerUserIds(),
            "memberIds" to group.members.map { it.userId },
            "serverTotalCount" to group.effectiveGroupTotal,
            "createdAtMillis" to group.createdAtMillis
                .coerceAtLeast(0L),
            "updatedAtMillis" to group.updatedAtMillis
                .coerceAtLeast(0L),
            "members" to memberRows + extraRows
        )
        // Round 20 Area B P1: removed-member revocation
        // list, preserved on every full-set write (the
        // rules pin it per arm: owner-remove adds, owner
        // update may clear, everyone else carries it
        // unchanged, self-leave never adds self). Written
        // only when non-empty: absent reads as empty in the
        // new rules, and omitting it keeps normal writes
        // landing on the pre-deploy ruleset (whose
        // affectedKeys whitelist does not know the key).
        val removedIds = cappedRemovedUserIds(
            group.removedUserIds.filter {
                isValidFirestoreId(it) && it !in memberIdSet
            }
        )
        if (removedIds.isNotEmpty()) {
            map["removedUserIds"] = removedIds
        }
        val writePeriod = includeTargetPeriodKind
            ?: (group.targetPeriodKind != GroupPeriodKind.WEEK ||
                !boundedIsBlank(group.targetPeriodStartDateKey) ||
                !boundedIsBlank(group.targetPeriodEndDateKey))
        if (writePeriod) {
            map["targetPeriodKind"] = group.targetPeriodKind.wireValue
            map["targetPeriodStartDateKey"] = group.targetPeriodStartDateKey
            map["targetPeriodEndDateKey"] = group.targetPeriodEndDateKey
        }
        return map
    }

    /**
     * Round 40 Area B F2: one duplicate-row merge step —
     * [existing] is the merged-so-far row for the uid,
     * [row] the next duplicate. Extracted verbatim from
     * [reconcileMemberRows] so the local/backup decode
     * can merge DURING its bounded scan (best row per
     * uid, cloud-parse mirror) with identical winner /
     * joinedAt / name / stamps semantics instead of
     * keeping the first 4 rows and crowding a newer
     * 5th duplicate out.
     */
    internal fun mergeDuplicateMemberRows(
        existing: GroupMemberProgress,
        row: GroupMemberProgress
    ): GroupMemberProgress {
        val winner = when {
            row.updatedAtMillis > existing.updatedAtMillis -> row
            row.updatedAtMillis == existing.updatedAtMillis &&
                row.lifetimeTotalCount > existing.lifetimeTotalCount -> row
            else -> existing
        }
        val joinedAt = listOf(row.joinedAtMillis, existing.joinedAtMillis)
            .filter { it > 0L }.minOrNull() ?: 0L
        // Round 20 Area B P2/P3: a winner carrying its
        // verbatim cloud row stays EXACTLY as parsed —
        // merging the loser's joinedAt/stamps/name into
        // it would drift the row from its raw form and
        // brick other members' writes via the changed-
        // row guard (the loser rides verbatim as an
        // extra row instead). Local/backup rows (no raw)
        // keep the merge preservation, name included.
        return if (winner.rawFirestoreRow != null) {
            winner
        } else {
            winner.copy(
                displayName = if (
                    (winner.displayName.isBlank() ||
                        winner.displayName == "Friend") &&
                    listOf(row, existing).any {
                        it.displayName.isNotBlank() &&
                            it.displayName != "Friend"
                    }
                ) {
                    listOf(row, existing)
                        .first {
                            it.displayName.isNotBlank() &&
                                it.displayName != "Friend"
                        }.displayName
                } else {
                    winner.displayName
                },
                joinedAtMillis = joinedAt,
                // Round 13 P1: stamps from either
                // duplicate row prove their pushes
                // landed.
                statsPushStamps = boundedStatsPushStamps(
                    existing.statsPushStamps + row.statsPushStamps
                )
            )
        }
    }

    /**
     * Round 4 Area B P1: reconcile stats rows against the
     * authoritative [memberIds] (see parseFirestoreGroupDoc).
     * Round 5 Area B P3: duplicate rows for one uid keep the
     * NEWEST row (updatedAtMillis) — the old strongest-lifetime
     * rule resurrected counts a member had deliberately
     * reduced (the newer, lower row is the truth; counts do
     * not only grow). Timestamp ties keep the strongest row.
     * The join date survives from any duplicate that carries
     * it. Missing rows synthesize a zero row flagged
     * [GroupMemberProgress.statsRowSynthesized]; the member's
     * own next sync fills it in.
     */
    internal fun reconcileMemberRows(
        memberIds: List<String>,
        rows: List<GroupMemberProgress>
    ): List<GroupMemberProgress> {
        val bestRowByUid = LinkedHashMap<String, GroupMemberProgress>()
        for (row in rows) {
            if (row.userId.isBlank()) continue
            val existing = bestRowByUid[row.userId]
            bestRowByUid[row.userId] = if (existing == null) {
                // First row: same normalization the old
                // inline merge applied (stamps bounded;
                // a verbatim cloud row stays exact).
                if (row.rawFirestoreRow != null) {
                    row
                } else {
                    row.copy(
                        statsPushStamps = boundedStatsPushStamps(
                            row.statsPushStamps
                        )
                    )
                }
            } else {
                mergeDuplicateMemberRows(existing, row)
            }
        }
        if (memberIds.isEmpty()) return bestRowByUid.values.toList()
        return memberIds.distinct().map { uid ->
            bestRowByUid[uid] ?: GroupMemberProgress(
                userId = uid,
                displayName = "Friend",
                todayCount = 0L,
                todayDateKey = "",
                lifetimeTotalCount = 0L,
                statsRowSynthesized = true
            )
        }
    }

    // Round 6 Area B P2 (parse bounds): shared caps for cloud
    // and local/backup parses. A tampered doc must not carry
    // overflow-sized counts (sumOf wraps negative), future
    // timestamps (merge "newer" forever), invalid date keys
    // (period math on garbage), or unbounded strings/lists
    // into the registry.
    internal fun isValidGroupDateKey(key: String): Boolean {
        // Round 16 Area B P3-7: CANONICAL yyyy-MM-dd only.
        // LocalDate.parse also accepts signed years
        // ("+2026-01-01", "-001-01-01"); stored verbatim in
        // a custom target period, the rules' date-key regex
        // denied every cloud write and the period retried
        // forever. Digits + dashes in the exact positions,
        // a real date, and a parse round-trip to the same
        // string (the shape every writer/reader assumes).
        if (key.length != 10 || key[4] != '-' || key[7] != '-') return false
        if (!key.indices.all { i ->
                i == 4 || i == 7 || key[i] in '0'..'9'
            }
        ) {
            return false
        }
        return runCatching {
            java.time.LocalDate.parse(key).toString() == key
        }.getOrDefault(false)
    }

    private fun boundedDateKey(raw: String?): String =
        // Round 42 Area B N1: length before trim.
        boundedTrimmedOrNull(raw, MAX_PADDED_ID_CHARS)
            ?.takeIf { isValidGroupDateKey(it) }.orEmpty()

    /**
     * Round 7 Area B P1: weeklyDateKey is an ISO week key
     * ("2026-W51"), NOT a date key. The Round 6 parse bounds
     * ran it through the yyyy-MM-dd validator, clearing every
     * weekly key on cloud/local parse — effectiveWeeklyCount
     * then read 0 for every member (weekly target, Top 3
     * aggregates, sanitize caps all judged on zeros).
     * Accept only a real ISO week (W01..W53, and the year
     * must actually have that week).
     */
    internal fun isValidIsoWeekKey(key: String): Boolean {
        if (key.length != 8 || key[4] != '-' || key[5] != 'W') return false
        val year = key.substring(0, 4).toIntOrNull() ?: return false
        val week = key.substring(6, 8).toIntOrNull() ?: return false
        if (year !in 1970..9999 || week !in 1..53) return false
        return runCatching {
            val monday = java.time.LocalDate.of(year, 1, 4)
                .with(java.time.temporal.WeekFields.ISO.dayOfWeek(), 1L)
                .plusWeeks((week - 1).toLong())
            GroupLogic.currentIsoWeekKey(monday) == key
        }.getOrDefault(false)
    }

    private fun boundedWeeklyKey(raw: String?): String =
        boundedTrimmedOrNull(raw, MAX_PADDED_ID_CHARS)
            ?.takeIf { isValidIsoWeekKey(it) }.orEmpty()

    private fun boundedTimestamp(raw: Long): Long {
        val ceiling = System.currentTimeMillis() + 5 * 60_000L
        return raw.coerceIn(0L, ceiling)
    }

    // Fix 151 (Round 10 L1-P2-3b): test seam for the
    // toFirestoreMap(parseFirestoreGroupDoc(doc)) round-trip — the stats
    // transaction is allowed only if exactly one member entry changes,
    // so any drift in another member's map is a PERMISSION_DENIED.
    // (Round 17 P1: a duplicate of this seam above
    // toFirestoreMap broke compilation; this one stays.)
    internal fun parseFirestoreGroupDocForTest(
        docId: String,
        data: Map<String, Any?>?
    ): GroupItem? = parseFirestoreGroupDoc(docId, data)

    /**
     * Round 20 Area B P2: one members[] row parse, shared by
     * the group parse and the raw-preservation check. The
     * verbatim row rides along as rawFirestoreRow.
     */
    internal fun parseMemberRow(rawRow: Any?): GroupMemberProgress? {
        val m = rawRow as? Map<*, *> ?: return null
        // Round 42 Area B N1: length before trim —
        // a mega uid rejects without scanning.
        val uid = boundedTrimmedOrNull(
            m["userId"] as? String, MAX_PADDED_ID_CHARS
        ).orEmpty()
        if (!isValidFirestoreId(uid)) return null
        @Suppress("UNCHECKED_CAST")
        val rawMap = (m as Map<String, Any?>).toMap()
        return GroupMemberProgress(
            userId = uid,
            displayName = canonicalGroupName(
                m["displayName"] as? String, "Friend"
            ),
            todayCount = (integralLongOrNull(m["todayCount"]) ?: 0L)
                .coerceIn(0L, 100_000_000L),
            todayDateKey = boundedDateKey(m["todayDateKey"] as? String),
            lifetimeTotalCount = (integralLongOrNull(
                m["lifetimeTotalCount"]
            ) ?: 0L)
                .coerceIn(0L, 1_000_000_000_000L),
            weeklyCount = (integralLongOrNull(m["weeklyCount"]) ?: 0L)
                .coerceIn(0L, 100_000_000L),
            weeklyDateKey = boundedWeeklyKey(m["weeklyDateKey"] as? String),
            updatedAtMillis = boundedTimestamp(
                integralLongOrNull(m["updatedAtMillis"]) ?: 0L
            ),
            joinedAtMillis = boundedTimestamp(
                integralLongOrNull(m["joinedAtMillis"]) ?: 0L
            ),
            // Round 13 P1: landing-proof stamps.
            statsPushStamps = boundedStatsPushStamps(
                m["statsPushStamps"] as? List<*>
            ),
            rawFirestoreRow = rawMap
        )
    }

    private fun parseFirestoreGroupDoc(docId: String, data: Map<String, Any?>?): GroupItem? {
        if (data == null) return null
        // Round 16 P2-2: the doc id itself must be a valid
        // id shape — it keys the registry and every pending
        // entry derived from this parse.
        if (!isValidFirestoreId(docId)) return null
        // Round 5 Area B P1: defensive parse. A tampered /
        // legacy / partially-healed doc must never crash the
        // parse (the old unchecked List<Map<...>> cast threw
        // ClassCastException on the first non-map row, taking
        // down every refresh/listener merge for the group)
        // and never carry out-of-range values into the
        // registry (negative counts/timestamps, targets the
        // rules would deny on the next write, unbounded
        // strings). Non-map rows are skipped; every numeric
        // field is clamped to the shape the rules accept.
        // Round 20 Area B P3: a corrupt name (missing /
        // non-string / all-spaces / padded over 80) parses to
        // the canonical fallback/truncation instead of
        // refusing the whole doc — the old null bricked even
        // the owner's rename escape. The rules heal arm
        // accepts exactly this canonical value from a
        // non-owner when the stored name is corrupt.
        val name = canonicalGroupName(
            data["name"] as? String, "1 Crore Group"
        )
        val inviteCode = GroupLogic.normalizeInviteCode((data["inviteCode"] as? String).orEmpty())
        // Rules only ever write a 6-char code; anything else is
        // a tampered/legacy doc that can never be joined or
        // re-written — refuse it instead of carrying it.
        if (inviteCode.length != 6) return null
        val type = GroupType.fromWire(data["type"] as? String)
        val zikrName = canonicalGroupName(
            data["zikrName"] as? String, ""
        ).takeIf { it.isNotEmpty() }
        // Round 21 F4: a float target parses to the
        // canonical default, matching the rules heal.
        val targetCount = (integralLongOrNull(data["targetCount"])
            ?: DuroodRepository.ONE_CRORE).coerceIn(1L, 100_000_000L)
        // Fix 314: 0 / missing = no weekly target.
        val weeklyTargetCount = integralLongOrNull(
            data["weeklyTargetCount"]
        )
            ?.coerceIn(0L, 100_000_000L)?.takeIf { it > 0L }
        // Fix 324 Item 5: missing = WEEK (old groups predate the field).
        val targetPeriodKind = GroupPeriodKind.fromWire(data["targetPeriodKind"] as? String)
        val targetPeriodStartDateKey = boundedDateKey(data["targetPeriodStartDateKey"] as? String)
        val targetPeriodEndDateKey = boundedDateKey(data["targetPeriodEndDateKey"] as? String)
        // Round 16 Area B P2-2: ID SHAPE, never truncate.
        // The old take(128) cut an over-long creator/owner
        // id into a DIFFERENT (aliasing) account id, and a
        // malformed shape ('|', '/', whitespace) corrupted
        // every keyed store it entered — the local/backup
        // parse (Round 15 P3-2) already refused these; the
        // cloud parse must match. An invalid creator blanks
        // (healedCreatorUserId installs the earliest member
        // on the next write); invalid owners/members/
        // memberIds drop.
        val creatorUserId = boundedTrimmedOrNull(
            data["creatorUserId"] as? String, MAX_PADDED_ID_CHARS
        )?.takeIf { isValidFirestoreId(it) }.orEmpty()
        // Round 39 Area B N1: keep the raw owner list;
        // it is scanned AFTER membership is known, with
        // ghost/invalid/duplicate entries filtered
        // during the scan — the old take(1,000) let
        // 1,000 ghosts crowd the real owner out.
        val rawOwnerUserIds = data["ownerUserIds"] as? List<*>
        val serverTotalCount = integralLongOrNull(
            data["serverTotalCount"]
        )
            ?.coerceIn(0L, 9_000_000_000_000_000L)
        val createdAt = boundedTimestamp(
            integralLongOrNull(data["createdAtMillis"]) ?: 0L
        )
        val updatedAt = boundedTimestamp(
            integralLongOrNull(data["updatedAtMillis"]) ?: 0L
        )
        // Round 39 Area B N1 sibling: memberIds first
        // (distinct-valid scan, cap counts distinct
        // kept ids — duplicates/invalid no longer
        // crowd real members past take(10,000)), then
        // members[] scanned far past the keep bound
        // keeping only the reconcile winner per uid;
        // ghost/garbage/duplicate-loser rows ride as
        // verbatim extras, capped.
        val memberIds = distinctValidIdsFromRaw(
            data["memberIds"] as? List<*>, cap = 10_000
        )
        val memberIdLookup = memberIds.toSet()
        val rawMembers = (data["members"] as? List<*>)
            ?: emptyList<Any?>()
        val bestRowByUid =
            LinkedHashMap<String, GroupMemberProgress>()
        val rawExtraMemberRows = mutableListOf<Any?>()
        fun noteExtraRow(row: Any?) {
            if (rawExtraMemberRows.size < 10_000) {
                rawExtraMemberRows += row
            }
        }
        var membersScanned = 0
        for (rawRow in rawMembers) {
            if (membersScanned >= MAX_ID_LIST_SCAN) break
            membersScanned++
            val parsed = parseMemberRow(rawRow)
            if (parsed == null ||
                (memberIds.isNotEmpty() &&
                    parsed.userId !in memberIdLookup)
            ) {
                noteExtraRow(rawRow)
                continue
            }
            val existing = bestRowByUid[parsed.userId]
            when {
                existing == null -> {
                    if (memberIds.isNotEmpty() ||
                        bestRowByUid.size < 10_000
                    ) {
                        bestRowByUid[parsed.userId] = parsed
                    } else {
                        noteExtraRow(rawRow)
                    }
                }
                parsed.updatedAtMillis >
                    existing.updatedAtMillis ||
                    (parsed.updatedAtMillis ==
                        existing.updatedAtMillis &&
                        parsed.lifetimeTotalCount >
                        existing.lifetimeTotalCount) -> {
                    noteExtraRow(existing.rawFirestoreRow ?: rawRow)
                    bestRowByUid[parsed.userId] = parsed
                }
                else -> noteExtraRow(rawRow)
            }
        }
        val parsedMembers = bestRowByUid.values.toList()
        // Round 4 Area B P1: memberIds is the AUTHORITATIVE
        // membership (rules, list query, join/leave arms); members[]
        // is only stats rows. The old parse ignored memberIds, so a
        // doc whose rows disagreed with memberIds (legacy write,
        // partial heal, tampered row) produced ghosts: non-member
        // rows inflated the total and could become "earliest
        // member" for owner/creator heals, duplicate rows double-
        // counted, and a member with no row was invisible (and
        // every write derived from the parse then mismatched the
        // cloud memberIds and was denied). Reconcile: order by
        // memberIds (earliest = memberIds[0]), dedupe ids and rows,
        // drop rows for non-members, synthesize a zero row for a
        // member whose row is missing. No memberIds (legacy doc):
        // deduped rows in stored order stand.
        val members = reconcileMemberRows(memberIds, parsedMembers)
        // Round 20 Area B P2: verbatim extras — every raw
        // entry that is not a reconcile winner (ghost rows,
        // duplicate losers, non-map garbage, invalid uids),
        // collected during the scan above. Winner = first
        // row attaining the max (updatedAtMillis,
        // lifetimeTotalCount) per member uid, matching
        // reconcileMemberRows exactly.
        // Round 6 P2 (owners filter first): filter to actual
        // members BEFORE distinct/cap — five ghost owners at
        // the head of the list used to crowd out the real
        // owner and leave the group ownerless.
        val memberIdSet = members.mapTo(mutableSetOf()) { it.userId }
        // Round 39 N1: distinct-valid scan filtered to
        // members — ghost owners never count toward
        // the 5-owner keep bound.
        val ownerUserIds = distinctValidIdsFromRaw(
            rawOwnerUserIds,
            cap = MAX_GROUP_OWNERS,
            includeOnly = memberIdSet
        )
        // Round 20 Area B P1: removed-member revocation
        // list. Legacy docs without it parse empty; corrupt
        // entries drop; a uid that is (again) a member is
        // not removed.
        // Round 21 Area B F3: filter/distinct BEFORE the
        // cap — poison entries (" bob ", 42, duplicates,
        // members) at the head used to crowd valid
        // revocations past take(1000) out of the parse.
        // Round 39 N1: newest-distinct scan dedupes
        // during the scan — duplicates never crowd
        // distinct revocations out of the 1,000 cap.
        val removedUserIds = newestDistinctValidIdsFromRaw(
            data["removedUserIds"] as? List<*>,
            cap = MAX_REMOVED_USER_IDS,
            exclude = memberIdSet
        )
        return GroupItem(
            id = docId,
            name = name,
            inviteCode = inviteCode,
            type = type,
            zikrName = zikrName,
            targetCount = targetCount,
            creatorUserId = creatorUserId,
            ownerUserIds = ownerUserIds,
            members = members,
            serverTotalCount = serverTotalCount,
            createdAtMillis = createdAt,
            updatedAtMillis = updatedAt,
            weeklyTargetCount = weeklyTargetCount,
            targetPeriodKind = targetPeriodKind,
            targetPeriodStartDateKey = targetPeriodStartDateKey,
            targetPeriodEndDateKey = targetPeriodEndDateKey,
            removedUserIds = removedUserIds,
            rawExtraMemberRows = rawExtraMemberRows
        )
    }

    private fun encodeGroupJson(group: GroupItem): JSONObject {
        val membersArr = JSONArray()
        group.members.forEach { m ->
            membersArr.put(
                JSONObject().apply {
                    put("userId", m.userId)
                    put(
                        "displayName",
                        canonicalGroupName(m.displayName, "Friend")
                    )
                    put("todayCount", m.todayCount)
                    put("todayDateKey", m.todayDateKey)
                    put("lifetimeTotalCount", m.lifetimeTotalCount)
                    put("weeklyCount", m.weeklyCount)
                    put("weeklyDateKey", m.weeklyDateKey)
                    put("updatedAtMillis", m.updatedAtMillis)
                    if (m.joinedAtMillis > 0L) put("joinedAtMillis", m.joinedAtMillis)
                    // Round 5 P1: the synthesized-row marker is
                    // local-only and must survive a reload, or
                    // the mirror would treat the zero row as
                    // proven aggregates after process death.
                    if (m.statsRowSynthesized) put("statsRowSynthesized", true)
                    // Round 13 P1: landing-proof stamps survive
                    // local storage / backup round-trips.
                    if (m.statsPushStamps.isNotEmpty()) {
                        put(
                            "statsPushStamps",
                            JSONArray(boundedStatsPushStamps(m.statsPushStamps))
                        )
                    }
                }
            )
        }
        return JSONObject().apply {
            put("id", group.id)
            // Round 56 Area A F1: local/backup encode
            // canonicalizes names through the ONE
            // predicate — an invisible-only stored
            // name heals to the fallback on write
            // instead of riding verbatim into a
            // backup restore would drop.
            put(
                "name",
                canonicalGroupName(group.name, "1 Crore Group")
            )
            put("inviteCode", group.inviteCode)
            put("type", group.type.wireValue)
            canonicalGroupName(group.zikrName, "")
                .takeIf { it.isNotEmpty() }
                ?.let { put("zikrName", it) }
            put("targetCount", group.targetCount)
            // Fix 314: only written when set — old clients keep working.
            if (group.weeklyTargetCount != null) put("weeklyTargetCount", group.weeklyTargetCount)
            // Fix 324 Item 5: only written when non-default — old
            // clients keep working (missing = WEEK, no custom range).
            if (group.targetPeriodKind != GroupPeriodKind.WEEK) put("targetPeriodKind", group.targetPeriodKind.wireValue)
            if (!boundedIsBlank(group.targetPeriodStartDateKey)) put("targetPeriodStartDateKey", group.targetPeriodStartDateKey)
            if (!boundedIsBlank(group.targetPeriodEndDateKey)) put("targetPeriodEndDateKey", group.targetPeriodEndDateKey)
            put("creatorUserId", healedCreatorUserId(group))
            val ownersArr = JSONArray()
            group.effectiveOwnerUserIds().forEach { ownersArr.put(it) }
            put("ownerUserIds", ownersArr)
            if (group.serverTotalCount != null) put("serverTotalCount", group.serverTotalCount)
            put("createdAtMillis", group.createdAtMillis)
            put("updatedAtMillis", group.updatedAtMillis)
            // Round 14 P3-6: local-only field stamps (see
            // GroupItem.fieldUpdatedAtMillis).
            val stamps = group.fieldUpdatedAtMillis
                .filterKeys { it in GroupFieldStamps.ALL }
                .filterValues { it > 0L }
            if (stamps.isNotEmpty()) {
                put("fieldUpdatedAtMillis", JSONObject(stamps))
            }
            // Round 20 Area B P1: revocation list survives
            // local storage / backup (raw rows do not — the
            // next cloud parse restores those).
            if (group.removedUserIds.isNotEmpty()) {
                put(
                    "removedUserIds",
                    JSONArray(
                        cappedRemovedUserIds(group.removedUserIds)
                    )
                )
            }
            put("members", membersArr)
        }
    }

    // Round 38 Area B F1: type-exact JSON field reads
    // for the local/backup group decode, matching the
    // cloud parse. JSONObject optString/optLong/
    // optBoolean COERCE: 1.9 truncated to a count of 1,
    // "5" became a target, a numeric inviteCode 123456
    // became a valid-looking code, "true" became the
    // synthesized-row flag. Encode writes exact JSON
    // types, so anything else is corruption: it reads
    // as absent and the field takes its canonical
    // default/heal below — never an invented value.
    private fun JSONObject.strictString(key: String): String? =
        opt(key) as? String

    private fun JSONObject.strictLong(key: String): Long? =
        integralLongOrNull(opt(key))

    private fun JSONArray.strictStringAt(index: Int): String? =
        opt(index) as? String

    private fun decodeGroupJson(obj: JSONObject): GroupItem? {
        val id = boundedTrimmedOrNull(
            obj.strictString("id"), MAX_PADDED_ID_CHARS
        ).orEmpty()
        val name = canonicalGroupName(obj.strictString("name"), "")
        val inviteCode = GroupLogic.normalizeInviteCode(
            obj.strictString("inviteCode").orEmpty()
        )
        // Round 15 Area B P3-2: ID SHAPE, not just length.
        // A backup/local id carrying '|' / '/' / whitespace
        // corrupted every keyed store it entered (pending
        // entries "group|user", prefs baselines, Firestore
        // doc paths) and could alias another group's keys.
        // Same shape the rules accept (isValidId); a bad
        // group id refuses the entry (the registry preserves
        // it verbatim, a backup entry is dropped).
        if (!isValidFirestoreId(id) || name.isEmpty() ||
            inviteCode.length !in 4..10
        ) {
            return null
        }
        val membersArr = obj.optJSONArray("members") ?: JSONArray()
        // Round 39 Area B N1 sibling: scan far past the
        // 10,000 distinct-member keep bound; garbage rows
        // never count toward it. Round 40 Area B F2:
        // duplicate rows merge DURING the scan (best row
        // per uid, cloud-parse mirror) — the old
        // first-4-rows-per-uid cap crowded a NEWER 5th
        // duplicate out before reconcile ever saw it, so
        // a sole creator's stale offline row survived and
        // the newest write was lost on reload. Every
        // duplicate inside the scan bound now merges
        // with reconcile's exact winner/joinedAt/name/
        // stamps semantics; only DISTINCT uids count
        // toward the 10,000 keep bound.
        val bestRowByUid =
            LinkedHashMap<String, GroupMemberProgress>()
        run {
            for (i in 0 until minOf(
                membersArr.length(), MAX_ID_LIST_SCAN
            )) {
                val m = membersArr.optJSONObject(i) ?: continue
                val uid = boundedTrimmedOrNull(
                    m.strictString("userId"), MAX_PADDED_ID_CHARS
                ).orEmpty()
                // Round 15 P3-2: member ids same shape check.
                if (!isValidFirestoreId(uid)) continue
                if (uid !in bestRowByUid &&
                    bestRowByUid.size >= 10_000
                ) {
                    continue
                }
                val parsedRow = GroupMemberProgress(
                    userId = uid,
                    displayName = canonicalGroupName(
                        m.strictString("displayName"),
                        "Friend"
                    ),
                    // Round 5 Area B P1 + Round 6 P2: clamp
                    // local/backup rows the same way as
                    // cloud rows (bounds, date keys, future
                    // timestamps). Round 38 F1: integral
                    // numbers only — a fractional/string
                    // count reads absent (0), never
                    // truncated/coerced into existence.
                    todayCount = (m.strictLong("todayCount") ?: 0L)
                        .coerceIn(0L, 100_000_000L),
                    todayDateKey = boundedDateKey(
                        m.strictString("todayDateKey")
                    ),
                    lifetimeTotalCount = (
                        m.strictLong("lifetimeTotalCount") ?: 0L
                        ).coerceIn(0L, 1_000_000_000_000L),
                    weeklyCount = (m.strictLong("weeklyCount") ?: 0L)
                        .coerceIn(0L, 100_000_000L),
                    weeklyDateKey = boundedWeeklyKey(
                        m.strictString("weeklyDateKey")
                    ),
                    updatedAtMillis = boundedTimestamp(
                        m.strictLong("updatedAtMillis") ?: 0L
                    ),
                    joinedAtMillis = boundedTimestamp(
                        m.strictLong("joinedAtMillis") ?: 0L
                    ),
                    // Boolean-only: "true" / 1 never
                    // synthesize the flag.
                    statsRowSynthesized =
                        m.opt("statsRowSynthesized") as? Boolean
                            ?: false,
                    statsPushStamps = boundedStatsPushStamps(
                        m.optJSONArray("statsPushStamps")?.let { arr ->
                            // Round 39 N1: garbage stamps
                            // must not crowd valid ones
                            // past a 64-entry pre-cap.
                            (0 until minOf(
                                arr.length(), MAX_ID_LIST_SCAN
                            )).map {
                                arr.opt(it)
                            }
                        }
                    )
                )
                val existingRow = bestRowByUid[uid]
                bestRowByUid[uid] = if (existingRow == null) {
                    parsedRow
                } else {
                    mergeDuplicateMemberRows(existingRow, parsedRow)
                }
            }
        }
        val members = bestRowByUid.values.toList()
        val memberIdSet = members.mapTo(mutableSetOf()) { it.userId }
        val zikrRaw = canonicalGroupName(obj.strictString("zikrName"), "")
            .takeIf { it.isNotEmpty() }
        // A corrupt-typed server total reads ABSENT, not
        // an invented 0 the owner write would then carry.
        val serverTotal = obj.strictLong("serverTotalCount")
        val ownersArr = obj.optJSONArray("ownerUserIds") ?: JSONArray()
        // Round 39 N1: ghost/invalid/duplicate owners
        // filtered during the scan; only distinct
        // member-owners count toward the keep bound.
        val ownerUserIds = buildList {
            val seenOwners = HashSet<String>()
            for (i in 0 until minOf(
                ownersArr.length(), MAX_ID_LIST_SCAN
            )) {
                if (size >= MAX_GROUP_OWNERS) break
                val uid = boundedTrimmedOrNull(
                    ownersArr.strictStringAt(i), MAX_PADDED_ID_CHARS
                ).orEmpty()
                if (isValidFirestoreId(uid) &&
                    uid in memberIdSet && seenOwners.add(uid)
                ) {
                    add(uid)
                }
            }
        }
        return GroupItem(
            id = id,
            name = name,
            inviteCode = inviteCode,
            type = GroupType.fromWire(obj.strictString("type")),
            zikrName = zikrRaw,
            // A fractional/string target takes the
            // canonical default (cloud-parse heal), never
            // a truncated value an owner write persists.
            targetCount = (obj.strictLong("targetCount")
                ?: DuroodRepository.ONE_CRORE)
                .coerceIn(1L, 100_000_000L),
            // Round 15 P3-2: never TRUNCATE a creator id
            // into a different (aliasing) one — an invalid
            // shape blanks it and healedCreatorUserId
            // installs the earliest member instead.
            creatorUserId = boundedTrimmedOrNull(
                obj.strictString("creatorUserId"),
                MAX_PADDED_ID_CHARS
            )?.takeIf { isValidFirestoreId(it) }.orEmpty(),
            // Round 6 P2: owners filtered to decoded members
            // BEFORE distinct/cap (ghost owners cannot crowd
            // out the real owner).
            ownerUserIds = ownerUserIds
                .filter { owner -> owner in memberIdSet }
                .distinct()
                .take(MAX_GROUP_OWNERS),
            // Round 4 P1: local copies dedupe rows too (no local
            // memberIds list — stored order is the join order).
            members = reconcileMemberRows(emptyList(), members),
            serverTotalCount = serverTotal
                ?.coerceIn(0L, 9_000_000_000_000_000L),
            createdAtMillis = boundedTimestamp(
                obj.strictLong("createdAtMillis") ?: 0L
            ),
            updatedAtMillis = boundedTimestamp(
                obj.strictLong("updatedAtMillis") ?: 0L
            ),
            // Fix 314: 0 / missing / corrupt = no weekly target.
            weeklyTargetCount = obj.strictLong("weeklyTargetCount")
                ?.coerceIn(0L, 100_000_000L)?.takeIf { it > 0L },
            // Fix 324 Item 5: missing = WEEK (old local copies).
            // Round 42 Area B N1: fromWire length-
            // judges; no whole-mega isNotBlank scan.
            targetPeriodKind = GroupPeriodKind.fromWire(
                obj.strictString("targetPeriodKind")
            ),
            targetPeriodStartDateKey = boundedDateKey(
                obj.strictString("targetPeriodStartDateKey")
            ),
            targetPeriodEndDateKey = boundedDateKey(
                obj.strictString("targetPeriodEndDateKey")
            ),
            // Round 14 P3-6: bounded local field stamps —
            // known keys only, sane timestamps only.
            fieldUpdatedAtMillis = obj.optJSONObject("fieldUpdatedAtMillis")
                ?.let { stampsObj ->
                    GroupFieldStamps.ALL.mapNotNull { field ->
                        val stamp = boundedTimestamp(
                            stampsObj.strictLong(field) ?: 0L
                        )
                        if (stamp > 0L) field to stamp else null
                    }.toMap()
                } ?: emptyMap(),
            // Round 20 Area B P1: revocation list (see
            // encodeGroupJson); members are never removed.
            // Round 38 F1: bounded scan from the NEWEST
            // end (append order) — the old scan walked
            // the whole array with a members.none per
            // entry; now a set lookup, at most
            // MAX_REMOVED_SCAN entries examined, keeping
            // the newest MAX_REMOVED_USER_IDS valid
            // revocations.
            removedUserIds = obj.optJSONArray("removedUserIds")
                ?.let { arr ->
                    // Round 39 N1: dedupe DURING the scan —
                    // 1,000 copies of one revocation used
                    // to crowd distinct revocations out.
                    val keptNewestFirst = LinkedHashSet<String>()
                    var scanned = 0
                    var i = arr.length() - 1
                    while (i >= 0 && scanned < MAX_REMOVED_SCAN &&
                        keptNewestFirst.size < MAX_REMOVED_USER_IDS
                    ) {
                        scanned++
                        val uid = boundedTrimmedOrNull(
                            arr.strictStringAt(i),
                            MAX_PADDED_ID_CHARS
                        )
                        if (uid != null &&
                            isValidFirestoreId(uid) &&
                            uid !in memberIdSet
                        ) {
                            keptNewestFirst += uid
                        }
                        i--
                    }
                    keptNewestFirst.toList().reversed()
                } ?: emptyList()
        )
    }

    // Round 1 P1-3: backup boundary. The backup file carries groups as the
    // same JSON the registry uses, so a backup restores groups that clear
    // app data would otherwise destroy forever.
    fun encodeGroupForBackup(group: GroupItem): JSONObject = encodeGroupJson(group)

    fun decodeGroupFromBackup(obj: JSONObject): GroupItem? = decodeGroupJson(obj)

    /**
     * Merges backup groups into the local registry. Union by id; for ids
     * present on both sides the newer updatedAtMillis wins (same maxOf
     * spirit as the counts restore). Skips groups the user deleted locally
     * (never resurrect a deleted group) and groups the user is not a member
     * of. Returns how many groups were written. Round 13 Area B
     * P3: a restored group is dirty + mirror-owed for the
     * restoring user and EVERY member's baseline clears (the
     * old restore cleared only the restoring user's, so
     * another member's next push diffed restored rows against
     * a pre-restore baseline; and nothing was owed, so the
     * restored state never reached the cloud).
     */
    /**
     * Round 14 Area B P2-8: member-wise backup merge. The old
     * wholesale replace (backup newer) resurrected members
     * removed since the backup (including a pending-removed
     * member), dropped local-only joiners, regressed locally
     * newer member rows, and restored stale owners/creator —
     * then dirty+mirror pushed the resurrection to the cloud.
     * Now: with a local copy the member SET is the local set
     * (pending-removed excluded), each row is the newer of
     * local/backup, owners/creator stay local, and scalar
     * fields come from the backup only where no newer local
     * field stamp (P3-6) says otherwise. Without a local
     * copy the backup stands minus pending-removed members.
     */
    internal fun mergeBackupGroup(
        local: GroupItem?,
        backup: GroupItem,
        pendingRemovedUserIds: Set<String>
    ): GroupItem {
        val backupRows = backup.members.associateBy { it.userId }
        val members = if (local == null) {
            backup.members.filter { it.userId !in pendingRemovedUserIds }
        } else {
            local.members
                .filter { it.userId !in pendingRemovedUserIds }
                .map { localRow ->
                    val backupRow = backupRows[localRow.userId]
                    if (backupRow != null &&
                        backupRow.updatedAtMillis > localRow.updatedAtMillis
                    ) {
                        backupRow
                    } else {
                        localRow
                    }
                }
        }
        val memberIds = members.mapTo(mutableSetOf()) { it.userId }
        // Round 16 Area B P3-5: judge each field by its OWN
        // stamp on both sides. The old comparison (local
        // stamp vs the backup's whole-group updatedAtMillis)
        // lost a backup field whose stamp was newer than
        // the local field's whenever any OTHER local field
        // had bumped the group later — and the restore gate
        // never even ran the merge then (see below). A side
        // with no stamp for the field falls back to its
        // group updatedAtMillis as the value's time proxy.
        fun fieldTime(group: GroupItem, field: String): Long =
            group.fieldStamp(field).takeIf { it > 0L }
                ?: group.updatedAtMillis
        fun localFieldWins(field: String): Boolean =
            local != null &&
                fieldTime(local, field) >= fieldTime(backup, field)
        // Round 15 P3-7: stamp = the kept value's own stamp.
        // Owners always stay local when a local copy exists,
        // so their stamp is the local one; an adopted backup
        // value never inherits a future local stamp.
        val stamps = GroupFieldStamps.ALL.associateWith { field ->
            val localKept = local != null &&
                (localFieldWins(field) ||
                    field == GroupFieldStamps.OWNERS)
            if (localKept) {
                fieldTime(local!!, field)
            } else {
                fieldTime(backup, field)
            }
        }.filterValues { it > 0L }
        val owners = (local?.effectiveOwnerUserIds()
            ?: backup.effectiveOwnerUserIds())
            .filter { it in memberIds }
            .distinct()
            .take(MAX_GROUP_OWNERS)
        return backup.copy(
            name = if (localFieldWins(GroupFieldStamps.NAME)) {
                local!!.name
            } else {
                backup.name
            },
            inviteCode = if (localFieldWins(GroupFieldStamps.INVITE_CODE)) {
                local!!.inviteCode
            } else {
                backup.inviteCode
            },
            type = local?.type ?: backup.type,
            zikrName = local?.zikrName ?: backup.zikrName,
            targetCount = local?.targetCount ?: backup.targetCount,
            creatorUserId = local?.creatorUserId ?: backup.creatorUserId,
            ownerUserIds = owners,
            members = members,
            serverTotalCount = local?.serverTotalCount
                ?: backup.serverTotalCount,
            createdAtMillis = local?.createdAtMillis
                ?: backup.createdAtMillis,
            updatedAtMillis = maxOf(
                local?.updatedAtMillis ?: 0L, backup.updatedAtMillis
            ),
            weeklyTargetCount =
                if (localFieldWins(GroupFieldStamps.WEEKLY_TARGET)) {
                    local!!.weeklyTargetCount
                } else {
                    backup.weeklyTargetCount
                },
            targetPeriodKind =
                if (localFieldWins(GroupFieldStamps.TARGET_PERIOD)) {
                    local!!.targetPeriodKind
                } else {
                    backup.targetPeriodKind
                },
            targetPeriodStartDateKey =
                if (localFieldWins(GroupFieldStamps.TARGET_PERIOD)) {
                    local!!.targetPeriodStartDateKey
                } else {
                    backup.targetPeriodStartDateKey
                },
            targetPeriodEndDateKey =
                if (localFieldWins(GroupFieldStamps.TARGET_PERIOD)) {
                    local!!.targetPeriodEndDateKey
                } else {
                    backup.targetPeriodEndDateKey
                },
            fieldUpdatedAtMillis = stamps,
            // Round 31 Area B F3: revocations are local
            // truth like members/owners/creator above —
            // backup.copy carried the backup's stale
            // list, so a restore resurrected the
            // pre-backup list: an owner's next write
            // could clear revocations recorded after
            // the backup, a non-owner's dirty loop
            // fought the cloud list, and the
            // clear-removed UI judged the wrong list.
            // With a local copy the local list stands;
            // without one the backup list stands. A
            // merged member is never also revoked
            // (disjoint invariant; a pending-removed
            // target is not a merged member, so their
            // revocation survives).
            removedUserIds = cappedRemovedUserIds(
                (local?.removedUserIds ?: backup.removedUserIds)
                    .filterNot { it in memberIds }
            )
        )
    }

    /**
     * Round 17 Area B P2-1: what a backup restore owes
     * the cloud for a group [userId] created. A group
     * created OFFLINE (pending-create never landed) and
     * restored from backup on another phone carried no
     * pending flags — backup files hold groups, not the
     * pending ledger. Dirty+mirror alone pushed stats
     * at a cloud doc that does not exist, and the
     * stale-drop then deleted the sole-creator copy as
     * "deleted elsewhere": the group was lost.
     *
     * Sole creator/member: owe pending-create + invite
     * publish. The create retry carries the cloud-absent
     * proof semantics — its transaction reports
     * AlreadyInCloud (merge, never overwrite) when the
     * doc exists after all, and only creates when the
     * server proves absence inside the transaction.
     *
     * Multi-member creator: NO pending-create — a
     * creator-only upload would strand the other members
     * as owed-join zombies and could resurrect a group
     * deleted in the cloud with its join link revived.
     * Owe only the invite publish, backed off so a
     * refresh first proves the cloud state (query merge
     * / stale migration) before the publish retry runs;
     * a missing cloud group then clears the publish as
     * GroupGone instead of recreating anything.
     */
    internal enum class RestorePendingObligation {
        SoleCreatorCreateAndInvite,
        MultiMemberCreatorInviteBackoff,
        None
    }

    internal fun restorePendingObligation(
        group: GroupItem,
        userId: String
    ): RestorePendingObligation = when {
        userId.isBlank() ||
            healedCreatorUserId(group) != userId ||
            group.members.none { it.userId == userId } ->
            RestorePendingObligation.None
        group.members.size == 1 ->
            RestorePendingObligation.SoleCreatorCreateAndInvite
        else ->
            RestorePendingObligation.MultiMemberCreatorInviteBackoff
    }

    private fun markRestorePendingObligation(
        context: Context,
        group: GroupItem,
        userId: String
    ) {
        when (restorePendingObligation(group, userId)) {
            RestorePendingObligation.SoleCreatorCreateAndInvite -> {
                markPendingCreateSync(
                    context, group.id, pending = true, userId = userId
                )
                markPendingInvitePublishSync(
                    context, group.id, pending = true, userId = userId
                )
                // Explicit restore: due now, whatever stale
                // denial stamp a previous life left behind.
                clearPendingOpBackoff(context, "create|${group.id}|$userId")
                clearPendingOpBackoff(context, "invite|${group.id}|$userId")
            }
            RestorePendingObligation
                .MultiMemberCreatorInviteBackoff -> {
                markPendingInvitePublishSync(
                    context, group.id, pending = true, userId = userId
                )
                stampPendingOpBackoff(
                    context, "invite|${group.id}|$userId",
                    PENDING_OP_DENIED_BACKOFF_MILLIS
                )
            }
            RestorePendingObligation.None -> Unit
        }
    }

    fun restoreGroupsFromBackup(context: Context, userId: String, backupGroups: List<GroupItem>): Int {
        if (userId.isBlank() || backupGroups.isEmpty()) return 0
        // Round 29 Area B F1: strict actor fence at
        // entry — the caller checks sign-out only
        // before the restore IO, so a sign-out/switch
        // during it wrote the actor's registry groups
        // + dirty/mirror/pending-create under the
        // signed-out/other session. Refuse whole: no
        // partial group writes. -1 (not 0) so the
        // caller can tell a fence refusal from a
        // legitimate nothing-newer restore and report
        // the partial restore honestly.
        if (!actorStillSignedIn(userId)) return -1
        if (deletionBlocked(context, userId)) return 0
        return synchronized(registryLock) {
        val all = readAllGroups(context)
        var restored = 0
        // Round 6 Area B P3 (backup max5/pending): a restore
        // must not resurrect a group this user deleted, is
        // pending-leaving/deleting, or is pending-removed
        // from, and NEW groups restore only into free slots
        // (max 5) — newest backup groups first. Updating an
        // existing group consumes no slot.
        val pendingOut = pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS), userId
        ) + pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS), userId
        ) + readPendingRemovedUserIdsByGroup(context)
            .filterValues { userId in it }.keys
        var slotsUsed = groupSlotCountForUser(context, userId)
        val ordered = backupGroups
            .distinctBy { it.id }
            .sortedByDescending { it.updatedAtMillis }
        ordered.forEach { backup ->
            if (isGroupDeletedForUser(context, backup.id, userId)) return@forEach
            if (backup.id in pendingOut) return@forEach
            if (backup.members.none { it.userId == userId }) return@forEach
            val local = all[backup.id]
            val isNewSlot = local == null ||
                local.members.none { it.userId == userId }
            if (isNewSlot && slotsUsed >= GroupLogic.MAX_GROUPS_PER_USER) return@forEach
            // Round 16 P3-5: the merge runs when the backup
            // carries ANYTHING newer — a field stamp or a
            // member row — not only when its whole-group
            // updatedAtMillis beats the local one. The old
            // gate dropped a newer backup name/target/row
            // whenever an unrelated local change was newer.
            val backupHasNewer = local == null ||
                backup.updatedAtMillis > local.updatedAtMillis ||
                GroupFieldStamps.ALL.any { field ->
                    backup.fieldStamp(field) > local.fieldStamp(field)
                } ||
                backup.members.any { backupRow ->
                    val localRow = local.members
                        .firstOrNull { it.userId == backupRow.userId }
                    localRow != null &&
                        backupRow.updatedAtMillis > localRow.updatedAtMillis
                }
            if (backupHasNewer) {
                // Round 14 P2-8: member-wise merge, never the
                // wholesale backup (see mergeBackupGroup).
                val merged = mergeBackupGroup(
                    local, backup,
                    readPendingRemovedUserIdsByGroup(context)[backup.id]
                        .orEmpty()
                )
                if (merged.members.none { it.userId == userId }) {
                    // Round 16 P3-5: no slot is consumed by a
                    // group that does not restore — the old
                    // increment ran before this check, so a
                    // merged-out group ate a max-5 slot and
                    // later backup groups were refused.
                    return@forEach
                }
                if (isNewSlot) slotsUsed++
                all[backup.id] = merged
                // Fix 188 + Round 13 P3: restored rows are not
                // what this phone last synced — drop EVERY
                // member's baseline so each next push seeds
                // from the cloud base (clamped ≥ 0) instead of
                // pushing a stale delta that could undo
                // another device's counts. Round 14 P2-8:
                // explicit per-member clears for local +
                // backup + merged uids on top of the prefix
                // scan, so no member form can survive.
                clearLastSyncedMembersForGroup(context, backup.id)
                ((local?.members.orEmpty() + backup.members +
                    merged.members).map { it.userId }.toSet())
                    .forEach { memberId ->
                        clearLastSyncedMember(context, backup.id, memberId)
                    }
                // The restored state is owed to the cloud:
                // stats dirty + history mirror for the
                // restoring user (other members are NOT
                // marked — any-account pending exclusions
                // would block Top 3 until each signs in here;
                // their cleared baselines protect their next
                // push). A real mirror check is owed, so any
                // future-only marker dies.
                markGroupDirtyForSync(context, backup.id, userId)
                clearPendingMirrorFutureOnly(context, backup.id, userId)
                markPendingMirrorSync(
                    context, backup.id, userId, pending = true
                )
                // P2-1: creator obligations (see
                // restorePendingObligation).
                markRestorePendingObligation(context, merged, userId)
                restored++
            } else if (local != null &&
                healedCreatorUserId(backup) == userId &&
                restorePendingObligation(local, userId) ==
                RestorePendingObligation.SoleCreatorCreateAndInvite
            ) {
                // P2-1: backup not newer, but the explicit
                // restore of a sole-creator group still owes
                // the create/invite proof — the local copy
                // may itself be an earlier flag-less restore
                // one stale-drop away from deletion.
                markRestorePendingObligation(context, local, userId)
            }
        }
        if (restored > 0) writeAllGroups(context, all)
        restored
        }
    }

    // Fix 322 Step 7: the backup's group daily ledger rides with the
    // groups — without it a restore brought the groups back with an
    // empty history. Merged per day with max (same spirit as the counts
    // restore): the backup and the phone can each hold days the other
    // lacks, and the higher value for a day is the more complete one.
    // Only for groups still in the registry that the user is a member
    // of and did not delete locally — a ledger entry for a deleted or
    // foreign group is never resurrected. Returns how many day-entries
    // were written.
    fun restoreGroupDailyLedgerFromBackup(
        context: Context,
        userId: String,
        backupLedger: Map<String, Map<String, Long>>
    ): Int {
        if (userId.isBlank() || backupLedger.isEmpty()) return 0
        // Round 29 Area B F1: strict actor fence at
        // entry (see restoreGroupsFromBackup) — a
        // switch between the groups half and this
        // ledger half must not write the actor's
        // ledger + mirror flags under the new session.
        // -1 = fence refusal (see above).
        if (!actorStillSignedIn(userId)) return -1
        if (deletionBlocked(context, userId)) return 0
        return synchronized(registryLock) {
        val all = readAllGroups(context)
        val ledger = readGroupDailyLedger(context)
        val pendingOut = pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS), userId
        ) + pendingGroupIdsForUser(
            readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS), userId
        ) + readPendingRemovedUserIdsByGroup(context)
            .filterValues { userId in it }.keys
        // Fix 324 Item 1: restore into the restoring user's scope —
        // an old backup (written unscoped) lands under this user only.
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        var restoredDays = 0
        for ((groupId, backupDays) in backupLedger) {
            val local = all[groupId] ?: continue
            if (isGroupDeletedForUser(context, groupId, userId)) continue
            if (groupId in pendingOut) continue
            if (local.members.none { it.userId == userId }) continue
            val days = userLedger.getOrPut(groupId) { linkedMapOf() }
            // Round 6 P3: bounded days — valid date keys
            // only, sane counts, capped map size. Round 11
            // Area B P3-7: future days restore into storage
            // too (display/mirror exclude them until their
            // date arrives) instead of being dropped here.
            // Round 12 Area B P3-4: merge ALL backup days
            // (max per day), then cap newest-first — the old
            // take(4,000) in map order dropped arbitrary
            // (possibly newest) days and a full local ledger
            // rejected every new day outright.
            // Round 14 Area B P2-8: an owed explicit reduction
            // wins over the backup max-merge. The old max
            // resurrected the pre-reduction day from the
            // backup and then CLEARED the reduce markers, so
            // the mirror pushed the resurrected count and the
            // reduction was lost forever. Reduce-marker days
            // keep the reduction target; markers survive.
            val reduceTargets =
                readPendingHistoryReduceDays(context, groupId, userId)
            var groupRestored = 0
            for ((dateKey, backupCount) in backupDays) {
                if (!isValidGroupDateKey(dateKey)) continue
                if (backupCount !in 1L..100_000_000L) continue
                val reduceTarget = reduceTargets[dateKey]
                val merged = if (reduceTarget != null) {
                    minOf(days[dateKey] ?: reduceTarget, reduceTarget)
                } else {
                    maxOf(days[dateKey] ?: 0L, backupCount)
                }
                if (merged > 0L && merged != days[dateKey]) {
                    days[dateKey] = merged
                    groupRestored++
                }
            }
            if (groupRestored > 0) {
                val capped = capLedgerDays(days)
                days.clear()
                days.putAll(capped)
                restoredDays += groupRestored
                // P3-4: restored days (future ones especially)
                // are owed a mirror — future days stay owed
                // until their date arrives (mirror keeps the
                // flag while future days exist). Round 14
                // P2-8: reduce markers are NOT cleared — the
                // reduction is still owed and the mirror
                // applies it (see above).
                clearPendingMirrorFutureOnly(context, groupId, userId)
                markPendingMirrorSync(context, groupId, userId, pending = true)
            }
        }
        if (restoredDays > 0) writeGroupDailyLedger(context, ledger)
        restoredDays
        }
    }

    fun resetForTest(context: Context) {
        lastSharedInviteMessageForTest = null
        _shareInviteBusyGroupIds.value = emptySet()
        activeGroupListenersForTest.set(0)
        cloudGroupWritesForTest.set(0)
        singleGroupRefreshesForTest.set(0)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
